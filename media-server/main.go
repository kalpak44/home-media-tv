// media-server serves one folder of media to the TV client: paged folder listings,
// Range-capable streaming and image thumbnails, plus, with MEDIA_WRITE=1, photo rotation and
// a trash. Standard library only, one static binary.
package main

import (
	"context"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io/fs"
	"log"
	"net/http"
	"os"
	"os/signal"
	"path"
	"strconv"
	"strings"
	"syscall"
	"time"
)

var version = "dev"

type config struct {
	root      string
	listen    string
	token     string
	write     bool
	trashDays int
}

func main() {
	health := flag.Bool("healthcheck", false, "probe the running server and exit; for Docker's HEALTHCHECK")
	flag.Parse()
	cfg := config{
		root:   env("MEDIA_ROOT", "/media"),
		listen: env("LISTEN", ":8080"),
		token:  os.Getenv("MEDIA_TOKEN"),
		// Rotating photos and moving files to the trash; the mount must be read-write too.
		write:     os.Getenv("MEDIA_WRITE") == "1",
		trashDays: atoi(os.Getenv("MEDIA_TRASH_DAYS"), 30, 0, 3650),
	}
	if *health {
		os.Exit(healthcheck(cfg.listen))
	}

	root, err := os.OpenRoot(cfg.root)
	if err != nil {
		log.Fatalf("media root %s: %v", cfg.root, err)
	}
	s := newServer(root, cfg.token)
	s.write, s.trashDays = cfg.write, cfg.trashDays
	srv := &http.Server{
		Addr:              cfg.listen,
		Handler:           logRequests(s.routes()),
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       2 * time.Minute,
	}

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()
	if cfg.write {
		go s.purgeLoop(ctx.Done())
	}
	go func() {
		<-ctx.Done()
		shutdown, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_ = srv.Shutdown(shutdown)
	}()
	log.Printf("media-server %s serving %s on %s (token %s, %s)", version, cfg.root, cfg.listen,
		map[bool]string{true: "required", false: "off"}[cfg.token != ""],
		map[bool]string{true: "writable, trash kept " + strconv.Itoa(cfg.trashDays) + " days", false: "read-only"}[cfg.write])
	if err := srv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
		log.Fatal(err)
	}
}

type server struct {
	root      *os.Root
	token     string
	write     bool
	trashDays int
	listings  *listingCache
	thumbs    *thumbCache
}

func newServer(root *os.Root, token string) *server {
	return &server{root: root, token: token, trashDays: 30, listings: newListingCache(), thumbs: newThumbCache()}
}

func (s *server) routes() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /api/health", func(w http.ResponseWriter, _ *http.Request) {
		writeJSON(w, map[string]any{"ok": true, "version": version})
	})
	mux.Handle("GET /api/list", s.auth(s.list))
	mux.Handle("GET /api/raw", s.auth(s.raw))
	mux.Handle("GET /api/thumb", s.auth(s.thumb))
	mux.Handle("GET /api/tracks", s.auth(s.tracks))
	s.writeRoutes(mux)
	return mux
}

// auth accepts the token as a Bearer header, or as ?token= because a media player handed a
// stream URL cannot add headers.
func (s *server) auth(next http.HandlerFunc) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if s.token != "" {
			got := strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer ")
			if got == "" {
				got = r.URL.Query().Get("token")
			}
			if subtle.ConstantTimeCompare([]byte(got), []byte(s.token)) != 1 {
				http.Error(w, "unauthorized", http.StatusUnauthorized)
				return
			}
		}
		next(w, r)
	})
}

// GET /api/list?path=/Movies&sort=name|date|size&offset=0&limit=60&reach=/Movies/x.mkv&hidden=1
// &type=video|image|audio keeps only files of that kind, folders left out.
// `reach` grows the page until it holds that path, so a client returning to a folder can
// reselect where it was without fetching the pages in between one by one.
func (s *server) list(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	dir, err := clean(q.Get("path"))
	if err != nil {
		http.Error(w, err.Error(), http.StatusBadRequest)
		return
	}
	sortBy := q.Get("sort")
	offset := atoi(q.Get("offset"), 0, 0, 1<<30)
	limit := atoi(q.Get("limit"), 60, 1, 1000)
	hidden := q.Get("hidden") == "1"

	all, err := s.listings.get(s.root, dir, sortBy, hidden)
	if err != nil {
		fail(w, err)
		return
	}
	items, dirs := all.items, all.dirs
	if t := q.Get("type"); t != "" {
		// Filtered per request from the cached listing: a pass over a slice costs less
		// than caching every folder once per kind.
		items, dirs = make([]item, 0, len(all.items)), 0
		for _, it := range all.items {
			if it.Type == t {
				items = append(items, it)
			}
		}
	}
	end := min(len(items), offset+limit)
	if reach := q.Get("reach"); reach != "" {
		for i := end; i < len(items); i++ {
			if items[i].Path == reach {
				end = min(len(items), (i/limit+1)*limit)
				break
			}
		}
	}
	start := min(offset, end)
	writeJSON(w, map[string]any{
		"path":   "/" + strings.TrimPrefix(dir, "."),
		"total":  len(items),
		"dirs":   dirs,
		"offset": start,
		"items":  items[start:end],
	})
}

// GET /api/raw?path=... ServeContent answers Range requests, which is what lets a player seek.
func (s *server) raw(w http.ResponseWriter, r *http.Request) {
	name, err := clean(r.URL.Query().Get("path"))
	if err != nil {
		http.Error(w, err.Error(), http.StatusBadRequest)
		return
	}
	f, err := s.root.Open(name)
	if err != nil {
		fail(w, err)
		return
	}
	defer f.Close()
	st, err := f.Stat()
	if err != nil {
		fail(w, err)
		return
	}
	if st.IsDir() {
		http.Error(w, "is a folder", http.StatusBadRequest)
		return
	}
	if ct := contentType(name); ct != "" {
		w.Header().Set("Content-Type", ct)
	}
	http.ServeContent(w, r, path.Base(name), st.ModTime(), f)
}

// clean turns a client path into one relative to the root. os.Root rejects anything that
// escapes it anyway, symlinks included; this only normalises.
func clean(p string) (string, error) {
	if strings.ContainsRune(p, 0) {
		return "", errors.New("bad path")
	}
	c := strings.TrimPrefix(path.Clean("/"+p), "/")
	if c == "" {
		return ".", nil
	}
	return c, nil
}

func fail(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, fs.ErrNotExist):
		http.Error(w, "not found", http.StatusNotFound)
	case errors.Is(err, fs.ErrPermission):
		http.Error(w, "forbidden", http.StatusForbidden)
	default:
		log.Printf("error: %v", err)
		http.Error(w, "server error", http.StatusInternalServerError)
	}
}

func writeJSON(w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	_ = json.NewEncoder(w).Encode(v)
}

type statusWriter struct {
	http.ResponseWriter
	status int
}

func (w *statusWriter) WriteHeader(code int) {
	w.status = code
	w.ResponseWriter.WriteHeader(code)
}

func logRequests(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		start := time.Now()
		sw := &statusWriter{ResponseWriter: w, status: http.StatusOK}
		next.ServeHTTP(sw, r)
		if r.URL.Path != "/api/health" {
			q := r.URL.Query()
			q.Del("token") // never write the credential to the log
			log.Printf("%s %s?%s %d %s %s", r.Method, r.URL.Path, q.Encode(), sw.status,
				time.Since(start).Round(time.Millisecond), r.Header.Get("Range"))
		}
	})
}

func healthcheck(listen string) int {
	port := listen[strings.LastIndex(listen, ":")+1:]
	c := http.Client{Timeout: 3 * time.Second}
	resp, err := c.Get("http://127.0.0.1:" + port + "/api/health")
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		return 1
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return 1
	}
	return 0
}

func env(k, def string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return def
}

func atoi(s string, def, lo, hi int) int {
	n, err := strconv.Atoi(s)
	if err != nil {
		return def
	}
	return max(lo, min(hi, n))
}

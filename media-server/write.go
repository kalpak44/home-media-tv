package main

import (
	"errors"
	"io/fs"
	"log"
	"net/http"
	"os"
	"path"
	"strings"
	"time"
)

// Writes are off unless MEDIA_WRITE=1, and even then limited to three things: turning a JPEG
// by its orientation tag, renaming within a folder, and moving into the trash. Nothing is
// ever erased outright except by the trash's own clean-up.

const trashDir = ".trash"

func (s *server) writeRoutes(mux *http.ServeMux) {
	mux.Handle("POST /api/rotate", s.auth(s.writable(s.rotate)))
	mux.Handle("POST /api/trash", s.auth(s.writable(s.trash)))
	mux.Handle("POST /api/rename", s.auth(s.writable(s.rename)))
	mux.Handle("GET /api/trash", s.auth(s.trashInfo))
	mux.Handle("DELETE /api/trash", s.auth(s.writable(s.emptyTrash)))
}

func (s *server) writable(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if !s.write {
			http.Error(w, "read-only: start the server with MEDIA_WRITE=1", http.StatusForbidden)
			return
		}
		next(w, r)
	}
}

// POST /api/rotate?path=/x.jpg&dir=cw|ccw
func (s *server) rotate(w http.ResponseWriter, r *http.Request) {
	name, err := clean(r.URL.Query().Get("path"))
	if err != nil || inTrash(name) {
		http.Error(w, "bad path", http.StatusBadRequest)
		return
	}
	ext := strings.ToLower(path.Ext(name))
	if ext != ".jpg" && ext != ".jpeg" {
		http.Error(w, "only JPEG photos can be rotated", http.StatusUnsupportedMediaType)
		return
	}
	f, err := s.root.OpenFile(name, os.O_RDWR, 0)
	if err != nil {
		fail(w, err)
		return
	}
	st, err := f.Stat()
	if err != nil {
		f.Close()
		fail(w, err)
		return
	}
	next, x, rewritten, err := rotatedJPEG(f, st.Size(), r.URL.Query().Get("dir") != "ccw")
	if err != nil {
		f.Close()
		http.Error(w, err.Error(), http.StatusUnprocessableEntity)
		return
	}
	if rewritten == nil {
		// The common case: the tag exists, so two bytes change and the file keeps its inode.
		b := make([]byte, 2)
		x.order.PutUint16(b, uint16(next))
		_, err = f.WriteAt(b, x.valueAt)
		if cerr := f.Close(); err == nil {
			err = cerr
		}
	} else {
		f.Close()
		err = s.replace(name, rewritten, st.Mode().Perm())
	}
	if err != nil {
		fail(w, err)
		return
	}
	log.Printf("rotated %s to orientation %d", name, next)
	writeJSON(w, map[string]any{"orientation": next})
}

// replace writes beside the original and renames over it, so a failure halfway leaves the
// photo as it was rather than truncated.
func (s *server) replace(name string, data []byte, perm fs.FileMode) error {
	tmp := path.Join(path.Dir(name), "."+path.Base(name)+".tmp")
	if err := s.root.WriteFile(tmp, data, perm); err != nil {
		return err
	}
	if err := s.root.Rename(tmp, name); err != nil {
		_ = s.root.Remove(tmp)
		return err
	}
	return nil
}

// POST /api/trash?path=/x.jpg moves a file or folder to /.trash, which listings never show.
func (s *server) trash(w http.ResponseWriter, r *http.Request) {
	name, err := clean(r.URL.Query().Get("path"))
	if err != nil || name == "." || inTrash(name) {
		http.Error(w, "bad path", http.StatusBadRequest)
		return
	}
	st, err := s.root.Stat(name)
	if err != nil {
		fail(w, err)
		return
	}
	_ = st
	if err := s.root.MkdirAll(trashDir, 0o755); err != nil {
		fail(w, err)
		return
	}
	// The timestamp keeps two files of the same name apart and dates the entry for clean-up.
	dest := path.Join(trashDir, time.Now().UTC().Format("20060102-150405.000")+" "+path.Base(name))
	if err := s.root.Rename(name, dest); err != nil {
		fail(w, err)
		return
	}
	log.Printf("trashed %s as %s", name, dest)
	writeJSON(w, map[string]any{"trashed": "/" + dest})
}

// GET /api/trash: what is waiting there, and for how long it is kept.
func (s *server) trashInfo(w http.ResponseWriter, _ *http.Request) {
	files, bytes := 0, int64(0)
	entries, err := s.trashEntries()
	if err != nil && !errors.Is(err, fs.ErrNotExist) {
		fail(w, err)
		return
	}
	for _, e := range entries {
		if info, err := e.Info(); err == nil {
			files++
			bytes += info.Size()
		}
	}
	writeJSON(w, map[string]any{"files": files, "bytes": bytes, "keepDays": s.trashDays, "writable": s.write})
}

// DELETE /api/trash empties it now.
func (s *server) emptyTrash(w http.ResponseWriter, _ *http.Request) {
	n, err := s.purge(0)
	if err != nil {
		fail(w, err)
		return
	}
	writeJSON(w, map[string]any{"removed": n})
}

func (s *server) trashEntries() ([]fs.DirEntry, error) {
	d, err := s.root.Open(trashDir)
	if err != nil {
		return nil, err
	}
	defer d.Close()
	return d.ReadDir(-1)
}

// purge erases trashed files older than maxAge, judged by when they were trashed: the rename
// keeps the file's own mtime, so the age comes from the name's timestamp.
func (s *server) purge(maxAge time.Duration) (int, error) {
	entries, err := s.trashEntries()
	if errors.Is(err, fs.ErrNotExist) {
		return 0, nil
	}
	if err != nil {
		return 0, err
	}
	removed := 0
	for _, e := range entries {
		at, err := time.Parse("20060102-150405.000", strings.SplitN(e.Name(), " ", 2)[0])
		if err != nil || time.Since(at) < maxAge {
			continue
		}
		if err := s.root.RemoveAll(path.Join(trashDir, e.Name())); err != nil {
			log.Printf("trash clean-up: %v", err)
			continue
		}
		removed++
	}
	if removed > 0 {
		log.Printf("trash clean-up removed %d files", removed)
	}
	return removed, nil
}

// purgeLoop empties expired trash at start and then hourly.
func (s *server) purgeLoop(done <-chan struct{}) {
	t := time.NewTicker(time.Hour)
	defer t.Stop()
	for {
		if _, err := s.purge(time.Duration(s.trashDays) * 24 * time.Hour); err != nil {
			log.Printf("trash clean-up: %v", err)
		}
		select {
		case <-done:
			return
		case <-t.C:
		}
	}
}

func inTrash(name string) bool {
	return name == trashDir || strings.HasPrefix(name, trashDir+"/")
}

// POST /api/rename?path=/a/old.mkv&name=new.mkv renames in place; it never moves between
// folders, so a typo cannot send a file somewhere the TV cannot see.
func (s *server) rename(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	name, err := clean(q.Get("path"))
	if err != nil || name == "." || inTrash(name) {
		http.Error(w, "bad path", http.StatusBadRequest)
		return
	}
	to := strings.TrimSpace(q.Get("name"))
	if to == "" || to == "." || to == ".." || strings.ContainsAny(to, "/\\\x00") ||
		strings.HasPrefix(to, ".") || len(to) > 255 {
		http.Error(w, "that name is not allowed", http.StatusBadRequest)
		return
	}
	if _, err := s.root.Stat(name); err != nil {
		fail(w, err)
		return
	}
	dest := path.Join(path.Dir(name), to)
	if dest == name {
		writeJSON(w, map[string]any{"path": "/" + dest})
		return
	}
	// A rename that only changes case is the same file on a case-insensitive disk.
	if _, err := s.root.Lstat(dest); err == nil && !strings.EqualFold(dest, name) {
		http.Error(w, "a file with that name already exists", http.StatusConflict)
		return
	}
	if err := s.root.Rename(name, dest); err != nil {
		fail(w, err)
		return
	}
	log.Printf("renamed %s to %s", name, dest)
	writeJSON(w, map[string]any{"path": "/" + dest})
}

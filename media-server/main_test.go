package main

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
)

func fixture(t *testing.T) (*os.Root, string) {
	t.Helper()
	dir := t.TempDir()
	must := func(err error) {
		if err != nil {
			t.Fatal(err)
		}
	}
	must(os.MkdirAll(filepath.Join(dir, "Shows", "Season 1"), 0o755))
	for i := 1; i <= 130; i++ {
		must(os.WriteFile(filepath.Join(dir, "Shows", fmt.Sprintf("Episode %d.mkv", i)), []byte("x"), 0o644))
	}
	must(os.WriteFile(filepath.Join(dir, "movie.mp4"), []byte("0123456789"), 0o644))
	must(os.WriteFile(filepath.Join(dir, ".hidden"), nil, 0o644))
	must(os.WriteFile(filepath.Join(t.TempDir(), "secret"), []byte("no"), 0o644))
	must(os.Symlink("/etc", filepath.Join(dir, "escape")))
	root, err := os.OpenRoot(dir)
	must(err)
	return root, dir
}

type page struct {
	Total, Dirs, Offset int
	Items               []item
}

func get(t *testing.T, h http.Handler, url string, headers ...string) *httptest.ResponseRecorder {
	t.Helper()
	req := httptest.NewRequest("GET", url, nil)
	for i := 0; i+1 < len(headers); i += 2 {
		req.Header.Set(headers[i], headers[i+1])
	}
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	return rec
}

func TestListPagesNaturallyWithFoldersFirst(t *testing.T) {
	root, _ := fixture(t)
	h := newServer(root, "").routes()

	var p page
	rec := get(t, h, "/api/list?path=/Shows&limit=60")
	if err := json.Unmarshal(rec.Body.Bytes(), &p); err != nil {
		t.Fatal(rec.Code, rec.Body.String())
	}
	if p.Total != 131 || p.Dirs != 1 || len(p.Items) != 60 {
		t.Fatalf("total=%d dirs=%d items=%d", p.Total, p.Dirs, len(p.Items))
	}
	if p.Items[0].Name != "Season 1" || p.Items[1].Name != "Episode 1.mkv" || p.Items[10].Name != "Episode 10.mkv" {
		t.Fatalf("order: %s, %s, %s", p.Items[0].Name, p.Items[1].Name, p.Items[10].Name)
	}
	if p.Items[1].Type != "video" || p.Items[1].Path != "/Shows/Episode 1.mkv" {
		t.Fatalf("item: %+v", p.Items[1])
	}

	rec = get(t, h, "/api/list?path=/Shows&offset=120&limit=60")
	_ = json.Unmarshal(rec.Body.Bytes(), &p)
	if p.Offset != 120 || len(p.Items) != 11 {
		t.Fatalf("last page offset=%d items=%d", p.Offset, len(p.Items))
	}

	// reach grows the first page to the one holding that path.
	rec = get(t, h, "/api/list?path=/Shows&limit=60&reach=/Shows/Episode%20100.mkv")
	_ = json.Unmarshal(rec.Body.Bytes(), &p)
	if len(p.Items) != 120 {
		t.Fatalf("reach: items=%d", len(p.Items))
	}
}

func TestListHidesDotfilesAndEscapingSymlinks(t *testing.T) {
	root, _ := fixture(t)
	h := newServer(root, "").routes()
	var p page
	_ = json.Unmarshal(get(t, h, "/api/list?path=/").Body.Bytes(), &p)
	for _, it := range p.Items {
		if it.Name == ".hidden" || it.Name == "escape" {
			t.Fatalf("listed %s", it.Name)
		}
	}
	_ = json.Unmarshal(get(t, h, "/api/list?path=/&hidden=1").Body.Bytes(), &p)
	found := false
	for _, it := range p.Items {
		found = found || it.Name == ".hidden"
	}
	if !found {
		t.Fatal("hidden=1 left out .hidden")
	}
}

func TestRawStaysInsideTheRoot(t *testing.T) {
	root, _ := fixture(t)
	h := newServer(root, "").routes()
	for _, p := range []string{"../secret", "/../../etc/passwd", "escape/passwd", "%2e%2e/secret"} {
		if rec := get(t, h, "/api/raw?path="+p); rec.Code == http.StatusOK {
			t.Fatalf("%s served: %s", p, rec.Body.String())
		}
	}
}

func TestRawServesRanges(t *testing.T) {
	root, _ := fixture(t)
	h := newServer(root, "").routes()
	rec := get(t, h, "/api/raw?path=/movie.mp4", "Range", "bytes=2-4")
	if rec.Code != http.StatusPartialContent || rec.Body.String() != "234" {
		t.Fatalf("range: %d %q", rec.Code, rec.Body.String())
	}
	if ct := rec.Header().Get("Content-Type"); ct != "video/mp4" {
		t.Fatalf("content type %q", ct)
	}
}

func TestTokenIsRequiredWhenSet(t *testing.T) {
	root, _ := fixture(t)
	h := newServer(root, "s3cret").routes()
	if rec := get(t, h, "/api/list?path=/"); rec.Code != http.StatusUnauthorized {
		t.Fatalf("no token: %d", rec.Code)
	}
	if rec := get(t, h, "/api/list?path=/", "Authorization", "Bearer s3cret"); rec.Code != http.StatusOK {
		t.Fatalf("header token: %d", rec.Code)
	}
	if rec := get(t, h, "/api/raw?path=/movie.mp4&token=s3cret"); rec.Code != http.StatusOK {
		t.Fatalf("query token: %d", rec.Code)
	}
	if rec := get(t, h, "/api/health"); rec.Code != http.StatusOK {
		t.Fatalf("health needs no token: %d", rec.Code)
	}
}

func TestNaturalLess(t *testing.T) {
	cases := [][2]string{{"a2", "a10"}, {"Ep 9", "ep 10"}, {"x", "x1"}, {"007", "8"}, {"Б1", "Б2"}}
	for _, c := range cases {
		if !naturalLess(c[0], c[1]) || naturalLess(c[1], c[0]) {
			t.Errorf("%q < %q", c[0], c[1])
		}
	}
}

func TestListFiltersByKind(t *testing.T) {
	root, _ := fixture(t)
	h := newServer(root, "").routes()
	var p page
	_ = json.Unmarshal(get(t, h, "/api/list?path=/&type=video").Body.Bytes(), &p)
	if p.Total != 1 || p.Dirs != 0 || p.Items[0].Name != "movie.mp4" {
		t.Fatalf("video filter: %+v", p)
	}
	_ = json.Unmarshal(get(t, h, "/api/list?path=/Shows&type=video&limit=10&offset=120").Body.Bytes(), &p)
	if p.Total != 130 || len(p.Items) != 10 || p.Items[0].Type != "video" {
		t.Fatalf("paged filter: total=%d items=%d", p.Total, len(p.Items))
	}
	_ = json.Unmarshal(get(t, h, "/api/list?path=/&type=audio").Body.Bytes(), &p)
	if p.Total != 0 {
		t.Fatalf("audio filter: %+v", p)
	}
}

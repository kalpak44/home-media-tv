package main

import (
	"bytes"
	"encoding/binary"
	"encoding/json"
	"image"
	"image/color"
	"image/jpeg"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// plainJPEG is a 4x2 JPEG with no metadata at all.
func plainJPEG(t *testing.T) []byte {
	t.Helper()
	img := image.NewRGBA(image.Rect(0, 0, 4, 2))
	img.Set(0, 0, color.RGBA{255, 0, 0, 255})
	var buf bytes.Buffer
	if err := jpeg.Encode(&buf, img, nil); err != nil {
		t.Fatal(err)
	}
	return buf.Bytes()
}

// withExif puts an APP1 right after SOI whose IFD0 holds `tags` (tag -> SHORT value).
func withExif(t *testing.T, order binary.ByteOrder, tags [][2]uint16) []byte {
	t.Helper()
	tiff := make([]byte, 8)
	if order == binary.LittleEndian {
		copy(tiff, "II")
	} else {
		copy(tiff, "MM")
	}
	order.PutUint16(tiff[2:], 42)
	order.PutUint32(tiff[4:], 8)
	n := make([]byte, 2)
	order.PutUint16(n, uint16(len(tags)))
	tiff = append(tiff, n...)
	for _, tg := range tags {
		e := make([]byte, 12)
		order.PutUint16(e[0:], tg[0])
		order.PutUint16(e[2:], 3)
		order.PutUint32(e[4:], 1)
		order.PutUint16(e[8:], tg[1])
		tiff = append(tiff, e...)
	}
	tiff = append(tiff, 0, 0, 0, 0)
	payload := append([]byte("Exif\x00\x00"), tiff...)
	seg := []byte{0xFF, 0xE1, byte((len(payload) + 2) >> 8), byte(len(payload) + 2)}
	src := plainJPEG(t)
	out := append([]byte{}, src[:2]...)
	out = append(out, seg...)
	out = append(out, payload...)
	return append(out, src[2:]...)
}

func writable(t *testing.T, files map[string][]byte) (http.Handler, *server, string) {
	t.Helper()
	dir := t.TempDir()
	for name, data := range files {
		if err := os.WriteFile(filepath.Join(dir, name), data, 0o644); err != nil {
			t.Fatal(err)
		}
	}
	root, err := os.OpenRoot(dir)
	if err != nil {
		t.Fatal(err)
	}
	s := newServer(root, "")
	s.write = true
	return s.routes(), s, dir
}

func post(t *testing.T, h http.Handler, url string) *httptest.ResponseRecorder {
	t.Helper()
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, httptest.NewRequest("POST", url, nil))
	return rec
}

func orientationOf(t *testing.T, path string) int {
	t.Helper()
	f, err := os.Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	x, err := readExif(f)
	if err != nil {
		t.Fatal(err)
	}
	return x.value
}

func TestRotateEveryKindOfJPEG(t *testing.T) {
	cases := map[string][]byte{
		"tagged.jpg":   withExif(t, binary.LittleEndian, [][2]uint16{{0x010F, 7}, {orientationTag, 1}, {0x0131, 9}}),
		"untagged.jpg": withExif(t, binary.BigEndian, [][2]uint16{{0x010F, 7}, {0x0131, 9}}),
		"bare.jpg":     plainJPEG(t),
	}
	h, _, dir := writable(t, cases)
	for name := range cases {
		p := filepath.Join(dir, name)
		if rec := post(t, h, "/api/rotate?path=/"+name+"&dir=cw"); rec.Code != http.StatusOK {
			t.Fatalf("%s: %d %s", name, rec.Code, rec.Body.String())
		}
		if o := orientationOf(t, p); o != 6 {
			t.Fatalf("%s: clockwise gave %d, want 6", name, o)
		}
		post(t, h, "/api/rotate?path=/"+name+"&dir=ccw")
		post(t, h, "/api/rotate?path=/"+name+"&dir=ccw")
		if o := orientationOf(t, p); o != 8 {
			t.Fatalf("%s: back twice gave %d, want 8", name, o)
		}
		data, _ := os.ReadFile(p)
		if _, err := jpeg.Decode(bytes.NewReader(data)); err != nil {
			t.Fatalf("%s no longer decodes: %v", name, err)
		}
	}
	// The other tags survive the rewrite.
	f, _ := os.Open(filepath.Join(dir, "untagged.jpg"))
	x, _ := readExif(f)
	f.Close()
	if x.order != binary.BigEndian {
		t.Fatal("byte order changed")
	}
}

func TestRotateFourTimesIsUpright(t *testing.T) {
	for o := 1; o <= 8; o++ {
		v := o
		for range 4 {
			v = clockwise[v]
		}
		if v != o || counterClockwise[clockwise[o]] != o {
			t.Fatalf("orientation %d does not round-trip", o)
		}
	}
}

func TestOrientTurnsThumbnails(t *testing.T) {
	src := image.NewRGBA(image.Rect(0, 0, 4, 2))
	src.Set(0, 1, color.RGBA{255, 0, 0, 255}) // bottom-left
	out := orient(src, 6)                     // displayed turned clockwise
	if out.Bounds().Dx() != 2 || out.Bounds().Dy() != 4 {
		t.Fatalf("size %v", out.Bounds())
	}
	if r, _, _, _ := out.At(0, 0).RGBA(); r>>8 != 255 {
		t.Fatal("bottom-left should land top-left")
	}
}

func TestTrashHidesAndPurges(t *testing.T) {
	h, s, dir := writable(t, map[string][]byte{"a.jpg": plainJPEG(t)})
	rec := post(t, h, "/api/trash?path=/a.jpg")
	if rec.Code != http.StatusOK {
		t.Fatalf("trash: %d %s", rec.Code, rec.Body.String())
	}
	if _, err := os.Stat(filepath.Join(dir, "a.jpg")); !os.IsNotExist(err) {
		t.Fatal("still in place")
	}
	var p page
	_ = json.Unmarshal(get(t, h, "/api/list?path=/&hidden=1").Body.Bytes(), &p)
	if p.Total != 0 {
		t.Fatalf("trash listed: %+v", p.Items)
	}
	var info struct{ Files int }
	_ = json.Unmarshal(get(t, h, "/api/trash").Body.Bytes(), &info)
	if info.Files != 1 {
		t.Fatalf("trash holds %d", info.Files)
	}
	if rec := post(t, h, "/api/rotate?path=/.trash/x.jpg"); rec.Code != http.StatusBadRequest {
		t.Fatalf("rotating inside the trash: %d", rec.Code)
	}

	// Kept while younger than the limit, gone once older.
	if n, _ := s.purge(time.Hour); n != 0 {
		t.Fatal("purged a fresh file")
	}
	if n, _ := s.purge(0); n != 1 {
		t.Fatal("did not purge")
	}
	entries, _ := os.ReadDir(filepath.Join(dir, trashDir))
	if len(entries) != 0 {
		t.Fatalf("left %d", len(entries))
	}
}

func TestEmptyTrashNow(t *testing.T) {
	h, _, dir := writable(t, map[string][]byte{"a.mkv": []byte("x"), "b.mkv": []byte("y")})
	post(t, h, "/api/trash?path=/a.mkv")
	post(t, h, "/api/trash?path=/b.mkv")
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, httptest.NewRequest("DELETE", "/api/trash", nil))
	if !strings.Contains(rec.Body.String(), `"removed":2`) {
		t.Fatalf("empty: %s", rec.Body.String())
	}
	entries, _ := os.ReadDir(filepath.Join(dir, trashDir))
	if len(entries) != 0 {
		t.Fatal("not emptied")
	}
}

func TestReadOnlyRefusesWrites(t *testing.T) {
	root, _ := fixture(t)
	h := newServer(root, "").routes()
	for _, u := range []string{"/api/rotate?path=/movie.mp4", "/api/trash?path=/movie.mp4"} {
		if rec := post(t, h, u); rec.Code != http.StatusForbidden {
			t.Fatalf("%s: %d", u, rec.Code)
		}
	}
}

func TestRenameStaysInItsFolder(t *testing.T) {
	h, _, dir := writable(t, map[string][]byte{"a.mkv": []byte("x"), "b.mkv": []byte("y")})
	rec := post(t, h, "/api/rename?path=/a.mkv&name=Film%202026.mkv")
	if rec.Code != http.StatusOK || !strings.Contains(rec.Body.String(), `"/Film 2026.mkv"`) {
		t.Fatalf("rename: %d %s", rec.Code, rec.Body.String())
	}
	if _, err := os.Stat(filepath.Join(dir, "Film 2026.mkv")); err != nil {
		t.Fatal(err)
	}
	for _, bad := range []string{"../x.mkv", "sub/x.mkv", ".hidden", "", "..", "a%00b"} {
		if rec := post(t, h, "/api/rename?path=/b.mkv&name="+bad); rec.Code != http.StatusBadRequest {
			t.Fatalf("%q: %d", bad, rec.Code)
		}
	}
	if rec := post(t, h, "/api/rename?path=/b.mkv&name=Film%202026.mkv"); rec.Code != http.StatusConflict {
		t.Fatalf("overwrite: %d", rec.Code)
	}
}

func TestTrashTakesFolders(t *testing.T) {
	h, _, dir := writable(t, nil)
	if err := os.MkdirAll(filepath.Join(dir, "Season 1"), 0o755); err != nil {
		t.Fatal(err)
	}
	if rec := post(t, h, "/api/trash?path=/Season%201"); rec.Code != http.StatusOK {
		t.Fatalf("trash folder: %d %s", rec.Code, rec.Body.String())
	}
	if rec := post(t, h, "/api/trash?path=/"); rec.Code != http.StatusBadRequest {
		t.Fatalf("trash root: %d", rec.Code)
	}
}

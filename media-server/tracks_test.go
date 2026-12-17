package main

import (
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
)

func TestTracksReadsMatroskaNames(t *testing.T) {
	data, err := os.ReadFile("testdata/tracks.mkv")
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	if err := os.WriteFile(filepath.Join(dir, "film.mkv"), data, 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "clip.mp4"), []byte("x"), 0o644); err != nil {
		t.Fatal(err)
	}
	root, _ := os.OpenRoot(dir)
	h := newServer(root, "").routes()

	var got struct{ Audio, Subtitles []track }
	if err := json.Unmarshal(get(t, h, "/api/tracks?path=/film.mkv").Body.Bytes(), &got); err != nil {
		t.Fatal(err)
	}
	if len(got.Audio) != 2 || got.Audio[0].Name != "LostFilm" || got.Audio[0].Language != "rus" ||
		got.Audio[0].Codec != "AAC" || got.Audio[1].Language != "eng" {
		t.Fatalf("audio: %+v", got.Audio)
	}
	if len(got.Subtitles) != 2 || got.Subtitles[0].Name != "Forced" || got.Subtitles[1].Language != "eng" {
		t.Fatalf("subtitles: %+v", got.Subtitles)
	}

	// A container this does not read answers empty lists, not an error.
	_ = json.Unmarshal(get(t, h, "/api/tracks?path=/clip.mp4").Body.Bytes(), &got)
	if len(got.Audio) != 0 {
		t.Fatalf("mp4: %+v", got)
	}
}

package main

import (
	"bufio"
	"errors"
	"io"
	"net/http"
	"path"
	"strings"
)

// GET /api/tracks?path=/x.mkv lists a Matroska file's audio and subtitle tracks with their own
// names, in file order, which is also the order the TV's player reports them in. The player
// itself only knows a language code, so a dub studio or a "Forced" track is otherwise lost.
func (s *server) tracks(w http.ResponseWriter, r *http.Request) {
	name, err := clean(r.URL.Query().Get("path"))
	if err != nil {
		http.Error(w, err.Error(), http.StatusBadRequest)
		return
	}
	out := map[string]any{"audio": []track{}, "subtitles": []track{}}
	if ext := strings.ToLower(path.Ext(name)); ext != ".mkv" && ext != ".webm" && ext != ".mka" {
		writeJSON(w, out) // nothing to read; the client falls back to the player's languages
		return
	}
	f, err := s.root.Open(name)
	if err != nil {
		fail(w, err)
		return
	}
	defer f.Close()
	all, err := matroskaTracks(bufio.NewReaderSize(f, 64<<10))
	if err != nil {
		http.Error(w, err.Error(), http.StatusUnprocessableEntity)
		return
	}
	audio, subs := []track{}, []track{}
	for _, t := range all {
		switch t.kind {
		case 2:
			audio = append(audio, t)
		case 0x11:
			subs = append(subs, t)
		}
	}
	writeJSON(w, map[string]any{"audio": audio, "subtitles": subs})
}

type track struct {
	kind     uint64
	Name     string `json:"name"`
	Language string `json:"language"`
	Codec    string `json:"codec"`
}

// EBML element ids this reader cares about.
const (
	idSegment     = 0x18538067
	idTracks      = 0x1654AE6B
	idTrackEntry  = 0xAE
	idTrackType   = 0x83
	idName        = 0x536E
	idLanguage    = 0x22B59C
	idLanguageBCP = 0x22B59D
	idCodecID     = 0x86
	idCluster     = 0x1F43B675
)

// The Tracks element sits in the first few hundred kilobytes; give up rather than read a film.
const maxScan = 16 << 20

// matroskaTracks walks the top of a Matroska file to its Tracks element and reads each entry.
func matroskaTracks(r io.Reader) ([]track, error) {
	lr := &io.LimitedReader{R: r, N: maxScan}
	br := bufio.NewReader(lr)
	// EBML header, skipped whole.
	if id, size, err := element(br); err != nil || id != 0x1A45DFA3 {
		return nil, errors.New("not a Matroska file")
	} else if _, err := io.CopyN(io.Discard, br, int64(size)); err != nil {
		return nil, err
	}
	id, _, err := element(br)
	if err != nil || id != idSegment {
		return nil, errors.New("no Matroska segment")
	}
	// Segment children: skip everything until Tracks; a Cluster means it was not at the top.
	for {
		id, size, err := element(br)
		if err != nil {
			return nil, errors.New("no track list before the media data")
		}
		switch id {
		case idTracks:
			body := make([]byte, size)
			if _, err := io.ReadFull(br, body); err != nil {
				return nil, err
			}
			return trackEntries(body), nil
		case idCluster:
			return nil, errors.New("no track list before the media data")
		default:
			if _, err := io.CopyN(io.Discard, br, int64(size)); err != nil {
				return nil, err
			}
		}
	}
}

func trackEntries(body []byte) []track {
	var out []track
	for _, e := range children(body) {
		if e.id != idTrackEntry {
			continue
		}
		t := track{Language: "eng"} // Matroska's default when the element is absent
		for _, f := range children(e.data) {
			switch f.id {
			case idTrackType:
				t.kind = beUint(f.data)
			case idName:
				t.Name = strings.TrimRight(string(f.data), "\x00")
			case idLanguage:
				t.Language = strings.TrimRight(string(f.data), "\x00")
			case idLanguageBCP:
				if l := strings.TrimRight(string(f.data), "\x00"); l != "" {
					t.Language = l
				}
			case idCodecID:
				t.Codec = codecName(strings.TrimRight(string(f.data), "\x00"))
			}
		}
		out = append(out, t)
	}
	return out
}

// codecName turns a Matroska codec id into what a person reads: "A_EAC3" → "EAC3".
func codecName(id string) string {
	if i := strings.IndexByte(id, '_'); i >= 0 {
		id = id[i+1:]
	}
	if i := strings.IndexByte(id, '/'); i >= 0 {
		id = id[:i]
	}
	return id
}

type ebml struct {
	id   uint64
	data []byte
}

// children splits an element body into its child elements; a truncated tail is dropped.
func children(b []byte) []ebml {
	var out []ebml
	for len(b) > 0 {
		id, n := vint(b, true)
		if n == 0 {
			break
		}
		b = b[n:]
		size, m := vint(b, false)
		if m == 0 || uint64(len(b)-m) < size {
			break
		}
		b = b[m:]
		out = append(out, ebml{id, b[:size]})
		b = b[size:]
	}
	return out
}

// element reads one element header from a stream. An unknown size (all ones) is returned as
// the largest value, which only the Segment uses and which is never skipped.
func element(r *bufio.Reader) (uint64, uint64, error) {
	head, err := r.Peek(1)
	if err != nil {
		return 0, 0, err
	}
	idLen := lengthOf(head[0])
	if idLen == 0 || idLen > 4 {
		return 0, 0, errors.New("bad element id")
	}
	idBytes := make([]byte, idLen)
	if _, err := io.ReadFull(r, idBytes); err != nil {
		return 0, 0, err
	}
	id, _ := vint(idBytes, true)
	head, err = r.Peek(1)
	if err != nil {
		return 0, 0, err
	}
	sizeLen := lengthOf(head[0])
	if sizeLen == 0 {
		return 0, 0, errors.New("bad element size")
	}
	sizeBytes := make([]byte, sizeLen)
	if _, err := io.ReadFull(r, sizeBytes); err != nil {
		return 0, 0, err
	}
	size, _ := vint(sizeBytes, false)
	return id, size, nil
}

func lengthOf(first byte) int {
	for i := 0; i < 8; i++ {
		if first&(0x80>>i) != 0 {
			return i + 1
		}
	}
	return 0
}

// vint decodes an EBML variable-length integer. Ids keep their length marker; sizes drop it.
func vint(b []byte, keepMarker bool) (uint64, int) {
	if len(b) == 0 {
		return 0, 0
	}
	n := lengthOf(b[0])
	if n == 0 || len(b) < n {
		return 0, 0
	}
	v := uint64(b[0])
	if !keepMarker {
		v &= uint64(0xFF >> n)
	}
	allOnes := v == uint64(0xFF>>n)
	for i := 1; i < n; i++ {
		v = v<<8 | uint64(b[i])
		allOnes = allOnes && b[i] == 0xFF
	}
	if !keepMarker && allOnes {
		return ^uint64(0), n
	}
	return v, n
}

func beUint(b []byte) uint64 {
	var v uint64
	for _, c := range b {
		v = v<<8 | uint64(c)
	}
	return v
}

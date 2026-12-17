package main

import (
	"mime"
	"os"
	"path"
	"sort"
	"strings"
	"sync"
	"time"
	"unicode"
)

type item struct {
	Name     string `json:"name"`
	Path     string `json:"path"`
	Dir      bool   `json:"dir"`
	Size     int64  `json:"size"`
	Modified int64  `json:"modified"` // Unix milliseconds
	Type     string `json:"type"`     // dir, video, audio, image or file
	Ext      string `json:"ext"`
}

type listing struct {
	items []item
	dirs  int
	mtime time.Time
	at    time.Time
}

// listingCache keeps a few sorted folders so paging through a large one reads the disk once.
// An entry is reused only while the folder's mtime is unchanged, which catches new downloads.
type listingCache struct {
	mu      sync.Mutex
	entries map[string]*listing
}

const listingCacheSize = 16

func newListingCache() *listingCache {
	return &listingCache{entries: map[string]*listing{}}
}

func (c *listingCache) get(root *os.Root, dir, sortBy string, hidden bool) (*listing, error) {
	st, err := root.Stat(dir)
	if err != nil {
		return nil, err
	}
	key := dir + "\x00" + sortBy + "\x00" + map[bool]string{true: "h"}[hidden]
	c.mu.Lock()
	if l, ok := c.entries[key]; ok && l.mtime.Equal(st.ModTime()) {
		c.mu.Unlock()
		return l, nil
	}
	c.mu.Unlock()

	l, err := read(root, dir, sortBy, hidden)
	if err != nil {
		return nil, err
	}
	l.mtime = st.ModTime()
	c.mu.Lock()
	defer c.mu.Unlock()
	if len(c.entries) >= listingCacheSize {
		var oldest string
		for k, e := range c.entries {
			if oldest == "" || e.at.Before(c.entries[oldest].at) {
				oldest = k
			}
		}
		delete(c.entries, oldest)
	}
	c.entries[key] = l
	return l, nil
}

func read(root *os.Root, dir, sortBy string, hidden bool) (*listing, error) {
	f, err := root.Open(dir)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	entries, err := f.ReadDir(-1)
	if err != nil {
		return nil, err
	}
	base := "/" + strings.TrimPrefix(dir, ".")
	l := &listing{items: make([]item, 0, len(entries)), at: time.Now()}
	for _, e := range entries {
		name := e.Name()
		if (!hidden && strings.HasPrefix(name, ".")) || (dir == "." && name == trashDir) {
			continue
		}
		p := path.Join(base, name)
		st, err := root.Stat(strings.TrimPrefix(p, "/")) // follows symlinks, inside the root only
		if err != nil {
			continue // a dangling or escaping symlink: leave it out
		}
		it := item{Name: name, Path: p, Dir: st.IsDir(), Modified: st.ModTime().UnixMilli()}
		if it.Dir {
			it.Type = "dir"
			l.dirs++
		} else {
			it.Size = st.Size()
			it.Ext = strings.ToLower(path.Ext(name))
			it.Type = kind(it.Ext)
		}
		l.items = append(l.items, it)
	}
	sortItems(l.items, sortBy)
	return l, nil
}

// sortItems puts folders first, then orders by name (naturally), newest or largest.
func sortItems(items []item, by string) {
	sort.SliceStable(items, func(i, j int) bool {
		a, b := items[i], items[j]
		if a.Dir != b.Dir {
			return a.Dir
		}
		switch {
		case by == "date" && a.Modified != b.Modified:
			return a.Modified > b.Modified
		case by == "size" && !a.Dir && a.Size != b.Size:
			return a.Size > b.Size
		}
		return naturalLess(a.Name, b.Name)
	})
}

// naturalLess orders "Episode 2" before "Episode 10", ignoring case.
func naturalLess(a, b string) bool {
	ra, rb := []rune(a), []rune(b)
	i, j := 0, 0
	for i < len(ra) && j < len(rb) {
		if unicode.IsDigit(ra[i]) && unicode.IsDigit(rb[j]) {
			si, sj := i, j
			for i < len(ra) && unicode.IsDigit(ra[i]) {
				i++
			}
			for j < len(rb) && unicode.IsDigit(rb[j]) {
				j++
			}
			na := strings.TrimLeft(string(ra[si:i]), "0")
			nb := strings.TrimLeft(string(rb[sj:j]), "0")
			if len(na) != len(nb) {
				return len(na) < len(nb)
			}
			if na != nb {
				return na < nb
			}
			continue
		}
		ca, cb := unicode.ToLower(ra[i]), unicode.ToLower(rb[j])
		if ca != cb {
			return ca < cb
		}
		i++
		j++
	}
	return len(ra)-i < len(rb)-j
}

var videoExt = map[string]bool{".mkv": true, ".mp4": true, ".m4v": true, ".avi": true, ".mov": true,
	".webm": true, ".ts": true, ".m2ts": true, ".mpg": true, ".mpeg": true, ".wmv": true, ".flv": true}
var audioExt = map[string]bool{".mp3": true, ".flac": true, ".m4a": true, ".aac": true, ".ogg": true,
	".opus": true, ".wav": true, ".wma": true}
var imageExt = map[string]bool{".jpg": true, ".jpeg": true, ".png": true, ".gif": true, ".webp": true,
	".bmp": true, ".heic": true}

func kind(ext string) string {
	switch {
	case videoExt[ext]:
		return "video"
	case audioExt[ext]:
		return "audio"
	case imageExt[ext]:
		return "image"
	}
	return "file"
}

// contentType covers the containers scratch's empty mime database and Go's table both miss;
// a player given application/octet-stream for an .mkv refuses it outright.
func contentType(name string) string {
	switch ext := strings.ToLower(path.Ext(name)); ext {
	case ".mkv":
		return "video/x-matroska"
	case ".mp4", ".m4v":
		return "video/mp4"
	case ".avi":
		return "video/x-msvideo"
	case ".mov":
		return "video/quicktime"
	case ".webm":
		return "video/webm"
	case ".ts", ".m2ts":
		return "video/mp2t"
	case ".mp3":
		return "audio/mpeg"
	case ".flac":
		return "audio/flac"
	case ".m4a":
		return "audio/mp4"
	case ".srt":
		return "application/x-subrip"
	default:
		return mime.TypeByExtension(ext)
	}
}

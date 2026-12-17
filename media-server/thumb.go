package main

import (
	"bytes"
	"container/list"
	"errors"
	"image"
	_ "image/gif"
	"image/jpeg"
	_ "image/png"
	"io"
	"net/http"
	"strconv"
	"sync"
)

const (
	thumbWidth = 480
	// A decoded image costs 4 bytes a pixel; this caps one decode at about 160 MB.
	maxPixels     = 40_000_000
	thumbCacheLen = 256
)

// One decode at a time keeps a burst of thumbnails from multiplying peak memory.
var decodeSlot = make(chan struct{}, 1)

// GET /api/thumb?path=... A 480-pixel-wide JPEG of a JPEG, PNG or GIF image.
func (s *server) thumb(w http.ResponseWriter, r *http.Request) {
	name, err := clean(r.URL.Query().Get("path"))
	if err != nil {
		http.Error(w, err.Error(), http.StatusBadRequest)
		return
	}
	st, err := s.root.Stat(name)
	if err != nil {
		fail(w, err)
		return
	}
	key := name + "\x00" + strconv.FormatInt(st.ModTime().UnixNano(), 10)
	data, ok := s.thumbs.get(key)
	if !ok {
		data, err = s.render(name)
		if err != nil {
			http.Error(w, err.Error(), http.StatusUnsupportedMediaType)
			return
		}
		s.thumbs.put(key, data)
	}
	w.Header().Set("Content-Type", "image/jpeg")
	w.Header().Set("Cache-Control", "max-age=86400")
	_, _ = w.Write(data)
}

func (s *server) render(name string) ([]byte, error) {
	f, err := s.root.Open(name)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	cfg, _, err := image.DecodeConfig(f)
	if err != nil {
		return nil, errors.New("not a JPEG, PNG or GIF image")
	}
	if cfg.Width*cfg.Height > maxPixels {
		return nil, errors.New("image too large to thumbnail")
	}
	orientation := 1
	if x, err := readExif(f); err == nil {
		orientation = x.value
	}
	if _, err := f.Seek(0, io.SeekStart); err != nil {
		return nil, err
	}
	decodeSlot <- struct{}{}
	defer func() { <-decodeSlot }()
	src, _, err := image.Decode(f)
	if err != nil {
		return nil, err
	}
	var buf bytes.Buffer
	if err := jpeg.Encode(&buf, orient(shrink(src, thumbWidth), orientation), &jpeg.Options{Quality: 80}); err != nil {
		return nil, err
	}
	return buf.Bytes(), nil
}

// shrink box-filters src down to `width`, averaging every source pixel that falls in each
// target pixel; nearest-neighbour sampling would alias fine detail into noise.
func shrink(src image.Image, width int) image.Image {
	b := src.Bounds()
	if b.Dx() <= width {
		return src
	}
	height := max(1, b.Dy()*width/b.Dx())
	dst := image.NewRGBA(image.Rect(0, 0, width, height))
	for y := 0; y < height; y++ {
		y0 := b.Min.Y + y*b.Dy()/height
		y1 := max(y0+1, b.Min.Y+(y+1)*b.Dy()/height)
		for x := 0; x < width; x++ {
			x0 := b.Min.X + x*b.Dx()/width
			x1 := max(x0+1, b.Min.X+(x+1)*b.Dx()/width)
			var r, g, bl, n uint64
			for sy := y0; sy < y1; sy++ {
				for sx := x0; sx < x1; sx++ {
					cr, cg, cb, _ := src.At(sx, sy).RGBA()
					r, g, bl, n = r+uint64(cr), g+uint64(cg), bl+uint64(cb), n+1
				}
			}
			i := dst.PixOffset(x, y)
			dst.Pix[i], dst.Pix[i+1], dst.Pix[i+2], dst.Pix[i+3] = uint8(r/n>>8), uint8(g/n>>8), uint8(bl/n>>8), 255
		}
	}
	return dst
}

// thumbCache is a small LRU of encoded thumbnails, about 30 KB each.
type thumbCache struct {
	mu    sync.Mutex
	order *list.List
	byKey map[string]*list.Element
}

type thumbEntry struct {
	key  string
	data []byte
}

func newThumbCache() *thumbCache {
	return &thumbCache{order: list.New(), byKey: map[string]*list.Element{}}
}

func (c *thumbCache) get(key string) ([]byte, bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if e, ok := c.byKey[key]; ok {
		c.order.MoveToFront(e)
		return e.Value.(*thumbEntry).data, true
	}
	return nil, false
}

func (c *thumbCache) put(key string, data []byte) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.byKey[key] = c.order.PushFront(&thumbEntry{key, data})
	if c.order.Len() > thumbCacheLen {
		old := c.order.Back()
		c.order.Remove(old)
		delete(c.byKey, old.Value.(*thumbEntry).key)
	}
}

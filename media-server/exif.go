package main

import (
	"encoding/binary"
	"errors"
	"image"
	"io"
)

// A JPEG is rotated by its EXIF Orientation tag, never by re-encoding: that is lossless,
// keeps every other piece of metadata, and needs no memory for the pixels. Phones, browsers,
// Jellyfin and the TV client all honour the tag.

const orientationTag = 0x0112

// jpegExif locates what a rotation has to change in a JPEG.
type jpegExif struct {
	valueAt   int64 // file offset of the 2-byte Orientation value; -1 when there is no tag
	value     int   // 1 when absent: upright
	order     binary.ByteOrder
	segAt     int64 // file offset of the APP1 Exif marker; -1 when there is no Exif
	segLen    int   // the APP1 length field: payload plus the two length bytes
	insertAt  int64 // where a new APP1 goes when there is none: after SOI and any JFIF APP0
	tiffStart int64
	ifd0      uint32
}

var errNotJPEG = errors.New("not a JPEG")

func readExif(r io.ReaderAt) (*jpegExif, error) {
	b := make([]byte, 4)
	if _, err := r.ReadAt(b[:2], 0); err != nil || b[0] != 0xFF || b[1] != 0xD8 {
		return nil, errNotJPEG
	}
	x := &jpegExif{valueAt: -1, value: 1, segAt: -1, insertAt: 2}
	pos := int64(2)
	for {
		if _, err := r.ReadAt(b[:2], pos); err != nil {
			return nil, err
		}
		if b[0] != 0xFF {
			return nil, errNotJPEG
		}
		if b[1] == 0xFF { // fill byte before a marker
			pos++
			continue
		}
		marker := b[1]
		if marker == 0xDA || marker == 0xD9 { // image data: no metadata past here
			return x, nil
		}
		if _, err := r.ReadAt(b[2:4], pos+2); err != nil {
			return nil, err
		}
		length := int(binary.BigEndian.Uint16(b[2:4]))
		if marker == 0xE0 && pos == x.insertAt {
			x.insertAt = pos + 2 + int64(length)
		}
		if marker == 0xE1 && x.segAt < 0 {
			if ok, err := x.parseApp1(r, pos, length); err != nil {
				return nil, err
			} else if ok {
				return x, nil
			}
		}
		pos += 2 + int64(length)
	}
}

func (x *jpegExif) parseApp1(r io.ReaderAt, pos int64, length int) (bool, error) {
	head := make([]byte, 14)
	if length < 16 {
		return false, nil
	}
	if _, err := r.ReadAt(head, pos+4); err != nil {
		return false, err
	}
	if string(head[:6]) != "Exif\x00\x00" {
		return false, nil
	}
	switch string(head[6:8]) {
	case "II":
		x.order = binary.LittleEndian
	case "MM":
		x.order = binary.BigEndian
	default:
		return false, nil
	}
	x.segAt, x.segLen = pos, length
	x.tiffStart = pos + 10
	x.ifd0 = x.order.Uint32(head[10:14])

	n := make([]byte, 2)
	if _, err := r.ReadAt(n, x.tiffStart+int64(x.ifd0)); err != nil {
		return false, err
	}
	entry := make([]byte, 12)
	for i := range int(x.order.Uint16(n)) {
		at := x.tiffStart + int64(x.ifd0) + 2 + int64(i)*12
		if _, err := r.ReadAt(entry, at); err != nil {
			return false, err
		}
		if x.order.Uint16(entry[0:2]) == orientationTag {
			x.valueAt = at + 8
			x.value = int(x.order.Uint16(entry[8:10]))
			if x.value < 1 || x.value > 8 {
				x.value = 1
			}
			break
		}
	}
	return true, nil
}

// EXIF orientations after turning the picture a quarter clockwise, mirrored ones included.
var clockwise = [9]int{0, 6, 7, 8, 5, 2, 3, 4, 1}
var counterClockwise = [9]int{0, 8, 5, 6, 7, 4, 1, 2, 3}

// rotatedJPEG returns the new orientation and, when the tag could not be patched in place,
// the whole rewritten file. A nil slice means: write the two bytes at x.valueAt.
func rotatedJPEG(r io.ReaderAt, size int64, cw bool) (int, *jpegExif, []byte, error) {
	x, err := readExif(r)
	if err != nil {
		return 0, nil, nil, err
	}
	next := counterClockwise[x.value]
	if cw {
		next = clockwise[x.value]
	}
	if x.valueAt >= 0 {
		return next, x, nil, nil
	}
	data := make([]byte, size)
	if _, err := r.ReadAt(data, 0); err != nil && !errors.Is(err, io.EOF) {
		return 0, nil, nil, err
	}
	if x.segAt < 0 {
		return next, x, insertApp1(data, x.insertAt, next), nil
	}
	out, err := addOrientation(data, x, next)
	return next, x, out, err
}

// insertApp1 adds a minimal Exif segment holding only the orientation.
func insertApp1(data []byte, at int64, value int) []byte {
	seg := []byte{0xFF, 0xE1, 0, 32 + 2}
	seg = append(seg, "Exif\x00\x00MM\x00\x2A\x00\x00\x00\x08"...)
	seg = append(seg, 0, 1) // one IFD0 entry
	seg = append(seg, 0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, byte(value), 0, 0)
	seg = append(seg, 0, 0, 0, 0) // no next IFD
	out := make([]byte, 0, len(data)+len(seg))
	out = append(out, data[:at]...)
	out = append(out, seg...)
	return append(out, data[at:]...)
}

// addOrientation appends a copy of IFD0 with the tag added to the end of the Exif payload
// and repoints the TIFF header at it. Every other offset is relative to the TIFF start and
// stays valid; the old IFD0 is left behind unreferenced.
func addOrientation(data []byte, x *jpegExif, value int) ([]byte, error) {
	o := x.order
	tiff := data[x.tiffStart : x.segAt+2+int64(x.segLen)]
	ifd := tiff[x.ifd0:]
	count := int(o.Uint16(ifd))
	if len(ifd) < 2+count*12+4 {
		return nil, errors.New("truncated Exif")
	}
	entry := make([]byte, 12)
	o.PutUint16(entry[0:], orientationTag)
	o.PutUint16(entry[2:], 3)
	o.PutUint32(entry[4:], 1)
	o.PutUint16(entry[8:], uint16(value))

	newIfd := make([]byte, 2)
	o.PutUint16(newIfd, uint16(count+1))
	placed := false
	for i := range count {
		e := ifd[2+i*12 : 2+i*12+12]
		if !placed && o.Uint16(e) > orientationTag { // IFD entries are sorted by tag
			newIfd, placed = append(newIfd, entry...), true
		}
		newIfd = append(newIfd, e...)
	}
	if !placed {
		newIfd = append(newIfd, entry...)
	}
	newIfd = append(newIfd, ifd[2+count*12:2+count*12+4]...)

	newTiff := append([]byte{}, tiff...)
	if len(newTiff)%2 == 1 {
		newTiff = append(newTiff, 0)
	}
	o.PutUint32(newTiff[4:], uint32(len(newTiff)))
	newTiff = append(newTiff, newIfd...)

	segLen := 2 + 6 + len(newTiff)
	if segLen > 0xFFFF {
		return nil, errors.New("no room for the orientation in this Exif block")
	}
	out := make([]byte, 0, len(data)+len(newIfd)+2)
	out = append(out, data[:x.segAt]...)
	out = append(out, 0xFF, 0xE1, byte(segLen>>8), byte(segLen))
	out = append(out, "Exif\x00\x00"...)
	out = append(out, newTiff...)
	return append(out, data[x.segAt+2+int64(x.segLen):]...), nil
}

// orient turns a decoded image the way its EXIF orientation says to display it.
func orient(src image.Image, o int) image.Image {
	if o <= 1 || o > 8 {
		return src
	}
	b := src.Bounds()
	w, h := b.Dx(), b.Dy()
	dw, dh := w, h
	if o >= 5 {
		dw, dh = h, w
	}
	dst := image.NewRGBA(image.Rect(0, 0, dw, dh))
	for y := range dh {
		for x := range dw {
			var sx, sy int
			switch o {
			case 2:
				sx, sy = w-1-x, y
			case 3:
				sx, sy = w-1-x, h-1-y
			case 4:
				sx, sy = x, h-1-y
			case 5:
				sx, sy = y, x
			case 6:
				sx, sy = y, h-1-x
			case 7:
				sx, sy = w-1-y, h-1-x
			case 8:
				sx, sy = w-1-y, x
			}
			dst.Set(x, y, src.At(b.Min.X+sx, b.Min.Y+sy))
		}
	}
	return dst
}

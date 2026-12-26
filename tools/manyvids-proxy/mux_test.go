package main

import (
	"bytes"
	"encoding/binary"
	"testing"
	"time"
)

func TestIVFMuxerWaitsForKeyframeAndWritesMonotonicTicks(t *testing.T) {
	var out bytes.Buffer
	mux := newIVFWriter(&out)
	t0 := time.Unix(100, 0)
	// A delta before the first keyframe is intentionally dropped.
	if err := mux.Write(videoFrame{data: []byte("pre-delta"), width: 640, height: 360, key: false, received: t0}); err != nil {
		t.Fatal(err)
	}
	if out.Len() != 0 {
		t.Fatal("delta frame before keyframe must not be written")
	}
	if err := mux.Write(videoFrame{data: []byte("key"), width: 640, height: 360, key: true, received: t0}); err != nil {
		t.Fatal(err)
	}
	if err := mux.Write(videoFrame{data: []byte("delta"), width: 640, height: 360, key: false, received: t0.Add(40 * time.Millisecond)}); err != nil {
		t.Fatal(err)
	}
	data := out.Bytes()
	if string(data[:4]) != "DKIF" || string(data[8:12]) != "VP80" {
		t.Fatalf("bad IVF header: %x", data[:16])
	}
	if w, h := binary.LittleEndian.Uint16(data[12:14]), binary.LittleEndian.Uint16(data[14:16]); w != 640 || h != 360 {
		t.Fatalf("bad dimensions: %dx%d", w, h)
	}
	if den, num := binary.LittleEndian.Uint32(data[16:20]), binary.LittleEndian.Uint32(data[20:24]); den != 90000 || num != 1 {
		t.Fatalf("bad time base: %d/%d", num, den)
	}
	offset := 32
	readFrame := func() (size uint32, ticks uint64, payload []byte) {
		size = binary.LittleEndian.Uint32(data[offset : offset+4])
		ticks = binary.LittleEndian.Uint64(data[offset+4 : offset+12])
		payload = data[offset+12 : offset+12+int(size)]
		offset += 12 + int(size)
		return
	}
	size, ticks, payload := readFrame()
	if size != 3 || ticks != 0 || string(payload) != "key" {
		t.Fatalf("unexpected first frame: size=%d ticks=%d payload=%q", size, ticks, payload)
	}
	size, ticks, payload = readFrame()
	if size != 5 || ticks != 3600 || string(payload) != "delta" {
		t.Fatalf("unexpected second frame: size=%d ticks=%d payload=%q", size, ticks, payload)
	}
	if offset != len(data) || mux.frames != 2 {
		t.Fatalf("unexpected trailing data: offset=%d len=%d frames=%d", offset, len(data), mux.frames)
	}
}

func TestIVFMuxerKeepsTicksIncreasing(t *testing.T) {
	var out bytes.Buffer
	mux := newIVFWriter(&out)
	t0 := time.Unix(100, 0)
	for i := 0; i < 3; i++ {
		if err := mux.Write(videoFrame{data: []byte{byte(i)}, width: 320, height: 180, key: i == 0, received: t0}); err != nil {
			t.Fatal(err)
		}
	}
	data := out.Bytes()
	offset := 32
	prev := int64(-1)
	for i := 0; i < 3; i++ {
		size := int(binary.LittleEndian.Uint32(data[offset : offset+4]))
		ticks := int64(binary.LittleEndian.Uint64(data[offset+4 : offset+12]))
		if ticks <= prev {
			t.Fatalf("tick did not increase: prev=%d current=%d", prev, ticks)
		}
		prev = ticks
		offset += 12 + size
	}
}

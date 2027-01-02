package main

import (
	"encoding/binary"
	"errors"
	"io"
	"time"
)

const ivfClockRate = 90000

type videoFrame struct {
	data     []byte
	width    int
	height   int
	key      bool
	received time.Time
}

// ivfWriter turns VP8 access units from Agora's encoded-video callback into the
// IVF framing expected by FFmpeg's `-f ivf` demuxer. The callback does not carry
// reliable timestamps for this channel, so arrival time is mapped to a 90 kHz clock.
type ivfWriter struct {
	w         io.Writer
	started   bool
	startAt   time.Time
	lastTicks int64
	width     int
	height    int
	frames    uint64
}

func newIVFWriter(w io.Writer) *ivfWriter {
	return &ivfWriter{w: w}
}

func (m *ivfWriter) writeFull(data []byte) error {
	for len(data) > 0 {
		n, err := m.w.Write(data)
		if err != nil {
			return err
		}
		if n == 0 {
			return io.ErrShortWrite
		}
		data = data[n:]
	}
	return nil
}

func (m *ivfWriter) writeHeader(width, height int) error {
	if width <= 0 || width > 65535 || height <= 0 || height > 65535 {
		return errors.New("invalid VP8 frame dimensions")
	}
	var header [32]byte
	copy(header[0:4], "DKIF")
	binary.LittleEndian.PutUint16(header[4:6], 0)
	binary.LittleEndian.PutUint16(header[6:8], 32)
	copy(header[8:12], "VP80")
	binary.LittleEndian.PutUint16(header[12:14], uint16(width))
	binary.LittleEndian.PutUint16(header[14:16], uint16(height))
	binary.LittleEndian.PutUint32(header[16:20], ivfClockRate) // time base denominator
	binary.LittleEndian.PutUint32(header[20:24], 1)            // time base numerator
	binary.LittleEndian.PutUint32(header[24:28], 0)            // live stream: frame count unknown
	binary.LittleEndian.PutUint32(header[28:32], 0)
	m.width = width
	m.height = height
	return m.writeFull(header[:])
}

func (m *ivfWriter) Write(frame videoFrame) error {
	if !m.started {
		if !frame.key {
			// A viewer generally receives a keyframe first. If a delta arrives first,
			// wait for a keyframe instead of poisoning FFmpeg with an undecodable prefix.
			return nil
		}
		if err := m.writeHeader(frame.width, frame.height); err != nil {
			return err
		}
		m.started = true
		m.startAt = frame.received
		m.lastTicks = 0
	}
	micros := frame.received.Sub(m.startAt).Microseconds()
	if micros < 0 {
		micros = 0
	}
	ticks := micros * ivfClockRate / 1_000_000
	if ticks <= m.lastTicks && m.frames > 0 {
		ticks = m.lastTicks + 1
	}
	m.lastTicks = ticks
	var prefix [12]byte
	binary.LittleEndian.PutUint32(prefix[0:4], uint32(len(frame.data)))
	binary.LittleEndian.PutUint64(prefix[4:12], uint64(ticks))
	if err := m.writeFull(prefix[:]); err != nil {
		return err
	}
	if err := m.writeFull(frame.data); err != nil {
		return err
	}
	m.frames++
	return nil
}

package main

import (
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"sync"
	"time"
)

type ffmpegProcess struct {
	cmd        *exec.Cmd
	videoWrite *os.File
	audioWrite *os.File
	waitCh     chan error
	exited     chan struct{}
	exitErr    error

	closeOnce sync.Once
}

func (f *ffmpegProcess) wait() error {
	<-f.exited
	return f.exitErr
}

func (f *ffmpegProcess) closeWriters() {
	f.closeOnce.Do(func() {
		_ = f.videoWrite.Close()
		_ = f.audioWrite.Close()
	})
}

func (f *ffmpegProcess) stop() {
	f.closeWriters()
	select {
	case <-f.exited:
		return
	case <-time.After(15 * time.Second):
	}
	if f.cmd.Process != nil {
		_ = f.cmd.Process.Kill()
	}
	<-f.exited
}

func startFFmpeg(opts options, output io.Writer, stderr io.Writer) (*ffmpegProcess, error) {
	videoRead, videoWrite, err := os.Pipe()
	if err != nil {
		return nil, fmt.Errorf("create video pipe: %w", err)
	}
	audioRead, audioWrite, err := os.Pipe()
	if err != nil {
		videoRead.Close()
		videoWrite.Close()
		return nil, fmt.Errorf("create audio pipe: %w", err)
	}

	args := []string{
		"-hide_banner",
		"-nostdin",
		"-loglevel", "warning",
		"-fflags", "+genpts",
		"-f", "ivf", "-i", "pipe:3",
		"-f", "s16le", "-ar", "48000", "-ac", "1", "-i", "pipe:4",
		"-map", "0:v:0", "-map", "1:a:0",
		"-fps_mode", "cfr",
		"-r", "30",
		"-c:v", "libx264",
		"-preset", opts.preset,
		"-tune", "zerolatency",
		"-pix_fmt", "yuv420p",
		"-b:v", fmt.Sprintf("%dk", opts.videoBitrate/1000),
		"-maxrate", fmt.Sprintf("%dk", opts.videoBitrate/1000),
		"-bufsize", fmt.Sprintf("%dk", opts.videoBitrate*2/1000),
		"-g", "60",
		"-keyint_min", "30",
		"-sc_threshold", "0",
		"-c:a", "aac",
		"-b:a", fmt.Sprintf("%dk", opts.audioBitrate/1000),
		"-ar", "48000",
		"-ac", "1",
		"-f", "mpegts",
		"-mpegts_flags", "+resend_headers",
		"-muxdelay", "0.1",
		"-muxpreload", "0.1",
		"pipe:1",
	}
	cmd := exec.Command(opts.ffmpegPath, args...)
	cmd.Stdout = output
	if stderr == nil {
		stderr = os.Stderr
	}
	cmd.Stderr = stderr
	cmd.ExtraFiles = []*os.File{videoRead, audioRead}
	if err := cmd.Start(); err != nil {
		videoRead.Close()
		videoWrite.Close()
		audioRead.Close()
		audioWrite.Close()
		return nil, fmt.Errorf("start ffmpeg (%s): %w", opts.ffmpegPath, err)
	}
	videoRead.Close()
	audioRead.Close()

	ff := &ffmpegProcess{
		cmd:        cmd,
		videoWrite: videoWrite,
		audioWrite: audioWrite,
		waitCh:     make(chan error, 1),
		exited:     make(chan struct{}),
	}
	go func() {
		err := cmd.Wait()
		if err == nil {
			ff.exitErr = nil
		} else {
			ff.exitErr = err
		}
		ff.waitCh <- err
		close(ff.exited)
	}()
	return ff, nil
}

func closeWriteFile(file *os.File) {
	if file == nil {
		return
	}
	if err := file.Close(); err != nil && !errors.Is(err, os.ErrClosed) {
		// The writer goroutine is already unwinding; the process exit path reports
		// the important failure. Do not replace a media error with a close error.
		_ = err
	}
}

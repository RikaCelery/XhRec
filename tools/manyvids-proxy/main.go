package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"os/signal"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	agoraservice "github.com/AgoraIO-Extensions/Agora-Golang-Server-SDK/v2/go_sdk/agoraservice"
)

type options struct {
	roomInput      string
	stdout         bool
	ffmpegPath     string
	preset         string
	videoBitrate   int
	audioBitrate   int
	duration       time.Duration
	startTimeout   time.Duration
	idleTimeout    time.Duration
	stopOnStdinEOF bool
	verbose        bool
}

func parseOptions(args []string) (options, error) {
	var opts options
	fs := flag.NewFlagSet("manyvids-proxy", flag.ContinueOnError)
	fs.SetOutput(os.Stderr)
	fs.StringVar(&opts.roomInput, "url", "", "ManyVids handle or https://www.manyvids.com/live/cam/<handle>")
	fs.BoolVar(&opts.stdout, "stdout", false, "write MPEG-TS to stdout (required)")
	fs.StringVar(&opts.ffmpegPath, "ffmpeg", envOr("FFMPEG_PATH", "ffmpeg"), "ffmpeg executable")
	fs.StringVar(&opts.preset, "preset", "veryfast", "libx264 preset")
	fs.IntVar(&opts.videoBitrate, "video-bitrate", 4_000_000, "H.264 output bitrate in bits per second")
	fs.IntVar(&opts.audioBitrate, "audio-bitrate", 128_000, "AAC output bitrate in bits per second")
	fs.DurationVar(&opts.duration, "duration", 0, "optional recording duration (0 = until stdin EOF or signal)")
	fs.DurationVar(&opts.startTimeout, "start-timeout", 45*time.Second, "time to wait for connection and the first keyframe")
	fs.DurationVar(&opts.idleTimeout, "idle-timeout", 30*time.Second, "stop when no video frame arrives for this long (0 disables)")
	fs.BoolVar(&opts.stopOnStdinEOF, "stop-on-stdin-eof", false, "gracefully stop when stdin is closed by the parent process")
	fs.BoolVar(&opts.verbose, "verbose", false, "write Agora connection and per-stream details to stderr")
	if err := fs.Parse(args); err != nil {
		if errors.Is(err, flag.ErrHelp) {
			return opts, err
		}
		return opts, err
	}
	if fs.NArg() != 0 {
		return opts, fmt.Errorf("unexpected positional arguments: %v", fs.Args())
	}
	if strings.TrimSpace(opts.roomInput) == "" {
		return opts, errors.New("--url is required")
	}
	if !opts.stdout {
		return opts, errors.New("--stdout is required; redirect binary MPEG-TS output to a file or a parent pipe")
	}
	if opts.videoBitrate < 50_000 {
		return opts, errors.New("--video-bitrate must be at least 50000")
	}
	if opts.audioBitrate < 16_000 {
		return opts, errors.New("--audio-bitrate must be at least 16000")
	}
	if opts.startTimeout < time.Second {
		return opts, errors.New("--start-timeout must be at least 1s")
	}
	if opts.duration < 0 {
		return opts, errors.New("--duration must not be negative")
	}
	if opts.idleTimeout < 0 {
		return opts, errors.New("--idle-timeout must not be negative")
	}
	if opts.preset == "" {
		return opts, errors.New("--preset must not be empty")
	}
	return opts, nil
}

func envOr(name, fallback string) string {
	if value := strings.TrimSpace(os.Getenv(name)); value != "" {
		return value
	}
	return fallback
}

func main() {
	os.Exit(runMain())
}

func runMain() int {
	opts, err := parseOptions(os.Args[1:])
	if err != nil {
		if errors.Is(err, flag.ErrHelp) {
			return 0
		}
		fmt.Fprintf(os.Stderr, "[manyvids-proxy] argument error: %v\n", err)
		return 2
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	sigCh := make(chan os.Signal, 2)
	signal.Notify(sigCh, os.Interrupt, syscall.SIGTERM)
	defer signal.Stop(sigCh)
	go func() {
		select {
		case sig := <-sigCh:
			if opts.verbose {
				fmt.Fprintf(os.Stderr, "[manyvids-proxy] received %s, stopping\n", sig)
			}
			cancel()
		case <-ctx.Done():
		}
	}()
	if opts.stopOnStdinEOF {
		go func() {
			_, _ = io.Copy(io.Discard, os.Stdin)
			cancel()
		}()
	}

	if err := runSession(ctx, opts); err != nil {
		fmt.Fprintf(os.Stderr, "[manyvids-proxy] ERROR: %v\n", err)
		return 1
	}
	return 0
}

func runSession(parent context.Context, opts options) error {
	ctx, cancel := context.WithCancel(parent)
	defer cancel()

	var runErr error
	var errOnce sync.Once
	fail := func(err error) {
		if err == nil {
			return
		}
		errOnce.Do(func() {
			runErr = err
			cancel()
		})
	}
	logf := func(format string, args ...any) {
		if opts.verbose {
			fmt.Fprintf(os.Stderr, "[manyvids-proxy] "+format+"\n", args...)
		}
	}

	meeting, handle, err := fetchGuestMeeting(ctx, opts.roomInput)
	if err != nil {
		return err
	}
	logf("ManyVids guest channel found: handle=%s channel=%s uid=%d tokenLength=%d", handle, meeting.ChannelID, meeting.UID, len(meeting.Token))

	ff, err := startFFmpeg(opts)
	if err != nil {
		return err
	}
	normalFinish := false
	defer func() {
		if !normalFinish {
			ff.stop()
		}
	}()

	svcCfg := agoraservice.NewAgoraServiceConfig()
	svcCfg.AppId = manyVidsAppID
	svcCfg.EnableVideo = true
	svcCfg.EnableAudioProcessor = true
	svcCfg.EnableAudioDevice = false
	logPath := filepath.Join(os.TempDir(), fmt.Sprintf("xhrec-manyvids-proxy-%d.log", os.Getpid()))
	svcCfg.LogPath = logPath
	svcCfg.LogSize = 2 * 1024 * 1024
	if ret := agoraservice.Initialize(svcCfg); ret != 0 {
		return fmt.Errorf("Agora Server Gateway Initialize failed: ret=%d", ret)
	}
	defer func() {
		agoraservice.Release()
		if !opts.verbose {
			_ = os.Remove(logPath)
		}
	}()
	logf("Agora Server Gateway initialized on %s/%s", runtime.GOOS, runtime.GOARCH)

	conCfg := agoraservice.RtcConnectionConfig{
		AutoSubscribeAudio: true,
		AutoSubscribeVideo: true,
		ClientRole:         agoraservice.ClientRoleAudience,
		ChannelProfile:     agoraservice.ChannelProfileLiveBroadcasting,
	}
	con := agoraservice.NewRtcConnection(&conCfg)
	if con == nil {
		return errors.New("Agora NewRtcConnection returned nil")
	}
	defer con.Release()

	var shuttingDown atomic.Bool
	videoCh := make(chan videoFrame, 256)
	audioCh := make(chan []byte, 2048)
	keySeen := make(chan struct{})
	var keyOnce sync.Once
	var selectedUIDMu sync.Mutex
	selectedVideoUID := ""
	selectedAudioUID := ""
	var videoFrames atomic.Int64
	var videoBytes atomic.Int64
	var keyFrames atomic.Int64
	var audioChunks atomic.Int64
	var audioBytes atomic.Int64
	var lastVideoNS atomic.Int64

	connObs := &agoraservice.RtcConnectionObserver{
		OnConnected: func(_ *agoraservice.RtcConnection, info *agoraservice.RtcConnectionInfo, reason int) {
			logf("EVENT connected channel=%s state=%d reason=%d", info.ChannelId, info.State, reason)
		},
		OnConnecting: func(_ *agoraservice.RtcConnection, _ *agoraservice.RtcConnectionInfo, reason int) {
			logf("EVENT connecting reason=%d", reason)
		},
		OnReconnecting: func(_ *agoraservice.RtcConnection, _ *agoraservice.RtcConnectionInfo, reason int) {
			logf("EVENT reconnecting reason=%d", reason)
		},
		OnReconnected: func(_ *agoraservice.RtcConnection, _ *agoraservice.RtcConnectionInfo, reason int) {
			logf("EVENT reconnected reason=%d", reason)
		},
		OnConnectionLost: func(_ *agoraservice.RtcConnection, _ *agoraservice.RtcConnectionInfo) {
			logf("EVENT connection lost (SDK auto-reconnect continues)")
		},
		OnConnectionFailure: func(_ *agoraservice.RtcConnection, _ *agoraservice.RtcConnectionInfo, errCode int) {
			if !shuttingDown.Load() {
				fail(fmt.Errorf("Agora connection failure: code=%d", errCode))
			}
		},
		OnDisconnected: func(_ *agoraservice.RtcConnection, _ *agoraservice.RtcConnectionInfo, reason int) {
			if !shuttingDown.Load() {
				fail(fmt.Errorf("Agora disconnected unexpectedly: reason=%d", reason))
			} else {
				logf("EVENT disconnected reason=%d", reason)
			}
		},
		OnUserJoined: func(_ *agoraservice.RtcConnection, uid string) { logf("EVENT user joined uid=%s", uid) },
		OnUserLeft: func(_ *agoraservice.RtcConnection, uid string, reason int) {
			logf("EVENT user left uid=%s reason=%d", uid, reason)
		},
		OnError: func(_ *agoraservice.RtcConnection, errCode int, msg string) {
			logf("EVENT Agora error code=%d msg=%s", errCode, msg)
		},
		OnTokenPrivilegeWillExpire: func(_ *agoraservice.RtcConnection, _ string) {
			logf("EVENT token will expire; guest token refresh is handled by restarting the proxy session")
		},
		OnTokenPrivilegeDidExpire: func(_ *agoraservice.RtcConnection) {
			if !shuttingDown.Load() {
				fail(errors.New("Agora guest token expired"))
			}
		},
	}
	if ret := con.RegisterObserver(connObs); ret != 0 {
		return fmt.Errorf("RegisterObserver failed: ret=%d", ret)
	}
	localUser := con.GetLocalUser()
	if localUser == nil {
		return errors.New("Agora local user is nil")
	}
	localObs := &agoraservice.LocalUserObserver{
		OnUserVideoTrackSubscribed: func(_ *agoraservice.LocalUser, uid string, _ *agoraservice.VideoTrackInfo, _ *agoraservice.RemoteVideoTrack) {
			logf("EVENT video track subscribed uid=%s", uid)
		},
		OnUserAudioTrackSubscribed: func(_ *agoraservice.LocalUser, uid string, _ *agoraservice.RemoteAudioTrack) {
			logf("EVENT audio track subscribed uid=%s", uid)
		},
	}
	if ret := localUser.RegisterLocalUserObserver(localObs); ret != 0 {
		return fmt.Errorf("RegisterLocalUserObserver failed: ret=%d", ret)
	}

	videoObs := &agoraservice.VideoEncodedFrameObserver{
		OnEncodedVideoFrame: func(uid string, imageBuffer []byte, info *agoraservice.EncodedVideoFrameInfo) bool {
			if info.CodecType != agoraservice.VideoCodecTypeVp8 {
				fail(fmt.Errorf("unsupported remote video codec: %d (expected VP8)", info.CodecType))
				return false
			}
			selectedUIDMu.Lock()
			if selectedVideoUID == "" {
				selectedVideoUID = uid
				logf("Forwarding VP8 video from uid=%s (%dx%d)", uid, info.Width, info.Height)
			}
			mine := selectedVideoUID == uid
			selectedUIDMu.Unlock()
			if !mine {
				return true
			}
			now := time.Now()
			frame := videoFrame{
				data:     imageBuffer,
				width:    info.Width,
				height:   info.Height,
				key:      info.FrameType == agoraservice.VideoFrameTypeKeyFrame,
				received: now,
			}
			select {
			case videoCh <- frame:
				videoFrames.Add(1)
				videoBytes.Add(int64(len(imageBuffer)))
				if frame.key {
					keyFrames.Add(1)
				}
				lastVideoNS.Store(now.UnixNano())
			case <-ctx.Done():
				return false
			}
			return true
		},
	}
	if ret := localUser.RegisterVideoEncodedFrameObserver(videoObs); ret != 0 {
		return fmt.Errorf("RegisterVideoEncodedFrameObserver failed: ret=%d", ret)
	}
	if ret := localUser.SetPlaybackAudioFrameBeforeMixingParameters(1, 48000); ret != 0 {
		return fmt.Errorf("SetPlaybackAudioFrameBeforeMixingParameters failed: ret=%d", ret)
	}
	audioObs := &agoraservice.AudioFrameObserver{
		OnPlaybackAudioFrameBeforeMixing: func(_ *agoraservice.LocalUser, _ string, uid string, frame *agoraservice.AudioFrame, _ agoraservice.VadState, _ *agoraservice.AudioFrame) bool {
			if frame.SamplesPerSec != 48000 || frame.Channels != 1 || frame.BytesPerSample != 2 {
				fail(fmt.Errorf("unexpected PCM format: rate=%d channels=%d bytesPerSample=%d", frame.SamplesPerSec, frame.Channels, frame.BytesPerSample))
				return false
			}
			selectedUIDMu.Lock()
			if selectedAudioUID == "" {
				selectedAudioUID = uid
				logf("Forwarding PCM audio from uid=%s", uid)
			}
			mine := selectedAudioUID == uid
			selectedUIDMu.Unlock()
			if !mine {
				return true
			}
			select {
			case audioCh <- frame.Buffer:
				audioChunks.Add(1)
				audioBytes.Add(int64(len(frame.Buffer)))
			case <-ctx.Done():
				return false
			}
			return true
		},
	}
	if ret := localUser.RegisterAudioFrameObserver(audioObs, 0, nil); ret != 0 {
		return fmt.Errorf("RegisterAudioFrameObserver failed: ret=%d", ret)
	}

	var writers sync.WaitGroup
	writers.Add(2)
	go func() {
		defer writers.Done()
		defer closeWriteFile(ff.videoWrite)
		muxer := newIVFWriter(ff.videoWrite)
		for frame := range videoCh {
			if err := muxer.Write(frame); err != nil {
				fail(fmt.Errorf("write IVF/VP8 pipe: %w", err))
				return
			}
			if muxer.started {
				keyOnce.Do(func() { close(keySeen) })
			}
		}
	}()
	go func() {
		defer writers.Done()
		defer closeWriteFile(ff.audioWrite)
		select {
		case <-keySeen:
		case <-ctx.Done():
			return
		}
		for buffer := range audioCh {
			if len(buffer) == 0 {
				continue
			}
			if _, err := ff.audioWrite.Write(buffer); err != nil {
				fail(fmt.Errorf("write PCM pipe: %w", err))
				return
			}
		}
	}()

	go func() {
		err := <-ff.waitCh
		if err != nil && ctx.Err() == nil {
			fail(fmt.Errorf("ffmpeg exited early: %w", err))
		}
	}()
	go func() {
		timer := time.NewTimer(opts.startTimeout)
		defer timer.Stop()
		select {
		case <-keySeen:
		case <-ctx.Done():
		case <-timer.C:
			fail(fmt.Errorf("no remote video keyframe within %s", opts.startTimeout))
		}
	}()
	if opts.duration > 0 {
		go func() {
			select {
			case <-keySeen:
			case <-ctx.Done():
				return
			}
			timer := time.NewTimer(opts.duration)
			defer timer.Stop()
			select {
			case <-timer.C:
				cancel()
			case <-ctx.Done():
			}
		}()
	}
	if opts.idleTimeout > 0 {
		go func() {
			select {
			case <-keySeen:
			case <-ctx.Done():
				return
			}
			ticker := time.NewTicker(time.Second)
			defer ticker.Stop()
			for {
				select {
				case now := <-ticker.C:
					last := lastVideoNS.Load()
					if last > 0 && now.Sub(time.Unix(0, last)) > opts.idleTimeout {
						fail(fmt.Errorf("no video frame for %s", opts.idleTimeout))
						return
					}
				case <-ctx.Done():
					return
				}
			}
		}()
	}

	uid := strconv.FormatUint(uint64(meeting.UID), 10)
	logf("Connecting to Agora channel %s as audience uid=%s", meeting.ChannelID, uid)
	if ret := con.Connect(meeting.Token, meeting.ChannelID, uid); ret != 0 {
		fail(fmt.Errorf("Agora Connect failed: ret=%d", ret))
	}

	<-ctx.Done()
	shuttingDown.Store(true)

	// Stop callbacks first, then disconnect; the SDK and native threads are no longer
	// touched after their observers are unregistered.
	_ = localUser.UnregisterVideoEncodedFrameObserver()
	_ = localUser.UnregisterAudioFrameObserver()
	_ = localUser.UnregisterLocalUserObserver()
	_ = con.Disconnect()
	_ = con.UnregisterObserver()

	close(videoCh)
	close(audioCh)
	writers.Wait()
	ff.stop()
	normalFinish = true

	if ff.exitErr != nil && runErr == nil {
		runErr = fmt.Errorf("ffmpeg exited with error: %w", ff.exitErr)
	}
	fmt.Fprintf(os.Stderr,
		"[manyvids-proxy] finished handle=%s videoFrames=%d keyFrames=%d audioChunks=%d videoBytes=%d audioBytes=%d\n",
		handle, videoFrames.Load(), keyFrames.Load(), audioChunks.Load(), videoBytes.Load(), audioBytes.Load(),
	)
	if runErr != nil {
		return runErr
	}
	if videoFrames.Load() == 0 {
		return errors.New("proxy stopped before receiving any video frame")
	}
	return nil
}

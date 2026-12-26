package main

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"runtime"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	agoraservice "github.com/AgoraIO-Extensions/Agora-Golang-Server-SDK/v2/go_sdk/agoraservice"
)

type options struct {
	listen       string
	apiToken     string
	ffmpegPath   string
	preset       string
	videoBitrate int
	audioBitrate int
	startTimeout time.Duration
	idleTimeout  time.Duration
	verbose      bool
}

func parseOptions(args []string) (options, error) {
	var opts options
	fs := flag.NewFlagSet("manyvids-proxy", flag.ContinueOnError)
	fs.SetOutput(os.Stderr)
	fs.StringVar(&opts.listen, "listen", envOr("MANYVIDS_PROXY_LISTEN", "0.0.0.0:8091"), "HTTP listen address")
	fs.StringVar(&opts.apiToken, "api-token", os.Getenv("MANYVIDS_PROXY_TOKEN"), "optional Bearer token required for /v1 endpoints")
	fs.StringVar(&opts.ffmpegPath, "ffmpeg", envOr("FFMPEG_PATH", "ffmpeg"), "ffmpeg executable")
	fs.StringVar(&opts.preset, "preset", "veryfast", "libx264 preset")
	fs.IntVar(&opts.videoBitrate, "video-bitrate", 4_000_000, "H.264 output bitrate in bits per second")
	fs.IntVar(&opts.audioBitrate, "audio-bitrate", 128_000, "AAC output bitrate in bits per second")
	fs.DurationVar(&opts.startTimeout, "start-timeout", 45*time.Second, "time to wait for connection and the first keyframe")
	fs.DurationVar(&opts.idleTimeout, "idle-timeout", 30*time.Second, "stop when no video frame arrives for this long (0 disables)")
	fs.BoolVar(&opts.verbose, "verbose", false, "write Agora connection and per-stream details to stderr")
	if err := fs.Parse(args); err != nil {
		return opts, err
	}
	if fs.NArg() != 0 {
		return opts, fmt.Errorf("unexpected positional arguments: %v", fs.Args())
	}
	if strings.TrimSpace(opts.listen) == "" {
		return opts, errors.New("--listen must not be empty")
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

type daemon struct {
	opts      options
	startedAt time.Time

	mu       sync.RWMutex
	sessions map[string]*session
}

type session struct {
	id         string
	urlInput   string
	handle     string
	createdAt  time.Time
	ctx        context.Context
	cancel     context.CancelFunc
	done       chan struct{}
	finishOnce sync.Once

	videoFrames atomic.Int64
	videoBytes  atomic.Int64
	keyFrames   atomic.Int64
	audioChunks atomic.Int64
	audioBytes  atomic.Int64

	mu        sync.RWMutex
	state     string
	errMsg    string
	startedAt time.Time
	endedAt   time.Time
}

func newSession(parent context.Context, id, urlInput, handle string) *session {
	ctx, cancel := context.WithCancel(parent)
	return &session{
		id:        id,
		urlInput:  urlInput,
		handle:    handle,
		createdAt: time.Now(),
		ctx:       ctx,
		cancel:    cancel,
		done:      make(chan struct{}),
		state:     "starting",
	}
}

func (s *session) setState(state string, err error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.state = state
	if err != nil {
		s.errMsg = err.Error()
	} else if state != "error" {
		s.errMsg = ""
	}
	if state == "streaming" && s.startedAt.IsZero() {
		s.startedAt = time.Now()
	}
	if (state == "ended" || state == "error") && s.endedAt.IsZero() {
		s.endedAt = time.Now()
	}
}

func (s *session) finish(err error) {
	s.finishOnce.Do(func() {
		if err != nil {
			s.setState("error", err)
		} else {
			s.setState("ended", nil)
		}
		close(s.done)
	})
}

func (s *session) summary() map[string]any {
	s.mu.RLock()
	defer s.mu.RUnlock()
	result := map[string]any{
		"id":           s.id,
		"url":          s.urlInput,
		"handle":       s.handle,
		"state":        s.state,
		"error":        s.errMsg,
		"created_at":   s.createdAt.UTC().Format(time.RFC3339Nano),
		"video_frames": s.videoFrames.Load(),
		"key_frames":   s.keyFrames.Load(),
		"audio_chunks": s.audioChunks.Load(),
		"video_bytes":  s.videoBytes.Load(),
		"audio_bytes":  s.audioBytes.Load(),
	}
	if !s.startedAt.IsZero() {
		result["started_at"] = s.startedAt.UTC().Format(time.RFC3339Nano)
	}
	if !s.endedAt.IsZero() {
		result["ended_at"] = s.endedAt.UTC().Format(time.RFC3339Nano)
	}
	return result
}

func (d *daemon) addSession(s *session) {
	d.mu.Lock()
	defer d.mu.Unlock()
	// Completed diagnostics are useful for a while, but should not grow forever.
	cutoff := time.Now().Add(-time.Hour)
	for id, existing := range d.sessions {
		existing.mu.RLock()
		finished := !existing.endedAt.IsZero() && existing.endedAt.Before(cutoff)
		existing.mu.RUnlock()
		if finished {
			delete(d.sessions, id)
		}
	}
	d.sessions[s.id] = s
}

func (d *daemon) getSession(id string) *session {
	d.mu.RLock()
	defer d.mu.RUnlock()
	return d.sessions[id]
}

func (d *daemon) listSessions() []map[string]any {
	d.mu.RLock()
	list := make([]*session, 0, len(d.sessions))
	for _, s := range d.sessions {
		list = append(list, s)
	}
	d.mu.RUnlock()
	sort.Slice(list, func(i, j int) bool { return list[i].createdAt.Before(list[j].createdAt) })
	result := make([]map[string]any, 0, len(list))
	for _, s := range list {
		result = append(result, s.summary())
	}
	return result
}

func (d *daemon) cancelAll() {
	d.mu.RLock()
	list := make([]*session, 0, len(d.sessions))
	for _, s := range d.sessions {
		list = append(list, s)
	}
	d.mu.RUnlock()
	for _, s := range list {
		s.cancel()
	}
}

type flushWriter struct {
	w http.ResponseWriter
	f http.Flusher
}

func (fw *flushWriter) Write(p []byte) (int, error) {
	n, err := fw.w.Write(p)
	if err == nil && fw.f != nil {
		fw.f.Flush()
	}
	return n, err
}

// ffmpeg reports EPIPE when an HTTP client goes away. That is an expected stop,
// not an error worth logging; only suppress ffmpeg stderr after cancellation.
type conditionalWriter struct {
	ctx context.Context
	dst io.Writer
}

func (w *conditionalWriter) Write(p []byte) (int, error) {
	if w.ctx.Err() != nil {
		return len(p), nil
	}
	return w.dst.Write(p)
}

func writeJSON(w http.ResponseWriter, status int, value any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(value)
}

func writeAPIError(w http.ResponseWriter, status int, message string) {
	writeJSON(w, status, map[string]any{"error": message})
}

func randomID() string {
	var bytes [12]byte
	if _, err := rand.Read(bytes[:]); err != nil {
		return fmt.Sprintf("%d", time.Now().UnixNano())
	}
	return hex.EncodeToString(bytes[:])
}

func (d *daemon) authorized(w http.ResponseWriter, r *http.Request) bool {
	if d.opts.apiToken == "" {
		return true
	}
	if r.Header.Get("Authorization") != "Bearer "+d.opts.apiToken {
		writeAPIError(w, http.StatusUnauthorized, "unauthorized")
		return false
	}
	return true
}

func (d *daemon) routes() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", d.handleHealth)
	mux.HandleFunc("GET /v1/stream", d.handleStream)
	mux.HandleFunc("GET /v1/streams", d.handleList)
	mux.HandleFunc("GET /v1/streams/{id}", d.handleStatus)
	mux.HandleFunc("DELETE /v1/streams/{id}", d.handleDelete)
	return mux
}

func (d *daemon) handleHealth(w http.ResponseWriter, _ *http.Request) {
	d.mu.RLock()
	total := len(d.sessions)
	active := 0
	for _, s := range d.sessions {
		s.mu.RLock()
		if s.endedAt.IsZero() {
			active++
		}
		s.mu.RUnlock()
	}
	d.mu.RUnlock()
	writeJSON(w, http.StatusOK, map[string]any{
		"status":     "ok",
		"service":    "manyvids-proxy",
		"started_at": d.startedAt.UTC().Format(time.RFC3339Nano),
		"sessions":   total,
		"active":     active,
	})
}

func (d *daemon) handleList(w http.ResponseWriter, r *http.Request) {
	if !d.authorized(w, r) {
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"streams": d.listSessions()})
}

func (d *daemon) handleStatus(w http.ResponseWriter, r *http.Request) {
	if !d.authorized(w, r) {
		return
	}
	s := d.getSession(r.PathValue("id"))
	if s == nil {
		writeAPIError(w, http.StatusNotFound, "stream not found")
		return
	}
	writeJSON(w, http.StatusOK, s.summary())
}

func (d *daemon) handleDelete(w http.ResponseWriter, r *http.Request) {
	if !d.authorized(w, r) {
		return
	}
	s := d.getSession(r.PathValue("id"))
	if s == nil {
		writeAPIError(w, http.StatusNotFound, "stream not found")
		return
	}
	s.cancel()
	select {
	case <-s.done:
		writeJSON(w, http.StatusOK, s.summary())
	case <-time.After(5 * time.Second):
		writeAPIError(w, http.StatusAccepted, "stop requested")
	case <-r.Context().Done():
	}
}

func (d *daemon) handleStream(w http.ResponseWriter, r *http.Request) {
	if !d.authorized(w, r) {
		return
	}
	roomInput := strings.TrimSpace(r.URL.Query().Get("url"))
	if roomInput == "" {
		writeAPIError(w, http.StatusBadRequest, "missing url query parameter")
		return
	}
	meeting, handle, err := fetchGuestMeeting(r.Context(), roomInput)
	if err != nil {
		status := http.StatusBadGateway
		if errors.Is(err, context.Canceled) {
			return
		}
		writeAPIError(w, status, "ManyVids room is not available: "+err.Error())
		return
	}

	id := randomID()
	// The request context stops the session when the HTTP client disconnects;
	// session.cancel also stops it from DELETE or daemon shutdown.
	s := newSession(r.Context(), id, roomInput, handle)
	d.addSession(s)

	flusher, _ := w.(http.Flusher)
	w.Header().Set("Content-Type", "video/mp2t")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("X-ManyVids-Stream-Id", id)
	w.WriteHeader(http.StatusOK)
	if flusher != nil {
		flusher.Flush()
	}
	if d.opts.verbose {
		fmt.Fprintf(os.Stderr, "[manyvids-proxy] stream %s started handle=%s\n", id, handle)
	}
	err = d.runStream(s.ctx, s, meeting, handle, &flushWriter{w: w, f: flusher})
	s.finish(err)
	s.cancel()
	if err != nil {
		fmt.Fprintf(os.Stderr, "[manyvids-proxy] stream %s failed handle=%s: %v\n", id, handle, err)
	} else if d.opts.verbose {
		fmt.Fprintf(os.Stderr, "[manyvids-proxy] stream %s ended handle=%s\n", id, handle)
	}
}

func main() {
	os.Exit(runDaemon(os.Args[1:]))
}

func runDaemon(args []string) int {
	opts, err := parseOptions(args)
	if err != nil {
		if errors.Is(err, flag.ErrHelp) {
			return 0
		}
		fmt.Fprintf(os.Stderr, "[manyvids-proxy] argument error: %v\n", err)
		return 2
	}
	if _, err := exec.LookPath(opts.ffmpegPath); err != nil {
		fmt.Fprintf(os.Stderr, "[manyvids-proxy] ffmpeg not found (%s): %v\n", opts.ffmpegPath, err)
		return 1
	}

	svcCfg := agoraservice.NewAgoraServiceConfig()
	svcCfg.AppId = manyVidsAppID
	svcCfg.EnableVideo = true
	svcCfg.EnableAudioProcessor = true
	svcCfg.EnableAudioDevice = false
	logPath := filepath.Join(os.TempDir(), fmt.Sprintf("xhrec-manyvids-proxy-%d.log", os.Getpid()))
	svcCfg.LogPath = logPath
	svcCfg.LogSize = 4 * 1024 * 1024
	if ret := agoraservice.Initialize(svcCfg); ret != 0 {
		fmt.Fprintf(os.Stderr, "[manyvids-proxy] Agora Server Gateway Initialize failed: ret=%d\n", ret)
		return 1
	}
	defer func() {
		agoraservice.Release()
		if !opts.verbose {
			_ = os.Remove(logPath)
		}
	}()

	d := &daemon{opts: opts, startedAt: time.Now(), sessions: make(map[string]*session)}
	server := &http.Server{
		Addr:              opts.listen,
		Handler:           d.routes(),
		ReadHeaderTimeout: 10 * time.Second,
	}
	errCh := make(chan error, 1)
	go func() {
		fmt.Fprintf(os.Stderr, "[manyvids-proxy] Agora Server Gateway %s/%s; listening on %s\n", runtime.GOOS, runtime.GOARCH, opts.listen)
		err := server.ListenAndServe()
		if err != nil && !errors.Is(err, http.ErrServerClosed) {
			errCh <- err
		}
	}()

	sigCh := make(chan os.Signal, 2)
	signal.Notify(sigCh, os.Interrupt, syscall.SIGTERM)
	defer signal.Stop(sigCh)
	select {
	case err := <-errCh:
		fmt.Fprintf(os.Stderr, "[manyvids-proxy] HTTP server failed: %v\n", err)
		d.cancelAll()
		return 1
	case sig := <-sigCh:
		fmt.Fprintf(os.Stderr, "[manyvids-proxy] received %s, shutting down\n", sig)
		d.cancelAll()
		ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
		defer cancel()
		if err := server.Shutdown(ctx); err != nil {
			fmt.Fprintf(os.Stderr, "[manyvids-proxy] shutdown: %v\n", err)
			return 1
		}
		return 0
	}
}

// runStream owns one room's capture pipeline. The caller has already obtained
// the ManyVids guest meeting and initialized the process-wide Agora service.
func (d *daemon) runStream(parent context.Context, sess *session, meeting guestMeeting, handle string, output io.Writer) error {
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
		if d.opts.verbose {
			fmt.Fprintf(os.Stderr, "[manyvids-proxy %s] "+format+"\n", append([]any{sess.id}, args...)...)
		}
	}

	ff, err := startFFmpeg(d.opts, output, &conditionalWriter{ctx: ctx, dst: os.Stderr})
	if err != nil {
		return err
	}
	normalFinish := false
	defer func() {
		if !normalFinish {
			ff.stop()
		}
	}()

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
			logf("EVENT token will expire; caller can restart the stream session")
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
				sess.videoFrames.Add(1)
				sess.videoBytes.Add(int64(len(imageBuffer)))
				if frame.key {
					sess.keyFrames.Add(1)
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
				sess.audioChunks.Add(1)
				sess.audioBytes.Add(int64(len(frame.Buffer)))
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
				keyOnce.Do(func() {
					sess.setState("streaming", nil)
					close(keySeen)
				})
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
		timer := time.NewTimer(d.opts.startTimeout)
		defer timer.Stop()
		select {
		case <-keySeen:
		case <-ctx.Done():
		case <-timer.C:
			fail(fmt.Errorf("no remote video keyframe within %s", d.opts.startTimeout))
		}
	}()
	if d.opts.idleTimeout > 0 {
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
					if last > 0 && now.Sub(time.Unix(0, last)) > d.opts.idleTimeout {
						fail(fmt.Errorf("no video frame for %s", d.opts.idleTimeout))
						return
					}
				case <-ctx.Done():
					return
				}
			}
		}()
	}

	uid := fmt.Sprintf("%d", meeting.UID)
	logf("Connecting to Agora channel %s as audience uid=%s", meeting.ChannelID, uid)
	if ret := con.Connect(meeting.Token, meeting.ChannelID, uid); ret != 0 {
		fail(fmt.Errorf("Agora Connect failed: ret=%d", ret))
	}

	<-ctx.Done()
	shuttingDown.Store(true)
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

	if runErr != nil {
		return runErr
	}
	if sess.videoFrames.Load() == 0 {
		return errors.New("stream stopped before receiving any video frame")
	}
	if d.opts.verbose {
		fmt.Fprintf(os.Stderr,
			"[manyvids-proxy %s] finished handle=%s videoFrames=%d keyFrames=%d audioChunks=%d\n",
			sess.id, handle, sess.videoFrames.Load(), sess.keyFrames.Load(), sess.audioChunks.Load(),
		)
	}
	return nil
}

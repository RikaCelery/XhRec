package main

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

func newTestDaemon() *daemon {
	return &daemon{
		opts:      options{apiToken: "secret"},
		startedAt: time.Now(),
		sessions:  make(map[string]*session),
	}
}

func TestDaemonRequiresBearerTokenForAPI(t *testing.T) {
	d := newTestDaemon()
	req := httptest.NewRequest(http.MethodGet, "/v1/streams", nil)
	rec := httptest.NewRecorder()
	d.routes().ServeHTTP(rec, req)
	if rec.Code != http.StatusUnauthorized {
		t.Fatalf("status=%d want 401", rec.Code)
	}

	req = httptest.NewRequest(http.MethodGet, "/v1/streams", nil)
	req.Header.Set("Authorization", "Bearer secret")
	rec = httptest.NewRecorder()
	d.routes().ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("authorized status=%d want 200: %s", rec.Code, rec.Body.String())
	}
}

func TestDaemonHealthAndSessionStatus(t *testing.T) {
	d := newTestDaemon()
	s := newSession(context.Background(), "abc", "ignored-handle", "handle")
	d.addSession(s)
	s.videoFrames.Add(12)
	s.keyFrames.Add(1)
	s.finish(nil)

	rec := httptest.NewRecorder()
	d.routes().ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/v1/streams/abc", nil))
	if rec.Code != http.StatusUnauthorized {
		t.Fatalf("status without token=%d want 401", rec.Code)
	}
	req := httptest.NewRequest(http.MethodGet, "/v1/streams/abc", nil)
	req.Header.Set("Authorization", "Bearer secret")
	rec = httptest.NewRecorder()
	d.routes().ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("status=%d: %s", rec.Code, rec.Body.String())
	}
	var body map[string]any
	if err := json.Unmarshal(rec.Body.Bytes(), &body); err != nil {
		t.Fatal(err)
	}
	if body["state"] != "ended" || body["video_frames"] != float64(12) {
		t.Fatalf("unexpected session status: %#v", body)
	}

	rec = httptest.NewRecorder()
	d.routes().ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/healthz", nil))
	if rec.Code != http.StatusOK {
		t.Fatalf("health status=%d", rec.Code)
	}
}

func TestDaemonDeleteCancelsSession(t *testing.T) {
	d := newTestDaemon()
	s := newSession(context.Background(), "abc", "ignored-handle", "handle")
	d.addSession(s)
	go func() {
		<-s.ctx.Done()
		s.finish(nil)
	}()
	req := httptest.NewRequest(http.MethodDelete, "/v1/streams/abc", nil)
	req.Header.Set("Authorization", "Bearer secret")
	rec := httptest.NewRecorder()
	d.routes().ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("delete status=%d: %s", rec.Code, rec.Body.String())
	}
	if s.ctx.Err() == nil {
		t.Fatal("session context was not cancelled")
	}
}

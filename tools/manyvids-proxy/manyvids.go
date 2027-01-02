package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"time"
)

const manyVidsAppID = "07af9cc5c9cd4cf7bf0b730a72997902"

const browserUserAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) " +
	"AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36"

type guestMeeting struct {
	IsHost    bool   `json:"isHost"`
	ChannelID string `json:"channelId"`
	Token     string `json:"rtc"`
	UID       uint32 `json:"uid"`
	Expires   int64  `json:"expires"`
}

var (
	validHandle = regexp.MustCompile(`^[a-zA-Z0-9_.-]+$`)
	livePath    = regexp.MustCompile(`^/live/cam/([a-zA-Z0-9_.-]+)/?$`)
)

func normalizeRoomURL(input string) (roomURL, handle string, err error) {
	trimmed := strings.TrimSpace(input)
	if trimmed == "" {
		return "", "", errors.New("empty ManyVids handle or room URL")
	}
	if !strings.Contains(trimmed, "://") && !strings.ContainsAny(trimmed, "/?#") {
		if !validHandle.MatchString(trimmed) {
			return "", "", fmt.Errorf("invalid ManyVids handle: %q", input)
		}
		handle = strings.ToLower(trimmed)
		return "https://www.manyvids.com/live/cam/" + handle, handle, nil
	}
	u, err := url.Parse(trimmed)
	if err != nil {
		return "", "", fmt.Errorf("parse ManyVids room URL: %w", err)
	}
	if u.Scheme != "https" || !strings.EqualFold(u.Hostname(), "www.manyvids.com") {
		return "", "", fmt.Errorf("room URL must use https://www.manyvids.com: %q", input)
	}
	match := livePath.FindStringSubmatch(u.Path)
	if match == nil {
		return "", "", fmt.Errorf("room URL must be https://www.manyvids.com/live/cam/<handle>: %q", input)
	}
	handle = strings.ToLower(match[1])
	return "https://www.manyvids.com/live/cam/" + handle, handle, nil
}

func extractGuestMeeting(html string) (guestMeeting, error) {
	var meeting guestMeeting
	marker := strings.Index(html, "meetingInfo")
	if marker < 0 {
		return meeting, errors.New("page has no meetingInfo (room may be offline or blocked)")
	}
	region := html[marker:]
	if len(region) > 8192 {
		region = region[:8192]
	}
	region = strings.ReplaceAll(region, `\"`, `"`)
	pos := len("meetingInfo")
	if pos < len(region) && region[pos] == '"' {
		pos++
	}
	for pos < len(region) && (region[pos] == ' ' || region[pos] == '\t' || region[pos] == '\r' || region[pos] == '\n') {
		pos++
	}
	if pos >= len(region) || region[pos] != ':' {
		return meeting, errors.New("malformed meetingInfo field")
	}
	pos++
	for pos < len(region) && (region[pos] == ' ' || region[pos] == '\t' || region[pos] == '\r' || region[pos] == '\n') {
		pos++
	}
	if pos >= len(region) || region[pos] != '{' {
		return meeting, errors.New("meetingInfo is not an object")
	}
	start := pos
	depth := 0
	inString := false
	escaped := false
	for ; pos < len(region); pos++ {
		ch := region[pos]
		if inString {
			if escaped {
				escaped = false
			} else if ch == '\\' {
				escaped = true
			} else if ch == '"' {
				inString = false
			}
			continue
		}
		switch ch {
		case '"':
			inString = true
		case '{':
			depth++
		case '}':
			depth--
			if depth == 0 {
				if err := json.Unmarshal([]byte(region[start:pos+1]), &meeting); err != nil {
					return guestMeeting{}, fmt.Errorf("decode meetingInfo: %w", err)
				}
				if meeting.IsHost {
					return guestMeeting{}, errors.New("refusing host meetingInfo; a guest viewer token is required")
				}
				if meeting.ChannelID == "" || meeting.Token == "" || meeting.UID == 0 {
					return guestMeeting{}, errors.New("meetingInfo missing channelId, rtc token, or uid")
				}
				return meeting, nil
			}
		}
	}
	return guestMeeting{}, errors.New("meetingInfo object is not closed")
}

func fetchGuestMeeting(ctx context.Context, input string) (guestMeeting, string, error) {
	roomURL, handle, err := normalizeRoomURL(input)
	if err != nil {
		return guestMeeting{}, "", err
	}
	client := &http.Client{Timeout: 20 * time.Second}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, roomURL, nil)
	if err != nil {
		return guestMeeting{}, handle, err
	}
	req.Header.Set("User-Agent", browserUserAgent)
	req.Header.Set("Accept", "text/html,application/xhtml+xml")
	req.Header.Set("Accept-Language", "en-US,en;q=0.9")
	req.Header.Set("Cache-Control", "no-cache")
	resp, err := client.Do(req)
	if err != nil {
		return guestMeeting{}, handle, fmt.Errorf("fetch ManyVids room page: %w", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return guestMeeting{}, handle, fmt.Errorf("ManyVids room page returned HTTP %d", resp.StatusCode)
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, 8<<20))
	if err != nil {
		return guestMeeting{}, handle, fmt.Errorf("read ManyVids room page: %w", err)
	}
	meeting, err := extractGuestMeeting(string(body))
	if err != nil {
		return guestMeeting{}, handle, err
	}
	return meeting, handle, nil
}

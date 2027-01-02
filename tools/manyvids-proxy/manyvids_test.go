package main

import (
	"strings"
	"testing"
)

func TestNormalizeRoomURL(t *testing.T) {
	cases := []struct {
		in     string
		handle string
	}{
		{"Abbymora", "abbymora"},
		{"https://www.manyvids.com/live/cam/Mixed_Case/?utm_source=x#frag", "mixed_case"},
	}
	for _, tc := range cases {
		roomURL, handle, err := normalizeRoomURL(tc.in)
		if err != nil {
			t.Fatalf("normalizeRoomURL(%q): %v", tc.in, err)
		}
		if handle != tc.handle {
			t.Fatalf("normalizeRoomURL(%q) handle=%q want %q", tc.in, handle, tc.handle)
		}
		if !strings.HasPrefix(roomURL, "https://www.manyvids.com/live/cam/") {
			t.Fatalf("unexpected room URL: %q", roomURL)
		}
	}
	for _, bad := range []string{"http://www.manyvids.com/live/cam/abc", "https://example.com/live/cam/abc", "not a handle", ""} {
		if _, _, err := normalizeRoomURL(bad); err == nil {
			t.Fatalf("normalizeRoomURL(%q) should fail", bad)
		}
	}
}

func TestExtractGuestMeetingEscapedRSC(t *testing.T) {
	html := `<script>self.__next_f.push([1,"{\"meetingInfo\":{\"isHost\":false,\"isMobile\":false,\"channelId\":\"abc\",\"rtc\":\"token-xyz\",\"uid\":42,\"expires\":86400000},\"other\":1}"])</script>`
	meeting, err := extractGuestMeeting(html)
	if err != nil {
		t.Fatal(err)
	}
	if meeting.IsHost || meeting.ChannelID != "abc" || meeting.Token != "token-xyz" || meeting.UID != 42 {
		t.Fatalf("unexpected meeting: %+v", meeting)
	}
}

func TestExtractGuestMeetingRejectsHostOrMissingToken(t *testing.T) {
	host := `{"meetingInfo":{"isHost":true,"channelId":"abc","rtc":"token","uid":42}}`
	if _, err := extractGuestMeeting(host); err == nil {
		t.Fatal("host token must be rejected")
	}
	missing := `{"meetingInfo":{"isHost":false,"channelId":"abc","uid":42}}`
	if _, err := extractGuestMeeting(missing); err == nil {
		t.Fatal("missing token must be rejected")
	}
	if _, err := extractGuestMeeting(`<html>offline</html>`); err == nil {
		t.Fatal("missing meetingInfo must be rejected")
	}
}

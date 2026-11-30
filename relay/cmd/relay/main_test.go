package main

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

const (
	testDesktop  = "example-desktop-token-with-32-bytes"
	testPhone    = "example-phone-token-with-32-bytes"
	testDownload = "example-download-token-with-32-bytes"
)

func testRelay() *relay {
	h := newRelay(sha256.Sum256([]byte(testDesktop)), sha256.Sum256([]byte(testPhone)))
	h.allowMultiPhone = false
	return h
}

func connect(t testing.TB, server, side, token string) *websocket.Conn {
	t.Helper()
	conn := dial(t, server, side)
	if err := conn.WriteJSON(map[string]string{"token": token}); err != nil {
		t.Fatal(err)
	}
	return conn
}

func dial(t testing.TB, server, side string) *websocket.Conn {
	t.Helper()
	conn, _, err := websocket.DefaultDialer.Dial("ws"+strings.TrimPrefix(server, "http")+"/v1/"+side, nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = conn.Close() })
	return conn
}

func receive(t testing.TB, conn *websocket.Conn, want []byte) {
	t.Helper()
	if err := conn.SetReadDeadline(time.Now().Add(3 * time.Second)); err != nil {
		t.Fatal(err)
	}
	typ, got, err := conn.ReadMessage()
	if err != nil {
		t.Fatal(err)
	}
	if typ != websocket.TextMessage || !bytes.Equal(got, want) {
		t.Fatalf("unexpected frame type=%d, bytes=%d; want a text frame with %d bytes", typ, len(got), len(want))
	}
}

func transmit(t testing.TB, conn *websocket.Conn, payload []byte) {
	t.Helper()
	if err := conn.WriteMessage(websocket.TextMessage, payload); err != nil {
		t.Fatal(err)
	}
}

func expectClose(t *testing.T, conn *websocket.Conn, code int) {
	t.Helper()
	_ = conn.SetReadDeadline(time.Now().Add(3 * time.Second))
	_, _, err := conn.ReadMessage()
	if !websocket.IsCloseError(err, code) {
		t.Fatalf("want WebSocket close %d, got %v", code, err)
	}
}

func sealed(payloadBytes int, whitespace bool) []byte {
	value := base64.StdEncoding.EncodeToString(bytes.Repeat([]byte{99}, payloadBytes))
	if whitespace {
		return []byte(" {\n \"sealed\" : \"" + value + "\" } ")
	}
	return []byte(`{"sealed":"` + value + `"}`)
}

func TestEnvelopeValidationCompatibility(t *testing.T) {
	valid := sealed(30, false)
	escapedKey := bytes.Replace(valid, []byte("sealed"), []byte(`sea\u006ced`), 1)
	escapedValue := bytes.Replace(valid, []byte("Y"), []byte(`\u0059`), 1)
	badPadding := bytes.Replace(valid, []byte("Y2Nj"), []byte("Y==="), 1)
	cases := []struct {
		name string
		raw  []byte
		ok   bool
	}{
		{"compact", valid, true},
		{"whitespace", sealed(31, true), true},
		{"escaped key", escapedKey, true},
		{"escaped value", escapedValue, true},
		{"two padding bytes", sealed(31, false), true},
		{"embedded padding", badPadding, false},
		{"wrong member", bytes.Replace(valid, []byte("sealed"), []byte("token"), 1), false},
		{"duplicate member", append(append([]byte{}, valid[:len(valid)-1]...), valid[1:]...), false},
		{"extra member", append(append([]byte{}, valid[:len(valid)-1]...), []byte(`,"other":"value"}`)...), false},
		{"trailing value", append(append([]byte{}, valid...), []byte(" null")...), false},
		{"short", sealed(27, false), false},
	}
	for _, check := range cases {
		t.Run(check.name, func(t *testing.T) {
			if got := validEnvelope(check.raw); got != check.ok {
				t.Fatalf("validEnvelope returned %t, want %t", got, check.ok)
			}
		})
	}
}

func BenchmarkValidateAttachmentEnvelope(b *testing.B) {
	raw := sealed(512*1024, false)
	b.Run("compact", func(b *testing.B) {
		b.SetBytes(int64(len(raw)))
		b.ReportAllocs()
		for b.Loop() {
			if !validEnvelope(raw) {
				b.Fatal("valid compact envelope rejected")
			}
		}
	})
	b.Run("decoder", func(b *testing.B) {
		b.SetBytes(int64(len(raw)))
		b.ReportAllocs()
		for b.Loop() {
			value, ok := decodeField(raw, "sealed")
			if !ok || !validBase64(value) {
				b.Fatal("valid envelope rejected by decoder")
			}
		}
	})
}

func TestRelayPreservesFramesAndPresence(t *testing.T) {
	server := httptest.NewServer(router(testRelay(), "", nil))
	defer server.Close()

	pc := connect(t, server.URL, "desktop", testDesktop)
	receive(t, pc, readyMessage)
	receive(t, pc, offlineMessage)
	payload := sealed(113, true)
	transmit(t, pc, payload)
	receive(t, pc, peerOffline)

	mobile := connect(t, server.URL, "phone", testPhone)
	receive(t, mobile, readyMessage)
	receive(t, mobile, onlineMessage)
	receive(t, pc, onlineMessage)

	for i := range 16 {
		out := sealed(28+i, i%2 == 0)
		transmit(t, mobile, out)
		receive(t, pc, out)
	}
	transmit(t, pc, payload)
	receive(t, mobile, payload)
	transmit(t, pc, sealed(4<<20, false))
	receive(t, mobile, sealed(4<<20, false))

	if err := mobile.Close(); err != nil {
		t.Fatal(err)
	}
	receive(t, pc, offlineMessage)
}

func TestMultiplePhonesSharePresenceAndFrames(t *testing.T) {
	hub := newRelay(sha256.Sum256([]byte(testDesktop)), sha256.Sum256([]byte(testPhone)))
	if !hub.allowMultiPhone {
		t.Fatal("multi-phone mode should be enabled by default")
	}
	server := httptest.NewServer(router(hub, "", nil))
	defer server.Close()
	pc := connect(t, server.URL, "desktop", testDesktop)
	receive(t, pc, readyMessage)
	receive(t, pc, []byte(`{"type":"peer","online":false,"count":0}`))
	mobiles := make([]*websocket.Conn, 0, maxPhones)
	for i := range maxPhones {
		mobile := connect(t, server.URL, "phone", testPhone)
		receive(t, mobile, readyMessage)
		receive(t, mobile, onlineMessage)
		receive(t, pc, hub.presenceFrame(desktop, i+1))
		mobiles = append(mobiles, mobile)
	}
	extra := connect(t, server.URL, "phone", testPhone)
	receive(t, extra, readyMessage)
	expectClose(t, extra, websocket.CloseTryAgainLater)
	payload := sealed(200, false)
	transmit(t, pc, payload)
	for _, mobile := range mobiles {
		receive(t, mobile, payload)
		transmit(t, mobile, payload)
		receive(t, pc, payload)
	}
	for i, mobile := range mobiles {
		_ = mobile.Close()
		receive(t, pc, hub.presenceFrame(desktop, len(mobiles)-i-1))
	}
}

func TestSlowPhoneDoesNotInterruptOtherPhones(t *testing.T) {
	hub := newRelay(sha256.Sum256([]byte(testDesktop)), sha256.Sum256([]byte(testPhone)))
	hub.queueEntries = 1
	pc, slow, healthy := hub.newSocket(desktop, nil), hub.newSocket(phone, nil), hub.newSocket(phone, nil)
	hub.join(pc)
	hub.join(slow)
	hub.join(healthy)
	if !slow.enqueue([]byte("queued")) {
		t.Fatal("could not enqueue fixture")
	}
	first := []byte("first")
	hub.forward(pc, first)
	if data := <-healthy.out; !bytes.Equal(data, first) {
		t.Fatal("healthy phone missed the first frame")
	}
	select {
	case <-slow.done:
	default:
		t.Fatal("slow phone was not disconnected")
	}
	if len(pc.out) != 0 || <-pc.presence != 1 {
		t.Fatal("desktop should still have one available phone")
	}
}

func TestRoleTokenAndReplacement(t *testing.T) {
	server := httptest.NewServer(router(testRelay(), "", nil))
	defer server.Close()
	expectClose(t, connect(t, server.URL, "desktop", testPhone), websocket.ClosePolicyViolation)
	expectClose(t, connect(t, server.URL, "phone", testDesktop), websocket.ClosePolicyViolation)

	pc := connect(t, server.URL, "desktop", testDesktop)
	receive(t, pc, readyMessage)
	receive(t, pc, offlineMessage)

	phone1 := connect(t, server.URL, "phone", testPhone)
	receive(t, phone1, readyMessage)
	receive(t, phone1, onlineMessage)
	receive(t, pc, onlineMessage)
	phone2 := connect(t, server.URL, "phone", testPhone)
	receive(t, phone2, readyMessage)
	receive(t, phone2, onlineMessage)

	expectClose(t, phone1, websocket.CloseGoingAway)
	payload := sealed(616, true)
	transmit(t, phone2, payload)
	receive(t, pc, payload)
	transmit(t, phone2, []byte(`{"sealed":"1234;=`+"\n"+`"}`))
	expectClose(t, phone2, websocket.ClosePolicyViolation)
	receive(t, pc, offlineMessage)
}

func TestOversizedAndUnexpectedEnvelopes(t *testing.T) {
	server := httptest.NewServer(router(testRelay(), "", nil))
	defer server.Close()
	pc := connect(t, server.URL, "desktop", testDesktop)
	receive(t, pc, readyMessage)
	receive(t, pc, offlineMessage)
	invalid := append(append([]byte{}, sealed(40, false)...), []byte("{}")...)
	transmit(t, pc, invalid)
	expectClose(t, pc, websocket.ClosePolicyViolation)
	pc = connect(t, server.URL, "desktop", testDesktop)
	receive(t, pc, readyMessage)
	receive(t, pc, offlineMessage)
	// Gorilla may reset a connection before a complete oversized message is written.
	_ = pc.WriteMessage(websocket.TextMessage, bytes.Repeat([]byte{'A'}, maxWireBytes+1))
	expectClose(t, pc, websocket.CloseMessageTooBig)
}

func TestQueueLimits(t *testing.T) {
	hub := testRelay()
	socket := hub.newSocket(desktop, nil)
	block := make([]byte, 8<<20)
	if !socket.enqueue(block) || !socket.enqueue(block) || socket.enqueue([]byte{1}) {
		t.Fatal("did not enforce the aggregate queued bytes limit")
	}
	entries := hub.newSocket(phone, nil)
	for range maxQueueEntries {
		if !entries.enqueue([]byte{1}) {
			t.Fatal("unexpected queue rejection")
		}
	}
	if entries.enqueue([]byte{2}) {
		t.Fatal("did not enforce the queued messages limit")
	}
}

func challenge(t *testing.T, server, role string) (*websocket.Conn, string) {
	t.Helper()
	conn := dial(t, server, role)
	transmit(t, conn, []byte(`{"type":"hello"}`))
	_ = conn.SetReadDeadline(time.Now().Add(3 * time.Second))
	var frame struct{ Type, Nonce string }
	if err := conn.ReadJSON(&frame); err != nil {
		t.Fatal(err)
	}
	nonce, err := base64.RawURLEncoding.DecodeString(frame.Nonce)
	if frame.Type != "challenge" || err != nil || len(nonce) != 32 {
		t.Fatal("wrong challenge frame")
	}
	return conn, frame.Nonce
}

func prove(t *testing.T, conn *websocket.Conn, role, nonce, token string) {
	t.Helper()
	key := sha256.Sum256([]byte(token))
	mac := hmac.New(sha256.New, key[:])
	_, _ = io.WriteString(mac, "codex-remote-lan-v1:"+role+":"+nonce)
	response := map[string]string{"type": "authenticate", "proof": hex.EncodeToString(mac.Sum(nil))}
	if err := conn.WriteJSON(response); err != nil {
		t.Fatal(err)
	}
}

func TestChallengeOnlyRelayAuthenticatesRolesAndRejectsReplay(t *testing.T) {
	hub := testRelay()
	hub.requireChallenge = true
	server := httptest.NewServer(router(hub, "", nil))
	defer server.Close()

	expectClose(t, connect(t, server.URL, "desktop", testDesktop), websocket.ClosePolicyViolation)
	pc, first := challenge(t, server.URL, "desktop")
	prove(t, pc, "desktop", first, testDesktop)
	receive(t, pc, readyMessage)
	receive(t, pc, offlineMessage)

	replayed, second := challenge(t, server.URL, "desktop")
	if first == second {
		t.Fatal("challenge repeated on a new connection")
	}
	prove(t, replayed, "desktop", first, testDesktop)
	expectClose(t, replayed, websocket.ClosePolicyViolation)
	wrongRole, nonce := challenge(t, server.URL, "phone")
	prove(t, wrongRole, "desktop", nonce, testPhone)
	expectClose(t, wrongRole, websocket.ClosePolicyViolation)

	mobile, nonce := challenge(t, server.URL, "phone")
	prove(t, mobile, "phone", nonce, testPhone)
	receive(t, mobile, readyMessage)
	receive(t, mobile, onlineMessage)
	receive(t, pc, onlineMessage)
	transmit(t, mobile, []byte(`{"type":"ping"}`))
	receive(t, mobile, pongMessage)
	payload := sealed(3072, false)
	transmit(t, mobile, payload)
	receive(t, pc, payload)
	transmit(t, pc, payload)
	receive(t, mobile, payload)
}

func TestBurstWhilePhoneIsNotReading(t *testing.T) {
	hub := testRelay()
	// Hold the receiving writer completely idle and check every burst entry.
	blocked := hub.newSocket(phone, nil)
	for i := range 300 {
		if !blocked.enqueue(sealed(128+i, false)) {
			t.Fatalf("queue rejected burst event %d", i)
		}
	}
	if blocked.peakEntries != 300 {
		t.Fatal("did not account for the queue high-water mark")
	}

	server := httptest.NewServer(router(hub, "", nil))
	defer server.Close()
	pc := connect(t, server.URL, "desktop", testDesktop)
	receive(t, pc, readyMessage)
	receive(t, pc, offlineMessage)
	mobile := connect(t, server.URL, "phone", testPhone)
	receive(t, mobile, readyMessage)
	receive(t, mobile, onlineMessage)
	receive(t, pc, onlineMessage)

	for i := range 300 {
		transmit(t, pc, sealed(8192+3*i, false))
	}
	for i := range 300 {
		receive(t, mobile, sealed(8192+3*i, false))
	}
}

func TestGracefulShutdownClosesBothRolesAndPendingHandshakes(t *testing.T) {
	hub := testRelay()
	configureSecondPair(t, hub)
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = listener.Close() })
	ctx, stop := context.WithCancel(context.Background())
	defer stop()
	done := make(chan error, 1)
	go func() { done <- serve(ctx, &http.Server{Handler: router(hub, "", nil)}, listener, hub) }()
	url := "http://" + listener.Addr().String()
	pc := connect(t, url, "desktop", testDesktop)
	receive(t, pc, readyMessage)
	receive(t, pc, offlineMessage)
	mobile := connect(t, url, "phone", testPhone)
	receive(t, mobile, readyMessage)
	receive(t, mobile, onlineMessage)
	receive(t, pc, onlineMessage)
	otherPC := connect(t, url, "desktop", secondDesktop)
	receive(t, otherPC, readyMessage)
	receive(t, otherPC, offlineMessage)
	otherMobile := connect(t, url, "phone", secondPhone)
	receive(t, otherMobile, readyMessage)
	receive(t, otherMobile, onlineMessage)
	receive(t, otherPC, onlineMessage)
	pending, _ := challenge(t, url, "phone")

	started := time.Now()
	stop()
	for _, conn := range []*websocket.Conn{pc, mobile, otherPC, otherMobile, pending} {
		expectClose(t, conn, websocket.CloseGoingAway)
	}
	if time.Since(started) >= time.Second {
		t.Fatal("clients did not see shutdown within a second")
	}
	select {
	case err := <-done:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(time.Second):
		t.Fatal("HTTP server did not shut down")
	}
}

func TestQueueConfigurationAndBrowserOrigin(t *testing.T) {
	t.Setenv("RELAY_MAX_QUEUE_ENTRIES", "333")
	t.Setenv("RELAY_REQUIRE_CHALLENGE", "1")
	hub := testRelay()
	if err := hub.configure(); err != nil || cap(hub.newSocket(desktop, nil).out) != 333 || !hub.requireChallenge {
		t.Fatalf("relay option not applied: %v", err)
	}
	for _, value := range []string{"0", "4097", "abc"} {
		t.Setenv("RELAY_MAX_QUEUE_ENTRIES", value)
		if err := testRelay().configure(); err == nil {
			t.Fatal("accepted invalid queue option")
		}
	}

	server := httptest.NewServer(router(hub, "", nil))
	defer server.Close()
	url := "ws" + strings.TrimPrefix(server.URL, "http") + "/v1/desktop"
	for _, origin := range []string{"", "null", server.URL, "https://example.invalid"} {
		conn, response, err := websocket.DefaultDialer.Dial(url, http.Header{"Origin": {origin}})
		if conn != nil {
			_ = conn.Close()
			t.Fatal("browser-origin WebSocket was accepted")
		}
		if response != nil {
			_ = response.Body.Close()
		}
		if err == nil || response == nil || response.StatusCode != http.StatusForbidden {
			t.Fatalf("want server to reject browser Origin, got %v", err)
		}
	}
}

func TestHealthAndProtectedArtifact(t *testing.T) {
	dir := t.TempDir()
	output := []byte("verified fixture")
	if err := os.WriteFile(filepath.Join(dir, "codex-remote-android.apk"), output, 0600); err != nil {
		t.Fatal(err)
	}
	digest := sha256.Sum256([]byte(testDownload))
	server := httptest.NewServer(router(testRelay(), dir, &digest))
	defer server.Close()

	health, err := http.Get(server.URL + "/healthz")
	if err != nil {
		t.Fatal(err)
	}
	body, err := io.ReadAll(health.Body)
	_ = health.Body.Close()
	if err != nil || health.StatusCode != 200 || string(body) != "ok\n" {
		t.Fatalf("unexpected health response status=%d", health.StatusCode)
	}

	for _, test := range []struct {
		name, pass, file, byteRange string
		code                        int
		want                        string
	}{
		{"without authentication", "", "codex-remote-android.apk", "", 401, ""},
		{"phone role cannot download", testPhone, "codex-remote-android.apk", "", 401, ""},
		{"APK download", testDownload, "codex-remote-android.apk", "", 200, string(output)},
		{"APK resume", testDownload, "codex-remote-android.apk", "bytes=0-2", 206, "ver"},
		{"prevent private file route", testDownload, ".env.relay", "", 404, ""},
		{"missing guide", testDownload, "user-guide.md", "", 404, ""},
	} {
		t.Run(test.name, func(t *testing.T) {
			req, err := http.NewRequest(http.MethodGet, server.URL+"/downloads/"+test.file, nil)
			if err != nil {
				t.Fatal(err)
			}
			if test.pass != "" {
				req.SetBasicAuth("download", test.pass)
			}
			if test.byteRange != "" {
				req.Header.Set("Range", test.byteRange)
			}
			resp, err := http.DefaultClient.Do(req)
			if err != nil {
				t.Fatal(err)
			}
			defer resp.Body.Close()
			data, err := io.ReadAll(resp.Body)
			if err != nil || resp.StatusCode != test.code || test.want != "" && string(data) != test.want {
				t.Fatalf("unexpected download response status=%d, bytes=%d", resp.StatusCode, len(data))
			}
		})
	}
}

func TestSecretDigestConfiguration(t *testing.T) {
	t.Setenv("UNIT_TOKEN", "")
	t.Setenv("UNIT_TOKEN_FILE", "")
	t.Setenv("UNIT_TOKEN_SHA256", "")
	if _, err := secretDigest("UNIT_TOKEN", "UNIT_TOKEN_SHA256", true); err == nil {
		t.Fatal("required token did not fail closed")
	}
	known := sha256.Sum256([]byte(testDesktop))
	t.Setenv("UNIT_TOKEN_SHA256", hex.EncodeToString(known[:]))
	got, err := secretDigest("UNIT_TOKEN", "UNIT_TOKEN_SHA256", true)
	if err != nil || got == nil || *got != known {
		t.Fatalf("could not load token digest: %v", err)
	}
	t.Setenv("UNIT_TOKEN", testDesktop)
	if _, err := secretDigest("UNIT_TOKEN", "UNIT_TOKEN_SHA256", true); err == nil {
		t.Fatal("accepted both token and digest")
	}
	t.Setenv("UNIT_TOKEN_SHA256", "")
	got, err = secretDigest("UNIT_TOKEN", "UNIT_TOKEN_SHA256", true)
	if err != nil || got == nil || *got != known {
		t.Fatalf("could not load token: %v", err)
	}
}

func BenchmarkRealWebSocketRoundTrip(b *testing.B) {
	server := httptest.NewServer(router(testRelay(), "", nil))
	defer server.Close()
	pc := connect(b, server.URL, "desktop", testDesktop)
	receive(b, pc, readyMessage)
	receive(b, pc, offlineMessage)
	mobile := connect(b, server.URL, "phone", testPhone)
	receive(b, mobile, readyMessage)
	receive(b, mobile, onlineMessage)
	receive(b, pc, onlineMessage)
	frame := sealed(140, false)
	b.SetBytes(int64(2 * len(frame)))
	b.ResetTimer()
	for range b.N {
		transmit(b, mobile, frame)
		receive(b, pc, frame)
		transmit(b, pc, frame)
		receive(b, mobile, frame)
	}
}

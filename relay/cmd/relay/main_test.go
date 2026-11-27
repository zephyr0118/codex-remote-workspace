package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"io"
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
	return newRelay(sha256.Sum256([]byte(testDesktop)), sha256.Sum256([]byte(testPhone)))
}

func connect(t testing.TB, server, side, token string) *websocket.Conn {
	t.Helper()
	conn, _, err := websocket.DefaultDialer.Dial("ws"+strings.TrimPrefix(server, "http")+"/v1/"+side, nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = conn.Close() })
	if err := conn.WriteJSON(map[string]string{"token": token}); err != nil {
		t.Fatal(err)
	}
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
	socket := newSocket(desktop, nil)
	if !socket.enqueue(make([]byte, 6<<20)) || socket.enqueue(make([]byte, 5<<20)) {
		t.Fatal("did not enforce the aggregate queued bytes limit")
	}
	entries := newSocket(phone, nil)
	for range maxQueueEntries {
		if !entries.enqueue([]byte{1}) {
			t.Fatal("unexpected queue rejection")
		}
	}
	if entries.enqueue([]byte{2}) {
		t.Fatal("did not enforce the queued messages limit")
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

package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"

	"github.com/gorilla/websocket"
)

func TestSelfServiceSetupKeepsIndependentPairs(t *testing.T) {
	const admin = "test-setup-administrator-secret"
	path := filepath.Join(t.TempDir(), "devices.json")
	init := func() *relay {
		h := testRelay()
		configureSecondPair(t, h)
		var err error
		h.setup, err = openDeviceSetup(h, path, sha256.Sum256([]byte(admin)), nil)
		if err != nil {
			t.Fatal(err)
		}
		return h
	}
	hub := init()
	srv := httptest.NewServer(router(hub, "", nil))
	defer srv.Close()
	send := func(method, suffix, secret, body string, header bool, want int) []byte {
		t.Helper()
		req, err := http.NewRequest(method, srv.URL+"/v1/setup"+suffix, bytes.NewBufferString(body))
		if err != nil {
			t.Fatal(err)
		}
		if secret == admin {
			req.SetBasicAuth("setup", secret)
		} else if secret != "" {
			req.Header.Set("Authorization", "Bearer "+secret)
		}
		if header {
			req.Header.Set("X-Codex-Setup", "1")
		}
		resp, err := srv.Client().Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		data, err := io.ReadAll(resp.Body)
		if err != nil {
			t.Fatal(err)
		}
		if resp.StatusCode != want {
			t.Fatalf("%s %s: %d, want %d (%s)", method, suffix, resp.StatusCode, want, data)
		}
		return data
	}
	send("GET", "", "", "", false, http.StatusUnauthorized)
	send("GET", "", admin, "", false, http.StatusOK)
	send("POST", "/invite", admin, "", false, http.StatusForbidden)
	qp := send("POST", "/invite", admin, "", true, http.StatusCreated)
	var invite struct{ Code string }
	if err := json.Unmarshal(qp, &invite); err != nil || len(invite.Code) != 43 {
		t.Fatal("expected invitation")
	}
	const newDesktop = "new desktop role token for setup test"
	const newPhone = "new phone role token for setup test"
	register := func(name, a, b string, status int) []byte {
		return send("POST", "/register", invite.Code, fmt.Sprintf(`{"name":%q,"desktopTokenSha256":"%x","phoneTokenSha256":"%x"}`,
			name, sha256.Sum256([]byte(a)), sha256.Sum256([]byte(b))), false, status)
	}
	register("测试电脑", testDesktop, newPhone, http.StatusConflict)
	registered := register("测试电脑", newDesktop, newPhone, http.StatusCreated)
	if repeat := register("测试电脑", newDesktop, newPhone, http.StatusOK); !bytes.Equal(registered, repeat) {
		t.Fatal("retry should use the same device")
	}
	register("另一台", "other role a", "other role b", http.StatusConflict)
	var device struct{ ID string }
	if err := json.Unmarshal(registered, &device); err != nil || len(device.ID) != 43 {
		t.Fatal("expected device id")
	}
	old := connect(t, srv.URL, "desktop", testDesktop)
	receive(t, old, readyMessage)
	receive(t, old, offlineMessage)
	desk := connect(t, srv.URL, "desktop", newDesktop)
	receive(t, desk, readyMessage)
	receive(t, desk, offlineMessage)
	phone := connect(t, srv.URL, "phone", newPhone)
	receive(t, phone, readyMessage)
	receive(t, phone, onlineMessage)
	receive(t, desk, onlineMessage)
	transmit(t, old, sealed(41, false))
	receive(t, old, peerOffline)
	transmit(t, phone, sealed(42, false))
	receive(t, desk, sealed(42, false))
	listed := send("GET", "/devices", admin, "", false, http.StatusOK)
	if bytes.Contains(listed, []byte("TokenSha256")) || !bytes.Contains(listed, []byte(`"online":true`)) {
		t.Fatal("bad device listing")
	}

	reloaded := init()
	if reloaded.matchPair(desktop, func(token [sha256.Size]byte) bool { return token == sha256.Sum256([]byte(newDesktop)) }) == nil {
		t.Fatal("device did not survive reload")
	}
	send("DELETE", "/devices/"+device.ID, admin, "", true, http.StatusNoContent)
	expectClose(t, desk, websocket.CloseGoingAway)
	expectClose(t, phone, websocket.CloseGoingAway)
	expectClose(t, connect(t, srv.URL, "desktop", newDesktop), websocket.ClosePolicyViolation)
	register("测试电脑", newDesktop, newPhone, http.StatusConflict)
	transmit(t, old, sealed(43, false))
	receive(t, old, peerOffline)
	if len(init().setup.pairs()) != 0 {
		t.Fatal("revoked device survived reload")
	}
}

func TestSetupInstallerDownloadsWithoutDownloadCredentials(t *testing.T) {
	hub := testRelay()
	root := t.TempDir()
	var err error
	hub.setup, err = openDeviceSetup(hub, filepath.Join(root, "devices.json"), sha256.Sum256([]byte("test admin secret")), nil)
	if err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"codex-remote-windows.zip", "codex-remote-android.apk", "devices.json"} {
		if err := os.WriteFile(filepath.Join(root, name), []byte("fixture"), 0600); err != nil {
			t.Fatal(err)
		}
	}
	for name, want := range map[string]int{"codex-remote-windows.zip": http.StatusOK, "codex-remote-android.apk": http.StatusNotFound, "devices.json": http.StatusNotFound} {
		resp := httptest.NewRecorder()
		router(hub, root, nil).ServeHTTP(resp, httptest.NewRequest("GET", "/downloads/"+name, nil))
		if resp.Code != want {
			t.Fatalf("%s: %d, want %d", name, resp.Code, want)
		}
	}
}

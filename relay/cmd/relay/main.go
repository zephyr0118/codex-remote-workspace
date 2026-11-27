package main

import (
	"bytes"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"strings"
	"sync"
	"time"

	"github.com/gorilla/websocket"
)

const (
	authTimeout     = 5 * time.Second
	pongTimeout     = 75 * time.Second
	pingInterval    = 25 * time.Second
	writeTimeout    = 8 * time.Second
	maxHandshake    = 2048
	maxWireBytes    = 8 << 20
	maxQueueBytes   = 10 << 20
	maxQueueEntries = 96
)

var (
	readyMessage   = []byte(`{"type":"ready"}`)
	onlineMessage  = []byte(`{"type":"peer","online":true}`)
	offlineMessage = []byte(`{"type":"peer","online":false}`)
	peerOffline    = []byte(`{"type":"error","code":"peer_offline"}`)
	peerBusy       = []byte(`{"type":"error","code":"peer_busy"}`)
)

type role int

const (
	desktop role = iota
	phone
)

type relay struct {
	mu         sync.Mutex
	peer       [2]*socket
	tokens     [2][sha256.Size]byte
	handshakes chan struct{}
	upgrader   websocket.Upgrader
}

func newRelay(desktopToken, phoneToken [sha256.Size]byte) *relay {
	return &relay{
		tokens:     [2][sha256.Size]byte{desktopToken, phoneToken},
		handshakes: make(chan struct{}, 8),
		upgrader: websocket.Upgrader{
			HandshakeTimeout: authTimeout,
			CheckOrigin: func(r *http.Request) bool {
				return r.Header.Get("Origin") == ""
			},
		},
	}
}

type socket struct {
	role     role
	conn     *websocket.Conn
	done     chan struct{}
	once     sync.Once
	out      chan []byte
	presence chan bool
	outMu    sync.Mutex
	outBytes int
}

func newSocket(role role, conn *websocket.Conn) *socket {
	return &socket{
		role: role, conn: conn, done: make(chan struct{}),
		out: make(chan []byte, maxQueueEntries), presence: make(chan bool, 1),
	}
}

func (s *socket) close(code int, reason string) {
	s.once.Do(func() {
		close(s.done)
		_ = s.conn.WriteControl(websocket.CloseMessage, websocket.FormatCloseMessage(code, reason), time.Now().Add(250*time.Millisecond))
		_ = s.conn.Close()
	})
}

func (s *socket) enqueue(data []byte) bool {
	s.outMu.Lock()
	defer s.outMu.Unlock()
	select {
	case <-s.done:
		return false
	default:
	}
	if s.outBytes+len(data) > maxQueueBytes {
		return false
	}
	select {
	case s.out <- data:
		s.outBytes += len(data)
		return true
	default:
		return false
	}
}

func (s *socket) updatePresence(online bool) {
	// The hub serializes presence changes, so it is safe to replace an older update.
	select {
	case <-s.presence:
	default:
	}
	s.presence <- online
}

func (s *socket) write(data []byte) error {
	_ = s.conn.SetWriteDeadline(time.Now().Add(writeTimeout))
	return s.conn.WriteMessage(websocket.TextMessage, data)
}

func presenceFrame(online bool) []byte {
	if online {
		return onlineMessage
	}
	return offlineMessage
}

func (s *socket) writeLoop() {
	tick := time.NewTicker(pingInterval)
	defer tick.Stop()
	defer s.close(websocket.CloseGoingAway, "connection closed")
	for {
		select {
		case <-s.done:
			return
		case msg := <-s.out:
			err := s.write(msg)
			s.outMu.Lock()
			s.outBytes -= len(msg)
			s.outMu.Unlock()
			if err != nil {
				return
			}
		case online := <-s.presence:
			if s.write(presenceFrame(online)) != nil {
				return
			}
		case <-tick.C:
			if s.conn.WriteControl(websocket.PingMessage, nil, time.Now().Add(writeTimeout)) != nil {
				return
			}
		}
	}
}

func (h *relay) join(s *socket) bool {
	h.mu.Lock()
	previous := h.peer[s.role]
	other := h.peer[1-s.role]
	h.peer[s.role] = s
	if previous == nil && other != nil {
		other.updatePresence(true)
	}
	h.mu.Unlock()
	if previous != nil {
		previous.close(websocket.CloseGoingAway, "connection replaced")
	}
	return other != nil
}

func (h *relay) leave(s *socket) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.peer[s.role] != s {
		return
	}
	h.peer[s.role] = nil
	if other := h.peer[1-s.role]; other != nil {
		other.updatePresence(false)
	}
}

func (h *relay) forward(source *socket, data []byte) {
	h.mu.Lock()
	if h.peer[source.role] != source {
		h.mu.Unlock()
		return
	}
	dest := h.peer[1-source.role]
	if dest != nil && dest.enqueue(data) {
		h.mu.Unlock()
		return
	}
	h.mu.Unlock()
	if dest == nil {
		if !source.enqueue(peerOffline) {
			source.close(websocket.CloseTryAgainLater, "sending queue full")
		}
		return
	}
	if !source.enqueue(peerBusy) {
		source.close(websocket.CloseTryAgainLater, "sending queue full")
	}
	// A dropped delta would leave stale UI. A slow peer reconnects and requests fresh state.
	h.leave(dest)
	dest.close(websocket.CloseTryAgainLater, "receiving queue full")
}

func (h *relay) websocket(which role, w http.ResponseWriter, req *http.Request) {
	select {
	case h.handshakes <- struct{}{}:
	default:
		http.Error(w, "Too many connection attempts", http.StatusServiceUnavailable)
		return
	}
	release := true
	defer func() {
		if release {
			<-h.handshakes
		}
	}()

	conn, err := h.upgrader.Upgrade(w, req, nil)
	if err != nil {
		return
	}
	s := newSocket(which, conn)
	defer s.close(websocket.CloseGoingAway, "connection closed")
	conn.SetReadLimit(maxHandshake)
	_ = conn.SetReadDeadline(time.Now().Add(authTimeout))
	frame, data, err := conn.ReadMessage()
	if err != nil {
		return
	}
	token, valid := decodeField(data, "token")
	provided := sha256.Sum256([]byte(token))
	if frame != websocket.TextMessage || !valid || subtle.ConstantTimeCompare(provided[:], h.tokens[which][:]) != 1 {
		s.close(websocket.ClosePolicyViolation, "authentication failed")
		return
	}
	<-h.handshakes
	release = false
	_ = conn.SetReadDeadline(time.Now().Add(pongTimeout))
	conn.SetReadLimit(maxWireBytes)
	conn.SetPongHandler(func(string) error { return conn.SetReadDeadline(time.Now().Add(pongTimeout)) })
	if s.write(readyMessage) != nil {
		return
	}
	initialPresence := h.join(s)
	defer h.leave(s)
	if s.write(presenceFrame(initialPresence)) != nil {
		return
	}
	go s.writeLoop()
	for {
		frame, data, err = conn.ReadMessage()
		if err != nil {
			return
		}
		if frame != websocket.TextMessage || !validEnvelope(data) {
			s.close(websocket.ClosePolicyViolation, "invalid sealed envelope")
			return
		}
		h.forward(s, data)
	}
}

func decodeField(data []byte, key string) (string, bool) {
	dec := json.NewDecoder(bytes.NewReader(data))
	if start, err := dec.Token(); err != nil || start != json.Delim('{') {
		return "", false
	}
	if name, err := dec.Token(); err != nil || name != key {
		return "", false
	}
	var value string
	if dec.Decode(&value) != nil || value == "" {
		return "", false
	}
	if end, err := dec.Token(); err != nil || end != json.Delim('}') {
		return "", false
	}
	_, err := dec.Token()
	return value, errors.Is(err, io.EOF)
}

func validEnvelope(raw []byte) bool {
	value, ok := decodeField(raw, "sealed")
	return ok && validBase64(value)
}

func validBase64(value string) bool {
	// A sealed message always contains a 12-byte nonce and a 16-byte authentication tag.
	if len(value) < 40 || len(value)%4 != 0 {
		return false
	}
	body := strings.TrimRight(value, "=")
	if len(value)-len(body) > 2 {
		return false
	}
	for i := range len(body) {
		c := body[i]
		if !(c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '+' || c == '/') {
			return false
		}
	}
	return true
}

var downloadFiles = map[string]string{
	"codex-remote-android.apk": "application/vnd.android.package-archive",
	"user-guide.md":            "text/markdown; charset=utf-8",
	"sha256.txt":               "text/plain; charset=utf-8",
}

func router(h *relay, artifactDir string, downloadToken *[sha256.Size]byte) http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "text/plain; charset=utf-8")
		w.Header().Set("Cache-Control", "no-store")
		_, _ = io.WriteString(w, "ok\n")
	})
	mux.HandleFunc("GET /v1/desktop", func(w http.ResponseWriter, req *http.Request) {
		h.websocket(desktop, w, req)
	})
	mux.HandleFunc("GET /v1/phone", func(w http.ResponseWriter, req *http.Request) {
		h.websocket(phone, w, req)
	})
	if artifactDir != "" && downloadToken != nil {
		mux.HandleFunc("GET /downloads/{file}", func(w http.ResponseWriter, req *http.Request) {
			name := req.PathValue("file")
			contentType, allowed := downloadFiles[name]
			if !allowed {
				http.NotFound(w, req)
				return
			}
			user, token, ok := req.BasicAuth()
			hash := sha256.Sum256([]byte(token))
			if !ok || user != "download" || subtle.ConstantTimeCompare(hash[:], downloadToken[:]) != 1 {
				w.Header().Set("WWW-Authenticate", `Basic realm="Codex Remote downloads", charset="UTF-8"`)
				http.Error(w, "Authentication required", http.StatusUnauthorized)
				return
			}
			dir, err := os.OpenRoot(artifactDir)
			if err != nil {
				http.NotFound(w, req)
				return
			}
			defer dir.Close()
			file, err := dir.Open(name)
			if err != nil {
				http.NotFound(w, req)
				return
			}
			defer file.Close()
			info, err := file.Stat()
			if err != nil || !info.Mode().IsRegular() {
				http.NotFound(w, req)
				return
			}
			w.Header().Set("Content-Type", contentType)
			w.Header().Set("X-Content-Type-Options", "nosniff")
			w.Header().Set("Cache-Control", "private, no-store")
			w.Header().Set("Content-Disposition", `attachment; filename="`+name+`"`)
			// ServeContent handles Android browser retry and resumed Range requests.
			http.ServeContent(w, req, name, info.ModTime(), file)
		})
	}
	return mux
}

func readSecret(name string) (string, error) {
	value, file := os.Getenv(name), os.Getenv(name+"_FILE")
	if value != "" && file != "" {
		return "", fmt.Errorf("set only one of %s and %s_FILE", name, name)
	}
	if file != "" {
		f, err := os.Open(file)
		if err != nil {
			return "", fmt.Errorf("read %s_FILE: %w", name, err)
		}
		data, err := io.ReadAll(io.LimitReader(f, 1024))
		_ = f.Close()
		if err != nil {
			return "", fmt.Errorf("read %s_FILE: %w", name, err)
		}
		if len(data) == 1024 {
			return "", fmt.Errorf("%s_FILE is too large", name)
		}
		value = strings.TrimRight(string(data), "\r\n")
	}
	if value == "" && file == "" {
		return "", nil
	}
	if len(value) < 32 || len(value) > 512 || strings.IndexFunc(value, func(r rune) bool {
		return r < 33 || r > 126
	}) != -1 {
		return "", fmt.Errorf("%s must contain 32 to 512 printable non-space ASCII characters", name)
	}
	return value, nil
}

func secretDigest(name, digestEnv string, required bool) (*[sha256.Size]byte, error) {
	secret, err := readSecret(name)
	if err != nil {
		return nil, err
	}
	stored := os.Getenv(digestEnv)
	if stored != "" && secret != "" {
		return nil, fmt.Errorf("set %s or %s", name, digestEnv)
	}
	if secret != "" {
		digest := sha256.Sum256([]byte(secret))
		return &digest, nil
	}
	if stored == "" {
		if required {
			return nil, fmt.Errorf("set %s or %s", name, digestEnv)
		}
		return nil, nil
	}
	decoded, err := hex.DecodeString(stored)
	if err != nil || len(decoded) != sha256.Size || strings.ToLower(stored) != stored {
		return nil, fmt.Errorf("%s must be a lowercase hex SHA-256 digest", digestEnv)
	}
	var digest [sha256.Size]byte
	copy(digest[:], decoded)
	return &digest, nil
}

func main() {
	healthcheck := flag.String("healthcheck", "", "probe the supplied HTTP health endpoint and exit")
	flag.Parse()
	if *healthcheck != "" {
		client := &http.Client{Timeout: 2 * time.Second}
		resp, err := client.Get(*healthcheck)
		if err != nil {
			log.Fatal("health probe failed")
		}
		_ = resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			log.Fatal("health probe returned status ", resp.StatusCode)
		}
		return
	}
	desktopToken, err := secretDigest("RELAY_DESKTOP_TOKEN", "DESKTOP_TOKEN_SHA256", true)
	if err != nil {
		log.Fatal(err)
	}
	phoneToken, err := secretDigest("RELAY_PHONE_TOKEN", "PHONE_TOKEN_SHA256", true)
	if err != nil {
		log.Fatal(err)
	}
	downloadToken, err := secretDigest("RELAY_DOWNLOAD_TOKEN", "DOWNLOAD_TOKEN_SHA256", false)
	if err != nil {
		log.Fatal(err)
	}
	if *desktopToken == *phoneToken || downloadToken != nil && (*downloadToken == *desktopToken || *downloadToken == *phoneToken) {
		log.Fatal("relay tokens must be distinct")
	}
	addr := os.Getenv("RELAY_LISTEN")
	if addr == "" {
		addr = "127.0.0.1:8080"
	}
	server := &http.Server{
		Addr:              addr,
		Handler:           router(newRelay(*desktopToken, *phoneToken), os.Getenv("RELAY_ARTIFACT_DIR"), downloadToken),
		ReadHeaderTimeout: 5 * time.Second,
		IdleTimeout:       25 * time.Second,
		MaxHeaderBytes:    16 << 10,
	}
	log.Printf("relay listening on %s", addr)
	log.Fatal(server.ListenAndServe())
}

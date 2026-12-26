package main

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"log/slog"
	"net"
	"net/http"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/gorilla/websocket"
)

const (
	authTimeout        = 5 * time.Second
	pongTimeout        = 75 * time.Second
	pingInterval       = 25 * time.Second
	writeTimeout       = 8 * time.Second
	maxHandshake       = 2048
	maxWireBytes       = 8 << 20
	maxQueueBytes      = 16 << 20
	maxQueueEntries    = 512
	maxPhones          = 4
	maxAdditionalPairs = 15
	wakeCooldown       = 10 * time.Second
)

type relayMetrics struct {
	startedAt   time.Time
	mu          sync.Mutex
	opens       uint64
	closes      uint64
	closeCodes  map[int]uint64
	wakesSent   uint64
	wakesFailed uint64
}

func newRelayMetrics() *relayMetrics {
	return &relayMetrics{startedAt: time.Now().UTC(), closeCodes: make(map[int]uint64)}
}

func (m *relayMetrics) recordOpen() {
	m.mu.Lock()
	m.opens++
	m.mu.Unlock()
}

func (m *relayMetrics) recordClose(code int) {
	m.mu.Lock()
	m.closes++
	m.closeCodes[code]++
	m.mu.Unlock()
}

func (m *relayMetrics) recordWake(ok bool) {
	m.mu.Lock()
	if ok {
		m.wakesSent++
	} else {
		m.wakesFailed++
	}
	m.mu.Unlock()
}

var (
	readyMessage   = []byte(`{"type":"ready","heartbeat":true}`)
	pongMessage    = []byte(`{"type":"pong"}`)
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

func (r role) String() string {
	if r == desktop {
		return "desktop"
	}
	return "phone"
}

type relay struct {
	mu               sync.Mutex
	desktopConn      *socket
	phones           map[*socket]struct{}
	allowMultiPhone  bool
	sockets          map[*socket]struct{}
	closing          bool
	tokens           [2][sha256.Size]byte
	additionalPairs  []*relay
	setup            *deviceSetup
	handshakes       chan struct{}
	upgrader         websocket.Upgrader
	queueEntries     int
	requireChallenge bool
	wakeWebhookURL   string
	lastWakeAt       time.Time
	metrics          *relayMetrics
	logger           *slog.Logger
}

func newRelay(desktopToken, phoneToken [sha256.Size]byte) *relay {
	return &relay{
		tokens:          [2][sha256.Size]byte{desktopToken, phoneToken},
		sockets:         make(map[*socket]struct{}),
		phones:          make(map[*socket]struct{}),
		allowMultiPhone: true,
		handshakes:      make(chan struct{}, 8),
		queueEntries:    maxQueueEntries,
		metrics:         newRelayMetrics(),
		logger:          slog.New(slog.NewJSONHandler(os.Stderr, nil)),
		upgrader: websocket.Upgrader{
			HandshakeTimeout: authTimeout,
			CheckOrigin: func(r *http.Request) bool {
				// This relay serves native clients. Reject even an empty or repeated
				// Origin header so pages cannot connect to a local installation.
				return len(r.Header.Values("Origin")) == 0
			},
		},
	}
}

type socket struct {
	role          role
	fileTicket    string
	laneTicket    string
	duplex        bool
	lanes         [8]*socket // guarded by relay.mu
	nextLane      int
	conn          *websocket.Conn
	done          chan struct{}
	once          sync.Once
	out           chan []byte
	presence      chan int
	appPong       chan struct{}
	outMu         sync.Mutex
	outBytes      int
	peakBytes     int
	peakEntries   int
	forwarded     atomic.Uint64
	authenticated atomic.Bool
	logger        *slog.Logger
}

func (h *relay) newSocket(role role, conn *websocket.Conn) *socket {
	return &socket{
		role: role, conn: conn, done: make(chan struct{}), logger: h.logger,
		out: make(chan []byte, h.queueEntries), presence: make(chan int, 1), appPong: make(chan struct{}, 1),
	}
}

func (s *socket) close(code int, reason string) {
	s.once.Do(func() {
		close(s.done)
		if s.conn != nil {
			if code != websocket.CloseAbnormalClosure && code != websocket.CloseTLSHandshake {
				_ = s.conn.WriteControl(websocket.CloseMessage, websocket.FormatCloseMessage(code, reason), time.Now().Add(250*time.Millisecond))
			}
			_ = s.conn.Close()
		}
		if s.authenticated.Load() {
			s.outMu.Lock()
			entries, countBytes := s.peakEntries, s.peakBytes
			s.outMu.Unlock()
			s.logger.Info("connection closed", "role", s.role.String(), "code", code, "reason", reason,
				"forwarded_frames", s.forwarded.Load(), "queue_peak_entries", entries, "queue_peak_bytes", countBytes)
		}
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
		s.peakBytes = max(s.peakBytes, s.outBytes)
		s.peakEntries = max(s.peakEntries, len(s.out))
		return true
	default:
		return false
	}
}

func (s *socket) updatePresence(count int) {
	// The hub serializes presence changes, so it is safe to replace an older update.
	select {
	case <-s.presence:
	default:
	}
	s.presence <- count
}

func (s *socket) write(data []byte) error {
	_ = s.conn.SetWriteDeadline(time.Now().Add(writeTimeout))
	return s.conn.WriteMessage(websocket.TextMessage, data)
}

func (h *relay) presenceFrame(which role, count int) []byte {
	if which == desktop && h.allowMultiPhone {
		return []byte(fmt.Sprintf(`{"type":"peer","online":%t,"count":%d}`, count > 0, count))
	}
	if count > 0 {
		return onlineMessage
	}
	return offlineMessage
}

func (s *socket) writeLoop(h *relay) {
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
		case count := <-s.presence:
			if s.write(h.presenceFrame(s.role, count)) != nil {
				return
			}
		case <-s.appPong:
			if s.write(pongMessage) != nil {
				return
			}
		case <-tick.C:
			if s.conn.WriteControl(websocket.PingMessage, nil, time.Now().Add(writeTimeout)) != nil {
				return
			}
		}
	}
}

func (h *relay) register(s *socket) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.closing {
		return false
	}
	h.sockets[s] = struct{}{}
	return true
}

func (h *relay) unregister(s *socket) {
	h.mu.Lock()
	delete(h.sockets, s)
	h.mu.Unlock()
}

func (h *relay) moveAuthenticatedSocket(s *socket, pair *relay) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.closing || !pair.register(s) {
		return false
	}
	delete(h.sockets, s)
	return true
}

func (h *relay) shutdown() {
	h.mu.Lock()
	h.closing = true
	sockets := make([]*socket, 0, len(h.sockets))
	for s := range h.sockets {
		sockets = append(sockets, s)
	}
	h.desktopConn = nil
	clear(h.phones)
	h.mu.Unlock()
	var pending sync.WaitGroup
	for _, pair := range h.additionalPairs {
		pending.Go(pair.shutdown)
	}
	if h.setup != nil {
		for _, pair := range h.setup.pairs() {
			pending.Go(pair.shutdown)
		}
	}
	for _, s := range sockets {
		pending.Go(func() { s.close(websocket.CloseGoingAway, "relay stopping") })
	}
	pending.Wait()
}

// join returns a WebSocket close code only when the authenticated peer cannot join.
func (h *relay) join(s *socket) (count, closeCode int) {
	h.mu.Lock()
	if h.closing {
		h.mu.Unlock()
		return 0, websocket.CloseGoingAway
	}
	var previous *socket
	if s.role == desktop {
		previous = h.desktopConn
		h.desktopConn = s
		count = len(h.phones)
		if previous == nil {
			for mobile := range h.phones {
				mobile.updatePresence(1)
			}
		}
	} else {
		before := len(h.phones)
		if h.allowMultiPhone && before >= maxPhones {
			h.mu.Unlock()
			return 0, websocket.CloseTryAgainLater
		}
		if !h.allowMultiPhone {
			for mobile := range h.phones {
				previous = mobile
				delete(h.phones, mobile)
			}
		}
		h.phones[s] = struct{}{}
		if h.desktopConn != nil {
			count = 1
			if before != len(h.phones) {
				h.desktopConn.updatePresence(len(h.phones))
			}
		}
	}
	h.mu.Unlock()
	if previous != nil {
		previous.close(websocket.CloseGoingAway, "connection replaced")
	}
	return count, 0
}

func (h *relay) leave(s *socket) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if s.role == desktop {
		if h.desktopConn == s {
			h.desktopConn = nil
			for mobile := range h.phones {
				mobile.updatePresence(0)
			}
		}
		return
	}
	if _, active := h.phones[s]; active {
		delete(h.phones, s)
		if h.desktopConn != nil {
			h.desktopConn.updatePresence(len(h.phones))
		}
	}
}

func (h *relay) forward(source *socket, data []byte) {
	h.mu.Lock()
	var destinations [maxPhones]*socket
	count := 0
	if source.role == desktop && h.desktopConn == source {
		for mobile := range h.phones {
			destinations[count] = mobile
			count++
		}
	} else if _, active := h.phones[source]; active {
		if h.desktopConn != nil {
			destinations[0] = h.desktopConn
			count = 1
		}
	} else {
		h.mu.Unlock()
		return
	}
	var busy [maxPhones]*socket
	failures := 0
	for _, dest := range destinations[:count] {
		if dest.enqueue(data) {
			source.forwarded.Add(1)
		} else {
			busy[failures] = dest
			failures++
		}
	}
	h.mu.Unlock()
	if count == 0 && !source.enqueue(peerOffline) || count > 0 && failures == count && !source.enqueue(peerBusy) {
		source.close(websocket.CloseTryAgainLater, "sending queue full")
	}
	// A dropped delta would leave stale UI. Reconnect only the slow recipients.
	for _, dest := range busy[:failures] {
		h.logger.Warn("receiving queue full", "role", dest.role.String(), "entry_limit", h.queueEntries,
			"byte_limit", maxQueueBytes)
		h.leave(dest)
		dest.close(websocket.CloseTryAgainLater, "receiving queue full")
	}
}

func (h *relay) websocket(which role, w http.ResponseWriter, req *http.Request) {
	handshakes := h.handshakes
	select {
	case handshakes <- struct{}{}:
	default:
		http.Error(w, "Too many connection attempts", http.StatusServiceUnavailable)
		return
	}
	release := true
	defer func() {
		if release {
			<-handshakes
		}
	}()

	conn, err := h.upgrader.Upgrade(w, req, nil)
	if err != nil {
		return
	}
	s := h.newSocket(which, conn)
	if !h.register(s) {
		s.close(websocket.CloseGoingAway, "relay stopping")
		return
	}
	registered := h
	defer func() { registered.unregister(s) }()
	defer s.close(websocket.CloseGoingAway, "connection closed")
	conn.SetReadLimit(maxHandshake)
	deadline := time.Now().Add(authTimeout)
	_ = conn.SetReadDeadline(deadline)
	_ = conn.SetWriteDeadline(deadline)
	pair := h.authenticate(s)
	if pair == nil {
		s.close(websocket.ClosePolicyViolation, "authentication failed")
		return
	}
	if pair != h {
		if !h.moveAuthenticatedSocket(s, pair) {
			s.close(websocket.CloseGoingAway, "relay stopping")
			return
		}
		registered = pair
		s.logger = pair.logger
	}
	<-handshakes
	release = false
	h = pair
	_ = conn.SetReadDeadline(time.Now().Add(pongTimeout))
	conn.SetReadLimit(maxWireBytes)
	conn.SetPongHandler(func(string) error { return conn.SetReadDeadline(time.Now().Add(pongTimeout)) })
	if s.laneTicket != "" {
		h.serveLane(s)
		return
	}
	ready := readyMessage
	if req.URL.Query().Get("files") == "1" && !h.requireChallenge {
		var ticket [32]byte
		if _, err := rand.Read(ticket[:]); err != nil {
			return
		}
		s.fileTicket = hex.EncodeToString(ticket[:])
		ready = []byte(`{"type":"ready","heartbeat":true,"fileTicket":"` + s.fileTicket + `"}`)
		if req.URL.Query().Get("duplex") == "1" {
			s.duplex = true
			ready = []byte(`{"type":"ready","heartbeat":true,"duplex":8,"fileTicket":"` + s.fileTicket + `"}`)
		}
	}
	if s.write(ready) != nil {
		return
	}
	initialPresence, closeCode := h.join(s)
	switch closeCode {
	case websocket.CloseGoingAway:
		s.close(closeCode, "relay stopping")
		return
	case websocket.CloseTryAgainLater:
		s.close(closeCode, "phone limit reached")
		return
	}
	defer h.leave(s)
	s.authenticated.Store(true)
	if h.metrics != nil {
		h.metrics.recordOpen()
	}
	h.logger.Info("connection opened", "role", which.String())
	if s.write(h.presenceFrame(s.role, initialPresence)) != nil {
		return
	}
	go s.writeLoop(h)
	for {
		frame, data, err := conn.ReadMessage()
		if err != nil {
			var closed *websocket.CloseError
			var timeout net.Error
			closeCode := websocket.CloseGoingAway
			closeReason := "read failed"
			switch {
			case errors.Is(err, websocket.ErrReadLimit):
				closeCode, closeReason = websocket.CloseMessageTooBig, "wire envelope too large"
			case errors.As(err, &closed):
				closeCode, closeReason = closed.Code, "peer closed"
			case errors.As(err, &timeout) && timeout.Timeout():
				closeCode, closeReason = websocket.CloseGoingAway, "read timeout"
			}
			if h.metrics != nil {
				h.metrics.recordClose(closeCode)
			}
			s.close(closeCode, closeReason)
			return
		}
		// A compact sealed frame cannot be a control frame. Still validate the
		// entire envelope below before forwarding even a single byte.
		if frame == websocket.TextMessage && len(data) <= 256 && !bytes.HasPrefix(data, []byte(`{"sealed":"`)) {
			if kind, ok := decodeField(data, "type"); ok && kind == "ping" {
				select {
				case s.appPong <- struct{}{}:
				default:
				}
				continue
			}
			if which == desktop && bytes.Contains(data, []byte(`"type":"wake"`)) {
				h.handleWake(data)
				continue
			}
		}
		if frame != websocket.TextMessage || !validEnvelope(data) {
			s.close(websocket.ClosePolicyViolation, "invalid sealed envelope")
			return
		}
		h.forward(s, data)
	}
}

func (h *relay) authenticate(s *socket) *relay {
	frame, data, err := s.conn.ReadMessage()
	if err != nil || frame != websocket.TextMessage {
		return nil
	}
	if kind, ok := decodeField(data, "type"); ok && kind == "hello" {
		var random [32]byte
		if _, err := rand.Read(random[:]); err != nil {
			return nil
		}
		nonce := base64.RawURLEncoding.EncodeToString(random[:])
		if s.conn.WriteJSON(map[string]string{"type": "challenge", "nonce": nonce}) != nil {
			return nil
		}
		frame, data, err = s.conn.ReadMessage()
		if err != nil || frame != websocket.TextMessage {
			return nil
		}
		var response struct {
			Type  string `json:"type"`
			Proof string `json:"proof"`
		}
		if json.Unmarshal(data, &response) != nil || response.Type != "authenticate" || len(response.Proof) != sha256.Size*2 {
			return nil
		}
		proof, err := hex.DecodeString(response.Proof)
		if err != nil {
			return nil
		}
		challenge := "codex-remote-lan-v1:" + s.role.String() + ":" + nonce
		return h.matchPair(s.role, func(secret [sha256.Size]byte) bool {
			mac := hmac.New(sha256.New, secret[:])
			_, _ = io.WriteString(mac, challenge)
			return hmac.Equal(proof, mac.Sum(nil))
		})
	}
	if h.requireChallenge {
		return nil
	}
	token, valid := decodeField(data, "token")
	if !valid {
		// Distinct first frame. Even when rolled back, a lane cannot replace the desktop.
		var lane struct{ Lane, Credential string }
		if json.Unmarshal(data, &lane) != nil || len(lane.Lane) != 64 || lane.Credential == "" {
			return nil
		}
		token, s.laneTicket = lane.Credential, lane.Lane
	}
	provided := sha256.Sum256([]byte(token))
	return h.matchPair(s.role, func(secret [sha256.Size]byte) bool {
		return subtle.ConstantTimeCompare(provided[:], secret[:]) == 1
	})
}

func (h *relay) matchPair(which role, verify func([sha256.Size]byte) bool) *relay {
	var match *relay
	if verify(h.tokens[which]) {
		match = h
	}
	// Always check every configured pair rather than returning at the first match.
	for _, pair := range h.additionalPairs {
		if verify(pair.tokens[which]) {
			match = pair
		}
	}
	if h.setup != nil {
		for _, pair := range h.setup.pairs() {
			if verify(pair.tokens[which]) {
				match = pair
			}
		}
	}
	return match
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
	// Both clients emit this compact form. Scan it in place so large attachments
	// do not require a second copy of their Base64 payload.
	if body, ok := bytes.CutPrefix(raw, []byte(`{"sealed":"`)); ok {
		if value, ok := bytes.CutSuffix(body, []byte(`"}`)); ok {
			if validBase64(value) {
				return true
			}
			if !bytes.ContainsRune(value, '\\') {
				return false
			}
		}
	}
	value, ok := decodeField(raw, "sealed")
	return ok && validBase64(value)
}

var base64Alphabet = func() [256]bool {
	var allowed [256]bool
	for _, c := range []byte("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/") {
		allowed[c] = true
	}
	return allowed
}()

func validBase64[T ~[]byte | ~string](value T) bool {
	// A sealed message always contains a 12-byte nonce and a 16-byte authentication tag.
	if len(value) < 40 || len(value)%4 != 0 {
		return false
	}
	end := len(value)
	for end > len(value)-2 && value[end-1] == '=' {
		end--
	}
	for i := range end {
		if !base64Alphabet[value[i]] {
			return false
		}
	}
	return true
}

var downloadFiles = map[string]string{
	"codex-remote-android.apk": "application/vnd.android.package-archive",
	"codex-remote-windows.zip": "application/zip",
	"user-guide.md":            "text/markdown; charset=utf-8",
	"sha256.txt":               "text/plain; charset=utf-8",
}

func (h *relay) handleWake(raw []byte) {
	if h.wakeWebhookURL == "" {
		return
	}
	var payload struct {
		Type  string `json:"type"`
		Event string `json:"event"`
		Count int    `json:"count"`
	}
	if json.Unmarshal(raw, &payload) != nil || payload.Type != "wake" {
		return
	}
	var title, message string
	switch payload.Event {
	case "approval_needed":
		title = "Codex 等待审批"
		message = "电脑有一项待处理审批，请打开远程工作台确认。"
	case "turn_completed":
		title = "Codex 任务已完成"
		message = "电脑上的任务已执行完毕，可打开远程工作台查看结果。"
	case "turn_failed":
		title = "Codex 任务需要关注"
		message = "电脑上的任务执行失败或中断，请查看详情。"
	default:
		return
	}
	h.mu.Lock()
	if len(h.phones) > 0 || time.Since(h.lastWakeAt) < wakeCooldown {
		h.mu.Unlock()
		return
	}
	h.lastWakeAt = time.Now()
	target := h.wakeWebhookURL
	h.mu.Unlock()

	go func() {
		req, err := http.NewRequest(http.MethodPost, target, strings.NewReader(message))
		if err != nil {
			if h.metrics != nil {
				h.metrics.recordWake(false)
			}
			return
		}
		req.Header.Set("Title", title)
		req.Header.Set("Tags", "robot")
		req.Header.Set("Content-Type", "text/plain; charset=utf-8")
		client := &http.Client{Timeout: 5 * time.Second}
		resp, err := client.Do(req)
		ok := err == nil && resp != nil && resp.StatusCode >= 200 && resp.StatusCode < 300
		if resp != nil {
			_ = resp.Body.Close()
		}
		if h.metrics != nil {
			h.metrics.recordWake(ok)
		}
	}()
}

func (h *relay) metricsSnapshot() map[string]any {
	pairs := []*relay{h}
	pairs = append(pairs, h.additionalPairs...)
	if h.setup != nil {
		pairs = append(pairs, h.setup.pairs()...)
	}
	desktopsOnline := 0
	phonesOnline := 0
	var opens, closes, wakesSent, wakesFailed uint64
	codes := make(map[string]uint64)
	for _, p := range pairs {
		p.mu.Lock()
		if p.desktopConn != nil {
			desktopsOnline++
		}
		phonesOnline += len(p.phones)
		p.mu.Unlock()
		if p.metrics != nil {
			p.metrics.mu.Lock()
			opens += p.metrics.opens
			closes += p.metrics.closes
			wakesSent += p.metrics.wakesSent
			wakesFailed += p.metrics.wakesFailed
			for code, n := range p.metrics.closeCodes {
				codes[strconv.Itoa(code)] += n
			}
			p.metrics.mu.Unlock()
		}
	}
	uptime := 0.0
	if h.metrics != nil {
		uptime = time.Since(h.metrics.startedAt).Seconds()
	}
	return map[string]any{
		"uptimeSeconds":  int64(uptime),
		"pairs":          len(pairs),
		"desktopsOnline": desktopsOnline,
		"phonesOnline":   phonesOnline,
		"opens":          opens,
		"closes":         closes,
		"closeCodes":     codes,
		"wakesSent":      wakesSent,
		"wakesFailed":    wakesFailed,
	}
}

func router(h *relay, artifactDir string, downloadToken *[sha256.Size]byte) http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "text/plain; charset=utf-8")
		w.Header().Set("Cache-Control", "no-store")
		_, _ = io.WriteString(w, "ok\n")
	})
	mux.HandleFunc("GET /metrics", func(w http.ResponseWriter, req *http.Request) {
		host, _, err := net.SplitHostPort(req.RemoteAddr)
		ip := net.ParseIP(host)
		if err != nil || ip == nil || (!ip.IsLoopback() && !ip.IsPrivate()) {
			http.Error(w, "Forbidden", http.StatusForbidden)
			return
		}
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		w.Header().Set("Cache-Control", "no-store")
		_ = json.NewEncoder(w).Encode(h.metricsSnapshot())
	})
	mux.HandleFunc("GET /v1/desktop", func(w http.ResponseWriter, req *http.Request) {
		h.websocket(desktop, w, req)
	})
	mux.HandleFunc("GET /v1/phone", func(w http.ResponseWriter, req *http.Request) {
		h.websocket(phone, w, req)
	})
	if h.setup != nil {
		h.setup.routes(mux)
	}
	if artifactDir != "" && (downloadToken != nil || h.setup != nil) {
		mux.HandleFunc("GET /downloads/{file}", func(w http.ResponseWriter, req *http.Request) {
			name := req.PathValue("file")
			contentType, allowed := downloadFiles[name]
			if !allowed {
				http.NotFound(w, req)
				return
			}
			user, token, ok := req.BasicAuth()
			hash := sha256.Sum256([]byte(token))
			publicSetup := h.setup != nil && name == "codex-remote-windows.zip"
			if !publicSetup && downloadToken == nil {
				http.NotFound(w, req)
				return
			}
			if !publicSetup && (!ok || user != "download" || subtle.ConstantTimeCompare(hash[:], downloadToken[:]) != 1) {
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
	digest, valid := decodeTokenDigest(stored)
	if !valid {
		return nil, fmt.Errorf("%s must be a lowercase hex SHA-256 digest", digestEnv)
	}
	return &digest, nil
}

func decodeTokenDigest(value string) ([sha256.Size]byte, bool) {
	var digest [sha256.Size]byte
	if len(value) != sha256.Size*2 || strings.ToLower(value) != value {
		return digest, false
	}
	_, err := hex.Decode(digest[:], []byte(value))
	return digest, err == nil
}

func readPairTokens(decoder *json.Decoder) (tokens [2][sha256.Size]byte, valid bool) {
	if token, err := decoder.Token(); err != nil || token != json.Delim('{') {
		return tokens, false
	}
	var seen [2]bool
	for range 2 {
		field, err := decoder.Token()
		if err != nil {
			return tokens, false
		}
		var which role
		switch field {
		case "desktopTokenSha256":
			which = desktop
		case "phoneTokenSha256":
			which = phone
		default:
			return tokens, false
		}
		var value string
		if seen[which] || decoder.Decode(&value) != nil {
			return tokens, false
		}
		digest, ok := decodeTokenDigest(value)
		if !ok {
			return tokens, false
		}
		tokens[which], seen[which] = digest, true
	}
	end, err := decoder.Token()
	return tokens, err == nil && end == json.Delim('}')
}

func (h *relay) configureAdditionalPairs(raw string, downloadToken *[sha256.Size]byte) error {
	if raw == "" {
		return nil
	}
	if len(raw) > 8<<10 {
		return errors.New("RELAY_ADDITIONAL_PAIRS is too large")
	}
	decoder := json.NewDecoder(strings.NewReader(raw))
	invalidArray := errors.New("RELAY_ADDITIONAL_PAIRS must be a single JSON array")
	if start, err := decoder.Token(); err != nil || start != json.Delim('[') {
		return invalidArray
	}
	seen := map[[sha256.Size]byte]struct{}{h.tokens[desktop]: {}, h.tokens[phone]: {}}
	if downloadToken != nil {
		seen[*downloadToken] = struct{}{}
	}
	var pairs []*relay
	for decoder.More() {
		if len(pairs) >= maxAdditionalPairs {
			return fmt.Errorf("RELAY_ADDITIONAL_PAIRS supports at most %d additional pairs", maxAdditionalPairs)
		}
		tokens, valid := readPairTokens(decoder)
		if !valid {
			return fmt.Errorf("RELAY_ADDITIONAL_PAIRS entry %d must contain exactly one desktopTokenSha256 and one phoneTokenSha256 with lowercase hex SHA-256 digests", len(pairs)+1)
		}
		for _, digest := range tokens {
			if _, duplicate := seen[digest]; duplicate {
				return errors.New("relay tokens must be distinct across all pairs and downloads")
			}
			seen[digest] = struct{}{}
		}
		pair := newRelay(tokens[desktop], tokens[phone])
		pair.queueEntries = h.queueEntries
		pair.allowMultiPhone = h.allowMultiPhone
		pair.requireChallenge = h.requireChallenge
		pair.wakeWebhookURL = h.wakeWebhookURL
		pair.logger = h.logger.With("pair_index", len(pairs)+2)
		pairs = append(pairs, pair)
	}
	if end, err := decoder.Token(); err != nil || end != json.Delim(']') {
		return invalidArray
	}
	if _, err := decoder.Token(); !errors.Is(err, io.EOF) {
		return invalidArray
	}
	h.additionalPairs = pairs
	return nil
}

func (h *relay) configure() error {
	if value := os.Getenv("RELAY_MAX_QUEUE_ENTRIES"); value != "" {
		entries, err := strconv.Atoi(value)
		if err != nil || entries < 1 || entries > 4096 {
			return errors.New("RELAY_MAX_QUEUE_ENTRIES must be an integer from 1 to 4096")
		}
		h.queueEntries = entries
	}
	if value := os.Getenv("RELAY_REQUIRE_CHALLENGE"); value != "" {
		required, err := strconv.ParseBool(value)
		if err != nil {
			return errors.New("RELAY_REQUIRE_CHALLENGE must be a boolean")
		}
		h.requireChallenge = required
	}
	if value := os.Getenv("RELAY_ALLOW_MULTI_PHONE"); value != "" {
		allow, err := strconv.ParseBool(value)
		if err != nil {
			return errors.New("RELAY_ALLOW_MULTI_PHONE must be a boolean")
		}
		h.allowMultiPhone = allow
	}
	if value := strings.TrimSpace(os.Getenv("RELAY_WAKE_WEBHOOK_URL")); value != "" {
		if !strings.HasPrefix(value, "https://") && !strings.HasPrefix(value, "http://127.0.0.1:") {
			return errors.New("RELAY_WAKE_WEBHOOK_URL must use https:// or http://127.0.0.1")
		}
		h.wakeWebhookURL = value
	}
	return nil
}

func serve(ctx context.Context, server *http.Server, listener net.Listener, h *relay) error {
	done := make(chan error, 1)
	go func() { done <- server.Serve(listener) }()
	select {
	case err := <-done:
		if !errors.Is(err, http.ErrServerClosed) {
			return err
		}
	case <-ctx.Done():
		h.shutdown()
		shutdown, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		if err := server.Shutdown(shutdown); err != nil {
			_ = server.Close()
			return err
		}
	}
	return nil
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
	hub := newRelay(*desktopToken, *phoneToken)
	if err := hub.configure(); err != nil {
		log.Fatal(err)
	}
	if err := hub.configureAdditionalPairs(os.Getenv("RELAY_ADDITIONAL_PAIRS"), downloadToken); err != nil {
		log.Fatal(err)
	}
	admin, err := secretDigest("RELAY_SETUP_ADMIN_TOKEN", "RELAY_SETUP_ADMIN_SHA256", false)
	if err != nil {
		log.Fatal(err)
	}
	registry := os.Getenv("RELAY_SETUP_REGISTRY")
	if (admin == nil) != (registry == "") {
		log.Fatal("self-service setup requires an admin digest and registry path")
	}
	if admin != nil {
		hub.setup, err = openDeviceSetup(hub, registry, *admin, downloadToken)
		if err != nil {
			log.Fatal("could not open setup registry: ", err)
		}
	}
	server := &http.Server{
		Addr:              addr,
		Handler:           router(hub, os.Getenv("RELAY_ARTIFACT_DIR"), downloadToken),
		ReadHeaderTimeout: 5 * time.Second,
		IdleTimeout:       25 * time.Second,
		MaxHeaderBytes:    16 << 10,
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	listener, err := net.Listen("tcp", addr)
	if err != nil {
		log.Fatal(err)
	}
	hub.logger.Info("relay listening", "address", addr, "queue_entries", hub.queueEntries, "queue_bytes", maxQueueBytes, "pairs", 1+len(hub.additionalPairs))
	if err := serve(ctx, server, listener, hub); err != nil {
		log.Fatal(err)
	}
}

package main

import (
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	_ "embed"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"time"
	"unicode"
	"unicode/utf8"
)

const setupCodeTTL = 10 * time.Minute

//go:embed setup.html
var setupPage []byte

//go:embed setup.js
var setupScript []byte

type setupDevice struct {
	ID      string `json:"id"`
	Name    string `json:"name"`
	Desktop string `json:"desktopTokenSha256"`
	Phone   string `json:"phoneTokenSha256"`
}

type setupInvite struct {
	until  time.Time
	device setupDevice
}

type deviceSetup struct {
	mu       sync.RWMutex
	hub      *relay
	file     string
	admin    [sha256.Size]byte
	reserved map[[sha256.Size]byte]bool
	devices  []setupDevice
	relays   []*relay
	codes    map[[sha256.Size]byte]setupInvite
}

func validSetupName(name string) bool {
	return strings.TrimSpace(name) == name && name != "" && utf8.RuneCountInString(name) <= 64 &&
		strings.IndexFunc(name, unicode.IsControl) == -1
}

func setupDigest(code string) ([sha256.Size]byte, bool) {
	bytes, err := base64.RawURLEncoding.Strict().DecodeString(code)
	return sha256.Sum256([]byte(code)), err == nil && len(bytes) == 32
}

func setupCode() (string, error) {
	var value [32]byte
	_, err := rand.Read(value[:])
	return base64.RawURLEncoding.EncodeToString(value[:]), err
}

func openDeviceSetup(h *relay, file string, admin [sha256.Size]byte, download *[sha256.Size]byte) (*deviceSetup, error) {
	s := &deviceSetup{hub: h, file: file, admin: admin, reserved: make(map[[sha256.Size]byte]bool),
		devices: []setupDevice{}, codes: make(map[[sha256.Size]byte]setupInvite)}
	for _, pair := range append([]*relay{h}, h.additionalPairs...) {
		for _, digest := range pair.tokens {
			s.reserved[digest] = true
		}
	}
	if download != nil {
		s.reserved[*download] = true
	}
	if s.reserved[admin] {
		return nil, errors.New("setup admin credential must be distinct")
	}
	s.reserved[admin] = true
	if info, err := os.Stat(filepath.Dir(file)); err != nil || !info.IsDir() {
		return nil, errors.New("setup registry directory is unavailable")
	}
	f, err := os.Open(file)
	if errors.Is(err, os.ErrNotExist) {
		return s, nil
	}
	if err != nil {
		return nil, err
	}
	defer f.Close()
	var items []setupDevice
	d := json.NewDecoder(io.LimitReader(f, 32<<10))
	d.DisallowUnknownFields()
	if err := d.Decode(&items); err != nil || items == nil || len(items) > s.capacity() {
		return nil, errors.New("invalid setup registry")
	}
	if err := d.Decode(new(any)); err != io.EOF {
		return nil, errors.New("invalid setup registry trailing data")
	}
	for _, item := range items {
		digest, asID := setupDigest(item.ID)
		tokens, valid := s.newTokens(item)
		if !asID || !valid || !validSetupName(item.Name) || s.reserved[digest] ||
			slices.ContainsFunc(s.devices, func(other setupDevice) bool { return other.ID == item.ID }) {
			return nil, errors.New("invalid or duplicate setup device")
		}
		s.devices = append(s.devices, item)
		s.relays = append(s.relays, s.newRelay(item.ID, tokens))
	}
	return s, nil
}

func (s *deviceSetup) capacity() int {
	return maxAdditionalPairs - len(s.hub.additionalPairs)
}

func (s *deviceSetup) newTokens(item setupDevice) ([2][sha256.Size]byte, bool) {
	a, okA := decodeTokenDigest(item.Desktop)
	b, okB := decodeTokenDigest(item.Phone)
	used := s.reserved[a] || s.reserved[b] ||
		slices.ContainsFunc(s.relays, func(r *relay) bool {
			return r.tokens[desktop] == a || r.tokens[desktop] == b || r.tokens[phone] == a || r.tokens[phone] == b
		})
	return [2][sha256.Size]byte{a, b}, okA && okB && a != b && !used
}

func (s *deviceSetup) newRelay(id string, tokens [2][sha256.Size]byte) *relay {
	pair := newRelay(tokens[desktop], tokens[phone])
	pair.allowMultiPhone = s.hub.allowMultiPhone
	pair.queueEntries = s.hub.queueEntries
	pair.requireChallenge = s.hub.requireChallenge
	pair.logger = s.hub.logger.With("device_id", id[:8])
	return pair
}

func (s *deviceSetup) pairs() []*relay {
	s.mu.RLock()
	defer s.mu.RUnlock()
	// Registry updates replace slices. Existing WebSocket handshakes can use this snapshot.
	return s.relays
}

func (s *deviceSetup) save(items []setupDevice) error {
	f, err := os.CreateTemp(filepath.Dir(s.file), ".setup-*.json")
	if err != nil {
		return err
	}
	defer os.Remove(f.Name())
	err = json.NewEncoder(f).Encode(items)
	if err == nil {
		err = f.Sync()
	}
	closeErr := f.Close()
	if err != nil {
		return err
	}
	if closeErr != nil {
		return closeErr
	}
	return os.Rename(f.Name(), s.file)
}

func (s *deviceSetup) routes(m *http.ServeMux) {
	m.HandleFunc("GET /v1/setup", s.authorize(func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		w.Header().Set("Content-Security-Policy", "default-src 'none'; connect-src 'self'; style-src 'unsafe-inline'; script-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'")
		_, _ = w.Write(setupPage)
	}))
	m.HandleFunc("GET /v1/setup/ui.js", func(w http.ResponseWriter, _ *http.Request) {
		setupHeaders(w)
		w.Header().Set("Content-Type", "text/javascript; charset=utf-8")
		_, _ = w.Write(setupScript)
	})
	m.HandleFunc("POST /v1/setup/invite", s.authorize(s.invite))
	m.HandleFunc("GET /v1/setup/devices", s.authorize(s.list))
	m.HandleFunc("DELETE /v1/setup/devices/{id}", s.authorize(s.revoke))
	m.HandleFunc("POST /v1/setup/register", s.register)
}

func setupHeaders(w http.ResponseWriter) {
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("Referrer-Policy", "no-referrer")
}

func setupJSON(w http.ResponseWriter, status int, body any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(body)
}

func (s *deviceSetup) authorize(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		setupHeaders(w)
		name, secret, ok := r.BasicAuth()
		hash := sha256.Sum256([]byte(secret))
		if !ok || name != "setup" || subtle.ConstantTimeCompare(s.admin[:], hash[:]) != 1 {
			w.Header().Set("WWW-Authenticate", `Basic realm="Codex Remote device setup", charset="UTF-8"`)
			http.Error(w, "Authentication required", http.StatusUnauthorized)
			return
		}
		if (r.Method == http.MethodPost || r.Method == http.MethodDelete) && r.Header.Get("X-Codex-Setup") != "1" {
			http.Error(w, "Setup header required", http.StatusForbidden)
			return
		}
		next(w, r)
	}
}

func (s *deviceSetup) invite(w http.ResponseWriter, _ *http.Request) {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := time.Now()
	for key, inv := range s.codes {
		if !now.Before(inv.until) {
			delete(s.codes, key)
		}
	}
	if len(s.devices) >= s.capacity() || len(s.codes) >= 32 {
		http.Error(w, "Device or invitation limit reached", http.StatusConflict)
		return
	}
	code, err := setupCode()
	if err != nil {
		http.Error(w, "Could not create an invitation", http.StatusServiceUnavailable)
		return
	}
	s.codes[sha256.Sum256([]byte(code))] = setupInvite{until: now.Add(setupCodeTTL)}
	setupJSON(w, http.StatusCreated, map[string]any{"code": code, "expiresInSeconds": int(setupCodeTTL.Seconds())})
}

func (s *deviceSetup) list(w http.ResponseWriter, _ *http.Request) {
	type entry struct {
		ID     string `json:"id"`
		Name   string `json:"name"`
		Online bool   `json:"online"`
	}
	s.mu.RLock()
	defer s.mu.RUnlock()
	result := make([]entry, 0, len(s.devices))
	for i, dev := range s.devices {
		pair := s.relays[i]
		pair.mu.Lock()
		online := pair.desktopConn != nil
		pair.mu.Unlock()
		result = append(result, entry{dev.ID, dev.Name, online})
	}
	setupJSON(w, http.StatusOK, map[string]any{"devices": result, "capacity": s.capacity(), "fixedDevices": 1 + len(s.hub.additionalPairs)})
}

func (s *deviceSetup) register(w http.ResponseWriter, r *http.Request) {
	setupHeaders(w)
	code, prefixed := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
	digest, valid := setupDigest(code)
	if !prefixed || !valid {
		http.Error(w, "An invitation is required", http.StatusUnauthorized)
		return
	}
	s.mu.RLock()
	inv, ok := s.codes[digest]
	s.mu.RUnlock()
	if !ok || !time.Now().Before(inv.until) {
		http.Error(w, "Invitation expired or invalid", http.StatusUnauthorized)
		return
	}
	var requested setupDevice
	_ = http.NewResponseController(w).SetReadDeadline(time.Now().Add(5 * time.Second))
	d := json.NewDecoder(http.MaxBytesReader(w, r.Body, 2048))
	d.DisallowUnknownFields()
	if d.Decode(&requested) != nil || d.Decode(new(any)) != io.EOF || requested.ID != "" || !validSetupName(requested.Name) {
		http.Error(w, "Invalid setup request", http.StatusBadRequest)
		return
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	inv, ok = s.codes[digest]
	if !ok || !time.Now().Before(inv.until) {
		http.Error(w, "Invitation expired or invalid", http.StatusUnauthorized)
		return
	}
	if inv.device.ID != "" {
		requested.ID = inv.device.ID
		if inv.device == requested && slices.Contains(s.devices, requested) {
			setupJSON(w, http.StatusOK, map[string]string{"id": requested.ID})
			return
		}
		http.Error(w, "Invitation already used", http.StatusConflict)
		return
	}
	tokens, valid := s.newTokens(requested)
	if !valid || len(s.devices) >= s.capacity() {
		http.Error(w, "Device credentials unavailable or device limit reached", http.StatusConflict)
		return
	}
	id, err := setupCode()
	if err != nil {
		http.Error(w, "Could not create a device", http.StatusServiceUnavailable)
		return
	}
	requested.ID = id
	items := append(slices.Clone(s.devices), requested)
	if err := s.save(items); err != nil {
		s.hub.logger.Error("could not write setup registry")
		http.Error(w, "Could not save device", http.StatusServiceUnavailable)
		return
	}
	s.devices = items
	s.relays = append(slices.Clone(s.relays), s.newRelay(id, tokens))
	inv.device = requested
	s.codes[digest] = inv
	setupJSON(w, http.StatusCreated, map[string]string{"id": id})
}

func (s *deviceSetup) revoke(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	s.mu.Lock()
	index := slices.IndexFunc(s.devices, func(d setupDevice) bool { return d.ID == id })
	if index < 0 {
		s.mu.Unlock()
		http.NotFound(w, r)
		return
	}
	items := slices.Delete(slices.Clone(s.devices), index, index+1)
	if err := s.save(items); err != nil {
		s.mu.Unlock()
		s.hub.logger.Error("could not write setup registry")
		http.Error(w, "Could not remove device", http.StatusServiceUnavailable)
		return
	}
	pair := s.relays[index]
	s.devices = items
	s.relays = slices.Delete(slices.Clone(s.relays), index, index+1)
	s.mu.Unlock()
	pair.shutdown()
	w.WriteHeader(http.StatusNoContent)
}

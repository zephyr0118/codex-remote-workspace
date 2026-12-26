package main

import (
	"encoding/base64"
	"time"

	"github.com/gorilla/websocket"
)

// A child socket is authenticated with its own role credential and also bound
// to one live primary socket. It never joins presence or handles any commands.
const maxFileEnvelope = 294912 + 512 + 5 + 28

func (h *relay) attachLane(s *socket) *socket {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.closing || s.laneTicket == "" {
		return nil
	}
	parent := h.desktopConn
	if s.role == phone {
		parent = nil
		for p := range h.phones {
			if p.fileTicket == s.laneTicket {
				parent = p
				break
			}
		}
	}
	if parent == nil || parent.fileTicket != s.laneTicket {
		return nil
	}
	s.duplex = parent.duplex
	for i, child := range parent.lanes {
		if i >= 4 && !parent.duplex {
			break
		}
		if child == nil {
			parent.lanes[i] = s
			return parent
		}
	}
	return nil
}

func (h *relay) serveLane(s *socket) {
	parent := h.attachLane(s)
	if parent == nil {
		s.close(websocket.ClosePolicyViolation, "invalid file session")
		return
	}
	defer func() {
		h.mu.Lock()
		for i, v := range parent.lanes {
			if v == s {
				parent.lanes[i] = nil
			}
		}
		h.mu.Unlock()
	}()
	s.conn.SetReadLimit(maxFileEnvelope)
	// For a receive-only socket, WebSocket pings rather than application writes
	// must keep a long download alive beyond the normal idle deadline.
	replyPing := s.conn.PingHandler()
	s.conn.SetPingHandler(func(data string) error {
		if err := s.conn.SetReadDeadline(time.Now().Add(pongTimeout)); err != nil {
			return err
		}
		return replyPing(data)
	})
	if s.write([]byte(`{"type":"fileReady"}`)) != nil {
		return
	}
	// One writer per lane. A slow lane cannot stall presence, chat or another lane.
	go func() {
		defer s.close(websocket.CloseGoingAway, "file lane closed")
		ping := time.NewTicker(pingInterval)
		defer ping.Stop()
		for {
			select {
			case <-s.done:
				return
			case <-parent.done:
				return
			case <-ping.C:
				if s.conn.WriteControl(websocket.PingMessage, nil, time.Now().Add(writeTimeout)) != nil {
					return
				}
			case b := <-s.out:
				_ = s.conn.SetWriteDeadline(time.Now().Add(writeTimeout))
				if s.conn.WriteMessage(websocket.BinaryMessage, b) != nil {
					return
				}
				s.outMu.Lock()
				s.outBytes -= len(b)
				s.outMu.Unlock()
			}
		}
	}()
	for {
		_ = s.conn.SetReadDeadline(time.Now().Add(pongTimeout))
		typ, b, err := s.conn.ReadMessage()
		if err != nil {
			return
		}
		if (s.role == phone && (!s.duplex || len(b) > 262144+512+5+28)) || typ != websocket.BinaryMessage || len(b) < 29 || len(b) > maxFileEnvelope {
			s.close(websocket.ClosePolicyViolation, "invalid file frame")
			return
		}
		if s.role == phone {
			h.forwardUpload(parent, b)
		} else {
			h.forwardFile(parent, b)
		}
	}
}

// Pick the least queued lane and rotate ties. Keep at most four blocks per
// lane, including the write in flight. A receiver without lanes remains on v1.
func (p *socket) queueFile(b []byte) bool {
	best, smallest := -1, 3*maxFileEnvelope+1
	for i := range p.lanes {
		j := (p.nextLane + i) % len(p.lanes)
		if s := p.lanes[j]; s != nil {
			s.outMu.Lock()
			n := s.outBytes
			s.outMu.Unlock()
			if n < smallest {
				best, smallest = j, n
			}
		}
	}
	if best < 0 {
		return false
	}
	p.nextLane = (best + 1) % len(p.lanes)
	return p.lanes[best].enqueue(b)
}

func (h *relay) forwardFile(parent *socket, b []byte) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.closing || parent != h.desktopConn {
		return
	}
	var compat []byte
	for p := range h.phones {
		if p.queueFile(b) {
			parent.forwarded.Add(1)
			continue
		}
		if compat == nil {
			compat = append([]byte(`{"sealed":"`), base64.StdEncoding.EncodeToString(b)...)
			compat = append(compat, '"', '}')
		}
		// File reads alone can be repeated. Never disconnect chat on lane overflow.
		if p.enqueue(compat) {
			parent.forwarded.Add(1)
		}
	}
}

// Uploads never enter the generic command stream via a child socket.
// If the receiving desktop has not warmed up, only the sender can retry.
func (h *relay) forwardUpload(parent *socket, b []byte) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if _, live := h.phones[parent]; !live || h.closing || h.desktopConn == nil || !h.desktopConn.duplex {
		return
	}
	if h.desktopConn.queueFile(b) {
		parent.forwarded.Add(1)
	}
}

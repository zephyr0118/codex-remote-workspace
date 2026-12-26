package main

import (
	"bytes"
	"github.com/gorilla/websocket"
	"net/http/httptest"
	"testing"
	"time"
)

func primary(t *testing.T, server, role, token string) (*websocket.Conn, string) {
	t.Helper()
	c := connect(t, server, role+"?files=1", token)
	var m struct{ FileTicket string }
	if err := c.ReadJSON(&m); err != nil || len(m.FileTicket) != 64 {
		t.Fatal("no file ticket", err)
	}
	return c, m.FileTicket
}

func openLane(t *testing.T, server, role, token, ticket string, ok bool) *websocket.Conn {
	t.Helper()
	c := dial(t, server, role)
	if err := c.WriteJSON(map[string]string{"lane": ticket, "credential": token}); err != nil {
		t.Fatal(err)
	}
	if ok {
		receive(t, c, []byte(`{"type":"fileReady"}`))
	} else {
		expectClose(t, c, websocket.ClosePolicyViolation)
	}
	return c
}

func TestFileLaneIsolation(t *testing.T) {
	h := testRelay()
	server := httptest.NewServer(router(h, "", nil))
	defer server.Close()
	pc, dt := primary(t, server.URL, "desktop", testDesktop)
	receive(t, pc, offlineMessage)
	mobile, pt := primary(t, server.URL, "phone", testPhone)
	receive(t, mobile, onlineMessage)
	receive(t, pc, onlineMessage)
	openLane(t, server.URL, "phone", testPhone, dt, false)
	openLane(t, server.URL, "desktop", testPhone, dt, false)
	openLane(t, server.URL, "desktop", testDesktop, pt, false)
	lane := openLane(t, server.URL, "desktop", testDesktop, dt, true)
	// An older receiver still gets a sealed JSON frame.
	b := bytes.Repeat([]byte{99}, 127)
	if err := lane.WriteMessage(websocket.BinaryMessage, b); err != nil {
		t.Fatal(err)
	}
	receive(t, mobile, sealed(127, false))
	var phones []*websocket.Conn
	for range 4 {
		phones = append(phones, openLane(t, server.URL, "phone", testPhone, pt, true))
	}
	openLane(t, server.URL, "phone", testPhone, pt, false)
	for i := range phones {
		b[0] = byte(i)
		if err := lane.WriteMessage(websocket.BinaryMessage, b); err != nil {
			t.Fatal(err)
		}
		phones[i].SetReadDeadline(time.Now().Add(2 * time.Second))
		typ, data, err := phones[i].ReadMessage()
		if err != nil || typ != websocket.BinaryMessage || !bytes.Equal(b, data) {
			t.Fatal("misrouted", err)
		}
	}
	transmit(t, phones[0], sealed(30, false))
	expectClose(t, phones[0], websocket.ClosePolicyViolation)
	transmit(t, lane, sealed(30, false))
	expectClose(t, lane, websocket.ClosePolicyViolation)
	transmit(t, mobile, []byte(`{"type":"ping"}`))
	receive(t, mobile, pongMessage)
	transmit(t, pc, sealed(30, false))
	receive(t, mobile, sealed(30, false))
	replacement, _ := primary(t, server.URL, "phone", testPhone)
	receive(t, replacement, onlineMessage)
	expectClose(t, phones[1], websocket.CloseGoingAway)
	openLane(t, server.URL, "phone", testPhone, pt, false)
}

func TestDuplexChannels(t *testing.T) {
	h := testRelay()
	server := httptest.NewServer(router(h, "", nil))
	defer server.Close()
	open := func(role, token string) (*websocket.Conn, string) {
		c := connect(t, server.URL, role+"?files=1&duplex=1", token)
		var ready struct {
			FileTicket string
			Duplex     int
		}
		if err := c.ReadJSON(&ready); err != nil || ready.Duplex != 8 || len(ready.FileTicket) != 64 {
			t.Fatal("duplex handshake")
		}
		return c, ready.FileTicket
	}
	pc, dt := open("desktop", testDesktop)
	receive(t, pc, offlineMessage)
	mobile, pt := open("phone", testPhone)
	receive(t, mobile, onlineMessage)
	receive(t, pc, onlineMessage)
	var pcs, mobs []*websocket.Conn
	for range 8 {
		pcs = append(pcs, openLane(t, server.URL, "desktop", testDesktop, dt, true))
		mobs = append(mobs, openLane(t, server.URL, "phone", testPhone, pt, true))
	}
	openLane(t, server.URL, "phone", testPhone, pt, false)
	for i := range pcs {
		b := bytes.Repeat([]byte{byte(i)}, 262144+545)
		if err := mobs[i].WriteMessage(websocket.BinaryMessage, b); err != nil {
			t.Fatal(err)
		}
		pcs[i].SetReadDeadline(time.Now().Add(3 * time.Second))
		typ, data, err := pcs[i].ReadMessage()
		if err != nil || typ != websocket.BinaryMessage || !bytes.Equal(b, data) {
			t.Fatal("wrong upload", err)
		}
	}
	transmit(t, mobs[0], sealed(30, false))
	expectClose(t, mobs[0], websocket.ClosePolicyViolation)
	transmit(t, mobile, sealed(31, false))
	receive(t, pc, sealed(31, false))
}

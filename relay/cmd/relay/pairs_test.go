package main

import (
	"crypto/sha256"
	"fmt"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/gorilla/websocket"
)

const (
	secondDesktop = "test-second-desktop-token-for-pair-routing"
	secondPhone   = "test-second-phone-token-for-pair-routing"
)

func secondPairJSON(desktopToken, phoneToken string) string {
	return fmt.Sprintf(`{"phoneTokenSha256":"%x","desktopTokenSha256":"%x"}`, sha256.Sum256([]byte(phoneToken)), sha256.Sum256([]byte(desktopToken)))
}

func configureSecondPair(t *testing.T, hub *relay) {
	t.Helper()
	if err := hub.configureAdditionalPairs("["+secondPairJSON(secondDesktop, secondPhone)+"]", nil); err != nil {
		t.Fatal(err)
	}
}

func TestSameOriginPairsRouteOnlyToTheirOwnPeers(t *testing.T) {
	for _, name := range []string{"token", "challenge"} {
		t.Run(name, func(t *testing.T) {
			hub := testRelay()
			hub.requireChallenge = name == "challenge"
			configureSecondPair(t, hub)
			server := httptest.NewServer(router(hub, "", nil))
			defer server.Close()

			join := func(side, token string, wantPresence []byte) *websocket.Conn {
				var conn *websocket.Conn
				if hub.requireChallenge {
					var nonce string
					conn, nonce = challenge(t, server.URL, side)
					prove(t, conn, side, nonce, token)
				} else {
					conn = connect(t, server.URL, side, token)
				}
				receive(t, conn, readyMessage)
				receive(t, conn, wantPresence)
				return conn
			}
			if hub.requireChallenge {
				expectClose(t, connect(t, server.URL, "desktop", secondDesktop), websocket.ClosePolicyViolation)
				pc, nonce := challenge(t, server.URL, "desktop")
				prove(t, pc, "desktop", nonce, secondPhone)
				expectClose(t, pc, websocket.ClosePolicyViolation)
			} else {
				expectClose(t, connect(t, server.URL, "desktop", secondPhone), websocket.ClosePolicyViolation)
			}

			aDesk := join("desktop", testDesktop, offlineMessage)
			bDesk := join("desktop", secondDesktop, offlineMessage)
			bPhone := join("phone", secondPhone, onlineMessage)
			receive(t, bDesk, onlineMessage)

			// A desktop must remain offline from its phone while B's phone is already online.
			transmit(t, aDesk, sealed(31, false))
			receive(t, aDesk, peerOffline)
			aPhone := join("phone", testPhone, onlineMessage)
			receive(t, aDesk, onlineMessage)

			aRequest, bRequest := sealed(32, false), sealed(33, false)
			transmit(t, bPhone, bRequest)
			transmit(t, aPhone, aRequest)
			receive(t, aDesk, aRequest)
			receive(t, bDesk, bRequest)
			aReply, bReply := sealed(34, false), sealed(35, false)
			transmit(t, aDesk, aReply)
			transmit(t, bDesk, bReply)
			receive(t, bPhone, bReply)
			receive(t, aPhone, aReply)

			nextB := join("desktop", secondDesktop, onlineMessage)
			expectClose(t, bDesk, websocket.CloseGoingAway)
			transmit(t, bPhone, bRequest)
			receive(t, nextB, bRequest)
			transmit(t, aPhone, aRequest)
			receive(t, aDesk, aRequest)

			_ = nextB.Close()
			receive(t, bPhone, offlineMessage)
			transmit(t, aDesk, aReply)
			receive(t, aPhone, aReply)
		})
	}
}

func TestAdditionalPairConfigRejectsInvalidAndOverlappingRoutes(t *testing.T) {
	valid := secondPairJSON(secondDesktop, secondPhone)
	first := sha256.Sum256([]byte(secondDesktop))
	second := sha256.Sum256([]byte(secondPhone))
	download := sha256.Sum256([]byte(testDownload))
	cases := map[string]string{
		"non-array":             "null",
		"appended-value":        "[" + valid + "] []",
		"missing-field":         fmt.Sprintf(`[{"desktopTokenSha256":"%x"}]`, first),
		"unknown-field":         fmt.Sprintf(`[{"desktopTokenSha256":"%x","wrong":"%x"}]`, first, second),
		"duplicate-field":       fmt.Sprintf(`[{"desktopTokenSha256":"%x","desktopTokenSha256":"%x"}]`, first, second),
		"duplicate-extra-field": strings.Replace(valid, "}", fmt.Sprintf(`,"desktopTokenSha256":"%x"}`, second), 1),
		"non-lowercase-digest":  fmt.Sprintf(`[{"desktopTokenSha256":"%X","phoneTokenSha256":"%x"}]`, first, second),
		"raw-token":             fmt.Sprintf(`[{"desktopTokenSha256":"%s","phoneTokenSha256":"%x"}]`, secondDesktop, second),
		"existing-role":         "[" + secondPairJSON(testPhone, secondPhone) + "]",
		"same-pair":             "[" + secondPairJSON(secondDesktop, secondDesktop) + "]",
		"other-pair":            "[" + valid + "," + secondPairJSON(secondPhone, "third-phone") + "]",
		"download-role":         "[" + secondPairJSON(secondDesktop, testDownload) + "]",
		"oversized":             "[" + strings.Repeat(" ", 8<<10) + "]",
	}
	cases["duplicate-extra-field"] = "[" + cases["duplicate-extra-field"] + "]"
	var many []string
	for i := range maxAdditionalPairs + 1 {
		many = append(many, secondPairJSON(fmt.Sprintf("desktop-%d", i), fmt.Sprintf("phone-%d", i)))
	}
	cases["too-many-pairs"] = "[" + strings.Join(many, ",") + "]"

	for name, raw := range cases {
		t.Run(name, func(t *testing.T) {
			hub := testRelay()
			err := hub.configureAdditionalPairs(raw, &download)
			if err == nil || len(hub.additionalPairs) != 0 {
				t.Fatal("relay accepted invalid pairing config")
			}
			if strings.Contains(err.Error(), secondDesktop) || strings.Contains(err.Error(), fmt.Sprintf("%x", first)) {
				t.Fatal("validation error leaked credential material")
			}
		})
	}
	hub := testRelay()
	raw := "[" + strings.Join(many[:maxAdditionalPairs], ",") + "]"
	if err := hub.configureAdditionalPairs(raw, &download); err != nil || len(hub.additionalPairs) != maxAdditionalPairs {
		t.Fatalf("relay rejected the supported number of pairs: %v", err)
	}
}

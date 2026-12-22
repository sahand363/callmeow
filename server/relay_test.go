package main

import (
	"time"

	"github.com/gorilla/websocket"

	"bytes"
	"encoding/json"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestSanitizeSignal(t *testing.T) {
	relay := "203.0.113.7"
	keep := "candidate:1 1 udp 41885439 203.0.113.7 50000 typ relay raddr 0.0.0.0 rport 0 generation 0"
	drop := []string{
		"candidate:2 1 udp 2122260223 192.168.1.5 40000 typ host generation 0",
		"candidate:3 1 udp 1686052607 5.6.7.8 40000 typ srflx raddr 192.168.1.5 rport 40000",
		"candidate:4 1 udp 41885439 5.6.7.9 50000 typ relay raddr 0.0.0.0 rport 0", // the main server's TURN
	}
	if sanitizeSignal(map[string]any{"kind": "ice", "candidate": keep}, relay) == nil {
		t.Fatal("relay candidate on the relay was dropped")
	}
	for _, c := range drop {
		if sanitizeSignal(map[string]any{"kind": "ice", "candidate": c}, relay) != nil {
			t.Fatalf("leaked %s", c)
		}
	}
	sdp := "v=0\r\nc=IN IP4 5.6.7.8\r\na=candidate:" + strings.TrimPrefix(drop[1], "candidate:") + "\r\na=" + keep + "\r\na=mid:0\r\n"
	out := sanitizeSignal(map[string]any{"kind": "offer", "sdp": sdp}, relay).(map[string]any)["sdp"].(string)
	if strings.Contains(out, "5.6.7.8") || strings.Contains(out, "192.168") || !strings.Contains(out, "203.0.113.7 50000 typ relay") || !strings.Contains(out, "a=mid:0") {
		t.Fatalf("bad sdp: %q", out)
	}
	// camera toggles and the like pass untouched
	if sanitizeSignal(map[string]any{"kind": "cam", "on": true}, relay) == nil {
		t.Fatal("non-address signal dropped")
	}
}

func TestRelayFlow(t *testing.T) {
	e := setup(t)
	_ = updateCfg(func(c *Config) { c.PublicIP = "198.51.100.1"; c.TurnPort = 3478 })
	get := func(uid int64, path string) (int, map[string]any) {
		req, _ := http.NewRequest("GET", e.srv.URL+path, nil)
		req.Header.Set("Authorization", "Bearer "+e.tok[uid])
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		out := map[string]any{}
		_ = json.NewDecoder(resp.Body).Decode(&out)
		return resp.StatusCode, out
	}
	// direct: our own TURN
	_, ice := get(e.a, "/api/ice")
	if b, _ := json.Marshal(ice); !strings.Contains(string(b), "198.51.100.1") {
		t.Fatalf("direct ice: %s", b)
	}
	// the test client comes from 127.0.0.1: make that a relay
	rl := Relay{ID: "r1", Name: "uk", IP: "127.0.0.1", Key: "k", CreatedAt: now()}
	_ = updateCfg(func(c *Config) { c.Relays = []Relay{rl} })
	hello := func(key string) int {
		body, _ := json.Marshal(map[string]any{"id": "r1", "key": key, "port": 8443, "turn_port": 3479, "version": "x"})
		resp, err := http.Post(e.srv.URL+"/api/relay/hello", "application/json", bytes.NewReader(body))
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
		return resp.StatusCode
	}
	if hello("wrong") != 403 || hello("k") != 200 {
		t.Fatal("hello auth")
	}
	if r := relayByID("r1"); r.Port != 8443 || r.TurnPort != 3479 {
		t.Fatalf("hello not saved: %+v", r)
	}
	_, ice = get(e.a, "/api/ice")
	b, _ := json.Marshal(ice)
	if strings.Contains(string(b), "198.51.100.1") || !strings.Contains(string(b), "127.0.0.1:3479") || ice["transport_policy"] != "relay" {
		t.Fatalf("via relay ice leaks or is wrong: %s", b)
	}
	// the panel isn't there through a relay
	rec := httptest.NewRecorder()
	req := httptest.NewRequest("GET", getCfg().PanelPath+"/", nil)
	req.RemoteAddr = "127.0.0.1:5555"
	securityHeaders(routes(getCfg().PanelPath)).ServeHTTP(rec, req)
	if rec.Code != 404 {
		t.Fatalf("panel via relay: %d", rec.Code)
	}
	// token round trip
	tok, err := decodeRelayToken(makeRelayToken(rl))
	if err != nil || tok.Key != "k" || tok.Upstream != "198.51.100.1:8443" || tok.TurnSecret != getCfg().TurnSecret {
		t.Fatalf("token: %+v %v", tok, err)
	}
}

func TestRelayPipe(t *testing.T) {
	e := setup(t)
	rc := RelayConfig{Upstream: strings.TrimPrefix(e.srv.URL, "http://")}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go relayPipe(rc, c)
		}
	}()
	for i := 0; i < 3; i++ { // several requests, new connections each
		resp, err := http.Get("http://" + ln.Addr().String() + "/api/app")
		if err != nil {
			t.Fatal(err)
		}
		var v map[string]any
		_ = json.NewDecoder(resp.Body).Decode(&v)
		resp.Body.Close()
		if v["server_version"] != Version {
			t.Fatalf("through the relay: %v", v)
		}
	}
}

// The app's socket through a relay: the WebSocket upgrade must pass the byte pipe.
func TestRelayWebSocket(t *testing.T) {
	e := setup(t)
	rc := RelayConfig{Upstream: strings.TrimPrefix(e.srv.URL, "http://")}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go relayPipe(rc, c)
		}
	}()
	h := http.Header{}
	h.Set("Authorization", "Bearer "+e.tok[e.a])
	ws, _, err := websocket.DefaultDialer.Dial("ws://"+ln.Addr().String()+"/ws", h)
	if err != nil {
		t.Fatalf("socket through relay: %v", err)
	}
	defer ws.Close()
	_ = ws.WriteJSON(map[string]any{"type": "ping"})
	_ = ws.SetReadDeadline(time.Now().Add(5 * time.Second))
	for {
		var ev map[string]any
		if err := ws.ReadJSON(&ev); err != nil {
			t.Fatalf("no pong: %v", err)
		}
		if ev["type"] == "pong" {
			return
		}
	}
}

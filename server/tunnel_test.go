package main

import (
	"net"
	"net/http"
	"strconv"
	"testing"
	"time"

	"github.com/pion/turn/v5"
	"github.com/pion/webrtc/v4"
)

// A phone "here" reaches the relay's TURN only through this server's app port and the relay's
// tunnel; a phone "abroad" uses the relay's TURN directly. They must still connect.
func TestTunnelCall(t *testing.T) {
	setup(t)
	secret := getCfg().TurnSecret

	// the relay's coturn, stood in for by pion's TURN server on loopback TCP
	tl, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	ts, err := turn.NewServer(turn.ServerConfig{
		Realm:       "callmeow",
		AuthHandler: turn.LongTermTURNRESTAuthHandler(secret, nil),
		ListenerConfigs: []turn.ListenerConfig{{
			Listener:              tl,
			RelayAddressGenerator: &turn.RelayAddressGeneratorStatic{RelayAddress: net.ParseIP("127.0.0.1"), Address: "127.0.0.1"},
		}},
	})
	if err != nil {
		t.Fatal(err)
	}
	defer ts.Close()
	turnPort := tl.Addr().(*net.TCPAddr).Port

	// this server's app port, with TURN sniffing
	ln, _ := net.Listen("tcp4", "127.0.0.1:0")
	appPort := ln.Addr().(*net.TCPAddr).Port
	srv := &http.Server{Handler: routes(getCfg().PanelPath)}
	go srv.Serve(newSniffListener(ln))
	defer srv.Close()

	rl := Relay{ID: "r1", Key: "k1", IP: "127.0.0.2", Name: "x", TurnPort: turnPort}
	_ = updateCfg(func(c *Config) { c.Relays = []Relay{rl} })
	go relayTunnels(RelayConfig{ID: "r1", Key: "k1", Upstream: "127.0.0.1:" + strconv.Itoa(appPort), TurnPort: turnPort})
	for i := 0; i < 50 && !tunnelReady("r1"); i++ {
		time.Sleep(50 * time.Millisecond)
	}
	if !tunnelReady("r1") {
		t.Fatal("relay opened no tunnel")
	}
	noteTurnRoute("127.0.0.1", "r1")

	// 0.8.1: the phone abroad reaches the relay's coturn through the relay's app port
	rln, _ := net.Listen("tcp4", "127.0.0.1:0")
	defer rln.Close()
	rcfg := RelayConfig{ID: "r1", Key: "k1", Upstream: "127.0.0.1:" + strconv.Itoa(appPort), TurnPort: turnPort}
	go func() {
		for {
			c, err := rln.Accept()
			if err != nil {
				return
			}
			go relayConn(rcfg, c)
		}
	}()
	relayApp := rln.Addr().(*net.TCPAddr).Port

	user, pass := turnCreds("1")
	here, _ := webrtc.NewPeerConnection(webrtc.Configuration{
		ICEServers:         []webrtc.ICEServer{{URLs: []string{"turn:127.0.0.1:" + strconv.Itoa(appPort) + "?transport=tcp"}, Username: user, Credential: pass}},
		ICETransportPolicy: webrtc.ICETransportPolicyRelay,
	})
	abroad, _ := webrtc.NewPeerConnection(webrtc.Configuration{
		ICEServers:         []webrtc.ICEServer{{URLs: []string{"turn:127.0.0.1:" + strconv.Itoa(relayApp) + "?transport=tcp"}, Username: user, Credential: pass}},
		ICETransportPolicy: webrtc.ICETransportPolicyRelay,
	})
	defer here.Close()
	defer abroad.Close()
	here.OnICECandidate(func(c *webrtc.ICECandidate) {
		if c != nil {
			_ = abroad.AddICECandidate(c.ToJSON())
		}
	})
	abroad.OnICECandidate(func(c *webrtc.ICECandidate) {
		if c != nil {
			_ = here.AddICECandidate(c.ToJSON())
		}
	})
	got := make(chan string, 1)
	abroad.OnDataChannel(func(d *webrtc.DataChannel) {
		d.OnMessage(func(m webrtc.DataChannelMessage) { got <- string(m.Data) })
	})
	dc, _ := here.CreateDataChannel("meow", nil)
	dc.OnOpen(func() { _ = dc.SendText("meow") })
	offer, _ := here.CreateOffer(nil)
	_ = here.SetLocalDescription(offer)
	_ = abroad.SetRemoteDescription(offer)
	ans, _ := abroad.CreateAnswer(nil)
	_ = abroad.SetLocalDescription(ans)
	_ = here.SetRemoteDescription(ans)
	select {
	case m := <-got:
		if m != "meow" {
			t.Fatal(m)
		}
	case <-time.After(20 * time.Second):
		t.Fatalf("no media through the tunnel (here %s, abroad %s)", here.ConnectionState(), abroad.ConnectionState())
	}

	// plain HTTP still works on the same port
	resp, err := http.Get("http://127.0.0.1:" + strconv.Itoa(appPort) + "/api/app")
	if err != nil || resp.StatusCode >= 500 {
		t.Fatalf("http on the app port: %v", err)
	}
}

// plain HTTP through the relay's app port still reaches the main server
func TestRelayConnHTTP(t *testing.T) {
	e := setup(t)
	rc := RelayConfig{Upstream: e.srv.Listener.Addr().String(), TurnPort: 1}
	ln, _ := net.Listen("tcp4", "127.0.0.1:0")
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go relayConn(rc, c)
		}
	}()
	resp, err := http.Get("http://" + ln.Addr().String() + "/api/app")
	if err != nil || resp.StatusCode != 200 {
		t.Fatalf("http through relayConn: %v", err)
	}
}

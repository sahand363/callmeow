package main

import (
	"encoding/json"
	"net"
	"net/http"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/gorilla/websocket"
	"github.com/pion/webrtc/v4"
	"github.com/pion/webrtc/v4/pkg/media"
)

// a fake phone: a socket plus a pion peer that sends a voice track and answers the server's offers
type fakePhone struct {
	t    *testing.T
	uid  int64
	ws   *websocket.Conn
	wmu  sync.Mutex
	pc   *webrtc.PeerConnection
	got  chan map[string]any // every event
	mu   sync.Mutex
	from map[string]bool // stream ids we receive audio from
	room int64
}

func freeUDP(t *testing.T) int {
	c, err := net.ListenUDP("udp", &net.UDPAddr{})
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	return c.LocalAddr().(*net.UDPAddr).Port
}

func (e *testEnv) phone(uid int64) *fakePhone {
	e.t.Helper()
	h := http.Header{}
	h.Set("Authorization", "Bearer "+e.tok[uid])
	ws, _, err := websocket.DefaultDialer.Dial("ws"+strings.TrimPrefix(e.srv.URL, "http")+"/ws", h)
	if err != nil {
		e.t.Fatal(err)
	}
	f := &fakePhone{t: e.t, uid: uid, ws: ws, got: make(chan map[string]any, 256), from: map[string]bool{}}
	go func() {
		for {
			_, b, err := ws.ReadMessage()
			if err != nil {
				return
			}
			var ev map[string]any
			_ = json.Unmarshal(b, &ev)
			if str(ev["type"]) == "room_signal" {
				f.signal(ev["data"].(map[string]any))
				continue
			}
			f.got <- ev
		}
	}()
	e.t.Cleanup(func() {
		ws.Close()
		if f.pc != nil {
			f.pc.Close()
		}
	})
	return f
}

func (f *fakePhone) send(v map[string]any) {
	f.wmu.Lock()
	defer f.wmu.Unlock()
	_ = f.ws.WriteJSON(v)
}

func (f *fakePhone) wait(typ string) map[string]any {
	f.t.Helper()
	deadline := time.After(10 * time.Second)
	for {
		select {
		case ev := <-f.got:
			if str(ev["type"]) == typ {
				return ev
			}
		case <-deadline:
			f.t.Fatalf("phone %d: no %s", f.uid, typ)
		}
	}
}

func (f *fakePhone) start() {
	pc, err := webrtc.NewPeerConnection(webrtc.Configuration{})
	if err != nil {
		f.t.Fatal(err)
	}
	track, _ := webrtc.NewTrackLocalStaticSample(webrtc.RTPCodecCapability{MimeType: webrtc.MimeTypeOpus, ClockRate: 48000, Channels: 2}, "a", "me")
	if _, err := pc.AddTrack(track); err != nil {
		f.t.Fatal(err)
	}
	pc.OnICECandidate(func(c *webrtc.ICECandidate) {
		if c == nil {
			return
		}
		j := c.ToJSON()
		f.send(map[string]any{"type": "room_signal", "room_id": f.room, "data": map[string]any{"kind": "ice", "candidate": j.Candidate, "mid": *j.SDPMid, "index": *j.SDPMLineIndex}})
	})
	pc.OnTrack(func(t *webrtc.TrackRemote, _ *webrtc.RTPReceiver) {
		buf := make([]byte, 1500)
		if _, _, err := t.Read(buf); err == nil { // a packet arrived from this person
			f.mu.Lock()
			f.from[t.StreamID()] = true
			f.mu.Unlock()
		}
	})
	go func() { // 20 ms of "voice" forever
		for range time.Tick(20 * time.Millisecond) {
			if track.WriteSample(media.Sample{Data: []byte{0xf8, 0xff, 0xfe}, Duration: 20 * time.Millisecond}) != nil {
				return
			}
		}
	}()
	f.pc = pc
}

func (f *fakePhone) signal(d map[string]any) {
	switch str(d["kind"]) {
	case "offer":
		if err := f.pc.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeOffer, SDP: str(d["sdp"])}); err != nil {
			f.t.Errorf("offer: %v", err)
			return
		}
		a, err := f.pc.CreateAnswer(nil)
		if err == nil {
			err = f.pc.SetLocalDescription(a)
		}
		if err != nil {
			f.t.Errorf("answer: %v", err)
			return
		}
		f.send(map[string]any{"type": "room_signal", "room_id": f.room, "data": map[string]any{"kind": "answer", "sdp": a.SDP}})
	case "ice":
		mid := str(d["mid"])
		idx := uint16(num(d["index"]))
		_ = f.pc.AddICECandidate(webrtc.ICECandidateInit{Candidate: str(d["candidate"]), SDPMid: &mid, SDPMLineIndex: &idx})
	}
}

func (f *fakePhone) hears(streams ...string) bool {
	f.mu.Lock()
	defer f.mu.Unlock()
	for _, s := range streams {
		if !f.from[s] {
			return false
		}
	}
	return true
}

func TestGroupCall(t *testing.T) {
	e := setup(t)
	port := freeUDP(t)
	_ = updateCfg(func(c *Config) { c.SFUPort = port })
	// a, b, d are all friends; c is a stranger to a
	res, _ := db.Exec(`INSERT INTO users(phone,name,pass_hash,created_at) VALUES('+444444','d','x',?)`, now())
	d, _ := res.LastInsertId()
	e.tok[d] = newToken(d, "test")
	for _, pr := range [][2]int64{{e.a, d}, {e.b, d}} {
		x, y := pair(pr[0], pr[1])
		_, _ = db.Exec(`INSERT INTO friends(a,b,created_at) VALUES(?,?,?)`, x, y, now())
	}

	pa, pb, pd, pc := e.phone(e.a), e.phone(e.b), e.phone(d), e.phone(e.c)
	time.Sleep(100 * time.Millisecond)
	pa.send(map[string]any{"type": "room_create", "ref": "r", "video": false, "invite": []int64{e.b, e.c}})
	created := pa.wait("room_created")
	room := created["room"].(map[string]any)
	id := num(room["id"])
	if inv := room["invited"].([]any); len(inv) != 2 { // a and b; the stranger c is left out
		t.Fatalf("invited: %v", inv)
	}
	pb.wait("room_invite")

	for _, f := range []*fakePhone{pa, pb} {
		f.room = id
		f.start()
		f.send(map[string]any{"type": "room_join", "room_id": id})
	}
	// b, already in the room, adds d (b's friend)
	time.Sleep(300 * time.Millisecond)
	pb.send(map[string]any{"type": "room_invite", "room_id": id, "users": []int64{d}})
	pd.wait("room_invite")
	pd.room = id
	pd.start()
	pd.send(map[string]any{"type": "room_join", "room_id": id})

	sa, sb, sd := "u"+itoa(e.a), "u"+itoa(e.b), "u"+itoa(d)
	ok := func() bool { return pa.hears(sb, sd) && pb.hears(sa, sd) && pd.hears(sa, sb) }
	for i := 0; i < 100 && !ok(); i++ {
		time.Sleep(100 * time.Millisecond)
	}
	if !ok() {
		t.Fatalf("not everyone hears everyone: a=%v b=%v d=%v", pa.from, pb.from, pd.from)
	}
	// the stranger can't get in
	pc.send(map[string]any{"type": "room_join", "room_id": id})
	if ev := pc.wait("room_error"); ev["reason"] != "not_invited" {
		t.Fatalf("stranger: %v", ev)
	}

	// the creator leaves: the room stays for the others, and a can come back
	pa.send(map[string]any{"type": "room_leave", "room_id": id})
	time.Sleep(300 * time.Millisecond)
	if r := getRoom(id); r == nil || len(r.peers) != 2 {
		t.Fatal("room should stay with b and d")
	}
	pa.pc.Close()
	pa.from = map[string]bool{}
	pa.start()
	pa.send(map[string]any{"type": "room_join", "room_id": id})
	for i := 0; i < 100 && !pa.hears(sb, sd); i++ {
		time.Sleep(100 * time.Millisecond)
	}
	if !pa.hears(sb, sd) {
		t.Fatalf("rejoined creator hears %v", pa.from)
	}
	if n := len(roomsFor(e.b)); n != 1 {
		t.Fatalf("rooms for b: %d", n)
	}
}

func itoa(n int64) string { b, _ := json.Marshal(n); return string(b) }

package main

// ---- group calls (0.7.0) ----
//
// A room is a group call routed through this server (an SFU built on pion): every phone sends
// its voice and camera once, to the server, which forwards them to everyone else. So a phone
// uploads one stream however many people are in the room, and no phone learns another's address.
//
// Over the socket:
//   room_create {ref, video, invite:[ids]}  -> room_created {ref, room}; invitees get room_invite
//   room_invite {room_id, users:[ids]}      anyone in the room may add their own friends
//   room_join {room_id}                     -> the server sends an offer (room_signal)
//   room_signal {room_id, data}             answer / ice, both ways; the server always offers
//   room_media {room_id, mic, cam}          what the others see on the tiles
//   room_leave {room_id}, room_decline {room_id}
// Everyone invited gets room_state on every change, so a person who dropped out (or the
// creator) can join again while anyone is still in. A room closes a minute after it empties.

import (
	"crypto/hmac"
	"crypto/sha1"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	"github.com/pion/interceptor"
	"github.com/pion/rtcp"
	"github.com/pion/webrtc/v4"
)

const (
	defaultMaxRoomSize = 8
	maxMaxRoomSize     = 16
	roomEmptyGrace     = 60 * time.Second
)

func (c Config) maxRoomSize() int {
	n := c.MaxRoomSize
	if n <= 0 {
		n = defaultMaxRoomSize
	}
	return min(max(n, 2), maxMaxRoomSize)
}

type roomTrack struct {
	owner  int64
	local  *webrtc.TrackLocalStaticRTP
	remote *webrtc.TrackRemote
	pc     *webrtc.PeerConnection // the owner's, for keyframe requests
}

type roomPeer struct {
	uid    int64
	c      *client // the phone that joined; signals go only to it
	pc     *webrtc.PeerConnection
	mic    bool
	cam    bool
	joined int64

	mu          sync.Mutex
	negotiating bool // an offer is out, waiting for the answer
	again       bool // something changed meanwhile: offer again after the answer
	senders     map[string]*webrtc.RTPSender
}

type room struct {
	ID      int64
	Creator int64
	Video   bool
	Created int64

	mu       sync.Mutex
	invited  map[int64]bool
	declined map[int64]bool
	peers    map[int64]*roomPeer
	tracks   map[string]*roomTrack // by track id
	closeAt  *time.Timer
	closed   bool
}

var (
	roomsMu  sync.Mutex
	rooms    = map[int64]*room{}
	roomSeq  atomic.Int64
	sfuOnce  sync.Once
	sfuAPI   *webrtc.API
	sfuError error
)

func init() { roomSeq.Store(time.Now().UnixMilli()) }

// sfu builds the WebRTC engine once: Opus and VP8 only (every phone can decode what it forwards),
// all media on one UDP port (the app's port number, over UDP).
func sfu() (*webrtc.API, error) {
	sfuOnce.Do(func() {
		c := getCfg()
		m := &webrtc.MediaEngine{}
		if err := m.RegisterCodec(webrtc.RTPCodecParameters{
			RTPCodecCapability: webrtc.RTPCodecCapability{MimeType: webrtc.MimeTypeOpus, ClockRate: 48000, Channels: 2, SDPFmtpLine: "minptime=10;useinbandfec=1"},
			PayloadType:        111,
		}, webrtc.RTPCodecTypeAudio); err != nil {
			sfuError = err
			return
		}
		fb := []webrtc.RTCPFeedback{{Type: "goog-remb"}, {Type: "ccm", Parameter: "fir"}, {Type: "nack"}, {Type: "nack", Parameter: "pli"}}
		if err := m.RegisterCodec(webrtc.RTPCodecParameters{
			RTPCodecCapability: webrtc.RTPCodecCapability{MimeType: webrtc.MimeTypeVP8, ClockRate: 90000, RTCPFeedback: fb},
			PayloadType:        96,
		}, webrtc.RTPCodecTypeVideo); err != nil {
			sfuError = err
			return
		}
		ir := &interceptor.Registry{}
		if err := webrtc.RegisterDefaultInterceptors(m, ir); err != nil {
			sfuError = err
			return
		}
		s := webrtc.SettingEngine{}
		port := c.sfuPort()
		conn, err := net.ListenUDP("udp", &net.UDPAddr{Port: port})
		if err != nil {
			sfuError = fmt.Errorf("group calls: UDP port %d: %w", port, err)
			return
		}
		s.SetICEUDPMux(webrtc.NewICEUDPMux(nil, conn))
		s.SetNetworkTypes([]webrtc.NetworkType{webrtc.NetworkTypeUDP4, webrtc.NetworkTypeUDP6})
		if c.PublicIP != "" {
			s.SetNAT1To1IPs([]string{c.PublicIP}, webrtc.ICECandidateTypeHost)
		}
		sfuAPI = webrtc.NewAPI(webrtc.WithMediaEngine(m), webrtc.WithInterceptorRegistry(ir), webrtc.WithSettingEngine(s))
		log.Printf("group calls: media on UDP %d", port)
	})
	return sfuAPI, sfuError
}

func (c Config) sfuPort() int {
	if c.SFUPort > 0 {
		return c.SFUPort
	}
	port := 8443
	if _, p, err := net.SplitHostPort(c.Listen); err == nil {
		if n, _ := strconv.Atoi(p); n > 0 {
			port = n
		}
	}
	return port
}

// turnCreds are TURN REST credentials, the same kind the phones get.
func turnCreds(name string) (string, string) {
	user := fmt.Sprintf("%d:%s", time.Now().Add(12*time.Hour).Unix(), name)
	mac := hmac.New(sha1.New, []byte(getCfg().TurnSecret))
	mac.Write([]byte(user))
	return user, base64.StdEncoding.EncodeToString(mac.Sum(nil))
}

// pcConfig: a phone behind a relay meets the server on that relay's TURN only, so it never
// sees this server's address; everyone else connects straight to the server's UDP port.
func pcConfig(relayID string) webrtc.Configuration {
	if rl := relayByID(relayID); rl != nil && rl.TurnPort > 0 {
		u, p := turnCreds("sfu")
		if tunnelReady(rl.ID) { // 0.7.1: through the relay's tunnel, in case this server can't reach it
			if port, err := loopbackTURN(rl.ID); err == nil {
				return webrtc.Configuration{
					ICEServers:         []webrtc.ICEServer{{URLs: []string{fmt.Sprintf("turn:127.0.0.1:%d?transport=tcp", port)}, Username: u, Credential: p}},
					ICETransportPolicy: webrtc.ICETransportPolicyRelay,
				}
			}
		}
		return webrtc.Configuration{
			ICEServers: []webrtc.ICEServer{{
				URLs:       []string{fmt.Sprintf("turn:%s:%d?transport=udp", rl.IP, rl.TurnPort), fmt.Sprintf("turn:%s:%d?transport=tcp", rl.IP, rl.TurnPort)},
				Username:   u,
				Credential: p,
			}},
			ICETransportPolicy: webrtc.ICETransportPolicyRelay,
		}
	}
	return webrtc.Configuration{}
}

// ---- state sent to the apps ----

func (r *room) stateLocked() map[string]any {
	ps := []map[string]any{}
	for _, p := range r.peers {
		u, _ := loadUser(p.uid)
		if u == nil {
			continue
		}
		ps = append(ps, map[string]any{"user": u, "mic": p.mic, "cam": p.cam, "joined_at": p.joined})
	}
	inv := []int64{}
	for id := range r.invited {
		inv = append(inv, id)
	}
	dec := []int64{}
	for id := range r.declined {
		dec = append(dec, id)
	}
	return map[string]any{"id": r.ID, "creator": r.Creator, "video": r.Video, "created_at": r.Created,
		"max": getCfg().maxRoomSize(), "participants": ps, "invited": inv, "declined": dec}
}

// broadcastLocked tells everyone invited (in the room or not) how the room looks now.
func (r *room) broadcastLocked() {
	st := r.stateLocked()
	for id := range r.invited {
		hub.send(id, map[string]any{"type": "room_state", "room": st})
	}
}

func getRoom(id int64) *room {
	roomsMu.Lock()
	defer roomsMu.Unlock()
	return rooms[id]
}

// roomsFor lists the open rooms uid was invited to (for "join again" after a restart).
func roomsFor(uid int64) []map[string]any {
	roomsMu.Lock()
	list := make([]*room, 0, len(rooms))
	for _, r := range rooms {
		list = append(list, r)
	}
	roomsMu.Unlock()
	out := []map[string]any{}
	for _, r := range list {
		r.mu.Lock()
		if r.invited[uid] && !r.closed && len(r.peers) > 0 {
			out = append(out, r.stateLocked())
		}
		r.mu.Unlock()
	}
	return out
}

// ---- socket events ----

func (c *client) handleRoom(typ string, ev map[string]any) {
	switch typ {
	case "room_create":
		if _, err := sfu(); err != nil {
			c.reply(map[string]any{"type": "room_error", "ref": ev["ref"], "reason": "unavailable"})
			return
		}
		video, _ := ev["video"].(bool)
		r := &room{ID: roomSeq.Add(1), Creator: c.uid, Video: video, Created: now(),
			invited: map[int64]bool{c.uid: true}, declined: map[int64]bool{}, peers: map[int64]*roomPeer{}, tracks: map[string]*roomTrack{}}
		roomsMu.Lock()
		rooms[r.ID] = r
		roomsMu.Unlock()
		r.mu.Lock()
		added := r.inviteLocked(c.uid, idList(ev["invite"]))
		st := r.stateLocked()
		r.mu.Unlock()
		c.reply(map[string]any{"type": "room_created", "ref": ev["ref"], "room": st})
		r.ring(c.uid, added, st)
		// nobody joined in a minute (the app crashed?): don't keep it around
		r.scheduleClose()

	case "room_invite":
		r := getRoom(num(ev["room_id"]))
		if r == nil {
			return
		}
		r.mu.Lock()
		if r.peers[c.uid] == nil {
			r.mu.Unlock()
			return
		}
		added := r.inviteLocked(c.uid, idList(ev["users"]))
		st := r.stateLocked()
		r.broadcastLocked()
		r.mu.Unlock()
		r.ring(c.uid, added, st)

	case "room_join":
		r := getRoom(num(ev["room_id"]))
		if r == nil {
			c.reply(map[string]any{"type": "room_closed", "room_id": num(ev["room_id"])})
			return
		}
		if err := r.join(c); err != nil {
			c.reply(map[string]any{"type": "room_error", "room_id": r.ID, "reason": err.Error()})
		}

	case "room_leave":
		if r := getRoom(num(ev["room_id"])); r != nil {
			r.leave(c.uid, c)
		}

	case "room_decline":
		if r := getRoom(num(ev["room_id"])); r != nil {
			r.mu.Lock()
			if r.invited[c.uid] && r.peers[c.uid] == nil {
				r.declined[c.uid] = true
				r.broadcastLocked()
			}
			r.mu.Unlock()
		}

	case "room_media":
		if r := getRoom(num(ev["room_id"])); r != nil {
			r.mu.Lock()
			if p := r.peers[c.uid]; p != nil && p.c == c {
				p.mic, _ = ev["mic"].(bool)
				p.cam, _ = ev["cam"].(bool)
				r.broadcastLocked()
			}
			r.mu.Unlock()
		}

	case "room_signal":
		r := getRoom(num(ev["room_id"]))
		if r == nil {
			return
		}
		r.mu.Lock()
		p := r.peers[c.uid]
		r.mu.Unlock()
		if p == nil || p.c != c {
			return
		}
		d, _ := ev["data"].(map[string]any)
		switch str(d["kind"]) {
		case "answer":
			if err := p.pc.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeAnswer, SDP: str(d["sdp"])}); err != nil {
				log.Printf("room %d: answer from %d: %v", r.ID, c.uid, err)
			}
			p.mu.Lock()
			p.negotiating = false
			again := p.again
			p.again = false
			p.mu.Unlock()
			if again {
				r.negotiate(p)
			}
		case "ice":
			cand := str(d["candidate"])
			if cand == "" {
				return
			}
			mid := str(d["mid"])
			idx := uint16(num(d["index"]))
			_ = p.pc.AddICECandidate(webrtc.ICECandidateInit{Candidate: cand, SDPMid: &mid, SDPMLineIndex: &idx})
		}
	}
}

func idList(v any) []int64 {
	arr, _ := v.([]any)
	out := []int64{}
	for _, x := range arr {
		if id := num(x); id > 0 {
			out = append(out, id)
		}
	}
	return out
}

// inviteLocked adds the inviter's friends to the room (not strangers, not blocked) and returns who is new.
func (r *room) inviteLocked(by int64, users []int64) []int64 {
	added := []int64{}
	limit := getCfg().maxRoomSize() * 3 // people can be asked who won't come; keep it sane
	for _, id := range users {
		if len(r.invited) >= limit {
			break
		}
		if id == by || !canTalk(by, id) {
			continue
		}
		if !r.invited[id] || r.declined[id] {
			r.invited[id] = true
			delete(r.declined, id)
			added = append(added, id)
		}
	}
	return added
}

func (r *room) ring(by int64, users []int64, st map[string]any) {
	if len(users) == 0 {
		return
	}
	from, _ := loadUser(by)
	for _, id := range users {
		hub.send(id, map[string]any{"type": "room_invite", "room": st, "from": from})
	}
}

func (r *room) scheduleClose() {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.closeAt != nil {
		r.closeAt.Stop()
	}
	r.closeAt = time.AfterFunc(roomEmptyGrace, func() {
		r.mu.Lock()
		empty := len(r.peers) == 0
		r.mu.Unlock()
		if empty {
			r.close()
		}
	})
}

func (r *room) close() {
	r.mu.Lock()
	if r.closed {
		r.mu.Unlock()
		return
	}
	r.closed = true
	peers := r.peers
	r.peers = map[int64]*roomPeer{}
	inv := r.invited
	r.mu.Unlock()
	for _, p := range peers {
		_ = p.pc.Close()
	}
	roomsMu.Lock()
	delete(rooms, r.ID)
	roomsMu.Unlock()
	for id := range inv {
		hub.send(id, map[string]any{"type": "room_closed", "room_id": r.ID})
	}
}

func (r *room) join(c *client) error {
	api, err := sfu()
	if err != nil {
		return errors.New("unavailable")
	}
	r.mu.Lock()
	if r.closed {
		r.mu.Unlock()
		return errors.New("closed")
	}
	if !r.invited[c.uid] {
		r.mu.Unlock()
		return errors.New("not_invited")
	}
	old := r.peers[c.uid]
	if old == nil && len(r.peers) >= getCfg().maxRoomSize() {
		r.mu.Unlock()
		return errors.New("full")
	}
	r.mu.Unlock()
	if old != nil { // joining again (another phone, or after a dropped connection)
		r.removePeer(c.uid, nil, false)
	}

	pc, err := api.NewPeerConnection(pcConfig(c.relay))
	if err != nil {
		return errors.New("unavailable")
	}
	for _, k := range []webrtc.RTPCodecType{webrtc.RTPCodecTypeAudio, webrtc.RTPCodecTypeVideo} {
		if _, err := pc.AddTransceiverFromKind(k, webrtc.RTPTransceiverInit{Direction: webrtc.RTPTransceiverDirectionRecvonly}); err != nil {
			_ = pc.Close()
			return errors.New("unavailable")
		}
	}
	p := &roomPeer{uid: c.uid, c: c, pc: pc, mic: true, cam: r.Video, joined: now(), senders: map[string]*webrtc.RTPSender{}}

	pc.OnICECandidate(func(ic *webrtc.ICECandidate) {
		if ic == nil {
			return
		}
		j := ic.ToJSON()
		mid, idx := "", 0
		if j.SDPMid != nil {
			mid = *j.SDPMid
		}
		if j.SDPMLineIndex != nil {
			idx = int(*j.SDPMLineIndex)
		}
		hub.sendClient(c, map[string]any{"type": "room_signal", "room_id": r.ID, "data": map[string]any{"kind": "ice", "candidate": j.Candidate, "mid": mid, "index": idx}})
	})
	pc.OnConnectionStateChange(func(s webrtc.PeerConnectionState) {
		if s == webrtc.PeerConnectionStateFailed {
			go r.removePeer(c.uid, pc, true) // not inside pion's own callback
		}
	})
	pc.OnTrack(func(remote *webrtc.TrackRemote, _ *webrtc.RTPReceiver) {
		r.addTrack(p, remote)
	})

	r.mu.Lock()
	if r.closeAt != nil {
		r.closeAt.Stop()
		r.closeAt = nil
	}
	r.peers[c.uid] = p
	delete(r.declined, c.uid)
	r.broadcastLocked()
	r.mu.Unlock()
	r.negotiate(p)
	return nil
}

// leave: the person hung up (c is the phone, nil = any).
func (r *room) leave(uid int64, c *client) {
	r.mu.Lock()
	p := r.peers[uid]
	r.mu.Unlock()
	if p == nil || (c != nil && p.c != c) {
		return
	}
	r.removePeer(uid, p.pc, true)
}

// removePeer drops uid's connection (only if it still is pc, when pc is given) and their tracks.
func (r *room) removePeer(uid int64, pc *webrtc.PeerConnection, tell bool) {
	r.mu.Lock()
	p := r.peers[uid]
	if p == nil || (pc != nil && p.pc != pc) {
		r.mu.Unlock()
		return
	}
	delete(r.peers, uid)
	for id, t := range r.tracks {
		if t.owner == uid {
			delete(r.tracks, id)
		}
	}
	others := make([]*roomPeer, 0, len(r.peers))
	for _, o := range r.peers {
		others = append(others, o)
	}
	empty := len(r.peers) == 0
	if tell {
		r.broadcastLocked()
	}
	r.mu.Unlock()
	_ = p.pc.Close()
	for _, o := range others {
		r.negotiate(o)
	}
	if empty {
		r.scheduleClose()
	}
}

// leaveAll runs when a phone's socket closes: it drops out of any room it was in.
func roomsClientGone(c *client) {
	roomsMu.Lock()
	list := make([]*room, 0, len(rooms))
	for _, r := range rooms {
		list = append(list, r)
	}
	roomsMu.Unlock()
	for _, r := range list {
		r.leave(c.uid, c)
	}
}

func (r *room) addTrack(owner *roomPeer, remote *webrtc.TrackRemote) {
	kind := remote.Kind().String()
	id := fmt.Sprintf("u%d-%s", owner.uid, kind)
	local, err := webrtc.NewTrackLocalStaticRTP(remote.Codec().RTPCodecCapability, id, fmt.Sprintf("u%d", owner.uid))
	if err != nil {
		return
	}
	r.mu.Lock()
	if r.peers[owner.uid] != owner {
		r.mu.Unlock()
		return
	}
	r.tracks[id] = &roomTrack{owner: owner.uid, local: local, remote: remote, pc: owner.pc}
	others := []*roomPeer{}
	for _, o := range r.peers {
		if o != owner {
			others = append(others, o)
		}
	}
	r.mu.Unlock()
	for _, o := range others {
		r.negotiate(o)
	}
	// forward packets until the owner's track ends
	go func() {
		buf := make([]byte, 1500)
		for {
			n, _, err := remote.Read(buf)
			if err != nil {
				return
			}
			if _, err := local.Write(buf[:n]); err != nil && !errors.Is(err, io.ErrClosedPipe) {
				return
			}
		}
	}()
}

// negotiate brings p's outgoing tracks in line with the room and sends a fresh offer.
func (r *room) negotiate(p *roomPeer) {
	p.mu.Lock()
	if p.negotiating {
		p.again = true
		p.mu.Unlock()
		return
	}
	p.negotiating = true
	p.mu.Unlock()

	r.mu.Lock()
	want := map[string]*roomTrack{}
	for id, t := range r.tracks {
		if t.owner != p.uid {
			want[id] = t
		}
	}
	r.mu.Unlock()

	p.mu.Lock()
	for id, s := range p.senders {
		if want[id] == nil {
			_ = p.pc.RemoveTrack(s)
			delete(p.senders, id)
		}
	}
	for id, t := range want {
		if p.senders[id] != nil {
			continue
		}
		s, err := p.pc.AddTrack(t.local)
		if err != nil {
			continue
		}
		p.senders[id] = s
		go relayRTCP(s, t)
		if t.remote.Kind() == webrtc.RTPCodecTypeVideo {
			askKeyframe(t)
		}
	}
	p.mu.Unlock()

	offer, err := p.pc.CreateOffer(nil)
	if err == nil {
		err = p.pc.SetLocalDescription(offer)
	}
	if err != nil {
		p.mu.Lock()
		p.negotiating = false
		p.mu.Unlock()
		if p.pc.ConnectionState() != webrtc.PeerConnectionStateClosed {
			log.Printf("room %d: offer to %d: %v", r.ID, p.uid, err)
		}
		return
	}
	hub.sendClient(p.c, map[string]any{"type": "room_signal", "room_id": r.ID, "data": map[string]any{"kind": "offer", "sdp": offer.SDP}})
	// a lost answer must not freeze the room for this phone
	time.AfterFunc(15*time.Second, func() {
		p.mu.Lock()
		stuck := p.negotiating && p.pc.SignalingState() == webrtc.SignalingStateHaveLocalOffer
		if stuck {
			p.negotiating = false
		}
		p.mu.Unlock()
		if stuck && p.pc.ConnectionState() != webrtc.PeerConnectionStateClosed {
			r.negotiate(p)
		}
	})
}

// relayRTCP passes a viewer's keyframe requests on to whoever sends that video.
func relayRTCP(s *webrtc.RTPSender, t *roomTrack) {
	buf := make([]byte, 1500)
	for {
		n, _, err := s.Read(buf)
		if err != nil {
			return
		}
		pkts, err := rtcp.Unmarshal(buf[:n])
		if err != nil {
			continue
		}
		for _, pk := range pkts {
			switch pk.(type) {
			case *rtcp.PictureLossIndication, *rtcp.FullIntraRequest:
				askKeyframe(t)
			}
		}
	}
}

var lastPLI sync.Map // track id -> unix ms

func askKeyframe(t *roomTrack) {
	key := t.local.ID()
	if v, ok := lastPLI.Load(key); ok && now()-v.(int64) < 500 {
		return
	}
	lastPLI.Store(key, now())
	_ = t.pc.WriteRTCP([]rtcp.Packet{&rtcp.PictureLossIndication{MediaSSRC: uint32(t.remote.SSRC())}})
}

// GET /api/rooms: open group calls I was invited to.
func handleRooms(w http.ResponseWriter, r *http.Request, u *ctxUser) {
	writeJSON(w, 200, roomsFor(u.ID))
}

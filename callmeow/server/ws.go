package main

import (
	"encoding/json"
	"log"
	"net/http"
	"regexp"
	"strings"
	"sync"
	"time"

	"github.com/gorilla/websocket"
)

// ---- hub: who is connected ----

type client struct {
	uid   int64
	conn  *websocket.Conn
	out   chan []byte
	relay string // id of the relay this connection came through, "" when direct (0.6.0)
	token string // the sign-in this connection uses: one per device (0.9.0)
}

type Hub struct {
	mu      sync.RWMutex
	clients map[int64]map[*client]bool
	calls   map[int64]*activeCall // by call id
}

type activeCall struct {
	ID       int64
	Caller   int64
	Callee   int64
	Video    bool
	timer    *time.Timer
	answered bool
	pingAt   map[int64]time.Time // last call_ping per side (0.2.5+ apps ping every 10 s)
	// 0.9.0, several devices per person: the device (sign-in) each side is on. A call rings on
	// all of the callee's devices; once one answers, signaling goes only to that one.
	callerTok string
	calleeTok string
}

// A call is dropped when a side that has been pinging goes quiet, or when a side
// stays offline, so a lost "call_end" can never leave someone stuck as busy.
const (
	callPingTimeout   = 35 * time.Second
	callOfflineGrace  = 30 * time.Second
	callJanitorPeriod = 10 * time.Second
)

func init() { go hub.janitor() }

func (h *Hub) janitor() {
	for range time.Tick(callJanitorPeriod) {
		var stale []int64
		h.mu.RLock()
		for id, ac := range h.calls {
			if !ac.answered {
				continue // ringing calls have their own 45 s timeout
			}
			for _, uid := range []int64{ac.Caller, ac.Callee} {
				if t, ok := ac.pingAt[uid]; ok && time.Since(t) > callPingTimeout {
					stale = append(stale, id)
					break
				}
			}
		}
		h.mu.RUnlock()
		for _, id := range stale {
			h.endCall(id, "ended", 0)
		}
	}
}

// endCallsOf ends calls for a user who has been offline for the whole grace period.
func (h *Hub) scheduleOfflineCheck(uid int64) {
	time.AfterFunc(callOfflineGrace, func() {
		if h.isOnline(uid) {
			return
		}
		var ids []int64
		h.mu.RLock()
		for id, ac := range h.calls {
			if ac.answered && (ac.Caller == uid || ac.Callee == uid) {
				ids = append(ids, id)
			}
		}
		h.mu.RUnlock()
		for _, id := range ids {
			h.endCall(id, "ended", uid)
		}
	})
}

var hub = &Hub{clients: map[int64]map[*client]bool{}, calls: map[int64]*activeCall{}}

func (h *Hub) add(c *client) {
	h.mu.Lock()
	if h.clients[c.uid] == nil {
		h.clients[c.uid] = map[*client]bool{}
	}
	first := len(h.clients[c.uid]) == 0
	h.clients[c.uid][c] = true
	h.mu.Unlock()
	if first {
		h.broadcastPresence(c.uid, true)
	}
}

func (h *Hub) remove(c *client) {
	h.mu.Lock()
	delete(h.clients[c.uid], c)
	last := len(h.clients[c.uid]) == 0
	if last {
		delete(h.clients, c.uid)
	}
	h.mu.Unlock()
	if last {
		_, _ = db.Exec(`UPDATE users SET last_seen=? WHERE id=?`, now(), c.uid)
		h.broadcastPresence(c.uid, false)
		h.scheduleOfflineCheck(c.uid)
	}
}

func (h *Hub) isOnline(uid int64) bool {
	h.mu.RLock()
	defer h.mu.RUnlock()
	return len(h.clients[uid]) > 0
}

func (h *Hub) onlineCount() int {
	h.mu.RLock()
	defer h.mu.RUnlock()
	return len(h.clients)
}

func (h *Hub) activeCalls() int {
	h.mu.RLock()
	defer h.mu.RUnlock()
	return len(h.calls)
}

func (h *Hub) send(uid int64, v any) bool {
	b, _ := json.Marshal(v)
	h.mu.RLock()
	defer h.mu.RUnlock()
	sent := false
	for c := range h.clients[uid] {
		select {
		case c.out <- b:
			sent = true
		default:
		}
	}
	return sent
}

// sendSignal passes a call signal on; a connection behind a relay gets it without any
// address that isn't on its relay (0.6.0). With tok set, only that device gets it (0.9.0).
func (h *Hub) sendSignal(uid int64, tok string, callID int64, data any) {
	h.mu.RLock()
	defer h.mu.RUnlock()
	for c := range h.clients[uid] {
		if tok != "" && c.token != tok {
			continue
		}
		d := data
		if c.relay != "" {
			rl := relayByID(c.relay)
			if rl == nil {
				continue
			}
			if d = sanitizeSignal(data, rl.IP); d == nil {
				continue
			}
		}
		b, _ := json.Marshal(map[string]any{"type": "call_signal", "call_id": callID, "data": d})
		select {
		case c.out <- b:
		default:
		}
	}
}

// sendClient sends to one phone, if its socket is still open (safe from any goroutine).
func (h *Hub) sendClient(c *client, v any) {
	b, _ := json.Marshal(v)
	h.mu.RLock()
	defer h.mu.RUnlock()
	if !h.clients[c.uid][c] {
		return
	}
	select {
	case c.out <- b:
	default:
	}
}

// relayOf is the relay a user is connected through right now ("" when direct or offline).
func (h *Hub) relayOf(uid int64) string {
	h.mu.RLock()
	defer h.mu.RUnlock()
	for c := range h.clients[uid] {
		if c.relay != "" {
			return c.relay
		}
	}
	return ""
}

// sendOthers sends to all of uid's connections except one (that device's other tabs included).
func (h *Hub) sendOthers(uid int64, except *client, v any) {
	b, _ := json.Marshal(v)
	h.mu.RLock()
	defer h.mu.RUnlock()
	for c := range h.clients[uid] {
		if c == except {
			continue
		}
		select {
		case c.out <- b:
		default:
		}
	}
}

// onlineTokens is the set of uid's sign-ins with an open connection right now.
func (h *Hub) onlineTokens(uid int64) map[string]bool {
	h.mu.RLock()
	defer h.mu.RUnlock()
	out := map[string]bool{}
	for c := range h.clients[uid] {
		out[c.token] = true
	}
	return out
}

// kickToken closes the connections of one signed-out device.
func (h *Hub) kickToken(uid int64, tok string) {
	h.mu.RLock()
	defer h.mu.RUnlock()
	for c := range h.clients[uid] {
		if c.token == tok {
			_ = c.conn.Close()
		}
	}
}

func (h *Hub) kick(uid int64) {
	h.mu.RLock()
	defer h.mu.RUnlock()
	for c := range h.clients[uid] {
		_ = c.conn.Close()
	}
}

func (h *Hub) broadcastPresence(uid int64, online bool) {
	rows, err := db.Query(`SELECT CASE WHEN a=? THEN b ELSE a END FROM friends WHERE a=? OR b=?`, uid, uid, uid)
	if err != nil {
		return
	}
	var ids []int64
	for rows.Next() {
		var id int64
		_ = rows.Scan(&id)
		ids = append(ids, id)
	}
	rows.Close()
	ev := map[string]any{"type": "presence", "user_id": uid, "online": online, "last_seen": now()}
	if isInvisible(uid) {
		ev["online"], ev["last_seen"] = false, 0
	}
	for _, id := range ids {
		if !isInvisible(id) { // invisible users don't get to see others either
			h.send(id, ev)
		}
	}
}

// ---- connection ----

var upgrader = websocket.Upgrader{
	ReadBufferSize:  4096,
	WriteBufferSize: 4096,
	CheckOrigin:     func(r *http.Request) bool { return true }, // app clients, token-authenticated
}

const (
	pongWait   = 70 * time.Second
	pingPeriod = 25 * time.Second
)

func handleWS(w http.ResponseWriter, r *http.Request) {
	tok := bearer(r)
	u, err := userFromToken(tok)
	if err != nil {
		http.Error(w, "unauthorized", 401)
		return
	}
	conn, err := upgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	c := &client{uid: u.ID, conn: conn, out: make(chan []byte, 256), token: tok}
	if rl := relayFor(r); rl != nil {
		c.relay = rl.ID
	}
	hub.add(c)
	go c.writer()
	c.reader()
}

func (c *client) writer() {
	t := time.NewTicker(pingPeriod)
	defer func() { t.Stop(); _ = c.conn.Close() }()
	for {
		select {
		case b, ok := <-c.out:
			_ = c.conn.SetWriteDeadline(time.Now().Add(10 * time.Second))
			if !ok {
				return
			}
			if c.conn.WriteMessage(websocket.TextMessage, b) != nil {
				return
			}
		case <-t.C:
			_ = c.conn.SetWriteDeadline(time.Now().Add(10 * time.Second))
			if c.conn.WriteMessage(websocket.PingMessage, nil) != nil {
				return
			}
		}
	}
}

func (c *client) reader() {
	defer func() { hub.remove(c); roomsClientGone(c); close(c.out) }()
	c.conn.SetReadLimit(256 << 10)
	_ = c.conn.SetReadDeadline(time.Now().Add(pongWait))
	c.conn.SetPongHandler(func(string) error { return c.conn.SetReadDeadline(time.Now().Add(pongWait)) })
	// deliver anything that arrived while offline
	go deliverPending(c.uid)
	for {
		_, data, err := c.conn.ReadMessage()
		if err != nil {
			return
		}
		_ = c.conn.SetReadDeadline(time.Now().Add(pongWait))
		var ev map[string]any
		if json.Unmarshal(data, &ev) != nil {
			continue
		}
		c.handle(ev)
	}
}

func (c *client) reply(v any) {
	b, _ := json.Marshal(v)
	select {
	case c.out <- b:
	default:
	}
}

func num(v any) int64 {
	f, _ := v.(float64)
	return int64(f)
}

func str(v any) string {
	s, _ := v.(string)
	return s
}

func canTalk(a, b int64) bool { return areFriends(a, b) && !eitherBlocked(a, b) }

// canMessage: friends, or my own Saved Messages (0.8.0: a chat with myself).
func canMessage(a, b int64) bool { return a == b || canTalk(a, b) }

func (c *client) handle(ev map[string]any) {
	typ := str(ev["type"])
	switch typ {
	case "ping":
		c.reply(map[string]any{"type": "pong", "t": now()})

	case "room_create", "room_invite", "room_join", "room_leave", "room_decline", "room_media", "room_signal":
		c.handleRoom(typ, ev)

	case "msg_send":
		to := num(ev["to"])
		body := strings.TrimSpace(str(ev["body"]))
		kind := str(ev["kind"])
		if kind == "" {
			kind = "text"
		}
		if (kind != "text" && !(kind == "sticker" && stickerID.MatchString(body))) ||
			body == "" || len(body) > 8000 || !canMessage(c.uid, to) {
			c.reply(map[string]any{"type": "error", "ref": ev["ref"], "error": "not_allowed"})
			return
		}
		res, err := db.Exec(`INSERT INTO messages(from_id,to_id,body,reply_to,created_at,kind) VALUES(?,?,?,?,?,?)`,
			c.uid, to, body, num(ev["reply_to"]), now(), kind)
		if err != nil {
			return
		}
		id, _ := res.LastInsertId()
		if to == c.uid { // Saved Messages: already "read", one copy to each of my devices
			_, _ = db.Exec(`UPDATE messages SET delivered=1, read=1 WHERE id=?`, id)
			hub.send(c.uid, map[string]any{"type": "msg_new", "ref": ev["ref"], "message": mustMsg(id)})
			return
		}
		if hub.send(to, map[string]any{"type": "msg_new", "message": mustMsg(id)}) {
			_, _ = db.Exec(`UPDATE messages SET delivered=1 WHERE id=?`, id)
		}
		// echo to all of the sender's devices, with the client's ref so it can swap the pending bubble
		hub.send(c.uid, map[string]any{"type": "msg_new", "ref": ev["ref"], "message": mustMsg(id)})

	case "msg_edit":
		id := num(ev["id"])
		body := strings.TrimSpace(str(ev["body"]))
		m, err := getMessage(id)
		if err != nil || m.From != c.uid || m.Deleted || m.Kind != "text" || body == "" || len(body) > 8000 {
			return
		}
		_, _ = db.Exec(`UPDATE messages SET body=?, edited_at=? WHERE id=?`, body, now(), id)
		out := map[string]any{"type": "msg_edited", "message": mustMsg(id)}
		if m.To != c.uid {
			hub.send(m.To, out)
		}
		hub.send(c.uid, out)

	case "msg_delete":
		deleteMessage(c.uid, num(ev["id"]))

	case "chat_clear":
		clearChat(c.uid, num(ev["with"]))

	case "msg_read":
		peer := num(ev["with"])
		upTo := num(ev["up_to"])
		_, _ = db.Exec(`UPDATE messages SET read=1, delivered=1 WHERE from_id=? AND to_id=? AND id<=?`, peer, c.uid, upTo)
		hub.send(peer, map[string]any{"type": "msg_read", "by": c.uid, "up_to": upTo})
		// 0.9.0: my other devices clear their unread count and notifications for this chat
		// (a new type: apps before 0.9.0 ignore it)
		hub.sendOthers(c.uid, c, map[string]any{"type": "read_sync", "with": peer, "up_to": upTo})

	case "typing":
		to := num(ev["to"])
		if canTalk(c.uid, to) && !isInvisible(c.uid) {
			hub.send(to, map[string]any{"type": "typing", "from": c.uid})
		}

	case "buzz": // the old Yahoo Messenger nudge: shakes the friend's chat
		to := num(ev["to"])
		fail := func(reason string) { c.reply(map[string]any{"type": "buzz_failed", "to": to, "reason": reason}) }
		switch {
		case !canTalk(c.uid, to):
			fail("not_allowed")
		case hasMuted(to, c.uid):
			fail("muted")
		case !buzzAllowed(c.uid, to):
			fail("too_soon")
		default:
			res, err := db.Exec(`INSERT INTO messages(from_id,to_id,body,reply_to,created_at,kind) VALUES(?,?,'BUZZ',0,?,'buzz')`, c.uid, to, now())
			if err != nil {
				return
			}
			id, _ := res.LastInsertId()
			if hub.send(to, map[string]any{"type": "msg_new", "message": mustMsg(id)}) {
				_, _ = db.Exec(`UPDATE messages SET delivered=1 WHERE id=?`, id)
			}
			hub.send(c.uid, map[string]any{"type": "msg_new", "message": mustMsg(id)})
		}

	// ---- call signaling ----
	case "call_invite":
		to := num(ev["to"])
		video, _ := ev["video"].(bool)
		if !canTalk(c.uid, to) {
			c.reply(map[string]any{"type": "call_failed", "ref": ev["ref"], "reason": "not_allowed"})
			return
		}
		// 0.9.0: a call going on on another of my devices (phone in a call, calling from the web)
		// is not a leftover: say so instead of cutting it
		if hub.inCallOnOtherDevice(c.uid, c.token) {
			c.reply(map[string]any{"type": "call_failed", "ref": ev["ref"], "reason": "in_call_elsewhere"})
			return
		}
		// the app allows one call at a time, so any call the server still has for the caller
		// (including an old one with this same person) is a leftover: close it
		hub.endUserCalls(c.uid)
		if hub.busy(to) {
			c.reply(map[string]any{"type": "call_failed", "ref": ev["ref"], "reason": "busy"})
			return
		}
		v := 0
		if video {
			v = 1
		}
		res, _ := db.Exec(`INSERT INTO calls(caller,callee,video,started_at) VALUES(?,?,?,?)`, c.uid, to, v, now())
		id, _ := res.LastInsertId()
		ac := &activeCall{ID: id, Caller: c.uid, Callee: to, Video: video, pingAt: map[int64]time.Time{}, callerTok: c.token}
		ac.timer = time.AfterFunc(45*time.Second, func() { hub.endCall(id, "missed", 0) })
		hub.mu.Lock()
		hub.calls[id] = ac
		hub.mu.Unlock()
		caller, _ := loadUser(c.uid)
		// rings on every device the callee is signed in on (phone, web, ...)
		hub.send(to, map[string]any{"type": "call_incoming", "call_id": id, "from": caller, "video": video})
		c.reply(map[string]any{"type": "call_ringing", "ref": ev["ref"], "call_id": id, "online": hub.isOnline(to)})

	case "call_accept":
		ac := hub.call(num(ev["call_id"]))
		if ac == nil || ac.Callee != c.uid {
			return
		}
		hub.mu.Lock()
		if ac.answered {
			// already answered on another of my devices, which has the call now. call_ended is
			// what every app version handles here (this device had already set up to answer).
			hub.mu.Unlock()
			c.reply(map[string]any{"type": "call_ended", "call_id": ac.ID, "status": "taken", "by": c.uid})
			return
		}
		ac.answered = true
		ac.calleeTok = c.token
		hub.mu.Unlock()
		ac.timer.Stop()
		_, _ = db.Exec(`UPDATE calls SET status='answered', answered_at=? WHERE id=?`, now(), ac.ID)
		hub.send(ac.Caller, map[string]any{"type": "call_accepted", "call_id": ac.ID})
		// tell the callee's other devices to stop ringing (call_taken: Android 0.2+ knows it)
		hub.sendOthers(c.uid, c, map[string]any{"type": "call_taken", "call_id": ac.ID})

	case "call_reject":
		ac := hub.call(num(ev["call_id"]))
		if ac != nil && ac.Callee == c.uid && !hub.isAnswered(ac) {
			// declined on one device: call_ended stops the ringing on all the others too
			hub.endCall(ac.ID, "rejected", c.uid)
		}

	case "call_end":
		ac := hub.call(num(ev["call_id"]))
		if ac != nil && !hub.onCallDevice(ac, c) {
			return // a device of mine that wasn't in this call (it was answered elsewhere)
		}
		if ac != nil && (ac.Caller == c.uid || ac.Callee == c.uid) {
			status := "ended"
			var answered int64
			_ = db.QueryRow(`SELECT answered_at FROM calls WHERE id=?`, ac.ID).Scan(&answered)
			if answered == 0 {
				status = "missed"
			}
			hub.endCall(ac.ID, status, c.uid)
		}

	case "call_ping":
		id := num(ev["call_id"])
		hub.mu.Lock()
		ac := hub.calls[id]
		if ac != nil && (ac.Caller == c.uid || ac.Callee == c.uid) {
			ac.pingAt[c.uid] = time.Now()
		}
		hub.mu.Unlock()
		if ac == nil {
			// the app thinks it's in a call the server already ended: tell it
			c.reply(map[string]any{"type": "call_ended", "call_id": id, "status": "ended", "by": 0})
		}

	case "call_signal": // sdp offer/answer, ice candidates, renegotiation, camera toggles
		ac := hub.call(num(ev["call_id"]))
		if ac == nil || (ac.Caller != c.uid && ac.Callee != c.uid) {
			return
		}
		if !hub.onCallDevice(ac, c) {
			return
		}
		peer, tok := ac.Caller, ac.callerTok
		if peer == c.uid {
			hub.mu.RLock()
			peer, tok = ac.Callee, ac.calleeTok
			hub.mu.RUnlock()
		}
		hub.sendSignal(peer, tok, ac.ID, ev["data"])
	}
}

// deleteMessage deletes for everyone, like Telegram: either side may delete any message in
// their chat. A photo or file goes from disk too, which frees the sender's quota.
func deleteMessage(uid, id int64) bool {
	m, err := getMessage(id)
	if err != nil || (m.From != uid && m.To != uid) {
		return false
	}
	_, _ = db.Exec(`UPDATE messages SET deleted=1, body='' WHERE id=?`, id)
	deleteFile(m.FileID)
	out := map[string]any{"type": "msg_deleted", "id": id, "peer_a": m.From, "peer_b": m.To}
	hub.send(m.From, out)
	if m.To != m.From {
		hub.send(m.To, out)
	}
	return true
}

func clearChat(uid, peer int64) {
	fids := collectIDs(`SELECT file_id FROM messages WHERE ((from_id=? AND to_id=?) OR (from_id=? AND to_id=?)) AND file_id>0`,
		uid, peer, peer, uid)
	_, _ = db.Exec(`UPDATE messages SET deleted=1, body='' WHERE (from_id=? AND to_id=?) OR (from_id=? AND to_id=?)`,
		uid, peer, peer, uid)
	for _, id := range fids {
		deleteFile(id)
	}
	out := map[string]any{"type": "chat_cleared", "peer_a": uid, "peer_b": peer}
	if peer != uid {
		hub.send(peer, out)
	}
	hub.send(uid, out)
}

var stickerID = regexp.MustCompile(`^[a-z0-9_]{1,32}$`)

const buzzEvery = 10 * time.Second

var (
	buzzMu   sync.Mutex
	lastBuzz = map[[2]int64]time.Time{}
)

// buzzAllowed lets one buzz per sender and friend every 10 seconds.
func buzzAllowed(from, to int64) bool {
	buzzMu.Lock()
	defer buzzMu.Unlock()
	k := [2]int64{from, to}
	if time.Since(lastBuzz[k]) < buzzEvery {
		return false
	}
	lastBuzz[k] = time.Now()
	if len(lastBuzz) > 10000 {
		lastBuzz = map[[2]int64]time.Time{}
	}
	return true
}

func mustMsg(id int64) *message {
	m, _ := getMessage(id)
	return m
}

func (h *Hub) call(id int64) *activeCall {
	h.mu.RLock()
	defer h.mu.RUnlock()
	return h.calls[id]
}

// inCallOnOtherDevice: uid is in an answered call on another device that is still connected.
func (h *Hub) inCallOnOtherDevice(uid int64, tok string) bool {
	h.mu.RLock()
	defer h.mu.RUnlock()
	for _, ac := range h.calls {
		if !ac.answered {
			continue
		}
		other := ""
		if ac.Caller == uid && ac.callerTok != tok {
			other = ac.callerTok
		} else if ac.Callee == uid && ac.calleeTok != tok {
			other = ac.calleeTok
		}
		if other == "" {
			continue
		}
		for cl := range h.clients[uid] {
			if cl.token == other {
				return true
			}
		}
	}
	return false
}

func (h *Hub) isAnswered(ac *activeCall) bool {
	h.mu.RLock()
	defer h.mu.RUnlock()
	return ac.answered
}

// onCallDevice: is c the device that placed or answered this call? Before the callee answers,
// any of the callee's devices counts. A sign-in shared by several tabs counts as one device.
func (h *Hub) onCallDevice(ac *activeCall, c *client) bool {
	h.mu.RLock()
	defer h.mu.RUnlock()
	switch c.uid {
	case ac.Caller:
		return ac.callerTok == "" || ac.callerTok == c.token
	case ac.Callee:
		return ac.calleeTok == "" || ac.calleeTok == c.token
	}
	return false
}

func (h *Hub) busy(uid int64) bool {
	h.mu.RLock()
	defer h.mu.RUnlock()
	for _, c := range h.calls {
		if c.Caller == uid || c.Callee == uid {
			return true
		}
	}
	return false
}

func (h *Hub) endUserCalls(uid int64) {
	var ids []int64
	h.mu.RLock()
	for id, ac := range h.calls {
		if ac.Caller == uid || ac.Callee == uid {
			ids = append(ids, id)
		}
	}
	h.mu.RUnlock()
	for _, id := range ids {
		h.endCall(id, "ended", uid)
	}
}

func (h *Hub) endCall(id int64, status string, by int64) {
	h.mu.Lock()
	ac := h.calls[id]
	delete(h.calls, id)
	h.mu.Unlock()
	if ac == nil {
		return
	}
	ac.timer.Stop()
	_, _ = db.Exec(`UPDATE calls SET status=?, ended_at=? WHERE id=?`, status, now(), id)
	ev := map[string]any{"type": "call_ended", "call_id": id, "status": status, "by": by}
	h.send(ac.Caller, ev)
	h.send(ac.Callee, ev)
}

func deliverPending(uid int64) {
	rows, err := db.Query(`SELECT id FROM messages WHERE to_id=? AND delivered=0 AND deleted=0`, uid)
	if err != nil {
		return
	}
	var ids []int64
	for rows.Next() {
		var id int64
		_ = rows.Scan(&id)
		ids = append(ids, id)
	}
	rows.Close()
	for _, id := range ids {
		m := mustMsg(id)
		if m == nil {
			continue
		}
		hub.send(uid, map[string]any{"type": "msg_new", "message": m})
		_, _ = db.Exec(`UPDATE messages SET delivered=1 WHERE id=?`, id)
		hub.send(m.From, map[string]any{"type": "msg_delivered", "id": id})
	}
	if len(ids) > 0 {
		log.Printf("delivered %d pending messages to %d", len(ids), uid)
	}
}

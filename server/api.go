package main

import (
	"crypto/hmac"
	"crypto/sha1"
	"database/sql"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"net/http"
	"regexp"
	"strconv"
	"strings"
	"time"

	"golang.org/x/crypto/bcrypt"
)

type ctxUser struct {
	ID    int64
	Phone string
}

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func fail(w http.ResponseWriter, code int, msg string) {
	writeJSON(w, code, map[string]string{"error": msg})
}

func readJSON(r *http.Request, v any) error {
	defer r.Body.Close()
	return json.NewDecoder(http.MaxBytesReader(nil, r.Body, 1<<20)).Decode(v)
}

var nonDigits = regexp.MustCompile(`[^0-9+]`)

// normalizePhone turns 0912..., 0098912..., 98912... and +98912... into one form: +98912...
func normalizePhone(p string) string {
	p = nonDigits.ReplaceAllString(strings.TrimSpace(p), "")
	if strings.HasPrefix(p, "00") {
		p = "+" + p[2:]
	} else if strings.HasPrefix(p, "0") {
		if cc := strings.TrimPrefix(getCfg().DefaultCC, "+"); cc != "" {
			p = "+" + cc + p[1:] // 0912... -> +98912...
		}
	} else if !strings.HasPrefix(p, "+") && len(p) > 10 {
		p = "+" + p // 98912... -> +98912...
	}
	return p
}

func validPhone(p string) bool {
	d := strings.TrimPrefix(p, "+")
	return len(d) >= 6 && len(d) <= 16 && !strings.Contains(d, "+")
}

func userFromToken(tok string) (*ctxUser, error) {
	u := &ctxUser{}
	var banned int
	err := db.QueryRow(`SELECT u.id, u.phone, u.banned FROM tokens t JOIN users u ON u.id=t.user_id WHERE t.token=?`, tok).
		Scan(&u.ID, &u.Phone, &banned)
	if err != nil {
		return nil, err
	}
	if banned == 1 {
		return nil, fmt.Errorf("banned")
	}
	return u, nil
}

func bearer(r *http.Request) string {
	h := r.Header.Get("Authorization")
	if strings.HasPrefix(h, "Bearer ") {
		return strings.TrimPrefix(h, "Bearer ")
	}
	return r.URL.Query().Get("token")
}

func auth(h func(http.ResponseWriter, *http.Request, *ctxUser)) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		u, err := userFromToken(bearer(r))
		if err != nil {
			fail(w, 401, "unauthorized")
			return
		}
		h(w, r, u)
	}
}

func newToken(uid int64, device string) string {
	t := randHex(32)
	_, _ = db.Exec(`INSERT INTO tokens(token,user_id,device,created_at) VALUES(?,?,?,?)`, t, uid, device, now())
	return t
}

type userView struct {
	ID       int64  `json:"id"`
	Phone    string `json:"phone"`
	Name     string `json:"name"`
	Avatar   string `json:"avatar"`
	Online   bool   `json:"online"`
	LastSeen int64  `json:"last_seen"`
}

func loadUser(id int64) (*userView, error) {
	v := &userView{}
	err := db.QueryRow(`SELECT id, phone, name, avatar, last_seen FROM users WHERE id=?`, id).
		Scan(&v.ID, &v.Phone, &v.Name, &v.Avatar, &v.LastSeen)
	if err != nil {
		return nil, err
	}
	v.Online = hub.isOnline(id)
	if isInvisible(id) {
		v.Online, v.LastSeen = false, 0
	}
	return v, nil
}

// viewUser is loadUser as seen by viewer: someone in invisible mode can't see anyone's presence either.
func viewUser(viewer, id int64) (*userView, error) {
	v, err := loadUser(id)
	if err == nil && isInvisible(viewer) {
		v.Online, v.LastSeen = false, 0
	}
	return v, err
}

// ---- auth ----

type credsReq struct {
	Phone    string `json:"phone"`
	Password string `json:"password"`
	Name     string `json:"name"`
	Device   string `json:"device"`
	Code     string `json:"code"` // SMS code, only when SMS verification is enabled
}

func handleRegister(w http.ResponseWriter, r *http.Request) {
	var req credsReq
	if err := readJSON(r, &req); err != nil {
		fail(w, 400, "bad request")
		return
	}
	c := getCfg()
	if !c.RegistrationOpen {
		fail(w, 403, "registration_closed")
		return
	}
	phone := normalizePhone(req.Phone)
	if !validPhone(phone) {
		fail(w, 400, "invalid_phone")
		return
	}
	if len(req.Password) < 6 {
		fail(w, 400, "weak_password")
		return
	}
	if c.SMSEnabled && !checkSMSCode(phone, req.Code) {
		fail(w, 403, "invalid_code")
		return
	}
	hash, _ := bcrypt.GenerateFromPassword([]byte(req.Password), bcrypt.DefaultCost)
	name := strings.TrimSpace(req.Name)
	if len([]rune(name)) > 40 {
		name = string([]rune(name)[:40])
	}
	res, err := db.Exec(`INSERT INTO users(phone,name,pass_hash,created_at) VALUES(?,?,?,?)`, phone, name, string(hash), now())
	if err != nil {
		fail(w, 409, "phone_taken")
		return
	}
	id, _ := res.LastInsertId()
	u, _ := loadUser(id)
	writeJSON(w, 200, map[string]any{"token": newToken(id, req.Device), "user": u})
}

func handleLogin(w http.ResponseWriter, r *http.Request) {
	var req credsReq
	if err := readJSON(r, &req); err != nil {
		fail(w, 400, "bad request")
		return
	}
	phone := normalizePhone(req.Phone)
	var id int64
	var hash string
	var banned int
	err := db.QueryRow(`SELECT id, pass_hash, banned FROM users WHERE phone=?`, phone).Scan(&id, &hash, &banned)
	if err != nil || bcrypt.CompareHashAndPassword([]byte(hash), []byte(req.Password)) != nil {
		time.Sleep(400 * time.Millisecond)
		fail(w, 401, "wrong_credentials")
		return
	}
	if banned == 1 {
		fail(w, 403, "banned")
		return
	}
	u, _ := loadUser(id)
	writeJSON(w, 200, map[string]any{"token": newToken(id, req.Device), "user": u})
}

// handleCheckPhone tells the app whether to show "sign in" or "create password".
func handleCheckPhone(w http.ResponseWriter, r *http.Request) {
	var req credsReq
	if err := readJSON(r, &req); err != nil {
		fail(w, 400, "bad request")
		return
	}
	phone := normalizePhone(req.Phone)
	var n int
	_ = db.QueryRow(`SELECT COUNT(*) FROM users WHERE phone=?`, phone).Scan(&n)
	c := getCfg()
	writeJSON(w, 200, map[string]any{"exists": n > 0, "sms_required": c.SMSEnabled, "registration_open": c.RegistrationOpen})
}

func handleSMSRequest(w http.ResponseWriter, r *http.Request) {
	var req credsReq
	if err := readJSON(r, &req); err != nil {
		fail(w, 400, "bad request")
		return
	}
	if !getCfg().SMSEnabled {
		fail(w, 400, "sms_disabled")
		return
	}
	if err := sendSMSCode(normalizePhone(req.Phone)); err != nil {
		fail(w, 502, "sms_failed")
		return
	}
	writeJSON(w, 200, map[string]bool{"ok": true})
}

func handleLogout(w http.ResponseWriter, r *http.Request, u *ctxUser) {
	_, _ = db.Exec(`DELETE FROM tokens WHERE token=?`, bearer(r))
	writeJSON(w, 200, map[string]bool{"ok": true})
}

func handleMe(w http.ResponseWriter, r *http.Request, u *ctxUser) {
	if r.Method == http.MethodPost {
		var req struct {
			Name        *string `json:"name"`
			Avatar      *string `json:"avatar"`
			OldPassword string  `json:"old_password"`
			NewPassword string  `json:"new_password"`
			Invisible   *bool   `json:"invisible"`
		}
		if err := readJSON(r, &req); err != nil {
			fail(w, 400, "bad request")
			return
		}
		if req.Name != nil {
			_, _ = db.Exec(`UPDATE users SET name=? WHERE id=?`, strings.TrimSpace(*req.Name), u.ID)
		}
		if req.Avatar != nil && len(*req.Avatar) < 200 {
			_, _ = db.Exec(`UPDATE users SET avatar=? WHERE id=?`, *req.Avatar, u.ID)
		}
		if req.Invisible != nil && *req.Invisible != isInvisible(u.ID) {
			v := 0
			if *req.Invisible {
				v = 1
			}
			_, _ = db.Exec(`UPDATE users SET invisible=? WHERE id=?`, v, u.ID)
			// friends see this user go offline (or come back), and this user's own view changes
			hub.broadcastPresence(u.ID, !*req.Invisible && hub.isOnline(u.ID))
			hub.send(u.ID, map[string]any{"type": "presence_refresh"})
		}
		if req.NewPassword != "" {
			var hash string
			_ = db.QueryRow(`SELECT pass_hash FROM users WHERE id=?`, u.ID).Scan(&hash)
			if bcrypt.CompareHashAndPassword([]byte(hash), []byte(req.OldPassword)) != nil {
				fail(w, 403, "wrong_password")
				return
			}
			if len(req.NewPassword) < 6 {
				fail(w, 400, "weak_password")
				return
			}
			nh, _ := bcrypt.GenerateFromPassword([]byte(req.NewPassword), bcrypt.DefaultCost)
			_, _ = db.Exec(`UPDATE users SET pass_hash=? WHERE id=?`, string(nh), u.ID)
		}
	}
	me, _ := loadUser(u.ID)
	writeJSON(w, 200, map[string]any{
		"id": me.ID, "phone": me.Phone, "name": me.Name, "avatar": me.Avatar,
		"online": hub.isOnline(u.ID), "last_seen": me.LastSeen,
		"invisible": isInvisible(u.ID), "mute_all_until": mutedUntil(u.ID, 0),
		"files": fileLimits(u.ID),
	})
}

// POST /api/mute {"user_id": 0 for everything, "until": unix ms, -1 = until turned back on, 0 = unmute}
func handleMute(w http.ResponseWriter, r *http.Request, u *ctxUser) {
	var req struct {
		UserID int64 `json:"user_id"`
		Until  int64 `json:"until"`
	}
	if err := readJSON(r, &req); err != nil {
		fail(w, 400, "bad request")
		return
	}
	if req.Until < 0 {
		req.Until = muteForever
	}
	if req.Until == 0 || req.Until <= now() {
		_, _ = db.Exec(`DELETE FROM mutes WHERE user_id=? AND peer_id=?`, u.ID, req.UserID)
	} else {
		_, _ = db.Exec(`INSERT INTO mutes(user_id,peer_id,until) VALUES(?,?,?)
			ON CONFLICT(user_id,peer_id) DO UPDATE SET until=excluded.until`, u.ID, req.UserID, req.Until)
	}
	out := map[string]any{"type": "mute_changed", "user_id": req.UserID, "until": mutedUntil(u.ID, req.UserID)}
	hub.send(u.ID, out) // the user's other phones follow along
	writeJSON(w, 200, out)
}

// ---- friends ----

func handleFriends(w http.ResponseWriter, r *http.Request, u *ctxUser) {
	rows, err := db.Query(`SELECT CASE WHEN a=? THEN b ELSE a END FROM friends WHERE a=? OR b=?`, u.ID, u.ID, u.ID)
	if err != nil {
		fail(w, 500, "db")
		return
	}
	var ids []int64
	for rows.Next() {
		var id int64
		_ = rows.Scan(&id)
		ids = append(ids, id)
	}
	rows.Close()
	type friend struct {
		*userView
		Blocked     bool   `json:"blocked"`
		Unread      int    `json:"unread"`
		LastMessage string `json:"last_message"`
		LastKind    string `json:"last_kind"`
		LastAt      int64  `json:"last_at"`
		MutedUntil  int64  `json:"muted_until"`
	}
	out := []friend{}
	for _, id := range ids {
		v, err := viewUser(u.ID, id)
		if err != nil {
			continue
		}
		f := friend{userView: v, Blocked: isBlocked(u.ID, id), MutedUntil: mutedUntil(u.ID, id)}
		_ = db.QueryRow(`SELECT COUNT(*) FROM messages WHERE from_id=? AND to_id=? AND read=0 AND deleted=0`, id, u.ID).Scan(&f.Unread)
		_ = db.QueryRow(`SELECT body, kind, created_at FROM messages WHERE ((from_id=? AND to_id=?) OR (from_id=? AND to_id=?)) AND deleted=0 ORDER BY id DESC LIMIT 1`,
			u.ID, id, id, u.ID).Scan(&f.LastMessage, &f.LastKind, &f.LastAt)
		out = append(out, f)
	}
	writeJSON(w, 200, out)
}

func handleFriendRequest(w http.ResponseWriter, r *http.Request, u *ctxUser) {
	var req struct {
		Phone string `json:"phone"`
	}
	if err := readJSON(r, &req); err != nil {
		fail(w, 400, "bad request")
		return
	}
	phone := normalizePhone(req.Phone)
	var to int64
	if err := db.QueryRow(`SELECT id FROM users WHERE phone=? AND banned=0`, phone).Scan(&to); err != nil {
		fail(w, 404, "not_found")
		return
	}
	if to == u.ID {
		fail(w, 400, "self")
		return
	}
	if areFriends(u.ID, to) {
		fail(w, 409, "already_friends")
		return
	}
	// Blocked users get the same answer as a successful request, so they can't probe.
	if isBlocked(to, u.ID) {
		writeJSON(w, 200, map[string]bool{"ok": true})
		return
	}
	var pending int
	_ = db.QueryRow(`SELECT COUNT(*) FROM friend_requests WHERE from_id=? AND to_id=? AND status='pending'`, u.ID, to).Scan(&pending)
	if pending > 0 {
		writeJSON(w, 200, map[string]bool{"ok": true})
		return
	}
	// If they already asked me, accept straight away.
	var theirs int64
	if db.QueryRow(`SELECT id FROM friend_requests WHERE from_id=? AND to_id=? AND status='pending'`, to, u.ID).Scan(&theirs) == nil {
		acceptRequest(theirs, to, u.ID)
		writeJSON(w, 200, map[string]any{"ok": true, "friends": true})
		return
	}
	res, _ := db.Exec(`INSERT INTO friend_requests(from_id,to_id,created_at) VALUES(?,?,?)`, u.ID, to, now())
	rid, _ := res.LastInsertId()
	from, _ := loadUser(u.ID)
	hub.send(to, map[string]any{"type": "friend_request", "id": rid, "from": from})
	writeJSON(w, 200, map[string]bool{"ok": true})
}

func handleFriendRequests(w http.ResponseWriter, r *http.Request, u *ctxUser) {
	rows, err := db.Query(`SELECT id, from_id, created_at FROM friend_requests WHERE to_id=? AND status='pending' ORDER BY id DESC`, u.ID)
	if err != nil {
		fail(w, 500, "db")
		return
	}
	type item struct {
		ID        int64     `json:"id"`
		From      *userView `json:"from"`
		CreatedAt int64     `json:"created_at"`
		fromID    int64
	}
	out := []item{}
	for rows.Next() {
		var it item
		_ = rows.Scan(&it.ID, &it.fromID, &it.CreatedAt)
		out = append(out, it)
	}
	rows.Close() // release the connection before loading users (single-connection pool)
	for i := range out {
		out[i].From, _ = loadUser(out[i].fromID)
	}
	writeJSON(w, 200, out)
}

func acceptRequest(rid, from, to int64) {
	_, _ = db.Exec(`UPDATE friend_requests SET status='accepted' WHERE id=?`, rid)
	a, b := pair(from, to)
	_, _ = db.Exec(`INSERT OR IGNORE INTO friends(a,b,created_at) VALUES(?,?,?)`, a, b, now())
	fu, _ := loadUser(to)
	tu, _ := loadUser(from)
	hub.send(from, map[string]any{"type": "friend_added", "user": fu})
	hub.send(to, map[string]any{"type": "friend_added", "user": tu})
}

func handleFriendRespond(w http.ResponseWriter, r *http.Request, u *ctxUser) {
	var req struct {
		ID     int64 `json:"id"`
		Accept bool  `json:"accept"`
		Block  bool  `json:"block"`
	}
	if err := readJSON(r, &req); err != nil {
		fail(w, 400, "bad request")
		return
	}
	var from int64
	if err := db.QueryRow(`SELECT from_id FROM friend_requests WHERE id=? AND to_id=? AND status='pending'`, req.ID, u.ID).Scan(&from); err != nil {
		fail(w, 404, "not_found")
		return
	}
	if req.Accept {
		acceptRequest(req.ID, from, u.ID)
		writeJSON(w, 200, map[string]bool{"ok": true})
		return
	}
	_, _ = db.Exec(`UPDATE friend_requests SET status='rejected' WHERE id=?`, req.ID)
	if req.Block {
		_, _ = db.Exec(`INSERT OR IGNORE INTO blocks(blocker,blocked,created_at) VALUES(?,?,?)`, u.ID, from, now())
	} else if n := getCfg().AutoBlockRejects; n > 0 {
		var rejected int
		_ = db.QueryRow(`SELECT COUNT(*) FROM friend_requests WHERE from_id=? AND to_id=? AND status='rejected'`, from, u.ID).Scan(&rejected)
		if rejected >= n {
			_, _ = db.Exec(`INSERT OR IGNORE INTO blocks(blocker,blocked,auto,created_at) VALUES(?,?,1,?)`, u.ID, from, now())
		}
	}
	writeJSON(w, 200, map[string]bool{"ok": true})
}

func handleBlock(w http.ResponseWriter, r *http.Request, u *ctxUser) {
	var req struct {
		UserID int64 `json:"user_id"`
		Block  bool  `json:"block"`
	}
	if err := readJSON(r, &req); err != nil {
		fail(w, 400, "bad request")
		return
	}
	if req.Block {
		_, _ = db.Exec(`INSERT OR IGNORE INTO blocks(blocker,blocked,created_at) VALUES(?,?,?)`, u.ID, req.UserID, now())
	} else {
		_, _ = db.Exec(`DELETE FROM blocks WHERE blocker=? AND blocked=?`, u.ID, req.UserID)
	}
	writeJSON(w, 200, map[string]bool{"ok": true})
}

func handleUnfriend(w http.ResponseWriter, r *http.Request, u *ctxUser) {
	var req struct {
		UserID int64 `json:"user_id"`
	}
	if err := readJSON(r, &req); err != nil {
		fail(w, 400, "bad request")
		return
	}
	a, b := pair(u.ID, req.UserID)
	_, _ = db.Exec(`DELETE FROM friends WHERE a=? AND b=?`, a, b)
	hub.send(req.UserID, map[string]any{"type": "friend_removed", "user_id": u.ID})
	writeJSON(w, 200, map[string]bool{"ok": true})
}

// ---- messages ----

type message struct {
	ID        int64     `json:"id"`
	From      int64     `json:"from"`
	To        int64     `json:"to"`
	Body      string    `json:"body"`
	ReplyTo   int64     `json:"reply_to"`
	CreatedAt int64     `json:"created_at"`
	EditedAt  int64     `json:"edited_at"`
	Deleted   bool      `json:"deleted"`
	Delivered bool      `json:"delivered"`
	Read      bool      `json:"read"`
	Kind      string    `json:"kind"` // text | sticker | buzz | image | file | voice
	FileID    int64     `json:"-"`
	File      *fileView `json:"file,omitempty"` // image and file messages; body is the file name
}

func scanMessage(s interface{ Scan(...any) error }) (*message, error) {
	m := &message{}
	var del, dlv, rd int
	err := s.Scan(&m.ID, &m.From, &m.To, &m.Body, &m.ReplyTo, &m.CreatedAt, &m.EditedAt, &del, &dlv, &rd, &m.Kind, &m.FileID)
	m.Deleted, m.Delivered, m.Read = del == 1, dlv == 1, rd == 1
	if m.Deleted {
		m.Body = ""
	}
	return m, err
}

const msgCols = `id, from_id, to_id, body, reply_to, created_at, edited_at, deleted, delivered, read, kind, file_id`

func getMessage(id int64) (*message, error) {
	m, err := scanMessage(db.QueryRow(`SELECT `+msgCols+` FROM messages WHERE id=?`, id))
	if err == nil {
		attachFiles(m)
	}
	return m, err
}

// GET /api/messages?with=ID&before=MSGID&limit=50
func handleMessages(w http.ResponseWriter, r *http.Request, u *ctxUser) {
	with, _ := strconv.ParseInt(r.URL.Query().Get("with"), 10, 64)
	before, _ := strconv.ParseInt(r.URL.Query().Get("before"), 10, 64)
	limit, _ := strconv.Atoi(r.URL.Query().Get("limit"))
	if limit <= 0 || limit > 200 {
		limit = 50
	}
	if before <= 0 {
		before = 1 << 62
	}
	var rows *sql.Rows
	var err error
	rows, err = db.Query(`SELECT `+msgCols+` FROM messages
		WHERE ((from_id=? AND to_id=?) OR (from_id=? AND to_id=?)) AND id<? AND deleted=0
		ORDER BY id DESC LIMIT ?`, u.ID, with, with, u.ID, before, limit)
	if err != nil {
		fail(w, 500, "db")
		return
	}
	out := []*message{}
	for rows.Next() {
		if m, err := scanMessage(rows); err == nil {
			out = append(out, m)
		}
	}
	rows.Close() // single-connection pool: close before looking up files
	attachFiles(out...)
	writeJSON(w, 200, out)
}

// ---- calls ----

// handleICE returns ICE servers with short-lived coturn credentials (TURN REST API).
// GET /api/ice?peer=ID: when this user or the peer is behind a relay (0.6.0), both get that
// relay's TURN only, so the call meets on the relay and no other address is exchanged.
func handleICE(w http.ResponseWriter, r *http.Request, u *ctxUser) {
	c := getCfg()
	host := c.Domain
	if host == "" {
		host = c.PublicIP
	}
	turnPort, tlsPort := c.TurnPort, c.TurnTLSPort
	relayOnly := c.RelayOnly
	rl := relayFor(r)
	if rl == nil {
		if peer, _ := strconv.ParseInt(r.URL.Query().Get("peer"), 10, 64); peer > 0 && canTalk(u.ID, peer) {
			if prl := relayByID(hub.relayOf(peer)); prl != nil && prl.TurnPort > 0 {
				if tunnelReady(prl.ID) {
					// 0.7.1: I'm here, they're behind a relay. Phones here often can't reach the
					// relay, so TURN goes to this server's app port and through the relay's own
					// tunnel to its coturn; the call still meets on the relay.
					noteTurnRoute(ipOnly(r.RemoteAddr), prl.ID)
					user, pass := turnCreds(strconv.FormatInt(u.ID, 10))
					writeJSON(w, 200, map[string]any{
						"ice_servers":      []map[string]any{{"urls": []string{"turn:" + turnURLHost(c) + "?transport=tcp"}, "username": user, "credential": pass}},
						"transport_policy": "relay", "max_video_kbps": c.MaxVideoKbps,
					})
					return
				}
				rl = prl
			}
		}
	}
	if rl != nil && rl.TurnPort > 0 {
		host, turnPort, tlsPort, relayOnly = rl.IP, rl.TurnPort, 0, true
	} else if r.URL.Query().Get("room") != "" {
		// group calls (0.7.0): the other end is this server itself, so phones reach it directly
		// (TURN stays as the way out of networks that block UDP); no phone sees another's address
		relayOnly = false
	}
	user := fmt.Sprintf("%d:%d", time.Now().Add(12*time.Hour).Unix(), u.ID)
	mac := hmac.New(sha1.New, []byte(c.TurnSecret))
	mac.Write([]byte(user))
	pass := base64.StdEncoding.EncodeToString(mac.Sum(nil))
	urls := []string{
		fmt.Sprintf("turn:%s:%d?transport=udp", host, turnPort),
		fmt.Sprintf("turn:%s:%d?transport=tcp", host, turnPort),
	}
	if tlsPort > 0 && c.Domain != "" && c.CertFile != "" {
		urls = append(urls, fmt.Sprintf("turns:%s:%d?transport=tcp", host, tlsPort))
	}
	if rl != nil && rl.Port > 0 && rl.TurnPort > 0 {
		// 0.8.1: TURN over the relay's app port too, for networks (or provider firewalls) where
		// only that port gets through
		urls = append(urls, fmt.Sprintf("turn:%s:%d?transport=tcp", rl.IP, rl.Port))
	}
	servers := []map[string]any{{"urls": urls, "username": user, "credential": pass}}
	if !relayOnly {
		servers = append(servers, map[string]any{"urls": []string{fmt.Sprintf("stun:%s:%d", host, turnPort)}})
	}
	policy := "all"
	if relayOnly {
		policy = "relay"
	}
	writeJSON(w, 200, map[string]any{"ice_servers": servers, "transport_policy": policy, "max_video_kbps": c.MaxVideoKbps})
}

// GET /api/saved: how full my Saved Messages are (0.8.0).
func handleSaved(w http.ResponseWriter, r *http.Request, u *ctxUser) {
	writeJSON(w, 200, map[string]any{"used": savedUsed(u.ID), "quota": getCfg().savedQuotaBytes()})
}

func handleCallHistory(w http.ResponseWriter, r *http.Request, u *ctxUser) {
	rows, err := db.Query(`SELECT id, caller, callee, video, status, started_at, answered_at, ended_at FROM calls
		WHERE caller=? OR callee=? ORDER BY id DESC LIMIT 100`, u.ID, u.ID)
	if err != nil {
		fail(w, 500, "db")
		return
	}
	defer rows.Close()
	type call struct {
		ID         int64  `json:"id"`
		Caller     int64  `json:"caller"`
		Callee     int64  `json:"callee"`
		Video      bool   `json:"video"`
		Status     string `json:"status"`
		StartedAt  int64  `json:"started_at"`
		AnsweredAt int64  `json:"answered_at"`
		EndedAt    int64  `json:"ended_at"`
	}
	out := []call{}
	for rows.Next() {
		var c call
		var v int
		_ = rows.Scan(&c.ID, &c.Caller, &c.Callee, &v, &c.Status, &c.StartedAt, &c.AnsweredAt, &c.EndedAt)
		c.Video = v == 1
		out = append(out, c)
	}
	writeJSON(w, 200, out)
}

// GET /api/app — latest Android build info, for in-app update checks.
func handleAppInfo(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, 200, map[string]any{
		"server_version": Version,
		"apk_version":    apkVersion(),
		"apk_url":        "/download/callmeow.apk",
	})
}

package main

import (
	"crypto/sha256"
	"encoding/hex"
	"net/http"
)

// Devices (0.9.0): one person can be signed in on a phone, the web app and Windows at once.
// Every sign-in is a row in tokens; the app sees each one by a short id made from the token,
// never the token itself.

func deviceID(token string) string {
	s := sha256.Sum256([]byte(token))
	return hex.EncodeToString(s[:8])
}

type deviceView struct {
	ID        string `json:"id"`
	Device    string `json:"device"`
	CreatedAt int64  `json:"created_at"`
	Current   bool   `json:"current"`
	Online    bool   `json:"online"`
}

// GET /api/devices: my sign-ins, newest first.
func handleDevices(w http.ResponseWriter, r *http.Request, u *ctxUser) {
	rows, err := db.Query(`SELECT token, device, created_at FROM tokens WHERE user_id=? ORDER BY created_at DESC`, u.ID)
	if err != nil {
		fail(w, 500, "db")
		return
	}
	defer rows.Close()
	me := bearer(r)
	online := hub.onlineTokens(u.ID)
	out := []deviceView{}
	for rows.Next() {
		var tok string
		var d deviceView
		if rows.Scan(&tok, &d.Device, &d.CreatedAt) != nil {
			continue
		}
		d.ID, d.Current, d.Online = deviceID(tok), tok == me, online[tok]
		out = append(out, d)
	}
	writeJSON(w, 200, out)
}

// POST /api/devices/signout {"id": "..."} signs out one other device;
// {"others": true} signs out every device except this one.
func handleDeviceSignout(w http.ResponseWriter, r *http.Request, u *ctxUser) {
	var req struct {
		ID     string `json:"id"`
		Others bool   `json:"others"`
	}
	if err := readJSON(r, &req); err != nil || (req.ID == "" && !req.Others) {
		fail(w, 400, "bad request")
		return
	}
	me := bearer(r)
	rows, err := db.Query(`SELECT token FROM tokens WHERE user_id=?`, u.ID)
	if err != nil {
		fail(w, 500, "db")
		return
	}
	var gone []string
	for rows.Next() {
		var tok string
		if rows.Scan(&tok) != nil || tok == me {
			continue
		}
		if req.Others || deviceID(tok) == req.ID {
			gone = append(gone, tok)
		}
	}
	rows.Close()
	if !req.Others && len(gone) == 0 {
		fail(w, 404, "not_found")
		return
	}
	for _, tok := range gone {
		_, _ = db.Exec(`DELETE FROM tokens WHERE token=?`, tok)
		hub.kickToken(u.ID, tok)
	}
	writeJSON(w, 200, map[string]any{"ok": true, "signed_out": len(gone)})
}

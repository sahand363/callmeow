package main

import (
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"

	"golang.org/x/crypto/bcrypt"
)

// ---- admin sessions (cookie) ----

var (
	sessMu   sync.Mutex
	sessions = map[string]time.Time{}
	failMu   sync.Mutex
	failures = map[string][]time.Time{} // per-IP login failures
)

func clientIP(r *http.Request) string {
	ip := r.RemoteAddr
	if i := strings.LastIndex(ip, ":"); i > 0 {
		ip = ip[:i]
	}
	return ip
}

func tooManyFailures(ip string) bool {
	failMu.Lock()
	defer failMu.Unlock()
	cut := time.Now().Add(-15 * time.Minute)
	var keep []time.Time
	for _, t := range failures[ip] {
		if t.After(cut) {
			keep = append(keep, t)
		}
	}
	failures[ip] = keep
	return len(keep) >= 8
}

func noteFailure(ip string) {
	failMu.Lock()
	failures[ip] = append(failures[ip], time.Now())
	failMu.Unlock()
}

func adminAuth(h http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		ck, err := r.Cookie("cm_admin")
		ok := false
		if err == nil {
			sessMu.Lock()
			exp, found := sessions[ck.Value]
			ok = found && time.Now().Before(exp)
			sessMu.Unlock()
		}
		if !ok {
			fail(w, 401, "unauthorized")
			return
		}
		h(w, r)
	}
}

func handleAdminLogin(w http.ResponseWriter, r *http.Request) {
	ip := clientIP(r)
	if tooManyFailures(ip) {
		fail(w, 429, "too_many_attempts")
		return
	}
	var req struct{ User, Password string }
	if err := readJSON(r, &req); err != nil {
		fail(w, 400, "bad request")
		return
	}
	c := getCfg()
	if c.AdminPassHash == "" || req.User != c.AdminUser ||
		bcrypt.CompareHashAndPassword([]byte(c.AdminPassHash), []byte(req.Password)) != nil {
		noteFailure(ip)
		time.Sleep(600 * time.Millisecond)
		fail(w, 401, "wrong_credentials")
		return
	}
	tok := randHex(32)
	sessMu.Lock()
	sessions[tok] = time.Now().Add(12 * time.Hour)
	sessMu.Unlock()
	http.SetCookie(w, &http.Cookie{Name: "cm_admin", Value: tok, Path: "/", HttpOnly: true,
		Secure: r.TLS != nil, SameSite: http.SameSiteStrictMode, MaxAge: 12 * 3600})
	writeJSON(w, 200, map[string]bool{"ok": true})
}

func handleAdminLogout(w http.ResponseWriter, r *http.Request) {
	if ck, err := r.Cookie("cm_admin"); err == nil {
		sessMu.Lock()
		delete(sessions, ck.Value)
		sessMu.Unlock()
	}
	http.SetCookie(w, &http.Cookie{Name: "cm_admin", Value: "", Path: "/", MaxAge: -1})
	writeJSON(w, 200, map[string]bool{"ok": true})
}

func handleAdminStats(w http.ResponseWriter, r *http.Request) {
	var users, msgs, calls, banned int
	_ = db.QueryRow(`SELECT COUNT(*) FROM users`).Scan(&users)
	_ = db.QueryRow(`SELECT COUNT(*) FROM users WHERE banned=1`).Scan(&banned)
	_ = db.QueryRow(`SELECT COUNT(*) FROM messages`).Scan(&msgs)
	_ = db.QueryRow(`SELECT COUNT(*) FROM calls`).Scan(&calls)
	var files, fileBytes int64
	_ = db.QueryRow(`SELECT COUNT(*), COALESCE(SUM(size),0) FROM files`).Scan(&files, &fileBytes)
	writeJSON(w, 200, map[string]any{
		"version": Version, "users": users, "banned": banned, "online": hub.onlineCount(),
		"active_calls": hub.activeCalls(), "messages": msgs, "calls": calls, "apk_version": apkVersion(),
		"files": files, "file_bytes": fileBytes,
	})
}

func handleAdminUsers(w http.ResponseWriter, r *http.Request) {
	q := "%" + r.URL.Query().Get("q") + "%"
	rows, err := db.Query(`SELECT u.id, u.phone, u.name, u.banned, u.created_at, u.last_seen,
		(SELECT COUNT(*) FROM friends f WHERE f.a=u.id OR f.b=u.id),
		(SELECT COUNT(*) FROM blocks b WHERE b.blocked=u.id AND b.auto=1),
		(SELECT COALESCE(SUM(size),0) FROM files fl WHERE fl.owner_id=u.id),
		(SELECT COALESCE(SUM(size),0) FROM files fl WHERE fl.owner_id=u.id AND fl.created_at>=?)
		FROM users u WHERE u.phone LIKE ? OR u.name LIKE ? ORDER BY u.id DESC LIMIT 500`,
		weekStart(time.Now()).UnixMilli(), q, q)
	if err != nil {
		fail(w, 500, "db")
		return
	}
	defer rows.Close()
	type row struct {
		ID         int64  `json:"id"`
		Phone      string `json:"phone"`
		Name       string `json:"name"`
		Banned     bool   `json:"banned"`
		CreatedAt  int64  `json:"created_at"`
		LastSeen   int64  `json:"last_seen"`
		Online     bool   `json:"online"`
		Friends    int    `json:"friends"`
		AutoBlocks int    `json:"auto_blocks"`
		Storage    int64  `json:"storage_bytes"` // all of the user's files still on the server
		WeekUsed   int64  `json:"week_bytes"`    // uploaded this ISO week (and not deleted)
		WeekQuota  int64  `json:"week_quota"`
	}
	quota := getCfg().weeklyQuotaBytes()
	out := []row{}
	for rows.Next() {
		var x row
		var b int
		_ = rows.Scan(&x.ID, &x.Phone, &x.Name, &b, &x.CreatedAt, &x.LastSeen, &x.Friends, &x.AutoBlocks, &x.Storage, &x.WeekUsed)
		x.WeekQuota = quota
		x.Banned = b == 1
		x.Online = hub.isOnline(x.ID)
		out = append(out, x)
	}
	writeJSON(w, 200, out)
}

// POST /api/admin/user  {id, action: ban|unban|delete|set_phone|set_password|set_name|logout, value}
func handleAdminUser(w http.ResponseWriter, r *http.Request) {
	var req struct {
		ID     int64  `json:"id"`
		Action string `json:"action"`
		Value  string `json:"value"`
	}
	if err := readJSON(r, &req); err != nil {
		fail(w, 400, "bad request")
		return
	}
	switch req.Action {
	case "ban":
		_, _ = db.Exec(`UPDATE users SET banned=1 WHERE id=?`, req.ID)
		_, _ = db.Exec(`DELETE FROM tokens WHERE user_id=?`, req.ID)
		hub.kick(req.ID)
	case "unban":
		_, _ = db.Exec(`UPDATE users SET banned=0 WHERE id=?`, req.ID)
	case "delete":
		deleteUserFiles(req.ID)
		_, _ = db.Exec(`DELETE FROM users WHERE id=?`, req.ID)
		hub.kick(req.ID)
	case "logout":
		_, _ = db.Exec(`DELETE FROM tokens WHERE user_id=?`, req.ID)
		hub.kick(req.ID)
	case "set_phone":
		p := normalizePhone(req.Value)
		if !validPhone(p) {
			fail(w, 400, "invalid_phone")
			return
		}
		if _, err := db.Exec(`UPDATE users SET phone=? WHERE id=?`, p, req.ID); err != nil {
			fail(w, 409, "phone_taken")
			return
		}
	case "set_name":
		_, _ = db.Exec(`UPDATE users SET name=? WHERE id=?`, strings.TrimSpace(req.Value), req.ID)
	case "set_password":
		if len(req.Value) < 6 {
			fail(w, 400, "weak_password")
			return
		}
		h, _ := bcrypt.GenerateFromPassword([]byte(req.Value), bcrypt.DefaultCost)
		_, _ = db.Exec(`UPDATE users SET pass_hash=? WHERE id=?`, string(h), req.ID)
		_, _ = db.Exec(`DELETE FROM tokens WHERE user_id=?`, req.ID)
		hub.kick(req.ID)
	default:
		fail(w, 400, "unknown_action")
		return
	}
	writeJSON(w, 200, map[string]bool{"ok": true})
}

type adminSettings struct {
	RelayOnly        *bool   `json:"relay_only"`
	MaxVideoKbps     *int    `json:"max_video_kbps"`
	SMSEnabled       *bool   `json:"sms_enabled"`
	SMSProviderURL   *string `json:"sms_provider_url"`
	AutoBlockRejects *int    `json:"auto_block_rejects"`
	RegistrationOpen *bool   `json:"registration_open"`
	MaxFileMB        *int    `json:"max_file_mb"`
	WeeklyQuotaMB    *int    `json:"weekly_quota_mb"`
	WeeklyQuotaGB    *int    `json:"weekly_quota_gb"` // pre-0.9.0 panels; converted like the config migration
	RetentionDays    *int    `json:"file_retention_days"`
	MaxRoomSize      *int    `json:"max_room_size"`
	SavedQuotaMB     *int    `json:"saved_quota_mb"`
	WebApp           *bool   `json:"web_app"`
}

func handleAdminSettings(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodPost {
		var s adminSettings
		if err := readJSON(r, &s); err != nil {
			fail(w, 400, "bad request")
			return
		}
		_ = updateCfg(func(c *Config) {
			if s.RelayOnly != nil {
				c.RelayOnly = *s.RelayOnly
			}
			if s.MaxVideoKbps != nil && *s.MaxVideoKbps >= 300 && *s.MaxVideoKbps <= 8000 {
				c.MaxVideoKbps = *s.MaxVideoKbps
			}
			if s.SMSEnabled != nil {
				c.SMSEnabled = *s.SMSEnabled
			}
			if s.SMSProviderURL != nil {
				c.SMSProviderURL = *s.SMSProviderURL
			}
			if s.AutoBlockRejects != nil && *s.AutoBlockRejects >= 0 {
				c.AutoBlockRejects = *s.AutoBlockRejects
			}
			if s.RegistrationOpen != nil {
				c.RegistrationOpen = *s.RegistrationOpen
			}
			if s.MaxFileMB != nil && *s.MaxFileMB >= 1 && *s.MaxFileMB <= 4096 {
				c.MaxFileMB = *s.MaxFileMB
			}
			if s.WeeklyQuotaMB != nil && *s.WeeklyQuotaMB >= 1 && *s.WeeklyQuotaMB <= 100<<20 {
				c.WeeklyQuotaMB = *s.WeeklyQuotaMB
			} else if s.WeeklyQuotaMB == nil && s.WeeklyQuotaGB != nil && *s.WeeklyQuotaGB >= 1 && *s.WeeklyQuotaGB <= 100000 {
				c.WeeklyQuotaMB = quotaGBToMB(*s.WeeklyQuotaGB)
			}
			if s.WebApp != nil {
				c.WebApp = *s.WebApp
			}
			if s.RetentionDays != nil && *s.RetentionDays >= 1 && *s.RetentionDays <= 3650 {
				c.FileRetentionDays = *s.RetentionDays
			}
			if s.MaxRoomSize != nil && *s.MaxRoomSize >= 2 && *s.MaxRoomSize <= maxMaxRoomSize {
				c.MaxRoomSize = *s.MaxRoomSize
			}
			if s.SavedQuotaMB != nil && *s.SavedQuotaMB >= 1 && *s.SavedQuotaMB <= 100000 {
				c.SavedQuotaMB = *s.SavedQuotaMB
			}
		})
	}
	c := getCfg()
	writeJSON(w, 200, map[string]any{
		"relay_only": c.RelayOnly, "max_video_kbps": c.MaxVideoKbps, "sms_enabled": c.SMSEnabled,
		"sms_provider_url": c.SMSProviderURL, "auto_block_rejects": c.AutoBlockRejects,
		"registration_open": c.RegistrationOpen, "server_url": serverURL(),
		"max_file_mb": c.maxFileBytes() >> 20, "weekly_quota_mb": c.weeklyQuotaBytes() >> 20,
		"saved_quota_mb": c.savedQuotaBytes() >> 20, "web_app": c.WebApp, "web_app_url": serverURL() + "/app/",
		"file_retention_days": int(c.retention() / (24 * time.Hour)),
		"max_room_size":       c.maxRoomSize(), "sfu_port": c.sfuPort(),
	})
}

func handleAdminBlocks(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodPost {
		var req struct{ Blocker, Blocked int64 }
		if err := readJSON(r, &req); err == nil {
			_, _ = db.Exec(`DELETE FROM blocks WHERE blocker=? AND blocked=?`, req.Blocker, req.Blocked)
		}
	}
	rows, err := db.Query(`SELECT b.blocker, ub.phone, b.blocked, ud.phone, b.auto, b.created_at
		FROM blocks b JOIN users ub ON ub.id=b.blocker JOIN users ud ON ud.id=b.blocked ORDER BY b.created_at DESC LIMIT 300`)
	if err != nil {
		fail(w, 500, "db")
		return
	}
	defer rows.Close()
	out := []map[string]any{}
	for rows.Next() {
		var a, b, at int64
		var pa, pb string
		var auto int
		_ = rows.Scan(&a, &pa, &b, &pb, &auto, &at)
		out = append(out, map[string]any{"blocker": a, "blocker_phone": pa, "blocked": b, "blocked_phone": pb, "auto": auto == 1, "created_at": at})
	}
	writeJSON(w, 200, out)
}

func parseID(s string) int64 { v, _ := strconv.ParseInt(s, 10, 64); return v }

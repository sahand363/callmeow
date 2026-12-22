package main

import (
	"database/sql"
	"errors"
	"fmt"
	"io"
	"log"
	"mime"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode"
)

// ---- photos and files (0.4.0) ----
//
// POST /api/files?to=ID&kind=image|file|voice&name=NAME&reply_to=MSGID&ref=REF[&duration_ms=N]
//   kind=voice (0.5.0) is a voice message: an audio file plus its length in ms.
//   The request body is the raw file (Content-Type = its mime type). It is streamed to
//   <data_dir>/files/ and never held in memory. On success the message is written and sent
//   over the socket like any other (msg_new, with ref for the sender's pending bubble), and
//   the response is {"message": {...}}.
//   413 {"error":"file_too_large","max_bytes":N}
//   413 {"error":"quota_exceeded","remaining_bytes":N,"quota_bytes":N,"resets_at":unix ms}
// GET /api/files/{id}  the file, only for the two people in the chat. Supports Range.

type fileView struct {
	ID      int64  `json:"id"`
	Name    string `json:"name"`
	Mime    string `json:"mime"`
	Size    int64  `json:"size"`
	Expired bool   `json:"expired"` // deleted after the retention period: the message stays
	// DurationMs is the length of a voice message (0.5.0), 0 for photos and files.
	DurationMs int64 `json:"duration_ms,omitempty"`
}

// uploadMu serialises the final quota check and insert, so two parallel uploads can't both
// squeeze into the last bit of a user's quota.
var uploadMu sync.Mutex

func filesDir() string { return filepath.Join(getCfg().DataDir, "files") }

// weekStart is the start of the quota week containing t: Monday 00:00 of the ISO week,
// in the server's local time zone (time.Local, i.e. the TZ the service runs with).
func weekStart(t time.Time) time.Time {
	t = t.In(time.Local)
	back := (int(t.Weekday()) + 6) % 7 // Monday = 0 … Sunday = 6
	return time.Date(t.Year(), t.Month(), t.Day()-back, 0, 0, 0, 0, time.Local)
}

// weekUsed is what uid uploaded this week that still exists: deleting a file frees its
// share of the quota straight away.
func weekUsed(uid int64, at time.Time) int64 {
	var n int64
	// Saved Messages have their own space (savedUsed) and don't count here
	_ = db.QueryRow(`SELECT COALESCE(SUM(size),0) FROM files WHERE owner_id=? AND peer_id<>owner_id AND created_at>=?`,
		uid, weekStart(at).UnixMilli()).Scan(&n)
	return n
}

// savedUsed is what uid keeps in Saved Messages (0.8.0), against savedQuotaBytes.
func savedUsed(uid int64) int64 {
	var n int64
	_ = db.QueryRow(`SELECT COALESCE(SUM(size),0) FROM files WHERE owner_id=? AND peer_id=owner_id`, uid).Scan(&n)
	return n
}

// storageUsed is every byte of uid's files still on the server.
func storageUsed(uid int64) int64 {
	var n int64
	_ = db.QueryRow(`SELECT COALESCE(SUM(size),0) FROM files WHERE owner_id=?`, uid).Scan(&n)
	return n
}

// fileLimits is what the app needs to warn before an upload starts.
func fileLimits(uid int64) map[string]any {
	c := getCfg()
	t := time.Now()
	used := weekUsed(uid, t)
	return map[string]any{
		"max_bytes": c.maxFileBytes(), "week_quota": c.weeklyQuotaBytes(), "week_used": used,
		"week_remaining": max(c.weeklyQuotaBytes()-used, 0), "resets_at": weekStart(t).AddDate(0, 0, 7).UnixMilli(),
		"retention_days": int(c.retention() / (24 * time.Hour)),
		"saved_quota":    c.savedQuotaBytes(), "saved_used": savedUsed(uid),
	}
}

func cleanFileName(s string) string {
	s = filepath.Base(strings.ReplaceAll(s, "\\", "/"))
	s = strings.Map(func(r rune) rune {
		if unicode.IsControl(r) || r == '/' || r == '"' {
			return -1
		}
		return r
	}, s)
	s = strings.TrimSpace(s)
	if r := []rune(s); len(r) > 120 {
		ext := filepath.Ext(s)
		if len([]rune(ext)) > 12 {
			ext = ""
		}
		s = string(r[:120-len([]rune(ext))]) + ext
	}
	if s == "" || s == "." {
		s = "file"
	}
	return s
}

var imageTypes = map[string]bool{"image/jpeg": true, "image/png": true, "image/webp": true, "image/gif": true,
	"image/heic": true, "image/heif": true, "image/bmp": true}

var audioTypes = map[string]bool{"audio/mp4": true, "audio/m4a": true, "audio/x-m4a": true, "audio/aac": true,
	"audio/ogg": true, "audio/opus": true, "audio/webm": true, "audio/mpeg": true, "audio/3gpp": true, "audio/amr": true}

// maxVoiceMs caps the length a voice message may claim (1 hour).
const maxVoiceMs = 60 * 60 * 1000

func quotaError(w http.ResponseWriter, remaining, quota int64) {
	writeJSON(w, 413, map[string]any{"error": "quota_exceeded", "remaining_bytes": max(remaining, 0), "quota_bytes": quota,
		"resets_at": weekStart(time.Now()).AddDate(0, 0, 7).UnixMilli()})
}

func handleUpload(w http.ResponseWriter, r *http.Request, u *ctxUser) {
	defer r.Body.Close()
	q := r.URL.Query()
	to, _ := strconv.ParseInt(q.Get("to"), 10, 64)
	replyTo, _ := strconv.ParseInt(q.Get("reply_to"), 10, 64)
	if !canMessage(u.ID, to) {
		fail(w, 403, "not_allowed")
		return
	}
	c := getCfg()
	saved := to == u.ID
	maxBytes, quota := c.maxFileBytes(), c.weeklyQuotaBytes()
	used := func() int64 { return weekUsed(u.ID, time.Now()) }
	if saved { // Saved Messages: a fixed space of its own, freed by deleting
		quota = c.savedQuotaBytes()
		used = func() int64 { return savedUsed(u.ID) }
	}
	if r.ContentLength > maxBytes {
		writeJSON(w, 413, map[string]any{"error": "file_too_large", "max_bytes": maxBytes})
		return
	}
	remaining := quota - used()
	if remaining <= 0 || r.ContentLength > remaining {
		quotaError(w, remaining, quota)
		return
	}
	name := cleanFileName(q.Get("name"))
	mt, _, _ := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if mt == "" || len(mt) > 100 {
		mt = "application/octet-stream"
	}
	kind := q.Get("kind")
	var durationMs int64
	switch {
	case kind == "image" && imageTypes[mt]:
	case kind == "voice" && audioTypes[mt]:
		durationMs, _ = strconv.ParseInt(q.Get("duration_ms"), 10, 64)
		durationMs = min(max(durationMs, 0), maxVoiceMs)
	default:
		kind = "file"
	}

	if err := os.MkdirAll(filesDir(), 0o750); err != nil {
		fail(w, 500, "storage")
		return
	}
	stored := randHex(16)
	full := filepath.Join(filesDir(), stored)
	f, err := os.OpenFile(full, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o640)
	if err != nil {
		fail(w, 500, "storage")
		return
	}
	ok := false
	defer func() {
		if !ok {
			_ = os.Remove(full)
		}
	}()
	limit := min(maxBytes, remaining)
	// the body limit is enforced here as well, for uploads without a Content-Length
	n, err := io.Copy(f, http.MaxBytesReader(w, r.Body, limit))
	cerr := f.Close()
	var mbe *http.MaxBytesError
	switch {
	case errors.As(err, &mbe) && limit == maxBytes:
		writeJSON(w, 413, map[string]any{"error": "file_too_large", "max_bytes": maxBytes})
		return
	case errors.As(err, &mbe):
		quotaError(w, remaining, quota)
		return
	case err != nil && strings.Contains(err.Error(), "no space left"):
		fail(w, 507, "server_disk_full")
		return
	case err != nil || cerr != nil:
		fail(w, 400, "upload_interrupted")
		return
	case n == 0:
		fail(w, 400, "empty_file")
		return
	}

	uploadMu.Lock()
	t := now()
	if used := used(); used+n > quota {
		uploadMu.Unlock()
		quotaError(w, quota-used, quota)
		return
	}
	res, err := db.Exec(`INSERT INTO files(owner_id,peer_id,name,mime,size,path,created_at,duration_ms) VALUES(?,?,?,?,?,?,?,?)`,
		u.ID, to, name, mt, n, stored, t, durationMs)
	if err != nil {
		uploadMu.Unlock()
		fail(w, 500, "db")
		return
	}
	fid, _ := res.LastInsertId()
	res, err = db.Exec(`INSERT INTO messages(from_id,to_id,body,reply_to,created_at,kind,file_id) VALUES(?,?,?,?,?,?,?)`,
		u.ID, to, name, replyTo, t, kind, fid)
	if err != nil {
		_, _ = db.Exec(`DELETE FROM files WHERE id=?`, fid)
		uploadMu.Unlock()
		fail(w, 500, "db")
		return
	}
	mid, _ := res.LastInsertId()
	_, _ = db.Exec(`UPDATE files SET message_id=? WHERE id=?`, mid, fid)
	uploadMu.Unlock()
	ok = true

	m := mustMsg(mid)
	if saved {
		_, _ = db.Exec(`UPDATE messages SET delivered=1, read=1 WHERE id=?`, mid)
		m = mustMsg(mid)
		hub.send(u.ID, map[string]any{"type": "msg_new", "ref": q.Get("ref"), "message": m})
		writeJSON(w, 200, map[string]any{"message": m})
		return
	}
	if hub.send(to, map[string]any{"type": "msg_new", "message": m}) {
		_, _ = db.Exec(`UPDATE messages SET delivered=1 WHERE id=?`, mid)
		m = mustMsg(mid)
	}
	hub.send(u.ID, map[string]any{"type": "msg_new", "ref": q.Get("ref"), "message": m})
	writeJSON(w, 200, map[string]any{"message": m})
}

func handleDownload(w http.ResponseWriter, r *http.Request, u *ctxUser) {
	id, _ := strconv.ParseInt(r.PathValue("id"), 10, 64)
	var owner, peer, size, created int64
	var name, mt, stored string
	err := db.QueryRow(`SELECT owner_id, peer_id, name, mime, size, path, created_at FROM files WHERE id=?`, id).
		Scan(&owner, &peer, &name, &mt, &size, &stored, &created)
	if err == sql.ErrNoRows {
		// gone: tell the people in that chat it expired, everyone else just "not found"
		var n int
		_ = db.QueryRow(`SELECT COUNT(*) FROM messages WHERE file_id=? AND (from_id=? OR to_id=?)`, id, u.ID, u.ID).Scan(&n)
		if n > 0 {
			fail(w, 410, "file_expired")
		} else {
			fail(w, 404, "not_found")
		}
		return
	}
	if err != nil {
		fail(w, 500, "db")
		return
	}
	if owner != u.ID && peer != u.ID {
		fail(w, 403, "not_allowed")
		return
	}
	f, err := os.Open(filepath.Join(filesDir(), stored))
	if err != nil {
		fail(w, 410, "file_expired")
		return
	}
	defer f.Close()
	ctype := "application/octet-stream"
	disp := "attachment"
	if imageTypes[mt] || audioTypes[mt] {
		ctype, disp = mt, "inline"
	}
	w.Header().Set("Content-Type", ctype)
	w.Header().Set("Content-Disposition", fmt.Sprintf(`%s; filename*=UTF-8''%s`, disp, url.PathEscape(name)))
	w.Header().Set("Cache-Control", "private, max-age=31536000, immutable")
	w.Header().Set("X-File-Mime", mt)
	http.ServeContent(w, r, "", time.UnixMilli(created), f) // handles Range and If-Range
}

// deleteFile removes one file from disk and the database (quota is freed with it).
func deleteFile(id int64) {
	if id <= 0 {
		return
	}
	var stored string
	if db.QueryRow(`SELECT path FROM files WHERE id=?`, id).Scan(&stored) != nil {
		return
	}
	_, _ = db.Exec(`DELETE FROM files WHERE id=?`, id)
	if stored != "" && !strings.ContainsAny(stored, "/\\") {
		if err := os.Remove(filepath.Join(filesDir(), stored)); err != nil && !os.IsNotExist(err) {
			log.Printf("files: remove %s: %v", stored, err)
		}
	}
}

func collectIDs(query string, args ...any) []int64 {
	rows, err := db.Query(query, args...)
	if err != nil {
		return nil
	}
	var ids []int64
	for rows.Next() {
		var id int64
		_ = rows.Scan(&id)
		ids = append(ids, id)
	}
	rows.Close() // single-connection pool: close before running more queries
	return ids
}

// deleteUserFiles removes every file in chats of uid, before the user is deleted.
func deleteUserFiles(uid int64) {
	for _, id := range collectIDs(`SELECT id FROM files WHERE owner_id=? OR peer_id=?`, uid, uid) {
		deleteFile(id)
	}
}

// expireFiles deletes files older than the retention period, plus files whose message is gone.
// Their messages stay and show "file expired". Returns how many files went.
func expireFiles(at time.Time) int {
	cut := at.Add(-getCfg().retention()).UnixMilli()
	// Saved Messages keep their files until the owner deletes them
	ids := collectIDs(`SELECT id FROM files WHERE created_at<? AND peer_id<>owner_id`, cut)
	// orphans: message deleted (or never written, e.g. a crash mid-upload more than a day ago)
	ids = append(ids, collectIDs(`SELECT f.id FROM files f LEFT JOIN messages m ON m.id=f.message_id
		WHERE (f.message_id>0 AND (m.id IS NULL OR m.deleted=1)) OR (f.message_id=0 AND f.created_at<?)`,
		at.Add(-24*time.Hour).UnixMilli())...)
	for _, id := range ids {
		deleteFile(id)
	}
	return len(ids)
}

const fileJanitorPeriod = time.Hour

func fileJanitor() {
	for {
		if n := expireFiles(time.Now()); n > 0 {
			log.Printf("files: expired %d", n)
		}
		time.Sleep(fileJanitorPeriod)
	}
}

// attachFiles fills in m.File for photo, file and voice messages (after any rows are closed).
func attachFiles(ms ...*message) {
	for _, m := range ms {
		if m == nil || m.FileID == 0 || m.Deleted {
			continue
		}
		v := &fileView{ID: m.FileID}
		if db.QueryRow(`SELECT name, mime, size, duration_ms FROM files WHERE id=?`, m.FileID).Scan(&v.Name, &v.Mime, &v.Size, &v.DurationMs) != nil {
			v.Name, v.Expired = m.Body, true
		}
		m.File = v
	}
}

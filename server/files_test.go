package main

import (
	"bytes"
	"database/sql"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
	"time"
)

type testEnv struct {
	t       *testing.T
	srv     *httptest.Server
	dir     string
	a, b, c int64 // a and b are friends, c is a stranger
	tok     map[int64]string
}

func setup(t *testing.T) *testEnv {
	t.Helper()
	dir := t.TempDir()
	cfgPath = filepath.Join(dir, "config.json")
	c := defaultConfig()
	c.DataDir = dir
	c.MaxFileMB = 1
	cfg = c
	if err := os.MkdirAll(filepath.Join(dir, "files"), 0o750); err != nil {
		t.Fatal(err)
	}
	if err := openDB(dir); err != nil {
		t.Fatal(err)
	}
	e := &testEnv{t: t, dir: dir, tok: map[int64]string{}}
	mk := func(phone string) int64 {
		res, err := db.Exec(`INSERT INTO users(phone,name,pass_hash,created_at) VALUES(?,?,?,?)`, phone, phone, "x", now())
		if err != nil {
			t.Fatal(err)
		}
		id, _ := res.LastInsertId()
		e.tok[id] = newToken(id, "test")
		return id
	}
	e.a, e.b, e.c = mk("+111111"), mk("+222222"), mk("+333333")
	x, y := pair(e.a, e.b)
	_, _ = db.Exec(`INSERT INTO friends(a,b,created_at) VALUES(?,?,?)`, x, y, now())
	e.srv = httptest.NewServer(routes(c.PanelPath))
	t.Cleanup(func() { e.srv.Close(); db.Close() })
	return e
}

type upResult struct {
	status int
	body   map[string]any
}

// upload sends n bytes from uid to peer. chunked hides the Content-Length, like a streaming client.
func (e *testEnv) upload(uid, to int64, n int, mime string, chunked bool) upResult {
	e.t.Helper()
	data := bytes.Repeat([]byte{'m'}, n)
	var body io.Reader = bytes.NewReader(data)
	if chunked {
		body = io.MultiReader(bytes.NewReader(data)) // unknown length
	}
	req, _ := http.NewRequest("POST", fmt.Sprintf("%s/api/files?to=%d&kind=image&name=cat.png&ref=r1", e.srv.URL, to), body)
	if !chunked {
		req.ContentLength = int64(n)
	}
	req.Header.Set("Authorization", "Bearer "+e.tok[uid])
	req.Header.Set("Content-Type", mime)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		e.t.Fatal(err)
	}
	defer resp.Body.Close()
	out := map[string]any{}
	_ = json.NewDecoder(resp.Body).Decode(&out)
	return upResult{resp.StatusCode, out}
}

func (e *testEnv) download(uid int64, fid int64, rng string) (int, []byte) {
	e.t.Helper()
	req, _ := http.NewRequest("GET", fmt.Sprintf("%s/api/files/%d", e.srv.URL, fid), nil)
	if uid != 0 {
		req.Header.Set("Authorization", "Bearer "+e.tok[uid])
	}
	if rng != "" {
		req.Header.Set("Range", rng)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		e.t.Fatal(err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(resp.Body)
	return resp.StatusCode, b
}

func (e *testEnv) diskFiles() int {
	l, _ := os.ReadDir(filepath.Join(e.dir, "files"))
	return len(l)
}

func ids(r upResult) (msgID, fileID int64) {
	m, _ := r.body["message"].(map[string]any)
	f, _ := m["file"].(map[string]any)
	return int64(num(m["id"])), int64(num(f["id"]))
}

func TestUploadSizeLimit(t *testing.T) {
	e := setup(t)
	limit := 1 << 20
	if r := e.upload(e.a, e.b, limit+1, "image/png", false); r.status != 413 || r.body["error"] != "file_too_large" {
		t.Fatalf("declared too large: %d %v", r.status, r.body)
	}
	if r := e.upload(e.a, e.b, limit+1, "image/png", true); r.status != 413 || r.body["error"] != "file_too_large" {
		t.Fatalf("streamed too large: %d %v", r.status, r.body)
	}
	if n := e.diskFiles(); n != 0 {
		t.Fatalf("rejected uploads left %d files on disk", n)
	}
	r := e.upload(e.a, e.b, limit, "image/png", true)
	if r.status != 200 {
		t.Fatalf("exactly the limit should pass: %d %v", r.status, r.body)
	}
	m := r.body["message"].(map[string]any)
	if m["kind"] != "image" || m["body"] != "cat.png" {
		t.Fatalf("unexpected message %v", m)
	}
	if r := e.upload(e.a, e.c, 10, "image/png", false); r.status != 403 {
		t.Fatalf("upload to a stranger: %d", r.status)
	}
	// a non-image mime is sent as a plain file
	r = e.upload(e.a, e.b, 10, "text/html", false)
	if r.body["message"].(map[string]any)["kind"] != "file" {
		t.Fatalf("text/html should become a file message: %v", r.body)
	}
}

func TestDownloadPermission(t *testing.T) {
	e := setup(t)
	r := e.upload(e.a, e.b, 1000, "image/png", false)
	_, fid := ids(r)
	if fid == 0 {
		t.Fatalf("no file id: %v", r.body)
	}
	for _, uid := range []int64{e.a, e.b} {
		if code, b := e.download(uid, fid, ""); code != 200 || len(b) != 1000 {
			t.Fatalf("participant %d: %d, %d bytes", uid, code, len(b))
		}
	}
	if code, b := e.download(e.b, fid, "bytes=100-109"); code != 206 || len(b) != 10 {
		t.Fatalf("range: %d, %d bytes", code, len(b))
	}
	if code, _ := e.download(e.c, fid, ""); code != 403 {
		t.Fatalf("stranger got %d", code)
	}
	if code, _ := e.download(0, fid, ""); code != 401 {
		t.Fatalf("no token got %d", code)
	}
}

func TestWeeklyQuotaAndDeleteFreesIt(t *testing.T) {
	e := setup(t)
	quota := getCfg().weeklyQuotaBytes()
	mb := int64(1 << 20)
	// pretend a has already sent almost the whole quota this week (1.5 MB left) …
	_, _ = db.Exec(`INSERT INTO files(owner_id,peer_id,name,size,path,created_at) VALUES(?,?,?,?,?,?)`,
		e.a, e.b, "big.bin", quota-mb-mb/2, "filler", now())
	// … and a lot last week, which must not count
	_, _ = db.Exec(`INSERT INTO files(owner_id,peer_id,name,size,path,created_at) VALUES(?,?,?,?,?,?)`,
		e.a, e.b, "old.bin", quota, "filler-old", weekStart(time.Now()).Add(-time.Hour).UnixMilli())

	first := e.upload(e.a, e.b, int(mb), "image/png", false)
	if first.status != 200 {
		t.Fatalf("first upload: %d %v", first.status, first.body)
	}
	r := e.upload(e.a, e.b, int(mb), "image/png", false)
	if r.status != 413 || r.body["error"] != "quota_exceeded" {
		t.Fatalf("expected quota_exceeded: %d %v", r.status, r.body)
	}
	if rem := int64(num(r.body["remaining_bytes"])); rem != mb/2 {
		t.Fatalf("remaining_bytes = %d, want %d", rem, mb/2)
	}
	if r := e.upload(e.a, e.b, int(mb), "image/png", true); r.status != 413 || r.body["error"] != "quota_exceeded" {
		t.Fatalf("streamed over quota: %d %v", r.status, r.body)
	}
	// b's quota is separate
	if r := e.upload(e.b, e.a, int(mb), "image/png", false); r.status != 200 {
		t.Fatalf("b upload: %d %v", r.status, r.body)
	}
	// deleting the first photo frees its megabyte within the same week
	mid, _ := ids(first)
	if !deleteMessage(e.a, mid) {
		t.Fatal("delete failed")
	}
	if r := e.upload(e.a, e.b, int(mb), "image/png", false); r.status != 200 {
		t.Fatalf("after delete: %d %v", r.status, r.body)
	}
}

func TestDeleteForEveryoneRemovesFile(t *testing.T) {
	e := setup(t)
	r := e.upload(e.a, e.b, 5000, "application/pdf", false)
	mid, fid := ids(r)
	if e.diskFiles() != 1 {
		t.Fatal("file not on disk")
	}
	// the receiver deletes it over the socket
	cl := &client{uid: e.b, out: make(chan []byte, 8)}
	cl.handle(map[string]any{"type": "msg_delete", "id": float64(mid)})
	if e.diskFiles() != 0 {
		t.Fatal("file still on disk after delete for everyone")
	}
	var n int
	_ = db.QueryRow(`SELECT COUNT(*) FROM files WHERE id=?`, fid).Scan(&n)
	if n != 0 {
		t.Fatal("file row still in db")
	}
	if code, _ := e.download(e.a, fid, ""); code == 200 {
		t.Fatal("deleted file still downloadable")
	}
	// a stranger can't delete someone else's photo
	r = e.upload(e.a, e.b, 10, "image/png", false)
	mid, _ = ids(r)
	if deleteMessage(e.c, mid) || e.diskFiles() != 1 {
		t.Fatal("stranger deleted a message")
	}
	// clearing the chat removes files as well
	clearChat(e.a, e.b)
	if e.diskFiles() != 0 {
		t.Fatal("chat_clear left files on disk")
	}
}

func TestJanitorExpiresOldFiles(t *testing.T) {
	e := setup(t)
	oldR := e.upload(e.a, e.b, 100, "image/png", false)
	newR := e.upload(e.a, e.b, 100, "image/png", false)
	oldMid, oldFid := ids(oldR)
	_, newFid := ids(newR)
	_, _ = db.Exec(`UPDATE files SET created_at=? WHERE id=?`, time.Now().Add(-61*24*time.Hour).UnixMilli(), oldFid)
	if n := expireFiles(time.Now()); n != 1 {
		t.Fatalf("expired %d files, want 1", n)
	}
	if e.diskFiles() != 1 {
		t.Fatalf("disk has %d files, want 1", e.diskFiles())
	}
	m, err := getMessage(oldMid)
	if err != nil || m.Deleted || m.File == nil || !m.File.Expired || m.Body != "cat.png" {
		t.Fatalf("message should stay with an expired file: %+v %+v", m, m.File)
	}
	if code, _ := e.download(e.b, oldFid, ""); code != 410 {
		t.Fatalf("expired download: %d, want 410", code)
	}
	if code, _ := e.download(e.b, newFid, ""); code != 200 {
		t.Fatalf("fresh file: %d", code)
	}
	// 59 days old stays
	_, _ = db.Exec(`UPDATE files SET created_at=? WHERE id=?`, time.Now().Add(-59*24*time.Hour).UnixMilli(), newFid)
	if n := expireFiles(time.Now()); n != 0 {
		t.Fatalf("59-day-old file expired")
	}
}

func TestWeekStart(t *testing.T) {
	loc := time.Local
	cases := map[string]string{
		"2026-12-02 15:04": "2026-11-30", // Wednesday
		"2026-11-30 00:00": "2026-11-30", // Monday midnight belongs to the new week
		"2026-11-29 23:59": "2026-11-23", // Sunday night is still last week
		"2027-01-01 12:00": "2026-12-28", // across the year
	}
	for in, want := range cases {
		tm, _ := time.ParseInLocation("2006-01-02 15:04", in, loc)
		ws := weekStart(tm)
		if ws.Format("2006-01-02 15:04") != want+" 00:00" || ws.Weekday() != time.Monday {
			t.Errorf("weekStart(%s) = %s, want %s 00:00", in, ws, want)
		}
	}
}

// A 0.3.0 database (no file_id, no files table) is upgraded in place without losing messages.
func TestMigrateFrom030(t *testing.T) {
	dir := t.TempDir()
	old, err := sql.Open("sqlite", filepath.Join(dir, "callmeow.db"))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := old.Exec(schema); err != nil {
		t.Fatal(err)
	}
	for _, q := range []string{
		`ALTER TABLE users ADD COLUMN invisible INTEGER NOT NULL DEFAULT 0`,
		`ALTER TABLE messages ADD COLUMN kind TEXT NOT NULL DEFAULT 'text'`,
		`INSERT INTO users(phone,name,pass_hash,created_at) VALUES('+1','a','x',1),('+2','b','x',1)`,
		`INSERT INTO messages(from_id,to_id,body,created_at,kind) VALUES(1,2,'cat_07',1,'sticker'),(2,1,'hi',2,'text')`,
	} {
		if _, err := old.Exec(q); err != nil {
			t.Fatal(err)
		}
	}
	old.Close()
	if err := openDB(dir); err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	if err := migrate(); err != nil { // running again is harmless
		t.Fatal(err)
	}
	m, err := getMessage(1)
	if err != nil || m.Body != "cat_07" || m.Kind != "sticker" || m.FileID != 0 || m.File != nil {
		t.Fatalf("old message changed: %+v %v", m, err)
	}
	var n int
	if err := db.QueryRow(`SELECT COUNT(*) FROM messages`).Scan(&n); err != nil || n != 2 {
		t.Fatalf("messages: %d %v", n, err)
	}
	if _, err := db.Exec(`INSERT INTO files(owner_id,peer_id,name,size,path,created_at) VALUES(1,2,'x',1,'p',1)`); err != nil {
		t.Fatalf("files table missing: %v", err)
	}
}

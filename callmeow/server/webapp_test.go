package main

import (
	"bytes"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

// ---- /app: the browser app (0.9.0) ----

func TestWebAppServedAndToggle(t *testing.T) {
	e := setup(t)
	get := func(path string) (*http.Response, string) {
		t.Helper()
		c := &http.Client{CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
		r, err := c.Get(e.srv.URL + path)
		if err != nil {
			t.Fatal(err)
		}
		b, _ := io.ReadAll(r.Body)
		r.Body.Close()
		return r, string(b)
	}
	r, body := get("/app/")
	if r.StatusCode != 200 || !strings.Contains(body, "app.js") || !strings.Contains(body, "manifest.webmanifest") {
		t.Fatalf("/app/: %d %.200s", r.StatusCode, body)
	}
	if csp := r.Header.Get("Content-Security-Policy"); !strings.Contains(csp, "default-src 'self'") {
		t.Fatalf("csp %q", csp)
	}
	if r, _ := get("/app"); r.StatusCode != 302 || r.Header.Get("Location") != "/app/" {
		t.Fatalf("/app redirect: %d %s", r.StatusCode, r.Header.Get("Location"))
	}
	for _, p := range []string{"/app/app.js", "/app/style.css", "/app/sw.js", "/app/manifest.webmanifest", "/app/icon.png",
		"/app/icon-192.png", "/app/sounds/meow.ogg", "/app/sounds/doorbell.ogg", "/app/stickers/neko_01.webp"} {
		if r, _ := get(p); r.StatusCode != 200 {
			t.Fatalf("%s: %d", p, r.StatusCode)
		}
	}
	r, body = get("/app/manifest.webmanifest")
	var m map[string]any
	if json.Unmarshal([]byte(body), &m) != nil || m["name"] != "CallMeow" || m["start_url"] != "/app/" {
		t.Fatalf("manifest %s", body)
	}
	if r.Header.Get("Cache-Control") != "no-cache" {
		t.Fatal("manifest must not be cached for long")
	}
	// nothing in the app loads from another site (Google-free, no CDN)
	for _, f := range []string{"index.html", "app.js", "style.css", "sw.js"} {
		b, _ := webappFS.ReadFile("webapp/" + f)
		for _, bad := range []string{"googleapis", "gstatic", "cdn.", "unpkg", "jsdelivr", "<script src=\"http"} {
			if bytes.Contains(b, []byte(bad)) {
				t.Fatalf("%s mentions %s", f, bad)
			}
		}
	}

	// turned off in the panel: 404, and the API keeps working
	_ = updateCfg(func(c *Config) { c.WebApp = false })
	for _, p := range []string{"/app/", "/app", "/app/app.js", "/app/sw.js"} {
		if r, _ := get(p); r.StatusCode != 404 {
			t.Fatalf("disabled %s: %d", p, r.StatusCode)
		}
	}
	if r, _ := get("/api/app"); r.StatusCode != 200 {
		t.Fatalf("api while web app off: %d", r.StatusCode)
	}
	_ = updateCfg(func(c *Config) { c.WebApp = true })
	if r, _ := get("/app/"); r.StatusCode != 200 {
		t.Fatalf("enabled again: %d", r.StatusCode)
	}
}

func TestAdminSettingsWebAppAndQuota(t *testing.T) {
	setup(t)
	post := func(body string) map[string]any {
		t.Helper()
		r := httptest.NewRequest("POST", "/x/api/settings", strings.NewReader(body))
		w := httptest.NewRecorder()
		handleAdminSettings(w, r)
		var out map[string]any
		_ = json.Unmarshal(w.Body.Bytes(), &out)
		return out
	}
	out := post(`{"web_app": false, "weekly_quota_mb": 350}`)
	if out["web_app"] != false || out["weekly_quota_mb"] != float64(350) || getCfg().WebApp || getCfg().weeklyQuotaBytes() != 350<<20 {
		t.Fatalf("settings %v", out)
	}
	if _, ok := out["saved_quota_mb"]; !ok {
		t.Fatal("saved_quota_mb missing from settings")
	}
	if !strings.HasSuffix(str(out["web_app_url"]), "/app/") {
		t.Fatalf("web_app_url %v", out["web_app_url"])
	}
	// below 1 MB is refused
	if out := post(`{"weekly_quota_mb": 0}`); out["weekly_quota_mb"] != float64(350) {
		t.Fatalf("quota 0 accepted: %v", out)
	}
	// an old panel still sending GB
	if out := post(`{"weekly_quota_gb": 3}`); out["weekly_quota_mb"] != float64(3072) {
		t.Fatalf("old gb field: %v", out)
	}
}

// ---- weekly quota in MB (0.9.0) ----

func TestQuotaMBMigration(t *testing.T) {
	dir := t.TempDir()
	cfgPath = filepath.Join(dir, "config.json")
	load := func(js string) *Config {
		t.Helper()
		if err := os.WriteFile(cfgPath, []byte(js), 0o600); err != nil {
			t.Fatal(err)
		}
		c, err := loadConfig()
		if err != nil {
			t.Fatal(err)
		}
		saved, _ := os.ReadFile(cfgPath)
		if bytes.Contains(saved, []byte("weekly_quota_gb")) {
			t.Fatalf("old key still saved: %s", saved)
		}
		if !bytes.Contains(saved, []byte(`"weekly_quota_mb"`)) {
			t.Fatalf("new key not saved: %s", saved)
		}
		return c
	}
	cases := []struct {
		js   string
		want int
	}{
		{`{"config_rev":1,"weekly_quota_gb":200}`, 200},                   // the old default -> the new default
		{`{"config_rev":1,"weekly_quota_gb":5}`, 5 * 1024},                // chosen on purpose: same size
		{`{"config_rev":1,"weekly_quota_gb":0}`, 200},                     // unset
		{`{"config_rev":1,"weekly_quota_gb":5,"weekly_quota_mb":64}`, 64}, // already migrated
	}
	for _, tc := range cases {
		if c := load(tc.js); c.WeeklyQuotaMB != tc.want || c.weeklyQuotaBytes() != int64(tc.want)<<20 {
			t.Fatalf("%s: got %d MB, want %d", tc.js, c.WeeklyQuotaMB, tc.want)
		}
	}
	// a config with neither key keeps the default, and the web app is on by default
	if err := os.WriteFile(cfgPath, []byte(`{"config_rev":1}`), 0o600); err != nil {
		t.Fatal(err)
	}
	c, _ := loadConfig()
	if c.WeeklyQuotaMB != 200 || !c.WebApp {
		t.Fatalf("defaults: %d MB, web app %v", c.WeeklyQuotaMB, c.WebApp)
	}
	if defaultConfig().weeklyQuotaBytes() != 200<<20 {
		t.Fatal("default quota is not 200 MB")
	}
}

// ---- several devices per person (0.9.0) ----

type dev struct {
	t   *testing.T
	ws  *websocket.Conn
	got chan map[string]any
}

func (e *testEnv) device(tok string) *dev {
	e.t.Helper()
	h := http.Header{}
	h.Set("Authorization", "Bearer "+tok)
	ws, _, err := websocket.DefaultDialer.Dial("ws"+strings.TrimPrefix(e.srv.URL, "http")+"/ws", h)
	if err != nil {
		e.t.Fatal(err)
	}
	d := &dev{t: e.t, ws: ws, got: make(chan map[string]any, 256)}
	go func() {
		defer close(d.got)
		for {
			_, b, err := ws.ReadMessage()
			if err != nil {
				return
			}
			var ev map[string]any
			_ = json.Unmarshal(b, &ev)
			d.got <- ev
		}
	}()
	e.t.Cleanup(func() { ws.Close() })
	return d
}

func (d *dev) send(v map[string]any) { _ = d.ws.WriteJSON(v) }

func (d *dev) wait(typ string) map[string]any {
	d.t.Helper()
	deadline := time.After(5 * time.Second)
	for {
		select {
		case ev, ok := <-d.got:
			if !ok {
				d.t.Fatalf("socket closed waiting for %s", typ)
			}
			if str(ev["type"]) == typ {
				return ev
			}
		case <-deadline:
			d.t.Fatalf("no %s", typ)
		}
	}
}

// never fails if typ does not arrive within ms
func (d *dev) none(typ string, ms int) {
	d.t.Helper()
	deadline := time.After(time.Duration(ms) * time.Millisecond)
	for {
		select {
		case ev, ok := <-d.got:
			if !ok {
				return
			}
			if str(ev["type"]) == typ {
				d.t.Fatalf("unexpected %s: %v", typ, ev)
			}
		case <-deadline:
			return
		}
	}
}

func (d *dev) closed() bool {
	deadline := time.After(5 * time.Second)
	for {
		select {
		case _, ok := <-d.got:
			if !ok {
				return true
			}
		case <-deadline:
			return false
		}
	}
}

func TestMultiDeviceCallAnsweredElsewhere(t *testing.T) {
	e := setup(t)
	caller := e.device(e.tok[e.a])
	phone := e.device(e.tok[e.b])
	web := e.device(newToken(e.b, "web"))
	time.Sleep(100 * time.Millisecond)

	caller.send(map[string]any{"type": "call_invite", "to": e.b, "video": true, "ref": "r1"})
	id := num(caller.wait("call_ringing")["call_id"])
	// rings on both of b's devices
	if num(phone.wait("call_incoming")["call_id"]) != id || num(web.wait("call_incoming")["call_id"]) != id {
		t.Fatal("call did not ring on every device")
	}
	// the web answers: the caller hears, the phone stops ringing, the web gets no call_taken
	web.send(map[string]any{"type": "call_accept", "call_id": id})
	caller.wait("call_accepted")
	if num(phone.wait("call_taken")["call_id"]) != id {
		t.Fatal("phone not told")
	}
	web.none("call_taken", 200)
	// a late accept or decline from the phone changes nothing
	phone.send(map[string]any{"type": "call_accept", "call_id": id})
	if ev := phone.wait("call_ended"); ev["status"] != "taken" {
		t.Fatalf("late accept: %v", ev)
	}
	caller.none("call_ended", 200)
	phone.send(map[string]any{"type": "call_reject", "call_id": id})
	phone.send(map[string]any{"type": "call_end", "call_id": id})
	caller.none("call_ended", 300)
	if hub.call(id) == nil {
		t.Fatal("the phone ended a call it isn't in")
	}
	// signaling goes only to the device that answered
	caller.send(map[string]any{"type": "call_signal", "call_id": id, "data": map[string]any{"kind": "offer", "sdp": "v=0"}})
	if web.wait("call_signal")["data"].(map[string]any)["kind"] != "offer" {
		t.Fatal("web got no offer")
	}
	phone.none("call_signal", 200)
	web.send(map[string]any{"type": "call_signal", "call_id": id, "data": map[string]any{"kind": "answer", "sdp": "v=0"}})
	caller.wait("call_signal")
	// the phone can't place a new call over the web's call (it would have cut it before 0.9.0)
	phone.send(map[string]any{"type": "call_invite", "to": e.a, "ref": "r2"})
	if f := phone.wait("call_failed"); f["reason"] != "in_call_elsewhere" {
		t.Fatalf("call over a call: %v", f)
	}
	// hang up from the web: everyone hears
	web.send(map[string]any{"type": "call_end", "call_id": id})
	if caller.wait("call_ended")["status"] != "ended" || phone.wait("call_ended")["call_id"] == nil {
		t.Fatal("end not delivered")
	}
}

func TestMultiDeviceDeclineStopsAllRinging(t *testing.T) {
	e := setup(t)
	caller := e.device(e.tok[e.a])
	phone := e.device(e.tok[e.b])
	web := e.device(newToken(e.b, "web"))
	time.Sleep(100 * time.Millisecond)
	caller.send(map[string]any{"type": "call_invite", "to": e.b, "ref": "r1"})
	id := num(caller.wait("call_ringing")["call_id"])
	phone.wait("call_incoming")
	web.wait("call_incoming")
	phone.send(map[string]any{"type": "call_reject", "call_id": id})
	for _, d := range []*dev{caller, web, phone} {
		if ev := d.wait("call_ended"); ev["status"] != "rejected" || num(ev["call_id"]) != id {
			t.Fatalf("decline: %v", ev)
		}
	}
}

func TestReadSyncToOtherDevices(t *testing.T) {
	e := setup(t)
	a := e.device(e.tok[e.a])
	phone := e.device(e.tok[e.b])
	web := e.device(newToken(e.b, "web"))
	time.Sleep(100 * time.Millisecond)
	a.send(map[string]any{"type": "msg_send", "to": e.b, "body": "hi", "ref": "x"})
	id := num(phone.wait("msg_new")["message"].(map[string]any)["id"])
	web.wait("msg_new")
	phone.send(map[string]any{"type": "msg_read", "with": e.a, "up_to": id})
	a.wait("msg_read")
	if ev := web.wait("read_sync"); num(ev["with"]) != e.a || num(ev["up_to"]) != id {
		t.Fatalf("read_sync %v", ev)
	}
	phone.none("read_sync", 200)
}

func TestDevicesListAndSignOutOthers(t *testing.T) {
	e := setup(t)
	web := newToken(e.a, "web · Firefox")
	win := newToken(e.a, "windows")
	winSock := e.device(win)
	phoneSock := e.device(e.tok[e.a])
	time.Sleep(100 * time.Millisecond)
	call := func(tok, method, path, body string) (int, []byte) {
		t.Helper()
		var rd io.Reader
		if body != "" {
			rd = strings.NewReader(body)
		}
		r, _ := http.NewRequest(method, e.srv.URL+path, rd)
		r.Header.Set("Authorization", "Bearer "+tok)
		res, err := http.DefaultClient.Do(r)
		if err != nil {
			t.Fatal(err)
		}
		b, _ := io.ReadAll(res.Body)
		res.Body.Close()
		return res.StatusCode, b
	}
	st, b := call(web, "GET", "/api/devices", "")
	var list []deviceView
	if st != 200 || json.Unmarshal(b, &list) != nil || len(list) != 3 {
		t.Fatalf("devices: %d %s", st, b)
	}
	current, online := 0, 0
	for _, d := range list {
		if len(d.ID) != 16 || strings.Contains(string(b), web) {
			t.Fatal("device ids must not be tokens")
		}
		if d.Current {
			current++
			if d.Device != "web · Firefox" {
				t.Fatalf("current is %q", d.Device)
			}
		}
		if d.Online {
			online++
		}
	}
	if current != 1 || online != 2 {
		t.Fatalf("current %d online %d: %s", current, online, b)
	}
	// b can't see or sign out a's devices
	if st, b := call(e.tok[e.b], "GET", "/api/devices", ""); st != 200 || strings.Contains(string(b), "windows") {
		t.Fatalf("other user's devices: %s", b)
	}
	if st, _ := call(e.tok[e.b], "POST", "/api/devices/signout", `{"id":"`+deviceID(win)+`"}`); st != 404 {
		t.Fatalf("signed out someone else's device: %d", st)
	}
	// sign out one device
	if st, _ := call(web, "POST", "/api/devices/signout", `{"id":"`+deviceID(win)+`"}`); st != 200 {
		t.Fatalf("signout one: %d", st)
	}
	if !winSock.closed() {
		t.Fatal("signed-out device still connected")
	}
	if st, _ := call(win, "GET", "/api/me", ""); st != 401 {
		t.Fatalf("signed-out token still works: %d", st)
	}
	// sign out every other device
	st, b = call(web, "POST", "/api/devices/signout", `{"others":true}`)
	if st != 200 || !strings.Contains(string(b), `"signed_out":1`) {
		t.Fatalf("signout others: %d %s", st, b)
	}
	if !phoneSock.closed() {
		t.Fatal("phone still connected")
	}
	if st, _ := call(e.tok[e.a], "GET", "/api/me", ""); st != 401 {
		t.Fatal("phone token still works")
	}
	if st, _ := call(web, "GET", "/api/me", ""); st != 200 {
		t.Fatal("this device was signed out too")
	}
	// can't sign out the current device this way
	if st, _ := call(web, "POST", "/api/devices/signout", `{"id":"`+deviceID(web)+`"}`); st != 404 {
		t.Fatalf("signed out itself: %d", st)
	}
	// the b user is untouched
	if st, _ := call(e.tok[e.b], "GET", "/api/me", ""); st != 200 {
		t.Fatal("b signed out")
	}
}

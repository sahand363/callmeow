package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"net/http"
	"testing"
)

func (e *testEnv) uploadQuery(uid, to int64, query, mime string, n int) upResult {
	e.t.Helper()
	req, _ := http.NewRequest("POST", fmt.Sprintf("%s/api/files?to=%d&%s", e.srv.URL, to, query), bytes.NewReader(bytes.Repeat([]byte{'v'}, n)))
	req.ContentLength = int64(n)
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

func TestVoiceMessage(t *testing.T) {
	e := setup(t)
	r := e.uploadQuery(e.a, e.b, "kind=voice&name=voice.m4a&duration_ms=4200&ref=v1", "audio/mp4", 2000)
	if r.status != 200 {
		t.Fatalf("voice upload: %d %v", r.status, r.body)
	}
	m := r.body["message"].(map[string]any)
	f, _ := m["file"].(map[string]any)
	if m["kind"] != "voice" || num(f["duration_ms"]) != 4200 || f["mime"] != "audio/mp4" {
		t.Fatalf("unexpected voice message %v", m)
	}
	// the length comes back when the chat is loaded again
	mid, _ := ids(r)
	got := mustMsg(mid)
	if got.File == nil || got.File.DurationMs != 4200 {
		t.Fatalf("reloaded voice lost its length: %+v", got.File)
	}
	// a voice "message" that isn't audio is just a file, and a silly length is capped
	r = e.uploadQuery(e.a, e.b, "kind=voice&name=x.exe&duration_ms=5", "application/octet-stream", 10)
	if r.body["message"].(map[string]any)["kind"] != "file" {
		t.Fatalf("non-audio voice should become a file: %v", r.body)
	}
	r = e.uploadQuery(e.a, e.b, "kind=voice&name=v.ogg&duration_ms=999999999999", "audio/ogg", 10)
	f, _ = r.body["message"].(map[string]any)["file"].(map[string]any)
	if num(f["duration_ms"]) != maxVoiceMs {
		t.Fatalf("duration not capped: %v", f)
	}
}

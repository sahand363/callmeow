package main

import (
	"testing"
	"time"
)

func TestSavedMessages(t *testing.T) {
	e := setup(t)
	_ = updateCfg(func(c *Config) { c.SavedQuotaMB = 1 })
	mb := 700 << 10
	r := e.upload(e.a, e.a, mb, "image/png", false)
	if r.status != 200 {
		t.Fatalf("saved upload: %d %v", r.status, r.body)
	}
	if got := savedUsed(e.a); got != int64(mb) {
		t.Fatalf("saved used %d", got)
	}
	if got := weekUsed(e.a, time.Now()); got != 0 {
		t.Fatalf("saved files must not count against the weekly quota: %d", got)
	}
	if r := e.upload(e.a, e.a, mb, "image/png", false); r.status != 413 || r.body["error"] != "quota_exceeded" {
		t.Fatalf("over saved space: %d %v", r.status, r.body)
	}
	// the weekly quota for friends is untouched
	if r := e.upload(e.a, e.b, mb, "image/png", false); r.status != 200 {
		t.Fatalf("friend upload: %d", r.status)
	}
	// only the owner can read it
	_, fid := ids(r)
	if st, _ := e.download(e.b, fid, ""); st != 403 {
		t.Fatalf("other user got %d", st)
	}
	// saved files never expire with the retention period
	_, _ = db.Exec(`UPDATE files SET created_at=0`)
	expireFiles(time.Now())
	if got := savedUsed(e.a); got != int64(mb) {
		t.Fatalf("saved file expired")
	}
	// deleting frees the space
	mid, _ := ids(r)
	deleteMessage(e.a, mid)
	if got := savedUsed(e.a); got != 0 {
		t.Fatalf("after delete %d", got)
	}
}

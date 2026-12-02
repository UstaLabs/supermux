package main

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/json"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"go.mau.fi/whatsmeow/store/sqlstore"
	waLog "go.mau.fi/whatsmeow/util/log"
)


func TestServeAnswersEveryRequestByID(t *testing.T) {
	ctx := context.Background()
	db, _ := sql.Open("sqlite", "file:"+filepath.Join(t.TempDir(), "s.db")+"?_pragma=foreign_keys(1)")
	c := sqlstore.NewWithDB(db, "sqlite", waLog.Noop)
	if err := c.Upgrade(ctx); err != nil {
		t.Fatal(err)
	}
	var out bytes.Buffer
	w := newWire(&out)
	s := newSidecar(ctx, w, c, waLog.Noop)
	in := strings.NewReader(`{"id":1,"op":"hello"}
not json
{"id":2,"op":"nope"}
{"id":3,"op":"send","account":"15550000001@s.whatsapp.net","chat":"x","text":"hi"}
{"id":4,"op":"login.start","login_id":"l1","method":"phone","phone":"12"}
`)
	s.serve(ctx, in)
	time.Sleep(200 * time.Millisecond) // handlers run on goroutines
	w.mu.Lock()
	lines := strings.Split(strings.TrimSpace(out.String()), "\n")
	w.mu.Unlock()
	got := map[int64]Response{}
	for _, l := range lines {
		var r Response
		if err := json.Unmarshal([]byte(l), &r); err != nil {
			t.Fatalf("stdout carried a non-JSON line: %q", l)
		}
		got[r.ID] = r
	}
	if r := got[1]; !r.OK {
		t.Fatalf("hello: %+v", r)
	}
	if r := got[0]; r.OK || r.Error.Code != ErrBadRequest {
		t.Fatalf("bad line: %+v", r)
	}
	if r := got[2]; r.OK || r.Error.Code != ErrUnknownOp {
		t.Fatalf("unknown op: %+v", r)
	}
	if r := got[3]; r.OK || r.Error.Code != ErrNoAccount {
		t.Fatalf("send without account: %+v", r)
	}
	if r := got[4]; r.OK || r.Error.Code != ErrBadRequest {
		t.Fatalf("short phone: %+v", r)
	}
}

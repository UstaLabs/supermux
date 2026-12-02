package main

import (
	"bytes"
	"context"
	"encoding/json"
	"path/filepath"
	"strings"
	"testing"
	"time"

	waLog "go.mau.fi/whatsmeow/util/log"
)

func TestServeAnswersEveryRequestByID(t *testing.T) {
	ctx := context.Background()
	var out bytes.Buffer
	w := newWire(&out)
	s := newSidecar(ctx, w, waLog.Noop)
	store := filepath.Join(t.TempDir(), "session.db")
	in := strings.NewReader(`{"id":"1","op":"hello","params":{"protocol":1}}
not json
{"id":"2","op":"nope","params":{}}
{"id":"3","op":"send","params":{"account":"a_x","chat":"x","text":"hi"}}
{"id":"4","op":"open","params":{"account":"a_new","store":"` + store + `"}}
{"id":"5","op":"hello","params":{"protocol":2}}
{"id":"6","op":"ping"}
{"id":"7","op":"open","params":{"account":"a_adopt","store":"` + store + `","device_jid":"auto"}}
`)
	s.serve(ctx, in)
	time.Sleep(300 * time.Millisecond) // handlers run on goroutines
	w.mu.Lock()
	lines := strings.Split(strings.TrimSpace(out.String()), "\n")
	w.mu.Unlock()
	got := map[string]Reply{}
	for _, l := range lines {
		var r Reply
		if err := json.Unmarshal([]byte(l), &r); err != nil {
			t.Fatalf("stdout carried a non-JSON line: %q", l)
		}
		got[r.ID] = r
	}
	if len(got) != 7 {
		t.Fatalf("want 7 replies (the bad line gets none), got %d: %v", len(got), lines)
	}
	if r := got["1"]; !r.OK {
		t.Fatalf("hello: %+v", r)
	}
	if r := got["2"]; r.OK || r.Error.Code != ErrUnsupported {
		t.Fatalf("unknown op: %+v", r)
	}
	if r := got["3"]; r.OK || r.Error.Code != ErrNotFound {
		t.Fatalf("send to an account never opened: %+v", r)
	}
	if r := got["4"]; !r.OK || r.Result.(map[string]any)["linked"] != false {
		t.Fatalf("open new: %+v", r)
	}
	if r := got["5"]; r.OK || r.Error.Code != ErrUnsupported {
		t.Fatalf("protocol mismatch must be refused: %+v", r)
	}
	if r := got["6"]; !r.OK {
		t.Fatalf("ping: %+v", r)
	}
	if r := got["7"]; !r.OK || r.Result.(map[string]any)["linked"] != false {
		t.Fatalf("auto on an empty store gives a fresh, unlinked device: %+v", r)
	}
}

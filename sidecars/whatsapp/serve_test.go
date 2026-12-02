package main

import (
	"bytes"

	"go.mau.fi/whatsmeow/store"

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
	// handlers run on goroutines and opening a store takes a while (much longer under -race): wait for all 7
	var lines []string
	for deadline := time.Now().Add(10 * time.Second); time.Now().Before(deadline); time.Sleep(20 * time.Millisecond) {
		w.mu.Lock()
		lines = strings.Split(strings.TrimSpace(out.String()), "\n")
		w.mu.Unlock()
		if len(lines) >= 7 {
			break
		}
	}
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

// Two opens of the same account arriving together (the core opening on create while a restart re-opens) must
// end with ONE account on ONE device, not a second, unlinked device replacing the first.
func TestConcurrentOpensOfOneAccountAgree(t *testing.T) {
	ctx := context.Background()
	var out bytes.Buffer
	s := newSidecar(ctx, newWire(&out), waLog.Noop)
	store := filepath.Join(t.TempDir(), "session.db")
	p := &Params{Account: "a_1", Store: store, DeviceJID: "auto"}
	done := make(chan *store_dev, 8)
	for i := 0; i < 8; i++ {
		go func() {
			_, err := s.open(ctx, p)
			if err != nil {
				t.Error(err)
			}
			a, _ := s.account("a_1")
			_, d := a.client()
			done <- &store_dev{d: d}
		}()
	}
	var first *store_dev
	for i := 0; i < 8; i++ {
		d := <-done
		if first == nil {
			first = d
		}
	}
	a, _ := s.account("a_1")
	_, d := a.client()
	if d != first.d {
		// every open must have returned the account the first one created
		t.Fatal("a later open replaced the account's device")
	}
}

type store_dev struct{ d *store.Device }

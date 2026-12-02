// supermux-wa: the WhatsApp (linked number) sidecar for supermux Channels.
//
// It runs whatsmeow (the Go library behind mautrix-whatsapp and GOWA) for one or more linked numbers and
// talks to the broker over its own stdin/stdout only: JSON lines, see protocol.go. It opens no port.
// The broker starts it, owns its life (stdin closing means exit), and decides everything: which chats are
// rooms, who may wake an Agent, what may be sent. The sidecar only reads, sends, edits, deletes and reacts.
//
// Privacy: the session store keeps what the protocol needs (keys, sessions, the LID map) and nothing
// else. Contact names and chat settings go to no-op stores, history sync is never downloaded, and message
// content is never logged.
package main

import (
	"bufio"
	"context"
	"database/sql"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"os"
	"os/signal"
	"path/filepath"
	"runtime"
	"runtime/debug"
	"strings"
	"syscall"
	"time"

	"go.mau.fi/whatsmeow/store"
	"go.mau.fi/whatsmeow/store/sqlstore"
	waLog "go.mau.fi/whatsmeow/util/log"
	_ "modernc.org/sqlite"
)

// SidecarVersion is stamped at build time (-ldflags "-X main.SidecarVersion=…").
var SidecarVersion = "dev"

func main() {
	dbPath := flag.String("db", "", "path of the whatsmeow session store (SQLite); created when missing")
	logLevel := flag.String("log", "WARN", "whatsmeow log level on stderr: DEBUG, INFO, WARN, ERROR or NONE")
	noVersionCheck := flag.Bool("no-version-check", false, "do not fetch the current WhatsApp Web version at start (tests)")
	printVersion := flag.Bool("version", false, "print the version as JSON and exit")
	flag.Parse()

	if *printVersion {
		b, _ := json.Marshal(versionInfo())
		fmt.Println(string(b))
		return
	}
	if *dbPath == "" {
		fmt.Fprintln(os.Stderr, "supermux-wa: -db is required")
		os.Exit(2)
	}
	setPrivateUmask()

	var log waLog.Logger = waLog.Noop
	if lvl := strings.ToUpper(*logLevel); lvl != "NONE" {
		log = newStderrLogger("wa", lvl)
	}

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	if err := os.MkdirAll(filepath.Dir(*dbPath), 0o700); err != nil {
		fatal("cannot create the store directory: %v", err)
	}
	db, err := sql.Open("sqlite", "file:"+*dbPath+"?_pragma=foreign_keys(1)&_pragma=busy_timeout(10000)&_pragma=journal_mode(WAL)&_pragma=synchronous(NORMAL)")
	if err != nil {
		fatal("cannot open the session store: %v", err)
	}
	db.SetMaxOpenConns(1) // one writer; whatsmeow serialises its own work and SQLite prefers it
	container := sqlstore.NewWithDB(db, "sqlite", log.Sub("store"))
	if err := container.Upgrade(ctx); err != nil {
		fatal("cannot prepare the session store: %v", err)
	}
	for _, f := range []string{*dbPath, *dbPath + "-wal", *dbPath + "-shm"} {
		_ = os.Chmod(f, 0o600)
	}

	s := newSidecar(ctx, newWire(os.Stdout), container, log)
	if !*noVersionCheck {
		s.refreshWAVersion(ctx, 8*time.Second)
	}
	if err := s.loadAccounts(ctx); err != nil {
		fatal("cannot read the session store: %v", err)
	}
	go s.keeper(ctx)

	sig := make(chan os.Signal, 1)
	signal.Notify(sig, os.Interrupt, syscall.SIGTERM)
	go func() {
		<-sig
		s.shutdown()
		os.Exit(0)
	}()

	s.w.event("ready", map[string]any{"protocol": ProtocolVersion, "version": versionInfo()})
	s.serve(ctx, os.Stdin)
	// stdin closed: the broker is gone, so are we
	s.shutdown()
}

func fatal(format string, a ...any) {
	fmt.Fprintf(os.Stderr, "supermux-wa: "+format+"\n", a...)
	os.Exit(1)
}

// serve reads requests until stdin closes. Each request runs on its own goroutine, so a slow upload never
// holds up a reaction; responses carry the request id.
func (s *sidecar) serve(ctx context.Context, r io.Reader) {
	sc := bufio.NewScanner(r)
	sc.Buffer(make([]byte, 64*1024), 16*1024*1024)
	for sc.Scan() {
		line := sc.Bytes()
		if len(strings.TrimSpace(string(line))) == 0 {
			continue
		}
		var req Request
		if err := json.Unmarshal(line, &req); err != nil {
			s.w.write(Response{ID: 0, OK: false, Error: &ErrorBody{Code: ErrBadRequest, Message: "not JSON: " + err.Error()}})
			continue
		}
		go func(req Request) {
			res, err := s.handle(ctx, &req)
			if err != nil {
				code, msg := ErrInternal, err.Error()
				if oe, ok := err.(*opError); ok {
					code, msg = oe.code, oe.msg
				}
				s.w.write(Response{ID: req.ID, OK: false, Error: &ErrorBody{Code: code, Message: msg}})
				return
			}
			s.w.write(Response{ID: req.ID, OK: true, Result: res})
		}(req)
	}
}

type engineVersion struct {
	Sidecar     string `json:"sidecar"`
	Whatsmeow   string `json:"whatsmeow"`
	WhatsmeowAt string `json:"whatsmeow_at,omitempty"` // commit time of the pinned whatsmeow
	WAWeb       string `json:"wa_web"`                 // the WhatsApp Web version this client announces
	Go          string `json:"go"`
	OS          string `json:"os"`
}

func versionInfo() engineVersion {
	v := engineVersion{Sidecar: SidecarVersion, Go: runtime.Version(), OS: runtime.GOOS + "/" + runtime.GOARCH, WAWeb: store.GetWAVersion().String()}
	if bi, ok := debug.ReadBuildInfo(); ok {
		for _, d := range bi.Deps {
			if d.Path == "go.mau.fi/whatsmeow" {
				v.Whatsmeow = d.Version
				if t, ok := pseudoVersionTime(d.Version); ok {
					v.WhatsmeowAt = t.Format(time.RFC3339)
				}
			}
		}
	}
	return v
}

// pseudoVersionTime reads the commit time out of a Go pseudo-version (v0.0.0-20261130232652-189ca997a8a8).
func pseudoVersionTime(v string) (time.Time, bool) {
	parts := strings.Split(v, "-")
	if len(parts) < 3 {
		return time.Time{}, false
	}
	ts := parts[len(parts)-2]
	if i := strings.LastIndex(ts, "."); i >= 0 {
		ts = ts[i+1:]
	}
	t, err := time.Parse("20060102150405", ts)
	return t, err == nil
}

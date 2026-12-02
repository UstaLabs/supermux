package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"mime"
	"os"
	"path/filepath"
	"runtime"
	"sort"
	"strings"
	"sync"
	"time"

	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/store"
	"go.mau.fi/whatsmeow/store/sqlstore"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
	waLog "go.mau.fi/whatsmeow/util/log"
)

const (
	keeperEvery       = 5 * time.Minute
	versionCheckEvery = 12 * time.Hour
	offlineAlertAfter = 24 * time.Hour // a wanted account offline this long is reported (WhatsApp unlinks at 14 days)
	engineStaleAfter  = 60 * 24 * time.Hour
	remembered        = 4096 // recent messages per account kept in memory (sender + text), for quotes, reactions, receipts
	qrLoginLimit      = 5 * time.Minute
	phoneLoginLimit   = 15 * time.Minute
	// editWindow is what the connector advertises (connector capabilities: 900 s). whatsmeow allows 20 minutes;
	// we stay inside the shorter one the UI promises.
	editWindow = 15 * time.Minute
	maxUpload  = 100 << 20
)

type storeEntry struct {
	c      *sqlstore.Container
	priv   *privateContainer
	recent *recentChats
}

type sidecar struct {
	ctx context.Context
	w   *wire
	log waLog.Logger

	openMu   sync.Mutex // open/close run one at a time: two opens of one account must not both pick a device
	mu       sync.Mutex
	stores   map[string]*storeEntry
	accounts map[string]*account // by broker account id

	verMu          sync.Mutex
	waVersionState string // builtin | current | refreshed | check_failed
}

type account struct {
	s     *sidecar
	id    string // broker account id
	store string
	st    *storeEntry

	mu            sync.Mutex
	cli           *whatsmeow.Client
	dev           *store.Device
	status        string
	detail        string
	wanted        bool
	lastConnected time.Time
	offlineSince  time.Time
	reportedLong  time.Time
	login         context.CancelFunc
	loginGen      int  // bumped by every login start; a superseded attempt says nothing
	closed        bool // closed by the broker: nothing more is reported for it
	sent          map[string]sentMsg // our own sends: retry receipts and the edit window
	recent        map[string]seen    // others' recent messages: quote / react / receipt targets
	order         []string
	groupNames    map[types.JID]string
	ownIdentity   bool                 // the owner's own number: no chat list on disk (see recentchats.go)
	memRecent     map[string]recentRow // the chat list for an own-identity account, this run only
	groupsAt      time.Time         // when groups was fetched; the picker polls, WhatsApp is asked at most once a minute
	groups        []*types.GroupInfo
}

type sentMsg struct {
	msg  *waE2E.Message
	chat types.JID
	at   time.Time
}

func newSidecar(ctx context.Context, w *wire, log waLog.Logger) *sidecar {
	store.SetOSInfo("supermux", [3]uint32{1, 0, 0})
	store.DeviceProps.PlatformType = waCompanionPlatform()
	return &sidecar{ctx: ctx, w: w, log: log, stores: map[string]*storeEntry{}, accounts: map[string]*account{}, waVersionState: "builtin"}
}

func (s *sidecar) openStore(ctx context.Context, path string) (*storeEntry, error) {
	if !filepath.IsAbs(path) {
		return nil, fail(ErrService, "store must be an absolute path")
	}
	path = filepath.Clean(path)
	s.mu.Lock()
	defer s.mu.Unlock()
	if e, ok := s.stores[path]; ok {
		return e, nil
	}
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return nil, fail(ErrService, "cannot create the store directory: "+err.Error())
	}
	db, err := sql.Open("sqlite", "file:"+path+"?_pragma=foreign_keys(1)&_pragma=busy_timeout(10000)&_pragma=journal_mode(WAL)&_pragma=synchronous(NORMAL)")
	if err != nil {
		return nil, fail(ErrService, "cannot open the session store: "+err.Error())
	}
	db.SetMaxOpenConns(1)
	c := sqlstore.NewWithDB(db, "sqlite", s.log.Sub("store"))
	if err := c.Upgrade(ctx); err != nil {
		_ = db.Close()
		return nil, fail(ErrService, "cannot prepare the session store: "+err.Error())
	}
	for _, f := range []string{path, path + "-wal", path + "-shm"} {
		_ = os.Chmod(f, 0o600)
	}
	rc, err := newRecentChats(ctx, db)
	if err != nil {
		_ = db.Close()
		return nil, fail(ErrService, "cannot prepare the chat list: "+err.Error())
	}
	e := &storeEntry{c: c, priv: &privateContainer{inner: c}, recent: rc}
	s.stores[path] = e
	return e, nil
}

func (s *sidecar) account(id string) (*account, error) {
	if id == "" {
		return nil, fail(ErrNotFound, "account is required")
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if a, ok := s.accounts[id]; ok {
		return a, nil
	}
	return nil, fail(ErrNotFound, "this account is not open in the sidecar")
}

// ---- open / close -------------------------------------------------------------------------------------------

func (s *sidecar) open(ctx context.Context, p *Params) (any, error) {
	if p.Account == "" || p.Store == "" {
		return nil, fail(ErrService, "account and store are required")
	}
	s.openMu.Lock()
	defer s.openMu.Unlock()
	own := p.OwnIdentity == nil || *p.OwnIdentity
	s.mu.Lock()
	if a, ok := s.accounts[p.Account]; ok {
		s.mu.Unlock()
		a.setOwnIdentity(own) // the owner may have changed "Mine / A spare" since
		res := map[string]any{"linked": a.linked()}
		if a.linked() {
			res["device_jid"] = a.dev.ID.String()
			a.mu.Lock()
			a.wanted = true
			a.mu.Unlock()
			go a.reconnectIfWanted()
		}
		return res, nil // idempotent
	}
	s.mu.Unlock()
	st, err := s.openStore(ctx, p.Store)
	if err != nil {
		return nil, err
	}
	dev, err := s.pickDevice(ctx, st, p.Store, p.DeviceJID)
	if err != nil {
		return nil, err
	}
	a := &account{s: s, id: p.Account, store: filepath.Clean(p.Store), st: st, status: "connecting", ownIdentity: own}
	a.reset()
	a.attach(dev)
	s.mu.Lock()
	s.accounts[p.Account] = a
	s.mu.Unlock()
	if !a.linked() {
		return map[string]any{"linked": false}, nil
	}
	if own {
		a.st.recent.forget(dev.ID.String()) // a list kept while it was "A spare" does not outlive becoming "Mine"
	}
	a.mu.Lock()
	a.wanted = true
	a.mu.Unlock()
	a.setStatus("connecting", "")
	go a.reconnectIfWanted()
	return map[string]any{"linked": true, "device_jid": dev.ID.String()}, nil
}

// pickDevice finds the device an account names. "" means a new, unlinked device. "auto" takes the store's only
// device that no open account uses, or a fresh one when there is none: with one store per account that is
// simply "this account's device", and it is also how an existing linked session is adopted without a re-scan.
func (s *sidecar) pickDevice(ctx context.Context, st *storeEntry, storePath, want string) (*store.Device, error) {
	if want == "" {
		return st.c.NewDevice(), nil
	}
	devs, err := st.c.GetAllDevices(ctx)
	if err != nil {
		return nil, fail(ErrService, "cannot read the session store: "+err.Error())
	}
	inUse := map[string]bool{}
	s.mu.Lock()
	for _, a := range s.accounts {
		if a.store == filepath.Clean(storePath) && a.linked() {
			inUse[a.dev.ID.String()] = true
		}
	}
	s.mu.Unlock()
	if want == "auto" {
		var free []*store.Device
		for _, d := range devs {
			if !inUse[d.ID.String()] {
				free = append(free, d)
			}
		}
		switch len(free) {
		case 1:
			return free[0], nil
		case 0:
			return st.c.NewDevice(), nil // nothing linked here yet: a fresh device, ready for login
		default:
			return nil, fail(ErrService, fmt.Sprintf("the store has %d unclaimed devices; name one with device_jid", len(free)))
		}
	}
	wj, err := types.ParseJID(want)
	if err != nil {
		return nil, fail(ErrService, "bad device_jid")
	}
	for _, d := range devs {
		if d.ID.User == wj.User && (wj.Device == 0 || d.ID.Device == wj.Device) {
			if inUse[d.ID.String()] {
				return nil, fail(ErrService, "that device is already open for another account")
			}
			return d, nil
		}
	}
	// the device is gone: WhatsApp logged it out and whatsmeow deleted it
	return nil, fail(ErrLoggedOut, "this device is no longer linked; link the number again")
}

func (s *sidecar) close(ctx context.Context, p *Params) (any, error) {
	s.openMu.Lock()
	defer s.openMu.Unlock()
	a, err := s.account(p.Account)
	if err != nil {
		if p.Forget {
			return map[string]any{}, nil // nothing to forget
		}
		return nil, err
	}
	a.mu.Lock()
	a.wanted = false
	a.closed = true
	if a.login != nil {
		a.login()
	}
	cli, dev := a.cli, a.dev
	a.mu.Unlock()
	if p.Forget && dev.ID != nil {
		a.st.recent.forget(dev.ID.String())
		if cli.IsConnected() && cli.IsLoggedIn() {
			if err := cli.Logout(ctx); err != nil {
				s.log.Warnf("logout on forget failed, deleting the device locally: %v", err)
				_ = dev.Delete(ctx)
			}
		} else {
			_ = dev.Delete(ctx)
		}
	}
	cli.Disconnect()
	s.mu.Lock()
	delete(s.accounts, p.Account)
	s.mu.Unlock()
	return map[string]any{}, nil
}

// ---- the account ----------------------------------------------------------------------------------------------

func (a *account) reset() {
	a.memRecent = map[string]recentRow{}
	a.sent = map[string]sentMsg{}
	a.recent = map[string]seen{}
	a.order = nil
	a.groupNames = map[types.JID]string{}
}

func (a *account) linked() bool {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.dev != nil && a.dev.ID != nil
}

// attach builds the whatsmeow client for a device (linked or not). Called with the account not yet shared, or
// under a fresh login.
func (a *account) attach(dev *store.Device) {
	applyPrivacy(dev, a.st.priv)
	cli := whatsmeow.NewClient(dev, a.s.log.Sub("client"))
	cli.EnableAutoReconnect = true
	cli.ManualHistorySyncDownload = true // acknowledge history sync, never download it: nothing older than a room is read
	cli.GetMessageForRetry = func(_, _ types.JID, id types.MessageID) *waE2E.Message {
		a.mu.Lock()
		defer a.mu.Unlock()
		if m, ok := a.sent[id]; ok {
			return m.msg
		}
		return nil
	}
	cli.AddEventHandler(a.onEvent)
	a.mu.Lock()
	a.cli, a.dev = cli, dev
	a.mu.Unlock()
}

func (a *account) client() (*whatsmeow.Client, *store.Device) {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.cli, a.dev
}

// setStatus reports AccountStatus (connecting | connected | reconnecting | logged_out | error) on change.
func (a *account) setStatus(status, detail string) {
	a.mu.Lock()
	changed := (a.status != status || a.detail != detail) && !a.closed
	a.status, a.detail = status, detail
	now := time.Now()
	if status == "connected" {
		a.lastConnected = now
		a.offlineSince = time.Time{}
	} else if a.offlineSince.IsZero() {
		a.offlineSince = now
	}
	a.mu.Unlock()
	if changed {
		data := map[string]any{"account": a.id, "status": status}
		if detail != "" {
			data["detail"] = detail
		}
		a.s.w.event("status", data)
	}
}

func (a *account) ident() identity {
	_, dev := a.client()
	id := identity{account: a.id}
	if dev.ID != nil {
		id.pn = dev.ID.ToNonAD()
	}
	if !dev.LID.IsEmpty() {
		id.lid = dev.LID.ToNonAD()
	}
	if dev.LIDs != nil {
		lids := dev.LIDs
		id.toPN = func(j types.JID) (types.JID, bool) {
			ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
			defer cancel()
			pn, err := lids.GetPNForLID(ctx, j)
			return pn, err == nil && !pn.IsEmpty()
		}
	}
	return id
}

func (a *account) groupName(j types.JID) string {
	a.mu.Lock()
	n, ok := a.groupNames[j]
	cli := a.cli
	a.mu.Unlock()
	if ok {
		return n
	}
	ctx, cancel := context.WithTimeout(a.s.ctx, 5*time.Second)
	defer cancel()
	if gi, err := cli.GetGroupInfo(ctx, j); err == nil {
		n = gi.Name
		a.mu.Lock()
		a.groupNames[j] = n
		a.mu.Unlock()
	}
	return n
}

func (a *account) remember(id string, sm *sentMsg, sn *seen) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if sm != nil {
		a.sent[id] = *sm
	}
	if sn != nil {
		a.recent[id] = *sn
	}
	a.order = append(a.order, id)
	for len(a.order) > remembered {
		old := a.order[0]
		a.order = a.order[1:]
		delete(a.sent, old)
		delete(a.recent, old)
	}
}

// senderOf names who sent a message: us for our own sends, else what we saw. ok = false when unknown.
func (a *account) senderOf(extID string) (types.JID, string, bool) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if _, mine := a.sent[extID]; mine && a.dev.ID != nil {
		return a.dev.ID.ToNonAD(), "", true
	}
	if r, ok := a.recent[extID]; ok {
		return r.sender, r.text, true
	}
	return types.EmptyJID, "", false
}

func (a *account) onEvent(evt any) {
	switch v := evt.(type) {
	case *events.Message:
		if !a.linked() {
			return
		}
		if hn := v.Message.GetProtocolMessage().GetHistorySyncNotification(); hn != nil {
			if v.Info.IsFromMe && wantedHistory(hn.GetSyncType()) && !a.isOwn() {
				go a.takeHistory(hn)
			}
			return
		}
		ev, sn := convertMessage(a.ident(), v, a.groupName)
		if ev == nil {
			return
		}
		if sn != nil {
			a.remember(v.Info.ID, nil, sn)
		}
		if m, ok := ev.data.(*EvMessage); ok {
			a.touchChat(m)
		}
		a.s.w.event(ev.name, ev.data)
	case *events.Connected:
		_, dev := a.client()
		applyPrivacy(dev, a.st.priv)
		a.setStatus("connected", "")
	case *events.Disconnected:
		a.mu.Lock()
		wanted := a.wanted
		a.mu.Unlock()
		if wanted {
			a.setStatus("reconnecting", "connection lost")
		}
	case *events.KeepAliveTimeout:
		a.s.log.Warnf("keepalive timeout (%d)", v.ErrorCount)
	case *events.LoggedOut:
		a.mu.Lock()
		a.wanted = false
		a.mu.Unlock()
		a.st.recent.forget(a.deviceKey())
		a.setStatus("logged_out", "WhatsApp logged this device out ("+v.Reason.String()+"); link the number again")
	case *events.ClientOutdated:
		// 405. The usual cause is a stale WhatsApp Web version, which we refresh and retry; if it persists the
		// engine itself needs an update. Either way the owner hears about it now, not in two weeks.
		a.setStatus("error", "client_outdated: WhatsApp refused this client as out of date (405); refreshing the WhatsApp Web version and retrying. If it persists, supermux needs an update.")
		go func() {
			a.s.refreshWAVersion(a.s.ctx, 15*time.Second)
			select {
			case <-a.s.ctx.Done():
				return
			case <-time.After(time.Minute):
			}
			a.reconnectIfWanted()
		}()
	case *events.TemporaryBan:
		a.setStatus("error", "temporary_ban: "+v.String())
	case *events.StreamReplaced:
		a.mu.Lock()
		a.wanted = false
		a.mu.Unlock()
		a.setStatus("error", "stream_replaced: another program connected with this same WhatsApp session, so this one stopped. Only one may run.")
	case *events.ConnectFailure:
		a.setStatus("reconnecting", fmt.Sprintf("connect failed: %d %s", int(v.Reason), v.Message))
	}
}

func (a *account) reconnectIfWanted() {
	a.mu.Lock()
	wanted, cli, linked := a.wanted, a.cli, a.dev != nil && a.dev.ID != nil
	a.mu.Unlock()
	if !wanted || !linked || cli.IsConnected() {
		return
	}
	if err := cli.Connect(); err != nil && !errors.Is(err, whatsmeow.ErrAlreadyConnected) {
		a.setStatus("reconnecting", "cannot reach WhatsApp: "+err.Error())
	}
}

// keeper keeps wanted accounts connected (a linked device idle for 14 days is logged out by WhatsApp),
// re-checks the WhatsApp Web version twice a day, and re-reports an account that has been offline for a day
// so a dead link is noticed in hours, not weeks.
func (s *sidecar) keeper(ctx context.Context) {
	t := time.NewTicker(keeperEvery)
	defer t.Stop()
	lastCheck := time.Now()
	for {
		select {
		case <-ctx.Done():
			return
		case <-t.C:
		}
		if time.Since(lastCheck) > versionCheckEvery {
			lastCheck = time.Now()
			s.refreshWAVersion(ctx, 15*time.Second)
		}
		s.mu.Lock()
		accts := make([]*account, 0, len(s.accounts))
		for _, a := range s.accounts {
			accts = append(accts, a)
		}
		s.mu.Unlock()
		for _, a := range accts {
			a.reconnectIfWanted()
			a.mu.Lock()
			long := a.wanted && a.status != "connected" && !a.offlineSince.IsZero() &&
				time.Since(a.offlineSince) > offlineAlertAfter && time.Since(a.reportedLong) > offlineAlertAfter
			since, status := a.offlineSince, a.status
			if long {
				a.reportedLong = time.Now()
			}
			a.mu.Unlock()
			if long {
				if status == "reconnecting" || status == "connecting" {
					status = "error"
				}
				a.setStatus(status, "offline_long: not connected since "+since.UTC().Format(time.RFC3339)+"; WhatsApp unlinks a device after 14 days offline")
			}
		}
	}
}

// refreshWAVersion asks web.whatsapp.com which client version it serves today and announces that one. A
// pinned version drifting behind is what gets a client refused with 405.
func (s *sidecar) refreshWAVersion(ctx context.Context, timeout time.Duration) {
	c, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	latest, err := whatsmeow.GetLatestVersion(c, nil)
	s.verMu.Lock()
	defer s.verMu.Unlock()
	if err != nil {
		s.log.Warnf("could not fetch the current WhatsApp Web version: %v", err)
		if s.waVersionState == "builtin" {
			s.waVersionState = "check_failed"
		}
		return
	}
	cur := store.GetWAVersion()
	if !cur.LessThan(*latest) {
		if s.waVersionState != "refreshed" {
			s.waVersionState = "current"
		}
		return
	}
	store.SetWAVersion(*latest)
	s.waVersionState = "refreshed"
	s.log.Infof("WhatsApp Web version %s -> %s", cur, latest)
}

func (s *sidecar) health() map[string]any {
	v := versionInfo()
	s.verMu.Lock()
	st := s.waVersionState
	s.verMu.Unlock()
	h := map[string]any{"wa_web": store.GetWAVersion().String(), "wa_web_state": st, "whatsmeow_at": v.WhatsmeowAt}
	if t, err := time.Parse(time.RFC3339, v.WhatsmeowAt); err == nil {
		days := int(time.Since(t).Hours() / 24)
		h["engine_age_days"] = days
		if time.Since(t) > engineStaleAfter {
			h["engine_stale"] = true
		}
	}
	return h
}

// ---- dispatch -------------------------------------------------------------------------------------------------

func (s *sidecar) handle(ctx context.Context, r *Request) (any, error) {
	var p Params
	if len(r.Params) > 0 && string(r.Params) != "null" {
		if err := json.Unmarshal(r.Params, &p); err != nil {
			return nil, fail(ErrService, "bad params: "+err.Error())
		}
	}
	switch r.Op {
	case "hello":
		if p.Protocol != 0 && p.Protocol != ProtocolVersion {
			return nil, fail(ErrUnsupported, fmt.Sprintf("protocol %d requested; this sidecar speaks %d", p.Protocol, ProtocolVersion))
		}
		v := versionInfo()
		res := map[string]any{"protocol": ProtocolVersion, "sidecar": v.Sidecar, "whatsmeow": v.Whatsmeow, "go": v.Go, "os": v.OS}
		for k, x := range s.health() {
			res[k] = x
		}
		return res, nil
	case "ping":
		res := map[string]any{"now": iso(time.Now())}
		for k, x := range s.health() {
			res[k] = x
		}
		return res, nil
	case "open":
		return s.open(ctx, &p)
	case "close":
		return s.close(ctx, &p)
	case "login":
		return s.loginStart(&p)
	case "chats":
		return s.chats(ctx, &p)
	case "send":
		return s.send(ctx, &p)
	case "edit":
		return s.edit(ctx, &p)
	case "revoke":
		return s.revoke(ctx, &p)
	case "react":
		return s.react(ctx, &p)
	case "mark_read":
		return s.markRead(ctx, &p)
	case "media":
		return s.media(ctx, &p)
	}
	return nil, fail(ErrUnsupported, "unknown op: "+r.Op)
}

func (s *sidecar) shutdown() {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, a := range s.accounts {
		a.mu.Lock()
		if a.login != nil {
			a.login()
		}
		cli := a.cli
		a.mu.Unlock()
		cli.Disconnect()
	}
}

// ---- login ----------------------------------------------------------------------------------------------------

func maskJID(j types.JID) string {
	u := j.User
	if len(u) <= 6 {
		return "+" + strings.Repeat("·", len(u))
	}
	return "+" + u[:4] + " ··· " + u[len(u)-2:]
}

func (s *sidecar) loginStart(p *Params) (any, error) {
	a, err := s.account(p.Account)
	if err != nil {
		return nil, err
	}
	phone := ""
	limit := qrLoginLimit
	switch p.Method {
	case "", "qr":
	case "phone":
		phone = strings.Map(func(c rune) rune {
			if c >= '0' && c <= '9' {
				return c
			}
			return -1
		}, p.Phone)
		if len(phone) < 7 {
			return nil, fail(ErrService, "phone must be the full international number")
		}
		limit = phoneLoginLimit
	default:
		return nil, fail(ErrUnsupported, "method must be qr or phone")
	}
	a.mu.Lock()
	a.loginGen++ // first: the attempt cancelled below must already know it was superseded
	gen := a.loginGen
	if a.login != nil {
		a.login() // restart: the old attempt ends quietly, a fresh one begins
	}
	old := a.cli
	a.wanted = false
	a.mu.Unlock()
	old.Disconnect()
	// a fresh, unlinked device every time: a half-finished pairing never leaks into the next one
	a.reset()
	a.attach(a.st.c.NewDevice())
	ctx, cancel := context.WithTimeout(s.ctx, limit)
	a.mu.Lock()
	a.login = cancel
	a.mu.Unlock()
	a.setStatus("connecting", "")
	go a.runLogin(ctx, cancel, phone, gen)
	return map[string]any{}, nil
}

// current is false once this login attempt was superseded by a newer one or the account was closed: such an
// attempt ends quietly, so the broker never hears "logged out" for an account it just closed or re-linked.
func (a *account) current(gen int) bool {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.loginGen == gen && !a.closed
}

func (a *account) runLogin(ctx context.Context, cancel context.CancelFunc, phone string, gen int) {
	defer cancel()
	cli, dev := a.client()
	paired := make(chan struct{}, 1)
	cli.AddEventHandler(func(evt any) {
		if _, ok := evt.(*events.PairSuccess); ok {
			applyPrivacy(dev, a.st.priv) // privateContainer already did this inside Save; kept as a second guard
			select {
			case paired <- struct{}{}:
			default:
			}
		}
	})
	loginEvent := func(data map[string]any) {
		if !a.current(gen) {
			return
		}
		data["account"] = a.id
		a.s.w.event("login", data)
	}
	failed := func(msg string) {
		cli.Disconnect()
		if !a.current(gen) {
			return
		}
		loginEvent(map[string]any{"step": "failed", "error": msg})
		a.setStatus("logged_out", msg)
	}
	expires := func(d time.Duration) string { return iso(time.Now().Add(d)) }
	for {
		qr, err := cli.GetQRChannel(ctx)
		if err != nil {
			failed(err.Error())
			return
		}
		if err := cli.Connect(); err != nil {
			failed("cannot reach WhatsApp: " + err.Error())
			return
		}
		codeSent, again := false, false
	wait:
		for {
			select {
			case item, ok := <-qr:
				if !ok {
					again = true
					break wait
				}
				switch item.Event {
				case "code":
					if phone == "" {
						loginEvent(map[string]any{"step": "qr", "qr": item.Code, "expires_at": expires(item.Timeout)})
						continue
					}
					if codeSent {
						continue
					}
					code, err := cli.PairPhone(ctx, phone, true, whatsmeow.PairClientChrome, pairClientName())
					if err != nil {
						failed("WhatsApp did not give a pairing code: " + err.Error())
						return
					}
					codeSent = true
					loginEvent(map[string]any{"step": "pair_code", "code": code, "expires_at": expires(160 * time.Second)})
				case "success":
				case "timeout":
					again = true
					break wait
				default:
					msg := item.Event
					if item.Error != nil {
						msg = item.Error.Error()
					}
					failed(msg)
					return
				}
			case <-paired:
				a.mu.Lock()
				a.wanted = true
				a.login = nil
				a.mu.Unlock()
				loginEvent(map[string]any{"step": "done", "address_masked": maskJID(*dev.ID), "self_ref": dev.ID.ToNonAD().String(), "device_jid": dev.ID.String()})
				return
			case <-ctx.Done():
				reason := "cancelled"
				if errors.Is(ctx.Err(), context.DeadlineExceeded) {
					reason = "nothing was scanned in time; nothing was linked"
				}
				failed(reason)
				return
			}
		}
		if again {
			// whatsmeow's QR channel hands out ~6 codes and then closes: ask for a fresh one until the limit
			cli.Disconnect()
			select {
			case <-ctx.Done():
			case <-time.After(time.Second):
			}
		}
	}
}

func pairClientName() string {
	switch runtime.GOOS {
	case "darwin":
		return "Chrome (Mac OS)"
	case "windows":
		return "Chrome (Windows)"
	}
	return "Chrome (Linux)"
}

// ---- chats ----------------------------------------------------------------------------------------------------

type chatInfo struct {
	ChatRef      string  `json:"chat_ref"`
	Name         string  `json:"name"`
	Kind         string  `json:"kind"`
	PeopleCount  *int    `json:"people_count"`
	LastActivity *string `json:"last_activity"`
	IsSelf       bool    `json:"is_self,omitempty"` // the account's own "Message yourself" chat
}

// chats lists what the room picker may offer: the account's own "Message yourself" chat first, then its groups and
// its recent one-to-one chats, most recently active first. One-to-one chats come from the chat list the phone shares
// when the number is linked, and from every message since (see recentchats.go); never from the address book.
func (s *sidecar) chats(ctx context.Context, p *Params) (any, error) {
	a, err := s.connected(p.Account)
	if err != nil {
		return nil, err
	}
	_, dev := a.client()
	device := dev.ID.String()
	recent, err := a.recentList(device)
	if err != nil {
		return nil, fail(ErrService, "could not read the chat list: "+err.Error())
	}
	one := 1
	self := chatInfo{ChatRef: dev.ID.ToNonAD().String(), Name: "Message yourself", Kind: "direct", PeopleCount: &one, IsSelf: true}
	groups, err := a.joinedGroups(ctx)
	if err != nil {
		return nil, fail(ErrService, "could not list groups: "+err.Error())
	}
	activity := map[string]int64{}
	for _, r := range recent {
		activity[r.chat] = r.at
	}
	type ranked struct {
		chatInfo
		at int64
	}
	var rest []ranked
	for _, g := range groups {
		n := len(g.Participants)
		c := chatInfo{ChatRef: g.JID.String(), Name: g.Name, Kind: "group"}
		if n > 0 {
			c.PeopleCount = &n
		}
		a.mu.Lock()
		a.groupNames[g.JID] = g.Name
		a.mu.Unlock()
		rest = append(rest, ranked{c, activity[c.ChatRef]})
	}
	direct := 0
	for _, r := range recent {
		j, err := types.ParseJID(r.chat)
		if err != nil || j.Server == types.GroupServer || r.chat == self.ChatRef {
			continue
		}
		if direct >= recentChatsListed {
			break
		}
		direct++
		two := 2
		rest = append(rest, ranked{chatInfo{ChatRef: r.chat, Name: directName(j, r.name), Kind: "direct", PeopleCount: &two}, r.at})
	}
	sort.SliceStable(rest, func(i, k int) bool {
		if rest[i].at != rest[k].at {
			return rest[i].at > rest[k].at
		}
		return strings.ToLower(rest[i].Name) < strings.ToLower(rest[k].Name)
	})
	out := []chatInfo{self}
	for _, r := range rest {
		if r.at > 0 {
			t := time.Unix(r.at, 0).UTC().Format(time.RFC3339)
			r.LastActivity = &t
		}
		out = append(out, r.chatInfo)
	}
	return map[string]any{"chats": out}, nil
}

// directName: the person's own push name; else their number (a chat with a number is shown by it in WhatsApp too);
// else a plain placeholder for a hidden (LID-only) id.
func directName(j types.JID, push string) string {
	if push != "" {
		return push
	}
	if j.Server == types.DefaultUserServer {
		return "+" + j.User
	}
	return "Someone on WhatsApp"
}

// ---- send / edit / revoke / react / read / media --------------------------------------------------------------

func parseRef(s string) (types.JID, error) {
	s = strings.TrimSpace(s)
	if s == "" {
		return types.EmptyJID, fail(ErrNotFound, "chat is required")
	}
	if !strings.Contains(s, "@") {
		s = strings.TrimPrefix(s, "+") + "@" + types.DefaultUserServer
	}
	j, err := types.ParseJID(s)
	if err != nil {
		return types.EmptyJID, fail(ErrNotFound, "bad chat ref")
	}
	if skipChat(j) {
		return types.EmptyJID, fail(ErrUnsupported, "status, broadcast and newsletter chats are not supported")
	}
	return j.ToNonAD(), nil
}

func (s *sidecar) connected(account string) (*account, error) {
	a, err := s.account(account)
	if err != nil {
		return nil, err
	}
	cli, dev := a.client()
	if dev.ID == nil {
		return nil, fail(ErrLoggedOut, "this account is not linked")
	}
	if !cli.IsConnected() {
		a.mu.Lock()
		st := a.status
		a.mu.Unlock()
		if st == "logged_out" {
			return nil, fail(ErrLoggedOut, "WhatsApp logged this device out; link the number again")
		}
		return nil, &opError{code: ErrService, msg: "not connected to WhatsApp right now (" + st + ")"}
	}
	return a, nil
}

func (s *sidecar) target(p *Params) (*account, types.JID, error) {
	a, err := s.connected(p.Account)
	if err != nil {
		return nil, types.EmptyJID, err
	}
	chat, err := parseRef(p.Chat)
	if err != nil {
		return nil, types.EmptyJID, err
	}
	return a, chat, nil
}

func (s *sidecar) send(ctx context.Context, p *Params) (any, error) {
	a, chat, err := s.target(p)
	if err != nil {
		return nil, err
	}
	if p.Text == "" && len(p.Files) == 0 {
		return nil, fail(ErrService, "text or files are required")
	}
	var ci *waE2E.ContextInfo
	if p.ReplyTo != "" {
		ci = &waE2E.ContextInfo{StanzaID: new(p.ReplyTo)}
		sender, text, known := a.senderOf(p.ReplyTo)
		if !known && p.ReplyToSender != "" {
			if j, err := parseRef(p.ReplyToSender); err == nil {
				sender, known = j, true
			}
		}
		if !known && chat.Server != types.GroupServer {
			sender, known = chat, true // one-to-one: the quoted message is theirs unless we know it was ours
		}
		if known {
			ci.Participant = new(sender.String())
		}
		ci.QuotedMessage = &waE2E.Message{Conversation: new(text)}
	}
	if len(p.Mentions) > 0 {
		if ci == nil {
			ci = &waE2E.ContextInfo{}
		}
		for _, m := range p.Mentions {
			j, err := parseRef(m)
			if err != nil {
				return nil, fail(ErrNotFound, "bad mention ref")
			}
			ci.MentionedJID = append(ci.MentionedJID, j.String())
		}
	}

	// One message per file. The text rides as the caption of a single photo, video or document; with several
	// files, or a voice note or sticker that cannot carry one, it goes first as its own message.
	type part struct {
		msg *waE2E.Message
	}
	var parts []part
	captioned := len(p.Files) == 1 && captionable(p.Files[0].Kind)
	if p.Text != "" && !captioned {
		parts = append(parts, part{textMessage(p.Text, ci)})
	}
	for i, f := range p.Files {
		caption := ""
		var fci *waE2E.ContextInfo
		if captioned {
			caption, fci = p.Text, ci
		} else if p.Text == "" && i == 0 {
			fci = ci
		}
		m, err := a.buildMedia(ctx, f, caption, fci)
		if err != nil {
			return nil, err
		}
		parts = append(parts, part{m})
	}
	var first whatsmeow.SendResponse
	for i, pt := range parts {
		resp, err := a.sendOne(ctx, chat, pt.msg)
		if err != nil {
			if i > 0 {
				return nil, fail(ErrService, fmt.Sprintf("sent %d of %d parts, then: %v", i, len(parts), err))
			}
			return nil, err
		}
		if i == 0 {
			first = resp
		}
	}
	return map[string]any{"ext_id": first.ID, "at": iso(first.Timestamp)}, nil
}

func captionable(kind string) bool { return kind == "photo" || kind == "video" || kind == "document" }

func textMessage(text string, ci *waE2E.ContextInfo) *waE2E.Message {
	if ci == nil {
		return &waE2E.Message{Conversation: new(text)}
	}
	return &waE2E.Message{ExtendedTextMessage: &waE2E.ExtendedTextMessage{Text: new(text), ContextInfo: ci}}
}

func (a *account) sendOne(ctx context.Context, chat types.JID, msg *waE2E.Message) (whatsmeow.SendResponse, error) {
	cli, _ := a.client()
	id := cli.GenerateMessageID()
	a.remember(id, &sentMsg{msg: msg, chat: chat, at: time.Now()}, nil) // before sending: a retry receipt can beat the reply
	resp, err := cli.SendMessage(ctx, chat, msg, whatsmeow.SendRequestExtra{ID: id})
	if err != nil {
		return resp, sendError(err)
	}
	return resp, nil
}

func sendError(err error) error {
	switch {
	case errors.Is(err, whatsmeow.ErrNotLoggedIn):
		return fail(ErrLoggedOut, err.Error())
	case errors.Is(err, whatsmeow.ErrServerReturnedError), errors.Is(err, context.DeadlineExceeded):
		return fail(ErrService, err.Error())
	}
	return fail(ErrService, err.Error())
}

func (s *sidecar) edit(ctx context.Context, p *Params) (any, error) {
	a, chat, err := s.target(p)
	if err != nil {
		return nil, err
	}
	if p.ExtID == "" || p.Text == "" {
		return nil, fail(ErrService, "ext_id and text are required")
	}
	a.mu.Lock()
	sm, mine := a.sent[p.ExtID]
	a.mu.Unlock()
	if mine && time.Since(sm.at) > editWindow {
		return nil, fail(ErrWindowClosed, fmt.Sprintf("WhatsApp allows edits for %d minutes", int(editWindow.Minutes())))
	}
	cli, _ := a.client()
	resp, err := cli.SendMessage(ctx, chat, cli.BuildEdit(chat, p.ExtID, &waE2E.Message{Conversation: new(p.Text)}))
	if err != nil {
		return nil, sendError(err)
	}
	return map[string]any{"at": iso(resp.Timestamp)}, nil
}

func (s *sidecar) revoke(ctx context.Context, p *Params) (any, error) {
	a, chat, err := s.target(p)
	if err != nil {
		return nil, err
	}
	if p.ExtID == "" {
		return nil, fail(ErrService, "ext_id is required")
	}
	cli, _ := a.client()
	// our own message: an empty sender. (Deleting others' messages as a group admin is not part of Channels.)
	resp, err := cli.SendMessage(ctx, chat, cli.BuildRevoke(chat, types.EmptyJID, p.ExtID))
	if err != nil {
		return nil, sendError(err)
	}
	return map[string]any{"at": iso(resp.Timestamp)}, nil
}

func (s *sidecar) react(ctx context.Context, p *Params) (any, error) {
	a, chat, err := s.target(p)
	if err != nil {
		return nil, err
	}
	if p.ExtID == "" || p.Emoji == nil {
		return nil, fail(ErrService, "ext_id and emoji are required (\"\" removes)")
	}
	sender, _, known := a.senderOf(p.ExtID)
	if !known && p.Sender != "" {
		if j, err := parseRef(p.Sender); err == nil {
			sender, known = j, true
		}
	}
	if !known && chat.Server != types.GroupServer {
		sender, known = chat, true
	}
	if !known {
		return nil, fail(ErrNotFound, "this group message is older than what the sidecar remembers; reacting needs its sender")
	}
	cli, _ := a.client()
	if _, err := cli.SendMessage(ctx, chat, cli.BuildReaction(chat, sender, p.ExtID, *p.Emoji)); err != nil {
		return nil, sendError(err)
	}
	return map[string]any{}, nil
}

func (s *sidecar) markRead(ctx context.Context, p *Params) (any, error) {
	a, chat, err := s.target(p)
	if err != nil {
		return nil, err
	}
	bySender := map[types.JID][]types.MessageID{}
	for _, id := range p.ExtIDs {
		sender, _, known := a.senderOf(id)
		if !known {
			if chat.Server == types.GroupServer {
				continue // unknown sender in a group: a receipt needs it, so skip rather than mis-address
			}
			sender = chat
		}
		bySender[sender] = append(bySender[sender], id)
	}
	cli, _ := a.client()
	for sender, ids := range bySender {
		if chat.Server != types.GroupServer {
			sender = types.EmptyJID
		}
		if err := cli.MarkRead(ctx, ids, time.Now(), chat, sender); err != nil {
			return nil, sendError(err)
		}
	}
	return map[string]any{}, nil
}

func (a *account) buildMedia(ctx context.Context, f OutFile, caption string, ci *waE2E.ContextInfo) (*waE2E.Message, error) {
	st, err := os.Stat(f.Path)
	if err != nil {
		return nil, fail(ErrNotFound, "cannot read the file: "+err.Error())
	}
	if st.Size() > maxUpload {
		return nil, fail(ErrTooLarge, "WhatsApp takes files up to 100 MB here")
	}
	data, err := os.ReadFile(f.Path)
	if err != nil {
		return nil, fail(ErrNotFound, "cannot read the file: "+err.Error())
	}
	mt := f.Mime
	if mt == "" {
		mt = mime.TypeByExtension(strings.ToLower(filepath.Ext(f.Path)))
	}
	if mt == "" {
		mt = "application/octet-stream"
	}
	name := f.Name
	if name == "" {
		name = filepath.Base(f.Path)
	}
	appType, ok := map[string]whatsmeow.MediaType{"photo": whatsmeow.MediaImage, "sticker": whatsmeow.MediaImage, "video": whatsmeow.MediaVideo,
		"audio": whatsmeow.MediaAudio, "voice": whatsmeow.MediaAudio, "document": whatsmeow.MediaDocument}[f.Kind]
	if !ok {
		return nil, fail(ErrUnsupported, "file kind must be photo, video, audio, voice, document or sticker")
	}
	cli, _ := a.client()
	up, err := cli.Upload(ctx, data, appType)
	if err != nil {
		return nil, fail(ErrService, "upload failed: "+err.Error())
	}
	var capt *string
	if caption != "" {
		capt = new(caption)
	}
	switch f.Kind {
	case "photo":
		return &waE2E.Message{ImageMessage: &waE2E.ImageMessage{Caption: capt, Mimetype: new(mt), URL: &up.URL, DirectPath: &up.DirectPath,
			MediaKey: up.MediaKey, FileEncSHA256: up.FileEncSHA256, FileSHA256: up.FileSHA256, FileLength: new(up.FileLength), ContextInfo: ci}}, nil
	case "sticker":
		return &waE2E.Message{StickerMessage: &waE2E.StickerMessage{Mimetype: new(mt), URL: &up.URL, DirectPath: &up.DirectPath,
			MediaKey: up.MediaKey, FileEncSHA256: up.FileEncSHA256, FileSHA256: up.FileSHA256, FileLength: new(up.FileLength), ContextInfo: ci}}, nil
	case "video":
		return &waE2E.Message{VideoMessage: &waE2E.VideoMessage{Caption: capt, Mimetype: new(mt), URL: &up.URL, DirectPath: &up.DirectPath,
			MediaKey: up.MediaKey, FileEncSHA256: up.FileEncSHA256, FileSHA256: up.FileSHA256, FileLength: new(up.FileLength), ContextInfo: ci}}, nil
	case "audio", "voice":
		if f.Kind == "voice" && mt == "audio/ogg" {
			mt = "audio/ogg; codecs=opus"
		}
		return &waE2E.Message{AudioMessage: &waE2E.AudioMessage{Mimetype: new(mt), PTT: new(f.Kind == "voice"), URL: &up.URL, DirectPath: &up.DirectPath,
			MediaKey: up.MediaKey, FileEncSHA256: up.FileEncSHA256, FileSHA256: up.FileSHA256, FileLength: new(up.FileLength), ContextInfo: ci}}, nil
	default:
		return &waE2E.Message{DocumentMessage: &waE2E.DocumentMessage{Caption: capt, Mimetype: new(mt), FileName: new(name), Title: new(name), URL: &up.URL, DirectPath: &up.DirectPath,
			MediaKey: up.MediaKey, FileEncSHA256: up.FileEncSHA256, FileSHA256: up.FileSHA256, FileLength: new(up.FileLength), ContextInfo: ci}}, nil
	}
}

func (s *sidecar) media(ctx context.Context, p *Params) (any, error) {
	a, err := s.connected(p.Account)
	if err != nil {
		return nil, err
	}
	if p.Ref == "" || p.Dest == "" {
		return nil, fail(ErrService, "ref and dest are required")
	}
	if !filepath.IsAbs(p.Dest) {
		return nil, fail(ErrService, "dest must be absolute")
	}
	m, err := decodeRef(p.Ref)
	if err != nil {
		return nil, fail(ErrNotFound, "bad media ref")
	}
	cli, _ := a.client()
	data, err := cli.DownloadAny(ctx, m)
	if err != nil {
		if errors.Is(err, whatsmeow.ErrMediaDownloadFailedWith404) || errors.Is(err, whatsmeow.ErrMediaDownloadFailedWith410) {
			return nil, fail(ErrNotFound, "WhatsApp no longer has this file")
		}
		return nil, fail(ErrService, "download failed: "+err.Error())
	}
	if err := os.MkdirAll(filepath.Dir(p.Dest), 0o700); err != nil {
		return nil, fail(ErrService, err.Error())
	}
	tmp := p.Dest + ".part"
	if err := os.WriteFile(tmp, data, 0o600); err != nil {
		return nil, fail(ErrService, err.Error())
	}
	if err := os.Rename(tmp, p.Dest); err != nil {
		_ = os.Remove(tmp)
		return nil, fail(ErrService, err.Error())
	}
	res := map[string]any{"path": p.Dest}
	if f := mediaOf(m); f != nil {
		if f.Mime != "" {
			res["mime"] = f.Mime
		}
		if f.Name != "" {
			res["name"] = f.Name
		}
	}
	return res, nil
}

// ---- the chat list (recentchats.go) ----------------------------------------------------------------------------

func (a *account) deviceKey() string {
	_, dev := a.client()
	if dev == nil || dev.ID == nil {
		return ""
	}
	return dev.ID.String()
}

// touchChat keeps the picker's chat list current from a message: its chat, the time and, for a one-to-one chat
// with someone else, the push name they gave themselves. The message's content is not kept.
func (a *account) touchChat(m *EvMessage) {
	at, _ := time.Parse(time.RFC3339Nano, m.Message.At)
	name := ""
	switch {
	case m.Chat.Kind == "group":
		name = m.Chat.Name
	case a.ident().pn.String() == m.Chat.Ref:
		return // "Message yourself" is always listed
	case !m.Message.Sender.IsSelf:
		name = m.Message.Sender.Name
	}
	if a.isOwn() {
		a.mu.Lock()
		r := a.memRecent[m.Chat.Ref]
		r.chat = m.Chat.Ref
		if name != "" {
			r.name = name
		}
		if at.Unix() > r.at {
			r.at = at.Unix()
		}
		a.memRecent[m.Chat.Ref] = r
		if len(a.memRecent) > recentChatsListed*2 {
			oldest := ""
			for k, v := range a.memRecent {
				if oldest == "" || v.at < a.memRecent[oldest].at {
					oldest = k
				}
			}
			delete(a.memRecent, oldest)
		}
		a.mu.Unlock()
		return
	}
	a.st.recent.touch(a.deviceKey(), m.Chat.Ref, name, at)
}

func (a *account) isOwn() bool {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.ownIdentity
}

// setOwnIdentity follows the owner's "Mine / A spare" choice. Becoming "Mine" removes the chat list from disk.
func (a *account) setOwnIdentity(own bool) {
	a.mu.Lock()
	was := a.ownIdentity
	a.ownIdentity = own
	a.mu.Unlock()
	if own && !was {
		a.st.recent.forget(a.deviceKey())
	}
}

// recentList is the picker's chat list: on disk for a spare number, this run's memory for the owner's own.
func (a *account) recentList(device string) ([]recentRow, error) {
	if !a.isOwn() {
		return a.st.recent.list(device)
	}
	a.mu.Lock()
	out := make([]recentRow, 0, len(a.memRecent))
	for _, r := range a.memRecent {
		out = append(out, r)
	}
	a.mu.Unlock()
	sort.Slice(out, func(i, k int) bool { return out[i].at > out[k].at })
	return out, nil
}

// takeHistory downloads a chat-list history blob and keeps only the chat list from it (chatsFromHistory).
func (a *account) takeHistory(n *waE2E.HistorySyncNotification) {
	cli, _ := a.client()
	ctx, cancel := context.WithTimeout(a.s.ctx, 2*time.Minute)
	defer cancel()
	hs, err := cli.DownloadHistorySync(ctx, n, true)
	if err != nil {
		a.s.log.Warnf("could not fetch the chat list from the phone: %v", err)
		return
	}
	device := a.deviceKey()
	touches, names := chatsFromHistory(a.ident(), hs)
	for _, t := range touches {
		a.st.recent.touch(device, t.chat, t.name, time.Unix(t.at, 0))
	}
	a.st.recent.pushNames(device, names)
	a.st.recent.prune(device)
	a.s.log.Infof("chat list from the phone (%s): %d chats, %d push names", hs.GetSyncType(), len(touches), len(names))
}

const groupsFresh = time.Minute

// joinedGroups is GetJoinedGroups behind a one-minute cache: the room picker re-reads the chat list every few
// seconds while open, and the group list is a query to WhatsApp's servers each time.
func (a *account) joinedGroups(ctx context.Context) ([]*types.GroupInfo, error) {
	a.mu.Lock()
	if a.groups != nil && time.Since(a.groupsAt) < groupsFresh {
		g := a.groups
		a.mu.Unlock()
		return g, nil
	}
	cli := a.cli
	a.mu.Unlock()
	g, err := cli.GetJoinedGroups(ctx)
	if err != nil {
		return nil, err
	}
	a.mu.Lock()
	a.groups, a.groupsAt = g, time.Now()
	a.mu.Unlock()
	return g, nil
}

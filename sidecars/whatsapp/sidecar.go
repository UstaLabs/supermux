package main

import (
	"context"
	"errors"
	"fmt"
	"mime"
	"os"
	"path/filepath"
	"runtime"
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
	keeperEvery        = 5 * time.Minute
	versionCheckEvery  = 12 * time.Hour
	disconnectedAlert  = 24 * time.Hour  // a wanted account offline this long raises an alert (14 days = logged out)
	engineStaleAfter   = 60 * 24 * time.Hour
	sentRemembered     = 512 // own sends kept in memory for retry receipts and the edit window
	qrLoginLimit       = 5 * time.Minute
	phoneLoginLimit    = 15 * time.Minute
)

type sidecar struct {
	ctx       context.Context
	w         *wire
	container *sqlstore.Container
	priv      *privateContainer
	log       waLog.Logger

	mu       sync.Mutex
	accounts map[string]*account
	logins   map[string]context.CancelFunc

	verMu          sync.Mutex
	waVersionState string // "builtin" | "refreshed" | "check_failed"
	lastOutdated   time.Time
}

type sentMsg struct {
	msg *waE2E.Message
	at  time.Time
}

type account struct {
	s   *sidecar
	cli *whatsmeow.Client
	dev *store.Device

	mu            sync.Mutex
	id            string // device JID; empty until paired
	state         string
	reason        string
	wanted        bool // the broker asked us to stay connected
	lastConnected time.Time
	offlineSince  time.Time
	alertedLong   time.Time
	watchAll      bool
	watch         map[string]bool
	sent          map[string]sentMsg
	sentOrder     []string
}

func newSidecar(ctx context.Context, w *wire, c *sqlstore.Container, log waLog.Logger) *sidecar {
	store.SetOSInfo("supermux", [3]uint32{1, 0, 0})
	store.DeviceProps.PlatformType = waCompanionPlatform()
	return &sidecar{ctx: ctx, w: w, container: c, priv: &privateContainer{inner: c}, log: log,
		accounts: map[string]*account{}, logins: map[string]context.CancelFunc{}, waVersionState: "builtin"}
}

func (s *sidecar) loadAccounts(ctx context.Context) error {
	devs, err := s.container.GetAllDevices(ctx)
	if err != nil {
		return err
	}
	for _, d := range devs {
		a := s.newAccount(d)
		s.mu.Lock()
		s.accounts[a.id] = a
		s.mu.Unlock()
	}
	return nil
}

func (s *sidecar) newAccount(dev *store.Device) *account {
	applyPrivacy(dev, s.priv)
	a := &account{s: s, dev: dev, state: "idle", watchAll: true, watch: map[string]bool{}, sent: map[string]sentMsg{}}
	if dev.ID != nil {
		a.id = dev.ID.String()
	}
	cli := whatsmeow.NewClient(dev, s.log.Sub("client"))
	cli.EnableAutoReconnect = true
	cli.ManualHistorySyncDownload = true // acknowledge history sync, never download it: nothing from before a room exists is read
	cli.GetMessageForRetry = func(_, _ types.JID, id types.MessageID) *waE2E.Message {
		a.mu.Lock()
		defer a.mu.Unlock()
		if m, ok := a.sent[id]; ok {
			return m.msg
		}
		return nil
	}
	cli.AddEventHandler(a.onEvent)
	a.cli = cli
	return a
}

func (s *sidecar) account(id string) (*account, error) {
	if id == "" {
		return nil, fail(ErrBadRequest, "account is required")
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if a, ok := s.accounts[id]; ok {
		return a, nil
	}
	// accept the number alone ("6285…@s.whatsapp.net" or "6285…") as well as the device JID
	user := strings.SplitN(strings.SplitN(id, "@", 2)[0], ":", 2)[0]
	for _, a := range s.accounts {
		if a.dev.ID != nil && a.dev.ID.User == user {
			return a, nil
		}
	}
	return nil, fail(ErrNoAccount, "no such account")
}

func (a *account) info() AccountInfo {
	a.mu.Lock()
	defer a.mu.Unlock()
	i := AccountInfo{Account: a.id, State: a.state, Reason: a.reason, PushName: a.dev.PushName}
	if a.dev.ID != nil {
		i.Number = a.dev.ID.ToNonAD().String()
	}
	if !a.dev.LID.IsEmpty() {
		i.LID = a.dev.LID.ToNonAD().String()
	}
	if !a.lastConnected.IsZero() {
		i.LastConnected = a.lastConnected.UTC().Format(time.RFC3339)
	}
	return i
}

func (a *account) setState(state, reason string) {
	a.mu.Lock()
	changed := a.state != state || a.reason != reason
	a.state, a.reason = state, reason
	now := time.Now()
	if state == "connected" {
		a.lastConnected = now
		a.offlineSince = time.Time{}
	} else if a.offlineSince.IsZero() {
		a.offlineSince = now
	}
	a.mu.Unlock()
	if changed && a.id != "" {
		i := a.info()
		a.s.w.write(map[string]any{"event": "account.state", "account": i.Account, "number": i.Number, "lid": i.LID, "state": i.State,
			"reason": i.Reason, "last_connected": i.LastConnected})
	}
}

func (s *sidecar) alert(account, kind, message string, extra map[string]any) {
	f := map[string]any{"kind": kind, "message": message}
	if account != "" {
		f["account"] = account
	}
	for k, v := range extra {
		f[k] = v
	}
	s.w.event("alert", f)
}

func (a *account) ident() identity {
	id := identity{account: a.id}
	if a.dev.ID != nil {
		id.pn = a.dev.ID.ToNonAD()
	}
	if !a.dev.LID.IsEmpty() {
		id.lid = a.dev.LID.ToNonAD()
	}
	if a.dev.LIDs != nil {
		lids := a.dev.LIDs
		id.toPN = func(j types.JID) (types.JID, bool) {
			ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
			defer cancel()
			pn, err := lids.GetPNForLID(ctx, j)
			return pn, err == nil && !pn.IsEmpty()
		}
	}
	return id
}

func (a *account) watching(chat, alt string) bool {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.watchAll || a.watch[chat] || (alt != "" && a.watch[alt])
}

func (a *account) onEvent(evt any) {
	switch v := evt.(type) {
	case *events.Message:
		if a.id == "" {
			return
		}
		out := convertMessage(a.ident(), v)
		if out == nil {
			return
		}
		var chat, alt string
		switch m := out.(type) {
		case *MessageEvent:
			chat, alt = m.Chat, m.ChatAlt
		case *EditEvent:
			chat = m.Chat
		case *DeleteEvent:
			chat = m.Chat
		case *ReactionEvent:
			chat = m.Chat
		}
		if !a.watching(chat, alt) {
			return // not a room: never leaves the sidecar
		}
		a.s.w.write(out)
	case *events.Connected:
		applyPrivacy(a.dev, a.s.priv)
		a.setState("connected", "")
	case *events.Disconnected:
		a.setState("disconnected", "connection lost; reconnecting")
	case *events.KeepAliveTimeout:
		a.s.log.Warnf("keepalive timeout (%d)", v.ErrorCount)
	case *events.LoggedOut:
		a.setState("logged_out", v.Reason.String())
		a.mu.Lock()
		a.wanted = false
		a.mu.Unlock()
		a.s.alert(a.id, "logged_out", "WhatsApp logged this device out ("+v.Reason.String()+"). Link it again from Settings ▸ Channels.", nil)
	case *events.ClientOutdated:
		a.setState("outdated", "WhatsApp says this client is out of date (405)")
		a.s.alert(a.id, "client_outdated", "WhatsApp refused the connection as an outdated client (405). supermux will refresh its WhatsApp Web version and retry; if this repeats, the WhatsApp engine needs an update.", nil)
		a.s.verMu.Lock()
		a.s.lastOutdated = time.Now()
		a.s.verMu.Unlock()
		go func() {
			a.s.refreshWAVersion(a.s.ctx, 15*time.Second)
			time.Sleep(time.Minute)
			a.reconnectIfWanted()
		}()
	case *events.TemporaryBan:
		a.setState("banned", v.String())
		a.s.alert(a.id, "temp_ban", "WhatsApp temporarily banned this number: "+v.String(), map[string]any{"expires_in_s": int64(v.Expire.Seconds())})
	case *events.StreamReplaced:
		a.setState("replaced", "another program connected with this same session")
		a.mu.Lock()
		a.wanted = false
		a.mu.Unlock()
		a.s.alert(a.id, "stream_replaced", "Another program connected with this WhatsApp session, so this one was disconnected. Only one may run.", nil)
	case *events.ConnectFailure:
		a.setState("disconnected", fmt.Sprintf("connect failed: %d %s", int(v.Reason), v.Message))
	case *events.PushNameSetting:
		// the account's own display name changed on the phone; nothing to store beyond the device row
	}
}

func (a *account) reconnectIfWanted() {
	a.mu.Lock()
	wanted := a.wanted
	a.mu.Unlock()
	if !wanted || a.cli.IsConnected() || a.dev.ID == nil {
		return
	}
	a.setState("connecting", "")
	if err := a.cli.Connect(); err != nil && !errors.Is(err, whatsmeow.ErrAlreadyConnected) {
		a.setState("disconnected", err.Error())
	}
}

// keeper keeps wanted accounts connected (a linked device idle for 14 days is logged out by WhatsApp),
// re-checks the WhatsApp Web version twice a day, and raises an alert when an account has been offline for
// a day, so a dead link is noticed in hours instead of weeks.
func (s *sidecar) keeper(ctx context.Context) {
	t := time.NewTicker(keeperEvery)
	defer t.Stop()
	lastVersionCheck := time.Now()
	s.checkEngineAge()
	for {
		select {
		case <-ctx.Done():
			return
		case <-t.C:
		}
		if time.Since(lastVersionCheck) > versionCheckEvery {
			lastVersionCheck = time.Now()
			s.refreshWAVersion(ctx, 15*time.Second)
			s.checkEngineAge()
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
			long := a.wanted && !a.offlineSince.IsZero() && a.state != "connected" && time.Since(a.offlineSince) > disconnectedAlert && time.Since(a.alertedLong) > disconnectedAlert
			since := a.offlineSince
			if long {
				a.alertedLong = time.Now()
			}
			a.mu.Unlock()
			if long {
				s.alert(a.id, "offline_long", "This WhatsApp account has not been connected since "+since.UTC().Format(time.RFC3339)+". WhatsApp logs out a linked device after 14 days offline.", map[string]any{"since": since.UTC().Format(time.RFC3339)})
			}
		}
	}
}

func (s *sidecar) checkEngineAge() {
	v := versionInfo()
	if t, err := time.Parse(time.RFC3339, v.WhatsmeowAt); err == nil && time.Since(t) > engineStaleAfter {
		s.alert("", "engine_stale", fmt.Sprintf("The WhatsApp engine (whatsmeow %s) is %d days old. WhatsApp turns old clients away with 'Client outdated (405)'; update supermux.", v.Whatsmeow, int(time.Since(t).Hours()/24)), map[string]any{"whatsmeow": v.Whatsmeow})
	}
}

// refreshWAVersion asks web.whatsapp.com which client version it serves today and announces that one.
// A pinned version that drifts too far behind is what gets a client refused with 405.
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
	if latest.LessThan(cur) || *latest == cur {
		if s.waVersionState != "refreshed" {
			s.waVersionState = "current"
		}
		return
	}
	store.SetWAVersion(*latest)
	s.waVersionState = "refreshed"
	s.w.event("version", map[string]any{"wa_web": latest.String(), "was": cur.String()})
}

// ---------------------------------------------------------------------------------------------------------

func (s *sidecar) handle(ctx context.Context, r *Request) (any, error) {
	switch r.Op {
	case "hello":
		s.verMu.Lock()
		st := s.waVersionState
		s.verMu.Unlock()
		return map[string]any{"protocol": ProtocolVersion, "version": versionInfo(), "wa_web_state": st, "accounts": s.list()}, nil
	case "accounts.list":
		return map[string]any{"accounts": s.list()}, nil
	case "login.start":
		return s.loginStart(r)
	case "login.cancel":
		s.mu.Lock()
		cancel := s.logins[r.LoginID]
		s.mu.Unlock()
		if cancel == nil {
			return nil, fail(ErrBadRequest, "no such login")
		}
		cancel()
		return map[string]any{}, nil
	case "connect":
		a, err := s.account(r.Account)
		if err != nil {
			return nil, err
		}
		a.mu.Lock()
		a.wanted = true
		a.mu.Unlock()
		if a.cli.IsConnected() {
			return a.info(), nil
		}
		a.setState("connecting", "")
		if err := a.cli.Connect(); err != nil && !errors.Is(err, whatsmeow.ErrAlreadyConnected) {
			a.setState("disconnected", err.Error())
			return nil, fail(ErrNotConnected, err.Error())
		}
		return a.info(), nil
	case "disconnect":
		a, err := s.account(r.Account)
		if err != nil {
			return nil, err
		}
		a.mu.Lock()
		a.wanted = false
		a.mu.Unlock()
		a.cli.Disconnect()
		a.setState("idle", "")
		return a.info(), nil
	case "logout":
		a, err := s.account(r.Account)
		if err != nil {
			return nil, err
		}
		a.mu.Lock()
		a.wanted = false
		a.mu.Unlock()
		if a.cli.IsConnected() {
			if err := a.cli.Logout(ctx); err != nil {
				return nil, fail(ErrInternal, "logout failed: "+err.Error())
			}
		} else if err := a.dev.Delete(ctx); err != nil {
			return nil, fail(ErrInternal, "could not remove the session: "+err.Error())
		}
		a.cli.Disconnect()
		s.mu.Lock()
		delete(s.accounts, a.id)
		s.mu.Unlock()
		return map[string]any{"account": a.id}, nil
	case "watch":
		a, err := s.account(r.Account)
		if err != nil {
			return nil, err
		}
		a.mu.Lock()
		a.watchAll = r.All
		a.watch = map[string]bool{}
		for _, c := range r.Chats {
			a.watch[c] = true
		}
		a.mu.Unlock()
		return map[string]any{"all": r.All, "chats": len(r.Chats)}, nil
	case "chats.list":
		return s.chatsList(ctx, r)
	case "send":
		return s.send(ctx, r)
	case "edit":
		return s.edit(ctx, r)
	case "revoke":
		return s.revoke(ctx, r)
	case "react":
		return s.react(ctx, r)
	case "typing":
		a, chat, err := s.target(r)
		if err != nil {
			return nil, err
		}
		state := types.ChatPresencePaused
		if r.On != nil && *r.On {
			state = types.ChatPresenceComposing
		}
		if err := a.cli.SendChatPresence(ctx, chat, state, ""); err != nil {
			return nil, fail(ErrSend, err.Error())
		}
		return map[string]any{}, nil
	case "media.download":
		return s.download(ctx, r)
	case "shutdown":
		go func() {
			time.Sleep(50 * time.Millisecond)
			s.shutdown()
			os.Exit(0)
		}()
		return map[string]any{}, nil
	}
	return nil, fail(ErrUnknownOp, "unknown op: "+r.Op)
}

func (s *sidecar) list() []AccountInfo {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := make([]AccountInfo, 0, len(s.accounts))
	for _, a := range s.accounts {
		out = append(out, a.info())
	}
	return out
}

func (s *sidecar) shutdown() {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, cancel := range s.logins {
		cancel()
	}
	for _, a := range s.accounts {
		a.cli.Disconnect()
	}
}

// ---- login --------------------------------------------------------------------------------------------

func (s *sidecar) loginStart(r *Request) (any, error) {
	if r.LoginID == "" {
		return nil, fail(ErrBadRequest, "login_id is required")
	}
	phone := ""
	limit := qrLoginLimit
	switch r.Method {
	case "", "qr":
	case "phone":
		phone = strings.Map(func(c rune) rune {
			if c >= '0' && c <= '9' {
				return c
			}
			return -1
		}, r.Phone)
		if len(phone) < 7 {
			return nil, fail(ErrBadRequest, "phone must be the full international number, digits only")
		}
		limit = phoneLoginLimit
	default:
		return nil, fail(ErrBadRequest, "method must be qr or phone")
	}
	s.mu.Lock()
	if _, busy := s.logins[r.LoginID]; busy {
		s.mu.Unlock()
		return nil, fail(ErrBadRequest, "this login is already running")
	}
	ctx, cancel := context.WithTimeout(s.ctx, limit)
	s.logins[r.LoginID] = cancel
	s.mu.Unlock()

	a := s.newAccount(s.container.NewDevice())
	go s.runLogin(ctx, cancel, r.LoginID, a, phone)
	return map[string]any{"login_id": r.LoginID, "expires_in_s": int(limit.Seconds())}, nil
}

func (s *sidecar) runLogin(ctx context.Context, cancel context.CancelFunc, loginID string, a *account, phone string) {
	defer func() {
		cancel()
		s.mu.Lock()
		delete(s.logins, loginID)
		s.mu.Unlock()
	}()
	paired := make(chan struct{}, 1)
	a.cli.AddEventHandler(func(evt any) {
		if _, ok := evt.(*events.PairSuccess); ok {
			applyPrivacy(a.dev, s.priv) // belt and braces: privateContainer already did this inside Save
			select {
			case paired <- struct{}{}:
			default:
			}
		}
	})
	emit := func(name string, f map[string]any) {
		f["login_id"] = loginID
		s.w.event(name, f)
	}
	for {
		qr, err := a.cli.GetQRChannel(ctx)
		if err != nil {
			emit("login.error", map[string]any{"code": ErrLogin, "message": err.Error()})
			return
		}
		if err := a.cli.Connect(); err != nil {
			emit("login.error", map[string]any{"code": ErrLogin, "message": "cannot reach WhatsApp: " + err.Error()})
			return
		}
		codeSent := false
		again := false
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
						emit("login.qr", map[string]any{"code": item.Code, "expires_in_s": int(item.Timeout.Seconds())})
						continue
					}
					if codeSent {
						continue
					}
					code, err := a.cli.PairPhone(ctx, phone, true, whatsmeow.PairClientChrome, pairClientName())
					if err != nil {
						a.cli.Disconnect()
						emit("login.error", map[string]any{"code": ErrLogin, "message": "WhatsApp did not give a pairing code: " + err.Error()})
						return
					}
					codeSent = true
					emit("login.code", map[string]any{"code": code, "expires_in_s": 160})
				case "success":
				case "timeout":
					again = true
					break wait
				default:
					msg := item.Event
					if item.Error != nil {
						msg = item.Error.Error()
					}
					a.cli.Disconnect()
					emit("login.error", map[string]any{"code": ErrLogin, "message": msg})
					return
				}
			case <-paired:
				a.id = a.dev.ID.String()
				a.mu.Lock()
				a.wanted = true
				a.mu.Unlock()
				s.mu.Lock()
				s.accounts[a.id] = a
				s.mu.Unlock()
				emit("login.success", map[string]any{"account": a.info()})
				return
			case <-ctx.Done():
				a.cli.Disconnect()
				reason := "cancelled"
				if errors.Is(ctx.Err(), context.DeadlineExceeded) {
					reason = "no scan in time; nothing was linked"
				}
				emit("login.error", map[string]any{"code": "expired", "message": reason})
				return
			}
		}
		if again {
			// whatsmeow's QR channel hands out ~6 codes and then closes; ask for a fresh one until the limit
			a.cli.Disconnect()
			if phone != "" && codeSent {
				emit("login.code_expired", map[string]any{})
			}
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

// ---- chats ------------------------------------------------------------------------------------------------

func (s *sidecar) chatsList(ctx context.Context, r *Request) (any, error) {
	a, err := s.account(r.Account)
	if err != nil {
		return nil, err
	}
	if !a.cli.IsConnected() {
		return nil, fail(ErrNotConnected, "the account is not connected")
	}
	type chat struct {
		Chat         string `json:"chat"`
		Type         string `json:"type"`
		Name         string `json:"name"`
		Participants int    `json:"participants,omitempty"`
		IsAdmin      bool   `json:"is_admin,omitempty"`
		Announce     bool   `json:"announce,omitempty"`
	}
	out := []chat{{Chat: a.dev.ID.ToNonAD().String(), Type: "self", Name: "Message yourself"}}
	groups, err := a.cli.GetJoinedGroups(ctx)
	if err != nil {
		return nil, fail(ErrInternal, "could not list groups: "+err.Error())
	}
	id := a.ident()
	for _, g := range groups {
		c := chat{Chat: g.JID.String(), Type: "group", Name: g.Name, Participants: len(g.Participants), Announce: g.IsAnnounce}
		for _, p := range g.Participants {
			if (id.isSelf(p.JID) || id.isSelf(p.PhoneNumber) || id.isSelf(p.LID)) && (p.IsAdmin || p.IsSuperAdmin) {
				c.IsAdmin = true
			}
		}
		out = append(out, c)
	}
	return map[string]any{"chats": out}, nil
}

// ---- send / edit / revoke / react / media ---------------------------------------------------------------

func parseChat(s string) (types.JID, error) {
	s = strings.TrimSpace(s)
	if s == "" {
		return types.EmptyJID, fail(ErrBadRequest, "chat is required")
	}
	if !strings.Contains(s, "@") {
		s = strings.TrimPrefix(s, "+") + "@" + types.DefaultUserServer
	}
	j, err := types.ParseJID(s)
	if err != nil {
		return types.EmptyJID, fail(ErrBadRequest, "bad chat id: "+err.Error())
	}
	if skipChat(j) {
		return types.EmptyJID, fail(ErrNotAllowed, "status, broadcast and newsletter chats are not supported")
	}
	return j.ToNonAD(), nil
}

func (s *sidecar) target(r *Request) (*account, types.JID, error) {
	a, err := s.account(r.Account)
	if err != nil {
		return nil, types.EmptyJID, err
	}
	chat, err := parseChat(r.Chat)
	if err != nil {
		return nil, types.EmptyJID, err
	}
	if !a.cli.IsConnected() {
		return nil, types.EmptyJID, fail(ErrNotConnected, "the account is not connected")
	}
	return a, chat, nil
}

func (a *account) remember(id string, msg *waE2E.Message) {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.sent[id] = sentMsg{msg: msg, at: time.Now()}
	a.sentOrder = append(a.sentOrder, id)
	for len(a.sentOrder) > sentRemembered {
		delete(a.sent, a.sentOrder[0])
		a.sentOrder = a.sentOrder[1:]
	}
}

func (a *account) sentAt(id string) (time.Time, bool) {
	a.mu.Lock()
	defer a.mu.Unlock()
	m, ok := a.sent[id]
	return m.at, ok
}

func (s *sidecar) send(ctx context.Context, r *Request) (any, error) {
	a, chat, err := s.target(r)
	if err != nil {
		return nil, err
	}
	if r.Text == "" && r.Media == nil {
		return nil, fail(ErrBadRequest, "text or media is required")
	}
	var ci *waE2E.ContextInfo
	if r.ReplyTo != nil && r.ReplyTo.ID != "" {
		ci = &waE2E.ContextInfo{StanzaID: new(r.ReplyTo.ID), QuotedMessage: &waE2E.Message{Conversation: new(r.ReplyTo.Text)}}
		participant := r.ReplyTo.Sender
		if participant == "" {
			participant = chat.String()
		}
		if p, err := types.ParseJID(participant); err == nil {
			ci.Participant = new(p.ToNonAD().String())
		}
	}
	if len(r.Mentions) > 0 {
		if ci == nil {
			ci = &waE2E.ContextInfo{}
		}
		for _, m := range r.Mentions {
			j, err := parseChat(m)
			if err != nil {
				return nil, fail(ErrBadRequest, "bad mention: "+m)
			}
			ci.MentionedJID = append(ci.MentionedJID, j.String())
		}
	}
	var msg *waE2E.Message
	if r.Media != nil {
		msg, err = s.buildMedia(ctx, a, r.Media, r.Text, ci)
		if err != nil {
			return nil, err
		}
	} else if ci != nil {
		msg = &waE2E.Message{ExtendedTextMessage: &waE2E.ExtendedTextMessage{Text: new(r.Text), ContextInfo: ci}}
	} else {
		msg = &waE2E.Message{Conversation: new(r.Text)}
	}
	id := a.cli.GenerateMessageID()
	a.remember(id, msg) // before sending: a retry receipt can arrive before SendMessage returns
	resp, err := a.cli.SendMessage(ctx, chat, msg, whatsmeow.SendRequestExtra{ID: id})
	if err != nil {
		return nil, fail(ErrSend, err.Error())
	}
	return map[string]any{"id": resp.ID, "ts": iso(resp.Timestamp), "chat": chat.String()}, nil
}

func (s *sidecar) edit(ctx context.Context, r *Request) (any, error) {
	a, chat, err := s.target(r)
	if err != nil {
		return nil, err
	}
	if r.Message == "" || r.Text == "" {
		return nil, fail(ErrBadRequest, "message and text are required")
	}
	if at, ok := a.sentAt(r.Message); ok && time.Since(at) > whatsmeow.EditWindow {
		return nil, fail(ErrTooLate, fmt.Sprintf("WhatsApp allows edits for %d minutes", int(whatsmeow.EditWindow.Minutes())))
	}
	msg := a.cli.BuildEdit(chat, r.Message, &waE2E.Message{Conversation: new(r.Text)})
	resp, err := a.cli.SendMessage(ctx, chat, msg)
	if err != nil {
		return nil, fail(ErrSend, err.Error())
	}
	return map[string]any{"id": r.Message, "ts": iso(resp.Timestamp)}, nil
}

func (s *sidecar) revoke(ctx context.Context, r *Request) (any, error) {
	a, chat, err := s.target(r)
	if err != nil {
		return nil, err
	}
	if r.Message == "" {
		return nil, fail(ErrBadRequest, "message is required")
	}
	sender := types.EmptyJID // our own message
	if r.Sender != "" {
		j, err := parseChat(r.Sender)
		if err != nil {
			return nil, err
		}
		if !a.ident().isSelf(j) {
			sender = j // someone else's: WhatsApp accepts it only from a group admin
		}
	}
	resp, err := a.cli.SendMessage(ctx, chat, a.cli.BuildRevoke(chat, sender, r.Message))
	if err != nil {
		return nil, fail(ErrSend, err.Error())
	}
	return map[string]any{"id": r.Message, "ts": iso(resp.Timestamp)}, nil
}

func (s *sidecar) react(ctx context.Context, r *Request) (any, error) {
	a, chat, err := s.target(r)
	if err != nil {
		return nil, err
	}
	if r.Message == "" || r.Emoji == nil {
		return nil, fail(ErrBadRequest, "message and emoji are required (\"\" removes)")
	}
	sender := a.dev.ID.ToNonAD()
	if r.Sender != "" {
		if sender, err = parseChat(r.Sender); err != nil {
			return nil, err
		}
	}
	resp, err := a.cli.SendMessage(ctx, chat, a.cli.BuildReaction(chat, sender, r.Message, *r.Emoji))
	if err != nil {
		return nil, fail(ErrSend, err.Error())
	}
	return map[string]any{"id": resp.ID, "ts": iso(resp.Timestamp)}, nil
}

const maxUpload = 100 << 20 // WhatsApp's own limit for media; documents allow more but 100 MB is plenty here

func (s *sidecar) buildMedia(ctx context.Context, a *account, m *OutMedia, caption string, ci *waE2E.ContextInfo) (*waE2E.Message, error) {
	st, err := os.Stat(m.Path)
	if err != nil {
		return nil, fail(ErrMedia, "cannot read the file: "+err.Error())
	}
	if st.Size() > maxUpload {
		return nil, fail(ErrMedia, "the file is larger than 100 MB")
	}
	data, err := os.ReadFile(m.Path)
	if err != nil {
		return nil, fail(ErrMedia, "cannot read the file: "+err.Error())
	}
	mt := m.Mime
	if mt == "" {
		mt = mime.TypeByExtension(strings.ToLower(filepath.Ext(m.Path)))
	}
	name := m.Name
	if name == "" {
		name = filepath.Base(m.Path)
	}
	kind := m.Kind
	if kind == "" {
		switch {
		case strings.HasPrefix(mt, "image/"):
			kind = "image"
		case strings.HasPrefix(mt, "video/"):
			kind = "video"
		case strings.HasPrefix(mt, "audio/"):
			kind = "audio"
		default:
			kind = "document"
		}
	}
	if mt == "" {
		mt = "application/octet-stream"
	}
	appType := map[string]whatsmeow.MediaType{"image": whatsmeow.MediaImage, "sticker": whatsmeow.MediaImage, "video": whatsmeow.MediaVideo,
		"audio": whatsmeow.MediaAudio, "voice": whatsmeow.MediaAudio, "document": whatsmeow.MediaDocument}[kind]
	if appType == "" {
		return nil, fail(ErrBadRequest, "media kind must be image, video, audio, voice, document or sticker")
	}
	up, err := a.cli.Upload(ctx, data, appType)
	if err != nil {
		return nil, fail(ErrMedia, "upload failed: "+err.Error())
	}
	var capt *string
	if caption != "" {
		capt = new(caption)
	}
	switch kind {
	case "image":
		return &waE2E.Message{ImageMessage: &waE2E.ImageMessage{Caption: capt, Mimetype: new(mt), URL: &up.URL, DirectPath: &up.DirectPath,
			MediaKey: up.MediaKey, FileEncSHA256: up.FileEncSHA256, FileSHA256: up.FileSHA256, FileLength: new(up.FileLength), ContextInfo: ci}}, nil
	case "sticker":
		return &waE2E.Message{StickerMessage: &waE2E.StickerMessage{Mimetype: new(mt), URL: &up.URL, DirectPath: &up.DirectPath,
			MediaKey: up.MediaKey, FileEncSHA256: up.FileEncSHA256, FileSHA256: up.FileSHA256, FileLength: new(up.FileLength), ContextInfo: ci}}, nil
	case "video":
		return &waE2E.Message{VideoMessage: &waE2E.VideoMessage{Caption: capt, Mimetype: new(mt), URL: &up.URL, DirectPath: &up.DirectPath,
			MediaKey: up.MediaKey, FileEncSHA256: up.FileEncSHA256, FileSHA256: up.FileSHA256, FileLength: new(up.FileLength), ContextInfo: ci}}, nil
	case "audio", "voice":
		if kind == "voice" && mt == "audio/ogg" {
			mt = "audio/ogg; codecs=opus"
		}
		return &waE2E.Message{AudioMessage: &waE2E.AudioMessage{Mimetype: new(mt), PTT: new(kind == "voice"), URL: &up.URL, DirectPath: &up.DirectPath,
			MediaKey: up.MediaKey, FileEncSHA256: up.FileEncSHA256, FileSHA256: up.FileSHA256, FileLength: new(up.FileLength), ContextInfo: ci}}, nil
	default:
		return &waE2E.Message{DocumentMessage: &waE2E.DocumentMessage{Caption: capt, Mimetype: new(mt), FileName: new(name), Title: new(name), URL: &up.URL, DirectPath: &up.DirectPath,
			MediaKey: up.MediaKey, FileEncSHA256: up.FileEncSHA256, FileSHA256: up.FileSHA256, FileLength: new(up.FileLength), ContextInfo: ci}}, nil
	}
}

func (s *sidecar) download(ctx context.Context, r *Request) (any, error) {
	a, err := s.account(r.Account)
	if err != nil {
		return nil, err
	}
	if r.Handle == "" || r.Path == "" {
		return nil, fail(ErrBadRequest, "handle and path are required")
	}
	if !filepath.IsAbs(r.Path) {
		return nil, fail(ErrBadRequest, "path must be absolute")
	}
	m, err := decodeHandle(r.Handle)
	if err != nil {
		return nil, fail(ErrBadRequest, "bad media handle")
	}
	data, err := a.cli.DownloadAny(ctx, m)
	if err != nil {
		return nil, fail(ErrMedia, "download failed: "+err.Error())
	}
	if err := os.MkdirAll(filepath.Dir(r.Path), 0o700); err != nil {
		return nil, fail(ErrMedia, err.Error())
	}
	tmp := r.Path + ".part"
	if err := os.WriteFile(tmp, data, 0o600); err != nil {
		return nil, fail(ErrMedia, err.Error())
	}
	if err := os.Rename(tmp, r.Path); err != nil {
		_ = os.Remove(tmp)
		return nil, fail(ErrMedia, err.Error())
	}
	md := mediaOf(m)
	res := map[string]any{"path": r.Path, "size": len(data)}
	if md != nil {
		res["mime"] = md.Mime
		res["kind"] = md.Kind
	}
	return res, nil
}

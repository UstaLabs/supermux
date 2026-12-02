package main

// The room picker's chat list: "Message yourself", the account's groups, and its recent one-to-one chats.
//
// WhatsApp has no "list my chats" call. A linked device learns its chats from the phone once, in the history sync
// right after linking. (Asking for it again with RECENT_CONVERSATIONS_ON_DEMAND was tried on 2 Dec 2026: the phone
// never answered, so it is not sent.) From those blobs the sidecar keeps ONLY the chat list: the chat's id, when it was last
// active, and for a one-to-one chat the push name that person chose for themselves. Message content, contact-book
// names and everything else in the blob are dropped unread. After that, every message seen keeps the list current
// (id, push name, time; never its content). The list lives in this account's own session store, next to the keys.
//
// Decision (Tally, 2 Dec 2026), for spare and own numbers alike: the chat LIST is kept because the picker needs it and
// WhatsApp Web shows the same; "nothing outside a room is read" is about message content, which is never stored or
// read. Conditions: no content, no address book, local only (the account's 0600 session store), only chats active in
// the last 30 days, wiped when the account is unlinked or removed.

import (
	"context"
	"database/sql"
	"sync"
	"time"

	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/proto/waHistorySync"
	"go.mau.fi/whatsmeow/types"
)

const (
	recentChatsKept   = 300                 // per device; older ones are pruned
	recentChatsMaxAge = 30 * 24 * time.Hour // a chat quiet for longer drops off the list
	recentChatsListed = 100 // one-to-one chats offered in the picker
)

const recentChatsSchema = `CREATE TABLE IF NOT EXISTS supermux_recent_chats (
	device_jid    TEXT    NOT NULL,
	chat_jid      TEXT    NOT NULL,
	name          TEXT    NOT NULL DEFAULT '',
	last_activity INTEGER NOT NULL DEFAULT 0,
	PRIMARY KEY (device_jid, chat_jid)
)`

type recentChats struct {
	db *sql.DB
	mu sync.Mutex
	// push names from a PUSH_NAME blob for chats not listed yet (it may arrive before the conversations): in memory
	// only, applied when the chat shows up, never written as a contact list
	pending map[string]map[string]string
}

func newRecentChats(ctx context.Context, db *sql.DB) (*recentChats, error) {
	if _, err := db.ExecContext(ctx, recentChatsSchema); err != nil {
		return nil, err
	}
	return &recentChats{db: db, pending: map[string]map[string]string{}}, nil
}

// touch records that a chat was active. name may be "" (kept as is); at only moves forward.
func (r *recentChats) touch(device, chat, name string, at time.Time) {
	if r == nil || device == "" || chat == "" {
		return
	}
	r.mu.Lock()
	if name == "" {
		if p := r.pending[device]; p != nil {
			name = p[chat]
			delete(p, chat)
		}
	}
	r.mu.Unlock()
	ts := at.Unix()
	_, _ = r.db.Exec(`INSERT INTO supermux_recent_chats (device_jid, chat_jid, name, last_activity) VALUES (?, ?, ?, ?)
		ON CONFLICT (device_jid, chat_jid) DO UPDATE SET
			name = CASE WHEN excluded.name <> '' THEN excluded.name ELSE supermux_recent_chats.name END,
			last_activity = MAX(supermux_recent_chats.last_activity, excluded.last_activity)`, device, chat, name, ts)
}

// pushNames applies push names to listed chats and holds the rest in memory for chats listed later.
func (r *recentChats) pushNames(device string, names map[string]string) {
	if r == nil {
		return
	}
	for chat, name := range names {
		res, err := r.db.Exec(`UPDATE supermux_recent_chats SET name = ? WHERE device_jid = ? AND chat_jid = ?`, name, device, chat)
		if n, _ := res.RowsAffected(); err == nil && n > 0 {
			continue
		}
		r.mu.Lock()
		if r.pending[device] == nil {
			r.pending[device] = map[string]string{}
		}
		r.pending[device][chat] = name
		r.mu.Unlock()
	}
}

func (r *recentChats) prune(device string) {
	if r == nil {
		return
	}
	_, _ = r.db.Exec(`DELETE FROM supermux_recent_chats WHERE device_jid = ? AND (last_activity < ? OR chat_jid NOT IN (
		SELECT chat_jid FROM supermux_recent_chats WHERE device_jid = ? ORDER BY last_activity DESC LIMIT ?))`,
		device, time.Now().Add(-recentChatsMaxAge).Unix(), device, recentChatsKept)
}

func (r *recentChats) forget(device string) {
	if r == nil {
		return
	}
	_, _ = r.db.Exec(`DELETE FROM supermux_recent_chats WHERE device_jid = ?`, device)
	r.mu.Lock()
	delete(r.pending, device)
	r.mu.Unlock()
}

type recentRow struct {
	chat string
	name string
	at   int64
}

func (r *recentChats) list(device string) ([]recentRow, error) {
	if r == nil {
		return nil, nil
	}
	r.prune(device) // the 30-day trim happens on every read, so nothing older is ever offered or kept
	rows, err := r.db.Query(`SELECT chat_jid, name, last_activity FROM supermux_recent_chats WHERE device_jid = ? ORDER BY last_activity DESC`, device)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []recentRow
	for rows.Next() {
		var x recentRow
		if err := rows.Scan(&x.chat, &x.name, &x.at); err != nil {
			return nil, err
		}
		out = append(out, x)
	}
	return out, rows.Err()
}

// fromHistory takes the chat list out of a history-sync blob. Only the conversations' ids, last activity and the
// people's own push names are read; their messages are not looked at.
func chatsFromHistory(id identity, hs *waHistorySync.HistorySync) (touches []recentRow, names map[string]string) {
	names = map[string]string{}
	for _, p := range hs.GetPushnames() {
		j, err := types.ParseJID(p.GetID())
		if err != nil || p.GetPushname() == "" || j.Server == types.GroupServer {
			continue
		}
		names[id.ref(j, types.EmptyJID)] = p.GetPushname()
	}
	for _, c := range hs.GetConversations() {
		j, err := types.ParseJID(c.GetID())
		if err != nil || skipChat(j) {
			continue
		}
		var alt types.JID
		if pn := c.GetPnJID(); pn != "" {
			alt, _ = types.ParseJID(pn)
		}
		ref := id.ref(j, alt)
		if id.isSelf(j) {
			continue // "Message yourself" is always listed first anyway
		}
		at := int64(c.GetConversationTimestamp())
		if l := int64(c.GetLastMsgTimestamp()); l > at {
			at = l
		}
		name := ""
		if j.Server == types.GroupServer {
			name = c.GetName() // the group's own subject, not an address-book entry
		}
		touches = append(touches, recentRow{chat: ref, name: name, at: at})
	}
	return touches, names
}

// wantedHistory: the sync types that carry the chat list or push names. FULL history and per-chat on-demand
// history (message backfill) are never downloaded.
func wantedHistory(t waE2E.HistorySyncType) bool {
	switch t {
	case waE2E.HistorySyncType_INITIAL_BOOTSTRAP, waE2E.HistorySyncType_RECENT, waE2E.HistorySyncType_PUSH_NAME,
		waE2E.HistorySyncType_RECENT_CONVERSATIONS_ON_DEMAND: // should a phone ever volunteer one
		return true
	}
	return false
}

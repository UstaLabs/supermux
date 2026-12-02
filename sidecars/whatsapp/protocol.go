package main

// The wire protocol between the broker and this sidecar, as published by Channels Core in
// src/core/channels/sidecar-protocol.ts (protocol 1). One JSON object per line on stdin (requests) and stdout
// (replies and events). Nothing else is ever written to stdout; logs go to stderr.
//
//	request   {"id": "7", "op": "send", "params": {...}}
//	reply     {"id": "7", "ok": true, "result": {...}}
//	          {"id": "7", "ok": false, "error": {"code": "...", "message": "...", "retry_after_sec"?: n}}
//	event     {"event": "message", "data": {...}}        data = a ConnectorEvent (connector.ts) minus its type
//
// `account` is always the broker's account id (a_…). Which whatsmeow device serves it is set by `open`.

import (
	"bufio"
	"encoding/json"
	"io"
	"sync"
)

const ProtocolVersion = 1

type Request struct {
	ID     string          `json:"id"`
	Op     string          `json:"op"`
	Params json.RawMessage `json:"params"`
}

// Params is the union of every op's params; each op reads the fields it needs.
type Params struct {
	Protocol int    `json:"protocol,omitempty"`
	Account  string `json:"account,omitempty"`

	// open / close
	Store     string `json:"store,omitempty"`
	DeviceJID string `json:"device_jid,omitempty"` // "" = a new, unlinked device; "auto" = the store's one unclaimed device, else a new one
	Forget    bool   `json:"forget,omitempty"`
	// OwnIdentity: the account is the owner's own number ("Mine"), not a spare. The picker's chat list is then kept in
	// memory only and the phone's link-time history is not downloaded. Absent counts as true (the private side).
	OwnIdentity *bool `json:"own_identity,omitempty"`

	// login
	Method string `json:"method,omitempty"` // qr | phone
	Phone  string `json:"phone,omitempty"`

	// send / edit / revoke / react / mark_read
	Chat          string     `json:"chat,omitempty"`
	Text          string     `json:"text,omitempty"`
	ReplyTo       string     `json:"reply_to,omitempty"`
	ReplyToSender string     `json:"reply_to_sender,omitempty"` // optional: the quoted message's sender ref, when the broker knows it
	Thread        string     `json:"thread,omitempty"`
	Files         []OutFile  `json:"files,omitempty"`
	Mentions      []string   `json:"mentions,omitempty"`
	ExtID         string     `json:"ext_id,omitempty"`
	ExtIDs        []string   `json:"ext_ids,omitempty"`
	Sender        string     `json:"sender,omitempty"` // optional for react: the target message's sender ref
	Emoji         *string    `json:"emoji,omitempty"`

	// media
	Ref  string `json:"ref,omitempty"`
	Dest string `json:"dest,omitempty"`
}

type OutFile struct {
	Path string `json:"path"`
	Kind string `json:"kind"` // FileKind: photo | document | voice | audio | video | sticker
	Name string `json:"name"`
	Mime string `json:"mime,omitempty"`
}

type ErrorBody struct {
	Code          string `json:"code"`
	Message       string `json:"message"`
	RetryAfterSec int    `json:"retry_after_sec,omitempty"`
}

type Reply struct {
	ID     string     `json:"id"`
	OK     bool       `json:"ok"`
	Result any        `json:"result,omitempty"`
	Error  *ErrorBody `json:"error,omitempty"`
}

// ConnectorErrorCode (connector.ts).
const (
	ErrUnsupported  = "unsupported"
	ErrWindowClosed = "window_closed"
	ErrTooLarge     = "too_large"
	ErrRateLimited  = "rate_limited"
	ErrLoggedOut    = "logged_out"
	ErrNotFound     = "not_found"
	ErrService      = "service_error"
)

type opError struct {
	code string
	msg  string
}

func (e *opError) Error() string { return e.msg }

func fail(code, msg string) error { return &opError{code: code, msg: msg} }

// ---- events: ConnectorEvent shapes (connector.ts) ----

type EvChat struct {
	Ref  string `json:"ref"`
	Name string `json:"name"`
	Kind string `json:"kind"` // RoomKind: direct | group
}

type EvSender struct {
	Ref    string `json:"ref"`
	Name   string `json:"name"`
	IsSelf bool   `json:"is_self"`
	IsBot  bool   `json:"is_bot,omitempty"`
}

type EvMention struct {
	Ref    string `json:"ref"`
	Name   string `json:"name,omitempty"`
	IsSelf bool   `json:"is_self"`
}

type EvReplyTo struct {
	ExtID        string `json:"ext_id"`
	SenderIsSelf bool   `json:"sender_is_self"`
}

type EvFile struct {
	Ref  string `json:"ref"`
	Kind string `json:"kind"`
	Name string `json:"name,omitempty"`
	Mime string `json:"mime,omitempty"`
	Size uint64 `json:"size,omitempty"`
	// Extra to the contract: a voice note's or video's length.
	Seconds uint32 `json:"seconds,omitempty"`
}

// InboundRoomMessage.
type EvMessageBody struct {
	ExtID    string      `json:"ext_id"`
	At       string      `json:"at"`
	Sender   EvSender    `json:"sender"`
	Text     string      `json:"text"`
	Mentions []EvMention `json:"mentions"`
	ReplyTo  *EvReplyTo  `json:"reply_to"`
	Thread   *string     `json:"thread"`
	Files    []EvFile    `json:"files"`
	// Extras to the contract, ignored by a broker that does not know them.
	Unsupported string `json:"unsupported,omitempty"` // location | contact | poll | event: shown as a placeholder
	Forwarded   bool   `json:"forwarded,omitempty"`
}

type EvMessage struct {
	Account string        `json:"account"`
	Chat    EvChat        `json:"chat"`
	Message EvMessageBody `json:"message"`
}

type EvEdited struct {
	Account string `json:"account"`
	Chat    string `json:"chat"`
	ExtID   string `json:"ext_id"`
	Text    string `json:"text"`
	At      string `json:"at"`
	BySelf  bool   `json:"by_self"`
}

type EvDeleted struct {
	Account string `json:"account"`
	Chat    string `json:"chat"`
	ExtID   string `json:"ext_id"`
	At      string `json:"at"`
	BySelf  bool   `json:"by_self"`
}

type EvReaction struct {
	Account string   `json:"account"`
	Chat    string   `json:"chat"`
	ExtID   string   `json:"ext_id"`
	Emoji   string   `json:"emoji"`
	Sender  EvSender `json:"sender"`
	At      string   `json:"at"`
}

// event wraps a converted ConnectorEvent with its wire name.
type event struct {
	name string
	data any
}

// ---- line IO ----

type wire struct {
	mu  sync.Mutex
	out *bufio.Writer
}

func newWire(w io.Writer) *wire { return &wire{out: bufio.NewWriter(w)} }

func (w *wire) write(v any) {
	b, err := json.Marshal(v)
	if err != nil {
		return // every value we write is plain data; an encoding failure is a bug, never a half line
	}
	w.mu.Lock()
	defer w.mu.Unlock()
	_, _ = w.out.Write(b)
	_ = w.out.WriteByte('\n')
	_ = w.out.Flush()
}

func (w *wire) event(name string, data any) {
	w.write(struct {
		Event string `json:"event"`
		Data  any    `json:"data"`
	}{name, data})
}

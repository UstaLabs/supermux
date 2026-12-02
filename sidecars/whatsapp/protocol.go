package main

// The wire protocol between the broker and this sidecar: one JSON object per line on stdin (requests) and
// stdout (responses and events). Nothing else is ever written to stdout; logs go to stderr.
//
//	request   {"id": 7, "op": "send", ...op fields}
//	response  {"id": 7, "ok": true, "result": {...}}   or   {"id": 7, "ok": false, "error": {"code": "...", "message": "..."}}
//	event     {"event": "message", ...}
//
// The TypeScript mirror is src/channels/whatsapp-linked/protocol.ts; keep the two in step and bump
// ProtocolVersion on any incompatible change.

import (
	"bufio"
	"encoding/json"
	"io"
	"sync"
)

const ProtocolVersion = 1

type Request struct {
	ID int64  `json:"id"`
	Op string `json:"op"`

	Account string `json:"account,omitempty"` // the device JID, e.g. "6285…:12@s.whatsapp.net"
	Chat    string `json:"chat,omitempty"`

	// login.start / login.cancel
	LoginID string `json:"login_id,omitempty"`
	Method  string `json:"method,omitempty"` // "qr" | "phone"
	Phone   string `json:"phone,omitempty"`

	// send / edit / revoke / react
	Text     string     `json:"text,omitempty"`
	ReplyTo  *ReplyRef  `json:"reply_to,omitempty"`
	Mentions []string   `json:"mentions,omitempty"`
	Media    *OutMedia  `json:"media,omitempty"`
	Message  string     `json:"message,omitempty"` // target message id for edit / revoke / react
	Sender   string     `json:"sender,omitempty"`  // target message's sender for react / revoke of others' messages
	Emoji    *string    `json:"emoji,omitempty"`   // "" removes a reaction
	On       *bool      `json:"on,omitempty"`      // typing
	Handle   string     `json:"handle,omitempty"`  // media.download
	Path     string     `json:"path,omitempty"`    // media.download destination
	Chats    []string   `json:"chats,omitempty"`   // watch
	All      bool       `json:"all,omitempty"`     // watch
}

type ReplyRef struct {
	ID     string `json:"id"`
	Sender string `json:"sender,omitempty"`
	Text   string `json:"text,omitempty"`
}

type OutMedia struct {
	Path string `json:"path"`
	Kind string `json:"kind"` // image | video | audio | voice | document | sticker
	Mime string `json:"mime,omitempty"`
	Name string `json:"name,omitempty"`
}

type ErrorBody struct {
	Code    string `json:"code"`
	Message string `json:"message"`
}

type Response struct {
	ID     int64      `json:"id"`
	OK     bool       `json:"ok"`
	Result any        `json:"result,omitempty"`
	Error  *ErrorBody `json:"error,omitempty"`
}

// Error codes the broker can branch on.
const (
	ErrBadRequest    = "bad_request"
	ErrUnknownOp     = "unknown_op"
	ErrNoAccount     = "no_account"
	ErrNotConnected  = "not_connected"
	ErrNotAllowed    = "not_allowed" // e.g. editing someone else's message
	ErrTooLate       = "too_late"    // outside the service's edit / delete window
	ErrMedia         = "media"
	ErrSend          = "send_failed"
	ErrLogin         = "login_failed"
	ErrInternal      = "internal"
)

type opError struct {
	code string
	msg  string
}

func (e *opError) Error() string { return e.msg }

func fail(code, msg string) error { return &opError{code: code, msg: msg} }

// ---- events ----

type AccountInfo struct {
	Account       string `json:"account"`        // device JID (with device part)
	Number        string `json:"number"`         // the phone number's JID, no device part
	LID           string `json:"lid,omitempty"`  // the account's own LID, no device part
	PushName      string `json:"push_name,omitempty"`
	State         string `json:"state"` // idle | connecting | connected | disconnected | logged_out | outdated | banned | replaced
	Reason        string `json:"reason,omitempty"`
	LastConnected string `json:"last_connected,omitempty"` // RFC 3339
}

type InMedia struct {
	Kind     string `json:"kind"` // image | video | audio | voice | document | sticker
	Mime     string `json:"mime,omitempty"`
	Size     uint64 `json:"size,omitempty"`
	Name     string `json:"name,omitempty"`
	Seconds  uint32 `json:"seconds,omitempty"`
	Handle   string `json:"handle"` // opaque; pass to media.download
}

type Quoted struct {
	ID     string `json:"id"`
	Sender string `json:"sender,omitempty"`
	// FromAccount is true when the quoted message was sent from this account's number (by the owner's phone
	// OR by this sidecar). Whether it was the Agent's is the broker's call: it matches ID against its own sends.
	FromAccount bool   `json:"from_account"`
	Text        string `json:"text,omitempty"`
}

type MessageEvent struct {
	Event        string   `json:"event"` // "message"
	Account      string   `json:"account"`
	Chat         string   `json:"chat"`
	ChatAlt      string   `json:"chat_alt,omitempty"`
	ChatType     string   `json:"chat_type"` // dm | group | self
	ID           string   `json:"id"`
	Sender       string   `json:"sender"`
	SenderAlt    string   `json:"sender_alt,omitempty"`
	SenderName   string   `json:"sender_name,omitempty"`
	FromMe       bool     `json:"from_me"` // sent from this account's number (the owner's phone or another linked device)
	TS           string   `json:"ts"`
	Text         string   `json:"text,omitempty"`
	Mentions     []string `json:"mentions,omitempty"`
	MentionsSelf bool     `json:"mentions_self"`
	Quoted       *Quoted  `json:"quoted,omitempty"`
	Media        *InMedia `json:"media,omitempty"`
	Unsupported  string   `json:"unsupported,omitempty"` // e.g. "location", "poll", "contact": shown as a placeholder
	Forwarded    bool     `json:"forwarded,omitempty"`
}

type EditEvent struct {
	Event   string `json:"event"` // "message.edited"
	Account string `json:"account"`
	Chat    string `json:"chat"`
	ID      string `json:"id"` // the edited message
	Sender  string `json:"sender"`
	FromMe  bool   `json:"from_me"`
	Text    string `json:"text"`
	TS      string `json:"ts"`
}

type DeleteEvent struct {
	Event   string `json:"event"` // "message.deleted"
	Account string `json:"account"`
	Chat    string `json:"chat"`
	ID      string `json:"id"`
	Sender  string `json:"sender"`
	FromMe  bool   `json:"from_me"`
	TS      string `json:"ts"`
}

type ReactionEvent struct {
	Event        string `json:"event"` // "reaction"
	Account      string `json:"account"`
	Chat         string `json:"chat"`
	ID           string `json:"id"` // the message reacted to
	TargetFromMe bool   `json:"target_from_me"`
	Sender       string `json:"sender"`
	SenderName   string `json:"sender_name,omitempty"`
	FromMe       bool   `json:"from_me"`
	Emoji        string `json:"emoji"` // "" = reaction removed
	TS           string `json:"ts"`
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
		b, _ = json.Marshal(map[string]any{"event": "log", "level": "error", "message": "unencodable event: " + err.Error()})
	}
	w.mu.Lock()
	defer w.mu.Unlock()
	_, _ = w.out.Write(b)
	_ = w.out.WriteByte('\n')
	_ = w.out.Flush()
}

func (w *wire) event(name string, fields map[string]any) {
	m := map[string]any{"event": name}
	for k, v := range fields {
		m[k] = v
	}
	w.write(m)
}

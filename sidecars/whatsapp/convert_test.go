package main

import (
	"encoding/json"
	"strings"
	"testing"
	"time"

	"go.mau.fi/whatsmeow/proto/waCommon"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
)

// Fixed, made-up numbers: never real ones in a public repo.
var (
	ownPN   = types.NewJID("15550000001", types.DefaultUserServer)
	ownLID  = types.NewJID("90000000000001", types.HiddenUserServer)
	otherPN = types.NewJID("15550000002", types.DefaultUserServer)
	otherL  = types.NewJID("90000000000002", types.HiddenUserServer)
	group   = types.NewJID("120363000000000001", types.GroupServer)
)

func testID() identity {
	return identity{account: "a_test", pn: ownPN, lid: ownLID,
		toPN: func(j types.JID) (types.JID, bool) {
			if j.User == otherL.User {
				return otherPN, true
			}
			return types.EmptyJID, false
		}}
}

func msgEvt(chat, sender types.JID, fromMe bool, m *waE2E.Message) *events.Message {
	return &events.Message{Info: types.MessageInfo{
		MessageSource: types.MessageSource{Chat: chat, Sender: sender, IsFromMe: fromMe, IsGroup: chat.Server == types.GroupServer},
		ID:            "3EB0AAAA", PushName: "Someone", Timestamp: time.Unix(1764633600, 0),
	}, Message: m}
}

func conv(t *testing.T, e *events.Message) *event {
	t.Helper()
	ev, _ := convertMessage(testID(), e, func(types.JID) string { return "Family" })
	return ev
}

func asMsg(t *testing.T, ev *event) *EvMessage {
	t.Helper()
	if ev == nil || ev.name != "message" {
		t.Fatalf("expected a message event, got %+v", ev)
	}
	return ev.data.(*EvMessage)
}

func TestGroupMentionOfOwnLIDIsSelf(t *testing.T) {
	m := &waE2E.Message{ExtendedTextMessage: &waE2E.ExtendedTextMessage{Text: new("@9000 hi"), ContextInfo: &waE2E.ContextInfo{
		MentionedJID: []string{ownLID.String(), otherPN.String()},
	}}}
	out := asMsg(t, conv(t, msgEvt(group, otherL, false, m)))
	if out.Chat.Kind != "group" || out.Chat.Name != "Family" || out.Message.Sender.IsSelf {
		t.Fatalf("got %+v", out)
	}
	// the sender's LID is resolved to the number through the LID map
	if out.Message.Sender.Ref != otherPN.String() {
		t.Fatalf("sender %q", out.Message.Sender.Ref)
	}
	ms := out.Message.Mentions
	if len(ms) != 2 || !ms[0].IsSelf || ms[0].Ref != ownPN.String() || ms[1].IsSelf {
		t.Fatalf("mentions %+v", ms)
	}
}

func TestReplyToOwnNumberCarriesQuotedID(t *testing.T) {
	m := &waE2E.Message{ExtendedTextMessage: &waE2E.ExtendedTextMessage{Text: new("yes please"), ContextInfo: &waE2E.ContextInfo{
		StanzaID: new("3EB0SENT"), Participant: new(ownLID.String()), QuotedMessage: &waE2E.Message{Conversation: new("shall I?")},
	}}}
	out := asMsg(t, conv(t, msgEvt(group, otherPN, false, m)))
	if out.Message.ReplyTo == nil || out.Message.ReplyTo.ExtID != "3EB0SENT" || !out.Message.ReplyTo.SenderIsSelf {
		t.Fatalf("reply_to %+v", out.Message.ReplyTo)
	}
	if len(out.Message.Mentions) != 0 {
		t.Fatal("a reply is not a mention")
	}
}

func TestSelfChatViaLIDHasOneRef(t *testing.T) {
	a := asMsg(t, conv(t, msgEvt(ownLID, ownLID, true, &waE2E.Message{Conversation: new("note to self")})))
	b := asMsg(t, conv(t, msgEvt(ownPN, ownPN, true, &waE2E.Message{Conversation: new("again")})))
	if a.Chat.Ref != ownPN.String() || b.Chat.Ref != ownPN.String() || a.Chat.Kind != "direct" || !a.Message.Sender.IsSelf {
		t.Fatalf("got %+v / %+v", a.Chat, b.Chat)
	}
}

func TestDMViaLIDUsesTheMessagesOwnPhoneNumber(t *testing.T) {
	e := msgEvt(types.NewJID("90000000000099", types.HiddenUserServer), types.NewJID("90000000000099", types.HiddenUserServer), false, &waE2E.Message{Conversation: new("hi")})
	e.Info.SenderAlt = types.NewJID("15550000099", types.DefaultUserServer)
	out := asMsg(t, conv(t, e))
	if out.Chat.Ref != "15550000099@s.whatsapp.net" || out.Message.Sender.Ref != "15550000099@s.whatsapp.net" || out.Chat.Name != "Someone" {
		t.Fatalf("got %+v", out)
	}
}

func TestNameInTextIsNotAMention(t *testing.T) {
	out := asMsg(t, conv(t, msgEvt(group, otherPN, false, &waE2E.Message{Conversation: new("hey supermux, and @15550000001")})))
	if len(out.Message.Mentions) != 0 {
		t.Fatal("typed text must never count as a mention")
	}
}

func TestEditRevokeReaction(t *testing.T) {
	edit := &waE2E.Message{ProtocolMessage: &waE2E.ProtocolMessage{Type: waE2E.ProtocolMessage_MESSAGE_EDIT.Enum(),
		Key: &waCommon.MessageKey{ID: new("3EB0OLD")}, EditedMessage: &waE2E.Message{Conversation: new("fixed")}}}
	ev := conv(t, msgEvt(group, otherPN, false, edit))
	if e, ok := ev.data.(*EvEdited); ev.name != "edited" || !ok || e.ExtID != "3EB0OLD" || e.Text != "fixed" || e.BySelf {
		t.Fatalf("edit %+v", ev)
	}
	rev := &waE2E.Message{ProtocolMessage: &waE2E.ProtocolMessage{Type: waE2E.ProtocolMessage_REVOKE.Enum(), Key: &waCommon.MessageKey{ID: new("3EB0GONE")}}}
	ev = conv(t, msgEvt(ownPN, ownPN, true, rev))
	if d, ok := ev.data.(*EvDeleted); ev.name != "deleted" || !ok || d.ExtID != "3EB0GONE" || !d.BySelf {
		t.Fatalf("revoke %+v", ev)
	}
	react := &waE2E.Message{ReactionMessage: &waE2E.ReactionMessage{Key: &waCommon.MessageKey{ID: new("3EB0MINE"), FromMe: new(true)}, Text: new("👍")}}
	ev = conv(t, msgEvt(group, otherPN, false, react))
	if r, ok := ev.data.(*EvReaction); ev.name != "reaction" || !ok || r.ExtID != "3EB0MINE" || r.Emoji != "👍" || r.Sender.Ref != otherPN.String() {
		t.Fatalf("reaction %+v", ev)
	}
	other := &waE2E.Message{ProtocolMessage: &waE2E.ProtocolMessage{Type: waE2E.ProtocolMessage_APP_STATE_SYNC_KEY_SHARE.Enum()}}
	if conv(t, msgEvt(ownPN, ownPN, true, other)) != nil {
		t.Fatal("protocol chatter must not reach the broker")
	}
}

func TestStatusAndNewsletterAreNeverRead(t *testing.T) {
	m := &waE2E.Message{Conversation: new("story")}
	if conv(t, msgEvt(types.StatusBroadcastJID, otherPN, false, m)) != nil {
		t.Fatal("status must be skipped")
	}
	if conv(t, msgEvt(types.NewJID("1", types.NewsletterServer), otherPN, false, m)) != nil {
		t.Fatal("newsletters must be skipped")
	}
}

func TestMediaRefRoundTrips(t *testing.T) {
	m := &waE2E.Message{AudioMessage: &waE2E.AudioMessage{PTT: new(true), Mimetype: new("audio/ogg; codecs=opus"), Seconds: new(uint32(4)),
		FileLength: new(uint64(9000)), MediaKey: []byte{1, 2, 3}, DirectPath: new("/v/t62/x")}}
	out := asMsg(t, conv(t, msgEvt(otherPN, otherPN, false, m)))
	if len(out.Message.Files) != 1 || out.Message.Files[0].Kind != "voice" || out.Message.Files[0].Seconds != 4 {
		t.Fatalf("files %+v", out.Message.Files)
	}
	back, err := decodeRef(out.Message.Files[0].Ref)
	if err != nil || back.GetAudioMessage().GetDirectPath() != "/v/t62/x" || len(back.GetAudioMessage().GetMediaKey()) != 3 {
		t.Fatalf("ref did not round-trip: %v", err)
	}
	img := asMsg(t, conv(t, msgEvt(otherPN, otherPN, false, &waE2E.Message{ImageMessage: &waE2E.ImageMessage{Caption: new("look")}})))
	if img.Message.Files[0].Kind != "photo" || img.Message.Text != "look" {
		t.Fatalf("image %+v", img.Message)
	}
}

func TestUnsupportedKindsBecomePlaceholders(t *testing.T) {
	out := asMsg(t, conv(t, msgEvt(otherPN, otherPN, false, &waE2E.Message{LocationMessage: &waE2E.LocationMessage{}})))
	if out.Message.Unsupported != "location" {
		t.Fatalf("got %+v", out)
	}
}

// The wire shape is exactly connector.ts' ConnectorEvent minus type: required arrays present (never null).
func TestMessageWireShape(t *testing.T) {
	ev := conv(t, msgEvt(otherPN, otherPN, false, &waE2E.Message{Conversation: new("hi")}))
	b, _ := json.Marshal(ev.data)
	s := string(b)
	for _, want := range []string{`"mentions":[]`, `"files":[]`, `"reply_to":null`, `"thread":null`, `"is_self":false`, `"kind":"direct"`} {
		if !strings.Contains(s, want) {
			t.Fatalf("missing %s in %s", want, s)
		}
	}
}

func TestPseudoVersionTime(t *testing.T) {
	tm, ok := pseudoVersionTime("v0.0.0-20261130232652-189ca997a8a8")
	if !ok || tm.Format("2006-01-02") != "2026-11-30" {
		t.Fatalf("got %v %v", tm, ok)
	}
}

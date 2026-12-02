package main

import (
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
	return identity{account: "15550000001:7@s.whatsapp.net", pn: ownPN, lid: ownLID,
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

func TestGroupMentionOfOwnLIDIsMentionsSelf(t *testing.T) {
	m := &waE2E.Message{ExtendedTextMessage: &waE2E.ExtendedTextMessage{Text: new("@9000 hi"), ContextInfo: &waE2E.ContextInfo{
		MentionedJID: []string{ownLID.String(), otherPN.String()},
	}}}
	out, ok := convertMessage(testID(), msgEvt(group, otherL, false, m)).(*MessageEvent)
	if !ok {
		t.Fatal("expected a MessageEvent")
	}
	if out.ChatType != "group" || !out.MentionsSelf || out.FromMe {
		t.Fatalf("got %+v", out)
	}
	// the sender's LID is resolved to the number, with the LID kept as the alternative
	if out.Sender != otherPN.String() || out.SenderAlt != otherL.String() {
		t.Fatalf("sender %q alt %q", out.Sender, out.SenderAlt)
	}
	if len(out.Mentions) != 2 || out.Mentions[0] != ownPN.String() {
		t.Fatalf("mentions %v", out.Mentions)
	}
}

func TestReplyToOwnMessageCarriesQuotedID(t *testing.T) {
	m := &waE2E.Message{ExtendedTextMessage: &waE2E.ExtendedTextMessage{Text: new("yes please"), ContextInfo: &waE2E.ContextInfo{
		StanzaID: new("3EB0SENT"), Participant: new(ownPN.String()), QuotedMessage: &waE2E.Message{Conversation: new("shall I?")},
	}}}
	out := convertMessage(testID(), msgEvt(group, otherPN, false, m)).(*MessageEvent)
	if out.Quoted == nil || out.Quoted.ID != "3EB0SENT" || !out.Quoted.FromAccount || out.Quoted.Text != "shall I?" {
		t.Fatalf("quoted %+v", out.Quoted)
	}
	if out.MentionsSelf {
		t.Fatal("a reply is not a mention")
	}
}

func TestSelfChatViaLIDIsCanonicalisedToNumber(t *testing.T) {
	out := convertMessage(testID(), msgEvt(ownLID, ownLID, true, &waE2E.Message{Conversation: new("note to self")})).(*MessageEvent)
	if out.ChatType != "self" || out.Chat != ownPN.String() || out.ChatAlt != ownLID.String() || !out.FromMe {
		t.Fatalf("got %+v", out)
	}
}

func TestNameInTextIsNotAMention(t *testing.T) {
	out := convertMessage(testID(), msgEvt(group, otherPN, false, &waE2E.Message{Conversation: new("hey supermux, and @15550000001")})).(*MessageEvent)
	if out.MentionsSelf {
		t.Fatal("typed text must never count as a mention")
	}
}

func TestEditRevokeReaction(t *testing.T) {
	id := testID()
	edit := &waE2E.Message{ProtocolMessage: &waE2E.ProtocolMessage{Type: waE2E.ProtocolMessage_MESSAGE_EDIT.Enum(),
		Key: &waCommon.MessageKey{ID: new("3EB0OLD")}, EditedMessage: &waE2E.Message{Conversation: new("fixed")}}}
	e, ok := convertMessage(id, msgEvt(group, otherPN, false, edit)).(*EditEvent)
	if !ok || e.ID != "3EB0OLD" || e.Text != "fixed" || e.Event != "message.edited" {
		t.Fatalf("edit %+v", e)
	}
	rev := &waE2E.Message{ProtocolMessage: &waE2E.ProtocolMessage{Type: waE2E.ProtocolMessage_REVOKE.Enum(), Key: &waCommon.MessageKey{ID: new("3EB0GONE")}}}
	d, ok := convertMessage(id, msgEvt(group, otherPN, false, rev)).(*DeleteEvent)
	if !ok || d.ID != "3EB0GONE" {
		t.Fatalf("revoke %+v", d)
	}
	react := &waE2E.Message{ReactionMessage: &waE2E.ReactionMessage{Key: &waCommon.MessageKey{ID: new("3EB0MINE"), FromMe: new(true)}, Text: new("👍")}}
	r, ok := convertMessage(id, msgEvt(group, otherPN, false, react)).(*ReactionEvent)
	if !ok || r.ID != "3EB0MINE" || !r.TargetFromMe || r.Emoji != "👍" {
		t.Fatalf("reaction %+v", r)
	}
	// any other protocol message is dropped
	other := &waE2E.Message{ProtocolMessage: &waE2E.ProtocolMessage{Type: waE2E.ProtocolMessage_APP_STATE_SYNC_KEY_SHARE.Enum()}}
	if convertMessage(id, msgEvt(ownPN, ownPN, true, other)) != nil {
		t.Fatal("protocol chatter must not reach the broker")
	}
}

func TestStatusAndNewsletterAreNeverRead(t *testing.T) {
	m := &waE2E.Message{Conversation: new("story")}
	if convertMessage(testID(), msgEvt(types.StatusBroadcastJID, otherPN, false, m)) != nil {
		t.Fatal("status must be skipped")
	}
	if convertMessage(testID(), msgEvt(types.NewJID("1", types.NewsletterServer), otherPN, false, m)) != nil {
		t.Fatal("newsletters must be skipped")
	}
}

func TestMediaHandleRoundTrips(t *testing.T) {
	m := &waE2E.Message{AudioMessage: &waE2E.AudioMessage{PTT: new(true), Mimetype: new("audio/ogg; codecs=opus"), Seconds: new(uint32(4)),
		FileLength: new(uint64(9000)), MediaKey: []byte{1, 2, 3}, DirectPath: new("/v/t62/x")}}
	out := convertMessage(testID(), msgEvt(otherPN, otherPN, false, m)).(*MessageEvent)
	if out.Media == nil || out.Media.Kind != "voice" || out.Media.Seconds != 4 || out.ChatType != "dm" {
		t.Fatalf("media %+v", out.Media)
	}
	back, err := decodeHandle(out.Media.Handle)
	if err != nil || back.GetAudioMessage().GetDirectPath() != "/v/t62/x" || len(back.GetAudioMessage().GetMediaKey()) != 3 {
		t.Fatalf("handle did not round-trip: %v", err)
	}
}

func TestUnsupportedKindsBecomePlaceholders(t *testing.T) {
	out := convertMessage(testID(), msgEvt(otherPN, otherPN, false, &waE2E.Message{LocationMessage: &waE2E.LocationMessage{}})).(*MessageEvent)
	if out.Unsupported != "location" {
		t.Fatalf("got %+v", out)
	}
}

func TestPseudoVersionTime(t *testing.T) {
	tm, ok := pseudoVersionTime("v0.0.0-20261130232652-189ca997a8a8")
	if !ok || tm.Format("2006-01-02") != "2026-11-30" {
		t.Fatalf("got %v %v", tm, ok)
	}
}

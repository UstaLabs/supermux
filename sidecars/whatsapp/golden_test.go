package main

import (
	"encoding/json"
	"flag"
	"os"
	"path/filepath"
	"testing"

	"go.mau.fi/whatsmeow/proto/waCommon"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
)

var update = flag.Bool("update", false, "rewrite testdata/events/*.json from the converter")

// Golden wire lines: exactly what the sidecar writes for real WhatsApp event shapes (made-up numbers). The broker
// replays them through the Channels router (src/channels/whatsapp-linked/router.test.ts), so the router is tested
// against the converter's real output, not a hand-written guess. AGENT_EXT stands for an id the Agent sent.
func TestGoldenWireEvents(t *testing.T) {
	quoteOwn := func(text string) *waE2E.Message {
		return &waE2E.Message{ExtendedTextMessage: &waE2E.ExtendedTextMessage{Text: new(text), ContextInfo: &waE2E.ContextInfo{
			StanzaID: new("AGENT_EXT"), Participant: new(ownPN.String()), QuotedMessage: &waE2E.Message{Conversation: new("…")}}}}
	}
	cases := map[string]*events.Message{
		"self_plain":          msgEvt(ownPN, ownPN, true, &waE2E.Message{Conversation: new("buy milk on the way home")}),
		"self_reply_to_agent": msgEvt(ownLID, ownLID, true, quoteOwn("yes, book it")),
		"self_trigger":        msgEvt(ownPN, ownPN, true, &waE2E.Message{Conversation: new("Miso, what's on today?")}),
		"group_mention_self": msgEvt(group, otherL, false, &waE2E.Message{ExtendedTextMessage: &waE2E.ExtendedTextMessage{
			Text: new("@90000000000001 can you check?"), ContextInfo: &waE2E.ContextInfo{MentionedJID: []string{ownLID.String()}}}}),
		"group_name_in_text":   msgEvt(group, otherPN, false, &waE2E.Message{Conversation: new("hey Miso are you there")}),
		"group_reply_to_agent": msgEvt(group, otherPN, false, quoteOwn("thanks!")),
		"group_edit": msgEvt(group, otherPN, false, &waE2E.Message{ProtocolMessage: &waE2E.ProtocolMessage{Type: waE2E.ProtocolMessage_MESSAGE_EDIT.Enum(),
			Key: &waCommon.MessageKey{ID: new("3EB0GROUP1")}, EditedMessage: &waE2E.Message{Conversation: new("hey Miso are you there? (edited)")}}}),
		"group_reaction": msgEvt(group, otherPN, false, &waE2E.Message{ReactionMessage: &waE2E.ReactionMessage{
			Key: &waCommon.MessageKey{ID: new("AGENT_EXT"), FromMe: new(true)}, Text: new("❤️")}}),
		"group_delete": msgEvt(group, otherPN, false, &waE2E.Message{ProtocolMessage: &waE2E.ProtocolMessage{Type: waE2E.ProtocolMessage_REVOKE.Enum(),
			Key: &waCommon.MessageKey{ID: new("3EB0GROUP1")}}}),
		"dm_voice": msgEvt(otherPN, otherPN, false, &waE2E.Message{AudioMessage: &waE2E.AudioMessage{PTT: new(true), Mimetype: new("audio/ogg; codecs=opus"),
			Seconds: new(uint32(3)), FileLength: new(uint64(4096)), DirectPath: new("/v/t62/fake"), MediaKey: []byte{9}}}),
	}
	ids := map[string]string{"group_name_in_text": "3EB0GROUP1"}
	dir := filepath.Join("testdata", "events")
	if *update {
		_ = os.MkdirAll(dir, 0o755)
	}
	for name, e := range cases {
		if id, ok := ids[name]; ok {
			e.Info.ID = id
		} else {
			e.Info.ID = "3EB0" + name
		}
		ev, _ := convertMessage(testID(), e, func(types.JID) string { return "Family" })
		if ev == nil {
			t.Fatalf("%s: no event", name)
		}
		got, _ := json.MarshalIndent(map[string]any{"event": ev.name, "data": ev.data}, "", "  ")
		path := filepath.Join(dir, name+".json")
		if *update {
			if err := os.WriteFile(path, append(got, '\n'), 0o644); err != nil {
				t.Fatal(err)
			}
			continue
		}
		want, err := os.ReadFile(path)
		if err != nil {
			t.Fatalf("%s: %v (run go test -run Golden -update)", name, err)
		}
		if string(want) != string(got)+"\n" {
			t.Fatalf("%s: the wire changed; review and run go test -run Golden -update\n got: %s", name, got)
		}
	}
}

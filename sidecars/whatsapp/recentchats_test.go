package main

import (
	"bytes"
	"context"
	"database/sql"
	"path/filepath"
	"testing"
	"time"

	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/proto/waHistorySync"
	"go.mau.fi/whatsmeow/proto/waWeb"
	"go.mau.fi/whatsmeow/types"
	waLog "go.mau.fi/whatsmeow/util/log"
)

func testRecent(t *testing.T) *recentChats {
	db, err := sql.Open("sqlite", "file:"+filepath.Join(t.TempDir(), "s.db"))
	if err != nil {
		t.Fatal(err)
	}
	r, err := newRecentChats(context.Background(), db)
	if err != nil {
		t.Fatal(err)
	}
	return r
}

func TestRecentChatsKeepNamesAndOnlyMoveForward(t *testing.T) {
	r := testRecent(t)
	r.touch("d", "a@s.whatsapp.net", "Ayşe", time.Unix(100, 0))
	r.touch("d", "a@s.whatsapp.net", "", time.Unix(50, 0)) // older, nameless: changes nothing
	r.touch("d", "b@s.whatsapp.net", "", time.Unix(200, 0))
	r.touch("other", "c@s.whatsapp.net", "C", time.Unix(300, 0))
	rows, _ := r.list("d")
	if len(rows) != 2 || rows[0].chat != "b@s.whatsapp.net" || rows[1].name != "Ayşe" || rows[1].at != 100 {
		t.Fatalf("got %+v", rows)
	}
}

func TestPushNamesWaitForTheirChat(t *testing.T) {
	r := testRecent(t)
	r.pushNames("d", map[string]string{"a@s.whatsapp.net": "Ayşe"}) // before the chat is known
	rows, _ := r.list("d")
	if len(rows) != 0 {
		t.Fatal("a push name alone must not create a chat (that would be a contact list)")
	}
	r.touch("d", "a@s.whatsapp.net", "", time.Unix(1, 0))
	rows, _ = r.list("d")
	if rows[0].name != "Ayşe" {
		t.Fatalf("got %+v", rows)
	}
}

func TestPruneAndForget(t *testing.T) {
	r := testRecent(t)
	for i := 0; i < recentChatsKept+20; i++ {
		r.touch("d", string(rune('a'+i%26))+time.Unix(int64(i), 0).Format("150405")+"@s.whatsapp.net", "", time.Unix(int64(i), 0))
	}
	r.prune("d")
	rows, _ := r.list("d")
	if len(rows) != recentChatsKept || rows[0].at != int64(recentChatsKept+19) {
		t.Fatalf("kept %d, newest %d", len(rows), rows[0].at)
	}
	r.forget("d")
	if rows, _ = r.list("d"); len(rows) != 0 {
		t.Fatal("forget left rows")
	}
}

func TestChatsFromHistoryReadsOnlyTheList(t *testing.T) {
	hs := &waHistorySync.HistorySync{
		SyncType: waHistorySync.HistorySync_RECENT_CONVERSATIONS_ON_DEMAND.Enum(),
		Conversations: []*waHistorySync.Conversation{
			{ID: new(otherL.String()), PnJID: new(otherPN.String()), Name: new("Ayşe (address book)"), LastMsgTimestamp: new(uint64(500)),
				Messages: []*waHistorySync.HistorySyncMsg{{Message: &waWeb.WebMessageInfo{Message: &waE2E.Message{Conversation: new("secret")}}}}},
			{ID: new(group.String()), Name: new("Family"), ConversationTimestamp: new(uint64(400))},
			{ID: new(ownPN.String()), LastMsgTimestamp: new(uint64(900))},
			{ID: new("status@broadcast"), LastMsgTimestamp: new(uint64(999))},
		},
		Pushnames: []*waHistorySync.Pushname{{ID: new(otherPN.String()), Pushname: new("Ayşe")}},
	}
	touches, names := chatsFromHistory(testID(), hs)
	if len(touches) != 2 {
		t.Fatalf("want the DM and the group only, got %+v", touches)
	}
	dm := touches[0]
	if dm.chat != otherPN.String() || dm.name != "" || dm.at != 500 {
		t.Fatalf("the DM is keyed by its number, with no address-book name: %+v", dm)
	}
	if touches[1].name != "Family" {
		t.Fatalf("a group keeps its subject: %+v", touches[1])
	}
	if names[otherPN.String()] != "Ayşe" {
		t.Fatalf("push names: %+v", names)
	}
}

func TestOnlyChatListSyncTypesAreDownloaded(t *testing.T) {
	if wantedHistory(waE2E.HistorySyncType_FULL) || wantedHistory(waE2E.HistorySyncType_ON_DEMAND) {
		t.Fatal("message backfill must never be downloaded")
	}
	if !wantedHistory(waE2E.HistorySyncType_RECENT_CONVERSATIONS_ON_DEMAND) || !wantedHistory(waE2E.HistorySyncType_INITIAL_BOOTSTRAP) {
		t.Fatal("the chat list must be")
	}
}

// The privacy rule (Core, 2 Dec): on the owner's OWN number nothing about who writes to him is kept on disk.
func TestOwnNumberKeepsNoChatListOnDisk(t *testing.T) {
	ctx := context.Background()
	st, err := newSidecar(ctx, newWire(&bytes.Buffer{}), waLog.Noop).openStore(ctx, filepath.Join(t.TempDir(), "s.db"))
	if err != nil {
		t.Fatal(err)
	}
	s := newSidecar(ctx, newWire(&bytes.Buffer{}), waLog.Noop)
	dev := st.c.NewDevice()
	jid := types.NewADJID(ownPN.User, 0, 7)
	dev.ID = &jid
	a := &account{s: s, id: "a_1", st: st, ownIdentity: true}
	a.reset()
	a.attach(dev)
	msg := func(at int64) *EvMessage {
		return &EvMessage{Chat: EvChat{Ref: otherPN.String(), Kind: "direct"}, Message: EvMessageBody{At: time.Unix(at, 0).UTC().Format(time.RFC3339Nano), Sender: EvSender{Name: "Ayşe"}}}
	}
	a.touchChat(msg(100))
	if rows, _ := st.recent.list(jid.String()); len(rows) != 0 {
		t.Fatalf("own number: %d rows on disk", len(rows))
	}
	if rows, _ := a.recentList(jid.String()); len(rows) != 1 || rows[0].name != "Ayşe" {
		t.Fatalf("own number: the picker still lists this run's chats, got %+v", rows)
	}
	// a spare keeps it on disk; turning it into "Mine" removes it
	a.setOwnIdentity(false)
	a.touchChat(msg(200))
	if rows, _ := st.recent.list(jid.String()); len(rows) != 1 {
		t.Fatal("spare number: the chat list is kept")
	}
	a.setOwnIdentity(true)
	if rows, _ := st.recent.list(jid.String()); len(rows) != 0 {
		t.Fatal("becoming 'Mine' must remove the stored list")
	}
}

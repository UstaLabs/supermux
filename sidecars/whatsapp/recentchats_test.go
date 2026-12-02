package main

import (
	"context"
	"fmt"
	"database/sql"
	"path/filepath"
	"testing"
	"time"

	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/proto/waHistorySync"
	"go.mau.fi/whatsmeow/proto/waWeb"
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
	t0 := time.Now().Add(-time.Hour).Unix()
	r.touch("d", "a@s.whatsapp.net", "Ayşe", time.Unix(t0+100, 0))
	r.touch("d", "a@s.whatsapp.net", "", time.Unix(t0+50, 0)) // older, nameless: changes nothing
	r.touch("d", "b@s.whatsapp.net", "", time.Unix(t0+200, 0))
	r.touch("other", "c@s.whatsapp.net", "C", time.Unix(t0+300, 0))
	rows, _ := r.list("d")
	if len(rows) != 2 || rows[0].chat != "b@s.whatsapp.net" || rows[1].name != "Ayşe" || rows[1].at != t0+100 {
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
	r.touch("d", "a@s.whatsapp.net", "", time.Now())
	rows, _ = r.list("d")
	if rows[0].name != "Ayşe" {
		t.Fatalf("got %+v", rows)
	}
}

func TestPruneAndForget(t *testing.T) {
	r := testRecent(t)
	base := time.Now().Add(-time.Hour).Unix()
	for i := 0; i < recentChatsKept+20; i++ {
		r.touch("d", fmt.Sprintf("%d@s.whatsapp.net", i), "", time.Unix(base+int64(i), 0))
	}
	r.prune("d")
	rows, _ := r.list("d")
	if len(rows) != recentChatsKept || rows[0].at != base+int64(recentChatsKept+19) {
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

// Tally's decision (2 Dec): the list keeps only chats active in the last 30 days.
func TestChatsQuietFor30DaysDropOff(t *testing.T) {
	r := testRecent(t)
	now := time.Now()
	r.touch("d", "old@s.whatsapp.net", "Old", now.Add(-31*24*time.Hour))
	r.touch("d", "new@s.whatsapp.net", "New", now.Add(-29*24*time.Hour))
	rows, _ := r.list("d")
	if len(rows) != 1 || rows[0].chat != "new@s.whatsapp.net" {
		t.Fatalf("got %+v", rows)
	}
	var n int
	_ = r.db.QueryRow(`SELECT COUNT(*) FROM supermux_recent_chats WHERE chat_jid = 'old@s.whatsapp.net'`).Scan(&n)
	if n != 0 {
		t.Fatal("the old chat must be deleted, not just hidden")
	}
}

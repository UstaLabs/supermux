package main

import (
	"context"
	"database/sql"
	"path/filepath"
	"testing"

	"go.mau.fi/whatsmeow/proto/waAdv"
	"go.mau.fi/whatsmeow/store/sqlstore"
	"go.mau.fi/whatsmeow/types"
	waLog "go.mau.fi/whatsmeow/util/log"
)

// The regression behind this file: sqlstore.PutDevice re-attaches its SQL stores the first time a device is
// saved (pairing does exactly that), after which the phone's sync wrote 538 contacts into a "no contacts"
// store. Saving through privateContainer must leave the no-op stores in place, and the table empty.
func TestPairingSaveKeepsNoOpStores(t *testing.T) {
	ctx := context.Background()
	db, err := sql.Open("sqlite", "file:"+filepath.Join(t.TempDir(), "s.db")+"?_pragma=foreign_keys(1)")
	if err != nil {
		t.Fatal(err)
	}
	c := sqlstore.NewWithDB(db, "sqlite", waLog.Noop)
	if err := c.Upgrade(ctx); err != nil {
		t.Fatal(err)
	}
	priv := &privateContainer{inner: c}
	dev := c.NewDevice()
	applyPrivacy(dev, priv)
	jid := types.NewADJID("15550000001", 0, 7)
	dev.ID = &jid
	dev.Account = &waAdv.ADVSignedDeviceIdentity{Details: []byte{1}, AccountSignature: make([]byte, 64), AccountSignatureKey: make([]byte, 32), DeviceSignature: make([]byte, 64)} // what pairing fills in
	if err := dev.Save(ctx); err != nil { // what pairing calls
		t.Fatal(err)
	}
	if _, ok := dev.Contacts.(noContacts); !ok {
		t.Fatalf("contacts store was replaced by %T", dev.Contacts)
	}
	if _, ok := dev.ChatSettings.(noChatSettings); !ok {
		t.Fatalf("chat settings store was replaced by %T", dev.ChatSettings)
	}
	if dev.Container != priv {
		t.Fatal("the device no longer saves through the private container")
	}
	_ = dev.Contacts.PutContactName(ctx, types.NewJID("15550000002", types.DefaultUserServer), "A", "B")
	var n int
	if err := db.QueryRow("SELECT count(*) FROM whatsmeow_contacts").Scan(&n); err != nil {
		t.Fatal(err)
	}
	if n != 0 {
		t.Fatalf("%d contacts written", n)
	}
	// and a device loaded back from the store is made private again by newAccount's path
	devs, _ := c.GetAllDevices(ctx)
	if len(devs) != 1 {
		t.Fatal("device not stored")
	}
	applyPrivacy(devs[0], priv)
	if _, ok := devs[0].Contacts.(noContacts); !ok {
		t.Fatal("loaded device kept the SQL contacts store")
	}
}

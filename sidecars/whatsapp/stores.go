package main

import (
	"context"
	"time"

	"go.mau.fi/whatsmeow/store"
	"go.mau.fi/whatsmeow/types"
)

// Channels stores only what the protocol itself needs (keys, sessions, the LID map). Contact names and
// chat settings (mute, pin, archive) are never written: whatsmeow would otherwise persist every contact the
// phone syncs after linking. These two no-op stores take their place.

type noContacts struct{}

func (noContacts) PutPushName(context.Context, types.JID, string) (bool, string, error) {
	return false, "", nil
}
func (noContacts) PutBusinessName(context.Context, types.JID, string) (bool, string, error) {
	return false, "", nil
}
func (noContacts) PutContactName(context.Context, types.JID, string, string) error        { return nil }
func (noContacts) PutAllContactNames(context.Context, []store.ContactEntry) error         { return nil }
func (noContacts) PutManyRedactedPhones(context.Context, []store.RedactedPhoneEntry) error { return nil }
func (noContacts) GetContact(context.Context, types.JID) (types.ContactInfo, error) {
	return types.ContactInfo{}, nil
}
func (noContacts) GetAllContacts(context.Context) (map[types.JID]types.ContactInfo, error) {
	return map[types.JID]types.ContactInfo{}, nil
}

type noChatSettings struct{}

func (noChatSettings) PutMutedUntil(context.Context, types.JID, time.Time) error             { return nil }
func (noChatSettings) PutPinned(context.Context, types.JID, bool) error                      { return nil }
func (noChatSettings) PutArchived(context.Context, types.JID, bool) error                    { return nil }
func (noChatSettings) PutWASARootSecretID(context.Context, types.JID, types.MessageID) error { return nil }
func (noChatSettings) GetWASARootSecretID(context.Context, types.JID) (types.MessageID, error) {
	return "", nil
}
func (noChatSettings) GetChatSettings(context.Context, types.JID) (types.LocalChatSettings, error) {
	return types.LocalChatSettings{}, nil
}

// privateContainer wraps whatsmeow's SQL container. sqlstore's PutDevice re-attaches its own SQL stores to a
// device the first time it is saved (which is what pairing does), so a no-op store set before pairing is
// silently replaced and the phone's post-link sync then writes every contact. Re-applying the no-op stores
// inside the very call that replaced them leaves no window in which anything can be written.
type privateContainer struct {
	inner store.DeviceContainer
}

func (p *privateContainer) PutDevice(ctx context.Context, dev *store.Device) error {
	err := p.inner.PutDevice(ctx, dev)
	applyPrivacy(dev, p)
	return err
}

func (p *privateContainer) DeleteDevice(ctx context.Context, dev *store.Device) error {
	return p.inner.DeleteDevice(ctx, dev)
}

func applyPrivacy(dev *store.Device, c *privateContainer) {
	dev.Contacts = noContacts{}
	dev.ChatSettings = noChatSettings{}
	dev.Container = c
}

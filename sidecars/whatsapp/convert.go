package main

import (
	"encoding/base64"
	"time"

	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
	"google.golang.org/protobuf/proto"
)

// identity is what the converter needs to know about the account a message arrived on.
type identity struct {
	account string    // the broker's account id
	pn      types.JID // own phone-number JID, no device
	lid     types.JID // own LID, no device (may be empty)
	// toPN maps a LID to its phone-number JID when whatsmeow's LID map knows it. May be nil.
	toPN func(types.JID) (types.JID, bool)
}

func (id identity) isSelf(j types.JID) bool {
	if j.IsEmpty() {
		return false
	}
	u := j.ToNonAD()
	return (u.User == id.pn.User && u.Server == id.pn.Server) || (!id.lid.IsEmpty() && u.User == id.lid.User && u.Server == id.lid.Server)
}

// ref gives a stable, device-less ref for a person or chat: the phone-number JID when it is known (from the
// message's own alternative address, or whatsmeow's LID map), else the JID as it came. A chat keeps one ref
// whichever addressing mode a given message used, so a room never splits in two.
func (id identity) ref(j, alt types.JID) string {
	if j.IsEmpty() {
		return ""
	}
	j = j.ToNonAD()
	if id.isSelf(j) {
		return id.pn.String()
	}
	if j.Server != types.HiddenUserServer {
		return j.String()
	}
	if !alt.IsEmpty() && alt.Server == types.DefaultUserServer {
		return alt.ToNonAD().String()
	}
	if id.toPN != nil {
		if pn, ok := id.toPN(j); ok && !pn.IsEmpty() {
			return pn.ToNonAD().String()
		}
	}
	return j.String()
}

func iso(t time.Time) string {
	if t.IsZero() {
		t = time.Now()
	}
	return t.UTC().Format(time.RFC3339Nano)
}

// skipChat is true for chats Channels never reads: status updates, broadcast lists, newsletters.
func skipChat(chat types.JID) bool {
	switch chat.Server {
	case types.BroadcastServer, types.NewsletterServer:
		return true
	}
	return false
}

// seen is what the sidecar remembers (in memory only) about a recent message, so a later reply, reaction or
// read receipt can name the original sender, which WhatsApp's protocol needs and the broker's call does not carry.
type seen struct {
	sender types.JID
	text   string
}

// convertMessage turns a whatsmeow message into one wire event, or nil when it is nothing the broker should
// see (protocol chatter, status, key distribution). chatName names a group (may be nil).
func convertMessage(id identity, evt *events.Message, chatName func(types.JID) string) (*event, *seen) {
	info := evt.Info
	if skipChat(info.Chat) || evt.Message == nil {
		return nil, nil
	}
	msg := evt.Message
	chatAlt := types.EmptyJID
	if !info.IsGroup {
		if info.IsFromMe {
			chatAlt = info.RecipientAlt
		} else {
			chatAlt = info.SenderAlt
		}
	}
	chat := id.ref(info.Chat, chatAlt)
	sender := id.ref(info.Sender, info.SenderAlt)
	bySelf := info.IsFromMe || id.isSelf(info.Sender)
	at := iso(info.Timestamp)

	if pm := msg.GetProtocolMessage(); pm != nil {
		switch pm.GetType() {
		case waE2E.ProtocolMessage_REVOKE:
			return &event{"deleted", &EvDeleted{Account: id.account, Chat: chat, ExtID: pm.GetKey().GetID(), At: at, BySelf: bySelf}}, nil
		case waE2E.ProtocolMessage_MESSAGE_EDIT:
			return &event{"edited", &EvEdited{Account: id.account, Chat: chat, ExtID: pm.GetKey().GetID(), Text: textOf(pm.GetEditedMessage()), At: at, BySelf: bySelf}}, nil
		}
		return nil, nil
	}
	if r := msg.GetReactionMessage(); r != nil {
		return &event{"reaction", &EvReaction{Account: id.account, Chat: chat, ExtID: r.GetKey().GetID(), Emoji: r.GetText(),
			Sender: EvSender{Ref: sender, Name: info.PushName, IsSelf: bySelf}, At: at}}, nil
	}

	kind, name := "direct", ""
	switch {
	case info.Chat.Server == types.GroupServer:
		kind = "group"
		if chatName != nil {
			name = chatName(info.Chat)
		}
	case id.isSelf(info.Chat):
		name = "Message yourself"
	case !bySelf:
		name = info.PushName
	}
	body := EvMessageBody{
		ExtID: info.ID, At: at,
		Sender:   EvSender{Ref: sender, Name: info.PushName, IsSelf: bySelf},
		Text:     textOf(msg),
		Mentions: []EvMention{},
		Files:    []EvFile{},
	}
	if f := mediaOf(msg); f != nil {
		body.Files = append(body.Files, *f)
	}
	if ci := contextOf(msg); ci != nil {
		for _, m := range ci.GetMentionedJID() {
			j, err := types.ParseJID(m)
			if err != nil {
				continue
			}
			body.Mentions = append(body.Mentions, EvMention{Ref: id.ref(j, types.EmptyJID), IsSelf: id.isSelf(j)})
		}
		if qid := ci.GetStanzaID(); qid != "" {
			rt := &EvReplyTo{ExtID: qid}
			if p := ci.GetParticipant(); p != "" {
				if j, err := types.ParseJID(p); err == nil {
					rt.SenderIsSelf = id.isSelf(j)
				}
			}
			body.ReplyTo = rt
		}
		body.Forwarded = ci.GetIsForwarded()
	}
	if body.Text == "" && len(body.Files) == 0 {
		body.Unsupported = unsupportedKind(msg)
		if body.Unsupported == "" {
			return nil, nil // nothing a person wrote (a key handshake, an empty payload)
		}
	}
	return &event{"message", &EvMessage{Account: id.account, Chat: EvChat{Ref: chat, Name: name, Kind: kind}, Message: body}},
		&seen{sender: info.Sender.ToNonAD(), text: body.Text}
}

func textOf(m *waE2E.Message) string {
	if m == nil {
		return ""
	}
	switch {
	case m.GetConversation() != "":
		return m.GetConversation()
	case m.GetExtendedTextMessage() != nil:
		return m.GetExtendedTextMessage().GetText()
	case m.GetImageMessage() != nil:
		return m.GetImageMessage().GetCaption()
	case m.GetVideoMessage() != nil:
		return m.GetVideoMessage().GetCaption()
	case m.GetDocumentMessage() != nil:
		return m.GetDocumentMessage().GetCaption()
	}
	return ""
}

func contextOf(m *waE2E.Message) *waE2E.ContextInfo {
	switch {
	case m.GetExtendedTextMessage() != nil:
		return m.GetExtendedTextMessage().GetContextInfo()
	case m.GetImageMessage() != nil:
		return m.GetImageMessage().GetContextInfo()
	case m.GetVideoMessage() != nil:
		return m.GetVideoMessage().GetContextInfo()
	case m.GetAudioMessage() != nil:
		return m.GetAudioMessage().GetContextInfo()
	case m.GetDocumentMessage() != nil:
		return m.GetDocumentMessage().GetContextInfo()
	case m.GetStickerMessage() != nil:
		return m.GetStickerMessage().GetContextInfo()
	case m.GetLocationMessage() != nil:
		return m.GetLocationMessage().GetContextInfo()
	case m.GetContactMessage() != nil:
		return m.GetContactMessage().GetContextInfo()
	}
	return nil
}

// mediaOf describes a message's file and packs what `media` needs into an opaque ref: the media sub-message
// alone, serialised. It carries the keys to fetch and decrypt that one file and nothing else.
func mediaOf(m *waE2E.Message) *EvFile {
	if m == nil {
		return nil
	}
	var f *EvFile
	holder := &waE2E.Message{}
	switch {
	case m.GetImageMessage() != nil:
		x := m.GetImageMessage()
		f = &EvFile{Kind: "photo", Mime: x.GetMimetype(), Size: x.GetFileLength()}
		holder.ImageMessage = x
	case m.GetVideoMessage() != nil:
		x := m.GetVideoMessage()
		f = &EvFile{Kind: "video", Mime: x.GetMimetype(), Size: x.GetFileLength(), Seconds: x.GetSeconds()}
		holder.VideoMessage = x
	case m.GetAudioMessage() != nil:
		x := m.GetAudioMessage()
		kind := "audio"
		if x.GetPTT() {
			kind = "voice"
		}
		f = &EvFile{Kind: kind, Mime: x.GetMimetype(), Size: x.GetFileLength(), Seconds: x.GetSeconds()}
		holder.AudioMessage = x
	case m.GetDocumentMessage() != nil:
		x := m.GetDocumentMessage()
		f = &EvFile{Kind: "document", Mime: x.GetMimetype(), Size: x.GetFileLength(), Name: x.GetFileName()}
		holder.DocumentMessage = x
	case m.GetStickerMessage() != nil:
		x := m.GetStickerMessage()
		f = &EvFile{Kind: "sticker", Mime: x.GetMimetype(), Size: x.GetFileLength()}
		holder.StickerMessage = x
	default:
		return nil
	}
	b, err := proto.Marshal(holder)
	if err != nil {
		return nil
	}
	f.Ref = base64.RawURLEncoding.EncodeToString(b)
	return f
}

func unsupportedKind(m *waE2E.Message) string {
	switch {
	case m.GetLocationMessage() != nil, m.GetLiveLocationMessage() != nil:
		return "location"
	case m.GetContactMessage() != nil, m.GetContactsArrayMessage() != nil:
		return "contact"
	case m.GetPollCreationMessage() != nil, m.GetPollCreationMessageV2() != nil, m.GetPollCreationMessageV3() != nil:
		return "poll"
	case m.GetEventMessage() != nil:
		return "event"
	}
	return ""
}

func decodeRef(h string) (*waE2E.Message, error) {
	b, err := base64.RawURLEncoding.DecodeString(h)
	if err != nil {
		return nil, err
	}
	m := &waE2E.Message{}
	if err := proto.Unmarshal(b, m); err != nil {
		return nil, err
	}
	return m, nil
}

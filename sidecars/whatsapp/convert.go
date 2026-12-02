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
	account string    // device JID string, the account id on the wire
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

// canon gives a stable, device-less id for a person or chat: the phone-number JID when known, else the JID
// as it came. alt is the other form when both are known.
func (id identity) canon(j types.JID) (main, alt string) {
	if j.IsEmpty() {
		return "", ""
	}
	j = j.ToNonAD()
	if id.isSelf(j) {
		if j.Server == types.HiddenUserServer {
			return id.pn.String(), j.String()
		}
		if !id.lid.IsEmpty() {
			return j.String(), id.lid.String()
		}
		return j.String(), ""
	}
	if j.Server == types.HiddenUserServer && id.toPN != nil {
		if pn, ok := id.toPN(j); ok && !pn.IsEmpty() {
			return pn.ToNonAD().String(), j.String()
		}
	}
	return j.String(), ""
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

// convertMessage turns a whatsmeow message into exactly one wire event, or nil when it is nothing the
// broker should see (protocol chatter, status, key distribution, history-sync notices).
func convertMessage(id identity, evt *events.Message) any {
	info := evt.Info
	if skipChat(info.Chat) || evt.Message == nil {
		return nil
	}
	msg := evt.Message
	chat, chatAlt := id.canon(info.Chat)
	sender, senderAlt := id.canon(info.Sender)
	if senderAlt == "" && !info.SenderAlt.IsEmpty() {
		senderAlt = info.SenderAlt.ToNonAD().String()
		if senderAlt == sender {
			senderAlt = ""
		}
	}
	fromMe := info.IsFromMe || id.isSelf(info.Sender)
	ts := iso(info.Timestamp)

	if pm := msg.GetProtocolMessage(); pm != nil {
		switch pm.GetType() {
		case waE2E.ProtocolMessage_REVOKE:
			return &DeleteEvent{Event: "message.deleted", Account: id.account, Chat: chat, ID: pm.GetKey().GetID(), Sender: sender, FromMe: fromMe, TS: ts}
		case waE2E.ProtocolMessage_MESSAGE_EDIT:
			return &EditEvent{Event: "message.edited", Account: id.account, Chat: chat, ID: pm.GetKey().GetID(), Sender: sender, FromMe: fromMe, Text: textOf(pm.GetEditedMessage()), TS: ts}
		}
		return nil
	}
	if r := msg.GetReactionMessage(); r != nil {
		return &ReactionEvent{Event: "reaction", Account: id.account, Chat: chat, ID: r.GetKey().GetID(), TargetFromMe: r.GetKey().GetFromMe(),
			Sender: sender, SenderName: info.PushName, FromMe: fromMe, Emoji: r.GetText(), TS: ts}
	}
	if msg.GetSenderKeyDistributionMessage() != nil && textOf(msg) == "" && mediaOf(msg) == nil {
		return nil // group key handshake on its own
	}

	chatType := "dm"
	switch {
	case info.Chat.Server == types.GroupServer:
		chatType = "group"
	case id.isSelf(info.Chat):
		chatType = "self"
	}
	out := &MessageEvent{
		Event: "message", Account: id.account, Chat: chat, ChatAlt: chatAlt, ChatType: chatType,
		ID: info.ID, Sender: sender, SenderAlt: senderAlt, SenderName: info.PushName, FromMe: fromMe, TS: ts,
		Text: textOf(msg), Media: mediaOf(msg),
	}
	if ci := contextOf(msg); ci != nil {
		for _, m := range ci.GetMentionedJID() {
			j, err := types.ParseJID(m)
			if err != nil {
				continue
			}
			c, _ := id.canon(j)
			out.Mentions = append(out.Mentions, c)
			if id.isSelf(j) {
				out.MentionsSelf = true
			}
		}
		if qid := ci.GetStanzaID(); qid != "" {
			q := &Quoted{ID: qid, Text: textOf(ci.GetQuotedMessage())}
			if p := ci.GetParticipant(); p != "" {
				if j, err := types.ParseJID(p); err == nil {
					q.Sender, _ = id.canon(j)
					q.FromAccount = id.isSelf(j)
				}
			} else if chatType != "group" {
				// in a one-to-one chat WhatsApp may omit the participant; it is then the other side or us,
				// which only the broker can tell (by the id)
			}
			out.Quoted = q
		}
		out.Forwarded = ci.GetIsForwarded()
	}
	if out.Text == "" && out.Media == nil {
		out.Unsupported = unsupportedKind(msg)
		if out.Unsupported == "" {
			return nil // nothing a person wrote (e.g. a protocol-only payload)
		}
	}
	return out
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

// mediaOf describes a message's media and packs what media.download needs into an opaque handle: the
// media sub-message alone, serialised. It carries the keys to decrypt that one file and nothing else.
func mediaOf(m *waE2E.Message) *InMedia {
	if m == nil {
		return nil
	}
	var md *InMedia
	holder := &waE2E.Message{}
	switch {
	case m.GetImageMessage() != nil:
		x := m.GetImageMessage()
		md = &InMedia{Kind: "image", Mime: x.GetMimetype(), Size: x.GetFileLength()}
		holder.ImageMessage = x
	case m.GetVideoMessage() != nil:
		x := m.GetVideoMessage()
		md = &InMedia{Kind: "video", Mime: x.GetMimetype(), Size: x.GetFileLength(), Seconds: x.GetSeconds()}
		holder.VideoMessage = x
	case m.GetAudioMessage() != nil:
		x := m.GetAudioMessage()
		kind := "audio"
		if x.GetPTT() {
			kind = "voice"
		}
		md = &InMedia{Kind: kind, Mime: x.GetMimetype(), Size: x.GetFileLength(), Seconds: x.GetSeconds()}
		holder.AudioMessage = x
	case m.GetDocumentMessage() != nil:
		x := m.GetDocumentMessage()
		md = &InMedia{Kind: "document", Mime: x.GetMimetype(), Size: x.GetFileLength(), Name: x.GetFileName()}
		holder.DocumentMessage = x
	case m.GetStickerMessage() != nil:
		x := m.GetStickerMessage()
		md = &InMedia{Kind: "sticker", Mime: x.GetMimetype(), Size: x.GetFileLength()}
		holder.StickerMessage = x
	default:
		return nil
	}
	b, err := proto.Marshal(holder)
	if err != nil {
		return nil
	}
	md.Handle = base64.RawURLEncoding.EncodeToString(b)
	return md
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

func decodeHandle(h string) (*waE2E.Message, error) {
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

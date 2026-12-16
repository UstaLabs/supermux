// src/channels/telegram-connector/normalize.ts
//
// Turns raw Bot API updates into connector events. Pure: no I/O, no clock, so recorded payloads test it directly.
//
// The mention rule is the platform's NATIVE mention only (plan.html, "What every connector must report"):
//   - a `mention` entity whose text is @<bot username> (case-insensitive),
//   - a `text_mention` entity whose user is the bot,
//   - a `bot_command` entity addressed to the bot (/cmd@bot), or a bare /cmd in a private chat.
// The bot's name typed as plain text is NOT a mention. A reply counts when reply_to_message is the bot's own
// message (or, for Business, a message the bot sent for the owner) — never the implicit "reply" every message in a
// forum topic carries to the topic's creation message.
import type { TgRoomRef } from "./address"
import { encodeRoomKey } from "./address"
import type { TgUpdate } from "./api"

export type TgChatType = "private" | "group" | "supergroup" | "channel"

export interface TgBotIdentity { id: number; username: string }

export interface TgSender {
  id: string
  name: string
  username?: string
  isBot: boolean
  lang?: string
}

export type TgAttachmentKind = "photo" | "document" | "voice" | "audio" | "video" | "video_note" | "sticker" | "animation"

/** A file the message carries. `ref` is Telegram's file_id; nothing is downloaded until the router asks. */
export interface TgAttachmentRef {
  kind: TgAttachmentKind
  ref: string
  mime?: string
  size?: number
  name?: string
  duration?: number
}

export interface TgMessageEvent {
  type: "message"
  /** true for edited_message / edited_channel_post / edited_business_message. */
  edited: boolean
  room: TgRoomRef
  roomKey: string
  chatType: TgChatType
  chatTitle: string
  messageId: string
  /** ISO time the message was sent (or edited, for an edit). */
  ts: string
  sender: TgSender
  /** A message sent on behalf of a chat (anonymous admin, linked channel). */
  senderChat?: { id: string; title: string }
  text: string
  /** Telegram's entities for `text` (offsets are UTF-16, as JS strings are). */
  entities: Array<Record<string, any>>
  /** A private chat with the bot: every message is addressed to it. */
  direct: boolean
  mentionsAccount: boolean
  /** Every native mention in the message. `ref` is the user id (text_mention, or the bot itself) or the lowercased
   * @handle (a `mention` entity carries no id). is_self = it names this bot. */
  mentions: Array<{ ref: string; name?: string; is_self: boolean }>
  repliesToAccount: boolean
  /** A bot command addressed to this bot (/start, /help@thisbot). */
  command?: { name: string; args: string }
  replyTo?: { messageId: string; fromId?: string; text?: string }
  attachments: TgAttachmentRef[]
  /** Business only: the message was written by the business account's owner (Ahmet), not the other person. */
  fromOwner?: boolean
  mediaGroupId?: string
  /** Set on a service message announcing the chat moved to a supergroup id. */
  migratedToChatId?: string
}

export interface TgMembershipEvent {
  type: "membership"
  room: TgRoomRef
  roomKey: string
  chatType: TgChatType
  chatTitle: string
  /** The bot's new status in the chat. */
  status: "member" | "administrator" | "left" | "kicked" | "restricted" | "creator"
  by: TgSender
  ts: string
}

export interface TgMigrationEvent { type: "migrated"; fromRoomKey: string; toRoomKey: string; toChatId: string }

export interface TgBusinessConnectionEvent {
  type: "business_connection"
  connectionId: string
  owner: TgSender
  ownerChatId: string
  enabled: boolean
  canReply: boolean
  canDeleteSent: boolean
  canEdit: boolean
  ts: string
}

export interface TgDeletedEvent { type: "deleted"; room: TgRoomRef; roomKey: string; messageIds: string[] }

export interface TgReactionEvent {
  type: "reaction"
  room: TgRoomRef
  roomKey: string
  messageId: string
  by?: TgSender
  added: string[]
  removed: string[]
  ts: string
}

export type TgEvent = TgMessageEvent | TgMembershipEvent | TgMigrationEvent | TgBusinessConnectionEvent | TgDeletedEvent | TgReactionEvent

/** The updates the connector asks for. message_reaction needs the bot to be an admin and must be listed explicitly. */
export const ALLOWED_UPDATES = [
  "message", "edited_message", "channel_post", "edited_channel_post",
  "my_chat_member", "message_reaction",
  "business_connection", "business_message", "edited_business_message", "deleted_business_messages",
]

const iso = (unix: number | undefined) => new Date((unix ?? 0) * 1000).toISOString()

export function senderOf(u: any): TgSender {
  if (!u) return { id: "", name: "", isBot: false }
  const name = [u.first_name, u.last_name].filter(Boolean).join(" ") || u.title || u.username || String(u.id)
  return {
    id: String(u.id),
    name,
    ...(u.username ? { username: u.username } : {}),
    isBot: !!u.is_bot,
    ...(u.language_code ? { lang: u.language_code } : {}),
  }
}

function chatTitle(chat: any): string {
  if (!chat) return ""
  if (chat.title) return chat.title
  return [chat.first_name, chat.last_name].filter(Boolean).join(" ") || (chat.username ? `@${chat.username}` : String(chat.id))
}

function roomOf(m: any, businessConnectionId?: string): TgRoomRef {
  const chatId = String(m.chat.id)
  if (businessConnectionId) return { chatId, businessConnectionId }
  // message_thread_id is ALSO set on replies in ordinary groups (the reply thread); only is_topic_message in a forum
  // makes it a topic. The General topic has no thread id and stays the chat itself.
  if (m.is_topic_message && m.chat?.is_forum && typeof m.message_thread_id === "number") return { chatId, threadId: m.message_thread_id }
  return { chatId }
}

function pickAttachments(m: any): TgAttachmentRef[] {
  const out: TgAttachmentRef[] = []
  const one = (kind: TgAttachmentKind, f: any) => {
    if (!f?.file_id) return
    out.push({
      kind,
      ref: f.file_id,
      ...(f.mime_type ? { mime: f.mime_type } : {}),
      ...(typeof f.file_size === "number" ? { size: f.file_size } : {}),
      ...(f.file_name ? { name: f.file_name } : {}),
      ...(typeof f.duration === "number" ? { duration: f.duration } : {}),
    })
  }
  if (Array.isArray(m.photo) && m.photo.length) one("photo", m.photo[m.photo.length - 1]) // largest size last
  // An animation message also carries `document` with the same file; report it once.
  if (m.animation) one("animation", m.animation)
  else one("document", m.document)
  one("voice", m.voice)
  one("audio", m.audio)
  one("video", m.video)
  one("video_note", m.video_note)
  if (m.sticker) one("sticker", { ...m.sticker, mime_type: m.sticker.is_video ? "video/webm" : m.sticker.is_animated ? "application/x-tgsticker" : "image/webp" })
  return out
}

/** Mentions and commands, read from the entities only. */
export function readAddressing(text: string, entities: Array<Record<string, any>>, bot: TgBotIdentity, chatType: TgChatType): { mentioned: boolean; mentions: TgMessageEvent["mentions"]; command?: { name: string; args: string } } {
  const me = bot.username.toLowerCase()
  const self = String(bot.id)
  let mentioned = false
  let command: { name: string; args: string } | undefined
  const mentions: TgMessageEvent["mentions"] = []
  const add = (m: TgMessageEvent["mentions"][number]) => { if (!mentions.some((x) => x.ref === m.ref)) mentions.push(m) }
  for (const e of entities) {
    const slice = text.slice(e.offset, e.offset + e.length)
    if (e.type === "mention") {
      const isSelf = slice.toLowerCase() === `@${me}`
      if (isSelf) mentioned = true
      add(isSelf ? { ref: self, name: slice, is_self: true } : { ref: slice.toLowerCase(), name: slice, is_self: false })
    } else if (e.type === "text_mention" && e.user) {
      const isSelf = Number(e.user.id) === bot.id
      if (isSelf) mentioned = true
      add({ ref: String(e.user.id), name: [e.user.first_name, e.user.last_name].filter(Boolean).join(" ") || slice, is_self: isSelf })
    } else if (e.type === "bot_command" && e.offset === 0 && !command) {
      const m = /^\/([A-Za-z0-9_]{1,64})(?:@([A-Za-z0-9_]+))?$/.exec(slice)
      if (!m) continue
      const target = m[2]?.toLowerCase()
      if (target === me || (!target && chatType === "private")) {
        command = { name: m[1]!.toLowerCase(), args: text.slice(e.length).trim() }
        if (target === me) { mentioned = true; add({ ref: self, name: `@${bot.username}`, is_self: true }) }
      }
    }
  }
  return { mentioned, mentions, ...(command ? { command } : {}) }
}

export function normalizeMessage(m: any, bot: TgBotIdentity, opts: { edited: boolean; business?: { connectionId: string; ownerId?: string } }): TgMessageEvent {
  const chatType = (m.chat?.type ?? "private") as TgChatType
  const room = roomOf(m, opts.business?.connectionId)
  const text: string = m.text ?? m.caption ?? ""
  const entities: Array<Record<string, any>> = m.entities ?? m.caption_entities ?? []
  const addr = readAddressing(text, entities, bot, chatType)
  const r = m.reply_to_message
  // In a forum topic every message "replies" to the topic's creation message; that is not a reply to the bot.
  const realReply = r && !r.forum_topic_created ? r : undefined
  const repliesToAccount = !!realReply && (
    opts.business
      ? Number(realReply.sender_business_bot?.id) === bot.id
      : Number(realReply.from?.id) === bot.id
  )
  const sender = senderOf(m.from ?? m.sender_chat)
  return {
    type: "message",
    edited: opts.edited,
    room,
    roomKey: encodeRoomKey(room),
    chatType,
    chatTitle: chatTitle(m.chat),
    messageId: String(m.message_id),
    ts: iso(opts.edited && m.edit_date ? m.edit_date : m.date),
    sender,
    ...(m.sender_chat ? { senderChat: { id: String(m.sender_chat.id), title: chatTitle(m.sender_chat) } } : {}),
    text,
    entities,
    direct: chatType === "private" && !opts.business,
    mentionsAccount: addr.mentioned,
    mentions: addr.mentions,
    repliesToAccount,
    ...(addr.command ? { command: addr.command } : {}),
    ...(realReply ? { replyTo: { messageId: String(realReply.message_id), ...(realReply.from ? { fromId: String(realReply.from.id) } : {}), ...((realReply.text ?? realReply.caption) ? { text: realReply.text ?? realReply.caption } : {}) } } : {}),
    attachments: pickAttachments(m),
    ...(opts.business ? { fromOwner: !!opts.business.ownerId && String(m.from?.id) === opts.business.ownerId } : {}),
    ...(m.media_group_id ? { mediaGroupId: String(m.media_group_id) } : {}),
    ...(m.migrate_to_chat_id ? { migratedToChatId: String(m.migrate_to_chat_id) } : {}),
  }
}

/**
 * One update → zero or more events. `businessOwners` maps a business connection id to its owner's user id, so the
 * owner's own messages in a Business chat are marked (they are context, not the other person speaking).
 */
export function normalizeUpdate(u: TgUpdate, bot: TgBotIdentity, businessOwners: ReadonlyMap<string, string> = new Map()): TgEvent[] {
  const out: TgEvent[] = []
  const msg = u.message ?? u.channel_post
  const edited = u.edited_message ?? u.edited_channel_post
  if (msg || edited) {
    const m = msg ?? edited
    // A group upgraded to a supergroup: the old chat says so with migrate_to_chat_id. The new one repeats it with
    // migrate_from_chat_id; report it once, from the old side.
    if (m.migrate_to_chat_id) {
      const to = String(m.migrate_to_chat_id)
      out.push({ type: "migrated", fromRoomKey: encodeRoomKey({ chatId: String(m.chat.id) }), toRoomKey: encodeRoomKey({ chatId: to }), toChatId: to })
      return out
    }
    if (m.migrate_from_chat_id) return out
    out.push(normalizeMessage(m, bot, { edited: !!edited }))
    return out
  }
  const bm = u.business_message ?? u.edited_business_message
  if (bm) {
    const conn = String(bm.business_connection_id ?? "")
    out.push(normalizeMessage(bm, bot, { edited: !!u.edited_business_message, business: { connectionId: conn, ownerId: businessOwners.get(conn) } }))
    return out
  }
  if (u.my_chat_member) {
    const c = u.my_chat_member
    const room: TgRoomRef = { chatId: String(c.chat.id) }
    out.push({
      type: "membership",
      room,
      roomKey: encodeRoomKey(room),
      chatType: c.chat.type,
      chatTitle: chatTitle(c.chat),
      status: c.new_chat_member?.status,
      by: senderOf(c.from),
      ts: iso(c.date),
    })
    return out
  }
  if (u.business_connection) {
    const c = u.business_connection
    const rights = c.rights ?? {}
    out.push({
      type: "business_connection",
      connectionId: String(c.id),
      owner: senderOf(c.user),
      ownerChatId: String(c.user_chat_id),
      enabled: !!c.is_enabled,
      // Bot API 9.0 moved can_reply from the connection into `rights`; read both so an older payload still works.
      canReply: !!(rights.can_reply ?? c.can_reply),
      canDeleteSent: !!rights.can_delete_sent_messages,
      canEdit: !!(rights.can_reply ?? c.can_reply),
      ts: iso(c.date),
    })
    return out
  }
  if (u.deleted_business_messages) {
    const d = u.deleted_business_messages
    const room: TgRoomRef = { chatId: String(d.chat.id), businessConnectionId: String(d.business_connection_id) }
    out.push({ type: "deleted", room, roomKey: encodeRoomKey(room), messageIds: (d.message_ids ?? []).map(String) })
    return out
  }
  if (u.message_reaction) {
    const r = u.message_reaction
    const room: TgRoomRef = { chatId: String(r.chat.id) }
    const emo = (list: any[]) => (list ?? []).map((x) => x.type === "emoji" ? x.emoji : x.type === "custom_emoji" ? `custom:${x.custom_emoji_id}` : x.type).filter(Boolean)
    const before = new Set(emo(r.old_reaction))
    const after = new Set(emo(r.new_reaction))
    out.push({
      type: "reaction",
      room,
      roomKey: encodeRoomKey(room),
      messageId: String(r.message_id),
      ...(r.user ? { by: senderOf(r.user) } : r.actor_chat ? { by: senderOf(r.actor_chat) } : {}),
      added: [...after].filter((e) => !before.has(e)),
      removed: [...before].filter((e) => !after.has(e)),
      ts: iso(r.date),
    })
    return out
  }
  return out
}

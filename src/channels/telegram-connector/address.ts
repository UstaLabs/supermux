// src/channels/telegram-connector/address.ts
//
// A Telegram room inside one bot account is a chat, a forum topic inside a supergroup, or (Telegram Business) a
// private chat reached through a business connection. This codec gives each one a stable string key the router can
// store; it never contains the bot token.
//
//   chat:-1001234567890              a private chat, group, supergroup or channel
//   chat:-1001234567890/topic:42     a forum topic (message_thread_id 42)
//   biz:<connection id>/chat:5551234 a private chat answered through Telegram Business

export interface TgRoomRef {
  chatId: string
  /** A forum topic's message_thread_id. Absent for the General topic and for every non-forum chat. */
  threadId?: number
  /** Set when the chat belongs to a Telegram Business connection. */
  businessConnectionId?: string
}

export function encodeRoomKey(r: TgRoomRef): string {
  const chat = `chat:${r.chatId}`
  if (r.businessConnectionId) return `biz:${encodeURIComponent(r.businessConnectionId)}/${chat}`
  return r.threadId ? `${chat}/topic:${r.threadId}` : chat
}

export function decodeRoomKey(key: string): TgRoomRef {
  let m = /^biz:([^/]+)\/chat:(-?\d+)$/.exec(key)
  if (m) return { businessConnectionId: decodeURIComponent(m[1]!), chatId: m[2]! }
  m = /^chat:(-?\d+)(?:\/topic:(\d+))?$/.exec(key)
  if (m) return m[2] ? { chatId: m[1]!, threadId: Number(m[2]) } : { chatId: m[1]! }
  throw new Error(`not a Telegram room key: ${JSON.stringify(key)}`)
}

/** A message id inside a room. Telegram message ids are unique per chat, so the room key plus the id names it. */
export function parseMessageId(id: string): number {
  if (!/^\d+$/.test(id)) throw new Error(`not a Telegram message id: ${JSON.stringify(id)}`)
  return Number(id)
}

// #79 Channels — the shared data model. Accounts hold rooms; each room points at exactly one Agent session.
// These are the shapes the broker stores (migration 058), the CLI prints with --json, and the apps receive.
// Every row carries an owner and every write an actor (the team rule). See CONTRACT.md for the prose.
//
// Ids are prefixed strings: a_ account · r_ room · m_ room message · d_ draft · q_ request · sr_ summary run ·
// ev_ wake event. An id never encodes a phone number, address or service id.

/** The services Channels connects. `loopback` is the fake connector for tests and demos. */
export type Service = "loopback" | "whatsapp" | "whatsapp_business" | "email" | "telegram"

/** How the account reaches the service; drives the copy in Settings and the rules on own-identity mentions. */
export type AccountHow =
  | "loopback"
  | "linked_number"   // WhatsApp via our whatsmeow sidecar: a companion device of a real phone number
  | "business_api"    // WhatsApp Cloud API
  | "imap"            // IMAP IDLE + SMTP, app password
  | "bot"             // Telegram Bot API

export type AccountStatus =
  | "connecting"      // added, login not finished (QR / pairing code shown)
  | "connected"
  | "reconnecting"    // transient; the connector retries on its own
  | "logged_out"      // the owner must re-link (WhatsApp 401/405, revoked token…); raises a needs-you notification
  | "error"           // permanent failure the connector cannot retry (status_detail says why)
  | "disabled"        // the owner paused it; nothing is read or sent

export type Scope = "private" | "team"

/** Who did something. Stored as JSON on every write (created_by, updated_by, decided_by, sent_by…). */
export type Actor =
  | { kind: "owner"; user: string; device?: string }              // the person, from an app or bare CLI
  | { kind: "session"; session: string; name: string; for: string } // an Agent; `for` = the owner it acted for
  | { kind: "connector"; service: Service; account: string }       // the service told us (an edit seen inbound…)
  | { kind: "system"; why: string }                                // expiry, retention sweep, migration

/** The user id until users exist (matches notification_prefs.user_id). */
export const OWNER_USER = "owner"

export interface Account {
  id: string                    // a_…
  service: Service
  how: AccountHow
  label: string                 // "Personal", "Shop", "Dev bot"
  address_masked: string        // "+62 8·· ··· 08", "you@acme.dev", "@acme_helper_bot" — never a full number
  status: AccountStatus
  status_detail: string | null  // human line for logged_out / error
  /** True when the identity is the OWNER himself (his own linked number, his own mailbox): a native mention of it is
   * his, never the Agent's, and the room's trigger word stands in. False for a spare number, a bot, a business number. */
  own_identity: boolean
  read_receipts: boolean        // default false: an Agent never tells people the owner read them
  sign_replies: boolean         // default true: "— Miso (AI)"
  scope: Scope
  owner: string                 // user id
  created_at: string            // ISO 8601
  created_by: Actor
  updated_at: string
  updated_by: Actor
}

export type RoomKind =
  | "direct"     // one-to-one chat
  | "group"      // a group / channel / supergroup
  | "label"      // an email label or folder
  | "anyone"     // "anyone who writes in": every allowed direct conversation on the account lands here

/** When it looks. */
export type Looks = "every" | "mention" | "schedule"
/** What it may do. Binds the Agent only, never the owner. */
export type May = "ask" | "send" | "never"
/** Who can wake it. */
export type Who = "me" | "everyone" | "people"

export interface Room {
  id: string                    // r_…
  handle: string                // short, unique per Agent: "ev", "clinic"; the CLI accepts handle, id, id prefix or name
  account_id: string
  name: string                  // "Ev 🏠"
  kind: RoomKind
  /** The connector's chat id (e.g. a WhatsApp JID). Broker-internal: NEVER shown to an Agent, never in CLI output. */
  chat_ref: string
  agent: string                 // the Agent's session id
  looks: Looks
  summary_at: string[]          // ["18:00"] when looks = "schedule" (local time of the box), else []
  may: May
  who: Who
  people: string[]              // sender refs allowed to wake when who = "people"
  /** The account's own "Message yourself" chat: the owner's messages wake by `looks`. */
  self_chat: boolean
  trigger_word: string | null   // own-identity rooms only; default "<Agent>," (case-insensitive, at the start)
  people_count: number | null
  retention_days: number        // default 30
  joined_at: string             // nothing older is ever read or shown
  scope: Scope
  owner: string
  created_at: string
  created_by: Actor
  updated_at: string
  updated_by: Actor
}

/** The quiet line under each message in the room view, and `state` in `room read --json`. */
export type MessageState =
  | "context"            // seen, kept as context (every-message rooms that didn't need a wake, owner chatter…)
  | "not_mentioned"      // mention room, no mention or reply to the Agent
  | "not_allowed"        // the sender may not wake the Agent (who = me | people)
  | "woke"               // this message woke the Agent
  | "queued_for_summary" // a schedule room, waiting for the next run
  | "in_summary"         // covered by a closed summary run
  | "sent"               // the Agent's or owner's message, delivered
  | "sending"            // handed to the connector, no ack yet
  | "failed"             // the connector refused it (error says why)
  | "draft"              // an Agent's draft waiting for the owner (only in the room view; not on the service)
  | "withdrawn" | "dropped" | "expired" // a draft that never went out

export type FileKind = "photo" | "document" | "voice" | "audio" | "video" | "sticker"

export interface RoomFile {
  file_id: string               // fetch with `supermux file get` (the existing file store)
  kind: FileKind
  name?: string
  mime?: string
  size?: number
  transcript?: string           // voice notes, transcribed locally
}

export interface Sender {
  ref: string                   // opaque per-account sender ref (hashed service id); used in Room.people
  /** The sender's own id on the platform (+90 532…, @username, an email address); null for the owner and the Agent. */
  id?: string | null
  name: string                  // display name only; a number is shown masked unless already in the room's history
  me: boolean                   // the account itself (an Agent's or the owner's send through it)
  owner: boolean                // the owner wrote it (composer, or his own phone on a linked number)
  agent: boolean                // this room's Agent wrote it
}

/** How a message reached the Agent: the platform's native mention of the Agent's identity, a reply to one of its
 * messages, or (own-identity rooms only) the trigger word. Never a name typed as text. */
export type WakeVia = "mention" | "reply" | "word" | "every" | "dm"

export interface RoomMessage {
  id: string                    // m_…
  room_id: string
  at: string
  from: Sender
  text: string
  reply_to: string | null       // m_… when we have the quoted message
  thread: string | null
  /** v2: email subject; null elsewhere. */
  subject: string | null
  files: RoomFile[]
  mentions: Array<{ name: string; you: boolean; owner: boolean }>
  wakes: { via: WakeVia } | null
  state: MessageState
  edited: { at: string; old_text: string; by: Actor } | null
  deleted: { at: string; by: Actor } | null
  reactions: Array<{ emoji: string; from: string; me: boolean }>
  draft_id: string | null       // when state = draft / withdrawn / dropped / expired
  event_id: string | null       // ev_… that woke the Agent
  sent_by: Actor | null         // outbound: who sent it (Agent, or the owner, or the owner approving a draft)
  error: string | null          // state = failed
}

export type DraftKind = "send" | "edit" | "delete" | "react"
export type DraftState = "waiting" | "sent" | "dropped" | "withdrawn" | "expired" | "failed"

export interface Draft {
  id: string                    // d_…
  room_id: string
  agent: string                 // session id that drafted it
  kind: DraftKind
  text: string                  // send/edit: the proposed text; react: the emoji
  reply_to: string | null       // m_…
  target: string | null         // edit/delete/react: the m_… it acts on
  old_text: string | null       // edit: shown side by side
  files: RoomFile[]
  state: DraftState
  created_at: string
  expires_at: string            // created_at + 24 h
  decided_at: string | null
  decided_by: Actor | null
  sent_text: string | null      // what actually went out (the owner may edit before sending)
  message_id: string | null     // the m_… it became
  reason: string | null         // withdraw / drop reason, failure text
}

export type RequestState = "waiting" | "approved" | "ignored" | "expired"

/** A stranger who wrote to a bot or business account. Only the owner sees the text; an Agent sees a count. */
export interface ChannelRequest {
  id: string                    // q_…
  account_id: string
  sender: { ref: string; name: string }
  code: string                  // the short pairing code the stranger was given (expires after 1 h)
  first_text: string            // owner-only
  waiting_since: string
  code_expires_at: string
  state: RequestState
  lands: { room_id: string; agent: string } | { new_direct: true; agent: string }
  decided_at: string | null
  decided_by: Actor | null
}

export type SummaryState = "due" | "done" | "quiet"

export interface SummaryRun {
  id: string                    // sr_…
  room_id: string
  agent: string
  due_at: string
  from_at: string               // everything after the last closed run (or joined_at)
  to_at: string
  message_count: number
  state: SummaryState
  closed_at: string | null
}

export type WakeKind = "message" | "summary" | "draft_result" | "request_approved" | "edited" | "account_status"

/** One wake of an Agent by Channels. Several messages arriving close together in one room are batched into one. */
export interface WakeEvent {
  id: string                    // ev_…
  room_id: string | null
  agent: string
  kind: WakeKind
  message_ids: string[]
  created_at: string
  delivered_at: string | null
}

/** A chat the connector can see, for the room picker. Only shown to the owner; nothing in it is stored until picked. */
export interface ChatInfo {
  chat_ref: string
  name: string
  kind: RoomKind
  people_count: number | null
  last_activity: string | null
  /** The account's own "Message yourself" chat (WhatsApp). Set by the connector; absent = no. */
  is_self?: boolean
}

/** Room defaults for a newly picked room (proposal: "New rooms start safe"). */
export function defaultRoomRules(kind: RoomKind): { looks: Looks; may: May; who: Who } {
  switch (kind) {
    case "group": return { looks: "mention", may: "ask", who: "everyone" }
    case "label": return { looks: "schedule", may: "never", who: "everyone" }
    case "direct":
    case "anyone": return { looks: "every", may: "ask", who: "everyone" }
  }
}

export const DRAFT_TTL_MS = 24 * 60 * 60 * 1000
export const REQUEST_CODE_TTL_MS = 60 * 60 * 1000
export const DEFAULT_RETENTION_DAYS = 30
/** Context given to an Agent in a wake turn / mention rooms (proposal: "about the last 50 messages"). */
export const CONTEXT_BUFFER = 50
/** Bot-to-bot hop limit (Hermes uses 4). */
export const HOP_LIMIT = 4

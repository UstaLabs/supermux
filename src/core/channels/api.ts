// #79 Channels — the broker API the apps call (desktop, web, Android, iOS), and the live frames they receive.
//
// Transport: the existing authenticated HTTP API (same auth as /notifications: a paired device = the owner) under
// /channels, plus frames on the existing /ws broadcast (`type: "channels_*"`). Every write records the device as the
// actor ({kind:"owner", user:"owner", device:<device name>}). Errors are {error, code?} with the usual HTTP status:
// 400 usage · 403 owner_only/not allowed · 404 not_found · 409 state conflict (draft already decided) · 422 the
// service refused (code = ConnectorErrorCode) · 503 Channels not running.
//
// Agents never use these routes; they use the CLI (`supermux room …`), whose --json shapes are in CONTRACT.md.

import type { ConnectorCapabilities, ConnectorErrorCode } from "./connector"
import type {
  Account, AccountHow, ChannelRequest, ChatInfo, Draft, Looks, May, Room, RoomMessage, Service, SummaryRun, Who,
} from "./types"

// ---- Routes --------------------------------------------------------------------------------------------------------

/** GET /channels — everything Settings ▸ Channels and the Agent side need at start. */
export interface ChannelsSnapshot {
  services: ServiceInfo[]
  accounts: Account[]
  rooms: Array<Room & RoomCounts>
  /** Waiting only. */
  drafts: Draft[]
  /** Waiting only. */
  requests: ChannelRequest[]
  /** Per account id. */
  capabilities: Record<string, ConnectorCapabilities>
}

export interface RoomCounts {
  unread: number                 // the Agent's unread (messages after its read marker)
  drafts: number                 // waiting drafts
  next_summary: string | null    // ISO, schedule rooms
  agent_name: string             // display name of room.agent
}

/** Which services this broker can connect, and how (the add-account flow lists these). */
export interface ServiceInfo {
  service: Service
  how: AccountHow
  available: boolean             // false = the connector isn't built/running here (e.g. the sidecar binary missing)
  why_not: string | null
  /** The connect step the app shows. */
  connect: "qr_or_phone" | "secrets"
  /** For connect = "secrets": the fields to ask for (secret ones are masked and go to the secret store). */
  fields: Array<{ key: string; label: string; secret: boolean; placeholder?: string }>
  /** Printed on the service choice (ban risk on linked numbers, paid on WhatsApp Business…). */
  risk: string | null
}

/** POST /channels/accounts → { account } (status "connecting"). Then POST …/login to connect. */
export interface CreateAccountBody {
  service: Service
  how: AccountHow
  label: string
  own_identity?: boolean         // linked numbers: is this the owner's own number? (default true for linked_number)
  config?: Record<string, unknown>
  secrets?: Record<string, string>
  scope?: "private" | "team"
}

/** PATCH /channels/accounts/:id → { account } */
export interface AccountPatch {
  label?: string
  read_receipts?: boolean
  sign_replies?: boolean
  own_identity?: boolean
  scope?: "private" | "team"  // Shared with: only me / team (the account's rooms follow)
  disabled?: boolean             // true → status "disabled"; false → reconnect
  secrets?: Record<string, string> // replace a token / app password
}

/** DELETE /channels/accounts/:id?delete_messages=1 → { ok: true }. Stops reading at once. */

/** POST /channels/accounts/:id/login → 202 { ok: true }. Progress: `channels_login` frames. */
export type LoginBody = { method: "qr" } | { method: "phone"; phone: string } | { method: "secrets" }

/** GET /channels/accounts/:id/chats → { chats } for the room picker (nothing is stored until a room is created). */
export interface ChatsResponse { chats: Array<ChatInfo & { room_id: string | null }> }

/** POST /channels/rooms → { room }. Unset rules take defaultRoomRules(kind). */
export interface CreateRoomBody {
  account_id: string
  chat_ref: string               // from GET …/chats; "*" with kind "anyone" for "anyone who writes in"
  kind?: ChatInfo["kind"]
  is_self?: boolean              // from the picker's ChatInfo: the account's own "Message yourself" chat        // from the picker's ChatInfo (default "group"; "anyone" when chat_ref is "*")
  people_count?: number | null
  agent: string                  // an Agent session id (not a worker)
  name?: string
  looks?: Looks
  summary_at?: string[]
  may?: May
  who?: Who
  people?: string[]
  trigger_word?: string | null
}

/** PATCH /channels/rooms/:id → { room } */
export type RoomPatch = Partial<Pick<Room, "name" | "agent" | "looks" | "summary_at" | "may" | "who" | "people" | "trigger_word" | "retention_days" | "handle" | "self_chat">>

/** DELETE /channels/rooms/:id?delete_messages=1 → { ok: true } */

/** GET /channels/rooms/:id/messages?before=m_…&limit=50&agent_only=1 → newest last. */
export interface MessagesResponse {
  room: Room & RoomCounts
  messages: RoomMessage[]
  drafts: Draft[]                // this room's waiting drafts (shown above the composer)
  older: string | null           // pass as ?before= for the next page
  floor: string                  // joined_at or the retention edge: "nothing older"
  window: { open_until: string } | null
  /** "anyone" rooms: the reply window of each listed message's conversation, by message id (the composer replies to
   * one of them); {} elsewhere. */
  windows: Record<string, { open_until: string }>
}

/** POST /channels/rooms/:id/send — the owner's composer. Room rules don't bind the owner; the service's do.
 * Exactly one of: text (with optional reply_to/files), react, edit, delete. → { message } or 422 { code }. */
export interface OwnerSendBody {
  text?: string
  reply_to?: string              // m_…
  files?: string[]               // file ids from POST /upload
  react?: { message: string; emoji: string }  // emoji "" removes
  edit?: { message: string; text: string }    // the owner's own sent messages only
  delete?: { message: string }
  /** v2: an approved template (WhatsApp Business outside the window); reply_to picks the conversation in "anyone". */
  template?: { name: string; language: string; params?: string[] }
}

/** GET /channels/accounts/:id/setup → { setup } (what to paste into the service's console, e.g. Meta's callback URL +
 * verify token; null when the service needs none). */

/** GET /channels/accounts/:id/templates → { templates } (WhatsApp Business; 422 unsupported elsewhere). */
export interface TemplatesResponse { templates: Array<{ name: string; language: string; category?: string; params: number }> }

/** POST /channels/drafts/:id/send { text? } → { draft, message }   (text = the owner edited it before sending)
 *  POST /channels/drafts/:id/drop { reason? } → { draft }
 *  409 when the draft is no longer waiting. */
export interface DraftDecisionBody { text?: string; reason?: string }

/** POST /channels/requests/:id/approve { agent? } → { request, room }  (agent overrides where they land)
 *  POST /channels/requests/:id/ignore → { request } (they aren't told) */
export interface ApproveRequestBody { agent?: string }

/** GET /channels/rooms/:id/summaries → { runs } (recent runs, for Agent details) */
export interface SummariesResponse { runs: SummaryRun[] }

export interface ApiError { error: string; code?: ConnectorErrorCode | "owner_only" | "not_found" | "draft_closed" | "usage" }

// ---- Live frames on /ws --------------------------------------------------------------------------------------------

export type ChannelsFrame =
  | { type: "channels_account"; account: Account; capabilities: ConnectorCapabilities | null }
  | { type: "channels_account_removed"; id: string }
  | { type: "channels_room"; room: Room & RoomCounts }
  | { type: "channels_room_removed"; id: string }
  /** A new or changed room message (edited, deleted, reaction, state moved from woke → in_summary…). */
  | { type: "channels_message"; room_id: string; message: RoomMessage }
  | { type: "channels_draft"; draft: Draft }
  | { type: "channels_request"; request: ChannelRequest }
  | { type: "channels_login"; account: string; step: "qr"; qr: string; expires_at: string }
  | { type: "channels_login"; account: string; step: "pair_code"; code: string; expires_at: string }
  | { type: "channels_login"; account: string; step: "done"; address_masked: string }
  | { type: "channels_login"; account: string; step: "failed"; error: string }

// ---- Cards in the Agent's chat -------------------------------------------------------------------------------------

/** Room turns in the Agent's ONE chat carry a card on the transcript entry (`room_card`), so the app draws "woke by
 * Ayşe in Ev 🏠", "sent in Ev 🏠 · you approved it", a draft with Send/Edit/Drop, an edit, a summary or a request.
 * Every card links to the room (room_id) and, where there is one, the message (message_id). */
export type RoomCard =
  | { kind: "woke"; room_id: string; room_name: string; service: Service; event_id: string; message_ids: string[]; from: string; text: string }
  | { kind: "sent"; room_id: string; room_name: string; service: Service; message_id: string; approved_by_owner: boolean; text: string }
  | { kind: "draft"; room_id: string; room_name: string; service: Service; draft_id: string }
  | { kind: "draft_result"; room_id: string; room_name: string; service: Service; draft_id: string; outcome: "sent" | "dropped" | "expired" | "failed"; edited_text: string | null; reason: string | null }
  | { kind: "edited"; room_id: string; room_name: string; service: Service; message_id: string; old_text: string; new_text: string }
  | { kind: "summary"; room_id: string; room_name: string; service: Service; run_id: string; message_count: number; from_at: string; to_at: string }
  | { kind: "request"; request_id: string; account_id: string; lands_in: string }

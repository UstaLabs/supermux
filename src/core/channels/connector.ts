// #79 Channels — connector interface v2. A connector knows nothing about Agents, rooms or rules: it reads, sends,
// edits, deletes and reacts for its ACCOUNTS, and reports what the service says (including native mention and reply
// metadata). Everything that decides — which room, whether it wakes, send vs draft vs refuse — is the broker's.
//
// This is today's Channel rule (src/channels/channel.ts: "an adapter knows no session") extended from one chat to
// many accounts and many chats. The old Channel interface stays as is for the frozen remote control.

import type { AccountHow, AccountStatus, ChatInfo, FileKind, Service } from "./types"

/** What one account on this service can do. The UI and the room rules read limits from here, never from a table. */
export interface ConnectorCapabilities {
  /** Edit a message the account sent. window_sec = null means no limit. */
  edit: { supported: boolean; window_sec: number | null }
  /** Delete for everyone a message the account sent. */
  delete: { supported: boolean; window_sec: number | null }
  react: boolean
  reply: boolean
  threads: boolean
  groups: boolean
  /** The service delivers native mentions (entities, mentioned JIDs, app_mention, plus-alias). */
  mentions: boolean
  files: { kinds: FileKind[]; max_bytes: number }
  /** A per-conversation reply window (WhatsApp Business 24 h, Telegram Business 24 h); null when none. */
  reply_window_sec: number | null
  read_receipts: boolean
  /** Safety rate limit for sends (linked personal numbers). null = only the service's own limits. */
  send_rate: { per_minute: number } | null
  /** Instant (push / IDLE / websocket) or polled every few minutes. */
  instant: boolean
  /** v2: the service bills per message (WhatsApp Business): the UI says it's a paid channel. */
  paid?: boolean
  /** v2: an outside-the-window message must be an approved template (WhatsApp Business). */
  templates?: boolean
}

/** What the broker hands a connector for one account. Secrets come from the secret store, never from a DB row. */
export interface ConnectorAccount {
  id: string                     // a_…
  how: AccountHow
  /** Service-specific, non-secret config (phone number id, IMAP host, bot username…). */
  config: Record<string, unknown>
  /** Service-specific secrets (bot token, app password, Cloud API token). Empty for the WhatsApp sidecar, whose
   * session lives in its own store under the account's data dir. */
  secrets: Record<string, string>
  /** A private directory for this account (sidecar session store, IMAP state). 0700. */
  data_dir: string
  /** v2: the account's public webhook URL (relay origin + /channels/hooks/<service>/<account>), when the broker has a
   * public origin; Settings shows it ("paste this into Meta"). */
  webhook_url?: string
  /** v2: the chat refs that are rooms right now (also sent later through setChats). Read only what's listed. */
  room_chats?: string[]
  /** v2: the account is the owner's own identity ("Mine"); false = a spare / the Agent's own. The broker re-opens the
   * account when the owner changes it. */
  own_identity?: boolean
}

/** A message as the service reported it. All refs are the SERVICE's ids, opaque to the broker. */
export interface InboundRoomMessage {
  ext_id: string                 // the service's message id
  at: string                     // ISO 8601
  sender: {
    ref: string                  // service sender id (JID, Telegram user id, email address); the broker hashes it
    name: string                 // display name as the service gives it (push name, first+last, From name)
    /** The account itself sent it (from the owner's phone on a linked number, or an echo of our own send). */
    is_self: boolean
    is_bot?: boolean             // for the bot-loop hop limit
  }
  text: string                   // plain text; formatting stripped or kept as the service's light markup
  /** NATIVE mentions only, as the service reports them. is_self = it mentions this account's own identity. */
  mentions: Array<{ ref: string; name?: string; is_self: boolean }>
  /** The message this one replies to / quotes. sender_is_self = the quoted message was sent by this account. */
  reply_to: { ext_id: string; sender_is_self: boolean } | null
  thread: string | null
  /** v2: email subject (shown in the room view; replies keep "Re: …"). */
  subject?: string
  files: Array<{ ref: string; kind: FileKind; name?: string; mime?: string; size?: number }>
  /** Email: the plus-alias the mail was addressed to (To/Cc), so the broker can tell which Agent was "mentioned". */
  addressed_to?: string[]
  /** Hop count when the service carries it (bot-to-bot loop guard); omitted otherwise. */
  hops?: number
}

/** Everything a connector reports. `chat` is always the service chat ref (a room's chat_ref). */
export type ConnectorEvent =
  | { type: "message"; account: string; chat: { ref: string; name: string; kind: ChatInfo["kind"] }; message: InboundRoomMessage }
  | { type: "edited"; account: string; chat: string; ext_id: string; text: string; at: string; by_self: boolean }
  | { type: "deleted"; account: string; chat: string; ext_id: string; at: string; by_self: boolean }
  | { type: "reaction"; account: string; chat: string; ext_id: string; emoji: string; sender: { ref: string; name: string; is_self: boolean }; at: string }
  | { type: "status"; account: string; status: AccountStatus; detail?: string }
  /** Login progress during connect: a fresh QR payload, a phone pairing code, or done. */
  | { type: "login"; account: string; step: "qr"; qr: string; expires_at: string }
  | { type: "login"; account: string; step: "pair_code"; code: string; expires_at: string }
  | { type: "login"; account: string; step: "done"; address_masked: string; self_ref: string }
  | { type: "login"; account: string; step: "failed"; error: string }
  /** v2: what happened to a send after the service accepted it (Meta reports failures asynchronously). Only `failed`
   * changes anything today: the message turns failed with the error. */
  | { type: "delivery"; account: string; chat: string; ext_id: string; state: "sent" | "delivered" | "read" | "failed"; at: string; error?: { code: ConnectorErrorCode; message: string } }
  /** v2: the chat's id changed (Telegram group → supergroup): the broker rewrites the room's chat_ref. */
  | { type: "chat_moved"; account: string; from: string; to: string }
  /** v2: the account was removed from / left a chat: its room stops receiving; the owner is told. */
  | { type: "chat_left"; account: string; chat: string; reason?: string }

export interface ConnectorSend {
  account: string
  chat: string                   // the room's chat_ref (the broker resolved it; Agents never supply one)
  text: string                   // already formatted for the service and signed by the broker
  reply_to?: string              // ext_id
  /** v2: the raw sender ref of the message replied to (WhatsApp groups need it to quote), when the broker kept it. */
  reply_to_sender?: string
  thread?: string
  files?: Array<{ path: string; kind: FileKind; name: string; mime?: string }>
  /** Native mentions to make, as refs the connector reported earlier for people in this chat. */
  mentions?: string[]
  /** Email: subject (kept as "Re: …") and the alias to send from. */
  subject?: string
  from_alias?: string
  /** v2: the Agent this send is for (absent = the owner). Email derives the plus-alias From from it. */
  agent?: { id: string; name: string }
  /** v2: an approved template instead of free text (WhatsApp Business, outside the 24 h window). */
  template?: { name: string; language: string; params?: string[] }
}

export type ConnectorErrorCode =
  | "unsupported"     // the service lacks it
  | "window_closed"   // edit/delete/reply window passed
  | "too_large"
  | "rate_limited"    // retry_after_sec set
  | "logged_out"
  | "not_found"
  | "service_error"   // the service refused or timed out; message carries its text

export type ConnectorResult<T = unknown> =
  | { ok: true; value: T }
  | { ok: false; code: ConnectorErrorCode; message: string; retry_after_sec?: number }

export interface Connector {
  readonly service: Service
  /** Capabilities for one account (they may differ per how: bot vs Business connection), and per chat where the
   * service differs inside one account (a Telegram Business chat on a bot account). The broker passes the room's
   * chat_ref whenever it checks a limit for a room. */
  capabilities(account: string, chat?: string): ConnectorCapabilities

  start(): Promise<void>
  stop(): Promise<void>

  /** Begin serving an account (on boot for every stored account, and when one is added). Idempotent. */
  openAccount(acc: ConnectorAccount): Promise<void>
  /** Stop serving it. `forget` also deletes its session/data (disconnect + delete). */
  closeAccount(account: string, opts?: { forget?: boolean }): Promise<void>
  /** Start or restart interactive login (WhatsApp QR / phone code). Progress arrives as `login` events. Services with
   * no interactive login (token, app password) validate the secrets and emit `login` done or failed. */
  login(account: string, method: { kind: "qr" } | { kind: "phone"; phone: string } | { kind: "secrets" }): Promise<ConnectorResult<void>>

  /** For the room picker. Owner-only; nothing returned here is stored until a room is picked. */
  listChats(account: string): Promise<ConnectorResult<ChatInfo[]>>

  /** v2: which chat refs are rooms (called after openAccount and whenever a room is created, moved or removed). */
  setChats?(account: string, chats: string[]): Promise<void>
  /** v2: the service calling back (GET verify + POST events) at /channels/hooks/<service>/<account>, before device
   * auth; the connector verifies the service's signature itself. */
  webhook?(account: string, req: Request): Promise<Response>
  /** v2: what the owner pastes into the service's console (WhatsApp Business: callback URL, verify token, fields). */
  setupInfo?(account: string): Promise<object | null | undefined> | object | null | undefined
  /** v2: approved templates the owner's composer can send outside the reply window. */
  templates?(account: string): Promise<ConnectorResult<Array<{ name: string; language: string; category?: string; params: number }>>>

  /** ext_ids: a long text the service splits into several messages (Telegram 4096); ext_id is the first. */
  send(req: ConnectorSend): Promise<ConnectorResult<{ ext_id: string; at: string; ext_ids?: string[] }>>
  edit(account: string, chat: string, ext_id: string, text: string): Promise<ConnectorResult<{ at: string }>>
  delete(account: string, chat: string, ext_id: string): Promise<ConnectorResult<{ at: string }>>
  /** emoji "" removes the account's reaction. `sender` (v2): the reacted message's raw sender ref, when kept. */
  react(account: string, chat: string, ext_id: string, emoji: string, sender?: string): Promise<ConnectorResult<void>>
  /** Read receipts; only called when the account's read_receipts setting is on. */
  markRead?(account: string, chat: string, ext_ids: string[]): Promise<ConnectorResult<void>>
  /** Download an inbound file into the broker's file store; returns a local path. */
  fetchFile(account: string, ref: string): Promise<ConnectorResult<{ path: string; mime?: string; name?: string }>>

  on(event: "event", handler: (ev: ConnectorEvent) => void): void
}

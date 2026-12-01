/**
 * The email connector's own shapes. The broker-facing connector v2 contract
 * lives in src/core/channels/ (Core's); `connector.ts` maps between the two.
 */

import type { MailAddress } from "./address"

export type EmailPresetId = "gmail" | "icloud" | "outlook" | "fastmail" | "custom"

export interface ServerEndpoint {
  host: string
  port: number
  /** true = implicit TLS (993 / 465); false = STARTTLS required (143 / 587). */
  secure: boolean
}

export interface EmailAccountConfig {
  /** Broker's account id (owner-scoped, from the Channels tables). */
  id: string
  preset: EmailPresetId
  /** The mailbox address; also the IMAP/SMTP login unless `username` is set. */
  address: string
  username?: string
  /** The app password. Read from the secret store by the caller, never persisted by the connector. */
  password: string
  imap: ServerEndpoint
  smtp: ServerEndpoint
  /** Display name for From when the account's owner sends. */
  displayName?: string
  /**
   * Test-only: accept a self-signed certificate. Never set from the UI for a
   * preset; a custom server may need it on a LAN, and the connect step says so.
   */
  allowSelfSigned?: boolean
  /**
   * Test-only: a server on loopback with no TLS at all (a throwaway GreenMail).
   * Without it, a non-implicit-TLS endpoint REQUIRES STARTTLS, so the app
   * password never crosses the wire in clear.
   */
  allowPlaintext?: boolean
}

/**
 * A room on an email account is a mailbox folder: a Gmail label is a folder
 * over IMAP, and "anyone who writes in" is INBOX. One IMAP connection idles on
 * each watched folder.
 */
export interface EmailRoomSpec {
  /** Broker's room id. */
  id: string
  accountId: string
  /** IMAP path, e.g. "INBOX" or "Clients/Acme" or Gmail's "Support". */
  folder: string
  /**
   * The plus-aliases that mention an Agent in this room (normally one: the
   * room's Agent). A mail with one of these in To/Cc is a native mention, and
   * the Agent's sends go out From that alias so replies come back to it.
   */
  aliases: string[]
}

export interface EmailAttachmentIn {
  file_id: string
  kind: "photo" | "document" | "audio" | "video" | "voice" | "video_note"
  mime?: string
  size?: number
  name?: string
  /** Inline image referenced by the HTML (cid:) rather than a real attachment. */
  inline?: boolean
}

/** One inbound mail, as the connector hands it to the broker. */
export interface EmailInbound {
  accountId: string
  roomId: string
  folder: string
  uid: number
  uidValidity: string
  /** The Message-ID header, brackets kept, or a synthetic `<uid.validity@folder>` when the mail has none. */
  messageId: string
  threadId: string
  from: MailAddress
  replyTo: MailAddress[]
  to: MailAddress[]
  cc: MailAddress[]
  subject: string
  /** The Date header, else the server's INTERNALDATE, ISO 8601. */
  ts: string
  /** The new text for the Agent (quoted thread cut, HTML converted). */
  text: string
  /** True when a quoted thread was cut off `text`. */
  quotedCut: boolean
  attachments: EmailAttachmentIn[]
  inReplyTo?: string
  references: string[]
  /** Native mention: the alias that was in To/Cc, if any. */
  mentionedAlias?: string
  /** In-Reply-To (else References) points at a mail this account sent through supermux. */
  repliesToOwn: boolean
  /** The sent mail it replies to, when `repliesToOwn`. */
  repliesToMessageId?: string
  /** Sent from the account's own mailbox (any alias). The owner writing, or our own copy. */
  fromSelf: boolean
  /** Auto-Submitted / Precedence / mailing-list markers: the router should not answer these by default. */
  automated: boolean
}

export interface EmailSendRequest {
  accountId: string
  roomId: string
  /** The broker-side id of the message being replied to; resolved by the caller to the mail. */
  replyTo: ReplyParent
  text: string
  /** Absolute paths of files to attach (from the file store). */
  files?: Array<{ path: string; name?: string; mime?: string }>
  /** Who is sending: an Agent's alias sends From that alias; the owner sends From the account address. */
  actor: { kind: "agent"; alias: string; name?: string } | { kind: "owner"; name?: string }
}

/** What the connector needs to know about the mail it is replying to. */
export interface ReplyParent {
  messageId?: string
  references: string[]
  subject: string
  from: MailAddress[]
  replyTo: MailAddress[]
  to: MailAddress[]
  cc: MailAddress[]
}

export interface EmailSendResult {
  messageId: string
  threadRefs: string[]
  to: MailAddress[]
  cc: MailAddress[]
  subject: string
  /** Whether a copy was appended to the Sent folder by us (non-Gmail) or by the server (Gmail). */
  sentCopy: "server" | "appended" | "none"
}

export type EmailAccountState =
  | { state: "connecting" }
  | { state: "connected" }
  | { state: "reconnecting"; attempt: number; retryInMs: number; error: string }
  /** Login refused: the app password, IMAP access or 2-step setup. Needs the owner; no retry spin. */
  | { state: "auth_failed"; error: string }
  | { state: "folder_missing"; folder: string }
  | { state: "stopped" }

/** Where the connector keeps its cursors and its own sent ids. Core may back this with the Channels tables. */
export interface EmailStateStore {
  getCursor(accountId: string, folder: string): { uidValidity: string; lastUid: number } | undefined
  setCursor(accountId: string, folder: string, cursor: { uidValidity: string; lastUid: number }): void
  rememberSent(accountId: string, messageId: string, meta: { roomId: string; ts: string }): void
  wasSent(accountId: string, messageId: string): boolean
}

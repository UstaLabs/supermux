/**
 * The email connector's own shapes. The broker-facing Connector v2 contract
 * lives in src/core/channels/connector.ts (Core's); `connector.ts` here maps
 * between the two.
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

/** One attachment of an inbound mail. `index` is its position among the mail's kept attachments. */
export interface EmailAttachmentInfo {
  index: number
  kind: "photo" | "document" | "audio" | "video"
  mime: string
  size: number
  name?: string
  inline?: boolean
}

/** One inbound mail, parsed. The connector maps it onto the contract's InboundRoomMessage. */
export interface ParsedEmail {
  folder: string
  uid: number
  uidValidity: string
  /** The Message-ID header, brackets kept, or a synthetic `<uid.validity@folder.supermux.invalid>` when the mail has none. */
  messageId: string
  threadId: string
  from: MailAddress
  replyTo: MailAddress[]
  to: MailAddress[]
  cc: MailAddress[]
  subject: string
  /** When the server received it (INTERNALDATE), else the Date header; ISO 8601. */
  ts: string
  /** The new text for the Agent (quoted thread cut, HTML converted). */
  text: string
  /** True when a quoted thread was cut off `text`. */
  quotedCut: boolean
  attachments: EmailAttachmentInfo[]
  inReplyTo?: string
  references: string[]
  /** Plus-addresses of the account's own mailbox in To/Cc: the broker matches them to Agents' aliases. */
  addressedTo: string[]
  /** The mail this one answers, when it is one we sent (In-Reply-To, else References). */
  repliesToOwn?: string
  /** In-Reply-To (else the newest Reference): what it replies to, ours or not. */
  repliesTo?: string
  /** Sent from the account's own mailbox (any alias): the owner writing from a mail app, or our own copy. */
  fromSelf: boolean
  /** Auto-Submitted / Precedence / mailing-list markers. */
  automated: boolean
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

/** A reply the connector is asked to send. */
export interface EmailSendRequest {
  parent: ReplyParent
  text: string
  /** Absolute paths of files to attach. */
  files?: Array<{ path: string; name?: string; mime?: string }>
  /** Send From (and Reply-To) this plus-alias of the account (an Agent); unset = the account address (the owner). */
  fromAlias?: string
  fromName?: string
}

export interface EmailSendResult {
  messageId: string
  references: string[]
  to: MailAddress[]
  cc: MailAddress[]
  from: MailAddress
  subject: string
  at: string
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

/** Cursors and our own sent ids (EmailStore implements it). */
export interface EmailStateStore {
  getCursor(accountId: string, folder: string): { uidValidity: string; lastUid: number } | undefined
  setCursor(accountId: string, folder: string, cursor: { uidValidity: string; lastUid: number }): void
  rememberSent(accountId: string, messageId: string, meta: { ts: string }): void
  wasSent(accountId: string, messageId: string): boolean
}

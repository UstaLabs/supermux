// src/channels/telegram-connector/v2.ts
//
// The Telegram connector on Channels' Connector v2 contract (src/core/channels/connector.ts). It adapts
// TelegramBots (the multi-bot Bot API layer: one long-poller per token) to the contract's shapes:
//   - chat ref = the room key from ./address ("chat:<id>", "chat:<id>/topic:<n>", "biz:<conn>/chat:<id>");
//   - native mentions from entities, replies from reply_to_message (normalize.ts);
//   - poller state → account `status` events; a revoked token → logged_out;
//   - a token whose bot the frozen remote control polls is refused at login and at open.
import { readFileSync, renameSync } from "fs"
import { files as pfiles } from "@supermux/platform"
import { join } from "path"
import type {
  Connector, ConnectorAccount, ConnectorCapabilities, ConnectorErrorCode, ConnectorEvent, ConnectorResult, ConnectorSend,
} from "../../core/channels/connector"
import type { AccountStatus, ChatInfo, FileKind } from "../../core/channels/types"
import type { ServiceInfo } from "../../core/channels/api"
import { decodeRoomKey, encodeRoomKey } from "./address"
import { TelegramBots, TgConnectorError, type TgConnectorErrorCode, type TgConnectorOptions, type TgKnownChat } from "./connector"
import type { TgAttachmentKind, TgEvent, TgMessageEvent } from "./normalize"
import type { PollerState } from "./poller"

const H48 = 48 * 3600
/** Bots may download files up to 20 MB and upload up to 50 MB (Bot API limits, without a local Bot API server). */
const UPLOAD_MAX = 50 * 1024 * 1024

export interface TelegramConnectorOptions extends Omit<TgConnectorOptions, "downloadDir"> {}

export class TelegramConnector implements Connector {
  readonly service = "telegram" as const
  private readonly bots: TelegramBots
  private readonly handlers: Array<(ev: ConnectorEvent) => void> = []
  private readonly accounts = new Map<string, ConnectorAccount>()
  private readonly lastStatus = new Map<string, AccountStatus>()
  private started = false

  constructor(private readonly o: TelegramConnectorOptions = {}) {
    this.bots = new TelegramBots({ ...o })
    this.bots.onEvent(({ accountId, event }) => this.translate(accountId, event))
    this.bots.onState((accountId, s) => this.status(accountId, s))
  }

  on(event: "event", handler: (ev: ConnectorEvent) => void): void {
    if (event === "event") this.handlers.push(handler)
  }

  async start(): Promise<void> { this.started = true }

  async stop(): Promise<void> {
    this.started = false
    for (const id of this.bots.accountIds()) this.saveChats(id)
    await this.bots.stop()
  }

  /**
   * Capabilities for the account's ordinary chats. A Telegram Business chat (chat ref "biz:…") differs: pass its
   * chat ref to get the Business limits (24 h reply window, 48 h edit/delete, no reactions).
   */
  capabilities(account: string, chat?: string): ConnectorCapabilities {
    const base: ConnectorCapabilities = {
      edit: { supported: true, window_sec: null },
      delete: { supported: true, window_sec: H48 },
      react: true,
      reply: true,
      threads: true,
      groups: true,
      mentions: true,
      files: { kinds: ["photo", "document", "voice", "audio", "video", "sticker"], max_bytes: UPLOAD_MAX },
      reply_window_sec: null,
      read_receipts: false,
      send_rate: null,
      instant: true,
    }
    if (!chat?.startsWith("biz:")) return base
    let canDelete = true
    try { canDelete = this.bots.capabilities(account, chat).delete.supported } catch { /* account not open: report the service's limits */ }
    return {
      ...base,
      // The bot's own Business messages have no edit window (Bot API: the 48 h limit is for messages not sent by the
      // bot), but sending and editing both need an incoming message in the last 24 h: reply_window_sec.
      edit: { supported: true, window_sec: null },
      delete: { supported: canDelete, window_sec: H48 },
      react: false,
      threads: false,
      groups: false,
      reply_window_sec: 24 * 3600,
    }
  }

  async openAccount(acc: ConnectorAccount): Promise<void> {
    const token = acc.secrets.token?.trim()
    const prev = this.accounts.get(acc.id)
    if (prev && prev.secrets.token?.trim() === token && this.bots.accountIds().includes(acc.id)) return // idempotent
    if (prev) await this.closeAccount(acc.id)
    this.accounts.set(acc.id, acc)
    if (!token) { this.emitStatus(acc.id, "logged_out", "No bot token is stored for this account."); return }
    this.emitStatus(acc.id, "connecting")
    try {
      await this.bots.addAccount({ accountId: acc.id, token }, this.loadChats(acc))
    } catch (err) {
      const e = asTg(err)
      // A network failure at boot is transient: retry on our own; anything Telegram itself refused needs the owner.
      if (e.code === "network") {
        this.emitStatus(acc.id, "reconnecting", e.message)
        setTimeout(() => { if (this.accounts.get(acc.id) === acc && !this.bots.accountIds().includes(acc.id)) void this.openAccount({ ...acc }) }, 30_000).unref?.()
        return
      }
      this.emitStatus(acc.id, e.code === "unauthorized" ? "logged_out" : "error", e.message)
    }
  }

  async closeAccount(account: string, opts: { forget?: boolean } = {}): Promise<void> {
    const acc = this.accounts.get(account)
    if (this.bots.accountIds().includes(account)) this.saveChats(account)
    await this.bots.removeAccount(account)
    this.accounts.delete(account)
    this.lastStatus.delete(account)
    if (opts.forget && acc) {
      try { pfiles.writePrivate(join(acc.data_dir, "chats.json"), "[]") } catch { /* the broker deletes the dir */ }
    }
  }

  /** Telegram has no interactive login: validate the pasted token (secrets), then report done or failed. */
  async login(account: string, method: { kind: "qr" } | { kind: "phone"; phone: string } | { kind: "secrets" }): Promise<ConnectorResult<void>> {
    if (method.kind !== "secrets") return fail("unsupported", "A Telegram bot connects with its BotFather token, not a QR code or phone number.")
    const acc = this.accounts.get(account)
    const token = acc?.secrets.token?.trim()
    if (!acc || !token) return this.loginFailed(account, new TgConnectorError("invalid_token", "Paste the bot's token from BotFather."))
    try {
      const { bot, warnings } = await this.bots.validateToken(token, { exceptAccountId: account })
      this.emit({ type: "login", account, step: "done", address_masked: `@${bot.username}`, self_ref: String(bot.id) })
      // warnings "privacy_mode" is not an error: in groups the bot then sees mentions, replies and commands only,
      // which is exactly "when mentioned". Settings explains it; nothing to do here.
      void warnings
      if (!this.bots.accountIds().includes(account)) await this.openAccount(acc)
      return { ok: true, value: undefined }
    } catch (err) {
      return this.loginFailed(account, err)
    }
  }

  private loginFailed(account: string, err: unknown): ConnectorResult<void> {
    const e = asTg(err)
    this.emit({ type: "login", account, step: "failed", error: e.message })
    return fail(codeFor(e.code), e.message, e.retryAfterSec)
  }

  async listChats(account: string): Promise<ConnectorResult<ChatInfo[]>> {
    try {
      return {
        ok: true,
        value: this.bots.knownChats(account)
          .filter((c) => c.botStatus !== "left" && c.botStatus !== "kicked")
          .map((c) => ({ chat_ref: c.roomKey, name: c.title, kind: c.chatType === "private" || c.chatType === "business" ? "direct" : "group", people_count: null, last_activity: c.lastSeen })),
      }
    } catch (err) {
      return failFrom(err)
    }
  }

  async send(req: ConnectorSend): Promise<ConnectorResult<{ ext_id: string; at: string; ext_ids?: string[] }>> {
    try {
      let chat = req.chat
      // A reply in a whole-group room to a message that came from a forum topic goes back into that topic.
      if (req.thread && /^\d+$/.test(req.thread)) {
        const r = decodeRoomKey(chat)
        if (!r.businessConnectionId && !r.threadId) chat = encodeRoomKey({ chatId: r.chatId, threadId: Number(req.thread) })
      }
      const files = req.files ?? []
      for (const f of files) {
        let size = 0
        try { size = (await Bun.file(f.path).size) } catch { /* the send reports it */ }
        if (size > UPLOAD_MAX) return fail("too_large", `${f.name} is larger than Telegram's 50 MB limit for bots.`)
      }
      const r = await this.bots.send(req.account, {
        roomKey: chat,
        text: req.text,
        replyTo: req.reply_to,
        filesWithKind: files.map((f) => ({ path: f.path, kind: f.kind, name: f.name })),
      })
      const at = new Date().toISOString()
      return { ok: true, value: { ext_id: r.messageIds[0]!, at, ...(r.messageIds.length > 1 ? { ext_ids: r.messageIds } : {}) } }
    } catch (err) {
      return failFrom(err)
    }
  }

  async edit(account: string, chat: string, ext_id: string, text: string): Promise<ConnectorResult<{ at: string }>> {
    try {
      await this.bots.edit(account, { roomKey: chat, messageId: ext_id, text })
      return { ok: true, value: { at: new Date().toISOString() } }
    } catch (err) { return failFrom(err) }
  }

  async delete(account: string, chat: string, ext_id: string): Promise<ConnectorResult<{ at: string }>> {
    try {
      await this.bots.delete(account, { roomKey: chat, messageIds: [ext_id] })
      return { ok: true, value: { at: new Date().toISOString() } }
    } catch (err) { return failFrom(err) }
  }

  async react(account: string, chat: string, ext_id: string, emoji: string): Promise<ConnectorResult<void>> {
    try {
      await this.bots.react(account, { roomKey: chat, messageId: ext_id, ...(emoji ? { emoji } : {}) })
      return { ok: true, value: undefined }
    } catch (err) { return failFrom(err) }
  }

  async fetchFile(account: string, ref: string): Promise<ConnectorResult<{ path: string; mime?: string; name?: string }>> {
    const acc = this.accounts.get(account)
    if (!acc) return fail("not_found", "This Telegram account isn't open.")
    try {
      const d = await this.bots.download(account, ref, {}, join(acc.data_dir, "downloads"))
      return { ok: true, value: { path: d.path } }
    } catch (err) { return failFrom(err) }
  }

  // ── events ──────────────────────────────────────────────────────────────────

  private emit(ev: ConnectorEvent) {
    for (const h of this.handlers) { try { h(ev) } catch { /* a listener never breaks the connector */ } }
  }

  private emitStatus(account: string, status: AccountStatus, detail?: string) {
    if (this.lastStatus.get(account) === status && status === "connected") return
    this.lastStatus.set(account, status)
    this.emit({ type: "status", account, status, ...(detail ? { detail } : {}) })
  }

  private status(account: string, s: PollerState) {
    switch (s.state) {
      case "starting": return
      case "polling": return this.emitStatus(account, "connected")
      case "conflict": return this.emitStatus(account, "reconnecting", "Another program is reading this bot's messages (Telegram 409). Stop it, or use a separate bot for Channels.")
      case "backoff": return this.emitStatus(account, "reconnecting", s.detail)
      case "unauthorized": return this.emitStatus(account, "logged_out", "Telegram no longer accepts this bot's token. It was probably revoked in BotFather; paste the new one.")
      case "stopped": return
    }
  }

  private translate(account: string, ev: TgEvent) {
    switch (ev.type) {
      case "message":
        if (ev.edited) {
          this.emit({ type: "edited", account, chat: ev.roomKey, ext_id: ev.messageId, text: ev.text, at: ev.ts, by_self: !!ev.fromOwner })
          return
        }
        this.emit({ type: "message", account, chat: { ref: ev.roomKey, name: roomName(ev), kind: ev.chatType === "private" ? "direct" : "group" }, message: toInbound(ev) })
        return
      case "deleted":
        for (const id of ev.messageIds) this.emit({ type: "deleted", account, chat: ev.roomKey, ext_id: id, at: new Date().toISOString(), by_self: false })
        return
      case "reaction": {
        const sender = { ref: ev.by?.id ?? "", name: ev.by?.name ?? "", is_self: false }
        if (ev.added.length === 0 && ev.removed.length > 0) this.emit({ type: "reaction", account, chat: ev.roomKey, ext_id: ev.messageId, emoji: "", sender, at: ev.ts })
        for (const emoji of ev.added) this.emit({ type: "reaction", account, chat: ev.roomKey, ext_id: ev.messageId, emoji, sender, at: ev.ts })
        return
      }
      case "migrated":
        // A group became a supergroup: its id changed, so the room's chat_ref must follow.
        this.emit({ type: "chat_moved", account, from: ev.fromRoomKey, to: ev.toRoomKey })
        this.saveChats(account)
        return
      case "membership":
        if (ev.status === "left" || ev.status === "kicked") {
          this.emit({ type: "chat_left", account, chat: ev.roomKey, reason: ev.status === "kicked" ? `${ev.by.name || "Someone"} removed the bot from ${ev.chatTitle}.` : `The bot left ${ev.chatTitle}.` })
        }
        this.saveChats(account)
        return
      case "business_connection":
        if (!ev.enabled) {
          // The owner disconnected the bot in Telegram Business: every chat of that connection is gone.
          for (const c of this.bots.knownChats(account)) {
            if (c.room.businessConnectionId === ev.connectionId) this.emit({ type: "chat_left", account, chat: c.roomKey, reason: "Telegram Business was disconnected from this bot." })
          }
        }
        this.saveChats(account)
        return
    }
  }

  // ── known chats (the Bot API cannot list a bot's chats, so we remember the ones it has seen) ──────────────

  private chatsFile(acc: ConnectorAccount) { return join(acc.data_dir, "chats.json") }

  private loadChats(acc: ConnectorAccount): TgKnownChat[] {
    try {
      const v = JSON.parse(readFileSync(this.chatsFile(acc), "utf8"))
      return Array.isArray(v) ? v : []
    } catch { return [] }
  }

  private saveChats(account: string) {
    const acc = this.accounts.get(account)
    if (!acc) return
    try {
      pfiles.mkdirPrivate(acc.data_dir)
      const f = this.chatsFile(acc)
      // Only what the room picker shows: ids, titles, kind, membership, last activity. Never message content.
      const chats = this.bots.knownChats(account).map(({ roomKey, room, title, chatType, botStatus, lastSeen, businessOwnerId }) => ({ roomKey, room, title, chatType, botStatus, lastSeen, ...(businessOwnerId ? { businessOwnerId } : {}) }))
      pfiles.writePrivate(`${f}.tmp`, JSON.stringify(chats))
      renameSync(`${f}.tmp`, f)
    } catch { /* best effort; the picker refills as messages arrive */ }
  }
}

function roomName(ev: TgMessageEvent): string {
  return ev.room.threadId ? `${ev.chatTitle} › ${ev.room.threadId}` : ev.chatTitle
}

const KIND: Record<TgAttachmentKind, FileKind> = {
  photo: "photo", document: "document", voice: "voice", audio: "audio", video: "video", video_note: "video", sticker: "sticker", animation: "video",
}

export function toInbound(ev: TgMessageEvent) {
  return {
    ext_id: ev.messageId,
    at: ev.ts,
    sender: {
      ref: ev.senderChat ? `chat:${ev.senderChat.id}` : ev.sender.id,
      name: ev.senderChat ? ev.senderChat.title : ev.sender.name,
      is_self: !!ev.fromOwner,
      ...(ev.sender.isBot && !ev.senderChat ? { is_bot: true } : {}),
      // The platform's human id, shown to the Agent next to the name; without a username the core shows the user id.
      ...(!ev.senderChat && ev.sender.username ? { handle: `@${ev.sender.username}` } : {}),
    },
    text: ev.text,
    mentions: ev.mentions,
    reply_to: ev.replyTo ? { ext_id: ev.replyTo.messageId, sender_is_self: ev.repliesToAccount } : null,
    thread: ev.room.threadId ? String(ev.room.threadId) : null,
    files: ev.attachments.map((a) => ({ ref: a.ref, kind: KIND[a.kind], ...(a.name ? { name: a.name } : {}), ...(a.mime ? { mime: a.mime } : {}), ...(typeof a.size === "number" ? { size: a.size } : {}) })),
  }
}

function asTg(err: unknown): TgConnectorError {
  return err instanceof TgConnectorError ? err : new TgConnectorError("failed", String((err as any)?.message ?? err))
}

function codeFor(c: TgConnectorErrorCode): ConnectorErrorCode {
  switch (c) {
    case "not_supported": return "unsupported"
    case "too_old": case "window_closed": return "window_closed"
    case "rate_limited": return "rate_limited"
    case "unauthorized": return "logged_out"
    case "not_found": case "unknown_account": return "not_found"
    default: return "service_error"
  }
}

function fail(code: ConnectorErrorCode, message: string, retry_after_sec?: number): { ok: false; code: ConnectorErrorCode; message: string; retry_after_sec?: number } {
  return { ok: false, code, message, ...(retry_after_sec !== undefined ? { retry_after_sec } : {}) }
}

function failFrom(err: unknown) {
  const e = asTg(err)
  return fail(codeFor(e.code), e.message, e.retryAfterSec)
}


/** The add-account step for Telegram, for GET /channels services. */
export const TELEGRAM_SERVICE_INFO: ServiceInfo = {
  service: "telegram",
  how: "bot",
  available: true,
  why_not: null,
  connect: "secrets",
  fields: [{ key: "token", label: "Bot token from BotFather", secret: true, placeholder: "123456789:AA…" }],
  risk: "Use a bot made for Channels. The bot supermux's Telegram remote control uses can't be connected here too.",
}

/** The factory Channels core calls at boot. `remoteControlToken` reads the frozen remote control's token live. */
export function createTelegramConnector(opts: TelegramConnectorOptions = {}): TelegramConnector {
  return new TelegramConnector(opts)
}

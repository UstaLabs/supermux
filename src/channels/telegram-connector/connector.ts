// src/channels/telegram-connector/connector.ts
//
// The Channels Telegram connector (#187): several bot accounts, one long-poller per token, rooms = chats, forum
// topics and Telegram Business chats. Like every connector it knows nothing about Agents or rooms' rules: it reads,
// sends, edits, deletes and reacts for its accounts and reports each message's native mention/reply data. The
// router decides what any of it means.
//
// It never touches the frozen remote-control channel (../telegram). A token whose bot the remote control polls is
// refused, because two getUpdates pollers on one bot make Telegram answer 409 to both.
import { mkdirSync, writeFileSync } from "fs"
import { extname, join } from "path"
import { randomBytes } from "crypto"
import { TgApi, TgApiError, TG_CAPTION_LIMIT, TG_TEXT_LIMIT, redact, type TgBotInfo, type TgInputFile, type TgUpdate } from "./api"
import { decodeRoomKey, encodeRoomKey, parseMessageId, type TgRoomRef } from "./address"
import { ALLOWED_UPDATES, normalizeUpdate, type TgChatType, type TgEvent } from "./normalize"
import { TgPoller, type PollerState } from "./poller"

export type TgConnectorErrorCode =
  | "invalid_token"        // not shaped like a BotFather token
  | "unauthorized"         // Telegram says the token is wrong or revoked
  | "remote_control_token" // the remote control already polls this bot
  | "already_connected"    // another Channels account already has this bot
  | "webhook_active"       // the bot has a webhook; getUpdates would 409 until it is removed
  | "unknown_account"
  | "bad_room"
  | "not_supported"        // the service cannot do this here (e.g. react in a Business chat)
  | "too_old"              // delete after 48 h, edit of a Business message after 48 h
  | "window_closed"        // Business: more than 24 h since the person's last message
  | "forbidden"            // the bot was removed from the chat, blocked, or lacks the right
  | "not_found"
  | "rate_limited"
  | "network"
  | "failed"

export class TgConnectorError extends Error {
  constructor(readonly code: TgConnectorErrorCode, message: string, readonly retryAfterSec?: number) {
    super(message)
    this.name = "TgConnectorError"
  }
}

export interface TgAccountConfig {
  /** The Channels account id (Core's row id). */
  accountId: string
  token: string
}

export interface TgAccountStatus {
  accountId: string
  bot?: { id: string; username: string; name: string; canReadAllGroupMessages: boolean; canConnectToBusiness: boolean }
  poller: PollerState
}

export interface TgKnownChat {
  roomKey: string
  room: TgRoomRef
  title: string
  chatType: TgChatType | "business"
  /** The bot's membership as last seen (my_chat_member), or "member" when only messages were seen. */
  botStatus: string
  lastSeen: string
  /** Business only: the owner (the user who connected the bot). */
  businessOwnerId?: string
}

export interface TgEventEnvelope {
  accountId: string
  updateId: number
  event: TgEvent
}

export interface TgSendInput {
  roomKey: string
  text?: string
  /** Reply to this message id in the same room. */
  replyTo?: string
  /** Local paths or http(s) URLs. The first file carries the text as its caption when it fits. */
  files?: string[]
  /** Files whose kind the caller already knows (the broker's FileKind); the kind picks the Bot API method. */
  filesWithKind?: Array<{ path: string; kind: string; name?: string }>
  format?: "text" | "markdownv2" | "html"
  silent?: boolean
}

export interface TgCapabilities {
  edit: { supported: boolean; windowSec?: number }
  delete: { supported: boolean; windowSec?: number }
  react: { supported: boolean }
  media: boolean
  /** Business: the bot may answer only within this long after the person's last message. */
  replyWindowSec?: number
  textLimit: number
  captionLimit: number
}

export interface TgConnectorOptions {
  apiRoot?: string
  fetch?: typeof fetch
  /** The remote control's current token (frozen channel), read each time so a later change is seen. */
  remoteControlToken?: () => string | undefined
  /** Where downloaded files land (the connector's own staging; the caller moves them into the file store). */
  downloadDir?: string
  poll?: { timeoutSec?: number; backoffBaseMs?: number; backoffMaxMs?: number; conflictBackoffMs?: number; conflictBackoffMaxMs?: number }
  log?: { info(msg: string, f?: Record<string, unknown>): void; warn(msg: string, f?: Record<string, unknown>): void; error(msg: string, f?: Record<string, unknown>): void }
}

const H48 = 48 * 3600

interface Account {
  cfg: TgAccountConfig
  api: TgApi
  bot: TgBotInfo & { username: string }
  poller: TgPoller
  chats: Map<string, TgKnownChat>
  /** business connection id → owner user id */
  businessOwners: Map<string, string>
  businessRights: Map<string, { enabled: boolean; canReply: boolean; canDeleteSent: boolean }>
}

export class TelegramBots {
  readonly service = "telegram"
  private readonly accounts = new Map<string, Account>()
  private eventHandlers: Array<(e: TgEventEnvelope) => void | Promise<void>> = []
  private stateHandlers: Array<(accountId: string, s: PollerState) => void> = []
  private readonly pending = new Set<string>() // bot ids being added, so two concurrent adds of one bot can't both pass

  constructor(private readonly o: TgConnectorOptions = {}) {}

  onEvent(h: (e: TgEventEnvelope) => void | Promise<void>): void { this.eventHandlers.push(h) }
  onState(h: (accountId: string, s: PollerState) => void): void { this.stateHandlers.push(h) }

  private newApi(token: string): TgApi { return new TgApi({ token, apiRoot: this.o.apiRoot, fetch: this.o.fetch }) }

  /**
   * Check a pasted token before an account is saved: its shape, that Telegram accepts it, that neither the remote
   * control nor another Channels account polls this bot, and that no webhook holds it. Nothing is started.
   */
  async validateToken(token: string, opts: { exceptAccountId?: string } = {}): Promise<{ bot: TgBotInfo & { username: string }; warnings: string[] }> {
    const t = token.trim()
    const botId = TgApi.botIdOf(t)
    if (!botId) throw new TgConnectorError("invalid_token", "That doesn't look like a bot token from BotFather (it reads like 123456789:ABC…).")
    const rc = this.o.remoteControlToken?.()?.trim()
    if (rc && TgApi.botIdOf(rc) === botId) {
      throw new TgConnectorError("remote_control_token", "This bot is the one supermux's Telegram remote control uses. Two programs can't read one bot, so create a separate bot in BotFather for Channels.")
    }
    for (const a of this.accounts.values()) {
      if (a.cfg.accountId !== opts.exceptAccountId && String(a.bot.id) === botId) {
        throw new TgConnectorError("already_connected", `This bot (@${a.bot.username}) is already connected.`)
      }
    }
    const api = this.newApi(t)
    let bot: TgBotInfo
    try {
      bot = await api.getMe()
    } catch (err) {
      throw this.mapError(err, t)
    }
    if (!bot.username) throw new TgConnectorError("invalid_token", "Telegram returned a bot without a username.")
    let hook: { url: string } | undefined
    try { hook = await api.getWebhookInfo() } catch (err) { throw this.mapError(err, t) }
    if (hook?.url) {
      throw new TgConnectorError("webhook_active", `@${bot.username} delivers its messages to a webhook set by another program. Remove that webhook (or use another bot) before connecting it here.`)
    }
    const warnings: string[] = []
    if (!bot.can_read_all_group_messages) warnings.push("privacy_mode") // in groups it sees only mentions, replies and commands unless it is an admin
    return { bot: bot as TgBotInfo & { username: string }, warnings }
  }

  /** Validate, then start polling. Throws TgConnectorError; on success the account is live. */
  async addAccount(cfg: TgAccountConfig, known: TgKnownChat[] = []): Promise<TgAccountStatus> {
    if (this.accounts.has(cfg.accountId)) throw new TgConnectorError("already_connected", "This account is already running.")
    const botId = TgApi.botIdOf(cfg.token)
    if (botId && this.pending.has(botId)) throw new TgConnectorError("already_connected", "This bot is being connected already.")
    if (botId) this.pending.add(botId)
    try {
      const { bot } = await this.validateToken(cfg.token)
      const api = this.newApi(cfg.token.trim())
      const acc: Account = {
        cfg: { ...cfg, token: cfg.token.trim() },
        api,
        bot,
        chats: new Map(known.map((c) => [c.roomKey, c])),
        businessOwners: new Map(known.filter((c) => c.businessOwnerId && c.room.businessConnectionId).map((c) => [c.room.businessConnectionId!, c.businessOwnerId!])),
        businessRights: new Map(),
        poller: undefined as unknown as TgPoller,
      }
      acc.poller = new TgPoller({
        api,
        allowedUpdates: ALLOWED_UPDATES,
        ...this.o.poll,
        onUpdate: (u) => this.handleUpdate(acc, u),
        onState: (s) => {
          if (s.state === "conflict") this.o.log?.warn("telegram_connector_conflict", { account: cfg.accountId, bot: bot.username, retryInMs: s.retryInMs })
          if (s.state === "unauthorized") this.o.log?.error("telegram_connector_unauthorized", { account: cfg.accountId, bot: bot.username })
          for (const h of this.stateHandlers) { try { h(cfg.accountId, s) } catch { /* listeners never break polling */ } }
        },
        onError: (err, u) => this.o.log?.error("telegram_connector_update_failed", { account: cfg.accountId, update: u?.update_id, err: redact(String((err as any)?.message ?? err), acc.cfg.token) }),
      })
      this.accounts.set(cfg.accountId, acc)
      acc.poller.start()
      return this.status(cfg.accountId)
    } finally {
      if (botId) this.pending.delete(botId)
    }
  }

  async removeAccount(accountId: string): Promise<void> {
    const acc = this.accounts.get(accountId)
    if (!acc) return
    this.accounts.delete(accountId)
    await acc.poller.stop()
  }

  async stop(): Promise<void> {
    await Promise.all([...this.accounts.keys()].map((id) => this.removeAccount(id)))
  }

  accountIds(): string[] { return [...this.accounts.keys()] }

  status(accountId: string): TgAccountStatus {
    const acc = this.must(accountId)
    return {
      accountId,
      bot: {
        id: String(acc.bot.id),
        username: acc.bot.username,
        name: acc.bot.first_name,
        canReadAllGroupMessages: !!acc.bot.can_read_all_group_messages,
        canConnectToBusiness: !!acc.bot.can_connect_to_business,
      },
      poller: acc.poller.state,
    }
  }

  /** The chats this bot has been seen in, for the room picker (the Bot API has no "list my chats"). */
  knownChats(accountId: string): TgKnownChat[] {
    return [...this.must(accountId).chats.values()].sort((a, b) => b.lastSeen.localeCompare(a.lastSeen))
  }

  capabilities(accountId: string, roomKey: string): TgCapabilities {
    const acc = this.must(accountId)
    const room = this.room(roomKey)
    if (room.businessConnectionId) {
      const rights = acc.businessRights.get(room.businessConnectionId)
      return {
        // The 48 h edit limit applies only to business messages NOT sent by the bot; its own have none. Editing (like
        // sending) needs can_reply, which also only works in chats with an incoming message in the last 24 h.
        edit: { supported: rights?.canReply !== false },
        delete: { supported: !!rights?.canDeleteSent, windowSec: H48 },
        react: { supported: false },
        media: true,
        replyWindowSec: 24 * 3600,
        textLimit: TG_TEXT_LIMIT,
        captionLimit: TG_CAPTION_LIMIT,
      }
    }
    return {
      edit: { supported: true }, // a bot's own messages have no edit window
      delete: { supported: true, windowSec: H48 },
      react: { supported: true },
      media: true,
      textLimit: TG_TEXT_LIMIT,
      captionLimit: TG_CAPTION_LIMIT,
    }
  }

  // ── outbound ────────────────────────────────────────────────────────────────

  /** Send text and/or files. Long text is split at Telegram's limit; every sent message id is returned in order. */
  async send(accountId: string, input: TgSendInput): Promise<{ messageIds: string[] }> {
    const acc = this.must(accountId)
    const room = this.room(input.roomKey)
    const text = input.text ?? ""
    const files: Array<{ path: string; kind?: string }> = [...(input.files ?? []).map((path) => ({ path })), ...(input.filesWithKind ?? [])]
    if (!text.trim() && files.length === 0) throw new TgConnectorError("failed", "Nothing to send.")
    const ids: string[] = []
    const base = this.baseParams(room, input)
    let replyTo = input.replyTo ? parseMessageId(input.replyTo) : undefined
    const replyParams = () => (replyTo !== undefined ? { reply_parameters: { message_id: replyTo, allow_sending_without_reply: true } } : {})
    const pick = (f: { path: string; kind?: string }) => (f.kind ? methodForKind(f.kind, f.path) : methodFor(f.path))
    // A sticker takes no caption, and a caption has its own (smaller) limit: then the text goes first, on its own.
    const captionFits = text.length <= TG_CAPTION_LIMIT && (files.length === 0 || pick(files[0]!).method !== "sendSticker")
    if (files.length && !captionFits && text.trim()) {
      for (const chunk of splitText(text, TG_TEXT_LIMIT)) {
        ids.push(await this.sendOne(acc, room, "sendMessage", { ...base, text: chunk, ...replyParams() }))
        replyTo = undefined
      }
    }
    for (let i = 0; i < files.length; i++) {
      const { path } = files[i]!
      const { method, field } = pick(files[i]!)
      const caption = i === 0 && captionFits && text ? { caption: text } : {}
      const file: TgInputFile = /^https?:\/\//.test(path) ? { url: path } : { path }
      ids.push(await this.sendOne(acc, room, method, { ...base, ...caption, ...replyParams() }, { [field]: file }))
      replyTo = undefined
    }
    if (!files.length) {
      for (const chunk of splitText(text, TG_TEXT_LIMIT)) {
        ids.push(await this.sendOne(acc, room, "sendMessage", { ...base, text: chunk, ...replyParams() }))
        replyTo = undefined
      }
    }
    return { messageIds: ids }
  }

  async edit(accountId: string, input: { roomKey: string; messageId: string; text: string; format?: TgSendInput["format"] }): Promise<void> {
    const acc = this.must(accountId)
    const room = this.room(input.roomKey)
    const params = {
      chat_id: room.chatId,
      message_id: parseMessageId(input.messageId),
      ...(room.businessConnectionId ? { business_connection_id: room.businessConnectionId } : {}),
      ...parseMode(input.format),
    }
    try {
      await this.call(acc, room, "editMessageText", { ...params, text: input.text })
    } catch (err) {
      // A message with a photo or file has a caption, not text.
      if (err instanceof TgConnectorError && /no text in the message/i.test(err.message)) {
        await this.call(acc, room, "editMessageCaption", { ...params, caption: input.text })
        return
      }
      throw err
    }
  }

  async delete(accountId: string, input: { roomKey: string; messageIds: string[] }): Promise<void> {
    const acc = this.must(accountId)
    const room = this.room(input.roomKey)
    const ids = input.messageIds.map(parseMessageId)
    if (!ids.length) return
    if (room.businessConnectionId) {
      await this.call(acc, room, "deleteBusinessMessages", { business_connection_id: room.businessConnectionId, message_ids: ids })
      return
    }
    if (ids.length === 1) await this.call(acc, room, "deleteMessage", { chat_id: room.chatId, message_id: ids[0] })
    else await this.call(acc, room, "deleteMessages", { chat_id: room.chatId, message_ids: ids })
  }

  /** Set the bot's reaction on a message; `emoji` undefined removes it. */
  async react(accountId: string, input: { roomKey: string; messageId: string; emoji?: string }): Promise<void> {
    const acc = this.must(accountId)
    const room = this.room(input.roomKey)
    if (room.businessConnectionId) throw new TgConnectorError("not_supported", "Bots can't react in Telegram Business chats.")
    await this.call(acc, room, "setMessageReaction", {
      chat_id: room.chatId,
      message_id: parseMessageId(input.messageId),
      reaction: input.emoji ? [{ type: "emoji", emoji: input.emoji }] : [],
    })
  }

  /**
   * Fetch an attachment the router decided to keep (nothing is downloaded for messages outside a room). Returns a
   * private local file the caller moves into the file store.
   */
  async download(accountId: string, ref: string, hint: { name?: string } = {}, intoDir?: string): Promise<{ path: string; size: number }> {
    const acc = this.must(accountId)
    const dir = intoDir ?? this.o.downloadDir
    if (!dir) throw new TgConnectorError("failed", "The connector has no download folder.")
    try {
      const meta = await acc.api.getFile(ref)
      if (!meta.file_path) throw new TgConnectorError("not_found", "Telegram has no file for this attachment (bots can fetch files up to 20 MB).")
      const bytes = await acc.api.downloadFile(meta.file_path)
      mkdirSync(dir, { recursive: true, mode: 0o700 })
      const ext = extname(hint.name ?? meta.file_path) || ""
      const path = join(dir, `${Date.now()}-${randomBytes(6).toString("hex")}${ext}`)
      writeFileSync(path, bytes, { mode: 0o600 })
      return { path, size: bytes.length }
    } catch (err) {
      throw this.mapError(err, acc.cfg.token, "download")
    }
  }

  // ── internals ───────────────────────────────────────────────────────────────

  private must(accountId: string): Account {
    const a = this.accounts.get(accountId)
    if (!a) throw new TgConnectorError("unknown_account", `No running Telegram account ${accountId}.`)
    return a
  }

  private room(key: string): TgRoomRef {
    try { return decodeRoomKey(key) } catch (err: any) { throw new TgConnectorError("bad_room", err.message) }
  }

  private baseParams(room: TgRoomRef, input: TgSendInput): Record<string, unknown> {
    return {
      chat_id: room.chatId,
      ...(room.threadId ? { message_thread_id: room.threadId } : {}),
      ...(room.businessConnectionId ? { business_connection_id: room.businessConnectionId } : {}),
      ...(input.silent ? { disable_notification: true } : {}),
      ...parseMode(input.format),
    }
  }

  private async sendOne(acc: Account, room: TgRoomRef, method: string, params: Record<string, unknown>, files?: Record<string, TgInputFile>): Promise<string> {
    const sent = await this.call<{ message_id: number }>(acc, room, method, params, files)
    return String(sent.message_id)
  }

  /**
   * One API call with the two retries Telegram asks for: a short 429 (retry_after) and a group that became a
   * supergroup (migrate_to_chat_id: the room moves, and the call is repeated on the new chat once).
   */
  private async call<T = any>(acc: Account, room: TgRoomRef, method: string, params: Record<string, unknown>, files?: Record<string, TgInputFile>): Promise<T> {
    let p = params
    for (let attempt = 0; ; attempt++) {
      try {
        return await acc.api.call<T>(method, p, { files })
      } catch (err) {
        if (err instanceof TgApiError && err.code === 429 && err.retryAfter !== undefined && err.retryAfter <= 30 && attempt < 2) {
          await new Promise((r) => setTimeout(r, err.retryAfter! * 1000))
          continue
        }
        if (err instanceof TgApiError && err.migrateToChatId && attempt === 0 && p.chat_id !== undefined) {
          const to = String(err.migrateToChatId)
          await this.emitMigration(acc, room.chatId, to, -1)
          p = { ...p, chat_id: to }
          continue
        }
        if (err instanceof TgApiError && err.code === 400 && /message is not modified/i.test(err.description)) return true as T
        throw this.mapError(err, acc.cfg.token, method)
      }
    }
  }

  private mapError(err: unknown, token: string, method?: string): TgConnectorError {
    if (err instanceof TgConnectorError) return err
    if (!(err instanceof TgApiError)) return new TgConnectorError("failed", redact(String((err as any)?.message ?? err), token))
    const d = err.description
    if (err.code === 0) return new TgConnectorError("network", d)
    if (err.code === 401 || (err.code === 404 && method === undefined)) return new TgConnectorError("unauthorized", "Telegram didn't accept this token. It may have been revoked in BotFather.")
    if (err.code === 429) return new TgConnectorError("rate_limited", d, err.retryAfter)
    if (err.code === 403) return new TgConnectorError("forbidden", d)
    if (/can't be deleted|message to delete not found|MESSAGE_DELETE_FORBIDDEN/i.test(d) && method?.startsWith("delete")) {
      return new TgConnectorError(/not found/i.test(d) ? "not_found" : "too_old", d)
    }
    if (/can't be edited/i.test(d)) return new TgConnectorError("too_old", d)
    if (/BUSINESS_PEER_USAGE_MISSING|PEER_ID_INVALID.*business|business.*(24|period|expired)/i.test(d)) return new TgConnectorError("window_closed", d)
    if (/not found/i.test(d)) return new TgConnectorError("not_found", d)
    if (/not enough rights|have no rights|CHAT_WRITE_FORBIDDEN|BOT_.*FORBIDDEN/i.test(d)) return new TgConnectorError("forbidden", d)
    return new TgConnectorError("failed", d)
  }

  private async emit(acc: Account, updateId: number, event: TgEvent): Promise<void> {
    for (const h of this.eventHandlers) {
      try { await h({ accountId: acc.cfg.accountId, updateId, event }) } catch (err: any) {
        this.o.log?.error("telegram_connector_handler_threw", { account: acc.cfg.accountId, err: String(err?.message ?? err) })
      }
    }
  }

  private async emitMigration(acc: Account, from: string, to: string, updateId: number): Promise<void> {
    const fromKey = encodeRoomKey({ chatId: from })
    const toKey = encodeRoomKey({ chatId: to })
    const known = acc.chats.get(fromKey)
    if (known) {
      acc.chats.delete(fromKey)
      acc.chats.set(toKey, { ...known, roomKey: toKey, room: { chatId: to }, chatType: "supergroup" })
    }
    await this.emit(acc, updateId, { type: "migrated", fromRoomKey: fromKey, toRoomKey: toKey, toChatId: to })
  }

  private remember(acc: Account, c: Omit<TgKnownChat, "lastSeen"> & { lastSeen: string }) {
    const prev = acc.chats.get(c.roomKey)
    acc.chats.set(c.roomKey, { ...prev, ...c })
  }

  private async handleUpdate(acc: Account, u: TgUpdate): Promise<void> {
    const events = normalizeUpdate(u, { id: acc.bot.id, username: acc.bot.username }, acc.businessOwners)
    for (const ev of events) {
      switch (ev.type) {
        case "message": {
          const biz = ev.room.businessConnectionId
          const chatType = biz ? "business" : ev.chatType
          const title = ev.room.threadId ? `${ev.chatTitle} › topic ${ev.room.threadId}` : ev.chatTitle
          // Remember the chat (and, for a topic, the parent chat) so the room picker can offer it.
          this.remember(acc, { roomKey: ev.roomKey, room: ev.room, title, chatType, botStatus: acc.chats.get(ev.roomKey)?.botStatus ?? "member", lastSeen: ev.ts, ...(biz ? { businessOwnerId: acc.businessOwners.get(biz) } : {}) })
          if (ev.room.threadId) {
            const parent = encodeRoomKey({ chatId: ev.room.chatId })
            if (!acc.chats.has(parent)) this.remember(acc, { roomKey: parent, room: { chatId: ev.room.chatId }, title: ev.chatTitle, chatType: ev.chatType, botStatus: "member", lastSeen: ev.ts })
          }
          await this.emit(acc, u.update_id, ev)
          break
        }
        case "membership":
          this.remember(acc, { roomKey: ev.roomKey, room: ev.room, title: ev.chatTitle, chatType: ev.chatType, botStatus: ev.status, lastSeen: ev.ts })
          await this.emit(acc, u.update_id, ev)
          break
        case "migrated":
          await this.emitMigration(acc, decodeRoomKey(ev.fromRoomKey).chatId, ev.toChatId, u.update_id)
          break
        case "business_connection":
          if (ev.enabled) acc.businessOwners.set(ev.connectionId, ev.owner.id)
          acc.businessRights.set(ev.connectionId, { enabled: ev.enabled, canReply: ev.canReply, canDeleteSent: ev.canDeleteSent })
          await this.emit(acc, u.update_id, ev)
          break
        default:
          await this.emit(acc, u.update_id, ev)
      }
    }
  }
}

function parseMode(format?: TgSendInput["format"]): Record<string, string> {
  return format === "markdownv2" ? { parse_mode: "MarkdownV2" } : format === "html" ? { parse_mode: "HTML" } : {}
}

const IMAGE_EXT = new Set([".png", ".jpg", ".jpeg", ".webp"])
const VOICE_EXT = new Set([".ogg", ".opus", ".oga"])
const AUDIO_EXT = new Set([".mp3", ".m4a", ".flac", ".wav"])
const VIDEO_EXT = new Set([".mp4", ".mov", ".m4v", ".webm", ".mkv"])

export function methodFor(path: string): { method: string; field: string } {
  const ext = extname(path.split("?")[0]!).toLowerCase()
  if (IMAGE_EXT.has(ext)) return { method: "sendPhoto", field: "photo" }
  if (ext === ".gif") return { method: "sendAnimation", field: "animation" }
  if (VOICE_EXT.has(ext)) return { method: "sendVoice", field: "voice" }
  if (AUDIO_EXT.has(ext)) return { method: "sendAudio", field: "audio" }
  if (VIDEO_EXT.has(ext)) return { method: "sendVideo", field: "video" }
  return { method: "sendDocument", field: "document" }
}

export function methodForKind(kind: string, path: string): { method: string; field: string } {
  switch (kind) {
    case "photo": return extname(path).toLowerCase() === ".gif" ? { method: "sendAnimation", field: "animation" } : { method: "sendPhoto", field: "photo" }
    case "voice": return { method: "sendVoice", field: "voice" }
    case "audio": return { method: "sendAudio", field: "audio" }
    case "video": return { method: "sendVideo", field: "video" }
    case "sticker": return { method: "sendSticker", field: "sticker" }
    default: return { method: "sendDocument", field: "document" }
  }
}

/** Split text at a limit, preferring a paragraph, then a line, then a space; never inside a surrogate pair. */
export function splitText(text: string, limit: number): string[] {
  const out: string[] = []
  let rest = text
  while (rest.length > limit) {
    let cut = rest.lastIndexOf("\n\n", limit)
    if (cut < limit / 2) cut = rest.lastIndexOf("\n", limit)
    if (cut < limit / 2) cut = rest.lastIndexOf(" ", limit)
    if (cut < limit / 2) {
      cut = limit
      const c = rest.charCodeAt(cut - 1)
      if (c >= 0xd800 && c <= 0xdbff) cut-- // don't split a surrogate pair
    }
    out.push(rest.slice(0, cut).trimEnd())
    rest = rest.slice(cut).replace(/^\s+/, "")
  }
  if (rest.length || out.length === 0) out.push(rest)
  return out.filter((s, i) => s.length > 0 || i === 0)
}

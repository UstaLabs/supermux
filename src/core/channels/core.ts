// #79 Channels — the core: connector registry, router, room rules enforcement, drafts, requests, wake batching and
// the broker-owned summary schedule. Connectors report; this decides. Ports keep it free of main.ts so it is tested
// on Loopback with fakes, and the broker wires the real wake chain, push, files and secrets.

import { basename, join } from "node:path"
import { statSync } from "node:fs"
import type { ChannelsFrame, ChannelsSnapshot, CreateAccountBody, CreateRoomBody, AccountPatch, MessagesResponse, OwnerSendBody, RoomCard, RoomCounts, RoomPatch, ServiceInfo } from "./api"
import type { Connector, ConnectorAccount, ConnectorCapabilities, ConnectorErrorCode, ConnectorEvent, InboundRoomMessage } from "./connector"
import { draftResultText, platformId, LOOKS_TEXT, MAY_TEXT, roomLsHuman, roomReadHuman, SERVICE_NAME, summaryText, wakeText, type RoomLsRow, type WakeRoomInfo } from "./format"
import { checkChangeWindow, decideSend, decideWake, defaultTriggerWord, isValidTime, makeHandle, nextSummaryAt, SendRateLimiter } from "./rules"
import { plusAlias } from "../../channels/email/address"
import { ChannelsStore, newId, senderRef, type AccountRow, type MessageRow, type RequestRow, type RoomRow } from "./store"
import {
  CONTEXT_BUFFER, DEFAULT_RETENTION_DAYS, DRAFT_TTL_MS, OWNER_USER, REQUEST_CODE_TTL_MS, defaultRoomRules,
  type Actor, type ChatInfo, type Draft, type FileKind, type RoomFile, type RoomMessage, type Service,
} from "./types"

export type CoreErrorCode =
  | "usage" | "ambiguous" | "not_found" | "read_only" | "window_closed" | "owner_only" | "not_an_agent" | "draft_closed"
  | "account_logged_out" | ConnectorErrorCode

export type OpResult<T = unknown> = { ok: true; value: T } | { ok: false; code: CoreErrorCode; error: string; hint?: string; retry_after_sec?: number }

/** Exit codes per the supermux CLI convention. */
export function exitCodeFor(code: CoreErrorCode): number {
  switch (code) {
    case "usage": case "ambiguous": return 2
    case "not_found": return 3
    case "read_only": case "window_closed": case "owner_only": case "not_an_agent": case "draft_closed": case "account_logged_out": return 4
    default: return 1
  }
}

const fail = <T = never>(code: CoreErrorCode, error: string, hint?: string): OpResult<T> => ({ ok: false, code, error, ...(hint ? { hint } : {}) })

export interface SessionInfo { id: string; name: string; isAgent: boolean }

export interface ChannelsPorts {
  sessions: { get(id: string): SessionInfo | null; agents(): SessionInfo[] }
  /** Wake the Agent with a turn shown in its own chat with a room card. `turn` resolves when that turn ends. */
  wake(agent: string, text: string, card: RoomCard): Promise<{ handed: boolean; turn?: Promise<unknown> }>
  /** A line in the Agent's chat that does not wake it (e.g. "sent in Ev 🏠 · you approved it"). */
  note(agent: string, text: string, card: RoomCard): void
  broadcast(frame: ChannelsFrame): void
  /** A "needs you" notification: drafts (Send/Drop), requests (Let in/Ignore), logged-out accounts (Re-link). */
  needsYou(n: { key: string; title: string; body: string; agent: string | null; actions: Array<{ id: string; label: string }>; open?: string }): void
  /** Withdraw a needs-you notification that no longer applies. */
  clearNeedsYou?(key: string): void
  secrets: { get(id: string): Promise<string | undefined>; put(id: string, v: string): Promise<void>; delete(id: string): Promise<void> }
  files: {
    /** Store a downloaded file in the broker's file store and return its id. */
    put(path: string, meta: { name?: string; mime?: string }): Promise<string>
    /** Local path of a file id (for outbound attachments), or null. */
    path(fileId: string): Promise<{ path: string; name: string; mime?: string } | null>
  }
  /** <STATE_DIR>/channels */
  dataDir: string
  /** v2: the public webhook URL for an account, or undefined when this broker has no public origin. */
  webhookUrl?(service: Service, account: string): string | undefined
  /** The owner's display name ("Ahmet"); "the owner" when unknown. */
  ownerName(): string
  log: { info(ev: string, f?: Record<string, unknown>): void; error(ev: string, f?: Record<string, unknown>): void }
}

export interface ChannelsCoreOpts {
  now?: () => Date
  /** Batch window for messages arriving close together in one room (ms). */
  batchMs?: number
}

/** Vault ids are [a-zA-Z0-9_-]: "<account>__<key>". */
const SECRET_PREFIX = (account: string, key: string) => `${account}__${key.replace(/[^a-zA-Z0-9_-]/g, "_")}`

export class ChannelsCore {
  readonly store: ChannelsStore
  private connectors = new Map<Service, Connector>()
  private limiter: SendRateLimiter
  private now: () => Date
  private batchMs: number
  /** Per room: messages waiting to be delivered as one wake. */
  private pending = new Map<string, { ids: string[]; timer: ReturnType<typeof setTimeout> | null }>()
  /** Per account+chat: texts in flight, so the service's echo of our own send is not stored twice. */
  private inFlight = new Map<string, string[]>()
  private ticker: ReturnType<typeof setInterval> | null = null
  private lastSweep = 0
  /** Serializes inbound processing so arrival order is storage order. */
  private inbound: Promise<void> = Promise.resolve()

  constructor(db: ConstructorParameters<typeof ChannelsStore>[0], private readonly ports: ChannelsPorts, opts: ChannelsCoreOpts = {}) {
    this.now = opts.now ?? (() => new Date())
    this.batchMs = opts.batchMs ?? 1500
    this.store = new ChannelsStore(db, this.now)
    this.limiter = new SendRateLimiter(() => this.now().getTime())
  }

  // ==== lifecycle ====================================================================================================

  register(connector: Connector): void {
    this.connectors.set(connector.service, connector)
    connector.on("event", (ev) => { this.inbound = this.inbound.then(() => this.onEvent(ev)).catch((err) => this.ports.log.error("channels_event_failed", { err: String(err?.stack ?? err) })) })
  }

  connector(service: Service): Connector | undefined { return this.connectors.get(service) }

  /** Open every stored account on its connector, redeliver undelivered wakes, start the schedule. */
  async start(opts: { tickMs?: number } = {}): Promise<void> {
    for (const c of this.connectors.values()) await c.start().catch((err) => this.ports.log.error("channels_connector_start_failed", { service: c.service, err: String(err) }))
    for (const a of this.store.accounts()) if (a.status !== "disabled") await this.openOnConnector(a)
    for (const ev of this.store.pendingEvents()) await this.deliverEvent(ev.id)
    if (opts.tickMs !== 0) { this.ticker = setInterval(() => { void this.tick() }, opts.tickMs ?? 30_000); this.ticker.unref?.() }
  }

  async stop(): Promise<void> {
    if (this.ticker) clearInterval(this.ticker)
    for (const p of this.pending.values()) if (p.timer) clearTimeout(p.timer)
    for (const c of this.connectors.values()) await c.stop().catch(() => {})
  }

  /** Waits for queued inbound processing (tests). */
  async idle(): Promise<void> { await this.inbound }

  private async connectorAccount(a: AccountRow): Promise<ConnectorAccount> {
    const keys = (a.config.secret_keys as string[] | undefined) ?? []
    const secrets: Record<string, string> = {}
    for (const k of keys) { const v = await this.ports.secrets.get(SECRET_PREFIX(a.id, k)); if (v !== undefined) secrets[k] = v }
    const { secret_keys: _s, ...config } = a.config
    const hook = this.ports.webhookUrl?.(a.service, a.id)
    return { id: a.id, how: a.how, config, secrets, data_dir: join(this.ports.dataDir, "accounts", a.id), room_chats: this.store.rooms({ account: a.id }).map((r) => r.chat_ref), ...(hook ? { webhook_url: hook } : {}) }
  }

  private async openOnConnector(a: AccountRow): Promise<void> {
    const c = this.connectors.get(a.service)
    if (!c) { this.ports.log.error("channels_no_connector", { account: a.id, service: a.service }); return }
    try { await c.openAccount(await this.connectorAccount(a)); await this.syncChats(a.id) } catch (err) {
      this.setStatus(a.id, "error", String((err as Error)?.message ?? err))
    }
  }

  /** Tells the connector which chats are rooms (email watches only those folders). */
  private async syncChats(account: string): Promise<void> {
    const a = this.store.account(account)
    const c = a ? this.connectors.get(a.service) : undefined
    if (!a || !c?.setChats || a.status === "disabled") return
    await c.setChats(account, this.store.rooms({ account }).map((r) => r.chat_ref)).catch((err) => this.ports.log.error("channels_set_chats_failed", { account, err: String(err) }))
  }

  /** The room for a chat; a Telegram forum topic with no room of its own falls back to its group's room. */
  private roomFor(account: string, chat: string): RoomRow | null {
    const r = this.store.roomByChat(account, chat)
    if (r) return r
    const i = chat.indexOf("/topic:")
    return i > 0 ? this.store.roomByChat(account, chat.slice(0, i)) : null
  }

  /** The reply window (WhatsApp Business, Telegram Business): open until the other side's last message + the window. */
  windowFor(r: RoomRow, convo: string | null): { open_until: string } | null {
    const a = this.store.account(r.account_id)
    const caps = a ? this.caps(a, convo ?? r.chat_ref) : null
    if (!caps?.reply_window_sec) return null
    const last = this.store.lastInbound(r.id, convo)
    const until = last ? new Date(new Date(last.at).getTime() + caps.reply_window_sec * 1000) : new Date(0)
    return { open_until: until.toISOString() }
  }

  private caps(a: AccountRow, chat?: string): ConnectorCapabilities | null { return this.connectors.get(a.service)?.capabilities(a.id, chat) ?? null }

  // ==== periodic work: summaries, draft expiry, request codes, retention =============================================

  async tick(): Promise<void> {
    const now = this.now()
    for (const d of this.store.expiredDrafts()) {
      if (!this.store.closeDraft(d.id, "expired", { kind: "system", why: "draft expired after 24 h" })) continue
      if (d.message_id) this.updateMessage(d.message_id, { state: "expired" })
      const closed = this.store.draft(d.id)!
      this.ports.broadcast({ type: "channels_draft", draft: closed })
      this.ports.clearNeedsYou?.(`draft:${d.id}`)
      this.tellAgentDraftResult(closed, "expired")
    }
    for (const q of this.store.requests("waiting")) {
      if (q.code_expires_at <= now.toISOString() && this.store.closeRequest(q.id, "expired", { kind: "system", why: "request code expired" })) {
        this.ports.broadcast({ type: "channels_request", request: this.publicRequest(this.store.request(q.id)!) })
        this.ports.clearNeedsYou?.(`request:${q.id}`)
      }
    }
    for (const r of this.store.rooms()) if (r.looks === "schedule") await this.maybeRunSummary(r, now)
    if (now.getTime() - this.lastSweep > 3600_000) {
      this.lastSweep = now.getTime()
      const n = this.store.sweepRetention()
      if (n) this.ports.log.info("channels_retention_swept", { messages: n })
    }
  }

  nextSummary(r: RoomRow): string | null {
    if (r.looks !== "schedule" || !r.summary_at.length) return null
    const last = this.store.lastRun(r.id)
    // Runs are due at their times; the next is the first time after the last run (or after now when none ran yet).
    const from = last ? new Date(last.due_at) : new Date(Math.max(new Date(r.updated_at).getTime(), new Date(r.joined_at).getTime()))
    return nextSummaryAt(r.summary_at, from)?.toISOString() ?? null
  }

  private async maybeRunSummary(r: RoomRow, now: Date): Promise<void> {
    const due = this.nextSummary(r)
    if (!due || due > now.toISOString()) return
    const last = this.store.lastRun(r.id)
    const queued = this.store.queuedForSummary(r.id)
    const run = this.store.createRun({ id: newId("sr"), room_id: r.id, agent: r.agent, due_at: due, from_at: last?.to_at ?? r.joined_at, to_at: now.toISOString(), message_count: queued.length })
    if (!queued.length) { this.store.closeRun(run.id, "quiet"); return }
    for (const m of queued) this.store.updateMessage(m.id, { summary_run: run.id })
    const evId = newId("ev")
    this.store.createEvent({ id: evId, room_id: r.id, agent: r.agent, kind: "summary", message_ids: queued.map((m) => m.id), payload: { run: run.id } })
    await this.deliverEvent(evId)
  }

  // ==== inbound ======================================================================================================

  private async onEvent(ev: ConnectorEvent): Promise<void> {
    switch (ev.type) {
      case "message": return this.onMessage(ev.account, ev.chat, ev.message)
      case "edited": {
        const m = this.findByExt(ev.account, ev.chat, ev.ext_id); if (!m || m.deleted) return
        if (m.text === ev.text) return
        this.updateMessage(m.id, { text: ev.text, edited: { at: ev.at, old_text: m.text, by: { kind: "connector", service: this.store.account(ev.account)!.service, account: ev.account } } })
        return
      }
      case "deleted": {
        const m = this.findByExt(ev.account, ev.chat, ev.ext_id); if (!m || m.deleted) return
        this.updateMessage(m.id, { deleted: { at: ev.at, by: { kind: "connector", service: this.store.account(ev.account)!.service, account: ev.account } } })
        return
      }
      case "reaction": {
        const m = this.findByExt(ev.account, ev.chat, ev.ext_id); if (!m) return
        const ref = senderRef(ev.account, ev.sender.ref)
        const rest = m.reactions.filter((x) => x.from !== ref)
        this.updateMessage(m.id, { reactions: ev.emoji ? [...rest, { emoji: ev.emoji, from: ref, me: ev.sender.is_self }] : rest })
        return
      }
      case "status": return this.setStatus(ev.account, ev.status, ev.detail ?? null)
      case "delivery": {
        if (ev.state !== "failed") return
        const m = this.findByExt(ev.account, ev.chat, ev.ext_id); if (!m) return
        this.updateMessage(m.id, { state: "failed", error: ev.error?.message ?? "the service could not deliver it" })
        if (m.from.agent) {
          const r = this.store.room(m.room_id)
          if (r) this.ports.note(r.agent, `Not delivered in ${r.name}: ${ev.error?.message ?? "the service could not deliver it"}`, { kind: "sent", room_id: r.id, room_name: r.name, service: this.store.account(ev.account)!.service, message_id: m.id, approved_by_owner: false, text: m.text })
        }
        return
      }
      case "chat_moved": {
        const r = this.store.moveChat(ev.account, ev.from, ev.to)
        if (r) { this.broadcastRoom(r.id); await this.syncChats(ev.account) }
        return
      }
      case "chat_left": {
        const r = this.roomFor(ev.account, ev.chat); if (!r) return
        const a = this.store.account(ev.account)!
        this.ports.needsYou({ key: `room-left:${r.id}`, title: `${SERVICE_NAME[a.service]} · ${a.label} is no longer in ${r.name}`, body: ev.reason ?? "Nothing more arrives in this room until it is added back.", agent: null, actions: [] })
        return
      }
      case "login": {
        const a = this.store.account(ev.account); if (!a) return
        if (ev.step === "done") {
          this.store.updateAccount(a.id, { address_masked: ev.address_masked, self_ref: ev.self_ref, status: "connected", status_detail: null }, { kind: "connector", service: a.service, account: a.id })
          this.broadcastAccount(a.id)
          this.ports.broadcast({ type: "channels_login", account: a.id, step: "done", address_masked: ev.address_masked })
        } else if (ev.step === "failed") {
          this.ports.broadcast({ type: "channels_login", account: a.id, step: "failed", error: ev.error })
        } else if (ev.step === "qr") {
          this.ports.broadcast({ type: "channels_login", account: a.id, step: "qr", qr: ev.qr, expires_at: ev.expires_at })
        } else {
          this.ports.broadcast({ type: "channels_login", account: a.id, step: "pair_code", code: ev.code, expires_at: ev.expires_at })
        }
        return
      }
    }
  }

  private setStatus(account: string, status: AccountRow["status"], detail: string | null): void {
    const a = this.store.account(account); if (!a) return
    if (a.status === status && a.status_detail === detail) return
    if (a.status === "disabled" && status !== "disabled") return
    this.store.updateAccount(account, { status, status_detail: detail }, { kind: "connector", service: a.service, account })
    this.broadcastAccount(account)
    if (status === "logged_out") {
      this.ports.needsYou({ key: `account:${account}`, title: `${SERVICE_NAME[a.service]} · ${a.label} needs to be re-linked`, body: detail ?? "The service signed this account out. Nothing is read or sent until you link it again.", agent: null, actions: [{ id: "relink", label: "Re-link" }] })
    } else if (status === "error") {
      // An error is as urgent as a log-out: a client too old for WhatsApp ("client_outdated:") went unnoticed before.
      this.ports.needsYou({ key: `account:${account}`, title: `${SERVICE_NAME[a.service]} · ${a.label} has a problem`, body: detail ?? "The connection failed.", agent: null, actions: [] })
    } else if (status === "connected") this.ports.clearNeedsYou?.(`account:${account}`)
  }

  private findByExt(account: string, chat: string, ext: string): MessageRow | null {
    const r = this.roomFor(account, chat)
    if (r) return this.store.messageByExt(r.id, ext)
    // An "anyone" room holds many conversations.
    for (const room of this.store.rooms({ account })) if (room.kind === "anyone") { const m = this.store.messageByExt(room.id, ext); if (m) return m }
    return null
  }

  private flightKey(account: string, chat: string) { return `${account}\0${chat}` }

  private async onMessage(account: string, chat: { ref: string; name: string; kind: ChatInfo["kind"] }, msg: InboundRoomMessage): Promise<void> {
    const a = this.store.account(account)
    if (!a || a.status === "disabled") return
    // The service echoing our own send: drop it (the send path stores the message with its ext_id).
    if (msg.sender.is_self) {
      const k = this.flightKey(account, chat.ref)
      const fl = this.inFlight.get(k)
      const i = fl?.indexOf(msg.text) ?? -1
      if (fl && i >= 0) { fl.splice(i, 1); return }
    }
    let room = this.roomFor(account, chat.ref)
    let convo: string | null = null
    const sref = senderRef(account, msg.sender.ref)
    if (!room) {
      // Nothing outside a room is read, except a stranger knocking on a bot or business account.
      // A spare linked number is the Agent's own identity, like a bot: a new 1:1 chat knocks. The owner's personal
      // number never reads a chat he didn't pick.
      const knocks = a.how === "bot" || a.how === "business_api" || (a.how === "linked_number" && !a.own_identity)
      if (chat.kind !== "direct" || msg.sender.is_self || !knocks) return
      const anyone = this.store.rooms({ account }).find((r) => r.kind === "anyone")
      if (anyone && this.store.admitted(account, sref)) { room = anyone; convo = chat.ref }
      else { this.knock(a, chat, msg, sref, anyone ?? null); return }
    }
    if (room.kind === "anyone" && !convo) convo = chat.ref
    if (this.store.messageByExt(room.id, msg.ext_id)) return
    await this.storeInbound(a, room, msg, sref, convo)
  }

  private async storeInbound(a: AccountRow, room: RoomRow, msg: InboundRoomMessage, sref: string, convo: string | null): Promise<MessageRow> {
    const agent = this.ports.sessions.get(room.agent)
    const fromOwner = msg.sender.is_self
    let replyTo: "agent" | "owner" | "other" | "unknown_self" | null = null
    let replyRow: MessageRow | null = null
    if (msg.reply_to) {
      replyRow = this.store.messageByExt(room.id, msg.reply_to.ext_id)
      replyTo = replyRow ? (replyRow.from.agent ? "agent" : replyRow.from.owner ? "owner" : "other") : msg.reply_to.sender_is_self ? "unknown_self" : "other"
    }
    // Email: only the room Agent's own plus-alias is a mention of it (a mailbox may hold several Agents' aliases).
    if (a.service === "email" && agent) {
      const mine = emailAlias(String(a.config.address ?? ""), agent.name).from_alias?.toLowerCase()
      msg = { ...msg, mentions: msg.mentions.map((m) => (m.is_self && mine && m.ref.toLowerCase() !== mine ? { ...m, is_self: false } : m)) }
    }
    const decision = decideWake({ room, account: a, agentName: agent?.name ?? "Agent", msg, senderRef: sref, fromOwner, replyTo })
    const files: RoomFile[] = []
    for (const f of msg.files) files.push(await this.fetchInboundFile(a, f))
    const row = this.store.addMessage({
      id: newId("m"), room_id: room.id, ext_id: msg.ext_id, at: msg.at,
      from: { ref: sref, id: fromOwner ? null : platformId(a.service, msg.sender.ref, msg.sender.handle), name: fromOwner ? this.ports.ownerName() : msg.sender.name, me: msg.sender.is_self, owner: fromOwner, agent: false },
      text: msg.text, reply_to: replyRow?.id ?? null, reply_to_ext: msg.reply_to?.ext_id ?? null, thread: msg.thread, chat_ref: convo, sender_ext: msg.sender.ref, subject: msg.subject ?? null, files,
      mentions: msg.mentions.map((m) => ({ name: m.name ?? "", you: m.is_self && !a.own_identity, owner: m.is_self && a.own_identity })),
      wakes: decision.via && decision.state === "woke" ? { via: decision.via } : null, state: decision.state,
      edited: null, deleted: null, reactions: [], draft_id: null, event_id: null, sent_by: null, error: null, summary_run: null,
    })
    this.ports.broadcast({ type: "channels_message", room_id: room.id, message: this.publicMessage(row) })
    if (decision.state === "woke") this.queueWake(room.id, row.id)
    return row
  }

  private async fetchInboundFile(a: AccountRow, f: InboundRoomMessage["files"][number]): Promise<RoomFile> {
    const base: RoomFile = { file_id: "", kind: f.kind, ...(f.name ? { name: f.name } : {}), ...(f.mime ? { mime: f.mime } : {}), ...(f.size ? { size: f.size } : {}) }
    const c = this.connectors.get(a.service)
    if (!c) return base
    try {
      const r = await c.fetchFile(a.id, f.ref)
      if (!r.ok) { this.ports.log.error("channels_file_fetch_failed", { account: a.id, code: r.code, err: r.message }); return base }
      base.file_id = await this.ports.files.put(r.value.path, { name: r.value.name ?? f.name, mime: r.value.mime ?? f.mime })
    } catch (err) { this.ports.log.error("channels_file_fetch_failed", { account: a.id, err: String(err) }) }
    return base
  }

  private knock(a: AccountRow, chat: { ref: string; name: string }, msg: InboundRoomMessage, sref: string, anyone: RoomRow | null): void {
    const open = this.store.openRequest(a.id, sref)
    if (open) { this.store.holdOnRequest(open.id, [...open.held, msg].slice(-20)); return }
    // Only an "anyone who writes in" room names the Agent up front; otherwise the request belongs to no Agent until the
    // owner picks one when he lets them in (Ahmet, 2 Dec: a random first Agent got the card and the notification).
    const agent = anyone?.agent ?? ""
    const now = this.now()
    const q = this.store.createRequest({
      id: newId("q"), account_id: a.id, chat_ref: chat.ref, sender: { ref: sref, name: msg.sender.name },
      code: String(Math.floor(100000 + Math.random() * 900000)), first_text: msg.text, held: [msg],
      waiting_since: now.toISOString(), code_expires_at: new Date(now.getTime() + REQUEST_CODE_TTL_MS).toISOString(),
      lands: anyone ? { room_id: anyone.id, agent } : { new_direct: true, agent }, owner: a.owner,
    })
    const pub = this.publicRequest(q)
    this.ports.broadcast({ type: "channels_request", request: pub })
    const agentName = agent ? this.ports.sessions.get(agent)?.name : undefined
    this.ports.needsYou({
      key: `request:${q.id}`,
      title: agentName ? `${msg.sender.name} wants to talk to ${agentName}` : `${msg.sender.name} wants to talk on ${SERVICE_NAME[a.service]} · ${a.label}`,
      body: agentName ? `On ${SERVICE_NAME[a.service]} · ${a.label}: "${msg.text.slice(0, 140)}"` : `"${msg.text.slice(0, 140)}"`,
      agent: agent || null, actions: [{ id: "approve", label: "Let them in" }, { id: "ignore", label: "Ignore" }],
      // No Agent yet: a tap opens Settings ▸ Channels at this request's Agent picker (Ahmet, 2 Dec).
      ...(agent ? {} : { open: `/settings/channels/request:${q.id}` }),
    })
    if (agent) this.ports.note(agent, `${msg.sender.name} (${platformId(a.service, msg.sender.ref, msg.sender.handle)}) wants to talk to you on ${SERVICE_NAME[a.service]} · ${a.label}. Only the owner can let them in.`, { kind: "request", request_id: q.id, account_id: a.id, lands_in: anyone?.name ?? "a new direct room" })
  }

  // ==== waking ======================================================================================================

  private queueWake(room: string, messageId: string): void {
    const p = this.pending.get(room) ?? { ids: [], timer: null }
    p.ids.push(messageId)
    this.pending.set(room, p)
    if (p.timer) return
    const flush = () => {
      this.pending.delete(room)
      const r = this.store.room(room); if (!r) return
      const evId = newId("ev")
      this.store.createEvent({ id: evId, room_id: room, agent: r.agent, kind: "message", message_ids: p.ids })
      for (const id of p.ids) this.store.updateMessage(id, { event_id: evId })
      void this.deliverEvent(evId)
    }
    if (this.batchMs <= 0) { flush(); return }
    p.timer = setTimeout(flush, this.batchMs)
  }

  /** Flush batched wakes now (tests, shutdown). */
  async flushWakes(): Promise<void> {
    for (const [room, p] of [...this.pending]) {
      if (p.timer) clearTimeout(p.timer)
      p.timer = null
      this.pending.delete(room)
      const r = this.store.room(room); if (!r) continue
      const evId = newId("ev")
      this.store.createEvent({ id: evId, room_id: room, agent: r.agent, kind: "message", message_ids: p.ids })
      for (const id of p.ids) this.store.updateMessage(id, { event_id: evId })
      await this.deliverEvent(evId)
    }
  }

  private wakeInfo(r: RoomRow): WakeRoomInfo {
    const a = this.store.account(r.account_id)
    return { handle: r.handle, name: r.name, service: a?.service ?? "loopback", account_label: a?.label ?? "", may: r.may }
  }

  private async deliverEvent(evId: string): Promise<void> {
    const ev = this.store.event(evId)
    if (!ev || ev.delivered_at) return
    const r = ev.room_id ? this.store.room(ev.room_id) : null
    if (!r) { this.store.markDelivered(evId); return }
    const a = this.store.account(r.account_id)
    const info = this.wakeInfo(r)
    const msgs = ev.message_ids.map((id) => this.store.message(id)).filter((m): m is MessageRow => !!m)
    if (!msgs.length) { this.store.markDelivered(evId); return }
    let text: string; let card: RoomCard
    if (ev.kind === "summary") {
      const run = this.store.run(String(ev.payload.run))
      if (!run) { this.store.markDelivered(evId); return }
      text = summaryText(info, run.id, msgs.length, run.from_at)
      card = { kind: "summary", room_id: r.id, room_name: r.name, service: info.service, run_id: run.id, message_count: msgs.length, from_at: run.from_at, to_at: run.to_at }
    } else {
      const before = this.store.messages(r.id, { before: msgs[0]!.id, limit: 5 }).map((m) => this.publicMessage(m))
      text = wakeText(info, msgs.map((m) => this.publicMessage(m)), before)
      const first = msgs[0]!
      card = { kind: "woke", room_id: r.id, room_name: r.name, service: info.service, event_id: evId, message_ids: msgs.map((m) => m.id), from: first.from.name, text: first.text }
    }
    void a
    let res: { handed: boolean; turn?: Promise<unknown> }
    try { res = await this.ports.wake(r.agent, text, card) } catch (err) {
      this.ports.log.error("channels_wake_failed", { room: r.id, agent: r.agent, err: String(err) }); return
    }
    if (!res.handed) { this.ports.log.error("channels_wake_not_handed", { room: r.id, agent: r.agent }); return }
    this.store.markDelivered(evId)
    if (ev.kind === "summary") {
      const runId = String(ev.payload.run)
      // The Agent's reply in its own chat IS the summary; the run closes when that turn ends.
      void Promise.resolve(res.turn).then(() => {
        this.store.closeRun(runId, "done")
        for (const m of msgs) {
          const cur = this.store.message(m.id)
          if (cur?.state === "queued_for_summary") this.updateMessage(m.id, { state: "in_summary" })
        }
      }).catch(() => {})
    }
  }

  private tellAgentDraftResult(d: Draft, outcome: "sent" | "dropped" | "expired" | "failed"): void {
    const r = this.store.room(d.room_id); if (!r) return
    const a = this.store.account(r.account_id)
    const text = draftResultText(d, r.name, this.ports.ownerName(), outcome)
    const card: RoomCard = { kind: "draft_result", room_id: r.id, room_name: r.name, service: a?.service ?? "loopback", draft_id: d.id, outcome, edited_text: d.sent_text !== null && d.sent_text !== d.text ? d.sent_text : null, reason: d.reason }
    void this.ports.wake(d.agent, text, card).catch((err) => this.ports.log.error("channels_draft_result_failed", { draft: d.id, err: String(err) }))
  }

  // ==== shaping what leaves the broker ===============================================================================

  /** A message as Agents and apps see it: no service ids, no chat refs. */
  publicMessage(m: MessageRow): RoomMessage {
    const { ext_id: _e, seq: _s, reply_to_ext: _r, summary_run: _sr, chat_ref: _c, sender_ext: _x, ...pub } = m
    // Rows from before migration 062 have no sender id: derive it from the raw sender kept since 060.
    if (!pub.from.id && !pub.from.owner && !pub.from.agent && m.sender_ext) {
      const svc = this.store.account(this.store.room(m.room_id)?.account_id ?? "")?.service
      if (svc) return { ...pub, from: { ...pub.from, id: platformId(svc, m.sender_ext) } }
    }
    return pub
  }

  publicRequest(q: RequestRow) {
    const { chat_ref: _c, held: _h, owner: _o, ...pub } = q
    return pub
  }

  private counts(r: RoomRow): RoomCounts {
    return {
      unread: this.store.unreadCount(r), drafts: this.store.drafts({ room: r.id, state: "waiting" }).length,
      next_summary: this.nextSummary(r), agent_name: this.ports.sessions.get(r.agent)?.name ?? "(gone)",
    }
  }

  private publicRoom(r: RoomRow) { const { read_upto: _r, ...room } = r; return { ...room, ...this.counts(r) } }

  private publicAccount(a: AccountRow) { const { self_ref: _s, config: _c, ...acc } = a; return acc }

  private broadcastAccount(id: string): void {
    const a = this.store.account(id); if (!a) return
    this.ports.broadcast({ type: "channels_account", account: this.publicAccount(a), capabilities: this.caps(a) })
  }
  private broadcastRoom(id: string): void { const r = this.store.room(id); if (r) this.ports.broadcast({ type: "channels_room", room: this.publicRoom(r) }) }

  private updateMessage(id: string, patch: Parameters<ChannelsStore["updateMessage"]>[1]): MessageRow | null {
    const m = this.store.updateMessage(id, patch)
    if (m) this.ports.broadcast({ type: "channels_message", room_id: m.room_id, message: this.publicMessage(m) })
    return m
  }

  // ==== sending (Agent and owner) ====================================================================================

  private async perform(a: AccountRow, r: RoomRow, op:
    | { kind: "send"; text: string; reply_to: MessageRow | null; files: RoomFile[]; convo: string | null; template?: { name: string; language: string; params?: string[] } }
    | { kind: "edit"; target: MessageRow; text: string }
    | { kind: "delete"; target: MessageRow }
    | { kind: "react"; target: MessageRow; emoji: string },
    by: Actor, opts: { asAgent: boolean; existingRow?: string },
  ): Promise<OpResult<{ message: MessageRow }>> {
    const c = this.connectors.get(a.service)
    if (!c) return fail("service_error", `${SERVICE_NAME[a.service]} isn't running on this computer`)
    if (a.status === "logged_out" || a.status === "disabled") return fail("account_logged_out", `${SERVICE_NAME[a.service]} · ${a.label} needs the owner to re-link it`)
    const chat = op.kind === "send" ? (op.convo ?? r.chat_ref) : (op.target.chat_ref ?? r.chat_ref)
    const caps = c.capabilities(a.id, chat)
    if (op.kind === "edit" || op.kind === "delete") {
      const chk = checkChangeWindow(op.kind, caps, SERVICE_NAME[a.service], op.target.at, this.now())
      if (!chk.ok) return fail(chk.code, chk.message)
    }
    if (op.kind === "react" && !caps.react) return fail("unsupported", `${SERVICE_NAME[a.service]} has no reactions`)
    if (op.kind === "send" && !op.template) {
      const w = this.windowFor(r, op.convo)
      if (w && w.open_until < this.now().toISOString()) {
        return fail("window_closed", `the reply window in ${r.name} closed at ${new Date(w.open_until).toISOString().slice(0, 16).replace("T", " ")} UTC (${caps.templates ? "only an approved template can reopen it" : "they have to write first"}; ask the owner)`)
      }
    }
    if (op.kind === "send" || op.kind === "edit") {
      const rl = this.limiter.take(a.id, caps.send_rate?.per_minute ?? null)
      if (!rl.ok) return { ok: false, code: "rate_limited", error: `slow down: ${caps.send_rate!.per_minute} messages a minute on ${SERVICE_NAME[a.service]} · ${a.label} (try again in ${rl.retry_after_sec} s)`, retry_after_sec: rl.retry_after_sec }
    }
    if (op.kind === "send") {
      const agentName = opts.asAgent ? this.ports.sessions.get(r.agent)?.name ?? "Agent" : ""
      const text = opts.asAgent && a.sign_replies ? `${op.text}\n— ${agentName} (AI)` : op.text
      const files: Array<{ path: string; kind: FileKind; name: string; mime?: string }> = []
      for (const f of op.files) {
        const p = await this.ports.files.path(f.file_id)
        if (!p) return fail("not_found", `no file ${f.file_id}`)
        files.push({ path: p.path, kind: f.kind, name: p.name, ...(p.mime ? { mime: p.mime } : {}) })
      }
      const row = opts.existingRow
        ? this.updateMessage(opts.existingRow, { state: "sending", text: op.text, sent_by: by, at: this.now().toISOString() })!
        : this.store.addMessage({
          id: newId("m"), room_id: r.id, ext_id: null, at: this.now().toISOString(),
          from: { ref: "me", name: opts.asAgent ? agentName : this.ports.ownerName(), me: true, owner: !opts.asAgent, agent: opts.asAgent },
          text: op.template ? `[template ${op.template.name}] ${(op.template.params ?? []).join(" · ")}`.trim() : op.text, reply_to: op.reply_to?.id ?? null, reply_to_ext: op.reply_to?.ext_id ?? null, thread: op.reply_to?.thread ?? null, chat_ref: op.convo, sender_ext: null, subject: null, files: op.files,
          mentions: [], wakes: null, state: "sending", edited: null, deleted: null, reactions: [], draft_id: null, event_id: null, sent_by: by, error: null, summary_run: null,
        })
      if (!opts.existingRow) this.ports.broadcast({ type: "channels_message", room_id: r.id, message: this.publicMessage(row) })
      const k = this.flightKey(a.id, chat)
      const fl = this.inFlight.get(k) ?? []; fl.push(text); this.inFlight.set(k, fl)
      const agentInfo = opts.asAgent ? { id: r.agent, name: agentName } : null
      const res: Awaited<ReturnType<Connector["send"]>> = await c.send({
        account: a.id, chat, text,
        ...(op.reply_to?.ext_id ? { reply_to: op.reply_to.ext_id } : {}),
        ...(op.reply_to?.sender_ext ? { reply_to_sender: op.reply_to.sender_ext } : {}),
        ...(op.reply_to?.thread ? { thread: op.reply_to.thread } : {}),
        ...(op.reply_to?.subject ? { subject: /^re:/i.test(op.reply_to.subject) ? op.reply_to.subject : `Re: ${op.reply_to.subject}` } : {}),
        ...(files.length ? { files } : {}),
        ...(agentInfo ? { agent: agentInfo } : {}),
        ...(agentInfo && a.service === "email" ? emailAlias(String(a.config.address ?? ""), agentInfo.name) : {}),
        ...(op.template ? { template: op.template } : {}),
      })
        .catch((err) => ({ ok: false as const, code: "service_error" as const, message: String(err?.message ?? err) }))
      // Keep the echo guard briefly: services echo our send just after accepting it.
      setTimeout(() => { const l = this.inFlight.get(k); const i = l?.indexOf(text) ?? -1; if (l && i >= 0) l.splice(i, 1) }, 30_000).unref?.()
      if (!res.ok) {
        this.updateMessage(row.id, { state: "failed", error: res.message })
        return { ok: false, code: res.code, error: res.message, ...(res.retry_after_sec ? { retry_after_sec: res.retry_after_sec } : {}) }
      }
      return { ok: true, value: { message: this.updateMessage(row.id, { state: "sent", ext_id: res.value.ext_id, at: res.value.at, error: null })! } }
    }
    if (!op.target.ext_id) return fail("not_found", `${op.target.id} never reached the service`)
    if (op.kind === "edit") {
      const res = await c.edit(a.id, chat, op.target.ext_id, op.text).catch((err) => ({ ok: false as const, code: "service_error" as const, message: String(err) }))
      if (!res.ok) return { ok: false, code: res.code, error: res.message }
      return { ok: true, value: { message: this.updateMessage(op.target.id, { text: op.text, edited: { at: res.value.at, old_text: op.target.text, by } })! } }
    }
    if (op.kind === "delete") {
      const res = await c.delete(a.id, chat, op.target.ext_id).catch((err) => ({ ok: false as const, code: "service_error" as const, message: String(err) }))
      if (!res.ok) return { ok: false, code: res.code, error: res.message }
      return { ok: true, value: { message: this.updateMessage(op.target.id, { deleted: { at: res.value.at, by } })! } }
    }
    const res = await c.react(a.id, chat, op.target.ext_id, op.emoji, op.target.sender_ext ?? undefined).catch((err) => ({ ok: false as const, code: "service_error" as const, message: String(err) }))
    if (!res.ok) return { ok: false, code: res.code, error: res.message }
    const rest = op.target.reactions.filter((x) => !x.me)
    return { ok: true, value: { message: this.updateMessage(op.target.id, { reactions: op.emoji ? [...rest, { emoji: op.emoji, from: "me", me: true }] : rest })! } }
  }

  private checkFiles(a: AccountRow, files: RoomFile[], sizes: number[]): OpResult<void> {
    if (!files.length) return { ok: true, value: undefined }
    const caps = this.caps(a)
    if (!caps) return fail("service_error", `${SERVICE_NAME[a.service]} isn't running on this computer`)
    for (let i = 0; i < files.length; i++) {
      const f = files[i]!
      if (!caps.files.kinds.includes(f.kind)) return fail("unsupported", `${SERVICE_NAME[a.service]} can't send ${f.kind} files`)
      if (sizes[i]! > caps.files.max_bytes) return fail("too_large", `${f.name ?? f.file_id} is ${Math.round(sizes[i]! / 1048576)} MB; ${SERVICE_NAME[a.service]} allows ${Math.round(caps.files.max_bytes / 1048576)} MB`)
    }
    return { ok: true, value: undefined }
  }

  private async resolveFiles(ids: string[]): Promise<OpResult<{ files: RoomFile[]; sizes: number[] }>> {
    const files: RoomFile[] = []; const sizes: number[] = []
    for (const id of ids) {
      const p = await this.ports.files.path(id)
      if (!p) return fail("not_found", `no file ${id}`)
      let size = 0; try { size = statSync(p.path).size } catch {}
      files.push({ file_id: id, kind: kindOf(p.mime, p.name), name: p.name, ...(p.mime ? { mime: p.mime } : {}), size })
      sizes.push(size)
    }
    return { ok: true, value: { files, sizes } }
  }

  // ==== Agent ops (the CLI) ==========================================================================================

  /** Resolves ROOM for an Agent: handle, id, id prefix or exact name — only among its own rooms. */
  private resolveRoom(agent: string, q: string): OpResult<RoomRow> {
    const mine = this.store.rooms({ agent })
    const s = q.trim()
    const exact = mine.filter((r) => r.handle === s || r.id === s)
    if (exact.length === 1) return { ok: true, value: exact[0]! }
    const lower = s.toLowerCase()
    const named = mine.filter((r) => r.name.toLowerCase() === lower || r.name.toLowerCase().startsWith(lower) || (s.length >= 4 && r.id.startsWith(s)))
    if (named.length === 1) return { ok: true, value: named[0]! }
    if (named.length > 1) return fail("ambiguous", `'${s}' matches ${named.map((r) => `${r.handle} (${r.name})`).join(", ")}`)
    return fail("not_found", `no room '${s}'`, "supermux room ls lists yours")
  }

  private agentOf(session: string): OpResult<SessionInfo> {
    const s = this.ports.sessions.get(session)
    if (!s) return fail("not_found", "unknown session")
    if (!s.isAgent) return fail("not_an_agent", "only Agents have rooms", "an Agent passes room text along in a brief when a child needs it")
    return { ok: true, value: s }
  }

  /** room_ls / room_read / room_send, called with the caller's session id (never trusted from args). */
  async agentOp(session: string, op: string, args: Record<string, unknown>): Promise<OpResult<{ json: unknown; human: string }>> {
    const who = this.agentOf(session); if (!who.ok) return who
    const ing = await this.ingestPaths(args); if (!ing.ok) return ing
    args = ing.value
    if (op === "room_ls") return this.roomLs(session, typeof args.room === "string" && args.room ? args.room : null)
    if (op === "room_read") return this.roomRead(session, args)
    if (op === "room_send") return this.roomSendAgent(who.value, args)
    return fail("usage", `unknown room op ${op}`)
  }

  private lsRow(r: RoomRow) {
    const a = this.store.account(r.account_id)!
    const c = this.counts(r)
    return {
      id: r.id, handle: r.handle, name: r.name, kind: r.kind, service: a.service, account: a.id, account_label: a.label,
      looks: r.looks, summary_at: r.summary_at, may: r.may, who: r.who, unread: c.unread, drafts: c.drafts, next_summary: c.next_summary,
      joined: r.joined_at, people: r.people_count, scope: r.scope, owner: r.owner,
    }
  }

  private roomLs(agent: string, room: string | null): OpResult<{ json: unknown; human: string }> {
    if (!room) {
      const rows = this.store.rooms({ agent }).map((r) => this.lsRow(r))
      return { ok: true, value: { json: rows, human: roomLsHuman(rows as RoomLsRow[]) } }
    }
    const r = this.resolveRoom(agent, room); if (!r.ok) return r
    const a = this.store.account(r.value.account_id)!
    const caps = this.caps(a)
    const row = { ...this.lsRow(r.value), supports: caps, window: null, signs: a.sign_replies, account_status: a.status }
    const human = [
      roomLsHuman([row as RoomLsRow]),
      `People: ${r.value.people_count ?? "unknown"} · signs replies: ${a.sign_replies ? "yes" : "no"} · account: ${a.status}`,
      caps ? `Supports: reactions ${caps.react ? "yes" : "no"} · edit ${caps.edit.supported ? (caps.edit.window_sec ? `within ${Math.round(caps.edit.window_sec / 60)} min` : "yes") : "no"} · delete ${caps.delete.supported ? "yes" : "no"} · files ${caps.files.kinds.join(", ") || "no"} (max ${Math.round(caps.files.max_bytes / 1048576)} MB)` : "Supports: (the connector isn't running)",
      r.value.looks === "mention" && a.own_identity ? `This is the owner's own identity: you wake on a reply to your message or "${r.value.trigger_word ?? defaultTriggerWord(this.ports.sessions.get(agent)?.name ?? "Agent")}" at the start.` : "",
    ].filter(Boolean).join("\n")
    return { ok: true, value: { json: row, human } }
  }

  private floorOf(r: RoomRow): string {
    const edge = new Date(this.now().getTime() - r.retention_days * 86400_000).toISOString()
    return r.joined_at > edge ? r.joined_at : edge
  }

  private roomRead(agent: string, args: Record<string, unknown>): OpResult<{ json: unknown; human: string }> {
    if (typeof args.room !== "string" || !args.room) return fail("usage", "room read needs a ROOM")
    const rr = this.resolveRoom(agent, args.room); if (!rr.ok) return rr
    const r = rr.value
    const limit = typeof args.limit === "number" && args.limit > 0 ? Math.min(args.limit, 200) : 30
    let rows: MessageRow[]
    if (args.new === true) rows = r.read_upto ? this.store.messages(r.id, { after: r.read_upto, limit: 200 }) : this.store.messages(r.id, { limit: 200 })
    else rows = this.store.messages(r.id, { limit: typeof args.grep === "string" || args.mine === true ? 500 : limit, ...(typeof args.before === "string" ? { before: args.before } : {}) })
    if (typeof args.grep === "string" && args.grep) { const g = args.grep.toLowerCase(); rows = rows.filter((m) => m.text.toLowerCase().includes(g)) }
    if (args.mine === true) rows = rows.filter((m) => m.from.agent)
    if (rows.length > limit && args.new !== true) rows = rows.slice(-limit)
    const floor = this.floorOf(r)
    rows = rows.filter((m) => m.at >= floor || m.from.agent)
    const msgs = rows.map((m) => this.publicMessage(m))
    const oldest = rows[0]
    const older = oldest && this.store.messages(r.id, { before: oldest.id, limit: 1 }).length ? oldest.id : null
    if (args.peek !== true && rows.length) {
      const newest = this.store.messages(r.id, { limit: 1 })[0]
      if (newest) this.store.setReadUpto(r.id, newest.id)
      this.broadcastRoom(r.id)
    }
    const a = this.store.account(r.account_id)!
    const header = `${r.name} · ${SERVICE_NAME[a.service]} · ${a.label} · ${LOOKS_TEXT[r.looks]} · ${MAY_TEXT[r.may]}`
    return { ok: true, value: { json: { room: r.id, messages: msgs, older, floor }, human: roomReadHuman(header, msgs, older, older ? null : new Date(floor).toDateString()) } }
  }

  private async roomSendAgent(agent: SessionInfo, args: Record<string, unknown>): Promise<OpResult<{ json: unknown; human: string }>> {
    if (typeof args.room !== "string" || !args.room) return fail("usage", "room send needs a ROOM")
    const rr = this.resolveRoom(agent.id, args.room); if (!rr.ok) return rr
    const r = rr.value
    const a = this.store.account(r.account_id)!
    const by: Actor = { kind: "session", session: agent.id, name: agent.name, for: r.owner }
    const text = typeof args.text === "string" ? args.text : ""
    const str = (k: string) => (typeof args[k] === "string" && args[k] ? String(args[k]) : null)
    const modes = ["edit", "delete", "replace", "withdraw"].filter((k) => str(k))
    if (modes.length > 1) return fail("usage", `use only one of --${modes.join(", --")}`)

    // Fixing your own waiting draft.
    const draftOp = str("replace") ?? str("withdraw")
    if (draftOp) {
      const d = this.store.draft(draftOp)
      if (!d || d.agent !== agent.id || d.room_id !== r.id) return fail("not_found", `no draft ${draftOp} of yours in ${r.name}`)
      if (d.state !== "waiting") return fail("draft_closed", `${d.id} was already ${d.state}${d.decided_at ? ` at ${d.decided_at}` : ""}`)
      if (str("withdraw")) {
        if (!this.store.closeDraft(d.id, "withdrawn", by, { reason: text || null })) return fail("draft_closed", `${d.id} is no longer waiting`)
        if (d.message_id) this.updateMessage(d.message_id, { state: "withdrawn" })
        this.ports.broadcast({ type: "channels_draft", draft: this.store.draft(d.id)! })
        this.ports.clearNeedsYou?.(`draft:${d.id}`)
        return { ok: true, value: { json: { status: "withdrawn", draft: d.id, room: r.id }, human: `Withdrew ${d.id}.` } }
      }
      if (!text.trim()) return fail("usage", "--replace needs the new text")
      const nd = this.store.updateDraft(d.id, { text })!
      if (d.message_id && d.kind === "send") this.updateMessage(d.message_id, { text })
      this.ports.broadcast({ type: "channels_draft", draft: nd })
      return { ok: true, value: { json: { status: "replaced", draft: d.id, room: r.id }, human: `Draft ${d.id} now says the new text; it is still waiting for ${this.ports.ownerName()}.` } }
    }

    const outcome = decideSend(r, false)
    if (outcome.kind === "refuse") return fail(outcome.code, outcome.message)

    const target = str("edit") ?? str("delete") ?? (str("react") ? str("reply") : null)
    let targetRow: MessageRow | null = null
    if (target) {
      targetRow = this.store.message(target)
      if (!targetRow || targetRow.room_id !== r.id) return fail("not_found", `no message ${target} in ${r.name}`)
    }
    let kind: Draft["kind"] = "send"
    if (str("edit")) kind = "edit"
    else if (str("delete")) kind = "delete"
    else if (str("react")) kind = "react"
    if ((kind === "edit" || kind === "delete") && (!targetRow!.from.agent || targetRow!.state !== "sent")) return fail("read_only", `${targetRow!.id} isn't yours to ${kind}`)
    if (kind === "react" && !targetRow) return fail("usage", "--react needs --reply MSG (the message to react to)")
    if (kind === "edit" && !text.trim()) return fail("usage", "--edit needs the corrected text")
    if (kind === "send" && !text.trim() && !(Array.isArray(args.files) && args.files.length)) return fail("usage", "nothing to send (give TEXT, - for stdin, or --file)")

    let replyRow: MessageRow | null = null
    if (kind === "send" && str("reply")) {
      replyRow = this.store.message(str("reply")!)
      if (!replyRow || replyRow.room_id !== r.id) return fail("not_found", `no message ${str("reply")} in ${r.name}`)
    }
    const convo = r.kind === "anyone" ? (replyRow?.chat_ref ?? null) : null
    if (kind === "send" && r.kind === "anyone" && !convo) return fail("usage", `${r.name} holds many conversations: say which with --reply MSG`)

    // Preflight what the service can't do, so a draft is never approvable-but-impossible.
    const caps = this.caps(a)
    if (kind === "react" && caps && !caps.react) return fail("unsupported", `${SERVICE_NAME[a.service]} has no reactions`)
    if ((kind === "edit" || kind === "delete") && caps) {
      const chk = checkChangeWindow(kind, caps, SERVICE_NAME[a.service], targetRow!.at, this.now())
      if (!chk.ok) return fail(chk.code, chk.message)
    }
    let files: RoomFile[] = []
    if (Array.isArray(args.files) && args.files.length) {
      const fr = await this.resolveFiles(args.files.map(String)); if (!fr.ok) return fr
      const ck = this.checkFiles(a, fr.value.files, fr.value.sizes); if (!ck.ok) return ck
      files = fr.value.files
    }
    if (a.status === "logged_out" || a.status === "disabled") return fail("account_logged_out", `${SERVICE_NAME[a.service]} · ${a.label} needs ${this.ports.ownerName()} to re-link it`)
    if (kind === "send") {
      const w = this.windowFor(r, convo)
      if (w && w.open_until < this.now().toISOString()) return fail("window_closed", `the reply window in ${r.name} closed at ${w.open_until.slice(0, 16).replace("T", " ")} UTC (ask the owner)`)
    }

    if (outcome.kind === "draft") {
      const now = this.now()
      const id = newId("d")
      let messageId: string | null = null
      if (kind === "send") {
        const row = this.store.addMessage({
          id: newId("m"), room_id: r.id, ext_id: null, at: now.toISOString(),
          from: { ref: "me", name: agent.name, me: true, owner: false, agent: true },
          text, reply_to: replyRow?.id ?? null, reply_to_ext: replyRow?.ext_id ?? null, thread: replyRow?.thread ?? null, chat_ref: convo, sender_ext: null, subject: null, files,
          mentions: [], wakes: null, state: "draft", edited: null, deleted: null, reactions: [], draft_id: id, event_id: null, sent_by: by, error: null, summary_run: null,
        })
        messageId = row.id
        this.ports.broadcast({ type: "channels_message", room_id: r.id, message: this.publicMessage(row) })
      }
      const d = this.store.createDraft({
        id, room_id: r.id, agent: agent.id, kind, text: kind === "react" ? String(args.react) : text,
        reply_to: replyRow?.id ?? null, target: targetRow?.id ?? null, old_text: kind === "edit" ? targetRow!.text : null, files,
        created_at: now.toISOString(), expires_at: new Date(now.getTime() + DRAFT_TTL_MS).toISOString(),
      }, by)
      if (messageId) this.store.updateDraft(id, { message_id: messageId })
      const draft = this.store.draft(id)!
      this.ports.broadcast({ type: "channels_draft", draft })
      this.broadcastRoom(r.id)
      const what = kind === "send" ? `"${text.slice(0, 160)}"` : kind === "edit" ? `edit: "${targetRow!.text.slice(0, 60)}" → "${text.slice(0, 80)}"` : kind === "delete" ? `delete: "${targetRow!.text.slice(0, 100)}"` : `react ${args.react}`
      this.ports.needsYou({ key: `draft:${id}`, title: `${agent.name} · draft in ${r.name}`, body: what, agent: agent.id, actions: [{ id: "send", label: "Send" }, { id: "drop", label: "Drop" }] })
      this.ports.note(agent.id, `Draft ${id} in ${r.name} is waiting for ${this.ports.ownerName()}.`, { kind: "draft", room_id: r.id, room_name: r.name, service: a.service, draft_id: id })
      const label = kind === "send" ? "Draft" : kind === "edit" ? "Edit" : kind === "delete" ? "Delete" : "Reaction"
      return { ok: true, value: { json: { status: "draft", draft: id, room: r.id, waiting_for: OWNER_USER }, human: `${label} ${id} is waiting for ${this.ports.ownerName()}. You'll hear in your inbox when they send, edit or drop it.` } }
    }

    const op = kind === "send" ? { kind, text, reply_to: replyRow, files, convo } as const
      : kind === "edit" ? { kind, target: targetRow!, text } as const
      : kind === "delete" ? { kind, target: targetRow! } as const
      : { kind, target: targetRow!, emoji: String(args.react) } as const
    const res = await this.perform(a, r, op, by, { asAgent: true })
    if (!res.ok) return res
    const m = res.value.message
    this.broadcastRoom(r.id)
    if (kind === "send") {
      this.ports.note(agent.id, `Sent in ${r.name}: ${text}`, { kind: "sent", room_id: r.id, room_name: r.name, service: a.service, message_id: m.id, approved_by_owner: false, text })
      return { ok: true, value: { json: { status: "sent", message: m.id, room: r.id, signed: a.sign_replies }, human: `Sent to ${r.name} (${m.id}).` } }
    }
    if (kind === "edit") this.ports.note(agent.id, `Edited in ${r.name}`, { kind: "edited", room_id: r.id, room_name: r.name, service: a.service, message_id: m.id, old_text: targetRow!.text, new_text: text })
    const verb = kind === "edit" ? "Edited" : kind === "delete" ? "Deleted" : "Reacted to"
    return { ok: true, value: { json: { status: "sent", message: m.id, room: r.id, signed: false }, human: `${verb} ${m.id} in ${r.name}.` } }
  }

  /** The bare CLI outside any session is the owner: every room, and `room send` is his composer. */
  /** `--file` paths from the CLI (read with the caller's own access, as `attach` does) become file-store ids. */
  private async ingestPaths(args: Record<string, unknown>): Promise<OpResult<Record<string, unknown>>> {
    if (!Array.isArray(args.paths) || !args.paths.length) return { ok: true, value: args }
    const ids: string[] = []
    for (const p of args.paths.map(String)) {
      try { statSync(p) } catch { return fail("not_found", `no file ${p}`) }
      ids.push(await this.ports.files.put(p, { name: basename(p) }))
    }
    const { paths: _p, ...rest } = args
    return { ok: true, value: { ...rest, files: [...(Array.isArray(args.files) ? args.files.map(String) : []), ...ids] } }
  }

  async ownerOp(op: string, args: Record<string, unknown>, by: Actor): Promise<OpResult<{ json: unknown; human: string }>> {
    const ing = await this.ingestPaths(args); if (!ing.ok) return ing
    args = ing.value
    const all = this.store.rooms()
    const resolve = (q: unknown): OpResult<RoomRow> => {
      if (typeof q !== "string" || !q) return fail("usage", "give a ROOM")
      const exact = all.filter((r) => r.id === q || r.handle === q)
      if (exact.length === 1) return { ok: true, value: exact[0]! }
      const lower = q.toLowerCase()
      const named = all.filter((r) => r.name.toLowerCase().startsWith(lower) || (q.length >= 4 && r.id.startsWith(q)))
      if (named.length === 1) return { ok: true, value: named[0]! }
      if (named.length > 1 || exact.length > 1) return fail("ambiguous", `'${q}' matches ${[...exact, ...named].map((r) => `${r.id} (${r.name}, ${this.ports.sessions.get(r.agent)?.name ?? "?"})`).join(", ")}`)
      return fail("not_found", `no room '${q}'`, "supermux room ls lists them")
    }
    if (op === "room_ls") {
      if (typeof args.room === "string" && args.room) {
        const r = resolve(args.room); if (!r.ok) return r
        return this.roomLs(r.value.agent, r.value.id)
      }
      const rows = all.map((r) => ({ ...this.lsRow(r), agent: r.agent, agent_name: this.ports.sessions.get(r.agent)?.name ?? "(gone)" }))
      return { ok: true, value: { json: rows, human: roomLsHuman(rows as RoomLsRow[]) } }
    }
    if (op === "room_read") {
      const r = resolve(args.room); if (!r.ok) return r
      return this.roomRead(r.value.agent, { ...args, room: r.value.id, peek: true })
    }
    if (op === "room_send") {
      const r = resolve(args.room); if (!r.ok) return r
      const str = (k: string) => (typeof args[k] === "string" && args[k] ? String(args[k]) : undefined)
      if (str("replace") || str("withdraw")) return fail("owner_only", "--replace and --withdraw are for an Agent's own drafts; use the app's Send or Drop")
      const text = str("text")
      const body: OwnerSendBody = str("react") ? { react: { message: str("reply") ?? "", emoji: str("react")! } }
        : str("edit") ? { edit: { message: str("edit")!, text: text ?? "" } }
        : str("delete") ? { delete: { message: str("delete")! } }
        : { ...(text ? { text } : {}), ...(str("reply") ? { reply_to: str("reply") } : {}), ...(Array.isArray(args.files) ? { files: args.files.map(String) } : {}) }
      const res = await this.ownerSend(r.value.id, body, by)
      if (!res.ok) return res
      return { ok: true, value: { json: { status: "sent", message: res.value.message.id, room: r.value.id, signed: false }, human: `Sent to ${r.value.name} (${res.value.message.id}).` } }
    }
    return fail("usage", `unknown room op ${op}`)
  }

  // ==== owner ops (the apps, bare CLI) ===============================================================================

  services(): ServiceInfo[] {
    const has = (s: Service) => this.connectors.has(s)
    const info = (service: Service, how: ServiceInfo["how"], connect: ServiceInfo["connect"], fields: ServiceInfo["fields"], risk: string | null): ServiceInfo =>
      ({ service, how, available: has(service), why_not: has(service) ? null : "not available on this computer yet", connect, fields, risk })
    return [
      info("whatsapp", "linked_number", "qr_or_phone", [], "Linking a number breaks WhatsApp's terms and numbers do get banned. Use a spare number; supermux never starts chats and asks first by default."),
      info("whatsapp_business", "business_api", "secrets", [
        { key: "phone_number_id", label: "Phone number ID", secret: false }, { key: "waba_id", label: "WhatsApp Business account ID", secret: false },
        { key: "token", label: "Access token", secret: true }, { key: "app_secret", label: "App secret", secret: true }], "Meta bills per message, and its rules limit general-purpose AI assistants."),
      info("email", "imap", "secrets", [
        { key: "address", label: "Email address", secret: false, placeholder: "you@example.com" }, { key: "imap_host", label: "IMAP server", secret: false },
        { key: "smtp_host", label: "SMTP server", secret: false }, { key: "password", label: "App password", secret: true }], null),
      info("telegram", "bot", "secrets", [{ key: "token", label: "Bot token (from @BotFather)", secret: true }], null),
      ...(has("loopback") ? [info("loopback", "loopback", "secrets", [], null)] : []),
    ]
  }

  snapshot(): ChannelsSnapshot {
    const accounts = this.store.accounts()
    const caps: Record<string, ConnectorCapabilities> = {}
    for (const a of accounts) { const c = this.caps(a); if (c) caps[a.id] = c }
    return {
      services: this.services(),
      accounts: accounts.map((a) => this.publicAccount(a)),
      rooms: this.store.rooms().map((r) => this.publicRoom(r)),
      drafts: this.store.drafts({ state: "waiting" }),
      requests: this.store.requests("waiting").map((q) => this.publicRequest(q)),
      capabilities: caps,
    }
  }

  async createAccount(body: CreateAccountBody, by: Actor): Promise<OpResult<ReturnType<ChannelsCore["publicAccount"]>>> {
    if (!body || typeof body.service !== "string" || typeof body.how !== "string" || typeof body.label !== "string" || !body.label.trim()) return fail("usage", "service, how and label are required")
    const svc = this.services().find((s) => s.service === body.service && s.how === body.how)
    if (!svc) return fail("usage", `unknown service ${body.service}/${body.how}`)
    if (!svc.available) return fail("unsupported", `${SERVICE_NAME[body.service]} ${svc.why_not}`)
    const id = newId("a")
    const secrets = body.secrets ?? {}
    try {
      for (const [k, v] of Object.entries(secrets)) if (typeof v === "string" && v) await this.ports.secrets.put(SECRET_PREFIX(id, k), v)
    } catch (err) { return fail("service_error", `could not store the account's secrets: ${(err as Error)?.message ?? err}`) }
    const a = this.store.createAccount({
      id, service: body.service, how: body.how, label: body.label.trim(), address_masked: "", status: "connecting", status_detail: null,
      own_identity: body.how === "linked_number" ? (body.own_identity ?? true) : body.how === "loopback" ? (body.own_identity ?? false) : false, read_receipts: false, sign_replies: true,
      scope: body.scope ?? "private", owner: OWNER_USER, created_by: by, self_ref: null,
      config: { ...(body.config ?? {}), secret_keys: Object.keys(secrets) },
    })
    await this.openOnConnector(a)
    this.broadcastAccount(id)
    return { ok: true, value: this.publicAccount(this.store.account(id)!) }
  }

  async updateAccount(id: string, patch: AccountPatch, by: Actor): Promise<OpResult<ReturnType<ChannelsCore["publicAccount"]>>> {
    const a = this.store.account(id); if (!a) return fail("not_found", "no such account")
    if (patch.secrets) {
      const keys = new Set((a.config.secret_keys as string[] | undefined) ?? [])
      try {
        for (const [k, v] of Object.entries(patch.secrets)) if (typeof v === "string" && v) { await this.ports.secrets.put(SECRET_PREFIX(id, k), v); keys.add(k) }
      } catch (err) { return fail("service_error", `could not store the account's secrets: ${(err as Error)?.message ?? err}`) }
      this.store.updateAccount(id, { config: { ...a.config, secret_keys: [...keys] } }, by)
    }
    this.store.updateAccount(id, {
      ...(typeof patch.label === "string" && patch.label.trim() ? { label: patch.label.trim() } : {}),
      ...(typeof patch.read_receipts === "boolean" ? { read_receipts: patch.read_receipts } : {}),
      ...(typeof patch.sign_replies === "boolean" ? { sign_replies: patch.sign_replies } : {}),
      ...(patch.scope === "private" || patch.scope === "team" ? { scope: patch.scope } : {}),
      // Only a linked number can be the owner's own identity; a bot, a business number or a mailbox alias never is.
      ...(typeof patch.own_identity === "boolean" && (a.how === "linked_number" || a.how === "loopback") ? { own_identity: patch.own_identity } : {}),
    }, by)
    if ((patch.scope === "private" || patch.scope === "team") && patch.scope !== a.scope) {
      for (const r of this.store.rooms({ account: id })) { this.store.updateRoom(r.id, { scope: patch.scope }, by); this.broadcastRoom(r.id) }
    }
    const c = this.connectors.get(a.service)
    if (patch.disabled === true && a.status !== "disabled") {
      this.store.updateAccount(id, { status: "disabled", status_detail: null }, by)
      await c?.closeAccount(id).catch(() => {})
    } else if (patch.disabled === false && a.status === "disabled") {
      this.store.updateAccount(id, { status: "reconnecting", status_detail: null }, by)
      await this.openOnConnector(this.store.account(id)!)
    } else if (patch.secrets && c) {
      await c.closeAccount(id).catch(() => {}); await this.openOnConnector(this.store.account(id)!)
    }
    this.broadcastAccount(id)
    return { ok: true, value: this.publicAccount(this.store.account(id)!) }
  }

  async deleteAccount(id: string, opts: { deleteMessages: boolean }, _by: Actor): Promise<OpResult<{ ok: true }>> {
    const a = this.store.account(id); if (!a) return fail("not_found", "no such account")
    await this.connectors.get(a.service)?.closeAccount(id, { forget: true }).catch(() => {})
    for (const k of (a.config.secret_keys as string[] | undefined) ?? []) await this.ports.secrets.delete(SECRET_PREFIX(id, k)).catch(() => {})
    const rooms = this.store.rooms({ account: id })
    if (!opts.deleteMessages && rooms.length) {
      // Keep history only when asked; rooms cascade with the account, so history can't outlive it. Say so.
      this.ports.log.info("channels_account_removed_with_history", { account: id, rooms: rooms.length })
    }
    this.store.deleteAccount(id)
    for (const r of rooms) this.ports.broadcast({ type: "channels_room_removed", id: r.id })
    this.ports.broadcast({ type: "channels_account_removed", id })
    return { ok: true, value: { ok: true } }
  }

  async login(id: string, method: { method: "qr" } | { method: "phone"; phone: string } | { method: "secrets" }): Promise<OpResult<{ ok: true }>> {
    const a = this.store.account(id); if (!a) return fail("not_found", "no such account")
    const c = this.connectors.get(a.service); if (!c) return fail("unsupported", `${SERVICE_NAME[a.service]} isn't available on this computer`)
    const m = method.method === "phone" ? { kind: "phone" as const, phone: method.phone } : { kind: method.method === "qr" ? "qr" as const : "secrets" as const }
    const r = await c.login(id, m)
    if (!r.ok) return { ok: false, code: r.code, error: r.message }
    return { ok: true, value: { ok: true } }
  }

  async chats(id: string): Promise<OpResult<Array<ChatInfo & { room_id: string | null }>>> {
    const a = this.store.account(id); if (!a) return fail("not_found", "no such account")
    const c = this.connectors.get(a.service); if (!c) return fail("unsupported", `${SERVICE_NAME[a.service]} isn't available on this computer`)
    const r = await c.listChats(id)
    if (!r.ok) return { ok: false, code: r.code, error: r.message }
    return { ok: true, value: r.value.map((ch) => ({ ...ch, room_id: this.store.roomByChat(id, ch.chat_ref)?.id ?? null })) }
  }

  async templates(id: string): Promise<OpResult<{ templates: Array<{ name: string; language: string; category?: string; params: number }> }>> {
    const a = this.store.account(id); if (!a) return fail("not_found", "no such account")
    const c = this.connectors.get(a.service)
    if (!c?.templates) return fail("unsupported", `${SERVICE_NAME[a.service]} has no templates`)
    const r = await c.templates(id)
    return r.ok ? { ok: true, value: { templates: r.value } } : { ok: false, code: r.code, error: r.message }
  }

  async setupInfo(id: string): Promise<OpResult<{ setup: object | null }>> {
    const a = this.store.account(id); if (!a) return fail("not_found", "no such account")
    const c = this.connectors.get(a.service)
    return { ok: true, value: { setup: c?.setupInfo ? (await c.setupInfo(id)) ?? null : null } }
  }

  /** The public webhook of an account (no device auth; the connector verifies the service's signature). */
  async webhook(service: string, account: string, req: Request): Promise<Response> {
    const a = this.store.account(account)
    const c = a && a.service === service ? this.connectors.get(a.service) : undefined
    if (!a || !c?.webhook) return new Response("not found", { status: 404 })
    return c.webhook(account, req)
  }

  createRoom(body: CreateRoomBody, by: Actor): OpResult<ReturnType<ChannelsCore["publicRoom"]>> {
    if (!body || typeof body.account_id !== "string" || typeof body.chat_ref !== "string" || typeof body.agent !== "string") return fail("usage", "account_id, chat_ref and agent are required")
    const a = this.store.account(body.account_id); if (!a) return fail("not_found", "no such account")
    const agent = this.ports.sessions.get(body.agent)
    if (!agent) return fail("not_found", "no such Agent")
    if (!agent.isAgent) return fail("not_an_agent", `${agent.name} is not an Agent; only Agents have rooms`)
    if (this.store.roomByChat(a.id, body.chat_ref)) return fail("usage", "that chat is already a room")
    const kind = body.kind ?? (body.chat_ref === "*" ? "anyone" : "group")
    const v = this.validateRules(body)
    if (!v.ok) return v
    const d = defaultRoomRules(kind)
    const name = (body.name ?? "").trim() || (kind === "anyone" ? "Anyone who writes in" : body.chat_ref)
    const taken = new Set(this.store.rooms({ agent: agent.id }).map((r) => r.handle))
    const r = this.store.createRoom({
      id: newId("r"), handle: makeHandle(name, taken), account_id: a.id, name, kind, chat_ref: body.chat_ref, agent: agent.id,
      looks: body.looks ?? d.looks, summary_at: body.summary_at ?? (body.looks === "schedule" || (!body.looks && d.looks === "schedule") ? ["18:00"] : []),
      may: body.may ?? d.may, who: body.who ?? d.who, people: body.people ?? [], trigger_word: blankToNull(body.trigger_word),
      people_count: body.people_count ?? null, retention_days: DEFAULT_RETENTION_DAYS,
      joined_at: this.now().toISOString(), scope: a.scope, owner: a.owner, created_by: by, self_chat: body.is_self === true,
    })
    this.broadcastRoom(r.id)
    void this.syncChats(a.id)
    return { ok: true, value: this.publicRoom(r) }
  }

  private validateRules(p: RoomPatch | CreateRoomBody): OpResult<void> {
    if (p.looks !== undefined && !["every", "mention", "schedule"].includes(p.looks)) return fail("usage", "looks must be every | mention | schedule")
    if (p.may !== undefined && !["ask", "send", "never"].includes(p.may)) return fail("usage", "may must be ask | send | never")
    if (p.who !== undefined && !["me", "everyone", "people"].includes(p.who)) return fail("usage", "who must be me | everyone | people")
    if (p.summary_at !== undefined && (!Array.isArray(p.summary_at) || !p.summary_at.every((t) => typeof t === "string" && isValidTime(t)))) return fail("usage", "summary_at must be HH:MM times")
    if (p.people !== undefined && (!Array.isArray(p.people) || !p.people.every((x) => typeof x === "string"))) return fail("usage", "people must be sender refs")
    return { ok: true, value: undefined }
  }

  updateRoom(id: string, patch: RoomPatch, by: Actor): OpResult<ReturnType<ChannelsCore["publicRoom"]>> {
    const r = this.store.room(id); if (!r) return fail("not_found", "no such room")
    const v = this.validateRules(patch); if (!v.ok) return v
    if (patch.agent !== undefined) {
      const s = this.ports.sessions.get(patch.agent)
      if (!s) return fail("not_found", "no such Agent")
      if (!s.isAgent) return fail("not_an_agent", `${s.name} is not an Agent`)
    }
    if (patch.handle !== undefined) {
      const h = String(patch.handle)
      if (!/^[a-z0-9][a-z0-9-]{0,31}$/.test(h)) return fail("usage", "a handle is lowercase letters, digits and dashes")
      if (this.store.rooms({ agent: patch.agent ?? r.agent }).some((x) => x.id !== id && x.handle === h)) return fail("usage", `${h} is taken`)
    }
    const looks = patch.looks ?? r.looks
    const summary_at = patch.summary_at ?? (looks === "schedule" && !r.summary_at.length ? ["18:00"] : undefined)
    this.store.updateRoom(id, {
      name: patch.name, agent: patch.agent, looks: patch.looks, summary_at, may: patch.may, who: patch.who, people: patch.people,
      ...(typeof patch.self_chat === "boolean" ? { self_chat: patch.self_chat } : {}),
      trigger_word: patch.trigger_word === undefined ? undefined : blankToNull(patch.trigger_word), retention_days: patch.retention_days, handle: patch.handle,
    }, by)
    this.broadcastRoom(id)
    return { ok: true, value: this.publicRoom(this.store.room(id)!) }
  }

  deleteRoom(id: string, _by: Actor): OpResult<{ ok: true }> {
    const r = this.store.room(id); if (!r) return fail("not_found", "no such room")
    this.store.deleteRoom(id)
    void this.syncChats(r.account_id)
    this.ports.broadcast({ type: "channels_room_removed", id })
    return { ok: true, value: { ok: true } }
  }

  messagesForOwner(id: string, q: { before?: string; limit?: number; agentOnly?: boolean }): OpResult<MessagesResponse> {
    const r = this.store.room(id); if (!r) return fail("not_found", "no such room")
    let rows = this.store.messages(id, { ...(q.before ? { before: q.before } : {}), limit: q.limit ?? 50 }).filter((m) => m.state !== "draft")
    const oldest = rows[0]
    const older = oldest && this.store.messages(id, { before: oldest.id, limit: 1 }).length ? oldest.id : null
    if (q.agentOnly) rows = rows.filter((m) => m.from.agent || m.state === "woke" || m.state === "in_summary" || m.draft_id)
    const windows: Record<string, { open_until: string }> = {}
    if (r.kind === "anyone") {
      const byConvo = new Map<string, { open_until: string } | null>()
      for (const m of rows) {
        if (!m.chat_ref) continue
        if (!byConvo.has(m.chat_ref)) byConvo.set(m.chat_ref, this.windowFor(r, m.chat_ref))
        const w = byConvo.get(m.chat_ref)
        if (w) windows[m.id] = w
      }
    }
    return { ok: true, value: { room: this.publicRoom(r), messages: rows.map((m) => this.publicMessage(m)), drafts: this.store.drafts({ room: id, state: "waiting" }), older, floor: this.floorOf(r), window: r.kind === "anyone" ? null : this.windowFor(r, null), windows } }
  }

  /** The owner's composer. The room's `may` doesn't bind him; the service's limits do. His messages are context for
   * the Agent and wake it only through the three doors (a reply to it, or its trigger word on his own identity). */
  async ownerSend(id: string, body: OwnerSendBody, by: Actor): Promise<OpResult<{ message: RoomMessage }>> {
    const r = this.store.room(id); if (!r) return fail("not_found", "no such room")
    const a = this.store.account(r.account_id)!
    const pick = (mid: string | undefined) => { const m = mid ? this.store.message(mid) : null; return m && m.room_id === r.id ? m : null }
    if (body.react) {
      const t = pick(body.react.message); if (!t) return fail("not_found", "no such message")
      const res = await this.perform(a, r, { kind: "react", target: t, emoji: body.react.emoji }, by, { asAgent: false })
      return res.ok ? { ok: true, value: { message: this.publicMessage(res.value.message) } } : res
    }
    if (body.edit || body.delete) {
      const t = pick(body.edit?.message ?? body.delete?.message); if (!t) return fail("not_found", "no such message")
      if (!t.from.owner || t.state !== "sent") return fail("read_only", "you can only change your own sent messages here")
      const res = body.edit
        ? await this.perform(a, r, { kind: "edit", target: t, text: body.edit.text }, by, { asAgent: false })
        : await this.perform(a, r, { kind: "delete", target: t }, by, { asAgent: false })
      return res.ok ? { ok: true, value: { message: this.publicMessage(res.value.message) } } : res
    }
    if (body.template) {
      const t = body.template
      if (typeof t.name !== "string" || typeof t.language !== "string") return fail("usage", "template needs name and language")
      const replyT = body.reply_to ? pick(body.reply_to) : null
      const convoT = r.kind === "anyone" ? (replyT?.chat_ref ?? null) : null
      if (r.kind === "anyone" && !convoT) return fail("usage", "reply to a message so the template goes to that conversation")
      if (!this.caps(a, convoT ?? r.chat_ref)?.templates) return fail("unsupported", `${SERVICE_NAME[a.service]} has no templates`)
      const res = await this.perform(a, r, { kind: "send", text: "", reply_to: replyT, files: [], convo: convoT, template: { name: t.name, language: t.language, ...(Array.isArray(t.params) ? { params: t.params.map(String) } : {}) } }, by, { asAgent: false })
      return res.ok ? { ok: true, value: { message: this.publicMessage(res.value.message) } } : res
    }
    const text = typeof body.text === "string" ? body.text : ""
    if (!text.trim() && !body.files?.length) return fail("usage", "nothing to send")
    const replyRow = body.reply_to ? pick(body.reply_to) : null
    if (body.reply_to && !replyRow) return fail("not_found", "no such message")
    const convo = r.kind === "anyone" ? (replyRow?.chat_ref ?? null) : null
    if (r.kind === "anyone" && !convo) return fail("usage", "reply to a message so it goes to that conversation")
    let files: RoomFile[] = []
    if (body.files?.length) {
      const fr = await this.resolveFiles(body.files); if (!fr.ok) return fr
      const ck = this.checkFiles(a, fr.value.files, fr.value.sizes); if (!ck.ok) return ck
      files = fr.value.files
    }
    const res = await this.perform(a, r, { kind: "send", text, reply_to: replyRow, files, convo }, by, { asAgent: false })
    if (!res.ok) return res
    // The owner's own message reaches the Agent only through a door: a reply to the Agent, or the trigger word.
    const agent = this.ports.sessions.get(r.agent)
    const decision = decideWake({ room: r, account: a, agentName: agent?.name ?? "Agent", msg: { text, mentions: [], sender: { ref: "owner", name: "owner", is_self: true } }, senderRef: "owner", fromOwner: true, replyTo: replyRow ? (replyRow.from.agent ? "agent" : "other") : null })
    let m = res.value.message
    if (decision.state === "woke") {
      m = this.store.updateMessage(m.id, { wakes_via: decision.via })!
      this.queueWake(r.id, m.id)
    }
    return { ok: true, value: { message: this.publicMessage(m) } }
  }

  async draftSend(id: string, editedText: string | undefined, by: Actor): Promise<OpResult<{ draft: Draft; message: RoomMessage | null }>> {
    const d = this.store.draft(id); if (!d) return fail("not_found", "no such draft")
    if (d.state !== "waiting") return fail("draft_closed", `${d.id} was already ${d.state}`)
    const r = this.store.room(d.room_id)!; const a = this.store.account(r.account_id)!
    const text = typeof editedText === "string" && editedText.trim() ? editedText : d.text
    // Claim it first, so a second tap (or another device) can't send it twice.
    if (!this.store.closeDraft(d.id, "sent", by)) return fail("draft_closed", `${d.id} is no longer waiting`)
    this.store.updateDraft(d.id, { sent_text: text })
    this.ports.clearNeedsYou?.(`draft:${d.id}`)
    const target = d.target ? this.store.message(d.target) : null
    const reply = d.reply_to ? this.store.message(d.reply_to) : null
    const op = d.kind === "send" ? { kind: "send" as const, text, reply_to: reply, files: d.files, convo: d.message_id ? this.store.message(d.message_id)?.chat_ref ?? null : null }
      : !target ? null
      : d.kind === "edit" ? { kind: "edit" as const, target, text }
      : d.kind === "delete" ? { kind: "delete" as const, target }
      : { kind: "react" as const, target, emoji: text }
    if (!op) {
      this.store.updateDraft(d.id, { state: "failed", reason: "the message it changes is gone" })
      return fail("not_found", "the message this draft changes is gone")
    }
    const agent = this.ports.sessions.get(d.agent)
    const agentBy: Actor = { kind: "session", session: d.agent, name: agent?.name ?? "Agent", for: r.owner }
    const res = await this.perform(a, r, op, agentBy, { asAgent: true, ...(d.kind === "send" && d.message_id ? { existingRow: d.message_id } : {}) })
    if (!res.ok) {
      const failed = this.store.updateDraft(d.id, { state: "failed", reason: res.error })!
      this.ports.broadcast({ type: "channels_draft", draft: failed })
      this.tellAgentDraftResult(failed, "failed")
      return res
    }
    // Record that the owner approved it (and edited it, if he did).
    const msg = this.store.updateMessage(res.value.message.id, { sent_by: agentBy })!
    const done = this.store.updateDraft(d.id, { message_id: msg.id })!
    this.ports.broadcast({ type: "channels_draft", draft: done })
    this.broadcastRoom(r.id)
    this.tellAgentDraftResult(done, "sent")
    return { ok: true, value: { draft: done, message: this.publicMessage(msg) } }
  }

  draftDrop(id: string, reason: string | undefined, by: Actor): OpResult<{ draft: Draft }> {
    const d = this.store.draft(id); if (!d) return fail("not_found", "no such draft")
    if (!this.store.closeDraft(d.id, "dropped", by, { reason: reason ?? null })) return fail("draft_closed", `${d.id} was already ${this.store.draft(id)!.state}`)
    if (d.message_id) this.updateMessage(d.message_id, { state: "dropped" })
    const done = this.store.draft(id)!
    this.ports.broadcast({ type: "channels_draft", draft: done })
    this.ports.clearNeedsYou?.(`draft:${d.id}`)
    this.broadcastRoom(d.room_id)
    this.tellAgentDraftResult(done, "dropped")
    return { ok: true, value: { draft: done } }
  }

  async requestApprove(id: string, agentOverride: string | undefined, by: Actor): Promise<OpResult<{ request: ReturnType<ChannelsCore["publicRequest"]>; room: ReturnType<ChannelsCore["publicRoom"]> }>> {
    const q = this.store.request(id); if (!q) return fail("not_found", "no such request")
    if (q.state !== "waiting") return fail("draft_closed", `request ${id} was already ${q.state}`)
    const a = this.store.account(q.account_id)!
    let room: RoomRow | null = "room_id" in q.lands && !agentOverride ? this.store.room(q.lands.room_id) : null
    let convo: string | null = null
    if (room) convo = q.chat_ref
    else {
      const agentId = agentOverride || q.lands.agent
      if (!agentId) return fail("usage", "pick the Agent who answers them", "approve with an agent")
      const s = this.ports.sessions.get(agentId)
      if (!s || !s.isAgent) return fail("not_an_agent", "pick an Agent for them")
      const made = this.createRoom({ account_id: a.id, chat_ref: q.chat_ref, agent: agentId, name: q.sender.name, kind: "direct" }, by)
      if (!made.ok) return made
      room = this.store.room(made.value.id)!
    }
    if (!this.store.closeRequest(id, "approved", by)) return fail("draft_closed", "request is no longer waiting")
    this.ports.clearNeedsYou?.(`request:${id}`)
    for (const held of q.held as InboundRoomMessage[]) {
      if (!this.store.messageByExt(room.id, held.ext_id)) await this.storeInbound(a, room, held, q.sender.ref, convo)
    }
    const done = this.publicRequest(this.store.request(id)!)
    this.ports.broadcast({ type: "channels_request", request: done })
    return { ok: true, value: { request: done, room: this.publicRoom(room) } }
  }

  requestIgnore(id: string, by: Actor): OpResult<{ request: ReturnType<ChannelsCore["publicRequest"]> }> {
    const q = this.store.request(id); if (!q) return fail("not_found", "no such request")
    if (!this.store.closeRequest(id, "ignored", by)) return fail("draft_closed", `request ${id} was already ${q.state}`)
    this.ports.clearNeedsYou?.(`request:${id}`)
    const done = this.publicRequest(this.store.request(id)!)
    this.ports.broadcast({ type: "channels_request", request: done })
    return { ok: true, value: { request: done } }
  }

  summaries(room: string): OpResult<{ runs: ReturnType<ChannelsStore["runs"]> }> {
    if (!this.store.room(room)) return fail("not_found", "no such room")
    return { ok: true, value: { runs: this.store.runs(room) } }
  }

  /** The context buffer an Agent gets in mention rooms: the last CONTEXT_BUFFER messages (wake text uses 5). */
  contextFor(room: string): RoomMessage[] { return this.store.messages(room, { limit: CONTEXT_BUFFER }).map((m) => this.publicMessage(m)) }
}

function kindOf(mime: string | undefined, name: string): FileKind {
  const m = mime ?? ""
  if (m.startsWith("image/")) return "photo"
  if (m.startsWith("video/")) return "video"
  if (m === "audio/ogg" || /\.(ogg|opus)$/i.test(name)) return "voice"
  if (m.startsWith("audio/")) return "audio"
  return "document"
}

/** The socket op adapter: `supermux room …` from a session (an Agent) or the operator socket (the owner). */
export async function handleRoomOp(core: ChannelsCore, sessionId: string | null, name: string, args: Record<string, unknown> | undefined, owner: Actor): Promise<{ ok: boolean; value?: unknown; error?: string; code?: string; hint?: string }> {
  const a = args ?? {}
  const r = sessionId === null ? await core.ownerOp(name, a, owner) : await core.agentOp(sessionId, name, a)
  if (r.ok) return { ok: true, value: r.value }
  return { ok: false, error: r.error, code: r.code, ...(r.hint ? { hint: r.hint } : {}), ...(r.retry_after_sec ? { value: { retry_after_sec: r.retry_after_sec } } : {}) }
}

/** Email: an Agent's mail goes out From its plus-alias (you+miso@…), so replies come back as its mention. */
function emailAlias(address: string, agentName: string): { from_alias?: string } {
  try { return address ? { from_alias: plusAlias(address, agentName) } : {} } catch { return {} }
}

/** A cleared trigger word ("" or spaces) means the default ("<Agent>,"), never "no word". */
function blankToNull(v: string | null | undefined): string | null { return typeof v === "string" && v.trim() ? v.trim() : null }

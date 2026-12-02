/**
 * #185 — the WhatsApp Business (Cloud API) connector for Channels.
 *
 * One connector serves every Business account. An account is one business phone number:
 *   config  { phone_number_id, waba_id?, graph_version? }
 *   secrets { access_token, app_secret, verify_token }
 *
 * Inbound comes through Meta's webhook, which the broker mounts on its public origin and hands to
 * `webhook()`: GET is the subscription handshake, POST is verified against the app secret's HMAC
 * BEFORE anything is parsed. Outbound goes through the Graph API.
 *
 * What the service allows (checked against Meta's docs on 2026-12-02):
 *  - text, media, replies, reactions, read receipts + typing; templates outside the 24-hour window;
 *  - NO edit and NO delete of a sent message (the API has neither; user edit/revoke webhooks exist
 *    only for Coexistence numbers, and we pass them through);
 *  - one-to-one only: no groups, so no mentions; "Mentioned" here is a reply to the account's message.
 *
 * The connector knows nothing about Agents or rooms. It never reports success for work it did not do.
 */
import { randomBytes } from "crypto"
import { mkdirSync, readFileSync, renameSync, writeFileSync } from "fs"
import { join } from "path"
import type {
  Connector, ConnectorAccount, ConnectorCapabilities, ConnectorEvent, ConnectorResult, ConnectorSend, InboundRoomMessage,
} from "../../core/channels/connector"
import type { ChatInfo, FileKind } from "../../core/channels/types"
import { makeLogger } from "../../shared/log"
import { extFromMime } from "../../core/files/mime"
import { GRAPH_ERROR, GraphClient, GraphError, type GraphMediaType, type TemplateComponent } from "./graph-api"
import { parseNotification, verifyMetaSignature, verifySubscription, type WabInboundMessage, type WabStatus } from "./webhook"
import { SERVICE_WINDOW_MS, ServiceWindows } from "./window"
import { channelsHookUrl } from "../web/channels-hook"

const log = makeLogger("channels/whatsapp-business")

/** The chat ref of the account's "anyone who writes in" room. Customer chats use their wa_id. */
export const ANYONE_CHAT = "*"

/** Meta's per-type upload limits (Cloud API media reference, Dec 2026). */
export const MEDIA_LIMITS: Record<GraphMediaType, number> = {
  image: 5 * 1024 * 1024,
  audio: 16 * 1024 * 1024,
  video: 16 * 1024 * 1024,
  document: 100 * 1024 * 1024,
  sticker: 500 * 1024,
}

const KIND_TO_GRAPH: Record<FileKind, GraphMediaType> = {
  photo: "image", document: "document", voice: "audio", audio: "audio", video: "video", sticker: "sticker",
}

export const CAPABILITIES: ConnectorCapabilities = {
  edit: { supported: false, window_sec: null },
  delete: { supported: false, window_sec: null },
  react: true,
  reply: true,
  threads: false,
  groups: false,
  mentions: false,
  files: { kinds: ["photo", "document", "voice", "audio", "video", "sticker"], max_bytes: MEDIA_LIMITS.document },
  reply_window_sec: SERVICE_WINDOW_MS / 1000,
  read_receipts: true,
  send_rate: null,
  instant: true,
}

/** Template send, until the contract carries it on ConnectorSend (asked of Core). */
export interface TemplateRequest { name: string; language: string; params?: string[] }

/** A delivery update for one of our sends (Meta reports failures asynchronously). */
export interface DeliveryEvent {
  type: "delivery"
  account: string
  chat: string
  ext_id: string
  state: "sent" | "delivered" | "read" | "failed"
  at: string
  error?: { code: "window_closed" | "rate_limited" | "service_error" | "logged_out" | "not_found"; message: string }
}

export type WabConnectorEvent = ConnectorEvent | DeliveryEvent

interface Served {
  acc: ConnectorAccount
  client: GraphClient
  phoneNumberId: string
  wabaId?: string
  appSecret: string
  verifyToken: string
  /** Digits of the business's own number, learned at login; context.from on a reply to us equals it. */
  selfNumber?: string
  windows: ServiceWindows
  /** Customer → last seen display name, for the room picker. */
  names: Record<string, string>
  /** wamids we sent, so a customer's reply to one is "a reply to the Agent". Bounded. */
  sent: Set<string>
  /** wamids already handled: Meta retries a webhook for up to 7 days. Bounded. */
  seen: Set<string>
}

/** What Settings shows for Meta's webhook configuration. */
export interface WabSetupInfo {
  /** undefined while this broker has no public URL (no relay and no MUX_WEB_PUBLIC_URL). */
  callback_url?: string
  verify_token: string
  /** The webhook field to subscribe to. */
  fields: string[]
}

export interface WhatsAppBusinessConnectorOpts {
  /** The broker's public origin (relay URL), for the callback URL shown in Settings. */
  publicOrigin?: () => string | undefined
  graphBaseUrl?: string
  fetchImpl?: typeof fetch
  now?: () => number
}

const BOUND = 5000
function remember(set: Set<string>, id: string): void {
  set.add(id)
  if (set.size > BOUND) for (const k of set) { set.delete(k); if (set.size <= BOUND * 0.8) break }
}

export function maskNumber(digits: string): string {
  const d = digits.replace(/\D/g, "")
  if (d.length < 6) return d ? `+${d.slice(0, 1)}··` : "unknown"
  return `+${d.slice(0, 2)} ${d.slice(2, 3)}·· ··· ${d.slice(-2)}`
}

export class WhatsAppBusinessConnector implements Connector {
  readonly service = "whatsapp_business" as const

  /** Narrows a registry entry to this connector (main.ts wires the webhook and public origin with it). */
  static is(c: unknown): c is WhatsAppBusinessConnector { return c instanceof WhatsAppBusinessConnector }
  private readonly accounts = new Map<string, Served>()
  private readonly handlers: Array<(ev: WabConnectorEvent) => void> = []
  private readonly now: () => number

  constructor(private opts: WhatsAppBusinessConnectorOpts = {}) {
    this.now = opts.now ?? Date.now
  }

  capabilities(_account: string): ConnectorCapabilities { return CAPABILITIES }

  /** The broker sets this once it knows its public origin (the relay URL can change while it runs). */
  setPublicOrigin(fn: () => string | undefined): void { this.opts.publicOrigin = fn }

  async start(): Promise<void> {}
  async stop(): Promise<void> { for (const id of [...this.accounts.keys()]) await this.closeAccount(id) }

  /** `delivery` events are emitted too; the contract adds them (asked of Core), until then handlers may ignore them. */
  on(_event: "event", handler: (ev: ConnectorEvent) => void): void { this.handlers.push(handler as (ev: WabConnectorEvent) => void) }

  private emit(ev: WabConnectorEvent): void {
    for (const h of this.handlers) {
      try { h(ev) } catch (err: any) { log.error("handler_threw", { err: err?.message ?? String(err) }) }
    }
  }

  // ── accounts ────────────────────────────────────────────────────────────

  async openAccount(acc: ConnectorAccount): Promise<void> {
    if (this.accounts.has(acc.id)) return
    const phoneNumberId = String(acc.config.phone_number_id ?? "")
    const accessToken = acc.secrets.token ?? acc.secrets.access_token ?? ""
    const appSecret = acc.secrets.app_secret ?? ""
    const missing = [!phoneNumberId && "phone number ID", !accessToken && "access token", !appSecret && "app secret"].filter(Boolean)
    if (missing.length) {
      this.emit({ type: "status", account: acc.id, status: "error", detail: `Missing ${missing.join(", ")}` })
      return
    }
    mkdirSync(acc.data_dir, { recursive: true, mode: 0o700 })
    const state = this.loadState(acc.data_dir)
    // Meta's verify token only proves the subscription is ours; one per account, made here unless the owner gave one.
    const verifyToken = acc.secrets.verify_token || state.verifyToken || randomBytes(18).toString("base64url")
    const served: Served = {
      acc,
      client: new GraphClient({ phoneNumberId, accessToken, baseUrl: this.opts.graphBaseUrl, version: acc.config.graph_version as string | undefined, fetchImpl: this.opts.fetchImpl }),
      phoneNumberId,
      wabaId: acc.config.waba_id ? String(acc.config.waba_id) : undefined,
      appSecret,
      verifyToken,
      selfNumber: state.selfNumber,
      windows: new ServiceWindows(state.windows, () => this.saveState(served)),
      names: state.names ?? {},
      sent: new Set(state.sent ?? []),
      seen: new Set(),
    }
    this.accounts.set(acc.id, served)
    if (state.verifyToken !== verifyToken) this.saveState(served)
    // Prove the credentials now so a bad token shows as a red account, not as a silent failure on the first send.
    await this.check(served)
  }

  async closeAccount(account: string, opts?: { forget?: boolean }): Promise<void> {
    const s = this.accounts.get(account)
    this.accounts.delete(account)
    if (s && !opts?.forget) this.saveState(s)
    // forget: the broker deletes data_dir; Meta holds nothing for us to revoke (the token is the owner's).
  }

  async login(account: string, method: { kind: "qr" } | { kind: "phone"; phone: string } | { kind: "secrets" }): Promise<ConnectorResult<void>> {
    if (method.kind !== "secrets") return { ok: false, code: "unsupported", message: "WhatsApp Business connects with a phone number ID and a token, not a QR code" }
    const s = this.accounts.get(account)
    if (!s) return { ok: false, code: "not_found", message: "account is not open (missing phone number ID, token, app secret or verify token)" }
    const r = await this.check(s)
    return r
  }

  private async check(s: Served): Promise<ConnectorResult<void>> {
    try {
      const info = await s.client.phoneNumber()
      s.selfNumber = info.display_phone_number?.replace(/\D/g, "") || s.selfNumber
      this.saveState(s)
      this.emit({ type: "login", account: s.acc.id, step: "done", address_masked: s.selfNumber ? maskNumber(s.selfNumber) : (info.verified_name ?? "Business number"), self_ref: s.phoneNumberId })
      this.emit({ type: "status", account: s.acc.id, status: "connected", detail: info.verified_name })
      return { ok: true, value: undefined }
    } catch (err) {
      const r = this.fail(s, err)
      this.emit({ type: "login", account: s.acc.id, step: "failed", error: r.message })
      if (r.code !== "logged_out") this.emit({ type: "status", account: s.acc.id, status: "error", detail: r.message })
      return r
    }
  }

  /** The room picker: the whole inbox ("anyone who writes in") plus each customer seen so far. */
  async listChats(account: string): Promise<ConnectorResult<ChatInfo[]>> {
    const s = this.accounts.get(account)
    if (!s) return { ok: false, code: "not_found", message: "account is not open" }
    const snap = s.windows.snapshot()
    const customers: ChatInfo[] = Object.entries(snap)
      .sort((a, b) => b[1].localeCompare(a[1]))
      .map(([waId, last]) => ({ chat_ref: waId, name: s.names[waId] ?? maskNumber(waId), kind: "direct" as const, people_count: 1, last_activity: last }))
    const newest = customers[0]?.last_activity ?? null
    return { ok: true, value: [{ chat_ref: ANYONE_CHAT, name: "Anyone who writes in", kind: "anyone", people_count: null, last_activity: newest }, ...customers] }
  }

  /** The callback URL and verify token to paste into Meta's App Dashboard ▸ WhatsApp ▸ Configuration. */
  setupInfo(account: string): WabSetupInfo | undefined {
    const s = this.accounts.get(account)
    if (!s) return undefined
    const origin = this.opts.publicOrigin?.()
    return { callback_url: origin ? channelsHookUrl(origin, this.service, account) : undefined, verify_token: s.verifyToken, fields: ["messages"] }
  }

  /** The window for one customer, for the composer ("closes in 3 h") and the room's `window`. */
  window(account: string, chat: string): { open: boolean; closes_at?: string } {
    const st = this.accounts.get(account)?.windows.state(chat, this.now())
    return st ? { open: st.open, closes_at: st.closesAt } : { open: false }
  }

  // ── outbound ────────────────────────────────────────────────────────────

  async send(req: ConnectorSend & { template?: TemplateRequest }): Promise<ConnectorResult<{ ext_id: string; at: string }>> {
    const s = this.accounts.get(req.account)
    if (!s) return { ok: false, code: "logged_out", message: "this WhatsApp Business account is not connected" }
    const to = req.chat
    if (!to || to === ANYONE_CHAT) return { ok: false, code: "not_found", message: "a Business message goes to one customer: reply to their message" }
    try {
      if (req.template) {
        const components: TemplateComponent[] | undefined = req.template.params?.length
          ? [{ type: "body", parameters: req.template.params.map((text) => ({ type: "text", text })) }]
          : undefined
        const r = await s.client.sendTemplate(to, { name: req.template.name, language: req.template.language, components })
        return this.sentOk(s, r.message_id)
      }
      const w = s.windows.state(to, this.now())
      if (!w.open) return { ok: false, code: "window_closed", message: windowClosedMessage(w.closesAt) }

      const files = req.files ?? []
      let first: string | undefined
      let captionUsed = false
      for (const f of files) {
        const type = KIND_TO_GRAPH[f.kind] ?? "document"
        const bytes = new Uint8Array(await Bun.file(f.path).arrayBuffer())
        if (bytes.length > MEDIA_LIMITS[type]) {
          return { ok: false, code: "too_large", message: `${f.name} is ${mb(bytes.length)}; WhatsApp takes ${type} files up to ${mb(MEDIA_LIMITS[type])}` }
        }
        const mime = f.mime ?? Bun.file(f.path).type ?? "application/octet-stream"
        const mediaId = await s.client.uploadMedia(bytes, mime, f.name)
        const canCaption = type === "image" || type === "video" || type === "document"
        const caption = !captionUsed && canCaption && req.text ? req.text : undefined
        if (caption) captionUsed = true
        const r = await s.client.sendMedia(to, type, { id: mediaId }, { caption, filename: f.name, replyTo: first ? undefined : req.reply_to })
        this.remember(s, r.message_id)
        first ??= r.message_id
      }
      if (req.text && !captionUsed) {
        const r = await s.client.sendText(to, req.text, { replyTo: first ? undefined : req.reply_to })
        this.remember(s, r.message_id)
        first ??= r.message_id
      }
      if (!first) return { ok: false, code: "service_error", message: "nothing to send" }
      return { ok: true, value: { ext_id: first, at: new Date(this.now()).toISOString() } }
    } catch (err) {
      return this.fail(s, err, to)
    }
  }

  async edit(): Promise<ConnectorResult<{ at: string }>> {
    return { ok: false, code: "unsupported", message: "WhatsApp Business cannot edit a sent message" }
  }

  async delete(): Promise<ConnectorResult<{ at: string }>> {
    return { ok: false, code: "unsupported", message: "WhatsApp Business cannot delete a sent message" }
  }

  async react(account: string, chat: string, ext_id: string, emoji: string): Promise<ConnectorResult<void>> {
    const s = this.accounts.get(account)
    if (!s) return { ok: false, code: "logged_out", message: "this WhatsApp Business account is not connected" }
    const w = s.windows.state(chat, this.now())
    if (!w.open) return { ok: false, code: "window_closed", message: windowClosedMessage(w.closesAt) }
    try {
      await s.client.sendReaction(chat, ext_id, emoji)
      return { ok: true, value: undefined }
    } catch (err) {
      return this.fail(s, err, chat)
    }
  }

  async markRead(account: string, _chat: string, ext_ids: string[]): Promise<ConnectorResult<void>> {
    const s = this.accounts.get(account)
    if (!s) return { ok: false, code: "logged_out", message: "this WhatsApp Business account is not connected" }
    const last = ext_ids.at(-1)
    if (!last) return { ok: true, value: undefined }
    // Marking the newest one marks every earlier message in the chat read too.
    try { await s.client.markRead(last); return { ok: true, value: undefined } } catch (err) { return this.fail(s, err) }
  }

  /** Shows "typing…" to the customer for up to 25 s (or until we answer). Best effort. */
  async typing(account: string, ext_id: string): Promise<void> {
    await this.accounts.get(account)?.client.markRead(ext_id, { typing: true }).catch(() => undefined)
  }

  async templates(account: string): Promise<ConnectorResult<Array<{ name: string; language: string; category?: string; params: number }>>> {
    const s = this.accounts.get(account)
    if (!s) return { ok: false, code: "logged_out", message: "this WhatsApp Business account is not connected" }
    if (!s.wabaId) return { ok: false, code: "unsupported", message: "add the WhatsApp Business Account ID to list templates" }
    try {
      const all = await s.client.templates(s.wabaId)
      return {
        ok: true,
        value: all.filter((t) => t.status === "APPROVED").map((t) => ({ name: t.name, language: t.language, category: t.category, params: countBodyParams(t.components) })),
      }
    } catch (err) {
      return this.fail(s, err)
    }
  }

  async fetchFile(account: string, ref: string): Promise<ConnectorResult<{ path: string; mime?: string; name?: string }>> {
    const s = this.accounts.get(account)
    if (!s) return { ok: false, code: "logged_out", message: "this WhatsApp Business account is not connected" }
    try {
      const { bytes, mime } = await s.client.downloadMedia(ref)
      const dir = join(s.acc.data_dir, "media")
      mkdirSync(dir, { recursive: true, mode: 0o700 })
      const ext = extFromMime(mime?.split(";")[0]?.trim())
      const name = `${ref.replace(/[^A-Za-z0-9_-]/g, "_")}.${ext}`
      const path = join(dir, name)
      writeFileSync(path, bytes, { mode: 0o600 })
      return { ok: true, value: { path, mime, name } }
    } catch (err) {
      // Webhook media ids live 7 days; after that Meta answers 404/400.
      return this.fail(s, err)
    }
  }

  // ── inbound: Meta's webhook ─────────────────────────────────────────────

  /**
   * GET: the subscription handshake. POST: a notification. Unknown account → 404. A POST whose
   * signature does not match → 401 and nothing parsed. Anything verified → 200, even when parts of
   * it were skipped, because Meta retries every non-200 for days.
   */
  async webhook(account: string, req: Request): Promise<Response> {
    const s = this.accounts.get(account)
    if (!s) return new Response("not found", { status: 404 })
    if (req.method === "GET") {
      const challenge = verifySubscription(new URL(req.url).searchParams, s.verifyToken)
      if (challenge === undefined) { log.warn("webhook_verify_refused", { account }); return new Response("forbidden", { status: 403 }) }
      return new Response(challenge, { headers: { "content-type": "text/plain" } })
    }
    if (req.method !== "POST") return new Response("method not allowed", { status: 405 })
    const raw = new Uint8Array(await req.arrayBuffer())
    if (!verifyMetaSignature(raw, req.headers.get("x-hub-signature-256"), s.appSecret)) {
      log.warn("webhook_bad_signature", { account })
      return new Response("invalid signature", { status: 401 })
    }
    let body: unknown
    try { body = JSON.parse(new TextDecoder().decode(raw)) } catch { return new Response("bad json", { status: 400 }) }
    this.ingest(s, body)
    return new Response("ok")
  }

  /** Exposed for tests and the e2e: a parsed, ALREADY VERIFIED notification. */
  ingest(s: Served | string, body: unknown): void {
    const served = typeof s === "string" ? this.accounts.get(s) : s
    if (!served) return
    const { events, skipped } = parseNotification(body)
    for (const why of skipped) log.warn("webhook_skipped", { account: served.acc.id, why })
    for (const ev of events) {
      if (ev.type === "other") { log.info("webhook_other", { account: served.acc.id, field: ev.field }); continue }
      // One app can serve several numbers: only this account's own number is ours.
      if (ev.phoneNumberId !== served.phoneNumberId) { log.warn("webhook_other_number", { account: served.acc.id }); continue }
      if (ev.type === "message") this.onMessage(served, ev)
      else this.onStatus(served, ev)
    }
  }

  private onMessage(s: Served, m: WabInboundMessage): void {
    if (s.seen.has(m.id)) return
    remember(s.seen, m.id)
    const account = s.acc.id
    const name = m.profileName ?? maskNumber(m.from)
    if (m.profileName && s.names[m.from] !== m.profileName) s.names[m.from] = m.profileName
    // Every customer message (re)opens the 24-hour window — reactions and edits included.
    s.windows.inbound(m.from, m.ts)
    const sender = { ref: m.from, name, is_self: false }

    if (m.kind === "reaction" && m.reaction) {
      this.emit({ type: "reaction", account, chat: m.from, ext_id: m.reaction.messageId, emoji: m.reaction.emoji, sender, at: m.ts })
      return
    }
    if (m.kind === "edit" && m.target) {
      this.emit({ type: "edited", account, chat: m.from, ext_id: m.target.id, text: m.target.text ?? "", at: m.ts, by_self: false })
      return
    }
    if (m.kind === "revoke" && m.target) {
      this.emit({ type: "deleted", account, chat: m.from, ext_id: m.target.id, at: m.ts, by_self: false })
      return
    }
    const message: InboundRoomMessage = {
      ext_id: m.id,
      at: m.ts,
      sender,
      text: inboundText(m),
      mentions: [],
      reply_to: m.replyTo ? { ext_id: m.replyTo.id, sender_is_self: this.isSelf(s, m.replyTo) } : null,
      thread: null,
      files: m.media
        ? [{ ref: m.media.id, kind: fileKind(m.media.kind, m.media.voice), name: m.media.filename, mime: m.media.mime }]
        : [],
    }
    this.emit({ type: "message", account, chat: { ref: m.from, name, kind: "direct" }, message })
  }

  private isSelf(s: Served, ctx: { id: string; from?: string }): boolean {
    if (s.sent.has(ctx.id)) return true
    const from = ctx.from?.replace(/\D/g, "")
    return Boolean(from && s.selfNumber && from === s.selfNumber)
  }

  private onStatus(s: Served, st: WabStatus): void {
    const state = st.status === "sent" || st.status === "delivered" || st.status === "read" || st.status === "failed" ? st.status : undefined
    if (!state) return // "deleted", "played", "warning": nothing the router acts on
    let error: DeliveryEvent["error"]
    if (state === "failed") {
      const e = st.errors?.[0]
      if (e?.code === GRAPH_ERROR.REENGAGEMENT) s.windows.closed(st.recipient)
      error = { code: errorCode(e?.code), message: humanError(e?.code, e?.details ?? e?.message ?? e?.title ?? "WhatsApp did not deliver the message") }
    }
    this.emit({ type: "delivery", account: s.acc.id, chat: st.recipient, ext_id: st.id, state, at: st.ts, ...(error ? { error } : {}) })
  }

  // ── helpers ─────────────────────────────────────────────────────────────

  private sentOk(s: Served, id: string): ConnectorResult<{ ext_id: string; at: string }> {
    this.remember(s, id)
    return { ok: true, value: { ext_id: id, at: new Date(this.now()).toISOString() } }
  }

  private remember(s: Served, id: string): void {
    remember(s.sent, id)
    this.saveState(s)
  }

  private fail(s: Served, err: unknown, chat?: string): { ok: false; code: ReturnType<typeof errorCode>; message: string; retry_after_sec?: number } {
    if (!(err instanceof GraphError)) {
      const message = `WhatsApp Business is unreachable: ${(err as Error)?.message ?? String(err)}`
      log.warn("graph_unreachable", { account: s.acc.id, err: message })
      return { ok: false, code: "service_error", message }
    }
    const code = errorCode(err.code)
    if (code === "window_closed" && chat) s.windows.closed(chat)
    if (code === "logged_out") this.emit({ type: "status", account: s.acc.id, status: "logged_out", detail: "Meta refused the access token; paste a new one" })
    log.warn("graph_error", { account: s.acc.id, code: err.code, status: err.httpStatus })
    return { ok: false, code, message: humanError(err.code, err.message), ...(code === "rate_limited" ? { retry_after_sec: 60 } : {}) }
  }

  private loadState(dir: string): { windows?: Record<string, string>; names?: Record<string, string>; sent?: string[]; selfNumber?: string; verifyToken?: string } {
    try { return JSON.parse(readFileSync(join(dir, "state.json"), "utf8")) } catch { return {} }
  }

  private saveState(s: Served): void {
    const p = join(s.acc.data_dir, "state.json")
    const tmp = `${p}.${process.pid}.tmp`
    try {
      const keep = [...s.sent].slice(-1000)
      writeFileSync(tmp, JSON.stringify({ windows: s.windows.snapshot(), names: s.names, sent: keep, selfNumber: s.selfNumber, verifyToken: s.verifyToken }), { mode: 0o600 })
      renameSync(tmp, p)
    } catch (err: any) {
      log.error("state_save_failed", { account: s.acc.id, err: err?.message ?? String(err) })
    }
  }
}

function errorCode(code: number | undefined): "window_closed" | "rate_limited" | "logged_out" | "not_found" | "service_error" {
  switch (code) {
    case GRAPH_ERROR.REENGAGEMENT: return "window_closed"
    case GRAPH_ERROR.RATE_LIMIT:
    case GRAPH_ERROR.PAIR_RATE_LIMIT: return "rate_limited"
    case GRAPH_ERROR.TOKEN: return "logged_out"
    case GRAPH_ERROR.INVALID_PARAMETER: return "not_found"
    default: return "service_error"
  }
}

function humanError(code: number | undefined, fallback: string): string {
  switch (code) {
    case GRAPH_ERROR.REENGAGEMENT: return windowClosedMessage()
    case GRAPH_ERROR.RATE_LIMIT: return "WhatsApp is rate limiting this number; try again in a minute"
    case GRAPH_ERROR.PAIR_RATE_LIMIT: return "Too many messages to this customer in a short time; try again later"
    case GRAPH_ERROR.TOKEN: return "Meta refused the access token; paste a new one in Settings ▸ Channels"
    case GRAPH_ERROR.RECIPIENT_NOT_ALLOWED: return "This test number can only message the recipients added in Meta's API Setup (up to 5)"
    case GRAPH_ERROR.UNDELIVERABLE: return "WhatsApp could not deliver it (not a WhatsApp user, or an old app)"
    case GRAPH_ERROR.INVALID_PARAMETER: return "WhatsApp refused it: the message it points at is unknown or older than 30 days"
    case GRAPH_ERROR.PAYMENT:
    case GRAPH_ERROR.ACCOUNT_LOCKED: return "Meta blocked sending: check the business account's payment method and status"
    default: return fallback.replace(/^whatsapp-business: /, "")
  }
}

function windowClosedMessage(closedAt?: string): string {
  const when = closedAt ? ` (closed ${closedAt.slice(0, 16).replace("T", " ")} UTC)` : ""
  return `The 24-hour window is closed${when}: the customer has not written in the last 24 hours, so only an approved template can be sent`
}

function inboundText(m: WabInboundMessage): string {
  switch (m.kind) {
    case "text": case "button": case "interactive": case "system": return m.text ?? ""
    case "media": return m.media?.caption ?? ""
    case "location": {
      const l = m.location!
      return `📍 ${[l.name, l.address].filter(Boolean).join(", ") || "Location"} (${l.latitude}, ${l.longitude})`
    }
    case "contacts": {
      const names = (m.contacts ?? []).map((c: any) => c?.name?.formatted_name).filter(Boolean)
      return `Contact card${names.length > 1 ? "s" : ""}: ${names.join(", ") || "(no name)"}`
    }
    case "order": return `Order${m.text ? `: ${m.text}` : ""}`
    default: return `[A ${m.rawType} message that supermux cannot show yet]`
  }
}

function fileKind(kind: string, voice?: boolean): FileKind {
  if (kind === "image") return "photo"
  if (kind === "audio") return voice ? "voice" : "audio"
  if (kind === "video" || kind === "document" || kind === "sticker") return kind
  return "document"
}

function countBodyParams(components: unknown[] | undefined): number {
  const body = (components ?? []).find((c: any) => c?.type === "BODY") as { text?: string } | undefined
  return new Set(body?.text?.match(/\{\{[^}]+\}\}/g) ?? []).size
}

function mb(n: number): string { return n >= 1024 * 1024 ? `${(n / 1024 / 1024).toFixed(1)} MB` : `${Math.ceil(n / 1024)} KB` }

/** The registry's factory: one connector serves every WhatsApp Business account. */
export function createWhatsAppBusinessConnector(opts?: WhatsAppBusinessConnectorOpts): WhatsAppBusinessConnector {
  return new WhatsAppBusinessConnector(opts)
}

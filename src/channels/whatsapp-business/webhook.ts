/**
 * Inbound side of the WhatsApp Business Cloud API: Meta's webhook.
 *
 *  - GET  ?hub.mode=subscribe&hub.verify_token=…&hub.challenge=…  → echo the challenge when the token matches.
 *  - POST {object:"whatsapp_business_account", entry:[{changes:[{field:"messages", value:{…}}]}]}
 *    signed with `X-Hub-Signature-256: sha256=<HMAC-SHA256(raw body, app secret)>`.
 *
 * The parser turns one notification into flat events the connector routes. It never throws on a
 * shape it does not know: unknown message types become `kind: "unsupported"` so nothing is silently
 * dropped, and a malformed entry is skipped with a reason.
 */
import { createHmac, timingSafeEqual } from "crypto"

// ── signature + verification ─────────────────────────────────────────────

/** HMAC-SHA256 over the EXACT received bytes; a re-serialized JSON would not match. */
export function verifyMetaSignature(rawBody: Uint8Array | string, header: string | null | undefined, appSecret: string): boolean {
  if (!header || !appSecret) return false
  const m = /^sha256=([0-9a-fA-F]{64})$/.exec(header.trim())
  if (!m) return false
  const expected = createHmac("sha256", appSecret).update(rawBody).digest()
  const received = Buffer.from(m[1]!, "hex")
  return received.length === expected.length && timingSafeEqual(expected, received)
}

/** The subscription handshake. Returns the challenge to echo, or undefined to refuse (403). */
export function verifySubscription(params: URLSearchParams, verifyToken: string): string | undefined {
  if (!verifyToken) return undefined
  if (params.get("hub.mode") !== "subscribe") return undefined
  const token = params.get("hub.verify_token") ?? ""
  const a = Buffer.from(token), b = Buffer.from(verifyToken)
  if (a.length !== b.length || !timingSafeEqual(a, b)) return undefined
  const challenge = params.get("hub.challenge")
  return challenge ?? undefined
}

// ── normalized events ────────────────────────────────────────────────────

export type WabMediaKind = "image" | "audio" | "video" | "document" | "sticker"

export interface WabMedia {
  kind: WabMediaKind
  /** Graph media id; download with GraphClient.downloadMedia. */
  id: string
  mime?: string
  sha256?: string
  filename?: string
  caption?: string
  /** Since Nov 2025 Meta may include a lookaside URL; it still needs the bearer token. */
  url?: string
  /** audio: true when it was recorded as a voice note. */
  voice?: boolean
  animated?: boolean
}

interface WabBase {
  /** The business phone number id the event is for (routes to an account). */
  phoneNumberId: string
  displayPhoneNumber?: string
  /** The business account (WABA) id, from entry.id. */
  wabaId?: string
}

export interface WabInboundMessage extends WabBase {
  type: "message"
  /** wamid.… */
  id: string
  /**
   * The customer: one conversation (room) per customer. Their wa_id (phone digits) when Meta sent
   * one; users who adopted a username may arrive with only a business-scoped user id (BSUID).
   */
  from: string
  /** The BSUID (from_user_id), when present. */
  userId?: string
  /** The customer's profile name, when Meta sent one. */
  profileName?: string
  /** ISO 8601. Meta gives unix seconds. */
  ts: string
  kind:
    | "text" | "media" | "reaction" | "location" | "contacts" | "button" | "interactive"
    | "order" | "system" | "edit" | "revoke" | "unsupported"
  text?: string
  media?: WabMedia
  /** The message this one replies to (context.id) and who sent that one (context.from). */
  replyTo?: { id: string; from?: string }
  /** Forwarded (context.forwarded / frequently_forwarded). */
  forwarded?: boolean
  reaction?: { messageId: string; emoji: string }
  location?: { latitude: number; longitude: number; name?: string; address?: string; url?: string }
  contacts?: unknown[]
  /** A user edited (`edit`) or deleted (`revoke`) an earlier message of theirs. */
  target?: { id: string; text?: string }
  /** Click-to-WhatsApp ad referral, kept as-is. */
  referral?: unknown
  /** Meta's errors on an `unsupported` message, e.g. code 131051. */
  errors?: Array<{ code?: number; title?: string; message?: string }>
  /** The raw message type Meta sent, for logs and "unsupported" rendering. */
  rawType: string
}

export type WabStatusValue = "sent" | "delivered" | "read" | "failed" | "deleted" | "played" | "warning" | string

export interface WabStatus extends WabBase {
  type: "status"
  /** The wamid of OUR message the status is about. */
  id: string
  status: WabStatusValue
  recipient: string
  ts: string
  errors?: Array<{ code?: number; title?: string; message?: string; details?: string }>
  /** Pricing (since July 2025 per message): billable, category ("service", "marketing", …). */
  pricing?: { billable?: boolean; category?: string; type?: string; pricing_model?: string }
  /** The service window this message opened or used: expiration ISO when Meta told us. */
  conversation?: { id?: string; origin?: string; expiresAt?: string }
}

/** Any other field (account_update, message_template_status_update, …) — surfaced for logs, not routed. */
export interface WabOther extends WabBase {
  type: "other"
  field: string
  value: unknown
}

export type WabEvent = WabInboundMessage | WabStatus | WabOther

export interface ParseResult {
  events: WabEvent[]
  /** Parts we could not read, with why. Logged, never fatal. */
  skipped: string[]
}

const iso = (unixSeconds: unknown): string => {
  const n = Number(unixSeconds)
  return Number.isFinite(n) && n > 0 ? new Date(n * 1000).toISOString() : new Date().toISOString()
}

const str = (v: unknown): string | undefined => (typeof v === "string" && v ? v : undefined)

export function parseNotification(body: unknown): ParseResult {
  const out: ParseResult = { events: [], skipped: [] }
  const b = body as any
  if (!b || typeof b !== "object") { out.skipped.push("body is not an object"); return out }
  if (b.object !== "whatsapp_business_account") { out.skipped.push(`object=${String(b.object)}`); return out }
  for (const entry of Array.isArray(b.entry) ? b.entry : []) {
    const wabaId = str(entry?.id)
    for (const change of Array.isArray(entry?.changes) ? entry.changes : []) {
      const value = change?.value
      const field = String(change?.field ?? "")
      const phoneNumberId = str(value?.metadata?.phone_number_id)
      const base: WabBase = { phoneNumberId: phoneNumberId ?? "", displayPhoneNumber: str(value?.metadata?.display_phone_number), wabaId }
      if (field !== "messages") {
        out.events.push({ ...base, type: "other", field, value })
        continue
      }
      if (!phoneNumberId) { out.skipped.push("messages change without metadata.phone_number_id"); continue }
      const names = new Map<string, string>()
      for (const c of Array.isArray(value?.contacts) ? value.contacts : []) {
        const name = str(c?.profile?.name)
        if (!name) continue
        for (const id of [str(c?.wa_id), str(c?.user_id)]) if (id) names.set(id, name)
      }
      for (const m of Array.isArray(value?.messages) ? value.messages : []) {
        const ev = parseMessage(m, base, names)
        if (typeof ev === "string") out.skipped.push(ev)
        else out.events.push(ev)
      }
      for (const s of Array.isArray(value?.statuses) ? value.statuses : []) {
        const ev = parseStatus(s, base)
        if (typeof ev === "string") out.skipped.push(ev)
        else out.events.push(ev)
      }
      // Top-level errors on the change (e.g. a webhook delivery problem Meta reports to us).
      if (Array.isArray(value?.errors) && value.errors.length) out.events.push({ ...base, type: "other", field: "errors", value: value.errors })
    }
  }
  return out
}

const MEDIA_KINDS: readonly WabMediaKind[] = ["image", "audio", "video", "document", "sticker"]

function parseMessage(m: any, base: WabBase, names: Map<string, string>): WabInboundMessage | string {
  const userId = str(m?.from_user_id)
  const id = str(m?.id), from = str(m?.from) ?? userId, rawType = String(m?.type ?? "unknown")
  if (!id || !from) return `message without id/from (type=${rawType})`
  const ev: WabInboundMessage = { ...base, type: "message", id, from, profileName: names.get(from) ?? (userId ? names.get(userId) : undefined), ts: iso(m.timestamp), kind: "unsupported", rawType }
  if (userId) ev.userId = userId
  const ctx = m.context
  if (ctx && str(ctx.id)) ev.replyTo = { id: ctx.id, from: str(ctx.from) }
  if (ctx?.forwarded || ctx?.frequently_forwarded) ev.forwarded = true
  if (m.referral) ev.referral = m.referral
  if (Array.isArray(m.errors) && m.errors.length) ev.errors = m.errors.map((e: any) => ({ code: e?.code, title: e?.title, message: e?.message }))

  switch (rawType) {
    case "text":
      ev.kind = "text"; ev.text = String(m.text?.body ?? "")
      break
    case "reaction": {
      const target = str(m.reaction?.message_id)
      if (!target) return `reaction ${id} without message_id`
      // Meta omits `emoji` when the customer REMOVES their reaction: an empty emoji means "removed".
      ev.kind = "reaction"; ev.reaction = { messageId: target, emoji: String(m.reaction?.emoji ?? "") }
      break
    }
    case "location":
      ev.kind = "location"
      ev.location = { latitude: Number(m.location?.latitude), longitude: Number(m.location?.longitude), name: str(m.location?.name), address: str(m.location?.address), url: str(m.location?.url) }
      break
    case "contacts":
      ev.kind = "contacts"; ev.contacts = Array.isArray(m.contacts) ? m.contacts : []
      break
    case "button":
      // A quick-reply button on a template we sent.
      ev.kind = "button"; ev.text = String(m.button?.text ?? m.button?.payload ?? "")
      break
    case "interactive": {
      const i = m.interactive ?? {}
      ev.kind = "interactive"
      ev.text = String(i.button_reply?.title ?? i.list_reply?.title ?? i.nfm_reply?.body ?? "")
      break
    }
    case "order":
      ev.kind = "order"; ev.text = str(m.order?.text)
      break
    case "system":
      ev.kind = "system"; ev.text = str(m.system?.body)
      break
    // `edit` / `revoke`: Meta sends these only for Coexistence numbers (a number also in the
    // WhatsApp Business app). A business can neither edit nor delete via the API (checked Dec 2026).
    case "edit": {
      // A user edited one of their messages; Meta sends the new content under `edit`.
      const e = m.edit ?? {}
      const targetId = str(e.original_message_id) ?? str(e.message_id) ?? str(ctx?.id)
      if (!targetId) return `edit ${id} without the edited message's id`
      ev.kind = "edit"; ev.target = { id: targetId, text: str(e.message?.text?.body) ?? str(e.text?.body) }
      ev.text = ev.target.text
      break
    }
    case "revoke": {
      const r = m.revoke ?? {}
      const targetId = str(r.original_message_id) ?? str(r.message_id) ?? str(ctx?.id)
      if (!targetId) return `revoke ${id} without the deleted message's id`
      ev.kind = "revoke"; ev.target = { id: targetId }
      break
    }
    default:
      if ((MEDIA_KINDS as readonly string[]).includes(rawType)) {
        const md = m[rawType] ?? {}
        const mediaId = str(md.id)
        if (!mediaId) return `${rawType} ${id} without media id`
        ev.kind = "media"
        ev.media = { kind: rawType as WabMediaKind, id: mediaId, mime: str(md.mime_type), sha256: str(md.sha256), filename: str(md.filename), caption: str(md.caption), url: str(md.url) }
        if (rawType === "audio" && md.voice === true) ev.media.voice = true
        if (rawType === "sticker" && md.animated === true) ev.media.animated = true
        if (ev.media.caption) ev.text = ev.media.caption
      }
      // else: stays "unsupported" (Meta's own `unsupported`/`unknown`, or a type newer than us).
  }
  return ev
}

function parseStatus(s: any, base: WabBase): WabStatus | string {
  const id = str(s?.id), status = str(s?.status)
  if (!id || !status) return "status without id/status"
  const ev: WabStatus = { ...base, type: "status", id, status, recipient: String(s.recipient_id ?? s.recipient_user_id ?? ""), ts: iso(s.timestamp) }
  if (Array.isArray(s.errors) && s.errors.length) {
    ev.errors = s.errors.map((e: any) => ({ code: e?.code != null ? Number(e.code) : undefined, title: str(e?.title), message: str(e?.message), details: str(e?.error_data?.details) }))
  }
  if (s.pricing) ev.pricing = { billable: s.pricing.billable, category: str(s.pricing.category), type: str(s.pricing.type), pricing_model: str(s.pricing.pricing_model) }
  if (s.conversation) {
    ev.conversation = {
      id: str(s.conversation.id),
      origin: str(s.conversation.origin?.type),
      expiresAt: s.conversation.expiration_timestamp ? iso(s.conversation.expiration_timestamp) : undefined,
    }
  }
  return ev
}

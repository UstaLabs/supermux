/**
 * Meta's WhatsApp Business Cloud API (Graph API), the calls the Channels connector needs:
 * send (text, media, template, reaction), mark as read (+ typing), media up and down, and the
 * phone number's own details for the connect step.
 *
 * Everything is injectable (base URL, fetch) so tests run against a fake Graph server.
 * A call that Graph refuses throws a GraphError carrying Meta's own error code, because the
 * router decides on it (131047 = the 24-hour window is closed, 130429 = rate limited, ...).
 */

export const GRAPH_DEFAULT_BASE = "https://graph.facebook.com"
/** The Graph version we build and test against. Meta keeps each version ~2 years. */
export const GRAPH_DEFAULT_VERSION = "v27.0"

export interface GraphClientOpts {
  /** The business phone number's id (NOT the number itself). */
  phoneNumberId: string
  /** A System User token (long-lived) or a temporary token from the developer app. */
  accessToken: string
  baseUrl?: string
  version?: string
  fetchImpl?: typeof fetch
}

export type GraphMediaType = "image" | "audio" | "video" | "document" | "sticker"

export interface GraphSendResult {
  /** wamid.… — the id inbound replies, reactions and status updates refer to. */
  message_id: string
  /** The recipient as WhatsApp resolved it (wa_id), which may differ in form from what we sent. */
  wa_id?: string
}

export interface TemplateComponent {
  type: "header" | "body" | "button" | string
  sub_type?: string
  index?: string | number
  parameters?: Array<Record<string, unknown>>
}

export interface TemplateSend {
  name: string
  /** e.g. "en_US", "tr" — must match an approved translation of the template. */
  language: string
  components?: TemplateComponent[]
}

export interface PhoneNumberInfo {
  id: string
  display_phone_number?: string
  verified_name?: string
  quality_rating?: string
  messaging_limit_tier?: string
}

export interface MessageTemplate {
  name: string
  language: string
  status: string
  category?: string
  components?: unknown[]
}

export class GraphError extends Error {
  constructor(
    message: string,
    readonly httpStatus: number,
    /** Meta's numeric error code (error.code), e.g. 131047, 130429, 190. */
    readonly code?: number,
    readonly subcode?: number,
    readonly details?: string,
    readonly fbtraceId?: string,
  ) {
    super(message)
    this.name = "GraphError"
  }
}

/** Codes the router and UI act on. Source: Meta's Cloud API error-code reference. */
export const GRAPH_ERROR = {
  /** The access token is invalid or expired. */
  TOKEN: 190,
  /** Too many messages sent from this phone number in a short period. */
  RATE_LIMIT: 130429,
  /** Pair rate limit: too many messages to the same user. */
  PAIR_RATE_LIMIT: 131056,
  /** More than 24 hours since the customer last replied: only a template may be sent. */
  REENGAGEMENT: 131047,
  /** Message undeliverable (not a WhatsApp user, old app, ...). */
  UNDELIVERABLE: 131026,
  /** The recipient is not in the test number's allowed list. */
  RECIPIENT_NOT_ALLOWED: 131030,
  /** A parameter is invalid: e.g. reacting to a message older than 30 days, or an unknown wamid. */
  INVALID_PARAMETER: 131009,
  /** Business account restricted or payment issue. */
  ACCOUNT_LOCKED: 131031,
  PAYMENT: 131042,
} as const

/** A wa_id/number is digits only; Graph accepts "+", spaces and dashes but we never send them. */
export function normalizeRecipient(to: string): string {
  const digits = to.replace(/[^0-9]/g, "")
  if (!digits) throw new Error("whatsapp-business: empty recipient")
  return digits
}

export class GraphClient {
  constructor(private readonly opts: GraphClientOpts) {
    if (!opts.phoneNumberId) throw new Error("whatsapp-business: phoneNumberId is required")
    if (!opts.accessToken) throw new Error("whatsapp-business: accessToken is required")
  }

  private get f(): typeof fetch { return this.opts.fetchImpl ?? fetch }
  private get root(): string {
    return `${(this.opts.baseUrl ?? GRAPH_DEFAULT_BASE).replace(/\/$/, "")}/${this.opts.version ?? GRAPH_DEFAULT_VERSION}`
  }
  private auth(extra?: Record<string, string>): Record<string, string> {
    return { Authorization: `Bearer ${this.opts.accessToken}`, ...(extra ?? {}) }
  }

  // ── sending ────────────────────────────────────────────────────────────

  sendText(to: string, body: string, opts?: { replyTo?: string; previewUrl?: boolean }): Promise<GraphSendResult> {
    if (!body) throw new Error("whatsapp-business: empty text")
    return this.sendMessage(to, { type: "text", text: { body, preview_url: opts?.previewUrl ?? false } }, opts?.replyTo)
  }

  /** Media by an uploaded media id (from uploadMedia) or a public https link. */
  sendMedia(
    to: string,
    type: GraphMediaType,
    media: { id: string } | { link: string },
    opts?: { caption?: string; filename?: string; replyTo?: string },
  ): Promise<GraphSendResult> {
    const obj: Record<string, unknown> = { ...media }
    // Captions exist on image, video and document only; audio and sticker refuse them.
    if (opts?.caption && (type === "image" || type === "video" || type === "document")) obj.caption = opts.caption
    if (opts?.filename && type === "document") obj.filename = opts.filename
    return this.sendMessage(to, { type, [type]: obj }, opts?.replyTo)
  }

  sendTemplate(to: string, t: TemplateSend): Promise<GraphSendResult> {
    const template: Record<string, unknown> = { name: t.name, language: { code: t.language } }
    if (t.components?.length) template.components = t.components
    return this.sendMessage(to, { type: "template", template })
  }

  /** Reactions reach messages up to 30 days old (else a 131009 status webhook). Only `sent` comes back for them. */
  sendReaction(to: string, messageId: string, emoji: string): Promise<GraphSendResult> {
    return this.sendMessage(to, { type: "reaction", reaction: { message_id: messageId, emoji } })
  }

  /** Marks an inbound message (and every earlier one in the chat) as read; `typing` also shows "typing…" for up to 25 s. */
  async markRead(messageId: string, opts?: { typing?: boolean }): Promise<void> {
    const body: Record<string, unknown> = { messaging_product: "whatsapp", status: "read", message_id: messageId }
    if (opts?.typing) body.typing_indicator = { type: "text" }
    const j = await this.call("POST", `/${this.opts.phoneNumberId}/messages`, body)
    if (j?.success !== true) throw new GraphError("whatsapp-business: mark read not acknowledged", 200)
  }

  private async sendMessage(to: string, msg: Record<string, unknown>, replyTo?: string): Promise<GraphSendResult> {
    const body: Record<string, unknown> = {
      messaging_product: "whatsapp",
      recipient_type: "individual",
      to: normalizeRecipient(to),
      ...msg,
    }
    if (replyTo) body.context = { message_id: replyTo }
    const j = await this.call("POST", `/${this.opts.phoneNumberId}/messages`, body)
    const id = j?.messages?.[0]?.id
    if (!id) throw new GraphError("whatsapp-business: send returned no message id", 200)
    return { message_id: String(id), wa_id: j?.contacts?.[0]?.wa_id ? String(j.contacts[0].wa_id) : undefined }
  }

  // ── media ──────────────────────────────────────────────────────────────

  async uploadMedia(bytes: Uint8Array, mime: string, filename: string): Promise<string> {
    const form = new FormData()
    form.set("messaging_product", "whatsapp")
    form.set("type", mime)
    form.set("file", new Blob([bytes], { type: mime }), filename)
    const res = await this.f(`${this.root}/${this.opts.phoneNumberId}/media`, { method: "POST", headers: this.auth(), body: form })
    const j = await this.parse(res)
    if (!j?.id) throw new GraphError("whatsapp-business: upload returned no media id", res.status)
    return String(j.id)
  }

  /** The media's short-lived (5 min) download URL and its metadata. */
  async mediaInfo(mediaId: string): Promise<{ url: string; mime_type?: string; sha256?: string; file_size?: number }> {
    const j = await this.call("GET", `/${encodeURIComponent(mediaId)}?phone_number_id=${encodeURIComponent(this.opts.phoneNumberId)}`)
    if (!j?.url) throw new GraphError("whatsapp-business: media has no url", 200)
    return { url: String(j.url), mime_type: j.mime_type, sha256: j.sha256, file_size: j.file_size != null ? Number(j.file_size) : undefined }
  }

  /** Downloads inbound media; the lookaside URL needs the same bearer token. */
  async downloadMedia(mediaId: string): Promise<{ bytes: Uint8Array; mime?: string }> {
    const info = await this.mediaInfo(mediaId)
    const res = await this.f(info.url, { headers: this.auth() })
    if (!res.ok) throw new GraphError(`whatsapp-business: media download failed (${res.status})`, res.status)
    return { bytes: new Uint8Array(await res.arrayBuffer()), mime: info.mime_type ?? res.headers.get("content-type") ?? undefined }
  }

  // ── account ────────────────────────────────────────────────────────────

  /** Proves the token and phone number id belong together; the connect step calls it. */
  async phoneNumber(): Promise<PhoneNumberInfo> {
    const j = await this.call("GET", `/${this.opts.phoneNumberId}?fields=id,display_phone_number,verified_name,quality_rating,messaging_limit_tier`)
    return { id: String(j?.id ?? this.opts.phoneNumberId), display_phone_number: j?.display_phone_number, verified_name: j?.verified_name, quality_rating: j?.quality_rating, messaging_limit_tier: j?.messaging_limit_tier }
  }

  /** Approved templates of the business account (WABA), for the composer outside the window. */
  async templates(wabaId: string): Promise<MessageTemplate[]> {
    const out: MessageTemplate[] = []
    let path: string | undefined = `/${encodeURIComponent(wabaId)}/message_templates?fields=name,language,status,category,components&limit=100`
    for (let page = 0; path && page < 20; page++) {
      const j = await this.call("GET", path)
      for (const t of j?.data ?? []) out.push({ name: t.name, language: t.language, status: t.status, category: t.category, components: t.components })
      const next: string | undefined = j?.paging?.next
      // `next` is an absolute URL on graph.facebook.com; keep only its path so a fake base still works.
      path = next ? next.replace(/^https?:\/\/[^/]+\/v[0-9.]+/, "") : undefined
    }
    return out
  }

  // ── plumbing ───────────────────────────────────────────────────────────

  private async call(method: "GET" | "POST" | "DELETE", path: string, body?: unknown): Promise<any> {
    const res = await this.f(`${this.root}${path}`, {
      method,
      headers: this.auth(body !== undefined ? { "Content-Type": "application/json" } : undefined),
      body: body !== undefined ? JSON.stringify(body) : undefined,
    })
    return this.parse(res)
  }

  private async parse(res: Response): Promise<any> {
    const text = await res.text().catch(() => "")
    let j: any
    try { j = text ? JSON.parse(text) : {} } catch { j = undefined }
    if (!res.ok || j?.error) {
      const e = j?.error ?? {}
      const msg = e.error_user_msg || e.message || `HTTP ${res.status}`
      throw new GraphError(
        `whatsapp-business: ${msg}${e.code != null ? ` (${e.code})` : ""}`,
        res.status,
        e.code != null ? Number(e.code) : undefined,
        e.error_subcode != null ? Number(e.error_subcode) : undefined,
        e.error_data?.details,
        e.fbtrace_id,
      )
    }
    if (j === undefined) throw new GraphError("whatsapp-business: Graph returned non-JSON", res.status)
    return j
  }
}

/**
 * A fake Graph API server for tests and the throwaway-broker e2e: it answers the calls GraphClient
 * makes with Meta's documented response shapes, records every request, enforces the 24-hour window
 * the way Meta does (131047), and can sign and deliver webhooks to a connector like Meta would.
 *
 * Not used in production. Kept in src/ so the e2e script and tests share one implementation.
 */
import { createHmac } from "crypto"

export interface FakeGraphRequest {
  method: string
  path: string
  auth: string | null
  json?: any
  form?: Record<string, string>
}

export interface FakeGraphOpts {
  phoneNumberId: string
  accessToken: string
  displayPhoneNumber?: string
  verifiedName?: string
  wabaId?: string
  /** Meta's test number accepts only allowed recipients (error 131030). */
  allowedRecipients?: string[]
  templates?: Array<{ name: string; language: string; status: string; category?: string }>
}

export class FakeGraph {
  readonly requests: FakeGraphRequest[] = []
  /** The wamids the fake handed out for sends, in order. */
  readonly sentIds: string[] = []
  /** wa_id → last customer message (ms). Seed it, or let deliverInbound() set it. */
  readonly lastInbound = new Map<string, number>()
  private server?: ReturnType<typeof Bun.serve>
  private seq = 0
  private media = new Map<string, { bytes: Uint8Array; mime: string }>()
  /** Force the next send to fail with this Graph error. */
  failNext?: { status: number; code: number; message: string }
  now: () => number = () => Date.now()

  constructor(readonly opts: FakeGraphOpts) {}

  start(port = 0): string {
    this.server = Bun.serve({ port, hostname: "127.0.0.1", fetch: (req) => this.handle(req) })
    return this.baseUrl
  }
  get baseUrl(): string { return `http://127.0.0.1:${this.server!.port}` }
  stop(): void { this.server?.stop(true) }

  addMedia(id: string, bytes: Uint8Array, mime: string): void { this.media.set(id, { bytes, mime }) }

  sent(): any[] { return this.requests.filter((r) => r.method === "POST" && r.path.endsWith("/messages") && r.json?.type).map((r) => r.json) }

  private err(status: number, code: number, message: string): Response {
    return Response.json({ error: { message, type: "OAuthException", code, error_data: { messaging_product: "whatsapp", details: message }, fbtrace_id: "Afake" } }, { status })
  }

  private async handle(req: Request): Promise<Response> {
    const url = new URL(req.url)
    const auth = req.headers.get("authorization")
    const rec: FakeGraphRequest = { method: req.method, path: url.pathname + url.search, auth }
    const ct = req.headers.get("content-type") ?? ""
    if (req.method === "POST" && ct.includes("application/json")) rec.json = await req.json().catch(() => undefined)
    let file: File | undefined
    if (req.method === "POST" && ct.includes("multipart/form-data")) {
      const fd = await req.formData()
      rec.form = {}
      for (const [k, v] of fd.entries()) {
        if (typeof v === "string") rec.form[k] = v
        else { file = v as File; rec.form[k] = `<file ${(v as File).name}>` }
      }
    }
    this.requests.push(rec)

    // The lookaside download URL (no version prefix).
    if (url.pathname.startsWith("/lookaside/")) {
      if (auth !== `Bearer ${this.opts.accessToken}`) return new Response("forbidden", { status: 401 })
      const m = this.media.get(url.pathname.slice("/lookaside/".length))
      return m ? new Response(m.bytes, { headers: { "content-type": m.mime } }) : new Response("gone", { status: 404 })
    }
    if (auth !== `Bearer ${this.opts.accessToken}`) return this.err(401, 190, "Invalid OAuth access token - Cannot parse access token")
    const parts = url.pathname.split("/").filter(Boolean) // platform-ok: url ([version, id, edge?])
    const [, id, edge] = parts
    const pn = this.opts.phoneNumberId

    if (req.method === "GET" && id === pn && !edge) {
      return Response.json({ id: pn, display_phone_number: this.opts.displayPhoneNumber ?? "15550000000", verified_name: this.opts.verifiedName ?? "Test Number", quality_rating: "GREEN", messaging_limit_tier: "TIER_250" })
    }
    if (req.method === "GET" && id === this.opts.wabaId && edge === "message_templates") {
      return Response.json({ data: (this.opts.templates ?? []).map((t, i) => ({ ...t, id: String(9000 + i) })), paging: { cursors: {} } })
    }
    if (req.method === "POST" && id === pn && edge === "media") {
      if (!file || rec.form?.messaging_product !== "whatsapp") return this.err(400, 100, "Invalid parameter")
      const mid = String(7000000 + ++this.seq)
      this.media.set(mid, { bytes: new Uint8Array(await file.arrayBuffer()), mime: rec.form.type ?? file.type })
      return Response.json({ id: mid })
    }
    if (req.method === "GET" && id && !edge && this.media.has(id)) {
      const m = this.media.get(id)!
      return Response.json({ messaging_product: "whatsapp", url: `${this.baseUrl}/lookaside/${id}`, mime_type: m.mime, sha256: "x", file_size: m.bytes.length, id })
    }
    if (req.method === "POST" && id === pn && edge === "messages") {
      const j = rec.json ?? {}
      if (j.messaging_product !== "whatsapp") return this.err(400, 100, "Invalid parameter")
      if (j.status === "read") return Response.json({ success: true })
      if (this.failNext) { const f = this.failNext; this.failNext = undefined; return this.err(f.status, f.code, f.message) }
      const to = String(j.to ?? "")
      if (this.opts.allowedRecipients && !this.opts.allowedRecipients.includes(to)) {
        return this.err(400, 131030, "Recipient phone number not in allowed list")
      }
      if (j.type !== "template") {
        const last = this.lastInbound.get(to)
        if (last === undefined || this.now() - last > 24 * 3600 * 1000) {
          return this.err(400, 131047, "Re-engagement message")
        }
      }
      const wamid = `wamid.FAKE${++this.seq}`
      this.sentIds.push(wamid)
      return Response.json({ messaging_product: "whatsapp", contacts: [{ input: to, wa_id: to }], messages: [{ id: wamid }] })
    }
    return this.err(400, 100, `Unsupported request: ${req.method} ${url.pathname}`)
  }

  // ── webhooks, the way Meta sends them ────────────────────────────────────

  static sign(raw: string, appSecret: string): string {
    return "sha256=" + createHmac("sha256", appSecret).update(raw).digest("hex")
  }

  /** A customer text, wrapped as Meta wraps it. Also opens the fake's window for that customer. */
  inboundText(from: string, body: string, opts?: { name?: string; replyTo?: string; id?: string; ts?: number }): any {
    const ts = opts?.ts ?? this.now()
    this.lastInbound.set(from, ts)
    const msg: any = { from, id: opts?.id ?? `wamid.IN${++this.seq}`, timestamp: String(Math.floor(ts / 1000)), type: "text", text: { body } }
    if (opts?.replyTo) msg.context = { from: this.opts.displayPhoneNumber ?? "15550000000", id: opts.replyTo }
    return this.envelope({ contacts: [{ profile: { name: opts?.name ?? "Customer" }, wa_id: from }], messages: [msg] })
  }

  status(messageId: string, recipient: string, status: string, errors?: any[]): any {
    return this.envelope({ statuses: [{ id: messageId, status, timestamp: String(Math.floor(this.now() / 1000)), recipient_id: recipient, ...(errors ? { errors } : {}) }] })
  }

  envelope(value: Record<string, unknown>): any {
    return {
      object: "whatsapp_business_account",
      entry: [{ id: this.opts.wabaId ?? "0", changes: [{ field: "messages", value: { messaging_product: "whatsapp", metadata: { display_phone_number: this.opts.displayPhoneNumber ?? "15550000000", phone_number_id: this.opts.phoneNumberId }, ...value } }] }],
    }
  }
}

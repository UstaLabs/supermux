// src/channels/telegram-connector/testing/fake-bot-api.ts
//
// A fake Telegram Bot API server for tests and for e2e runs on a throwaway broker (point the connector's apiRoot
// at it). It behaves like the real one where the connector depends on it:
//   - getUpdates long-polls, confirms by offset, and answers 409 to a second concurrent poller on the same token
//     (Telegram's "terminated by other getUpdates request"), and 409 while a webhook is set;
//   - an unknown token gets 401;
//   - sent messages get increasing ids per chat; deleteMessage refuses after 48 h on the fake clock;
//   - multipart uploads are accepted and recorded.
// Every call is recorded in `calls` so tests assert on what went out.

export interface FakeBot { token: string; id: number; username: string; first_name?: string; can_read_all_group_messages?: boolean; can_connect_to_business?: boolean }

export interface FakeCall { token: string; method: string; params: Record<string, any>; files: Record<string, { name: string; size: number }> }

interface Pending { offset: number; resolve: (u: any[]) => void; timer: ReturnType<typeof setTimeout> }

export class FakeBotApi {
  readonly calls: FakeCall[] = []
  /** Seconds since epoch, as Telegram dates are. Tests move it to cross the 48 h window. */
  now = Math.floor(Date.now() / 1000)
  private server?: ReturnType<typeof Bun.serve>
  private bots = new Map<string, FakeBot>()
  private queues = new Map<string, any[]>()
  private polling = new Map<string, Pending>()
  private nextUpdateId = 1000
  private nextMsgId = new Map<string, number>()
  private sent = new Map<string, { date: number; text?: string; caption?: string; deleted?: boolean }>()
  webhooks = new Map<string, string>()
  files = new Map<string, { path: string; bytes: Uint8Array }>()
  /** Force the next call of a method to fail: method → Telegram error body. */
  failNext = new Map<string, { error_code: number; description: string; parameters?: Record<string, unknown> }>()

  get url(): string { return `http://127.0.0.1:${this.server!.port}` }

  addBot(b: FakeBot): this { this.bots.set(b.token, b); this.queues.set(b.token, []); return this }

  start(): this {
    this.server = Bun.serve({ port: 0, hostname: "127.0.0.1", fetch: (req) => this.handle(req) })
    return this
  }

  stop(): void {
    for (const p of this.polling.values()) { clearTimeout(p.timer); p.resolve([]) }
    this.polling.clear()
    this.server?.stop(true)
  }

  /** Queue an update for a bot (update_id is filled in). Wakes a waiting poller. */
  push(token: string, update: Record<string, any>): number {
    const u = { update_id: this.nextUpdateId++, ...update }
    this.queues.get(token)!.push(u)
    const p = this.polling.get(token)
    if (p) {
      const ready = this.take(token, p.offset)
      if (ready.length) { clearTimeout(p.timer); this.polling.delete(token); p.resolve(ready) }
    }
    return u.update_id
  }

  callsOf(method: string): FakeCall[] { return this.calls.filter((c) => c.method === method) }
  activePollers(): number { return this.polling.size }

  private take(token: string, offset: number): any[] {
    const q = this.queues.get(token)!
    // Confirming: everything below offset is dropped, as Telegram does.
    while (q.length && q[0].update_id < offset) q.shift()
    return q.slice(0, 100)
  }

  private ok(result: unknown) { return Response.json({ ok: true, result }) }
  private err(error_code: number, description: string, parameters?: Record<string, unknown>) {
    return Response.json({ ok: false, error_code, description, ...(parameters ? { parameters } : {}) }, { status: error_code })
  }

  private async handle(req: Request): Promise<Response> {
    const url = new URL(req.url)
    const file = /^\/file\/bot([^/]+)\/(.+)$/.exec(url.pathname)
    if (file) {
      const want = decodeURIComponent(file[2]!)
      const f = [...this.files.values()].find((x) => x.path === want)
      if (!this.bots.has(file[1]!) || !f) return new Response("not found", { status: 404 })
      return new Response(f.bytes)
    }
    const m = /^\/bot([^/]+)\/([A-Za-z]+)$/.exec(url.pathname)
    if (!m) return this.err(404, "Not Found")
    const [, token, method] = m as unknown as [string, string, string]
    const bot = this.bots.get(token)
    let params: Record<string, any> = {}
    const files: FakeCall["files"] = {}
    const ct = req.headers.get("content-type") ?? ""
    if (ct.includes("multipart/form-data")) {
      const form = await req.formData()
      for (const [k, v] of form.entries()) {
        if (typeof v === "string") { try { params[k] = JSON.parse(v) } catch { params[k] = v } }
        else files[k] = { name: (v as File).name, size: (v as File).size }
      }
      // Numbers that went through FormData come back as numbers above; ids that are strings stay strings.
    } else if (ct.includes("application/json")) {
      params = (await req.json().catch(() => ({}))) as Record<string, any>
    }
    if (!bot) return this.err(401, "Unauthorized")
    this.calls.push({ token, method, params, files })
    const forced = this.failNext.get(method)
    if (forced) { this.failNext.delete(method); return this.err(forced.error_code, forced.description, forced.parameters) }

    switch (method) {
      case "getMe":
        return this.ok({ id: bot.id, is_bot: true, first_name: bot.first_name ?? bot.username, username: bot.username, can_join_groups: true, can_read_all_group_messages: !!bot.can_read_all_group_messages, can_connect_to_business: !!bot.can_connect_to_business, supports_inline_queries: false })
      case "getWebhookInfo":
        return this.ok({ url: this.webhooks.get(token) ?? "", has_custom_certificate: false, pending_update_count: this.queues.get(token)!.length })
      case "deleteWebhook":
        this.webhooks.delete(token)
        return this.ok(true)
      case "getUpdates":
        return this.getUpdates(token, params, req.signal)
      case "getFile": {
        const f = this.files.get(String(params.file_id))
        return f ? this.ok({ file_id: params.file_id, file_unique_id: `u${params.file_id}`, file_size: f.bytes.length, file_path: f.path }) : this.err(400, "Bad Request: invalid file_id")
      }
      case "sendMessage": case "sendSticker": case "sendPhoto": case "sendDocument": case "sendVoice": case "sendAudio": case "sendVideo": case "sendAnimation": {
        const chat = String(params.chat_id)
        if (chat.startsWith("-999")) return this.err(403, "Forbidden: bot was kicked from the group chat")
        if (method === "sendMessage" && String(params.text ?? "").length > 4096) return this.err(400, "Bad Request: message is too long")
        if (params.caption && String(params.caption).length > 1024) return this.err(400, "Bad Request: message caption is too long")
        const id = (this.nextMsgId.get(chat) ?? 500) + 1
        this.nextMsgId.set(chat, id)
        this.sent.set(`${chat}/${id}`, { date: this.now, ...(params.text ? { text: params.text } : {}), ...(params.caption ? { caption: params.caption } : {}) })
        return this.ok({ message_id: id, date: this.now, chat: { id: Number(chat), type: Number(chat) < 0 ? "supergroup" : "private" }, from: { id: bot.id, is_bot: true, first_name: bot.username, username: bot.username }, ...(params.text ? { text: params.text } : {}), ...(params.caption ? { caption: params.caption } : {}), ...(params.business_connection_id ? { business_connection_id: params.business_connection_id } : {}) })
      }
      case "editMessageText": case "editMessageCaption": {
        const key = `${params.chat_id}/${params.message_id}`
        const s = this.sent.get(key)
        if (!s || s.deleted) return this.err(400, "Bad Request: message to edit not found")
        if (method === "editMessageText" && s.text === undefined) return this.err(400, "Bad Request: there is no text in the message to edit")
        const next = method === "editMessageText" ? params.text : params.caption
        if ((method === "editMessageText" ? s.text : s.caption) === next) return this.err(400, "Bad Request: message is not modified: specified new message content and reply markup are exactly the same as a current content and reply markup of the message")
        if (method === "editMessageText") s.text = next; else s.caption = next
        return this.ok({ message_id: Number(params.message_id), date: s.date, edit_date: this.now, chat: { id: Number(params.chat_id), type: "supergroup" } })
      }
      case "deleteMessage": case "deleteMessages": {
        const ids: number[] = method === "deleteMessage" ? [Number(params.message_id)] : params.message_ids
        for (const id of ids) {
          const s = this.sent.get(`${params.chat_id}/${id}`)
          if (!s || s.deleted) return this.err(400, "Bad Request: message to delete not found")
          if (this.now - s.date > 48 * 3600) return this.err(400, "Bad Request: message can't be deleted for everyone")
        }
        for (const id of ids) this.sent.get(`${params.chat_id}/${id}`)!.deleted = true
        return this.ok(true)
      }
      case "deleteBusinessMessages":
        return this.ok(true)
      case "setMessageReaction":
        return this.ok(true)
      case "getChat":
        return this.ok({ id: Number(params.chat_id), type: "supergroup", title: `Chat ${params.chat_id}` })
      default:
        return this.err(404, "Not Found: method not found")
    }
  }

  private getUpdates(token: string, params: Record<string, any>, signal: AbortSignal): Promise<Response> | Response {
    if (this.webhooks.get(token)) return this.err(409, "Conflict: can't use getUpdates method while webhook is active; use deleteWebhook to delete the webhook first")
    if (this.polling.has(token)) return this.err(409, "Conflict: terminated by other getUpdates request; make sure that only one bot instance is running")
    const offset = Number(params.offset ?? 0)
    const ready = this.take(token, offset)
    const timeout = Math.min(Number(params.timeout ?? 0), 2) // the fake never holds longer than 2 s
    if (ready.length || timeout === 0) return this.ok(ready)
    return new Promise((resolve) => {
      const done = (u: any[]) => resolve(this.ok(u))
      const timer = setTimeout(() => { this.polling.delete(token); done([]) }, timeout * 1000)
      this.polling.set(token, { offset, resolve: done, timer })
      signal.addEventListener("abort", () => {
        const p = this.polling.get(token)
        if (p?.timer === timer) { clearTimeout(timer); this.polling.delete(token) }
      }, { once: true })
    })
  }
}

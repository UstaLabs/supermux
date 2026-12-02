// src/channels/telegram-connector/api.ts
//
// A small Bot API client for the Channels Telegram connector (#187). It is deliberately separate from the frozen
// remote-control channel (../telegram, which uses grammy's Bot): Channels runs one long-poller per bot token and
// needs Business, topic and delete calls, the raw error fields (retry_after, migrate_to_chat_id) and an injectable
// API root so tests can point it at a fake Bot API server.
import { readFileSync } from "fs"
import { basename } from "path"

/** A failed Bot API call. `code` is Telegram's error_code (or 0 for a network failure). */
export class TgApiError extends Error {
  constructor(
    readonly method: string,
    readonly code: number,
    readonly description: string,
    readonly retryAfter?: number,
    readonly migrateToChatId?: number,
  ) {
    super(`telegram ${method}: ${code ? `${code} ` : ""}${description}`)
    this.name = "TgApiError"
  }
  /** Another getUpdates poller, or an active webhook, holds this token. */
  get isConflict(): boolean { return this.code === 409 }
  /** The token was revoked or is wrong. */
  get isUnauthorized(): boolean { return this.code === 401 || this.code === 404 }
}

export interface TgUser {
  id: number
  is_bot: boolean
  first_name: string
  last_name?: string
  username?: string
  language_code?: string
}

export interface TgBotInfo extends TgUser {
  can_join_groups?: boolean
  can_read_all_group_messages?: boolean
  can_connect_to_business?: boolean
}

export type TgUpdate = Record<string, any> & { update_id: number }

export type TgInputFile = { path: string } | { url: string } | { file_id: string }

export interface TgApiOptions {
  token: string
  /** e.g. https://api.telegram.org (default) or a fake server. No trailing slash. */
  apiRoot?: string
  fetch?: typeof fetch
}

/** The Bot API's own text limits. */
export const TG_TEXT_LIMIT = 4096
export const TG_CAPTION_LIMIT = 1024

export class TgApi {
  readonly token: string
  readonly apiRoot: string
  private readonly fetchImpl: typeof fetch

  constructor(opts: TgApiOptions) {
    this.token = opts.token
    this.apiRoot = (opts.apiRoot ?? "https://api.telegram.org").replace(/\/+$/, "")
    this.fetchImpl = opts.fetch ?? fetch
  }

  /** The bot's numeric id is the part of the token before the colon; it is public (it is the bot's user id). */
  static botIdOf(token: string): string | undefined {
    const m = /^(\d+):[A-Za-z0-9_-]{20,}$/.exec(token.trim())
    return m?.[1]
  }

  async call<T = any>(method: string, params: Record<string, unknown> = {}, opts: { signal?: AbortSignal; files?: Record<string, TgInputFile> } = {}): Promise<T> {
    const url = `${this.apiRoot}/bot${this.token}/${method}`
    let body: FormData | string
    let headers: Record<string, string> | undefined
    const uploads = Object.entries(opts.files ?? {}).filter(([, f]) => "path" in f) as Array<[string, { path: string }]>
    if (uploads.length > 0) {
      const form = new FormData()
      for (const [k, v] of Object.entries(params)) {
        if (v === undefined) continue
        form.append(k, typeof v === "string" ? v : JSON.stringify(v))
      }
      for (const [field, f] of uploads) {
        form.append(field, new Blob([readFileSync(f.path)]), basename(f.path))
      }
      body = form
    } else {
      const merged: Record<string, unknown> = { ...params }
      for (const [field, f] of Object.entries(opts.files ?? {})) merged[field] = "url" in f ? f.url : (f as { file_id: string }).file_id
      body = JSON.stringify(merged, (_k, v) => (v === undefined ? undefined : v))
      headers = { "content-type": "application/json" }
    }
    let res: Response
    try {
      res = await this.fetchImpl(url, { method: "POST", body, headers, signal: opts.signal })
    } catch (err: any) {
      if (err?.name === "AbortError") throw err
      // Never echo the URL: it carries the token.
      throw new TgApiError(method, 0, `network error: ${redact(String(err?.message ?? err), this.token)}`)
    }
    let json: any
    try {
      json = await res.json()
    } catch {
      throw new TgApiError(method, res.status, `non-JSON response (HTTP ${res.status})`)
    }
    if (!json?.ok) {
      throw new TgApiError(
        method,
        Number(json?.error_code ?? res.status),
        redact(String(json?.description ?? "unknown error"), this.token),
        json?.parameters?.retry_after,
        json?.parameters?.migrate_to_chat_id,
      )
    }
    return json.result as T
  }

  getMe(): Promise<TgBotInfo> { return this.call("getMe") }
  getWebhookInfo(): Promise<{ url: string; pending_update_count: number }> { return this.call("getWebhookInfo") }

  getUpdates(p: { offset?: number; timeout: number; allowed_updates?: string[] }, signal?: AbortSignal): Promise<TgUpdate[]> {
    return this.call("getUpdates", p, { signal })
  }

  getFile(file_id: string): Promise<{ file_id: string; file_path?: string; file_size?: number }> {
    return this.call("getFile", { file_id })
  }

  async downloadFile(file_path: string): Promise<Buffer> {
    if (file_path.startsWith("/") || file_path.split("/").includes("..")) throw new Error(`invalid file_path from telegram: ${JSON.stringify(file_path)}`) // platform-ok: url
    const res = await this.fetchImpl(`${this.apiRoot}/file/bot${this.token}/${file_path}`)
    if (!res.ok) throw new TgApiError("downloadFile", res.status, res.statusText || "file fetch failed")
    return Buffer.from(await res.arrayBuffer())
  }

  getChat(chat_id: string | number): Promise<Record<string, any>> { return this.call("getChat", { chat_id }) }
}

/** Remove a bot token from any text before it is logged or shown. */
export function redact(text: string, token: string): string {
  return token ? text.split(token).join("bot<token>") : text
}

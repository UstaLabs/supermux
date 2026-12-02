// #79 Channels — Loopback: a fake service for tests and demos. It keeps its chats in memory, echoes nothing on its
// own, and lets a test (or the debug route on a test broker) play "the other people" with inject(). Every capability
// is on by default and can be narrowed per account through config.capabilities, so the rules can be proven against
// any service's limits without that service.
import { EventEmitter } from "node:events"
import { mkdirSync, writeFileSync } from "node:fs"
import { join } from "node:path"
import type { Connector, ConnectorAccount, ConnectorCapabilities, ConnectorEvent, ConnectorResult, ConnectorSend, InboundRoomMessage } from "./connector"
import type { ChatInfo } from "./types"

export const LOOPBACK_CAPABILITIES: ConnectorCapabilities = {
  edit: { supported: true, window_sec: 900 },
  delete: { supported: true, window_sec: 2 * 86400 },
  react: true, reply: true, threads: false, groups: true, mentions: true,
  files: { kinds: ["photo", "document", "voice", "audio", "video"], max_bytes: 100 * 1024 * 1024 },
  reply_window_sec: null, read_receipts: true, send_rate: { per_minute: 20 }, instant: true,
}

export interface LoopbackSent { account: string; chat: string; ext_id: string; text: string; reply_to?: string; files?: ConnectorSend["files"]; at: string; edited?: string; deleted?: boolean; reactions: string[] }

interface LoopAccount { acc: ConnectorAccount; chats: Map<string, ChatInfo>; caps: ConnectorCapabilities; selfRef: string; fail?: { code: "service_error" | "logged_out"; message: string } }

export class LoopbackConnector implements Connector {
  readonly service = "loopback" as const
  private ee = new EventEmitter()
  private accounts = new Map<string, LoopAccount>()
  private seq = 0
  /** Everything sent through the connector, in order (what "the service" received). */
  readonly sent: LoopbackSent[] = []

  constructor(private readonly now: () => Date = () => new Date()) {}

  capabilities(account: string): ConnectorCapabilities { return this.accounts.get(account)?.caps ?? LOOPBACK_CAPABILITIES }
  async start(): Promise<void> {}
  async stop(): Promise<void> {}

  async openAccount(acc: ConnectorAccount): Promise<void> {
    const caps = { ...LOOPBACK_CAPABILITIES, ...(acc.config.capabilities as Partial<ConnectorCapabilities> | undefined) }
    const chats = new Map<string, ChatInfo>()
    for (const c of (acc.config.chats as ChatInfo[] | undefined) ?? []) chats.set(c.chat_ref, c)
    this.accounts.set(acc.id, { acc, chats, caps, selfRef: String(acc.config.self_ref ?? `self-${acc.id}`) })
    this.emit({ type: "status", account: acc.id, status: "connected" })
  }
  async closeAccount(account: string): Promise<void> { this.accounts.delete(account) }

  async login(account: string): Promise<ConnectorResult<void>> {
    const a = this.accounts.get(account)
    if (!a) return { ok: false, code: "not_found", message: "no such account" }
    this.emit({ type: "login", account, step: "done", address_masked: "loopback", self_ref: a.selfRef })
    return { ok: true, value: undefined }
  }

  async listChats(account: string): Promise<ConnectorResult<ChatInfo[]>> {
    const a = this.accounts.get(account)
    if (!a) return { ok: false, code: "not_found", message: "no such account" }
    return { ok: true, value: [...a.chats.values()] }
  }

  private check(account: string): LoopAccount | ConnectorResult<never> {
    const a = this.accounts.get(account)
    if (!a) return { ok: false, code: "not_found", message: "no such account" }
    if (a.fail) return { ok: false, code: a.fail.code, message: a.fail.message }
    return a
  }

  async send(req: ConnectorSend): Promise<ConnectorResult<{ ext_id: string; at: string }>> {
    const a = this.check(req.account); if ("ok" in a) return a
    const ext_id = `lb-${++this.seq}`
    const at = this.now().toISOString()
    this.sent.push({ account: req.account, chat: req.chat, ext_id, text: req.text, reply_to: req.reply_to, files: req.files, at, reactions: [] })
    return { ok: true, value: { ext_id, at } }
  }
  async edit(account: string, _chat: string, ext_id: string, text: string): Promise<ConnectorResult<{ at: string }>> {
    const a = this.check(account); if ("ok" in a) return a
    if (!a.caps.edit.supported) return { ok: false, code: "unsupported", message: "no edits" }
    const s = this.sent.find((x) => x.ext_id === ext_id)
    if (!s) return { ok: false, code: "not_found", message: "no such message" }
    s.edited = text
    return { ok: true, value: { at: this.now().toISOString() } }
  }
  async delete(account: string, _chat: string, ext_id: string): Promise<ConnectorResult<{ at: string }>> {
    const a = this.check(account); if ("ok" in a) return a
    if (!a.caps.delete.supported) return { ok: false, code: "unsupported", message: "no deletes" }
    const s = this.sent.find((x) => x.ext_id === ext_id)
    if (s) s.deleted = true
    return { ok: true, value: { at: this.now().toISOString() } }
  }
  async react(account: string, _chat: string, ext_id: string, emoji: string): Promise<ConnectorResult<void>> {
    const a = this.check(account); if ("ok" in a) return a
    const s = this.sent.find((x) => x.ext_id === ext_id)
    if (s) s.reactions.push(emoji)
    return { ok: true, value: undefined }
  }
  async markRead(): Promise<ConnectorResult<void>> { return { ok: true, value: undefined } }
  async fetchFile(account: string, ref: string): Promise<ConnectorResult<{ path: string; mime?: string; name?: string }>> {
    const a = this.check(account); if ("ok" in a) return a
    mkdirSync(a.acc.data_dir, { recursive: true })
    const path = join(a.acc.data_dir, ref.replace(/[^a-zA-Z0-9._-]/g, "_"))
    writeFileSync(path, `loopback file ${ref}\n`)
    return { ok: true, value: { path, mime: "text/plain", name: ref } }
  }

  on(_event: "event", handler: (ev: ConnectorEvent) => void): void { this.ee.on("event", handler) }
  private emit(ev: ConnectorEvent): void { this.ee.emit("event", ev) }

  /** The chats the core says are rooms, per account (setChats). */
  readonly roomChats = new Map<string, string[]>()
  async setChats(account: string, chats: string[]): Promise<void> { this.roomChats.set(account, chats) }

  // ---- test / demo controls ----------------------------------------------------------------------------------------

  /** Make a chat visible to the room picker. */
  addChat(account: string, chat: ChatInfo): void { this.accounts.get(account)?.chats.set(chat.chat_ref, chat) }
  selfRef(account: string): string { return this.accounts.get(account)?.selfRef ?? "" }
  /** Make every call fail (logged_out also reports the status, as a real service would). */
  setFailure(account: string, fail: LoopAccount["fail"]): void {
    const a = this.accounts.get(account); if (!a) return
    a.fail = fail
    if (fail?.code === "logged_out") this.emit({ type: "status", account, status: "logged_out", detail: fail.message })
  }

  /** Someone in the chat writes. Returns the service message id. */
  inject(account: string, chat: string, m: Partial<InboundRoomMessage> & { text: string; sender?: InboundRoomMessage["sender"] }): string {
    const info = this.accounts.get(account)?.chats.get(chat)
    const ext_id = m.ext_id ?? `lb-${++this.seq}`
    this.emit({
      type: "message", account,
      chat: { ref: chat, name: info?.name ?? chat, kind: info?.kind ?? "group" },
      message: {
        ext_id, at: m.at ?? this.now().toISOString(),
        sender: m.sender ?? { ref: "someone", name: "Someone", is_self: false },
        text: m.text, mentions: m.mentions ?? [], reply_to: m.reply_to ?? null, thread: m.thread ?? null,
        files: m.files ?? [], ...(m.subject ? { subject: m.subject } : {}), ...(m.addressed_to ? { addressed_to: m.addressed_to } : {}), ...(m.hops !== undefined ? { hops: m.hops } : {}),
      },
    })
    return ext_id
  }
  /** Any connector event (delivery, chat_moved, chat_left…), as a service would report it. */
  emitEvent(ev: ConnectorEvent): void { this.emit(ev) }
  injectEdit(account: string, chat: string, ext_id: string, text: string): void {
    this.emit({ type: "edited", account, chat, ext_id, text, at: this.now().toISOString(), by_self: false })
  }
  injectDelete(account: string, chat: string, ext_id: string): void {
    this.emit({ type: "deleted", account, chat, ext_id, at: this.now().toISOString(), by_self: false })
  }
  injectReaction(account: string, chat: string, ext_id: string, emoji: string, sender = { ref: "someone", name: "Someone", is_self: false }): void {
    this.emit({ type: "reaction", account, chat, ext_id, emoji, sender, at: this.now().toISOString() })
  }
}

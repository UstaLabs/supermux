// #184 WhatsApp (linked number): Connector v2 over our own whatsmeow sidecar (sidecars/whatsapp, supermux-wa).
//
// A thin pass-through, by design (CONTRACT.md): the sidecar already speaks ConnectorEvent shapes, so this file
// owns only what is the broker's side of the process: finding and verifying the binary, starting it, re-opening
// every account after a sidecar restart, where each account's session store lives, and turning replies into
// ConnectorResults. It decides nothing about rooms, mentions or who may send.
//
// Session stores: one per account, `<data_dir>/session.db` (0600, in the account's private 0700 dir), so forgetting
// an account is deleting its directory and two accounts never share keys. An account may instead name an existing
// store in `config.store` (absolute path): that is how the number linked on 2 Dec with ~/work/wa-login is adopted
// without a re-scan. `config.device_jid` pins the device when a store holds several; otherwise "auto".
import { renameSync, rmSync } from "fs"
import { files, proc } from "@supermux/platform"
import { createHash } from "crypto"
import { dirname, isAbsolute, join } from "path"
import type {
  Connector,
  ConnectorAccount,
  ConnectorCapabilities,
  ConnectorEvent,
  ConnectorResult,
  ConnectorSend,
} from "../../core/channels/connector"
import type { SidecarEvent, SidecarReply } from "../../core/channels/sidecar-protocol"
import type { ServiceInfo } from "../../core/channels/api"
import type { ChatInfo, FileKind } from "../../core/channels/types"
import { makeLogger } from "../../shared/log"
import { extFromMime } from "../../core/files/mime"
import { describeSidecar, resolveSidecarBinary, SIDECAR_BUILD_SCRIPT, sourceBuildDir, type SidecarBinary } from "./binary"
import { spawnProcess } from "../../core/process/launcher"
import { SidecarProcess } from "./sidecar"

const log = makeLogger("wa-linked")

/** WhatsApp's own limits for a linked device, as the UI and the room rules must read them. */
export const WHATSAPP_LINKED_CAPABILITIES: ConnectorCapabilities = {
  edit: { supported: true, window_sec: 15 * 60 },      // WhatsApp shows 15 min; whatsmeow allows 20
  delete: { supported: true, window_sec: 2 * 24 * 3600 }, // "delete for everyone" (~2 days 12 h on the service)
  react: true,
  reply: true,
  threads: false,
  groups: true,
  mentions: true,
  files: { kinds: ["photo", "video", "audio", "voice", "document", "sticker"] satisfies FileKind[], max_bytes: 100 * 1024 * 1024 },
  reply_window_sec: null,
  read_receipts: true,
  // a personal number automated too fast is what gets banned: a conservative ceiling, under the owner's own pace
  send_rate: { per_minute: 12 },
  instant: true,
}

/** Placeholders for message kinds the sidecar reports but Channels does not render yet. */
const UNSUPPORTED_TEXT: Record<string, string> = {
  location: "📍 A location",
  contact: "👤 A contact card",
  poll: "📊 A poll",
  event: "📅 An event",
}

/** Builds the sidecar for a source checkout; resolves when done. */
export type SidecarBuild = () => Promise<{ ok: true } | { ok: false; error: string }>

export interface WhatsAppConnectorOpts {
  stateDir: string
  /** Inject a binary (tests); default resolves it (embedded / source build / MUX_WA_SIDECAR_BIN). */
  binary?: SidecarBinary
  /** Extra sidecar flags (tests pass -no-version-check). */
  sidecarArgs?: string[]
  requestTimeoutMs?: number
  backoff?: number[]
  /** Source checkouts: how to build the sidecar when it is missing or stale (default: none, it stays unavailable). */
  build?: SidecarBuild
  /** Re-resolve the binary after a build (tests); default resolveSidecarBinary(stateDir). */
  resolve?: () => SidecarBinary
}

interface OpenAccount {
  acc: ConnectorAccount
  store: string
  deviceJid: string
}

export class WhatsAppConnector implements Connector {
  readonly service = "whatsapp" as const
  private handlers: Array<(ev: ConnectorEvent) => void> = []
  private accounts = new Map<string, OpenAccount>()
  private proc: SidecarProcess | null = null
  private bin: SidecarBinary
  private downReason: string | null = null
  private building: Promise<void> | null = null
  /** A source checkout's engine build, started by the first account that needs it — never by boot alone: a broker
   * with no WhatsApp account (every throwaway test broker) must not spend minutes of CPU building it. */
  private pendingBuild: SidecarBuild | null = null

  constructor(private opts: WhatsAppConnectorOpts) {
    this.bin = opts.binary ?? resolveSidecarBinary(opts.stateDir)
  }

  /** false when this broker cannot run WhatsApp (no sidecar in this build, or it will not start). */
  get available(): boolean { return (this.bin.ok || this.pendingBuild !== null) && this.downReason === null }
  get unavailableReason(): string | null {
    if (this.building) return "WhatsApp is getting ready (building its engine on first use, a few minutes)"
    return this.downReason ?? (this.bin.ok ? null : this.bin.reason)
  }
  /** The sidecar's hello (versions, WhatsApp Web version state, engine age) for Settings and the staleness alert. */
  get engine(): Record<string, unknown> | null { return this.proc?.lastHello ?? null }

  capabilities(_account: string): ConnectorCapabilities {
    return WHATSAPP_LINKED_CAPABILITIES
  }

  on(event: "event", handler: (ev: ConnectorEvent) => void): void {
    if (event === "event") this.handlers.push(handler)
  }

  async start(): Promise<void> {
    if (!this.bin.ok) {
      if (this.bin.buildable && this.opts.build) {
        // a source checkout: the engine is built in the background when the first account opens (minutes); accounts
        // wait as "connecting" meanwhile. Nothing is built for a broker that has no WhatsApp account.
        this.pendingBuild = this.opts.build
        if (this.accounts.size) this.startPendingBuild() // accounts opened before start: build now
        return
      }
      log.warn(`WhatsApp (linked number) unavailable: ${this.bin.reason}`)
      return
    }
    await this.startSidecar()
  }

  private startPendingBuild(): void {
    if (!this.pendingBuild || this.building) return
    const build = this.pendingBuild
    this.pendingBuild = null
    this.building = this.buildThenStart(build)
  }

  /** Resolves when a background engine build (source checkouts) has finished and the sidecar started, or failed. */
  get ready(): Promise<void> { return this.building ?? Promise.resolve() }

  private async buildThenStart(build: SidecarBuild): Promise<void> {
    const why = this.bin.ok ? "" : this.bin.reason
    log.info(`building the WhatsApp engine for this checkout (${why}); scripts/build-wa-sidecar.sh`)
    const r = await build()
    if (!r.ok) {
      this.building = null
      this.downReason = `the WhatsApp engine could not be built here: ${r.error}`
      log.error(this.downReason)
      for (const a of this.accounts.keys()) this.emit({ type: "status", account: a, status: "error", detail: `engine_unavailable: ${this.downReason}` })
      return
    }
    this.bin = this.opts.resolve ? this.opts.resolve() : resolveSidecarBinary(this.opts.stateDir)
    this.building = null
    if (!this.bin.ok) {
      this.downReason = this.bin.reason
      log.error(`the WhatsApp engine was built but is not usable: ${this.bin.reason}`)
      for (const a of this.accounts.keys()) this.emit({ type: "status", account: a, status: "error", detail: `engine_unavailable: ${this.bin.reason}` })
      return
    }
    log.info("the WhatsApp engine is built")
    await this.startSidecar() // its onReady opens every account that was added meanwhile
  }

  private async startSidecar(): Promise<void> {
    if (!this.bin.ok) return
    log.info(`starting ${describeSidecar(this.bin)}`)
    this.proc = new SidecarProcess({
      bin: this.bin.path,
      args: this.opts.sidecarArgs ?? (process.env.MUX_WA_SIDECAR_LOG ? ["-log", process.env.MUX_WA_SIDECAR_LOG] : []),
      env: sidecarEnv(),
      requestTimeoutMs: this.opts.requestTimeoutMs,
      backoff: this.opts.backoff,
      onEvent: (ev) => this.onSidecarEvent(ev),
      onReady: (hello) => this.onReady(hello),
      onDown: (reason) => {
        this.downReason = reason
        for (const a of this.accounts.keys()) this.emit({ type: "status", account: a, status: "error", detail: `engine_down: ${reason}` })
      },
    })
    try {
      await this.proc.start()
    } catch (err) {
      this.downReason = (err as Error).message
      log.error(`WhatsApp sidecar did not start: ${this.downReason}`)
    }
  }

  async stop(): Promise<void> {
    const p = this.proc
    this.proc = null
    await p?.stop()
  }

  async openAccount(acc: ConnectorAccount): Promise<void> {
    const cfgStore = typeof acc.config.store === "string" ? acc.config.store : ""
    if (cfgStore && !isAbsolute(cfgStore)) throw new Error("config.store must be an absolute path")
    files.mkdirPrivate(acc.data_dir, { recursive: true })
    const store = cfgStore || join(acc.data_dir, "session.db")
    const deviceJid = typeof acc.config.device_jid === "string" && acc.config.device_jid ? acc.config.device_jid : "auto"
    this.accounts.set(acc.id, { acc, store, deviceJid })
    this.startPendingBuild()
    await this.openInSidecar(acc.id)
  }

  async closeAccount(account: string, opts?: { forget?: boolean }): Promise<void> {
    const a = this.accounts.get(account)
    this.accounts.delete(account)
    if (this.proc) {
      const r = await this.proc.request("close", { account, forget: !!opts?.forget })
      if (!r.ok) log.warn(`close ${account}: ${r.error.message}`)
    }
    if (opts?.forget && a && a.store === join(a.acc.data_dir, "session.db")) {
      for (const f of [a.store, `${a.store}-wal`, `${a.store}-shm`]) rmSync(f, { force: true })
      rmSync(join(a.acc.data_dir, "media"), { recursive: true, force: true })
    }
  }

  async login(account: string, method: { kind: "qr" } | { kind: "phone"; phone: string } | { kind: "secrets" }): Promise<ConnectorResult<void>> {
    if (method.kind === "secrets") return { ok: false, code: "unsupported", message: "WhatsApp links by QR code or a phone pairing code" }
    const r = await this.call("login", { account, method: method.kind, ...(method.kind === "phone" ? { phone: method.phone } : {}) })
    return r.ok ? { ok: true, value: undefined } : r
  }

  async listChats(account: string): Promise<ConnectorResult<ChatInfo[]>> {
    const r = await this.call("chats", { account })
    return r.ok ? { ok: true, value: r.value.chats } : r
  }

  async send(req: ConnectorSend): Promise<ConnectorResult<{ ext_id: string; at: string }>> {
    if (req.thread) return { ok: false, code: "unsupported", message: "WhatsApp has no threads" }
    const { subject: _s, from_alias: _f, thread: _t, ...params } = req
    // uploads take time on a slow line: 100 MB at a few Mbit/s is minutes, not the default minute
    const timeout = req.files?.length ? 10 * 60_000 : undefined
    return this.call("send", params, timeout)
  }

  async edit(account: string, chat: string, ext_id: string, text: string): Promise<ConnectorResult<{ at: string }>> {
    return this.call("edit", { account, chat, ext_id, text })
  }

  async delete(account: string, chat: string, ext_id: string): Promise<ConnectorResult<{ at: string }>> {
    return this.call("revoke", { account, chat, ext_id })
  }

  async react(account: string, chat: string, ext_id: string, emoji: string, sender?: string): Promise<ConnectorResult<void>> {
    // sender: the reacted-to message's author, which WhatsApp needs in a group (the sidecar remembers recent ones)
    const r = await this.call("react", { account, chat, ext_id, emoji, ...(sender ? { sender } : {}) })
    return r.ok ? { ok: true, value: undefined } : r
  }

  async markRead(account: string, chat: string, ext_ids: string[]): Promise<ConnectorResult<void>> {
    const r = await this.call("mark_read", { account, chat, ext_ids })
    return r.ok ? { ok: true, value: undefined } : r
  }

  async fetchFile(account: string, ref: string): Promise<ConnectorResult<{ path: string; mime?: string; name?: string }>> {
    const a = this.accounts.get(account)
    if (!a) return { ok: false, code: "not_found", message: "this WhatsApp account is not open" }
    const dir = join(a.acc.data_dir, "media")
    files.mkdirPrivate(dir, { recursive: true })
    // the ref is the sidecar's opaque media handle (it carries the file's keys); name the file by its hash
    const dest = join(dir, createHash("sha256").update(ref).digest("hex").slice(0, 32))
    const r = await this.call("media", { account, ref, dest }, 5 * 60_000)
    if (!r.ok) return r
    // give it an extension the file store and previews understand
    const ext = r.value.mime ? extFromMime(r.value.mime.split(";")[0]!.trim()) : ""
    if (ext && !r.value.path.endsWith(`.${ext}`)) {
      const withExt = `${r.value.path}.${ext}`
      try {
        renameSync(r.value.path, withExt)
        return { ok: true, value: { ...r.value, path: withExt } }
      } catch {}
    }
    return { ok: true, value: r.value }
  }

  // ── internals ──────────────────────────────────────────────────────────────────────────────────────────────

  private async openInSidecar(account: string): Promise<void> {
    const a = this.accounts.get(account)
    if (!a || !this.proc) {
      if (a && this.building) this.emit({ type: "status", account, status: "connecting", detail: this.unavailableReason ?? undefined })
      else if (a && !this.available) this.emit({ type: "status", account, status: "error", detail: `engine_unavailable: ${this.unavailableReason}` })
      return
    }
    const r = await this.proc.request("open", { account, store: a.store, device_jid: a.deviceJid, own_identity: ownIdentity(a.acc) } as any)
    if (!r.ok) {
      const status = r.error.code === "logged_out" ? "logged_out" : "error"
      this.emit({ type: "status", account, status, detail: r.error.message })
      return
    }
    if (!r.result.linked) {
      // nothing linked yet: the add-account flow calls login next
      this.emit({ type: "status", account, status: "connecting", detail: "not linked yet" })
    }
  }

  /** After a sidecar (re)start: every account it served before is opened again. */
  private async onReady(hello: Record<string, unknown>): Promise<void> {
    this.downReason = null
    if (hello.engine_stale) {
      log.warn(`the WhatsApp engine is ${hello.engine_age_days} days old (whatsmeow ${hello.whatsmeow}); WhatsApp refuses old clients with 405`)
    }
    for (const id of this.accounts.keys()) await this.openInSidecar(id)
  }

  private onSidecarEvent(line: SidecarEvent): void {
    if (line.event === "ready") return
    const ev = { type: line.event, ...line.data } as ConnectorEvent
    if (ev.type === "message" && !ev.message.text) {
      const u = (ev.message as { unsupported?: string }).unsupported
      if (u) ev.message.text = UNSUPPORTED_TEXT[u] ?? `[A ${u} that supermux cannot show yet]`
    }
    if (ev.type === "login" && ev.step === "done") {
      // the device the account now owns; a per-account store holds just this one, so "auto" finds it next time
      const a = this.accounts.get(ev.account)
      const dj = (line.data as { device_jid?: string }).device_jid
      if (a && dj) a.deviceJid = a.store === join(a.acc.data_dir, "session.db") ? "auto" : dj
    }
    this.emit(ev)
  }

  private emit(ev: ConnectorEvent): void {
    for (const h of this.handlers) {
      try { h(ev) } catch (err) { log.error(`Channels event handler failed: ${(err as Error).message}`) }
    }
  }

  private async call<O extends "login" | "chats" | "send" | "edit" | "revoke" | "react" | "mark_read" | "media">(
    op: O, params: any, timeoutMs?: number,
  ): Promise<ConnectorResult<any>> {
    if (!this.proc || !this.available) {
      return { ok: false, code: "service_error", message: `WhatsApp is unavailable: ${this.unavailableReason ?? "the sidecar is not running"}` }
    }
    const r: SidecarReply = await this.proc.request(op, params, timeoutMs)
    if (r.ok) return { ok: true, value: r.result }
    return { ok: false, code: r.error.code, message: r.error.message, ...(r.error.retry_after_sec ? { retry_after_sec: r.error.retry_after_sec } : {}) }
  }
}

/** "Mine" or "A spare": the owner's own number keeps no chat list on disk (sidecar recentchats.go). Core passes the
 * account's own_identity on ConnectorAccount (or in config); unknown counts as the owner's own, the private side. */
export function ownIdentity(acc: ConnectorAccount): boolean {
  const v = (acc as { own_identity?: unknown }).own_identity ?? acc.config.own_identity
  return v !== false
}

/** The sidecar gets a minimal environment: what Go needs to find certificates, temp space and a proxy. */
function sidecarEnv(): Record<string, string> {
  const keep = ["PATH", "HOME", "TMPDIR", "TMP", "TEMP", "SystemRoot", "SYSTEMROOT", "windir", "USERPROFILE", "LOCALAPPDATA", "APPDATA",
    "HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy", "NO_PROXY", "no_proxy", "SSL_CERT_FILE", "SSL_CERT_DIR"]
  const env: Record<string, string> = {}
  for (const k of keep) if (process.env[k]) env[k] = process.env[k]!
  return env
}

/** The add-account step for a linked WhatsApp number, for GET /channels services. Live: it says when this build or
 * this machine cannot run the sidecar, and why. */
export function whatsappServiceInfo(c?: WhatsAppConnector): ServiceInfo {
  return {
    service: "whatsapp",
    how: "linked_number",
    available: c ? c.available : true,
    why_not: c && !c.available ? c.unavailableReason : null,
    connect: "qr_or_phone",
    fields: [],
    risk: "WhatsApp does not allow automating a personal number, and numbers have been banned for it. Use a spare number if you can. supermux never starts a chat, never sends in bulk, asks you first by default and keeps to a slow send rate.",
  }
}

/** For builtinConnectors(): the connector when this broker has a verified sidecar binary, else null (the core then
 * lists WhatsApp as not available here). `dataDir` is <STATE_DIR>/channels; runtime assets live under STATE_DIR. */
export function whatsappLinkedConnector(e: { env: Record<string, string | undefined>; dataDir: string; log: { info(ev: string, f?: Record<string, unknown>): void } }): WhatsAppConnector | null {
  const stateDir = dirname(e.dataDir)
  const bin = resolveSidecarBinary(stateDir, e.env)
  if (bin.ok) return new WhatsAppConnector({ stateDir, binary: bin })
  if (bin.buildable && e.env.MUX_WA_SIDECAR_BUILD !== "0") {
    // a source checkout (dev box, Docker-less self-host): the engine is built here with the pinned Go, like zmx's
    // build script, on first use and again whenever its sources change. MUX_WA_SIDECAR_BUILD=0 turns that off.
    e.log.info("channels_whatsapp_will_build", { reason: bin.reason })
    return new WhatsAppConnector({ stateDir, binary: bin, build: () => buildSidecarFromSource() })
  }
  e.log.info("channels_whatsapp_unavailable", { reason: bin.reason })
  return null
}

/** Runs scripts/build-wa-sidecar.sh for this machine into the checkout's build dir. */
export async function buildSidecarFromSource(timeoutMs = 20 * 60_000): Promise<{ ok: true } | { ok: false; error: string }> {
  let child
  try {
    child = spawnProcess(["bash", SIDECAR_BUILD_SCRIPT, "--out", sourceBuildDir()], { stdin: "ignore", stdout: "pipe", stderr: "pipe" })
  } catch (err) {
    return { ok: false, error: `cannot run the build script (bash is needed): ${(err as Error).message}` }
  }
  const timer = setTimeout(() => proc.stop(child, { graceMs: 2000 }), timeoutMs)
  const [out, err, code] = await Promise.all([new Response(child.stdout).text(), new Response(child.stderr).text(), child.exited])
  clearTimeout(timer)
  if (code === 0) {
    log.info(out.trim().split("\n").at(-1) ?? "built")
    return { ok: true }
  }
  const tail = (err || out).trim().split("\n").slice(-3).join(" | ")
  return { ok: false, error: `build-wa-sidecar.sh exited ${code}: ${tail}` }
}

/** The registry's factory: one connector (one sidecar process) serves every linked WhatsApp number. */
export function createWhatsAppConnector(opts: WhatsAppConnectorOpts): WhatsAppConnector {
  return new WhatsAppConnector(opts)
}

/**
 * #191: sessions use the user's Browser tabs. `supermux browser …` (any session) → an op here → a `browser_cmd` frame to
 * the ONE app device that runs the tab → its `browser_result`. The broker knows every tab (Browser views are workspace
 * views); a device says which tabs it can drive with `browser_live`. The app does the acting, the safety UI (strip,
 * highlight, take over, Stop) and the answers to `browser ask`; the broker routes, times out and remembers Stop.
 *
 * Which device: a tab already bound to an online device stays there; otherwise (and for `open`) the device the user last
 * messaged THIS session from, then the device last active that can drive tabs; `--device` overrides (design §1).
 */
import type { ViewDto, WorkspaceDto } from "../../core/workspace/dto"
import { browserStateError } from "../../core/workspace/browser-state"

export type BrowserOpResult = { ok: true; value: unknown } | { ok: false; error: string; code?: string; hint?: string }

/** What a device reports with `browser_live`. */
export type BrowserLive = { views: string[]; drive: boolean; platform?: string; states?: Record<string, string> }

export interface BrowserRelayDeps {
  listWorkspaces(): WorkspaceDto[]
  getView(viewId: string): ViewDto | undefined
  addView(workspaceId: string, url: string, title: string): ViewDto
  closeView(viewId: string): Promise<void>
  /** Sends one frame to every open socket of this device; false when it has none. */
  sendToDevice(deviceName: string, frame: object): boolean
  sessionName(sessionId: string): string | undefined
  /** #191 upload: stores a file of the broker's host for a device to fetch (GET /files/<id>); collected unused. */
  stageFile?(session: string, path: string): Promise<StagedFile>
  now?(): number
}

export type StagedFile = { id: string; name: string; mime: string; size: number }

/** What `browser upload` takes: per file, in all, and how many. */
export const UPLOAD_LIMITS = { fileBytes: 25 * 1024 * 1024, totalBytes: 50 * 1024 * 1024, files: 20 }

import { verbTimeoutMs } from "../../shared/browser-ops"
export { BROWSER_VERBS, BROWSER_OPS } from "../../shared/browser-ops"

type Pending = { resolve: (r: BrowserOpResult) => void; device: string; view: string; session: string; timer: ReturnType<typeof setTimeout> }

export class BrowserRelay {
  private live = new Map<string, BrowserLive>()
  private lastActive = new Map<string, number>()
  /** session → the device its user last messaged it from. */
  private lastSendDevice = new Map<string, string>()
  /** view → the device that runs it for sessions. */
  private bound = new Map<string, string>()
  /** views a session opened (only those can be closed by it). */
  private opened = new Map<string, string>()
  /** `${session}|${view}`: the user pressed Stop; cleared by their next message to that session. */
  private stopped = new Set<string>()
  private pending = new Map<string, Pending>()
  /** session → the tab it used last (the default when a command names none). */
  private lastTab = new Map<string, string>()
  private seq = 0

  constructor(private deps: BrowserRelayDeps) {}

  private now() { return this.deps.now?.() ?? Date.now() }

  // ---- device side -------------------------------------------------------------------------------------------------

  /** Any frame from a device (or a message it sent) makes it the most recently active. */
  touch(device: string): void { this.lastActive.set(device, this.now()) }

  /** The user sent a message to this session from this device. */
  noteSend(device: string, session: string): void {
    this.lastSendDevice.set(session, device)
    this.touch(device)
    for (const k of [...this.stopped]) if (k.startsWith(`${session}|`)) this.stopped.delete(k)
  }

  onLive(device: string, frame: { views?: unknown; drive?: unknown; platform?: unknown; states?: unknown }): void {
    const views = Array.isArray(frame.views) ? frame.views.filter((v): v is string => typeof v === "string") : []
    const states = frame.states && typeof frame.states === "object" ? (frame.states as Record<string, string>) : undefined
    this.live.set(device, { views, drive: frame.drive === true, ...(typeof frame.platform === "string" ? { platform: frame.platform } : {}), ...(states ? { states } : {}) })
  }

  /** The user pressed Stop on a tab while this session used it. */
  onStop(device: string, frame: { view?: unknown; session?: unknown }): void {
    if (typeof frame.view !== "string" || typeof frame.session !== "string") return
    this.stopped.add(`${frame.session}|${frame.view}`)
    for (const [id, p] of this.pending) if (p.view === frame.view && p.session === frame.session) this.settle(id, { ok: false, error: "the user pressed Stop on this tab; wait for their next message", code: "stopped" })
    void device
  }

  onResult(device: string, frame: { id?: unknown; ok?: unknown; value?: unknown; error?: unknown; code?: unknown; hint?: unknown }): void {
    if (typeof frame.id !== "string") return
    const p = this.pending.get(frame.id)
    if (!p || p.device !== device) return
    this.settle(frame.id, frame.ok === true
      ? { ok: true, value: frame.value ?? null }
      : { ok: false, error: typeof frame.error === "string" ? frame.error : "failed", ...(typeof frame.code === "string" ? { code: frame.code } : {}), ...(typeof frame.hint === "string" ? { hint: frame.hint } : {}) })
  }

  /** A device's last socket closed: its tabs are no longer live and what it was running fails. */
  onDeviceGone(device: string): void {
    this.live.delete(device)
    for (const [id, p] of this.pending) if (p.device === device) this.settle(id, { ok: false, error: `${device} went offline or to the background`, code: "asleep", hint: `open supermux on ${device}` })
  }

  private settle(id: string, r: BrowserOpResult) {
    const p = this.pending.get(id)
    if (!p) return
    this.pending.delete(id)
    clearTimeout(p.timer)
    p.resolve(r)
  }

  // ---- routing -----------------------------------------------------------------------------------------------------

  private drivers(): string[] {
    return [...this.live].filter(([, l]) => l.drive).map(([d]) => d)
      .sort((a, b) => (this.lastActive.get(b) ?? 0) - (this.lastActive.get(a) ?? 0))
  }

  /** The device a NEW tab (or an unbound one) goes to for this session; undefined when none can drive tabs. */
  pickDevice(session: string, requested?: string): { device?: string; error?: BrowserOpResult } {
    const drivers = this.drivers()
    if (requested) {
      const hit = drivers.find((d) => d === requested) ?? drivers.find((d) => d.toLowerCase() === requested.toLowerCase())
      if (hit) return { device: hit }
      return { error: { ok: false, error: `no device named "${requested}" with a Browser is online`, code: "not_found", hint: drivers.length ? `online: ${drivers.join(", ")}` : undefined } }
    }
    const last = this.lastSendDevice.get(session)
    if (last && drivers.includes(last)) return { device: last }
    if (drivers[0]) return { device: drivers[0] }
    return { error: { ok: false, error: "no device with a Browser is online", code: "not_found", hint: "open supermux on a desktop or phone" } }
  }

  /** Where this tab runs: its bound device if online, else the session's device if it holds it live, else any holder. */
  private deviceFor(session: string, view: string, requested?: string): { device?: string; error?: BrowserOpResult } {
    if (requested) return this.pickDevice(session, requested)
    const b = this.bound.get(view)
    if (b && this.live.get(b)?.drive) return { device: b }
    const holders = this.drivers().filter((d) => this.live.get(d)!.views.includes(view))
    const last = this.lastSendDevice.get(session)
    if (last && holders.includes(last)) return { device: last }
    if (holders[0]) return { device: holders[0] }
    return this.pickDevice(session)
  }

  // ---- tabs --------------------------------------------------------------------------------------------------------

  private browserViews(): Array<{ view: ViewDto; workspace: WorkspaceDto }> {
    const out: Array<{ view: ViewDto; workspace: WorkspaceDto }> = []
    for (const w of this.deps.listWorkspaces()) {
      if (w.archived_at) continue
      for (const v of w.views) if (v.kind === "browser") out.push({ view: v, workspace: w })
    }
    return out
  }

  /** A tab by full id or a unique prefix (the CLI shows 8 characters). */
  private resolveTab(ref: string): { view?: ViewDto; error?: BrowserOpResult } {
    const all = this.browserViews().map((x) => x.view)
    const hit = all.find((v) => v.id === ref) ?? (() => { const m = all.filter((v) => ref.length >= 4 && v.id.startsWith(ref)); return m.length === 1 ? m[0] : undefined })()
    if (hit) return { view: hit }
    return { error: { ok: false, error: `no tab ${ref}`, code: "not_found", hint: "supermux browser tabs" } }
  }

  private stateOf(session: string, view: string, device?: string): string {
    if (this.stopped.has(`${session}|${view}`)) return "stopped"
    for (const p of this.pending.values()) if (p.view === view) return "acting"
    const s = device ? this.live.get(device)?.states?.[view] : undefined
    if (s) return s
    return device && this.live.get(device)?.views.includes(view) ? "idle" : "asleep"
  }

  tabs(session: string): Array<{ tab: string; id: string; device: string | null; title: string; url: string | null; state: string; workspace: string; mine: boolean }> {
    return this.browserViews().map(({ view, workspace }) => {
      const r = this.deviceFor(session, view.id)
      const device = r.device && (this.bound.get(view.id) === r.device || this.live.get(r.device)?.views.includes(view.id)) ? r.device : null
      const url = (view.state as { url?: string } | undefined)?.url ?? null
      return { tab: view.id.slice(0, 8), id: view.id, device, title: view.title ?? (url ? hostOf(url) : "New tab"), url, state: this.stateOf(session, view.id, device ?? undefined), workspace: workspace.name, mine: this.opened.get(view.id) === session }
    })
  }

  /** The workspace a session's new tabs go into: the one showing its chat, else the one it leads, else the first. */
  private workspaceFor(session: string): WorkspaceDto | undefined {
    const ws = this.deps.listWorkspaces().filter((w) => !w.archived_at)
    return ws.find((w) => w.views.some((v) => v.kind === "chat" && (v.state as { sessionId?: string } | undefined)?.sessionId === session))
      ?? ws.find((w) => w.primary_session_id === session) ?? ws[0]
  }

  // ---- ops ---------------------------------------------------------------------------------------------------------

  async op(session: string, name: string, args: Record<string, unknown> = {}): Promise<BrowserOpResult> {
    const verb = name.replace(/^browser_/, "")
    if (verb === "tabs") return { ok: true, value: this.tabs(session) }
    const requested = typeof args.device === "string" && args.device ? args.device : undefined

    if (verb === "open") {
      const url = typeof args.url === "string" ? normalizeUrl(args.url) : undefined
      if (!url || browserStateError({ url })) return { ok: false, error: "open needs an http or https URL", code: "usage" }
      const pick = this.pickDevice(session, requested)
      if (!pick.device) return pick.error!
      const w = this.workspaceFor(session)
      if (!w) return { ok: false, error: "no workspace to open the tab in", code: "not_found" }
      const view = this.deps.addView(w.id, url, hostOf(url))
      this.bound.set(view.id, pick.device)
      this.opened.set(view.id, session)
      this.lastTab.set(session, view.id)
      const r = await this.send(session, pick.device, view.id, "open", { url, focus: args.focus === true })
      if (!r.ok) return r
      return { ok: true, value: { tab: view.id.slice(0, 8), id: view.id, device: pick.device, url, ...(isObj(r.value) ? r.value : {}) } }
    }

    const ref = typeof args.tab === "string" && args.tab ? args.tab : this.lastTab.get(session)
    if (!ref) return { ok: false, error: "which tab? (--tab T; supermux browser tabs)", code: "usage" }
    const t = this.resolveTab(ref)
    if (!t.view) return t.error!
    const view = t.view
    this.lastTab.set(session, view.id)

    if (verb === "close") {
      if (this.opened.get(view.id) !== session) return { ok: false, error: "you can only close tabs you opened; use release when you are done with one", code: "owner_only" }
      await this.deps.closeView(view.id)
      this.bound.delete(view.id); this.opened.delete(view.id)
      return { ok: true, value: { tab: view.id.slice(0, 8), closed: true } }
    }
    if (this.stopped.has(`${session}|${view.id}`)) return { ok: false, error: "the user pressed Stop on this tab; it is refused until their next message to you", code: "stopped" }

    const d = this.deviceFor(session, view.id, requested)
    if (!d.device) return d.error!
    this.bound.set(view.id, d.device)
    const { tab: _t, device: _d, ...rest } = args
    if (verb === "upload") {
      const staged = await this.stage(session, rest.paths)
      if (!Array.isArray(staged)) return staged
      const { paths: _p, ...more } = rest
      return await this.send(session, d.device, view.id, verb, { ...more, files: staged })
    }
    return await this.send(session, d.device, view.id, verb, rest)
  }

  /** The files of `browser upload`, checked and stored for the device; or why not. */
  private async stage(session: string, paths: unknown): Promise<StagedFile[] | BrowserOpResult> {
    const list = Array.isArray(paths) ? paths.filter((p): p is string => typeof p === "string" && p.length > 0) : []
    if (!list.length) return { ok: false, error: "which files? (browser upload REF FILE...)", code: "usage" }
    if (list.length > UPLOAD_LIMITS.files) return { ok: false, error: `at most ${UPLOAD_LIMITS.files} files at once`, code: "usage" }
    if (!this.deps.stageFile) return { ok: false, error: "this broker can't hand files to a device", code: "failed" }
    const out: StagedFile[] = []
    let total = 0
    for (const path of list) {
      const f = Bun.file(path)
      if (!(await f.exists())) return { ok: false, error: `no file ${path}`, code: "not_found" }
      if (f.size > UPLOAD_LIMITS.fileBytes) return { ok: false, error: `${path} is ${mb(f.size)}; a file can be at most ${mb(UPLOAD_LIMITS.fileBytes)}`, code: "usage" }
      total += f.size
      if (total > UPLOAD_LIMITS.totalBytes) return { ok: false, error: `the files add up to more than ${mb(UPLOAD_LIMITS.totalBytes)}`, code: "usage" }
      out.push(await this.deps.stageFile(session, path))
    }
    return out
  }

  private send(session: string, device: string, view: string, verb: string, args: Record<string, unknown>): Promise<BrowserOpResult> {
    const id = `b${this.now().toString(36)}${(++this.seq).toString(36)}`
    const frame = { type: "browser_cmd", id, view, verb, args, session: { id: session, name: this.deps.sessionName(session) ?? "A session" } }
    return new Promise<BrowserOpResult>((resolve) => {
      const ms = verbTimeoutMs(verb, args)
      const timer = setTimeout(() => this.settle(id, { ok: false, error: `${verb} timed out after ${Math.round(ms / 1000)} s`, code: "timeout" }), ms)
      this.pending.set(id, { resolve, device, view, session, timer })
      if (!this.deps.sendToDevice(device, frame)) this.settle(id, { ok: false, error: `${device} is offline`, code: "asleep", hint: `open supermux on ${device}` })
    })
  }
}

function mb(n: number): string { return `${Math.round(n / 1024 / 102.4) / 10} MB` }
function isObj(v: unknown): v is Record<string, unknown> { return !!v && typeof v === "object" && !Array.isArray(v) }
function hostOf(url: string): string { try { return new URL(url).host } catch { return url } }
/** "bazaar.example" → "https://bazaar.example"; anything with a scheme is left for the state check. */
export function normalizeUrl(u: string): string {
  const s = u.trim()
  if (/^[a-z][a-z0-9+.-]*:\/\//i.test(s) || /^(javascript|data|file|about|blob):/i.test(s)) return s
  return /^(localhost|127\.|\[::1\])/i.test(s) ? `http://${s}` : `https://${s}`
}

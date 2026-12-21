// Git is optional: agents run in any folder, and git adds worktrees, the finish flow, diffs and change
// status. On a Mac without the Command Line Tools every git run pops Apple's install dialog, so the
// broker has to know whether there is a real git before anything runs one.
//
// This module is the broker's single answer to "is there a usable git here?":
//   - darwin: the first `git` on PATH (past our own shim) is not Apple's stub, or `xcode-select -p`
//     succeeds. While missing, `clt-guard`'s failing shim stays first on PATH (no dialogs).
//   - linux: a `git` resolvable on PATH.
//   - win32: a `git` on PATH, or — because an installer only updates the REGISTRY Path, never this
//     running process's — in the fresh user/machine registry Path or Git for Windows' default dirs.
// While git is missing it re-checks every 10 s (async, never blocking the event loop); the moment
// git appears it fixes PATH (drops the shim / adds git's dir), flips the state and tells its
// listeners (the WS `host_requirements` frame, tmux's global PATH).
//
// Nothing is bundled (the user's decision): the install action is one click into the OS's own
// installer — `xcode-select --install` on macOS, `winget` (or the download page) on Windows — and
// a hint on Linux.
import { spawnCommand } from "../process/launcher"
import { runCommand } from "../process/run"
// platform-ok: builds the Windows install's paths, with win32 on any host so its tests run anywhere
import { delimiter, win32 as winPath } from "path"
import { APPLE_GIT_STUB, applyCltGuard, noCltDir } from "./clt-guard"
import { registry, Unsupported } from "@supermux/platform"
import { powershell, readRegistryPathVia, REGISTRY_PATH_KEYS } from "../windows/user-install"

export type GitInstall = "xcode-select" | "mingit" | "winget" | "browser" | "manual"

export interface GitRequirement {
  ok: boolean
  install: GitInstall
  hint: string
  /** A tracked install (winget) is running on this computer. */
  installing?: boolean
  /** The last tracked install ended without git (declined, cancelled or failed). */
  installError?: string
  /** What the running install is doing differently (e.g. MinGit failed, winget is the fallback). */
  installNote?: string
}

/** The tracked install's progress, merged into [GitRequirement] while git is missing. */
export interface GitInstallStatus {
  installing: boolean
  installError?: string
  installNote?: string
}

export interface HostRequirements {
  git: GitRequirement
}

export const GIT_WINDOWS_DOWNLOAD_URL = "https://git-scm.com/download/win"
export const GIT_HINT_DARWIN = "Install Apple's Command Line Tools (xcode-select --install)"
export const GIT_HINT_MINGIT = "Install git for this user (MinGit, no admin rights needed)"
export const GIT_HINT_WINGET = "Install Git for Windows with winget"
export const GIT_HINT_WINDOWS_BROWSER = `Download Git for Windows from ${GIT_WINDOWS_DOWNLOAD_URL}`
export const GIT_HINT_LINUX = "Install git with your package manager (e.g. sudo apt install git)"

export const GIT_RECHECK_MS = 10_000

/** `Bun.which` over an explicit PATH; null when absent. */
export function bunWhich(bin: string, path: string): string | null {
  try {
    return Bun.which(bin, { PATH: path }) ?? null
  } catch {
    return null
  }
}

export type RegistryScope = "user" | "machine"

/** How often PowerShell may read a registry `Path` where Bun has no ffi (a Windows ARM64 source run). */
export const REGISTRY_FALLBACK_MS = 60_000

export interface RegistryPathDeps {
  /** The raw value in place (RegGetValueW); throws Unsupported where Bun has no ffi. */
  native: (scope: RegistryScope) => string | null
  /** The same value through PowerShell, as base64 UTF-16LE: a process for every read. */
  powershell: (scope: RegistryScope) => Promise<string | null>
  now: () => number
}

/**
 * A registry `Path` reader for the git re-check. It reads in place through advapi32, so a tick starts no process
 * (#100: it was two PowerShells every 10 s for as long as git was missing). Where Bun has no ffi it falls back to
 * PowerShell, at most once every [fallbackMs] per scope. Any failure reads as null, "nothing there".
 */
export function registryPathReader(deps: RegistryPathDeps, fallbackMs = REGISTRY_FALLBACK_MS): (scope: RegistryScope) => Promise<string | null> {
  const last = new Map<RegistryScope, { at: number; value: Promise<string | null> }>()
  return async (scope) => {
    try {
      return deps.native(scope)
    } catch (err) {
      if (!(err instanceof Unsupported)) return null
    }
    const hit = last.get(scope)
    if (hit && deps.now() - hit.at < fallbackMs) return hit.value
    const value = deps.powershell(scope).catch(() => null)
    last.set(scope, { at: deps.now(), value })
    return value
  }
}

/**
 * The real registry reader: the raw value in place, else through PowerShell as base64 UTF-16LE (`reg query` prints in
 * the OEM code page, which turned non-ASCII dirs into U+FFFD).
 */
export const readRegistryPath = registryPathReader({
  native: (scope) => registry.readString(scope, REGISTRY_PATH_KEYS[scope], "Path"),
  powershell: (scope) => readRegistryPathVia(powershell, scope),
  now: Date.now,
})

/** The real async `xcode-select -p`: its exit code, 1 on any failure (5 s cap). */
export async function xcodeSelectExit(): Promise<number> {
  const r = await runCommand("xcode-select", ["-p"], { timeoutMs: 5_000 })
  return r.code === 0 ? 0 : typeof r.code === "number" ? r.code : 1
}

export interface GitCheckDeps {
  platform: NodeJS.Platform
  /** The first `bin` on [path], or null. */
  which: (bin: string, path: string) => string | null
  /** `xcode-select -p`'s exit code, synchronously: the boot check only (before listen). */
  runXcodeSelectSync: () => number
  /** `xcode-select -p`'s exit code: every re-check. */
  runXcodeSelect: () => Promise<number>
  /** win32: the registry `Path` for [scope], null when absent. Defaults to none. */
  readRegistryPath?: (scope: RegistryScope) => Promise<string | null>
  stateDir: string
  env: Record<string, string | undefined>
}

/** What a re-check found: git, and on Windows the dir to add to PATH when it was off-PATH. */
export interface GitFound {
  found: boolean
  addDir?: string
}

/** PATH without our own failing-git shim dir: the shim is never "a git". */
export function pathWithoutShim(path: string | undefined, stateDir: string): string {
  const shim = noCltDir(stateDir)
  return (path ?? "").split(delimiter).filter((d) => d && d !== shim).join(delimiter)
}

/** `%VAR%` → env value (case-insensitive, as Windows does); unknown vars stay as written. */
export function expandWindowsVars(s: string, env: Record<string, string | undefined>): string {
  return s.replace(/%([^%]+)%/g, (whole, name: string) => {
    const key = Object.keys(env).find((k) => k.toLowerCase() === name.toLowerCase())
    const v = key ? env[key] : undefined
    return v ?? whole
  })
}

/** Git for Windows' default install dirs (per-user first, then machine-wide). */
export function windowsGitDefaultDirs(env: Record<string, string | undefined>): string[] {
  const dirs: string[] = []
  const local = expandWindowsVars("%LOCALAPPDATA%", env)
  if (!local.includes("%")) dirs.push(winPath.join(local, "Programs", "Git", "cmd"))
  const pf = expandWindowsVars("%ProgramFiles%", env)
  if (!pf.includes("%")) dirs.push(winPath.join(pf, "Git", "cmd"))
  return dirs
}

/** The boot check: synchronous, PATH only (plus `xcode-select -p` behind Apple's stub). */
export function checkGitSync(deps: GitCheckDeps): boolean {
  const git = deps.which("git", pathWithoutShim(deps.env.PATH, deps.stateDir))
  if (deps.platform === "darwin") {
    if (!git) return false
    if (git !== APPLE_GIT_STUB) return true
    return deps.runXcodeSelectSync() === 0
  }
  return git !== null
}

/** The re-check: async; on Windows it also looks where an installer puts git, off this PATH. */
export async function checkGit(deps: GitCheckDeps): Promise<GitFound> {
  const git = deps.which("git", pathWithoutShim(deps.env.PATH, deps.stateDir))
  if (deps.platform === "darwin") {
    if (!git) return { found: false }
    if (git !== APPLE_GIT_STUB) return { found: true }
    return { found: (await deps.runXcodeSelect()) === 0 }
  }
  if (git !== null) return { found: true }
  if (deps.platform !== "win32") return { found: false }

  const read = deps.readRegistryPath ?? (async () => null)
  const [user, machine] = await Promise.all([read("user").catch(() => null), read("machine").catch(() => null)])
  const fromRegistry = [user, machine]
    .flatMap((p) => (p ?? "").split(";"))
    .map((d) => expandWindowsVars(d.trim(), deps.env))
    .filter(Boolean)
  const seen = new Set<string>()
  for (const dir of [...fromRegistry, ...windowsGitDefaultDirs(deps.env)]) {
    const key = dir.toLowerCase()
    if (seen.has(key)) continue
    seen.add(key)
    if (deps.which("git", dir)) return { found: true, addDir: dir }
  }
  return { found: false }
}

/** How this OS installs git, and what to tell the user. */
export function gitInstallFor(
  platform: NodeJS.Platform,
  which: (bin: string, path: string) => string | null,
  path: string,
  /** win32: the broker can unpack MinGit per user (the default one-click install). */
  minGit = false,
): { install: GitInstall; hint: string } {
  if (platform === "darwin") return { install: "xcode-select", hint: GIT_HINT_DARWIN }
  if (platform === "win32") {
    if (minGit) return { install: "mingit", hint: GIT_HINT_MINGIT }
    return which("winget", path)
      ? { install: "winget", hint: GIT_HINT_WINGET }
      : { install: "browser", hint: GIT_HINT_WINDOWS_BROWSER }
  }
  return { install: "manual", hint: GIT_HINT_LINUX }
}

export interface GitRequirementDeps extends GitCheckDeps {
  /** win32: report the MinGit one-click install (the broker has [installMinGit]). */
  minGit?: boolean
  setInterval?: (fn: () => void, ms: number) => unknown
  clearInterval?: (handle: unknown) => void
  intervalMs?: number
  log?: (event: string, data: Record<string, unknown>) => void
  /** Git appeared and PATH changed (e.g. push it into tmux's global env). Best-effort. */
  onPathChanged?: (path: string) => void
}

/**
 * The broker's live git requirement. [start] runs once at boot, synchronously (before anything
 * spawns git and before listen); while git is missing a 10 s timer re-checks asynchronously and,
 * once git is found, turns git features on.
 */
export class GitRequirementMonitor {
  private state: GitRequirement
  private installStatus: GitInstallStatus | undefined
  private timer: unknown = undefined
  private inflight: Promise<boolean> | undefined
  private readonly listeners = new Set<(r: HostRequirements) => void>()

  constructor(private readonly deps: GitRequirementDeps) {
    this.state = { ok: true, ...this.installInfo() }
  }

  private installInfo() {
    return gitInstallFor(this.deps.platform, this.deps.which, pathWithoutShim(this.deps.env.PATH, this.deps.stateDir), this.deps.minGit)
  }

  /** The boot check. On darwin, Apple's stub without the developer tools also gets the shim. */
  start(): GitRequirement {
    let ok: boolean
    const git = this.deps.which("git", pathWithoutShim(this.deps.env.PATH, this.deps.stateDir))
    if (this.deps.platform === "darwin" && git === APPLE_GIT_STUB) {
      // clt-guard writes the shim and prepends it exactly when the stub would open a dialog.
      ok = !applyCltGuard({ ...this.deps, runXcodeSelect: this.deps.runXcodeSelectSync }).gitUnavailable
    } else {
      // No git at all (or not a Mac): there is no stub to shim. Spawns of a missing git fail with
      // ENOENT, and the session refusal keeps most of them from happening at all.
      ok = checkGitSync(this.deps)
    }
    this.state = { ok, ...this.installInfo() }
    if (!ok) {
      this.deps.log?.("git_missing", { platform: this.deps.platform, install: this.state.install })
      this.startTimer()
    }
    return this.state
  }

  get git(): GitRequirement {
    if (this.state.ok || !this.installStatus) return { ...this.state }
    const { installing, installError, installNote } = this.installStatus
    return { ...this.state, installing, ...(installError ? { installError } : {}), ...(installNote ? { installNote } : {}) }
  }

  /** The install button's run started or ended: report it to every client (`/host`, the frame). */
  setInstallStatus(status: GitInstallStatus): void {
    this.installStatus = status
    if (!this.state.ok) this.emit()
  }

  get ok(): boolean {
    return this.state.ok
  }

  requirements(): HostRequirements {
    return { git: this.git }
  }

  onChange(fn: (r: HostRequirements) => void): () => void {
    this.listeners.add(fn)
    return () => this.listeners.delete(fn)
  }

  /** One re-check (overlapping calls share one). Resolves true when it flipped to "git found". */
  recheck(): Promise<boolean> {
    if (this.inflight) return this.inflight
    this.inflight = this.doRecheck().finally(() => { this.inflight = undefined })
    return this.inflight
  }

  private async doRecheck(): Promise<boolean> {
    if (this.state.ok) {
      this.stopTimer()
      return false
    }
    let r: GitFound
    try {
      r = await checkGit(this.deps)
    } catch (err) {
      this.deps.log?.("git_recheck_failed", { err: String(err) })
      return false
    }
    if (this.state.ok) return false // a stop()/concurrent path already settled it
    const info = this.installInfo()
    if (!r.found) {
      // winget can appear (or vanish) while we wait: keep the action current.
      if (info.install !== this.state.install || info.hint !== this.state.hint) {
        this.state = { ok: false, ...info }
        this.emit()
      }
      return false
    }
    const rest = pathWithoutShim(this.deps.env.PATH, this.deps.stateDir)
    this.deps.env.PATH = r.addDir ? [r.addDir, rest].filter(Boolean).join(delimiter) : rest
    this.state = { ok: true, ...this.installInfo() }
    this.stopTimer()
    this.deps.log?.("git_found", { platform: this.deps.platform, addedDir: r.addDir })
    try {
      this.deps.onPathChanged?.(this.deps.env.PATH)
    } catch (err) {
      this.deps.log?.("git_path_propagation_failed", { err: String(err) })
    }
    this.emit()
    return true
  }

  stop(): void {
    this.stopTimer()
  }

  private emit() {
    const r = this.requirements()
    for (const fn of this.listeners) {
      try {
        fn(r)
      } catch (err) {
        this.deps.log?.("git_requirement_listener_failed", { err: String(err) })
      }
    }
  }

  private startTimer() {
    if (this.timer !== undefined) return
    const set = this.deps.setInterval ?? ((fn: () => void, ms: number) => setInterval(fn, ms))
    const h = set(() => { void this.recheck() }, this.deps.intervalMs ?? GIT_RECHECK_MS)
    ;(h as { unref?: () => void } | undefined)?.unref?.()
    this.timer = h
  }

  private stopTimer() {
    if (this.timer === undefined) return
    const clear = this.deps.clearInterval ?? ((h: unknown) => clearInterval(h as ReturnType<typeof setInterval>))
    clear(this.timer)
    this.timer = undefined
  }
}

/** `tmux set-environment -g PATH <path>`: new tmux windows lose the shim. Async, errors ignored. */
export function setTmuxGlobalPath(path: string): void {
  void runCommand("tmux", ["set-environment", "-g", "PATH", path], { timeoutMs: 5_000 })
}

// ── POST /system/install-git ─────────────────────────────────────────────────────────────────

export type InstallGitResponse =
  | { status: 200; body: { ok: true; alreadyInstalled?: boolean; inProgress?: boolean } }
  | { status: 400; body: { error: "manual"; hint: string } }

/** A started installer: [onExit] fires once, when it exits or fails to start. */
export interface RunningInstall {
  /** [cb] gets the exit code, or null when it failed to start (or was killed by a signal). */
  onExit(cb: (code: number | null) => void): void
}

/** Starts [cmd] detached. Never throws, never leaves an unhandled `error` event. */
export type DetachedSpawner = (cmd: string[]) => RunningInstall

export const XCODE_SELECT_INSTALL = ["xcode-select", "--install"]
/**
 * `--source winget`: Git.Git lives in the community source. Without it winget also queries the
 * Microsoft Store source, and when that one fails (certificate pinning behind TLS inspection, seen
 * on a fresh Windows 11 VM: 0x8A15005E) `install` aborts although the package was found.
 */
export const WINGET_INSTALL_GIT = [
  "winget", "install", "--id", "Git.Git", "-e", "--source", "winget", "--scope", "user",
  "--accept-source-agreements", "--accept-package-agreements",
]
/** Fixed argv, no shell: the default browser on the Git for Windows download page. */
export const OPEN_GIT_DOWNLOAD_PAGE = ["explorer.exe", GIT_WINDOWS_DOWNLOAD_URL]

/**
 * The real spawner. A missing binary surfaces as an async `error` event on the child (ENOENT): an
 * unhandled one takes the whole broker down, so the handler is attached before anything else.
 */
export function spawnDetached(cmd: string[], log?: (event: string, data: Record<string, unknown>) => void): RunningInstall {
  let done = false
  let exitCode: number | null = null
  const waiters: Array<(code: number | null) => void> = []
  const finish = (code: number | null) => {
    if (done) return
    done = true
    exitCode = code
    for (const w of waiters.splice(0)) {
      try { w(code) } catch {}
    }
  }
  try {
    // platform-ok: the installer (winget, Apple's Command Line Tools) shows its own window on purpose (#202's console-window rule).
    const child = spawnCommand(cmd[0]!, cmd.slice(1), { detached: true, stdio: "ignore", windowsHide: false })
    child.on("error", (err) => {
      log?.("install_git_spawn_failed", { cmd: cmd[0], err: String(err) })
      finish(null)
    })
    child.on("exit", (code) => {
      log?.("install_git_exited", { cmd: cmd[0], code })
      finish(code)
    })
    child.unref()
  } catch (err) {
    log?.("install_git_spawn_failed", { cmd: cmd[0], err: String(err) })
    finish(null)
  }
  return { onExit: (cb) => { if (done) cb(exitCode); else waiters.push(cb) } }
}

/** What the banner says when winget ended without installing git. */
export function wingetFailure(code: number | null): string {
  return code === null
    ? "The installer couldn't start."
    : `The installer stopped before git was installed (declined, cancelled or failed; code ${code}).`
}

export const INSTALL_COOLDOWN_MS = 60_000
export const WINGET_MAX_MS = 15 * 60_000

/**
 * The one-click install, debounced: Apple's installer and the download page get a 60 s cooldown
 * after a launch; a winget install is tracked and refused while it runs (at most 15 min). Both
 * answer `{ok:true, inProgress:true}` meanwhile.
 */
export class GitInstaller {
  private lastLaunchAt: number | undefined
  /** The tracked (MinGit or winget) install now running; one at a time. */
  private running: { startedAt: number } | undefined

  constructor(private readonly deps: {
    platform: NodeJS.Platform
    requirement: () => GitRequirement
    /** Is `winget` on PATH (win32)? */
    hasWinget: () => boolean
    spawn: DetachedSpawner
    now?: () => number
    /** The tracked (winget) install started or ended; the broker puts it in `requirements.git`. */
    onStatus?: (status: GitInstallStatus) => void
    /** win32: unpack MinGit for this user (no UAC). Rejects when the download/verify/unpack fails. */
    installMinGit?: () => Promise<unknown>
    /** A tracked install finished OK: re-check git now rather than at the next 10 s tick. */
    onInstalled?: () => void
  }) {}

  private now(): number {
    return this.deps.now?.() ?? Date.now()
  }

  install(): InstallGitResponse {
    if (this.deps.requirement().ok) return { status: 200, body: { ok: true, alreadyInstalled: true } }
    const { platform } = this.deps
    const now = this.now()
    if (this.running && now - this.running.startedAt < WINGET_MAX_MS) return { status: 200, body: { ok: true, inProgress: true } }
    this.running = undefined
    if (this.lastLaunchAt !== undefined && now - this.lastLaunchAt < INSTALL_COOLDOWN_MS) {
      return { status: 200, body: { ok: true, inProgress: true } }
    }

    if (platform === "darwin") {
      this.deps.spawn(XCODE_SELECT_INSTALL)
      this.lastLaunchAt = now
      return { status: 200, body: { ok: true } }
    }
    if (platform === "win32") {
      const minGit = this.deps.installMinGit
      if (minGit) {
        const run = { startedAt: now }
        this.running = run
        this.deps.onStatus?.({ installing: true })
        minGit().then(
          () => {
            if (this.running === run) this.running = undefined
            this.deps.onStatus?.({ installing: false })
            this.deps.onInstalled?.()
          },
          (err: unknown) => {
            if (this.running === run) this.running = undefined
            // Download/verify/unpack failed: the OS installer is the fallback (it asks for UAC).
            this.windowsFallback(this.now(), `MinGit couldn't be installed (${err instanceof Error ? err.message : String(err)})`)
          },
        )
        return { status: 200, body: { ok: true } }
      }
      this.windowsFallback(now)
      return { status: 200, body: { ok: true } }
    }
    return { status: 400, body: { error: "manual", hint: GIT_HINT_LINUX } }
  }

  /** winget when there is one (tracked), else the download page. [why]: MinGit failed first. */
  private windowsFallback(now: number, why?: string): void {
    if (this.deps.hasWinget()) {
      const run = { startedAt: now }
      this.running = run
      const installNote = why ? `${why}; installing Git for Windows with winget instead (it asks for permission).` : undefined
      this.deps.onStatus?.({ installing: true, ...(installNote ? { installNote } : {}) })
      this.deps.spawn(WINGET_INSTALL_GIT).onExit((code) => {
        if (this.running === run) this.running = undefined
        // Exit 0: git is there, and the requirement's own re-check clears the banner. Anything
        // else (UAC declined, cancelled, no network) must not leave "Installing…" up forever.
        this.deps.onStatus?.(code === 0 ? { installing: false } : { installing: false, installError: wingetFailure(code) })
        if (code === 0) this.deps.onInstalled?.()
      })
      return
    }
    this.deps.spawn(OPEN_GIT_DOWNLOAD_PAGE)
    this.lastLaunchAt = now
    if (why) this.deps.onStatus?.({ installing: false, installError: `${why}; the Git download page is open instead.` })
  }
}

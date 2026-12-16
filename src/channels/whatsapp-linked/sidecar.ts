// #184 The broker's end of the WhatsApp sidecar: one child process, JSON lines over its stdin/stdout
// (src/core/channels/sidecar-protocol.ts). It owns the process's life: start, the hello handshake, one reply per
// request with a timeout, unsolicited events, stderr into our log, and a restart with backoff when the process dies.
// After every (re)start it calls onReady so the connector can open its accounts again.
//
// The sidecar's stdin is its life line: when the broker exits, stdin closes and the sidecar exits with it, so a
// crashed broker never leaves an orphan holding the WhatsApp session.
import type { Subprocess } from "bun"
import { proc } from "@supermux/platform"
import { makeLogger } from "../../shared/log"
import { spawnProcess } from "../../core/process/launcher"
import {
  SIDECAR_PROTOCOL_VERSION,
  isSidecarReply,
  type SidecarEvent,
  type SidecarLine,
  type SidecarOp,
  type SidecarReply,
  type SidecarRequestMap,
} from "../../core/channels/sidecar-protocol"

const log = makeLogger("wa-sidecar")

export interface SidecarProcessOpts {
  bin: string
  args?: string[]
  env?: Record<string, string>
  /** Called after every successful start + hello (first start and each restart). */
  onReady?: (hello: Record<string, unknown>) => void | Promise<void>
  onEvent: (ev: SidecarEvent) => void
  /** The process could not be (re)started for good; the connector reports itself unavailable. */
  onDown?: (reason: string) => void
  requestTimeoutMs?: number
  /** Backoff between restarts (ms). */
  backoff?: number[]
  /** Give up after this many failed starts in a row (the process exits before saying hello). */
  maxFailedStarts?: number
}

type Pending = { resolve: (r: SidecarReply) => void; timer: ReturnType<typeof setTimeout>; op: string }

export class SidecarProcess {
  private proc: Subprocess<"pipe", "pipe", "pipe"> | null = null
  private pending = new Map<string, Pending>()
  private nextId = 1
  private stopping = false
  private ready: Promise<void> | null = null
  private failedStarts = 0
  private restarts = 0
  private restartTimer: ReturnType<typeof setTimeout> | null = null
  private readyResolve: (() => void) | null = null
  private readyReject: ((e: Error) => void) | null = null
  lastHello: Record<string, unknown> | null = null

  constructor(private opts: SidecarProcessOpts) {}

  get running(): boolean { return this.proc !== null && this.proc.exitCode === null && !this.stopping }
  get restartCount(): number { return this.restarts }

  /** Start the process and complete the hello handshake. Resolves when ready; rejects if the first start fails. */
  start(): Promise<void> {
    this.stopping = false
    if (!this.ready) this.ready = this.spawn()
    return this.ready
  }

  async stop(): Promise<void> {
    this.stopping = true
    if (this.restartTimer) clearTimeout(this.restartTimer)
    const p = this.proc
    this.proc = null
    this.ready = null
    this.failAll("the WhatsApp sidecar is stopping")
    if (!p || p.exitCode !== null) return
    try { p.stdin.end() } catch {}
    const exited = await Promise.race([p.exited.then(() => true), Bun.sleep(3000).then(() => false)])
    // closing stdin is the polite request (the sidecar disconnects cleanly and exits); after that, the platform's stop
    if (!exited) proc.stop(p, { alone: true, graceMs: 2000 })
  }

  /** Send one request; resolves with its reply (never rejects: transport problems become service_error replies). */
  async request<O extends SidecarOp>(op: O, params: SidecarRequestMap[O]["params"], timeoutMs?: number): Promise<SidecarReply<O>> {
    if (this.ready) {
      try { await this.ready } catch {}
    }
    const p = this.proc
    if (!p || p.exitCode !== null || this.stopping) {
      return { id: "", ok: false, error: { code: "service_error", message: "the WhatsApp sidecar is not running" } }
    }
    const id = String(this.nextId++)
    const line = JSON.stringify({ id, op, params }) + "\n"
    return new Promise<SidecarReply<O>>((resolve) => {
      const timer = setTimeout(() => {
        this.pending.delete(id)
        resolve({ id, ok: false, error: { code: "service_error", message: `the WhatsApp sidecar did not answer ${op} in time` } })
      }, timeoutMs ?? this.opts.requestTimeoutMs ?? 60_000)
      this.pending.set(id, { resolve: resolve as (r: SidecarReply) => void, timer, op })
      try {
        p.stdin.write(line)
        p.stdin.flush()
      } catch (err) {
        clearTimeout(timer)
        this.pending.delete(id)
        resolve({ id, ok: false, error: { code: "service_error", message: `cannot write to the WhatsApp sidecar: ${(err as Error).message}` } })
      }
    })
  }

  private spawn(): Promise<void> {
    return new Promise<void>((resolve, reject) => {
      this.readyResolve = resolve
      this.readyReject = reject
      let child: Subprocess<"pipe", "pipe", "pipe">
      try {
        // through the launcher: on Windows that means no console window for the sidecar
        child = spawnProcess([this.opts.bin, ...(this.opts.args ?? [])], {
          stdin: "pipe", stdout: "pipe", stderr: "pipe",
          env: { ...(this.opts.env ?? {}) },
        })
      } catch (err) {
        this.onStartFailed(`cannot start the WhatsApp sidecar: ${(err as Error).message}`)
        return
      }
      this.proc = child
      this.readLines(child)
      this.readStderr(child)
      child.exited.then((code) => this.onExit(child, code))
    })
  }

  private async readLines(proc: Subprocess<"pipe", "pipe", "pipe">): Promise<void> {
    const dec = new TextDecoder()
    let buf = ""
    try {
      for await (const chunk of proc.stdout) {
        buf += dec.decode(chunk, { stream: true })
        let i: number
        while ((i = buf.indexOf("\n")) >= 0) {
          const line = buf.slice(0, i).trim()
          buf = buf.slice(i + 1)
          if (line) this.onLine(proc, line)
        }
      }
    } catch (err) {
      log.warn(`sidecar stdout ended: ${(err as Error).message}`)
    }
  }

  private async readStderr(proc: Subprocess<"pipe", "pipe", "pipe">): Promise<void> {
    const dec = new TextDecoder()
    let buf = ""
    try {
      for await (const chunk of proc.stderr) {
        buf += dec.decode(chunk, { stream: true })
        let i: number
        while ((i = buf.indexOf("\n")) >= 0) {
          const line = buf.slice(0, i).trimEnd()
          buf = buf.slice(i + 1)
          if (line) log.info(`[sidecar] ${line}`)
        }
      }
    } catch {}
  }

  private onLine(proc: Subprocess<"pipe", "pipe", "pipe">, raw: string): void {
    let line: SidecarLine
    try {
      line = JSON.parse(raw) as SidecarLine
    } catch {
      log.warn("the WhatsApp sidecar wrote a line that is not JSON; ignored")
      return
    }
    if (isSidecarReply(line)) {
      const p = this.pending.get(line.id)
      if (!p) return // timed out already
      clearTimeout(p.timer)
      this.pending.delete(line.id)
      p.resolve(line)
      return
    }
    if (line.event === "ready") {
      void this.handshake(proc)
      return
    }
    try {
      this.opts.onEvent(line)
    } catch (err) {
      log.error(`WhatsApp event handler failed: ${(err as Error).message}`)
    }
  }

  private async handshake(proc: Subprocess<"pipe", "pipe", "pipe">): Promise<void> {
    // request() waits on this.ready, which IS this handshake: write hello directly
    const id = String(this.nextId++)
    const reply = await new Promise<SidecarReply>((resolve) => {
      const timer = setTimeout(() => { this.pending.delete(id); resolve({ id, ok: false, error: { code: "service_error", message: "no hello reply" } }) }, 30_000)
      this.pending.set(id, { resolve, timer, op: "hello" })
      proc.stdin.write(JSON.stringify({ id, op: "hello", params: { protocol: SIDECAR_PROTOCOL_VERSION } }) + "\n")
      proc.stdin.flush()
    })
    if (!reply.ok) {
      log.error(`WhatsApp sidecar hello failed: ${reply.error.message}`)
      stopChild(proc) // onExit restarts or gives up
      return
    }
    const hello = reply.result as unknown as Record<string, unknown>
    if (hello.protocol !== SIDECAR_PROTOCOL_VERSION) {
      this.stopping = true
      stopChild(proc)
      this.giveUp(`the WhatsApp sidecar speaks protocol ${hello.protocol}, the broker ${SIDECAR_PROTOCOL_VERSION}`)
      return
    }
    this.lastHello = hello
    this.failedStarts = 0
    log.info(`WhatsApp sidecar ready: ${hello.sidecar} whatsmeow ${hello.whatsmeow} (WhatsApp Web ${hello.wa_web}, ${hello.wa_web_state})`)
    const r = this.readyResolve
    this.readyResolve = this.readyReject = null
    r?.()
    try {
      await this.opts.onReady?.(hello)
    } catch (err) {
      log.error(`WhatsApp sidecar onReady failed: ${(err as Error).message}`)
    }
  }

  private onExit(proc: Subprocess<"pipe", "pipe", "pipe">, code: number | null): void {
    if (this.proc === proc) this.proc = null
    this.failAll("the WhatsApp sidecar exited")
    if (this.stopping) return
    const neverReady = this.readyResolve !== null
    if (neverReady) this.failedStarts++
    log.warn(`WhatsApp sidecar exited (code ${code})${neverReady ? " before it was ready" : ""}`)
    if (this.failedStarts >= (this.opts.maxFailedStarts ?? 5)) {
      this.giveUp(`the WhatsApp sidecar keeps exiting at start (code ${code})`)
      return
    }
    const backoff = this.opts.backoff ?? [1000, 2000, 5000, 15_000, 30_000, 60_000]
    const wait = backoff[Math.min(this.restarts, backoff.length - 1)]
    this.restarts++
    this.restartTimer = setTimeout(() => {
      this.restartTimer = null
      if (this.stopping) return
      // keep the first start()'s promise resolvers if it never got ready; otherwise a fresh ready gate
      const pendingResolve = this.readyResolve, pendingReject = this.readyReject
      this.ready = this.spawn()
      if (pendingResolve) this.ready.then(pendingResolve, pendingReject ?? undefined)
    }, wait)
  }

  private onStartFailed(reason: string): void {
    this.failedStarts = this.opts.maxFailedStarts ?? 5
    this.giveUp(reason)
  }

  private giveUp(reason: string): void {
    log.error(reason)
    const rej = this.readyReject
    this.readyResolve = this.readyReject = null
    this.ready = null
    rej?.(new Error(reason))
    this.opts.onDown?.(reason)
  }

  private failAll(message: string): void {
    for (const [id, p] of this.pending) {
      clearTimeout(p.timer)
      p.resolve({ id, ok: false, error: { code: "service_error", message } })
    }
    this.pending.clear()
  }
}

function stopChild(p: Subprocess<"pipe", "pipe", "pipe">): void {
  proc.stop(p, { alone: true, graceMs: 2000 })
}

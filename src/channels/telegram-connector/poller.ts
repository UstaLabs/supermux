// src/channels/telegram-connector/poller.ts
//
// Exactly one getUpdates long-poll per bot token. Two pollers on one token make Telegram answer 409 to both, which
// is the storm the remote-control channel once had; so on a 409 this poller does NOT fight: it reports "conflict"
// and backs off for minutes, and the connector refuses to start a second poller for a token it already polls.
import type { TgApi, TgUpdate } from "./api"
import { TgApiError } from "./api"

export type PollerState =
  | { state: "starting" }
  | { state: "polling" }
  | { state: "conflict"; detail: string; retryInMs: number }
  | { state: "backoff"; detail: string; retryInMs: number }
  | { state: "unauthorized"; detail: string }
  | { state: "stopped" }

export interface PollerOptions {
  api: TgApi
  allowedUpdates: string[]
  /** Called for each update in order. The offset advances once it resolves (or throws: one bad update never blocks the queue). */
  onUpdate: (u: TgUpdate) => Promise<void> | void
  onState?: (s: PollerState) => void
  onError?: (err: unknown, u?: TgUpdate) => void
  /** Long-poll timeout in seconds (Telegram holds the request this long when idle). */
  timeoutSec?: number
  /** Backoff tuning; tests shrink these. */
  backoffBaseMs?: number
  backoffMaxMs?: number
  conflictBackoffMs?: number
  conflictBackoffMaxMs?: number
}

export class TgPoller {
  private ctrl?: AbortController
  private loop?: Promise<void>
  private offset?: number
  private wake?: () => void
  private lastState: PollerState = { state: "stopped" }

  constructor(private readonly o: PollerOptions) {}

  get state(): PollerState { return this.lastState }
  get running(): boolean { return !!this.loop }

  start(): void {
    if (this.loop) return
    this.ctrl = new AbortController()
    this.loop = this.run(this.ctrl.signal).finally(() => { this.loop = undefined })
  }

  async stop(): Promise<void> {
    this.ctrl?.abort()
    this.wake?.()
    await this.loop
    this.set({ state: "stopped" })
  }

  private set(s: PollerState) {
    this.lastState = s
    try { this.o.onState?.(s) } catch { /* a listener never stops the loop */ }
  }

  private sleep(ms: number, signal: AbortSignal): Promise<void> {
    return new Promise((resolve) => {
      if (signal.aborted) return resolve()
      const t = setTimeout(done, ms)
      function done() { clearTimeout(t); resolve() }
      this.wake = done
      signal.addEventListener("abort", done, { once: true })
    })
  }

  private async run(signal: AbortSignal): Promise<void> {
    const base = this.o.backoffBaseMs ?? 1_000
    const max = this.o.backoffMaxMs ?? 60_000
    const cBase = this.o.conflictBackoffMs ?? 30_000
    const cMax = this.o.conflictBackoffMaxMs ?? 300_000
    let failures = 0
    let conflicts = 0
    this.set({ state: "starting" })
    while (!signal.aborted) {
      let updates: TgUpdate[]
      try {
        // The first call (and the first after any failure) doesn't wait, so "connected" or a 409 shows at once
        // instead of after a full long-poll.
        const healthy = this.lastState.state === "polling"
        updates = await this.o.api.getUpdates({ offset: this.offset, timeout: healthy ? (this.o.timeoutSec ?? 25) : 0, allowed_updates: this.o.allowedUpdates }, signal)
      } catch (err: any) {
        if (signal.aborted || err?.name === "AbortError") break
        if (err instanceof TgApiError && err.isUnauthorized) {
          this.set({ state: "unauthorized", detail: err.description })
          break // a revoked token never comes back by itself; the account needs a new one
        }
        if (err instanceof TgApiError && err.isConflict) {
          failures = 0
          const wait = Math.min(cBase * 2 ** conflicts, cMax)
          conflicts++
          this.set({ state: "conflict", detail: err.description, retryInMs: wait })
          await this.sleep(wait, signal)
          continue
        }
        const wait = err instanceof TgApiError && err.retryAfter ? err.retryAfter * 1000 : Math.min(base * 2 ** failures, max)
        failures++
        this.set({ state: "backoff", detail: err instanceof TgApiError ? `${err.code} ${err.description}` : String(err?.message ?? err), retryInMs: wait })
        await this.sleep(wait, signal)
        continue
      }
      if (failures || conflicts || this.lastState.state !== "polling") this.set({ state: "polling" })
      failures = 0
      conflicts = 0
      for (const u of updates) {
        if (signal.aborted) break
        try { await this.o.onUpdate(u) } catch (err) { this.o.onError?.(err, u) }
        // Confirmed to Telegram by the next getUpdates call; an update whose handler threw is still confirmed.
        this.offset = u.update_id + 1
      }
    }
  }
}

/**
 * The email connector's cursors and sent ids, in one JSON file.
 *
 * A stand-in until Core's Channels tables carry them (EmailStateStore is the
 * seam). Writes are atomic (temp file + rename) and coalesced; `flush()` on stop.
 */

import { mkdirSync, readFileSync, renameSync, writeFileSync } from "node:fs"
import { dirname } from "node:path"
import type { EmailStateStore } from "./types"

/** Sent ids are what tells a reply to the Agent apart; a thread older than this stops counting. */
const SENT_RETENTION_MS = 90 * 24 * 3600_000
const SENT_MAX_PER_ACCOUNT = 20_000

interface FileShape {
  v: 1
  cursors: Record<string, { uidValidity: string; lastUid: number }>
  sent: Record<string, Record<string, { roomId: string; ts: string }>>
}

export class MemoryEmailState implements EmailStateStore {
  protected data: FileShape = { v: 1, cursors: {}, sent: {} }

  protected changed(): void {}

  getCursor(accountId: string, folder: string) {
    const c = this.data.cursors[`${accountId}\u0000${folder}`]
    return c ? { ...c } : undefined
  }

  setCursor(accountId: string, folder: string, cursor: { uidValidity: string; lastUid: number }): void {
    this.data.cursors[`${accountId}\u0000${folder}`] = { ...cursor }
    this.changed()
  }

  rememberSent(accountId: string, messageId: string, meta: { roomId: string; ts: string }): void {
    const box = (this.data.sent[accountId] ??= {})
    box[messageId] = meta
    const ids = Object.keys(box)
    if (ids.length > SENT_MAX_PER_ACCOUNT) {
      ids.sort((a, b) => box[a]!.ts.localeCompare(box[b]!.ts))
      for (const id of ids.slice(0, ids.length - SENT_MAX_PER_ACCOUNT)) delete box[id]
    }
    this.changed()
  }

  wasSent(accountId: string, messageId: string): boolean {
    const hit = this.data.sent[accountId]?.[messageId]
    return !!hit && Date.now() - Date.parse(hit.ts) < SENT_RETENTION_MS
  }

  /** Forget an account entirely (it was removed). */
  dropAccount(accountId: string): void {
    delete this.data.sent[accountId]
    for (const k of Object.keys(this.data.cursors)) if (k.startsWith(`${accountId}\u0000`)) delete this.data.cursors[k]
    this.changed()
  }
}

export class FileEmailState extends MemoryEmailState {
  private timer: ReturnType<typeof setTimeout> | null = null

  constructor(private readonly path: string) {
    super()
    try {
      const parsed = JSON.parse(readFileSync(path, "utf8")) as FileShape
      if (parsed?.v === 1) this.data = { v: 1, cursors: parsed.cursors ?? {}, sent: parsed.sent ?? {} }
    } catch (err) {
      if ((err as NodeJS.ErrnoException).code !== "ENOENT") throw err
    }
  }

  protected override changed(): void {
    if (this.timer) return
    this.timer = setTimeout(() => this.flush(), 250)
  }

  flush(): void {
    if (this.timer) clearTimeout(this.timer)
    this.timer = null
    mkdirSync(dirname(this.path), { recursive: true, mode: 0o700 })
    const tmp = `${this.path}.${process.pid}.tmp`
    writeFileSync(tmp, JSON.stringify(this.data), { mode: 0o600 })
    renameSync(tmp, this.path)
  }
}

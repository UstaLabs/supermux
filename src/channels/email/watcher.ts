/**
 * Watches ONE folder of one account: IMAP IDLE for new mail, a UID cursor so
 * nothing is read twice or skipped, and reconnect with backoff.
 *
 * - The folder is opened read-only (EXAMINE) and bodies are fetched with PEEK,
 *   so the connector never marks the owner's mail as read or changes a flag.
 * - First start: the cursor is set to the newest mail, so history from before
 *   the room existed is not imported (plan: no history before the Agent joins).
 * - The cursor advances only after a mail was handed over. After a reconnect the
 *   watcher catches up from the cursor, so mail that arrived while it was down
 *   comes through, in UID order.
 * - UIDVALIDITY changed (the server rebuilt the folder): every UID is new, so
 *   the cursor restarts at the newest mail rather than replaying the folder.
 * - Login refused: stop and say so (auth_failed). Retrying a wrong app password
 *   only gets the account locked by the provider.
 * - Folder gone (a deleted Gmail label): report it, and look again every 5 min.
 */

import type { ImapFlow } from "imapflow"
import { classifyImapError, errorText, newImap } from "./imap"
import type { EmailAccountConfig, EmailAccountState, EmailStateStore } from "./types"

export interface FetchedMail {
  uid: number
  uidValidity: string
  source: Buffer
  internalDate?: Date
  gmailThreadId?: string
}

export interface WatcherDeps {
  account: EmailAccountConfig
  folder: string
  store: EmailStateStore
  /** Hand one mail over. Resolve when it is stored; a throw is logged and the mail is skipped (onSkip). */
  onMail: (mail: FetchedMail) => Promise<void>
  onSkip?: (uid: number, err: unknown) => void
  onState: (state: EmailAccountState) => void
  log?: (msg: string) => void
  /** Overridable for tests. */
  backoff?: { baseMs: number; maxMs: number }
  /** Safety poll in case a server misses an EXISTS push. */
  pollMs?: number
  connect?: (cfg: EmailAccountConfig) => ImapFlow
}

/** The largest number of bodies one catch-up pulls before yielding (a huge backlog is read in rounds). */
const CATCHUP_BATCH = 200

export class FolderWatcher {
  private client: ImapFlow | null = null
  private stopped = false
  private attempt = 0
  private retryTimer: ReturnType<typeof setTimeout> | null = null
  private pollTimer: ReturnType<typeof setInterval> | null = null
  private chain: Promise<void> = Promise.resolve()
  private uidValidity = ""
  private readonly backoff: { baseMs: number; maxMs: number }
  private readonly log: (msg: string) => void

  constructor(private readonly d: WatcherDeps) {
    this.backoff = d.backoff ?? { baseMs: 1_000, maxMs: 5 * 60_000 }
    this.log = d.log ?? (() => {})
  }

  start(): void {
    this.stopped = false
    void this.connectOnce()
  }

  async stop(): Promise<void> {
    this.stopped = true
    if (this.retryTimer) clearTimeout(this.retryTimer)
    if (this.pollTimer) clearInterval(this.pollTimer)
    this.retryTimer = null
    this.pollTimer = null
    const c = this.client
    this.client = null
    if (c) await c.logout().catch(() => c.close())
    await this.chain.catch(() => {})
    this.d.onState({ state: "stopped" })
  }

  /** Run a catch-up now (tests, and the connector's "check now"). */
  checkNow(): Promise<void> {
    return this.enqueue()
  }

  private async connectOnce(): Promise<void> {
    if (this.stopped) return
    if (this.attempt === 0) this.d.onState({ state: "connecting" })
    const c = (this.d.connect ?? newImap)(this.d.account)
    this.client = c
    let opened = false

    c.on("error", (err: unknown) => this.log(`imap error: ${errorText(err)}`))
    c.on("close", () => {
      if (this.client !== c) return
      this.client = null
      if (this.pollTimer) clearInterval(this.pollTimer)
      this.pollTimer = null
      if (!this.stopped && opened) this.scheduleRetry(new Error("connection closed"))
    })
    c.on("exists", () => void this.enqueue())

    try {
      await c.connect()
      const box = await c.mailboxOpen(this.d.folder, { readOnly: true })
      opened = true
      this.uidValidity = String(box.uidValidity)
      this.initCursor(box.uidNext)
      this.attempt = 0
      this.d.onState({ state: "connected" })
      await this.enqueue()
      const pollMs = this.d.pollMs ?? 10 * 60_000
      if (pollMs > 0) this.pollTimer = setInterval(() => void this.enqueue(), pollMs)
    } catch (err) {
      if (this.client === c) this.client = null
      await Promise.resolve(c.close()).catch(() => {})
      if (this.stopped) return
      const kind = classifyImapError(err)
      if (kind === "auth") {
        this.log(`login refused: ${errorText(err)}`)
        this.d.onState({ state: "auth_failed", error: errorText(err) })
        return // the owner fixes the password; the connector restarts the account then
      }
      if (kind === "folder_missing") {
        this.d.onState({ state: "folder_missing", folder: this.d.folder })
        this.retryTimer = setTimeout(() => void this.connectOnce(), Math.max(this.backoff.maxMs, 1_000))
        return
      }
      this.scheduleRetry(err)
    }
  }

  private scheduleRetry(err: unknown): void {
    if (this.stopped || this.retryTimer) return
    this.attempt++
    const exp = Math.min(this.backoff.maxMs, this.backoff.baseMs * 2 ** Math.min(this.attempt - 1, 20))
    const retryInMs = Math.round(exp / 2 + Math.random() * (exp / 2))
    this.log(`reconnect #${this.attempt} in ${retryInMs} ms: ${errorText(err)}`)
    this.d.onState({ state: "reconnecting", attempt: this.attempt, retryInMs, error: errorText(err) })
    this.retryTimer = setTimeout(() => {
      this.retryTimer = null
      void this.connectOnce()
    }, retryInMs)
  }

  private initCursor(uidNext: number): void {
    const { account, folder, store } = this.d
    const cur = store.getCursor(account.id, folder)
    if (cur && cur.uidValidity === this.uidValidity) return
    if (cur) this.log(`UIDVALIDITY changed on ${folder} (${cur.uidValidity} → ${this.uidValidity}); restarting at the newest mail`)
    store.setCursor(account.id, folder, { uidValidity: this.uidValidity, lastUid: Math.max(0, uidNext - 1) })
  }

  /** Serialise catch-ups: IMAP allows one command at a time, and the cursor must move in order. */
  private enqueue(): Promise<void> {
    const next = this.chain.then(() => this.catchUp()).catch((err) => {
      this.log(`catch-up failed: ${errorText(err)}`)
      // A broken connection mid-fetch: drop it, the close handler reconnects and catches up.
      const c = this.client
      if (c && classifyImapError(err) === "network") c.close()
    })
    this.chain = next
    return next
  }

  private async catchUp(): Promise<void> {
    for (;;) {
      const c = this.client
      if (!c || this.stopped || !c.usable) return
      const { account, folder, store } = this.d
      const cur = store.getCursor(account.id, folder)
      if (!cur) return
      // `n:*` always returns the newest mail even when its UID is below n: filter.
      const uids: Array<{ uid: number; internalDate?: Date; threadId?: string }> = []
      for await (const m of c.fetch(`${cur.lastUid + 1}:*`, { uid: true, internalDate: true, threadId: true }, { uid: true })) {
        if (m.uid > cur.lastUid) uids.push({ uid: m.uid, internalDate: m.internalDate as Date | undefined, threadId: m.threadId })
      }
      if (uids.length === 0) return
      uids.sort((a, b) => a.uid - b.uid)
      const batch = uids.slice(0, CATCHUP_BATCH)
      for (const u of batch) {
        if (this.stopped || this.client !== c) return
        const msg = await c.fetchOne(String(u.uid), { source: true }, { uid: true })
        if (msg && msg.source) {
          try {
            await this.d.onMail({
              uid: u.uid,
              uidValidity: this.uidValidity,
              source: msg.source,
              internalDate: u.internalDate,
              gmailThreadId: u.threadId,
            })
          } catch (err) {
            this.log(`mail uid ${u.uid} could not be handed over: ${errorText(err)}`)
            this.d.onSkip?.(u.uid, err)
          }
        } else {
          // Expunged between the list and the fetch: nothing to read.
          this.log(`mail uid ${u.uid} vanished before it was read`)
        }
        store.setCursor(account.id, folder, { uidValidity: this.uidValidity, lastUid: u.uid })
      }
      if (uids.length <= CATCHUP_BATCH) return
    }
  }
}

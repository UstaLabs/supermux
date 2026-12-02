/**
 * The email connector on Channels' Connector v2 (src/core/channels/connector.ts).
 *
 * Many accounts; on each, only the folders that are rooms are read (one
 * read-only IMAP IDLE connection per folder). It knows nothing about Agents:
 * it reports each mail with its native mention data (`addressed_to`, the
 * account's plus-aliases in To/Cc) and reply data (In-Reply-To one of OUR
 * mails), and sends the replies it is handed. Which room wakes whom, and send
 * vs draft vs refuse, is the broker's.
 *
 * Mapping onto the contract:
 * - chat ref = IMAP folder path. INBOX is kind "anyone" ("anyone who writes
 *   in"); every other folder or Gmail label is kind "label".
 * - ext_id = the Message-ID (brackets kept); thread = Gmail's thread id or the
 *   References root.
 * - file ref = folder + UIDVALIDITY + UID + attachment index; fetchFile re-reads
 *   the mail then, so nothing is downloaded that nobody opens.
 * - status: a refused app password is `logged_out` (the owner must fix it; no
 *   retry spin); a vanished folder is `error` naming it; network trouble is
 *   `reconnecting`, retried with backoff.
 *
 * Email only ever REPLIES (no cold mail): a send needs `reply_to` or `thread`.
 * It cannot edit, delete or react: those return `unsupported`.
 */

import { mkdirSync, rmSync, writeFileSync } from "node:fs"
import { createHash } from "node:crypto"
import { join } from "node:path"
import type {
  Connector,
  ConnectorAccount,
  ConnectorCapabilities,
  ConnectorErrorCode,
  ConnectorEvent,
  ConnectorResult,
  ConnectorSend,
} from "../../core/channels/connector"
import type { AccountStatus, ChatInfo } from "../../core/channels/types"
import { aliasTagFor, isOwnMailbox, mailboxOf, plusAlias, splitAddress } from "./address"
import { classifyImapError, errorText, withImap } from "./imap"
import { attachmentAt, MAX_ATTACHMENT_BYTES, parseMail, syntheticId } from "./parse"
import { EMAIL_PRESETS, presetForAddress } from "./presets"
import { sendReply, verifySmtp, type SendDeps } from "./sender"
import { EmailStore } from "./store"
import type { EmailAccountConfig, EmailAccountState, EmailPresetId, ParsedEmail, ServerEndpoint } from "./types"
import { FolderWatcher, type FetchedMail, type WatcherDeps } from "./watcher"

export const INBOX = "INBOX"

export const EMAIL_CAPABILITIES: ConnectorCapabilities = {
  edit: { supported: false, window_sec: null },
  delete: { supported: false, window_sec: null },
  react: false,
  reply: true,
  threads: true,
  groups: true, // a thread with several people in To/Cc
  mentions: true, // the plus-alias in To/Cc
  files: { kinds: ["photo", "document", "audio", "video"], max_bytes: MAX_ATTACHMENT_BYTES },
  reply_window_sec: null,
  read_receipts: false,
  send_rate: null,
  instant: true,
}

export interface EmailConnectorOptions {
  log?: (msg: string) => void
  /** Overrides for tests. */
  watcher?: Partial<Pick<WatcherDeps, "backoff" | "pollMs" | "connect">>
  send?: SendDeps
}

interface Open {
  acc: ConnectorAccount
  cfg: EmailAccountConfig
  store: EmailStore
  chats: Set<string>
  watchers: Map<string, FolderWatcher>
  folderState: Map<string, EmailAccountState>
  lastStatus?: string
  pruneTimer: ReturnType<typeof setInterval>
}

export class EmailConnector implements Connector {
  readonly service = "email" as const
  private readonly handlers: Array<(ev: ConnectorEvent) => void> = []
  private readonly open = new Map<string, Open>()
  private readonly log: (msg: string) => void

  constructor(private readonly o: EmailConnectorOptions = {}) {
    this.log = o.log ?? (() => {})
  }

  on(event: "event", handler: (ev: ConnectorEvent) => void): void {
    if (event === "event") this.handlers.push(handler)
  }

  capabilities(_account: string): ConnectorCapabilities {
    return EMAIL_CAPABILITIES
  }

  async start(): Promise<void> {}

  async stop(): Promise<void> {
    await Promise.all([...this.open.keys()].map((id) => this.closeAccount(id)))
  }

  // ── accounts ────────────────────────────────────────────────────────────────

  async openAccount(acc: ConnectorAccount): Promise<void> {
    const cfg = configFrom(acc)
    const chats = chatsFrom(acc)
    const cur = this.open.get(acc.id)
    if (cur && sameConnection(cur.cfg, cfg)) {
      cur.acc = acc
      if (chats) this.applyChats(cur, chats)
      return
    }
    if (cur) await this.closeAccount(acc.id)

    mkdirSync(acc.data_dir, { recursive: true, mode: 0o700 })
    const store = new EmailStore(join(acc.data_dir, "email.db"))
    store.prune()
    const entry: Open = {
      acc,
      cfg,
      store,
      chats: new Set(),
      watchers: new Map(),
      folderState: new Map(),
      pruneTimer: setInterval(() => store.prune(), 24 * 3600_000),
    }
    this.open.set(acc.id, entry)
    if (cfg.preset !== "custom" && EMAIL_PRESETS[cfg.preset].oauthOnly) {
      this.emit({ type: "status", account: acc.id, status: "error", detail: EMAIL_PRESETS[cfg.preset].hint })
      return
    }
    this.applyChats(entry, chats ?? [])
    // No room yet: still tell the owner whether the login works.
    if (entry.chats.size === 0) void this.healthCheck(entry)
  }

  /** Which chat refs (folders) are rooms: the core calls it after openAccount and on every room change. */
  async setChats(account: string, chatRefs: string[]): Promise<void> {
    const entry = this.open.get(account)
    if (!entry) throw new Error(`email account ${account} is not open`)
    this.applyChats(entry, chatRefs)
  }

  async closeAccount(account: string, opts: { forget?: boolean } = {}): Promise<void> {
    const entry = this.open.get(account)
    if (entry) {
      this.open.delete(account)
      clearInterval(entry.pruneTimer)
      await Promise.all([...entry.watchers.values()].map((w) => w.stop()))
      entry.store.close()
    }
    if (opts.forget && entry) {
      rmSync(join(entry.acc.data_dir, "email.db"), { force: true })
      rmSync(join(entry.acc.data_dir, "email.db-wal"), { force: true })
      rmSync(join(entry.acc.data_dir, "email.db-shm"), { force: true })
      rmSync(join(entry.acc.data_dir, "files"), { recursive: true, force: true })
    }
  }

  async login(account: string, method: { kind: "qr" } | { kind: "phone"; phone: string } | { kind: "secrets" }): Promise<ConnectorResult<void>> {
    if (method.kind !== "secrets") return fail("unsupported", "Email connects with an app password, not a QR code or phone number.")
    const entry = this.open.get(account)
    if (!entry) return fail("not_found", "This email account isn't open.")
    const v = await verifyAccount(entry.cfg)
    if (!v.ok) {
      this.emit({ type: "login", account, step: "failed", error: v.message })
      this.status(entry, v.code === "logged_out" ? "logged_out" : "error", v.message)
      return v
    }
    this.emit({ type: "login", account, step: "done", address_masked: maskAddress(entry.cfg.address), self_ref: mailboxOf(entry.cfg.address) ?? entry.cfg.address })
    // A fixed password: watchers that stopped on auth start again.
    for (const [folder, st] of entry.folderState) {
      if (st.state === "auth_failed") this.restartWatcher(entry, folder)
    }
    if (entry.chats.size === 0) this.status(entry, "connected")
    return { ok: true, value: undefined }
  }

  async listChats(account: string): Promise<ConnectorResult<ChatInfo[]>> {
    const entry = this.open.get(account)
    if (!entry) return fail("not_found", "This email account isn't open.")
    try {
      const folders = await listFolders(entry.cfg)
      return {
        ok: true,
        value: folders
          .filter((f) => f.pickable)
          .map((f) => ({
            chat_ref: f.path,
            name: f.path === INBOX ? "Anyone who writes in (Inbox)" : f.path,
            kind: f.path === INBOX ? ("anyone" as const) : ("label" as const),
            people_count: null,
            last_activity: null,
          })),
      }
    } catch (err) {
      return failFromImap(err)
    }
  }

  // ── sending ─────────────────────────────────────────────────────────────────

  async send(req: ConnectorSend): Promise<ConnectorResult<{ ext_id: string; at: string }>> {
    const entry = this.open.get(req.account)
    if (!entry) return fail("not_found", "This email account isn't open.")
    if (req.mentions?.length) return fail("unsupported", "Email has no mentions to make; address people by replying.")

    let parent = req.reply_to ? entry.store.getMail(req.reply_to) : undefined
    if (req.reply_to && !parent) return fail("not_found", "The mail to reply to is not known to this account (older than 90 days, or never seen).")
    if (!parent && req.thread) parent = entry.store.latestInThread(req.thread, folderOf(req.chat)) ?? entry.store.latestInThread(req.thread)
    if (!parent) return fail("unsupported", "Email only replies: say which mail (--reply) or thread to answer. supermux never starts a conversation by email.")

    // An Agent's mail goes From its plus-alias, so answers come back To it (the native mention). The owner's
    // composer (no agent) sends From the account address.
    const fromAlias = req.from_alias ?? (req.agent && aliasTagFor(req.agent.name) ? plusAlias(entry.cfg.address, req.agent.name) : undefined)
    if (fromAlias) {
      const s = splitAddress(fromAlias)
      if (!s?.tag || !isOwnMailbox(fromAlias, entry.cfg.address)) {
        return fail("unsupported", `${fromAlias} is not a plus-alias of ${entry.cfg.address}.`)
      }
    }
    for (const f of req.files ?? []) {
      const size = Bun.file(f.path).size
      if (size > MAX_ATTACHMENT_BYTES) return fail("too_large", `${f.name} is ${Math.round(size / 1024 / 1024)} MB; mail allows ${MAX_ATTACHMENT_BYTES / 1024 / 1024} MB.`)
    }

    try {
      const res = await sendReply(
        entry.cfg,
        {
          parent: req.subject ? { ...parent, subject: req.subject } : parent,
          text: req.text,
          files: (req.files ?? []).map((f) => ({ path: f.path, name: f.name, ...(f.mime ? { mime: f.mime } : {}) })),
          ...(fromAlias ? { fromAlias } : {}),
          ...(req.agent ? { fromName: req.agent.name } : {}),
        },
        this.o.send,
      )
      entry.store.rememberSent(entry.acc.id, res.messageId, { ts: res.at })
      entry.store.rememberMail({
        messageId: res.messageId,
        folder: folderOf(req.chat),
        thread: parent.thread,
        at: res.at,
        subject: res.subject,
        from: [res.from],
        replyTo: fromAlias ? [res.from] : [],
        to: res.to,
        cc: res.cc,
        references: res.references,
      })
      if (res.sentCopy === "none") this.log(`[${entry.acc.id}] sent ${res.messageId}, but no Sent folder copy was made`)
      return { ok: true, value: { ext_id: res.messageId, at: res.at } }
    } catch (err) {
      const e = err as { responseCode?: number; code?: string }
      if (e.code === "EAUTH") {
        this.status(entry, "logged_out", `SMTP refused the login: ${errorText(err)}`)
        return fail("logged_out", `SMTP refused the login: ${errorText(err)}`)
      }
      if (e.responseCode === 552) return fail("too_large", errorText(err))
      if (e.responseCode === 421 || e.responseCode === 450 || e.responseCode === 451 || e.responseCode === 454) {
        return { ok: false, code: "rate_limited", message: errorText(err), retry_after_sec: 60 }
      }
      return fail("service_error", `The mail server refused: ${errorText(err)}`)
    }
  }

  async edit(): Promise<ConnectorResult<{ at: string }>> {
    return fail("unsupported", "A sent mail cannot be edited.")
  }

  async delete(): Promise<ConnectorResult<{ at: string }>> {
    return fail("unsupported", "A sent mail cannot be unsent.")
  }

  async react(): Promise<ConnectorResult<void>> {
    return fail("unsupported", "Email has no reactions.")
  }

  async fetchFile(account: string, ref: string): Promise<ConnectorResult<{ path: string; mime?: string; name?: string }>> {
    const entry = this.open.get(account)
    if (!entry) return fail("not_found", "This email account isn't open.")
    const r = decodeFileRef(ref)
    if (!r) return fail("not_found", "Not an email file reference.")
    try {
      const got = await withImap(entry.cfg, async (c) => {
        const box = await c.mailboxOpen(r.folder, { readOnly: true })
        if (String(box.uidValidity) !== r.uidValidity) return undefined
        const msg = await c.fetchOne(String(r.uid), { source: true }, { uid: true })
        return msg && msg.source ? attachmentAt(msg.source, r.index) : undefined
      })
      if (!got) return fail("not_found", "That mail or attachment is no longer in the mailbox.")
      const dir = join(entry.acc.data_dir, "files")
      mkdirSync(dir, { recursive: true, mode: 0o700 })
      const hash = createHash("sha256").update(ref).digest("hex").slice(0, 16)
      const safe = (got.name ?? "attachment").replace(/[^\w.\- ]+/g, "_").slice(0, 80) || "attachment"
      const path = join(dir, `${hash}-${safe}`)
      writeFileSync(path, got.bytes, { mode: 0o600 })
      return { ok: true, value: { path, mime: got.mime, ...(got.name ? { name: got.name } : {}) } }
    } catch (err) {
      return failFromImap(err)
    }
  }

  // ── inbound ─────────────────────────────────────────────────────────────────

  private applyChats(entry: Open, chatRefs: string[]): void {
    entry.chats = new Set(chatRefs)
    const folders = new Set([...entry.chats].map(folderOf))
    for (const [folder, w] of entry.watchers) {
      if (!folders.has(folder)) {
        entry.watchers.delete(folder)
        entry.folderState.delete(folder)
        void w.stop()
      }
    }
    for (const folder of folders) if (!entry.watchers.has(folder)) this.restartWatcher(entry, folder)
    this.rollUpStatus(entry)
  }

  private restartWatcher(entry: Open, folder: string): void {
    const old = entry.watchers.get(folder)
    if (old) void old.stop()
    const w: FolderWatcher = new FolderWatcher({
      account: entry.cfg,
      folder,
      store: entry.store,
      onMail: (m) => this.handleMail(entry, folder, m),
      onSkip: (uid, err) => this.log(`[${entry.acc.id}] ${folder} uid ${uid} skipped: ${errorText(err)}`),
      onState: (s) => {
        if (entry.watchers.get(folder) !== w || s.state === "stopped") return
        entry.folderState.set(folder, s)
        this.rollUpStatus(entry)
      },
      log: (msg) => this.log(`[${entry.acc.id}] ${folder}: ${msg}`),
      ...this.o.watcher,
    })
    entry.watchers.set(folder, w)
    entry.folderState.set(folder, { state: "connecting" })
    w.start()
  }

  private async handleMail(entry: Open, folder: string, m: FetchedMail): Promise<void> {
    // Read the rooms at delivery time: a room removed meanwhile gets nothing.
    const refs = [...entry.chats].filter((r) => folderOf(r) === folder)
    if (this.open.get(entry.acc.id) !== entry || refs.length === 0) return
    let mail: ParsedEmail
    try {
      mail = await parseMail(m.source, {
        accountAddress: entry.cfg.address,
        folder,
        uid: m.uid,
        uidValidity: m.uidValidity,
        internalDate: m.internalDate,
        gmailThreadId: m.gmailThreadId,
        wasSent: (id) => entry.store.wasSent(entry.acc.id, id),
      })
    } catch (err) {
      // Never drop a mail silently: the room still sees that one came and could not be read.
      this.log(`[${entry.acc.id}] ${folder} uid ${m.uid} unreadable: ${errorText(err)}`)
      for (const ref of refs) this.emit({
        type: "message",
        account: entry.acc.id,
        chat: chatOf(ref),
        message: {
          ext_id: syntheticId(folder, m.uidValidity, m.uid),
          at: (m.internalDate ?? new Date()).toISOString(),
          sender: { ref: "", name: "Unknown sender", is_self: false },
          text: `[A mail arrived that supermux could not read: ${errorText(err)}]`,
          mentions: [],
          reply_to: null,
          thread: null,
          files: [],
        },
      })
      return
    }
    entry.store.rememberMail({
      messageId: mail.messageId,
      folder,
      thread: mail.threadId,
      at: mail.ts,
      subject: mail.subject,
      from: mail.from.address ? [mail.from] : [],
      replyTo: mail.replyTo,
      to: mail.to,
      cc: mail.cc,
      references: mail.references,
    })
    const message = toInbound(mail)
    for (const ref of refs) this.emit({ type: "message", account: entry.acc.id, chat: chatOf(ref), message })
  }

  // ── status ──────────────────────────────────────────────────────────────────

  private rollUpStatus(entry: Open): void {
    const states = [...entry.folderState.entries()]
    if (states.length === 0) return
    const auth = states.find(([, s]) => s.state === "auth_failed")
    if (auth) return this.status(entry, "logged_out", `The mail server refused the app password: ${(auth[1] as { error: string }).error}`)
    const gone = states.filter(([, s]) => s.state === "folder_missing").map(([f]) => f)
    if (gone.length) return this.status(entry, "error", `Folder or label not found: ${gone.join(", ")}. Was it renamed or deleted?`)
    const rec = states.find(([, s]) => s.state === "reconnecting")
    if (rec) return this.status(entry, "reconnecting", (rec[1] as { error: string }).error)
    if (states.every(([, s]) => s.state === "connected")) return this.status(entry, "connected")
    this.status(entry, "connecting")
  }

  private status(entry: Open, status: AccountStatus, detail?: string): void {
    const key = `${status}\u0000${detail ?? ""}`
    if (entry.lastStatus === key || this.open.get(entry.acc.id) !== entry) return
    entry.lastStatus = key
    this.emit({ type: "status", account: entry.acc.id, status, ...(detail ? { detail } : {}) })
  }

  private async healthCheck(entry: Open): Promise<void> {
    try {
      await withImap(entry.cfg, async () => undefined)
      if (entry.chats.size === 0) this.status(entry, "connected")
    } catch (err) {
      if (entry.chats.size > 0) return
      const kind = classifyImapError(err)
      if (kind === "auth") this.status(entry, "logged_out", `The mail server refused the app password: ${errorText(err)}`)
      else this.status(entry, "reconnecting", errorText(err))
    }
  }

  private emit(ev: ConnectorEvent): void {
    for (const h of this.handlers) {
      try {
        h(ev)
      } catch {
        // a listener never breaks the connector
      }
    }
  }
}

// ── mapping ─────────────────────────────────────────────────────────────────

/** Core's generic "anyone who writes in" chat ref; on email it is the Inbox. */
export const ANYONE = "*"

/** The IMAP folder a room's chat ref reads. */
export function folderOf(ref: string): string {
  return ref === ANYONE ? INBOX : ref
}

function chatOf(ref: string): { ref: string; name: string; kind: "anyone" | "label" } {
  return ref === INBOX || ref === ANYONE ? { ref, name: "Inbox", kind: "anyone" } : { ref, name: ref, kind: "label" }
}

export function toInbound(mail: ParsedEmail): Extract<ConnectorEvent, { type: "message" }>["message"] {
  const subjectLine = mail.subject ? `Subject: ${mail.subject}\n\n` : ""
  return {
    ext_id: mail.messageId,
    at: mail.ts,
    sender: {
      ref: mail.from.address,
      name: mail.from.name || mail.from.address,
      is_self: mail.fromSelf,
      ...(mail.automated ? { is_bot: true } : {}),
    },
    text: subjectLine + mail.text,
    // The Agent's plus-alias in To/Cc is the native mention on email (Core: is_self = true; a room has one Agent,
    // and an alias is that Agent's own address, never the owner's).
    mentions: mail.addressedTo.map((ref) => ({ ref, is_self: true })),
    reply_to: mail.repliesTo ? { ext_id: mail.repliesTo, sender_is_self: mail.repliesToOwn === mail.repliesTo } : null,
    thread: mail.threadId,
    ...(mail.subject ? { subject: mail.subject } : {}),
    files: mail.attachments.map((a) => ({
      ref: encodeFileRef({ folder: mail.folder, uidValidity: mail.uidValidity, uid: mail.uid, index: a.index }),
      kind: a.kind,
      mime: a.mime,
      size: a.size,
      ...(a.name ? { name: a.name } : {}),
    })),
    ...(mail.addressedTo.length ? { addressed_to: mail.addressedTo } : {}),
  }
}

interface FileRef {
  folder: string
  uidValidity: string
  uid: number
  index: number
}

export function encodeFileRef(r: FileRef): string {
  return `em1.${Buffer.from(JSON.stringify([r.folder, r.uidValidity, r.uid, r.index])).toString("base64url")}`
}

export function decodeFileRef(ref: string): FileRef | undefined {
  if (!ref.startsWith("em1.")) return undefined
  try {
    const [folder, uidValidity, uid, index] = JSON.parse(Buffer.from(ref.slice(4), "base64url").toString("utf8"))
    if (typeof folder !== "string" || typeof uidValidity !== "string" || !Number.isInteger(uid) || !Number.isInteger(index)) return undefined
    return { folder, uidValidity, uid, index }
  } catch {
    return undefined
  }
}

/** "ahmet.dok@gmail.com" → "ah···@gmail.com" (contract: never a full identity in the UI). */
export function maskAddress(address: string): string {
  const at = address.lastIndexOf("@")
  if (at <= 0) return "···"
  const local = address.slice(0, at)
  return `${local.slice(0, Math.min(2, local.length))}···${address.slice(at)}`
}

// ── config ──────────────────────────────────────────────────────────────────

const str = (v: unknown): string | undefined => (typeof v === "string" && v.trim() ? v.trim() : undefined)
const num = (v: unknown): number | undefined => (typeof v === "number" ? v : typeof v === "string" && /^\d+$/.test(v) ? Number(v) : undefined)
const bool = (v: unknown): boolean | undefined => (typeof v === "boolean" ? v : v === "true" ? true : v === "false" ? false : undefined)

/**
 * The account's config (non-secret) and secrets → the connector's settings.
 *
 * config: `address` (required), `preset` (gmail | icloud | fastmail | outlook |
 * custom; from the address when absent), `username`, `display_name`,
 * `imap_host`/`imap_port`/`imap_secure`, `smtp_host`/`smtp_port`/`smtp_secure`
 * (required for custom, override a preset), `chats` (the watched folders, until
 * setChats exists). secrets: `app_password`.
 */
export function configFrom(acc: ConnectorAccount): EmailAccountConfig {
  const c = acc.config
  const address = str(c.address)
  if (!address || !splitAddress(address)) throw new Error("email account config needs a valid address")
  const preset = (str(c.preset) ?? presetForAddress(address)) as EmailPresetId
  if (preset !== "custom" && !(preset in EMAIL_PRESETS)) throw new Error(`unknown email preset ${preset}`)
  const base = preset === "custom" ? undefined : EMAIL_PRESETS[preset]
  const endpoint = (kind: "imap" | "smtp"): ServerEndpoint => {
    const host = str(c[`${kind}_host`]) ?? base?.[kind].host
    // Custom with no port: the implicit-TLS ports every provider offers (993 / 465).
    const port = num(c[`${kind}_port`]) ?? base?.[kind].port ?? (kind === "imap" ? 993 : 465)
    const secure = bool(c[`${kind}_secure`]) ?? base?.[kind].secure ?? (kind === "imap" ? port === 993 : port === 465)
    if (!host) throw new Error(`email account config needs ${kind}_host`)
    return { host, port, secure }
  }
  const password = acc.secrets.app_password ?? acc.secrets.password ?? ""
  return {
    id: acc.id,
    preset,
    address: address.toLowerCase(),
    ...(str(c.username) ? { username: str(c.username) } : {}),
    password: password.replace(/\s+/g, ""), // Google shows app passwords as "abcd efgh ijkl mnop"
    imap: endpoint("imap"),
    smtp: endpoint("smtp"),
    ...(str(c.display_name) ? { displayName: str(c.display_name) } : {}),
    ...(bool(c.allow_self_signed) ? { allowSelfSigned: true } : {}),
    ...(bool(c.allow_plaintext) ? { allowPlaintext: true } : {}),
  }
}

function chatsFrom(acc: ConnectorAccount): string[] | undefined {
  if (Array.isArray(acc.room_chats)) return acc.room_chats.filter((x) => typeof x === "string" && x.length > 0)
  const v = acc.config.chats
  return Array.isArray(v) ? v.filter((x): x is string => typeof x === "string" && x.length > 0) : undefined
}

function sameConnection(a: EmailAccountConfig, b: EmailAccountConfig): boolean {
  return JSON.stringify(a) === JSON.stringify(b)
}

// ── verify / folders ────────────────────────────────────────────────────────

export interface FolderInfo {
  path: string
  name: string
  /** RFC 6154 special use (\Inbox, \Sent, \All, \Trash, \Junk, \Drafts, \Flagged, \Important). */
  specialUse?: string
  /** Picking it makes sense as a room (not Sent/Trash/Junk/Drafts/All Mail, not a \Noselect parent). */
  pickable: boolean
}

// \All (Gmail's All Mail) holds every mail including our own sent ones: never a room.
const NOT_PICKABLE = new Set(["\\Sent", "\\Trash", "\\Junk", "\\Drafts", "\\All"])

export async function listFolders(cfg: EmailAccountConfig): Promise<FolderInfo[]> {
  return withImap(cfg, async (c) => {
    const boxes = await c.list()
    return boxes
      .map((b) => {
        const noselect = b.flags?.has("\\Noselect") || b.flags?.has("\\NonExistent")
        return {
          path: b.path,
          name: b.name,
          ...(b.specialUse ? { specialUse: b.specialUse } : {}),
          pickable: !noselect && !(b.specialUse && NOT_PICKABLE.has(b.specialUse)),
        }
      })
      .sort((a, b) => (a.path === INBOX ? -1 : b.path === INBOX ? 1 : a.path.localeCompare(b.path)))
  })
}

/** The connect step: IMAP login (with the folder list) and SMTP login, with a message the owner can act on. */
export async function verifyAccount(cfg: EmailAccountConfig): Promise<ConnectorResult<{ folders: FolderInfo[] }>> {
  if (cfg.preset !== "custom" && EMAIL_PRESETS[cfg.preset].oauthOnly) return fail("unsupported", EMAIL_PRESETS[cfg.preset].hint)
  if (!cfg.password) return fail("logged_out", "Paste the app password.")
  let folders: FolderInfo[]
  try {
    folders = await listFolders(cfg)
  } catch (err) {
    if (classifyImapError(err) === "auth") {
      const hint = cfg.preset === "custom" ? "" : ` ${EMAIL_PRESETS[cfg.preset].hint}`
      return fail("logged_out", `The mail server refused the login (${errorText(err)}). Check the app password, and that IMAP is on.${hint}`)
    }
    return fail("service_error", `Could not reach the IMAP server ${cfg.imap.host}:${cfg.imap.port}: ${errorText(err)}`)
  }
  try {
    await verifySmtp(cfg)
  } catch (err) {
    const auth = (err as { code?: string }).code === "EAUTH"
    return fail(auth ? "logged_out" : "service_error", `IMAP works, but SMTP ${cfg.smtp.host}:${cfg.smtp.port} refused: ${errorText(err)}`)
  }
  return { ok: true, value: { folders } }
}

function fail(code: ConnectorErrorCode, message: string): { ok: false; code: ConnectorErrorCode; message: string } {
  return { ok: false, code, message }
}

function failFromImap(err: unknown): { ok: false; code: ConnectorErrorCode; message: string } {
  const kind = classifyImapError(err)
  if (kind === "auth") return fail("logged_out", `The mail server refused the app password: ${errorText(err)}`)
  if (kind === "folder_missing") return fail("not_found", errorText(err))
  return fail("service_error", errorText(err))
}

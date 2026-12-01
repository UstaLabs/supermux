/**
 * The email connector: many accounts, each with rooms that are folders.
 *
 * It knows nothing about Agents (the channel rule): it reads mail from the
 * folders it is told to watch, reports each one with its native mention (an
 * alias in To/Cc) and reply (In-Reply-To a mail it sent) data, and sends the
 * replies it is handed. Which room wakes whom, and whether a send goes out or
 * becomes a draft, is the broker's.
 *
 * Email cannot edit, delete or react to a sent mail, and never starts a
 * conversation: those report failure, and the capabilities say so up front.
 */

import { mailboxOf } from "./address"
import { classifyImapError, errorText, withImap } from "./imap"
import { parseMail, MAX_ATTACHMENT_BYTES } from "./parse"
import { EMAIL_PRESETS } from "./presets"
import { sendReply, verifySmtp, type SendDeps } from "./sender"
import { FolderWatcher, type FetchedMail, type WatcherDeps } from "./watcher"
import type { AttachmentKind } from "../../core/files/kinds"
import type {
  EmailAccountConfig,
  EmailAccountState,
  EmailInbound,
  EmailRoomSpec,
  EmailSendRequest,
  EmailSendResult,
  EmailStateStore,
} from "./types"

export const EMAIL_CAPABILITIES = {
  service: "email",
  supportsEdit: false,
  supportsDelete: false,
  supportsReactions: false,
  supportsAttachments: true,
  /** A send must reply to a mail; email never opens a conversation. */
  requiresReplyTarget: true,
  maxAttachmentBytes: MAX_ATTACHMENT_BYTES,
  editWindowMs: 0,
  deleteWindowMs: 0,
  /** Rooms: a folder or a Gmail label; INBOX is "anyone who writes in". */
  roomKinds: ["folder", "inbox"] as const,
} as const

export type Result<T> = { ok: true; value: T } | { ok: false; error: string }

export interface EmailConnectorDeps {
  store: EmailStateStore
  putFile: (input: { kind: AttachmentKind; mime?: string; name?: string; bytes: Uint8Array }) => Promise<{ file_id: string }>
  onInbound: (msg: EmailInbound) => void | Promise<void>
  onState?: (accountId: string, folder: string, state: EmailAccountState) => void
  log?: (msg: string) => void
  /** Overrides for tests. */
  watcher?: Partial<Pick<WatcherDeps, "backoff" | "pollMs" | "connect">>
  send?: SendDeps
}

interface AccountEntry {
  cfg: EmailAccountConfig
  rooms: EmailRoomSpec[]
  watchers: Map<string, FolderWatcher>
}

export interface FolderInfo {
  path: string
  name: string
  /** RFC 6154 special use (\Inbox, \Sent, \All, \Trash, \Junk, \Drafts, \Flagged, \Important). */
  specialUse?: string
  /** Picking it makes sense as a room (not Sent/Trash/Junk/Drafts, not a \Noselect parent). */
  pickable: boolean
}

export class EmailConnector {
  readonly name = "email"
  readonly capabilities = EMAIL_CAPABILITIES
  private readonly accounts = new Map<string, AccountEntry>()
  private readonly log: (msg: string) => void

  constructor(private readonly d: EmailConnectorDeps) {
    this.log = d.log ?? (() => {})
  }

  /** Start (or restart, after a password change) an account with its rooms. */
  async setAccount(cfg: EmailAccountConfig, rooms: EmailRoomSpec[]): Promise<void> {
    if (cfg.preset !== "custom" && EMAIL_PRESETS[cfg.preset].oauthOnly) {
      throw new Error(`${EMAIL_PRESETS[cfg.preset].label} needs the provider's own sign-in; app passwords are refused`)
    }
    for (const r of rooms) if (r.accountId !== cfg.id) throw new Error(`room ${r.id} belongs to account ${r.accountId}, not ${cfg.id}`)
    await this.removeAccount(cfg.id, { keepState: true })
    const entry: AccountEntry = { cfg, rooms: [...rooms], watchers: new Map() }
    this.accounts.set(cfg.id, entry)
    this.syncWatchers(entry)
  }

  /** Rooms changed (picked, removed, a new alias): start/stop folder watchers to match. */
  updateRooms(accountId: string, rooms: EmailRoomSpec[]): void {
    const entry = this.accounts.get(accountId)
    if (!entry) throw new Error(`no email account ${accountId}`)
    entry.rooms = [...rooms]
    this.syncWatchers(entry)
  }

  async removeAccount(accountId: string, opts: { keepState?: boolean } = {}): Promise<void> {
    const entry = this.accounts.get(accountId)
    if (!entry) return
    this.accounts.delete(accountId)
    await Promise.all([...entry.watchers.values()].map((w) => w.stop()))
    if (!opts.keepState) (this.d.store as { dropAccount?: (id: string) => void }).dropAccount?.(accountId)
  }

  async stop(): Promise<void> {
    await Promise.all([...this.accounts.keys()].map((id) => this.removeAccount(id, { keepState: true })))
  }

  /** Check every watched folder for new mail now. */
  async checkNow(accountId: string): Promise<void> {
    const entry = this.accounts.get(accountId)
    if (entry) await Promise.all([...entry.watchers.values()].map((w) => w.checkNow()))
  }

  private syncWatchers(entry: AccountEntry): void {
    const wanted = new Set(entry.rooms.map((r) => r.folder))
    for (const [folder, w] of entry.watchers) {
      if (!wanted.has(folder)) {
        entry.watchers.delete(folder)
        void w.stop()
      }
    }
    for (const folder of wanted) {
      if (entry.watchers.has(folder)) continue
      const w = new FolderWatcher({
        account: entry.cfg,
        folder,
        store: this.d.store,
        onMail: (m) => this.handleMail(entry.cfg.id, folder, m),
        onSkip: (uid, err) => this.log(`[${entry.cfg.id}] ${folder} uid ${uid} skipped: ${errorText(err)}`),
        onState: (s) => this.d.onState?.(entry.cfg.id, folder, s),
        log: (msg) => this.log(`[${entry.cfg.id}] ${folder}: ${msg}`),
        ...this.d.watcher,
      })
      entry.watchers.set(folder, w)
      w.start()
    }
  }

  private async handleMail(accountId: string, folder: string, m: FetchedMail): Promise<void> {
    const entry = this.accounts.get(accountId)
    if (!entry) return
    // Read the rooms at delivery time: a room removed meanwhile gets nothing.
    const rooms = entry.rooms.filter((r) => r.folder === folder)
    for (const room of rooms) {
      let msg: EmailInbound
      try {
        msg = await parseMail(m.source, {
          accountId,
          accountAddress: entry.cfg.address,
          roomId: room.id,
          folder,
          uid: m.uid,
          uidValidity: m.uidValidity,
          internalDate: m.internalDate,
          gmailThreadId: m.gmailThreadId,
          aliases: room.aliases,
          wasSent: (id) => this.d.store.wasSent(accountId, id),
          putFile: this.d.putFile,
        })
      } catch (err) {
        // Never drop a mail silently: the room still sees that one came and could not be read.
        this.log(`[${accountId}] ${folder} uid ${m.uid} unreadable: ${errorText(err)}`)
        msg = unreadable(accountId, room.id, folder, m, errorText(err))
      }
      // Our own sent mail showing up in a watched folder is not news.
      if (this.d.store.wasSent(accountId, msg.messageId)) continue
      await this.d.onInbound(msg)
    }
  }

  /**
   * Reply in a thread. The broker has already decided this send may go out
   * (room rules, drafts); the connector only delivers and remembers the id so
   * a reply to it is recognised as a reply to the Agent.
   */
  async send(req: EmailSendRequest, opts: { signature?: string } = {}): Promise<Result<EmailSendResult>> {
    const entry = this.accounts.get(req.accountId)
    if (!entry) return { ok: false, error: `no email account ${req.accountId}` }
    if (!entry.rooms.some((r) => r.id === req.roomId)) return { ok: false, error: `room ${req.roomId} is not on this account` }
    if (req.actor.kind === "agent") {
      const room = entry.rooms.find((r) => r.id === req.roomId)!
      const alias = req.actor.alias
      if (!room.aliases.some((a) => a.toLowerCase() === alias.toLowerCase()) || mailboxOf(alias) !== mailboxOf(entry.cfg.address)) {
        return { ok: false, error: `email: ${alias} is not an alias of this room's Agent` }
      }
    }
    try {
      const res = await sendReply(entry.cfg, req, opts, this.d.send)
      this.d.store.rememberSent(req.accountId, res.messageId, { roomId: req.roomId, ts: new Date().toISOString() })
      return { ok: true, value: res }
    } catch (err) {
      return { ok: false, error: `email send failed: ${errorText(err)}` }
    }
  }

  async edit(): Promise<Result<never>> {
    return { ok: false, error: "email cannot edit a sent mail" }
  }

  async delete(): Promise<Result<never>> {
    return { ok: false, error: "email cannot delete a sent mail" }
  }

  async react(): Promise<Result<never>> {
    return { ok: false, error: "email has no reactions" }
  }

  /** The connect step: log in to IMAP and SMTP, and list the folders for the room picker. */
  static async verify(cfg: EmailAccountConfig): Promise<Result<{ folders: FolderInfo[] }>> {
    if (cfg.preset !== "custom" && EMAIL_PRESETS[cfg.preset].oauthOnly) {
      return { ok: false, error: EMAIL_PRESETS[cfg.preset].hint }
    }
    let folders: FolderInfo[]
    try {
      folders = await listFolders(cfg)
    } catch (err) {
      const kind = classifyImapError(err)
      if (kind === "auth") {
        return {
          ok: false,
          error: `IMAP refused the login (${errorText(err)}). Check the app password, and that IMAP is on for this mailbox.`,
        }
      }
      return { ok: false, error: `could not reach the IMAP server: ${errorText(err)}` }
    }
    try {
      await verifySmtp(cfg)
    } catch (err) {
      return { ok: false, error: `IMAP works, but SMTP refused: ${errorText(err)}` }
    }
    return { ok: true, value: { folders } }
  }
}

const NOT_PICKABLE = new Set(["\\Sent", "\\Trash", "\\Junk", "\\Drafts"])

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
      .sort((a, b) => (a.path === "INBOX" ? -1 : b.path === "INBOX" ? 1 : a.path.localeCompare(b.path)))
  })
}

function unreadable(accountId: string, roomId: string, folder: string, m: FetchedMail, error: string): EmailInbound {
  const messageId = `<${m.uid}.${m.uidValidity}@${encodeURIComponent(folder)}.supermux.invalid>`
  return {
    accountId,
    roomId,
    folder,
    uid: m.uid,
    uidValidity: m.uidValidity,
    messageId,
    threadId: `uid:${folder}/${m.uidValidity}/${m.uid}`,
    from: { address: "" },
    replyTo: [],
    to: [],
    cc: [],
    subject: "",
    ts: (m.internalDate ?? new Date()).toISOString(),
    text: `[A mail arrived that supermux could not read: ${error}]`,
    quotedCut: false,
    attachments: [],
    references: [],
    repliesToOwn: false,
    fromSelf: false,
    automated: false,
  }
}

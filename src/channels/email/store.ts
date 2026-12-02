/**
 * The email connector's private per-account state, in `<account data_dir>/email.db`:
 *
 * - `cursors`: per folder, UIDVALIDITY + the last UID handed to the broker;
 * - `mails`: the headers of every mail seen in a room or sent by us, so a reply
 *   (the broker passes only the parent's ext_id) can go reply-all with the right
 *   References and Subject, and a send by thread can find the newest mail;
 * - `sent`: the Message-IDs we sent, which is how "a reply to the Agent" is told.
 *
 * No bodies are kept here (the broker keeps room history); headers age out with
 * the 90-day prune, sent ids too.
 */

import { Database } from "bun:sqlite"
import type { MailAddress } from "./address"
import type { EmailStateStore, ReplyParent } from "./types"

export const MAIL_RETENTION_DAYS = 90

export interface StoredMail extends ReplyParent {
  messageId: string
  folder: string
  thread: string
  at: string
}

export class EmailStore implements EmailStateStore {
  private readonly db: Database

  constructor(path: string) {
    this.db = new Database(path, { create: true })
    this.db.exec("PRAGMA journal_mode = WAL; PRAGMA busy_timeout = 3000;")
    this.db.exec(`
      CREATE TABLE IF NOT EXISTS cursors (folder TEXT PRIMARY KEY, uid_validity TEXT NOT NULL, last_uid INTEGER NOT NULL);
      CREATE TABLE IF NOT EXISTS sent (ext_id TEXT PRIMARY KEY, at TEXT NOT NULL);
      CREATE TABLE IF NOT EXISTS mails (
        ext_id TEXT PRIMARY KEY, folder TEXT NOT NULL, thread TEXT NOT NULL, at TEXT NOT NULL,
        subject TEXT NOT NULL, from_json TEXT NOT NULL, reply_to_json TEXT NOT NULL,
        to_json TEXT NOT NULL, cc_json TEXT NOT NULL, refs_json TEXT NOT NULL
      );
      CREATE INDEX IF NOT EXISTS mails_thread ON mails(thread, at);
    `)
  }

  close(): void {
    this.db.close()
  }

  getCursor(_accountId: string, folder: string): { uidValidity: string; lastUid: number } | undefined {
    const r = this.db.query("SELECT uid_validity, last_uid FROM cursors WHERE folder = ?").get(folder) as
      | { uid_validity: string; last_uid: number }
      | null
    return r ? { uidValidity: r.uid_validity, lastUid: r.last_uid } : undefined
  }

  setCursor(_accountId: string, folder: string, c: { uidValidity: string; lastUid: number }): void {
    this.db
      .query("INSERT INTO cursors (folder, uid_validity, last_uid) VALUES (?, ?, ?) ON CONFLICT(folder) DO UPDATE SET uid_validity = excluded.uid_validity, last_uid = excluded.last_uid")
      .run(folder, c.uidValidity, c.lastUid)
  }

  rememberSent(_accountId: string, messageId: string, meta: { ts: string }): void {
    this.db.query("INSERT OR REPLACE INTO sent (ext_id, at) VALUES (?, ?)").run(messageId, meta.ts)
  }

  wasSent(_accountId: string, messageId: string): boolean {
    return this.db.query("SELECT 1 FROM sent WHERE ext_id = ?").get(messageId) != null
  }

  rememberMail(m: StoredMail): void {
    this.db
      .query(
        // An upsert that keeps the row's place: the same mail seen again (in a second
        // watched folder) must not become "the newest in its thread".
        `INSERT INTO mails (ext_id, folder, thread, at, subject, from_json, reply_to_json, to_json, cc_json, refs_json)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
         ON CONFLICT(ext_id) DO UPDATE SET folder = excluded.folder`,
      )
      .run(m.messageId, m.folder, m.thread, m.at, m.subject, j(m.from), j(m.replyTo), j(m.to), j(m.cc), JSON.stringify(m.references))
  }

  getMail(extId: string): StoredMail | undefined {
    const r = this.db.query("SELECT * FROM mails WHERE ext_id = ?").get(extId) as Row | null
    return r ? fromRow(r) : undefined
  }

  /**
   * The newest mail in a thread (in a folder, when given), by the order WE saw
   * them: Date headers have one-second precision and senders' clocks drift, so
   * a reply can carry an earlier Date than the mail it answers.
   */
  latestInThread(thread: string, folder?: string): StoredMail | undefined {
    const r = (folder
      ? this.db.query("SELECT * FROM mails WHERE thread = ? AND folder = ? ORDER BY rowid DESC LIMIT 1").get(thread, folder)
      : this.db.query("SELECT * FROM mails WHERE thread = ? ORDER BY rowid DESC LIMIT 1").get(thread)) as Row | null
    return r ? fromRow(r) : undefined
  }

  prune(now = Date.now()): void {
    const edge = new Date(now - MAIL_RETENTION_DAYS * 86_400_000).toISOString()
    this.db.query("DELETE FROM mails WHERE at < ?").run(edge)
    this.db.query("DELETE FROM sent WHERE at < ?").run(edge)
  }
}

interface Row {
  ext_id: string
  folder: string
  thread: string
  at: string
  subject: string
  from_json: string
  reply_to_json: string
  to_json: string
  cc_json: string
  refs_json: string
}

const j = (a: MailAddress[]) => JSON.stringify(a)

function fromRow(r: Row): StoredMail {
  return {
    messageId: r.ext_id,
    folder: r.folder,
    thread: r.thread,
    at: r.at,
    subject: r.subject,
    from: JSON.parse(r.from_json),
    replyTo: JSON.parse(r.reply_to_json),
    to: JSON.parse(r.to_json),
    cc: JSON.parse(r.cc_json),
    references: JSON.parse(r.refs_json),
  }
}

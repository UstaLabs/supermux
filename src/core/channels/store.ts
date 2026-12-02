// #79 Channels — the tables of migration 058, as typed rows. No rules here: the router decides, this stores.
import { createHash, randomBytes } from "node:crypto"
import type { Db } from "../storage/db"
import type {
  Account, Actor, ChannelRequest, Draft, MessageState, Room, RoomFile, RoomMessage, SummaryRun, WakeEvent, WakeKind,
} from "./types"

export function newId(prefix: string): string {
  return `${prefix}_${randomBytes(6).toString("base64url").replace(/[-_]/g, "x").toLowerCase()}`
}

/** A service sender id never leaves the broker: rooms and messages hold this per-account hash instead. */
export function senderRef(account: string, ext: string): string {
  return createHash("sha256").update(`${account}\0${ext}`).digest("hex").slice(0, 16)
}

const j = (v: unknown) => JSON.stringify(v)
const pj = <T>(s: unknown, d: T): T => { if (typeof s !== "string" || !s) return d; try { return JSON.parse(s) as T } catch { return d } }
const b = (v: unknown) => v === 1 || v === true

/** The account row plus what only the broker sees. */
export interface AccountRow extends Account { self_ref: string | null; config: Record<string, unknown> }
/** The room row plus the Agent's read marker. */
export interface RoomRow extends Room { read_upto: string | null }
/** The message row plus what only the broker sees. */
export interface MessageRow extends RoomMessage { ext_id: string | null; seq: number; reply_to_ext: string | null; summary_run: string | null; chat_ref: string | null; sender_ext: string | null }

function toAccount(r: any): AccountRow {
  return {
    id: r.id, service: r.service, how: r.how, label: r.label, address_masked: r.address_masked, status: r.status,
    status_detail: r.status_detail ?? null, own_identity: b(r.own_identity), read_receipts: b(r.read_receipts),
    sign_replies: b(r.sign_replies), scope: r.scope, owner: r.owner, created_at: r.created_at,
    created_by: pj(r.created_by, { kind: "system", why: "unknown" }), updated_at: r.updated_at,
    updated_by: pj(r.updated_by, { kind: "system", why: "unknown" }), self_ref: r.self_ref ?? null, config: pj(r.config, {}),
  }
}

function toRoom(r: any): RoomRow {
  return {
    id: r.id, handle: r.handle, account_id: r.account_id, name: r.name, kind: r.kind, chat_ref: r.chat_ref, agent: r.agent,
    looks: r.looks, summary_at: pj(r.summary_at, []), may: r.may, who: r.who, people: pj(r.people, []),
    self_chat: b(r.self_chat), trigger_word: r.trigger_word ?? null, people_count: r.people_count ?? null, retention_days: r.retention_days,
    joined_at: r.joined_at, scope: r.scope, owner: r.owner, created_at: r.created_at, created_by: pj(r.created_by, { kind: "system", why: "unknown" }),
    updated_at: r.updated_at, updated_by: pj(r.updated_by, { kind: "system", why: "unknown" }), read_upto: r.read_upto ?? null,
  }
}

function toMessage(r: any): MessageRow {
  return {
    id: r.id, room_id: r.room_id, at: r.at,
    from: { ref: r.sender_ref, id: r.sender_id ?? null, name: r.sender_name, me: b(r.from_me), owner: b(r.from_owner), agent: b(r.from_agent) },
    text: r.text, reply_to: r.reply_to ?? null, thread: r.thread ?? null, files: pj<RoomFile[]>(r.files, []),
    mentions: pj(r.mentions, []), wakes: r.wakes_via ? { via: r.wakes_via } : null, state: r.state,
    edited: pj(r.edited, null), deleted: pj(r.deleted, null), reactions: pj(r.reactions, []),
    draft_id: r.draft_id ?? null, event_id: r.event_id ?? null, sent_by: pj(r.sent_by, null), error: r.error ?? null,
    ext_id: r.ext_id ?? null, seq: r.seq, reply_to_ext: r.reply_to_ext ?? null, summary_run: r.summary_run ?? null, chat_ref: r.chat_ref ?? null, sender_ext: r.sender_ext ?? null, subject: r.subject ?? null,
  }
}

function toDraft(r: any): Draft {
  return {
    id: r.id, room_id: r.room_id, agent: r.agent, kind: r.kind, text: r.text, reply_to: r.reply_to ?? null,
    target: r.target ?? null, old_text: r.old_text ?? null, files: pj(r.files, []), state: r.state,
    created_at: r.created_at, expires_at: r.expires_at, decided_at: r.decided_at ?? null, decided_by: pj(r.decided_by, null),
    sent_text: r.sent_text ?? null, message_id: r.message_id ?? null, reason: r.reason ?? null,
  }
}

export interface RequestRow extends ChannelRequest { chat_ref: string; held: unknown[]; owner: string }
function toRequest(r: any): RequestRow {
  return {
    id: r.id, account_id: r.account_id, sender: { ref: r.sender_ref, name: r.sender_name }, code: r.code,
    first_text: r.first_text, waiting_since: r.waiting_since, code_expires_at: r.code_expires_at, state: r.state,
    lands: pj(r.lands, { new_direct: true, agent: "" }), decided_at: r.decided_at ?? null, decided_by: pj(r.decided_by, null),
    chat_ref: r.chat_ref, held: pj(r.held, []), owner: r.owner,
  }
}

function toRun(r: any): SummaryRun {
  return { id: r.id, room_id: r.room_id, agent: r.agent, due_at: r.due_at, from_at: r.from_at, to_at: r.to_at, message_count: r.message_count, state: r.state, closed_at: r.closed_at ?? null }
}

function toEvent(r: any): WakeEvent & { payload: Record<string, unknown> } {
  return { id: r.id, room_id: r.room_id ?? null, agent: r.agent, kind: r.kind, message_ids: pj(r.message_ids, []), created_at: r.created_at, delivered_at: r.delivered_at ?? null, payload: pj(r.payload, {}) }
}

export class ChannelsStore {
  constructor(readonly db: Db, private readonly now: () => Date = () => new Date()) {}
  private iso(): string { return this.now().toISOString() }

  // ---- accounts
  createAccount(a: Omit<AccountRow, "created_at" | "updated_at" | "updated_by">): AccountRow {
    const at = this.iso()
    this.db.run(`INSERT INTO channel_accounts (id, service, how, label, address_masked, self_ref, config, status, status_detail, own_identity, read_receipts, sign_replies, scope, owner, created_at, created_by, updated_at, updated_by)
      VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)`,
      [a.id, a.service, a.how, a.label, a.address_masked, a.self_ref, j(a.config), a.status, a.status_detail, a.own_identity ? 1 : 0, a.read_receipts ? 1 : 0, a.sign_replies ? 1 : 0, a.scope, a.owner, at, j(a.created_by), at, j(a.created_by)])
    return this.account(a.id)!
  }
  account(id: string): AccountRow | null { const r = this.db.query("SELECT * FROM channel_accounts WHERE id = ?").get(id); return r ? toAccount(r) : null }
  accounts(): AccountRow[] { return this.db.query("SELECT * FROM channel_accounts ORDER BY created_at").all().map(toAccount) }
  updateAccount(id: string, patch: Partial<Omit<AccountRow, "id" | "created_at" | "created_by" | "updated_at" | "updated_by">>, by: Actor): AccountRow | null {
    const cols: string[] = []; const vals: any[] = []
    for (const [k, v] of Object.entries(patch)) {
      if (v === undefined) continue
      cols.push(`${k} = ?`)
      vals.push(k === "config" ? j(v) : typeof v === "boolean" ? (v ? 1 : 0) : v)
    }
    cols.push("updated_at = ?", "updated_by = ?"); vals.push(this.iso(), j(by), id)
    this.db.run(`UPDATE channel_accounts SET ${cols.join(", ")} WHERE id = ?`, vals)
    return this.account(id)
  }
  deleteAccount(id: string): void { this.db.run("DELETE FROM channel_accounts WHERE id = ?", [id]) }

  // ---- rooms
  createRoom(r: Omit<RoomRow, "created_at" | "updated_at" | "updated_by" | "read_upto">): RoomRow {
    const at = this.iso()
    this.db.run(`INSERT INTO channel_rooms (id, handle, account_id, name, kind, chat_ref, agent, looks, summary_at, may, who, people, trigger_word, people_count, retention_days, joined_at, scope, owner, created_at, created_by, updated_at, updated_by, self_chat)
      VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)`,
      [r.id, r.handle, r.account_id, r.name, r.kind, r.chat_ref, r.agent, r.looks, j(r.summary_at), r.may, r.who, j(r.people), r.trigger_word, r.people_count, r.retention_days, r.joined_at, r.scope, r.owner, at, j(r.created_by), at, j(r.created_by), r.self_chat ? 1 : 0])
    return this.room(r.id)!
  }
  room(id: string): RoomRow | null { const r = this.db.query("SELECT * FROM channel_rooms WHERE id = ?").get(id); return r ? toRoom(r) : null }
  roomByChat(account: string, chat: string): RoomRow | null { const r = this.db.query("SELECT * FROM channel_rooms WHERE account_id = ? AND chat_ref = ?").get(account, chat); return r ? toRoom(r) : null }
  rooms(filter: { agent?: string; account?: string } = {}): RoomRow[] {
    if (filter.agent) return this.db.query("SELECT * FROM channel_rooms WHERE agent = ? ORDER BY created_at").all(filter.agent).map(toRoom)
    if (filter.account) return this.db.query("SELECT * FROM channel_rooms WHERE account_id = ? ORDER BY created_at").all(filter.account).map(toRoom)
    return this.db.query("SELECT * FROM channel_rooms ORDER BY created_at").all().map(toRoom)
  }
  updateRoom(id: string, patch: Partial<Omit<RoomRow, "id" | "created_at" | "created_by" | "updated_at" | "updated_by">>, by: Actor): RoomRow | null {
    const cols: string[] = []; const vals: any[] = []
    for (const [k, v] of Object.entries(patch)) {
      if (v === undefined) continue
      cols.push(`${k} = ?`)
      vals.push(k === "summary_at" || k === "people" ? j(v) : typeof v === "boolean" ? (v ? 1 : 0) : v)
    }
    cols.push("updated_at = ?", "updated_by = ?"); vals.push(this.iso(), j(by), id)
    this.db.run(`UPDATE channel_rooms SET ${cols.join(", ")} WHERE id = ?`, vals)
    return this.room(id)
  }
  /** Moves the Agent's unread marker; never touches the service (read receipts are separate). */
  setReadUpto(room: string, messageId: string): void { this.db.run("UPDATE channel_rooms SET read_upto = ? WHERE id = ?", [messageId, room]) }
  deleteRoom(id: string): void { this.db.run("DELETE FROM channel_rooms WHERE id = ?", [id]) }

  // ---- messages
  private nextSeq(): number { return ((this.db.query("SELECT MAX(seq) AS s FROM channel_messages").get() as any)?.s ?? 0) + 1 }
  addMessage(m: Omit<MessageRow, "seq">): MessageRow {
    this.db.run(`INSERT INTO channel_messages (id, room_id, ext_id, seq, at, sender_ref, sender_name, from_me, from_owner, from_agent, text, reply_to, reply_to_ext, thread, chat_ref, sender_ext, sender_id, subject, files, mentions, wakes_via, state, edited, deleted, reactions, draft_id, event_id, summary_run, sent_by, error)
      VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)`,
      [m.id, m.room_id, m.ext_id, this.nextSeq(), m.at, m.from.ref, m.from.name, m.from.me ? 1 : 0, m.from.owner ? 1 : 0, m.from.agent ? 1 : 0,
       m.text, m.reply_to, m.reply_to_ext, m.thread, m.chat_ref, m.sender_ext, m.from.id ?? null, m.subject, j(m.files), j(m.mentions), m.wakes?.via ?? null, m.state,
       m.edited ? j(m.edited) : null, m.deleted ? j(m.deleted) : null, j(m.reactions), m.draft_id, m.event_id, m.summary_run, m.sent_by ? j(m.sent_by) : null, m.error])
    return this.message(m.id)!
  }
  message(id: string): MessageRow | null { const r = this.db.query("SELECT * FROM channel_messages WHERE id = ?").get(id); return r ? toMessage(r) : null }
  messageByExt(room: string, ext: string): MessageRow | null { const r = this.db.query("SELECT * FROM channel_messages WHERE room_id = ? AND ext_id = ?").get(room, ext); return r ? toMessage(r) : null }
  /** v2: a Telegram group became a supergroup: every message and room keeps working under the new ref. */
  moveChat(account: string, from: string, to: string): RoomRow | null {
    const r = this.roomByChat(account, from)
    this.db.run("UPDATE channel_rooms SET chat_ref = ? WHERE account_id = ? AND chat_ref = ?", [to, account, from])
    return r ? this.room(r.id) : null
  }
  /** The newest message from someone else in a room (or one conversation of an "anyone" room): the reply window. */
  lastInbound(room: string, convo: string | null): MessageRow | null {
    const r = convo
      ? this.db.query("SELECT * FROM channel_messages WHERE room_id = ? AND chat_ref = ? AND from_me = 0 ORDER BY seq DESC LIMIT 1").get(room, convo)
      : this.db.query("SELECT * FROM channel_messages WHERE room_id = ? AND from_me = 0 ORDER BY seq DESC LIMIT 1").get(room)
    return r ? toMessage(r) : null
  }
  updateMessage(id: string, patch: { ext_id?: string | null; at?: string; text?: string; state?: MessageState; edited?: RoomMessage["edited"]; deleted?: RoomMessage["deleted"]; reactions?: RoomMessage["reactions"]; event_id?: string | null; summary_run?: string | null; error?: string | null; sent_by?: Actor | null; wakes_via?: string | null; draft_id?: string | null }): MessageRow | null {
    const cols: string[] = []; const vals: any[] = []
    for (const [k, v] of Object.entries(patch)) {
      if (v === undefined) continue
      cols.push(`${k} = ?`)
      vals.push(k === "edited" || k === "deleted" || k === "reactions" || k === "sent_by" ? (v === null ? null : j(v)) : v)
    }
    if (!cols.length) return this.message(id)
    vals.push(id)
    this.db.run(`UPDATE channel_messages SET ${cols.join(", ")} WHERE id = ?`, vals)
    return this.message(id)
  }
  /** Newest last. `before` pages back; `after` reads forward from a message (exclusive). */
  messages(room: string, opts: { before?: string; after?: string; limit?: number; since?: string } = {}): MessageRow[] {
    const limit = Math.max(1, Math.min(opts.limit ?? 30, 500))
    const where = ["room_id = ?"]; const vals: any[] = [room]
    const seqOf = (id: string) => (this.db.query("SELECT seq FROM channel_messages WHERE id = ? AND room_id = ?").get(id, room) as any)?.seq
    if (opts.before) { const s = seqOf(opts.before); if (s !== undefined) { where.push("seq < ?"); vals.push(s) } }
    if (opts.after) { const s = seqOf(opts.after); if (s !== undefined) { where.push("seq > ?"); vals.push(s) } }
    if (opts.since) { where.push("at >= ?"); vals.push(opts.since) }
    if (opts.after) return this.db.query(`SELECT * FROM channel_messages WHERE ${where.join(" AND ")} ORDER BY seq ASC LIMIT ?`).all(...vals, limit).map(toMessage)
    return this.db.query(`SELECT * FROM channel_messages WHERE ${where.join(" AND ")} ORDER BY seq DESC LIMIT ?`).all(...vals, limit).map(toMessage).reverse()
  }
  unreadCount(room: RoomRow): number {
    const upto = room.read_upto ? (this.db.query("SELECT seq FROM channel_messages WHERE id = ?").get(room.read_upto) as any)?.seq ?? 0 : 0
    return (this.db.query("SELECT COUNT(*) AS n FROM channel_messages WHERE room_id = ? AND seq > ? AND from_agent = 0 AND state NOT IN ('draft','withdrawn','dropped','expired')").get(room.id, upto) as any).n
  }
  queuedForSummary(room: string): MessageRow[] { return this.db.query("SELECT * FROM channel_messages WHERE room_id = ? AND state = 'queued_for_summary' ORDER BY seq").all(room).map(toMessage) }
  /** Retention: drop messages older than each room's retention_days. Returns how many went. */
  sweepRetention(): number {
    let n = 0
    for (const r of this.rooms()) {
      const edge = new Date(this.now().getTime() - r.retention_days * 86400_000).toISOString()
      n += this.db.run("DELETE FROM channel_messages WHERE room_id = ? AND at < ?", [r.id, edge]).changes
    }
    return n
  }
  deleteRoomMessages(room: string): void { this.db.run("DELETE FROM channel_messages WHERE room_id = ?", [room]) }

  // ---- drafts
  createDraft(d: Omit<Draft, "decided_at" | "decided_by" | "sent_text" | "message_id" | "reason" | "state">, by: Actor): Draft {
    this.db.run(`INSERT INTO channel_drafts (id, room_id, agent, kind, text, reply_to, target, old_text, files, state, created_at, expires_at, created_by)
      VALUES (?,?,?,?,?,?,?,?,?,'waiting',?,?,?)`,
      [d.id, d.room_id, d.agent, d.kind, d.text, d.reply_to, d.target, d.old_text, j(d.files), d.created_at, d.expires_at, j(by)])
    return this.draft(d.id)!
  }
  draft(id: string): Draft | null { const r = this.db.query("SELECT * FROM channel_drafts WHERE id = ?").get(id); return r ? toDraft(r) : null }
  drafts(filter: { room?: string; agent?: string; state?: Draft["state"] } = {}): Draft[] {
    const where: string[] = []; const vals: any[] = []
    if (filter.room) { where.push("room_id = ?"); vals.push(filter.room) }
    if (filter.agent) { where.push("agent = ?"); vals.push(filter.agent) }
    if (filter.state) { where.push("state = ?"); vals.push(filter.state) }
    return this.db.query(`SELECT * FROM channel_drafts ${where.length ? "WHERE " + where.join(" AND ") : ""} ORDER BY created_at DESC`).all(...vals).map(toDraft)
  }
  updateDraft(id: string, patch: Partial<Omit<Draft, "id" | "room_id" | "agent" | "kind" | "created_at">>): Draft | null {
    const cols: string[] = []; const vals: any[] = []
    for (const [k, v] of Object.entries(patch)) {
      if (v === undefined) continue
      cols.push(`${k} = ?`); vals.push(k === "files" || k === "decided_by" ? (v === null ? null : j(v)) : v)
    }
    vals.push(id)
    if (cols.length) this.db.run(`UPDATE channel_drafts SET ${cols.join(", ")} WHERE id = ?`, vals)
    return this.draft(id)
  }
  /** Atomically moves a waiting draft to a final state; false when it was no longer waiting (a race with the owner). */
  closeDraft(id: string, state: Exclude<Draft["state"], "waiting">, by: Actor, extra: { reason?: string | null } = {}): boolean {
    return this.db.run("UPDATE channel_drafts SET state = ?, decided_at = ?, decided_by = ?, reason = COALESCE(?, reason) WHERE id = ? AND state = 'waiting'",
      [state, this.iso(), j(by), extra.reason ?? null, id]).changes === 1
  }
  expiredDrafts(): Draft[] { return this.db.query("SELECT * FROM channel_drafts WHERE state = 'waiting' AND expires_at <= ?").all(this.iso()).map(toDraft) }

  // ---- requests
  createRequest(r: Omit<RequestRow, "decided_at" | "decided_by" | "state">): RequestRow {
    this.db.run(`INSERT INTO channel_requests (id, account_id, chat_ref, sender_ref, sender_name, code, first_text, held, waiting_since, code_expires_at, state, lands, owner)
      VALUES (?,?,?,?,?,?,?,?,?,?,'waiting',?,?)`,
      [r.id, r.account_id, r.chat_ref, r.sender.ref, r.sender.name, r.code, r.first_text, j(r.held), r.waiting_since, r.code_expires_at, j(r.lands), r.owner])
    return this.request(r.id)!
  }
  request(id: string): RequestRow | null { const r = this.db.query("SELECT * FROM channel_requests WHERE id = ?").get(id); return r ? toRequest(r) : null }
  openRequest(account: string, sender: string): RequestRow | null { const r = this.db.query("SELECT * FROM channel_requests WHERE account_id = ? AND sender_ref = ? AND state = 'waiting'").get(account, sender); return r ? toRequest(r) : null }
  requests(state?: ChannelRequest["state"]): RequestRow[] {
    return (state ? this.db.query("SELECT * FROM channel_requests WHERE state = ? ORDER BY waiting_since").all(state) : this.db.query("SELECT * FROM channel_requests ORDER BY waiting_since").all()).map(toRequest)
  }
  /** A stranger the owner let in on this account (they may write to its "anyone" room from then on). */
  admitted(account: string, sender: string): boolean { return !!this.db.query("SELECT 1 FROM channel_requests WHERE account_id = ? AND sender_ref = ? AND state = 'approved'").get(account, sender) }
  holdOnRequest(id: string, held: unknown[]): void { this.db.run("UPDATE channel_requests SET held = ? WHERE id = ?", [j(held), id]) }
  closeRequest(id: string, state: "approved" | "ignored" | "expired", by: Actor): boolean {
    return this.db.run("UPDATE channel_requests SET state = ?, decided_at = ?, decided_by = ? WHERE id = ? AND state = 'waiting'", [state, this.iso(), j(by), id]).changes === 1
  }

  // ---- summary runs
  createRun(r: Omit<SummaryRun, "closed_at" | "state">): SummaryRun {
    this.db.run("INSERT INTO channel_summary_runs (id, room_id, agent, due_at, from_at, to_at, message_count, state) VALUES (?,?,?,?,?,?,?,'due')",
      [r.id, r.room_id, r.agent, r.due_at, r.from_at, r.to_at, r.message_count])
    return this.run(r.id)!
  }
  run(id: string): SummaryRun | null { const r = this.db.query("SELECT * FROM channel_summary_runs WHERE id = ?").get(id); return r ? toRun(r) : null }
  lastRun(room: string): SummaryRun | null { const r = this.db.query("SELECT * FROM channel_summary_runs WHERE room_id = ? ORDER BY due_at DESC LIMIT 1").get(room); return r ? toRun(r) : null }
  runs(room: string, limit = 20): SummaryRun[] { return this.db.query("SELECT * FROM channel_summary_runs WHERE room_id = ? ORDER BY due_at DESC LIMIT ?").all(room, limit).map(toRun) }
  closeRun(id: string, state: "done" | "quiet"): void { this.db.run("UPDATE channel_summary_runs SET state = ?, closed_at = ? WHERE id = ? AND state = 'due'", [state, this.iso(), id]) }

  // ---- wake events
  createEvent(e: { id: string; room_id: string | null; agent: string; kind: WakeKind; message_ids: string[]; payload?: Record<string, unknown> }): void {
    this.db.run("INSERT INTO channel_events (id, room_id, agent, kind, message_ids, payload, created_at) VALUES (?,?,?,?,?,?,?)",
      [e.id, e.room_id, e.agent, e.kind, j(e.message_ids), j(e.payload ?? {}), this.iso()])
  }
  event(id: string) { const r = this.db.query("SELECT * FROM channel_events WHERE id = ?").get(id); return r ? toEvent(r) : null }
  pendingEvents() { return this.db.query("SELECT * FROM channel_events WHERE delivered_at IS NULL ORDER BY created_at").all().map(toEvent) }
  markDelivered(id: string): void { this.db.run("UPDATE channel_events SET delivered_at = ? WHERE id = ?", [this.iso(), id]) }
}

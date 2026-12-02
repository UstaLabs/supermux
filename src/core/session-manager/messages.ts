import type { Db } from "../storage/db"
import type { FileStore } from "../files/store"
import { makeLogger } from "../../shared/log"

const log = makeLogger("core/session-manager/messages")

export interface AttachmentRef {
  file_id: string
  kind: string
  mime?: string
  size?: number
  name?: string
  /** The DISPLAYED size and a clip's length, from the file's header (FileStore). */
  width?: number
  height?: number
  duration_ms?: number
  /** The picture the sending phone made of a clip — its own file, kept alive with this message. */
  poster_file_id?: string
}

export interface Message {
  id: string
  ts: string
  direction: "inbound" | "outbound"
  channel: string
  chat_id: string
  message_id?: string
  op?: "reply" | "react" | "edit_message" | "compaction"
  text?: string
  edited_at?: string
  attachments?: AttachmentRef[]
  reactions?: Array<{ emoji: string; ts: string }>
  /** True when this outbound entry is an agent-returned error, so clients can
   *  render it distinctly (icon/style) without the text being decorated. */
  error?: boolean
  /** Set on the user's line to a subagent ("↪ to <subagent>: <text>"): which subagent it went to. */
  subagent_id?: string
  /** Set on an inbox message delivered to this session: the sending session's id. */
  from_session_id?: string
  /** The sender's display name when it sent the message (kept in the inbox file): a session's name, "supermux", or a council's name. */
  from_session_name?: string
  /** The sending session's agent kind, when the sender is a session. */
  from_agent?: string
  /** A council's forwarded report in the caller's log (spec §5.1): which council, round and member letter. */
  council_id?: string
  council_round?: number
  council_letter?: string
  /** #104: an html card the agent showed (show_html); GET /html/<id> serves the page. */
  card?: { id: string; title: string; height?: number; desktop_height?: number }
  /** #104: set on the user's message that a click in an html card sent. */
  from_card?: { id: string; title: string }
  /** #79: a Channels room turn in an Agent's chat (RoomCard in src/core/channels/api.ts). */
  room_card?: import("../channels/api").RoomCard
  /** #144: the "Compacted" line (op "compaction"): how it went, the context before → after, and Claude's summary. */
  compaction?: MessageCompaction
  /** Card #76: the live stream this reply replaces in the app. Sent with the live frame only; never stored. */
  stream?: string
}

type AppendL  = (sessionId: string, entry: Message) => void
type UpdateL  = (sessionId: string, entry_id: string, patch: { text?: string; edited_at?: string }) => void
type ReactL   = (sessionId: string, entry_id: string, emoji: string, ts: string) => void
type RemoveL  = (sessionId: string) => void

export class MessageStore {
  private appendListeners: AppendL[] = []
  private updateListeners: UpdateL[] = []
  private reactListeners:  ReactL[] = []
  private removeListeners: RemoveL[] = []

  constructor(private readonly db: Db, private readonly fileStore?: FileStore) {}

  on(event: "append", h: AppendL): void
  on(event: "update", h: UpdateL): void
  on(event: "reaction", h: ReactL): void
  on(event: "remove", h: RemoveL): void
  on(event: string, h: any): void {
    if (event === "append") this.appendListeners.push(h)
    else if (event === "update") this.updateListeners.push(h)
    else if (event === "reaction") this.reactListeners.push(h)
    else if (event === "remove") this.removeListeners.push(h)
  }

  append(sessionId: string, entry: Message): void {
    this.insert(sessionId, entry)
    for (const h of this.appendListeners) h(sessionId, entry)
  }

  /** #169: many rows at once (an imported conversation's history), in one transaction and with no live frames: the
   *  chat reads them when it is opened. A row whose id is already there is left as it is. */
  appendMany(sessionId: string, entries: Message[]): void {
    const known = new Set((this.db.prepare("SELECT id FROM messages WHERE session_id = ?").all(sessionId) as { id: string }[]).map((r) => r.id))
    this.db.transaction(() => {
      for (const entry of entries) if (!known.has(entry.id)) this.insert(sessionId, entry)
    })()
  }

  private insert(sessionId: string, entry: Message): void {
    // Each attachment carries what its file's header said (size, length, poster), read when the
    // file was stored. In place: the channels send this same `entry` right after the append.
    if (this.fileStore && entry.attachments?.length) entry.attachments = this.fileStore.withMediaMeta(entry.attachments)
    this.db.prepare(`
      INSERT INTO messages (id, session, session_id, ts, direction, channel, chat_id, message_id, op, text, edited_at, attachments, reactions, error, subagent_id, from_session_id, from_session_name, from_agent, council_id, council_round, council_letter, card, from_card, compaction, room_card)
      VALUES (?, '', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
    `).run(
      entry.id,
      sessionId,
      entry.ts,
      entry.direction,
      entry.channel,
      entry.chat_id,
      entry.message_id ?? null,
      entry.op ?? null,
      entry.text ?? null,
      entry.edited_at ?? null,
      entry.attachments ? JSON.stringify(entry.attachments) : null,
      entry.reactions ? JSON.stringify(entry.reactions) : null,
      entry.error ? 1 : 0,
      entry.subagent_id ?? null,
      entry.from_session_id ?? null,
      entry.from_session_name ?? null,
      entry.from_agent ?? null,
      entry.council_id ?? null,
      entry.council_round ?? null,
      entry.council_letter ?? null,
      entry.card ? JSON.stringify(entry.card) : null,
      entry.from_card ? JSON.stringify(entry.from_card) : null,
      entry.compaction ? JSON.stringify(entry.compaction) : null,
      entry.room_card ? JSON.stringify(entry.room_card) : null,
    )
    // Bump ref_count for each attachment so the hourly GC sweep doesn't reap a
    // file that's still referenced by this row. fileStore is optional (tests
    // that don't exercise attachment lifecycle skip wiring it). bumpRef is
    // async by signature, but bun:sqlite is synchronous under the hood — the
    // UPDATE has already landed by the time the promise settles, so .catch()
    // is just promise-rejection bookkeeping, not an ordering concern.
    if (this.fileStore && entry.attachments?.length) {
      for (const file_id of referencedFiles(entry.attachments)) {
        this.fileStore.bumpRef(file_id).catch((err) =>
          log.error("messages_bumpref_failed", { file_id, err: err?.message ?? String(err) }),
        )
      }
    }
  }

  get(sessionId: string, limit: number = 200): Message[] {
    // Fetch the newest `limit` rows (DESC), then reverse so the caller sees
    // them in ascending (oldest-first) order — same shape as the old in-memory
    // ring. This is what makes `get(s, 1)` return the newest single entry
    // rather than the oldest.
    const rows = this.db.prepare(`
      SELECT * FROM (
        SELECT rowid AS _rowid, * FROM messages
        WHERE session_id = ?
        ORDER BY ts DESC, rowid DESC
        LIMIT ?
      ) ORDER BY ts ASC, _rowid ASC
    `).all(sessionId, limit) as any[]
    return rows.map(rowToMessage)
  }

  /** The session's newest assistant reply text: not an error, not blank (a delegated child's last message, spec §3). */
  lastReply(sessionId: string): string | undefined {
    const row = this.db.prepare(`
      SELECT text FROM messages
       WHERE session_id = ? AND direction = 'outbound' AND op = 'reply' AND error = 0
         AND trim(coalesce(text, '')) <> ''
       ORDER BY ts DESC, rowid DESC
       LIMIT 1
    `).get(sessionId) as { text: string } | null
    return row?.text
  }

  update(sessionId: string, entry_id: string, patch: { text?: string; edited_at?: string }): boolean {
    const sets: string[] = []
    const args: any[] = []
    if (patch.text !== undefined)      { sets.push("text = ?");      args.push(patch.text) }
    if (patch.edited_at !== undefined) { sets.push("edited_at = ?"); args.push(patch.edited_at) }
    if (sets.length === 0) return false
    args.push(entry_id, sessionId)
    const info = this.db.prepare(`UPDATE messages SET ${sets.join(", ")} WHERE id = ? AND session_id = ?`).run(...args)
    if (info.changes === 0) return false
    for (const h of this.updateListeners) h(sessionId, entry_id, patch)
    return true
  }

  /** Record the id the channel gave this message. The row is stored before the
   *  send (the transcript is the durable record), so the channel's own id
   *  arrives afterwards. Returns false when the row is gone. */
  setChannelMessageId(sessionId: string, entry_id: string, message_id: string): boolean {
    const info = this.db.prepare("UPDATE messages SET message_id = ? WHERE id = ? AND session_id = ?")
      .run(message_id, entry_id, sessionId)
    return info.changes > 0
  }

  /** Find a stored row by the id its channel assigned (Telegram's numeric id,
   *  say) — the only id an agent can name when it edits or reacts. */
  findByChannelMessageId(sessionId: string, chat_id: string, message_id: string): Message | undefined {
    const row = this.db.prepare(
      "SELECT * FROM messages WHERE session_id = ? AND chat_id = ? AND message_id = ? ORDER BY ts DESC, rowid DESC LIMIT 1"
    ).get(sessionId, chat_id, message_id) as any
    return row ? rowToMessage(row) : undefined
  }

  addReaction(sessionId: string, entry_id: string, emoji: string, ts: string): boolean {
    const row = this.db.prepare("SELECT reactions FROM messages WHERE id = ? AND session_id = ?").get(entry_id, sessionId) as { reactions: string | null } | undefined
    if (!row) return false
    const arr = row.reactions ? JSON.parse(row.reactions) : []
    arr.push({ emoji, ts })
    this.db.prepare("UPDATE messages SET reactions = ? WHERE id = ? AND session_id = ?").run(JSON.stringify(arr), entry_id, sessionId)
    for (const h of this.reactListeners) h(sessionId, entry_id, emoji, ts)
    return true
  }

  removeSession(sessionId: string): void {
    // Collect attachment file_ids BEFORE the DELETE so we can decrement
    // ref_count for each. Without this, files referenced only by this
    // session's messages would linger at ref_count > 0 forever (GC skips
    // anything ref_count > 0) — a slow but real leak.
    let referencedFileIds: string[] = []
    if (this.fileStore) {
      const rows = this.db.prepare("SELECT attachments FROM messages WHERE session_id = ? AND attachments IS NOT NULL").all(sessionId) as Array<{ attachments: string | null }>
      for (const row of rows) {
        if (!row.attachments) continue
        try {
          referencedFileIds.push(...referencedFiles(JSON.parse(row.attachments) as AttachmentRef[]))
        } catch (err: any) {
          log.warn("messages_remove_parse_attachments_failed", { sessionId, err: err?.message ?? String(err) })
        }
      }
    }
    this.db.prepare("DELETE FROM messages WHERE session_id = ?").run(sessionId)
    // Fire-and-forget release for each referenced file_id (same sync-under-the-
    // hood reasoning as append's bumpRef — bun:sqlite settles synchronously).
    if (this.fileStore && referencedFileIds.length > 0) {
      for (const file_id of referencedFileIds) {
        this.fileStore.release(file_id).catch((err) =>
          log.error("messages_release_failed", { file_id, err: err?.message ?? String(err) }),
        )
      }
    }
    for (const h of this.removeListeners) h(sessionId)
  }

  allSessions(): string[] {
    const rows = this.db.prepare("SELECT DISTINCT session_id FROM messages WHERE session_id IS NOT NULL").all() as Array<{ session_id: string }>
    return rows.map((r) => r.session_id)
  }

  /** ISO timestamp of the newest reply lastReply() would return, if any. */
  lastReplyAt(sessionId: string): string | undefined {
    const row = this.db.prepare(`
      SELECT ts FROM messages
       WHERE session_id = ? AND direction = 'outbound' AND op = 'reply' AND error = 0
         AND trim(coalesce(text, '')) <> ''
       ORDER BY ts DESC, rowid DESC
       LIMIT 1
    `).get(sessionId) as { ts: string } | null
    return row?.ts ?? undefined
  }

  /** The html card with this id in this session's log (#104), for a click that sends from it. */
  findCard(sessionId: string, cardId: string): { id: string; title: string } | undefined {
    const row = this.db.prepare("SELECT card FROM messages WHERE session_id = ? AND json_extract(card, '$.id') = ? LIMIT 1").get(sessionId, cardId) as { card: string } | undefined
    return row ? JSON.parse(row.card) : undefined
  }

  /** ISO timestamp of the newest message the user sent the session (web, telegram), if any. */
  lastUserInbound(sessionId: string): string | undefined {
    const row = this.db.prepare(
      "SELECT ts FROM messages WHERE session_id = ? AND direction = 'inbound' AND channel IN ('web', 'telegram') ORDER BY ts DESC, rowid DESC LIMIT 1"
    ).get(sessionId) as { ts: string } | null
    return row?.ts ?? undefined
  }

  /** The texts of the newest messages the user typed or dictated, in any session, newest first.
   *  Broker-made inbound rows (broker-*, review-*, greet-*) are not the user's words and are left out. */
  recentUserTexts(limit: number): string[] {
    const rows = this.db.prepare(`
      SELECT text FROM messages
       WHERE direction = 'inbound' AND channel IN ('web', 'telegram')
         AND trim(coalesce(text, '')) <> ''
         AND coalesce(message_id, '') NOT LIKE 'broker-%'
         AND coalesce(message_id, '') NOT LIKE 'review-%'
         AND coalesce(message_id, '') NOT LIKE 'greet-%'
       ORDER BY ts DESC, rowid DESC
       LIMIT ?
    `).all(limit) as Array<{ text: string }>
    return rows.map((r) => r.text)
  }

  /** ISO timestamp of the newest message in a session, or null if it has none. */
  newestTs(sessionId: string): string | null {
    const row = this.db.prepare(
      "SELECT ts FROM messages WHERE session_id = ? ORDER BY ts DESC, rowid DESC LIMIT 1"
    ).get(sessionId) as { ts: string } | undefined
    return row?.ts ?? null
  }
}

/** Every file a message keeps alive: each attachment's own, and a clip's poster. */
function referencedFiles(atts: readonly AttachmentRef[]): string[] {
  return atts.flatMap((a) => [a?.file_id, a?.poster_file_id].filter((id): id is string => typeof id === "string" && id.length > 0))
}

export type CompactionActor = { kind: "device"; name: string } | { kind: "supermux" } | { kind: "agent" }

export interface MessageCompaction {
  status: "completed" | "failed" | "cancelled"
  before?: number
  after?: number
  trigger?: "manual" | "auto"
  /** What the user asked to keep (Compact's note), when the agent takes one. */
  note?: string
  /**
   * Who started it (the team rule: record the actor, not just that it happened). A device's name until devices have
   * stable ids; "supermux" for #146's automatic Compact; "agent" for the agent's own. Absent when unknown.
   */
  actor?: CompactionActor
  summary?: string
  error?: string
}

function rowToMessage(row: any): Message {
  return {
    id: row.id,
    ts: row.ts,
    direction: row.direction,
    channel: row.channel,
    chat_id: row.chat_id,
    message_id: row.message_id ?? undefined,
    op: row.op ?? undefined,
    text: row.text ?? undefined,
    edited_at: row.edited_at ?? undefined,
    attachments: row.attachments ? JSON.parse(row.attachments) : undefined,
    reactions: row.reactions ? JSON.parse(row.reactions) : undefined,
    error: row.error ? true : undefined,
    subagent_id: row.subagent_id ?? undefined,
    from_session_id: row.from_session_id ?? undefined,
    from_session_name: row.from_session_name ?? undefined,
    from_agent: row.from_agent ?? undefined,
    council_id: row.council_id ?? undefined,
    council_round: row.council_round ?? undefined,
    council_letter: row.council_letter ?? undefined,
    card: row.card ? JSON.parse(row.card) : undefined,
    from_card: row.from_card ? JSON.parse(row.from_card) : undefined,
    compaction: row.compaction ? JSON.parse(row.compaction) : undefined,
    room_card: row.room_card ? JSON.parse(row.room_card) : undefined,
  }
}

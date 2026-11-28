// #169: "Import sessions": list the conversations an agent already has on this computer, and bring the ones the user
// picks into supermux. Ahmet's rule (2026-11-28): no options. An import always runs in the conversation's own folder
// (no worktree) and always FORKS: supermux continues a copy, the original stays the terminal's. Nothing starts at
// import: the session is created asleep, with its history already in the chat, and its first message resumes the copy.
import type { Db } from "../storage/db"
import type { Message } from "../session-manager/messages"
import { claudeProjectDirName } from "../agents/claude/project-dir"
import { forkClaudeTranscript, liveClaudeSessionIds, readClaudeHistory, scanClaudeSessions, type ImportableClaudeSession, type ImportedTurn } from "./claude"
import { join } from "path"

export const IMPORTABLE_AGENTS = ["claude"] as const
export type ImportableAgent = typeof IMPORTABLE_AGENTS[number]
export function isImportableAgent(v: unknown): v is ImportableAgent {
  return typeof v === "string" && (IMPORTABLE_AGENTS as readonly string[]).includes(v)
}

/** What a client sees of one importable conversation (never its file path). */
export type ImportableDto = Omit<ImportableClaudeSession, "path" | "accountUuid"> & {
  /** A terminal has it open right now (it is copied all the same; the terminal keeps the original). */
  live: boolean
}

export type ImportResult =
  | { id: string; ok: true; sessionId: string; name: string }
  | { id: string; ok: false; error: string }

export type ImporterDeps = {
  db: Db
  /** Claude's config folders whose `projects/` hold conversations (the user's own first). */
  claudeRoots(): string[]
  /** Config folders whose `sessions/<pid>.json` say what a Claude process has open now. */
  claudeLiveDirs(): string[]
  /** Folders supermux made for itself (its state dir, its worktrees): their conversations are its own. */
  isOwnFolder(cwd: string): boolean
  /** The folder as a session's workdir (real path); throws when it no longer exists. */
  normalizeWorkdir(cwd: string): string
  /** Creates the session asleep, NOT yet announced to clients. */
  createAsleep(args: { workdir: string; name: string; agent: ImportableAgent; agentSessionId: string; createdBy?: string }): Promise<{ id: string; name: string }>
  /** Tells the clients about it (workspace + session_added), once its history is in. */
  announce(sessionId: string): void
  /** Writes history rows without live frames (the chat loads them when it is opened). */
  appendHistory(sessionId: string, entries: Message[]): void
  newId(): string
  now(): Date
}

const DAY = 24 * 60 * 60 * 1000

export class SessionImporter {
  private readonly cache = new Map<string, any>()
  /** The last list's files, by agent and id: an import accepts only ids it offered (never a client's path). */
  private readonly offered = new Map<string, ImportableClaudeSession>()

  constructor(private readonly deps: ImporterDeps) {}

  /** Ids of the agent's conversations supermux already has: its sessions' own, and every original it imported. */
  private known(agent: ImportableAgent): Set<string> {
    const ids = new Set<string>()
    for (const r of this.deps.db.query("SELECT agent_session_id AS id FROM sessions WHERE agent = ? AND agent_session_id IS NOT NULL").all(agent) as { id: string }[]) ids.add(r.id)
    for (const r of this.deps.db.query("SELECT source_id AS id FROM session_imports WHERE agent = ?").all(agent) as { id: string }[]) ids.add(r.id)
    return ids
  }

  /** The importable conversations, newest first; `days` = only those used in that many days (0 = all). */
  list(agent: ImportableAgent, opts: { days?: number } = {}): ImportableDto[] {
    const known = this.known(agent)
    const days = opts.days ?? 0
    const found = scanClaudeSessions({
      roots: this.deps.claudeRoots(),
      skip: (id) => known.has(id),
      hide: (cwd) => this.deps.isOwnFolder(cwd),
      since: days > 0 ? this.deps.now().getTime() - days * DAY : undefined,
      cache: this.cache,
    })
    const live = liveClaudeSessionIds(this.deps.claudeLiveDirs())
    for (const s of found) this.offered.set(`${agent}:${s.id}`, s)
    return found.map(({ path: _p, accountUuid: _a, ...rest }) => ({ ...rest, live: live.has(rest.id) }))
  }

  /** Imports each id the last list offered; one that fails says why and the rest go on. */
  async import(agent: ImportableAgent, ids: string[], createdBy?: string): Promise<ImportResult[]> {
    const results: ImportResult[] = []
    const known = this.known(agent)
    for (const id of [...new Set(ids)]) {
      const item = this.offered.get(`${agent}:${id}`)
      if (!item) { results.push({ id, ok: false, error: "not offered: list the sessions again" }); continue }
      if (known.has(id)) { results.push({ id, ok: false, error: "already imported" }); continue }
      try {
        results.push({ id, ok: true, ...(await this.importClaude(item, createdBy)) })
        known.add(id)
      } catch (err) {
        results.push({ id, ok: false, error: err instanceof Error ? err.message : String(err) })
      }
    }
    return results
  }

  private async importClaude(item: ImportableClaudeSession, createdBy?: string): Promise<{ sessionId: string; name: string }> {
    let workdir: string
    try { workdir = this.deps.normalizeWorkdir(item.cwd) } catch { throw new Error(`its folder is gone: ${item.cwd}`) }
    // The copy goes where Claude looks for the folder supermux will run it in: under the user's own config, which
    // every account that shares history sees (accounts/homes.ts claudeLayout).
    const root = this.deps.claudeRoots()[0]
    if (!root) throw new Error("no Claude config folder")
    const copyId = this.deps.newId()
    const copy = await forkClaudeTranscript(item.path, item.id, join(root, "projects", claudeProjectDirName(workdir)), copyId)
    const history = await readClaudeHistory(copy)
    const created = await this.deps.createAsleep({ workdir, name: item.title, agent: "claude", agentSessionId: copyId, createdBy })
    this.deps.db.run(
      "INSERT INTO session_imports (session_id, agent, source_id, source_path, imported_at, imported_by) VALUES (?, ?, ?, ?, ?, ?)",
      [created.id, "claude", item.id, item.path, this.deps.now().toISOString(), createdBy ?? null],
    )
    this.deps.appendHistory(created.id, historyMessages(created.id, history.turns, history.total))
    this.deps.announce(created.id)
    return { sessionId: created.id, name: created.name }
  }
}

/** The chat rows of an imported history: what the user typed in, the agent's replies out, and a line where turns
 *  were left out. Ids are stable per session and turn, so a repeat write can't double a row. */
export function historyMessages(sessionId: string, turns: ImportedTurn[], total: number): Message[] {
  const rows: Message[] = []
  const omitted = total - turns.length
  turns.forEach((turn, i) => {
    rows.push(turn.role === "user"
      ? { id: `import:${sessionId}:${i}`, ts: turn.ts, direction: "inbound", channel: "import", chat_id: "import", text: turn.text }
      : { id: `import:${sessionId}:${i}`, ts: turn.ts, direction: "outbound", channel: "import", chat_id: "import", op: "reply", text: turn.text })
    if (i === 0 && omitted > 0) {
      rows.push({ id: `import:${sessionId}:gap`, ts: turn.ts, direction: "outbound", channel: "import", chat_id: "import", op: "reply",
        text: `_${omitted} earlier messages aren't shown here. The agent still has the whole conversation._` })
    }
  })
  return rows
}

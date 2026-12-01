// #169: "Import sessions": list the conversations an agent already has on this computer, and bring the ones the user
// picks into supermux. Ahmet's rule (2026-11-28): no options. An import always runs in the conversation's own folder
// (no worktree) and always FORKS: supermux continues a copy, the original stays the terminal's. Nothing starts at
// import: the session is created asleep, with its history already in the chat, and its first message resumes the copy.
import type { Db } from "../storage/db"
import type { Message } from "../session-manager/messages"
import { claudeProjectDirName } from "../agents/claude/project-dir"
import { forkClaudeTranscript, liveClaudeSessionIds, readClaudeHistory, scanClaudeSessions, type ImportableClaudeSession, type ImportedTurn } from "./claude"
import { forkCodexRollout, readCodexHistory, scanCodexSessions, type ImportableCodexSession } from "./codex"
import { forkAntigravityConversation, scanAntigravitySessions, type ImportableAntigravitySession } from "./antigravity"
import { forkGrokSession, readGrokHistory, scanGrokSessions, type ImportableGrokSession } from "./grok"
import { forkOpencodeSession, scanOpencodeSessions, type ImportableOpencodeSession, type OpencodeRun } from "./opencode"
import { join } from "path"

export const IMPORTABLE_AGENTS = ["claude", "codex", "opencode", "antigravity", "grok"] as const
export type ImportableAgent = typeof IMPORTABLE_AGENTS[number]
export function isImportableAgent(v: unknown): v is ImportableAgent {
  return typeof v === "string" && (IMPORTABLE_AGENTS as readonly string[]).includes(v)
}

type Importable = ImportableClaudeSession | ImportableCodexSession | ImportableOpencodeSession | ImportableAntigravitySession | ImportableGrokSession

/** What a client sees of one importable conversation (never its file path). */
export type ImportableDto = {
  agent: ImportableAgent
  id: string
  cwd: string
  title: string
  firstPrompt: string
  gitBranch?: string
  updatedAt: number
  bytes: number
  entrypoint?: string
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
  /** Codex homes whose index (state_<n>.sqlite) lists threads (the user's own). */
  codexRoots(): string[]
  /** OpenCode's database(s): the user's own, which supermux's OpenCode sessions use as well. */
  opencodeDbs(): string[]
  /** The opencode CLI (export / import), run in a folder. */
  runOpencode: OpencodeRun
  /** agy's folders (`~/.gemini/antigravity-cli`), whose conversations supermux's agy sessions use as well. */
  antigravityRoots(): string[]
  /** The user's Grok home(s) (GROK_HOME, else ~/.grok). */
  grokRoots(): string[]
  /** Whether the folder is there (a conversation whose folder is gone is not offered). */
  folderExists(cwd: string): boolean
  /** The folder as a session's workdir (real path); throws when it no longer exists. */
  normalizeWorkdir(cwd: string): string
  /** Creates the session asleep, NOT yet announced to clients; [agentHome] is its agent's own home. */
  /** [model] / [effort]: what the conversation ran on, as the agent recorded it (mapped to supermux's ids there). */
  createAsleep(args: { workdir: string; name: string; agent: ImportableAgent; agentSessionId: string; model?: string; effort?: string; createdBy?: string }): Promise<{ id: string; name: string; agentHome: string }>
  /** Removes a session created for an import that then failed (never announced). */
  discard(sessionId: string): void
  /** Tells the clients about it (workspace + session_added), once its history is in. */
  announce(sessionId: string): void
  /** Writes history rows without live frames (the chat loads them when it is opened). */
  appendHistory(sessionId: string, entries: Message[]): void
  newId(agent: ImportableAgent): string
  now(): Date
}

const DAY = 24 * 60 * 60 * 1000
/** How close an OpenCode conversation's start must be to its supermux session's to be that session's. */
const CLAIM_WINDOW_MS = 5000
/** OpenCode's title for a conversation nobody named. */
const OPENCODE_PLACEHOLDER = /^New session - \d{4}-\d\d-\d\dT/

export class SessionImporter {
  private readonly claudeCache = new Map<string, any>()
  /** The last list's files, by agent and id: an import accepts only ids it offered (never a client's path). */
  private readonly offered = new Map<string, Importable>()

  constructor(private readonly deps: ImporterDeps) {}

  /** Conversation ids supermux already has, whatever the agent or the session's state (live, asleep, archived,
   *  deleted): every id any session ever had (session_agent_ids keeps the ones a new conversation replaced; an
   *  imported session's copy included), and every original it imported. */
  private known(): Set<string> {
    const ids = new Set<string>()
    for (const r of this.deps.db.query("SELECT agent_session_id AS id FROM sessions WHERE agent_session_id IS NOT NULL").all() as { id: string }[]) ids.add(r.id)
    for (const r of this.deps.db.query("SELECT agent_session_id AS id FROM session_agent_ids").all() as { id: string }[]) ids.add(r.id)
    for (const r of this.deps.db.query("SELECT source_id AS id FROM session_imports").all() as { id: string }[]) ids.add(r.id)
    return ids
  }

  /** OpenCode conversations supermux made before it kept every id (migration 057): in a supermux OpenCode session's
   *  folder, one made within a few seconds of that session's start, one titled with its name (supermux once named
   *  them so), or one still untitled (OpenCode's placeholder: made through its API, not typed into) made while that
   *  session was alive (a council member or a resume made a new one each time). Only conversations from before ids
   *  were kept: anything newer that supermux made is recorded already. Each match is recorded as that session's. */
  private claimOpencode(found: ImportableOpencodeSession[]): Set<string> {
    const claimed = new Set<string>()
    const kept = this.deps.db.query("SELECT applied_at FROM schema_version WHERE version = 57").get() as { applied_at: string } | null
    const before = kept ? Date.parse(kept.applied_at) : Infinity
    const byFolder = new Map<string, { id: string; name: string; created: number; ended: number }[]>()
    for (const r of this.deps.db.query("SELECT id, name, workdir, created_at, killed_at FROM sessions WHERE agent = 'opencode'").all() as { id: string; name: string; workdir: string; created_at: string; killed_at: string | null }[]) {
      const list = byFolder.get(r.workdir) ?? []
      list.push({ id: r.id, name: r.name, created: Date.parse(r.created_at), ended: r.killed_at ? Date.parse(r.killed_at) : Infinity })
      byFolder.set(r.workdir, list)
    }
    const record = this.deps.db.prepare("INSERT OR IGNORE INTO session_agent_ids (agent_session_id, session_id, agent, recorded_at, how) VALUES (?, ?, 'opencode', ?, 'backfill')")
    for (const c of found) {
      const sessions = byFolder.get(c.cwd)
      if (!sessions || !(c.createdAt < before)) continue
      const owner = sessions.find((s) => Math.abs(s.created - c.createdAt) <= CLAIM_WINDOW_MS)
        ?? sessions.find((s) => s.name === c.rawTitle)
        ?? (OPENCODE_PLACEHOLDER.test(c.rawTitle) ? sessions.find((s) => c.createdAt >= s.created && c.createdAt <= s.ended) : undefined)
      if (!owner) continue
      record.run(c.id, owner.id, this.deps.now().toISOString())
      claimed.add(c.id)
    }
    return claimed
  }

  /** The importable conversations, newest first; `days` = only those used in that many days (0 = all).
   *
   *  Ahmet (2026-11-30): the hiding rules are these three and nothing else.
   *  1. An id this supermux knows is never offered: any id any session ever had (any agent, any state, archived or
   *     deleted, the ones a newer conversation replaced too), an imported session's copy, and every original it
   *     imported; plus OpenCode conversations matched to a session from before it kept them (claimOpencode).
   *  2. A conversation whose folder no longer exists is not offered (its import could only fail).
   *  3. A program's run is not offered: Claude's entrypoint "sdk-…" (`claude -p`, the SDK), `codex exec` (and Codex's
   *     sub-agent threads), Grok's headless `grok -p` and its sub-agents.
   *  Everything else is offered, a conversation that doesn't say who had it included (no entrypoint, OpenCode,
   *  Antigravity, Codex's app-server). */
  list(agent: ImportableAgent, opts: { days?: number } = {}): ImportableDto[] {
    const known = this.known()
    const days = opts.days ?? 0
    // A folder's answer is asked once per list: many conversations share one.
    const gone = new Map<string, boolean>()
    const filter = {
      skip: (id: string) => known.has(id),
      hide: (cwd: string) => {
        let g = gone.get(cwd)
        if (g === undefined) gone.set(cwd, g = !this.deps.folderExists(cwd))
        return g
      },
      since: days > 0 ? this.deps.now().getTime() - days * DAY : undefined,
    }
    const found: Importable[] = agent === "claude"
      ? scanClaudeSessions({ roots: this.deps.claudeRoots(), cache: this.claudeCache, ...filter })
      : agent === "codex"
        ? scanCodexSessions({ roots: this.deps.codexRoots(), ...filter })
        : agent === "opencode"
          ? scanOpencodeSessions({ dbs: this.deps.opencodeDbs(), ...filter })
          : agent === "antigravity"
            ? scanAntigravitySessions({ roots: this.deps.antigravityRoots(), ...filter })
            : scanGrokSessions({ roots: this.deps.grokRoots(), ...filter })
    const live = agent === "claude" ? liveClaudeSessionIds(this.deps.claudeLiveDirs()) : new Set<string>()
    const claimed = agent === "opencode" ? this.claimOpencode(found as ImportableOpencodeSession[]) : new Set<string>()
    const theirs = found.filter((s) => !claimed.has(s.id) && !isProgramRun(s))
    for (const s of theirs) this.offered.set(`${agent}:${s.id}`, s)
    return theirs.map((s) => ({
      agent, id: s.id, cwd: s.cwd, title: s.title, firstPrompt: s.firstPrompt,
      ...(s.gitBranch ? { gitBranch: s.gitBranch } : {}), updatedAt: s.updatedAt, bytes: s.bytes,
      ...(s.entrypoint ? { entrypoint: s.entrypoint } : {}), live: live.has(s.id),
    }))
  }

  /** Imports each id the last list offered; one that fails says why and the rest go on. */
  async import(agent: ImportableAgent, ids: string[], createdBy?: string): Promise<ImportResult[]> {
    const results: ImportResult[] = []
    const known = this.known()
    for (const id of [...new Set(ids)]) {
      const item = this.offered.get(`${agent}:${id}`)
      if (!item) { results.push({ id, ok: false, error: "not offered: list the sessions again" }); continue }
      if (known.has(id)) { results.push({ id, ok: false, error: "already imported" }); continue }
      try {
        results.push({ id, ok: true, ...(await this.importOne(item, createdBy)) })
        known.add(id)
      } catch (err) {
        results.push({ id, ok: false, error: err instanceof Error ? err.message : String(err) })
      }
    }
    return results
  }

  private async importOne(item: Importable, createdBy?: string): Promise<{ sessionId: string; name: string }> {
    // The session's name (and its agent home's folder): the conversation's title, short.
    item = { ...item, title: sessionName(item.title) }
    let workdir: string
    try { workdir = this.deps.normalizeWorkdir(item.cwd) } catch { throw new Error(`its folder is gone: ${item.cwd}`) }
    let history: { turns: ImportedTurn[]; total: number }
    let created: { id: string; name: string; agentHome: string }
    if (item.agent === "claude") {
      // The copy goes where Claude looks for the folder supermux will run it in: under the user's own config, which
      // every account that shares history sees (accounts/homes.ts claudeLayout).
      const root = this.deps.claudeRoots()[0]
      if (!root) throw new Error("no Claude config folder")
      const copyId = this.deps.newId("claude")
      const copy = await forkClaudeTranscript(item.path, item.id, join(root, "projects", claudeProjectDirName(workdir)), copyId)
      const read = await readClaudeHistory(copy)
      history = read
      created = await this.deps.createAsleep({ workdir, name: item.title, agent: "claude", agentSessionId: copyId, ...ranOn(read), createdBy })
    } else if (item.agent === "opencode") {
      // OpenCode's store is the user's own database, shared with supermux's sessions: OpenCode makes the copy itself.
      const fork = await forkOpencodeSession(this.deps.runOpencode, item.id, workdir)
      history = fork.history
      created = await this.deps.createAsleep({ workdir, name: item.title, agent: "opencode", agentSessionId: fork.sessionId, ...ranOn(item), createdBy })
    } else if (item.agent === "antigravity") {
      // supermux's agy sessions read this same folder: the copy goes beside the original. Its steps are protobuf and
      // agy exports nothing, so the chat says the agent has the conversation instead of showing it.
      const root = this.deps.antigravityRoots()[0]
      if (!root) throw new Error("no Antigravity folder")
      const copyId = this.deps.newId("antigravity")
      forkAntigravityConversation(root, item.id, copyId)
      history = { turns: [{ role: "assistant", text: `_Imported from Antigravity: ${item.title}. The agent has the whole conversation; its messages aren't shown here._`, ts: new Date(item.updatedAt || this.deps.now().getTime()).toISOString() }], total: 1 }
      created = await this.deps.createAsleep({ workdir, name: item.title, agent: "antigravity", agentSessionId: copyId, createdBy })
    } else if (item.agent === "grok") {
      // Grok runs each session with a HOME of its own: the copy goes into that home's .grok.
      const copyId = this.deps.newId("grok")
      created = await this.deps.createAsleep({ workdir, name: item.title, agent: "grok", agentSessionId: copyId, ...ranOn(item), createdBy })
      try {
        const copy = forkGrokSession(item.path, item.id, join(created.agentHome, ".grok"), workdir, copyId)
        history = readGrokHistory(copy)
      } catch (err) {
        this.deps.discard(created.id)
        throw err
      }
    } else {
      // Codex runs each session with a CODEX_HOME of its own: the copy goes there, so its app-server finds it.
      const copyId = this.deps.newId("codex")
      created = await this.deps.createAsleep({ workdir, name: item.title, agent: "codex", agentSessionId: copyId, ...ranOn(item), createdBy })
      try {
        const copy = await forkCodexRollout(item.path, item.id, created.agentHome, copyId, this.deps.now())
        history = await readCodexHistory(copy)
      } catch (err) {
        this.deps.discard(created.id)
        throw err
      }
    }
    this.deps.db.run(
      "INSERT INTO session_imports (session_id, agent, source_id, source_path, imported_at, imported_by) VALUES (?, ?, ?, ?, ?, ?)",
      [created.id, item.agent, item.id, item.path, this.deps.now().toISOString(), createdBy ?? null],
    )
    this.deps.appendHistory(created.id, historyMessages(created.id, history.turns, history.total))
    this.deps.announce(created.id)
    return { sessionId: created.id, name: created.name }
  }
}

/** The model and effort a conversation recorded, only the ones it has. */
function ranOn(r: { model?: string; effort?: string }): { model?: string; effort?: string } {
  return { ...(r.model ? { model: r.model } : {}), ...(r.effort ? { effort: r.effort } : {}) }
}

/**
 * A model id an agent recorded, as supermux's catalog names it: the same id; for Claude, the alias whose name is
 * that model ("claude-opus-5-5" is "Opus 5.5", listed as `opus`); else the id as recorded (the agent still knows it).
 */
export function catalogModelId(agent: ImportableAgent, recorded: string | undefined, catalog: readonly { id: string; displayName?: string }[]): string | undefined {
  const raw = recorded?.trim()
  if (!raw) return undefined
  const norm = (id: string) => id.replace(/\[[^\]]*\]$/, "").trim().toLowerCase()
  const same = catalog.find((m) => norm(m.id) === norm(raw))
  if (same) return same.id
  if (agent === "claude") {
    // claude-<family>-<major>[-<minor>][-<yyyymmdd>] → "<Family> <major>[.<minor>]"
    const m = /^claude-([a-z]+)-(\d+)(?:-(\d{1,2}))?(?:-\d{8})?$/i.exec(norm(raw))
    if (m) {
      const name = `${m[1]} ${m[2]}${m[3] ? `.${m[3]}` : ""}`
      const byName = catalog.find((c) => c.displayName?.trim().toLowerCase() === name)
      if (byName) return byName.id
    }
  }
  return raw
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

/** A session name from a title: one line, at most [max] characters, cut at a word where it can be. */
export function sessionName(title: string, max = 60): string {
  const one = title.replace(/\s+/g, " ").trim().replace(/…$/, "")
  if (one.length <= max) return one || "Imported session"
  const cut = one.slice(0, max)
  const space = cut.lastIndexOf(" ")
  return `${(space > max / 2 ? cut.slice(0, space) : cut).replace(/[\s.,;:!?-]+$/, "")}…`
}

/** A program's run, as far as the conversation's own files say (rule 3); unknown counts as a person's. */
export function isProgramRun(s: Pick<Importable, "agent" | "entrypoint">): boolean {
  const e = s.entrypoint ?? ""
  switch (s.agent) {
    case "claude":
      // "sdk-cli" (`claude -p`), "sdk-ts", "sdk-py": the SDK. "cli", "claude-vscode", "claude-desktop" or none: offered.
      return e.startsWith("sdk")
    case "codex":
      // `source`: "exec" is `codex exec`; a JSON object is a sub-agent's thread. "cli", "vscode" (app-server): offered.
      return e === "exec" || e.trimStart().startsWith("{")
    case "grok":
      // session_kind: "headless" is `grok -p`; "subagent…" a sub-agent. "interactive", "tui" or none: offered.
      return e === "headless" || e.startsWith("subagent")
    default:
      return false
  }
}

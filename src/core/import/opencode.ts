// #169: OpenCode conversations already on this computer, brought into supermux.
//
// OpenCode keeps every session in one SQLite file, `$XDG_DATA_HOME/opencode/opencode.db` (often GBs), which supermux's
// own OpenCode sessions use too (only their config is private). So the fork goes through OpenCode itself:
// `opencode export <id>` gives the session as JSON, every session / message / part id in it is made new (they are
// global keys: importing the same ids would clash with the original), and `opencode import <file>`, run IN the
// conversation's folder (it stamps the session with its own cwd), adds the copy. Verified on opencode 1.18.34: the copy
// resumes with its memory (`opencode run -s <copy>`), the original keeps its messages.
import { Database } from "bun:sqlite"
import { randomBytes } from "crypto"
import { existsSync, mkdtempSync, rmSync, writeFileSync } from "fs"
import { tmpdir } from "os"
import { join } from "path"
import type { ImportedTurn } from "./claude"

export type ImportableOpencodeSession = {
  agent: "opencode"
  id: string
  cwd: string
  title: string
  firstPrompt: string
  gitBranch?: string
  updatedAt: number
  bytes: number
  entrypoint?: string
  /** The database it is in (never sent to a client). */
  path: string
  /** When OpenCode made it, and the title it gave it (placeholder included): what matches it to a supermux session. */
  createdAt: number
  rawTitle: string
  /** The model it ran on, as supermux names OpenCode models (`provider/model`); OpenCode has no effort setting. */
  model?: string
}

/** Runs the opencode CLI; stdout is what it printed. */
export type OpencodeRun = (args: string[], cwd: string) => Promise<{ code: number; stdout: string; stderr: string }>

const ID = /^ses_[0-9a-zA-Z]{20,}$/
const TITLE_MAX = 120
/** OpenCode's own placeholder for a session nobody named ("New session - 2026-11-24T22:21:22.494Z"). */
const DEFAULT_TITLE = /^(New session|Child session) - \d{4}-\d\d-\d\dT/

function shorten(text: string, max = TITLE_MAX): string {
  const one = text.replace(/\s+/g, " ").trim()
  return one.length > max ? `${one.slice(0, max - 1)}…` : one
}

/** `$XDG_DATA_HOME/opencode/opencode.db`, else under `~/.local/share` (OpenCode uses the XDG layout on every OS). */
export function opencodeDbPath(env: Record<string, string | undefined>, home: string): string {
  const data = env.XDG_DATA_HOME?.trim() || join(home, ".local", "share")
  return join(data, "opencode", "opencode.db")
}

/** OpenCode's session.model (`{"id":"grok-4.7","providerID":"opencode","variant":"low"}`) as supermux's model id. */
export function opencodeModel(raw: string | null): { model?: string } {
  try {
    const m = raw ? JSON.parse(raw) : undefined
    return typeof m?.id === "string" && m.id && typeof m?.providerID === "string" && m.providerID ? { model: `${m.providerID}/${m.id}` } : {}
  } catch { return {} }
}

/** The importable sessions of each database, newest first: top-level (not a sub-agent's child), not archived. */
export function scanOpencodeSessions(opts: { dbs: string[]; skip?: (id: string) => boolean; hide?: (cwd: string) => boolean; since?: number }): ImportableOpencodeSession[] {
  const out: ImportableOpencodeSession[] = []
  const seen = new Set<string>()
  for (const file of opts.dbs) {
    if (!existsSync(file)) continue
    let db: Database | undefined
    try {
      db = new Database(file, { readonly: true })
      const cols = new Set((db.query("PRAGMA table_info(session)").all() as { name: string }[]).map((c) => c.name))
      const rows = db.query(`SELECT id, directory, title, time_created, time_updated, ${cols.has("model") ? "model" : "NULL AS model"} FROM session WHERE parent_id IS NULL AND time_archived IS NULL ${opts.since ? "AND time_updated >= ?" : ""} ORDER BY time_updated DESC`)
        .all(...(opts.since ? [opts.since] : [])) as { id: string; directory: string; title: string | null; time_created: number; time_updated: number; model: string | null }[]
      // The first thing typed, for sessions OpenCode left with its placeholder title: one query for them all.
      const firstText = db.query(`SELECT p.data AS data FROM part p JOIN message m ON m.id = p.message_id
        WHERE p.session_id = ? AND json_extract(m.data, '$.role') = 'user' AND json_extract(p.data, '$.type') = 'text'
        ORDER BY p.time_created LIMIT 1`)
      for (const r of rows) {
        if (!ID.test(r.id) || seen.has(r.id) || opts.skip?.(r.id) || !r.directory || opts.hide?.(r.directory)) continue
        seen.add(r.id)
        let first = ""
        try {
          const got = firstText.get(r.id) as { data: string } | null
          const text = got ? JSON.parse(got.data)?.text : undefined
          if (typeof text === "string") first = shorten(text)
        } catch { /* a part it can't read */ }
        const named = r.title && !DEFAULT_TITLE.test(r.title) ? r.title : ""
        out.push({ agent: "opencode", id: r.id, cwd: r.directory, title: shorten(named || first || "Untitled conversation"), firstPrompt: first, updatedAt: r.time_updated, bytes: 0, path: file, createdAt: r.time_created, rawTitle: r.title ?? "", ...opencodeModel(r.model) })
      }
    } catch {
      continue
    } finally {
      db?.close()
    }
  }
  out.sort((a, b) => b.updatedAt - a.updatedAt)
  return out
}

const ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
function randomTail(n: number): string {
  const b = randomBytes(n)
  let s = ""
  for (let i = 0; i < n; i++) s += ALPHABET[b[i]! % ALPHABET.length]
  return s
}

/** The export with every session / message / part id made new (same prefix and time part, new random part). */
export function rewriteOpencodeExport(json: string): { json: string; sessionId: string } {
  const ids = [...new Set(json.match(/\b(?:ses|msg|prt)_[0-9a-zA-Z]{20,}\b/g) ?? [])].sort((a, b) => b.length - a.length)
  const map = new Map<string, string>()
  for (const id of ids) {
    const [prefix, rest] = [id.slice(0, 3), id.slice(4)]
    map.set(id, `${prefix}_${rest.slice(0, 12)}${randomTail(rest.length - 12)}`)
  }
  const out = ids.length ? json.replace(new RegExp(ids.map((i) => i.replace(/[^0-9a-zA-Z_]/g, "")).join("|"), "g"), (m) => map.get(m) ?? m) : json
  const sessionId = (JSON.parse(out) as { info?: { id?: string } }).info?.id
  if (!sessionId || !ID.test(sessionId)) throw new Error("the export names no session")
  return { json: out, sessionId }
}

/** The readable turns of an export: what the user typed, and the agent's text, one per answer. */
export function opencodeHistory(json: string, keep = 200): { turns: ImportedTurn[]; total: number } {
  const o = JSON.parse(json) as { messages?: Array<{ info?: { role?: string; time?: { created?: number } }; parts?: Array<{ type?: string; text?: string; synthetic?: boolean }> }> }
  const all: ImportedTurn[] = []
  for (const m of o.messages ?? []) {
    const role = m.info?.role
    if (role !== "user" && role !== "assistant") continue
    const text = (m.parts ?? []).filter((p) => p.type === "text" && typeof p.text === "string" && !p.synthetic).map((p) => p.text!).join("\n")
    if (!text.trim()) continue
    const ts = new Date(m.info?.time?.created ?? 0).toISOString()
    const last = all[all.length - 1]
    if (role === "assistant" && last?.role === "assistant") { last.text += `\n\n${text}`; last.ts = ts } else all.push({ role, text, ts })
  }
  const turns = all.length > keep + 1 ? [all[0]!, ...all.slice(-keep)] : all
  return { turns, total: all.length }
}

/** The fork: export → new ids → import in [cwd]. Answers the copy's id and its history. */
export async function forkOpencodeSession(run: OpencodeRun, id: string, cwd: string): Promise<{ sessionId: string; history: { turns: ImportedTurn[]; total: number } }> {
  if (!ID.test(id)) throw new Error("not an OpenCode session id")
  const exported = await run(["export", id], cwd)
  const start = exported.stdout.indexOf("{")
  if (exported.code !== 0 || start < 0) throw new Error(`opencode export failed: ${(exported.stderr || exported.stdout).trim().slice(0, 200)}`)
  const { json, sessionId } = rewriteOpencodeExport(exported.stdout.slice(start))
  const dir = mkdtempSync(join(tmpdir(), "mux-opencode-import-"))
  try {
    const file = join(dir, "session.json")
    writeFileSync(file, json) // in a folder only the user can open (mkdtemp)
    const imported = await run(["import", file], cwd)
    if (imported.code !== 0 || !imported.stdout.includes(sessionId)) throw new Error(`opencode import failed: ${(imported.stderr || imported.stdout).trim().slice(0, 200)}`)
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
  return { sessionId, history: opencodeHistory(json) }
}

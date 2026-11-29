// #169: Codex conversations already on this computer, brought into supermux.
//
// Codex keeps each thread as `<CODEX_HOME>/sessions/YYYY/MM/DD/rollout-<time>-<id>.jsonl` (first line session_meta)
// and indexes them in `<CODEX_HOME>/state_<n>.sqlite` (table threads: cwd, title, first_user_message, git_branch,
// updated_at_ms, archived, source, originator). An import never touches the original: the rollout is copied under a
// new id (every occurrence of the old id rewritten) into the supermux session's OWN CODEX_HOME, which is where its
// app-server looks. Verified on codex-cli 0.164: `codex exec resume <copy>` in a fresh CODEX_HOME holding only the
// copy remembers the conversation, and the original is left as it was.
import { Database } from "bun:sqlite"
import { createReadStream, createWriteStream, mkdirSync, readdirSync, renameSync, rmSync, statSync } from "fs"
import { once } from "events"
import { join } from "path"
import { createInterface } from "readline"
import { randomBytes } from "crypto"
import { files } from "@supermux/platform"
import type { ImportedTurn } from "./claude"

export type ImportableCodexSession = {
  agent: "codex"
  id: string
  cwd: string
  title: string
  firstPrompt: string
  gitBranch?: string
  updatedAt: number
  bytes: number
  /** cli / exec / vscode… (Codex's own `source`). */
  entrypoint?: string
  /** The model and effort it ran on, as the agent recorded them (its own ids; absent = not recorded). */
  model?: string
  effort?: string
  path: string
}

const ID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i
const TITLE_MAX = 120

function shorten(text: string, max = TITLE_MAX): string {
  const one = text.replace(/\s+/g, " ").trim()
  return one.length > max ? `${one.slice(0, max - 1)}…` : one
}

/** Text Codex puts on the user's side that the user never typed. */
function isInjected(text: string): boolean {
  const t = text.trimStart()
  return t.startsWith("<environment_context>") || t.startsWith("<user_instructions>") || t.startsWith("<INSTRUCTIONS>")
    || t.startsWith("# AGENTS.md") || t.startsWith("<turn_aborted>") || t.startsWith("<user_shell_command>")
}

/** The newest `state_<n>.sqlite` in a Codex home, if any. */
function stateDb(root: string): string | undefined {
  let names: string[]
  try { names = readdirSync(root) } catch { return undefined }
  const dbs = names.map((n) => /^state_(\d+)\.sqlite$/.exec(n)).filter((m): m is RegExpExecArray => !!m)
  dbs.sort((a, b) => Number(b[1]) - Number(a[1]))
  return dbs[0] ? join(root, dbs[0][0]) : undefined
}

type ThreadRow = { id: string; rollout_path: string; cwd: string; title: string | null; first_user_message: string | null; git_branch: string | null; updated_at_ms: number | null; updated_at: number | null; source: string | null; originator: string | null; model: string | null; reasoning_effort: string | null }

/** The importable threads of each Codex home, newest first, from its index (the rollouts it names must exist). */
export function scanCodexSessions(opts: {
  roots: string[]
  skip?: (id: string) => boolean
  hide?: (cwd: string) => boolean
  since?: number
}): ImportableCodexSession[] {
  const out: ImportableCodexSession[] = []
  const seen = new Set<string>()
  for (const root of opts.roots) {
    const file = stateDb(root)
    if (!file) continue
    let rows: ThreadRow[] = []
    let db: Database | undefined
    try {
      db = new Database(file, { readonly: true })
      const cols = new Set((db.query("PRAGMA table_info(threads)").all() as { name: string }[]).map((c) => c.name))
      const pick = (c: string) => (cols.has(c) ? c : `NULL AS ${c}`)
      rows = db.query(`SELECT id, rollout_path, cwd, ${pick("title")}, ${pick("first_user_message")}, ${pick("git_branch")}, ${pick("updated_at_ms")}, ${pick("updated_at")}, ${pick("source")}, ${pick("originator")}, ${pick("model")}, ${pick("reasoning_effort")} FROM threads WHERE ${cols.has("archived") ? "archived = 0" : "1"}`).all() as ThreadRow[]
    } catch {
      continue
    } finally {
      db?.close()
    }
    for (const r of rows) {
      if (!ID.test(r.id) || seen.has(r.id) || opts.skip?.(r.id) || !r.cwd || !r.rollout_path) continue
      if (opts.hide?.(r.cwd)) continue
      const updatedAt = r.updated_at_ms ?? (r.updated_at ? r.updated_at * 1000 : 0)
      if (opts.since && updatedAt < opts.since) continue
      let bytes: number
      try { bytes = statSync(r.rollout_path).size } catch { continue }
      seen.add(r.id)
      const first = r.first_user_message && !isInjected(r.first_user_message) ? shorten(r.first_user_message) : ""
      out.push({
        agent: "codex", id: r.id, cwd: r.cwd, title: shorten(r.title?.trim() || first || "Untitled conversation"), firstPrompt: first,
        ...(r.git_branch ? { gitBranch: r.git_branch } : {}), updatedAt, bytes, ...(r.source ? { entrypoint: r.source } : {}), path: r.rollout_path,
        ...(r.model ? { model: r.model } : {}), ...(r.reasoning_effort ? { effort: r.reasoning_effort } : {}),
      })
    }
  }
  out.sort((a, b) => b.updatedAt - a.updatedAt)
  return out
}

/** A UUIDv7 (time-ordered, as Codex mints its own thread ids). */
export function uuidv7(now = Date.now()): string {
  const b = randomBytes(16)
  const ts = BigInt(now)
  for (let i = 0; i < 6; i++) b[i] = Number((ts >> BigInt(8 * (5 - i))) & 0xffn)
  b[6] = (b[6]! & 0x0f) | 0x70
  b[8] = (b[8]! & 0x3f) | 0x80
  const h = b.toString("hex")
  return `${h.slice(0, 8)}-${h.slice(8, 12)}-${h.slice(12, 16)}-${h.slice(16, 20)}-${h.slice(20)}`
}

/** `rollout-2026-11-28T21-49-54` for [d], local time as Codex names its files. */
function rolloutStamp(d: Date): string {
  const p = (n: number) => String(n).padStart(2, "0")
  return `rollout-${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}T${p(d.getHours())}-${p(d.getMinutes())}-${p(d.getSeconds())}`
}

/**
 * The fork: [src] copied into `<codexHome>/sessions/YYYY/MM/DD/rollout-<now>-<newId>.jsonl` with every occurrence of
 * [oldId] (session_meta's id, session_id, thread_id…) made [newId]. Written to a temporary name and renamed.
 */
export async function forkCodexRollout(src: string, oldId: string, codexHome: string, newId: string, now = new Date()): Promise<string> {
  if (!ID.test(oldId) || !ID.test(newId)) throw new Error("not a Codex thread id")
  const p = (n: number) => String(n).padStart(2, "0")
  const dir = join(codexHome, "sessions", String(now.getFullYear()), p(now.getMonth() + 1), p(now.getDate()))
  mkdirSync(dir, { recursive: true })
  const dest = join(dir, `${rolloutStamp(now)}-${newId}.jsonl`)
  const tmp = `${dest}.importing`
  const out = createWriteStream(tmp)
  const lines = createInterface({ input: createReadStream(src), crlfDelay: Infinity })
  try {
    for await (const line of lines) {
      if (!out.write(`${line.includes(oldId) ? line.split(oldId).join(newId) : line}\n`)) await once(out, "drain")
    }
    out.end()
    await once(out, "finish")
  } catch (err) {
    out.destroy()
    rmSync(tmp, { force: true })
    throw err
  }
  files.makePrivate(tmp)
  renameSync(tmp, dest)
  return dest
}

/** What the user typed and Codex's replies (one per answer), first turn and the last [keep], oldest first. */
export async function readCodexHistory(path: string, keep = 200): Promise<{ turns: ImportedTurn[]; total: number }> {
  let first: ImportedTurn | undefined
  const ring: ImportedTurn[] = []
  let total = 0
  let open: ImportedTurn | undefined
  const push = (t: ImportedTurn) => {
    total++
    if (!first) { first = t; return }
    ring.push(t)
    if (ring.length > keep) ring.shift()
  }
  const flush = () => { if (open) { push(open); open = undefined } }
  const lines = createInterface({ input: createReadStream(path), crlfDelay: Infinity })
  for await (const line of lines) {
    if (!line.includes('"response_item"') || !line.includes('"message"')) continue
    let rec: any
    try { rec = JSON.parse(line) } catch { continue }
    const p = rec?.payload
    if (rec?.type !== "response_item" || p?.type !== "message" || !Array.isArray(p.content)) continue
    const ts = typeof rec.timestamp === "string" ? rec.timestamp : new Date(0).toISOString()
    if (p.role === "user") {
      const text = p.content.filter((b: any) => b?.type === "input_text" && typeof b.text === "string").map((b: any) => b.text).join("\n")
      if (!text.trim() || isInjected(text)) continue
      flush()
      push({ role: "user", text, ts })
    } else if (p.role === "assistant") {
      const text = p.content.filter((b: any) => b?.type === "output_text" && typeof b.text === "string").map((b: any) => b.text).join("\n")
      if (!text.trim()) continue
      if (open) { open.text += `\n\n${text}`; open.ts = ts } else open = { role: "assistant", text, ts }
    }
  }
  flush()
  return { turns: first ? [first, ...ring] : [], total }
}


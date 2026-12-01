// #169: Grok CLI conversations already on this computer, brought into supermux.
//
// Grok keeps each session as a folder, `<grok home>/sessions/<the cwd, URI-encoded>/<id>/` (summary.json,
// chat_history.jsonl, updates.jsonl, events.jsonl…). supermux runs each Grok session with a HOME of its own, so its
// store is `<agent_home>/.grok`: the copy goes there, every occurrence of the old id replaced in every file (lock files
// left behind) and summary.json's grok_home made the new home. Verified on grok 1.0.46: ACP session/load of such a
// copy answers with the conversation's history; an id that isn't there fails ("Path not found").
import { existsSync, mkdirSync, readdirSync, readFileSync, renameSync, rmSync, statSync, writeFileSync } from "fs"
import { join } from "path"
import type { ImportedTurn } from "./claude"

export type ImportableGrokSession = {
  agent: "grok"
  id: string
  cwd: string
  title: string
  firstPrompt: string
  gitBranch?: string
  updatedAt: number
  bytes: number
  /** interactive / headless (Grok's session_kind). */
  entrypoint?: string
  /** The session's folder (never sent to a client). */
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

/** The user's Grok home: GROK_HOME, else `~/.grok`. */
export function grokRoot(env: Record<string, string | undefined>, home: string): string {
  return env.GROK_HOME?.trim() || join(home, ".grok")
}

/** What the user typed in a chat_history record (not a synthetic one Grok adds itself). */
function userText(rec: any): string | undefined {
  if (rec?.type !== "user" || rec.synthetic_reason) return undefined
  const c = rec.content
  const text = typeof c === "string" ? c : Array.isArray(c) ? c.filter((b: any) => b?.type === "text" && typeof b.text === "string").map((b: any) => b.text).join("\n") : ""
  return text.trim() ? text : undefined
}

/** The first thing typed, from the head of chat_history.jsonl. */
function firstPrompt(dir: string): string {
  try {
    const head = readFileSync(join(dir, "chat_history.jsonl"), "utf8").slice(0, 256 * 1024).split("\n")
    for (const line of head) {
      try { const t = userText(JSON.parse(line)); if (t) return shorten(t) } catch { /* cut line */ }
    }
  } catch { /* no history */ }
  return ""
}

function folderBytes(dir: string): number {
  let n = 0
  for (const f of readdirSync(dir)) { try { n += statSync(join(dir, f)).size } catch { /* gone */ } }
  return n
}

/** The importable sessions of each Grok home, newest first: a summary.json with its id and folder. */
export function scanGrokSessions(opts: { roots: string[]; skip?: (id: string) => boolean; hide?: (cwd: string) => boolean; since?: number }): ImportableGrokSession[] {
  const out: ImportableGrokSession[] = []
  const seen = new Set<string>()
  for (const root of opts.roots) {
    const sessions = join(root, "sessions")
    let cwds: string[]
    try { cwds = readdirSync(sessions) } catch { continue }
    for (const enc of cwds) {
      let ids: string[]
      try { ids = readdirSync(join(sessions, enc)) } catch { continue }
      for (const id of ids) {
        if (!ID.test(id) || seen.has(id) || opts.skip?.(id)) continue
        const dir = join(sessions, enc, id)
        let s: any
        try { s = JSON.parse(readFileSync(join(dir, "summary.json"), "utf8")) } catch { continue }
        const cwd = typeof s?.info?.cwd === "string" ? s.info.cwd : undefined
        // A sub-agent's session belongs to its parent's conversation.
        if (!cwd || s.info.id !== id || String(s.session_kind ?? "").startsWith("subagent") || opts.hide?.(cwd)) continue
        const updatedAt = Date.parse(s.last_active_at ?? s.updated_at ?? "") || 0
        if (opts.since && updatedAt < opts.since) continue
        seen.add(id)
        const first = firstPrompt(dir)
        const named = [s.generated_title, s.session_summary].find((t) => typeof t === "string" && t.trim()) as string | undefined
        out.push({
          agent: "grok", id, cwd, title: shorten(named || first || "Untitled conversation"), firstPrompt: first, updatedAt,
          bytes: folderBytes(dir), ...(typeof s.session_kind === "string" ? { entrypoint: s.session_kind } : {}), path: dir,
          ...(typeof s.current_model_id === "string" && s.current_model_id ? { model: s.current_model_id } : {}),
          ...(typeof s.reasoning_effort === "string" && s.reasoning_effort ? { effort: s.reasoning_effort } : {}),
        })
      }
    }
  }
  out.sort((a, b) => b.updatedAt - a.updatedAt)
  return out
}

/**
 * The fork: [src]'s files copied into `<grokHome>/sessions/<cwd, URI-encoded>/<newId>/`, every occurrence of [oldId]
 * replaced and summary.json's grok_home set to [grokHome]. Lock files stay behind. Built under a temporary name, then
 * renamed into place.
 */
export function forkGrokSession(src: string, oldId: string, grokHome: string, cwd: string, newId: string): string {
  if (!ID.test(oldId) || !ID.test(newId)) throw new Error("not a Grok session id")
  const parent = join(grokHome, "sessions", encodeURIComponent(cwd))
  mkdirSync(parent, { recursive: true })
  const dest = join(parent, newId)
  const tmp = `${dest}.importing`
  rmSync(tmp, { recursive: true, force: true })
  mkdirSync(tmp)
  try {
    for (const name of readdirSync(src)) {
      if (name.endsWith(".lock")) continue
      const from = join(src, name)
      if (!statSync(from).isFile()) continue
      let text = readFileSync(from, "utf8")
      if (text.includes(oldId)) text = text.split(oldId).join(newId)
      if (name === "summary.json") {
        const s = JSON.parse(text)
        s.grok_home = grokHome
        text = JSON.stringify(s, null, 2)
      }
      writeFileSync(join(tmp, name), text)
    }
    renameSync(tmp, dest)
  } catch (err) {
    rmSync(tmp, { recursive: true, force: true })
    throw err
  }
  return dest
}

/** What the user typed and Grok's replies (one per answer), the first turn and the last [keep]. */
export function readGrokHistory(dir: string, keep = 200): { turns: ImportedTurn[]; total: number } {
  let ts = new Date(0).toISOString()
  try { const s = JSON.parse(readFileSync(join(dir, "summary.json"), "utf8")); ts = new Date(Date.parse(s.created_at) || 0).toISOString() } catch { /* */ }
  const all: ImportedTurn[] = []
  if (!existsSync(join(dir, "chat_history.jsonl"))) return { turns: [], total: 0 }
  for (const line of readFileSync(join(dir, "chat_history.jsonl"), "utf8").split("\n")) {
    if (!line.trim()) continue
    let rec: any
    try { rec = JSON.parse(line) } catch { continue }
    const u = userText(rec)
    if (u) { all.push({ role: "user", text: u, ts }); continue }
    if (rec?.type === "assistant" && typeof rec.content === "string" && rec.content.trim()) {
      const last = all[all.length - 1]
      if (last?.role === "assistant") last.text += `\n\n${rec.content}`
      else all.push({ role: "assistant", text: rec.content, ts })
    }
  }
  const turns = all.length > keep + 1 ? [all[0]!, ...all.slice(-keep)] : all
  return { turns, total: all.length }
}

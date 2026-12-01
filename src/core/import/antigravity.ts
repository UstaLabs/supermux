// #169: Antigravity (agy) conversations already on this computer, brought into supermux.
//
// agy keeps each conversation as `~/.gemini/antigravity-cli/conversations/<id>.db` (SQLite; its steps are protobuf
// blobs) with a `brain/<id>/` folder, and lists them in `conversation_summaries.db`. supermux's own agy sessions read
// and write that same folder (their shadow HOME links it), so the copy goes right beside the original: the database
// copied with SQLite's own VACUUM INTO (a live conversation's WAL included), every occurrence of the old id replaced by
// the new one (same length, so the protobuf stays valid), and the brain folder copied. Verified on agy 2026.11.22: the
// copy resumes with its memory (`agy --conversation <copy> -p …`). agy has no export and its steps are protobuf, so
// the chat gets no per-message history, only a line saying the agent has all of it.
import { Database } from "bun:sqlite"
import { cpSync, existsSync, mkdtempSync, readFileSync, renameSync, rmSync, statSync, writeFileSync } from "fs"
import { tmpdir } from "os"
import { join } from "path"
import { fileURLToPath } from "url"
import { files } from "@supermux/platform"

export type ImportableAntigravitySession = {
  agent: "antigravity"
  id: string
  cwd: string
  title: string
  firstPrompt: string
  gitBranch?: string
  updatedAt: number
  bytes: number
  entrypoint?: string
  /** The conversation's database (never sent to a client). */
  path: string
}

const ID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i
const TITLE_MAX = 120

function shorten(text: string, max = TITLE_MAX): string {
  const one = text.replace(/\s+/g, " ").trim()
  return one.length > max ? `${one.slice(0, max - 1)}…` : one
}

/** agy's own folder under a HOME. */
export function antigravityRoot(home: string): string {
  return join(home, ".gemini", "antigravity-cli")
}

/** The folder a conversation was had in: the first file:// workspace it names. */
function workspaceFolder(uris: string): string | undefined {
  try {
    const list = JSON.parse(uris) as unknown
    const first = Array.isArray(list) ? list.find((u): u is string => typeof u === "string" && u.startsWith("file://")) : undefined
    return first ? fileURLToPath(first) : undefined
  } catch {
    return undefined
  }
}

/** The importable conversations of each agy folder, newest first: top-level ones whose database is there. */
export function scanAntigravitySessions(opts: { roots: string[]; skip?: (id: string) => boolean; hide?: (cwd: string) => boolean; since?: number }): ImportableAntigravitySession[] {
  const out: ImportableAntigravitySession[] = []
  const seen = new Set<string>()
  for (const root of opts.roots) {
    const index = join(root, "conversation_summaries.db")
    if (!existsSync(index)) continue
    let db: Database | undefined
    try {
      db = new Database(index, { readonly: true })
      const rows = db.query(`SELECT conversation_id AS id, title, preview, last_modified_time AS modified, workspace_uris AS uris
        FROM conversation_summaries WHERE parent_conversation_id = '' AND nesting_depth = 0`).all() as { id: string; title: string; preview: string; modified: string | number; uris: string }[]
      for (const r of rows) {
        if (!ID.test(r.id) || seen.has(r.id) || opts.skip?.(r.id)) continue
        const cwd = workspaceFolder(r.uris)
        if (!cwd || opts.hide?.(cwd)) continue
        const updatedAt = typeof r.modified === "number" ? r.modified : Date.parse(r.modified)
        if (opts.since && !(updatedAt >= opts.since)) continue
        const path = join(root, "conversations", `${r.id}.db`)
        let bytes: number
        try { bytes = statSync(path).size } catch { continue }
        seen.add(r.id)
        const preview = r.preview ? shorten(r.preview) : ""
        out.push({ agent: "antigravity", id: r.id, cwd, title: shorten(r.title?.trim() || preview || "Untitled conversation"), firstPrompt: preview, updatedAt: Number.isFinite(updatedAt) ? updatedAt : 0, bytes, path })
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

/**
 * The fork, beside the original in [root]: `conversations/<newId>.db` (VACUUM INTO, then every occurrence of the old
 * id replaced, then renamed into place) and `brain/<newId>/`.
 */
export function forkAntigravityConversation(root: string, oldId: string, newId: string): string {
  if (!ID.test(oldId) || !ID.test(newId)) throw new Error("not an Antigravity conversation id")
  const src = join(root, "conversations", `${oldId}.db`)
  const dest = join(root, "conversations", `${newId}.db`)
  const work = mkdtempSync(join(tmpdir(), "mux-agy-import-"))
  try {
    const snapshot = join(work, "copy.db")
    const db = new Database(src, { readonly: true })
    try { db.run(`VACUUM INTO '${snapshot.replace(/'/g, "''")}'`) } finally { db.close() }
    const bytes = readFileSync(snapshot)
    const from = Buffer.from(oldId), to = Buffer.from(newId)
    let at = bytes.indexOf(from)
    while (at >= 0) { to.copy(bytes, at); at = bytes.indexOf(from, at + from.length) }
    const tmp = `${dest}.importing`
    writeFileSync(tmp, bytes)
    files.makePrivate(tmp)
    renameSync(tmp, dest)
  } finally {
    rmSync(work, { recursive: true, force: true })
  }
  const brain = join(root, "brain", oldId)
  if (existsSync(brain)) cpSync(brain, join(root, "brain", newId), { recursive: true, errorOnExist: false })
  return dest
}

// #169: Claude Code conversations already on this computer, brought into supermux.
//
// Claude keeps each conversation as `<config>/projects/<cwd made safe>/<uuid>.jsonl`, one JSON record per line
// (user / assistant turns, plus metadata records: custom-title, ai-title, last-prompt, session-owner…), with a
// `<uuid>/` folder beside it for sub-agents and saved tool output. An import never touches that file: it copies it
// under a new id (every `"sessionId":"<old>"` rewritten, the rest byte for byte) and supermux resumes the copy, so
// the terminal can go on with the original. Verified on Claude Code 2.1.328: `--resume <copy>` remembers the
// conversation, and the original is left as it was.
import { closeSync, cpSync, createReadStream, createWriteStream, existsSync, mkdirSync, openSync, readdirSync, readFileSync, readSync, renameSync, rmSync, statSync } from "fs"
import { once } from "events"
import { files } from "@supermux/platform"
import { join } from "path"
import { createInterface } from "readline"

/** One conversation the user can import, as the list shows it. */
export type ImportableClaudeSession = {
  agent: "claude"
  /** Claude's own id for it (the transcript's file name). */
  id: string
  /** The folder it was had in, as Claude recorded it. */
  cwd: string
  /** Its name: the one the user gave it, else Claude's, else the first thing the user asked (shortened). */
  title: string
  /** The first thing the user asked, shortened; empty when none was found in the file's head. */
  firstPrompt: string
  gitBranch?: string
  /** When it was last written (the file's mtime), ms since the epoch. */
  updatedAt: number
  bytes: number
  /** "cli" = the user's own terminal; "sdk-cli" etc. = a program drove it. */
  entrypoint?: string
  /** Claude's account uuid that wrote it (session-owner), when recorded. */
  accountUuid?: string
  /** The transcript file. Never sent to a client. */
  path: string
}

const HEAD_BYTES = 64 * 1024
const TAIL_BYTES = 128 * 1024
const TITLE_MAX = 120

/** Reads `[start, start+length)` of a file, or less at its end. */
function readRange(path: string, start: number, length: number): string {
  const fd = openSync(path, "r")
  try {
    const buf = Buffer.alloc(length)
    const n = readSync(fd, buf, 0, length, start)
    return buf.subarray(0, n).toString("utf8")
  } finally {
    closeSync(fd)
  }
}

/** The whole JSON records in a chunk of a JSONL file: a cut first or last line is dropped. */
function records(chunk: string, cutStart: boolean, cutEnd: boolean): any[] {
  const lines = chunk.split("\n")
  if (cutStart) lines.shift()
  if (cutEnd) lines.pop()
  const out: any[] = []
  for (const line of lines) {
    if (!line.trim()) continue
    try { out.push(JSON.parse(line)) } catch { /* a line that isn't whole */ }
  }
  return out
}

/** Text Claude injects on the user's side that the user never typed. */
function isInjected(text: string): boolean {
  const t = text.trimStart()
  return t.startsWith("<command-") || t.startsWith("<local-command") || t.startsWith("<system-reminder>")
    || t.startsWith("Caveat: The messages below") || t.startsWith("[Request interrupted")
}

/** What the user typed in a `user` record, or undefined for a tool result / injected text / a sub-agent's turn. */
export function userText(rec: any): string | undefined {
  if (rec?.type !== "user" || rec.isSidechain || rec.isMeta) return undefined
  const content = rec.message?.content
  let text: string | undefined
  if (typeof content === "string") text = content
  else if (Array.isArray(content)) {
    if (content.some((b: any) => b?.type === "tool_result")) return undefined
    text = content.filter((b: any) => b?.type === "text" && typeof b.text === "string").map((b: any) => b.text).join("\n")
  }
  if (!text || !text.trim() || isInjected(text)) return undefined
  return text
}

/** The text blocks of an `assistant` record (a turn is written one block per record). */
export function assistantText(rec: any): string | undefined {
  if (rec?.type !== "assistant" || rec.isSidechain) return undefined
  const content = rec.message?.content
  if (!Array.isArray(content)) return typeof content === "string" && content.trim() ? content : undefined
  const text = content.filter((b: any) => b?.type === "text" && typeof b.text === "string").map((b: any) => b.text).join("\n")
  return text.trim() ? text : undefined
}

function shorten(text: string, max = TITLE_MAX): string {
  const one = text.replace(/\s+/g, " ").trim()
  return one.length > max ? `${one.slice(0, max - 1)}…` : one
}

/** What the list needs from one transcript, read from its head and tail only (a transcript can be hundreds of MB). */
export function describeClaudeTranscript(path: string, id: string): Omit<ImportableClaudeSession, "updatedAt" | "bytes"> & { sidechain: boolean } | undefined {
  const size = statSync(path).size
  if (size === 0) return undefined
  const headLen = Math.min(size, HEAD_BYTES)
  const head = records(readRange(path, 0, headLen), false, headLen < size)
  const tailStart = Math.max(headLen, size - TAIL_BYTES)
  const tail = tailStart < size ? records(readRange(path, tailStart, size - tailStart), true, false) : []
  let cwd: string | undefined, gitBranch: string | undefined, entrypoint: string | undefined, accountUuid: string | undefined
  let firstPrompt: string | undefined, sidechain = false
  for (const rec of head) {
    if (!cwd && typeof rec?.cwd === "string") { cwd = rec.cwd; sidechain = rec.isSidechain === true }
    if (!entrypoint && typeof rec?.entrypoint === "string") entrypoint = rec.entrypoint
    if (!gitBranch && typeof rec?.gitBranch === "string" && rec.gitBranch) gitBranch = rec.gitBranch
    if (!accountUuid && rec?.type === "session-owner" && typeof rec.accountUuid === "string") accountUuid = rec.accountUuid
    if (firstPrompt === undefined) firstPrompt = userText(rec)
  }
  // The newest of each kind of name wins: they are appended as they change.
  let customTitle: string | undefined, aiTitle: string | undefined, lastPrompt: string | undefined
  for (const rec of [...head, ...tail]) {
    if (rec?.type === "custom-title" && typeof rec.customTitle === "string") customTitle = rec.customTitle
    else if (rec?.type === "ai-title" && typeof rec.aiTitle === "string") aiTitle = rec.aiTitle
    else if (rec?.type === "summary" && typeof rec.summary === "string") aiTitle = aiTitle ?? rec.summary
    else if (rec?.type === "last-prompt" && typeof rec.lastPrompt === "string") lastPrompt = rec.lastPrompt
    if (!cwd && typeof rec?.cwd === "string") cwd = rec.cwd
  }
  // The branch it was last on.
  for (const rec of tail.length ? tail : head) if (typeof rec?.gitBranch === "string" && rec.gitBranch) gitBranch = rec.gitBranch
  if (!cwd) return undefined
  const first = firstPrompt ? shorten(firstPrompt) : ""
  const title = shorten(customTitle || aiTitle || first || (lastPrompt && !isInjected(lastPrompt) ? lastPrompt : "") || "Untitled conversation")
  return { agent: "claude", id, cwd, title, firstPrompt: first, gitBranch, entrypoint, accountUuid, path, sidechain }
}

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i

type CacheEntry = { size: number; mtimeMs: number; value: ReturnType<typeof describeClaudeTranscript> }

/**
 * Lists the conversations under each `<root>/projects` (deduplicated by file), newest first. Skips what `skip`
 * says (ids supermux already runs or imported), sub-agent transcripts, files older than `since`, and folders `hide`
 * names (supermux's own). The cache keeps a file's reading while its size and mtime stay the same.
 */
export function scanClaudeSessions(opts: {
  roots: string[]
  skip?: (id: string) => boolean
  hide?: (cwd: string) => boolean
  since?: number
  cache?: Map<string, CacheEntry>
  limit?: number
}): ImportableClaudeSession[] {
  const out: ImportableClaudeSession[] = []
  const seen = new Set<string>()
  const cache = opts.cache
  for (const root of opts.roots) {
    const projects = join(root, "projects")
    let dirs: string[]
    try { dirs = readdirSync(projects) } catch { continue }
    for (const dir of dirs) {
      let files: string[]
      try { files = readdirSync(join(projects, dir)) } catch { continue }
      for (const file of files) {
        if (!file.endsWith(".jsonl")) continue
        const id = file.slice(0, -".jsonl".length)
        if (!UUID.test(id) || seen.has(id) || opts.skip?.(id)) continue
        const path = join(projects, dir, file)
        let st
        try { st = statSync(path) } catch { continue }
        if (!st.isFile() || (opts.since && st.mtimeMs < opts.since)) continue
        seen.add(id)
        let value: CacheEntry["value"]
        const hit = cache?.get(path)
        if (hit && hit.size === st.size && hit.mtimeMs === st.mtimeMs) value = hit.value
        else {
          try { value = describeClaudeTranscript(path, id) } catch { value = undefined }
          cache?.set(path, { size: st.size, mtimeMs: st.mtimeMs, value })
        }
        if (!value || value.sidechain || opts.hide?.(value.cwd)) continue
        const { sidechain: _s, ...rest } = value
        out.push({ ...rest, updatedAt: Math.round(st.mtimeMs), bytes: st.size })
      }
    }
  }
  out.sort((a, b) => b.updatedAt - a.updatedAt)
  return opts.limit ? out.slice(0, opts.limit) : out
}

/**
 * The fork: `src` copied to `<destDir>/<newId>.jsonl` with every `"sessionId":"<oldId>"` made the new id (the only
 * place a transcript names itself), and its `<oldId>/` folder (sub-agents, saved tool output) copied beside it.
 * Written to a temporary name and renamed, so a half copy is never resumable.
 */
export async function forkClaudeTranscript(src: string, oldId: string, destDir: string, newId: string): Promise<string> {
  if (!UUID.test(oldId) || !UUID.test(newId)) throw new Error("not a Claude session id")
  mkdirSync(destDir, { recursive: true })
  const dest = join(destDir, `${newId}.jsonl`)
  const tmp = `${dest}.importing`
  const from = `"sessionId":"${oldId}"`, to = `"sessionId":"${newId}"`
  const out = createWriteStream(tmp)
  const lines = createInterface({ input: createReadStream(src), crlfDelay: Infinity })
  try {
    for await (const line of lines) {
      if (!out.write(`${line.includes(from) ? line.split(from).join(to) : line}\n`)) await once(out, "drain")
    }
    out.end()
    await once(out, "finish")
  } catch (err) {
    out.destroy()
    rmSync(tmp, { force: true })
    throw err
  }
  const side = join(src, "..", oldId)
  if (existsSync(side)) cpSync(side, join(destDir, newId), { recursive: true, errorOnExist: false })
  // A conversation holds what the user did; only they may read it, as Claude keeps its own.
  files.makePrivate(tmp)
  renameSync(tmp, dest)
  return dest
}

/** One line of an imported conversation as the chat shows it. */
export type ImportedTurn = { role: "user" | "assistant"; text: string; ts: string }

/**
 * The conversation's readable turns (what the user typed, and Claude's text replies, one per answer), for the chat:
 * the first turn and the last `keep`, oldest first. Streams the file, so a very large transcript costs time, not
 * memory. Tool calls and thinking are left out; the agent itself still has all of it. Also the model it last answered
 * with (the last main-thread reply's `message.model`) and the effort that model was asked at (Claude Code's
 * `api-request` records, `params.output_config.effort`), when the file says.
 */
export async function readClaudeHistory(path: string, keep = 200): Promise<{ turns: ImportedTurn[]; total: number; model?: string; effort?: string }> {
  let model: string | undefined
  const effortOf = new Map<string, string>()
  let first: ImportedTurn | undefined
  const ring: ImportedTurn[] = []
  let total = 0
  let open: { turn: ImportedTurn } | undefined
  const push = (turn: ImportedTurn) => {
    total++
    if (!first) { first = turn; return }
    ring.push(turn)
    if (ring.length > keep) ring.shift()
  }
  const flush = () => { if (open) { push(open.turn); open = undefined } }
  const lines = createInterface({ input: createReadStream(path), crlfDelay: Infinity })
  for await (const line of lines) {
    if (line.includes('"type":"api-request"')) {
      try {
        const p = JSON.parse(line)?.params
        const effort = p?.output_config?.effort ?? p?.effort
        if (typeof p?.model === "string" && typeof effort === "string" && effort) effortOf.set(p.model, effort)
      } catch { /* a record it can't read */ }
      continue
    }
    if (!line.includes('"type":"user"') && !line.includes('"type":"assistant"')) continue
    let rec: any
    try { rec = JSON.parse(line) } catch { continue }
    if (rec?.type === "assistant" && !rec.isSidechain && typeof rec.message?.model === "string" && /^claude-/.test(rec.message.model)) model = rec.message.model
    const ts = typeof rec.timestamp === "string" ? rec.timestamp : new Date(0).toISOString()
    const u = userText(rec)
    if (u !== undefined) { flush(); push({ role: "user", text: u, ts }); continue }
    const a = assistantText(rec)
    if (a === undefined) continue
    // One answer can span several records (one per block), and several API messages between tool calls: the
    // texts up to the next thing the user typed are one reply, as the terminal shows them.
    if (open) { open.turn.text += `\n\n${a}`; open.turn.ts = ts }
    else open = { turn: { role: "assistant", text: a, ts } }
  }
  flush()
  const effort = model ? effortOf.get(model) : undefined
  return { turns: first ? [first, ...ring] : [], total, ...(model ? { model } : {}), ...(effort ? { effort } : {}) }
}

/** Running Claude processes' conversations, from each config folder's `sessions/<pid>.json`. */
export function liveClaudeSessionIds(configDirs: string[], alive: (pid: number) => boolean = pidAlive): Set<string> {
  const ids = new Set<string>()
  for (const dir of configDirs) {
    let files: string[]
    try { files = readdirSync(join(dir, "sessions")) } catch { continue }
    for (const f of files) {
      if (!f.endsWith(".json")) continue
      try {
        const o = JSON.parse(readFileSync(join(dir, "sessions", f), "utf8"))
        if (typeof o?.sessionId === "string" && typeof o.pid === "number" && alive(o.pid)) ids.add(o.sessionId)
      } catch { /* a file being written */ }
    }
  }
  return ids
}

function pidAlive(pid: number): boolean {
  try { process.kill(pid, 0); return true } catch (err: any) { return err?.code === "EPERM" }
}

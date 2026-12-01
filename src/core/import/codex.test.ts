import { describe, expect, test } from "bun:test"
import { Database } from "bun:sqlite"
import { mkdtempSync, mkdirSync, readFileSync, readdirSync, writeFileSync } from "fs"
import { tmpdir } from "os"
import { join } from "path"
import { forkCodexRollout, readCodexHistory, scanCodexSessions, uuidv7 } from "./codex"

const A = "01a2237e-1334-7220-ab69-647ca8e056d7"
const B = "01a2237e-2222-7220-ab69-647ca8e05600"
const C = "01a2237e-3333-7220-ab69-647ca8e05600"
const NEW = "01a2238a-0000-7000-8000-000000000169"

const line = (o: object) => JSON.stringify(o)
function rollout(id: string, cwd: string): string {
  return [
    line({ timestamp: "2026-11-28T18:49:56.132Z", type: "session_meta", payload: { id, session_id: id, cwd } }),
    line({ timestamp: "2026-11-28T18:49:56.200Z", type: "response_item", payload: { type: "message", role: "developer", content: [{ type: "input_text", text: "rules" }] } }),
    line({ timestamp: "2026-11-28T18:49:56.300Z", type: "response_item", payload: { type: "message", role: "user", content: [{ type: "input_text", text: "<environment_context>\n<cwd>/x</cwd>" }] } }),
    line({ timestamp: "2026-11-28T18:49:57.000Z", type: "response_item", payload: { type: "message", role: "user", content: [{ type: "input_text", text: "Speed up the dataloader" }] } }),
    line({ timestamp: "2026-11-28T18:49:58.000Z", type: "response_item", payload: { type: "reasoning", summary: [] } }),
    line({ timestamp: "2026-11-28T18:49:59.000Z", type: "response_item", payload: { type: "message", role: "assistant", content: [{ type: "output_text", text: "Profiling first." }] } }),
    line({ timestamp: "2026-11-28T18:50:00.000Z", type: "event_msg", payload: { type: "token_count", thread_id: id } }),
    line({ timestamp: "2026-11-28T18:50:01.000Z", type: "response_item", payload: { type: "message", role: "assistant", content: [{ type: "output_text", text: "Done: 3x faster." }] } }),
  ].join("\n") + "\n"
}

function home() {
  const root = mkdtempSync(join(tmpdir(), "imp-codex-"))
  const day = join(root, "sessions", "2026", "11", "28")
  mkdirSync(day, { recursive: true })
  const db = new Database(join(root, "state_5.sqlite"))
  db.run("CREATE TABLE threads (id TEXT PRIMARY KEY, rollout_path TEXT, cwd TEXT, title TEXT, first_user_message TEXT, git_branch TEXT, updated_at_ms INTEGER, updated_at INTEGER, archived INTEGER, source TEXT, originator TEXT)")
  const add = (id: string, o: { cwd?: string; title?: string; first?: string; updated?: number; archived?: number; source?: string; originator?: string; file?: boolean } = {}) => {
    const path = join(day, `rollout-2026-11-28T21-49-54-${id}.jsonl`)
    if (o.file !== false) writeFileSync(path, rollout(id, o.cwd ?? "/work/ml"))
    db.run("INSERT INTO threads VALUES (?, ?, ?, ?, ?, 'main', ?, 0, ?, ?, ?)", [id, path, o.cwd ?? "/work/ml", o.title ?? "", o.first ?? "Speed up the dataloader", o.updated ?? 1_800_000_000_000, o.archived ?? 0, o.source ?? "cli", o.originator ?? ""])
    return path
  }
  return { root, day, db, add }
}

describe("scanCodexSessions", () => {
  test("lists a person's threads from the index, newest first, titled by name else first message", () => {
    const h = home()
    h.add(A, { title: "Dataloader", updated: 2 })
    h.add(B, { updated: 3 })
    const list = scanCodexSessions({ roots: [h.root] })
    expect(list.map((s) => [s.id, s.title])).toEqual([[B, "Speed up the dataloader"], [A, "Dataloader"]])
    expect(list[0]).toMatchObject({ agent: "codex", cwd: "/work/ml", gitBranch: "main", entrypoint: "cli" })
  })

  test("leaves out archived, a missing file, skipped ids, hidden folders and old ones; the origin is the list's call", () => {
    const h = home()
    h.add(A, { archived: 1 })
    h.add("01a2237e-4444-7220-ab69-647ca8e05600", { file: false })
    expect(scanCodexSessions({ roots: [h.root] })).toEqual([])
    const o = home()
    o.add(B, { originator: "supermux-core", source: "vscode" })
    o.add(C, { source: '{"subagent":{}}' })
    expect(scanCodexSessions({ roots: [o.root] }).map((s) => [s.id, s.entrypoint]).sort()).toEqual([[B, "vscode"], [C, '{"subagent":{}}']].sort())
    const k = home()
    k.add(A, { updated: 5 }); k.add(B, { cwd: "/own/x" }); k.add(C, { updated: 1 })
    expect(scanCodexSessions({ roots: [k.root], skip: (id) => id === A, hide: (c) => c.startsWith("/own"), since: 2 }).map((s) => s.id)).toEqual([])
    expect(scanCodexSessions({ roots: [k.root, join(k.root, "nope")] }).length).toBe(3)
  })
})

test("forkCodexRollout: a copy under the new id in the session's own home; the original untouched", async () => {
  const h = home()
  const src = h.add(A)
  const original = readFileSync(src, "utf8")
  const target = mkdtempSync(join(tmpdir(), "imp-codex-home-"))
  const out = await forkCodexRollout(src, A, target, NEW, new Date(2026, 10, 28, 22, 0, 0))
  expect(out).toBe(join(target, "sessions", "2026", "11", "28", `rollout-2026-11-28T22-00-00-${NEW}.jsonl`))
  const copy = readFileSync(out, "utf8")
  expect(copy).not.toContain(A)
  expect(copy.split(NEW).length - 1).toBe(original.split(A).length - 1)
  expect(readFileSync(src, "utf8")).toBe(original)
  expect(readdirSync(join(target, "sessions", "2026", "11", "28"))).toEqual([`rollout-2026-11-28T22-00-00-${NEW}.jsonl`])
})

test("readCodexHistory: what the user typed and one reply per answer; injected context and developer text left out", async () => {
  const h = home()
  const r = await readCodexHistory(h.add(A))
  expect(r.turns.map((t) => [t.role, t.text])).toEqual([["user", "Speed up the dataloader"], ["assistant", "Profiling first.\n\nDone: 3x faster."]])
  expect(r.total).toBe(2)
})

test("uuidv7: a version-7 uuid whose first 48 bits are the time", () => {
  const id = uuidv7(0x01a2237e1334)
  expect(id).toMatch(/^01a2237e-1334-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/)
})

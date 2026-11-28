import { describe, expect, test } from "bun:test"
import { mkdtempSync, mkdirSync, writeFileSync, readdirSync, readFileSync } from "fs"
import { tmpdir } from "os"
import { join } from "path"
import { openDb, runMigrations } from "../storage/db"
import { MIGRATIONS } from "../storage/migrations"
import { MessageStore } from "../session-manager/messages"
import { claudeProjectDirName } from "../agents/claude/project-dir"
import { historyMessages, SessionImporter, type ImporterDeps } from "./service"

const A = "11111111-1111-4111-8111-111111111111"
const B = "22222222-2222-4222-8222-222222222222"
const COPY = "99999999-9999-4999-8999-999999999999"

function world() {
  const db = openDb(":memory:")
  runMigrations(db, MIGRATIONS)
  const messages = new MessageStore(db)
  const root = mkdtempSync(join(tmpdir(), "imp-svc-"))
  const work = mkdtempSync(join(tmpdir(), "imp-work-"))
  const dir = join(root, "projects", claudeProjectDirName(work))
  mkdirSync(dir, { recursive: true })
  const write = (id: string, cwd = work) => writeFileSync(join(dir, `${id}.jsonl`), [
    { type: "user", cwd, entrypoint: "cli", sessionId: id, timestamp: "2026-11-01T10:00:00Z", message: { role: "user", content: "hello there" } },
    { type: "assistant", cwd, sessionId: id, timestamp: "2026-11-01T10:00:01Z", message: { id: "m", content: [{ type: "text", text: "hi!" }] } },
  ].map((o) => JSON.stringify(o)).join("\n") + "\n")
  const created: Array<Parameters<ImporterDeps["createAsleep"]>[0]> = []
  const announced: string[] = []
  const live = mkdtempSync(join(tmpdir(), "imp-live-"))
  let n = 0
  const deps: ImporterDeps = {
    db,
    claudeRoots: () => [root],
    claudeLiveDirs: () => [live],
    isOwnFolder: (cwd) => cwd.startsWith("/own"),
    normalizeWorkdir: (cwd) => { if (!cwd.startsWith(work)) throw new Error("gone"); return cwd },
    createAsleep: async (a) => {
      const id = `s-${++n}`
      created.push(a)
      db.run("INSERT INTO sessions (id, name, status, agent, workdir, agent_session_id, created_at) VALUES (?, ?, 'suspended', 'claude', ?, ?, '2026-11-28T00:00:00Z')", [id, a.name, a.workdir, a.agentSessionId])
      return { id, name: a.name }
    },
    announce: (id) => { announced.push(id) },
    appendHistory: (id, rows) => messages.appendMany(id, rows),
    newId: () => COPY,
    now: () => new Date("2026-11-28T12:00:00Z"),
  }
  return { db, messages, root, work, dir, write, created, announced, live, deps, importer: new SessionImporter(deps) }
}

describe("SessionImporter", () => {
  test("lists without paths, hides supermux's own conversations and its own folders, flags one a terminal has open", () => {
    const w = world()
    w.write(A); w.write(B); w.write("33333333-3333-4333-8333-333333333333", "/own/x")
    w.db.run("INSERT INTO sessions (id, name, status, agent, workdir, agent_session_id, created_at) VALUES ('mine', 'Mine', 'active', 'claude', '/w', ?, '2026-11-28T00:00:00Z')", [B])
    mkdirSync(join(w.live, "sessions"))
    writeFileSync(join(w.live, "sessions", `${process.pid}.json`), JSON.stringify({ pid: process.pid, sessionId: A }))
    const list = w.importer.list("claude")
    expect(list.map((s) => s.id)).toEqual([A])
    expect(list[0]).toMatchObject({ title: "hello there", live: true })
    expect(JSON.stringify(list)).not.toContain(w.root)
  })

  test("import: a fork in the same folder, asleep, history written before it is announced, the original untouched", async () => {
    const w = world()
    w.write(A)
    const original = readFileSync(join(w.dir, `${A}.jsonl`), "utf8")
    w.importer.list("claude")
    const [r] = await w.importer.import("claude", [A], '{"kind":"device","name":"phone"}')
    expect(r).toEqual({ id: A, ok: true, sessionId: "s-1", name: "hello there" })
    expect(w.created).toEqual([{ workdir: w.work, name: "hello there", agent: "claude", agentSessionId: COPY, createdBy: '{"kind":"device","name":"phone"}' }])
    expect(readdirSync(w.dir).sort()).toEqual([`${A}.jsonl`, `${COPY}.jsonl`])
    expect(readFileSync(join(w.dir, `${A}.jsonl`), "utf8")).toBe(original)
    expect(w.messages.get("s-1").map((m) => [m.direction, m.text])).toEqual([["inbound", "hello there"], ["outbound", "hi!"]])
    expect(w.announced).toEqual(["s-1"])
    expect(w.db.query("SELECT agent, source_id, imported_by FROM session_imports").all()).toEqual([{ agent: "claude", source_id: A, imported_by: '{"kind":"device","name":"phone"}' }])
    // Offered once: the next list leaves it out, and a second import of it is refused.
    expect(w.importer.list("claude")).toEqual([])
    const [again] = await w.importer.import("claude", [A])
    expect(again).toMatchObject({ ok: false, error: "already imported" })
  })

  test("only ids the list offered; a folder that is gone fails that one and the rest go on", async () => {
    const w = world()
    const [notListed] = await w.importer.import("claude", [A])
    expect(notListed).toMatchObject({ ok: false })
    w.write(A, join(w.work, "gone")); w.write(B)
    w.importer.list("claude")
    w.deps.normalizeWorkdir = (cwd) => { if (cwd.endsWith("gone")) throw new Error("x"); return cwd }
    const res = await new SessionImporter(w.deps).import("claude", [A, B])
    expect(res.every((r) => !r.ok)).toBe(true) // a new importer has offered nothing
    const results = await w.importer.import("claude", [A, B])
    expect(results.map((r) => r.ok)).toEqual([false, true])
    expect(results[0]).toMatchObject({ error: expect.stringContaining("folder is gone") })
  })
})

test("historyMessages: a gap line after the first turn when turns were left out", () => {
  const rows = historyMessages("s", [{ role: "user", text: "a", ts: "t0" }, { role: "assistant", text: "b", ts: "t1" }], 50)
  expect(rows.map((r) => r.id)).toEqual(["import:s:0", "import:s:gap", "import:s:1"])
  expect(rows[1]?.text).toContain("48 earlier messages")
})

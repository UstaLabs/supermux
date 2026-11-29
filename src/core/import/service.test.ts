import { describe, expect, test } from "bun:test"
import { existsSync, mkdtempSync, mkdirSync, writeFileSync, readdirSync, readFileSync, rmSync } from "fs"
import { Database } from "bun:sqlite"
import { tmpdir } from "os"
import { join } from "path"
import { openDb, runMigrations } from "../storage/db"
import { MIGRATIONS } from "../storage/migrations"
import { MessageStore } from "../session-manager/messages"
import { claudeProjectDirName } from "../agents/claude/project-dir"
import { historyMessages, inSupermuxHome, isMuxHomeFolder, isSameOrInside, originOf, sessionName, SessionImporter, type ImporterDeps } from "./service"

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
    folderExists: () => true,
    scratchFolders: () => ["/scratch"],
    normalizeWorkdir: (cwd) => { if (!cwd.startsWith(work)) throw new Error("gone"); return cwd },
    createAsleep: async (a) => {
      const id = `s-${++n}`
      created.push(a)
      db.run("INSERT INTO sessions (id, name, status, agent, workdir, agent_session_id, created_at) VALUES (?, ?, 'suspended', 'claude', ?, ?, '2026-11-28T00:00:00Z')", [id, a.name, a.workdir, a.agentSessionId])
      return { id, name: a.name, agentHome: join(work, ".home", id) }
    },
    discard: (id) => { db.run("DELETE FROM sessions WHERE id = ?", [id]) },
    codexRoots: () => [],
    opencodeDbs: () => [],
    antigravityRoots: () => [],
    grokRoots: () => [],
    runOpencode: async () => ({ code: 1, stdout: "", stderr: "no opencode here" }),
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

describe("SessionImporter: Codex", () => {
  const T = "01a2237e-1334-7220-ab69-647ca8e056d7"
  const COPY7 = "01a2238a-0000-7000-8000-000000000169"
  function codexWorld() {
    const w = world()
    const root = mkdtempSync(join(tmpdir(), "imp-svc-codex-"))
    const day = join(root, "sessions", "2026", "11", "28")
    mkdirSync(day, { recursive: true })
    const path = join(day, `rollout-2026-11-28T21-49-54-${T}.jsonl`)
    writeFileSync(path, [
      { type: "session_meta", payload: { id: T, cwd: w.work } },
      { timestamp: "2026-11-28T10:00:00Z", type: "response_item", payload: { type: "message", role: "user", content: [{ type: "input_text", text: "speed it up" }] } },
      { timestamp: "2026-11-28T10:00:01Z", type: "response_item", payload: { type: "message", role: "assistant", content: [{ type: "output_text", text: "3x faster" }] } },
    ].map((o) => JSON.stringify(o)).join("\n") + "\n")
    const idx = new Database(join(root, "state_5.sqlite"))
    idx.run("CREATE TABLE threads (id TEXT, rollout_path TEXT, cwd TEXT, title TEXT, first_user_message TEXT, git_branch TEXT, updated_at_ms INTEGER, archived INTEGER, source TEXT, originator TEXT)")
    idx.run("INSERT INTO threads VALUES (?, ?, ?, 'Speed', 'speed it up', 'main', ?, 0, 'cli', '')", [T, path, w.work, Date.parse("2026-11-28T10:00:01Z")])
    idx.close()
    w.deps.codexRoots = () => [root]
    w.deps.newId = (agent) => (agent === "codex" ? COPY7 : COPY)
    return { ...w, root, path, importer: new SessionImporter(w.deps) }
  }

  test("import: created asleep first, the copy goes into the session's own CODEX_HOME, history in, then announced", async () => {
    const w = codexWorld()
    const original = readFileSync(w.path, "utf8")
    expect(w.importer.list("codex").map((s) => [s.id, s.title, s.agent])).toEqual([[T, "Speed", "codex"]])
    const [r] = await w.importer.import("codex", [T])
    expect(r).toMatchObject({ ok: true, sessionId: "s-1" })
    expect(w.created[0]).toMatchObject({ agent: "codex", agentSessionId: COPY7, workdir: w.work })
    // Under sessions/YYYY/MM/DD (local time) of the session's own home.
    const all = readdirSync(join(w.work, ".home", "s-1", "sessions"), { recursive: true }) as string[]
    expect(all.filter((f) => f.endsWith(`${COPY7}.jsonl`)).length).toBe(1)
    expect(readFileSync(w.path, "utf8")).toBe(original)
    expect(w.messages.get("s-1").map((m) => m.text)).toEqual(["speed it up", "3x faster"])
    expect(w.announced).toEqual(["s-1"])
  })

  test("a copy that can't be made removes the session it was made for, never announced", async () => {
    const w = codexWorld()
    w.importer.list("codex")
    rmSync(w.path)
    const [r] = await w.importer.import("codex", [T])
    expect(r).toMatchObject({ ok: false })
    expect(w.db.query("SELECT COUNT(*) AS n FROM sessions WHERE id = 's-1'").get()).toEqual({ n: 0 })
    expect(w.announced).toEqual([])
  })
})

test("SessionImporter: OpenCode makes its own copy (export → new ids → import in the folder); the session resumes it", async () => {
  const w = world()
  const dbFile = join(mkdtempSync(join(tmpdir(), "imp-svc-oc-")), "opencode.db")
  const S = "ses_ddc72c0afffeoV4vVOQlxPFNEi"
  const idx = new Database(dbFile)
  idx.run("CREATE TABLE session (id TEXT, directory TEXT, title TEXT, parent_id TEXT, time_updated INTEGER, time_archived INTEGER)")
  idx.run("CREATE TABLE message (id TEXT, session_id TEXT, data TEXT)")
  idx.run("CREATE TABLE part (id TEXT, message_id TEXT, session_id TEXT, time_created INTEGER, data TEXT)")
  idx.run("INSERT INTO session VALUES (?, ?, 'Nav', NULL, ?, NULL)", [S, w.work, Date.now()])
  idx.close()
  const ran: string[] = []
  w.deps.opencodeDbs = () => [dbFile]
  w.deps.runOpencode = async (args, cwd) => {
    ran.push(`${args[0]} ${cwd}`)
    if (args[0] === "export") return { code: 0, stdout: JSON.stringify({ info: { id: S }, messages: [{ info: { role: "user", time: { created: 1 } }, parts: [{ type: "text", text: "fix the nav" }] }] }), stderr: "" }
    return { code: 0, stdout: `Imported session: ${JSON.parse(readFileSync(args[1]!, "utf8")).info.id}`, stderr: "" }
  }
  const importer = new SessionImporter(w.deps)
  expect(importer.list("opencode").map((s) => s.title)).toEqual(["Nav"])
  const [r] = await importer.import("opencode", [S])
  expect(r).toMatchObject({ ok: true })
  expect(ran).toEqual([`export ${w.work}`, `import ${w.work}`])
  expect(w.created[0]).toMatchObject({ agent: "opencode", workdir: w.work })
  expect(w.created[0]!.agentSessionId).toMatch(/^ses_ddc72c0afffe/)
  expect(w.created[0]!.agentSessionId).not.toBe(S)
  expect(w.messages.get("s-1").map((m) => m.text)).toEqual(["fix the nav"])
})

describe("what the list leaves out (#169 e2e findings)", () => {
  test("another supermux home's folders, conversations supermux started, and folders that are gone", () => {
    const w = world()
    const ids = ["31111111-1111-4111-8111-111111111111", "32222222-2222-4222-8222-222222222222", "33333333-3333-4333-8333-333333333333"]
    w.write(ids[0]!) // a person's, in the work folder
    const other = join(w.root, "projects", "-home-demo--mux-workspace-TPM")
    mkdirSync(other, { recursive: true })
    writeFileSync(join(other, `${ids[1]}.jsonl`), JSON.stringify({ type: "user", cwd: "/home/demo/.mux/workspace/TPM", sessionId: ids[1], message: { role: "user", content: "hi" } }) + "\n")
    writeFileSync(join(w.dir, `${ids[2]}.jsonl`), JSON.stringify({ type: "user", cwd: w.work, sessionId: ids[2], message: { role: "user", content: "[supermux] You were just created as a new Agent" } }) + "\n")
    expect(w.importer.list("claude").map((s) => s.id)).toEqual([ids[0]!])
    w.deps.folderExists = () => false
    expect(new SessionImporter(w.deps).list("claude")).toEqual([])
  })

  test("sessionName: one line, at most 60 characters, cut at a word", () => {
    expect(sessionName("Fix the flaky upload test")).toBe("Fix the flaky upload test")
    const long = "This is an import test. Remember the code word GANNET-34 and reply only: noted."
    const name = sessionName(long)
    expect(name.length).toBeLessThanOrEqual(61)
    expect(name).toBe("This is an import test. Remember the code word GANNET-34…")
    expect(isMuxHomeFolder("/home/demo/.mux/workspace/DevOps")).toBe(true)
    expect(isMuxHomeFolder("/home/u/projects/muxer")).toBe(false)
  })
})

describe("never a conversation supermux runs or ran (Ahmet, 2026-11-29)", () => {
  const line = (o: object) => JSON.stringify(o)
  function claudeAt(w: ReturnType<typeof world>, id: string, entrypoint: string | undefined, prompt = "hello") {
    writeFileSync(join(w.dir, `${id}.jsonl`), line({ type: "user", cwd: w.work, ...(entrypoint ? { entrypoint } : {}), sessionId: id, message: { role: "user", content: prompt } }) + "\n")
  }
  const P = "41111111-1111-4111-8111-111111111111", S = "42222222-2222-4222-8222-222222222222", U = "43333333-3333-4333-8333-333333333333"

  test("a program's (entrypoint sdk-…) is never offered; a person's terminal one is", () => {
    const w = world()
    claudeAt(w, P, "cli"); claudeAt(w, S, "sdk-cli"); claudeAt(w, U, "sdk-ts")
    expect(w.importer.list("claude").map((s) => s.id)).toEqual([P])
  })

  test("one that doesn't say who had it is not offered in a supermux session's folder (archived too); a person's still is", () => {
    const w = world()
    claudeAt(w, P, "cli"); claudeAt(w, U, undefined)
    expect(w.importer.list("claude").map((s) => s.id).sort()).toEqual([P, U].sort())
    w.db.run("INSERT INTO sessions (id, name, status, agent, workdir, created_at) VALUES ('old', 'Old', 'archived', 'claude', ?, '2026-11-01T00:00:00Z')", [w.work])
    expect(new SessionImporter(w.deps).list("claude").map((s) => s.id)).toEqual([P])
  })

  test("an id any supermux session has or had (any agent, any state) is never offered, a copy included", () => {
    const w = world()
    claudeAt(w, P, "cli"); claudeAt(w, S, "cli")
    w.db.run("INSERT INTO sessions (id, name, status, agent, workdir, agent_session_id, created_at) VALUES ('arch', 'A', 'archived', 'codex', '/x', ?, '2026-11-01T00:00:00Z')", [S])
    expect(w.importer.list("claude").map((s) => s.id)).toEqual([P])
  })

  test("a folder inside any supermux home (one with state/db.sqlite3, a demo broker's) is never offered", () => {
    const home = mkdtempSync(join(tmpdir(), "imp-muxhome-"))
    mkdirSync(join(home, "state"), { recursive: true })
    writeFileSync(join(home, "state", "db.sqlite3"), "")
    expect(inSupermuxHome(join(home, "worktrees", "app", "x"), existsSync)).toBe(true)
    expect(inSupermuxHome(join(tmpdir(), "no-mux-here", "x"), existsSync)).toBe(false)
  })

  test("originOf per agent", () => {
    expect(originOf({ agent: "claude", entrypoint: "cli" })).toBe("person")
    expect(originOf({ agent: "claude", entrypoint: "claude-desktop" })).toBe("person")
    expect(originOf({ agent: "claude", entrypoint: "sdk-cli" })).toBe("program")
    expect(originOf({ agent: "claude" })).toBe("unknown")
    expect(originOf({ agent: "codex", entrypoint: "cli" })).toBe("person")
    expect(originOf({ agent: "codex", entrypoint: "exec" })).toBe("program")
    expect(originOf({ agent: "codex", entrypoint: "vscode" })).toBe("unknown")
    expect(originOf({ agent: "grok", entrypoint: "headless" })).toBe("program")
    expect(originOf({ agent: "grok", entrypoint: "interactive" })).toBe("person")
    expect(originOf({ agent: "grok" })).toBe("unknown")
    expect(originOf({ agent: "opencode" })).toBe("unknown")
    expect(isSameOrInside("/a/b/c", "/a/b")).toBe(true)
    expect(isSameOrInside("/a/bc", "/a/b")).toBe(false)
  })
})

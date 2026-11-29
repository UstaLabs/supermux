import { describe, expect, test } from "bun:test"
import { mkdtempSync, mkdirSync, writeFileSync, readdirSync, readFileSync, rmSync } from "fs"
import { Database } from "bun:sqlite"
import { tmpdir } from "os"
import { join } from "path"
import { openDb, runMigrations } from "../storage/db"
import { MIGRATIONS } from "../storage/migrations"
import { MessageStore } from "../session-manager/messages"
import { claudeProjectDirName } from "../agents/claude/project-dir"
import { opencodeModel } from "./opencode"
import { catalogModelId, historyMessages, isProgramRun, sessionName, SessionImporter, type ImporterDeps } from "./service"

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
    folderExists: () => true,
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
  test("lists without paths, hides a conversation supermux knows, flags one a terminal has open", () => {
    const w = world()
    w.write(A); w.write(B)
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
  idx.run("CREATE TABLE session (id TEXT, directory TEXT, title TEXT, parent_id TEXT, time_updated INTEGER, time_archived INTEGER, time_created INTEGER DEFAULT 1)")
  idx.run("CREATE TABLE message (id TEXT, session_id TEXT, data TEXT)")
  idx.run("CREATE TABLE part (id TEXT, message_id TEXT, session_id TEXT, time_created INTEGER, data TEXT)")
  idx.run("INSERT INTO session (id, directory, title, parent_id, time_updated, time_archived) VALUES (?, ?, 'Nav', NULL, ?, NULL)", [S, w.work, Date.now()])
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

test("sessionName: one line, at most 60 characters, cut at a word", () => {
  expect(sessionName("Fix the flaky upload test")).toBe("Fix the flaky upload test")
  const long = "This is an import test. Remember the code word GANNET-34 and reply only: noted."
  const name = sessionName(long)
  expect(name.length).toBeLessThanOrEqual(61)
  expect(name).toBe("This is an import test. Remember the code word GANNET-34…")
})

describe("the list's three hiding rules, and nothing else (Ahmet, 2026-11-30)", () => {
  const line = (o: object) => JSON.stringify(o)
  function claudeAt(w: ReturnType<typeof world>, id: string, entrypoint: string | undefined, opts: { cwd?: string; prompt?: string } = {}) {
    writeFileSync(join(w.dir, `${id}.jsonl`), line({ type: "user", cwd: opts.cwd ?? w.work, ...(entrypoint ? { entrypoint } : {}), sessionId: id, message: { role: "user", content: opts.prompt ?? "hello" } }) + "\n")
  }
  const P = "41111111-1111-4111-8111-111111111111", S = "42222222-2222-4222-8222-222222222222", U = "43333333-3333-4333-8333-333333333333", O = "44444444-4444-4444-8444-444444444444"

  test("1. an id this supermux knows (any agent, any state, an imported original or its copy) is never offered", () => {
    const w = world()
    claudeAt(w, P, "cli"); claudeAt(w, S, "cli"); claudeAt(w, U, "cli"); claudeAt(w, O, "cli")
    w.db.run("INSERT INTO sessions (id, name, status, agent, workdir, agent_session_id, created_at) VALUES ('arch', 'A', 'archived', 'codex', '/x', ?, '2026-11-01T00:00:00Z')", [S])
    w.db.run("INSERT INTO sessions (id, name, status, agent, workdir, agent_session_id, created_at) VALUES ('imp', 'I', 'suspended', 'claude', '/x', ?, '2026-11-01T00:00:00Z')", [U])
    w.db.run("INSERT INTO session_imports (session_id, agent, source_id, source_path, imported_at) VALUES ('imp', 'claude', ?, '/p', '2026-11-01T00:00:00Z')", [O])
    expect(w.importer.list("claude").map((s) => s.id)).toEqual([P])
  })

  test("1. an id a session HAD (replaced by a newer conversation, or its session deleted since) is still known", () => {
    const w = world()
    claudeAt(w, P, "cli"); claudeAt(w, S, "cli"); claudeAt(w, U, "cli"); claudeAt(w, O, "cli")
    w.db.run("INSERT INTO sessions (id, name, status, agent, workdir, agent_session_id, created_at) VALUES ('re', 'R', 'active', 'claude', '/x', ?, '2026-11-01T00:00:00Z')", [S])
    w.db.run("UPDATE sessions SET agent_session_id = ? WHERE id = 're'", [U])
    w.db.run("INSERT INTO sessions (id, name, status, agent, workdir, agent_session_id, created_at) VALUES ('del', 'D', 'archived', 'claude', '/x', ?, '2026-11-01T00:00:00Z')", [O])
    w.db.run("DELETE FROM sessions WHERE id = 'del'")
    expect(w.importer.list("claude").map((s) => s.id)).toEqual([P])
  })

  test("1. an OpenCode conversation from before ids were kept is matched to its session (made with it, or named after it), and recorded", () => {
    const w = world()
    const dbFile = join(mkdtempSync(join(tmpdir(), "imp-svc-oc-")), "opencode.db")
    const idx = new Database(dbFile)
    idx.run("CREATE TABLE session (id TEXT, directory TEXT, title TEXT, parent_id TEXT, time_created INTEGER, time_updated INTEGER, time_archived INTEGER)")
    idx.run("CREATE TABLE message (id TEXT, session_id TEXT, data TEXT)")
    idx.run("CREATE TABLE part (id TEXT, message_id TEXT, session_id TEXT, time_created INTEGER, data TEXT)")
    const start = Date.parse("2026-06-06T09:41:03.442Z")
    const ids: [string, string, string, string, string, string] = ["ses_aaaaaaaaaaaaaaaaaaaaaaaaaa", "ses_bbbbbbbbbbbbbbbbbbbbbbbbbb", "ses_cccccccccccccccccccccccccc", "ses_dddddddddddddddddddddddddd", "ses_eeeeeeeeeeeeeeeeeeeeeeeeee", "ses_ffffffffffffffffffffffffff"]
    idx.run("INSERT INTO session VALUES (?, ?, 'whatever', NULL, ?, ?, NULL)", [ids[0], w.work, start + 800, start + 900]) // made with the session
    idx.run("INSERT INTO session VALUES (?, ?, 'kahya', NULL, ?, ?, NULL)", [ids[1], w.work, start + 3_600_000, start + 3_600_000]) // named after it
    idx.run("INSERT INTO session VALUES (?, ?, 'Fix the nav', NULL, ?, ?, NULL)", [ids[2], w.work, start + 7_200_000, start + 7_200_000]) // a person's, later
    idx.run("INSERT INTO session VALUES (?, '/elsewhere', 'kahya', NULL, ?, ?, NULL)", [ids[3], start, start]) // another folder
    idx.run("INSERT INTO session VALUES (?, ?, 'New session - 2026-06-06T10:00:00.000Z', NULL, ?, ?, NULL)", [ids[4], w.work, start + 1_000_000, start + 1_000_000]) // untitled, while it was alive
    idx.run("INSERT INTO session VALUES (?, ?, 'New session - 2030-01-01T00:00:00.000Z', NULL, ?, ?, NULL)", [ids[5], w.work, Date.parse("2030-01-01T00:00:00Z"), Date.parse("2030-01-01T00:00:00Z")]) // made after ids were kept
    idx.close()
    w.db.run("INSERT INTO sessions (id, name, status, agent, workdir, created_at) VALUES ('k', 'kahya', 'archived', 'opencode', ?, '2026-06-06T09:41:03.442Z')", [w.work])
    w.deps.opencodeDbs = () => [dbFile]
    expect(new SessionImporter(w.deps).list("opencode").map((s) => s.id).sort()).toEqual([ids[2], ids[3], ids[5]].sort())
    expect(w.db.query("SELECT agent_session_id AS id, session_id, how FROM session_agent_ids WHERE how = 'backfill' ORDER BY id").all())
      .toEqual([ids[0], ids[1], ids[4]].map((id) => ({ id, session_id: "k", how: "backfill" })))
  })

  test("2. a conversation whose folder no longer exists is not offered", () => {
    const w = world()
    claudeAt(w, P, "cli"); claudeAt(w, S, "cli", { cwd: "/gone/away" })
    w.deps.folderExists = (cwd) => cwd !== "/gone/away"
    expect(new SessionImporter(w.deps).list("claude").map((s) => s.id)).toEqual([P])
  })

  test("3. a program's run is not offered: Claude sdk-* (claude -p), codex exec and sub-agent threads, Grok headless and sub-agents", () => {
    const w = world()
    claudeAt(w, P, "cli"); claudeAt(w, S, "sdk-cli"); claudeAt(w, U, "sdk-ts")
    expect(w.importer.list("claude").map((s) => s.id)).toEqual([P])
    expect(isProgramRun({ agent: "claude", entrypoint: "sdk-py" })).toBe(true)
    expect(isProgramRun({ agent: "codex", entrypoint: "exec" })).toBe(true)
    expect(isProgramRun({ agent: "codex", entrypoint: '{"subagent":{}}' })).toBe(true)
    expect(isProgramRun({ agent: "grok", entrypoint: "headless" })).toBe(true)
    expect(isProgramRun({ agent: "grok", entrypoint: "subagent" })).toBe(true)
  })

  test("everything else is offered: no entrypoint, a supermux folder, a scratch folder, a [supermux] prompt, OpenCode, Antigravity, Codex app-server", () => {
    const w = world()
    claudeAt(w, P, undefined)
    claudeAt(w, S, undefined, { cwd: "/home/demo/.mux/workspace/TPM" })
    claudeAt(w, U, "cli", { cwd: join(tmpdir(), "scratch") })
    claudeAt(w, O, undefined, { prompt: "[supermux] You were just created as a new Agent" })
    w.db.run("INSERT INTO sessions (id, name, status, agent, workdir, created_at) VALUES ('old', 'Old', 'archived', 'claude', ?, '2026-11-01T00:00:00Z')", [w.work])
    expect(w.importer.list("claude").map((s) => s.id).sort()).toEqual([P, S, U, O].sort())
    expect(isProgramRun({ agent: "claude", entrypoint: "claude-desktop" })).toBe(false)
    expect(isProgramRun({ agent: "codex", entrypoint: "vscode" })).toBe(false)
    expect(isProgramRun({ agent: "codex", entrypoint: "cli" })).toBe(false)
    expect(isProgramRun({ agent: "grok", entrypoint: "interactive" })).toBe(false)
    expect(isProgramRun({ agent: "grok" })).toBe(false)
    expect(isProgramRun({ agent: "opencode" })).toBe(false)
    expect(isProgramRun({ agent: "antigravity" })).toBe(false)
  })
})

describe("an imported session runs on the model and effort the conversation used (#169)", () => {
  test("Claude: the last main-thread reply's model, and the effort that model was asked at", async () => {
    const w = world()
    const line = (o: object) => JSON.stringify(o)
    writeFileSync(join(w.dir, `${A}.jsonl`), [
      line({ type: "user", cwd: w.work, entrypoint: "cli", sessionId: A, timestamp: "2026-11-01T10:00:00Z", message: { role: "user", content: "hello" } }),
      line({ type: "api-request", sessionId: A, params: { model: "claude-haiku-5-5", output_config: { effort: "low" } } }),
      line({ type: "api-request", sessionId: A, params: { model: "claude-opus-5-5", output_config: { effort: "high" } } }),
      line({ type: "assistant", isSidechain: true, cwd: w.work, sessionId: A, message: { id: "s", model: "claude-haiku-5-5", content: [{ type: "text", text: "side" }] } }),
      line({ type: "assistant", cwd: w.work, sessionId: A, timestamp: "2026-11-01T10:00:01Z", message: { id: "m", model: "claude-opus-5-5", content: [{ type: "text", text: "hi!" }] } }),
    ].join("\n") + "\n")
    w.importer.list("claude")
    await w.importer.import("claude", [A])
    expect(w.created[0]).toMatchObject({ model: "claude-opus-5-5", effort: "high" })
  })

  test("Codex: the thread's model and reasoning effort from its index", async () => {
    const w = world()
    const T = "01a2237e-1334-7220-ab69-647ca8e056d7"
    const root = mkdtempSync(join(tmpdir(), "imp-svc-codex-m-"))
    const path = join(root, `rollout-${T}.jsonl`)
    writeFileSync(path, JSON.stringify({ type: "session_meta", payload: { id: T, cwd: w.work } }) + "\n")
    const idx = new Database(join(root, "state_5.sqlite"))
    idx.run("CREATE TABLE threads (id TEXT, rollout_path TEXT, cwd TEXT, title TEXT, first_user_message TEXT, git_branch TEXT, updated_at_ms INTEGER, archived INTEGER, source TEXT, originator TEXT, model TEXT, reasoning_effort TEXT)")
    idx.run("INSERT INTO threads VALUES (?, ?, ?, 'Speed', 'speed it up', 'main', 1, 0, 'cli', '', 'gpt-6-luna', 'xhigh')", [T, path, w.work])
    idx.close()
    w.deps.codexRoots = () => [root]
    const importer = new SessionImporter(w.deps)
    importer.list("codex")
    await importer.import("codex", [T])
    expect(w.created[0]).toMatchObject({ agent: "codex", model: "gpt-6-luna", effort: "xhigh" })
  })

  test("Grok: summary.json's current model and reasoning effort", async () => {
    const w = world()
    const G = "01a08fb3-1d52-7ab2-91be-3dc663b938d1"
    const home = mkdtempSync(join(tmpdir(), "imp-svc-grok-m-"))
    const dir = join(home, "sessions", encodeURIComponent(w.work), G)
    mkdirSync(dir, { recursive: true })
    writeFileSync(join(dir, "summary.json"), JSON.stringify({ info: { id: G, cwd: w.work }, session_kind: "interactive", generated_title: "Docs", updated_at: "2026-11-01T10:00:00Z", current_model_id: "grok-4.7", reasoning_effort: "low" }))
    writeFileSync(join(dir, "chat_history.jsonl"), "")
    w.deps.grokRoots = () => [home]
    const [s] = new SessionImporter(w.deps).list("grok")
    expect(s).toBeDefined()
    const { scanGrokSessions } = await import("./grok")
    expect(scanGrokSessions({ roots: [home] })[0]).toMatchObject({ model: "grok-4.7", effort: "low" })
  })

  test("OpenCode: session.model as provider/model (OpenCode has no effort)", () => {
    expect(opencodeModel('{"id":"grok-4.7","providerID":"opencode-go","variant":"low"}')).toEqual({ model: "opencode-go/grok-4.7" })
    expect(opencodeModel(null)).toEqual({})
    expect(opencodeModel("not json")).toEqual({})
  })

  test("catalogModelId: the same id, Claude's alias by name, else as recorded", () => {
    const claude = [{ id: "opus", displayName: "Opus 5.5" }, { id: "fable", displayName: "Fable 5.2" }, { id: "claude-opus-5", displayName: "Opus 5" }, { id: "claude-haiku-4-5-20251001", displayName: "Haiku 4.5" }]
    expect(catalogModelId("claude", "claude-opus-5-5", claude)).toBe("opus")
    expect(catalogModelId("claude", "claude-fable-5-2", claude)).toBe("fable")
    expect(catalogModelId("claude", "claude-opus-5", claude)).toBe("claude-opus-5")
    expect(catalogModelId("claude", "claude-haiku-4-5-20251001", claude)).toBe("claude-haiku-4-5-20251001")
    expect(catalogModelId("claude", "claude-sonnet-9-1", claude)).toBe("claude-sonnet-9-1")
    expect(catalogModelId("codex", "gpt-6-luna", [{ id: "gpt-6-luna" }])).toBe("gpt-6-luna")
    expect(catalogModelId("claude", undefined, claude)).toBeUndefined()
  })
})

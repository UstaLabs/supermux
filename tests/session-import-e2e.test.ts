// #169: importing a Claude Code conversation from this computer, through a real broker (throwaway state,
// MUX_TEST_BROKER=1) that runs the library's echo fixture as `claude`. The stub logs each start's folder and
// arguments, so the test sees the import resume the COPY, in the conversation's own folder, on its first message.
import { afterAll, beforeAll, expect, test } from "bun:test"
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, realpathSync, rmSync, writeFileSync } from "fs"
import { tmpdir } from "os"
import { join } from "path"
import { Database } from "bun:sqlite"
import { claudeProjectDirName } from "../src/core/agents/claude/project-dir"

const REPO = join(import.meta.dir, "..")
const ORIGINAL = "abcdefab-1111-4111-8111-111111111111"

const dir = realpathSync(mkdtempSync(join(tmpdir(), "mux-import-")))
// supermux's own home is a folder of its own: conversations had under it are supermux's, never offered.
const muxHome = join(dir, "mux")
const state = join(muxHome, "state")
const config = join(dir, "claude-config")
const project = join(dir, "shop-api")
const transcripts = join(config, "projects", claudeProjectDirName(project))
const STARTS = join(dir, "starts.log")
// Codex: the user's own CODEX_HOME (an index and one rollout) and a folder of its own.
const codexUser = join(dir, "codex-user")
const mlPlay = join(dir, "ml-play")
const THREAD = "01a2237e-1334-7220-ab69-647ca8e056d7"
const rolloutPath = join(codexUser, "sessions", "2026", "11", "27", `rollout-2026-11-27T10-00-00-${THREAD}.jsonl`)
const CX_STARTS = join(dir, "codex-starts.log")
const CX_TRACE = join(dir, "codex-trace.log")
let broker: ReturnType<typeof Bun.spawn> | undefined
let base = ""
let token = ""
let ws: WebSocket | undefined
const frames: any[] = []

async function waitFor<T>(what: string, probe: () => T | undefined | false | Promise<T | undefined | false>, timeoutMs = 30_000): Promise<T> {
  const until = Date.now() + timeoutMs
  for (;;) {
    const v = await probe()
    if (v) return v
    if (Date.now() > until) throw new Error(`timed out waiting for ${what}`)
    await Bun.sleep(50)
  }
}
const api = (path: string, init: RequestInit = {}) =>
  fetch(`${base}${path}`, { ...init, headers: { Authorization: `Bearer ${token}`, "content-type": "application/json", ...(init.headers ?? {}) } })
const replies = (id: string) => frames.filter((f) => f.type === "message_append" && f.session === id && f.entry?.direction === "outbound").map((f) => f.entry.text as string)
const send = (sessionId: string, text: string, clientId: string) => ws!.send(JSON.stringify({ type: "send", session: sessionId, op: "reply", args: { text }, client_message_id: clientId }))
function freePort(): number {
  const l = Bun.listen({ hostname: "127.0.0.1", port: 0, socket: { data() {} } })
  const p = l.port
  l.stop(true)
  return p
}

const line = (o: object) => JSON.stringify(o)
const original = [
  line({ type: "session-owner", accountUuid: "acc", sessionId: ORIGINAL }),
  line({ type: "user", cwd: project, entrypoint: "cli", gitBranch: "main", sessionId: ORIGINAL, timestamp: "2026-11-27T09:00:00.000Z", message: { role: "user", content: "Why is the cart total off by one cent?" } }),
  line({ type: "assistant", cwd: project, sessionId: ORIGINAL, timestamp: "2026-11-27T09:00:05.000Z", message: { id: "m1", role: "assistant", content: [{ type: "text", text: "Rounding happens per line; round the total once." }] } }),
  line({ type: "ai-title", aiTitle: "Cart total rounding", sessionId: ORIGINAL }),
].join("\n") + "\n"

beforeAll(async () => {
  // HOME is the fixture's own, so nothing reads the real ~/.codex (its sign-in included).
  const env: Record<string, string | undefined> = { ...process.env, HOME: join(dir, "home"), MUX_HOME: muxHome, MUX_STATE_DIR: state, MUX_TEST_WORKDIR: join(muxHome, "workdir"), CLAUDE_CONFIG_DIR: config, CODEX_HOME: codexUser }
  // A fake sign-in, as tests/preload-isolate-state.ts makes one: the stub never talks to OpenAI.
  mkdirSync(join(dir, "home", ".codex"), { recursive: true })
  writeFileSync(join(dir, "home", ".codex", "auth.json"), JSON.stringify({ tokens: { access_token: "x", account_id: "a" } }))
  mkdirSync(mlPlay, { recursive: true })
  mkdirSync(join(codexUser, "sessions", "2026", "11", "27"), { recursive: true })
  writeFileSync(rolloutPath, [
    { timestamp: "2026-11-27T10:00:00.000Z", type: "session_meta", payload: { id: THREAD, session_id: THREAD, cwd: mlPlay } },
    { timestamp: "2026-11-27T10:00:01.000Z", type: "response_item", payload: { type: "message", role: "user", content: [{ type: "input_text", text: "<environment_context>x</environment_context>" }] } },
    { timestamp: "2026-11-27T10:00:02.000Z", type: "response_item", payload: { type: "message", role: "user", content: [{ type: "input_text", text: "Speed up the dataloader" }] } },
    { timestamp: "2026-11-27T10:00:03.000Z", type: "response_item", payload: { type: "message", role: "assistant", content: [{ type: "output_text", text: "Use 8 workers and pin memory." }] } },
  ].map((o) => JSON.stringify(o)).join("\n") + "\n")
  const index = new Database(join(codexUser, "state_5.sqlite"))
  index.run("CREATE TABLE threads (id TEXT PRIMARY KEY, rollout_path TEXT, cwd TEXT, title TEXT, first_user_message TEXT, git_branch TEXT, updated_at_ms INTEGER, archived INTEGER, source TEXT, originator TEXT)")
  index.run("INSERT INTO threads VALUES (?, ?, ?, 'Dataloader speed', 'Speed up the dataloader', 'main', ?, 0, 'cli', 'codex_cli_rs')", [THREAD, rolloutPath, mlPlay, Date.now() - 3_600_000])
  index.close()
  for (const k of [
    "DO_NOT_TRACK", "MUX_TELEMETRY", "MUX_TELEGRAM_BOT_TOKEN", "MUX_WHATSAPP_GOWA_URL", "MUX_WHATSAPP_GOWA_BASIC_AUTH",
    "MUX_WHATSAPP_GOWA_DEVICE_ID", "MUX_WHATSAPP_WEBHOOK_PORT", "MUX_WHATSAPP_WEBHOOK_SECRET", "MUX_RELAY_DOMAIN",
    "MUX_RELAY_BASE", "ANTHROPIC_API_KEY", "CLAUDE_CODE_OAUTH_TOKEN", "OPENAI_API_KEY", "CURSOR_API_KEY", "MUX_SHIM",
  ]) delete env[k]
  mkdirSync(project, { recursive: true })
  mkdirSync(transcripts, { recursive: true })
  writeFileSync(join(transcripts, `${ORIGINAL}.jsonl`), original)
  const stub = join(dir, "stubbin")
  mkdirSync(stub, { recursive: true })
  writeFileSync(join(stub, "claude"), [
    "#!/bin/sh",
    `echo "$PWD $*" >> "${STARTS}"`,
    `MODE=echo EXPECT_DEFAULT_DENY=0 FIXTURE_MCP=1 exec bun "${REPO}/packages/supermux-core/tests/fixtures/claude-agent.mjs" "$@"`,
    "",
  ].join("\n"))
  writeFileSync(join(stub, "codex"), [
    "#!/bin/sh",
    `echo "START $PWD $CODEX_HOME $*" >> "${CX_STARTS}"`,
    `find "$CODEX_HOME/sessions" -name '*.jsonl' 2>/dev/null | sed 's/^/FILE /' >> "${CX_STARTS}"`,
    `TRACE="${CX_TRACE}" EXPECT_POLICY=never EXPECT_SANDBOX=danger-full-access exec bun "${REPO}/packages/supermux-core/tests/fixtures/codex-agent.mjs" "$@"`,
    "",
  ].join("\n"))
  chmodSync(join(stub, "codex"), 0o755)
  writeFileSync(join(stub, "tmux"), `#!/bin/sh\ncase "$1" in -V) echo "tmux 3.4";; esac\nexit 0\n`)
  chmodSync(join(stub, "claude"), 0o755)
  chmodSync(join(stub, "tmux"), 0o755)
  env.PATH = `${stub}:${env.PATH}`
  const seed = Bun.spawnSync(["bun", "scripts/test-broker-seed.ts"], { cwd: REPO, env: env as Record<string, string> })
  token = (JSON.parse(seed.stdout.toString()) as { token: string }).token
  const port = freePort()
  base = `http://127.0.0.1:${port}`
  const log = join(dir, "broker.log")
  broker = Bun.spawn(["bun", "src/main.ts"], {
    cwd: REPO, stdout: Bun.file(log), stderr: Bun.file(log),
    env: {
      ...(env as Record<string, string>),
      MUX_TEST_BROKER: "1", MUX_SHIM: "host", MUX_SOCKETS_DIR: join(state, "sockets"), MUX_WEB_PORT: String(port),
      MUX_WEB_PUBLIC_URL: base, MUX_UPDATE_CHECK: "0", MUX_CURATOR_ENABLED: "0", MUX_WORKTREES_ROOT: join(muxHome, "worktrees"),
    },
  })
  await waitFor("the broker", async () => {
    if (broker!.exitCode !== null) throw new Error(`the broker exited:\n${readFileSync(log, "utf8").slice(-3000)}`)
    return (await fetch(`${base}/me`, { signal: AbortSignal.timeout(2000) }).then((r) => r.status).catch(() => 0)) === 401
  }, 90_000)
  ws = await new Promise<WebSocket>((resolve, reject) => {
    const w = new WebSocket(`${base.replace("http", "ws")}/ws?clientSurface=web`, { headers: { Authorization: `Bearer ${token}` } } as any)
    w.onopen = () => resolve(w)
    w.onerror = (e) => reject(e)
  })
  ws.onmessage = (e) => { try { frames.push(JSON.parse(String(e.data))) } catch {} }
}, 120_000)

afterAll(async () => {
  ws?.close()
  if (broker) { broker.kill("SIGTERM"); await broker.exited }
  if (process.env.MUX_TEST_KEEP_FIXTURE !== "1") rmSync(dir, { recursive: true, force: true })
  else console.log("fixture kept:", dir)
})

test("list → import → history in the chat, asleep; the first message resumes the copy in the same folder; the original is untouched", async () => {
  const listed = (await (await api("/sessions/importable?agent=claude")).json()) as any
  expect(listed.sessions.map((s: any) => s.id)).toEqual([ORIGINAL])
  expect(listed.sessions[0]).toMatchObject({ title: "Cart total rounding", cwd: project, gitBranch: "main", live: false })
  expect(JSON.stringify(listed)).not.toContain(transcripts)

  const res = await api("/sessions/import", { method: "POST", body: JSON.stringify({ agent: "claude", ids: [ORIGINAL] }) })
  expect(res.status).toBe(200)
  const [result] = ((await res.json()) as any).results
  expect(result).toMatchObject({ id: ORIGINAL, ok: true, name: "Cart total rounding" })
  const id = result.sessionId as string

  // Announced, in the conversation's own folder, asleep: nothing started yet.
  await waitFor("session_added", () => frames.some((f) => f.type === "session_added" && f.session?.id === id))
  const row = ((await (await api("/sessions")).json()) as any[]).find((s) => s.id === id)
  expect(row).toMatchObject({ workdir: project })
  expect(existsSync(STARTS) ? readFileSync(STARTS, "utf8") : "").toBe("")

  // Its history is in the chat already.
  const body = (await (await api(`/sessions/${id}/messages`)).json()) as any
  const log = (Array.isArray(body) ? body : body.entries ?? body.messages ?? []) as any[]
  expect(log.map((m) => [m.direction, m.text])).toEqual([
    ["inbound", "Why is the cart total off by one cent?"],
    ["outbound", "Rounding happens per line; round the total once."],
  ])

  // A copy under a new id beside the original, which is byte for byte what it was.
  const files = readdirSync(transcripts).filter((f) => f.endsWith(".jsonl"))
  const copy = files.find((f) => f !== `${ORIGINAL}.jsonl`)!.replace(/\.jsonl$/, "")
  expect(files.sort()).toEqual([`${ORIGINAL}.jsonl`, `${copy}.jsonl`].sort())
  expect(readFileSync(join(transcripts, `${ORIGINAL}.jsonl`), "utf8")).toBe(original)

  // The first message wakes it: Claude resumes the COPY, in the conversation's folder.
  send(id, "round it once then", "web-import-1")
  await waitFor("the reply", () => replies(id).includes("Fixture reply: round it once then"), 60_000)
  const starts = readFileSync(STARTS, "utf8").trim().split("\n")
  expect(starts.length).toBe(1)
  expect(starts[0]!.startsWith(`${project} `)).toBe(true)
  expect(starts[0]).toContain(`--resume=${copy}`)
  expect(starts[0]).not.toContain(ORIGINAL)

  // Offered once.
  expect(((await (await api("/sessions/importable?agent=claude")).json()) as any).sessions).toEqual([])
}, 90_000)


test("Codex: the copy goes into the session's own CODEX_HOME, history in the chat, and the first message resumes it there", async () => {
  const listed = (await (await api("/sessions/importable?agent=codex")).json()) as any
  expect(listed.sessions.map((s: any) => [s.id, s.title, s.cwd])).toEqual([[THREAD, "Dataloader speed", mlPlay]])
  const original = readFileSync(rolloutPath, "utf8")
  const [result] = ((await (await api("/sessions/import", { method: "POST", body: JSON.stringify({ agent: "codex", ids: [THREAD] }) })).json()) as any).results
  expect(result).toMatchObject({ id: THREAD, ok: true })
  const id = result.sessionId as string
  await waitFor("session_added", () => frames.some((f) => f.type === "session_added" && f.session?.id === id))
  const body = (await (await api(`/sessions/${id}/messages`)).json()) as any
  const log = (Array.isArray(body) ? body : body.entries ?? body.messages ?? []) as any[]
  expect(log.map((m) => [m.direction, m.text])).toEqual([["inbound", "Speed up the dataloader"], ["outbound", "Use 8 workers and pin memory."]])
  expect(existsSync(CX_STARTS)).toBe(false)

  send(id, "and the GPU?", "web-import-cx-1")
  await waitFor("Codex's reply", () => replies(id).length > 0, 60_000)
  const logged = readFileSync(CX_STARTS, "utf8").trim().split("\n")
  const starts = logged.filter((l) => l.startsWith("START ")).map((l) => l.split(" "))
  const rollouts = [...new Set(logged.filter((l) => l.startsWith("FILE ")).map((l) => l.slice(5)))]
  expect(starts.length).toBeGreaterThan(0)
  for (const [, pwd, codexHome] of starts) {
    expect(pwd).toBe(mlPlay)
    expect(codexHome!.startsWith(join(state, "agents", "codex"))).toBe(true)
  }
  // The copy was there before Codex started, under a new id; the user's own rollout is as it was.
  expect(rollouts.length).toBe(1)
  const copyId = /-([0-9a-f-]{36})\.jsonl$/.exec(rollouts[0]!)![1]!
  expect(copyId).not.toBe(THREAD)
  expect(readFileSync(rollouts[0]!, "utf8")).toContain(`"id":"${copyId}"`)
  expect(readFileSync(rolloutPath, "utf8")).toBe(original)
  const resumed = readFileSync(CX_TRACE, "utf8").split("\n").filter(Boolean).map((l) => JSON.parse(l)).find((m) => m.method === "thread/resume")
  expect(resumed?.params?.threadId).toBe(copyId)
  expect(((await (await api("/sessions/importable?agent=codex")).json()) as any).sessions).toEqual([])
}, 90_000)

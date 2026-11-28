// #169: importing a Claude Code conversation from this computer, through a real broker (throwaway state,
// MUX_TEST_BROKER=1) that runs the library's echo fixture as `claude`. The stub logs each start's folder and
// arguments, so the test sees the import resume the COPY, in the conversation's own folder, on its first message.
import { afterAll, beforeAll, expect, test } from "bun:test"
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, realpathSync, rmSync, writeFileSync } from "fs"
import { tmpdir } from "os"
import { join } from "path"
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
  const env: Record<string, string | undefined> = { ...process.env, MUX_HOME: muxHome, MUX_STATE_DIR: state, MUX_TEST_WORKDIR: join(muxHome, "workdir"), CLAUDE_CONFIG_DIR: config }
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


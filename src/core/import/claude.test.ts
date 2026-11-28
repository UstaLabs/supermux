import { describe, expect, test } from "bun:test"
import { mkdtempSync, mkdirSync, readFileSync, writeFileSync, existsSync, utimesSync } from "fs"
import { tmpdir } from "os"
import { join } from "path"
import { forkClaudeTranscript, liveClaudeSessionIds, readClaudeHistory, scanClaudeSessions } from "./claude"

const A = "11111111-1111-4111-8111-111111111111"
const B = "22222222-2222-4222-8222-222222222222"
const NEW = "33333333-3333-4333-8333-333333333333"

const line = (o: object) => JSON.stringify(o)
function transcript(id: string, cwd: string, extra: object[] = []) {
  return [
    line({ type: "session-owner", accountUuid: "acc-1", sessionId: id }),
    line({ type: "user", cwd, entrypoint: "cli", gitBranch: "main", isSidechain: false, sessionId: id, timestamp: "2026-11-01T10:00:00Z", message: { role: "user", content: "<command-name>/clear</command-name>" } }),
    line({ type: "user", cwd, entrypoint: "cli", gitBranch: "main", isSidechain: false, sessionId: id, timestamp: "2026-11-01T10:00:01Z", message: { role: "user", content: "Fix   the flaky\nupload test" } }),
    line({ type: "assistant", cwd, sessionId: id, timestamp: "2026-11-01T10:00:02Z", message: { id: "m1", role: "assistant", content: [{ type: "thinking", thinking: "hmm" }] } }),
    line({ type: "assistant", cwd, sessionId: id, timestamp: "2026-11-01T10:00:03Z", message: { id: "m1", role: "assistant", content: [{ type: "text", text: "Looking." }, { type: "tool_use", id: "t1", name: "Read", input: {} }] } }),
    line({ type: "user", cwd, sessionId: id, timestamp: "2026-11-01T10:00:04Z", message: { role: "user", content: [{ type: "tool_result", tool_use_id: "t1", content: "file" }] } }),
    line({ type: "assistant", cwd, sessionId: id, timestamp: "2026-11-01T10:00:05Z", message: { id: "m2", role: "assistant", content: [{ type: "text", text: "Fixed it." }] } }),
    ...extra.map(line),
  ].join("\n") + "\n"
}

function setup() {
  const root = mkdtempSync(join(tmpdir(), "imp-claude-"))
  const dir = join(root, "projects", "-work-app")
  mkdirSync(dir, { recursive: true })
  return { root, dir }
}

describe("scanClaudeSessions", () => {
  test("lists a conversation with its folder, branch, first prompt and the newest title", () => {
    const { root, dir } = setup()
    writeFileSync(join(dir, `${A}.jsonl`), transcript(A, "/work/app", [
      { type: "ai-title", aiTitle: "Flaky upload test", sessionId: A },
      { type: "user", cwd: "/work/app", gitBranch: "fix/upload", sessionId: A, timestamp: "2026-11-01T11:00:00Z", message: { role: "user", content: "thanks" } },
    ]))
    const [s] = scanClaudeSessions({ roots: [root] })
    expect(s).toMatchObject({ agent: "claude", id: A, cwd: "/work/app", title: "Flaky upload test", firstPrompt: "Fix the flaky upload test", gitBranch: "fix/upload", entrypoint: "cli", accountUuid: "acc-1" })
  })

  test("a name the user gave wins over Claude's; with neither, the first prompt is the title", () => {
    const { root, dir } = setup()
    writeFileSync(join(dir, `${A}.jsonl`), transcript(A, "/work/app", [{ type: "ai-title", aiTitle: "AI", sessionId: A }, { type: "custom-title", customTitle: "Mine", sessionId: A }]))
    writeFileSync(join(dir, `${B}.jsonl`), transcript(B, "/work/app"))
    const byId = Object.fromEntries(scanClaudeSessions({ roots: [root] }).map((s) => [s.id, s.title]))
    expect(byId).toEqual({ [A]: "Mine", [B]: "Fix the flaky upload test" })
  })

  test("leaves out skipped ids, hidden folders, sub-agent transcripts, old files and non-uuid names", () => {
    const { root, dir } = setup()
    writeFileSync(join(dir, `${A}.jsonl`), transcript(A, "/work/app"))
    writeFileSync(join(dir, `${B}.jsonl`), transcript(B, "/work/app"))
    writeFileSync(join(dir, "agent-x.jsonl"), transcript(A, "/work/app"))
    expect(scanClaudeSessions({ roots: [root], skip: (id) => id === A }).map((s) => s.id)).toEqual([B])
    expect(scanClaudeSessions({ roots: [root], hide: (cwd) => cwd === "/work/app" })).toEqual([])
    const old = new Date("2020-01-01")
    utimesSync(join(dir, `${B}.jsonl`), old, old)
    expect(scanClaudeSessions({ roots: [root], since: Date.parse("2025-01-01") }).map((s) => s.id)).toEqual([A])
    const side = setup()
    writeFileSync(join(side.dir, `${A}.jsonl`), line({ type: "user", cwd: "/w", isSidechain: true, sessionId: A, message: { role: "user", content: "x" } }) + "\n")
    expect(scanClaudeSessions({ roots: [side.root] })).toEqual([])
  })

  test("reads only head and tail of a large file, and a cached reading is reused while the file is unchanged", () => {
    const { root, dir } = setup()
    const filler = Array.from({ length: 4000 }, (_, i) => ({ type: "assistant", sessionId: A, message: { id: `f${i}`, content: [{ type: "text", text: "x".repeat(200) }] } }))
    writeFileSync(join(dir, `${A}.jsonl`), transcript(A, "/work/app", [...filler, { type: "custom-title", customTitle: "Late name", sessionId: A }]))
    const cache = new Map()
    expect(scanClaudeSessions({ roots: [root], cache })[0]?.title).toBe("Late name")
    expect(cache.size).toBe(1)
    expect(scanClaudeSessions({ roots: [root], cache })[0]?.title).toBe("Late name")
  })
})

describe("forkClaudeTranscript", () => {
  test("copies under the new id, rewrites only its own sessionId, keeps the original, and brings its folder", async () => {
    const { dir } = setup()
    const src = join(dir, `${A}.jsonl`)
    const original = transcript(A, "/work/app", [{ type: "user", sessionId: A, message: { role: "user", content: `mention ${A} in text` } }])
    writeFileSync(src, original)
    mkdirSync(join(dir, A, "tool-results"), { recursive: true })
    writeFileSync(join(dir, A, "tool-results", "r.txt"), "saved")
    const dest = mkdtempSync(join(tmpdir(), "imp-dest-"))
    const out = await forkClaudeTranscript(src, A, dest, NEW)
    const copy = readFileSync(out, "utf8")
    expect(out).toBe(join(dest, `${NEW}.jsonl`))
    expect(copy).not.toContain(`"sessionId":"${A}"`)
    expect(copy.split(`"sessionId":"${NEW}"`).length - 1).toBe(original.split(`"sessionId":"${A}"`).length - 1)
    expect(copy).toContain(`mention ${A} in text`)
    expect(readFileSync(src, "utf8")).toBe(original)
    expect(readFileSync(join(dest, NEW, "tool-results", "r.txt"), "utf8")).toBe("saved")
    expect(existsSync(`${out}.importing`)).toBe(false)
  })

  test("refuses ids that aren't Claude's", async () => {
    const { dir } = setup()
    await expect(forkClaudeTranscript(join(dir, "x.jsonl"), "../x", dir, NEW)).rejects.toThrow()
  })
})

describe("readClaudeHistory", () => {
  test("keeps what the user typed and one reply per answer; tool results, thinking and injected text are left out", async () => {
    const { dir } = setup()
    const p = join(dir, `${A}.jsonl`)
    writeFileSync(p, transcript(A, "/work/app"))
    const h = await readClaudeHistory(p)
    expect(h.turns.map((t) => [t.role, t.text])).toEqual([
      ["user", "Fix   the flaky\nupload test"],
      ["assistant", "Looking.\n\nFixed it."],
    ])
    expect(h.total).toBe(2)
  })

  test("keeps the first turn and the last N", async () => {
    const { dir } = setup()
    const p = join(dir, `${A}.jsonl`)
    const turns = Array.from({ length: 10 }, (_, i) => line({ type: "user", sessionId: A, timestamp: `2026-11-01T10:00:${String(i).padStart(2, "0")}Z`, message: { role: "user", content: `q${i}` } }))
    writeFileSync(p, turns.join("\n") + "\n")
    const h = await readClaudeHistory(p, 3)
    expect(h.turns.map((t) => t.text)).toEqual(["q0", "q7", "q8", "q9"])
    expect(h.total).toBe(10)
  })
})

test("liveClaudeSessionIds: only running processes' conversations", () => {
  const cfg = mkdtempSync(join(tmpdir(), "imp-live-"))
  mkdirSync(join(cfg, "sessions"))
  writeFileSync(join(cfg, "sessions", "10.json"), JSON.stringify({ pid: 10, sessionId: A }))
  writeFileSync(join(cfg, "sessions", "11.json"), JSON.stringify({ pid: 11, sessionId: B }))
  writeFileSync(join(cfg, "sessions", "12.json"), "{half")
  expect([...liveClaudeSessionIds([cfg, join(cfg, "missing")], (pid) => pid === 10)]).toEqual([A])
})

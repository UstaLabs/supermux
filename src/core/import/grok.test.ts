import { expect, test } from "bun:test"
import { existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, writeFileSync } from "fs"
import { tmpdir } from "os"
import { join } from "path"
import { forkGrokSession, grokRoot, readGrokHistory, scanGrokSessions } from "./grok"

const A = "01a168d7-dfe8-7fd3-852a-19ee9883f868"
const B = "01a168d7-eeee-7fd3-852a-19ee9883f868"
const NEW = "01a168d7-0169-7169-8169-000000000169"

function home() {
  const root = mkdtempSync(join(tmpdir(), "imp-grok-"))
  const add = (id: string, o: { cwd?: string; kind?: string; title?: string; active?: string } = {}) => {
    const cwd = o.cwd ?? "/work/app"
    const dir = join(root, "sessions", encodeURIComponent(cwd), id)
    mkdirSync(dir, { recursive: true })
    writeFileSync(join(dir, "summary.json"), JSON.stringify({ info: { id, cwd }, generated_title: o.title ?? "", session_kind: o.kind ?? "interactive", created_at: "2026-11-27T10:00:00Z", last_active_at: o.active ?? "2026-11-27T10:05:00Z", grok_home: root }))
    writeFileSync(join(dir, "chat_history.jsonl"), [
      { type: "system", content: "You are Grok" },
      { type: "user", content: [{ type: "text", text: "<context>injected</context>" }], synthetic_reason: "context" },
      { type: "user", content: [{ type: "text", text: "Fix the flaky test" }], prompt_index: 0 },
      { type: "reasoning", summary: [] },
      { type: "assistant", content: "Looking." },
      { type: "assistant", content: `Fixed in session ${id}.` },
    ].map((x) => JSON.stringify(x)).join("\n") + "\n")
    writeFileSync(join(dir, "updates.jsonl"), JSON.stringify({ sessionId: id }) + "\n")
    writeFileSync(join(dir, "updates.jsonl.lock"), "")
    return dir
  }
  return { root, add }
}

test("scanGrokSessions: interactive and headless sessions, newest first; sub-agents', skipped and hidden ones left out", () => {
  const h = home()
  h.add(A, { title: "Flaky test", active: "2026-11-27T10:05:00Z" })
  h.add(B, { kind: "headless", active: "2026-11-28T10:05:00Z" })
  h.add("01a168d7-ffff-7fd3-852a-19ee9883f868", { kind: "subagent" })
  expect(scanGrokSessions({ roots: [h.root] }).map((s) => [s.id, s.title, s.entrypoint])).toEqual([[B, "Fix the flaky test", "headless"], [A, "Flaky test", "interactive"]])
  expect(scanGrokSessions({ roots: [h.root], skip: (id) => id === B, hide: () => true })).toEqual([])
  expect(scanGrokSessions({ roots: [h.root], since: Date.parse("2026-11-28T00:00:00Z") }).map((s) => s.id)).toEqual([B])
})

test("forkGrokSession: the files under the new id in the session's own grok home; locks left behind; grok_home is the new one", () => {
  const h = home()
  const src = h.add(A)
  const before = readFileSync(join(src, "updates.jsonl"), "utf8")
  const target = join(mkdtempSync(join(tmpdir(), "imp-grok-home-")), ".grok")
  const out = forkGrokSession(src, A, target, "/work/app", NEW)
  expect(out).toBe(join(target, "sessions", encodeURIComponent("/work/app"), NEW))
  expect(readdirSync(out).sort()).toEqual(["chat_history.jsonl", "summary.json", "updates.jsonl"])
  expect(readFileSync(join(out, "updates.jsonl"), "utf8")).toBe(JSON.stringify({ sessionId: NEW }) + "\n")
  const summary = JSON.parse(readFileSync(join(out, "summary.json"), "utf8"))
  expect(summary.info.id).toBe(NEW)
  expect(summary.grok_home).toBe(target)
  expect(readFileSync(join(src, "updates.jsonl"), "utf8")).toBe(before)
  expect(existsSync(`${out}.importing`)).toBe(false)
})

test("readGrokHistory: what the user typed (not Grok's synthetic turns) and one reply per answer", () => {
  const h = home()
  expect(readGrokHistory(h.add(A)).turns.map((t) => [t.role, t.text])).toEqual([["user", "Fix the flaky test"], ["assistant", `Looking.\n\nFixed in session ${A}.`]])
})

test("grokRoot: GROK_HOME, else ~/.grok", () => {
  expect(grokRoot({ GROK_HOME: "/g" }, "/h")).toBe("/g")
  expect(grokRoot({}, "/h")).toBe(join("/h", ".grok"))
})

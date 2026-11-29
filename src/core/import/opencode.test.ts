import { describe, expect, test } from "bun:test"
import { Database } from "bun:sqlite"
import { mkdtempSync, readFileSync } from "fs"
import { tmpdir } from "os"
import { join } from "path"
import { forkOpencodeSession, opencodeDbPath, opencodeHistory, rewriteOpencodeExport, scanOpencodeSessions, type OpencodeRun } from "./opencode"

const S = "ses_ddc72c0afffeoV4vVOQlxPFNEi"
const exported = JSON.stringify({
  info: { id: S, directory: "/work/app", title: "New session - 2026-11-24T22:21:22.494Z", time: { created: 1, updated: 2 } },
  messages: [
    { info: { id: "msg_ddc72c0b1001AAAAAAAAAAAAAA", sessionID: S, role: "user", time: { created: 1795892789072 } }, parts: [{ id: "prt_ddc72c0b1002BBBBBBBBBBBBBB", messageID: "msg_ddc72c0b1001AAAAAAAAAAAAAA", sessionID: S, type: "text", text: "Remember OSPREY-3" }] },
    { info: { id: "msg_ddc72c0b1003CCCCCCCCCCCCCC", sessionID: S, role: "assistant", time: { created: 1795892790000 } }, parts: [{ type: "reasoning", text: "hm" }, { type: "text", text: "OK" }] },
  ],
})

test("rewriteOpencodeExport: every session, message and part id is new, keeping prefix and time part", () => {
  const { json, sessionId } = rewriteOpencodeExport(exported)
  expect(sessionId).not.toBe(S)
  expect(sessionId.startsWith("ses_ddc72c0afffe")).toBe(true)
  for (const old of [S, "msg_ddc72c0b1001AAAAAAAAAAAAAA", "prt_ddc72c0b1002BBBBBBBBBBBBBB"]) expect(json).not.toContain(old)
  const o = JSON.parse(json)
  expect(o.messages[0].parts[0].messageID).toBe(o.messages[0].info.id)
  expect(o.messages[0].info.sessionID).toBe(sessionId)
})

test("opencodeHistory: what the user typed and the text replies; reasoning left out", () => {
  expect(opencodeHistory(exported).turns.map((t) => [t.role, t.text])).toEqual([["user", "Remember OSPREY-3"], ["assistant", "OK"]])
})

test("forkOpencodeSession: export, new ids, import in the conversation's folder; a failed import says so", async () => {
  const calls: Array<[string[], string]> = []
  let importedFile = ""
  const run: OpencodeRun = async (args, cwd) => {
    calls.push([args, cwd])
    if (args[0] === "export") return { code: 0, stdout: exported, stderr: "Exporting session: x" }
    importedFile = readFileSync(args[1]!, "utf8")
    return { code: 0, stdout: `Imported session: ${JSON.parse(importedFile).info.id}`, stderr: "" }
  }
  const r = await forkOpencodeSession(run, S, "/work/app")
  expect(calls.map(([a, c]) => [a[0], c])).toEqual([["export", "/work/app"], ["import", "/work/app"]])
  expect(JSON.parse(importedFile).info.id).toBe(r.sessionId)
  expect(r.history.total).toBe(2)
  const failing: OpencodeRun = async (args) => (args[0] === "export" ? { code: 0, stdout: exported, stderr: "" } : { code: 1, stdout: "", stderr: "boom" })
  await expect(forkOpencodeSession(failing, S, "/w")).rejects.toThrow("opencode import failed: boom")
})

describe("scanOpencodeSessions", () => {
  test("top-level, not archived, newest first; titled by name, else the first thing typed", () => {
    const file = join(mkdtempSync(join(tmpdir(), "imp-oc-")), "opencode.db")
    const db = new Database(file)
    db.run("CREATE TABLE session (id TEXT, directory TEXT, title TEXT, parent_id TEXT, time_updated INTEGER, time_archived INTEGER, time_created INTEGER DEFAULT 1)")
    db.run("CREATE TABLE message (id TEXT, session_id TEXT, data TEXT)")
    db.run("CREATE TABLE part (id TEXT, message_id TEXT, session_id TEXT, time_created INTEGER, data TEXT)")
    const A = "ses_aaaaaaaaaaaaAAAAAAAAAAAAAA", B = "ses_bbbbbbbbbbbbBBBBBBBBBBBBBB", C = "ses_ccccccccccccCCCCCCCCCCCCCC", D = "ses_ddddddddddddDDDDDDDDDDDDDD"
    db.run("INSERT INTO session (id, directory, title, parent_id, time_updated, time_archived) VALUES (?, '/w/app', 'Cart rounding', NULL, 5, NULL)", [A])
    db.run("INSERT INTO session (id, directory, title, parent_id, time_updated, time_archived) VALUES (?, '/w/app', 'New session - 2026-11-24T22:21:22.494Z', NULL, 9, NULL)", [B])
    db.run("INSERT INTO session (id, directory, title, parent_id, time_updated, time_archived) VALUES (?, '/w/app', 'child', ?, 7, NULL)", [C, A])
    db.run("INSERT INTO session (id, directory, title, parent_id, time_updated, time_archived) VALUES (?, '/w/app', 'old', NULL, 8, 100)", [D])
    db.run("INSERT INTO message VALUES ('m1', ?, ?)", [B, JSON.stringify({ role: "user" })])
    db.run("INSERT INTO part VALUES ('p1', 'm1', ?, 1, ?)", [B, JSON.stringify({ type: "text", text: "Fix the nav" })])
    db.close()
    expect(scanOpencodeSessions({ dbs: [file] }).map((s) => [s.id, s.title])).toEqual([[B, "Fix the nav"], [A, "Cart rounding"]])
    expect(scanOpencodeSessions({ dbs: [file], skip: (id) => id === B, since: 6 })).toEqual([])
    expect(scanOpencodeSessions({ dbs: [file], hide: (cwd) => cwd === "/w/app" })).toEqual([])
  })

  test("opencodeDbPath follows XDG_DATA_HOME", () => {
    expect(opencodeDbPath({ XDG_DATA_HOME: "/x" }, "/h")).toBe(join("/x", "opencode", "opencode.db"))
    expect(opencodeDbPath({}, "/h")).toBe(join("/h", ".local", "share", "opencode", "opencode.db"))
  })
})

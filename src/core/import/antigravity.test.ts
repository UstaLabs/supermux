import { expect, test } from "bun:test"
import { Database } from "bun:sqlite"
import { existsSync, mkdirSync, mkdtempSync, readFileSync, writeFileSync } from "fs"
import { tmpdir } from "os"
import { join } from "path"
import { fileURLToPath, pathToFileURL } from "url"

/** A folder as it comes back from a file:// URL on this OS (C:\\work\\api on Windows). */
const back = (p: string) => fileURLToPath(pathToFileURL(p))
import { forkAntigravityConversation, scanAntigravitySessions } from "./antigravity"

const A = "abe2843c-2114-41f7-89ac-121ca7222d24"
const B = "bbe2843c-2114-41f7-89ac-121ca7222d24"
const NEW = "abe2843c-0169-4169-8169-000000000169"

function root() {
  const r = mkdtempSync(join(tmpdir(), "imp-agy-"))
  mkdirSync(join(r, "conversations"))
  mkdirSync(join(r, "brain", A, "scratch"), { recursive: true })
  writeFileSync(join(r, "brain", A, "scratch", "note.md"), "plan")
  const idx = new Database(join(r, "conversation_summaries.db"))
  idx.run("CREATE TABLE conversation_summaries (conversation_id TEXT, title TEXT, preview TEXT, last_modified_time TEXT, workspace_uris TEXT, parent_conversation_id TEXT, nesting_depth INTEGER)")
  const conv = (id: string) => {
    const db = new Database(join(r, "conversations", `${id}.db`))
    db.run("CREATE TABLE trajectory_meta (trajectory_id TEXT, cascade_id TEXT)")
    db.run("CREATE TABLE steps (idx INTEGER, metadata BLOB)")
    db.run("INSERT INTO trajectory_meta VALUES ('t1', ?)", [id])
    db.run("INSERT INTO steps VALUES (0, ?)", [Buffer.concat([Buffer.from([0x0a, 36]), Buffer.from(id), Buffer.from([0x12, 2, 0x68, 0x69])])])
    db.close()
  }
  return { r, idx, conv }
}

test("scanAntigravitySessions: top-level conversations with a database, by their first file:// workspace, newest first", () => {
  const { r, idx, conv } = root()
  conv(A); conv(B)
  idx.run("INSERT INTO conversation_summaries VALUES (?, 'Plan the API', '', '2026-11-27 10:00:00', ?, '', 0)", [A, JSON.stringify([pathToFileURL("/work/api").href])])
  idx.run("INSERT INTO conversation_summaries VALUES (?, '', 'fix login', '2026-11-28 10:00:00', ?, '', 0)", [B, JSON.stringify([pathToFileURL("/work/web").href])])
  idx.run("INSERT INTO conversation_summaries VALUES ('cbe2843c-2114-41f7-89ac-121ca7222d24', 'child', '', '2026-11-28 11:00:00', '[]', ?, 1)", [A])
  idx.run("INSERT INTO conversation_summaries VALUES ('dbe2843c-2114-41f7-89ac-121ca7222d24', 'no db', '', '2026-11-28 11:00:00', ?, '', 0)", [JSON.stringify([pathToFileURL("/work/x").href])])
  idx.close()
  expect(scanAntigravitySessions({ roots: [r] }).map((s) => [s.id, s.title, s.cwd])).toEqual([[B, "fix login", back("/work/web")], [A, "Plan the API", back("/work/api")]])
  expect(scanAntigravitySessions({ roots: [r], skip: (id) => id === B, hide: (c) => c === back("/work/api") })).toEqual([])
})

test("forkAntigravityConversation: a copy beside the original with the new id everywhere, and its brain folder", () => {
  const { r, idx, conv } = root()
  idx.close()
  conv(A)
  const original = readFileSync(join(r, "conversations", `${A}.db`))
  const out = forkAntigravityConversation(r, A, NEW)
  expect(out).toBe(join(r, "conversations", `${NEW}.db`))
  const copy = new Database(out, { readonly: true })
  expect(copy.query("SELECT cascade_id FROM trajectory_meta").get()).toEqual({ cascade_id: NEW })
  const blob = (copy.query("SELECT metadata FROM steps").get() as { metadata: Uint8Array }).metadata
  copy.close()
  expect(Buffer.from(blob).includes(Buffer.from(NEW))).toBe(true)
  expect(Buffer.from(blob).includes(Buffer.from(A))).toBe(false)
  expect(readFileSync(join(r, "conversations", `${A}.db`)).equals(original)).toBe(true)
  expect(readFileSync(join(r, "brain", NEW, "scratch", "note.md"), "utf8")).toBe("plan")
  expect(existsSync(`${out}.importing`)).toBe(false)
})

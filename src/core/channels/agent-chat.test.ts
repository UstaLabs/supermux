import { expect, test } from "bun:test"
import { openDb, runMigrations } from "../storage/db"
import { MIGRATIONS } from "../storage/migrations"
import { MessageStore } from "../session-manager/messages"
import { appendAgentNote } from "./agent-chat"

test("a note in the Agent's chat is stored with its room card AND broadcast live (the log never mirrors outbound web rows)", () => {
  const db = openDb(":memory:"); runMigrations(db, MIGRATIONS)
  db.run("INSERT INTO sessions (id, name, status, agent, workdir, created_at) VALUES ('s1', 'Miso', 'active', 'claude', '/w', '2026-12-02T00:00:00Z')")
  const log = new MessageStore(db)
  // The broker's own mirror rule (main.ts): outbound web rows are NOT re-broadcast by the append listener.
  const frames: any[] = []
  log.on("append", (sessionId, entry) => { if (!(entry.direction === "outbound" && entry.channel === "web")) frames.push({ type: "message_append", session: sessionId, entry }) })
  const card = { kind: "draft" as const, room_id: "r_1", room_name: "Ahmet", service: "whatsapp" as const, draft_id: "d_1" }
  appendAgentNote(log, (f) => frames.push(f), "s1", "Draft d_1 in Ahmet is waiting for the owner.", card)
  expect(frames).toHaveLength(1)
  expect(frames[0]).toMatchObject({ type: "message_append", session: "s1", entry: { direction: "outbound", room_card: card } })
  expect(log.get("s1").find((m) => m.room_card?.kind === "draft")?.room_card).toEqual(card)
})

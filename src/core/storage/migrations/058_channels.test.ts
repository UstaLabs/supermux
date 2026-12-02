import { expect, test } from "bun:test"
import { openDb, runMigrations } from "../db"
import { MIGRATIONS } from "./index"

test("058: the Channels tables exist, and a room message cannot be stored twice by its service id", () => {
  const db = openDb(":memory:"); runMigrations(db, MIGRATIONS)
  const actor = JSON.stringify({ kind: "system", why: "test" })
  db.run(`INSERT INTO channel_accounts (id, service, how, label, owner, created_at, created_by, updated_at, updated_by)
          VALUES ('a_1','loopback','loopback','Test','owner','t',?, 't', ?)`, [actor, actor])
  db.run(`INSERT INTO channel_rooms (id, handle, account_id, name, kind, chat_ref, agent, looks, may, who, joined_at, owner, created_at, created_by, updated_at, updated_by)
          VALUES ('r_1','ev','a_1','Ev','group','chat-1','s1','mention','ask','everyone','t','owner','t',?,'t',?)`, [actor, actor])
  const msg = db.query(`INSERT INTO channel_messages (id, room_id, ext_id, seq, at, sender_ref, sender_name, state) VALUES (?, 'r_1', ?, ?, 't', 'x', 'X', 'context')`)
  msg.run("m_1", "e1", 1)
  expect(() => msg.run("m_2", "e1", 2)).toThrow()
  msg.run("m_3", null, 3); msg.run("m_4", null, 4) // in-flight sends have no service id yet
  // Removing the account removes its rooms and their history.
  db.run("DELETE FROM channel_accounts WHERE id = 'a_1'")
  expect(db.query("SELECT COUNT(*) AS n FROM channel_messages").get()).toEqual({ n: 0 })
})

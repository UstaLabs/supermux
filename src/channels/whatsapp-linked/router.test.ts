// #184 Inbound WhatsApp through the REAL Channels router: the golden wire lines the Go converter writes
// (sidecars/whatsapp/testdata/events, made-up numbers) are replayed by a fake sidecar into WhatsAppConnector, which is
// registered with ChannelsCore. This is the "mention / reply wakes the Agent" half of the e2e, which cannot be driven
// live without a person writing from the phone (the sidecar never receives its own sends).
import { afterAll, afterEach, describe, expect, test } from "bun:test"
import { mkdtempSync, readFileSync, rmSync } from "node:fs"
import { tmpdir } from "node:os"
import { join } from "node:path"
import { openDb, runMigrations } from "../../core/storage/db"
import { MIGRATIONS } from "../../core/storage/migrations"
import { ChannelsCore, type ChannelsPorts, type SessionInfo } from "../../core/channels/core"
import type { RoomCard } from "../../core/channels/api"
import type { Actor } from "../../core/channels/types"
import { WhatsAppConnector } from "./connector"

const OWNER: Actor = { kind: "owner", user: "owner", device: "test" }
const GOLDEN = join(import.meta.dir, "..", "..", "..", "sidecars", "whatsapp", "testdata", "events")
const FAKE = join(import.meta.dir, "testing", "fake-sidecar.ts")
const SELF = "15550000001@s.whatsapp.net"
const GROUP = "120363000000000001@g.us"
const dirs: string[] = []
const live: Array<{ stop(): Promise<void> }> = []
afterEach(async () => { while (live.length) await live.pop()!.stop() })
afterAll(() => { for (const d of dirs) rmSync(d, { recursive: true, force: true }) })

function golden(name: string, account: string, agentExt: string): unknown {
  const raw = readFileSync(join(GOLDEN, `${name}.json`), "utf8").replaceAll("a_test", account).replaceAll("AGENT_EXT", agentExt)
  const line = JSON.parse(raw)
  if (line.data.message) line.data.message.at = new Date().toISOString() // nothing older than a room is read
  if (line.data.at) line.data.at = new Date().toISOString()
  return line
}

async function setup(ownIdentity: boolean) {
  const db = openDb(":memory:"); runMigrations(db, MIGRATIONS)
  const dir = mkdtempSync(join(tmpdir(), "wa-router-")); dirs.push(dir)
  const sessions = new Map<string, SessionInfo>([["s-miso", { id: "s-miso", name: "Miso", isAgent: true }]])
  const wakes: Array<{ agent: string; text: string; card: RoomCard }> = []
  const ports: ChannelsPorts = {
    sessions: { get: (id) => sessions.get(id) ?? null, agents: () => [...sessions.values()] },
    wake: async (agent, text, card) => { wakes.push({ agent, text, card }); return { handed: true, turn: Promise.resolve() } },
    note: () => {}, broadcast: () => {}, needsYou: () => {}, clearNeedsYou: () => {},
    secrets: { get: async () => undefined, put: async () => {}, delete: async () => {} },
    files: { put: async () => "f1", path: async () => null },
    dataDir: dir, ownerName: () => "Ahmet", log: { info: () => {}, error: () => {} },
  }
  const core = new ChannelsCore(db, ports, { batchMs: 0 })
  const shim = join(dir, "supermux-wa")
  await Bun.write(shim, `#!/bin/sh\nexec "${process.execPath}" "${FAKE}" "$@"\n`)
  Bun.spawnSync(["chmod", "+x", shim])
  const wa = new WhatsAppConnector({ stateDir: dir, binary: { ok: true, path: shim, manifest: null } })
  live.push(wa)
  core.register(wa)
  await core.start({ tickMs: 0 })
  // "linked" in the store path makes the fake report a linked, connected device
  const acc = await core.createAccount({ service: "whatsapp", how: "linked_number", label: "Test", own_identity: ownIdentity, config: { store: join(dir, "linked.db") } }, OWNER)
  if (!acc.ok) throw new Error(acc.error)
  const emit = (line: unknown) => (wa as any).proc.request("emit", { line })
  return { core, wakes, account: acc.value.id, emit }
}

describe.skipIf(process.platform === "win32")("WhatsApp inbound through the Channels router (golden wire lines)", () => {
  test("own number, self-chat: the owner's chatter is context; a reply to the Agent and the trigger word wake it", async () => {
    const t = await setup(true)
    const room = t.core.createRoom({ account_id: t.account, chat_ref: SELF, kind: "direct", agent: "s-miso", name: "Notes", looks: "mention", may: "send" }, OWNER)
    if (!room.ok) throw new Error(room.error)
    const sent = await t.core.agentOp("s-miso", "room_send", { room: room.value.handle, text: "Shall I book the table?" })
    expect(sent.ok).toBe(true)
    const agentExt = t.core.store.messages(room.value.id).at(-1)!.ext_id!
    expect(agentExt).toBe("3EB0FAKE0")

    await t.emit(golden("self_plain", t.account, agentExt)); await t.core.idle()
    expect(t.wakes).toHaveLength(0)
    await t.emit(golden("self_reply_to_agent", t.account, agentExt)); await t.core.idle()
    expect(t.wakes).toHaveLength(1)
    expect(t.wakes[0]!.text).toContain("yes, book it")
    await t.emit(golden("self_trigger", t.account, agentExt)); await t.core.idle()
    expect(t.wakes).toHaveLength(2)
    expect(t.wakes[1]!.text).toContain("trigger word")
  })

  test("spare number, group: a native mention of the account's LID and a reply to the Agent wake; the name typed as text does not", async () => {
    const t = await setup(false)
    const room = t.core.createRoom({ account_id: t.account, chat_ref: GROUP, kind: "group", agent: "s-miso", name: "Family", looks: "mention", may: "send" }, OWNER)
    if (!room.ok) throw new Error(room.error)
    await t.core.agentOp("s-miso", "room_send", { room: room.value.handle, text: "I'm here" })
    const agentExt = t.core.store.messages(room.value.id).at(-1)!.ext_id!

    await t.emit(golden("group_name_in_text", t.account, agentExt)); await t.core.idle()
    expect(t.wakes).toHaveLength(0)
    await t.emit(golden("group_mention_self", t.account, agentExt)); await t.core.idle()
    expect(t.wakes).toHaveLength(1)
    expect(t.wakes[0]!.text).toContain("@mentioned you")
    await t.emit(golden("group_reply_to_agent", t.account, agentExt)); await t.core.idle()
    expect(t.wakes).toHaveLength(2)

    // edits, reactions and deletes land on the stored messages
    await t.emit(golden("group_edit", t.account, agentExt))
    await t.emit(golden("group_reaction", t.account, agentExt)); await t.core.idle()
    const msgs = t.core.store.messages(room.value.id)
    const named = msgs.find((m) => m.ext_id === "3EB0GROUP1")!
    expect(named.text).toContain("(edited)")
    expect(msgs.find((m) => m.ext_id === agentExt)!.reactions.map((r) => r.emoji)).toEqual(["❤️"])
    await t.emit(golden("group_delete", t.account, agentExt)); await t.core.idle()
    expect(t.core.store.messages(room.value.id).find((m) => m.ext_id === "3EB0GROUP1")!.deleted).not.toBeNull()
  })

  test("a chat that is not a room is dropped unread", async () => {
    const t = await setup(false)
    await t.emit(golden("dm_voice", t.account, "x")); await t.core.idle()
    expect(t.core.store.db.query("SELECT COUNT(*) AS n FROM channel_messages").get()).toEqual({ n: 0 })
  })
})

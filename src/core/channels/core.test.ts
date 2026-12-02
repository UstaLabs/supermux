import { afterAll, beforeEach, describe, expect, test } from "bun:test"
import { mkdtempSync, rmSync, writeFileSync } from "node:fs"
import { tmpdir } from "node:os"
import { join } from "node:path"
import { openDb, runMigrations } from "../storage/db"
import { MIGRATIONS } from "../storage/migrations"
import type { RoomCard } from "./api"
import { assertVaultId } from "../../../packages/supermux-core/src/accounts/vault.js"
import { ChannelsCore, exitCodeFor, type ChannelsPorts, type SessionInfo } from "./core"
import { LoopbackConnector } from "./loopback"
import type { Actor } from "./types"

const OWNER: Actor = { kind: "owner", user: "owner", device: "test" }
const dirs: string[] = []
afterAll(() => { for (const d of dirs) rmSync(d, { recursive: true, force: true }) })

function setup(opts: { now?: () => Date } = {}) {
  const db = openDb(":memory:"); runMigrations(db, MIGRATIONS)
  const dir = mkdtempSync(join(tmpdir(), "channels-test-")); dirs.push(dir)
  const sessions = new Map<string, SessionInfo>([
    ["s-miso", { id: "s-miso", name: "Miso", isAgent: true }],
    ["s-nova", { id: "s-nova", name: "Nova", isAgent: true }],
    ["s-worker", { id: "s-worker", name: "Worker", isAgent: false }],
  ])
  const wakes: Array<{ agent: string; text: string; card: RoomCard }> = []
  const notes: Array<{ agent: string; text: string; card: RoomCard }> = []
  const needs: Array<{ key: string; title: string; open?: string }> = []
  const cleared: string[] = []
  const frames: Array<{ type: string }> = []
  const secrets = new Map<string, string>()
  const files = new Map<string, { path: string; name: string; mime?: string }>()
  let turnEnd: () => void = () => {}
  const ports: ChannelsPorts = {
    sessions: { get: (id) => sessions.get(id) ?? null, agents: () => [...sessions.values()].filter((s) => s.isAgent) },
    wake: async (agent, text, card) => { wakes.push({ agent, text, card }); return { handed: true, turn: new Promise<void>((r) => { turnEnd = r }) } },
    note: (agent, text, card) => { notes.push({ agent, text, card }) },
    broadcast: (f) => { frames.push(f) },
    needsYou: (n) => { needs.push(n) },
    clearNeedsYou: (k) => { cleared.push(k) },
    // The real port is fileVault: the same id rule, so a bad key fails here too.
    secrets: { get: async (k) => secrets.get(k), put: async (k, v) => { assertVaultId(k); secrets.set(k, v) }, delete: async (k) => { secrets.delete(k) } },
    files: {
      put: async (path, meta) => { const id = `f${files.size + 1}`; files.set(id, { path, name: meta.name ?? "file", mime: meta.mime }); return id },
      path: async (id) => files.get(id) ?? null,
    },
    dataDir: dir,
    ownerName: () => "Ahmet",
    log: { info: () => {}, error: () => {} },
  }
  const core = new ChannelsCore(db, ports, { batchMs: 0, ...(opts.now ? { now: opts.now } : {}) })
  const lb = new LoopbackConnector(opts.now)
  core.register(lb)
  return { core, lb, wakes, notes, needs, cleared, frames, secrets, files, dir, endTurn: () => turnEnd() }
}

async function withRoom(t: ReturnType<typeof setup>, room: Partial<Parameters<ChannelsCore["createRoom"]>[0]> = {}, account: { how?: "loopback" | "bot"; own_identity?: boolean } = {}) {
  await t.core.start({ tickMs: 0 })
  const acc = await t.core.createAccount({ service: "loopback", how: "loopback", label: "Spare", own_identity: account.own_identity ?? false, config: { chats: [{ chat_ref: "g1", name: "Ev 🏠", kind: "group", people_count: 5, last_activity: null }] }, secrets: { token: "s3cret" } }, OWNER)
  if (!acc.ok) throw new Error(acc.error)
  const r = t.core.createRoom({ account_id: acc.value.id, chat_ref: "g1", agent: "s-miso", name: "Ev 🏠", kind: "group", ...room }, OWNER)
  if (!r.ok) throw new Error(r.error)
  return { account: acc.value.id, room: r.value }
}

describe("accounts and rooms", () => {
  test("secrets go to the secret store, never to rows or the snapshot", async () => {
    const t = setup()
    const { account } = await withRoom(t)
    expect([...t.secrets.values()]).toEqual(["s3cret"])
    expect(JSON.stringify(t.core.snapshot())).not.toContain("s3cret")
    expect(JSON.stringify(t.core.snapshot())).not.toContain("\"config\"")
    expect(t.core.snapshot().accounts[0]!.status).toBe("connected")
    expect(t.core.snapshot().capabilities[account]!.edit.window_sec).toBe(900)
  })
  test("a room takes safe defaults and only Agents get rooms", async () => {
    const t = setup()
    const { account, room } = await withRoom(t)
    expect(room).toMatchObject({ handle: "ev", looks: "mention", may: "ask", who: "everyone" })
    const w = t.core.createRoom({ account_id: account, chat_ref: "g2", agent: "s-worker" }, OWNER)
    expect(w).toMatchObject({ ok: false, code: "not_an_agent" })
  })
  test("the picker lists chats and marks the ones already rooms", async () => {
    const t = setup()
    const { account, room } = await withRoom(t)
    const c = await t.core.chats(account)
    expect(c.ok && c.value).toEqual([{ chat_ref: "g1", name: "Ev 🏠", kind: "group", people_count: 5, last_activity: null, room_id: room.id }])
  })
})

describe("router", () => {
  let t: ReturnType<typeof setup>
  beforeEach(() => { t = setup() })

  test("chatter is stored but doesn't wake; a native mention wakes with context", async () => {
    const { account, room } = await withRoom(t)
    t.lb.inject(account, "g1", { text: "Anyone buying bread?", sender: { ref: "ayse", name: "Ayşe", is_self: false } })
    t.lb.inject(account, "g1", { text: "@Miso add milk", sender: { ref: "ayse", name: "Ayşe", is_self: false }, mentions: [{ ref: "self", is_self: true }] })
    await t.core.idle()
    expect(t.wakes).toHaveLength(1)
    expect(t.wakes[0]!.agent).toBe("s-miso")
    expect(t.wakes[0]!.text).toContain("Room message · Ev 🏠 (Loopback · Spare) · you may: ask first")
    expect(t.wakes[0]!.text).toContain("Ayşe")
    expect(t.wakes[0]!.text).toContain("@mentioned you")
    expect(t.wakes[0]!.text).toContain("Before it: Ayşe")
    expect(t.wakes[0]!.text).toContain("supermux room send ev --reply m_")
    expect(t.wakes[0]!.card.kind).toBe("woke")
    const read = await t.core.agentOp("s-miso", "room_read", { room: "ev" })
    const msgs = (read.ok && (read.value.json as any).messages) as any[]
    expect(msgs.map((m) => m.state)).toEqual(["not_mentioned", "woke"])
    // Ahmet, 2 Dec: the Agent sees each sender's platform id (here Loopback's raw ref) next to the name.
    expect(msgs[0].from.id).toBe("ayse")
    expect(room.id).toBeTruthy()
  })

  test("nothing outside a room is read", async () => {
    const { account } = await withRoom(t)
    t.lb.inject(account, "other-chat", { text: "secret", sender: { ref: "x", name: "X", is_self: false } })
    await t.core.idle()
    expect(t.core.store.db.query("SELECT COUNT(*) AS n FROM channel_messages").get()).toEqual({ n: 1 - 1 })
    expect(t.wakes).toHaveLength(0)
  })

  test("on the owner's own identity, @mention is his; the trigger word and replies wake", async () => {
    const { account } = await withRoom(t, {}, { own_identity: true })
    t.lb.inject(account, "g1", { text: "@Ahmet call me", sender: { ref: "m", name: "Mom", is_self: false }, mentions: [{ ref: "self", is_self: true }] })
    t.lb.inject(account, "g1", { text: "Miso, what's for dinner?", sender: { ref: "m", name: "Mom", is_self: false } })
    await t.core.idle()
    expect(t.wakes).toHaveLength(1)
    expect(t.wakes[0]!.text).toContain("used your trigger word")
    const read = await t.core.agentOp("s-miso", "room_read", { room: "ev" })
    const msgs = (read.ok && (read.value.json as any).messages) as any[]
    expect(msgs[0].mentions).toEqual([{ name: "", you: false, owner: true }])
  })

  test("edits, deletes and reactions from the service update the stored message", async () => {
    const { account } = await withRoom(t)
    const ext = t.lb.inject(account, "g1", { text: "typo", sender: { ref: "a", name: "A", is_self: false } })
    t.lb.injectEdit(account, "g1", ext, "fixed")
    t.lb.injectReaction(account, "g1", ext, "👍")
    await t.core.idle()
    let m = t.core.store.messages(t.core.store.rooms()[0]!.id)[0]!
    expect(m.text).toBe("fixed"); expect(m.edited?.old_text).toBe("typo"); expect(m.reactions[0]!.emoji).toBe("👍")
    t.lb.injectDelete(account, "g1", ext); await t.core.idle()
    m = t.core.store.messages(t.core.store.rooms()[0]!.id)[0]!
    expect(m.deleted).not.toBeNull()
  })

  test("batches messages arriving together into one wake", async () => {
    const t2 = setup()
    ;(t2.core as any).batchMs = 20
    const { account } = await withRoom(t2, { looks: "every" })
    t2.lb.inject(account, "g1", { text: "one", sender: { ref: "a", name: "A", is_self: false } })
    t2.lb.inject(account, "g1", { text: "two", sender: { ref: "a", name: "A", is_self: false } })
    await t2.core.idle()
    await Bun.sleep(60)
    expect(t2.wakes).toHaveLength(1)
    expect(t2.wakes[0]!.text).toContain("one")
    expect(t2.wakes[0]!.text).toContain("two")
  })
})

describe("room send", () => {
  test("ask first makes a draft; the owner edits and sends it; the Agent hears", async () => {
    const t = setup()
    const { account } = await withRoom(t)
    const ext = t.lb.inject(account, "g1", { text: "@Miso milk", sender: { ref: "a", name: "Ayşe", is_self: false }, mentions: [{ ref: "s", is_self: true }] })
    await t.core.idle()
    const woke = t.core.store.messageByExt(t.core.store.rooms()[0]!.id, ext)!
    const r = await t.core.agentOp("s-miso", "room_send", { room: "ev", text: "Added milk", reply: woke.id })
    expect(r.ok && r.value.json).toMatchObject({ status: "draft" })
    expect(t.lb.sent).toHaveLength(0)
    expect(t.needs.at(-1)!.key).toMatch(/^draft:d_/)
    const draftId = (r.ok && (r.value.json as any).draft) as string
    const sent = await t.core.draftSend(draftId, "Added milk and oranges", OWNER)
    expect(sent.ok).toBe(true)
    expect(t.lb.sent[0]!.text).toBe("Added milk and oranges\n— Miso (AI)")
    expect(t.lb.sent[0]!.reply_to).toBe(ext)
    expect(t.cleared).toContain(`draft:${draftId}`)
    expect(t.wakes.at(-1)!.text).toBe(`Ahmet sent your draft ${draftId} in Ev 🏠 (they edited it: "Added milk and oranges")`)
    expect(await t.core.draftSend(draftId, undefined, OWNER)).toMatchObject({ ok: false, code: "draft_closed" })
    // The service's echo of our own send is not stored twice.
    t.lb.inject(account, "g1", { text: "Added milk and oranges\n— Miso (AI)", sender: { ref: "self", name: "me", is_self: true } })
    await t.core.idle()
    expect(t.core.store.messages(t.core.store.rooms()[0]!.id).filter((m) => m.from.agent)).toHaveLength(1)
  })

  test("read only refuses (exit 4), other Agents' rooms don't exist (exit 3), workers have none (exit 4)", async () => {
    const t = setup()
    await withRoom(t, { may: "never" })
    const ro = await t.core.agentOp("s-miso", "room_send", { room: "ev", text: "1" })
    expect(ro).toMatchObject({ ok: false, code: "read_only" })
    expect(exitCodeFor((ro as any).code)).toBe(4)
    const nf = await t.core.agentOp("s-nova", "room_read", { room: "ev" })
    expect(nf).toMatchObject({ ok: false, code: "not_found" })
    expect(exitCodeFor((nf as any).code)).toBe(3)
    expect(await t.core.agentOp("s-worker", "room_ls", {})).toMatchObject({ ok: false, code: "not_an_agent" })
    const raw = await t.core.agentOp("s-miso", "room_send", { room: "+90 555 123 45 67", text: "hi" })
    expect(raw).toMatchObject({ ok: false, code: "not_found" })
  })

  test("send on its own goes out; edit within the window; replace and withdraw drafts", async () => {
    let now = new Date("2026-12-02T10:00:00Z")
    const t = setup({ now: () => now })
    await withRoom(t, { may: "send" })
    const s = await t.core.agentOp("s-miso", "room_send", { room: "ev", text: "hello" })
    expect(s.ok && s.value.json).toMatchObject({ status: "sent", signed: true })
    const mid = (s.ok && (s.value.json as any).message) as string
    const e = await t.core.agentOp("s-miso", "room_send", { room: "ev", text: "hello!", edit: mid })
    expect(e.ok).toBe(true)
    expect(t.lb.sent[0]!.edited).toBe("hello!")
    now = new Date("2026-12-02T11:00:00Z")
    expect(await t.core.agentOp("s-miso", "room_send", { room: "ev", text: "x", edit: mid })).toMatchObject({ ok: false, code: "window_closed" })
    expect(t.notes.some((n) => n.card.kind === "sent")).toBe(true)
  })

  test("drafts can be replaced and withdrawn by their Agent, and expire after 24 h", async () => {
    let now = new Date("2026-12-02T10:00:00Z")
    const t = setup({ now: () => now })
    await withRoom(t)
    const d1 = await t.core.agentOp("s-miso", "room_send", { room: "ev", text: "v1" })
    const id1 = (d1.ok && (d1.value.json as any).draft) as string
    expect((await t.core.agentOp("s-miso", "room_send", { room: "ev", text: "v2", replace: id1 })).ok).toBe(true)
    expect(t.core.store.draft(id1)!.text).toBe("v2")
    expect((await t.core.agentOp("s-miso", "room_send", { room: "ev", withdraw: id1 })).ok).toBe(true)
    expect(await t.core.agentOp("s-miso", "room_send", { room: "ev", text: "v3", replace: id1 })).toMatchObject({ code: "draft_closed" })
    const d2 = await t.core.agentOp("s-miso", "room_send", { room: "ev", text: "later" })
    const id2 = (d2.ok && (d2.value.json as any).draft) as string
    now = new Date("2026-12-03T10:00:01Z")
    await t.core.tick()
    expect(t.core.store.draft(id2)!.state).toBe("expired")
    expect(t.wakes.at(-1)!.text).toContain("expired unsent")
  })

  test("rate limit protects linked numbers; files are checked against the service", async () => {
    const t = setup()
    await t.core.start({ tickMs: 0 })
    const acc = await t.core.createAccount({ service: "loopback", how: "loopback", label: "L", config: { capabilities: { send_rate: { per_minute: 2 }, files: { kinds: ["photo"], max_bytes: 10 } } } }, OWNER)
    if (!acc.ok) throw new Error()
    t.core.createRoom({ account_id: acc.value.id, chat_ref: "g1", agent: "s-miso", name: "R", may: "send" }, OWNER)
    expect((await t.core.agentOp("s-miso", "room_send", { room: "r", text: "1" })).ok).toBe(true)
    expect((await t.core.agentOp("s-miso", "room_send", { room: "r", text: "2" })).ok).toBe(true)
    expect(await t.core.agentOp("s-miso", "room_send", { room: "r", text: "3" })).toMatchObject({ ok: false, code: "rate_limited" })
    const p = join(t.dir, "doc.pdf"); writeFileSync(p, "x".repeat(50))
    t.files.set("fdoc", { path: p, name: "doc.pdf", mime: "application/pdf" })
    expect(await t.core.agentOp("s-miso", "room_send", { room: "r", text: "see", files: ["fdoc"] })).toMatchObject({ ok: false, code: "unsupported" })
  })

  test("the owner's composer ignores may, and wakes the Agent only by replying to it", async () => {
    const t = setup()
    const { room } = await withRoom(t, { may: "never", looks: "every" })
    const o = await t.core.ownerSend(room.id, { text: "hi family" }, OWNER)
    expect(o.ok).toBe(true)
    expect(t.lb.sent[0]!.text).toBe("hi family")
    expect(t.wakes).toHaveLength(0)
  })

  test("a logged-out account refuses sends and asks the owner to re-link", async () => {
    const t = setup()
    const { account } = await withRoom(t, { may: "send" })
    t.lb.setFailure(account, { code: "logged_out", message: "Client outdated (405)" })
    await t.core.idle()
    expect(t.needs.some((n) => n.key === `account:${account}`)).toBe(true)
    expect(await t.core.agentOp("s-miso", "room_send", { room: "ev", text: "x" })).toMatchObject({ ok: false, code: "account_logged_out" })
  })
})

describe("requests", () => {
  test("a stranger on a bot account becomes a request; approve creates a direct room and wakes the Agent", async () => {
    const t = setup()
    await t.core.start({ tickMs: 0 })
    const acc = await t.core.createAccount({ service: "loopback", how: "loopback", label: "Bot" }, OWNER)
    if (!acc.ok) throw new Error()
    // Loopback stands in for a bot account here.
    t.core.store.updateAccount(acc.value.id, { how: "bot" }, OWNER)
    t.lb.addChat(acc.value.id, { chat_ref: "dm-1", name: "Deniz", kind: "direct", people_count: 2, last_activity: null })
    t.lb.inject(acc.value.id, "dm-1", { text: "hi, can I ask something?", sender: { ref: "u1", name: "Deniz", is_self: false } })
    await t.core.idle()
    const reqs = t.core.snapshot().requests
    expect(reqs).toHaveLength(1)
    expect(t.wakes).toHaveLength(0) // the Agent never sees the stranger's text first
    expect(t.needs.at(-1)!.title).toContain("Deniz")
    const ap = await t.core.requestApprove(reqs[0]!.id, "s-nova", OWNER)
    expect(ap.ok).toBe(true)
    expect(t.wakes).toHaveLength(1)
    expect(t.wakes[0]!.agent).toBe("s-nova")
    expect(t.wakes[0]!.text).toContain("hi, can I ask something?")
  })
})

describe("summaries", () => {
  test("the broker runs the schedule, wakes the Agent, and closes the run when its turn ends", async () => {
    let now = new Date(2026, 11, 2, 10, 0)
    const t = setup({ now: () => now })
    const { account, room } = await withRoom(t, { looks: "schedule", summary_at: ["18:00"], may: "never" })
    t.lb.inject(account, "g1", { text: "Your appointment moved to Thursday", sender: { ref: "c", name: "Clinic", is_self: false } })
    await t.core.idle()
    expect(t.wakes).toHaveLength(0)
    now = new Date(2026, 11, 2, 18, 0, 30)
    await t.core.tick()
    expect(t.wakes).toHaveLength(1)
    expect(t.wakes[0]!.text).toContain("Summary due · Ev 🏠")
    expect(t.wakes[0]!.card.kind).toBe("summary")
    t.endTurn(); await Bun.sleep(5)
    expect(t.core.store.lastRun(room.id)!.state).toBe("done")
    expect(t.core.store.messages(room.id)[0]!.state).toBe("in_summary")
    await t.core.tick()
    expect(t.wakes).toHaveLength(1)
  })
})

describe("contract v2", () => {
  test("setChats tells the connector which chats are rooms; a moved chat keeps its room", async () => {
    const t = setup()
    const { account, room } = await withRoom(t)
    expect(t.lb.roomChats.get(account)).toEqual(["g1"])
    t.lb.emitEvent({ type: "chat_moved", account, from: "g1", to: "g1-super" })
    await t.core.idle()
    expect(t.core.store.room(room.id)!.chat_ref).toBe("g1-super")
    expect(t.lb.roomChats.get(account)).toEqual(["g1-super"])
    t.core.deleteRoom(room.id, OWNER); await Bun.sleep(1)
    expect(t.lb.roomChats.get(account)).toEqual([])
  })
  test("a forum topic with no room falls back to its group's room and replies go to the topic", async () => {
    const t = setup()
    const { account } = await withRoom(t, { may: "send", looks: "every" })
    const ext = t.lb.inject(account, "g1/topic:7", { text: "in a topic", thread: "7", sender: { ref: "a", name: "A", is_self: false } })
    await t.core.idle()
    const m = t.core.store.messageByExt(t.core.store.rooms()[0]!.id, ext)!
    expect(m.thread).toBe("7")
    expect(t.wakes).toHaveLength(1)
    expect((await t.core.agentOp("s-miso", "room_send", { room: "ev", text: "ok", reply: m.id })).ok).toBe(true)
    expect(t.lb.sent[0]!.reply_to).toBe(ext)
  })
  test("an async delivery failure turns the message failed and tells the Agent", async () => {
    const t = setup()
    const { account } = await withRoom(t, { may: "send" })
    const s = await t.core.agentOp("s-miso", "room_send", { room: "ev", text: "hi" })
    const mid = (s.ok && (s.value.json as any).message) as string
    const ext = t.core.store.message(mid)!.ext_id!
    t.lb.emitEvent({ type: "delivery", account, chat: "g1", ext_id: ext, state: "failed", at: new Date().toISOString(), error: { code: "window_closed", message: "outside the 24 h window (131047)" } })
    await t.core.idle()
    expect(t.core.store.message(mid)).toMatchObject({ state: "failed", error: "outside the 24 h window (131047)" })
    expect(t.notes.at(-1)!.text).toContain("Not delivered")
  })
  test("the reply window refuses free text after it closes, for the Agent and the owner", async () => {
    let now = new Date("2026-12-02T10:00:00Z")
    const t = setup({ now: () => now })
    await t.core.start({ tickMs: 0 })
    const acc = await t.core.createAccount({ service: "loopback", how: "loopback", label: "Biz", config: { capabilities: { reply_window_sec: 86400 } } }, OWNER)
    if (!acc.ok) throw new Error()
    const r = t.core.createRoom({ account_id: acc.value.id, chat_ref: "c1", agent: "s-miso", name: "Customer", kind: "direct", may: "send" }, OWNER)
    if (!r.ok) throw new Error()
    t.lb.inject(acc.value.id, "c1", { text: "hello?", sender: { ref: "c", name: "Cust", is_self: false } }); await t.core.idle()
    expect((await t.core.agentOp("s-miso", "room_send", { room: "customer", text: "hi!" })).ok).toBe(true)
    now = new Date("2026-12-03T10:00:01Z")
    expect(await t.core.agentOp("s-miso", "room_send", { room: "customer", text: "still there?" })).toMatchObject({ ok: false, code: "window_closed" })
    expect(await t.core.ownerSend(r.value.id, { text: "hi" }, OWNER)).toMatchObject({ ok: false, code: "window_closed" })
    expect(t.core.messagesForOwner(r.value.id, {})).toMatchObject({ ok: true, value: { window: { open_until: "2026-12-03T10:00:00.000Z" } } })
  })
  test("an account error raises needs-you; own identity is only for linked numbers", async () => {
    const t = setup()
    const { account } = await withRoom(t)
    t.lb.emitEvent({ type: "status", account, status: "error", detail: "client_outdated: WhatsApp needs a newer client" }); await t.core.idle()
    expect(t.needs.at(-1)).toMatchObject({ key: `account:${account}` })
    t.core.store.updateAccount(account, { how: "imap" }, OWNER)
    await t.core.updateAccount(account, { own_identity: true }, OWNER)
    expect(t.core.store.account(account)!.own_identity).toBe(false)
  })
})

test("account scope: Only me / Team, and its rooms follow", async () => {
  const t = setup()
  const { account, room } = await withRoom(t)
  const r = await t.core.updateAccount(account, { scope: "team" }, OWNER)
  expect(r.ok && r.value.scope).toBe("team")
  expect(t.core.store.room(room.id)!.scope).toBe("team")
})

test("email: an Agent's send goes From its plus-alias; the owner's doesn't", async () => {
  const t = setup()
  const { account, room } = await withRoom(t, { may: "send" })
  t.core.store.updateAccount(account, { service: "email" as any, config: { address: "ahmet@example.com" } }, OWNER)
  ;(t.core as any).connectors.set("email", t.lb)
  const seen: any[] = []
  const orig = t.lb.send.bind(t.lb); t.lb.send = async (req) => { seen.push(req); return orig(req) }
  expect((await t.core.agentOp("s-miso", "room_send", { room: "ev", text: "hi" })).ok).toBe(true)
  await t.core.ownerSend(room.id, { text: "me" }, OWNER)
  expect(seen[0].from_alias).toBe("ahmet+miso@example.com")
  expect(seen[0].agent).toEqual({ id: "s-miso", name: "Miso" })
  expect(seen[1].from_alias).toBeUndefined()
})

test("email: only the room Agent's own alias wakes it, and the subject shows in the wake turn", async () => {
  const t = setup()
  const { account } = await withRoom(t)
  t.core.store.updateAccount(account, { service: "email" as any, config: { address: "ahmet@example.com" } }, OWNER)
  ;(t.core as any).connectors.set("email", t.lb)
  t.lb.inject(account, "g1", { text: "for nova", subject: "Invoice", sender: { ref: "x@y", name: "X", is_self: false }, mentions: [{ ref: "ahmet+nova@example.com", is_self: true }] })
  t.lb.inject(account, "g1", { text: "for miso", subject: "Invoice", sender: { ref: "x@y", name: "X", is_self: false }, mentions: [{ ref: "Ahmet+Miso@example.com", is_self: true }] })
  await t.core.idle()
  expect(t.wakes).toHaveLength(1)
  expect(t.wakes[0]!.text).toContain("Subject: Invoice\nfor miso")
})

test("anyone rooms: every listed message carries its own conversation's reply window", async () => {
  const now = new Date("2026-12-02T10:00:00Z")
  const t = setup({ now: () => now })
  await t.core.start({ tickMs: 0 })
  const acc = await t.core.createAccount({ service: "loopback", how: "loopback", label: "Biz", config: { capabilities: { reply_window_sec: 86400 } } }, OWNER)
  if (!acc.ok) throw new Error()
  t.core.store.updateAccount(acc.value.id, { how: "bot" }, OWNER)
  const r = t.core.createRoom({ account_id: acc.value.id, chat_ref: "*", kind: "anyone", agent: "s-miso" }, OWNER)
  if (!r.ok) throw new Error()
  for (const [chat, who, at] of [["c1", "u1", "2026-12-02T08:00:00Z"], ["c2", "u2", "2026-12-02T09:00:00Z"]] as const) {
    t.lb.addChat(acc.value.id, { chat_ref: chat, name: who, kind: "direct", people_count: 2, last_activity: null })
    t.lb.inject(acc.value.id, chat, { text: "hi", at, sender: { ref: who, name: who, is_self: false } }); await t.core.idle()
    const q = t.core.snapshot().requests.at(-1)!
    await t.core.requestApprove(q.id, undefined, OWNER)
  }
  const res = t.core.messagesForOwner(r.value.id, {})
  if (!res.ok) throw new Error(res.error)
  const until = res.value.messages.map((m) => res.value.windows[m.id]?.open_until)
  expect(until).toEqual(["2026-12-03T08:00:00.000Z", "2026-12-03T09:00:00.000Z"])
})

test("a blank trigger word means the default, never no word", async () => {
  const t = setup()
  const { account, room } = await withRoom(t, { trigger_word: "  " }, { own_identity: true })
  expect(t.core.store.room(room.id)!.trigger_word).toBeNull()
  t.core.updateRoom(room.id, { trigger_word: "" }, OWNER)
  expect(t.core.store.room(room.id)!.trigger_word).toBeNull()
  t.lb.inject(account, "g1", { text: "Miso, hi", sender: { ref: "m", name: "Mom", is_self: false } }); await t.core.idle()
  expect(t.wakes).toHaveLength(1)
})

test("the picker passes the connector's is_self (Message yourself) through", async () => {
  const t = setup()
  const { account } = await withRoom(t)
  t.lb.addChat(account, { chat_ref: "me", name: "Me", kind: "direct", people_count: 1, last_activity: null, is_self: true })
  const c = await t.core.chats(account)
  expect(c.ok && c.value.find((x) => x.chat_ref === "me")?.is_self).toBe(true)
})

test("a linked number is the owner's own identity unless the app says it is a spare", async () => {
  const t = setup()
  await t.core.start({ tickMs: 0 })
  ;(t.core as any).connectors.set("whatsapp", t.lb)
  ;(t.core as any).services = () => [{ service: "whatsapp", how: "linked_number", available: true, why_not: null, connect: "qr_or_phone", fields: [], risk: null }]
  const mine = await t.core.createAccount({ service: "whatsapp", how: "linked_number", label: "Mine" }, OWNER)
  const spare = await t.core.createAccount({ service: "whatsapp", how: "linked_number", label: "Spare", own_identity: false }, OWNER)
  expect(mine.ok && mine.value.own_identity).toBe(true)
  expect(spare.ok && spare.value.own_identity).toBe(false)
  if (!spare.ok) throw new Error()
  const fixed = await t.core.updateAccount(spare.value.id, { own_identity: true }, OWNER)
  expect(fixed.ok && fixed.value.own_identity).toBe(true)
})

describe("Message yourself", () => {
  test("on a spare number the owner's own messages wake the Agent; the Agent's sends don't", async () => {
    const t = setup()
    await t.core.start({ tickMs: 0 })
    const acc = await t.core.createAccount({ service: "loopback", how: "loopback", label: "Spare", own_identity: false }, OWNER)
    if (!acc.ok) throw new Error()
    const r = t.core.createRoom({ account_id: acc.value.id, chat_ref: "self", kind: "direct", is_self: true, agent: "s-miso", name: "Message yourself", may: "send" }, OWNER)
    if (!r.ok) throw new Error(r.error)
    expect(r.value).toMatchObject({ self_chat: true, looks: "every" })
    t.lb.inject(acc.value.id, "self", { text: "what's on today?", sender: { ref: "me", name: "Ahmet", is_self: true } }); await t.core.idle()
    expect(t.wakes).toHaveLength(1)
    expect((await t.core.agentOp("s-miso", "room_send", { room: "message-yourself", text: "Dentist at 3" })).ok).toBe(true)
    t.lb.inject(acc.value.id, "self", { text: "Dentist at 3\n— Miso (AI)", sender: { ref: "me", name: "Ahmet", is_self: true } }); await t.core.idle()
    expect(t.wakes).toHaveLength(1)
  })
  test("a self chat on 'when mentioned' wakes on the trigger word even on a spare number; an old room can be marked", async () => {
    const t = setup()
    const { account, room } = await withRoom(t, { looks: "mention" })
    t.lb.inject(account, "g1", { text: "Miso, hi", sender: { ref: "me", name: "Ahmet", is_self: true } }); await t.core.idle()
    expect(t.wakes).toHaveLength(0)
    expect(t.core.updateRoom(room.id, { self_chat: true }, OWNER)).toMatchObject({ ok: true, value: { self_chat: true } })
    t.lb.inject(account, "g1", { text: "chatter", sender: { ref: "me", name: "Ahmet", is_self: true } })
    t.lb.inject(account, "g1", { text: "Miso, hi again", sender: { ref: "me", name: "Ahmet", is_self: true } }); await t.core.idle()
    expect(t.wakes).toHaveLength(1)
    expect(t.wakes[0]!.text).toContain("hi again")
  })
})

describe("a spare linked number", () => {
  test("a 1:1 from someone new (the owner's own WhatsApp) is a request; approved, it is a direct room that wakes on every message", async () => {
    const t = setup()
    await t.core.start({ tickMs: 0 })
    const acc = await t.core.createAccount({ service: "loopback", how: "loopback", label: "Spare", own_identity: false }, OWNER)
    if (!acc.ok) throw new Error()
    t.core.store.updateAccount(acc.value.id, { how: "linked_number" }, OWNER)
    t.lb.addChat(acc.value.id, { chat_ref: "dm-ahmet", name: "Ahmet", kind: "direct", people_count: 2, last_activity: null })
    t.lb.inject(acc.value.id, "dm-ahmet", { text: "hey Miso", sender: { ref: "ahmet-main", name: "Ahmet", is_self: false } }); await t.core.idle()
    expect(t.wakes).toHaveLength(0)
    const q = t.core.snapshot().requests[0]!
    expect(q.sender.name).toBe("Ahmet")
    const ap = await t.core.requestApprove(q.id, "s-miso", OWNER)
    expect(ap.ok && ap.value.room).toMatchObject({ kind: "direct", looks: "every", agent: "s-miso" })
    expect(t.wakes).toHaveLength(1)
    t.lb.inject(acc.value.id, "dm-ahmet", { text: "and another thing", sender: { ref: "ahmet-main", name: "Ahmet", is_self: false } }); await t.core.idle()
    expect(t.wakes).toHaveLength(2)
  })
  test("the owner's personal number never reads an unpicked 1:1", async () => {
    const t = setup()
    await t.core.start({ tickMs: 0 })
    const acc = await t.core.createAccount({ service: "loopback", how: "loopback", label: "Mine", own_identity: true }, OWNER)
    if (!acc.ok) throw new Error()
    t.core.store.updateAccount(acc.value.id, { how: "linked_number" }, OWNER)
    t.lb.addChat(acc.value.id, { chat_ref: "dm-x", name: "X", kind: "direct", people_count: 2, last_activity: null })
    t.lb.inject(acc.value.id, "dm-x", { text: "hi", sender: { ref: "x", name: "X", is_self: false } }); await t.core.idle()
    expect(t.core.snapshot().requests).toHaveLength(0)
    expect(t.core.store.db.query("SELECT COUNT(*) AS n FROM channel_messages").get()).toEqual({ n: 0 })
  })
})

describe("a request without an 'anyone' room belongs to no Agent (decision A, 2 Dec)", () => {
  test("no Agent gets the card; the notification names the account; approve needs an Agent", async () => {
    const t = setup()
    await t.core.start({ tickMs: 0 })
    const acc = await t.core.createAccount({ service: "loopback", how: "loopback", label: "Bot" }, OWNER)
    if (!acc.ok) throw new Error()
    t.core.store.updateAccount(acc.value.id, { how: "bot" }, OWNER)
    // An Agent that already has a room on this account must NOT get it either.
    t.core.createRoom({ account_id: acc.value.id, chat_ref: "g1", agent: "s-miso", name: "Group", kind: "group" }, OWNER)
    t.lb.addChat(acc.value.id, { chat_ref: "dm-1", name: "Deniz", kind: "direct", people_count: 2, last_activity: null })
    t.lb.inject(acc.value.id, "dm-1", { text: "hello?", sender: { ref: "u1", name: "Deniz", is_self: false } }); await t.core.idle()
    const q = t.core.snapshot().requests[0]!
    expect(q.lands).toEqual({ new_direct: true, agent: "" })
    expect(t.notes.filter((n) => n.card.kind === "request")).toHaveLength(0)
    expect(t.needs.at(-1)).toMatchObject({ title: "Deniz wants to talk on Loopback · Bot", agent: null, open: `/settings/channels/request:${q.id}` })
    expect(await t.core.requestApprove(q.id, undefined, OWNER)).toMatchObject({ ok: false, code: "usage" })
    const ok = await t.core.requestApprove(q.id, "s-nova", OWNER)
    expect(ok.ok && ok.value.room.agent).toBe("s-nova")
    expect(t.wakes.at(-1)!.agent).toBe("s-nova")
  })
  test("with an 'anyone who writes in' room, the request still names that room's Agent", async () => {
    const t = setup()
    await t.core.start({ tickMs: 0 })
    const acc = await t.core.createAccount({ service: "loopback", how: "loopback", label: "Shop" }, OWNER)
    if (!acc.ok) throw new Error()
    t.core.store.updateAccount(acc.value.id, { how: "business_api" }, OWNER)
    const any = t.core.createRoom({ account_id: acc.value.id, chat_ref: "*", kind: "anyone", agent: "s-miso" }, OWNER)
    if (!any.ok) throw new Error()
    t.lb.addChat(acc.value.id, { chat_ref: "c1", name: "Cust", kind: "direct", people_count: 2, last_activity: null })
    t.lb.inject(acc.value.id, "c1", { text: "price?", sender: { ref: "c", name: "Cust", is_self: false } }); await t.core.idle()
    const q = t.core.snapshot().requests[0]!
    expect(q.lands).toEqual({ room_id: any.value.id, agent: "s-miso" })
    expect(t.needs.at(-1)!.title).toBe("Cust wants to talk to Miso")
    expect(t.needs.at(-1)!.open).toBeUndefined() // an Agent has it: the usual target
    expect(t.notes.some((n) => n.card.kind === "request")).toBe(true)
  })
})

test("every sender an Agent sees reads 'Name (<platform id>)', in the wake turn, its context, room read and --json", async () => {
  const t = setup()
  const { account } = await withRoom(t, { looks: "every" })
  t.core.store.updateAccount(account, { service: "whatsapp" as any }, OWNER)
  ;(t.core as any).connectors.set("whatsapp", t.lb)
  t.lb.inject(account, "g1", { text: "first", sender: { ref: "905321234567@s.whatsapp.net", name: "Deniz", is_self: false } })
  t.lb.inject(account, "g1", { text: "second", sender: { ref: "905559876543:12@s.whatsapp.net", name: "Deniz", is_self: false } })
  t.lb.inject(account, "g1", { text: "mine", sender: { ref: "905000000000@s.whatsapp.net", name: "Ahmet", is_self: true } })
  await t.core.idle()
  const read = await t.core.agentOp("s-miso", "room_read", { room: "ev", peek: true })
  if (!read.ok) throw new Error(read.error)
  const msgs = (read.value.json as any).messages as any[]
  expect(msgs.map((m) => m.from.id)).toEqual(["+905321234567", "+905559876543", null])
  expect(read.value.human).toContain("Deniz (+905321234567)")
  expect(read.value.human).toContain("Deniz (+905559876543)")
  expect(read.value.human).toContain("You (the owner)")
  const wakes = t.wakes.map((w) => w.text).join("\n")
  expect(wakes).toContain("Deniz (+905321234567) · ")
  expect(wakes).toContain("Before it: Deniz (+905321234567) · ")
})

test("platform ids per service: Telegram @username else the user id, email the address, Business the wa_id", async () => {
  const { platformId } = await import("./format")
  expect(platformId("telegram", "12345", "@deniz")).toBe("@deniz")
  expect(platformId("telegram", "12345")).toBe("12345")
  expect(platformId("email", "deniz@example.com")).toBe("deniz@example.com")
  expect(platformId("whatsapp_business", "905321234567")).toBe("+905321234567")
  expect(platformId("whatsapp", "123456789@lid")).toBe("123456789@lid")
})

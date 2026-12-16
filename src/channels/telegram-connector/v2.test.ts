import { afterEach, beforeEach, describe, expect, test } from "bun:test"
import { existsSync, mkdtempSync, readFileSync, rmSync, statSync } from "fs"
import { join } from "path"
import fx from "./fixtures/updates.json"
import { FakeBotApi } from "./testing/fake-bot-api"
import { TelegramConnector } from "./v2"
import type { ConnectorAccount, ConnectorEvent } from "../../core/channels/connector"

const TOKEN = "7700000001:AAH-fake-token-for-tests-only_aaaaaaa"
const RC_TOKEN = "7700000009:AAH-fake-remote-control-token_ccccccc"

let fake: FakeBotApi
let dir: string
let conn: TelegramConnector
let events: ConnectorEvent[]

const account = (id = "a_1", token = TOKEN): ConnectorAccount => ({ id, how: "bot", config: {}, secrets: { token }, data_dir: join(dir, id) })

async function until<T>(f: () => T | undefined | false, ms = 3000): Promise<T> {
  const end = Date.now() + ms
  for (;;) {
    const v = f()
    if (v) return v
    if (Date.now() > end) throw new Error("timed out")
    await Bun.sleep(10)
  }
}
const of = <T extends ConnectorEvent["type"]>(t: T) => events.filter((e) => e.type === t) as Extract<ConnectorEvent, { type: T }>[]

beforeEach(async () => {
  dir = mkdtempSync(join(process.cwd(), ".tg-v2-test-"))
  fake = new FakeBotApi().addBot({ token: TOKEN, id: 7700000001, username: "MisoHelperBot" }).addBot({ token: RC_TOKEN, id: 7700000009, username: "RcBot" }).start()
  conn = new TelegramConnector({ apiRoot: fake.url, remoteControlToken: () => RC_TOKEN, poll: { timeoutSec: 1, backoffBaseMs: 10, backoffMaxMs: 50, conflictBackoffMs: 20, conflictBackoffMaxMs: 100 } })
  events = []
  conn.on("event", (e) => { events.push(e) })
  await conn.start()
})
afterEach(async () => {
  await conn.stop()
  fake.stop()
  rmSync(dir, { recursive: true, force: true })
})

describe("Connector v2: accounts", () => {
  test("login with the token reports done with the masked address and the bot id", async () => {
    const acc = account()
    await conn.openAccount(acc)
    const r = await conn.login(acc.id, { kind: "secrets" })
    expect(r).toEqual({ ok: true, value: undefined })
    expect(of("login")).toContainEqual({ type: "login", account: "a_1", step: "done", address_masked: "@MisoHelperBot", self_ref: "7700000001" })
    await until(() => of("status").some((s) => s.status === "connected"))
  })

  test("QR and phone logins are unsupported", async () => {
    await conn.openAccount(account())
    expect(await conn.login("a_1", { kind: "qr" })).toMatchObject({ ok: false, code: "unsupported" })
  })

  test("the remote control's bot is refused at login and never polled", async () => {
    const acc = account("a_rc", RC_TOKEN)
    await conn.openAccount(acc)
    const r = await conn.login(acc.id, { kind: "secrets" })
    expect(r.ok).toBe(false)
    expect(of("login").find((e) => e.step === "failed")).toMatchObject({ account: "a_rc" })
    expect(of("status").at(-1)).toMatchObject({ account: "a_rc", status: "error" })
    expect(fake.calls.filter((c) => c.token === RC_TOKEN).length).toBe(0)
  })

  test("openAccount is idempotent: one poller per token", async () => {
    const acc = account()
    await conn.openAccount(acc)
    await conn.openAccount(acc)
    await until(() => fake.activePollers() === 1)
    await Bun.sleep(100)
    const inflight = fake.callsOf("getUpdates").length
    expect(inflight).toBeLessThanOrEqual(2)
    expect(of("status").filter((s) => s.status === "connected").length).toBe(1)
  })

  test("a revoked token becomes logged_out", async () => {
    await conn.openAccount(account())
    await until(() => of("status").some((s) => s.status === "connected"))
    fake.failNext.set("getUpdates", { error_code: 401, description: "Unauthorized" })
    await until(() => of("status").some((s) => s.status === "logged_out"), 4000)
  })

  test("another poller on the token shows as reconnecting with a reason", async () => {
    fake.failNext.set("getUpdates", { error_code: 409, description: "Conflict: terminated by other getUpdates request" })
    await conn.openAccount(account())
    const s = await until(() => of("status").find((x) => x.status === "reconnecting"))
    expect(s.detail).toContain("409")
    await until(() => of("status").some((x) => x.status === "connected"))
  })

  test("no token stored → logged_out, nothing called", async () => {
    await conn.openAccount({ ...account(), secrets: {} })
    expect(of("status").at(-1)).toMatchObject({ status: "logged_out" })
    expect(fake.calls.length).toBe(0)
  })
})

describe("Connector v2: inbound", () => {
  beforeEach(async () => {
    await conn.openAccount(account())
    await until(() => of("status").some((s) => s.status === "connected"))
  })

  test("a mention: native, is_self, sender ref is the Telegram user id", async () => {
    fake.push(TOKEN, { message: fx.group_mention.message })
    const ev = await until(() => of("message")[0])
    expect(ev).toMatchObject({ account: "a_1", chat: { ref: "chat:-1001111111111", name: "Kuzenler", kind: "group" } })
    expect(ev.message).toMatchObject({ ext_id: "200", sender: { ref: "5550002", name: "Emre", is_self: false }, mentions: [{ ref: "7700000001", is_self: true }], reply_to: null, thread: null, files: [] })
  })

  test("a reply to the bot in a topic: sender_is_self and the topic is the chat", async () => {
    fake.push(TOKEN, { message: fx.forum_topic_reply_to_bot.message })
    const ev = await until(() => of("message")[0])
    expect(ev.chat.ref).toBe("chat:-1002222222222/topic:42")
    expect(ev.message.reply_to).toEqual({ ext_id: "299", sender_is_self: true })
    expect(ev.message.thread).toBe("42")
  })

  test("name typed as text: no mention at all", async () => {
    fake.push(TOKEN, { message: fx.group_name_as_text.message })
    const ev = await until(() => of("message")[0])
    expect(ev.message.mentions).toEqual([])
  })

  test("files are refs only until fetchFile; fetchFile lands in the account's data dir, private", async () => {
    fake.files.set("PHOTO_L", { path: "photos/file_9.jpg", bytes: new Uint8Array([9, 9]) })
    fake.push(TOKEN, { message: fx.photo_caption_mention.message })
    const ev = await until(() => of("message")[0])
    expect(ev.message.files).toEqual([{ ref: "PHOTO_L", kind: "photo", size: 98000 }])
    expect(fake.callsOf("getFile").length).toBe(0)
    const r = await conn.fetchFile("a_1", "PHOTO_L")
    expect(r.ok).toBe(true)
    const path = (r as any).value.path as string
    expect(path.startsWith(join(dir, "a_1", "downloads"))).toBe(true)
    if (process.platform !== "win32") expect(statSync(path).mode & 0o777).toBe(0o600) // Windows has no POSIX modes (reports 0666)
  })

  test("edits, reactions and Business deletions", async () => {
    fake.push(TOKEN, { edited_message: fx.edited.edited_message })
    fake.push(TOKEN, { message_reaction: fx.reaction.message_reaction })
    fake.push(TOKEN, { deleted_business_messages: fx.business_deleted.deleted_business_messages })
    await until(() => of("deleted").length === 2)
    expect(of("edited")[0]).toMatchObject({ chat: "chat:-1001111111111", ext_id: "200", by_self: false })
    expect(of("reaction")[0]).toMatchObject({ ext_id: "190", emoji: "❤", sender: { ref: "5550003" } })
    expect(of("deleted").map((d) => d.ext_id)).toEqual(["77", "78"])
  })

  test("Business: the owner's own message is is_self; the chat is direct", async () => {
    fake.push(TOKEN, { business_connection: fx.business_connection.business_connection })
    fake.push(TOKEN, { business_message: fx.business_message_owner.business_message })
    const ev = await until(() => of("message")[0])
    expect(ev.chat).toMatchObject({ ref: "biz:BCONN-abc_123/chat:5551234", kind: "direct" })
    expect(ev.message.sender.is_self).toBe(true)
    expect(conn.capabilities("a_1", ev.chat.ref)).toMatchObject({ reply_window_sec: 86400, react: false, edit: { window_sec: null } })
    expect(conn.capabilities("a_1")).toMatchObject({ reply_window_sec: null, react: true, delete: { supported: true, window_sec: 172800 } })
  })

  test("the room picker lists seen chats, drops ones the bot left, and survives a restart", async () => {
    fake.push(TOKEN, { my_chat_member: fx.bot_added.my_chat_member })
    fake.push(TOKEN, { message: fx.group_mention.message })
    fake.push(TOKEN, { message: fx.private_text.message })
    await until(() => of("message").length === 2)
    let chats = (await conn.listChats("a_1") as any).value
    expect(chats.map((c: any) => c.chat_ref).sort()).toEqual(["chat:-1001111111111", "chat:-1004444444444", "chat:5550001"])
    expect(chats.find((c: any) => c.chat_ref === "chat:5550001").kind).toBe("direct")
    fake.push(TOKEN, { my_chat_member: fx.bot_kicked.my_chat_member })
    await until(async () => false, 50).catch(() => {})
    await Bun.sleep(150)
    chats = (await conn.listChats("a_1") as any).value
    expect(chats.map((c: any) => c.chat_ref)).not.toContain("chat:-1004444444444")
    await conn.closeAccount("a_1")
    const saved = readFileSync(join(dir, "a_1", "chats.json"), "utf8")
    expect(saved).not.toContain("ne düşünüyorsun") // titles and ids only, never message text
    await conn.openAccount(account())
    chats = (await conn.listChats("a_1") as any).value
    expect(chats.map((c: any) => c.chat_ref).sort()).toEqual(["chat:-1001111111111", "chat:5550001"])
  })
})

describe("Connector v2: outbound", () => {
  beforeEach(async () => {
    await conn.openAccount(account())
  })

  test("send returns the ext_id; a whole-group room reply into a topic uses the thread", async () => {
    const r = await conn.send({ account: "a_1", chat: "chat:-1002222222222", text: "hazır", reply_to: "301", thread: "42" })
    expect(r).toMatchObject({ ok: true, value: { ext_id: "501" } })
    expect(fake.callsOf("sendMessage")[0]!.params).toMatchObject({ chat_id: "-1002222222222", message_thread_id: 42 })
  })

  test("files go by the broker's kind", async () => {
    const p = join(dir, "note.ogg")
    await Bun.write(p, "x")
    await conn.send({ account: "a_1", chat: "chat:5550001", text: "", files: [{ path: p, kind: "voice", name: "note.ogg" }] })
    expect(fake.callsOf("sendVoice").length).toBe(1)
  })

  test("delete after 48 h is window_closed; unsupported react in Business; not_found account", async () => {
    const r = await conn.send({ account: "a_1", chat: "chat:5550001", text: "x" }) as any
    fake.now += 49 * 3600
    expect(await conn.delete("a_1", "chat:5550001", r.value.ext_id)).toMatchObject({ ok: false, code: "window_closed" })
    expect(await conn.react("a_1", "biz:X/chat:1", "1", "👍")).toMatchObject({ ok: false, code: "unsupported" })
    expect(await conn.send({ account: "a_9", chat: "chat:1", text: "x" })).toMatchObject({ ok: false, code: "not_found" })
  })

  test("edit and react succeed", async () => {
    const r = await conn.send({ account: "a_1", chat: "chat:5550001", text: "v1" }) as any
    expect(await conn.edit("a_1", "chat:5550001", r.value.ext_id, "v2")).toMatchObject({ ok: true })
    expect(await conn.react("a_1", "chat:5550001", "10", "")).toEqual({ ok: true, value: undefined })
  })

  test("a long message reports every part", async () => {
    const r = await conn.send({ account: "a_1", chat: "chat:5550001", text: "z ".repeat(5000) }) as any
    expect(r.value.ext_ids.length).toBe(3)
    expect(r.value.ext_id).toBe(r.value.ext_ids[0])
  })
})

describe("Connector v2: chat lifecycle events", () => {
  beforeEach(async () => {
    await conn.openAccount(account())
    await until(() => of("status").some((s) => s.status === "connected"))
  })

  test("a group upgraded to a supergroup is chat_moved", async () => {
    fake.push(TOKEN, { message: fx.migrate_old.message })
    const ev = await until(() => of("chat_moved")[0])
    expect(ev).toEqual({ type: "chat_moved", account: "a_1", from: "chat:-4000000001", to: "chat:-1003333333333" })
  })

  test("a send into a migrated group follows it and reports chat_moved", async () => {
    fake.failNext.set("sendMessage", { error_code: 400, description: "Bad Request: group chat was upgraded to a supergroup chat", parameters: { migrate_to_chat_id: -1003333333333 } })
    expect(await conn.send({ account: "a_1", chat: "chat:-4000000001", text: "hi" })).toMatchObject({ ok: true })
    expect(of("chat_moved")).toEqual([{ type: "chat_moved", account: "a_1", from: "chat:-4000000001", to: "chat:-1003333333333" }])
  })

  test("the bot removed from a group is chat_left with who did it", async () => {
    fake.push(TOKEN, { my_chat_member: fx.bot_kicked.my_chat_member })
    const ev = await until(() => of("chat_left")[0])
    expect(ev).toMatchObject({ account: "a_1", chat: "chat:-1004444444444" })
    expect(ev.reason).toContain("Deniz")
  })

  test("Business disconnected: each of its chats is chat_left", async () => {
    fake.push(TOKEN, { business_connection: fx.business_connection.business_connection })
    fake.push(TOKEN, { business_message: fx.business_message.business_message })
    await until(() => of("message").length)
    fake.push(TOKEN, { business_connection: { ...fx.business_connection.business_connection, is_enabled: false } })
    const ev = await until(() => of("chat_left")[0])
    expect(ev.chat).toBe("biz:BCONN-abc_123/chat:5551234")
  })
})

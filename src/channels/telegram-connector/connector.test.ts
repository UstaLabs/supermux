import { afterEach, beforeEach, describe, expect, test } from "bun:test"
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "fs"
import { join } from "path"
import fx from "./fixtures/updates.json"
import { FakeBotApi } from "./testing/fake-bot-api"
import { TelegramConnector, TgConnectorError, splitText, type TgEventEnvelope } from "./connector"
import { TgApi } from "./api"
import type { PollerState } from "./poller"

const TOKEN = "7700000001:AAH-fake-token-for-tests-only_aaaaaaa"
const TOKEN2 = "7700000002:AAH-fake-token-for-tests-only_bbbbbbb"
const RC_TOKEN = "7700000009:AAH-fake-remote-control-token_ccccccc"

let fake: FakeBotApi
let dir: string
let conns: TelegramConnector[] = []

function connector(extra: Partial<ConstructorParameters<typeof TelegramConnector>[0]> = {}) {
  const c = new TelegramConnector({
    apiRoot: fake.url,
    downloadDir: join(dir, "dl"),
    remoteControlToken: () => RC_TOKEN,
    poll: { timeoutSec: 1, backoffBaseMs: 10, backoffMaxMs: 50, conflictBackoffMs: 20, conflictBackoffMaxMs: 100 },
    ...extra,
  })
  conns.push(c)
  return c
}

async function until<T>(f: () => T | undefined, ms = 3000): Promise<T> {
  const end = Date.now() + ms
  for (;;) {
    const v = f()
    if (v) return v
    if (Date.now() > end) throw new Error("timed out")
    await Bun.sleep(10)
  }
}

beforeEach(() => {
  dir = mkdtempSync(join(process.cwd(), ".tg-conn-test-"))
  fake = new FakeBotApi()
    .addBot({ token: TOKEN, id: 7700000001, username: "MisoHelperBot" })
    .addBot({ token: TOKEN2, id: 7700000002, username: "ShopDeskBot", can_read_all_group_messages: true })
    .addBot({ token: RC_TOKEN, id: 7700000009, username: "RemoteControlBot" })
    .start()
})
afterEach(async () => {
  await Promise.all(conns.map((c) => c.stop()))
  conns = []
  fake.stop()
  rmSync(dir, { recursive: true, force: true })
})

describe("adding an account", () => {
  test("refuses the remote control's bot, by bot id, without calling Telegram", async () => {
    const c = connector()
    const sameBotNewSecret = "7700000009:AAH-a-regenerated-secret-for-same-bot"
    for (const t of [RC_TOKEN, sameBotNewSecret]) {
      const err = await c.addAccount({ accountId: "a1", token: t }).catch((e) => e)
      expect(err).toBeInstanceOf(TgConnectorError)
      expect(err.code).toBe("remote_control_token")
    }
    expect(fake.calls.length).toBe(0)
  })
  test("refuses a malformed token and a token Telegram rejects", async () => {
    const c = connector()
    expect((await c.validateToken("hello").catch((e) => e)).code).toBe("invalid_token")
    expect((await c.validateToken("123456:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA").catch((e) => e)).code).toBe("unauthorized")
  })
  test("refuses a bot with an active webhook", async () => {
    fake.webhooks.set(TOKEN, "https://example.com/hook")
    const err = await connector().addAccount({ accountId: "a1", token: TOKEN }).catch((e) => e)
    expect(err.code).toBe("webhook_active")
  })
  test("refuses the same bot twice (one poller per token), also when added concurrently", async () => {
    const c = connector()
    const [a, b] = await Promise.allSettled([c.addAccount({ accountId: "a1", token: TOKEN }), c.addAccount({ accountId: "a2", token: TOKEN })])
    expect([a.status, b.status].sort()).toEqual(["fulfilled", "rejected"])
    expect(((a.status === "rejected" ? a : b) as PromiseRejectedResult).reason.code).toBe("already_connected")
    expect((await c.addAccount({ accountId: "a3", token: TOKEN }).catch((e) => e)).code).toBe("already_connected")
  })
  test("reports privacy mode as a warning", async () => {
    const c = connector()
    expect((await c.validateToken(TOKEN)).warnings).toEqual(["privacy_mode"])
    expect((await c.validateToken(TOKEN2)).warnings).toEqual([])
  })
  test("status names the bot", async () => {
    const c = connector()
    const s = await c.addAccount({ accountId: "a1", token: TOKEN })
    expect(s.bot).toMatchObject({ id: "7700000001", username: "MisoHelperBot", canReadAllGroupMessages: false })
  })
})

describe("polling", () => {
  test("two bots, one poller each, events tagged with their account, in order, each once", async () => {
    const c = connector()
    const got: TgEventEnvelope[] = []
    c.onEvent((e) => { got.push(e) })
    await c.addAccount({ accountId: "a1", token: TOKEN })
    await c.addAccount({ accountId: "a2", token: TOKEN2 })
    fake.push(TOKEN, { message: fx.group_mention.message })
    fake.push(TOKEN, { message: fx.group_reply_to_bot.message })
    fake.push(TOKEN2, { message: fx.private_text.message })
    await until(() => got.length >= 3 || undefined)
    await Bun.sleep(150)
    expect(got.length).toBe(3)
    const a1 = got.filter((g) => g.accountId === "a1").map((g) => (g.event as any).messageId)
    expect(a1).toEqual(["200", "207"])
    expect(got.find((g) => g.accountId === "a2")!.event).toMatchObject({ type: "message", direct: true })
    // Offsets advance: getUpdates after the first batch confirms it.
    const offsets = fake.callsOf("getUpdates").filter((x) => x.token === TOKEN).map((x) => x.params.offset)
    expect(offsets.some((o) => typeof o === "number" && o > 0)).toBe(true)
    expect(fake.callsOf("getUpdates").every((x) => Array.isArray(x.params.allowed_updates) && x.params.allowed_updates.includes("business_message"))).toBe(true)
  })

  test("a handler that throws does not block later updates", async () => {
    const c = connector()
    const got: string[] = []
    c.onEvent((e) => { const id = (e.event as any).messageId; if (id === "200") throw new Error("boom"); got.push(id) })
    await c.addAccount({ accountId: "a1", token: TOKEN })
    fake.push(TOKEN, { message: fx.group_mention.message })
    fake.push(TOKEN, { message: fx.group_text_mention.message })
    await until(() => got.includes("201") || undefined)
  })

  test("a 409 from another poller backs off and recovers instead of fighting", async () => {
    const c = connector()
    const states: PollerState["state"][] = []
    c.onState((_a, s) => { states.push(s.state) })
    fake.failNext.set("getUpdates", { error_code: 409, description: "Conflict: terminated by other getUpdates request; make sure that only one bot instance is running" })
    await c.addAccount({ accountId: "a1", token: TOKEN })
    await until(() => states.includes("polling") || undefined)
    expect(states.slice(0, 3)).toEqual(["starting", "conflict", "polling"])
    const got: TgEventEnvelope[] = []
    c.onEvent((e) => { got.push(e) })
    fake.push(TOKEN, { message: fx.private_text.message })
    await until(() => got.length || undefined)
  })

  test("a revoked token stops polling and says so", async () => {
    const c = connector()
    const states: string[] = []
    c.onState((_a, s) => { states.push(s.state) })
    await c.addAccount({ accountId: "a1", token: TOKEN })
    fake.failNext.set("getUpdates", { error_code: 401, description: "Unauthorized" })
    await Bun.sleep(1200) // let the current long-poll finish so the next call hits the forced 401
    await until(() => states.includes("unauthorized") || undefined)
    expect(c.status("a1").poller.state).toBe("unauthorized")
  })

  test("429 waits retry_after", async () => {
    const c = connector()
    const states: PollerState[] = []
    c.onState((_a, s) => { states.push(s) })
    fake.failNext.set("getUpdates", { error_code: 429, description: "Too Many Requests: retry after 1", parameters: { retry_after: 1 } })
    await c.addAccount({ accountId: "a1", token: TOKEN })
    const b = await until(() => states.find((s) => s.state === "backoff"))
    expect((b as any).retryInMs).toBe(1000)
  })

  test("stop ends the long poll at once and removing frees the token", async () => {
    const c = connector()
    await c.addAccount({ accountId: "a1", token: TOKEN })
    await until(() => fake.activePollers() === 1 || undefined)
    const t0 = Date.now()
    await c.removeAccount("a1")
    expect(Date.now() - t0).toBeLessThan(500)
    await until(() => fake.activePollers() === 0 || undefined)
    await c.addAccount({ accountId: "a1b", token: TOKEN })
  })

  test("the room picker learns chats from messages, topics and membership, and follows a migration", async () => {
    const c = connector()
    const got: TgEventEnvelope[] = []
    c.onEvent((e) => { got.push(e) })
    await c.addAccount({ accountId: "a1", token: TOKEN })
    fake.push(TOKEN, { my_chat_member: fx.bot_added.my_chat_member })
    fake.push(TOKEN, { message: fx.forum_topic_plain.message })
    fake.push(TOKEN, { message: { ...fx.migrate_old.message, chat: { id: -4000000001, type: "group", title: "Ev" }, text: "selam", migrate_to_chat_id: undefined } })
    fake.push(TOKEN, { message: fx.migrate_old.message })
    await until(() => got.some((g) => g.event.type === "migrated") || undefined)
    const keys = c.knownChats("a1").map((k) => k.roomKey).sort()
    expect(keys).toEqual(["chat:-1002222222222", "chat:-1002222222222/topic:42", "chat:-1003333333333", "chat:-1004444444444"])
    expect(c.knownChats("a1").find((k) => k.roomKey === "chat:-1003333333333")).toMatchObject({ title: "Ev", chatType: "supergroup" })
  })
})

describe("outbound", () => {
  let c: TelegramConnector
  beforeEach(async () => {
    c = connector()
    await c.addAccount({ accountId: "a1", token: TOKEN })
  })

  test("send to a topic replies in the topic", async () => {
    const r = await c.send("a1", { roomKey: "chat:-1002222222222/topic:42", text: "tamam", replyTo: "301" })
    expect(r.messageIds).toEqual(["501"])
    expect(fake.callsOf("sendMessage")[0]!.params).toEqual({ chat_id: "-1002222222222", message_thread_id: 42, text: "tamam", reply_parameters: { message_id: 301, allow_sending_without_reply: true } })
  })

  test("long text is split at 4096 and only the first part replies", async () => {
    const text = ("a".repeat(3000) + "\n\n").repeat(3)
    const r = await c.send("a1", { roomKey: "chat:5550001", text, replyTo: "10" })
    expect(r.messageIds.length).toBe(3)
    const sent = fake.callsOf("sendMessage")
    expect(sent.every((s) => s.params.text.length <= 4096)).toBe(true)
    expect(sent[0]!.params.reply_parameters).toBeDefined()
    expect(sent[1]!.params.reply_parameters).toBeUndefined()
  })

  test("a file goes up as multipart with the text as caption", async () => {
    const p = join(dir, "pic.png")
    writeFileSync(p, Buffer.alloc(2048, 7))
    const r = await c.send("a1", { roomKey: "chat:-1001111111111", text: "bak", files: [p] })
    expect(r.messageIds.length).toBe(1)
    const call = fake.callsOf("sendPhoto")[0]!
    expect(call.params.caption).toBe("bak")
    expect(call.files.photo).toEqual({ name: "pic.png", size: 2048 })
  })

  test("a caption too long for a photo goes as its own message first", async () => {
    const p = join(dir, "doc.pdf")
    writeFileSync(p, "x")
    const r = await c.send("a1", { roomKey: "chat:5550001", text: "y".repeat(1500), files: [p] })
    expect(r.messageIds.length).toBe(2)
    expect(fake.calls.filter((x) => x.method.startsWith("send")).map((x) => x.method)).toEqual(["sendMessage", "sendDocument"])
    expect(fake.callsOf("sendDocument")[0]!.params.caption).toBeUndefined()
  })

  test("edit text, edit a caption, and an unchanged edit is not an error", async () => {
    const [id] = (await c.send("a1", { roomKey: "chat:5550001", text: "v1" })).messageIds
    await c.edit("a1", { roomKey: "chat:5550001", messageId: id!, text: "v2" })
    await c.edit("a1", { roomKey: "chat:5550001", messageId: id!, text: "v2" })
    const p = join(dir, "pic.jpg"); writeFileSync(p, "x")
    const [pid] = (await c.send("a1", { roomKey: "chat:5550001", text: "cap", files: [p] })).messageIds
    await c.edit("a1", { roomKey: "chat:5550001", messageId: pid!, text: "cap2" })
    expect(fake.callsOf("editMessageCaption")[0]!.params.caption).toBe("cap2")
  })

  test("delete works within 48 h and is refused as too_old after", async () => {
    const [a, b] = (await c.send("a1", { roomKey: "chat:5550001", text: "x".repeat(5000) })).messageIds
    await c.delete("a1", { roomKey: "chat:5550001", messageIds: [a!] })
    fake.now += 48 * 3600 + 1
    const err = await c.delete("a1", { roomKey: "chat:5550001", messageIds: [b!] }).catch((e) => e)
    expect(err).toBeInstanceOf(TgConnectorError)
    expect(err.code).toBe("too_old")
    expect(c.capabilities("a1", "chat:5550001").delete).toEqual({ supported: true, windowSec: 172800 })
  })

  test("react sets and clears the bot's reaction", async () => {
    await c.react("a1", { roomKey: "chat:-1001111111111", messageId: "200", emoji: "👍" })
    await c.react("a1", { roomKey: "chat:-1001111111111", messageId: "200" })
    expect(fake.callsOf("setMessageReaction").map((x) => x.params.reaction)).toEqual([[{ type: "emoji", emoji: "👍" }], []])
  })

  test("Business: send, edit and delete carry the connection; react is not supported", async () => {
    const got: TgEventEnvelope[] = []
    c.onEvent((e) => { got.push(e) })
    fake.push(TOKEN, { business_connection: fx.business_connection.business_connection })
    await until(() => got.length || undefined)
    const room = "biz:BCONN-abc_123/chat:5551234"
    const [id] = (await c.send("a1", { roomKey: room, text: "Salı 10-18 açığız." })).messageIds
    expect(fake.callsOf("sendMessage")[0]!.params.business_connection_id).toBe("BCONN-abc_123")
    await c.edit("a1", { roomKey: room, messageId: id!, text: "Salı 10-19" })
    expect(fake.callsOf("editMessageText")[0]!.params.business_connection_id).toBe("BCONN-abc_123")
    await c.delete("a1", { roomKey: room, messageIds: [id!] })
    expect(fake.callsOf("deleteBusinessMessages")[0]!.params).toEqual({ business_connection_id: "BCONN-abc_123", message_ids: [Number(id)] })
    expect((await c.react("a1", { roomKey: room, messageId: id! }).catch((e) => e)).code).toBe("not_supported")
    expect(c.capabilities("a1", room)).toMatchObject({ replyWindowSec: 86400, delete: { supported: true, windowSec: 172800 }, react: { supported: false } })
  })

  test("a kicked bot's send fails as forbidden", async () => {
    expect((await c.send("a1", { roomKey: "chat:-999123", text: "hi" }).catch((e) => e)).code).toBe("forbidden")
  })

  test("a group that became a supergroup: the send follows it once and reports the migration", async () => {
    const got: TgEventEnvelope[] = []
    c.onEvent((e) => { got.push(e) })
    fake.failNext.set("sendMessage", { error_code: 400, description: "Bad Request: group chat was upgraded to a supergroup chat", parameters: { migrate_to_chat_id: -1003333333333 } })
    const r = await c.send("a1", { roomKey: "chat:-4000000001", text: "hi" })
    expect(r.messageIds.length).toBe(1)
    expect(fake.callsOf("sendMessage").map((x) => String(x.params.chat_id))).toEqual(["-4000000001", "-1003333333333"])
    expect(got.map((g) => g.event)).toContainEqual({ type: "migrated", fromRoomKey: "chat:-4000000001", toRoomKey: "chat:-1003333333333", toChatId: "-1003333333333" })
  })

  test("a short 429 on send is waited out", async () => {
    fake.failNext.set("sendMessage", { error_code: 429, description: "Too Many Requests: retry after 1", parameters: { retry_after: 1 } })
    const r = await c.send("a1", { roomKey: "chat:5550001", text: "hi" })
    expect(r.messageIds.length).toBe(1)
  })

  test("download fetches an attachment only when asked, into a private file", async () => {
    fake.files.set("PHOTO_L", { path: "photos/file_1.jpg", bytes: new Uint8Array([1, 2, 3]) })
    expect(fake.callsOf("getFile").length).toBe(0)
    const d = await c.download("a1", "PHOTO_L")
    expect(readFileSync(d.path)).toEqual(Buffer.from([1, 2, 3]))
    expect(d.path.endsWith(".jpg")).toBe(true)
    expect((await c.download("a1", "nope").catch((e) => e)).code).toBe("failed")
  })

  test("errors never carry the token", async () => {
    const bad = new TgApi({ token: TOKEN, apiRoot: "http://127.0.0.1:1" })
    const err = await bad.getMe().catch((e) => e)
    expect(String(err.message)).not.toContain("AAH-fake")
  })

  test("unknown account and bad room keys are typed errors", async () => {
    expect((await c.send("nope", { roomKey: "chat:1", text: "x" }).catch((e) => e)).code).toBe("unknown_account")
    expect((await c.send("a1", { roomKey: "telegram:1", text: "x" }).catch((e) => e)).code).toBe("bad_room")
  })
})

describe("splitText", () => {
  test("never splits a surrogate pair and keeps every character", () => {
    const s = "😀".repeat(3000)
    const parts = splitText(s, 4095)
    expect(parts.join("")).toBe(s)
    for (const p of parts) expect(p.length).toBeLessThanOrEqual(4095)
  })
  test("short text is one part", () => {
    expect(splitText("hi", 10)).toEqual(["hi"])
  })
})

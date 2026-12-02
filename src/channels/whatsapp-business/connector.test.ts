import { afterAll, beforeEach, describe, expect, test } from "bun:test"
import { mkdtempSync, readFileSync, rmSync, statSync, writeFileSync } from "fs"
import { tmpdir } from "os"
import { join } from "path"
import type { ConnectorAccount, ConnectorEvent } from "../../core/channels/connector"
import { ANYONE_CHAT, WhatsAppBusinessConnector, maskNumber, type DeliveryEvent } from "./connector"
import { FakeGraph } from "./fake-graph"

const PN = "106540352242922", TOKEN = "tok", SECRET = "app-secret", VERIFY = "verify-me", CUST = "16505551234", SELF = "15550783881"
const scratch = mkdtempSync(join(process.env.MUX_TEST_TMP ?? tmpdir(), "wab-"))
afterAll(() => { rmSync(scratch, { recursive: true, force: true }); fake.stop() })

const fake = new FakeGraph({ phoneNumberId: PN, accessToken: TOKEN, displayPhoneNumber: SELF, verifiedName: "Acme Support", wabaId: "WABA1",
  templates: [
    { name: "hello_world", language: "en_US", status: "APPROVED", category: "UTILITY", components: [{ type: "BODY", text: "Hi {{1}}, order {{2}} shipped" }] } as any,
    { name: "draft_one", language: "en_US", status: "PENDING" },
  ] })
fake.start()

let n = 0
function account(over?: Partial<ConnectorAccount>): ConnectorAccount {
  return { id: `a_${++n}`, how: "business_api", config: { phone_number_id: PN, waba_id: "WABA1" }, secrets: { token: TOKEN, app_secret: SECRET, verify_token: VERIFY }, data_dir: join(scratch, `acc${n}`), ...over }
}
async function open(over?: Partial<ConnectorAccount>) {
  const c = new WhatsAppBusinessConnector({ graphBaseUrl: fake.baseUrl })
  const events: Array<ConnectorEvent | DeliveryEvent> = []
  c.on("event", (e) => events.push(e))
  const acc = account(over)
  await c.openAccount(acc)
  return { c, acc, events }
}
function post(c: WhatsAppBusinessConnector, acc: string, body: unknown, secret = SECRET) {
  const raw = JSON.stringify(body)
  return c.webhook(acc, new Request("https://h-x.relay.supermux.dev/channels/hooks/whatsapp_business/" + acc, { method: "POST", body: raw, headers: { "x-hub-signature-256": FakeGraph.sign(raw, secret), "content-type": "application/json" } }))
}

beforeEach(() => { fake.requests.length = 0; fake.lastInbound.clear() })

describe("connect", () => {
  test("openAccount checks the token: login done with a masked number, then connected", async () => {
    const { events } = await open()
    expect(events).toEqual([
      { type: "login", account: expect.any(String), step: "done", address_masked: maskNumber(SELF), self_ref: PN },
      { type: "status", account: expect.any(String), status: "connected", detail: "Acme Support" },
    ])
    expect(maskNumber(SELF)).not.toContain("0783")
  })
  test("a bad token: login failed and logged_out (a red account), not a silent failure later", async () => {
    const { events, c, acc } = await open({ secrets: { token: "bad", app_secret: SECRET, verify_token: VERIFY } })
    expect(events.map((e) => e.type + ":" + ((e as any).status ?? (e as any).step))).toEqual(["status:logged_out", "login:failed"])
    expect(await c.login(acc.id, { kind: "qr" })).toMatchObject({ ok: false, code: "unsupported" })
  })
  test("missing secrets is an error status naming what is missing", async () => {
    const { events } = await open({ secrets: { token: TOKEN } })
    expect(events).toEqual([{ type: "status", account: expect.any(String), status: "error", detail: "Missing app secret" }])
  })
  test("no verify token given: one is made, kept across restarts, and setupInfo shows it with the callback URL", async () => {
    const acc = account({ secrets: { access_token: TOKEN, app_secret: SECRET } })
    const c = new WhatsAppBusinessConnector({ graphBaseUrl: fake.baseUrl, publicOrigin: () => "https://h-abc.relay.supermux.dev" })
    await c.openAccount(acc)
    const info = c.setupInfo(acc.id)!
    expect(info.callback_url).toBe(`https://h-abc.relay.supermux.dev/channels/hooks/whatsapp_business/${acc.id}`)
    expect(info.verify_token.length).toBeGreaterThanOrEqual(20)
    expect(info.fields).toEqual(["messages"])
    const ok = await c.webhook(acc.id, new Request(`https://x/h?hub.mode=subscribe&hub.verify_token=${info.verify_token}&hub.challenge=42`))
    expect(await ok.text()).toBe("42")
    await c.closeAccount(acc.id)
    const c2 = new WhatsAppBusinessConnector({ graphBaseUrl: fake.baseUrl })
    await c2.openAccount(acc)
    expect(c2.setupInfo(acc.id)).toEqual({ callback_url: undefined, verify_token: info.verify_token, fields: ["messages"] })
    // The broker's webhook_url (contract v2) wins over our own guess.
    await c2.closeAccount(acc.id)
    await c2.openAccount({ ...acc, webhook_url: "https://h-live.relay.supermux.dev/channels/hooks/whatsapp_business/" + acc.id })
    expect(c2.setupInfo(acc.id)!.callback_url).toBe("https://h-live.relay.supermux.dev/channels/hooks/whatsapp_business/" + acc.id)
  })
  test("capabilities: no edit, no delete, react, 24 h window, no groups or mentions", () => {
    const caps = new WhatsAppBusinessConnector().capabilities("a")
    expect(caps).toMatchObject({ edit: { supported: false }, delete: { supported: false }, react: true, groups: false, mentions: false, reply_window_sec: 86400, paid: true, templates: true })
  })
})

describe("webhook", () => {
  test("GET handshake echoes the challenge only with the right verify token", async () => {
    const { c, acc } = await open()
    const ok = await c.webhook(acc.id, new Request(`https://x/h?hub.mode=subscribe&hub.verify_token=${VERIFY}&hub.challenge=987`))
    expect([ok.status, await ok.text()]).toEqual([200, "987"])
    expect((await c.webhook(acc.id, new Request("https://x/h?hub.mode=subscribe&hub.verify_token=no&hub.challenge=1"))).status).toBe(403)
    expect((await c.webhook("a_unknown", new Request("https://x/h"))).status).toBe(404)
  })
  test("a forged POST is refused before parsing and emits nothing", async () => {
    const { c, acc, events } = await open(); events.length = 0
    const r = await post(c, acc.id, fake.inboundText(CUST, "hi"), "wrong-secret")
    expect(r.status).toBe(401)
    expect(events).toEqual([])
  })
  test("a customer text becomes a message event in their direct chat; a retry is de-duplicated", async () => {
    const { c, acc, events } = await open(); events.length = 0
    const body = fake.inboundText(CUST, "Where is my order?", { name: "Sheena" })
    expect((await post(c, acc.id, body)).status).toBe(200)
    expect((await post(c, acc.id, body)).status).toBe(200)
    expect(events).toHaveLength(1)
    expect(events[0]).toMatchObject({ type: "message", account: acc.id, chat: { ref: CUST, name: "Sheena", kind: "direct" }, message: { text: "Where is my order?", sender: { ref: CUST, name: "Sheena", is_self: false }, mentions: [], reply_to: null } })
    expect(c.window(acc.id, CUST).open).toBe(true)
  })
  test("a reply to OUR message is reply_to.sender_is_self (the router's 'reply to the Agent')", async () => {
    const { c, acc, events } = await open()
    await post(c, acc.id, fake.inboundText(CUST, "hi"))
    const sent = await c.send({ account: acc.id, chat: CUST, text: "Hello!" })
    expect(sent.ok).toBe(true)
    events.length = 0
    await post(c, acc.id, fake.inboundText(CUST, "thanks", { replyTo: (sent as any).value.ext_id }))
    expect((events[0] as any).message.reply_to).toEqual({ ext_id: (sent as any).value.ext_id, sender_is_self: true })
  })
  test("reactions, media, statuses (a failed 131047 closes the window), and another number's events are ignored", async () => {
    const { c, acc, events } = await open()
    await post(c, acc.id, fake.inboundText(CUST, "hi")); events.length = 0
    await post(c, acc.id, fake.envelope({ messages: [{ from: CUST, id: "wamid.R1", timestamp: "1750000000", type: "reaction", reaction: { message_id: "wamid.X", emoji: "❤️" } }] }))
    await post(c, acc.id, fake.envelope({ messages: [{ from: CUST, id: "wamid.V1", timestamp: "1750000001", type: "audio", audio: { id: "555", mime_type: "audio/ogg; codecs=opus", voice: true } }] }))
    await post(c, acc.id, fake.status("wamid.S1", CUST, "read"))
    await post(c, acc.id, fake.status("wamid.S2", CUST, "failed", [{ code: 131047, title: "Re-engagement message" }]))
    const other = fake.inboundText(CUST, "not ours"); other.entry[0].changes[0].value.metadata.phone_number_id = "999"
    await post(c, acc.id, other)
    expect(events.map((e) => e.type)).toEqual(["reaction", "message", "delivery", "delivery"])
    expect(events[0]).toMatchObject({ ext_id: "wamid.X", emoji: "❤️", chat: CUST })
    expect((events[1] as any).message.files).toEqual([{ ref: "555", kind: "voice", name: undefined, mime: "audio/ogg; codecs=opus" }])
    expect(events[2]).toMatchObject({ state: "read", ext_id: "wamid.S1" })
    expect(events[3]).toMatchObject({ state: "failed", error: { code: "window_closed" } })
    expect(c.window(acc.id, CUST).open).toBe(false)
  })
})

describe("send", () => {
  test("text inside the window, with a reply", async () => {
    const { c, acc } = await open()
    await post(c, acc.id, fake.inboundText(CUST, "hi", { id: "wamid.IN" }))
    const r = await c.send({ account: acc.id, chat: CUST, text: "On its way — Miso (AI)", reply_to: "wamid.IN" })
    expect(r).toMatchObject({ ok: true, value: { ext_id: expect.stringMatching(/^wamid\./) } })
    expect(fake.sent().at(-1)).toMatchObject({ to: CUST, type: "text", text: { body: "On its way — Miso (AI)" }, context: { message_id: "wamid.IN" } })
  })
  test("outside the window: refused locally as window_closed, no call to Meta; a template still goes", async () => {
    const { c, acc } = await open()
    const r = await c.send({ account: acc.id, chat: CUST, text: "late" })
    expect(r).toMatchObject({ ok: false, code: "window_closed" })
    expect(fake.sent()).toEqual([])
    const t = await c.send({ account: acc.id, chat: CUST, text: "", template: { name: "hello_world", language: "en_US", params: ["Sheena", "42"] } })
    expect(t.ok).toBe(true)
    expect(fake.sent().at(-1).template).toEqual({ name: "hello_world", language: { code: "en_US" }, components: [{ type: "body", parameters: [{ type: "text", text: "Sheena" }, { type: "text", text: "42" }] }] })
  })
  test("Meta's 131047 is authoritative even when our copy said open", async () => {
    const { c, acc } = await open()
    await post(c, acc.id, fake.inboundText(CUST, "hi"))
    fake.lastInbound.delete(CUST) // Meta thinks otherwise
    expect(await c.send({ account: acc.id, chat: CUST, text: "x" })).toMatchObject({ ok: false, code: "window_closed" })
    expect(c.window(acc.id, CUST).open).toBe(false)
  })
  test("files: uploaded, the caption rides on the first captionable file; too large is refused before upload", async () => {
    const { c, acc } = await open()
    await post(c, acc.id, fake.inboundText(CUST, "hi"))
    const img = join(scratch, "p.png"); writeFileSync(img, new Uint8Array([137, 80, 78, 71]))
    const r = await c.send({ account: acc.id, chat: CUST, text: "Your receipt", files: [{ path: img, kind: "photo", name: "p.png", mime: "image/png" }] })
    expect(r.ok).toBe(true)
    expect(fake.sent()).toEqual([expect.objectContaining({ type: "image", image: { id: expect.any(String), caption: "Your receipt" } })])
    const big = join(scratch, "big.webp"); writeFileSync(big, new Uint8Array(600 * 1024))
    expect(await c.send({ account: acc.id, chat: CUST, text: "", files: [{ path: big, kind: "sticker", name: "big.webp" }] })).toMatchObject({ ok: false, code: "too_large" })
  })
  test("voice has no caption, so the text follows as its own message", async () => {
    const { c, acc } = await open()
    await post(c, acc.id, fake.inboundText(CUST, "hi"))
    const ogg = join(scratch, "v.ogg"); writeFileSync(ogg, new Uint8Array([1, 2]))
    await c.send({ account: acc.id, chat: CUST, text: "Listen", files: [{ path: ogg, kind: "voice", name: "v.ogg", mime: "audio/ogg" }] })
    expect(fake.sent().map((m) => m.type)).toEqual(["audio", "text"])
  })
  test("the anyone room is never a recipient; edit and delete are unsupported", async () => {
    const { c, acc } = await open()
    expect(await c.send({ account: acc.id, chat: ANYONE_CHAT, text: "x" })).toMatchObject({ ok: false, code: "not_found" })
    expect(await c.edit()).toMatchObject({ ok: false, code: "unsupported" })
    expect(await c.delete()).toMatchObject({ ok: false, code: "unsupported" })
  })
  test("rate limit maps to rate_limited with a retry; a dead token flips the account to logged_out", async () => {
    const { c, acc, events } = await open()
    await post(c, acc.id, fake.inboundText(CUST, "hi"))
    fake.failNext = { status: 400, code: 130429, message: "Rate limit hit" }
    expect(await c.send({ account: acc.id, chat: CUST, text: "x" })).toMatchObject({ ok: false, code: "rate_limited", retry_after_sec: 60 })
    fake.failNext = { status: 401, code: 190, message: "Error validating access token" }
    events.length = 0
    expect(await c.send({ account: acc.id, chat: CUST, text: "x" })).toMatchObject({ ok: false, code: "logged_out" })
    expect(events).toEqual([expect.objectContaining({ type: "status", status: "logged_out" })])
  })
  test("react inside the window; mark read sends the newest id only", async () => {
    const { c, acc } = await open()
    await post(c, acc.id, fake.inboundText(CUST, "hi", { id: "wamid.A" }))
    expect(await c.react(acc.id, CUST, "wamid.A", "👍")).toEqual({ ok: true, value: undefined })
    expect(await c.markRead(acc.id, CUST, ["wamid.0", "wamid.A"])).toEqual({ ok: true, value: undefined })
    expect(fake.requests.at(-1)!.json).toMatchObject({ status: "read", message_id: "wamid.A" })
  })
})

describe("room picker, templates, files, state", () => {
  test("listChats: the anyone room first, then customers newest first with their names", async () => {
    const { c, acc } = await open()
    await post(c, acc.id, fake.inboundText("111111111", "a", { name: "Ali", ts: Date.now() - 60_000 }))
    await post(c, acc.id, fake.inboundText("222222222", "b", { name: "Bea" }))
    const r = await c.listChats(acc.id)
    expect(r.ok && r.value.map((x) => [x.chat_ref, x.name, x.kind])).toEqual([[ANYONE_CHAT, "Anyone who writes in", "anyone"], ["222222222", "Bea", "direct"], ["111111111", "Ali", "direct"]])
  })
  test("templates: approved only, with the body's parameter count", async () => {
    const { c, acc } = await open()
    expect(await c.templates(acc.id)).toEqual({ ok: true, value: [{ name: "hello_world", language: "en_US", category: "UTILITY", params: 2 }] })
  })
  test("fetchFile downloads into the account's data dir (0600)", async () => {
    const { c, acc } = await open()
    fake.addMedia("777", new Uint8Array([9, 9, 9]), "image/jpeg")
    const r = await c.fetchFile(acc.id, "777")
    expect(r.ok).toBe(true)
    const p = (r as any).value.path as string
    expect(p.startsWith(acc.data_dir)).toBe(true)
    expect(Array.from(readFileSync(p))).toEqual([9, 9, 9])
    if (process.platform !== "win32") expect(statSync(p).mode & 0o777).toBe(0o600) // Windows has no POSIX modes (reports 0666)
  })
  test("windows, names and our sent ids survive a restart (a reply after restart is still 'to us')", async () => {
    const { c, acc } = await open()
    await post(c, acc.id, fake.inboundText(CUST, "hi", { name: "Sheena" }))
    const sent = await c.send({ account: acc.id, chat: CUST, text: "yo" })
    await c.closeAccount(acc.id)
    const c2 = new WhatsAppBusinessConnector({ graphBaseUrl: fake.baseUrl })
    const ev: any[] = []; c2.on("event", (e) => ev.push(e))
    await c2.openAccount(acc)
    expect(c2.window(acc.id, CUST).open).toBe(true)
    await post(c2, acc.id, fake.inboundText(CUST, "ok", { replyTo: (sent as any).value.ext_id }))
    expect(ev.at(-1).message.reply_to.sender_is_self).toBe(true)
    if (process.platform !== "win32") expect(statSync(join(acc.data_dir, "state.json")).mode & 0o777).toBe(0o600) // Windows has no POSIX modes (reports 0666)
  })
})

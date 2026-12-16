import { afterAll, beforeAll, describe, expect, test } from "bun:test"
import { GRAPH_ERROR, GraphClient, GraphError, normalizeRecipient } from "./graph-api"
import { FakeGraph } from "./fake-graph"

const PN = "106540352242922", TOKEN = "test-token", WABA = "102290129340398", CUST = "16505551234"
const fake = new FakeGraph({ phoneNumberId: PN, accessToken: TOKEN, wabaId: WABA, templates: [{ name: "hello_world", language: "en_US", status: "APPROVED", category: "UTILITY" }] })
let c: GraphClient
beforeAll(() => { c = new GraphClient({ phoneNumberId: PN, accessToken: TOKEN, baseUrl: fake.start() }) })
afterAll(() => fake.stop())

describe("GraphClient sends", () => {
  test("text inside the window: Meta's body shape, bearer auth, the wamid back", async () => {
    fake.lastInbound.set(CUST, Date.now())
    const r = await c.sendText("+1 650-555-1234", "Hi there", { replyTo: "wamid.ORIG" })
    expect(r.message_id).toMatch(/^wamid\./)
    expect(r.wa_id).toBe(CUST)
    const req = fake.requests.at(-1)!
    expect(req.path).toBe(`/v27.0/${PN}/messages`)
    expect(req.auth).toBe(`Bearer ${TOKEN}`)
    expect(req.json).toEqual({ messaging_product: "whatsapp", recipient_type: "individual", to: CUST, type: "text", text: { body: "Hi there", preview_url: false }, context: { message_id: "wamid.ORIG" } })
  })

  test("outside the window Meta refuses with 131047, surfaced as GraphError.code", async () => {
    fake.lastInbound.set("15550001111", Date.now() - 25 * 3600 * 1000)
    const e = await c.sendText("15550001111", "late").catch((x) => x)
    expect(e).toBeInstanceOf(GraphError)
    expect(e.code).toBe(GRAPH_ERROR.REENGAGEMENT)
    expect(e.httpStatus).toBe(400)
  })

  test("a template goes through outside the window", async () => {
    const r = await c.sendTemplate("15550001111", { name: "hello_world", language: "en_US", components: [{ type: "body", parameters: [{ type: "text", text: "Ahmet" }] }] })
    expect(r.message_id).toMatch(/^wamid\./)
    expect(fake.requests.at(-1)!.json.template).toEqual({ name: "hello_world", language: { code: "en_US" }, components: [{ type: "body", parameters: [{ type: "text", text: "Ahmet" }] }] })
  })

  test("reaction and media bodies", async () => {
    await c.sendReaction(CUST, "wamid.X", "👍")
    expect(fake.requests.at(-1)!.json).toMatchObject({ type: "reaction", reaction: { message_id: "wamid.X", emoji: "👍" } })
    await c.sendMedia(CUST, "audio", { id: "123" }, { caption: "dropped: audio has no caption" })
    expect(fake.requests.at(-1)!.json.audio).toEqual({ id: "123" })
    await c.sendMedia(CUST, "document", { id: "124" }, { caption: "Invoice", filename: "inv.pdf", replyTo: "wamid.Y" })
    expect(fake.requests.at(-1)!.json).toMatchObject({ type: "document", document: { id: "124", caption: "Invoice", filename: "inv.pdf" }, context: { message_id: "wamid.Y" } })
  })

  test("mark read, with the typing indicator", async () => {
    await c.markRead("wamid.IN1", { typing: true })
    expect(fake.requests.at(-1)!.json).toEqual({ messaging_product: "whatsapp", status: "read", message_id: "wamid.IN1", typing_indicator: { type: "text" } })
  })

  test("a bad token is error 190", async () => {
    const bad = new GraphClient({ phoneNumberId: PN, accessToken: "nope", baseUrl: fake.baseUrl })
    const e = await bad.phoneNumber().catch((x) => x)
    expect(e.code).toBe(GRAPH_ERROR.TOKEN)
  })

  test("failNext passes Meta's code through (rate limit)", async () => {
    fake.failNext = { status: 400, code: 130429, message: "Rate limit hit" }
    const e = await c.sendText(CUST, "x").catch((x) => x)
    expect(e.code).toBe(GRAPH_ERROR.RATE_LIMIT)
    expect(e.message).toContain("Rate limit hit")
  })
})

describe("GraphClient media and account", () => {
  test("upload then download round-trips the bytes, the download carries the bearer", async () => {
    const id = await c.uploadMedia(new Uint8Array([1, 2, 3, 4]), "image/png", "a.png")
    const up = fake.requests.at(-1)!
    expect(up.path).toBe(`/v27.0/${PN}/media`)
    expect(up.form).toMatchObject({ messaging_product: "whatsapp", type: "image/png" })
    const d = await c.downloadMedia(id)
    expect(Array.from(d.bytes)).toEqual([1, 2, 3, 4])
    expect(d.mime).toBe("image/png")
    expect(fake.requests.at(-1)!.auth).toBe(`Bearer ${TOKEN}`)
  })

  test("phoneNumber and templates", async () => {
    expect((await c.phoneNumber()).verified_name).toBe("Test Number")
    expect(await c.templates(WABA)).toEqual([{ name: "hello_world", language: "en_US", status: "APPROVED", category: "UTILITY", components: undefined }])
  })
})

test("normalizeRecipient keeps digits only and refuses empty", () => {
  expect(normalizeRecipient("+90 (532) 000-00-00")).toBe("905320000000")
  expect(() => normalizeRecipient("+")).toThrow()
})

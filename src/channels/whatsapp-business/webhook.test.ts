import { describe, expect, test } from "bun:test"
import { readFileSync } from "fs"
import { join } from "path"
import { parseNotification, verifyMetaSignature, verifySubscription, type WabInboundMessage, type WabStatus } from "./webhook"
import { FakeGraph } from "./fake-graph"

const fx = (n: string) => JSON.parse(readFileSync(join(import.meta.dir, "fixtures", `${n}.json`), "utf8"))
const one = (n: string) => { const r = parseNotification(fx(n)); expect(r.skipped).toEqual([]); expect(r.events.length).toBe(1); return r.events[0]! }

describe("signature", () => {
  const raw = JSON.stringify(fx("text"))
  test("accepts Meta's HMAC over the raw body, refuses tampering, a wrong secret and junk", () => {
    const sig = FakeGraph.sign(raw, "s3cret")
    expect(verifyMetaSignature(raw, sig, "s3cret")).toBe(true)
    expect(verifyMetaSignature(raw + " ", sig, "s3cret")).toBe(false)
    expect(verifyMetaSignature(raw, sig, "other")).toBe(false)
    expect(verifyMetaSignature(raw, null, "s3cret")).toBe(false)
    expect(verifyMetaSignature(raw, "sha256=zz", "s3cret")).toBe(false)
    expect(verifyMetaSignature(raw, sig, "")).toBe(false)
  })
  test("works on bytes (non-ASCII bodies are signed as UTF-8)", () => {
    const body = JSON.stringify({ t: "çay ☕" })
    expect(verifyMetaSignature(new TextEncoder().encode(body), FakeGraph.sign(body, "k"), "k")).toBe(true)
  })
})

describe("subscription handshake", () => {
  test("echoes the challenge only for subscribe + the right token", () => {
    expect(verifySubscription(new URLSearchParams("hub.mode=subscribe&hub.verify_token=tok&hub.challenge=1158201444"), "tok")).toBe("1158201444")
    expect(verifySubscription(new URLSearchParams("hub.mode=subscribe&hub.verify_token=bad&hub.challenge=1"), "tok")).toBeUndefined()
    expect(verifySubscription(new URLSearchParams("hub.mode=other&hub.verify_token=tok&hub.challenge=1"), "tok")).toBeUndefined()
    expect(verifySubscription(new URLSearchParams("hub.mode=subscribe&hub.verify_token=&hub.challenge=1"), "")).toBeUndefined()
  })
})

describe("parseNotification on Meta's sample payloads", () => {
  test("text", () => {
    const e = one("text") as WabInboundMessage
    expect(e).toMatchObject({ type: "message", kind: "text", from: "16505551234", profileName: "Sheena Nelson", phoneNumberId: "106540352242922", wabaId: "102290129340398", text: "Does it come in another color?" })
    expect(e.ts).toBe(new Date(1749416383 * 1000).toISOString())
    expect(e.replyTo).toBeUndefined()
  })
  test("a reply carries context.id and context.from (the router's 'reply to the Agent')", () => {
    expect((one("reply") as WabInboundMessage).replyTo).toEqual({ id: "wamid.HBgLMTY0NjcwNDM1OTUVAgARGBI1QjJGRjI1RDY0RkE4Nzg4QzcA", from: "15550783881" })
  })
  test("reaction", () => {
    expect(one("reaction")).toMatchObject({ kind: "reaction", reaction: { messageId: "wamid.HBgLMTY0NjcwNDM1OTUVAgARGBI1QjJGRjI1RDY0RkE4Nzg4QzcA", emoji: "👍" } })
  })
  test("image with caption, voice note, document", () => {
    expect(one("image")).toMatchObject({ kind: "media", text: "Here is the receipt", media: { kind: "image", id: "1003383421387256", mime: "image/jpeg" } })
    expect(one("voice")).toMatchObject({ kind: "media", media: { kind: "audio", voice: true } })
    expect(one("document")).toMatchObject({ kind: "media", media: { kind: "document", filename: "invoice-42.pdf" } })
  })
  test("location, template button, interactive reply", () => {
    expect(one("location")).toMatchObject({ kind: "location", location: { latitude: 37.483307, name: "Main Office" } })
    expect(one("button")).toMatchObject({ kind: "button", text: "Stop promotions" })
    expect(one("interactive")).toMatchObject({ kind: "interactive", text: "Change" })
  })
  test("unsupported keeps Meta's errors and is not dropped", () => {
    expect(one("unsupported")).toMatchObject({ kind: "unsupported", rawType: "unsupported", errors: [{ code: 131051 }] })
  })
  test("statuses: sent with pricing and the conversation expiry, failed with 131047", () => {
    const s = one("status_sent") as WabStatus
    expect(s).toMatchObject({ type: "status", status: "sent", recipient: "16505551234", pricing: { billable: false, category: "service" }, conversation: { origin: "service" } })
    expect(s.conversation!.expiresAt).toBe(new Date(1750350180 * 1000).toISOString())
    expect((one("status_failed_window") as WabStatus).errors![0]!.code).toBe(131047)
    expect(one("status_read")).toMatchObject({ status: "read" })
  })
  test("other fields are surfaced, not routed", () => {
    expect(one("template_status")).toMatchObject({ type: "other", field: "message_template_status_update" })
  })
  test("user edit and revoke name the original message", () => {
    const base = fx("text")
    const v = base.entry[0].changes[0].value
    v.messages = [
      { from: "16505551234", id: "wamid.E", timestamp: "1750000000", type: "edit", edit: { original_message_id: "wamid.O", message: { type: "text", text: { body: "fixed" } } } },
      { from: "16505551234", id: "wamid.R", timestamp: "1750000001", type: "revoke", revoke: { original_message_id: "wamid.O" } },
    ]
    const r = parseNotification(base)
    expect(r.events).toMatchObject([{ kind: "edit", target: { id: "wamid.O", text: "fixed" } }, { kind: "revoke", target: { id: "wamid.O" } }])
  })
  test("junk never throws; it says what it skipped", () => {
    expect(parseNotification(null).skipped.length).toBe(1)
    expect(parseNotification({ object: "page" }).events).toEqual([])
    const r = parseNotification({ object: "whatsapp_business_account", entry: [{ changes: [{ field: "messages", value: { messages: [{ type: "text" }] } }] }] })
    expect(r.events).toEqual([])
    expect(r.skipped).toEqual(["messages change without metadata.phone_number_id"])
  })
})

describe("usernames (BSUID) and reaction removal", () => {
  test("a message with only from_user_id routes by the BSUID and keeps the profile name", () => {
    const b = fx("text"); const v = b.entry[0].changes[0].value
    v.contacts = [{ profile: { name: "Sheena Nelson" }, user_id: "US.13491208655302741918" }]
    delete v.messages[0].from; v.messages[0].from_user_id = "US.13491208655302741918"
    expect(parseNotification(b).events[0]).toMatchObject({ from: "US.13491208655302741918", userId: "US.13491208655302741918", profileName: "Sheena Nelson" })
  })
  test("a removed reaction (no emoji) parses as emoji ''", () => {
    const b = fx("reaction"); delete b.entry[0].changes[0].value.messages[0].reaction.emoji
    expect(parseNotification(b).events[0]).toMatchObject({ kind: "reaction", reaction: { emoji: "" } })
  })
  test("a delivered status keyed by recipient_user_id", () => {
    const b = fx("status_read"); const st = b.entry[0].changes[0].value.statuses[0]
    delete st.recipient_id; st.recipient_user_id = "US.1"; st.status = "delivered"
    expect(parseNotification(b).events[0]).toMatchObject({ status: "delivered", recipient: "US.1" })
  })
})

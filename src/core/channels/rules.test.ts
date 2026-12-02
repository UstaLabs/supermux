import { describe, expect, test } from "bun:test"
import { checkChangeWindow, decideSend, decideWake, makeHandle, nextSummaryAt, SendRateLimiter, type WakeInput } from "./rules"
import type { ConnectorCapabilities } from "./connector"

const base = (over: Partial<WakeInput> = {}, msg: Partial<WakeInput["msg"]> = {}): WakeInput => ({
  room: { kind: "group", looks: "mention", who: "everyone", people: [], trigger_word: null },
  account: { own_identity: false, how: "linked_number" },
  agentName: "Miso",
  msg: { text: "hello", mentions: [], sender: { ref: "x", name: "Ayşe", is_self: false }, ...msg },
  senderRef: "ref-ayse",
  fromOwner: false,
  replyTo: null,
  ...over,
})

describe("decideWake", () => {
  test("a mention room ignores plain chatter and the Agent's name typed as text", () => {
    expect(decideWake(base())).toEqual({ state: "not_mentioned", via: null })
    expect(decideWake(base({}, { text: "@Miso add milk" }))).toEqual({ state: "not_mentioned", via: null })
  })
  test("a native mention of the account wakes on a spare number", () => {
    expect(decideWake(base({}, { mentions: [{ ref: "self", is_self: true }] }))).toEqual({ state: "woke", via: "mention" })
  })
  test("on the owner's own number a mention of the number is his; the trigger word stands in", () => {
    const own = { account: { own_identity: true, how: "linked_number" as const } }
    expect(decideWake(base(own, { mentions: [{ ref: "self", is_self: true }] })).state).toBe("not_mentioned")
    expect(decideWake(base(own, { text: "miso, what's for dinner?" }))).toEqual({ state: "woke", via: "word" })
    expect(decideWake(base({ ...own, room: { kind: "group", looks: "mention", who: "everyone", people: [], trigger_word: "Hey bot" } }, { text: "hey bot do it" })).via).toBe("word")
  })
  test("a reply to the Agent's message wakes; a reply to the owner's does not", () => {
    expect(decideWake(base({ replyTo: "agent" }))).toEqual({ state: "woke", via: "reply" })
    expect(decideWake(base({ replyTo: "owner" })).state).toBe("not_mentioned")
    expect(decideWake(base({ replyTo: "unknown_self" })).via).toBe("reply")
    expect(decideWake(base({ replyTo: "unknown_self", account: { own_identity: true, how: "linked_number" } })).state).toBe("not_mentioned")
  })
  test("who: only me / people I choose", () => {
    const me = { room: { kind: "group" as const, looks: "every" as const, who: "me" as const, people: [], trigger_word: null } }
    expect(decideWake(base(me)).state).toBe("not_allowed")
    const people = { room: { kind: "group" as const, looks: "mention" as const, who: "people" as const, people: ["ref-ayse"], trigger_word: null } }
    expect(decideWake(base({ ...people, replyTo: "agent" })).state).toBe("woke")
    expect(decideWake(base({ ...people, replyTo: "agent", senderRef: "ref-other" })).state).toBe("not_allowed")
  })
  test("every-message rooms wake on everything allowed; the owner's chatter stays context", () => {
    const every = { room: { kind: "direct" as const, looks: "every" as const, who: "everyone" as const, people: [], trigger_word: null } }
    expect(decideWake(base(every))).toEqual({ state: "woke", via: "dm" })
    expect(decideWake(base({ ...every, fromOwner: true }))).toEqual({ state: "context", via: null })
    expect(decideWake(base({ ...every, fromOwner: true, replyTo: "agent" }))).toEqual({ state: "woke", via: "reply" })
  })
  test("schedule rooms queue; bots past the hop limit never wake", () => {
    expect(decideWake(base({ room: { kind: "label", looks: "schedule", who: "everyone", people: [], trigger_word: null }, replyTo: "agent" })).state).toBe("queued_for_summary")
    expect(decideWake(base({ replyTo: "agent" }, { sender: { ref: "b", name: "Bot", is_self: false, is_bot: true }, hops: 4 })).state).toBe("context")
  })
})

describe("decideSend", () => {
  test("the room decides for the Agent; the owner is never bound", () => {
    expect(decideSend({ may: "send", name: "R" }, false).kind).toBe("send")
    expect(decideSend({ may: "ask", name: "R" }, false).kind).toBe("draft")
    expect(decideSend({ may: "never", name: "Clinic" }, false)).toMatchObject({ kind: "refuse", code: "read_only" })
    expect(decideSend({ may: "never", name: "Clinic" }, true).kind).toBe("send")
  })
})

describe("limits", () => {
  const caps = { edit: { supported: true, window_sec: 900 }, delete: { supported: false, window_sec: null } } as ConnectorCapabilities
  test("edit window and unsupported deletes", () => {
    const now = new Date("2026-12-02T10:00:00Z")
    expect(checkChangeWindow("edit", caps, "WhatsApp", "2026-12-02T09:50:00Z", now).ok).toBe(true)
    expect(checkChangeWindow("edit", caps, "WhatsApp", "2026-12-02T08:00:00Z", now)).toMatchObject({ ok: false, code: "window_closed" })
    expect(checkChangeWindow("delete", caps, "Email", "2026-12-02T09:59:00Z", now)).toMatchObject({ ok: false, code: "unsupported" })
  })
  test("rate limiter", () => {
    let t = 0
    const rl = new SendRateLimiter(() => t)
    for (let i = 0; i < 3; i++) expect(rl.take("a", 3).ok).toBe(true)
    expect(rl.take("a", 3)).toEqual({ ok: false, retry_after_sec: 60 })
    t = 60_001
    expect(rl.take("a", 3).ok).toBe(true)
    expect(rl.take("b", null).ok).toBe(true)
  })
  test("handles and summary times", () => {
    expect(makeHandle("Dr. Yılmaz Clinic", new Set())).toBe("dr-yilmaz-clinic")
    expect(makeHandle("Ev 🏠", new Set(["ev"]))).toBe("ev-2")
    const from = new Date(2026, 11, 2, 18, 30)
    expect(nextSummaryAt(["18:00", "09:00"], from)!.getHours()).toBe(9)
    expect(nextSummaryAt(["bad"], from)).toBeNull()
  })
})

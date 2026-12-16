import { describe, expect, test } from "bun:test"
import { cleanKeys, createNotificationLedger, notificationKey, type ClearPayload, type NotificationsClearedFrame } from "./clear"
import type { PushPayload, PushSender } from "./sender"
import type { NativePushSender } from "./native-sender"

const ts = "2026-12-03T00:00:00.000Z"

describe("notificationKey", () => {
  test("names what the notification is about", () => {
    expect(notificationKey({ session: "a", sessionId: "s1", ts })).toBe("chat:s1")
    expect(notificationKey({ session: "a", sessionId: "s1", ts, request: { requestId: "r1", kind: "permission", options: [] } })).toBe("request:r1")
    expect(notificationKey({ session: "Todo", ts, applet: "todo" })).toBe("applet:todo")
    expect(notificationKey({ session: "Todo", ts, applet: "todo", open: "/a/todo/runs" })).toBe("applet:todo:/a/todo/runs")
    expect(notificationKey({ session: "x", ts, open: "/settings/channels/request:q1" })).toBe("open:/settings/channels/request:q1")
    expect(notificationKey({ session: "x", sessionId: "s1", ts, key: "channels:draft:d1", request: { requestId: "ch:draft:d1", kind: "question", options: [] } })).toBe("channels:draft:d1")
    expect(notificationKey({ session: "curator", ts })).toBeUndefined()
  })
})

test("cleanKeys keeps strings only, once each, at most 50", () => {
  expect(cleanKeys(["a", "a", "", 3, null, "b"])).toEqual(["a", "b"])
  expect(cleanKeys("a")).toEqual([])
  expect(cleanKeys(Array.from({ length: 80 }, (_, i) => `k${i}`))).toHaveLength(50)
  expect(cleanKeys(["x".repeat(301)])).toEqual([])
})

function rig(o: { platforms?: Record<string, "ios" | "android">; debounceMs?: number; androidGapMs?: number; iosGapMs?: number } = {}) {
  let clock = 1_000_000
  const frames: NotificationsClearedFrame[] = []
  const clears: { device: string; payload: ClearPayload; platform: string }[] = []
  const ledger = createNotificationLedger({
    nativePlatform: (d) => (o.platforms ?? { phone: "android", ipad: "ios" })[d],
    sendClear: async (device, payload, platform) => { clears.push({ device, payload, platform }) },
    broadcast: (f) => frames.push(f),
    hostId: () => "h1",
    debounceMs: o.debounceMs ?? 0,
    androidGapMs: o.androidGapMs ?? 0,
    iosGapMs: o.iosGapMs ?? 0,
    now: () => clock,
    log: { info() {}, warn() {}, error() {}, debug() {} } as any,
  })
  const webSent: { device: string; payload: PushPayload }[] = []
  const web = ledger.wrapWeb({
    sendToDevice: async (device, payload) => { webSent.push({ device, payload }); return { ok: true } },
    sendToChat: async () => ({ ok: true }),
  } as PushSender)
  const nativeSent: { device: string; payload: any }[] = []
  const native = ledger.wrapNative({
    sendToDevice: async (device, payload) => { nativeSent.push({ device, payload }); return { ok: true } },
  } as NativePushSender)
  return { ledger, frames, clears, web, webSent, native, nativeSent, tick: (ms: number) => { clock += ms } }
}

const wait = (ms = 5) => new Promise((r) => setTimeout(r, ms))

describe("ledger", () => {
  test("a push is tagged with its key", async () => {
    const r = rig()
    await r.web.sendToDevice("laptop", { session: "a", sessionId: "s1", ts })
    await r.native.sendToDevice("phone", { session: "a", sessionId: "s1", ts })
    expect(r.webSent[0]!.payload.key).toBe("chat:s1")
    expect(r.nativeSent[0]!.payload.key).toBe("chat:s1")
  })

  test("a clear tells every app and pushes only to the phone that has it", async () => {
    const r = rig()
    await r.native.sendToDevice("phone", { session: "a", sessionId: "s1", ts })
    await r.native.sendToDevice("ipad", { session: "a", sessionId: "s2", ts })
    r.ledger.cleared(["chat:s1"])
    expect(r.frames).toEqual([{ type: "notifications_cleared", keys: ["chat:s1"] }])
    await wait()
    expect(r.clears).toEqual([{ device: "phone", platform: "android", payload: { clear: ["chat:s1"], hostId: "h1", ts: expect.any(String) } }])
  })

  test("nothing outstanding, nothing pushed (and a second clear of the same key is free)", async () => {
    const r = rig()
    r.ledger.cleared(["chat:s1"])
    await r.native.sendToDevice("phone", { session: "a", sessionId: "s1", ts })
    r.ledger.cleared(["chat:s1"])
    r.ledger.cleared(["chat:s1"])
    await wait()
    expect(r.clears).toHaveLength(1)
    expect(r.frames).toHaveLength(3)
  })

  test("the device that did it is spared", async () => {
    const r = rig()
    await r.native.sendToDevice("phone", { session: "a", sessionId: "s1", ts })
    r.ledger.cleared(["chat:s1"], { except: ["phone"] })
    await wait()
    expect(r.clears).toEqual([])
    // ... and nothing is carried to its next push either.
    await r.native.sendToDevice("phone", { session: "a", sessionId: "s2", ts })
    expect(r.nativeSent[1]!.payload.clear).toBeUndefined()
  })

  test("web gets no push: its clears ride its next notification", async () => {
    const r = rig()
    await r.web.sendToDevice("laptop", { session: "a", sessionId: "s1", ts })
    r.ledger.cleared(["chat:s1"])
    await wait()
    expect(r.clears).toEqual([])
    await r.web.sendToDevice("laptop", { session: "b", sessionId: "s2", ts })
    expect(r.webSent[1]!.payload.clear).toEqual(["chat:s1"])
    await r.web.sendToDevice("laptop", { session: "b", sessionId: "s3", ts })
    expect(r.webSent[2]!.payload.clear).toBeUndefined()
  })

  test("a new notification for the same key is never closed by an older clear", async () => {
    const r = rig()
    await r.web.sendToDevice("laptop", { session: "a", sessionId: "s1", ts })
    r.ledger.cleared(["chat:s1"])
    await r.web.sendToDevice("laptop", { session: "a", sessionId: "s1", ts })
    expect(r.webSent[1]!.payload.clear).toBeUndefined()
    expect(r.ledger.takeForConnect("laptop")).toEqual([])
  })

  test("a device that connects gets what it missed, once", async () => {
    const r = rig()
    await r.web.sendToDevice("laptop", { session: "a", sessionId: "s1", ts })
    await r.native.sendToDevice("laptop", { session: "a", request: { requestId: "r1", kind: "question", options: [] }, ts })
    r.ledger.cleared(["chat:s1", "request:r1"])
    expect(r.ledger.takeForConnect("laptop").sort()).toEqual(["chat:s1", "request:r1"])
    expect(r.ledger.takeForConnect("laptop")).toEqual([])
  })

  test("clears to one phone are gathered, then held to its gap", async () => {
    const r = rig({ debounceMs: 20, iosGapMs: 60_000 })
    for (const s of ["s1", "s2", "s3"]) await r.native.sendToDevice("ipad", { session: "a", sessionId: s, ts })
    r.ledger.cleared(["chat:s1"])
    r.ledger.cleared(["chat:s2"])
    await wait(40)
    expect(r.clears.map((c) => c.payload.clear)).toEqual([["chat:s1", "chat:s2"]])
    r.ledger.cleared(["chat:s3"])
    await wait(40)
    expect(r.clears).toHaveLength(1) // inside the 60 s gap: waits (and rides the next notification meanwhile)
    r.ledger.stop()
  })

  test("a widget refresh passes the native wrapper untouched", async () => {
    const r = rig()
    await r.native.sendToDevice("phone", { widget: "todo", ts } as any)
    expect(r.nativeSent[0]!.payload).toEqual({ widget: "todo", ts })
  })

  test("a failed push keeps the clears it would have carried", async () => {
    const r = rig()
    await r.web.sendToDevice("laptop", { session: "a", sessionId: "s1", ts })
    r.ledger.cleared(["chat:s1"])
    const failing = r.ledger.wrapWeb({ sendToDevice: async () => ({ ok: false, gone: false }), sendToChat: async () => ({ ok: true }) } as PushSender)
    await failing.sendToDevice("laptop", { session: "b", sessionId: "s2", ts })
    expect(r.ledger.takeForConnect("laptop")).toEqual(["chat:s1"])
  })
})

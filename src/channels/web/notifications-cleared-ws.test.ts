// #190 end to end through the real web channel and the real ledger: a phone that got a notification, a laptop that
// swipes the same one away (POST /notifications/seen), and an open app that gets `notifications_cleared` at once; the
// phone gets one clear push; a device that was away gets the clears it missed right after its snapshot.
import { afterEach, expect, test } from "bun:test"
import { mkdtempSync } from "fs"
import { join } from "path"
import { tmpdir } from "os"
import { WebChannel, type WebChannelOpts } from "./index"
import { DeviceStore } from "./device-store"
import { createNotificationLedger, type ClearPayload } from "../../core/push/clear"
import type { NativePushSender } from "../../core/push/native-sender"

let channel: WebChannel | undefined
afterEach(async () => { if (channel) { await channel.stop(); channel = undefined } })

async function boot() {
  const dir = mkdtempSync(join(tmpdir(), "mux-clear-"))
  const devicesFile = join(dir, "devices.json")
  const clears: { device: string; payload: ClearPayload }[] = []
  const ledger = createNotificationLedger({
    nativePlatform: (d) => (d === "pixel" ? "android" : undefined),
    sendClear: async (device, payload) => { clears.push({ device, payload }) },
    broadcast: (f) => channel?.broadcastToAll(f),
    debounceMs: 0,
    log: { info() {}, warn() {}, error() {}, debug() {} } as any,
  })
  const opts: WebChannelOpts = {
    port: 0, devicesFile, publicUrl: "http://localhost",
    getSessionsSnapshot: () => [{ id: "s1", name: "alpha", workdir: "/w", mute: false, connected: true }] as any,
    getSessionLog: () => [], getSessionActivity: () => [], getSessionCommands: () => [], getSessionCommandsResolved: () => true,
    setMute: () => {}, onSendFromWeb: () => {},
    notificationsSeen: (device, keys) => ledger.cleared(keys, { except: [device] }),
    takeNotificationClears: (device) => ledger.takeForConnect(device),
  }
  channel = new WebChannel(opts)
  await channel.start()
  const store = new DeviceStore(devicesFile)
  return { ledger, clears, laptop: store.mint("laptop").token, tablet: store.mint("tablet").token }
}

async function connect(token: string) {
  const ws = new WebSocket(`ws://127.0.0.1:${channel!.boundPort}/ws`, { headers: { Authorization: `Bearer ${token}` } } as any)
  await new Promise<void>((resolve, reject) => { ws.onopen = () => resolve(); ws.onerror = reject })
  const frames: any[] = []
  let gotSnapshot!: () => void
  const snapshot = new Promise<void>((r) => { gotSnapshot = r })
  ws.onmessage = (e) => { const f = JSON.parse(String(e.data)); if (f.type === "snapshot") gotSnapshot(); else frames.push(f) }
  ws.send(JSON.stringify({ type: "subscribe" }))
  await snapshot
  return { ws, frames }
}

async function until(check: () => boolean, ms = 2000) {
  const end = Date.now() + ms
  while (!check()) { if (Date.now() > end) throw new Error("timed out"); await Bun.sleep(10) }
}

test("a swipe on one device: open apps hear it at once, the phone that has it gets a clear push", async () => {
  const r = await boot()
  // The phone (native) and the tablet (web) were both sent the chat's notification.
  const native = r.ledger.wrapNative({ sendToDevice: async () => ({ ok: true }) } as NativePushSender)
  await native.sendToDevice("pixel", { session: "alpha", sessionId: "s1", ts: "t" })
  r.ledger.sent("web", "tablet", "chat:s1")
  const open = await connect(r.laptop)

  const res = await fetch(`http://127.0.0.1:${channel!.boundPort}/notifications/seen`, {
    method: "POST", headers: { authorization: `Bearer ${r.laptop}`, "content-type": "application/json" },
    body: JSON.stringify({ keys: ["chat:s1"] }),
  })
  expect(res.status).toBe(200)
  await until(() => open.frames.some((f) => f.type === "notifications_cleared"))
  expect(open.frames.find((f) => f.type === "notifications_cleared")).toEqual({ type: "notifications_cleared", keys: ["chat:s1"] })
  await until(() => r.clears.length > 0)
  expect(r.clears.map((c) => [c.device, c.payload.clear])).toEqual([["pixel", ["chat:s1"]]])

  // The tablet was away: it gets what it missed right after its snapshot, once.
  const tablet = await connect(r.tablet)
  await until(() => tablet.frames.some((f) => f.type === "notifications_cleared"))
  expect(tablet.frames.filter((f) => f.type === "notifications_cleared")).toEqual([{ type: "notifications_cleared", keys: ["chat:s1"] }])
  const again = await connect(r.tablet)
  await Bun.sleep(50)
  expect(again.frames.filter((f) => f.type === "notifications_cleared")).toEqual([])
  for (const c of [open, tablet, again]) c.ws.close()
  r.ledger.stop()
})

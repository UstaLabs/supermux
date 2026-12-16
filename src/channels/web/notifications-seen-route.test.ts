// #190: POST /notifications/seen — a notification tapped or swiped away on one device comes off the others.
import { afterEach, expect, test } from "bun:test"
import { mkdtempSync } from "fs"
import { join } from "path"
import { tmpdir } from "os"
import { WebChannel, type WebChannelOpts } from "./index"
import { DeviceStore } from "./device-store"

let channel: WebChannel | undefined
afterEach(async () => { if (channel) { await channel.stop(); channel = undefined } })
const base = () => `http://127.0.0.1:${channel!.boundPort}`

async function boot(opts: Partial<WebChannelOpts>): Promise<string> {
  const dir = mkdtempSync(join(tmpdir(), "mux-notif-seen-"))
  const devicesFile = join(dir, "devices.json")
  channel = new WebChannel({
    port: 0, devicesFile, publicUrl: "http://localhost",
    getSessionsSnapshot: () => [], getSessionLog: () => [], setMute: () => {}, onSendFromWeb: () => {},
    ...opts,
  })
  await channel.start()
  return new DeviceStore(devicesFile).mint("pixel").token
}

const post = (token: string | null, body: unknown) => fetch(`${base()}/notifications/seen`, {
  method: "POST",
  headers: { "content-type": "application/json", ...(token ? { authorization: `Bearer ${token}` } : {}) },
  body: JSON.stringify(body),
})

test("hands the device and its clean keys to notificationsSeen", async () => {
  const seen: Array<[string, string[]]> = []
  const token = await boot({ notificationsSeen: (d, k) => { seen.push([d, k]) } })
  const res = await post(token, { keys: ["chat:s1", "chat:s1", 7, "request:r1"] })
  expect(res.status).toBe(200)
  expect(seen).toEqual([["pixel", ["chat:s1", "request:r1"]]])
})

test("no keys is a 400; no token is refused", async () => {
  const seen: unknown[] = []
  const token = await boot({ notificationsSeen: (...a) => { seen.push(a) } })
  expect((await post(token, { keys: [] })).status).toBe(400)
  expect((await post(null, { keys: ["chat:s1"] })).status).toBe(401)
  expect(seen).toEqual([])
})

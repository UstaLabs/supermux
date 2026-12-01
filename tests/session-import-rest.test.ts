// #169: GET /sessions/importable and POST /sessions/import — the routes' checks and the actor they pass on.
import { test, expect, beforeEach, afterEach } from "bun:test"
import { existsSync, unlinkSync } from "fs"
import { WebChannel, __resetAuthFailures } from "../src/channels/web"
import { DeviceStore } from "../src/channels/web/device-store"

const DEV_PATH = `/tmp/devices-session-import-${process.pid}.json`
let PORT = 0
let ch: WebChannel
let token: string
const calls: unknown[][] = []

beforeEach(async () => {
  __resetAuthFailures()
  calls.length = 0
  if (existsSync(DEV_PATH)) unlinkSync(DEV_PATH)
  token = new DeviceStore(DEV_PATH).mint("pixel").token
  ch = new WebChannel({
    port: 0, devicesFile: DEV_PATH, publicUrl: "http://127.0.0.1", staticDir: undefined,
    getSessionsSnapshot: () => [], getSessionLog: () => [], setMute: () => {}, onSendFromWeb: () => {},
    listImportable: (agent: string, days: number) => { calls.push(["list", agent, days]); return [{ agent: "claude", id: "a", cwd: "/w", title: "T", firstPrompt: "T", updatedAt: 1, bytes: 2, live: false }] },
    importSessions: async (agent: string, ids: string[], by: string) => { calls.push(["import", agent, ids, by]); return ids.map((id) => ({ id, ok: true, sessionId: `s-${id}`, name: "T" })) },
  } as any)
  await ch.start()
  PORT = ch.boundPort
})

afterEach(async () => {
  await ch.stop()
  if (existsSync(DEV_PATH)) unlinkSync(DEV_PATH)
})

const auth = () => ({ Cookie: `cmux_token=${token}`, Origin: "http://127.0.0.1", "content-type": "application/json" })

test("GET /sessions/importable lists an agent's conversations, with the days filter", async () => {
  const res = await fetch(`http://127.0.0.1:${PORT}/sessions/importable?agent=claude&days=30`, { headers: auth() })
  expect(res.status).toBe(200)
  expect(await res.json()).toMatchObject({ agent: "claude", sessions: [{ id: "a", title: "T" }] })
  expect(calls).toEqual([["list", "claude", 30]])
})

test("an agent that can't be imported from yet is refused, and both routes need a paired device", async () => {
  expect((await fetch(`http://127.0.0.1:${PORT}/sessions/importable?agent=nope`, { headers: auth() })).status).toBe(400)
  expect((await fetch(`http://127.0.0.1:${PORT}/sessions/importable`)).status).toBe(401)
  expect((await fetch(`http://127.0.0.1:${PORT}/sessions/import`, { method: "POST", body: "{}" })).status).toBe(401)
})

test("POST /sessions/import passes the ids and the device as the actor", async () => {
  const res = await fetch(`http://127.0.0.1:${PORT}/sessions/import`, { method: "POST", headers: auth(), body: JSON.stringify({ agent: "claude", ids: ["a", "b", 3] }) })
  expect(res.status).toBe(200)
  expect(await res.json()).toEqual({ results: [{ id: "a", ok: true, sessionId: "s-a", name: "T" }, { id: "b", ok: true, sessionId: "s-b", name: "T" }] })
  expect(calls).toEqual([["import", "claude", ["a", "b"], JSON.stringify({ kind: "device", name: "pixel" })]])
  expect((await fetch(`http://127.0.0.1:${PORT}/sessions/import`, { method: "POST", headers: auth(), body: JSON.stringify({ ids: [] }) })).status).toBe(400)
})

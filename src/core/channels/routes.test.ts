import { expect, test } from "bun:test"
import { openDb, runMigrations } from "../storage/db"
import { MIGRATIONS } from "../storage/migrations"
import { ChannelsCore, type ChannelsPorts } from "./core"
import { LoopbackConnector } from "./loopback"
import { channelsRoute } from "./routes"

const by = { kind: "owner" as const, user: "owner", device: "t" }
const ports = {
  sessions: { get: (id: string) => id === "s1" ? { id, name: "Miso", isAgent: true } : null, agents: () => [] },
  wake: async () => ({ handed: true }), note: () => {}, broadcast: () => {}, needsYou: () => {},
  secrets: { get: async () => undefined, put: async () => {}, delete: async () => {} },
  files: { put: async () => "f", path: async () => null }, dataDir: "/nonexistent", ownerName: () => "the owner",
  log: { info: () => {}, error: () => {} },
} satisfies ChannelsPorts

test("routes: snapshot, create, errors carry a code and the matching HTTP status; other paths are not ours", async () => {
  const db = openDb(":memory:"); runMigrations(db, MIGRATIONS)
  const core = new ChannelsCore(db, ports, { batchMs: 0 }); core.register(new LoopbackConnector()); await core.start({ tickMs: 0 })
  const call = (method: string, path: string, body?: unknown) => channelsRoute(core, new Request(`http://x${path}`, { method, ...(body ? { body: JSON.stringify(body) } : {}) }), path.split("?")[0]!, method, by)
  expect(await channelsRoute(core, new Request("http://x/sessions"), "/sessions", "GET", by)).toBeNull()
  expect(((await (await call("GET", "/channels"))!.json()) as any).accounts).toEqual([])
  const acc: any = await (await call("POST", "/channels/accounts", { service: "loopback", how: "loopback", label: "L" }))!.json()
  expect(acc.account.status).toBe("connected")
  const bad = (await call("POST", "/channels/rooms", { account_id: acc.account.id, chat_ref: "g", agent: "nobody" }))!
  expect(bad.status).toBe(404)
  expect(await bad.json()).toMatchObject({ code: "not_found" })
  const room: any = await (await call("POST", "/channels/rooms", { account_id: acc.account.id, chat_ref: "g", agent: "s1", name: "G", kind: "group" }))!.json()
  expect(room.room).toMatchObject({ handle: "g", may: "ask", agent_name: "Miso" })
  expect((await call("PATCH", `/channels/rooms/${room.room.id}`, { may: "maybe" }))!.status).toBe(400)
  expect((await call("POST", "/channels/drafts/d_nope/send", {}))!.status).toBe(404)
  expect((await call("GET", `/channels/rooms/${room.room.id}/messages`))!.status).toBe(200)
  expect((await channelsRoute(undefined, new Request("http://x/channels"), "/channels", "GET", by))!.status).toBe(503)
})

// #191 through the real channel: an app socket says which tabs it runs (browser_live), gets a session's browser_cmd
// and answers it (browser_result); the user's message from a device makes it the device for that session's new tabs;
// the socket closing fails what it was running with asleep; Stop from the app refuses the session there.
import { afterEach, expect, test } from "bun:test"
import { mkdtempSync } from "fs"
import { join } from "path"
import { tmpdir } from "os"
import { WebChannel, type WebChannelOpts } from "./index"
import { DeviceStore } from "./device-store"

let channel: WebChannel | undefined
afterEach(async () => { if (channel) { await channel.stop(); channel = undefined } })

const VIEW = "aaaaaaaa-0000-4000-8000-000000000001"
async function boot(): Promise<{ mac: string; fold: string; added: any[] }> {
  const dir = mkdtempSync(join(tmpdir(), "mux-browser-"))
  const devicesFile = join(dir, "devices.json")
  const views: any[] = [{ id: "chat-1", workspace_id: "w1", kind: "chat", state: { sessionId: "a" } }, { id: VIEW, workspace_id: "w1", kind: "browser", title: "docs", state: { url: "https://docs.example/" } }]
  const added: any[] = []
  const ws = () => ({ id: "w1", name: "work", status: "active", workdir: "/w", layout: {}, name_locked: false, sort_order: 0, created_at: "", views })
  const opts: WebChannelOpts = {
    port: 0, devicesFile, publicUrl: "http://localhost",
    getSessionsSnapshot: () => [{ id: "a", name: "alpha", workdir: "/w", mute: false, connected: true }] as any,
    getSessionLog: () => [], getSessionActivity: () => [], getSessionCommands: () => [], getSessionCommandsResolved: () => true,
    setMute: () => {}, onSendFromWeb: () => {},
    sessionName: (id) => (id === "a" ? "alpha" : undefined),
    listWorkspaces: () => [ws()] as any,
    getWorkspace: () => ws() as any,
    getWorkspaceView: (id) => views.find((v) => v.id === id),
    addWorkspaceView: (w, a) => { const v = { id: `bbbbbbbb-0000-4000-8000-00000000000${views.length}`, workspace_id: w, kind: a.kind, state: a.state, title: a.title }; views.push(v); added.push(v); return v as any },
    closeWorkspaceView: async (id) => { const i = views.findIndex((v) => v.id === id); if (i >= 0) views.splice(i, 1) },
  }
  channel = new WebChannel(opts)
  await channel.start()
  const store = new DeviceStore(devicesFile)
  return { mac: store.mint("Mac").token, fold: store.mint("Fold").token, added }
}

type Client = { ws: WebSocket; frames: any[] }
async function connect(token: string): Promise<Client> {
  const ws = new WebSocket(`ws://127.0.0.1:${channel!.boundPort}/ws`, { headers: { Authorization: `Bearer ${token}` } } as any)
  await new Promise<void>((resolve, reject) => { ws.onopen = () => resolve(); ws.onerror = reject })
  const frames: any[] = []
  let got!: () => void
  const snap = new Promise<void>((r) => { got = r })
  ws.onmessage = (e) => { const f = JSON.parse(String(e.data)); if (f.type === "snapshot") got(); else frames.push(f) }
  ws.send(JSON.stringify({ type: "subscribe" }))
  await snap
  return { ws, frames }
}
async function until(check: () => boolean, ms = 2000) { const end = Date.now() + ms; while (!check()) { if (Date.now() > end) throw new Error("timed out"); await Bun.sleep(10) } }
const cmds = (c: Client) => c.frames.filter((f) => f.type === "browser_cmd")

test("a command goes to the device running the tab and comes back with its result", async () => {
  const { mac } = await boot()
  const app = await connect(mac)
  app.ws.send(JSON.stringify({ type: "browser_live", views: [VIEW], drive: true, platform: "macos" }))
  await Bun.sleep(30)
  expect(channel!.browser.tabs("a")).toMatchObject([{ tab: "aaaaaaaa", device: "Mac", state: "idle" }])
  const p = channel!.browser.op("a", "browser_click", { tab: "aaaaaaaa", ref: "e3" })
  await until(() => cmds(app).length === 1)
  const c = cmds(app)[0]
  expect(c).toMatchObject({ view: VIEW, verb: "click", args: { ref: "e3" }, session: { id: "a", name: "alpha" } })
  app.ws.send(JSON.stringify({ type: "browser_result", id: c.id, ok: true, value: { summary: "clicked" } }))
  expect(await p).toEqual({ ok: true, value: { summary: "clicked" } })
  app.ws.close()
})

test("open goes to the device the user last messaged the session from; its socket closing fails the command as asleep", async () => {
  const { mac, fold, added } = await boot()
  const m = await connect(mac), f = await connect(fold)
  for (const c of [m, f]) c.ws.send(JSON.stringify({ type: "browser_live", views: [], drive: true }))
  f.ws.send(JSON.stringify({ type: "send", session: "a", op: "reply", args: { text: "find me a puzzle" } }))
  await Bun.sleep(50)
  const p = channel!.browser.op("a", "browser_open", { url: "bazaar.example" })
  await until(() => cmds(f).length === 1)
  expect(cmds(m)).toEqual([])
  expect(added).toMatchObject([{ kind: "browser", state: { url: "https://bazaar.example" } }])
  f.ws.close()
  expect(await p).toMatchObject({ ok: false, code: "asleep" })
  m.ws.close()
})

test("Stop from the app refuses the session on that tab until the user's next message to it", async () => {
  const { mac } = await boot()
  const app = await connect(mac)
  app.ws.send(JSON.stringify({ type: "browser_live", views: [VIEW], drive: true }))
  await Bun.sleep(30)
  app.ws.send(JSON.stringify({ type: "browser_stop", view: VIEW, session: "a" }))
  await Bun.sleep(30)
  expect(await channel!.browser.op("a", "browser_read", { tab: "aaaaaaaa" })).toMatchObject({ ok: false, code: "stopped" })
  app.ws.send(JSON.stringify({ type: "send", session: "a", op: "reply", args: { text: "go on" } }))
  await Bun.sleep(30)
  void channel!.browser.op("a", "browser_read", { tab: "aaaaaaaa" })
  await until(() => cmds(app).length === 1)
  app.ws.close()
})

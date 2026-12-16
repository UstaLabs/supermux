import { beforeEach, expect, test } from "bun:test"
import { basename } from "node:path"
import { BrowserRelay } from "./browser-relay"
import type { ViewDto, WorkspaceDto } from "../../core/workspace/dto"

const S1 = "sess-1"
let views: ViewDto[]
let sent: Array<{ device: string; frame: any }>
let online: Set<string>
let clock: number
let relay: BrowserRelay
let staged: Array<{ session: string; path: string }>

function ws(): WorkspaceDto[] {
  return [{ id: "w1", name: "supermux", status: "active", workdir: "/w", layout: {}, name_locked: false, sort_order: 0, created_at: "", views: [{ id: "chat-1", workspace_id: "w1", kind: "chat", state: { sessionId: S1 } }, ...views] }]
}
beforeEach(() => {
  views = [{ id: "aaaaaaaa-1111", workspace_id: "w1", kind: "browser", title: "supermux docs", state: { url: "https://docs.supermux.dev/" } }]
  sent = []; online = new Set(); clock = 1000; staged = []
  relay = new BrowserRelay({
    listWorkspaces: ws,
    getView: (id) => views.find((v) => v.id === id),
    addView: (w, url, title) => { const v = { id: `bbbbbbbb-${views.length}`, workspace_id: w, kind: "browser", title, state: { url } }; views.push(v); return v },
    closeView: async (id) => { views = views.filter((v) => v.id !== id) },
    sendToDevice: (device, frame) => { if (!online.has(device)) return false; sent.push({ device, frame }); return true },
    sessionName: () => "Miso",
    stageFile: async (session, path) => { staged.push({ session, path }); return { id: `f${staged.length}`, name: basename(path), mime: "image/png", size: 3 } },
    now: () => clock,
  })
})
function device(name: string, opts: { drive?: boolean; views?: string[] } = {}) {
  online.add(name); clock += 10
  relay.touch(name)
  relay.onLive(name, { views: opts.views ?? [], drive: opts.drive ?? true })
}
/** Answers the next command the device got. */
function answer(value: unknown = { summary: "ok" }, ok = true, code?: string) {
  const f = sent.at(-1)!
  relay.onResult(f.device, { id: f.frame.id, ok, value, ...(ok ? {} : { error: "nope", code }) })
}

test("open goes to the device the user last messaged this session from, phone or desktop", async () => {
  device("Mac"); device("Fold")
  relay.noteSend("Fold", S1)
  device("Mac") // Mac active later: still the Fold, it carried the last message
  const p = relay.op(S1, "browser_open", { url: "bazaar.example" })
  expect(sent.at(-1)).toMatchObject({ device: "Fold", frame: { type: "browser_cmd", verb: "open", args: { url: "https://bazaar.example" }, session: { id: S1, name: "Miso" } } })
  answer({})
  const r = await p
  expect(r).toMatchObject({ ok: true, value: { device: "Fold", url: "https://bazaar.example", tab: "bbbbbbbb" } })
  // the next command without --tab uses that tab, on that device
  const q = relay.op(S1, "browser_read", {})
  expect(sent.at(-1)).toMatchObject({ device: "Fold", frame: { verb: "read", view: "bbbbbbbb-1" } })
  answer({ text: "- main" }); expect(await q).toMatchObject({ ok: true })
})

test("falls back to the last active device that can drive tabs (never the web app); --device overrides", async () => {
  device("Mac"); device("Web", { drive: false })
  relay.noteSend("Web", S1)
  void relay.op(S1, "browser_open", { url: "https://a.example" })
  expect(sent.at(-1)!.device).toBe("Mac")
  device("Fold")
  void relay.op(S1, "browser_open", { url: "https://a.example", device: "mac" })
  expect(sent.at(-1)!.device).toBe("Mac")
  expect(await relay.op(S1, "browser_open", { url: "https://a.example", device: "iPad" })).toMatchObject({ ok: false, code: "not_found" })
  online.clear(); relay.onDeviceGone("Mac"); relay.onDeviceGone("Fold")
  expect(await relay.op(S1, "browser_open", { url: "https://a.example" })).toMatchObject({ ok: false, code: "not_found", error: "no device with a Browser is online" })
  expect(await relay.op(S1, "browser_open", { url: "javascript:alert(1)" })).toMatchObject({ ok: false, code: "usage" })
})

test("tabs lists every Browser tab with where it runs; a tab resolves by prefix and runs on the device holding it", async () => {
  device("Mac", { views: ["aaaaaaaa-1111"] }); device("Fold")
  relay.noteSend("Fold", S1)
  expect(relay.tabs(S1)).toEqual([{ tab: "aaaaaaaa", id: "aaaaaaaa-1111", device: "Mac", title: "supermux docs", url: "https://docs.supermux.dev/", state: "idle", workspace: "supermux", mine: false }])
  const p = relay.op(S1, "browser_click", { tab: "aaaa", ref: "e3" })
  expect(sent.at(-1)).toMatchObject({ device: "Mac", frame: { verb: "click", view: "aaaaaaaa-1111", args: { ref: "e3" } } })
  expect(relay.tabs(S1)[0]!.state).toBe("acting")
  answer(); await p
  expect(await relay.op(S1, "browser_click", { tab: "zzzz", ref: "e3" })).toMatchObject({ ok: false, code: "not_found" })
})

test("device errors keep their code; a device that goes away fails what it was running with asleep; timeouts are timeout", async () => {
  device("Mac", { views: ["aaaaaaaa-1111"] })
  const p = relay.op(S1, "browser_click", { tab: "aaaaaaaa", ref: "e9" })
  answer(undefined, false, "stale_ref")
  expect(await p).toMatchObject({ ok: false, code: "stale_ref" })
  const q = relay.op(S1, "browser_read", { tab: "aaaaaaaa" })
  online.delete("Mac"); relay.onDeviceGone("Mac")
  expect(await q).toMatchObject({ ok: false, code: "asleep" })
  device("Mac", { views: ["aaaaaaaa-1111"] })
  const w = relay.op(S1, "browser_wait", { tab: "aaaaaaaa", text: "never", timeout: 0.05 })
  expect(await w).toMatchObject({ ok: false, code: "timeout" })
  // a result from another device for that id is ignored
  const c = relay.op(S1, "browser_read", { tab: "aaaaaaaa" })
  relay.onResult("Fold", { id: sent.at(-1)!.frame.id, ok: true, value: {} })
  answer({ text: "real" })
  expect(await c).toMatchObject({ ok: true, value: { text: "real" } })
})

test("Stop refuses that session on that tab until the user's next message to it; other sessions are unaffected", async () => {
  device("Mac", { views: ["aaaaaaaa-1111"] })
  const p = relay.op(S1, "browser_click", { tab: "aaaaaaaa", ref: "e1" })
  relay.onStop("Mac", { view: "aaaaaaaa-1111", session: S1 })
  expect(await p).toMatchObject({ ok: false, code: "stopped" })
  expect(await relay.op(S1, "browser_read", { tab: "aaaaaaaa" })).toMatchObject({ ok: false, code: "stopped" })
  expect(relay.tabs(S1)[0]!.state).toBe("stopped")
  void relay.op("sess-2", "browser_read", { tab: "aaaaaaaa" })
  expect(sent.at(-1)!.frame.session.id).toBe("sess-2")
  relay.noteSend("Mac", S1)
  void relay.op(S1, "browser_read", { tab: "aaaaaaaa" })
  expect(sent.at(-1)!.frame.session.id).toBe(S1)
})

test("a session closes only tabs it opened", async () => {
  device("Mac")
  expect(await relay.op(S1, "browser_close", { tab: "aaaaaaaa" })).toMatchObject({ ok: false, code: "owner_only" })
  const p = relay.op(S1, "browser_open", { url: "https://b.example" }); answer({}); const o: any = await p
  expect(await relay.op(S1, "browser_close", { tab: o.value.tab })).toMatchObject({ ok: true })
  expect(views.map((v) => v.id)).toEqual(["aaaaaaaa-1111"])
})

test("upload stores the files for the device and sends only their ids; missing, too many and too big are refused", async () => {
  const { mkdtempSync, writeFileSync, rmSync } = await import("node:fs")
  const { join } = await import("node:path")
  const { tmpdir } = await import("node:os")
  const dir = mkdtempSync(join(tmpdir(), "sm-up-"))
  const a = join(dir, "a.png"), b = join(dir, "b.png")
  writeFileSync(a, "png"); writeFileSync(b, "png")
  device("Mac", { views: ["aaaaaaaa-1111"] })
  const p = relay.op(S1, "browser_upload", { tab: "aaaaaaaa", ref: "e4", paths: [a, b] })
  await until(() => sent.length === 1)
  expect(sent.at(-1)!.frame).toMatchObject({ verb: "upload", args: { ref: "e4", files: [{ id: "f1", name: "a.png", mime: "image/png", size: 3 }, { id: "f2", name: "b.png" }] } })
  expect(sent.at(-1)!.frame.args.paths).toBeUndefined()
  expect(staged).toEqual([{ session: S1, path: a }, { session: S1, path: b }])
  answer(); await p
  expect(await relay.op(S1, "browser_upload", { tab: "aaaaaaaa", ref: "e4", paths: [join(dir, "nope.png")] })).toMatchObject({ ok: false, code: "not_found" })
  expect(await relay.op(S1, "browser_upload", { tab: "aaaaaaaa", ref: "e4", paths: Array(21).fill(a) })).toMatchObject({ ok: false, code: "usage" })
  expect(await relay.op(S1, "browser_upload", { tab: "aaaaaaaa", ref: "e4", paths: [] })).toMatchObject({ ok: false, code: "usage" })
  const big = join(dir, "big.bin"); writeFileSync(big, Buffer.alloc(26 * 1024 * 1024))
  try {
    expect(await relay.op(S1, "browser_upload", { tab: "aaaaaaaa", ref: "e4", paths: [big] })).toMatchObject({ ok: false, code: "usage", error: expect.stringContaining("at most 25 MB") })
  } finally { rmSync(dir, { recursive: true, force: true }) }
})

async function until(check: () => boolean, ms = 2000) { const end = Date.now() + ms; while (!check()) { if (Date.now() > end) throw new Error("timed out"); await Bun.sleep(5) } }

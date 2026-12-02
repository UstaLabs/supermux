import { afterEach, describe, expect, test } from "bun:test"
import { existsSync, mkdtempSync, readFileSync } from "fs"
import { tmpdir } from "os"
import { join } from "path"
import { WhatsAppConnector } from "./connector"
import type { ConnectorEvent } from "../../core/channels/connector"

const FAKE = join(import.meta.dir, "testing", "fake-sidecar.ts")
const conns: WhatsAppConnector[] = []
afterEach(async () => { while (conns.length) await conns.pop()!.stop() })

// The fake is a Bun script: run it as "bun fake-sidecar.ts" through a tiny shell shim the connector can exec.
function fakeBinary(): string {
  const dir = mkdtempSync(join(tmpdir(), "wa-fake-"))
  const shim = join(dir, "supermux-wa")
  Bun.write(shim, `#!/bin/sh\nexec "${process.execPath}" "${FAKE}" "$@"\n`)
  Bun.spawnSync(["chmod", "+x", shim])
  return shim
}

async function make() {
  const state = mkdtempSync(join(tmpdir(), "wa-state-"))
  const c = new WhatsAppConnector({ stateDir: state, binary: { ok: true, path: fakeBinary(), manifest: null }, backoff: [50] })
  conns.push(c)
  const events: ConnectorEvent[] = []
  c.on("event", (e) => events.push(e))
  await c.start()
  return { c, events, state }
}

function acc(id: string, state: string, config: Record<string, unknown> = {}) {
  return { id, how: "linked_number" as const, config, secrets: {}, data_dir: join(state, "accounts", id) }
}

describe.skipIf(process.platform === "win32")("WhatsAppConnector over a fake sidecar", () => {
  test("an account gets its own private store; unlinked accounts report connecting", async () => {
    const { c, events, state } = await make()
    await c.openAccount(acc("a_new", state))
    expect(existsSync(join(state, "accounts", "a_new"))).toBe(true)
    await Bun.sleep(50)
    expect(events).toContainEqual({ type: "status", account: "a_new", status: "connecting", detail: "not linked yet" })
    const r = await c.send({ account: "a_new", chat: "15550000002@s.whatsapp.net", text: "hi" })
    expect(r).toMatchObject({ ok: false, code: "logged_out" })
  })

  test("sends pass through; threads are refused", async () => {
    const { c, state } = await make()
    await c.openAccount(acc("a_linked", state, { store: join(state, "linked.db") }))
    expect(await c.send({ account: "a_linked", chat: "15550000002@s.whatsapp.net", text: "hi" })).toEqual({ ok: true, value: { ext_id: "3EB0FAKE0", at: "2026-12-02T00:00:00Z" } })
    expect(await c.send({ account: "a_linked", chat: "x", text: "hi", thread: "t" })).toMatchObject({ ok: false, code: "unsupported" })
  })

  test("events become ConnectorEvents; unsupported kinds get placeholder text", async () => {
    const { c, events, state } = await make()
    await c.openAccount(acc("a_linked", state, { store: join(state, "linked.db") }))
    const proc = (c as any).proc
    await proc.request("emit", { line: { event: "message", data: { account: "a_linked", chat: { ref: "g@g.us", name: "G", kind: "group" },
      message: { ext_id: "X1", at: "2026-12-02T00:00:00Z", sender: { ref: "s", name: "S", is_self: false }, text: "", mentions: [], reply_to: null, thread: null, files: [], unsupported: "location" } } } })
    await Bun.sleep(50)
    const m = events.find((e) => e.type === "message")
    expect(m?.type === "message" && m.message.text).toBe("📍 A location")
  })

  test("after a sidecar crash every open account is opened again", async () => {
    const { c, state } = await make()
    await c.openAccount(acc("a_one", state, { store: join(state, "linked.db") }))
    await c.openAccount(acc("a_two", state))
    const proc = (c as any).proc
    await proc.request("crash", {})
    // poll: the restart backs off and re-opens asynchronously (slow on a loaded machine)
    let opened: string[] = []
    for (let i = 0; i < 200 && opened.length < 2; i++) {
      await Bun.sleep(50)
      const ping = proc.restartCount >= 1 ? await proc.request("ping", {}) : null
      opened = ping?.ok ? [...(ping.result as any).opened].sort() : []
    }
    expect(opened).toEqual(["a_one", "a_two"])
  })

  test("fetchFile downloads into the account's media dir with an extension", async () => {
    const { c, state } = await make()
    await c.openAccount(acc("a_linked", state, { store: join(state, "linked.db") }))
    const r = await c.fetchFile("a_linked", "opaque-ref")
    expect(r.ok).toBe(true)
    if (r.ok) {
      expect(r.value.path.startsWith(join(state, "accounts", "a_linked", "media"))).toBe(true)
      expect(r.value.path.endsWith(".jpg")).toBe(true)
      expect(readFileSync(r.value.path, "utf8")).toBe("fake-bytes")
    }
  })

  test("the quoted and reacted-to senders the core knows reach the sidecar", async () => {
    const { c, state } = await make()
    await c.openAccount(acc("a_linked", state, { store: join(state, "linked.db") }))
    const proc = (c as any).proc
    const seen: any[] = []
    const orig = proc.request.bind(proc)
    proc.request = (op: string, params: any, t?: number) => { seen.push({ op, params }); return orig(op, params, t) }
    await c.send({ account: "a_linked", chat: "g@g.us", text: "re", reply_to: "X1", reply_to_sender: "15550000002@s.whatsapp.net" })
    await c.react("a_linked", "g@g.us", "X1", "👍", "15550000002@s.whatsapp.net")
    expect(seen.find((s) => s.op === "send").params.reply_to_sender).toBe("15550000002@s.whatsapp.net")
    expect(seen.find((s) => s.op === "react").params.sender).toBe("15550000002@s.whatsapp.net")
  })

  test("login by token is not a WhatsApp thing", async () => {
    const { c, state } = await make()
    await c.openAccount(acc("a_new", state))
    expect(await c.login("a_new", { kind: "secrets" })).toMatchObject({ ok: false, code: "unsupported" })
    expect(await c.login("a_new", { kind: "qr" })).toEqual({ ok: true, value: undefined })
  })
})

describe.skipIf(process.platform === "win32")("a source checkout builds the engine on first use", () => {
  test("accounts wait as connecting while it builds, then open in the fresh sidecar", async () => {
    const state = mkdtempSync(join(tmpdir(), "wa-build-"))
    let finish!: () => void
    const built = new Promise<void>((r) => { finish = r })
    let builds = 0
    const c = new WhatsAppConnector({
      stateDir: state, binary: { ok: false, reason: "not built yet", buildable: true },
      build: async () => { builds++; await built; return { ok: true } },
      resolve: () => ({ ok: true, path: fakeBinary(), manifest: null }),
      backoff: [50],
    })
    conns.push(c)
    const events: ConnectorEvent[] = []
    c.on("event", (e) => events.push(e))
    await c.start()
    // Boot alone builds nothing (a broker with no WhatsApp account, e.g. every test broker, must not spend minutes of
    // CPU on it); WhatsApp still offers itself, and the first account starts the build.
    expect(builds).toBe(0)
    expect(c.available).toBe(true)
    await c.openAccount(acc("a_linked", state, { store: join(state, "linked.db") }))
    expect(builds).toBe(1)
    expect(c.available).toBe(false)
    expect(c.unavailableReason).toMatch(/getting ready/)
    expect(events.at(-1)).toMatchObject({ type: "status", account: "a_linked", status: "connecting" })
    expect(await c.send({ account: "a_linked", chat: "x", text: "hi" })).toMatchObject({ ok: false, code: "service_error", message: expect.stringMatching(/getting ready/) })
    finish()
    await c.ready
    for (let i = 0; i < 40 && !events.some((e) => e.type === "status" && e.status === "connected"); i++) await Bun.sleep(25)
    expect(c.available).toBe(true)
    expect(events).toContainEqual({ type: "status", account: "a_linked", status: "connected" })
    expect((await c.send({ account: "a_linked", chat: "x", text: "hi" })).ok).toBe(true)
  })

  test("a failed build says why, on every account", async () => {
    const state = mkdtempSync(join(tmpdir(), "wa-build-"))
    const c = new WhatsAppConnector({ stateDir: state, binary: { ok: false, reason: "not built", buildable: true }, build: async () => ({ ok: false, error: "no Go and no network" }) })
    conns.push(c)
    const events: ConnectorEvent[] = []
    c.on("event", (e) => events.push(e))
    await c.openAccount(acc("a_x", state))
    await c.start()
    await c.ready
    expect(c.available).toBe(false)
    expect(c.unavailableReason).toMatch(/no Go and no network/)
    expect(events.at(-1)).toMatchObject({ type: "status", account: "a_x", status: "error", detail: expect.stringMatching(/^engine_unavailable: .*no Go/) })
  })
})

describe("Mine or a spare", () => {
  test("unknown counts as the owner's own number; a spare must be said", () => {
    const { ownIdentity } = require("./connector") as typeof import("./connector")
    const base = { id: "a", how: "linked_number" as const, secrets: {}, data_dir: "/x" }
    expect(ownIdentity({ ...base, config: {} })).toBe(true)
    expect(ownIdentity({ ...base, config: { own_identity: false } })).toBe(false)
    expect(ownIdentity({ ...base, own_identity: false, config: {} } as any)).toBe(false)
  })
})

describe("WhatsAppConnector without a sidecar", () => {
  test("reports itself unavailable and fails calls honestly", async () => {
    const c = new WhatsAppConnector({ stateDir: tmpdir(), binary: { ok: false, reason: "not in this build" } })
    await c.start()
    expect(c.available).toBe(false)
    expect(c.unavailableReason).toBe("not in this build")
    expect(await c.send({ account: "a", chat: "c", text: "t" })).toMatchObject({ ok: false, code: "service_error" })
  })
})

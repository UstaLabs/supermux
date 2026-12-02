import { afterEach, describe, expect, test } from "bun:test"
import { join } from "path"
import { SidecarProcess } from "./sidecar"
import type { SidecarEvent } from "../../core/channels/sidecar-protocol"

const FAKE = join(import.meta.dir, "testing", "fake-sidecar.ts")
const procs: SidecarProcess[] = []
afterEach(async () => { while (procs.length) await procs.pop()!.stop() })

function make(env: Record<string, string> = {}, extra: Partial<ConstructorParameters<typeof SidecarProcess>[0]> = {}) {
  const events: SidecarEvent[] = []
  let readies = 0
  let down: string | null = null
  const p = new SidecarProcess({
    bin: process.execPath, args: [FAKE], env: { ...env, PATH: process.env.PATH ?? "" },
    onEvent: (e) => events.push(e), onReady: () => { readies++ }, onDown: (r) => { down = r },
    backoff: [50], requestTimeoutMs: 2000, ...extra,
  })
  procs.push(p)
  return { p, events, readies: () => readies, down: () => down }
}

describe("SidecarProcess", () => {
  test("handshakes, answers by id, and passes events through", async () => {
    const { p, events, readies } = make()
    await p.start()
    expect(readies()).toBe(1)
    expect(p.lastHello?.sidecar).toBe("fake")
    const [a, b] = await Promise.all([p.request("ping", {}), p.request("open", { account: "a_1", store: "/x/s.db" })])
    expect(a.ok && b.ok).toBe(true)
    await Bun.sleep(50)
    expect(events.some((e) => e.event === "status")).toBe(true)
  })

  test("an unknown op is an error reply, not a crash", async () => {
    const { p } = make()
    await p.start()
    const r = await p.request("nope" as any, {} as any)
    expect(r.ok).toBe(false)
    if (!r.ok) expect(r.error.code).toBe("unsupported")
  })

  test("a request the sidecar never answers times out as service_error", async () => {
    const { p } = make({}, { requestTimeoutMs: 200 })
    await p.start()
    const r = await p.request("slow" as any, {} as any)
    expect(r.ok).toBe(false)
    if (!r.ok) expect(r.error.code).toBe("service_error")
  })

  test("a crash fails the in-flight request and the sidecar is restarted and handshakes again", async () => {
    const { p, readies } = make()
    await p.start()
    const r = await p.request("crash" as any, {} as any)
    expect(r.ok).toBe(false)
    for (let i = 0; i < 50 && readies() < 2; i++) await Bun.sleep(50)
    expect(readies()).toBe(2)
    expect(p.restartCount).toBe(1)
    expect((await p.request("ping", {})).ok).toBe(true)
  })

  test("a protocol mismatch is refused for good", async () => {
    const { p, down } = make({ FAKE_PROTOCOL: "2" })
    await expect(p.start()).rejects.toThrow(/protocol 2/)
    expect(down()).toMatch(/protocol 2/)
  })

  test("a binary that dies before ready gives up after the limit", async () => {
    const { p, down } = make({ FAKE_DIE_AT_START: "1" }, { maxFailedStarts: 3 })
    await expect(p.start()).rejects.toThrow(/keeps exiting/)
    expect(down()).toMatch(/keeps exiting/)
  })

  test("a binary that cannot be spawned is reported, not thrown", async () => {
    const p = new SidecarProcess({ bin: "/nonexistent/supermux-wa", onEvent: () => {}, backoff: [10] })
    procs.push(p)
    await expect(p.start()).rejects.toThrow(/cannot start|keeps exiting/)
  })
})

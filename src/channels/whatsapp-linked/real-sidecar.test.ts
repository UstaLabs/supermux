// The broker's side against the REAL supermux-wa (built by scripts/build-wa-sidecar.sh into
// build/wa-sidecar/out-native, or named by MUX_WA_SIDECAR_BIN). Offline: nothing here links a number or reaches
// WhatsApp; it proves the binary, its manifest check, the protocol and the per-account store end to end.
import { afterEach, describe, expect, test } from "bun:test"
import { existsSync, mkdtempSync, statSync } from "fs"
import { tmpdir } from "os"
import { join } from "path"
import { WhatsAppConnector } from "./connector"
import { resolveSidecarBinary } from "./binary"
import type { ConnectorEvent } from "../../core/channels/connector"

const bin = resolveSidecarBinary(tmpdir())
const conns: WhatsAppConnector[] = []
afterEach(async () => { while (conns.length) await conns.pop()!.stop() })

describe.skipIf(!bin.ok)("WhatsAppConnector over the real sidecar (offline)", () => {
  test("hello, a fresh per-account store, honest errors before linking, forget removes the store", async () => {
    const state = mkdtempSync(join(tmpdir(), "wa-real-"))
    const c = new WhatsAppConnector({ stateDir: state, binary: bin, sidecarArgs: ["-no-version-check", "-log", "NONE"] })
    conns.push(c)
    const events: ConnectorEvent[] = []
    c.on("event", (e) => events.push(e))
    await c.start()
    expect(c.available).toBe(true)
    expect(c.engine?.protocol).toBe(1)
    expect(String(c.engine?.whatsmeow)).toMatch(/^v0\.0\.0-\d{14}-[0-9a-f]{12}$/)

    const dataDir = join(state, "accounts", "a_wa")
    await c.openAccount({ id: "a_wa", how: "linked_number", config: {}, secrets: {}, data_dir: dataDir })
    const store = join(dataDir, "session.db")
    expect(existsSync(store)).toBe(true)
    if (process.platform !== "win32") {
      expect(statSync(dataDir).mode & 0o777).toBe(0o700)
      expect(statSync(store).mode & 0o777).toBe(0o600)
    }
    expect(events).toContainEqual({ type: "status", account: "a_wa", status: "connecting", detail: "not linked yet" })

    expect(await c.send({ account: "a_wa", chat: "15550000002@s.whatsapp.net", text: "hi" })).toMatchObject({ ok: false, code: "logged_out" })
    expect(await c.listChats("a_wa")).toMatchObject({ ok: false, code: "logged_out" })
    expect(await c.edit("a_unknown", "c", "x", "t")).toMatchObject({ ok: false, code: "not_found" })

    await c.closeAccount("a_wa", { forget: true })
    expect(existsSync(store)).toBe(false)
  })
})

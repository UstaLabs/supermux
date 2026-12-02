import { describe, expect, test } from "bun:test"
import { mkdtempSync, mkdirSync, writeFileSync } from "fs"
import { tmpdir } from "os"
import { join } from "path"
import { resolveSidecarBinary, sha256File, verifySidecar } from "./binary"

function slot(contents = "binary-bytes") {
  const dir = mkdtempSync(join(tmpdir(), "wa-bin-"))
  mkdirSync(join(dir, "bin"))
  const bin = join(dir, "bin", "supermux-wa")
  writeFileSync(bin, contents, { mode: 0o755 })
  return { dir, bin }
}

describe("sidecar binary verification", () => {
  test("a matching manifest passes", () => {
    const { bin } = slot()
    expect(verifySidecar(bin, { schema: 1, protocol: 1, sha256: sha256File(bin) })).toBeNull()
  })
  test("a changed binary is refused", () => {
    const { bin } = slot()
    expect(verifySidecar(bin, { schema: 1, protocol: 1, sha256: "0".repeat(64) })).toMatch(/does not match/)
  })
  test("another protocol is refused", () => {
    const { bin } = slot()
    expect(verifySidecar(bin, { schema: 1, protocol: 2, sha256: sha256File(bin) })).toMatch(/protocol 2/)
  })
  test("the committed placeholder is never run", () => {
    expect(verifySidecar("", { schema: 0, placeholder: true })).toMatch(/does not include/)
  })
  test("MUX_WA_SIDECAR_BIN is honoured, and its manifest checked when present", () => {
    const { dir, bin } = slot()
    expect(resolveSidecarBinary("/unused", { MUX_WA_SIDECAR_BIN: bin })).toMatchObject({ ok: true, path: bin })
    writeFileSync(join(dir, "manifest.json"), JSON.stringify({ schema: 1, protocol: 1, sha256: "f".repeat(64) }))
    expect(resolveSidecarBinary("/unused", { MUX_WA_SIDECAR_BIN: bin }).ok).toBe(false)
    expect(resolveSidecarBinary("/unused", { MUX_WA_SIDECAR_BIN: join(dir, "missing") }).ok).toBe(false)
  })
})

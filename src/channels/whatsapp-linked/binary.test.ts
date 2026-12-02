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

describe("the source hash a checkout rebuilds on", () => {
  const { sidecarSourceHash } = require("./binary") as typeof import("./binary")
  function tree() {
    const dir = mkdtempSync(join(tmpdir(), "wa-src-"))
    writeFileSync(join(dir, "go.mod"), "module x\n")
    writeFileSync(join(dir, "go.sum"), "")
    writeFileSync(join(dir, "main.go"), "package main\n")
    return dir
  }
  test("changes with the code, ignores tests and test data", () => {
    const dir = tree()
    const a = sidecarSourceHash(dir)
    writeFileSync(join(dir, "main_test.go"), "package main\n")
    mkdirSync(join(dir, "testdata")); writeFileSync(join(dir, "testdata", "x.json"), "{}")
    expect(sidecarSourceHash(dir)).toBe(a)
    writeFileSync(join(dir, "main.go"), "package main\n// changed\n")
    expect(sidecarSourceHash(dir)).not.toBe(a)
  })
  test("no sources, no hash", () => {
    expect(sidecarSourceHash(join(tmpdir(), "nowhere-" + Date.now()))).toBeNull()
  })
  test("matches what scripts/build-wa-sidecar.sh records, when this checkout has a build", () => {
    const { sourceBuildDir } = require("./binary") as typeof import("./binary")
    const m = join(sourceBuildDir(), "manifest.json")
    if (!require("fs").existsSync(m)) return
    const manifest = JSON.parse(require("fs").readFileSync(m, "utf8"))
    if (manifest.source_sha256) expect(manifest.source_sha256).toBe(sidecarSourceHash())
  })
})

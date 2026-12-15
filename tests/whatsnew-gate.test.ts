import { expect, test } from "bun:test"
import { existsSync, readFileSync } from "node:fs"
import { resolve } from "node:path"
import { gate, versionOfTitle } from "../scripts/whatsnew-gate"
import { editionPath } from "../scripts/whatsnew-notes"

// #175: a stable release can't ship without its What's new edition, unless the release PR says why.

const edition = (n: number) => `<script type="application/json" id="edition">{"version":"1.2.3","chapters":[${
  Array.from({ length: n }, (_, i) => `{"id":"c${i}","title":"T${i}"}`).join(",")}]}</script>`
const none = () => null

test("a stable version with an edition passes", () => {
  expect(gate("v1.2.3", () => edition(3)).ok).toBe(true)
})

test("a stable version without one fails, and says what to do", () => {
  const v = gate("v1.2.3", none, "## What's new\n- something")
  expect(v.ok).toBe(false)
  expect(v.why).toContain(editionPath("1.2.3"))
  expect(v.why).toContain("No What's new:")
})

test("the release PR can opt out, with a reason, on a line of its own", () => {
  expect(gate("1.2.3", none, "Hotfix.\n\nNo What's new: one crash fix, nothing to show\n").ok).toBe(true)
  expect(gate("1.2.3", none, "- No What's new: hotfix").ok).toBe(true)
  expect(gate("1.2.3", none, "No What's new:").ok).toBe(false)
  expect(gate("1.2.3", none, "we said No What's new: later in a sentence").ok).toBe(false)
})

test("an edition without chapters or without a manifest fails", () => {
  expect(gate("1.2.3", () => edition(0)).ok).toBe(false)
  expect(gate("1.2.3", () => "<html></html>").ok).toBe(false)
})

test("an alpha always passes", () => {
  expect(gate("v1.3.0-alpha.1", none).ok).toBe(true)
})

test("the release PR's title names its version", () => {
  expect(versionOfTitle("Release v0.18.6")).toBe("0.18.6")
  expect(versionOfTitle("Release v0.19.0-alpha.2")).toBe("0.19.0-alpha.2")
  expect(versionOfTitle("Merge main into dev")).toBeNull()
})

test("every edition the app lists exists and passes", () => {
  const src = readFileSync(resolve(import.meta.dir, "../apps/ui/src/commonMain/kotlin/dev/supermux/ui/whatsnew/WhatsNew.kt"), "utf8")
  const list = /val EDITIONS: List<String> = listOf\(([^)]*)\)/.exec(src)![1]!.match(/"([^"]+)"/g)!.map(s => s.slice(1, -1))
  expect(list).toContain("0.18.6")
  for (const v of list) {
    const f = resolve(import.meta.dir, "..", editionPath(v))
    expect(existsSync(f)).toBe(true)
    expect(gate(v, () => readFileSync(f, "utf8")).ok).toBe(true)
  }
})

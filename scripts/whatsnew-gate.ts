// What's new (#175): every stable release ships an in-app edition for what it brings (Ahmet, 2026-12-01: v0.18.5 shipped
// without one and nobody noticed). A stable version passes when files/whatsnew/<version>.html exists with chapters, or
// when the release PR says why it has none on a line of its own: "No What's new: <reason>" (a hotfix, say).
// An alpha (a version with a pre-release suffix) always passes.
//   bun scripts/whatsnew-gate.ts <version> [--pr-body <file>]      (file "-" = stdin)
// Run by ci.yml on the release PR (dev → main, "Release vX.Y.Z") and by release.yml's classify job on the tag.
import { existsSync, readFileSync } from "node:fs"
import { resolve } from "node:path"
import { editionPath, readEdition } from "./whatsnew-notes"

const OPT_OUT = /^\s*(?:[-*]\s*)?No What's new:\s*\S.*$/im

export type Verdict = { ok: boolean; why: string }

export function gate(version: string, hasEdition: (v: string) => string | null, prBody = ""): Verdict {
  const v = version.replace(/^v/, "")
  if (v.includes("-")) return { ok: true, why: `${v} is a pre-release` }
  const page = hasEdition(v)
  if (page != null) {
    let chapters = 0
    try { chapters = readEdition(page).chapters.length } catch (e) { return { ok: false, why: `${editionPath(v)}: ${(e as Error).message}` } }
    if (chapters > 0) return { ok: true, why: `${editionPath(v)} has ${chapters} chapters` }
    return { ok: false, why: `${editionPath(v)} has no chapters` }
  }
  const opt = OPT_OUT.exec(prBody)
  if (opt) return { ok: true, why: `the release PR opts out: ${opt[0].trim()}` }
  return {
    ok: false,
    why: `v${v} has no What's new edition (${editionPath(v)}). Write one for its features (RELEASING.md › What's new), ` +
      `or put "No What's new: <reason>" on its own line in the release PR.`,
  }
}

/** The version a release PR's title names ("Release v0.18.6"), or null. */
export function versionOfTitle(title: string): string | null {
  return /^\s*Release v(\d+\.\d+\.\d+(?:-[\w.]+)?)\b/i.exec(title)?.[1] ?? null
}

if (import.meta.main) {
  const args = process.argv.slice(2)
  const version = args[0] ?? ""
  if (!version) {
    console.error("usage: bun scripts/whatsnew-gate.ts <version> [--pr-body <file|->]")
    process.exit(2)
  }
  const at = args.indexOf("--pr-body")
  const bodyFile = at >= 0 ? args[at + 1] : undefined
  const body = bodyFile == null ? "" : readFileSync(bodyFile === "-" ? 0 : bodyFile, "utf8")
  const root = resolve(import.meta.dir, "..")
  const read = (v: string) => { const f = resolve(root, editionPath(v)); return existsSync(f) ? readFileSync(f, "utf8") : null }
  const verdict = gate(version, read, body)
  console.log(verdict.ok ? `What's new: ok (${verdict.why})` : `::error::${verdict.why}`)
  process.exit(verdict.ok ? 0 : 1)
}

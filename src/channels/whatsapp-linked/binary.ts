// #184 Where the WhatsApp sidecar binary comes from, and the check that it is the one we built.
//
// Compiled broker: scripts/build-binary.sh embeds the target's supermux-wa and its manifest (the committed slots in
// ./embedded/), and they are materialized once per build version under <stateDir>/runtime-assets/<version>/wa-sidecar/
// like every other exec'd runtime asset (child processes cannot exec a /$bunfs/ path).
// Source mode: the output of scripts/build-wa-sidecar.sh under build/wa-sidecar/out-native/.
// MUX_WA_SIDECAR_BIN overrides both (tests, a locally built sidecar).
//
// Every path is verified before it is used: the manifest must name protocol 1 and the binary's sha256 must match.
// A placeholder slot (a build made with SUPERMUX_SKIP_WA_SIDECAR=1) is reported as "not included", never exec'd.
import { createHash } from "crypto"
import { existsSync, readdirSync, readFileSync } from "fs"
import { join, resolve as resolvePath } from "path"
import { IS_COMPILED } from "../../shared/build-info"
import { materializeAsset } from "../../core/runtime-assets"
import { SIDECAR_PROTOCOL_VERSION } from "../../core/channels/sidecar-protocol"
import { host } from "@supermux/platform"

// The ONLY importer of these two files (bun dedupes modules by specifier and ignores import attributes).
import sidecarEmbedded from "./embedded/supermux-wa" with { type: "file" }
import manifestEmbedded from "./embedded/manifest" with { type: "file" }

export interface SidecarManifest {
  schema: number
  placeholder?: boolean
  target?: string
  protocol?: number
  sidecar_version?: string
  whatsmeow?: string
  go?: string
  binary?: string
  sha256?: string
  /** What it was built from (see sidecarSourceHash); source checkouts rebuild when it differs. */
  source_sha256?: string
}

export type SidecarBinary =
  | { ok: true; path: string; manifest: SidecarManifest | null }
  /** buildable: a source checkout that can build it (scripts/build-wa-sidecar.sh); the connector does so on first use */
  | { ok: false; reason: string; buildable?: boolean }

const EXE = host.windows() ? ".exe" : ""
const REPO_ROOT = resolvePath(import.meta.dirname, "..", "..", "..")

export function sha256File(path: string): string {
  return createHash("sha256").update(readFileSync(path)).digest("hex")
}

/** Check a binary against the manifest beside it. Returns a reason when it must not be run. */
export function verifySidecar(binPath: string, manifest: SidecarManifest): string | null {
  if (manifest.placeholder) return "this build does not include the WhatsApp sidecar (built with SUPERMUX_SKIP_WA_SIDECAR=1)"
  if (manifest.protocol !== SIDECAR_PROTOCOL_VERSION) return `the WhatsApp sidecar speaks protocol ${manifest.protocol}, the broker ${SIDECAR_PROTOCOL_VERSION}`
  if (!existsSync(binPath)) return `the WhatsApp sidecar is missing at ${binPath}`
  const got = sha256File(binPath)
  if (!manifest.sha256 || got !== manifest.sha256) return "the WhatsApp sidecar does not match its manifest (sha256); refusing to run it"
  return null
}

function readManifest(path: string): SidecarManifest | null {
  try { return JSON.parse(readFileSync(path, "utf8")) as SidecarManifest } catch { return null }
}

export function resolveSidecarBinary(stateDir: string, env: Record<string, string | undefined> = process.env): SidecarBinary {
  const override = env.MUX_WA_SIDECAR_BIN
  if (override) {
    if (!existsSync(override)) return { ok: false, reason: `MUX_WA_SIDECAR_BIN points at a missing file: ${override}` }
    // an explicit override is trusted as is; a manifest beside it is still honoured when present
    const m = readManifest(join(resolvePath(override, "..", ".."), "manifest.json"))
    if (m) {
      const why = verifySidecar(override, m)
      if (why) return { ok: false, reason: why }
    }
    return { ok: true, path: override, manifest: m }
  }
  if (IS_COMPILED) {
    const manifest = readManifest(manifestEmbedded)
    if (!manifest) return { ok: false, reason: "the embedded WhatsApp sidecar manifest is unreadable" }
    if (manifest.placeholder) return { ok: false, reason: verifySidecar("", manifest)! }
    // manifest LAST, as for zmx: a crash midway leaves a slot that reads as missing, never as present-and-lying
    const bin = materializeAsset({ stateDir, name: `wa-sidecar/bin/supermux-wa${EXE}`, sourcePath: sidecarEmbedded, executable: true })
    materializeAsset({ stateDir, name: "wa-sidecar/manifest.json", sourcePath: manifestEmbedded })
    const why = verifySidecar(bin, manifest)
    return why ? { ok: false, reason: why } : { ok: true, path: bin, manifest }
  }
  const dir = sourceBuildDir()
  const bin = join(dir, "bin", `supermux-wa${EXE}`)
  const manifest = readManifest(join(dir, "manifest.json"))
  if (!manifest || !existsSync(bin)) return { ok: false, reason: "the WhatsApp engine is not built in this checkout yet", buildable: true }
  // a checkout whose sidecar sources changed since the last build (a git pull) must not run the old binary
  const src = sidecarSourceHash()
  if (src && manifest.source_sha256 !== src) return { ok: false, reason: "the WhatsApp engine's sources changed since it was built", buildable: true }
  const why = verifySidecar(bin, manifest)
  return why ? { ok: false, reason: why, buildable: true } : { ok: true, path: bin, manifest }
}

/** Where a source checkout keeps its own sidecar build (gitignored). */
export function sourceBuildDir(): string {
  return join(REPO_ROOT, "build", "wa-sidecar", "out-native")
}

export const SIDECAR_SOURCES = join(REPO_ROOT, "sidecars", "whatsapp")
export const SIDECAR_BUILD_SCRIPT = join(REPO_ROOT, "scripts", "build-wa-sidecar.sh")

/**
 * The hash scripts/build-wa-sidecar.sh records as source_sha256: every non-test .go file plus go.mod and go.sum under
 * sidecars/whatsapp, as "<relative path>\n<sha256 hex>\n" in byte order of path, hashed with sha256. Null when the
 * sources are not there (a compiled broker, or a trimmed tree).
 */
export function sidecarSourceHash(root: string = SIDECAR_SOURCES): string | null {
  if (!existsSync(join(root, "go.mod"))) return null
  // the hashed name is the path with "/" whatever the OS (it must equal what the bash script hashes); the file is read
  // through its own segments
  const files: Array<{ name: string; abs: string }> = []
  const walk = (dir: string, rel: string) => {
    for (const e of readdirSync(dir, { withFileTypes: true })) {
      const name = rel ? `${rel}/${e.name}` : e.name
      const abs = join(dir, e.name)
      if (e.isDirectory()) walk(abs, name)
      else if (e.isFile() && ((e.name.endsWith(".go") && !e.name.endsWith("_test.go")) || e.name === "go.mod" || e.name === "go.sum")) files.push({ name, abs })
    }
  }
  walk(root, "")
  files.sort((a, b) => Buffer.compare(Buffer.from(a.name), Buffer.from(b.name)))
  const h = createHash("sha256")
  for (const f of files) h.update(`${f.name}\n${sha256File(f.abs)}\n`)
  return h.digest("hex")
}

/** For logs and Settings: which sidecar this broker would run. */
export function describeSidecar(b: SidecarBinary): string {
  if (!b.ok) return b.reason
  const m = b.manifest
  return m ? `supermux-wa ${m.sidecar_version ?? "?"} (whatsmeow ${m.whatsmeow ?? "?"}, ${m.target ?? "?"})` : `supermux-wa at ${b.path}`
}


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
import { existsSync, readFileSync } from "fs"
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
}

export type SidecarBinary =
  | { ok: true; path: string; manifest: SidecarManifest | null }
  | { ok: false; reason: string }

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
  const dir = join(REPO_ROOT, "build", "wa-sidecar", "out-native")
  const bin = join(dir, "bin", `supermux-wa${EXE}`)
  const manifest = readManifest(join(dir, "manifest.json"))
  if (!manifest || !existsSync(bin)) return { ok: false, reason: "the WhatsApp sidecar is not built here; run scripts/build-wa-sidecar.sh" }
  const why = verifySidecar(bin, manifest)
  return why ? { ok: false, reason: why } : { ok: true, path: bin, manifest }
}

/** For logs and Settings: which sidecar this broker would run. */
export function describeSidecar(b: SidecarBinary): string {
  if (!b.ok) return b.reason
  const m = b.manifest
  return m ? `supermux-wa ${m.sidecar_version ?? "?"} (whatsmeow ${m.whatsmeow ?? "?"}, ${m.target ?? "?"})` : `supermux-wa at ${b.path}`
}


// src/channels/web/static-serve.ts
// Static-file resolution, extracted from the request handler so it has one
// owner and is testable. DISK FIRST (per-request read — a rebuilt PWA is
// picked up without restarting the broker, which live deploys rely on), then
// the embedded map (compiled binaries, where staticDir doesn't exist), then
// SPA-fallback to whichever index.html is available. Returns null if nothing
// matches (caller continues to its 404/handler chain).
import { existsSync, readFileSync, statSync } from "fs"
import { join } from "path"

function guessMime(p: string): string {
  if (p.endsWith(".html")) return "text/html"
  if (p.endsWith(".js"))   return "application/javascript"
  if (p.endsWith(".css"))  return "text/css"
  if (p.endsWith(".json")) return "application/json"
  if (p.endsWith(".svg"))  return "image/svg+xml"
  if (p.endsWith(".png"))  return "image/png"
  if (p.endsWith(".webmanifest")) return "application/manifest+json"
  if (p.endsWith(".ico"))  return "image/x-icon"
  if (p.endsWith(".woff2")) return "font/woff2"
  if (p.endsWith(".wasm")) return "application/wasm"
  if (p.endsWith(".mjs"))  return "application/javascript"
  // The wasm bundle's composeResources ship platform fonts and misc text/xml
  // resources alongside the app — see src/types/assets.d.ts for the matching
  // module declarations.
  if (p.endsWith(".ttf"))  return "font/ttf"
  if (p.endsWith(".otf"))  return "font/otf"
  if (p.endsWith(".woff")) return "font/woff"
  if (p.endsWith(".xml"))  return "application/xml"
  if (p.endsWith(".txt"))  return "text/plain; charset=utf-8"
  return "application/octet-stream"
}

const COMPRESSIBLE = /\.(html|js|mjs|css|json|svg|webmanifest|wasm|ttf|otf|xml|txt)$/
const gzipCache = new Map<string, { body: Buffer; mtimeMs: number | undefined }>()
let gzipCacheHits = 0

// TEST-ONLY: lets static-serve.test.ts assert cache growth/hits without
// spying on Bun.gzipSync or reaching into module-private state.
export function _gzipCacheStats(): { size: number; hits: number } {
  return { size: gzipCache.size, hits: gzipCacheHits }
}

function maybeGzip(candidate: string, body: Buffer, acceptEncoding: string | undefined, mtimeMs?: number): { body: Buffer | Uint8Array; encoding?: string } {
  if (!acceptEncoding?.includes("gzip") || !COMPRESSIBLE.test(candidate)) return { body }
  // Cache content-addressed /assets/ files (hashed filenames change with
  // content). The key is the path and mtimeMs is compared on lookup, so a
  // file rewritten in place (a local restage of an unhashed name) replaces
  // its entry instead of serving stale bytes. Embedded (compiled-binary)
  // files have no mtime, so mtimeMs is undefined for them — stable as long
  // as the embedded map itself doesn't change underneath us.
  // Entry points (index.html, sw.js) are small and may change on live-deploy,
  // so they stay out of this cache and are always re-compressed.
  const cacheable = candidate.startsWith("/assets/")
  if (cacheable) {
    const cached = gzipCache.get(candidate)
    if (cached && cached.mtimeMs === mtimeMs) {
      gzipCacheHits++
      return { body: cached.body, encoding: "gzip" }
    }
  }
  const compressed = Bun.gzipSync(new Uint8Array(body.buffer as ArrayBuffer, body.byteOffset, body.byteLength))
  if (compressed.byteLength < body.byteLength * 0.85) {
    if (cacheable) gzipCache.set(candidate, { body: Buffer.from(compressed), mtimeMs })
    return { body: compressed, encoding: "gzip" }
  }
  return { body }
}

// #142: a client that accepts br gets the staged brotli sibling (`x.wasm.br`, written once at stage time
// by scripts/precompress-static.ts: q11 on the app wasm is ~1.5 min of CPU, far too slow per request).
// Without a sibling, or for a gzip-only client, nothing changes. `br;q=0` is a refusal.
function acceptsBrotli(acceptEncoding: string | undefined): boolean {
  if (!acceptEncoding) return false
  return acceptEncoding.split(",").some((part) => {
    const [name, ...params] = part.trim().split(";").map((x) => x.trim())
    if (name !== "br") return false
    const q = params.find((p) => p.startsWith("q="))
    return q === undefined || Number(q.slice(2)) > 0
  })
}

// The sibling's bytes, or null. On disk it must be at least as new as its original: a file restaged in
// place under the same name with a leftover .br would otherwise serve the previous build's bytes.
function brotliSibling(opts: { filePath?: string; mtimeMs?: number; embeddedBr?: string }): Buffer | null {
  if (opts.filePath) {
    const br = opts.filePath + ".br"
    const stat = existsSync(br) ? statSync(br) : undefined
    if (!stat?.isFile() || (opts.mtimeMs !== undefined && stat.mtimeMs < opts.mtimeMs)) return null
    return readFileSync(br)
  }
  return opts.embeddedBr ? readFileSync(opts.embeddedBr) : null
}

function cacheControlFor(candidate: string): string {
  // Vite emits hashed filenames under /assets/ — those are content-addressed
  // (changing the bundle changes the URL) and safe to cache forever.
  if (candidate.startsWith("/assets/")) return "public, max-age=31536000, immutable"
  // Everything else is an entry point (HTML, sw.js, registerSW.js, manifest,
  // icons). Force revalidation so Cloudflare + browser PWAs pick up updates.
  return "no-cache, must-revalidate"
}

// Who may put this origin's pages in a frame: only this origin. It was added for the old CodeMirror
// editor iframe (which took `eval` from its parent over postMessage) and is kept for the whole site:
// the app shell has no business being framed (clickjacking), and one header on one helper cannot
// drift from a per-path list.
const SECURITY_HEADERS: Record<string, string> = { "content-security-policy": "frame-ancestors 'self'" }

/**
 * [spaFallback] (default true): answer an unknown path with index.html. The broker passes false for anything that is
 * not a browser page load (#203): a client's fetch of a route this broker doesn't have must get a 404, not the app's
 * HTML with 200 — a newer app reads that HTML as JSON and fails.
 */
export function serveStatic(opts: { staticDir: string | undefined; embedded: Record<string, string>; path: string; acceptEncoding?: string; spaFallback?: boolean }): Response | null {
  const candidate = opts.path === "/" ? "/index.html" : opts.path

  // Defensive: callers pass normalized URL pathnames (Bun's HTTP layer +
  // WHATWG URL collapse dot-segments twice), but this function is exported —
  // a future caller handing it a raw string must not be able to escape
  // staticDir. Reject any dot-segment outright; no legitimate PWA asset
  // path contains "..".
  if (candidate.includes("..")) return null

  if (opts.staticDir) {
    const filePath = join(opts.staticDir, candidate)
    const stat = existsSync(filePath) ? statSync(filePath) : undefined
    if (stat?.isFile()) {
      const headers: Record<string, string> = { ...SECURITY_HEADERS, "content-type": guessMime(filePath), "cache-control": cacheControlFor(candidate) }
      const br = acceptsBrotli(opts.acceptEncoding) ? brotliSibling({ filePath, mtimeMs: stat.mtimeMs }) : null
      if (br) return new Response(br, { headers: { ...headers, "content-encoding": "br", vary: "Accept-Encoding" } })
      const raw = readFileSync(filePath)
      const { body, encoding } = maybeGzip(candidate, raw, opts.acceptEncoding, stat.mtimeMs)
      if (encoding) Object.assign(headers, { "content-encoding": encoding, vary: "Accept-Encoding" })
      return new Response(body, { headers })
    }
  }

  const embeddedPath = opts.embedded[candidate]
  if (embeddedPath) {
    const headers: Record<string, string> = { ...SECURITY_HEADERS, "content-type": guessMime(candidate), "cache-control": cacheControlFor(candidate) }
    const br = acceptsBrotli(opts.acceptEncoding) ? brotliSibling({ embeddedBr: opts.embedded[candidate + ".br"] }) : null
    if (br) return new Response(br, { headers: { ...headers, "content-encoding": "br", vary: "Accept-Encoding" } })
    const raw = readFileSync(embeddedPath)
    const { body, encoding } = maybeGzip(candidate, raw, opts.acceptEncoding)
    if (encoding) Object.assign(headers, { "content-encoding": encoding, vary: "Accept-Encoding" })
    return new Response(body, { headers })
  }

  // SPA fallback (vue-router paths like /devices, /s/ana)
  if (opts.spaFallback === false) return null
  if (opts.staticDir) {
    const idx = join(opts.staticDir, "index.html")
    if (existsSync(idx)) {
      const raw = readFileSync(idx)
      const { body, encoding } = maybeGzip("/index.html", raw, opts.acceptEncoding)
      const headers: Record<string, string> = { ...SECURITY_HEADERS, "content-type": "text/html", "cache-control": "no-cache, must-revalidate" }
      if (encoding) headers["content-encoding"] = encoding
      return new Response(body, { headers })
    }
  }
  const embIdx = opts.embedded["/index.html"]
  if (embIdx) {
    const raw = readFileSync(embIdx)
    const { body, encoding } = maybeGzip("/index.html", raw, opts.acceptEncoding)
    const headers: Record<string, string> = { ...SECURITY_HEADERS, "content-type": "text/html", "cache-control": "no-cache, must-revalidate" }
    if (encoding) headers["content-encoding"] = encoding
    return new Response(body, { headers })
  }
  return null
}

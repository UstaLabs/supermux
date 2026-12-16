// Widgets v3: SVG an agent hands over, turned ONCE into draw ops the phones can paint without an SVG engine
// (docs/applets/widgets-v3.md §6). Paths come out as absolute M/L/C/Z only; shapes stay rect/circle/line;
// transforms become 2×3 matrices; gradients are inlined in user space. No DOM: a small XML reader is enough for SVG.

type Mat = [number, number, number, number, number, number]
const ID: Mat = [1, 0, 0, 1, 0, 0]
const mul = (m: Mat, n: Mat): Mat => [
  m[0] * n[0] + m[2] * n[1], m[1] * n[0] + m[3] * n[1],
  m[0] * n[2] + m[2] * n[3], m[1] * n[2] + m[3] * n[3],
  m[0] * n[4] + m[2] * n[5] + m[4], m[1] * n[4] + m[3] * n[5] + m[5],
]
const r4 = (n: number) => Math.round(n * 1000) / 1000

/* ---------------- XML ---------------- */
interface El { tag: string; attrs: Record<string, string>; children: El[]; text: string }
function parseXml(src: string): El | null {
  const s = src.replace(/<!--[\s\S]*?-->/g, "").replace(/<\?[\s\S]*?\?>/g, "").replace(/<!DOCTYPE[\s\S]*?>/gi, "").replace(/<!\[CDATA\[([\s\S]*?)\]\]>/g, "$1")
  const root: El = { tag: "#root", attrs: {}, children: [], text: "" }
  const stack: El[] = [root]
  const re = /<\/?([a-zA-Z][\w:.-]*)((?:\s+[\w:.-]+\s*=\s*(?:"[^"]*"|'[^']*'))*)\s*(\/?)>|([^<]+)/g
  let m: RegExpExecArray | null
  while ((m = re.exec(s))) {
    if (m[4] !== undefined) { stack[stack.length - 1]!.text += m[4]; continue }
    const tag = m[1]!.replace(/^svg:/, "")
    if (m[0].startsWith("</")) { while (stack.length > 1 && stack.pop()!.tag !== tag); continue }
    const attrs: Record<string, string> = {}
    for (const a of m[2]!.matchAll(/([\w:.-]+)\s*=\s*("([^"]*)"|'([^']*)')/g)) attrs[a[1]!] = (a[3] ?? a[4] ?? "").replace(/&quot;/g, '"').replace(/&amp;/g, "&").replace(/&lt;/g, "<").replace(/&gt;/g, ">")
    const el: El = { tag, attrs, children: [], text: "" }
    stack[stack.length - 1]!.children.push(el)
    if (!m[3]) stack.push(el)
  }
  return root.children.find((c) => c.tag === "svg") ?? null
}

/* ---------------- transforms ---------------- */
export function parseTransform(t: string): Mat | undefined {
  let m: Mat = ID
  let any = false
  for (const f of t.matchAll(/(matrix|translate|scale|rotate|skewX|skewY)\s*\(([^)]*)\)/g)) {
    const a = f[2]!.split(/[\s,]+/).filter(Boolean).map(Number)
    if (a.some((n) => !Number.isFinite(n))) return undefined
    let n: Mat = ID
    switch (f[1]) {
      case "matrix": if (a.length === 6) n = a as Mat; break
      case "translate": n = [1, 0, 0, 1, a[0] ?? 0, a[1] ?? 0]; break
      case "scale": n = [a[0] ?? 1, 0, 0, a[1] ?? a[0] ?? 1, 0, 0]; break
      case "rotate": {
        const r = ((a[0] ?? 0) * Math.PI) / 180, c = Math.cos(r), s = Math.sin(r)
        n = [c, s, -s, c, 0, 0]
        if (a.length === 3) n = mul(mul([1, 0, 0, 1, a[1]!, a[2]!], n), [1, 0, 0, 1, -a[1]!, -a[2]!])
        break
      }
      case "skewX": n = [1, 0, Math.tan(((a[0] ?? 0) * Math.PI) / 180), 1, 0, 0]; break
      case "skewY": n = [1, Math.tan(((a[0] ?? 0) * Math.PI) / 180), 0, 1, 0, 0]; break
    }
    m = mul(m, n)
    any = true
  }
  return any ? (m.map(r4) as Mat) : undefined
}

/* ---------------- paths ---------------- */
/** Path data → absolute M/L/C/Z only (arcs as cubic Béziers). [cmds]: how many commands came out. */
export function normalizePath(d: string): { d: string; cmds: number; points: [number, number][] } {
  const toks = d.match(/[a-zA-Z]|[-+]?(?:\d*\.\d+|\d+\.?)(?:[eE][-+]?\d+)?/g) ?? []
  const out: string[] = []
  const points: [number, number][] = []
  let i = 0, cmd = "", x = 0, y = 0, sx = 0, sy = 0, cx = 0, cy = 0, qx = 0, qy = 0, prev = ""
  const n = () => Number(toks[i++])
  const has = () => i < toks.length && !/^[a-zA-Z]$/.test(toks[i]!)
  const P = (a: number, b: number) => { points.push([a, b]); return `${r4(a)} ${r4(b)}` }
  const C = (x1: number, y1: number, x2: number, y2: number, ex: number, ey: number) => { out.push(`C${P(x1, y1)} ${P(x2, y2)} ${P(ex, ey)}`); cx = x2; cy = y2; x = ex; y = ey }
  let guard = 0
  while (i < toks.length && guard++ < 20000) {
    if (/^[a-zA-Z]$/.test(toks[i]!)) cmd = toks[i++]!
    else if (!cmd) break
    const rel = cmd === cmd.toLowerCase() && cmd !== "z" ? true : false
    const ox = rel ? x : 0, oy = rel ? y : 0
    switch (cmd.toUpperCase()) {
      case "M": { if (!has()) break; x = n() + ox; y = n() + oy; sx = x; sy = y; out.push(`M${P(x, y)}`); cmd = rel ? "l" : "L"; prev = "M"; continue }
      case "L": { if (!has()) break; x = n() + ox; y = n() + oy; out.push(`L${P(x, y)}`); prev = "L"; continue }
      case "H": { if (!has()) break; x = n() + ox; out.push(`L${P(x, y)}`); prev = "L"; continue }
      case "V": { if (!has()) break; y = n() + oy; out.push(`L${P(x, y)}`); prev = "L"; continue }
      case "C": { if (!has()) break; const a = [n() + ox, n() + oy, n() + ox, n() + oy, n() + ox, n() + oy]; C(a[0]!, a[1]!, a[2]!, a[3]!, a[4]!, a[5]!); prev = "C"; continue }
      case "S": { if (!has()) break; const x1 = prev === "C" ? 2 * x - cx : x, y1 = prev === "C" ? 2 * y - cy : y; const a = [n() + ox, n() + oy, n() + ox, n() + oy]; C(x1, y1, a[0]!, a[1]!, a[2]!, a[3]!); prev = "C"; continue }
      case "Q": { if (!has()) break; qx = n() + ox; qy = n() + oy; const ex = n() + ox, ey = n() + oy; C(x + (2 / 3) * (qx - x), y + (2 / 3) * (qy - y), ex + (2 / 3) * (qx - ex), ey + (2 / 3) * (qy - ey), ex, ey); prev = "Q"; continue }
      case "T": { if (!has()) break; qx = prev === "Q" ? 2 * x - qx : x; qy = prev === "Q" ? 2 * y - qy : y; const ex = n() + ox, ey = n() + oy; C(x + (2 / 3) * (qx - x), y + (2 / 3) * (qy - y), ex + (2 / 3) * (qx - ex), ey + (2 / 3) * (qy - ey), ex, ey); prev = "Q"; continue }
      case "A": {
        if (!has()) break
        const rx = Math.abs(n()), ry = Math.abs(n()), rot = n(), large = n(), sweep = n(), ex = n() + ox, ey = n() + oy
        for (const c of arcToCubics(x, y, rx, ry, rot, !!large, !!sweep, ex, ey)) C(...c)
        x = ex; y = ey; prev = "A"; continue
      }
      case "Z": { out.push("Z"); x = sx; y = sy; prev = "Z"; cmd = ""; continue }
    }
    i++ // a command with no numbers left, or garbage
  }
  return { d: out.join(" "), cmds: out.length, points }
}

/** An SVG elliptical arc as cubic Béziers of at most 90° each (the W3C endpoint → centre conversion). */
function arcToCubics(x1: number, y1: number, rx: number, ry: number, angle: number, large: boolean, sweep: boolean, x2: number, y2: number): [number, number, number, number, number, number][] {
  if (rx === 0 || ry === 0 || (x1 === x2 && y1 === y2)) return x1 === x2 && y1 === y2 ? [] : [[x1, y1, x2, y2, x2, y2]]
  const phi = (angle * Math.PI) / 180, cos = Math.cos(phi), sin = Math.sin(phi)
  const dx = (x1 - x2) / 2, dy = (y1 - y2) / 2
  const x1p = cos * dx + sin * dy, y1p = -sin * dx + cos * dy
  const lam = (x1p * x1p) / (rx * rx) + (y1p * y1p) / (ry * ry)
  if (lam > 1) { rx *= Math.sqrt(lam); ry *= Math.sqrt(lam) }
  const num = rx * rx * ry * ry - rx * rx * y1p * y1p - ry * ry * x1p * x1p
  const den = rx * rx * y1p * y1p + ry * ry * x1p * x1p
  const co = (large === sweep ? -1 : 1) * Math.sqrt(Math.max(0, num / den))
  const cxp = (co * rx * y1p) / ry, cyp = (-co * ry * x1p) / rx
  const cx = cos * cxp - sin * cyp + (x1 + x2) / 2, cy = sin * cxp + cos * cyp + (y1 + y2) / 2
  const ang = (ux: number, uy: number, vx: number, vy: number) => { const a = Math.atan2(ux * vy - uy * vx, ux * vx + uy * vy); return a }
  const t1 = ang(1, 0, (x1p - cxp) / rx, (y1p - cyp) / ry)
  let dt = ang((x1p - cxp) / rx, (y1p - cyp) / ry, (-x1p - cxp) / rx, (-y1p - cyp) / ry)
  if (!sweep && dt > 0) dt -= 2 * Math.PI
  if (sweep && dt < 0) dt += 2 * Math.PI
  const segs = Math.max(1, Math.ceil(Math.abs(dt) / (Math.PI / 2)))
  const step = dt / segs, k = (4 / 3) * Math.tan(step / 4)
  const pt = (t: number): [number, number] => [cx + rx * Math.cos(t) * cos - ry * Math.sin(t) * sin, cy + rx * Math.cos(t) * sin + ry * Math.sin(t) * cos]
  const dv = (t: number): [number, number] => [-rx * Math.sin(t) * cos - ry * Math.cos(t) * sin, -rx * Math.sin(t) * sin + ry * Math.cos(t) * cos]
  const out: [number, number, number, number, number, number][] = []
  let t = t1
  for (let s = 0; s < segs; s++) {
    const a = pt(t), b = pt(t + step), da = dv(t), db = dv(t + step)
    out.push([a[0] + k * da[0], a[1] + k * da[1], b[0] - k * db[0], b[1] - k * db[1], b[0], b[1]])
    t += step
  }
  return out
}

/* ---------------- SVG → draw ---------------- */
type Paint = string | { linear?: number[]; radial?: number[]; stops: [number, string][] } | "none"
interface Grad { kind: "linear" | "radial"; attrs: Record<string, string>; stops: [number, string][]; href?: string }

const NAMED: Record<string, string> = { black: "#000000", white: "#ffffff", red: "#ff0000", green: "#008000", blue: "#0000ff", yellow: "#ffff00", orange: "#ffa500", gray: "#808080", grey: "#808080", purple: "#800080", pink: "#ffc0cb", transparent: "none", none: "none", currentcolor: "text" }
function colour(v: string | undefined, opacity = 1): string | undefined {
  if (!v) return undefined
  let s = v.trim().toLowerCase()
  if (NAMED[s]) s = NAMED[s]!
  if (s === "none" || s === "text") return s
  let m = /^#([0-9a-f]{3})$/.exec(s)
  if (m) s = "#" + [...m[1]!].map((c) => c + c).join("")
  m = /^rgba?\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)\s*(?:,\s*([\d.]+)\s*)?\)$/.exec(s)
  if (m) { s = "#" + [m[1], m[2], m[3]].map((c) => Math.min(255, Number(c)).toString(16).padStart(2, "0")).join(""); if (m[4]) opacity *= Number(m[4]) }
  if (!/^#[0-9a-f]{6}$/.test(s)) return undefined
  return opacity < 1 ? `${s}/${r4(Math.max(0, opacity))}` : s
}

export function svgToDraw(src: string): { view: [number, number]; origin: [number, number]; ops: Record<string, unknown>[]; problems: string[] } {
  const problems: string[] = []
  const root = parseXml(src)
  if (!root) return { view: [24, 24], origin: [0, 0], ops: [], problems: ["the SVG couldn't be read (no <svg> element)"] }
  const vb = (root.attrs.viewBox ?? `0 0 ${parseFloat(root.attrs.width ?? "24") || 24} ${parseFloat(root.attrs.height ?? "24") || 24}`).split(/[\s,]+/).map(Number)
  const view: [number, number] = [vb[2] || 24, vb[3] || 24]
  const origin: [number, number] = [vb[0] || 0, vb[1] || 0]
  const grads = new Map<string, Grad>()
  const collect = (el: El) => {
    for (const c of el.children) {
      if ((c.tag === "linearGradient" || c.tag === "radialGradient") && c.attrs.id) {
        const stops = c.children.filter((s) => s.tag === "stop").map((s): [number, string] => {
          const st = styleOf(s)
          const off = st("offset") ?? "0"
          const o = off.endsWith("%") ? parseFloat(off) / 100 : parseFloat(off)
          return [Math.min(1, Math.max(0, o || 0)), colour(st("stop-color") ?? "#000000", Number(st("stop-opacity") ?? 1)) ?? "#000000"]
        })
        grads.set(c.attrs.id, { kind: c.tag === "linearGradient" ? "linear" : "radial", attrs: c.attrs, stops, href: (c.attrs.href ?? c.attrs["xlink:href"])?.replace(/^#/, "") })
      }
      collect(c)
    }
  }
  collect(root)
  const dropped = new Set<string>()

  /** A gradient in user space for a shape whose bounds are [bb] (objectBoundingBox units converted). */
  const gradient = (id: string, bb: [number, number, number, number]): Paint | undefined => {
    let g = grads.get(id)
    if (!g) return undefined
    const stops = g.stops.length ? g.stops : grads.get(g.href ?? "")?.stops ?? []
    if (!stops.length) return undefined
    const a = { ...(grads.get(g.href ?? "")?.attrs ?? {}), ...g.attrs }
    const user = a.gradientUnits === "userSpaceOnUse"
    const v = (k: string, d: number, axis: 0 | 1 | 2) => {
      const raw = a[k]
      let n = raw === undefined ? d : raw.endsWith("%") ? parseFloat(raw) / 100 : parseFloat(raw)
      if (!Number.isFinite(n)) n = d
      if (user) return raw !== undefined && raw.endsWith("%") ? n * (axis === 1 ? view[1] : view[0]) : n
      return axis === 0 ? bb[0] + n * bb[2] : axis === 1 ? bb[1] + n * bb[3] : n * Math.max(bb[2], bb[3])
    }
    if (g.kind === "linear") return { linear: [v("x1", 0, 0), v("y1", 0, 1), v("x2", 1, 0), v("y2", 0, 1)].map(r4), stops }
    return { radial: [v("cx", 0.5, 0), v("cy", 0.5, 1), v("r", 0.5, 2)].map(r4), stops }
  }

  const walk = (el: El, inherited: Record<string, string>): Record<string, unknown>[] => {
    const out: Record<string, unknown>[] = []
    for (const c of el.children) {
      if (["defs", "title", "desc", "metadata", "linearGradient", "radialGradient", "style"].includes(c.tag)) continue
      if (["filter", "pattern", "mask", "foreignObject", "use", "image", "symbol", "clipPath", "marker"].includes(c.tag)) { dropped.add(c.tag); continue }
      const st = styleOf(c)
      const inh = { ...inherited }
      for (const k of ["fill", "stroke", "stroke-width", "stroke-linecap", "stroke-linejoin", "fill-opacity", "stroke-opacity", "font-size", "font-weight", "text-anchor"]) { const v = st(k); if (v !== undefined) inh[k] = v }
      const opacity = st("opacity") !== undefined ? Number(st("opacity")) : undefined
      const matrix = c.attrs.transform ? parseTransform(c.attrs.transform) : undefined
      const num = (k: string) => parseFloat(c.attrs[k] ?? "0") || 0
      let shape: Record<string, unknown> | null = null
      let bb: [number, number, number, number] = [0, 0, 0, 0]
      const bbOf = (pts: [number, number][]) => { if (!pts.length) return; const xs = pts.map((p) => p[0]), ys = pts.map((p) => p[1]); const x0 = Math.min(...xs), y0 = Math.min(...ys); bb = [x0, y0, Math.max(...xs) - x0, Math.max(...ys) - y0] }
      switch (c.tag) {
        case "g": case "svg": case "a": {
          const kids = walk(c, inh)
          if (kids.length) out.push(Object.fromEntries(Object.entries({ group: kids, matrix, opacity }).filter(([, v]) => v !== undefined)))
          continue
        }
        case "path": { const p = normalizePath(c.attrs.d ?? ""); if (!p.d) continue; bbOf(p.points); shape = { path: p.d }; break }
        case "rect": { const w = num("width"), h = num("height"); if (w <= 0 || h <= 0) continue; bb = [num("x"), num("y"), w, h]; shape = { rect: bb.map(r4), ...(num("rx") || num("ry") ? { r: r4(num("rx") || num("ry")) } : {}) }; break }
        case "circle": { const r = num("r"); if (r <= 0) continue; bb = [num("cx") - r, num("cy") - r, 2 * r, 2 * r]; shape = { circle: [num("cx"), num("cy"), r].map(r4) }; break }
        case "ellipse": { const cx = num("cx"), cy = num("cy"), rx = num("rx"), ry = num("ry"); if (rx <= 0 || ry <= 0) continue; const p = normalizePath(`M${cx - rx} ${cy}A${rx} ${ry} 0 1 0 ${cx + rx} ${cy}A${rx} ${ry} 0 1 0 ${cx - rx} ${cy}Z`); bb = [cx - rx, cy - ry, 2 * rx, 2 * ry]; shape = { path: p.d }; break }
        case "line": { shape = { line: [num("x1"), num("y1"), num("x2"), num("y2")].map(r4) }; bb = [Math.min(num("x1"), num("x2")), Math.min(num("y1"), num("y2")), Math.abs(num("x2") - num("x1")), Math.abs(num("y2") - num("y1"))]; break }
        case "polyline": case "polygon": { const pts = (c.attrs.points ?? "").trim(); if (!pts) continue; const p = normalizePath("M" + pts + (c.tag === "polygon" ? "Z" : "")); bbOf(p.points); shape = { path: p.d }; break }
        case "text": { const t = (c.text || c.children.map((k) => k.text).join("")).trim(); if (!t) continue; shape = { text: t.slice(0, 60), at: [num("x"), num("y")], ...(inh["font-size"] ? { size: parseFloat(inh["font-size"]) } : {}), ...(inh["font-weight"] ? { weight: Number(inh["font-weight"]) || (inh["font-weight"] === "bold" ? 700 : 400) } : {}), ...(inh["text-anchor"] ? { anchor: inh["text-anchor"] } : {}) }; break }
        default: dropped.add(c.tag); continue
      }
      const paintOf = (v: string | undefined, op: string | undefined): Paint | undefined => {
        if (v === undefined) return undefined
        const m = /url\(\s*#([^)\s]+)\s*\)/.exec(v)
        if (m) return gradient(m[1]!, bb) ?? "none"
        return colour(v, op !== undefined ? Number(op) : 1)
      }
      const isLine = c.tag === "line" || c.tag === "polyline"
      const fill = isLine ? "none" : paintOf(inh.fill ?? "#000000", inh["fill-opacity"])
      const stroke = paintOf(inh.stroke, inh["stroke-opacity"])
      const op: Record<string, unknown> = { ...shape }
      if (fill !== undefined) op.fill = fill
      if (stroke !== undefined && stroke !== "none") { op.stroke = stroke; op.w = parseFloat(inh["stroke-width"] ?? "1") || 1; if (inh["stroke-linecap"]) op.cap = inh["stroke-linecap"]; if (inh["stroke-linejoin"]) op.join = inh["stroke-linejoin"] }
      if (op.fill === "none" && !op.stroke) continue
      if (opacity !== undefined && opacity < 1) op.opacity = opacity
      out.push(matrix ? { group: [op], matrix } : op)
    }
    return out
  }
  const ops = walk(root, {})
  if (dropped.size) problems.push(`left out of the drawing (phones can't draw them): ${[...dropped].map((t) => `<${t}>`).join(", ")}`)
  if (!ops.length) problems.push("the SVG has nothing the phones can draw")
  return { view, origin, ops, problems }
}

function styleOf(el: El): (k: string) => string | undefined {
  const s: Record<string, string> = {}
  for (const part of (el.attrs.style ?? "").split(";")) { const i = part.indexOf(":"); if (i > 0) s[part.slice(0, i).trim()] = part.slice(i + 1).trim() }
  return (k) => s[k] ?? el.attrs[k]
}

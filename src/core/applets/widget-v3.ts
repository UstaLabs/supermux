// Widgets v3 (docs/applets/widgets-v3.md): an applet's widget as a layout tree the phones draw natively, with text
// roles, fitting by priority, charts from data and a drawing surface. The broker validates what the applet answers,
// normalizes it (SVG becomes draw ops, every path becomes absolute M/L/C/Z, every size and Lock Screen slot is
// filled) and derives a v1 summary for apps that only know older widgets.
import { svgToDraw, normalizePath, parseTransform } from "./widget-svg"
import type { WidgetSummary } from "./widget"

export const V3_CLASSES = ["slim", "small", "medium", "tall", "large", "xlarge"] as const
export type V3Class = (typeof V3_CLASSES)[number]
const CHAIN: Record<V3Class, V3Class[]> = {
  slim: ["small", "medium"], small: ["medium"], medium: ["small"], tall: ["large", "small"], large: ["medium"], xlarge: ["large", "medium"],
}

export type Node = Record<string, unknown> & { type: string }
export interface WidgetDoc3 {
  v: 3
  title: string
  href?: string
  label?: string
  theme: { accent: string; surface: "plain" | "tint" | "accent" | "gradient"; gradient?: [string, string] }
  layouts: Record<V3Class, Node>
  lock: { circular: Node; rectangular: Node; inline: string }
  /** The moments (ISO, sorted, ≤ 48) a "when" {from, until} flips: iPhone makes a timeline entry for each one ahead, Android
   *  sets an alarm for the next. Absent when nothing in the widget depends on the time. */
  changes?: string[]
}
export interface ParsedWidget3 { doc: WidgetDoc3; summary: WidgetSummary | null; problems: string[] }

const MAX_BYTES = 64 * 1024
const MAX_NODES = 400
const MAX_CHANGES = 48
const HEX = /^#[0-9a-fA-F]{6}$/
const TOKENS = new Set(["accent", "text", "text2", "text3", "fill", "sep", "good", "bad", "warn", "info", "surface"])
const ROLES = new Set(["display", "big", "title", "headline", "body", "sub", "caption", "label", "mono"])
const ICONS = new Set(["tray", "question", "flask", "play", "check", "clock", "eye", "heart", "film", "briefcase", "send", "x", "bolt", "bike", "mountain", "flame", "calendar", "up", "down", "chevron", "sparkle", "timer", "star", "bell", "person", "chart", "dot"])
const isObj = (x: unknown): x is Record<string, unknown> => !!x && typeof x === "object" && !Array.isArray(x)
const num = (x: unknown): number | undefined => (typeof x === "number" && Number.isFinite(x) ? x : undefined)
const str = (x: unknown, max: number): string | undefined => (typeof x === "string" && x.trim() ? x.trim().slice(0, max) : typeof x === "number" && Number.isFinite(x) ? String(x) : undefined)
const appPath = (x: unknown): string | undefined => { const s = str(x, 300); return s && !/^[a-z][a-z0-9+.-]*:/i.test(s) && !s.startsWith("//") ? s : undefined }
const pick = <T>(x: unknown, allowed: readonly T[]): T | undefined => (allowed.includes(x as T) ? (x as T) : undefined)
const clean = <T extends Record<string, unknown>>(o: T): T => { for (const k of Object.keys(o)) if (o[k] === undefined) delete o[k]; return o }

/** A colour: a token or #rrggbb, with an optional /alpha. */
export function paint(x: unknown): string | undefined {
  if (typeof x !== "string") return undefined
  const [c, a] = x.trim().split("/") // platform-ok: url (a colour's /alpha, not a path)
  if (!c || (!TOKENS.has(c) && !HEX.test(c))) return undefined
  if (a === undefined) return c.toLowerCase().startsWith("#") ? c.toLowerCase() : c
  const al = Number(a)
  if (!Number.isFinite(al)) return undefined
  return `${c.startsWith("#") ? c.toLowerCase() : c}/${Math.round(Math.min(1, Math.max(0, al)) * 1000) / 1000}`
}

class Reader {
  problems: string[] = []
  nodes = 0
  /** Every from/until in the document: the moments the widget changes by itself. */
  times = new Set<string>()
  constructor(private readonly actions: Set<string>) {}

  note(p: string) { if (this.problems.length < 40 && !this.problems.includes(p)) this.problems.push(p) }

  action(x: unknown, where: string): string | undefined {
    const a = str(x, 32)
    if (!a) return undefined
    if (!this.actions.has(a)) { this.note(`${where}: action "${a}" isn't in applet.json "widget.actions"; the tap is left out`); return undefined }
    return a
  }
  args(x: unknown): Record<string, string | number | boolean> | undefined {
    if (!isObj(x)) return undefined
    const out: Record<string, string | number | boolean> = {}
    for (const [k, v] of Object.entries(x).slice(0, 8)) {
      if (typeof v === "string") out[k] = v.slice(0, 200)
      else if ((typeof v === "number" && Number.isFinite(v)) || typeof v === "boolean") out[k] = v
    }
    return Object.keys(out).length ? out : undefined
  }
  buttonRef(x: unknown, where: string): Record<string, unknown> | undefined {
    if (!isObj(x)) return undefined
    const action = this.action(x.action, where)
    if (!action) { if (x.action === undefined) this.note(`${where}: a button needs an "action"`); return undefined }
    const title = str(x.title, 30), icon = this.icon(x.icon, where)
    if (!title && !icon) { this.note(`${where}: a button needs a "title" or an "icon"`); return undefined }
    return clean({ title, icon, action, args: this.args(x.args), style: pick(x.style, ["tint", "fill", "plain"] as const) })
  }
  icon(x: unknown, where: string): string | undefined {
    const n = str(x, 32)
    if (!n) return undefined
    if (!ICONS.has(n)) { this.note(`${where}: no icon named "${n}" (it draws "sparkle"); the names are in docs/applets/widgets-v3.md`) }
    return n
  }
  paintOr(x: unknown, where: string, field: string): string | undefined {
    if (x === undefined) return undefined
    const p = paint(x)
    if (!p) this.note(`${where}.${field}: "${String(x).slice(0, 30)}" isn't a colour (a role like accent, text2, good, or #rrggbb, with an optional /0.5)`)
    return p
  }
  /** Size conditions (minW…maxH) and time conditions (from/until: the node exists from, and up to but not at, until). */
  when(x: unknown, where = "when"): Record<string, number | string> | undefined {
    if (!isObj(x)) return undefined
    const out: Record<string, number | string> = {}
    for (const k of ["minW", "maxW", "minH", "maxH"]) { const n = num(x[k]); if (n !== undefined) out[k] = n }
    for (const k of ["from", "until"] as const) {
      if (x[k] === undefined) continue
      const t = typeof x[k] === "string" || typeof x[k] === "number" ? Date.parse(String(x[k])) : NaN
      if (Number.isNaN(t)) { this.note(`${where}.${k}: "${String(x[k]).slice(0, 30)}" isn't a time (use ISO 8601 with a zone, e.g. 2026-12-03T10:30:00+03:00)`); continue }
      out[k] = new Date(t).toISOString()
      this.times.add(out[k] as string)
    }
    if (typeof out.from === "string" && typeof out.until === "string" && out.from >= out.until) this.note(`${where}: "from" must be before "until"; the node never shows`)
    return Object.keys(out).length ? out : undefined
  }

  common(b: Record<string, unknown>, where: string): Record<string, unknown> {
    const pad = typeof b.pad === "number" ? b.pad : Array.isArray(b.pad) && b.pad.length === 2 && b.pad.every((n) => typeof n === "number") ? b.pad : undefined
    const action = b.action !== undefined ? this.action(b.action, where) : undefined
    return clean({
      priority: num(b.priority), when: this.when(b.when, `${where}.when`), tint: b.tint === "accent" ? "accent" : undefined, pad,
      bg: this.paintOr(b.bg, where, "bg"), radius: num(b.radius),
      border: isObj(b.border) ? clean({ color: this.paintOr(b.border.color, where, "border.color"), w: num(b.border.w) }) : undefined,
      opacity: num(b.opacity) !== undefined ? Math.min(1, Math.max(0, b.opacity as number)) : undefined,
      grow: b.grow === true ? true : undefined, w: num(b.w), h: num(b.h),
      self: pick(b.self, ["start", "center", "end", "stretch"] as const), label: str(b.label, 200),
      href: appPath(b.href), action, args: action ? this.args(b.args) : undefined,
      bleed: b.bleed === true ? true : undefined,
    })
  }

  kids(x: unknown, where: string, depth: number): Node[] {
    if (!Array.isArray(x)) return []
    return x.slice(0, 40).map((c, i) => this.node(c, `${where}[${i}]`, depth + 1)).filter((n): n is Node => !!n)
  }

  text(b: Record<string, unknown>, where: string): Record<string, unknown> | null {
    const role = typeof b.role === "string" ? (ROLES.has(b.role) ? b.role : (this.note(`${where}: unknown text role "${b.role}"`), undefined)) : undefined
    const style = clean({ role, color: this.paintOr(b.color, where, "color"), weight: num(b.weight), size: num(b.size) })
    if (Array.isArray(b.runs)) {
      const runs = b.runs.slice(0, 8).filter(isObj).map((r, i) => {
        const t = typeof r.text === "string" ? r.text.slice(0, 160) : undefined
        if (!t) return null
        return clean({ text: t, role: typeof r.role === "string" && ROLES.has(r.role) ? r.role : undefined, color: this.paintOr(r.color, `${where}.runs[${i}]`, "color"), weight: num(r.weight), tint: r.tint === "accent" ? "accent" : undefined })
      }).filter(Boolean)
      if (!runs.length) { this.note(`${where}: text "runs" are empty`); return null }
      return { ...style, runs }
    }
    if (isObj(b.time)) {
      const to = typeof b.time.to === "string" && !Number.isNaN(Date.parse(b.time.to)) ? new Date(b.time.to).toISOString() : undefined
      if (!to) { this.note(`${where}: "time.to" must be a date`); return null }
      return { ...style, time: { to, style: pick(b.time.style, ["relative", "timer", "clock"] as const) ?? "relative" } }
    }
    const t = str(b.text, 200)
    if (!t) { this.note(`${where}: a text needs "text", "runs" or "time"`); return null }
    return { ...style, text: t }
  }

  node(x: unknown, where: string, depth = 0): Node | null {
    if (typeof x === "string") x = { type: "text", text: x }
    if (!isObj(x) || typeof x.type !== "string") { this.note(`${where}: a node needs a "type"`); return null }
    if (depth > 12) { this.note(`${where}: nested too deeply`); return null }
    if (++this.nodes > MAX_NODES * 6) return null
    const b = x
    const c = this.common(b, where)
    const out = (o: Record<string, unknown>): Node => ({ type: b.type as string, ...c, ...clean(o) }) as Node
    switch (b.type) {
      case "col": case "row":
        return out({ children: this.kids(b.children, `${where}.children`, depth), gap: num(b.gap), align: pick(b.align, ["start", "center", "end", "stretch", "baseline"] as const), justify: pick(b.justify, ["start", "center", "end", "between"] as const) })
      case "stack":
        return out({ children: this.kids(b.children, `${where}.children`, depth), align: pick(b.align, ["center", "stretch"] as const) })
      case "spacer": return out({ size: num(b.size) })
      case "divider": return out({})
      case "text": { const t = this.text(b, where); return t ? out({ ...t, lines: num(b.lines) !== undefined ? Math.max(1, Math.min(6, Math.round(b.lines as number))) : undefined, align: pick(b.align, ["start", "center", "end"] as const) }) : null }
      case "icon": { const n = this.icon(b.name, where); if (!n) { this.note(`${where}: an icon needs a "name"`); return null } return out({ name: n, size: num(b.size), color: this.paintOr(b.color, where, "color"), circle: b.circle === true ? true : this.paintOr(b.circle, where, "circle") }) }
      case "chip": { const t = str(b.text, 30); if (!t) { this.note(`${where}: a chip needs "text"`); return null } return out({ text: t, icon: this.icon(b.icon, where), color: this.paintOr(b.color, where, "color") }) }
      case "bar": {
        const segments = (Array.isArray(b.segments) ? b.segments : []).slice(0, 6).filter(isObj).map((s) => clean({ value: Math.max(0, num(s.value) ?? 0), label: str(s.label, 24) ?? "", color: paint(s.color) ?? "accent", tint: s.tint === "accent" ? "accent" : undefined }))
        if (!segments.length) { this.note(`${where}: a bar needs "segments"`); return null }
        return out({ segments, total: num(b.total), thick: num(b.thick), legend: b.legend === true ? true : b.legend === "stack" ? "stack" : undefined })
      }
      case "gauge": return out({ value: Math.min(1, Math.max(0, num(b.value) ?? 0)), text: str(b.text, 8), sub: str(b.sub, 16), icon: this.icon(b.icon, where), size: num(b.size), stroke: num(b.stroke), color: this.paintOr(b.color, where, "color") })
      case "chart": {
        const values = (Array.isArray(b.values) ? b.values : Array.isArray(b.points) ? b.points : []).slice(-60).map(Number).filter(Number.isFinite)
        if (values.length < 2) { this.note(`${where}: a chart needs at least 2 "values"`); return null }
        const labels = Array.isArray(b.labels) ? b.labels.slice(0, 16).map((l) => str(l, 8) ?? "") : undefined
        const hl = b.highlight === "last" ? "last" : num(b.highlight)
        return out({ kind: pick(b.kind, ["bars", "line", "area"] as const) ?? "bars", values, labels, highlight: hl, goal: num(b.goal), color: this.paintOr(b.color, where, "color") })
      }
      case "list": {
        const rows = (Array.isArray(b.rows) ? b.rows : []).slice(0, 8).filter(isObj).map((r, i) => this.row(r, `${where}.rows[${i}]`)).filter(Boolean)
        if (Array.isArray(b.rows) && b.rows.length > 8) this.note(`${where}: a list shows at most 8 rows; use "more" and "total" for the rest`)
        return out({ rows, lines: num(b.lines), subs: b.subs === false ? false : undefined, dense: b.dense === true ? true : undefined, dividers: b.dividers === false ? false : undefined, gap: num(b.gap), more: str(b.more, 40), total: num(b.total) })
      }
      case "button": { const r = this.buttonRef(b, where); return r ? out(r) : null }
      case "toggle": {
        const action = this.action(b.action, where), title = str(b.title, 40)
        if (!action || !title) { if (!title) this.note(`${where}: a toggle needs a "title"`); return null }
        return out({ title, on: b.on === true, action, args: this.args(b.args) })
      }
      case "image": { const src = appPath(b.src); if (!src) { this.note(`${where}: an image needs a "src" inside the applet`); return null } return out({ src, fit: pick(b.fit, ["contain", "cover"] as const) }) }
      case "svg": {
        if (typeof b.svg !== "string") { this.note(`${where}: an svg node needs "svg" (the SVG source)`); return null }
        const d = svgToDraw(b.svg)
        for (const p of d.problems) this.note(`${where}: ${p}`)
        if (!d.ops.length) return null
        if (!c.label) this.note(`${where}: a drawing needs a "label" (what VoiceOver says)`)
        return { type: "draw", ...c, ...clean({ view: d.view, origin: d.origin[0] || d.origin[1] ? d.origin : undefined, fit: pick(b.fit, ["contain", "cover", "stretch"] as const), fill: b.fill === true ? true : undefined }), ops: d.ops } as Node
      }
      case "draw": {
        const view = Array.isArray(b.view) && b.view.length === 2 && b.view.every((n) => typeof n === "number" && n > 0) ? b.view as number[] : undefined
        if (!view) { this.note(`${where}: a drawing needs "view": [width, height]`); return null }
        if (!c.label) this.note(`${where}: a drawing needs a "label" (what VoiceOver says)`)
        const budget = { cmds: 0 }
        const ops = this.ops(b.ops, `${where}.ops`, budget, 0)
        if (budget.cmds > 2000) { this.note(`${where}: more than 2,000 path commands; simplify the drawing`); return null }
        const origin = Array.isArray(b.origin) && b.origin.length === 2 && b.origin.every((n) => typeof n === "number") ? b.origin : undefined
        return out({ view, origin, fit: pick(b.fit, ["contain", "cover", "stretch"] as const), fill: b.fill === true ? true : undefined, ops })
      }
    }
    this.note(`${where}: unknown node type "${b.type}"`)
    return null
  }

  row(r: Record<string, unknown>, where: string): Record<string, unknown> | null {
    const title = str(r.title, 100)
    if (!title) return null
    let lead: Record<string, unknown> | undefined
    if (isObj(r.lead)) {
      const L = r.lead, color = this.paintOr(L.color, `${where}.lead`, "color")
      if (L.icon !== undefined) lead = clean({ icon: this.icon(L.icon, `${where}.lead`) ?? "sparkle", color })
      else if (L.avatar !== undefined) lead = clean({ avatar: str(L.avatar, 2) ?? "?", color })
      else if (L.time !== undefined) lead = clean({ time: str(L.time, 6) ?? "", color })
      else if (L.dot !== undefined) lead = clean({ dot: this.paintOr(L.dot, `${where}.lead`, "dot") ?? "accent" })
    }
    const chip = isObj(r.chip) && str(r.chip.text, 20) ? clean({ text: str(r.chip.text, 20), icon: this.icon(r.chip.icon, where), color: this.paintOr(r.chip.color, `${where}.chip`, "color") }) : undefined
    return clean({
      lead, tag: str(r.tag, 10), title, sub: str(r.sub, 60), subColor: this.paintOr(r.subColor, where, "subColor"),
      value: str(r.value, 16), valueIcon: this.icon(r.valueIcon, where), valueColor: this.paintOr(r.valueColor, where, "valueColor"),
      chip, button: this.buttonRef(r.button, `${where}.button`), href: appPath(r.href),
    })
  }

  fillPaint(x: unknown, where: string, field = "fill"): unknown {
    if (x === undefined) return undefined
    if (x === "none") return "none"
    if (isObj(x)) {
      const stops = (Array.isArray(x.stops) ? x.stops : []).slice(0, 8).map((s, i, all) => Array.isArray(s) ? [Math.min(1, Math.max(0, Number(s[0]) || 0)), paint(s[1]) ?? "accent"] : [all.length > 1 ? i / (all.length - 1) : 0, paint(s) ?? "accent"])
      if (stops.length < 1) { this.note(`${where}: a gradient needs "stops"`); return undefined }
      if (Array.isArray(x.linear) && x.linear.length === 4 && x.linear.every((n) => typeof n === "number")) return { linear: x.linear, stops }
      if (Array.isArray(x.radial) && x.radial.length === 3 && x.radial.every((n) => typeof n === "number")) return { radial: x.radial, stops }
      this.note(`${where}: a gradient needs "linear": [x1,y1,x2,y2] or "radial": [cx,cy,r]`)
      return undefined
    }
    return this.paintOr(x, where, field)
  }

  ops(x: unknown, where: string, budget: { cmds: number }, depth: number): Record<string, unknown>[] {
    if (!Array.isArray(x) || depth > 8) return []
    const out: Record<string, unknown>[] = []
    for (const [i, op] of x.slice(0, 400).entries()) {
      if (!isObj(op)) continue
      const w = `${where}[${i}]`
      const style = clean({
        fill: this.fillPaint(op.fill, w), stroke: this.fillPaint(op.stroke, w, "stroke"), w: num(op.w), cap: pick(op.cap, ["round", "butt", "square"] as const),
        join: pick(op.join, ["round", "miter", "bevel"] as const), dash: Array.isArray(op.dash) ? op.dash.filter((n) => typeof n === "number").slice(0, 6) : undefined,
        opacity: num(op.opacity), tint: op.tint === "accent" ? "accent" : undefined,
      })
      const nums = (a: unknown, n: number) => Array.isArray(a) && a.length === n && a.every((v) => typeof v === "number" && Number.isFinite(v)) ? a as number[] : undefined
      if (typeof op.path === "string") {
        const d = normalizePath(op.path)
        budget.cmds += d.cmds
        if (d.d) out.push({ path: d.d, ...style })
      } else if (nums(op.rect, 4)) out.push(clean({ rect: op.rect, r: num(op.r), ...style }))
      else if (nums(op.circle, 3)) out.push({ circle: op.circle, ...style })
      else if (nums(op.line, 4)) out.push({ line: op.line, ...style })
      else if (op.text !== undefined && nums(op.at, 2)) out.push(clean({ text: str(op.text, 60), at: op.at, size: num(op.size), weight: num(op.weight), anchor: pick(op.anchor, ["start", "middle", "end"] as const), ...style }))
      else if (Array.isArray(op.group)) {
        const matrix = nums(op.matrix, 6) ?? (typeof op.transform === "string" ? parseTransform(op.transform) : undefined)
        const clip = typeof op.clip === "string" ? normalizePath(op.clip).d || undefined : undefined
        out.push(clean({ group: this.ops(op.group, `${w}.group`, budget, depth + 1), matrix, clip, opacity: num(op.opacity), tint: style.tint }))
      } else this.note(`${w}: unknown draw op (path, rect, circle, line, text, group)`)
    }
    return out
  }
}

/** Walks every node of a tree. */
function walk(n: Node | undefined, f: (n: Node) => void) {
  if (!n) return
  f(n)
  if (Array.isArray(n.children)) for (const c of n.children as Node[]) walk(c, f)
}
const countNodes = (n: Node) => { let k = 0; walk(n, () => k++); return k }

/** Applet answer → normalized v3 document. Null when it isn't v3 or says nothing usable. */
export function parseWidget3(raw: unknown, opts: { title: string; actions?: string[]; accent?: string }): ParsedWidget3 | null {
  if (!isObj(raw) || raw.v !== 3) return null
  const r = new Reader(new Set(opts.actions ?? []))
  const th = isObj(raw.theme) ? raw.theme : {}
  const accent = typeof th.accent === "string" && HEX.test(th.accent) ? th.accent.toLowerCase() : opts.accent && HEX.test(opts.accent) ? opts.accent.toLowerCase() : "#5b6ee1"
  if (th.accent !== undefined && accent !== String(th.accent).toLowerCase()) r.note(`theme.accent must be #rrggbb; using ${accent}`)
  const surface = pick(th.surface, ["plain", "tint", "accent", "gradient"] as const) ?? "plain"
  const gradient = Array.isArray(th.gradient) && th.gradient.length === 2 && th.gradient.every((c) => typeof c === "string" && HEX.test(c)) ? th.gradient.map((c) => (c as string).toLowerCase()) as [string, string] : undefined
  if (surface === "gradient" && !gradient) r.note(`theme.surface "gradient" needs "gradient": ["#from", "#to"]; using the accent`)

  const given: Partial<Record<V3Class, Node>> = {}
  const body = raw.body !== undefined ? r.node(raw.body, "body") ?? undefined : undefined
  const layouts = isObj(raw.layouts) ? raw.layouts : {}
  for (const k of V3_CLASSES) if (layouts[k] !== undefined) { const n = r.node(layouts[k], `layouts.${k}`); if (n) given[k] = n }
  for (const k of Object.keys(layouts)) if (!(V3_CLASSES as readonly string[]).includes(k)) r.note(`layouts.${k}: not a size (${V3_CLASSES.join(", ")})`)
  const any = V3_CLASSES.find((k) => given[k]) ?? (body ? "body" : undefined)
  if (!any) { r.note("no layout: give \"body\" or \"layouts\""); return null }
  const filled = {} as Record<V3Class, Node>
  for (const k of V3_CLASSES) filled[k] = given[k] ?? body ?? given[CHAIN[k].find((c) => given[c])!] ?? given[V3_CLASSES.find((c) => given[c])!]!
  for (const k of V3_CLASSES) if (countNodes(filled[k]) > MAX_NODES) r.note(`layouts.${k}: more than ${MAX_NODES} nodes`)

  const title = str(raw.title, 40) ?? opts.title
  const label = str(raw.label, 200)
  const fig = firstFigure(filled.small)
  const lock = isObj(raw.lock) ? raw.lock : {}
  const circular = (lock.circular !== undefined ? r.node(lock.circular, "lock.circular") : null) ?? firstGauge(filled.small) ?? { type: "text", text: fig?.text ?? title.slice(0, 2), role: "headline", align: "center" }
  const texts = allTexts(filled.small).slice(0, 2)
  const rectangular = (lock.rectangular !== undefined ? r.node(lock.rectangular, "lock.rectangular") : null) ?? { type: "col", gap: 1, children: [{ type: "text", text: title, role: "headline" }, ...texts.map((t) => ({ type: "text", text: t, role: "caption" }))] }
  const inline = str(lock.inline, 48) ?? label ?? (fig ? `${fig.text}${fig.sub ? " " + fig.sub : ""} · ${title}` : title)

  let changes = [...r.times].sort()
  if (changes.length > MAX_CHANGES) {
    r.note(`more than ${MAX_CHANGES} moments in "when" from/until; only the first ${MAX_CHANGES} change the widget by themselves (push "widget changed" for the rest)`)
    changes = changes.slice(0, MAX_CHANGES)
  }
  const doc: WidgetDoc3 = clean({
    v: 3 as const, title, href: appPath(raw.href), label,
    theme: clean({ accent, surface, gradient }),
    layouts: filled,
    lock: { circular: circular as Node, rectangular: rectangular as Node, inline },
    changes: changes.length ? changes : undefined,
  })
  if (JSON.stringify(doc).length > MAX_BYTES) { r.note(`the widget is over ${MAX_BYTES / 1024} KB after normalizing; simplify it (fewer sizes or smaller drawings)`); return null }
  // Older apps draw a v1 summary: the small size's big number, its label, the first rows.
  const rows = firstRows(filled.medium)
  const summary: WidgetSummary | null = fig || rows.length
    ? clean({ value: fig?.text.slice(0, 12), label: (fig?.sub ?? label ?? "").slice(0, 40) || undefined, lines: rows.length ? rows.slice(0, 3).map((x) => x.slice(0, 80)) : undefined }) as WidgetSummary
    : null
  return { doc, summary, problems: r.problems }
}

function textOf(n: Node): string | undefined {
  if (typeof n.text === "string") return n.text
  if (Array.isArray(n.runs)) return (n.runs as { text: string }[]).map((x) => x.text).join("").trim()
  return undefined
}
/** The first big number (display/big text) and the text that follows it. */
function firstFigure(root: Node): { text: string; sub?: string } | null {
  const seq: Node[] = []
  walk(root, (n) => { if (n.type === "text") seq.push(n) })
  const i = seq.findIndex((n) => n.role === "display" || n.role === "big")
  if (i < 0) return null
  const t = textOf(seq[i]!)
  if (!t) return null
  const next = seq[i + 1]
  return { text: t, ...(next && (next.role === "sub" || next.role === "caption") && textOf(next) ? { sub: textOf(next)! } : {}) }
}
function firstGauge(root: Node): Node | null {
  let g: Node | null = null
  walk(root, (n) => { if (!g && n.type === "gauge") g = { ...n, size: 68, stroke: 5 } as Node })
  return g
}
function allTexts(root: Node): string[] {
  const out: string[] = []
  walk(root, (n) => { if (n.type === "text" && typeof n.text === "string") out.push(n.text) })
  return out
}
function firstRows(root: Node): string[] {
  let rows: string[] = []
  walk(root, (n) => { if (!rows.length && n.type === "list") rows = (n.rows as { title: string }[]).map((r) => r.title) })
  return rows
}

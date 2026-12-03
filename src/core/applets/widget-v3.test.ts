import { afterEach, expect, test } from "bun:test"
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "fs"
import { tmpdir } from "os"
import { join } from "path"
import { openDb, runMigrations } from "../storage/db"
import { MIGRATIONS } from "../storage/migrations"
import { AppletService, appletPayload } from "./service"
import { V3_CLASSES, paint, parseWidget3 } from "./widget-v3"
import { normalizePath, parseTransform, svgToDraw } from "./widget-svg"

const example = (k: string) => JSON.parse(readFileSync(join(import.meta.dir, "widget-v3-examples", `${k}.json`), "utf8"))

test("the four examples parse clean, every size and Lock Screen slot filled", () => {
  for (const k of ["issues", "growth", "jobs", "ride"]) {
    const ex = example(k)
    const p = parseWidget3(ex, { title: ex.title, actions: ["start-testing"] })!
    expect(p.problems).toEqual([])
    for (const c of V3_CLASSES) expect(p.doc.layouts[c]?.type).toBeTruthy()
    expect(p.doc.lock.circular.type).toBeTruthy()
    expect(p.doc.lock.rectangular.type).toBeTruthy()
    expect(typeof p.doc.lock.inline).toBe("string")
    expect(JSON.stringify(p.doc)).not.toContain('"type":"svg"')
  }
})

test("the fixtures the phone renderers test against are what the broker makes today", () => {
  // apps/shared/src/commonTest/resources/widgets-v3/*.json must be regenerated when normalization changes.
  for (const k of ["issues", "growth", "jobs", "ride", "calendar"]) {
    const ex = example(k)
    const p = parseWidget3(ex, { title: ex.title, actions: ["start-testing"] })!
    const fixture = JSON.parse(readFileSync(join(import.meta.dir, "../../../apps/shared/src/commonTest/resources/widgets-v3", `${k}.json`), "utf8"))
    expect(p.doc).toEqual(fixture)
  }
})

test("missing sizes borrow from the nearest one; body fills everything", () => {
  const small = { type: "text", text: "S", role: "display" }, large = { type: "text", text: "L" }
  const p = parseWidget3({ v: 3, layouts: { small, large } }, { title: "T" })!
  expect(p.doc.layouts.medium).toEqual(small)
  expect(p.doc.layouts.slim).toEqual(small)
  expect(p.doc.layouts.tall).toEqual(large)
  expect(p.doc.layouts.xlarge).toEqual(large)
  const b = parseWidget3({ v: 3, body: { type: "col", children: ["hi"] } }, { title: "T" })!
  for (const c of V3_CLASSES) expect(b.doc.layouts[c]).toEqual({ type: "col", children: [{ type: "text", text: "hi" }] })
  expect(parseWidget3({ v: 3 }, { title: "T" })).toBeNull()
  expect(parseWidget3({ v: 2, layouts: {} }, { title: "T" })).toBeNull()
})

test("buttons may only run declared actions; bad colours and unknown types are reported, not fatal", () => {
  const p = parseWidget3({ v: 3, theme: { accent: "blue" }, body: { type: "col", children: [
    { type: "button", title: "Go", action: "nope" },
    { type: "button", title: "Ok", action: "ok", args: { id: 3, deep: { x: 1 } } },
    { type: "chip", text: "x", color: "rebeccapurple" },
    { type: "wobble" },
  ] } }, { title: "T", actions: ["ok"] })!
  expect(p.doc.theme.accent).toBe("#5b6ee1")
  const kids = p.doc.layouts.small.children as Record<string, unknown>[]
  expect(kids.map((k) => k.type)).toEqual(["button", "chip"])
  expect(kids[0]).toEqual({ type: "button", title: "Ok", action: "ok", args: { id: 3 } })
  expect(kids[1]).toEqual({ type: "chip", text: "x" })
  expect(p.problems.join("\n")).toContain(`action "nope" isn't in applet.json`)
  expect(p.problems.join("\n")).toContain(`unknown node type "wobble"`)
  expect(p.problems.join("\n")).toContain(`isn't a colour`)
  expect(p.problems.join("\n")).toContain(`theme.accent must be #rrggbb`)
})

test("paint keeps roles and hex, with an alpha", () => {
  expect(paint("accent/0.14")).toBe("accent/0.14")
  expect(paint("#FFAA00")).toBe("#ffaa00")
  expect(paint("#ffaa00/2")).toBe("#ffaa00/1")
  expect(paint("base")).toBeUndefined()
  expect(paint("red")).toBeUndefined()
})

test("paths come out as absolute M/L/C/Z only", () => {
  expect(normalizePath("m10 10 h5 v5 l-5 0 z").d).toBe("M10 10 L15 10 L15 15 L10 15 Z")
  expect(normalizePath("M0 0 Q 10 10 20 0").d).toBe("M0 0 C6.667 6.667 13.333 6.667 20 0")
  const arc = normalizePath("M0 10 A10 10 0 0 1 20 10").d
  expect(arc).toMatch(/^M0 10( C[-\d. ]+)+$/)
  expect(arc.split("C").length - 1).toBe(2) // a half circle: two quarter arcs
  expect(arc.endsWith("20 10")).toBe(true)
  expect(normalizePath("M0 0 L5 5 S 10 10 15 15").d).toBe("M0 0 L5 5 C5 5 10 10 15 15")
  expect(normalizePath("garbage").d).toBe("")
})

test("transforms become one matrix", () => {
  expect(parseTransform("translate(10 20)")).toEqual([1, 0, 0, 1, 10, 20])
  expect(parseTransform("translate(10,20) scale(2)")).toEqual([2, 0, 0, 2, 10, 20])
  expect(parseTransform("rotate(90 10 10)")).toEqual([0, 1, -1, 0, 20, 0])
  expect(parseTransform("nonsense")).toBeUndefined()
})

test("SVG becomes draw ops: shapes, inherited paint, gradients in user space, unsupported parts reported", () => {
  const d = svgToDraw(`<svg viewBox="0 0 100 50"><defs>
    <linearGradient id="g"><stop offset="0" stop-color="#ff0000"/><stop offset="100%" stop-color="#0000ff" stop-opacity=".5"/></linearGradient>
    <filter id="f"/></defs>
    <g fill="#00ff00" transform="translate(5 0)"><rect x="10" y="10" width="20" height="10"/><circle cx="50" cy="25" r="5" style="fill:url(#g)"/></g>
    <ellipse cx="80" cy="25" rx="10" ry="5" fill="none" stroke="rgb(255,0,0)" stroke-width="2"/>
    <polygon points="0,0 10,0 5,8"/><image href="x.png"/></svg>`)
  expect(d.view).toEqual([100, 50])
  const g = d.ops[0] as { group: Record<string, unknown>[]; matrix: number[] }
  expect(g.matrix).toEqual([1, 0, 0, 1, 5, 0])
  expect(g.group[0]).toEqual({ rect: [10, 10, 20, 10], fill: "#00ff00" })
  // objectBoundingBox gradient → the circle's own box (45..55).
  expect(g.group[1]).toEqual({ circle: [50, 25, 5], fill: { linear: [45, 20, 55, 20], stops: [[0, "#ff0000"], [1, "#0000ff/0.5"]] } })
  const e = d.ops[1] as Record<string, unknown>
  expect(e.fill).toBe("none"); expect(e.stroke).toBe("#ff0000"); expect(e.w).toBe(2)
  expect(String(e.path)).toMatch(/^M70 25 C/)
  expect(d.ops[2]).toEqual({ path: "M0 0 L10 0 L5 8 Z", fill: "#000000" })
  expect(d.problems[0]).toContain("<image>")
})

test("a draw needs a label; svg nodes are converted; big drawings are refused", () => {
  const p = parseWidget3({ v: 3, body: { type: "svg", svg: `<svg viewBox="0 0 10 10"><path d="M0 0L10 10"/></svg>` } }, { title: "T" })!
  expect(p.doc.layouts.small.type).toBe("draw")
  expect(p.problems.join()).toContain(`needs a "label"`)
  const many = "M0 0 " + Array.from({ length: 2100 }, (_, i) => `L${i} ${i}`).join(" ")
  const q = parseWidget3({ v: 3, body: { type: "col", children: [{ type: "draw", view: [10, 10], label: "x", ops: [{ path: many }] }, "ok"] } }, { title: "T" })!
  expect((q.doc.layouts.small.children as unknown[]).length).toBe(1)
  expect(q.problems.join()).toContain("2,000 path commands")
})

test("older apps get a summary from the v3 widget: its big number, its label and the first rows", () => {
  const ex = example("issues")
  const p = parseWidget3(ex, { title: "Issues", actions: ["start-testing"] })!
  expect(p.summary).toEqual({ value: "15", label: "need you", lines: [
    "Session work tracking: background tasks and schedules",
    "Channels app: Agent side (chat cards, drafts, requests)",
    "Channels: drafts, stranger requests and notifications",
  ] })
})

// ---------- the service: v3 answers reach the apps as widgetDoc3, with a derived v2 for older apps ----------
const cleanups: (() => void)[] = []
afterEach(() => { while (cleanups.length) cleanups.pop()!() })

test("an applet answering v3 gives the apps widgetDoc3 plus a v2 widget and summary", async () => {
  const root = mkdtempSync(join(tmpdir(), "applets-v3-"))
  const db = openDb(":memory:")
  runMigrations(db, MIGRATIONS)
  const appletsDir = join(root, "applets")
  const svc = new AppletService({ db, appletsDir, stateDir: join(root, "state"), backupsDir: join(root, "backups") })
  cleanups.push(() => { svc.shutdown(); rmSync(root, { recursive: true, force: true }) })
  const dir = join(appletsDir, "issues")
  mkdirSync(join(dir, "public"), { recursive: true })
  writeFileSync(join(dir, "applet.json"), JSON.stringify({ title: "Issues", widget: { data: "/widget.json", accent: "#5b6ee1", actions: { "start-testing": { path: "/t/{id}" } } } }))
  writeFileSync(join(dir, "public/widget.json"), JSON.stringify(example("issues")))
  await svc.scan()
  await svc.refreshWidgets()
  const v = svc.get("issues")!
  const w = svc.widget(v.row.id)!
  expect(w.problems).toEqual([])
  expect(w.doc3?.v).toBe(3)
  expect(w.doc.v).toBe(2)
  expect(w.summary?.value).toBe("15")
  const payload = appletPayload(v, [], null, svc.widgetSummary(v.row.id), w)
  expect(payload.widgetDoc3).toEqual(w.doc3!)
  expect(payload.widgetDoc).toEqual(w.doc)

  // Same answer: nothing moved. A v2 answer afterwards drops widgetDoc3.
  expect((await svc.refreshWidget("issues")).ok).toBe(true)
  writeFileSync(join(dir, "public/widget.json"), JSON.stringify({ value: 3, label: "open" }))
  await svc.refreshWidget("issues")
  expect(svc.widget(v.row.id)!.doc3).toBeUndefined()

  const c = await svc.checkWidget("issues")
  expect(c.ok && c.doc3).toBeNull()
})

// ---------- the reference renderer (supermux applet widget show) agrees with the phones ----------
test("chart highlight: 0 lights the FIRST bar only, as on iPhone and Android", () => {
  const src = readFileSync(join(import.meta.dir, "widget-v3-render.js.tmpl"), "utf8")
  const window: { W3?: { barLit: (n: object, i: number, len: number) => boolean } } = {}
  new Function("window", src)(window)
  const lit = (h: unknown) => [0, 1, 2].map((i) => window.W3!.barLit(h === undefined ? {} : { highlight: h }, i, 3))
  expect(lit(0)).toEqual([true, false, false])
  expect(lit(2)).toEqual([false, false, true])
  expect(lit("last")).toEqual([false, false, true])
  expect(lit(undefined)).toEqual([true, true, true])
})

// ---------- time: "when" {from, until} ----------
test("when from/until: normalized to UTC, collected as the widget's change moments, bad times reported", () => {
  const p = parseWidget3({ v: 3, body: { type: "col", children: [
    { type: "text", text: "Now: Standup", when: { until: "2026-12-03T10:30:00+03:00" } },
    { type: "text", text: "Next: Review", when: { from: "2026-12-03T10:30:00+03:00", until: "2026-12-03T11:00:00+03:00", minW: 300 } },
    { type: "text", text: "Never", when: { from: "2026-12-03T12:00:00Z", until: "2026-12-03T11:00:00Z" } },
    { type: "text", text: "Odd", when: { from: "tomorrow-ish" } },
  ] } }, { title: "Cal" })!
  const kids = p.doc.layouts.small.children as Record<string, unknown>[]
  expect(kids[0]!.when).toEqual({ until: "2026-12-03T07:30:00.000Z" })
  expect(kids[1]!.when).toEqual({ minW: 300, from: "2026-12-03T07:30:00.000Z", until: "2026-12-03T08:00:00.000Z" })
  expect(kids[3]!.when).toBeUndefined()
  expect(p.doc.changes).toEqual(["2026-12-03T07:30:00.000Z", "2026-12-03T08:00:00.000Z", "2026-12-03T11:00:00.000Z", "2026-12-03T12:00:00.000Z"])
  expect(p.problems.join("\n")).toContain(`"from" must be before "until"`)
  expect(p.problems.join("\n")).toContain(`"tomorrow-ish" isn't a time`)
  // No time conditions: no changes field.
  expect(parseWidget3({ v: 3, body: "hi" }, { title: "T" })!.doc.changes).toBeUndefined()
})

test("when from/until: at most 48 change moments, the earliest kept", () => {
  const base = Date.parse("2026-12-03T00:00:00Z")
  const kids = Array.from({ length: 60 }, (_, i) => ({ type: "text", text: `slot ${i}`, when: { from: new Date(base + i * 600_000).toISOString() } }))
  const p = parseWidget3({ v: 3, body: { type: "col", children: [{ type: "col", children: kids.slice(0, 30) }, { type: "col", children: kids.slice(30) }] } }, { title: "T" })!
  expect(p.doc.changes!.length).toBe(48)
  expect(p.doc.changes![0]).toBe("2026-12-03T00:00:00.000Z")
  expect(p.problems.join()).toContain("more than 48 moments")
})

test("the reference renderer shows a node from 'from' up to, not at, 'until'", () => {
  const src = readFileSync(join(import.meta.dir, "widget-v3-render.js.tmpl"), "utf8")
  const window: { W3?: { whenOk: (w: object, ctx: object) => boolean } } = {}
  new Function("window", src)(window)
  const w = { from: "2026-12-03T07:30:00.000Z", until: "2026-12-03T08:00:00.000Z" }
  const at = (iso: string) => window.W3!.whenOk(w, { w: 100, h: 100, now: Date.parse(iso) })
  expect(at("2026-12-03T07:29:59Z")).toBe(false)
  expect(at("2026-12-03T07:30:00Z")).toBe(true)
  expect(at("2026-12-03T07:59:59Z")).toBe(true)
  expect(at("2026-12-03T08:00:00Z")).toBe(false)
})

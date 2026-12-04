/**
 * #191: the page script behind `supermux browser read/click/type…` (apps/ui/.../files/browser-agent/agent.js), run in a
 * real Chromium. The engines run the same file in an isolated world; here it runs in the page, which is enough to check
 * the outline, the refs and the in-page halves of each action. Skips when no browser can start.
 */
import { afterAll, beforeAll, expect, test } from "bun:test"
import { existsSync, readFileSync } from "node:fs"
import { join } from "node:path"

// Run inside the page by Playwright: the DOM's names, which this (Node) program never uses itself.
declare const window: any, document: any, PointerEvent: any

const SCRIPT = readFileSync(join(import.meta.dir, "../apps/ui/src/commonMain/composeResources/files/browser-agent/agent.js"), "utf8")
const PAGE = `<!doctype html><html><head><title>Bazaar</title><style>.card{cursor:pointer}#cover{position:fixed;inset:auto 0 0 0;height:60px;background:#000}</style></head><body>
<header><a href="#home">bazaar.</a><input type="search" placeholder="Search Bazaar" id="q"><a href="#cart">Cart</a></header>
<main><h1>Results</h1><p>4 results for puzzles</p>
<div class="card" onclick="document.title='opened'"><b>Galata at Dusk</b> ₺349</div>
<label for="wrap">Gift wrap</label><select id="wrap"><option>No gift wrap</option><option value="yes">Yes, gift wrap (+₺40)</option></select>
<form onsubmit="event.preventDefault();document.title='sent:'+this.q2.value"><input name="q2" aria-label="Coupon"><button>Apply</button></form>
<input type="password" id="pw" value="secret"><label><input type="checkbox" checked> Keep me signed in</label>
<button hidden>Hidden</button><div style="display:none"><button>Nope</button></div>
<button id="low" style="margin-top:2000px">Far down</button></main>
<div id="cover" hidden></div></body></html>`

let browser: any, page: any
beforeAll(async () => {
  try {
    const { chromium } = await import("playwright")
    const bin = process.env.MUX_TEST_BROWSER_BIN || ["/usr/bin/google-chrome", "/usr/bin/chromium"].find(existsSync)
    browser = await chromium.launch({ headless: true, args: ["--no-sandbox", "--disable-dev-shm-usage"], ...(bin ? { executablePath: bin } : {}) })
    page = await browser.newPage({ viewport: { width: 800, height: 600 } })
  } catch { browser = undefined }
}, 60_000)
afterAll(async () => { await browser?.close() })

// A real navigation: a fresh window each time, as every page load is (setContent keeps the window and drops its listeners).
async function load() { await page.goto("data:text/html;charset=utf-8," + encodeURIComponent(PAGE)); await page.evaluate(SCRIPT) }
const A = (fn: string, ...args: unknown[]) => page.evaluate(({ fn, args }: any) => (window as any).__smAgent[fn](...args), { fn, args })
const run = (name: string, fn: () => Promise<void>) => test(name, async () => { if (!browser) { console.log("skip: no browser"); return } await fn() }, 30_000)

run("read: roles, names, states and refs; hidden things left out; secrets masked", async () => {
  await load()
  const r = await A("read", {})
  expect(r.title).toBe("Bazaar")
  const t: string = r.text
  expect(t).toContain('- banner')
  expect(t).toMatch(/link "bazaar\." \[e\d+\]/)
  expect(t).toMatch(/searchbox "Search Bazaar" \[e\d+\]/)
  expect(t).toMatch(/heading "Results" level=1 \[e\d+\]/)
  expect(t).toMatch(/generic "Galata at Dusk ₺349" \[e\d+\]/)
  expect(t).toMatch(/combobox "Gift wrap" value="No gift wrap" \[e\d+\]/)
  expect(t).toContain('option "Yes, gift wrap (+₺40)"')
  expect(t).toMatch(/textbox "Coupon" \[e\d+\]/)
  expect(t).toMatch(/textbox value="••••" \[e\d+\]/)
  expect(t).not.toContain("secret")
  expect(t).toMatch(/checkbox "Keep me signed in" checked \[e\d+\]/)
  expect(t).toMatch(/button "Far down" \[e\d+\] \(offscreen\)/)
  expect(t).not.toContain("Hidden")
  expect(t).not.toContain("Nope")
  expect(t).toContain('text: "4 results for puzzles"')
  expect(t).not.toContain('text: "Gift wrap"')
  expect(t).not.toContain('text: "Keep me signed in"')
  // the same element keeps its ref on a second read
  const again = await A("read", {})
  expect(again.text).toBe(t)
  expect((await A("read", { limit: 3 })).text).toContain("more lines")
})

function refOf(text: string, re: RegExp): string { const m = text.match(re); if (!m) throw new Error(`no ${re} in\n${text}`); return m[1]! }

run("act: type + Enter submits, select picks by label, click runs the page's handler; stale and covered refs are refused", async () => {
  await load()
  const r = await A("read", {})
  const coupon = refOf(r.text, /textbox "Coupon" \[(e\d+)\]/)
  expect(await A("act", r.doc, coupon, "type", { text: "WINTER10" })).toMatchObject({ ok: true, summary: 'typed "WINTER10" into textbox "Coupon" (' + coupon + ")" })
  await A("act", r.doc, coupon, "focus", {})
  await A("act", r.doc, null, "press", { key: "Enter" })
  expect(await page.title()).toBe("sent:WINTER10")
  const wrap = refOf(r.text, /combobox "Gift wrap".*\[(e\d+)\]/)
  expect(await A("act", r.doc, wrap, "select", { values: ["Yes, gift wrap (+₺40)"] })).toMatchObject({ ok: true })
  expect(await page.$eval("#wrap", (e: any) => e.value)).toBe("yes")
  expect(await A("act", r.doc, wrap, "select", { values: ["Maybe"] })).toMatchObject({ code: "failed" })
  const card = refOf(r.text, /generic "Galata at Dusk ₺349" \[(e\d+)\]/)
  const tg = await A("target", r.doc, card)
  expect(tg).toMatchObject({ ok: true, el: 'generic "Galata at Dusk ₺349"' })
  expect(tg.fx).toBeGreaterThan(0); expect(tg.fx).toBeLessThan(1)
  await A("act", r.doc, card, "click", {})
  expect(await page.title()).toBe("opened")
  // far down: target scrolls it into view
  const low = refOf(r.text, /button "Far down" \[(e\d+)\]/)
  const lt = await A("target", r.doc, low)
  expect(lt.fy).toBeGreaterThan(0); expect(lt.fy).toBeLessThan(1)
  // covered
  await page.evaluate(() => { const c = document.getElementById("cover")!; c.hidden = false; c.style.height = "100vh" })
  expect(await A("target", r.doc, low)).toMatchObject({ code: "failed", error: expect.stringContaining("is covered by") })
  // another document: every old ref is stale
  expect(await A("target", "olddoc", low)).toMatchObject({ code: "stale_ref" })
  await page.evaluate(() => document.getElementById("low")!.remove())
  expect(await A("target", r.doc, low)).toMatchObject({ code: "stale_ref" })
})

run("typeActive types into the focused field, and says nothing has focus when nothing that takes text does", async () => {
  await load()
  expect(await A("act", null, null, "typeActive", { text: "x" })).toMatchObject({ code: "stale_ref" })
  await page.focus("#q")
  expect(await A("act", null, null, "typeActive", { text: "Galata" })).toMatchObject({ ok: true, summary: 'typed "Galata" into searchbox "Search Bazaar"' })
  expect(await page.$eval("#q", (e: any) => e.value)).toBe("Galata")
  expect(await A("act", "olddoc", "e1", "type", { text: "x" })).toMatchObject({ code: "stale_ref", hint: expect.stringContaining("now at ") })
})

run("check: text, gone, url globs; the api can't be replaced by the page", async () => {
  await load()
  expect(await A("check", { text: "4 results" })).toBe(true)
  expect(await A("check", { gone: "4 results" })).toBe(false)
  expect(await A("check", { url: "data:**" })).toBe(true)
  expect(await A("check", { url: "https://*/cart" })).toBe(false)
  expect(await page.evaluate(() => { try { (window as any).__smAgent = 1 } catch { /* strict */ } return typeof (window as any).__smAgent })).toBe("object")
})

run("touched: the person's real input counts, the host's announced input and scripted events don't", async () => {
  await load()
  expect(await A("touched")).toBe(false)
  await page.mouse.click(10, 10)
  expect(await A("touched")).toBe(true)
  expect(await A("touched")).toBe(false)
  await A("expect", 2000)
  await page.mouse.click(10, 10)
  expect(await A("touched")).toBe(false)
  await page.evaluate(() => document.body.dispatchEvent(new PointerEvent("pointerdown", { bubbles: true })))
  expect(await A("touched")).toBe(false)
})

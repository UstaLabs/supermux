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
const PAGE = `<!doctype html><html><head><title>Bazaar</title><style>.card{cursor:pointer;position:relative}#cover{position:fixed;inset:auto 0 0 0;height:60px;background:#000}</style></head><body>
<header><a href="#home">bazaar.</a><input type="search" placeholder="Search Bazaar" id="q"><a href="#cart">Cart</a></header>
<main><h1>Results</h1><h3><a href="/news/ferry">Ferries back on the Bosphorus</a></h3><img alt="A ferry at dusk" src="data:,"><p>4 results for puzzles</p>
<div class="card" onclick="document.title='opened'"><b>Galata at Dusk</b> ₺349</div>
<div class="card"><a href="/p/overlay-1" style="position:absolute;inset:0"></a><b>Bambu terlik</b> ₺149</div>
<div class="card"><a href="https://shop.example/p/blank-9" target="_blank" title="Pelus terlik"><span>4</span></a><span>Pelus terlik ₺99</span></div>
<div class="card" id="pcard"><a href="/p/terlik-344"><img alt="Gezer terlik"></a><span>Gezer terlik · 4.5 · 344</span><span>₺199</span></div>
<label for="wrap">Gift wrap</label><select id="wrap"><option>No gift wrap</option><option value="yes">Yes, gift wrap (+₺40)</option></select>
<form onsubmit="event.preventDefault();document.title='sent:'+this.q2.value"><input name="q2" aria-label="Coupon"><button>Apply</button></form>
<input type="password" id="pw" value="secret"><label><input type="checkbox" checked> Keep me signed in</label>
<button hidden>Hidden</button><div style="display:none"><button>Nope</button></div>
<div role="dialog" aria-label="New product"><button id="pick" onclick="document.getElementById('imgs').click()">Upload images</button><input type="file" id="imgs" multiple accept="image/*" style="display:none"><input type="file" id="one" aria-label="Logo"></div>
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
  expect(t).toMatch(/link "bazaar\." href="[^"]*" \[e\d+\]/)
  expect(t).toMatch(/searchbox "Search Bazaar" \[e\d+\]/)
  expect(t).toMatch(/heading "Results" level=1 \[e\d+\]/)
  expect(t).toMatch(/generic "Galata at Dusk ₺349" \[e\d+\]/)
  expect(t).toMatch(/combobox "Gift wrap" value="No gift wrap" \[e\d+\]/)
  expect(t).toContain('option "Yes, gift wrap (+₺40)"')
  expect(t).toMatch(/textbox "Coupon" \[e\d+\]/)
  expect(t).toMatch(/textbox value="••••" \[e\d+\]/)
  expect(t).not.toContain("secret")
  expect(t).toMatch(/checkbox "Keep me signed in" checked \[e\d+\]/)
  expect(t).toMatch(/button "Far down" \[e\d+\]/)
  expect(t).not.toContain("(offscreen)")
  expect(t).not.toContain("Hidden")
  expect(t).not.toContain("Nope")
  expect(t).toContain('text: "4 results for puzzles"')
  // a heading's link has its ref; pictures stay out
  expect(t).toMatch(/link "Ferries back on the Bosphorus" href="\/news\/ferry" \[e\d+\]/)
  expect(t).not.toContain('heading "Ferries')
  expect(t).not.toContain('img "A ferry at dusk"')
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

run("a product card with its link inside: the link is read with its href, and a click on the card goes to the link", async () => {
  await load()
  const t: string = (await A("read", {})).text
  expect(t).toMatch(/link "Gezer terlik" href="\/p\/terlik-344" \[e\d+\]/)
  expect(t).not.toMatch(/generic "Gezer terlik · 4\.5/)
  // a link whose words are a stray "4" but whose title names it
  expect(t).toMatch(/link "Pelus terlik" href="https:\/\/shop\.example\/p\/blank-9" \[e\d+\]/)
  // an empty link laid over its card takes the card's words as its name
  expect(t).toMatch(/link "Bambu terlik ₺149" href="\/p\/overlay-1" \[e\d+\]/)
  // a box with nothing to use inside is still one element
  expect(t).toMatch(/generic "Galata at Dusk ₺349" \[e\d+\]/)
  // a card a page made clickable as a whole, holding a link: a click on it lands on the link
  await page.evaluate(() => { const c = document.getElementById("pcard")!; (c as any).tabIndex = 0; c.querySelector("a")!.addEventListener("click", (e: any) => { e.preventDefault(); document.title = "link" }) })
  const r = await A("read", {})
  const box = r.text.match(/link "Gezer terlik" href="[^"]+" \[(e\d+)\]/)![1]
  expect(await A("act", r.doc, box, "click", {})).toMatchObject({ ok: true })
  expect(await page.title()).toBe("link")
  // a new-window link: target() says so, and a click follows it in this tab
  const blankRef = r.text.match(/link "Pelus terlik" href="[^"]+" \[(e\d+)\]/)![1]
  expect(await A("target", r.doc, blankRef)).toMatchObject({ ok: true, blank: true })
  const nav = page.waitForRequest((q: any) => q.url().startsWith("https://shop.example/p/blank-9"), { timeout: 5000 }).catch(() => null)
  expect(await A("act", r.doc, blankRef, "click", {})).toMatchObject({ ok: true, summary: expect.stringContaining("opens a new window") })
  expect(await nav).not.toBeNull()
})

run("upload: a button's hidden file input gets the files, the page reads their bytes; one-file inputs refuse two", async () => {
  await load()
  await page.evaluate(() => {
    (window as any).got = []
    document.getElementById("imgs")!.addEventListener("change", async (e: any) => {
      for (const f of e.target.files) (window as any).got.push(f.name + ":" + f.type + ":" + (await f.text()))
    })
  })
  const r = await A("read", {})
  const pick = refOf(r.text, /button "Upload images" \[(e\d+)\]/)
  const b64 = (t: string) => Buffer.from(t).toString("base64")
  await A("stage", -1, "", true)
  await A("stage", 0, b64("first"), false)
  const two = b64("second")
  await A("stage", 1, two.slice(0, 3), false)
  await A("stage", 1, two.slice(3), false) // one base64 string, sent in two chunks
  const files = [{ name: "a.png", mime: "image/png" }, { name: "b.png", mime: "image/png" }]
  expect(await A("act", r.doc, pick, "upload", { files })).toMatchObject({ ok: true, count: 2 })
  await page.waitForFunction(() => (window as any).got.length === 2)
  expect(await page.evaluate(() => (window as any).got)).toEqual(["a.png:image/png:first", "b.png:image/png:second"])
  // the one-file input (the nearest to its own label) refuses two
  const logo = await page.evaluate(() => { const b = document.createElement("label"); b.textContent = "Logo"; b.htmlFor = "one"; document.getElementById("one")!.before(b); return true })
  void logo
  const r2 = await A("read", {})
  const oneRef = refOf(r2.text, /button "Logo" \[(e\d+)\]/)
  {
    await A("stage", -1, "", true); await A("stage", 0, "eA==", false); await A("stage", 1, "eQ==", false)
    expect(await A("act", r2.doc, oneRef, "upload", { files: [{ name: "x", mime: "" }, { name: "y", mime: "" }] })).toMatchObject({ code: "usage" })
  }
})

run("upload: no file input that goes with the ref is an error that says so", async () => {
  await load()
  const r = await A("read", {})
  const apply = refOf(r.text, /button "Apply" \[(e\d+)\]/)
  await A("stage", -1, "", true); await A("stage", 0, "eA==", false)
  expect(await A("act", r.doc, apply, "upload", { files: [{ name: "x.txt", mime: "text/plain" }] })).toMatchObject({ code: "failed", error: expect.stringContaining("no file input") })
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

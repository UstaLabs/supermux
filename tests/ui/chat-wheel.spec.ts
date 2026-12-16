/**
 * #198 (GitHub #93): the mouse wheel scrolls the chat wherever the pointer is over it.
 *
 *   1. over the empty margins beside the centred reading column (a 2000 px wide window);
 *   2. over a tall HTML card (show_html, an iframe) that fills the view and has nothing to scroll itself.
 *
 * Run: scripts/test-broker.sh bun tests/ui/chat-wheel.spec.ts
 */
import { mkdirSync, mkdtempSync } from "fs"
import { tmpdir } from "os"
import { join } from "path"
import type { Page } from "playwright"
import { FsHtmlPageStore } from "../../src/core/show-html/service"
import { launchBrowser, uiFixture, freshPairLink, injectServerFrame } from "./fixture-env"
import { byTag, byTagPrefix, openSeededSession, tap } from "./compose-dom"

const TALL_CARD = `<div style="font:16px system-ui;color:var(--sm-fg)"><h2>Tall card</h2>
<div style="height:1600px;background:linear-gradient(var(--sm-muted),var(--sm-card));border:1px solid var(--sm-border)">a tall block</div>
<p>end of card</p></div>`

/** A show_html card in the seeded session: the page in the broker's store, its message as the broker would send it. */
async function showCard(page: Page, sessionId: string, html: string, height: number): Promise<void> {
  const stateDir = process.env.MUX_STATE_DIR
  if (!stateDir) throw new Error("MUX_STATE_DIR is required")
  const id = new FsHtmlPageStore(join(stateDir, "html")).put(html)
  await injectServerFrame(page, {
    type: "message_append",
    session: sessionId,
    entry: {
      id: `out:web:wheel:${id.slice(0, 8)}`, ts: new Date().toISOString(), direction: "outbound", channel: "web",
      chat_id: "web:wheel", op: "reply", text: "", card: { id, title: "Tall", height, desktop_height: height },
    },
  })
}

export async function main(): Promise<void> {
  if (process.env.MUX_RUN_UI_SMOKE !== "1") {
    console.log("skipping chat wheel; run through scripts/test-broker.sh")
    return
  }
  const shots = process.env.MUX_SMOKE_SHOTS ?? mkdtempSync(join(tmpdir(), "chat-wheel-"))
  mkdirSync(shots, { recursive: true })
  console.log(`chat wheel: screenshots in ${shots}`)
  const fixture = uiFixture()
  const browser = await launchBrowser()
  try {
    const context = await browser.newContext({ viewport: { width: 2000, height: 900 } })
    const page = await context.newPage()
    page.on("crash", () => console.log("chat wheel: the page CRASHED"))
    await page.goto((await freshPairLink(fixture)).url, { waitUntil: "domcontentloaded" })
    await openSeededSession(page, fixture.sessionId)

    // Enough transcript to scroll: one long message (echoed back by the fixture agent).
    await tap(byTag(page, "composer-input"))
    await page.keyboard.type("wheel test", { delay: 5 })
    for (let i = 0; i < 40; i++) {
      await page.keyboard.press("Shift+Enter")
      await page.keyboard.type(`line ${i}`, { delay: 1 })
    }
    await tap(byTag(page, "composer-send"))
    // The fixture agent's echo first, so the card is the last row.
    await byTagPrefix(page, "chat-message:outbound:").first().waitFor({ state: "attached", timeout: 30_000 })
    await page.waitForTimeout(1_000)
    // Control: over the text in the column the wheel scrolls the chat (the screen changes).
    const textBefore = await page.screenshot({ clip: { x: 700, y: 100, width: 900, height: 600 } })
    await page.mouse.move(1000, 400)
    for (let i = 0; i < 6; i++) { await page.mouse.wheel(0, -300); await page.waitForTimeout(60) }
    await page.waitForTimeout(800)
    const textAfter = await page.screenshot({ clip: { x: 700, y: 100, width: 900, height: 600 }, path: join(shots, "0-control-text-up.png") })
    if (textBefore.equals(textAfter)) throw new Error("control: a wheel over the chat's text did not scroll it")
    // Back to the end, where the card arrives.
    for (let i = 0; i < 10; i++) { await page.mouse.wheel(0, 600); await page.waitForTimeout(40) }
    await page.waitForTimeout(800)
    await showCard(page, fixture.sessionId, TALL_CARD, 1700)
    await page.waitForTimeout(4_000)
    await page.screenshot({ path: join(shots, "0-start.png") })

    // Where the card is on screen: what the chat's scroll moves.
    const card = page.locator("iframe").last()
    await card.waitFor({ state: "attached", timeout: 30_000 })
    const y = async () => (await card.boundingBox())?.y ?? NaN

    async function wheelAt(label: string, x: number, yy: number, dy: number): Promise<number> {
      const before = await y()
      await page.mouse.move(x, yy)
      for (let i = 0; i < 6; i++) { await page.mouse.wheel(0, dy); await page.waitForTimeout(60) }
      await page.waitForTimeout(800)
      const after = await y()
      await page.screenshot({ path: join(shots, `${label}.png`) })
      console.log(`chat wheel: ${label} card top ${before} -> ${after} (moved ${after - before})`)
      return after - before
    }
    const box = (await card.boundingBox())!
    const cx = box.x + box.width / 2
    const results = {
      // The card fills the view: a wheel over it, both ways.
      cardUp: await wheelAt("1-card-up", cx, 450, -300),
      cardDown: await wheelAt("2-card-down", cx, 450, 300),
      // The empty margin left of the reading column (the sidebar ends at ~326 px, the column starts at ~746 px).
      marginUp: await wheelAt("3-margin-up", 520, 450, -300),
      marginDown: await wheelAt("4-margin-down", 520, 450, 300),
      rightMarginUp: await wheelAt("5-right-margin-up", 1800, 450, -300),
    }
    console.log("chat wheel results", JSON.stringify(results))
    const dead = Object.entries(results).filter(([k, moved]) => (k.endsWith("Up") ? !(moved > 50) : !(moved < -50)))
    if (dead.length) throw new Error(`the wheel did not scroll the chat: ${dead.map(([k, v]) => `${k}=${v}`).join(", ")}`)
    console.log("chat wheel: ok")
  } finally {
    await browser.close()
  }
}

if (import.meta.main) {
  main().catch((error) => {
    console.error("CHAT WHEEL FAILED:", error instanceof Error ? error.stack ?? error.message : String(error))
    process.exit(1)
  })
}

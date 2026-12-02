/**
 * #183 Channels, the Agent side, in the real web client against a throwaway broker running Channels with the Loopback
 * connector (scripts/channels-agent-e2e.sh web seeds it: Miso's room, chatter, a mention that woke Miso, Miso's
 * ask-first draft). Desktop: the Agent's chat with its room cards → the name opens Agent details → the room view beside
 * the chat → the owner edits and sends the draft from the bar above the composer → the owner writes in the room.
 * Phone: the room as a page over the chat. Screenshots go to MUX_E2E_SHOTS.
 *
 * Run: scripts/channels-agent-e2e.sh web
 */
import { mkdirSync } from "node:fs"
import { join } from "node:path"
import type { Page } from "playwright"
import { launchBrowser, freshPairLink, type UiFixture } from "./fixture-env"
import { byTag, byTagPrefix, tap, typeInto, waitReady, waitForTextWithin } from "./compose-dom"

function fixtureFromEnv(): UiFixture & { roomId: string } {
  const baseUrl = process.env.MUX_TEST_BASE_URL ?? ""
  const url = new URL(baseUrl)
  if (url.hostname !== "127.0.0.1" || url.port === "9898") throw new Error(`refusing non-hermetic target: ${baseUrl}`)
  return {
    baseUrl,
    token: process.env.MUX_TEST_PAIR_TOKEN ?? "",
    deviceName: "channels-agent-e2e",
    sessionId: process.env.MUX_TEST_SESSION_ID ?? "",
    sessionName: "Miso",
    roomId: process.env.MUX_TEST_ROOM_ID ?? "",
  }
}

const shotsDir = process.env.MUX_E2E_SHOTS ?? join(process.cwd(), "channels-agent-e2e-shots")
mkdirSync(shotsDir, { recursive: true })
async function shot(page: Page, name: string): Promise<void> {
  await page.waitForTimeout(700) // the mirror and the canvas settle
  await page.screenshot({ path: join(shotsDir, `${name}.png`) })
  console.log(`  shot ${name}.png`)
}

async function api(f: UiFixture, method: string, path: string, body?: unknown): Promise<any> {
  const res = await fetch(`${f.baseUrl}${path}`, {
    method,
    headers: { authorization: `Bearer ${f.token}`, "content-type": "application/json", origin: f.baseUrl },
    body: body === undefined ? undefined : JSON.stringify(body),
  })
  return res.json()
}

async function until(what: string, check: () => Promise<boolean>, ms = 30_000): Promise<void> {
  const end = Date.now() + ms
  while (Date.now() < end) {
    if (await check()) return
    await new Promise((r) => setTimeout(r, 250))
  }
  throw new Error(`timed out: ${what}`)
}

async function openAgentChat(page: Page): Promise<void> {
  await waitReady(page)
  const row = byTagPrefix(page, "agent_row_").first()
  await row.waitFor({ state: "attached", timeout: 30_000 })
  await tap(row)
  await byTag(page, "view_chat").waitFor({ state: "attached", timeout: 30_000 })
}

let current: Page | null = null

/** On a failure: what was on screen, and which ids the accessibility mirror had. */
async function diagnose(): Promise<void> {
  const page = current
  if (!page) return
  await page.screenshot({ path: join(shotsDir, "FAILED.png") }).catch(() => {})
  const ids = await page.locator("[id]").evaluateAll((els) => els.map((e) => e.id)).catch(() => [] as string[])
  console.error(`mirror ids (${ids.length}): ${ids.filter((i) => !/^(cmp_|$)/.test(i)).slice(0, 200).join(" ")}`)
}

export async function main(): Promise<void> {
  // Like every UI spec: it needs the throwaway broker scripts/test-broker.sh starts (a plain `bun test` skips it).
  if (process.env.MUX_RUN_UI_SMOKE !== "1") {
    console.log("skipping Channels agent UI; run through scripts/test-broker.sh")
    return
  }
  const f = fixtureFromEnv()
  const browser = await launchBrowser()
  try {
    // ── Desktop ────────────────────────────────────────────────────────────────────────────────────────────────
    console.log("desktop")
    const desk = await browser.newContext({ viewport: { width: 1440, height: 900 } })
    const page = await desk.newPage()
    current = page
    page.on("pageerror", (e) => console.error(`[pageerror] ${e.message}`))
    await page.goto((await freshPairLink(f)).url, { waitUntil: "domcontentloaded" })
    await openAgentChat(page)

    // The Agent's chat: the woke card, the draft card with Send · Edit · Drop, the "1 draft" tag beside the name.
    await byTag(page, "room_card_origin").waitFor({ state: "attached", timeout: 30_000 })
    await byTag(page, "card_draft_send").waitFor({ state: "attached", timeout: 30_000 })
    await byTag(page, "chat_header_waiting").waitFor({ state: "attached", timeout: 30_000 })
    await shot(page, "web-1-agent-chat-desktop")

    // Agent details from the name (approach D).
    await tap(byTag(page, "chat_header_agent_name"))
    await byTag(page, `room_row_${f.roomId}`).waitFor({ state: "attached", timeout: 30_000 })
    await shot(page, "web-2-agent-details-desktop")

    // The room beside the chat, its draft above the composer.
    await tap(byTag(page, `room_row_${f.roomId}`))
    await byTag(page, "room_composer").waitFor({ state: "attached", timeout: 30_000 })
    await byTag(page, "composer_draft").waitFor({ state: "attached", timeout: 30_000 })
    await shot(page, "web-3-room-with-draft-desktop")

    // The owner edits Miso's draft and sends his version.
    await tap(byTag(page, "composer_draft_edit"))
    await typeInto(page, "composer_input", " And oranges.")
    await waitForTextWithin(byTag(page, "composer_input"), "And oranges.", 15_000)
    await tap(byTag(page, "composer_send"))
    await until("the edited draft went out", async () => {
      const r = await api(f, "POST", "/channels/debug/loopback", { account: process.env.MUX_TEST_ACCOUNT_ID })
      return (r.sent ?? []).some((s: any) => String(s.text).includes("And oranges."))
    })
    await byTag(page, "composer_draft").waitFor({ state: "detached", timeout: 30_000 })

    // The owner writes in the room as himself: context for Miso.
    await typeInto(page, "composer_input", "I'll bring dessert")
    await waitForTextWithin(byTag(page, "composer_input"), "dessert", 15_000)
    await tap(byTag(page, "composer_send"))
    await until("the owner's message went out", async () => {
      const r = await api(f, "POST", "/channels/debug/loopback", { account: process.env.MUX_TEST_ACCOUNT_ID })
      return (r.sent ?? []).some((s: any) => s.text === "I'll bring dessert")
    })
    await shot(page, "web-4-room-after-desktop")

    // Back in the chat: the draft card says it went out (live, from the frames).
    await tap(byTag(page, "channels_panel_back"))
    await shot(page, "web-5-agent-chat-after-desktop")
    await desk.close()

    // ── Phone ──────────────────────────────────────────────────────────────────────────────────────────────────
    console.log("phone")
    const phone = await browser.newContext({ viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true, deviceScaleFactor: 2 })
    const p2 = await phone.newPage()
    current = p2
    p2.on("pageerror", (e) => console.error(`[pageerror] ${e.message}`))
    await p2.goto((await freshPairLink(f, "channels-agent-e2e-phone")).url, { waitUntil: "domcontentloaded" })
    await openAgentChat(p2)
    await byTag(p2, "room_card_origin").waitFor({ state: "attached", timeout: 30_000 })
    await shot(p2, "web-6-agent-chat-phone")
    await tap(byTag(p2, "chat_header_agent_name"))
    await byTag(p2, `room_row_${f.roomId}`).waitFor({ state: "attached", timeout: 30_000 })
    await shot(p2, "web-7-agent-details-phone")
    await tap(byTag(p2, `room_row_${f.roomId}`))
    await byTag(p2, "room_composer").waitFor({ state: "attached", timeout: 30_000 })
    await shot(p2, "web-8-room-phone")
    await phone.close()
    console.log("CHANNELS AGENT WEB E2E PASSED")
  } catch (e) {
    await diagnose()
    throw e
  } finally {
    await browser.close()
  }
}

if (import.meta.main) {
  main().catch((e) => { console.error(e); process.exit(1) })
}

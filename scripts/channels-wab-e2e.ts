#!/usr/bin/env bun
/**
 * #185 — WhatsApp Business end to end on a THROWAWAY broker (never the live one):
 * a fake Graph server stands in for Meta, webhooks are signed the way Meta signs them, and the
 * broker runs from this checkout under `env -i` with its own HOME, state, sockets and port.
 *
 *   bun scripts/channels-wab-e2e.ts            # exits 0 when every step passed
 *   KEEP=1 bun scripts/channels-wab-e2e.ts     # keep the scratch dir (broker log) for a look
 *
 * Steps: connect the account (token checked against Graph) → Meta's webhook handshake → a forged
 * POST refused → a stranger's first message becomes a request → the owner lets them in to an
 * "anyone who writes in" room → their next message lands there → the owner answers from the
 * composer as a reply → Graph receives it → a reaction → a customer reply to our message →
 * a send outside the 24-hour window is refused as window_closed.
 */
import { mkdirSync, mkdtempSync, rmSync, writeFileSync, chmodSync } from "fs"
import { homedir } from "os"
import { dirname, join } from "path"
import { FakeGraph } from "../src/channels/whatsapp-business/fake-graph"

const REPO = join(import.meta.dir, "..")
const base = join(homedir(), "work", ".scratch")
mkdirSync(base, { recursive: true })
const dir = mkdtempSync(join(base, "wab-e2e-"))
const state = join(dir, "state"), home = join(dir, "home"), work = join(dir, "work"), stub = join(dir, "stubbin")
for (const d of [state, home, work, stub]) mkdirSync(d, { recursive: true, mode: 0o700 })

const PN = "106540352242922", TOKEN = "e2e-token", SECRET = "e2e-app-secret", VERIFY = "e2e-verify", CUST = "16505551234", AGENT = "00000000-0000-4000-8000-0000000000a1"
const fake = new FakeGraph({ phoneNumberId: PN, accessToken: TOKEN, displayPhoneNumber: "15550783881", verifiedName: "E2E Shop", wabaId: "WABA1",
  templates: [{ name: "order_update", language: "en_US", status: "APPROVED", category: "UTILITY", components: [{ type: "BODY", text: "Hi {{1}}, your order {{2}} has shipped." }] } as any] })
const graphUrl = fake.start()

let broker: ReturnType<typeof Bun.spawn> | undefined
let failed = 0
const step = (name: string, ok: boolean, detail?: unknown) => {
  console.log(`${ok ? "✓" : "✗"} ${name}${!ok && detail !== undefined ? `\n    ${typeof detail === "string" ? detail : JSON.stringify(detail)}` : ""}`)
  if (!ok) failed++
}
async function cleanup() {
  broker?.kill()
  await broker?.exited.catch(() => {})
  fake.stop()
  if (process.env.KEEP === "1") console.log(`scratch kept at ${dir}`)
  else rmSync(dir, { recursive: true, force: true })
}

try {
  // Seed: a db with one Agent (personal_assistant) and a paired device token.
  const seed = Bun.spawnSync(["bun", "-e", `
    const { join } = require("path")
    const { openDb, runMigrations } = require("${REPO}/src/core/storage/db")
    const { MIGRATIONS } = require("${REPO}/src/core/storage/migrations")
    const { Registry } = require("${REPO}/src/core/session-manager/registry")
    const { DeviceStore } = require("${REPO}/src/channels/web/device-store")
    const db = openDb(join("${state}", "db.sqlite3")); runMigrations(db, MIGRATIONS)
    new Registry(db).register({ id: "${AGENT}", name: "Miso", agent: "claude", workdir: "${work}", pid: 0, core: true, role: "personal_assistant" })
    db.close()
    console.log(new DeviceStore(join("${state}", "devices.json")).mint("e2e").token)
  `], { cwd: REPO, env: { ...process.env, HOME: home, MUX_HOME: dir, MUX_STATE_DIR: state } })
  const token = seed.stdout.toString().trim().split("\n").at(-1)!
  if (seed.exitCode !== 0 || !token) throw new Error(`seed failed: ${seed.stderr.toString()}`)

  // The Agent's CLI is a stub that answers nothing: this e2e is about the connector, not the wake.
  // (No terminal-multiplexer stub: the broker starts without one.)
  writeFileSync(join(stub, "claude"), "#!/bin/sh\nexit 0\n"); chmodSync(join(stub, "claude"), 0o755)

  const port = (() => { const l = Bun.listen({ hostname: "127.0.0.1", port: 0, socket: { data() {} } }); const p = l.port; l.stop(true); return p })()
  if (port === 9898) throw new Error("refusing the live broker port")
  const url = `http://127.0.0.1:${port}`
  broker = Bun.spawn(["bun", "src/main.ts"], {
    cwd: REPO,
    env: {
      HOME: home, PATH: `${stub}:${dirname(process.execPath)}:/usr/bin:/bin`,
      MUX_TEST_BROKER: "1", MUX_HOME: dir, MUX_STATE_DIR: state, MUX_SOCKETS_DIR: join(state, "sockets"),
      MUX_WEB_PORT: String(port), MUX_WEB_PUBLIC_URL: url, MUX_UPDATE_CHECK: "0", MUX_CURATOR_ENABLED: "0",
      MUX_WAB_GRAPH_URL: graphUrl,
    },
    stdout: Bun.file(join(dir, "broker.log")), stderr: Bun.file(join(dir, "broker.err.log")),
  })
  for (let i = 0; ; i++) {
    const code = await fetch(`${url}/me`).then((r) => r.status).catch(() => 0)
    if (code === 401) break
    if (i > 240 || broker.exitCode !== null) throw new Error(`broker did not start (see ${dir}/broker*.log)`)
    await Bun.sleep(250)
  }
  const api = async (method: string, path: string, body?: unknown) => {
    const r = await fetch(url + path, { method, headers: { authorization: `Bearer ${token}`, "content-type": "application/json" }, body: body === undefined ? undefined : JSON.stringify(body) })
    const text = await r.text()
    let json: any; try { json = JSON.parse(text) } catch { json = text }
    return { status: r.status, json }
  }
  const settle = () => Bun.sleep(400)

  // 1. Connect.
  const created = await api("POST", "/channels/accounts", { service: "whatsapp_business", how: "business_api", label: "Shop", config: { phone_number_id: PN, waba_id: "WABA1" }, secrets: { token: TOKEN, app_secret: SECRET, verify_token: VERIFY } })
  const acc = created.json?.account?.id ?? created.json?.id
  step("account created", created.status < 300 && typeof acc === "string", created)
  await settle()
  const snap1 = await api("GET", "/channels")
  const a1 = snap1.json?.accounts?.find((x: any) => x.id === acc)
  step("account connected after Graph checked the token", a1?.status === "connected", a1)
  step("masked number, never the full one", typeof a1?.address_masked === "string" && !a1.address_masked.includes("0783"), a1?.address_masked)
  step("Graph saw the phone-number lookup with our bearer", fake.requests.some((r) => r.method === "GET" && r.path.startsWith(`/v27.0/${PN}?`) && r.auth === `Bearer ${TOKEN}`))

  // 1b. What Settings shows for Meta: the callback URL on the public origin and the verify token.
  const setup = await api("GET", `/channels/accounts/${acc}/setup`)
  step("setup gives the callback URL and verify token to paste into Meta", setup.json?.setup?.callback_url === `${url}/channels/hooks/whatsapp_business/${acc}` && setup.json?.setup?.verify_token === VERIFY && setup.json?.setup?.fields?.[0] === "messages", setup)

  // 2. Meta's handshake, through the broker's public route (no device auth).
  const hook = `${url}/channels/hooks/whatsapp_business/${acc}`
  const hs = await fetch(`${hook}?hub.mode=subscribe&hub.verify_token=${VERIFY}&hub.challenge=8675309`)
  step("webhook handshake echoes the challenge", hs.status === 200 && (await hs.text()) === "8675309")
  const hsBad = await fetch(`${hook}?hub.mode=subscribe&hub.verify_token=nope&hub.challenge=1`)
  step("wrong verify token is refused", hsBad.status === 403, hsBad.status)

  const deliver = async (body: unknown, secret = SECRET) => {
    const raw = JSON.stringify(body)
    const r = await fetch(hook, { method: "POST", body: raw, headers: { "content-type": "application/json", "x-hub-signature-256": FakeGraph.sign(raw, secret) } })
    await settle()
    return r.status
  }

  // 3. A forged POST.
  step("forged webhook POST → 401", (await deliver(fake.inboundText(CUST, "forged"), "not-the-secret")) === 401)

  // 4. A stranger writes first: no room yet → a request.
  step("first customer message accepted (200)", (await deliver(fake.inboundText(CUST, "Hi, do you ship to Kadıköy?", { name: "Sheena", id: "wamid.IN1" }))) === 200)
  const snap2 = await api("GET", "/channels")
  const req = snap2.json?.requests?.find((q: any) => q.account_id === acc)
  step("…became a request for the owner", Boolean(req), snap2.json?.requests)
  step("the forged message left no trace", !JSON.stringify(snap2.json).includes("forged"))

  // 5. The owner lets Sheena in. She knocked before any room existed, so she gets her own direct room.
  const appr = await api("POST", `/channels/requests/${req?.id}/approve`, { agent: AGENT })
  const roomId = appr.json?.room?.id
  step("request approved into a direct room for the Agent", appr.status < 300 && appr.json?.room?.kind === "direct", appr)
  await settle()
  const held = await api("GET", `/channels/rooms/${roomId}/messages`)
  step("her held first message is in the room", (held.json?.messages ?? []).some((m: any) => m.text === "Hi, do you ship to Kadıköy?"), held.json?.messages)

  // 6. Her next message lands there directly.
  await deliver(fake.inboundText(CUST, "Also, is the blue one in stock?", { name: "Sheena", id: "wamid.IN2" }))
  const msgs = await api("GET", `/channels/rooms/${roomId}/messages`)
  const list: any[] = msgs.json?.messages ?? []
  const inMsg = list.find((m) => m.text === "Also, is the blue one in stock?")
  step("the next message landed in the room", Boolean(inMsg), list.map((m) => m.text))
  // (The owner's room object carries chat_ref by design; messages, which Agents read too, must not.)
  step("room messages never expose the wa_id", !JSON.stringify(list).includes(CUST), list)

  // 7. The owner answers from the composer as a reply.
  const sent = await api("POST", `/channels/rooms/${roomId}/send`, { text: "Yes, the blue one ships tomorrow.", reply_to: inMsg?.id })
  step("composer send ok", sent.status < 300, sent)
  const out = fake.sent().at(-1)
  step("Graph got a text to the customer, as a reply to her message", out?.to === CUST && out?.type === "text" && out?.text?.body === "Yes, the blue one ships tomorrow." && out?.context?.message_id === "wamid.IN2", out)
  const ourWamid = fake.sentIds.at(-1)!

  // 8. She replies to OUR message: the room links it to ours.
  await deliver(fake.inboundText(CUST, "Great, thanks!", { name: "Sheena", id: "wamid.IN3", replyTo: ourWamid }))
  const afterReply: any[] = (await api("GET", `/channels/rooms/${roomId}/messages`)).json?.messages ?? []
  const herReply = afterReply.find((m) => m.text === "Great, thanks!")
  step("her reply to our message points at ours", Boolean(herReply) && herReply.reply_to === sent.json?.message?.id, { herReply, ours: sent.json?.message?.id })

  // 9. A reaction from the owner on her message.
  const react = await api("POST", `/channels/rooms/${roomId}/send`, { react: { message: inMsg?.id, emoji: "👍" } })
  step("reaction sent", react.status < 300 && fake.sent().at(-1)?.type === "reaction" && fake.sent().at(-1)?.reaction?.message_id === "wamid.IN2", react)

  // 10. Edit is refused: WhatsApp Business has no edit.
  const sentId = sent.json?.message?.id
  const edit = await api("POST", `/channels/rooms/${roomId}/send`, { edit: { message: sentId, text: "changed" } })
  step("edit refused (unsupported)", edit.status >= 400, edit)

  // 10b. The window is shown with the room's messages (open: she wrote minutes ago).
  const winOpen = (await api("GET", `/channels/rooms/${roomId}/messages`)).json?.window
  step("messages response carries the open window", typeof winOpen?.open_until === "string" && Date.parse(winOpen.open_until) > Date.now() + 23 * 3600e3, winOpen)

  // 10c. Meta accepts a send, then reports it failed (async): the message turns failed.
  const willFail = await api("POST", `/channels/rooms/${roomId}/send`, { text: "This one will bounce." })
  const failWamid = fake.sentIds.at(-1)!
  await deliver(fake.status(failWamid, CUST, "failed", [{ code: 131026, title: "Message undeliverable" }]))
  const afterFail: any[] = (await api("GET", `/channels/rooms/${roomId}/messages`)).json?.messages ?? []
  const bounced = afterFail.find((m) => m.id === willFail.json?.message?.id)
  step("an async 'failed' status turns the sent message failed, with the reason", bounced?.state === "failed" && /deliver/i.test(String(bounced?.error ?? "")), bounced)

  // 11. A status webhook for our message is accepted without breaking anything.
  step("status webhook accepted", (await deliver(fake.status("wamid.FAKE1", CUST, "read"))) === 200)

  // 12. Outside the 24-hour window.
  fake.lastInbound.delete(CUST) // Meta's view: the window is closed
  const late = await api("POST", `/channels/rooms/${roomId}/send`, { text: "Following up!" })
  step("a send Meta refuses with 131047 comes back as window_closed", late.status >= 400 && JSON.stringify(late.json).includes("window_closed"), late)
  const late2 = await api("POST", `/channels/rooms/${roomId}/send`, { text: "And again" })
  step("…and the next one is refused before reaching Meta", late2.status >= 400 && fake.sent().at(-1)?.text?.body !== "And again", late2)

  // 12b. Templates: listed for the composer, and one goes out after the window closed.
  const tpl = await api("GET", `/channels/accounts/${acc}/templates`)
  step("approved templates listed with their parameter count", JSON.stringify(tpl.json?.templates) === JSON.stringify([{ name: "order_update", language: "en_US", category: "UTILITY", params: 2 }]), tpl)
  const viaTpl = await api("POST", `/channels/rooms/${roomId}/send`, { template: { name: "order_update", language: "en_US", params: ["Sheena", "#42"] } })
  const lastTpl = fake.sent().at(-1)
  step("a template goes out after the window closed", viaTpl.status < 300 && lastTpl?.type === "template" && lastTpl?.to === CUST && lastTpl?.template?.name === "order_update" && JSON.stringify(lastTpl?.template?.components?.[0]?.parameters) === JSON.stringify([{ type: "text", text: "Sheena" }, { type: "text", text: "#42" }]), { viaTpl, lastTpl })

  // 13. "Anyone who writes in": a second customer knocks after the room exists.
  const C2 = "16505559876"
  const anyone = await api("POST", "/channels/rooms", { account_id: acc, chat_ref: "*", kind: "anyone", agent: AGENT, name: "Shop inbox" })
  const anyId = anyone.json?.room?.id ?? anyone.json?.id
  step("anyone room created", anyone.status < 300 && typeof anyId === "string", anyone)
  await deliver(fake.inboundText(C2, "Hello? Are you open on Sunday?", { name: "Bob", id: "wamid.B1" }))
  const req2 = (await api("GET", "/channels")).json?.requests?.find((q: any) => q.account_id === acc && q.state === "waiting")
  step("Bob's first message is a request that lands in the anyone room", req2?.lands?.room_id === anyId, req2)
  const appr2 = await api("POST", `/channels/requests/${req2?.id}/approve`, {})
  step("approved into the anyone room", appr2.status < 300 && appr2.json?.room?.id === anyId, appr2)
  await deliver(fake.inboundText(C2, "Thanks!", { name: "Bob", id: "wamid.B2" }))
  const anyMsgs: any[] = (await api("GET", `/channels/rooms/${anyId}/messages`)).json?.messages ?? []
  const bobMsg = anyMsgs.find((m) => m.text === "Thanks!")
  step("Bob's next message lands in the anyone room", Boolean(bobMsg), anyMsgs.map((m) => m.text))
  const anyRead = (await api("GET", `/channels/rooms/${anyId}/messages`)).json
  const bobWin = anyRead?.windows?.[bobMsg?.id]
  step("the anyone room gives each customer's own window", typeof bobWin?.open_until === "string" && Date.parse(bobWin.open_until) > Date.now() + 23 * 3600e3, anyRead?.windows)
  const noReply = await api("POST", `/channels/rooms/${anyId}/send`, { text: "Hi all" })
  step("a send in the anyone room without a reply is refused (which conversation?)", noReply.status >= 400, noReply)
  const toBob = await api("POST", `/channels/rooms/${anyId}/send`, { text: "Yes, 10 to 6.", reply_to: bobMsg?.id })
  step("a reply in the anyone room goes to Bob only", toBob.status < 300 && fake.sent().at(-1)?.to === C2 && fake.sent().at(-1)?.context?.message_id === "wamid.B2", { toBob, last: fake.sent().at(-1) })

  const errLog = await Bun.file(join(dir, "broker.err.log")).text().catch(() => "")
  const wabErrors = errLog.split("\n").filter((l) => l.includes("whatsapp-business") && l.includes("[ERROR]"))
  step("no connector errors in the broker log", wabErrors.length === 0, wabErrors.slice(0, 5))
} catch (err) {
  step("e2e ran", false, (err as Error).message)
} finally {
  await cleanup()
}
console.log(failed ? `\n${failed} step(s) failed` : "\nall steps passed")
process.exit(failed ? 1 : 0)

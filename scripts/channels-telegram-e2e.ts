#!/usr/bin/env bun
// scripts/channels-telegram-e2e.ts — #187 end to end on a THROWAWAY broker with a fake Telegram Bot API.
//
//   bun scripts/channels-telegram-e2e.ts [scratch dir]     (default ~/work/channels-telegram-e2e; wiped first)
//
// Starts a fake Bot API (two bots: a Channels test bot and the "remote control" bot), seeds a fresh state dir with
// one Agent, boots `bun src/main.ts` under `env -i` with its own MUX_HOME/state/sockets/port and both Telegram API
// roots pointed at the fake, then drives the /channels API, the Agent CLI and the fake's updates:
//   remote-control bot refused · test bot connects · room picker · mention vs not · reply-to-bot wakes · stranger →
//   request → approve · Agent `room send` → draft → owner sends · owner composer · edit · react · delete · remote
//   control still polling its own bot the whole time.
// Never touches the live broker, ~/.mux or any real Telegram bot.
import { mkdirSync, rmSync, writeFileSync, chmodSync } from "fs"
import { join, resolve } from "path"
import { homedir } from "os"
import { FakeBotApi } from "../src/channels/telegram-connector/testing/fake-bot-api"
import { DeviceStore } from "../src/channels/web/device-store"
import { Registry } from "../src/core/session-manager/registry"
import { openDb, runMigrations } from "../src/core/storage/db"
import { MIGRATIONS } from "../src/core/storage/migrations"

const REPO = resolve(import.meta.dir, "..")
const SCRATCH = resolve(process.argv[2] ?? join(homedir(), "work", "channels-telegram-e2e"))
if (!SCRATCH.includes("e2e")) throw new Error(`refusing to wipe ${SCRATCH}`)
rmSync(SCRATCH, { recursive: true, force: true })
const STATE = join(SCRATCH, "state"), WORK = join(SCRATCH, "workdir"), BIN = join(SCRATCH, "bin"), SOCKS = join(SCRATCH, "s")
for (const d of [STATE, WORK, BIN, SOCKS]) mkdirSync(d, { recursive: true, mode: 0o700 })

const TOKEN = "7700000001:AAH-e2e-channels-test-bot-token_aaaa"
const RC = "7700000009:AAH-e2e-remote-control-bot-token_cccc"
const AGENT_ID = "00000000-0000-4000-8000-0000000000a1"
const GROUP = -1001111111111, STRANGER = 5550099

let step = 0
const ok = (what: string) => console.log(`  ✓ ${++step}. ${what}`)
function check(cond: unknown, what: string, detail?: unknown): asserts cond {
  if (!cond) { console.error(`  ✗ ${what}`, detail === undefined ? "" : JSON.stringify(detail, null, 1)?.slice(0, 2000)); throw new Error(what) }
}
async function until<T>(f: () => Promise<T | undefined | false> | T | undefined | false, what: string, ms = 10_000): Promise<T> {
  const end = Date.now() + ms
  for (;;) {
    const v = await f()
    if (v) return v as T
    if (Date.now() > end) throw new Error(`timed out: ${what}`)
    await Bun.sleep(100)
  }
}

// ── seed ────────────────────────────────────────────────────────────────────
const db = openDb(join(STATE, "db.sqlite3"))
runMigrations(db, MIGRATIONS)
new Registry(db).register({ id: AGENT_ID, name: "Miso", agent: "claude", workdir: WORK, pid: 0, core: true, role: "personal_assistant" })
db.close()
const { token: DEVICE } = new DeviceStore(join(STATE, "devices.json")).mint("e2e")
writeFileSync(join(BIN, "claude"), `#!/bin/sh\nMODE=echo EXPECT_DEFAULT_DENY=0 exec bun "${REPO}/packages/supermux-core/tests/fixtures/claude-agent.mjs" "$@"\n`)
writeFileSync(join(BIN, "tmux"), `#!/bin/sh\ncase "$1" in -V) echo "tmux 3.4";; esac\nexit 0\n`)
chmodSync(join(BIN, "claude"), 0o755); chmodSync(join(BIN, "tmux"), 0o755)

// ── fake Bot API + broker ───────────────────────────────────────────────────
const fake = new FakeBotApi()
  .addBot({ token: TOKEN, id: 7700000001, username: "MisoHelperBot" })
  .addBot({ token: RC, id: 7700000009, username: "RemoteControlBot" })
  .start()
const port = (() => { const l = Bun.listen({ hostname: "127.0.0.1", port: 0, socket: { data() {} } }); const p = l.port; l.stop(true); return p })()
if (port === 9898) throw new Error("refusing the live port")
const BASE = `http://127.0.0.1:${port}`
const bunBin = process.execPath
const env: Record<string, string> = {
  HOME: SCRATCH, PATH: `${BIN}:${resolve(bunBin, "..")}:/usr/bin:/bin`,
  MUX_TEST_BROKER: "1", MUX_HOME: SCRATCH, MUX_STATE_DIR: STATE, MUX_SOCKETS_DIR: SOCKS,
  MUX_WEB_PORT: String(port), MUX_WEB_PUBLIC_URL: BASE, MUX_UPDATE_CHECK: "0", MUX_CURATOR_ENABLED: "0",
  // The frozen remote control polls ITS bot on the fake too, so the guard and coexistence are real.
  MUX_TELEGRAM_BOT_TOKEN: RC, MUX_TELEGRAM_API_ROOT: fake.url, MUX_CHANNELS_TELEGRAM_API_ROOT: fake.url,
}
const logPath = join(SCRATCH, "broker.log")
const broker = Bun.spawn([bunBin, "src/main.ts"], { cwd: REPO, env, stdout: Bun.file(logPath), stderr: Bun.file(join(SCRATCH, "broker.err")) })
let failed = false
const cleanup = () => { try { broker.kill() } catch {} fake.stop() }
process.on("SIGINT", () => { cleanup(); process.exit(130) })

async function api(method: string, path: string, body?: unknown): Promise<{ status: number; json: any }> {
  const res = await fetch(`${BASE}${path}`, { method, headers: { authorization: `Bearer ${DEVICE}`, "content-type": "application/json" }, ...(body !== undefined ? { body: JSON.stringify(body) } : {}) })
  return { status: res.status, json: await res.json().catch(() => null) }
}
async function cli(args: string[]): Promise<{ code: number; out: string; err: string }> {
  const p = Bun.spawn([bunBin, "src/cli.ts", ...args], { cwd: REPO, env: { ...env, MUX_SESSION_ID: AGENT_ID }, stdout: "pipe", stderr: "pipe" })
  const [out, err] = await Promise.all([new Response(p.stdout).text(), new Response(p.stderr).text()])
  return { code: await p.exited, out, err }
}
const msgs = async (room: string) => (await api("GET", `/channels/rooms/${room}/messages?limit=200`)).json
const tgCalls = (m: string) => fake.callsOf(m).filter((c) => c.token === TOKEN)
const u = (message: Record<string, unknown>) => fake.push(TOKEN, { message: { date: fake.now, ...message } })
const group = { id: GROUP, type: "supergroup", title: "Kuzenler" }
const emre = { id: 5550002, is_bot: false, first_name: "Emre" }

try {
  console.log(`throwaway broker ${BASE} · fake Bot API ${fake.url} · scratch ${SCRATCH}`)
  await until(async () => (await fetch(`${BASE}/me`).catch(() => null))?.status === 401, "broker ready", 60_000)
  ok("broker up on its own port and state")

  const snap = (await api("GET", "/channels")).json
  check(snap?.services?.some((s: any) => s.service === "telegram" && s.available), "telegram listed as available", snap?.services)
  ok("Telegram is offered in the add-account flow")

  await until(() => fake.callsOf("getUpdates").some((c) => c.token === RC), "remote control polling its bot")
  ok("the frozen remote control polls its own bot")

  // 1. The remote control's bot is refused.
  const rcAcc = (await api("POST", "/channels/accounts", { service: "telegram", how: "bot", label: "RC bot", secrets: { token: RC } })).json.account
  const rcLogin = await api("POST", `/channels/accounts/${rcAcc.id}/login`, { method: "secrets" })
  check(rcLogin.status >= 400, "RC bot login refused", rcLogin)
  const rcState = await until(async () => { const a = (await api("GET", "/channels")).json.accounts.find((x: any) => x.id === rcAcc.id); return a?.status === "error" ? a : undefined }, "RC account in error")
  check(/remote control/i.test(rcState.status_detail ?? ""), "explains why", rcState)
  const rcPollsBefore = fake.callsOf("getUpdates").filter((c) => c.token === RC).length
  ok(`the remote control's bot is refused as a Channels account: "${rcState.status_detail.slice(0, 70)}…"`)
  await api("DELETE", `/channels/accounts/${rcAcc.id}`)

  // 2. The test bot connects.
  const acc = (await api("POST", "/channels/accounts", { service: "telegram", how: "bot", label: "Miso bot", secrets: { token: TOKEN } })).json.account
  check(acc?.id, "account created", acc)
  const login = await api("POST", `/channels/accounts/${acc.id}/login`, { method: "secrets" })
  check(login.status === 202, "login accepted", login)
  const live = await until(async () => { const a = (await api("GET", "/channels")).json.accounts.find((x: any) => x.id === acc.id); return a?.status === "connected" && a.address_masked ? a : undefined }, "account connected")
  check(live.address_masked === "@MisoHelperBot", "masked address is the bot handle", live)
  check(!JSON.stringify((await api("GET", "/channels")).json).includes("AAH-e2e"), "token never in the snapshot")
  ok(`bot account connected as ${live.address_masked}; token absent from the API`)

  // 3. Room picker: the bot is added to a group; a message is seen.
  fake.push(TOKEN, { my_chat_member: { chat: group, from: emre, date: fake.now, old_chat_member: { user: { id: 7700000001, is_bot: true, first_name: "Miso" }, status: "left" }, new_chat_member: { user: { id: 7700000001, is_bot: true, first_name: "Miso" }, status: "member" } } })
  u({ message_id: 100, chat: group, from: emre, text: "before any room: must not be stored" })
  const chats = await until(async () => { const c = (await api("GET", `/channels/accounts/${acc.id}/chats`)).json?.chats; return c?.some((x: any) => x.chat_ref === `chat:${GROUP}`) ? c : undefined }, "group in picker")
  check(chats.find((x: any) => x.chat_ref === `chat:${GROUP}`).kind === "group", "group kind", chats)
  ok("the room picker offers the group the bot was added to")

  const room = (await api("POST", "/channels/rooms", { account_id: acc.id, chat_ref: `chat:${GROUP}`, kind: "group", agent: AGENT_ID, name: "Kuzenler" })).json.room
  check(room?.id && room.looks === "mention" && room.may === "ask", "group room defaults: mention + ask", room)
  ok(`room ${room.handle} created (looks=${room.looks}, may=${room.may})`)
  check(!(await msgs(room.id)).messages.some((m: any) => /before any room/.test(m.text)), "nothing from before the room")

  // 4. Plain chatter vs a native mention vs the name typed as text.
  u({ message_id: 101, chat: group, from: emre, text: "selam herkese" })
  u({ message_id: 102, chat: group, from: emre, text: "MisoHelperBot ne dersin" })
  u({ message_id: 103, chat: group, from: emre, text: "@MisoHelperBot cumartesi uygun mu?", entities: [{ type: "mention", offset: 0, length: 14 }] })
  const m4 = await until(async () => { const r = await msgs(room.id); return r.messages.length >= 3 ? r.messages : undefined }, "3 messages stored")
  const st = (ext: string) => m4.find((m: any) => m.text && m4.indexOf(m) >= 0 && m.ext_id === ext)?.state ?? m4.find((m: any) => m.text?.startsWith(ext))?.state
  const byText = (t: string) => m4.find((m: any) => m.text?.includes(t))
  check(byText("selam")?.state === "not_mentioned", "chatter does not wake", byText("selam"))
  check(byText("ne dersin")?.state === "not_mentioned", "name typed as text does not wake", byText("ne dersin"))
  check(byText("cumartesi")?.state === "woke", "native @mention wakes", byText("cumartesi"))
  void st
  ok("chatter and the name-as-text stay quiet; the native @mention wakes the Agent")

  // 5. The Agent answers through the CLI → a draft (ask first) → the owner sends it.
  const ls = await cli(["room", "ls", "--json"])
  check(ls.code === 0 && ls.out.includes(room.handle), "Agent sees its room", ls)
  const mentionMsg = byText("cumartesi")
  const send = await cli(["room", "send", room.handle, "--reply", mentionMsg.id, "--json", "Cumartesi olur 👍"])
  check(send.code === 0, "room send ok", send)
  const sj = JSON.parse(send.out)
  check(sj.status === "draft", "ask-first room makes a draft", sj)
  check(tgCalls("sendMessage").length === 0, "nothing sent before the owner approves")
  ok(`Agent's reply became draft ${sj.draft?.id ?? sj.draft}; nothing went to Telegram`)
  const draftId = sj.draft?.id ?? sj.draft
  const ds = await api("POST", `/channels/drafts/${draftId}/send`, {})
  check(ds.status === 200, "draft sent", ds)
  const sent = await until(() => tgCalls("sendMessage")[0], "sendMessage reached the fake")
  check(String(sent.params.chat_id) === String(GROUP) && sent.params.reply_parameters?.message_id === 103, "sent to the group as a reply to 103", sent.params)
  check(String(sent.params.text).includes("Cumartesi olur"), "text went out", sent.params)
  ok(`owner sent the draft → sendMessage(chat ${sent.params.chat_id}, reply_to 103): "${String(sent.params.text).replace(/\n/g, " ⏎ ")}"`)

  // 6. A reply to the bot's message wakes; a reply to a human doesn't.
  const botMsgId = 501
  u({ message_id: 104, chat: group, from: { id: 5550003, is_bot: false, first_name: "Zeynep" }, text: "süper", reply_to_message: { message_id: botMsgId, date: fake.now, chat: group, from: { id: 7700000001, is_bot: true, first_name: "Miso", username: "MisoHelperBot" }, text: "Cumartesi olur 👍" } })
  u({ message_id: 105, chat: group, from: { id: 5550003, is_bot: false, first_name: "Zeynep" }, text: "😂", reply_to_message: { message_id: 101, date: fake.now, chat: group, from: emre, text: "selam herkese" } })
  const m6 = await until(async () => { const r = (await msgs(room.id)).messages; return r.some((m: any) => m.text === "😂") ? r : undefined }, "replies stored")
  check(m6.find((m: any) => m.text === "süper")?.state === "woke", "reply to the bot wakes", m6.find((m: any) => m.text === "süper"))
  check(m6.find((m: any) => m.text === "😂")?.state === "not_mentioned", "reply to a human doesn't", m6.find((m: any) => m.text === "😂"))
  ok("a reply to the bot's message wakes; a reply to a human does not")

  // 7. Owner composer: send, edit, react, delete.
  const own = await api("POST", `/channels/rooms/${room.id}/send`, { text: "Ben de geliyorum" })
  check(own.status === 200 && own.json?.message?.id, "composer send", own)
  const ownCall = await until(() => tgCalls("sendMessage").find((c) => String(c.params.text).includes("Ben de geliyorum")), "composer message sent")
  const ed = await api("POST", `/channels/rooms/${room.id}/send`, { edit: { message: own.json.message.id, text: "Ben de geliyorum (13:00)" } })
  check(ed.status === 200, "composer edit", ed)
  await until(() => tgCalls("editMessageText").some((c) => c.params.text === "Ben de geliyorum (13:00)"), "editMessageText")
  const re = await api("POST", `/channels/rooms/${room.id}/send`, { react: { message: byText("cumartesi").id, emoji: "👍" } })
  check(re.status === 200, "composer react", re)
  await until(() => tgCalls("setMessageReaction").some((c) => c.params.message_id === 103), "setMessageReaction")
  const de = await api("POST", `/channels/rooms/${room.id}/send`, { delete: { message: own.json.message.id } })
  check(de.status === 200, "composer delete", de)
  await until(() => tgCalls("deleteMessage").length === 1, "deleteMessage")
  void ownCall
  ok("owner composer: send, edit (editMessageText), react (setMessageReaction), delete (deleteMessage)")

  // 8. A stranger DMs the bot → a request (held, the Agent not woken) → approved → lands in a room.
  fake.push(TOKEN, { message: { message_id: 7, date: fake.now, chat: { id: STRANGER, type: "private", first_name: "Mehmet" }, from: { id: STRANGER, is_bot: false, first_name: "Mehmet" }, text: "Merhaba, randevu alabilir miyim?" } })
  const req = await until(async () => (await api("GET", "/channels")).json.requests?.find((q: any) => /randevu/.test(JSON.stringify(q))), "request created")
  ok(`a stranger's DM became request ${req.id} (owner-only, not shown to the Agent)`)
  const ap = await api("POST", `/channels/requests/${req.id}/approve`, { agent: AGENT_ID })
  check(ap.status === 200 && ap.json?.room?.id, "approved into a room", ap)
  ok(`request approved → room ${ap.json.room.handle}`)

  // 9. The remote control kept its own bot throughout: an update pushed to IT is consumed by ITS poller (the next
  //    getUpdates confirms past it), and no 409 ever happened on either token.
  const rcUpdate = fake.push(RC, { message: { message_id: 1, date: fake.now, chat: { id: 4242, type: "private", first_name: "X" }, from: { id: 4242, is_bot: false, first_name: "X" }, text: "ping" } })
  await until(() => fake.callsOf("getUpdates").some((c) => c.token === RC && Number(c.params.offset) > rcUpdate), "remote control consumed its update", 70_000)
  const rcPollsAfter = fake.callsOf("getUpdates").filter((c) => c.token === RC).length
  check(tgCalls("getUpdates").every((c) => c.token === TOKEN), "Channels never polled the remote control's bot")
  const conflicts = (await Bun.file(logPath).text()).match(/telegram_connector_conflict|telegram_polling_conflict/g)?.length ?? 0
  check(conflicts === 0, "no 409 conflicts logged", conflicts)
  ok(`remote control still reads its own bot (${rcPollsBefore}→${rcPollsAfter} polls, update ${rcUpdate} consumed); Channels never touched it; zero 409s`)

  console.log(`\nPASS — ${step} checks. Broker log: ${logPath}`)
} catch (err: any) {
  failed = true
  console.error(`\nFAIL — ${err?.message ?? err}\n--- broker log tail ---`)
  try { console.error((await Bun.file(logPath).text()).split("\n").slice(-60).join("\n")) } catch {}
  try { console.error((await Bun.file(join(SCRATCH, "broker.err")).text()).split("\n").slice(-30).join("\n")) } catch {}
} finally {
  cleanup()
  process.exit(failed ? 1 : 0)
}

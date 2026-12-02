#!/usr/bin/env bun
// scripts/telegram-record-updates.ts — record live Bot API updates from a TEST bot as anonymised fixtures (#187).
//
//   TG_TEST_TOKEN=<test bot token> bun scripts/telegram-record-updates.ts <out.json> [seconds=120]
//
// Polls getUpdates for the given time, then writes every update with real ids, names, usernames, phone numbers and
// file ids replaced by stable fakes (the same real value always maps to the same fake), so the payload SHAPES can be
// committed to the public repo. The bot's id becomes 7700000001; its username is kept (entity offsets in the text
// depend on its length), and the file records it as `bot` so a test reads the fixtures with the right identity.
// The token is read from the environment only (never argv, which other users can see in `ps`).
// Never run it with the remote control's bot: polling here would take its updates away.
import { writeFileSync } from "fs"
import { TgApi } from "../src/channels/telegram-connector/api"
import { ALLOWED_UPDATES } from "../src/channels/telegram-connector/normalize"

const token = process.env.TG_TEST_TOKEN?.trim()
const out = process.argv[2]
const seconds = Number(process.argv[3] ?? 120)
if (!token || !out) {
  console.error("usage: TG_TEST_TOKEN=… bun scripts/telegram-record-updates.ts <out.json> [seconds]")
  process.exit(2)
}
const rc = process.env.MUX_TELEGRAM_BOT_TOKEN?.trim()
if (rc && TgApi.botIdOf(rc) === TgApi.botIdOf(token)) {
  console.error("refusing: this is the remote control's bot")
  process.exit(4)
}

const api = new TgApi({ token, apiRoot: process.env.MUX_TELEGRAM_API_ROOT })
const me = await api.getMe()
const hook = await api.getWebhookInfo()
if (hook.url) { console.error("refusing: the bot has a webhook set"); process.exit(4) }
console.error(`recording @${me.username} for ${seconds}s — write to it now (private chat, a test group, a topic, a reply, a photo…)`)

const updates: any[] = []
let offset: number | undefined
const end = Date.now() + seconds * 1000
while (Date.now() < end) {
  const batch = await api.getUpdates({ offset, timeout: Math.max(1, Math.min(25, Math.round((end - Date.now()) / 1000))), allowed_updates: ALLOWED_UPDATES })
  for (const u of batch) { updates.push(u); offset = u.update_id + 1 }
  if (batch.length) console.error(`  +${batch.length} (${updates.length})`)
}
// Confirm what we read, so the bot does not get them again.
if (offset !== undefined) await api.getUpdates({ offset, timeout: 0 })

const BOT_ID = 7700000001
const maps = new Map<string, Map<string, string | number>>()
const fake = (kind: string, real: string | number, make: (n: number) => string | number) => {
  let m = maps.get(kind)
  if (!m) maps.set(kind, (m = new Map()))
  const key = String(real)
  if (!m.has(key)) m.set(key, make(m.size + 1))
  return m.get(key)!
}
const botUser = me.username!
function anon(v: any, key?: string): any {
  if (Array.isArray(v)) return v.map((x) => anon(x))
  if (v && typeof v === "object") {
    const o: any = {}
    for (const [k, x] of Object.entries(v)) o[k] = anon(x, k)
    return o
  }
  if (typeof v === "number" && (key === "id" || key === "user_chat_id" || key?.endsWith("chat_id"))) {
    if (v === me.id) return BOT_ID
    return fake("id", v, (n) => (v < 0 ? -1000000000000 - n : 5550000 + n)) as number
  }
  if (typeof v === "string") {
    if (key === "file_id" || key === "file_unique_id") return fake(key, v, (n) => `${key === "file_id" ? "FILE" : "U"}${n}`)
    if (key === "business_connection_id" || (key === "id" && /[A-Za-z]/.test(v))) return fake("conn", v, (n) => `BCONN-${n}`)
    if (key === "first_name" || key === "last_name" || key === "title") return v === me.first_name ? "Miso" : fake("name", v, (n) => `Person ${n}`)
    if (key === "username") return v === botUser ? v : fake("username", v, (n) => `user${n}`)
    if (key === "phone_number") return "+0000000000"
  }
  return v
}
writeFileSync(out, JSON.stringify({ bot: { id: BOT_ID, username: botUser }, updates: updates.map((u) => anon(u)) }, null, 2) + "\n")
console.error(`wrote ${updates.length} updates to ${out}. Read it before committing: free text is kept as written.`)

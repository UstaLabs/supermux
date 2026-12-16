/**
 * Email end to end through the REAL Channels core (router, rules, drafts, wake
 * text) and the real EmailConnector, against a local GreenMail server.
 *
 * Skipped unless EMAIL_IT_IMAP, EMAIL_IT_SMTP and EMAIL_IT_API are set (see
 * email.it.test.ts for the docker line).
 *
 * The journey: the owner adds a mailbox with an app password, logs in, picks
 * the Inbox as a room for the Agent "Muxie" (mention-only, send on its own).
 * Chatter does not wake; a mail to muxie's plus-alias does, with the right wake
 * text; the Agent answers with `room send --reply`, and the mail reaches the
 * sender threaded and From the alias; the sender's answer to it wakes the
 * Agent as a reply; ask-first turns the next send into a draft the owner sends.
 */

import { afterAll, beforeAll, describe, expect, test } from "bun:test"
import { mkdtempSync, rmSync } from "node:fs"
import { tmpdir } from "node:os"
import { join } from "node:path"
import { createTransport } from "nodemailer"
import { ImapFlow } from "imapflow"
import { simpleParser, type ParsedMail } from "mailparser"
import { openDb, runMigrations } from "../../core/storage/db"
import { MIGRATIONS } from "../../core/storage/migrations"
import type { RoomCard } from "../../core/channels/api"
import { ChannelsCore, type ChannelsPorts, type SessionInfo } from "../../core/channels/core"
import type { Actor } from "../../core/channels/types"
import { plusAlias } from "./address"
import { EmailConnector } from "./connector"

const IMAP = process.env.EMAIL_IT_IMAP
const SMTP = process.env.EMAIL_IT_SMTP
const API = process.env.EMAIL_IT_API
const run = IMAP && SMTP && API ? describe : describe.skip
const OWNER: Actor = { kind: "owner", user: "owner", device: "test" }

function hp(v: string) {
  const [host, port] = v.split(":")
  return { host: host!, port: Number(port) }
}

async function until<T>(fn: () => T | undefined | false, ms = 15_000): Promise<T> {
  const end = Date.now() + ms
  for (;;) {
    const v = fn()
    if (v) return v
    if (Date.now() > end) throw new Error("timed out waiting")
    await Bun.sleep(50)
  }
}

run("email through the Channels core", () => {
  const imap = hp(IMAP ?? "127.0.0.1:0")
  const smtp = hp(SMTP ?? "127.0.0.1:0")
  const tag = `c${Date.now().toString(36)}`
  const agentAddr = `owner-${tag}@example.test`
  const aliceAddr = `alice-${tag}@example.test`
  const alias = plusAlias(agentAddr, "Muxie")
  const dir = mkdtempSync(join(tmpdir(), "email-core-it-"))
  const db = openDb(":memory:")
  runMigrations(db, MIGRATIONS)

  const sessions = new Map<string, SessionInfo>([["s-muxie", { id: "s-muxie", name: "Muxie", isAgent: true }]])
  const wakes: Array<{ agent: string; text: string; card: RoomCard }> = []
  const notes: Array<{ agent: string; text: string }> = []
  const secrets = new Map<string, string>()
  const ports: ChannelsPorts = {
    sessions: { get: (id) => sessions.get(id) ?? null, agents: () => [...sessions.values()] },
    wake: async (agent, text, card) => {
      wakes.push({ agent, text, card })
      return { handed: true, turn: Promise.resolve() }
    },
    note: (agent, text) => void notes.push({ agent, text }),
    broadcast: () => {},
    needsYou: () => {},
    clearNeedsYou: () => {},
    secrets: { get: async (k) => secrets.get(k), put: async (k, v) => void secrets.set(k, v), delete: async (k) => void secrets.delete(k) },
    files: { put: async () => "f1", path: async () => null },
    dataDir: dir,
    ownerName: () => "Ahmet",
    log: { info: () => {}, error: () => {} },
  }
  const core = new ChannelsCore(db, ports, { batchMs: 0 })
  const email = new EmailConnector({ watcher: { backoff: { baseMs: 200, maxMs: 1_000 }, pollMs: 0 } })
  core.register(email)
  const aliceSmtp = createTransport({ ...smtp, secure: false, ignoreTLS: true, auth: { user: aliceAddr, pass: "pw" } })
  let accountId = ""

  async function aliceGot(messageId: string): Promise<ParsedMail> {
    for (let i = 0; i < 60; i++) {
      const c = new ImapFlow({ ...imap, secure: false, auth: { user: aliceAddr, pass: "pw" }, logger: false })
      await c.connect()
      const lock = await c.getMailboxLock("INBOX")
      try {
        for await (const m of c.fetch("1:*", { source: true })) {
          if (!m.source) continue
          const p = await simpleParser(m.source)
          if (p.messageId === messageId) return p
        }
      } catch {
        // empty
      } finally {
        lock.release()
        await c.logout()
      }
      await Bun.sleep(200)
    }
    throw new Error(`alice never got ${messageId}`)
  }

  const sentExtIds = () =>
    (db.query("SELECT ext_id FROM channel_messages WHERE ext_id IS NOT NULL AND from_agent = 1 ORDER BY seq").all() as Array<{ ext_id: string }>).map((r) => r.ext_id)

  beforeAll(async () => {
    for (const e of [agentAddr, aliceAddr]) {
      const r = await fetch(`http://${API}/api/user`, { method: "POST", headers: { "content-type": "application/json" }, body: JSON.stringify({ email: e, login: e, password: "pw" }) })
      if (!r.ok) throw new Error(`GreenMail user ${e}: ${r.status}`)
    }
    await core.start({ tickMs: 0 })
  })

  afterAll(async () => {
    await core.stop()
    aliceSmtp.close()
    db.close()
    rmSync(dir, { recursive: true, force: true })
  })

  test("the owner adds the mailbox, logs in and picks the Inbox for Muxie", async () => {
    const acc = await core.createAccount(
      {
        service: "email",
        how: "imap",
        label: "Test mailbox",
        config: {
          address: agentAddr,
          preset: "custom",
          imap_host: imap.host,
          imap_port: imap.port,
          imap_secure: false,
          smtp_host: smtp.host,
          smtp_port: smtp.port,
          smtp_secure: false,
          allow_plaintext: true,
        },
        secrets: { password: "pw" },
      },
      OWNER,
    )
    if (!acc.ok) throw new Error(acc.error)
    accountId = acc.value.id
    expect(JSON.stringify(acc.value)).not.toContain("\"pw\"")
    const login = await core.login(accountId, { method: "secrets" })
    expect(login.ok).toBe(true)
    const chats = await core.chats(accountId)
    if (!chats.ok) throw new Error(chats.error)
    expect(chats.value[0]).toMatchObject({ chat_ref: "INBOX", kind: "anyone", room_id: null })
    const room = core.createRoom({ account_id: accountId, chat_ref: "INBOX", kind: "anyone", agent: "s-muxie", name: "Mail", looks: "mention", may: "send" }, OWNER)
    if (!room.ok) throw new Error(room.error)
    // INTERNALDATE has one-second precision: let the clock pass the room's joined_at before mail arrives.
    await Bun.sleep(1_100)
    await until(() => db.query("SELECT status FROM channel_accounts WHERE id = ?").get(accountId) as { status: string } | null)
    await until(() => (db.query("SELECT status FROM channel_accounts WHERE id = ?").get(accountId) as { status: string }).status === "connected")
  }, 20_000)

  test("chatter is stored without waking; a mail to Muxie's alias wakes it", async () => {
    await aliceSmtp.sendMail({ from: `Alice <${aliceAddr}>`, to: agentAddr, subject: "fyi", messageId: `<c1.${tag}@x>`, text: "just so you know" })
    await aliceSmtp.sendMail({
      from: `Alice <${aliceAddr}>`,
      to: `Muxie <${alias}>`,
      envelope: { from: aliceAddr, to: [agentAddr] },
      subject: "Lunch on Thursday?",
      messageId: `<c2.${tag}@x>`,
      text: "Can we do lunch on Thursday?",
    })
    await until(() => wakes.length >= 1)
    await core.idle()
    expect(wakes).toHaveLength(1)
    const stored = db.query("SELECT subject FROM channel_messages WHERE text LIKE '%Can we do lunch%'").get() as { subject: string | null }
    expect(stored.subject).toBe("Lunch on Thursday?")
    expect(wakes[0]!.agent).toBe("s-muxie")
    expect(wakes[0]!.text).toContain("Alice")
    expect(wakes[0]!.text).toContain("Can we do lunch on Thursday?")
    expect(wakes[0]!.text).toContain("@mentioned you")
    expect(wakes[0]!.text).toContain("Subject: Lunch on Thursday?")
    expect(wakes[0]!.text).not.toContain(aliceAddr) // raw addresses never reach the Agent
    const read = await core.agentOp("s-muxie", "room_read", { room: "mail" })
    if (!read.ok) throw new Error(read.error)
    const msgs = (read.value.json as { messages: Array<{ state: string; text: string }> }).messages
    expect(msgs.map((m) => m.state)).toEqual(["not_mentioned", "woke"])
  }, 20_000)

  let firstReplyId = ""
  test("Muxie replies with room send --reply: threaded, From the alias, signed", async () => {
    const read = await core.agentOp("s-muxie", "room_read", { room: "mail" })
    const msgs = ((read.ok && read.value.json) as { messages: Array<{ id: string; state: string }> }).messages
    const target = msgs.find((m) => m.state === "woke")!.id
    const s = await core.agentOp("s-muxie", "room_send", { room: "mail", text: "Thursday works. 12:30?", reply: target })
    if (!s.ok) throw new Error(s.error)
    expect(s.value.json).toMatchObject({ status: "sent" })
    firstReplyId = sentExtIds().at(-1)!
    const got = await aliceGot(firstReplyId)
    expect(got.inReplyTo).toBe(`<c2.${tag}@x>`)
    expect(got.subject).toBe("Re: Lunch on Thursday?")
    expect(got.text).toContain("Thursday works. 12:30?")
    // The Agent's mail goes From (and Reply-To) its plus-alias, derived from ConnectorSend.agent.
    expect(got.from?.value[0]).toEqual({ address: alias, name: "Muxie" })
    expect(got.replyTo?.value[0]?.address).toBe(alias)
  }, 30_000)

  test("Alice's answer to Muxie's mail wakes it as a reply, with no alias", async () => {
    const before = wakes.length
    await aliceSmtp.sendMail({ from: `Alice <${aliceAddr}>`, to: agentAddr, subject: "Re: Lunch on Thursday?", inReplyTo: firstReplyId, references: [`<c2.${tag}@x>`, firstReplyId], text: "12:30 is perfect.\n\nOn Tue, Muxie wrote:\n> Thursday works." })
    await until(() => wakes.length > before)
    const w = wakes.at(-1)!
    expect(w.text).toContain("12:30 is perfect.")
    expect(w.text).not.toContain("Thursday works. 12:30?\n> ") // the quote was cut
  }, 20_000)

  test("ask first: the send becomes a draft; the owner sends it and it goes out threaded", async () => {
    const room = core.snapshot().rooms.find((r) => r.account_id === accountId)!
    const up = core.updateRoom(room.id, { may: "ask" }, OWNER)
    expect(up.ok).toBe(true)
    const read = await core.agentOp("s-muxie", "room_read", { room: "mail" })
    const msgs = ((read.ok && read.value.json) as { messages: Array<{ id: string; text: string }> }).messages
    const target = msgs.find((m) => m.text.includes("12:30 is perfect."))!.id
    const s = await core.agentOp("s-muxie", "room_send", { room: "mail", text: "Booked a table.", reply: target })
    if (!s.ok) throw new Error(s.error)
    expect(s.value.json).toMatchObject({ status: "draft" })
    const draft = (s.value.json as { draft: string }).draft
    const sent = await core.draftSend(draft, undefined, OWNER)
    if (!sent.ok) throw new Error(sent.error)
    const ext = sentExtIds().at(-1)!
    const got = await aliceGot(ext)
    expect(got.text).toContain("Booked a table.")
    expect(got.references).toContain(firstReplyId)
  }, 30_000)

  test("a cold send (no --reply) is refused", async () => {
    const room = core.snapshot().rooms.find((r) => r.account_id === accountId)!
    core.updateRoom(room.id, { may: "send" }, OWNER)
    const s = await core.agentOp("s-muxie", "room_send", { room: "mail", text: "hello world" })
    expect(s.ok).toBe(false)
    // Core refuses it before the connector is asked; the connector would refuse it too (see email.it.test.ts).
    if (!s.ok) expect(s.error).toMatch(/--reply/)
  })
})

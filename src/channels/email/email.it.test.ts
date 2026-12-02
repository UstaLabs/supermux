/**
 * The email connector against a real IMAP/SMTP server (GreenMail).
 *
 * Skipped unless EMAIL_IT_IMAP and EMAIL_IT_SMTP name one, e.g.:
 *
 *   docker run -d --rm --name chan-email-greenmail \
 *     -p 127.0.0.1:13025:3025 -p 127.0.0.1:13143:3143 -p 127.0.0.1:13080:8080 \
 *     -e GREENMAIL_OPTS='-Dgreenmail.setup.test.smtp -Dgreenmail.setup.test.imap -Dgreenmail.hostname=0.0.0.0 -Dgreenmail.users.login=email' \
 *     greenmail/standalone:2.1.2
 *   EMAIL_IT_IMAP=127.0.0.1:13143 EMAIL_IT_SMTP=127.0.0.1:13025 EMAIL_IT_API=127.0.0.1:13080 bun test src/channels/email/email.it.test.ts
 *
 * Drives the Connector v2 surface only (openAccount, login, listChats, send,
 * fetchFile, events). Covers: no history import on first start, a mail to the
 * Agent's alias arriving by IDLE with addressed_to, an attachment fetched on
 * demand, a threaded reply sent From the alias and received by the other side,
 * that reply's answer recognised as a reply to us, the Sent copy, a dropped
 * connection that reconnects and catches up exactly once, cursors surviving a
 * restart, and a wrong app password ending in logged_out with no retry spin.
 */

import { afterAll, beforeAll, describe, expect, test } from "bun:test"
import { createTransport } from "nodemailer"
import { mkdtempSync, rmSync, writeFileSync } from "node:fs"
import { tmpdir } from "node:os"
import { join } from "node:path"
import { ImapFlow } from "imapflow"
import { simpleParser } from "mailparser"
import type { ConnectorAccount, ConnectorEvent, InboundRoomMessage } from "../../core/channels/connector"
import { configFrom, EmailConnector, verifyAccount } from "./connector"

const IMAP = process.env.EMAIL_IT_IMAP
const SMTP = process.env.EMAIL_IT_SMTP
/** GreenMail's admin API, used to create the two mailboxes with passwords. */
const API = process.env.EMAIL_IT_API
const run = IMAP && SMTP && API ? describe : describe.skip

function hp(v: string): { host: string; port: number } {
  const [host, port] = v.split(":")
  return { host: host!, port: Number(port) }
}

/** A TCP proxy we can cut, to drop the watcher's IMAP connection like a network would. */
function cuttableProxy(target: { host: string; port: number }) {
  type Sock = { end(): void; write(d: Uint8Array): number; data?: { peer?: Sock; buf: Uint8Array[] } }
  const live = new Set<Sock>()
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  let listener: { stop(closeActive?: boolean): void } | null = null
  const port = 20000 + Math.floor(Math.random() * 20000)
  const up = () => {
    // eslint-disable-next-line @typescript-eslint/no-explicit-any
    listener = (Bun.listen as any)({
      hostname: "127.0.0.1",
      port,
      socket: {
        // eslint-disable-next-line @typescript-eslint/no-explicit-any
        open(client: any) {
          client.data = { buf: [] }
          live.add(client as unknown as Sock)
          // eslint-disable-next-line @typescript-eslint/no-explicit-any
          void (Bun.connect as any)({
            ...target,
            socket: {
              // eslint-disable-next-line @typescript-eslint/no-explicit-any
              open(server: any) {
                server.data = { peer: client as unknown as Sock, buf: [] }
                client.data.peer = server as unknown as Sock
                live.add(server as unknown as Sock)
                for (const b of client.data.buf) server.write(b)
              },
              // eslint-disable-next-line @typescript-eslint/no-explicit-any
              data(server: any, d: Uint8Array) { server.data.peer?.write(d) },
              // eslint-disable-next-line @typescript-eslint/no-explicit-any
              close(server: any) { server.data.peer?.end(); live.delete(server as Sock) },
              // eslint-disable-next-line @typescript-eslint/no-explicit-any
              error(server: any) { server.data.peer?.end() },
            },
          })
        },
        // eslint-disable-next-line @typescript-eslint/no-explicit-any
        data(client: any, d: Uint8Array) {
          if (client.data.peer) client.data.peer.write(d)
          else client.data.buf.push(new Uint8Array(d))
        },
        // eslint-disable-next-line @typescript-eslint/no-explicit-any
        close(client: any) { client.data.peer?.end(); live.delete(client as Sock) },
      },
    })
  }
  up()
  return {
    port,
    cut() {
      listener?.stop(true)
      listener = null
      for (const s of live) s.end()
      live.clear()
    },
    restore: up,
    stop() { listener?.stop(true); for (const s of live) s.end() },
  }
}

async function until<T>(fn: () => T | undefined, ms = 15_000): Promise<T> {
  const end = Date.now() + ms
  for (;;) {
    const v = fn()
    if (v !== undefined) return v
    if (Date.now() > end) throw new Error("timed out waiting")
    await Bun.sleep(50)
  }
}

run("email connector against a real IMAP/SMTP server", () => {
  const imap = hp(IMAP ?? "127.0.0.1:0")
  const smtp = hp(SMTP ?? "127.0.0.1:0")
  const tag = `t${Date.now().toString(36)}`
  // Fresh mailboxes per run keep runs independent.
  const agentAddr = `agent-${tag}@example.test`
  const aliceAddr = `alice-${tag}@example.test`
  const alias = `agent-${tag}+muxie@example.test`
  const proxy = cuttableProxy(imap)
  const events: ConnectorEvent[] = []
  const scratch = mkdtempSync(join(tmpdir(), "email-it-"))

  const account = (id: string, over: Record<string, unknown> = {}, password = "pw"): ConnectorAccount => ({
    id,
    how: "imap",
    config: {
      address: agentAddr,
      preset: "custom",
      imap_host: "127.0.0.1",
      imap_port: proxy.port,
      imap_secure: false,
      smtp_host: smtp.host,
      smtp_port: smtp.port,
      smtp_secure: false,
      allow_plaintext: true,
      ...over,
    },
    secrets: { app_password: password },
    data_dir: join(scratch, id),
  })
  const acc = account("a_it", { chats: ["INBOX"] })
  const aliceSmtp = createTransport({ ...smtp, secure: false, ignoreTLS: true, auth: { user: aliceAddr, pass: "pw" } })

  const opts = { watcher: { backoff: { baseMs: 200, maxMs: 1_000 }, pollMs: 0 } }
  let connector = new EmailConnector(opts)
  connector.on("event", (e) => void events.push(e))

  const messages = () =>
    events.flatMap((e) => (e.type === "message" && e.account === "a_it" ? [e.message] : [])) as InboundRoomMessage[]
  const lastStatus = (id = "a_it") =>
    events.filter((e): e is Extract<ConnectorEvent, { type: "status" }> => e.type === "status" && e.account === id).at(-1)?.status

  async function aliceMails() {
    const c = new ImapFlow({ ...imap, secure: false, auth: { user: aliceAddr, pass: "pw" }, logger: false })
    await c.connect()
    const lock = await c.getMailboxLock("INBOX")
    const out: Buffer[] = []
    try {
      for await (const m of c.fetch("1:*", { uid: true, source: true })) if (m.source) out.push(m.source)
    } catch {
      // empty mailbox
    } finally {
      lock.release()
      await c.logout()
    }
    return Promise.all(out.map((b) => simpleParser(b)))
  }

  beforeAll(async () => {
    for (const email of [agentAddr, aliceAddr]) {
      const r = await fetch(`http://${API}/api/user`, {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify({ email, login: email, password: "pw" }),
      })
      if (!r.ok) throw new Error(`GreenMail user ${email}: ${r.status}`)
    }
    // The agent already has OLD mail before the room is made.
    await aliceSmtp.sendMail({ from: aliceAddr, to: agentAddr, subject: "old", text: "from before the room" })
    // A Sent folder for the APPEND (GreenMail starts with INBOX only), and a label-like folder.
    const c = new ImapFlow({ ...imap, secure: false, auth: { user: agentAddr, pass: "pw" }, logger: false })
    await c.connect()
    await c.mailboxCreate("Sent").catch(() => {})
    await c.mailboxCreate("Clients").catch(() => {})
    await c.logout()

    await connector.openAccount(acc)
    expect(await connector.login("a_it", { kind: "secrets" })).toEqual({ ok: true, value: undefined })
    await until(() => (lastStatus() === "connected" ? true : undefined))
  })

  afterAll(async () => {
    await connector.stop()
    proxy.stop()
    aliceSmtp.close()
    rmSync(scratch, { recursive: true, force: true })
  })

  test("login reports done with a masked address; the room picker lists folders", async () => {
    const done = events.find((e) => e.type === "login" && e.step === "done")
    expect(done).toMatchObject({ address_masked: "ag···@example.test", self_ref: agentAddr })
    const chats = await connector.listChats("a_it")
    if (!chats.ok) throw new Error(chats.message)
    expect(chats.value[0]).toMatchObject({ chat_ref: "INBOX", kind: "anyone" })
    expect(chats.value.find((c) => c.chat_ref === "Clients")).toMatchObject({ kind: "label" })
    expect(chats.value.some((c) => c.chat_ref === "Sent")).toBe(false) // a Sent folder is not a room
  })

  test("history from before the room is not imported", async () => {
    await Bun.sleep(500)
    expect(messages().length).toBe(0)
  })

  let first: InboundRoomMessage
  test("a mail to the Agent's alias arrives over IDLE with addressed_to; its file is fetched on demand", async () => {
    await aliceSmtp.sendMail({
      from: `Alice <${aliceAddr}>`,
      to: `Muxie <${alias}>`,
      envelope: { from: aliceAddr, to: [agentAddr] }, // providers deliver +tags to the base mailbox; GreenMail does not
      subject: "Lunch on Thursday?",
      messageId: `<q1.${tag}@example.test>`,
      text: "Can we do lunch on Thursday?",
      attachments: [{ filename: "menu.txt", content: "soup" }],
    })
    first = await until(() => messages().find((m) => m.ext_id === `<q1.${tag}@example.test>`))
    expect(first.addressed_to).toEqual([alias])
    expect(first.mentions).toEqual([{ ref: alias, is_self: true }])
    expect(first.reply_to).toBeNull()
    expect(first.text).toBe("Subject: Lunch on Thursday?\n\nCan we do lunch on Thursday?")
    expect(first.sender).toEqual({ ref: aliceAddr, name: "Alice", is_self: false })
    expect(first.files.length).toBe(1)
    const f = await connector.fetchFile("a_it", first.files[0]!.ref)
    if (!f.ok) throw new Error(f.message)
    expect(await Bun.file(f.value.path).text()).toBe("soup")
    expect(f.value.name).toBe("menu.txt")
  }, 20_000)

  let sentId = ""
  test("the Agent's reply is threaded, From its alias, with a file, and lands in Sent", async () => {
    const file = join(scratch, "answer.txt")
    writeFileSync(file, "yes")
    const res = await connector.send({
      account: "a_it",
      chat: "INBOX",
      reply_to: first.ext_id,
      text: "Thursday works. 12:30?\n\n— Muxie (AI)",
      files: [{ path: file, kind: "document", name: "answer.txt" }],
      from_alias: alias,
    })
    if (!res.ok) throw new Error(res.message)
    sentId = res.value.ext_id
    let hit
    for (let i = 0; i < 50 && !hit; i++) {
      hit = (await aliceMails()).find((p) => p.messageId === sentId)
      if (!hit) await Bun.sleep(200)
    }
    if (!hit) throw new Error("reply never reached alice")
    expect(hit.inReplyTo).toBe(first.ext_id)
    expect(hit.references).toBe(first.ext_id)
    expect(hit.subject).toBe("Re: Lunch on Thursday?")
    expect(hit.from?.value[0]?.address).toBe(alias)
    expect(hit.replyTo?.value[0]?.address).toBe(alias)
    expect(hit.attachments[0]?.filename).toBe("answer.txt")
    // The Sent copy.
    const c = new ImapFlow({ ...imap, secure: false, auth: { user: agentAddr, pass: "pw" }, logger: false })
    await c.connect()
    const st = await c.status("Sent", { messages: true })
    await c.logout()
    expect(st && st.messages).toBe(1)
  }, 20_000)

  test("a cold mail and a stranger alias are refused", async () => {
    expect(await connector.send({ account: "a_it", chat: "INBOX", text: "hello" })).toMatchObject({ ok: false, code: "unsupported" })
    expect(
      await connector.send({ account: "a_it", chat: "INBOX", text: "x", reply_to: first.ext_id, from_alias: "someone+else@example.test" }),
    ).toMatchObject({ ok: false, code: "unsupported" })
  })

  test("Alice's answer to our mail is a reply to us; a send by thread answers the newest mail", async () => {
    await aliceSmtp.sendMail({
      from: aliceAddr,
      to: agentAddr,
      subject: "Re: Lunch on Thursday?",
      messageId: `<q2.${tag}@example.test>`,
      inReplyTo: sentId,
      references: [first.ext_id, sentId],
      text: "12:30 is perfect.\n\nOn Tue, Muxie wrote:\n> Thursday works. 12:30?",
    })
    const m = await until(() => messages().find((x) => x.ext_id === `<q2.${tag}@example.test>`))
    expect(m.reply_to).toEqual({ ext_id: sentId, sender_is_self: true })
    expect(m.addressed_to).toBeUndefined()
    expect(m.mentions).toEqual([])
    expect(m.thread).toBe(first.thread)
    expect(m.text).toBe("Subject: Re: Lunch on Thursday?\n\n12:30 is perfect.")

    const res = await connector.send({ account: "a_it", chat: "INBOX", thread: first.thread!, text: "See you then.", from_alias: alias })
    if (!res.ok) throw new Error(res.message)
    let hit
    for (let i = 0; i < 50 && !hit; i++) {
      hit = (await aliceMails()).find((p) => p.messageId === res.value.ext_id)
      if (!hit) await Bun.sleep(200)
    }
    expect(hit?.inReplyTo).toBe(`<q2.${tag}@example.test>`)
    expect(hit?.references).toEqual([first.ext_id, sentId, `<q2.${tag}@example.test>`])
  }, 20_000)

  test("a dropped connection reconnects and catches up exactly once", async () => {
    const before = messages().length
    proxy.cut()
    await until(() => (lastStatus() === "reconnecting" ? true : undefined))
    await aliceSmtp.sendMail({ from: aliceAddr, to: agentAddr, subject: "while you were away", text: "missed?" })
    await Bun.sleep(300)
    expect(messages().length).toBe(before)
    proxy.restore()
    await until(() => messages().find((x) => x.text.includes("missed?")), 20_000)
    await until(() => (lastStatus() === "connected" ? true : undefined))
    await Bun.sleep(500)
    expect(messages().filter((x) => x.text.includes("missed?")).length).toBe(1)
  }, 30_000)

  test("after a restart the cursor holds: nothing replayed, new mail still comes", async () => {
    await connector.stop()
    const count = messages().length
    await aliceSmtp.sendMail({ from: aliceAddr, to: agentAddr, subject: "while stopped", text: "during the restart" })
    connector = new EmailConnector(opts)
    connector.on("event", (e) => void events.push(e))
    await connector.openAccount(acc)
    const m = await until(() => messages().slice(count).find((x) => x.text.includes("during the restart")), 15_000)
    expect(m).toBeDefined()
    await Bun.sleep(500)
    // Only the one mail that came while stopped; nothing from before.
    expect(messages().length).toBe(count + 1)
    // Sent ids survived too: a reply to our earlier mail still counts as one.
    await aliceSmtp.sendMail({ from: aliceAddr, to: agentAddr, subject: "Re: x", inReplyTo: sentId, text: "late reply" })
    const late = await until(() => messages().find((x) => x.text.includes("late reply")))
    expect(late.reply_to).toEqual({ ext_id: sentId, sender_is_self: true })
  }, 30_000)

  test("rooms change: a new folder is watched, a removed one is not", async () => {
    await connector.setChats("a_it", ["Clients", "*"])
    await until(() => (lastStatus() === "connected" ? true : undefined))
    const c = new ImapFlow({ ...imap, secure: false, auth: { user: agentAddr, pass: "pw" }, logger: false })
    await c.connect()
    await c.append("Clients", Buffer.from(`From: ${aliceAddr}\r\nTo: ${agentAddr}\r\nSubject: filed\r\nMessage-ID: <cl.${tag}@x>\r\n\r\ninvoice attached\r\n`))
    await c.logout()
    const filed = await until(() => events.find((e) => e.type === "message" && e.chat.ref === "Clients"))
    expect(filed).toMatchObject({ chat: { ref: "Clients", kind: "label" } })
    // Core's generic "*" anyone room reads the Inbox and reports under "*".
    await aliceSmtp.sendMail({ from: aliceAddr, to: agentAddr, subject: "anyone", text: "via star" })
    const star = await until(() => events.find((e) => e.type === "message" && e.message.text.includes("via star")))
    expect(star).toMatchObject({ chat: { ref: "*", kind: "anyone" } })
    await connector.setChats("a_it", ["Clients"])
    await Bun.sleep(300)
    const before = messages().length
    await aliceSmtp.sendMail({ from: aliceAddr, to: agentAddr, subject: "inbox again", text: "not a room any more" })
    await Bun.sleep(1500)
    expect(messages().slice(before).some((m) => m.text.includes("not a room any more"))).toBe(false)
  }, 20_000)

  test("a wrong app password ends in logged_out, with no retry spin; verify explains it", async () => {
    const bad = new EmailConnector(opts)
    const seen: ConnectorEvent[] = []
    bad.on("event", (e) => void seen.push(e))
    await bad.openAccount(account("a_bad", { chats: ["INBOX"], imap_port: imap.port }, "wrong"))
    const s = await until(() => seen.find((e) => e.type === "status" && e.status === "logged_out"))
    expect(s).toMatchObject({ detail: expect.stringContaining("refused") })
    await Bun.sleep(800)
    expect(seen.filter((e) => e.type === "status" && e.status === "reconnecting").length).toBe(0)
    const login = await bad.login("a_bad", { kind: "secrets" })
    expect(login).toMatchObject({ ok: false, code: "logged_out" })
    expect(seen.some((e) => e.type === "login" && e.step === "failed")).toBe(true)
    await bad.stop()
    const v = await verifyAccount(configFrom(account("x", { imap_port: imap.port })))
    expect(v.ok).toBe(true)
  }, 15_000)
})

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
 * Covers: no history import on first start, an alias mention arriving by IDLE,
 * a threaded reply sent by the Agent and received by the other side, that
 * reply's answer recognised as a reply to the Agent, an attachment both ways,
 * the Sent copy, and a dropped connection that reconnects and catches up.
 */

import { afterAll, beforeAll, describe, expect, test } from "bun:test"
import { createTransport } from "nodemailer"
import { mkdtempSync, rmSync, writeFileSync } from "node:fs"
import { tmpdir } from "node:os"
import { join } from "node:path"
import { ImapFlow } from "imapflow"
import { simpleParser } from "mailparser"
import { EmailConnector } from "./connector"
import { MemoryEmailState } from "./state"
import type { EmailAccountConfig, EmailAccountState, EmailInbound } from "./types"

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
  let listener: ReturnType<typeof Bun.listen> | null = null
  const port = 20000 + Math.floor(Math.random() * 20000)
  const up = () => {
    listener = Bun.listen<{ peer?: Sock; buf: Uint8Array[] }>({
      hostname: "127.0.0.1",
      port,
      socket: {
        open(client) {
          client.data = { buf: [] }
          live.add(client as unknown as Sock)
          void Bun.connect<{ peer?: Sock; buf: Uint8Array[] }>({
            ...target,
            socket: {
              open(server) {
                server.data = { peer: client as unknown as Sock, buf: [] }
                client.data.peer = server as unknown as Sock
                live.add(server as unknown as Sock)
                for (const b of client.data.buf) server.write(b)
              },
              data(server, d) { server.data.peer?.write(d) },
              close(server) { server.data.peer?.end(); live.delete(server as unknown as Sock) },
              error(server) { server.data.peer?.end() },
            },
          })
        },
        data(client, d) {
          if (client.data.peer) client.data.peer.write(d)
          else client.data.buf.push(new Uint8Array(d))
        },
        close(client) { client.data.peer?.end(); live.delete(client as unknown as Sock) },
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
  const inbound: EmailInbound[] = []
  const states: EmailAccountState[] = []
  const store = new MemoryEmailState()
  const files = new Map<string, Uint8Array>()
  const scratch = mkdtempSync(join(tmpdir(), "email-it-"))

  const cfg: EmailAccountConfig = {
    id: "acc-it",
    preset: "custom",
    address: agentAddr,
    password: "pw",
    imap: { host: "127.0.0.1", port: proxy.port, secure: false },
    smtp: { ...smtp, secure: false },
    allowPlaintext: true,
  }
  const alice: EmailAccountConfig = { ...cfg, id: "alice", address: aliceAddr, imap: { ...imap, secure: false } }
  const aliceSmtp = createTransport({ ...smtp, secure: false, ignoreTLS: true, auth: { user: aliceAddr, pass: "pw" } })

  const connector = new EmailConnector({
    store,
    putFile: async (f) => {
      const id = `f${files.size + 1}`
      files.set(id, f.bytes)
      return { file_id: id }
    },
    onInbound: (m) => void inbound.push(m),
    onState: (_a, _f, s) => void states.push(s),
    watcher: { backoff: { baseMs: 200, maxMs: 1_000 }, pollMs: 0 },
  })

  async function aliceInbox(): Promise<Array<{ uid: number; source: Buffer }>> {
    const c = new ImapFlow({ ...alice.imap, auth: { user: aliceAddr, pass: "pw" }, logger: false })
    await c.connect()
    const lock = await c.getMailboxLock("INBOX")
    const out: Array<{ uid: number; source: Buffer }> = []
    try {
      for await (const m of c.fetch("1:*", { uid: true, source: true })) if (m.source) out.push({ uid: m.uid, source: m.source })
    } catch {
      // empty mailbox
    } finally {
      lock.release()
      await c.logout()
    }
    return out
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
    // Both mailboxes exist and the agent already has OLD mail before the room is made.
    await aliceSmtp.sendMail({ from: aliceAddr, to: agentAddr, subject: "old", text: "from before the room" })
    await aliceSmtp.sendMail({ from: agentAddr, to: aliceAddr, subject: "hi", text: "make alice's box" })
    // A Sent folder for the APPEND (GreenMail starts with INBOX only).
    const c = new ImapFlow({ ...imap, secure: false, auth: { user: agentAddr, pass: "pw" }, logger: false })
    await c.connect()
    await c.mailboxCreate("Sent").catch(() => {})
    await c.logout()

    await connector.setAccount(cfg, [{ id: "room-it", accountId: cfg.id, folder: "INBOX", aliases: [alias] }])
    await until(() => (states.at(-1)?.state === "connected" ? true : undefined))
  })

  afterAll(async () => {
    await connector.stop()
    proxy.stop()
    aliceSmtp.close()
    rmSync(scratch, { recursive: true, force: true })
  })

  test("history from before the room is not imported", async () => {
    await Bun.sleep(500)
    expect(inbound.length).toBe(0)
  })

  let first: EmailInbound
  test("a mail to the Agent's alias arrives over IDLE as a mention, with its attachment", async () => {
    await aliceSmtp.sendMail({
      from: `Alice <${aliceAddr}>`,
      to: `Muxie <${alias}>`,
      envelope: { from: aliceAddr, to: [agentAddr] }, // providers deliver +tags to the base mailbox; GreenMail does not
      subject: "Lunch on Thursday?",
      messageId: `<q1.${tag}@example.test>`,
      text: "Can we do lunch on Thursday?",
      attachments: [{ filename: "menu.txt", content: "soup" }],
    })
    first = await until(() => inbound.find((m) => m.subject === "Lunch on Thursday?"))
    expect(first.mentionedAlias).toBe(alias)
    expect(first.repliesToOwn).toBe(false)
    expect(first.text).toBe("Can we do lunch on Thursday?")
    expect(first.attachments.length).toBe(1)
    expect(new TextDecoder().decode(files.get(first.attachments[0]!.file_id)!)).toBe("soup")
    expect(first.from.address).toBe(aliceAddr)
  }, 20_000)

  let sentId = ""
  test("the Agent's reply is threaded, sent from its alias, with a file, and lands in Sent", async () => {
    const file = join(scratch, "answer.txt")
    writeFileSync(file, "yes")
    const res = await connector.send({
      accountId: cfg.id,
      roomId: "room-it",
      replyTo: { messageId: first.messageId, references: first.references, subject: first.subject, from: [first.from], replyTo: first.replyTo, to: first.to, cc: first.cc },
      text: "Thursday works. 12:30?",
      files: [{ path: file, name: "answer.txt" }],
      actor: { kind: "agent", alias, name: "Muxie" },
    })
    if (!res.ok) throw new Error(res.error)
    sentId = res.value.messageId
    expect(res.value.sentCopy).toBe("appended")
    const mails = await (async () => {
      const end = Date.now() + 10_000
      for (;;) {
        const all = await aliceInbox()
        const parsed = await Promise.all(all.map((m) => simpleParser(m.source)))
        const hit = parsed.find((p) => p.messageId === sentId)
        if (hit) return hit
        if (Date.now() > end) throw new Error("reply never reached alice")
        await Bun.sleep(200)
      }
    })()
    expect(mails.inReplyTo).toBe(first.messageId)
    expect(mails.references).toBe(first.messageId)
    expect(mails.subject).toBe("Re: Lunch on Thursday?")
    expect(mails.from?.value[0]?.address).toBe(alias)
    expect(mails.attachments[0]?.filename).toBe("answer.txt")
  }, 20_000)

  test("our own reply never comes back as inbound", async () => {
    await Bun.sleep(500)
    expect(inbound.some((m) => m.messageId === sentId)).toBe(false)
  })

  test("Alice's answer to the Agent's mail is a reply to the Agent (no alias needed)", async () => {
    await aliceSmtp.sendMail({
      from: aliceAddr,
      to: agentAddr,
      subject: "Re: Lunch on Thursday?",
      inReplyTo: sentId,
      references: [first.messageId, sentId],
      text: "12:30 is perfect.\n\nOn Tue, Muxie wrote:\n> Thursday works. 12:30?",
    })
    const m = await until(() => inbound.find((x) => x.text === "12:30 is perfect."))
    expect(m.repliesToOwn).toBe(true)
    expect(m.repliesToMessageId).toBe(sentId)
    expect(m.mentionedAlias).toBeUndefined()
    expect(m.threadId).toBe(first.threadId)
  }, 20_000)

  test("a dropped connection reconnects and catches up on mail that came meanwhile", async () => {
    const before = inbound.length
    proxy.cut()
    await until(() => (states.at(-1)?.state === "reconnecting" ? true : undefined))
    await aliceSmtp.sendMail({ from: aliceAddr, to: agentAddr, subject: "while you were away", text: "missed?" })
    await Bun.sleep(300)
    expect(inbound.length).toBe(before)
    proxy.restore()
    const m = await until(() => inbound.find((x) => x.subject === "while you were away"), 20_000)
    expect(m.text).toBe("missed?")
    // Exactly once.
    await Bun.sleep(500)
    expect(inbound.filter((x) => x.subject === "while you were away").length).toBe(1)
  }, 30_000)

  test("a wrong app password stops with auth_failed instead of retrying", async () => {
    const seen: EmailAccountState[] = []
    const bad = new EmailConnector({
      store: new MemoryEmailState(),
      putFile: async () => ({ file_id: "x" }),
      onInbound: () => {},
      onState: (_a, _f, s) => void seen.push(s),
      watcher: { backoff: { baseMs: 100, maxMs: 200 }, pollMs: 0 },
    })
    await bad.setAccount({ ...cfg, id: "bad", password: "wrong", imap: { ...imap, secure: false } }, [
      { id: "r", accountId: "bad", folder: "INBOX", aliases: [] },
    ])
    const s = await until(() => seen.find((x) => x.state === "auth_failed"))
    expect(s.state).toBe("auth_failed")
    await Bun.sleep(600)
    expect(seen.filter((x) => x.state === "reconnecting").length).toBe(0)
    await bad.stop()
    const v = await EmailConnector.verify({ ...cfg, password: "wrong", imap: { ...imap, secure: false } })
    expect(v.ok).toBe(false)
    if (!v.ok) expect(v.error).toMatch(/refused the login/)
  })

  test("verify lists folders for the room picker", async () => {
    const v = await EmailConnector.verify({ ...cfg, imap: { ...imap, secure: false } })
    if (!v.ok) throw new Error(v.error)
    expect(v.value.folders[0]?.path).toBe("INBOX")
    expect(v.value.folders.some((f) => f.path === "Sent")).toBe(true)
  })
})

import { describe, expect, test } from "bun:test"
import MailComposer from "nodemailer/lib/mail-composer"
import { aliasTagFor, isAlias, isOwnMailbox, mailboxOf, mentionedAlias, plusAlias, replyRecipients } from "./address"
import { bodyForAgent, htmlToText, stripQuoted } from "./body"
import { parseMail, type ParseContext } from "./parse"
import { EMAIL_PRESETS, presetForAddress } from "./presets"
import { buildReply, sendReply } from "./sender"
import { EmailStore } from "./store"
import { messageIds, parentIds, replyHeaders, replySubject, threadKey } from "./threading"
import type { EmailAccountConfig, EmailSendRequest } from "./types"
import { configFrom, decodeFileRef, EmailConnector, encodeFileRef, maskAddress, toInbound } from "./connector"
import { mkdtempSync, rmSync } from "node:fs"
import { tmpdir } from "node:os"
import { join } from "node:path"
import { simpleParser } from "mailparser"

function raw(opts: ConstructorParameters<typeof MailComposer>[0]): Promise<Buffer> {
  return new Promise((res, rej) => new MailComposer(opts).compile().build((e, m) => (e ? rej(e) : res(m))))
}

const account: EmailAccountConfig = {
  id: "acc1",
  preset: "gmail",
  address: "ahmet.dok@gmail.com",
  password: "x",
  imap: EMAIL_PRESETS.gmail.imap,
  smtp: EMAIL_PRESETS.gmail.smtp,
}

function ctx(over: Partial<ParseContext> = {}): ParseContext {
  return { accountAddress: account.address, folder: "INBOX", uid: 7, uidValidity: "1", wasSent: () => false, ...over }
}

describe("address", () => {
  test("plus alias from an Agent name", () => {
    expect(aliasTagFor("Müxie the Agent!")).toBe("muxie-the-agent")
    expect(plusAlias("Ahmet@Example.com", "Muxie")).toBe("ahmet+muxie@example.com")
    expect(() => plusAlias("a@b.c", "!!!")).toThrow()
  })

  test("alias match is case-insensitive and Gmail-dot-blind, but the tag must match", () => {
    expect(isAlias("Ahmet.Dok+MUXIE@googlemail.com", "ahmetdok+muxie@gmail.com")).toBe(true)
    expect(isAlias("ahmetdok+other@gmail.com", "ahmetdok+muxie@gmail.com")).toBe(false)
    expect(isAlias("ahmetdok@gmail.com", "ahmetdok+muxie@gmail.com")).toBe(false)
    // Dots matter outside Gmail.
    expect(isAlias("a.b+x@fastmail.com", "ab+x@fastmail.com")).toBe(false)
    expect(mailboxOf("A.B+tag@GMAIL.com")).toBe("ab@gmail.com")
    expect(isOwnMailbox("ahmet.dok+anything@gmail.com", "ahmetdok@gmail.com")).toBe(true)
  })

  test("mention: alias in To or Cc", () => {
    const aliases = ["me+bot@x.io"]
    expect(mentionedAlias([{ address: "a@x.io" }, { address: "ME+BOT@x.io" }], aliases)).toBe("me+bot@x.io")
    expect(mentionedAlias([{ address: "me@x.io" }], aliases)).toBeUndefined()
  })

  test("reply-all drops every alias of our own mailbox and dedupes", () => {
    const r = replyRecipients(
      {
        from: [{ address: "alice@a.com", name: "Alice" }],
        replyTo: [],
        to: [{ address: "me+bot@x.io" }, { address: "bob@b.com" }],
        cc: [{ address: "me@x.io" }, { address: "ALICE@a.com" }, { address: "carol@c.com" }],
      },
      "me@x.io",
    )
    expect(r.to.map((a) => a.address)).toEqual(["alice@a.com"])
    expect(r.cc.map((a) => a.address)).toEqual(["bob@b.com", "carol@c.com"])
  })

  test("reply to our own mail goes to its original recipients; Reply-To wins", () => {
    const own = replyRecipients({ from: [{ address: "me+bot@x.io" }], replyTo: [], to: [{ address: "z@z.com" }], cc: [] }, "me@x.io")
    expect(own.to.map((a) => a.address)).toEqual(["z@z.com"])
    const rt = replyRecipients({ from: [{ address: "noreply@shop.com" }], replyTo: [{ address: "help@shop.com" }], to: [{ address: "me@x.io" }], cc: [] }, "me@x.io")
    expect(rt.to.map((a) => a.address)).toEqual(["help@shop.com"])
  })
})

describe("threading", () => {
  test("ids are extracted in order and deduped", () => {
    expect(messageIds("<a@x> <b@y>\r\n <a@x>")).toEqual(["<a@x>", "<b@y>"])
    expect(messageIds("bare@id.com")).toEqual(["<bare@id.com>"])
    expect(messageIds(undefined)).toEqual([])
  })

  test("reply headers chain References and cap them keeping the root", () => {
    const h = replyHeaders({ messageId: "<p@x>", references: ["<r@x>", "<q@x>"] })
    expect(h).toEqual({ inReplyTo: "<p@x>", references: ["<r@x>", "<q@x>", "<p@x>"] })
    const long = Array.from({ length: 30 }, (_, i) => `<${i}@x>`)
    const capped = replyHeaders({ messageId: "<last@x>", references: long }).references
    expect(capped.length).toBe(20)
    expect(capped[0]).toBe("<0@x>")
    expect(capped.at(-1)).toBe("<last@x>")
  })

  test("subjects", () => {
    expect(replySubject("Hello")).toBe("Re: Hello")
    expect(replySubject("RE: Hello")).toBe("RE: Hello")
    expect(replySubject("Ynt: Merhaba")).toBe("Ynt: Merhaba")
    expect(replySubject("")).toBe("Re:")
    expect(replySubject("Reading list")).toBe("Re: Reading list")
  })

  test("thread key prefers Gmail's thread id, then the References root", () => {
    expect(threadKey({ gmailThreadId: "123", references: ["<r@x>"], uidFallback: "u" })).toBe("gm:123")
    expect(threadKey({ references: ["<r@x>", "<s@x>"], inReplyTo: "<s@x>", messageId: "<t@x>", uidFallback: "u" })).toBe("id:<r@x>")
    expect(threadKey({ references: [], messageId: "<t@x>", uidFallback: "u" })).toBe("id:<t@x>")
    expect(parentIds({ inReplyTo: "<c@x>", references: ["<a@x>", "<b@x>", "<c@x>"] })).toEqual(["<c@x>", "<b@x>", "<a@x>"])
  })
})

describe("body", () => {
  test("cuts a Gmail attribution and the quote under it", () => {
    const t = "Sounds good, Thursday works.\n\nOn Mon, 1 Dec 2026 at 10:00, Bob <bob@b.com> wrote:\n> Can we meet?\n> Bob"
    expect(stripQuoted(t)).toBe("Sounds good, Thursday works.")
  })

  test("cuts a wrapped attribution, Turkish Gmail, Outlook header block and signature", () => {
    expect(stripQuoted("Yes.\n\nOn Mon, 1 Dec 2026 at 10:00, Bob Long Name\n<bob@b.com> wrote:\n> q")).toBe("Yes.")
    expect(stripQuoted("Tamam.\n\n1 Ara 2026 Pzt, 10:00 tarihinde Bob <b@b.com> şunu yazdı:\n> q")).toBe("Tamam.")
    expect(stripQuoted("Fine.\n\nFrom: Bob <b@b.com>\nSent: Monday\nTo: me\n\nold")).toBe("Fine.")
    expect(stripQuoted("Hi\n-- \nAhmet\nCEO")).toBe("Hi")
  })

  test("keeps inline quotes that are answered below them", () => {
    const t = "> Can you do Thursday?\nYes, at 3.\n> And the deck?\nAttached."
    expect(stripQuoted(t)).toBe(t)
  })

  test("HTML-only mail: converted, Gmail quote skipped, links kept", () => {
    const html = `<div>Hello <b>there</b>, see <a href="https://x.io/a">the doc</a>.</div><div class="gmail_quote">On … wrote:<blockquote>old</blockquote></div>`
    const out = htmlToText(html)
    expect(out).toContain("Hello there, see the doc [https://x.io/a].")
    expect(out).not.toContain("old")
  })

  test("never empties a mail: all-quote falls back to the full text", () => {
    const r = bodyForAgent({ text: "> only a quote\n> here" })
    expect(r.text).toBe("> only a quote\n> here")
    expect(r.quoted_cut).toBe(false)
  })
})

describe("parseMail", () => {
  test("alias in Cc is addressed_to, reply to own mail via In-Reply-To, attachment listed, quote cut", async () => {
    const src = await raw({
      from: "Alice <alice@a.com>",
      to: "Bob <bob@b.com>",
      cc: "Muxie <ahmet.dok+muxie@gmail.com>",
      subject: "Re: plan",
      messageId: "<m2@a.com>",
      inReplyTo: "<sm.1@gmail.com>",
      references: "<root@a.com> <sm.1@gmail.com>",
      text: "Agreed.\n\nOn Tue, Muxie wrote:\n> plan",
      attachments: [{ filename: "notes.txt", content: "hello", contentType: "text/plain" }],
    })
    const m = await parseMail(src, ctx({ wasSent: (id) => id === "<sm.1@gmail.com>" }))
    expect(m.addressedTo).toEqual(["ahmet.dok+muxie@gmail.com"])
    expect(m.repliesToOwn).toBe("<sm.1@gmail.com>")
    expect(m.threadId).toBe("id:<root@a.com>")
    expect(m.text).toBe("Agreed.")
    expect(m.quotedCut).toBe(true)
    expect(m.attachments).toEqual([{ index: 0, kind: "document", mime: "text/plain", size: 5, name: "notes.txt" }])
    const ev = toInbound(m)
    expect(ev.addressed_to).toEqual(["ahmet.dok+muxie@gmail.com"])
    expect(ev.reply_to).toEqual({ ext_id: "<sm.1@gmail.com>", sender_is_self: true })
    expect(ev.mentions).toEqual([{ ref: "ahmet.dok+muxie@gmail.com", is_self: true }])
    expect(ev.text).toBe("Agreed.")
    expect(ev.subject).toBe("Re: plan")
    expect(decodeFileRef(ev.files[0]!.ref)).toEqual({ folder: "INBOX", uidValidity: "1", uid: 7, index: 0 })
    expect(m.from).toEqual({ address: "alice@a.com", name: "Alice" })
    expect(m.fromSelf).toBe(false)
    expect(m.automated).toBe(false)
  })

  test("the Agent's name in the body is NOT a mention; a reply deeper in References is not a reply to the Agent", async () => {
    const src = await raw({
      from: "bob@b.com",
      to: "ahmet.dok@gmail.com",
      subject: "hey",
      messageId: "<m3@b.com>",
      inReplyTo: "<alice@a.com>",
      references: "<sm.1@gmail.com> <alice@a.com>",
      text: "Muxie, can you look?",
    })
    const m = await parseMail(src, ctx({ wasSent: (id) => id === "<sm.1@gmail.com>" }))
    expect(m.addressedTo).toEqual([]) // the bare account address is the owner's, not an Agent's
    expect(m.repliesToOwn).toBeUndefined()
    expect(toInbound(m).reply_to).toEqual({ ext_id: "<alice@a.com>", sender_is_self: false })
  })

  test("References alone count when In-Reply-To is missing", async () => {
    const src = await raw({ from: "bob@b.com", to: "x@y.z", subject: "s", references: "<root@x> <sm.9@gmail.com>", text: "ok" })
    const m = await parseMail(src, ctx({ wasSent: (id) => id === "<sm.9@gmail.com>" }))
    expect(m.repliesToOwn).toBe("<sm.9@gmail.com>")
  })

  test("automated mail is flagged; the owner's own mail is fromSelf; Gmail thread id used", async () => {
    const list = await raw({ from: "news@list.org", to: "x@y.z", subject: "digest", text: "x", headers: { "List-Id": "<l.list.org>" } })
    expect((await parseMail(list, ctx())).automated).toBe(true)
    expect(toInbound(await parseMail(list, ctx())).sender.is_bot).toBe(true)
    const auto = await raw({ from: "a@b.c", to: "x@y.z", subject: "ooo", text: "x", headers: { "Auto-Submitted": "auto-replied" } })
    expect((await parseMail(auto, ctx())).automated).toBe(true)
    const own = await raw({ from: "Ahmet.Dok@gmail.com", to: "z@z.com", subject: "s", text: "x" })
    const m = await parseMail(own, ctx({ gmailThreadId: "1777" }))
    expect(m.fromSelf).toBe(true)
    expect(m.threadId).toBe("gm:1777")
  })

  test("HTML-only body and a mail with no Message-ID", async () => {
    const src = Buffer.from(
      "From: a@b.c\r\nTo: x@y.z\r\nSubject: h\r\nContent-Type: text/html; charset=utf-8\r\n\r\n<p>Hi <i>you</i></p><blockquote type=\"cite\">old</blockquote>\r\n",
    )
    const m = await parseMail(src, ctx())
    expect(m.text).toBe("Hi you")
    expect(m.messageId).toBe("<7.1@INBOX.supermux.invalid>")
    expect(toInbound(m).reply_to).toBeNull()
  })
})

describe("sender", () => {
  const parent = {
    messageId: "<m2@a.com>",
    references: ["<root@a.com>"],
    subject: "plan",
    from: [{ address: "alice@a.com", name: "Alice" }],
    replyTo: [],
    to: [{ address: "ahmet.dok+muxie@gmail.com" }, { address: "bob@b.com" }],
    cc: [],
  }
  const req: EmailSendRequest = {
    parent,
    text: "Thursday at 3 works.\n\n— Muxie (AI)",
    fromAlias: "ahmet.dok+muxie@gmail.com",
    fromName: "Muxie",
  }

  test("a reply carries threading headers, the alias as From and Reply-To, and Auto-Submitted", async () => {
    const built = await buildReply(account, req)
    const p = await simpleParser(built.raw)
    expect(p.inReplyTo).toBe("<m2@a.com>")
    expect(p.references).toEqual(["<root@a.com>", "<m2@a.com>"])
    expect(p.subject).toBe("Re: plan")
    expect(p.from?.value[0]?.address).toBe("ahmet.dok+muxie@gmail.com")
    expect(p.replyTo?.value[0]?.address).toBe("ahmet.dok+muxie@gmail.com")
    expect(p.headers.get("auto-submitted")).toBe("auto-replied")
    expect(p.messageId).toBe(built.messageId)
    expect(p.text).toContain("Thursday at 3 works.\n\n— Muxie (AI)")
    expect(built.envelope).toEqual({ from: "ahmet.dok@gmail.com", to: ["alice@a.com", "bob@b.com"] })
  })

  test("the owner sends From the account address, with no Auto-Submitted", async () => {
    const built = await buildReply(account, { parent, text: "ok" })
    const p = await simpleParser(built.raw)
    expect(p.from?.value[0]?.address).toBe("ahmet.dok@gmail.com")
    expect(p.headers.has("auto-submitted")).toBe(false)
  })

  test("Gmail saves Sent itself; another provider gets an APPEND, and its failure never fails the send", async () => {
    let appended = 0
    const sent: unknown[] = []
    const transport = () => ({ sendMail: async (m: unknown) => void sent.push(m) })
    const gm = await sendReply(account, req, { transport, appendSent: async () => (appended++, true) })
    expect(gm.sentCopy).toBe("server")
    expect(appended).toBe(0)
    const fm: EmailAccountConfig = { ...account, preset: "fastmail", address: "me@fastmail.com" }
    const fmReq = { parent, text: "x" }
    expect((await sendReply(fm, fmReq, { transport, appendSent: async () => (appended++, true) })).sentCopy).toBe("appended")
    expect((await sendReply(fm, fmReq, { transport, appendSent: async () => { throw new Error("x") } })).sentCopy).toBe("none")
    expect(sent.length).toBe(3)
  })

  test("nobody to reply to is an error", async () => {
    await expect(
      buildReply(account, { ...req, parent: { ...parent, from: [{ address: "ahmet.dok@gmail.com" }], to: [], cc: [] } }),
    ).rejects.toThrow(/no one to reply to/)
  })
})

describe("connector", () => {
  const dirs: string[] = []
  const acc = (over: Record<string, unknown> = {}, secrets: Record<string, string> = { app_password: "abcd efgh ijkl mnop" }) => {
    const data_dir = mkdtempSync(join(tmpdir(), "email-unit-"))
    dirs.push(data_dir)
    return { id: "a_1", how: "imap" as const, config: { address: "Ahmet.Dok@gmail.com", ...over }, secrets, data_dir }
  }
  const cleanup = () => dirs.splice(0).forEach((d) => rmSync(d, { recursive: true, force: true }))

  test("config: preset from the domain, password spaces removed, custom needs hosts", () => {
    const c = configFrom(acc())
    expect(c.preset).toBe("gmail")
    expect(c.address).toBe("ahmet.dok@gmail.com")
    expect(c.password).toBe("abcdefghijklmnop")
    expect(c.imap).toEqual({ host: "imap.gmail.com", port: 993, secure: true })
    expect(() => configFrom(acc({ address: "me@acme.io" }))).toThrow(/imap_host/)
    expect(configFrom(acc({ address: "me@acme.io", imap_host: "i.acme.io", smtp_host: "s.acme.io" })).smtp).toEqual({ host: "s.acme.io", port: 465, secure: true })
    expect(configFrom(acc({}, { password: "pw" })).password).toBe("pw") // Core's add-account form names it "password"
    const custom = configFrom(acc({ address: "me@acme.io", imap_host: "mail.acme.io", imap_port: "993", smtp_host: "mail.acme.io", smtp_port: 587 }))
    expect(custom.imap.secure).toBe(true)
    expect(custom.smtp.secure).toBe(false)
    expect(() => configFrom(acc({ address: "nope" }))).toThrow()
    cleanup()
  })

  test("capabilities: no edit, delete or react; those report unsupported", async () => {
    const c = new EmailConnector()
    expect(c.capabilities("a_1").edit.supported).toBe(false)
    expect(c.capabilities("a_1").delete.supported).toBe(false)
    expect(c.capabilities("a_1").react).toBe(false)
    expect(await c.edit()).toMatchObject({ ok: false, code: "unsupported" })
    expect(await c.delete()).toMatchObject({ ok: false, code: "unsupported" })
    expect(await c.react()).toMatchObject({ ok: false, code: "unsupported" })
    expect(await c.login("a_1", { kind: "qr" })).toMatchObject({ ok: false, code: "unsupported" })
  })

  test("Outlook.com opens as an error explaining the sign-in, and never connects", async () => {
    const c = new EmailConnector()
    const events: unknown[] = []
    c.on("event", (e) => events.push(e))
    await c.openAccount(acc({ address: "a@outlook.com" }))
    expect(events).toEqual([{ type: "status", account: "a_1", status: "error", detail: expect.stringContaining("sign-in") }])
    await c.stop()
    cleanup()
  })

  test("send: never a cold mail, unknown parent is not_found, alias must be ours", async () => {
    const sent: unknown[] = []
    const c = new EmailConnector({ send: { transport: () => ({ sendMail: async (m) => void sent.push(m) }), appendSent: async () => true } })
    const a = acc({ chats: [] })
    // No chats: no watcher, only a background health check that fails quietly here.
    await c.openAccount({ ...a, config: { ...a.config, imap_host: "127.0.0.1", imap_port: 1 } })
    expect(await c.send({ account: "a_1", chat: "INBOX", text: "hi" })).toMatchObject({ ok: false, code: "unsupported" })
    expect(await c.send({ account: "a_1", chat: "INBOX", text: "hi", reply_to: "<nope@x>" })).toMatchObject({ ok: false, code: "not_found" })
    expect(await c.send({ account: "nope", chat: "INBOX", text: "hi" })).toMatchObject({ ok: false, code: "not_found" })
    expect(sent.length).toBe(0)
    await c.stop()
    cleanup()
  })

  test("helpers", () => {
    expect(presetForAddress("x@googlemail.com")).toBe("gmail")
    expect(presetForAddress("x@me.com")).toBe("icloud")
    expect(presetForAddress("x@hotmail.com")).toBe("outlook")
    expect(presetForAddress("x@acme.io")).toBe("custom")
    expect(maskAddress("ahmet.dok@gmail.com")).toBe("ah···@gmail.com")
    const ref = encodeFileRef({ folder: "Clients/Ä", uidValidity: "42", uid: 9, index: 1 })
    expect(decodeFileRef(ref)).toEqual({ folder: "Clients/Ä", uidValidity: "42", uid: 9, index: 1 })
    expect(decodeFileRef("tg:123")).toBeUndefined()
    expect(decodeFileRef("em1.!!!")).toBeUndefined()
  })

  test("store: sent ids, cursors, mails by thread, prune", () => {
    const s = new EmailStore(":memory:")
    s.rememberSent("a", "<x@y>", { ts: new Date().toISOString() })
    expect(s.wasSent("a", "<x@y>")).toBe(true)
    expect(s.wasSent("a", "<z@y>")).toBe(false)
    s.setCursor("a", "INBOX", { uidValidity: "9", lastUid: 4 })
    s.setCursor("a", "INBOX", { uidValidity: "9", lastUid: 5 })
    expect(s.getCursor("a", "INBOX")).toEqual({ uidValidity: "9", lastUid: 5 })
    const base = { folder: "INBOX", thread: "id:<r>", subject: "s", from: [{ address: "b@b.com" }], replyTo: [], to: [], cc: [], references: [] }
    s.rememberMail({ ...base, messageId: "<1>", at: "2026-12-01T10:00:00.500Z" })
    // Seen later but its Date header is earlier (second precision, clock drift): still the newest.
    s.rememberMail({ ...base, messageId: "<2>", at: "2026-12-01T10:00:00.000Z" })
    expect(s.latestInThread("id:<r>")?.messageId).toBe("<2>")
    expect(s.latestInThread("id:<r>", "Other")).toBeUndefined()
    expect(s.getMail("<1>")?.from).toEqual([{ address: "b@b.com" }])
    s.rememberSent("a", "<old@y>", { ts: "2020-01-01T00:00:00Z" })
    s.prune(Date.parse("2026-12-02T00:00:00Z"))
    expect(s.wasSent("a", "<old@y>")).toBe(false)
    expect(s.getMail("<2>")).toBeDefined()
    s.close()
  })
})

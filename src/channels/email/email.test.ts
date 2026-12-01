import { describe, expect, test } from "bun:test"
import MailComposer from "nodemailer/lib/mail-composer"
import { aliasTagFor, isAlias, isOwnMailbox, mailboxOf, mentionedAlias, plusAlias, replyRecipients } from "./address"
import { bodyForAgent, htmlToText, stripQuoted } from "./body"
import { parseMail, type ParseContext } from "./parse"
import { EMAIL_PRESETS, presetForAddress } from "./presets"
import { buildReply, sendReply } from "./sender"
import { MemoryEmailState } from "./state"
import { messageIds, parentIds, replyHeaders, replySubject, threadKey } from "./threading"
import type { EmailAccountConfig, EmailSendRequest } from "./types"
import { EmailConnector } from "./connector"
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
  const files: unknown[] = []
  return {
    accountId: "acc1",
    accountAddress: account.address,
    roomId: "room1",
    folder: "INBOX",
    uid: 7,
    uidValidity: "1",
    aliases: ["ahmet.dok+muxie@gmail.com"],
    wasSent: () => false,
    putFile: async (f) => {
      files.push(f)
      return { file_id: `f${files.length}` }
    },
    ...over,
  }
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
  test("mention by alias in Cc, reply to own mail via In-Reply-To, attachment stored, quote cut", async () => {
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
    expect(m.mentionedAlias).toBe("ahmet.dok+muxie@gmail.com")
    expect(m.repliesToOwn).toBe(true)
    expect(m.repliesToMessageId).toBe("<sm.1@gmail.com>")
    expect(m.threadId).toBe("id:<root@a.com>")
    expect(m.text).toBe("Agreed.")
    expect(m.quotedCut).toBe(true)
    expect(m.attachments).toEqual([{ file_id: "f1", kind: "document", mime: "text/plain", size: 5, name: "notes.txt" }])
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
    expect(m.mentionedAlias).toBeUndefined()
    expect(m.repliesToOwn).toBe(false)
  })

  test("References alone count when In-Reply-To is missing", async () => {
    const src = await raw({ from: "bob@b.com", to: "x@y.z", subject: "s", references: "<root@x> <sm.9@gmail.com>", text: "ok" })
    const m = await parseMail(src, ctx({ wasSent: (id) => id === "<sm.9@gmail.com>" }))
    expect(m.repliesToOwn).toBe(true)
  })

  test("automated mail is flagged; the owner's own mail is fromSelf; Gmail thread id used", async () => {
    const list = await raw({ from: "news@list.org", to: "x@y.z", subject: "digest", text: "x", headers: { "List-Id": "<l.list.org>" } })
    expect((await parseMail(list, ctx())).automated).toBe(true)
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
    accountId: "acc1",
    roomId: "room1",
    replyTo: parent,
    text: "Thursday at 3 works.",
    actor: { kind: "agent", alias: "ahmet.dok+muxie@gmail.com", name: "Muxie" },
  }

  test("a reply carries threading headers, the alias as From and Reply-To, and Auto-Submitted", async () => {
    const built = await buildReply(account, req, { signature: "Muxie · an AI agent" })
    const p = await simpleParser(built.raw)
    expect(p.inReplyTo).toBe("<m2@a.com>")
    expect(p.references).toEqual(["<root@a.com>", "<m2@a.com>"])
    expect(p.subject).toBe("Re: plan")
    expect(p.from?.value[0]?.address).toBe("ahmet.dok+muxie@gmail.com")
    expect(p.replyTo?.value[0]?.address).toBe("ahmet.dok+muxie@gmail.com")
    expect(p.headers.get("auto-submitted")).toBe("auto-replied")
    expect(p.messageId).toBe(built.messageId)
    expect(p.text).toContain("Thursday at 3 works.\n\n-- \nMuxie · an AI agent")
    expect(built.envelope).toEqual({ from: "ahmet.dok@gmail.com", to: ["alice@a.com", "bob@b.com"] })
  })

  test("the owner sends From the account address, with no Auto-Submitted", async () => {
    const built = await buildReply(account, { ...req, actor: { kind: "owner", name: "Ahmet" } })
    const p = await simpleParser(built.raw)
    expect(p.from?.value[0]?.address).toBe("ahmet.dok@gmail.com")
    expect(p.headers.has("auto-submitted")).toBe(false)
  })

  test("Gmail saves Sent itself; another provider gets an APPEND, and its failure never fails the send", async () => {
    let appended = 0
    const sent: unknown[] = []
    const transport = () => ({ sendMail: async (m: unknown) => void sent.push(m) })
    const gm = await sendReply(account, req, {}, { transport, appendSent: async () => (appended++, true) })
    expect(gm.sentCopy).toBe("server")
    expect(appended).toBe(0)
    const fm: EmailAccountConfig = { ...account, preset: "fastmail", address: "me@fastmail.com" }
    const fmReq = { ...req, actor: { kind: "owner" as const } }
    expect((await sendReply(fm, fmReq, {}, { transport, appendSent: async () => (appended++, true) })).sentCopy).toBe("appended")
    expect((await sendReply(fm, fmReq, {}, { transport, appendSent: async () => { throw new Error("x") } })).sentCopy).toBe("none")
    expect(sent.length).toBe(3)
  })

  test("nobody to reply to is an error", async () => {
    await expect(
      buildReply(account, { ...req, replyTo: { ...parent, from: [{ address: "ahmet.dok@gmail.com" }], to: [], cc: [] } }),
    ).rejects.toThrow(/no one to reply to/)
  })
})

describe("connector", () => {
  const mk = () => {
    const store = new MemoryEmailState()
    const c = new EmailConnector({ store, putFile: async () => ({ file_id: "f" }), onInbound: () => {} })
    return { c, store }
  }

  test("capabilities: no edit, delete or react; edit/delete/react report failure", async () => {
    const { c } = mk()
    expect(c.capabilities.supportsEdit).toBe(false)
    expect(c.capabilities.requiresReplyTarget).toBe(true)
    expect((await c.edit()).ok).toBe(false)
    expect((await c.delete()).ok).toBe(false)
    expect((await c.react()).ok).toBe(false)
  })

  test("Outlook.com is refused up front, and verify explains why", async () => {
    const { c } = mk()
    const ol: EmailAccountConfig = { ...account, preset: "outlook", address: "a@outlook.com", imap: EMAIL_PRESETS.outlook.imap, smtp: EMAIL_PRESETS.outlook.smtp }
    await expect(c.setAccount(ol, [])).rejects.toThrow(/sign-in/)
    const v = await EmailConnector.verify(ol)
    expect(v.ok).toBe(false)
  })

  test("an Agent can only send from its own room's alias", async () => {
    const { c } = mk()
    // No watchers start without rooms.
    await c.setAccount(account, [])
    const r = await c.send({
      accountId: "acc1",
      roomId: "nope",
      replyTo: { references: [], subject: "", from: [], replyTo: [], to: [], cc: [] },
      text: "x",
      actor: { kind: "agent", alias: "ahmet.dok+muxie@gmail.com" },
    })
    expect(r.ok).toBe(false)
    await c.stop()
  })

  test("presets", () => {
    expect(presetForAddress("x@googlemail.com")).toBe("gmail")
    expect(presetForAddress("x@me.com")).toBe("icloud")
    expect(presetForAddress("x@hotmail.com")).toBe("outlook")
    expect(presetForAddress("x@acme.io")).toBe("custom")
  })

  test("state: sent ids and cursors", () => {
    const s = new MemoryEmailState()
    s.rememberSent("a", "<x@y>", { roomId: "r", ts: new Date().toISOString() })
    expect(s.wasSent("a", "<x@y>")).toBe(true)
    expect(s.wasSent("b", "<x@y>")).toBe(false)
    s.rememberSent("a", "<old@y>", { roomId: "r", ts: "2020-01-01T00:00:00Z" })
    expect(s.wasSent("a", "<old@y>")).toBe(false)
    s.setCursor("a", "INBOX", { uidValidity: "9", lastUid: 4 })
    expect(s.getCursor("a", "INBOX")).toEqual({ uidValidity: "9", lastUid: 4 })
    s.dropAccount("a")
    expect(s.getCursor("a", "INBOX")).toBeUndefined()
  })
})

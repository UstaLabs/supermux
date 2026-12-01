/**
 * Sending: SMTP for delivery, and a copy in the mailbox's Sent folder so the
 * owner sees what went out from any mail client.
 *
 * The message is built once (MailComposer) and the SAME bytes are sent and
 * appended, so the Sent copy is exactly what the recipients got.
 *
 * Email only ever REPLIES: a send needs a parent mail. The Agent never starts a
 * conversation with an address (the no-cold-messages rule).
 */

import { createTransport } from "nodemailer"
import MailComposer from "nodemailer/lib/mail-composer"
import type SMTPTransport from "nodemailer/lib/smtp-transport"
import { formatAddress, replyRecipients, type MailAddress } from "./address"
import { withImap } from "./imap"
import { EMAIL_PRESETS, loginFor } from "./presets"
import { newMessageId, replyHeaders, replySubject } from "./threading"
import type { EmailAccountConfig, EmailSendRequest, EmailSendResult } from "./types"

const LOOPBACK = new Set(["127.0.0.1", "::1", "localhost"])

export function smtpOptions(cfg: EmailAccountConfig): SMTPTransport.Options {
  if (cfg.allowPlaintext && !LOOPBACK.has(cfg.smtp.host)) {
    throw new Error("plaintext SMTP is allowed only on loopback (a local test server)")
  }
  return {
    host: cfg.smtp.host,
    port: cfg.smtp.port,
    secure: cfg.smtp.secure,
    requireTLS: !cfg.smtp.secure && !cfg.allowPlaintext,
    ignoreTLS: !!cfg.allowPlaintext && !cfg.smtp.secure,
    auth: { user: loginFor(cfg), pass: cfg.password },
    connectionTimeout: 30_000,
    greetingTimeout: 20_000,
    socketTimeout: 60_000,
    name: "supermux.local",
    ...(cfg.allowSelfSigned ? { tls: { rejectUnauthorized: false } } : {}),
  }
}

export interface BuiltMail {
  raw: Buffer
  messageId: string
  envelope: { from: string; to: string[] }
  to: MailAddress[]
  cc: MailAddress[]
  subject: string
  references: string[]
}

/** Build the reply. Throws when it has nobody to go to. */
export async function buildReply(cfg: EmailAccountConfig, req: EmailSendRequest, opts: { signature?: string } = {}): Promise<BuiltMail> {
  const { to, cc } = replyRecipients(req.replyTo, cfg.address)
  if (to.length === 0 && cc.length === 0) throw new Error("email: this mail has no one to reply to")

  const fromAddress = req.actor.kind === "agent" ? req.actor.alias : cfg.address
  const fromName = req.actor.kind === "agent" ? req.actor.name : req.actor.name ?? cfg.displayName
  const from: MailAddress = { address: fromAddress, ...(fromName ? { name: fromName } : {}) }
  const messageId = newMessageId(fromAddress)
  const { inReplyTo, references } = replyHeaders(req.replyTo)
  const subject = replySubject(req.replyTo.subject)
  const text = opts.signature ? `${req.text.trimEnd()}\n\n-- \n${opts.signature}\n` : req.text

  const headers: Record<string, string> = { "X-Mailer": "supermux" }
  // An Agent's mail is an automatic response (RFC 3834): other auto-responders must not answer it.
  if (req.actor.kind === "agent") headers["Auto-Submitted"] = "auto-replied"

  const composer = new MailComposer({
    from: formatAddress(from),
    // Replies come back to the Agent's alias even if the provider rewrites From to the account.
    ...(req.actor.kind === "agent" ? { replyTo: formatAddress(from) } : {}),
    to: to.map(formatAddress),
    ...(cc.length ? { cc: cc.map(formatAddress) } : {}),
    subject,
    messageId,
    ...(inReplyTo ? { inReplyTo } : {}),
    ...(references.length ? { references: references.join(" ") } : {}),
    date: new Date(),
    text,
    headers,
    attachments: (req.files ?? []).map((f) => ({
      path: f.path,
      ...(f.name ? { filename: f.name } : {}),
      ...(f.mime ? { contentType: f.mime } : {}),
    })),
  })
  const raw: Buffer = await new Promise((resolve, reject) =>
    composer.compile().build((err, msg) => (err ? reject(err) : resolve(msg))),
  )
  return {
    raw,
    messageId,
    envelope: { from: cfg.address, to: [...to, ...cc].map((a) => a.address) },
    to,
    cc,
    subject,
    references: inReplyTo ? references : [],
  }
}

export interface SendDeps {
  /** Overridable for tests. */
  transport?: (cfg: EmailAccountConfig) => { sendMail: (m: { envelope: { from: string; to: string[] }; raw: Buffer }) => Promise<unknown>; close?: () => void }
  appendSent?: (cfg: EmailAccountConfig, raw: Buffer) => Promise<boolean>
}

export async function sendReply(
  cfg: EmailAccountConfig,
  req: EmailSendRequest,
  opts: { signature?: string } = {},
  deps: SendDeps = {},
): Promise<EmailSendResult> {
  const built = await buildReply(cfg, req, opts)
  const t = deps.transport ? deps.transport(cfg) : createTransport(smtpOptions(cfg))
  try {
    await t.sendMail({ envelope: built.envelope, raw: built.raw })
  } finally {
    t.close?.()
  }

  let sentCopy: EmailSendResult["sentCopy"] = "none"
  const serverSaves = cfg.preset !== "custom" && EMAIL_PRESETS[cfg.preset].smtpSavesSent
  if (serverSaves) sentCopy = "server"
  else {
    // Delivery already happened; a failed Sent copy is reported, never a failed send.
    const ok = await (deps.appendSent ?? appendToSent)(cfg, built.raw).catch(() => false)
    sentCopy = ok ? "appended" : "none"
  }
  return { messageId: built.messageId, threadRefs: built.references, to: built.to, cc: built.cc, subject: built.subject, sentCopy }
}

/** Append to the folder marked \Sent (RFC 6154), else one named Sent / Sent Items / Sent Messages. */
export async function appendToSent(cfg: EmailAccountConfig, raw: Buffer): Promise<boolean> {
  return withImap(cfg, async (c) => {
    const boxes = await c.list()
    const sent =
      boxes.find((b) => b.specialUse === "\\Sent") ??
      boxes.find((b) => /^(sent|sent items|sent messages|sent mail|gönderilmiş öğeler)$/i.test(b.name))
    if (!sent) return false
    await c.append(sent.path, raw, ["\\Seen"])
    return true
  })
}

/** The connect step's check: SMTP login works. */
export async function verifySmtp(cfg: EmailAccountConfig): Promise<void> {
  const t = createTransport(smtpOptions(cfg))
  try {
    await t.verify()
  } finally {
    t.close()
  }
}

/**
 * One raw mail (RFC 822 source) → ParsedEmail.
 *
 * Mention and reply come from headers only:
 * - `addressedTo`: every plus-address of the account's own mailbox in To/Cc
 *   (the broker knows which alias is which Agent's);
 * - `repliesToOwn`: In-Reply-To names a mail this account sent through
 *   supermux (References only when In-Reply-To is missing, as some clients omit
 *   it). A reply further down a thread the Agent once wrote in is NOT a reply to
 *   the Agent: the person answered somebody else.
 *
 * Attachments are listed, not stored: the broker fetches one when it needs it
 * (fetchFile), which re-reads the mail and takes the same `index`.
 */

import { simpleParser, type AddressObject, type Attachment, type ParsedMail } from "mailparser"
import { kindFromMime } from "../../core/files/kinds"
import { isOwnMailbox, splitAddress, type MailAddress } from "./address"
import { bodyForAgent } from "./body"
import { messageIds, threadKey } from "./threading"
import type { EmailAttachmentInfo, ParsedEmail } from "./types"

/** Bigger attachments are named in the text but not offered (they would fill the file store). */
export const MAX_ATTACHMENT_BYTES = 25 * 1024 * 1024

export interface ParseContext {
  accountAddress: string
  folder: string
  uid: number
  uidValidity: string
  internalDate?: Date
  gmailThreadId?: string
  wasSent: (messageId: string) => boolean
}

const PARSE_OPTS = { skipHtmlToText: true, skipTextToHtml: true, skipTextLinks: true } as const

function addresses(obj: AddressObject | AddressObject[] | undefined): MailAddress[] {
  if (!obj) return []
  const list = Array.isArray(obj) ? obj : [obj]
  const out: MailAddress[] = []
  const walk = (items: Array<{ address?: string; name?: string; group?: Array<{ address?: string; name?: string }> }>) => {
    for (const a of items) {
      if (a.group) walk(a.group)
      else if (a.address) out.push({ address: a.address.toLowerCase(), ...(a.name ? { name: a.name } : {}) })
    }
  }
  for (const o of list) walk(o.value)
  return out
}

function header(mail: ParsedMail, name: string): string | undefined {
  const v = mail.headers.get(name)
  if (v == null) return undefined
  if (typeof v === "string") return v
  if (Array.isArray(v)) return v.join(" ")
  if (typeof v === "object" && "value" in (v as object)) return String((v as { value: unknown }).value)
  return String(v)
}

/** RFC 3834 Auto-Submitted, bulk Precedence, or a mailing list. */
export function isAutomated(mail: ParsedMail): boolean {
  const auto = header(mail, "auto-submitted")?.trim().toLowerCase()
  if (auto && auto !== "no") return true
  const prec = header(mail, "precedence")?.trim().toLowerCase()
  if (prec && ["bulk", "list", "junk", "auto_reply"].includes(prec)) return true
  // mailparser folds every List-* header into one "list" header.
  if (mail.headers.has("list") || mail.headers.has("list-id") || mail.headers.has("list-unsubscribe")) return true
  if (mail.headers.has("x-autoreply") || mail.headers.has("x-autorespond")) return true
  return false
}

/**
 * The attachments an Agent is offered, in a stable order: real attachments,
 * minus small inline images that only decorate the HTML (logos, signatures).
 */
export function offeredAttachments(mail: ParsedMail): Attachment[] {
  return mail.attachments.filter((a) => {
    const inline = a.contentDisposition === "inline" && !!a.cid && !a.filename
    return !(inline && a.contentType.startsWith("image/") && a.size < 64 * 1024)
  })
}

export async function parseMail(source: Buffer | Uint8Array, ctx: ParseContext): Promise<ParsedEmail> {
  const mail = await simpleParser(Buffer.from(source), PARSE_OPTS)

  const from = addresses(mail.from)[0] ?? { address: "" }
  const to = addresses(mail.to)
  const cc = addresses(mail.cc)
  const replyTo = addresses(mail.replyTo)

  const ownId = messageIds(mail.messageId)[0]
  const messageId = ownId ?? syntheticId(ctx.folder, ctx.uidValidity, ctx.uid)
  const inReplyTo = messageIds(mail.inReplyTo)[0]
  const references = messageIds(mail.references as string | string[] | undefined)

  const candidates = inReplyTo ? [inReplyTo] : [...references].reverse()
  const repliesToOwn = candidates.find((id) => ctx.wasSent(id))
  const repliesTo = inReplyTo ?? references.at(-1)

  const { text, quoted_cut } = bodyForAgent({ text: mail.text, html: mail.html })

  const attachments: EmailAttachmentInfo[] = []
  const skipped: string[] = []
  offeredAttachments(mail).forEach((a, index) => {
    const name = a.filename ?? undefined
    if (a.size > MAX_ATTACHMENT_BYTES) {
      skipped.push(`${name ?? a.contentType} (${Math.round(a.size / 1024 / 1024)} MB, too big to keep)`)
      return
    }
    const kind = kindFromMime(a.contentType) as EmailAttachmentInfo["kind"]
    const inline = a.contentDisposition === "inline" && !!a.cid
    attachments.push({ index, kind, mime: a.contentType, size: a.size, ...(name ? { name } : {}), ...(inline ? { inline: true } : {}) })
  })

  const note = skipped.length ? `\n\n[Not kept: ${skipped.join(", ")}]` : ""
  // When it ARRIVED (the server's INTERNALDATE), not the sender's Date header: that is the sender's clock at
  // writing time, and a mail delayed in transit (greylisting, a slow relay) would otherwise land before the room
  // existed and be hidden under the room's floor.
  const headerDate = mail.date && !Number.isNaN(mail.date.getTime()) ? mail.date : undefined
  const date = ctx.internalDate ?? headerDate ?? new Date()

  // Plus-addresses of our own mailbox; the bare account address is the owner's, not an Agent's.
  const addressedTo = [...new Set(
    [...to, ...cc]
      .filter((a) => isOwnMailbox(a.address, ctx.accountAddress) && splitAddress(a.address)?.tag)
      .map((a) => a.address),
  )]

  return {
    folder: ctx.folder,
    uid: ctx.uid,
    uidValidity: ctx.uidValidity,
    messageId,
    threadId: threadKey({
      gmailThreadId: ctx.gmailThreadId,
      references,
      inReplyTo,
      messageId: ownId,
      uidFallback: `${ctx.folder}/${ctx.uidValidity}/${ctx.uid}`,
    }),
    from,
    replyTo,
    to,
    cc,
    subject: mail.subject ?? "",
    ts: date.toISOString(),
    text: text + note,
    quotedCut: quoted_cut,
    attachments,
    ...(inReplyTo ? { inReplyTo } : {}),
    references,
    addressedTo,
    ...(repliesToOwn ? { repliesToOwn } : {}),
    ...(repliesTo ? { repliesTo } : {}),
    fromSelf: from.address !== "" && isOwnMailbox(from.address, ctx.accountAddress),
    automated: isAutomated(mail),
  }
}

/** One offered attachment's bytes, by the index parseMail gave it. */
export async function attachmentAt(source: Buffer | Uint8Array, index: number): Promise<{ bytes: Buffer; mime: string; name?: string } | undefined> {
  const mail = await simpleParser(Buffer.from(source), PARSE_OPTS)
  const a = offeredAttachments(mail)[index]
  if (!a || a.size > MAX_ATTACHMENT_BYTES) return undefined
  return { bytes: a.content, mime: a.contentType, ...(a.filename ? { name: a.filename } : {}) }
}

export function syntheticId(folder: string, uidValidity: string, uid: number): string {
  return `<${uid}.${uidValidity}@${encodeURIComponent(folder).replace(/%/g, "=")}.supermux.invalid>`
}

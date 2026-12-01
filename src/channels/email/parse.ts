/**
 * One raw mail (RFC 822 source) → the connector's EmailInbound.
 *
 * Mention and reply come from headers only: an Agent alias in To/Cc, and an
 * In-Reply-To that names a mail this account sent through supermux (References
 * only when In-Reply-To is missing, as some clients omit it). A reply further
 * down a thread the Agent once wrote in is NOT a reply to the Agent: the person
 * answered somebody else.
 */

import { simpleParser, type AddressObject, type ParsedMail } from "mailparser"
import { kindFromMime, type AttachmentKind } from "../../core/files/kinds"
import { isOwnMailbox, mentionedAlias, type MailAddress } from "./address"
import { bodyForAgent } from "./body"
import { messageIds, threadKey } from "./threading"
import type { EmailAttachmentIn, EmailInbound } from "./types"

/** Bigger attachments are listed in the text but not stored (they would fill the file store). */
export const MAX_ATTACHMENT_BYTES = 25 * 1024 * 1024

export interface ParseContext {
  accountId: string
  accountAddress: string
  roomId: string
  folder: string
  uid: number
  uidValidity: string
  internalDate?: Date
  gmailThreadId?: string
  aliases: string[]
  wasSent: (messageId: string) => boolean
  putFile: (input: { kind: AttachmentKind; mime?: string; name?: string; bytes: Uint8Array }) => Promise<{ file_id: string }>
}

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

export async function parseMail(source: Buffer | Uint8Array, ctx: ParseContext): Promise<EmailInbound> {
  const mail = await simpleParser(Buffer.from(source), { skipHtmlToText: true, skipTextToHtml: true, skipTextLinks: true })

  const from = addresses(mail.from)[0] ?? { address: "" }
  const to = addresses(mail.to)
  const cc = addresses(mail.cc)
  const replyTo = addresses(mail.replyTo)

  const ownId = messageIds(mail.messageId)[0]
  const messageId = ownId ?? `<${ctx.uid}.${ctx.uidValidity}@${encodeURIComponent(ctx.folder)}.supermux.invalid>`
  const inReplyTo = messageIds(mail.inReplyTo)[0]
  const references = messageIds(mail.references as string | string[] | undefined)

  const replyCandidates = inReplyTo ? [inReplyTo] : [...references].reverse()
  const repliesToMessageId = replyCandidates.find((id) => ctx.wasSent(id))

  const { text, quoted_cut } = bodyForAgent({ text: mail.text, html: mail.html })

  const attachments: EmailAttachmentIn[] = []
  const skipped: string[] = []
  for (const a of mail.attachments) {
    const name = a.filename ?? undefined
    const inline = a.contentDisposition === "inline" && !!a.cid && !a.filename
    // Inline images that only decorate the HTML (signatures, logos) are not the sender's attachment.
    if (inline && a.contentType.startsWith("image/") && a.size < 64 * 1024) continue
    if (a.size > MAX_ATTACHMENT_BYTES) {
      skipped.push(`${name ?? a.contentType} (${Math.round(a.size / 1024 / 1024)} MB, too big to keep)`)
      continue
    }
    const kind = kindFromMime(a.contentType)
    const stored = await ctx.putFile({ kind, mime: a.contentType, name, bytes: new Uint8Array(a.content) })
    attachments.push({
      file_id: stored.file_id,
      kind,
      mime: a.contentType,
      size: a.size,
      ...(name ? { name } : {}),
      ...(inline ? { inline: true } : {}),
    })
  }

  const note = skipped.length ? `\n\n[Not kept: ${skipped.join(", ")}]` : ""
  const date = mail.date && !Number.isNaN(mail.date.getTime()) ? mail.date : ctx.internalDate ?? new Date()

  return {
    accountId: ctx.accountId,
    roomId: ctx.roomId,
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
    ...(() => {
      const m = mentionedAlias([...to, ...cc], ctx.aliases)
      return m ? { mentionedAlias: m } : {}
    })(),
    repliesToOwn: repliesToMessageId !== undefined,
    ...(repliesToMessageId ? { repliesToMessageId } : {}),
    fromSelf: from.address !== "" && isOwnMailbox(from.address, ctx.accountAddress),
    automated: isAutomated(mail),
  }
}

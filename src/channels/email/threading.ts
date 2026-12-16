/**
 * Email threading: Message-ID, In-Reply-To and References (RFC 5322 §3.6.4).
 *
 * A reply carries the parent's Message-ID in In-Reply-To and the parent's
 * References plus that id in References, so every client (Gmail's threads,
 * Apple Mail, Outlook's conversations) files it with the thread.
 *
 * "Is this a reply to the Agent?" is answered from the same headers: any id in
 * In-Reply-To or References that is one of the mails the Agent sent.
 */

import { randomBytes } from "node:crypto"

/** Keep References bounded the way mail clients do: the root plus the newest ids. */
const MAX_REFERENCES = 20

/** `<id>` tokens from a header value (or values). Brackets kept, order kept, deduped. */
export function messageIds(value: string | string[] | undefined | null): string[] {
  if (!value) return []
  const joined = Array.isArray(value) ? value.join(" ") : value
  const out: string[] = []
  const seen = new Set<string>()
  for (const m of joined.matchAll(/<[^<>\s]+>/g)) {
    const id = m[0]
    if (!seen.has(id)) {
      seen.add(id)
      out.push(id)
    }
  }
  // A bare id with no brackets (some clients write that) still counts.
  if (out.length === 0) {
    for (const tok of joined.split(/\s+/)) {
      if (/^[^<>\s@]+@[^<>\s@]+$/.test(tok) && !seen.has(`<${tok}>`)) {
        seen.add(`<${tok}>`)
        out.push(`<${tok}>`)
      }
    }
  }
  return out
}

/** A fresh Message-ID on the sender's domain. */
export function newMessageId(fromAddress: string): string {
  const domain = fromAddress.slice(fromAddress.lastIndexOf("@") + 1).toLowerCase() || "supermux.invalid"
  return `<sm.${Date.now().toString(36)}.${randomBytes(9).toString("base64url")}@${domain}>`
}

/** The headers a reply to `parent` carries. */
export function replyHeaders(parent: { messageId?: string; references: string[] }): {
  inReplyTo?: string
  references: string[]
} {
  if (!parent.messageId) return { references: parent.references.slice(-MAX_REFERENCES) }
  const chain = [...parent.references.filter((r) => r !== parent.messageId), parent.messageId]
  const references = chain.length > MAX_REFERENCES ? [chain[0]!, ...chain.slice(-(MAX_REFERENCES - 1))] : chain
  return { inReplyTo: parent.messageId, references }
}

/** `Re: subject`, never `Re: Re: subject`. Recognises the common localised prefixes. */
export function replySubject(subject: string | undefined): string {
  const s = (subject ?? "").trim()
  if (/^(re|aw|sv|vs|antw|ynt|odp|r)\s*(\[\d+\])?\s*:/i.test(s)) return s
  return s ? `Re: ${s}` : "Re:"
}

/**
 * The thread a mail belongs to: Gmail's own thread id when the server gives
 * one, else the root of References, else In-Reply-To, else the mail itself.
 */
export function threadKey(m: {
  gmailThreadId?: string
  references: string[]
  inReplyTo?: string
  messageId?: string
  uidFallback: string
}): string {
  if (m.gmailThreadId) return `gm:${m.gmailThreadId}`
  const root = m.references[0] ?? m.inReplyTo ?? m.messageId
  return root ? `id:${root}` : `uid:${m.uidFallback}`
}

/** The ids this mail points back at, nearest first (In-Reply-To, then References newest→oldest). */
export function parentIds(m: { inReplyTo?: string; references: string[] }): string[] {
  const out: string[] = []
  if (m.inReplyTo) out.push(m.inReplyTo)
  for (let i = m.references.length - 1; i >= 0; i--) {
    const r = m.references[i]!
    if (!out.includes(r)) out.push(r)
  }
  return out
}

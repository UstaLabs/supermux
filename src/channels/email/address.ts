/**
 * Email addresses as the email connector reads them.
 *
 * The Agent's native mention on email is its PLUS-ALIAS: the account
 * `ahmet@gmail.com` gives the Agent `ahmet+muxie@gmail.com`, and a mail that
 * carries that alias in To or Cc mentions the Agent. Its name typed in the body
 * never does (the router's rule, not ours to bend).
 *
 * Providers deliver `local+tag@domain` to `local@domain` (Gmail, iCloud,
 * Fastmail, Outlook all do), so the alias needs no setup on the mailbox.
 */

export interface MailAddress {
  /** As written, lower-cased. */
  address: string
  name?: string
}

/** Gmail ignores dots in the local part and treats googlemail.com as gmail.com. */
const DOT_BLIND_DOMAINS = new Set(["gmail.com", "googlemail.com"])

export interface SplitAddress {
  local: string
  tag?: string
  domain: string
}

export function splitAddress(raw: string): SplitAddress | null {
  const value = raw.trim().toLowerCase()
  const at = value.lastIndexOf("@")
  if (at <= 0 || at === value.length - 1) return null
  const localPart = value.slice(0, at)
  const domain = value.slice(at + 1)
  const plus = localPart.indexOf("+")
  if (plus === 0) return null
  return plus > 0
    ? { local: localPart.slice(0, plus), tag: localPart.slice(plus + 1), domain }
    : { local: localPart, domain }
}

/** The mailbox an address delivers to: tag dropped, Gmail's dots and domain alias folded. */
export function mailboxOf(raw: string): string | null {
  const s = splitAddress(raw)
  if (!s) return null
  let { local, domain } = s
  if (DOT_BLIND_DOMAINS.has(domain)) {
    local = local.replace(/\./g, "")
    domain = "gmail.com"
  }
  return `${local}@${domain}`
}

/**
 * A plus-tag from an Agent name: lower case, ASCII letters, digits, `-` and `.`
 * only, so it survives every provider's alias rules. Empty when nothing is left.
 */
export function aliasTagFor(name: string): string {
  return name
    .normalize("NFKD")
    .replace(/[̀-ͯ]/g, "")
    .toLowerCase()
    .replace(/[^a-z0-9.-]+/g, "-")
    .replace(/^[-.]+|[-.]+$/g, "")
    .replace(/-{2,}/g, "-")
    .slice(0, 40)
}

/** `local+tag@domain` for the account address. */
export function plusAlias(accountAddress: string, tag: string): string {
  const s = splitAddress(accountAddress)
  if (!s) throw new Error(`not an email address: ${accountAddress}`)
  const clean = aliasTagFor(tag)
  if (!clean) throw new Error(`alias tag is empty after cleaning: ${JSON.stringify(tag)}`)
  return `${s.local}+${clean}@${s.domain}`
}

/** True when `candidate` is exactly the alias (same mailbox, same tag; case-insensitive). */
export function isAlias(candidate: string, alias: string): boolean {
  const a = splitAddress(candidate)
  const b = splitAddress(alias)
  if (!a || !b || !a.tag || !b.tag) return false
  return a.tag === b.tag && mailboxOf(candidate) === mailboxOf(alias)
}

/** True when the address delivers to the account's own mailbox (any tag). */
export function isOwnMailbox(candidate: string, accountAddress: string): boolean {
  const m = mailboxOf(candidate)
  return m !== null && m === mailboxOf(accountAddress)
}

/** Does any To/Cc address carry one of the aliases? Returns the alias that matched. */
export function mentionedAlias(recipients: MailAddress[], aliases: string[]): string | undefined {
  for (const r of recipients) {
    for (const alias of aliases) if (isAlias(r.address, alias)) return alias
  }
  return undefined
}

/**
 * Reply-all recipients: the parent's Reply-To (or From) as To, and its other
 * To/Cc as Cc — minus the account's own mailbox (every tag of it), deduped by
 * mailbox. A mail the account sent itself replies to its original To.
 */
export function replyRecipients(
  parent: { from: MailAddress[]; replyTo: MailAddress[]; to: MailAddress[]; cc: MailAddress[] },
  accountAddress: string,
): { to: MailAddress[]; cc: MailAddress[] } {
  const seen = new Set<string>()
  const keep = (list: MailAddress[]): MailAddress[] => {
    const out: MailAddress[] = []
    for (const a of list) {
      const box = mailboxOf(a.address)
      if (!box || box === mailboxOf(accountAddress) || seen.has(box)) continue
      seen.add(box)
      out.push(a)
    }
    return out
  }
  const fromIsUs = parent.from.some((a) => isOwnMailbox(a.address, accountAddress))
  const primary = parent.replyTo.length > 0 ? parent.replyTo : fromIsUs ? parent.to : parent.from
  const to = keep(primary)
  const cc = keep(fromIsUs ? parent.cc : [...parent.to, ...parent.cc])
  return { to, cc }
}

export function formatAddress(a: MailAddress): string {
  if (!a.name) return a.address
  const safe = a.name.replace(/["\\\r\n]/g, "")
  return `"${safe}" <${a.address}>`
}

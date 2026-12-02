/**
 * The text an Agent reads from a mail.
 *
 * Mail bodies carry the whole thread quoted underneath, plus signatures and
 * HTML. The Agent gets the NEW text of this mail (the thread is in the room's
 * history already), converted from HTML when that is all there is. When
 * cutting the quote would leave nothing, the full text is kept: we never hand
 * the Agent an empty message for a mail that had words in it.
 */

import { convert } from "html-to-text"

/** HTML to readable text: links as `text [url]`, images dropped, no line wrapping. */
export function htmlToText(html: string): string {
  return convert(html, {
    wordwrap: false,
    selectors: [
      { selector: "img", format: "skip" },
      { selector: "a", options: { hideLinkHrefIfSameAsText: true, ignoreHref: false } },
      // Gmail / Apple Mail / Outlook wrap the quoted thread in these.
      { selector: "div.gmail_quote", format: "skip" },
      { selector: "blockquote[type=cite]", format: "skip" },
      { selector: "div#appendonsend", format: "skip" },
      { selector: "div#divRplyFwdMsg", format: "skip" },
      { selector: "style", format: "skip" },
      { selector: "script", format: "skip" },
    ],
  }).trim()
}

/** Lines that open a quoted reply in the common clients and languages we meet. */
const ATTRIBUTION = [
  /^On .{4,200}wrote:\s*$/i, // Gmail / Apple Mail, English
  /^Le .{4,200}a écrit\s*:\s*$/i,
  /^Am .{4,200}schrieb .{0,200}:\s*$/i,
  /^El .{4,200}escribió:\s*$/i,
  /^.{4,200} tarihinde .{0,200}şunu yazdı:\s*$/i, // Gmail, Turkish
  /^-{2,}\s*Original Message\s*-{2,}\s*$/i, // Outlook
  /^-{2,}\s*Orijinal İleti\s*-{2,}\s*$/i,
  /^_{10,}\s*$/, // Outlook's rule before "From:"
]

/** Outlook writes a header block instead of an attribution line. */
const OUTLOOK_HEADER = /^(From|Von|De|Kimden):\s.+/i

/**
 * The new part of a plain-text body: everything above the first attribution
 * line or the trailing `>` block. Signatures (`-- `) are cut too.
 */
export function stripQuoted(text: string): string {
  const lines = text.replace(/\r\n?/g, "\n").split("\n")
  let end = lines.length

  for (let i = 0; i < lines.length; i++) {
    const line = lines[i]!.trim()
    // Gmail sometimes wraps the attribution over two lines: "On Mon, … <x@y>\nwrote:".
    const joined = i + 1 < lines.length ? `${line} ${lines[i + 1]!.trim()}` : line
    if (ATTRIBUTION.some((re) => re.test(line))) { end = i; break }
    if (/^On\s/i.test(line) && /wrote:\s*$/i.test(joined) && !/wrote:\s*$/i.test(line)) { end = i; break }
    if (OUTLOOK_HEADER.test(line) && i + 1 < lines.length && /^(Sent|Gesendet|Envoyé|Enviado|Gönderildi|Date):\s/i.test(lines[i + 1]!.trim())) {
      end = i
      break
    }
    if (lines[i] === "-- ") { end = i; break }
  }

  let kept = lines.slice(0, end)
  // A trailing block of `>` lines (bottom-posted quote with no attribution).
  let j = kept.length
  while (j > 0 && (kept[j - 1]!.trim() === "" || kept[j - 1]!.startsWith(">"))) j--
  if (j < kept.length && kept.slice(j).some((l) => l.startsWith(">"))) kept = kept.slice(0, j)

  const out = kept.join("\n").replace(/\n{3,}/g, "\n\n").trim()
  return out
}

/**
 * The text for the Agent: new content of the plain part (or of the HTML when
 * there is no plain part), with the full text as the fallback.
 */
export function bodyForAgent(parts: { text?: string; html?: string | false }): { text: string; quoted_cut: boolean } {
  const html = typeof parts.html === "string" ? parts.html : undefined
  const plain = parts.text?.trim() ? parts.text : html ? htmlToText(html) : ""
  const full = plain.replace(/\r\n?/g, "\n").trim()
  if (!full) return { text: "", quoted_cut: false }
  const cut = stripQuoted(full)
  if (!cut) return { text: full, quoted_cut: false }
  return { text: cut, quoted_cut: cut.length < full.length }
}

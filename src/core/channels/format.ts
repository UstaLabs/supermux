// #79 Channels — the text an Agent reads: wake turns and the CLI's human output. Shared by the broker (wake turns)
// and the CLI (human rendering of the --json values), so both say the same thing.
import type { Draft, Looks, May, RoomMessage, Service, WakeVia } from "./types"

export const SERVICE_NAME: Record<Service, string> = {
  loopback: "Loopback", whatsapp: "WhatsApp", whatsapp_business: "WhatsApp Business", email: "Email", telegram: "Telegram",
}
export const LOOKS_TEXT: Record<Looks, string> = { every: "every message", mention: "when mentioned", schedule: "on a schedule" }
export const MAY_TEXT: Record<May, string> = { ask: "ask first", send: "send on its own", never: "read only" }
const VIA_TEXT: Record<WakeVia, string> = { mention: "@mentioned you", reply: "replied to you", word: "used your trigger word", every: "", dm: "" }

/** The sender's own id on the platform, from the connector's raw sender ref (Ahmet, 2 Dec: Agents tell people apart
 * by it; names change and collide). WhatsApp JID → "+905321234567", WhatsApp Business wa_id → "+905321234567",
 * Telegram → "@username" else the numeric user id, email → the address; anything else as the service gives it. */
export function platformId(service: Service, ref: string, handle?: string): string {
  if (handle) return handle
  if (service === "whatsapp") {
    const [user, server] = ref.split("@")
    const num = (user ?? "").split(":")[0]!
    return server === "s.whatsapp.net" && /^\d+$/.test(num) ? `+${num}` : ref
  }
  if (service === "whatsapp_business") return /^\d+$/.test(ref) ? `+${ref}` : ref
  return ref
}

/** How an Agent sees a sender: the owner as "You (the owner)", itself as "you", anyone else as "Name (<platform id>)". */
export function senderLabel(from: { name: string; id?: string | null; owner: boolean; agent: boolean }): string {
  if (from.owner) return "You (the owner)"
  if (from.agent) return "you"
  return from.id ? `${from.name} (${from.id})` : from.name
}

export function hhmm(iso: string): string {
  const d = new Date(iso)
  return `${String(d.getHours()).padStart(2, "0")}:${String(d.getMinutes()).padStart(2, "0")}`
}

function oneLine(s: string, max = 140): string {
  const t = s.replace(/\s+/g, " ").trim()
  return t.length > max ? `${t.slice(0, max - 1)}…` : t
}

export interface WakeRoomInfo { handle: string; name: string; service: Service; account_label: string; may: May }

/** The turn that wakes an Agent for room messages (CONTRACT.md "Wake turn text"). */
export function wakeText(room: WakeRoomInfo, woke: RoomMessage[], before: RoomMessage[]): string {
  const head = `Room message · ${room.name} (${SERVICE_NAME[room.service]} · ${room.account_label}) · you may: ${MAY_TEXT[room.may]}`
  const lines = woke.map((m) => {
    const via = m.wakes ? VIA_TEXT[m.wakes.via] : ""
    const files = m.files.length ? ` [${m.files.map((f) => `${f.kind} ${f.file_id}`).join(", ")}]` : ""
    const subj = m.subject ? `Subject: ${m.subject}\n` : ""
    return `${senderLabel(m.from)} · ${hhmm(m.at)}, ${m.id}${via ? `, ${via}` : ""}: ${subj}${m.text}${files}`
  })
  const ctx = before.length ? `Before it: ${before.slice(-5).map((m) => `${senderLabel(m.from)} · ${hhmm(m.at)}: ${oneLine(m.text, 80)}`).join(" · ")}` : ""
  const last = woke[woke.length - 1]!
  const reply = room.may === "never"
    ? `More: supermux room read ${room.handle} --before ${woke[0]!.id} · This room is read only for you: tell the owner in your chat.`
    : `More: supermux room read ${room.handle} --before ${woke[0]!.id} · Reply: supermux room send ${room.handle} --reply ${last.id} -`
  return [head, ...lines, ctx, reply].filter(Boolean).join("\n")
}

export function summaryText(room: WakeRoomInfo, runId: string, count: number, sinceIso: string): string {
  return [
    `Summary due · ${room.name} (${SERVICE_NAME[room.service]} · ${room.account_label}) · ${count} new since ${new Date(sinceIso).toLocaleString("en-GB", { dateStyle: "medium", timeStyle: "short" })} · run ${runId}`,
    `Read them with supermux room read ${room.handle} --new, then answer here with the summary, or "nothing new".`,
  ].join("\n")
}

export function draftResultText(d: Draft, roomName: string, owner: string, outcome: "sent" | "dropped" | "expired" | "failed"): string {
  const what = d.kind === "send" ? "draft" : d.kind === "edit" ? "edit draft" : d.kind === "delete" ? "delete draft" : "reaction draft"
  if (outcome === "sent") {
    const edited = d.sent_text !== null && d.sent_text !== d.text ? ` (they edited it: "${oneLine(d.sent_text, 200)}")` : ""
    return `${owner} sent your ${what} ${d.id} in ${roomName}${edited}`
  }
  if (outcome === "dropped") return `${owner} dropped your ${what} ${d.id} in ${roomName}${d.reason ? ` ("${oneLine(d.reason, 200)}")` : ""}`
  if (outcome === "expired") return `Your ${what} ${d.id} in ${roomName} expired unsent after 24 h`
  return `Your ${what} ${d.id} in ${roomName} was approved but the service refused it: ${d.reason ?? "unknown error"}`
}

// ---- CLI human output --------------------------------------------------------------------------------------------

export interface RoomLsRow {
  id: string; handle: string; name: string; service: Service; account_label: string; looks: Looks; summary_at: string[]
  may: May; unread: number; drafts: number; next_summary: string | null
}

function table(rows: string[][]): string {
  const w = rows[0]!.map((_, i) => Math.max(...rows.map((r) => [...(r[i] ?? "")].length)))
  return rows.map((r) => r.map((c, i) => i === r.length - 1 ? c : c + " ".repeat(w[i]! - [...c].length)).join("  ")).join("\n")
}

export function roomLsHuman(rows: RoomLsRow[]): string {
  if (!rows.length) return "You have no rooms. The owner connects them in Settings ▸ Channels."
  return table([
    ["ROOM", "NAME", "ACCOUNT", "LOOKS", "YOU MAY", "UNREAD", "DRAFTS", "NEXT"],
    ...rows.map((r) => [r.handle, r.name, `${SERVICE_NAME[r.service]} · ${r.account_label}`, LOOKS_TEXT[r.looks], MAY_TEXT[r.may],
      String(r.unread), r.drafts ? String(r.drafts) : "–", r.next_summary ? hhmm(r.next_summary) : "–"]),
  ])
}

const STATE_TEXT: Record<RoomMessage["state"], string> = {
  context: "context", not_mentioned: "not mentioned", not_allowed: "not allowed to wake you", woke: "woke you",
  queued_for_summary: "for the next summary", in_summary: "in a summary", sent: "sent", sending: "sending",
  failed: "failed", draft: "draft, waiting", withdrawn: "withdrawn", dropped: "dropped", expired: "expired",
}

export function roomReadHuman(header: string, msgs: RoomMessage[], older: string | null, floorHit: string | null): string {
  const out = [header]
  if (floorHit) out.push(`— joined ${floorHit}; nothing older —`)
  let day = ""
  for (const m of msgs) {
    const d = new Date(m.at).toDateString()
    if (d !== day) { day = d; out.push(`— ${d === new Date().toDateString() ? "Today" : d} —`) }
    const who = senderLabel(m.from)
    const text = m.deleted ? "This message was deleted" : m.subject ? `[${m.subject}] ${m.text}` : m.text
    const extra = [m.draft_id && m.state === "draft" ? m.draft_id : "", m.edited ? "edited" : "", m.reply_to ? `↩ ${m.reply_to}` : "",
      ...m.files.map((f) => `${f.kind} ${f.file_id}`)].filter(Boolean).join(" · ")
    out.push(`${hhmm(m.at)}  ${who}  ${oneLine(text, 400)}  ${m.id}${extra ? ` · ${extra}` : ""} · ${STATE_TEXT[m.state]}`)
  }
  if (!msgs.length) out.push("(nothing here yet)")
  if (older) out.push(`(older: --before ${older})`)
  return out.join("\n")
}

// #79 Channels — the room rules, as pure functions. The router calls these; they never touch I/O.
// "Mentioned" is the platform's NATIVE mention of the Agent's identity or a reply to one of the Agent's messages;
// on the owner's own identity a mention of it is his, and the room's trigger word stands in. Never a name in text.

import type { ConnectorCapabilities, InboundRoomMessage } from "./connector"
import { HOP_LIMIT, type Account, type MessageState, type Room, type WakeVia } from "./types"

export interface WakeInput {
  room: Pick<Room, "kind" | "looks" | "who" | "people" | "trigger_word"> & { self_chat?: boolean }
  account: Pick<Account, "own_identity" | "how">
  agentName: string
  msg: Pick<InboundRoomMessage, "text" | "mentions" | "hops" | "sender">
  /** The hashed sender ref (Room.people holds these). */
  senderRef: string
  /** The owner wrote it (composer, or his own phone on an own-identity account). */
  fromOwner: boolean
  /** What the quoted message is, as far as the broker knows it. */
  replyTo: "agent" | "owner" | "other" | "unknown_self" | null
}

export interface WakeDecision { state: MessageState; via: WakeVia | null }

export function defaultTriggerWord(agentName: string): string { return `${agentName},` }

/** The three doors: a native mention of the Agent's identity, a reply to the Agent, the trigger word (own identity). */
export function door(input: WakeInput): WakeVia | null {
  const { account, msg, room } = input
  if (!account.own_identity && msg.mentions.some((m) => m.is_self)) return "mention"
  if (input.replyTo === "agent") return "reply"
  // A reply to the account's own message we have no row for: on a bot or spare number only the Agent (or the owner
  // through the composer, which we always store) sends as the account, so it is the Agent's.
  if (input.replyTo === "unknown_self" && !account.own_identity) return "reply"
  if (account.own_identity) {
    const word = (room.trigger_word ?? defaultTriggerWord(input.agentName)).trim().toLowerCase()
    if (word && msg.text.trimStart().toLowerCase().startsWith(word)) return "word"
  }
  return null
}

export function mayWake(input: WakeInput): boolean {
  if (input.fromOwner) return true
  if (input.room.who === "everyone") return true
  if (input.room.who === "people") return input.room.people.includes(input.senderRef)
  return false
}

export function decideWake(input: WakeInput): WakeDecision {
  const { room, msg } = input
  if (room.looks === "schedule") return { state: "queued_for_summary", via: null }
  // Bots talking to bots: never past the hop limit.
  if (msg.sender.is_bot && (msg.hops ?? 0) >= HOP_LIMIT) return { state: "context", via: null }
  const via = door(input)
  // "Message yourself": every message is the owner's, so his messages wake by `looks`, as anyone's would elsewhere.
  if (room.self_chat && input.fromOwner) {
    if (room.looks === "every") return { state: "woke", via: via ?? "dm" }
    const word = (room.trigger_word ?? defaultTriggerWord(input.agentName)).trim().toLowerCase()
    const v = via ?? (word && msg.text.trimStart().toLowerCase().startsWith(word) ? "word" : null)
    return v ? { state: "woke", via: v } : { state: "not_mentioned", via: null }
  }
  if (room.looks === "every" && !input.fromOwner) {
    if (!mayWake(input)) return { state: "not_allowed", via: null }
    return { state: "woke", via: via ?? (room.kind === "direct" || room.kind === "anyone" ? "dm" : "every") }
  }
  // Mention rooms, and the owner's own messages anywhere: only the three doors wake.
  if (!via) return { state: input.fromOwner ? "context" : "not_mentioned", via: null }
  if (!mayWake(input)) return { state: "not_allowed", via: null }
  return { state: "woke", via }
}

export type SendOutcome = { kind: "send" } | { kind: "draft" } | { kind: "refuse"; code: "read_only"; message: string }

/** What an Agent's send/edit/delete/react becomes. The owner is never bound by `may`. */
export function decideSend(room: Pick<Room, "may" | "name">, byOwner: boolean): SendOutcome {
  if (byOwner) return { kind: "send" }
  if (room.may === "send") return { kind: "send" }
  if (room.may === "ask") return { kind: "draft" }
  return { kind: "refuse", code: "read_only", message: `${room.name} is read only for you (tell the owner in your chat instead)` }
}

export type LimitCheck = { ok: true } | { ok: false; code: "unsupported" | "window_closed"; message: string }

function ago(ms: number): string {
  const m = Math.round(ms / 60_000)
  if (m < 60) return `${m} min`
  const h = Math.round(m / 60)
  return h < 48 ? `${h} h` : `${Math.round(h / 24)} days`
}

function windowText(sec: number): string {
  if (sec < 3600) return `${Math.round(sec / 60)} minutes`
  if (sec < 172800) return `${Math.round(sec / 3600)} hours`
  return `${Math.round(sec / 86400)} days`
}

/** The service's edit/delete limits, from its capabilities. */
export function checkChangeWindow(kind: "edit" | "delete", caps: ConnectorCapabilities, serviceName: string, sentAt: string, now: Date): LimitCheck {
  const c = caps[kind]
  if (!c.supported) return { ok: false, code: "unsupported", message: `${serviceName} can't ${kind} a sent message` }
  if (c.window_sec !== null) {
    const age = now.getTime() - new Date(sentAt).getTime()
    if (age > c.window_sec * 1000) {
      return { ok: false, code: "window_closed", message: `${serviceName} allows ${kind === "edit" ? "edits" : "deletes"} for ${windowText(c.window_sec)}; this was sent ${ago(age)} ago` }
    }
  }
  return { ok: true }
}

/** Sliding one-minute window per account, protecting linked numbers. */
export class SendRateLimiter {
  private sent = new Map<string, number[]>()
  constructor(private readonly now: () => number = Date.now) {}
  /** Records the send when allowed; otherwise returns when the next one may go. */
  take(account: string, perMinute: number | null): { ok: true } | { ok: false; retry_after_sec: number } {
    if (perMinute === null) return { ok: true }
    const t = this.now()
    const recent = (this.sent.get(account) ?? []).filter((x) => t - x < 60_000)
    if (recent.length >= perMinute) {
      this.sent.set(account, recent)
      return { ok: false, retry_after_sec: Math.max(1, Math.ceil((recent[0]! + 60_000 - t) / 1000)) }
    }
    recent.push(t)
    this.sent.set(account, recent)
    return { ok: true }
  }
}

/** A short, unique-per-Agent handle from a room name: "Ev 🏠" → "ev", "Dr. Yılmaz Clinic" → "dr-yilmaz-clinic". */
export function makeHandle(name: string, taken: Set<string>): string {
  const base = name.normalize("NFKD").replace(/[̀-ͯ]/g, "").replace(/ı/g, "i").toLowerCase()
    .replace(/[^a-z0-9]+/g, "-").replace(/^-+|-+$/g, "").slice(0, 24) || "room"
  let h = base; let n = 2
  while (taken.has(h)) h = `${base}-${n++}`
  return h
}

/** The next summary time after `from`, for HH:MM times in the box's local time zone. */
export function nextSummaryAt(times: string[], from: Date): Date | null {
  let best: Date | null = null
  for (const t of times) {
    const m = /^(\d{1,2}):(\d{2})$/.exec(t)
    if (!m) continue
    const d = new Date(from); d.setHours(Number(m[1]), Number(m[2]), 0, 0)
    if (d.getTime() <= from.getTime()) d.setDate(d.getDate() + 1)
    if (!best || d < best) best = d
  }
  return best
}

export function isValidTime(t: string): boolean {
  const m = /^(\d{1,2}):(\d{2})$/.exec(t)
  return !!m && Number(m[1]) < 24 && Number(m[2]) < 60
}

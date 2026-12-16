import type { PushPayload, PushSender } from "./sender"
import type { NativePushSender } from "./native-sender"
import { makeLogger, type Logger } from "../../shared/log"

const defaultLog = makeLogger("core/push/clear")

/**
 * #190: "these notifications were seen, take them off the other devices". Sealed like any native push; no [session],
 * so an app that predates it parses no notification from it and shows nothing (as with #165's widget refresh).
 */
export interface ClearPayload { clear: string[]; hostId?: string; ts: string }

/** #190: the frame every connected app gets: close the notifications with these keys. */
export interface NotificationsClearedFrame { type: "notifications_cleared"; keys: string[] }

/** A key names what a notification is about, so the same one can be taken off every device. At most this long. */
export const MAX_KEY_LENGTH = 300
/** At most this many keys in one clear (a push, a frame, a POST). */
export const MAX_KEYS = 50

/**
 * #190: the stable key of a notification, the same on every device: what a client tags it with and what a clear names.
 * `chat:<sessionId>` for a session's replies and notices, `request:<requestId>` for an agent's prompt, `applet:<name>`
 * (`:<route>` when it opens a place) for an applet's notice, `channels:<key>` for a Channels "needs you" (set by its
 * sender), `open:<route>` for anything else that opens a route. A notice about nothing (the curator) has none.
 */
export function notificationKey(p: PushPayload): string | undefined {
  const key = p.key
    ?? (p.request ? `request:${p.request.requestId}`
      : p.applet ? `applet:${p.applet}${p.open ? `:${p.open}` : ""}`
      : p.open ? `open:${p.open}`
      : p.sessionId ? `chat:${p.sessionId}`
      : undefined)
  return key && key.length <= MAX_KEY_LENGTH ? key : undefined
}

/** The keys a client may ask to clear: strings, not empty, not too long, no repeats, at most [MAX_KEYS]. */
export function cleanKeys(raw: unknown): string[] {
  if (!Array.isArray(raw)) return []
  const out = new Set<string>()
  for (const k of raw) {
    if (typeof k === "string" && k.length > 0 && k.length <= MAX_KEY_LENGTH) out.add(k)
    if (out.size >= MAX_KEYS) break
  }
  return [...out]
}

type Transport = "web" | "native"
const slot = (t: Transport, device: string) => `${t}\u0000${device}`

/**
 * #190: which notification each device was sent and has not had cleared, and the clears that still have to reach it.
 *
 * - Every connected app gets a `notifications_cleared` frame for every clear (it closes its own, then nothing is left).
 * - A phone gets a clear PUSH only for a key it was actually sent and that is still outstanding, never the device that
 *   caused the clear (it clears its own) nor one that is looking at the chat. Clears to one phone are gathered for
 *   [debounceMs] and sent as one; after that at most one per [androidGapMs] (Android) or [iosGapMs] (iOS, where a
 *   background push is rationed by the system and dropped when the app was force-quit), the newest keys going last.
 * - Web gets no clear push at all: a web push that shows nothing makes iOS Safari revoke the subscription. Its clears,
 *   like every phone's, ride the next notification that device is sent (`clear` in the payload, applied before it shows)
 *   and the next time it connects (a `notifications_cleared` frame right after the snapshot).
 *
 * Memory only: after a restart nothing is outstanding, so nothing is pushed; the frames still go out.
 */
export function createNotificationLedger(opts: {
  /** The native devices' platforms (registered push tokens). */
  nativePlatform: (device: string) => "ios" | "android" | undefined
  /** Sends a clear push to a native device: iOS as a background push, Android as a data message. */
  sendClear: (device: string, payload: ClearPayload, platform: "ios" | "android") => Promise<unknown>
  broadcast: (frame: NotificationsClearedFrame) => void
  hostId?: () => string | undefined
  debounceMs?: number
  androidGapMs?: number
  iosGapMs?: number
  /** Keys kept per device for its next notification / connect. Oldest are dropped first. */
  maxCarried?: number
  now?: () => number
  log?: Logger
}) {
  const log = opts.log ?? defaultLog
  const now = opts.now ?? Date.now
  const debounce = opts.debounceMs ?? 2_000
  const gapFor = (p: "ios" | "android") => p === "ios" ? (opts.iosGapMs ?? 10 * 60_000) : (opts.androidGapMs ?? 10_000)
  const maxCarried = opts.maxCarried ?? MAX_KEYS

  /** slot → keys sent there and not yet cleared. */
  const outstanding = new Map<string, Set<string>>()
  /** slot → keys cleared since that device was last sent a notification or connected (insertion order = age). */
  const carried = new Map<string, Set<string>>()
  /** native device → the clear push waiting to go. */
  const pending = new Map<string, { keys: Set<string>; timer: ReturnType<typeof setTimeout> }>()
  const lastClearAt = new Map<string, number>()

  function carry(s: string, key: string): void {
    let set = carried.get(s)
    if (!set) carried.set(s, (set = new Set()))
    set.delete(key)
    set.add(key)
    while (set.size > maxCarried) set.delete(set.values().next().value!)
  }

  function fire(device: string): void {
    const p = pending.get(device)
    if (!p) return
    pending.delete(device)
    const platform = opts.nativePlatform(device)
    if (!platform) return
    lastClearAt.set(device, now())
    const keys = [...p.keys].slice(-MAX_KEYS)
    const hostId = opts.hostId?.()
    log.info("notification_clear_push", { device, platform, keys: keys.length })
    void opts.sendClear(device, { clear: keys, ...(hostId ? { hostId } : {}), ts: new Date(now()).toISOString() }, platform).catch(() => {})
  }

  function queueClear(device: string, key: string): void {
    const platform = opts.nativePlatform(device)
    if (!platform) return
    const p = pending.get(device)
    if (p) { p.keys.add(key); return }
    const since = now() - (lastClearAt.get(device) ?? -Infinity)
    const wait = Math.max(debounce, gapFor(platform) - since)
    const timer = setTimeout(() => fire(device), wait)
    ;(timer as { unref?: () => void }).unref?.()
    pending.set(device, { keys: new Set([key]), timer })
  }

  return {
    /** A notification with [key] was sent to [device]: it is outstanding there, and no earlier clear of it may close it. */
    sent(transport: Transport, device: string, key: string): void {
      const s = slot(transport, device)
      let set = outstanding.get(s)
      if (!set) outstanding.set(s, (set = new Set()))
      set.add(key)
      carried.get(s)?.delete(key)
      if (transport === "native") pending.get(device)?.keys.delete(key)
    },

    /** The clears [device] has not had yet, for its next notification or connect; handing them over forgets them. */
    take(transport: Transport, device: string): string[] {
      const s = slot(transport, device)
      const set = carried.get(s)
      if (!set?.size) return []
      carried.delete(s)
      return [...set]
    },

    /** Both transports' carried clears, for a device that just connected (its web tab or its app). */
    takeForConnect(device: string): string[] {
      return [...new Set([...this.take("web", device), ...this.take("native", device)])]
    },

    /**
     * These notifications were seen (a chat read, a prompt answered, a tap or a swipe somewhere): every app is told,
     * and each device they are still on is cleared, except [except] (the device that did it, the ones on the chat).
     */
    cleared(keys: string[], o: { except?: Iterable<string>; reason?: string } = {}): void {
      const clean = cleanKeys(keys)
      if (!clean.length) return
      opts.broadcast({ type: "notifications_cleared", keys: clean })
      const except = new Set(o.except ?? [])
      let devices = 0
      for (const [s, set] of outstanding) {
        const [transport, device] = s.split("\u0000") as [Transport, string]
        let hit = false
        for (const key of clean) {
          if (!set.delete(key)) continue
          hit = true
          if (except.has(device)) continue
          carry(s, key)
          if (transport === "native") queueClear(device, key)
        }
        if (!set.size) outstanding.delete(s)
        if (hit) devices++
      }
      log.info("notifications_cleared", { keys: clean.length, devices, ...(o.reason ? { reason: o.reason } : {}) })
    },

    /** Wraps the web push sender: each notification gets its key and the clears its device has not had. */
    wrapWeb(sender: PushSender): PushSender {
      const decorate = (device: string, payload: PushPayload): { payload: PushPayload; key?: string; took: string[] } => {
        const key = notificationKey(payload)
        const took = this.take("web", device).filter((k) => k !== key)
        return { payload: { ...payload, ...(key ? { key } : {}), ...(took.length ? { clear: took } : {}) }, key, took }
      }
      const self = this
      return {
        async sendToDevice(device, payload) {
          const d = decorate(device, payload)
          const res = await sender.sendToDevice(device, d.payload)
          if (res.ok && d.key) self.sent("web", device, d.key)
          if (!res.ok) for (const k of d.took) carry(slot("web", device), k)
          return res
        },
        // An error toast for one chat's web device; its device is not known here, so it is not tracked.
        sendToChat: (chatId, payload) => {
          const key = notificationKey(payload)
          return sender.sendToChat(chatId, key ? { ...payload, key } : payload)
        },
      }
    },

    /** Wraps the native sender the same way. A push without a [PushPayload.session] (a widget refresh) passes as is. */
    wrapNative(sender: NativePushSender): NativePushSender {
      const self = this
      return {
        ...sender,
        async sendToDevice(device, payload) {
          if (!("session" in payload)) return sender.sendToDevice(device, payload)
          const key = notificationKey(payload)
          const took = self.take("native", device).filter((k) => k !== key)
          const res = await sender.sendToDevice(device, { ...payload, ...(key ? { key } : {}), ...(took.length ? { clear: took } : {}) })
          if (res.ok && key) self.sent("native", device, key)
          if (!res.ok) for (const k of took) carry(slot("native", device), k)
          return res
        },
      }
    },

    stop(): void {
      for (const p of pending.values()) clearTimeout(p.timer)
      pending.clear()
    },
  }
}

export type NotificationLedger = ReturnType<typeof createNotificationLedger>

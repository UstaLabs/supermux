import type { VapidKeys } from "./vapid"
import type { PushSubscriptionStore } from "./subscriptions"
import webpushDefault from "web-push"
import { makeLogger, type Logger } from "../../shared/log"

const defaultLog = makeLogger("core/push/sender")

export interface PushPayload {
  session: string
  sessionId?: string
  text?: string
  kind?: "photo" | "voice" | "audio" | "video" | "video_note" | "document"
  ts: string
  /** The sending host's identity (spec §5). Carried INSIDE the E2E-encrypted
   * native payload (the relay stays blind) so a multi-host client can route the
   * notification + its tap to the right host — the client maps hostId → its local
   * PairedHost recordId. Absent on single-host / pre-multi-host brokers. */
  hostId?: string
  /** #143: set when the notification is an agent's prompt: what a client needs to answer it from the notification. */
  request?: PushRequest
  /** #117: the applet that sent it (supermux.notify): a phone refreshes its applet widgets on it. */
  applet?: string
  /** #79: where a tap on the notification opens the app, as an app route path (e.g. "/settings/channels/request:q_…").
   * Absent: the app's usual target (the session). Apps that predate it ignore it. */
  open?: string
  /** #190: what this notification is about, the same on every device (`chat:<sessionId>`, `request:<id>`, …; see
   * `notificationKey`). Clients tag the notification with it so a clear naming it takes it off. Set by the broker. */
  key?: string
  /** #190: notifications seen elsewhere since this device's last one: closed before this one shows. */
  clear?: string[]
  /**
   * #189: buttons on an applet's notification (with [applet] and an [open] of `/a/<applet>/…`): each runs one of the
   * applet's declared actions (POST /applets/<applet>/widget/actions/<action> {args}) without opening the app; a
   * [PushAction.confirm] one opens the applet instead, where it asks. At most 3.
   */
  actions?: PushAction[]
}

/** #189: one button on an applet's notification. */
export interface PushAction { action: string; title: string; args?: Record<string, string | number | boolean>; confirm?: boolean }

/**
 * #165: "this applet's widget changed", a silent push. No [session], so an app that predates it parses no notification
 * from it and shows nothing; a newer one redraws that host's widgets for [widget] (an applet name).
 */
export interface WidgetRefreshPayload { widget: string; hostId?: string; ts: string }

/** An open prompt, as a notification carries it (inside the encrypted native payload). */
export interface PushRequest {
  requestId: string
  kind: "permission" | "question"
  options: { id: string; label: string }[]
}

export interface WebPushAdapter {
  sendNotification: (
    sub: { endpoint: string; keys: { p256dh: string; auth: string } },
    payload: string,
  ) => Promise<{ statusCode: number }>
}

export interface PushSender {
  sendToChat(chat_id: string, payload: PushPayload): Promise<{ ok: true } | { ok: false; gone: boolean }>
  sendToDevice(device: string, payload: PushPayload): Promise<{ ok: true } | { ok: false; gone: boolean }>
}

export function createPushSender(opts: {
  vapid: VapidKeys
  store: PushSubscriptionStore
  webpushAdapter?: WebPushAdapter
  log?: Logger
}): PushSender {
  const log = opts.log ?? defaultLog
  const webpush: WebPushAdapter = opts.webpushAdapter ?? {
    sendNotification: (sub, payload) => webpushDefault.sendNotification(
      sub as any,
      payload,
      {
        vapidDetails: {
          subject: opts.vapid.subject,
          publicKey: opts.vapid.publicKey,
          privateKey: opts.vapid.privateKey,
        },
        TTL: 60,
      },
    ) as any,
  }

  async function sendToRecord(
    rec: { device: string; endpoint: string; keys: { p256dh: string; auth: string } },
    payload: PushPayload,
  ): Promise<{ ok: true } | { ok: false; gone: boolean }> {
    // Logged like a native push (card #86): push_result / push_target_removed.
    const target = { device: rec.device, transport: "web" }
    try {
      await webpush.sendNotification({ endpoint: rec.endpoint, keys: rec.keys }, JSON.stringify(payload))
      opts.store.markUsed(rec.device)
      log.info("push_result", { ...target, ok: true })
      return { ok: true }
    } catch (err: any) {
      const status: number | undefined = err?.statusCode
      if (status === 404 || status === 410) {
        opts.store.remove(rec.device)
        log.warn("push_target_removed", { ...target, reason: `http_${status}` })
        return { ok: false, gone: true }
      }
      log.warn("push_result", { ...target, ok: false, status, reason: status ? `http_${status}` : "network", err: err?.message ?? String(err) })
      return { ok: false, gone: false }
    }
  }

  async function sendToChat(chat_id: string, payload: PushPayload): Promise<{ ok: true } | { ok: false; gone: boolean }> {
    const rec = opts.store.forChatId(chat_id)
    if (!rec) return { ok: false, gone: false }
    return sendToRecord(rec, payload)
  }

  async function sendToDevice(device: string, payload: PushPayload): Promise<{ ok: true } | { ok: false; gone: boolean }> {
    const rec = opts.store.get(device)
    if (!rec) return { ok: false, gone: false }
    return sendToRecord(rec, payload)
  }

  return { sendToChat, sendToDevice }
}

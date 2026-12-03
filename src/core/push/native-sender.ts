import type { PushPayload, WidgetRefreshPayload } from "./sender"
import type { ClearPayload } from "./clear"
import type { DevicePushTokenStore } from "./device-tokens"

export interface PlatformPushAdapter {
  /** `reason` names why Apple or Google refused it, e.g. "apns_400_BadDeviceToken". */
  send(token: string, payload: PushPayload, opts?: { silent?: boolean }): Promise<{ ok: true } | { ok: false; gone: boolean; reason?: string }>
}

export interface NativePushSender {
  sendToDevice(device: string, payload: PushPayload | WidgetRefreshPayload | ClearPayload): Promise<{ ok: true } | { ok: false; gone: boolean }>
  /** #165: a push that wakes the app without showing anything; absent or refused where the relay can't send one. */
  sendSilentToDevice?(device: string, payload: WidgetRefreshPayload | ClearPayload): Promise<{ ok: true } | { ok: false; gone: boolean }>
}

export function createNativePushSender(opts: {
  store: DevicePushTokenStore
  apns: PlatformPushAdapter
  fcm: PlatformPushAdapter
}): NativePushSender {
  return {
    async sendToDevice(device, payload) {
      const row = opts.store.get(device)
      if (!row) return { ok: false, gone: true }
      const adapter = row.platform === "ios" ? opts.apns : opts.fcm
      const res = await adapter.send(row.token, payload as PushPayload)
      if (res.ok === false && res.gone) opts.store.remove(device)
      return res
    },
  }
}

/**
 * #79 Channels: the public path a connector's service calls back on (Meta's WhatsApp Business
 * webhook; Telegram's webhook mode). It is served WITHOUT device auth on purpose: the service
 * cannot hold a device credential, so the connector verifies the service's own proof instead
 * (Meta's X-Hub-Signature-256, Telegram's secret_token header) before reading anything.
 *
 *   /channels/hooks/<service>/<account id>
 */
export const CHANNELS_HOOK_PREFIX = "/channels/hooks/"

const RE = /^\/channels\/hooks\/([a-z][a-z_]{0,31})\/(a_[A-Za-z0-9_-]{1,64})\/?$/

export function matchChannelsHook(pathname: string): { service: string; account: string } | undefined {
  const m = RE.exec(pathname)
  return m ? { service: m[1]!, account: m[2]! } : undefined
}

/** The full public URL Settings shows ("paste this into Meta"). */
export function channelsHookUrl(publicOrigin: string, service: string, account: string): string {
  return `${publicOrigin.replace(/\/+$/, "")}${CHANNELS_HOOK_PREFIX}${service}/${account}`
}

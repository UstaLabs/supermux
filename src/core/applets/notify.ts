// #189: what supermux.notify carries besides its text: where in the applet a tap lands (`path`) and up to three buttons
// that run the applet's declared actions (applet.json "widget.actions") from the notification itself.
import type { WidgetConfig } from "./widget"

/** One button on an applet's notification: a declared action, its arguments, and whether the applet confirms it. */
export interface NotifyAction {
  action: string
  title: string
  args?: Record<string, string | number | boolean>
  /** The action is marked "confirm": true, so the button opens the applet (at the notification's path) instead. */
  confirm?: boolean
}

export interface NotifyExtras { path?: string; actions?: NotifyAction[] }

/** At most this many buttons: what every phone shows without folding them away. */
export const NOTIFY_MAX_ACTIONS = 3
const ARGS_MAX_BYTES = 256

/**
 * A place inside the applet: "/runs/today", "#card/42", "/board?x=1#top". Never another site ("//host", a scheme), never
 * out of the applet's folder of links ("..", even percent-encoded), at most 300 characters.
 */
export function appletInnerPath(x: string): boolean {
  if (x.length === 0 || x.length > 300) return false
  if (!(x.startsWith("/") || x.startsWith("#"))) return false // platform-ok: url
  if (x.startsWith("//") || x.includes("\\")) return false
  if (/[\u0000-\u001f\u007f\s]/.test(x)) return false
  // Only the part before ? and # is a path; a ".." there would lead to /a/<another applet>/.
  const pathPart = x.split(/[?#]/)[0]!
  let decoded: string
  try { decoded = decodeURIComponent(pathPart) } catch { return false }
  if (decoded.includes("\\")) return false
  return !decoded.split("/").some((seg) => seg === "..") // platform-ok: url path segments
}

function args(x: unknown): Record<string, string | number | boolean> | undefined | null {
  if (x === undefined || x === null) return undefined
  if (typeof x !== "object" || Array.isArray(x)) return null
  const out: Record<string, string | number | boolean> = {}
  const entries = Object.entries(x as Record<string, unknown>)
  if (entries.length > 8) return null
  for (const [k, v] of entries) {
    if (!/^[a-zA-Z0-9_]{1,32}$/.test(k)) return null
    if (typeof v === "string") { if (v.length > 200) return null; out[k] = v }
    else if ((typeof v === "number" && Number.isFinite(v)) || typeof v === "boolean") out[k] = v
    else return null
  }
  return Object.keys(out).length ? out : undefined
}

/**
 * Reads notify's `path` and `actions` against the applet's own declarations. A mistake is an error the caller sees (the
 * notification is not sent), never a button silently left out: an agent learns at once what to fix.
 */
export function parseNotifyExtras(
  path: unknown,
  actions: unknown,
  applet: { title: string; widget?: WidgetConfig; hasServer: boolean },
): { ok: true; extras: NotifyExtras } | { ok: false; error: string } {
  const extras: NotifyExtras = {}
  if (path !== undefined && path !== null && path !== "") {
    if (typeof path !== "string" || !appletInnerPath(path.trim())) {
      return { ok: false, error: `path must be a place inside the applet, starting with / or # (e.g. "/runs/today", "#card/42"), at most 300 characters, without ".."` }
    }
    extras.path = path.trim()
  }
  if (actions !== undefined && actions !== null) {
    if (!Array.isArray(actions)) return { ok: false, error: `actions must be a list: [{"action": "…", "args": {…}}]` }
    if (actions.length > NOTIFY_MAX_ACTIONS) return { ok: false, error: `at most ${NOTIFY_MAX_ACTIONS} actions on a notification` }
    if (actions.length > 0 && !applet.hasServer) return { ok: false, error: `${applet.title} has no server, so its notifications can't have actions` }
    const out: NotifyAction[] = []
    for (const [i, raw] of actions.entries()) {
      const ref = typeof raw === "string" ? { action: raw } : raw
      if (!ref || typeof ref !== "object" || Array.isArray(ref)) return { ok: false, error: `actions[${i}] must be {"action": "…", "args": {…}}` }
      const r = ref as Record<string, unknown>
      const name = typeof r.action === "string" ? r.action.trim() : ""
      const def = name ? applet.widget?.actions[name] : undefined
      if (!def) return { ok: false, error: `actions[${i}]: "${name}" isn't in applet.json "widget.actions"` }
      const a = args(r.args)
      if (a === null) return { ok: false, error: `actions[${i}].args must be an object of up to 8 text (≤200 characters), number or true/false values` }
      // A phone's push holds about 4 KB in all, sealed: the buttons get a small share of it.
      if (a && new TextEncoder().encode(JSON.stringify(a)).length > ARGS_MAX_BYTES) return { ok: false, error: `actions[${i}].args are over ${ARGS_MAX_BYTES} bytes: send an id and look the rest up in your server` }
      out.push({ action: name, title: def.title || name, ...(a ? { args: a } : {}), ...(def.confirm ? { confirm: true } : {}) })
    }
    if (out.length) extras.actions = out
  }
  return { ok: true, extras }
}

/**
 * The route a tap opens, as the push carries it (PushPayload.open): the applet's own link, `/a/<name>/` plus the path.
 * The web app opens it as it is; the native apps read the applet and the place back out of it.
 */
export function appletOpenRoute(name: string, path?: string): string {
  const inner = path ? (path.startsWith("/") ? path.slice(1) : path) : "" // platform-ok: url
  return `/a/${encodeURIComponent(name)}/${inner}`
}

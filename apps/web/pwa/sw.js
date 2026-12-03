// Supermux service worker. Committed as plain JS (no build step) and staged to the
// root of the served tree by `apps/web/build.gradle.kts` — NOT via
// `src/wasmJsMain/resources/`, whose files webpack copies into the dist root where
// the staging pass would content-hash them into `assets/sw-<hash>.js`.
//
// This worker deliberately has NO fetch handler. A fetch handler (the old
// workbox precache) puts service-worker startup on the critical path of every
// navigation; on cold-started Android Chrome that startup is a lottery
// (0.1s–14s measured, occasionally wedging forever) and was the root cause of
// minutes-long blank screens on phones whose OS kills Chrome between uses.
// Without a fetch handler the browser skips the worker for all requests:
// navigations go straight to network, assets ride the immutable HTTP cache +
// CDN edge. The worker exists only for Web Push.

self.skipWaiting()
self.addEventListener("activate", (event) => {
  event.waitUntil(
    (async () => {
      await self.clients.claim()
      // Drop the old precache storage (~3MB/device) left behind by the
      // previous workbox worker — nothing reads it anymore.
      for (const key of await caches.keys()) {
        if (key.includes("precache")) await caches.delete(key)
      }
    })(),
  )
})

// #79: an app route a notification about a place (not a chat) opens: a stranger's request no Agent has yet. Only
// routes into Settings are honoured, so a push cannot send the app anywhere it likes.
function openRoute(data) {
  const open = typeof data.open === "string" ? data.open : ""
  return open.startsWith("/settings/") && !open.includes("//") ? open : null
}

// #189: an applet's notification opens the applet's own page (`/a/<applet>/<place>`, supermux.notify's route), in its
// own tab. Only that applet's pages: the place must not climb out of it ("..", even encoded) or name another site.
function appletRoute(data) {
  const open = typeof data.open === "string" ? data.open : ""
  const name = typeof data.applet === "string" ? data.applet : ""
  const prefix = `/a/${encodeURIComponent(name)}/`
  if (!name || !open.startsWith(prefix) || open.includes("\\") || open.length > prefix.length + 300) return null
  const path = open.slice(prefix.length).split(/[?#]/)[0]
  if (path.startsWith("/")) return null
  let decoded
  try { decoded = decodeURIComponent(path) } catch { return null }
  return decoded.split("/").includes("..") ? null : open
}

// #189: an applet notification's buttons, as the browser shows them (some show two, Safari none).
function appletActions(data) {
  if (!appletRoute(data) || !Array.isArray(data.actions)) return []
  return data.actions
    .filter((a) => a && typeof a.action === "string" && typeof a.title === "string")
    .slice(0, 3)
}

function isSessionPath(url, sessionId) {
  try {
    const path = new URL(url).pathname
    return path === `/s/${sessionId}`
  } catch {
    return false
  }
}

// iOS Safari REVOKES the push subscription when a delivered push shows no notification, so
// every `push` event must end in a `showNotification` — including the ones we cannot read.
// "Supermux" is the app's own name as `index.html`'s <title> spells it; the manifest keeps the
// lowercase form for install-label parity with the Vue app, and these two are allowed to differ.
function fallbackNotification() {
  return self.registration.showNotification("Supermux", { body: "New activity" })
}

self.addEventListener("push", (event) => {
  if (!event.data) {
    event.waitUntil(fallbackNotification())
    return
  }
  let data
  try {
    data = event.data.json()
  } catch {
    event.waitUntil(fallbackNotification())
    return
  }

  event.waitUntil(
    // #190: what was seen on another device since the last push goes first. Still always a notification after it:
    // iOS Safari revokes the subscription of a push that shows nothing, so a clear never comes as a push of its own.
    closeKeys(clearOf(data)).then(() =>
    // A payload with no `session` would title the notification "undefined".
    self.registration.showNotification(data.session ?? "Supermux", {
      body: data.text ?? "New message",
      icon: "/icons/icon-192.png",
      badge: "/icons/icon-192.png",
      // One notification per chat: a newer message replaces the older (kept in lockstep with
      // `lib/notifications.ts` `notificationTag`, which clears this set when the chat opens).
      tag: openRoute(data) ? `cmux:${openRoute(data)}` : appletRoute(data) ? `cmux:${appletRoute(data)}` : `cmux:${data.sessionId ?? data.session}`,
      // Re-alert (sound/vibrate) when a replacement lands, so a new message in an already-shown
      // chat isn't a silent in-place swap.
      renotify: true,
      data: {
        session: data.session, sessionId: data.sessionId, ts: data.ts, open: openRoute(data),
        applet: appletRoute(data) ? data.applet : undefined, appletOpen: appletRoute(data), appletActions: appletActions(data),
        key: keyOf(data),
      },
      actions: appletActions(data).map((a, i) => ({ action: `a${i}`, title: a.title })),
      requireInteraction: false,
    })),
  )
})

// #189: opens (or brings back, at that place) the applet's own tab.
async function openApplet(data) {
  const target = new URL(data.appletOpen, self.location.origin)
  const prefix = `/a/${encodeURIComponent(data.applet)}/`
  const clients = await self.clients.matchAll({ type: "window", includeUncontrolled: true })
  const tab = clients.find((c) => { try { return new URL(c.url).pathname.startsWith(prefix) } catch { return false } })
  if (tab) {
    await tab.focus()
    // Only when the notification names a place: a bare tap brings the tab back as it was.
    if (target.pathname !== prefix || target.search || target.hash) {
      try { await tab.navigate(target.href); return } catch { /* not ours to steer: a new tab below */ }
    } else return
  }
  await self.clients.openWindow(target.href)
}

// #189: a button: runs the applet's declared action on the broker (this tab's sign-in), opening nothing. A failure says
// why in a short notification of its own.
async function runAppletAction(data, a) {
  let why = null
  try {
    const res = await fetch(`/applets/${encodeURIComponent(data.applet)}/widget/actions/${encodeURIComponent(a.action)}`, {
      method: "POST",
      credentials: "same-origin",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ args: a.args ?? {} }),
    })
    if (!res.ok) why = (await res.json().catch(() => ({}))).error ?? `HTTP ${res.status}`
  } catch (e) {
    why = String((e && e.message) || e)
  }
  if (why !== null) {
    await self.registration.showNotification(data.session ?? "Supermux", {
      body: `Couldn't do “${a.title}”: ${why}`,
      icon: "/icons/icon-192.png",
      badge: "/icons/icon-192.png",
      tag: `cmux:${data.appletOpen}`,
      data: { ...data, appletActions: [] },
    })
  }
}

self.addEventListener("notificationclick", (event) => {
  event.notification.close()
  const data = event.notification.data ?? {}
  // #190: a tap is "seen": the broker takes the same notification off his other devices.
  if (data.key) event.waitUntil(reportSeen(data.key))
  if (data.appletOpen && data.applet) {
    const a = /^a\d$/.test(event.action ?? "") ? (data.appletActions ?? [])[Number(event.action.slice(1))] : null
    event.waitUntil(a && !a.confirm ? runAppletAction(data, a) : openApplet(data))
    return
  }
  const sessionId = data.sessionId
  const open = openRoute(data)
  if (!sessionId && !open) {
    event.waitUntil(self.clients.openWindow("/"))
    return
  }
  const targetUrl = open ?? `/s/${sessionId}`

  const promise = (async () => {
    const clients = await self.clients.matchAll({ type: "window", includeUncontrolled: true })
    const exact = open ? null : clients.find((c) => isSessionPath(c.url, sessionId))
    if (exact) {
      await exact.focus()
      return
    }
    const anyTab = clients[0]
    if (anyTab) {
      await anyTab.focus()
      anyTab.postMessage({ type: "navigate", to: targetUrl })
    } else {
      await self.clients.openWindow(targetUrl)
    }
  })()

  event.waitUntil(promise)
})

// ── #190: a notification seen on one device comes off the others ──────────────────────────────────────────────────

// What it is about, the same on every device: the push's `key` (the broker sets it), else its chat's (an older broker).
function keyOf(data) {
  if (typeof data.key === "string" && data.key) return data.key
  return data.sessionId ? `chat:${data.sessionId}` : undefined
}

function clearOf(data) {
  return Array.isArray(data.clear) ? data.clear.filter((k) => typeof k === "string" && k).slice(0, 50) : []
}

// Closes the shown notifications with these keys (one shown before keys existed: its chat's tag).
async function closeKeys(keys) {
  if (!keys.length) return
  const wanted = new Set(keys)
  const tags = new Set(keys.filter((k) => k.startsWith("chat:")).map((k) => `cmux:${k.slice(5)}`))
  let shown = []
  try { shown = await self.registration.getNotifications() } catch { return }
  for (const n of shown) {
    if ((n.data && wanted.has(n.data.key)) || tags.has(n.tag)) { try { n.close() } catch {} }
  }
}

// Tells the broker this notification was seen here (this site's sign-in); it takes it off every other device.
async function reportSeen(key) {
  try {
    await fetch("/notifications/seen", {
      method: "POST",
      credentials: "same-origin",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ keys: [key] }),
    })
  } catch {}
}

// A swipe-away (Chrome, Firefox; Safari does not tell the worker) is "seen" too.
self.addEventListener("notificationclose", (event) => {
  const key = event.notification.data && event.notification.data.key
  if (key) event.waitUntil(reportSeen(key))
})

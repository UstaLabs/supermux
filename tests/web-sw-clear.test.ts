// #190: the web app's service worker, run in a fake worker scope: a notification seen on another device comes off this
// browser with its next push, and a tap or a swipe here is reported seen.
import { expect, test } from "bun:test"
import { readFileSync } from "fs"
import { join } from "path"
import vm from "vm"

const SRC = readFileSync(join(import.meta.dir, "..", "apps", "web", "pwa", "sw.js"), "utf8")

function worker() {
  const listeners: Record<string, (e: any) => void> = {}
  const shown: { title: string; o: any; closed: boolean; close: () => void; data: any; tag: string }[] = []
  const fetched: { url: string; body: any }[] = []
  const self: any = {
    location: { origin: "https://h.example" },
    skipWaiting() {},
    addEventListener: (t: string, f: any) => { listeners[t] = f },
    registration: {
      showNotification: async (title: string, o: any) => {
        const n = { title, o, closed: false, data: o.data, tag: o.tag, close() { n.closed = true } }
        shown.push(n)
      },
      getNotifications: async () => shown.filter((n) => !n.closed),
    },
    clients: { matchAll: async () => [], openWindow: async () => {}, claim: async () => {} },
  }
  const fetchFn = async (url: string, init: any) => { fetched.push({ url, body: JSON.parse(init.body) }); return new Response("{}", { status: 200 }) }
  vm.runInNewContext(SRC, { self, caches: { keys: async () => [] }, fetch: fetchFn, URL, Response, console })
  const run = async (type: string, e: any) => {
    const ps: Promise<unknown>[] = []
    listeners[type]!({ ...e, waitUntil: (x: Promise<unknown>) => { ps.push(x) } })
    await Promise.all(ps)
  }
  const push = (data: any) => run("push", { data: { json: () => data } })
  return { run, push, shown, fetched, listeners }
}

test("a notification keeps its key; one from an older broker gets its chat's", async () => {
  const w = worker()
  await w.push({ session: "a", sessionId: "s1", ts: "t1", key: "request:r1" })
  await w.push({ session: "b", sessionId: "s2", ts: "t2" })
  expect(w.shown.map((n) => n.data.key)).toEqual(["request:r1", "chat:s2"])
})

test("the clears a push carries close those notifications first, then it shows", async () => {
  const w = worker()
  await w.push({ session: "a", sessionId: "s1", ts: "t1", key: "chat:s1" })
  await w.push({ session: "x", ts: "t1", key: "applet:todo" })
  await w.push({ session: "b", sessionId: "s2", ts: "t2", key: "chat:s2", clear: ["chat:s1", "applet:todo"] })
  expect(w.shown.map((n) => [n.data.key, n.closed])).toEqual([["chat:s1", true], ["applet:todo", true], ["chat:s2", false]])
})

test("a notification shown before keys existed is closed by its chat's tag", async () => {
  const w = worker()
  await w.push({ session: "a", sessionId: "s1", ts: "t1" })
  w.shown[0]!.data = { sessionId: "s1" } // what an older worker stored
  await w.push({ session: "b", sessionId: "s2", ts: "t2", clear: ["chat:s1"] })
  expect(w.shown[0]!.closed).toBe(true)
})

test("a tap and a swipe-away are reported seen", async () => {
  const w = worker()
  await w.push({ session: "a", sessionId: "s1", ts: "t1", key: "chat:s1" })
  await w.run("notificationclick", { notification: { close() {}, data: w.shown[0]!.data }, action: "" })
  await w.run("notificationclose", { notification: { data: { key: "applet:todo" } } })
  expect(w.fetched).toEqual([
    { url: "/notifications/seen", body: { keys: ["chat:s1"] } },
    { url: "/notifications/seen", body: { keys: ["applet:todo"] } },
  ])
})

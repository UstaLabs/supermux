// #189: the web app's service worker, run in a fake worker scope: an applet's notification opens the applet's own page,
// and its buttons run the applet's actions on the broker without opening anything.
import { expect, test } from "bun:test"
import { readFileSync } from "fs"
import { join } from "path"
import vm from "vm"

const SRC = readFileSync(join(import.meta.dir, "..", "apps", "web", "pwa", "sw.js"), "utf8")

function worker(opts: { tabs?: string[]; fetch?: (url: string, init: any) => Promise<Response> } = {}) {
  const listeners: Record<string, (e: any) => void> = {}
  const shown: { title: string; o: any }[] = []
  const opened: string[] = []
  const navigated: string[] = []
  const fetched: { url: string; body: any }[] = []
  const tabs = (opts.tabs ?? []).map((url) => ({
    url, focus: async () => {}, postMessage: () => {}, navigate: async (u: string) => { navigated.push(u) },
  }))
  const self: any = {
    location: { origin: "https://h.example" },
    skipWaiting() {},
    addEventListener: (t: string, f: any) => { listeners[t] = f },
    registration: { showNotification: async (title: string, o: any) => { shown.push({ title, o }) } },
    clients: { matchAll: async () => tabs, openWindow: async (u: string) => { opened.push(u) }, claim: async () => {} },
  }
  const fetchFn = async (url: string, init: any) => { fetched.push({ url, body: JSON.parse(init.body) }); return opts.fetch ? opts.fetch(url, init) : new Response("{}", { status: 200 }) }
  vm.runInNewContext(SRC, { self, caches: { keys: async () => [] }, fetch: fetchFn, URL, Response, console })
  const run = async (type: string, e: any) => { let p: Promise<unknown> = Promise.resolve(); listeners[type]!({ ...e, waitUntil: (x: Promise<unknown>) => { p = x } }); await p }
  return { run, shown, opened, navigated, fetched }
}

const payload = {
  session: "Issues", text: "#164 waits", ts: "t", applet: "issues", open: "/a/issues/#card/164",
  actions: [{ action: "tested", title: "Tested", args: { id: 164 } }, { action: "drop", title: "Drop", confirm: true }],
}

test("an applet's notification carries its buttons and opens the applet at its place", async () => {
  const w = worker()
  await w.run("push", { data: { json: () => payload } })
  expect(w.shown[0]!.o.actions).toEqual([{ action: "a0", title: "Tested" }, { action: "a1", title: "Drop" }])
  await w.run("notificationclick", { notification: { close() {}, data: w.shown[0]!.o.data }, action: "" })
  expect(w.opened).toEqual(["https://h.example/a/issues/#card/164"])
})

test("an open tab of the applet comes back and goes to the place", async () => {
  const w = worker({ tabs: ["https://h.example/s/abc", "https://h.example/a/issues/"] })
  await w.run("push", { data: { json: () => payload } })
  await w.run("notificationclick", { notification: { close() {}, data: w.shown[0]!.o.data }, action: "" })
  expect(w.navigated).toEqual(["https://h.example/a/issues/#card/164"])
  expect(w.opened).toEqual([])
})

test("a button runs the action without opening anything; a confirm one opens the applet; a failure says why", async () => {
  const w = worker({ fetch: async () => new Response(JSON.stringify({ error: "Issues isn't running" }), { status: 409 }) })
  await w.run("push", { data: { json: () => payload } })
  const data = w.shown[0]!.o.data
  await w.run("notificationclick", { notification: { close() {}, data }, action: "a0" })
  expect(w.fetched).toEqual([{ url: "/applets/issues/widget/actions/tested", body: { args: { id: 164 } } }])
  expect(w.opened).toEqual([])
  expect(w.shown[1]!.o.body).toBe("Couldn't do “Tested”: Issues isn't running")
  await w.run("notificationclick", { notification: { close() {}, data }, action: "a1" })
  expect(w.fetched.length).toBe(1)
  expect(w.opened).toEqual(["https://h.example/a/issues/#card/164"])
})

test("a route that climbs out of the applet, or names another, is no applet's", async () => {
  for (const open of ["/a/issues/../mail/", "/a/issues/x/%2e%2e/y", "/a/mail/", "/a/issues//evil.example"]) {
    const w = worker()
    await w.run("push", { data: { json: () => ({ ...payload, open }) } })
    expect(w.shown[0]!.o.data.appletOpen).toBeNull()
    expect(w.shown[0]!.o.actions).toEqual([])
  }
})

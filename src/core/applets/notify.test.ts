import { expect, test } from "bun:test"
import { appletInnerPath, appletOpenRoute, parseNotifyExtras } from "./notify"

test("a notification's path stays inside the applet", () => {
  for (const ok of ["/", "/runs/today", "#card/42", "/board?x=1#top", "/a%20b", "/x/..y"]) expect(appletInnerPath(ok)).toBe(true)
  for (const bad of ["", "runs", "//evil.example", "https://evil.example", "/../mail/", "/x/%2e%2e/y", "/a\\b", "/a b", "/a\nb", "/" + "x".repeat(300), "/%zz"]) {
    expect(appletInnerPath(bad)).toBe(false)
  }
  // After ? or # anything goes: it never leaves the page.
  expect(appletInnerPath("/runs?back=/../x")).toBe(true)
})

test("the open route is the applet's own link plus the path", () => {
  expect(appletOpenRoute("issues")).toBe("/a/issues/")
  expect(appletOpenRoute("issues", "/runs/today")).toBe("/a/issues/runs/today")
  expect(appletOpenRoute("issues", "#card/42")).toBe("/a/issues/#card/42")
})

test("actions take only declared ones, with their title and confirm, and checked args", () => {
  const widget = { actions: { snooze: { title: "Snooze", method: "POST" as const, path: "/api/{id}/snooze", confirm: false } } }
  const r = parseNotifyExtras(undefined, [{ action: "snooze", args: { id: "a1", hours: 2, all: false } }], { title: "T", widget, hasServer: true })
  expect(r).toEqual({ ok: true, extras: { actions: [{ action: "snooze", title: "Snooze", args: { id: "a1", hours: 2, all: false } }] } })
  expect(parseNotifyExtras(undefined, [{ action: "snooze", args: { id: { nested: 1 } } }], { title: "T", widget, hasServer: true }).ok).toBe(false)
  expect(parseNotifyExtras(undefined, [{ action: "snooze", args: [1] }], { title: "T", widget, hasServer: true }).ok).toBe(false)
  expect(parseNotifyExtras(undefined, [{ action: "snooze", args: { a: "x".repeat(200), b: "y".repeat(100) } }], { title: "T", widget, hasServer: true }).ok).toBe(false)
  expect(parseNotifyExtras(undefined, "snooze", { title: "T", widget, hasServer: true }).ok).toBe(false)
  expect(parseNotifyExtras(undefined, [], { title: "T", widget, hasServer: false })).toEqual({ ok: true, extras: {} })
  expect(parseNotifyExtras("", null, { title: "T", hasServer: false })).toEqual({ ok: true, extras: {} })
})

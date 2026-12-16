import { expect, test } from "bun:test"
import { SERVICE_WINDOW_MS, ServiceWindows, windowState } from "./window"

test("windowState: open for 24 h after the last customer message", () => {
  const t = Date.parse("2026-12-02T10:00:00Z")
  expect(windowState(undefined, t)).toEqual({ open: false, remainingMs: 0 })
  expect(windowState("2026-12-02T09:00:00Z", t)).toEqual({ open: true, closesAt: "2026-12-03T09:00:00.000Z", remainingMs: 23 * 3600e3 })
  expect(windowState("2026-12-01T09:00:00Z", t).open).toBe(false)
  expect(windowState("garbage", t).open).toBe(false)
})

test("ServiceWindows: newer inbound extends, older is ignored, 131047 closes, persist sees it all", () => {
  const seen: Array<[string, string | undefined]> = []
  const w = new ServiceWindows({ a: "2026-12-02T08:00:00Z" }, (k, v) => seen.push([k, v]))
  const now = Date.parse("2026-12-02T10:00:00Z")
  w.inbound("a", "2026-12-02T07:00:00Z")
  expect(seen).toEqual([])
  w.inbound("a", "2026-12-02T09:00:00Z")
  expect(w.state("a", now).remainingMs).toBe(SERVICE_WINDOW_MS - 3600e3)
  w.closed("a")
  expect(w.state("a", now).open).toBe(false)
  expect(seen).toEqual([["a", "2026-12-02T09:00:00Z"], ["a", undefined]])
  expect(w.snapshot()).toEqual({})
})

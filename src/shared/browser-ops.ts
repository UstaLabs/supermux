/** #191: the `supermux browser …` verbs a device runs, and the broker ops behind the whole noun (CLI-only, never MCP). */
export const BROWSER_VERBS = [
  "open", "navigate", "back", "forward", "reload", "read", "click", "type", "select", "press", "scroll", "hover",
  "upload", "screenshot", "wait", "dialog", "ask", "release",
] as const
export const BROWSER_OPS: string[] = ["browser_tabs", "browser_close", ...BROWSER_VERBS.map((v) => `browser_${v}`)]
export const BROWSER_OP_SET = new Set(BROWSER_OPS)

/** How long the broker waits for the device, per verb; the CLI waits 15 s longer. `timeout` is in seconds. */
export function verbTimeoutMs(verb: string, args: Record<string, unknown>): number {
  const t = typeof args.timeout === "number" && args.timeout > 0 ? Math.min(args.timeout, 3600) * 1000 : undefined
  if (verb === "ask") return t ?? 10 * 60_000
  if (verb === "wait") return t ?? 30_000
  // The device fetches the files, then hands them to the page.
  if (verb === "upload") return 120_000
  if (verb === "open" || verb === "navigate" || verb === "back" || verb === "forward" || verb === "reload") return 60_000
  return 30_000
}

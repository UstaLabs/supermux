/**
 * The 24-hour customer service window.
 *
 * A business may send free-form messages (text, media, reactions) to a customer only within 24
 * hours of that customer's last message. Outside it, only an approved template goes through;
 * anything else fails with Graph error 131047. Each new inbound message re-opens the window.
 *
 * We track it from what the connector has seen, so the composer can show "closes in 3 h" and the
 * room rules can refuse (or offer a template) BEFORE a send fails at Meta. Meta stays the
 * authority: a 131047 on send closes our copy of the window too.
 */

export const SERVICE_WINDOW_MS = 24 * 60 * 60 * 1000

export interface WindowState {
  open: boolean
  /** ISO time the window closes (or closed); undefined if the customer never wrote. */
  closesAt?: string
  /** Milliseconds left; 0 when closed. */
  remainingMs: number
}

export function windowState(lastInboundAt: string | undefined, now: number = Date.now()): WindowState {
  if (!lastInboundAt) return { open: false, remainingMs: 0 }
  const t = Date.parse(lastInboundAt)
  if (!Number.isFinite(t)) return { open: false, remainingMs: 0 }
  const closes = t + SERVICE_WINDOW_MS
  const remainingMs = Math.max(0, closes - now)
  return { open: remainingMs > 0, closesAt: new Date(closes).toISOString(), remainingMs }
}

/**
 * Per-customer last-inbound times for one account. The connector persists it through the
 * `persist` callback (the broker's store), so a restart keeps every open window.
 */
export class ServiceWindows {
  private readonly last = new Map<string, string>()

  constructor(initial?: Record<string, string>, private readonly persist?: (waId: string, lastInboundAt: string | undefined) => void) {
    for (const [k, v] of Object.entries(initial ?? {})) this.last.set(k, v)
  }

  /** A customer message arrived (only customer-initiated messages open the window; our echoes and statuses do not). */
  inbound(waId: string, ts: string): void {
    const prev = this.last.get(waId)
    if (prev && Date.parse(prev) >= Date.parse(ts)) return
    this.last.set(waId, ts)
    this.persist?.(waId, ts)
  }

  /** Meta refused a send with 131047: whatever we believed, the window is closed. */
  closed(waId: string): void {
    if (!this.last.has(waId)) return
    this.last.delete(waId)
    this.persist?.(waId, undefined)
  }

  state(waId: string, now: number = Date.now()): WindowState {
    return windowState(this.last.get(waId), now)
  }

  snapshot(): Record<string, string> {
    return Object.fromEntries(this.last)
  }
}

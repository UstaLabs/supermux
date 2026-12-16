/**
 * IMAP plumbing shared by the watcher, the room picker and the Sent copy:
 * connection options with TLS rules, and error classification.
 */

import { ImapFlow, type ImapFlowOptions } from "imapflow"
import { loginFor } from "./presets"
import type { EmailAccountConfig } from "./types"

const LOOPBACK = new Set(["127.0.0.1", "::1", "localhost"])

export function imapOptions(cfg: EmailAccountConfig): ImapFlowOptions {
  if (cfg.allowPlaintext && !LOOPBACK.has(cfg.imap.host)) {
    throw new Error("plaintext IMAP is allowed only on loopback (a local test server)")
  }
  return {
    host: cfg.imap.host,
    port: cfg.imap.port,
    secure: cfg.imap.secure,
    // Not implicit TLS: STARTTLS is required, never optional, unless this is a loopback test server.
    ...(cfg.imap.secure ? {} : { doSTARTTLS: cfg.allowPlaintext ? false : true }),
    auth: { user: loginFor(cfg), pass: cfg.password },
    logger: false,
    // Gmail drops an IDLE after ~29 min and some NATs much sooner; restart it every 4 min.
    maxIdleTime: 4 * 60_000,
    // The watcher's connection does nothing but idle: start IDLE right after each catch-up
    // (imapflow's default waits 15 s, and mail in that gap would wait for the next command).
    autoIdleDelay: 500,
    connectionTimeout: 30_000,
    greetingTimeout: 20_000,
    socketTimeout: 10 * 60_000,
    clientInfo: { name: "supermux" },
    ...(cfg.allowSelfSigned ? { tls: { rejectUnauthorized: false } } : {}),
  }
}

export function newImap(cfg: EmailAccountConfig): ImapFlow {
  return new ImapFlow(imapOptions(cfg))
}

export type ImapErrorKind = "auth" | "folder_missing" | "network" | "other"

export function classifyImapError(err: unknown): ImapErrorKind {
  const e = err as { authenticationFailed?: boolean; serverResponseCode?: string; responseText?: string; code?: string; message?: string }
  if (e?.authenticationFailed) return "auth"
  const code = e?.serverResponseCode?.toUpperCase()
  if (code === "AUTHENTICATIONFAILED" || code === "AUTHORIZATIONFAILED") return "auth"
  if (code === "NONEXISTENT") return "folder_missing"
  const text = `${e?.responseText ?? ""} ${e?.message ?? ""}`
  if (/mailbox (does not|doesn'?t) exist|no such (mailbox|folder)|unknown mailbox|folder not found/i.test(text)) return "folder_missing"
  if (/invalid credentials|authentication failed|application-specific password|web login required|LOGIN failed/i.test(text)) return "auth"
  if (e?.code && /^(ECONN|ETIMEDOUT|ENOTFOUND|EAI_AGAIN|EHOSTUNREACH|ENETUNREACH|EPIPE|ECONNRESET|NoConnection|ClosedAfterConnectTLS|ETIMEOUT)/.test(e.code)) return "network"
  return "other"
}

export function errorText(err: unknown): string {
  const e = err as { responseText?: string; message?: string }
  return (e?.responseText || e?.message || String(err)).slice(0, 300)
}

/** One-shot: log in, run `fn`, log out (closing the socket even when `fn` throws). */
export async function withImap<T>(cfg: EmailAccountConfig, fn: (c: ImapFlow) => Promise<T>): Promise<T> {
  const c = newImap(cfg)
  c.on("error", () => {}) // surfaced through the awaited call instead
  await c.connect()
  try {
    return await fn(c)
  } finally {
    await c.logout().catch(() => c.close())
  }
}

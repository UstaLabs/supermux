/**
 * Server presets for the connect step. Values from each provider's own help
 * pages (checked 2 Dec 2026).
 *
 * Outlook.com is listed but marked `oauthOnly`: Microsoft now refuses basic
 * auth, app passwords included, for IMAP/SMTP on personal Outlook.com
 * mailboxes, and requires its own OAuth sign-in. The connect step shows that
 * instead of letting the owner type a password that will be refused. A
 * Microsoft 365 work mailbox whose admin still allows it can use Custom.
 */

import type { EmailPresetId, ServerEndpoint } from "./types"

export interface EmailPreset {
  id: EmailPresetId
  label: string
  imap: ServerEndpoint
  smtp: ServerEndpoint
  /** The server files a copy of what SMTP sends in Sent by itself (Gmail does); others need an IMAP APPEND. */
  smtpSavesSent: boolean
  /** Where the owner makes an app password. */
  appPasswordUrl?: string
  /** One line the connect step shows under the password field. */
  hint: string
  /** App passwords are refused; the account needs the provider's OAuth (not built yet). */
  oauthOnly?: boolean
}

export const EMAIL_PRESETS: Record<Exclude<EmailPresetId, "custom">, EmailPreset> = {
  gmail: {
    id: "gmail",
    label: "Gmail",
    imap: { host: "imap.gmail.com", port: 993, secure: true },
    smtp: { host: "smtp.gmail.com", port: 465, secure: true },
    smtpSavesSent: true,
    appPasswordUrl: "https://myaccount.google.com/apppasswords",
    hint:
      "Turn on 2-Step Verification, then make an app password. A Google Workspace admin can switch IMAP or app passwords off.",
  },
  icloud: {
    id: "icloud",
    label: "iCloud Mail",
    imap: { host: "imap.mail.me.com", port: 993, secure: true },
    smtp: { host: "smtp.mail.me.com", port: 587, secure: false },
    smtpSavesSent: false,
    appPasswordUrl: "https://account.apple.com/account/manage",
    hint: "Sign in with your Apple Account and make an app-specific password (Sign-In and Security ▸ App-Specific Passwords).",
  },
  fastmail: {
    id: "fastmail",
    label: "Fastmail",
    imap: { host: "imap.fastmail.com", port: 993, secure: true },
    smtp: { host: "smtp.fastmail.com", port: 465, secure: true },
    smtpSavesSent: false,
    appPasswordUrl: "https://app.fastmail.com/settings/security/apps",
    hint: "Settings ▸ Privacy & Security ▸ Manage app passwords, with IMAP and SMTP access.",
  },
  outlook: {
    id: "outlook",
    label: "Outlook.com",
    imap: { host: "outlook.office365.com", port: 993, secure: true },
    smtp: { host: "smtp-mail.outlook.com", port: 587, secure: false },
    smtpSavesSent: true,
    hint: "Microsoft requires its own sign-in for Outlook.com mail apps and refuses app passwords. Not available yet.",
    oauthOnly: true,
  },
}

/** Pick the preset for an address's domain, for prefilling the connect step. */
export function presetForAddress(address: string): EmailPresetId {
  const domain = address.slice(address.lastIndexOf("@") + 1).toLowerCase()
  if (domain === "gmail.com" || domain === "googlemail.com") return "gmail"
  if (domain === "icloud.com" || domain === "me.com" || domain === "mac.com") return "icloud"
  if (domain === "fastmail.com" || domain === "fastmail.fm") return "fastmail"
  if (["outlook.com", "hotmail.com", "live.com", "msn.com"].includes(domain)) return "outlook"
  return "custom"
}

/** iCloud logs in with the address; the rest too. Kept as a function so a preset can differ later. */
export function loginFor(cfg: { address: string; username?: string }): string {
  return cfg.username?.trim() || cfg.address
}

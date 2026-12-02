/**
 * Email for Channels (#186): IMAP IDLE + SMTP with an app password.
 *
 * The core registers `createEmailConnector()` and shows `EMAIL_SERVICE_INFO`
 * in the add-account flow; the presets let the connect step prefill servers.
 */

import type { ServiceInfo } from "../../core/channels/api"
import { EmailConnector, type EmailConnectorOptions } from "./connector"

export { EmailConnector, EMAIL_CAPABILITIES, verifyAccount, listFolders, configFrom, maskAddress } from "./connector"
export { EMAIL_PRESETS, presetForAddress, type EmailPreset } from "./presets"
export { plusAlias, aliasTagFor, isAlias } from "./address"

export function createEmailConnector(opts: EmailConnectorOptions = {}): EmailConnector {
  return new EmailConnector(opts)
}

/** The add-account step for email. `preset` picks the servers; custom needs the host fields. */
export const EMAIL_SERVICE_INFO: ServiceInfo = {
  service: "email",
  how: "imap",
  available: true,
  why_not: null,
  connect: "secrets",
  fields: [
    { key: "address", label: "Email address", secret: false, placeholder: "you@gmail.com" },
    { key: "preset", label: "Provider (gmail, icloud, fastmail, custom)", secret: false, placeholder: "gmail" },
    { key: "app_password", label: "App password", secret: true, placeholder: "abcd efgh ijkl mnop" },
    { key: "imap_host", label: "IMAP server (custom only)", secret: false, placeholder: "imap.example.com" },
    { key: "imap_port", label: "IMAP port", secret: false, placeholder: "993" },
    { key: "smtp_host", label: "SMTP server (custom only)", secret: false, placeholder: "smtp.example.com" },
    { key: "smtp_port", label: "SMTP port", secret: false, placeholder: "465" },
  ],
  risk: "Uses an app password, not your main password. A Google Workspace or company admin can switch IMAP or app passwords off. Outlook.com needs Microsoft's own sign-in and is not supported yet.",
}

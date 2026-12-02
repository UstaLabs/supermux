// #79 Channels — the connectors this broker runs. Each connector session adds ONE line here (keep it one line each, so
// parallel merges into mux/channels don't conflict): a factory that returns its Connector, or null when it can't run
// here (a missing sidecar binary…). The core asks each connector for its accounts' capabilities and wires its events.
import type { Connector } from "./connector"
import { LoopbackConnector } from "./loopback"
import { createEmailConnector } from "../../channels/email"
import { whatsappLinkedConnector } from "../../channels/whatsapp-linked"
import { createWhatsAppBusinessConnector } from "../../channels/whatsapp-business/connector"

export interface ConnectorEnv {
  env: Record<string, string | undefined>
  /** <STATE_DIR>/channels */
  dataDir: string
  log: { info(ev: string, f?: Record<string, unknown>): void; error(ev: string, f?: Record<string, unknown>): void }
}

export function builtinConnectors(e: ConnectorEnv): Connector[] {
  const out: Array<Connector | null> = [
    // Loopback: tests, demos and throwaway brokers only.
    e.env.MUX_TEST_BROKER === "1" || e.env.MUX_CHANNELS_LOOPBACK === "1" ? new LoopbackConnector() : null,
    createEmailConnector({ log: (msg) => e.log.info("channels_email", { msg }) }),
    whatsappLinkedConnector(e), // #184 WhatsApp (linked number) on our whatsmeow sidecar; null when no verified binary
    createWhatsAppBusinessConnector({ graphBaseUrl: e.env.MUX_WAB_GRAPH_URL || undefined }), // #185 WhatsApp Business (Cloud API); MUX_WAB_GRAPH_URL = a fake Graph in tests
  ]
  return out.filter((c): c is Connector => c !== null)
}

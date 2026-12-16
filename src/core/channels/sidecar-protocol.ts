// #79 Channels — the protocol the WhatsApp sidecar (our own Go binary on whatsmeow) speaks with the broker.
//
// Transport: the broker spawns the sidecar and talks over its stdin/stdout, one JSON object per line (UTF-8, "\n").
// stderr is free-form log text the broker forwards to its log. No port is ever opened. One sidecar process serves
// every WhatsApp account (one whatsmeow device per account in one session store), and it is restarted by the broker
// with backoff if it exits.
//
//   broker → sidecar   {"id": "1", "op": "send", "params": {...}}
//   sidecar → broker   {"id": "1", "ok": true, "result": {...}}            the reply to that request
//                      {"id": "1", "ok": false, "error": {"code", "message", "retry_after_sec"?}}
//                      {"event": "message", "data": {...}}                 unsolicited, any time
//
// Every request gets exactly one reply. Events never carry an id. The sidecar's first line is a `ready` event.
// The data shapes reuse the connector contract (connector.ts) so the TypeScript connector is a thin pass-through:
// an event's `data` IS a ConnectorEvent minus its `type` (which is the `event` name).

import type { ConnectorErrorCode, ConnectorEvent, ConnectorSend } from "./connector"
import type { ChatInfo } from "./types"

export const SIDECAR_PROTOCOL_VERSION = 1

export interface SidecarRequestMap {
  /** First request. The sidecar answers with its versions; the broker refuses a protocol mismatch. */
  hello: { params: { protocol: number }; result: { protocol: number; sidecar: string; whatsmeow: string } }
  /** Load an account's device from the store (or prepare an empty one). `store` is the sqlstore path (0600), shared
   * by accounts; `device_jid` picks the device when the account is already linked. Connects when linked. */
  open: { params: { account: string; store: string; device_jid?: string }; result: { linked: boolean; device_jid?: string } }
  close: { params: { account: string; forget?: boolean }; result: Record<string, never> }
  /** Start a QR or phone-code login; progress arrives as `login` events. */
  login: { params: { account: string; method: "qr" | "phone"; phone?: string }; result: Record<string, never> }
  chats: { params: { account: string }; result: { chats: ChatInfo[] } }
  send: { params: Omit<ConnectorSend, "files"> & { files?: ConnectorSend["files"] }; result: { ext_id: string; at: string } }
  edit: { params: { account: string; chat: string; ext_id: string; text: string }; result: { at: string } }
  revoke: { params: { account: string; chat: string; ext_id: string }; result: { at: string } }
  react: { params: { account: string; chat: string; ext_id: string; emoji: string }; result: Record<string, never> }
  mark_read: { params: { account: string; chat: string; ext_ids: string[] }; result: Record<string, never> }
  /** Download media into `dest` (a path the broker chose inside its file store). */
  media: { params: { account: string; ref: string; dest: string }; result: { path: string; mime?: string; name?: string } }
  ping: { params: Record<string, never>; result: { now: string } }
}

export type SidecarOp = keyof SidecarRequestMap

export interface SidecarRequest<O extends SidecarOp = SidecarOp> {
  id: string
  op: O
  params: SidecarRequestMap[O]["params"]
}

export type SidecarReply<O extends SidecarOp = SidecarOp> =
  | { id: string; ok: true; result: SidecarRequestMap[O]["result"] }
  | { id: string; ok: false; error: { code: ConnectorErrorCode; message: string; retry_after_sec?: number } }

type Strip<E> = E extends { type: infer T } ? { event: T; data: Omit<E, "type"> } : never

/** Unsolicited lines: `ready` once at start, then any connector event (message, edited, deleted, reaction, status,
 * login). `status` must be sent on every connect, disconnect, 401/405 logout and "client outdated". */
export type SidecarEvent =
  | { event: "ready"; data: { pid: number } }
  | Strip<ConnectorEvent>

/** One line from the sidecar. */
export type SidecarLine = SidecarReply | SidecarEvent

export function isSidecarReply(line: SidecarLine): line is SidecarReply {
  return (line as SidecarReply).id !== undefined
}

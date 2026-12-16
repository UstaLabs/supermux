// #79 Channels — the one-line notes the broker writes into an Agent's chat (a draft waiting, sent in a room, edited,
// a request). They are OUTBOUND web rows, and the message log's append listener never mirrors those (it assumes
// WebChannel.send() already broadcast them), so a note must broadcast its own message_append or the app only sees it
// after a reload — which is how the draft card went missing from the Agent's chat (live, 2 Dec).
import type { Message } from "../session-manager/messages"
import type { RoomCard } from "./api"

export function appendAgentNote(
  log: { append(sessionId: string, entry: Message): void },
  broadcast: (frame: object) => void,
  sessionId: string,
  text: string,
  card: RoomCard,
  now: Date = new Date(),
): Message {
  const id = `room-note-${now.getTime()}-${Math.random().toString(36).slice(2, 8)}`
  const entry: Message = { id: `out:web:${id}`, ts: now.toISOString(), direction: "outbound", channel: "web", chat_id: "web", message_id: id, text, room_card: card }
  log.append(sessionId, entry)
  broadcast({ type: "message_append", session: sessionId, entry })
  return entry
}

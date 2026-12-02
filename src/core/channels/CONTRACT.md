# Channels — shared contract (#79)

Owner: **Channels Core** (cards #176–#181). Ask Core before changing anything here; schema changes go through Core
(migrations 058+ are Core's). Design source: `~/.mux/prototypes/79-channels/` (plan, proposal, cli).

| File | What |
|---|---|
| `types.ts` | Accounts, rooms, room messages, drafts, requests, summary runs, wake events, `Actor`, defaults |
| `connector.ts` | Connector v2: capabilities, inbound events with native mention/reply metadata, send/edit/delete/react |
| `sidecar-protocol.ts` | JSON-lines-over-stdio protocol the WhatsApp (whatsmeow) sidecar speaks |
| `api.ts` | HTTP routes under `/channels` the apps call, `/ws` frames, and `RoomCard` on Agent-chat entries |
| `../storage/migrations/058_channels.sql` | The tables |

## The model in five lines
- **Account** (`a_`) = one login (a number, a bot, a mailbox). **Room** (`r_`) = one chat/group/label/"anyone who
  writes in" picked from it, pointing at exactly ONE Agent session. Nothing outside a room is read or stored.
- Per room: **looks** `every | mention | schedule`, **may** `ask (default) | send | never`, **who** `me | everyone | people`.
- `may` binds the Agent only. The owner writes in any room (composer); only the service's own limits bind him.
- Every row has `owner`; every write records an `Actor` JSON (`owner` / `session` / `connector` / `system`).
- Account secrets live in a `fileVault` (packages/supermux-core, 0600 per secret) at `<STATE_DIR>/channels/secrets/`,
  keyed `<account id>__<key>`, never in rows; per-account private data dirs are `<STATE_DIR>/channels/accounts/<id>/`; `chat_ref` and sender ids never reach
  an Agent (they see `m_`/`r_` ids, display names and masked addresses only).

## Connectors (who implements what)
- One `Connector` per service, registered with the Channels core at boot. It serves many accounts.
- It reports **native** mentions (`mentions[].is_self`) and replies (`reply_to.sender_is_self`); the router never
  matches the Agent's name in text. Email reports `addressed_to` (the plus-aliases in To/Cc).
- `is_self` on a sender = the account itself (owner's phone on a linked number, or an echo of our own send). The
  broker de-duplicates echoes of its own sends by `ext_id`.
- Capabilities are per account and are the ONLY source of limits (edit window, delete window, reply window, file
  size, send rate). WhatsApp linked: edit 900 s, delete ~2 days; Telegram bot: delete 48 h; email: none.
- Errors return `{ok:false, code, message}` with `code` from `ConnectorErrorCode`; never report success for work not done.
- `login` progress and account health come as events; a `status: logged_out` raises a needs-you notification.

## WhatsApp sidecar
See `sidecar-protocol.ts`. Stdio JSON lines, `{id, op, params}` → `{id, ok, result|error}`, unsolicited
`{event, data}` where `data` is a `ConnectorEvent` without `type`. First line `ready`, first request `hello`
(protocol 1). One process, many accounts; each account's store is `<data_dir>/session.db` unless `config.store`
(absolute) adopts an existing one (tonight's test number: `~/.mux/state/whatsapp/session.db`).
No port. The TS side (`WhatsAppConnector`) is a thin pass-through owned by the sidecar session.

## Router rules (Core implements; listed so connectors/apps know what to expect)
1. Event → room by `(account, chat.ref)`. No room: on a bot/business account a direct message from an unknown sender
   becomes a **request** (code, held message, owner-only); in an `anyone` room it lands there; everything else is
   dropped unread.
2. Wake decision: `who` must allow the sender (owner always allowed) → then `looks`:
   `every` wakes on every message; `mention` wakes on a native mention of the account (not on own-identity accounts),
   a reply to the Agent's message, or (own-identity only) the trigger word at the start (`"<Agent>,"` default);
   `schedule` never wakes, it queues for the summary run. Owner messages wake only through the same three doors.
3. Bot senders past `HOP_LIMIT` never wake.
4. Agent send → `may`: `send` goes out, `ask` becomes a draft (24 h expiry), `never` is refused (exit 4). Edit,
   delete and react follow the same rule. Linked numbers are rate limited (capabilities.send_rate).

## Agent CLI (Simple set) — JSON shapes
`supermux room ls [ROOM] [--json]` → `[{id, handle, name, kind, service, account, account_label, looks, summary_at,
may, who, unread, drafts, next_summary, joined, people, scope, owner}]`; with ROOM adds `supports` (capabilities)
and `window`.
`supermux room read ROOM [--new] [--before MSG] [--grep T] [--mine] [--peek] [--limit N] [--json]` →
`{room, messages: RoomMessage[], older, floor}` (messages also include the Agent's own drafts as `state: draft`).
`supermux room send ROOM [TEXT|-] [--reply MSG] [--file F]… [--react EMOJI] [--edit MSG|--delete MSG]
[--replace DRAFT|--withdraw DRAFT] [--json]` → `{status: "sent", message, room, signed}` |
`{status: "draft", draft, room, waiting_for}` | `{status: "withdrawn"|"replaced", draft}`.
Errors with `--json`: stderr `{error, message, hint}`; exit 2 usage/ambiguous · 3 not_found (incl. other Agents'
rooms) · 4 read_only/window_closed/owner_only/not_an_agent/draft_closed/account_logged_out · 1
unsupported/too_large/rate_limited/service_error · 5 broker unreachable. Bare `supermux` (no MUX_SESSION_ID) is the
owner: `room send` there is the composer and ignores `may`.

## Wake turn text (what an Agent receives)
```
Room message · Ev 🏠 (WhatsApp · Miso's number) · you may: ask first
Ayşe (08:42, m_a7, @mentioned you): @Miso add milk to the list
Before it: Ayşe (08:41): Anyone buying bread? · …
More: supermux room read ev --before m_a7 · Reply: supermux room send ev --reply m_a7 -
```
Summary runs: `Summary due · <room> · N new since <time>` → the Agent reads `room read ROOM --new` and answers in its
own chat; the broker marks the run done when that turn ends ("nothing new" = quiet).
Draft outcomes arrive in the Agent's inbox: `Ahmet sent your draft d_7f2 in Ev 🏠 (he edited it: "…")`.

## Apps
Routes and frames in `api.ts`. Start with `GET /channels` (snapshot), then live `channels_*` frames. Room cards in
the Agent's chat come on the transcript entry as `room_card` (`RoomCard`). Drafts and requests are "needs you"
notifications with Send/Drop (drafts) and Let in/Ignore (requests) actions.

## v2 additions (2026-12-02)
- `capabilities(account, chat?)`: the broker passes the room's chat_ref when it checks limits.
- Capabilities `paid?`, `templates?`. `ConnectorAccount.room_chats?` (chats that are rooms) and `webhook_url?`.
- `Connector.setChats?(account, chats)` — called after openAccount and on every room create/delete/move.
- `Connector.webhook?(account, req)` — mounted at `/channels/hooks/<service>/<account>` (no device auth);
  `Connector.templates?(account)`; `GET /channels/accounts/:id/templates`; `OwnerSendBody.template`.
- `ConnectorSend`: `reply_to_sender` (raw sender of the quoted message, WhatsApp groups), `thread` (the quoted
  message's thread/topic), `subject` ("Re: …" of the quoted mail), `agent {id,name}` (absent = owner; email derives
  its plus-alias From from it), `template`. `react(…, sender?)`. `send` may return `ext_ids` (split long texts).
- Events `delivery` (only `failed` acts: the message turns failed, the Agent is told), `chat_moved` (room's
  chat_ref is rewritten), `chat_left` (owner gets a needs-you). `InboundRoomMessage.subject`; `RoomMessage.subject`.
- Router: a `chat:X/topic:N` message with no room of its own lands in the `chat:X` room (thread = N; replies go back
  into the topic). "Reply to the Agent" is decided by matching `reply_to.ext_id` against the room's stored messages
  first (`from_agent`); `sender_is_self` only counts when no row is found AND the account isn't the owner's identity.
- Reply window: when `reply_window_sec` is set, the window is open until the other side's last message + the window
  (per conversation in "anyone" rooms). Agent sends AND drafts and the owner's free text are refused with
  `window_closed` after it; the owner can still send a template. `MessagesResponse.window` carries it.
- `status: error` raises a needs-you too (sidecar details like `client_outdated:` are shown as is).
- `Connector.setupInfo?(account)` → `GET /channels/accounts/:id/setup` `{setup}` (Meta callback URL + verify token).
- `ChatInfo.is_self?` — the account's own "Message yourself" chat, passed through `GET …/chats` as is.
- `Room.self_chat` (migration 061): the account's own "Message yourself" chat. Set at create from `CreateRoomBody.is_self`
  (the picker's `ChatInfo.is_self`) or later with `PATCH …/rooms/:id {self_chat}`. There every message is the owner's, so
  his messages wake by `looks` (every → each one; mention → a reply to the Agent or the trigger word, own number or not).
- A spare linked number (`linked_number`, `own_identity` false) is the Agent's own identity, like a bot: a new 1:1 chat
  (`chat.kind` "direct") becomes a request; approved, it is a direct room (looks every) and the waiting message wakes the
  Agent. On the owner's personal number an unpicked chat is still dropped unread.
- Senders carry their platform id (Ahmet, 2 Dec, replacing "never shown"): `RoomMessage.from.id` (+90…, @username else the
  Telegram user id, the email address, the WhatsApp Business wa_id), shown to the Agent as `Name (<id>)` in the wake turn,
  its context, room read and request notes; `InboundRoomMessage.sender.handle` gives it when the ref isn't one (Telegram).
  `from.ref` stays the per-account hash. Migration 062.
- `own_identity` exists only for linked numbers (and Loopback for tests); email/bot/business are always false.

## Agent chat entries (for the app)
- woke / summary: the broker's INBOUND entry that wakes the Agent (text = wake turn) carries `room_card`; draw the
  card, hide the raw text. The Agent's own reply is the next normal outbound entry (for summary: that IS the summary).
- draft_result: inbound too (it wakes the Agent).
- sent / draft / edited / request: OUTBOUND note entries written by the broker when it happens (text = one line).
- Room → chat: `RoomMessage.event_id` = `room_card.event_id` (woke); `message_id` / `draft_id` for the rest.

## Changelog
- 2026-12-02 v2 — see "v2 additions".
- 2026-12-02 v1 — first publication.

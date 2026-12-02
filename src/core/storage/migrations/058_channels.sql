-- #79 Channels: connected accounts → rooms → one Agent per room. Shapes in src/core/channels/types.ts.
-- Team rule: every row has an owner (user id, 'owner' until users exist) and every write an actor (JSON Actor).
-- Secrets never live here: they go to the secret store, keyed by account id. JSON columns hold arrays/objects.
CREATE TABLE channel_accounts (
  id             TEXT PRIMARY KEY,
  service        TEXT NOT NULL,
  how            TEXT NOT NULL,
  label          TEXT NOT NULL,
  address_masked TEXT NOT NULL DEFAULT '',
  self_ref       TEXT,                       -- the account's own service id (JID, bot id, address), broker-internal
  config         TEXT NOT NULL DEFAULT '{}', -- non-secret service config
  status         TEXT NOT NULL DEFAULT 'connecting',
  status_detail  TEXT,
  own_identity   INTEGER NOT NULL DEFAULT 0,
  read_receipts  INTEGER NOT NULL DEFAULT 0,
  sign_replies   INTEGER NOT NULL DEFAULT 1,
  scope          TEXT NOT NULL DEFAULT 'private',
  owner          TEXT NOT NULL,
  created_at     TEXT NOT NULL,
  created_by     TEXT NOT NULL,
  updated_at     TEXT NOT NULL,
  updated_by     TEXT NOT NULL
);

CREATE TABLE channel_rooms (
  id             TEXT PRIMARY KEY,
  handle         TEXT NOT NULL,
  account_id     TEXT NOT NULL REFERENCES channel_accounts(id) ON DELETE CASCADE,
  name           TEXT NOT NULL,
  kind           TEXT NOT NULL,
  chat_ref       TEXT NOT NULL,
  agent          TEXT NOT NULL,              -- session id
  looks          TEXT NOT NULL,
  summary_at     TEXT NOT NULL DEFAULT '[]',
  may            TEXT NOT NULL,
  who            TEXT NOT NULL,
  people         TEXT NOT NULL DEFAULT '[]',
  trigger_word   TEXT,
  people_count   INTEGER,
  retention_days INTEGER NOT NULL DEFAULT 30,
  joined_at      TEXT NOT NULL,
  read_upto      TEXT,                       -- the Agent's unread marker: the last m_ id it read
  scope          TEXT NOT NULL DEFAULT 'private',
  owner          TEXT NOT NULL,
  created_at     TEXT NOT NULL,
  created_by     TEXT NOT NULL,
  updated_at     TEXT NOT NULL,
  updated_by     TEXT NOT NULL,
  UNIQUE (account_id, chat_ref)
);
CREATE INDEX channel_rooms_agent ON channel_rooms(agent);

-- 30-day local history for the room view (retention per room). ext_id is the service's message id.
CREATE TABLE channel_messages (
  id           TEXT PRIMARY KEY,
  room_id      TEXT NOT NULL REFERENCES channel_rooms(id) ON DELETE CASCADE,
  ext_id       TEXT,                         -- null while a send is in flight / for drafts never sent
  seq          INTEGER NOT NULL,             -- arrival order within the broker (stable paging)
  at           TEXT NOT NULL,
  sender_ref   TEXT NOT NULL,                -- hashed per account
  sender_name  TEXT NOT NULL,
  from_me      INTEGER NOT NULL DEFAULT 0,   -- sent through the account
  from_owner   INTEGER NOT NULL DEFAULT 0,
  from_agent   INTEGER NOT NULL DEFAULT 0,
  text         TEXT NOT NULL DEFAULT '',
  reply_to     TEXT,                         -- m_ id
  reply_to_ext TEXT,
  thread       TEXT,
  chat_ref     TEXT,                         -- "anyone" rooms: the conversation this message belongs to (broker-internal)
  files        TEXT NOT NULL DEFAULT '[]',
  mentions     TEXT NOT NULL DEFAULT '[]',
  wakes_via    TEXT,
  state        TEXT NOT NULL,
  edited       TEXT,                         -- JSON {at, old_text, by}
  deleted      TEXT,                         -- JSON {at, by}
  reactions    TEXT NOT NULL DEFAULT '[]',
  draft_id     TEXT,
  event_id     TEXT,
  summary_run  TEXT,
  sent_by      TEXT,                         -- JSON Actor (outbound)
  error        TEXT
);
CREATE INDEX channel_messages_room_seq ON channel_messages(room_id, seq);
CREATE UNIQUE INDEX channel_messages_ext ON channel_messages(room_id, ext_id) WHERE ext_id IS NOT NULL;
CREATE INDEX channel_messages_at ON channel_messages(at);

CREATE TABLE channel_drafts (
  id          TEXT PRIMARY KEY,
  room_id     TEXT NOT NULL REFERENCES channel_rooms(id) ON DELETE CASCADE,
  agent       TEXT NOT NULL,
  kind        TEXT NOT NULL,                 -- send | edit | delete | react
  text        TEXT NOT NULL DEFAULT '',
  reply_to    TEXT,
  target      TEXT,
  old_text    TEXT,
  files       TEXT NOT NULL DEFAULT '[]',
  state       TEXT NOT NULL DEFAULT 'waiting',
  created_at  TEXT NOT NULL,
  expires_at  TEXT NOT NULL,
  decided_at  TEXT,
  decided_by  TEXT,
  sent_text   TEXT,
  message_id  TEXT,
  reason      TEXT,
  created_by  TEXT NOT NULL
);
CREATE INDEX channel_drafts_waiting ON channel_drafts(state, expires_at);

CREATE TABLE channel_requests (
  id              TEXT PRIMARY KEY,
  account_id      TEXT NOT NULL REFERENCES channel_accounts(id) ON DELETE CASCADE,
  chat_ref        TEXT NOT NULL,
  sender_ref      TEXT NOT NULL,
  sender_name     TEXT NOT NULL,
  code            TEXT NOT NULL,
  first_text      TEXT NOT NULL DEFAULT '',
  held            TEXT NOT NULL DEFAULT '[]', -- the waiting messages (InboundRoomMessage JSON), delivered on approve
  waiting_since   TEXT NOT NULL,
  code_expires_at TEXT NOT NULL,
  state           TEXT NOT NULL DEFAULT 'waiting',
  lands           TEXT NOT NULL,             -- JSON
  decided_at      TEXT,
  decided_by      TEXT,
  owner           TEXT NOT NULL
);
CREATE UNIQUE INDEX channel_requests_open ON channel_requests(account_id, sender_ref) WHERE state = 'waiting';

CREATE TABLE channel_summary_runs (
  id            TEXT PRIMARY KEY,
  room_id       TEXT NOT NULL REFERENCES channel_rooms(id) ON DELETE CASCADE,
  agent         TEXT NOT NULL,
  due_at        TEXT NOT NULL,
  from_at       TEXT NOT NULL,
  to_at         TEXT NOT NULL,
  message_count INTEGER NOT NULL DEFAULT 0,
  state         TEXT NOT NULL DEFAULT 'due',
  closed_at     TEXT
);
CREATE INDEX channel_summary_runs_room ON channel_summary_runs(room_id, due_at);

-- Wake events: what woke an Agent (and survives a restart so an undelivered wake is redelivered).
CREATE TABLE channel_events (
  id           TEXT PRIMARY KEY,
  room_id      TEXT,
  agent        TEXT NOT NULL,
  kind         TEXT NOT NULL,
  message_ids  TEXT NOT NULL DEFAULT '[]',
  payload      TEXT NOT NULL DEFAULT '{}',
  created_at   TEXT NOT NULL,
  delivered_at TEXT
);
CREATE INDEX channel_events_pending ON channel_events(delivered_at, agent);

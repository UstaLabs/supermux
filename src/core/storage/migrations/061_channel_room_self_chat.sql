-- #79 Channels: a room that is the account's own "Message yourself" chat. Every message there is the owner's, so the
-- owner's messages wake the Agent by the room's "when it looks" (not only through a mention, reply or trigger word).
ALTER TABLE channel_rooms ADD COLUMN self_chat INTEGER NOT NULL DEFAULT 0;

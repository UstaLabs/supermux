-- #79 Channels: the sender's own id on the platform, shown to the Agent next to the name so it can tell people apart
-- (Ahmet, 2 Dec): a WhatsApp number (+90…), a Telegram @username (else the user id), an email address.
ALTER TABLE channel_messages ADD COLUMN sender_id TEXT;

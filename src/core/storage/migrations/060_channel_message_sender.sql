-- #79 Channels v2: the raw sender ref of a room message (broker-internal, never shown to an Agent: WhatsApp groups need
-- it to quote or react to someone's message), and an email's subject.
ALTER TABLE channel_messages ADD COLUMN sender_ext TEXT;
ALTER TABLE channel_messages ADD COLUMN subject TEXT;

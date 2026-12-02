-- #79 Channels: a room turn in an Agent's chat ("woke by Ayşe in Ev 🏠", "sent in Ev 🏠", a draft, a summary…)
-- carries a RoomCard (src/core/channels/api.ts) as JSON, so the app draws it and links to the room.
ALTER TABLE messages ADD COLUMN room_card TEXT;

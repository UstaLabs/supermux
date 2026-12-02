import { describe, expect, test } from "bun:test"
import fx from "./fixtures/updates.json"
import { normalizeUpdate, type TgMessageEvent } from "./normalize"
import { decodeRoomKey, encodeRoomKey } from "./address"

const bot = fx.bot
const one = (u: any, owners = new Map<string, string>()) => {
  const ev = normalizeUpdate(u, bot, owners)
  expect(ev.length).toBe(1)
  return ev[0]!
}
const msg = (u: any, owners?: Map<string, string>) => one(u, owners) as TgMessageEvent

describe("telegram connector: native mention and reply", () => {
  test("a private chat is direct, no mention needed", () => {
    const e = msg(fx.private_text)
    expect(e).toMatchObject({ type: "message", direct: true, mentionsAccount: false, repliesToAccount: false, roomKey: "chat:5550001", text: "merhaba" })
    expect(e.sender).toMatchObject({ id: "5550001", name: "Ayşe", username: "ayse", lang: "tr", isBot: false })
  })
  test("a bare /start in a private chat is a command to the bot", () => {
    expect(msg(fx.private_start).command).toEqual({ name: "start", args: "" })
  })
  test("@username entity is a mention, case-insensitive", () => {
    const e = msg(fx.group_mention)
    expect(e).toMatchObject({ direct: false, mentionsAccount: true, chatType: "supergroup", chatTitle: "Kuzenler" })
  })
  test("text_mention entity for the bot's user id is a mention", () => {
    expect(msg(fx.group_text_mention).mentionsAccount).toBe(true)
  })
  test("/cmd@bot is a mention and a command", () => {
    const e = msg(fx.group_command_at_bot)
    expect(e.mentionsAccount).toBe(true)
    expect(e.command).toEqual({ name: "summary", args: "today" })
  })
  test("/cmd@OtherBot and a bare /cmd in a group are not for this bot", () => {
    expect(msg(fx.group_command_other_bot)).toMatchObject({ mentionsAccount: false })
    expect(msg(fx.group_command_other_bot).command).toBeUndefined()
    expect(msg(fx.group_bare_command).mentionsAccount).toBe(false)
    expect(msg(fx.group_bare_command).command).toBeUndefined()
  })
  test("the bot's name typed as text is NOT a mention", () => {
    expect(msg(fx.group_name_as_text)).toMatchObject({ mentionsAccount: false, repliesToAccount: false })
  })
  test("a longer username that starts with the bot's is not a mention", () => {
    expect(msg(fx.group_mention_other).mentionsAccount).toBe(false)
  })
  test("entity offsets are UTF-16 (emoji before the mention)", () => {
    expect(msg(fx.emoji_offsets).mentionsAccount).toBe(true)
  })
  test("a reply to the bot's message is a reply; to a human's is not", () => {
    const e = msg(fx.group_reply_to_bot)
    expect(e.repliesToAccount).toBe(true)
    expect(e.replyTo).toEqual({ messageId: "190", fromId: "7700000001", text: "Cumartesi uygun mu?" })
    // message_thread_id on a reply in an ordinary group is NOT a topic.
    expect(e.roomKey).toBe("chat:-1001111111111")
    expect(msg(fx.group_reply_to_human).repliesToAccount).toBe(false)
  })
  test("caption entities count and the largest photo is kept, undownloaded", () => {
    const e = msg(fx.photo_caption_mention)
    expect(e.mentionsAccount).toBe(true)
    expect(e.text).toBe("what is this @MisoHelperBot")
    expect(e.attachments).toEqual([{ kind: "photo", ref: "PHOTO_L", size: 98000 }])
    expect(e.mediaGroupId).toBe("13579")
  })
  test("voice is an attachment with its duration", () => {
    expect(msg(fx.voice).attachments).toEqual([{ kind: "voice", ref: "VOICE1", mime: "audio/ogg", size: 9100, duration: 4 }])
  })
  test("an edit is reported as edited, at the edit time", () => {
    const e = msg(fx.edited)
    expect(e.edited).toBe(true)
    expect(e.messageId).toBe("200")
    expect(e.ts).toBe(new Date(1764640200 * 1000).toISOString())
  })
  test("anonymous admin: sender_chat is reported", () => {
    expect(msg(fx.anonymous_admin).senderChat).toEqual({ id: "-1001111111111", title: "Kuzenler" })
  })
})

describe("telegram connector: forum topics are rooms", () => {
  test("a topic message is its own room, and the implicit reply to the topic's creation is not a reply to the bot", () => {
    const e = msg(fx.forum_topic_plain)
    expect(e.roomKey).toBe("chat:-1002222222222/topic:42")
    expect(e.repliesToAccount).toBe(false)
    expect(e.replyTo).toBeUndefined()
  })
  test("an explicit reply to the bot inside a topic is a reply", () => {
    const e = msg(fx.forum_topic_reply_to_bot)
    expect(e.roomKey).toBe("chat:-1002222222222/topic:42")
    expect(e.repliesToAccount).toBe(true)
  })
  test("the General topic is the chat itself", () => {
    expect(msg(fx.forum_general).roomKey).toBe("chat:-1002222222222")
  })
})

describe("telegram connector: chat lifecycle", () => {
  test("a group upgraded to a supergroup is reported once, as a migration", () => {
    expect(one(fx.migrate_old)).toEqual({ type: "migrated", fromRoomKey: "chat:-4000000001", toRoomKey: "chat:-1003333333333", toChatId: "-1003333333333" })
    expect(normalizeUpdate(fx.migrate_new as any, bot)).toEqual([])
  })
  test("bot added and kicked", () => {
    expect(one(fx.bot_added)).toMatchObject({ type: "membership", status: "member", roomKey: "chat:-1004444444444", chatTitle: "Book club", by: { name: "Deniz" } })
    expect(one(fx.bot_kicked)).toMatchObject({ type: "membership", status: "kicked" })
  })
  test("reactions report what was added and removed", () => {
    expect(one(fx.reaction)).toMatchObject({ type: "reaction", messageId: "190", added: ["❤"], removed: ["👍"], by: { id: "5550003" } })
  })
})

describe("telegram connector: Business", () => {
  const owners = new Map([["BCONN-abc_123", "5559999"]])
  test("connection carries owner and rights", () => {
    expect(one(fx.business_connection)).toMatchObject({ type: "business_connection", connectionId: "BCONN-abc_123", ownerChatId: "5559999", enabled: true, canReply: true, canDeleteSent: true, owner: { id: "5559999" } })
  })
  test("a business message is a room per connection and chat, not direct", () => {
    const e = msg(fx.business_message, owners)
    expect(e.roomKey).toBe("biz:BCONN-abc_123/chat:5551234")
    expect(e).toMatchObject({ direct: false, fromOwner: false })
    expect(decodeRoomKey(e.roomKey)).toEqual({ businessConnectionId: "BCONN-abc_123", chatId: "5551234" })
  })
  test("the owner's own message is marked as the owner's", () => {
    expect(msg(fx.business_message_owner, owners).fromOwner).toBe(true)
  })
  test("a reply to what the bot sent for the owner is a reply to the account", () => {
    expect(msg(fx.business_reply_to_bot, owners).repliesToAccount).toBe(true)
  })
  test("deleted business messages", () => {
    expect(one(fx.business_deleted)).toEqual({ type: "deleted", room: { chatId: "5551234", businessConnectionId: "BCONN-abc_123" }, roomKey: "biz:BCONN-abc_123/chat:5551234", messageIds: ["77", "78"] })
  })
})

describe("room key codec", () => {
  test("round-trips every shape", () => {
    for (const r of [{ chatId: "-100123" }, { chatId: "-100123", threadId: 7 }, { chatId: "55", businessConnectionId: "a/b:c" }]) {
      expect(decodeRoomKey(encodeRoomKey(r))).toEqual(r)
    }
  })
  test("rejects anything else", () => {
    expect(() => decodeRoomKey("telegram:123")).toThrow()
    expect(() => decodeRoomKey("chat:abc")).toThrow()
  })
})

describe("native mention list", () => {
  test("the bot's @handle is is_self with the bot's id; others keep their handle", () => {
    expect(msg(fx.group_mention).mentions).toEqual([{ ref: "7700000001", name: "@misohelperbot", is_self: true }])
    expect(msg(fx.group_mention_other).mentions).toEqual([
      { ref: "@ayse", name: "@ayse", is_self: false },
      { ref: "@misohelperbotx", name: "@MisoHelperBotX", is_self: false },
    ])
  })
  test("text_mention carries the user id; /cmd@bot adds the bot", () => {
    expect(msg(fx.group_text_mention).mentions).toEqual([{ ref: "7700000001", name: "Miso", is_self: true }])
    expect(msg(fx.group_command_at_bot).mentions).toEqual([{ ref: "7700000001", name: "@MisoHelperBot", is_self: true }])
    expect(msg(fx.group_name_as_text).mentions).toEqual([])
  })
})

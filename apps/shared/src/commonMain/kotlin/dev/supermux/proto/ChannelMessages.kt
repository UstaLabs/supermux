// #183 Channels, the Agent side: a room's messages as the app draws them (the room view), the Agent's drafts, and the
// room cards on the Agent's chat entries. Field names are Core's (src/core/channels/types.ts, api.ts) verbatim, so
// these decode the broker's JSON as it is. Accounts, rooms and requests live in Channels.kt (#182).
//
// Every enum-like field is a String on the wire with a typed reader beside it: a broker newer than the app may send a
// value this build doesn't know, and that must show as "unknown", never fail a whole page.
package dev.supermux.proto

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** What the Agent did with one room message: the quiet line under it in the room view (`state`). */
enum class MessageState(val wire: String) {
    /** Seen, kept as context. */
    Context("context"),
    /** A mention room, and no mention of the Agent or reply to it. */
    NotMentioned("not_mentioned"),
    /** The sender may not wake the Agent (who = me | people). */
    NotAllowed("not_allowed"),
    Woke("woke"),
    QueuedForSummary("queued_for_summary"),
    InSummary("in_summary"),
    /** The Agent's or the owner's message, delivered. */
    Sent("sent"),
    /** Handed to the connector, no ack yet. */
    Sending("sending"),
    /** The connector refused it ([RoomMessage.error] says why). */
    Failed("failed"),
    /** An Agent's draft waiting for the owner (only in the room view; not on the service). */
    Draft("draft"),
    Withdrawn("withdrawn"),
    Dropped("dropped"),
    Expired("expired"),
    ;

    companion object {
        fun of(wire: String): MessageState? = entries.firstOrNull { it.wire == wire }
    }
}

/** How a message reached the Agent. Never a name typed as text. */
enum class WakeVia(val wire: String) {
    /** The platform's native mention of the Agent's identity. */
    Mention("mention"),
    /** A reply to one of its messages. */
    Reply("reply"),
    /** Own-identity rooms: its trigger word at the start. */
    Word("word"),
    /** An every-message room. */
    Every("every"),
    /** A direct message. */
    Dm("dm"),
    ;

    companion object {
        fun of(wire: String): WakeVia? = entries.firstOrNull { it.wire == wire }
    }
}

@Serializable
data class RoomSender(
    /** Opaque per-account sender ref (used in Room.people). */
    val ref: String = "",
    /** Display name only; a number is masked. */
    val name: String = "",
    /** The account itself (an Agent's or the owner's send through it). */
    val me: Boolean = false,
    /** The owner wrote it (composer, or his own phone on a linked number). */
    val owner: Boolean = false,
    /** This room's Agent wrote it. */
    val agent: Boolean = false,
)

@Serializable
data class RoomFile(
    /** Fetched through the existing file store. */
    val file_id: String,
    /** photo · document · voice · audio · video · sticker */
    val kind: String = "document",
    val name: String? = null,
    val mime: String? = null,
    val size: Long? = null,
    /** Voice notes, transcribed locally. */
    val transcript: String? = null,
)

@Serializable
data class RoomMention(val name: String = "", val you: Boolean = false, val owner: Boolean = false)

@Serializable
data class RoomWakes(val via: String = "") {
    val viaOf: WakeVia? get() = WakeVia.of(via)
}

@Serializable
data class RoomEdited(val at: String = "", val old_text: String = "", val by: JsonObject? = null)

@Serializable
data class RoomDeleted(val at: String = "", val by: JsonObject? = null)

@Serializable
data class RoomReaction(val emoji: String, val from: String = "", val me: Boolean = false)

@Serializable
data class RoomMessage(
    /** `m_…`. */
    val id: String,
    val room_id: String,
    /** ISO 8601. */
    val at: String,
    val from: RoomSender = RoomSender(),
    val text: String = "",
    val reply_to: String? = null,
    val thread: String? = null,
    val files: List<RoomFile> = emptyList(),
    val mentions: List<RoomMention> = emptyList(),
    val wakes: RoomWakes? = null,
    val state: String = MessageState.Context.wire,
    val edited: RoomEdited? = null,
    val deleted: RoomDeleted? = null,
    val reactions: List<RoomReaction> = emptyList(),
    /** When state is draft / withdrawn / dropped / expired. */
    val draft_id: String? = null,
    /** The wake event that woke the Agent: the link to its turn in the Agent's chat. */
    val event_id: String? = null,
    /** Outbound: who sent it (the Agent, the owner, or the owner approving a draft). */
    val sent_by: JsonObject? = null,
    /** state = failed. */
    val error: String? = null,
    /** Email only: the subject line. */
    val subject: String? = null,
) {
    val stateOf: MessageState? get() = MessageState.of(state)
    val byAgent: Boolean get() = from.agent
    val byOwner: Boolean get() = from.owner
}

enum class DraftKind(val wire: String) {
    Send("send"), Edit("edit"), Delete("delete"), React("react");

    companion object {
        fun of(wire: String): DraftKind? = entries.firstOrNull { it.wire == wire }
    }
}

enum class DraftState(val wire: String) {
    Waiting("waiting"), Sent("sent"), Dropped("dropped"), Withdrawn("withdrawn"), Expired("expired"), Failed("failed");

    companion object {
        fun of(wire: String): DraftState? = entries.firstOrNull { it.wire == wire }
    }
}

@Serializable
data class ChannelDraft(
    /** `d_…`. */
    val id: String,
    val room_id: String,
    /** The Agent session that drafted it. */
    val agent: String = "",
    val kind: String = DraftKind.Send.wire,
    /** send / edit: the proposed text; react: the emoji. */
    val text: String = "",
    val reply_to: String? = null,
    /** edit / delete / react: the message it acts on. */
    val target: String? = null,
    /** edit: shown side by side. */
    val old_text: String? = null,
    val files: List<RoomFile> = emptyList(),
    val state: String = DraftState.Waiting.wire,
    val created_at: String = "",
    /** created_at + 24 h. */
    val expires_at: String = "",
    val decided_at: String? = null,
    val decided_by: JsonObject? = null,
    /** What actually went out (the owner may edit before sending). */
    val sent_text: String? = null,
    /** The message it became. */
    val message_id: String? = null,
    val reason: String? = null,
) {
    val kindOf: DraftKind? get() = DraftKind.of(kind)
    val stateOf: DraftState? get() = DraftState.of(state)
}

/** A reply window the service imposes on the account (WhatsApp Business: 24 h after the customer's last message). */
@Serializable
data class RoomWindow(val open_until: String)

/** GET /channels/rooms/<id>/messages?before=&limit=&agent_only= — newest last. */
@Serializable
data class RoomMessagesPage(
    val room: ChannelRoom? = null,
    val messages: List<RoomMessage> = emptyList(),
    /** This room's waiting drafts (shown above the composer). */
    val drafts: List<ChannelDraft> = emptyList(),
    /** Pass as `before` for the next page; null at the floor. */
    val older: String? = null,
    /** joined_at or the retention edge: nothing older. */
    val floor: String = "",
    val window: RoomWindow? = null,
    /** "Anyone who writes in" rooms: per message id, the window of the conversation a reply to it goes into. */
    val windows: Map<String, RoomWindow> = emptyMap(),
)

/** POST /channels/rooms/<id>/send — the owner's composer. Exactly one of text (with reply_to/files), react, edit, delete. */
@Serializable
data class OwnerSendBody(
    val text: String? = null,
    val reply_to: String? = null,
    val files: List<String>? = null,
    val react: OwnerReact? = null,
    val edit: OwnerEdit? = null,
    val delete: OwnerDelete? = null,
    /** v2: an approved template (WhatsApp Business, outside the 24-hour window). */
    val template: OwnerTemplate? = null,
)

@Serializable
data class OwnerTemplate(val name: String, val language: String, val params: List<String>? = null)

@Serializable
data class OwnerReact(val message: String, val emoji: String)

@Serializable
data class OwnerEdit(val message: String, val text: String)

@Serializable
data class OwnerDelete(val message: String)

@Serializable
data class OwnerSendResult(val message: RoomMessage? = null)

/** POST /channels/drafts/<id>/send { text? } and /drop { reason? }. */
@Serializable
data class DraftDecisionBody(val text: String? = null, val reason: String? = null)

@Serializable
data class DraftDecisionResult(val draft: ChannelDraft? = null, val message: RoomMessage? = null)

@Serializable
data class SummaryRun(
    val id: String,
    val room_id: String,
    val agent: String = "",
    val due_at: String = "",
    val from_at: String = "",
    val to_at: String = "",
    val message_count: Int = 0,
    /** due · done · quiet */
    val state: String = "due",
    val closed_at: String? = null,
)

@Serializable
data class SummariesResponse(val runs: List<SummaryRun> = emptyList())

enum class RoomCardKind(val wire: String) {
    Woke("woke"), Sent("sent"), Draft("draft"), DraftResult("draft_result"), Edited("edited"), Summary("summary"), Request("request");

    companion object {
        fun of(wire: String): RoomCardKind? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * A room turn in the Agent's ONE chat (`room_card` on the transcript entry): what woke it, what it sent or drafted,
 * a draft's outcome, an edit, a summary, or a stranger's request. One flat shape with the union of Core's fields;
 * [kind] says which are set. Every card links to the room ([room_id]) and, where there is one, the message.
 */
@Serializable
data class RoomCard(
    val kind: String,
    val room_id: String? = null,
    val room_name: String? = null,
    val service: String? = null,
    // woke
    val event_id: String? = null,
    val message_ids: List<String> = emptyList(),
    val from: String? = null,
    // woke · sent
    val text: String? = null,
    // sent · edited
    val message_id: String? = null,
    val approved_by_owner: Boolean = false,
    // draft · draft_result
    val draft_id: String? = null,
    /** sent · dropped · expired · failed */
    val outcome: String? = null,
    val edited_text: String? = null,
    val reason: String? = null,
    // edited
    val old_text: String? = null,
    val new_text: String? = null,
    // summary
    val run_id: String? = null,
    val message_count: Int = 0,
    val from_at: String? = null,
    val to_at: String? = null,
    // request
    val request_id: String? = null,
    val account_id: String? = null,
    val lands_in: String? = null,
) {
    val kindOf: RoomCardKind? get() = RoomCardKind.of(kind)
}

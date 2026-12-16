// #183 Channels, the Agent side: the pure rules behind the room view (no UI, no I/O), so every platform draws the
// same thing and the rules are unit-tested once. The broker stays the authority: these only decide what to SHOW
// (which actions are offered, which line goes under a message); every action is checked again by the broker.
package dev.supermux.channels

import dev.supermux.chat.parseChatTs
import dev.supermux.proto.ChannelCaps
import dev.supermux.proto.ChannelDraft
import dev.supermux.proto.DraftState
import dev.supermux.proto.MessageState
import dev.supermux.proto.RoomMessage
import dev.supermux.proto.WakeVia

/** How a service draws a conversation. Only the service icon is borrowed; everything else is our kit. */
enum class RoomSkin { WhatsApp, Telegram, Slack, Email }

fun roomSkin(service: String): RoomSkin = when (service) {
    "telegram" -> RoomSkin.Telegram
    "slack", "discord" -> RoomSkin.Slack
    "email" -> RoomSkin.Email
    else -> RoomSkin.WhatsApp // whatsapp, whatsapp_business, loopback
}

/** Core's composer edits and deletes only the owner's own sent messages; an Agent edits its own through the CLI. */
private fun RoomMessage.isOwnSent(): Boolean {
    if (!from.owner || deleted != null) return false
    return stateOf == MessageState.Sent
}

private fun RoomMessage.ageMs(nowMs: Long): Long? = parseChatTs(at)?.let { nowMs - it }

/** Why Edit is or isn't offered on a message the owner selected. */
enum class EditOffer { Offered, WindowClosed, NotOnService, NotYours }

/** The account's capabilities are the ONLY source of limits; null caps (an old broker) offer nothing. */
fun editOffer(m: RoomMessage, caps: ChannelCaps?, nowMs: Long): EditOffer {
    if (!m.isOwnSent()) return EditOffer.NotYours
    val e = caps?.edit
    if (e == null || !e.supported) return EditOffer.NotOnService
    val w = e.window_sec ?: return EditOffer.Offered
    val age = m.ageMs(nowMs) ?: return EditOffer.WindowClosed
    return if (age < w * 1000) EditOffer.Offered else EditOffer.WindowClosed
}

fun canDelete(m: RoomMessage, caps: ChannelCaps?, nowMs: Long): Boolean {
    val d = caps?.delete
    if (!m.isOwnSent() || d == null || !d.supported) return false
    val w = d.window_sec ?: return true
    val age = m.ageMs(nowMs) ?: return false
    return age < w * 1000
}

fun canReact(m: RoomMessage, caps: ChannelCaps?): Boolean =
    caps?.react == true && m.deleted == null && m.stateOf != MessageState.Draft && m.stateOf != MessageState.Failed

fun canReply(m: RoomMessage, caps: ChannelCaps?): Boolean =
    caps?.reply == true && m.deleted == null && m.stateOf != MessageState.Draft

/** A message that never reached the service (a draft, or one that never went out). */
fun RoomMessage.isUnsent(): Boolean = when (stateOf) {
    MessageState.Draft, MessageState.Withdrawn, MessageState.Dropped, MessageState.Expired -> true
    else -> false
}

/** "<Agent>'s part": keep only what the Agent touched; hide the chatter it only read. */
fun inAgentsPart(m: RoomMessage): Boolean = when (m.stateOf) {
    MessageState.Context, MessageState.NotMentioned, MessageState.NotAllowed, MessageState.QueuedForSummary ->
        m.event_id != null // it was told about it after all
    null -> false
    else -> true
}

/** The quiet line under a message: what the Agent did with it. The UI words it in the app's language. */
sealed interface Annotation {
    /** Deleted for everyone, by the Agent or by the owner. */
    data class Deleted(val byAgent: Boolean) : Annotation
    /** On the owner's own number: a mention of the number means the owner, not the Agent. */
    data object MentionsOwner : Annotation
    /** The owner wrote it without waking the Agent: context only. */
    data object OwnerContext : Annotation
    /** The owner woke the Agent, through [via]. */
    data class OwnerWoke(val via: WakeVia) : Annotation
    data object OwnerSent : Annotation
    data object Context : Annotation
    data object NotMentioned : Annotation
    data object NotAllowed : Annotation
    data class Woke(val via: WakeVia?) : Annotation
    data object InSummary : Annotation
    data object Queued : Annotation
    /** The Agent's message went out; [approved] says the owner approved its draft. */
    data class Sent(val approved: Boolean) : Annotation
    data object Sending : Annotation
    data class Failed(val error: String?) : Annotation
    data object Draft : Annotation
    data object Dropped : Annotation
    data object Withdrawn : Annotation
    data object Expired : Annotation
}

private fun kindOf(actor: kotlinx.serialization.json.JsonObject?): String? =
    (actor?.get("kind") as? kotlinx.serialization.json.JsonPrimitive)?.content

fun annotationOf(m: RoomMessage): Annotation? {
    m.deleted?.let { return Annotation.Deleted(byAgent = kindOf(it.by) == "session") }
    val st = m.stateOf ?: return null
    if (m.from.owner) {
        return when (st) {
            MessageState.Woke -> Annotation.OwnerWoke(m.wakes?.viaOf ?: WakeVia.Mention)
            MessageState.Failed -> Annotation.Failed(m.error)
            MessageState.Sending -> Annotation.Sending
            else -> Annotation.OwnerContext
        }
    }
    // A message that mentions the owner's own identity, which never wakes the Agent.
    if (st != MessageState.Woke && m.mentions.any { it.owner && !it.you }) return Annotation.MentionsOwner
    return when (st) {
        MessageState.Context -> Annotation.Context
        MessageState.NotMentioned -> Annotation.NotMentioned
        MessageState.NotAllowed -> Annotation.NotAllowed
        MessageState.Woke -> Annotation.Woke(m.wakes?.viaOf)
        MessageState.InSummary -> Annotation.InSummary
        MessageState.QueuedForSummary -> Annotation.Queued
        // A sent message that was a draft went out because the owner sent it: only he decides drafts.
        MessageState.Sent -> if (m.from.agent) Annotation.Sent(approved = kindOf(m.sent_by) == "owner" || m.draft_id != null) else Annotation.OwnerSent
        MessageState.Sending -> Annotation.Sending
        MessageState.Failed -> Annotation.Failed(m.error)
        MessageState.Draft -> Annotation.Draft
        MessageState.Dropped -> Annotation.Dropped
        MessageState.Withdrawn -> Annotation.Withdrawn
        MessageState.Expired -> Annotation.Expired
    }
}

/** The drafts waiting in a room, oldest first: the one above the composer is the first. */
fun waitingDrafts(drafts: List<ChannelDraft>): List<ChannelDraft> =
    drafts.filter { it.stateOf == DraftState.Waiting }.sortedBy { it.created_at }

/**
 * A mention in a message, for highlighting only ("@Miso", "@acme_helper_bot", and on the owner's own number the
 * trigger word at the start). Never used to decide a wake: that comes from the connector's metadata.
 */
data class MentionSpan(val start: Int, val end: Int, val word: Boolean)

private val MENTION = Regex("""(^|\s)(@[\p{L}\p{N}_.+\-]+)""")

fun mentionSpans(text: String, triggerWord: String?): List<MentionSpan> {
    val out = MENTION.findAll(text).map { m ->
        val g = m.groups[2]!!
        MentionSpan(g.range.first, g.range.last + 1, word = false)
    }.toMutableList()
    if (!triggerWord.isNullOrBlank()) {
        val lead = text.length - text.trimStart().length
        if (text.regionMatches(lead, triggerWord, 0, triggerWord.length, ignoreCase = true)) {
            out.add(0, MentionSpan(lead, lead + triggerWord.length, word = true))
        }
    }
    return out
}

/** One row of a chat-shaped room view: the join marker, a day divider, or a message. */
sealed interface RoomRow {
    data class Joined(val at: String) : RoomRow
    data class Day(val epochDay: Long) : RoomRow
    data class Message(val m: RoomMessage) : RoomRow
}

/**
 * Rows for a chat-shaped room (not email), oldest first: the join marker when the history reaches the floor, then a
 * day divider whenever the viewer's day changes. With [agentsPart] the chatter is hidden and so are the dividers.
 * [dayOf] maps an ISO instant to the viewer's local epoch day.
 */
fun roomRows(
    messages: List<RoomMessage>,
    floor: String?,
    reachedFloor: Boolean,
    agentsPart: Boolean,
    dayOf: (String) -> Long?,
): List<RoomRow> {
    val rows = ArrayList<RoomRow>(messages.size + 8)
    if (reachedFloor && !floor.isNullOrEmpty()) rows += RoomRow.Joined(floor)
    var lastDay: Long? = null
    for (m in messages) {
        if (agentsPart && !inAgentsPart(m)) continue
        if (!agentsPart) {
            val d = dayOf(m.at)
            if (d != null && d != lastDay) {
                rows += RoomRow.Day(d)
                lastDay = d
            }
        }
        rows += RoomRow.Message(m)
    }
    return rows
}

/** Merge a live `channels_message` frame into a loaded page (newest last): replace by id, or append in time order. */
fun mergeMessage(messages: List<RoomMessage>, m: RoomMessage): List<RoomMessage> {
    val i = messages.indexOfFirst { it.id == m.id }
    if (i >= 0) return messages.toMutableList().also { it[i] = m }
    val t = parseChatTs(m.at)
    val at = if (t == null) messages.size else messages.indexOfFirst { (parseChatTs(it.at) ?: Long.MIN_VALUE) > t }.let { if (it < 0) messages.size else it }
    return messages.toMutableList().also { it.add(at, m) }
}

/**
 * A room's messages with its waiting drafts in place. The broker's room page keeps waiting drafts apart (`drafts`, the
 * bar above the composer); the room view also draws each one where it would go, as the Agent's dashed bubble.
 */
fun withDrafts(messages: List<RoomMessage>, drafts: List<ChannelDraft>, agentName: String): List<RoomMessage> {
    val shown = messages.mapNotNullTo(HashSet()) { it.draft_id }
    val extra = drafts.filter { it.stateOf == DraftState.Waiting && it.kindOf == dev.supermux.proto.DraftKind.Send && it.id !in shown }.map { d ->
        RoomMessage(
            id = d.id, room_id = d.room_id, at = d.created_at,
            from = dev.supermux.proto.RoomSender(name = agentName, me = true, agent = true),
            text = d.text, reply_to = d.reply_to, files = d.files, state = MessageState.Draft.wire, draft_id = d.id,
        )
    }
    if (extra.isEmpty()) return messages
    return (messages + extra).sortedBy { parseChatTs(it.at) ?: Long.MAX_VALUE }
}

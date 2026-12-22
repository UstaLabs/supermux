// #183 Channels, the Agent side: the broker calls behind the room view, the owner's composer and the draft cards
// (Core's api.ts). Same path, auth and errors as the Settings side's calls: a refusal throws [ChannelsApiException]
// with the broker's own words. The broker records this device as the actor of every write.
package dev.supermux.net

import dev.supermux.proto.DraftDecisionBody
import dev.supermux.proto.DraftDecisionResult
import dev.supermux.proto.OwnerDelete
import dev.supermux.proto.OwnerEdit
import dev.supermux.proto.OwnerReact
import dev.supermux.proto.OwnerSendBody
import dev.supermux.proto.OwnerSendResult
import dev.supermux.proto.RoomMessagesPage
import dev.supermux.proto.SummariesResponse
import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLPathPart

private fun enc(s: String): String = s.encodeURLPathPart()

/** GET /channels/rooms/<id>/messages: a page, newest last. [before] pages back; [agentOnly] is "<Agent>'s part". */
suspend fun BrokerApi.roomMessages(roomId: String, before: String? = null, limit: Int = 50, agentOnly: Boolean = false): RoomMessagesPage {
    val q = buildList {
        if (before != null) add("before=${enc(before)}")
        add("limit=$limit")
        if (agentOnly) add("agent_only=1")
    }.joinToString("&")
    return channelsCall(HttpMethod.Get, "/channels/rooms/${enc(roomId)}/messages?$q")
}

/** POST /channels/rooms/<id>/send: the owner writes. Room rules don't bind him; the service's limits do. */
suspend fun BrokerApi.roomSend(roomId: String, text: String, replyTo: String? = null, files: List<String> = emptyList()): OwnerSendResult =
    roomOwnerAction(roomId, OwnerSendBody(text = text, reply_to = replyTo, files = files.ifEmpty { null }))

/** React to a message; an empty [emoji] removes the owner's reaction. */
suspend fun BrokerApi.roomReact(roomId: String, messageId: String, emoji: String): OwnerSendResult =
    roomOwnerAction(roomId, OwnerSendBody(react = OwnerReact(messageId, emoji)))

/** Edit one of the owner's own sent messages (inside the service's window). */
suspend fun BrokerApi.roomEdit(roomId: String, messageId: String, text: String): OwnerSendResult =
    roomOwnerAction(roomId, OwnerSendBody(edit = OwnerEdit(messageId, text)))

/** Delete for everyone one of the owner's own sent messages (or the Agent's, on the owner's account). */
suspend fun BrokerApi.roomDelete(roomId: String, messageId: String): OwnerSendResult =
    roomOwnerAction(roomId, OwnerSendBody(delete = OwnerDelete(messageId)))

private suspend fun BrokerApi.roomOwnerAction(roomId: String, body: OwnerSendBody): OwnerSendResult =
    channelsCall(HttpMethod.Post, "/channels/rooms/${enc(roomId)}/send", channelsJson.encodeToString(OwnerSendBody.serializer(), body))

/** POST /channels/drafts/<id>/send: send an Agent's draft; [text] set means the owner edited it first. 409 if decided. */
suspend fun BrokerApi.draftSend(draftId: String, text: String? = null): DraftDecisionResult =
    channelsCall(HttpMethod.Post, "/channels/drafts/${enc(draftId)}/send", channelsJson.encodeToString(DraftDecisionBody.serializer(), DraftDecisionBody(text = text)))

/** POST /channels/drafts/<id>/drop: it never goes out; a struck-through trace stays. */
suspend fun BrokerApi.draftDrop(draftId: String, reason: String? = null): DraftDecisionResult =
    channelsCall(HttpMethod.Post, "/channels/drafts/${enc(draftId)}/drop", channelsJson.encodeToString(DraftDecisionBody.serializer(), DraftDecisionBody(reason = reason)))

/** GET /channels/rooms/<id>/summaries: recent runs, for Agent details. */
suspend fun BrokerApi.roomSummaries(roomId: String): SummariesResponse =
    channelsCall(HttpMethod.Get, "/channels/rooms/${enc(roomId)}/summaries")

/** GET /channels as the Agent side reads it: Settings' parts plus the waiting drafts and each room's next summary. */
@kotlinx.serialization.Serializable
data class AgentChannelsSnapshot(
    val accounts: List<dev.supermux.proto.ChannelAccount> = emptyList(),
    val rooms: List<dev.supermux.proto.ChannelRoom> = emptyList(),
    val drafts: List<dev.supermux.proto.ChannelDraft> = emptyList(),
    val requests: List<dev.supermux.proto.ChannelRequest> = emptyList(),
    /** Per account id (Core's snapshot keeps them apart from the account). */
    val capabilities: Map<String, dev.supermux.proto.ChannelCaps> = emptyMap(),
) {
    /** Per room id: the next summary run (ISO), read from the rooms' counts. Not on the wire as such. */
    @kotlinx.serialization.Transient
    var nextSummary: Map<String, String> = emptyMap()
        internal set
}

@kotlinx.serialization.Serializable
private data class RoomNextDto(val id: String, val next_summary: String? = null)

@kotlinx.serialization.Serializable
private data class RoomsNextDto(val rooms: List<RoomNextDto> = emptyList())

/** #203: a body that isn't the expected JSON is a [ChannelsApiException] like every other Channels failure, never a raw crash. */
private inline fun <T> channelsDecode(block: () -> T): T = try {
    block()
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (e: Throwable) {
    throw ChannelsApiException(200, "unexpected answer: ${e.message?.take(160)}")
}

/** [AgentChannelsSnapshot]; throws [ChannelsApiException] (404 on a broker without Channels). */
suspend fun BrokerApi.agentChannels(): AgentChannelsSnapshot {
    val text = channelsText(HttpMethod.Get, "/channels").ifBlank { "{}" }
    val snap = channelsDecode { channelsJson.decodeFromString(AgentChannelsSnapshot.serializer(), text) }
    val next = runCatching { channelsJson.decodeFromString(RoomsNextDto.serializer(), text) }.getOrNull()
    snap.nextSummary = next?.rooms.orEmpty().mapNotNull { r -> r.next_summary?.let { r.id to it } }.toMap()
    return snap
}

/** An approved WhatsApp Business template: [params] is how many `{{n}}` it takes. */
@kotlinx.serialization.Serializable
data class ChannelTemplate(val name: String, val language: String, val category: String? = null, val params: Int = 0)

@kotlinx.serialization.Serializable
private data class TemplatesDto(val templates: List<ChannelTemplate> = emptyList())

/** GET /channels/accounts/<id>/templates (WhatsApp Business; 422 elsewhere). */
suspend fun BrokerApi.channelTemplates(accountId: String): List<ChannelTemplate> =
    channelsText(HttpMethod.Get, "/channels/accounts/${enc(accountId)}/templates").ifBlank { "{}" }
        .let { text -> channelsDecode { channelsJson.decodeFromString(TemplatesDto.serializer(), text) } }.templates

/** Send an approved template, outside the 24-hour window; [replyTo] picks the conversation in an "anyone" room. */
suspend fun BrokerApi.roomSendTemplate(roomId: String, name: String, language: String, params: List<String>, replyTo: String? = null): OwnerSendResult =
    channelsCall(
        HttpMethod.Post, "/channels/rooms/${enc(roomId)}/send",
        channelsJson.encodeToString(OwnerSendBody.serializer(), OwnerSendBody(reply_to = replyTo, template = dev.supermux.proto.OwnerTemplate(name, language, params.ifEmpty { null }))),
    )

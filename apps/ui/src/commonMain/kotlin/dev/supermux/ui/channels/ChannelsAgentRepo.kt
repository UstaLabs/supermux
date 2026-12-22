// #183 Channels, the Agent side: what the chat cards, Agent details and the room view read, and the owner's actions.
// One interface, two sources: [LiveChannelsAgentRepo] talks to the broker (GET /channels, the room pages, the
// composer and draft calls, the channels_* frames); [FakeChannelsAgentRepo] is the approved prototype's data, for
// tests, screenshots and a broker without Channels yet. The UI never knows which one it has.
package dev.supermux.ui.channels

import androidx.compose.runtime.staticCompositionLocalOf
import dev.supermux.channels.mergeMessage
import dev.supermux.net.BrokerApi
import dev.supermux.net.ChannelsApiException
import dev.supermux.net.agentChannels
import dev.supermux.net.channelTemplates
import dev.supermux.net.roomSendTemplate
import dev.supermux.net.draftDrop
import dev.supermux.net.draftSend
import dev.supermux.net.roomDelete
import dev.supermux.net.roomEdit
import dev.supermux.net.roomMessages
import dev.supermux.net.roomReact
import dev.supermux.net.roomSend
import dev.supermux.proto.ChannelAccount
import dev.supermux.proto.ChannelCaps
import dev.supermux.proto.ChannelDraft
import dev.supermux.proto.ChannelRequest
import dev.supermux.proto.ChannelRoom
import dev.supermux.proto.DraftState
import dev.supermux.proto.RequestState
import dev.supermux.proto.RoomMessage
import dev.supermux.proto.RoomWindow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Everything about Channels the Agent side needs at once. Waiting drafts and requests only. */
data class AgentChannels(
    val accounts: List<ChannelAccount> = emptyList(),
    val rooms: List<ChannelRoom> = emptyList(),
    val drafts: List<ChannelDraft> = emptyList(),
    val requests: List<ChannelRequest> = emptyList(),
    /** Per room id: the next summary run (ISO), for schedule rooms. */
    val nextSummary: Map<String, String> = emptyMap(),
    /** Per account id: what it can do, when the snapshot carries it apart from the account. */
    val capabilities: Map<String, ChannelCaps> = emptyMap(),
) {
    fun account(id: String?): ChannelAccount? = accounts.firstOrNull { it.id == id }
    fun room(id: String?): ChannelRoom? = rooms.firstOrNull { it.id == id }
    fun roomsOf(agent: String): List<ChannelRoom> = rooms.filter { it.agent == agent }
    fun draftsIn(roomId: String): List<ChannelDraft> =
        drafts.filter { it.room_id == roomId && it.stateOf == DraftState.Waiting }.sortedBy { it.created_at }
    fun draftCountOf(agent: String): Int {
        val mine = roomsOf(agent).mapTo(HashSet()) { it.id }
        return drafts.count { it.room_id in mine && it.stateOf == DraftState.Waiting }
    }
    /** Requests that would reach [agent] once let in. Only the owner sees them; the Agent never does. */
    fun requestsFor(agent: String): List<ChannelRequest> =
        requests.filter { it.stateOf == RequestState.Waiting && landsAgent(it) == agent }
    /** The Agent a request lands with, or null: with no "anyone who writes in" room it belongs to no Agent until the
     *  owner picks one (Settings ▸ Channels' Agent picker). The broker sends that as an empty agent. */
    fun landsAgent(q: ChannelRequest): String? =
        q.lands?.agent?.takeIf { it.isNotBlank() } ?: q.lands?.room_id?.let { room(it)?.agent }
    fun caps(accountId: String?): ChannelCaps? = accountId?.let { capabilities[it] }
    fun draft(id: String?): ChannelDraft? = drafts.firstOrNull { it.id == id }
}

/** One room's loaded history, newest last. */
data class RoomPage(
    val roomId: String,
    val messages: List<RoomMessage> = emptyList(),
    val drafts: List<ChannelDraft> = emptyList(),
    /** Pass to [ChannelsAgentRepo.loadOlder]; null when the floor is reached. */
    val older: String? = null,
    val floor: String = "",
    val window: RoomWindow? = null,
    /** Per message id: the reply window of that message's conversation ("anyone" rooms). */
    val windows: Map<String, RoomWindow> = emptyMap(),
    val loading: Boolean = false,
    val error: String? = null,
    val loaded: Boolean = false,
) {
    val reachedFloor: Boolean get() = loaded && older == null
}

/** What an owner's action came to. A refusal carries the broker's (or the service's) own words. */
sealed interface ChannelsResult {
    data object Ok : ChannelsResult
    data class Refused(val message: String) : ChannelsResult
}

interface ChannelsAgentRepo {
    val state: StateFlow<AgentChannels>
    /** Read the snapshot again (an Agent's chat opened, a reconnect, a periodic check until frames carry changes). */
    suspend fun refresh()

    /** Apply the broker's live changes (`channels_message`, `channels_draft`) until cancelled. */
    suspend fun follow() {}
    fun page(roomId: String): StateFlow<RoomPage>
    /** Load (or reload) the newest page of a room. */
    suspend fun open(roomId: String)
    suspend fun loadOlder(roomId: String)
    suspend fun send(roomId: String, text: String, replyTo: String? = null, files: List<String> = emptyList()): ChannelsResult
    suspend fun react(roomId: String, messageId: String, emoji: String): ChannelsResult
    suspend fun edit(roomId: String, messageId: String, text: String): ChannelsResult
    suspend fun delete(roomId: String, messageId: String): ChannelsResult
    /** [text] set: the owner edited the draft and sends his version. */
    suspend fun sendDraft(draftId: String, text: String? = null): ChannelsResult
    suspend fun dropDraft(draftId: String): ChannelsResult
    suspend fun approveRequest(requestId: String): ChannelsResult
    suspend fun ignoreRequest(requestId: String): ChannelsResult
    /** The account's approved templates (WhatsApp Business); null when it has none or can't say. */
    suspend fun templates(accountId: String): List<dev.supermux.net.ChannelTemplate>? = null
    suspend fun sendTemplate(roomId: String, t: dev.supermux.net.ChannelTemplate, params: List<String>, replyTo: String? = null): ChannelsResult =
        ChannelsResult.Refused("unsupported")
    /** Upload a file for the composer (POST /upload, under the room's Agent session); its file id, or null. */
    suspend fun upload(sessionId: String, file: dev.supermux.ui.platform.PickedFile): String?
}

/**
 * The Channels source of the chat on screen: its Agent's machine's. Provided by [ChannelsChatFrame] from
 * [LocalChannelsAgentSource]; null outside an Agent's chat, or where Channels isn't wired.
 */
val LocalChannelsAgent = androidx.compose.runtime.compositionLocalOf<ChannelsAgentRepo?> { null }

/** Rooms live on the machine that runs the Agent: one repository per machine, found by the Agent's session. */
fun interface ChannelsAgentSource {
    fun repoFor(sessionId: String): ChannelsAgentRepo?
}

/** The app's source of Channels repositories; null where Channels isn't wired (a test that doesn't care). */
val LocalChannelsAgentSource = staticCompositionLocalOf<ChannelsAgentSource?> { null }

/** One [LiveChannelsAgentRepo] per machine [hostOf] names (by identity), made on first use. */
class LiveChannelsAgentSource<H : Any>(
    private val hostOf: (sessionId: String) -> H?,
    private val apiOf: (H) -> BrokerApi?,
    private val framesOf: (H) -> kotlinx.coroutines.flow.Flow<dev.supermux.proto.ServerFrame>? = { null },
) : ChannelsAgentSource {
    private val repos = HashMap<H, LiveChannelsAgentRepo>()
    override fun repoFor(sessionId: String): ChannelsAgentRepo? {
        val h = hostOf(sessionId) ?: return null
        return repos.getOrPut(h) { LiveChannelsAgentRepo(frames = { framesOf(h) }) { apiOf(h) } }
    }
}

// ── Live ─────────────────────────────────────────────────────────────────────────────────────────────────────────

/**
 * The broker-backed source. [api] is the selected host's client (null while it has none). Live changes arrive through
 * [onMessage], [onDraft] and [onChanged] from the `channels_*` frames; every owner action also applies the broker's
 * answer at once, so the screen never waits for the frame.
 */
class LiveChannelsAgentRepo(
    private val frames: () -> kotlinx.coroutines.flow.Flow<dev.supermux.proto.ServerFrame>? = { null },
    private val api: () -> BrokerApi?,
) : ChannelsAgentRepo {
    private val _state = MutableStateFlow(AgentChannels())
    override val state: StateFlow<AgentChannels> = _state.asStateFlow()
    private val pages = HashMap<String, MutableStateFlow<RoomPage>>()

    override fun page(roomId: String): StateFlow<RoomPage> = pageFlow(roomId).asStateFlow()

    private fun pageFlow(roomId: String) = pages.getOrPut(roomId) { MutableStateFlow(RoomPage(roomId)) }

    /** Reload the snapshot (start, reconnect, a `channels_account` / `channels_room` / `channels_request` frame). */
    override suspend fun refresh() {
        val a = api() ?: return
        val snap = try {
            a.agentChannels()
        } catch (e: ChannelsApiException) {
            // 404: a broker without Channels (or an older one that answers /channels with its web page, #203).
            // Nothing about rooms shows anywhere.
            if (e.status == 404) _state.value = AgentChannels()
            return
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            // #203: this runs in the Agent chat's LaunchedEffect, where an escaping exception is the desktop's
            // "Error" dialog. A snapshot we can't read leaves the last one on screen; the next refresh tries again.
            println("[Channels] refresh failed: ${e.message?.take(160)}")
            return
        }
        _state.value = AgentChannels(
            accounts = snap.accounts,
            rooms = snap.rooms,
            drafts = snap.drafts,
            requests = snap.requests,
            nextSummary = snap.nextSummary + snap.rooms.mapNotNull { r -> r.next_summary?.let { r.id to it } },
            capabilities = snap.capabilities,
        )
    }

    override suspend fun follow() {
        frames()?.collect { f ->
            when (f) {
                is dev.supermux.proto.ServerFrame.ChannelsMessage -> onMessage(f.room_id, f.message)
                is dev.supermux.proto.ServerFrame.ChannelsDraft -> onDraft(f.draft)
                else -> Unit
            }
        }
    }

    /** A `channels_message` frame: a new or changed room message. */
    fun onMessage(roomId: String, m: RoomMessage) {
        pages[roomId]?.update { p -> if (p.loaded) p.copy(messages = mergeMessage(p.messages, m)) else p }
    }

    /** A `channels_draft` frame: a draft was made or decided. */
    fun onDraft(d: ChannelDraft) {
        _state.update { s ->
            val rest = s.drafts.filterNot { it.id == d.id }
            s.copy(drafts = if (d.stateOf == DraftState.Waiting) rest + d else rest)
        }
        pages[d.room_id]?.update { p ->
            val rest = p.drafts.filterNot { it.id == d.id }
            p.copy(drafts = if (d.stateOf == DraftState.Waiting) rest + d else rest)
        }
    }

    override suspend fun open(roomId: String) {
        val a = api() ?: return
        val f = pageFlow(roomId)
        f.update { it.copy(loading = true, error = null) }
        try {
            val p = a.roomMessages(roomId)
            f.value = RoomPage(roomId, p.messages, p.drafts, p.older, p.floor, p.window, p.windows, loading = false, loaded = true)
        } catch (e: ChannelsApiException) {
            f.update { it.copy(loading = false, error = e.message) }
        }
    }

    override suspend fun loadOlder(roomId: String) {
        val a = api() ?: return
        val f = pageFlow(roomId)
        val before = f.value.older ?: return
        if (f.value.loading) return
        f.update { it.copy(loading = true) }
        try {
            val p = a.roomMessages(roomId, before = before)
            f.update { it.copy(messages = p.messages + it.messages.filterNot { m -> p.messages.any { o -> o.id == m.id } }, older = p.older, floor = p.floor.ifEmpty { it.floor }, loading = false) }
        } catch (e: ChannelsApiException) {
            f.update { it.copy(loading = false, error = e.message) }
        }
    }

    private suspend fun act(roomId: String?, block: suspend (BrokerApi) -> RoomMessage?): ChannelsResult {
        val a = api() ?: return ChannelsResult.Refused("")
        return try {
            val m = block(a)
            if (m != null && roomId != null) onMessage(roomId, m)
            ChannelsResult.Ok
        } catch (e: ChannelsApiException) {
            ChannelsResult.Refused(e.message.orEmpty())
        } catch (e: CancellationException) {
            throw e
        }
    }

    override suspend fun send(roomId: String, text: String, replyTo: String?, files: List<String>) =
        act(roomId) { it.roomSend(roomId, text, replyTo, files).message }

    override suspend fun react(roomId: String, messageId: String, emoji: String) =
        act(roomId) { it.roomReact(roomId, messageId, emoji).message }

    override suspend fun edit(roomId: String, messageId: String, text: String) =
        act(roomId) { it.roomEdit(roomId, messageId, text).message }

    override suspend fun delete(roomId: String, messageId: String) =
        act(roomId) { it.roomDelete(roomId, messageId).message }

    override suspend fun sendDraft(draftId: String, text: String?): ChannelsResult {
        val roomId = _state.value.draft(draftId)?.room_id
        return act(roomId) { a -> a.draftSend(draftId, text).also { r -> r.draft?.let(::onDraft) }.message }
    }

    override suspend fun dropDraft(draftId: String): ChannelsResult {
        val roomId = _state.value.draft(draftId)?.room_id
        return act(roomId) { a -> a.draftDrop(draftId).also { r -> r.draft?.let(::onDraft) }.message }
    }

    override suspend fun approveRequest(requestId: String): ChannelsResult {
        val r = act(null) { it.approveChannelRequest(requestId); null }
        refresh()
        return r
    }

    override suspend fun ignoreRequest(requestId: String): ChannelsResult {
        val r = act(null) { it.ignoreChannelRequest(requestId); null }
        refresh()
        return r
    }

    override suspend fun templates(accountId: String): List<dev.supermux.net.ChannelTemplate>? {
        val a = api() ?: return null
        return try { a.channelTemplates(accountId) } catch (_: ChannelsApiException) { null }
    }

    override suspend fun sendTemplate(roomId: String, t: dev.supermux.net.ChannelTemplate, params: List<String>, replyTo: String?) =
        act(roomId) { it.roomSendTemplate(roomId, t.name, t.language, params, replyTo).message }

    override suspend fun upload(sessionId: String, file: dev.supermux.ui.platform.PickedFile): String? {
        val a = api() ?: return null
        return try {
            a.uploadResumable(sessionId, file.source, file.name, file.mime).file_id
        } catch (e: CancellationException) {
            // Every BrokerApi failure is a CancellationException: only a real cancellation goes on up.
            if (kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive == false) throw e
            null
        }
    }
}

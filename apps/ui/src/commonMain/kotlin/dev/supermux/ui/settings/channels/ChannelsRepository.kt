// Settings ▸ Channels (#182): what the pages read and change. The broker decides everything (which room, who may
// wake, send or draft); these pages only show its snapshot (GET /channels) and send the owner's changes, then read the
// snapshot again. [BrokerChannelsRepository] talks to one host's broker; [FakeChannelsRepository] is the prototype's
// data for previews, tests and demos.
package dev.supermux.ui.settings.channels

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import dev.supermux.net.BrokerApi
import dev.supermux.net.ChannelsApiException
import dev.supermux.proto.AccountPatch
import dev.supermux.proto.ChannelAccount
import dev.supermux.proto.ChannelAccountSetup
import dev.supermux.proto.ChannelChatInfo
import dev.supermux.proto.ChannelsSnapshot
import dev.supermux.proto.CreateAccountBody
import dev.supermux.proto.LoginBody
import dev.supermux.proto.NewRoom
import dev.supermux.proto.RoomPatch
import dev.supermux.proto.ServerFrame
import dev.supermux.proto.SessionInfo
import dev.supermux.state.FleetStore
import dev.supermux.state.HostStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow

/** What a call answered: its value, or why it was refused (the broker's own words). */
sealed interface ChannelsResult<out T> {
    data class Ok<T>(val value: T) : ChannelsResult<T>
    data class Failed(val message: String, val status: Int = 0) : ChannelsResult<Nothing>
}

/** Where the page stands: still loading, the broker has no Channels (an older one), it failed, or the snapshot. */
sealed interface ChannelsLoad {
    data object Loading : ChannelsLoad
    data object Unsupported : ChannelsLoad
    data class Failed(val message: String) : ChannelsLoad
    data class Ready(val snapshot: ChannelsSnapshot) : ChannelsLoad
}

@Stable
interface ChannelsRepository {
    val load: StateFlow<ChannelsLoad>

    /** Every session on this page's machine; the Agents among them are who rooms can go to. */
    val sessions: StateFlow<List<SessionInfo>>

    /** The machine's name, for the scope line and what a linked phone calls the device ("supermux (studio-mini)"). */
    val machineName: String?

    /**
     * How often an open page asks again when no frame told it (a missed frame, an older broker); null never (the
     * fake, whose state only changes by the page's own writes).
     */
    val refreshEveryMs: Long? get() = 30_000L

    /** The broker's live frames (`channels_*` among them): a change re-reads the snapshot, a login shows its QR. */
    val frames: Flow<ServerFrame> get() = emptyFlow()

    /** Where an Agent's picture comes from. */
    fun apiFor(sessionId: String): BrokerApi? = null

    /** Whether a session is on this page's machine (a phone's fleet lists every machine's sessions). */
    fun onThisMachine(sessionId: String): Boolean = true

    suspend fun refresh()
    /** What the owner pastes into the service after connecting (Business: Meta's webhook), or null. */
    suspend fun setup(accountId: String): ChannelsResult<ChannelAccountSetup?> = ChannelsResult.Ok(null)
    suspend fun patchAccount(id: String, patch: AccountPatch): ChannelsResult<Unit>
    suspend fun disconnect(id: String): ChannelsResult<Unit>
    suspend fun chats(accountId: String): ChannelsResult<List<ChannelChatInfo>>
    suspend fun addRooms(accountId: String, rooms: List<NewRoom>): ChannelsResult<Unit>
    suspend fun patchRoom(id: String, patch: RoomPatch): ChannelsResult<Unit>
    suspend fun removeRoom(id: String): ChannelsResult<Unit>
    /** Let a stranger in; [agent] is who answers them, required when the request names no Agent. */
    suspend fun approve(requestId: String, agent: String? = null): ChannelsResult<Unit>
    suspend fun ignore(requestId: String): ChannelsResult<Unit>
    suspend fun createAccount(body: CreateAccountBody): ChannelsResult<ChannelAccount>
    /** Starts (or restarts) an account's login; its progress arrives on [frames] as [ServerFrame.ChannelsLogin]. */
    suspend fun login(accountId: String, body: LoginBody): ChannelsResult<Unit>
}

/** "Say it is an AI" for every account at once: one patch per account that differs. */
suspend fun ChannelsRepository.setSignAll(snapshot: ChannelsSnapshot, on: Boolean): ChannelsResult<Unit> {
    for (a in snapshot.accounts.filter { it.sign_replies != on }) {
        val r = patchAccount(a.id, AccountPatch(sign_replies = on))
        if (r is ChannelsResult.Failed) return r
    }
    return ChannelsResult.Ok(Unit)
}

/** The Agents among [sessions], in name order: who a room can go to. */
fun List<SessionInfo>.channelAgents(): List<SessionInfo> =
    filter { it.role == "personal_assistant" }.sortedBy { it.name.lowercase() }

/** Whether [frame] changes what Settings ▸ Channels shows (so the snapshot is read again). */
fun isChannelsChange(frame: ServerFrame): Boolean = frame is ServerFrame.ChannelsAccountChanged ||
    frame is ServerFrame.ChannelsAccountRemoved || frame is ServerFrame.ChannelsRoomChanged ||
    frame is ServerFrame.ChannelsRoomRemoved || frame is ServerFrame.ChannelsRequestChanged ||
    (frame is ServerFrame.ChannelsLogin && (frame.step == "done" || frame.step == "failed"))

/**
 * [ChannelsRepository] against one broker. [api] is read at every call, so a phone that switches its active machine
 * talks to the new one; [hostKey] says which machine the snapshot belongs to, and a different one starts over.
 */
class BrokerChannelsRepository(
    private val api: () -> BrokerApi?,
    override val sessions: StateFlow<List<SessionInfo>>,
    private val hostKey: () -> Any? = { api() },
    private val machine: () -> String? = { null },
    private val apiForSession: (String) -> BrokerApi? = { api() },
    private val isHere: (String) -> Boolean = { true },
    private val liveFrames: () -> Flow<ServerFrame>? = { null },
    override val refreshEveryMs: Long? = 30_000L,
) : ChannelsRepository {
    private val _load = MutableStateFlow<ChannelsLoad>(ChannelsLoad.Loading)
    override val load: StateFlow<ChannelsLoad> = _load.asStateFlow()
    private var loadedFor: Any? = null

    override val machineName: String? get() = machine()
    override val frames: Flow<ServerFrame> get() = liveFrames() ?: emptyFlow()

    override fun apiFor(sessionId: String): BrokerApi? = apiForSession(sessionId)

    override fun onThisMachine(sessionId: String): Boolean = isHere(sessionId)

    override suspend fun refresh() {
        val a = api() ?: run {
            _load.value = ChannelsLoad.Failed("not connected")
            return
        }
        val key = hostKey()
        if (key != loadedFor) {
            loadedFor = key
            _load.value = ChannelsLoad.Loading
        }
        _load.value = try {
            ChannelsLoad.Ready(a.getChannels())
        } catch (e: ChannelsApiException) {
            when {
                // An older broker has no /channels at all.
                e.status == 404 -> ChannelsLoad.Unsupported
                // A refresh that fails keeps what is showing: a blip must not blank the page.
                _load.value is ChannelsLoad.Ready -> _load.value
                else -> ChannelsLoad.Failed(e.message ?: "unavailable")
            }
        } catch (c: CancellationException) {
            throw c
        }
    }

    private suspend fun <T> call(block: suspend (BrokerApi) -> T): ChannelsResult<T> {
        val a = api() ?: return ChannelsResult.Failed("not connected")
        return try {
            ChannelsResult.Ok(block(a))
        } catch (e: ChannelsApiException) {
            ChannelsResult.Failed(e.message ?: "unavailable", e.status)
        }
    }

    /** A write, then the snapshot again (the broker answers the one thing changed, not the whole page). */
    private suspend fun write(block: suspend (BrokerApi) -> Unit): ChannelsResult<Unit> {
        val r = call(block)
        refresh()
        return r
    }

    override suspend fun patchAccount(id: String, patch: AccountPatch) = write { it.patchChannelAccount(id, patch) }
    override suspend fun disconnect(id: String) = write { it.deleteChannelAccount(id) }
    override suspend fun chats(accountId: String) = call { it.channelChats(accountId) }
    override suspend fun addRooms(accountId: String, rooms: List<NewRoom>) = write { a ->
        for (r in rooms) a.addChannelRoom(r.copy(account_id = accountId))
    }
    override suspend fun patchRoom(id: String, patch: RoomPatch) = write { it.patchChannelRoom(id, patch) }
    override suspend fun removeRoom(id: String) = write { it.deleteChannelRoom(id) }
    override suspend fun approve(requestId: String, agent: String?) = write { it.approveChannelRequest(requestId, agent) }
    override suspend fun ignore(requestId: String) = write { it.ignoreChannelRequest(requestId) }
    override suspend fun createAccount(body: CreateAccountBody): ChannelsResult<ChannelAccount> {
        val r = call { it.createChannelAccount(body) }
        refresh()
        return r
    }
    override suspend fun login(accountId: String, body: LoginBody) = call { it.loginChannelAccount(accountId, body) }
    override suspend fun setup(accountId: String) = call { it.channelAccountSetup(accountId) }
}

/** Channels against one paired host: desktop's wiring. */
@Composable
fun rememberChannelsRepository(app: HostStore, machineName: String?): ChannelsRepository = remember(app, machineName) {
    BrokerChannelsRepository(
        api = { app.api },
        sessions = app.sessions,
        hostKey = { app },
        machine = { machineName },
        liveFrames = { app.client.frames },
    )
}

/** Channels against the fleet's ACTIVE host: Android's, iOS's and the web's wiring. */
@Composable
fun rememberChannelsRepository(fleet: FleetStore, machineName: String?): ChannelsRepository = remember(fleet, machineName) {
    BrokerChannelsRepository(
        api = { fleet.activeApp()?.api },
        sessions = fleet.sessions,
        hostKey = { fleet.activeApp() },
        machine = { machineName },
        apiForSession = { id -> fleet.appFor(id)?.api },
        isHere = { id -> fleet.appFor(id) === fleet.activeApp() },
        liveFrames = { fleet.activeApp()?.client?.frames },
    )
}

// Settings ▸ Channels (#182): what the pages read and change. The broker decides everything (which room, who may
// wake, send or draft); these pages only show its snapshot and send the owner's changes. [BrokerChannelsRepository]
// talks to one host's broker; [FakeChannelsRepository] is the prototype's data for previews, tests and demos.
package dev.supermux.ui.settings.channels

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import dev.supermux.net.BrokerApi
import dev.supermux.net.ChannelsApiException
import dev.supermux.proto.AccountPatch
import dev.supermux.proto.ChannelChatInfo
import dev.supermux.proto.ChannelsSettingsPatch
import dev.supermux.proto.ChannelsSnapshot
import dev.supermux.proto.ConnectAttempt
import dev.supermux.proto.ConnectBody
import dev.supermux.proto.NewRoom
import dev.supermux.proto.RoomPatch
import dev.supermux.proto.SessionInfo
import dev.supermux.state.FleetStore
import dev.supermux.state.HostStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What a write answered: the snapshot as kept, or why it was refused (the broker's own words). */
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

    /**
     * How often an open page asks again (a new request, an account logged out) until the broker pushes changes; null
     * never (the fake, whose state only changes by the page's own writes).
     */
    val refreshEveryMs: Long? get() = 15_000L

    /** The machine's name, for the scope line and what a linked phone calls the device ("supermux (studio-mini)"). */
    val machineName: String?

    /** Where an Agent's picture comes from. */
    fun apiFor(sessionId: String): BrokerApi? = null

    /** Whether a session is on this page's machine (a phone's fleet lists every machine's sessions). */
    fun onThisMachine(sessionId: String): Boolean = true

    suspend fun refresh()
    suspend fun patchSettings(patch: ChannelsSettingsPatch): ChannelsResult<ChannelsSnapshot>
    suspend fun patchAccount(id: String, patch: AccountPatch): ChannelsResult<ChannelsSnapshot>
    suspend fun disconnect(id: String): ChannelsResult<ChannelsSnapshot>
    suspend fun chats(accountId: String): ChannelsResult<List<ChannelChatInfo>>
    suspend fun addRooms(accountId: String, rooms: List<NewRoom>): ChannelsResult<ChannelsSnapshot>
    suspend fun patchRoom(id: String, patch: RoomPatch): ChannelsResult<ChannelsSnapshot>
    suspend fun removeRoom(id: String): ChannelsResult<ChannelsSnapshot>
    suspend fun approve(requestId: String): ChannelsResult<ChannelsSnapshot>
    suspend fun ignore(requestId: String): ChannelsResult<ChannelsSnapshot>
    suspend fun startConnect(body: ConnectBody): ChannelsResult<ConnectAttempt>
    suspend fun connectStatus(attemptId: String): ChannelsResult<ConnectAttempt>
    suspend fun connectByPhone(attemptId: String, phone: String): ChannelsResult<ConnectAttempt>
    suspend fun cancelConnect(attemptId: String)
}

/** The Agents among [sessions], in name order: who a room can go to. */
fun List<SessionInfo>.channelAgents(): List<SessionInfo> =
    filter { it.role == "personal_assistant" }.sortedBy { it.name.lowercase() }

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
) : ChannelsRepository {
    private val _load = MutableStateFlow<ChannelsLoad>(ChannelsLoad.Loading)
    override val load: StateFlow<ChannelsLoad> = _load.asStateFlow()
    private var loadedFor: Any? = null

    override val machineName: String? get() = machine()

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
                e.status == 404 -> ChannelsLoad.Unsupported
                // A refresh that fails keeps what is showing: a blip must not blank the page.
                _load.value is ChannelsLoad.Ready -> _load.value
                else -> ChannelsLoad.Failed(e.message ?: "unavailable")
            }
        } catch (c: CancellationException) {
            throw c
        }
    }

    private suspend fun write(op: suspend (BrokerApi) -> ChannelsSnapshot): ChannelsResult<ChannelsSnapshot> =
        when (val r = call(op)) {
            is ChannelsResult.Ok -> {
                _load.value = ChannelsLoad.Ready(r.value)
                r
            }
            is ChannelsResult.Failed -> r
        }

    private suspend fun <T> call(block: suspend (BrokerApi) -> T): ChannelsResult<T> {
        val a = api() ?: return ChannelsResult.Failed("not connected")
        return try {
            ChannelsResult.Ok(block(a))
        } catch (e: ChannelsApiException) {
            ChannelsResult.Failed(e.message ?: "unavailable", e.status)
        }
    }

    override suspend fun patchSettings(patch: ChannelsSettingsPatch) = write { it.patchChannelsSettings(patch) }
    override suspend fun patchAccount(id: String, patch: AccountPatch) = write { it.patchChannelAccount(id, patch) }
    override suspend fun disconnect(id: String) = write { it.deleteChannelAccount(id) }
    override suspend fun chats(accountId: String) = call { it.channelChats(accountId) }
    override suspend fun addRooms(accountId: String, rooms: List<NewRoom>) = write { it.addChannelRooms(accountId, rooms) }
    override suspend fun patchRoom(id: String, patch: RoomPatch) = write { it.patchChannelRoom(id, patch) }
    override suspend fun removeRoom(id: String) = write { it.deleteChannelRoom(id) }
    override suspend fun approve(requestId: String) = write { it.approveChannelRequest(requestId) }
    override suspend fun ignore(requestId: String) = write { it.ignoreChannelRequest(requestId) }
    override suspend fun startConnect(body: ConnectBody) = call { it.startChannelConnect(body) }
    override suspend fun connectStatus(attemptId: String) = call { it.channelConnect(attemptId) }
    override suspend fun connectByPhone(attemptId: String, phone: String) = call { it.channelConnectByPhone(attemptId, phone) }
    override suspend fun cancelConnect(attemptId: String) {
        call { it.cancelChannelConnect(attemptId) }
    }
}

/** Channels against one paired host: desktop's wiring. */
@Composable
fun rememberChannelsRepository(app: HostStore, machineName: String?): ChannelsRepository = remember(app, machineName) {
    BrokerChannelsRepository(
        api = { app.api },
        sessions = app.sessions,
        hostKey = { app },
        machine = { machineName },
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
    )
}

// The approved prototype's data as a working ChannelsRepository: previews, UI tests and a demo run the real pages on
// it with no broker. It keeps the broker's rules that the pages rely on (new rooms start safe, an approved stranger
// lands where the request said, a disconnect takes its rooms, a login reports through channels_login frames) so a
// test that passes here means the page is right.
package dev.supermux.ui.settings.channels

import dev.supermux.proto.AccountPatch
import dev.supermux.proto.ChannelAccount
import dev.supermux.proto.ChannelAccountSetup
import dev.supermux.proto.ChannelCaps
import dev.supermux.proto.ChannelChatInfo
import dev.supermux.proto.ChannelRequest
import dev.supermux.proto.ChannelRequestLands
import dev.supermux.proto.ChannelRoom
import dev.supermux.proto.ChannelSenderRef
import dev.supermux.proto.ChannelServiceInfo
import dev.supermux.proto.ChannelWindowCap
import dev.supermux.proto.ChannelsSnapshot
import dev.supermux.proto.CreateAccountBody
import dev.supermux.proto.LoginBody
import dev.supermux.proto.NewRoom
import dev.supermux.proto.RequestState
import dev.supermux.proto.RoomKind
import dev.supermux.proto.RoomLooks
import dev.supermux.proto.RoomPatch
import dev.supermux.proto.ServerFrame
import dev.supermux.proto.SessionInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class FakeChannelsRepository(
    snapshot: ChannelsSnapshot = prototypeSnapshot(),
    agents: List<SessionInfo> = prototypeAgents(),
    override val machineName: String? = "studio-mini",
    /** Seconds the fake phone takes to scan a QR (or type a code); 0 = never (the QR stays up). */
    private val scanAfterSec: Int = 2,
    /** What every write answers instead, when set: a refusal to show. */
    var failWith: String? = null,
    /** A secret the fake service refuses ("bad"): its login fails, naming that the token was refused. */
    private val refusedSecret: String = "bad",
    /** The broker's public address (the relay); null = none, so a webhook has no callback URL yet. */
    private val publicUrl: String? = "https://h-studio.relay.supermux.dev",
    /** Re-read period the pages may use; null (the default) keeps tests free of polling loops. */
    private val refreshMs: Long? = null,
) : ChannelsRepository {
    private val _load = MutableStateFlow<ChannelsLoad>(ChannelsLoad.Ready(snapshot))
    override val load: StateFlow<ChannelsLoad> = _load.asStateFlow()
    override val sessions: StateFlow<List<SessionInfo>> = MutableStateFlow(agents)
    private val _frames = MutableSharedFlow<ServerFrame>(replay = 8, extraBufferCapacity = 16)
    override val frames: Flow<ServerFrame> = _frames
    override val refreshEveryMs: Long? get() = refreshMs

    /** Chats that start on the service after linking (someone writes to the number for the first time). */
    private val newChats = mutableMapOf<String, MutableList<ChannelChatInfo>>()

    fun chatStarts(accountId: String, chat: ChannelChatInfo) {
        newChats.getOrPut(accountId) { mutableListOf() } += chat
    }

    /** Every write, in order ("patchRoom r1 looks=schedule"): what a test asserts on. */
    val log = mutableListOf<String>()

    private var seq = 100
    private val secretsOf = mutableMapOf<String, Map<String, String>>()

    val snapshot: ChannelsSnapshot get() = (_load.value as ChannelsLoad.Ready).snapshot

    private fun set(s: ChannelsSnapshot) {
        _load.value = ChannelsLoad.Ready(s)
    }

    private inline fun write(what: String, change: (ChannelsSnapshot) -> ChannelsSnapshot): ChannelsResult<Unit> {
        failWith?.let { return ChannelsResult.Failed(it, 400) }
        log += what
        set(change(snapshot))
        return ChannelsResult.Ok(Unit)
    }

    override suspend fun refresh() {}

    override suspend fun setup(accountId: String): ChannelsResult<ChannelAccountSetup?> {
        val a = snapshot.accounts.firstOrNull { it.id == accountId } ?: return ChannelsResult.Failed("no such account", 404)
        return ChannelsResult.Ok(
            if (a.service != "whatsapp_business") null
            else ChannelAccountSetup(publicUrl?.let { "$it/channels/hooks/whatsapp_business/${a.id}" }, "vt_7f3c9a1e", listOf("messages")),
        )
    }

    override suspend fun patchAccount(id: String, patch: AccountPatch) = also { patch.secrets?.let { secretsOf[id] = secretsOf[id].orEmpty() + it } }.write("patchAccount $id${patch.own_identity?.let { " own=$it" } ?: ""}${patch.sign_replies?.let { " sign=$it" } ?: ""}") { s ->
        s.copy(accounts = s.accounts.map { a ->
            if (a.id != id) a else a.copy(
                label = patch.label ?: a.label,
                scope = patch.scope ?: a.scope,
                sign_replies = patch.sign_replies ?: a.sign_replies,
                own_identity = patch.own_identity ?: a.own_identity,
                status = when (patch.disabled) {
                    true -> "disabled"
                    false -> "connected"
                    null -> a.status
                },
            )
        })
    }

    override suspend fun disconnect(id: String) = write("disconnect $id") { s ->
        s.copy(
            accounts = s.accounts.filter { it.id != id },
            rooms = s.rooms.filter { it.account_id != id },
            requests = s.requests.filter { it.account_id != id },
        )
    }

    override suspend fun chats(accountId: String): ChannelsResult<List<ChannelChatInfo>> {
        failWith?.let { return ChannelsResult.Failed(it, 400) }
        val a = snapshot.accounts.firstOrNull { it.id == accountId } ?: return ChannelsResult.Failed("no such account", 404)
        val rooms = snapshot.roomsOf(accountId)
        return ChannelsResult.Ok((prototypeChats(a) + newChats[accountId].orEmpty()).map { c -> c.copy(room_id = rooms.firstOrNull { it.name == c.name }?.id) })
    }

    override suspend fun addRooms(accountId: String, rooms: List<NewRoom>) = write("addRooms $accountId ${rooms.joinToString { "${it.chat_ref}>${it.agent}" }}") { s ->
        val acc = s.accounts.first { it.id == accountId }
        val known = prototypeChats(acc).associateBy { it.chat_ref }
        s.copy(rooms = s.rooms + rooms.map { n ->
            val chat = known[n.chat_ref]
            val kind = RoomKind.of(n.kind ?: chat?.kind ?: "direct") ?: RoomKind.Direct
            val rules = defaultRoomRules(kind)
            ChannelRoom(
                id = "r_${seq++}",
                account_id = accountId,
                name = n.name ?: chat?.name ?: n.chat_ref,
                kind = kind.wire,
                agent = n.agent,
                looks = rules.first.wire,
                may = rules.second.wire,
                who = rules.third.wire,
                summary_at = if (rules.first == RoomLooks.Schedule) listOf("18:00") else emptyList(),
                people_count = n.people_count ?: chat?.people_count,
                self_chat = n.is_self == true,
            )
        })
    }

    override suspend fun patchRoom(id: String, patch: RoomPatch) = write("patchRoom $id ${patchText(patch)}") { s ->
        s.copy(rooms = s.rooms.map { r ->
            if (r.id != id) r else r.copy(
                agent = patch.agent ?: r.agent,
                looks = patch.looks ?: r.looks,
                summary_at = patch.summary_at ?: r.summary_at,
                may = patch.may ?: r.may,
                who = patch.who ?: r.who,
                self_chat = patch.self_chat ?: r.self_chat,
                trigger_word = when (patch.trigger_word) {
                    null -> r.trigger_word
                    "" -> null
                    else -> patch.trigger_word
                },
            )
        })
    }

    override suspend fun removeRoom(id: String) = write("removeRoom $id") { s -> s.copy(rooms = s.rooms.filter { it.id != id }) }

    override suspend fun approve(requestId: String, agent: String?): ChannelsResult<Unit> {
        val q = snapshot.requests.firstOrNull { it.id == requestId } ?: return ChannelsResult.Failed("no such request", 404)
        // As the broker: a request that names no Agent needs one picked.
        if (q.lands?.room_id == null && q.lands?.agent.isNullOrBlank() && agent == null) return ChannelsResult.Failed("Pick the Agent who answers them.", 400)
        return approveWith(q, agent)
    }

    private fun approveWith(q: ChannelRequest, agent: String?) = write("approve ${q.id}${agent?.let { " agent=$it" } ?: ""}") { s ->
        val requestId = q.id
        var rooms = s.rooms
        val newWith = agent ?: q.lands?.takeIf { it.room_id == null }?.agent?.takeIf { it.isNotBlank() }
        if (newWith != null) {
            rooms = rooms + ChannelRoom(
                id = "r_${seq++}", account_id = q.account_id, name = q.sender.name, kind = "direct", agent = newWith,
                looks = "every", may = "ask", who = "everyone",
            )
        }
        // The snapshot lists waiting requests only.
        s.copy(rooms = rooms, requests = s.requests.filter { it.id != requestId })
    }

    override suspend fun ignore(requestId: String) = write("ignore $requestId") { s ->
        s.copy(requests = s.requests.filter { it.id != requestId })
    }

    override suspend fun createAccount(body: CreateAccountBody): ChannelsResult<ChannelAccount> {
        failWith?.let { return ChannelsResult.Failed(it, 400) }
        val info = snapshot.serviceInfo(body.service, body.how)
        if (info != null && !info.available) return ChannelsResult.Failed("${info.service} ${info.why_not}", 422)
        val id = "a_${seq++}"
        log += "createAccount ${body.service}/${body.how} own=${body.own_identity}"
        val a = ChannelAccount(id, body.service, body.how, body.label, status = "connecting", own_identity = body.own_identity ?: (body.how == "linked_number"))
        secretsOf[id] = body.secrets
        set(snapshot.copy(accounts = snapshot.accounts + a))
        return ChannelsResult.Ok(a)
    }

    override suspend fun login(accountId: String, body: LoginBody): ChannelsResult<Unit> {
        val a = snapshot.accounts.firstOrNull { it.id == accountId } ?: return ChannelsResult.Failed("no such account", 404)
        log += "login $accountId ${body.method}"
        when (body.method) {
            "qr" -> _frames.emit(ServerFrame.ChannelsLogin(accountId, "qr", qr = "2@fake-qr-$accountId"))
            "phone" -> _frames.emit(ServerFrame.ChannelsLogin(accountId, "pair_code", code = "K7Q2PD8M"))
            else -> {
                if (secretsOf[accountId].orEmpty().values.any { it == refusedSecret }) {
                    set(snapshot.copy(accounts = snapshot.accounts.map { if (it.id == accountId) it.copy(status = "error", status_detail = "The service refused that token.") else it }))
                    _frames.emit(ServerFrame.ChannelsLogin(accountId, "failed", error = "The service refused that token."))
                    return ChannelsResult.Ok(Unit)
                }
                finish(a)
                return ChannelsResult.Ok(Unit)
            }
        }
        if (scanAfterSec > 0) {
            delay(scanAfterSec * 1_000L)
            finish(a)
        }
        return ChannelsResult.Ok(Unit)
    }

    private suspend fun finish(a: ChannelAccount) {
        val address = when (a.service) {
            "whatsapp" -> "+62 8·· ··· 08"
            "whatsapp_business" -> "+90 216 ··· 08"
            "telegram" -> "@supermux_test_bot"
            "email" -> "you@example.com"
            else -> "loopback"
        }
        set(snapshot.copy(accounts = snapshot.accounts.map { if (it.id == a.id) it.copy(status = "connected", address_masked = address) else it }))
        _frames.emit(ServerFrame.ChannelsLogin(a.id, "done", address_masked = address))
    }

    companion object {
        private val WA = ChannelCaps(
            edit = ChannelWindowCap(true, 15 * 60), delete = ChannelWindowCap(true, 2 * 24 * 3600),
            react = true, reply = true, groups = true, mentions = true,
        )

        fun prototypeAgents(): List<SessionInfo> = listOf(
            SessionInfo(id = "miso", name = "Miso", workdir = "/home/you/agents/miso", agent = "claude", role = "personal_assistant", userStatus = "Home and errands"),
            SessionInfo(id = "sage", name = "Sage", workdir = "/home/you/agents/sage", agent = "claude", role = "personal_assistant", userStatus = "Code review"),
            SessionInfo(id = "nova", name = "Nova", workdir = "/home/you/agents/nova", agent = "claude", role = "personal_assistant", userStatus = "Shop support"),
        )

        /** What a broker with every connector offers (Core's ServiceInfo list). */
        fun prototypeServices(): List<ChannelServiceInfo> = listOf(
            ChannelServiceInfo("whatsapp", "linked_number", connect = "qr_or_phone"),
            ChannelServiceInfo("whatsapp_business", "business_api"),
            ChannelServiceInfo("email", "imap"),
            ChannelServiceInfo("telegram", "bot"),
        )

        /** The prototype's "set" start: five accounts, seven rooms, one stranger waiting. */
        fun prototypeSnapshot(): ChannelsSnapshot = ChannelsSnapshot(
            services = prototypeServices(),
            capabilities = mapOf("a_c1" to WA, "a_c2" to WA.copy(edit = ChannelWindowCap(), delete = ChannelWindowCap(), groups = false, reply_window_sec = 24 * 3600), "a_c6" to WA),
            accounts = listOf(
                ChannelAccount("a_c1", "whatsapp", "linked_number", "Personal", "+90 532 ··· 41", own_identity = true),
                ChannelAccount("a_c2", "whatsapp_business", "business_api", "Shop", "+90 216 ··· 08", scope = "team"),
                ChannelAccount("a_c3", "telegram", "bot", "Dev bot", "@acme_helper_bot"),
                ChannelAccount("a_c4", "email", "imap", "Mail", "you@acme.dev", own_identity = true),
                ChannelAccount("a_c6", "whatsapp", "linked_number", "Miso’s number", "+90 541 ··· 77"),
            ),
            rooms = listOf(
                ChannelRoom("r1", "ev", "a_c6", "Ev 🏠", "group", "miso", "mention", may = "ask", who = "everyone", people_count = 5),
                ChannelRoom("r2", "clinic", "a_c1", "Dr. Yılmaz Clinic", "direct", "miso", "schedule", listOf("18:00"), may = "never", who = "me"),
                ChannelRoom("r3", "shop", "a_c2", "Anyone who writes in", "anyone", "nova", "every", may = "send", who = "everyone"),
                ChannelRoom("r4", "acme-dev", "a_c3", "acme-dev", "group", "sage", "mention", may = "send", who = "everyone", people_count = 9),
                ChannelRoom("r5", "invoices", "a_c4", "Label: Invoices", "label", "miso", "schedule", listOf("09:00"), may = "never", who = "me"),
                ChannelRoom("r7", "kuzenler", "a_c1", "Kuzenler", "group", "miso", "mention", may = "ask", who = "everyone", trigger_word = "Miso,", people_count = 7),
            ),
            requests = listOf(
                ChannelRequest(
                    "q1", "a_c3", ChannelSenderRef("s_deniz", "Deniz K."), "K7Q-2PD", "hey is this the acme bot?",
                    code_expires_at = null, lands = ChannelRequestLands(agent = "sage", new_direct = true),
                ),
            ),
        )

        /** What the room picker finds on each kind of account (the prototype's FOUND). */
        fun prototypeChats(a: ChannelAccount): List<ChannelChatInfo> = when (a.service) {
            "whatsapp" -> listOf(
                ChannelChatInfo("wa:self", "Message yourself", "direct", 1, is_self = true),
                ChannelChatInfo("wa:annem", "Annem", "direct", last_text = "Yarın geliyor musun?"),
                ChannelChatInfo("wa:ev", "Ev 🏠", "group", 5, last_text = "Ekmek alan var mı?"),
                ChannelChatInfo("wa:site", "Site Yönetimi", "group", 112, last_text = "Su kesintisi 14:00–17:00"),
                ChannelChatInfo("wa:kerem", "Kerem", "direct", last_text = "ok see you there"),
                ChannelChatInfo("wa:clinic", "Dr. Yılmaz Clinic", "direct", last_text = "Your appointment is confirmed"),
                ChannelChatInfo("wa:bisiklet", "Bisiklet Grubu", "group", 23, last_text = "Pazar 07:30 Caddebostan"),
            )
            "whatsapp_business" -> listOf(ChannelChatInfo("wab:anyone", "Anyone who writes in", "anyone", last_text = "Every new customer conversation"))
            "telegram" -> listOf(
                ChannelChatInfo("tg:dm", "Direct messages to the bot", "anyone", last_text = "People who start a chat with it"),
                ChannelChatInfo("tg:acme-dev", "acme-dev", "group", 9, last_text = "deploy is red again"),
                ChannelChatInfo("tg:acme-ops", "acme-ops", "group", 4, last_text = "cert renews Friday"),
            )
            "email" -> listOf(
                ChannelChatInfo("em:inbox", "Inbox", "label", last_text = "1,204 messages"),
                ChannelChatInfo("em:invoices", "Label: Invoices", "label", last_text = "AWS invoice for November"),
                ChannelChatInfo("em:customers", "Label: Customers", "label", last_text = "Re: refund for order 1182"),
            )
            else -> listOf(ChannelChatInfo("lo:room", "Loopback room", "group", 2, last_text = "hello"))
        }

        private fun patchText(p: RoomPatch) = listOfNotNull(
            p.agent?.let { "agent=$it" }, p.looks?.let { "looks=$it" }, p.summary_at?.let { "at=${it.joinToString(",")}" },
            p.may?.let { "may=$it" }, p.who?.let { "who=$it" }, p.trigger_word?.let { "word=$it" },
            p.self_chat?.let { "self=$it" },
        ).joinToString(" ")
    }
}

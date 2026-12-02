// The approved prototype's data as a working ChannelsRepository: previews, UI tests and a demo run the real pages on
// it with no broker. It keeps the broker's rules that the pages rely on (new rooms start safe, an approved stranger
// lands where the request said, a disconnect takes its rooms) so a test that passes here means the page is right.
package dev.supermux.ui.settings.channels

import dev.supermux.proto.AccountPatch
import dev.supermux.proto.ChannelAccount
import dev.supermux.proto.ChannelCaps
import dev.supermux.proto.ChannelChatInfo
import dev.supermux.proto.ChannelRequest
import dev.supermux.proto.ChannelRequestLands
import dev.supermux.proto.ChannelRoom
import dev.supermux.proto.ChannelSenderRef
import dev.supermux.proto.ChannelWindowCap
import dev.supermux.proto.ChannelsSettingsPatch
import dev.supermux.proto.ChannelsSnapshot
import dev.supermux.proto.ConnectAttempt
import dev.supermux.proto.ConnectBody
import dev.supermux.proto.NewRoom
import dev.supermux.proto.RequestState
import dev.supermux.proto.RoomKind
import dev.supermux.proto.RoomPatch
import dev.supermux.proto.SessionInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class FakeChannelsRepository(
    snapshot: ChannelsSnapshot = prototypeSnapshot(),
    agents: List<SessionInfo> = prototypeAgents(),
    override val machineName: String? = "studio-mini",
    /** Polls of a QR attempt before the fake phone "scans" it; 0 = never (the QR stays up). */
    private val scanAfterPolls: Int = 2,
    /** What every write answers instead, when set: a refusal to show. */
    var failWith: String? = null,
) : ChannelsRepository {
    private val _load = MutableStateFlow<ChannelsLoad>(ChannelsLoad.Ready(snapshot))
    override val load: StateFlow<ChannelsLoad> = _load.asStateFlow()
    override val sessions: StateFlow<List<SessionInfo>> = MutableStateFlow(agents)

    /** Every write, in order ("patchRoom r1 looks=schedule"): what a test asserts on. */
    val log = mutableListOf<String>()

    private var seq = 100
    private val attempts = mutableMapOf<String, ConnectAttempt>()
    private val attemptBodies = mutableMapOf<String, ConnectBody>()
    private val polls = mutableMapOf<String, Int>()

    val snapshot: ChannelsSnapshot get() = (_load.value as ChannelsLoad.Ready).snapshot

    private fun set(s: ChannelsSnapshot): ChannelsResult<ChannelsSnapshot> {
        _load.value = ChannelsLoad.Ready(s)
        return ChannelsResult.Ok(s)
    }

    private inline fun write(what: String, change: (ChannelsSnapshot) -> ChannelsSnapshot): ChannelsResult<ChannelsSnapshot> {
        failWith?.let { return ChannelsResult.Failed(it, 400) }
        log += what
        return set(change(snapshot))
    }

    override val refreshEveryMs: Long? get() = null

    override suspend fun refresh() {}

    override suspend fun patchSettings(patch: ChannelsSettingsPatch) = write("patchSettings sign=${patch.sign_replies}") { s ->
        s.copy(settings = s.settings.copy(sign_replies = patch.sign_replies ?: s.settings.sign_replies))
    }

    override suspend fun patchAccount(id: String, patch: AccountPatch) = write("patchAccount $id") { s ->
        s.copy(accounts = s.accounts.map { a ->
            if (a.id != id) a else a.copy(
                label = patch.label ?: a.label,
                scope = patch.scope ?: a.scope,
                sign_replies = patch.sign_replies ?: a.sign_replies,
                status = patch.status ?: a.status,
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
        return ChannelsResult.Ok(prototypeChats(a))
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
                summary_at = if (rules.first == dev.supermux.proto.RoomLooks.Schedule) listOf("18:00") else emptyList(),
                people_count = chat?.people_count,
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
                trigger_word = when (patch.trigger_word) {
                    null -> r.trigger_word
                    "" -> null
                    else -> patch.trigger_word
                },
            )
        })
    }

    override suspend fun removeRoom(id: String) = write("removeRoom $id") { s -> s.copy(rooms = s.rooms.filter { it.id != id }) }

    override suspend fun approve(requestId: String) = write("approve $requestId") { s ->
        val q = s.requests.first { it.id == requestId }
        var rooms = s.rooms
        val lands = q.lands
        if (lands != null && lands.room_id == null && lands.agent != null) {
            rooms = rooms + ChannelRoom(
                id = "r_${seq++}", account_id = q.account_id, name = q.sender.name, kind = "direct", agent = lands.agent,
                looks = "every", may = "ask", who = "everyone",
            )
        }
        s.copy(rooms = rooms, requests = s.requests.map { if (it.id == requestId) it.copy(state = RequestState.Approved.wire) else it })
    }

    override suspend fun ignore(requestId: String) = write("ignore $requestId") { s ->
        s.copy(requests = s.requests.map { if (it.id == requestId) it.copy(state = RequestState.Ignored.wire) else it })
    }

    override suspend fun startConnect(body: ConnectBody): ChannelsResult<ConnectAttempt> {
        failWith?.let { return ChannelsResult.Failed(it, 400) }
        log += "connect ${body.service}/${body.how}/${body.method}"
        val missing = requiredFields(body).firstOrNull { body.fields[it].isNullOrBlank() }
        val id = "c_${seq++}"
        val accountId = body.account_id ?: "a_${seq++}"
        val a = when {
            missing != null -> ConnectAttempt(id, accountId, step = "failed", error = "This is needed.", field = missing)
            body.method == "qr" -> ConnectAttempt(id, accountId, step = "qr", qr = "2@fake-qr-$id", expires_at = null)
            body.method == "phone" -> ConnectAttempt(id, accountId, step = "pair_code", code = "K7Q2-PD8M")
            else -> ConnectAttempt(id, accountId, step = "working")
        }
        attempts[id] = a
        attemptBodies[id] = body
        return ChannelsResult.Ok(a)
    }

    override suspend fun connectStatus(attemptId: String): ChannelsResult<ConnectAttempt> {
        val a = attempts[attemptId] ?: return ChannelsResult.Failed("no such attempt", 404)
        val n = (polls[attemptId] ?: 0) + 1
        polls[attemptId] = n
        val done = when (a.step) {
            "working" -> true
            "qr", "pair_code" -> scanAfterPolls in 1..n
            else -> false
        }
        if (!done) return ChannelsResult.Ok(a)
        val body = attemptBodies.getValue(attemptId)
        val address = when (body.service) {
            "whatsapp" -> "+62 8·· ··· 08"
            "whatsapp_business" -> "+90 216 ··· 08"
            "telegram" -> "@supermux_test_bot"
            "email" -> body.fields["address"] ?: "you@example.com"
            else -> "loopback"
        }
        val finished = a.copy(step = "done", address_masked = address)
        attempts[attemptId] = finished
        if (snapshot.accounts.none { it.id == a.account_id }) {
            set(snapshot.copy(accounts = snapshot.accounts + ChannelAccount(
                id = a.account_id!!, service = body.service, how = body.how,
                label = body.label ?: "New", address_masked = address,
                own_identity = body.fields["own_identity"] == "true",
            )))
        }
        return ChannelsResult.Ok(finished)
    }

    override suspend fun connectByPhone(attemptId: String, phone: String): ChannelsResult<ConnectAttempt> {
        val a = attempts[attemptId] ?: return ChannelsResult.Failed("no such attempt", 404)
        log += "phone $attemptId"
        val next = a.copy(step = "pair_code", code = "K7Q2-PD8M", qr = null)
        attempts[attemptId] = next
        polls[attemptId] = 0
        return ChannelsResult.Ok(next)
    }

    override suspend fun cancelConnect(attemptId: String) {
        log += "cancel $attemptId"
        attempts.remove(attemptId)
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

        /** The prototype's "set" start: five accounts, seven rooms, one stranger waiting. */
        fun prototypeSnapshot(): ChannelsSnapshot = ChannelsSnapshot(
            accounts = listOf(
                ChannelAccount("a_c1", "whatsapp", "linked_number", "Personal", "+90 532 ··· 41", own_identity = true, caps = WA),
                ChannelAccount("a_c2", "whatsapp_business", "business_api", "Shop", "+90 216 ··· 08", scope = "team", caps = WA.copy(edit = ChannelWindowCap(), delete = ChannelWindowCap(), groups = false, reply_window_sec = 24 * 3600)),
                ChannelAccount("a_c3", "telegram", "bot", "Dev bot", "@acme_helper_bot", caps = WA.copy(delete = ChannelWindowCap(true, 48 * 3600), edit = ChannelWindowCap(true, null))),
                ChannelAccount("a_c4", "email", "imap", "Mail", "you@acme.dev", own_identity = true),
                ChannelAccount("a_c6", "whatsapp", "linked_number", "Miso’s number", "+90 541 ··· 77", caps = WA),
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

        /** The form fields a connect cannot start without. */
        fun requiredFields(body: ConnectBody): List<String> = when (body.how) {
            "bot" -> listOf("bot_token")
            "business_api" -> listOf("phone_number_id", "access_token")
            "imap" -> listOf("address", "app_password") + if (body.fields["preset"] == "gmail") emptyList() else listOf("imap_host")
            else -> emptyList()
        }

        private fun patchText(p: RoomPatch) = listOfNotNull(
            p.agent?.let { "agent=$it" }, p.looks?.let { "looks=$it" }, p.summary_at?.let { "at=${it.joinToString(",")}" },
            p.may?.let { "may=$it" }, p.who?.let { "who=$it" }, p.trigger_word?.let { "word=$it" },
        ).joinToString(" ")
    }
}

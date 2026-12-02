// Settings ▸ Channels (#182): the list of connected accounts with their rooms, one account, one room. The approved
// prototype (~/.mux/prototypes/79-channels, channels.js listPage / connPage / roomPage) on the Settings kit. The add
// flow and the room picker are ChannelsAddFlow.kt; a stranger's request is ChannelRequestCard.kt.
package dev.supermux.ui.settings.channels

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.supermux.proto.AccountHow
import dev.supermux.proto.AccountPatch
import dev.supermux.proto.AccountStatus
import dev.supermux.proto.ChannelAccount
import dev.supermux.proto.ChannelRoom
import dev.supermux.proto.ChannelScope
import dev.supermux.proto.ChannelService
import dev.supermux.proto.ChannelsSnapshot
import dev.supermux.proto.RoomKind
import dev.supermux.proto.RoomLooks
import dev.supermux.proto.RoomMay
import dev.supermux.proto.RoomPatch
import dev.supermux.proto.RoomWho
import dev.supermux.proto.SessionInfo
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.localized
import dev.supermux.ui.nav.SettingsSection
import dev.supermux.ui.session.AgentAvatar
import dev.supermux.ui.session.AvatarRig
import dev.supermux.ui.session.AvatarRigView
import dev.supermux.ui.session.rememberAgentAvatars
import dev.supermux.ui.settings.ProvideSettingsBarTitle
import dev.supermux.ui.settings.SettingsPlace
import dev.supermux.ui.settings.kit.KitGhostButton
import dev.supermux.ui.settings.kit.KitGlyphs
import dev.supermux.ui.settings.kit.KitNote
import dev.supermux.ui.settings.kit.KitOfflineNote
import dev.supermux.ui.settings.kit.KitOptions
import dev.supermux.ui.settings.kit.KitPage
import dev.supermux.ui.settings.kit.KitRow
import dev.supermux.ui.settings.kit.KitSectionHead
import dev.supermux.ui.settings.kit.KitSheet
import dev.supermux.ui.settings.kit.KitTextAction
import dev.supermux.ui.settings.kit.KitTextField
import dev.supermux.ui.settings.kit.KitToggleRow
import dev.supermux.ui.settings.kit.currentMachineName
import dev.supermux.ui.settings.kit.currentMachineOnline
import dev.supermux.ui.settings.kit.kitAnchor
import dev.supermux.ui.settings.kit.kitColors
import dev.supermux.ui.settings.kit.kitMetrics
import dev.supermux.ui.settings.localizedSettingsTitle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Settings ▸ Channels: [sub] is the Settings sub-page ([ChannelsPlace.sub]); [onOpen] moves to another one (null =
 * the list), [onBack] is the hub's Back.
 */
@Composable
fun ChannelsSettings(
    repo: ChannelsRepository,
    sub: String?,
    onOpen: (String?) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    anchor: String? = null,
    onAnchorShown: () -> Unit = {},
    /** Opens an Agent's chat at a room ("Open room" on a request someone was let into). */
    onOpenAgent: ((String) -> Unit)? = null,
) {
    // A channels_* frame (a request, a new room on another device, a login done) reads the snapshot again at once.
    LaunchedEffect(repo) {
        repo.frames.collect { if (isChannelsChange(it)) repo.refresh() }
    }
    LaunchedEffect(repo) {
        repo.refresh()
        val every = repo.refreshEveryMs ?: return@LaunchedEffect
        while (true) {
            delay(every)
            repo.refresh()
        }
    }
    val go: (ChannelsPlace) -> Unit = { onOpen(it.sub()) }
    when (val place = ChannelsPlace.of(sub) ?: ChannelsPlace.Home) {
        ChannelsPlace.Home -> ChannelsListPage(repo, go, modifier, anchor, onAnchorShown, onOpenAgent)
        is ChannelsPlace.Request -> ChannelsListPage(repo, go, modifier, anchor, onAnchorShown, onOpenAgent, openRequest = place.requestId)
        is ChannelsPlace.Account -> AccountPage(repo, place.accountId, go, onBack, modifier)
        is ChannelsPlace.Room -> RoomPage(repo, place.accountId, place.roomId, go, onBack, modifier)
        ChannelsPlace.Add -> AddFlowPage(repo, AddStart.New, go, onBack, modifier)
        is ChannelsPlace.PickMore -> AddFlowPage(repo, AddStart.MoreRooms(place.accountId), go, onBack, modifier)
        is ChannelsPlace.Relink -> AddFlowPage(repo, AddStart.Relink(place.accountId), go, onBack, modifier)
    }
}

// ── shared bits ─────────────────────────────────────────────────────────────

/** The Agents on this page's machine, their pictures, and a name for any session id (a room's Agent). */
internal class AgentDirectory(val agents: List<SessionInfo>, private val rigs: Map<String, AvatarRig>) {
    private val byId = agents.associateBy { it.id }
    fun name(id: String): String = byId[id]?.name ?: id.take(8)
    fun session(id: String): SessionInfo? = byId[id]
    fun rig(id: String): AvatarRig? = rigs[id]
}

@Composable
internal fun rememberAgentDirectory(repo: ChannelsRepository): AgentDirectory {
    val all by repo.sessions.collectAsState()
    val agents = remember(all) { all.filter { repo.onThisMachine(it.id) }.channelAgents() }
    val rigs = rememberAgentAvatars(agents, apiFor = { repo.apiFor(it) })
    return remember(agents, rigs) { AgentDirectory(agents, rigs) }
}

/** An Agent's face: its own picture where it has one, else its letter avatar; a faint disc for an unknown id. */
@Composable
internal fun AgentFace(dir: AgentDirectory, id: String?, size: Int) {
    val c = kitColors()
    val rig = id?.let { dir.rig(it) }
    val s = id?.let { dir.session(it) }
    when {
        rig != null -> AvatarRigView(rig, state = "idle", hovered = false, seed = id, size = size)
        s != null -> AgentAvatar(s.name, online = true, working = false, size = size)
        else -> Box(Modifier.size(size.dp).clip(androidx.compose.foundation.shape.CircleShape).background(c.wash))
    }
}

/** The page's state from the repository: a note while it is not ready, else [content] with the snapshot. */
@Composable
private fun WithSnapshot(repo: ChannelsRepository, content: @Composable (ChannelsSnapshot) -> Unit) {
    val load by repo.load.collectAsState()
    val scope = rememberCoroutineScope()
    when {
        !currentMachineOnline() -> KitOfflineNote()
        else -> when (val l = load) {
            ChannelsLoad.Loading -> KitNote(localized(Str.ch_loading), Modifier.testTag("channels_loading"))
            ChannelsLoad.Unsupported -> KitNote(localized(Str.ch_unavailable), Modifier.testTag("channels_unavailable"))
            is ChannelsLoad.Failed -> {
                KitNote(l.message, Modifier.testTag("channels_load_failed"))
                KitTextAction(localized(Str.ch_retry), { scope.launch { repo.refresh() } }, Modifier.padding(top = 6.dp))
            }
            is ChannelsLoad.Ready -> content(l.snapshot)
        }
    }
}

/** A write's refusal, under the page: the broker's own words. */
@Composable
internal fun ErrorLine(error: String?, modifier: Modifier = Modifier, what: dev.supermux.ui.i18n.StringKey = Str.ch_failed) {
    if (error == null) return
    Text(
        localized(what, error),
        color = kitColors().danger,
        fontSize = 12.sp,
        modifier = modifier.padding(top = 8.dp).testTag("channels_error"),
    )
}

/** Runs [op] and keeps its refusal for [ErrorLine]. */
internal class Writer(private val scope: kotlinx.coroutines.CoroutineScope) {
    var error by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)
    fun run(op: suspend () -> ChannelsResult<*>, then: () -> Unit = {}) {
        scope.launch {
            busy = true
            val r = op()
            busy = false
            error = (r as? ChannelsResult.Failed)?.message
            if (r is ChannelsResult.Ok) then()
        }
    }
}

@Composable
internal fun rememberWriter(): Writer {
    val scope = rememberCoroutineScope()
    return remember(scope) { Writer(scope) }
}

/** The scope line: a glyph and words, as the kit's own scope lines. */
@Composable
internal fun ScopeLine(text: String, glyph: (@Composable () -> Unit)) {
    val c = kitColors()
    Row(
        Modifier.padding(top = 6.dp).testTag("settings_scope"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        glyph()
        Text(text, color = c.dim, fontSize = 12.5.sp)
    }
}

@Composable
private fun AccountScope(repo: ChannelsRepository) {
    val c = kitColors()
    ScopeLine(localized(Str.ch_scope, repo.machineName ?: currentMachineName())) {
        Icon(KitGlyphs.User, contentDescription = null, tint = c.dim, modifier = Modifier.size(14.dp))
    }
}

/** "WhatsApp · Personal". */
internal fun ChannelAccount.title(): String = localized(mark().nameKey()) + " · " + label

/** The account's one line: what it is ("Your number, linked like WhatsApp Web"). */
internal fun ChannelAccount.howLine(): String = localized(
    when (howKind) {
        AccountHow.LinkedNumber -> if (own_identity) Str.ch_how_linked else Str.ch_how_spare
        AccountHow.BusinessApi -> Str.ch_how_business
        AccountHow.Bot -> Str.ch_how_bot
        AccountHow.Imap -> if (connectWay() == ConnectWay.Gmail) Str.ch_how_gmail else Str.ch_how_imap
        AccountHow.Loopback, null -> Str.ch_how_loopback
    },
)

/**
 * Why an account stopped, in words: the WhatsApp engine's codes ("temporary_ban: …") get their own sentence, any
 * other detail is the broker's own words.
 */
internal fun ChannelAccount.detailText(): String {
    val d = status_detail?.trim().orEmpty()
    val key = when {
        d.startsWith("client_outdated") -> Str.ch_detail_client_outdated
        d.startsWith("temporary_ban") -> Str.ch_detail_temporary_ban
        d.startsWith("stream_replaced") -> Str.ch_detail_stream_replaced
        d.startsWith("offline_long") -> Str.ch_detail_offline_long
        d.startsWith("engine_unavailable") -> Str.ch_detail_engine_unavailable
        d.isEmpty() -> Str.ch_logged_out_default
        else -> null
    }
    return key?.let { localized(it) } ?: d
}

internal fun ChannelAccount.statusWord(): String = localized(
    when (statusKind) {
        AccountStatus.Connected, null -> Str.ch_status_connected
        AccountStatus.Connecting -> Str.ch_status_connecting
        AccountStatus.Reconnecting -> Str.ch_status_reconnecting
        AccountStatus.LoggedOut -> Str.ch_status_logged_out
        AccountStatus.Error -> Str.ch_status_error
        AccountStatus.Disabled -> Str.ch_status_disabled
    },
)

@Composable
internal fun ChannelAccount.statusTone(): Color {
    val c = kitColors()
    return when (statusKind) {
        AccountStatus.Connected, null -> c.ok
        AccountStatus.LoggedOut, AccountStatus.Error -> c.warn
        else -> c.faint
    }
}

internal fun ChannelRoom.kindGlyph(): ImageVector = when (kindOf) {
    RoomKind.Group -> ChannelGlyphs.Group
    RoomKind.Label -> ChannelGlyphs.Tag
    RoomKind.Anyone -> ChannelGlyphs.Users
    RoomKind.Direct, null -> ChannelGlyphs.Chat
}

internal fun RoomKind?.glyph(): ImageVector = when (this) {
    RoomKind.Group -> ChannelGlyphs.Group
    RoomKind.Label -> ChannelGlyphs.Tag
    RoomKind.Anyone -> ChannelGlyphs.Users
    RoomKind.Direct, null -> ChannelGlyphs.Chat
}

internal fun RoomLooks.label(): String = localized(
    when (this) {
        RoomLooks.Every -> Str.ch_wake_every
        RoomLooks.Mention -> Str.ch_wake_mention
        RoomLooks.Schedule -> Str.ch_wake_schedule
    },
)

internal fun RoomMay.label(): String = localized(
    when (this) {
        RoomMay.Ask -> Str.ch_may_ask
        RoomMay.Send -> Str.ch_may_send
        RoomMay.Never -> Str.ch_may_never
    },
)

/** "When mentioned · Ask me first", "Summary at 18:00 · Read only". */
internal fun ChannelRoom.summaryLine(): String {
    val looks = looksOf ?: RoomLooks.Mention
    val w = if (looks == RoomLooks.Schedule) localized(Str.ch_sum_at, summary_at.joinToString(", ").ifEmpty { "—" }) else looks.label()
    return localized(Str.ch_sum_line, w, (mayOf ?: RoomMay.Ask).label())
}

// ── the list ────────────────────────────────────────────────────────────────

@Composable
private fun ChannelsListPage(
    repo: ChannelsRepository,
    go: (ChannelsPlace) -> Unit,
    modifier: Modifier,
    anchor: String?,
    onAnchorShown: () -> Unit,
    onOpenAgent: ((String) -> Unit)?,
    /** A request to open at its Agent picker (a notification's "Let them in"). */
    openRequest: String? = null,
) {
    KitPage(
        localizedSettingsTitle(SettingsPlace(SettingsSection.Channels)),
        modifier,
        scope = { AccountScope(repo) },
        lede = localized(Str.ch_lede),
        anchor = anchor,
        onAnchorShown = onAnchorShown,
        tag = "channels_settings_screen",
    ) {
        WithSnapshot(repo) { snap -> ChannelsList(repo, snap, go, onOpenAgent, openRequest) }
    }
}

@Composable
private fun ChannelsList(
    repo: ChannelsRepository,
    snap: ChannelsSnapshot,
    go: (ChannelsPlace) -> Unit,
    onOpenAgent: ((String) -> Unit)?,
    openRequest: String? = null,
) {
    val c = kitColors()
    val dir = rememberAgentDirectory(repo)
    val w = rememberWriter()
    // What the owner decided while the page was open: the request turns into one quiet line (the prototype's rq-done).
    val decided = remember { mutableStateOf(listOf<DecidedRequest>()) }
    // The request whose Agent picker is open: one that names no Agent belongs to none until the owner picks.
    var picking by remember(openRequest) { mutableStateOf(openRequest?.takeIf { id -> snap.waitingRequests().any { it.id == id } }) }
    fun letIn(q: dev.supermux.proto.ChannelRequest, agent: String?, landing: RequestLanding) {
        w.run({ repo.approve(q.id, agent) }) {
            decided.value = decided.value + DecidedRequest(q.id, q.sender.name, true, landing)
        }
    }

    Spacer(Modifier.height(0.dp))
    if (snap.accounts.isEmpty()) {
        EmptyState(onConnect = { go(ChannelsPlace.Add) })
        return
    }
    for (q in snap.waitingRequests()) {
        RequestCard(
            snap, q, dir, compact = false,
            onLetIn = { landing ->
                if (landing == RequestLanding.Nowhere) picking = q.id else letIn(q, null, landing)
            },
            onIgnore = {
                w.run({ repo.ignore(q.id) }) { decided.value = decided.value + DecidedRequest(q.id, q.sender.name, false, null) }
            },
            modifier = Modifier.padding(bottom = 12.dp),
        )
    }
    for (d in decided.value) {
        DecidedLine(d, dir, onOpenAgent, Modifier.padding(bottom = 12.dp))
    }
    snap.waitingRequests().firstOrNull { it.id == picking }?.let { q ->
        AgentPickSheet(q.sender.name, dir, onDismiss = { picking = null }) { agent ->
            picking = null
            letIn(q, agent, RequestLanding.NewDirect(agent))
        }
    }
    for (a in snap.accounts) {
        AccountCard(a, snap.roomsOf(a.id), dir, onOpen = { go(ChannelsPlace.Account(a.id)) }, onRoom = { go(ChannelsPlace.Room(a.id, it.id)) })
        Spacer(Modifier.height(12.dp))
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        KitTextAction(localized(Str.ch_connect), { go(ChannelsPlace.Add) }, Modifier.testTag("channels_connect"), leading = KitGlyphs.Plus)
        Text(localized(Str.ch_connect_hint), fontSize = 12.sp, color = c.faint)
    }
    KitSectionHead(localized(Str.ch_every_room))
    val anyAgent = dir.agents.firstOrNull()?.name ?: "Miso" // i18n-ok: an Agent's name in the example signature
    KitToggleRow(
        localized(Str.ch_sign), snap.allSign,
        onCheckedChange = { on -> w.run({ repo.setSignAll(snap, on) }) },
        modifier = Modifier.kitAnchor("channels-sign").testTag("channels_sign"),
        description = localized(Str.ch_sign_desc, anyAgent),
    )
    KitRow(
        localized(Str.ch_strangers),
        Modifier.kitAnchor("channels-strangers"),
        description = localized(Str.ch_strangers_desc),
        divider = false,
    ) {
        Text(localized(Str.ch_strangers_ask), fontSize = kitMetrics().value, color = c.dim)
    }
    ErrorLine(w.error)
}

@Composable
private fun EmptyState(onConnect: () -> Unit) {
    val c = kitColors()
    Column(
        Modifier.fillMaxWidth().dashedBorder(c.line, 10.dp).padding(horizontal = 20.dp, vertical = 34.dp).testTag("channels_empty"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(Modifier.padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (m in listOf(ServiceMark.WhatsApp, ServiceMark.Telegram, ServiceMark.Email, ServiceMark.Slack, ServiceMark.Discord)) ServiceTile(m, 30.dp)
        }
        Text(localized(Str.ch_empty_title), fontSize = 15.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold, color = c.text)
        Text(
            localized(Str.ch_empty_text), fontSize = 12.5.sp, lineHeight = 18.sp, color = c.dim, textAlign = TextAlign.Center,
            modifier = Modifier.padding(bottom = 8.dp).widthIn(max = 360.dp),
        )
        AccentButton(localized(Str.ch_connect), onConnect, Modifier.testTag("channels_empty_connect"), leading = KitGlyphs.Plus, tall = false)
    }
}

/** `.ch-conn`: the account's header (tile, title, address and what it is, Team, status, chevron) and its rooms. */
@Composable
private fun AccountCard(
    a: ChannelAccount,
    rooms: List<ChannelRoom>,
    dir: AgentDirectory,
    onOpen: () -> Unit,
    onRoom: (ChannelRoom) -> Unit,
) {
    val c = kitColors()
    val m = kitMetrics()
    BoxedList(Modifier.testTag("channels_account_${a.id}")) {
        Row(
            Modifier.fillMaxWidth().rowClick(onOpen).heightIn(min = if (m.phone) 52.dp else 0.dp)
                .padding(start = 12.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ServiceTile(a, 30.dp)
            Column(Modifier.weight(1f)) {
                Text(a.title(), fontSize = if (m.phone) 15.sp else 13.5.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    if (a.needsYou()) a.statusWord() + " · " + (a.detailText()) else a.address_masked + " · " + a.howLine(),
                    fontSize = 11.5.sp, lineHeight = 16.sp, color = if (a.needsYou()) c.warn else c.dim, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            if (a.scopeKind == ChannelScope.Team) Chip(localized(Str.ch_team), leading = ChannelGlyphs.Team)
            StatusDot(a.statusTone())
            Icon(KitGlyphs.Chevron, contentDescription = null, tint = c.faint, modifier = Modifier.size(15.dp))
        }
        if (rooms.isEmpty()) {
            Hairline()
            Text(localized(Str.ch_no_rooms_list), fontSize = 12.5.sp, color = c.faint, modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
        }
        for (r in rooms) {
            Hairline()
            RoomRow(r, dir, indent = true, onClick = { onRoom(r) })
        }
    }
}

@Composable
internal fun Hairline() {
    Box(Modifier.fillMaxWidth().height(1.dp).background(kitColors().line))
}

/** `.ch-room`: kind glyph, name and what it does, the Agent it goes to, chevron. */
@Composable
private fun RoomRow(r: ChannelRoom, dir: AgentDirectory, indent: Boolean, onClick: () -> Unit) {
    val c = kitColors()
    val m = kitMetrics()
    Row(
        Modifier.fillMaxWidth().rowClick(onClick).heightIn(min = if (m.phone) 52.dp else 0.dp)
            .padding(start = if (indent) 22.dp else 12.dp, end = 10.dp, top = 8.dp, bottom = 8.dp)
            .testTag("channels_room_${r.id}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(r.kindGlyph(), contentDescription = null, tint = c.dim, modifier = Modifier.size(18.dp))
        Column(Modifier.weight(1f)) {
            Text(r.name, fontSize = if (m.phone) 14.5.sp else 13.sp, lineHeight = 20.sp, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(r.summaryLine(), fontSize = 11.5.sp, lineHeight = 16.sp, color = c.dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        AgentPill(dir, r.agent, nameShown = !m.phone)
        Icon(KitGlyphs.Chevron, contentDescription = null, tint = c.faint, modifier = Modifier.size(15.dp))
    }
}

/** `.ch-to`: the Agent's face and name on the wash (the face alone on a phone). */
@Composable
internal fun AgentPill(dir: AgentDirectory, id: String, nameShown: Boolean, trailing: ImageVector? = null) {
    val c = kitColors()
    Row(
        Modifier.height(26.dp).clip(RoundedCornerShape(13.dp)).background(c.wash)
            .padding(start = 3.dp, end = if (nameShown || trailing != null) 8.dp else 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        AgentFace(dir, id, 20)
        if (nameShown) Text(dir.name(id), fontSize = 12.sp, color = c.text, maxLines = 1)
        if (trailing != null) Icon(trailing, contentDescription = null, tint = c.dim, modifier = Modifier.size(12.dp))
    }
}

// ── one account ─────────────────────────────────────────────────────────────

@Composable
private fun AccountPage(repo: ChannelsRepository, accountId: String, go: (ChannelsPlace) -> Unit, onBack: () -> Unit, modifier: Modifier) {
    val load by repo.load.collectAsState()
    val account = (load as? ChannelsLoad.Ready)?.snapshot?.accounts?.firstOrNull { it.id == accountId }
    account?.let { ProvideSettingsBarTitle(it.title()) }
    KitPage(
        account?.title() ?: localized(Str.ch_account),
        modifier,
        backLabel = localized(Str.ch_back_channels),
        onBack = { go(ChannelsPlace.Home) },
        tag = "channels_account_page",
    ) {
        WithSnapshot(repo) { snap ->
            val a = snap.accounts.firstOrNull { it.id == accountId }
            if (a == null) {
                // Disconnected meanwhile (here or on another device): back to the list.
                LaunchedEffect(Unit) { go(ChannelsPlace.Home) }
            } else {
                AccountBody(repo, snap, a, go)
            }
        }
    }
}

@Composable
private fun AccountBody(repo: ChannelsRepository, snap: ChannelsSnapshot, a: ChannelAccount, go: (ChannelsPlace) -> Unit) {
    val c = kitColors()
    val dir = rememberAgentDirectory(repo)
    val w = rememberWriter()
    val rooms = snap.roomsOf(a.id)

    Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        ServiceTile(a, 40.dp)
        Column {
            Text(a.address_masked, fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium, color = c.text)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(a.howLine() + " ·", fontSize = 12.sp, color = c.dim)
                StatusDot(a.statusTone(), Modifier.padding(start = 2.dp))
                Text(a.statusWord(), fontSize = 12.sp, color = c.dim, modifier = Modifier.testTag("channels_account_status"))
            }
        }
    }
    if (a.needsYou()) {
        NoteBox(
            localized(Str.ch_relink_title),
            localized(Str.ch_relink_text, a.detailText()),
            warn = true,
            modifier = Modifier.testTag("channels_relink_box"),
        )
        if (a.connectWay() != null) {
            AccentButton(localized(Str.ch_relink), { go(ChannelsPlace.Relink(a.id)) }, Modifier.padding(top = 8.dp).testTag("channels_relink"), tall = false)
        }
    }
    if (a.isOwnLinkedNumber()) NoteBox(localized(Str.ch_warn_own_title), localized(Str.ch_warn_own_text), warn = true, modifier = Modifier.testTag("channels_warn_own"))
    if (a.serviceKind == ChannelService.WhatsAppBusiness) {
        NoteBox(localized(Str.ch_info_business_title), localized(Str.ch_info_business_text), warn = false)
        SetupPanel(repo, a.id)
    }

    // The Agent's own spare number: a new person's message is a request the owner decides, like a bot's.
    if (a.howKind == AccountHow.LinkedNumber && !a.own_identity) {
        Hint(localized(Str.ch_spare_requests, a.address_masked.ifBlank { a.label }), Modifier.testTag("channels_spare_requests"))
    }
    KitSectionHead(localized(Str.ch_rooms))
    BoxedList(Modifier.padding(top = 2.dp)) {
        if (rooms.isEmpty()) {
            Text(localized(Str.ch_no_rooms), fontSize = 12.5.sp, color = c.faint, modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
        }
        rooms.forEachIndexed { i, r ->
            if (i > 0) Hairline()
            RoomRow(r, dir, indent = false, onClick = { go(ChannelsPlace.Room(a.id, r.id)) })
        }
    }
    KitTextAction(localized(Str.ch_add_room), { go(ChannelsPlace.PickMore(a.id)) }, Modifier.padding(top = 8.dp).testTag("channels_add_room"), leading = KitGlyphs.Plus)

    KitSectionHead(localized(Str.ch_account))
    NameRow(a) { name -> w.run({ repo.patchAccount(a.id, AccountPatch(label = name)) }) }
    // A linked number: whose it is decides what wakes the Agent (the owner's own → its trigger word; the Agent's own →
    // a mention of the number). Asked when linking; changeable here.
    if (a.howKind == AccountHow.LinkedNumber) {
        KitRow(
            localized(Str.ch_whose),
            Modifier.testTag("channels_whose_row"),
            description = localized(if (a.own_identity) Str.ch_whose_mine_desc else Str.ch_whose_spare_desc),
            stacked = kitMetrics().phone,
        ) {
            KitOptions(
                listOf(true, false), a.own_identity,
                onSelect = { mine -> w.run({ repo.patchAccount(a.id, AccountPatch(own_identity = mine)) }) },
                label = { localized(if (it) Str.ch_whose_mine else Str.ch_whose_spare) },
                fill = kitMetrics().phone,
                tag = { if (it) "channels_whose_mine" else "channels_whose_spare" },
            )
        }
    }
    val team = a.scopeKind == ChannelScope.Team
    KitRow(
        localized(Str.ch_shared),
        description = localized(if (team) Str.ch_shared_team_desc else Str.ch_shared_me_desc),
        stacked = kitMetrics().phone,
    ) {
        KitOptions(
            listOf(ChannelScope.Private, ChannelScope.Team), a.scopeKind,
            onSelect = { s -> w.run({ repo.patchAccount(a.id, AccountPatch(scope = s.wire)) }) },
            label = { localized(if (it == ChannelScope.Team) Str.ch_shared_team else Str.ch_shared_me) },
            fill = kitMetrics().phone,
            tag = { "channels_scope_${it.wire}" },
        )
    }
    var confirm by remember { mutableStateOf(false) }
    KitRow(localized(Str.ch_disconnect), description = localized(Str.ch_disconnect_desc), divider = false) {
        KitGhostButton(localized(Str.ch_disconnect), { confirm = true }, Modifier.testTag("channels_disconnect"), destructive = true)
    }
    if (confirm) {
        KitSheet(
            localized(Str.ch_disconnect_confirm, a.title()),
            onDismiss = { confirm = false },
            description = localized(Str.ch_disconnect_confirm_text),
            tag = "channels_disconnect_sheet",
            buttons = {
                KitGhostButton(localized(Str.ch_cancel), { confirm = false })
                KitGhostButton(
                    localized(Str.ch_disconnect),
                    {
                        confirm = false
                        w.run({ repo.disconnect(a.id) }) { go(ChannelsPlace.Home) }
                    },
                    Modifier.testTag("channels_disconnect_confirm"),
                    destructive = true,
                )
            },
        )
    }
    ErrorLine(w.error)
}

/** Name: the value, and a field to change it. */
@Composable
private fun NameRow(a: ChannelAccount, onSave: (String) -> Unit) {
    val c = kitColors()
    var editing by remember(a.id) { mutableStateOf(false) }
    var text by remember(a.id) { mutableStateOf(a.label) }
    if (!editing) {
        KitRow(localized(Str.ch_name), Modifier.testTag("channels_name_row"), description = localized(Str.ch_name_desc)) {
            Text(a.label, fontSize = kitMetrics().value, color = c.dim, maxLines = 1)
            KitTextAction(localized(Str.ch_trigger_edit), { text = a.label; editing = true }, Modifier.testTag("channels_name_edit"))
        }
    } else {
        val save = {
            val t = text.trim()
            if (t.isNotEmpty() && t != a.label) onSave(t)
            editing = false
        }
        Column(Modifier.padding(vertical = 8.dp)) {
            KitTextField(text, { text = it }, label = localized(Str.ch_name), onSubmit = save, fieldTag = "channels_name_field")
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                KitGhostButton(localized(Str.ch_save), save, Modifier.testTag("channels_name_save"))
                KitTextAction(localized(Str.ch_cancel), { editing = false })
            }
        }
    }
}

// ── one room ────────────────────────────────────────────────────────────────

@Composable
private fun RoomPage(repo: ChannelsRepository, accountId: String, roomId: String, go: (ChannelsPlace) -> Unit, onBack: () -> Unit, modifier: Modifier) {
    val load by repo.load.collectAsState()
    val snap = (load as? ChannelsLoad.Ready)?.snapshot
    val room = snap?.rooms?.firstOrNull { it.id == roomId }
    val account = snap?.accounts?.firstOrNull { it.id == accountId }
    room?.let { ProvideSettingsBarTitle(it.name) }
    KitPage(
        room?.name ?: localized(Str.ch_rooms),
        modifier,
        scope = if (room != null && account != null) {
            { RoomScope(account, room) }
        } else {
            null
        },
        backLabel = account?.title() ?: localized(Str.ch_back),
        onBack = { go(ChannelsPlace.Account(accountId)) },
        tag = "channels_room_page",
    ) {
        WithSnapshot(repo) { s ->
            val r = s.rooms.firstOrNull { it.id == roomId }
            val a = s.accounts.firstOrNull { it.id == accountId }
            if (r == null || a == null) {
                KitNote(localized(Str.ch_room_gone), Modifier.testTag("channels_room_gone"))
            } else {
                RoomBody(repo, a, r, go)
            }
        }
    }
}

@Composable
private fun RoomScope(a: ChannelAccount, r: ChannelRoom) {
    val where = when (r.kindOf) {
        RoomKind.Group -> localized(Str.ch_room_people, a.title(), r.people_count ?: 0)
        RoomKind.Label -> localized(Str.ch_room_label, a.title())
        RoomKind.Anyone -> localized(Str.ch_room_anyone, a.title())
        RoomKind.Direct, null -> localized(Str.ch_room_direct, a.title())
    }
    ScopeLine(where) { ServiceTile(a, 16.dp) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RoomBody(repo: ChannelsRepository, a: ChannelAccount, r: ChannelRoom, go: (ChannelsPlace) -> Unit) {
    val c = kitColors()
    val m = kitMetrics()
    val dir = rememberAgentDirectory(repo)
    val w = rememberWriter()
    fun patch(p: RoomPatch) = w.run({ repo.patchRoom(r.id, p) })
    val agentName = dir.name(r.agent)
    val looks = r.looksOf ?: RoomLooks.Mention
    val may = r.mayOf ?: RoomMay.Ask

    // A room made before rooms knew their self chat ("Message yourself" picked earlier): one tap marks it.
    if (!r.self_chat && r.kindOf == RoomKind.Direct && r.name == "Message yourself") { // i18n-ok: the sidecar's wire name
        Row(
            Modifier.fillMaxWidth().padding(top = 12.dp).clip(RoundedCornerShape(8.dp)).background(c.wash)
                .padding(horizontal = 12.dp, vertical = 10.dp).testTag("channels_self_mark_box"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(localized(Str.ch_self_mark_text, agentName), fontSize = 12.5.sp, lineHeight = 18.sp, color = c.dim, modifier = Modifier.weight(1f))
            KitGhostButton(localized(Str.ch_self_mark), { patch(RoomPatch(self_chat = true)) }, Modifier.testTag("channels_self_mark"))
        }
    }

    KitSectionHead(localized(Str.ch_agent))
    if (dir.agents.isEmpty()) {
        KitNote(localized(Str.ch_no_agents))
    } else {
        // Three to a row, as the prototype's grid; the Agent this room has comes first if it is not one of them.
        val shown = dir.agents
        FlowRow(
            Modifier.fillMaxWidth().padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(if (m.phone) 6.dp else 8.dp),
            verticalArrangement = Arrangement.spacedBy(if (m.phone) 6.dp else 8.dp),
            maxItemsInEachRow = 3,
        ) {
            for (s in shown) AgentCard(dir, s, on = s.id == r.agent, Modifier.weight(1f)) { if (s.id != r.agent) patch(RoomPatch(agent = s.id)) }
            // Fill the last row so the cards keep their width.
            repeat((3 - shown.size % 3) % 3) { Spacer(Modifier.weight(1f)) }
        }
    }
    Hint(localized(Str.ch_agent_hint))

    KitSectionHead(localized(Str.ch_when))
    // The account's own chat: what the owner writes there goes to the Agent, on a spare number as on his own.
    val self = r.self_chat
    val mentionText = (if (self) localized(Str.ch_self_mention, r.triggerWordOr(agentName)) else mentionHow(a, r, agentName)) + " " + localized(Str.ch_context_rest)
    BoxedList(Modifier.testTag("channels_looks")) {
        RoomLooks.entries.forEachIndexed { i, k ->
            OptionCard(
                k.label(),
                when (k) {
                    RoomLooks.Every -> if (self) localized(Str.ch_self_every_desc, agentName) else localized(Str.ch_wake_every_desc)
                    RoomLooks.Mention -> mentionText
                    RoomLooks.Schedule -> localized(Str.ch_wake_schedule_desc)
                },
                when (k) {
                    RoomLooks.Every -> ChannelGlyphs.Bolt
                    RoomLooks.Mention -> ChannelGlyphs.At
                    RoomLooks.Schedule -> ChannelGlyphs.Clock
                },
                on = looks == k,
                onClick = {
                    if (k != looks) patch(RoomPatch(looks = k.wire, summary_at = if (k == RoomLooks.Schedule && r.summary_at.isEmpty()) listOf("18:00") else null))
                },
                first = i == 0,
                modifier = Modifier.testTag("channels_looks_${k.wire}"),
            )
        }
    }
    if (looks == RoomLooks.Mention && (a.isOwnLinkedNumber() || self)) {
        TriggerWord(r.triggerWordOr(agentName)) { word -> patch(RoomPatch(trigger_word = word)) }
        if (!self) Hint(localized(Str.ch_trigger_spare_hint, agentName))
    }
    if (looks == RoomLooks.Schedule) {
        FlowRow(
            Modifier.fillMaxWidth().padding(top = 8.dp).testTag("channels_times"),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            for (t in summaryChoices(r)) {
                TimeChip(t, on = t in r.summary_at) { patch(RoomPatch(summary_at = toggleSummaryTime(r.summary_at, t))) }
            }
            Text(localized(Str.ch_times_every_day), fontSize = 12.sp, color = c.faint, modifier = Modifier.padding(start = 4.dp))
        }
    }

    KitSectionHead(localized(Str.ch_may))
    BoxedList(Modifier.testTag("channels_may")) {
        RoomMay.entries.forEachIndexed { i, k ->
            OptionCard(
                k.label(),
                localized(
                    when (k) {
                        RoomMay.Ask -> Str.ch_may_ask_desc
                        RoomMay.Send -> Str.ch_may_send_desc
                        RoomMay.Never -> Str.ch_may_never_desc
                    },
                ),
                when (k) {
                    RoomMay.Ask -> ChannelGlyphs.Hand
                    RoomMay.Send -> ChannelGlyphs.Send
                    RoomMay.Never -> ChannelGlyphs.Eye
                },
                on = may == k,
                onClick = { if (k != may) patch(RoomPatch(may = k.wire)) },
                first = i == 0,
                modifier = Modifier.testTag("channels_may_${k.wire}"),
            )
        }
    }
    if (may == RoomMay.Send && a.isOwnLinkedNumber() && !self) {
        NoteBox(localized(Str.ch_warn_as_you_title), localized(Str.ch_warn_as_you_text), warn = true, modifier = Modifier.testTag("channels_warn_as_you"))
    }

    KitSectionHead(localized(Str.ch_who_head))
    val who = r.whoOf ?: RoomWho.Everyone
    KitRow(
        localized(Str.ch_who),
        description = localized(
            when (who) {
                RoomWho.Me -> Str.ch_who_me_desc
                RoomWho.People -> Str.ch_who_people_desc
                RoomWho.Everyone -> Str.ch_who_everyone_desc
            },
        ),
        stacked = m.phone,
        divider = false,
    ) {
        KitOptions(
            listOf(RoomWho.Me, RoomWho.Everyone, RoomWho.People), who,
            onSelect = { patch(RoomPatch(who = it.wire)) },
            label = {
                localized(
                    when (it) {
                        RoomWho.Me -> Str.ch_who_me
                        RoomWho.Everyone -> Str.ch_who_everyone
                        RoomWho.People -> Str.ch_who_people
                    },
                )
            },
            fill = m.phone,
            tag = { "channels_who_${it.wire}" },
        )
    }

    Row(Modifier.padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(KitGlyphs.Lock, contentDescription = null, tint = c.faint, modifier = Modifier.padding(top = 1.dp).size(15.dp))
        Text(
            localized(Str.ch_foot, localized(if (may == RoomMay.Never) Str.ch_foot_never else Str.ch_foot_marked), agentName),
            fontSize = 12.sp, lineHeight = 18.sp, color = c.faint,
        )
    }
    var confirm by remember { mutableStateOf(false) }
    Row(Modifier.padding(top = 14.dp)) {
        KitGhostButton(localized(Str.ch_remove_room), { confirm = true }, Modifier.testTag("channels_remove_room"), destructive = true)
    }
    if (confirm) {
        KitSheet(
            localized(Str.ch_remove_room_confirm, r.name),
            onDismiss = { confirm = false },
            description = localized(Str.ch_remove_room_confirm_text, agentName),
            tag = "channels_remove_sheet",
            buttons = {
                KitGhostButton(localized(Str.ch_cancel), { confirm = false })
                KitGhostButton(
                    localized(Str.ch_remove),
                    {
                        confirm = false
                        w.run({ repo.removeRoom(r.id) }) { go(ChannelsPlace.Account(a.id)) }
                    },
                    Modifier.testTag("channels_remove_confirm"),
                    destructive = true,
                )
            },
        )
    }
    ErrorLine(w.error)
}

/** What "when mentioned" means here, in the service's own terms. */
internal fun mentionHow(a: ChannelAccount, r: ChannelRoom, agentName: String): String = when {
    a.isOwnLinkedNumber() -> localized(Str.ch_mention_own, agentName, r.triggerWordOr(agentName))
    a.serviceKind == ChannelService.WhatsApp || a.serviceKind == ChannelService.WhatsAppBusiness -> localized(Str.ch_mention_whatsapp, a.label, agentName)
    a.serviceKind == ChannelService.Telegram -> localized(Str.ch_mention_telegram, a.address_masked)
    a.serviceKind == ChannelService.Email -> localized(Str.ch_mention_email, agentName.lowercase())
    else -> localized(Str.ch_mention_other)
}

/** `.ch-ag`: an Agent to give the room to — face, name, what it does; the chosen one outlined in the accent. */
@Composable
private fun AgentCard(dir: AgentDirectory, s: SessionInfo, on: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val c = kitColors()
    val shape = RoundedCornerShape(8.dp)
    Column(
        modifier.clip(shape).background(if (on) c.flash else Color.Transparent).border(1.dp, if (on) c.accent else c.line, shape)
            .rowClick(onClick, Role.RadioButton, on)
            .padding(start = 6.dp, end = 6.dp, top = 12.dp, bottom = 10.dp)
            .testTag("channels_agent_${s.id}"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        AgentFace(dir, s.id, 30)
        Text(s.name, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
        s.userStatus?.takeIf { it.isNotBlank() }?.let {
            Text(it, fontSize = 11.5.sp, color = c.dim, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
        }
    }
}

/** `.ch-word`: the trigger word on the wash, with Change. */
@Composable
private fun TriggerWord(word: String, onSave: (String) -> Unit) {
    val c = kitColors()
    var editing by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf(word) }
    if (editing) {
        val save = {
            onSave(text.trim())
            editing = false
        }
        Column(Modifier.padding(top = 8.dp)) {
            KitTextField(text, { text = it }, label = localized(Str.ch_trigger), mono = true, onSubmit = save, fieldTag = "channels_trigger_field")
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                KitGhostButton(localized(Str.ch_save), save, Modifier.testTag("channels_trigger_save"))
                KitTextAction(localized(Str.ch_cancel), { editing = false })
            }
        }
        return
    }
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp).clip(RoundedCornerShape(8.dp)).background(c.wash)
            .padding(horizontal = 10.dp, vertical = 8.dp).testTag("channels_trigger"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(ChannelGlyphs.At, contentDescription = null, tint = c.dim, modifier = Modifier.size(15.dp))
        Text(localized(Str.ch_trigger), fontSize = 12.5.sp, color = c.dim)
        Text(word, fontSize = 12.5.sp, color = c.text, fontFamily = FontFamily.Monospace)
        Box(Modifier.weight(1f))
        if (!kitMetrics().phone) Text(localized(Str.ch_trigger_where), fontSize = 11.5.sp, color = c.dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
        KitTextAction(localized(Str.ch_trigger_edit), { text = word; editing = true }, Modifier.testTag("channels_trigger_edit"))
    }
}

/** `.ch-times span`: one summary time, outlined in the accent when on. */
@Composable
private fun TimeChip(time: String, on: Boolean, onClick: () -> Unit) {
    val c = kitColors()
    val shape = RoundedCornerShape(6.dp)
    Box(
        Modifier.height(if (kitMetrics().phone) 32.dp else 26.dp).clip(shape).background(if (on) c.flash else Color.Transparent)
            .border(1.dp, if (on) c.accent else c.line, shape)
            .rowClick(onClick, Role.Checkbox, on)
            .padding(horizontal = 10.dp)
            .testTag("channels_time_$time"),
        contentAlignment = Alignment.Center,
    ) {
        Text(time, fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = if (on) c.text else c.dim)
    }
}

/** A 1 dp dashed outline with rounded corners (`border: 1px dashed`), for the empty state. */
internal fun Modifier.dashedBorder(color: Color, corner: Dp): Modifier = drawBehind {
    val half = 0.5.dp.toPx()
    drawRoundRect(
        color,
        topLeft = Offset(half, half),
        size = Size(size.width - 2 * half, size.height - 2 * half),
        cornerRadius = CornerRadius(corner.toPx()),
        style = Stroke(width = 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx()))),
    )
}

/** "Let them in" on a request that names no Agent: the owner picks who answers them, then they are let in. */
@Composable
private fun AgentPickSheet(who: String, dir: AgentDirectory, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    val c = kitColors()
    KitSheet(
        localized(Str.ch_req_pick_title, who),
        onDismiss = onDismiss,
        description = localized(Str.ch_req_pick_text),
        tag = "channels_request_pick_sheet",
        buttons = { KitGhostButton(localized(Str.ch_cancel), onDismiss) },
    ) {
        if (dir.agents.isEmpty()) {
            KitNote(localized(Str.ch_no_agents))
            return@KitSheet
        }
        BoxedList(Modifier.padding(top = 12.dp)) {
            dir.agents.forEachIndexed { i, s ->
                if (i > 0) Hairline()
                Row(
                    Modifier.fillMaxWidth().rowClick({ onPick(s.id) }).padding(horizontal = 12.dp, vertical = 9.dp)
                        .testTag("channels_request_pick_${s.id}"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    AgentFace(dir, s.id, 24)
                    Column(Modifier.weight(1f)) {
                        Text(s.name, fontSize = 13.5.sp, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        s.userStatus?.takeIf { it.isNotBlank() }?.let { Text(it, fontSize = 11.5.sp, color = c.dim, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    }
                }
            }
        }
    }
}

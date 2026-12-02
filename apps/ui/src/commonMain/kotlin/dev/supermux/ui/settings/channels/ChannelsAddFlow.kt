// Settings ▸ Channels ▸ Connect an account (#182): Service · How · Connect · Rooms, the prototype's addPage. The
// shell is shared; each way plugs its own connect step in (WhatsApp's QR or phone-number code, the Business API's
// IDs, a Telegram bot token, a mailbox's app password), all driven by the broker's connect attempt: the app shows
// what the attempt says (a QR, a code, done, failed) and never holds a secret past the request that sends it.
package dev.supermux.ui.settings.channels

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.supermux.proto.AccountPatch
import dev.supermux.proto.ChannelChatInfo
import dev.supermux.proto.ChannelsSnapshot
import dev.supermux.proto.ConnectAttempt
import dev.supermux.proto.AccountStatus
import dev.supermux.proto.CreateAccountBody
import dev.supermux.proto.LoginBody
import dev.supermux.proto.ServerFrame
import dev.supermux.proto.ConnectStepKind
import dev.supermux.proto.NewRoom
import dev.supermux.ui.i18n.Plurals
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.StringKey
import dev.supermux.ui.i18n.localized
import dev.supermux.ui.i18n.localizedPlural
import dev.supermux.ui.settings.ProvideSettingsBarTitle
import dev.supermux.ui.settings.kit.KitCheckbox
import dev.supermux.ui.settings.kit.KitGhostButton
import dev.supermux.ui.settings.kit.KitGlyphs
import dev.supermux.ui.settings.kit.KitNote
import dev.supermux.ui.settings.kit.KitOptions
import dev.supermux.ui.settings.kit.KitPage
import dev.supermux.ui.settings.kit.KitTextAction
import dev.supermux.ui.settings.kit.KitTextField
import dev.supermux.ui.settings.kit.currentMachineName
import dev.supermux.ui.settings.kit.kitColors
import dev.supermux.ui.settings.kit.kitMetrics
import dev.supermux.ui.widgets.DropdownMenu
import dev.supermux.ui.widgets.DropdownMenuItem
import dev.supermux.ui.widgets.qrBitmap
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How the flow was opened: a new account, more rooms for one, or linking one again after it was logged out. */
sealed interface AddStart {
    data object New : AddStart
    data class MoreRooms(val accountId: String) : AddStart
    data class Relink(val accountId: String) : AddStart
}

/** How often an open room picker reads the account's chats again. */
private const val PICKER_REFRESH_MS = 10_000L

private fun ServerFrame.ChannelsLogin.stepOf(): ConnectStepKind? = ConnectStepKind.of(step)

/** The flow's state, kept while the page is up (a recreation starts it again: a QR is short-lived anyway). */
private class AddState(start: AddStart, snap: ChannelsSnapshot?) {
    val existing: String? = when (start) {
        AddStart.New -> null
        is AddStart.MoreRooms -> start.accountId
        is AddStart.Relink -> start.accountId
    }
    private val account = existing?.let { id -> snap?.accounts?.firstOrNull { it.id == id } }
    var step by mutableStateOf(
        when (start) {
            AddStart.New -> AddStep.Service
            is AddStart.MoreRooms -> AddStep.Rooms
            is AddStart.Relink -> AddStep.Connect
        },
    )
    var mark by mutableStateOf(account?.mark())
    var way by mutableStateOf(account?.connectWay())
    val form = mutableStateMapOf<String, String>()
    var ownNumber by mutableStateOf(account?.own_identity ?: true)
    var attempt by mutableStateOf<ConnectAttempt?>(null)
    var usePhone by mutableStateOf(false)
    var phone by mutableStateOf("")
    var error by mutableStateOf<String?>(null)
    var accountId by mutableStateOf(existing)
    var connectedAs by mutableStateOf(account?.address_masked ?: "")
    /** chat_ref → the Agent it goes to. */
    val picked = mutableStateMapOf<String, String>()
    var chats by mutableStateOf<List<ChannelChatInfo>?>(null)
    var query by mutableStateOf("")
    var busy by mutableStateOf(false)
    /** The account this flow made and has not linked yet: Back, a retry or leaving deletes it again. */
    var created by mutableStateOf(false)

    val done: Boolean get() = attempt?.stepOf == ConnectStepKind.Done
}

@Composable
internal fun AddFlowPage(repo: ChannelsRepository, start: AddStart, go: (ChannelsPlace) -> Unit, onBack: () -> Unit, modifier: Modifier) {
    val load by repo.load.collectAsState()
    val snap = (load as? ChannelsLoad.Ready)?.snapshot
    val st = remember(start) { AddState(start, snap) }
    val scope = rememberCoroutineScope()
    val existingAccount = st.existing?.let { id -> snap?.accounts?.firstOrNull { it.id == id } }

    // An account this flow made but never linked (the page closed half way) is deleted, so it does not linger.
    DisposableEffect(st) {
        onDispose {
            val id = st.accountId
            if (st.created && !st.done && id != null) kotlinx.coroutines.MainScope().launch { repo.disconnect(id) }
        }
    }
    val leave: () -> Unit = {
        when (start) {
            AddStart.New -> go(ChannelsPlace.Home)
            is AddStart.MoreRooms -> go(ChannelsPlace.Account(start.accountId))
            is AddStart.Relink -> go(ChannelsPlace.Account(start.accountId))
        }
    }
    val title = localized(if (start is AddStart.MoreRooms) Str.ch_add_room else Str.ch_add_title)
    ProvideSettingsBarTitle(title)
    KitPage(
        title,
        modifier,
        backLabel = existingAccount?.title() ?: localized(Str.ch_back_channels),
        onBack = leave,
        tag = "channels_add_page",
    ) {
        if (start is AddStart.New) StepsBar(st.step)
        when (st.step) {
            AddStep.Service -> ServiceStep(snap) { m ->
                st.mark = m
                val ways = ConnectWay.of(m)
                st.way = ways.singleOrNull()
                st.step = AddStep.How
            }
            AddStep.How -> HowStep(st, snap, onBack = { st.step = AddStep.Service; st.way = null }, onNext = { st.step = AddStep.Connect })
            AddStep.Connect -> ConnectStep(
                repo, st,
                onBack = if (start is AddStart.New) ({ cancelAttempt(scope, repo, st); st.step = AddStep.How }) else null,
                onNext = {
                    scope.launch {
                        val id = st.accountId ?: return@launch
                        if (st.way == ConnectWay.WhatsAppLinked) repo.patchAccount(id, AccountPatch(own_identity = st.ownNumber))
                        if (start is AddStart.Relink) leave() else st.step = AddStep.Rooms
                    }
                },
            )
            AddStep.Rooms -> RoomsStep(
                repo, st, snap,
                onBack = if (start is AddStart.New) ({ st.step = AddStep.Connect }) else null,
                onFinish = { rooms ->
                    val id = st.accountId ?: return@RoomsStep
                    if (rooms.isEmpty()) {
                        leave()
                    } else {
                        scope.launch {
                            st.busy = true
                            when (val r = repo.addRooms(id, rooms)) {
                                is ChannelsResult.Ok -> if (start is AddStart.New) go(ChannelsPlace.Home) else leave()
                                is ChannelsResult.Failed -> st.error = r.message
                            }
                            st.busy = false
                        }
                    }
                },
            )
        }
        ErrorLine(st.error, what = if (st.step == AddStep.Connect) Str.ch_connect_failed else Str.ch_failed)
    }
}

/** Back or a retry: forget the login, and delete the account this flow made if it never linked. */
private fun cancelAttempt(scope: kotlinx.coroutines.CoroutineScope, repo: ChannelsRepository, st: AddState) {
    if (st.done) return
    st.attempt = null
    val id = st.accountId
    if (st.created && id != null) {
        st.created = false
        st.accountId = st.existing
        scope.launch { repo.disconnect(id) }
    }
}

// ── 1 · Service ────────────────────────────────────────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ServiceStep(snap: ChannelsSnapshot?, onPick: (ServiceMark) -> Unit) {
    val c = kitColors()
    val m = kitMetrics()
    val perRow = if (m.phone) 2 else 3
    FlowRow(
        Modifier.fillMaxWidth().testTag("channels_add_grid"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        maxItemsInEachRow = perRow,
    ) {
        for (mark in ADD_GRID + listOfNotNull(ServiceMark.Loopback.takeIf { snap.offers(ConnectWay.Loopback) })) {
            val later = !mark.connectable(snap)
            val n = snap?.countOf(mark) ?: 0
            val shape = RoundedCornerShape(8.dp)
            Column(
                Modifier.weight(1f).clip(shape).border(1.dp, c.line, shape).alpha(if (later) 0.45f else 1f)
                    .rowClick(if (later) null else ({ onPick(mark) }))
                    .padding(14.dp)
                    .testTag("channels_svc_${mark.name.lowercase()}"),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                ServiceTile(mark, 34.dp)
                Text(localized(mark.nameKey()), fontSize = 13.5.sp, fontWeight = FontWeight.Medium, color = c.text, modifier = Modifier.padding(top = 6.dp))
                Text(
                    when {
                        later -> localized(Str.ch_later)
                        n > 0 -> localized(Str.ch_n_connected, n)
                        else -> localized(Str.ch_not_connected)
                    },
                    fontSize = 11.5.sp, color = c.dim,
                )
            }
        }
    }
}

// ── 2 · How ────────────────────────────────────────────────────────────────

private class WayText(val title: StringKey, val text: StringKey, val tag: StringKey?, val risk: StringKey?)

private fun ConnectWay.text(): WayText = when (this) {
    ConnectWay.WhatsAppLinked -> WayText(Str.ch_how_linked_t, Str.ch_how_linked_s, Str.ch_how_linked_tag, Str.ch_how_linked_risk)
    ConnectWay.WhatsAppBusiness -> WayText(Str.ch_how_business_t, Str.ch_how_business_s, Str.ch_how_business_tag, Str.ch_how_business_risk)
    ConnectWay.TelegramBot -> WayText(Str.ch_how_bot_t, Str.ch_how_bot_s, Str.ch_how_bot_tag, Str.ch_how_bot_risk)
    ConnectWay.TelegramBusiness -> WayText(Str.ch_how_tgbiz_t, Str.ch_how_tgbiz_s, Str.ch_later, Str.ch_how_tgbiz_risk)
    ConnectWay.Gmail -> WayText(Str.ch_how_gmail_t, Str.ch_how_gmail_s, Str.ch_how_gmail_tag, Str.ch_how_gmail_risk)
    ConnectWay.Imap -> WayText(Str.ch_how_imap_t, Str.ch_how_imap_s, Str.ch_how_imap_tag, null)
    ConnectWay.Loopback -> WayText(Str.ch_svc_loopback, Str.ch_how_loopback, null, null)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HowStep(st: AddState, snap: ChannelsSnapshot?, onBack: () -> Unit, onNext: () -> Unit) {
    val c = kitColors()
    val m = kitMetrics()
    val mark = st.mark ?: return
    Text(localized(Str.ch_how_q, localized(mark.nameKey())), fontSize = 12.5.sp, lineHeight = 19.sp, color = c.dim)
    Spacer(Modifier.height(14.dp))
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (way in ConnectWay.of(mark)) {
            val t = way.text()
            val on = st.way == way
            val offered = snap.offers(way)
            val shape = RoundedCornerShape(8.dp)
            Row(
                Modifier.fillMaxWidth().clip(shape).background(if (on) c.flash else Color.Transparent)
                    .border(1.dp, if (on) c.accent else c.line, shape)
                    .alpha(if (offered) 1f else 0.55f)
                    .rowClick(if (offered) ({ st.way = way }) else null, Role.RadioButton, on)
                    .padding(horizontal = 14.dp, vertical = 13.dp)
                    .testTag("channels_how_${way.name.lowercase()}"),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                RadioMark(on)
                Column(Modifier.weight(1f)) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                        Text(localized(t.title), fontSize = if (m.phone) 14.5.sp else 13.5.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium, color = c.text)
                        (if (!offered && !way.later) localized(Str.ch_later) else t.tag?.let { localized(it) })?.let { Chip(it) }
                    }
                    Text(localized(t.text), fontSize = if (m.phone) 12.5.sp else 12.sp, lineHeight = 17.5.sp, color = c.dim, modifier = Modifier.padding(top = 2.dp))
                    snap.whyNot(way)?.let { Text(it, fontSize = 12.sp, lineHeight = 17.5.sp, color = c.faint, modifier = Modifier.padding(top = 2.dp)) }
                    t.risk?.let {
                        Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(ChannelGlyphs.Warn, contentDescription = null, tint = c.warn, modifier = Modifier.padding(top = 2.dp).size(14.dp))
                            Text(localized(it), fontSize = 12.sp, lineHeight = 17.5.sp, color = c.warn)
                        }
                    }
                }
            }
        }
    }
    StepNav(onBack) {
        AccentButton(localized(Str.ch_continue), onNext, Modifier.testTag("channels_add_continue"), enabled = st.way?.let { snap.offers(it) } == true)
    }
}

// ── 3 · Connect ────────────────────────────────────────────────────────────

@Composable
private fun ConnectStep(repo: ChannelsRepository, st: AddState, onBack: (() -> Unit)?, onNext: () -> Unit) {
    val way = st.way ?: return
    val scope = rememberCoroutineScope()

    fun failed(message: String?, field: String? = null) {
        st.attempt = ConnectAttempt(st.accountId ?: "local", st.accountId, ConnectStepKind.Failed.wire, error = message, field = field)
        st.error = if (field == null) message else null
    }

    // The login's progress: the broker's channels_login frames for this account (a QR, a code, done, failed).
    LaunchedEffect(repo) {
        repo.frames.collect { f ->
            if (f is ServerFrame.ChannelsLogin && f.account == st.accountId) {
                st.attempt = ConnectAttempt(f.account, f.account, f.step, f.qr, f.code, f.expires_at, f.address_masked, f.error)
                when (f.stepOf()) {
                    ConnectStepKind.Done -> {
                        st.connectedAs = f.address_masked ?: st.connectedAs
                        st.error = null
                    }
                    ConnectStepKind.Failed -> st.error = f.error
                    else -> st.error = null
                }
            }
        }
    }
    // And the account itself, in case a frame was missed: connected is done, an error is a failure.
    val load by repo.load.collectAsState()
    val account = st.accountId?.let { id -> (load as? ChannelsLoad.Ready)?.snapshot?.accounts?.firstOrNull { it.id == id } }
    LaunchedEffect(account?.status, st.attempt?.step) {
        val a = account ?: return@LaunchedEffect
        val waiting = st.attempt?.stepOf.let { it == ConnectStepKind.Working || it == ConnectStepKind.Qr || it == ConnectStepKind.PairCode }
        if (!waiting) return@LaunchedEffect
        when (a.statusKind) {
            AccountStatus.Connected -> {
                st.attempt = ConnectAttempt(a.id, a.id, ConnectStepKind.Done.wire, address_masked = a.address_masked)
                st.connectedAs = a.address_masked
                st.error = null
            }
            AccountStatus.Error, AccountStatus.LoggedOut -> if (st.attempt?.stepOf == ConnectStepKind.Working) failed(a.detailText())
            else -> Unit
        }
    }

    /** The account to log in: the one being re-linked, the one this flow already made, or a new one. */
    suspend fun ensureAccount(): String? {
        st.accountId?.let { return it }
        val (secrets, config) = connectFields(way, st.form).entries.partition { it.key in SECRET_FIELDS }
        val snap = (repo.load.value as? ChannelsLoad.Ready)?.snapshot
        val same = snap?.accounts?.count { it.connectWay() == way } ?: 0
        val body = CreateAccountBody(
            service = way.service!!.wire,
            how = way.how!!.wire,
            label = defaultAccountLabel(way, st.ownNumber, same),
            own_identity = if (way == ConnectWay.WhatsAppLinked) st.ownNumber else null,
            config = config.associate { it.key to it.value },
            secrets = secrets.associate { it.key to it.value },
        )
        return when (val r = repo.createAccount(body)) {
            is ChannelsResult.Ok -> {
                st.accountId = r.value.id
                st.created = true
                r.value.id
            }
            is ChannelsResult.Failed -> {
                failed(r.message)
                null
            }
        }
    }

    fun startLogin(method: String, phone: String? = null) {
        scope.launch {
            st.attempt = ConnectAttempt(st.accountId ?: "local", st.accountId, ConnectStepKind.Working.wire)
            st.error = null
            // A token or a password that failed is replaced on the account this flow made, or on the one re-linked.
            val reuse = st.accountId
            if (reuse != null && method == "secrets") {
                val secrets = connectFields(way, st.form).filterKeys { it in SECRET_FIELDS }
                if (secrets.isNotEmpty()) {
                    val p = repo.patchAccount(reuse, AccountPatch(secrets = secrets))
                    if (p is ChannelsResult.Failed) return@launch failed(p.message)
                }
            }
            val id = ensureAccount() ?: return@launch
            st.attempt = ConnectAttempt(id, id, ConnectStepKind.Working.wire)
            val r = repo.login(id, LoginBody(method, phone))
            if (r is ChannelsResult.Failed) failed(r.message)
        }
    }

    when (way) {
        ConnectWay.WhatsAppLinked -> {
            // The QR is asked for as soon as the step shows; a failed or expired one is asked for again.
            LaunchedEffect(st.attempt == null) {
                if (st.attempt == null && !st.usePhone) startLogin("qr")
            }
            LinkedNumberStep(st, repo.machineName ?: currentMachineName(), onPhone = { phone -> startLogin("phone", phone) }, onRetry = {
                st.attempt = null
                st.error = null
            })
        }
        else -> {
            SecretsStep(way, st)
            // Business: once connected, what to paste into Meta so its messages reach this account.
            val id = st.accountId
            if (st.done && id != null) SetupPanel(repo, id)
        }
    }

    StepNav(onBack) {
        if (way == ConnectWay.WhatsAppLinked) {
            AccentButton(localized(Str.ch_continue), onNext, Modifier.testTag("channels_add_continue"), enabled = st.done)
        } else {
            val checking = st.attempt?.stepOf == ConnectStepKind.Working
            if (st.done) {
                AccentButton(localized(Str.ch_continue), onNext, Modifier.testTag("channels_add_continue"))
            } else {
                AccentButton(
                    localized(if (checking) Str.ch_checking else Str.ch_continue),
                    {
                        val missing = requiredOf(way).filter { st.form[it].isNullOrBlank() }
                        if (missing.isEmpty()) startLogin("secrets") else failed(localized(Str.ch_required), missing.first())
                    },
                    Modifier.testTag("channels_add_continue"),
                    enabled = !checking,
                )
            }
        }
    }
}

/** WhatsApp by QR (or by a phone-number code): the code, the three steps, whose number it is, the ban warning. */
@Composable
private fun LinkedNumberStep(st: AddState, machine: String, onPhone: (String) -> Unit, onRetry: () -> Unit) {
    val c = kitColors()
    val m = kitMetrics()
    val a = st.attempt
    val linked = st.done
    val content: @Composable () -> Unit = {
        Column(Modifier.then(if (m.phone) Modifier.fillMaxWidth() else Modifier)) {
            Text(
                localized(
                    when {
                        linked -> Str.ch_qr_linked
                        a?.stepOf == ConnectStepKind.PairCode -> Str.ch_phone_code_title
                        else -> Str.ch_qr_scan
                    },
                ),
                fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold, color = c.text,
            )
            val steps = if (st.usePhone) listOf(Str.ch_qr_step1, Str.ch_phone_step2, Str.ch_phone_step3) else listOf(Str.ch_qr_step1, Str.ch_qr_step2, Str.ch_qr_step3)
            Column(Modifier.padding(top = 8.dp, bottom = 8.dp)) {
                steps.forEachIndexed { i, k ->
                    Text("${i + 1}. " + localized(k), fontSize = 12.5.sp, lineHeight = 20.sp, color = c.dim)
                }
            }
            Text(localized(Str.ch_qr_shows_as, machine), fontSize = 12.sp, lineHeight = 17.sp, color = c.faint, modifier = Modifier.padding(bottom = 8.dp))
            if (a?.stepOf == ConnectStepKind.Failed) {
                KitTextAction(localized(Str.ch_retry), onRetry, Modifier.padding(bottom = 4.dp).testTag("channels_qr_retry"))
            }
            if (!linked) {
                KitTextAction(
                    localized(if (st.usePhone) Str.ch_qr_use_qr else Str.ch_qr_use_code),
                    {
                        st.usePhone = !st.usePhone
                        if (!st.usePhone) onRetry()
                    },
                    Modifier.testTag("channels_qr_switch"),
                )
            }
        }
    }
    val code: @Composable () -> Unit = {
        val shape = RoundedCornerShape(10.dp)
        Box(
            Modifier.size(168.dp).clip(shape).background(if (linked) c.flash else Color.White).padding(10.dp).testTag("channels_qr_code"),
            contentAlignment = Alignment.Center,
        ) {
            when {
                linked -> Icon(KitGlyphs.Check, contentDescription = localized(Str.ch_qr_linked), tint = c.accent, modifier = Modifier.size(56.dp))
                a?.stepOf == ConnectStepKind.Qr && a.qr != null -> {
                    val bmp = remember(a.qr) { qrBitmap(a.qr!!, sizePx = 512, margin = 0) }
                    Image(bmp, contentDescription = localized(Str.ch_qr_scan), filterQuality = FilterQuality.None, modifier = Modifier.fillMaxSize())
                }
                a?.stepOf == ConnectStepKind.PairCode && a.code != null -> Text(
                    a.code!!, fontSize = 22.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, color = Color(0xFF111111),
                    modifier = Modifier.semantics { contentDescription = a.code!!.toList().joinToString(" ") }.testTag("channels_pair_code"),
                )
                else -> Text(localized(Str.ch_qr_waiting), fontSize = 12.sp, color = Color(0xFF555555))
            }
        }
    }
    if (st.usePhone && !linked && a?.stepOf != ConnectStepKind.PairCode) {
        Column(Modifier.padding(top = 6.dp, bottom = 4.dp)) {
            KitTextField(
                st.phone, { st.phone = it },
                label = localized(Str.ch_phone_label),
                placeholder = "+62 812 3456 7890", // i18n-ok: a phone number's shape
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                onSubmit = { if (st.phone.isNotBlank()) onPhone(st.phone.trim()) },
                fieldTag = "channels_phone_field",
            )
            Row(Modifier.padding(top = 8.dp)) {
                KitGhostButton(localized(Str.ch_phone_get), { onPhone(st.phone.trim()) }, Modifier.testTag("channels_phone_get"), enabled = st.phone.count { it.isDigit() } >= 7)
            }
            Spacer(Modifier.height(10.dp))
            content()
        }
    } else if (m.phone) {
        Column(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 4.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
            code()
            content()
        }
    } else {
        Row(Modifier.padding(top = 6.dp, bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            code()
            content()
        }
    }
    // Whose number: it decides what a mention means (the owner's own number: a trigger word wakes the Agent).
    Column(Modifier.padding(top = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(localized(Str.ch_whose), fontSize = m.label, color = c.text, modifier = Modifier.weight(1f))
            KitOptions(
                listOf(true, false), st.ownNumber, onSelect = { st.ownNumber = it },
                label = { localized(if (it) Str.ch_whose_mine else Str.ch_whose_spare) },
                tag = { if (it) "channels_whose_mine" else "channels_whose_spare" },
            )
        }
        Text(localized(if (st.ownNumber) Str.ch_whose_mine_desc else Str.ch_whose_spare_desc), fontSize = m.desc, color = c.dim, modifier = Modifier.padding(top = 2.dp))
    }
    NoteBox(localized(Str.ch_warn_main_title), localized(Str.ch_warn_main_text), warn = true, modifier = Modifier.testTag("channels_warn_main"))
}

/** A token or an app password: the way's form, its hint and, for Business, why it is the safe way. */
@Composable
private fun SecretsStep(way: ConnectWay, st: AddState) {
    val failedField = st.attempt?.takeIf { it.stepOf == ConnectStepKind.Failed }?.field
    val failedText = st.attempt?.error
    @Composable
    fun field(key: String, label: StringKey, secret: Boolean = false, mono: Boolean = false, placeholder: String? = null, keyboard: KeyboardType = KeyboardType.Text) {
        KitTextField(
            st.form[key] ?: "",
            {
                st.form[key] = it
                if (failedField == key) st.attempt = null
            },
            label = localized(label),
            placeholder = placeholder,
            secret = secret,
            mono = mono,
            error = if (failedField == key) failedText else null,
            keyboardOptions = KeyboardOptions(keyboardType = keyboard),
            fieldTag = "channels_field_$key",
        )
    }
    if (st.done) {
        Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(KitGlyphs.Check, contentDescription = null, tint = kitColors().ok, modifier = Modifier.size(16.dp))
            Text(st.connectedAs, fontSize = 13.5.sp, color = kitColors().text, modifier = Modifier.testTag("channels_connected_as"))
        }
        return
    }
    Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        when (way) {
            ConnectWay.WhatsAppBusiness -> {
                field(ConnectField.PHONE_NUMBER_ID, Str.ch_biz_phone_id, mono = true, keyboard = KeyboardType.Number)
                field(ConnectField.ACCESS_TOKEN, Str.ch_biz_token, secret = true, mono = true)
                field(ConnectField.WABA_ID, Str.ch_biz_waba, mono = true, keyboard = KeyboardType.Number)
                field(ConnectField.APP_SECRET, Str.ch_biz_app_secret, secret = true, mono = true)
            }
            ConnectWay.TelegramBot -> field(ConnectField.BOT_TOKEN, Str.ch_bot_token, secret = true, mono = true, placeholder = "7712…:AAH9-xQ…") // i18n-ok: a token's shape
            ConnectWay.Gmail -> {
                field(ConnectField.ADDRESS, Str.ch_mail_gmail, placeholder = "you@gmail.com", keyboard = KeyboardType.Email) // i18n-ok: an address's shape
                field(ConnectField.APP_PASSWORD, Str.ch_mail_password, secret = true, mono = true, placeholder = "•••• •••• •••• ••••") // i18n-ok: an app password's shape
            }
            ConnectWay.Imap -> {
                field(ConnectField.IMAP_HOST, Str.ch_mail_server, mono = true, placeholder = "imap.fastmail.com", keyboard = KeyboardType.Uri) // i18n-ok: a host's shape
                field(ConnectField.ADDRESS, Str.ch_mail_address, placeholder = "you@acme.dev", keyboard = KeyboardType.Email) // i18n-ok: an address's shape
                field(ConnectField.APP_PASSWORD, Str.ch_mail_password, secret = true, mono = true)
                field(ConnectField.SMTP_HOST, Str.ch_mail_smtp, mono = true, placeholder = localized(Str.ch_mail_smtp_ph), keyboard = KeyboardType.Uri)
            }
            else -> Unit
        }
    }
    when (way) {
        ConnectWay.WhatsAppBusiness -> {
            Hint(localized(Str.ch_biz_hint))
            NoteBox(localized(Str.ch_biz_safe_title), localized(Str.ch_biz_safe_text), warn = false)
        }
        ConnectWay.TelegramBot -> Hint(localized(Str.ch_bot_hint))
        ConnectWay.Gmail -> Hint(localized(Str.ch_mail_gmail_hint))
        else -> Unit
    }
}

// ── 4 · Rooms ──────────────────────────────────────────────────────────────

@Composable
private fun RoomsStep(
    repo: ChannelsRepository,
    st: AddState,
    snap: ChannelsSnapshot?,
    onBack: (() -> Unit)?,
    onFinish: (List<NewRoom>) -> Unit,
) {
    val c = kitColors()
    val m = kitMetrics()
    val dir = rememberAgentDirectory(repo)
    val accountId = st.accountId ?: return
    val account = snap?.accounts?.firstOrNull { it.id == accountId }
    LaunchedEffect(accountId) {
        when (val r = repo.chats(accountId)) {
            is ChannelsResult.Ok -> st.chats = r.value
            is ChannelsResult.Failed -> {
                st.chats = emptyList()
                st.error = r.message
            }
        }
        // A chat that starts while the picker is open (someone writes to a spare number for the first time) shows up
        // without leaving the page: the list is read again now and then. What is ticked stays ticked.
        val every = repo.refreshEveryMs?.let { minOf(it, PICKER_REFRESH_MS) } ?: return@LaunchedEffect
        while (true) {
            delay(every)
            (repo.chats(accountId) as? ChannelsResult.Ok)?.let { st.chats = it.value }
        }
    }
    Text(
        if (st.existing != null) localized(Str.ch_pick_more_lede, account?.title() ?: st.connectedAs)
        else localized(Str.ch_pick_lede, st.connectedAs.ifBlank { account?.address_masked ?: "" }),
        fontSize = 12.5.sp, lineHeight = 19.sp, color = c.dim,
    )
    Spacer(Modifier.height(14.dp))
    val chats = st.chats
    if (chats == null) {
        KitNote(localized(Str.ch_pick_loading))
        return
    }
    if (chats.isEmpty()) {
        KitNote(localized(Str.ch_pick_none), Modifier.testTag("channels_pick_none"))
    } else {
        if (chats.size > 12) {
            KitTextField(st.query, { st.query = it }, placeholder = localized(Str.ch_pick_search), fieldTag = "channels_pick_search", modifier = Modifier.padding(bottom = 8.dp))
        }
        val q = st.query.trim().lowercase()
        val ordered = chats.orderedForPicker()
        val shown = if (q.isEmpty()) ordered else ordered.filter { it.name.lowercase().contains(q) || (it.isSelfChat() && localized(Str.ch_pick_self).lowercase().contains(q)) }
        val agentIds = dir.agents.map { it.id }
        BoxedList(Modifier.testTag("channels_pick")) {
            shown.forEachIndexed { i, chat ->
                if (i > 0) Hairline()
                PickRow(
                    chat, dir,
                    agent = st.picked[chat.chat_ref],
                    already = chat.room_id != null,
                    onToggle = {
                        if (st.picked.containsKey(chat.chat_ref)) st.picked.remove(chat.chat_ref)
                        else suggestedAgent(snap ?: ChannelsSnapshot(), accountId, agentIds)?.let { st.picked[chat.chat_ref] = it }
                    },
                    onAgent = { st.picked[chat.chat_ref] = it },
                )
            }
        }
    }
    Hint(localized(Str.ch_pick_hint))
    if (account?.howKind == dev.supermux.proto.AccountHow.LinkedNumber) Hint(localized(Str.ch_chat_list_kept))
    val n = st.picked.size
    StepNav(onBack) {
        AccentButton(
            if (n > 0) localizedPlural(Plurals.ch_pick_add, n, n) else localized(Str.ch_pick_finish_none),
            {
                val byRef = chats.associateBy { it.chat_ref }
                onFinish(st.picked.map { (ref, agent) -> NewRoom(ref, agent, byRef[ref]?.name?.let(::roomNameFor), byRef[ref]?.kind, byRef[ref]?.people_count, is_self = byRef[ref]?.isSelfChat()?.takeIf { it }) })
            },
            Modifier.testTag("channels_add_done"),
            enabled = !st.busy,
        )
    }
}

/** `.ch-prow`: checkbox, kind, name with its size and last line, and the Agent it goes to (a menu) once picked. */
@Composable
private fun PickRow(
    chat: ChannelChatInfo,
    dir: AgentDirectory,
    agent: String?,
    already: Boolean,
    onToggle: () -> Unit,
    onAgent: (String) -> Unit,
) {
    val c = kitColors()
    val m = kitMetrics()
    Row(
        Modifier.fillMaxWidth().rowClick(if (already) null else onToggle, Role.Checkbox, agent != null)
            .heightIn(min = if (m.phone) 52.dp else 0.dp)
            .padding(start = 12.dp, end = 10.dp, top = 8.dp, bottom = 8.dp)
            .alpha(if (already) 0.5f else 1f)
            .testTag("channels_pick_${chat.chat_ref}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        KitCheckbox(agent != null, { onToggle() }, label = chat.name, enabled = !already)
        Icon(chat.kindOf.glyph(), contentDescription = null, tint = c.dim, modifier = Modifier.size(18.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val self = chat.isSelfChat()
                Text(if (self) localized(Str.ch_pick_self) else chat.name, fontSize = if (m.phone) 14.5.sp else 13.sp, lineHeight = 20.sp, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                if (chat.kindOf == dev.supermux.proto.RoomKind.Group) {
                    chat.people_count?.let { Text(localizedPlural(Plurals.ch_pick_people_n, it, it), fontSize = 11.5.sp, color = c.faint, modifier = Modifier.padding(start = 4.dp)) }
                }
            }
            val sub = when {
                already -> localized(Str.ch_pick_already)
                chat.isSelfChat() -> localized(Str.ch_pick_self_sub)
                else -> chat.last_text
            }
            if (!sub.isNullOrBlank()) Text(sub, fontSize = 11.5.sp, lineHeight = 16.sp, color = c.dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (agent != null) {
            var open by remember { mutableStateOf(false) }
            Box {
                Box(Modifier.clip(RoundedCornerShape(13.dp)).rowClick({ open = true }, Role.DropdownList).testTag("channels_pick_agent_${chat.chat_ref}")) {
                    AgentPill(dir, agent, nameShown = true, trailing = KitGlyphs.ChevronDown)
                }
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    for (s in dir.agents) {
                        DropdownMenuItem(
                            text = { Text(s.name) },
                            leadingIcon = { AgentFace(dir, s.id, 18) },
                            trailingIcon = { if (s.id == agent) Icon(KitGlyphs.Check, contentDescription = null, tint = c.accent, modifier = Modifier.size(14.dp)) },
                            onClick = {
                                open = false
                                onAgent(s.id)
                            },
                            modifier = Modifier.testTag("channels_pick_agent_option_${s.id}"),
                        )
                    }
                }
            }
        } else if (!already && dir.agents.isNotEmpty()) {
            val shape = RoundedCornerShape(13.dp)
            Box(
                Modifier.height(26.dp).clip(shape).dashedBorder(c.line, 13.dp).rowClick(onToggle).padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(localized(Str.ch_pick_give), fontSize = 12.sp, color = c.faint, maxLines = 1)
            }
        }
    }
}

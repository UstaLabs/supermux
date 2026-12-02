// #183 Channels, the Agent side: one room, drawn the way its service draws a conversation — WhatsApp and Telegram
// bubbles, Slack's flat rows and threads, an email label as a mail list that opens per message — from our kit (only
// the service's colour and mark are borrowed). Under each message one quiet line says what the Agent did with it, and
// the lines that link jump to that turn in the Agent's chat. "All" / "<Agent>'s part" hides the chatter. The owner's
// composer sits at the bottom.
package dev.supermux.ui.channels

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.supermux.channels.Annotation
import dev.supermux.channels.EditOffer
import dev.supermux.channels.RoomRow
import dev.supermux.channels.RoomSkin
import dev.supermux.channels.annotationOf
import dev.supermux.channels.canDelete
import dev.supermux.channels.canReact
import dev.supermux.channels.canReply
import dev.supermux.channels.editOffer
import dev.supermux.channels.inAgentsPart
import dev.supermux.channels.isUnsent
import dev.supermux.channels.mentionSpans
import dev.supermux.channels.roomRows
import dev.supermux.channels.roomSkin
import dev.supermux.proto.ChannelAccount
import dev.supermux.proto.ChannelCaps
import dev.supermux.proto.ChannelRoom
import dev.supermux.proto.MessageState
import dev.supermux.proto.RoomKind
import dev.supermux.proto.RoomMay
import dev.supermux.proto.RoomMessage
import dev.supermux.ui.i18n.Plurals
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.localized
import dev.supermux.ui.i18n.localizedPlural
import dev.supermux.ui.session.AgentAvatar
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch

/** A skin's colours, from the theme: the prototype's `--rv-*` variables. */
internal data class RoomPalette(
    val accent: Color,
    val background: Color,
    val bubbleIn: Color,
    val bubbleOut: Color,
    val header: Color,
    val mention: Color,
    val mentionBg: Color?,
)

@Composable
internal fun roomPalette(skin: RoomSkin): RoomPalette {
    val cs = MaterialTheme.colorScheme
    val light = cs.surface.luminance() > 0.5f
    val brand = when (skin) {
        RoomSkin.WhatsApp -> ServiceMarks.WhatsApp.color
        RoomSkin.Telegram -> ServiceMarks.Telegram.color
        else -> cs.primary
    }
    val chatty = skin == RoomSkin.WhatsApp || skin == RoomSkin.Telegram
    return RoomPalette(
        accent = brand,
        background = when {
            !chatty -> cs.surfaceContainerLow
            light -> lerp(cs.surfaceContainer, brand, if (skin == RoomSkin.Telegram) 0.09f else 0.06f)
            else -> lerp(cs.surfaceContainerLowest, brand, if (skin == RoomSkin.Telegram) 0.06f else 0.04f)
        },
        bubbleIn = if (light) cs.surfaceContainerLowest else cs.surfaceContainerHigh,
        bubbleOut = when {
            !chatty -> cs.surfaceContainer
            light -> lerp(Color.White, brand, if (skin == RoomSkin.Telegram) 0.16f else 0.18f)
            else -> lerp(cs.surfaceContainerLow, brand, 0.30f)
        },
        header = if (chatty) lerp(cs.surfaceContainer, brand, 0.10f) else cs.surfaceContainer,
        mention = when (skin) {
            RoomSkin.Slack -> if (light) Color(0xFF0B6AA2) else Color(0xFF3AA3E3)
            RoomSkin.Telegram -> if (light) Color(0xFF0B7BC1) else Color(0xFF3A9BE0)
            else -> if (light) Color(0xFF0B7BC1) else Color(0xFF34A3E0)
        },
        mentionBg = if (skin == RoomSkin.Slack) Color(0xFF1D9BD1).copy(alpha = 0.18f) else null,
    )
}

private val PEOPLE = listOf(Color(0xFFE5739A), Color(0xFF5FB0E0), Color(0xFFD79B3B), Color(0xFF8F7BEA), Color(0xFF53BE70), Color(0xFFE0784A))

/** A sender's colour: the same name, the same colour, on every device. */
internal fun personColor(name: String): Color {
    var h = 0
    for (c in name) h = (h * 31 + c.code) % 997
    return PEOPLE[h % PEOPLE.size]
}

/** [text] with its mentions drawn the service's way (and the trigger word at the start, on the owner's number). */
@Composable
internal fun mentionText(text: String, service: String?, triggerWord: String?): AnnotatedString {
    val p = roomPalette(roomSkin(service ?: ""))
    val spans = remember(text, triggerWord) { mentionSpans(text, triggerWord) }
    if (spans.isEmpty()) return AnnotatedString(text)
    return buildAnnotatedString {
        var at = 0
        for (s in spans.sortedBy { it.start }) {
            if (s.start < at) continue
            append(text.substring(at, s.start))
            val style = if (s.word) {
                SpanStyle(fontWeight = FontWeight.SemiBold, textDecoration = TextDecoration.Underline, color = MaterialTheme.colorScheme.onSurface)
            } else {
                SpanStyle(color = p.mention, fontWeight = FontWeight.Medium, background = p.mentionBg ?: Color.Unspecified)
            }
            withStyle(style) { append(text.substring(s.start, s.end)) }
            at = s.end
        }
        append(text.substring(at))
    }
}

/** Shared state of one open room view: the selected message, and the composer's reply / edit target. */
internal class RoomViewState {
    var selected by mutableStateOf<String?>(null)
    var replyTo by mutableStateOf<String?>(null)
    /** A message id (the owner's) or a draft id being edited. */
    var editing by mutableStateOf<String?>(null)
    var editingDraft by mutableStateOf(false)
    var text by mutableStateOf("")
    var error by mutableStateOf<String?>(null)
    var openMail by mutableStateOf<Set<String>>(emptySet())
    fun cancel() { replyTo = null; editing = null; editingDraft = false; text = "" }
}

@Composable
internal fun RoomViewPanel(
    sessionId: String,
    agentName: String,
    roomId: String,
    highlight: String?,
    backIsBack: Boolean,
    repo: ChannelsAgentRepo,
    ui: ChannelsUi,
    phone: Boolean,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val state by repo.state.collectAsState()
    val room = state.room(roomId)
    val page by repo.page(roomId).collectAsState()
    LaunchedEffect(roomId) { repo.open(roomId) }
    if (room == null) {
        // The room went (deleted in Settings, or the snapshot not in yet): nothing to draw but the way back.
        Column(modifier.background(cs.surfaceContainerLow)) {
            PanelHeader(localized(Str.chagent_room_gone), null, phone, onBack = { ui.back(sessionId) }, background = cs.surfaceContainer)
        }
        return
    }
    val account = state.account(room.account_id)
    val skin = roomSkin(account?.service ?: "")
    val palette = roomPalette(skin)
    val caps = state.caps(room.account_id)
    var agentsPart by rememberSaveable(roomId) { mutableStateOf(false) }
    val vs = remember(roomId) { RoomViewState() }
    LaunchedEffect(roomId, ui.pendingDraftEdit(roomId)) {
        val d = ui.takeDraftEdit(roomId) ?: return@LaunchedEffect
        state.draft(d)?.let { vs.editing = it.id; vs.editingDraft = true; vs.text = it.text; vs.replyTo = null }
    }
    val shape: Shape = if (phone) RoundedCornerShape(0.dp) else RoundedCornerShape(10.dp)
    Column(
        modifier
            .clip(shape)
            .background(palette.background)
            .then(if (phone) Modifier else Modifier.border(1.dp, cs.outlineVariant, shape))
            .testTag("room_view"),
    ) {
        val sub = buildList {
            add(accountTitle(account))
            room.people_count?.let { add(localizedPlural(Plurals.chagent_people, it, it)) }
        }.filter { it.isNotEmpty() }.joinToString(" · ") // i18n-ok: a separator
        PanelHeader(
            title = room.name,
            subtitle = sub,
            phone = phone,
            onBack = { if (backIsBack) ui.back(sessionId) else ui.close(sessionId) },
            background = palette.header,
            leading = { ServiceTile(account?.service, 30.dp, how = account?.how, address = account?.address_masked) },
            trailing = if (ui.openSettings != null) {
                {
                    Box(
                        Modifier.size(30.dp).clip(RoundedCornerShape(7.dp)).clickable { ui.openSettings.invoke() }.pointerHoverIcon(PointerIcon.Hand).testTag("room_settings"),
                        contentAlignment = Alignment.Center,
                    ) { Icon(ChannelGlyphs.Sliders, localized(Str.chagent_room_settings), tint = cs.onSurfaceVariant, modifier = Modifier.size(18.dp)) }
                }
            } else null,
        )
        HorizontalDivider(color = cs.outlineVariant)
        AgentBar(agentName, room, agentsPart) { agentsPart = it }
        HorizontalDivider(color = cs.outlineVariant)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            RoomBody(sessionId, agentName, room, account, caps, skin, palette, page, agentsPart, highlight, vs, repo, ui, state.nextSummary[room.id], phone)
        }
        RoomComposer(sessionId, agentName, room, account, skin, palette, page, vs, repo, ui, phone)
    }
}

@Composable
private fun AgentBar(agentName: String, room: ChannelRoom, agentsPart: Boolean, onPart: (Boolean) -> Unit) {
    val cs = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().background(cs.surfaceContainerLow).padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AgentAvatar(name = agentName, online = true, working = false, size = 18)
        Spacer(Modifier.width(7.dp))
        Text(
            buildAnnotatedString {
                withStyle(SpanStyle(color = cs.onSurface, fontWeight = FontWeight.Medium)) { append(agentName) }
                append(" · ") // i18n-ok: a separator
                append(shortMode(room))
            },
            fontSize = 11.5.sp, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
        )
        Row(
            Modifier.border(1.dp, cs.outlineVariant, RoundedCornerShape(7.dp)).padding(2.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            FilterChip(localized(Str.chagent_all), !agentsPart, "room_filter_all") { onPart(false) }
            FilterChip(localized(Str.chagent_part, agentName), agentsPart, "room_filter_part") { onPart(true) }
        }
    }
}

@Composable
private fun FilterChip(text: String, on: Boolean, tag: String, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Text(
        text,
        fontSize = 11.5.sp,
        color = if (on) cs.onSurface else cs.onSurfaceVariant,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(5.dp))
            .then(if (on) Modifier.background(cs.onSurface.copy(alpha = 0.08f)) else Modifier)
            .clickable(onClick = onClick)
            .pointerHoverIcon(PointerIcon.Hand)
            .padding(horizontal = 8.dp, vertical = 2.dp)
            .testTag(tag),
    )
}

@Composable
private fun RoomBody(
    sessionId: String, agentName: String, room: ChannelRoom, account: ChannelAccount?, caps: ChannelCaps?, skin: RoomSkin,
    palette: RoomPalette, page: RoomPage, agentsPart: Boolean, highlight: String?, vs: RoomViewState, repo: ChannelsAgentRepo,
    ui: ChannelsUi, nextSummary: String?, phone: Boolean,
) {
    val cs = MaterialTheme.colorScheme
    val list = rememberLazyListState()
    val email = skin == RoomSkin.Email
    val messages = remember(page.messages, page.drafts, agentName) { dev.supermux.channels.withDrafts(page.messages, page.drafts, agentName) }
    val today = remember { localDayOf(dev.supermux.chat.epochMillisToIso(kotlin.time.Clock.System.now().toEpochMilliseconds())) ?: 0L }
    val rows = remember(messages, agentsPart, page.floor, page.reachedFloor) {
        if (email) emptyList() else roomRows(messages, page.floor, page.reachedFloor, agentsPart) { localDayOf(it) }
    }
    val mail = remember(messages, agentsPart) { if (email) messages.filter { !agentsPart || inAgentsPart(it) }.asReversed() else emptyList() }
    val byId = remember(messages) { messages.associateBy { it.id } }
    // Open at the newest (chat) or the top (mail); at [highlight] when a card asked for a message.
    LaunchedEffect(page.loaded, highlight, rows.size, mail.size) {
        if (!page.loaded) return@LaunchedEffect
        val target = highlight?.let { h -> if (email) mail.indexOfFirst { it.id == h } else rows.indexOfFirst { (it as? RoomRow.Message)?.m?.id == h } }?.takeIf { it >= 0 }
        val head = if (email) 1 else 0
        when {
            target != null -> list.scrollToItem(target + head, scrollOffset = -120)
            !email && rows.isNotEmpty() -> list.scrollToItem(rows.size - 1 + head)
        }
    }
    // Scrolled to the top with more behind: the previous page.
    LaunchedEffect(list, page.older) {
        snapshotFlow { list.firstVisibleItemIndex == 0 }.distinctUntilChanged().filter { it }.collect { if (page.older != null && !email) repo.loadOlder(room.id) }
    }
    val agentLink: (RoomMessage) -> (() -> Unit)? = { m ->
        ui.entryFor(sessionId, m.event_id, m.id, m.draft_id)?.let { entry -> { if (phone) ui.close(sessionId); ui.revealInChat(sessionId, entry); Unit } }
    }
    val dots = cs.onSurface.copy(alpha = 0.06f)
    LazyColumn(
        state = list,
        modifier = Modifier.fillMaxSize()
            .then(if (skin == RoomSkin.WhatsApp) Modifier.drawBehind {
                // The prototype's radial-gradient dots on an 18 px grid.
                val step = 18.dp.toPx()
                val r = 1.dp.toPx()
                var y = step / 2
                while (y < size.height) {
                    var x = step / 2
                    while (x < size.width) { drawCircle(dots, r, Offset(x, y)); x += step }
                    y += step
                }
            } else Modifier)
            .testTag("room_body"),
        contentPadding = if (skin == RoomSkin.Slack) PaddingValues(top = 8.dp, bottom = 14.dp) else PaddingValues(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 14.dp),
    ) {
        if (page.loading && !page.loaded) item("loading") { Note(ChannelGlyphs.Clock, localized(Str.chagent_loading)) }
        page.error?.let { e -> item("error") { Note(ChannelGlyphs.Warn, localized(Str.chagent_refused, e)) } }
        if (email) {
            item("mail_title") {
                Column(Modifier.padding(start = 2.dp, end = 2.dp, top = 4.dp, bottom = 10.dp)) {
                    Text(room.name.removePrefix("Label: "), fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = cs.onSurface) // i18n-ok: the label's own name
                    Text(localizedPlural(Plurals.chagent_mail_count, mail.size, mail.size), fontSize = 11.5.sp, color = cs.onSurfaceVariant)
                }
            }
            items(mail.size, key = { mail[it].id }) { i ->
                val m = mail[i]
                MailRow(m, agentName, account, palette, highlight == m.id, m.id in vs.openMail || m.from.owner, nextSummary, agentLink(m)) {
                    vs.openMail = if (m.id in vs.openMail) vs.openMail - m.id else vs.openMail + m.id
                }
            }
            if (room.mayOf == RoomMay.Never) item("mail_note") { Note(ChannelGlyphs.Lock, localized(Str.chagent_mail_readonly, agentName)) }
        } else {
            items(rows.size, key = { i -> when (val r = rows[i]) { is RoomRow.Joined -> "joined"; is RoomRow.Day -> "day_${r.epochDay}"; is RoomRow.Message -> r.m.id } }) { i ->
                when (val r = rows[i]) {
                    is RoomRow.Joined -> Divider(localized(Str.chagent_joined, agentName, localDayOf(r.at)?.let(::dateText).orEmpty()), join = true)
                    is RoomRow.Day -> if (!agentsPart) Divider(dayText(r.epochDay, today), join = false)
                    is RoomRow.Message -> {
                        val m = r.m
                        val quoted = m.reply_to?.let { byId[it] }
                        if (skin == RoomSkin.Slack) {
                            SlackRow(m, quoted, agentName, room, account, caps, palette, highlight == m.id, vs, repo, nextSummary, agentLink(m))
                        } else {
                            Bubble(m, quoted, agentName, room, account, caps, skin, palette, highlight == m.id, vs, repo, nextSummary, agentLink(m))
                        }
                    }
                }
            }
            if (room.mayOf == RoomMay.Never) item("ro_note") { Note(ChannelGlyphs.Lock, localized(Str.chagent_readonly, agentName)) }
            (messages.lastOrNull { !it.from.owner && !it.from.agent }?.id?.let { page.windows[it] } ?: page.window)?.let { w ->
                item("window_note") {
                    val d = localDayOf(w.open_until)
                    Note(ChannelGlyphs.Clock, localized(Str.chagent_window_open, (if (d != null) dayText(d, today).lowercaseFirstIfDay(d, today) + " " else "") + clockOf(w.open_until)))
                }
            }
        }
    }
}

/** "until tomorrow 10:24": the day words read mid-sentence in lower case ("today", "yesterday"). */
private fun String.lowercaseFirstIfDay(d: Long, today: Long): String =
    if (d == today || d == today - 1 || d == today + 1) this.replaceFirstChar { it.lowercase() } else this

@Composable
private fun Divider(text: String, join: Boolean) {
    val cs = MaterialTheme.colorScheme
    Box(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 6.dp), contentAlignment = Alignment.Center) {
        Text(
            text,
            fontSize = 11.sp,
            color = if (join) cs.onSurface else cs.onSurfaceVariant,
            modifier = Modifier
                .widthIn(max = 320.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(if (join) lerp(cs.surfaceContainer, Warn, 0.14f) else cs.surfaceContainer)
                .padding(horizontal = 10.dp, vertical = 3.dp)
                .testTag(if (join) "room_joined" else "room_day"),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
    }
}

@Composable
private fun Note(glyph: androidx.compose.ui.graphics.vector.ImageVector, text: String) {
    val cs = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        Icon(glyph, null, tint = cs.onSurfaceVariant, modifier = Modifier.size(13.dp))
        Spacer(Modifier.width(6.dp))
        Text(text, fontSize = 11.5.sp, color = cs.onSurfaceVariant)
    }
}

/** The quiet line under a message: what the Agent did, linking to its chat when there is a turn. */
@Composable
internal fun AnnotationLine(m: RoomMessage, agentName: String, nextSummary: String?, link: (() -> Unit)?, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    val a = annotationOf(m) ?: return
    val warn = Warn
    val (glyph, color, alpha) = when (a) {
        is Annotation.Woke, is Annotation.OwnerWoke, is Annotation.Sent -> Triple(if (a is Annotation.Sent) ChannelGlyphs.Send else ChannelGlyphs.Bolt, cs.primary, 1f)
        Annotation.Draft -> Triple(ChannelGlyphs.Hand, warn, 1f)
        is Annotation.Deleted, Annotation.Dropped, Annotation.Withdrawn, Annotation.Expired -> Triple(ChannelGlyphs.Close, cs.onSurfaceVariant, 0.85f)
        is Annotation.Failed -> Triple(ChannelGlyphs.Warn, cs.error, 1f)
        Annotation.InSummary, Annotation.Queued -> Triple(ChannelGlyphs.Clock, cs.onSurfaceVariant, 0.85f)
        Annotation.MentionsOwner -> Triple(ChannelGlyphs.Person, cs.onSurfaceVariant, 0.55f)
        Annotation.Context, Annotation.OwnerContext, Annotation.OwnerSent -> Triple(ChannelGlyphs.Eye, cs.onSurfaceVariant, 0.55f)
        else -> Triple(ChannelGlyphs.Eye, cs.onSurfaceVariant, 0.85f)
    }
    var text = annotationText(a, agentName, nextSummary)
    val ed = m.edited
    if (ed != null && m.deleted == null) {
        val by = if ((ed.by?.get("kind") as? kotlinx.serialization.json.JsonPrimitive)?.content == "session") agentName else localized(Str.chagent_you_lower)
        text += localized(Str.chagent_ann_edited, by, ed.old_text)
    }
    Row(
        modifier
            .padding(start = 2.dp, end = 2.dp, top = 3.dp, bottom = 5.dp)
            .then(if (link != null) Modifier.clip(RoundedCornerShape(4.dp)).clickable(onClick = link).pointerHoverIcon(PointerIcon.Hand) else Modifier)
            .testTag("room_ann_${m.id}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val c = color.copy(alpha = color.alpha * (if (link != null) 1f else alpha))
        Icon(glyph, null, tint = c, modifier = Modifier.size(11.dp))
        Spacer(Modifier.width(4.dp))
        Text(text, fontSize = 10.5.sp, lineHeight = 14.sp, color = c, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        if (link != null) {
            Spacer(Modifier.width(4.dp))
            Text(localized(Str.chagent_agents_chat, agentName), fontSize = 10.5.sp, color = cs.primary, maxLines = 1)
            Icon(ChannelGlyphs.Chevron, null, tint = cs.primary, modifier = Modifier.size(10.dp))
        }
    }
}

/** Reply · reactions · Edit · Delete under a selected message (the service's own limits decide each). */
@Composable
private fun ActionBar(m: RoomMessage, room: ChannelRoom, account: ChannelAccount?, caps: ChannelCaps?, vs: RoomViewState, repo: ChannelsAgentRepo) {
    val cs = MaterialTheme.colorScheme
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val now = kotlin.time.Clock.System.now().toEpochMilliseconds()
    FlowRow(
        Modifier
            .padding(top = 2.dp, bottom = 6.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(cs.surfaceContainer)
            .border(1.dp, cs.outlineVariant, RoundedCornerShape(9.dp))
            .padding(3.dp)
            .testTag("room_actions"),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        @Composable
        fun act(text: String, tag: String, color: Color = cs.onSurface, enabled: Boolean = true, onClick: () -> Unit = {}) {
            Text(
                text, fontSize = 12.sp, color = if (enabled) color else cs.onSurfaceVariant.copy(alpha = 0.7f), maxLines = 1,
                modifier = Modifier.clip(RoundedCornerShape(6.dp)).then(if (enabled) Modifier.clickable(onClick = onClick).pointerHoverIcon(PointerIcon.Hand) else Modifier)
                    .padding(horizontal = 8.dp, vertical = 3.dp).testTag(tag),
            )
        }
        if (canReply(m, caps)) act("↩ " + localized(Str.chagent_reply), "act_reply") { vs.replyTo = m.id; vs.editing = null; vs.editingDraft = false; vs.selected = null } // i18n-ok: an arrow
        if (canReact(m, caps)) {
            for (e in listOf("👍", "❤️", "😂", "🙏")) { // i18n-ok: emoji
                Text(
                    e, fontSize = 15.sp,
                    modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable {
                        vs.selected = null
                        val mine = m.reactions.firstOrNull { it.me }?.emoji
                        scope.launch { (repo.react(room.id, m.id, if (mine == e) "" else e) as? ChannelsResult.Refused)?.let { vs.error = it.message } }
                    }.padding(horizontal = 5.dp, vertical = 2.dp).testTag("act_react_$e"),
                )
            }
        }
        if (m.from.owner) {
            when (editOffer(m, caps, now)) {
                EditOffer.Offered -> act(localized(Str.chagent_edit), "act_edit") { vs.editing = m.id; vs.editingDraft = false; vs.text = m.text; vs.replyTo = null; vs.selected = null }
                EditOffer.WindowClosed -> act(localized(Str.chagent_edit_closed), "act_edit_closed", enabled = false)
                EditOffer.NotOnService -> act(localized(Str.chagent_edit_none, serviceName(account?.service)), "act_edit_none", enabled = false)
                EditOffer.NotYours -> {}
            }
            if (canDelete(m, caps, now)) act(localized(Str.chagent_delete), "act_delete", color = cs.error) {
                vs.selected = null
                scope.launch { (repo.delete(room.id, m.id) as? ChannelsResult.Refused)?.let { vs.error = it.message } }
            }
        }
    }
}

@Composable
private fun Reactions(m: RoomMessage) {
    if (m.reactions.isEmpty()) return
    val cs = MaterialTheme.colorScheme
    Row(Modifier.padding(start = 4.dp, end = 4.dp).offset(y = (-4).dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        for ((emoji, n) in m.reactions.groupingBy { it.emoji }.eachCount()) {
            Box(
                Modifier.height(20.dp).clip(RoundedCornerShape(10.dp)).background(cs.surfaceContainer).border(1.dp, cs.outlineVariant, RoundedCornerShape(10.dp)).padding(horizontal = 6.dp),
                contentAlignment = Alignment.Center,
            ) { Text(if (n > 1) "$emoji $n" else emoji, fontSize = 12.sp) }
        }
    }
}

/** What the sender's name is in this room: "You", the Agent's name, or theirs. */
@Composable
private fun senderName(m: RoomMessage, agentName: String): String = when {
    m.from.owner -> localized(Str.chagent_you)
    m.from.agent -> agentName
    else -> m.from.name
}

@Composable
private fun Quote(q: RoomMessage, agentName: String, accent: Color) {
    val cs = MaterialTheme.colorScheme
    Column(
        Modifier
            .padding(top = 1.dp, bottom = 4.dp)
            .widthIn(max = 300.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(cs.onSurface.copy(alpha = 0.06f))
            .drawBehind { drawLine(if (q.from.owner || q.from.agent) accent else personColor(q.from.name), Offset(1.5.dp.toPx(), 0f), Offset(1.5.dp.toPx(), size.height), strokeWidth = 3.dp.toPx()) }
            .padding(start = 10.dp, end = 8.dp, top = 3.dp, bottom = 3.dp),
    ) {
        val name = senderName(q, agentName)
        Text(name, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = if (q.from.owner || q.from.agent) accent else personColor(name), maxLines = 1)
        Text(q.text, fontSize = 12.sp, lineHeight = 16.sp, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun Files(m: RoomMessage) {
    val cs = MaterialTheme.colorScheme
    for (f in m.files) {
        if (f.kind == "photo" || f.kind == "video" || f.kind == "sticker") {
            Column(
                Modifier.padding(top = 2.dp, bottom = 5.dp).size(width = 190.dp, height = 110.dp).clip(RoundedCornerShape(6.dp)).background(cs.onSurface.copy(alpha = 0.08f)),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
            ) {
                Icon(ChannelGlyphs.Eye, null, tint = cs.onSurfaceVariant, modifier = Modifier.size(22.dp))
                Text(localized(if (f.kind == "video") Str.chagent_video else Str.chagent_photo), fontSize = 11.sp, color = cs.onSurfaceVariant)
            }
        } else {
            Row(Modifier.padding(top = 2.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(ChannelGlyphs.File, null, tint = cs.onSurfaceVariant, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(5.dp))
                Text(f.transcript ?: f.name ?: f.kind, fontSize = 12.5.sp, color = cs.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** A message's body: the deleted line, or its text with mentions and (the Agent's, sent) signature. */
@Composable
private fun bodyText(m: RoomMessage, agentName: String, account: ChannelAccount?, room: ChannelRoom): AnnotatedString {
    val cs = MaterialTheme.colorScheme
    if (m.deleted != null) return buildAnnotatedString { withStyle(SpanStyle(fontStyle = FontStyle.Italic, color = cs.onSurfaceVariant)) { append(localized(Str.chagent_deleted)) } }
    val base = mentionText(m.text, account?.service, if (account?.own_identity == true) room.trigger_word ?: "$agentName," else null)
    val signs = account?.sign_replies ?: true
    if (!m.from.agent || !signs || m.stateOf == MessageState.Draft || m.isUnsent()) return base
    return buildAnnotatedString {
        append(base)
        withStyle(SpanStyle(color = cs.onSurfaceVariant, fontStyle = FontStyle.Italic)) { append(localized(Str.chagent_sig, agentName)) }
    }
}

@Composable
private fun Bubble(
    m: RoomMessage, quoted: RoomMessage?, agentName: String, room: ChannelRoom, account: ChannelAccount?, caps: ChannelCaps?,
    skin: RoomSkin, palette: RoomPalette, highlighted: Boolean, vs: RoomViewState, repo: ChannelsAgentRepo, nextSummary: String?, link: (() -> Unit)?,
) {
    val cs = MaterialTheme.colorScheme
    val out = m.from.owner || m.from.agent
    val draft = m.stateOf == MessageState.Draft
    val dropped = m.stateOf == MessageState.Dropped || m.stateOf == MessageState.Expired || m.stateOf == MessageState.Withdrawn
    val tg = skin == RoomSkin.Telegram
    val r = if (tg) 14.dp else 9.dp
    val tail = if (tg) 4.dp else 3.dp
    val shape = when {
        tg && out -> RoundedCornerShape(r, r, tail, r)
        tg -> RoundedCornerShape(r, r, r, tail)
        out -> RoundedCornerShape(r, tail, r, r)
        else -> RoundedCornerShape(tail, r, r, r)
    }
    val group = room.kindOf == RoomKind.Group && !out
    Column(
        Modifier.fillMaxWidth().padding(vertical = 2.dp),
        horizontalAlignment = if (out) Alignment.End else Alignment.Start,
    ) {
        Column(
            Modifier
                .fillMaxWidth(0.82f),
            horizontalAlignment = if (out) Alignment.End else Alignment.Start,
        ) {
            Column(
                Modifier
                    .then(if (highlighted) Modifier.border(2.dp, cs.primary, shape) else Modifier)
                    .clip(shape)
                    .then(
                        when {
                            draft -> Modifier.dashedBorder(Warn, shape)
                            else -> Modifier.background(if (out) palette.bubbleOut else palette.bubbleIn)
                        },
                    )
                    .clickable(enabled = !draft) { vs.selected = if (vs.selected == m.id) null else m.id }
                    .padding(horizontal = 9.dp, vertical = 6.dp)
                    .testTag("room_msg_${m.id}"),
            ) {
                if (group) Text(m.from.name, fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold, color = personColor(m.from.name))
                if (quoted != null) Quote(quoted, agentName, palette.accent)
                Files(m)
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        bodyText(m, agentName, account, room),
                        fontSize = 13.5.sp, lineHeight = 19.sp,
                        color = cs.onSurface.copy(alpha = if (dropped) 0.45f else 1f),
                        textDecoration = if (dropped) TextDecoration.LineThrough else null,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        buildAnnotatedString {
                            if (m.edited != null && m.deleted == null) append(localized(Str.chagent_edited_word) + " ") // i18n-ok: words joined
                            append(clockOf(m.at))
                            if (out && !draft && !dropped && m.deleted == null && m.stateOf == MessageState.Sent) withStyle(SpanStyle(color = palette.accent, letterSpacing = (-2).sp)) { append(" ✓✓") } // i18n-ok: read ticks
                        },
                        fontSize = 10.5.sp, color = cs.onSurfaceVariant, maxLines = 1,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }
            Reactions(m)
            AnnotationLine(m, agentName, nextSummary, link)
            if (vs.selected == m.id && !draft && m.deleted == null) ActionBar(m, room, account, caps, vs, repo)
        }
    }
}

@Composable
private fun SlackRow(
    m: RoomMessage, quoted: RoomMessage?, agentName: String, room: ChannelRoom, account: ChannelAccount?, caps: ChannelCaps?,
    palette: RoomPalette, highlighted: Boolean, vs: RoomViewState, repo: ChannelsAgentRepo, nextSummary: String?, link: (() -> Unit)?,
) {
    val cs = MaterialTheme.colorScheme
    val draft = m.stateOf == MessageState.Draft
    val dropped = m.stateOf == MessageState.Dropped || m.stateOf == MessageState.Expired
    val name = senderName(m, agentName)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = if (m.thread != null) 30.dp else 0.dp)
            .then(if (m.thread != null) Modifier.drawBehind { drawLine(cs.outlineVariant, Offset(1.dp.toPx(), 0f), Offset(1.dp.toPx(), size.height), strokeWidth = 2.dp.toPx()) } else Modifier)
            .then(if (highlighted) Modifier.border(2.dp, cs.primary) else Modifier)
            .padding(horizontal = 14.dp, vertical = 6.dp)
            .testTag("room_msg_${m.id}"),
    ) {
        if (m.from.agent) {
            AgentAvatar(name = agentName, online = true, working = false, size = 34)
        } else {
            Box(Modifier.size(34.dp).clip(RoundedCornerShape(7.dp)).background(if (m.from.owner) cs.primary else personColor(name)), contentAlignment = Alignment.Center) {
                Text(name.take(1), color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            }
        }
        Spacer(Modifier.width(9.dp))
        Column(Modifier.weight(1f)) {
            Row(
                Modifier.clickable(enabled = !draft) { vs.selected = if (vs.selected == m.id) null else m.id },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(name, fontSize = 13.5.sp, fontWeight = FontWeight.Bold, color = cs.onSurface)
                if (m.from.agent) {
                    Spacer(Modifier.width(6.dp))
                    Text(localized(Str.chagent_app_tag), fontSize = 9.5.sp, fontWeight = FontWeight.Bold, color = cs.onSurfaceVariant, modifier = Modifier.clip(RoundedCornerShape(3.dp)).background(cs.onSurface.copy(alpha = 0.10f)).padding(horizontal = 4.dp))
                }
                Spacer(Modifier.width(6.dp))
                Text(clockOf(m.at), fontSize = 11.sp, color = cs.onSurfaceVariant)
                if (m.edited != null && m.deleted == null) {
                    Spacer(Modifier.width(6.dp))
                    Text(localized(Str.chagent_edited_paren), fontSize = 11.sp, color = cs.onSurfaceVariant)
                }
                if (m.thread != null) {
                    Spacer(Modifier.width(6.dp))
                    Text(localized(Str.chagent_in_thread), fontSize = 11.sp, color = cs.primary)
                }
            }
            if (quoted != null) Quote(quoted, agentName, palette.accent)
            Files(m)
            Text(
                bodyText(m, agentName, account, room),
                fontSize = 13.5.sp, lineHeight = 20.sp,
                color = cs.onSurface.copy(alpha = if (dropped) 0.5f else 1f),
                textDecoration = if (dropped) TextDecoration.LineThrough else null,
                modifier = Modifier
                    .then(if (draft) Modifier.padding(top = 3.dp).dashedBorder(Warn, RoundedCornerShape(7.dp)).padding(horizontal = 8.dp, vertical = 6.dp) else Modifier)
                    .clickable(enabled = !draft) { vs.selected = if (vs.selected == m.id) null else m.id },
            )
            Reactions(m)
            AnnotationLine(m, agentName, nextSummary, link)
            if (vs.selected == m.id && !draft && m.deleted == null) ActionBar(m, room, account, caps, vs, repo)
        }
    }
}

@Composable
private fun MailRow(
    m: RoomMessage, agentName: String, account: ChannelAccount?, palette: RoomPalette, highlighted: Boolean, open: Boolean,
    nextSummary: String?, link: (() -> Unit)?, onToggle: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val light = cs.surface.luminance() > 0.5f
    val shape = RoundedCornerShape(9.dp)
    val name = if (m.from.owner) localized(Str.chagent_you) else m.from.name
    Column(
        Modifier
            .fillMaxWidth()
            .padding(bottom = 6.dp)
            .clip(shape)
            .background(if (light) cs.surfaceContainerLowest else cs.surfaceContainer)
            .border(if (highlighted) 2.dp else 1.dp, if (highlighted) cs.primary else cs.outlineVariant, shape)
            .testTag("room_msg_${m.id}"),
    ) {
        Row(Modifier.fillMaxWidth().clickable(onClick = onToggle).padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 6.dp)) {
            Box(Modifier.size(28.dp).clip(CircleShape).background(if (m.from.owner) cs.primary else personColor(name)), contentAlignment = Alignment.Center) {
                Text(name.take(1), color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(name, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Text(mailTime(m.at), fontSize = 11.sp, color = cs.onSurfaceVariant, maxLines = 1)
                }
                Text(m.subject.orEmpty(), fontSize = 13.sp, lineHeight = 18.sp, color = cs.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (!open) Text(m.text, fontSize = 12.sp, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (open) {
            Column(Modifier.padding(start = 50.dp, end = 14.dp, bottom = 10.dp, top = 2.dp)) {
                Text(
                    if (m.from.owner) localized(Str.chagent_mail_from, account?.address_masked.orEmpty()) else localized(Str.chagent_mail_to, account?.address_masked.orEmpty()),
                    fontSize = 11.sp, color = cs.onSurfaceVariant, modifier = Modifier.padding(bottom = 6.dp),
                )
                Text(m.text, fontSize = 13.sp, lineHeight = 19.sp, color = cs.onSurface)
            }
        }
        AnnotationLine(m, agentName, nextSummary, link, Modifier.padding(start = 48.dp, end = 12.dp, bottom = 4.dp))
    }
}

/** A mail's time: the clock today, "Yesterday", else the date. */
@Composable
private fun mailTime(iso: String): String {
    val d = localDayOf(iso) ?: return ""
    val today = localDayOf(dev.supermux.chat.epochMillisToIso(kotlin.time.Clock.System.now().toEpochMilliseconds())) ?: d
    return when (d) {
        today -> clockOf(iso)
        today - 1 -> localized(Str.chagent_yesterday)
        else -> dateText(d)
    }
}

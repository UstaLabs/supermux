// #183 Channels, the Agent side: the owner writes in the room too (round 4: "it's silly the Agent can talk but I
// can't"). The composer is in the service's style, with attachments, replies, reactions (from a message's actions)
// and editing. It sends as the owner on his own linked number, mailbox or Slack sign-in, and as the account on a bot
// or business number. A waiting draft sits just above it with Send · Edit · Drop; Edit loads it here and Send sends
// the owner's version. What he writes is context for the Agent unless he mentions it or replies to it. "Read only"
// binds the Agent, never him: only the service's own limits apply (the 24-hour window, edit windows).
package dev.supermux.ui.channels

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.supermux.channels.RoomSkin
import dev.supermux.proto.ChannelAccount
import dev.supermux.proto.ChannelRoom
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.localized
import dev.supermux.ui.platform.LocalPlatform
import dev.supermux.ui.platform.PickKind
import dev.supermux.ui.platform.PickedFile
import kotlinx.coroutines.launch

@Composable
internal fun RoomComposer(
    sessionId: String,
    agentName: String,
    room: ChannelRoom,
    account: ChannelAccount?,
    skin: RoomSkin,
    palette: RoomPalette,
    page: RoomPage,
    vs: RoomViewState,
    repo: ChannelsAgentRepo,
    ui: ChannelsUi,
    phone: Boolean,
) {
    val cs = MaterialTheme.colorScheme
    val warn = Warn
    val scope = rememberCoroutineScope()
    val platform = LocalPlatform.current
    val files = remember(room.id) { mutableStateListOf<Pair<PickedFile, String?>>() }
    var sending by remember(room.id) { mutableStateOf(false) }
    val drafts = page.drafts.ifEmpty { repo.state.value.draftsIn(room.id) }
    val first = drafts.firstOrNull { !(vs.editingDraft && vs.editing == it.id) }
    val boxy = skin == RoomSkin.Slack || skin == RoomSkin.Email

    fun refused(r: ChannelsResult) {
        vs.error = (r as? ChannelsResult.Refused)?.message
    }

    fun send() {
        val text = vs.text.trim()
        if (sending || (text.isEmpty() && files.isEmpty())) return
        sending = true
        vs.error = null
        scope.launch {
            val editing = vs.editing
            val r = when {
                editing != null && vs.editingDraft -> repo.sendDraft(editing, text)
                editing != null -> repo.edit(room.id, editing, text)
                else -> {
                    val ids = files.map { (f, id) -> id ?: repo.upload(sessionId, f) }
                    if (ids.any { it == null }) ChannelsResult.Refused(localized(Str.chagent_upload_failed))
                    else repo.send(room.id, text, vs.replyTo, ids.filterNotNull())
                }
            }
            sending = false
            if (r is ChannelsResult.Ok) {
                vs.cancel()
                files.clear()
            } else refused(r)
        }
    }

    Column(
        Modifier
            .fillMaxWidth()
            .background(cs.surfaceContainerLow)
            .drawBehind { drawLine(cs.outlineVariant, Offset(0f, 0f), Offset(size.width, 0f), strokeWidth = 1.dp.toPx()) }
            .padding(start = 10.dp, end = 10.dp, top = 8.dp, bottom = if (phone) 12.dp else 9.dp)
            .testTag("room_composer"),
    ) {
        if (first != null && vs.editing != first.id) {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 8.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(warn.copy(alpha = 0.08f))
                    .dashedBorder(warn, RoundedCornerShape(9.dp))
                    .padding(horizontal = 10.dp, vertical = 8.dp)
                    .testTag("composer_draft"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(ChannelGlyphs.Hand, null, tint = warn, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        if (drafts.size > 1) localized(Str.chagent_cmp_draft_n, agentName, drafts.size) else localized(Str.chagent_cmp_draft, agentName),
                        fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = warn, maxLines = 1,
                    )
                    Text(first.text, fontSize = 12.5.sp, color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.width(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ChButton(localized(Str.chagent_send), { scope.launch { refused(repo.sendDraft(first.id)) } }, accent = true, tag = "composer_draft_send", height = 26.dp)
                    ChButton(localized(Str.chagent_edit), { vs.editing = first.id; vs.editingDraft = true; vs.text = first.text; vs.replyTo = null }, tag = "composer_draft_edit", height = 26.dp)
                    ChButton(localized(Str.chagent_drop), { scope.launch { refused(repo.dropDraft(first.id)) } }, tag = "composer_draft_drop", height = 26.dp)
                }
            }
        }
        val replying = vs.replyTo?.let { id -> page.messages.firstOrNull { it.id == id } }
        val editingMsg = vs.editing?.takeIf { !vs.editingDraft }?.let { id -> page.messages.firstOrNull { it.id == id } }
        when {
            vs.editing != null -> TargetBar(
                ChannelGlyphs.Edit,
                when {
                    vs.editingDraft -> localized(Str.chagent_cmp_editing_draft, agentName)
                    editingMsg?.from?.agent == true -> localized(Str.chagent_cmp_editing_agent, agentName)
                    else -> localized(Str.chagent_cmp_editing_yours)
                },
                if (vs.editingDraft) drafts.firstOrNull { it.id == vs.editing }?.text.orEmpty() else editingMsg?.text.orEmpty(),
                cs.primary, palette.accent,
            ) { vs.cancel() }
            replying != null -> TargetBar(
                ChannelGlyphs.Reply,
                localized(Str.chagent_cmp_replying, if (replying.from.owner) localized(Str.chagent_yourself) else if (replying.from.agent) agentName else replying.from.name),
                replying.text, palette.accent, palette.accent,
            ) { vs.replyTo = null }
        }
        if (files.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((f, _) in files.toList()) {
                    Row(
                        Modifier.clip(RoundedCornerShape(6.dp)).background(cs.surfaceContainer).padding(start = 8.dp, end = 4.dp, top = 3.dp, bottom = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(ChannelGlyphs.File, null, tint = cs.onSurfaceVariant, modifier = Modifier.size(13.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(f.name, fontSize = 11.5.sp, color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                        Icon(ChannelGlyphs.Close, localized(Str.chagent_remove), tint = cs.onSurfaceVariant, modifier = Modifier.size(16.dp).clip(CircleShape).clickable { files.removeAll { it.first == f } })
                    }
                }
            }
        }
        // WhatsApp Business: past the customer's 24-hour window only an approved template can go out.
        // In an "anyone" room the window is the conversation's the reply goes into (the quoted message's, else the
        // newest customer message's); elsewhere the room's.
        val target = vs.replyTo ?: page.messages.lastOrNull { !it.from.owner && !it.from.agent }?.id
        val window = target?.let { page.windows[it] } ?: page.window
        val windowClosed = account?.how == "business_api" && window != null &&
            (dev.supermux.chat.parseChatTs(window.open_until) ?: Long.MAX_VALUE) < kotlin.time.Clock.System.now().toEpochMilliseconds()
        // While it is open, say when the window closes (the last few hours matter most).
        val leftMs = window?.let { w -> dev.supermux.chat.parseChatTs(w.open_until)?.let { it - kotlin.time.Clock.System.now().toEpochMilliseconds() } }
        if (account?.how == "business_api" && !windowClosed && leftMs != null && leftMs > 0) {
            val hours = ((leftMs + 3_599_999) / 3_600_000).toInt()
            Row(Modifier.padding(bottom = 6.dp).testTag("composer_window"), verticalAlignment = Alignment.CenterVertically) {
                Icon(ChannelGlyphs.Clock, null, tint = if (hours <= 3) warn else cs.onSurfaceVariant, modifier = Modifier.size(13.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    dev.supermux.ui.i18n.localizedPlural(dev.supermux.ui.i18n.Plurals.chagent_window_closes_in, hours, hours),
                    fontSize = 11.5.sp, color = if (hours <= 3) warn else cs.onSurfaceVariant,
                )
            }
        }
        if (windowClosed) {
            TemplateComposer(room, account, page, vs, repo, palette)
        } else Row(verticalAlignment = Alignment.CenterVertically) {
            val canAttach = canAttachOn(account) && vs.editing == null
            Box(
                Modifier.size(36.dp).clip(CircleShape)
                    .then(if (canAttach) Modifier.clickable { scope.launch { platform.pickFiles(PickKind.Any, "channels:${room.id}").forEach { files.add(it to null) } } }.pointerHoverIcon(PointerIcon.Hand) else Modifier)
                    .testTag("composer_attach"),
                contentAlignment = Alignment.Center,
            ) { Icon(ChannelGlyphs.Attach, localized(Str.chagent_attach), tint = cs.onSurfaceVariant.copy(alpha = if (canAttach) 1f else 0.4f), modifier = Modifier.size(18.dp)) }
            Spacer(Modifier.width(6.dp))
            val fieldShape = RoundedCornerShape(if (boxy) 8.dp else 19.dp)
            val light = cs.surface.luminanceIsLight()
            Box(
                Modifier.weight(1f).heightIn(min = 38.dp)
                    .clip(fieldShape)
                    .background(if (light) cs.surfaceContainerLowest else cs.surfaceContainer)
                    .border(1.dp, cs.outlineVariant, fieldShape)
                    .padding(horizontal = 14.dp, vertical = 9.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (vs.text.isEmpty()) {
                    Text(
                        when (skin) {
                            RoomSkin.Email -> localized(Str.chagent_cmp_reply_to, page.messages.lastOrNull { !it.from.owner }?.from?.name ?: room.name)
                            RoomSkin.Slack -> localized(Str.chagent_cmp_message_room, room.name)
                            else -> localized(Str.chagent_cmp_message)
                        },
                        fontSize = 13.5.sp, color = cs.onSurfaceVariant, maxLines = 1,
                    )
                }
                // The field keeps its own cursor; text set from outside (Edit loads a draft or a message) puts the
                // cursor at its end, so typing continues the text instead of going in front of it.
                var field by remember(room.id) { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(vs.text)) }
                if (field.text != vs.text) field = androidx.compose.ui.text.input.TextFieldValue(vs.text, androidx.compose.ui.text.TextRange(vs.text.length))
                BasicTextField(
                    value = field,
                    onValueChange = { field = it; vs.text = it.text; vs.error = null },
                    textStyle = TextStyle(fontSize = 13.5.sp, color = cs.onSurface),
                    cursorBrush = SolidColor(palette.accent),
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth()
                        .onPreviewKeyEvent { e ->
                            // Enter sends, Shift+Enter is a new line (a hardware keyboard; a phone's return is a new line).
                            if (!phone && e.type == KeyEventType.KeyDown && e.key == Key.Enter && !e.isShiftPressed) { send(); true }
                            else if (e.type == KeyEventType.KeyDown && e.key == Key.Escape && (vs.editing != null || vs.replyTo != null)) { vs.cancel(); true }
                            else false
                        }
                        .testTag("composer_input"),
                )
            }
            Spacer(Modifier.width(6.dp))
            val ready = (vs.text.isNotBlank() || files.isNotEmpty()) && !sending
            Box(
                Modifier.size(36.dp).clip(if (boxy) RoundedCornerShape(8.dp) else CircleShape)
                    .background(palette.accent.copy(alpha = if (ready) 1f else 0.45f))
                    .clickable(enabled = ready) { send() }
                    .pointerHoverIcon(PointerIcon.Hand)
                    .testTag("composer_send"),
                contentAlignment = Alignment.Center,
            ) { Icon(ChannelGlyphs.Send, localized(Str.chagent_send), tint = Color.White, modifier = Modifier.size(18.dp)) }
        }
        vs.error?.let { e ->
            Text(localized(Str.chagent_refused, e), fontSize = 11.5.sp, color = cs.error, modifier = Modifier.padding(top = 6.dp).testTag("composer_error"))
        }
        val acct = account != null && account.how != "linked_number" && !account.own_identity
        Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.Top) {
            Icon(if (acct) ChannelGlyphs.Shield else ChannelGlyphs.Person, null, tint = cs.onSurfaceVariant, modifier = Modifier.padding(top = 1.dp).size(12.dp))
            Spacer(Modifier.width(6.dp))
            val paid = repo.state.value.caps(room.account_id)?.paid == true
            Text(
                (if (paid) localized(Str.chagent_paid) + " " else "") + sendAsText(account, agentName, room.trigger_word),
                fontSize = 11.sp, lineHeight = 15.sp, color = cs.onSurfaceVariant, modifier = Modifier.testTag("composer_who"),
            )
        }
    }
}

/** Files can go out on this account (its connector says so; email and chats do, a broker without caps doesn't say). */
private fun canAttachOn(account: ChannelAccount?): Boolean = account != null

private fun Color.luminanceIsLight(): Boolean = (0.2126f * red + 0.7152f * green + 0.0722f * blue) > 0.5f

@Composable
private fun TargetBar(glyph: androidx.compose.ui.graphics.vector.ImageVector, title: String, text: String, titleColor: Color, rule: Color, onCancel: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(bottom = 6.dp)
            .clip(RoundedCornerShape(5.dp))
            .background(cs.onSurface.copy(alpha = 0.05f))
            .drawBehind { drawLine(rule, Offset(1.5.dp.toPx(), 0f), Offset(1.5.dp.toPx(), size.height), strokeWidth = 3.dp.toPx()) }
            .padding(start = 10.dp, end = 8.dp, top = 5.dp, bottom = 5.dp)
            .testTag("composer_target"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(glyph, null, tint = titleColor, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = titleColor, maxLines = 1)
            Text(text, fontSize = 12.5.sp, color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Icon(ChannelGlyphs.Close, localized(Str.chagent_cancel), tint = cs.onSurfaceVariant, modifier = Modifier.size(20.dp).clip(CircleShape).clickable(onClick = onCancel).padding(3.dp).testTag("composer_cancel"))
    }
}

/** The closed window's composer: pick an approved template, fill its {{n}} parameters, send. */
@Composable
private fun TemplateComposer(room: ChannelRoom, account: ChannelAccount, page: RoomPage, vs: RoomViewState, repo: ChannelsAgentRepo, palette: RoomPalette) {
    val cs = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var templates by remember(account.id) { mutableStateOf<List<dev.supermux.net.ChannelTemplate>?>(null) }
    var loaded by remember(account.id) { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(account.id) { templates = repo.templates(account.id); loaded = true }
    var picked by remember(room.id) { mutableStateOf<dev.supermux.net.ChannelTemplate?>(null) }
    val params = remember(room.id, picked) { mutableStateListOf<String>().apply { repeat(picked?.params ?: 0) { add("") } } }
    Column(Modifier.fillMaxWidth().testTag("composer_templates")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(ChannelGlyphs.Clock, null, tint = Warn, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(6.dp))
            Text(localized(Str.chagent_tpl_closed), fontSize = 12.sp, color = cs.onSurface)
        }
        Spacer(Modifier.size(6.dp))
        val list = templates
        when {
            !loaded -> Text(localized(Str.chagent_loading), fontSize = 12.sp, color = cs.onSurfaceVariant)
            list.isNullOrEmpty() -> Text(localized(Str.chagent_tpl_none), fontSize = 12.sp, color = cs.onSurfaceVariant)
            else -> androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (t in list) {
                    val on = picked == t
                    Text(
                        "${t.name} · ${t.language}", // i18n-ok: a template's own name and language code
                        fontSize = 12.sp,
                        color = if (on) OnAccent else cs.onSurface,
                        modifier = Modifier.clip(RoundedCornerShape(6.dp))
                            .then(if (on) Modifier.background(palette.accent) else Modifier.border(1.dp, cs.outlineVariant, RoundedCornerShape(6.dp)))
                            .clickable { picked = t }.pointerHoverIcon(PointerIcon.Hand)
                            .padding(horizontal = 10.dp, vertical = 5.dp).testTag("template_${t.name}"),
                    )
                }
            }
        }
        val t = picked
        if (t != null) {
            for (i in 0 until t.params) {
                Spacer(Modifier.size(6.dp))
                Box(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).border(1.dp, cs.outlineVariant, RoundedCornerShape(8.dp)).padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    if (params.getOrNull(i).isNullOrEmpty()) Text(localized(Str.chagent_tpl_param, i + 1), fontSize = 13.sp, color = cs.onSurfaceVariant)
                    BasicTextField(
                        value = params.getOrElse(i) { "" },
                        onValueChange = { v -> if (i < params.size) params[i] = v },
                        textStyle = TextStyle(fontSize = 13.sp, color = cs.onSurface),
                        cursorBrush = SolidColor(palette.accent),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("template_param_$i"),
                    )
                }
            }
            Spacer(Modifier.size(8.dp))
            val ready = params.all { it.isNotBlank() }
            ChButton(
                localized(Str.chagent_tpl_send, t.name),
                {
                    if (ready) scope.launch {
                        val r = repo.sendTemplate(room.id, t, params.toList(), vs.replyTo ?: page.messages.lastOrNull { !it.from.owner && !it.from.agent }?.id)
                        if (r is ChannelsResult.Refused) vs.error = r.message else { picked = null; vs.cancel() }
                    }
                },
                accent = ready, glyph = ChannelGlyphs.Send, tag = "template_send",
            )
        }
    }
}

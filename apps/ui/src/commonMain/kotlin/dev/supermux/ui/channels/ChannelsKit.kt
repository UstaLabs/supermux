// #183 Channels, the Agent side: the small parts the chat cards, the details and the room view share — the
// Send / Edit / Drop buttons, the "where it came from" line, the stranger's request card, a panel's header — all
// from our kit's tokens (no Material defaults), the prototype's sizes.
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.supermux.proto.ChannelRequest
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.localized
import dev.supermux.ui.theme.LocalSemantics
import kotlinx.coroutines.launch

internal val Warn: Color @Composable get() = LocalSemantics.current.warning

/** Text on the accent (the prototype's `--sc-lowest` on `--primary`). */
internal val OnAccent: Color @Composable get() = MaterialTheme.colorScheme.surface

/** A small kit button: [accent] is the filled one (Send, Let them in). */
@Composable
internal fun ChButton(
    text: String,
    onClick: () -> Unit,
    accent: Boolean = false,
    glyph: ImageVector? = null,
    tag: String? = null,
    height: Dp = 28.dp,
) {
    val cs = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(6.dp)
    Row(
        Modifier
            .heightIn(min = height)
            .clip(shape)
            .then(if (accent) Modifier.background(cs.primary) else Modifier.border(1.dp, cs.outlineVariant, shape))
            .clickable(onClick = onClick)
            .pointerHoverIcon(PointerIcon.Hand)
            .padding(horizontal = 10.dp)
            .then(if (tag != null) Modifier.testTag(tag) else Modifier),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (glyph != null) {
            Icon(glyph, null, tint = if (accent) OnAccent else cs.onSurface, modifier = Modifier.size(13.dp))
            Spacer(Modifier.width(5.dp))
        }
        Text(text, fontSize = 12.sp, color = if (accent) OnAccent else cs.onSurface, maxLines = 1)
    }
}

/** Send · Edit · Drop for an Agent's waiting draft. */
@Composable
internal fun DraftButtons(onSend: () -> Unit, onEdit: () -> Unit, onDrop: () -> Unit, tagPrefix: String, modifier: Modifier = Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        ChButton(localized(Str.chagent_send), onSend, accent = true, glyph = ChannelGlyphs.Send, tag = "${tagPrefix}_send")
        ChButton(localized(Str.chagent_edit), onEdit, tag = "${tagPrefix}_edit")
        ChButton(localized(Str.chagent_drop), onDrop, tag = "${tagPrefix}_drop")
    }
}

/** The line a room card starts with: the service, the room, its account, and "Open room ›". */
@Composable
internal fun OriginLine(service: String?, roomName: String, accountTitle: String, extra: (@Composable () -> Unit)? = null, address: String? = null, onOpen: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)).clickable(onClick = onOpen).pointerHoverIcon(PointerIcon.Hand).padding(bottom = 6.dp).testTag("room_card_origin"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The room, its account and any extra hug the left in the space left over; "Open room ›" keeps the right edge.
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            ServiceTile(service, 14.dp, address = address)
            Spacer(Modifier.width(6.dp))
            Text(roomName, fontSize = 11.5.sp, fontWeight = FontWeight.Medium, color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            if (accountTitle.isNotEmpty()) {
                Spacer(Modifier.width(6.dp))
                Text(accountTitle, fontSize = 11.5.sp, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            }
            if (extra != null) {
                Spacer(Modifier.width(6.dp))
                extra()
            }
        }
        Spacer(Modifier.width(8.dp))
        Text(localized(Str.chagent_open_room), fontSize = 11.5.sp, color = cs.primary, maxLines = 1)
        Icon(ChannelGlyphs.Chevron, null, tint = cs.primary, modifier = Modifier.size(12.dp))
    }
}

/** A small glyph and words, as one inline status ("Draft · waiting for you"). */
@Composable
internal fun GlyphLabel(glyph: ImageVector, text: String, color: Color, size: Dp = 13.dp, fontSize: Float = 11.5f, weight: FontWeight = FontWeight.Medium, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Icon(glyph, null, tint = color, modifier = Modifier.size(size))
        Spacer(Modifier.width(5.dp))
        Text(text, fontSize = fontSize.sp, fontWeight = weight, color = color, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
    }
}

/** A panel's header: back (phone) or close (beside the chat), a title and a subtitle, and an optional action. */
@Composable
internal fun PanelHeader(
    title: String,
    subtitle: String?,
    phone: Boolean,
    onBack: () -> Unit,
    background: Color,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().background(background).padding(start = 8.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(30.dp).clip(RoundedCornerShape(7.dp)).clickable(onClick = onBack).pointerHoverIcon(PointerIcon.Hand).testTag("channels_panel_back"),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (phone) ChannelGlyphs.Back else ChannelGlyphs.Close,
                contentDescription = localized(if (phone) Str.chagent_back else Str.chagent_close),
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
        Spacer(Modifier.width(10.dp))
        if (leading != null) {
            leading()
            Spacer(Modifier.width(10.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!subtitle.isNullOrEmpty()) {
                Text(subtitle, fontSize = 11.5.sp, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        trailing?.invoke()
    }
}

/**
 * A stranger who wrote to a bot or business account (round 5): where they would land, Let them in → <Agent> and
 * Ignore. Only the owner sees it; the Agent never reads their message first. [compact] is the details' version.
 */
@Composable
internal fun RequestCard(q: ChannelRequest, state: AgentChannels, repo: ChannelsAgentRepo, agentNameOf: (String) -> String, compact: Boolean, onError: (String) -> Unit) {
    val cs = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val acct = state.account(q.account_id)
    val landsAgent = state.landsAgent(q)
    val channelsUi = LocalChannelsUi.current
    val landsName = landsAgent?.let(agentNameOf)
    val landsRoom = q.lands?.room_id?.let { state.room(it) }
    val shape = RoundedCornerShape(10.dp)
    when (q.state) {
        "approved", "ignored" -> {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(9.dp)).background(cs.onSurface.copy(alpha = 0.05f)).padding(horizontal = 10.dp, vertical = 8.dp).testTag("request_done_${q.id}"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(if (q.state == "approved") ChannelGlyphs.Check else ChannelGlyphs.Close, null, tint = cs.onSurfaceVariant, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(7.dp))
                Text(
                    if (q.state == "approved") localized(Str.chagent_req_done_in, q.sender.name) else localized(Str.chagent_req_done_ignored, q.sender.name),
                    fontSize = 12.5.sp, color = cs.onSurfaceVariant,
                )
            }
            return
        }
    }
    Column(
        Modifier.fillMaxWidth()
            .clip(shape)
            .background(cs.primary.copy(alpha = 0.07f))
            .border(1.dp, cs.primary.copy(alpha = 0.45f).compositeOver(cs.outlineVariant), shape)
            .padding(horizontal = if (compact) 10.dp else 12.dp, vertical = if (compact) 9.dp else 10.dp)
            .testTag("request_card_${q.id}"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(ChannelGlyphs.Hand, null, tint = cs.primary, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(7.dp))
            Text(q.sender.name, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = cs.onSurface)
            Spacer(Modifier.width(7.dp))
            Text(
                localized(Str.chagent_req_wants, acct?.label.orEmpty(), acct?.address_masked.orEmpty()),
                fontSize = 12.sp, color = cs.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
        val indent = Modifier.padding(start = 23.dp)
        Column(indent.padding(top = 6.dp)) {
            Text("“${q.first_text}”", fontSize = 13.5.sp, lineHeight = 19.sp, color = cs.onSurface) // i18n-ok: quotes around their words
            val mins = q.code_expires_at?.let { iso -> dev.supermux.chat.parseChatTs(iso) }?.let { ((it - kotlin.time.Clock.System.now().toEpochMilliseconds()) / 60_000L).toInt().coerceAtLeast(0) }
            Text(
                if (mins != null) localized(Str.chagent_req_code_expires, q.code, mins) else localized(Str.chagent_req_code, q.code),
                fontSize = 11.sp, color = cs.onSurfaceVariant,
            )
        }
        Row(indent.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            ServiceTile(acct?.service, 14.dp, how = acct?.how, address = acct?.address_masked)
            Spacer(Modifier.width(6.dp))
            val line = when {
                landsRoom != null && landsName != null -> localized(Str.chagent_req_lands_room, landsRoom.name, landsName, shortMode(landsRoom))
                landsName != null -> localized(Str.chagent_req_lands_new, landsName)
                else -> localized(Str.chagent_req_lands_none)
            }
            Text(line, fontSize = 12.sp, color = cs.onSurface)
        }
        Row(indent.padding(top = 9.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ChButton(
                if (landsName != null) localized(Str.chagent_req_let_in_to, landsName) else localized(Str.chagent_req_let_in),
                {
                    // No Agent yet: the owner picks one where requests are let in (Settings ▸ Channels' picker).
                    if (landsAgent == null) {
                        val openAt = channelsUi?.openRequest
                        if (openAt != null) openAt(q.id) else channelsUi?.openSettings?.invoke()
                    }
                    else scope.launch { (repo.approveRequest(q.id) as? ChannelsResult.Refused)?.let { onError(it.message) } }
                },
                accent = true, glyph = ChannelGlyphs.Check, tag = "request_let_in",
            )
            ChButton(
                localized(Str.chagent_req_ignore),
                { scope.launch { (repo.ignoreRequest(q.id) as? ChannelsResult.Refused)?.let { onError(it.message) } } },
                tag = "request_ignore",
            )
        }
        if (!compact) {
            Row(indent.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(ChannelGlyphs.Lock, null, tint = cs.onSurfaceVariant, modifier = Modifier.size(11.dp))
                Spacer(Modifier.width(5.dp))
                Text(localized(Str.chagent_req_note, landsName ?: localized(Str.chagent_no_agent)), fontSize = 11.sp, color = cs.onSurfaceVariant)
            }
        }
    }
}

private fun Color.compositeOver(bg: Color): Color {
    val a = alpha
    return Color(red * a + bg.red * (1 - a), green * a + bg.green * (1 - a), blue * a + bg.blue * (1 - a), 1f)
}

/** A dashed outline (a draft: not on the service yet), as the prototype's `1.5px dashed`. */
internal fun Modifier.dashedBorder(color: Color, shape: androidx.compose.ui.graphics.Shape, width: Dp = 1.5.dp, dash: Dp = 5.dp): Modifier =
    drawWithContent {
        drawContent()
        val outline = shape.createOutline(size, layoutDirection, this)
        val path = androidx.compose.ui.graphics.Path().apply { addOutline(outline) }
        drawPath(
            path, color,
            style = androidx.compose.ui.graphics.drawscope.Stroke(
                width = width.toPx(),
                pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(dash.toPx(), (dash * 0.7f).toPx())),
            ),
        )
    }

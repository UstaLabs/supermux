// #183 Channels, the Agent side, approach D: an Agent's details, opened from its name like a contact's info in a
// messenger — its rooms by account (with any stranger asking in), the next summaries, and "Connect a room". With no
// rooms it says so and offers the first one; nothing about rooms shows anywhere else then.
package dev.supermux.ui.channels

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.supermux.proto.ChannelRoom
import dev.supermux.proto.RoomKind
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.localized
import dev.supermux.ui.i18n.uppercaseInAppLanguage
import dev.supermux.ui.session.AgentAvatar

fun roomKindGlyph(r: ChannelRoom): ImageVector = when (r.kindOf) {
    RoomKind.Group -> ChannelGlyphs.Group
    RoomKind.Label -> ChannelGlyphs.Tag
    RoomKind.Anyone -> ChannelGlyphs.Users
    else -> ChannelGlyphs.Chat
}

@Composable
internal fun AgentDetailsPanel(
    sessionId: String,
    agentName: String,
    subtitle: String,
    repo: ChannelsAgentRepo,
    ui: ChannelsUi,
    phone: Boolean,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val state by repo.state.collectAsState()
    val rooms = state.roomsOf(sessionId)
    val drafts = state.draftCountOf(sessionId)
    val requests = state.requestsFor(sessionId)
    val shape = if (phone) RoundedCornerShape(0.dp) else RoundedCornerShape(10.dp)
    Column(
        modifier
            .clip(shape)
            .background(cs.surfaceContainerLow)
            .then(if (phone) Modifier else Modifier.background(cs.surfaceContainerLow))
            .testTag("agent_details"),
    ) {
        PanelHeader(localized(Str.chagent_details_title), null, phone, onBack = { ui.close(sessionId) }, background = cs.surfaceContainer)
        HorizontalDivider(color = cs.outlineVariant)
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 8.dp), contentPadding = androidx.compose.foundation.layout.PaddingValues(top = 6.dp, bottom = 20.dp)) {
            item("hero") {
                Column(Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    AgentAvatar(name = agentName, online = true, working = false, size = 72)
                    Spacer(Modifier.height(10.dp))
                    Text(agentName, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = cs.onSurface)
                    if (subtitle.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        Text(subtitle, fontSize = 12.sp, color = cs.onSurfaceVariant, textAlign = TextAlign.Center)
                    }
                }
            }
            item("rooms_head") { SectionHead(localized(Str.chagent_rooms), if (rooms.isNotEmpty()) roomsSummary(rooms.size, drafts) else null) }
            item("rooms") {
                RoomList(sessionId, agentName, rooms, requests, state, repo, ui, selected = null)
            }
            val sums = rooms.filter { it.looksOf == dev.supermux.proto.RoomLooks.Schedule }
                .flatMap { r -> r.summary_at.map { at -> at to r } }
                .sortedBy { it.first }
            if (sums.isNotEmpty()) {
                item("sums_head") { SectionHead(localized(Str.chagent_next_summaries), null) }
                items(sums.size, key = { "sum_$it" }) { i ->
                    val (at, r) = sums[i]
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(7.dp)).clickable { ui.openRoom(sessionId, r.id) }.padding(horizontal = 8.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(ChannelGlyphs.Clock, null, tint = cs.onSurfaceVariant, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(10.dp))
                        Text(at, fontSize = 13.sp, color = cs.onSurfaceVariant, modifier = Modifier.width(50.dp))
                        Text(r.name, fontSize = 13.sp, color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            // About: the Agent's notifications (where the broker has them). Its memory has no count to show yet.
            item("about") {
                val notifyItem = dev.supermux.ui.notify.notifyItemOrNull(dev.supermux.ui.notify.NotifyTarget(sessionId, agent = true))
                val notifyCtl = dev.supermux.ui.notify.LocalNotifyControls.current
                if (notifyItem != null) {
                    SectionHead(localized(Str.chagent_about), null)
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(7.dp))
                            .then(if (notifyCtl?.openSettings != null) Modifier.clickable { notifyCtl.openSettings.invoke() } else Modifier)
                            .padding(horizontal = 8.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(ChannelGlyphs.Bell, null, tint = cs.onSurfaceVariant, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(10.dp))
                        Text(localized(Str.chagent_notifications), fontSize = 13.sp, color = cs.onSurfaceVariant)
                        Spacer(Modifier.width(10.dp))
                        Text(dev.supermux.ui.notify.notifyValueWord(notifyItem), fontSize = 13.sp, color = cs.onSurface)
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionHead(title: String, trailing: String?) {
    val cs = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 16.dp, bottom = 2.dp)) {
        HorizontalDivider(color = cs.outlineVariant)
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title.uppercaseInAppLanguage(), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.3.sp, color = cs.onSurfaceVariant)
            Spacer(Modifier.weight(1f))
            if (trailing != null) Text(trailing, fontSize = 12.sp, color = cs.onSurfaceVariant)
        }
    }
}

/** An Agent's rooms grouped by account, the requests that would reach it on top, and "Connect a room". */
@Composable
internal fun RoomList(
    sessionId: String,
    agentName: String,
    rooms: List<ChannelRoom>,
    requests: List<dev.supermux.proto.ChannelRequest>,
    state: AgentChannels,
    repo: ChannelsAgentRepo,
    ui: ChannelsUi,
    selected: String?,
) {
    val cs = MaterialTheme.colorScheme
    if (rooms.isEmpty() && requests.isEmpty()) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 12.dp).testTag("rooms_empty"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(localized(Str.chagent_empty_title), fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = cs.onSurface)
            Text(localized(Str.chagent_empty_body, agentName), fontSize = 12.5.sp, lineHeight = 18.sp, color = cs.onSurfaceVariant)
            if (ui.openSettings != null) {
                Spacer(Modifier.height(4.dp))
                ChButton(localized(Str.chagent_connect), { ui.openSettings.invoke() }, accent = true, glyph = ChannelGlyphs.Plus, tag = "rooms_connect")
            }
        }
        return
    }
    Column(Modifier.fillMaxWidth()) {
        for (q in requests) {
            Box(Modifier.padding(top = 6.dp, bottom = 4.dp)) {
                RequestCard(q, state, repo, agentNameOf = { if (it == sessionId) agentName else it }, compact = true, onError = {})
            }
        }
        val byAccount = rooms.groupBy { it.account_id }
        for ((accountId, list) in byAccount) {
            val a = state.account(accountId)
            Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 10.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                ServiceTile(a?.service, 14.dp, how = a?.how, address = a?.address_masked)
                Spacer(Modifier.width(6.dp))
                Text(accountTitle(a).uppercaseInAppLanguage(), fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.3.sp, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            for (r in list) {
                val n = state.draftsIn(r.id).size
                Row(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(7.dp))
                        .then(if (selected == r.id) Modifier.background(cs.onSurface.copy(alpha = 0.06f)) else Modifier)
                        .clickable { ui.openRoom(sessionId, r.id) }
                        .pointerHoverIcon(PointerIcon.Hand)
                        .padding(horizontal = 8.dp, vertical = 7.dp)
                        .testTag("room_row_${r.id}"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(roomKindGlyph(r), null, tint = cs.onSurfaceVariant, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(r.name, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(shortMode(r), fontSize = 11.5.sp, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (n > 0) {
                        DraftBadge(n)
                        Spacer(Modifier.width(6.dp))
                    }
                    Icon(ChannelGlyphs.Chevron, null, tint = cs.onSurfaceVariant, modifier = Modifier.size(14.dp))
                }
            }
        }
        if (ui.openSettings != null) {
            Row(
                Modifier.clip(RoundedCornerShape(6.dp)).clickable { ui.openSettings.invoke() }.pointerHoverIcon(PointerIcon.Hand).padding(start = 8.dp, end = 8.dp, top = 10.dp, bottom = 4.dp).testTag("rooms_connect"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(ChannelGlyphs.Plus, null, tint = cs.primary, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(6.dp))
                Text(localized(Str.chagent_connect), fontSize = 12.5.sp, color = cs.primary)
            }
        }
    }
}

/** "1 draft": the amber pill on a room row and beside the Agent's name. */
@Composable
internal fun DraftBadge(n: Int) {
    WaitingPill(dev.supermux.ui.i18n.localizedPlural(dev.supermux.ui.i18n.Plurals.chagent_drafts_n, n, n))
}

@Composable
internal fun WaitingPill(text: String, modifier: Modifier = Modifier) {
    val warn = Warn
    Box(
        modifier.heightIn(min = 18.dp).clip(RoundedCornerShape(9.dp)).background(warn.copy(alpha = 0.22f)).padding(horizontal = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = warn, maxLines = 1)
    }
}

/** "1 draft · 1 request" beside the Agent's name in its chat's header; nothing when nothing waits. */
@Composable
fun AgentWaitingTag(sessionId: String, onClick: () -> Unit) {
    val repo = LocalChannelsAgent.current ?: return
    val state by repo.state.collectAsState()
    val text = waitingTag(state.draftCountOf(sessionId), state.requestsFor(sessionId).size) ?: return
    WaitingPill(
        text,
        Modifier.padding(start = 8.dp).clip(RoundedCornerShape(9.dp)).clickable(onClick = onClick).pointerHoverIcon(PointerIcon.Hand).testTag("chat_header_waiting"),
    )
}

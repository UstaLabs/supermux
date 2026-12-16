// #183 Channels, the Agent side: room turns in the Agent's ONE chat (`room_card` on a transcript entry). A message
// that woke it is a card with the room and the sender; what it sent says where and how ("Sent in Ev 🏠 · you approved
// it"), a draft carries Send · Edit · Drop, an edit shows old → new, a summary says which messages it covers, and a
// stranger's request asks to be let in. Every card opens the room at its message.
package dev.supermux.ui.channels

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.supermux.proto.DraftState
import dev.supermux.proto.LogEntry
import dev.supermux.proto.MessageState
import dev.supermux.proto.RoomCard
import dev.supermux.proto.RoomCardKind
import dev.supermux.ui.chat.MarkdownBody
import dev.supermux.ui.i18n.Plurals
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.localized
import dev.supermux.ui.i18n.localizedPlural
import kotlinx.coroutines.launch

/** Whether a transcript entry is drawn as a room card (the timeline asks before choosing a body). */
fun isRoomCard(entry: LogEntry): Boolean = entry.room_card?.kindOf != null

/**
 * A room card for [entry] in [sessionId]'s chat. The timeline draws it only for an entry [isRoomCard] says is one,
 * with a Channels source in scope; anything else keeps the timeline's usual body.
 */
@Composable
fun RoomCardRow(entry: LogEntry, sessionId: String, agentName: String, modifier: Modifier = Modifier) {
    val card = entry.room_card ?: return
    val kind = card.kindOf ?: return
    val repo = LocalChannelsAgent.current ?: return
    val ui = LocalChannelsUi.current
    val state by repo.state.collectAsState()
    val open: (String?) -> Unit = { mid -> card.room_id?.let { ui?.openRoom(sessionId, it, mid) } }
    val account = state.account(state.room(card.room_id)?.account_id)
    val roomName = card.room_name ?: state.room(card.room_id)?.name.orEmpty()
    val service = card.service ?: account?.service
    val title = accountTitle(account).ifEmpty { serviceName(service) }
    Box(modifier.fillMaxWidth().padding(vertical = 10.dp).testTag("room_card_${kind.wire}")) {
        when (kind) {
            RoomCardKind.Woke -> WokeCard(card, entry, service, roomName, title, account?.address_masked, open)
            RoomCardKind.Sent, RoomCardKind.Draft -> OutCard(card, entry, sessionId, agentName, service, roomName, state, repo, ui, open)
            RoomCardKind.DraftResult -> ResultLine(card, roomName, open)
            RoomCardKind.Edited -> EditedCard(card, entry, roomName, open)
            RoomCardKind.Summary -> SummaryCard(card, entry, service, roomName, title, account?.address_masked, open)
            RoomCardKind.Request -> {
                val q = state.requests.firstOrNull { it.id == card.request_id }
                if (q != null) {
                    RequestCard(q, state, repo, agentNameOf = { id -> if (id == sessionId) agentName else id }, compact = false, onError = {})
                } else {
                    // Decided (or gone) since: the note the broker wrote says who it was.
                    GlyphLabel(ChannelGlyphs.Hand, entry.text.orEmpty(), MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun WokeCard(card: RoomCard, entry: LogEntry, service: String?, roomName: String, title: String, address: String?, open: (String?) -> Unit) {
    val cs = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(10.dp)
    Box(Modifier.fillMaxWidth().padding(start = 64.dp)) {
        Column(
            Modifier.fillMaxWidth().clip(shape).background(cs.surfaceContainer.copy(alpha = 0.55f)).border(1.dp, cs.outlineVariant, shape).padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            OriginLine(service, roomName, title, address = address) { open(null) }
            val mid = card.message_ids.lastOrNull()
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)).clickable { open(mid) }.pointerHoverIcon(PointerIcon.Hand),
                verticalAlignment = Alignment.Top,
            ) {
                Text(card.from.orEmpty(), fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = cs.onSurface)
                Spacer(Modifier.width(8.dp))
                Text(mentionText(card.text.orEmpty(), service, null), fontSize = 13.5.sp, lineHeight = 19.sp, color = cs.onSurface, modifier = Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                Text(clockOf(entry.ts), fontSize = 11.sp, color = cs.onSurfaceVariant, maxLines = 1, softWrap = false)
            }
            if (card.message_ids.size > 1) {
                Text(localizedPlural(Plurals.chagent_more_messages, card.message_ids.size - 1, card.message_ids.size - 1), fontSize = 11.5.sp, color = cs.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
            }
        }
    }
}

@Composable
private fun OutCard(
    card: RoomCard, entry: LogEntry, sessionId: String, agentName: String, service: String?, roomName: String,
    state: AgentChannels, repo: ChannelsAgentRepo, ui: ChannelsUi?, open: (String?) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val warn = Warn
    val scope = rememberCoroutineScope()
    val draft = card.draft_id?.let { state.draft(it) }
    // A draft card whose draft is no longer waiting: what became of it, read from the room when it is loaded.
    val roomMsg = card.room_id?.let { rid ->
        val page by repo.page(rid).collectAsState()
        page.messages.firstOrNull { (card.draft_id != null && it.draft_id == card.draft_id) || (card.message_id != null && it.id == card.message_id) }
    }
    if (card.kindOf == RoomCardKind.Draft && draft == null && roomMsg == null) {
        card.room_id?.let { rid -> LaunchedEffect(rid) { repo.open(rid) } }
    }
    val waiting = card.kindOf == RoomCardKind.Draft && draft?.stateOf == DraftState.Waiting
    val st = roomMsg?.stateOf
    val dropped = !waiting && card.kindOf == RoomCardKind.Draft && (st == MessageState.Dropped || st == MessageState.Expired || st == MessageState.Withdrawn)
    val sentNow = card.kindOf == RoomCardKind.Sent || (!waiting && st == MessageState.Sent)
    // Approved: the owner sent it (a draft only ever goes out that way).
    val approved = card.approved_by_owner || card.kindOf == RoomCardKind.Draft || roomMsg?.draft_id != null ||
        (roomMsg?.sent_by?.get("kind")?.toString()?.trim('"') == "owner")
    val text = draft?.text ?: roomMsg?.text ?: card.text.orEmpty()
    val signs = state.account(state.room(card.room_id)?.account_id)?.sign_replies ?: true
    Column(Modifier.fillMaxWidth().padding(end = 48.dp)) {
        Column(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(4.dp))
                .clickable { open(card.message_id ?: roomMsg?.id) }
                .pointerHoverIcon(PointerIcon.Hand)
                .drawBehind { drawLine(if (dropped) cs.outline else cs.primary, Offset(1.dp.toPx(), 0f), Offset(1.dp.toPx(), size.height), strokeWidth = 2.dp.toPx()) }
                .padding(start = 14.dp, top = 2.dp, bottom = 2.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val lm = Modifier.weight(1f, fill = false)
                when {
                    waiting -> GlyphLabel(ChannelGlyphs.Hand, localized(Str.chagent_st_draft), warn, modifier = lm)
                    dropped -> GlyphLabel(ChannelGlyphs.Close, if (st == MessageState.Expired) localized(Str.chagent_ann_expired) else localized(Str.chagent_st_dropped), cs.onSurfaceVariant, modifier = lm)
                    sentNow -> GlyphLabel(ChannelGlyphs.Send, localized(Str.chagent_st_sent, roomName, if (approved) localized(Str.chagent_how_approved) else localized(Str.chagent_how_own)), cs.primary, modifier = lm)
                    else -> GlyphLabel(ChannelGlyphs.Hand, localized(Str.chagent_st_closed), cs.onSurfaceVariant, modifier = lm)
                }
                Spacer(Modifier.width(8.dp))
                Text(clockOf(entry.ts), fontSize = 11.sp, color = cs.onSurfaceVariant, maxLines = 1, softWrap = false)
            }
            Spacer(Modifier.size(3.dp))
            Text(
                buildAnnotatedString {
                    withStyle(SpanStyle(textDecoration = if (dropped) TextDecoration.LineThrough else null)) { append(text) }
                    if (signs && !dropped) withStyle(SpanStyle(color = cs.onSurfaceVariant, fontStyle = androidx.compose.ui.text.font.FontStyle.Italic)) { append(localized(Str.chagent_sig, agentName)) }
                },
                fontSize = 14.sp, lineHeight = 20.sp, color = if (dropped) cs.onSurface.copy(alpha = 0.6f) else cs.onSurface,
            )
        }
        if (waiting && draft != null) {
            DraftButtons(
                onSend = { scope.launch { repo.sendDraft(draft.id) } },
                onEdit = { card.room_id?.let { rid -> ui?.editDraft(sessionId, rid, draft.id) } },
                onDrop = { scope.launch { repo.dropDraft(draft.id) } },
                tagPrefix = "card_draft",
                modifier = Modifier.padding(start = 14.dp, top = 8.dp),
            )
        }
    }
}

@Composable
private fun ResultLine(card: RoomCard, roomName: String, open: (String?) -> Unit) {
    val cs = MaterialTheme.colorScheme
    val (glyph, text) = when (card.outcome) {
        "sent" -> ChannelGlyphs.Send to localized(Str.chagent_st_sent, roomName, if (card.edited_text != null) localized(Str.chagent_how_edited) else localized(Str.chagent_how_approved))
        "dropped" -> ChannelGlyphs.Close to localized(Str.chagent_st_dropped)
        "expired" -> ChannelGlyphs.Clock to localized(Str.chagent_ann_expired)
        else -> ChannelGlyphs.Warn to localized(Str.chagent_ann_failed, card.reason.orEmpty())
    }
    GlyphLabel(
        glyph, text, if (card.outcome == "sent") cs.primary else cs.onSurfaceVariant,
        modifier = Modifier.clip(RoundedCornerShape(4.dp)).clickable { open(card.message_id) }.padding(start = 14.dp),
    )
}

@Composable
private fun EditedCard(card: RoomCard, entry: LogEntry, roomName: String, open: (String?) -> Unit) {
    val cs = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().padding(end = 48.dp)
            .clip(RoundedCornerShape(4.dp)).clickable { open(card.message_id) }.pointerHoverIcon(PointerIcon.Hand)
            .drawBehind { drawLine(cs.primary, Offset(1.dp.toPx(), 0f), Offset(1.dp.toPx(), size.height), strokeWidth = 2.dp.toPx()) }
            .padding(start = 14.dp, top = 2.dp, bottom = 2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            GlyphLabel(ChannelGlyphs.Edit, localized(Str.chagent_edited_in, roomName), cs.primary, modifier = Modifier.weight(1f, fill = false))
            Spacer(Modifier.width(8.dp))
            Text(clockOf(entry.ts), fontSize = 11.sp, color = cs.onSurfaceVariant, maxLines = 1, softWrap = false)
        }
        Spacer(Modifier.size(3.dp))
        Text(
            buildAnnotatedString {
                withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough, color = cs.onSurfaceVariant)) { append(card.old_text.orEmpty()) }
                append(" → ") // i18n-ok: an arrow
                append(card.new_text.orEmpty())
            },
            fontSize = 14.sp, lineHeight = 20.sp, color = cs.onSurface,
        )
    }
}

@Composable
private fun SummaryCard(card: RoomCard, entry: LogEntry, service: String?, roomName: String, title: String, address: String?, open: (String?) -> Unit) {
    val cs = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(end = 48.dp)) {
        OriginLine(service, roomName, title, address = address, extra = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(ChannelGlyphs.Clock, null, tint = cs.onSurfaceVariant, modifier = Modifier.size(12.dp))
                Spacer(Modifier.width(3.dp))
                Text(localized(Str.chagent_summary_at, clockOf(entry.ts)), fontSize = 11.5.sp, color = cs.onSurfaceVariant, maxLines = 1)
            }
        }) { open(null) }
        // The broker puts the card on the summary's wake (inbound, "Summary due · …"): the Agent's summary is its
        // next reply, drawn as usual. An outbound one carries the summary itself.
        val text = entry.text.orEmpty().takeIf { entry.direction != "inbound" }
        if (!text.isNullOrBlank()) MarkdownBody(text)
        val n = card.message_count.takeIf { it > 0 } ?: card.message_ids.size
        if (n > 0) {
            Text(
                localizedPlural(Plurals.chagent_see_messages, n, n),
                fontSize = 12.sp, color = cs.primary,
                modifier = Modifier.padding(top = 4.dp).clip(RoundedCornerShape(4.dp)).clickable { open(card.message_ids.firstOrNull()) }.pointerHoverIcon(PointerIcon.Hand).testTag("room_card_see_messages"),
            )
        }
    }
}

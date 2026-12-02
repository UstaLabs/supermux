// A stranger who wrote to a bot or business number (#79 round 5, the prototype's reqCard): who, on which account,
// their first message with the code they were given, where they land if let in, and Let them in / Ignore. Only the
// owner sees it; the Agent has not read their message. Settings ▸ Channels shows it above the accounts.
package dev.supermux.ui.settings.channels

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlin.time.Clock
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.supermux.proto.ChannelRequest
import dev.supermux.proto.ChannelsSnapshot
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.localized
import dev.supermux.ui.settings.kit.KitGhostButton
import dev.supermux.ui.settings.kit.KitGlyphs
import dev.supermux.ui.settings.kit.KitTextAction
import dev.supermux.ui.settings.kit.kitColors
import kotlinx.coroutines.delay

/** A request the owner decided while the page was open: it stays as one quiet line. */
data class DecidedRequest(val id: String, val who: String, val letIn: Boolean, val landing: RequestLanding?)

/** The wall clock, ticking each minute while shown (the code's "expires in 58 min"). */
@Composable
private fun rememberMinuteClock(ticking: Boolean): Long {
    var now by remember { mutableLongStateOf(Clock.System.now().toEpochMilliseconds()) }
    LaunchedEffect(ticking) {
        while (ticking) {
            delay(30_000)
            now = Clock.System.now().toEpochMilliseconds()
        }
    }
    return now
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RequestCard(
    snap: ChannelsSnapshot,
    q: ChannelRequest,
    dir: AgentDirectory,
    compact: Boolean,
    onLetIn: (RequestLanding) -> Unit,
    onIgnore: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = kitColors()
    val account = snap.accounts.firstOrNull { it.id == q.account_id }
    val landing = snap.landingOf(q)
    val agentId = landing.agent()
    val agentName = agentId?.let { dir.name(it) }
    val shape = RoundedCornerShape(10.dp)
    val tint = c.accent.copy(alpha = 0.07f).compositeOver(c.pane)
    val edge = c.accent.copy(alpha = 0.45f).compositeOver(c.line)
    Column(
        modifier.fillMaxWidth().clip(shape).background(tint).border(1.dp, edge, shape)
            .padding(horizontal = if (compact) 10.dp else 12.dp, vertical = if (compact) 9.dp else 10.dp)
            .testTag("channels_request_${q.id}"),
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(ChannelGlyphs.Hand, contentDescription = null, tint = c.accent, modifier = Modifier.size(16.dp))
            Text(q.sender.name, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = c.text)
            if (account != null) {
                Text(localized(Str.ch_req_wants, account.label, account.address_masked), fontSize = 12.sp, color = c.dim)
            }
        }
        val inset = Modifier.padding(start = 23.dp)
        Column(inset.padding(top = 6.dp)) {
            Text("“${q.first_text}”", fontSize = 13.5.sp, lineHeight = 19.sp, color = c.text, modifier = Modifier.testTag("channels_request_text"))
            val left = minutesLeft(q.code_expires_at, rememberMinuteClock(ticking = q.code_expires_at != null))
            Text(
                when {
                    left == null -> localized(Str.ch_req_code, q.code, "—").substringBefore(" ·")
                    left <= 0 -> localized(Str.ch_req_code_expired, q.code)
                    else -> localized(Str.ch_req_code, q.code, localized(Str.ch_min, left))
                },
                fontSize = 11.sp, color = c.dim,
            )
        }
        Row(inset.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (account != null) ServiceTile(account, 14.dp)
            Text(
                when (landing) {
                    is RequestLanding.InRoom -> localized(Str.ch_req_lands_room, landing.room.name, dir.name(landing.room.agent), landing.room.summaryLine())
                    is RequestLanding.NewDirect -> localized(Str.ch_req_lands_new, dir.name(landing.agent))
                    RequestLanding.Nowhere -> localized(Str.ch_req_lands_pick)
                },
                fontSize = 12.sp, color = c.text,
            )
        }
        FlowRow(
            inset.padding(top = 9.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            AccentButton(
                if (agentName != null) localized(Str.ch_req_let_in_to, agentName) else localized(Str.ch_req_let_in),
                { onLetIn(landing) },
                Modifier.testTag("channels_request_let_in"),
                leading = KitGlyphs.Check,
                tall = false,
            )
            KitGhostButton(localized(Str.ch_req_ignore), onIgnore, Modifier.testTag("channels_request_ignore"))
        }
        if (!compact) {
            Row(inset.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Icon(KitGlyphs.Lock, contentDescription = null, tint = c.dim, modifier = Modifier.size(11.dp))
                Text(if (agentName != null) localized(Str.ch_req_note, agentName) else localized(Str.ch_req_note_unpicked), fontSize = 11.sp, color = c.dim)
            }
        }
    }
}

/** `.rq-done`: "You let Deniz in · …  Open room ›" or "You ignored Deniz. They weren't told." */
@Composable
internal fun DecidedLine(
    d: DecidedRequest,
    dir: AgentDirectory,
    onOpenAgent: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val c = kitColors()
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(9.dp)).background(c.wash).padding(horizontal = 10.dp, vertical = 8.dp)
            .testTag("channels_request_done_${d.id}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Icon(if (d.letIn) KitGlyphs.Check else KitGlyphs.Close, contentDescription = null, tint = c.dim, modifier = Modifier.size(14.dp))
        Text(
            localized(if (d.letIn) Str.ch_req_done_in else Str.ch_req_done_ignored, d.who),
            fontSize = 12.5.sp, color = c.dim, modifier = Modifier.weight(1f),
        )
        val agent = d.landing?.agent()
        if (d.letIn && agent != null && onOpenAgent != null && dir.session(agent) != null) {
            KitTextAction(localized(Str.ch_req_open_room), { onOpenAgent(agent) }, Modifier.testTag("channels_request_open_room"))
        }
    }
}

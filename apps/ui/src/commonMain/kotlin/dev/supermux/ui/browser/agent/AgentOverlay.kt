package dev.supermux.ui.browser.agent

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateFloat
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.localized
import dev.supermux.ui.settings.kit.KitGlyphs
import dev.supermux.ui.settings.kit.kitColors
import dev.supermux.webview.webViewOverlay
import kotlinx.coroutines.delay

/** #191: the colour a session acting in a tab wears (the prototype's): warm, apart from the app's accent. */
private val ACTING = Color(0xFFF2994A)
/** …and while it waits on the person (`browser ask`). */
private val WAITING = Color(0xFFE9B949)
private val ON_AGENT = Color(0xFF1A0F05)

/** The session using tab [view], or null. */
@Composable
fun agentTabOf(view: String): AgentTab? = BrowserAgents.tabs.tabs[view]

/** What the strip says the session is doing now. */
private fun nowText(now: AgentNow?): String? = now?.let {
    when (it.verb) {
        "click" -> localized(Str.browser_agent_now_click, it.target)
        "type" -> localized(Str.browser_agent_now_type, it.target)
        "select" -> localized(Str.browser_agent_now_select, it.target)
        "hover" -> localized(Str.browser_agent_now_hover, it.target)
        "read" -> localized(Str.browser_agent_now_read)
        "open" -> localized(Str.browser_agent_now_open, it.target)
        "press" -> localized(Str.browser_agent_now_press, it.target)
        "scroll" -> localized(Str.browser_agent_now_scroll)
        "wait" -> localized(Str.browser_agent_now_wait, it.target)
        "screenshot" -> localized(Str.browser_agent_now_screenshot)
        "upload" -> localized(Str.browser_agent_now_upload, it.target)
        else -> null
    }
}

/**
 * Under the address bar while a session uses the tab: "<name> is using this tab · <what> · Take over · Stop"; "is
 * asking you" while it waits; "You have the tab · <name> is paused · Hand back · Stop" once the person took it; "handed
 * this tab back" for a moment when it is done.
 */
@Composable
fun AgentStrip(view: String, touch: Boolean) {
    val tab = agentTabOf(view) ?: return
    val c = kitColors()
    if (tab.phase == AgentPhase.Done) LaunchedEffect(tab) { delay(4_000); BrowserAgents.tabs.forget(view) }
    val tint = when (tab.phase) {
        AgentPhase.Acting -> ACTING.copy(alpha = 0.20f)
        AgentPhase.Waiting -> WAITING.copy(alpha = 0.24f)
        AgentPhase.Paused -> c.text.copy(alpha = 0.07f)
        AgentPhase.Done -> c.ok.copy(alpha = 0.12f)
    }
    Row(
        Modifier.fillMaxWidth().height(if (touch) 44.dp else 36.dp).background(tint).padding(start = 12.dp, end = 8.dp).testTag("browser-agent-strip"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (tab.phase == AgentPhase.Paused) Icon(KitGlyphs.Hand, null, tint = c.text, modifier = Modifier.size(15.dp))
        else if (tab.phase == AgentPhase.Done) Icon(KitGlyphs.Check, null, tint = c.ok, modifier = Modifier.size(15.dp))
        else AgentDot(if (tab.phase == AgentPhase.Waiting) WAITING else ACTING)
        val name = tab.sessionName.ifBlank { "…" }
        val says = when (tab.phase) {
            AgentPhase.Acting -> localized(Str.browser_agent_using, name)
            AgentPhase.Waiting -> localized(Str.browser_agent_asking, name)
            AgentPhase.Paused -> if (touch) localized(Str.browser_agent_paused_short) else localized(Str.browser_agent_paused, name)
            AgentPhase.Done -> localized(Str.browser_agent_handed_back, name)
        }
        Text(says, fontSize = if (touch) 14.sp else 12.5.sp, color = c.text, fontWeight = FontWeight.Medium, maxLines = 1)
        val now = nowText(tab.now)?.takeIf { !touch && tab.phase == AgentPhase.Acting }
        if (now != null) Text("· $now", fontSize = 12.5.sp, color = c.dim, maxLines = 1, modifier = Modifier.weight(1f, fill = false)) // i18n-ok: a separator before localized text
        Spacer(Modifier.weight(1f))
        when (tab.phase) {
            // A phone's strip is narrow: Take over is its hand alone there, so Stop keeps its word.
            AgentPhase.Acting -> StripButton(if (touch) null else localized(Str.browser_agent_take_over), KitGlyphs.Hand, touch, tag = "browser-agent-take-over") { BrowserAgents.tabs.takeOver(view) }
            AgentPhase.Paused -> StripButton(localized(Str.browser_agent_hand_back), null, touch, fill = ACTING, tag = "browser-agent-hand-back") { BrowserAgents.tabs.handBack(view) }
            else -> {}
        }
        if (tab.phase != AgentPhase.Done) StripButton(localized(Str.browser_agent_stop), KitGlyphs.StopSquare, touch, text = c.danger, tag = "browser-agent-stop") { BrowserAgents.tabs.stop(view) }
    }
}

@Composable
private fun AgentDot(color: Color) {
    val pulse by rememberInfiniteTransition().animateFloat(0f, 1f, infiniteRepeatable(tween(1_600, easing = LinearEasing)))
    Canvas(Modifier.size(14.dp)) {
        drawCircle(color.copy(alpha = (1f - pulse) * 0.5f), radius = size.minDimension / 2 * (0.45f + pulse * 0.55f))
        drawCircle(color, radius = size.minDimension / 2 * 0.42f)
    }
}

@Composable
private fun StripButton(
    label: String?,
    icon: androidx.compose.ui.graphics.vector.ImageVector?,
    touch: Boolean,
    fill: Color? = null,
    text: Color? = null,
    tag: String,
    onClick: () -> Unit,
) {
    val c = kitColors()
    Row(
        Modifier
            .height(if (touch) 30.dp else 26.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(fill ?: c.text.copy(alpha = 0.08f))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp)
            .testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val ink = if (fill != null) ON_AGENT else text ?: c.text
        if (icon != null) Icon(icon, null, tint = ink, modifier = Modifier.size(13.dp))
        if (label != null) Text(label, fontSize = if (touch) 13.sp else 12.5.sp, color = ink, maxLines = 1)
    }
}

/**
 * Over the page while a session uses it: a glow round the page, the session's cursor with its name, the element about to
 * get input outlined with its verb and ref, and the ask card. All drawn by the app over the page, never in it.
 */
@Composable
fun AgentPageLayers(view: String, touch: Boolean) {
    val tab = agentTabOf(view) ?: return
    val on = tab.phase == AgentPhase.Acting || tab.phase == AgentPhase.Waiting
    val color = if (tab.phase == AgentPhase.Waiting) WAITING else ACTING
    BoxWithConstraints(Modifier.fillMaxSize().testTag("browser-agent-layers")) {
        val w = maxWidth
        val h = maxHeight
        if (on) Glow(color)
        val hl = tab.highlight
        if (hl != null && on) Highlight(hl, w, h, warn = tab.phase == AgentPhase.Waiting)
        val cx = tab.cursorX
        val cy = tab.cursorY
        if (cx != null && cy != null && tab.phase == AgentPhase.Acting) AgentCursor(cx, cy, w, h, tab.sessionName)
        tab.ask?.let { ask -> AskCard(view, tab.sessionName, ask, touch, Modifier.align(if (touch) Alignment.BottomCenter else Alignment.BottomEnd)) }
    }
}

@Composable
private fun Glow(color: Color) {
    val spin by rememberInfiniteTransition().animateFloat(0f, 1f, infiniteRepeatable(tween(3_200, easing = LinearEasing), RepeatMode.Restart))
    Box(
        Modifier.fillMaxSize().drawBehind {
            // A soft inner glow, then a bright band running round the edge.
            val inner = 28.dp.toPx()
            drawRect(Brush.verticalGradient(listOf(color.copy(alpha = 0.22f), Color.Transparent), endY = inner))
            drawRect(Brush.verticalGradient(listOf(Color.Transparent, color.copy(alpha = 0.22f)), startY = size.height - inner, endY = size.height))
            drawRect(Brush.horizontalGradient(listOf(color.copy(alpha = 0.22f), Color.Transparent), endX = inner))
            drawRect(Brush.horizontalGradient(listOf(Color.Transparent, color.copy(alpha = 0.22f)), startX = size.width - inner, endX = size.width))
            // The bright band runs round the edge: the sweep's colour stops turn, the border stays on the page's edge.
            val base = listOf(0f to color, 0.18f to Color(0xFFFFD6A8), 0.34f to color, 0.6f to Color(0xFFD9692A), 0.8f to color)
            val turned = base.map { (at, col) -> ((at + spin) % 1f) to col }.sortedBy { it.first }
            val stops = (listOf(0f to turned.last().second) + turned + listOf(1f to turned.last().second)).toTypedArray()
            drawRect(Brush.sweepGradient(*stops, center = Offset(size.width / 2, size.height / 2)), style = Stroke(width = 2.5.dp.toPx()))
        }.testTag("browser-agent-glow"),
    )
}

@Composable
private fun Highlight(hl: AgentHighlight, w: Dp, h: Dp, warn: Boolean) {
    val color = if (warn) WAITING else ACTING
    val appear by animateFloatAsState(1f, tween(450, easing = FastOutSlowInEasing))
    Box(
        Modifier
            .offset(w * hl.x - 4.dp, h * hl.y - 4.dp)
            .size(w * hl.width + 8.dp, h * hl.height + 8.dp)
            .border(2.dp, color.copy(alpha = appear), RoundedCornerShape(7.dp))
            .background(color.copy(alpha = 0.12f * appear), RoundedCornerShape(7.dp))
            .testTag("browser-agent-highlight"),
    )
    Text(
        "${hl.verb} · ${hl.ref}", // i18n-ok: the command's own verb and ref, as the session's log shows them
        fontSize = 11.sp,
        color = ON_AGENT,
        maxLines = 1,
        modifier = Modifier
            .offset(w * hl.x - 4.dp, (h * hl.y - 26.dp).coerceAtLeast(0.dp))
            .clip(RoundedCornerShape(5.dp))
            .background(color)
            .padding(horizontal = 7.dp, vertical = 1.dp),
    )
}

@Composable
private fun AgentCursor(fx: Float, fy: Float, w: Dp, h: Dp, name: String) {
    val x by animateFloatAsState(fx, tween(750, easing = FastOutSlowInEasing))
    val y by animateFloatAsState(fy, tween(750, easing = FastOutSlowInEasing))
    Box(Modifier.offset(w * x - 4.dp, h * y - 3.dp).testTag("browser-agent-cursor")) {
        Canvas(Modifier.size(22.dp)) {
            val s = size.width / 24f
            val arrow = Path().apply {
                moveTo(5f * s, 3.2f * s); lineTo(18.6f * s, 10.8f * s); lineTo(12.6f * s, 12.4f * s); lineTo(9.6f * s, 18f * s); close()
            }
            drawPath(arrow, ACTING)
            drawPath(arrow, Color.White, style = Stroke(width = 1.4f * s))
        }
        Text(
            name,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = ON_AGENT,
            maxLines = 1,
            modifier = Modifier.offset(14.dp, 16.dp).clip(RoundedCornerShape(10.dp)).background(ACTING).padding(horizontal = 7.dp, vertical = 1.dp),
        )
    }
}

/** A `browser ask`: the session's own question and its choices (Yes and No when it gave none). */
@Composable
private fun AskCard(view: String, name: String, ask: AgentAsk, touch: Boolean, modifier: Modifier) {
    val c = kitColors()
    val shape = RoundedCornerShape(if (touch) 22.dp else 14.dp)
    Column(
        modifier
            .padding(if (touch) 8.dp else 18.dp)
            .then(if (touch) Modifier.fillMaxWidth() else Modifier.width(320.dp))
            .webViewOverlay(shape)
            .clip(shape)
            .background(c.chrome)
            .border(1.dp, WAITING.copy(alpha = 0.6f), shape)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
            .padding(if (touch) 18.dp else 14.dp)
            .testTag("browser-agent-ask"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column {
            Text(localized(Str.browser_agent_asks, name), fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = c.text)
            Text(localized(Str.browser_agent_tab_waits), fontSize = 12.sp, color = c.dim)
        }
        Text("“${ask.question}”", fontSize = 15.sp, color = c.text) // i18n-ok: the session's own words, quoted
        val labels = ask.choices.ifEmpty { listOf(localized(Str.browser_agent_yes), localized(Str.browser_agent_no)) }
        // The first choice is the answer the session hopes for: drawn last and filled, as the prototype does.
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            labels.indices.reversed().forEach { i ->
                val primary = i == 0
                Box(
                    Modifier
                        .weight(1f)
                        .widthIn(min = 60.dp)
                        .height(if (touch) 40.dp else 32.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(if (primary) WAITING else c.text.copy(alpha = 0.08f))
                        .clickable { BrowserAgents.tabs.answer(view, i) }
                        .testTag("browser-agent-ask-$i"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(labels[i], fontSize = 13.sp, fontWeight = FontWeight.Medium, color = if (primary) ON_AGENT else c.text, maxLines = 1)
                }
            }
        }
    }
}

/**
 * #191, phones: in the chat of a session using a tab, a slim card says so (using it, asking you, paused) with the tab's
 * site, and opens the tab. Desktop needs none: the tab is beside the chat.
 */
@Composable
fun AgentLiveCard(sessionId: String?, host: (String) -> String?, onOpen: (String) -> Unit) {
    if (sessionId == null) return
    val tab = BrowserAgents.tabs.tabs.values.firstOrNull { it.sessionId == sessionId && it.phase != AgentPhase.Done } ?: return
    val c = kitColors()
    val color = if (tab.phase == AgentPhase.Waiting) WAITING else ACTING
    val says = when (tab.phase) {
        AgentPhase.Waiting -> localized(Str.browser_agent_asking, tab.sessionName)
        AgentPhase.Paused -> localized(Str.browser_agent_paused_short)
        else -> localized(Str.browser_agent_using, tab.sessionName)
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(c.chrome)
            .border(1.dp, color.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
            .clickable { onOpen(tab.view) }
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .testTag("browser-agent-live-card"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        AgentDot(color)
        Column(Modifier.weight(1f)) {
            Text(says, fontSize = 13.5.sp, fontWeight = FontWeight.Medium, color = c.text, maxLines = 1)
            host(tab.view)?.let { Text(it, fontSize = 12.sp, color = c.dim, maxLines = 1) }
        }
        Text(localized(Str.browser_agent_open_tab), fontSize = 13.sp, fontWeight = FontWeight.Medium, color = color, maxLines = 1)
    }
}

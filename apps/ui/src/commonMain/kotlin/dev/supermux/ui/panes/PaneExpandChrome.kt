package dev.supermux.ui.panes

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import dev.supermux.ui.adaptive.LocalPointerAvailable
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.localized
import dev.supermux.ui.i18n.uppercaseInAppLanguage
import dev.supermux.ui.keys.AppCommands
import dev.supermux.ui.keys.DefaultKeymap
import dev.supermux.ui.keys.currentKeyOs
import dev.supermux.ui.keys.formatChord
import dev.supermux.ui.settings.kit.KitGlyphs
import dev.supermux.workspace.LayoutNode
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/** What a [PaneHost] hands its panes for #192: the expand state, and what the "Behind" pills show. */
internal class PaneExpandContext(
    val state: PaneExpandState,
    val layout: () -> LayoutNode,
    /** More than one pane: there is something to expand over. */
    val expandable: Boolean,
    val titleFor: (String) -> String,
    val busyFor: (String) -> Boolean,
    val onJumpBack: (String) -> Unit,
)

internal val LocalPaneExpand = staticCompositionLocalOf<PaneExpandContext?> { null }

/** This device's key for [AppCommands.ExpandPane] as it writes it (⌘⇧↩, Ctrl+Shift+Enter). */
internal fun expandKeyLabel(): String =
    DefaultKeymap.chordsFor(AppCommands.ExpandPane, currentKeyOs).firstOrNull()?.let { formatChord(it, currentKeyOs) }.orEmpty()

/**
 * Lays this pane out from its [slot] (root px) toward [state]'s area by its progress: measured at the in-between size
 * and placed at the in-between spot, while it still takes only its slot in the split. Nothing above it clips, and its
 * split draws it over its siblings ([PaneSplit]'s `raised`), so it is seen and clicked over the panes it covers.
 */
internal fun Modifier.liftedOver(state: PaneExpandState, slot: () -> Rect?): Modifier = layout { measurable, constraints ->
    val area = state.area
    val from = slot()
    if (area == null || from == null || !constraints.hasBoundedWidth || !constraints.hasBoundedHeight) {
        val p = measurable.measure(constraints)
        return@layout layout(p.width, p.height) { p.place(0, 0) }
    }
    val t = state.progress.value
    fun lerp(a: Float, b: Float) = a + (b - a) * t
    val w = lerp(constraints.maxWidth.toFloat(), area.width).roundToInt().coerceAtLeast(0)
    val h = lerp(constraints.maxHeight.toFloat(), area.height).roundToInt().coerceAtLeast(0)
    val p = measurable.measure(Constraints.fixed(w, h))
    layout(constraints.maxWidth, constraints.maxHeight) {
        p.place(lerp(0f, area.left - from.left).roundToInt(), lerp(0f, area.top - from.top).roundToInt())
    }
}

/** The prototype's soft flash on a pane jumped back to from the "Behind" pills: an accent edge that fades in 700 ms. */
internal fun Modifier.jumpBackFlash(state: PaneExpandState, groupId: String, color: androidx.compose.ui.graphics.Color): Modifier = this.then(
    Modifier.drawWithContent {
        drawContent()
        val a = if (state.flash == groupId) state.flashAlpha.value else 0f
        if (a > 0f) {
            val w = 2.dp.toPx()
            drawRoundRect(
                color = color.copy(alpha = a),
                topLeft = Offset(w / 2, w / 2),
                size = androidx.compose.ui.geometry.Size(size.width - w, size.height - w),
                cornerRadius = CornerRadius(10.dp.toPx()),
                style = Stroke(width = w),
            )
        }
    },
)

/**
 * The right end of a pane's strip (#192). In its place: ⤢, shown while the pointer is on the strip (always on touch).
 * Expanded: what runs BEHIND — each other pane's tab, pulsing while it works; a click collapses and goes back to it —
 * then a "Collapse  Esc" pill.
 */
@Composable
internal fun PaneExpandEnd(ctx: PaneExpandContext, groupId: String, stripHovered: Boolean) {
    val cs = MaterialTheme.colorScheme
    val expanded = ctx.state.isExpanded(groupId)
    val key = expandKeyLabel()
    Row(
        Modifier.height(TAB_STRIP_HEIGHT - 4.dp).padding(start = 8.dp, end = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (expanded) {
            val appear by animateFloatAsState(if (ctx.state.progress.value > 0.3f) 1f else 0f, tween(200), label = "expand-behind") // i18n-ok: animation label
            Row(
                Modifier.alpha(appear).offset { IntOffset(((1f - appear) * 6.dp.toPx()).roundToInt(), 0) },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    localized(Str.panes_behind).uppercaseInAppLanguage(),
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 0.2.sp,
                    color = cs.onSurfaceVariant.copy(alpha = 0.75f),
                    modifier = Modifier.padding(end = 2.dp),
                )
                for ((otherGroup, viewId) in groupsBehind(ctx.layout(), groupId)) {
                    BehindPill(
                        title = ctx.titleFor(viewId),
                        busy = ctx.busyFor(viewId),
                        tag = "pane-behind-$viewId",
                    ) {
                        ctx.state.collapse()
                        ctx.state.flash = otherGroup
                        ctx.onJumpBack(viewId)
                    }
                }
                Box(Modifier.padding(start = 4.dp, end = 2.dp).width(1.dp).height(14.dp).background(cs.outline))
            }
            CollapsePill { ctx.state.collapse() }
        } else {
            val show = stripHovered || !LocalPointerAvailable.current
            val shown by animateFloatAsState(if (show) 1f else 0f, tween(150), label = "expand-button") // i18n-ok: animation label
            ExpandTip("${localized(Str.panes_expand)} · $key") {
                StripGlyphButton(
                    label = localized(Str.panes_expand),
                    tag = "pane-expand-$groupId",
                    modifier = Modifier.alpha(shown),
                    onClick = { ctx.state.expand(groupId) },
                ) {
                    Icon(KitGlyphs.Expand, contentDescription = null, modifier = Modifier.size(15.dp))
                }
            }
        }
    }
}

@Composable
private fun StripGlyphButton(label: String, tag: String, modifier: Modifier = Modifier, onClick: () -> Unit, content: @Composable () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val src = remember { MutableInteractionSource() }
    val hovered by src.collectIsHoveredAsState()
    Box(
        modifier
            .size(width = 26.dp, height = 24.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(if (hovered) cs.onSurface.copy(alpha = 0.08f) else androidx.compose.ui.graphics.Color.Transparent)
            .clickable(interactionSource = src, indication = null, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label }
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        androidx.compose.runtime.CompositionLocalProvider(
            androidx.compose.material3.LocalContentColor provides if (hovered) cs.onSurface else cs.onSurfaceVariant,
        ) { content() }
    }
}

@Composable
private fun BehindPill(title: String, busy: Boolean, tag: String, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val src = remember { MutableInteractionSource() }
    val hovered by src.collectIsHoveredAsState()
    Row(
        Modifier
            .height(22.dp)
            .clip(RoundedCornerShape(11.dp))
            .background(cs.onSurface.copy(alpha = if (hovered) 0.11f else 0.06f))
            .clickable(interactionSource = src, indication = null, role = Role.Button, onClick = onClick)
            .testTag(tag)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val dot = if (busy) {
            val pulse by rememberInfiniteTransition(label = "behind-pulse") // i18n-ok: animation label
                .animateFloat(1f, 0.35f, infiniteRepeatable(tween(800), RepeatMode.Reverse), label = "behind-dot") // i18n-ok: animation label
            cs.primary.copy(alpha = pulse)
        } else {
            cs.onSurfaceVariant
        }
        Box(Modifier.size(6.dp).clip(CircleShape).background(dot))
        Text(title, fontSize = 11.5.sp, color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 140.dp))
        if (busy) Text(localized(Str.panes_working), fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, color = cs.onSurfaceVariant, maxLines = 1)
    }
}

@Composable
private fun CollapsePill(onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val src = remember { MutableInteractionSource() }
    val hovered by src.collectIsHoveredAsState()
    Row(
        Modifier
            .height(24.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(cs.onSurface.copy(alpha = if (hovered) 0.11f else 0.06f))
            .clickable(interactionSource = src, indication = null, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = localized(Str.panes_collapse) }
            .testTag("pane-collapse")
            .padding(start = 8.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(KitGlyphs.Collapse, contentDescription = null, tint = cs.onSurface, modifier = Modifier.size(14.dp))
        Text(localized(Str.panes_collapse), fontSize = 11.5.sp, color = cs.onSurface, maxLines = 1)
        KeyCap("Esc")
    }
}

@Composable
private fun KeyCap(text: String) {
    val cs = MaterialTheme.colorScheme
    Text(
        text,
        fontSize = 10.5.sp,
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        color = cs.onSurfaceVariant,
        maxLines = 1,
        modifier = Modifier.clip(RoundedCornerShape(4.dp)).background(cs.onSurface.copy(alpha = 0.07f)).padding(horizontal = 5.dp),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ExpandTip(text: String, content: @Composable () -> Unit) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
        tooltip = { PlainTooltip { Text(text, fontSize = 11.5.sp) } },
        state = rememberTooltipState(),
        content = content,
    )
}

/**
 * The once-per-expand hint, centred near the top of the pane area: "Esc or ⌘⇧↩ to collapse", for 2.2 s. [hostRoot] is
 * the [PaneHost] box's origin in root pixels.
 */
@Composable
internal fun ExpandHint(state: PaneExpandState, hostRoot: Offset) {
    val area = state.area ?: return
    var shownFor by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(state.target) {
        val t = state.target
        shownFor = t
        if (t != null) {
            delay(HINT_MS)
            if (shownFor == t) shownFor = null
        }
    }
    val density = LocalDensity.current
    val cs = MaterialTheme.colorScheme
    Box(
        Modifier
            .zIndex(40f)
            .offset { IntOffset((area.center.x - hostRoot.x).roundToInt(), (area.top - hostRoot.y + 54.dp.toPx()).roundToInt()) }
            .layout { m, c ->
                val p = m.measure(c.copy(minWidth = 0, minHeight = 0))
                layout(0, 0) { p.place(-p.width / 2, 0) }
            },
    ) {
        AnimatedVisibility(
            visible = shownFor != null,
            enter = fadeIn(tween(200)) + slideInVertically(tween(200)) { -with(density) { 4.dp.roundToPx() } },
            exit = fadeOut(tween(200)) + slideOutVertically(tween(200)) { -with(density) { 4.dp.roundToPx() } },
        ) {
            Row(
                Modifier
                    .clip(RoundedCornerShape(9.dp))
                    .background(cs.surfaceContainerHighest)
                    .border(1.dp, cs.outline, RoundedCornerShape(9.dp))
                    .padding(horizontal = 12.dp, vertical = 6.dp)
                    .testTag("pane-expand-hint"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val parts = localized(Str.panes_collapse_hint, "\u0000", "\u0001").split('\u0000', '\u0001')
                // "%1$s or %2$s to collapse", with the two keys drawn as key caps in their places.
                Text(parts.getOrElse(0) { "" }, fontSize = 12.sp, color = cs.onSurfaceVariant)
                KeyCap("Esc")
                Text(parts.getOrElse(1) { "" }, fontSize = 12.sp, color = cs.onSurfaceVariant)
                KeyCap(expandKeyLabel())
                Text(parts.getOrElse(2) { "" }, fontSize = 12.sp, color = cs.onSurfaceVariant)
            }
        }
    }
}

private const val HINT_MS = 2_200L

/** How long the jump-back flash takes to fade. */
internal const val FLASH_MS = 700

package dev.supermux.ui.panes

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first
import dev.supermux.workspace.LayoutNode

/**
 * One pane laid over the whole pane area for a while, the sidebar staying where it is (#192, Ahmet's pick "A" in
 * /p/proto-192-expand/). Nothing in the tree changes: the pane is only DRAWN over the others, from its own place, so
 * collapsing puts back exactly the layout that was there, and the panes behind keep running.
 *
 * [target] is what was asked for; [shown] is the pane drawn lifted, which outlives [target] while it shrinks back.
 * [progress] runs 0 (in its place) to 1 (over the whole area): in 260 ms, out in 220 ms, no overshoot.
 */
@Stable
class PaneExpandState {
    /** The group asked to be expanded, or null. */
    var target by mutableStateOf<String?>(null)
        private set

    /** The group drawn lifted: [target], and the one still shrinking back after a collapse. */
    var shown by mutableStateOf<String?>(null)
        internal set

    val progress = Animatable(0f)

    /** A group just jumped back to from the "Behind" pills, flashed once (the prototype's soft flash). */
    var flash by mutableStateOf<String?>(null)
        internal set
    internal val flashAlpha = Animatable(0f)

    /** Where the pane area is, in root pixels: what an expanded pane grows to fill. */
    internal var area by mutableStateOf<Rect?>(null)

    /** Whether [groupId] is expanded, or on its way there. */
    fun isExpanded(groupId: String): Boolean = target == groupId

    val anyExpanded: Boolean get() = target != null

    fun expand(groupId: String) { target = groupId }

    fun collapse() { target = null }

    fun toggle(groupId: String) { target = if (target == groupId) null else groupId }

    /**
     * Whether the other panes are fully covered: the expanded one is all the way out and staying. Only then do they
     * stop drawing their content, so a page that sits above Compose (macOS, the web) never shows over it, and nothing
     * behind is seen to go.
     */
    val othersCovered: Boolean get() = target != null && shown == target && progress.value >= 1f && !progress.isRunning

    /** Drives [progress] toward [target]; runs in the host's effect, keyed on [target]. */
    internal suspend fun settle() {
        val want = target
        val now = shown
        if (now != null && now != want && progress.value > 0f) {
            progress.animateTo(0f, tween(COLLAPSE_MS, easing = ExpandEasing))
        }
        if (want == null) {
            shown = null
            return
        }
        if (shown != want) {
            progress.snapTo(0f)
            shown = want
        }
        progress.animateTo(1f, tween(EXPAND_MS, easing = ExpandEasing))
    }

    /** Fades [flash] once the pane it jumped from is back in its place. */
    internal suspend fun runFlash() {
        if (flash == null) return
        snapshotFlow { shown }.first { it == null }
        flashAlpha.snapTo(1f)
        flashAlpha.animateTo(0f, tween(FLASH_MS))
        flash = null
    }

    /** Forgets a [target] whose pane is no longer in [layout], or a layout with nothing to expand over. */
    internal fun forgetGone(layout: LayoutNode) {
        val t = target ?: return
        if (layout is LayoutNode.Group || !layout.hasGroup(t)) {
            target = null
        }
    }

    companion object {
        const val EXPAND_MS = 260
        const val COLLAPSE_MS = 220
    }
}

/** The prototype's `cubic-bezier(.2, 0, 0, 1)`: quick out of the gate, settling gently, never past the target. */
internal val ExpandEasing = CubicBezierEasing(0.2f, 0f, 0f, 1f)

/**
 * What a view's own chrome needs to expand the pane it is in: the Browser's ⤢ in its toolbar, the phone's full screen.
 * Null where there is nothing to expand over (a workspace with one pane).
 */
interface PaneExpander {
    val expanded: Boolean
    fun toggle()
    fun collapse()
}

/** The [PaneExpander] of the pane a view is drawn in; null where there is nothing to expand. */
val LocalPaneExpander = compositionLocalOf<PaneExpander?> { null }

internal fun LayoutNode.hasGroup(groupId: String): Boolean = when (this) {
    is LayoutNode.Group -> id == groupId
    is LayoutNode.Split -> children.any { it.hasGroup(groupId) }
}

/** The groups of [layout] other than [groupId], in order, each with its active view: what runs behind an expanded pane. */
internal fun groupsBehind(layout: LayoutNode, groupId: String): List<Pair<String, String>> = when (layout) {
    is LayoutNode.Group -> if (layout.id == groupId) emptyList() else listOfNotNull(
        (layout.activeViewId ?: layout.viewIds.firstOrNull())?.let { layout.id to it },
    )
    is LayoutNode.Split -> layout.children.flatMap { groupsBehind(it, groupId) }
}

internal fun paneExpanderFor(state: PaneExpandState?, groupId: String, expandable: Boolean): PaneExpander? {
    if (state == null || !expandable) return null
    return object : PaneExpander {
        override val expanded: Boolean get() = state.isExpanded(groupId)
        override fun toggle() = state.toggle(groupId)
        override fun collapse() = state.collapse()
    }
}

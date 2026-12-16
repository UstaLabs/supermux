// The Files tree (spec 2026-09-27 §5): a lazy, live view over the host FileSystemService.
//
// Ownership: the PANE owns every folder subscription (root + each expanded folder under the root),
// diffed as the expanded set changes and all closed when the pane leaves composition. Rows own
// nothing — they are plain values from [flattenTree], so scrolling never subscribes/unsubscribes.
// Each subscribed folder's StateFlow is mirrored into one snapshot map by a per-path collector,
// and the row list is a `derivedStateOf` over (rootPath, expanded, that map).
package dev.supermux.ui.files

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Stable
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isCtrlPressed as pointerCtrl
import androidx.compose.ui.input.pointer.isMetaPressed as pointerMeta
import androidx.compose.ui.input.pointer.isShiftPressed as pointerShift
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import dev.supermux.editor.compose.isApplePlatform
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.isSpecified
import dev.supermux.ui.adaptive.isSecondaryButtonPress
import dev.supermux.ui.widgets.DropdownMenu
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import dev.supermux.net.FsEntry
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.localized
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.supermux.fs.DirState
import dev.supermux.fs.DirSubscription
import dev.supermux.fs.FileSystemService
import dev.supermux.fs.snapshotOrPrevious
import dev.supermux.ui.theme.HapticKind
import dev.supermux.ui.theme.MonoFontFamily
import dev.supermux.ui.theme.rememberHaptics
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.time.TimeSource

/** The drop folder's rows (or the whole list, for the root) while a drag is over them. */
private const val DropTint = 0.12f
private const val DraggedAlpha = 0.45f

/** A row's place relative to a drag's drop folder: the folder itself, a row inside it, or neither. */
private enum class DropMark { None, Folder, Inside }

private val IndentStep: Dp = 14.dp
private val IndentBase: Dp = 8.dp
private const val SpinnerDelayMs = 150L
private const val IgnoredAlpha = 0.45f
private val RowMinDense: Dp = 24.dp
private val RowMinTouch: Dp = 44.dp
private val ChevronSize: Dp = 14.dp
private val RowGap: Dp = 6.dp
/** Type-ahead: keys typed within this window extend the prefix; a longer pause starts over. */
private const val TypeAheadMs = 700L

/**
 * One line of the lazy list: a folder/file row, or the error message under a failed folder.
 * `@Immutable` + data equality: [TreeRow] holds an `FsEntry` from a non-Compose module, so Compose
 * would treat it as unstable and recompose every visible row on each snapshot. Comparing lines by
 * value lets an unchanged row skip when a folder elsewhere updates.
 */
@Immutable
private data class TreeLine(val row: TreeRow, val isError: Boolean, val create: InlineEdit.Create? = null) {
    /** A real folder/file row — not an error line, not a new entry's temporary row. */
    val isRow: Boolean get() = !isError && create == null
    val key: String get() = when {
        // NUL can't occur in a path, so no real row can ever collide with the temporary one.
        create != null -> "${create.parent}/\u0000new"
        isError -> "${row.path}#error"
        else -> row.path
    }
}

/**
 * The pane's live subscriptions, keyed by absolute path. [sync] diffs against a wanted set;
 * [retry] swaps a folder's handle for a fresh one (the service re-sends `fs_sub` for a folder the
 * broker dropped after an error); [closeAll] runs when the pane leaves composition.
 */
private class TreeSubscriptions(private val fs: FileSystemService) {
    private val subs = HashMap<String, DirSubscription>()

    fun sync(wanted: Set<String>) {
        val drop = subs.keys - wanted
        for (p in drop) subs.remove(p)?.close()
        for (p in wanted) if (p !in subs) subs[p] = fs.subscribe(p)
    }

    fun retry(path: String) {
        val old = subs[path] ?: return
        subs[path] = fs.subscribe(path) // subscribe BEFORE closing so the ref never hits zero
        old.close()
    }

    fun closeAll() {
        for (s in subs.values) s.close()
        subs.clear()
    }
}

/** How long a dragged entry hovers over a closed folder before it opens (#195). */
private const val HoverExpandMs = 600L
/** How close to the list's top or bottom edge a drag starts scrolling it, and how fast. */
private val EdgeScrollZone: Dp = 32.dp
private const val EdgeScrollStepPx = 10f

/**
 * One pane's drag-to-move (#195): what is being dragged, where the pointer is (in the list's own
 * coordinates), the folder it would land in, and the closed folder it hovers over.
 */
@Stable
private class TreeDrag {
    var items by mutableStateOf<List<String>>(emptyList())
    var firstIsFolder = false
    var pointer by mutableStateOf(Offset.Zero)
    /** The folder a drop moves into; null → dropping here does nothing. */
    var target by mutableStateOf<String?>(null)
    /** The pointer is over a folder the dragged entries can't go into (one of them, or inside one). */
    var refused by mutableStateOf(false)
    /** A closed folder under the pointer: it opens after [HoverExpandMs]. */
    var hover by mutableStateOf<String?>(null)
    /** Touch: the row held long enough to drag, before it has moved (a release opens its menu). */
    var picked by mutableStateOf<String?>(null)
    /** A touch is down on the tree: the rows' own long-press waits for this gesture to decide. */
    var touchHeld = false
    var bounds = IntSize.Zero
    val active: Boolean get() = items.isNotEmpty()

    fun cancel() { items = emptyList(); target = null; refused = false; hover = null; picked = null }
}

/** The modifier keys held on the last press: ⌘/Ctrl adds a row to the selection, Shift selects a range. */
private class ClickMods {
    var toggle = false
    var range = false
}

private enum class Hold { Held, Released, Moved }

/** A touch held still for the long-press time: [Hold.Held]; lifted or moved first, the gesture is not ours. */
private suspend fun AwaitPointerEventScope.awaitHold(down: PointerInputChange): Hold =
    withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
        var out: Hold? = null
        while (out == null) {
            val e = awaitPointerEvent(PointerEventPass.Initial)
            val c = e.changes.firstOrNull { it.id == down.id }
            out = when {
                e.changes.size > 1 -> Hold.Moved
                c == null || !c.pressed -> Hold.Released
                c.isConsumed || (c.position - down.position).getDistance() > viewConfiguration.touchSlop -> Hold.Moved
                else -> null
            }
        }
        out
    } ?: Hold.Held

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FileTreeView(
    fileSystem: FileSystemService,
    view: TreeViewState,
    onOpenFile: (absolutePath: String) -> Unit,
    modifier: Modifier = Modifier,
    activePath: String? = null,
    revealActive: Boolean = true,
    onRowContextMenu: ((TreeRow) -> Unit)? = null,
    /** Phone / touch layout: rows are at least [RowMinTouch] tall (thumb targets). */
    compact: Boolean = false,
    /** F2 on the selected row. Null → the key is not handled. */
    onRename: ((TreeRow) -> Unit)? = null,
    /** Delete on the selected row. Null → the key is not handled. */
    onDelete: ((TreeRow) -> Unit)? = null,
    /**
     * The row's context menu (long-press on touch, right-click with a pointer), shown as a
     * dropdown anchored at the row / pointer. The tree owns open/closed; the slot owns the items
     * and calls `dismiss` after picking one. Null → no menu.
     */
    rowMenu: (@Composable ColumnScope.(row: TreeRow, dismiss: () -> Unit) -> Unit)? = null,
    /**
     * The in-place name field for [TreeViewState.inlineEdit] (see InlineEdit.kt): drawn in place of
     * the renamed row's name, or in a temporary row among the new entry's siblings. `finish` ends
     * the edit (clears it) and, when asked, gives the tree its keyboard focus back. Null → an
     * [TreeViewState.inlineEdit] is ignored.
     */
    inlineField: (@Composable (edit: InlineEdit, modifier: Modifier, finish: (refocusTree: Boolean) -> Unit) -> Unit)? = null,
    /**
     * Drag-to-move (#195): drop the dragged [items] (absolute paths) into the folder [target]. Non-null
     * also turns on ⌘/Ctrl- and Shift-click multi-selection. A pointer drags after a press and a small
     * move; touch after a long-press (released without moving, the long-press opens the row menu).
     */
    onMove: ((items: List<String>, target: String) -> Unit)? = null,
    /** ⌘Z / Ctrl+Z in the tree: undo the last move. False → nothing to undo (the key goes on). */
    onUndo: (() -> Boolean)? = null,
) {
    // ── subscriptions (owned here, never by rows) ────────────────────────────────────────────
    val wanted by remember(view) {
        derivedStateOf {
            val root = view.rootPath
            val expanded = view.expanded
            // Only folders actually on screen: every ancestor between the root and it is open too.
            buildSet {
                add(root)
                expanded.filterTo(this) { p ->
                    isWithin(root, p) && ancestorsWithin(root, p).all { it == root || it in expanded }
                }
            }
        }
    }
    val subs = remember(fileSystem) { TreeSubscriptions(fileSystem) }
    DisposableEffect(subs) { onDispose { subs.closeAll() } }
    DisposableEffect(subs, wanted) {
        subs.sync(wanted)
        onDispose { } // diffed by the next sync; the effect above closes everything on leave
    }

    // Mirror each subscribed folder's StateFlow into one snapshot map the row derivation reads.
    val states: SnapshotStateMap<String, DirState> = remember(fileSystem) { mutableStateMapOf() }
    val currentView by rememberUpdatedState(view)
    for (path in wanted) {
        key(fileSystem, path) {
            LaunchedEffect(fileSystem, path) {
                fileSystem.dir(path).collect { st ->
                    states[path] = st
                    if (st == DirState.Gone && path != currentView.rootPath) currentView.prune(path)
                }
            }
        }
    }
    // Forget states of folders no longer wanted, so a re-expand never flashes a stale error.
    LaunchedEffect(wanted) { states.keys.retainAll(wanted) }

    val lines by remember(view, states) {
        derivedStateOf {
            val rows = flattenTree(view.rootPath, view.expanded) { states[it] ?: DirState.Unloaded }
            val out = ArrayList<TreeLine>(rows.size + 4)
            // A new entry's temporary row goes among its folder's children (flattenTree stays pure).
            val create = view.inlineEdit as? InlineEdit.Create
            val slot = create?.let { inlineCreateSlot(rows, view.rootPath, it) }
            fun addCreate() {
                val c = create ?: return
                val at = slot ?: return
                val entry = FsEntry(name = "", type = if (c.folder) "dir" else "file")
                out += TreeLine(TreeRow(c.parent, at.depth, entry, if (c.folder) RowStatus.CLOSED else RowStatus.FILE), isError = false, create = c)
            }
            for ((i, r) in rows.withIndex()) {
                if (slot?.index == i) addCreate()
                out += TreeLine(r, isError = false)
                if (r.status == RowStatus.ERROR) out += TreeLine(r, isError = true)
            }
            if (slot?.index == rows.size) addCreate()
            out
        }
    }

    // Read by the pane itself, so a folder update that keeps the tree non-empty (or the root
    // healthy) doesn't recompose it — only the lazy list reads [lines].
    val isEmpty by remember(view, states) { derivedStateOf { lines.isEmpty() } }
    val rootRefreshFailed by remember(view, states) {
        derivedStateOf { (states[view.rootPath] as? DirState.Failed)?.takeIf { it.previous != null } }
    }

    // ── reveal the active file ────────────────────────────────────────────────────────────────
    // A pane rebuilt by a rotation or a width change keeps its selection and scroll (#89), so the
    // file it already revealed is not revealed again over them: only a newly active one is.
    LaunchedEffect(activePath, revealActive, view) {
        if (revealActive && activePath != null && isWithin(view.rootPath, activePath) && view.edits.revealed != activePath) {
            view.reveal(activePath)
        }
    }
    // Scroll once per activePath, as soon as its row exists (its folders may still be loading).
    // Waiting inside one effect (not keying on the row count) so later listings can't cancel the
    // scroll mid-animation.
    LaunchedEffect(activePath, revealActive, view) {
        val target = activePath ?: return@LaunchedEffect
        if (!revealActive || !isWithin(view.rootPath, target) || view.edits.revealed == target) return@LaunchedEffect
        val index = snapshotFlow { lines.indexOfFirst { it.isRow && it.row.path == target } }.first { it >= 0 }
        // The list must have LAID OUT the new rows first, or the scroll clamps to the old count.
        snapshotFlow { view.list.layoutInfo.totalItemsCount > index }.first { it }
        val visible = view.list.layoutInfo.visibleItemsInfo
        if (visible.none { it.index == index && it.offset >= 0 }) view.list.animateScrollToItem(index)
        view.edits.revealed = target
    }
    // The scroll, as two numbers a rebuilt pane's list starts from (see [TreeViewEdits]).
    LaunchedEffect(view) {
        snapshotFlow { view.list.firstVisibleItemIndex to view.list.firstVisibleItemScrollOffset }
            .collect { (index, offset) ->
                view.edits.scrollIndex = index
                view.edits.scrollOffset = offset
            }
    }

    // ── clicks ────────────────────────────────────────────────────────────────────────────────
    val haptics = rememberHaptics()
    val openFile by rememberUpdatedState(onOpenFile)
    val contextMenu by rememberUpdatedState(onRowContextMenu)
    // The list keeps keyboard focus after a click, so ↑/↓ work right after picking a row. Revealing
    // the active file never requests it — the editor keeps focus while the tree follows along.
    val focus = remember { FocusRequester() }
    fun takeFocus() { runCatching { focus.requestFocus() } }
    val activate: (TreeRow) -> Unit = remember(view, subs) {
        { row ->
            view.selected = row.path
            when (row.status) {
                RowStatus.FILE -> openFile(row.path)
                RowStatus.ERROR -> subs.retry(row.path) // stays expanded; the service re-sends fs_sub
                else -> view.toggle(row.path) // LOOP rows are expanded, so this collapses them
            }
        }
    }
    val mods = remember { ClickMods() }
    val multiSelect = onMove != null
    val onClick: (TreeRow) -> Unit = remember(activate, haptics, multiSelect) {
        { row ->
            haptics.perform(HapticKind.Tick)
            takeFocus()
            val range = multiSelect && mods.range
            val toggle = multiSelect && mods.toggle
            mods.range = false
            mods.toggle = false
            when {
                range -> view.selectRange(lines.filter { it.isRow }.map { it.row.path }, row.path)
                toggle -> view.toggleSelected(row.path)
                else -> activate(row)
            }
        }
    }
    // The chevron always toggles — the only way to fold a failed folder, whose row click retries.
    val onToggle: (TreeRow) -> Unit = remember(view, haptics) {
        { row -> haptics.perform(HapticKind.Tick); takeFocus(); view.toggle(row.path) }
    }

    // ── keyboard ─────────────────────────────────────────────────────────────────────────────
    val scope = rememberCoroutineScope()
    val rename by rememberUpdatedState(onRename)
    val delete by rememberUpdatedState(onDelete)
    val typeAhead = remember { TypeAhead() }
    // The in-place name field has focus: its keys are its own (the list sees them first, in preview).
    var inlineFocused by remember(view) { mutableStateOf(false) }
    val drag = remember(view) { TreeDrag() }
    val undo by rememberUpdatedState(onUndo)
    val onKey: (KeyEvent) -> Boolean = onKey@{ e ->
        if (e.type == KeyEventType.KeyDown && e.key == Key.Escape && drag.active) {
            drag.cancel()
            return@onKey true
        }
        val undoChord = if (isApplePlatform) e.isMetaPressed && !e.isCtrlPressed else e.isCtrlPressed && !e.isMetaPressed
        if (e.type == KeyEventType.KeyDown && e.key == Key.Z && undoChord && !e.isShiftPressed && !e.isAltPressed &&
            !(inlineFocused && view.inlineEdit != null)
        ) {
            return@onKey undo?.invoke() ?: false
        }
        val key = if (e.type == KeyEventType.KeyDown && !(inlineFocused && view.inlineEdit != null)) treeKeyOf(e, typeAhead) else null
        if (key == null) {
            false
        } else {
            val rows = lines.filter { it.isRow }.map { it.row }
            val result = treeKeyAction(key, rows, view.selected, view.expanded)
            fun rowOf(path: String) = rows.first { it.path == path }
            when (result) {
                TreeKeyResult.Unhandled -> false
                TreeKeyResult.Stay -> true
                is TreeKeyResult.Select -> {
                    view.selected = result.path
                    scope.launch { scrollIntoView(view.list, lines.indexOfFirst { it.isRow && it.row.path == result.path }) }
                    true
                }
                is TreeKeyResult.Expand -> { view.expand(result.path); true }
                is TreeKeyResult.Collapse -> { view.toggle(result.path); true }
                is TreeKeyResult.Activate -> { activate(rowOf(result.path)); true }
                is TreeKeyResult.Rename -> rename?.let { it(rowOf(result.path)); true } ?: false
                is TreeKeyResult.Delete -> delete?.let { it(rowOf(result.path)); true } ?: false
            }
        }
    }
    // The open row menu: which row, and where in it (y unspecified → under the row).
    var menuOpen by remember(view) { mutableStateOf<Pair<String, DpOffset>?>(null) }
    val menuSlot by rememberUpdatedState(rowMenu)
    val hasRowMenu = rowMenu != null
    val openMenu: (TreeRow, DpOffset) -> Unit = remember(view) {
        { row, at ->
            view.selected = row.path
            menuOpen = row.path to at
        }
    }
    val onLongClick: (TreeRow) -> Unit = remember(openMenu, haptics) {
        { row ->
            // A touch on a tree that drags: the drag gesture owns the long-press (see below).
            if (!drag.touchHeld) {
                contextMenu?.invoke(row)
                if (menuSlot != null) {
                    haptics.perform(HapticKind.Confirm)
                    openMenu(row, DpOffset(IndentStep * row.depth + IndentBase + ChevronSize + RowGap, Dp.Unspecified))
                }
            }
        }
    }
    val onSecondaryClick: (TreeRow, DpOffset) -> Unit = remember(openMenu) {
        { row, at -> contextMenu?.invoke(row); openMenu(row, at) }
    }
    val dismissMenu: () -> Unit = remember { { menuOpen = null } }
    val menuContent: @Composable ColumnScope.(TreeRow) -> Unit = remember(dismissMenu) {
        { row -> menuSlot?.invoke(this, row, dismissMenu) }
    }
    val hasMenu = onRowContextMenu != null || hasRowMenu
    // The menu is drawn INSIDE its row's lazy item, so it only exists while that item is composed.
    // When the row stops being on screen — it went away (deleted, renamed, its folder collapsed) or
    // merely scrolled out of the list's visible window — the menu closes for good, rather than
    // popping back open with no gesture when the row (or a row with that path) comes back.
    val menuPath = menuOpen?.first
    LaunchedEffect(menuPath, view) {
        if (menuPath == null) return@LaunchedEffect
        snapshotFlow {
            val index = lines.indexOfFirst { it.isRow && it.row.path == menuPath }
            index >= 0 && view.list.layoutInfo.visibleItemsInfo.any { it.index == index }
        }.first { onScreen -> !onScreen }
        if (menuOpen?.first == menuPath) menuOpen = null
    }

    // ── drag to move (#195) ──────────────────────────────────────────────────────────────────
    val move by rememberUpdatedState(onMove)
    val dragOn = onMove != null
    // Where a drop at [pos] (list coordinates) lands: the folder row under it, a file row's folder,
    // the tree's root below the last row; nothing outside the list.
    val dragUpdate: (Offset) -> Unit = remember(view, drag, states) {
        { pos ->
            drag.pointer = pos
            val b = drag.bounds
            val inside = pos.x >= 0f && pos.y >= 0f && pos.x < b.width && pos.y < b.height
            val index = view.list.layoutInfo.visibleItemsInfo.firstOrNull { pos.y >= it.offset && pos.y < it.offset + it.size }?.index
            val line = index?.let { lines.getOrNull(it) }
            val row = line?.row
            val target: String? = when {
                !inside -> null
                line == null || row == null -> view.rootPath
                line.create != null || line.isError -> row.path
                row.status == RowStatus.FILE -> parentOf(row.path) ?: view.rootPath
                else -> row.path
            }
            val verdict = target?.let { dropVerdict(drag.items, it) }
            drag.target = target.takeIf { verdict == DropVerdict.Moves }
            drag.refused = verdict == DropVerdict.IntoItself
            drag.hover = row?.path?.takeIf { verdict == DropVerdict.Moves && line.isRow && row.status == RowStatus.CLOSED && it == target }
        }
    }
    val touchRelease: (TreeRow) -> Unit = remember(openMenu) {
        { row ->
            contextMenu?.invoke(row)
            if (menuSlot != null) openMenu(row, DpOffset(IndentStep * row.depth + IndentBase + ChevronSize + RowGap, Dp.Unspecified))
        }
    }
    val dragGesture = if (!dragOn) Modifier else Modifier.pointerInput(view, drag, states) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            drag.bounds = size
            val first = currentEvent
            val apple = isApplePlatform
            mods.range = first.keyboardModifiers.pointerShift
            mods.toggle = if (apple) first.keyboardModifiers.pointerMeta else first.keyboardModifiers.pointerCtrl
            val mouse = down.type == PointerType.Mouse
            if (mouse && !first.buttons.isPrimaryPressed) return@awaitEachGesture
            if (view.inlineEdit != null || drag.active) return@awaitEachGesture
            val index = view.list.layoutInfo.visibleItemsInfo
                .firstOrNull { down.position.y >= it.offset && down.position.y < it.offset + it.size }?.index
                ?: return@awaitEachGesture
            val line = lines.getOrNull(index)?.takeIf { it.isRow } ?: return@awaitEachGesture
            val row = line.row
            var at = down.position
            if (mouse) {
                // Press, then a move past the slop: a drag (and no click).
                while (true) {
                    val e = awaitPointerEvent(PointerEventPass.Initial)
                    val c = e.changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                    if (!c.pressed || c.isConsumed) return@awaitEachGesture
                    if ((c.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                        at = c.position
                        c.consume()
                        break
                    }
                }
            } else {
                drag.touchHeld = true
                try {
                    if (awaitHold(down) != Hold.Held) return@awaitEachGesture
                    // Picked up: a release now opens the menu, a move drags.
                    haptics.perform(HapticKind.Confirm)
                    drag.picked = row.path
                    while (true) {
                        val e = awaitPointerEvent(PointerEventPass.Initial)
                        val c = e.changes.firstOrNull { it.id == down.id }
                        e.changes.forEach { it.consume() }
                        if (c == null || !c.pressed) {
                            drag.picked = null
                            if (c != null) touchRelease(row)
                            return@awaitEachGesture
                        }
                        if ((c.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                            at = c.position
                            break
                        }
                    }
                } finally {
                    if (drag.picked == null) drag.touchHeld = false
                }
            }
            // Dragging: what is selected goes along when the pressed row is part of it.
            val order = lines.filter { it.isRow }.map { it.row.path }
            val items = if (view.selection.size > 1 && view.isSelected(row.path)) {
                dragItems(view.selection, order)
            } else {
                view.selected = row.path
                listOf(row.path)
            }
            drag.picked = null
            drag.firstIsFolder = lines.firstOrNull { it.isRow && it.row.path == items.first() }?.row?.status?.let { it != RowStatus.FILE } ?: false
            drag.items = items
            menuOpen = null
            takeFocus()
            dragUpdate(at)
            try {
                while (true) {
                    val e = awaitPointerEvent(PointerEventPass.Initial)
                    val c = e.changes.firstOrNull { it.id == down.id }
                    e.changes.forEach { it.consume() }
                    if (!drag.active) {
                        // Esc: wait the gesture out without doing anything.
                        if (e.changes.none { it.pressed }) break else continue
                    }
                    if (c == null || !c.pressed) {
                        val target = drag.target
                        val carried = drag.items
                        drag.cancel()
                        if (c != null && target != null) move?.invoke(carried, target)
                        break
                    }
                    dragUpdate(c.position)
                }
            } finally {
                drag.cancel()
                drag.touchHeld = false
            }
        }
    }
    // Near the list's top or bottom edge, the list scrolls under the dragged entries.
    val edgeZone = with(LocalDensity.current) { EdgeScrollZone.toPx() }
    // Frames are asked for only while the pointer sits in an edge zone and the list can still move.
    LaunchedEffect(drag.active, view) {
        if (!drag.active) return@LaunchedEffect
        snapshotFlow {
            val y = drag.pointer.y
            val h = drag.bounds.height.toFloat()
            when {
                !drag.active || y < 0f || y > h -> 0f
                y < edgeZone -> -EdgeScrollStepPx
                y > h - edgeZone -> EdgeScrollStepPx
                else -> 0f
            }
        }.collectLatest { step ->
            if (step == 0f) return@collectLatest
            while (drag.active) {
                withFrameNanos { }
                if (view.list.scrollBy(step) == 0f) break
                dragUpdate(drag.pointer)
            }
        }
    }
    // A closed folder hovered for a moment opens, so a drop can go deeper (Finder's spring-loading).
    LaunchedEffect(drag.hover, view) {
        val folder = drag.hover ?: return@LaunchedEffect
        delay(HoverExpandMs)
        if (drag.active && drag.hover == folder) {
            view.expand(folder)
            drag.hover = null
        }
    }

    // ── in-place edit ────────────────────────────────────────────────────────────────────────
    val inlineSlot by rememberUpdatedState(inlineField)
    val finishFor: (InlineEdit) -> (Boolean) -> Unit = remember(view) {
        { edit ->
            { refocus ->
                if (view.inlineEdit == edit) view.inlineEdit = null
                inlineFocused = false
                if (refocus) takeFocus()
            }
        }
    }
    val trackFocus = remember(view) { Modifier.onFocusChanged { inlineFocused = it.hasFocus } }
    // Show the edited row (or the new entry's row) once it exists.
    val editing = view.inlineEdit
    LaunchedEffect(editing, view) {
        val edit = editing ?: return@LaunchedEffect
        val index = snapshotFlow {
            lines.indexOfFirst { l ->
                when (edit) {
                    is InlineEdit.Create -> l.create == edit
                    is InlineEdit.Rename -> l.isRow && l.row.path == edit.path
                }
            }
        }.first { it >= 0 }
        snapshotFlow { view.list.layoutInfo.totalItemsCount > index }.first { it }
        scrollIntoView(view.list, index)
    }
    // Moving the tree's root drops an edit it may no longer show.
    LaunchedEffect(view) {
        var first = true
        snapshotFlow { view.rootPath }.collect { if (!first) view.inlineEdit = null; first = false }
    }

    val cs = MaterialTheme.colorScheme
    Box(modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
        rootRefreshFailed?.let { failed ->
            TreeErrorStrip(failed.message.ifBlank { failed.code }, compact, onRetry = { subs.retry(view.rootPath) })
        }
        val dropTarget = drag.target
        val rootTarget = dropTarget != null && dropTarget == view.rootPath
        Box(Modifier.weight(1f).fillMaxWidth()) {
        LazyColumn(
            Modifier
                .fillMaxSize()
                .then(
                    if (rootTarget) {
                        Modifier.background(cs.primary.copy(alpha = DropTint)).border(1.dp, cs.primary.copy(alpha = 0.6f))
                    } else {
                        Modifier
                    },
                )
                .testTag("editor_tree")
                .then(dragGesture)
                .onPreviewKeyEvent(onKey)
                .focusRequester(focus)
                .focusable(),
            state = view.list,
        ) {
            items(lines, key = { it.key }, contentType = { if (it.isError) 1 else 0 }) { line ->
                val row = line.row
                val create = line.create
                if (create != null) {
                    val slot = inlineSlot
                    TreeNewEntryLine(row.depth, create.folder, compact) { m ->
                        slot?.invoke(create, m.then(trackFocus), finishFor(create))
                    }
                } else if (line.isError) {
                    TreeErrorLine(row.depth, row.error.orEmpty())
                } else {
                    val edit = view.inlineEdit
                    val slot = inlineSlot
                    val nameField: (@Composable (Modifier) -> Unit)? =
                        if (slot != null && edit is InlineEdit.Rename && edit.path == row.path) {
                            { m -> slot(edit, m.then(trackFocus), finishFor(edit)) }
                        } else {
                            null
                        }
                    val inTarget = dropTarget != null && !rootTarget && isWithin(dropTarget, row.path)
                    TreeRowLine(
                        line = line,
                        selected = if (multiSelect) view.isSelected(row.path) else view.selected == row.path,
                        dropTarget = if (inTarget) (if (row.path == dropTarget) DropMark.Folder else DropMark.Inside) else DropMark.None,
                        dragged = drag.active && drag.items.any { isWithin(it, row.path) },
                        picked = drag.picked == row.path,
                        active = activePath == row.path,
                        compact = compact,
                        onClick = onClick,
                        onToggle = onToggle,
                        onLongClick = if (hasMenu) onLongClick else null,
                        onSecondaryClick = if (hasRowMenu) onSecondaryClick else null,
                        menuAt = menuOpen?.takeIf { it.first == row.path }?.second,
                        onMenuDismiss = dismissMenu,
                        menuContent = menuContent,
                        nameField = nameField,
                    )
                }
            }
        }
        if (drag.active) {
            val density = LocalDensity.current
            DragChip(
                items = drag.items,
                firstIsFolder = drag.firstIsFolder,
                refused = drag.refused,
                modifier = Modifier.offset {
                    with(density) { IntOffset(drag.pointer.x.toInt() + 14.dp.roundToPx(), drag.pointer.y.toInt() + 10.dp.roundToPx()) }
                },
            )
        }
        }
        }
        if (isEmpty) {
            // Read only here: a root refresh with rows on screen must not recompose the pane.
            TreePlaceholder(states[view.rootPath] ?: DirState.Unloaded, onRetry = { subs.retry(view.rootPath) })
        }
    }
}

/** The type-ahead prefix: characters typed within [TypeAheadMs] of each other. */
private class TypeAhead {
    private var prefix = ""
    private var last: TimeSource.Monotonic.ValueTimeMark? = null

    fun type(c: Char): String {
        val now = TimeSource.Monotonic.markNow()
        val prev = last
        prefix = if (prev != null && (now - prev).inWholeMilliseconds <= TypeAheadMs) prefix + c else c.toString()
        last = now
        return prefix
    }
}

/** The [TreeKey] for a key-down event, or null when the tree doesn't use it. */
private fun treeKeyOf(e: KeyEvent, typeAhead: TypeAhead): TreeKey? {
    if (e.isCtrlPressed || e.isMetaPressed || e.isAltPressed) return null
    return when (e.key) {
        Key.DirectionUp -> TreeKey.Up
        Key.DirectionDown -> TreeKey.Down
        Key.DirectionLeft -> TreeKey.Left
        Key.DirectionRight -> TreeKey.Right
        Key.Enter, Key.NumPadEnter -> TreeKey.Enter
        Key.MoveHome -> TreeKey.Home
        Key.MoveEnd -> TreeKey.End
        Key.F2 -> TreeKey.Rename
        Key.Delete -> TreeKey.Delete
        else -> {
            val cp = e.utf16CodePoint
            val c = if (cp in 0x21..0xFFFF) cp.toChar() else return null // no space, no controls
            if (c.isLetterOrDigit() || c in "._-") TreeKey.Type(typeAhead.type(c)) else null
        }
    }
}

/** Scroll the least amount that shows line [index] whole. */
private suspend fun scrollIntoView(list: LazyListState, index: Int) {
    if (index < 0) return
    val info = list.layoutInfo
    val item = info.visibleItemsInfo.firstOrNull { it.index == index }
    when {
        item == null -> list.scrollToItem(index)
        item.offset < info.viewportStartOffset -> list.scrollBy((item.offset - info.viewportStartOffset).toFloat())
        item.offset + item.size > info.viewportEndOffset ->
            list.scrollBy((item.offset + item.size - info.viewportEndOffset).toFloat())
    }
}

@Composable
private fun TreePlaceholder(root: DirState, onRetry: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
        when {
            root is DirState.Failed && root.previous == null -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    root.message.ifBlank { root.code },
                    color = cs.error,
                    fontFamily = MonoFontFamily,
                    fontSize = 12.sp,
                )
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = onRetry, modifier = Modifier.testTag("editor_tree_retry")) { Text(localized(Str.files_retry)) }
            }
            root == DirState.Gone -> Text(localized(Str.files_folder_gone), color = cs.onSurfaceVariant, fontSize = 12.sp)
            root.snapshotOrPrevious != null -> Text(localized(Str.files_empty_folder), color = cs.onSurfaceVariant, fontSize = 12.sp)
            else -> CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 1.5.dp, color = cs.onSurfaceVariant)
        }
    }
}

/** One line above the list: the root's refresh failed but its previous rows are still shown. */
@Composable
private fun TreeErrorStrip(message: String, compact: Boolean, onRetry: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .testTag("editor_tree_error")
            .background(cs.errorContainer)
            .heightIn(min = if (compact) RowMinTouch else RowMinDense)
            .padding(start = IndentBase, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            message,
            color = cs.onErrorContainer,
            fontFamily = MonoFontFamily,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onRetry, modifier = Modifier.testTag("editor_tree_retry")) { Text(localized(Str.files_retry), fontSize = 12.sp) }
    }
}

/**
 * One row. [line] compares by value and the click lambdas are remembered by the caller, so on a
 * new snapshot only rows whose values (or selected/active flags) changed recompose.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TreeRowLine(
    line: TreeLine,
    selected: Boolean,
    active: Boolean,
    /** Where this row sits relative to a drag's drop folder. */
    dropTarget: DropMark = DropMark.None,
    /** Being dragged: drawn faint. */
    dragged: Boolean = false,
    /** Touch: held long enough to drag. */
    picked: Boolean = false,
    compact: Boolean,
    onClick: (TreeRow) -> Unit,
    onToggle: (TreeRow) -> Unit,
    onLongClick: ((TreeRow) -> Unit)?,
    onSecondaryClick: ((TreeRow, DpOffset) -> Unit)? = null,
    /** Non-null while this row's menu is open: its anchor inside the row (y unspecified → bottom). */
    menuAt: DpOffset? = null,
    onMenuDismiss: () -> Unit = {},
    menuContent: @Composable ColumnScope.(TreeRow) -> Unit = {},
    /** Non-null while this row is being renamed in place: drawn instead of the name. */
    nameField: (@Composable (Modifier) -> Unit)? = null,
) {
    val cs = MaterialTheme.colorScheme
    val row = line.row
    val entry = row.entry
    val isDir = row.status != RowStatus.FILE
    val expanded = row.status != RowStatus.FILE && row.status != RowStatus.CLOSED
    val alpha = if (entry.ignored) IgnoredAlpha else 1f
    val guide = cs.outlineVariant.copy(alpha = 0.6f)
    val depth = row.depth
    val clickLabel = localized(
        when (row.status) {
            RowStatus.FILE -> Str.files_open
            RowStatus.ERROR -> Str.files_retry
            RowStatus.CLOSED -> Str.files_expand
            else -> Str.files_collapse
        },
    )
    val density = LocalDensity.current
    Box(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .testTag("tree_row:${entry.name}")
                .then(
                    if (onSecondaryClick != null) {
                        // Right-click: read on the Initial pass and drain the gesture so it doesn't also
                        // click the row (the PointerAnchoredMenu idiom).
                        Modifier.pointerInput(row.path, onSecondaryClick) {
                            awaitPointerEventScope {
                                while (true) {
                                    val down = awaitPointerEvent(PointerEventPass.Initial)
                                    if (!down.isSecondaryButtonPress()) continue
                                    val pos = down.changes.firstOrNull()?.position ?: continue
                                    down.changes.forEach { it.consume() }
                                    onSecondaryClick(row, with(density) { DpOffset(pos.x.toDp(), pos.y.toDp()) })
                                    do {
                                        val ev = awaitPointerEvent(PointerEventPass.Initial)
                                        ev.changes.forEach { it.consume() }
                                    } while (ev.changes.any { it.pressed })
                                }
                            }
                        }
                    } else {
                        Modifier
                    },
                )
                .then(
                    when {
                        picked -> Modifier.background(cs.primaryContainer)
                        dropTarget != DropMark.None -> Modifier.background(cs.primary.copy(alpha = DropTint))
                        selected -> Modifier.background(cs.secondaryContainer)
                        else -> Modifier
                    },
                )
                .then(if (dropTarget == DropMark.Folder) Modifier.border(1.dp, cs.primary.copy(alpha = 0.6f)) else Modifier)
                .then(if (dragged) Modifier.alpha(DraggedAlpha) else Modifier)
                .then(
                    // While renamed in place, clicks belong to the name field, not the row.
                    if (nameField != null) {
                        Modifier
                    } else {
                        Modifier.combinedClickable(
                            role = Role.Button,
                            onClickLabel = clickLabel,
                            onLongClickLabel = onLongClick?.let { localized(Str.files_more_actions) },
                            onClick = { onClick(row) },
                            onLongClick = onLongClick?.let { { it(row) } },
                        )
                    },
                )
                .semantics { if (isDir) stateDescription = localized(if (expanded) Str.files_expanded else Str.files_collapsed) }
                .pointerHoverIcon(PointerIcon.Hand)
                .drawBehind { drawIndentGuides(depth, guide) }
                .heightIn(min = if (compact) RowMinTouch else RowMinDense)
                .height(IntrinsicSize.Min)
                .padding(start = IndentStep * depth, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(RowGap),
        ) {
            // The chevron's hit area spans the leading inset and the full row height, so it's more than
            // a 14dp speck; the icon itself stays where the indent guides expect it.
            Box(
                Modifier
                    .fillMaxHeight()
                    .width(IndentBase + ChevronSize)
                    .then(
                        if (isDir) {
                            Modifier
                                .testTag("tree_chevron:${entry.name}")
                                .clickable(role = Role.Button, onClickLabel = localized(if (expanded) Str.files_collapse else Str.files_expand)) { onToggle(row) }
                        } else {
                            Modifier
                        },
                    )
                    .padding(start = IndentBase),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (isDir) FolderChevron(line, alpha)
            }
            if (isDir) {
                Icon(
                    if (expanded) Icons.Filled.FolderOpen else Icons.Filled.Folder,
                    contentDescription = null,
                    tint = cs.onSurfaceVariant.copy(alpha = alpha),
                    modifier = Modifier.size(16.dp),
                )
            } else {
                FileBadgeBox(fileBadge(entry.name, isDir = false), alpha)
            }
            if (nameField != null) {
                nameField(Modifier.weight(1f).padding(vertical = 1.dp))
            } else {
                Text(
                    entry.name,
                    color = cs.onSurface.copy(alpha = alpha),
                    fontFamily = MonoFontFamily,
                    fontSize = 13.sp,
                    fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(vertical = 3.dp),
                )
            }
            if (row.status == RowStatus.LOOP) {
                Text(
                    "↻",
                    color = cs.onSurfaceVariant.copy(alpha = alpha),
                    fontSize = 12.sp,
                    maxLines = 1,
                    modifier = Modifier.clearAndSetSemantics { contentDescription = localized(Str.files_symlink_loop) },
                )
            }
            val git = entry.git
            if (git != null) GitMark(git, alpha)
        }
        if (menuAt != null) {
            // A zero-size anchor at the pointer (or under the row's name), so the menu drops from there.
            Box(
                Modifier
                    .align(if (menuAt.y.isSpecified) Alignment.TopStart else Alignment.BottomStart)
                    .offset(x = menuAt.x, y = if (menuAt.y.isSpecified) menuAt.y else 0.dp)
                    .size(0.dp),
            ) {
                DropdownMenu(expanded = true, onDismissRequest = onMenuDismiss) { menuContent(row) }
            }
        }
    }
}

/**
 * A new entry's temporary row: the same indent, chevron slot and icon as a real row at [depth],
 * with the name [field] where the name would be.
 */
@Composable
private fun TreeNewEntryLine(depth: Int, folder: Boolean, compact: Boolean, field: @Composable (Modifier) -> Unit) {
    val cs = MaterialTheme.colorScheme
    val guide = cs.outlineVariant.copy(alpha = 0.6f)
    Row(
        Modifier
            .fillMaxWidth()
            .testTag("tree_new_entry")
            .drawBehind { drawIndentGuides(depth, guide) }
            .heightIn(min = if (compact) RowMinTouch else RowMinDense)
            .padding(start = IndentStep * depth, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(RowGap),
    ) {
        Spacer(Modifier.width(IndentBase + ChevronSize))
        if (folder) {
            Icon(Icons.Filled.Folder, contentDescription = null, tint = cs.onSurfaceVariant, modifier = Modifier.size(16.dp))
        } else {
            FileBadgeBox(fileBadge("", isDir = false), 1f)
        }
        field(Modifier.weight(1f).padding(vertical = 1.dp))
    }
}

/** The git status letter (or, for "changes inside" a folder, a dot) with a spoken description. */
@Composable
private fun GitMark(letter: String, alpha: Float) {
    val color = gitColor(letter).copy(alpha = alpha)
    val spoken = Modifier.clearAndSetSemantics { contentDescription = gitDescription(letter) }
    if (letter == "*") {
        Box(spoken.size(6.dp).background(color, CircleShape))
    } else {
        Text(
            letter,
            color = color,
            fontFamily = MonoFontFamily,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            modifier = spoken,
        )
    }
}

private fun gitDescription(letter: String): String = when (letter) {
    "M" -> localized(Str.files_git_modified)
    "A" -> localized(Str.files_git_added)
    "D" -> localized(Str.files_git_deleted)
    "R" -> localized(Str.files_git_renamed)
    "?" -> localized(Str.files_git_untracked)
    "U" -> localized(Str.files_git_conflict)
    "*" -> localized(Str.files_git_changes_inside)
    else -> localized(Str.files_git_other, letter)
}

/** Chevron, or — for a folder still loading — a small spinner, but only after [SpinnerDelayMs]. */
@Composable
private fun FolderChevron(line: TreeLine, alpha: Float) {
    val row = line.row
    val cs = MaterialTheme.colorScheme
    var showSpinner by remember(row.path) { mutableStateOf(false) }
    LaunchedEffect(row.path, row.status) {
        showSpinner = false
        if (row.status == RowStatus.LOADING) { delay(SpinnerDelayMs); showSpinner = true }
    }
    if (row.status == RowStatus.LOADING && showSpinner) {
        CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.5.dp, color = cs.onSurfaceVariant)
    } else {
        Icon(
            if (row.status == RowStatus.OPEN || row.status == RowStatus.LOADING || row.status == RowStatus.ERROR) {
                Icons.Filled.KeyboardArrowDown
            } else {
                Icons.Filled.ChevronRight
            },
            contentDescription = null,
            tint = cs.onSurfaceVariant.copy(alpha = alpha),
            modifier = Modifier.size(ChevronSize),
        )
    }
}

@Composable
private fun TreeErrorLine(depth: Int, message: String) {
    val cs = MaterialTheme.colorScheme
    val guide = cs.outlineVariant.copy(alpha = 0.6f)
    Text(
        message,
        color = cs.error,
        fontFamily = MonoFontFamily,
        fontSize = 11.sp,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .fillMaxWidth()
            .drawBehind { drawIndentGuides(depth + 1, guide) }
            .padding(start = IndentStep * (depth + 1) + IndentBase + 20.dp, end = 8.dp, top = 1.dp, bottom = 3.dp),
    )
}

/** A 1-px vertical line per ancestor level, centred under that level's chevron. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawIndentGuides(depth: Int, color: Color) {
    if (depth <= 0) return
    val step = IndentStep.toPx()
    val base = IndentBase.toPx() + 7.dp.toPx()
    for (i in 0 until depth) {
        val x = base + i * step
        drawLine(color, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1f)
    }
}

@Composable
private fun gitColor(letter: String): Color {
    val cs = MaterialTheme.colorScheme
    return when (letter) {
        "M", "*" -> Color(0xFFE2A03F)
        "A", "R", "?" -> Color(0xFF4EAA25)
        "D" -> cs.error
        "U" -> Color(0xFFCE422B)
        else -> cs.onSurfaceVariant
    }
}


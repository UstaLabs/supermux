// The Files pane's side of drag-to-move (#195): running a move on the fleet's scope, the
// "already exists" question, the Undo bar (and ⌘Z), and the chip that follows the pointer.
package dev.supermux.ui.files

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.supermux.fs.FileSystemService
import dev.supermux.fs.snapshotOrPrevious
import dev.supermux.ui.i18n.Plurals
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.localized
import dev.supermux.ui.i18n.localizedPlural
import dev.supermux.ui.theme.MonoFontFamily
import dev.supermux.ui.widgets.AlertDialog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How long the "Moved …" bar stays up. ⌘Z keeps working after it goes, until the next move. */
private const val NoticeMs = 8_000L

/** The last move, for Undo. [replaced] went to the trash and do not come back with it. */
@Immutable
data class LastMove(val moved: List<MovedEntry>, val replaced: List<String>)

/** The bar's text, and whether it offers Undo. [id] makes a repeat of the same text a new notice. */
@Immutable
data class MoveNotice(val text: String, val undo: Boolean, val id: Long)

/**
 * A pane's moves: the one running, its open question, the last one Undo takes back, and the bar.
 * Kept in [TreeViewEdits], so a rotation or a width change keeps the question and the Undo.
 */
class TreeMoves {
    var busy by mutableStateOf(false)
    var conflict by mutableStateOf<MoveConflict?>(null)
        private set
    private var pending: CompletableDeferred<ConflictAnswer>? = null
    var last by mutableStateOf<LastMove?>(null)
    var notice by mutableStateOf<MoveNotice?>(null)
    private var noticeIds = 0L

    internal suspend fun ask(c: MoveConflict): ConflictAnswer {
        val d = CompletableDeferred<ConflictAnswer>()
        pending = d
        conflict = c
        return try { d.await() } finally { if (conflict == c) conflict = null; pending = null }
    }

    fun answer(a: ConflictAnswer) {
        conflict = null
        pending?.complete(a)
    }

    internal fun show(text: String, undo: Boolean) { notice = MoveNotice(text, undo, ++noticeIds) }
}

/** Whether [path]'s entry is a folder, from its parent's listing (a move's "keep both" name keeps a folder's dots). */
private fun FileSystemService.isFolder(path: String): Boolean {
    val parent = parentOf(path) ?: return true
    return dir(parent).value.snapshotOrPrevious?.entries?.firstOrNull { it.name == displayName(path) }?.isDirLike ?: false
}

/**
 * Move [items] into [target] on [scope] (the fleet's, so a rotation does not cut it off), then: the
 * open folders and the selection follow, [target] opens so the moved rows show, the tabs open on a
 * moved file follow it ([onEntryMoved]), and the bar says what happened, with Undo.
 */
fun startMove(
    scope: CoroutineScope,
    fileSystem: FileSystemService,
    view: TreeViewState,
    items: List<String>,
    target: String,
    onEntryMoved: (oldAbsolutePath: String, newAbsolutePath: String?) -> Unit,
) {
    val moves = view.edits.moves
    if (moves.busy || dropVerdict(items, target) != DropVerdict.Moves) return
    moves.busy = true
    scope.launch {
        val out = try {
            moveEntries(fileSystem, items, target, isFolder = { fileSystem.isFolder(it) }, ask = moves::ask)
        } finally {
            moves.busy = false
        }
        for (r in out.replaced) onEntryMoved(r, null)
        applyMoved(view, out.moved, onEntryMoved)
        if (out.moved.isNotEmpty() && target != view.rootPath && isWithin(view.rootPath, target)) {
            view.reveal(target)
            view.expand(target)
        }
        if (out.moved.isNotEmpty()) view.selectAll(out.moved.map { it.to })
        if (out.moved.isNotEmpty()) moves.last = LastMove(out.moved, out.replaced)
        val text = when {
            out.failed.isNotEmpty() -> failureText(out.failed) { p, m -> localized(Str.files_move_failed, p, m) }
            out.moved.size == 1 -> localized(Str.files_moved_one, displayName(out.moved[0].to), displayName(target))
            out.moved.isNotEmpty() -> localizedPlural(Plurals.files_moved_many, out.moved.size, out.moved.size, displayName(target))
            else -> null
        }
        if (text != null) moves.show(text, undo = out.moved.isNotEmpty())
    }
}

/** Take the last move back (Undo / ⌘Z). Nothing to undo → false. */
fun undoLastMove(
    scope: CoroutineScope,
    fileSystem: FileSystemService,
    view: TreeViewState,
    onEntryMoved: (oldAbsolutePath: String, newAbsolutePath: String?) -> Unit,
): Boolean {
    val moves = view.edits.moves
    val last = moves.last ?: return false
    if (moves.busy) return true
    moves.last = null
    moves.busy = true
    scope.launch {
        val out = try { moveBack(fileSystem, last.moved) } finally { moves.busy = false }
        applyMoved(view, out.moved, onEntryMoved)
        if (out.moved.isNotEmpty()) view.selectAll(out.moved.map { it.to })
        val text = when {
            out.failed.isNotEmpty() -> failureText(out.failed) { p, m -> localized(Str.files_move_back_failed, p, m) }
            last.replaced.isNotEmpty() -> localized(Str.files_moved_back_trash)
            else -> localized(Str.files_moved_back)
        }
        moves.show(text, undo = false)
    }
    return true
}

private fun failureText(failed: List<MoveFailure>, one: (String, String) -> String): String {
    val first = one(displayName(failed[0].path), failed[0].message)
    return if (failed.size == 1) first else localized(Str.files_move_failed_more, first, failed.size - 1)
}

/** Carry the pane's open folders and selection along with [moved], and tell the host so tabs follow. */
private fun applyMoved(
    view: TreeViewState,
    moved: List<MovedEntry>,
    onEntryMoved: (oldAbsolutePath: String, newAbsolutePath: String?) -> Unit,
) {
    if (moved.isEmpty()) return
    val open = followMoves(view.expanded, moved)
    view.collapseAll()
    open.forEach(view::expand)
    for (m in moved) onEntryMoved(m.from, m.to)
}

/** The "already exists" question of the move in flight, if it has one. */
@Composable
fun MoveConflictDialog(moves: TreeMoves) {
    val c = moves.conflict ?: return
    var toRest by remember(c) { mutableStateOf(false) }
    val answer = { choice: ConflictChoice -> moves.answer(ConflictAnswer(choice, toRest)) }
    AlertDialog(
        onDismissRequest = { answer(ConflictChoice.Skip) },
        title = { Text(localized(Str.files_move_conflict_title, c.name, displayName(c.folder))) },
        text = {
            Column {
                Text(localized(Str.files_move_conflict_body))
                if (c.remaining > 0) {
                    Row(
                        Modifier
                            .padding(top = 12.dp)
                            .testTag("move_conflict_rest")
                            .toggleable(value = toRest, role = Role.Checkbox, onValueChange = { toRest = it }),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = toRest, onCheckedChange = null)
                        Spacer(Modifier.size(8.dp))
                        Text(localizedPlural(Plurals.files_move_apply_rest, c.remaining, c.remaining))
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { answer(ConflictChoice.Skip) }, modifier = Modifier.testTag("move_conflict_skip")) { Text(localized(Str.files_move_skip)) }
                TextButton(onClick = { answer(ConflictChoice.KeepBoth) }, modifier = Modifier.testTag("move_conflict_keep_both")) { Text(localized(Str.files_move_keep_both)) }
                TextButton(onClick = { answer(ConflictChoice.Replace) }, modifier = Modifier.testTag("move_conflict_replace")) {
                    Text(localized(Str.files_move_replace), color = MaterialTheme.colorScheme.error)
                }
            }
        },
    )
}

/** The bar under the tree: what the last move did, with Undo, for [NoticeMs]. */
@Composable
fun MoveNoticeBar(moves: TreeMoves, onUndo: () -> Unit, modifier: Modifier = Modifier) {
    val n = moves.notice
    val busy = moves.busy
    LaunchedEffect(n?.id) {
        if (n == null) return@LaunchedEffect
        delay(NoticeMs)
        if (moves.notice?.id == n.id) moves.notice = null
    }
    if (n == null && !busy) return
    val cs = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.padding(8.dp).widthIn(max = 420.dp).testTag("move_notice"),
        shape = RoundedCornerShape(8.dp),
        color = cs.inverseSurface,
        contentColor = cs.inverseOnSurface,
        shadowElevation = 4.dp,
    ) {
        Row(Modifier.padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (busy) localized(Str.files_moving) else n?.text.orEmpty(),
                fontSize = 13.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false).padding(vertical = 10.dp),
            )
            if (!busy && n != null) {
                if (n.undo && moves.last != null) {
                    TextButton(onClick = onUndo, modifier = Modifier.testTag("move_undo")) {
                        Text(localized(Str.files_move_undo), color = cs.inversePrimary)
                    }
                } else {
                    TextButton(onClick = { moves.notice = null }, modifier = Modifier.testTag("move_notice_dismiss")) {
                        Text(localized(Str.files_dismiss), color = cs.inversePrimary)
                    }
                }
            }
        }
    }
}

/** The chip under the pointer while dragging: the first entry's name, and how many are going. */
@Composable
internal fun DragChip(items: List<String>, firstIsFolder: Boolean, refused: Boolean, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.testTag("tree_drag_chip"),
        shape = RoundedCornerShape(6.dp),
        color = cs.surfaceContainerHighest,
        shadowElevation = 6.dp,
        tonalElevation = 2.dp,
    ) {
        Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (firstIsFolder) {
                    Icon(Icons.Filled.Folder, contentDescription = null, tint = cs.onSurfaceVariant, modifier = Modifier.size(14.dp))
                } else {
                    FileBadgeBox(fileBadge(displayName(items.firstOrNull().orEmpty()), isDir = false), 1f)
                }
                Text(
                    displayName(items.firstOrNull().orEmpty()),
                    fontFamily = MonoFontFamily,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 220.dp),
                )
                if (items.size > 1) {
                    Text(
                        items.size.toString(),
                        color = cs.onPrimary,
                        fontSize = 11.sp,
                        modifier = Modifier
                            .background(cs.primary, CircleShape)
                            .padding(horizontal = 6.dp, vertical = 1.dp)
                            .testTag("tree_drag_count"),
                    )
                }
            }
            if (refused) {
                Text(localized(Str.files_move_into_itself), color = cs.error, fontSize = 11.sp, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

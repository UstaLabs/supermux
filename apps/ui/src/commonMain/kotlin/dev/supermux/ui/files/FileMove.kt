// Moving entries between folders in the Files tree (#195): which of the selected entries a drag
// carries, where a drop is allowed, and the host `/fs/ops` moves behind it — asking about a name that
// is taken, and moving everything back on Undo. Paths are ABSOLUTE host paths, like the tree's.
package dev.supermux.ui.files

import androidx.compose.runtime.Immutable
import dev.supermux.fs.FileSystemService
import dev.supermux.fs.FsOpRequest
import dev.supermux.fs.hostJoin
import dev.supermux.fs.hostRelativePath
import dev.supermux.fs.sameHostPath
import dev.supermux.net.FsException
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.localized

/**
 * The entries a drag of [selection] carries, in [order] (the tree's row order; entries not in it go
 * last): an entry inside another selected folder goes with that folder, not on its own.
 */
fun dragItems(selection: Collection<String>, order: List<String> = emptyList()): List<String> {
    val rank = order.withIndex().associate { (i, p) -> p to i }
    val distinct = selection.distinct()
    return distinct
        .filter { p -> distinct.none { other -> other != p && isWithin(other, p) } }
        .sortedBy { rank[it] ?: Int.MAX_VALUE }
}

/** Why dropping [items] on [target] does nothing or is refused. */
enum class DropVerdict {
    /** It moves at least one entry. */
    Moves,
    /** Every entry is already in [target]: nothing to do, nothing highlighted. */
    AlreadyThere,
    /** A folder into itself or a folder inside it. */
    IntoItself,
}

fun dropVerdict(items: List<String>, target: String): DropVerdict = when {
    items.isEmpty() -> DropVerdict.AlreadyThere
    items.any { sameHostPath(it, target) || isWithin(it, target) } -> DropVerdict.IntoItself
    items.all { p -> parentOf(p)?.let { sameHostPath(it, target) } == true } -> DropVerdict.AlreadyThere
    else -> DropVerdict.Moves
}

/**
 * The [n]th "keep both" name for [name] (n ≥ 2), Finder's way: `notes 2.txt`, `src 2`, `.env 2`,
 * `archive.tar 2.gz`. A folder never splits off an extension.
 */
fun keepBothName(name: String, n: Int, folder: Boolean): String {
    val dot = name.lastIndexOf('.')
    return if (folder || dot <= 0) "$name $n" else "${name.substring(0, dot)} $n${name.substring(dot)}"
}

/** What to do about an entry whose name is already taken in the folder it is moved into. */
enum class ConflictChoice { Replace, KeepBoth, Skip }

/** One name clash, put to the user: [from] is moved into [folder], which already holds [name]. */
@Immutable
data class MoveConflict(
    val from: String,
    val folder: String,
    val name: String,
    /** Entries still to move after this one: "apply to the rest" is offered when there are any. */
    val remaining: Int,
)

/** The user's answer to a [MoveConflict]; [toRest] answers every later clash of this move the same way. */
data class ConflictAnswer(val choice: ConflictChoice, val toRest: Boolean = false)

/** One entry that moved: [from] → [to]. */
@Immutable
data class MovedEntry(val from: String, val to: String)

/** One entry that could not move, and the broker's reason (see [fsOpErrorMessage]). */
@Immutable
data class MoveFailure(val path: String, val message: String)

/** What a move (or an undo) did. [replaced] are entries that went to the trash to make room. */
@Immutable
data class MoveOutcome(
    val moved: List<MovedEntry> = emptyList(),
    val replaced: List<String> = emptyList(),
    val failed: List<MoveFailure> = emptyList(),
    val skipped: Int = 0,
)

private const val KeepBothTries = 99

private fun isTaken(e: Throwable) = fsOpErrorCode(e) == "EEXIST" || (fsOpErrorCode(e) == null && e is FsException && e.status == 409)

/**
 * Move each of [items] into [target] on the host. An entry already in [target] is left alone; a
 * folder is never moved into itself. A taken name is put to [ask] (Replace moves the one there to
 * the trash first; Keep both picks `name 2`, `name 3`, …). Runs the moves one by one, so a failure
 * leaves the others done and reported.
 */
suspend fun moveEntries(
    fileSystem: FileSystemService,
    items: List<String>,
    target: String,
    isFolder: (String) -> Boolean,
    ask: suspend (MoveConflict) -> ConflictAnswer,
): MoveOutcome {
    val moved = ArrayList<MovedEntry>()
    val replaced = ArrayList<String>()
    val failed = ArrayList<MoveFailure>()
    var skipped = 0
    var standing: ConflictChoice? = null
    for ((i, from) in items.withIndex()) {
        if (sameHostPath(from, target) || isWithin(from, target)) { skipped++; continue }
        if (parentOf(from)?.let { sameHostPath(it, target) } == true) { skipped++; continue }
        val name = displayName(from)
        val dest = childOf(target, name)
        val first = fileSystem.op(FsOpRequest(op = "move", path = from, to = dest))
        val err = first.exceptionOrNull()
        if (err == null) { moved += MovedEntry(from, dest); continue }
        if (!isTaken(err)) { failed += MoveFailure(from, fsOpErrorMessage(err)); continue }
        val choice = standing ?: ask(MoveConflict(from, target, name, remaining = items.size - i - 1)).let { a ->
            if (a.toRest) standing = a.choice
            a.choice
        }
        when (choice) {
            ConflictChoice.Skip -> skipped++
            ConflictChoice.Replace -> {
                // The one in the way holds what is being moved (dragging `a/b/a` up into `a`'s folder):
                // trashing it would trash the source too.
                if (isWithin(dest, from)) {
                    failed += MoveFailure(from, localized(Str.files_move_replace_holds, name))
                    continue
                }
                val trashed = fileSystem.op(FsOpRequest(op = "delete", path = dest)).exceptionOrNull()
                if (trashed != null) { failed += MoveFailure(from, fsOpErrorMessage(trashed)); continue }
                replaced += dest
                val r = fileSystem.op(FsOpRequest(op = "move", path = from, to = dest)).exceptionOrNull()
                if (r == null) moved += MovedEntry(from, dest) else failed += MoveFailure(from, fsOpErrorMessage(r))
            }
            ConflictChoice.KeepBoth -> {
                val folder = isFolder(from)
                var done = false
                for (n in 2..KeepBothTries) {
                    val to = childOf(target, keepBothName(name, n, folder))
                    val r = fileSystem.op(FsOpRequest(op = "move", path = from, to = to)).exceptionOrNull()
                    if (r == null) { moved += MovedEntry(from, to); done = true; break }
                    if (!isTaken(r)) { failed += MoveFailure(from, fsOpErrorMessage(r)); done = true; break }
                }
                if (!done) failed += MoveFailure(from, localized(Str.files_name_exists))
            }
        }
    }
    return MoveOutcome(moved, replaced, failed, skipped)
}

/**
 * Undo [moved]: each entry back where it came from, last first (so a folder moved after something
 * inside it comes back before it). The entries that came back are [MoveOutcome.moved] (to → from).
 */
suspend fun moveBack(fileSystem: FileSystemService, moved: List<MovedEntry>): MoveOutcome {
    val back = ArrayList<MovedEntry>()
    val failed = ArrayList<MoveFailure>()
    for (m in moved.asReversed()) {
        val r = fileSystem.op(FsOpRequest(op = "move", path = m.to, to = m.from)).exceptionOrNull()
        if (r == null) back += MovedEntry(m.to, m.from) else failed += MoveFailure(m.to, fsOpErrorMessage(r))
    }
    return MoveOutcome(moved = back, failed = failed)
}

/**
 * [paths] with every path at or under a moved entry's old path carried to its new one — the open
 * folders and the selection follow what moved.
 */
fun followMoves(paths: Set<String>, moved: List<MovedEntry>): Set<String> =
    paths.mapTo(LinkedHashSet()) { p -> followMove(p, moved) }

fun followMove(path: String, moved: List<MovedEntry>): String {
    for (m in moved) {
        val rel = hostRelativePath(m.from, path) ?: continue
        return hostJoin(m.to, rel)
    }
    return path
}

// The Files tree's row actions (spec 2026-09-27 §5): a context menu (long-press / right-click)
// with New file / New folder / Rename / Delete / Copy path, the name and delete-confirm dialogs, and
// the host `/fs/ops` calls behind them. Paths here are ABSOLUTE host paths, like the tree's.
package dev.supermux.ui.files

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.supermux.fs.FileSystemService
import dev.supermux.fs.FsOpRequest
import dev.supermux.fs.isWindowsHostPath
import dev.supermux.fs.sameHostSegment
import dev.supermux.fs.snapshotOrPrevious
import dev.supermux.net.FsException
import dev.supermux.ui.adaptive.LocalHardwareKeyboard
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.localized
import dev.supermux.ui.platform.LocalPlatform
import dev.supermux.ui.retain.rememberRetainedScope
import dev.supermux.ui.widgets.AlertDialog
import dev.supermux.ui.widgets.DropdownMenuItem
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Which dialog a row action opened. */
@Immutable
sealed interface FileTreeDialog {
    /** New file / folder inside [parent]. */
    data class NewEntry(val parent: String, val folder: Boolean) : FileTreeDialog
    data class Rename(val path: String) : FileTreeDialog
    data class Delete(val path: String, val folder: Boolean) : FileTreeDialog
}

/**
 * Why [name] can't be used as a new name in a folder holding [siblings], or null when it can.
 * [current] is the entry's own name on a rename (keeping it is not a clash). An empty name is
 * invalid but gets an empty message: the dialog just keeps its button disabled. Leading/trailing
 * whitespace is refused rather than trimmed, so what is created is exactly what was typed.
 */
fun validateNewName(name: String, siblings: Collection<String>, current: String? = null, inFolder: String? = null): String? {
    // The folder the name goes in says whose rules apply: a Windows host's under a drive or a share.
    val windows = inFolder != null && isWindowsHostPath(inFolder)
    val reserved = if (windows) name.firstOrNull { it in WINDOWS_RESERVED_CHARS } else null
    return when {
        name.isBlank() -> ""
        name != current && name != name.trim() -> localized(Str.files_name_space)
        '/' in name -> localized(Str.files_name_slash)
        '\u0000' in name -> localized(Str.files_name_null)
        name == "." || name == ".." -> localized(Str.files_name_dots, name)
        reserved != null -> localized(Str.files_name_reserved_char, reserved.toString())
        windows && WINDOWS_DEVICE_NAME.matches(name) -> localized(Str.files_name_windows_device, name)
        windows && name != current && name.endsWith('.') -> localized(Str.files_name_trailing_dot)
        // A Windows host names a file whatever its letter case; a rename that only changes the case is the same file.
        name != current && siblings.any { it != current && sameHostSegment(it, name, windows) } -> localized(Str.files_name_exists)
        else -> null
    }
}

// What a Windows host refuses in a name besides `/` and NUL (refused everywhere): Win32's reserved characters, and its
// device names with or without an extension (`NUL.txt` is `NUL`).
private const val WINDOWS_RESERVED_CHARS = "\\:*?\"<>|"
private val WINDOWS_DEVICE_NAME = Regex("^(CON|PRN|AUX|NUL|COM[0-9]|LPT[0-9])(\\..*)?$", RegexOption.IGNORE_CASE)

/** The `error` code of a failed `/fs/ops` call (the body is `{error: code, message}`), or null. */
fun fsOpErrorCode(e: Throwable): String? {
    val obj = runCatching { Json.parseToJsonElement(e.message.orEmpty()).jsonObject }.getOrNull() ?: return null
    return obj["error"]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }
}

/** A user-facing message for a failed `/fs/ops` call (the body is `{error: code, message}`). */
fun fsOpErrorMessage(e: Throwable): String {
    val body = e.message.orEmpty()
    val obj = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
    val code = fsOpErrorCode(e)
    val message = obj?.get("message")?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }
    return when {
        code == "EEXIST" || (code == null && e is FsException && e.status == 409) -> localized(Str.files_name_exists)
        code == "EACCES" || code == "EPERM" -> localized(Str.files_error_permission)
        code == "ENOENT" -> localized(Str.files_error_gone)
        !message.isNullOrBlank() -> message
        obj == null && body.isNotBlank() -> body
        else -> code ?: localized(Str.files_error_generic)
    }
}

/** Where "New file…" / "New folder…" create: inside a folder row, beside a file row. */
fun newEntryParent(row: TreeRow): String =
    if (row.status == RowStatus.FILE) parentOf(row.path) ?: "/" else row.path

/**
 * [FileTreeView] plus its row actions: the context menu, F2 → rename, Delete → move to trash, and
 * the dialogs. [onOpenFile] gets an absolute path (the host decides what "outside the workdir" means).
 *
 * With a hardware keyboard ([LocalHardwareKeyboard]) New file / New folder / Rename happen IN PLACE
 * (VS Code-style: a name field in the row, Enter commits, Esc cancels, blur commits a valid name);
 * touch-only devices get the dialogs. Delete always confirms in a dialog. Both paths run the same
 * ops and post-op updates ([createEntry] / [afterCreate], [renameEntry] / [afterRename]).
 *
 * [onEntryMoved] fires after a SUCCESSFUL rename (`old → new`) or delete (`old → null`), with
 * absolute paths, so the host can deal with editor tabs open on or under the old path (see
 * `applyEntryMoved` in WorkspaceSession.kt / EditorState.kt) — otherwise their next Save would
 * write to a path that no longer exists.
 *
 * Entries are moved by dragging them onto a folder (#195, see [FileTreeView]'s `onMove`): a taken name
 * is asked about ([MoveConflictDialog]), and the bar under the tree (or ⌘Z / Ctrl+Z) undoes the move.
 *
 * The open dialog / in-place edit is [TreeViewState.dialog] / [TreeViewState.inlineEdit], so the
 * pane header can open one too (New file… / New folder… at the tree's root, via
 * [TreeViewState.startAction]).
 */
@Composable
fun FileTreeWithActions(
    fileSystem: FileSystemService,
    view: TreeViewState,
    onOpenFile: (absolutePath: String) -> Unit,
    modifier: Modifier = Modifier,
    activePath: String? = null,
    revealActive: Boolean = true,
    compact: Boolean = false,
    onEntryMoved: (oldAbsolutePath: String, newAbsolutePath: String?) -> Unit = { _, _ -> },
) {
    val inline = LocalHardwareKeyboard.current
    // Moves run on the fleet's scope, like the dialogs' ops: a rotation must not cut one off half done.
    val moveScope = rememberRetainedScope()
    val moved by rememberUpdatedState(onEntryMoved)
    val undo = { undoLastMove(moveScope, fileSystem, view) { o, n -> moved(o, n) } }
    Box(modifier) {
    FileTreeView(
        fileSystem = fileSystem,
        view = view,
        onOpenFile = onOpenFile,
        modifier = Modifier.fillMaxSize(),
        activePath = activePath,
        revealActive = revealActive,
        compact = compact,
        onRename = { view.startAction(FileTreeDialog.Rename(it.path), inline) },
        onDelete = { view.startAction(FileTreeDialog.Delete(it.path, folder = it.status != RowStatus.FILE), inline) },
        rowMenu = { row, dismiss ->
            FileTreeMenuItems(row, workdir = view.workdir, dismiss = dismiss, onDialog = { view.startAction(it, inline) })
        },
        inlineField = { edit, fieldModifier, finish ->
            InlineEditField(edit, fileSystem, view, onOpenFile, onEntryMoved, finish, fieldModifier)
        },
        onMove = { items, target -> startMove(moveScope, fileSystem, view, items, target) { o, n -> moved(o, n) } },
        onUndo = undo,
    )
    MoveNoticeBar(view.edits.moves, onUndo = { undo() }, modifier = Modifier.align(Alignment.BottomCenter))
    }
    MoveConflictDialog(view.edits.moves)
    view.dialog?.let { d ->
        // Keyed, so one dialog's typed name / error / busy flag never leaks into the next.
        key(d) {
            FileTreeDialogs(d, fileSystem, view, onOpenFile, onDismiss = { view.dialog = null }, onEntryMoved = onEntryMoved)
        }
    }
}

/** The in-place name field for [edit], wired to the same ops and post-op updates as the dialogs. */
@Composable
private fun InlineEditField(
    edit: InlineEdit,
    fileSystem: FileSystemService,
    view: TreeViewState,
    onOpenFile: (absolutePath: String) -> Unit,
    onEntryMoved: (oldAbsolutePath: String, newAbsolutePath: String?) -> Unit,
    finish: (refocusTree: Boolean) -> Unit,
    modifier: Modifier,
) {
    when (edit) {
        is InlineEdit.Create -> InlineNameField(
            initial = "",
            current = null,
            folder = edit.folder,
            siblings = siblingNames(fileSystem, edit.parent),
            inFolder = edit.parent,
            placeholder = localized(if (edit.folder) Str.files_folder_name else Str.files_file_name),
            typed = view.typedName { nameFieldValue("", edit.folder) },
            op = view.fileOp(),
            onSubmit = { name -> createEntry(fileSystem, edit.parent, name, edit.folder) },
            onDone = { name, refocus ->
                afterCreate(view, edit.parent, name, edit.folder, onOpenFile)
                finish(refocus)
            },
            onCancel = finish,
            modifier = modifier,
        )
        is InlineEdit.Rename -> {
            val old = edit.path
            val oldName = displayName(old)
            val folder = view.isExpanded(old) || isFolderRow(fileSystem, old)
            InlineNameField(
                initial = oldName,
                current = oldName,
                folder = folder,
                siblings = siblingNames(fileSystem, parentOf(old) ?: "/"),
                inFolder = parentOf(old),
                placeholder = null,
                typed = view.typedName { nameFieldValue(oldName, folder) },
                op = view.fileOp(),
                onSubmit = { name -> renameEntry(fileSystem, old, name) },
                onDone = { name, refocus ->
                    afterRename(view, old, name, onEntryMoved)
                    finish(refocus)
                },
                onCancel = finish,
                modifier = modifier,
            )
        }
    }
}

/** Whether [path]'s entry in its parent's listing is a folder (a rename selects a folder's whole name). */
@Composable
private fun isFolderRow(fileSystem: FileSystemService, path: String): Boolean {
    val parent = parentOf(path) ?: return true
    val state by remember(fileSystem, parent) { fileSystem.dir(parent) }.collectAsState()
    return state.snapshotOrPrevious?.entries?.firstOrNull { it.name == displayName(path) }?.isDirLike ?: false
}

/** Create [name] inside [parent]: a folder when [folder], else an empty file. */
suspend fun createEntry(fileSystem: FileSystemService, parent: String, name: String, folder: Boolean): Result<Unit> =
    fileSystem.op(FsOpRequest(op = if (folder) "mkdir" else "touch", path = childOf(parent, name)))

/**
 * After a successful create: open the folder it went into (and the folders above it) so the new row
 * shows, select it, and open a new FILE in the editor.
 */
fun afterCreate(view: TreeViewState, parent: String, name: String, folder: Boolean, onOpenFile: (String) -> Unit) {
    val path = childOf(parent, name)
    if (parent != view.rootPath && isWithin(view.rootPath, parent)) {
        view.reveal(parent)
        view.expand(parent)
    }
    view.selected = path
    if (!folder) onOpenFile(path)
}

/** Rename [old] to [name] in the same folder; keeping the name is a success with no request. */
suspend fun renameEntry(fileSystem: FileSystemService, old: String, name: String): Result<Unit> {
    val parent = parentOf(old) ?: "/"
    return if (name == displayName(old)) Result.success(Unit)
    else fileSystem.op(FsOpRequest(op = "rename", path = old, to = childOf(parent, name)))
}

/**
 * After a successful rename: carry the expanded state and the selection over to the new path, and
 * tell the host ([onEntryMoved]) so open editor tabs follow.
 */
fun afterRename(
    view: TreeViewState,
    old: String,
    name: String,
    onEntryMoved: (oldAbsolutePath: String, newAbsolutePath: String?) -> Unit,
) {
    val new = childOf(parentOf(old) ?: "/", name)
    if (new == old) return
    val wasOpen = old in view.expanded
    view.prune(old)
    if (wasOpen) view.expand(new)
    val sel = view.selected
    if (sel != null && isWithin(old, sel)) view.selected = new + sel.removePrefix(old)
    onEntryMoved(old, new)
}

/** The menu rows for [row]. Picking one dismisses the menu first. */
@Composable
fun ColumnScope.FileTreeMenuItems(
    row: TreeRow,
    workdir: String,
    dismiss: () -> Unit,
    onDialog: (FileTreeDialog) -> Unit,
) {
    val platform = LocalPlatform.current
    val parent = newEntryParent(row)
    val folder = row.status != RowStatus.FILE
    DropdownMenuItem(
        text = { Text(localized(Str.files_new_file_menu)) },
        modifier = Modifier.testTag("tree_menu_new_file"),
        onClick = { dismiss(); onDialog(FileTreeDialog.NewEntry(parent, folder = false)) },
    )
    DropdownMenuItem(
        text = { Text(localized(Str.files_new_folder_menu)) },
        modifier = Modifier.testTag("tree_menu_new_folder"),
        onClick = { dismiss(); onDialog(FileTreeDialog.NewEntry(parent, folder = true)) },
    )
    MenuDivider()
    DropdownMenuItem(
        text = { Text(localized(Str.files_rename_menu)) },
        modifier = Modifier.testTag("tree_menu_rename"),
        onClick = { dismiss(); onDialog(FileTreeDialog.Rename(row.path)) },
    )
    DropdownMenuItem(
        text = { Text(localized(Str.files_delete_menu)) },
        modifier = Modifier.testTag("tree_menu_delete"),
        onClick = { dismiss(); onDialog(FileTreeDialog.Delete(row.path, folder)) },
    )
    MenuDivider()
    DropdownMenuItem(
        text = { Text(localized(Str.files_copy_path)) },
        modifier = Modifier.testTag("tree_menu_copy_path"),
        onClick = { dismiss(); platform.copyToClipboard(row.path) },
    )
    val relative = relativeToWorkdir(workdir, row.path)?.takeIf { it != "." }
    if (relative != null) {
        DropdownMenuItem(
            text = { Text(localized(Str.files_copy_relative_path)) },
            modifier = Modifier.testTag("tree_menu_copy_relative_path"),
            onClick = { dismiss(); platform.copyToClipboard(relative) },
        )
    }
}

@Composable
private fun MenuDivider() {
    HorizontalDivider(
        Modifier.padding(vertical = 4.dp),
        thickness = 0.5.dp,
        color = MaterialTheme.colorScheme.outlineVariant,
    )
}

/** The dialog for [dialog]; on success it updates [view] (expand / select) and closes. */
@Composable
fun FileTreeDialogs(
    dialog: FileTreeDialog,
    fileSystem: FileSystemService,
    view: TreeViewState,
    onOpenFile: (absolutePath: String) -> Unit,
    onDismiss: () -> Unit,
    onEntryMoved: (oldAbsolutePath: String, newAbsolutePath: String?) -> Unit = { _, _ -> },
) {
    when (dialog) {
        is FileTreeDialog.NewEntry -> {
            val parent = dialog.parent
            NameDialog(
                title = localized(if (dialog.folder) Str.files_new_folder else Str.files_new_file),
                confirmLabel = localized(Str.files_create),
                initial = "",
                current = null,
                folder = dialog.folder,
                siblings = siblingNames(fileSystem, parent),
                inFolder = parent,
                typed = view.typedName { nameFieldValue("", dialog.folder) },
                op = view.fileOp(),
                onSubmit = { name -> createEntry(fileSystem, parent, name, dialog.folder) },
                onDone = { name ->
                    afterCreate(view, parent, name, dialog.folder, onOpenFile)
                    onDismiss()
                },
                onDismiss = onDismiss,
            )
        }
        is FileTreeDialog.Rename -> {
            val old = dialog.path
            val oldName = displayName(old)
            val folder = view.isExpanded(old) || isFolderRow(fileSystem, old)
            NameDialog(
                title = localized(Str.files_rename),
                confirmLabel = localized(Str.files_rename),
                initial = oldName,
                current = oldName,
                folder = folder,
                siblings = siblingNames(fileSystem, parentOf(old) ?: "/"),
                inFolder = parentOf(old),
                typed = view.typedName { nameFieldValue(oldName, folder) },
                op = view.fileOp(),
                onSubmit = { name -> renameEntry(fileSystem, old, name) },
                onDone = { name ->
                    afterRename(view, old, name, onEntryMoved)
                    onDismiss()
                },
                onDismiss = onDismiss,
            )
        }
        is FileTreeDialog.Delete -> DeleteDialog(dialog, fileSystem, view, onDismiss, onEntryMoved)
    }
}

@Composable
private fun siblingNames(fileSystem: FileSystemService, parent: String): List<String> {
    val state by remember(fileSystem, parent) { fileSystem.dir(parent) }.collectAsState()
    return state.snapshotOrPrevious?.entries?.map { it.name }.orEmpty()
}

/**
 * The name prompt behind New file / New folder / Rename: validates as you type against the
 * folder's current listing, and shows the broker's refusal inline instead of closing.
 */
@Composable
private fun NameDialog(
    title: String,
    confirmLabel: String,
    initial: String,
    current: String?,
    folder: Boolean,
    siblings: List<String>,
    /** The folder the name goes in: its host's name rules apply. */
    inFolder: String? = null,
    /** Where the name being typed is kept: the pane's, which outlives this composition (#89). */
    typed: TypedName? = null,
    /** Where the op and its result are kept: the pane's, likewise. */
    op: FileOp? = null,
    onSubmit: suspend (String) -> Result<Unit>,
    onDone: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    // A rename pre-selects the stem, so typing replaces "name" but keeps ".kt". Kept in [typed]
    // when the pane gives one: a rotation reopened the dialog with what was typed gone.
    val own = remember { TypedName(nameFieldValue(initial, folder)) }
    val kept = typed ?: own
    var field by kept::value
    // With the pane's [op], the create or rename runs on the fleet's scope: a rotation cancelled
    // it with this dialog, so a file could be made or moved with nothing selecting it or moving
    // the tabs open on it. Its result is applied by the dialog on screen when it lands.
    val ownOp = remember { FileOp() }
    val state = op ?: ownOp
    var serverError by state::error
    val busy by state::busy
    val scope = if (op != null) rememberRetainedScope() else rememberCoroutineScope()
    val name = field.text
    val invalid = validateNewName(name, siblings, current, inFolder)
    val shown = serverError ?: invalid?.takeIf { it.isNotEmpty() }
    val submit = {
        if (invalid == null && !state.busy) {
            state.busy = true
            val submitted = name
            scope.launch {
                val r = onSubmit(submitted)
                state.busy = false
                state.result = FileOpResult(submitted, refocus = false, failure = r.exceptionOrNull())
            }
        }
    }
    LaunchedEffect(state, state.result) {
        val r = state.result ?: return@LaunchedEffect
        state.result = null
        if (r.failure == null) onDone(r.name) else serverError = fsOpErrorMessage(r.failure)
    }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    AlertDialog(
        // While the op is in flight the dialog can't be dismissed: it owns the op's completion
        // (selection, expansion, onEntryMoved), and a dialog closed mid-op would orphan it.
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = field,
                onValueChange = {
                    if (it.text != field.text) serverError = null
                    field = it
                },
                label = { Text(localized(Str.files_name)) },
                singleLine = true,
                isError = shown != null,
                supportingText = shown?.let { msg ->
                    { Text(msg, color = cs.error, fontSize = 12.sp, modifier = Modifier.testTag("tree_dialog_error")) }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }),
                modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("tree_dialog_name"),
            )
        },
        confirmButton = {
            TextButton(
                onClick = { submit() },
                enabled = invalid == null && !busy,
                modifier = Modifier.testTag("tree_dialog_confirm"),
            ) { Text(confirmLabel) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy, modifier = Modifier.testTag("tree_dialog_cancel")) { Text(localized(Str.files_cancel)) }
        },
    )
}

@Composable
private fun DeleteDialog(
    dialog: FileTreeDialog.Delete,
    fileSystem: FileSystemService,
    view: TreeViewState,
    onDismiss: () -> Unit,
    onEntryMoved: (oldAbsolutePath: String, newAbsolutePath: String?) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val path = dialog.path
    // The delete runs on the fleet's scope and its result waits in the pane's op for the dialog
    // on screen, as NameDialog's does: a rotation cancelled it with the dialog, after the host
    // had deleted the file, and the tabs open on it never closed (#89).
    val state = view.fileOp()
    var error by state::error
    val busy by state::busy
    // The trash is on another filesystem (409 EXDEV): the second step asks for a permanent delete.
    // Kept in the pane's edits, with the dialog: a rotation must not take the user back a step (#89).
    var permanent by view.edits::permanent
    val scope = rememberRetainedScope()
    LaunchedEffect(state, state.result) {
        val r = state.result ?: return@LaunchedEffect
        state.result = null
        val failure = r.failure
        if (failure == null) {
            view.prune(path)
            val sel = view.selected
            if (sel != null && isWithin(path, sel)) view.selected = parentOf(path)?.takeIf { it != view.rootPath }
            onEntryMoved(path, null)
            onDismiss()
        } else if (!permanent && fsOpErrorCode(failure) == "EXDEV") {
            permanent = true
            error = null
        } else {
            error = fsOpErrorMessage(failure)
        }
    }
    AlertDialog(
        // Not while the delete is in flight — see NameDialog.
        onDismissRequest = { if (!busy) onDismiss() },
        title = {
            Text(localized(if (permanent) Str.files_delete_permanently_title else Str.files_trash_title, displayName(path)))
        },
        text = {
            val err = error
            when {
                err != null -> Text(err, color = cs.error, modifier = Modifier.testTag("tree_dialog_error"))
                permanent -> Text(localized(if (dialog.folder) Str.files_folder_cross_fs else Str.files_file_cross_fs))
                else -> Text(localized(if (dialog.folder) Str.files_folder_to_trash else Str.files_file_to_trash))
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    state.busy = true
                    val asked = permanent
                    scope.launch {
                        val r = fileSystem.op(FsOpRequest(op = "delete", path = path, permanent = if (asked) true else null))
                        state.busy = false
                        state.result = FileOpResult(path, refocus = false, failure = r.exceptionOrNull())
                    }
                },
                modifier = Modifier.testTag(if (permanent) "tree_dialog_delete_permanently" else "tree_dialog_confirm"),
            ) { Text(localized(if (permanent) Str.files_delete_permanently else Str.files_move_to_trash), color = cs.error) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy, modifier = Modifier.testTag("tree_dialog_cancel")) { Text(localized(Str.files_cancel)) }
        },
    )
}

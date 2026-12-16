package dev.supermux.ui.files

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.input.key.Key
import dev.supermux.fs.FileSystemService
import dev.supermux.net.BrokerApi
import dev.supermux.net.FsEntry
import dev.supermux.proto.ServerFrame
import dev.supermux.ui.adaptive.LocalHardwareKeyboard
import dev.supermux.ui.platform.FakePlatform
import dev.supermux.ui.platform.LocalPlatform
import dev.supermux.ui.prefs.InMemorySettingsStore
import dev.supermux.ui.prefs.LocalUiPrefs
import dev.supermux.ui.prefs.UiPrefs
import dev.supermux.ui.theme.AppearanceMode
import dev.supermux.ui.theme.SupermuxTheme
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A host filesystem behind a mock broker: [paths] is everything that exists. `move` refuses a taken
 * name with 409 EEXIST, as the broker does; `delete` (to the trash) removes the entry and what is
 * under it. Every op body lands in [ops].
 */
private class FakeHostFs(vararg initial: String) {
    val paths = initial.toMutableSet()
    val ops = mutableListOf<JsonObject>()

    private fun under(p: String) = synchronized(paths) { paths.filter { it == p || it.startsWith("$p/") } }

    val service = FileSystemService(
        BrokerApi(
            "http://h", "t",
            HttpClient(
                MockEngine { req ->
                    if (req.method != HttpMethod.Post || !req.url.encodedPath.endsWith("/fs/ops")) return@MockEngine respond("{}")
                    val body = Json.parseToJsonElement(String(req.body.toByteArray())) as JsonObject
                    synchronized(ops) { ops += body }
                    val op = body["op"]!!.jsonPrimitive.content
                    val path = body["path"]!!.jsonPrimitive.content
                    val to = body["to"]?.jsonPrimitive?.content
                    synchronized(paths) {
                        when (op) {
                            "move", "rename" -> {
                                if (to!! in paths) return@MockEngine respond("""{"error":"EEXIST","message":"already exists: $to"}""", HttpStatusCode.Conflict)
                                val moving = under(path)
                                paths.removeAll(moving.toSet())
                                moving.forEach { paths += to + it.removePrefix(path) }
                            }
                            "delete" -> paths.removeAll(under(path).toSet())
                        }
                    }
                    respond("{}")
                },
            ),
        ),
        send = {},
        scope = CoroutineScope(Dispatchers.Unconfined),
        graceMs = 0,
    )

    fun moves(): List<Pair<String, String>> = synchronized(ops) {
        ops.filter { it["op"]!!.jsonPrimitive.content == "move" }.map { it["path"]!!.jsonPrimitive.content to it["to"]!!.jsonPrimitive.content }
    }
}

class FileMovePlanTest {
    @Test fun aDragCarriesTheSelectionMinusWhatIsInsideASelectedFolder() {
        val order = listOf("/w/src", "/w/src/a.kt", "/w/b.kt", "/w/docs")
        assertEquals(listOf("/w/src", "/w/b.kt"), dragItems(setOf("/w/b.kt", "/w/src/a.kt", "/w/src"), order))
        // `srcx` merely shares a prefix with `src`: it is not inside it.
        assertEquals(listOf("/w/srcx", "/w/src"), dragItems(setOf("/w/srcx", "/w/src")))
    }

    @Test fun aFolderNeverGoesIntoItselfAndAMoveToWhereItAlreadyIsDoesNothing() {
        assertEquals(DropVerdict.IntoItself, dropVerdict(listOf("/w/src"), "/w/src"))
        assertEquals(DropVerdict.IntoItself, dropVerdict(listOf("/w/src"), "/w/src/ui"))
        assertEquals(DropVerdict.IntoItself, dropVerdict(listOf("/w/a.kt", "/w/src"), "/w/src/ui"))
        assertEquals(DropVerdict.AlreadyThere, dropVerdict(listOf("/w/a.kt", "/w/b.kt"), "/w"))
        assertEquals(DropVerdict.Moves, dropVerdict(listOf("/w/a.kt", "/w/src/b.kt"), "/w"))
        assertEquals(DropVerdict.Moves, dropVerdict(listOf("/w/src"), "/w/srcx"))
    }

    @Test fun keepBothNamesAreFindersNames() {
        assertEquals("notes 2.txt", keepBothName("notes.txt", 2, folder = false))
        assertEquals("archive.tar 3.gz", keepBothName("archive.tar.gz", 3, folder = false))
        assertEquals(".env 2", keepBothName(".env", 2, folder = false))
        assertEquals("Makefile 2", keepBothName("Makefile", 2, folder = false))
        assertEquals("v1.2 2", keepBothName("v1.2", 2, folder = true))
    }

    @Test fun openFoldersAndTheSelectionFollowWhatMoved() {
        val moved = listOf(MovedEntry("/w/src", "/w/lib/src"))
        assertEquals(setOf("/w/lib/src", "/w/lib/src/ui", "/w/srcx", "/w/lib"), followMoves(setOf("/w/src", "/w/src/ui", "/w/srcx", "/w/lib"), moved))
    }

    @Test fun windowsPathsMoveTheSameWay() {
        assertEquals(DropVerdict.IntoItself, dropVerdict(listOf("C:\\w\\src"), "c:\\w\\SRC\\ui"))
        assertEquals("C:\\w\\lib\\src\\a.kt", followMove("C:\\w\\src\\a.kt", listOf(MovedEntry("C:\\w\\src", "C:\\w\\lib\\src"))))
    }
}

class FileMoveOpsTest {
    private val never: suspend (MoveConflict) -> ConflictAnswer = { error("no conflict expected: $it") }

    @Test fun movesEachEntryIntoTheFolderAndUndoBringsThemBack() = runBlocking {
        val fs = FakeHostFs("/w/a.kt", "/w/src", "/w/src/b.kt", "/w/lib")
        val out = moveEntries(fs.service, listOf("/w/a.kt", "/w/src"), "/w/lib", isFolder = { it == "/w/src" }, ask = never)
        assertEquals(listOf(MovedEntry("/w/a.kt", "/w/lib/a.kt"), MovedEntry("/w/src", "/w/lib/src")), out.moved)
        assertTrue("/w/lib/src/b.kt" in fs.paths)

        val back = moveBack(fs.service, out.moved)
        assertEquals(listOf(MovedEntry("/w/lib/src", "/w/src"), MovedEntry("/w/lib/a.kt", "/w/a.kt")), back.moved)
        assertEquals(setOf("/w/a.kt", "/w/src", "/w/src/b.kt", "/w/lib"), fs.paths)
    }

    @Test fun aTakenNameIsAskedAboutAndEachAnswerDoesWhatItSays() = runBlocking {
        val fs = FakeHostFs("/w/a.kt", "/w/b.kt", "/w/c.kt", "/w/lib", "/w/lib/a.kt", "/w/lib/b.kt", "/w/lib/c.kt")
        val asked = mutableListOf<MoveConflict>()
        val answers = ArrayDeque(listOf(ConflictChoice.Replace, ConflictChoice.KeepBoth, ConflictChoice.Skip))
        val out = moveEntries(fs.service, listOf("/w/a.kt", "/w/b.kt", "/w/c.kt"), "/w/lib", isFolder = { false }) { c ->
            asked += c
            ConflictAnswer(answers.removeFirst())
        }
        assertEquals(listOf(2, 1, 0), asked.map { it.remaining })
        assertEquals(listOf(MovedEntry("/w/a.kt", "/w/lib/a.kt"), MovedEntry("/w/b.kt", "/w/lib/b 2.kt")), out.moved)
        assertEquals(listOf("/w/lib/a.kt"), out.replaced)
        assertEquals(1, out.skipped)
        assertTrue("/w/c.kt" in fs.paths)
    }

    @Test fun applyToTheRestAnswersEveryLaterClash() = runBlocking {
        val fs = FakeHostFs("/w/a", "/w/b", "/w/lib", "/w/lib/a", "/w/lib/b", "/w/lib/b 2")
        var asked = 0
        val out = moveEntries(fs.service, listOf("/w/a", "/w/b"), "/w/lib", isFolder = { true }) {
            asked++
            ConflictAnswer(ConflictChoice.KeepBoth, toRest = true)
        }
        assertEquals(1, asked)
        assertEquals(listOf(MovedEntry("/w/a", "/w/lib/a 2"), MovedEntry("/w/b", "/w/lib/b 3")), out.moved)
    }

    @Test fun replaceNeverTrashesAFolderHoldingWhatIsMoved() = runBlocking {
        // Dragging w/a/a up into w: the w/a in the way holds the source itself.
        val fs = FakeHostFs("/w/a", "/w/a/a", "/w/a/a/x.kt")
        val out = moveEntries(fs.service, listOf("/w/a/a"), "/w", isFolder = { true }) { ConflictAnswer(ConflictChoice.Replace) }
        assertEquals(emptyList(), out.moved)
        assertEquals(1, out.failed.size)
        assertTrue("/w/a/a/x.kt" in fs.paths)
        assertTrue(fs.ops.none { it["op"]!!.jsonPrimitive.content == "delete" })
    }

    @Test fun entriesAlreadyThereOrIntoThemselvesAreNotSent() = runBlocking {
        val fs = FakeHostFs("/w/a.kt", "/w/src")
        val out = moveEntries(fs.service, listOf("/w/a.kt", "/w/src"), "/w/src", isFolder = { true }, ask = never)
        assertEquals(listOf(MovedEntry("/w/a.kt", "/w/src/a.kt")), out.moved)
        assertEquals(1, out.skipped)
        assertEquals(listOf("/w/a.kt" to "/w/src/a.kt"), fs.moves())
    }
}

@OptIn(ExperimentalTestApi::class)
class FileTreeDragTest {
    private fun host(content: @Composable () -> Unit): @Composable () -> Unit = {
        CompositionLocalProvider(
            LocalUiPrefs provides UiPrefs(InMemorySettingsStore()),
            LocalPlatform provides FakePlatform(),
            LocalHardwareKeyboard provides true,
        ) {
            SupermuxTheme(appearance = AppearanceMode.DARK) { content() }
        }
    }

    private fun FakeHostFs.list(path: String, vararg entries: FsEntry) {
        service.onFrame(ServerFrame.FsDir(path = path, version = "1", entries = entries.toList()))
    }

    /** Centre of the row tagged [tag], in the tree's own coordinates. */
    private fun ComposeUiTest.rowCenter(tag: String): Offset {
        val tree = onNodeWithTag("editor_tree").fetchSemanticsNode().boundsInRoot
        val row = onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
        return Offset(row.center.x - tree.left, row.center.y - tree.top)
    }

    private val dir = { name: String -> FsEntry(name = name, type = "dir") }
    private val file = { name: String -> FsEntry(name = name, type = "file") }

    @Test fun draggingAFileOntoAFolderMovesItTheTabFollowsAndUndoMovesItBack() = runComposeUiTest {
        val fs = FakeHostFs("/w/a.kt", "/w/lib")
        val view = TreeViewState("/w")
        val followed = mutableListOf<Pair<String, String?>>()
        setContent(host { FileTreeWithActions(fs.service, view, onOpenFile = {}, onEntryMoved = { o, n -> followed += o to n }) })
        waitForIdle()
        fs.list("/w", dir("lib"), file("a.kt"))
        waitForIdle()

        val from = rowCenter("tree_row:a.kt")
        val to = rowCenter("tree_row:lib")
        onNodeWithTag("editor_tree").performMouseInput {
            moveTo(from); press(); moveTo(from + Offset(0f, -20f)); moveTo(to)
        }
        waitForIdle()
        onNodeWithTag("tree_drag_chip").assertExists()
        onNodeWithTag("editor_tree").performMouseInput { release() }
        waitUntil(timeoutMillis = 5_000) { followed.isNotEmpty() }

        assertEquals(listOf("/w/a.kt" to "/w/lib/a.kt"), fs.moves())
        assertEquals(listOf<Pair<String, String?>>("/w/a.kt" to "/w/lib/a.kt"), followed)
        assertTrue("/w/lib" in view.expanded)
        assertEquals("/w/lib/a.kt", view.selected)

        onNodeWithTag("move_undo").performClick()
        waitUntil(timeoutMillis = 5_000) { followed.size == 2 }
        assertEquals("/w/lib/a.kt" to "/w/a.kt", fs.moves().last())
        assertEquals("/w/lib/a.kt" to "/w/a.kt", followed.last())
    }

    @Test fun ctrlOrCmdZInTheTreeUndoesTheMove() = runComposeUiTest {
        val fs = FakeHostFs("/w/a.kt", "/w/lib")
        val view = TreeViewState("/w")
        setContent(host { FileTreeWithActions(fs.service, view, onOpenFile = {}) })
        waitForIdle()
        fs.list("/w", dir("lib"), file("a.kt"))
        waitForIdle()
        val from = rowCenter("tree_row:a.kt")
        val to = rowCenter("tree_row:lib")
        onNodeWithTag("editor_tree").performMouseInput { moveTo(from); press(); moveTo(from + Offset(0f, -20f)); moveTo(to); release() }
        waitUntil(timeoutMillis = 5_000) { fs.moves().size == 1 }
        waitUntil(timeoutMillis = 5_000) { view.edits.moves.last != null }

        val chord = if (dev.supermux.editor.compose.isApplePlatform) Key.MetaLeft else Key.CtrlLeft
        onNodeWithTag("editor_tree").performKeyInput { withKeyDown(chord) { pressKey(Key.Z) } }
        waitUntil(timeoutMillis = 5_000) { fs.moves().size == 2 }
        assertEquals("/w/lib/a.kt" to "/w/a.kt", fs.moves().last())
    }

    @Test fun aFolderDroppedOnItsOwnChildMovesNothing() = runComposeUiTest {
        val fs = FakeHostFs("/w/src", "/w/src/ui")
        val view = TreeViewState("/w")
        view.expand("/w/src")
        setContent(host { FileTreeWithActions(fs.service, view, onOpenFile = {}) })
        waitForIdle()
        fs.list("/w", dir("src"))
        fs.list("/w/src", dir("ui"))
        waitForIdle()
        val from = rowCenter("tree_row:src")
        val to = rowCenter("tree_row:ui")
        onNodeWithTag("editor_tree").performMouseInput { moveTo(from); press(); moveTo(from + Offset(0f, 20f)); moveTo(to) }
        waitForIdle()
        onNodeWithTag("tree_drag_chip").assertExists()
        onNodeWithTag("editor_tree").performMouseInput { release() }
        waitForIdle()
        assertEquals(emptyList(), fs.ops)
    }

    @Test fun aSelectionOfSeveralGoesTogether() = runComposeUiTest {
        val fs = FakeHostFs("/w/a.kt", "/w/b.kt", "/w/lib")
        val view = TreeViewState("/w")
        setContent(host { FileTreeWithActions(fs.service, view, onOpenFile = {}) })
        waitForIdle()
        fs.list("/w", dir("lib"), file("a.kt"), file("b.kt"))
        waitForIdle()
        view.selectAll(listOf("/w/a.kt", "/w/b.kt"))
        waitForIdle()
        val from = rowCenter("tree_row:b.kt")
        val to = rowCenter("tree_row:lib")
        onNodeWithTag("editor_tree").performMouseInput { moveTo(from); press(); moveTo(from + Offset(0f, -20f)); moveTo(to) }
        waitForIdle()
        onNodeWithTag("tree_drag_count").assertExists()
        onNodeWithTag("editor_tree").performMouseInput { release() }
        waitUntil(timeoutMillis = 5_000) { fs.moves().size == 2 }
        assertEquals(listOf("/w/a.kt" to "/w/lib/a.kt", "/w/b.kt" to "/w/lib/b.kt"), fs.moves())
        waitUntil(timeoutMillis = 5_000) { view.selection == setOf("/w/lib/a.kt", "/w/lib/b.kt") }
    }

    @Test fun onTouchALongPressThenADragMoves() = runComposeUiTest {
        val fs = FakeHostFs("/w/a.kt", "/w/lib")
        val view = TreeViewState("/w")
        setContent(host { FileTreeWithActions(fs.service, view, onOpenFile = {}, compact = true) })
        waitForIdle()
        fs.list("/w", dir("lib"), file("a.kt"))
        waitForIdle()
        val from = rowCenter("tree_row:a.kt")
        val to = rowCenter("tree_row:lib")
        onNodeWithTag("editor_tree").performTouchInput {
            down(from)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            moveTo(from + Offset(0f, -30f))
            moveTo(to)
            up()
        }
        waitUntil(timeoutMillis = 5_000) { fs.moves().size == 1 }
        assertEquals("/w/a.kt" to "/w/lib/a.kt", fs.moves().single())
        // The long-press did not also open the row menu.
        onNodeWithTag("tree_menu_rename").assertDoesNotExist()
    }

    @Test fun onTouchALongPressReleasedInPlaceStillOpensTheMenu() = runComposeUiTest {
        val fs = FakeHostFs("/w/a.kt")
        val view = TreeViewState("/w")
        setContent(host { FileTreeWithActions(fs.service, view, onOpenFile = {}, compact = true) })
        waitForIdle()
        fs.list("/w", file("a.kt"))
        waitForIdle()
        onNodeWithTag("tree_row:a.kt").performTouchInput {
            down(center)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            up()
        }
        waitForIdle()
        onNodeWithTag("tree_menu_rename").assertExists()
        assertEquals(emptyList(), fs.ops)
    }

    @Test fun aTakenNameAsksAndKeepBothMovesUnderANewName() = runComposeUiTest {
        val fs = FakeHostFs("/w/a.kt", "/w/lib", "/w/lib/a.kt")
        val view = TreeViewState("/w")
        setContent(host { FileTreeWithActions(fs.service, view, onOpenFile = {}) })
        waitForIdle()
        fs.list("/w", dir("lib"), file("a.kt"))
        waitForIdle()
        val from = rowCenter("tree_row:a.kt")
        val to = rowCenter("tree_row:lib")
        onNodeWithTag("editor_tree").performMouseInput { moveTo(from); press(); moveTo(from + Offset(0f, -20f)); moveTo(to); release() }
        waitUntil(timeoutMillis = 5_000) { view.edits.moves.conflict != null }
        onNodeWithTag("move_conflict_keep_both").performClick()
        waitUntil(timeoutMillis = 5_000) { "/w/lib/a 2.kt" in fs.paths }
        assertTrue("/w/lib/a.kt" in fs.paths)
    }
}

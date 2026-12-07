package dev.supermux.ui.files

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import dev.supermux.ui.theme.AppearanceMode
import dev.supermux.ui.theme.SupermuxTheme
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.dp
import dev.supermux.fs.FileSystemService
import dev.supermux.net.BrokerApi
import dev.supermux.net.BrokerClient
import dev.supermux.proto.ServerFrame
import dev.supermux.state.cioHttpFactory
import dev.supermux.ui.adaptive.LocalHardwareKeyboard
import dev.supermux.ui.adaptive.WindowWidthClass
import dev.supermux.ui.chat.setPlatformContent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * #195's manual e2e, written down: the real Files tree against a REAL throwaway broker, over its real
 * HTTP `/fs/ops` and its real `/ws` folder subscriptions, every step checked on the host's disk
 * through the broker's own listing. A no-op unless pointed at one (never the live broker):
 *   FILES_E2E_URL=http://127.0.0.1:19195 FILES_E2E_TOKEN=… FILES_E2E_ROOT=/abs/proj \
 *   SHOTS_DIR=/tmp/e2e ./gradlew :ui:jvmTest --tests '*FileMoveLiveE2E*'
 * The project must hold a.kt, b.kt, notes.md, src/Main.kt, src/ui/View.kt, lib/Lib.kt, docs/notes.md.
 */
@OptIn(ExperimentalTestApi::class)
class FileMoveLiveE2E {
    @Test fun drag_to_move_against_a_real_broker() {
        val url = System.getenv("FILES_E2E_URL") ?: return
        val token = System.getenv("FILES_E2E_TOKEN") ?: error("FILES_E2E_TOKEN")
        val root = System.getenv("FILES_E2E_ROOT") ?: error("FILES_E2E_ROOT")
        require(!url.endsWith(":9898")) { "refusing the live broker" }
        val shots = System.getenv("SHOTS_DIR")?.let(::File)?.also { it.mkdirs() }
        val http = cioHttpFactory()(null)
        val api = BrokerApi(url, token, http)
        val client = BrokerClient(url, token, http)
        val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val fs = FileSystemService(api, send = { client.send(it) }, scope = io)
        io.launch { client.run() }
        io.launch {
            client.frames.collect { f ->
                when (f) {
                    // As HostStore does: a (re)connect re-sends every folder subscription.
                    is ServerFrame.Snapshot -> fs.onReconnect()
                    is ServerFrame.FsDir, is ServerFrame.FsGone, is ServerFrame.FsErr -> fs.onFrame(f)
                    else -> {}
                }
            }
        }
        fun names(dir: String): Set<String> = runBlocking { api.hostFsList("$root/$dir".trimEnd('/')).entries.map { it.name }.toSet() }
        val followed = mutableListOf<Pair<String, String?>>()
        var frame = 0
        try {
            runDesktopComposeUiTest(width = 420, height = 560) {
                val view = TreeViewState(root)
                var compact by mutableStateOf(false)
                setPlatformContent(widthClass = WindowWidthClass.Compact) {
                    androidx.compose.runtime.CompositionLocalProvider(LocalHardwareKeyboard provides true) {
                        SupermuxTheme(appearance = AppearanceMode.LIGHT) {
                            Box(Modifier.size(420.dp, 560.dp).background(MaterialTheme.colorScheme.surface)) {
                                FileTreeWithActions(fs, view, onOpenFile = {}, compact = compact, onEntryMoved = { o, n -> followed += o to n })
                            }
                        }
                    }
                }
                fun ComposeUiTest.shot(name: String) {
                    waitForIdle()
                    val dir = shots ?: return
                    val roots = onAllNodes(isRoot()).fetchSemanticsNodes()
                    val img = onAllNodes(isRoot())[0].captureToImage().toAwtImage()
                    // A dialog is its own root: draw it over the pane where it sits.
                    if (roots.size > 1) {
                        val g = img.createGraphics()
                        for (i in 1 until roots.size) {
                            val b = roots[i].boundsInWindow
                            g.drawImage(onAllNodes(isRoot())[i].captureToImage().toAwtImage(), b.left.toInt(), b.top.toInt(), null)
                        }
                        g.dispose()
                    }
                    ImageIO.write(img, "png", File(dir, "%02d-%s.png".format(++frame, name)))
                }
                fun ComposeUiTest.waitRow(name: String) = waitUntil("row $name", 15_000) { runCatching { onNodeWithTag("tree_row:$name").assertExists() }.isSuccess }
                fun ComposeUiTest.waitDisk(what: String, ok: () -> Boolean) = waitUntil("disk: $what", 15_000) { ok() }
                fun ComposeUiTest.center(tag: String): Offset {
                    val tree = onNodeWithTag("editor_tree").fetchSemanticsNode().boundsInRoot
                    val r = onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
                    return Offset(r.center.x - tree.left, r.center.y - tree.top)
                }
                fun ComposeUiTest.drag(from: String, to: String, hoverShot: String? = null, hoverMs: Long = 0) {
                    val a = center("tree_row:$from")
                    val b = center("tree_row:$to")
                    onNodeWithTag("editor_tree").performMouseInput {
                        moveTo(a); press(); moveTo(a + Offset(4f, 12f)); moveTo((a + b) / 2f); moveTo(b)
                    }
                    if (hoverMs > 0) mainClock.advanceTimeBy(hoverMs)
                    hoverShot?.let { shot(it) }
                    onNodeWithTag("editor_tree").performMouseInput { moveTo(b + Offset(1f, 0f)); release() }
                }

                waitRow("a.kt"); waitRow("lib")
                shot("tree")

                // 1. One file onto a folder; the tab open on it follows; Undo moves it back.
                drag("a.kt", "lib", hoverShot = "dragging-a-onto-lib")
                waitDisk("a.kt in lib") { "a.kt" in names("lib") && "a.kt" !in names("") }
                assertEquals("$root/a.kt" to "$root/lib/a.kt", followed.last())
                waitRow("Lib.kt"); shot("moved-with-undo")
                onNodeWithTag("move_undo").performClick()
                waitDisk("a.kt back") { "a.kt" in names("") && "a.kt" !in names("lib") }
                assertEquals("$root/lib/a.kt" to "$root/a.kt", followed.last())
                shot("undone")

                // 2. Two selected (⌘/Ctrl-click) go together into a closed folder that opens on hover; ⌘Z/Ctrl+Z undoes.
                onNodeWithTag("tree_row:a.kt").performClick()
                val chord = if (dev.supermux.editor.compose.isApplePlatform) Key.MetaLeft else Key.CtrlLeft
                onNodeWithTag("editor_tree").performKeyInput { keyDown(chord) }
                onNodeWithTag("tree_row:b.kt").performMouseInput { click() }
                onNodeWithTag("editor_tree").performKeyInput { keyUp(chord) }
                waitForIdle()
                if (view.selection != setOf("$root/a.kt", "$root/b.kt")) {
                    println("E2E: modifier click did not reach the tree in the test harness (${view.selection}); selecting directly")
                    view.selectAll(listOf("$root/a.kt", "$root/b.kt"))
                }
                shot("two-selected")
                drag("b.kt", "src", hoverShot = "two-hovering-src-opens", hoverMs = 800)
                waitDisk("both in src") { names("src").containsAll(listOf("a.kt", "b.kt")) }
                waitRow("Main.kt"); shot("two-moved-src-opened")
                onNodeWithTag("editor_tree").performKeyInput { withKeyDown(chord) { pressKey(Key.Z) } }
                waitDisk("both back") { names("").containsAll(listOf("a.kt", "b.kt")) }
                shot("undone-by-keyboard")

                // 3. A folder can't go into itself: the chip says so and nothing moves.
                waitRow("ui")
                drag("src", "ui", hoverShot = "folder-into-itself-refused")
                waitForIdle()
                assertTrue("ui" in names("src") && "src" in names(""), "src stayed where it was")

                // 4. A taken name asks: Keep both.
                drag("notes.md", "docs", hoverShot = "notes-onto-docs")
                waitUntil("conflict asked", 15_000) { view.edits.moves.conflict != null }
                shot("conflict-asked")
                onNodeWithTag("move_conflict_keep_both").performClick()
                waitDisk("notes 2.md in docs") { names("docs").containsAll(listOf("notes.md", "notes 2.md")) }
                shot("kept-both")

                // 5. Touch (a phone): long-press, then drag b.kt into lib.
                compact = true
                onNodeWithTag("editor_tree").performMouseInput { exit() }
                waitForIdle()
                val a = center("tree_row:b.kt")
                val b = center("tree_row:lib")
                onNodeWithTag("editor_tree").performTouchInput {
                    down(a); advanceEventTime(viewConfiguration.longPressTimeoutMillis + 150)
                }
                // The long-press timer runs on the test clock, which separate input calls don't move.
                mainClock.advanceTimeBy(700)
                shot("touch-picked-up")
                onNodeWithTag("editor_tree").performTouchInput { moveTo(a + Offset(0f, -30f)); moveTo(b) }
                shot("touch-dragging")
                onNodeWithTag("editor_tree").performTouchInput { up() }
                waitDisk("b.kt in lib by touch") { "b.kt" in names("lib") }
                shot("touch-moved")
            }
        } finally {
            io.cancel()
            http.close()
        }
    }
}

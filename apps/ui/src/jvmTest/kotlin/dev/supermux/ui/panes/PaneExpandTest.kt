package dev.supermux.ui.panes

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import dev.supermux.workspace.LayoutNode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** #192: one pane over the whole pane area and back, with the tree untouched. */
@OptIn(ExperimentalTestApi::class)
class PaneExpandTest {
    // chat | (browser / terminal), the prototype's layout.
    private val layout = LayoutNode.Split(
        "row", listOf(0.4, 0.6),
        listOf(
            LayoutNode.Group("left", listOf("chat"), "chat"),
            LayoutNode.Split(
                "column", listOf(0.6, 0.4),
                listOf(
                    LayoutNode.Group("top", listOf("browser"), "browser"),
                    LayoutNode.Group("bottom", listOf("term"), "term"),
                ),
            ),
        ),
    )

    private fun bounds(r: DpRect) = listOf(r.left.value, r.top.value, r.right.value, r.bottom.value)

    @Test
    fun anExpandedPaneFillsTheAreaAndCollapsesToItsOwnPlace() = runComposeUiTest {
        val state = PaneExpandState()
        var edits = 0
        setContent {
            Box(Modifier.size(1000.dp, 600.dp)) {
                PaneHost(layout = layout, onLayoutChange = { edits++ }, expand = state, modifier = Modifier.fillMaxSize()) { id ->
                    Box(Modifier.fillMaxSize().testTag("body-$id"))
                }
            }
        }
        val before = bounds(onNodeWithTag("body-browser").getUnclippedBoundsInRoot())
        val area = bounds(onNodeWithTag("body-chat").getUnclippedBoundsInRoot())
        state.expand("top")
        mainClock.advanceTimeBy(1_000)
        waitForIdle()
        val wide = onNodeWithTag("body-browser").getUnclippedBoundsInRoot()
        // From the chat's left edge to the far right: the whole pane area.
        assertEquals(area[0], wide.left.value, 1f)
        assertTrue(wide.right.value > 990f, "expanded to ${wide.right}")
        assertTrue(state.othersCovered)
        // Covered panes draw no content; their work is not this layer's to stop.
        onNodeWithTag("body-chat").assertDoesNotExist()
        onNodeWithTag("body-term").assertDoesNotExist()

        state.collapse()
        mainClock.advanceTimeBy(1_000)
        waitForIdle()
        assertNull(state.shown)
        val after = bounds(onNodeWithTag("body-browser").getUnclippedBoundsInRoot())
        assertEquals(before, after)
        onNodeWithTag("body-chat").assertExists()
        assertEquals(0, edits, "expanding never edits the tree")
    }

    /**
     * Ahmet's bug: the split seam under an expanded pane was still drawn (a teal line across it) and still grabbed a
     * drag. Compose adds a node's place() zIndex to its Modifier.zIndex, so the seam sat at 40 over the raised pane's 30.
     * While a pane is expanded nothing of the layout below may be seen or reached; collapsed, the seams work again.
     */
    @Test
    fun theSeamsBelowAnExpandedPaneAreNeitherDrawnNorGrabbed() = runComposeUiTest {
        val state = PaneExpandState()
        var edits = 0
        setContent {
            Box(Modifier.size(1000.dp, 600.dp)) {
                PaneHost(layout = layout, onLayoutChange = { edits++ }, expand = state, modifier = Modifier.fillMaxSize()) { id ->
                    Box(Modifier.fillMaxSize().testTag("body-$id"))
                }
            }
        }
        // The row's seam (chat | right column): the widest one, a vertical line from top to bottom.
        fun seams() = onAllNodesWithTag("splitter-0").fetchSemanticsNodes()
        val rowSeam = seams().maxBy { it.boundsInRoot.height }.boundsInRoot.center
        // The column's seam (browser / terminal), under the expanded chat.
        val columnSeam = seams().maxBy { it.boundsInRoot.width }.boundsInRoot.center
        fun dragAcross(at: Offset) {
            onRoot().performTouchInput {
                down(at)
                moveBy(Offset(60f, 60f))
                moveBy(Offset(60f, 60f))
                up()
            }
            mainClock.advanceTimeBy(500)
            waitForIdle()
        }

        for (group in listOf("top", "left")) {
            state.expand(group)
            mainClock.advanceTimeBy(1_000)
            waitForIdle()
            assertTrue(state.othersCovered)
            assertTrue(seams().none { it.layoutInfo.isPlaced }, "no seam is placed under expanded $group")
            dragAcross(rowSeam)
            dragAcross(columnSeam)
            assertEquals(0, edits, "a drag across expanded $group resizes nothing below it")
            state.collapse()
            mainClock.advanceTimeBy(1_000)
            waitForIdle()
        }

        // Back in place, the same seams are there and drag again.
        assertEquals(2, seams().count { it.layoutInfo.isPlaced })
        dragAcross(rowSeam)
        assertTrue(edits > 0, "the seam resizes once the pane is collapsed")
    }

    @Test
    fun thePillsBehindJumpBackToTheirPane() = runComposeUiTest {
        val state = PaneExpandState()
        var jumped: String? = null
        setContent {
            Box(Modifier.size(1200.dp, 600.dp)) {
                PaneHost(
                    layout = layout, onLayoutChange = {}, expand = state, titleFor = { "tab-$it" },
                    onJumpBack = { jumped = it }, modifier = Modifier.fillMaxSize(),
                ) { id -> Text("body-$id") }
            }
        }
        onNodeWithTag("pane-expand-top").performClick()
        mainClock.advanceTimeBy(1_000)
        waitForIdle()
        assertTrue(state.isExpanded("top"))
        onNodeWithTag("pane-behind-term").performClick()
        mainClock.advanceTimeBy(2_000)
        waitForIdle()
        assertFalse(state.anyExpanded)
        assertEquals("term", jumped)
        onNodeWithText("body-chat").assertExists()
    }

    @Test
    fun theCollapsePillCollapses() = runComposeUiTest {
        val state = PaneExpandState()
        setContent {
            Box(Modifier.size(1200.dp, 600.dp)) {
                PaneHost(layout = layout, onLayoutChange = {}, expand = state, modifier = Modifier.fillMaxSize()) { id -> Text("body-$id") }
            }
        }
        state.expand("left")
        mainClock.advanceTimeBy(1_000)
        waitForIdle()
        onNodeWithTag("pane-collapse").performClick()
        mainClock.advanceTimeBy(1_000)
        waitForIdle()
        assertNull(state.target)
        assertNull(state.shown)
    }

    @Test
    fun aSinglePaneHasNothingToExpand() = runComposeUiTest {
        val state = PaneExpandState()
        setContent {
            PaneHost(layout = LayoutNode.Group("g", listOf("v"), "v"), onLayoutChange = {}, expand = state) { Text("body") }
        }
        onNodeWithTag("pane-expand-g").assertDoesNotExist()
        state.expand("g")
        waitForIdle()
        assertNull(state.target)
    }

    @Test
    fun whatRunsBehindIsEveryOtherPanesActiveView() {
        assertEquals(listOf("top" to "browser", "bottom" to "term"), groupsBehind(layout, "left"))
        assertEquals(listOf("left" to "chat", "bottom" to "term"), groupsBehind(layout, "top"))
        assertTrue(layout.hasGroup("bottom"))
        assertFalse(layout.hasGroup("nope"))
    }
}

package dev.supermux.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.supermux.proto.LogEntry
import dev.supermux.proto.SessionInfo
import dev.supermux.ui.adaptive.WindowWidthClass
import dev.supermux.ui.theme.AppearanceMode
import dev.supermux.ui.theme.SupermuxTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The transcript's width rule (cluster D2's union of the two hosts): a phone-sized window runs the
 * text full-bleed, anything wider caps it at the reading width so prose never spans a monitor.
 *
 * #198: the cap is the list's side padding, not its width, so the empty margins beside the column
 * belong to the list and a wheel there scrolls the chat.
 */
@OptIn(ExperimentalTestApi::class)
class TimelineLayoutTest {

    @Test fun a_wide_list_pads_its_sides_down_to_the_reading_width() {
        assertEquals(370.dp + 16.dp, timelineSidePadding(1600.dp, compact = false, gutter = 16.dp))
        // What's left between the paddings is the reading width, as the old width cap made it.
        val side = timelineSidePadding(1600.dp, compact = false, gutter = 16.dp)
        assertEquals(TIMELINE_MAX_WIDTH - 32.dp, 1600.dp - side * 2)
    }

    @Test fun a_list_narrower_than_the_reading_width_keeps_only_its_gutter() {
        assertEquals(16.dp, timelineSidePadding(700.dp, compact = false, gutter = 16.dp))
        assertEquals(16.dp, timelineSidePadding(TIMELINE_MAX_WIDTH, compact = false, gutter = 16.dp))
    }

    @Test fun a_compact_window_runs_full_bleed() {
        assertEquals(12.dp, timelineSidePadding(1600.dp, compact = true, gutter = 12.dp))
    }

    private val session = SessionInfo(id = "s1", name = "demo", workdir = "/home/u/proj", agent = "claude")

    private val messages = (1..30).map {
        LogEntry(
            id = "m$it",
            ts = "2026-01-01T00:00:%02dZ".format(it),
            direction = if (it % 2 == 1) "inbound" else "outbound",
            text = "Message $it: the agent explains one more part of the new interface in a full sentence.",
        )
    }

    /** Wider than the reading column, and inside the test window (a wider panel would hang off its edge). */
    private val panelWidth = 1000.dp

    private fun ComposeUiTest.widePanel(): Density {
        var density: Density? = null
        setPlatformContent(widthClass = WindowWidthClass.Expanded) {
            density = LocalDensity.current
            SupermuxTheme(appearance = AppearanceMode.LIGHT) {
                Box(Modifier.requiredSize(width = panelWidth, height = 600.dp)) {
                    ChatPanel(
                        session = session,
                        state = ChatState(messages = messages),
                        actions = ChatActions(),
                        draft = "",
                        onDraftChange = {},
                        showHeader = false,
                    )
                }
            }
        }
        waitForIdle()
        return density!!
    }

    /** The node showing [text] that is placed on screen (the panel is 600 dp tall), or null. */
    private fun ComposeUiTest.onScreen(text: String, d: Density) =
        onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes().firstOrNull {
            val b = it.boundsInRoot
            b.width > 0f && b.top >= 0f && b.bottom <= with(d) { 600.dp.toPx() }
        }

    /** The first message fully on screen, and its top in the root. */
    private fun ComposeUiTest.firstOnScreen(d: Density): Pair<String, Float>? =
        (1..30).firstNotNullOfOrNull { n -> onScreen("Message $n:", d)?.let { "Message $n:" to it.boundsInRoot.top } }

    @Test fun a_wide_chat_still_reads_in_the_centred_column() = runComposeUiTest {
        val d = widePanel()
        val (text, _) = assertNotNull(firstOnScreen(d))
        val node = assertNotNull(onScreen(text, d))
        val left = node.boundsInRoot.left
        val right = node.boundsInRoot.right
        val columnLeft = with(d) { ((panelWidth - TIMELINE_MAX_WIDTH) / 2).toPx() }
        val columnRight = with(d) { ((panelWidth + TIMELINE_MAX_WIDTH) / 2).toPx() }
        assertTrue(left >= columnLeft && right <= columnRight, "text at $left..$right, column $columnLeft..$columnRight")
    }

    @Test fun a_wheel_in_the_margin_beside_the_column_scrolls_the_chat() = runComposeUiTest {
        val d = widePanel()
        val (text, before) = assertNotNull(firstOnScreen(d))
        // In the left margin, outside the reading column (which starts 70 dp in).
        val margin = with(d) { Offset(30.dp.toPx(), 200.dp.toPx()) }
        onNodeWithTag("chat_body").performMouseInput {
            moveTo(margin)
            repeat(5) { scroll(-3f) }
        }
        waitForIdle()
        mainClock.advanceTimeBy(1_000)
        waitForIdle()
        // Scrolled up, the message moved down the screen or off its bottom.
        val after = onScreen(text, d)?.boundsInRoot?.top
        assertTrue(after == null || after > before + 1f, "the chat scrolled up toward older messages: $text at $before, then $after")
    }
}

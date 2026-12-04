package dev.supermux.ui.panes

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.supermux.ui.adaptive.LocalPointerAvailable
import dev.supermux.ui.adaptive.LocalWindowWidthClass
import dev.supermux.ui.adaptive.WindowWidthClass
import dev.supermux.ui.browser.BrowserToolbar
import dev.supermux.ui.platform.FakePlatform
import dev.supermux.ui.platform.LocalPlatform
import dev.supermux.ui.shell.PhoneFullScreenGrabber
import dev.supermux.ui.shell.PhoneFullScreenHint
import dev.supermux.ui.theme.AppearanceMode
import dev.supermux.ui.theme.SupermuxTheme
import dev.supermux.workspace.LayoutNode
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test

/**
 * Screenshots of #192's expand, laid out as the prototype (/p/proto-192-expand/): sidebar, a chat, and a split with a
 * Browser tab over a terminal. A no-op unless SHOTS_DIR is set:
 *   SHOTS_DIR=/tmp/shots ./gradlew :ui:jvmTest --tests '*PaneExpandShots*'
 */
@OptIn(ExperimentalTestApi::class)
class PaneExpandShots {
    private val layout = LayoutNode.Split(
        "row", listOf(0.42, 0.58),
        listOf(
            LayoutNode.Group("left", listOf("chat"), "chat"),
            LayoutNode.Split(
                "column", listOf(0.6, 0.4),
                listOf(
                    LayoutNode.Group("top", listOf("browser", "cospeak"), "browser"),
                    LayoutNode.Group("bottom", listOf("term"), "term"),
                ),
            ),
        ),
    )
    private val titles = mapOf("chat" to "Miso", "browser" to "The Browser tab · supermux docs", "cospeak" to "cospeak.app · Istanbul", "term" to "zsh · bun test --watch")

    @Test fun shots() {
        val dir = System.getenv("SHOTS_DIR")?.let(::File) ?: return
        dir.mkdirs()
        for (theme in listOf(AppearanceMode.DARK, AppearanceMode.LIGHT)) {
            val t = if (theme == AppearanceMode.DARK) "dark" else "light"
            runComposeUiTest {
                val state = PaneExpandState()
                mainClock.autoAdvance = false
                setContent { Desktop(theme, state) }
                mainClock.advanceTimeBy(500)
                save(dir, "$t-0-split")
                onNodeWithTag("browser-expand").performClick()
                mainClock.advanceTimeBy(110)
                save(dir, "$t-1-mid")
                mainClock.advanceTimeBy(800)
                save(dir, "$t-2-expanded")
                mainClock.advanceTimeBy(3_000)
                save(dir, "$t-3-expanded-quiet")
                state.collapse()
                mainClock.advanceTimeBy(800)
                save(dir, "$t-4-back")
                state.expand("bottom")
                mainClock.advanceTimeBy(900)
                save(dir, "$t-5-terminal")
            }
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent { Phone(theme, fullScreen = false) }
                mainClock.advanceTimeBy(300)
                save(dir, "$t-phone-1-tab")
            }
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent { Phone(theme, fullScreen = true) }
                mainClock.advanceTimeBy(600)
                save(dir, "$t-phone-2-full-screen")
            }
        }
    }

    private fun androidx.compose.ui.test.ComposeUiTest.save(dir: File, name: String) {
        ImageIO.write(onAllNodes(isRoot())[0].captureToImage().toAwtImage(), "png", File(dir, "$name.png"))
    }

    @Composable
    private fun Desktop(theme: AppearanceMode, state: PaneExpandState) {
        CompositionLocalProvider(
            LocalPlatform provides FakePlatform(),
            LocalWindowWidthClass provides WindowWidthClass.Expanded,
            LocalPointerAvailable provides true,
        ) {
            SupermuxTheme(appearance = theme) {
                Row(Modifier.size(1360.dp, 830.dp).background(MaterialTheme.colorScheme.surfaceContainerHigh)) {
                    Sidebar()
                    PaneHost(
                        layout = layout,
                        onLayoutChange = {},
                        expand = state,
                        titleFor = { titles[it] ?: it },
                        busyFor = { it == "chat" },
                        modifier = Modifier.fillMaxHeight().weight(1f),
                    ) { id ->
                        when (id) {
                            "chat" -> Chat()
                            "term" -> Terminal()
                            else -> Browser(phone = false)
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun Phone(theme: AppearanceMode, fullScreen: Boolean) {
        CompositionLocalProvider(
            LocalPlatform provides FakePlatform(),
            LocalWindowWidthClass provides WindowWidthClass.Compact,
            LocalPointerAvailable provides false,
        ) {
            SupermuxTheme(appearance = theme) {
                val expander = remember {
                    object : PaneExpander {
                        override val expanded = fullScreen
                        override fun toggle() {}
                        override fun collapse() {}
                    }
                }
                val pull = remember { Animatable(0f) }
                Box(Modifier.size(390.dp, 844.dp).background(MaterialTheme.colorScheme.surfaceContainerLow)) {
                    Column(Modifier.fillMaxSize().padding(top = 47.dp)) {
                        if (!fullScreen) {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                                Text("The Browser tab · supermux docs", fontFamily = FontFamily.Monospace, fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurface)
                            }
                        } else {
                            PhoneFullScreenGrabber(pull, onExit = {})
                        }
                        CompositionLocalProvider(LocalPaneExpander provides expander) { Browser(phone = true) }
                    }
                    PhoneFullScreenHint(fullScreen, pull)
                }
            }
        }
    }

    @Composable
    private fun Sidebar() {
        val cs = MaterialTheme.colorScheme
        Column(Modifier.width(320.dp).fillMaxHeight().padding(top = 56.dp, start = 14.dp, end = 14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("Agents", fontSize = 11.sp, color = cs.onSurfaceVariant)
            for ((n, s) in listOf("Miso" to "Editing docs/panes/browser.md", "Sage" to "Reviewed #188: two nits, one bug", "Nova" to "Replied to 3 shop messages")) {
                Column {
                    Text(n, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = cs.onSurface)
                    Text(s, fontSize = 12.sp, color = cs.onSurfaceVariant)
                }
            }
            Text("Workspaces", fontSize = 11.sp, color = cs.onSurfaceVariant)
            for (w in listOf("supermux", "cospeak", "simplesync")) Text(w, fontSize = 13.sp, color = cs.onSurface)
        }
    }

    @Composable
    private fun Chat() {
        val cs = MaterialTheme.colorScheme
        Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("agents/miso / Miso  · working", fontSize = 13.sp, color = cs.onSurfaceVariant)
            Text("Done. The page is live at docs.supermux.dev/panes/browser (it is open on the right).", fontSize = 14.sp, color = cs.onSurface)
            Text("Tests are running in the terminal below. Tightening the intro now.", fontSize = 14.sp, color = cs.onSurface)
        }
    }

    @Composable
    private fun Terminal() {
        val cs = MaterialTheme.colorScheme
        Column(Modifier.fillMaxSize().background(cs.surfaceContainerLowest).padding(12.dp)) {
            for (i in 0 until 14) Text("✓ ui/panes/expand.test.ts (${3 + i} tests) ${9 + i * 7}ms", fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = cs.onSurface)
        }
    }

    @Composable
    private fun Browser(phone: Boolean) {
        val expander = LocalPaneExpander.current
        val address = remember { FocusRequester() }
        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
            if (!(phone && expander?.expanded == true)) {
                BrowserToolbar(
                    shown = "docs.supermux.dev/panes/browser", full = "https://docs.supermux.dev/panes/browser",
                    canGoBack = true, canGoForward = false, loading = false, zoomPercent = 100, address = address,
                    onBack = {}, onForward = {}, onReload = {}, onSubmit = {}, onOpenExternally = {}, onFind = {}, onZoom = {}, onInspect = {},
                    onScreenshot = {},
                    expanded = expander?.expanded, onExpand = { expander?.toggle() },
                )
            }
            Column(Modifier.fillMaxSize().background(Color.White).padding(if (phone) 20.dp else 28.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Panes › Browser", fontSize = 12.sp, color = Color(0xFF888888))
                Text("The Browser tab", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Color(0xFF1D1F1C))
                Text(
                    "A real web engine inside a pane. Preview the app your agent is building, leave comments on any element, or let an agent drive a tab with your sign-ins.",
                    fontSize = 15.sp, color = Color(0xFF555555),
                )
                Box(Modifier.fillMaxWidth().height(150.dp).background(Color(0xFF0F1110)))
            }
        }
    }
}

package dev.supermux.ui.channels

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import dev.supermux.ui.adaptive.InputMode
import dev.supermux.ui.adaptive.WindowWidthClass
import dev.supermux.ui.chat.PlatformTestProviders
import dev.supermux.ui.i18n.AppLanguage
import dev.supermux.ui.i18n.ProvideAppLanguage
import dev.supermux.ui.platform.FakePlatform
import dev.supermux.ui.prefs.UiPrefs
import dev.supermux.ui.theme.AppearanceMode
import dev.supermux.ui.theme.SupermuxTheme
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test

/**
 * #183: the Agent side's screens for the side-by-side review against the approved prototype
 * (~/.mux/prototypes/79-channels), desktop panel and phone page, dark and light, English and Turkish.
 * No-op unless CHANNELS_SHOTS_DIR is set.
 */
@OptIn(ExperimentalTestApi::class)
class ChannelsAgentShots {
    private data class Scene(val name: String, val agent: String, val agentName: String, val content: @Composable (ChannelsAgentRepo, ChannelsUi, Boolean) -> Unit)

    private val scenes = listOf(
        Scene("details-miso", FakeAgents.MISO, "Miso") { r, u, phone -> AgentDetailsPanel(FakeAgents.MISO, "Miso", "Claude · ~/agents/miso", r, u, phone, Modifier.fillMaxSize()) },
        Scene("details-sage", FakeAgents.SAGE, "Sage") { r, u, phone -> AgentDetailsPanel(FakeAgents.SAGE, "Sage", "Claude · ~/agents/sage", r, u, phone, Modifier.fillMaxSize()) },
        Scene("room-whatsapp-ev", FakeAgents.MISO, "Miso") { r, u, phone -> RoomViewPanel(FakeAgents.MISO, "Miso", "r1", null, false, r, u, phone, Modifier.fillMaxSize()) },
        Scene("room-whatsapp-kuzenler", FakeAgents.MISO, "Miso") { r, u, phone -> RoomViewPanel(FakeAgents.MISO, "Miso", "r7", null, false, r, u, phone, Modifier.fillMaxSize()) },
        Scene("room-clinic-readonly", FakeAgents.MISO, "Miso") { r, u, phone -> RoomViewPanel(FakeAgents.MISO, "Miso", "r2", null, false, r, u, phone, Modifier.fillMaxSize()) },
        Scene("room-telegram", FakeAgents.SAGE, "Sage") { r, u, phone -> RoomViewPanel(FakeAgents.SAGE, "Sage", "r4", null, false, r, u, phone, Modifier.fillMaxSize()) },
        Scene("room-business", FakeAgents.NOVA, "Nova") { r, u, phone -> RoomViewPanel(FakeAgents.NOVA, "Nova", "r3", null, false, r, u, phone, Modifier.fillMaxSize()) },
        Scene("room-slack", FakeAgents.NOVA, "Nova") { r, u, phone -> RoomViewPanel(FakeAgents.NOVA, "Nova", "r6", null, false, r, u, phone, Modifier.fillMaxSize()) },
        Scene("room-email", FakeAgents.MISO, "Miso") { r, u, phone -> RoomViewPanel(FakeAgents.MISO, "Miso", "r5", "e1", false, r, u, phone, Modifier.fillMaxSize()) },
        Scene("chat-cards-miso", FakeAgents.MISO, "Miso") { r, u, _ -> Cards(r as FakeChannelsAgentRepo, FakeAgents.MISO, "Miso") },
        Scene("chat-cards-sage", FakeAgents.SAGE, "Sage") { r, u, _ -> Cards(r as FakeChannelsAgentRepo, FakeAgents.SAGE, "Sage") },
    )

    @Composable
    private fun Cards(repo: FakeChannelsAgentRepo, agent: String, name: String) {
        val entries = remember { repo.agentChat(agent) }
        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            for (e in entries) {
                if (isRoomCard(e)) RoomCardRow(e, agent, name)
                else dev.supermux.ui.chat.TimelineItemRow(dev.supermux.chat.TimelineItem.Msg(e))
            }
        }
    }

    @Test
    fun shots() {
        val dir = System.getenv("CHANNELS_SHOTS_DIR")?.let(::File) ?: return
        dir.mkdirs()
        val only = System.getenv("CHANNELS_SHOTS_ONLY")
        for (lang in listOf(AppLanguage.ENGLISH, AppLanguage.TURKISH)) for (dark in listOf(true, false)) for (phone in listOf(false, true)) for (s in scenes) {
            if (only != null && !s.name.contains(only)) continue
            val (w, h) = if (phone) 390 to 844 else if (s.name.startsWith("chat-")) 760 to 1500 else 452 to 830
            runDesktopComposeUiTest(width = w, height = h) {
                val platform = FakePlatform()
                val prefs = UiPrefs(dev.supermux.ui.chat.FakeSettingsStore())
                setContent {
                    PlatformTestProviders(platform, !phone, if (phone) WindowWidthClass.Compact else WindowWidthClass.Expanded, if (phone) InputMode.Touch else InputMode.Pointer, prefs) {
                        SupermuxTheme(appearance = if (dark) AppearanceMode.DARK else AppearanceMode.LIGHT) {
                            // Inside the theme: the theme provides the app's language itself.
                            ProvideAppLanguage(lang) {
                                val repo = remember { FakeChannelsAgentRepo() }
                                val ui = remember { ChannelsUi(openSettings = {}) }
                                CompositionLocalProvider(
                                    LocalChannelsAgent provides repo,
                                    LocalChannelsUi provides ui,
                                    LocalChannelsChatSession provides ChannelsChatSession(s.agent, s.agentName),
                                ) { s.content(repo, ui, phone) }
                            }
                        }
                    }
                }
                waitForIdle()
                // The Turkish catalog loads off the main thread: shoot once it is in, or the frame is English.
                if (lang == AppLanguage.TURKISH) waitUntil(timeoutMillis = 10_000) { dev.supermux.ui.i18n.localized(dev.supermux.ui.i18n.Str.chagent_all) == "Tümü" }
                waitForIdle()
                mainClock.advanceTimeBy(600)
                val tag = "${s.name}-${if (phone) "phone" else "desk"}-${if (dark) "dark" else "light"}-${if (lang == AppLanguage.TURKISH) "tr" else "en"}"
                ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(dir, "$tag.png"))
            }
        }
    }
}

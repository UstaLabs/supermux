package dev.supermux.ui.channels

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.background
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import dev.supermux.net.BrokerApi
import dev.supermux.proto.LogEntry
import dev.supermux.proto.MessageState
import dev.supermux.state.cioHttpFactory
import dev.supermux.ui.chat.setPlatformContent
import dev.supermux.ui.theme.SupermuxTheme
import kotlinx.coroutines.runBlocking
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * #183 end to end: the Agent side's live repository and its real screens against a real throwaway broker running
 * Channels with the Loopback connector (scripts/channels-agent-e2e.sh seeds it: an account, a room for "Miso", chatter,
 * a mention that woke Miso, and Miso's ask-first draft). Skipped unless CHANNELS_E2E_BASE is set.
 *
 * What it proves through the broker's own API and frames: the snapshot (rooms, waiting drafts, capabilities), a room's
 * page (states, the floor), the draft sent with the owner's edit from the composer, the owner's own send, a reaction,
 * an edit of the owner's message inside the window, and the room cards on the Agent's chat entries.
 */
@OptIn(ExperimentalTestApi::class)
class ChannelsLiveE2eTest {
    private val base = System.getenv("CHANNELS_E2E_BASE")
    private val token = System.getenv("CHANNELS_E2E_TOKEN").orEmpty()
    private val agent = System.getenv("CHANNELS_E2E_AGENT").orEmpty()
    private val shots = System.getenv("CHANNELS_E2E_SHOTS")?.let(::File)

    @Test fun liveBroker() {
        val base = base ?: return
        val api = BrokerApi(base, token, cioHttpFactory()(null))
        val repo = LiveChannelsAgentRepo { api }
        runBlocking { repo.refresh() }
        val st = repo.state.value
        val room = st.roomsOf(agent).single()
        assertEquals("Ev 🏠", room.name)
        assertEquals(1, st.draftsIn(room.id).size, "Miso's ask-first draft waits")
        assertTrue(st.caps(room.account_id)?.edit?.supported == true, "Loopback's capabilities came through the snapshot")

        runDesktopComposeUiTest(width = 452, height = 1100) {
            var view by mutableStateOf("room")
            val ui = ChannelsUi()
            setPlatformContent {
                SupermuxTheme {
                    CompositionLocalProvider(
                        LocalChannelsAgent provides repo,
                        LocalChannelsUi provides ui,
                        LocalChannelsChatSession provides ChannelsChatSession(agent, "Miso"),
                    ) {
                        if (view == "room") {
                            RoomViewPanel(agent, "Miso", room.id, null, false, repo, ui, phone = false, modifier = Modifier.fillMaxSize())
                        } else {
                            val entries = runBlocking { api.archivedLogs(agent) }
                            Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp)) {
                                for (e in entries) {
                                    if (isRoomCard(e)) RoomCardRow(e, agent, "Miso")
                                    else dev.supermux.ui.chat.TimelineItemRow(dev.supermux.chat.TimelineItem.Msg(e))
                                }
                            }
                        }
                    }
                }
            }
            waitUntil(timeoutMillis = 15_000) { repo.page(room.id).value.loaded }
            waitForIdle()
            val page0 = repo.page(room.id).value
            assertTrue(page0.messages.any { it.stateOf == MessageState.NotMentioned }, "chatter is kept as not mentioned")
            val woke = page0.messages.first { it.stateOf == MessageState.Woke }
            // The broker's page keeps the waiting draft apart; the room view draws it in place and above the composer.
            assertEquals(1, page0.drafts.size, "the page carries the waiting draft")
            onNodeWithTag("room_msg_${page0.drafts.single().id}").assertExists()
            onNodeWithTag("composer_draft").assertExists()
            shot("e2e-1-room-with-draft")

            // 1. The owner edits Miso's draft from the bar above the composer and sends his version.
            onNodeWithTag("composer_draft_edit").performClick()
            onNodeWithTag("composer_input").performTextInput(" And oranges.")
            onNodeWithTag("composer_send").performClick()
            waitUntil(timeoutMillis = 15_000) {
                runBlocking { repo.refresh() }
                repo.state.value.draftsIn(room.id).isEmpty()
            }
            runBlocking { repo.open(room.id) }
            waitUntil(timeoutMillis = 15_000) { repo.page(room.id).value.messages.any { it.from.agent && it.stateOf == MessageState.Sent && it.text.endsWith("And oranges.") } }

            // 2. The owner writes as himself (context for Miso, no mention).
            onNodeWithTag("composer_input").performTextInput("I'll bring dessert")
            onNodeWithTag("composer_send").performClick()
            waitUntil(timeoutMillis = 15_000) { repo.page(room.id).value.messages.any { it.from.owner && it.text == "I'll bring dessert" } }

            // 3. A reaction on the message that woke Miso.
            onNodeWithTag("room_msg_${woke.id}").performClick()
            onNodeWithTag("act_react_👍").performClick()
            waitUntil(timeoutMillis = 15_000) {
                runBlocking { repo.open(room.id) }
                repo.page(room.id).value.messages.first { it.id == woke.id }.reactions.any { it.me }
            }

            // 4. The owner edits his own message inside Loopback's 15-minute window.
            val mine = repo.page(room.id).value.messages.first { it.from.owner && it.text == "I'll bring dessert" }
            onNodeWithTag("room_msg_${mine.id}").performClick()
            onNodeWithTag("act_edit").performClick()
            onNodeWithTag("composer_input").performTextInput(" and tea")
            onNodeWithTag("composer_send").performClick()
            waitUntil(timeoutMillis = 15_000) {
                runBlocking { repo.open(room.id) }
                repo.page(room.id).value.messages.first { it.id == mine.id }.let { it.edited != null && it.text == "I'll bring dessert and tea" }
            }
            waitForIdle()
            shot("e2e-2-room-after")

            // 5. The Agent's chat carries the room cards the broker wrote.
            val entries: List<LogEntry> = runBlocking { api.archivedLogs(agent) }
            val kinds = entries.mapNotNull { it.room_card?.kind }.toSet()
            assertTrue("woke" in kinds, "a woke card: $kinds")
            assertTrue("draft" in kinds || "draft_result" in kinds, "a draft card: $kinds")
            view = "chat"
            waitForIdle()
            shot("e2e-3-agent-chat")
        }
    }

    private fun androidx.compose.ui.test.ComposeUiTest.shot(name: String) {
        val dir = shots ?: return
        dir.mkdirs()
        ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(dir, "$name.png"))
    }
}

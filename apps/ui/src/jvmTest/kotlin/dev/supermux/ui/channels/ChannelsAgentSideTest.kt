package dev.supermux.ui.channels

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.unit.dp
import dev.supermux.proto.MessageState
import dev.supermux.ui.chat.setPlatformContent
import dev.supermux.ui.theme.SupermuxTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * #183: the Agent side against the prototype's data ([FakeChannelsAgentRepo]): Agent details (approach D), the room
 * view with its lines and filter, the draft's Send · Edit · Drop, the owner's composer, and the room cards.
 */
@OptIn(ExperimentalTestApi::class)
class ChannelsAgentSideTest {
    private fun ui(opened: MutableList<String> = mutableListOf()) =
        ChannelsUi(openSettings = { opened += "settings" }, revealInChat = { s, e -> opened += "$s/$e"; true })

    @Composable
    private fun Providers(repo: ChannelsAgentRepo, ui: ChannelsUi, language: dev.supermux.ui.i18n.AppLanguage? = null, content: @Composable () -> Unit) {
        SupermuxTheme {
            // The theme provides the app's language; a test's own goes inside it.
            if (language != null) dev.supermux.ui.i18n.ProvideAppLanguage(language) { Locals(repo, ui, content) } else Locals(repo, ui, content)
        }
    }

    @Composable
    private fun Locals(repo: ChannelsAgentRepo, ui: ChannelsUi, content: @Composable () -> Unit) {
        run {
            CompositionLocalProvider(
                LocalChannelsAgent provides repo,
                LocalChannelsUi provides ui,
                LocalChannelsChatSession provides ChannelsChatSession(FakeAgents.MISO, "Miso"),
            ) { content() }
        }
    }

    @Test fun details_groupRoomsByAccount_andConnectOpensSettings() = runComposeUiTest {
        val repo = FakeChannelsAgentRepo()
        val opened = mutableListOf<String>()
        val u = ui(opened)
        setPlatformContent {
            Providers(repo, u) { AgentDetailsPanel(FakeAgents.MISO, "Miso", "Claude · ~/agents/miso", repo, u, phone = false, modifier = Modifier.size(452.dp, 900.dp)) }
        }
        for (r in listOf("r1", "r2", "r5", "r7")) onNodeWithTag("room_row_$r").assertExists()
        onNodeWithTag("room_row_r4").assertDoesNotExist() // Sage's
        onNodeWithTag("request_card_q1").assertDoesNotExist() // lands with Sage
        onNodeWithText("4 rooms · 1 draft").assertExists()
        onNodeWithTag("rooms_connect").performClick()
        assertEquals(listOf("settings"), opened)
    }

    @Test fun details_requestShowsForTheAgentItWouldReach() = runComposeUiTest {
        val repo = FakeChannelsAgentRepo()
        val u = ui()
        setPlatformContent {
            Providers(repo, u) { AgentDetailsPanel(FakeAgents.SAGE, "Sage", "", repo, u, phone = false, modifier = Modifier.size(452.dp, 900.dp)) }
        }
        onNodeWithTag("request_card_q1").assertExists()
        onNodeWithTag("request_let_in").performClick()
        waitForIdle()
        assertEquals("approved", repo.state.value.requests.single().state)
        onNodeWithTag("request_card_q1").assertDoesNotExist() // let in: it no longer waits
    }

    @Test fun details_withNoRooms_offerTheFirstOne() = runComposeUiTest {
        val repo = FakeChannelsAgentRepo(rooms = "none")
        val u = ui()
        setPlatformContent {
            Providers(repo, u) { AgentDetailsPanel(FakeAgents.MISO, "Miso", "", repo, u, phone = true, modifier = Modifier.size(390.dp, 800.dp)) }
        }
        onNodeWithTag("rooms_empty").assertExists()
        onNodeWithText("No rooms yet").assertExists()
    }

    @Test fun roomView_draftSendFromAboveTheComposer() = runComposeUiTest {
        val repo = FakeChannelsAgentRepo()
        val u = ui()
        setPlatformContent {
            Providers(repo, u) { RoomViewPanel(FakeAgents.MISO, "Miso", "r1", null, false, repo, u, phone = false, modifier = Modifier.size(452.dp, 900.dp)) }
        }
        waitForIdle()
        onNodeWithTag("composer_draft").assertExists()
        onNodeWithTag("composer_draft_send").performClick()
        waitForIdle()
        assertTrue(repo.state.value.draftsIn("r1").isEmpty())
        val a8 = repo.page("r1").value.messages.first { it.id == "a8" }
        assertEquals(MessageState.Sent, a8.stateOf)
        onNodeWithTag("composer_draft").assertDoesNotExist()
    }

    @Test fun roomView_editTheDraft_sendsTheOwnersVersion() = runComposeUiTest {
        val repo = FakeChannelsAgentRepo()
        val u = ui()
        setPlatformContent {
            Providers(repo, u) { RoomViewPanel(FakeAgents.MISO, "Miso", "r1", null, false, repo, u, phone = false, modifier = Modifier.size(452.dp, 900.dp)) }
        }
        waitForIdle()
        onNodeWithTag("composer_draft_edit").performClick()
        onNodeWithTag("composer_target").assertExists()
        onNodeWithTag("composer_input").performTextInput(" And bread.")
        onNodeWithTag("composer_send").performClick()
        waitForIdle()
        val a8 = repo.page("r1").value.messages.first { it.id == "a8" }
        assertEquals(MessageState.Sent, a8.stateOf)
        assertTrue(a8.text.endsWith("And bread."), a8.text)
    }

    @Test fun roomView_agentsPart_hidesTheChatter() = runDesktopComposeUiTest(width = 452, height = 2400) {
        val repo = FakeChannelsAgentRepo()
        val u = ui()
        setPlatformContent {
            Providers(repo, u) { RoomViewPanel(FakeAgents.MISO, "Miso", "r1", null, false, repo, u, phone = false, modifier = Modifier.size(452.dp, 2000.dp)) }
        }
        waitForIdle()
        onNodeWithTag("room_msg_a1").assertExists()
        onNodeWithTag("room_joined").assertExists()
        onNodeWithTag("room_filter_part").performClick()
        waitForIdle()
        onNodeWithTag("room_msg_a1").assertDoesNotExist() // Mom's question: context only
        onNodeWithTag("room_msg_a3").assertExists() // woke Miso
        onNodeWithTag("room_msg_a9").assertExists() // not allowed, but Miso told the owner
    }

    @Test fun composer_aMentionWakesTheAgent_andItsReplyIsADraft() = runComposeUiTest {
        val repo = FakeChannelsAgentRepo()
        val u = ui()
        setPlatformContent {
            Providers(repo, u) { RoomViewPanel(FakeAgents.MISO, "Miso", "r1", null, false, repo, u, phone = false, modifier = Modifier.size(452.dp, 900.dp)) }
        }
        waitForIdle()
        onNodeWithTag("composer_input").performTextInput("@Miso is the market open today?")
        onNodeWithTag("composer_send").performClick()
        waitForIdle()
        val mine = repo.page("r1").value.messages.first { it.id == "u1" }
        assertEquals(MessageState.Woke, mine.stateOf)
        assertTrue(repo.state.value.draftsIn("r1").any { it.reply_to == "u1" })
        // Without a mention it is only context.
        onNodeWithTag("composer_input").performTextInput("see you at 8")
        onNodeWithTag("composer_send").performClick()
        waitForIdle()
        assertEquals(MessageState.Sent, repo.page("r1").value.messages.first { it.id == "u2" }.stateOf)
    }

    @Test fun roomView_lineJumpsToTheAgentsChat() = runDesktopComposeUiTest(width = 452, height = 2400) {
        val repo = FakeChannelsAgentRepo()
        val opened = mutableListOf<String>()
        val u = ui(opened)
        u.indexChat(FakeAgents.MISO, repo.agentChat(FakeAgents.MISO).map { dev.supermux.chat.TimelineItem.Msg(it) })
        setPlatformContent {
            Providers(repo, u) { RoomViewPanel(FakeAgents.MISO, "Miso", "r1", "a3", false, repo, u, phone = false, modifier = Modifier.size(452.dp, 2000.dp)) }
        }
        waitForIdle()
        onNodeWithTag("room_ann_a3").performClick()
        assertEquals(listOf("miso/t1"), opened)
    }

    @Test fun cards_drawEveryKind_andTheDraftCardSends() = runComposeUiTest {
        val repo = FakeChannelsAgentRepo()
        val u = ui()
        val entries = repo.agentChat(FakeAgents.MISO)
        setPlatformContent {
            Providers(repo, u) {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    for (e in entries) if (isRoomCard(e)) RoomCardRow(e, FakeAgents.MISO, "Miso")
                }
            }
        }
        waitForIdle()
        onAllNodesWithTag("room_card_woke").onFirst().assertExists()
        onAllNodesWithTag("room_card_summary").onFirst().assertExists()
        onNodeWithTag("card_draft_send").performClick()
        waitForIdle()
        assertTrue(repo.state.value.draftsIn("r1").isEmpty())
    }

    @Test fun header_tagSaysWhatWaits() = runComposeUiTest {
        val repo = FakeChannelsAgentRepo()
        val u = ui()
        setPlatformContent {
            Providers(repo, u) { AgentWaitingTag(FakeAgents.SAGE) { u.openDetails(FakeAgents.SAGE) } }
        }
        onNodeWithTag("chat_header_waiting").assertIsDisplayed()
        onNodeWithText("1 request").assertExists()
        onNodeWithTag("chat_header_waiting").performClick()
        assertEquals(ChannelsPanel.Details, u.panel(FakeAgents.SAGE))
    }

    @Test fun turkish_roomViewSpeaksTurkish() = runDesktopComposeUiTest(width = 452, height = 1200) {
        val repo = FakeChannelsAgentRepo()
        val u = ui()
        setPlatformContent {
            Providers(repo, u, dev.supermux.ui.i18n.AppLanguage.TURKISH) { RoomViewPanel(FakeAgents.MISO, "Miso", "r1", null, false, repo, u, phone = false, modifier = Modifier.size(452.dp, 1200.dp)) }
        }
        waitUntil(timeoutMillis = 10_000) { dev.supermux.ui.i18n.localized(dev.supermux.ui.i18n.Str.chagent_all) == "Tümü" }
        waitForIdle()
        onNodeWithText("Tümü").assertExists()
        onAllNodesWithText("Miso taslak yazdı · seni bekliyor").assertCountEquals(2) // under the bubble and above the composer
    }

    @Test fun business_pastTheWindow_onlyATemplateGoesOut() = runComposeUiTest {
        val repo = FakeChannelsAgentRepo(businessWindowOpen = false)
        val u = ui()
        setPlatformContent {
            Providers(repo, u) { RoomViewPanel(FakeAgents.NOVA, "Nova", "r3", null, false, repo, u, phone = false, modifier = Modifier.size(452.dp, 900.dp)) }
        }
        waitForIdle()
        onNodeWithTag("composer_input").assertDoesNotExist()
        onNodeWithTag("composer_templates").assertExists()
        onNodeWithTag("template_order_update").performClick()
        onNodeWithTag("template_param_0").performTextInput("#4417")
        onNodeWithTag("template_param_1").performTextInput("shipped")
        onNodeWithTag("template_send").performClick()
        waitForIdle()
        assertEquals("[order_update] #4417 · shipped", repo.page("r3").value.messages.last { it.from.owner }.text)
    }

    @Test fun aRequestWithNoAgent_reachesNoAgent_andLetThemInOpensThePicker() = runComposeUiTest {
        // Decision A (2 Dec): with no "anyone who writes in" room a request belongs to no Agent; the broker sends an
        // empty agent and the owner picks one in Settings ▸ Channels.
        val repo = FakeChannelsAgentRepo()
        val q = repo.state.value.requests.single().copy(lands = dev.supermux.proto.ChannelRequestLands(agent = "", new_direct = true))
        val state = repo.state.value.copy(requests = listOf(q))
        assertEquals(null, state.landsAgent(q))
        assertTrue(FakeAgents.names.keys.all { state.requestsFor(it).isEmpty() }, "no Agent's chat or details lists it")
        val opened = mutableListOf<String>()
        val u = ChannelsUi(openSettings = { opened += "settings" }, openRequest = { opened += "request:$it" })
        setPlatformContent {
            Providers(repo, u) { RequestCard(q, state, repo, agentNameOf = { it }, compact = false, onError = {}) }
        }
        onNodeWithText("Let them in").assertExists()
        onNodeWithTag("request_let_in").performClick()
        waitForIdle()
        assertEquals(listOf("request:${q.id}"), opened, "Settings ▸ Channels with that request's Agent picker up")
        assertEquals("waiting", repo.state.value.requests.single().state, "not approved without an Agent")
    }

    @Test fun panels_backFromARoomOpenedInTheDetails_returnsToThem() {
        val u = ChannelsUi()
        u.openDetails("a")
        u.openRoom("a", "r1")
        assertEquals(ChannelsPanel.Room("r1", null, fromDetails = true), u.panel("a"))
        u.back("a")
        assertEquals(ChannelsPanel.Details, u.panel("a"))
        u.back("a")
        assertEquals(null, u.panel("a"))
        u.openRoom("a", "r2", "m1") // from a card: back closes
        u.back("a")
        assertEquals(null, u.panel("a"))
    }
}

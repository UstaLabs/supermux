package dev.supermux.ui.settings.channels

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import dev.supermux.proto.ChannelsSnapshot
import dev.supermux.ui.adaptive.WindowWidthClass
import dev.supermux.ui.chat.setPlatformContent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** #182: Settings ▸ Channels on the prototype's data — what shows, and what each tap sends to the broker. */
@OptIn(ExperimentalTestApi::class)
class ChannelsPagesTest {
    private fun androidx.compose.ui.test.ComposeUiTest.show(repo: FakeChannelsRepository, start: String? = null, wide: Boolean = true): () -> String? {
        var sub by mutableStateOf(start)
        setPlatformContent(widthClass = if (wide) WindowWidthClass.Expanded else WindowWidthClass.Compact) {
            ChannelsSettings(repo, sub, onOpen = { sub = it }, onBack = {})
        }
        return { sub }
    }

    @Test fun the_list_shows_each_account_with_its_rooms_and_the_waiting_stranger() = runComposeUiTest {
        show(FakeChannelsRepository())
        onNodeWithText("Your account · on this machine (studio-mini)").assertIsDisplayed()
        onNodeWithTag("channels_account_a_c1").assertIsDisplayed()
        onNodeWithText("WhatsApp · Personal").assertIsDisplayed()
        onNodeWithTag("channels_room_r1").performScrollTo().assertIsDisplayed()
        onNodeWithText("Ev 🏠").assertIsDisplayed()
        onAllNodesWithText("When mentioned · Ask me first").assertCountEquals(2)
        onNodeWithText("Summary at 18:00 · Read only").assertExists()
        onNodeWithTag("channels_request_q1").assertIsDisplayed()
        onNodeWithText("Let them in → Sage").assertIsDisplayed()
    }

    @Test fun letting_a_stranger_in_approves_it_and_leaves_a_quiet_line() = runComposeUiTest {
        val repo = FakeChannelsRepository()
        show(repo)
        onNodeWithTag("channels_request_let_in").performClick()
        waitForIdle()
        assertEquals("approve q1", repo.log.last())
        onNodeWithTag("channels_request_q1").assertDoesNotExist()
        onNodeWithTag("channels_request_done_q1").assertIsDisplayed()
        // Sage now has a direct room with them on the bot.
        assertTrue(repo.snapshot.rooms.any { it.account_id == "a_c3" && it.name == "Deniz K." && it.agent == "sage" })
    }

    private fun unassigned(): FakeChannelsRepository {
        val snap = FakeChannelsRepository.prototypeSnapshot().let { s ->
            s.copy(requests = s.requests + dev.supermux.proto.ChannelRequest(
                "q9", "a_c6", dev.supermux.proto.ChannelSenderRef("s_ahmet", "Ahmet"), "Q9X-1AB", "selam",
                lands = dev.supermux.proto.ChannelRequestLands(agent = "", new_direct = true),
            ))
        }
        return FakeChannelsRepository(snap)
    }

    @Test fun a_request_that_names_no_agent_asks_who_answers_before_letting_them_in() = runComposeUiTest {
        val repo = unassigned()
        show(repo)
        onNodeWithText("No Agent has them yet: you pick who answers when you let them in.").assertExists()
        onAllNodesWithTag("channels_request_let_in")[1].performClick()
        waitForIdle()
        onNodeWithTag("channels_request_pick_sheet").assertExists()
        assertTrue(repo.log.none { it.startsWith("approve q9") })
        onNodeWithTag("channels_request_pick_nova").performClick()
        waitForIdle()
        assertEquals("approve q9 agent=nova", repo.log.last())
        assertTrue(repo.snapshot.rooms.any { it.name == "Ahmet" && it.agent == "nova" && it.looks == "every" })
    }

    @Test fun the_notifications_let_them_in_opens_the_app_at_the_agent_picker() = runComposeUiTest {
        val repo = unassigned()
        show(repo, "request:q9")
        onNodeWithTag("channels_request_pick_sheet").assertExists()
        onNodeWithTag("channels_request_pick_miso").performClick()
        waitForIdle()
        assertEquals("approve q9 agent=miso", repo.log.last())
    }

    @Test fun no_accounts_shows_the_empty_state_and_opens_the_add_flow() = runComposeUiTest {
        val at = show(FakeChannelsRepository(ChannelsSnapshot()))
        onNodeWithTag("channels_empty").assertIsDisplayed()
        onNodeWithTag("channels_empty_connect").performClick()
        waitForIdle()
        assertEquals("add", at())
        onNodeWithTag("channels_add_grid").assertIsDisplayed()
    }

    @Test fun a_room_changes_one_thing_at_a_time() = runComposeUiTest {
        val repo = FakeChannelsRepository()
        show(repo, "room:a_c6:r1")
        onNodeWithTag("channels_agent_miso").assertIsDisplayed()
        onNodeWithTag("channels_looks_schedule").performScrollTo().performClick()
        waitForIdle()
        assertEquals("patchRoom r1 looks=schedule at=18:00", repo.log.last())
        onNodeWithTag("channels_time_09:00").performScrollTo().performClick()
        waitForIdle()
        assertEquals("patchRoom r1 at=09:00,18:00", repo.log.last())
        onNodeWithTag("channels_may_send").performScrollTo().performClick()
        waitForIdle()
        assertEquals("patchRoom r1 may=send", repo.log.last())
        onNodeWithTag("channels_agent_nova").performScrollTo().performClick()
        waitForIdle()
        assertEquals("patchRoom r1 agent=nova", repo.log.last())
        onNodeWithTag("channels_who_me").performScrollTo().performClick()
        waitForIdle()
        assertEquals("patchRoom r1 who=me", repo.log.last())
    }

    @Test fun the_owners_own_number_warns_and_wakes_on_a_trigger_word() = runComposeUiTest {
        val repo = FakeChannelsRepository()
        show(repo, "room:a_c1:r7")
        onNodeWithTag("channels_trigger").performScrollTo().assertIsDisplayed()
        onNodeWithText("Miso,").assertIsDisplayed()
        onNodeWithTag("channels_may_send").performScrollTo().performClick()
        waitForIdle()
        onNodeWithTag("channels_warn_as_you").performScrollTo().assertIsDisplayed()
        onNodeWithTag("channels_trigger_edit").performScrollTo().performClick()
        onNodeWithTag("channels_trigger_field").performTextClearance()
        onNodeWithTag("channels_trigger_field").performTextInput(" Hey, ")
        onNodeWithTag("channels_trigger_save").performClick()
        waitForIdle()
        assertEquals("patchRoom r7 word=Hey,", repo.log.last())
    }

    @Test fun a_business_number_shows_what_to_paste_into_meta() = runComposeUiTest {
        show(FakeChannelsRepository(), "account:a_c2")
        waitUntil(timeoutMillis = 5_000) { runCatching { onNodeWithTag("channels_setup").assertExists() }.isSuccess }
        onNodeWithText("https://h-studio.relay.supermux.dev/channels/hooks/whatsapp_business/a_c2").assertExists()
        onNodeWithText("vt_7f3c9a1e").assertExists()
    }

    @Test fun without_a_public_address_the_webhook_panel_says_to_turn_on_the_relay() = runComposeUiTest {
        show(FakeChannelsRepository(publicUrl = null), "account:a_c2")
        waitUntil(timeoutMillis = 5_000) { runCatching { onNodeWithTag("channels_setup_no_url").assertExists() }.isSuccess }
        onNodeWithTag("channels_setup_url").assertDoesNotExist()
        onNodeWithText("vt_7f3c9a1e").assertExists()
    }

    @Test fun the_whatsapp_picker_offers_message_yourself_first() = runComposeUiTest {
        val repo = FakeChannelsRepository()
        show(repo, "add:a_c1")
        waitUntil(timeoutMillis = 5_000) { runCatching { onNodeWithTag("channels_pick_wa:self").assertExists() }.isSuccess }
        onNodeWithText("Your own chat: talk 1:1 with the Agent there").assertExists()
        onNodeWithTag("channels_pick_wa:self").performClick()
        waitForIdle()
        onNodeWithText("Add 1 room").performScrollTo().performClick()
        waitForIdle()
        assertTrue(repo.log.last().endsWith("wa:self>miso"), repo.log.last())
        assertEquals(true, repo.snapshot.rooms.single { it.name == "Message yourself" }.self_chat)
    }

    @Test fun a_self_chat_room_says_every_message_goes_to_the_agent_and_has_no_own_number_warning() = runComposeUiTest {
        val snap = FakeChannelsRepository.prototypeSnapshot().let { s ->
            s.copy(rooms = s.rooms + dev.supermux.proto.ChannelRoom("r_me", "me", "a_c1", "Message yourself", "direct", "miso", "every", may = "send", self_chat = true))
        }
        show(FakeChannelsRepository(snap), "room:a_c1:r_me")
        onNodeWithText("Every message you write here goes to Miso.").performScrollTo().assertExists()
        onNodeWithTag("channels_warn_as_you").assertDoesNotExist()
        onNodeWithTag("channels_self_mark_box").assertDoesNotExist()
    }

    @Test fun an_older_message_yourself_room_is_marked_with_one_tap() = runComposeUiTest {
        val snap = FakeChannelsRepository.prototypeSnapshot().let { s ->
            s.copy(rooms = s.rooms + dev.supermux.proto.ChannelRoom("r_old", "me", "a_c6", "Message yourself", "direct", "miso", "every"))
        }
        val repo = FakeChannelsRepository(snap)
        show(repo, "room:a_c6:r_old")
        onNodeWithTag("channels_self_mark").performClick()
        waitForIdle()
        assertEquals("patchRoom r_old self=true", repo.log.last())
        onNodeWithTag("channels_self_mark_box").assertDoesNotExist()
    }

    @Test fun whose_number_can_be_changed_on_the_account_page() = runComposeUiTest {
        val repo = FakeChannelsRepository()
        show(repo, "account:a_c6")
        onNodeWithTag("channels_warn_own").assertDoesNotExist()
        onNodeWithTag("channels_whose_mine").performScrollTo().performClick()
        waitForIdle()
        assertEquals("patchAccount a_c6 own=true", repo.log.last())
        // Now it is the owner's own number: the ban warning shows.
        onNodeWithTag("channels_warn_own").assertExists()
    }

    @Test fun a_chat_that_starts_while_the_picker_is_open_shows_up_and_becomes_an_every_message_room() = runComposeUiTest {
        val repo = FakeChannelsRepository(refreshMs = 30_000)
        show(repo, "add:a_c6")
        waitUntil(timeoutMillis = 5_000) { runCatching { onNodeWithTag("channels_pick_wa:self").assertExists() }.isSuccess }
        onNodeWithTag("channels_pick_wa:ahmet").assertDoesNotExist()
        // The owner writes to the spare number from his own WhatsApp.
        repo.chatStarts("a_c6", dev.supermux.proto.ChannelChatInfo("wa:ahmet", "Ahmet", "direct", 2, last_activity = "2026-12-02T10:00:00Z"))
        mainClock.advanceTimeBy(11_000)
        waitUntil(timeoutMillis = 5_000) { runCatching { onNodeWithTag("channels_pick_wa:ahmet").assertExists() }.isSuccess }
        onNodeWithTag("channels_pick_wa:ahmet").performClick()
        waitForIdle()
        onNodeWithText("Add 1 room").performScrollTo().performClick()
        waitForIdle()
        val room = repo.snapshot.rooms.single { it.name == "Ahmet" }
        assertEquals("every", room.looks)
    }

    @Test fun a_spare_number_has_no_ban_warning_on_its_account_page() = runComposeUiTest {
        show(FakeChannelsRepository(), "account:a_c6")
        onNodeWithTag("channels_account_page").assertIsDisplayed()
        onNodeWithTag("channels_warn_own").assertDoesNotExist()
        onNodeWithText("People who message +90 541 ··· 77 ask first; you let them in.").assertExists()
    }

    @Test fun the_own_number_account_page_warns_and_disconnects_after_asking() = runComposeUiTest {
        val repo = FakeChannelsRepository()
        val at = show(repo, "account:a_c1")
        onNodeWithTag("channels_warn_own").assertIsDisplayed()
        onNodeWithTag("channels_disconnect").performScrollTo().performClick()
        waitForIdle()
        onNodeWithTag("channels_disconnect_confirm").performClick()
        waitForIdle()
        assertEquals("disconnect a_c1", repo.log.last())
        assertTrue(repo.snapshot.rooms.none { it.account_id == "a_c1" })
        assertEquals(null, at())
    }

    @Test fun a_telegram_bot_connects_by_token_and_its_picked_chats_become_rooms() = runComposeUiTest {
        val repo = FakeChannelsRepository()
        val at = show(repo, "add")
        onNodeWithTag("channels_svc_telegram").performClick()
        waitForIdle()
        onNodeWithTag("channels_how_telegrambot").performClick()
        onNodeWithTag("channels_add_continue").performClick()
        waitForIdle()
        // Continue with no token marks the field instead of asking the broker.
        onNodeWithTag("channels_add_continue").performClick()
        waitForIdle()
        assertTrue(repo.log.none { it.startsWith("connect") })
        onNodeWithTag("channels_field_token").performTextInput("7712:AAH9")
        onNodeWithTag("channels_add_continue").performClick()
        waitUntil(timeoutMillis = 5_000) { runCatching { onNodeWithTag("channels_connected_as").assertExists() }.isSuccess }
        assertEquals(listOf("createAccount telegram/bot own=null", "login a_100 secrets"), repo.log.takeLast(2))
        onNodeWithTag("channels_add_continue").performClick()
        waitUntil(timeoutMillis = 5_000) { runCatching { onNodeWithTag("channels_pick").assertExists() }.isSuccess }
        onNodeWithText("acme-dev").performClick()
        waitForIdle()
        onNodeWithText("Add 1 room").performScrollTo().performClick()
        waitForIdle()
        assertTrue(repo.log.last().startsWith("addRooms ") && repo.log.last().endsWith("tg:acme-dev>miso"), repo.log.last())
        assertEquals(null, at())
    }

    @Test fun whatsapp_shows_a_qr_and_links_when_the_phone_scans_it() = runComposeUiTest {
        val repo = FakeChannelsRepository(scanAfterSec = 2)
        show(repo, "add")
        onNodeWithTag("channels_svc_whatsapp").performClick()
        waitForIdle()
        onNodeWithTag("channels_how_whatsapplinked").performClick()
        onNodeWithTag("channels_add_continue").performClick()
        waitForIdle()
        onNodeWithTag("channels_warn_main").performScrollTo().assertIsDisplayed()
        onNodeWithTag("channels_add_continue").assertIsNotEnabled()
        onNodeWithTag("channels_whose_spare").performScrollTo().performClick()
        // The fake phone scans on the first poll (2 s).
        mainClock.advanceTimeBy(2_500)
        waitUntil(timeoutMillis = 5_000) { runCatching { onNodeWithTag("channels_add_continue").assertIsEnabled() }.isSuccess }
        onNodeWithTag("channels_add_continue").performClick()
        waitUntil(timeoutMillis = 5_000) { runCatching { onNodeWithTag("channels_pick").assertExists() }.isSuccess }
        assertTrue(repo.log.contains("createAccount whatsapp/linked_number own=true"), repo.log.toString())
        assertTrue(repo.log.contains("login a_100 qr"), repo.log.toString())
        // "A spare" was picked after the QR came: the account learns it on Continue.
        assertTrue(repo.log.contains("patchAccount a_100 own=false"), repo.log.toString())
    }

    @Test fun a_refused_change_says_why() = runComposeUiTest {
        val repo = FakeChannelsRepository(failWith = "That room is not yours to change.")
        show(repo, "room:a_c6:r1")
        onNodeWithTag("channels_may_never").performScrollTo().performClick()
        waitForIdle()
        onNodeWithTag("channels_error").performScrollTo().assertIsDisplayed()
        onNodeWithText("Couldn’t change it: That room is not yours to change.").assertExists()
    }

    @Test fun a_phone_shows_the_same_pages() = runComposeUiTest {
        show(FakeChannelsRepository(), wide = false)
        onNodeWithTag("channels_account_a_c1").assertIsDisplayed()
    }
}

@OptIn(ExperimentalTestApi::class)
class ChannelsConnectFailuresTest {
    @Test fun a_refused_token_says_why_and_the_half_made_account_goes_on_retry() = runComposeUiTest {
        val repo = FakeChannelsRepository()
        var sub by mutableStateOf<String?>("add")
        setPlatformContent { ChannelsSettings(repo, sub, onOpen = { sub = it }, onBack = {}) }
        onNodeWithTag("channels_svc_telegram").performClick()
        waitForIdle()
        onNodeWithTag("channels_how_telegrambot").performClick()
        onNodeWithTag("channels_add_continue").performClick()
        waitForIdle()
        onNodeWithTag("channels_field_token").performTextInput("bad")
        onNodeWithTag("channels_add_continue").performClick()
        waitForIdle()
        onNodeWithText("Couldn’t connect: The service refused that token.").assertExists()
        // A new token is put on the same account and tried again, not a second account.
        onNodeWithTag("channels_field_token").performTextClearance()
        onNodeWithTag("channels_field_token").performTextInput("7712:good")
        onNodeWithTag("channels_add_continue").performClick()
        waitUntil(timeoutMillis = 5_000) { runCatching { onNodeWithTag("channels_connected_as").assertExists() }.isSuccess }
        assertEquals(1, repo.log.count { it.startsWith("createAccount") }, repo.log.toString())
        assertTrue(repo.log.contains("patchAccount a_100"), repo.log.toString())
    }

    @Test fun a_service_the_broker_cannot_run_is_offered_as_later() = runComposeUiTest {
        val snap = FakeChannelsRepository.prototypeSnapshot().let { s ->
            s.copy(services = s.services.map { if (it.service == "whatsapp") it.copy(available = false, why_not = "not available on this computer yet") else it })
        }
        var sub by mutableStateOf<String?>("add")
        setPlatformContent { ChannelsSettings(FakeChannelsRepository(snap), sub, onOpen = { sub = it }, onBack = {}) }
        onNodeWithTag("channels_svc_whatsapp").performClick()
        waitForIdle()
        onNodeWithText("not available on this computer yet").assertExists()
        onNodeWithTag("channels_how_whatsappbusiness").performClick()
        onNodeWithTag("channels_add_continue").assertIsEnabled()
    }
}

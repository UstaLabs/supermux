package dev.supermux.ui.settings.channels

import dev.supermux.proto.ChannelRequest
import dev.supermux.proto.ChannelRequestLands
import dev.supermux.proto.ChannelsSnapshot
import dev.supermux.proto.RoomKind
import dev.supermux.proto.RoomLooks
import dev.supermux.proto.RoomMay
import dev.supermux.proto.RoomWho
import dev.supermux.ui.nav.SettingsSection
import dev.supermux.ui.settings.settingsParentSub
import dev.supermux.ui.settings.settingsSubOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** #182: Settings ▸ Channels' own logic, without a screen. */
class ChannelsModelTest {
    @Test fun every_place_round_trips_through_its_sub_page() {
        val places = listOf(
            ChannelsPlace.Home, ChannelsPlace.Add, ChannelsPlace.Account("a_1"), ChannelsPlace.Room("a_1", "r_2"),
            ChannelsPlace.PickMore("a_1"), ChannelsPlace.Relink("a_1"),
        )
        for (p in places) assertEquals(p, ChannelsPlace.of(p.sub()), "$p")
    }

    @Test fun back_climbs_one_level_room_to_account_to_list() {
        assertEquals(ChannelsPlace.Account("a_1"), ChannelsPlace.Room("a_1", "r_2").parent())
        assertEquals(ChannelsPlace.Home, ChannelsPlace.Account("a_1").parent())
        assertEquals(ChannelsPlace.Account("a_1"), ChannelsPlace.PickMore("a_1").parent())
        // The hub asks for a parent only below the page: a room goes to its account, an account to the page itself.
        assertEquals("account:a_1", settingsParentSub(SettingsSection.Channels, "room:a_1:r_2"))
        assertNull(settingsParentSub(SettingsSection.Channels, "account:a_1"))
        assertNull(settingsParentSub(SettingsSection.Voice, "glossary"))
    }

    @Test fun an_address_bar_cannot_open_a_page_channels_does_not_have() {
        assertNull(ChannelsPlace.of("room:a_1"))
        assertNull(ChannelsPlace.of("account:../../etc"))
        assertNull(ChannelsPlace.of("nonsense"))
        assertNull(settingsSubOrNull(SettingsSection.Channels, "room:x"))
        assertEquals("room:a_1:r_2", settingsSubOrNull(SettingsSection.Channels, "room:a_1:r_2"))
    }

    @Test fun new_rooms_start_safe() {
        assertEquals(Triple(RoomLooks.Mention, RoomMay.Ask, RoomWho.Everyone), defaultRoomRules(RoomKind.Group))
        assertEquals(Triple(RoomLooks.Every, RoomMay.Ask, RoomWho.Everyone), defaultRoomRules(RoomKind.Direct))
        assertEquals(Triple(RoomLooks.Schedule, RoomMay.Never, RoomWho.Everyone), defaultRoomRules(RoomKind.Label))
    }

    @Test fun summary_times_toggle_but_a_schedule_keeps_one() {
        assertEquals(listOf("09:00", "18:00"), toggleSummaryTime(listOf("18:00"), "09:00"))
        assertEquals(listOf("18:00"), toggleSummaryTime(listOf("09:00", "18:00"), "09:00"))
        assertEquals(listOf("18:00"), toggleSummaryTime(listOf("18:00"), "18:00"))
    }

    @Test fun a_stranger_lands_where_the_broker_says_else_in_the_accounts_anyone_room() {
        val snap = FakeChannelsRepository.prototypeSnapshot()
        val q = snap.requests.single()
        assertEquals(RequestLanding.NewDirect("sage"), snap.landingOf(q))
        val toShop = ChannelRequest("q2", "a_c2", lands = null)
        val landing = snap.landingOf(toShop)
        assertTrue(landing is RequestLanding.InRoom && landing.room.id == "r3")
        assertEquals(RequestLanding.Nowhere, ChannelsSnapshot().landingOf(ChannelRequest("q3", "a_x", lands = ChannelRequestLands())))
    }

    @Test fun gmail_fills_googles_servers_and_drops_the_app_passwords_spaces() {
        val f = connectFields(ConnectWay.Gmail, mapOf(ConnectField.ADDRESS to " you@gmail.com ", ConnectField.APP_PASSWORD to "abcd efgh ijkl mnop"))
        assertEquals("you@gmail.com", f[ConnectField.ADDRESS])
        assertEquals("abcdefghijklmnop", f[ConnectField.APP_PASSWORD])
        assertEquals("imap.gmail.com", f[ConnectField.IMAP_HOST])
        assertEquals("smtp.gmail.com", f[ConnectField.SMTP_HOST])
        assertEquals(listOf(ConnectField.BOT_TOKEN), requiredOf(ConnectWay.TelegramBot))
    }

    @Test fun a_picked_chat_goes_to_the_agent_that_already_has_rooms_there() {
        val snap = FakeChannelsRepository.prototypeSnapshot()
        assertEquals("sage", suggestedAgent(snap, "a_c3", listOf("miso", "nova", "sage")))
        assertEquals("miso", suggestedAgent(snap, "a_unknown", listOf("miso", "nova")))
        assertNull(suggestedAgent(snap, "a_c3", emptyList()))
    }

    @Test fun a_codes_minutes_left_count_down_to_zero() {
        val at = "2026-12-02T08:00:00Z"
        val ms = parseIsoMillis(at)!!
        assertEquals(58, minutesLeft(at, ms - 58 * 60_000L - 10_000L))
        assertEquals(0, minutesLeft(at, ms + 5_000L))
        assertNull(minutesLeft(null, ms))
    }

    @Test fun whatsapp_business_shares_whatsapps_tile_and_later_services_are_not_connectable() {
        val snap = FakeChannelsRepository.prototypeSnapshot()
        assertEquals(ServiceMark.WhatsApp, snap.accounts.first { it.id == "a_c2" }.mark())
        assertEquals(3, snap.countOf(ServiceMark.WhatsApp))
        assertTrue(ServiceMark.WhatsApp.connectable())
        assertTrue(!ServiceMark.Slack.connectable() && !ServiceMark.Sms.connectable())
    }

    @Test fun whatsapps_engine_codes_read_as_sentences_and_other_details_as_said() {
        val a = dev.supermux.proto.ChannelAccount("a_1", "whatsapp", "linked_number", status = "logged_out", status_detail = "temporary_ban: 24h")
        assertEquals("WhatsApp has blocked this number for a while. Wait before linking again, and use a spare number.", a.detailText())
        assertEquals("Token revoked by Telegram", a.copy(status_detail = "Token revoked by Telegram").detailText())
        assertEquals("It was logged out by the service.", a.copy(status_detail = null).detailText())
    }

    @Test fun the_picker_puts_the_self_chat_first_then_one_to_one_chats_newest_first_then_groups() {
        val chats = listOf(
            dev.supermux.proto.ChannelChatInfo("g1", "Ev", "group", 5, last_activity = "2026-12-02T09:00:00Z"),
            dev.supermux.proto.ChannelChatInfo("d1", "Kerem", "direct", last_activity = "2026-12-01T09:00:00Z"),
            dev.supermux.proto.ChannelChatInfo("me", "Message yourself", "direct", 1),
            dev.supermux.proto.ChannelChatInfo("d2", "Annem", "direct", last_activity = "2026-12-02T08:00:00Z"),
        )
        assertEquals(listOf("me", "d2", "d1", "g1"), chats.orderedForPicker().map { it.chat_ref })
        assertTrue(dev.supermux.proto.ChannelChatInfo("x", "Me", "direct", is_self = true).isSelfChat())
        assertTrue(!dev.supermux.proto.ChannelChatInfo("y", "Message yourself", "group").isSelfChat())
    }

    @Test fun a_room_named_only_by_a_phone_number_is_masked_other_names_are_kept() {
        assertEquals("+628 ··· 08", roomNameFor("+62 812-3456-7808"))
        assertEquals("Ahmet", roomNameFor("Ahmet"))
        assertEquals("Ev 🏠", roomNameFor("Ev 🏠"))
        assertEquals("Room 2026", roomNameFor("Room 2026"))
    }

    @Test fun a_request_that_names_no_agent_is_no_agents_never_a_guess_from_other_rooms() {
        val snap = FakeChannelsRepository.prototypeSnapshot()
        // a_c1 has rooms (Miso's) but no "anyone" room: an empty Agent stays unassigned.
        val q = ChannelRequest("q", "a_c1", lands = ChannelRequestLands(agent = "", new_direct = true))
        assertEquals(RequestLanding.Nowhere, snap.landingOf(q))
        assertEquals(null, RequestLanding.Nowhere.agent())
        assertEquals(ChannelsPlace.Request("q_1"), ChannelsPlace.of("request:q_1"))
    }
}

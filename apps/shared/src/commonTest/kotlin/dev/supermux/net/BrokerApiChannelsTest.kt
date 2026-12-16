package dev.supermux.net

import dev.supermux.proto.AccountStatus
import dev.supermux.proto.ChannelService
import dev.supermux.proto.CreateAccountBody
import dev.supermux.proto.LoginBody
import dev.supermux.proto.NewRoom
import dev.supermux.proto.RoomKind
import dev.supermux.proto.RoomLooks
import dev.supermux.proto.RoomPatch
import dev.supermux.proto.actorName
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** #182: the app's Channels calls — their method, path and body, and what the answers decode to. */
class BrokerApiChannelsTest {
    private fun api(body: String, status: HttpStatusCode = HttpStatusCode.OK, sink: MutableList<HttpRequestData>): BrokerApi {
        val engine = MockEngine { req ->
            sink.add(req)
            respond(ByteReadChannel(body), status, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        return BrokerApi("http://h", "tok", HttpClient(engine))
    }

    private fun HttpRequestData.bodyText(): String = (body as? io.ktor.http.content.TextContent)?.text ?: ""

    private val snapshot = """
        {"accounts":[{"id":"a_1","service":"whatsapp","how":"linked_number","label":"Personal","address_masked":"+62 8·· ··· 08",
          "status":"logged_out","status_detail":"WhatsApp logged this device out","own_identity":true,"read_receipts":false,
          "sign_replies":true,"scope":"private","owner":"owner","created_by":{"kind":"owner","user":"owner"},"some_new_field":1}],
         "rooms":[{"id":"r_1","handle":"ev","account_id":"a_1","name":"Ev 🏠","kind":"group","chat_ref":"123@g.us","agent":"s1",
          "looks":"mention","summary_at":[],"may":"ask","who":"everyone","people":[],"trigger_word":null,"people_count":5,
          "retention_days":30,"scope":"private","owner":"owner"}],
         "requests":[],"drafts":[],"capabilities":{"a_1":{"edit":{"supported":true,"window_sec":900},"delete":{"supported":true,"window_sec":172800},
          "react":true,"reply":true,"threads":false,"groups":true,"mentions":true,"files":{"kinds":["photo"],"max_bytes":1},"reply_window_sec":null,
          "read_receipts":true,"send_rate":null,"instant":true}},
         "services":[{"service":"whatsapp","how":"linked_number","available":false,"why_not":"not available on this computer yet","connect":"qr_or_phone","fields":[],"risk":"bans"}]}
    """.trimIndent()

    @Test fun the_snapshot_decodes_with_the_brokers_own_names_and_ignores_new_fields() = runTest {
        val sink = mutableListOf<HttpRequestData>()
        val s = api(snapshot, sink = sink).getChannels()
        assertEquals("/channels", sink.single().url.encodedPath)
        assertEquals(HttpMethod.Get, sink.single().method)
        val a = s.accounts.single()
        assertEquals(ChannelService.WhatsApp, a.serviceKind)
        assertEquals(AccountStatus.LoggedOut, a.statusKind)
        assertEquals("owner", a.created_by?.actorName())
        val r = s.rooms.single()
        assertEquals(RoomKind.Group, r.kindOf)
        assertEquals(RoomLooks.Mention, r.looksOf)
        assertNull(r.trigger_word)
        assertEquals(900L, s.capabilities.getValue("a_1").edit.window_sec)
        assertEquals(false, s.serviceInfo("whatsapp", "linked_number")?.available)
    }

    @Test fun an_unknown_value_reads_as_unknown_not_a_failed_snapshot() = runTest {
        val sink = mutableListOf<HttpRequestData>()
        val s = api(snapshot.replace("\"looks\":\"mention\"", "\"looks\":\"sometimes\""), sink = sink).getChannels()
        assertNull(s.rooms.single().looksOf)
    }

    @Test fun a_room_patch_sends_only_what_changes() = runTest {
        val sink = mutableListOf<HttpRequestData>()
        api(snapshot, sink = sink).patchChannelRoom("r_1", RoomPatch(looks = "schedule", summary_at = listOf("18:00")))
        val req = sink.single()
        assertEquals(HttpMethod.Patch, req.method)
        assertEquals("/channels/rooms/r_1", req.url.encodedPath)
        assertEquals("""{"looks":"schedule","summary_at":["18:00"]}""", req.bodyText())
    }

    @Test fun clearing_the_trigger_word_sends_null_not_an_empty_word() = runTest {
        val sink = mutableListOf<HttpRequestData>()
        api("{}", sink = sink).patchChannelRoom("r_1", RoomPatch(trigger_word = " "))
        assertEquals("""{"trigger_word":null}""", sink.single().bodyText())
        sink.clear()
        api("{}", sink = sink).patchChannelRoom("r_1", RoomPatch(trigger_word = "Hey,"))
        assertEquals("""{"trigger_word":"Hey,"}""", sink.single().bodyText())
    }

    @Test fun the_setup_route_reads_what_to_paste_or_nothing() = runTest {
        val sink = mutableListOf<HttpRequestData>()
        val s = api("""{"setup":{"callback_url":"https://h-x.relay.supermux.dev/channels/hooks/whatsapp_business/a_1","verify_token":"vt_1","fields":["messages"]}}""", sink = sink)
            .channelAccountSetup("a_1")
        assertEquals("/channels/accounts/a_1/setup", sink.single().url.encodedPath)
        assertEquals("vt_1", s?.verify_token)
        assertEquals(null, api("""{"setup":null}""", sink = sink).channelAccountSetup("a_2"))
    }

    @Test fun a_picked_chat_becomes_a_room_with_its_agent() = runTest {
        val sink = mutableListOf<HttpRequestData>()
        api("""{"room":{}}""", sink = sink).addChannelRoom(NewRoom("123@g.us", "s1", "Ev 🏠", "group", 5, account_id = "a_1"))
        assertEquals("/channels/rooms", sink.single().url.encodedPath)
        assertEquals(HttpMethod.Post, sink.single().method)
        assertEquals("""{"chat_ref":"123@g.us","agent":"s1","name":"Ev 🏠","kind":"group","people_count":5,"account_id":"a_1"}""", sink.single().bodyText())
    }

    @Test fun the_room_picker_reads_chats_with_the_room_they_already_are() = runTest {
        val sink = mutableListOf<HttpRequestData>()
        val chats = api("""{"chats":[{"chat_ref":"1@g.us","name":"Ev","kind":"group","people_count":5,"last_activity":null,"room_id":"r_1"}]}""", sink = sink)
            .channelChats("a_1")
        assertEquals("/channels/accounts/a_1/chats", sink.single().url.encodedPath)
        assertEquals("r_1", chats.single().room_id)
    }

    @Test fun requests_are_approved_and_ignored_by_their_own_paths() = runTest {
        val sink = mutableListOf<HttpRequestData>()
        val a = api("""{"request":{},"room":{}}""", sink = sink)
        a.approveChannelRequest("q_1")
        a.ignoreChannelRequest("q_2")
        assertEquals(listOf("/channels/requests/q_1/approve", "/channels/requests/q_2/ignore"), sink.map { it.url.encodedPath })
        assertTrue(sink.all { it.method == HttpMethod.Post })
    }

    @Test fun connecting_makes_the_account_then_logs_it_in() = runTest {
        val sink = mutableListOf<HttpRequestData>()
        val acc = api("""{"account":{"id":"a_9","service":"telegram","how":"bot","label":"Bot","status":"connecting"}}""", sink = sink)
            .createChannelAccount(CreateAccountBody("telegram", "bot", "Bot", secrets = mapOf("token" to "7712:AAH")))
        assertEquals("a_9", acc.id)
        assertEquals("/channels/accounts", sink.single().url.encodedPath)
        assertTrue(sink.single().bodyText().contains(""""secrets":{"token":"7712:AAH"}"""))
        sink.clear()
        api("""{"ok":true}""", HttpStatusCode.Accepted, sink).loginChannelAccount("a_9", LoginBody("phone", "+62812345678"))
        assertEquals("/channels/accounts/a_9/login", sink.single().url.encodedPath)
        assertEquals("""{"method":"phone","phone":"+62812345678"}""", sink.single().bodyText())
    }

    @Test fun a_login_frame_decodes() {
        val f = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; classDiscriminator = "type" }
            .decodeFromString<dev.supermux.proto.ServerFrame>("""{"type":"channels_login","account":"a_9","step":"qr","qr":"2@x","expires_at":"2026-12-02T08:00:20Z"}""")
        assertEquals(dev.supermux.proto.ServerFrame.ChannelsLogin("a_9", "qr", qr = "2@x", expires_at = "2026-12-02T08:00:20Z"), f)
    }

    @Test fun a_refusal_carries_the_brokers_words() = runTest {
        val sink = mutableListOf<HttpRequestData>()
        val e = assertFailsWith<ChannelsApiException> {
            api("""{"error":"That bot token was refused by Telegram.","code":"service_error"}""", HttpStatusCode.UnprocessableEntity, sink)
                .loginChannelAccount("a_9", LoginBody("secrets"))
        }
        assertEquals(422, e.status)
        assertEquals("That bot token was refused by Telegram.", e.message)
    }

    @Test fun a_broker_without_channels_answers_404() = runTest {
        val sink = mutableListOf<HttpRequestData>()
        val e = assertFailsWith<ChannelsApiException> { api("not found", HttpStatusCode.NotFound, sink).getChannels() }
        assertEquals(404, e.status)
    }
}

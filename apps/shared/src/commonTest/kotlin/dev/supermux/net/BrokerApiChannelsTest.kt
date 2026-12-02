package dev.supermux.net

import dev.supermux.proto.AccountStatus
import dev.supermux.proto.ChannelService
import dev.supermux.proto.ConnectBody
import dev.supermux.proto.ConnectStepKind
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
         "requests":[],"settings":{"sign_replies":true,"strangers":"ask"}}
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

    @Test fun picked_chats_become_rooms_with_their_agent() = runTest {
        val sink = mutableListOf<HttpRequestData>()
        api(snapshot, sink = sink).addChannelRooms("a_1", listOf(NewRoom("123@g.us", "s1", "Ev 🏠", "group")))
        assertEquals("/channels/accounts/a_1/rooms", sink.single().url.encodedPath)
        assertTrue(sink.single().bodyText().contains(""""rooms":[{"chat_ref":"123@g.us","agent":"s1","name":"Ev 🏠","kind":"group"}]"""))
    }

    @Test fun requests_are_approved_and_ignored_by_their_own_paths() = runTest {
        val sink = mutableListOf<HttpRequestData>()
        val a = api(snapshot, sink = sink)
        a.approveChannelRequest("q_1")
        a.ignoreChannelRequest("q_2")
        assertEquals(listOf("/channels/requests/q_1/approve", "/channels/requests/q_2/ignore"), sink.map { it.url.encodedPath })
        assertTrue(sink.all { it.method == HttpMethod.Post })
    }

    @Test fun a_connect_attempt_starts_and_reads_its_step() = runTest {
        val sink = mutableListOf<HttpRequestData>()
        val at = api("""{"id":"c_1","account_id":"a_9","step":"qr","qr":"2@abc","expires_at":"2026-12-02T08:00:20Z"}""", sink = sink)
            .startChannelConnect(ConnectBody("whatsapp", "linked_number", "qr", fields = mapOf("own_identity" to "false")))
        assertEquals("/channels/connect", sink.single().url.encodedPath)
        assertTrue(sink.single().bodyText().contains(""""method":"qr""""))
        assertEquals(ConnectStepKind.Qr, at.stepOf)
        assertEquals("2@abc", at.qr)
    }

    @Test fun a_refusal_carries_the_brokers_words() = runTest {
        val sink = mutableListOf<HttpRequestData>()
        val e = assertFailsWith<ChannelsApiException> {
            api("""{"error":"That bot token was refused by Telegram."}""", HttpStatusCode.BadRequest, sink).startChannelConnect(
                ConnectBody("telegram", "bot", "secrets", fields = mapOf("bot_token" to "x")),
            )
        }
        assertEquals(400, e.status)
        assertEquals("That bot token was refused by Telegram.", e.message)
    }

    @Test fun a_broker_without_channels_answers_404() = runTest {
        val sink = mutableListOf<HttpRequestData>()
        val e = assertFailsWith<ChannelsApiException> { api("not found", HttpStatusCode.NotFound, sink).getChannels() }
        assertEquals(404, e.status)
    }
}

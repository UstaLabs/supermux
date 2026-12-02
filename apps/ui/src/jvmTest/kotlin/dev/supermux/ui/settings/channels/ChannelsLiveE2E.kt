package dev.supermux.ui.settings.channels

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import dev.supermux.net.BrokerApi
import dev.supermux.net.BrokerClient
import dev.supermux.proto.ChannelsSnapshot
import dev.supermux.proto.NewRoom
import dev.supermux.proto.SessionInfo
import dev.supermux.state.cioHttpFactory
import dev.supermux.ui.adaptive.WindowWidthClass
import dev.supermux.ui.chat.setPlatformContent
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * #182's manual e2e, written down: the real Settings ▸ Channels against a REAL throwaway broker (Loopback on), over
 * its real HTTP API and its real /ws frames, every step checked on the broker's own state. A no-op unless pointed at
 * one (never the live broker):
 *   CHANNELS_E2E_URL=http://127.0.0.1:19182 CHANNELS_E2E_TOKEN=… CHANNELS_E2E_AGENTS=<miso-id>:Miso,<sage-id>:Sage \
 *   SHOTS_DIR=/tmp/e2e ./gradlew :ui:jvmTest --tests '*ChannelsLiveE2E*'
 */
@OptIn(ExperimentalTestApi::class)
class ChannelsLiveE2E {
    @Test fun connect_pick_change_and_disconnect_against_a_real_broker() {
        val url = System.getenv("CHANNELS_E2E_URL") ?: return
        val token = System.getenv("CHANNELS_E2E_TOKEN") ?: error("CHANNELS_E2E_TOKEN")
        require(!url.endsWith(":9898")) { "refusing the live broker" }
        val agents = System.getenv("CHANNELS_E2E_AGENTS")!!.split(",").map { it.split(":") }
            .map { (id, name) -> SessionInfo(id = id, name = name, workdir = "/w", agent = "claude", role = "personal_assistant") }
        val shots = System.getenv("SHOTS_DIR")?.let(::File)?.also { it.mkdirs() }
        val http = cioHttpFactory()(null)
        val api = BrokerApi(url, token, http)
        val client = BrokerClient(url, token, http)
        val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        io.launch { client.run() }
        val repo = BrokerChannelsRepository(
            api = { api }, sessions = MutableStateFlow(agents), machine = { "e2e-box" },
            liveFrames = { client.frames }, refreshEveryMs = null,
        )
        fun snap(): ChannelsSnapshot = runBlocking { api.getChannels() }
        fun debug(body: String) = runBlocking {
            http.post("$url/channels/debug/loopback") { header("Authorization", "Bearer $token"); contentType(ContentType.Application.Json); setBody(body) }
        }
        val log = mutableListOf<String>()
        try {
            // Start from an empty broker (an earlier run may have stopped half way).
            runBlocking { api.getChannels().accounts.forEach { api.deleteChannelAccount(it.id) } }
            assertTrue(snap().accounts.isEmpty(), "start from an empty broker")
            runDesktopComposeUiTest(width = 1180, height = 1250) {
                var sub by mutableStateOf<String?>(null)
                setPlatformContent(widthClass = WindowWidthClass.Expanded) {
                    ChannelsSettings(repo, sub, onOpen = { sub = it }, onBack = {})
                }
                fun ComposeUiTest.waitTag(tag: String) = waitUntil("tag $tag", 15_000) { runCatching { onNodeWithTag(tag).assertExists() }.isSuccess }
                fun ComposeUiTest.waitBroker(what: String, ok: (ChannelsSnapshot) -> Boolean) =
                    waitUntil("broker: $what", 15_000) { ok(snap()) }.also { log += "OK $what" }
                fun ComposeUiTest.shot(name: String) {
                    waitForIdle()
                    shots?.let { ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(it, "$name.png")) }
                }

                waitTag("channels_empty"); shot("01-empty")
                onNodeWithTag("channels_empty_connect").performClick(); waitTag("channels_svc_loopback"); shot("02-services")
                onNodeWithTag("channels_svc_loopback").performClick(); waitTag("channels_how_loopback")
                onNodeWithTag("channels_how_loopback").performClick()
                onNodeWithTag("channels_add_continue").performClick(); waitForIdle()
                onNodeWithTag("channels_add_continue").performClick()
                waitTag("channels_connected_as"); shot("03-connected")
                waitBroker("account connected") { s -> s.accounts.singleOrNull()?.status == "connected" }
                val acc = snap().accounts.single().id
                // Two chats appear on the service (the Loopback seam), then the picker lists them.
                debug("""{"account":"$acc","add_chat":{"chat_ref":"g-ev","name":"Ev","kind":"group","people_count":5,"last_activity":null}}""")
                debug("""{"account":"$acc","add_chat":{"chat_ref":"dm-annem","name":"Annem","kind":"direct","people_count":null,"last_activity":null}}""")
                onNodeWithTag("channels_add_continue").performClick()
                waitTag("channels_pick_g-ev"); onNodeWithTag("channels_pick_g-ev").performClick(); waitForIdle(); shot("04-picker")
                onNodeWithTag("channels_add_done").performClick()
                waitBroker("one room, Ev, for the first Agent, starting safe") { s ->
                    s.rooms.singleOrNull()?.let { it.name == "Ev" && it.agent == agents.first().id && it.looks == "mention" && it.may == "ask" } == true
                }
                val room = snap().rooms.single().id
                waitTag("channels_room_$room"); shot("05-list")

                onNodeWithTag("channels_room_$room").performClick(); waitTag("channels_room_page")
                onNodeWithTag("channels_looks_schedule").performScrollTo().performClick()
                waitBroker("looks schedule at 18:00") { s -> s.rooms.single().let { it.looks == "schedule" && it.summary_at == listOf("18:00") } }
                waitTag("channels_time_09:00")
                onNodeWithTag("channels_time_09:00").performScrollTo().performClick()
                waitBroker("summaries 09:00 and 18:00") { s -> s.rooms.single().summary_at == listOf("09:00", "18:00") }
                onNodeWithTag("channels_may_send").performScrollTo().performClick()
                waitBroker("may send") { s -> s.rooms.single().may == "send" }
                onNodeWithTag("channels_agent_${agents.last().id}").performScrollTo().performClick()
                waitBroker("given to the second Agent") { s -> s.rooms.single().agent == agents.last().id }
                onNodeWithTag("channels_who_me").performScrollTo().performClick()
                waitBroker("who: only me") { s -> s.rooms.single().who == "me" }
                shot("06-room")

                sub = ChannelsPlace.Account(acc).sub(); waitTag("channels_account_page")
                onNodeWithTag("channels_name_edit").performScrollTo().performClick()
                onNodeWithTag("channels_name_field").performTextClearance()
                onNodeWithTag("channels_name_field").performTextInput("Test number")
                onNodeWithTag("channels_name_save").performClick()
                waitBroker("renamed") { s -> s.accounts.single().label == "Test number" }
                // A change made elsewhere (another device, the CLI) shows up by itself: the channels_room frame.
                runBlocking { api.addChannelRoom(NewRoom("dm-annem", agents.first().id, "Annem", "direct", account_id = acc)) }
                val annem = snap().rooms.first { it.name == "Annem" }.id
                waitTag("channels_room_$annem"); log += "OK a room made elsewhere appeared by its frame"
                shot("07-account")

                onNodeWithTag("channels_room_$annem").performClick(); waitTag("channels_remove_room")
                onNodeWithTag("channels_remove_room").performScrollTo().performClick()
                onNodeWithTag("channels_remove_confirm").performClick()
                waitBroker("room removed") { s -> s.rooms.none { it.id == annem } }
                waitTag("channels_account_page")
                onNodeWithTag("channels_disconnect").performScrollTo().performClick()
                onNodeWithTag("channels_disconnect_confirm").performClick()
                waitBroker("disconnected, its rooms gone") { s -> s.accounts.isEmpty() && s.rooms.isEmpty() }
                waitTag("channels_empty"); shot("08-empty-again")
            }
        } finally {
            println("E2E:\n" + log.joinToString("\n"))
            io.cancel()
        }
    }
}

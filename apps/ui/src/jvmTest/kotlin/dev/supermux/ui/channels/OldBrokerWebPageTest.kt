package dev.supermux.ui.channels

import com.sun.net.httpserver.HttpServer
import dev.supermux.net.BrokerApi
import dev.supermux.net.ChannelsApiException
import dev.supermux.net.FsException
import dev.supermux.net.NOT_ON_THIS_BROKER
import dev.supermux.net.agentChannels
import dev.supermux.net.channelTemplates
import dev.supermux.state.cioHttpFactory
import java.net.InetSocketAddress
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * #203: an app newer than its broker. A broker from before Channels (v0.18.5 and older) answers every route it doesn't
 * know — /channels, /notifications — with its web page and 200. Opening an Agent then showed the desktop's "Error"
 * dialog with kotlinx's "Unexpected JSON token… <!doctype html>". Every call must read that page as "not on this
 * computer's supermux", and the Agent's Channels refresh must never throw.
 */
class OldBrokerWebPageTest {
    private val page = "<!doctype html>\n<html lang=\"en\"><head><title>supermux</title></head><body></body></html>"
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { ex ->
            ex.requestBody.readAllBytes()
            val bytes = page.toByteArray()
            ex.responseHeaders.add("content-type", "text/html")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        start()
    }
    private val api = BrokerApi("ws://127.0.0.1:${server.address.port}", "t", cioHttpFactory()(null))

    @AfterTest fun stop() = server.stop(0)

    @Test fun agentChannelsReadsThePageAsNoChannels() = runBlocking {
        val e = assertFailsWith<ChannelsApiException> { api.agentChannels() }
        assertEquals(404, e.status)
        assertEquals(NOT_ON_THIS_BROKER, e.message)
        assertEquals(404, assertFailsWith<ChannelsApiException> { api.channelTemplates("a") }.status)
    }

    @Test fun refreshNeverThrowsAndShowsNoRooms() = runBlocking {
        val repo = LiveChannelsAgentRepo { api }
        repo.refresh()
        assertEquals(AgentChannels(), repo.state.value)
    }

    @Test fun jsonCallsReadThePageAsUnavailable() = runBlocking {
        // getJson/decode: a CancellationException (the SKIE contract), never a SerializationException.
        val e = assertFailsWith<CancellationException> { api.getNotificationPrefs() }
        assertTrue(e.message.orEmpty().startsWith(BrokerApi.UNAVAILABLE_PREFIX), e.message)
        assertTrue(e.message.orEmpty().contains(NOT_ON_THIS_BROKER), e.message)
        assertEquals(404, assertFailsWith<FsException> { api.hostFsStat("/tmp") }.status)
    }
}

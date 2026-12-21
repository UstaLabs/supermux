package dev.supermux.state

import dev.supermux.host.HostPersistence
import dev.supermux.host.PairedHost
import dev.supermux.host.PairedHostStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** #200: a host that won't connect says whether it is asleep or no longer knows this device, and a LAN-only one learns its relay. */
class FleetLostHostTest {
    private class Persist(var hosts: MutableList<PairedHost>) : HostPersistence {
        override fun loadAll() = hosts.toList()
        override fun saveAll(hosts: List<PairedHost>) { this.hosts = hosts.toMutableList() }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @AfterTest fun tearDown() = scope.cancel()

    private val relay = "https://h-abc.relay.supermux.dev"
    private val json = headersOf("Content-Type", "application/json")

    private fun http(me: Pair<HttpStatusCode, String>) = HttpClient(MockEngine { req ->
        when (req.url.encodedPath) {
            "/me" -> respond(me.second, me.first, json)
            "/host" -> respond("""{"hostId":"abc","name":"Ahmet's PC"}""", HttpStatusCode.OK, json)
            else -> respond("{}", HttpStatusCode.OK, json)
        }
    })

    private class Fleet(val fleet: FleetStore, val conn: MutableMap<String, (Boolean) -> Unit>)

    private fun fleet(host: PairedHost, me: Pair<HttpStatusCode, String>): Fleet {
        val deps = testDeps(http = http(me))
        val conn = java.util.concurrent.ConcurrentHashMap<String, (Boolean) -> Unit>()
        val f = FleetStore(
            store = PairedHostStore(Persist(mutableListOf(host))) { "gen" },
            scope = scope,
            deps = deps,
            appFactory = { url, token, onConn ->
                conn[url] = onConn
                HostStore(url, token, scope, deps, connectOnInit = false, onConnectionChange = onConn)
            },
        )
        return Fleet(f, conn)
    }

    private fun eventually(what: String, check: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < until) { if (check()) return; Thread.sleep(20) }
        assertTrue(check(), what)
    }

    @Test fun aBrokerThatRefusesTheTokenAsksToPairAgain() {
        val f = fleet(PairedHost(recordId = "r1", displayName = "Host", relayUrl = relay, token = "old"),
            HttpStatusCode.Unauthorized to """{"paired":false}""")
        eventually("the host's connection opened") { f.conn[relay] != null }
        f.conn.getValue(relay)(false)
        eventually("a 401 from the broker means pair again") { f.fleet.hostViews.value.single().needsPairing }
        f.fleet.close()
    }

    @Test fun aComputerThatIsAwayIsJustUnreachable() {
        val f = fleet(PairedHost(recordId = "r1", displayName = "Host", relayUrl = relay, token = "t"),
            HttpStatusCode.BadGateway to "host offline")
        eventually("the host's connection opened") { f.conn[relay] != null }
        f.conn.getValue(relay)(false)
        Thread.sleep(300)
        assertFalse(f.fleet.hostViews.value.single().needsPairing, "a relay with the computer away is not a pairing problem")
        f.fleet.close()
    }

    @Test fun aHostWithNoTokenNeedsPairingAtOnce() {
        val f = fleet(PairedHost(recordId = "r1", displayName = "Host", relayUrl = relay, token = ""),
            HttpStatusCode.OK to """{"paired":true}""")
        eventually("a host nothing can dial says so") { f.fleet.hostViews.value.singleOrNull()?.needsPairing == true }
        f.fleet.close()
    }

    @Test fun aHostPairedOnTheHomeNetworkMovesToItsRelay() {
        val lan = "http://192.168.1.5:9898"
        val f = fleet(PairedHost(recordId = "r1", displayName = "Host", directUrl = lan, token = "t"),
            HttpStatusCode.OK to """{"paired":true,"device":"phone","relayUrl":"$relay"}""")
        eventually("the LAN connection opened") { f.conn[lan] != null }
        f.conn.getValue(lan)(true)
        eventually("the relay was learned") { f.fleet.store.list().single().relayUrl == relay }
        eventually("and is dialed from now on") { f.conn[relay] != null }
        assertEquals(lan, f.fleet.store.list().single().directUrl, "the home address is kept")
        f.fleet.close()
    }
}

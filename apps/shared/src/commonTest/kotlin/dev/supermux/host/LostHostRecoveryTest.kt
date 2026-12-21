package dev.supermux.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** #200: a paired phone that lost a host's token, or paired over a LAN address, must find its way back. */
class LostHostRecoveryTest {
    private var counter = 0
    private fun store(vararg h: PairedHost) = PairedHostStore(FakePersistence(h.toMutableList())) { "gen-${counter++}" }
    private val relay = "https://h-abc.relay.supermux.dev"

    @Test fun aRepairGivesTheTokenlessRecordOnTheSameAddressItsToken() {
        val s = store(PairedHost(recordId = "r1", hostId = "abc", displayName = "Ahmet's PC", relayUrl = relay, token = ""))
        assertTrue(s.adoptLegacyPairing(token = "fresh", baseUrl = "$relay/"))
        assertEquals(listOf("fresh"), s.list().map { it.token })
        assertEquals("Ahmet's PC", s.list()[0].displayName)
    }

    @Test fun anOlderLegacyTokenNeverReplacesAWorkingOne() {
        val s = store(PairedHost(recordId = "r1", displayName = "box", relayUrl = relay, token = "newer"))
        assertFalse(s.adoptLegacyPairing(token = "older", baseUrl = relay))
        assertEquals("newer", s.list()[0].token)
    }

    @Test fun aRepairOnAnotherAddressIsAddedWhenNoHostCanDialAtAll() {
        val s = store(PairedHost(recordId = "r1", displayName = "box", directUrl = "http://192.168.1.5:9898", token = ""))
        assertTrue(s.adoptLegacyPairing(token = "fresh", baseUrl = relay))
        assertEquals(2, s.list().size)
        assertEquals(relay, s.list()[1].relayUrl)
        assertEquals("fresh", s.list()[1].token)
    }

    @Test fun aForgottenHostIsNotBroughtBackWhileAnotherOneWorks() {
        val s = store(PairedHost(recordId = "r1", displayName = "other", relayUrl = "https://h-zzz.relay.supermux.dev", token = "t"))
        assertFalse(s.adoptLegacyPairing(token = "legacy", baseUrl = relay))
        assertEquals(1, s.list().size)
    }

    @Test fun addingAHostAgainOnTheSameRelayUpdatesTheRecordInsteadOfAddingAStaleTwin() {
        val s = store(PairedHost(recordId = "r1", displayName = "Host", relayUrl = relay, token = ""))
        val added = s.addOrUpdate(displayName = "Ahmet's PC", token = "fresh", relayUrl = relay, hostId = "abc")
        assertEquals("r1", added.recordId)
        assertEquals(1, s.list().size)
        assertEquals("fresh", s.list()[0].token)
        assertEquals("abc", s.list()[0].hostId)
        assertEquals("Ahmet's PC", s.list()[0].displayName)
    }

    @Test fun aLanOnlyRecordLearnsTheRelay() {
        val s = store(PairedHost(recordId = "r1", displayName = "box", directUrl = "http://192.168.1.5:9898", token = "t"))
        assertTrue(s.learnRelayUrl("r1", relay))
        assertEquals(relay, s.list()[0].relayUrl)
        assertFalse(s.learnRelayUrl("r1", relay), "already known: nothing to do")
    }

    @Test fun onlyAPrivateLanAddressIsWorthTradingForTheRelay() {
        assertTrue(isPrivateLanUrl("http://192.168.1.5:9898"))
        assertTrue(isPrivateLanUrl("http://10.0.0.7:9898"))
        assertTrue(isPrivateLanUrl("http://172.20.1.1:9898"))
        assertTrue(isPrivateLanUrl("http://my-pc.local:9898"))
        assertFalse(isPrivateLanUrl("http://127.0.0.1:9898"), "this computer's own broker")
        assertFalse(isPrivateLanUrl("http://localhost:9898"))
        assertFalse(isPrivateLanUrl("http://100.101.102.103:9898"), "Tailscale goes everywhere the phone does")
        assertFalse(isPrivateLanUrl("https://box.example.com"))
        assertFalse(isPrivateLanUrl("http://172.32.0.1:9898"))
        assertFalse(isPrivateLanUrl(null))
    }

    @Test fun aHostWithNoTokenNeedsPairing() {
        assertTrue(PairedHost(recordId = "r", displayName = "x", token = "").needsPairing)
        assertFalse(PairedHost(recordId = "r", displayName = "x", token = "", ambientAuth = true).needsPairing)
        assertFalse(PairedHost(recordId = "r", displayName = "x", token = "t").needsPairing)
    }

    @Test fun theHostViewCarriesWhyItCannotConnect() {
        val hosts = listOf(
            PairedHost(recordId = "a", displayName = "a", token = ""),
            PairedHost(recordId = "b", displayName = "b", token = "t"),
            PairedHost(recordId = "c", displayName = "c", token = "t"),
        )
        val views = hostViewsFrom(hosts, mapOf("c" to true), rejected = setOf("b"))
        assertEquals(listOf(true, true, false), views.map { it.needsPairing })
        assertNull(views.firstOrNull { it.online && it.needsPairing })
    }
}

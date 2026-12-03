package dev.supermux.push

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NotificationKeysTest {
    @Test fun the_push_key_wins_then_the_chat() {
        assertEquals("request:r1", NotificationKeys.of("request:r1", "s1"))
        assertEquals("chat:s1", NotificationKeys.of(null, "s1"))
        assertEquals("chat:s1", NotificationKeys.of("", "s1"))
        assertNull(NotificationKeys.of(null, null))
    }

    @Test fun only_chat_keys_name_a_session() {
        assertEquals("s1", NotificationKeys.sessionOf("chat:s1"))
        assertNull(NotificationKeys.sessionOf("request:r1"))
        assertNull(NotificationKeys.sessionOf("chat:"))
        assertNull(NotificationKeys.sessionOf(null))
    }

    @Test fun stale_once_read_up_to_it() {
        val reads = mapOf("s1" to "2026-12-03T10:00:00.000Z")
        assertTrue(NotificationKeys.isStale("chat:s1", "2026-12-03T10:00:00.000Z", reads))
        assertTrue(NotificationKeys.isStale("chat:s1", "2026-12-03T09:59:59.000Z", reads))
        assertFalse(NotificationKeys.isStale("chat:s1", "2026-12-03T10:00:01.000Z", reads))
        assertFalse(NotificationKeys.isStale("chat:s2", "2026-12-03T09:00:00.000Z", reads))
        assertFalse(NotificationKeys.isStale("request:r1", "2026-12-03T09:00:00.000Z", reads))
        assertFalse(NotificationKeys.isStale("chat:s1", null, reads))
    }
}

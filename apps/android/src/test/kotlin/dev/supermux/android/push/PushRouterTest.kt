package dev.supermux.android.push

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure-JVM unit tests for [PushRouter] — the bootstrap-vs-sealed branch + payload parse.
 *
 * Contract (relay `data.d`): a bootstrap is the *plaintext* JSON
 * `{"kind":"bootstrap","routingToken":"..."}` → register with broker; anything else is a
 * sealed blob → decrypt.
 */
class PushRouterTest {

    @Test fun bootstrap_json_routes_to_broker_register() {
        val routed = PushRouter.classify("""{"kind":"bootstrap","routingToken":"rt-123"}""")
        assertTrue(routed is PushRouter.Routed.Bootstrap, "expected Bootstrap, got $routed")
        assertEquals("rt-123", routed.routingToken)
    }

    @Test fun bootstrap_with_extra_fields_still_parses() {
        // Relay/broker may add fields; ignoreUnknownKeys must tolerate them.
        val routed = PushRouter.classify("""{"kind":"bootstrap","routingToken":"x","v":2}""")
        assertEquals("x", (routed as PushRouter.Routed.Bootstrap).routingToken)
    }

    @Test fun sealed_blob_routes_to_decrypt() {
        // A real 4-part sealed blob is dot-joined base64url — not JSON → Sealed.
        val blob =
            "BIuHSzJkvnA75BjS6-oItVYAKeBkhFTgRHUXennzhhEzcWIe-7NeVgxWnASamS1LSpJEevgjZDj5kOH5z7a0OEg" +
                ".TywyZgnf6UjxfZCtDpwKQQ.-GckVXLd8jQSf2h4.7CF8JlOIcibcSri0Z_fUUuhn"
        val routed = PushRouter.classify(blob)
        assertTrue(routed is PushRouter.Routed.Sealed, "expected Sealed, got $routed")
        assertEquals(blob, routed.blob)
    }

    @Test fun non_bootstrap_json_routes_to_decrypt() {
        // JSON that isn't a bootstrap is treated as a (to-be-decrypted) Sealed payload.
        val routed = PushRouter.classify("""{"kind":"other","foo":"bar"}""")
        assertTrue(routed is PushRouter.Routed.Sealed, "non-bootstrap JSON must be Sealed, got $routed")
    }

    @Test fun bootstrap_without_routingToken_is_not_bootstrap() {
        assertNull(PushRouter.parseBootstrap("""{"kind":"bootstrap"}"""))
        val routed = PushRouter.classify("""{"kind":"bootstrap"}""")
        assertTrue(routed is PushRouter.Routed.Sealed, "missing routingToken → Sealed")
    }

    @Test fun bootstrap_with_blank_routingToken_is_not_bootstrap() {
        assertNull(PushRouter.parseBootstrap("""{"kind":"bootstrap","routingToken":""}"""))
    }

    @Test fun parseNotification_extracts_session_sessionId_text() {
        val note = PushRouter.parseNotification(
            """{"session":"travel-assistant","sessionId":"s-9","text":"flights booked","ts":"2026-06-23T04:00:00Z"}""",
        )
        assertEquals("travel-assistant", note?.session)
        assertEquals("s-9", note?.sessionId)
        assertEquals("flights booked", note?.text)
    }

    @Test fun parseNotification_carries_the_applet_that_sent_it() {
        val note = PushRouter.parseNotification("""{"session":"Issues","text":"2 waiting","ts":"t","applet":"issues"}""")
        assertEquals("issues", note?.applet)
        assertNull(PushRouter.parseNotification("""{"session":"chat","text":"hi","ts":"t"}""")?.applet)
    }

    @Test fun parseNotification_allows_missing_sessionId() {
        val note = PushRouter.parseNotification("""{"session":"chat","text":"hi","ts":"t"}""")
        assertEquals("chat", note?.session)
        assertNull(note?.sessionId)
        assertEquals("hi", note?.text)
    }

    @Test fun parseNotification_falls_back_to_media_label_when_no_text() {
        val note = PushRouter.parseNotification("""{"session":"chat","kind":"photo","ts":"t"}""")
        assertEquals("Sent a photo", note?.text)
    }

    @Test fun parseNotification_returns_null_without_session() {
        assertNull(PushRouter.parseNotification("""{"text":"orphan"}"""))
        assertNull(PushRouter.parseNotification("not json at all"))
    }

    @Test fun matches_real_broker_payload_shape() {
        // The exact plaintext the broker's sealForDevice fixture decrypts to (jvmTest source of truth).
        val plaintext =
            """{"session":"travel-assistant","text":"Agent finished: flights booked","ts":"2026-06-23T04:00:00Z"}"""
        val note = PushRouter.parseNotification(plaintext)
        assertEquals("travel-assistant", note?.session)
        assertEquals("Agent finished: flights booked", note?.text)
        assertNull(note?.sessionId)
    }

    // #143: a permission prompt's push carries its request, so the notification can offer Allow / Deny.
    @Test fun a_permission_prompt_parses_its_allow_and_reject_answers() {
        val note = PushRouter.parseNotification(
            """{"session":"Applets","sessionId":"s1","hostId":"h1","text":"Bash (Dangerous rm) rm -f ${'$'}S/*","ts":"t",
               "request":{"requestId":"r1","kind":"permission","options":[
                 {"id":"allow_once","label":"Allow once"},{"id":"allow_always","label":"Always"},{"id":"reject_once","label":"Reject"}]}}""",
        )!!
        assertEquals("h1", note.hostId)
        val prompt = note.prompt!!
        assertEquals("r1", prompt.requestId)
        assertEquals("allow_once", prompt.allow!!.id)
        assertEquals("Allow once", prompt.allow!!.label)
        assertEquals("reject_once", prompt.reject!!.id)
    }

    @Test fun a_reply_has_no_prompt_and_a_question_gets_no_answers() {
        assertNull(PushRouter.parseNotification("""{"session":"a","sessionId":"s1","text":"hi","ts":"t"}""")!!.prompt)
        val question = PushRouter.parseNotification(
            """{"session":"a","sessionId":"s1","text":"q","ts":"t","request":{"requestId":"r2","kind":"question","options":[{"id":"o1","label":"Blue"}]}}""",
        )!!
        assertNull(question.prompt)
    }

    @Test
    fun parseNotification_readsTheRouteATapOpens() {
        val n = PushRouter.parseNotification(
            "{\"session\":\"Channels\",\"text\":\"Ahmet wants to talk on WhatsApp · Spare\",\"ts\":\"x\",\"open\":\"/settings/channels/request:q_1\"}",
        )
        assertEquals("/settings/channels/request:q_1", n?.open)
        assertNull(n?.sessionId)
    }

    // #190
    @Test fun a_clear_push_is_its_keys_and_never_a_notification() {
        val p = """{"clear":["chat:s1","request:r1"],"hostId":"h","ts":"2026-12-03T00:00:00Z"}"""
        assertEquals(listOf("chat:s1", "request:r1"), PushRouter.parseClear(p))
        assertNull(PushRouter.parseNotification(p))
        assertNull(PushRouter.parseWidgetRefresh(p))
        assertNull(PushRouter.parseClear("""{"session":"a","clear":["chat:s1"],"ts":"x"}"""))
        assertNull(PushRouter.parseClear("""{"widget":"todo","ts":"x"}"""))
    }

    @Test fun a_notification_carries_its_key_moment_and_the_clears() {
        val n = PushRouter.parseNotification(
            """{"session":"a","sessionId":"s2","text":"hi","ts":"2026-12-03T10:00:00.000Z","key":"chat:s2","clear":["chat:s1"]}""",
        )
        assertEquals("chat:s2", n?.key)
        assertEquals("2026-12-03T10:00:00.000Z", n?.at)
        assertEquals(listOf("chat:s1"), n?.clear)
        // An older broker sends no key: the chat's.
        assertEquals("chat:s3", PushRouter.parseNotification("""{"session":"a","sessionId":"s3","ts":"x"}""")?.key)
    }

    @Test
    fun parseNotification_readsAnAppletsButtons() {
        val n = PushRouter.parseNotification(
            "{\"session\":\"Issues\",\"text\":\"#164 waits\",\"ts\":\"x\",\"applet\":\"issues\",\"open\":\"/a/issues/#card/164\"," +
                "\"hostId\":\"h1\",\"actions\":[{\"action\":\"tested\",\"title\":\"Tested\",\"args\":{\"id\":164}},{\"action\":\"drop\",\"title\":\"Drop\",\"confirm\":true}]}",
        )!!
        assertEquals(
            listOf(
                PushRouter.AppletAction("tested", "Tested", "{\"id\":164}", false),
                PushRouter.AppletAction("drop", "Drop", null, true),
            ),
            n.actions,
        )
        assertEquals("/a/issues/#card/164", n.open)
    }
}

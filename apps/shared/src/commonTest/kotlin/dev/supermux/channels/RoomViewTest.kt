package dev.supermux.channels

import dev.supermux.chat.epochMillisToIso
import dev.supermux.chat.parseChatTs
import dev.supermux.proto.ChannelCaps
import dev.supermux.proto.ChannelDraft
import dev.supermux.proto.ChannelWindowCap
import dev.supermux.proto.MessageState
import dev.supermux.proto.RoomDeleted
import dev.supermux.proto.RoomMention
import dev.supermux.proto.RoomMessage
import dev.supermux.proto.RoomSender
import dev.supermux.proto.RoomWakes
import dev.supermux.proto.WakeVia
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RoomViewTest {
    // 2026-12-02T10:00:00Z
    private val now = 1_796_205_600_000L
    private fun ago(min: Long) = epochMillisToIso(now - min * 60_000L)
    private fun actor(kind: String) = JsonObject(mapOf("kind" to JsonPrimitive(kind)))
    private fun msg(
        id: String = "m",
        state: MessageState = MessageState.Context,
        owner: Boolean = false,
        agent: Boolean = false,
        atMinAgo: Long = 1,
        via: WakeVia? = null,
        event: String? = null,
    ) = RoomMessage(
        id = id, room_id = "r", at = ago(atMinAgo), state = state.wire,
        from = RoomSender(name = "x", me = owner || agent, owner = owner, agent = agent),
        wakes = via?.let { RoomWakes(it.wire) }, event_id = event,
    )

    private val whatsapp = ChannelCaps(ChannelWindowCap(true, 900), ChannelWindowCap(true, 2 * 86_400), react = true, reply = true)
    private val telegram = ChannelCaps(ChannelWindowCap(true, null), ChannelWindowCap(true, 48 * 3600), react = true, reply = true)
    private val business = ChannelCaps(react = true, reply = true, reply_window_sec = 86_400)
    private val email = ChannelCaps(reply = true)

    @Test fun skins_followTheService() {
        assertEquals(RoomSkin.WhatsApp, roomSkin("whatsapp"))
        assertEquals(RoomSkin.WhatsApp, roomSkin("whatsapp_business"))
        assertEquals(RoomSkin.Telegram, roomSkin("telegram"))
        assertEquals(RoomSkin.Slack, roomSkin("slack"))
        assertEquals(RoomSkin.Email, roomSkin("email"))
    }

    @Test fun whatsapp_editsOnlyInsideItsWindow() {
        assertEquals(EditOffer.Offered, editOffer(msg(owner = true, state = MessageState.Sent, atMinAgo = 3), whatsapp, now))
        assertEquals(EditOffer.WindowClosed, editOffer(msg(owner = true, state = MessageState.Sent, atMinAgo = 20), whatsapp, now))
    }

    @Test fun business_andEmail_neverEditOrDelete() {
        val m = msg(owner = true, state = MessageState.Sent)
        assertEquals(EditOffer.NotOnService, editOffer(m, business, now))
        assertEquals(EditOffer.NotOnService, editOffer(m, email, now))
        assertFalse(canDelete(m, email, now))
        assertFalse(canReact(m, email))
    }

    @Test fun noCaps_offersNothing() {
        assertEquals(EditOffer.NotOnService, editOffer(msg(owner = true, state = MessageState.Sent), null, now))
        assertFalse(canDelete(msg(owner = true, state = MessageState.Sent), null, now))
    }

    @Test fun someoneElsesMessage_andDrafts_areNotYours() {
        assertEquals(EditOffer.NotYours, editOffer(msg(), telegram, now))
        assertEquals(EditOffer.NotYours, editOffer(msg(agent = true, state = MessageState.Draft), telegram, now))
        assertFalse(canDelete(msg(agent = true, state = MessageState.Dropped), telegram, now))
        assertFalse(canReply(msg(agent = true, state = MessageState.Draft), telegram))
    }

    @Test fun telegram_deletesWithin48Hours() {
        assertTrue(canDelete(msg(owner = true, state = MessageState.Sent, atMinAgo = 60), telegram, now))
        assertFalse(canDelete(msg(owner = true, state = MessageState.Sent, atMinAgo = 49 * 60), telegram, now))
        // The Agent's own message is the Agent's to edit or delete (through the CLI), not the composer's.
        assertFalse(canDelete(msg(agent = true, state = MessageState.Sent, atMinAgo = 1), telegram, now))
        assertEquals(EditOffer.NotYours, editOffer(msg(agent = true, state = MessageState.Sent), telegram, now))
    }

    @Test fun agentsPart_hidesChatterButKeepsWhatItTouched() {
        assertFalse(inAgentsPart(msg(state = MessageState.Context)))
        assertFalse(inAgentsPart(msg(state = MessageState.NotMentioned)))
        assertFalse(inAgentsPart(msg(state = MessageState.QueuedForSummary)))
        assertTrue(inAgentsPart(msg(state = MessageState.NotAllowed, event = "t6"))) // it told the owner
        assertTrue(inAgentsPart(msg(state = MessageState.Woke)))
        assertTrue(inAgentsPart(msg(state = MessageState.InSummary)))
        assertTrue(inAgentsPart(msg(agent = true, state = MessageState.Draft)))
        assertFalse(inAgentsPart(msg().copy(state = "something_new")))
    }

    @Test fun annotation_ownerLinesDifferFromOthers() {
        assertEquals(Annotation.OwnerContext, annotationOf(msg(owner = true, state = MessageState.Sent)))
        assertEquals(Annotation.OwnerWoke(WakeVia.Word), annotationOf(msg(owner = true, state = MessageState.Woke, via = WakeVia.Word)))
        assertEquals(Annotation.Woke(WakeVia.Reply), annotationOf(msg(state = MessageState.Woke, via = WakeVia.Reply)))
        assertEquals(Annotation.Sent(approved = false), annotationOf(msg(agent = true, state = MessageState.Sent).copy(sent_by = actor("session"))))
        assertEquals(Annotation.Sent(approved = true), annotationOf(msg(agent = true, state = MessageState.Sent).copy(sent_by = actor("owner"))))
        // The broker records the Agent as an approved draft's sender; that it was a draft says the owner sent it.
        assertEquals(Annotation.Sent(approved = true), annotationOf(msg(agent = true, state = MessageState.Sent).copy(sent_by = actor("session"), draft_id = "d_1")))
        val del = msg(agent = true, state = MessageState.Sent).copy(deleted = RoomDeleted(by = actor("session")))
        assertEquals(Annotation.Deleted(byAgent = true), annotationOf(del))
        val mentionsOwner = msg(state = MessageState.Context).copy(mentions = listOf(RoomMention("Ahmet", owner = true)))
        assertIs<Annotation.MentionsOwner>(annotationOf(mentionsOwner))
        assertNull(annotationOf(msg().copy(state = "something_new")))
    }

    @Test fun waitingDrafts_oldestFirst() {
        val a = ChannelDraft("a", "r", created_at = ago(5))
        val b = ChannelDraft("b", "r", created_at = ago(9))
        val c = ChannelDraft("c", "r", created_at = ago(1), state = "sent")
        assertEquals(listOf("b", "a"), waitingDrafts(listOf(a, b, c)).map { it.id })
    }

    @Test fun mentions_highlightHandlesAndTheLeadingTriggerWord() {
        assertEquals(listOf(MentionSpan(0, 5, false)), mentionSpans("@Miso add milk", null))
        assertEquals(MentionSpan(0, 5, true), mentionSpans("miso, what's the weather?", "Miso,").first())
        assertTrue(mentionSpans("ask Miso, later", "Miso,").isEmpty()) // only at the start
        assertEquals(listOf(MentionSpan(4, 20, false)), mentionSpans("hey @acme_helper_bot why", null))
    }

    @Test fun rows_dayDividersAndJoinMarker() {
        val ms = listOf(msg(id = "1", atMinAgo = 60 * 30), msg(id = "2", atMinAgo = 60 * 29), msg(id = "3", atMinAgo = 10))
        val rows = roomRows(ms, floor = ago(60 * 48), reachedFloor = true, agentsPart = false) { iso -> parseChatTs(iso)?.let { it / 86_400_000L } }
        assertIs<RoomRow.Joined>(rows[0])
        assertEquals(2, rows.count { it is RoomRow.Day })
        assertEquals(3, rows.count { it is RoomRow.Message })
        val part = roomRows(ms, floor = null, reachedFloor = false, agentsPart = true) { 0L }
        assertTrue(part.isEmpty()) // all three are context
    }

    @Test fun merge_replacesById_andInsertsInTimeOrder() {
        val a = msg(id = "a", atMinAgo = 10)
        val c = msg(id = "c", atMinAgo = 1)
        val b = msg(id = "b", atMinAgo = 5)
        assertEquals(listOf("a", "b", "c"), mergeMessage(listOf(a, c), b).map { it.id })
        val edited = a.copy(text = "new")
        assertEquals("new", mergeMessage(listOf(a, c), edited).first().text)
    }

    @Test fun withDrafts_drawsAWaitingDraftInPlace_once() {
        val a = msg(id = "a", atMinAgo = 10)
        val b = msg(id = "b", atMinAgo = 2)
        val d = ChannelDraft("d_1", "r", text = "Added milk", created_at = ago(5))
        val rows = withDrafts(listOf(a, b), listOf(d), "Miso")
        assertEquals(listOf("a", "d_1", "b"), rows.map { it.id })
        assertTrue(rows[1].from.agent && rows[1].stateOf == MessageState.Draft)
        // Already a message (the fake, or a broker that folds drafts in): not twice.
        val folded = listOf(a, msg(id = "m_d", agent = true, state = MessageState.Draft).copy(draft_id = "d_1"))
        assertEquals(2, withDrafts(folded, listOf(d), "Miso").size)
    }
}

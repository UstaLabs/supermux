package dev.supermux.channels

import dev.supermux.proto.ChannelActorDto
import dev.supermux.proto.RoomDeleteDto
import dev.supermux.proto.RoomMessageDto
import dev.supermux.proto.RoomMsgState
import dev.supermux.proto.SentHow
import dev.supermux.proto.WakeVia
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RoomViewTest {
    // 2026-12-02T10:00:00Z
    private val now = 1_796_205_600_000L
    private fun ago(min: Long) = dev.supermux.chat.epochMillisToIso(now - min * 60_000L)
    private fun msg(
        id: String = "m",
        state: RoomMsgState = RoomMsgState.Context,
        mine: Boolean = false,
        byAgent: Boolean = false,
        atMinAgo: Long = 1,
        via: WakeVia? = null,
        turnId: String? = null,
    ) = RoomMessageDto(id = id, roomId = "r", at = ago(atMinAgo), mine = mine, byAgent = byAgent, state = state, via = via, turnId = turnId)

    @Test fun skins_followTheService() {
        assertEquals(RoomSkin.WhatsApp, roomSkin("whatsapp"))
        assertEquals(RoomSkin.Telegram, roomSkin("telegram"))
        assertEquals(RoomSkin.Slack, roomSkin("slack"))
        assertEquals(RoomSkin.Slack, roomSkin("discord"))
        assertEquals(RoomSkin.Email, roomSkin("email"))
    }

    @Test fun whatsapp_editsOnlyInsideFifteenMinutes() {
        val caps = capsFor("whatsapp", "linked")
        assertEquals(EditOffer.Offered, editOffer(msg(mine = true, state = RoomMsgState.Sent, atMinAgo = 3), caps, now))
        assertEquals(EditOffer.WindowClosed, editOffer(msg(mine = true, state = RoomMsgState.Sent, atMinAgo = 20), caps, now))
    }

    @Test fun business_andEmail_neverEdit() {
        val m = msg(byAgent = true, state = RoomMsgState.Sent)
        assertEquals(EditOffer.NotOnService, editOffer(m, capsFor("whatsapp", "business"), now))
        assertEquals(EditOffer.NotOnService, editOffer(m, capsFor("email", "gmail"), now))
        assertFalse(canDelete(m, capsFor("email", "imap"), now))
    }

    @Test fun someoneElsesMessage_andDrafts_areNotYours() {
        val caps = capsFor("telegram", "bot")
        assertEquals(EditOffer.NotYours, editOffer(msg(), caps, now))
        assertEquals(EditOffer.NotYours, editOffer(msg(byAgent = true, state = RoomMsgState.Draft), caps, now))
        assertFalse(canDelete(msg(byAgent = true, state = RoomMsgState.Dropped), caps, now))
    }

    @Test fun telegram_deletesWithin48Hours() {
        val caps = capsFor("telegram", "bot")
        assertTrue(canDelete(msg(byAgent = true, state = RoomMsgState.Sent, atMinAgo = 60), caps, now))
        assertFalse(canDelete(msg(byAgent = true, state = RoomMsgState.Sent, atMinAgo = 49 * 60), caps, now))
    }

    @Test fun agentsPart_hidesChatterButKeepsWhatItTouched() {
        assertFalse(inAgentsPart(msg(state = RoomMsgState.Context)))
        assertFalse(inAgentsPart(msg(state = RoomMsgState.Skipped)))
        assertFalse(inAgentsPart(msg(state = RoomMsgState.Queued)))
        assertTrue(inAgentsPart(msg(state = RoomMsgState.Skipped, turnId = "t6"))) // it told the owner
        assertTrue(inAgentsPart(msg(state = RoomMsgState.Woke)))
        assertTrue(inAgentsPart(msg(state = RoomMsgState.Summarized)))
        assertTrue(inAgentsPart(msg(byAgent = true, state = RoomMsgState.Draft)))
    }

    @Test fun annotation_ownerLinesDifferFromOthers() {
        assertEquals(Annotation.OwnerContext, annotationOf(msg(mine = true)))
        assertEquals(Annotation.OwnerWoke(WakeVia.Word), annotationOf(msg(mine = true, state = RoomMsgState.Woke, via = WakeVia.Word)))
        assertEquals(Annotation.Woke(WakeVia.Reply), annotationOf(msg(state = RoomMsgState.Woke, via = WakeVia.Reply)))
        assertEquals(Annotation.Sent(SentHow.OnItsOwn), annotationOf(msg(byAgent = true, state = RoomMsgState.Sent).copy(how = SentHow.OnItsOwn)))
        val del = msg(byAgent = true, state = RoomMsgState.Sent).copy(deleted = RoomDeleteDto(ChannelActorDto("agent", "miso")))
        assertEquals(Annotation.Deleted(byAgent = true), annotationOf(del))
        assertIs<Annotation.MentionsOwner>(annotationOf(msg(state = RoomMsgState.MentionsOwner)))
    }

    @Test fun waitingDrafts_oldestFirst() {
        val a = msg(id = "a", byAgent = true, state = RoomMsgState.Draft, atMinAgo = 5)
        val b = msg(id = "b", byAgent = true, state = RoomMsgState.Draft, atMinAgo = 9)
        val c = msg(id = "c", byAgent = true, state = RoomMsgState.Sent, atMinAgo = 1)
        assertEquals(listOf("b", "a"), waitingDrafts(listOf(a, b, c)).map { it.id })
    }

    @Test fun mentions_highlightHandlesAndTheLeadingTriggerWord() {
        val s = mentionSpans("@Miso add milk", null)
        assertEquals(listOf(MentionSpan(0, 5, false)), s)
        val w = mentionSpans("miso, what's the weather?", "Miso,")
        assertEquals(MentionSpan(0, 5, true), w.first())
        assertTrue(mentionSpans("ask Miso, later", "Miso,").isEmpty()) // only at the start
        assertEquals(listOf(MentionSpan(4, 20, false)), mentionSpans("hey @acme_helper_bot why", null))
    }

    @Test fun rows_dayDividersAndJoinMarker() {
        val ms = listOf(msg(id = "1", atMinAgo = 60 * 30), msg(id = "2", atMinAgo = 60 * 29), msg(id = "3", atMinAgo = 10))
        val rows = roomRows(ms, joinedAt = ago(60 * 48), reachedJoin = true, agentsPart = false) { iso ->
            dev.supermux.chat.parseChatTs(iso)?.let { it / 86_400_000L }
        }
        assertIs<RoomRow.Joined>(rows[0])
        assertEquals(2, rows.count { it is RoomRow.Day })
        assertEquals(3, rows.count { it is RoomRow.Message })
    }
}

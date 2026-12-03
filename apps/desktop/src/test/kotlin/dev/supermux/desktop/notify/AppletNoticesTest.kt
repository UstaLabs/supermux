package dev.supermux.desktop.notify

import dev.supermux.proto.AppletNoticeAction
import dev.supermux.proto.ServerFrame
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppletNoticesTest {
    private val tested = AppletNoticeAction("tested", "Tested", buildJsonObject { put("id", JsonPrimitive(164)) })
    private val drop = AppletNoticeAction("drop", "Drop", confirm = true)
    private val notice = ServerFrame.AppletNotice("issues", "Issues", "#164 waits", "/a/issues/#card/164", listOf(tested, drop))

    @Test
    fun aClickOpensTheAppletAtItsPlace() {
        assertEquals(NoticeTap.Open("r1", "issues", "Issues", "#card/164"), noticeTap("r1", notice, null))
    }

    @Test
    fun aButtonRunsItsActionAndAConfirmOneOpensTheApplet() {
        assertEquals(NoticeTap.Run("r1", "issues", "Issues", tested, "#card/164"), noticeTap("r1", notice, 0))
        assertEquals(NoticeTap.Open("r1", "issues", "Issues", "#card/164"), noticeTap("r1", notice, 1))
    }

    @Test
    fun aNoticeThatNamesAnotherAppletHasNoButtonsAndOpensTheMainWindow() {
        val odd = notice.copy(open = "/a/mail/")
        assertEquals(emptyList(), noticeButtons(odd))
        assertEquals(NoticeTap.Main, noticeTap("r1", odd, 0))
    }

    @Test
    fun aBalloonClickIsTakenOnceAndOnlyWhileFresh() {
        var clicks = 0
        BalloonClicks.set { clicks++ }
        assertTrue(BalloonClicks.take())
        assertFalse(BalloonClicks.take())
        BalloonClicks.set { clicks++ }
        assertFalse(BalloonClicks.take(now = System.currentTimeMillis() + 120_000))
        BalloonClicks.set { clicks++ }
        BalloonClicks.clear()
        assertFalse(BalloonClicks.take())
        assertEquals(1, clicks)
    }
}

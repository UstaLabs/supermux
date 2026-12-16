package dev.supermux.ui.chat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** #191: a session's `supermux browser …` calls read as Browser rows, in words. */
class BrowserToolRowsTest {
    @Test
    fun onlyBrowserCommandsAreBrowserRows() {
        assertNull(browserPhrases("ls -la", null))
        assertNull(browserPhrases("supermux session ls", null))
    }

    @Test
    fun anActionNamesTheElementFromWhatTheCliPrinted() {
        val (settled, running) = browserPhrases("cd /w && supermux browser click e12", "clicked button \"Add to cart\" (e12) · page changed: https://bazaar.example/cart")!!
        assertEquals("Clicked button \"Add to cart\"", settled)
        assertEquals("Clicking e12", browserPhrases("supermux browser click e12", null)!!.second)
        assertEquals("Clicking button \"Add to cart\"", running)
        assertEquals("Typed into searchbox \"Search\"", browserPhrases("supermux browser type e2 \"1000 piece\" --submit", "typed \"1000 piece\" into searchbox \"Search\" (e2) and pressed Enter")!!.first)
    }

    @Test
    fun theOtherVerbsSayWhatHappened() {
        assertEquals("Opened bazaar.example in a new tab", browserPhrases("supermux browser open https://bazaar.example/cart", null)!!.first)
        assertEquals("Read the page", browserPhrases("supermux browser read --scope e20", "tab …")!!.first)
        assertEquals("Asked you: “Pay ₺389?”", browserPhrases("supermux browser ask 'Pay ₺389?' --choice Pay", "Pay")!!.first)
        assertEquals("Waited for results", browserPhrases("supermux browser wait --text results", "done after 0.6 s")!!.first)
    }

    @Test
    fun wordsSplitLikeAShell() {
        assertEquals(listOf("type", "e2", "a b", "it's"), shellWords("type e2 \"a b\" it\\'s"))
        assertEquals(listOf("ask", ""), shellWords("ask ''"))
    }
}

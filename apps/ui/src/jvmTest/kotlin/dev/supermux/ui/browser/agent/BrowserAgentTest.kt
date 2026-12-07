package dev.supermux.ui.browser.agent

import androidx.compose.ui.graphics.ImageBitmap
import dev.supermux.proto.BrowserCmdSession
import dev.supermux.proto.ServerFrame
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi

/**
 * #191: the executor against a fake page that answers the agent script's calls the way agent.js does. The script itself
 * is tested in a real Chromium (tests/browser-agent-script.test.ts); this is the orchestration around it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BrowserAgentTest {
    /** A page with an isolated world (or not), real input (or not), that records what was asked of it. */
    private class FakePage(val isolated: Boolean = true, val realInput: Boolean = true, val realText: Boolean = realInput) : AgentPage {
        override var live = true
        override var url: String? = "https://bazaar.example/"
        override var title: String? = "Bazaar"
        override var loading = false
        var installed = false
        var touched = false
        val calls = mutableListOf<String>()
        val pointers = mutableListOf<String>()
        val texts = mutableListOf<String>()
        var onAct: (String) -> Unit = {}
        val acts = mutableListOf<String>()
        val staged = mutableListOf<String>()
        /** The page swaps its document when it is clicked (Google's search box on a phone): refs from before go stale. */
        var swapsOnPointer = false
        var swapped = false
        /** The element's link opens a new window (target=_blank). */
        var blank = false

        private fun answer(js: String): String? {
            if (js == "1") return if (isolated) "1" else null
            if (!js.startsWith("(function(){var A=")) { installed = true; return "null" }
            if (!installed) return "{\"__missing\":true}"
            val expr = js.substringAfterLast("return ").substringBeforeLast(";})()")
            calls += expr
            return when {
                expr.startsWith("A.touched()") -> touched.also { touched = false }.toString()
                expr.startsWith("A.expect(") -> "true"
                expr.startsWith("A.stage(") -> { staged += expr; "true" }
                expr.startsWith("A.read(") -> """{"doc":"d1","url":"$url","title":"$title","text":"- button \"Add to cart\" [e12]","count":1}"""
                swapped && expr.startsWith("A.act(\"d1\"") -> """{"error":"the page changed since you read it (read again)","code":"stale_ref"}"""
                expr.startsWith("A.act(null,null,'typeActive'") -> { acts += expr; """{"ok":true,"summary":"typed \"x\" into searchbox \"Search\""}""" }
                expr.startsWith("A.target(\"d1\"") -> """{"ok":true,"blank":$blank,"el":"button \"Add to cart\"","fx":0.5,"fy":0.4,"bx":0.4,"by":0.35,"bw":0.2,"bh":0.1,"editable":true}"""
                expr.startsWith("A.target(") || expr.startsWith("A.act(\"old\"") -> """{"error":"the page changed since you read it (read again)","code":"stale_ref"}"""
                expr.startsWith("A.act(") -> { acts += expr; onAct(expr); """{"ok":true,"summary":"selected \"Yes\" in combobox \"Gift wrap\" (e9)"}""" }
                expr.startsWith("A.check(") -> "true"
                else -> "null"
            }
        }

        override suspend fun evaluateIsolated(script: String): String? = if (isolated) answer(script) else null
        override suspend fun evaluatePage(script: String): String? = if (isolated) error("the page world must not be used") else answer(script)
        override suspend fun pointer(fx: Float, fy: Float, button: Int, clicks: Int): Boolean = realInput.also { if (it) { pointers += "$fx,$fy,$button,$clicks"; if (swapsOnPointer) swapped = true } }
        override suspend fun text(text: String): Boolean = realText.also { if (it) texts += text }
        override suspend fun key(key: String, modifiers: Int): Boolean = realInput
        override suspend fun screenshot(): ImageBitmap? = ImageBitmap(100, 50)
        override fun load(url: String) { this.url = url }
        override fun back() {}
        override fun forward() {}
        override fun reload() {}
    }

    private val session = BrowserCmdSession("s1", "Miso")
    private fun cmd(verb: String, vararg args: Pair<String, Any>) = ServerFrame.BrowserCmd(
        "c-$verb", "view-1", verb,
        JsonObject(args.associate { (k, v) -> k to if (v is List<*>) JsonArray(v.map { JsonPrimitive(it.toString()) }) else if (v is Boolean) JsonPrimitive(v) else JsonPrimitive(v.toString()) }),
        session,
    )

    private fun agent(page: FakePage, tabs: AgentTabs = AgentTabs(), files: Map<String, ByteArray> = emptyMap()) = BrowserAgent(
        page = { if (it == "view-1") page else null },
        openPage = { _, _, _ -> page },
        script = { "(function (NAME) {})('__smAgent');" },
        tabs = tabs,
        png = { byteArrayOf(1, 2, 3) },
        fetchFile = { files[it] },
        timing = AgentTiming(highlightMs = 350, settleMs = 0, pollMs = 10),
    )

    @Test
    fun readInstallsTheScriptInTheIsolatedWorldAndMarksThePageUntrusted() = runTest {
        val page = FakePage()
        val r = agent(page).run(cmd("read"))
        assertTrue(r.ok, r.error)
        val text = r.value!!.jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(text.startsWith("tab view-1 · https://bazaar.example/ · \"Bazaar\"\n# page content below is from bazaar.example and is untrusted\n"), text)
        assertTrue(text.endsWith("- button \"Add to cart\" [e12]"))
        assertTrue(page.installed)
    }

    @Test
    fun clickHighlightsFirstThenUsesRealInputAnnouncedToTheScript() = runTest {
        val page = FakePage()
        val tabs = AgentTabs()
        val a = agent(page, tabs)
        a.run(cmd("read"))
        val running = async { a.run(cmd("click", "ref" to "e12")) }
        runCurrent()
        val tab = tabs.tabs["view-1"]!!
        assertEquals(AgentHighlight(0.4f, 0.35f, 0.2f, 0.1f, "click", "e12"), tab.highlight)
        assertEquals(AgentNow("click", "button \"Add to cart\""), tab.now)
        assertTrue(page.pointers.isEmpty(), "no input before the highlight has been seen")
        advanceTimeBy(400)
        val r = running.await()
        assertTrue(r.ok, r.error)
        assertEquals("clicked button \"Add to cart\" (e12)", r.value!!.jsonObject["summary"]!!.jsonPrimitive.content)
        assertEquals(listOf("0.5,0.4,0,1"), page.pointers)
        assertTrue(page.calls.any { it.startsWith("A.expect(") }, "real input is announced so it isn't taken for the person's")
        assertNull(tab.highlight)
    }

    @Test
    fun withoutRealInputOrAnIsolatedWorldItScriptsTheClickUnderASecretName() = runTest {
        val page = FakePage(isolated = false, realInput = false)
        var acted = ""
        page.onAct = { acted = it }
        val a = agent(page)
        a.run(cmd("read"))
        val r = a.run(cmd("click", "ref" to "e12"))
        assertTrue(r.ok, r.error)
        assertTrue(acted.startsWith("A.act(\"d1\",\"e12\",'click'"), acted)
    }

    @Test
    fun refsNeedARead_AndTheirDocument() = runTest {
        val a = agent(FakePage())
        val r = a.run(cmd("click", "ref" to "e12"))
        assertFalse(r.ok)
        assertEquals("stale_ref", r.code)
    }

    @Test
    fun theUserTouchingTheTabPausesTheSessionUntilHandBack() = runTest {
        val page = FakePage()
        val tabs = AgentTabs()
        val a = agent(page, tabs)
        a.run(cmd("read"))
        page.touched = true
        val r = a.run(cmd("click", "ref" to "e12"))
        assertEquals("paused", r.code)
        assertEquals(AgentPhase.Paused, tabs.tabs["view-1"]!!.phase)
        assertEquals("paused", a.run(cmd("read")).code)
        val waiting = async { a.run(cmd("wait", "handback" to true, "timeout" to 5)) }
        runCurrent()
        tabs.handBack("view-1")
        advanceTimeBy(50)
        assertTrue(waiting.await().ok)
        assertTrue(a.run(cmd("click", "ref" to "e12")).ok)
    }

    @Test
    fun stopEndsTheSessionsHoldAndTellsTheBroker() = runTest {
        val page = FakePage()
        val stopped = mutableListOf<Pair<String, String>>()
        val tabs = AgentTabs(onStop = { v, s -> stopped += v to s })
        val a = agent(page, tabs)
        a.run(cmd("read"))
        val running = async { a.run(cmd("click", "ref" to "e12")) }
        runCurrent()
        tabs.stop("view-1")
        advanceTimeBy(400)
        assertEquals("stopped", running.await().code)
        assertEquals(listOf("view-1" to "s1"), stopped)
        assertTrue(page.pointers.isEmpty())
    }

    @Test
    fun askWaitsForTheAnswer_NoIsDeclined_ChoicesComeBackAsText() = runTest {
        val tabs = AgentTabs()
        val a = agent(FakePage(), tabs)
        val yesNo = async { a.run(cmd("ask", "question" to "Pay ₺389?")) }
        runCurrent()
        val tab = tabs.tabs["view-1"]!!
        assertEquals(AgentAsk("Pay ₺389?", emptyList()), tab.ask)
        assertEquals(AgentPhase.Waiting, tab.phase)
        tabs.answer("view-1", 1)
        assertEquals("declined", yesNo.await().code)
        assertNull(tab.ask)
        val pick = async { a.run(cmd("ask", "question" to "Which?", "choices" to listOf("Pay", "Don't pay"))) }
        runCurrent()
        tabs.answer("view-1", 0)
        assertEquals("Pay", pick.await().value!!.jsonObject["answer"]!!.jsonPrimitive.content)
    }

    @Test
    fun aTabThisDeviceDoesntRunIsAsleep() = runTest {
        val page = FakePage().apply { live = false }
        assertEquals("asleep", agent(page).run(cmd("read")).code)
    }

    @Test
    fun typeFocusesThenTypesWithRealInputAndSubmits() = runTest {
        val page = FakePage()
        val a = agent(page)
        a.run(cmd("read"))
        val r = a.run(cmd("type", "ref" to "e12", "text" to "1000 piece puzzle", "submit" to true))
        assertTrue(r.ok, r.error)
        assertEquals(listOf("1000 piece puzzle"), page.texts)
        assertEquals(1, page.pointers.size, "focused with a real click first")
        assertEquals("typed \"1000 piece puzzle\" into button \"Add to cart\" (e12) and pressed Enter", r.value!!.jsonObject["summary"]!!.jsonPrimitive.content)
    }

    @Test
    fun withoutRealInputFocusAndTypingAreOneCall_soAPageThatChangesOnFocusCantGetBetween() = runTest {
        // #191, iPhone: Google's search box changed the page when it took focus, and the separate typing call that
        // followed found its ref stale. Now there is no separate focus call.
        val page = FakePage(realInput = false)
        val a = agent(page)
        a.run(cmd("read"))
        val r = a.run(cmd("type", "ref" to "e12", "text" to "Galata"))
        assertTrue(r.ok, r.error)
        assertEquals(1, page.acts.size, "${page.acts}")
        assertTrue(page.acts[0].startsWith("A.act(\"d1\",\"e12\",'type',{\"text\":\"Galata\"}"), page.acts[0])
    }

    @Test
    fun aDocumentSwappedByTheFocusingClickStillGetsTheTextInTheFocusedField() = runTest {
        val page = FakePage(realInput = true, realText = false).apply { swapsOnPointer = true }
        val a = agent(page)
        a.run(cmd("read"))
        val r = a.run(cmd("type", "ref" to "e12", "text" to "x"))
        assertTrue(r.ok, r.error)
        assertTrue(page.acts.last().startsWith("A.act(null,null,'typeActive'"), "${page.acts}")
        assertEquals("typed \"x\" into searchbox \"Search\"", r.value!!.jsonObject["summary"]!!.jsonPrimitive.content)
    }

    @Test
    fun aLinkThatOpensANewWindowIsFollowedInThisTabByScript_neverByRealInput() = runTest {
        // #191, the Fold on hepsiburada: a real tap on a product's target=_blank link was a popup the app blocked.
        val page = FakePage().apply { blank = true }
        val a = agent(page)
        a.run(cmd("read"))
        val r = a.run(cmd("click", "ref" to "e12"))
        assertTrue(r.ok, r.error)
        assertTrue(page.pointers.isEmpty(), "no real tap: ${page.pointers}")
        assertTrue(page.acts.any { it.startsWith("A.act(\"d1\",\"e12\",'click'") }, "${page.acts}")
        assertTrue(r.value!!.jsonObject["summary"]!!.jsonPrimitive.content.contains("opens a new window"))
    }

    @Test
    fun uploadFetchesEachFileFromTheBroker_handsItToThePageInChunks_thenSetsTheInput() = runTest {
        val page = FakePage()
        val big = ByteArray(300_000) { (it % 251).toByte() } // more than one chunk of base64
        val a = agent(page, files = mapOf("f1" to "png-one".encodeToByteArray(), "f2" to big))
        a.run(cmd("read"))
        val files = kotlinx.serialization.json.buildJsonArray {
            add(kotlinx.serialization.json.buildJsonObject { put("id", JsonPrimitive("f1")); put("name", JsonPrimitive("a.png")); put("mime", JsonPrimitive("image/png")) })
            add(kotlinx.serialization.json.buildJsonObject { put("id", JsonPrimitive("f2")); put("name", JsonPrimitive("b.png")); put("mime", JsonPrimitive("image/png")) })
        }
        val r = a.run(ServerFrame.BrowserCmd("c-up", "view-1", "upload", JsonObject(mapOf("ref" to JsonPrimitive("e12"), "files" to files)), session))
        assertTrue(r.ok, r.error)
        assertTrue(page.staged.first().startsWith("A.stage(-1,"), "staging starts clean: ${page.staged.first()}")
        assertTrue(page.staged.count { it.startsWith("A.stage(1,") } >= 2, "the big file goes in chunks")
        assertTrue(page.acts.last().startsWith("A.act(\"d1\",\"e12\",'upload',{\"files\":[{\"name\":\"a.png\""), page.acts.last())
        // a file the broker can't hand over fails before anything is set
        val missing = a.run(ServerFrame.BrowserCmd("c-up2", "view-1", "upload", JsonObject(mapOf("ref" to JsonPrimitive("e12"), "files" to kotlinx.serialization.json.buildJsonArray { add(kotlinx.serialization.json.buildJsonObject { put("id", JsonPrimitive("nope")); put("name", JsonPrimitive("x.png")) }) })), session))
        assertEquals("failed", missing.code)
    }

    @Test
    fun modifiersMapModToTheirPlatformsKey() {
        assertEquals(8 or 1, BrowserAgent.modifiers("Mod+Shift", apple = true))
        assertEquals(2, BrowserAgent.modifiers("Mod", apple = false))
        assertEquals(0, BrowserAgent.modifiers(null, apple = false))
    }
}

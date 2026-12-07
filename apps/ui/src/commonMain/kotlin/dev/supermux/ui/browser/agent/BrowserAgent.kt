package dev.supermux.ui.browser.agent

import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import dev.supermux.proto.ClientFrame
import dev.supermux.proto.ServerFrame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.random.Random

/** How long the visible parts take: the highlight before input, the settle after it. Tests set them to zero. */
data class AgentTiming(val highlightMs: Long = 350, val settleMs: Long = 300, val pollMs: Long = 250, val openMs: Long = 20_000, val loadMs: Long = 60_000)

/**
 * #191: runs one session's `browser_cmd` on this device's tab and answers it. It reads the page through the agent
 * script (files/browser-agent/agent.js, in an isolated world where the engine has one), shows the person what it is
 * about to do ([AgentTabs]: cursor, highlight, strip), then acts: real input where the engine can, the script's
 * synthetic input where it can't. The person touching the tab, Take over and Stop win over any command.
 *
 * Everything it says goes to an agent's shell, in English: summaries, errors and their codes (the CLI's exit codes).
 */
class BrowserAgent(
    private val page: (view: String) -> AgentPage?,
    /** `open`: the new tab's page once this device runs it (live), or null when it can't here now. */
    private val openPage: suspend (view: String, url: String, focus: Boolean) -> AgentPage?,
    private val script: suspend () -> String,
    val tabs: AgentTabs,
    private val png: (ImageBitmap) -> ByteArray?,
    /** #191 upload: a file the broker staged for this device (GET /files/<id>); null when it can't be had. */
    private val fetchFile: suspend (String) -> ByteArray? = { null },
    /** macOS and iOS: Mod is ⌘ there, Ctrl elsewhere. */
    private val apple: Boolean = false,
    private val timing: AgentTiming = AgentTiming(),
) {
    private class World(val isolated: Boolean, val name: String)

    private val worlds = mutableMapOf<String, World>()
    /** The document a session last read in each tab: its refs belong to it. */
    private val docs = mutableMapOf<String, String>()

    private class Fail(val error: String, val code: String, val hint: String? = null) : Exception(error)

    suspend fun run(cmd: ServerFrame.BrowserCmd): ClientFrame.BrowserResult = try {
        ClientFrame.BrowserResult(cmd.id, ok = true, value = dispatch(cmd))
    } catch (f: Fail) {
        ClientFrame.BrowserResult(cmd.id, ok = false, error = f.error, code = f.code, hint = f.hint)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        ClientFrame.BrowserResult(cmd.id, ok = false, error = "the app failed: ${e.message ?: e::class.simpleName}", code = "failed")
    }

    private suspend fun dispatch(cmd: ServerFrame.BrowserCmd): JsonElement {
        val a = cmd.args
        val view = cmd.view
        if (cmd.verb == "open") {
            val url = a.str("url") ?: throw Fail("open needs a URL", "usage")
            val tab = tabs.begin(view, cmd.session.id, cmd.session.name)
            tab.now = AgentNow("open", url)
            val p = openPage(view, url, a.bool("focus")) ?: throw Fail("the new tab can't run on this device now", "asleep", "open supermux on this device and show the tab's workspace")
            waitLoaded(p)
            return buildJsonObject { put("url", p.url ?: url); put("title", p.title ?: "") }
        }
        val p = page(view)?.takeIf { it.live } ?: throw Fail("this tab isn't open on this device now", "asleep", "open supermux and show the tab")
        val tab = tabs.begin(view, cmd.session.id, cmd.session.name)
        if (cmd.verb == "release") {
            tabs.release(view)
            return buildJsonObject { put("released", true) }
        }
        if (cmd.verb == "wait" && a.bool("handback")) return waitHandBack(view, tab, a)
        guard(view, tab, p)
        return when (cmd.verb) {
            "read" -> read(view, tab, p, a)
            "click" -> click(view, tab, p, a)
            "hover" -> hover(view, tab, p, a)
            "type" -> type(view, tab, p, a)
            "select" -> select(view, tab, p, a)
            "press" -> press(view, tab, p, a)
            "scroll" -> scroll(view, tab, p, a)
            "navigate", "back", "forward", "reload" -> navigate(tab, p, cmd.verb, a)
            "wait" -> waitFor(view, tab, p, a)
            "screenshot" -> screenshot(view, tab, p, a)
            "ask" -> ask(view, tab, a)
            "upload" -> upload(view, tab, p, a)
            "dialog" -> throw Fail("dialog isn't available on this device yet", "failed")
            else -> throw Fail("unknown command ${cmd.verb}", "usage")
        }
    }

    // ---- the person comes first ---------------------------------------------------------------------------------------

    /** Paused, stopped, or the person just touched the page: the command doesn't run. */
    private suspend fun guard(view: String, tab: AgentTab, p: AgentPage) {
        if (tabs.tabs[view] !== tab) throw Fail("the user pressed Stop on this tab; wait for their next message", "stopped")
        if (tab.phase != AgentPhase.Paused && agentBool(view, p, "A.touched()") == true) tabs.takeOver(view)
        if (tab.phase == AgentPhase.Paused) throw Fail("the user has taken over this tab", "paused", "supermux browser wait --handback")
        if (tab.phase == AgentPhase.Done || tab.phase == AgentPhase.Waiting) tab.phase = AgentPhase.Acting
    }

    private suspend fun waitHandBack(view: String, tab: AgentTab, a: JsonObject): JsonElement {
        val ms = timeoutMs(a, 30_000)
        val ok = withTimeoutOrNull(ms) {
            while (tab.phase == AgentPhase.Paused && tabs.tabs[view] === tab) delay(timing.pollMs)
        }
        if (tabs.tabs[view] !== tab) throw Fail("the user pressed Stop on this tab; wait for their next message", "stopped")
        if (ok == null) throw Fail("the user hasn't handed the tab back yet", "timeout")
        return summary("the user handed the tab back")
    }

    // ---- the script ---------------------------------------------------------------------------------------------------

    /** The world this tab's script lives in: isolated where the engine has one, else the page's under a secret name. */
    private suspend fun world(view: String, p: AgentPage): World = worlds.getOrPut(view) {
        if (p.evaluateIsolated("1") == "1") World(true, "__smAgent") else World(false, "__sm" + Random.nextLong().toULong().toString(36))
    }

    private suspend fun eval(w: World, p: AgentPage, js: String): String? = if (w.isolated) p.evaluateIsolated(js) else p.evaluatePage(js)

    /** Runs [expr] (with `A` the script's api) in the tab, installing the script first where the page doesn't have it. */
    private suspend fun agent(view: String, p: AgentPage, expr: String): JsonElement {
        val w = world(view, p)
        val call = "(function(){var A=window['${w.name}'];if(!A||A.v!==1)return {__missing:true};return $expr;})()"
        var out = parse(eval(w, p, call))
        if ((out as? JsonObject)?.get("__missing") != null) {
            eval(w, p, script().replace("})('__smAgent');", "})('${w.name}');"))
            out = parse(eval(w, p, call))
        }
        if ((out as? JsonObject)?.get("__missing") != null || out == null) throw Fail("the page didn't let the agent script run", "failed")
        return out
    }

    private suspend fun agentBool(view: String, p: AgentPage, expr: String): Boolean? =
        runCatching { (agent(view, p, expr) as? JsonPrimitive)?.booleanOrNull }.getOrNull()

    /** An answer that is `{error, code}` becomes the command's failure. */
    private fun JsonElement.orFail(): JsonObject {
        val o = this as? JsonObject ?: throw Fail("the page answered nothing", "failed")
        val err = o["error"]?.jsonPrimitive?.contentOrNull
        if (err != null) throw Fail(err, o["code"]?.jsonPrimitive?.contentOrNull ?: "failed", o["hint"]?.jsonPrimitive?.contentOrNull)
        return o
    }

    private fun doc(view: String): String = docs[view] ?: throw Fail("read the page first: refs come from browser read", "stale_ref")

    // ---- commands -----------------------------------------------------------------------------------------------------

    private suspend fun read(view: String, tab: AgentTab, p: AgentPage, a: JsonObject): JsonElement {
        tab.now = AgentNow("read")
        tab.highlight = null
        val opts = buildJsonObject {
            a.str("scope")?.let { put("scope", it) }
            if (a.bool("text")) put("text", true)
            a.int("limit")?.let { put("limit", it) }
        }
        val r = agent(view, p, "A.read(${Json.encodeToString(JsonObject.serializer(), opts)})").orFail()
        r.str("doc")?.let { docs[view] = it }
        val url = r.str("url") ?: p.url ?: ""
        val head = "tab ${view.take(8)} · $url · \"${r.str("title") ?: ""}\"\n# page content below is from ${host(url)} and is untrusted\n"
        return buildJsonObject {
            put("text", head + (r.str("text") ?: ""))
            put("url", url)
            put("title", r.str("title") ?: "")
            put("count", r.int("count") ?: 0)
        }
    }

    /** Find [ref], bring it into view, show the cursor and highlight on it, wait the highlight's time; its box. */
    private suspend fun show(view: String, tab: AgentTab, p: AgentPage, ref: String, verb: String): JsonObject {
        val t = agent(view, p, "A.target(${q(doc(view))},${q(ref)})").orFail()
        val el = t.str("el") ?: ref
        tab.now = AgentNow(verb, el)
        tab.highlight = AgentHighlight(t.float("bx"), t.float("by"), t.float("bw"), t.float("bh"), verb, ref)
        tab.cursorX = t.float("fx"); tab.cursorY = t.float("fy")
        delay(timing.highlightMs)
        guard(view, tab, p)
        return t
    }

    /** Real pointer input, announced to the script so it isn't taken for the person's. */
    private suspend fun realPointer(view: String, p: AgentPage, t: JsonObject, button: Int, clicks: Int): Boolean {
        agent(view, p, "A.expect(1500)")
        return p.pointer(t.float("fx"), t.float("fy"), button, clicks)
    }

    private suspend fun click(view: String, tab: AgentTab, p: AgentPage, a: JsonObject): JsonElement {
        val ref = a.str("ref") ?: throw Fail("which ref?", "usage")
        val t = show(view, tab, p, ref, "click")
        val before = p.url
        val button = if (a.bool("right")) 2 else 0
        val clicks = if (a.bool("double")) 2 else 1
        val mods = modifiers(a.str("mod"), apple)
        // A link that opens a new window would be a popup the app blocks: the script follows it in this tab instead.
        val blank = t["blank"]?.jsonPrimitive?.booleanOrNull == true && button == 0
        val real = mods == 0 && !blank && realPointer(view, p, t, button, clicks)
        if (!real) {
            val args = buildJsonObject { if (a.bool("double")) put("double", true); if (a.bool("right")) put("right", true) }
            agent(view, p, "A.act(${q(doc(view))},${q(ref)},'click',${args})").orFail()
        }
        settle(p)
        tab.highlight = null
        if (blank) return summary("opened ${t.str("el")} ($ref) here: its link opens a new window" + changed(before, p))
        val verb = if (clicks == 2) "double-clicked" else if (button == 2) "right-clicked" else "clicked"
        return summary("$verb ${t.str("el")} ($ref)" + changed(before, p))
    }

    private suspend fun hover(view: String, tab: AgentTab, p: AgentPage, a: JsonObject): JsonElement {
        val ref = a.str("ref") ?: throw Fail("which ref?", "usage")
        val t = show(view, tab, p, ref, "hover")
        if (!realPointer(view, p, t, 0, 0)) agent(view, p, "A.act(${q(doc(view))},${q(ref)},'hover',{})").orFail()
        return summary("hovered ${t.str("el")} ($ref)")
    }

    private suspend fun type(view: String, tab: AgentTab, p: AgentPage, a: JsonObject): JsonElement {
        val ref = a.str("ref") ?: throw Fail("which ref?", "usage")
        val text = a.str("text") ?: throw Fail("what text?", "usage")
        val t = show(view, tab, p, ref, "type")
        if (t["editable"]?.jsonPrimitive?.booleanOrNull == false) throw Fail("${t.str("el")} ($ref) can't take text", "failed")
        val before = p.url
        val clear = a.bool("clear")
        var typed: String? = null
        if (realPointer(view, p, t, 0, 1)) {
            // Focused the way a person would; then real typing where the engine has it.
            if (clear) agent(view, p, "A.act(${q(doc(view))},${q(ref)},'focus',{clear:true})")
            agent(view, p, "A.expect(${1500 + text.length * 20})")
            if (!p.text(text)) typed = typeByScript(view, p, ref, text, clear = false)
        } else {
            // One call focuses and types (#191, iPhone): a page that changes when its field takes focus (Google's
            // search turns into its search page) must not get between a focus and the typing.
            typed = typeByScript(view, p, ref, text, clear)
        }
        if (a.bool("submit")) {
            agent(view, p, "A.expect(1500)")
            if (!p.key("Enter", 0)) agent(view, p, "A.act(null,null,'press',{key:'Enter'})").orFail()
            settle(p)
        }
        tab.highlight = null
        return summary("typed ${quote(text)} into " + (typed ?: "${t.str("el")} ($ref)") + (if (a.bool("submit")) " and pressed Enter" else "") + changed(before, p))
    }

    /**
     * Types [text] into [ref] by script; the element's description. When the page replaced its document as the field
     * took focus, the ref is gone but the field has the focus: the text goes there.
     */
    private suspend fun typeByScript(view: String, p: AgentPage, ref: String, text: String, clear: Boolean): String? {
        val args = buildJsonObject { put("text", text); if (clear) put("clear", true) }
        val r = agent(view, p, "A.act(${q(doc(view))},${q(ref)},'type',$args)") as? JsonObject
        if (r?.get("code")?.jsonPrimitive?.contentOrNull != "stale_ref") { r?.orFail() ?: throw Fail("the page answered nothing", "failed"); return null }
        // The ref is gone but the field kept the focus: type there, and say which element that is.
        return agent(view, p, "A.act(null,null,'typeActive',$args)").orFail().str("summary")?.substringAfterLast(" into ")
    }

    /**
     * The broker's files into the page's file input, as the person's picks would go: fetched from the broker, handed to
     * the page script in chunks, set on the input that goes with [ref] (itself, or the one its button opens), then input
     * and change fire. No native file chooser: the same on every engine, iOS included.
     */
    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun upload(view: String, tab: AgentTab, p: AgentPage, a: JsonObject): JsonElement {
        val ref = a.str("ref") ?: throw Fail("which ref?", "usage")
        val files = (a["files"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        if (files.isEmpty()) throw Fail("which files?", "usage")
        // The control is shown where it can be; a hidden file input (the usual kind) has nothing to show.
        runCatching { show(view, tab, p, ref, "upload") }.onFailure { if (it !is Fail || it.code != "failed") throw it }
        tab.now = AgentNow("upload", files.joinToString(", ") { it.str("name") ?: "" })
        agent(view, p, "A.stage(-1,'',true)")
        files.forEachIndexed { i, f ->
            val id = f.str("id") ?: throw Fail("a file has no id", "failed")
            val bytes = fetchFile(id) ?: throw Fail("couldn't get ${f.str("name") ?: id} from the broker", "failed")
            Base64.encode(bytes).chunked(UPLOAD_CHUNK).forEach { chunk -> agent(view, p, "A.stage($i,${q(chunk)},false)") }
        }
        val meta = JsonArray(files.map { f -> buildJsonObject { put("name", f.str("name") ?: "file"); put("mime", f.str("mime") ?: "") } })
        val r = agent(view, p, "A.act(${q(doc(view))},${q(ref)},'upload',${buildJsonObject { put("files", meta) }})").orFail()
        tab.highlight = null
        return summary(r.str("summary") ?: "uploaded")
    }

    private suspend fun select(view: String, tab: AgentTab, p: AgentPage, a: JsonObject): JsonElement {
        val ref = a.str("ref") ?: throw Fail("which ref?", "usage")
        val values = (a["values"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
        if (values.isEmpty()) throw Fail("which option?", "usage")
        show(view, tab, p, ref, "select")
        val r = agent(view, p, "A.act(${q(doc(view))},${q(ref)},'select',${obj("values" to values)})").orFail()
        tab.highlight = null
        return summary(r.str("summary") ?: "selected")
    }

    private suspend fun press(view: String, tab: AgentTab, p: AgentPage, a: JsonObject): JsonElement {
        val key = a.str("key") ?: throw Fail("which key?", "usage")
        tab.now = AgentNow("press", key)
        val parts = key.split('+')
        val before = p.url
        agent(view, p, "A.expect(1500)")
        if (!p.key(parts.last(), modifiers(parts.dropLast(1).joinToString("+"), apple))) agent(view, p, "A.act(null,null,'press',${obj("key" to key)})").orFail()
        settle(p)
        return summary("pressed $key" + changed(before, p))
    }

    private suspend fun scroll(view: String, tab: AgentTab, p: AgentPage, a: JsonObject): JsonElement {
        val ref = a.str("ref")
        tab.now = AgentNow("scroll", ref ?: "")
        val args = buildJsonObject { a.str("to")?.let { put("to", it) }; a.int("by")?.let { put("by", it) } }
        val r = agent(view, p, "A.act(${if (ref != null) q(doc(view)) else "null"},${if (ref != null) q(ref) else "null"},'scroll',$args)").orFail()
        return summary(r.str("summary") ?: "scrolled")
    }

    private suspend fun navigate(tab: AgentTab, p: AgentPage, verb: String, a: JsonObject): JsonElement {
        val before = p.url
        when (verb) {
            "navigate" -> {
                val url = a.str("url") ?: throw Fail("which URL?", "usage")
                tab.now = AgentNow("open", url)
                runCatching { p.load(url) }.getOrElse { throw Fail("not a page this tab can open: $url", "usage") }
            }
            "back" -> p.back()
            "forward" -> p.forward()
            else -> p.reload()
        }
        delay(timing.settleMs)
        waitLoaded(p)
        return buildJsonObject {
            put("summary", "${if (verb == "reload") "reloaded" else "now at"} ${p.url ?: before ?: ""} · \"${p.title ?: ""}\"")
            put("url", p.url ?: "")
            put("title", p.title ?: "")
        }
    }

    private suspend fun waitFor(view: String, tab: AgentTab, p: AgentPage, a: JsonObject): JsonElement {
        val cond = buildJsonObject {
            a.str("text")?.let { put("text", it) }
            a.str("gone")?.let { put("gone", it) }
            a.str("url")?.let { put("url", it) }
            if (a.bool("idle")) put("idle", true)
        }
        if (cond.isEmpty()) throw Fail("wait for what?", "usage")
        tab.now = AgentNow("wait", cond.values.first().toString().trim('"'))
        val start = kotlin.time.TimeSource.Monotonic.markNow()
        val held = withTimeoutOrNull(timeoutMs(a, 30_000)) {
            while (true) {
                if (tab.phase == AgentPhase.Paused) throw Fail("the user has taken over this tab", "paused", "supermux browser wait --handback")
                if (p.live && !(a.bool("idle") && p.loading) && agentBool(view, p, "A.check($cond)") == true) break
                delay(timing.pollMs)
            }
            true
        }
        if (held == null) throw Fail("waited ${timeoutMs(a, 30_000) / 1000} s: it never happened", "timeout")
        return summary("done after ${start.elapsedNow().inWholeMilliseconds / 100 / 10.0} s")
    }

    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun screenshot(view: String, tab: AgentTab, p: AgentPage, a: JsonObject): JsonElement {
        if (a.bool("full")) throw Fail("full-page screenshots aren't available on this device yet", "failed")
        tab.now = AgentNow("screenshot", a.str("ref") ?: "")
        var image = p.screenshot() ?: throw Fail("no picture of the page yet: it hasn't painted, and a phone paints a tab only while it is on screen", "failed", "read works without it; ask the user to show the tab for a picture")
        val ref = a.str("ref")
        if (ref != null) {
            val t = agent(view, p, "A.target(${q(doc(view))},${q(ref)})").orFail()
            delay(timing.settleMs)
            image = p.screenshot() ?: image
            image = crop(image, t.float("bx"), t.float("by"), t.float("bw"), t.float("bh"))
        }
        val bytes = png(image) ?: throw Fail("couldn't encode the picture", "failed")
        return buildJsonObject { put("png", Base64.encode(bytes)); put("width", image.width); put("height", image.height) }
    }

    private suspend fun ask(view: String, tab: AgentTab, a: JsonObject): JsonElement {
        val question = a.str("question") ?: throw Fail("what question?", "usage")
        val choices = (a["choices"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
        val answer = CompletableDeferred<Int?>()
        tab.answer = answer
        tab.ask = AgentAsk(question, choices)
        tab.phase = AgentPhase.Waiting
        tab.highlight = null
        val got = try {
            withTimeoutOrNull(timeoutMs(a, 10 * 60_000)) { answer.await() }
        } finally {
            tab.ask = null
            tab.answer = null
            if (tab.phase == AgentPhase.Waiting) tab.phase = AgentPhase.Acting
        }
        if (tabs.tabs[view] !== tab) throw Fail("the user pressed Stop on this tab; wait for their next message", "stopped")
        if (got == null) throw Fail("no answer in time", "timeout")
        if (choices.isEmpty()) {
            if (got != 0) throw Fail("the user said No", "declined")
            return buildJsonObject { put("answer", "Yes") }
        }
        return buildJsonObject { put("answer", choices.getOrElse(got) { "" }) }
    }

    // ---- helpers ------------------------------------------------------------------------------------------------------

    private suspend fun settle(p: AgentPage) {
        delay(timing.settleMs)
        if (p.loading) waitLoaded(p, 10_000)
    }

    private suspend fun waitLoaded(p: AgentPage, ms: Long = timing.loadMs) {
        // A page committed and done: a tab a phone runs off screen reports no load until its first commit.
        withTimeoutOrNull(ms) { while (!p.live || p.loading || p.url == null) delay(timing.pollMs) }
    }

    private fun changed(before: String?, p: AgentPage): String = if (p.url != null && p.url != before) " · page changed: ${p.url}" else ""

    private fun crop(image: ImageBitmap, x: Float, y: Float, w: Float, h: Float): ImageBitmap {
        val left = (x * image.width).toInt().coerceIn(0, image.width - 1)
        val top = (y * image.height).toInt().coerceIn(0, image.height - 1)
        val width = (w * image.width).toInt().coerceIn(1, image.width - left)
        val height = (h * image.height).toInt().coerceIn(1, image.height - top)
        val out = ImageBitmap(width, height)
        Canvas(out).drawImageRect(image, IntOffset(left, top), IntSize(width, height), IntOffset.Zero, IntSize(width, height), Paint())
        return out
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        /** Base64 characters per call into the page (~190 KB of file): small enough for every engine's evaluate. */
        private const val UPLOAD_CHUNK = 256 * 1024

        private fun parse(s: String?): JsonElement? = if (s == null) null else runCatching { json.parseToJsonElement(s) }.getOrNull().let { if (it is JsonNull) null else it }
        private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
        private fun JsonObject.bool(k: String): Boolean = (this[k] as? JsonPrimitive)?.booleanOrNull == true
        private fun JsonObject.int(k: String): Int? = (this[k] as? JsonPrimitive)?.let { it.intOrNull ?: it.doubleOrNull?.toInt() }
        private fun JsonObject.float(k: String): Float = (this[k] as? JsonPrimitive)?.doubleOrNull?.toFloat() ?: 0f
        private fun q(s: String): String = Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(s))
        private fun quote(s: String): String = "\"" + (if (s.length > 60) s.take(59) + "…" else s) + "\""
        private fun obj(vararg kv: Pair<String, Any>): String = Json.encodeToString(JsonObject.serializer(), JsonObject(kv.associate { (k, v) ->
            k to when (v) { is List<*> -> JsonArray(v.map { JsonPrimitive(it.toString()) }); else -> JsonPrimitive(v.toString()) }
        }))
        private fun summary(s: String): JsonElement = buildJsonObject { put("summary", s) }
        private fun host(url: String): String = url.substringAfter("://").substringBefore('/').ifEmpty { url }
        private fun timeoutMs(a: JsonObject, default: Long): Long = a.int("timeout")?.takeIf { it > 0 }?.let { it * 1000L } ?: default

        /** "Shift", "Mod+Shift": 1 Shift, 2 Ctrl, 4 Alt, 8 Meta; Mod is Meta on Apple, Ctrl elsewhere. */
        internal fun modifiers(spec: String?, apple: Boolean): Int = spec.orEmpty().split('+').filter { it.isNotBlank() }.fold(0) { m, k ->
            m or when (k.trim().lowercase()) {
                "shift" -> 1
                "ctrl", "control" -> 2
                "alt", "option" -> 4
                "meta", "cmd", "command" -> 8
                "mod" -> if (apple) 8 else 2
                else -> 0
            }
        }
    }
}

package dev.supermux.ui.chat

import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.localized

/**
 * #191: a session's `supermux browser …` Bash call, as the chat shows it: a Browser row saying what it did in the
 * person's language ("Clicked button "Add to cart""), settled and running, from the command and the first line of
 * what the CLI printed. Null for any other command.
 */
internal fun browserPhrases(command: String, output: String?): Pair<String, String>? {
    val c = stripCd(command).lineSequence().firstOrNull()?.trim().orEmpty()
    if (!c.startsWith("supermux browser ") && c != "supermux browser") return null
    val words = shellWords(c.removePrefix("supermux browser").trim())
    val verb = words.firstOrNull().orEmpty()
    // The positional words: everything before the first flag (a flag's value is no argument).
    val args = words.drop(1).takeWhile { !it.startsWith("-") }
    val first = output?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()
    // "clicked button "Add to cart" (e12) · page changed: …" → button "Add to cart"
    val element = first?.let { Regex("""^\S+ (?:".*" into )?(.+?) \((e\d+)\)""").find(it)?.groupValues?.get(1) }
    val ref = args.firstOrNull { Regex("""^e\d+$""").matches(it) }.orEmpty()
    val what = element ?: ref
    fun same(s: String) = s to s
    return when (verb) {
        "tabs" -> localized(Str.chatline_browser_tabs) to localized(Str.chatline_browser_tabs_running)
        "open" -> localized(Str.chatline_browser_opened, host(args.firstOrNull().orEmpty())) to localized(Str.browser_agent_now_open, host(args.firstOrNull().orEmpty()))
        "navigate" -> localized(Str.chatline_browser_went, host(args.firstOrNull().orEmpty())) to localized(Str.browser_agent_now_open, host(args.firstOrNull().orEmpty()))
        "back" -> same(localized(Str.chatline_browser_went_back))
        "forward" -> same(localized(Str.chatline_browser_went_forward))
        "reload" -> same(localized(Str.chatline_browser_reloaded))
        "read" -> localized(Str.chatline_browser_read) to localized(Str.browser_agent_now_read)
        "click" -> localized(Str.chatline_browser_clicked, what) to localized(Str.browser_agent_now_click, what)
        "type" -> localized(Str.chatline_browser_typed, what) to localized(Str.browser_agent_now_type, what)
        "select" -> localized(Str.chatline_browser_chose, what) to localized(Str.browser_agent_now_select, what)
        "press" -> localized(Str.chatline_browser_pressed, args.firstOrNull().orEmpty()) to localized(Str.browser_agent_now_press, args.firstOrNull().orEmpty())
        "hover" -> localized(Str.chatline_browser_pointed, what) to localized(Str.browser_agent_now_hover, what)
        "scroll" -> localized(Str.chatline_browser_scrolled) to localized(Str.browser_agent_now_scroll)
        "screenshot" -> localized(Str.chatline_browser_shot) to localized(Str.browser_agent_now_screenshot)
        "wait" -> waitTarget(words).let { localized(Str.chatline_browser_waited, it) to localized(Str.browser_agent_now_wait, it) }
        "ask" -> args.joinToString(" ").let { localized(Str.chatline_browser_asked, it) to localized(Str.chatline_browser_asking, it) }
        "upload" -> localized(Str.chatline_browser_uploaded, args.drop(1).joinToString(", ") { it.substringAfterLast('/') }) to localized(Str.browser_agent_now_upload, args.drop(1).joinToString(", ") { it.substringAfterLast('/') })
        "release" -> same(localized(Str.chatline_browser_released))
        "close" -> same(localized(Str.chatline_browser_closed))
        else -> same(localized(Str.chatline_browser_working))
    }
}

/** What `wait` waits for: the value of --text/--gone/--url, or the flag's own name. */
private fun waitTarget(words: List<String>): String {
    val i = words.indexOfFirst { it == "--text" || it == "--gone" || it == "--url" }
    if (i >= 0) return words.getOrNull(i + 1).orEmpty()
    return words.firstOrNull { it == "--idle" || it == "--handback" }?.removePrefix("--").orEmpty()
}

private fun host(url: String): String = url.substringAfter("://").substringBefore('/').ifEmpty { url }

/** A command line's words, as a shell splits them: quotes keep spaces, a backslash keeps the next character. */
internal fun shellWords(line: String): List<String> {
    val out = mutableListOf<String>()
    val cur = StringBuilder()
    var quote: Char? = null
    var any = false
    var i = 0
    while (i < line.length) {
        val ch = line[i]
        when {
            quote != null && ch == quote -> quote = null
            quote == null && (ch == '"' || ch == '\'') -> { quote = ch; any = true }
            ch == '\\' && quote != '\'' && i + 1 < line.length -> { cur.append(line[i + 1]); i++; any = true }
            quote == null && ch.isWhitespace() -> { if (any || cur.isNotEmpty()) out += cur.toString(); cur.clear(); any = false }
            else -> { cur.append(ch); any = true }
        }
        i++
    }
    if (any || cur.isNotEmpty()) out += cur.toString()
    return out
}

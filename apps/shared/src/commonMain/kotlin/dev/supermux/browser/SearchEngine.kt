package dev.supermux.browser

import io.ktor.http.Url
import io.ktor.http.encodeURLParameter

/**
 * The address bar's search engine (#196): text that isn't an address searches here. Kept per user on the broker
 * (`/settings/search-engine`), so every device of a user searches the same way. [id] is what is stored; a custom
 * engine is stored as its own URL template, whose `%s` the search terms replace.
 */
sealed interface SearchEngine {
    val id: String
    val template: String

    enum class Preset(override val id: String, val label: String, override val template: String) : SearchEngine {
        Google("google", "Google", "https://www.google.com/search?q=%s"),
        DuckDuckGo("duckduckgo", "DuckDuckGo", "https://duckduckgo.com/?q=%s"),
        Bing("bing", "Bing", "https://www.bing.com/search?q=%s"),
        Brave("brave", "Brave Search", "https://search.brave.com/search?q=%s"),
        Ecosia("ecosia", "Ecosia", "https://www.ecosia.org/search?q=%s"),
        Startpage("startpage", "Startpage", "https://www.startpage.com/sp/search?query=%s"),
        Kagi("kagi", "Kagi", "https://kagi.com/search?q=%s"),
    }

    /** The user's own engine: an http(s) URL template with `%s` ([isSearchTemplate]). */
    data class Custom(override val template: String) : SearchEngine {
        override val id: String get() = template
    }

    companion object {
        val Default: SearchEngine = Preset.Google

        /** A stored value as its engine: a preset's id, else a custom template; anything else (or none) is [Default]. */
        fun of(stored: String?): SearchEngine {
            val s = stored?.trim().orEmpty()
            Preset.entries.firstOrNull { it.id == s }?.let { return it }
            return if (isSearchTemplate(s)) Custom(s) else Default
        }
    }
}

/** At most this long, as a browser's own search-engine URL is. */
const val SEARCH_TEMPLATE_MAX = 2048

/** Whether [template] can be a custom engine: an http(s) URL with a host and `%s` where the search terms go. */
fun isSearchTemplate(template: String): Boolean {
    val t = template.trim()
    if (t.isEmpty() || t.length > SEARCH_TEMPLATE_MAX || "%s" !in t || t.any { it.isWhitespace() }) return false
    if (!t.startsWith("https://", ignoreCase = true) && !t.startsWith("http://", ignoreCase = true)) return false
    val url = runCatching { Url(t.replace("%s", "x")) }.getOrNull() ?: return false
    return url.host.isNotEmpty() && typedHost(t).isNotEmpty() && "%s" !in typedHost(t)
}

/** The page that searches [engine] for [terms]: each `%s` becomes the terms, encoded as a query parameter. */
fun searchUrl(engine: SearchEngine, terms: String): String =
    engine.template.replace("%s", terms.trim().encodeURLParameter(spaceToPlus = true))

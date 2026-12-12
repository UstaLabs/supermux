package dev.supermux.browser

import dev.supermux.net.ProxyDto
import dev.supermux.net.linkScheme
import dev.supermux.util.proxyUrl
import io.ktor.http.Url

/**
 * What the user typed in a Browser tab's address (#105): an address, a port on the host, words to search (#196), or a
 * link the tab never opens (`javascript:`, `file:`, `data:`…).
 */
sealed interface AddressInput {
    data class Go(val url: String) : AddressInput

    /** A port on the host machine: a bare `3000`, `localhost:3000`, `127.0.0.1:3000`, with its path and query. */
    data class Port(val port: Int, val path: String) : AddressInput

    /** Not an address: a question, words, a single word — the default search engine looks them up (#196). */
    data class Search(val text: String) : AddressInput

    /** Nothing, or a link of a kind a tab never opens. */
    data class NotAnAddress(val text: String) : AddressInput
}

/** Where a port on the host opens from this device. */
sealed interface PortTarget {
    data class Go(val url: String) : PortTarget

    /** No way to it from here: this device isn't the host, the host gave no by-port previews, and nothing exposes it. */
    data class NoRoute(val port: Int) : PortTarget
}

/** How the address bar shows a page: a preview as its port (not its relay URL), the scheme always hidden. */
sealed interface DisplayAddress {
    data class Preview(val port: Int, val path: String) : DisplayAddress

    data class Local(val port: Int, val path: String) : DisplayAddress

    data class Web(val host: String, val path: String) : DisplayAddress
}

private val LOCAL_HOSTS = setOf("localhost", "127.0.0.1", "[::1]", "::1")
private val LOCAL_START = Regex("^(localhost|127\\.0\\.0\\.1|\\[::1])(:\\d+)?([/?#].*)?$", RegexOption.IGNORE_CASE)
private val IPV4 = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")

/** Links a tab never opens, typed or not: they run code, read this device's files, or belong to another app. */
private val NEVER_OPENED = setOf("javascript", "vbscript", "data", "file", "blob", "about", "chrome", "view-source", "ftp", "mailto", "tel", "sms", "intent")

/**
 * The endings of file names people type that are no top-level domain: `node.js` or `notes.txt` alone is a search, as
 * in Chrome (`node.js/` or a scheme still goes there). Real domains that look like files (`.md`, `.py`, `.sh`, `.rs`,
 * `.io`) are not here.
 */
private val FILE_ENDINGS = setOf(
    "js", "mjs", "cjs", "jsx", "ts", "tsx", "json", "txt", "html", "htm", "css", "scss", "kt", "kts", "java", "cpp", "hpp",
    "rb", "exe", "dll", "pdf", "png", "jpg", "jpeg", "gif", "svg", "webp", "yaml", "yml", "toml", "lock", "log", "swift",
    "gradle", "csv", "xml", "zip", "gz", "tar", "mp3", "mp4", "mov", "wav", "docx", "xlsx", "pptx", "doc", "xls", "ppt",
    "conf", "ini", "env", "bak", "tmp", "dmg", "apk", "ipa", "msi", "iso", "img", "bin", "dat", "db", "sql", "vue", "svelte",
)

/**
 * [text] typed in the address bar, decided the way Chrome and Safari do: a scheme, a host with a real-looking domain
 * ending and no spaces, `localhost[:port]`, an IPv4 or `[IPv6]` address, or an intranet `host:port` is an address;
 * anything else — words with spaces, one word, a question, a file name — is a search.
 */
fun parseAddress(text: String): AddressInput {
    val t = text.trim()
    if (t.isEmpty()) return AddressInput.NotAnAddress(t)
    val search = AddressInput.Search(t)
    if (t.any { it.isWhitespace() }) return search
    if (t.all { it.isDigit() }) return t.toIntOrNull()?.takeIf { it in 1..65535 }?.let { AddressInput.Port(it, "/") } ?: search
    // `host:port` and `host.tld:port` look like a scheme to a URL parser; a digit after the colon says they aren't.
    val scheme = linkScheme(t)?.takeUnless { t.substringAfter(':').firstOrNull()?.isDigit() == true }
    val explicit = scheme == "http" || scheme == "https"
    if (scheme != null && !explicit) {
        if (scheme in NEVER_OPENED) return AddressInput.NotAnAddress(t)
        // `what:is` is words; `mailto:`'s kin are above. An unknown scheme with `//` names a place we can't open.
        return if (t.substringAfter(':').startsWith("//")) AddressInput.NotAnAddress(t) else search
    }
    if (!explicit && '@' in t.substringBefore('/')) return search // an e-mail address, not a login to a site
    // The URL parser makes an empty host `localhost` (`#tag`, `/`, `http://`): a host must be typed to be one.
    if (typedHost(t).isEmpty()) return if (explicit) AddressInput.NotAnAddress(t) else search
    val withScheme = when {
        explicit -> t
        LOCAL_START.matches(t) -> "http://$t"
        else -> "https://$t"
    }
    val url = runCatching { Url(withScheme) }.getOrNull() ?: return if (explicit) AddressInput.NotAnAddress(t) else search
    if (url.protocol.name != "http" && url.protocol.name != "https") return if (explicit) AddressInput.NotAnAddress(t) else search
    val host = url.host.lowercase().trimEnd('.')
    if (host.isEmpty()) return if (explicit) AddressInput.NotAnAddress(t) else search
    if (host in LOCAL_HOSTS) return AddressInput.Port(url.port, pathAndQuery(url))
    if (explicit) return AddressInput.Go(t)
    // A typed address with no scheme from here on. An IP literal or an intranet host:port has no certificate: http.
    val authority = t.takeWhile { it != '/' && it != '?' && it != '#' }
    val hostPart = if (authority.startsWith('[')) authority.substringBefore(']') + "]" else authority.substringBefore(':')
    val hasPort = authority.length > hostPart.length && authority[hostPart.length] == ':'
    val more = hasPort || authority.length < t.length
    if (isIpLiteral(host)) return AddressInput.Go("http://$t")
    if (host.any { it.isDigit() } && host.all { it.isDigit() || it == '.' }) return search // `1.5`, `3.14.159`, `999.1.1.1`
    if ('.' !in host) return if (hasPort && isHostLabel(host)) AddressInput.Go("http://$t") else search
    val labels = host.split('.')
    if (labels.any { !isHostLabel(it) }) return search
    val ending = labels.last()
    val domainEnding = (ending.length >= 2 && ending.all { it in 'a'..'z' }) || ending.startsWith("xn--")
    if (!domainEnding) return search
    if (ending in FILE_ENDINGS && !more) return search
    return AddressInput.Go(withScheme)
}

/** The host as typed in [text] (after any `scheme://`, before a port, path, query or fragment, past any login). */
internal fun typedHost(text: String): String {
    val rest = if ("://" in text) text.substringAfter("://") else text
    val authority = rest.takeWhile { it != '/' && it != '?' && it != '#' }.substringAfterLast('@')
    return if (authority.startsWith('[')) authority.substringBefore(']') + "]" else authority.substringBefore(':')
}

/** A DNS label: letters, digits and inner hyphens (the URL parser lowercased it), at most 63 long. */
private fun isHostLabel(label: String): Boolean =
    label.length in 1..63 && label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' } &&
        !label.startsWith('-') && !label.endsWith('-')

/** An IPv4 address with every part 0..255, or a bracketed IPv6 address. */
private fun isIpLiteral(host: String): Boolean {
    if (host.startsWith('[') || ':' in host) return true
    val parts = IPV4.matchEntire(host)?.groupValues?.drop(1) ?: return false
    return parts.all { (it.toIntOrNull() ?: 256) <= 255 }
}

/**
 * [port] on the host: itself when this app runs there, else the host's by-port preview ([byPort], a template such as
 * `https://…/p/{port}/`; Ahmet 2026-11-08: no registration, no question), else a named preview of the port, else none.
 */
fun resolvePort(port: Int, path: String, previews: List<ProxyDto>, onHost: Boolean, byPort: String? = null): PortTarget {
    if (onHost) return PortTarget.Go("http://localhost:$port$path")
    if (byPort != null) return PortTarget.Go(byPortUrl(byPort, port) + path.removePrefix("/")) // platform-ok: url (a preview URL's path)
    val preview = previews.firstOrNull { it.port == port } ?: return PortTarget.NoRoute(port)
    return PortTarget.Go(proxyUrl(preview).trimEnd('/') + path) // platform-ok: url
}

/** The by-port preview [template] (`…{port}…/`) for [port]. */
fun byPortUrl(template: String, port: Int): String = template.replace("{port}", port.toString())

fun displayAddress(url: String, previews: List<ProxyDto>, byPort: String? = null): DisplayAddress {
    byPort?.let { byPortAddress(url, it) }?.let { return it }
    for (p in previews) {
        val base = proxyUrl(p).trimEnd('/') // platform-ok: url
        if (url == base || url.startsWith("$base/")) return DisplayAddress.Preview(p.port, url.removePrefix(base).ifEmpty { "/" })
    }
    val parsed = runCatching { Url(url) }.getOrNull() ?: return DisplayAddress.Web(url, "/")
    val host = parsed.host.lowercase()
    return if (host in LOCAL_HOSTS) DisplayAddress.Local(parsed.port, pathAndQuery(parsed)) else DisplayAddress.Web(host, pathAndQuery(parsed))
}

/** [url] as a by-port preview's port and path, or null when it isn't one ([template]'s `{port}` is digits there). */
private fun byPortAddress(url: String, template: String): DisplayAddress.Preview? {
    val before = template.substringBefore("{port}")
    val after = template.substringAfter("{port}")
    if (!url.startsWith(before)) return null
    val digits = url.removePrefix(before).takeWhile { it.isDigit() }
    val port = digits.takeIf { it.length in 1..5 }?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
    val rest = url.removePrefix(before + digits)
    if (!rest.startsWith(after)) return null
    return DisplayAddress.Preview(port, "/" + rest.removePrefix(after))
}

private fun pathAndQuery(url: Url): String =
    url.encodedPath.ifEmpty { "/" } + if (url.encodedQuery.isNotEmpty()) "?${url.encodedQuery}" else ""

/** What a Browser tab does with an address: load it, or say why it can't. */
sealed interface AddressAction {
    data class Load(val url: String) : AddressAction

    data class Say(val message: String) : AddressAction
}

/**
 * [text] typed in the address bar, or a page the tab was asked to open, as what the tab does. A port on the host is the
 * host's own address when this app runs there ([onHost]), else its by-port preview ([byPort]), else a named preview;
 * words search [engine] (#196); a link a tab never opens says so. Every page a tab loads goes through here, so a
 * `localhost` link from chat opens the port's preview on a phone.
 */
fun addressAction(
    text: String,
    previews: List<ProxyDto>,
    onHost: Boolean,
    byPort: String? = null,
    engine: SearchEngine = SearchEngine.Default,
): AddressAction =
    when (val input = parseAddress(text)) {
        is AddressInput.Go -> AddressAction.Load(input.url)
        is AddressInput.Port -> when (val target = resolvePort(input.port, input.path, previews, onHost, byPort)) {
            is PortTarget.Go -> AddressAction.Load(target.url)
            is PortTarget.NoRoute -> AddressAction.Say("The host's port ${target.port} can't be opened from here.")
        }
        is AddressInput.Search -> AddressAction.Load(searchUrl(engine, input.text))
        is AddressInput.NotAnAddress -> AddressAction.Say("“${input.text}” can't be opened in a Browser tab. Type a site, a search, or a port such as 5173.")
    }

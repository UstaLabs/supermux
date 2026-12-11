package dev.supermux.browser

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** #196: what the address bar navigates to and what it searches, decided as Chrome and Safari do. */
class SearchAddressTest {
    private fun go(text: String) = parseAddress(text)

    @Test fun aSchemeAlwaysNavigates() {
        for ((text, url) in listOf(
            "https://example.com" to "https://example.com",
            "http://example.com/a b" to null, // a space is words, even after a scheme
            "http://nas" to "http://nas",
            "https://intranet/wiki" to "https://intranet/wiki",
            "HTTPS://Example.COM/X" to "HTTPS://Example.COM/X",
            "https://user@example.com/" to "https://user@example.com/",
            "https://example.notatld" to "https://example.notatld",
        )) {
            if (url == null) assertEquals(AddressInput.Search(text), go(text), "for '$text'")
            else assertEquals(AddressInput.Go(url), go(text), "for '$text'")
        }
    }

    @Test fun aHostWithADomainEndingNavigatesOverHttps() {
        for (text in listOf(
            "example.com", "github.com/UstaLabs/supermux", "www.google.com", "news.ycombinator.com/item?id=1",
            "sub.domain.co.uk", "example.com:8443/x", "example.com.", "EXAMPLE.COM", "xn--bcher-kva.example",
            "example.com?q=1", "example.com#top", "a-b.dev", "readme.md", "my_host.example.org", "supermux.dev/",
            "example.museum", "t.co", "x.ai/grok",
        )) assertEquals(AddressInput.Go("https://$text"), go(text), "for '$text'")
    }

    @Test fun localhostIsAPortOnTheHost() {
        assertEquals(AddressInput.Port(80, "/"), go("localhost"))
        assertEquals(AddressInput.Port(3000, "/"), go("localhost:3000"))
        assertEquals(AddressInput.Port(3000, "/api?x=1"), go("localhost:3000/api?x=1"))
        assertEquals(AddressInput.Port(5173, "/"), go("LOCALHOST:5173"))
        assertEquals(AddressInput.Port(8080, "/"), go("127.0.0.1:8080"))
        assertEquals(AddressInput.Port(9000, "/"), go("[::1]:9000"))
        assertEquals(AddressInput.Port(5173, "/"), go("5173"))
        assertEquals(AddressInput.Port(65535, "/"), go("65535"))
    }

    @Test fun anIpAddressNavigatesOverHttp() {
        for (text in listOf("192.168.1.10", "192.168.1.10:8080", "10.0.0.1/admin", "8.8.8.8", "[2001:db8::1]", "[2001:db8::1]:8080/x", "255.255.255.255"))
            assertEquals(AddressInput.Go("http://$text"), go(text), "for '$text'")
    }

    @Test fun anIntranetHostWithAPortNavigatesOverHttp() {
        for (text in listOf("nas:5000", "router:80/setup", "my-box:8080", "devbox:3000?debug=1"))
            assertEquals(AddressInput.Go("http://$text"), go(text), "for '$text'")
    }

    @Test fun wordsSearch() {
        for (text in listOf(
            "how do I center a div", "github", "kotlin", "what is supermux?", "weather istanbul", "c++", "C#",
            "hello.", "1.5", "3.14159", "v1.2.3", "999.1.1.1", "1.2.3", "node.js", "notes.txt", "package.json",
            "index.html", "build.gradle", "a@b.com", "someone@example.com", "what:is", "e=mc^2", "50%", "foo..com",
            "-x.com", "70000", "0", "99999999999", "C:\\Users\\me", "~/code", "#hashtag", "@someone", "\"quoted\"",
            "türkçe", "café", "日本語", "истанбул", "example.com:abc", "-", ".", "..", "/", "x.y", "ab.123",
        )) assertEquals(AddressInput.Search(text), go(text), "for '$text'")
    }

    @Test fun aFileNameWithAPathOrSchemeStillNavigates() {
        assertEquals(AddressInput.Go("https://node.js/"), go("node.js/"))
        assertEquals(AddressInput.Go("https://nodejs.org"), go("nodejs.org"))
        assertEquals(AddressInput.Go("https://notes.txt"), go("https://notes.txt"))
    }

    @Test fun surroundingSpaceIsIgnored() {
        assertEquals(AddressInput.Go("https://example.com"), go("  example.com\n"))
        assertEquals(AddressInput.Search("two words"), go("  two words  "))
    }

    @Test fun linksATabNeverOpensAreRefusedNotSearched() {
        for (text in listOf("javascript:alert(1)", "JavaScript:void(0)", "data:text/html,x", "file:///etc/hosts", "about:blank",
            "chrome://settings", "view-source:https://x.com", "ftp://files.example.com", "mailto:a@b.co", "tel:+905551112233", "blob:https://x"))
            assertEquals(AddressInput.NotAnAddress(text), go(text), "for '$text'")
        assertEquals(AddressInput.NotAnAddress("weird://thing"), go("weird://thing"))
        assertEquals(AddressInput.NotAnAddress(""), go(""))
    }

    @Test fun eachPresetBuildsItsSearchPage() {
        val q = "a b&c=d/é"
        assertEquals("https://www.google.com/search?q=a+b%26c%3Dd%2F%C3%A9", searchUrl(SearchEngine.Preset.Google, q))
        assertEquals("https://duckduckgo.com/?q=a+b%26c%3Dd%2F%C3%A9", searchUrl(SearchEngine.Preset.DuckDuckGo, q))
        assertEquals("https://www.bing.com/search?q=kotlin", searchUrl(SearchEngine.Preset.Bing, "kotlin"))
        assertEquals("https://search.brave.com/search?q=kotlin", searchUrl(SearchEngine.Preset.Brave, "kotlin"))
        assertEquals("https://www.ecosia.org/search?q=kotlin", searchUrl(SearchEngine.Preset.Ecosia, "kotlin"))
        assertEquals("https://www.startpage.com/sp/search?query=kotlin", searchUrl(SearchEngine.Preset.Startpage, "kotlin"))
        assertEquals("https://kagi.com/search?q=kotlin", searchUrl(SearchEngine.Preset.Kagi, "kotlin"))
        assertEquals("https://www.google.com/search?q=100%25+%2B+1", searchUrl(SearchEngine.Default, " 100% + 1 "))
    }

    @Test fun aCustomTemplatePutsTheTermsWhereItsPercentSIs() {
        val custom = SearchEngine.Custom("https://search.example.org/find?lang=tr&q=%s")
        assertEquals("https://search.example.org/find?lang=tr&q=kedi+mama", searchUrl(custom, "kedi mama"))
        assertEquals("https://x.test/s/kedi/kedi", searchUrl(SearchEngine.Custom("https://x.test/s/%s/%s"), "kedi"))
    }

    @Test fun aStoredValueIsAPresetACustomTemplateOrGoogle() {
        assertEquals(SearchEngine.Preset.DuckDuckGo, SearchEngine.of("duckduckgo"))
        assertEquals(SearchEngine.Preset.Kagi, SearchEngine.of(" kagi "))
        assertEquals(SearchEngine.Custom("https://s.test/?q=%s"), SearchEngine.of("https://s.test/?q=%s"))
        for (bad in listOf(null, "", "yahoo", "https://s.test/?q=", "javascript:%s", "ftp://s.test/%s", "https://%s.test/", "https://s.test/?q=%s x"))
            assertEquals(SearchEngine.Preset.Google, SearchEngine.of(bad), "for '$bad'")
        for (p in SearchEngine.Preset.entries) assertEquals(p, SearchEngine.of(p.id))
    }

    @Test fun aCustomTemplateMustBeAWebAddressWithPercentS() {
        assertTrue(isSearchTemplate("https://s.test/?q=%s"))
        assertTrue(isSearchTemplate("http://intranet:8080/search?q=%s"))
        assertFalse(isSearchTemplate("https://s.test/?q="))
        assertFalse(isSearchTemplate("s.test/?q=%s"))
        assertFalse(isSearchTemplate("javascript:alert('%s')"))
        assertFalse(isSearchTemplate("https:///?q=%s"))
        assertFalse(isSearchTemplate("https://s.test/" + "a".repeat(SEARCH_TEMPLATE_MAX) + "%s"))
    }
}

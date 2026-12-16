package dev.supermux.ui.whatsnew

import dev.supermux.ui.chat.CARD_THEME_VARIABLES
import dev.supermux.ui.chat.CardTheme
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The What's new page (#90): the bundled edition, told which platform it is on, what the app can do, and its theme. */
class WhatsNewPageTest {

    private val theme = CardTheme(dark = true, vars = CARD_THEME_VARIABLES.map { it to "#112233" })

    @Test fun the_page_is_told_its_platform_and_the_actions_the_app_takes() {
        val doc = whatsNewDocument(
            "<!doctype html><html lang=\"en\"><head><title>x</title></head><body></body></html>",
            theme, ReleasePlatform.Windows, setOf(WhatsNewAction.Done, WhatsNewAction.Settings),
        )
        assertTrue("data-platform=\"win\"" in doc, doc)
        assertTrue("data-actions=\"done settings\"" in doc, doc)
        assertTrue("--sm-fg:#112233" in doc, "the app's theme, as a card gets it")
        assertTrue(doc.startsWith("<!doctype html>"))
    }

    @Test fun the_page_is_told_the_apps_language() {
        val page = "<html lang=\"en\"><head></head><body></body></html>"
        assertTrue("data-lang=\"tr\"" in whatsNewDocument(page, theme, ReleasePlatform.Mac, emptySet(), language = "tr"))
        assertTrue("data-lang=\"en\"" in whatsNewDocument(page, theme, ReleasePlatform.Mac, emptySet()), "English by default")
        val hostile = whatsNewDocument(page, theme, null, emptySet(), language = "x\"><script>")
        assertTrue("data-lang=\"xscript\"" in hostile && "<script>" !in hostile, "a tag can't break out")
    }

    @Test fun an_unknown_platform_says_none() {
        val doc = whatsNewDocument("<html><head></head><body></body></html>", theme, null, emptySet())
        assertTrue("data-platform=\"\"" in doc, doc)
    }

    @Test fun the_page_asks_for_actions_by_name_and_anything_else_is_ignored() {
        assertEquals(WhatsNewAction.Done, whatsNewAction(buildJsonObject { put("action", JsonPrimitive("done")) }))
        assertEquals(WhatsNewAction.ResumeSetting, whatsNewAction(buildJsonObject { put("action", JsonPrimitive("resume-setting")) }))
        assertEquals(WhatsNewAction.Browser, whatsNewAction(buildJsonObject { put("action", JsonPrimitive("browser")) }))
        assertEquals(WhatsNewAction.CardPrompt, whatsNewAction(buildJsonObject { put("action", JsonPrimitive("card")) }))
        assertEquals(WhatsNewAction.ChannelSettings, whatsNewAction(buildJsonObject { put("action", JsonPrimitive("channels")) }))
        assertNull(whatsNewAction(buildJsonObject { put("action", JsonPrimitive("format-disk")) }))
        assertNull(whatsNewAction(JsonPrimitive("done")))
    }

    @Test fun an_edition_gets_the_kit_where_it_asks_for_it() {
        assertEquals("<head><style>kit</style></head>", withKit("<head><!--whatsnew-kit--></head>", "<style>kit</style>"))
        assertEquals("<head></head>", withKit("<head></head>", "<style>kit</style>"), "a page that doesn't ask gets nothing")
    }

    @Test fun the_shipped_edition_carries_the_website_kit() = runTest {
        for (version in listOf("0.18.0", "0.18.6")) {
            val page = loadEdition(version)
            assertTrue("window.SupermuxSceneKit" in page, "the runner the kit scenes use")
            assertTrue("<!--whatsnew-kit-->" !in page)
        }
        // 0.18.6's scenes (#175), and the applet icons inlined: an edition loads from a data: URL and can fetch nothing
        val page = loadEdition("0.18.6")
        for (scene in listOf("wn-channels", "wn-channels-phone", "wn-agentbrowser", "wn-agentbrowser-phone", "wn-widgets3-android", "wn-widgets3-iphone", "wn-notify2", "wn-notify2-phone", "wn-expand", "wn-expand-phone")) assertTrue("'$scene'" in page, scene)
        assertTrue("SUPERMUX_APPLET_ICONS" in page)
    }

    @Test fun every_action_an_edition_asks_for_exists() = runTest {
        val asked = Regex("tryIt: \\['([a-z-]+)'").findAll(loadEdition("0.18.6")).map { it.groupValues[1] }.toSet()
        assertTrue(asked.isNotEmpty())
        for (id in asked) assertTrue(WhatsNewAction.entries.any { it.id == id }, "the page asks for '$id'")
    }

    @Test fun every_shipped_edition_is_bundled_and_names_its_own_version() = runTest {
        for (version in EDITIONS) {
            val edition = parseEdition(loadEdition(version))
            assertEquals(version, edition?.version, "files/whatsnew/$version.html")
            assertTrue(edition!!.chapters.isNotEmpty())
        }
    }
}

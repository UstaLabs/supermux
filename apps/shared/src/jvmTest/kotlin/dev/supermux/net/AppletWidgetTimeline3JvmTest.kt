package dev.supermux.net

import kotlinx.serialization.json.Json
import java.io.File
import kotlin.math.ceil
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The calendar fixture (spec §9): "Now: Standup" until 07:30Z, "Next: Design review" until 08:00Z, then the end. */
class AppletWidgetTimeline3JvmTest {
    private fun fixture(name: String): String {
        javaClass.getResourceAsStream("/widgets-v3/$name")?.use { return it.readBytes().decodeToString() }
        for (c in listOf("src/commonTest/resources", "shared/src/commonTest/resources", "apps/shared/src/commonTest/resources")) {
            val f = File("$c/widgets-v3/$name")
            if (f.exists()) return f.readText()
        }
        error("fixture $name not found (cwd=${File(".").absolutePath})")
    }

    private class Env(override val nowMs: Long) : W3Env {
        override val fontScale = 1.0
        override fun clock(ms: Long) = "13:00"
        override fun relative(ms: Long) = "soon" // i18n-ok: a test fake
        override fun measure(text: String, style: W3TextStyle, maxW: Double, lines: Int): W3TextSize {
            val natural = text.length * style.size * 0.6
            val used = if (lines <= 1) 1 else minOf(lines, maxOf(1, ceil(natural / maxW).toInt()))
            return W3TextSize(natural, used * style.size * 1.25, style.size)
        }
    }

    private fun texts(items: List<W3Item>): List<String> = items.flatMap {
        when (it) { is W3Group -> texts(it.items); is W3TextItem -> listOf(it.text); else -> emptyList() }
    }

    private val doc = W3Doc.parse(Json.parseToJsonElement(fixture("calendar.json")))!!
    private val t730 = 1_796_283_000_000L // 2026-12-03T07:30:00Z
    private val t800 = t730 + 30 * 60_000

    private fun shown(now: Long): List<String> = texts(w3Fit(doc.layout("large")!!, Env(now), 300.0, 300.0).items)

    // A "label" role is drawn in capitals.
    @Test fun the_calendar_shows_the_right_texts_at_each_moment() {
        assertEquals(listOf("Today", "NOW", "Standup", "soon"), shown(t730 - 1000))
        assertEquals(listOf("Today", "NEXT", "Design review"), shown(t730))
        assertEquals(listOf("Today", "Nothing else today"), shown(t800))
    }

    @Test fun the_next_change_walks_the_changes_list() {
        assertEquals(listOf(t730, t800), doc.changes)
        assertEquals(t730, w3NextChange(doc, t730 - 1000))
        assertEquals(t800, w3NextChange(doc, t730))
        assertNull(w3NextChange(doc, t800))
    }
}

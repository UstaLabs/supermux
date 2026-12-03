package dev.supermux.net

import kotlinx.serialization.json.Json
import kotlin.math.ceil
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppletWidgetDoc3Test {
    private val doc = Json.parseToJsonElement(
        """
        {"v":3,"title":"Issues","href":"/","label":"15 issues need you",
         "theme":{"accent":"#5b6ee1","surface":"plain"},
         "layouts":{
          "small":{"type":"col","gap":4,"children":[
            {"type":"row","gap":6,"children":[
              {"type":"icon","name":"tray","color":"accent","tint":"accent"},
              {"type":"text","text":"Issues","role":"headline","color":"accent"},
              {"type":"spacer"},
              {"type":"text","text":"2 min ago","role":"caption","color":"text3","priority":1}]},
            {"type":"spacer"},
            {"type":"text","text":"15","role":"display"},
            {"type":"future-node","x":1},
            {"type":"bar","thick":6,"legend":true,"segments":[
              {"value":13,"label":"to test","color":"warn"},{"value":1,"label":"question","color":"accent"},{"value":1,"label":"testing","color":"good"}]}]},
          "large":{"type":"col","children":[
            {"type":"list","rows":[
              {"lead":{"icon":"question"},"tag":"#7","title":"One","href":"/#7"},
              {"lead":{"avatar":"An","color":"accent"},"title":"Two","button":{"title":"Test","icon":"play","action":"start-testing","args":{"id":2}}},
              {"title":"Three","chip":{"text":"Ready","color":"good"}}],
             "more":"+{n} more","total":9},
            {"type":"chart","kind":"bars","values":[1,2,3],"highlight":"last","h":40,"priority":3},
            {"type":"draw","view":[300,64],"fit":"stretch","label":"Funnel","ops":[
              {"path":"M0 2 L100 9 C1 2 3 4 5 6 Z","fill":{"linear":[0,0,300,0],"stops":["accent","accent/0.35"]}},
              {"line":[100,0,100,64],"stroke":"surface","w":2},
              {"group":[{"circle":[1,2,3],"fill":"#ffffff"}],"matrix":[1,0,0,1,5,5],"opacity":0.7}]}]}
         }}
        """.trimIndent(),
    )

    @Test fun parses_nodes_and_skips_unknown_ones() {
        val d = W3Doc.parse(doc)!!
        assertEquals("Issues", d.title)
        assertEquals("15 issues need you", d.label)
        val small = d.layouts.getValue("small") as W3Node.Col
        assertEquals(4, small.children.size) // the unknown node is gone
        val header = small.children[0] as W3Node.Row
        assertEquals("center", header.align)
        assertTrue((header.children[0] as W3Node.Icon).c.tint)
        assertEquals(1.0, header.children[3].c.priority)
        val bar = small.children[3] as W3Node.Bar
        assertEquals("row", bar.legend)
        assertEquals(3, bar.segments.size)
        val list = (d.layouts.getValue("large") as W3Node.Col).children[0] as W3Node.ListN
        assertEquals("start-testing", list.rows[1].button!!.action)
        assertEquals("2", list.rows[1].button!!.args!!["id"].toString())
        assertEquals("good", list.rows[2].chip!!.color)
        assertEquals(9, list.total)
        val chart = (d.layouts.getValue("large") as W3Node.Col).children[1] as W3Node.Chart
        assertEquals(-1, chart.highlight)
        assertEquals(40.0, chart.c.h)
        val draw = (d.layouts.getValue("large") as W3Node.Col).children[2] as W3Node.Draw
        assertEquals(3, draw.ops.size)
        val fill = (draw.ops[0] as W3Op.Path).fill as W3Paint.Linear
        assertEquals(listOf(0.0 to "accent", 1.0 to "accent/0.35"), fill.stops)
        assertEquals(W3Paint.None, draw.ops[1].fill)
        assertEquals(listOf(1.0, 0.0, 0.0, 1.0, 5.0, 5.0), (draw.ops[2] as W3Op.Group).matrix)
    }

    @Test fun missing_layouts_fall_back_along_the_chain() {
        val d = W3Doc.parse(doc)!!
        assertEquals(d.layouts["small"], d.layout("slim"))
        assertEquals(d.layouts["small"], d.layout("medium"))
        assertEquals(d.layouts["large"], d.layout("tall"))
        assertEquals(d.layouts["large"], d.layout("xlarge"))
    }

    @Test fun not_a_v3_document_is_null() {
        assertNull(W3Doc.parse(null))
        assertNull(W3Doc.parse(Json.parseToJsonElement("""{"v":2,"layouts":{"small":[]}}""")))
        assertNull(W3Doc.parse(Json.parseToJsonElement("""{"v":3,"layouts":{"small":{"type":"nope"}}}""")))
        assertNull(W3Doc.parse(Json.parseToJsonElement("""[1,2]""")))
    }

    @Test fun size_classes_follow_the_spec_table() {
        assertEquals("slim", w3SizeClass(172.0, 84.0))
        assertEquals("slim", w3SizeClass(356.0, 119.9))
        assertEquals("small", w3SizeClass(172.0, 172.0))
        assertEquals("small", w3SizeClass(249.0, 200.0))
        assertEquals("medium", w3SizeClass(356.0, 172.0))
        assertEquals("tall", w3SizeClass(172.0, 356.0))
        assertEquals("large", w3SizeClass(356.0, 356.0))
        assertEquals("large", w3SizeClass(600.0, 400.0))
        assertEquals("xlarge", w3SizeClass(768.0, 382.0))
    }

    @Test fun path_data_parses_absolute_and_tolerates_relative() {
        assertEquals(
            listOf(W3PathCmd('M', listOf(0.0, 2.0)), W3PathCmd('L', listOf(100.0, 9.0)), W3PathCmd('C', listOf(1.0, 2.0, 3.0, 4.0, 5.0, 6.0)), W3PathCmd('Z', emptyList())),
            w3ParsePath("M0 2 L100 9 C1 2 3 4 5 6 Z"),
        )
        assertEquals(
            listOf(W3PathCmd('M', listOf(1.0, 1.0)), W3PathCmd('L', listOf(3.5, 1.0)), W3PathCmd('L', listOf(3.5, 0.5)), W3PathCmd('L', listOf(4.0, 0.0))),
            w3ParsePath("m1,1h2.5V.5l.5-.5"),
        )
        assertEquals(listOf(W3PathCmd('M', listOf(1.0, 2.0)), W3PathCmd('L', listOf(3.0, 4.0))), w3ParsePath("M1 2 3 4"))
    }

    /* ---------------- theme (expected values computed by the reference renderer, render.js makeTheme) ---------- */

    @Test fun colour_math_matches_the_reference() {
        assertEquals("#ebedf9", W3Color.mix("#f6f7fb", "#5b6ee1", 0.07))
        assertEquals(0.1881224994128397, W3Color.lum("#5b6ee1"), 1e-12)
        assertEquals(21.0, W3Color.contrast("#000000", "#ffffff"), 1e-9)
        assertEquals("#a68a00", W3Color.readable("#ffd400", "#ffffff", 3.0))
        assertEquals("#626aa6", W3Color.readable("#1f2a80", "#1a1b21", 3.0))
    }

    @Test fun android_themes_match_the_reference() {
        fun p(accent: String, surface: String, dark: Boolean, g: List<String>? = null) = W3Palette.of(W3Theme(accent, surface, g), dark, android = true)
        p("#5b6ee1", "plain", false).run {
            assertEquals(listOf("#ebedf9", "#141418", "#5b6ee1", "#ffffff", "#1f9d4c", "#d93b41", "#c36e00"), listOf(base, text, accent, onAccent, good, bad, warn))
        }
        p("#5b6ee1", "plain", true).run { assertEquals(listOf("#212334", "#ffffff", "#5b6ee1"), listOf(base, text, accent)) }
        p("#0f9d8a", "plain", false).run { assertEquals(listOf("#e6f1f3", "#0e9583", "#c36e00"), listOf(base, accent, warn)) }
        p("#e8505b", "tint", true).run { assertEquals(listOf("#412529", "#e8505b"), listOf(base, accent)) }
        p("#ffb347", "gradient", false, listOf("#211a45", "#4a2463")).run {
            assertEquals(listOf("#361f54", "#ffffff", "#ffb347", "#141418"), listOf(base, text, accent, onAccent))
            assertEquals("#211a45" to "#4a2463", gradient)
        }
        p("#ffb347", "gradient", true, listOf("#211a45", "#4a2463")).run { assertEquals("#26163b", base) }
        p("#ffd400", "accent", false).run { assertEquals(listOf("#ffd400", "#ffffff", "#141418", "#1a8541", "#ae6200"), listOf(base, accent, onAccent, good, warn)) }
        p("#ffd400", "accent", true).run { assertEquals(listOf("#8c7500", "#8ee99c", "#ffcbc8", "#ffce83"), listOf(base, good, bad, warn)) }
        p("#ffd400", "plain", false).run { assertEquals(listOf("#f7f5e9", "#a68a00", "#ffffff"), listOf(base, accent, onAccent)) }
        // iOS plain is white / #1c1c1e.
        assertEquals("#ffffff", W3Palette.of(W3Theme(), false, android = false).base)
        assertEquals("#1c1c1e", W3Palette.of(W3Theme(), true, android = false).base)
    }

    @Test fun paints_resolve_tokens_aliases_and_alpha() {
        val t = W3Palette.of(W3Theme("#5b6ee1", "plain"), false, android = true)
        assertEquals(0xFF5B6EE1L, t.argb("accent"))
        assertEquals(0xFF5B6EE1L, t.argb("info"))
        assertEquals(0x24_5B6EE1L, t.argb("accent/0.14")) // 0.14 · 255 = 35.7 → 36
        assertEquals(0x9E_141418L, t.argb("text2")) // .62 → 158
        assertEquals(0x61_141418L, t.argb("text3"))
        assertEquals(0x14_141418L, t.argb("fill"))
        assertEquals(0x1A_141418L, t.argb("sep"))
        assertEquals(0xFFEBEDF9L, t.argb("surface"))
        assertEquals(0xD9_FFFFFFL, t.argb("#ffffff/0.85"))
        assertEquals(0x29_5B6EE1L, t.argb("accent/0.16")) // circle behind an icon: paint + "/0.16"
        assertEquals(0L, t.argb("none"))
    }

    /* ---------------- fitting ---------- */

    @Test fun drop_order_is_ascending_priority_with_ties_to_the_later_node() {
        val d = W3Doc.parse(doc)!!
        val small = d.layouts.getValue("small")
        val bar = (small as W3Node.Col).children[3]
        val caption = (small.children[0] as W3Node.Row).children[3]
        // legend items at 2 - i·0.01, caption at 1, whole legend at 2.5
        assertEquals(
            listOf(W3Drop(caption.id), W3Drop(bar.id, W3Drop.LEGEND_ITEM + 2), W3Drop(bar.id, W3Drop.LEGEND_ITEM + 1), W3Drop(bar.id, W3Drop.LEGEND_ITEM), W3Drop(bar.id, W3Drop.LEGEND)),
            w3DropOrder(small, 144.0, 144.0, 0L),
        )
        // Hidden things and what's inside them are no longer candidates.
        assertEquals(listOf(W3Drop(caption.id)), w3DropOrder(small, 144.0, 144.0, 0L, setOf(W3Drop(bar.id, W3Drop.LEGEND))))
        val large = d.layouts.getValue("large") as W3Node.Col
        val list = large.children[0]
        val chart = large.children[1]
        // Rows (5 + (3 - i)·0.001; row 0 never) come after the chart (3); the last row first.
        assertEquals(listOf(W3Drop(chart.id), W3Drop(list.id, 2), W3Drop(list.id, 1)), w3DropOrder(large, 300.0, 300.0, 0L))
    }

    /** Every character is 0.6 em wide; a line is 1.25 em tall. */
    private class FakeEnv : W3Env {
        override val fontScale = 1.0
        override val nowMs = 0L
        override fun clock(ms: Long) = "13:00"
        override fun relative(ms: Long) = "in 2 hours" // i18n-ok: a test fake
        override fun measure(text: String, style: W3TextStyle, maxW: Double, lines: Int): W3TextSize {
            val natural = text.length * style.size * 0.6
            val used = if (lines <= 1) 1 else minOf(lines, maxOf(1, ceil(natural / maxW).toInt()))
            return W3TextSize(natural, used * style.size * 1.25, style.size)
        }
    }

    @Test fun fitting_drops_the_least_important_first_and_counts_hidden_rows() {
        val d = W3Doc.parse(doc)!!
        val large = d.layouts.getValue("large")
        // Roomy: nothing dropped, "+6 more" (9 total, 3 shown).
        val roomy = w3Fit(large, FakeEnv(), 300.0, 400.0)
        assertEquals(emptySet(), roomy.hidden)
        assertTrue(roomy.overflow <= 1)
        assertNotNull(allText(roomy.items).firstOrNull { it == "+6 more" })
        // Tight: the chart goes first, then the last rows.
        val tight = w3Fit(large, FakeEnv(), 300.0, 120.0)
        val chart = (large as W3Node.Col).children[1]
        assertTrue(W3Drop(chart.id) in tight.hidden)
        assertTrue(tight.overflow <= 1, "overflow ${tight.overflow}")
        val more = allText(tight.items).firstOrNull { it.endsWith("more") }
        assertTrue(more == null || more == "+${9 - (3 - tight.hidden.count { it.node == large.children[0].id })} more")
    }

    @Test fun a_cut_heading_counts_as_overflow() {
        val d = W3Doc.parse(doc)!!
        val small = d.layouts.getValue("small")
        // 120 wide: the header's caption ("2 min ago", priority 1) is dropped so "Issues" isn't cut; the legend items go.
        val r = w3Fit(small, FakeEnv(), 120.0, 144.0)
        val caption = ((small as W3Node.Col).children[0] as W3Node.Row).children[3]
        assertTrue(W3Drop(caption.id) in r.hidden || r.overflow <= 1)
        assertTrue(r.overflow <= 1, "overflow ${r.overflow}")
    }

    private val timed = Json.parseToJsonElement(
        """
        {"v":3,"layouts":{"small":{"type":"col","children":[
          {"type":"text","text":"A","when":{"until":"2026-12-03T07:30:00Z"}},
          {"type":"text","text":"B","when":{"from":"2026-12-03T07:30:00.000Z","until":"2026-12-03T08:00:00.000Z","minW":10}},
          {"type":"text","text":"C","when":{"from":"2026-12-03T08:00:00Z"}}]}},
         "changes":["2026-12-03T08:00:00.000Z","2026-12-03T07:30:00.000Z"]}
        """.trimIndent(),
    )

    @Test fun when_from_until_is_a_half_open_span() {
        val d = W3Doc.parse(timed)!!
        val t730 = 1_796_283_000_000L // 2026-12-03T07:30:00Z
        val t800 = t730 + 30 * 60_000
        val b = (d.layouts.getValue("small") as W3Node.Col).children[1].c.whenC!!
        assertEquals(t730, b.fromMs)
        assertEquals(t800, b.untilMs)
        assertTrue(!b.ok(100.0, 100.0, t730 - 1))
        assertTrue(b.ok(100.0, 100.0, t730))
        assertTrue(b.ok(100.0, 100.0, t800 - 1))
        assertTrue(!b.ok(100.0, 100.0, t800))
        assertTrue(!b.ok(5.0, 100.0, t730)) // the size condition still holds
        assertEquals(listOf(t730, t800), d.changes)
    }

    @Test fun next_change_is_the_first_one_after_now() {
        val d = W3Doc.parse(timed)!!
        val t730 = 1_796_283_000_000L
        val t800 = t730 + 30 * 60_000
        assertEquals(t730, w3NextChange(d, t730 - 1))
        assertEquals(t800, w3NextChange(d, t730))
        assertEquals(t800, w3NextChange(d, t800 - 1))
        assertNull(w3NextChange(d, t800))
        assertNull(w3NextChange(W3Doc.parse(doc)!!, 0L)) // no time conditions: nothing ahead
    }

    @Test fun without_a_changes_list_the_times_come_from_the_nodes() {
        val o = Json.parseToJsonElement(timed.toString().replace(Regex(""","changes":\[[^\]]*\]"""), ""))
        val d = W3Doc.parse(o)!!
        assertEquals(listOf(1_796_283_000_000L, 1_796_284_800_000L), d.changes)
    }

    private fun allText(items: List<W3Item>): List<String> = items.flatMap {
        when (it) { is W3Group -> allText(it.items); is W3TextItem -> listOf(it.text); else -> emptyList() }
    }
}

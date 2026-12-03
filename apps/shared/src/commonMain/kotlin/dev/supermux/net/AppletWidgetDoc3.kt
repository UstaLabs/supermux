// Applet widgets v3 (docs/applets/widgets-v3.md): the widget document as phones receive it (GET /applets widgetDoc3,
// copied into the snapshot as WidgetApplet.widget3), read by hand so a node type or field a newer broker adds is
// skipped instead of failing the widget. Also the theme math (spec §4), the size classes (§2) and the order in which
// nodes are dropped when a widget doesn't fit (§5). The layout and fitting live in AppletWidgetLayout3.kt.
package dev.supermux.net

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlin.math.pow
import kotlin.math.roundToInt

/* ---------------------------------------------------------------- the document ---------- */

data class W3Theme(val accent: String = W3_DEFAULT_ACCENT, val surface: String = "plain", val gradient: List<String>? = null)

const val W3_DEFAULT_ACCENT = "#5b6ee1"

data class W3Doc(
    val title: String,
    val href: String?,
    val label: String?,
    val theme: W3Theme,
    val layouts: Map<String, W3Node>,
    /** The moments (epoch ms, ascending) when some `when.from`/`until` flips (spec §9); empty when nothing does. */
    val changes: List<Long> = emptyList(),
) {
    /** The layout a widget of class [cls] draws: its own, else the nearest given one (the broker fills all six). */
    fun layout(cls: String): W3Node? =
        (W3_LAYOUT_CHAIN[cls].orEmpty() + W3_SIZE_CLASSES).firstNotNullOfOrNull { layouts[it] }

    companion object {
        /** The document in [json], or null when it isn't a v3 widget document. Never throws. */
        fun parse(json: JsonElement?): W3Doc? = runCatching { W3Parser().doc(json) }.getOrNull()
    }
}

val W3_SIZE_CLASSES = listOf("slim", "small", "medium", "tall", "large", "xlarge")
private val W3_LAYOUT_CHAIN = mapOf(
    "slim" to listOf("slim", "small", "medium"), "small" to listOf("small", "medium"), "medium" to listOf("medium", "small"),
    "tall" to listOf("tall", "large", "small"), "large" to listOf("large", "medium"), "xlarge" to listOf("xlarge", "large", "medium"),
)

/** The size class of a widget [w]×[h] (pt/dp, the whole widget), spec §2. */
fun w3SizeClass(w: Double, h: Double): String = when {
    h < 120 -> "slim"
    h <= 200 -> if (w < 250) "small" else "medium"
    w < 250 -> "tall"
    w > 600 -> "xlarge"
    else -> "large"
}

/** The padding around a layout on Android (spec §2): 14, or 0 when its root bleeds. */
fun w3AndroidPadding(root: W3Node?): Double = if (root?.c?.bleed == true) 0.0 else 14.0

/** A node's `when`: the content box sizes (spec §3) and the time span `from ≤ now < until` (epoch ms, spec §9). */
data class W3When(
    val minW: Double?, val maxW: Double?, val minH: Double?, val maxH: Double?,
    val fromMs: Long? = null, val untilMs: Long? = null,
) {
    fun ok(w: Double, h: Double, nowMs: Long): Boolean =
        !((minW != null && w < minW) || (maxW != null && w > maxW) || (minH != null && h < minH) || (maxH != null && h > maxH)) &&
            (fromMs == null || nowMs >= fromMs) && (untilMs == null || nowMs < untilMs)
}

/** The first time after [nowMs] at which [doc] looks different by itself (spec §9), or null when nothing is ahead. */
fun w3NextChange(doc: W3Doc, nowMs: Long): Long? = doc.changes.firstOrNull { it > nowMs }

data class W3Border(val color: String, val w: Double)

/** The fields every node may carry (spec §3). */
data class W3Common(
    val priority: Double? = null,
    val whenC: W3When? = null,
    val tint: Boolean = false,
    /** [vertical, horizontal]. */
    val pad: Pair<Double, Double>? = null,
    val bg: String? = null,
    val radius: Double? = null,
    val border: W3Border? = null,
    val opacity: Double? = null,
    val grow: Boolean = false,
    val w: Double? = null,
    val h: Double? = null,
    val self: String? = null,
    val label: String? = null,
    val href: String? = null,
    val action: String? = null,
    val args: JsonObject? = null,
    val bleed: Boolean = false,
)

/** A tap that runs an applet action ([action] + [args]). */
data class W3ButtonRef(val title: String?, val icon: String?, val action: String, val args: JsonObject?, val style: String)

data class W3Run(val text: String, val role: String?, val color: String?, val weight: Int?)
data class W3Time(val toMs: Long, val style: String)
data class W3Segment(val value: Double, val label: String, val color: String)

data class W3Lead(val icon: String? = null, val avatar: String? = null, val time: String? = null, val dot: String? = null, val color: String? = null)
data class W3Row(
    val lead: W3Lead?, val tag: String?, val title: String, val sub: String?, val subColor: String?,
    val value: String?, val valueIcon: String?, val valueColor: String?, val chip: W3Node.Chip?, val button: W3ButtonRef?, val href: String?,
)

/** Every node; [id] is its place in document order (pre-order), which breaks priority ties when fitting. */
sealed class W3Node {
    abstract val id: Int
    abstract val c: W3Common

    data class Col(override val id: Int, override val c: W3Common, val children: List<W3Node>, val gap: Double, val align: String, val justify: String?) : W3Node()
    data class Row(override val id: Int, override val c: W3Common, val children: List<W3Node>, val gap: Double, val align: String, val justify: String?) : W3Node()
    data class Stack(override val id: Int, override val c: W3Common, val children: List<W3Node>, val align: String) : W3Node()
    data class Spacer(override val id: Int, override val c: W3Common, val size: Double?) : W3Node()
    data class Divider(override val id: Int, override val c: W3Common) : W3Node()
    data class Text(
        override val id: Int, override val c: W3Common,
        val text: String?, val runs: List<W3Run>?, val time: W3Time?,
        val role: String?, val color: String?, val weight: Int?, val size: Double?, val lines: Int?, val align: String?,
    ) : W3Node()
    /** [circle]: null (none), "" (the icon's own colour) or a paint. */
    data class Icon(override val id: Int, override val c: W3Common, val name: String, val size: Double, val color: String?, val circle: String?) : W3Node()
    data class Chip(override val id: Int, override val c: W3Common, val text: String, val icon: String?, val color: String) : W3Node()
    /** [legend]: null, "row" or "stack". */
    data class Bar(override val id: Int, override val c: W3Common, val segments: List<W3Segment>, val total: Double?, val thick: Double, val legend: String?) : W3Node()
    data class Gauge(
        override val id: Int, override val c: W3Common,
        val value: Double, val text: String?, val sub: String?, val icon: String?, val size: Double, val stroke: Double, val color: String,
    ) : W3Node()
    /** [highlight]: null, -1 (the last) or an index. */
    data class Chart(
        override val id: Int, override val c: W3Common,
        val kind: String, val values: List<Double>, val labels: List<String>?, val highlight: Int?, val goal: Double?, val color: String,
    ) : W3Node()
    data class ListN(
        override val id: Int, override val c: W3Common,
        val rows: List<W3Row>, val lines: Int, val subs: Boolean, val dense: Boolean, val dividers: Boolean, val gap: Double,
        val more: String?, val total: Int?,
    ) : W3Node()
    data class Button(override val id: Int, override val c: W3Common, val ref: W3ButtonRef) : W3Node()
    data class Toggle(override val id: Int, override val c: W3Common, val title: String, val on: Boolean, val action: String, val args: JsonObject?) : W3Node()
    data class Draw(
        override val id: Int, override val c: W3Common,
        val view: Pair<Double, Double>, val origin: Pair<Double, Double>, val fit: String, val ops: List<W3Op>, val fill: Boolean,
    ) : W3Node()
    data class Image(override val id: Int, override val c: W3Common, val src: String, val fit: String?) : W3Node()
}

/* ---------------------------------------------------------------- draw ops ---------- */

sealed class W3Paint {
    data object None : W3Paint()
    data class Solid(val paint: String) : W3Paint()
    data class Linear(val x1: Double, val y1: Double, val x2: Double, val y2: Double, val stops: List<Pair<Double, String>>) : W3Paint()
    data class Radial(val cx: Double, val cy: Double, val r: Double, val stops: List<Pair<Double, String>>) : W3Paint()
}

data class W3Stroke(val paint: W3Paint, val w: Double, val cap: String, val join: String, val dash: List<Double>?)

/** One path command: [op] is M, L, C or Z with absolute coordinates. */
data class W3PathCmd(val op: Char, val p: List<Double>)

sealed class W3Op {
    abstract val fill: W3Paint
    abstract val stroke: W3Stroke?
    abstract val opacity: Double?

    data class Path(val d: List<W3PathCmd>, override val fill: W3Paint, override val stroke: W3Stroke?, override val opacity: Double?) : W3Op()
    data class Rect(val x: Double, val y: Double, val w: Double, val h: Double, val r: Double, override val fill: W3Paint, override val stroke: W3Stroke?, override val opacity: Double?) : W3Op()
    data class Circle(val cx: Double, val cy: Double, val r: Double, override val fill: W3Paint, override val stroke: W3Stroke?, override val opacity: Double?) : W3Op()
    data class Line(val x1: Double, val y1: Double, val x2: Double, val y2: Double, override val fill: W3Paint, override val stroke: W3Stroke?, override val opacity: Double?) : W3Op()
    data class Text(
        val text: String, val x: Double, val y: Double, val size: Double, val weight: Int, val anchor: String,
        override val fill: W3Paint, override val stroke: W3Stroke?, override val opacity: Double?,
    ) : W3Op()
    data class Group(val ops: List<W3Op>, val matrix: List<Double>?, val clip: List<W3PathCmd>?, override val opacity: Double?) : W3Op() {
        override val fill: W3Paint get() = W3Paint.None
        override val stroke: W3Stroke? get() = null
    }
}

/**
 * Path data as the broker normalizes it (absolute M, L, C, Z). Tolerant beyond that: relative m/l/c, H/V/h/v and
 * implicit repeats are understood; any other command ends the path where it stands.
 */
fun w3ParsePath(d: String): List<W3PathCmd> {
    val out = ArrayList<W3PathCmd>()
    var i = 0
    val n = d.length
    fun skip() { while (i < n && (d[i].isWhitespace() || d[i] == ',')) i++ }
    fun number(): Double? {
        skip()
        val start = i
        if (i < n && (d[i] == '-' || d[i] == '+')) i++
        var dot = false
        while (i < n && (d[i].isDigit() || (d[i] == '.' && !dot))) { if (d[i] == '.') dot = true; i++ }
        if (i < n && (d[i] == 'e' || d[i] == 'E')) { i++; if (i < n && (d[i] == '-' || d[i] == '+')) i++; while (i < n && d[i].isDigit()) i++ }
        if (i == start || (i == start + 1 && !d[start].isDigit())) { i = start; return null }
        return d.substring(start, i).toDoubleOrNull()
    }
    var x = 0.0; var y = 0.0; var sx = 0.0; var sy = 0.0
    var cmd = ' '
    while (true) {
        skip()
        if (i >= n) break
        val ch = d[i]
        if (ch.isLetter()) { cmd = ch; i++ } else if (cmd == ' ') break
        val rel = cmd.isLowerCase()
        when (cmd.uppercaseChar()) {
            'Z' -> { out += W3PathCmd('Z', emptyList()); x = sx; y = sy; cmd = ' '; skip(); if (i < n && !d[i].isLetter()) break }
            'M', 'L' -> {
                val a = number() ?: break; val b = number() ?: break
                x = if (rel) x + a else a; y = if (rel) y + b else b
                val op = cmd.uppercaseChar()
                out += W3PathCmd(op, listOf(x, y))
                if (op == 'M') { sx = x; sy = y; cmd = if (rel) 'l' else 'L' }
            }
            'H' -> { val a = number() ?: break; x = if (rel) x + a else a; out += W3PathCmd('L', listOf(x, y)) }
            'V' -> { val a = number() ?: break; y = if (rel) y + a else a; out += W3PathCmd('L', listOf(x, y)) }
            'C' -> {
                val v = DoubleArray(6)
                var ok = true
                for (k in 0 until 6) { v[k] = number() ?: run { ok = false; 0.0 }; if (!ok) break }
                if (!ok) break
                if (rel) for (k in 0 until 6) v[k] += if (k % 2 == 0) x else y
                out += W3PathCmd('C', v.toList())
                x = v[4]; y = v[5]
            }
            else -> break
        }
    }
    return out
}

/* ---------------------------------------------------------------- theme (spec §4) ---------- */

object W3Color {
    /** [r, g, b] 0…255 of "#rrggbb" or "#rgb" (anything else is black). */
    fun rgb(c: String): IntArray {
        var s = c.removePrefix("#")
        if (s.length == 3) s = s.map { "$it$it" }.joinToString("")
        if (s.length < 6) return intArrayOf(0, 0, 0)
        return IntArray(3) { s.substring(it * 2, it * 2 + 2).toIntOrNull(16) ?: 0 }
    }

    private fun jsRound(v: Double): Int = kotlin.math.floor(v + 0.5).toInt()
    fun hex(r: Double, g: Double, b: Double): String =
        "#" + listOf(r, g, b).joinToString("") { jsRound(it.coerceIn(0.0, 255.0)).toString(16).padStart(2, '0') }

    fun mix(a: String, b: String, t: Double): String {
        val x = rgb(a); val y = rgb(b)
        return hex(x[0] + (y[0] - x[0]) * t, x[1] + (y[1] - x[1]) * t, x[2] + (y[2] - x[2]) * t)
    }

    fun lum(c: String): Double {
        val v = rgb(c).map { val s = it / 255.0; if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4) }
        return 0.2126 * v[0] + 0.7152 * v[1] + 0.0722 * v[2]
    }

    fun contrast(a: String, b: String): Double {
        val x = lum(a); val y = lum(b)
        return (maxOf(x, y) + 0.05) / (minOf(x, y) + 0.05)
    }

    /** [c] mixed toward white (dark [bg]) or black in 5% steps until its contrast with [bg] reaches [min]. */
    fun readable(c: String, bg: String, min: Double = 3.0): String {
        val to = if (lum(bg) < 0.4) "#ffffff" else "#000000"
        var out = c
        var t = 0.05
        while (t <= 1 && contrast(out, bg) < min) { out = mix(c, to, t); t += 0.05 }
        return out
    }
}

/** The colours a document draws with in one look (light or dark). */
data class W3Palette(
    val dark: Boolean,
    val base: String,
    /** The background's two gradient colours (160°), or null for a flat [base]. */
    val gradient: Pair<String, String>?,
    val text: String,
    val accent: String,
    val onAccent: String,
    val good: String,
    val bad: String,
    val warn: String,
) {
    /** [paint] (a token or #hex, with optional /alpha suffixes) as 0xAARRGGBB. */
    fun argb(paint: String?): Long {
        if (paint.isNullOrBlank()) return 0
        val parts = paint.trim().split('/') // platform-ok: url (a colour's /alpha, not a path)
        var alpha = parts.drop(1).fold(1.0) { a, s -> a * (s.trim().toDoubleOrNull() ?: 1.0) }
        var name = parts[0].trim()
        when (name) {
            "text2" -> { alpha *= 0.62; name = "text" }
            "text3" -> { alpha *= 0.38; name = "text" }
            "fill" -> { alpha *= 0.08; name = "text" }
            "sep" -> { alpha *= 0.10; name = "text" }
        }
        if (name == "none" || name == "transparent") return 0
        val hex = when {
            name.startsWith("#") -> name.take(7)
            else -> when (name) {
                "accent", "info" -> accent; "text" -> text; "good" -> good; "bad" -> bad; "warn" -> warn
                "surface", "base" -> base; "onAccent" -> onAccent
                else -> text
            }
        }
        val c = W3Color.rgb(hex)
        val a = (alpha.coerceIn(0.0, 1.0) * 255).roundToInt()
        return (a.toLong() shl 24) or (c[0].toLong() shl 16) or (c[1].toLong() shl 8) or c[2].toLong()
    }

    companion object {
        /** Spec §4, for [android] (the plain surface mixes the accent in) or iOS. */
        fun of(theme: W3Theme, dark: Boolean, android: Boolean): W3Palette {
            val accent0 = theme.accent.takeIf { Regex("#[0-9a-fA-F]{6}").matches(it) } ?: W3_DEFAULT_ACCENT
            var base = if (android) (if (dark) W3Color.mix("#1a1b21", accent0, 0.1) else W3Color.mix("#f6f7fb", accent0, 0.07))
            else (if (dark) "#1c1c1e" else "#ffffff")
            var gradient: Pair<String, String>? = null
            when (theme.surface) {
                "tint" -> base = if (dark) W3Color.mix("#1c1c1e", accent0, 0.18) else W3Color.mix("#ffffff", accent0, 0.1)
                "accent" -> base = if (dark) W3Color.mix(accent0, "#000000", 0.45) else accent0
                "gradient" -> {
                    val g = theme.gradient?.takeIf { it.size >= 2 } ?: listOf(accent0, W3Color.mix(accent0, "#000000", 0.5))
                    val gs = if (dark) g.map { W3Color.mix(it, "#000000", 0.3) } else g
                    base = W3Color.mix(gs[0], gs[1], 0.5)
                    gradient = gs[0] to gs[1]
                }
            }
            val onDark = W3Color.lum(base) < 0.33
            val accent = if (theme.surface == "accent") "#ffffff" else W3Color.readable(accent0, base, 3.0)
            fun tone(l: String, d: String) = W3Color.readable(if (onDark) d else l, base, 3.0)
            return W3Palette(
                dark = dark, base = base, gradient = gradient,
                text = if (onDark) "#ffffff" else "#141418",
                accent = accent,
                onAccent = if (W3Color.lum(accent) > 0.45) "#141418" else "#ffffff",
                good = tone("#1f9d4c", "#32d74b"), bad = tone("#d93b41", "#ff6961"), warn = tone("#d97a00", "#ffb340"),
            )
        }
    }
}

/* ---------------------------------------------------------------- text roles ---------- */

data class W3Role(val size: Double, val weight: Int, val color: String? = null, val upper: Boolean = false, val mono: Boolean = false, val tracking: Double = 0.0)

val W3_ROLES: Map<String, W3Role> = mapOf(
    "display" to W3Role(40.0, 700, tracking = -1.0),
    "big" to W3Role(26.0, 700, tracking = -0.5),
    "title" to W3Role(15.0, 600),
    "headline" to W3Role(13.0, 600),
    "body" to W3Role(13.0, 400),
    "sub" to W3Role(12.0, 400, "text2"),
    "caption" to W3Role(11.0, 500, "text2"),
    "label" to W3Role(10.5, 650, "text2", upper = true, tracking = 0.4),
    "mono" to W3Role(11.5, 600, mono = true),
)

/** Roles whose single-line text may not be cut: a cut one counts as overflow (spec §5). */
val W3_UNCUT_ROLES = setOf("display", "big", "title", "headline", "label")

/** The icon names of spec §7 (an unknown name draws sparkle). */
val W3_ICONS = listOf(
    "tray", "question", "flask", "play", "check", "clock", "eye", "heart", "film", "briefcase", "send", "x", "bolt", "bike",
    "mountain", "flame", "calendar", "up", "down", "chevron", "sparkle", "timer", "star", "bell", "person", "chart", "dot",
)

/* ---------------------------------------------------------------- fitting order (spec §5) ---------- */

/**
 * Something the fitting may hide: a node ([sub] = NODE), a list row ([sub] = its index), a bar's legend item
 * ([sub] = LEGEND_ITEM + index) or a bar's whole legend ([sub] = LEGEND).
 */
data class W3Drop(val node: Int, val sub: Int = NODE) {
    companion object {
        const val NODE = -1
        const val LEGEND = -2
        const val LEGEND_ITEM = 1_000_000
    }
}

/**
 * The droppable things visible in [root] at content box [w]×[h] with [hidden] already hidden, in the order they are
 * tried: ascending priority, ties to the later one in document order.
 */
fun w3DropOrder(root: W3Node, w: Double, h: Double, nowMs: Long, hidden: Set<W3Drop> = emptySet()): List<W3Drop> {
    data class Cand(val d: W3Drop, val pri: Double, val order: Int)
    val out = ArrayList<Cand>()
    var order = 0
    fun walk(n: W3Node) {
        val wc = n.c.whenC
        if (wc != null && !wc.ok(w, h, nowMs)) return
        val self = W3Drop(n.id)
        if (self in hidden) return
        n.c.priority?.let { out += Cand(self, it, order++) }
        when (n) {
            is W3Node.Col -> n.children.forEach(::walk)
            is W3Node.Row -> n.children.forEach(::walk)
            is W3Node.Stack -> n.children.forEach(::walk)
            is W3Node.Bar -> if (n.legend != null) {
                val base = n.c.priority ?: 2.0
                val lg = W3Drop(n.id, W3Drop.LEGEND)
                if (lg !in hidden) {
                    out += Cand(lg, base + 0.5, order++)
                    n.segments.indices.forEach { i ->
                        val it = W3Drop(n.id, W3Drop.LEGEND_ITEM + i)
                        if (it !in hidden) out += Cand(it, base - i * 0.01, order++)
                    }
                }
            }
            is W3Node.ListN -> {
                val base = n.c.priority ?: 5.0
                n.rows.indices.forEach { i ->
                    val r = W3Drop(n.id, i)
                    if (i > 0 && r !in hidden) out += Cand(r, base + (n.rows.size - i) * 0.001, order++)
                }
            }
            else -> {}
        }
    }
    walk(root)
    return out.sortedWith(compareBy<Cand> { it.pri }.thenByDescending { it.order }).map { it.d }
}

/* ---------------------------------------------------------------- the parser ---------- */

private class W3Parser {
    private var nextId = 0
    /** Every `when.from`/`until` seen, for a document without a `changes` list (pre-normalization). */
    private val times = mutableSetOf<Long>()

    fun doc(json: JsonElement?): W3Doc? {
        val o = json as? JsonObject ?: return null
        if (o.num("v")?.toInt() != 3) return null
        val th = o["theme"] as? JsonObject
        val theme = W3Theme(
            accent = th?.str("accent")?.takeIf { Regex("#[0-9a-fA-F]{6}").matches(it) } ?: W3_DEFAULT_ACCENT,
            surface = th?.str("surface")?.takeIf { it in setOf("plain", "tint", "accent", "gradient") } ?: "plain",
            gradient = (th?.get("gradient") as? JsonArray)?.mapNotNull { it.prim() }?.takeIf { it.size >= 2 },
        )
        val layouts = LinkedHashMap<String, W3Node>()
        val ls = o["layouts"] as? JsonObject
        for (k in W3_SIZE_CLASSES) node(ls?.get(k))?.let { layouts[k] = it }
        // A pre-normalization document may give a single "body".
        if (layouts.isEmpty()) node(o["body"])?.let { b -> W3_SIZE_CLASSES.forEach { layouts[it] = b } }
        if (layouts.isEmpty()) return null
        val changes = (o["changes"] as? JsonArray)?.mapNotNull { e -> e.prim()?.let { dev.supermux.chat.parseIso8601Millis(it) } }?.sorted()
            ?: times.sorted()
        return W3Doc(o.str("title") ?: "", o.str("href"), o.str("label"), theme, layouts, changes)
    }

    private fun common(o: JsonObject): W3Common {
        val pad = when (val p = o["pad"]) {
            is JsonPrimitive -> p.doubleOrNull?.let { it to it }
            is JsonArray -> {
                val v = p.mapNotNull { (it as? JsonPrimitive)?.doubleOrNull }
                if (v.isEmpty()) null else v[0] to (v.getOrNull(1) ?: v[0])
            }
            else -> null
        }
        val wh = o["when"] as? JsonObject
        val border = (o["border"] as? JsonObject)?.let { W3Border(it.str("color") ?: "sep", it.num("w") ?: 1.0) }
        return W3Common(
            priority = o.num("priority"),
            whenC = wh?.let {
                val from = it.str("from")?.let { t -> dev.supermux.chat.parseIso8601Millis(t) }?.also { t -> times += t }
                val until = it.str("until")?.let { t -> dev.supermux.chat.parseIso8601Millis(t) }?.also { t -> times += t }
                W3When(it.num("minW"), it.num("maxW"), it.num("minH"), it.num("maxH"), from, until)
            },
            tint = o.str("tint") == "accent",
            pad = pad, bg = o.str("bg"), radius = o.num("radius"), border = border, opacity = o.num("opacity"),
            grow = o.bool("grow") == true, w = o.num("w"), h = o.num("h"),
            self = o.str("self"), label = o.str("label"), href = o.str("href"), action = o.str("action"),
            args = o["args"] as? JsonObject, bleed = o.bool("bleed") == true,
        )
    }

    private fun children(o: JsonObject): List<W3Node> = (o["children"] as? JsonArray)?.mapNotNull { node(it) }.orEmpty()

    fun node(e: JsonElement?): W3Node? {
        if (e is JsonPrimitive && e.isString) return W3Node.Text(nextId++, W3Common(), e.content, null, null, null, null, null, null, null, null)
        val o = e as? JsonObject ?: return null
        val id = nextId++
        val c = common(o)
        return when (o.str("type")) {
            "col" -> W3Node.Col(id, c, children(o), o.num("gap") ?: 0.0, o.str("align") ?: "stretch", o.str("justify"))
            "row" -> W3Node.Row(id, c, children(o), o.num("gap") ?: 0.0, o.str("align") ?: "center", o.str("justify"))
            "stack" -> W3Node.Stack(id, c, children(o), o.str("align") ?: "stretch")
            "spacer" -> W3Node.Spacer(id, c, o.num("size"))
            "divider" -> W3Node.Divider(id, c)
            "text" -> {
                val runs = (o["runs"] as? JsonArray)?.mapNotNull { r ->
                    (r as? JsonObject)?.let { W3Run(it.str("text") ?: return@let null, it.str("role"), it.str("color"), it.num("weight")?.toInt()) }
                }
                val time = (o["time"] as? JsonObject)?.let { t ->
                    t.str("to")?.let { dev.supermux.chat.parseIso8601Millis(it) }?.let { W3Time(it, t.str("style") ?: "relative") }
                }
                val text = o.str("text")
                if (text == null && runs.isNullOrEmpty() && time == null) return null
                W3Node.Text(id, c, text, runs?.takeIf { it.isNotEmpty() }, time, o.str("role"), o.str("color"), o.num("weight")?.toInt(), o.num("size"), o.num("lines")?.toInt()?.coerceAtLeast(1), o.str("align"))
            }
            "icon" -> W3Node.Icon(
                id, c, o.str("name") ?: "sparkle", o.num("size") ?: 14.0, o.str("color"),
                when (val ci = o["circle"]) { is JsonPrimitive -> if (ci.isString) ci.content else if (ci.booleanOrNull == true) "" else null; else -> null },
            )
            "chip" -> chip(o, id, c)
            "bar" -> W3Node.Bar(
                id, c,
                (o["segments"] as? JsonArray)?.mapNotNull { s ->
                    (s as? JsonObject)?.let { W3Segment(it.num("value") ?: 0.0, it.str("label") ?: "", it.str("color") ?: "accent") }
                }.orEmpty(),
                o.num("total"), o.num("thick") ?: 6.0,
                when (val l = o["legend"]) { is JsonPrimitive -> if (l.content == "stack") "stack" else if (l.booleanOrNull == true) "row" else null; else -> null },
            )
            "gauge" -> W3Node.Gauge(
                id, c, (o.num("value") ?: 0.0).coerceIn(0.0, 1.0), o.str("text"), o.str("sub"), o.str("icon"),
                o.num("size") ?: 54.0, o.num("stroke") ?: 6.0, o.str("color") ?: "accent",
            )
            "chart" -> W3Node.Chart(
                id, c, o.str("kind") ?: "bars",
                (o["values"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.doubleOrNull }.orEmpty().takeIf { it.isNotEmpty() } ?: return null,
                (o["labels"] as? JsonArray)?.map { it.prim() ?: "" },
                when (val h = o["highlight"]) { is JsonPrimitive -> if (h.content == "last") -1 else h.doubleOrNull?.toInt(); else -> null },
                o.num("goal"), o.str("color") ?: "accent",
            )
            "list" -> W3Node.ListN(
                id, c, (o["rows"] as? JsonArray)?.mapNotNull { row(it) }.orEmpty(),
                o.num("lines")?.toInt()?.coerceAtLeast(1) ?: 1, o.bool("subs") != false, o.bool("dense") == true, o.bool("dividers") != false,
                o.num("gap") ?: 0.0, o.str("more"), o.num("total")?.toInt(),
            )
            "button" -> W3Node.Button(id, c, buttonRef(o) ?: return null)
            "toggle" -> W3Node.Toggle(id, c, o.str("title") ?: "", o.bool("on") == true, o.str("action") ?: return null, o["args"] as? JsonObject)
            "draw" -> {
                val view = (o["view"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.doubleOrNull }?.takeIf { it.size >= 2 && it[0] > 0 && it[1] > 0 } ?: return null
                val origin = (o["origin"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.doubleOrNull }?.takeIf { it.size >= 2 }
                W3Node.Draw(id, c, view[0] to view[1], (origin?.get(0) ?: 0.0) to (origin?.get(1) ?: 0.0), o.str("fit") ?: "contain", ops(o["ops"]), o.bool("fill") == true)
            }
            "image" -> W3Node.Image(id, c, o.str("src") ?: return null, o.str("fit"))
            else -> null
        }
    }

    private fun chip(o: JsonObject, id: Int, c: W3Common): W3Node.Chip? =
        W3Node.Chip(id, c, o.str("text") ?: return null, o.str("icon"), o.str("color") ?: "accent")

    private fun buttonRef(o: JsonObject): W3ButtonRef? =
        W3ButtonRef(o.str("title"), o.str("icon"), o.str("action") ?: return null, o["args"] as? JsonObject, o.str("style") ?: "tint")

    private fun row(e: JsonElement): W3Row? {
        val o = e as? JsonObject ?: return null
        val l = o["lead"] as? JsonObject
        return W3Row(
            lead = l?.let { W3Lead(it.str("icon"), it.str("avatar"), it.str("time"), it.str("dot"), it.str("color")) },
            tag = o.str("tag"), title = o.str("title") ?: return null, sub = o.str("sub"), subColor = o.str("subColor"),
            value = o.str("value"), valueIcon = o.str("valueIcon"), valueColor = o.str("valueColor"),
            chip = (o["chip"] as? JsonObject)?.let { chip(it, nextId++, W3Common()) },
            button = (o["button"] as? JsonObject)?.let { buttonRef(it) },
            href = o.str("href"),
        )
    }

    private fun paint(e: JsonElement?): W3Paint? = when (e) {
        null -> null
        is JsonPrimitive -> if (e.content == "none") W3Paint.None else W3Paint.Solid(e.content)
        is JsonObject -> {
            val raw = (e["stops"] as? JsonArray).orEmpty()
            val stops = raw.mapIndexedNotNull { i, s ->
                when (s) {
                    is JsonArray -> (s.getOrNull(0) as? JsonPrimitive)?.doubleOrNull?.let { off -> s.getOrNull(1)?.prim()?.let { off to it } }
                    is JsonPrimitive -> (if (raw.size > 1) i.toDouble() / (raw.size - 1) else 0.0) to s.content
                    else -> null
                }
            }
            val lin = (e["linear"] as? JsonArray)?.nums()
            val rad = (e["radial"] as? JsonArray)?.nums()
            when {
                stops.isEmpty() -> null
                lin != null && lin.size >= 4 -> W3Paint.Linear(lin[0], lin[1], lin[2], lin[3], stops)
                rad != null && rad.size >= 3 -> W3Paint.Radial(rad[0], rad[1], rad[2], stops)
                else -> W3Paint.Solid(stops[0].second)
            }
        }
        else -> null
    }

    fun ops(e: JsonElement?): List<W3Op> = (e as? JsonArray)?.mapNotNull { op(it) }.orEmpty()

    private fun op(e: JsonElement): W3Op? {
        val o = e as? JsonObject ?: return null
        val strokeP = paint(o["stroke"])
        val stroke = strokeP?.let {
            W3Stroke(it, o.num("w") ?: 1.0, o.str("cap") ?: "round", o.str("join") ?: "round", (o["dash"] as? JsonArray)?.nums()?.takeIf { d -> d.isNotEmpty() })
        }
        val fill = paint(o["fill"]) ?: if (stroke != null) W3Paint.None else W3Paint.Solid("text")
        val op = o.num("opacity")
        fun arr(k: String, n: Int) = (o[k] as? JsonArray)?.nums()?.takeIf { it.size >= n }
        return when {
            o["path"] != null -> W3Op.Path(w3ParsePath(o.str("path") ?: return null), fill, stroke, op)
            o["rect"] != null -> arr("rect", 4)?.let { W3Op.Rect(it[0], it[1], it[2], it[3], o.num("r") ?: 0.0, fill, stroke, op) }
            o["circle"] != null -> arr("circle", 3)?.let { W3Op.Circle(it[0], it[1], it[2], fill, stroke, op) }
            o["line"] != null -> arr("line", 4)?.let { W3Op.Line(it[0], it[1], it[2], it[3], W3Paint.None, stroke ?: W3Stroke(W3Paint.Solid("text"), 1.0, "round", "round", null), op) }
            o["text"] != null -> arr("at", 2)?.let { W3Op.Text(o.str("text") ?: "", it[0], it[1], o.num("size") ?: 10.0, o.num("weight")?.toInt() ?: 600, o.str("anchor") ?: "start", fill, stroke, op) }
            o["group"] != null -> W3Op.Group(ops(o["group"]), arr("matrix", 6), o.str("clip")?.let(::w3ParsePath), op)
            else -> null
        }
    }
}

private fun JsonElement.prim(): String? = (this as? JsonPrimitive)?.contentOrNull
private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.num(k: String): Double? = (this[k] as? JsonPrimitive)?.doubleOrNull
private fun JsonObject.bool(k: String): Boolean? = (this[k] as? JsonPrimitive)?.booleanOrNull
private fun JsonArray.nums(): List<Double> = mapNotNull { (it as? JsonPrimitive)?.doubleOrNull }

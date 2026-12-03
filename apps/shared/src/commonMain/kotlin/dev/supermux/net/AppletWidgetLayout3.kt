// Applet widgets v3: the layout of one size (spec §3) and the fitting by priority (spec §5), as the reference renderer
// (the web prototype's flexbox) does it, computed here so a renderer that can't measure (Glance) can still fit. The
// result is a display list: boxes with exact positions in dp, text, icons, fills and drawn layers. Text is measured
// by the platform ([W3Env]); everything else is fixed geometry.
package dev.supermux.net

import kotlinx.serialization.json.JsonObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** A text's look, resolved from its role: [size] in sp (it scales with the font size), [weight] 100…900. */
data class W3TextStyle(val size: Double, val weight: Int, val mono: Boolean = false, val tracking: Double = 0.0)

/** A text measured: [natural] is its one-line width, [h] its height in the lines it got, [baseline] the first line's. */
data class W3TextSize(val natural: Double, val h: Double, val baseline: Double)

/** What the layout needs from the platform. */
interface W3Env {
    /** The font scale (text sizes are sp; a few texts, like a gauge's, keep a fixed dp size). */
    val fontScale: Double
    val nowMs: Long
    /** [text] in [style], wrapped at [maxW] dp into at most [lines] lines (one line: no wrap, cut with an ellipsis). */
    fun measure(text: String, style: W3TextStyle, maxW: Double, lines: Int): W3TextSize
    /** A wall-clock time ("13:00") in the phone's own format. */
    fun clock(ms: Long): String
    /** How far [ms] is from now, in the phone's own language ("in 2 hours", "5 minutes ago"). */
    fun relative(ms: Long): String
}

/** A tap that runs the applet's widget action. */
data class W3Tap(val action: String, val args: JsonObject?)

/** One thing to draw, at [x], [y] in its parent group, [w]×[h] dp. */
sealed class W3Item {
    abstract val x: Double
    abstract val y: Double
    abstract val w: Double
    abstract val h: Double
    abstract fun at(dx: Double, dy: Double): W3Item
}

/** A box of items (positions relative to it) with a background, a clip, a tap or a label. */
data class W3Group(
    override val x: Double, override val y: Double, override val w: Double, override val h: Double,
    val items: List<W3Item>,
    val bg: String? = null, val radius: Double? = null, val border: W3Border? = null, val opacity: Double? = null,
    val href: String? = null, val tap: W3Tap? = null, val label: String? = null,
) : W3Item() { override fun at(dx: Double, dy: Double) = copy(x = x + dx, y = y + dy) }

/** A filled rectangle; a [radius] of half the short side is a circle or pill. [ring] > 0 draws only an outline that wide. */
data class W3Fill(
    override val x: Double, override val y: Double, override val w: Double, override val h: Double,
    val paint: String, val radius: Double = 0.0, val ring: Double = 0.0,
) : W3Item() { override fun at(dx: Double, dy: Double) = copy(x = x + dx, y = y + dy) }

/** Text; [spans] (text, paint) colour parts of it (same style). */
data class W3TextItem(
    override val x: Double, override val y: Double, override val w: Double, override val h: Double,
    val text: String, val style: W3TextStyle, val color: String, val lines: Int, val align: String? = null,
    val strike: Boolean = false, val spans: List<Pair<String, String>>? = null,
) : W3Item() { override fun at(dx: Double, dy: Double) = copy(x = x + dx, y = y + dy) }

data class W3IconItem(
    override val x: Double, override val y: Double, override val w: Double, override val h: Double,
    val name: String, val color: String,
) : W3Item() { override fun at(dx: Double, dy: Double) = copy(x = x + dx, y = y + dy) }

/** A drawn layer: a bar's track, a gauge's ring, a chart's plot or a drawing, painted by the platform at this size. */
data class W3CanvasItem(
    override val x: Double, override val y: Double, override val w: Double, override val h: Double,
    val node: W3Node, val label: String?,
) : W3Item() { override fun at(dx: Double, dy: Double) = copy(x = x + dx, y = y + dy) }

/** One size laid out: [items] in the content box, what was hidden to fit, and how much still overflows. */
data class W3Result(val items: List<W3Item>, val hidden: Set<W3Drop>, val overflow: Double)

/**
 * Lays out [root] in a content box [w]×[h] dp and fits it (spec §5): while it overflows, hides the first droppable
 * node (in [w3DropOrder]) whose removal reduces the overflow.
 */
fun w3Fit(root: W3Node, env: W3Env, w: Double, h: Double): W3Result {
    val hidden = LinkedHashSet<W3Drop>()
    var res = W3Layout(env, w, h, hidden, W3Layout.MORE_PLACEHOLDER).run(root)
    var guard = 0
    while (res.overflow > 1 && guard++ < 60) {
        val before = res.overflow
        var found = false
        for (c in w3DropOrder(root, w, h, env.nowMs, hidden)) {
            val trial = W3Layout(env, w, h, hidden + c, W3Layout.MORE_PLACEHOLDER).run(root)
            if (trial.overflow < before) { hidden += c; res = trial; found = true; break }
        }
        if (!found) break
    }
    var final = W3Layout(env, w, h, hidden, W3Layout.MORE_SHOW).run(root)
    if (final.overflow > 1) final = W3Layout(env, w, h, hidden, W3Layout.MORE_OMIT).run(root)
    return final.copy(hidden = hidden.toSet())
}

/** Lays out one variant: [hidden] hidden; [more] says how a list's "+n more" line is drawn. */
class W3Layout(private val env: W3Env, private val W: Double, private val H: Double, private val hidden: Set<W3Drop>, private val more: Int) {
    companion object {
        const val MORE_PLACEHOLDER = 0
        const val MORE_SHOW = 1
        const val MORE_OMIT = 2
        private val BODY = W3_ROLES.getValue("body")
        private val CAPTION = W3_ROLES.getValue("caption")
    }

    private class L(val h: Double, val items: List<W3Item>, val extR: Double, val extB: Double, val cut: Double)

    private val cache = HashMap<Triple<String, W3TextStyle, Pair<Double, Int>>, W3TextSize>()
    private fun measure(text: String, style: W3TextStyle, maxW: Double = 1e5, lines: Int = 1): W3TextSize =
        cache.getOrPut(Triple(text, style, (if (lines == 1) 1e5 else maxW) to lines)) { env.measure(text, style, if (lines == 1) 1e5 else maxW, lines) }

    fun run(root: W3Node): W3Result {
        if (!vis(root)) return W3Result(emptyList(), hidden, 0.0)
        val l = node(root, W, H)
        val over = max(0.0, l.extB - H) + max(0.0, l.extR - W) + l.cut
        return W3Result(l.items, hidden, over)
    }

    private fun vis(n: W3Node) = (n.c.whenC?.ok(W, H, env.nowMs) ?: true) && W3Drop(n.id) !in hidden

    private fun inset(n: W3Node): Pair<Double, Double> {
        val b = n.c.border?.w ?: 0.0
        val p = n.c.pad
        return ((p?.first ?: 0.0) + b) to ((p?.second ?: 0.0) + b)
    }

    private fun style(role: W3Role, size: Double? = null, weight: Int? = null) =
        W3TextStyle(size ?: role.size, weight ?: role.weight, role.mono, role.tracking)

    /* ------------------------------------------------------------ intrinsic widths ---------- */

    private fun intrinsicW(n: W3Node): Double {
        n.c.w?.let { return it }
        val ph = inset(n).second
        val inner = when (n) {
            is W3Node.Col -> n.children.filter(::vis).maxOfOrNull(::intrinsicW) ?: 0.0
            is W3Node.Row -> n.children.filter(::vis).let { k -> k.sumOf(::basisInRow) + n.gap * max(0, k.size - 1) }
            is W3Node.Stack -> n.children.filter { vis(it) && !(it is W3Node.Draw && it.fill) }.maxOfOrNull(::intrinsicW) ?: 0.0
            is W3Node.Spacer -> n.size ?: 0.0
            is W3Node.Divider -> 0.0
            is W3Node.Text -> textNatural(n)
            is W3Node.Icon -> iconBox(n)
            is W3Node.Chip -> chipW(n)
            is W3Node.Bar -> legend(n, 1e5).second
            is W3Node.Gauge -> n.size
            is W3Node.Chart, is W3Node.Draw, is W3Node.Image -> 0.0
            is W3Node.ListN -> n.rows.maxOfOrNull { rowIntrinsic(n, it) } ?: 0.0
            is W3Node.Button -> buttonW(n.ref, compact = false, showText = true)
            is W3Node.Toggle -> 26 + measure(n.title, style(BODY)).natural
        }
        return inner + 2 * ph
    }

    private fun basisInRow(k: W3Node): Double = when {
        k.c.w != null -> k.c.w!!
        k is W3Node.Spacer -> k.size ?: 0.0
        k.c.grow -> 0.0
        k is W3Node.Divider -> 1.0
        else -> intrinsicW(k)
    }

    /* ------------------------------------------------------------ a node ---------- */

    /** [n] at width [w]; [h] its height when the parent decides it (else its own). */
    private fun node(n: W3Node, w: Double, h: Double?): L {
        val (pv, ph) = inset(n)
        val innerW = max(0.0, w - 2 * ph)
        val innerH = h?.let { max(0.0, it - 2 * pv) }
        val c = content(n, innerW, innerH)
        val outH = h ?: (c.h + 2 * pv)
        val shifted = if (pv == 0.0 && ph == 0.0) c.items else c.items.map { it.at(ph, pv) }
        val cc = n.c
        val needGroup = cc.bg != null || cc.radius != null || cc.border != null || (cc.opacity != null && cc.opacity < 1) ||
            cc.href != null || cc.action != null || cc.label != null
        val clip = cc.radius != null
        val extR = if (clip) w else max(w, ph + c.extR)
        val extB = if (clip) outH else max(outH, pv + c.extB)
        if (!needGroup) return L(outH, shifted, extR, extB, c.cut)
        val g = W3Group(
            0.0, 0.0, w, outH, shifted, cc.bg, cc.radius, cc.border, cc.opacity, cc.href,
            cc.action?.let { W3Tap(it, cc.args) }, cc.label,
        )
        return L(outH, listOf(g), extR, extB, c.cut)
    }

    private fun content(n: W3Node, w: Double, h: Double?): L = when (n) {
        is W3Node.Col -> col(n, w, h)
        is W3Node.Row -> row(n, w, h)
        is W3Node.Stack -> stack(n, w, h)
        is W3Node.Spacer -> L(h ?: n.size ?: 0.0, emptyList(), 0.0, 0.0, 0.0)
        is W3Node.Divider -> L(h ?: 1.0, listOf(W3Fill(0.0, 0.0, w, 1.0, "sep")), w, 1.0, 0.0)
        is W3Node.Text -> text(n, w, h)
        is W3Node.Icon -> icon(n)
        is W3Node.Chip -> chip(n, w)
        is W3Node.Bar -> bar(n, w)
        is W3Node.Gauge -> gauge(n)
        is W3Node.Chart -> chart(n, w, h ?: 44.0)
        is W3Node.Draw -> {
            val dh = h ?: (w * n.view.second / n.view.first)
            L(dh, listOf(W3CanvasItem(0.0, 0.0, w, dh, n, n.c.label)), w, dh, 0.0)
        }
        is W3Node.Image -> {
            val ih = h ?: 0.0
            L(ih, if (ih > 0) listOf(W3Fill(0.0, 0.0, w, ih, "fill", n.c.radius ?: 0.0)) else emptyList(), w, ih, 0.0)
        }
        is W3Node.ListN -> list(n, w, h)
        is W3Node.Button -> button(n.ref, w, compact = false, showText = true, h)
        is W3Node.Toggle -> toggle(n, w)
    }

    /* ------------------------------------------------------------ layout ---------- */

    private fun isFlex(k: W3Node) = (k is W3Node.Spacer && k.size == null) || k.c.grow

    private fun col(n: W3Node.Col, W: Double, H: Double?): L {
        val kids = n.children.filter(::vis)
        if (kids.isEmpty()) return L(H ?: 0.0, emptyList(), 0.0, 0.0, 0.0)
        val gaps = n.gap * (kids.size - 1)
        val cw = DoubleArray(kids.size)
        val cx = DoubleArray(kids.size)
        val laid = arrayOfNulls<L>(kids.size)
        val hs = DoubleArray(kids.size)
        var sum = 0.0
        var flexCount = 0
        kids.forEachIndexed { i, k ->
            val self = k.c.self ?: if (k is W3Node.Chip) "center" else n.align
            cw[i] = k.c.w ?: if (self == "stretch") W else min(intrinsicW(k), W)
            cx[i] = when (self) { "center" -> (W - cw[i]) / 2; "end" -> W - cw[i]; else -> 0.0 }
            when {
                k.c.h != null -> { laid[i] = node(k, cw[i], k.c.h); hs[i] = k.c.h!!; sum += hs[i] }
                isFlex(k) && H != null -> flexCount++
                k is W3Node.Spacer -> { hs[i] = k.size ?: 0.0; sum += hs[i] }
                else -> { laid[i] = node(k, cw[i], null); hs[i] = laid[i]!!.h; sum += hs[i] }
            }
        }
        var y0 = 0.0
        var between = 0.0
        if (H != null) {
            val free = H - sum - gaps
            if (flexCount > 0) {
                val share = max(0.0, free) / flexCount
                kids.forEachIndexed { i, k -> if (isFlex(k) && k.c.h == null) { hs[i] = share; if (k !is W3Node.Spacer) laid[i] = node(k, cw[i], share) } }
            } else if (free > 0) when (n.justify) {
                "center" -> y0 = free / 2
                "end" -> y0 = free
                "between" -> if (kids.size > 1) between = free / (kids.size - 1)
            }
        }
        val items = ArrayList<W3Item>()
        var extR = 0.0; var extB = 0.0; var cut = 0.0
        var y = y0
        kids.forEachIndexed { i, _ ->
            laid[i]?.let { l ->
                l.items.mapTo(items) { it.at(cx[i], y) }
                extR = max(extR, cx[i] + l.extR); extB = max(extB, y + l.extB); cut += l.cut
            }
            y += hs[i] + n.gap + between
        }
        val contentH = H ?: (y - n.gap - between)
        return L(contentH, items, extR, max(extB, y - n.gap - between), cut)
    }

    private fun row(n: W3Node.Row, W: Double, H: Double?): L {
        val kids = n.children.filter(::vis)
        if (kids.isEmpty()) return L(H ?: 0.0, emptyList(), 0.0, 0.0, 0.0)
        val gaps = n.gap * (kids.size - 1)
        val ws = DoubleArray(kids.size) { basisInRow(kids[it]) }
        val flex = kids.map { it.c.w == null && isFlex(it) }
        val shrinks = kids.map { it.c.w == null && !isFlex(it) && it !is W3Node.Spacer && it !is W3Node.Icon && it !is W3Node.Gauge && it !is W3Node.Chip && it !is W3Node.Button }
        val free = W - ws.sum() - gaps
        val flexCount = flex.count { it }
        var x0 = 0.0
        var between = 0.0
        if (free >= 0) {
            if (flexCount > 0) kids.indices.forEach { if (flex[it]) ws[it] = free / flexCount }
            else when (n.justify) {
                "center" -> x0 = free / 2
                "end" -> x0 = free
                "between" -> if (kids.size > 1) between = free / (kids.size - 1)
            }
        } else {
            val s = kids.indices.filter { shrinks[it] }.sumOf { ws[it] }
            if (s > 0) kids.indices.forEach { if (shrinks[it]) ws[it] = max(0.0, ws[it] + free * ws[it] / s) }
        }
        val laid = arrayOfNulls<L>(kids.size)
        val hs = DoubleArray(kids.size)
        kids.forEachIndexed { i, k ->
            if (k is W3Node.Spacer) return@forEachIndexed
            laid[i] = node(k, ws[i], k.c.h)
            hs[i] = laid[i]!!.h
        }
        val rowH = H ?: (hs.maxOrNull() ?: 0.0)
        val items = ArrayList<W3Item>()
        var extR = 0.0; var extB = 0.0; var cut = 0.0
        var x = x0
        kids.forEachIndexed { i, k ->
            val self = k.c.self ?: n.align
            var l = laid[i]
            if (l != null && self == "stretch" && k.c.h == null && abs(l.h - rowH) > 0.01) l = node(k, ws[i], rowH)
            if (l != null) {
                val y = when (self) { "center" -> (rowH - l.h) / 2; "end" -> rowH - l.h; else -> 0.0 }
                l.items.mapTo(items) { it.at(x, y) }
                extR = max(extR, x + l.extR); extB = max(extB, y + l.extB); cut += l.cut
            }
            x += ws[i] + n.gap + between
        }
        return L(rowH, items, max(extR, x - n.gap - between), extB, cut)
    }

    private fun stack(n: W3Node.Stack, W: Double, H: Double?): L {
        val kids = n.children.filter(::vis)
        val isFill = { k: W3Node -> k is W3Node.Draw && k.fill }
        val center = n.align == "center"
        val natural = kids.associateWith { k ->
            if (isFill(k)) null else node(k, k.c.w ?: if (center) min(intrinsicW(k), W) else W, k.c.h)
        }
        val sh = H ?: (natural.values.filterNotNull().maxOfOrNull { it.h } ?: 0.0)
        val items = ArrayList<W3Item>()
        var extR = 0.0; var extB = 0.0; var cut = 0.0
        for (k in kids) {
            val kw = k.c.w ?: if (center && !isFill(k)) min(intrinsicW(k), W) else W
            val l = when {
                isFill(k) -> node(k, W, sh)
                center -> natural[k]!!
                k.c.h != null -> natural[k]!!
                else -> node(k, kw, sh)
            }
            val x = if (center) (W - kw) / 2 else 0.0
            val y = if (center) (sh - l.h) / 2 else 0.0
            l.items.mapTo(items) { it.at(x, y) }
            extR = max(extR, x + l.extR); extB = max(extB, y + l.extB); cut += l.cut
        }
        return L(sh, items, extR, extB, cut)
    }

    /* ------------------------------------------------------------ content ---------- */

    private fun fmtTime(t: W3Time): String {
        val d = (t.toMs - env.nowMs) / 1000
        val s = abs(d)
        val hh = s / 3600
        val mm = (s / 60) % 60
        return when (t.style) {
            "clock" -> env.clock(t.toMs)
            "timer" -> "$hh:${mm.toString().padStart(2, '0')}:${(s % 60).toString().padStart(2, '0')}"
            else -> env.relative(t.toMs)
        }
    }

    private fun textRole(n: W3Node.Text) = W3_ROLES[n.role] ?: BODY

    private fun textString(n: W3Node.Text): String {
        val s = n.text ?: n.time?.let(::fmtTime) ?: ""
        return if (textRole(n).upper) s.uppercase() else s
    }

    private fun textNatural(n: W3Node.Text): Double =
        if (n.runs != null) runs(n).sumOf { it.third.natural }
        else measure(textString(n), style(textRole(n), n.size, n.weight)).natural

    /** Each run: its text, style + colour, and size. */
    private fun runs(n: W3Node.Text): List<Triple<String, Pair<W3TextStyle, String>, W3TextSize>> {
        val parent = textRole(n)
        return n.runs!!.map { r ->
            val rr = r.role?.let { W3_ROLES[it] }
            val st: W3TextStyle
            val color: String
            if (rr != null) {
                st = style(rr, null, r.weight)
                color = r.color ?: rr.color ?: "text"
            } else {
                st = style(parent, n.size, r.weight ?: n.weight)
                color = r.color ?: n.color ?: parent.color ?: "text"
            }
            val t = if ((rr ?: parent).upper) r.text.uppercase() else r.text
            Triple(t, st to color, measure(t, st))
        }
    }

    private fun text(n: W3Node.Text, W: Double, H: Double?): L {
        val role = textRole(n)
        val uncut = n.lines == null && n.role in W3_UNCUT_ROLES
        if (n.runs != null) {
            val rs = runs(n)
            val base = rs.maxOf { it.third.baseline }
            val total = rs.sumOf { it.third.natural }
            var x = when (n.align) { "center" -> max(0.0, (W - total) / 2); "end" -> max(0.0, W - total); else -> 0.0 }
            var hMax = 0.0
            val items = ArrayList<W3Item>()
            for ((t, sc, m) in rs) {
                val y = base - m.baseline
                hMax = max(hMax, y + m.h)
                val rw = min(m.natural, W - x)
                if (rw >= 4) items += W3TextItem(x, y, rw, m.h, t, sc.first, sc.second, 1)
                x += m.natural
            }
            val cut = if (uncut && total > W + 0.5) total - W else 0.0
            val th = H ?: hMax
            return L(th, items, W, hMax, cut)
        }
        val s = textString(n)
        val st = style(role, n.size, n.weight)
        val lines = n.lines ?: 1
        val m = measure(s, st, W, lines)
        val color = n.color ?: role.color ?: "text"
        val cut = if (uncut && m.natural > W + 0.5) m.natural - W else 0.0
        val th = H ?: m.h
        return L(th, listOf(W3TextItem(0.0, 0.0, W, m.h, s, st, color, lines, n.align)), W, m.h, cut)
    }

    private fun iconBox(n: W3Node.Icon) = if (n.circle != null) n.size + 12 else n.size

    private fun icon(n: W3Node.Icon): L {
        val color = n.color ?: "text2"
        if (n.circle == null) return L(n.size, listOf(W3IconItem(0.0, 0.0, n.size, n.size, n.name, color)), n.size, n.size, 0.0)
        val d = n.size + 12
        val circle = (n.circle.ifEmpty { n.color ?: "accent" }) + "/0.16"
        return L(d, listOf(W3Fill(0.0, 0.0, d, d, circle, d / 2), W3IconItem(6.0, 6.0, n.size, n.size, n.name, color)), d, d, 0.0)
    }

    private val chipStyle get() = style(CAPTION, null, 650)

    private fun chipW(n: W3Node.Chip): Double = 14 + (if (n.icon != null) 14.0 else 0.0) + measure(n.text, chipStyle).natural

    private fun chip(n: W3Node.Chip, W: Double): L {
        val m = measure(n.text, chipStyle)
        val h = max(m.h, 11.0) + 4
        val w = min(chipW(n), W)
        val items = ArrayList<W3Item>()
        items += W3Fill(0.0, 0.0, w, h, n.color + "/0.14", h / 2)
        var x = 7.0
        if (n.icon != null) { items += W3IconItem(x, (h - 11) / 2, 11.0, 11.0, n.icon, n.color); x += 14 }
        items += W3TextItem(x, (h - m.h) / 2, max(0.0, w - x - 7), m.h, n.text, chipStyle, n.color, 1)
        return L(h, items, w, h, 0.0)
    }

    private fun fmtNum(v: Double): String = if (v == kotlin.math.floor(v) && abs(v) < 1e15) v.toLong().toString() else v.toString()

    /** The legend's items (laid out from x = 0) and its width. */
    private fun legend(n: W3Node.Bar, W: Double): Pair<L?, Double> {
        if (n.legend == null || W3Drop(n.id, W3Drop.LEGEND) in hidden) return null to 0.0
        val vs = style(CAPTION, null, 700)
        val ls = style(CAPTION)
        val items = ArrayList<W3Item>()
        val stack = n.legend == "stack"
        var x = 0.0; var y = 0.0; var widest = 0.0; var lineH = 0.0; var count = 0
        n.segments.forEachIndexed { i, s ->
            if (W3Drop(n.id, W3Drop.LEGEND_ITEM + i) in hidden) return@forEachIndexed
            val v = fmtNum(s.value)
            val mv = measure(v, vs); val ml = measure(s.label, ls)
            val ih = max(mv.h, ml.h)
            val iw = 7 + 4 + mv.natural + 4 + ml.natural
            if (stack) { if (count > 0) y += 3 } else if (count > 0) x += 10
            items += W3Fill(x, y + (ih - 7) / 2, 7.0, 7.0, s.color, 3.5)
            items += W3TextItem(x + 11, y + (ih - mv.h) / 2, mv.natural, mv.h, v, vs, "text", 1)
            items += W3TextItem(x + 15 + mv.natural, y + (ih - ml.h) / 2, ml.natural, ml.h, s.label, ls, CAPTION.color!!, 1)
            if (stack) { widest = max(widest, iw); y += ih } else { x += iw; lineH = max(lineH, ih) }
            count++
        }
        val w = if (stack) widest else x
        val h = if (stack) y else lineH
        return L(h, items, w, h, 0.0) to w
    }

    private fun bar(n: W3Node.Bar, W: Double): L {
        val items = ArrayList<W3Item>()
        items += W3CanvasItem(0.0, 0.0, W, n.thick, n, n.c.label)
        val (lg, _) = legend(n, W)
        if (lg == null) return L(n.thick, items, W, n.thick, 0.0)
        val y = n.thick + 7
        lg.items.mapTo(items) { it.at(0.0, y) }
        return L(y + lg.h, items, max(W, lg.extR), y + lg.h, 0.0)
    }

    private fun gauge(n: W3Node.Gauge): L {
        val s = n.size
        val items = ArrayList<W3Item>()
        items += W3CanvasItem(0.0, 0.0, s, s, n, n.c.label ?: listOfNotNull(n.text, n.sub).joinToString(" ").ifEmpty { null })
        val mid = ArrayList<Pair<Double, (Double) -> W3Item>>()
        if (n.icon != null) { val isz = s * 0.26; mid += isz to { y -> W3IconItem((s - isz) / 2, y, isz, isz, n.icon, n.color) } }
        if (n.text != null) {
            val st = W3TextStyle(s * 0.27 / env.fontScale, 700)
            val m = measure(n.text, st)
            mid += m.h to { y -> W3TextItem(0.0, y, s, m.h, n.text, st, "text", 1, "center") }
        }
        if (n.sub != null) {
            val st = style(CAPTION, max(8.0, s * 0.15) / env.fontScale)
            val m = measure(n.sub, st)
            mid += m.h to { y -> W3TextItem(0.0, y, s, m.h, n.sub, st, CAPTION.color!!, 1, "center") }
        }
        var y = (s - mid.sumOf { it.first }) / 2
        for ((h, f) in mid) { items += f(y); y += h }
        return L(s, items, s, s, 0.0)
    }

    private fun chart(n: W3Node.Chart, W: Double, H: Double): L {
        val labels = n.labels
        val labelH = if (labels != null) 13 * env.fontScale else 0.0
        val plotH = max(0.0, H - labelH)
        val items = ArrayList<W3Item>()
        items += W3CanvasItem(0.0, 0.0, W, plotH, n, n.c.label)
        if (labels != null && labels.isNotEmpty()) {
            val st = W3TextStyle(9.0, 600)
            labels.forEachIndexed { i, t ->
                if (t.isEmpty()) return@forEachIndexed
                val m = measure(t, st)
                val bars = n.kind == "bars"
                val cx = if (bars) (i + 0.5) * (W / labels.size) else if (labels.size > 1) i.toDouble() / (labels.size - 1) * W else 0.0
                val anchor = if (bars) "middle" else if (i == 0) "start" else if (i == labels.size - 1) "end" else "middle"
                val x = when (anchor) { "start" -> cx; "end" -> cx - m.natural; else -> cx - m.natural / 2 }.coerceIn(0.0, max(0.0, W - m.natural))
                items += W3TextItem(x, plotH + labelH - 1 - m.baseline, m.natural, m.h, t, st, "text3", 1)
            }
        }
        return L(H, items, W, H, 0.0)
    }

    private fun buttonW(ref: W3ButtonRef, compact: Boolean, showText: Boolean): Double {
        val text = ref.title?.takeIf { showText }
        val padH = if (compact && !showText) 8.0 else 10.0
        var w = 2 * padH + (if (ref.icon != null) 11.0 else 0.0) + (if (ref.icon != null && text != null) 4.0 else 0.0) +
            (text?.let { measure(it, chipStyle).natural } ?: 0.0)
        if (compact) w = max(w, 30.0)
        return w
    }

    private fun button(ref: W3ButtonRef, W: Double, compact: Boolean, showText: Boolean, H: Double?): L {
        val text = ref.title?.takeIf { showText }
        val m = text?.let { measure(it, chipStyle) }
        var h = max(m?.h ?: 0.0, 11.0) + 10
        if (compact) h = max(h, 26.0)
        h = H ?: h
        val fg = if (ref.style == "fill") "onAccent" else "accent"
        val bg = when (ref.style) { "fill" -> "accent"; "plain" -> null; else -> "accent/0.14" }
        val contentW = buttonW(ref, compact, showText) - 2 * (if (compact && !showText) 8.0 else 10.0)
        var x = max(0.0, (W - contentW) / 2)
        val items = ArrayList<W3Item>()
        if (ref.icon != null) { items += W3IconItem(x, (h - 11) / 2, 11.0, 11.0, ref.icon, fg); x += 11 + (if (text != null) 4 else 0) }
        if (text != null && m != null) items += W3TextItem(x, (h - m.h) / 2, max(0.0, min(m.natural, W - x)), m.h, text, chipStyle, fg, 1)
        val g = W3Group(0.0, 0.0, W, h, items, bg, h / 2, tap = W3Tap(ref.action, ref.args), label = ref.title ?: ref.action)
        return L(h, listOf(g), W, h, 0.0)
    }

    private fun toggle(n: W3Node.Toggle, W: Double): L {
        val st = style(BODY)
        val m = measure(n.title, st)
        val h = max(18.0, m.h)
        val items = ArrayList<W3Item>()
        val by = (h - 18) / 2
        if (n.on) {
            items += W3Fill(0.0, by, 18.0, 18.0, "accent", 9.0)
            items += W3IconItem(3.5, by + 3.5, 11.0, 11.0, "check", "onAccent")
        } else items += W3Fill(0.0, by, 18.0, 18.0, "text3", 9.0, ring = 1.5)
        items += W3TextItem(26.0, (h - m.h) / 2, max(0.0, W - 26), m.h, n.title, st, if (n.on) "text2" else "text", 1, strike = n.on)
        val g = W3Group(0.0, 0.0, W, h, items, tap = W3Tap(n.action, n.args), label = n.title)
        return L(h, listOf(g), W, h, 0.0)
    }

    /* ------------------------------------------------------------ lists ---------- */

    private fun leadW(l: W3Lead?): Double = when {
        l == null -> 0.0
        l.icon != null -> 25.0
        l.time != null -> 40.0
        l.avatar != null -> 26.0
        l.dot != null -> 8.0
        else -> 0.0
    }

    private val valueStyle get() = W3TextStyle(13.0, 600)

    private fun valueW(r: W3Row) = r.value?.let { (if (r.valueIcon != null) 14.0 else 0.0) + measure(it, valueStyle).natural } ?: 0.0

    private fun rowIntrinsic(n: W3Node.ListN, r: W3Row): Double {
        val title = (r.tag?.let { "$it " } ?: "") + r.title
        val mid = max(measure(title, style(BODY, null, 500)).natural, r.sub?.takeIf { n.subs }?.let { measure(it, style(CAPTION)).natural } ?: 0.0)
        val parts = listOf(leadW(r.lead), mid, valueW(r), r.chip?.let(::chipW) ?: 0.0, r.button?.let { buttonW(it, true, true) } ?: 0.0)
        return parts.sum() + 9 * (parts.count { it > 0 } - 1).coerceAtLeast(0)
    }

    private fun list(n: W3Node.ListN, W: Double, H: Double?): L {
        val shown = n.rows.indices.filter { it == 0 || W3Drop(n.id, it) !in hidden }
        val compact = W < 200
        val items = ArrayList<W3Item>()
        var y = 0.0
        var extR = W
        shown.forEachIndexed { k, i ->
            if (k > 0) y += n.gap
            val r = n.rows[i]
            val divider = n.dividers && i > 0
            val pv = if (n.dense) 4.0 else 6.0
            val top = if (divider) 1.0 else 0.0
            val parts = ArrayList<Pair<Double, (Double, Double) -> List<W3Item>>>() // width, (x, rowInnerH) -> items
            val heights = ArrayList<Double>()
            // lead
            r.lead?.let { l ->
                val col = l.color
                when {
                    l.icon != null -> { heights += 25.0; parts += 25.0 to { x, rh -> val y0 = (rh - 25) / 2; listOf(W3Fill(x, y0, 25.0, 25.0, (col ?: "accent") + "/0.16", 12.5), W3IconItem(x + 6, y0 + 6, 13.0, 13.0, l.icon, col ?: "accent")) } }
                    l.time != null -> {
                        val st = style(W3_ROLES.getValue("mono")); val m = measure(l.time, st)
                        heights += m.h; parts += 40.0 to { x, rh -> listOf(W3TextItem(x, (rh - m.h) / 2, 40.0, m.h, l.time, st, col ?: "text", 1)) }
                    }
                    l.avatar != null -> {
                        val st = style(CAPTION, null, 700); val m = measure(l.avatar, st); val c = col ?: "accent"
                        heights += 26.0; parts += 26.0 to { x, rh -> val y0 = (rh - 26) / 2; listOf(W3Fill(x, y0, 26.0, 26.0, "$c/0.18", 13.0), W3TextItem(x, y0 + (26 - m.h) / 2, 26.0, m.h, l.avatar, st, c, 1, "center")) }
                    }
                    l.dot != null -> { heights += 8.0; parts += 8.0 to { x, rh -> listOf(W3Fill(x, (rh - 8) / 2, 8.0, 8.0, l.dot, 4.0)) } }
                    else -> {}
                }
            }
            val fixedTail = ArrayList<Pair<Double, (Double, Double) -> List<W3Item>>>()
            r.value?.let { v ->
                val m = measure(v, valueStyle)
                val vw = valueW(r)
                heights += m.h
                fixedTail += vw to { x, rh ->
                    buildList {
                        var xx = x
                        if (r.valueIcon != null) { add(W3IconItem(xx, (rh - 11) / 2, 11.0, 11.0, r.valueIcon, "text3")); xx += 14 }
                        add(W3TextItem(xx, (rh - m.h) / 2, m.natural, m.h, v, valueStyle, r.valueColor ?: "text", 1))
                    }
                }
            }
            r.chip?.let { ch ->
                val l = chip(ch, chipW(ch))
                heights += l.h
                fixedTail += chipW(ch) to { x, rh -> l.items.map { it.at(x, (rh - l.h) / 2) } }
            }
            r.button?.let { b ->
                val bw = buttonW(b, true, !compact)
                val l = button(b, bw, compact = true, showText = !compact, null)
                heights += l.h
                fixedTail += bw to { x, rh -> l.items.map { it.at(x, (rh - l.h) / 2) } }
            }
            val fixed = parts.sumOf { it.first } + fixedTail.sumOf { it.first }
            val count = parts.size + fixedTail.size + 1
            val midW = max(0.0, W - fixed - 9 * (count - 1))
            // the middle: title (+ tag) and sub
            val tst = style(BODY, null, 500)
            val title = (r.tag?.let { "$it " } ?: "") + r.title
            val mt = measure(title, tst, midW, n.lines)
            val sub = r.sub?.takeIf { n.subs }
            val ms = sub?.let { measure(it, style(CAPTION)) }
            val midH = mt.h + (ms?.let { 1 + it.h } ?: 0.0)
            heights += midH
            val rh = heights.max()
            val rowItems = ArrayList<W3Item>()
            if (divider) rowItems += W3Fill(0.0, 0.0, W, 1.0, "sep")
            var x = 0.0
            val cy = top + pv
            for ((pw, f) in parts) { f(x, rh).mapTo(rowItems) { it.at(0.0, cy) }; x += pw + 9 }
            val my = cy + (rh - midH) / 2
            val spans = r.tag?.let { listOf("$it " to "text3", r.title to "text") }
            rowItems += W3TextItem(x, my, midW, mt.h, title, tst, "text", n.lines, spans = spans)
            if (sub != null && ms != null) rowItems += W3TextItem(x, my + mt.h + 1, midW, ms.h, sub, style(CAPTION), r.subColor ?: CAPTION.color!!, 1)
            x += midW + 9
            for ((pw, f) in fixedTail) { f(x, rh).mapTo(rowItems) { it.at(0.0, cy) }; x += pw + 9 }
            extR = max(extR, x - 9)
            val rowH = top + 2 * pv + rh
            if (r.href != null) items += W3Group(0.0, y, W, rowH, rowItems, href = r.href)
            else rowItems.mapTo(items) { it.at(0.0, y) }
            y += rowH
        }
        if (n.more != null) {
            val hiddenRows = (n.total ?: n.rows.size) - shown.size
            when (more) {
                MORE_PLACEHOLDER -> y += 3
                MORE_SHOW -> if (hiddenRows > 0) {
                    val t = n.more.replace("{n}", hiddenRows.toString())
                    val st = style(CAPTION)
                    val m = measure(t, st)
                    items += W3TextItem(0.0, y + 3, W, m.h, t, st, "text3", 1)
                    y += 3 + m.h
                }
                else -> {}
            }
        }
        return L(H ?: y, items, extR, y, 0.0)
    }
}

// Applet widgets v3 (docs/applets/widgets-v3.md §8): the drawn layers — a bar's track, a gauge's ring, a chart's plot
// and a drawing's ops — painted with android.graphics.Canvas into a bitmap at the box's measured size. Their text
// stays native (laid out beside them by AppletWidgetLayout3); only a drawing's own text ops are painted here.
package dev.supermux.android.applets

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import dev.supermux.net.W3CanvasItem
import dev.supermux.net.W3Node
import dev.supermux.net.W3Op
import dev.supermux.net.W3Paint
import dev.supermux.net.W3Palette
import dev.supermux.net.W3PathCmd
import dev.supermux.net.W3Stroke
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

internal object W3Draw {
    /** [item] painted at [scale] px per dp in [pal]'s colours, with [alpha] over everything; null when it has no area. */
    fun bitmap(item: W3CanvasItem, pal: W3Palette, scale: Float, alpha: Float): Bitmap? {
        val wpx = (item.w * scale).roundToInt()
        val hpx = (item.h * scale).roundToInt()
        if (wpx <= 0 || hpx <= 0) return null
        val bmp = Bitmap.createBitmap(wpx, hpx, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val layer = alpha < 0.999f
        if (layer) c.saveLayerAlpha(0f, 0f, wpx.toFloat(), hpx.toFloat(), (alpha * 255).roundToInt())
        when (val n = item.node) {
            is W3Node.Bar -> bar(c, n, pal, wpx.toFloat(), hpx.toFloat(), scale)
            is W3Node.Gauge -> gauge(c, n, pal, wpx.toFloat(), scale)
            is W3Node.Chart -> chart(c, n, pal, wpx.toFloat(), hpx.toFloat(), scale)
            is W3Node.Draw -> draw(c, n, pal, wpx.toFloat(), hpx.toFloat())
            else -> {}
        }
        if (layer) c.restore()
        return bmp
    }

    /** The widget's 160° gradient surface. */
    fun gradient(w: Int, h: Int, from: Int, to: Int): Bitmap {
        val bmp = Bitmap.createBitmap(max(1, w), max(1, h), Bitmap.Config.ARGB_8888)
        val a = Math.toRadians(160.0)
        val dx = sin(a).toFloat(); val dy = (-cos(a)).toFloat()
        val half = (kotlin.math.abs(w * dx) + kotlin.math.abs(h * dy)) / 2
        val cx = w / 2f; val cy = h / 2f
        val p = Paint().apply { shader = LinearGradient(cx - dx * half, cy - dy * half, cx + dx * half, cy + dy * half, from, to, Shader.TileMode.CLAMP) }
        Canvas(bmp).drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        return bmp
    }

    private fun color(pal: W3Palette, paint: String) = pal.argb(paint).toInt()

    private fun bar(c: Canvas, n: W3Node.Bar, pal: W3Palette, w: Float, h: Float, s: Float) {
        val clip = Path().apply { addRoundRect(RectF(0f, 0f, w, h), h / 2, h / 2, Path.Direction.CW) }
        c.save()
        c.clipPath(clip)
        c.drawColor(color(pal, "fill"))
        val sum = n.segments.sumOf { it.value }
        val total = n.total?.takeIf { it > 0 } ?: sum.takeIf { it > 0 } ?: 1.0
        val shown = n.segments.filter { it.value > 0 }
        val grows = shown.map { it.value / total } + (if (sum < total) listOf(1.0) else emptyList())
        val gap = 2 * s
        val avail = w - gap * (grows.size - 1).coerceAtLeast(0)
        val g = grows.sum()
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        var x = 0f
        shown.forEachIndexed { i, seg ->
            val sw = max(3 * s, (avail * (if (g < 1) grows[i] else grows[i] / g)).toFloat())
            p.color = color(pal, seg.color)
            c.drawRect(x, 0f, min(w, x + sw), h, p)
            x += sw + gap
        }
        c.restore()
    }

    private fun gauge(c: Canvas, n: W3Node.Gauge, pal: W3Palette, size: Float, s: Float) {
        val sw = (n.stroke * s).toFloat()
        val r = RectF(sw / 2, sw / 2, size - sw / 2, size - sw / 2)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = sw }
        p.color = color(pal, "text/0.1")
        c.drawArc(r, 0f, 360f, false, p)
        if (n.value > 0) {
            p.color = color(pal, n.color)
            p.strokeCap = Paint.Cap.ROUND
            c.drawArc(r, -90f, (360 * n.value).toFloat(), false, p)
        }
    }

    private fun chart(c: Canvas, n: W3Node.Chart, pal: W3Palette, w: Float, h: Float, s: Float) {
        val vals = n.values
        val max = (vals + listOfNotNull(n.goal)).maxOrNull()?.takeIf { it > 0 } ?: 1.0
        val col = color(pal, n.color)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        if (n.kind == "bars") {
            val slot = w / vals.size
            val gap = max(2 * s, slot * 0.28f)
            val bw = (w - gap * (vals.size - 1)) / vals.size
            val rad = min(bw / 2, 3 * s)
            vals.forEachIndexed { i, v ->
                val bh = max(2 * s, (v / max * h).toFloat())
                val x = i * (bw + gap)
                val hi = when (n.highlight) { null -> true; -1 -> i == vals.lastIndex; else -> i == n.highlight }
                p.color = if (hi) col else color(pal, n.color + "/0.35")
                val top = h - bh
                val path = Path().apply {
                    val r = min(rad, bh)
                    addRoundRect(RectF(x, top, x + bw, h), floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f), Path.Direction.CW)
                }
                c.drawPath(path, p)
            }
        } else {
            val pts = vals.mapIndexed { i, v ->
                val x = if (vals.size > 1) i.toFloat() / (vals.size - 1) * w else w / 2
                x to (h - (v / max).toFloat() * (h - 3 * s) - 1.5f * s)
            }
            val line = Path()
            pts.forEachIndexed { i, (x, y) -> if (i == 0) line.moveTo(x, y) else line.lineTo(x, y) }
            if (n.kind == "area") {
                val area = Path(line).apply { lineTo(w, h); lineTo(0f, h); close() }
                p.shader = LinearGradient(0f, 0f, 0f, h, color(pal, n.color + "/0.45"), color(pal, n.color + "/0.02"), Shader.TileMode.CLAMP)
                c.drawPath(area, p)
                p.shader = null
            }
            p.color = col
            p.style = Paint.Style.STROKE
            p.strokeWidth = 2 * s
            p.strokeJoin = Paint.Join.ROUND
            p.strokeCap = Paint.Cap.ROUND
            c.drawPath(line, p)
            p.style = Paint.Style.FILL
            pts.lastOrNull()?.let { (x, y) -> c.drawCircle(x - 1 * s, y, 3 * s, p) }
        }
        n.goal?.let { g ->
            val y = h - (g / max).toFloat() * h
            val gp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = color(pal, "text3"); style = Paint.Style.STROKE; strokeWidth = 1 * s
                pathEffect = DashPathEffect(floatArrayOf(3 * s, 3 * s), 0f)
            }
            c.drawLine(0f, y, w, y, gp)
        }
    }

    /* ------------------------------------------------------------ drawings ---------- */

    private fun draw(c: Canvas, n: W3Node.Draw, pal: W3Palette, w: Float, h: Float) {
        val (vw, vh) = n.view
        var sx = w / vw.toFloat()
        var sy = h / vh.toFloat()
        var tx = 0f; var ty = 0f
        when (n.fit) {
            "stretch" -> {}
            "cover" -> { val k = max(sx, sy); sx = k; sy = k }
            else -> { val k = min(sx, sy); sx = k; sy = k }
        }
        if (n.fit != "stretch") { tx = (w - vw.toFloat() * sx) / 2; ty = (h - vh.toFloat() * sy) / 2 }
        c.save()
        c.clipRect(0f, 0f, w, h)
        c.translate(tx, ty)
        c.scale(sx, sy)
        c.translate(-n.origin.first.toFloat(), -n.origin.second.toFloat())
        ops(c, n.ops, pal)
        c.restore()
    }

    private fun path(cmds: List<W3PathCmd>): Path = Path().apply {
        for (cmd in cmds) {
            val v = cmd.p.map { it.toFloat() }
            when (cmd.op) {
                'M' -> moveTo(v[0], v[1])
                'L' -> lineTo(v[0], v[1])
                'C' -> cubicTo(v[0], v[1], v[2], v[3], v[4], v[5])
                'Z' -> close()
            }
        }
    }

    private fun shader(p: W3Paint, pal: W3Palette): Shader? {
        fun stops(st: List<Pair<Double, String>>): Pair<IntArray, FloatArray> {
            val s = if (st.size == 1) listOf(st[0], 1.0 to st[0].second) else st
            return IntArray(s.size) { color(pal, s[it].second) } to FloatArray(s.size) { s[it].first.toFloat().coerceIn(0f, 1f) }
        }
        return when (p) {
            is W3Paint.Linear -> stops(p.stops).let { (cs, os) -> LinearGradient(p.x1.toFloat(), p.y1.toFloat(), p.x2.toFloat(), p.y2.toFloat(), cs, os, Shader.TileMode.CLAMP) }
            is W3Paint.Radial -> if (p.r <= 0) null else stops(p.stops).let { (cs, os) -> RadialGradient(p.cx.toFloat(), p.cy.toFloat(), p.r.toFloat(), cs, os, Shader.TileMode.CLAMP) }
            else -> null
        }
    }

    /** A paint for [fill] (or null when it paints nothing). */
    private fun fillPaint(fill: W3Paint, pal: W3Palette, opacity: Double?): Paint? {
        if (fill is W3Paint.None) return null
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        when (fill) {
            is W3Paint.Solid -> p.color = color(pal, fill.paint)
            else -> { p.shader = shader(fill, pal) ?: return null; p.color = android.graphics.Color.BLACK }
        }
        if (opacity != null) p.alpha = (p.alpha * opacity.coerceIn(0.0, 1.0)).roundToInt()
        return p
    }

    private fun strokePaint(s: W3Stroke?, pal: W3Palette, opacity: Double?): Paint? {
        if (s == null) return null
        val p = fillPaint(s.paint, pal, opacity) ?: return null
        p.style = Paint.Style.STROKE
        p.strokeWidth = s.w.toFloat()
        p.strokeCap = when (s.cap) { "butt" -> Paint.Cap.BUTT; "square" -> Paint.Cap.SQUARE; else -> Paint.Cap.ROUND }
        p.strokeJoin = when (s.join) { "miter" -> Paint.Join.MITER; "bevel" -> Paint.Join.BEVEL; else -> Paint.Join.ROUND }
        s.dash?.let { d ->
            val arr = (if (d.size % 2 == 1) d + d else d).map { max(0.01, it).toFloat() }.toFloatArray()
            if (arr.size >= 2) p.pathEffect = DashPathEffect(arr, 0f)
        }
        return p
    }

    private fun ops(c: Canvas, ops: List<W3Op>, pal: W3Palette) {
        for (op in ops) {
            if (op is W3Op.Group) {
                val count = c.save()
                op.matrix?.let { m ->
                    val mx = Matrix()
                    mx.setValues(floatArrayOf(m[0].toFloat(), m[2].toFloat(), m[4].toFloat(), m[1].toFloat(), m[3].toFloat(), m[5].toFloat(), 0f, 0f, 1f))
                    c.concat(mx)
                }
                op.clip?.let { c.clipPath(path(it)) }
                val o = op.opacity
                if (o != null && o < 1) c.saveLayerAlpha(null, (o.coerceIn(0.0, 1.0) * 255).roundToInt())
                ops(c, op.ops, pal)
                c.restoreToCount(count)
                continue
            }
            val fill = fillPaint(op.fill, pal, op.opacity)
            val stroke = strokePaint(op.stroke, pal, op.opacity)
            fun both(f: (Paint) -> Unit) { fill?.let(f); stroke?.let(f) }
            when (op) {
                is W3Op.Path -> { val p = path(op.d); both { c.drawPath(p, it) } }
                is W3Op.Rect -> {
                    val r = RectF(op.x.toFloat(), op.y.toFloat(), (op.x + op.w).toFloat(), (op.y + op.h).toFloat())
                    both { if (op.r > 0) c.drawRoundRect(r, op.r.toFloat(), op.r.toFloat(), it) else c.drawRect(r, it) }
                }
                is W3Op.Circle -> both { c.drawCircle(op.cx.toFloat(), op.cy.toFloat(), op.r.toFloat(), it) }
                is W3Op.Line -> stroke?.let { c.drawLine(op.x1.toFloat(), op.y1.toFloat(), op.x2.toFloat(), op.y2.toFloat(), it) }
                is W3Op.Text -> {
                    both {
                        it.textSize = op.size.toFloat()
                        it.typeface = Typeface.create(Typeface.DEFAULT, if (op.weight >= 600) Typeface.BOLD else Typeface.NORMAL)
                        it.textAlign = when (op.anchor) { "middle" -> Paint.Align.CENTER; "end" -> Paint.Align.RIGHT; else -> Paint.Align.LEFT }
                        c.drawText(op.text, op.x.toFloat(), op.y.toFloat(), it)
                    }
                }
                is W3Op.Group -> {}
            }
        }
    }
}

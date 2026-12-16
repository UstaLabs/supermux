// Applet widgets v3 (docs/applets/widgets-v3.md) on Android: the widget's real size picks the layout (§2), the shared
// layout measures it with StaticLayout at the phone's font scale and drops the least important nodes until it fits
// (§5), and Glance draws the result: every box at its measured place (a Box offset by padding), text and icons native,
// bars, gauges, charts and drawings as bitmaps within the update's bitmap budget (§8). Taps open the applet at a path
// or run its widget actions through WidgetActionCallback, exactly as v2 buttons do.
package dev.supermux.android.applets

import android.content.Context
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.util.TypedValue
import android.widget.RemoteViews
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalSize
import androidx.glance.action.Action
import androidx.glance.action.actionParametersOf
import androidx.glance.action.clickable
import androidx.glance.appwidget.AndroidRemoteViews
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.cornerRadius
import androidx.glance.background
import androidx.glance.layout.Box
import androidx.glance.layout.ContentScale
import androidx.glance.layout.absolutePadding
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.size
import androidx.glance.semantics.contentDescription
import androidx.glance.semantics.semantics
import androidx.glance.text.FontFamily
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextAlign
import androidx.glance.text.TextDecoration
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import dev.supermux.android.R
import dev.supermux.net.W3CanvasItem
import dev.supermux.net.W3Doc
import dev.supermux.net.W3Env
import dev.supermux.net.W3Fill
import dev.supermux.net.W3Group
import dev.supermux.net.W3IconItem
import dev.supermux.net.W3Item
import dev.supermux.net.W3Palette
import dev.supermux.net.W3Tap
import dev.supermux.net.W3TextItem
import dev.supermux.net.W3TextSize
import dev.supermux.net.W3TextStyle
import dev.supermux.net.WidgetApplet
import dev.supermux.net.w3AndroidPadding
import dev.supermux.net.w3Fit
import dev.supermux.net.w3SizeClass
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** How many sizes one update draws (SizeMode.Exact: portrait and landscape), for the bitmap budget. */
private const val SIZES_PER_UPDATE = 2

/** The whole v3 widget for [applet]'s document [doc], at the size the launcher gives it (SizeMode.Exact). */
@Composable
internal fun V3Widget(context: Context, hostId: String, applet: WidgetApplet, doc: W3Doc, dark: Boolean) {
    val size = LocalSize.current
    val wDp = size.width.value.toDouble()
    val hDp = size.height.value.toDouble()
    val root = doc.layout(w3SizeClass(wDp, hDp))
    val pad = w3AndroidPadding(root)
    val env = AndroidW3Env(context)
    val result = root?.let { w3Fit(it, env, max(0.0, wDp - 2 * pad), max(0.0, hDp - 2 * pad)) }
    val day = W3Palette.of(doc.theme, dark = false, android = true)
    val night = W3Palette.of(doc.theme, dark = true, android = true)
    val pal = if (dark) night else day
    val dm = context.resources.displayMetrics
    // §8: all bitmaps of one update under 6 bytes per screen pixel (Android's 1.5 screens of ARGB), split across the
    // sizes sent; drawn at the device's density capped to 2×, lower when they wouldn't fit.
    val gradientBg = pal.gradient != null
    val canvases = result?.items?.let(::canvasArea) ?: 0.0
    val bgArea = if (gradientBg) wDp * hDp else 0.0
    val budget = 6.0 * dm.widthPixels * dm.heightPixels / SIZES_PER_UPDATE
    var scale = min(dm.density, 2f)
    val bytes = (canvases + bgArea) * scale * scale * 4
    if (bytes > budget) scale = (scale * sqrt(budget / bytes)).toFloat() * 0.98f
    val r = Render(context, hostId, applet, day, night, pal, scale)

    var frame = GlanceModifier.fillMaxSize().appWidgetBackground().cornerRadius(24.dp)
        .background(r.color("surface", 1f))
    frame = frame.clickable(openAppletAt(context, hostId, applet, doc.href))
    (doc.label ?: doc.title.takeIf { it.isNotBlank() })?.let { l -> frame = frame.semantics { contentDescription = l } }
    Box(frame) {
        pal.gradient?.let { (a, b) ->
            val bmp = W3Draw.gradient((wDp * scale).toInt(), (hDp * scale).toInt(), pal.argb(a).toInt(), pal.argb(b).toInt())
            Image(ImageProvider(bmp), contentDescription = null, contentScale = ContentScale.FillBounds, modifier = GlanceModifier.fillMaxSize())
        }
        if (result != null) {
            Box(GlanceModifier.absolutePadding(left = pad.dp, top = pad.dp)) { Items(r, result.items, 1f) }
        }
    }
}

private fun canvasArea(items: List<W3Item>): Double = items.sumOf {
    when (it) { is W3Group -> canvasArea(it.items); is W3CanvasItem -> it.w * it.h; else -> 0.0 }
}

private val Double.dp: Dp get() = this.toFloat().dp

private class Render(
    val context: Context, val hostId: String, val applet: WidgetApplet,
    val day: W3Palette, val night: W3Palette, val pal: W3Palette, val scale: Float,
) {
    /** [paint] in both looks, so text and fills follow the system's light/dark switch until the next redraw. */
    fun color(paint: String, alpha: Float): ColorProvider {
        fun c(p: W3Palette): Color { val v = Color(p.argb(paint).toInt()); return if (alpha < 1f) v.copy(alpha = v.alpha * alpha) else v }
        return androidx.glance.color.ColorProvider(day = c(day), night = c(night))
    }

    /**
     * [paint] made opaque over the surface, for icon tints: a RemoteViews colour filter drops a tint's alpha (a 16%
     * accent circle would draw as dark accent), so a see-through colour is blended over the background it sits on.
     */
    fun tint(paint: String, alpha: Float): ColorProvider {
        fun c(p: W3Palette): Color {
            val v = Color(p.argb(paint).toInt())
            val a = v.alpha * alpha
            if (a >= 0.999f) return v
            val b = Color(p.argb("surface").toInt())
            return Color(red = b.red + (v.red - b.red) * a, green = b.green + (v.green - b.green) * a, blue = b.blue + (v.blue - b.blue) * a)
        }
        return androidx.glance.color.ColorProvider(day = c(day), night = c(night))
    }

    fun now(paint: String, alpha: Float): Int {
        val v = pal.argb(paint)
        val a = ((v ushr 24) * alpha).toLong().coerceIn(0, 255)
        return ((a shl 24) or (v and 0xFFFFFF)).toInt()
    }

    fun tap(t: W3Tap): Action = actionRunCallback<WidgetActionCallback>(
        actionParametersOf(
            WidgetActionCallback.HOST to hostId,
            WidgetActionCallback.APPLET to applet.name,
            WidgetActionCallback.TITLE to applet.title,
            WidgetActionCallback.ACTION to t.action,
            WidgetActionCallback.ARGS to (t.args?.toString() ?: "{}"),
            WidgetActionCallback.CONFIRM to (t.action in applet.confirm),
        ),
    )
}

/** Glance's Box, Row and Column take at most 10 children: more are nested in groups of 10 at the same origin. */
@Composable
private fun Items(r: Render, items: List<W3Item>, alpha: Float) {
    if (items.size <= 10) { for (it in items) Item(r, it, alpha); return }
    for (part in items.chunked(max(10, ceil(items.size / 10.0).toInt()))) Box { Items(r, part, alpha) }
}

@Composable
private fun Item(r: Render, it: W3Item, alpha: Float) {
    val at = GlanceModifier.absolutePadding(left = it.x.dp, top = it.y.dp)
    when (it) {
        is W3Group -> {
            val a = alpha * (it.opacity?.toFloat() ?: 1f)
            var m = GlanceModifier.size(it.w.dp, it.h.dp)
            val border = it.border
            if (border != null) m = m.background(r.color(border.color, a))
            else if (it.bg != null) m = m.background(r.color(it.bg!!, a))
            if (it.radius != null && it.radius!! > 0) m = m.cornerRadius(it.radius!!.dp)
            if (it.tap != null) m = m.clickable(r.tap(it.tap!!)) else if (it.href != null) m = m.clickable(openAppletAt(r.context, r.hostId, r.applet, it.href))
            it.label?.let { l -> m = m.semantics { contentDescription = l } }
            Box(at) {
                Box(m) {
                    val inner = if (border != null) {
                        val bw = border.w
                        listOf<W3Item>(W3Fill(bw, bw, it.w - 2 * bw, it.h - 2 * bw, it.bg ?: "surface", max(0.0, (it.radius ?: 0.0) - bw))) + it.items
                    } else it.items
                    Items(r, inner, a)
                }
            }
        }
        is W3Fill -> {
            val circle = it.radius > 0 && kotlin.math.abs(it.w - it.h) < 0.5 && it.radius >= it.w / 2 - 0.5
            when {
                circle -> Image(
                    ImageProvider(if (it.ring > 0) R.drawable.wi_ring else R.drawable.wi_disc), contentDescription = null,
                    colorFilter = ColorFilter.tint(r.tint(it.paint, alpha)),
                    modifier = at.size((it.x + it.w).dp, (it.y + it.h).dp),
                )
                else -> Box(at) {
                    var m = GlanceModifier.size(it.w.dp, it.h.dp).background(r.color(it.paint, alpha))
                    if (it.radius > 0) m = m.cornerRadius(it.radius.dp)
                    Box(m) {}
                }
            }
        }
        is W3IconItem -> Image(
            ImageProvider(iconRes(it.name)), contentDescription = null,
            colorFilter = ColorFilter.tint(r.tint(it.color, alpha)),
            modifier = at.size((it.x + it.w).dp, (it.y + it.h).dp),
        )
        is W3TextItem -> TextItem(r, it, alpha, at)
        is W3CanvasItem -> {
            val bmp = W3Draw.bitmap(it, r.pal, r.scale, alpha)
            if (bmp != null) Image(
                ImageProvider(bmp), contentDescription = it.label, contentScale = ContentScale.FillBounds,
                modifier = at.size((it.x + it.w).dp, (it.y + it.h).dp),
            )
        }
    }
}

/** Text boxes get a little slack so the launcher's own measure never cuts what ours fitted. */
private const val SLACK = 1.0

@Composable
private fun TextItem(r: Render, t: W3TextItem, alpha: Float, at: GlanceModifier) {
    // Each text sits in a box at its place: a TextView given its offset as padding drew its text cut short.
    val box = GlanceModifier.size((t.w + SLACK).dp, (t.h + SLACK).dp)
    val spans = t.spans
    if (spans != null && spans.size > 1) {
        // One text, several colours: a TextView of our own with a styled text (current look's colours).
        val rv = RemoteViews(r.context.packageName, R.layout.wi_text)
        val s = SpannableString(spans.joinToString("") { it.first })
        var i = 0
        for ((part, paint) in spans) {
            s.setSpan(ForegroundColorSpan(r.now(paint, alpha)), i, i + part.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            i += part.length
        }
        when (glanceWeight(t.style)) {
            FontWeight.Bold -> s.setSpan(StyleSpan(Typeface.BOLD), 0, s.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            FontWeight.Medium -> s.setSpan(TypefaceSpan("sans-serif-medium"), 0, s.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            else -> {}
        }
        if (t.strike) s.setSpan(StrikethroughSpan(), 0, s.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        rv.setTextViewText(R.id.wi_text, s)
        rv.setTextViewTextSize(R.id.wi_text, TypedValue.COMPLEX_UNIT_SP, t.style.size.toFloat())
        rv.setInt(R.id.wi_text, "setMaxLines", t.lines)
        Box(at) { AndroidRemoteViews(rv, box) }
        return
    }
    Box(at) {
        Text(
        t.text, maxLines = t.lines, modifier = box,
        style = TextStyle(
            color = r.color(t.color, alpha),
            fontSize = t.style.size.toFloat().sp,
            fontWeight = glanceWeight(t.style),
            fontFamily = if (t.style.mono) FontFamily.Monospace else null,
            textAlign = when (t.align) { "center" -> TextAlign.Center; "end" -> TextAlign.End; else -> TextAlign.Start },
            textDecoration = if (t.strike) TextDecoration.LineThrough else TextDecoration.None,
        ),
        )
    }
}

/** Glance has three weights: 650 and up is bold, 500…649 medium (monospace: 600 and up bold). */
private fun glanceWeight(s: W3TextStyle): FontWeight = when {
    s.mono -> if (s.weight >= 600) FontWeight.Bold else FontWeight.Normal
    s.weight >= 650 -> FontWeight.Bold
    s.weight >= 500 -> FontWeight.Medium
    else -> FontWeight.Normal
}

/** The typeface Glance's text ends up in for [s], to measure with. */
private fun typeface(s: W3TextStyle): Typeface = when (glanceWeight(s)) {
    FontWeight.Bold -> Typeface.create(if (s.mono) Typeface.MONOSPACE else Typeface.DEFAULT, Typeface.BOLD)
    FontWeight.Medium -> Typeface.create("sans-serif-medium", Typeface.NORMAL)
    else -> if (s.mono) Typeface.MONOSPACE else Typeface.DEFAULT
}

private fun iconRes(name: String): Int = when (name) {
    "tray" -> R.drawable.wi_tray; "question" -> R.drawable.wi_question; "flask" -> R.drawable.wi_flask
    "play" -> R.drawable.wi_play; "check" -> R.drawable.wi_check; "clock" -> R.drawable.wi_clock
    "eye" -> R.drawable.wi_eye; "heart" -> R.drawable.wi_heart; "film" -> R.drawable.wi_film
    "briefcase" -> R.drawable.wi_briefcase; "send" -> R.drawable.wi_send; "x" -> R.drawable.wi_x
    "bolt" -> R.drawable.wi_bolt; "bike" -> R.drawable.wi_bike; "mountain" -> R.drawable.wi_mountain
    "flame" -> R.drawable.wi_flame; "calendar" -> R.drawable.wi_calendar; "up" -> R.drawable.wi_up
    "down" -> R.drawable.wi_down; "chevron" -> R.drawable.wi_chevron; "timer" -> R.drawable.wi_timer
    "star" -> R.drawable.wi_star; "bell" -> R.drawable.wi_bell; "person" -> R.drawable.wi_person
    "chart" -> R.drawable.wi_chart; "dot" -> R.drawable.wi_dot
    else -> R.drawable.wi_sparkle
}

/** Text measured as the widget's TextViews draw it: StaticLayout, the real font scale, font padding included. */
internal class AndroidW3Env(private val context: Context) : W3Env {
    private val density = context.resources.displayMetrics.density
    override val fontScale: Double = context.resources.configuration.fontScale.toDouble()
    override val nowMs: Long = System.currentTimeMillis()
    private val paints = HashMap<W3TextStyle, TextPaint>()

    override fun clock(ms: Long): String = android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(ms))
    override fun relative(ms: Long): String =
        android.text.format.DateUtils.getRelativeTimeSpanString(ms, nowMs, android.text.format.DateUtils.MINUTE_IN_MILLIS).toString()

    override fun measure(text: String, style: W3TextStyle, maxW: Double, lines: Int): W3TextSize {
        val paint = paints.getOrPut(style) {
            // (Not inside apply: TextPaint has a `density` field of its own.)
            val px = (style.size * fontScale * density).toFloat()
            TextPaint(TextPaint.ANTI_ALIAS_FLAG).also { it.textSize = px; it.typeface = typeface(style) }
        }
        val naturalPx = ceil(Layout.getDesiredWidth(text, paint).toDouble())
        val widthPx = if (lines <= 1) max(1.0, naturalPx) else max(1.0, maxW * density)
        val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, widthPx.toInt().coerceAtLeast(1))
            .setMaxLines(max(1, lines)).setEllipsize(TextUtils.TruncateAt.END).setIncludePad(true).build()
        return W3TextSize(naturalPx / density + 0.5, layout.height / density.toDouble(), layout.getLineBaseline(0) / density.toDouble())
    }
}

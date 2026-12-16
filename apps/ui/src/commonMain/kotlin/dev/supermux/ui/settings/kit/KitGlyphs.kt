// Settings' own glyphs (#97): the prototype's icons.js, one 1.5 stroke on a 24 grid, round ends, no fills — the
// #91 rules (shell/NewTabGlyphs.kt). Tinted like any icon.
package dev.supermux.ui.settings.kit

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

object KitGlyphs {
    val Back by lazy { glyph("back", "M19 12H5", "M11 18l-6-6 6-6") }
    val Forward by lazy { glyph("fwd", "M5 12h14", "M13 6l6 6-6 6") }
    val ChevronUp by lazy { glyph("chevU", "M6.5 14.5l5.5-5.5 5.5 5.5") }
    val Minus by lazy { glyph("minus", "M5 12h14") }
    val Camera by lazy {
        glyph("camera", "M4 8.5A1.5 1.5 0 0 1 5.5 7h2.2l1.5-2h5.6l1.5 2h2.2A1.5 1.5 0 0 1 20 8.5v9a1.5 1.5 0 0 1-1.5 1.5h-13A1.5 1.5 0 0 1 4 17.5z", circle(12f, 12.8f, 3.3f))
    }
    /** A target: pick an element to comment on (#122). */
    val Target by lazy { glyph("target", circle(12f, 12f, 7f), circle(12f, 12f, 2.5f), "M12 2.5v3M12 18.5v3M2.5 12h3M18.5 12h3") }
    /** A fingertip's press: device mode's touch (#122). */
    val Touch by lazy { glyph("touch", "M9 11V5.5a1.5 1.5 0 0 1 3 0V11", "M12 10.5a1.5 1.5 0 0 1 3 0V12", "M15 11.5a1.5 1.5 0 0 1 3 0v3.5a6 6 0 0 1-6 6h-.5a6 6 0 0 1-4.6-2.2L4.5 15.5a1.5 1.5 0 0 1 2.3-1.9L9 16") }
    /** A phone on its side under a turning arrow: device mode's rotate (#122). */
    val Rotate by lazy { glyph("rotate", rect(3.5f, 11.5f, 14f, 8f, 1.5f), "M8 7.5a8 8 0 0 1 11.5 2.5", "M19.5 6v4h-4") }
    /** An open hand: take over a tab a session is using (#191). */
    val Hand by lazy { glyph("hand", "M8 12V6.5a1.5 1.5 0 0 1 3 0V11", "M11 11V5a1.5 1.5 0 0 1 3 0v6", "M14 11V6.5a1.5 1.5 0 0 1 3 0V14a6 6 0 0 1-6 6h-.5a5.5 5.5 0 0 1-4.6-2.5L3.8 14a1.5 1.5 0 0 1 2.4-1.8L8 14") }
    /** A rounded square: stop a session using a tab (#191). */
    val StopSquare by lazy { glyph("stopSq", rect(7f, 7f, 10f, 10f, 2f)) }
    val Chevron by lazy { glyph("chev", "M9.5 6.5l5.5 5.5-5.5 5.5") }
    val ChevronDown by lazy { glyph("chevD", "M6.5 9.5l5.5 5.5 5.5-5.5") }
    val Close by lazy { glyph("x", "M6.5 6.5l11 11M17.5 6.5l-11 11") }
    val Plus by lazy { glyph("plus", "M12 5v14M5 12h14") }
    val Check by lazy { glyph("check", "M5.5 12.5l4 4 9-9") }
    val Search by lazy { glyph("search", circle(11f, 11f, 6f), "M19.5 19.5l-4.2-4.2") }
    val Sliders by lazy {
        glyph("sliders", "M4 7h9M17 7h3M4 17h3M11 17h9", circle(15f, 7f, 2f), circle(9f, 17f, 2f))
    }
    val Keyboard by lazy {
        glyph("keyboard", rect(3f, 6.5f, 18f, 11f, 1.5f), "M7 10h.01M10.3 10h.01M13.6 10h.01M17 10h.01M8 14h8")
    }
    val Mic by lazy {
        glyph("mic", rect(9f, 3.5f, 6f, 11f, 3f), "M5.5 11.5a6.5 6.5 0 0 0 13 0", "M12 18v2.5")
    }
    val Terminal by lazy { glyph("term", "M5 8l4 4-4 4", "M12 16.5h7") }
    val Download by lazy { glyph("download", "M12 4v10.5", "M7.5 10.5L12 15l4.5-4.5", "M5 19.5h14") }
    val Laptop by lazy { glyph("laptop", rect(4.5f, 5f, 15f, 10.5f, 1.5f), "M2.5 19h19") }
    val Server by lazy {
        glyph("server", rect(4f, 4.5f, 16f, 6f, 1.5f), rect(4f, 13.5f, 16f, 6f, 1.5f), "M7.5 7.5h.01M7.5 16.5h.01")
    }
    val Bot by lazy {
        glyph(
            "bot", rect(5f, 7.5f, 14f, 11f, 3f), "M12 4v3.5", "M9.5 12.5h.01M14.5 12.5h.01", "M3 12.5v2M21 12.5v2",
        )
    }
    val Memory by lazy {
        glyph(
            "memory",
            "M10 3.5l1.6 4.4 4.4 1.6-4.4 1.6L10 15.5l-1.6-4.4L4 9.5l4.4-1.6z",
            "M17.5 13.5l.8 2.2 2.2.8-2.2.8-.8 2.2-.8-2.2-2.2-.8 2.2-.8z",
        )
    }
    val Branch by lazy {
        glyph("branch", circle(7f, 6f, 2f), circle(7f, 18f, 2f), circle(17f, 8f, 2f), "M7 8v8", "M17 10c0 4-10 2-10 6")
    }
    val Code by lazy { glyph("code", "M8.5 7.5L4 12l4.5 4.5M15.5 7.5L20 12l-4.5 4.5") }
    val Devices by lazy {
        glyph("devices", rect(3f, 5f, 12f, 9f, 1.2f), "M1.5 17.5h15", rect(16.5f, 9f, 5.5f, 10f, 1.2f))
    }
    val Link by lazy {
        glyph("link", "M10 14a4 4 0 0 0 5.7 0l3-3a4 4 0 0 0-5.7-5.7l-1 1", "M14 10a4 4 0 0 0-5.7 0l-3 3a4 4 0 0 0 5.7 5.7l1-1")
    }
    val Tree by lazy {
        glyph("tree", "M5 4.5v15", "M5 8.5h5M5 15.5h5", rect(10f, 6f, 9.5f, 5f, 1.2f), rect(10f, 13f, 9.5f, 5f, 1.2f))
    }
    val Shield by lazy { glyph("shield", "M12 3.5l7 3v5c0 4.3-3 7.7-7 9-4-1.3-7-4.7-7-9v-5z") }
    val Flask by lazy {
        glyph("flask", "M9.5 3.5h5M10.5 3.5v5.5L5 18.5a1.5 1.5 0 0 0 1.3 2h11.4a1.5 1.5 0 0 0 1.3-2L13.5 9V3.5", "M7.5 14.5h9")
    }
    val Warn by lazy { glyph("warn", "M12 4.5l8.5 15h-17z", "M12 10v4.5M12 17.2h.01") }
    val Copy by lazy {
        glyph(
            "copy", rect(8.5f, 8.5f, 11f, 11f, 1.5f),
            "M15.5 8.5V5.5A1.5 1.5 0 0 0 14 4H5.5A1.5 1.5 0 0 0 4 5.5V14a1.5 1.5 0 0 0 1.5 1.5h3",
        )
    }
    val Restart by lazy { glyph("restart", "M19.5 12a7.5 7.5 0 1 1-2.2-5.3", "M19.5 4.5v4h-4") }
    val Disk by lazy {
        glyph(
            "disk", ellipse(12f, 6.5f, 7.5f, 2.5f), "M4.5 6.5v11c0 1.4 3.4 2.5 7.5 2.5s7.5-1.1 7.5-2.5v-11",
            "M4.5 12c0 1.4 3.4 2.5 7.5 2.5s7.5-1.1 7.5-2.5",
        )
    }
    val Gauge by lazy { glyph("gauge", "M4.5 16a7.5 7.5 0 1 1 15 0", "M12 16l3.5-4") }
    val Trash by lazy { glyph("trash", "M5 7h14M10 7V5h4v2", "M7 7l1 12.5h8L17 7") }
    val External by lazy {
        glyph("ext", "M14 4h6v6", "M20 4l-8.5 8.5", "M18 14v4.5a1.5 1.5 0 0 1-1.5 1.5h-11A1.5 1.5 0 0 1 4 18.5v-11A1.5 1.5 0 0 1 5.5 6H10")
    }
    val Globe by lazy {
        glyph(
            "globe", circle(12f, 12f, 8.5f), "M3.5 12h17",
            "M12 3.5c2.4 2.3 3.6 5.1 3.6 8.5s-1.2 6.2-3.6 8.5c-2.4-2.3-3.6-5.1-3.6-8.5s1.2-6.2 3.6-8.5z",
        )
    }
    val User by lazy { glyph("user", circle(12f, 8.5f, 3.5f), "M5 19.5c1.2-3.3 3.8-5 7-5s5.8 1.7 7 5") }
    val Key by lazy { glyph("key", circle(8f, 14f, 4f), "M11 11l8.5-8.5M16 6l2.5 2.5") }
    val Phone by lazy { glyph("phone", rect(7f, 3f, 10f, 18f, 2f), "M11 17.5h2") }
    /** Two corners pulling apart: expand a pane over the pane area (#192). [Collapse] is the same corners pulled in. */
    val Expand by lazy { glyph("expand", "M14 4.5h5.5V10", "M19.5 4.5L13.5 10.5", "M10 19.5H4.5V14", "M4.5 19.5l6-6") }
    val Collapse by lazy { glyph("collapse", "M19.5 4.5l-5.5 5.5", "M14 5.5V10h4.5", "M4.5 19.5l5.5-5.5", "M10 18.5V14H5.5") }
    val More by lazy { glyph("more", circle(6f, 12f, 1f), circle(12f, 12f, 1f), circle(18f, 12f, 1f)) }
    val Lock by lazy { glyph("lock", rect(5.5f, 10.5f, 13f, 9.5f, 1.5f), "M8.5 10.5V8a3.5 3.5 0 0 1 7 0v2.5") }
    /** Notifications (#163): a bell; [BellOff] is the same bell struck through (a chat or applet set to Off). */
    val Bell by lazy { glyph("bell", "M6.5 16.5V11a5.5 5.5 0 0 1 11 0v5.5l1.5 2h-14z", "M10 20.5a2.2 2.2 0 0 0 4 0") }
    val BellOff by lazy { glyph("bellOff", "M6.5 16.5V11a5.5 5.5 0 0 1 11 0v5.5l1.5 2h-14z", "M10 20.5a2.2 2.2 0 0 0 4 0", "M4 4l16 16") }
    val Qr by lazy {
        glyph(
            "qr", rect(4f, 4f, 6f, 6f, 1f), rect(14f, 4f, 6f, 6f, 1f), rect(4f, 14f, 6f, 6f, 1f),
            "M14 14h2.5v2.5H14zM17.5 17.5H20V20h-2.5z",
        )
    }

    /** Every glyph, for the build test. */
    val all: List<ImageVector> by lazy {
        listOf(
            Back, Chevron, ChevronDown, Close, Plus, Check, Search, Sliders, Keyboard, Mic, Terminal, Download,
            Laptop, Server, Bot, Memory, Branch, Code, Devices, Link, Tree, Shield, Flask, Restart, Disk, Gauge,
            Trash, External, Globe, User, Key, Phone, Qr, Warn, Copy, More, Lock, Forward, ChevronUp, Minus, Camera, Rotate, Touch, Target, Bell, BellOff,
        )
    }

    private fun glyph(name: String, vararg paths: String): ImageVector {
        val b = ImageVector.Builder(
            name = "settings.$name",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        )
        for (d in paths) {
            b.addPath(
                pathData = PathParser().parsePathString(d).toNodes(),
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.5f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            )
        }
        return b.build()
    }

    private fun circle(cx: Float, cy: Float, r: Float) = ellipse(cx, cy, r, r)

    private fun ellipse(cx: Float, cy: Float, rx: Float, ry: Float) =
        "M${cx - rx} ${cy}a$rx $ry 0 1 0 ${2 * rx} 0a$rx $ry 0 1 0 ${-2 * rx} 0"

    private fun rect(x: Float, y: Float, w: Float, h: Float, r: Float): String {
        val iw = w - 2 * r
        val ih = h - 2 * r
        return "M${x + r} ${y}h${iw}a$r $r 0 0 1 $r ${r}v${ih}a$r $r 0 0 1 ${-r} ${r}" +
            "h${-iw}a$r $r 0 0 1 ${-r} ${-r}v${-ih}a$r $r 0 0 1 $r ${-r}z"
    }
}

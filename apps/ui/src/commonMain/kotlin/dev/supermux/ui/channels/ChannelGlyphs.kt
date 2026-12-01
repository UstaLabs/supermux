// #79 Channels: the prototype's glyphs (one 1.6 stroke on a 24 grid, round ends, no fills, as KitGlyphs) and the
// service tiles — a flat coloured square with a hand-drawn mark. No logo is copied; only the service's colour is.
package dev.supermux.ui.channels

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

object ChannelGlyphs {
    val Back by lazy { glyph("back", "M19 12H5", "M11 18l-6-6 6-6") }
    val Chevron by lazy { glyph("chev", "M9.5 6.5l5.5 5.5-5.5 5.5") }
    val Check by lazy { glyph("check", "M5.5 12.5l4 4 9-9") }
    val Close by lazy { glyph("x", "M6.5 6.5l11 11M17.5 6.5l-11 11") }
    val Plus by lazy { glyph("plus", "M12 5v14M5 12h14") }
    val Sliders by lazy { glyph("sliders", "M4 7h9M17 7h3M4 17h3M11 17h9", circle(15f, 7f, 2f), circle(9f, 17f, 2f)) }
    val Memory by lazy { glyph("memory", "M10 3.5l1.6 4.4 4.4 1.6-4.4 1.6L10 15.5l-1.6-4.4L4 9.5l4.4-1.6z") }
    val Shield by lazy { glyph("shield", "M12 3.5l7 3v5c0 4.3-3 7.7-7 9-4-1.3-7-4.7-7-9v-5z") }
    val Person by lazy { glyph("person", circle(12f, 8.5f, 3.5f), "M5 19.5c1.2-3.2 3.8-5 7-5s5.8 1.8 7 5") }
    val Chat by lazy { glyph("chat", "M5 6.5h14a1.5 1.5 0 0 1 1.5 1.5v8a1.5 1.5 0 0 1-1.5 1.5H10l-4 3v-3H5A1.5 1.5 0 0 1 3.5 16V8A1.5 1.5 0 0 1 5 6.5z") }
    val Group by lazy { glyph("group", circle(9f, 9f, 3f), "M3.5 19c.8-2.8 2.9-4.5 5.5-4.5s4.7 1.7 5.5 4.5", circle(16.5f, 9.5f, 2.5f), "M15.5 14.6c2.3-.3 4.3 1.1 5 3.9") }
    val At by lazy { glyph("at", circle(12f, 12f, 3.5f), "M15.5 12v1.5a2.5 2.5 0 0 0 5 0V12a8.5 8.5 0 1 0-3.4 6.8") }
    val Clock by lazy { glyph("clock", circle(12f, 12f, 8f), "M12 7.5V12l3 2") }
    val Bolt by lazy { glyph("bolt", "M13 3.5L6 13.5h5.5L10.5 20.5l7-10H12z") }
    val Send by lazy { glyph("send", "M4.5 12L19.5 5l-4 14-3.5-5.5z", "M12 13.5l7.5-8.5") }
    val Hand by lazy {
        glyph(
            "hand", "M8 12V6.5a1.5 1.5 0 0 1 3 0V11", "M11 11V5a1.5 1.5 0 0 1 3 0v6",
            "M14 11V6.5a1.5 1.5 0 0 1 3 0V14a6 6 0 0 1-6 6h-.5a5.5 5.5 0 0 1-4.6-2.5L3.8 14a1.5 1.5 0 0 1 2.4-1.8L8 14",
        )
    }
    val Eye by lazy { glyph("eye", "M2.5 12S6 5.5 12 5.5 21.5 12 21.5 12 18 18.5 12 18.5 2.5 12 2.5 12z", circle(12f, 12f, 2.8f)) }
    val Warn by lazy { glyph("warn", "M12 4l9 15.5H3z", "M12 10v4", "M12 16.8h.01") }
    val Lock by lazy { glyph("lock", "M6.5 11h11v9h-11z", "M8.5 11V8a3.5 3.5 0 0 1 7 0v3") }
    val Tag by lazy { glyph("tag", "M4 4.5h7l9 9-6.5 6.5-9-9z", "M8 8.5h.01") }
    val Users by lazy { glyph("users", circle(12f, 8.5f, 3.5f), "M5 19.5c1.2-3.2 3.8-5 7-5s5.8 1.8 7 5") }
    val Plug by lazy { glyph("plug", "M9 3.5v4M15 3.5v4M7 7.5h10v3a5 5 0 0 1-10 0z", "M12 15.5v5") }
    val Edit by lazy { glyph("edit", "M5 19h4l10-10-4-4L5 15z") }
    val Bell by lazy { glyph("bell", "M6.5 16.5V11a5.5 5.5 0 0 1 11 0v5.5l1.5 2h-14z", "M10 20.5a2.2 2.2 0 0 0 4 0") }
    val Attach by lazy { glyph("attach", "M8.5 12.5l6-6a3 3 0 0 1 4.2 4.2l-7.6 7.6a5 5 0 0 1-7-7l7-7") }
    val File by lazy { glyph("file", "M7 3.5h7l4 4v13H7z", "M14 3.5v4h4") }
    val Reply by lazy { glyph("reply", "M9.5 7.5L5 12l4.5 4.5", "M5 12h9a5 5 0 0 1 5 5v1") }

    /** Every glyph, for the build test. */
    val all: List<ImageVector> by lazy {
        listOf(
            Back, Chevron, Check, Close, Plus, Sliders, Memory, Shield, Person, Chat, Group, At, Clock, Bolt, Send, Hand,
            Eye, Warn, Lock, Tag, Users, Plug, Edit, Bell, Attach, File, Reply,
        ) + ServiceMarks.entries.map { it.glyph }
    }

    internal fun glyph(name: String, vararg paths: String, width: Float = 1.6f): ImageVector {
        val b = ImageVector.Builder(
            name = "channels.$name",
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
                strokeLineWidth = width,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            )
        }
        return b.build()
    }

    internal fun circle(cx: Float, cy: Float, r: Float) =
        "M${cx - r} ${cy}a$r $r 0 1 0 ${2 * r} 0a$r $r 0 1 0 ${-2 * r} 0"
}

/** A service's colour and mark. WhatsApp Business shares WhatsApp's; Loopback (the test connector) is neutral. */
enum class ServiceMarks(val wire: String, val color: Color, private val d: List<String>) {
    WhatsApp(
        "whatsapp", Color(0xFF25A35A),
        listOf("M12 4.5a7.5 7.5 0 0 0-6.4 11.4L4.5 19.5l3.7-1A7.5 7.5 0 1 0 12 4.5z", "M9.3 8.8c.3 2.6 2.6 5.1 5.4 5.6l1-1.1-1.6-.9-.7.6c-1-.4-1.9-1.3-2.3-2.3l.6-.7-.9-1.6z"),
    ),
    Telegram("telegram", Color(0xFF2A8FD0), listOf("M4.5 11.5l14.5-6-2.5 13-4.5-3.5-2.5 2.5v-4l6.5-6-8 5z")),
    Email("email", Color(0xFF7A6A58), listOf("M4.5 6.5h15v11h-15z", "M5 7l7 5.5L19 7")),
    Slack("slack", Color(0xFF6B3F74), listOf("M9.5 4.5v15M14.5 4.5v15M4.5 9.5h15M4.5 14.5h15")),
    Discord(
        "discord", Color(0xFF5865C8),
        listOf("M7 7.5c3-1.3 7-1.3 10 0l1.5 8.5c-1.6 1.3-3.3 2-4.5 2l-.8-1.5M7 7.5L5.5 16c1.6 1.3 3.3 2 4.5 2l.8-1.5", "M9.5 12.5h.01M14.5 12.5h.01"),
    ),
    Loopback("loopback", Color(0xFF5F6B7A), listOf("M8 8.5a3.5 3.5 0 1 0 0 7h8a3.5 3.5 0 1 0 0-7z")),
    ;

    val glyph: ImageVector by lazy { ChannelGlyphs.glyph("svc.$wire", *d.toTypedArray(), width = 1.8f) }

    companion object {
        fun of(service: String?): ServiceMarks = when (service) {
            "whatsapp", "whatsapp_business" -> WhatsApp
            "telegram" -> Telegram
            "email" -> Email
            "slack" -> Slack
            "discord" -> Discord
            else -> Loopback
        }
    }
}

/** A service's tile: its colour behind its white mark. Shared by Settings ▸ Channels and the Agent side. */
@Composable
fun ServiceTile(service: String?, size: Dp, modifier: Modifier = Modifier) {
    val m = ServiceMarks.of(service)
    Box(
        modifier.size(size).background(m.color, RoundedCornerShape(size * 0.28f)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(m.glyph, contentDescription = null, tint = Color.White, modifier = Modifier.size(size * 0.66f))
    }
}

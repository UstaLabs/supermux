// The services' own marks (#79, #182/#183): WhatsApp, Telegram, Gmail and Discord as their logos, in their brand
// colours, for Settings ▸ Channels and the Agent side's room views alike. Path data from Simple Icons
// (https://simpleicons.org, CC0-1.0); each mark identifies its service and is drawn as that service asks (its own
// colour, unaltered shape). A service with no mark here (an IMAP mailbox, SMS, Slack, the Loopback test service) gets
// a plain glyph on a neutral tile instead.
package dev.supermux.ui.channels

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Which mark a Channels account or service shows. */
enum class ChannelBrand(val tone: Color) {
    WhatsApp(Color(0xFF25D366)),
    Telegram(Color(0xFF26A5E4)),
    Gmail(Color(0xFFEA4335)),
    Discord(Color(0xFF5865F2)),
    /** Any other mailbox: an envelope on a neutral tile. */
    Email(Color(0xFF7A6A58)),
    Slack(Color(0xFF6B3F74)),
    Sms(Color(0xFF4C7A3C)),
    Loopback(Color(0xFF6B7280)),
    ;

    companion object {
        /**
         * The mark for an account or service: [service] and [how] are the broker's names; [address] picks Gmail out of
         * IMAP mailboxes (an address at gmail.com or googlemail.com).
         */
        fun of(service: String?, how: String? = null, address: String? = null): ChannelBrand = when (service) {
            "whatsapp", "whatsapp_business" -> WhatsApp
            "telegram" -> Telegram
            "email" -> if (address != null && (address.endsWith("@gmail.com") || address.endsWith("@googlemail.com"))) Gmail else Email
            "discord" -> Discord
            "slack" -> Slack
            "sms" -> Sms
            else -> Loopback
        }
    }
}

/** The marks themselves: the logo's own shape on a 24 grid, filled; null for a service with none. */
object ChannelBrandMarks {
    val WhatsApp by lazy { filled("wa", "M17.472 14.382c-.297-.149-1.758-.867-2.03-.967-.273-.099-.471-.148-.67.15-.197.297-.767.966-.94 1.164-.173.199-.347.223-.644.075-.297-.15-1.255-.463-2.39-1.475-.883-.788-1.48-1.761-1.653-2.059-.173-.297-.018-.458.13-.606.134-.133.298-.347.446-.52.149-.174.198-.298.298-.497.099-.198.05-.371-.025-.52-.075-.149-.669-1.612-.916-2.207-.242-.579-.487-.5-.669-.51-.173-.008-.371-.01-.57-.01-.198 0-.52.074-.792.372-.272.297-1.04 1.016-1.04 2.479 0 1.462 1.065 2.875 1.213 3.074.149.198 2.096 3.2 5.077 4.487.709.306 1.262.489 1.694.625.712.227 1.36.195 1.871.118.571-.085 1.758-.719 2.006-1.413.248-.694.248-1.289.173-1.413-.074-.124-.272-.198-.57-.347m-5.421 7.403h-.004a9.87 9.87 0 01-5.031-1.378l-.361-.214-3.741.982.998-3.648-.235-.374a9.86 9.86 0 01-1.51-5.26c.001-5.45 4.436-9.884 9.888-9.884 2.64 0 5.122 1.03 6.988 2.898a9.825 9.825 0 012.893 6.994c-.003 5.45-4.437 9.884-9.885 9.884m8.413-18.297A11.815 11.815 0 0012.05 0C5.495 0 .16 5.335.157 11.892c0 2.096.547 4.142 1.588 5.945L.057 24l6.305-1.654a11.882 11.882 0 005.683 1.448h.005c6.554 0 11.89-5.335 11.893-11.893a11.821 11.821 0 00-3.48-8.413Z") }
    val Telegram by lazy { filled("tg", "M11.944 0A12 12 0 0 0 0 12a12 12 0 0 0 12 12 12 12 0 0 0 12-12A12 12 0 0 0 12 0a12 12 0 0 0-.056 0zm4.962 7.224c.1-.002.321.023.465.14a.506.506 0 0 1 .171.325c.016.093.036.306.02.472-.18 1.898-.962 6.502-1.36 8.627-.168.9-.499 1.201-.82 1.23-.696.065-1.225-.46-1.9-.902-1.056-.693-1.653-1.124-2.678-1.8-1.185-.78-.417-1.21.258-1.91.177-.184 3.247-2.977 3.307-3.23.007-.032.014-.15-.056-.212s-.174-.041-.249-.024c-.106.024-1.793 1.14-5.061 3.345-.48.33-.913.49-1.302.48-.428-.008-1.252-.241-1.865-.44-.752-.245-1.349-.374-1.297-.789.027-.216.325-.437.893-.663 3.498-1.524 5.83-2.529 6.998-3.014 3.332-1.386 4.025-1.627 4.476-1.635z") }
    val Gmail by lazy { filled("gm", "M24 5.457v13.909c0 .904-.732 1.636-1.636 1.636h-3.819V11.73L12 16.64l-6.545-4.91v9.273H1.636A1.636 1.636 0 0 1 0 19.366V5.457c0-2.023 2.309-3.178 3.927-1.964L5.455 4.64 12 9.548l6.545-4.91 1.528-1.145C21.69 2.28 24 3.434 24 5.457z") }
    val Discord by lazy { filled("dc", "M20.317 4.3698a19.7913 19.7913 0 00-4.8851-1.5152.0741.0741 0 00-.0785.0371c-.211.3753-.4447.8648-.6083 1.2495-1.8447-.2762-3.68-.2762-5.4868 0-.1636-.3933-.4058-.8742-.6177-1.2495a.077.077 0 00-.0785-.037 19.7363 19.7363 0 00-4.8852 1.515.0699.0699 0 00-.0321.0277C.5334 9.0458-.319 13.5799.0992 18.0578a.0824.0824 0 00.0312.0561c2.0528 1.5076 4.0413 2.4228 5.9929 3.0294a.0777.0777 0 00.0842-.0276c.4616-.6304.8731-1.2952 1.226-1.9942a.076.076 0 00-.0416-.1057c-.6528-.2476-1.2743-.5495-1.8722-.8923a.077.077 0 01-.0076-.1277c.1258-.0943.2517-.1923.3718-.2914a.0743.0743 0 01.0776-.0105c3.9278 1.7933 8.18 1.7933 12.0614 0a.0739.0739 0 01.0785.0095c.1202.099.246.1981.3728.2924a.077.077 0 01-.0066.1276 12.2986 12.2986 0 01-1.873.8914.0766.0766 0 00-.0407.1067c.3604.698.7719 1.3628 1.225 1.9932a.076.076 0 00.0842.0286c1.961-.6067 3.9495-1.5219 6.0023-3.0294a.077.077 0 00.0313-.0552c.5004-5.177-.8382-9.6739-3.5485-13.6604a.061.061 0 00-.0312-.0286zM8.02 15.3312c-1.1825 0-2.1569-1.0857-2.1569-2.419 0-1.3332.9555-2.4189 2.157-2.4189 1.2108 0 2.1757 1.0952 2.1568 2.419 0 1.3332-.9555 2.4189-2.1569 2.4189zm7.9748 0c-1.1825 0-2.1569-1.0857-2.1569-2.419 0-1.3332.9554-2.4189 2.1569-2.4189 1.2108 0 2.1757 1.0952 2.1568 2.419 0 1.3332-.946 2.4189-2.1568 2.4189Z") }

    /** Glyphs for the services without a mark of their own: one 1.6 stroke, round ends, drawn in white on a tile. */
    val Envelope by lazy { stroked("env", "M4.5 6.5h15v11h-15z", "M5 7l7 5.5L19 7") }
    val Hash by lazy { stroked("hash", "M9.5 4.5v15M14.5 4.5v15M4.5 9.5h15M4.5 14.5h15") }
    val Bubble by lazy { stroked("sms", "M5 6.5h14v9H10l-4 3v-3H5z") }
    val Loop by lazy { stroked("loop", "M7 9a5 5 0 0 1 9-1.5", "M17 15a5 5 0 0 1-9 1.5", "M16.5 4.5v3.5H13", "M7.5 19.5V16H11") }

    fun markOf(brand: ChannelBrand): ImageVector? = when (brand) {
        ChannelBrand.WhatsApp -> WhatsApp
        ChannelBrand.Telegram -> Telegram
        ChannelBrand.Gmail -> Gmail
        ChannelBrand.Discord -> Discord
        else -> null
    }

    fun glyphOf(brand: ChannelBrand): ImageVector = when (brand) {
        ChannelBrand.Slack -> Hash
        ChannelBrand.Sms -> Bubble
        ChannelBrand.Loopback -> Loop
        else -> Envelope
    }

    private fun filled(name: String, d: String): ImageVector =
        ImageVector.Builder("channels.brand.$name", 24.dp, 24.dp, 24f, 24f)
            .addPath(PathParser().parsePathString(d).toNodes(), fill = SolidColor(Color.Black))
            .build()

    private fun stroked(name: String, vararg paths: String): ImageVector {
        val b = ImageVector.Builder("channels.brand.$name", 24.dp, 24.dp, 24f, 24f)
        for (d in paths) {
            b.addPath(
                PathParser().parsePathString(d).toNodes(), fill = null, stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.6f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
            )
        }
        return b.build()
    }
}

/**
 * A service's icon at [size]: its own logo in its brand colour where it has one (WhatsApp, Telegram, Gmail, Discord),
 * else a white glyph on a tile of its tone. Decoration: the text beside it names the service.
 */
@Composable
fun ChannelBrandIcon(brand: ChannelBrand, size: Dp, modifier: Modifier = Modifier) {
    val mark = ChannelBrandMarks.markOf(brand)
    if (mark != null) {
        Icon(mark, contentDescription = null, tint = brand.tone, modifier = modifier.size(size).clearAndSetSemantics {})
        return
    }
    Box(
        modifier.size(size).clip(RoundedCornerShape(size * 0.26f)).background(brand.tone).clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        Icon(ChannelBrandMarks.glyphOf(brand), contentDescription = null, tint = Color.White, modifier = Modifier.size(size * if (size < 20.dp) 0.7f else 0.62f))
    }
}

// Settings ▸ Channels (#182): the prototype's own pieces (channels.css), built on the Settings kit's tones — the
// service tiles, the account card with its rooms, the radio-option cards, the warning and info boxes, the steps bar,
// the accent button. Glyphs are the prototype's, drawn like KitGlyphs (1.5 stroke on a 24 grid, round ends).
package dev.supermux.ui.settings.channels

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.StringKey
import dev.supermux.ui.i18n.localized
import dev.supermux.ui.settings.kit.KitGlyphs
import dev.supermux.ui.settings.kit.kitColors
import dev.supermux.ui.settings.kit.kitFocusRing
import dev.supermux.ui.settings.kit.kitMetrics

/** The prototype's glyphs that the kit does not have yet. */
object ChannelGlyphs {
    val Plug by lazy { g("plug", "M9 3.5v4M15 3.5v4M7 7.5h10v3a5 5 0 0 1-10 0z", "M12 15.5v5") }
    val Chat by lazy { g("chat", "M5 6.5h14a1.5 1.5 0 0 1 1.5 1.5v8a1.5 1.5 0 0 1-1.5 1.5H10l-4 3v-3H5A1.5 1.5 0 0 1 3.5 16V8A1.5 1.5 0 0 1 5 6.5z") }
    val Group by lazy { g("group", circle(9f, 9f, 3f), "M3.5 19c.8-2.8 2.9-4.5 5.5-4.5s4.7 1.7 5.5 4.5", circle(16.5f, 9.5f, 2.5f), "M15.5 14.6c2.3-.3 4.3 1.1 5 3.9") }
    val At by lazy { g("at", circle(12f, 12f, 3.5f), "M15.5 12v1.5a2.5 2.5 0 0 0 5 0V12a8.5 8.5 0 1 0-3.4 6.8") }
    val Clock by lazy { g("clock", circle(12f, 12f, 8f), "M12 7.5V12l3 2") }
    val Bolt by lazy { g("bolt", "M13 3.5L6 13.5h5.5L10.5 20.5l7-10H12z") }
    val Send by lazy { g("send", "M4.5 12L19.5 5l-4 14-3.5-5.5z", "M12 13.5l7.5-8.5") }
    val Hand by lazy { g("hand", "M8 12V6.5a1.5 1.5 0 0 1 3 0V11", "M11 11V5a1.5 1.5 0 0 1 3 0v6", "M14 11V6.5a1.5 1.5 0 0 1 3 0V14a6 6 0 0 1-6 6h-.5a5.5 5.5 0 0 1-4.6-2.5L3.8 14a1.5 1.5 0 0 1 2.4-1.8L8 14") }
    val Eye by lazy { g("eye", "M2.5 12S6 5.5 12 5.5 21.5 12 21.5 12 18 18.5 12 18.5 2.5 12 2.5 12z", circle(12f, 12f, 2.8f)) }
    val Tag by lazy { g("tag", "M4 4.5h7l9 9-6.5 6.5-9-9z", "M8 8.5h.01") }
    val Users by lazy { g("users", circle(12f, 8.5f, 3.5f), "M5 19.5c1.2-3.2 3.8-5 7-5s5.8 1.8 7 5") }
    val Team by lazy { g("team", circle(8f, 9f, 2.6f), circle(16f, 9f, 2.6f), "M3 18.5c.7-2.4 2.6-3.8 5-3.8s4.3 1.4 5 3.8", "M11 18.5c.7-2.4 2.6-3.8 5-3.8s4.3 1.4 5 3.8") }
    val Warn by lazy { g("warnTri", "M12 4l9 15.5H3z", "M12 10v4", "M12 16.8h.01") }

    /** The service marks: flat glyphs drawn by hand for the brand-coloured tiles (no logos copied). */
    val WhatsApp by lazy { g("svcWa", "M12 4.5a7.5 7.5 0 0 0-6.4 11.4L4.5 19.5l3.7-1A7.5 7.5 0 1 0 12 4.5z", "M9.3 8.8c.3 2.6 2.6 5.1 5.4 5.6l1-1.1-1.6-.9-.7.6c-1-.4-1.9-1.3-2.3-2.3l.6-.7-.9-1.6z", stroke = 1.6f) }
    val Telegram by lazy { g("svcTg", "M4.5 11.5l14.5-6-2.5 13-4.5-3.5-2.5 2.5v-4l6.5-6-8 5z", stroke = 1.6f) }
    val Email by lazy { g("svcEm", "M4.5 6.5h15v11h-15z", "M5 7l7 5.5L19 7", stroke = 1.6f) }
    val Slack by lazy { g("svcSl", "M9.5 4.5v15M14.5 4.5v15M4.5 9.5h15M4.5 14.5h15", stroke = 1.6f) }
    val Discord by lazy { g("svcDc", "M7 7.5c3-1.3 7-1.3 10 0l1.5 8.5c-1.6 1.3-3.3 2-4.5 2l-.8-1.5M7 7.5L5.5 16c1.6 1.3 3.3 2 4.5 2l.8-1.5", "M9.5 12.5h.01M14.5 12.5h.01", stroke = 1.6f) }
    val Sms by lazy { g("svcSms", "M5 6.5h14v9H10l-4 3v-3H5z", stroke = 1.6f) }
    val Loop by lazy { g("svcLo", "M7 9a5 5 0 0 1 9-1.5", "M17 15a5 5 0 0 1-9 1.5", "M16.5 4.5v3.5H13", "M7.5 19.5V16H11", stroke = 1.6f) }

    private fun g(name: String, vararg paths: String, stroke: Float = 1.5f): ImageVector {
        val b = ImageVector.Builder(
            name = "channels.$name", defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f,
        )
        for (d in paths) {
            b.addPath(
                pathData = PathParser().parsePathString(d).toNodes(),
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = stroke,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            )
        }
        return b.build()
    }

    private fun circle(cx: Float, cy: Float, r: Float) =
        "M${cx - r} ${cy}a$r $r 0 1 0 ${2 * r} 0a$r $r 0 1 0 ${-2 * r} 0"
}

/** A service's brand tone and glyph: flat tiles, the prototype's colours. */
internal fun ServiceMark.tone(): Color = when (this) {
    ServiceMark.WhatsApp -> Color(0xFF25A35A)
    ServiceMark.Telegram -> Color(0xFF2A8FD0)
    ServiceMark.Email -> Color(0xFF7A6A58)
    ServiceMark.Slack -> Color(0xFF6B3F74)
    ServiceMark.Discord -> Color(0xFF5865C8)
    ServiceMark.Sms -> Color(0xFF4C7A3C)
    ServiceMark.Loopback -> Color(0xFF6B7280)
}

internal fun ServiceMark.glyph(): ImageVector = when (this) {
    ServiceMark.WhatsApp -> ChannelGlyphs.WhatsApp
    ServiceMark.Telegram -> ChannelGlyphs.Telegram
    ServiceMark.Email -> ChannelGlyphs.Email
    ServiceMark.Slack -> ChannelGlyphs.Slack
    ServiceMark.Discord -> ChannelGlyphs.Discord
    ServiceMark.Sms -> ChannelGlyphs.Sms
    ServiceMark.Loopback -> ChannelGlyphs.Loop
}

internal fun ServiceMark.nameKey(): StringKey = when (this) {
    ServiceMark.WhatsApp -> Str.ch_svc_whatsapp
    ServiceMark.Telegram -> Str.ch_svc_telegram
    ServiceMark.Email -> Str.ch_svc_email
    ServiceMark.Slack -> Str.ch_svc_slack
    ServiceMark.Discord -> Str.ch_svc_discord
    ServiceMark.Sms -> Str.ch_svc_sms
    ServiceMark.Loopback -> Str.ch_svc_loopback
}

/** `.ch-tile`: the service's glyph in white on its tone, corners at 26% of the side. Decoration: the title names it. */
@Composable
internal fun ServiceTile(mark: ServiceMark, size: Dp, modifier: Modifier = Modifier) {
    Box(
        modifier.size(size).clip(RoundedCornerShape(size * 0.26f)).background(mark.tone()).clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        Icon(mark.glyph(), contentDescription = null, tint = Color.White, modifier = Modifier.size(size * if (size < 20.dp) 0.7f else 0.62f))
    }
}

/** `.ch-dot`: 7 dp, ok-green when connected, warning when it needs you, faint otherwise. */
@Composable
internal fun StatusDot(tone: Color, modifier: Modifier = Modifier) {
    Box(modifier.size(7.dp).clip(CircleShape).background(tone))
}

/** `.ch-chip`: a small pill on the wash ("Team", "Personal", "Free · 1 minute"). */
@Composable
internal fun Chip(text: String, modifier: Modifier = Modifier, leading: ImageVector? = null) {
    val c = kitColors()
    Row(
        modifier.height(20.dp).clip(RoundedCornerShape(10.dp)).background(c.wash).padding(horizontal = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (leading != null) Icon(leading, contentDescription = null, tint = c.dim, modifier = Modifier.size(13.dp))
        Text(text, fontSize = 11.sp, color = c.dim, maxLines = 1)
    }
}

/** `.ch-box` / `.ch-box.warn`: a tinted box with a glyph, a bold line and the reason under it. */
@Composable
internal fun NoteBox(title: String, text: String, warn: Boolean, modifier: Modifier = Modifier) {
    val c = kitColors()
    val bg = if (warn) c.warn.copy(alpha = 0.13f).compositeOver(c.pane) else c.wash
    Row(
        modifier.fillMaxWidth().padding(top = 12.dp, bottom = 2.dp).clip(RoundedCornerShape(8.dp)).background(bg)
            .padding(horizontal = 13.dp, vertical = 11.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            if (warn) ChannelGlyphs.Warn else KitGlyphs.Shield,
            contentDescription = null,
            tint = if (warn) c.warn else c.dim,
            modifier = Modifier.padding(top = 1.dp).size(18.dp),
        )
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 12.5.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold, color = c.text)
            Text(text, fontSize = 12.sp, lineHeight = 17.5.sp, color = c.dim)
        }
    }
}

/** `.ch-hint`: a faint paragraph under a group. */
@Composable
internal fun Hint(text: String, modifier: Modifier = Modifier) {
    Text(text, fontSize = 12.sp, lineHeight = 18.sp, color = kitColors().faint, modifier = modifier.padding(top = 8.dp))
}

/** `.ch-conn` / `.ch-opts` / `.ch-pick`: rows inside a hairline box with 8 dp corners; [content] draws the rows. */
@Composable
internal fun BoxedList(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val c = kitColors()
    val shape = RoundedCornerShape(8.dp)
    Column(modifier.fillMaxWidth().clip(shape).border(1.dp, c.line, shape), content = content)
}

/** A row's hover and press wash, and its click, with the focus ring. */
@Composable
internal fun Modifier.rowClick(onClick: (() -> Unit)?, role: Role = Role.Button, selected: Boolean = false): Modifier {
    if (onClick == null) return this
    val c = kitColors()
    val src = remember { MutableInteractionSource() }
    val hovered by src.collectIsHoveredAsState()
    val pressed by src.collectIsPressedAsState()
    return this
        .background(if (hovered || pressed) c.hover else Color.Transparent)
        .clickable(interactionSource = src, indication = null, role = role, onClick = onClick)
        .kitFocusRing(src, RoundedCornerShape(4.dp))
        .then(if (role == Role.RadioButton) Modifier.semantics { this.selected = selected } else Modifier)
}

/** `.ra`: the radio mark of an option card. */
@Composable
internal fun RadioMark(on: Boolean) {
    val c = kitColors()
    Box(
        Modifier.padding(top = 2.dp).size(16.dp).clip(CircleShape).border(1.dp, if (on) c.accent else c.faint, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (on) Box(Modifier.size(8.dp).clip(CircleShape).background(c.accent))
    }
}

/** One choice of a `.ch-opts` group: radio, glyph, bold name and what it means. */
@Composable
internal fun OptionCard(
    title: String,
    text: String,
    glyph: ImageVector,
    on: Boolean,
    onClick: () -> Unit,
    first: Boolean,
    modifier: Modifier = Modifier,
) {
    val c = kitColors()
    val m = kitMetrics()
    Column(modifier.fillMaxWidth()) {
        if (!first) Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))
        Row(
            Modifier.fillMaxWidth().background(if (on) c.wash else Color.Transparent)
                .rowClick(onClick, Role.RadioButton, on)
                .heightIn(min = if (m.phone) 48.dp else 0.dp)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            RadioMark(on)
            Icon(glyph, contentDescription = null, tint = c.dim, modifier = Modifier.padding(top = 1.dp).size(17.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontSize = if (m.phone) 14.5.sp else 13.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium, color = c.text)
                Text(text, fontSize = if (m.phone) 12.5.sp else 12.sp, lineHeight = if (m.phone) 18.sp else 17.sp, color = c.dim)
            }
        }
    }
}

/** `.kgb.acc`: the one filled button of a step ("Continue", "Add 2 rooms", "Let them in"). */
@Composable
internal fun AccentButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leading: ImageVector? = null,
    tall: Boolean = true,
) {
    val c = kitColors()
    val m = kitMetrics()
    val src = remember { MutableInteractionSource() }
    val hovered by src.collectIsHoveredAsState()
    val shape = RoundedCornerShape(6.dp)
    Row(
        modifier
            .heightIn(min = if (tall) (if (m.phone) 36.dp else 30.dp) else (if (m.phone) 32.dp else 28.dp))
            .alpha(if (enabled) 1f else 0.4f)
            .clip(shape)
            .background(if (hovered && enabled) c.accent.copy(alpha = 0.88f) else c.accent)
            .clickable(interactionSource = src, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .kitFocusRing(src, shape)
            .padding(horizontal = if (tall) 14.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (leading != null) Icon(leading, contentDescription = null, tint = c.onAccent, modifier = Modifier.size(14.dp))
        Text(text, fontSize = m.control, color = c.onAccent, maxLines = 1)
    }
}

/** `.ch-steps`: Service · How · Connect · Rooms, done ones checked in the accent, the current one filled. */
@Composable
internal fun StepsBar(current: AddStep, modifier: Modifier = Modifier) {
    val c = kitColors()
    val m = kitMetrics()
    val names = listOf(Str.ch_step_service, Str.ch_step_how, Str.ch_step_connect, Str.ch_step_rooms)
    Row(
        modifier.fillMaxWidth().padding(top = 12.dp, bottom = 16.dp).testTag("channels_steps"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (m.phone) 5.dp else 8.dp),
    ) {
        AddStep.entries.forEachIndexed { i, step ->
            if (i > 0) Box(Modifier.width(if (m.phone) 8.dp else 18.dp).height(1.dp).background(c.line))
            val done = step.ordinal < current.ordinal
            val on = step == current
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(
                    Modifier.size(18.dp).clip(CircleShape)
                        .background(if (on) c.accent else Color.Transparent)
                        .then(if (on) Modifier else Modifier.border(1.dp, if (done) c.accent else c.line, CircleShape)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (done) Icon(KitGlyphs.Check, contentDescription = null, tint = c.accent, modifier = Modifier.size(12.dp))
                    else Text("${i + 1}", fontSize = 11.sp, color = if (on) c.onAccent else c.faint)
                }
                Text(
                    localized(names[i]),
                    fontSize = if (m.phone) 11.5.sp else 12.sp,
                    color = when {
                        on -> c.text
                        done -> c.dim
                        else -> c.faint
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** `.ch-nav`: Back on the left, the step's buttons on the right. */
@Composable
internal fun StepNav(onBack: (() -> Unit)?, modifier: Modifier = Modifier, buttons: @Composable RowScope.() -> Unit) {
    Row(
        modifier.fillMaxWidth().padding(top = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (onBack != null) {
            dev.supermux.ui.settings.kit.KitTextAction(localized(Str.ch_back), onBack, Modifier.testTag("channels_add_back"))
        }
        Box(Modifier.weight(1f))
        buttons()
    }
}

/**
 * What to paste into the service after connecting (WhatsApp Business: Meta's webhook), read from the broker; nothing
 * when the account needs nothing.
 */
@Composable
internal fun SetupPanel(repo: ChannelsRepository, accountId: String, modifier: Modifier = Modifier) {
    val c = kitColors()
    var setup by androidx.compose.runtime.remember(accountId) { androidx.compose.runtime.mutableStateOf<dev.supermux.proto.ChannelAccountSetup?>(null) }
    androidx.compose.runtime.LaunchedEffect(accountId) {
        setup = (repo.setup(accountId) as? ChannelsResult.Ok)?.value
    }
    val s = setup ?: return
    Column(
        modifier.fillMaxWidth().padding(top = 12.dp).clip(RoundedCornerShape(8.dp)).border(1.dp, c.line, RoundedCornerShape(8.dp))
            .padding(horizontal = 13.dp, vertical = 11.dp).testTag("channels_setup"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(localized(Str.ch_hook_title), fontSize = 12.5.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold, color = c.text)
        Text(localized(Str.ch_hook_text, s.fields.joinToString(", ").ifEmpty { "messages" }), fontSize = 12.sp, lineHeight = 17.5.sp, color = c.dim)
        Text(localized(Str.ch_hook_url), fontSize = 12.sp, color = c.dim, modifier = Modifier.padding(top = 4.dp))
        val url = s.callback_url
        if (url != null) {
            dev.supermux.ui.settings.kit.KitCopyCommand(url, Modifier.testTag("channels_setup_url"))
        } else {
            // No public address yet: Meta can only reach this machine through the relay.
            Text(localized(Str.ch_hook_no_url), fontSize = 12.sp, lineHeight = 17.5.sp, color = c.warn, modifier = Modifier.testTag("channels_setup_no_url"))
        }
        s.verify_token?.let {
            Text(localized(Str.ch_hook_token), fontSize = 12.sp, color = c.dim, modifier = Modifier.padding(top = 4.dp))
            dev.supermux.ui.settings.kit.KitCopyCommand(it, Modifier.testTag("channels_setup_token"))
        }
    }
}

// The Settings kit's item lists (#97): providers, logins, accounts, language servers, devices, links — a mark,
// a title and a subtitle, and a quiet status or one ghost button at the end. The prototype's `.items` / `.it`.
package dev.supermux.ui.settings.kit

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** What leads an item: two letters, a glyph, or the "+" of an add row. */
sealed interface KitMark {
    data class Letters(val text: String) : KitMark
    data class Glyph(val vector: ImageVector) : KitMark
    data object Add : KitMark
}

/** A list of [KitItem]s: a hairline above the first. */
@Composable
fun KitItemList(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth()) {
        KitHairline()
        content()
    }
}

/**
 * One item. [onClick] makes the whole item open something (a chevron shows unless it is an add row); the
 * [trailing] slot holds a [KitItemStatus] or a [KitGhostButton]; [below] is more about it under the title (a login's
 * usage meters), lined up with the title.
 */
@Composable
fun KitItem(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    /** The subtitle in the warning tone ("Sign-in expired"). */
    subtitleWarn: Boolean = false,
    mark: KitMark? = null,
    onClick: (() -> Unit)? = null,
    indent: Boolean = false,
    /** A small accent word after the title ("This device"). */
    titleBadge: String? = null,
    /** The subtitle with parts in their own tone ("From “chat” · Public: anyone with the link"); wins over [subtitle]. */
    subtitleRich: AnnotatedString? = null,
    /** The title in the dim tone and the mark faint: an item kept out of reach (a worktree with changes). */
    muted: Boolean = false,
    below: (@Composable ColumnScope.() -> Unit)? = null,
    /** A clickable item's ›: it opens something. Off for an item that is one choice among several (a ✓ marks it). */
    chevron: Boolean = true,
    /** A click's role: [Role.RadioButton] for one choice among several. */
    role: Role = Role.Button,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    val c = kitColors()
    val m = kitMetrics()
    val add = mark == KitMark.Add
    val src = remember { MutableInteractionSource() }
    val click = if (onClick != null) {
        Modifier
            .clickable(interactionSource = src, indication = null, role = role, onClick = onClick)
            .kitFocusRing(src, RoundedCornerShape(4.dp))
    } else {
        Modifier
    }
    Column(modifier.fillMaxWidth().then(click)) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = if (m.phone) 48.dp else 0.dp)
                .padding(start = if (indent) 38.dp else 0.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (mark != null) KitMarkBox(mark, muted)
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        title,
                        fontSize = m.label,
                        color = when {
                            add -> c.accent
                            muted -> c.dim
                            else -> c.text
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (titleBadge != null) {
                        Text(titleBadge, fontSize = 11.sp, color = c.accent, maxLines = 1, modifier = Modifier.padding(start = 8.dp))
                    }
                }
                if (subtitleRich != null) {
                    Text(
                        subtitleRich,
                        fontSize = m.desc,
                        color = c.dim,
                        maxLines = if (m.phone) 3 else 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 1.dp),
                    )
                } else if (subtitle != null) {
                    Text(
                        subtitle,
                        fontSize = m.desc,
                        color = if (subtitleWarn) c.warn else c.dim,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 1.dp),
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp), content = trailing)
            if (onClick != null && !add && chevron) Icon(KitGlyphs.Chevron, contentDescription = null, tint = c.faint, modifier = Modifier.size(14.dp))
        }
        if (below != null) {
            val start = (if (indent) 38.dp else 0.dp) + (if (mark != null) 38.dp else 0.dp)
            Column(Modifier.fillMaxWidth().padding(start = start, bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp), content = below)
        }
        KitHairline()
    }
}

/** The mark is decoration: the title names the item, so screen readers skip the letters. */
@Composable
private fun KitMarkBox(mark: KitMark, muted: Boolean = false) {
    val c = kitColors()
    Box(
        Modifier.size(26.dp).border(1.dp, c.line, RoundedCornerShape(7.dp)).clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        when (mark) {
            is KitMark.Letters -> Text(mark.text, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, color = c.dim)
            is KitMark.Glyph -> Icon(mark.vector, contentDescription = null, tint = if (muted) c.faint else c.dim, modifier = Modifier.size(15.dp))
            KitMark.Add -> Icon(KitGlyphs.Plus, contentDescription = null, tint = c.accent, modifier = Modifier.size(15.dp))
        }
    }
}

/** "● Ready", "Sign in again" (warning tone, no dot), "You"; announced politely when it changes. */
@Composable
fun KitItemStatus(text: String, dot: KitDot? = null, warn: Boolean = false, modifier: Modifier = Modifier) {
    val c = kitColors()
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (dot != null && !warn) KitDotMark(dot)
        Text(
            text,
            fontSize = kitMetrics().desc,
            color = if (warn) c.warn else c.dim,
            maxLines = 1,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

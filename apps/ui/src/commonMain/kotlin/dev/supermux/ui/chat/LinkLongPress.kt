package dev.supermux.ui.chat

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLayoutResult

/** The web link (`LinkAnnotation.Url`) under [position], if any. A file link is not one. */
internal fun webLinkAt(text: AnnotatedString, layout: TextLayoutResult, position: Offset): AnnotatedString.Range<LinkAnnotation.Url>? {
    if (text.isEmpty()) return null
    val offset = layout.getOffsetForPosition(position).coerceAtMost(text.length - 1)
    // getOffsetForPosition clamps to the nearest character: a press in the blank after a line is not on its link.
    if (!layout.getBoundingBox(offset).contains(position)) return null
    val link = text.getLinkAnnotations(offset, offset + 1).firstOrNull() ?: return null
    val url = link.item as? LinkAnnotation.Url ?: return null
    return AnnotatedString.Range(url, link.start, link.end)
}

private enum class LinkPress { Tap, Gone }

/**
 * #199: a LONG press on a web link opens it in the device's own browser ([openExternally]: Android's ACTION_VIEW,
 * iOS's UIApplication.open, the desktop's system browser); a tap still runs the link's own handler (the built-in
 * Browser). Touch and pen only: a mouse keeps its click, ⌘/Ctrl-click and right-click → Copy exactly as before.
 *
 * Out of the box a long press on a link inside a `SelectionContainer` starts a text selection, and outside one the
 * link's own clickable fires on release. Both wait for an UNCONSUMED down (the selection's `changedToDown()`, the
 * clickable's `awaitFirstDown()`), so a press that lands on a link is consumed here, in the Initial pass before
 * either sees it, and this modifier owns that press: a tap runs the link, a hold opens it outside, a move past the
 * touch slop lets go (scrolling ignores a consumed down, so the list still scrolls). A press on plain text is never
 * touched, so a long press there still selects.
 */
internal fun Modifier.longPressOpensLinksExternally(
    text: AnnotatedString,
    layout: () -> TextLayoutResult?,
    haptics: HapticFeedback?,
    openExternally: (String) -> Unit,
): Modifier = pointerInput(text) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = true, pass = PointerEventPass.Initial)
        if (down.type == PointerType.Mouse) return@awaitEachGesture
        val link = layout()?.let { webLinkAt(text, it, down.position) }
        println("[#199] down ${down.type} at ${down.position} layout=${layout() != null} link=${link?.item?.url}")
        if (link == null) return@awaitEachGesture
        down.consume()
        val slop = viewConfiguration.touchSlop
        val press = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
            var result: LinkPress? = null
            while (result == null) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == down.id }
                result = when {
                    // An event about other pointers only (a synthetic hover move, say) says nothing about this finger.
                    change == null -> null
                    // A second finger down (a pinch), or another handler taking this one: not ours any more.
                    event.changes.any { it.id != down.id && it.pressed } -> LinkPress.Gone
                    change.changedToUpIgnoreConsumed() -> LinkPress.Tap.also { change.consume() }
                    change.isConsumed || (change.position - down.position).getDistance() > slop -> LinkPress.Gone
                    else -> null
                }
                println("[#199] ${event.type} n=${event.changes.size} mine=${change != null} pressed=${change?.pressed} consumed=${change?.isConsumed} d=${change?.let { (it.position - down.position).getDistance() }} slop=$slop -> $result")
            }
            result
        }
        println("[#199] press=$press")
        when (press) {
            LinkPress.Tap -> link.item.linkInteractionListener?.onClick(link.item)
            LinkPress.Gone -> Unit
            null -> {
                haptics?.performHapticFeedback(HapticFeedbackType.LongPress)
                openExternally(link.item.url)
                // The rest of this press is spent: nothing under it (a row's menu, the list) acts on the lift or a drag.
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    event.changes.forEach { it.consume() }
                    if (event.changes.none { it.pressed }) break
                }
            }
        }
    }
}

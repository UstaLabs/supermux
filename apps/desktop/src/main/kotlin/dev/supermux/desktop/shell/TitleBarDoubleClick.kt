// Double-click on the EMPTY title band does what the OS's own title bar does (#168, GitHub #84).
//
// The registered drag regions (sidebar band, tab-strip tails, the onboarding band) already get the
// native action: JBR's title bar on macOS (which reads AppleActionOnDoubleClick itself) and Windows,
// BandDragListener on Linux. The rest of the band (Settings, an empty workspace, the gaps around a
// header's title) is Compose content, so this listens there instead, at the window root and after
// every child: a double-click that no child consumed (a button, a tab, a text field all do) and that
// lands on no hole is a double-click on empty chrome.
package dev.supermux.desktop.shell

import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.awtEventOrNull
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import dev.supermux.desktop.DesktopDebug
import dev.supermux.desktop.platform.DesktopOs
import dev.supermux.desktop.platform.OsCommand
import java.awt.Frame
import java.awt.EventQueue
import java.util.concurrent.TimeUnit

/** What a double-click on the title bar does, per the OS (and on macOS / Linux, the user's setting). */
enum class TitleBarAction { ToggleMaximise, Minimise, None }

object TitleBarDoubleClick {
    /** macOS `AppleActionOnDoubleClick`, read as JBR's own title bar reads it: Minimize, None, else zoom. */
    fun macAction(value: String?): TitleBarAction = when (value?.trim()?.lowercase()) {
        "minimize" -> TitleBarAction.Minimise
        "none" -> TitleBarAction.None
        else -> TitleBarAction.ToggleMaximise
    }

    /** GNOME's `action-double-click-titlebar` (gsettings prints it quoted). Unknown or unread: maximise. */
    fun gnomeAction(value: String?): TitleBarAction = when (value?.trim()?.trim('\'')) {
        "minimize" -> TitleBarAction.Minimise
        "none", "lower", "menu" -> TitleBarAction.None
        else -> TitleBarAction.ToggleMaximise
    }

    /** KDE's kwinrc `[Windows] TitlebarDoubleClickCommand`. Unknown or unread: maximise (KDE's default). */
    fun kdeAction(value: String?): TitleBarAction = when (value?.trim()?.lowercase()) {
        "minimize" -> TitleBarAction.Minimise
        "nothing", "shade", "lower", "close", "onalldesktops", "operationsmenu" -> TitleBarAction.None
        else -> TitleBarAction.ToggleMaximise
    }

    /** Whether a double-click at [p] (window-root px) is on empty band chrome that this listener owns. */
    fun hits(p: Offset, bandHeightPx: Float, regions: MacChromeRegions): Boolean =
        p.y >= 0f && p.y < bandHeightPx && !regions.allowsNativeDrag(p) && !regions.isHole(p)

    fun apply(action: TitleBarAction, target: WindowControlTarget) {
        when (action) {
            TitleBarAction.ToggleMaximise -> WindowControlActions.toggleMaximise(target)
            TitleBarAction.Minimise -> WindowControlActions.minimise(target)
            TitleBarAction.None -> Unit
        }
    }

    /**
     * The system action on [frame]: the setting is read off the event thread (a short command), the
     * action applied back on it. Windows has no setting: maximise / restore, from a snapped window too.
     */
    fun perform(frame: Frame) {
        if (DesktopOs.current == DesktopOs.MACOS && frame.isNativeMacFullscreen()) return
        Thread({
            val action = runCatching { systemAction() }.getOrDefault(TitleBarAction.ToggleMaximise)
            DesktopDebug.log("TitleBarDoubleClick", "double-click on the title band: $action")
            EventQueue.invokeLater { apply(action, FrameControlTarget(frame)) }
        }, "title-bar-double-click").apply { isDaemon = true }.start()
    }

    private fun systemAction(): TitleBarAction = when (DesktopOs.current) {
        DesktopOs.MACOS -> macAction(read("defaults", "read", "-g", "AppleActionOnDoubleClick"))
        DesktopOs.LINUX -> linuxAction()
        else -> TitleBarAction.ToggleMaximise
    }

    private fun linuxAction(): TitleBarAction {
        val desktop = System.getenv("XDG_CURRENT_DESKTOP").orEmpty().uppercase()
        if ("KDE" in desktop) {
            val kde = read("kreadconfig6", "--file", "kwinrc", "--group", "Windows", "--key", "TitlebarDoubleClickCommand")
                ?: read("kreadconfig5", "--file", "kwinrc", "--group", "Windows", "--key", "TitlebarDoubleClickCommand")
            return kdeAction(kde)
        }
        return gnomeAction(read("gsettings", "get", "org.gnome.desktop.wm.preferences", "action-double-click-titlebar"))
    }

    /** One line a command prints, or null when it is missing, fails or is slow. */
    private fun read(vararg argv: String): String? = runCatching {
        val p = OsCommand(argv.toList()).start(output = ProcessBuilder.Redirect.PIPE, errors = ProcessBuilder.Redirect.DISCARD)
        if (!p.waitFor(2, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            return null
        }
        if (p.exitValue() != 0) return null
        p.inputStream.bufferedReader().readText().trim().ifEmpty { null }
    }.getOrNull()
}

/**
 * Calls [onDoubleClick] for a primary double-click on the band's empty chrome ([TitleBarDoubleClick.hits]):
 * neither press nor release consumed by a child, no travel between them. Put on the window's root, so its
 * coordinates are the regions'. The click count is the OS's (its double-click time) when there is an AWT event.
 */
fun Modifier.titleBarDoubleClick(regions: MacChromeRegions, bandHeight: Dp, onDoubleClick: () -> Unit): Modifier =
    pointerInput(regions, bandHeight) {
        val band = bandHeight.toPx()
        val slop = viewConfiguration.touchSlop
        val timeout = viewConfiguration.doubleTapTimeoutMillis
        awaitPointerEventScope {
            var press: Offset? = null
            var lastUpAt = Long.MIN_VALUE / 2
            var lastUpPos = Offset.Zero
            while (true) {
                val e = awaitPointerEvent()
                val c = e.changes.singleOrNull() ?: continue
                when (e.type) {
                    PointerEventType.Press -> press = c.position.takeIf {
                        e.buttons.isPrimaryPressed && !c.isConsumed && TitleBarDoubleClick.hits(it, band, regions)
                    }
                    PointerEventType.Release -> {
                        val from = press ?: run { lastUpAt = Long.MIN_VALUE / 2; null }
                        press = null
                        if (from == null) continue
                        if (c.isConsumed || (c.position - from).getDistance() > slop) {
                            lastUpAt = Long.MIN_VALUE / 2
                            continue
                        }
                        val clicks = e.awtEventOrNull?.clickCount ?: if (
                            c.uptimeMillis - lastUpAt <= timeout && (c.position - lastUpPos).getDistance() <= slop
                        ) 2 else 1
                        lastUpAt = c.uptimeMillis
                        lastUpPos = c.position
                        if (clicks == 2) {
                            lastUpAt = Long.MIN_VALUE / 2
                            onDoubleClick()
                        }
                    }
                    else -> Unit
                }
            }
        }
    }

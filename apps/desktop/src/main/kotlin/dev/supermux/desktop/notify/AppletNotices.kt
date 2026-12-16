// #189: an applet's supermux.notify on the desktop, which has no push: the broker sends it over the socket
// (ServerFrame.AppletNotice, only when the person's notification settings let it through) and this shows it as an OS
// notification. A click opens the applet's own window, at the notification's place; a button runs the applet's
// declared action on the host, opening nothing; a "confirm" one opens the applet instead, where it asks.
package dev.supermux.desktop.notify

import dev.supermux.desktop.applets.DesktopApplets
import dev.supermux.proto.AppletNoticeAction
import dev.supermux.proto.ServerFrame
import dev.supermux.state.FleetStore
import dev.supermux.ui.applets.AppletDeepLinks
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.localized
import dev.supermux.ui.push.pushOpenApplet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.swing.SwingUtilities

/** One button as an OS notification shows it. */
internal data class NoticeButton(val title: String, val opensApp: Boolean)

/** How this OS shows a notification that can be clicked, with buttons where it has them. */
internal fun interface AppletToaster {
    /** Shows it; [onAction] runs on the UI thread with null for a click on the notification, else the button's index. */
    fun show(title: String, text: String, buttons: List<NoticeButton>, onAction: (Int?) -> Unit)
}

/** What a click on an applet's notification does (pure: the tests read it). */
internal sealed interface NoticeTap {
    data class Open(val hostId: String, val applet: String, val title: String, val at: String?) : NoticeTap
    data class Run(val hostId: String, val applet: String, val title: String, val action: AppletNoticeAction, val at: String?) : NoticeTap
    /** No applet to open (a route that names none): the main window. */
    data object Main : NoticeTap
}

/** The buttons a notice shows: its actions, at most 3, only when it names the applet it opens. */
internal fun noticeButtons(n: ServerFrame.AppletNotice): List<AppletNoticeAction> =
    if (pushOpenApplet(n.open)?.name == n.applet) n.actions.take(3) else emptyList()

internal fun noticeTap(hostId: String, n: ServerFrame.AppletNotice, button: Int?): NoticeTap {
    val target = pushOpenApplet(n.open)?.takeIf { it.name == n.applet } ?: return NoticeTap.Main
    val action = button?.let { noticeButtons(n).getOrNull(it) }
    return if (action != null && !action.confirm) NoticeTap.Run(hostId, n.applet, n.title, action, target.at)
    else NoticeTap.Open(hostId, target.name, n.title, target.at)
}

internal class AppletNotices(
    private val fleet: FleetStore,
    private val toaster: AppletToaster,
    private val showMain: () -> Unit,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    fun show(hostId: String, n: ServerFrame.AppletNotice) {
        val buttons = noticeButtons(n).map { NoticeButton(it.title, it.confirm) }
        println("[notify] applet=${n.applet} buttons=${buttons.size}") // i18n-ok: a log line
        toaster.show(n.title, n.text, buttons) { i -> act(noticeTap(hostId, n, i)) }
    }

    private fun act(tap: NoticeTap) {
        when (tap) {
            NoticeTap.Main -> showMain()
            is NoticeTap.Open -> SwingUtilities.invokeLater {
                AppletDeepLinks.open(tap.hostId, tap.applet, tap.at)
                DesktopApplets.open(tap.hostId, tap.applet, tap.title)
            }
            is NoticeTap.Run -> scope.launch {
                val app = fleet.appForRecord(tap.hostId)
                val done = app?.appletAction { api -> api.appletWidgetAction(tap.applet, tap.action.action, tap.action.args) }
                    ?: Result.failure(IllegalStateException(localized(Str.applets_widget_host_unreachable)))
                done.onSuccess { println("[notify] applet action ${tap.applet}/${tap.action.action} done") } // i18n-ok: a log line
                    .onFailure { e ->
                        println("[notify] applet action ${tap.applet}/${tap.action.action} failed: ${e.message}") // i18n-ok: a log line
                        val text = localized(Str.applets_notify_action_failed, tap.action.title, e.message ?: "")
                        toaster.show(tap.title, text, emptyList()) { act(NoticeTap.Open(tap.hostId, tap.applet, tap.title, tap.at)) }
                    }
            }
        }
    }
}

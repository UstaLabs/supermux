// #189: the OS notifications applet notices are shown with. Linux: org.freedesktop.Notifications with actions (a click
// and up to 3 buttons). macOS: the system's notification centre (MacNoticeCenter). Windows: the tray balloon, which has
// no buttons; a click on it reaches the tray icon's action, which opens the applet when the balloon was an applet's.
package dev.supermux.desktop.notify

import androidx.compose.ui.window.Notification
import androidx.compose.ui.window.TrayState
import dev.supermux.desktop.host.linux.SniTray

/** Linux: the notification server's own buttons; its "default" action is the click. */
internal class FreedesktopToaster(private val tray: SniTray) : AppletToaster {
    override fun show(title: String, text: String, buttons: List<NoticeButton>, onAction: (Int?) -> Unit) {
        tray.notifyWithActions(title, text, buttons.mapIndexed { i, b -> "b$i" to b.title }) { key ->
            when {
                key == "default" -> onAction(null)
                key.startsWith("b") -> key.drop(1).toIntOrNull()?.let(onAction)
            }
        }
    }
}

/**
 * The last balloon's click, when it was an applet's: AWT gives a balloon no click of its own, but on Windows a click on
 * it fires the tray icon's action. Taken once, and only for a minute (after that a click on the icon is just that).
 */
internal object BalloonClicks {
    @Volatile private var pending: Pair<Long, () -> Unit>? = null

    fun set(onClick: () -> Unit) { pending = System.currentTimeMillis() to onClick }

    /** A chat's toast came after it: a click is that toast's now. */
    fun clear() { pending = null }

    /** Runs the pending click and answers true, or false when there is none (or it is stale). */
    fun take(now: Long = System.currentTimeMillis()): Boolean {
        val p = pending ?: return false
        pending = null
        if (now - p.first > 60_000) return false
        p.second()
        return true
    }
}

/** Windows (and a Mac build that can't use the notification centre): the tray balloon, without buttons. */
internal class BalloonToaster(private val trayState: TrayState) : AppletToaster {
    override fun show(title: String, text: String, buttons: List<NoticeButton>, onAction: (Int?) -> Unit) {
        BalloonClicks.set { onAction(null) }
        trayState.sendNotification(Notification(title, text, Notification.Type.Info))
    }
}

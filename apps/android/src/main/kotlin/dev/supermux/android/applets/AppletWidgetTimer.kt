// Widgets v3 §9: a widget that changes by itself. A v3 document's nodes may hold `when: {from, until}`, so one
// document already knows what it shows at 07:30 and at 08:00. After every redraw of the "Applet" widgets this sets ONE
// inexact alarm at the first such change ahead across all of them (setWindow, about a minute wide: no exact-alarm
// permission); when it fires, the widgets redraw, which sets the next one. Nothing ahead cancels it.
package dev.supermux.android.applets

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.state.getAppWidgetState
import androidx.glance.state.PreferencesGlanceStateDefinition
import dev.supermux.net.W3Doc
import dev.supermux.net.w3NextChange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

internal object AppletWidgetTimer {
    private const val TAG = "AppletWidgets"
    private const val REQUEST = 0x57_33 // the one alarm: always this request code
    private const val WINDOW_MS = 60_000L

    /** The first time after [nowMs] at which any placed "Applet" widget's v3 document changes by itself. */
    suspend fun nextChange(context: Context, nowMs: Long): Long? {
        val ids = runCatching { GlanceAppWidgetManager(context).getGlanceIds(AppletWidget::class.java) }.getOrDefault(emptyList())
        var next: Long? = null
        val hosts = HashMap<String, dev.supermux.net.WidgetHost?>()
        for (id in ids) {
            val prefs = runCatching { getAppWidgetState(context, PreferencesGlanceStateDefinition, id) }.getOrNull() ?: continue
            val hostId = prefs[HOST_KEY] ?: continue
            val name = prefs[NAME_KEY] ?: continue
            val host = hosts.getOrPut(hostId) { AppletWidgetStore.host(context, hostId) } ?: continue
            val doc = W3Doc.parse(host.applets.firstOrNull { it.name == name }?.widget3) ?: continue
            val at = w3NextChange(doc, nowMs) ?: continue
            if (next == null || at < next) next = at
        }
        return next
    }

    /** Sets the one alarm at the next change ahead, or cancels it when there is none. */
    suspend fun schedule(context: Context) {
        val app = context.applicationContext
        val am = app.getSystemService(AlarmManager::class.java) ?: return
        val at = nextChange(app, System.currentTimeMillis())
        if (at == null) {
            PendingIntent.getBroadcast(app, REQUEST, intent(app), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE)?.let {
                am.cancel(it)
                it.cancel()
            }
            return
        }
        val pi = PendingIntent.getBroadcast(app, REQUEST, intent(app), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        // Never early: the window starts at the change, so the redraw sees the new state.
        runCatching { am.setWindow(AlarmManager.RTC, at, WINDOW_MS, pi) }.onFailure { Log.w(TAG, "timeline alarm failed", it) }
    }

    private fun intent(context: Context) = Intent(context, AppletWidgetTimeReceiver::class.java)
}

/** The timeline alarm: redraws the "Applet" widgets, which sets the next alarm. */
class AppletWidgetTimeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            try { redrawAll(context.applicationContext, AppletWidget()) } finally { pending.finish() }
        }
    }
}

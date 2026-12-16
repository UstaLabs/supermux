package dev.supermux.android.push

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.supermux.android.applets.AppletWidgetStore
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.localized
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * #189: a button on an applet's notification. It runs the applet's declared action on the host that sent it (the same
 * call as a widget button, `POST /applets/<name>/widget/actions/<action>`), with this device's key, so it works with
 * the app closed and opens nothing. Done: the notification goes. Not done: it says why, in a short follow-up.
 */
class AppletActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val host = intent.getStringExtra(EXTRA_HOST) ?: return
        val applet = intent.getStringExtra(EXTRA_APPLET) ?: return
        val action = intent.getStringExtra(EXTRA_ACTION) ?: return
        val args = intent.getStringExtra(EXTRA_ARGS)?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        val label = intent.getStringExtra(EXTRA_LABEL) ?: action
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val notificationId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0)
        val pending = goAsync()
        scope.launch {
            try {
                val outcome = withTimeoutOrNull(15_000) {
                    HttpClient(CIO).use { http ->
                        val api = AppletWidgetStore.hostApi(app, host, http)
                            ?: return@use Result.failure(IllegalStateException(localized(Str.applets_widget_signed_out)))
                        runCatching { api.appletWidgetAction(applet, action, args) }
                    }
                } ?: Result.failure(IllegalStateException(localized(Str.applets_widget_host_unreachable)))
                outcome.onSuccess { widget ->
                    Log.i(TAG, "notification action $applet/$action done") // i18n-ok: log line
                    NotificationManagerCompat.from(app).cancel(notificationId)
                    // The applet's widget follows at once, as after a widget button.
                    runCatching { AppletWidgetStore.putWidget(app, host, applet, widget) }
                }.onFailure { e ->
                    Log.w(TAG, "notification action $applet/$action failed: ${e.message}") // i18n-ok: log line
                    followUp(app, notificationId, title, localized(Str.applets_notify_action_failed, label, e.message ?: ""))
                }
            } finally {
                pending.finish()
            }
        }
    }

    /** Replaces the notification (its buttons gone) with what went wrong. */
    private fun followUp(context: Context, id: Int, title: String, text: String) {
        if (!SupermuxMessagingService.hasPostPermission(context)) return
        val note = NotificationCompat.Builder(context, SupermuxMessagingService.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setGroup(SupermuxMessagingService.GROUP_KEY)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        NotificationManagerCompat.from(context).notify(id, note)
    }

    companion object {
        private const val TAG = "SupermuxAppletAction"
        const val ACTION_RUN = "dev.supermux.android.RUN_APPLET_ACTION"
        const val EXTRA_HOST = "supermux.appletAction.host"
        const val EXTRA_APPLET = "supermux.appletAction.applet"
        const val EXTRA_ACTION = "supermux.appletAction.action"
        const val EXTRA_ARGS = "supermux.appletAction.args"
        const val EXTRA_LABEL = "supermux.appletAction.label"
        const val EXTRA_TITLE = "supermux.appletAction.title"
        const val EXTRA_NOTIFICATION_ID = "supermux.appletAction.notificationId"

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}

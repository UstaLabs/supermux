package dev.supermux.android.push

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.supermux.auth.SecureTokenStoreContext
import dev.supermux.net.BrokerApi
import dev.supermux.push.NotificationKeys
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * #190: a notification seen on one device comes off the others. Each notification this app posts carries its key and
 * the moment it is about in its extras ([tag]); a clear (the `notifications_cleared` frame, a clear push, a `clear` list
 * riding the next push) cancels by key ([cancelKeys]); the read map takes off chats read past ([reconcile]); and a
 * swipe or a tap here tells the broker ([reportSeen]), which takes it off everywhere else.
 */
object NotificationSync {
    private const val TAG = "SupermuxNotifSync"
    const val EXTRA_KEY = "supermux.key"
    const val EXTRA_AT = "supermux.at"
    const val EXTRA_HOST_ID = "supermux.hostId"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Puts [key], [at] and [hostId] on a notification being built, and a delete intent that reports a swipe. */
    fun tag(context: Context, builder: NotificationCompat.Builder, key: String?, at: String?, hostId: String?) {
        if (key == null) return
        builder.addExtras(android.os.Bundle().apply {
            putString(EXTRA_KEY, key)
            at?.let { putString(EXTRA_AT, it) }
            hostId?.let { putString(EXTRA_HOST_ID, it) }
        })
        builder.setDeleteIntent(
            PendingIntent.getBroadcast(
                context,
                ("seen:$key").hashCode(),
                Intent(context, NotificationSeenReceiver::class.java).apply {
                    action = NotificationSeenReceiver.ACTION_DISMISSED
                    putExtra(EXTRA_KEY, key)
                    hostId?.let { putExtra(EXTRA_HOST_ID, it) }
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ),
        )
    }

    /** Cancels every shown notification whose key is in [keys] (a chat's older, untagged one too). */
    fun cancelKeys(context: Context, keys: Collection<String>) {
        if (keys.isEmpty()) return
        val wanted = keys.toSet()
        cancelWhere(context) { key, _ -> key in wanted }
        // A chat notification posted before keys existed has no extras: its id is still the session's.
        for (k in wanted) NotificationKeys.sessionOf(k)?.let { SupermuxMessagingService.cancelForSession(context, it) }
    }

    /** Cancels every chat notification its chat has been read past. */
    fun reconcile(context: Context, lastRead: Map<String, String>) {
        if (lastRead.isEmpty()) return
        cancelWhere(context) { key, at -> NotificationKeys.isStale(key, at, lastRead) }
    }

    private fun cancelWhere(context: Context, stale: (key: String?, at: String?) -> Boolean) {
        val sys = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val active = runCatching { sys.activeNotifications.toList() }.getOrDefault(emptyList())
        val nm = NotificationManagerCompat.from(context)
        var left = 0
        var cancelled = 0
        for (sbn in active) {
            if (sbn.id == SupermuxMessagingService.GROUP_SUMMARY_ID) continue
            val extras = sbn.notification.extras
            val key = extras?.getString(EXTRA_KEY)
            if (key != null && stale(key, extras.getString(EXTRA_AT))) {
                nm.cancel(sbn.tag, sbn.id)
                cancelled++
            } else left++
        }
        if (cancelled > 0 && left == 0) nm.cancel(SupermuxMessagingService.GROUP_SUMMARY_ID)
        if (cancelled > 0) Log.i(TAG, "cleared $cancelled notification(s)")
    }

    /** A tapped notification's intent (MainActivity, AppletActivity): reports it seen, once per delivery. */
    fun reportTapped(context: Context, intent: Intent?) {
        val key = intent?.getStringExtra(EXTRA_KEY) ?: return
        intent.removeExtra(EXTRA_KEY)
        reportSeen(context, intent.getStringExtra(EXTRA_HOST_ID), key)
    }

    /** Tells the host that sent it that [key] was seen here (a swipe, a tap): it comes off every other device. */
    fun reportSeen(context: Context, hostId: String?, key: String, done: () -> Unit = {}) {
        val app = context.applicationContext
        scope.launch {
            try {
                SecureTokenStoreContext.init(app)
                val creds = PromptAnswerReceiver.credsFor(app, hostId) ?: return@launch
                HttpClient(CIO).use { http ->
                    runCatching { BrokerApi(creds.baseUrl, creds.token, http).notificationsSeen(listOf(key)) }
                        .onFailure { Log.w(TAG, "seen not sent: ${it.message}") }
                }
            } finally {
                done()
            }
        }
    }
}

/** #190: a notification swiped away: the broker takes the same one off his other devices. */
class NotificationSeenReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_DISMISSED) return
        val key = intent.getStringExtra(NotificationSync.EXTRA_KEY) ?: return
        val pending = goAsync()
        NotificationSync.reportSeen(context, intent.getStringExtra(NotificationSync.EXTRA_HOST_ID), key) { pending.finish() }
    }

    companion object {
        const val ACTION_DISMISSED = "dev.supermux.android.NOTIFICATION_DISMISSED"
    }
}

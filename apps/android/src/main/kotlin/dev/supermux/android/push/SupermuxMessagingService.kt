package dev.supermux.android.push

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import dev.supermux.android.overlay.AssistantOverlayService
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dev.supermux.android.MainActivity
import dev.supermux.android.host.HostStores
import dev.supermux.state.FleetStore
import dev.supermux.auth.SecureTokenStore
import dev.supermux.auth.SecureTokenStoreContext
import dev.supermux.net.BrokerApi
import dev.supermux.push.NativePushRegistration
import dev.supermux.push.openSealedPush
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.math.absoluteValue
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.localized

/**
 * Firebase Cloud Messaging entry point for native push.
 *
 * Lifecycle of a notification (relay sends **data-only** messages; see `src/relay/fcm.ts`,
 * `data: { d: <ciphertext> }`):
 *
 *  1. [registerIfPaired] (app launch + after pair) or [onNewToken] — an FCM token. If paired:
 *       a. `relayUrl = BrokerApi(...).pushRelayUrl()`   (skip if null — relay not configured)
 *       b. `registerPushTokenWithRelay(relayUrl, "android", fcmToken)` — returns
 *          `routingToken` over HTTP (and best-effort bootstrap FCM).
 *       c. Immediately `registerPushDevice("android", routingToken, publicKeyB64Url)` on
 *          every paired broker — **do not wait for bootstrap FCM** (often dropped).
 *  2. [onMessageReceived] with a BOOTSTRAP `d` (legacy / redundant path):
 *       same as 1c if HTTP body lacked routingToken (old relay).
 *  3. [onMessageReceived] with a SEALED `d`:
 *       d. `openSealedPush(d, privatePkcs8B64)` → parse `{session, sessionId?, text}` → notify.
 *
 * All network/crypto runs on [appScope] (a process-lived IO scope) through [launchDetached]; FCM grants a short wake
 * window per message, which is ample for one HTTP round-trip.
 *
 * **Why [registerIfPaired] exists:** [onNewToken] often fires *before* pairing (first launch).
 * Without a cold-start/post-pair retry, registration is skipped forever until FCM rotates the
 * token. Parity with iOS `PushManager.registerIfPaired()`.
 */
class SupermuxMessagingService : FirebaseMessagingService() {

    private val keypair: PushKeypair by lazy { PushKeypair(applicationContext) }

    override fun onNewToken(token: String) {
        Log.i(TAG, "onNewToken: registering with relay")
        // Ensure the shared SecureTokenStore has a context even if MainActivity never ran
        // (FCM can start the process directly into this service).
        SecureTokenStoreContext.init(applicationContext)
        val app = applicationContext
        launchDetached(appScope, { HttpClient(CIO) }) { registerWithRelayForAllHosts(app, token, it) }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val d = message.data["d"]
        if (d.isNullOrEmpty()) {
            Log.w(TAG, "data message without 'd' field; ignoring")
            return
        }
        SecureTokenStoreContext.init(applicationContext)
        when (val routed = PushRouter.classify(d)) {
            is PushRouter.Routed.Bootstrap -> {
                Log.i(TAG, "bootstrap message: registering device with broker")
                val app = applicationContext
                launchDetached(appScope, { HttpClient(CIO) }) { registerDeviceWithBrokers(app, routed.routingToken, it) }
            }
            is PushRouter.Routed.Sealed -> {
                handleSealed(routed.blob)
            }
        }
    }

    /** Step 3d: decrypt a sealed blob and post a notification. */
    private fun handleSealed(blob: String) {
        val plaintext = try {
            openSealedPush(blob, keypair.privatePkcs8B64())
        } catch (e: Throwable) {
            Log.w(TAG, "failed to decrypt sealed push: ${e.message}")
            return
        }
        // #190: "these were seen on another device": take them off, show nothing.
        PushRouter.parseClear(plaintext)?.let { keys ->
            NotificationSync.cancelKeys(applicationContext, keys)
            return
        }
        // #165: "an applet's widget changed": nothing to show, the widgets ask the host for what's true now.
        if (PushRouter.parseWidgetRefresh(plaintext) != null) {
            val app = applicationContext
            appScope.launch {
                runCatching {
                    dev.supermux.android.applets.AppletWidgetStore.refreshIfStale(app, force = true)
                    dev.supermux.android.applets.AppletWidgetStore.updateWidgets(app)
                }
            }
            return
        }
        val note = PushRouter.parseNotification(plaintext)
        if (note == null) {
            Log.w(TAG, "decrypted payload did not parse as a notification")
            return
        }
        // #190: what was seen elsewhere since the last push goes first.
        if (note.clear.isNotEmpty()) NotificationSync.cancelKeys(applicationContext, note.clear)
        postNotification(note)
        // An applet said something: its Home screen widgets (W1) ask the broker for what's true now.
        if (note.applet != null) {
            val app = applicationContext
            appScope.launch {
                runCatching {
                    dev.supermux.android.applets.AppletWidgetStore.refreshIfStale(app, force = true)
                    dev.supermux.android.applets.AppletWidgetStore.updateWidgets(app)
                }
            }
        }
    }

    companion object {
        /** Posts [note] (a decrypted push). In the companion, as an extension, so a debug build can show one by hand. */
        internal fun Context.postNotification(note: PushRouter.Notification) {
            // The assistant overlay is out and connected for this Agent: its bubble says it instead (#62).
            if (note.sessionId != null && note.sessionId == AssistantOverlayService.showingAgentId) return
            ensureChannel(this)

            // #189: an applet's notification opens that applet (its own window, at the notification's place) on the host
            // that sent it; with no record of that host here, the app as before.
            val appletTap = note.applet?.let { dev.supermux.ui.push.pushOpenApplet(note.open) }?.takeIf { it.name == note.applet }
            val appletHost = appletTap?.let {
                dev.supermux.ui.push.pushHostRecord(note.hostId, runCatching { HostStores.store(this).list() }.getOrDefault(emptyList()))
            }
            val appletIntent = if (appletTap != null && appletHost != null) {
                dev.supermux.android.applets.AppletActivity.intentAt(this, appletHost, appletTap.name, note.session, appletTap.at)
            } else null
            val tapIntent = appletIntent ?: Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                note.sessionId?.let { putExtra(EXTRA_SESSION_ID, it) }
                note.open?.let { putExtra(EXTRA_OPEN, it) }
            }
            // #190: a tap is "seen": the activity it opens (MainActivity, AppletActivity) tells the host, which takes it
            // off the other devices. Extras only, so an applet's window is still found by its intent data.
            note.key?.let { tapIntent.putExtra(NotificationSync.EXTRA_KEY, it) }
            note.hostId?.let { tapIntent.putExtra(NotificationSync.EXTRA_HOST_ID, it) }
            val pending = PendingIntent.getActivity(
                this,
                (note.open ?: note.sessionId ?: note.session).hashCode(),
                tapIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val builder = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle(note.session)
                .setContentText(note.text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(note.text))
                .setAutoCancel(true)
                .setContentIntent(pending)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                // Group every session's notifications under one stack (iMessage-style). Android
                // shows the summary below only once 2+ children exist; a lone notification stands
                // on its own.
                .setGroup(GROUP_KEY)
            // #190: its key and moment, so a clear or the read map can take it off; a swipe reports it seen.
            NotificationSync.tag(this, builder, note.key, note.at, note.hostId)

            // #143: a permission prompt is answered from here. Its own id, so a later reply in the session doesn't
            // replace it; Allow only after the device unlock, Deny at once.
            val prompt = note.prompt
            val id = when {
                prompt != null -> ("prompt:" + prompt.requestId).hashCode().absoluteValue
                // #189: one per place in the applet, so a notice about another item doesn't take this one's buttons away.
                appletIntent != null -> ("applet:" + note.applet + ":" + note.open).hashCode().absoluteValue
                else -> (note.sessionId ?: note.session).hashCode().absoluteValue
            }
            // #189: the applet's buttons. One that runs goes to the host from here, without opening anything; one the applet
            // confirms itself opens it at the notification's place.
            if (appletIntent != null && appletTap != null && appletHost != null) {
                for (a in note.actions) {
                    val tap = if (a.confirm) pending else PendingIntent.getBroadcast(
                        this,
                        ("applet-action:$id:${a.action}:${a.args}").hashCode(),
                        Intent(this, AppletActionReceiver::class.java).apply {
                            action = AppletActionReceiver.ACTION_RUN
                            putExtra(AppletActionReceiver.EXTRA_HOST, appletHost)
                            putExtra(AppletActionReceiver.EXTRA_APPLET, appletTap.name)
                            putExtra(AppletActionReceiver.EXTRA_ACTION, a.action)
                            putExtra(AppletActionReceiver.EXTRA_ARGS, a.args)
                            putExtra(AppletActionReceiver.EXTRA_LABEL, a.title)
                            putExtra(AppletActionReceiver.EXTRA_TITLE, note.session)
                            putExtra(AppletActionReceiver.EXTRA_NOTIFICATION_ID, id)
                        },
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )
                    builder.addAction(NotificationCompat.Action.Builder(0, a.title, tap).build())
                }
            }
            if (prompt != null && note.sessionId != null) {
                fun answer(option: PushRouter.Answer): PendingIntent = PendingIntent.getBroadcast(
                    this,
                    ("answer:" + prompt.requestId + ":" + option.id).hashCode(),
                    Intent(this, PromptAnswerReceiver::class.java).apply {
                        action = PromptAnswerReceiver.ACTION_ANSWER
                        putExtra(PromptAnswerReceiver.EXTRA_SESSION_ID, note.sessionId)
                        putExtra(PromptAnswerReceiver.EXTRA_REQUEST_ID, prompt.requestId)
                        putExtra(PromptAnswerReceiver.EXTRA_OPTION_ID, option.id)
                        putExtra(PromptAnswerReceiver.EXTRA_HOST_ID, note.hostId)
                        putExtra(PromptAnswerReceiver.EXTRA_NOTIFICATION_ID, id)
                        putExtra(PromptAnswerReceiver.EXTRA_TITLE, note.session)
                        putExtra(PromptAnswerReceiver.EXTRA_LABEL, option.label)
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                prompt.reject?.let { reject ->
                    builder.addAction(NotificationCompat.Action.Builder(0, reject.label, answer(reject)).build())
                }
                prompt.allow?.let { allow ->
                    builder.addAction(
                        NotificationCompat.Action.Builder(0, allow.label, answer(allow))
                            .setAuthenticationRequired(true)
                            .build(),
                    )
                }
                builder.setAutoCancel(false)
            }

            if (!hasPostPermission(this)) {
                // API 33+ without the runtime grant: posting is a silent no-op. The runtime
                // request belongs to the UI (see PushPermission); we just skip here.
                Log.i(TAG, "POST_NOTIFICATIONS not granted; skipping notify")
                return
            }
            val nm = NotificationManagerCompat.from(this)
            // Distinct id per session (and per prompt) so concurrent ones don't overwrite each other.
            nm.notify(id, builder.build())
            // The summary carrier for the group. Cleared with the last child by
            // `cancelForSession` (Android usually auto-removes it, but not on every OEM).
            val summary = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setGroup(GROUP_KEY)
                .setGroupSummary(true)
                .setAutoCancel(true)
                .build()
            nm.notify(GROUP_SUMMARY_ID, summary)
        }

        private const val TAG = "SupermuxFCM"
        private const val PLATFORM = "android"

        const val CHANNEL_ID = "sessions"
        const val EXTRA_SESSION_ID = "supermux.sessionId"

        /** #79: the app route a tapped notification opens (see [PushRouter.Notification.open]). */
        const val EXTRA_OPEN = "supermux.open"

        /** All session notifications share this group so they stack together. */
        const val GROUP_KEY = "dev.supermux.sessions"
        /** Fixed id for the group summary carrier (never a real session's id). */
        const val GROUP_SUMMARY_ID = 424242

        /** Process-lived IO scope for registration kicked off outside the FCM service. */
        private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /**
         * Cold-start / post-pair registration (parity with iOS `PushManager.registerIfPaired`).
         *
         * Fetches the current FCM token and registers it with the push relay for every paired
         * broker. Safe to call repeatedly; no-op when not paired. Must run after
         * [SecureTokenStoreContext.init] is possible (any app Context is fine).
         */
        fun registerIfPaired(context: Context) {
            val app = context.applicationContext
            SecureTokenStoreContext.init(app)
            val creds = resolveAllPairedCreds(app)
            if (creds.isEmpty()) {
                Log.i(TAG, "registerIfPaired: not paired; skip")
                return
            }
            ensureChannel(app)
            Log.i(TAG, "registerIfPaired: fetching FCM token for ${creds.size} host(s)")
            FirebaseMessaging.getInstance().token
                .addOnSuccessListener { token ->
                    if (token.isNullOrBlank()) {
                        Log.w(TAG, "registerIfPaired: empty FCM token")
                        return@addOnSuccessListener
                    }
                    launchDetached(appScope, { HttpClient(CIO) }) { registerWithRelayForAllHosts(app, token, it) }
                }
                .addOnFailureListener { e ->
                    Log.w(TAG, "registerIfPaired: getToken failed: ${e.message}")
                }
        }

        /**
         * Resolve broker credentials for push registration.
         *
         * Prefer the multi-host store (source of truth after migration / fleet add). Fall back
         * to the legacy [SecureTokenStore] `(baseUrl, token)` written by onboarding — critical
         * right after pair, before [HostStores.migrateFromLegacyIfNeeded] runs.
         *
         * Never uses [dev.supermux.android.DevConfig.brokerUrl] (placeholder `CHANGE_ME` on
         * physical devices) — that was the root cause of silent Android push failure.
         */
        internal fun resolveAllPairedCreds(context: Context): List<Creds> {
            val fromHosts = runCatching {
                HostStores.store(context).list().mapNotNull { h ->
                    val url = FleetStore.effectiveUrl(h)?.takeIf { it.isNotBlank() }
                        ?: return@mapNotNull null
                    val tok = h.token.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    Creds(url, tok)
                }
            }.getOrDefault(emptyList())
            if (fromHosts.isNotEmpty()) return fromHosts.distinctBy { it.baseUrl to it.token }

            val store = SecureTokenStore()
            val token = store.load()?.takeIf { it.isNotBlank() } ?: return emptyList()
            val baseUrl = store.loadBaseUrl()?.takeIf { it.isNotBlank() } ?: return emptyList()
            return listOf(Creds(baseUrl, token))
        }

        /**
         * Steps 1a–1c: from the first paired broker that can, register our FCM token at its push
         * relay and store the routingToken there ([BrokerApi.registerNativePush], which also
         * reports how it went to that broker's log), then POST `/push/device` to every other
         * paired broker. The relay is **stateless** — routingToken seals (platform, fcmToken),
         * not a broker identity — so one /register is enough for the fleet.
         */
        internal suspend fun registerWithRelayForAllHosts(
            context: Context,
            fcmToken: String,
            http: HttpClient,
        ) {
            SecureTokenStoreContext.init(context)
            val all = resolveAllPairedCreds(context)
            if (all.isEmpty()) {
                Log.i(TAG, "not paired (no baseUrl/token); skipping relay registration")
                return
            }
            val keypair = PushKeypair(context)
            val pubkey = try {
                keypair.publicKeyB64Url()
            } catch (e: Throwable) {
                Log.w(TAG, "keypair unavailable: ${e.message}")
                return
            }
            for (creds in all) {
                val outcome = BrokerApi(creds.baseUrl, creds.token, http).registerNativePush(PLATFORM, fcmToken, pubkey)
                Log.i(TAG, "push registration (${creds.baseUrl}): ${outcome.summary}")
                when (outcome) {
                    is NativePushRegistration.Registered -> {
                        if (all.size > 1) registerDeviceWithBrokers(context, outcome.routingToken, http, keypair)
                        return
                    }
                    // An old relay sends the routing token by push; the bootstrap handler registers it.
                    is NativePushRegistration.AwaitingBootstrap -> return
                    else -> Unit // try the next broker
                }
            }
            Log.i(TAG, "no paired broker could register push")
        }

        /** POST /push/device on every paired broker (HTTP path or bootstrap). */
        internal suspend fun registerDeviceWithBrokers(
            context: Context,
            routingToken: String,
            http: HttpClient,
            keypair: PushKeypair = PushKeypair(context),
        ) {
            val all = resolveAllPairedCreds(context)
            if (all.isEmpty()) {
                Log.w(TAG, "have routingToken but app is not paired; cannot register device")
                return
            }
            val pubkey = try {
                keypair.publicKeyB64Url()
            } catch (e: Throwable) {
                Log.w(TAG, "keypair unavailable: ${e.message}")
                return
            }
            for (creds in all) {
                try {
                    BrokerApi(creds.baseUrl, creds.token, http)
                        .registerPushDevice(PLATFORM, routingToken, pubkey)
                    Log.i(TAG, "device registered with broker (${creds.baseUrl})")
                } catch (e: Throwable) {
                    Log.w(TAG, "broker device registration failed (${creds.baseUrl}): ${e.message}")
                }
            }
        }

        /**
         * Clear a chat's notification when its screen is opened in the app (parity with iOS
         * `PushManager.clearDelivered`). Also drops the group summary once no per-session
         * notifications remain, so an empty group doesn't linger on OEMs that don't auto-remove it.
         */
        fun cancelForSession(context: Context, sessionId: String) {
            if (sessionId.isBlank()) return
            val nm = NotificationManagerCompat.from(context)
            nm.cancel(sessionId.hashCode().absoluteValue)
            val sys = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val childrenLeft = runCatching {
                sys.activeNotifications.count { it.id != GROUP_SUMMARY_ID }
            }.getOrDefault(1)
            if (childrenLeft == 0) nm.cancel(GROUP_SUMMARY_ID)
        }

        /** Create the "Sessions" notification channel (idempotent; API 26+). */
        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (mgr.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                localized(Str.host_app_android_channel_sessions),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply { description = localized(Str.host_app_android_channel_sessions_description) }
            mgr.createNotificationChannel(channel)
        }

        /** True if notifications may be posted (always true below API 33). */
        fun hasPostPermission(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        }

        internal data class Creds(val baseUrl: String, val token: String)
    }
}

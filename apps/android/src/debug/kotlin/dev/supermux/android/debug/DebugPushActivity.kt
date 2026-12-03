package dev.supermux.android.debug

import android.app.Activity
import android.os.Bundle
import dev.supermux.android.push.PushRouter
import dev.supermux.android.push.SupermuxMessagingService

/**
 * Debug-only: posts a notification from a broker push payload given in plain text, exactly as a decrypted push is
 * posted, so its look, its tap and its buttons (#189) can be tried without FCM. Launch with:
 *   adb shell am start -n <package>/dev.supermux.android.debug.DebugPushActivity --es payload '<PushPayload JSON>'
 */
class DebugPushActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        intent.getStringExtra("payload")?.let(PushRouter::parseNotification)?.let { note ->
            with(SupermuxMessagingService) { applicationContext.postNotification(note) }
        }
        finish()
    }
}

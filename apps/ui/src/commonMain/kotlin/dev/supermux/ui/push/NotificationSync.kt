package dev.supermux.ui.push

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import dev.supermux.ui.platform.PushRegistrar
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * #190: keeps this device's notifications in step with what was seen elsewhere, while the app runs (in front, or still
 * connected behind). Each root mounts it once, with the fleet's flows and its platform's push seam:
 *
 *  - a connected host's `notifications_cleared` takes those notifications off at once ([PushRegistrar.clearKeys]);
 *  - the read map, on launch, on every return to the foreground ([foreground] going true) and whenever it moves,
 *    takes off every chat notification read past ([PushRegistrar.reconcile]) — whatever a missed clear left.
 *
 * The background clear push the broker also sends is best-effort extra; this is the path that must always work.
 */
@Composable
fun NotificationSyncEffect(
    push: PushRegistrar?,
    cleared: Flow<List<String>>,
    lastRead: StateFlow<Map<String, String>>,
    foreground: Boolean,
) {
    if (push == null) return
    LaunchedEffect(push, cleared) { cleared.collect { keys -> if (keys.isNotEmpty()) push.clearKeys(keys) } }
    val reads by lastRead.collectAsState()
    LaunchedEffect(push, reads, foreground) { if (foreground && reads.isNotEmpty()) push.reconcile(reads) }
}

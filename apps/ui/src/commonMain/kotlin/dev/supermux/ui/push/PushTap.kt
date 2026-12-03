// Where a tapped notification lands, as pure functions over the workspace list.
//
// In `:ui` and not in a host module because BOTH hosts that have push need exactly this: Android's
// `MainActivity` resolves an intent extra, and iOS's `MainViewController` resolves the session id
// the APNs tap handler pushed into `IosAppState`. The decision — which workspace owns the chat,
// which view to activate, whether an extra has already been handled, which notifications to
// withdraw — is the same on both, and the alternative was a second copy in `apps/ios` that would
// drift the first time the workspace rules changed. Nothing here touches a platform API.
package dev.supermux.ui.push

import dev.supermux.host.workspaceForSession
import dev.supermux.ui.nav.SettingsSection
import dev.supermux.ui.settings.SettingsPlace
import dev.supermux.ui.settings.settingsSubOrNull
import dev.supermux.proto.WorkspaceDto
import dev.supermux.proto.chatSessionId

/** Where a tapped push notification should land: a chat inside a workspace, or the bare session. */
data class PushTapResolution(
    val sessionId: String,
    val workspaceId: String?,
    val activeViewId: String?,
) {
    val sessionOnly: Boolean get() = workspaceId == null
}

fun resolvePushTap(sessionId: String, workspaces: List<WorkspaceDto>): PushTapResolution {
    val ws = workspaceForSession(workspaces, sessionId)
    val view = ws?.views?.firstOrNull { it.chatSessionId() == sessionId }
    return PushTapResolution(sessionId = sessionId, workspaceId = ws?.id, activeViewId = view?.id)
}

/** Visible chats plus [selectedSessionId], de-duplicated, for notification cancel. */
fun notificationCancelSessionIds(
    visibleChatSessionIds: List<String>,
    selectedSessionId: String? = null,
): List<String> = (visibleChatSessionIds + listOfNotNull(selectedSessionId)).distinct()

/**
 * Whether a push-tap extra should run. [handledSessionId] is the last extra we fully resolved
 * (workspaces were ready). Empty workspaces still apply so the chat opens on cold start, but do
 * not consume — one retry when the list lands.
 */
fun pushTapHandleDecision(
    extraSessionId: String?,
    handledSessionId: String?,
    workspacesReady: Boolean,
): PushTapHandle {
    val sid = extraSessionId?.takeIf { it.isNotBlank() } ?: return PushTapHandle.Skip
    if (sid == handledSessionId) return PushTapHandle.Skip
    return if (workspacesReady) PushTapHandle.ApplyConsume else PushTapHandle.ApplyRetry
}

enum class PushTapHandle { Skip, ApplyRetry, ApplyConsume }

/**
 * Where a push's `open` route lands (the broker sets it on a notification that is about a place, not a chat: a
 * stranger's request no Agent has yet, '/settings/channels/request:q_…'), or null for anything else. Only routes into
 * Settings ▸ Channels' own pages are honoured: a push must not be able to send the app anywhere it likes.
 */
fun pushOpenPlace(open: String?): SettingsPlace? {
    val path = open?.trim()?.substringBefore('?') ?: return null
    val prefix = "/settings/channels/" // platform-ok: url
    if (!path.startsWith(prefix)) return null
    val sub = path.removePrefix(prefix).trimEnd('/').takeIf { it.isNotEmpty() && '/' !in it } ?: return null // platform-ok: url (an app route from the push's 'open')
    return settingsSubOrNull(SettingsSection.Channels, sub)?.let { SettingsPlace(SettingsSection.Channels, it) }
}

/** #189: the applet an applet's notification opens, and where in it ([at], else its start page). */
data class PushApplet(val name: String, val at: String?)

/**
 * The applet a push's `open` route names (`/a/<applet>/<place>`: supermux.notify sets it), or null for anything else.
 * The place must stay inside that applet ([dev.supermux.ui.applets.appletAt]); one that doesn't opens its start page.
 */
fun pushOpenApplet(open: String?): PushApplet? {
    val route = open?.trim() ?: return null
    val prefix = "/a/" // platform-ok: url
    if (!route.startsWith(prefix)) return null
    val rest = route.removePrefix(prefix)
    val slash = rest.indexOf('/')
    if (slash <= 0) return null
    val name = rest.substring(0, slash).takeIf { n -> n.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' } && n != "." && n != ".." }
        ?: return null
    val inner = rest.substring(slash + 1)
    val at = when {
        inner.isEmpty() -> null
        inner.startsWith("#") || inner.startsWith("?") -> dev.supermux.ui.applets.appletAt(if (inner.startsWith("?")) "/$inner" else inner)
        else -> dev.supermux.ui.applets.appletAt("/$inner")
    }
    return PushApplet(name, at)
}

/**
 * #189: this device's record of the host that sent a push ([hostId], its broker identity), or the only paired host when
 * the push names none (an older broker); null when no record matches.
 */
fun pushHostRecord(hostId: String?, hosts: List<dev.supermux.host.PairedHost>): String? =
    if (hostId.isNullOrBlank()) hosts.singleOrNull()?.recordId else hosts.firstOrNull { it.hostId == hostId }?.recordId

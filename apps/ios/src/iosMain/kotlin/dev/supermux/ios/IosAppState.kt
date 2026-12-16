package dev.supermux.ios

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The signals that flow FROM Swift INTO the Compose root, as state Swift pushes rather than
 * questions Kotlin asks.
 *
 * [IosBridge] is the other direction — Kotlin asking Swift to present a sheet or record a clip —
 * and these two do not belong on it. A `StateFlow` property on a Kotlin interface is not something
 * Swift can reasonably IMPLEMENT (it would have to construct Kotlin flow objects), whereas calling
 * a setter is natural on both sides. So the app delegate calls in here and the composition
 * collects; nothing has to be polled and nothing has to be implemented twice.
 *
 * A single process-wide object, deliberately: `SupermuxApp.swift`'s scene-phase observer and
 * `onOpenURL` are application-level, they fire before and after any particular view controller
 * exists, and there is exactly one Compose root in this app.
 */
object IosAppState {

    private val _foreground = MutableStateFlow(true)

    /**
     * Whether the app is in front.
     *
     * The shared shell suppresses "viewing presence" while the app is backgrounded, which is what
     * keeps the broker sending pushes for a chat the user is not actually looking at. Starts `true`
     * because the only way this object is first read is from a launching, foregrounded app; Swift
     * corrects it on the first scene-phase change.
     *
     * "In front" means VISIBLE, not focused: Swift maps `scenePhase != .background`, matching
     * Android's ON_START/ON_STOP rather than desktop's window focus. A phone loses focus for
     * things that leave the chat perfectly readable — Notification Center pulled halfway down, a
     * call banner — and reporting "away" for those would have the broker push a notification for
     * the message already on screen.
     */
    val foreground: StateFlow<Boolean> = _foreground.asStateFlow()

    fun setForeground(value: Boolean) {
        _foreground.value = value
    }

    private val _openedUrl = MutableStateFlow<String?>(null)

    /**
     * The most recent `supermux://` URL the app was opened with, or null.
     *
     * Consumed by the pairing gate, which is why it lands in H2 rather than waiting for the deep
     * link work in H3: a `supermux://pair?...` link is one of the two ways a device gets paired at
     * all, and the onboarding flow takes it as `initialDeepLink`. [consumeOpenedUrl] clears it so a
     * later recomposition cannot re-enter pairing with a link the user already used.
     */
    val openedUrl: StateFlow<String?> = _openedUrl.asStateFlow()

    fun setOpenedUrl(url: String?) {
        _openedUrl.value = url
    }

    fun consumeOpenedUrl() {
        _openedUrl.value = null
    }

    private val _pendingPushSessionId = MutableStateFlow<String?>(null)

    /**
     * The chat a tapped notification was about, or null.
     *
     * Set by `PushAppDelegate`'s `didReceive response:` handler. It is a STATE flow rather than
     * an event channel deliberately: a tap can be what LAUNCHES the app, in which case Swift sets
     * this before the Compose root exists, and the collector that appears milliseconds later must
     * still see it.
     *
     * The shared shell consumes it via `resolvePushTap`, and [consumePendingPushSessionId] clears
     * it so a later recomposition cannot yank the user back to a chat they have since left.
     */
    val pendingPushSessionId: StateFlow<String?> = _pendingPushSessionId.asStateFlow()

    fun setPendingPushSessionId(id: String?) {
        _pendingPushSessionId.value = id
    }

    fun consumePendingPushSessionId() {
        _pendingPushSessionId.value = null
    }

    private val _pendingPushOpen = MutableStateFlow<String?>(null)

    /**
     * #79: the app route a tapped notification opens when it is about a place, not a chat (a stranger's request no
     * Agent has yet: Settings ▸ Channels at that request's Agent picker). State, like [pendingPushSessionId], because
     * the tap can be what launches the app.
     */
    val pendingPushOpen: StateFlow<String?> = _pendingPushOpen.asStateFlow()

    fun setPendingPushOpen(route: String?) {
        _pendingPushOpen.value = route
    }

    fun consumePendingPushOpen() {
        _pendingPushOpen.value = null
    }

    /**
     * #189: this device's record of the host an applet's notification came from (its broker identity [hostId]; with
     * none, the only paired host), or null. The record is what the applet's address and the widget keys are keyed by.
     */
    fun pushAppletHost(hostId: String?): String? =
        dev.supermux.ui.push.pushHostRecord(hostId, runCatching { dev.supermux.host.IosHostStores.store().list() }.getOrDefault(emptyList()))

    /**
     * #189: a tapped applet notification (`open` = `/a/<applet>/<place>`): opens that applet of the host that sent it, at
     * the place (an open page goes there). False when it names no applet or no host here knows it: the app opens as is.
     */
    fun openPushApplet(hostId: String?, applet: String?, open: String?): Boolean {
        val target = dev.supermux.ui.push.pushOpenApplet(open)?.takeIf { it.name == applet } ?: return false
        val host = pushAppletHost(hostId) ?: return false
        dev.supermux.ui.applets.AppletDeepLinks.open(host, target.name, target.at)
        _openedUrl.value = dev.supermux.ui.applets.appletUri(host, target.name)
        return true
    }

    private val _pendingPairLink = MutableStateFlow<String?>(null)

    /**
     * A `supermux://pair` / `https://…/pair?t=` link that arrived while the app is ALREADY paired.
     *
     * The unpaired case is [openedUrl], which the pairing gate takes as its `initialDeepLink`. A
     * link that arrives afterwards means "add this second host", so it goes down a different path:
     * `IosPlatform.pendingScans()` publishes it, the shared `AddHostScreen` collects that flow and
     * claims whatever it receives, and `MainViewController` navigates to that screen. Which is why
     * it is a state flow and not an event: the screen has to be composed before it can collect,
     * and a plain event emitted at navigation time would land before there was anything listening.
     */
    val pendingPairLink: StateFlow<String?> = _pendingPairLink.asStateFlow()

    fun setPendingPairLink(url: String?) {
        _pendingPairLink.value = url
    }

    fun consumePendingPairLink() {
        _pendingPairLink.value = null
    }
}

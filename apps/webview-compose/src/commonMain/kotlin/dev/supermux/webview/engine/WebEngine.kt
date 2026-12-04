package dev.supermux.webview.engine

import dev.supermux.webview.FindResult
import dev.supermux.webview.InspectorResult
import dev.supermux.webview.WebCookie
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import dev.supermux.webview.ConsoleMessage
import dev.supermux.webview.DialogResult
import dev.supermux.webview.DownloadRequest
import dev.supermux.webview.DownloadTarget
import dev.supermux.webview.FileChooserRequest
import dev.supermux.webview.NavigationDecision
import dev.supermux.webview.NavigationRequest
import dev.supermux.webview.NewWindowDecision
import dev.supermux.webview.NewWindowRequest
import dev.supermux.webview.PermissionRequest
import dev.supermux.webview.UnavailableReason
import dev.supermux.webview.WebContent
import dev.supermux.webview.WebDialog
import dev.supermux.webview.WebError
import dev.supermux.webview.WebProfile
import dev.supermux.webview.WebSettings
import dev.supermux.webview.runtime.OverlayCutouts
import kotlinx.coroutines.flow.Flow

/** How an engine reaches the screen (spec §7). */
@WebEngineSpi
public enum class EmbeddingMode {
    /** The engine's own native view, positioned by Compose. */
    NativeView,
    /** The engine renders off screen; its [WebEngine.Surface] draws the frames and forwards input. */
    Frames,
}

/**
 * What an engine is created with: only what some engine can't change after construction (the profile everywhere,
 * WebKit's media playback policy). Engines are pooled per distinct config. Everything else is set per lease, through
 * [WebEngine.configure].
 */
@WebEngineSpi
public data class EngineConfig(val profile: WebProfile, val mediaPlaybackRequiresGesture: Boolean = true)

/**
 * What one lease sets on its engine, through [WebEngine.configure]: resolved, per-lease values only. Nothing
 * construction-time ([EngineConfig]) is here, and no field can contradict another.
 * @property javaScriptEnabled whether the page runs scripts. Without them, no document gets the bridge shim.
 * @property inspectable exposes the page to the platform inspector (Safari, chrome://inspect, Edge DevTools).
 * @property dark the resolved theme: what `prefers-color-scheme` reports to the page.
 * @property transparentBackground whether the engine leaves the page's background transparent.
 * @property userAgentSuffix appended to the engine's user agent, or null.
 * @property bridgeOrigins the origins whose documents get the bridge shim.
 * @property userAgent a whole user agent in place of the engine's own, or null ([agent]).
 * @property desktopSite the desktop site, as a phone browser's "Desktop site" ([WebSettings.desktopSite]).
 * @property underlay the opaque colour the app draws behind a transparent page ([WebSettings.underlay]), which an engine
 *   whose page lies under the Compose canvas paints behind it from the lease's start; null for none, and always for an
 *   opaque page. An engine drawn in Compose's order ignores it: its page is truly transparent.
 */
@WebEngineSpi
public data class PageSetup(
    val javaScriptEnabled: Boolean,
    val inspectable: Boolean,
    val dark: Boolean,
    val transparentBackground: Boolean,
    val userAgentSuffix: String?,
    val bridgeOrigins: Set<String>,
    val userAgent: String? = null,
    val desktopSite: Boolean = false,
    val underlay: Color? = null,
) {
    /** The agent to set on an engine whose own is [base]: [userAgent] or [base], then the suffix; null to leave it alone. */
    public fun agent(base: String?): String? =
        if (userAgent == null && userAgentSuffix == null) null else listOfNotNull(userAgent ?: base, userAgentSuffix).joinToString(" ")
}

/**
 * The per-lease part of these settings, with the values the runtime resolved: [dark] from [WebSettings.darkMode] and
 * the system theme, and [bridgeOrigins] from [WebSettings.bridgeOrigins] plus the content's local origin.
 */
internal fun WebSettings.pageSetup(dark: Boolean, bridgeOrigins: Set<String>): PageSetup = PageSetup(
    javaScriptEnabled = javaScriptEnabled,
    inspectable = inspectable,
    dark = dark,
    transparentBackground = transparentBackground,
    userAgentSuffix = userAgentSuffix,
    bridgeOrigins = bridgeOrigins,
    userAgent = userAgent,
    desktopSite = desktopSite,
    underlay = underlay.takeIf { transparentBackground },
)

/**
 * A phone engine's "Desktop site" ([WebSettings.desktopSite]) where the platform has no such mode of its own (Android):
 * Chrome's desktop agent on Linux, as Chrome Android sends for it, and a 1280 px layout viewport in place of the page's
 * own, set at document start and kept as the page adds or changes its viewport tag.
 */
@WebEngineSpi
public object DesktopSite {
    public const val AGENT: String =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/142.0.0.0 Safari/537.36"
    public const val VIEWPORT_SCRIPT: String = "(function(){var want='width=1280';" +
        "function fix(m){if(m&&m.getAttribute('content')!==want)m.setAttribute('content',want);}" +
        "function all(){var ms=document.querySelectorAll('meta[name=viewport]');for(var i=0;i<ms.length;i++)fix(ms[i]);" +
        "if(!ms.length&&document.head){var m=document.createElement('meta');m.name='viewport';m.content=want;document.head.appendChild(m);}}" +
        "new MutationObserver(all).observe(document,{subtree:true,childList:true,attributes:true,attributeFilter:['content']});" +
        "document.addEventListener('DOMContentLoaded',all);})();"
}

@WebEngineSpi
public sealed interface WebEngineResult {
    public data class Created(val engine: WebEngine) : WebEngineResult

    /** No engine, because of [reason]. [detail] says more, for logs: a missing library, an exception's message… */
    public data class Unavailable(val reason: UnavailableReason, val detail: String? = null) : WebEngineResult
}

/**
 * Creates engines for one platform. Called on the main thread.
 *
 * [create] may suspend, because WebView2 and WPE start asynchronously. It never throws: failures are
 * [WebEngineResult.Unavailable]. The pool calls it outside its lock, and guards it anyway.
 *
 * Apps hold factories and give them to the runtime, the platform's ([dev.supermux.webview.runtime.platformWebEngineFactory])
 * or a test's, without opting in; making engines ([create]) is the engine SPI ([WebEngineSpi]).
 */
public interface WebEngineFactory {
    @WebEngineSpi
    public suspend fun create(config: EngineConfig): WebEngineResult

    /**
     * Whether a [dev.supermux.webview.WebProfile.Named] profile's cookies and storage outlive the app's run here. Named
     * profiles never share their data with another profile; where the platform has no named stores (iOS 15 and 16),
     * each gets a store of its own that is forgotten when the app quits, and this is false: the app may ask its users
     * to sign in again at each launch, or choose another profile. True unless an engine says otherwise.
     */
    public val namedProfilesPersist: Boolean get() = true
}

/** A [WebEngineFactory] that runs [create], so call sites can write `WebEngineFactory { config -> … }`. */
@WebEngineSpi
public fun WebEngineFactory(create: suspend (EngineConfig) -> WebEngineResult): WebEngineFactory =
    LambdaEngineFactory(create)

private class LambdaEngineFactory(private val block: suspend (EngineConfig) -> WebEngineResult) : WebEngineFactory {
    override suspend fun create(config: EngineConfig): WebEngineResult = block(config)
}

/**
 * The page-initiated requests an engine asks about. Supplied by the runtime while the engine is leased.
 * - [onNavigation] and [onNewWindow] answer synchronously, as Android and WKWebView need. They may be called on the
 *   engine's own UI thread (see [WebEngine]), so they answer fast, thread-safe and without blocking.
 * - The rest may suspend.
 */
@WebEngineSpi
public interface EngineClient {
    public fun onNavigation(request: NavigationRequest): NavigationDecision
    public suspend fun onDialog(dialog: WebDialog): DialogResult
    public suspend fun onFileChooser(request: FileChooserRequest): List<String>?
    public suspend fun onPermission(request: PermissionRequest): Boolean
    public suspend fun onDownload(request: DownloadRequest): DownloadTarget?
    public fun onNewWindow(request: NewWindowRequest): NewWindowDecision

    /** A key the page left unused, for the app's shortcuts ([dev.supermux.webview.WebClient.onUnusedKey]). Main thread. */
    public fun onUnusedKey(event: androidx.compose.ui.input.key.KeyEvent): Boolean = false
}

@WebEngineSpi
public sealed interface EngineEvent {
    /**
     * A main-frame commit or a same-document URL change, in the terms the [WebEngine] contract sets. [url] is null
     * only for a commit whose URL the engine can't read, which is opaque; a same-document change always has its URL.
     */
    public data class UrlChanged(val url: String?) : EngineEvent
    public data class TitleChanged(val title: String?) : EngineEvent
    /** Load progress in 0..1, or null when idle. */
    public data class Progress(val progress: Float?) : EngineEvent
    public data class HistoryChanged(val canGoBack: Boolean, val canGoForward: Boolean) : EngineEvent
    /**
     * The current document is shown in its place with its content: the engine has drawn it there, under the runtime's
     * cover, for at least a frame. Not its commit, and not its bare background: the runtime lifts the cover on this, so
     * the first frame without the cover is one the page has drawn.
     */
    public data object FirstPaint : EngineEvent
    /**
     * The engine let the current document go on its own, and its surface shows nothing of it until the next
     * [FirstPaint]: the web gives the slot of a page of another site that is off screen to one on screen. The runtime
     * covers the view again, as before a first paint; the engine loads the page afresh when it can show it again.
     */
    public data object PaintLost : EngineEvent
    /** The main frame failed to load. Subframe and subresource failures are not reported. */
    public data class Error(val error: WebError) : EngineEvent
    /** A console message the engine captured natively. Pages running the shim report through [PageMessage]. */
    public data class Console(val message: ConsoleMessage) : EngineEvent
    /**
     * A bridge message from the main frame's document: [json] in the bridge's JSON wire format, from [origin], the
     * engine's report of that document's origin (see **Origins** in the [WebEngine] contract).
     */
    public data class PageMessage(val origin: String, val json: String) : EngineEvent
    /**
     * The document's size in CSS pixels, if the engine measures it natively. [viewportHeightCss] is the height of the
     * engine's viewport in CSS pixels, where the engine knows it. With it, the runtime catches a page that grows with
     * its own viewport (`100vh` plus a margin), which would otherwise grow a WrapContentHeight view to its max.
     *
     * Engines that inject the shim don't also report sizes natively: the shim reports them, and two sources that
     * measure the same page a little differently look like a page that keeps changing on its own.
     */
    public data class ContentSize(val widthCss: Float, val heightCss: Float, val viewportHeightCss: Float? = null) : EngineEvent
    /**
     * Keyboard focus entered ([focused]) or left the page. Engines report it, because Compose never sees pointer
     * events over native views or iframes.
     */
    public data class FocusChanged(val focused: Boolean) : EngineEvent
    /** The renderer died. The engine is unusable and will be destroyed, not recycled. */
    public data object Crashed : EngineEvent
}

/**
 * One live browser engine (spec §3). Engines are pooled and reused.
 *
 * Contract:
 * - "Main" is the thread of the runtime's `Dispatchers.Main`. The runtime calls every member there. Events may be
 *   emitted from any thread.
 * - [EngineClient.onNavigation] and [EngineClient.onNewWindow] answer synchronously and may be called on the engine's
 *   own UI thread (on desktop, AppKit's or WebView2's, not Compose's). Answers must be fast, thread-safe and
 *   non-blocking; side effects hop to main.
 * - The runtime subscribes to [events] before [load], [restoreState] or [replayState]. Events emitted with no subscriber
 *   (a parked page's) are buffered for the next one, bounded as **Buffering** says.
 * - **Documents.** Once [load], [reload] or [restoreState] returns, no event caused by an earlier document is
 *   delivered, even one already buffered: the runtime may show other content now, and another party's page must not
 *   write into its title, size or bridge. Engines filter by navigation (a navigation id, or the document each message
 *   came from), not by URL, which two documents can share. [EngineEvent.Crashed] is the engine's, not a document's.
 * - **Buffering.** A subscriber may fall behind, so engines buffer events:
 *   - [EngineEvent.UrlChanged], [EngineEvent.FirstPaint], [EngineEvent.Error], [EngineEvent.Crashed],
 *     [EngineEvent.FocusChanged], [EngineEvent.HistoryChanged] and a page's `$ready` are never dropped.
 *   - Repeated `$ready`s from one document, and latest-value events ([EngineEvent.TitleChanged],
 *     [EngineEvent.Progress], [EngineEvent.ContentSize]), may be coalesced to the latest, but never dropped entirely.
 *     A page flooding its own `$ready`s can't then grow the buffer.
 *   - Engines detect a `$ready` the way the bridge does, by its prefix, without parsing it: a page message of at most
 *     [dev.supermux.webview.bridge.WebBridge.READY_MAX_CHARS] characters that starts with
 *     [dev.supermux.webview.bridge.WebBridge.READY_PREFIX].
 *   - Under a flood, engines may drop or coalesce other page messages and console output before they buffer them, so
 *     the buffer stays bounded.
 *   - While no one subscribes (a parked page, for up to 10 minutes), only what the next subscriber needs is kept, at
 *     most one event of each kind: the latest of each state event (commit, title, history, progress, size, error,
 *     focus, a lost paint, the crash) and the page's latest `$ready`, in the order each last happened. No
 *     [EngineEvent.FirstPaint], which means drawn in place, and a page nobody subscribes to has none. Other page messages
 *     and console output are dropped as they come: they reach no one (**Parking**). So a parked page holds nothing of
 *     what it says, however much, and stays adoptable. [EngineEventQueue] does all of this.
 * - [EngineEvent.UrlChanged] reports a main-frame commit, before the new document can post a message. It uses the
 *   same terms as message origins: a sandboxed srcdoc document commits as its content's local origin URL.
 * - **Painting.** There must never be a white or blank frame.
 *   - After creation or a reset, the surface stays invisible until [EngineEvent.FirstPaint] for the first document, or
 *     a main-frame [EngineEvent.Error]. The runtime's cover hides it meanwhile.
 *   - [EngineEvent.FirstPaint] means the document is drawn in its place with its content, under the cover, for at least
 *     a frame (seamless handoff): the page draws, unseen, before the cover goes, so no frame shows less than the page.
 *     Android waits for the document's first contentful paint (or its load), then a visual state callback and two
 *     frames; iOS for its first contentful paint (or its load, or 3 s) and two animation frames, then two display ticks
 *     with the web view in its window; macOS for its content (its first contentful paint, its load, or a wait), then two
 *     display ticks with its surface placed and still in its window; Linux until a surface has drawn the frame with its
 *     content, then two Compose frames; the web draws the frame at `opacity: 0` and shows it a frame after its commit
 *     and its first contentful paint (or its DOM and two frames, its load, or 3 s).
 *   - Between documents (page-initiated, reload or history navigations) the engine keeps showing the previous document
 *     until the next one paints, as Android WebView and WKWebView already do ("paint holding"). The runtime covers
 *     only the documents it starts itself.
 *   - An engine that lets the current document go on its own reports [EngineEvent.PaintLost]: the runtime covers the
 *     view again until the next [EngineEvent.FirstPaint].
 *   - [EngineEvent.Error] is main-frame only.
 * - Only navigations the page starts go through [client]; [load], [restoreState], back, forward and reload never do.
 *   OpenExternally means Block for the engine, because the runtime opens the URL.
 * - Engines that inject the shim don't also forward native console messages for the same pages.
 * - Certificate errors are never bypassed.
 * - Nothing thrown inside a platform callback may reach the app: failures become events.
 * - [release] destroys the engine.
 * - **Messages.** [EngineEvent.PageMessage] comes only from the main frame's document. Engines drop messages from
 *   subframes (Android `isMainFrame`, WebKit `frameInfo.isMainFrame`). WPE has no `frameInfo`: it uses its script
 *   world and frame APIs.
 * - **Origins.** "Origin" always means the document's origin (`self.origin`), not the URL's (`location.origin`).
 *   - Origins are the engine's report of the document's origin, never the page's: a srcdoc document maps to its
 *     content's local origin.
 *   - An inherited `about:blank` commits as opaque.
 * - **Delivery.**
 *   - [postMessage] checks the document's origin in the delivering script. That check only holds where the script
 *     runs in an isolated world (WebKit content worlds, WPE script worlds): in the page's own world, the page can
 *     redefine `self.origin`.
 *   - Where it runs in the page's own world (WebView2), deliver by executing a call to a receiver installed at
 *     document creation, before any page script, on every document. The receiver can't be replaced, and compares the
 *     origin it captured then, using built-ins captured then. Never deliver through a channel page scripts can listen
 *     to, such as `chrome.webview` message events. Inbound messages are authenticated the same way.
 *   - On the web, delivery uses a per-document `MessagePort`, never `'*'`. The port belongs to the web engine's own
 *     shim variant (Plan 2), which creates it and transfers it with its `$ready`; the common
 *     [dev.supermux.webview.bridge.BridgeShim] creates none.
 *   - Android uses the per-document reply proxy of that document's last message.
 * - **Commits.**
 *   - `UrlChanged(null)` is a main-frame commit whose URL can't be read; the bridge treats it as opaque.
 *   - [EngineEvent.UrlChanged] also reports same-document URL changes (pushState, fragments) where the engine can see
 *     them, and never as `UrlChanged(null)`. Inside a cross-origin iframe they can't be seen.
 *   - An engine that learns of commits late (the web engine learns from the iframe's `load` event, not from
 *     [WebEngine.load]) must not report a commit after that document's own `$ready`.
 * - **After reset.**
 *   - [EngineEvent.HistoryChanged] and back/forward behave as if history began with the next load.
 *   - Ephemeral data is per engine: one engine's reset never touches another live engine's data.
 *   - The runtime never cancels [reset].
 * - **Threads.** Engines call the suspend [EngineClient] members on main. [client] and [isUsable] are main-thread
 *   state. An engine that answers [EngineClient.onNavigation] off main reads [client] through a copy it publishes
 *   safely for that thread.
 * - **Mid-lease configure.** [configure] may be called again mid-lease, for a theme or settings change, and applies
 *   to the current page where the platform allows.
 * - **After release.** Every member is a no-op after [release], because JNI engines must never touch freed native
 *   objects.
 * - **Parking.** When a live view leaves the composition, the runtime may keep its page live for the next view of the
 *   same page (a list item scrolled out and back): it unbinds, sets [client] to null, calls `setVisible(false)`, and its
 *   [Surface] leaves the composition. The engine keeps the document and its state meanwhile, with no subscriber; it may
 *   throttle the page as for any hidden one. Then one of:
 *   - A view adopts it, subscribing anew and calling [replayState] (no [configure] unless the setup changed, no [load]).
 *     Only a view that can show the page as it is: the same scripts on or off, user agent and transparency, and bridge
 *     origins that still include the page's, which a document keeps from its start; another theme or inspector is
 *     configured mid-lease.
 *   - The pool reclaims it, for a view that needs the slot or once it has been parked too long: the page saves itself
 *     first, with no view and a bridge of its own. The runtime subscribes, calls [replayState], asks the page for its
 *     state (`$saveState`, by [postMessage]) and calls [saveState]; then the engine is reset or released as usual.
 *   - The pool gives it back unsaved, reset or released: a clear, or a forget of its content.
 *   - The engine dies meanwhile (its renderer crashed, or the platform retired it): it tells the pool, through the
 *     [onUnusable] the pool set when it parked the page, and the pool releases it at once.
 *
 *   What the page says while parked (page messages but its `$ready`, console output) reaches no one: it was said while
 *   nobody listened. Engines drop it as it comes (**Buffering**), and the runtime drops what a new subscriber hears of
 *   it before [replayState] all the same. Saying it costs the page nothing: however chatty, it stays adoptable. What the
 *   page says from the replay on reaches the adopting view, even before the page has answered the bridge's `$hello`
 *   with its `$ready`.
 */
@WebEngineSpi
public interface WebEngine {
    public val mode: EmbeddingMode
    public val events: Flow<EngineEvent>

    /**
     * Answers the page's requests while the engine is leased. With none, every request gets its safe default:
     * navigations and new windows are blocked, dialogs dismissed (beforeunload leaves the page), file choosers
     * cancelled, and permissions and downloads denied.
     */
    public var client: EngineClient?

    /** False, for good, once the renderer crashed or the engine was released. The pool checks it before reuse. */
    public val isUsable: Boolean

    /**
     * Whom to tell when [isUsable] turns false by the engine's own doing, while no view holds it: its renderer died, or
     * the platform retired it. The pool sets it when it parks a page (see **Parking**) and clears it when the page
     * leaves the pool, so a page no view can adopt anymore is released at once, rather than left alive until the next
     * lease, or until its park expires. Main-thread state: the engine calls it on main, once, after [isUsable] turned
     * false, and after the [EngineEvent.Crashed] it offers, if it offers one; never for its own [release]. Optional: an
     * engine that never calls it is released at the next lease instead.
     */
    public var onUnusable: (() -> Unit)?
        get() = null
        set(@Suppress("UNUSED_PARAMETER") value) {}

    /**
     * Applies a lease's [setup]. The runtime calls it before every [load] or [restoreState] of a lease, and may call
     * it again mid-lease (a theme or settings change); it applies to the current page where the platform allows.
     */
    public fun configure(setup: PageSetup)

    public fun load(content: WebContent)
    public fun goBack()
    public fun goForward()
    public fun reload()
    public fun stop()

    /** Finds [query] in the page, the next match after the current one, or the previous one when [backwards]. Null when the engine can't. */
    public suspend fun find(query: String, backwards: Boolean): FindResult? = null

    /** Clears find's highlight and selection. */
    public fun clearFind() {}

    /** Sets the page's zoom, 1.0 being 100 %. False when the engine can't. */
    public fun setZoom(factor: Float): Boolean = false

    /** Shows the page as [emulation]'s device, or as itself again (null). False when the engine can't (#122). */
    public fun emulateDevice(emulation: dev.supermux.webview.DeviceEmulation?): Boolean = false

    /** Puts [cookie] in the view's profile, done when this returns true. False when the engine can't. */
    public suspend fun setCookie(cookie: WebCookie): Boolean = false

    /**
     * Removes what the view's profile keeps for [origins] (`https://host[:port]`), done when this returns true:
     * - their cookies: those whose domain is one of their hosts, never a parent domain's, so another site's login stays;
     * - their storage (local and session storage, IndexedDB, Cache Storage, service workers);
     * - their HTTP cache, or, where the engine can only clear its cache whole, the profile's whole cache (only a cache).
     * False when the engine can't. [WebViewRuntime.clearSiteData][dev.supermux.webview.runtime.WebViewRuntime.clearSiteData]
     * is the app's way in.
     */
    public suspend fun clearSiteData(origins: Set<String>): Boolean = false

    /** Opens the engine's inspector on this page, or says where the user can. */
    public fun openInspector(): InspectorResult = InspectorResult.Unsupported

    /** Runs [script] in the page and returns its result JSON-encoded, or null. */
    public suspend fun evaluate(script: String): String?

    /**
     * #191: runs [script] in a script world of its own (its own globals; the page can't see, call or replace what it
     * defines), in the main frame, and returns its result JSON-encoded. Null when the engine has no such world: a
     * caller then decides whether the page's world will do.
     */
    public suspend fun evaluateIsolated(script: String): String? = null

    /**
     * #191: real (trusted) pointer input at ([fx], [fy]), fractions of the viewport: [clicks] presses of [button]
     * (0 main, 2 secondary), or a move there with no press when [clicks] is 0. False when the engine can only script it.
     */
    public suspend fun inputPointer(fx: Float, fy: Float, button: Int, clicks: Int): Boolean = false

    /** #191: [text] typed into what has focus, as real input. False when the engine can only script it. */
    public suspend fun inputText(text: String): Boolean = false

    /**
     * #191: one key ([key] as the DOM names it: `Enter`, `ArrowDown`, `a`) with [modifiers] (1 Shift, 2 Ctrl, 4 Alt,
     * 8 Meta) held, as real input. False when the engine can only script it.
     */
    public suspend fun inputKey(key: String, modifiers: Int): Boolean = false

    /**
     * Delivers a bridge message to the main frame's shim (`window.__hostBridgeReceive`), only if the main frame's
     * document has origin [targetOrigin] (its `self.origin`) when the message arrives; otherwise drops it. Check at
     * delivery, never against a URL read earlier: use the reply proxy of that document's last message (Android), a
     * per-document `MessagePort` (web), an origin test inside the delivering script in an isolated world (WebKit,
     * WPE), or a receiver installed at document creation (WebView2). See **Delivery** in the contract above.
     */
    public fun postMessage(json: String, targetOrigin: String)

    /**
     * The page as it looks now.
     * - Null until [EngineEvent.FirstPaint] for the current document: a page that hasn't painted would give a white
     *   image.
     * - Valid only while [Surface] is in the composition and laid out with a non-zero size: otherwise null, as it is
     *   where a snapshot is impossible (a cross-origin iframe).
     */
    public suspend fun snapshot(): ImageBitmap?

    /** Opaque engine state (history, scroll) for [restoreState], or null where unsupported. */
    public suspend fun saveState(): ByteArray?

    /**
     * Restores [state] from [saveState] and reloads the saved page, which is [content]'s. While it restores, the
     * engine serves local content ([WebContent.Html], [WebContent.Bundle]) from [content]. Returns false when it
     * can't (the state is unknown or unsupported, or isn't [content]'s); the runtime then loads [content] instead.
     */
    public fun restoreState(state: ByteArray, content: WebContent): Boolean

    /**
     * Whether the view is on screen. Engines may throttle a hidden page; frame engines stop capturing. A parked page
     * (see **Parking**) is hidden too, with no [Surface] in the composition: engines keep its document as it is, ready
     * to show again, never reloading it, but for the web's budget of pages of other sites: a hidden page there may give
     * its slot to one on screen, and loads afresh when its view shows it again.
     */
    public fun setVisible(visible: Boolean) {}

    /**
     * Tells the subscriber what the page is now, as the events it would have heard: [EngineEvent.UrlChanged] for the
     * current document, then [EngineEvent.HistoryChanged], [EngineEvent.TitleChanged] and the latest
     * [EngineEvent.ContentSize], where the engine knows them, and [EngineEvent.FirstPaint] if the current document has
     * painted, once it is drawn again in its new place, as any first paint means ([EngineEvent.FirstPaint]): never at
     * once, since a parked page had no place. Nothing when there is no document.
     *
     * The runtime calls it after subscribing to [events], when a view adopts a parked page (see **Parking**): the
     * page's events went to the view before it, or to no one, and the replay brings the new view up to date. Its
     * [EngineEvent.FirstPaint] lifts the view's cover; one the view hears before it asks for the replay doesn't. It is
     * also how a page the pool reclaims tells its own bridge where it is. The page isn't navigated or reloaded. The
     * replayed events belong
     * to the current document, and are buffered like any others. Engines whose page reports its size through the shim
     * leave the size to it: the page reports it again when the bridge asks it to announce itself (`$hello`).
     *
     * No default: an engine that replayed nothing would leave an adopted page under its view's cover.
     */
    public fun replayState()

    /** Moves keyboard focus into the page. */
    public fun requestFocus() {}

    /**
     * Whether the runtime gives the page its overlay cut-outs ([applyOverlays]): the web's iframe, which sits above
     * Compose and cuts them out of itself, and macOS, whose page Compose draws over but which takes presses natively, so
     * the marked overlays decide where it doesn't. Other engines that Compose draws over (Android, iOS, frame-mode
     * desktops) return false, and the runtime then computes no cut-outs for them: a live page that moves costs a cut-out
     * computation a frame otherwise. Read once per lease.
     */
    public val needsCutouts: Boolean get() = true

    /** Cuts overlays out of a page that sits above Compose. A no-op where Compose already draws on top. */
    public fun applyOverlays(cutouts: OverlayCutouts)

    /**
     * What is over the page as the runtime is about to ask for a [snapshot]: told just before each one to an engine
     * that Compose draws over ([needsCutouts] false), which isn't told its cut-outs otherwise. A snapshot that copies the
     * screen, rather than draw the page itself, would take in whatever the app draws over the page: an engine takes one
     * only when [OverlayCutouts.isNone] (the page wholly on screen, and no overlay or scrim the app marked over it), and
     * only for the snapshot that follows. Optional: engines that draw their page themselves can ignore it.
     */
    public fun overlaysAtSnapshot(cutouts: OverlayCutouts) {}

    /**
     * Hosts the engine in the composition: its native view, or its frames.
     *
     * When an engine changes hands, the runtime waits for the view that had it to let go of its surface before the
     * next view composes it, so a native view isn't added to a new parent while it still has the old one. The wait is
     * bounded, at 500 ms: a composition that doesn't let go by then (one that stopped recomposing) doesn't keep the
     * engine from the next view, and the Surface may then be composed in its new place before it leaves the old one.
     */
    @Composable
    public fun Surface(modifier: Modifier)

    /**
     * Readies the engine for another lease. Returns true only if, once it returns:
     * - no navigation can reach a page from before the reset: the back-forward list is empty, or entries from before
     *   the reset are refused, including the page's own `history.back()`;
     * - no event caused by anything before or during the reset is ever delivered;
     * - client requests still pending were answered with their safe default;
     * - per-lease scripts, message listeners and permission grants are gone;
     * - a [WebProfile.Ephemeral] engine's site data is wiped, without touching any other profile's.
     *
     * Returns false when it can't guarantee all of that; the pool then destroys the engine. Never throws.
     */
    public suspend fun reset(): Boolean

    /** Destroys the engine. */
    public fun release()
}

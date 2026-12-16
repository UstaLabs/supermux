package dev.supermux.ui.browser.agent

import dev.supermux.proto.ClientFrame
import dev.supermux.proto.ServerFrame
import dev.supermux.state.FleetStore
import dev.supermux.state.HostStore
import dev.supermux.ui.browser.AppWebViews
import dev.supermux.ui.browser.pagePng
import dev.supermux.ui.resources.Res
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * #191: lets sessions on every connected broker use this device's Browser tabs. One per process (a desktop's windows
 * share it), started by each native app ([start]); the web app never starts it, its frames can't run a session's
 * commands. Per broker: says which tabs this device runs (`browser_live`, again after each reconnect, and whenever the
 * set or a tab's state changes) and runs its `browser_cmd`s, one at a time per tab, on the main thread.
 */
object BrowserAgents {
    private val scope = MainScope()
    private val owners = mutableMapOf<String, HostStore>()
    private val jobs = mutableMapOf<HostStore, Job>()
    private var started = false

    /** What the Browser pane draws: the strip, glow, cursor, highlight and ask prompt of each tab a session uses. */
    val tabs: AgentTabs = AgentTabs(onStop = { view, session ->
        val store = owners[view]
        if (store != null) scope.launch { runCatching { store.client.send(ClientFrame.BrowserStop(view, session)) } }
    })

    /**
     * The app is on screen (phones: in the foreground). In the background the OS pauses its pages: commands answer
     * "asleep" at once, and the broker hears this device can't run tabs now.
     */
    var foreground: Boolean = true

    private var hostOwner: Any? = null
    /** [AgentTabsHost] runs once per process: the first window that composes it holds it. */
    fun claimHost(owner: Any): Boolean { if (hostOwner == null) hostOwner = owner; return hostOwner === owner }
    fun releaseHost(owner: Any) { if (hostOwner === owner) hostOwner = null }

    private var scriptCache: String? = null
    private suspend fun script(): String = scriptCache ?: Res.readBytes("files/browser-agent/agent.js").decodeToString().also { scriptCache = it }

    private fun pageOf(view: String): AgentPage? = AppWebViews.appIfMade?.pageFor(view)?.state?.let(::WebViewAgentPage)

    /** [platform]: `macos`, `windows`, `linux`, `android`, `ios`; [apple]: Mod is ⌘. Idempotent. */
    fun start(fleet: FleetStore, platform: String, apple: Boolean) {
        if (started) return
        started = true
        dev.supermux.ui.browser.BrowserAgentHooks.ui = NativeBrowserAgentUi
        scope.launch {
            fleet.hostStores.collect { stores ->
                (jobs.keys - stores.toSet()).forEach { jobs.remove(it)?.cancel() }
                stores.filter { it !in jobs }.forEach { store -> jobs[store] = scope.launch { serve(store, platform, apple) } }
            }
        }
    }

    private suspend fun serve(store: HostStore, platform: String, apple: Boolean) {
        val agent = BrowserAgent(
            page = ::pageOf,
            openPage = { view, _, _ ->
                // The broker added the tab to the session's workspace; this device runs it once it shows a page.
                withTimeoutOrNull(AgentTiming().openMs) {
                    var p: AgentPage? = null
                    while (p == null) {
                        p = pageOf(view)?.takeIf { it.live }
                        if (p == null) delay(200)
                    }
                    p
                }
            },
            script = ::script,
            tabs = tabs,
            png = ::pagePng,
            fetchFile = { id -> store.fileBytes(id) },
            apple = apple,
        )
        val locks = mutableMapOf<String, Mutex>()
        kotlinx.coroutines.coroutineScope { serveFrames(store, agent, locks); announce(store, platform) }
    }

    private fun kotlinx.coroutines.CoroutineScope.serveFrames(store: HostStore, agent: BrowserAgent, locks: MutableMap<String, Mutex>) {
        launch {
            store.client.frames.filterIsInstance<ServerFrame.BrowserCmd>().collect { cmd ->
                owners[cmd.view] = store
                if (!foreground) {
                    // i18n-ok: the CLI's answer to a session, never shown to the person
                    val asleep = ClientFrame.BrowserResult(cmd.id, ok = false, error = "supermux is in the background on this device", code = "asleep", hint = "ask the user to open supermux")
                    scope.launch { runCatching { store.client.send(asleep) } }
                    return@collect
                }
                scope.launch {
                    val result = locks.getOrPut(cmd.view) { Mutex() }.withLock { agent.run(cmd) }
                    runCatching { store.client.send(result) }
                }
            }
        }
    }

    private suspend fun announce(store: HostStore, platform: String) {
        // What this device runs: checked every 2 s, sent when it changes, after each reconnect, and at least every 30 s.
        var last: ClientFrame.BrowserLive? = null
        var lastSnapshot = -1
        var sinceSent = 0
        while (true) {
            if (store.brokerTakes("browser_live")) {
                val frame = ClientFrame.BrowserLive(
                    views = AppWebViews.appIfMade?.liveViewIds().orEmpty().sorted(),
                    drive = foreground,
                    platform = platform,
                    states = tabs.states(),
                )
                val snap = store.brokerSnapshots.value
                if (frame != last || snap != lastSnapshot || sinceSent >= 15) {
                    if (runCatching { store.client.send(frame) }.isSuccess) { last = frame; lastSnapshot = snap; sinceSent = 0 }
                }
            }
            delay(2_000)
            sinceSent++
        }
    }
}

/** #191: the agent UI the native apps install ([BrowserAgents.start]). */
private object NativeBrowserAgentUi : dev.supermux.ui.browser.BrowserAgentUi {
    @androidx.compose.runtime.Composable override fun Strip(view: String, touch: Boolean) = AgentStrip(view, touch)
    @androidx.compose.runtime.Composable override fun PageLayers(view: String, touch: Boolean) = AgentPageLayers(view, touch)
    @androidx.compose.runtime.Composable override fun LiveCard(sessionId: String?, host: (String) -> String?, onOpen: (String) -> Unit) = AgentLiveCard(sessionId, host, onOpen)
    @androidx.compose.runtime.Composable override fun TabsHost(fleet: FleetStore, phone: Boolean) = AgentTabsHost(fleet, phone)
    @androidx.compose.runtime.Composable override fun Shown(view: String) = ShownBrowserTabs.Register(view)
    @androidx.compose.runtime.Composable override fun holds(view: String): Boolean = BrowserAgents.tabs.tabs.containsKey(view)
    override fun foreground(on: Boolean) { BrowserAgents.foreground = on }
}

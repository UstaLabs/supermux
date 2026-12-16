package dev.supermux.ios

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.window.ComposeUIViewController
import dev.supermux.auth.SecureTokenStore
import dev.supermux.host.IosHostStores
import dev.supermux.host.workspaceForSession
import dev.supermux.net.PairUrl
import dev.supermux.net.iosHttpFactory
import dev.supermux.pairing.PairingCode
import dev.supermux.pairing.PairingState
import dev.supermux.pairing.asPairingStore
import dev.supermux.proto.ServerFrame
import dev.supermux.settings.NSUserDefaultsSettingsStore
import dev.supermux.settings.migrateSwiftPrefsOnce
import dev.supermux.state.FleetStore
import dev.supermux.state.HostStore
import dev.supermux.state.HostStoreDeps
import dev.supermux.state.WalkthroughSeam
import dev.supermux.ui.adaptive.LocalWindowWidthClass
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.localized
import dev.supermux.ui.adaptive.WindowWidthClass
import dev.supermux.ui.chat.MessageTts
import dev.supermux.ui.editor.WalkthroughState
import dev.supermux.ui.intro.OnboardingFlow
import dev.supermux.ui.prefs.ShellStateSeed
import dev.supermux.ui.prefs.UiPrefs
import dev.supermux.ui.prefs.seedShellState
import dev.supermux.ui.push.PushTapHandle
import dev.supermux.ui.push.notificationCancelSessionIds
import dev.supermux.ui.push.pushTapHandleDecision
import dev.supermux.ui.push.resolvePushTap
import dev.supermux.ui.settings.FleetSettingsSection
import dev.supermux.ui.shell.ShellUiState
import dev.supermux.ui.shell.SupermuxApp
import dev.supermux.ui.shell.visibleWorkspaceChatIdsAt
import dev.supermux.ui.theme.AppearanceMode
import dev.supermux.ui.theme.nextAppearance
import dev.supermux.ui.theme.paintedAppearance
import dev.supermux.workspace.toDomainOrNull
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import platform.Foundation.NSUserDefaults
import platform.UIKit.UIDevice
import platform.UIKit.UIViewController

/**
 * The iOS half of the walkthrough seam — `:shared`'s [WalkthroughSeam] over `:ui`'s
 * [WalkthroughState]. Identical to `AndroidWalkthroughSeam` and `DesktopWalkthroughSeam`, and kept
 * beside the DI that installs it, because the store's generic parameter is chosen per app.
 */
object IosWalkthroughSeam : WalkthroughSeam<WalkthroughState> {
    override fun create(sessionId: String) = WalkthroughState(sessionId)
    override fun apply(state: WalkthroughState, frame: ServerFrame) = state.applyServerFrame(frame)
}

/**
 * The single entry point Swift calls: a `UIViewController` hosting the shared Compose root.
 *
 * Swift's job is to build this, put it inside a `UINavigationController` with a hidden bar (which
 * is what delivers the interactive swipe-back to `PredictiveBackHandler`), and hand over an
 * [IosBridge] for the things only Swift can do.
 *
 * The launch ORDER below is load-bearing and mirrors `MainActivity`'s, including the invariant that
 * cost Android a regression once:
 *
 *  1. **Migrations, before anything reads.** The Swift preferences are copied onto the shared keys
 *     and the legacy single-host pairing is folded into the fleet store. Both are idempotent, and
 *     both must precede the pairing check — the `SM_PAIR_TOKEN`/`SM_PAIR_BASE` launch seed writes
 *     the LEGACY store, so without the second one a seeded simulator would boot un-paired.
 *  2. **Seeds are read BLOCKING, before the first frame.** `NSUserDefaults` is synchronous, so this
 *     costs nothing and buys a first frame in the right theme with the sidebar at the right width.
 *     Collecting them asynchronously instead would paint every cold start in the default theme for
 *     a frame or two. (This is why `runBlocking` is safe here specifically: the store is a
 *     dictionary read, and nothing inside dispatches back to Main.)
 *  3. **The `FleetStore` is built BELOW the pairing gate.** Its initialiser snapshots the paired-host
 *     list exactly once, and pairing writes that list — so a store built before the gate would
 *     snapshot zero hosts and a freshly-paired device would sit empty until the app was relaunched.
 *     See `MainActivity`'s `launchOrder`, which is the same rule written as a test.
 */
fun MainViewController(bridge: IosBridge = NoopIosBridge): UIViewController {
    val defaults = NSUserDefaults.standardUserDefaults
    // The SwiftUI shell's preferences onto the shared keys, once (see migrateSwiftPrefsOnce): the
    // theme, chat density, drafts and collapsed groups an upgrading user already chose.
    migrateSwiftPrefsOnce(defaults)
    // The legacy single-host pairing into the fleet store, here at CONSTRUCTION — the same place
    // Android runs it (`MainActivity`'s pre-gate `remember`, and again in `AppViewModel`'s fleet
    // initialiser). Running it only from the pairing gate's `onPaired`, as this first did, is
    // wrong for the two cases that never pass through that callback:
    //
    //  1. The `SM_PAIR_TOKEN`/`SM_PAIR_BASE` launch seed. `SupermuxApp.swift` writes ONLY the
    //     legacy pairing, so `isPaired()` is already true on the next launch, the gate is skipped
    //     entirely, and `buildFleet` would snapshot an empty `PairedHostStore` — a seeded
    //     simulator that looks paired and has no hosts.
    //  2. A user upgrading from a PRE-multi-host SwiftUI build, whose only record is the legacy
    //     pair. Same path, same empty fleet, except it is a real person's device.
    //
    // It is idempotent (it no-ops once the store holds any host), so running it on every launch —
    // and again from `onPaired` below, for the pairing that happens after this point — is safe.
    IosHostStores.migrateFromLegacyIfNeeded()

    val deps = HostStoreDeps(
        httpFactory = iosHttpFactory(),
        settings = NSUserDefaultsSettingsStore(defaults),
        media = IosMedia.cache,
        clientInfo = dev.supermux.net.ClientInfo(
            surface = "ios",
            version = platform.Foundation.NSBundle.mainBundle.infoDictionary?.get("CFBundleShortVersionString") as? String,
            os = "ios",
            osMajor = platform.UIKit.UIDevice.currentDevice.systemVersion.substringBefore('.').toIntOrNull(),
        ),
    )
    val uiPrefs = UiPrefs(deps.settings)

    // The app's own scope. `Dispatchers.Main` because everything it drives ends up in a Compose
    // state read; `SupervisorJob` so one failed collector cannot tear the app's state down. It is
    // deliberately never cancelled — this scope's lifetime IS the app's, and iOS does not destroy
    // and re-create the root view controller the way an Android activity is destroyed.
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    val appearanceSeed: AppearanceMode
    val textScaleSeed: Float
    val shellSeed: ShellStateSeed
    val collapsedPathsSeed: Set<String>
    runBlocking {
        appearanceSeed = uiPrefs.appearance(AppearanceMode.SYSTEM).first()
        textScaleSeed = uiPrefs.textScale.first()
        // Nothing to drain: the SwiftUI sidebar values were migrated above under the shared keys,
        // so this reads back whatever is now stored.
        shellSeed = uiPrefs.seedShellState()
        collapsedPathsSeed = uiPrefs.collapsedProjectPaths.first()
    }

    return ComposeUIViewController {
        val platform = remember { IosPlatform(bridge) }
        val appearance by uiPrefs.appearance(AppearanceMode.SYSTEM).collectAsState(appearanceSeed)
        val textScale by uiPrefs.textScale.collectAsState(textScaleSeed)
        // The sidebar footer's theme toggle, exactly as Android resolves it: SYSTEM is not a
        // state the toggle can flip, so resolve it to what is actually on screen first — the
        // icon and the flip then match what the user sees.
        val systemDark = androidx.compose.foundation.isSystemInDarkTheme()
        val effectiveAppearance = paintedAppearance(appearance, AppearanceMode.SYSTEM, systemDark)

        IosTheme(
            platform = platform,
            appearance = appearance,
            textScale = textScale,
            uiPrefs = uiPrefs,
        ) {
            // The legacy single-host migration runs at construction above, so "paired" is the union
            // of both stores: the fleet has hosts, or the legacy pairing the gate itself writes is
            // present. Android asks only the legacy store; asking both additionally covers the user
            // who paired under the SwiftUI shell, whose hosts live in the fleet store already.
            //
            // `remember` and not `rememberSaveable`, unlike Android: there is no activity
            // recreation on iOS, so there is no saved state to restore across one.
            var paired by remember { mutableStateOf(isPaired()) }

            // One main window owns the fleet (see `IosWindows.mainOwner`). Decided in the first
            // composition, before anything below builds a second `FleetStore`.
            val owner = remember { Any() }
            val isMain = remember {
                val current = IosWindows.mainOwner
                if (current == null) IosWindows.mainOwner = owner
                current == null || current === owner
            }
            DisposableEffect(owner) {
                onDispose { if (IosWindows.mainOwner === owner) IosWindows.mainOwner = null }
            }
            if (!isMain) {
                AlreadyOpenElsewhere()
                return@IosTheme
            }

            val openedUrl by IosAppState.openedUrl.collectAsState()

            if (!paired) {
                // The same shared intro + pairing flow Android runs (cluster G6), over `:shared`'s
                // PairingState. It writes the LEGACY store, which `IosHostStores` then folds into
                // the fleet — which is why the fleet below must not exist yet.
                val pairing = remember {
                    PairingState(
                        store = SecureTokenStore().asPairingStore(),
                        scope = appScope,
                        httpFactory = { deps.httpFactory(null) },
                        deviceName = UIDevice.currentDevice.name,
                    )
                }
                val deepLink = remember(openedUrl) {
                    openedUrl?.let { PairUrl.parse(it, SecureTokenStore().loadBaseUrl()) }
                }
                OnboardingFlow(
                    pairing = pairing,
                    onPaired = {
                        // Fold the pairing the gate JUST wrote into the fleet store, so the
                        // FleetStore built on the next composition sees a host rather than none.
                        // The construction-time call above cannot cover this one: it ran before
                        // this pairing existed.
                        IosHostStores.migrateFromLegacyIfNeeded()
                        IosAppState.consumeOpenedUrl()
                        paired = true
                        // The one call the SwiftUI branch made here and the Compose branch did
                        // not: APNs registration is gated on being paired, so a device that pairs
                        // during THIS launch — the common case, and the only case for a first
                        // install opened from a `supermux://pair` link — never registers unless
                        // something asks again once pairing exists. The `LaunchedEffect(paired)`
                        // below is that something; this is belt and braces for the same reason
                        // `PushManager.registerIfPaired` is idempotent.
                        platform.push.registerIfPaired()
                    },
                    initialDeepLink = deepLink,
                )
                return@IosTheme
            }

            val fleet = remember { buildFleet(deps, appScope) }
            // #191: sessions use this device's Browser tabs while the app runs.
            LaunchedEffect(fleet) { dev.supermux.ui.browser.agent.BrowserAgents.start(fleet, "ios", apple = true) }
            val ui = remember {
                ShellUiState().apply {
                    sidebarCollapsed = shellSeed.sidebarCollapsed
                    setSidebarWidth(shellSeed.sidebarWidthDp.dp)
                    collapsedProjectPaths = collapsedPathsSeed
                }
            }
            // Extra windows on iPad (IosWindows.kt): the claim registry is the process's, and the
            // extra scenes draw from THIS shell state's workspace binds, so it is published for
            // them while it is composed. `windows` is set here, before the shell's first read.
            ui.windows = IosWindows.shellWindows
            DisposableEffect(ui) {
                IosWindows.mainUi = ui
                onDispose { if (IosWindows.mainUi === ui) IosWindows.mainUi = null }
            }
            var groupByProject by remember { mutableStateOf(readGroupByProject(defaults)) }
            val foreground by IosAppState.foreground.collectAsState()
            // Card #121: going to the background writes the offline cache now; iOS may end the app before the next sample.
            LaunchedEffect(foreground) {
                if (!foreground) {
                    fleet.writeSnapshots()
                    // #167: the share extension's targets come from that cache: publish them now it's written.
                    withContext(Dispatchers.Default) { runCatching { IosShareTargets.publish() } }
                }
            }

            // Read-aloud goes on with the app in the background (#118 car 3b), as the audio player does: the app has
            // `UIBackgroundModes: audio` and the voice the .playback session; the lock screen's ❚❚ or the dock's ✕
            // stops it.

            // A `supermux://pair` link that arrives while ALREADY paired adds a second host rather
            // than re-entering the gate. It goes to the shared Add host screen through
            // `Platform.pendingScans()`, which that screen already collects and claims — the same
            // door a QR scan comes through, rather than a second path doing the same thing. The
            // link is handed over BEFORE navigating only because `pendingPairLink` is state: the
            // screen picks it up whenever it composes. Consuming `openedUrl` keeps a
            // recomposition from re-reading it.
            LaunchedEffect(openedUrl) {
                val raw = openedUrl ?: return@LaunchedEffect
                IosAppState.consumeOpenedUrl()
                if (!isPairLink(raw)) return@LaunchedEffect
                IosAppState.setPendingPairLink(raw)
                ui.openAddHost()
            }

            // Registration is gated on being paired, so it belongs here and not at launch: this
            // fires on every cold start of an already-paired app AND on the first composition
            // after the gate above hands over. `PushManager` no-ops when it has no credentials
            // and is idempotent when it does.
            LaunchedEffect(Unit) { platform.push.registerIfPaired() }

            val workspaces by fleet.workspaces.collectAsState()
            val sessionHost by fleet.sessionHost.collectAsState()
            val compact = LocalWindowWidthClass.current == WindowWidthClass.Compact

            // Withdraw the delivered notifications for every chat that is now on screen — the
            // user is looking at it, so a banner about it is noise. Same rule, same shared
            // helpers, as `MainActivity`. Gated on [foreground] because iOS keeps the last
            // composition alive behind the app switcher.
            // #190: notifications seen on another device come off this one (and on launch / return, the stale).
            dev.supermux.ui.push.NotificationSyncEffect(platform.push, fleet.notificationsCleared, fleet.lastRead, foreground)
            LaunchedEffect(ui.selectedId, workspaces, compact, foreground) {
                val sid = ui.selectedId ?: return@LaunchedEffect
                if (!foreground) return@LaunchedEffect
                val ws = workspaceForSession(workspaces, sid)
                val visibleIds = ws?.let {
                    visibleWorkspaceChatIdsAt(compact, it, it.layout.toDomainOrNull())
                }.orEmpty()
                for (id in notificationCancelSessionIds(visibleIds, sid)) {
                    platform.push.cancelForSession(id)
                }
            }

            // A tapped notification carries the chat id (`sm_session_id`, stashed by the
            // notification service extension and read by `PushAppDelegate`). Resolve the owning
            // workspace and activate that chat view without PATCHing the layout; an old broker or
            // a session in no workspace falls back to the session-only screen. The extra is
            // consumed only once the workspace list has arrived, so a tap that launches the app
            // cold still lands after the fleet connects.
            var handledPushSessionId by remember { mutableStateOf<String?>(null) }
            val pendingPush by IosAppState.pendingPushSessionId.collectAsState()
            LaunchedEffect(ui.selectedId) { if (ui.selectedId == null) handledPushSessionId = null }
            LaunchedEffect(pendingPush, workspaces) {
                val decision =
                    pushTapHandleDecision(pendingPush, handledPushSessionId, workspaces.isNotEmpty())
                // Skip means "this tap is spent" — most often because the chat it names is the one
                // already open. The id must still be CLEARED, which Android does by removing the
                // Intent extra. Leaving it in the flow is not inert: `handledPushSessionId` is
                // reset whenever the selection goes back to null, so the next workspaces emission
                // would find a live pending id again and drag the user back into the chat they had
                // just left.
                if (decision == PushTapHandle.Skip) {
                    if (pendingPush != null) IosAppState.consumePendingPushSessionId()
                    return@LaunchedEffect
                }
                val sid = pendingPush!!
                val hostId = sessionHost[sid] ?: fleet.activeHost.value
                val owned = hostId?.let { fleet.workspaceForSession(it, sid) }
                val tap = resolvePushTap(sid, owned?.let { listOf(it) } ?: workspaces)
                ui.selectSession(sid)
                // Destructured into locals rather than smart-cast: `PushTapResolution` is `:ui`'s,
                // and Kotlin will not smart-cast a public property from another module.
                val tappedWorkspace = tap.workspaceId
                val tappedView = tap.activeViewId
                if (tappedWorkspace != null && tappedView != null) {
                    fleet.setActiveView(tappedWorkspace, tappedView)
                }
                if (decision == PushTapHandle.ApplyConsume) {
                    handledPushSessionId = sid
                    IosAppState.consumePendingPushSessionId()
                }
            }

            // #79: a notification about a place (a stranger's request no Agent has yet) opens that place, once.
            val pendingOpen by IosAppState.pendingPushOpen.collectAsState()
            LaunchedEffect(pendingOpen) {
                val open = pendingOpen ?: return@LaunchedEffect
                IosAppState.consumePendingPushOpen()
                dev.supermux.ui.push.pushOpenPlace(open)?.let { ui.openSettings(it.section, it.sub) }
            }

            // #117 (Ahmet's model): from INSIDE supermux an applet is a full screen of the app, left with the edge
            // swipe (Route.Applet). From OUTSIDE (a widget, Control Center, Spotlight, a supermux://applet link) it is
            // the app on an iPhone — full screen, nothing behind it, no swipe; leaving is the home gesture, and the
            // next launch shows supermux — and its own window on an iPad, as an applet on a Mac.
            LaunchedEffect(fleet) { IosWindows.fleet = fleet }
            val ownWindows = remember { bridge.supportsExtraWindows() }
            var outsideApplet by remember { mutableStateOf<Pair<String, String>?>(null) }
            val openApplet: (String, String) -> Unit = remember(ui) {
                { h, n ->
                    dev.supermux.ui.session.AppletSheets.closeAll()
                    if (ownWindows) bridge.openExtraWindow(dev.supermux.ui.applets.appletUri(h, n)) else outsideApplet = h to n
                }
            }
            // Gone once the app goes to the background, so a launch from the supermux icon shows supermux. Collected
            // from the flow itself: a backgrounded app doesn't recompose, so an effect keyed on `foreground` would only
            // see the change after the app is back in front (seen on the simulator: the applet stayed).
            LaunchedEffect(Unit) { IosAppState.foreground.collect { if (!it) outsideApplet = null } }
            val appletOpener = remember(ui) { dev.supermux.ui.session.AppletOpener { h, a -> ui.openApplet(h, a.name) } }
            val appletWindowOpener = remember {
                if (ownWindows) dev.supermux.ui.session.AppletOpener { h, a -> bridge.openExtraWindow(dev.supermux.ui.applets.appletUri(h, a.name)) } else null
            }
            // W1: a widget's supermux://applet/<host>/<name> link, or what a control / Spotlight left in the App Group.
            // Collected from the flows themselves, not keyed on recomposition: on an iPad the main window can be in the
            // background while an applet window is in front, and a backgrounded window doesn't recompose (seen on the
            // simulator: a link only brought back the window already open).
            LaunchedEffect(Unit) {
                IosAppState.openedUrl.collect { url ->
                    url?.let { dev.supermux.ui.applets.parseAppletUri(it) }?.let { (h, n) ->
                        IosAppState.consumeOpenedUrl()
                        openApplet(h, n)
                    }
                }
            }
            LaunchedEffect(Unit) {
                IosAppState.foreground.collect { now ->
                    if (now) IosAppletWidgetStore.takePendingOpen()?.let { (h, n) -> openApplet(h, n) }
                }
            }
            // #167: the share extension offers the chats the app knows (from the offline cache), and reaches their hosts with
            // the keys it keeps. Also published right after the cache is written on going to the background (above).
            LaunchedEffect(fleet) {
                fleet.sessions
                    .map { all -> all.map { listOf(it.id, it.name, it.role, it.isDefault, it.avatar) } }
                    .distinctUntilChanged()
                    // Past keepSnapshots' 20 s sample, so the cache it reads already holds these sessions.
                    .debounce(25_000)
                    .collect { withContext(Dispatchers.Default) { runCatching { IosShareTargets.publish() } } }
            }
            // ...and the widgets follow the host picker's applets whenever the app sees them change.
            LaunchedEffect(fleet) {
                kotlinx.coroutines.flow.combine(fleet.activeHost, fleet.activeApplets) { h, a -> h to a }.collect { (hostId, applets) ->
                    if (hostId != null && applets != null) {
                        runCatching {
                            // #165: the widgets' buttons call the host themselves, with this.
                            fleet.appForRecord(hostId)?.widgetCredentials()?.let { (url, token) -> dev.supermux.auth.WidgetCredentials.save(hostId, url, token) }
                            IosAppletWidgetStore.save(hostId, applets, icon = { fleet.appForRecord(hostId)?.appletIconBytes(it) }, reload = { bridge.reloadWidgets() })
                        }
                    }
                }
            }
            androidx.compose.runtime.CompositionLocalProvider(
                dev.supermux.ui.session.LocalAppletOpener provides appletOpener,
                dev.supermux.ui.session.LocalAppletWindowOpener provides appletWindowOpener,
                dev.supermux.ui.session.LocalAppletScreens provides dev.supermux.ui.session.NativeAppletScreens,
                // Add widget only where the widgets exist: iOS 18 (their control and App Intents) and a build that carries
                // the extension (a signed build without its App Store / Ad Hoc profile leaves it out).
                dev.supermux.ui.session.LocalAppletWidgets provides IosAppletWidgets.takeIf { iosHasAppletWidgets() },
            ) {
            androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize()) {
            SupermuxApp(
                fleet = fleet,
                ui = ui,
                appForeground = foreground,
                // A phone opens on the session list, never on the chat it was last in.
                persistSelection = false,
                // Without these two the footer's theme icon was a no-op with a fixed (DARK)
                // icon: `SupermuxApp` defaults `onToggleTheme` to `{}`, so nothing was wired.
                appearance = effectiveAppearance,
                onToggleTheme = {
                    // The opposite of what is painted (#97 spec §10.6).
                    val next = nextAppearance(appearance, AppearanceMode.SYSTEM, systemDark)
                    appScope.launch { uiPrefs.putAppearance(next) }
                },
                defaultDeviceName = UIDevice.currentDevice.name,
                groupByProject = groupByProject,
                onGroupByProjectChange = { value ->
                    groupByProject = value
                    defaults.setBool(value, forKey = GROUP_BY_PROJECT_KEY)
                },
                // A newly added host has its own relay: this device has to register with it too,
                // or that host's pushes never arrive. Android does the same here.
                onAddedHost = { platform.push.registerIfPaired() },
                // The settings hub renders its pushed detail through these two slots and ONLY
                // through them. H2's reading of them — an escape hatch for a screen the shared
                // shell has no version of — stopped being true at cluster E7, when every settings
                // page moved into `:ui` and the slot became the mapping from `SettingsSection` to
                // the shared screen. Leaving them out did not opt iOS out of a host-specific
                // feature; it left every one of the ten sections opening onto an empty page under
                // a bare title bar, which reads as a row that does not respond.
                //
                // `FleetSettingsSection` is the same function Android calls, which is the point:
                // the mapping is decided by `SettingsSection` and `FleetStore`, and both are
                // shared. `Caps` still filters the extras, so `AppUpdate` is unreachable here.
                settingsSection = { place, scope -> FleetSettingsSection(place, scope, fleet) },
                // No `chatFallback`: that slot IS the host-specific escape hatch, and iOS has no
                // screen to put in it. `UnavailableSessionPane` (H3.7) is what covers its absence.
            )
            // An applet opened from outside, on an iPhone: the app is the applet until it goes to the background.
            outsideApplet?.let { (h, n) ->
                androidx.compose.foundation.layout.Box(
                    androidx.compose.ui.Modifier
                        .fillMaxSize()
                        .background(androidx.compose.material3.MaterialTheme.colorScheme.background)
                        .windowInsetsPadding(androidx.compose.foundation.layout.WindowInsets.safeDrawing),
                ) {
                    dev.supermux.ui.applets.AppletPage(
                        fleet, h, n, androidx.compose.ui.Modifier.fillMaxSize(),
                        onOpenChat = { id -> outsideApplet = null; ui.selectSession(id) },
                    )
                }
            }
            }
            }
        }
    }
}

/**
 * Whether [raw] is a pairing link at all — read by [PairingCode], the parser the Add host screen
 * uses. Anything else — a `supermux://` URL that means something other than pairing, a link the
 * system handed us by mistake — is ignored rather than dropped into the Add host screen, where it
 * would render as "that isn't a valid supermux pairing link" for a link the user never pasted.
 */
private fun isPairLink(raw: String): Boolean = PairingCode.parse(raw) != null

/**
 * Whether this device is paired with anything.
 *
 * Both halves, because they can disagree legitimately: a device paired under the SwiftUI shell has
 * hosts in the fleet store, while a device pairing right now has only written the legacy
 * `(token, baseUrl)` that the gate itself produces.
 */
private fun isPaired(): Boolean {
    if (IosHostStores.store().list().isNotEmpty()) return true
    val legacy = SecureTokenStore()
    return !legacy.load().isNullOrBlank() && !legacy.loadBaseUrl().isNullOrBlank()
}

/**
 * The multi-host store, wired exactly as `AppViewModel` wires Android's.
 *
 * The snapshot collector at the end is spec §5: each host's last-known LIVE session list is
 * persisted so a host that is offline at launch renders its last known sessions instead of an empty
 * group. On Android the same cache is additionally read by the push service; here nothing else
 * reads it yet, but the shell's cold-start behaviour is the reason it exists on both.
 */
private fun buildFleet(deps: HostStoreDeps, scope: CoroutineScope): FleetStore {
    val snapshots = IosHostStores.snapshotStore()
    val fleet = FleetStore(
        store = IosHostStores.store(),
        scope = scope,
        deps = deps,
        snapshots = snapshots,
        appFactory = { url, token, onConn ->
            HostStore(
                url, token, scope, deps,
                onConnectionChange = onConn,
                walkthroughSeam = IosWalkthroughSeam,
                // Read-aloud's BROKER half: which engine this host is configured for, and the
                // `/speak` stream for the non-platform (codex) voice. `MessageTts` holds them as
                // process-wide function references, so this must be bound per host — the active
                // host's config is the one that decides. Identical to `AppViewModel`'s.
                bindTts = { resolve, speak, speakUrl ->
                    MessageTts.resolveEngine = resolve
                    MessageTts.speakRemoteStream = speak
                    MessageTts.speakRemoteUrl = speakUrl
                },
            )
        },
    )
    fleet.bindMessageTts()
    // Card #121: the chat list and recent chats, cached for an instant (and offline) next launch.
    scope.launch { fleet.keepSnapshots() }
    return fleet
}

/**
 * Group the session list by project?
 *
 * A per-DEVICE view preference, never synced and never part of the shared settings — the same
 * reasoning (and the same behaviour) as Android's `cmux-session-list` flag, which is likewise kept
 * out of the shared store. Defaults to true, matching every other host.
 */
private fun readGroupByProject(defaults: NSUserDefaults): Boolean =
    if (defaults.objectForKey(GROUP_BY_PROJECT_KEY) == null) true
    else defaults.boolForKey(GROUP_BY_PROJECT_KEY)

private const val GROUP_BY_PROJECT_KEY = "sessionList:groupByProject"

/** A second main window on an iPad: the first one already runs the app, so this one says so. */
@Composable
private fun AlreadyOpenElsewhere() {
    Box(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            localized(Str.host_app_ios_already_open),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
    }
}

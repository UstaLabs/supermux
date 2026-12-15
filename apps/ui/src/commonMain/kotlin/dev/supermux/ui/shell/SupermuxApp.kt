// THE root. One shell for every host and every width (cluster G8).
//
// The base is desktop's `shell/AppShell.kt`: a collapsible, drag-resizable sidebar of WORKSPACES,
// the open workspace's pane tree, a Navigation 3 back stack whose overlays keep Home composed
// underneath, and the keyboard shortcuts. Android's compact scaffold is the Compact branch of the
// same tree — its nine `composable<Route.X>` destinations are the `entry<>`s below, its phone tab
// strip is [PhoneWorkspacePanes], its list⇄chat keep-alive is the Compact form of the same
// [WorkspaceKeepAliveHost], and its `PhoneLayerBack` + per-layer `BackHandler`s are ONE
// single-owner handler with predictive back.
//
// Two of desktop's booleans became routes: the New-Session launcher is `Route.NewSession` and the
// Usage card is `Route.Usage` (`ui/nav/Route.kt`'s KDoc flagged the fold). Nothing changed for a
// desktop user: on a wide host those two entries paint NOTHING and Home's own detail pane / the
// sidebar footer draw them in place, which is exactly the detail-pane swap and the anchored
// popover they always were. Under Compact they are ordinary full-screen pushes — Android's.
//
// What stays per host: the window/tray/menu bar and the extra OS windows (desktop `Main.kt` +
// `WindowHosts`/`DetachedWorkspaceWindow`, reached here only through [ShellWindows] and
// `Platform.windows`), the local-broker supervisor and the host wizard (desktop, behind `caps`),
// splash + edge-to-edge + `InputModeDetector` + push (Android `MainActivity`), and the
// session-only chat for a session that belongs to no workspace ([chatFallback]).
package dev.supermux.ui.shell

import dev.supermux.webview.runtime.ProvideWebViewOverlays
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.backhandler.PredictiveBackHandler
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.ui.NavDisplay
import dev.supermux.fs.inferHomeDir
import dev.supermux.host.ViewingSurface
import dev.supermux.host.WorkspaceViewingSnapshot
import dev.supermux.host.viewingSurfaceVisible
import dev.supermux.host.visibleWorkspaceChatIds
import dev.supermux.host.workspaceForSession
import dev.supermux.net.AddViewBody
import dev.supermux.net.PatchWorkspaceBody
import dev.supermux.proto.SessionInfo
import dev.supermux.proto.ViewDto
import dev.supermux.proto.WorkspaceDto
import dev.supermux.proto.chatSessionId
import dev.supermux.session.asSettledSession
import dev.supermux.session.formatWorkdir
import dev.supermux.state.FleetStore
import dev.supermux.state.HostProject
import dev.supermux.state.HostStore
import dev.supermux.state.SidebarReorderKind
import dev.supermux.state.sidebarReorderKind
import dev.supermux.ui.adaptive.LocalWindowWidthClass
import dev.supermux.ui.adaptive.WindowWidthClass
import dev.supermux.ui.chat.rememberChatActions
import dev.supermux.ui.chat.rememberChatState
import dev.supermux.ui.display.DisplaysScreen
import dev.supermux.ui.display.rememberDisplayActions
import dev.supermux.ui.editor.WalkthroughState
import dev.supermux.ui.host.AddHostScreen
import dev.supermux.ui.host.HostScopePicker
import dev.supermux.ui.host.HostSwitcher
import dev.supermux.ui.keys.AppCommands
import dev.supermux.ui.keys.LocalKeyScope
import dev.supermux.ui.keys.LocalKeyScopeActive
import dev.supermux.ui.keys.RegisterCommand
import dev.supermux.ui.keys.ShortcutDispatcher
import dev.supermux.ui.keys.ShortcutRoot
import dev.supermux.ui.nav.Route
import dev.supermux.ui.nav.SettingsSection
import dev.supermux.ui.settings.IMPORT_SUB
import dev.supermux.ui.notify.NotificationController
import dev.supermux.ui.panes.PaneDragController
import dev.supermux.ui.panes.PaneStripChrome
import dev.supermux.ui.platform.LocalPlatform
import dev.supermux.ui.platform.NoopNotificationManager
import dev.supermux.ui.prefs.LocalUiPrefs
import dev.supermux.ui.retain.RetainedPage
import dev.supermux.ui.retain.rememberRetained
import dev.supermux.ui.session.ArchivedActions
import dev.supermux.ui.session.ArchivedScreen
import dev.supermux.ui.session.NewProjectDialog
import dev.supermux.ui.session.newProjectHosts
import dev.supermux.ui.session.ProjectImageCache
import dev.supermux.ui.session.ProjectSettingsActions
import dev.supermux.ui.session.ProjectSettingsSheet
import dev.supermux.ui.session.SessionLauncherScreen
import dev.supermux.ui.session.SessionListFooter
import dev.supermux.ui.session.SessionListMode
import dev.supermux.ui.session.SessionListScreen
import dev.supermux.ui.session.rememberArchivedActions
import dev.supermux.ui.session.rememberLauncherActions
import dev.supermux.ui.session.rememberSessionListActions
import dev.supermux.ui.session.withWorkspaceOps
import dev.supermux.ui.settings.SettingsHub
import dev.supermux.ui.whatsnew.LocalOpenWhatsNew
import dev.supermux.ui.i18n.localized
import dev.supermux.ui.whatsnew.WhatsNewAction
import dev.supermux.ui.whatsnew.WhatsNewPage
import dev.supermux.ui.whatsnew.WhatsNewSlot
import dev.supermux.ui.whatsnew.rememberWhatsNew
import dev.supermux.ui.whatsnew.releaseNotesUrl
import dev.supermux.ui.settings.SettingsPlace
import dev.supermux.ui.settings.SettingsSlotScope
import dev.supermux.ui.settings.kit.KitMachine
import dev.supermux.ui.settings.kit.SettingsMachines
import dev.supermux.ui.settings.kit.THIS_COMPUTER_ID
import dev.supermux.host.lastSeenAgo
import dev.supermux.ui.i18n.timeAgoText
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.theme.AppearanceMode
import dev.supermux.ui.update.AppUpdateCard
import dev.supermux.ui.update.announceUpdate
import dev.supermux.ui.update.keepUpdated
import dev.supermux.ui.usage.UsagePopover
import dev.supermux.ui.usage.UsageScreen
import dev.supermux.ui.usage.rememberUsageActions
import dev.supermux.ui.widgets.IosBackSwipe
import dev.supermux.ui.widgets.IosPushIn
import dev.supermux.ui.widgets.KeyboardFirstBack
import dev.supermux.ui.widgets.SwipeBackHandler
import dev.supermux.ui.widgets.iosStyleBackSwipe
import dev.supermux.ui.widgets.iosSwipeUnderLayer
import dev.supermux.ui.widgets.iosSwipedLayer
import dev.supermux.ui.widgets.keepAlivePanel
import dev.supermux.ui.widgets.rememberIosBackSwipe
import dev.supermux.ui.work.ActivityRailIcon
import dev.supermux.ui.work.LocalDownloads
import dev.supermux.ui.workspace.WorkspaceSession
import dev.supermux.ui.workspace.rememberWorkspaceSession
import dev.supermux.workspace.LayoutNode
import dev.supermux.workspace.ProjectRef
import dev.supermux.workspace.chatSessionIds
import dev.supermux.workspace.groupWorkspaces
import dev.supermux.ui.panes.TAB_STRIP_HEIGHT
import dev.supermux.workspace.collectActiveViewIds
import dev.supermux.workspace.firstGroupId
import dev.supermux.workspace.NewViewKind
import dev.supermux.workspace.toDomainOrNull
import dev.supermux.workspace.toDto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import dev.supermux.ui.i18n.localized
import dev.supermux.ui.i18n.localizedHost

/**
 * Which chats of one workspace are actually ON SCREEN (spec §11).
 *
 * Compact: only the active tab's chat, if that tab is a chat. Anything wider: every chat that is
 * the active view of some group. A chat in a background tab is not on screen.
 */
fun visibleWorkspaceChatIdsAt(
    compact: Boolean,
    layout: LayoutNode?,
    views: List<ViewDto>,
    activeViewId: String?,
): List<String> {
    val byId = views.associateBy { it.id }
    if (!compact) {
        val ids = layout?.let { collectActiveViewIds(it) } ?: views.map { it.id }
        return ids.mapNotNull { id -> byId[id]?.chatSessionId() }.distinct()
    }
    val selected = phoneTabModel(layout, activeViewId).selectedId
    return listOfNotNull(selected?.let { byId[it]?.chatSessionId() })
}

fun visibleWorkspaceChatIdsAt(compact: Boolean, workspace: WorkspaceDto, layout: LayoutNode?): List<String> =
    visibleWorkspaceChatIdsAt(compact, layout, workspace.views, workspace.activeViewId)

/**
 * True when the workspace layer is the surface the user is looking at.
 *
 * [Route.Usage] counts on a WIDE host only, where the Usage card is an anchored popover over the
 * workspace rather than a pushed screen.
 */
fun workspaceLayerVisible(
    currentRoute: Route,
    usageIsPopover: Boolean,
    selectedSessionAvailable: Boolean,
    activeWorkspaceAvailable: Boolean,
): Boolean =
    (currentRoute is Route.Home || (usageIsPopover && currentRoute is Route.Usage)) &&
        selectedSessionAvailable &&
        activeWorkspaceAvailable

/**
 * The paired app.
 *
 * @param fleet every paired host, merged. Both apps drive the shell through it; a per-session or
 *   per-workspace op routes to the owning host inside the store.
 * @param ui the shell's own state — desktop creates it in `Main.kt` so the native MenuBar acts on
 *   the same instance, Android holds it in `rememberSaveable(saver = ShellUiState.Saver)`.
 * @param appForeground whether the app is actually in front (desktop: window focus; Android: the
 *   lifecycle at least STARTED). Gates viewing presence and OS notifications.
 * @param stripChrome the pane strip's platform chrome (desktop's macOS title-bar drag regions).
 * @param sidebarTopPad the band the sidebar body keeps clear (macOS traffic lights).
 * @param sidebarChrome anything the host draws over the sidebar seam (the macOS collapse control).
 * @param chatFallback a chat for a session that belongs to NO workspace — an old broker, or a row
 *   opened from the settled fold. Android renders its own `ChatScreen` here; desktop has none and
 *   keeps the "select a workspace" pane it always showed.
 * @param persistSelection write the selected session id through [dev.supermux.ui.prefs.UiPrefs].
 *   Desktop restores it next launch; Android deliberately opens on the list.
 * @param sessionListMode desktop's sidebar lists WORKSPACES, Android's lists the fleet's sessions.
 *   The one genuine per-host choice left in the sidebar; everything else is width-branched.
 */
@OptIn(ExperimentalSharedTransitionApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun SupermuxApp(
    fleet: FleetStore,
    ui: ShellUiState,
    modifier: Modifier = Modifier,
    notify: NotificationController = remember { NotificationController(NoopNotificationManager) },
    appearance: AppearanceMode = AppearanceMode.DARK,
    onToggleTheme: () -> Unit = {},
    appForeground: Boolean = LocalWindowInfo.current.isWindowFocused,
    homeFallback: String = "",
    stripChrome: PaneStripChrome = PaneStripChrome.None,
    sidebarTopPad: Dp = 0.dp,
    sidebarChrome: @Composable BoxScope.(sidebarWidth: Dp, collapsed: Boolean) -> Unit = { _, _ -> },
    chatFallback: (@Composable (session: SessionInfo, visible: Boolean, onBack: () -> Unit) -> Unit)? = null,
    persistSelection: Boolean = false,
    /**
     * The dispose-path launcher-draft write. The default (`null`) leaves the screen's own
     * debounced write, which runs on this root's scope and therefore survives the launcher's
     * dispose. A host whose WINDOW can close out from under that scope (desktop) passes a write
     * that blocks until the draft is on disk.
     */
    onLauncherDraftFlush: ((dev.supermux.state.LauncherDraft) -> Unit)? = null,
    autoSelect: Boolean = false,
    autoSelectName: String? = null,
    defaultDeviceName: String? = null,
    sessionListMode: SessionListMode = SessionListMode.Workspaces,
    groupByProject: Boolean = true,
    onGroupByProjectChange: (Boolean) -> Unit = {},
    onAddedHost: () -> Unit = {},
    /** Whether a broker identity (`GET /host` hostId) is the broker this app runs itself. */
    isLocalHost: (hostId: String?) -> Boolean = { false },
    settingsSection: @Composable (SettingsPlace, SettingsSlotScope) -> Unit = { _, _ -> },
    /** The text of the key that focuses Settings' search ("⌘F" on a Mac); null where there is no keyboard shortcut. */
    settingsSearchShortcut: String? = null,
    /** This window's keyboard. A desktop host passes its own, to drive its menu bar through it. */
    shortcuts: ShortcutDispatcher = remember { ShortcutDispatcher() },
) {
    val compact = LocalWindowWidthClass.current == WindowWidthClass.Compact
    // #191: a tab a session uses stays live while no pane shows it; a phone says when it goes to the background.
    val keepsTabsLive = LocalPlatform.current.keepsBrowserTabsLive
    val agentUi = dev.supermux.ui.browser.BrowserAgentHooks.ui
    if (agentUi != null && !keepsTabsLive) LaunchedEffect(agentUi, appForeground) { agentUi.foreground(appForeground) }
    agentUi?.TabsHost(fleet, phone = !keepsTabsLive)
    // The anchored popover needs a pointer (UsagePopover draws nothing without one), so a wide
    // touch-only host — an unfolded foldable, a tablet — gets the full-pane Usage route instead.
    val usageIsPopover = !compact && dev.supermux.ui.adaptive.LocalPointerAvailable.current
    val openByWorkspace = sessionListMode == SessionListMode.Workspaces

    val sessions by fleet.sessions.collectAsState()
    // Card #54: how often the whole shell recomposes (every live frame for any session can).
    SideEffect {
        dev.supermux.util.PerfTrace.countRecompose("shell")
        // The first composition that has live sessions, applied (drawing comes after: ui.sessions.drawn).
        if (sessions.isNotEmpty()) dev.supermux.util.PerfTrace.firstMilestone("ui.shell.composed", "sessions" to sessions.size)
    }
    // First frame that draws real sessions — the end of the cold-start path ([PerfTrace]) —
    // and the frames after the next session-list changes (the cache, then the live snapshot).
    var sessionFrames by remember { mutableStateOf(0) }
    LaunchedEffect(sessions) {
        if (sessions.isEmpty() || sessionFrames >= 3) return@LaunchedEffect
        withFrameNanos { }
        sessionFrames++
        dev.supermux.util.PerfTrace.milestone("ui.sessions.drawn", "n" to sessionFrames, "sessions" to sessions.size)
    }
    val archivedSessions by fleet.archivedSessions.collectAsState()
    val workspaces by fleet.workspaces.collectAsState()
    val archivedWorkspaces by fleet.archivedWorkspaces.collectAsState()
    val archivedPending by fleet.archivedPending.collectAsState()
    val messages by fleet.messages.collectAsState()
    val agentState by fleet.agentState.collectAsState()
    val subagentsBySession by fleet.subagents.collectAsState()
    val runningAgents = remember(subagentsBySession) {
        subagentsBySession.mapValues { dev.supermux.ui.chat.runningSubagentCount(it.value) }.filterValues { it > 0 }
    }
    val lastRead by fleet.lastRead.collectAsState()
    // #143: sessions blocked on the user ("Needs you" on top of the sidebar), with the question each waits on.
    val openRequests by fleet.requests.collectAsState()
    val allowWord = localized(Str.chatcard_request_allow_title, "%s")
    val questionWord = localized(Str.chatcard_request_question)
    val waiting = remember(openRequests, allowWord, questionWord) {
        dev.supermux.ui.session.needsYouAsks(openRequests, allowTitle = { tool -> allowWord.replace("%s", tool) }, question = questionWord)
    }
    val hostViews by fleet.hostViews.collectAsState()
    val sessionHost by fleet.sessionHost.collectAsState()
    val activeHostId by fleet.activeHost.collectAsState()
    // The machines Settings shows as cards and its pages' scope lines pick from (#97).
    val localBrokerCap = LocalPlatform.current.caps.localBroker
    // "last seen 2h ago" moves on with the clock, nudged once a minute.
    val settingsClock = rememberRailClock()
    val runningWord = localized(Str.shell_machine_running)
    val offlineWord = localized(Str.shell_machine_offline)
    val notHostingWord = localized(Str.shell_machine_not_hosting)
    val thisComputerWord = localized(Str.shell_this_computer)
    val settingsMachines = remember(hostViews, activeHostId, localBrokerCap, settingsClock, runningWord, offlineWord, notHostingWord, thisComputerWord) {
        val now = settingsClock
        val paired = hostViews.map { h ->
            val seen = lastSeenAgo(now, h.lastSeenAt)?.let(::timeAgoText).orEmpty()
            KitMachine(
                id = h.recordId,
                name = h.displayLabel.localizedHost(),
                local = isLocalHost(h.hostId),
                online = h.online,
                status = when {
                    h.online -> runningWord
                    seen.isEmpty() -> offlineWord
                    else -> localized(Str.shell_machine_offline_seen, seen)
                },
                lastSeen = seen,
            )
        }
        // Desktop can always host: with no local host paired, a "This computer" card still opens Hosting (spec §11).
        val all = if (localBrokerCap && paired.none { it.local }) {
            listOf(KitMachine(THIS_COMPUTER_ID, thisComputerWord, local = true, online = false, status = notHostingWord)) + paired
        } else {
            paired
        }
        SettingsMachines(all, activeHostId, onPick = fleet::setActiveHost)
    }
    // Hosts whose broker refuses agent sessions until git is installed (`host_requirements`).
    val hostRequirements by fleet.hostRequirements.collectAsState()
    val lastBySession = remember(messages) { messages.mapValues { it.value.lastOrNull() } }

    // Shared across the sidebar and the layout host so a tab can drop onto a workspace row.
    val tabDragState = remember { PaneDragController() }

    // The active host's app (host-global ops: spawn / archived / usage / settings).
    val hostApp = fleet.appForRecord(activeHostId) ?: fleet.activeApp()
    val permissionCatalog by (hostApp?.permissionModes ?: flowOf(emptyMap())).collectAsState(emptyMap())
    val activeHostSessions = remember(sessions, sessionHost, hostViews, activeHostId) {
        if (hostViews.size >= 2 && activeHostId != null) {
            sessions.filter { sessionHost[it.id] == activeHostId }
        } else {
            sessions
        }
    }
    // The app owning a given session; falls back to the active host's (single-host / unknown id).
    val appFor: (String) -> HostStore? = { id -> fleet.appFor(id) ?: hostApp }
    // Archived Agents come from the store's archive list (refreshed whenever sessions change),
    // never fetched by the sidebar itself: its rows come and go as the list scrolls.
    val archivedAgents = remember(archivedSessions) {
        archivedSessions.filter { it.role == "personal_assistant" }.sortedByDescending { it.killed_at }
    }
    val agentAvatars = dev.supermux.ui.session.rememberAgentAvatars(
        sessions,
        apiFor = { id -> appFor(id)?.api },
        extra = remember(archivedAgents) { archivedAgents.mapNotNull { a -> a.avatar?.let { a.id to it } }.toMap() },
    )

    var hostFilter by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(fleet) { hostFilter = fleet.hostFilter.first() }
    val setHostFilter: (String?) -> Unit = { hostFilter = it; fleet.saveHostFilter(it) }

    // The archived list (the Agents ▸ Archived fold, the archive) is refreshed by each host's store
    // when it can change: a (re)connect, an archive (session_removed), a resume. It used to be
    // re-downloaded here on EVERY change to the live list — a model switch, a git status, a
    // rename — ~420 KB each time (card #54).

    val selectedSession = ui.selectedId?.let { selectedId ->
        sessions.firstOrNull { it.id == selectedId }
            ?: archivedSessions.firstOrNull { it.id == selectedId }?.asSettledSession()
    }
    val activeWorkspace = ui.selectedId?.let { workspaceForSession(workspaces, it) }
    val workspaceLayerVisible = workspaceLayerVisible(
        currentRoute = ui.currentRoute,
        usageIsPopover = usageIsPopover,
        selectedSessionAvailable = selectedSession != null,
        activeWorkspaceAvailable = activeWorkspace != null,
    )

    val onNewSession: () -> Unit = { ui.openLauncher() }

    // Cluster G1: detaching a pane into a real OS window is `Platform.windows`.
    val windowHostController = LocalPlatform.current.windows
    val onTearOutTab: (String) -> Unit = { viewId -> windowHostController?.tearOutTab(viewId) }
    val onMoveToNewWindow: () -> Unit = move@{
        val bind = ui.panesBind ?: return@move
        val viewId = collectActiveViewIds(bind.ws.layoutSync.tree).firstOrNull() ?: return@move
        onTearOutTab(viewId)
    }

    // Scope for fire-and-forget actions that must outlive an overlay's composition (the archived
    // Resume POST closes the overlay the instant it is tapped).
    val overlayScope = rememberCoroutineScope()
    val notices = LocalPlatform.current.notices

    val listActions = rememberSessionListActions(fleet)
    // The host pill's "Open ‹machine›": that machine's page in Settings, with it the one Settings is about (#97).
    val openHostPage: (String) -> Unit = { id ->
        fleet.setActiveHost(id)
        ui.openMachine()
    }

    // Persistent projects, host-qualified by recordId — the same id space [workspaceHostOf] and
    // sessionHost use, so a workspace's projectId only ever matches its own broker's catalog.
    val fleetProjects by fleet.projects.collectAsState()
    val projectRefs = remember(fleetProjects) { fleetProjects.map { ProjectRef(it.hostId, it.project) } }
    val workspaceHostIds by fleet.workspaceHost.collectAsState()
    val workspaceHostOf: (WorkspaceDto) -> String = remember(workspaceHostIds) {
        { w -> workspaceHostIds[w.id] ?: "" }
    }
    val loadProjectImage: suspend (ProjectRef) -> ByteArray? = remember(fleet) {
        { ref -> fleet.projectImageBytes(HostProject(ref.hostId, ref.project)) }
    }
    // ONE project image cache for the sidebar, Archived and the launcher's picker.
    val projectImageScope = rememberCoroutineScope()
    val projectImageCache = remember(fleet, projectImageScope) { ProjectImageCache(projectImageScope) }
    val uiPrefs = LocalUiPrefs.current
    // #128: no sessions at all → open on starting one, once, as soon as the sessions are known.
    val noSessions by fleet.noSessions.collectAsState()
    // #134: otherwise, with a pointer, the chat the app opens on is ready to type in.
    val launchPointer = dev.supermux.ui.adaptive.LocalPointerAvailable.current
    LaunchedEffect(noSessions) {
        noSessions?.let { none ->
            if (!ui.openLauncherOnFirstRun(loaded = true, hasSessions = !none)) ui.focusComposerOnLaunch(launchPointer)
        }
    }
    // What's new (#90): the sidebar card after an update, and its page.
    val appPlatform = LocalPlatform.current
    val whatsNew = rememberWhatsNew(
        uiPrefs.settings,
        appPlatform.updates.currentVersion,
        appPlatform.releasePlatform,
        existingInstall = { fleet.store.hadHostsAtStart },
    )
    val onCollapsedPathsChange: (Set<String>) -> Unit = { paths ->
        ui.collapsedProjectPaths = paths
        overlayScope.launch { uiPrefs.putCollapsedProjectPaths(paths) }
    }

    // Per-session composer drafts, hoisted to the ROOT so switching sessions — and leaving the
    // workspace entirely — preserves each draft. Kept by the fleet, not by this composition: an
    // Android rotation or fold recreates the whole composition, and a plain `remember` here lost
    // every half-typed message with it (card #89). In-memory only (broker-side sync is M4).
    val drafts = remember(fleet) { fleet.retainedUi.getOrPut("composer.drafts") { mutableStateMapOf<String, String>() } }
    // Writes that must land even if this composition is gone by the time they run.
    val retainedScope = fleet.retainedUi.scope

    // Headless-verification hook (no input injection on CI boxes); off by default.
    if (autoSelect) {
        LaunchedEffect(sessions, lastBySession) {
            if (ui.selectedId == null && sessions.isNotEmpty()) {
                ui.selectedId = autoSelectName?.let { n -> sessions.firstOrNull { it.name == n }?.id }
                    ?: sessions.maxByOrNull { lastBySession[it.id]?.ts ?: "" }?.id
                    ?: sessions.first().id
            }
        }
    }

    // Viewing presence: one frame per visible chat view (spec §11). ALSO clears each session's
    // notification cooldown the moment it becomes actively viewed, so the NEXT reply after the
    // user looks away notifies immediately rather than waiting out a stale dedup window.
    val viewingSnapshot = run {
        val surface = ViewingSurface(
            homeRoute = ui.currentRoute is Route.Home || (usageIsPopover && ui.currentRoute is Route.Usage),
            overlayOpen = false,
            workspaceResolved = activeWorkspace != null,
            appForeground = appForeground,
        )
        val visible = viewingSurfaceVisible(surface) && workspaceLayerVisible
        val snap = activeWorkspace?.let { ws ->
            WorkspaceViewingSnapshot(
                workspaceId = ws.id,
                visibleChatSessionIds = visibleWorkspaceChatIdsAt(compact, ws, ws.layout.toDomainOrNull()),
                appForeground = appForeground,
            )
        }
        val visibleIds = visibleWorkspaceChatIds(
            surfaceVisible = visible,
            selectedWorkspaceId = activeWorkspace?.id,
            snapshot = snap,
        )
        when {
            visible && snap != null -> snap.copy(visibleChatSessionIds = visibleIds)
            ui.currentRoute is Route.Home && appForeground ->
                WorkspaceViewingSnapshot("", emptyList(), true)
            else -> null
        }
    }
    LaunchedEffect(viewingSnapshot) {
        ui.selectedId?.let { sessionHost[it] }?.let { fleet.setActiveHost(it) }
        ui.selectedId?.let { fleet.ensureMessagesLoaded(it) }
        fleet.updateViewing(viewingSnapshot)
        for (sid in viewingSnapshot?.visibleChatSessionIds.orEmpty()) notify.onSessionFocused(sid)
    }

    // Card #54: every selection is a chat open, with its own trace from here to "fully shown".
    LaunchedEffect(ui.selectedId) {
        val sid = ui.selectedId ?: return@LaunchedEffect
        val trace = dev.supermux.util.PerfTrace.startChat(sid)
        dev.supermux.util.PerfTrace.event(
            "chat.open",
            "session" to sid,
            "name" to sessions.firstOrNull { it.id == sid }?.name,
            "loaded" to fleet.appFor(sid)?.chatLoaded(sid),
            "messages" to (messages[sid]?.size ?: 0),
            trace = trace,
        )
    }

    // Activate the opened session's chat view once per selection — never in response to a
    // WorkspaceChanged frame (that is the broker acknowledging a user tab switch). Cold start
    // retries while workspaces are still empty.
    var lastActivatedSelection by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(ui.selectedId) { if (ui.selectedId == null) lastActivatedSelection = null }
    LaunchedEffect(ui.selectedId, workspaces, sessionHost) {
        val sid = ui.selectedId ?: return@LaunchedEffect
        val ws = workspaceForSession(workspaces, sid)
        val chatView = ws?.views?.firstOrNull { v -> v.chatSessionId() == sid }
        when (chatActivationDecision(sid, lastActivatedSelection, ws, chatView)) {
            ChatActivationHandle.Skip -> Unit
            ChatActivationHandle.ApplyRetry -> Unit
            ChatActivationHandle.ApplyConsume -> {
                if (ws != null && chatView != null && ws.activeViewId != chatView.id) {
                    fleet.setActiveView(ws.id, chatView.id)
                }
                lastActivatedSelection = sid
            }
        }
    }

    // Observe live agent replies and decide whether to raise an OS notification. "Looked at" is
    // the chats on screen in a focused window — the same set sent to the broker as Viewing (#170),
    // not ui.selectedId, which a workspace tab switch never moves.
    val viewedChatsNow by rememberUpdatedState(
        if (appForeground) viewingSnapshot?.visibleChatSessionIds.orEmpty() else emptyList(),
    )
    LaunchedEffect(fleet) {
        fleet.agentReplies.collect { event ->
            val target = fleet.sessions.value.firstOrNull { it.id == event.session }
            notify.onAgentReply(
                entry = event.entry,
                session = event.session,
                sessionName = target?.name ?: event.session,
                viewedSessionIds = viewedChatsNow,
                // #163: the broker's own decision when it sends one; an older broker's mute otherwise.
                muted = event.alert?.let { !it } ?: (target?.mute ?: false),
            )
        }
    }

    // A download that finished with nobody waiting for it (#95, decision 2a) opens nothing: it waits in the activity
    // bar, and a small notice says so.
    LaunchedEffect(fleet) {
        fleet.downloads.unclaimedCompletions.collect { notices.show(localized(Str.shell_downloaded, it.name)) }
    }

    // Sessions changed: reconcile the selection against the live set (empty-guarded) and prune
    // stale drafts — a killed session must not keep its text alive for one that reuses the id.
    LaunchedEffect(sessions) {
        if (sessions.isEmpty()) return@LaunchedEffect
        val live = sessions.mapTo(mutableSetOf()) { it.id }
        ui.reconcileSessions(live)
        drafts.keys.filterNot { it in live }.forEach(drafts::remove)
    }

    // Debounced persistence of the screen-level shell state, through the SAME `SettingsKeys` both
    // hosts read (cluster G8 retired desktop's `ui-state.json` fields; the window bounds stay
    // there). Observed through snapshotFlow so a sidebar drag never recomposes the root per frame.
    LaunchedEffect(uiPrefs, persistSelection) {
        snapshotFlow { Triple(ui.sidebarCollapsed, ui.sidebarWidth.value, ui.selectedId) }
            .collectLatest { (collapsed, width, selected) ->
                delay(500)
                withContext(Dispatchers.Default) {
                    runCatching {
                        uiPrefs.putSidebarCollapsed(collapsed)
                        uiPrefs.putSidebarWidthDp(width)
                        if (persistSelection) uiPrefs.putSelectedSession(selected)
                    }
                }
            }
    }

    val home = remember(sessions, homeFallback) {
        inferHomeDir(sessions.firstOrNull()?.workdir) ?: homeFallback
    }

    // ── Persistent project settings (the header ⋮ → Settings) and "New project" (the list ⋮) ──
    // Kept by the fleet, not by this composition: an Android rotation recreated the shell with
    // both closed (#89). Read straight from the fleet: this is above where the shell provides it.
    val projectDialogs = remember(fleet) { fleet.retainedUi.getOrPut("shell.project-dialogs") { ProjectDialogs() } }
    /** (hostId, projectId) of the open settings sheet. */
    var projectSettingsTarget by projectDialogs::settingsTarget
    var newProjectOpen by projectDialogs::newProjectOpen
    val catalogHosts by fleet.projectCatalogHosts.collectAsState()
    /** Each host's own home folder: a host's folders shorten under ITS home (the single [home] is the fallback). */
    val homeDirs by fleet.homeDirs.collectAsState()
    /** Hosts "New project" may create on: those serving a catalog, narrowed by the host filter. */
    val newProjectHosts = remember(hostViews, catalogHosts, hostFilter) {
        newProjectHosts(hostViews, catalogHosts, hostFilter)
    }
    // No host views (a bare single-host mount): the active host alone decides.
    val newProjectAvailable = newProjectHosts.isNotEmpty() ||
        (hostViews.isEmpty() && activeHostId != null && activeHostId in catalogHosts)
    val projectSettingsActions = remember(fleet) {
        ProjectSettingsActions(
            rename = { h, p, n -> fleet.renameProject(h, p, n) },
            setImage = { h, p, bytes, mime -> fleet.setProjectImage(h, p, bytes, mime) },
            clearImage = { h, p -> fleet.clearProjectImage(h, p) },
            addLocation = { h, p, path -> fleet.addProjectLocation(h, p, path) },
            moveLocation = { h, loc, p -> fleet.moveProjectLocation(h, loc, p) },
            validatePath = { h, path -> fleet.validatePathOn(h, path) },
        )
    }
    // Drawn above where the shell provides the fleet's retained state, so given it here: what is
    // typed in either outlives the composition too (#89).
    CompositionLocalProvider(dev.supermux.ui.retain.LocalRetainedUiState provides fleet.retainedUi) {
        projectSettingsTarget?.let { (hostId, projectId) ->
            ProjectSettingsSheet(
                hostId = hostId,
                projectId = projectId,
                projects = projectRefs,
                home = home,
                actions = projectSettingsActions,
                onDismiss = { projectSettingsTarget = null },
                loadImage = { ref -> projectImageCache.get(ref, loadProjectImage) },
            )
        }
        if (newProjectOpen) {
            // The filtered host, else the only host; with several and no filter the dialog asks.
            val singleHost = newProjectHosts.singleOrNull()?.recordId ?: activeHostId.takeIf { hostViews.isEmpty() }
            NewProjectDialog(
                hosts = newProjectHosts,
                initialHost = singleHost,
                onCreate = { h, name -> fleet.createProject(h, name) },
                onCreated = { h, id ->
                    newProjectOpen = false
                    projectSettingsTarget = h to id
                },
                onDismiss = { newProjectOpen = false },
            )
        }
    }

    // ── The launcher pane, in TWO places: the New-Session destination and a workspace tab whose
    //    chat view has no session yet. Extracted so both render exactly the same thing.
    val launcherActions = rememberLauncherActions(fleet, onOpenSession = { ui.selectSession(it) }, isLocalHost = isLocalHost)
    // The launcher's writes run on the fleet's scope, not this composition's: its dispose flush is
    // queued while an Android recreation is cancelling this very scope, so it never landed (#89).
    val launcherDraftFlushDefault: (dev.supermux.state.LauncherDraft) -> Unit = { draft ->
        retainedScope.launch { uiPrefs.putLauncherDraft(draft) }
    }
    val launcherPane: @Composable (
        onBack: () -> Unit,
        onCreated: (String) -> Unit,
        /** The pending "+ → Chat" tab hosting the launcher (null outside a workspace tab). */
        tab: LauncherTab?,
    ) -> Unit = { onBack, onCreated, tab ->
        SessionLauncherScreen(
            sessions = activeHostSessions,
            home = home,
            onBack = onBack,
            lastBySession = lastBySession,
            actions = launcherActions,
            permissionCatalog = permissionCatalog,
            loadPrefs = { uiPrefs.launcherPrefs.first() },
            onPrefsChange = { retainedScope.launch { uiPrefs.putLauncherPrefs(it) } },
            // A workspace tab keeps ITS OWN draft (just the text, in the tab's state) — never the
            // New Session screen's global one, which would drag another project's workdir,
            // worktree and text into this tab. The broker drops it when it binds the tab.
            loadDraft = if (tab == null) {
                { uiPrefs.launcherDraft.first() }
            } else {
                { dev.supermux.state.LauncherDraft(text = tab.draftText) }
            },
            onDraftChange = if (tab == null) {
                { retainedScope.launch { uiPrefs.putLauncherDraft(it) } }
            } else {
                { tab.onDraftText(it.text) }
            },
            onClearDraft = if (tab == null) {
                { retainedScope.launch { uiPrefs.clearLauncherDraft() } }
            } else {
                {}
            },
            onDraftFlush = if (tab == null) {
                onLauncherDraftFlush ?: launcherDraftFlushDefault
            } else {
                { tab.onDraftText(it.text) }
            },
            // Throws the broker's OWN refusal (bad workdir / spawn 4xx), which the screen's
            // doSubmit try/catch turns into the inline launcher_error text. The BROKER delivers
            // the first message (text + pre-uploaded files) with the spawn, so nothing about it
            // depends on this pane staying composed. Answers the new session's id and does NOT
            // open it: the spawn can outlive this composition (#89), and [onOpenSession] below is
            // called by whichever launcher is on screen when it lands.
            onSubmit = { workdir, agent, model, level, text, staged, worktree, baseBranch, replaceDraftId, permissionMode, account, source ->
                if (tab == null) {
                    launcherActions.createSessionWithFirstMessage(
                        workdir, agent, model, level, text, staged, worktree, baseBranch, replaceDraftId, permissionMode, account, source,
                    )
                } else {
                    // A workspace tab's composer: JOIN that workspace and fill this very tab.
                    // Without workspaceId the broker mints a second workspace for the session.
                    fleet.createSessionWithFirstMessageOrThrow(
                        workdir, agent, model, level, text, staged, worktree, baseBranch, replaceDraftId,
                        workspaceId = tab.workspaceId,
                        viewId = tab.viewId,
                        permissionMode = permissionMode,
                        account = account,
                    )
                }
            },
            onOpenSession = onCreated,
            // #169: not in a workspace tab, whose chat belongs to that tab's folder.
            onImportSessions = if (tab == null) {
                { ui.navigate(Route.Settings(SettingsSection.Providers, sub = IMPORT_SUB)) }
            } else {
                null
            },
            retainKey = if (tab == null) "new-session" else "tab:${tab.viewId}",
            onSaveDraft = { workdir, agent, model, level, text, replaceDraftId ->
                launcherActions.createDraftSession(workdir, agent, model, level, text, replaceDraftId)
            },
            workspaceWorkdir = tab?.workdir,
            // The sidebar row's name for the same work tree: the repo, not the worktree's uuid dir.
            workspaceLabel = tab?.let { t ->
                val path = formatWorkdir(t.repoRoot ?: t.workdir, home)
                if (t.branch.isNullOrBlank()) path else "$path · ${t.branch}"
            },
            // A reopened task-list draft belongs to the New Session route, never to a tab. Its id
            // stays for the replace; its CONTENT is a one-shot seed (see `launcherDraftSeed`).
            initialDraftId = if (tab == null) ui.launcherDraftId else null,
            initialDraft = if (tab == null) ui.launcherDraftSeed?.let { dId -> sessions.find { it.id == dId } } else null,
            onInitialDraftApplied = { if (tab == null) ui.consumeLauncherSeeds() },
            // The sidebar's "+" on a project; a workspace tab never consults projects.
            initialProjectHost = if (tab == null) ui.launcherProject?.first else null,
            initialProjectId = if (tab == null) ui.launcherProject?.second else null,
            onInitialProjectApplied = { if (tab == null) ui.consumeLauncherSeeds() },
            initialPrNumber = if (tab == null) ui.launcherPr else null,
            hosts = hostViews,
            selectedHost = activeHostId,
            projectImageCache = projectImageCache,
            // The shell owns this pane's chrome on a wide host (the sidebar / the tab strip), so
            // the screen paints no bar there. Under Compact the launcher is its OWN destination
            // and paints the title + Back at every width — cluster E's chrome rule.
            topBarShown = !compact,
            standalone = compact,
        )
    }

    val noHostConnected = localized(Str.shell_no_host_connected)
    val onNewChatInWorkspace: (WorkspaceDto) -> Unit = { w ->
        overlayScope.launch {
            val recordId = fleet.activeHost.value
            if (recordId == null) {
                notices.show(noHostConnected)
            } else {
                runCatching { ui.selectSession(fleet.newChatInWorkspace(recordId, w.id, w.workdir)) }
                    .onFailure { notices.show(dev.supermux.state.spawnFailureMessage(it)) }
            }
        }
    }

    // ── ONE back handler for the whole app: Android's `PhoneLayerBack` plus the two per-layer
    //    handlers, folded together. Panes that own BACK themselves — the editor's search overlay
    //    and its tree drawer — register their own handler deeper in the tree, and Compose
    //    dispatches to the innermost enabled one first, so they still win. The soft keyboard
    //    comes before all of them, and the system does NOT see to that while these handlers are
    //    on: [KeyboardFirstBack], at the end of this function, closes it (widgets/KeyboardBack.kt).
    var backProgress by remember { mutableFloatStateOf(0f) }
    val canPopLayer = compact && ui.currentRoute is Route.Home && ui.selectedId != null
    BackHandler(enabled = ui.overlayOpen) { ui.goBack() }
    // iOS draws the swipe as UIKit's interactive pop instead (widgets/BackSwipe.kt).
    val iosSwipe = rememberIosBackSwipe()
    if (iosStyleBackSwipe) {
        SwipeBackHandler(enabled = canPopLayer, swipe = iosSwipe) { ui.selectedId = null }
    } else {
        PredictiveBackHandler(enabled = canPopLayer) { events ->
            try {
                events.collect { e -> backProgress = e.progress }
                ui.selectedId = null
            } catch (_: Throwable) {
                // Cancelled gesture: keep the selection, drop the scale.
            }
            backProgress = 0f
        }
    }
    // Every full-screen route sits directly on Home (`navigate` replaces, never stacks), so one
    // swipe serves them all: the route's layer slides off and Home is the page underneath.
    val routeSwipe = rememberIosBackSwipe()

    // Chat search's All chats: every connected host, and a picked hit opens its chat's tab.
    val chatSearch = remember(fleet, ui) {
        dev.supermux.ui.chat.ChatSearchHost(
            searchAll = { q -> fleet.searchMessages(q) },
            openSession = { sid -> ui.focusChatTab(sid) },
            hasSession = { sid -> fleet.sessions.value.any { it.id == sid } },
        )
    }
    // Staged attachment chips and their uploads, for a host that keeps none of its own (#89):
    // Android's is process-wide, but on iOS and desktop a width-class change rebuilt the composer
    // somewhere else in the tree and dropped every chip with its upload. The fleet keeps this one,
    // and the uploads run on the fleet's scope.
    val attachmentStore = dev.supermux.ui.chat.LocalComposerAttachmentStore.current
        ?: remember(fleet) {
            fleet.retainedUi.getOrPut("composer.attachments") {
                dev.supermux.ui.chat.ComposerAttachmentStore(scope = fleet.retainedUi.scope)
            }
        }
    // The fleet's audio (#118): the platform's own outputs where it has them (AVAudioPlayer on macOS and iOS), else
    // the library the clips play through. One set of outputs for the fleet, kept with it, so a recreated shell (an
    // Android rotation) finds the item still playing.
    val platformAudio = LocalPlatform.current.audioOutputs
    val audioOutputs = remember(fleet) {
        fleet.retainedUi.getOrPut<dev.supermux.work.AudioOutputs>("audio.outputs") {
            platformAudio ?: dev.supermux.ui.work.LibraryAudioOutputs(fleet.retainedUi.scope)
        }
            .also { if (!fleet.audio.hasOutputs) fleet.audio.useOutputs(it) }
    }
    // What plays, on the lock screen / the Mac's Now Playing, driven by its media keys: one follower for the fleet.
    val platformNowPlaying = LocalPlatform.current.systemNowPlaying
    remember(fleet) {
        platformNowPlaying?.let { system ->
            fleet.retainedUi.getOrPut("audio.nowPlaying") {
                dev.supermux.work.SystemMediaControls(fleet.audio, system).also { it.start(fleet.retainedUi.scope) }
            }
        }
    }
    // #149: whose folders open in Finder / Explorer here: a session whose host is this computer.
    val sessionHosts by fleet.sessionHost.collectAsState()
    val shellPlatform = LocalPlatform.current
    val folderOpener = remember(sessionHosts, isLocalHost, shellPlatform) {
        shellPlatform.fileManager?.let { manager ->
            dev.supermux.ui.platform.FolderOpener(manager, { sid -> isLocalHost(fleet.hostIdOfSession(sid)) }, shellPlatform::openFolder)
        }
    }
    // #163: every row's Notifications menu and bell-off mark read the person's settings through this; a host whose
    // broker has none gives null items, and those rows keep Mute.
    val allNotify by fleet.allNotificationPrefs.collectAsState()
    val activeNotify by fleet.activeNotificationPrefs.collectAsState()
    val notifyScope = rememberCoroutineScope()
    val notifyControls = remember(allNotify, activeNotify) {
        dev.supermux.ui.notify.NotifyControls(
            prefsForSession = { id -> fleet.notificationPrefsFor(id) },
            appletPrefs = activeNotify,
            set = { t, level ->
                notifyScope.launch {
                    val why = if (t.applet) fleet.setAppletNotifyLevel(t.id, level) else fleet.setSessionNotifyLevel(t.id, level)
                    if (why != null) notices.show(localized(Str.notify_save_failed, why))
                }
            },
            openSettings = { ui.openSettings(dev.supermux.ui.nav.SettingsSection.Notifications) },
            version = allNotify,
        )
    }
    // #183 Channels, the Agent side: rooms live on the machine that runs the Agent, so each chat finds its own.
    val channelsSource = remember(fleet) {
        dev.supermux.ui.channels.LiveChannelsAgentSource<dev.supermux.state.HostStore>(hostOf = { sid -> fleet.appFor(sid) }, apiOf = { it.api }, framesOf = { it.client.frames })
    }
    val channelsUi = remember(chatSearch) {
        dev.supermux.ui.channels.ChannelsUi(
            // Settings ▸ Channels (#182), where accounts and rooms are connected.
            openSettings = {
                ui.openSettings(dev.supermux.ui.nav.SettingsSection.entries.firstOrNull { it.name == "Channels" })
            },
            // A request with no Agent yet: Settings ▸ Channels with its Agent picker up.
            openRequest = { id ->
                ui.openSettings(dev.supermux.ui.nav.SettingsSection.entries.firstOrNull { it.name == "Channels" }, sub = "request:$id")
            },
            revealInChat = { sid, entry -> chatSearch.reveal(sid, entry) },
        )
    }
    CompositionLocalProvider(
        dev.supermux.ui.channels.LocalChannelsAgentSource provides channelsSource,
        dev.supermux.ui.channels.LocalChannelsUi provides channelsUi,
        dev.supermux.ui.notify.LocalNotifyControls provides notifyControls,
        dev.supermux.ui.platform.LocalFolderOpener provides folderOpener,
        dev.supermux.ui.chat.LocalChatSearch provides chatSearch,
        dev.supermux.ui.retain.LocalRetainedUiState provides fleet.retainedUi,
        dev.supermux.ui.chat.LocalComposerAttachmentStore provides attachmentStore,
        // The fleet's downloads (#95): one a screen starts outlives it, as its retained state does.
        LocalDownloads provides fleet.downloads,
        dev.supermux.ui.work.LocalAudioPlayer provides fleet.audio,
        // Card #121: the offline / reconnecting strip above the chat list and the composer.
        LocalConnectionStatus provides rememberConnectionStatus(hostViews, fleet::retryNow),
    ) {
    // This window's one overlay registry (webview-compose): a menu, the find bar or a popup anywhere in the shell is an
    // overlay of every page under it, so on macOS, where a press goes to what is natively under the pointer, the page
    // doesn't take its clicks (#122: the Browser tab's ⋯ menu did nothing on Ahmet's Mac).
    ProvideWebViewOverlays {
    Surface(modifier = modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        // The web's player element, unseen, at the root: what plays outlives every screen change.
        dev.supermux.ui.work.AudioSurfaceHost(fleet.audio, audioOutputs)
        ShortcutRoot(shortcuts, Modifier.fillMaxSize()) {
            // The window's commands. Those that change the layout are off while a page is up (Settings, Archived,
            // New session…): it is modal, so a key must not change the layout behind it. New session and Settings
            // open a page of their own, so they work over another page.
            RegisterCommand(AppCommands.NewSession, enabled = !ui.launcherOpen) { onNewSession(); true }
            RegisterCommand(AppCommands.MoveToNewWindow, enabled = !ui.overlayOpen) { onMoveToNewWindow(); true }
            RegisterCommand(AppCommands.ToggleSidebar, enabled = !ui.overlayOpen) {
                ui.sidebarCollapsed = !ui.sidebarCollapsed
                true
            }
            RegisterCommand(AppCommands.OpenSettings, enabled = !ui.settingsOpen) { ui.openSettings(); true }
            // ⌘/ (Ctrl+/): Settings › Keyboard shortcuts. The editor's "comment line" and a terminal's own Ctrl+/ win
            // where they have the focus (the registry's scopes, #96).
            RegisterCommand(AppCommands.ShowShortcuts, enabled = ui.settingsSection != SettingsSection.KeyboardShortcuts || !ui.settingsOpen) {
                ui.openSettings(SettingsSection.KeyboardShortcuts)
                true
            }
            // One update check per launch, here rather than in the sidebar's card: on a phone the
            // sidebar comes and goes with every chat, and each return would be another poll.
            val appUpdater = LocalPlatform.current.updates
            LaunchedEffect(appUpdater) { appUpdater.keepUpdated() }
            // After the app's own update (#113): say so once, when the sessions are back.
            val notices = LocalPlatform.current.notices
            LaunchedEffect(appUpdater) { appUpdater.announceUpdate(notices, fleet.sessions.map { it.isNotEmpty() }) }
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize()) {

                    val usageActions = rememberUsageActions(fleet)
                    // A card whose login was refused signs in again on that provider's page, which
                    // holds both its own login and the added ones (#97).
                    val usageSignIn: (String, String?) -> Unit = { agent, _ ->
                        ui.openSettings(SettingsSection.Providers, sub = agent)
                    }
                    // Body shared by the wide footer-anchored popover and the Compact destination.
                    val usagePopoverBody: @Composable () -> Unit = {
                        Column(Modifier.fillMaxWidth()) {
                            HostScopePicker(hostViews, activeHostId, onSelect = { fleet.setActiveHost(it) })
                            UsageScreen(
                                actions = usageActions,
                                onBack = { ui.closeUsage() },
                                // The popover owns this surface's chrome (the ✕ + the picker
                                // above), so the screen must not paint a top bar even when the
                                // window is narrowed into the Compact width class.
                                topBarShown = true,
                                onSignIn = usageSignIn,
                            )
                        }
                    }

                    // Settings dirty-section close (SettingsHub); Esc / NavDisplay onBack honour it.
                    var settingsTryClose by remember { mutableStateOf<(() -> Unit)?>(null) }
                    val fullPaneOverlay = remember { FullPaneOverlaySceneStrategy<Route>() }

                    // #117: the host picker's host's applets (null: none, or this platform can't open them).
                    val appletsHostName = hostViews.firstOrNull { it.recordId == activeHostId }?.displayLabel.orEmpty()
                    val appletsActions = dev.supermux.ui.session.rememberAppletsActions(
                        fleet, activeHostId, appletsHostName,
                        showAll = remember(ui) { { ui.openApplets() } },
                        info = remember(ui) { { a, tab -> ui.openAppletInfo(a.name, tab) } },
                    )
                    // A warm, empty engine where the platform opens applets, so opening one skips the engine's start. Through
                    // the native-only screens, so the web app (which shows no applets) doesn't carry the code.
                    appletsActions?.screens?.WarmEngine()
                    // An unpaired host's site data goes from the app's web views, wherever the platform has them.
                    dev.supermux.ui.session.LocalAppletScreens.current?.ForgetUnpairedSites(fleet)

                    // The sidebar, drawn by Home on a wide host and by the Compact list layer.
                    val sidebarList: @Composable (standalone: Boolean, listState: LazyListState?) -> Unit =
                        { standalone, listState ->
                            SessionListScreen(
                                agentAvatars = agentAvatars,
                                archivedAgents = archivedAgents,
                                agentsActions = dev.supermux.ui.session.rememberAgentsActions(fleet),
                                applets = appletsActions,
                                mode = sessionListMode,
                                openWorkspaceByWorkspaceId = openByWorkspace,
                                workspaces = workspaces,
                                home = home,
                                // No open row on a phone: the list only shows with nothing open,
                                // except under an iOS back swipe, where a highlighted row would
                                // lose its highlight the moment the swipe lands.
                                activeId = if (standalone) {
                                    null
                                } else if (openByWorkspace) {
                                    workspaces.firstOrNull { w -> w.chatSessionIds().contains(ui.selectedId) }?.id
                                } else {
                                    ui.selectedId
                                },
                                onOpen = { id ->
                                    if (openByWorkspace) {
                                        workspaces.firstOrNull { it.id == id }
                                            ?.chatSessionIds()?.firstOrNull()
                                            ?.let { ui.selectSession(it) }
                                    } else {
                                        ui.selectSession(id)
                                    }
                                },
                                sessions = sessions,
                                lastBySession = lastBySession,
                                lastRead = lastRead,
                                agentState = agentState,
                                waiting = waiting,
                                runningAgents = runningAgents,
                                onOpenSession = { _, sid -> ui.focusChatTab(sid) },
                                actions = remember(listActions, workspaces) {
                                    listActions.withWorkspaceOps(
                                        archiveWorkspace = { wid ->
                                            if (workspaces.firstOrNull { it.id == wid }
                                                    ?.chatSessionIds()?.contains(ui.selectedId) == true
                                            ) {
                                                ui.selectedId = null
                                            }
                                            listActions.archiveWorkspace(wid)
                                        },
                                        restoreWorkspace = { wid ->
                                            listActions.restoreWorkspace(wid)
                                            ui.selectedArchivedWorkspaceId = null
                                        },
                                    )
                                },
                                onKilled = { id -> if (ui.selectedId == id) ui.selectedId = null },
                                onNewSession = onNewSession,
                                onNewChatInWorkspace = onNewChatInWorkspace,
                                archived = archivedSessions,
                                archivedWorkspaces = archivedWorkspaces,
                                archivedPending = archivedPending,
                                archivedActiveId = ui.selectedArchivedWorkspaceId,
                                onSelectArchived = { ui.selectArchivedWorkspace(it) },
                                onOpenDraft = { id -> ui.openLauncher(draftId = id) },
                                onReorder = { ids ->
                                    if (sidebarReorderKind(workspaces) == SidebarReorderKind.SESSIONS) {
                                        listActions.reorderSessions(ids)
                                    } else {
                                        listActions.reorderWorkspaces(ids)
                                    }
                                },
                                onNavigate = { dest -> ui.navigateByName(dest) },
                                hosts = hostViews,
                                sessionHost = sessionHost,
                                hostFilter = hostFilter,
                                onAddHost = { ui.openAddHost() },
                                projects = projectRefs,
                                workspaceHost = workspaceHostOf,
                                homeDirs = homeDirs,
                                loadProjectImage = loadProjectImage,
                                projectImageCache = projectImageCache,
                                onReorderProjects = { hostId, ids ->
                                    overlayScope.launch { fleet.reorderProjects(hostId, ids) }
                                },
                                // Target the project's OWN host (the launcher's host pill follows),
                                // then open the launcher preselecting it.
                                onProjectSettings = { ref -> projectSettingsTarget = ref.hostId to ref.project.id },
                                // Only when a relevant host's broker serves a project catalog (an
                                // old broker would 404 the create).
                                onNewProject = if (newProjectAvailable) {
                                    { newProjectOpen = true }
                                } else null,
                                onNewWorkspaceInProject = { ref ->
                                    fleet.setActiveHost(ref.hostId)
                                    ui.openLauncherInProject(ref.hostId, ref.project.id)
                                },
                                initialCollapsedPaths = ui.collapsedProjectPaths,
                                onCollapsedPathsChange = onCollapsedPathsChange,
                                initialGroupByProject = groupByProject,
                                onGroupByProjectChange = onGroupByProjectChange,
                                // Inside the shell's own frame the list is a PANE: no top bar, no
                                // FAB, even when the window narrows past 600dp. As the Compact
                                // home layer it IS the whole surface and paints both.
                                standalone = standalone,
                                topBarShown = !standalone,
                                banner = gitBannerFor(hostRequirements, hostViews) { recordId ->
                                    fleet.installGit(recordId)?.ok == true
                                },
                                footer = run {
                                    {
                                        SessionListFooter(
                                            appearance = appearance,
                                            onToggleTheme = onToggleTheme,
                                            onUsage = { ui.openUsage() },
                                            onDevices = { ui.openMachine() },
                                            onSettings = { ui.openSettings() },
                                            usageOpen = ui.usageOpen,
                                            onUsageDismiss = { ui.closeUsage() },
                                            usageContent = usagePopoverBody,
                                            hostSwitcher = {
                                                HostSwitcher(
                                                    hosts = hostViews,
                                                    sessions = sessions,
                                                    sessionHost = sessionHost,
                                                    selected = hostFilter,
                                                    // A picked host is also where host-global ops
                                                    // (spawn / usage / settings) land next.
                                                    onSelect = { id ->
                                                        setHostFilter(id)
                                                        id?.let { fleet.setActiveHost(it) }
                                                    },
                                                    onAddHost = { ui.openAddHost() },
                                                    onRenameHost = listActions.renameHost,
                                                    onForgetHost = listActions.forgetHost,
                                                    onOpenHost = openHostPage,
                                                )
                                            },
                                            // The update card sits on the footer rail, not across the
                                            // top of the app; it draws nothing until a newer release
                                            // is found. The downloads' list (#95) stands on both.
                                            card = {
                                                Column {
                                                    WhatsNewSlot(whatsNew, onOpen = { ui.openWhatsNew(it) })
                                                    AppUpdateCard(onOpenPage = { ui.openAppUpdate() })
                                                }
                                            },
                                        )
                                    }
                                },
                                tabDragState = tabDragState,
                                listState = listState ?: rememberSessionListState(),
                                modifier = Modifier.fillMaxSize(),
                            )
                        }

                    // The collapsed sidebar (#57): the list's own groups, drawn as a rail.
                    val sidebarRail: @Composable () -> Unit = {
                        val railNow = rememberRailClock()
                        val railWorkspaces = if (hostViews.size > 1 && hostFilter != null) {
                            workspaces.filter { workspaceHostOf(it) == hostFilter }
                        } else workspaces
                        val railGroups = remember(railWorkspaces, home, projectRefs, workspaceHostOf, archivedWorkspaces, sessions, homeDirs) {
                            val roles = sessions.associate { it.id to it.role }
                            groupWorkspaces(railWorkspaces, home, projectRefs, workspaceHostOf, archivedWorkspaces, homeOf = { homeDirs[it] }) { w ->
                                val sid = w.primarySessionId ?: w.chatSessionIds().firstOrNull()
                                sid != null && roles[sid] == "personal_assistant"
                            }
                        }
                        val railModel = remember(railGroups, sessions, agentState, lastBySession, lastRead, ui.selectedId, railNow) {
                            sidebarRailModel(railGroups, sessions.associateBy { it.id }, agentState, lastBySession, lastRead, ui.selectedId, railNow)
                        }
                        SidebarRail(
                            model = railModel,
                            avatars = agentAvatars,
                            onNewSession = onNewSession,
                            onOpenSession = { sid -> ui.selectSession(sid) },
                            onShowSidebar = { ui.sidebarCollapsed = false },
                            // Downloads (#95): the bottom bar's ring, on the rail's own tone above its sheet.
                            // And the player (#118), above them, while something plays.
                            aboveFooter = {
                                dev.supermux.ui.work.AudioRailIcon()
                                ActivityRailIcon()
                            },
                            footer = {
                                HostSwitcher(
                                    hosts = hostViews,
                                    sessions = sessions,
                                    sessionHost = sessionHost,
                                    selected = hostFilter,
                                    onSelect = { id ->
                                        setHostFilter(id)
                                        id?.let { fleet.setActiveHost(it) }
                                    },
                                    onAddHost = { ui.openAddHost() },
                                    onRenameHost = listActions.renameHost,
                                    onForgetHost = listActions.forgetHost,
                                    onOpenHost = openHostPage,
                                    compact = true,
                                )
                                RailSettingsButton(
                                    appearance = appearance,
                                    onToggleTheme = onToggleTheme,
                                    onUsage = { ui.openUsage() },
                                    onDevices = { ui.openMachine() },
                                    onSettings = { ui.openSettings() },
                                    usageOpen = ui.usageOpen,
                                    onUsageDismiss = { ui.closeUsage() },
                                    usageContent = usagePopoverBody,
                                )
                            },
                        )
                    }

                    val routeOnBack: () -> Unit = {
                        when (ui.currentRoute) {
                            is Route.Settings -> settingsTryClose?.invoke() ?: run { ui.goBack() }
                            else -> ui.goBack()
                        }
                    }
                    val currentRouteOnBack by rememberUpdatedState(routeOnBack)
                    val routeBack = remember(routeSwipe) { RouteBack(routeSwipe) { currentRouteOnBack() } }
                    CompositionLocalProvider(LocalRouteBack provides routeBack, LocalOpenWhatsNew provides { ui.openWhatsNew(it) }) {
                    NavDisplay(
                        backStack = ui.backStack,
                        modifier = Modifier.fillMaxSize(),
                        onBack = routeOnBack,
                        sceneStrategies = listOf(fullPaneOverlay),
                        entryProvider = entryProvider {
                            entry<Route.Home> {
                                Box(Modifier.fillMaxSize().iosSwipeUnderLayer(routeSwipe)) {
                                ShellHome(
                                    fleet = fleet,
                                    ui = ui,
                                    compact = compact,
                                    sessions = sessions,
                                    archivedSessions = archivedSessions,
                                    workspaces = workspaces,
                                    archivedWorkspaces = archivedWorkspaces,
                                    agentState = agentState,
                                    lastBySession = lastBySession,
                                    lastRead = lastRead,
                                    selectedSession = selectedSession,
                                    activeWorkspace = activeWorkspace,
                                    workspaceLayerVisible = workspaceLayerVisible,
                                    appFor = appFor,
                                    hostApp = hostApp,
                                    drafts = drafts,
                                    overlayScope = overlayScope,
                                    tabDragState = tabDragState,
                                    stripChrome = stripChrome,
                                    sidebarTopPad = sidebarTopPad,
                                    sidebarChrome = sidebarChrome,
                                    sidebarList = sidebarList,
                                    sidebarRail = sidebarRail,
                                    launcherPane = launcherPane,
                                    onNewSession = onNewSession,
                                    onTearOutTab = onTearOutTab,
                                    chatFallback = chatFallback,
                                    backProgress = backProgress,
                                    iosSwipe = iosSwipe,
                                )
                                }
                            }

                            // The launcher and the Usage card are ROUTES on both hosts (G8's
                            // fold), but on a wide host Home already draws them in place — the
                            // detail-pane swap and the footer-anchored popover. So the entry is
                            // deliberately EMPTY there: Home stays composed underneath and paints
                            // exactly what desktop always painted.
                            entry<Route.NewSession>(
                                metadata = FullPaneOverlaySceneStrategy.fullPaneOverlay(opaque = compact),
                            ) {
                                if (compact) {
                                    launcherPane({ ui.goBack() }, { ui.selectSession(it) }, null)
                                }
                            }
                            entry<Route.Usage>(
                                metadata = FullPaneOverlaySceneStrategy.fullPaneOverlay(opaque = !usageIsPopover),
                            ) {
                                if (!usageIsPopover) {
                                    HostScopedPage(hostViews, activeHostId, fleet::setActiveHost) {
                                        key(activeHostId) {
                                            UsageScreen(
                                                actions = usageActions,
                                                onBack = { ui.goBack() },
                                                standalone = true,
                                                onSignIn = usageSignIn,
                                            )
                                        }
                                    }
                                }
                            }

                            entry<Route.WhatsNew>(
                                metadata = FullPaneOverlaySceneStrategy.fullPaneOverlay(),
                            ) { route ->
                                EscapeBox("whats_new_overlay", onEscape = { ui.goBack() }) {
                                    val cardPrompt = localized(Str.whatsnew_card_prompt)
                                    // A "Try it" is offered only where it can work: a Browser tab needs a workspace on show
                                    // (and an app whose links open in its own tabs), a card prompt an open chat.
                                    val actions = WhatsNewAction.entries.filterTo(mutableSetOf()) { a ->
                                        when (a) {
                                            WhatsNewAction.Browser -> activeWorkspace != null && appPlatform.caps.linksInBrowserTabs
                                            WhatsNewAction.CardPrompt -> ui.selectedId != null
                                            else -> true
                                        }
                                    }
                                    WhatsNewPage(
                                        version = route.version,
                                        platform = appPlatform.releasePlatform,
                                        actions = actions,
                                        onAction = { action ->
                                            when (action) {
                                                WhatsNewAction.Done -> ui.goBack()
                                                WhatsNewAction.Notes -> appPlatform.openUrl(releaseNotesUrl(route.version))
                                                WhatsNewAction.Settings -> ui.openSettings()
                                                WhatsNewAction.ResumeSetting -> ui.openSettings(SettingsSection.Providers, anchor = "limit-resume")
                                                WhatsNewAction.Browser -> ui.requestBrowserTab()
                                                WhatsNewAction.CardPrompt -> ui.askAgentForCard(cardPrompt)
                                                WhatsNewAction.ChannelSettings -> ui.openSettings(SettingsSection.Channels)
                                            }
                                        },
                                        onBack = { ui.goBack() },
                                    )
                                }
                            }

                            entry<Route.AddHost>(
                                metadata = FullPaneOverlaySceneStrategy.fullPaneOverlay(),
                            ) {
                                EscapeBox("add_host_overlay", onEscape = { ui.goBack() }) {
                                    // One opening of the screen: a claim in flight and its outcome
                                    // are kept for it through a rotation, and the next one starts
                                    // clean (#89).
                                    RetainedPage {
                                        AddHostScreen(
                                            onBack = { ui.goBack() },
                                            defaultDeviceName = defaultDeviceName ?: localized(Str.shell_this_device),
                                            onClaim = { payload, name -> fleet.addHost(payload, name) },
                                            onClaimLegacy = { pair -> fleet.addLegacyHost(pair) },
                                            onClaimByUrl = { url, name, allow -> fleet.addHostByUrl(url, name, allow) },
                                            onAdded = { onAddedHost(); ui.goBack() },
                                            needsInsecureOptIn = fleet::urlNeedsInsecureOptIn,
                                            pendingScans = LocalPlatform.current.pendingScans(),
                                        )
                                    }
                                }
                            }

                            // A `Route.Settings` is the only route that mutates a field of
                            // itself in place: `ShellUiState.settingsSection` rewrites the stack
                            // slot with `Route.Settings(section)` on every rail click. The route
                            // IS NavDisplay's default content key, so without a stable one the
                            // whole hub is disposed and recomposed per click — scroll and
                            // selection lost on a wide host, and the outgoing hub's
                            // `DisposableEffect` free to run AFTER the incoming one registers,
                            // leaving `settingsTryClose` on the unguarded `onBack` so Escape skips
                            // the dirty-discard prompt. One key for the destination, not for its
                            // contents.
                            //
                            // The parameter is spelled `clazzContentKey` on the reified overload,
                            // which is why H4 recorded navigation3 1.1.1 as not exposing one.
                            entry<Route.Settings>(
                                clazzContentKey = { "settings" },
                                metadata = FullPaneOverlaySceneStrategy.fullPaneOverlay(),
                            ) { route ->
                                EscapeBox(
                                    tag = if (route.section == SettingsSection.Coding) "lsp_settings_overlay" else "settings_overlay",
                                    onEscape = { settingsTryClose?.invoke() ?: run { ui.goBack() } },
                                ) {
                                    // No hub-wide host picker and no `key(activeHostId)` (#97): every machine is a card in the
                                    // hub, a page about one machine names it in its scope line, and a pick reloads only the
                                    // page (the hub keys its slot by the machine). Never `route.section` as a key either —
                                    // that would remount the hub on every page change, the mistake `clazzContentKey`
                                    // above exists to prevent (E1 review).
                                    SettingsHub(
                                        section = route.section,
                                        sub = route.sub,
                                        anchor = route.anchor,
                                        onSectionChange = { ui.settingsSection = it },
                                        onPlaceChange = { s, sub -> ui.moveSettings(s, sub) },
                                        onBack = { ui.goBack() },
                                        onRegisterCloseHandler = { settingsTryClose = it },
                                        machines = settingsMachines,
                                        searchShortcut = settingsSearchShortcut,
                                        onOpenUsage = { ui.openUsage() },
                                        content = settingsSection,
                                    )
                                }
                            }

                            entry<Route.Archived>(
                                metadata = FullPaneOverlaySceneStrategy.fullPaneOverlay(),
                            ) {
                                EscapeBox("archived_overlay", onEscape = { ui.goBack() }) {
                                    HostScopedPage(hostViews, activeHostId, fleet::setActiveHost) {
                                        key(activeHostId) {
                                            val archivedActions = rememberArchivedActions(fleet)
                                            ArchivedScreen(
                                                // Resuming CLOSES the overlay: the session is
                                                // coming back on a WS frame and the user's next
                                                // move is in the shell, not in the archive.
                                                actions = remember(archivedActions) {
                                                    ArchivedActions(
                                                        archivedWorkspaces = archivedActions.archivedWorkspaces,
                                                        liveWorkspaces = archivedActions.liveWorkspaces,
                                                        loadArchivedSessions = archivedActions.loadArchivedSessions,
                                                        loadLogs = archivedActions.loadLogs,
                                                        resume = { id ->
                                                            overlayScope.launch { archivedActions.resume(id) }
                                                            ui.goBack()
                                                        },
                                                        restoreWorkspace = archivedActions.restoreWorkspace,
                                                    )
                                                },
                                                home = home,
                                                onBack = { ui.goBack() },
                                                forceOpenId = ui.forceArchivedOpenFor,
                                                onForceOpenConsumed = { ui.forceArchivedOpenFor = null },
                                                projects = projectRefs,
                                                workspaceHost = workspaceHostOf,
                                                homeDirs = homeDirs,
                                                loadProjectImage = loadProjectImage,
                                                projectImageCache = projectImageCache,
                                                // Archived-only projects are hidden from the live
                                                // sidebar: their settings live on these headers.
                                                onProjectSettings = { ref -> projectSettingsTarget = ref.hostId to ref.project.id },
                                                // Every full-pane route paints its own title +
                                                // Back at every width (G5's `standalone` rule for
                                                // the old update page, now applied to all of them):
                                                // Escape is not an affordance on a phone, and a
                                                // wide window with no visible way out was the G4
                                                // review's blocker.
                                                standalone = true,
                                            )
                                        }
                                    }
                                }
                            }

                            entry<Route.Applets>(
                                metadata = FullPaneOverlaySceneStrategy.fullPaneOverlay(),
                            ) {
                                EscapeBox("applets_overlay", onEscape = { ui.goBack() }) {
                                    HostScopedPage(hostViews, activeHostId, fleet::setActiveHost) {
                                        key(activeHostId) {
                                            val actions = appletsActions
                                            if (actions != null) {
                                                actions.screens.All(actions, phone = compact, onBack = { ui.goBack() })
                                            } else {
                                                // The host can't have applets (or isn't connected yet): back to where he was.
                                                LaunchedEffect(Unit) { ui.goBack() }
                                            }
                                        }
                                    }
                                }
                            }

                            entry<Route.Applet>(
                                metadata = FullPaneOverlaySceneStrategy.fullPaneOverlay(),
                            ) { route ->
                                EscapeBox("applet_overlay", onEscape = { ui.goBack() }) {
                                    val screens = dev.supermux.ui.session.LocalAppletScreens.current
                                    if (screens != null) {
                                        screens.Page(
                                            fleet, route.hostId, route.name,
                                            onBack = { ui.goBack() },
                                            openChat = { id -> ui.goBack(); ui.selectSession(id) },
                                        )
                                    } else {
                                        LaunchedEffect(Unit) { ui.goBack() }
                                    }
                                }
                            }

                            entry<Route.AppletInfo>(
                                metadata = FullPaneOverlaySceneStrategy.fullPaneOverlay(),
                            ) { route ->
                                EscapeBox("applet_info_overlay", onEscape = { ui.goBack() }) {
                                    HostScopedPage(hostViews, activeHostId, fleet::setActiveHost) {
                                        key(activeHostId) {
                                            val actions = appletsActions
                                            if (actions != null) {
                                                actions.screens.Info(
                                                    fleet, actions, route.name, phone = compact, initialTab = route.tab,
                                                    onBack = { ui.goBack() },
                                                    openChat = { id -> ui.goBack(); ui.selectSession(id) },
                                                )
                                            } else {
                                                LaunchedEffect(Unit) { ui.goBack() }
                                            }
                                        }
                                    }
                                }
                            }

                            entry<Route.Displays>(
                                metadata = FullPaneOverlaySceneStrategy.fullPaneOverlay(),
                            ) {
                                EscapeBox("displays_overlay", onEscape = { ui.goBack() }) {
                                    HostScopedPage(hostViews, activeHostId, fleet::setActiveHost) {
                                        key(activeHostId) {
                                            // A page opening, so the viewer it has open survives a
                                            // rotation and the next visit starts with none (#89).
                                            RetainedPage {
                                                DisplaysScreen(
                                                    actions = rememberDisplayActions(fleet),
                                                    onBack = { ui.goBack() },
                                                    standalone = true,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        },
                    )
                    }

                    // ── Usage fallback when the sidebar is collapsed (no footer icon to anchor) ──
                    if (ui.usageOpen && usageIsPopover && ui.sidebarCollapsed) {
                        Box(Modifier.fillMaxSize().zIndex(20f)) {
                            Box(Modifier.align(Alignment.BottomStart).size(1.dp)) {
                                UsagePopover(
                                    expanded = true,
                                    onDismissRequest = { ui.closeUsage() },
                                    content = usagePopoverBody,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
    }
    }
    // Last, so that it is added after every handler above even when the keyboard is already up
    // on the first frame; when it comes up later this is the newest handler anyway.
    KeyboardFirstBack()
}

/** A full-pane overlay that closes on Escape, the way every sibling overlay does. */
@Composable
private fun EscapeBox(tag: String, onEscape: () -> Unit, content: @Composable () -> Unit) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    Box(
        Modifier
            .fillMaxSize()
            .testTag(tag)
            .focusRequester(focus)
            .focusable()
            .onPreviewKeyEvent { e ->
                if (e.type == KeyEventType.KeyDown && e.key == Key.Escape) {
                    onEscape()
                    true
                } else {
                    false
                }
            },
    ) { content() }
}

/** A destination scoped to one host: its picker above, the page below. */
@Composable
private fun HostScopedPage(
    hosts: List<dev.supermux.host.HostView>,
    selectedHostId: String?,
    onSelectHost: (String) -> Unit,
    content: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        HostScopePicker(hosts, selectedHostId, onSelectHost)
        Box(Modifier.weight(1f)) { content() }
    }
}

/**
 * `Route.Home` — the sidebar + the open workspace on a wide host, the list⇄chat keep-alive stack
 * under Compact.
 */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
private fun ShellHome(
    fleet: FleetStore,
    ui: ShellUiState,
    compact: Boolean,
    sessions: List<SessionInfo>,
    archivedSessions: List<dev.supermux.net.ArchivedDto>,
    workspaces: List<WorkspaceDto>,
    archivedWorkspaces: List<WorkspaceDto>,
    agentState: Map<String, dev.supermux.proto.AgentStatus>,
    lastBySession: Map<String, dev.supermux.proto.LogEntry?>,
    lastRead: Map<String, String>,
    selectedSession: SessionInfo?,
    activeWorkspace: WorkspaceDto?,
    workspaceLayerVisible: Boolean,
    appFor: (String) -> HostStore?,
    hostApp: HostStore?,
    drafts: androidx.compose.runtime.snapshots.SnapshotStateMap<String, String>,
    overlayScope: kotlinx.coroutines.CoroutineScope,
    tabDragState: PaneDragController,
    stripChrome: PaneStripChrome,
    sidebarTopPad: Dp,
    sidebarChrome: @Composable BoxScope.(sidebarWidth: Dp, collapsed: Boolean) -> Unit,
    sidebarList: @Composable (standalone: Boolean, listState: LazyListState?) -> Unit,
    sidebarRail: @Composable () -> Unit,
    launcherPane: @Composable (
        onBack: () -> Unit,
        onCreated: (String) -> Unit,
        /** The pending "+ → Chat" tab hosting the launcher (null outside a workspace tab). */
        tab: LauncherTab?,
    ) -> Unit,
    onNewSession: () -> Unit,
    onTearOutTab: (String) -> Unit,
    chatFallback: (@Composable (session: SessionInfo, visible: Boolean, onBack: () -> Unit) -> Unit)?,
    backProgress: Float,
    iosSwipe: IosBackSwipe,
) {
    val cs = MaterialTheme.colorScheme
    val sessionNames = remember(sessions) { sessions.associate { it.id to it.name } }
    // Chats with news — the same rule as a sidebar row's dot, minus "is this the open row" (each
    // tab decides that from its own selection).
    val unreadSessions = remember(sessions, agentState, lastBySession, lastRead) {
        sessions.filter { s ->
            dev.supermux.session.sessionListShowsUnread(
                active = false,
                working = agentState[s.id]?.busy == true,
                lastMessageTs = lastBySession[s.id]?.ts,
                lastReadAt = lastRead[s.id],
            )
        }.mapTo(HashSet()) { it.id }
    }
    val liveWorkspaceIds = remember(workspaces) { workspaces.mapTo(linkedSetOf()) { it.id } }

    // The workspace layer — identical at every width except for the body each panel draws.
    val workspaceLayer: @Composable (showActive: Boolean) -> Unit = { showActive ->
        WorkspaceKeepAliveHost(
            activeWorkspaceId = activeWorkspace?.id,
            liveWorkspaceIds = liveWorkspaceIds,
            showActive = showActive,
            extraRetainIds = ui.windows.extraWorkspaceIds(),
        ) { workspaceId, isActive ->
            val current = workspaces.first { it.id == workspaceId }
            val workspaceSession = if (isActive) {
                selectedSession
            } else {
                current.primarySessionId?.let { sid -> sessions.firstOrNull { it.id == sid } }
                    ?: current.chatSessionIds().firstNotNullOfOrNull { sid ->
                        sessions.firstOrNull { it.id == sid }
                    }
            }
            val wsApp = appFor(current.primarySessionId ?: workspaceSession?.id ?: "")
            if (wsApp != null) {
                WorkspacePanel(
                    current = current,
                    workspaceSession = workspaceSession,
                    isActive = isActive,
                    compact = compact,
                    wsApp = wsApp,
                    appFor = { id -> appFor(id) ?: wsApp },
                    ui = ui,
                    drafts = drafts,
                    overlayScope = overlayScope,
                    launcherPane = launcherPane,
                    tabDragState = tabDragState,
                    stripChrome = stripChrome,
                    sessionNames = sessionNames,
                    unreadSessions = unreadSessions,
                    onTearOutTab = onTearOutTab,
                )
            }
        }
    }

    if (!compact) {
        Box(Modifier.fillMaxSize()) {
            // A tablet-class Android window is edge-to-edge under the status bar and the
            // navigation bar; the whole two-pane frame steps inside them here and CONSUMES them,
            // so a pane that pads for a bar on its own (the phone-layer screens do) does not pad
            // twice. Desktop insets are zero: this is the row it always was.
            // Hoisted out of the Row: the divider overlay below must sit on the edge the
            // sidebar is ACTUALLY drawn at, and must switch the spring off while it drags.
            // (It used to read the target width while the sidebar sprang after it, so the
            // edge and its divider drifted apart during every drag.)
            var resizing by remember { mutableStateOf(false) }
            var dragStartWidth by remember { mutableStateOf(0.dp) }
            val targetWidth = if (ui.sidebarCollapsed) RAIL_WIDTH else ui.sidebarWidth
            val springWidth by animateDpAsState(
                targetValue = targetWidth,
                animationSpec = if (resizing) snap() else spring(stiffness = Spring.StiffnessMediumLow),
                label = "sidebarWidth", // i18n-ok: animation label
            )
            // While dragging, draw the target directly: even a snap() runs in the animation's
            // coroutine and lands a frame after the drag, which reads as the sidebar trailing
            // the cursor. The spring is only for collapse/expand.
            val animatedWidth = if (resizing) targetWidth else springWidth
            Row(
                Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.systemBars)
                    .consumeWindowInsets(WindowInsets.systemBars),
            ) {
                // ── Sidebar: collapsed rail, or the full list ──
                val collapsed = ui.sidebarCollapsed
                // Collapsed under a title band (macOS, the custom Linux/Windows chrome), the band
                // above the rail belongs to what is beside it: one row of window controls, sidebar
                // toggle and tabs, in the tab strip's colour and at its height — or the launcher's,
                // which paints the sidebar's tone up to the top. The rail starts below the band.
                val railUnderBand = collapsed && sidebarTopPad > 0.dp
                // The tab strip has no tone of its own now: it is the frame's, which the rail shares.
                val bandColor = cs.surfaceContainerHigh
                // No title band (iPad, Android, the web, a system-framed desktop): the sidebar gets
                // a band of its own and the toggle sits in it in BOTH states, the same spot the
                // desktop's title-band toggle never leaves (#57).
                val ownBand = sidebarTopPad <= 0.dp
                Box(
                    Modifier
                        .width(animatedWidth)
                        .fillMaxHeight()
                        .background(if (railUnderBand) bandColor else cs.surfaceContainerHigh)
                        .clipToBounds(),
                ) {
                    Box(
                        Modifier.fillMaxSize().then(
                            when {
                                railUnderBand -> Modifier.padding(top = TAB_STRIP_HEIGHT)
                                sidebarTopPad > 0.dp -> Modifier.padding(top = sidebarTopPad)
                                else -> Modifier.padding(top = SIDEBAR_BAND)
                            },
                        ),
                    ) {
                        if (collapsed) {
                            sidebarRail()
                        } else {
                            // requiredWidth keeps the list at its full width while the narrower
                            // animating parent clips it during the reveal.
                            Box(Modifier.requiredWidth(ui.sidebarWidth).fillMaxHeight()) {
                                sidebarList(false, null)
                            }
                        }
                    }
                    if (ownBand) {
                        SidebarBandToggle(
                            collapsed = collapsed,
                            onToggle = { ui.sidebarCollapsed = !collapsed },
                            modifier = Modifier.align(Alignment.TopStart),
                        )
                    }
                }

                // ── Detail: the launcher (a side panel — the sidebar stays mounted), the
                //    workspace, or an empty prompt ──
                Box(Modifier.weight(1f)) {
                    workspaceLayer(workspaceLayerVisible)
                    ShellDetailForeground(
                        ui = ui,
                        archivedWorkspaces = archivedWorkspaces,
                        selectedSession = selectedSession,
                        activeWorkspace = activeWorkspace,
                        launcherPane = launcherPane,
                        chatFallback = chatFallback,
                    )
                }
            }

            // Resize OVERLAY on the sidebar seam (not a Row child — zero layout width). The collapsed
            // rail has no seam line: the panes' sheets beside it are the edge.
            if (!ui.sidebarCollapsed) {
                SidebarDivider(
                    // Start width + total travel, clamped by setSidebarWidth: an overshoot
                    // past min/max is not lost, so the edge waits for the cursor to return.
                    onDrag = { travel -> ui.setSidebarWidth(dragStartWidth + travel) },
                    onStartDrag = {
                        dragStartWidth = ui.sidebarWidth
                        resizing = true
                    },
                    onEndDrag = { resizing = false },
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        // Read in the placement phase, from the width the sidebar is drawn at.
                        .offset { IntOffset((animatedWidth - SidebarDividerCenterOffset).roundToPx(), 0) }
                        .zIndex(20f),
                )
            }
            sidebarChrome(ui.sidebarWidth, ui.sidebarCollapsed)
        }
        return
    }

    // ── Compact: one full-bleed layer per surface. The workspace / chat layers stay composed
    //    (a WebView, a PTY and a transcript are expensive to rebuild) and the session list
    //    slides over them.
    val listState = rememberSessionListState()
    val visitedSessions = rememberVisitedSessions(ui.selectedId, remember(sessions) { sessions.map { it.id }.toSet() })
    val workspaceBySession = remember(workspaces) {
        workspaces.flatMap { ws -> ws.views.mapNotNull { v -> v.chatSessionId()?.let { it to ws } } }.toMap()
    }
    SharedTransitionLayout {
        Box(Modifier.fillMaxSize()) {
            // iOS: opening a chat pushes it in from the right over the list (the list parallaxes
            // away underneath); switching chats inside an open one is not a push.
            IosPushIn(iosSwipe, key = if (ui.selectedId != null) Unit else null, animateInitial = false)
            // iOS: the list is already underneath while the chat is swiped off it (or pushed on).
            if (iosSwipe.revealing && ui.selectedId != null) {
                Box(Modifier.fillMaxSize().iosSwipeUnderLayer(iosSwipe)) {
                    sidebarList(true, listState)
                }
            }
            Box(
                if (iosStyleBackSwipe) {
                    // Opaque, or the list underneath shows through a panel with no background.
                    Modifier.fillMaxSize().iosSwipedLayer(iosSwipe).background(cs.background)
                } else {
                    Modifier.graphicsLayer {
                        val scale = 1f - backProgress * 0.05f
                        scaleX = scale
                        scaleY = scale
                        alpha = 1f - backProgress * 0.3f
                    }
                },
            ) {
                workspaceLayer(true)
                if (chatFallback != null) {
                    visitedSessions.forEach { sessionId ->
                        if (workspaceBySession[sessionId] != null) return@forEach
                        val session = sessions.firstOrNull { it.id == sessionId }
                            ?: archivedSessions.firstOrNull { it.id == sessionId }?.asSettledSession()
                            ?: return@forEach
                        val visible = sessionId == ui.selectedId && activeWorkspace == null
                        key(sessionId) {
                            Box(Modifier.keepAlivePanel(visible)) {
                                // Hidden, a chat registers no commands (its find would take ⌘F from the one shown).
                                CompositionLocalProvider(LocalKeyScopeActive provides (LocalKeyScopeActive.current && visible)) {
                                    chatFallback(session, visible) { ui.selectedId = null }
                                }
                            }
                        }
                    }
                }
                // A session is selected that resolves to NOTHING — no live row, no archived row,
                // no workspace. Outside the `chatFallback` guard on purpose: a host without a
                // session-only chat (iOS) reaches this for ANY workspace-less id, and every host
                // reaches it for an id whose session has gone.
                //
                // It is reachable, and it used to be a trap. Tapping a notification for a chat
                // that has since been killed — or any notification while its host is offline, so
                // the session list is empty — selects the id (`pushTapHandleDecision` returns
                // ApplyRetry on empty workspaces DELIBERATELY, so a cold start can open the chat
                // before the list arrives). The screen then drew nothing at all: no header, no
                // back affordance. On iOS that is unrecoverable, because the interactive
                // edge-swipe back is inert while the navigation stack is one deep, and the app has
                // to be force-quit. So the shell draws its own way out.
                if (ui.selectedId != null && selectedSession == null && activeWorkspace == null) {
                    UnavailableSessionPane { ui.selectedId = null }
                }
            }

            AnimatedContent(
                targetState = ui.selectedId == null,
                transitionSpec = {
                    // A finished iOS swipe already moved the list into place, and an iOS open is
                    // the chat's own push-in over the list underneath.
                    if (iosSwipe.landed || (iosStyleBackSwipe && !targetState)) {
                        EnterTransition.None togetherWith ExitTransition.None
                    } else {
                        val showList = targetState
                        val enter = slideInHorizontally(
                            animationSpec = spring(
                                dampingRatio = Spring.DampingRatioNoBouncy,
                                stiffness = Spring.StiffnessMediumLow,
                            ),
                            initialOffsetX = { if (showList) -it / 3 else it },
                        ) + fadeIn(spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow))
                        val exit = slideOutHorizontally(
                            animationSpec = spring(
                                dampingRatio = Spring.DampingRatioNoBouncy,
                                stiffness = Spring.StiffnessMediumLow,
                            ),
                            targetOffsetX = { if (showList) it else -it / 3 },
                        ) + fadeOut(spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow))
                        enter togetherWith exit
                    }
                },
                label = "sessionListOverlay", // i18n-ok: animation label
                modifier = Modifier.fillMaxSize().zIndex(2f),
            ) { showList ->
                // Both states fill the screen. An empty state measured 0×0, so every open and close
                // animated the container between that and full size: on a back the list grew out
                // of the top-left corner, and on an open the leaving list drifted down the screen.
                if (showList) sidebarList(true, listState) else Box(Modifier.fillMaxSize())
            }
        }
    }
}

/** The foreground surfaces of a wide detail pane, above the (still composed) workspace layer. */
@Composable
private fun ShellDetailForeground(
    ui: ShellUiState,
    archivedWorkspaces: List<WorkspaceDto>,
    selectedSession: SessionInfo?,
    activeWorkspace: WorkspaceDto?,
    launcherPane: @Composable (
        onBack: () -> Unit,
        onCreated: (String) -> Unit,
        /** The pending "+ → Chat" tab hosting the launcher (null outside a workspace tab). */
        tab: LauncherTab?,
    ) -> Unit,
    chatFallback: (@Composable (session: SessionInfo, visible: Boolean, onBack: () -> Unit) -> Unit)?,
) {
    val cs = MaterialTheme.colorScheme
    when {
        // The launcher first: it opens over whatever is selected, an archived workspace as much as
        // a live one, and closing it goes back there. Below the archived notice it never showed.
        ui.launcherOpen -> {
            Box(
                Modifier
                    .fillMaxSize()
                    .zIndex(2f)
                    // A sheet in the frame, like the panes': it starts where theirs do, below the
                    // strip row, and sits in the same 6 dp gutter.
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(start = 6.dp, end = 6.dp, top = TAB_STRIP_HEIGHT, bottom = 6.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .testTag("launcher_overlay")
                    .onPreviewKeyEvent { e ->
                        if (e.type == KeyEventType.KeyDown && e.key == Key.Escape) {
                            ui.closeLauncher()
                            true
                        } else {
                            false
                        }
                    },
            ) {
                launcherPane({ ui.closeLauncher() }, { ui.selectSession(it) }, null)
            }
        }
        ui.selectedArchivedWorkspaceId != null -> {
            val archived = archivedWorkspaces.firstOrNull { it.id == ui.selectedArchivedWorkspaceId }
            Box(
                Modifier
                    .fillMaxSize()
                    .zIndex(2f)
                    .background(cs.surfaceContainerLow)
                    .testTag("archived_workspace_detail"),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (archived != null) {
                        localized(Str.shell_workspace_archived_named, archived.name)
                    } else {
                        localized(Str.shell_workspace_archived)
                    },
                    color = cs.onSurfaceVariant,
                )
            }
        }
        selectedSession == null -> {
            Box(
                Modifier.fillMaxSize().zIndex(2f).background(cs.surfaceContainerLow),
                contentAlignment = Alignment.Center,
            ) { Text(localized(Str.shell_select_session), color = cs.onSurfaceVariant) }
        }
        activeWorkspace == null -> {
            // The session belongs to no workspace (an old broker, or a settled row). A host with a
            // session-only chat draws it; desktop keeps the prompt it always showed.
            if (chatFallback != null) {
                Box(Modifier.fillMaxSize().zIndex(2f)) {
                    chatFallback(selectedSession, true) { ui.selectedId = null }
                }
            } else {
                Box(
                    Modifier
                        .fillMaxSize()
                        .zIndex(2f)
                        .background(cs.surfaceContainerLow)
                        .testTag("workspace_welcome"),
                    contentAlignment = Alignment.Center,
                ) { Text(localized(Str.shell_select_workspace), color = cs.onSurfaceVariant) }
            }
        }
        else -> Unit
    }
}

/** One retained workspace: its session, its effects, and the pane body for this width. */
@Composable
private fun WorkspacePanel(
    current: WorkspaceDto,
    workspaceSession: SessionInfo?,
    isActive: Boolean,
    compact: Boolean,
    wsApp: HostStore,
    appFor: (String) -> HostStore,
    ui: ShellUiState,
    drafts: androidx.compose.runtime.snapshots.SnapshotStateMap<String, String>,
    overlayScope: kotlinx.coroutines.CoroutineScope,
    launcherPane: @Composable (
        onBack: () -> Unit,
        onCreated: (String) -> Unit,
        /** The pending "+ → Chat" tab hosting the launcher (null outside a workspace tab). */
        tab: LauncherTab?,
    ) -> Unit,
    tabDragState: PaneDragController,
    stripChrome: PaneStripChrome,
    sessionNames: Map<String, String>,
    unreadSessions: Set<String>,
    onTearOutTab: (String) -> Unit,
) {
    // Set by PaneHost onCloseView; never ends work by itself. Kept with the workspace, which the
    // phone layout shares, so the question outlives a rotation or a width change (#89).
    val panesKept = rememberWorkspacePanesKept(current.id)
    val ws = rememberHostWorkspaceSession(
        current = current,
        wsApp = wsApp,
        overlayScope = overlayScope,
        // The phone never PATCHes a layout — its tabs follow broker membership (D2/D3). Unless
        // another window shows part of this workspace (the phone layout in split screen
        // beside its own extra window): the tree is then what divides the views between the
        // windows, and a tear-out's split that is never written is undone by the next frame.
        writesLayout = !compact || current.id in ui.windows.extraWorkspaceIds(),
        // A phone has no groups to place a pane into: make the new file the active tab.
        activateOpenedFile = compact,
    )
    val layoutSync = ws.layoutSync
    val localLayout = layoutSync.tree

    val panesBind = ui.panesBindFor(current.id) ?: WorkspacePanesBind(
        current, workspaceSession, ws, wsApp, appFor, drafts, overlayScope, launcherPane, sessionNames,
        unreadSessions,
    )
    panesBind.current = current
    panesBind.session = workspaceSession
    panesBind.ws = ws
    panesBind.app = wsApp
    panesBind.appFor = appFor
    panesBind.drafts = drafts
    panesBind.overlayScope = overlayScope
    panesBind.launcherPane = launcherPane
    panesBind.sessionNames = sessionNames
    panesBind.unreadSessions = unreadSessions
    panesBind.downloads = LocalDownloads.current
    panesBind.audio = dev.supermux.ui.work.LocalAudioPlayer.current
    ui.panesBinds[current.id] = panesBind
    androidx.compose.runtime.DisposableEffect(panesBind) {
        panesBind.holders++
        onDispose { panesBind.holders-- }
    }
    if (isActive) ui.windows.setWorkspaceOnMain(current.id)
    // A chat row click: bring that chat's tab to the front of its group (desktop tree) or make it
    // the workspace's active view (phone tabs). Only the panel owning the chat consumes it.
    LaunchedEffect(ui.chatTabFocus, current.views) {
        val sid = ui.chatTabFocus ?: return@LaunchedEffect
        val view = current.views.firstOrNull { it.chatSessionId() == sid } ?: return@LaunchedEffect
        if (compact) {
            if (current.activeViewId != view.id) wsApp.setActiveView(current.id, view.id)
        } else {
            layoutSync.edit { frontTab(it, view.id) }
        }
        ui.consumeChatTabFocus()
    }
    LaunchedEffect(current.id, localLayout) { ui.windows.onWorkspaceTree(current.id, localLayout) }

    // The "changed on disk" banner of the workspace's open documents, from subscriptions to their
    // folders on the workspace's host.
    dev.supermux.ui.files.FileStaleWatcher(wsApp.fileSystem, current.workdir, ws.documents)
    val notices = LocalPlatform.current.notices
    LaunchedEffect(ui.externalOpen, current.id, isActive) {
        if (!isActive) return@LaunchedEffect
        val req = ui.externalOpen ?: return@LaunchedEffect
        val rel = workspaceOpenPath(req.second, current.workdir)
        // Cleared only AFTER the host check: clearing it restarts (cancels) this effect.
        if (rel == null) {
            println("[SupermuxApp] externalOpen: '${req.second.path}' is the workdir '${current.workdir}' itself — dropped")
        } else if (dev.supermux.ui.files.tappedFileMissing(wsApp.fileSystem, dev.supermux.ui.files.editorAbsolutePath(current.workdir, rel))) {
            notices.show(dev.supermux.ui.files.fileNotFoundNotice(req.second.path))
        } else {
            ws.fileOpener.open(rel, req.second.line, req.second.endLine, sourceViewId = null)
        }
        ui.externalOpen = null
    }
    LaunchedEffect(ui.forceWorkspaceView, current.id, isActive) {
        if (!isActive) return@LaunchedEffect
        val req = ui.forceWorkspaceView ?: return@LaunchedEffect
        val gid = firstGroupId(localLayout)
        if (gid == null) {
            println("[SupermuxApp] forceWorkspaceView: no group to open '${req.first}' into")
        } else {
            runCatching {
                wsApp.api.addView(current.id, AddViewBody(kind = req.first, state = req.second, groupId = gid))
            }.onFailure { println("[SupermuxApp] forceWorkspaceView failed: $it") }
        }
        ui.forceWorkspaceView = null
    }

    // ⌘T / Ctrl+T (Ctrl+Shift+T in a terminal off Apple): a terminal tab in the pane last pressed
    // (else the first), the way "+ → Terminal" adds one there.
    if (isActive) {
        val addTerminal by rememberUpdatedState {
            if (compact) {
                addPhoneView(current, ws, wsApp, NewViewKind.TERMINAL)
            } else {
                addTerminalInWindow(ui, ui.windows.mainHostId, ws, wsApp, current.id)
            }
        }
        RegisterCommand(AppCommands.NewTerminal, enabled = !ui.overlayOpen, scope = LocalKeyScope.current?.root) {
            addTerminal()
            true
        }
    }

    // ⌘⇧T / Ctrl+Shift+T (#122): the workspace's last closed Browser tab back, in the pane it left. The workspace's
    // Browser tabs are watched on every composition, so a tab closed anywhere (its ×, another device) is remembered.
    val closedTabs = remember(current.id) { dev.supermux.workspace.ClosedBrowserTabs() }
    val browserPages = ws.viewsById.values.filter { it.kind == "browser" }.associate { v ->
        v.id to (dev.supermux.browser.BrowserViewState.from(v.state) as? dev.supermux.browser.BrowserViewState.Page)?.url
    }
    val layoutNow = ws.layoutSync.tree
    SideEffect { closedTabs.update(browserPages) { dev.supermux.workspace.groupIdOf(layoutNow, it) } }
    if (isActive) {
        val tracker = dev.supermux.ui.keys.LocalKeyScopeTracker.current
        val reopenTerminal by rememberUpdatedState {
            if (compact) addPhoneView(current, ws, wsApp, NewViewKind.TERMINAL) else addTerminalInWindow(ui, ui.windows.mainHostId, ws, wsApp, current.id)
        }
        RegisterCommand(AppCommands.ReopenClosedTab, enabled = !ui.overlayOpen, scope = LocalKeyScope.current?.root) {
            when (reopenKeyAction(dev.supermux.ui.keys.currentKeyOs, tracker?.focusIsOpaque == true, !closedTabs.isEmpty)) {
                ReopenKeyAction.Reopen -> {
                    val tab = closedTabs.pop()
                    val opener = ws.browserOpener
                    if (tab != null && opener != null) {
                        opener.reopen(tab.url, tab.groupId, onPlaced = { id -> if (compact) wsApp.setActiveView(current.id, id) })
                    }
                    tab != null && opener != null
                }
                ReopenKeyAction.NewTerminal -> { reopenTerminal(); true }
                ReopenKeyAction.Nothing -> false
            }
        }
    }

    // What's new's "Open a Browser tab" (#90): an empty one in the focused pane, else the first.
    if (isActive) {
        LaunchedEffect(ui.browserTabRequested) {
            if (!ui.browserTabRequested) return@LaunchedEffect
            ui.consumeBrowserTabRequest()
            val opener = ws.browserOpener ?: return@LaunchedEffect
            val tree = ws.layoutSync.tree
            val group = ws.focusedViewId?.let { dev.supermux.workspace.groupIdOf(tree, it) }
                ?: dev.supermux.workspace.firstGroupId(tree)
                ?: return@LaunchedEffect
            opener.openEmpty(group, onPlaced = { id -> if (compact) wsApp.setActiveView(current.id, id) })
        }
    }

    // Chat links open in this workspace's Browser tabs (#105). The opener is rebuilt every composition, so the
    // LinkOpener reads the latest one: a new LinkOpener each time would recompose every chat under it.
    val browserOpener by rememberUpdatedState(ws.browserOpener)
    val linksInTabs = LocalPlatform.current.caps.linksInBrowserTabs
    val linkOpener = remember(linksInTabs, current.id, compact) {
        if (!linksInTabs) null
        else dev.supermux.ui.browser.LinkOpener { url, source, modified ->
            browserOpener?.open(url, source, modified, onPlaced = { id -> if (compact) wsApp.setActiveView(current.id, id) })
        }
    }
    val browserIcons = remember(current.id) { mutableStateMapOf<String, String>() }
    // A Browser tab's screenshot (#122) goes to this workspace's chat: it comes forward with the picture attached in
    // its composer, unsent, so he writes about it first.
    val latestWs by rememberUpdatedState(ws)
    val latestCurrent by rememberUpdatedState(current)
    // Its comments (#122 3b) go to the same chat: posted at once, or left in its composer.
    val latestNames by rememberUpdatedState(sessionNames)
    val toChat = remember(current.id, compact) {
        object : dev.supermux.ui.browser.BrowserToChat {
            fun chat() = dev.supermux.ui.browser.screenshotChat(latestWs.viewsById.values, ui.selectedId, latestCurrent.primarySessionId)

            /** The chat view of [sessionId] in this workspace, or the default chat. */
            fun chatFor(sessionId: String?) = sessionId
                ?.let { id -> latestWs.viewsById.values.firstOrNull { it.kind == "chat" && it.chatSessionId() == id } }
                ?: chat()

            fun deliver(images: List<Pair<String, ByteArray>>, text: String, send: Boolean, sessionId: String? = null): Boolean {
                val w = latestWs
                val chat = chatFor(sessionId)
                val sessionId = chat?.chatSessionId() ?: return false
                if (compact) {
                    wsApp.setActiveView(current.id, chat.id)
                } else {
                    dev.supermux.workspace.groupIdOf(w.layoutSync.tree, chat.id)?.let { g -> w.layoutSync.edit { dev.supermux.workspace.setActiveViewInGroup(it, g, chat.id) } }
                    w.focusedViewId = chat.id
                }
                ui.externalAttach = sessionId to dev.supermux.ui.chat.ComposerExternalAttach(
                    files = images.map { (name, png) -> dev.supermux.ui.platform.PickedFile(name, "image/png", dev.supermux.net.ByteArrayChunkSource(png)) },
                    text = text,
                    send = send,
                )
                return true
            }

            override fun sendImage(png: ByteArray, name: String): Boolean = deliver(listOf(name to png), "", send = false)

            override fun sendMessage(text: String, images: List<Pair<String, ByteArray>>, send: Boolean, sessionId: String?): Boolean =
                deliver(images, text, send, sessionId)

            override fun recipient(): String? = chat()?.chatSessionId()?.let { id -> latestNames[id] }

            // Phase 4: stored in the chat's session on its host, which tells every client how the agent answers.
            override suspend fun storeComments(body: dev.supermux.net.BrowserCommentsBody, sessionId: String?): List<dev.supermux.net.BrowserCommentDto>? {
                val sessionId = chatFor(sessionId)?.chatSessionId() ?: return null
                return runCatching { wsApp.api.addBrowserComments(sessionId, body) }.getOrNull()?.also(wsApp::rememberBrowserComments)
            }

            override fun commentStates() = wsApp.browserComments

            override fun chats(): List<Pair<String, String>> =
                latestWs.viewsById.values.filter { it.kind == "chat" }.mapNotNull { v -> v.chatSessionId()?.let { id -> id to (latestNames[id] ?: id) } }
                    .distinctBy { it.first }
        }
    }
    CompositionLocalProvider(
        dev.supermux.ui.browser.LocalLinkOpener provides linkOpener,
        dev.supermux.ui.browser.LocalBrowserIcons provides browserIcons,
        dev.supermux.ui.browser.LocalBrowserToChat provides toChat,
    ) {
        if (compact) {
            PhoneWorkspacePanes(
                current = current,
                session = workspaceSession,
                ws = ws,
                app = wsApp,
                appFor = appFor,
                ui = ui,
                drafts = drafts,
                shell = rememberShellActions(wsApp, appFor),
                launcherPane = launcherPane,
                sessionNames = sessionNames,
                unreadSessions = unreadSessions,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            // `tablet_pane_host` is Android's name for "the TREE renderer is mounted, not the phone tab
            // strip"; `workspace_layout_host` (on the `PaneHost` itself, below) is desktop's name for the
            // tree. Both survive the merge because they sit on different nodes — Compose's `TestTag` merge
            // policy keeps the outermost value, so stacking them on one node would silently drop one.
            Column(Modifier.fillMaxSize().testTag("tablet_pane_host")) {
                val hostedLayout = ui.windows.layoutFor(ui.windows.mainHostId, localLayout)
                WorkspacePanes(
                    hostId = ui.windows.mainHostId,
                    layout = withoutClosing(hostedLayout, ws.closing.keys),
                    current = current,
                    session = workspaceSession,
                    ws = ws,
                    app = wsApp,
                    appFor = appFor,
                    ui = ui,
                    drafts = drafts,
                    overlayScope = overlayScope,
                    launcherPane = launcherPane,
                    tabDragState = tabDragState,
                    closeCandidate = panesKept.closingViewId?.let { ws.viewsById[it] },
                    onCloseCandidate = { panesKept.askToClose(it) },
                    sessionNames = sessionNames,
                    unreadSessions = unreadSessions,
                    modifier = Modifier.weight(1f).fillMaxWidth().testTag("workspace_layout_host"),
                    onTearOutTab = onTearOutTab,
                    stripChrome = stripChrome,
                )
            }
        }
    }
}

/** Client-minted view / group ids (the workspace's optimistic rows). */
@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
internal fun randomViewId(): String = kotlin.uuid.Uuid.random().toString()

/**
 * Tracks session ids the user has opened; pruned when the broker removes a live session.
 *
 * The currently [selected] id is always retained even when it is not in [liveSessionIds]
 * (archived/settled rows opened from the task list) — otherwise the list slides away and no chat
 * layer is composed, which was a solid black screen.
 */
@Composable
fun rememberVisitedSessions(selected: String?, liveSessionIds: Set<String>): Set<String> {
    var visited by remember { mutableStateOf(setOf<String>()) }
    LaunchedEffect(selected) { selected?.let { id -> visited = visited + id } }
    LaunchedEffect(liveSessionIds, selected) {
        val kept = visited.intersect(liveSessionIds)
        visited = if (selected != null) kept + selected else kept
    }
    return visited
}

/**
 * What the shell shows for a selected session that does not exist.
 *
 * Deliberately the SHELL's own screen and not a host's: it is the last thing standing between the
 * user and a dead end, so it must not depend on a host having supplied a `chatFallback`. The back
 * arrow is the whole point — the message alone would still be a screen with no way off it.
 */
@Composable
private fun UnavailableSessionPane(onBack: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Box(
        Modifier
            .fillMaxSize()
            .zIndex(2f)
            .background(cs.surfaceContainerLow)
            .testTag("session_unavailable"),
    ) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack, modifier = Modifier.testTag("session_unavailable_back")) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = localized(Str.shell_back),
                        tint = cs.onSurface,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(localized(Str.shell_session_unavailable), color = cs.onSurfaceVariant)
            }
        }
    }
}

/**
 * One window's live session over workspace [current] of host [wsApp]: its layout sync, open
 * documents and file opener. Every window that draws the workspace holds its own, exactly as two
 * devices showing it do — the broker's frames keep them in step — so a window never depends on
 * another window's composition to stay current.
 *
 * [writesLayout] false never PATCHes the tree (the phone layout, whose tabs follow broker
 * membership). [activateOpenedFile] makes a newly opened file the workspace's active tab.
 */
@Composable
internal fun rememberHostWorkspaceSession(
    current: WorkspaceDto,
    wsApp: HostStore,
    overlayScope: kotlinx.coroutines.CoroutineScope,
    writesLayout: Boolean,
    activateOpenedFile: Boolean,
): WorkspaceSession = rememberWorkspaceSession(
    workspace = current,
    overlayScope = overlayScope,
    patchLayout = workspaceLayoutPatch(
        compact = !writesLayout,
        onPatch = { tree ->
            wsApp.api.patchWorkspace(current.id, PatchWorkspaceBody(layout = tree.toDto()))
        },
        onSkip = { },
    ),
    fsRead = { p -> wsApp.workspaceFsRead(current.id, p) },
    fsWrite = { p, content -> wsApp.workspaceFsWrite(current.id, p, content) },
    postView = { id, kind, state, groupId ->
        val created = runCatching {
            wsApp.api.addView(
                current.id,
                AddViewBody(kind = kind, state = state, id = id, groupId = groupId),
            )
        }.onFailure { println("[SupermuxApp] open $kind view failed: $it") }.getOrNull()?.id
        if (created != null && activateOpenedFile) wsApp.setActiveView(current.id, created)
        created
    },
    newId = { randomViewId() },
)

/**
 * The session list's "git not installed" notices: one per host without git (its git features —
 * worktrees, diffs, change tracking — are off; agents still run), naming the host when more than
 * one is paired. Null when every host has git.
 */
internal fun gitBannerFor(
    requirements: Map<String, dev.supermux.net.HostRequirements>,
    hosts: List<dev.supermux.host.HostView>,
    install: suspend (recordId: String) -> Boolean,
): (@Composable () -> Unit)? {
    val missing = requirements.filterValues { it.gitMissing }
    if (missing.isEmpty()) return null
    val names = hosts.associate { it.recordId to it.displayName }
    val named = hosts.size > 1
    return {
        Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(dev.supermux.ui.theme.Space.xs)) {
            for ((recordId, req) in missing) {
                dev.supermux.ui.host.GitRequirementBanner(
                    requirement = req.git,
                    onInstall = { install(recordId) },
                    hostName = if (named) names[recordId] else null,
                )
            }
        }
    }
}

/** The project settings sheet's target and whether "New project" is open, kept by the fleet (#89). */
private class ProjectDialogs {
    var settingsTarget by mutableStateOf<Pair<String, String>?>(null)
    var newProjectOpen by mutableStateOf(false)
}

/**
 * The session list's state, built from the one scroll position both layouts share (#89). The
 * Compact list and the wide sidebar each kept their own, so turning a phone or opening a Fold put
 * the list back at the top. The fleet keeps the position as plain numbers; each list builds a
 * state from them and writes its scrolling back.
 */
@Composable
private fun rememberSessionListState(): LazyListState {
    val place = rememberRetained("shell:sessionList.place") { SessionListPlace() }
    val state = rememberLazyListState(place.index, place.offset)
    LaunchedEffect(state, place) {
        snapshotFlow { state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset }
            .collect { (index, offset) ->
                place.index = index
                place.offset = offset
            }
    }
    return state
}

/** Where the session list is scrolled to (see [rememberSessionListState]). */
private class SessionListPlace {
    var index = 0
    var offset = 0
}

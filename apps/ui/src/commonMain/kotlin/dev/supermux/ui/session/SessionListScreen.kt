// The one session/workspace list both apps render (cluster F4).
//
// Desktop's list on every host — the same frame (new-session card, section header, list, footer
// with the host switch) and the same rows. The only extras: where this screen is the whole surface
// (a phone) it paints the logo title and clears the system bars; touch-sized hit targets live
// inside the shared rows.
//
// The screen owns NO navigation of its own: it registers no `BackHandler` (the list is the phone's
// back destination, not a back consumer) and Android's shared-element scopes stay at the
// `MainActivity` mount — this composable takes a plain [Modifier] and nothing else from them.
package dev.supermux.ui.session

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.clickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.DataUsage
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Monitor
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.filled.Inbox
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.filled.ViewAgenda
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FabPosition
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.supermux.fs.hostIsInside
import dev.supermux.fs.hostParent
import dev.supermux.fs.inferHomeDir
import dev.supermux.fs.pathLeaf
import dev.supermux.host.HostView
import dev.supermux.host.filterSessions
import dev.supermux.host.lastSeenAgo
import dev.supermux.ui.i18n.timeAgoText
import kotlin.time.Clock
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.gestures.animateScrollBy
import dev.supermux.chat.parseChatTs
import androidx.compose.runtime.mutableLongStateOf
import kotlinx.coroutines.delay
import dev.supermux.net.ArchivedDto
import dev.supermux.proto.AgentStatus
import dev.supermux.proto.LogEntry
import dev.supermux.ui.adaptive.LocalPointerAvailable
import dev.supermux.proto.SessionInfo
import dev.supermux.proto.WorkspaceDto
import dev.supermux.session.PA_GROUP_KEY
import dev.supermux.session.SectionKey
import dev.supermux.session.SessionGroup
import dev.supermux.session.buildTaskSections
import dev.supermux.session.combinedTaskSessions
import dev.supermux.session.groupSessions
import dev.supermux.session.projectLabel
import dev.supermux.session.sectionKey
import dev.supermux.session.sessionListShowsUnread
import dev.supermux.session.sessionsByUserOrder
import dev.supermux.ui.TestIds
import dev.supermux.ui.adaptive.InputMode
import dev.supermux.ui.adaptive.LocalInputMode
import dev.supermux.ui.adaptive.LocalWindowWidthClass
import dev.supermux.ui.adaptive.WindowWidthClass
import dev.supermux.ui.host.HostDot
import dev.supermux.ui.i18n.Plurals
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.StringKey
import dev.supermux.ui.i18n.localized
import dev.supermux.ui.i18n.localizedHost
import dev.supermux.ui.i18n.localizedPlural
import dev.supermux.ui.i18n.uppercaseInAppLanguage
import dev.supermux.ui.panes.PaneDragController
import dev.supermux.ui.platform.LocalPlatform
import dev.supermux.ui.retain.rememberRetained
import dev.supermux.ui.resources.Res
import dev.supermux.ui.resources.mux_logo
import dev.supermux.ui.theme.AppearanceMode
import dev.supermux.ui.theme.HapticKind
import dev.supermux.ui.theme.MonoFontFamily
import dev.supermux.ui.theme.LocalSemantics
import dev.supermux.ui.theme.Radii
import dev.supermux.ui.theme.Space
import dev.supermux.ui.theme.rememberHaptics
import dev.supermux.ui.theme.softElevation
import dev.supermux.ui.usage.UsagePopover
import dev.supermux.ui.widgets.AlertDialog
import dev.supermux.ui.widgets.DropdownMenu
import dev.supermux.ui.widgets.DropdownMenuItem
import dev.supermux.ui.work.DownloadsBar
import dev.supermux.ui.work.NowPlayingDock
import dev.supermux.ui.worktree.WorktreeCleanupSection
import dev.supermux.ui.worktree.reportWorktreeDelete
import dev.supermux.workspace.ProjectRef
import dev.supermux.workspace.WORKSPACE_FLAT_SCOPE
import dev.supermux.workspace.WorkspaceActivity
import dev.supermux.workspace.WorkspaceDragWorkingState
import dev.supermux.workspace.WorkspaceReorderScope
import dev.supermux.workspace.applyWorkspaceWorkingOrder
import dev.supermux.workspace.chatSessionIds
import dev.supermux.workspace.groupArchivedWorkspaces
import dev.supermux.workspace.groupWorkspaces
import dev.supermux.workspace.moveWorkspaceWithinScope
import dev.supermux.workspace.workspaceActivity
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.painterResource

/**
 * Which of the two lists a mount is.
 *
 * The difference is not cosmetic, so it is a parameter rather than a platform check:
 *  - [Workspaces] — desktop's sidebar. Workspaces only: an empty host shows the "No workspaces yet"
 *    hint (never a session list), draft sessions get their own rows, and archived workspaces fold
 *    under each project group (plus one flat fold in flat mode).
 *  - [Fleet] — Android's list. Falls back to the session/task sections when the host reports no
 *    workspaces, groups an offline host's cached sessions under its own header, and folds every
 *    archived workspace once at the tail.
 */
enum class SessionListMode { Workspaces, Fleet }

/**
 * The session list.
 *
 * @param mode see [SessionListMode].
 * @param activeId the open row. Keyed by WORKSPACE id when [openWorkspaceByWorkspaceId] (desktop's
 *   sidebar), otherwise by the resolved chat SESSION id (Android).
 * @param standalone true where this screen IS the window/route rather than a pane inside one —
 *   with `compact` it drives the top bar + FAB (cluster E's chrome rule).
 * @param topBarShown true when the caller already painted a top bar for this screen.
 * @param footer desktop's sidebar footer rail (theme / usage / devices / settings). Rendered only
 *   when the screen paints its own (non-Compact) chrome; see [SessionListFooter].
 * @param onNavigate the overflow destinations (`archived`, `usage`, `proxies`, `appearance`,
 *   `settings`, `devices`, `addhost`). Null on a host with no router — then no overflow is drawn.
 * @param tabDragState desktop's cross-panel tab drag; each workspace row registers as a drop target.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun SessionListScreen(
    home: String,
    activeId: String?,
    onOpen: (String) -> Unit,
    modifier: Modifier = Modifier,
    mode: SessionListMode = SessionListMode.Workspaces,
    workspaces: List<WorkspaceDto> = emptyList(),
    /** Live sessions — resolve names/roles/mute/git and feed the Draft/Settled chrome. */
    sessions: List<SessionInfo> = emptyList(),
    lastBySession: Map<String, LogEntry?> = emptyMap(),
    /** Bare sessionId → ISO last_read_at (server + optimistic local marks). */
    lastRead: Map<String, String> = emptyMap(),
    agentState: Map<String, AgentStatus?> = emptyMap(),
    /**
     * #143: session id → the question it waits on ([needsYouAsks]). Its workspace leaves its usual place for the
     * "Needs you" section on top until the question is answered.
     */
    waiting: Map<String, String> = emptyMap(),
    /** session id → running subagents (only sessions with any); drives the "2 agents" tag. */
    runningAgents: Map<String, Int> = emptyMap(),
    /** session id → display name for multi-agent child rows; defaults from [sessions]. */
    sessionNames: Map<String, String> = emptyMap(),
    /** session id → role; a `personal_assistant` primary pins its workspace. Defaults from [sessions]. */
    sessionRoles: Map<String, String?> = emptyMap(),
    /** Archived sessions folded into Settled (web task-list parity) — [SessionListMode.Fleet]. */
    archived: List<ArchivedDto> = emptyList(),
    archivedWorkspaces: List<WorkspaceDto> = emptyList(),
    /** The archived rows are still loading (card #54): no empty project groups until they land. */
    archivedPending: Boolean = false,
    archivedActiveId: String? = null,
    /** Every broker call this screen makes (cluster F1). */
    actions: SessionListActions = SessionListActions(),
    /**
     * Open one CHAT of a multi-agent workspace (its child row). Null means the caller has no
     * per-workspace open — the child falls back to [onOpen] with the session id, which is what
     * Android's list did before this screen was shared.
     */
    onOpenSession: ((workspaceId: String, sessionId: String) -> Unit)? = null,
    onNewSession: () -> Unit = {},
    onNewChatInWorkspace: (WorkspaceDto) -> Unit = {},
    onOpenDraft: (String) -> Unit = {},
    onSelectArchived: (String) -> Unit = {},
    onReorder: (List<String>) -> Unit = {},
    /** Fires after a row's kill lands — a phone host prunes its keep-alive layer here. */
    onKilled: (String) -> Unit = {},
    onNavigate: ((String) -> Unit)? = null,
    // ── Multi-host (spec §5); all default-empty so single-host callers render as before ──
    hosts: List<HostView> = emptyList(),
    sessionHost: Map<String, String> = emptyMap(),
    hostFilter: String? = null,
    onAddHost: () -> Unit = {},
    // ── Persistent projects; default-empty so an old broker keeps the path grouping ──
    /** Every host's project catalog, host-qualified (the same id space as [workspaceHost]). */
    projects: List<ProjectRef> = emptyList(),
    /** Host record id owning a workspace — pairs a row's projectId with a [ProjectRef]. */
    workspaceHost: (WorkspaceDto) -> String = { "" },
    /** Each host's own home folder by [workspaceHost]'s id: a folder's label shortens under its own host's home. */
    homeDirs: Map<String, String> = emptyMap(),
    /** Authenticated project image bytes; null when missing or on failure. */
    loadProjectImage: suspend (ProjectRef) -> ByteArray? = { null },
    /** The app's shared project image cache (null → a screen-local one). */
    projectImageCache: ProjectImageCache? = null,
    /** Persist a host's new full project order (`PATCH /project-catalog/reorder`). */
    onReorderProjects: (hostId: String, orderedIds: List<String>) -> Unit = { _, _ -> },
    onProjectSettings: (ProjectRef) -> Unit = {},
    /** "New project" in the ⋮ list menu; null hides the entry. */
    onNewProject: (() -> Unit)? = null,
    onNewWorkspaceInProject: (ProjectRef) -> Unit = {},
    // ── Prefs (cluster F1: read synchronously by the host before the first frame) ──
    initialCollapsedPaths: Set<String> = emptySet(),
    onCollapsedPathsChange: (Set<String>) -> Unit = {},
    /** Archived Agents (the store's archive list, Agents only, newest first) for the Archived fold. */
    archivedAgents: List<dev.supermux.net.ArchivedDto> = emptyList(),
    /** Create / rename / archive / make default / change character; null hides those entries. */
    agentsActions: AgentsActions? = null,
    /** #117: the host picker's host's applets; null when it has none or can't have them (no Applets block then). */
    applets: AppletsActions? = null,
    /** Agent session id → its avatar (rememberAgentAvatars); an Agent without one draws the default. */
    agentAvatars: Map<String, AvatarRig> = emptyMap(),
    initialGroupByProject: Boolean = true,
    onGroupByProjectChange: (Boolean) -> Unit = {},
    // ── Mount shape ──
    openWorkspaceByWorkspaceId: Boolean = true,
    standalone: Boolean = false,
    topBarShown: Boolean = false,
    footer: (@Composable () -> Unit)? = null,
    /** Host notices under the new-session card (e.g. "Developer tools not installed"). */
    banner: (@Composable () -> Unit)? = null,
    tabDragState: PaneDragController? = null,
    /**
     * Optional scroll state. The phone disposes this screen while a chat is open, so its host
     * hoists the [LazyListState] to restore the offset on back.
     */
    listState: LazyListState = rememberLazyListState(),
) {
    val cs = MaterialTheme.colorScheme
    val compact = LocalWindowWidthClass.current == WindowWidthClass.Compact
    // Cluster E's chrome rule, unchanged: paint the bar/FAB only where this screen is the whole
    // surface and nobody above it already painted one.
    val chrome = (standalone || compact) && !topBarShown
    // Phone only: the frame's header scrolls with the list and the section + project headers
    // pin as they reach the top. Every wider mount keeps the fixed frame and plain headers.
    val scrollingChrome = compact
    val haptic = rememberHaptics()
    val listScope = rememberCoroutineScope()

    // ── Multi-host derivations ────────────────────────────────────────────────────────────────
    val multiHost = hosts.size > 1
    // With a specific host pill selected every row is already that host — hide the redundant badge.
    val showRowHostBadge = multiHost && hostFilter == null
    val hostByRecord = remember(hosts) { hosts.associateBy { it.recordId } }
    val offlineIds = remember(hosts) { hosts.filter { !it.online }.map { it.recordId }.toSet() }
    // The only host can't be reached: the multi-host offline groups don't apply, so say it here.
    val unreachableSingleHost = if (multiHost) null else hosts.singleOrNull()?.takeIf { !it.online }

    val names = remember(sessions, sessionNames) {
        if (sessionNames.isNotEmpty()) sessionNames else sessions.associate { it.id to it.name }
    }
    val roles = remember(sessions, sessionRoles) {
        if (sessionRoles.isNotEmpty()) sessionRoles else sessions.associate { it.id to it.role }
    }
    val sessionById = remember(sessions) { sessions.associateBy { it.id } }
    val agentTyped = remember(agentState) {
        agentState.mapNotNull { (k, v) -> v?.let { k to it } }.toMap()
    }

    // The host filter applies to sessions first; a workspace stays visible while any of its chat
    // sessions (or its primary) still passes.
    val visibleSessions = remember(sessions, multiHost, sessionHost, hostFilter) {
        if (multiHost) filterSessions(sessions, sessionHost, hostFilter) else sessions
    }
    val onlineSessions = remember(visibleSessions, multiHost, sessionHost, offlineIds) {
        if (multiHost) visibleSessions.filter { (sessionHost[it.id] ?: "") !in offlineIds } else visibleSessions
    }
    val visibleSessionIds = remember(visibleSessions) { visibleSessions.map { it.id }.toHashSet() }
    val visibleWorkspaces = remember(workspaces, multiHost, hostFilter, sessionHost, visibleSessionIds) {
        if (!multiHost || hostFilter == null) workspaces
        else workspaces.filter { w ->
            val ids = w.chatSessionIds()
            val primary = w.primarySessionId
            when {
                ids.isEmpty() && primary == null -> true
                primary != null && primary in visibleSessionIds -> true
                ids.any { it in visibleSessionIds } -> true
                else -> false
            }
        }
    }

    val effectiveHome = inferHomeDir(visibleWorkspaces.firstOrNull()?.workdir)
        ?: inferHomeDir(visibleSessions.firstOrNull()?.workdir)
        ?: home

    // A host filter narrows the catalog too — an empty project of a filtered-out host is noise.
    // An Agent's home is not a project: a catalog entry whose every location is inside the
    // Agents' home root (the parent of any Agent's workdir, e.g. ~/.mux/workspace/) never shows.
    val agentHomeRoots = remember(sessions) {
        sessions.filter { it.role == "personal_assistant" }
            // Never a root (`/`, `C:\`): an Agent at the top of a drive must not hide every project.
            .mapNotNull { s -> hostParent(s.workdir)?.takeIf { hostParent(it) != null } }
            .toSet()
    }
    val visibleProjects = remember(projects, multiHost, hostFilter, agentHomeRoots) {
        val byHost = if (!multiHost || hostFilter == null) projects else projects.filter { it.hostId == hostFilter }
        byHost.filterNot { ref ->
            val locs = ref.project.locations
            locs.isNotEmpty() && locs.all { loc -> agentHomeRoots.any { root -> hostIsInside(loc.path, root) } }
        }
    }
    // #143: a workspace waiting on the user is listed under "Needs you" instead of in its group.
    val needsYou = remember(visibleWorkspaces, waiting) { waitingWorkspaces(visibleWorkspaces, waiting.keys) }
    val listedWorkspaces = remember(visibleWorkspaces, needsYou) {
        if (needsYou.isEmpty()) visibleWorkspaces else needsYou.map { it.id }.toSet().let { ids -> visibleWorkspaces.filterNot { it.id in ids } }
    }
    val groups = remember(listedWorkspaces, effectiveHome, roles, visibleProjects, workspaceHost, archivedWorkspaces, archivedPending, homeDirs) {
        // Archived rows only decide whether an empty project is shown (archived-only → hidden).
        groupWorkspaces(listedWorkspaces, effectiveHome, visibleProjects, workspaceHost, archivedWorkspaces, hideEmptyProjects = archivedPending, homeOf = { homeDirs[it] }) { w ->
            val sid = w.primarySessionId ?: w.chatSessionIds().firstOrNull()
            sid != null && roles[sid] == "personal_assistant"
        }
    }
    // Card #54: the launch trace's "workspaces on screen" and "Agents on screen" marks, and how
    // often the sidebar recomposes (any live frame that changes what it reads can).
    SideEffect { dev.supermux.util.PerfTrace.countRecompose("sidebar") }
    val agentRowCount = groups.firstOrNull { it.key == PA_GROUP_KEY }?.workspaces?.size ?: 0
    LaunchedEffect(groups.isNotEmpty(), agentRowCount > 0) {
        if (groups.isEmpty()) return@LaunchedEffect
        withFrameNanos { }
        dev.supermux.util.PerfTrace.firstMilestone("ui.workspaces.drawn", "workspaces" to visibleWorkspaces.size, "groups" to groups.size)
        if (agentRowCount > 0) {
            dev.supermux.util.PerfTrace.firstMilestone("ui.agents.drawn", "agents" to agentRowCount, "pictures" to agentAvatars.size)
        }
    }
    /** hostId → the project ids that have a rendered group (Move up/down neighbours). */
    val renderedProjectIds = remember(groups) {
        groups.mapNotNull { it.projectRef() }.groupBy({ it.hostId }, { it.project.id }).mapValues { it.value.toSet() }
    }
    val archivedGroups = remember(archivedWorkspaces, effectiveHome, visibleProjects, workspaceHost, homeDirs) {
        groupArchivedWorkspaces(archivedWorkspaces, effectiveHome, visibleProjects, workspaceHost, homeOf = { homeDirs[it] })
    }
    val cachedProjectImage = rememberCachedProjectImageLoader(loadProjectImage, projectImageCache)
    val archivedByPath = remember(archivedGroups) { archivedGroups.associate { it.key to it.workspaces } }

    // ── Session/task fallback (Fleet mode with no workspaces) ─────────────────────────────────
    val useWorkspaces = mode == SessionListMode.Workspaces || workspaces.isNotEmpty()
    val lastTs: (SessionInfo) -> String = { lastBySession[it.id]?.ts ?: "" }
    val sessionGroups = remember(onlineSessions, effectiveHome, lastBySession, archived) {
        groupSessions(onlineSessions, effectiveHome, lastTs, archived = archived)
    }
    val baseFlatSections = remember(onlineSessions, lastBySession, archived) {
        buildTaskSections(combinedTaskSessions(onlineSessions, archived), lastTs)
    }
    val reorderRows = remember(baseFlatSections) { baseFlatSections.flatMap { it.sessions } }
    val workingOrders = remember { mutableStateMapOf<SessionReorderScope, List<String>>() }
    // Draft sessions still live on the session model (workspaces don't draft yet).
    val draftSessions = remember(visibleSessions) {
        sessionsByUserOrder(visibleSessions.filter { it.sectionKey() == SectionKey.DRAFT })
    }
    // Offline hosts (greyed groups with last-seen), honouring the filter.
    val offlineGroups = remember(hosts, multiHost, mode, hostFilter, visibleSessions, sessionHost) {
        if (multiHost && mode == SessionListMode.Fleet) {
            hosts.filter { !it.online && (hostFilter == null || hostFilter == it.recordId) }
                .map { h -> h to visibleSessions.filter { sessionHost[it.id] == h.recordId } }
        } else {
            emptyList()
        }
    }

    // ── Screen state ──────────────────────────────────────────────────────────────────────────
    // Workspaces always group by project; the persisted "group by project" pref now picks the
    // project view (true) or the status view (false) — the grouping button flips between them.
    var groupByProject by remember { mutableStateOf(initialGroupByProject || mode == SessionListMode.Workspaces) }
    var byStatus by remember { mutableStateOf(mode == SessionListMode.Workspaces && !initialGroupByProject) }
    // Collapsed groups live in the shared settings store; the host reads them synchronously and
    // re-supplies them, so a REMOUNT (phone list ↔ chat, or a host switch) adopts the current set
    // instead of resetting to whatever this composition first saw.
    var collapsedPaths by remember { mutableStateOf(initialCollapsedPaths) }
    // Adopt only when the PARAMETER itself changed since we last looked — not whenever it differs
    // from the local set, which it always does right after our own toggle (the host's value only
    // comes back on its next composition, and some hosts never feed it back at all).
    var lastSuppliedPaths by remember { mutableStateOf(initialCollapsedPaths) }
    if (lastSuppliedPaths != initialCollapsedPaths) {
        lastSuppliedPaths = initialCollapsedPaths
        collapsedPaths = initialCollapsedPaths
    }
    fun setCollapsedPaths(next: Set<String>) {
        collapsedPaths = next
        onCollapsedPathsChange(next)
    }

    var menuExpanded by remember { mutableStateOf(false) }
    // The dialogs, the name being typed and the multi-select live outside this composition: an
    // Android rotation rebuilds the list, and a width change rebuilds it elsewhere in the tree (the
    // Compact list vs the wide sidebar), and either one closed them (#89). One sidebar, one key.
    val dialogs = rememberRetained("sidebar.dialogs") { SidebarDialogs() }
    var organizeProjectsOpen by dialogs::organizeProjects
    var renameTarget by dialogs::renameTarget
    var agentDialog by dialogs::agentDialog
    var renameWorkspaceTarget by dialogs::renameWorkspaceTarget
    var renameText by dialogs::renameText
    var killTarget by dialogs::killTarget
    var archiveWorkspaceTarget by dialogs::archiveWorkspaceTarget
    // Multi-select: rows toggle instead of opening; the header becomes the batch-action bar.
    var selecting by dialogs::selecting
    var selectedWorkspaceIds by dialogs::selectedWorkspaceIds
    var batchArchiveOpen by dialogs::batchArchiveOpen
    var openSwipeRowId by remember { mutableStateOf<String?>(null) }
    var expandedChildren by remember { mutableStateOf(setOf<String>()) }
    var settledExpanded by remember { mutableStateOf(setOf<String>()) }
    var flatSettledExpanded by remember { mutableStateOf(false) }
    var archivedExpanded by remember { mutableStateOf(setOf<String>()) }
    var flatArchivedExpanded by remember { mutableStateOf(false) }
    var archivedFoldOpen by remember { mutableStateOf(false) }
    // Sidebar search (SidebarSearch.kt): the section header becomes a field; a query swaps the
    // groups for its matches until the field closes. Kept beside the dialogs, for the same reason.
    val search = rememberRetained("sidebar.search") { SidebarSearchKept() }
    var searchOpen by search::open
    var searchQuery by search::query
    /** The result ↑/↓ have moved to; Enter opens it. Back to the top on every new query. */
    var searchCursor by search::cursor
    val searchQ = searchQuery.trim()
    val searching = searchOpen && searchQ.isNotEmpty()

    val wsWorkingOrders = remember { mutableStateMapOf<String, List<String>>() }
    val wsDragState = remember { WorkspaceDragWorkingState() }
    val dragWorkingState = remember { SessionDragWorkingState() }

    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (scrolling) openSwipeRowId = null
        }
    }
    LaunchedEffect(groupByProject) { openSwipeRowId = null }

    // ── Broker calls (cluster F1 holder) ──────────────────────────────────────────────────────
    val onRename: (String, String) -> Unit = actions.rename
    val onKill: (String) -> Unit = { id -> actions.kill(id) { onKilled(id) } }
    val onMute: (String, Boolean) -> Unit = actions.setMute
    // #163: the Notifications menu and the bell-off marks; null on a broker without notification settings (Mute then).
    val notifyCtl = dev.supermux.ui.notify.LocalNotifyControls.current
    val onResume: (String) -> Unit = { id -> listScope.launch { actions.resume(id) } }

    // ── Reorder scopes ────────────────────────────────────────────────────────────────────────
    val wsFlatRows = remember(groups) {
        groups.filter { it.key != PA_GROUP_KEY }
            .flatMap { it.workspaces }
            .sortedWith(compareBy({ it.sortOrder }, { it.id }))
    }
    val wsFlatIds = remember(wsFlatRows) { wsFlatRows.map { it.id }.toSet() }
    val paWorkspaceIds = remember(groups) {
        groups.firstOrNull { it.key == PA_GROUP_KEY }?.workspaces.orEmpty().map { it.id }.toSet()
    }
    // A selected workspace that left the list (archived elsewhere, filtered out) leaves the selection.
    LaunchedEffect(visibleWorkspaces) {
        val live = visibleWorkspaces.map { it.id }.toSet()
        if (!selectedWorkspaceIds.all { it in live }) selectedWorkspaceIds = selectedWorkspaceIds intersect live
    }
    fun exitSelection() {
        selecting = false
        selectedWorkspaceIds = emptySet()
    }
    // System back (Android) / Esc-like dismissal leaves multi-select before it leaves the screen.
    dev.supermux.ui.widgets.SwipeBackHandler(enabled = selecting, interactive = false, onBack = ::exitSelection)
    fun closeSearch() {
        searchOpen = false
        searchQuery = ""
    }
    // …and the search after that.
    dev.supermux.ui.widgets.SwipeBackHandler(enabled = searchOpen && !selecting, interactive = false, onBack = ::closeSearch)

    // ── Search matches: names first, then chat history (SidebarSearch.kt) ──────────────────────
    val chatSearch = dev.supermux.ui.chat.LocalChatSearch.current
    /** Workspace id → the project label its group shows (the status view's tag). */
    val agentsWord = localized(Str.sessions_agents_title)
    val wsProjectLabel = remember(groups, agentsWord) {
        groups.flatMap { g ->
            val label = if (g.key == PA_GROUP_KEY) agentsWord else g.projectRef()?.project?.name ?: pathLeaf(g.label)
            g.workspaces.map { it.id to label }
        }.toMap()
    }
    val searchWorkspaces = remember(groups, wsProjectLabel, names, searchQ) {
        if (searchQ.isEmpty()) emptyList()
        else matchWorkspaces(groups.flatMap { it.workspaces }, searchQ) { w ->
            listOfNotNull(wsProjectLabel[w.id]) + w.chatSessionIds().mapNotNull { names[it] }
        }
    }
    val searchArchived = remember(archivedWorkspaces, searchQ) {
        if (searchQ.isEmpty()) emptyList() else matchWorkspaces(archivedWorkspaces, searchQ)
    }
    val searchSessions = remember(onlineSessions, effectiveHome, searchQ) {
        if (searchQ.isEmpty()) emptyList()
        else matchSessions(onlineSessions, searchQ) { listOf(projectLabel(it, effectiveHome)) }
    }
    val historyAnswer = dev.supermux.ui.chat.rememberFleetMessageHits(chatSearch, if (searching) searchQ else "")
    val historyHits = remember(historyAnswer, searchWorkspaces, searchSessions, useWorkspaces) {
        val shown = if (useWorkspaces) {
            searchWorkspaces.flatMap { it.chatSessionIds() + listOfNotNull(it.primarySessionId) }.toSet()
        } else searchSessions.map { it.id }.toSet()
        historyHitsByChat(historyAnswer.hits.orEmpty(), shown)
    }
    val historyNow = remember(historyAnswer) { Clock.System.now().toEpochMilliseconds() }

    fun wsRowsForScope(scopeKey: String): List<WorkspaceDto> = when (scopeKey) {
        WORKSPACE_FLAT_SCOPE -> wsFlatRows
        else -> groups.firstOrNull { it.key == scopeKey }?.workspaces.orEmpty()
    }

    fun wsScopeOf(workspaceId: String): String? {
        // The Agents are one scope of their own, in either view.
        if (workspaceId in paWorkspaceIds) return PA_GROUP_KEY
        if (!groupByProject) {
            return if (workspaceId in wsFlatIds) WORKSPACE_FLAT_SCOPE else null
        }
        return groups.firstOrNull { g ->
            g.key != PA_GROUP_KEY && g.workspaces.any { it.id == workspaceId }
        }?.key
    }

    fun finishDrag() {
        if (useWorkspaces) {
            wsDragState.finish(commit = true)?.let { move ->
                onReorder(move.orderedIds)
                // Drop the gesture overlay so a later server snapshot (or a failed PATCH rollback)
                // can win.
                wsWorkingOrders.remove(move.scope.key)
            }
            return
        }
        dragWorkingState.finish(commit = true)?.let { move ->
            onReorder(move.orderedIds)
            workingOrders.remove(move.scope)
        }
    }

    fun beginWorkspaceDrag(w: WorkspaceDto) {
        val scopeKey = wsScopeOf(w.id) ?: return
        val orderedIds = wsWorkingOrders[scopeKey] ?: wsRowsForScope(scopeKey).map { it.id }
        wsDragState.begin(WorkspaceReorderScope(scopeKey), orderedIds)
        openSwipeRowId = null
        haptic.perform(HapticKind.Tick)
    }

    fun beginSessionDrag(session: SessionInfo) {
        val scope = reorderScope(session, projectScoped = groupByProject)
        val orderedIds = workingOrders[scope]
            ?: reorderRows
                .filter { reorderScope(it, projectScoped = groupByProject) == scope }
                .map { it.id }
        dragWorkingState.begin(scope, orderedIds)
        openSwipeRowId = null
        haptic.perform(HapticKind.Tick)
    }

    // Shared reorder (ui/session/DragReorder.kt) — elevates the item, auto-scrolls, animates
    // neighbours. The lift is press+slop under Pointer and a long press under Touch.
    val reorderableState = rememberReorderableListState(listState) { from, to ->
        val fromKey = from.key as? String ?: return@rememberReorderableListState false
        val toKey = to.key as? String ?: return@rememberReorderableListState false
        if (useWorkspaces) {
            // Workspace rows and Agent rows move the same way, each inside its own scope.
            val fromId = workspaceRowId(fromKey) ?: return@rememberReorderableListState false
            val toId = workspaceRowId(toKey) ?: return@rememberReorderableListState false
            val scopeKey = wsScopeOf(fromId) ?: return@rememberReorderableListState false
            if (wsScopeOf(toId) != scopeKey) return@rememberReorderableListState false
            val rows = wsRowsForScope(scopeKey)
            val move = moveWorkspaceWithinScope(
                rows = rows,
                workingOrders = wsWorkingOrders,
                scopeKey = scopeKey,
                fromId = fromId,
                toId = toId,
            ) ?: return@rememberReorderableListState false
            val originalIds = wsWorkingOrders[scopeKey] ?: rows.map { it.id }
            wsDragState.beginIfIdle(move.scope, originalIds)
            // The mutation must land before onMove returns so neighbours can animate.
            wsWorkingOrders[scopeKey] = move.orderedIds
            wsDragState.move(move.orderedIds)
            return@rememberReorderableListState true
        }
        if (!fromKey.startsWith("task:") || !toKey.startsWith("task:")) {
            return@rememberReorderableListState false
        }
        val move = moveWithinScope(
            rows = reorderRows,
            workingOrders = workingOrders,
            fromId = fromKey.removePrefix("task:"),
            toId = toKey.removePrefix("task:"),
            projectScoped = groupByProject,
        ) ?: return@rememberReorderableListState false
        val originalIds = workingOrders[move.scope]
            ?: reorderRows
                .filter { reorderScope(it, projectScoped = groupByProject) == move.scope }
                .map { it.id }
        dragWorkingState.beginIfIdle(move.scope, originalIds)
        workingOrders[move.scope] = move.orderedIds
        dragWorkingState.move(move.orderedIds)
        true
    }
    LaunchedEffect(reorderableState) {
        var wasDragging = reorderableState.isAnyItemDragging
        snapshotFlow { reorderableState.isAnyItemDragging }.collect { dragging ->
            if (wasDragging && !dragging) finishDrag()
            wasDragging = dragging
        }
    }

    // ── Row callbacks ─────────────────────────────────────────────────────────────────────────
    val onOpenSwipeRowChange: (String?) -> Unit = remember { { openSwipeRowId = it } }
    val onToggleChildren: (String) -> Unit = remember {
        { id -> expandedChildren = if (id in expandedChildren) expandedChildren - id else expandedChildren + id }
    }

    fun openChild(workspaceId: String, sessionId: String) {
        val open = onOpenSession
        if (open != null) open(workspaceId, sessionId) else onOpen(sessionId)
    }

    fun openSession(s: SessionInfo) {
        when (s.sectionKey()) {
            SectionKey.DRAFT -> onOpenDraft(s.id)
            else -> onOpen(s.id)
        }
    }

    fun hostOf(model: WorkspaceRowModel): HostView? {
        if (!showRowHostBadge) return null
        val sid = if (openWorkspaceByWorkspaceId) model.primarySessionId else model.openSessionId
        return sid?.let { hostByRecord[sessionHost[it]] }
    }

    // ── List body ─────────────────────────────────────────────────────────────────────────────
    @Composable
    fun ArchivedEntry(w: WorkspaceDto, highlight: String? = null) {
        ArchivedWorkspaceRow(
            highlight = highlight,
            model = deriveArchivedWorkspaceRow(w, effectiveHome),
            active = mode == SessionListMode.Workspaces && w.id == archivedActiveId,
            // Desktop selects the archived workspace into its own read-only overlay; Android
            // opens its transcript through the resolved chat session.
            onSelect = {
                if (mode == SessionListMode.Workspaces) {
                    onSelectArchived(w.id)
                } else {
                    resolveWorkspaceOpenSessionId(w)?.let(onOpen)
                }
            },
            onRestore = { actions.restoreWorkspace(w.id) },
        )
    }

    @Composable
    fun LazyItemScope.WorkspaceEntry(
        w: WorkspaceDto,
        scopeKey: String?,
        grouped: Boolean,
        first: Boolean,
        last: Boolean,
        draggable: Boolean,
        showProjectTag: Boolean,
        tagOverride: String? = null,
        highlight: String? = null,
    ) {
        val model = remember(w, sessionById, agentTyped, lastBySession, lastRead, effectiveHome, activeId) {
            deriveWorkspaceRow(
                w = w,
                sessionsById = sessionById,
                agentState = agentTyped,
                lastBySession = lastBySession,
                lastRead = lastRead,
                home = effectiveHome,
                selectedSessionId = activeId,
            )
        }
        val primary = model.primarySessionId?.let { sessionById[it] }
        val openSid = model.openSessionId
        val isActive =
            if (openWorkspaceByWorkspaceId) w.id == activeId else openSid != null && openSid == activeId
        val rowInteraction = remember { MutableInteractionSource() }
        // #149: the workspace's folder, in Finder / Explorer, when its host is this computer.
        val folderEntry = dev.supermux.ui.platform.rememberOpenFolder(model.primarySessionId ?: openSid, w.workdir)
            ?.let { RowContextMenuEntry(it.label, it.open) }
        val body: @Composable (Boolean, Modifier) -> Unit = { isDragging, dragModifier ->
            Column(Modifier.fillMaxWidth()) {
                WorkspaceRow(
                    model = model,
                    active = isActive,
                    preview = model.primarySessionId?.let { lastBySession[it] },
                    sessionStatus = primary?.status,
                    projectTag = if (tagOverride != null) {
                        tagOverride
                    } else if (!showProjectTag) {
                        null
                    } else {
                        projectLabel(
                            primary ?: SessionInfo(
                                id = w.id, name = w.name, workdir = w.workdir, agent = "claude",
                                repo_root = w.repoRoot,
                            ),
                            effectiveHome,
                        )
                    },
                    dropHover = tabDragState?.hoverWorkspaceId == w.id,
                    onRowBounds = tabDragState?.let { d -> { bounds -> d.registerWorkspace(w.id, bounds) } },
                    host = hostOf(model),
                    mute = primary?.mute == true,
                    notify = model.primarySessionId?.let { dev.supermux.ui.notify.NotifyTarget(it, agent = primary?.role == "personal_assistant") },
                    dragModifier = dragModifier,
                    interactionSource = rowInteraction,
                    isDragging = isDragging,
                    onClick = {
                        if (selecting) {
                            selectedWorkspaceIds = toggleWorkspaceSelection(selectedWorkspaceIds, w.id)
                        } else if (openWorkspaceByWorkspaceId) {
                            onOpen(w.id)
                        } else {
                            openSid?.let(onOpen)
                        }
                    },
                    onMarkRead = { actions.markRead(batchMarkReadSessionIds(listOf(w), setOf(w.id))) },
                    onSelect = {
                        selecting = true
                        selectedWorkspaceIds = selectedWorkspaceIds + w.id
                    },
                    selecting = selecting,
                    selected = w.id in selectedWorkspaceIds,
                    highlight = highlight,
                    folder = folderEntry,
                    onRename = { renameWorkspaceTarget = w; renameText = w.name },
                    onNewChat = { onNewChatInWorkspace(w) },
                    onKill = { archiveWorkspaceTarget = w },
                    onToggleMute = {
                        val sid = model.primarySessionId ?: return@WorkspaceRow
                        onMute(sid, !(primary?.mute ?: false))
                    },
                )
                // A multi-agent workspace lists its chats inline underneath the row.
                if (model.multiAgent) {
                    Column(
                        Modifier
                            .testTag(WorkspaceListTestIds.children(w.id))
                            .fillMaxWidth()
                            .padding(start = 20.dp, end = 8.dp),
                    ) {
                        for (child in model.children) {
                            WorkspaceChildRow(
                                name = names[child.sessionId] ?: child.sessionId,
                                working = agentTyped[child.sessionId]?.busy == true,
                                unread = sessionListShowsUnread(
                                    active = child.sessionId == activeId,
                                    working = agentTyped[child.sessionId]?.busy == true,
                                    lastMessageTs = lastBySession[child.sessionId]?.ts,
                                    lastReadAt = lastRead[child.sessionId],
                                ),
                                advice = sessionById[child.sessionId]?.compactAdvice != null,
                                onClick = { openChild(w.id, child.sessionId) },
                            )
                        }
                    }
                }
            }
        }
        if (draggable && scopeKey != null && !selecting) {
            ReorderableItem(reorderableState, key = "ws:${w.id}") { isDragging ->
                body(
                    isDragging,
                    Modifier.reorderDragHandle(
                        interactionSource = rowInteraction,
                        onDragStarted = { beginWorkspaceDrag(w) },
                        onDragStopped = { finishDrag() },
                    ),
                )
            }
        } else {
            body(false, Modifier)
        }
    }

    // Same rule as each row's own dot: sessionListShowsUnread. Shared by the project headers'
    // unread counts and the offscreen unread pills.
    fun sessionUnread(sid: String) = sessionListShowsUnread(
        active = sid == activeId,
        working = agentState[sid]?.busy == true,
        lastMessageTs = lastBySession[sid]?.ts,
        lastReadAt = lastRead[sid],
    )
    // The open workspace is being read, even when its row has scrolled away.
    fun workspaceUnread(w: WorkspaceDto) =
        !(openWorkspaceByWorkspaceId && w.id == activeId) && w.chatSessionIds().any(::sessionUnread)

    // A project-group header: pinned while its rows scroll under it on the phone (the newest
    // pinned header replaces the one above it, the section header included), a plain row elsewhere.
    fun LazyListScope.groupHeader(key: String, content: @Composable () -> Unit) {
        if (scrollingChrome) {
            stickyHeader(key = key) {
                Box(Modifier.fillMaxWidth().background(cs.surfaceContainerHigh)) { content() }
            }
        } else item(key = key) { content() }
    }

    // Agents are never suspended, so "asleep" means quiet (agentDozing). No polling: each Agent's
    // moment of dozing off is known (last message + AGENT_DOZE_AFTER_MS), so the clock only moves
    // when the next one comes due; a new message reschedules it.
    var agentClock by remember { mutableLongStateOf(Clock.System.now().toEpochMilliseconds()) }
    val nextAgentDoze = groups.firstOrNull { it.key == PA_GROUP_KEY }?.workspaces.orEmpty()
        .mapNotNull { w -> (w.primarySessionId ?: w.chatSessionIds().firstOrNull())?.let { parseChatTs(lastBySession[it]?.ts) } }
        .map { it + AGENT_DOZE_AFTER_MS }
        .filter { it > agentClock }
        .minOrNull()
    LaunchedEffect(nextAgentDoze) {
        val at = nextAgentDoze ?: return@LaunchedEffect
        delay((at - Clock.System.now().toEpochMilliseconds()).coerceAtLeast(0))
        agentClock = Clock.System.now().toEpochMilliseconds()
    }
    fun agentEntry(w: WorkspaceDto): AgentEntry {
        val sid = w.primarySessionId ?: w.chatSessionIds().firstOrNull()
        val s = sid?.let { sessionById[it] }
        val working = sid != null && agentTyped[sid]?.busy == true
        return AgentEntry(
            id = w.id,
            name = s?.name?.takeIf { it.isNotBlank() } ?: w.name,
            working = working,
            unread = !working && workspaceUnread(w),
            active = if (openWorkspaceByWorkspaceId) w.id == activeId else sid != null && sid == activeId,
            online = s?.status == null || s.status == "active",
            muted = s?.mute == true,
            notifyOff = sid != null && notifyCtl?.item(dev.supermux.ui.notify.NotifyTarget(sid, agent = true))?.effective == dev.supermux.proto.NotifyLevel.Off,
            preview = sid?.let { lastBySession[it] },
            dozing = !working && !workspaceUnread(w) && agentDozing(sid?.let { lastBySession[it]?.ts }, agentClock),
            rig = sid?.let { agentAvatars[it] },
            sessionId = sid,
            limitWait = s?.limitWait,
        )
    }
    fun openAgent(w: WorkspaceDto) {
        if (openWorkspaceByWorkspaceId) onOpen(w.id)
        else (w.primarySessionId ?: w.chatSessionIds().firstOrNull())?.let(onOpen)
    }
    val agentRenameWord = localized(Str.sessions_agents_rename)
    val agentCharacterWord = localized(Str.sessions_agents_change_character)
    val agentDefaultWord = localized(Str.sessions_agents_make_default)
    val muteWord = localized(Str.shell_mute)
    val unmuteWord = localized(Str.shell_unmute)
    val notifyWord = localized(Str.notify_menu_ellipsis)
    val markReadWord = localized(Str.sessions_row_mark_read)
    val agentArchiveWord = localized(Str.sessions_agents_archive)
    fun agentContextEntries(w: WorkspaceDto): List<RowContextMenuEntry> {
        val sid = w.primarySessionId ?: w.chatSessionIds().firstOrNull()
        val s = sid?.let { sessionById[it] }
        val muted = s?.mute == true
        val name = s?.name?.takeIf { it.isNotBlank() } ?: w.name
        val a = agentsActions
        return buildList {
            if (a != null && sid != null) {
                add(RowContextMenuEntry(agentRenameWord) { agentDialog = AgentDialog.Rename(sid, name) })
                add(RowContextMenuEntry(agentCharacterWord) { agentDialog = AgentDialog.Character(sid, name) })
                if (s?.isDefault != true) {
                    add(RowContextMenuEntry(agentDefaultWord) { listScope.launch { a.setDefault(sid) } })
                }
            }
            if (sid != null) {
                // #163: Notifications where the broker has them, else Mute as before.
                val target = dev.supermux.ui.notify.NotifyTarget(sid, agent = true)
                if (notifyCtl?.item(target) != null) add(RowContextMenuEntry.notifications(notifyWord, target))
                else add(RowContextMenuEntry(if (muted) unmuteWord else muteWord) { onMute(sid, !muted) })
            }
            if (workspaceUnread(w)) {
                add(RowContextMenuEntry(markReadWord) { actions.markRead(batchMarkReadSessionIds(listOf(w), setOf(w.id))) })
            }
            if (a != null && sid != null) add(RowContextMenuEntry(agentArchiveWord) { agentDialog = AgentDialog.Archive(sid, name) })
        }
    }

    fun LazyListScope.workspaceBody() {
        if (groups.isEmpty() && archivedWorkspaces.isEmpty() && mode == SessionListMode.Workspaces) {
            item(key = "empty_hint") {
                Text(
                    localized(Str.sessions_list_no_workspaces),
                    color = cs.onSurfaceVariant,
                    fontSize = 12.sp,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = Space.md, vertical = Space.md),
                )
            }
            return
        }
        val pas = groups.firstOrNull { it.key == PA_GROUP_KEY }?.workspaces.orEmpty()
        if (!groupByProject) {
            val rest = applyWorkspaceWorkingOrder(wsFlatRows, wsWorkingOrders[WORKSPACE_FLAT_SCOPE])
            if (rest.isNotEmpty()) {
                // Desktop's sidebar labels the non-PA block, and only when PAs are also listed —
                // a lone "IN PROGRESS" header over the whole flat list is noise. Android's flat
                // list never drew one, so it does not gain one here.
                    itemsIndexed(rest, key = { _, w -> "ws:${w.id}" }) { index, w ->
                    WorkspaceEntry(
                        w = w, scopeKey = WORKSPACE_FLAT_SCOPE, grouped = false,
                        first = index == 0, last = index == rest.lastIndex,
                        draggable = true, showProjectTag = true,
                    )
                }
            }
            if (mode == SessionListMode.Workspaces && draftSessions.isNotEmpty()) {
                item(key = "flat:h:draft") { SectionLabel(localized(Str.sessions_list_drafts)) }
                items(draftSessions, key = { "f:draft:${it.id}" }) { s ->
                    SessionRow(
                        s = s,
                        active = false,
                        preview = lastBySession[s.id],
                        lastReadAt = lastRead[s.id],
                        host = if (showRowHostBadge) hostByRecord[sessionHost[s.id]] else null,
                        projectTag = projectLabel(s, effectiveHome),
                        openSwipeRowId = openSwipeRowId,
                        onOpenSwipeRowChange = onOpenSwipeRowChange,
                        onClick = { openSession(s) },
                        onKill = { killTarget = s },
                    )
                }
            }
            if (mode == SessionListMode.Workspaces) {
                val flatArchived = archivedGroups.flatMap { it.workspaces }
                if (flatArchived.isNotEmpty()) {
                    item(key = "flat:archived") {
                        ArchivedFoldButton(
                            count = flatArchived.size,
                            expanded = flatArchivedExpanded,
                            onClick = { flatArchivedExpanded = !flatArchivedExpanded },
                        )
                    }
                    if (flatArchivedExpanded) {
                        items(flatArchived, key = { "f:a:${it.id}" }) { w -> ArchivedEntry(w) }
                    }
                }
            }
            return
        }
        // Group-by-project. One archived fold per live project group; archived-only paths stay
        // hidden (groupWorkspaces drops them) — no orphan stack under the list.
        // Status view: what wants you floats above the projects, across all of them.
        val inboxPulled = mutableSetOf<String>()
        if (byStatus) {
            val all = groups.filter { it.key != PA_GROUP_KEY }.flatMap { g ->
                val label = g.projectRef()?.project?.name ?: pathLeaf(g.label)
                g.workspaces.map { it to label }
            }
            // One "Active" section for working and unread alike, in list order: a session that
            // finishes (working -> unread) stays put instead of hopping between two sections.
            fun isWorking(w: WorkspaceDto) = workspaceActivity(w, agentTyped) == WorkspaceActivity.WORKING
            val rows = all.filter { (w, _) -> isWorking(w) || workspaceUnread(w) }
            if (rows.isNotEmpty()) {
                item(key = "inbox:h:active") { StatusSectionLabel(localized(Str.sessions_list_active), rows.size, accent = true) }
                itemsIndexed(rows, key = { _, r -> "ws:${r.first.id}" }) { index, (w, label) ->
                    WorkspaceEntry(
                        w = w, scopeKey = null, grouped = false,
                        first = index == 0, last = index == rows.lastIndex,
                        draggable = false, showProjectTag = false, tagOverride = label,
                    )
                }
                rows.forEach { inboxPulled += it.first.id }
            }
            item(key = "inbox:h:rest") { StatusSectionLabel(localized(Str.sessions_list_everything_else), null) }
        }
        groups.forEach { g ->
            if (g.key == PA_GROUP_KEY) return@forEach
            val isCollapsed = collapsedPaths.contains(g.key)
            val canDrag = g.key != PA_GROUP_KEY
            val ordered = applyWorkspaceWorkingOrder(
                g.workspaces,
                if (canDrag) wsWorkingOrders[g.key] else null,
            ).filter { it.id !in inboxPulled }
            if (byStatus && ordered.isEmpty() && g.workspaces.isNotEmpty()) return@forEach
            val ref = g.projectRef()
            groupHeader(key = "h:${g.key}") {
                GroupHeaderRow {
                    PathGroupHeader(
                        g.label,
                        unreadCount = ordered.count(::workspaceUnread),
                        collapsed = isCollapsed,
                        onToggle = {
                            openSwipeRowId = null
                            setCollapsedPaths(
                                if (isCollapsed) collapsedPaths - g.key else collapsedPaths + g.key,
                            )
                        },
                        fullLabel = ref != null,
                        workspaceCount = ordered.size,
                        leading = ref?.takeIf { it.project.imageId != null }?.let { r ->
                            {
                                // The folder's own slot and size, so nothing jumps while it loads.
                                ProjectImage(r, cachedProjectImage, size = 14.dp) {
                                    Icon(
                                        Icons.Outlined.Folder,
                                        contentDescription = null,
                                        tint = cs.onSurfaceVariant.copy(alpha = 0.7f),
                                        modifier = Modifier.size(14.dp),
                                    )
                                }
                            }
                        },
                        trailing = ref?.let { r ->
                            {
                                // Only the rendered project groups count as neighbours.
                                val up = reorderedProjectIds(projects, r, -1, renderedProjectIds[r.hostId])
                                val down = reorderedProjectIds(projects, r, +1, renderedProjectIds[r.hostId])
                                ProjectHeaderMenu(
                                    groupKey = g.key,
                                    label = g.label,
                                    onSettings = { onProjectSettings(r) },
                                    onMoveUp = up?.let { ids -> { onReorderProjects(r.hostId, ids) } },
                                    onMoveDown = down?.let { ids -> { onReorderProjects(r.hostId, ids) } },
                                )
                            }
                        },
                    )
                }
            }
            if (isCollapsed) return@forEach
            if (ref != null && ordered.isEmpty()) {
                item(key = "empty:${g.key}") {
                    EmptyProjectRow(g.key, onNew = { onNewWorkspaceInProject(ref) })
                }
            }
            itemsIndexed(ordered, key = { _, w -> "ws:${w.id}" }) { index, w ->
                WorkspaceEntry(
                    w = w, scopeKey = g.key, grouped = true,
                    first = index == 0, last = index == ordered.lastIndex,
                    draggable = canDrag, showProjectTag = false,
                )
            }
            if (mode != SessionListMode.Workspaces) return@forEach
            val archivedHere = if (g.key == PA_GROUP_KEY) emptyList() else archivedByPath[g.key].orEmpty()
            if (archivedHere.isNotEmpty()) {
                item(key = "archived:${g.key}") {
                    val open = archivedExpanded.contains(g.key)
                    ArchivedFoldButton(
                        count = archivedHere.size,
                        expanded = open,
                        onClick = {
                            archivedExpanded =
                                if (open) archivedExpanded - g.key else archivedExpanded + g.key
                        },
                    )
                }
                if (archivedExpanded.contains(g.key)) {
                    items(archivedHere, key = { "a:${it.id}" }) { w -> ArchivedEntry(w) }
                }
            }
        }
        if (mode == SessionListMode.Workspaces && groups.isEmpty()) {
            val allArchived = archivedGroups.flatMap { it.workspaces }
            if (allArchived.isNotEmpty()) {
                item(key = "archived:all") {
                    ArchivedFoldButton(
                        count = allArchived.size,
                        expanded = flatArchivedExpanded,
                        onClick = { flatArchivedExpanded = !flatArchivedExpanded },
                    )
                }
                if (flatArchivedExpanded) {
                    items(allArchived, key = { "a:all:${it.id}" }) { w -> ArchivedEntry(w) }
                }
            }
        }
    }

    fun LazyListScope.sessionBody() {
        if (!groupByProject) {
            // PA pin (web flat list) — not part of task sections. User sortOrder only; new
            // messages must not reshuffle.
            val pas = sessionsByUserOrder(onlineSessions.filter { it.role == "personal_assistant" })
            if (pas.isNotEmpty()) {
                item(key = "flat:pa_hdr") { SectionLabel(localized(Str.sessions_agents_title)) }
                items(pas, key = { "flat:pa:${it.id}" }) { s ->
                    SessionRow(
                        s = s,
                        active = s.id == activeId,
                        preview = lastBySession[s.id],
                        lastReadAt = lastRead[s.id],
                        working = agentState[s.id]?.busy == true,
                        bgOpen = agentState[s.id]?.bgOpen ?: 0,
                        runningAgents = runningAgents[s.id] ?: 0,
                        host = if (showRowHostBadge) hostByRecord[sessionHost[s.id]] else null,
                        openSwipeRowId = openSwipeRowId,
                        onOpenSwipeRowChange = onOpenSwipeRowChange,
                        onClick = { openSession(s) },
                        onRename = { renameTarget = s; renameText = s.name },
                        onKill = { killTarget = s },
                        onToggleMute = { onMute(s.id, !(s.mute ?: false)) },
                    )
                }
            }
            baseFlatSections.forEach { base ->
                val section = base.copy(
                    sessions = applyWorkingOrders(
                        rows = base.sessions,
                        workingOrders = workingOrders,
                        projectScoped = false,
                    ),
                )
                if (section.key == SectionKey.SETTLED) {
                    item(key = "flat:settled_toggle") {
                        QuietSettledToggle(
                            count = section.sessions.size,
                            expanded = flatSettledExpanded,
                            onToggle = { flatSettledExpanded = !flatSettledExpanded },
                        )
                    }
                    if (flatSettledExpanded) {
                        items(section.sessions, key = { "flat:${it.id}" }) { s ->
                            SessionRow(
                                s = s,
                                active = s.id == activeId,
                                preview = lastBySession[s.id],
                                lastReadAt = lastRead[s.id],
                                working = agentState[s.id]?.busy == true,
                                bgOpen = agentState[s.id]?.bgOpen ?: 0,
                                runningAgents = runningAgents[s.id] ?: 0,
                                host = if (showRowHostBadge) hostByRecord[sessionHost[s.id]] else null,
                                projectTag = projectLabel(s, effectiveHome),
                                openSwipeRowId = openSwipeRowId,
                                onOpenSwipeRowChange = onOpenSwipeRowChange,
                                onClick = { openSession(s) },
                                onRename = { renameTarget = s; renameText = s.name },
                                onKill = { killTarget = s },
                                onToggleMute = { onMute(s.id, !(s.mute ?: false)) },
                                onResume = { onResume(s.id) },
                            )
                        }
                    }
                } else {
                    item(key = "flat:hdr:${section.key}") { SectionLabel(localized(if (section.key == SectionKey.DRAFT) Str.sessions_list_drafts else Str.sessions_list_in_progress)) }
                    items(section.sessions, key = { "task:${it.id}" }) { s ->
                        ReorderableItem(reorderableState, key = "task:${s.id}") { isDragging ->
                            // Whole-row long-press on the swipe shell (parent of the Surface click).
                            // A shared interactionSource keeps click + long-press from fighting;
                            // swipe is disabled while isDragging.
                            val rowInteraction = remember { MutableInteractionSource() }
                            SessionRow(
                                s = s,
                                active = s.id == activeId,
                                preview = lastBySession[s.id],
                                lastReadAt = lastRead[s.id],
                                working = agentState[s.id]?.busy == true,
                                bgOpen = agentState[s.id]?.bgOpen ?: 0,
                                runningAgents = runningAgents[s.id] ?: 0,
                                host = if (showRowHostBadge) hostByRecord[sessionHost[s.id]] else null,
                                projectTag = projectLabel(s, effectiveHome),
                                isDragging = isDragging,
                                interactionSource = rowInteraction,
                                openSwipeRowId = openSwipeRowId,
                                onOpenSwipeRowChange = onOpenSwipeRowChange,
                                dragModifier = Modifier.reorderDragHandle(
                                    interactionSource = rowInteraction,
                                    onDragStarted = { beginSessionDrag(s) },
                                    onDragStopped = { finishDrag() },
                                ),
                                onClick = { openSession(s) },
                                onRename = { renameTarget = s; renameText = s.name },
                                onKill = { killTarget = s },
                                onToggleMute = { onMute(s.id, !(s.mute ?: false)) },
                                onResume = { onResume(s.id) },
                            )
                        }
                    }
                }
            }
            return
        }
        // Grouped rows stay visually joined, but each row is a top-level lazy item so the reorder
        // engine can move it and auto-scroll exactly as it does in flat mode.
        sessionGroups.forEach { g ->
            val isCollapsed = collapsedPaths.contains(g.workdir)
            val isPaGroup = g.workdir == PA_GROUP_KEY
            val openRows = if (isPaGroup) {
                g.sessions
            } else {
                g.sections
                    .filter { it.key != SectionKey.SETTLED }
                    .flatMap { applyWorkingOrders(it.sessions, workingOrders) }
            }
            val settledRows = g.sections.firstOrNull { it.key == SectionKey.SETTLED }?.sessions.orEmpty()
            val settledOpen = settledExpanded.contains(g.workdir)

            groupHeader(key = "group:header:${g.workdir}") {
                GroupHeaderRow {
                    PathGroupHeader(
                        label = if (isPaGroup) localized(Str.sessions_agents_title) else g.label,
                        unreadCount = g.allSessions().count { sessionUnread(it.id) },
                        collapsed = isCollapsed,
                        onToggle = {
                            openSwipeRowId = null
                            setCollapsedPaths(
                                if (isCollapsed) collapsedPaths - g.workdir else collapsedPaths + g.workdir,
                            )
                        },
                    )
                }
            }
            if (isCollapsed) return@forEach
            if (isPaGroup) {
                itemsIndexed(openRows, key = { _, s -> "group:pa:${s.id}" }) { index, s ->
                    val isActive = s.id == activeId
                    SessionRow(
                        s = s,
                        active = isActive,
                        preview = lastBySession[s.id],
                        lastReadAt = lastRead[s.id],
                        working = agentState[s.id]?.busy == true,
                        bgOpen = agentState[s.id]?.bgOpen ?: 0,
                        runningAgents = runningAgents[s.id] ?: 0,
                        host = if (showRowHostBadge) hostByRecord[sessionHost[s.id]] else null,
                        openSwipeRowId = openSwipeRowId,
                        onOpenSwipeRowChange = onOpenSwipeRowChange,
                        rowShape = groupedRowShape(index == 0, index == openRows.lastIndex),
                        outerPadding = PaddingValues(horizontal = 12.dp),
                        rowColor = if (isActive) cs.surfaceContainer else cs.surfaceContainerLow,
                        onClick = { openSession(s) },
                        onRename = { renameTarget = s; renameText = s.name },
                        onKill = { killTarget = s },
                        onToggleMute = { onMute(s.id, !(s.mute ?: false)) },
                    )
                }
            } else {
                itemsIndexed(openRows, key = { _, s -> "task:${s.id}" }) { index, s ->
                    ReorderableItem(reorderableState, key = "task:${s.id}") { isDragging ->
                        val rowInteraction = remember { MutableInteractionSource() }
                        val isActive = s.id == activeId
                        SessionRow(
                            s = s,
                            active = isActive,
                            preview = lastBySession[s.id],
                            lastReadAt = lastRead[s.id],
                            working = agentState[s.id]?.busy == true,
                            bgOpen = agentState[s.id]?.bgOpen ?: 0,
                            runningAgents = runningAgents[s.id] ?: 0,
                            host = if (showRowHostBadge) hostByRecord[sessionHost[s.id]] else null,
                            openSwipeRowId = openSwipeRowId,
                            onOpenSwipeRowChange = onOpenSwipeRowChange,
                            isDragging = isDragging,
                            interactionSource = rowInteraction,
                            dragModifier = Modifier.reorderDragHandle(
                                interactionSource = rowInteraction,
                                onDragStarted = { beginSessionDrag(s) },
                                onDragStopped = { finishDrag() },
                            ),
                            rowShape = groupedRowShape(
                                first = index == 0,
                                last = index == openRows.lastIndex && settledRows.isEmpty(),
                            ),
                            outerPadding = PaddingValues(horizontal = 12.dp),
                            rowColor = if (isActive) cs.surfaceContainer else cs.surfaceContainerLow,
                            onClick = { openSession(s) },
                            onRename = { renameTarget = s; renameText = s.name },
                            onKill = { killTarget = s },
                            onToggleMute = { onMute(s.id, !(s.mute ?: false)) },
                            onResume = { onResume(s.id) },
                        )
                    }
                }
            }
            if (settledRows.isNotEmpty()) {
                item(key = "group:settled-toggle:${g.workdir}") {
                    Surface(
                        shape = groupedRowShape(first = openRows.isEmpty(), last = !settledOpen),
                        color = cs.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                    ) {
                        QuietSettledToggle(
                            count = settledRows.size,
                            expanded = settledOpen,
                            onToggle = {
                                openSwipeRowId = null
                                settledExpanded = if (settledOpen) {
                                    settledExpanded - g.workdir
                                } else {
                                    settledExpanded + g.workdir
                                }
                            },
                            inCard = true,
                        )
                    }
                }
                if (settledOpen) {
                    itemsIndexed(settledRows, key = { _, s -> "group:settled:${s.id}" }) { index, s ->
                        val isActive = s.id == activeId
                        SessionRow(
                            s = s,
                            active = isActive,
                            preview = lastBySession[s.id],
                            lastReadAt = lastRead[s.id],
                            working = false,
                            host = if (showRowHostBadge) hostByRecord[sessionHost[s.id]] else null,
                            openSwipeRowId = openSwipeRowId,
                            onOpenSwipeRowChange = onOpenSwipeRowChange,
                            rowShape = groupedRowShape(false, index == settledRows.lastIndex),
                            outerPadding = PaddingValues(horizontal = 12.dp),
                            rowColor = if (isActive) cs.surfaceContainer else cs.surfaceContainerLow,
                            onClick = { openSession(s) },
                            onResume = { onResume(s.id) },
                            onKill = { killTarget = s },
                        )
                    }
                }
            }
        }
    }

    fun LazyListScope.body() {
        if (useWorkspaces) workspaceBody() else sessionBody()

        // Offline hosts (spec §5): a greyed group per unreachable host with its last-seen and its
        // cached sessions (rendered dimmed). Skipped entirely in single-host mode.
        offlineGroups.forEach { (host, cached) ->
            item(key = "offline:${host.recordId}") { OfflineHostHeader(host, onAddHost) }
            items(cached, key = { "off:${it.id.ifEmpty { it.name }}" }) { s ->
                Box(Modifier.graphicsLayer { alpha = 0.55f }) {
                    SessionRow(
                        s = s,
                        active = false,
                        preview = lastBySession[s.id],
                        lastReadAt = lastRead[s.id],
                        host = if (showRowHostBadge) hostByRecord[host.recordId] else null,
                        openSwipeRowId = openSwipeRowId,
                        onOpenSwipeRowChange = onOpenSwipeRowChange,
                        onClick = { onOpen(s.id) },
                        onRename = { renameTarget = s; renameText = s.name },
                        onKill = { killTarget = s },
                        onToggleMute = { onMute(s.id, !(s.mute ?: false)) },
                    )
                }
            }
        }
        if (mode == SessionListMode.Fleet && sessionListShowsArchivedWorkspaceFold(archivedWorkspaces)) {
            item(key = "archived_fold") {
                ArchivedFoldButton(
                    count = archivedWorkspaces.size,
                    expanded = archivedFoldOpen,
                    onClick = { archivedFoldOpen = !archivedFoldOpen },
                )
            }
            if (archivedFoldOpen) {
                archivedGroups.forEach { g ->
                    item(key = "arch:hdr:${g.key}") {
                        // A persistent project keeps its ⋮ → settings here too: an archived-only
                        // project has no live header to reach them from.
                        val ref = g.projectRef()
                        ArchivedGroupLabel(
                            g.label,
                            trailing = ref?.let { r ->
                                {
                                    ProjectHeaderMenu(
                                        groupKey = g.key,
                                        label = g.label,
                                        onSettings = { onProjectSettings(r) },
                                        onMoveUp = null,
                                        onMoveDown = null,
                                    )
                                }
                            },
                        )
                    }
                    items(g.workspaces, key = { "arch:${it.id}" }) { w -> ArchivedEntry(w) }
                }
            }
        }
        item(key = "bottom_spacer") { Spacer(Modifier.height(Space.lg)) }
    }

    // ── Offscreen unread pills ────────────────────────────────────────────────────────────────
    // Row keys of every unread row this list can emit (session rows use several key prefixes, one
    // per section; workspace rows two); muted sessions are left out. A COLLAPSED project emits no
    // rows, so its header stands in for them — the pill still counts it, and a tap expands it (see
    // scrollToUnread).
    // Row key → dismissal token (key + newest unread message ts): a pill dismissed on this state
    // comes back once the row gets another message.
    val unreadRowTokens: Map<String, String> = remember(
        useWorkspaces, visibleWorkspaces, visibleSessions, lastBySession, lastRead, agentState, activeId,
        groups, sessionGroups, collapsedPaths, sessionById,
    ) {
        // A muted session still shows its dot, but never pulls the pills toward it.
        fun pillUnread(sid: String) = sessionUnread(sid) && sessionById[sid]?.mute != true
        fun pillWorkspaceUnread(w: WorkspaceDto) =
            !(openWorkspaceByWorkspaceId && w.id == activeId) && w.chatSessionIds().any(::pillUnread)
        fun token(key: String, sids: List<String>) =
            "$key@" + sids.filter(::pillUnread).maxOf { lastBySession[it]?.ts.orEmpty() }
        if (useWorkspaces) {
            val rows = visibleWorkspaces.filter(::pillWorkspaceUnread).flatMap { w ->
                listOf("ws:${w.id}", "flat:pa:${w.id}").map { it to token(it, w.chatSessionIds()) }
            }
            val headers = groups.filter { it.key in collapsedPaths }.mapNotNull { g ->
                val sids = g.workspaces.filter(::pillWorkspaceUnread).flatMap { it.chatSessionIds() }
                if (sids.isEmpty()) null else "h:${g.key}".let { it to token(it, sids) }
            }
            rows + headers
        } else {
            val rows = visibleSessions.filter { pillUnread(it.id) }.flatMap { s ->
                UNREAD_SESSION_KEY_PREFIXES.map { p -> (p + s.id).let { it to token(it, listOf(s.id)) } }
            }
            val headers = sessionGroups.filter { it.workdir in collapsedPaths }.mapNotNull { g ->
                val sids = g.allSessions().map { it.id }.filter(::pillUnread)
                if (sids.isEmpty()) null else "group:header:${g.workdir}".let { it to token(it, sids) }
            }
            rows + headers
        }.toMap()
    }
    // ── Chrome pieces ─────────────────────────────────────────────────────────────────────────
    // Every row the search lists, in list order: its lazy key and what clicking it does. ↑/↓ walk
    // this, Enter runs the one under the cursor.
    val searchResults: List<Pair<String, () -> Unit>> = if (!searching) emptyList() else buildList {
        if (useWorkspaces) {
            searchWorkspaces.forEach { w ->
                add("search:ws:${w.id}" to {
                    if (openWorkspaceByWorkspaceId) onOpen(w.id) else resolveWorkspaceOpenSessionId(w)?.let(onOpen)
                    Unit
                })
            }
            searchArchived.forEach { w ->
                add("search:a:${w.id}" to {
                    if (mode == SessionListMode.Workspaces) onSelectArchived(w.id)
                    else resolveWorkspaceOpenSessionId(w)?.let(onOpen)
                    Unit
                })
            }
        } else {
            searchSessions.forEach { s -> add("search:s:${s.id}" to { openSession(s) }) }
        }
        if (chatSearch != null && historyAnswer.hits != null) {
            historyHits.forEach { hit -> add("search:hit:${hit.session_id}" to { chatSearch.open(hit, searchQ) }) }
        }
    }
    val cursorKey = searchResults.getOrNull(searchCursor.coerceIn(0, maxOf(searchResults.lastIndex, 0)))?.first
    fun moveSearchCursor(by: Int) {
        if (searchResults.isEmpty()) return
        searchCursor = (searchCursor + by).coerceIn(0, searchResults.lastIndex)
    }
    fun openSearchCursor() {
        searchResults.firstOrNull { it.first == cursorKey }?.second?.invoke()
    }
    /** A search result row, tinted while the ↑/↓ cursor is on it. */
    @Composable
    fun SearchResultItem(key: String, content: @Composable () -> Unit) {
        Box(Modifier.searchCursor(key == cursorKey, cs.primary.copy(alpha = 0.10f))) { content() }
    }

    fun LazyListScope.searchStatus(key: String, text: StringKey) {
        item(key = key) {
            Text(
                localized(text),
                color = cs.onSurfaceVariant,
                fontSize = 12.sp,
                modifier = Modifier.fillMaxWidth().padding(horizontal = Space.md, vertical = Space.sm)
                    .testTag(SidebarSearchTestIds.STATUS),
            )
        }
    }

    fun LazyListScope.searchBody() {
        val nameMatches = if (useWorkspaces) searchWorkspaces.size + searchArchived.size else searchSessions.size
        if (useWorkspaces) {
            if (searchWorkspaces.isNotEmpty()) {
                item(key = "search:h:ws") { SectionLabel(localized(Str.sessions_list_workspaces)) }
                itemsIndexed(searchWorkspaces, key = { _, w -> "search:ws:${w.id}" }) { index, w ->
                    SearchResultItem("search:ws:${w.id}") {
                        WorkspaceEntry(
                            w = w, scopeKey = null, grouped = false,
                            first = index == 0, last = index == searchWorkspaces.lastIndex,
                            draggable = false, showProjectTag = false, tagOverride = wsProjectLabel[w.id],
                            highlight = searchQ,
                        )
                    }
                }
            }
            if (searchArchived.isNotEmpty()) {
                item(key = "search:h:archived") { SectionLabel(localized(Str.sessions_row_archived)) }
                items(searchArchived, key = { "search:a:${it.id}" }) { w ->
                    SearchResultItem("search:a:${w.id}") { ArchivedEntry(w, highlight = searchQ) }
                }
            }
        } else if (searchSessions.isNotEmpty()) {
            item(key = "search:h:sessions") { SectionLabel(localized(Str.sessions_list_sessions)) }
            items(searchSessions, key = { "search:s:${it.id}" }) { s ->
                SearchResultItem("search:s:${s.id}") {
                    SessionRow(
                        s = s,
                        active = s.id == activeId,
                        preview = lastBySession[s.id],
                        lastReadAt = lastRead[s.id],
                        working = agentState[s.id]?.busy == true,
                        bgOpen = agentState[s.id]?.bgOpen ?: 0,
                        runningAgents = runningAgents[s.id] ?: 0,
                        host = if (showRowHostBadge) hostByRecord[sessionHost[s.id]] else null,
                        projectTag = projectLabel(s, effectiveHome),
                        openSwipeRowId = openSwipeRowId,
                        onOpenSwipeRowChange = onOpenSwipeRowChange,
                        onClick = { openSession(s) },
                        onRename = { renameTarget = s; renameText = s.name },
                        onKill = { killTarget = s },
                        onToggleMute = { onMute(s.id, !(s.mute ?: false)) },
                    )
                }
            }
        }
        if (chatSearch == null) {
            if (nameMatches == 0) searchStatus("search:none", Str.sessions_list_no_matches)
            return
        }
        // History second: chats whose messages mention it, past the ones the names surfaced.
        item(key = "search:h:history") { SectionLabel(localized(Str.sessions_list_in_chat_history)) }
        when {
            historyAnswer.failed -> searchStatus("search:history_status", Str.sessions_list_history_failed)
            historyAnswer.hits == null -> searchStatus("search:history_status", Str.sessions_list_history_searching)
            historyHits.isEmpty() -> searchStatus(
                "search:history_status",
                if (nameMatches == 0) Str.sessions_list_no_matches else Str.sessions_list_history_none,
            )
            else -> items(historyHits, key = { "search:hit:${it.session_id}" }) { hit ->
                SearchResultItem("search:hit:${hit.session_id}") {
                    dev.supermux.ui.chat.ChatSearchHitRow(hit, searchQ, historyNow) { chatSearch.open(hit, searchQ) }
                }
            }
        }
    }

    // The frame's four pieces above the list (logo title, new-session card, notices, section
    // header). Wide hosts paint them as a fixed column above the LazyColumn; a phone puts them IN
    // the list so they scroll away with it, pins the section header, and lifts a FAB once the
    // new-session card is gone (see scrollingChrome).
    val logoBar: @Composable () -> Unit = {
        Row(
            Modifier.fillMaxWidth().height(56.dp).testTag("session_list_logo_bar"),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(Res.drawable.mux_logo),
                contentDescription = localized(Str.sessions_list_logo),
                tint = cs.onSurface,
                modifier = Modifier.size(22.dp),
            )
            Spacer(Modifier.width(Space.sm))
            Text("supermux", color = cs.onSurface, style = MaterialTheme.typography.titleMedium) // i18n-ok: brand
        }
    }
    // Agents are always on, so they get their own zone at the very top — above the Workspaces
    // header. They are not a project and never get a project header, but they sort like workspace
    // rows: the same drag and the same saved order, in a scope of their own (PA_GROUP_KEY).
    val agentWorkspaces = groups.firstOrNull { it.key == PA_GROUP_KEY }?.workspaces.orEmpty()
    fun LazyListScope.agentsItems() {
        // With Agent actions the zone always shows: its "+" creates the first Agent and its
        // Archived fold brings one back even when none is live.
        // Hidden while selecting, so that bar sits at the top of the list. (Search instead scrolls
        // the zone out of view — see openedSearchFrom — so no row is re-placed under it.)
        if (!useWorkspaces || (agentWorkspaces.isEmpty() && agentsActions == null) || selecting) return
        agentsZone(
            // A drag in progress shows live, as in a project group.
            agents = applyWorkspaceWorkingOrder(agentWorkspaces, wsWorkingOrders[PA_GROUP_KEY]).map(::agentEntry),
            reorder = reorderableState,
            onDragStarted = { a -> agentWorkspaces.firstOrNull { it.id == a.id }?.let(::beginWorkspaceDrag) },
            onDragStopped = ::finishDrag,
            onOpen = { a -> openAgent(agentWorkspaces.first { it.id == a.id }) },
            contextEntries = { a -> agentContextEntries(agentWorkspaces.first { it.id == a.id }) },
            onNewAgent = agentsActions?.let { { agentDialog = AgentDialog.Create } },
            archiveActions = agentsActions,
            archived = archivedAgents,
            avatars = agentAvatars,
        )
    }
    // #143: sessions blocked on the user, on top of everything else, until answered.
    fun LazyListScope.needsYouItems() {
        if (selecting || searching) return
        val rows: List<Pair<String, String>> = if (useWorkspaces) {
            needsYou.mapNotNull { w ->
                val sid = (listOfNotNull(w.primarySessionId) + w.chatSessionIds()).firstOrNull { it in waiting } ?: return@mapNotNull null
                w.id to sid
            }
        } else {
            visibleSessions.filter { it.id in waiting }.map { it.id to it.id }
        }
        if (rows.isEmpty()) return
        item(key = "needs-you:h") { NeedsYouLabel(rows.size) }
        items(rows, key = { "needs-you:${it.first}" }) { (rowId, sid) ->
            val workspace = needsYou.firstOrNull { it.id == rowId }
            val name = workspace?.let { w ->
                sessionById[sid]?.name?.takeIf { it.isNotBlank() } ?: w.name
            } ?: sessionById[sid]?.name ?: sid
            NeedsYouRow(
                name = name,
                question = waiting[sid].orEmpty(),
                sessionId = sid,
                onClick = {
                    when {
                        workspace == null -> onOpen(sid)
                        openWorkspaceByWorkspaceId -> onOpenSession?.invoke(workspace.id, sid) ?: onOpen(workspace.id)
                        else -> onOpen(sid)
                    }
                },
            )
        }
    }
    val newSessionCard: @Composable () -> Unit = {
        // No extra room above it: under the title band its top lines up with the sheets beside it.
        NewSessionListRow(onClick = onNewSession)
    }
    val aboveList: @Composable () -> Unit = {
        banner?.let { b ->
            Column(Modifier.fillMaxWidth().padding(horizontal = Space.md, vertical = Space.xs)) { b() }
        }
        // Single host (no offline groups then): its can't-reach state, with the same first hint.
        unreachableSingleHost?.let { h -> SingleHostOfflineNotice(h, onAddHost) }
    }
    val sectionHeader: @Composable () -> Unit = {
        if (selecting && useWorkspaces) {
            val allIds = visibleWorkspaces.map { it.id }.toSet()
            WorkspaceBatchBar(
                count = selectedWorkspaceIds.size,
                allSelected = allIds.isNotEmpty() && selectedWorkspaceIds.containsAll(allIds),
                canArchive = batchArchiveIds(visibleWorkspaces, selectedWorkspaceIds, paWorkspaceIds).isNotEmpty(),
                onToggleAll = {
                    selectedWorkspaceIds = if (selectedWorkspaceIds.containsAll(allIds)) emptySet() else allIds
                },
                onMarkRead = {
                    actions.markRead(batchMarkReadSessionIds(visibleWorkspaces, selectedWorkspaceIds))
                    exitSelection()
                },
                onArchive = { batchArchiveOpen = true },
                onCancel = ::exitSelection,
            )
        } else AnimatedContent(
            targetState = searchOpen,
            // A plain crossfade: the list itself glides the header to the top (or back) at the same
            // time, so a sideways slide on top of that read as two motions fighting.
            transitionSpec = {
                fadeIn(tween(200, delayMillis = 60)) togetherWith fadeOut(tween(120)) using SizeTransform(clip = false)
            },
            label = "sidebar_search", // i18n-ok: animation label
        ) { open ->
            if (open) {
                SidebarSearchBar(
                    query = searchQuery,
                    onQueryChange = { searchQuery = it },
                    onSubmit = ::openSearchCursor,
                    onUp = { moveSearchCursor(-1) },
                    onDown = { moveSearchCursor(+1) },
                    onClose = ::closeSearch,
                )
                return@AnimatedContent
            }
            SessionsSectionHeader(
                title = localized(if (useWorkspaces) Str.sessions_list_workspaces else Str.sessions_list_sessions),
                onSearch = { searchOpen = true },
                onSelect = if (useWorkspaces && visibleWorkspaces.isNotEmpty()) {
                    { selecting = true }
                } else null,
                groupByProject = groupByProject,
                statusView = if (mode == SessionListMode.Workspaces) byStatus else null,
                onToggleGroupByProject = {
                    if (mode == SessionListMode.Workspaces) {
                        byStatus = !byStatus
                        onGroupByProjectChange(!byStatus)
                        return@SessionsSectionHeader
                    }
                    groupByProject = !groupByProject
                    onGroupByProjectChange(groupByProject)
                },
                // Without the top bar the overflow destinations would be unreachable on a mount
                // that has a router (Android's tablet sidebar), so they live in the header there.
                overflow = onNavigate?.let { nav ->
                    {
                        OverflowNav(
                            expanded = menuExpanded,
                            onExpandedChange = { menuExpanded = it },
                            onNavigate = nav,
                            onAddHost = onAddHost,
                            onNewProject = onNewProject,
                            onOrganizeProjects = if (visibleProjects.size > 1) {
                                { organizeProjectsOpen = true }
                            } else null,
                        )
                    }
                },
            )
        }
    }
    // Index of the new-session card in the list (chrome paints the logo bar above it).
    val newSessionIndex = if (chrome) 1 else 0
    fun LazyListScope.content() {
        if (scrollingChrome) {
            if (chrome) item(key = "chrome:logo") { logoBar() }
            item(key = "chrome:new_session") { newSessionCard() }
            // Banners and "can't reach the host" come before the Agents, as on wide hosts.
            item(key = "chrome:above") { aboveList() }
            // #117: the applets first, at the top of the list (Ahmet), as on a home screen.
            if (applets != null && !selecting) applets.screens.zone(this, applets, phone = true)
            needsYouItems()
            agentsItems()
            stickyHeader(key = "chrome:section") {
                Box(Modifier.fillMaxWidth().background(cs.surfaceContainerHigh)) { sectionHeader() }
            }
        } else {
            // Wide hosts: the Agents scroll with the list, and the Workspaces header pins once
            // they have scrolled away (search, select and the menu stay reachable).
            // #117: the applets at the top of the sidebar, above the Agents (Ahmet); 3×3 in a sidebar whatever the
            // input (an unfolded Fold cut the phone's four-across labels short); long-press still opens the menu on touch.
            if (applets != null && !selecting) applets.screens.zone(this, applets, phone = false)
            needsYouItems()
            agentsItems()
            stickyHeader(key = "chrome:section") {
                Box(Modifier.fillMaxWidth().background(cs.surfaceContainerHigh)) { sectionHeader() }
            }
        }
        if (searching) searchBody() else body()
        // While search is open the field stays at the top whatever the results: a viewport-tall
        // tail keeps the list scrollable that far even when the matches are few (or none).
        if (searchOpen) item(key = "search:keep-top") { Spacer(Modifier.fillParentMaxHeight()) }
    }

    // Run the list's own DSL through a key recorder: item index of every unread row, including rows
    // far offscreen that the LazyColumn never laid out. Cheap (keys only, no row composes).
    val listKeys = LazyKeyRecorder().apply { content() }.keys
    val unreadRows = listKeys
        .withIndex().mapNotNull { (i, k) -> (k as? String)?.let(unreadRowTokens::get)?.let { UnreadRow(i, it) } }
    // Opening search brings its field to the top: the list scrolls until the (sticky) section
    // header pins, the Agents scrolling out of view above it; closing returns to where it was.
    // Scrolling, not hiding the Agents: removing ~250 dp above the rows re-placed every row
    // through animateItem() and they slid off ("drifting away").
    // How far the list glided up for the open search (px), so closing glides back the same way.
    var searchGlide by remember { mutableStateOf(0f) }
    LaunchedEffect(searchOpen) {
        val glide = tween<Float>(320, easing = FastOutSlowInEasing)
        if (searchOpen) {
            val header = listKeys.indexOf("chrome:section")
            if (header > 0 && listState.firstVisibleItemIndex < header) {
                // Just after the field has taken focus: its bring-into-view scroll would otherwise
                // land after ours and push the first group under the pinned header.
                delay(60)
                val info = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == "chrome:section" }
                if (info != null) {
                    // One smooth glide up by the header's distance from the top (the header itself
                    // crossfades into the field meanwhile).
                    searchGlide = listState.animateScrollBy(info.offset.toFloat(), glide)
                } else {
                    listState.animateScrollToItem(header)
                }
            }
        } else if (searchGlide != 0f) {
            listState.animateScrollBy(-searchGlide, glide)
            searchGlide = 0f
        }
    }
    // A new query reads from the top: the field, then its best matches right under it. The same
    // query in a rebuilt list (this effect's first run) keeps the cursor where it was (#89).
    LaunchedEffect(searchQ) {
        if (search.cursorFor != searchQ) {
            searchCursor = 0
            search.cursorFor = searchQ
        }
        if (!searchOpen) return@LaunchedEffect
        val header = listKeys.indexOf("chrome:section").coerceAtLeast(0)
        if (listState.firstVisibleItemIndex > header) listState.scrollToItem(header)
    }
    // The ↑/↓ cursor stays on screen: a row it lands on outside the viewport is scrolled to.
    LaunchedEffect(cursorKey) {
        val index = cursorKey?.let(listKeys::indexOf)?.takeIf { it >= 0 } ?: return@LaunchedEffect
        val layout = listState.layoutInfo
        val row = layout.visibleItemsInfo.firstOrNull { it.index == index }
        val inView = row != null && row.offset >= layout.viewportStartOffset &&
            row.offset + row.size <= layout.viewportEndOffset
        if (!inView) listState.animateScrollToCenter(index)
    }
    // A collapsed project's header the pill asked to reveal: expanded first, then (once its rows
    // are in the list) scrolled to its first unread row.
    var revealHeaderKey by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(revealHeaderKey, unreadRows) {
        val header = revealHeaderKey ?: return@LaunchedEffect
        if (collapsedGroupOfHeader(header) in collapsedPaths) return@LaunchedEffect
        val headerIndex = listKeys.indexOf(header)
        if (headerIndex < 0) {
            revealHeaderKey = null
            return@LaunchedEffect
        }
        val nextHeader = listKeys.withIndex()
            .firstOrNull { (i, k) -> i > headerIndex && (k as? String)?.let(::collapsedGroupOfHeader) != null }
            ?.index ?: listKeys.size
        val target = unreadRows.firstOrNull { it.index in (headerIndex + 1) until nextHeader }?.index
        listState.animateScrollToCenter(target ?: headerIndex)
        // Cleared only now: changing the key restarts this effect and would cancel the scroll.
        revealHeaderKey = null
    }
    // Scrolling reveals a row; it doesn't read it — only opening the chat advances last_read_at.
    fun scrollToUnread(index: Int) {
        val group = (listKeys.getOrNull(index) as? String)?.let(::collapsedGroupOfHeader)
        if (group != null && group in collapsedPaths) {
            openSwipeRowId = null
            setCollapsedPaths(collapsedPaths - group)
            revealHeaderKey = listKeys[index] as String
            return
        }
        listScope.launch { listState.animateScrollToCenter(index) }
    }

    // ── Chrome ────────────────────────────────────────────────────────────────────────────────
    val listTag = if (useWorkspaces) WorkspaceListTestIds.LIST else TestIds.SESSION_LIST
    // One frame at every width (desktop's): new-session card, section header, list, footer.
    // Where this screen is the whole surface (a phone) it keeps the logo title above, and clears
    // the system bars itself.
    Column(
        modifier
            .background(cs.surfaceContainerHigh)
            .fillMaxSize()
            .then(if (chrome) Modifier.systemBarsPadding() else Modifier),
    ) {
        if (!scrollingChrome) {
            if (chrome) logoBar()
            newSessionCard()
            aboveList()
        }
        // Card #121: offline or reconnecting, above the list on every width.
        dev.supermux.ui.shell.ConnectionStrip(inChat = false)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                state = listState,
                modifier = Modifier.testTag(listTag).fillMaxSize(),
            ) { content() }
            UnreadScrollPills(
                listState = listState,
                unreadRows = unreadRows,
                onScrollTo = ::scrollToUnread,
            )
            if (scrollingChrome) {
                // The card has scrolled off the top: the FAB takes over as the way to start one.
                val fabVisible by remember {
                    derivedStateOf { listState.firstVisibleItemIndex > newSessionIndex }
                }
                NewSessionFab(
                    visible = fabVisible && !selecting,
                    onClick = onNewSession,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(Space.md),
                )
            }
        }
        footer?.invoke()
    }


    // ── Dialogs ───────────────────────────────────────────────────────────────────────────────
    agentsActions?.let { a ->
        when (val d = agentDialog) {
            AgentDialog.Create -> CreateAgentDialog(actions = a, onDismiss = { agentDialog = null }, onCreated = { agentDialog = null })
            is AgentDialog.Rename -> RenameAgentDialog(d.id, d.name, a.rename, onDismiss = { agentDialog = null })
            is AgentDialog.Character -> ChangeCharacterDialog(d.id, d.name, agentAvatars[d.id], a.setAvatar, onDismiss = { agentDialog = null })
            is AgentDialog.Archive -> ArchiveAgentDialog(d.id, d.name, a.kill, onDismiss = { agentDialog = null })
            null -> {}
        }
    }
    if (batchArchiveOpen) {
        val ids = batchArchiveIds(visibleWorkspaces, selectedWorkspaceIds, paWorkspaceIds)
        val skippedPa = selectedWorkspaceIds.count { it in paWorkspaceIds }
        AlertDialog(
            onDismissRequest = { batchArchiveOpen = false },
            title = { Text(localizedPlural(Plurals.sessions_list_archive_workspaces_title, ids.size, ids.size)) },
            text = {
                Text(
                    localized(Str.sessions_list_archive_selected_text) +
                        if (skippedPa > 0) "\n\n" + localized(Str.sessions_list_archive_agents_skipped) else "",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    batchArchiveOpen = false
                    ids.forEach(actions.archiveWorkspace)
                    exitSelection()
                }) { Text(localized(Str.sessions_row_archive), color = cs.error) }
            },
            dismissButton = { TextButton(onClick = { batchArchiveOpen = false }) { Text(localized(Str.shell_cancel)) } },
        )
    }
    if (organizeProjectsOpen) {
        OrganizeProjectsDialog(
            projects = visibleProjects,
            hosts = hosts,
            loadImage = cachedProjectImage,
            onSave = onReorderProjects,
            onDismiss = { organizeProjectsOpen = false },
        )
    }
    renameTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text(localized(Str.shell_rename_session)) },
            text = { OutlinedTextField(value = renameText, onValueChange = { renameText = it }, singleLine = true, modifier = Modifier.testTag("sidebar_rename_field")) },
            confirmButton = {
                TextButton(onClick = { onRename(target.id, renameText.trim()); renameTarget = null }) {
                    Text(localized(Str.shell_rename))
                }
            },
            dismissButton = { TextButton(onClick = { renameTarget = null }) { Text(localized(Str.shell_cancel)) } },
        )
    }
    renameWorkspaceTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renameWorkspaceTarget = null },
            title = { Text(localized(Str.sessions_list_rename_workspace)) },
            text = { OutlinedTextField(value = renameText, onValueChange = { renameText = it }, singleLine = true, modifier = Modifier.testTag("sidebar_rename_field")) },
            confirmButton = {
                TextButton(onClick = {
                    val sid = target.primarySessionId ?: target.chatSessionIds().firstOrNull()
                    if (sid != null) onRename(sid, renameText.trim())
                    renameWorkspaceTarget = null
                }) { Text(localized(Str.shell_rename)) }
            },
            dismissButton = { TextButton(onClick = { renameWorkspaceTarget = null }) { Text(localized(Str.shell_cancel)) } },
        )
    }
    archiveWorkspaceTarget?.let { target ->
        var deleteWt by remember(target.id) { mutableStateOf(false) }
        var deleteIds by remember(target.id) { mutableStateOf(emptyList<String>()) }
        val notices = LocalPlatform.current.notices
        val sessionIds = target.chatSessionIds()
        val workdirs = sessionIds.mapNotNull { id -> sessions.firstOrNull { it.id == id }?.workdir }.ifEmpty { listOf(target.workdir) }
        AlertDialog(
            onDismissRequest = { archiveWorkspaceTarget = null },
            title = { Text(localized(Str.sessions_list_archive_workspace_title)) },
            text = {
                Column {
                    Text(localized(Str.sessions_list_archive_workspace_text, target.name))
                    WorktreeCleanupSection(
                        workdirs, sessionIds.toSet(), { wd -> actions.worktreeForWorkspaceWorkdir(target.id, wd) },
                        onDeleteChange = { c, ids -> deleteWt = c; deleteIds = ids },
                        size = { actions.worktreeSizeForWorkspace(target.id, it) },
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val id = target.id
                    archiveWorkspaceTarget = null
                    if (deleteWt && deleteIds.isNotEmpty()) {
                        val ids = deleteIds
                        actions.archiveWorkspaceAndDeleteWorktree(id, ids) { reportWorktreeDelete(notices, it) }
                    } else {
                        actions.archiveWorkspace(id)
                    }
                }) { Text(localized(if (deleteWt) Str.sessions_list_archive_and_delete else Str.sessions_row_archive), color = cs.error) }
            },
            dismissButton = { TextButton(onClick = { archiveWorkspaceTarget = null }) { Text(localized(Str.shell_cancel)) } },
        )
    }
    killTarget?.let { target ->
        val discard = target.sectionKey() == SectionKey.DRAFT
        var deleteWt by remember(target.id) { mutableStateOf(false) }
        var deleteIds by remember(target.id) { mutableStateOf(emptyList<String>()) }
        val notices = LocalPlatform.current.notices
        AlertDialog(
            onDismissRequest = { killTarget = null },
            title = { Text(localized(if (discard) Str.sessions_list_discard_draft_title else Str.sessions_list_settle_title)) },
            text = {
                Column {
                    Text(localized(if (discard) Str.sessions_list_discard_draft_text else Str.shell_kill_session_text, target.name))
                    if (!discard) {
                        WorktreeCleanupSection(
                            listOf(target.workdir), setOf(target.id), { wd -> actions.worktreeForSessionWorkdir(target.id, wd) },
                            onDeleteChange = { c, ids -> deleteWt = c; deleteIds = ids },
                            size = { actions.worktreeSizeForSession(target.id, it) },
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val id = target.id
                    killTarget = null
                    if (!discard && deleteWt && deleteIds.isNotEmpty()) {
                        val ids = deleteIds
                        actions.killAndDeleteWorktree(id, ids) { res ->
                            reportWorktreeDelete(notices, res)
                            onKilled(id)
                        }
                    } else {
                        onKill(id)
                    }
                }) {
                    Text(localized(if (discard) Str.sessions_row_discard else if (deleteWt) Str.sessions_list_settle_and_delete else Str.sessions_row_settle), color = cs.error)
                }
            },
            dismissButton = { TextButton(onClick = { killTarget = null }) { Text(localized(Str.shell_cancel)) } },
        )
    }
}

// ─── Pieces ─────────────────────────────────────────────────────────────────────────────────────

private fun groupedRowShape(first: Boolean, last: Boolean) = RoundedCornerShape(
    topStart = if (first) Radii.lg else 0.dp,
    topEnd = if (first) Radii.lg else 0.dp,
    bottomStart = if (last) Radii.lg else 0.dp,
    bottomEnd = if (last) Radii.lg else 0.dp,
)

/** #143: the "Needs you · N" label, in the warning role (the app's colour for "a human is needed"). */
@Composable
private fun NeedsYouLabel(count: Int) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Space.md, vertical = 6.dp).testTag("needs-you-header"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            localized(Str.sessions_needs_you).uppercaseInAppLanguage(),
            color = LocalSemantics.current.warning,
            fontFamily = MonoFontFamily,
            fontSize = 11.sp,
            modifier = Modifier.weight(1f),
        )
        Text("$count", color = LocalSemantics.current.warning, fontFamily = MonoFontFamily, fontSize = 11.sp)
    }
}

/** #143: a session waiting on the user: an amber mark, its name with a "Needs you" chip, and its question. */
@Composable
private fun NeedsYouRow(name: String, question: String, sessionId: String, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val wait = LocalSemantics.current.warning
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.sm, vertical = 1.dp)
            .clip(RoundedCornerShape(7.dp))
            .clickable(onClick = onClick)
            .pointerHoverIcon(PointerIcon.Hand)
            .padding(start = 14.dp, end = 10.dp, top = 6.dp, bottom = 6.dp)
            .testTag("needs-you:$sessionId"),
        verticalAlignment = Alignment.Top,
    ) {
        Box(Modifier.padding(top = 6.dp).size(9.dp).rotate(45f).clip(RoundedCornerShape(2.dp)).background(wait))
        Column(Modifier.weight(1f).padding(start = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = cs.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Text(
                    localized(Str.sessions_needs_you),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = LocalSemantics.current.onStatus,
                    maxLines = 1,
                    modifier = Modifier.padding(start = 6.dp).clip(RoundedCornerShape(6.dp)).background(wait).padding(horizontal = 6.dp),
                )
            }
            if (question.isNotBlank()) {
                Text(
                    question,
                    style = MaterialTheme.typography.bodySmall,
                    color = wait,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text.uppercaseInAppLanguage(),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontFamily = MonoFontFamily,
        fontSize = 11.sp,
        modifier = Modifier.padding(horizontal = Space.md, vertical = 6.dp),
    )
}

/** The phone's "+" FAB: takes over from the new-session card once it has scrolled away. */
@Composable
private fun NewSessionFab(visible: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    AnimatedVisibility(
        visible = visible,
        enter = scaleIn() + fadeIn(),
        exit = scaleOut() + fadeOut(),
        modifier = modifier,
    ) {
        FloatingActionButton(onClick = onClick, modifier = Modifier.testTag("new_session_fab")) {
            Icon(Icons.Filled.Add, contentDescription = localized(Str.sessions_row_start_new))
        }
    }
}

/** Group headers sit flush against the rail on every host. */
@Composable
private fun GroupHeaderRow(content: @Composable () -> Unit) {
    content()
}

@Composable
private fun ArchivedGroupLabel(label: String, trailing: (@Composable () -> Unit)? = null) {
    Row(
        Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            label,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontFamily = MonoFontFamily,
            fontSize = 11.sp,
        )
        trailing?.invoke()
    }
}

/** Web/iOS parity: full-width row, label left, switch right (not a FilterChip). */
@Composable
private fun GroupByProjectRow(checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    val cs = MaterialTheme.colorScheme
    val groupWord = localized(Str.sessions_list_group_by_project)
    val groupState = localized(if (checked) Str.sessions_list_on else Str.sessions_list_off)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .testTag("group_by_project")
            .semantics {
                stateDescription = groupState
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.FolderOpen,
                contentDescription = null,
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
            Text(
                groupWord,
                color = cs.onSurfaceVariant,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier
                .testTag("group_by_project_switch")
                .semantics { contentDescription = groupWord },
        )
    }
}

@Composable
private fun QuietSettledToggle(
    count: Int,
    expanded: Boolean,
    onToggle: () -> Unit,
    inCard: Boolean = false,
) {
    val cs = MaterialTheme.colorScheme
    Text(
        localized(if (expanded) Str.sessions_list_hide_settled else Str.sessions_list_show_settled, count),
        color = cs.onSurfaceVariant.copy(alpha = 0.75f),
        fontSize = 12.sp,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(horizontal = 16.dp, vertical = if (inCard) 10.dp else 8.dp)
            .testTag("settled_toggle"),
    )
}

/**
 * Greyed group header for an offline/unreachable host (spec §5): dot + name + last-seen, then a
 * quiet first hint — the usual reason is a computer that is asleep or not logged in. A host that
 * no longer knows this device says so instead, with the way back (#200).
 */
@Composable
private fun OfflineHostHeader(host: HostView, onPairAgain: () -> Unit) {
    if (host.needsPairing) return NeedsPairingNotice(host, onPairAgain)
    val cs = MaterialTheme.colorScheme
    val lastSeen = lastSeenAgo(Clock.System.now().toEpochMilliseconds(), host.lastSeenAt)?.let(::timeAgoText).orEmpty()
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .testTag("offline_host_${host.recordId}"),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            HostDot(host.colorIndex, size = 8.dp)
            Text(
                host.displayLabel.localizedHost(),
                color = cs.onSurfaceVariant,
                fontFamily = MonoFontFamily,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                if (lastSeen.isNotEmpty()) localized(Str.sessions_list_offline_seen, lastSeen) else localized(Str.sessions_list_offline),
                color = cs.onSurfaceVariant.copy(alpha = 0.6f),
                fontFamily = MonoFontFamily,
                fontSize = 10.sp,
                maxLines = 1,
            )
        }
        Text(
            localized(Str.sessions_list_awake_hint),
            color = cs.onSurfaceVariant.copy(alpha = 0.6f),
            fontSize = 11.sp,
            maxLines = 2,
            modifier = Modifier.padding(start = 14.dp).testTag("offline_host_hint_${host.recordId}"),
        )
    }
}

/** The single paired host can't be reached: "Can't reach <name>", then the awake hint — or, when it no longer knows this device, the way back (#200). */
@Composable
private fun SingleHostOfflineNotice(host: HostView, onPairAgain: () -> Unit) {
    if (host.needsPairing) return NeedsPairingNotice(host, onPairAgain)
    val cs = MaterialTheme.colorScheme
    val lastSeen = lastSeenAgo(Clock.System.now().toEpochMilliseconds(), host.lastSeenAt)?.let(::timeAgoText).orEmpty()
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.md, vertical = Space.xs)
            .clip(RoundedCornerShape(Space.sm))
            .background(cs.surfaceContainerHighest)
            .padding(horizontal = Space.md, vertical = Space.sm)
            .testTag("offline_single_host"),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            if (lastSeen.isNotEmpty()) localized(Str.sessions_list_cant_reach_seen, host.displayLabel.localizedHost(), lastSeen)
            else localized(Str.sessions_list_cant_reach, host.displayLabel.localizedHost()),
            color = cs.onSurface,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            localized(Str.sessions_list_awake_hint),
            color = cs.onSurfaceVariant,
            fontSize = 12.sp,
            modifier = Modifier.testTag("offline_single_host_hint"),
        )
    }
}

/** "<Workspaces|Sessions>" label + search + group-by toggle + optional overflow. */
@Composable
private fun SessionsSectionHeader(
    title: String,
    groupByProject: Boolean,
    /** Open the sidebar search, which takes this header's place. */
    onSearch: () -> Unit,
    /** Non-null where the button flips Project ⇄ Status instead (B/C): true while the inbox is up. */
    statusView: Boolean? = null,
    onToggleGroupByProject: () -> Unit,
    overflow: (@Composable () -> Unit)? = null,
    /** Enter multi-select; null hides the button. */
    onSelect: (() -> Unit)? = null,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 14.dp, end = 4.dp, top = 10.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            color = cs.onSurfaceVariant,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f),
        )
        IconButton(
            onClick = onSearch,
            modifier = Modifier.size(28.dp).testTag(SidebarSearchTestIds.OPEN),
        ) {
            Icon(
                Icons.Filled.Search,
                contentDescription = localized(Str.sessions_list_search),
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(15.dp),
            )
        }
        if (onSelect != null) {
            IconButton(
                onClick = onSelect,
                modifier = Modifier.size(28.dp).testTag(WorkspaceListTestIds.SELECT_TOGGLE),
            ) {
                Icon(
                    Icons.Filled.Checklist,
                    contentDescription = localized(Str.sessions_list_select_workspaces),
                    tint = cs.onSurfaceVariant,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
        IconButton(
            onClick = onToggleGroupByProject,
            modifier = Modifier.size(28.dp).testTag("sidebar_group_toggle"),
        ) {
            Icon(
                if (statusView == true) Icons.Filled.Inbox else Icons.Filled.ViewAgenda,
                contentDescription = localized(
                    when (statusView) {
                        null -> if (groupByProject) Str.sessions_list_flat_list else Str.sessions_list_group_by_project
                        true -> Str.sessions_list_group_by_project
                        false -> Str.sessions_list_group_by_status
                    },
                ),
                tint = if (statusView != null || groupByProject) cs.primary else cs.onSurfaceVariant,
                modifier = Modifier.size(15.dp),
            )
        }
        overflow?.invoke()
    }
}

/** Replaces [SessionsSectionHeader] while workspaces are being multi-selected. */
@Composable
private fun WorkspaceBatchBar(
    count: Int,
    allSelected: Boolean,
    canArchive: Boolean,
    onToggleAll: () -> Unit,
    onMarkRead: () -> Unit,
    onArchive: () -> Unit,
    onCancel: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 4.dp, end = 4.dp, top = 6.dp, bottom = 0.dp)
            .testTag(WorkspaceListTestIds.BATCH_BAR),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onCancel, modifier = Modifier.size(28.dp).testTag(WorkspaceListTestIds.BATCH_CANCEL)) {
            Icon(Icons.Filled.Close, contentDescription = localized(Str.sessions_list_cancel_selection), tint = cs.onSurfaceVariant, modifier = Modifier.size(16.dp))
        }
        Text(
            if (count == 0) localized(Str.sessions_list_select_workspaces) else localized(Str.sessions_list_selected, count),
            color = cs.onSurface,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            modifier = Modifier.weight(1f).padding(start = 4.dp),
        )
        TextButton(onClick = onToggleAll, modifier = Modifier.testTag(WorkspaceListTestIds.BATCH_SELECT_ALL)) {
            Text(localized(if (allSelected) Str.sessions_list_select_none else Str.sessions_list_select_all), fontSize = 12.sp)
        }
        IconButton(
            onClick = onMarkRead,
            enabled = count > 0,
            modifier = Modifier.size(28.dp).testTag(WorkspaceListTestIds.BATCH_MARK_READ),
        ) {
            Icon(
                Icons.Filled.DoneAll,
                contentDescription = localized(Str.sessions_row_mark_read),
                tint = if (count > 0) cs.onSurfaceVariant else cs.onSurfaceVariant.copy(alpha = 0.38f),
                modifier = Modifier.size(16.dp),
            )
        }
        IconButton(
            onClick = onArchive,
            enabled = canArchive,
            modifier = Modifier.size(28.dp).testTag(WorkspaceListTestIds.BATCH_ARCHIVE),
        ) {
            Icon(
                Icons.Filled.Archive,
                contentDescription = localized(Str.sessions_row_archive),
                tint = if (canArchive) cs.error else cs.onSurfaceVariant.copy(alpha = 0.38f),
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

/** The `⋮` list menu: add host + the settings destinations. */
@Composable
private fun OverflowNav(
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onNavigate: (String) -> Unit,
    onAddHost: () -> Unit,
    onNewProject: (() -> Unit)? = null,
    onOrganizeProjects: (() -> Unit)? = null,
) {
    val cs = MaterialTheme.colorScheme
    Box {
        // Compact like the header's other buttons (search, select, grouping); thumb-sized on touch,
        // matching the Agents "+" so the two stay in one column.
        val touch = !LocalPointerAvailable.current
        IconButton(
            onClick = { onExpandedChange(true) },
            modifier = Modifier.size(if (touch) 34.dp else 28.dp).testTag("list_overflow"),
        ) {
            Icon(
                imageVector = Icons.Filled.MoreVert,
                contentDescription = localized(Str.sessions_list_actions),
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(if (touch) 19.dp else 16.dp),
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { onExpandedChange(false) }) {
            // Always-reachable add-host entry (the filter row's `+` chip is hidden until a 2nd
            // host exists, so the very first extra host is added from here — spec §5).
            NavItem(localized(Str.host_add), Icons.Filled.Add, "nav_add_host") { onExpandedChange(false); onAddHost() }
            onNewProject?.let { newProject ->
                NavItem(localized(Str.sessions_list_new_project), Icons.Filled.CreateNewFolder, "nav_new_project") {
                    onExpandedChange(false); newProject()
                }
            }
            onOrganizeProjects?.let { organize ->
                NavItem(localized(Str.sessions_list_organize_projects), Icons.Filled.SwapVert, "nav_organize_projects") {
                    onExpandedChange(false); organize()
                }
            }
            NavItem(localized(Str.sessions_row_archived), Icons.Filled.Archive, "nav_archived") {
                onExpandedChange(false); onNavigate("archived")
            }
            NavItem(localized(Str.shell_usage), Icons.Filled.BarChart, "nav_usage") {
                onExpandedChange(false); onNavigate("usage")
            }
            NavItem(localized(Str.machine_links), Icons.Filled.Hub, "nav_proxies") {
                onExpandedChange(false); onNavigate("proxies")
            }
            NavItem(localized(Str.general_title), Icons.Filled.Monitor, "nav_appearance") {
                onExpandedChange(false); onNavigate("appearance")
            }
            NavItem(localized(Str.shell_settings), Icons.Filled.Settings, "nav_settings") {
                onExpandedChange(false); onNavigate("settings")
            }
            NavItem(localized(Str.shell_devices), Icons.Filled.PhoneAndroid, "nav_devices") {
                onExpandedChange(false); onNavigate("devices")
            }
        }
    }
}

@Composable
private fun NavItem(label: String, icon: ImageVector, tag: String, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    DropdownMenuItem(
        text = { Text(label) },
        leadingIcon = {
            Icon(icon, contentDescription = null, tint = cs.onSurfaceVariant, modifier = Modifier.size(18.dp))
        },
        modifier = Modifier.testTag(tag),
        onClick = onClick,
    )
}

/**
 * The sticky sidebar footer — the same bar on a phone's Home and on a desktop: the host switch on
 * the left; theme / usage / devices / settings on the right, and before them, while anything is
 * listed, the downloads' ring (#95, design A) and a hairline. [card] stands on the bar, above its
 * sheet: the update card's place. While something plays, the player docks in the sheet above the
 * host row (#118, design A). The list the ring opens stands on both.
 *
 * A slot rather than parameters on the screen — usage is an anchored popover whose body only the
 * shell can build, and so is the host switch ([hostSwitcher]), which reaches the fleet.
 */
@Composable
fun SessionListFooter(
    appearance: AppearanceMode,
    onToggleTheme: () -> Unit,
    onUsage: () -> Unit,
    onDevices: () -> Unit,
    onSettings: () -> Unit,
    usageOpen: Boolean = false,
    onUsageDismiss: () -> Unit = {},
    usageContent: (@Composable () -> Unit)? = null,
    hostSwitcher: (@Composable () -> Unit)? = null,
    card: (@Composable () -> Unit)? = null,
) {
    val cs = MaterialTheme.colorScheme
    // The icon shows what you'll switch TO: sun when dark, moon when light.
    val darkNow = appearance != AppearanceMode.LIGHT
    val themeIcon = if (darkNow) Icons.Filled.LightMode else Icons.Filled.DarkMode
    val themeLabel = localized(if (darkNow) Str.sessions_list_switch_light else Str.sessions_list_switch_dark)
    DownloadsBar { downloads ->
        Column(Modifier.fillMaxWidth()) {
            card?.invoke()
            // The sidebar's bottom part is a sheet like the panes': the chat's tone, rounded, in the
            // frame's 6 dp gutter — so its bottom edge lines up with theirs, and no rule sets it off.
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 6.dp, end = 6.dp, bottom = 6.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(cs.surfaceContainerLow),
            ) {
                // While something plays (#118, design A): the player, docked above the host row.
                NowPlayingDock()
                Row(
                    Modifier
                        .fillMaxWidth()
                        .testTag("sidebar_footer")
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.End,
                ) {
                    if (hostSwitcher != null) {
                        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) { hostSwitcher() }
                    }
                    if (downloads != null) {
                        downloads()
                        FooterRule()
                    }
                    FooterIcon(themeIcon, themeLabel, "sidebar_footer_theme", onToggleTheme)
                    Box {
                        FooterIcon(Icons.Filled.DataUsage, localized(Str.shell_usage), "sidebar_footer_usage", onUsage)
                        if (usageContent != null) {
                            UsagePopover(
                                expanded = usageOpen,
                                onDismissRequest = onUsageDismiss,
                                content = usageContent,
                            )
                        }
                    }
                    FooterIcon(Icons.Filled.Devices, localized(Str.shell_devices), "sidebar_footer_devices", onDevices)
                    FooterIcon(Icons.Filled.Settings, localized(Str.shell_settings), "sidebar_footer_settings", onSettings)
                }
            }
        }
    }
}

/** The hairline between the downloads' ring and the bar's own icons. */
@Composable
private fun FooterRule() {
    Box(
        Modifier
            .padding(horizontal = 5.dp)
            .size(width = 1.dp, height = 14.dp)
            .background(MaterialTheme.colorScheme.outline.copy(alpha = 0.85f)),
    )
}

@Composable
private fun FooterIcon(image: ImageVector, label: String, tag: String, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    IconButton(onClick = onClick, modifier = Modifier.size(30.dp).testTag(tag)) {
        Icon(image, contentDescription = label, tint = cs.onSurfaceVariant, modifier = Modifier.size(15.dp))
    }
}

/**
 * Every key prefix a session row carries across the flat/grouped sections (PA pin, task, settled,
 * draft). Offline-host rows (`off:`) are left out: their chat can't be opened to read it anyway.
 */
/** Every session a project group can show, across its task sections. */
private fun SessionGroup.allSessions(): List<SessionInfo> =
    (sessions + sections.flatMap { it.sessions }).distinctBy { it.id }

/** The collapse key of a project-group header's lazy key (both list modes), or null. */
private fun collapsedGroupOfHeader(key: String): String? =
    key.removePrefix("h:").takeIf { it != key } ?: key.removePrefix("group:header:").takeIf { it != key }

/** The workspace behind a reorderable row's lazy key (a workspace row or an Agent), or null. */
private fun workspaceRowId(key: String): String? = when {
    key.startsWith("ws:") -> key.removePrefix("ws:")
    key.startsWith(AGENT_ROW_PREFIX) -> key.removePrefix(AGENT_ROW_PREFIX)
    else -> null
}

private val UNREAD_SESSION_KEY_PREFIXES =
    listOf("flat:pa:", "flat:", "task:", "group:pa:", "group:settled:", "f:draft:")

/** Which sidebar Agent dialog is open (ids are the Agent's session id). */
private sealed interface AgentDialog {
    data object Create : AgentDialog
    data class Rename(val id: String, val name: String) : AgentDialog
    data class Character(val id: String, val name: String) : AgentDialog
    data class Archive(val id: String, val name: String) : AgentDialog
}

/** The sidebar's open dialogs, the name being typed and the multi-select, kept for a rebuilt list (`rememberRetained`, #89). */
private class SidebarDialogs {
    var organizeProjects by mutableStateOf(false)
    var renameTarget by mutableStateOf<SessionInfo?>(null)
    var agentDialog by mutableStateOf<AgentDialog?>(null)
    var renameWorkspaceTarget by mutableStateOf<WorkspaceDto?>(null)
    var renameText by mutableStateOf("")
    var killTarget by mutableStateOf<SessionInfo?>(null)
    var archiveWorkspaceTarget by mutableStateOf<WorkspaceDto?>(null)
    var selecting by mutableStateOf(false)
    var selectedWorkspaceIds by mutableStateOf(setOf<String>())
    var batchArchiveOpen by mutableStateOf(false)
}

/** The sidebar search: open, its query, and the ↑/↓ cursor with the query it moved under (`rememberRetained`, #89). */
private class SidebarSearchKept {
    var open by mutableStateOf(false)
    var query by mutableStateOf("")
    var cursor by mutableIntStateOf(0)
    var cursorFor = ""
}

/**
 * #200: the host is there but this device has no valid token for it: the phone's secure store was reset, or the device
 * was removed on the computer. Waiting never fixes that, and "is the computer awake?" sent people looking in the wrong
 * place, so it says what happened and offers the pairing that does fix it.
 */
@Composable
private fun NeedsPairingNotice(host: HostView, onPairAgain: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.md, vertical = Space.xs)
            .clip(RoundedCornerShape(Space.sm))
            .background(cs.errorContainer)
            .padding(horizontal = Space.md, vertical = Space.sm)
            .testTag("needs_pairing_${host.recordId}"),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            localized(Str.sessions_list_needs_pairing, host.displayLabel.localizedHost()),
            color = cs.onErrorContainer,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(localized(Str.sessions_list_needs_pairing_hint), color = cs.onErrorContainer, fontSize = 12.sp)
        TextButton(onClick = onPairAgain, modifier = Modifier.testTag("needs_pairing_pair_again")) {
            Text(localized(Str.sessions_list_pair_again))
        }
    }
}


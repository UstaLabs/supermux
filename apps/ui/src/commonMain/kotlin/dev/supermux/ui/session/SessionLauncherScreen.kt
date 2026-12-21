// The one New-Session launcher (cluster F6) — desktop's screen as the base, with Android's
// touch-side unioned in as branches of the SAME body:
//   - CHROME   `(standalone || compact) && !topBarShown` (cluster E's rule). Android's route mount
//     is `standalone`, so a phone/tablet still gets its "New session" bar + Back; desktop's pane
//     declares `topBarShown` (the shell already painted its own chrome), so it stays bar-less.
//   - CONTAINERS on `LocalPointerAvailable`: the model/effort pickers are Android's `PickerSheet`
//     under touch and desktop's `DropdownMenu` under a pointer, the worktree picker is Android's
//     `ModalBottomSheet` vs desktop's `Dialog` over ONE body, and the attach `+` opens the file
//     dialog directly under a pointer / the Photos·Files·Camera menu under touch (the D3 composer
//     rule — the camera rows are gated on `Caps.camera`, so a DeX Android tablet keeps them).
//   - ENTER is the shared per-EVENT `isComposerSendEnter()`: a soft-IME Return inserts a newline
//     even on a phone with a keyboard paired, a real Enter submits.
// Additive on both hosts: Android's "/" command menu (desktop gains it), the glossary +
// `transcribeDraft` dictation cleanup, camera capture through `Platform.captureImage/captureVideo`
// + `pendingPicks`; desktop's omnibox project picker, `workspaceWorkdir` (the launcher inside a
// workspace tab), `onClearDraft`, the injectable `micCapture` and the inline broker-refusal text.
//
// THE CARD IS NOT THIS FILE'S (cluster F7). The capsule, its focus border, the staged-chip strip,
// the message field + key policy, the "/" menu, attach/mic/send and the RecordingBar takeover are
// `ui/chat/Composer`, rendered here with the launcher's [dev.supermux.ui.chat.ComposerChrome],
// [dev.supermux.ui.chat.ComposerStaging] (pre-spawn: files are staged, never uploaded) and a
// `toolbar` slot into which this screen drops its OWN pills — agent, model, effort — around the
// composer's controls. What is left below is the launcher: the hero, the project picker, the
// worktree/host pills, the settle-vs-change effects, and submit.
//
// THE SUBTLE PART (identical on both hosts, and the reason it is extracted + unit-tested): the
// [launcherRestoring] gate plus lastSeenAgent (NOT a one-shot "armed" boolean) distinguishes a
// draft-restore SETTLING from a genuine later agent change, so restoring a draft never wrongly swaps
// the model on an agent echo. This caused a real device bug on iOS/Android, so the decision lives in
// [shouldResetModelOnAgentChange]. The branch pick (#152's row under the composer) needs no such
// heuristic: it is tagged with the workdir it was made for (`pickFor`), set BEFORE any fetch suspends,
// so a cancelled fetch can never leave one project's branch on another.
//
// NO PROJECT IS A STATE, not `~`: `workdir` is null until the draft, the most recent session, the
// catalog or the user names one. Nothing (repo info, slash commands) loads for a null workdir, the
// heading reads "Choose a project" and send stays disabled — home is only ever an explicit pick.
//
// FIRST RUN (see `LauncherFirstRun.kt`): a host with no projects at all gets the first-project
// screen instead of the hero + composer, and a chosen project with no installed agent gets the
// embedded Agents screen in place of the composer. Missing git never gates anything here.
package dev.supermux.ui.session

import dev.supermux.chat.parseChatTs
import dev.supermux.session.isMuxInternalPath
import dev.supermux.session.withoutMuxInternal
import dev.supermux.session.projectActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.formatCatalogText
import dev.supermux.ui.i18n.localized
import dev.supermux.ui.retain.rememberRetained
import dev.supermux.ui.retain.rememberRetainedScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.key.key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.supermux.host.HostView
import dev.supermux.net.AgentInstallStatus
import dev.supermux.net.ModelInfo
import dev.supermux.net.ReasoningLevel
import dev.supermux.net.ReasoningResponse
import dev.supermux.net.GitBranches
import dev.supermux.net.OpenPrList
import dev.supermux.net.OpenPrRead
import dev.supermux.net.ProjectFolderState
import dev.supermux.net.RepoInfo
import dev.supermux.net.SessionSourceBody
import dev.supermux.net.resolveReasoningLevel
import dev.supermux.net.showReasoningPicker
import dev.supermux.proto.LogEntry
import dev.supermux.proto.PermissionModeInfo
import dev.supermux.proto.ProjectDto
import dev.supermux.proto.SessionInfo
import dev.supermux.proto.SlashCommand
import dev.supermux.session.chooseDefaultProject
import dev.supermux.session.formatWorkdir
import dev.supermux.session.orderProjectsByRecency
import dev.supermux.session.recentWorkdirs
import dev.supermux.session.sessionsByRecency
import dev.supermux.state.LauncherDraft
import dev.supermux.state.LauncherPrefs
import dev.supermux.state.ProjectLocationResult
import dev.supermux.state.StagedUpload
import dev.supermux.state.worktreeChoiceKey
import dev.supermux.ui.adaptive.LocalPointerAvailable
import dev.supermux.ui.adaptive.LocalWindowWidthClass
import dev.supermux.ui.adaptive.WindowWidthClass
import dev.supermux.ui.chat.Composer
import dev.supermux.ui.chat.ComposerActions
import dev.supermux.ui.chat.ComposerChrome
import dev.supermux.ui.chat.ComposerRecordingTakeover
import dev.supermux.ui.chat.ComposerStagedFile
import dev.supermux.ui.chat.ComposerStaging
import dev.supermux.ui.chat.LocalComposerAttachmentStore
import dev.supermux.ui.chat.ComposerTags
import dev.supermux.ui.chat.PermissionControl
import dev.supermux.ui.chat.PickerSheet
import dev.supermux.ui.chat.RunSettingsControl
import dev.supermux.ui.host.HostDot
import dev.supermux.ui.i18n.localizedHost
import dev.supermux.ui.platform.LocalPlatform
import dev.supermux.ui.platform.MicCapture
import dev.supermux.ui.resources.Res
import dev.supermux.ui.resources.mux_logo
import dev.supermux.ui.theme.HapticKind
import dev.supermux.ui.theme.Space
import dev.supermux.ui.theme.rememberHaptics
import dev.supermux.ui.widgets.DropdownMenu
import dev.supermux.ui.widgets.DropdownMenuItem
import dev.supermux.workspace.LaunchLocation
import dev.supermux.workspace.ProjectRef
import dev.supermux.workspace.launchLocation
import dev.supermux.workspace.orderProjectCatalog
import dev.supermux.workspace.projectLocationKey
import dev.supermux.workspace.projectOwning
import dev.supermux.util.PerfTrace
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.painterResource
import kotlin.time.Clock

/** Identifies this screen to `Platform.pickFiles`/`captureImage` (see the chat composer's twin). */
const val LAUNCHER_PICK_REQUESTER: String = "session-launcher"

// ── Pure settle-vs-change decisions (the subtle part; unit-tested) ───────────────────────────────

/**
 * Should picking/echoing [current] as the agent swap the model to that agent's REMEMBERED one
 * (its sticky `LauncherPrefs.models` entry, or Default when it has none)?
 *
 * Only when this is a genuine LATER change, never a restore-settle: false while [restoring], false
 * on the very first observation ([lastSeen] == null, i.e. "never recorded yet"), and false when the
 * agent hasn't actually changed. lastSeen is the effect's own last-recorded agent — NOT a one-shot
 * boolean, which is what broke on iOS when the restore fired the effect twice for the same agent.
 */
fun shouldResetModelOnAgentChange(lastSeen: String?, current: String, restoring: Boolean): Boolean =
    !restoring && lastSeen != null && lastSeen != current

/**
 * Max content width for the launcher form. Matches chat's reading column roughly so a wide detail
 * pane doesn't leave a thin ribbon of fields on ultra-wide layouts (a no-op on a phone).
 */
private val LAUNCHER_MAX_WIDTH = 720.dp

/**
 * #152: the row under the composer sits 12 dp under the card, as the prototype's `.ln-where`. The launcher's column
 * spaces its children by [Space.lg], so the row takes the difference back, in its layout as well as its drawing.
 * Nothing clips there, so the part above its slot still takes clicks.
 */
private fun Modifier.underTheComposer(): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    val back = (Space.lg - Space.md).roundToPx()
    layout(placeable.width, (placeable.height - back).coerceAtLeast(0)) { placeable.place(0, -back) }
}

/**
 * The New-Session launcher. Broker access is injected through [actions] (cluster F1) — no store ref
 * in the composable — and both hosts mount the same composable: desktop as its launcher pane (and
 * inside a workspace tab, via [workspaceWorkdir]), Android at `Route.NewSession`.
 *
 * @param onSubmit spawns the session + stages the first message, returning the new session id (or
 *   null when the caller navigated itself). On normal completion the draft is cleared
 *   ([onClearDraft]) and [onOpenSession] is invoked with the id; a thrown exception surfaces as the
 *   inline `launcher_error` text — the broker's own refusal, verbatim.
 * @param onOpenSession opens the session just created. Null where the caller's [onSubmit] already
 *   selected it (desktop's shell does).
 * @param standalone true where this screen IS the route/window rather than a pane inside one.
 *   With `compact` it drives the top bar (cluster E's chrome rule).
 * @param topBarShown true when the caller already painted a top bar for this screen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionLauncherScreen(
    sessions: List<SessionInfo>,
    home: String,
    onBack: () -> Unit,
    /** Last message per session — drives most-recent-project default (web chooseDefaultProject). */
    lastBySession: Map<String, LogEntry?> = emptyMap(),
    /** Every broker call this screen makes (cluster F1) — see `ui/session/SessionActions.kt`. */
    actions: LauncherActions = LauncherActions(),
    loadPrefs: suspend () -> LauncherPrefs = { LauncherPrefs() },
    onPrefsChange: (LauncherPrefs) -> Unit = {},
    loadDraft: suspend () -> LauncherDraft = { LauncherDraft() },
    onDraftChange: (LauncherDraft) -> Unit = {},
    /**
     * The dispose-path draft write. [onDraftChange] is debounced and typically launches into the
     * composition's scope, which is already cancelled when the WINDOW closes — so the last 400 ms
     * of typing would be lost. The caller passes a write that outlives the composition here;
     * the default keeps the old behaviour for tests and previews.
     */
    onDraftFlush: (LauncherDraft) -> Unit = onDraftChange,
    onClearDraft: () -> Unit = {},
    onSubmit: suspend (
        workdir: String,
        agent: String,
        model: String?,
        reasoningLevel: String?,
        text: String,
        staged: List<StagedUpload>,
        worktree: Boolean,
        baseBranch: String?,
        replaceDraftId: String?,
        permissionMode: String?,
        /** Account id for [agent]; null = Auto (the broker picks the account with the most room left). */
        account: String?,
        /** #152: what the row under the composer picked; null for a workspace tab or a broker that predates it. */
        source: SessionSourceBody?,
    ) -> String?,
    /** Snapshot catalog keyed by agent (labels + descriptions + default). */
    permissionCatalog: Map<String, List<PermissionModeInfo>> = emptyMap(),
    onSaveDraft: suspend (
        workdir: String,
        agent: String,
        model: String?,
        reasoningLevel: String?,
        text: String,
        replaceDraftId: String?,
    ) -> String? = { _, _, _, _, _, _ -> null },
    onOpenSession: ((String) -> Unit)? = null,
    /** #169: opens Settings › Import sessions ("Continue a conversation from your terminal"); null shows no link. */
    onImportSessions: (() -> Unit)? = null,
    /**
     * Set when the launcher runs inside a workspace tab: the new chat JOINS that workspace, so it
     * is LOCKED to the workspace's directory. No project, host or worktree picker and no Save
     * draft; the draft's workdir/worktree/branch are ignored (only its text is restored — the
     * caller keeps that per tab), and the spawn never cuts a new worktree.
     */
    workspaceWorkdir: String? = null,
    /** The folder caption inside a workspace tab (its repo + branch); null → the formatted workdir. */
    workspaceLabel: String? = null,
    initialDraftId: String? = null,
    initialDraft: SessionInfo? = null,
    /** [initialDraft]'s prefill was applied — the shell consumes it, one-shot per navigation like the project below. */
    onInitialDraftApplied: () -> Unit = {},
    /**
     * Names this launcher's state that outlives the screen (a send still in flight) — unique per
     * launcher: the New Session route, or one pending workspace tab.
     */
    retainKey: String = "new-session",
    /** The mic behind dictation; defaults to the platform's. Tests inject a fake. */
    micCapture: MicCapture? = null,
    // ── Multi-host host picker (spec §5); defaults to single-host (no picker) ──
    hosts: List<HostView> = emptyList(),
    selectedHost: String? = null,
    /** The app's shared project image cache (null → a screen-local one). */
    projectImageCache: ProjectImageCache? = null,
    standalone: Boolean = false,
    topBarShown: Boolean = false,
    /**
     * Open preselecting this persistent project (the sidebar's "+" on a project): once the catalog
     * of [initialProjectHost] is showing, the launcher applies `launchLocation` to it exactly as a
     * picker tap would. Ignored inside a workspace tab.
     */
    initialProjectId: String? = null,
    initialProjectHost: String? = null,
    /**
     * The preselect above was applied — the shell consumes the request so it is one-shot per
     * navigation (a remount must not override the user's or a draft's workdir).
     */
    onInitialProjectApplied: () -> Unit = {},
    /**
     * #152: with [initialProjectId], a pull / merge request of it to work on (#72's "Check Out Pull Request…"). It is
     * read from the forge again once the project is showing, and picked in a worktree for this session only.
     */
    initialPrNumber: Int? = null,
) {
    val cs = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val pointer = LocalPointerAvailable.current
    val compact = LocalWindowWidthClass.current == WindowWidthClass.Compact
    val chrome = (standalone || compact) && !topBarShown
    // null = no project yet (see the header): never a placeholder path that would load as one.
    var workdir by remember { mutableStateOf<String?>(null) }
    var workdirTouched by remember { mutableStateOf(false) }
    // The cursor goes to the message, so the next keystrokes are the prompt: when the launcher opens with a pointer
    // (⌘N, the app's first screen: #134; a phone keeps its keyboard down until tapped), and once a first project is
    // chosen (#128).
    val messageFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    var focusMessage by remember { mutableStateOf(pointer) }
    var agent by remember { mutableStateOf("claude") }
    var model by remember { mutableStateOf<String?>(null) } // null == "Default"
    var message by remember { mutableStateOf(TextFieldValue("")) }
    // Broker-known project paths (unordered); UI order is derived below via recency.
    var knownProjects by remember { mutableStateOf(emptyList<String>()) }
    /** [knownProjects] is a definite answer (not a failed or unasked `listProjectsOrNull`). */
    var projectsListed by remember { mutableStateOf(false) }
    // A send in flight is the launcher's, not this composition's: an Android rotation recreated
    // the screen mid-spawn and cancelled it with the old scope, so the new session might start
    // with nothing opening it and the draft (never cleared) came back to be sent twice (#89).
    val submission = rememberRetained("launcher.submit:$retainKey") { LauncherSubmission() }
    val submitScope = rememberRetainedScope()
    var submitting by submission::inFlight
    var error by remember { mutableStateOf<String?>(null) }
    // Dictation's own failure line, hoisted out of the composer so it renders under [error].
    var micError by remember { mutableStateOf<String?>(null) }
    var agents by remember { mutableStateOf(listOf("claude", "codex", "cursor", "opencode", "grok", "antigravity")) }

    // See the file header + the pure helpers for why launcherRestoring gates the agent/workdir
    // effects and why lastSeenAgent/lastSeenWorkdir (not one-shot booleans) are the safe way to tell
    // a restore-settle from a genuine change. draftCleared guards the dispose-flush after a submit.
    var launcherRestoring by remember { mutableStateOf(true) }
    var draftCleared by remember { mutableStateOf(false) }
    var activeDraftId by remember { mutableStateOf(initialDraftId) }
    // Prefill from a reopened task-list draft. Wins over local LauncherDraft.
    // Wait until launcherRestoring is false so the Unit restore's store load cannot
    // clobber server draft_payload (the race both hosts hit independently).
    var reasoningLevel by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(initialDraftId, initialDraft?.id, launcherRestoring) {
        if (launcherRestoring || workspaceWorkdir != null) return@LaunchedEffect
        val s = initialDraft ?: return@LaunchedEffect
        activeDraftId = s.id
        workdir = s.workdir
        workdirTouched = true
        if (s.agent.isNotBlank()) agent = s.agent
        if (!s.model.isNullOrBlank()) model = s.model
        if (!s.reasoningLevel.isNullOrBlank()) reasoningLevel = s.reasoningLevel
        val t = s.draftPayload?.text.orEmpty()
        message = TextFieldValue(t, TextRange(t.length))
        onInitialDraftApplied()
    }

    var lastSeenAgent by remember { mutableStateOf<String?>(null) }
    var lastSeenHost by remember { mutableStateOf<String?>(null) }
    var lastRepoHost by remember { mutableStateOf<String?>(null) }
    var launcherModels by remember { mutableStateOf(emptyMap<String, String>()) }
    var launcherReasoning by remember { mutableStateOf(emptyMap<String, String>()) }
    var launcherPermissionModes by remember { mutableStateOf(emptyMap<String, String>()) }
    var permissionMode by remember { mutableStateOf<String?>(null) }
    var permissionMenu by remember { mutableStateOf(false) }
    // The account for this chat: null = Auto, the account with the most room left (decision #18).
    // Nothing is remembered: a new chat starts on Auto, and switching agent drops the choice.
    var account by remember { mutableStateOf<String?>(null) }
    val accounts by actions.accounts.collectAsState(null)
    LaunchedEffect(actions) { actions.ensureAccounts() }
    LaunchedEffect(agent) { account = null }
    // The choice as it stands: only an account this agent still has; a removed one is Auto again.
    // The pill's mark and the submit both read this, so they never disagree with the panel.
    fun chosenAccount(): String? = account?.takeIf { id -> accounts.orEmpty().any { it.id == id && it.agent == agent } }

    var models by remember { mutableStateOf(emptyList<ModelInfo>()) }
    var modelMenu by remember { mutableStateOf(false) }
    // The project picker, open with what it was opened for, outlives this composition with the
    // query typed in it (ProjectPicker): a rotation or a width change closed it (#89).
    val picker = rememberRetained("launcher.picker:$retainKey") { LauncherPicker() }
    var projectMenu by picker::open
    /** The project heading's width — the picker centres its dropdown under it. */
    var projectHeadingWidth by remember { mutableStateOf(0.dp) }
    val density = LocalDensity.current

    // ── Persistent projects (Task 10) ──
    // A workspace tab is locked to its directory and never consults projects: it gets an empty
    // catalog, so every branch below falls back to the path picker it always had.
    val catalogFlow = remember(actions, workspaceWorkdir) {
        if (workspaceWorkdir != null) flowOf(emptyList()) else actions.projectCatalog
    }
    val catalogRaw by catalogFlow.collectAsState(emptyList())
    // The mux home and the agents' folders are supermux's own, never projects to pick or default
    // to (GET /projects already leaves them out; the catalog and session recency don't).
    val muxHome by remember(actions) { actions.muxHome }.collectAsState(null)
    val catalog = remember(catalogRaw, muxHome) { orderProjectCatalog(withoutMuxInternal(catalogRaw, muxHome)) }
    val catalogPaths = remember(catalog) { catalog.flatMap { p -> p.locations.map { it.path } }.toHashSet() }
    // Catalog known AND non-empty → project picker; otherwise today's path omnibox.
    val useCatalog = workspaceWorkdir == null && catalog.isNotEmpty()
    val projectHostKey = selectedHost.orEmpty()
    var catalogLocationsFor by picker::catalogLocationsFor
    // A location-less project waiting for the omnibox to name a folder to register.
    var pendingLocationProject by picker::pendingLocation
    var projectError by remember { mutableStateOf<String?>(null) }
    // "Already in <owner>": the owning project's id and the path that collided, for "Use <owner>".
    var projectConflict by remember { mutableStateOf<Pair<String, String>?>(null) }
    // Read from coroutines that outlive a composition: an in-flight registration must see the
    // host the launcher targets NOW, not the one it started on.
    val currentHost by rememberUpdatedState(selectedHost)
    val currentCatalog by rememberUpdatedState(catalog)
    // Last location per (host, project) — persisted inside LauncherPrefs.
    var projectLocations by remember { mutableStateOf(emptyMap<String, String>()) }
    // Folders whose sessions skip the isolated worktree — persisted inside LauncherPrefs.
    var worktreeOff by remember { mutableStateOf(emptySet<String>()) }
    // Every prefs write goes through this, so no field (e.g. projectLocations) is dropped by a
    // write that only meant to change the agent or model.
    fun currentPrefs() = LauncherPrefs(
        agent = agent,
        models = launcherModels,
        reasoningLevels = launcherReasoning,
        permissionModes = launcherPermissionModes,
        projectLocations = projectLocations,
        worktreeOff = worktreeOff,
    )
    val loadCatalogImage = rememberCachedProjectImageLoader(
        remember(actions) { { ref: ProjectRef -> actions.projectImage(ref.project) } },
        projectImageCache,
    )

    // The host's cached model catalog: agents, models and reasoning come from it with no request.
    // Null (an older broker, or no answer yet) → the per-call fetches below, as before.
    val agentModels by actions.agentModels.collectAsState(null)

    LaunchedEffect(selectedHost, launcherRestoring, agentModels) {
        if (launcherRestoring) return@LaunchedEffect
        val fetched = agentModels?.agents?.map { it.kind } ?: run {
            agents = listOf("claude", "codex", "cursor", "opencode", "grok", "antigravity")
            actions.launcherAgents()
        }
        if (fetched.isNotEmpty()) {
            agents = fetched
            if (agent !in fetched) agent = fetched.first()
        }
    }

    // ── Is an agent installed? (the "Install an agent" panel) ──
    // Only with [LauncherActions.agentSetup]; without it nothing here gates. Statuses come from the
    // same call Settings ▸ Providers & accounts makes, and the embedded panel reports every list it reloads, so
    // an install that lands swaps the panel back to the composer.
    val agentSetup = actions.agentSetup
    var agentStatuses by remember { mutableStateOf<List<AgentInstallStatus>?>(null) }
    var agentStatusesReload by remember { mutableStateOf(0) }
    LaunchedEffect(selectedHost, agentSetup, agentStatusesReload) {
        if (agentSetup == null) return@LaunchedEffect
        agentStatuses = null
        agentStatuses = agentSetup.agentStatuses()
    }
    /** The agent the last spawn was refused for (409 `agent_not_installed`), with the broker's words. */
    var refusedAgent by remember { mutableStateOf<String?>(null) }
    var refusedMessage by remember { mutableStateOf<String?>(null) }
    val installedAgents = agentStatuses?.filter { it.installed }?.map { it.kind }
    // Exactly one ready (or the pick isn't installed): just use an installed one — no question.
    LaunchedEffect(installedAgents, agent, launcherRestoring) {
        if (launcherRestoring || installedAgents.isNullOrEmpty()) return@LaunchedEffect
        if (agent !in installedAgents) agent = installedAgents.first()
    }

    // Model picker — refetch on agent change; a genuine change brings back THAT agent's remembered
    // model (claude → codex → claude keeps claude's pick), Default when it has none.
    var modelsFor by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(selectedHost, agent, launcherRestoring, agentModels) {
        if (launcherRestoring) return@LaunchedEffect
        val listKey = "${selectedHost.orEmpty()}|$agent"
        val cached = agentModels?.agent(agent)
        // A refetch for the same host+agent keeps its list up (no raw-id/"Default" flicker).
        if (cached == null && modelsFor != listKey) models = emptyList()
        val loadedModels = cached?.models ?: actions.launcherModels(agent)
        models = loadedModels
        modelsFor = listKey
        if (shouldResetModelOnAgentChange(lastSeenAgent, agent, launcherRestoring)) model = launcherModels[agent]
        // #201: a pick the list doesn't name is kept (shown by its raw id): the list can lag the agent (Opus 5.6
        // ran before Claude Code's list named it), and only the agent can say a model is gone.
        lastSeenAgent = agent
    }

    // Thinking-level picker — refetch on agent/model change; hide when there's no real choice.
    var reasoningLevels by remember { mutableStateOf(emptyList<ReasoningLevel>()) }
    var reasoningVisible by remember { mutableStateOf(false) }
    LaunchedEffect(selectedHost, agent, model, launcherRestoring, agentModels) {
        if (launcherRestoring) return@LaunchedEffect
        val cached = agentModels?.agent(agent)?.reasoningFor(model)
        val resp = if (cached != null) null else actions.launcherReasoning(agent, model)
        val levels = cached?.levels ?: resp?.levels ?: emptyList()
        reasoningLevels = levels
        reasoningVisible = (cached?.visible ?: (resp != null && resp.visible)) && showReasoningPicker(levels)
        // #161: the user's last pick, synced through the broker (any device), else this device's; none = Default.
        val lastPick = agentModels?.agent(agent)?.lastEffort ?: launcherReasoning[agent]
        reasoningLevel = if (reasoningVisible) resolveReasoningLevel(levels, lastPick) else null
    }

    LaunchedEffect(agent, permissionCatalog, launcherRestoring, launcherPermissionModes) {
        if (launcherRestoring) return@LaunchedEffect
        val catalog = permissionCatalog[agent].orEmpty()
        val sticky = launcherPermissionModes[agent]
        permissionMode = when {
            sticky != null && catalog.any { it.id == sticky } -> sticky
            else -> catalog.find { it.default }?.id ?: catalog.firstOrNull()?.id
        }
    }

    // Repo info for the folder, refetched on workdir change. It is tagged with the workdir it answers for and
    // dropped BEFORE the fetch suspends: Start can never use the previous project's eligibility or branch.
    var repoInfo by remember { mutableStateOf<RepoInfo?>(null) }
    /** The workdir [repoInfo] answers for; null while its fetch is in flight (send waits on it). */
    var repoInfoFor by remember { mutableStateOf<String?>(null) }
    // #152: the row under the composer. Local / Worktree is the user's own pick per project, kept on the broker;
    // the branch pick is tagged with the workdir it was made for, set before any fetch suspends.
    var workIn by remember { mutableStateOf(WorkIn.Worktree) }
    var pick by remember { mutableStateOf(WorkPick()) }
    var pickFor by remember { mutableStateOf<String?>(null) }
    var projectBranches by remember { mutableStateOf<GitBranches?>(null) }
    var folderState by remember { mutableStateOf<ProjectFolderState?>(null) }
    /** Origin's open PRs / MRs: the Pull request tab, its forge's words, and "update PR #N" in the line under the row. */
    var projectPrs by remember { mutableStateOf<OpenPrList?>(null) }
    var branchPrefix by remember { mutableStateOf("") }
    /** The broker answered GET /projects/prefs, so it takes a `source`; an older one gets the worktree flag + base, as before. */
    var sourcesKnown by remember { mutableStateOf(false) }
    var branchesLoading by remember { mutableStateOf(false) }
    var fetchedRepos by remember { mutableStateOf(setOf<String>()) }
    /** The folder whose Local / Worktree pick the broker couldn't keep (never silent: the row says so). */
    var workInNotSaved by remember { mutableStateOf<String?>(null) }
    /** #152 C4: the PR / MR the launcher was opened for, until it is read; and one that couldn't be used, with why. */
    var pendingPr by remember { mutableStateOf<Int?>(null) }
    var prLinkFailed by remember { mutableStateOf<Pair<Int, OpenPrRead?>?>(null) }
    fun pickWorkIn(w: WorkIn) {
        workIn = w
        val wd = workdir ?: return
        // The old client-side opt-out (per host and folder) is the broker's now.
        val oldKey = worktreeChoiceKey(selectedHost.orEmpty(), wd)
        if (oldKey in worktreeOff) {
            worktreeOff = worktreeOff - oldKey
            onPrefsChange(currentPrefs())
        }
        if (sourcesKnown) {
            scope.launch { workInNotSaved = if (actions.setProjectPrefs(wd, w.wire) == null) wd else null }
        } else if (w == WorkIn.Local) {
            worktreeOff = worktreeOff + oldKey
            onPrefsChange(currentPrefs())
        }
    }
    LaunchedEffect(selectedHost, workdir, launcherRestoring) {
        repoInfo = null
        repoInfoFor = null
        projectBranches = null
        folderState = null
        projectPrs = null
        sourcesKnown = false
        prLinkFailed = null
        if (launcherRestoring) return@LaunchedEffect
        val switchedRepoHost = lastRepoHost != null && lastRepoHost != selectedHost
        lastRepoHost = selectedHost
        if (switchedRepoHost) {
            fetchedRepos = emptySet()
            pickFor = null
        }
        val wd = workdir
        if (pickFor != wd) {
            pick = WorkPick()
            pickFor = wd
        }
        if (wd == null) return@LaunchedEffect
        val info = actions.launcherRepoInfo(wd, false)
        repoInfo = info
        repoInfoFor = wd
        if (info?.eligible != true) return@LaunchedEffect
        val prefs = actions.projectPrefs(wd)
        sourcesKnown = prefs != null
        branchPrefix = prefs?.branchPrefix.orEmpty()
        val oldKey = worktreeChoiceKey(selectedHost.orEmpty(), wd)
        workIn = when {
            prefs == null -> if (oldKey in worktreeOff) WorkIn.Local else WorkIn.Worktree
            // Once: a folder the old client-side opt-out kept off worktrees starts Local, and the broker keeps it.
            oldKey in worktreeOff && prefs.workIn == WorkIn.Worktree.wire -> {
                actions.setProjectPrefs(wd, WorkIn.Local.wire)
                worktreeOff = worktreeOff - oldKey
                onPrefsChange(currentPrefs())
                WorkIn.Local
            }
            else -> WorkIn.of(prefs.workIn)
        }
        if (prefs != null) {
            projectBranches = actions.projectBranches(wd)
            folderState = actions.folderState(wd)
            // From the forge (a network call): last, so the row is drawn without waiting for it.
            projectPrs = actions.projectPrs(wd, "")
        }
    }
    // #152 C4: opened for a PR / MR (#72's "Check Out Pull Request…"). It is read from the forge again (it may have
    // been merged since), then picked in a worktree for this session; the project's own Local / Worktree pick is left
    // as it is. One that can't be used says why under the row.
    LaunchedEffect(pendingPr, sourcesKnown, workdir) {
        val n = pendingPr ?: return@LaunchedEffect
        val wd = workdir ?: return@LaunchedEffect
        if (!sourcesKnown) return@LaunchedEffect
        pendingPr = null
        val read = actions.projectPr(wd, "#$n")
        if (workdir != wd) return@LaunchedEffect
        val pr = read?.pr?.takeIf { read.status == "found" }
        if (pr == null) {
            prLinkFailed = n to read
            return@LaunchedEffect
        }
        workIn = WorkIn.Worktree
        pick = pick.copy(mode = BranchMode.PullRequest, pr = pr, diverged = null, folderTo = null)
        pickFor = wd
    }
    // A branch list opening: origin is fetched once per repo, then the branches and the folder's state are read again.
    fun refreshBranches() {
        val wd = workdir ?: return
        if (!sourcesKnown) return
        scope.launch {
            branchesLoading = true
            val root = repoInfo?.repoRoot
            if (root != null && root !in fetchedRepos) {
                actions.launcherRepoInfo(wd, true)?.repoRoot?.let { fetchedRepos = fetchedRepos + it }
            }
            if (workdir == wd) {
                actions.projectBranches(wd)?.let { if (workdir == wd) projectBranches = it }
                actions.folderState(wd)?.let { if (workdir == wd) folderState = it }
            }
            branchesLoading = false
        }
    }

    // Agent slash commands for the composer "/" menu — refetched when the agent or project changes
    // (iOS NewSessionView `.task(id: "\(agent)|\(workdir)")`). Gated on restore so it never fetches
    // against the pre-restore default agent/workdir; the holder returns [] for a blank workdir.
    var launcherCommands by remember { mutableStateOf(emptyList<SlashCommand>()) }
    LaunchedEffect(selectedHost, agent, workdir, launcherRestoring) {
        if (launcherRestoring) return@LaunchedEffect
        val wd = workdir
        launcherCommands = if (wd == null) emptyList() else actions.launcherCommands(agent, wd)
    }

    // Restore persisted prefs + draft ONCE. Flipping launcherRestoring false is the LAST assignment
    // so the guarded effects above only ever see fully-restored values on their first real run.
    LaunchedEffect(Unit) {
        val prefs = loadPrefs()
        agent = if (agents.contains(prefs.agent)) prefs.agent else "claude"
        launcherModels = prefs.models
        launcherReasoning = prefs.reasoningLevels
        launcherPermissionModes = prefs.permissionModes
        projectLocations = prefs.projectLocations
        worktreeOff = prefs.worktreeOff
        model = prefs.models[agent]
        val draft = loadDraft()
        val restoredWorkdir = workspaceWorkdir ?: draft.workdir
        if (restoredWorkdir != null) {
            workdir = restoredWorkdir
            workdirTouched = true
        }
        // The draft's branch belongs to the draft's folder only — never to a default project.
        if (workspaceWorkdir == null && draft.workdir != null) {
            pick = WorkPick(base = draft.baseBranch)
            pickFor = draft.workdir
        }
        message = TextFieldValue(draft.text, TextRange(draft.text.length))
        launcherRestoring = false
    }

    // Debounced (~400ms) draft save — gated on restoring so the restore's own writes don't re-save
    // right over themselves before settling, AND on draftCleared so a fast submit that clears the
    // draft cancels any still-pending delay (draftCleared is a KEY, so flipping it relaunches this
    // effect, cancelling the in-flight coroutine before its delay elapses). Without this a pending
    // save from just before submit would re-write the just-cleared draft — a resurrection race that
    // must not depend on the caller closing the launcher promptly. Nor while a send is in flight:
    // a launcher recreated under one restores the sent text, and must not write it back (#89).
    LaunchedEffect(workdir, workdirTouched, workIn, pick, message.text, launcherRestoring, draftCleared, submitting) {
        if (launcherRestoring || draftCleared || submitting) return@LaunchedEffect
        delay(400)
        onDraftChange(
            LauncherDraft(
                workdir = if (workdirTouched) workdir else null,
                useWorktree = workIn == WorkIn.Worktree,
                baseBranch = pick.base,
                text = message.text,
            ),
        )
    }

    // Flush the live (non-debounced) draft on dispose so navigating away (or closing the window)
    // mid-debounce never loses it — UNLESS a successful submit already cleared it (draftCleared),
    // which must not be resurrected.
    DisposableEffect(Unit) {
        onDispose {
            if (!launcherRestoring && !draftCleared && !submitting) {
                onDraftFlush(
                    LauncherDraft(
                        workdir = if (workdirTouched) workdir else null,
                        useWorktree = workIn == WorkIn.Worktree,
                        baseBranch = pick.base,
                        text = message.text,
                    ),
                )
            }
        }
    }

    // Fetch known projects per host (network). Ordering is pure/derived below so session
    // recency updates don't re-hit GET /projects.
    LaunchedEffect(selectedHost, launcherRestoring) {
        if (launcherRestoring) return@LaunchedEffect
        val switchedHost = lastSeenHost != null && lastSeenHost != selectedHost
        lastSeenHost = selectedHost
        if (switchedHost) {
            model = null
        }
        knownProjects = emptyList()
        projectsListed = false
        val listed = actions.listProjectsOrNull?.invoke()
        knownProjects = listed ?: if (actions.listProjectsOrNull == null) actions.listProjects() else emptyList()
        projectsListed = listed != null
    }

    val lastTs: (SessionInfo) -> String = { lastBySession[it.id]?.ts ?: "" }
    val recentProjectPaths = remember(sessions, lastBySession, muxHome) {
        recentWorkdirs(sessionsByRecency(sessions, lastTs)).filterNot { isMuxInternalPath(it, muxHome) }
    }
    // The picker tiles' "● 2m": sessions per project and when one last spoke.
    val pickerActivity = remember(sessions, lastBySession) {
        projectActivity(sessions) { parseChatTs(lastBySession[it.id]?.ts) }
    }
    // Picker list: recently-active projects first (web orderProjectsByRecency parity).
    val projects = remember(knownProjects, recentProjectPaths) {
        orderProjectsByRecency(recentProjectPaths, knownProjects)
    }

    // Invalid host-local paths (e.g. draft workdir from another host) are corrected without
    // freezing the selection — only an explicit picker choice sets workdirTouched.
    // An EMPTY project list means "we could not enumerate projects" (slow host, failed fetch,
    // offline) — not "your workdir is gone". Don't reset a restored draft's workdir on that.
    // A workspace tab is locked to its workdir, which is usually a worktree /projects never lists.
    LaunchedEffect(knownProjects, recentProjectPaths, catalogPaths, launcherRestoring) {
        if (launcherRestoring || workspaceWorkdir != null) return@LaunchedEffect
        if (knownProjects.isEmpty()) return@LaunchedEffect
        val known = projects.toHashSet()
        // No project yet is the default effect's to fill, not a path to correct.
        val wd = workdir ?: return@LaunchedEffect
        // A catalog location is valid even when GET /projects has no session there yet (an empty
        // project's freshly registered folder).
        if (wd.isBlank() || (wd !in known && wd !in catalogPaths && recentProjectPaths.none { it == wd })) {
            workdir = recentProjectPaths.firstOrNull() ?: knownProjects.firstOrNull()
        }
    }

    // ── Staged attachments (no session yet — uploaded post-spawn by onSubmit) ────────────────────
    // Hoisted because only this screen can turn them into the spawn's `staged` argument; the shared
    // Composer owns the picking, the recreation-stash re-delivery and the chip strip.
    // Retained where the host provides a store (Android), so a rotation does not drop them.
    val retained = LocalComposerAttachmentStore.current
    val staged = remember(retained) { retained?.launcherStaged ?: mutableStateListOf<ComposerStagedFile>() }
    var stagedIdGen by remember(retained) { mutableStateOf(retained?.launcherNextId ?: 0L) }

    // Follow the most-recently-used project as session/message data hydrates, but freeze once
    // the user engages (picked a path or started composing) — web chooseDefaultProject parity.
    val composing = message.text.isNotBlank() || staged.isNotEmpty()
    // A workspace-seeded workdir wins over the most-recent-project default: the
    // whole point is that a chat opened in a workspace starts in ITS directory.
    LaunchedEffect(workspaceWorkdir) {
        if (!workspaceWorkdir.isNullOrBlank()) { workdir = workspaceWorkdir; workdirTouched = true }
    }
    // Last resort when no session names a project: the catalog's first project when it resolves to
    // ONE folder without asking, else any project the broker knows. Still nothing → null ("Choose a
    // project"), never home.
    val fallbackProject = remember(catalog, projectLocations, projectHostKey, knownProjects) {
        catalog.firstOrNull()
            ?.let { p -> launchLocation(p, projectLocations[projectLocationKey(projectHostKey, p.id)]) as? LaunchLocation.Chosen }
            ?.path
            ?: knownProjects.firstOrNull()
    }
    LaunchedEffect(recentProjectPaths, fallbackProject, workdirTouched, composing, launcherRestoring) {
        if (launcherRestoring || workspaceWorkdir != null) return@LaunchedEffect
        workdir = chooseDefaultProject(
            current = workdir,
            recent = recentProjectPaths,
            picked = workdirTouched,
            composing = composing,
            fallback = fallbackProject,
        )
    }

    // ── Project → location (Task 10) ─────────────────────────────────────────────────────────────
    fun pickProjectLocation(project: ProjectDto, path: String) {
        workdir = path
        workdirTouched = true
        error = null
        projectError = null
        projectConflict = null
        pendingLocationProject = null
        projectMenu = false
        catalogLocationsFor = null
        projectLocations = projectLocations + (projectLocationKey(projectHostKey, project.id) to path)
        onPrefsChange(currentPrefs())
    }

    fun applyProject(project: ProjectDto) {
        projectError = null
        projectConflict = null
        when (val loc = launchLocation(project, projectLocations[projectLocationKey(projectHostKey, project.id)])) {
            is LaunchLocation.Chosen -> pickProjectLocation(project, loc.path)
            is LaunchLocation.Choose -> {
                catalogLocationsFor = project.id
                projectMenu = true
            }
            LaunchLocation.NeedsLocation -> {
                // The existing path entry (typed path → validatePath, known folders, clone/create)
                // names the folder; registration happens when it picks.
                catalogLocationsFor = null
                pendingLocationProject = project
                projectMenu = true
            }
        }
    }

    // What the coroutines below report, read here.
    val alreadyIn = localized(Str.project_already_in, "%1\$s")
    val alreadyInOther = localized(Str.launch_already_in_other)
    val addFolderFailed = localized(Str.launch_add_folder_failed, "%1\$s")
    val saveDraftFailed = localized(Str.launch_save_draft_failed)
    val createSessionFailed = localized(Str.launch_create_session_failed)

    /** The omnibox picked [path] for a location-less project: register it, never silently move it. */
    fun registerLocation(project: ProjectDto, path: String) {
        val startedOn = currentHost
        scope.launch {
            val r = actions.addProjectLocation(project.id, path)
            // The host pill moved while the broker answered: that project (ids are per-broker) and
            // its location belong to the OLD host — neither apply nor remember them here.
            if (currentHost != startedOn) return@launch
            when (r) {
                is ProjectLocationResult.Added -> {
                    // The broker normalizes; prefer its spelling of the new location.
                    val paths = r.project.locations.map { it.path }
                    val added = paths.firstOrNull { it == path } ?: paths.singleOrNull() ?: path
                    pickProjectLocation(project, added)
                }
                is ProjectLocationResult.Conflict -> {
                    val owner = currentCatalog.firstOrNull { it.id == r.projectId }
                    projectError = owner?.let { formatCatalogText(alreadyIn, arrayOf(it.name)) } ?: alreadyInOther
                    projectConflict = owner?.let { it.id to path }
                }
                ProjectLocationResult.Failed -> projectError = formatCatalogText(addFolderFailed, arrayOf(project.name))
            }
        }
    }

    /** "Use <owner>": the conflicting path already belongs to [ownerId] — launch there instead. */
    fun useConflictOwner() {
        val (ownerId, path) = projectConflict ?: return
        val owner = catalog.firstOrNull { it.id == ownerId } ?: return
        if (owner.locations.any { it.path == path }) pickProjectLocation(owner, path) else applyProject(owner)
    }

    // A project (and a half-finished location registration) is per-broker: a host switch drops it.
    LaunchedEffect(selectedHost) {
        pendingLocationProject = null
        catalogLocationsFor = null
        projectError = null
        projectConflict = null
    }

    // Sidebar "+" on a project: preselect it once its host's catalog is showing. One-shot per
    // request: [onInitialProjectApplied] lets the shell consume it (so a remount never re-applies
    // over a draft), and a fresh "+" arrives as a new request that re-keys this flag.
    var initialProjectApplied by remember(initialProjectHost, initialProjectId) { mutableStateOf(false) }
    LaunchedEffect(initialProjectHost, initialProjectId, catalog, selectedHost, launcherRestoring) {
        if (initialProjectApplied || launcherRestoring || workspaceWorkdir != null) return@LaunchedEffect
        val id = initialProjectId?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        // Wait for the host pill to land on the project's host (ids are per-broker).
        if (!initialProjectHost.isNullOrBlank() && selectedHost != null && initialProjectHost != selectedHost) {
            return@LaunchedEffect
        }
        val project = catalog.firstOrNull { it.id == id } ?: return@LaunchedEffect
        initialProjectApplied = true
        applyProject(project)
        // Taken before the shell consumes the route: the PR is read once the project's row is showing.
        pendingPr = initialPrNumber?.takeIf { it > 0 }
        onInitialProjectApplied()
    }

    // ── The shared chat composer, wearing the launcher's clothes (cluster F7) ────────────────────
    // Solid fill, not chat's translucent one: the launcher sits ON surfaceContainerHigh, so a
    // translucent high fill would disappear; surfaceContainerLowest lifts the capsule off the page.
    val startSession = localized(Str.launch_start_session)
    val composerChrome = remember(cs, startSession) {
        ComposerChrome(
            tags = ComposerTags(
                card = "launcher_composer_card",
                input = "launcher_message",
                attach = "launcher_attach",
                mic = "launcher_mic",
                send = "launcher_submit",
                banner = "launcher_banner",
                slashItemPrefix = "launcher_slash_item_",
                stagedChipPrefix = "launcher_staged_",
            ),
            cardBackground = cs.surfaceContainerLowest,
            cardVerticalPadding = 14.dp,
            animatedFocusBorder = false,
            fieldMinHeight = 120.dp,
            fieldMaxHeight = 280.dp,
            fieldFontSize = 15.sp,
            fieldLineHeight = 22.sp,
            fieldMaxLines = 12,
            capitalizeSentences = true,
            slashInsideCard = true,
            // Pre-spawn there is no session to run a CONTROL command against, so every command is
            // offered and every pick just drops its text in (iOS SlashMenu showsActionGlyph:false).
            slashInsertOnly = true,
            transientLinesInsideCard = true,
            recordingTakeover = ComposerRecordingTakeover.FieldOnTouch,
            largeTouchSend = true,
            sendContentDescription = startSession,
            // A trailing space typed before the mic must not double up, and dictating into a
            // whitespace-only draft yields just the cleaned text (the launcher's rule since F6).
            dictationTrimsDraft = true,
        )
    }
    val composerActions = remember(actions) {
        ComposerActions(
            transcribeDraft = actions.transcribeDraft,
            loadGlossary = actions.fetchGlossary,
            transcribePartial = actions.transcribePartial,
            loadVoiceCaps = actions.loadVoiceCaps,
            checkEdit = actions.checkEdit,
            transcribeWarm = actions.transcribeWarm,
            openDictationStream = actions.openDictationStream,
        )
    }
    val hasProject = !workdir.isNullOrBlank()
    // A fresh host: the broker definitely has no projects, no catalog, no sessions, and nothing
    // (draft, sidebar "+", workspace tab) named one. Two big actions instead of a search over nothing.
    val firstRun = workspaceWorkdir == null && !launcherRestoring && projectsListed && knownProjects.isEmpty() &&
        catalog.isEmpty() && sessions.isEmpty() && workdir == null && initialProjectId.isNullOrBlank()
    // A project, but nothing to run it: no agent installed, or the spawn was refused for this one.
    val platform = LocalPlatform.current
    val hostIsThisComputer = remember(selectedHost) { actions.isThisComputer() }
    val folderDialogTitle = localized(Str.launch_choose_folder_title)
    val nativeFolderPicker: (suspend () -> String?)? =
        if (hostIsThisComputer) ({ platform.pickDirectory(folderDialogTitle) }) else null
    val needsAgentInstall = agentSetup != null && hasProject && (
        installedAgents?.isEmpty() == true ||
            (refusedAgent == agent && installedAgents?.contains(agent) != true)
        )
    // #152: the row shows for a single repo outside a workspace tab; what it picked is Start's source.
    val rowShown = repoInfo?.eligible == true && workspaceWorkdir == null && repoInfoFor == workdir
    val workPick = pick.copy(workIn = workIn)
    // An older broker lists names only, and has no folder state: the base list and the folder's branch come from its repo info.
    val rowBranches = projectBranches ?: if (!sourcesKnown) repoInfo?.let { legacyBranches(it) } else null
    val rowFolder = folderState ?: if (!sourcesKnown) ProjectFolderState(branch = repoInfo?.currentBranch) else null
    val target = if (rowShown) workTarget(workPick, rowBranches, rowFolder?.branch, branchPrefix, message.text.trim()) else null
    val conflict = if (rowShown) workConflict(workPick, target, rowBranches, rowFolder) else null
    // Send also waits for THIS workdir's repo info (the worktree decision is made from it), and, while the row asks
    // for something (a branch not picked yet, a way out of one git keeps elsewhere), for that choice.
    val canSend = hasProject && repoInfoFor == workdir && (message.text.isNotBlank() || staged.isNotEmpty()) &&
        (!rowShown || !sourcesKnown || (target != null && conflict == null))
    val canSaveDraft = hasProject && message.text.isNotBlank()
    fun doSaveDraft() {
        val wd = workdir
        if (!canSaveDraft || submitting || wd == null) return
        scope.launch {
            submitting = true
            error = null
            try {
                val id = onSaveDraft(wd.trim(), agent, model, reasoningLevel, message.text.trim(), activeDraftId)
                if (id != null) {
                    onClearDraft()
                    draftCleared = true
                    onBack()
                } else {
                    error = saveDraftFailed
                }
            } catch (e: Exception) {
                error = e.message ?: saveDraftFailed
            } finally {
                submitting = false
            }
        }
    }

    // Spawn → (upload staged files) → send first message. onSubmit does the broker work; success
    // clears the draft and hands the new id to [onOpenSession] where the caller wants it.
    fun doSubmit() {
        val wd = workdir
        if (!canSend || submitting || wd == null) return
        // No haptic here: the shared Composer's send path already fires the Confirm tick, and this
        // is only ever reached through it (the button and Enter are both the composer's).
        submitting = true
        error = null
        // A workspace tab joins the workspace's own checkout — never a new worktree beside it.
        val wantsWorktree = rowShown && workIn == WorkIn.Worktree
        val base = if (wantsWorktree) (target as? WorkTarget.NewBranch)?.base?.ifEmpty { null } else null
        // An older broker reads only the flag and the base, as before.
        val source = if (rowShown && sourcesKnown) sessionSource(target) else null
        // "Move the folder to main, then use it here": the folder moves first, at Start, and only then is the branch free.
        val moveFolderTo = if (source != null) workPick.folderTo else null
        val toUpload = staged.map {
            // Audio → "voice"; everything else null so the broker infers the kind from the MIME.
            StagedUpload(it.source, it.name, it.mime, if (it.mime.startsWith("audio")) "voice" else null)
        }
        // Cleared BEFORE the spawn, not after: a workspace tab flips to its chat (disposing this
        // screen) as soon as the broker binds it, and the dispose flush must not write the
        // just-sent text back. A failure re-arms the draft save.
        draftCleared = true
        // Card #75: one trace from this Send to the first reply on screen.
        PerfTrace.beginStart(wd.trim(), "agent" to agent, "model" to model, "worktree" to wantsWorktree, "files" to toUpload.size)
        val sentAgent = agent
        val sentModel = model
        val sentLevel = reasoningLevel
        val sentText = message.text.trim()
        val replaceDraftId = activeDraftId
        val sentMode = permissionMode
        val sentAccount = chosenAccount()
        // On the fleet's scope (see [submission]): the spawn finishes even if this screen is
        // recreated under it, and its outcome waits in [submission] for whichever launcher is on
        // screen when it lands (the effects below), since this one's may be gone by then.
        submitScope.launch {
            // A retained chip list (Android) outlives this screen, so the next launcher must not
            // open with this message's files. Kept only on a real failure, for the retry.
            var failed = false
            try {
                if (moveFolderTo != null) {
                    val moved = actions.switchFolder(wd.trim(), moveFolderTo)
                    if (moved?.status != "switched") {
                        throw IllegalStateException(localized(Str.launch_move_failed, moveFolderTo, moved?.message ?: moved?.status.orEmpty()))
                    }
                }
                val sessionId = onSubmit(
                    wd.trim(), sentAgent, sentModel, sentLevel, sentText,
                    toUpload, wantsWorktree, base, replaceDraftId, sentMode, sentAccount, source,
                )
                onClearDraft()
                submission.created = sessionId
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                failed = true
                submission.failure = e
            } finally {
                submission.inFlight = false
                if (!failed) staged.clear()
            }
        }
    }

    // A send's outcome, read by the launcher on screen when it lands — the one that sent it, or
    // the one a rotation put in its place.
    LaunchedEffect(submission.created) {
        val id = submission.created ?: return@LaunchedEffect
        submission.created = null
        draftCleared = true
        onOpenSession?.invoke(id)
    }
    LaunchedEffect(submission.failure) {
        val e = submission.failure ?: return@LaunchedEffect
        submission.failure = null
        draftCleared = false
        error = e.message ?: createSessionFailed
        // The chosen agent's CLI is not on the host: offer the install, not just the text.
        agentNotInstalled(e)?.let { kind ->
            if (agentSetup != null) {
                refusedAgent = kind.ifEmpty { agent }
                refusedMessage = e.message
                agentStatusesReload++
            }
        }
    }

    val hostPill: @Composable () -> Unit = {
        LauncherHostPill(
            hosts = hosts,
            selected = selectedHost,
            enabled = !launcherRestoring,
            pointer = pointer,
            onSelect = actions.setActiveHost,
        )
    }

    // ── One body, two shells: the chrome gate decides whether it sits inside a Scaffold ──────────
    val body: @Composable (Modifier) -> Unit = { outer ->
        BoxWithConstraints(
            outer
                .fillMaxSize()
                // The tone of the "Start a new session" card that opens it: set off from the
                // sidebar's frame, and not the chat's either.
                .background(cs.surfaceContainer)
                // The soft keyboard shrinks the scroll viewport (as the chat composer dock does),
                // so a long prompt's growing field scrolls into view instead of under the IME.
                // The Scaffold shell consumes its own padding first, so the nav bar isn't doubled.
                .windowInsetsPadding(WindowInsets.ime),
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = maxHeight)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = Space.lg, vertical = Space.xl),
                // A pointer window centres the short form in the pane; a phone keeps Android's
                // top-aligned column under the bar.
                verticalArrangement = if (pointer) Arrangement.Center else Arrangement.Top,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Column(
                    Modifier
                        .widthIn(max = LAUNCHER_MAX_WIDTH)
                        .fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(Space.lg),
                ) {
                    // Multi-host: which broker this session spawns on (defaults to the active host).
                    // A pointer window puts it top-right; touch keeps Android's under-the-heading pill.
                    if (hosts.size > 1 && pointer && workspaceWorkdir == null) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { hostPill() }
                    }
                    // No git banner here: git is optional and the sidebar already offers the install.

                    if (firstRun) {
                        FirstProjectScreen(
                            validatePath = actions.validatePath,
                            createLocalRepo = actions.createLocalRepo,
                            onProject = { path ->
                                workdir = path; workdirTouched = true; error = null; focusMessage = true
                            },
                            stacked = compact,
                            pickFolder = nativeFolderPicker,
                        )
                    } else {
                    // ── Hero: (mark) + "Let's build" + project heading-dropdown + worktree pill ──
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                        // Android's route mount leads with the mark; desktop's pane sits inside a
                        // shell that already brands the window, so it keeps its lean hero.
                        if (standalone) {
                            Spacer(Modifier.height(Space.sm))
                            Icon(
                                painter = painterResource(Res.drawable.mux_logo),
                                contentDescription = null,
                                tint = cs.onSurface.copy(alpha = 0.9f),
                                modifier = Modifier.size(40.dp),
                            )
                            Spacer(Modifier.height(Space.md))
                        }
                        // The install panel brings its own heading; the project name alone stays.
                        if (!needsAgentInstall) {
                            Text(localized(Str.launch_title), color = cs.onSurface, fontSize = 28.sp, fontWeight = FontWeight.SemiBold)
                            // #152's prototype: 26 dp from the title's baseline to the project's capitals.
                            Spacer(Modifier.height(11.dp))
                        }
                        // Project name IS the dropdown (iOS projectPicker / web heading-variant
                        // parity). The Box is the ANCHOR: where a pointer drives, the shared picker
                        // renders as a dropdown that must hang off this heading.
                        // A workspace tab is locked to its directory: the folder caption under the
                        // composer names it, so there is no project dropdown here.
                        if (workspaceWorkdir == null) Box(
                            Modifier.onSizeChanged { projectHeadingWidth = with(density) { it.width.toDp() } },
                        ) {
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(Space.sm))
                                    // Gated like the agent/model/effort controls: a project pick
                                    // DURING the restore window (draft.workdir != null) would be
                                    // clobbered by the restore effect settling — ignore taps until
                                    // restore lands.
                                    .clickable(enabled = !launcherRestoring) {
                                        catalogLocationsFor = null
                                        pendingLocationProject = null
                                        projectMenu = true
                                    }
                                    .padding(horizontal = Space.sm, vertical = Space.xs)
                                    .testTag("launcher_project_field"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(Space.xs),
                            ) {
                                val owner = if (useCatalog) workdir?.let { projectOwning(catalog, it) } else null
                                if (owner != null) {
                                    ProjectImage(ProjectRef(projectHostKey, owner), loadCatalogImage, size = 18.dp) {}
                                }
                                Text(
                                    owner?.name ?: workdir?.let { formatWorkdir(it, home) } ?: localized(Str.launch_choose_project),
                                    color = cs.onSurfaceVariant,
                                    fontSize = 17.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    modifier = Modifier.testTag("launcher_project_label"),
                                )
                                Icon(
                                    Icons.Filled.KeyboardArrowDown,
                                    contentDescription = localized(Str.launch_select_project),
                                    tint = cs.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                            // Forge-aware project picker (known projects + typed path +
                            // clone/create): a bottom sheet on a touch device, an anchored
                            // dropdown wherever a pointer drives (cluster F5).
                            ProjectPicker(
                                expanded = projectMenu,
                                current = workdir.orEmpty(),
                                projects = projects,
                                home = home,
                                actions = actions,
                                onPick = { path ->
                                    val pending = pendingLocationProject
                                    if (pending != null) {
                                        registerLocation(pending, path)
                                    } else {
                                        workdir = path; workdirTouched = true; error = null; projectError = null; projectConflict = null
                                    }
                                },
                                onDismiss = { projectMenu = false; pendingLocationProject = null; catalogLocationsFor = null },
                                activity = pickerActivity,
                                anchorWidth = projectHeadingWidth,
                                pickFolder = nativeFolderPicker,
                                // One picker: the catalog's projects when the host has one — except
                                // while a location-less project waits for a folder, which is path entry.
                                catalog = if (useCatalog && pendingLocationProject == null) catalog else emptyList(),
                                catalogHostKey = projectHostKey,
                                loadCatalogImage = loadCatalogImage,
                                catalogLocationsFor = catalogLocationsFor?.let { id -> catalog.firstOrNull { it.id == id } },
                                onCatalogProject = { applyProject(it) },
                                onCatalogLocation = { p, path -> pickProjectLocation(p, path) },
                                onCatalogLocationsBack = { catalogLocationsFor = null },
                                retainKey = "launcher.project-search:$retainKey",
                            )
                        }
                        pendingLocationProject?.let { p ->
                            Text(
                                localized(Str.launch_choose_folder_for, p.name),
                                color = cs.onSurfaceVariant,
                                fontSize = 12.sp,
                                modifier = Modifier.testTag("launcher_project_pending"),
                            )
                        }
                        projectError?.let {
                            Text(
                                it,
                                color = cs.error,
                                fontSize = 12.sp,
                                modifier = Modifier.testTag("launcher_project_error"),
                            )
                        }
                        projectConflict?.let { (ownerId, _) ->
                            val ownerName = catalog.firstOrNull { it.id == ownerId }?.name
                            if (ownerName != null) {
                                TextButton(
                                    onClick = { useConflictOwner() },
                                    modifier = Modifier.testTag("launcher_project_use_owner"),
                                ) { Text(localized(Str.launch_use_owner, ownerName), fontSize = 12.sp) }
                            }
                        }
                        if (hosts.size > 1 && !pointer && workspaceWorkdir == null) {
                            Spacer(Modifier.height(Space.sm))
                            hostPill()
                        }
                    }

                    // ── The composer card IS the shared chat Composer (cluster F7) ──────────────
                    // Only the pills below are the launcher's own; the capsule, the staged strip,
                    // the field + its key policy, the "/" menu, attach/mic/send and the recording
                    // takeover all come from `ui/chat/Composer`.
                    val pickModel: (String?) -> Unit = { newModel ->
                        model = newModel
                        launcherModels = if (newModel != null) {
                            launcherModels + (agent to newModel)
                        } else {
                            launcherModels - agent
                        }
                        onPrefsChange(currentPrefs())
                    }
                    val pickEffort: (String) -> Unit = { level ->
                        reasoningLevel = level
                        launcherReasoning = launcherReasoning + (agent to level)
                        onPrefsChange(currentPrefs())
                    }
                    // ONE pill for who runs the chat and how: the agent row sits at the top of the
                    // run-settings menu, the models and effort below it, the account and mode last.
                    val agentHeader: @Composable (Boolean) -> Unit = { sheet ->
                        dev.supermux.ui.chat.AgentSwitcher(
                            agents = agents,
                            selected = agent,
                            enabled = !launcherRestoring,
                            sheet = sheet,
                            onSelect = { a ->
                                agent = a
                                onPrefsChange(currentPrefs())
                            },
                        )
                    }
                    val pickPermission: (String) -> Unit = { id ->
                        permissionMode = id
                        launcherPermissionModes = launcherPermissionModes + (agent to id)
                        onPrefsChange(currentPrefs())
                    }
                    // The chat composer's own run-settings pill: model + effort behind one menu.
                    val runSettingsControl: @Composable (Modifier) -> Unit = { mod ->
                        Box(mod.testTag("launcher_model_picker")) {
                            RunSettingsControl(
                                pointer = pointer,
                                compact = compact,
                                open = modelMenu,
                                onOpenChange = { open -> if (!open || !launcherRestoring) modelMenu = open },
                                agent = agent,
                                models = models,
                                modelCurrent = model,
                                onPickModel = { id -> pickModel(id.ifBlank { null }) },
                                reasoning = if (reasoningVisible && reasoningLevels.size > 1) {
                                    ReasoningResponse(agent = agent, current = reasoningLevel, levels = reasoningLevels)
                                } else {
                                    null
                                },
                                reasoningCurrent = reasoningLevel,
                                onPickReasoning = pickEffort,
                                fastMode = null,
                                onToggleFast = {},
                                permission = permissionCatalog[agent].orEmpty().takeIf { it.isNotEmpty() }?.let {
                                    dev.supermux.ui.chat.RunSettingsPermission(it, permissionMode, pickPermission)
                                },
                                header = agentHeader,
                                account = if (dev.supermux.ui.accounts.hasAccountChoice(accounts, agent)) {
                                    dev.supermux.ui.chat.RunSettingsAccount(
                                        accounts = dev.supermux.ui.accounts.accountsFor(accounts.orEmpty(), agent),
                                        selectedId = account,
                                        onSelect = { account = it },
                                    )
                                } else {
                                    null
                                },
                            )
                        }
                    }
                    // …and its permission control: a quiet shield at the agent's default, tinted otherwise.
                    val permissionsControl: @Composable () -> Unit = {
                        val modes = permissionCatalog[agent].orEmpty()
                        val currentMode = modes.find { it.id == permissionMode } ?: modes.find { it.default }
                        if (modes.isNotEmpty() && currentMode?.default == false) {
                            Box(Modifier.testTag("launcher_permissions_picker")) {
                                PermissionControl(
                                    modes = modes,
                                    sessionMode = permissionMode,
                                    pointer = pointer,
                                    compact = compact,
                                    open = permissionMenu,
                                    onOpenChange = { open -> if (!open || !launcherRestoring) permissionMenu = open },
                                    onPick = pickPermission,
                                )
                            }
                        }
                    }
                    val saveDraftButton: @Composable () -> Unit = {
                        // A workspace tab keeps its draft in the tab itself — no draft session.
                        if (workspaceWorkdir == null) TextButton(
                            onClick = { doSaveDraft() },
                            enabled = canSaveDraft && !submitting,
                            modifier = Modifier.testTag("launcher_save_draft"),
                        ) {
                            Text(localized(Str.launch_save_draft), fontSize = 12.sp, color = cs.onSurfaceVariant)
                        }
                    }

                    // #128: focus waits for the composer to be on screen (not while an agent install takes its place).
                    val composerShown = !(needsAgentInstall && agentSetup != null)
                    LaunchedEffect(focusMessage, composerShown) {
                        if (!focusMessage || !composerShown) return@LaunchedEffect
                        withFrameNanos { }
                        runCatching { messageFocus.requestFocus() }
                        focusMessage = false
                    }
                    if (needsAgentInstall && agentSetup != null) {
                        InstallAgentPanel(
                            actions = agentSetup,
                            stacked = compact,
                            message = refusedMessage?.takeIf { refusedAgent == agent },
                            onStatusesChanged = { list ->
                                agentStatuses = list
                                // The refused agent is installed now: the refusal is history.
                                if (list.any { it.kind == refusedAgent && it.installed }) {
                                    if (error == refusedMessage) error = null
                                    refusedAgent = null
                                    refusedMessage = null
                                }
                            },
                        )
                    } else Composer(
                        // Both text APIs bound: the launcher owns a TextFieldValue because a draft
                        // restore, a "/" insert and a dictation append must land the caret at the
                        // end, which the String field cannot express.
                        draft = message.text,
                        onDraftChange = { message = TextFieldValue(it, TextRange(it.length)); error = null },
                        value = message,
                        onValueChange = { message = it; error = null },
                        sending = submitting,
                        agentWorking = false,
                        onSend = { _, _ -> doSubmit() },
                        onInterrupt = {},
                        onTranscribeAudio = actions.transcribeAudio,
                        actions = composerActions,
                        commands = launcherCommands,
                        placeholder = localized(Str.launch_placeholder),
                        chrome = composerChrome,
                        staging = ComposerStaging(
                            files = staged,
                            onStage = { picked ->
                                stagedIdGen += 1
                                retained?.launcherNextId = stagedIdGen
                                staged.add(
                                    ComposerStagedFile(
                                        stagedIdGen, picked.name, picked.mime, picked.source, picked.preview,
                                    ),
                                )
                            },
                            onRemove = { file -> staged.removeAll { it.id == file.id } },
                        ),
                        pickRequester = LAUNCHER_PICK_REQUESTER,
                        micCapture = micCapture,
                        // The launcher paints this line itself, in its own column BELOW
                        // `launcher_error` — where it has always been.
                        onMicError = { micError = it },
                        sendEnabled = canSend && !submitting,
                        focusRequester = messageFocus,
                        sendProgress = submitting,
                        toolbar = { composer ->
                            if (pointer) {
                                // Desktop's ONE toolbar: + · agent · run settings · permission | mic · draft · send.
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        composer.Attach()
                                        runSettingsControl(Modifier.weight(1f, fill = false))
                                        permissionsControl()
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        composer.Mic()
                                        saveDraftButton()
                                        composer.Send()
                                    }
                                }
                            } else {
                                // Android's two thumb-reachable rows: pickers, then actions.
                                Spacer(Modifier.height(10.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(Space.xs),
                                ) {
                                    runSettingsControl(Modifier.weight(1f, fill = false))
                                    permissionsControl()
                                }
                                Spacer(Modifier.height(10.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(Space.sm),
                                ) {
                                    composer.Attach()
                                    composer.Mic()
                                    Spacer(Modifier.weight(1f))
                                    saveDraftButton()
                                    composer.Send()
                                }
                            }
                        },
                    )

                    // The install panel already says the refusal; don't say it twice.
                    error?.takeIf { !(needsAgentInstall && it == refusedMessage) }?.let {
                        Text(it, color = cs.error, fontSize = 12.sp, modifier = Modifier.testTag("launcher_error"))
                    }
                    micError?.let {
                        Text(it, color = cs.error, fontSize = 12.sp, modifier = Modifier.testTag("launcher_mic_error"))
                    }

                    // #152: where the session works and on which branch, and, under it, where the work lands and where
                    // pushes go. A folder that isn't a repository says so instead.
                    val rowWorkdir = workdir
                    val notGit = workspaceWorkdir == null && rowWorkdir != null && repoInfoFor == rowWorkdir && repoInfo?.isGitRepo == false
                    if (rowShown && rowWorkdir != null) {
                        val owner = if (useCatalog) projectOwning(catalog, rowWorkdir) else null
                        val shownPath = formatWorkdir(rowWorkdir, home)
                        LauncherWorkRow(
                            pointer = pointer,
                            projectName = owner?.name ?: shownPath,
                            projectPath = shownPath,
                            pick = workPick,
                            branches = rowBranches,
                            loading = branchesLoading,
                            folder = rowFolder,
                            prefix = branchPrefix,
                            message = message.text.trim(),
                            fetchedBase = repoInfo?.repoRoot?.let { it in fetchedRepos } == true,
                            nowMs = Clock.System.now().toEpochMilliseconds(),
                            legacy = !sourcesKnown,
                            onPick = { p ->
                                pick = p
                                pickFor = rowWorkdir
                                prLinkFailed = null
                            },
                            onWorkIn = { pickWorkIn(it) },
                            onOpenBranches = { refreshBranches() },
                            modifier = Modifier.underTheComposer(),
                            notRemembered = workInNotSaved == rowWorkdir,
                            prs = projectPrs,
                            lookupPr = { ref -> actions.projectPr(rowWorkdir, ref) },
                            onOpenSession = onOpenSession,
                            prLink = prLinkFailed,
                        )
                    } else if (notGit && rowWorkdir != null) {
                        NotGitSummary(formatWorkdir(rowWorkdir, home), Modifier.underTheComposer())
                    }

                    // Folder caption — a calm restatement of the resolved workdir (none yet → none), where the row
                    // above doesn't already say it.
                    val captionText = if (rowShown || notGit) null else workspaceLabel ?: workdir?.let { formatWorkdir(it, home) }
                    if (captionText != null) Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Filled.FolderOpen,
                            contentDescription = null,
                            tint = cs.onSurfaceVariant.copy(alpha = 0.7f),
                            modifier = Modifier.size(14.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            captionText,
                            color = cs.onSurfaceVariant,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("launcher_workdir_caption"),
                        )
                    }
                    } // !firstRun

                    // #169: a conversation already had in a terminal on this machine is continued, not retyped.
                    if (onImportSessions != null && workspaceWorkdir == null) {
                        Spacer(Modifier.height(Space.md))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                            TextButton(onClick = onImportSessions, modifier = Modifier.testTag("launcher_import_sessions")) {
                                Text(localized(Str.launch_import_sessions), fontSize = 13.sp)
                            }
                        }
                    }
                }
            }
        }
    }

    if (chrome) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(localized(Str.launch_new_session), color = cs.onSurface) },
                    navigationIcon = {
                        IconButton(onClick = onBack, modifier = Modifier.testTag("launcher_back")) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = localized(Str.launch_back),
                                tint = cs.onSurface,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = cs.surfaceContainerHigh),
                    modifier = Modifier.testTag("launcher_top_bar"),
                )
            },
            containerColor = cs.surfaceContainerHigh,
        ) { innerPadding ->
            body(Modifier.padding(innerPadding).consumeWindowInsets(innerPadding))
        }
    } else {
        body(Modifier)
    }
}

/**
 * Compact host chip (identity dot + short host name + chevron) — the launcher's host selector,
 * shown only with >1 paired host (spec §5). Picks which broker the new session spawns on. A pointer
 * gets desktop's borderless-on-surfaceContainer chip; touch keeps Android's outlined pill.
 */
@Composable
private fun LauncherHostPill(
    hosts: List<HostView>,
    selected: String?,
    enabled: Boolean,
    pointer: Boolean,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val haptic = rememberHaptics()
    var expanded by remember { mutableStateOf(false) }
    val current = hosts.firstOrNull { it.recordId == selected } ?: hosts.firstOrNull() ?: return
    Box {
        Row(
            modifier = modifier
                .clip(RoundedCornerShape(20.dp))
                .background(cs.surfaceContainerHighest)
                .border(1.dp, cs.outline, RoundedCornerShape(20.dp))
                .clickable(enabled = enabled) { haptic.perform(HapticKind.Tick); expanded = true }
                .padding(
                    start = if (pointer) 8.dp else 11.dp,
                    end = if (pointer) 8.dp else 11.dp,
                    top = if (pointer) 4.dp else 5.dp,
                    bottom = if (pointer) 4.dp else 5.dp,
                )
                .testTag("launcher_host_pill"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (pointer) 5.dp else 6.dp),
        ) {
            HostDot(current.colorIndex, size = if (pointer) 8.dp else 9.dp)
            Text(current.shortLabel, color = cs.onSurface, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1)
            Icon(
                Icons.Filled.KeyboardArrowDown,
                contentDescription = localized(Str.launch_select_host),
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(if (pointer) 14.dp else 12.dp),
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.testTag("launcher_host_menu"),
        ) {
            hosts.forEach { h ->
                // Both hosts' row tags kept AND both reachable without `useUnmergedTree`: a
                // DropdownMenuItem MERGES its subtree, so Android's tag nested in `text` used to be
                // invisible to the merged semantics tree. It now sits on a plain (non-merging) Box
                // around the item, which stays a node of its own.
                Box(Modifier.testTag("launcher_host_${h.recordId}")) {
                    DropdownMenuItem(
                        leadingIcon = { HostDot(h.colorIndex, size = if (pointer) 9.dp else 10.dp) },
                        text = { Text(if (h.online) h.displayLabel.localizedHost() else localized(Str.project_host_offline, h.displayLabel.localizedHost())) },
                        onClick = { onSelect(h.recordId); expanded = false },
                        modifier = Modifier.fillMaxWidth().testTag("launcher_host_item_${h.recordId}"),
                    )
                }
            }
        }
    }
}

/** A launcher's project picker: open, and what it was opened for (`rememberRetained`, #89). */
private class LauncherPicker {
    var open by mutableStateOf(false)
    var catalogLocationsFor by mutableStateOf<String?>(null)
    var pendingLocation by mutableStateOf<ProjectDto?>(null)
}

/**
 * A launcher's send, kept outside its composition (`rememberRetained`, card #89): whether one is in
 * flight, and its outcome until a launcher on screen reads it.
 */
private class LauncherSubmission {
    var inFlight by mutableStateOf(false)
    var created by mutableStateOf<String?>(null)
    var failure by mutableStateOf<Exception?>(null)
}

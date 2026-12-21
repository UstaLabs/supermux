package dev.supermux.state

import dev.supermux.state.AgentReplyEvent
import dev.supermux.host.HostSnapshot
import dev.supermux.host.HostSnapshotStore
import dev.supermux.host.recentLogs
import dev.supermux.host.HostView
import dev.supermux.host.PairedHost
import dev.supermux.host.PairedHostStore
import dev.supermux.host.PairingPayload
import dev.supermux.host.WorkspaceViewingSnapshot
import dev.supermux.host.framesForSnapshot
import dev.supermux.host.hostViewsFrom
import dev.supermux.host.isPrivateLanUrl
import dev.supermux.net.TokenCheck
import dev.supermux.host.isLegacyHostDisplayName
import dev.supermux.host.mergeSessions
import dev.supermux.host.previousHostClearSessionId
import dev.supermux.net.AgentModelsResponse
import dev.supermux.net.HostRequirements
import dev.supermux.net.InstallGitResult
import dev.supermux.net.WorktreeDeleteResultDto
import dev.supermux.net.ArchivedDto
import dev.supermux.net.BrokerApi
import dev.supermux.util.TransportPolicy
import dev.supermux.net.HostIdentity
import dev.supermux.net.PairClaimResult
import dev.supermux.pairing.ClaimRedemption
import dev.supermux.pairing.redeem
import dev.supermux.media.AttachmentMedia
import dev.supermux.work.AudioPlayer
import dev.supermux.work.DownloadCenter
import dev.supermux.work.DownloadedFile
import dev.supermux.proto.AgentStatus
import dev.supermux.proto.Attachment
import dev.supermux.proto.ClientFrame
import dev.supermux.proto.LogEntry
import dev.supermux.proto.ProjectDto
import dev.supermux.proto.SessionInfo
import dev.supermux.proto.NotificationPrefs
import dev.supermux.proto.NotificationPrefsPatch
import dev.supermux.proto.NotifyLevel
import dev.supermux.net.AddCommentBody
import dev.supermux.net.AddDeviceResponse
import dev.supermux.net.AddViewBody
import dev.supermux.net.AgentInstallJob
import dev.supermux.net.AgentInstallStatus
import dev.supermux.net.AgentLoginState
import dev.supermux.net.AppConfigDto
import dev.supermux.net.TranscribeResponse
import dev.supermux.net.ChunkSource
import dev.supermux.net.ClaudeResetResult
import dev.supermux.net.CodexResetResult
import dev.supermux.net.CreateProxyResponse
import dev.supermux.net.CuratorSettingsResponse
import dev.supermux.net.DeviceDto
import dev.supermux.net.DisplayStream
import dev.supermux.net.DraftAttachmentDto
import dev.supermux.net.FinishReadiness
import dev.supermux.net.ForgeConnection
import dev.supermux.net.ForgeConnectionsResponse
import dev.supermux.net.ForgeSearchResponse
import dev.supermux.net.BlobText
import dev.supermux.net.FsDiffResult
import dev.supermux.net.FsRefsResult
import dev.supermux.net.FsSearchResult
import dev.supermux.net.GitBranches
import dev.supermux.net.GitOpResult
import dev.supermux.net.GitSwitchResult
import dev.supermux.net.LspInstallResult
import dev.supermux.net.LspMutationResult
import dev.supermux.net.LspServer
import dev.supermux.net.ModelInfo
import dev.supermux.net.ModelsResponse
import dev.supermux.net.OpenCodeOAuthStart
import dev.supermux.net.OpenCodeProvider
import dev.supermux.net.PADto
import dev.supermux.net.PairUrl
import dev.supermux.net.PathValidation
import dev.supermux.net.ProxyDto
import dev.supermux.net.ReasoningResponse
import dev.supermux.net.RepoInfo
import dev.supermux.net.BranchPrefixSetting
import dev.supermux.net.OpenPrList
import dev.supermux.net.OpenPrRead
import dev.supermux.net.ProjectFolderState
import dev.supermux.net.ProjectPrefs
import dev.supermux.net.SessionSourceBody
import dev.supermux.net.ReviewComment
import dev.supermux.net.Walkthrough
import dev.supermux.net.ReviewSubmitResult
import dev.supermux.net.RunUpdateResult
import dev.supermux.net.ScrcpyClient
import dev.supermux.net.TerminalClient
import dev.supermux.net.TerminalSummary
import dev.supermux.net.UpdateStatus
import dev.supermux.net.UsageResponse
import dev.supermux.net.VncClient
import dev.supermux.host.workspaceForSession
import dev.supermux.proto.ActivityEvent
import dev.supermux.proto.FinishJobDto
import dev.supermux.proto.LayoutNodeDto
import dev.supermux.proto.ServerFrame
import dev.supermux.proto.SlashCommand
import dev.supermux.proto.ViewDto
import dev.supermux.proto.WorkspaceDto
import dev.supermux.session.HandoffPrefill
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.serialization.json.JsonObject
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * Multi-host orchestrator for the desktop client (spec §5) — the desktop analogue of Android's
 * multi-host `AppViewModel`, built as a thin layer OVER the existing single-host [HostStore]
 * rather than a rewrite of it. One [HostStore] (its own BrokerApi + control WS + reducer) per
 * paired host in the [store]; their per-host `sessions`/`messages`/`agentState`/`agentReplies` flows
 * are folded into merged, recordId-tagged StateFlows the fleet list renders. Session ids are
 * globally unique across hosts, so the merge is a straight fold (see [mergeSessions]).
 *
 * Routing mirrors Android: per-session operations target the OWNING host's [HostStore] (via
 * [appFor]); host-global operations (spawn/settings) target the ACTIVE host ([activeApp]). Existing
 * single-host desktop users are migrated to `PairedHost[0]` before this is built (see
 * host-store migration from a legacy single-host config).
 *
 * @param appFactory builds one host's [HostStore] `(effectiveUrl, token, onConnectionChange)`;
 *   the production default opens a live connection, tests inject `connectOnInit = false` apps.
 * @param claimOverride / hostProbeOverride injectable network seams for the add-host flow so
 *   add-host logic unit-tests without a live broker; default to a throwaway [BrokerApi] over [http].
 */
class FleetStore(
    val store: PairedHostStore,
    scope: CoroutineScope,
    private val deps: HostStoreDeps,
    private val nowMs: () -> Long = { deps.nowMs() },
    private val http: HttpClient = deps.httpFactory(null),
    walkthroughSeam: WalkthroughSeam<*>? = null,
    private val appFactory: (url: String, token: String, onConnectionChange: (Boolean) -> Unit) -> HostStore =
        { url, token, onConn -> HostStore(url, token, scope, deps, onConnectionChange = onConn, walkthroughSeam = walkthroughSeam) },
    private val claimOverride: (suspend (url: String, secret: String, deviceName: String) -> PairClaimResult?)? = null,
    private val hostProbeOverride: (suspend (url: String) -> HostIdentity?)? = null,
    private val localHostDisplayName: () -> String = { "Host" },
    /** Per-host offline-session cache (spec §5). When present, each host's last-known live
     *  sessions seed the merged list BEFORE any socket opens, so a host that is offline at
     *  launch renders its last snapshot instead of an empty group; the first live Snapshot
     *  overwrites the seed, and a forgotten host's cache is dropped. */
    private val snapshots: HostSnapshotStore? = null,
) {
    /** One host's live connection: its [HostStore] plus the flow-collector jobs folding it in. */
    private class HostConn(val app: HostStore, val jobs: MutableList<Job> = mutableListOf())

    // Own child scope (supervised, parented to the caller's) so [close] stops the folds without
    // tearing down the caller's scope, and one failed fold never cancels its siblings.
    private val fleetScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    private val lock = SynchronizedObject()

    /** The UI state that outlives a recreation or a layout swap (see [RetainedUiState]); its work stops with [close]. */
    val retainedUi = RetainedUiState(fleetScope)

    /**
     * The app's downloads (#95). On [fleetScope], so a download outlives the screen that started it — leaving a chat,
     * closing a viewer or a tab — and ends only with [close], when the app closes.
     */
    val downloads = DownloadCenter(fleetScope)

    /**
     * The app's audio player (#118): what plays outlives the chat that started it, a rotation and a layout change,
     * and stops with [close]. The shell installs the platform's outputs ([AudioPlayer.useOutputs]).
     */
    val audio = AudioPlayer()

    // Insertion-ordered so the merged list / active-fallback follow the store's host order.
    private val conns = LinkedHashMap<String, HostConn>()
    private val sessionsByHost = LinkedHashMap<String, List<SessionInfo>>()
    private val messagesByHost = HashMap<String, Map<String, List<LogEntry>>>()
    private val agentByHost = HashMap<String, Map<String, AgentStatus>>()
    private val lastReadByHost = HashMap<String, Map<String, String>>()
    private val archivedByHost = HashMap<String, List<ArchivedDto>>()
    private val projectsByHost = HashMap<String, List<ProjectDto>>()
    private val workspacesByHost = HashMap<String, List<WorkspaceDto>>()
    private val archivedWorkspacesByHost = HashMap<String, List<WorkspaceDto>>()
    private val usageByHost = HashMap<String, UsageResponse?>()
    private val onlineHosts = HashMap<String, Boolean>()
    /** #200: hosts whose broker answered that it no longer knows this device's token. Shown as "pair again". */
    private val rejectedHosts = HashSet<String>()
    /** #200: when each offline host's token was last asked about, so a reconnect loop asks at most once a minute. */
    private val tokenCheckedAt = HashMap<String, Long>()
    private var lastViewingHost: String? = null
    private var viewingSnapshot: WorkspaceViewingSnapshot? = null

    /**
     * sessionId → the record the launcher's first message was ARMED on.
     *
     * The composer consumes it from the chat that opens, and until `session_added` has landed
     * `_sessionHost` does not know the new id yet — so [appFor]'s "the active host" fallback would
     * ask the WRONG broker, get null, and the `LaunchedEffect(sessionKey)` behind it never runs
     * again: the message the user typed into the launcher would be silently dropped. Consuming
     * through the ARMING host removes the guess. Entries are one-shot (dropped on consume) and
     * pruned when the host is forgotten.
     */
    private val pendingFirstHost = HashMap<String, String>()


    // ── Merged per-host projections (Android AppViewModel parity) ───────────────────
    // Everything the screens read off ONE object. Session/workspace/view ids are globally unique
    // across hosts, so each fan-in is a straight fold in host order.

    /** Live [HostStore]s, republished whenever [conns] changes — the driver for the folds below. */
    private val hostApps = MutableStateFlow<List<HostStore>>(emptyList())

    /** #191: every live [HostStore], for what runs once per connected broker (sessions using this device's tabs). */
    val hostStores: StateFlow<List<HostStore>> = hostApps.asStateFlow()

    /**
     * The same connection set as [hostApps], with each app's record id captured IN THE SAME
     * snapshot of [conns]. A per-record fold keyed off this cannot lose a host across a
     * connection swap (a lookup of the id after the fact could race the swap and come back null).
     */
    private val hostAppsByRecord = MutableStateFlow<List<Pair<String, HostStore>>>(emptyList())

    // ── Snapshot-then-publish ────────────────────────────────────────────────────────────────
    // Assigning a `MutableStateFlow` RESUMES its collectors inline, on the assigning thread. A
    // collector can take a lock of its own on the way — Compose's frame dispatcher does — while the
    // thread holding THAT lock is calling back into this store and wants [lock]. Publishing under
    // [lock] closes that cycle. So every fold now COMPUTES its new values under the lock into a
    // [Publication] and the caller assigns them once the lock is released. Same values, same order;
    // only the moment of the assignment moves.

    /** New values for the merged flows, staged under [lock] and assigned by [emit] after it. */
    private class Publication {
        var sessions: List<SessionInfo>? = null
        var sessionHost: Map<String, String>? = null
        var messages: Map<String, List<LogEntry>>? = null
        var agent: Map<String, AgentStatus>? = null
        var lastRead: Map<String, String>? = null
        var archived: List<ArchivedDto>? = null
        var projects: List<HostProject>? = null
        var workspaceHost: Map<String, String>? = null
        var hostViews: List<HostView>? = null
        var apps: List<HostStore>? = null
        var appsByRecord: List<Pair<String, HostStore>>? = null
        /** Nullable value → a flag, so "publish null usage" is distinguishable from "not staged". */
        var usageStaged: Boolean = false
        var usage: UsageResponse? = null
        var activeHostStaged: Boolean = false
        var activeHost: String? = null
    }

    private fun Publication.emit() {
        activeHost.let { if (activeHostStaged) _activeHost.value = it }
        apps?.let { hostApps.value = it }
        appsByRecord?.let { hostAppsByRecord.value = it }
        sessions?.let { _sessions.value = it }
        sessionHost?.let { _sessionHost.value = it }
        messages?.let { _messages.value = it }
        agent?.let { _agentState.value = it }
        lastRead?.let { _lastRead.value = it }
        archived?.let { _archivedSessions.value = it }
        projects?.let { _projects.value = it }
        workspaceHost?.let { _workspaceHost.value = it }
        hostViews?.let { _hostViews.value = it }
        if (usageStaged) _usageSnapshot.value = usage
    }

    /**
     * Run [block] under [lock], then publish whatever it staged OUTSIDE the lock.
     *
     * Use it at the OUTERMOST entry point only — a nested call would emit while the outer lock is
     * still held, which is the very thing this exists to prevent. Inner helpers take the
     * [Publication] and stay lock-only (`stage*`).
     */
    private inline fun publishing(block: (Publication) -> Unit) {
        val pub = Publication()
        synchronized(lock) { block(pub) }
        pub.emit()
    }

    /** Stage the live app list. Callers hold [lock]. */
    private fun stageApps(pub: Publication) {
        pub.apps = conns.values.map { it.app }
        pub.appsByRecord = conns.entries.map { it.key to it.value.app }
        // The active host's usage snapshot is keyed on the connection set too (E6).
        stageUsage(pub)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Suppress("UNCHECKED_CAST")
    private fun <T> eachHost(select: (HostStore) -> Flow<T>): Flow<List<T>> =
        hostApps.flatMapLatest { apps ->
            if (apps.isEmpty()) {
                flowOf(emptyList())
            } else {
                // `combine` reifies its element type, so erase to Any? and cast the row back.
                combine(apps.map { select(it) as Flow<Any?> }) { row -> row.toList() as List<T> }
            }
        }

    private fun <K, V> mergedMap(select: (HostStore) -> StateFlow<Map<K, V>>): StateFlow<Map<K, V>> =
        eachHost(select)
            .map { parts -> LinkedHashMap<K, V>().also { out -> parts.forEach { out.putAll(it) } } as Map<K, V> }
            .stateIn(fleetScope, SharingStarted.Eagerly, emptyMap())

    private fun <T> mergedList(select: (HostStore) -> StateFlow<List<T>>): StateFlow<List<T>> =
        eachHost(select).map { it.flatten() }.stateIn(fleetScope, SharingStarted.Eagerly, emptyList())

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> mergedEvents(select: (HostStore) -> Flow<T>): Flow<T> =
        hostApps.flatMapLatest { apps -> apps.map(select).merge() }

    val workspaces: StateFlow<List<WorkspaceDto>> = mergedList { it.workspaces }
    val archivedWorkspaces: StateFlow<List<WorkspaceDto>> = mergedList { it.archivedWorkspaces }
    /** Some host's archived list is still on its way after a `lazyArchived` snapshot (card #54). */
    val archivedPending: StateFlow<Boolean> =
        eachHost { it.archivedPending }.map { pending -> pending.any { it } }.stateIn(fleetScope, SharingStarted.Eagerly, false)
    /**
     * Whether the fleet holds no sessions at all (#128): null until some host's first snapshot has said what it holds,
     * then true only if no host has any (a host seeded from the offline cache counts its cached sessions). Read from
     * each host's own state, so it never sees a host as loaded before its sessions are there.
     */
    val noSessions: StateFlow<Boolean?> =
        eachHost { it.state }.map { states ->
            if (states.none { it.snapshotLoaded }) null else states.all { it.sessions.isEmpty() }
        }.stateIn(fleetScope, SharingStarted.Eagerly, null)
    val displays: StateFlow<List<DisplayStream>> = mergedList { it.displays }
    val activity: StateFlow<Map<String, List<ActivityEvent>>> = mergedMap { it.activity }
    val agentErrors: StateFlow<Map<String, ServerFrame.AgentError>> = mergedMap { it.agentErrors }
    val bgTasks: StateFlow<Map<String, List<ServerFrame.BgTask>>> = mergedMap { it.bgTasks }
    val subagents: StateFlow<Map<String, List<dev.supermux.proto.Subagent>>> = mergedMap { it.subagents }
    /** #143: every host's open prompts and questions, by session (ids are globally unique). */
    val requests: StateFlow<Map<String, List<dev.supermux.proto.PromptRequest>>> = mergedMap { it.requests }
    val councils: StateFlow<Map<String, List<dev.supermux.proto.CouncilView>>> = mergedMap { it.councils }
    val commands: StateFlow<Map<String, List<SlashCommand>>> = mergedMap { it.commands }
    val commandsResolved: StateFlow<Map<String, Boolean>> = mergedMap { it.commandsResolved }
    val compacting: StateFlow<Map<String, String>> = mergedMap { it.compacting }
    val finishJobs: StateFlow<Map<String, FinishJobDto>> = mergedMap { it.finishJobs }
    val lspStatus: StateFlow<Map<String, ServerFrame.LspStatus>> = mergedMap { it.lspStatus }
    val lspInstallLog: StateFlow<Map<String, List<String>>> = mergedMap { it.lspInstallLog }
    val lspInstallDone: StateFlow<Map<String, ServerFrame.LspInstallDone>> = mergedMap { it.lspInstallDone }
    val pendingSend: StateFlow<Set<String>> =
        eachHost { it.pendingSend }.map { parts -> parts.flatten().toSet() }
            .stateIn(fleetScope, SharingStarted.Eagerly, emptySet())
    val lspRpc: Flow<ServerFrame.LspRpcIn> = mergedEvents { it.lspRpc }

    private val _sessions = MutableStateFlow<List<SessionInfo>>(emptyList())
    val sessions: StateFlow<List<SessionInfo>> = _sessions.asStateFlow()

    /** sessionId → owning host recordId (drives per-row badges + per-session routing). */
    private val _sessionHost = MutableStateFlow<Map<String, String>>(emptyMap())
    val sessionHost: StateFlow<Map<String, String>> = _sessionHost.asStateFlow()

    private val _messages = MutableStateFlow<Map<String, List<LogEntry>>>(emptyMap())
    val messages: StateFlow<Map<String, List<LogEntry>>> = _messages.asStateFlow()

    private val _agentState = MutableStateFlow<Map<String, AgentStatus>>(emptyMap())
    val agentState: StateFlow<Map<String, AgentStatus>> = _agentState.asStateFlow()

    /** Merged sessionId → ISO last_read_at across hosts (ids are globally unique). */
    private val _lastRead = MutableStateFlow<Map<String, String>>(emptyMap())
    val lastRead: StateFlow<Map<String, String>> = _lastRead.asStateFlow()

    private val _archivedSessions = MutableStateFlow<List<ArchivedDto>>(emptyList())
    val archivedSessions: StateFlow<List<ArchivedDto>> = _archivedSessions.asStateFlow()

    /**
     * Every host's persistent project catalog, each tagged with the owning host's recordId (the
     * same id [sessionHost] carries). Project ids are only unique per broker, so (hostId, id) is
     * the identity — see `dev.supermux.workspace.projectGroupKey`.
     */
    private val _projects = MutableStateFlow<List<HostProject>>(emptyList())
    val projects: StateFlow<List<HostProject>> = _projects.asStateFlow()

    /**
     * workspaceId → owning host recordId, covering BOTH active and archived workspaces of every
     * connection — the same id space [HostProject.hostId] carries. Maintained the same way as the
     * other per-host projections above (folded per host, cleaned up in [forgetHost] and on an
     * identity merge in [backfillHostIdentity]); [hostIdForWorkspace] is a plain lookup into it.
     */
    private val _workspaceHost = MutableStateFlow<Map<String, String>>(emptyMap())
    val workspaceHost: StateFlow<Map<String, String>> = _workspaceHost.asStateFlow()

    val hostFilter: Flow<String?> = deps.settings.string(SettingsKeys.HOST_FILTER).map { it?.takeIf(String::isNotBlank) }

    /**
     * Each host as it is forgotten (unpaired): what its pages were served from, so the app can wipe what its web views
     * keep of them (#117). [app] is its store, already closed.
     */
    class ForgottenHost(val recordId: String, val origins: Set<String>, val app: HostStore?)

    private val _forgotten = kotlinx.coroutines.flow.MutableSharedFlow<ForgottenHost>(extraBufferCapacity = 16)
    val forgotten: kotlinx.coroutines.flow.SharedFlow<ForgottenHost> = _forgotten

    /** The paired fleet as the list/chips render it (identity + reachability + badge slot). */
    private val _hostViews = MutableStateFlow<List<HostView>>(emptyList())
    val hostViews: StateFlow<List<HostView>> = _hostViews.asStateFlow()

    /** recordId of the host that host-global ops (settings/spawn/launcher) target. */
    private val _activeHost = MutableStateFlow<String?>(null)
    val activeHost: StateFlow<String?> = _activeHost.asStateFlow()

    /**
     * The ACTIVE host's last `GET /usage` snapshot (cluster E6). Not a merge: usage is per-broker
     * and the screen is host-scoped, so this republishes whichever host [activeHost] currently
     * points at (with `activeApp`'s same first-host fallback), and follows that host's own
     * snapshot — a `usage_updated` frame reaches the open screen without a fetch.
     *
     * Folded per host through [onHostUsage] like every other cross-host projection above, rather
     * than assembled with `combine`/`flatMapLatest`: the fold is what the rest of this class does,
     * and it keeps working under a switch that happens before that host has ever fetched.
     */
    private val _usageSnapshot = MutableStateFlow<UsageResponse?>(null)
    val usageSnapshot: StateFlow<UsageResponse?> = _usageSnapshot.asStateFlow()

    /**
     * The ACTIVE host's `onboarded` flag — `null` until that host's first snapshot.
     *
     * It FOLLOWS the active host rather than merging across the fleet: a second, already-onboarded
     * broker must not hide the first one's setup wizard.
     *
     * A deliberate departure from the [Publication] folds above: those merge many hosts' events
     * into one fleet-wide projection, whereas this is a plain passthrough of ONE host's own
     * `StateFlow` — nothing to merge, nothing to key by recordId — so it subscribes to whichever
     * host is active and re-subscribes on a switch. [distinctUntilChanged] keeps that
     * re-subscription to real changes of identity: `hostApps` republishes on every fleet edit, and
     * without it each one would tear down and rebuild the same host's collector.
     *
     * `null` again only when there is no active host at all (the last host forgotten, or the fleet
     * torn down) — NOT on a dropped socket: a reconnect keeps the last value until the new
     * snapshot replaces it, so a blip never flashes the wizard over a live shell.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val onboarded: StateFlow<Boolean?> =
        combine(hostApps, _activeHost) { _, _ -> activeApp() }
            .distinctUntilChanged()
            .flatMapLatest { app -> app?.onboarded ?: flowOf(null) }
            .stateIn(fleetScope, SharingStarted.Eagerly, null)

    /**
     * The ACTIVE host's model catalog for the launcher ([HostStore.agentModels]) — null until that
     * host answered GET /agents/models (or forever on an older broker). Keyed on the live
     * [HostStore] exactly like [activeProjectCatalog] below, for the same reasons.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val activeAgentModels: StateFlow<AgentModelsResponse?> =
        combine(hostApps, _activeHost) { _, _ -> activeApp() }
            .distinctUntilChanged()
            .flatMapLatest { app -> app?.agentModels ?: flowOf(null) }
            .stateIn(fleetScope, SharingStarted.Eagerly, null)

    /**
     * The ACTIVE host's accounts ([HostStore.accounts]) — null until a screen asked for them
     * ([HostStore.ensureAccounts]) and the host answered. Keyed on the live [HostStore] like
     * [activeAgentModels].
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val activeAccounts: StateFlow<List<dev.supermux.net.AccountDto>?> =
        combine(hostApps, _activeHost) { _, _ -> activeApp() }
            .distinctUntilChanged()
            .flatMapLatest { app -> app?.accounts ?: flowOf(null) }
            .stateIn(fleetScope, SharingStarted.Eagerly, null)

    /**
     * #117: the ACTIVE host's applets ([HostStore.applets]): the list follows the host picker, one host at a time.
     * Null while unknown, or when that host's broker has no applets (the app then shows no Applets section).
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val activeApplets: StateFlow<List<dev.supermux.net.AppletDto>?> =
        combine(hostApps, _activeHost) { _, _ -> activeApp() }
            .distinctUntilChanged()
            .flatMapLatest { app -> app?.applets ?: flowOf(null) }
            .stateIn(fleetScope, SharingStarted.Eagerly, null)

    /**
     * #163: the ACTIVE host's notification settings (Settings › Notifications, the applet menu). Null while unknown or
     * on an older broker, which has none (the app then offers Mute as before).
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val activeNotificationPrefs: StateFlow<NotificationPrefs?> =
        combine(hostApps, _activeHost) { _, _ -> activeApp() }
            .distinctUntilChanged()
            .flatMapLatest { app -> app?.notificationPrefs ?: flowOf(null) }
            .stateIn(fleetScope, SharingStarted.Eagerly, null)

    /**
     * #163: every connected host's notification settings, one per host. Rows collect it to redraw when any changes and
     * read their own host's through [notificationPrefsFor].
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val allNotificationPrefs: StateFlow<List<NotificationPrefs?>> =
        hostApps.flatMapLatest { apps ->
            if (apps.isEmpty()) flowOf(emptyList()) else combine(apps.map { it.notificationPrefs }) { it.toList() }
        }.stateIn(fleetScope, SharingStarted.Eagerly, emptyList())

    /** #163: the notification settings of the host that owns [sessionId]; null on an older broker. */
    fun notificationPrefsFor(sessionId: String): NotificationPrefs? = appFor(sessionId)?.notificationPrefs?.value

    /** #163: a change to the active host's notification settings; null on success, else why it failed. */
    // Not `app?.patch(…) ?: "…"`: the patch answers null on SUCCESS, which the elvis would turn into an error.
    suspend fun patchNotificationPrefs(patch: NotificationPrefsPatch): String? {
        val app = activeApp() ?: return "not connected to this machine"
        return app.patchNotificationPrefs(patch)
    }

    /** #163: one session's (or Agent's) own level on its host, or null to follow its group again. */
    suspend fun setSessionNotifyLevel(sessionId: String, level: NotifyLevel?): String? {
        val app = appFor(sessionId) ?: return "not connected to this machine"
        return app.patchNotificationPrefs(NotificationPrefsPatch(session = mapOf(sessionId to level)))
    }

    /** #163: one of the active host's applets' own level, or null to follow the Applets level again. */
    suspend fun setAppletNotifyLevel(appletId: String, level: NotifyLevel?): String? =
        patchNotificationPrefs(NotificationPrefsPatch(applet = mapOf(appletId to level)))

    /** Pins or unpins one of the active host's applets; null on success, else the broker's reason. */
    suspend fun pinApplet(name: String, pinned: Boolean): String? = activeApp()?.pinApplet(name, pinned) ?: "not connected to this host"

    suspend fun appletIconBytes(applet: dev.supermux.net.AppletDto): ByteArray? = activeApp()?.appletIconBytes(applet)

    suspend fun appletDetail(name: String): dev.supermux.net.AppletDetailDto? = activeApp()?.appletDetail(name)

    suspend fun appletJobRuns(name: String, job: String): List<dev.supermux.net.AppletJobRunDto>? = activeApp()?.appletJobRuns(name, job)

    /** An owner action on one of the active host's applets ([HostStore.appletAction]). */
    suspend fun <T> appletAction(block: suspend (dev.supermux.net.BrokerApi) -> T): Result<T> =
        activeApp()?.appletAction(block) ?: Result.failure(IllegalStateException("not connected to this machine"))

    /** The ACTIVE host's accounts auto-switch setting ([HostStore.accountsAutoSwitch]). */
    @OptIn(ExperimentalCoroutinesApi::class)
    val activeAccountsAutoSwitch: StateFlow<Boolean?> =
        combine(hostApps, _activeHost) { _, _ -> activeApp() }
            .distinctUntilChanged()
            .flatMapLatest { app -> app?.accountsAutoSwitch ?: flowOf(null) }
            .stateIn(fleetScope, SharingStarted.Eagerly, null)

    /** The ACTIVE host's auto-resume setting ([HostStore.accountsAutoResume], #92). */
    @OptIn(ExperimentalCoroutinesApi::class)
    val activeAccountsCompactBeforeWait: StateFlow<Boolean?> =
        combine(hostApps, _activeHost) { _, _ -> activeApp() }
            .distinctUntilChanged()
            .flatMapLatest { app -> app?.accountsCompactBeforeWait ?: flowOf(null) }
            .stateIn(fleetScope, SharingStarted.Eagerly, null)
    val activeAccountsAutoResume: StateFlow<Boolean?> =
        combine(hostApps, _activeHost) { _, _ -> activeApp() }
            .distinctUntilChanged()
            .flatMapLatest { app -> app?.accountsAutoResume ?: flowOf(null) }
            .stateIn(fleetScope, SharingStarted.Eagerly, null)

    /** `account_login_state` frames from the ACTIVE host. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val activeAccountLogins: Flow<dev.supermux.net.AccountLoginStateDto> =
        combine(hostApps, _activeHost) { _, _ -> activeApp() }
            .distinctUntilChanged()
            .flatMapLatest { app -> app?.accountLogins ?: emptyFlow() }

    /** `agents_changed` frames, and reconnects, of the ACTIVE host: its Agent list is stale. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val activeAgentsChanged: Flow<Unit> =
        combine(hostApps, _activeHost) { _, _ -> activeApp() }
            .distinctUntilChanged()
            .flatMapLatest { app -> app?.agentsReload ?: emptyFlow() }

    /**
     * The ACTIVE host's project catalog for the launcher — empty until that host's catalog is
     * known (an old broker, or before the first snapshot).
     *
     * Same shape as [onboarded], and for the same reasons: keyed on the live [HostStore] identity
     * (via `hostApps`), not just the record id, so a close/open rebuild of the same record rebinds
     * to the new store instead of staying on the dead one; and never falls back to some OTHER
     * host's catalog when the active record is momentarily unconnected (`activeApp`'s own
     * first-host fallback is the only fallback, matching every other launcher call).
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val activeProjectCatalog: StateFlow<List<ProjectDto>> =
        combine(hostApps, _activeHost) { _, _ -> activeApp() }
            .distinctUntilChanged()
            .flatMapLatest { app ->
                app?.let { a ->
                    combine(a.projectCatalogKnown, a.projects) { known, list -> if (known) list else emptyList() }
                } ?: flowOf(emptyList())
            }
            .stateIn(fleetScope, SharingStarted.Eagerly, emptyList())

    /** The ACTIVE host's mux home, bound like [activeProjectCatalog]. Null until its snapshot. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val activeMuxHome: StateFlow<String?> =
        combine(hostApps, _activeHost) { _, _ -> activeApp() }
            .distinctUntilChanged()
            .flatMapLatest { app -> app?.muxHome ?: flowOf(null) }
            .stateIn(fleetScope, SharingStarted.Eagerly, null)

    /**
     * Record ids of the connected hosts whose broker has sent a project catalog (an empty one
     * counts) — [HostStore.projectCatalogKnown] per host. An old broker never does, so "New
     * project" is offered only for hosts in this set. Keyed on the live [HostStore]s like
     * [activeProjectCatalog]: a rebuilt connection starts unknown again.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Suppress("UNCHECKED_CAST")
    val projectCatalogHosts: StateFlow<Set<String>> =
        hostApps.flatMapLatest { apps ->
            if (apps.isEmpty()) {
                flowOf(emptySet())
            } else {
                val ids = synchronized(lock) {
                    apps.map { app -> conns.entries.firstOrNull { it.value.app === app }?.key }
                }
                combine(apps.mapIndexed { i, app -> app.projectCatalogKnown.map { known -> ids[i].takeIf { known } } as Flow<Any?> }) { row ->
                    (row.toList() as List<String?>).filterNotNull().toSet()
                }
            }
        }
            .distinctUntilChanged()
            .stateIn(fleetScope, SharingStarted.Eagerly, emptySet())

    /**
     * Each connected host's own home folder (record id → the homeDir its snapshot sent), so a host's
     * paths shorten to `~` under ITS home, not under one home guessed for the whole fleet. A host whose
     * broker sent none (an older broker) is absent. Keyed on the live [HostStore]s like
     * [projectCatalogHosts].
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Suppress("UNCHECKED_CAST")
    val homeDirs: StateFlow<Map<String, String>> =
        hostApps.flatMapLatest { apps ->
            if (apps.isEmpty()) {
                flowOf(emptyMap())
            } else {
                val ids = synchronized(lock) {
                    apps.map { app -> conns.entries.firstOrNull { it.value.app === app }?.key }
                }
                combine(apps.mapIndexed { i, app -> app.homeDir.map { home -> ids[i]?.let { id -> home?.let { id to it } } } as Flow<Any?> }) { row ->
                    (row.toList() as List<Pair<String, String>?>).filterNotNull().toMap()
                }
            }
        }
            .distinctUntilChanged()
            .stateIn(fleetScope, SharingStarted.Eagerly, emptyMap())

    /**
     * The ACTIVE host's requirements ([HostStore.hostRequirements]) for the launcher's "needs git"
     * banner. Keyed on the live [HostStore] like [activeAgentModels]; null until that host spoke.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val activeHostRequirements: StateFlow<HostRequirements?> =
        combine(hostApps, _activeHost) { _, _ -> activeApp() }
            .distinctUntilChanged()
            .flatMapLatest { app -> app?.hostRequirements ?: flowOf(null) }
            .stateIn(fleetScope, SharingStarted.Eagerly, null)

    /**
     * Every connected host's requirements by record id ([HostStore.hostRequirements]); a host that
     * has not sent them (or an older broker) is absent. Drives the session list's banner.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Suppress("UNCHECKED_CAST")
    val hostRequirements: StateFlow<Map<String, HostRequirements>> =
        hostAppsByRecord.flatMapLatest { pairs ->
            if (pairs.isEmpty()) {
                flowOf(emptyMap())
            } else {
                combine(pairs.map { (id, app) -> app.hostRequirements.map { r -> r?.let { id to it } } as Flow<Any?> }) { row ->
                    (row.toList() as List<Pair<String, HostRequirements>?>).filterNotNull().toMap()
                }
            }
        }
            .distinctUntilChanged()
            .stateIn(fleetScope, SharingStarted.Eagerly, emptyMap())

    /** `POST /system/install-git` on [recordId]'s host (the active host when null). Null: not connected or failed. */
    suspend fun installGit(recordId: String? = null): InstallGitResult? =
        (if (recordId == null) activeApp() else appForRecord(recordId))?.installGit()

    // Agent replies merged across every host, for AppShell's NotificationController. Same
    // replay-0 + bounded-DROP_OLDEST shape as HostStore.agentReplies.
    private val _agentReplies = MutableSharedFlow<AgentReplyEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val agentReplies: SharedFlow<AgentReplyEvent> = _agentReplies.asSharedFlow()

    /** #190: every connected host's `notifications_cleared` keys, for the platform's notifications to drop. */
    private val _notificationsCleared = MutableSharedFlow<List<String>>(
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val notificationsCleared: SharedFlow<List<String>> = _notificationsCleared.asSharedFlow()

    /** #189: every host's applet notices, with the record of the host that sent each. */
    private val _appletNotices = MutableSharedFlow<Pair<String, dev.supermux.proto.ServerFrame.AppletNotice>>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val appletNotices: SharedFlow<Pair<String, dev.supermux.proto.ServerFrame.AppletNotice>> = _appletNotices.asSharedFlow()

    init {
        _activeHost.value = store.list().firstOrNull()?.recordId
        publishing { pub ->
            // Seed from the offline cache BEFORE dialing: an offline host shows its last-known
            // sessions rather than nothing. Prune caches for hosts forgotten while the app was dead.
            snapshots?.let { cache ->
                cache.retainOnly(store.list().map { it.recordId })
                cache.all().forEach { snap ->
                    if (snap.sessions.isNotEmpty()) sessionsByHost[snap.recordId] = snap.sessions
                }
            }
            stageAll(pub)
        }
        sync(store.list())
    }

    // ── Connection lifecycle (mirror of Android HostConnections.sync) ────────────────

    /** What [sync] decided to do, computed under [lock] and carried out without it. */
    private class SyncPlan(
        val close: List<String>,
        val open: List<Triple<String, String, String>>,
    )

    /**
     * Reconcile live connections against [hosts]: open one [HostStore] per newly-added host, close
     * the one for each removed host, rebuild a host whose effective URL or token changed.
     * Idempotent. Hosts with no reachable URL, or with a blank token and no [PairedHost.ambientAuth]
     * (i.e. "not configured yet"), are kept in the store but not dialed — an ambient-credential host
     * (the browser, whose HttpOnly cookie IS the credential) dials with a blank token.
     *
     * The DECISION is made under [lock]; building a `HostStore` (which dials) and tearing a socket
     * down are alien, blocking calls and run outside it. Holding a lock across either is how a
     * caller of this store ends up waiting on a broker.
     *
     * Two runs can therefore overlap and both plan the same record — [open] settles that race when
     * it inserts, so a loser is CLOSED rather than silently overwritten.
     *
     * `internal` only so `FleetStoreLockingTest` can drive two of them concurrently.
     */
    internal fun sync(hosts: List<PairedHost>) {
        val plan = synchronized(lock) {
            val wanted = hosts.filter { it.token.isNotBlank() || it.ambientAuth }
                .mapNotNull { h -> effectiveUrl(h)?.let { url -> Triple(h.recordId, url, h.token) } }
            val wantedIds = wanted.map { it.first }.toSet()
            val stale = (conns.keys - wantedIds).toList() +
                wanted.filter { (id, url, _) -> conns[id]?.app?.baseUrl?.let { it != url } == true }
                    .map { it.first }
            SyncPlan(
                close = stale,
                open = wanted.filter { (id, _, _) -> id in stale || conns[id] == null },
            )
        }
        if (plan.close.isEmpty() && plan.open.isEmpty()) return
        plan.close.forEach { close(it) }
        plan.open.forEach { (recordId, url, token) -> open(recordId, url, token) }
    }

    /**
     * Dial [url] and fold it in. Blocking work (the factory) runs BEFORE [lock] is taken — which
     * is exactly why the insert below has to re-check: [sync] is no longer atomic, so a second run
     * can dial the same record while this one is still building its store. The first insert wins
     * and the loser is torn down here; without that, `conns[recordId] = conn` would drop a live
     * `HostStore` on the floor with its socket still open.
     */
    private fun open(recordId: String, url: String, token: String) {
        val app = appFactory(url, token) { online -> onConnState(recordId, online) }
        app.bindMedia(recordId)
        // Card #54/#121: the cache draws the sidebar and the recent chats before the socket opens.
        snapshots?.get(recordId)?.takeIf { it.sessions.isNotEmpty() }?.let { app.seedFromCache(it) }
        val conn = HostConn(app)
        // Collectors funnel each host's flows into the merged state, tagged by recordId.
        conn.jobs += fleetScope.launch { app.sessions.collect { onHostSessions(recordId, it) } }
        conn.jobs += fleetScope.launch { app.messages.collect { onHostMessages(recordId, it) } }
        conn.jobs += fleetScope.launch { app.agentState.collect { onHostAgent(recordId, it) } }
        conn.jobs += fleetScope.launch { app.lastRead.collect { onHostLastRead(recordId, it) } }
        conn.jobs += fleetScope.launch { app.agentReplies.collect { _agentReplies.tryEmit(it) } }
        conn.jobs += fleetScope.launch { app.notificationsCleared.collect { _notificationsCleared.tryEmit(it) } }
        conn.jobs += fleetScope.launch { app.appletNotices.collect { _appletNotices.tryEmit(recordId to it) } }
        conn.jobs += fleetScope.launch { app.archivedSessions.collect { onHostArchived(recordId, it) } }
        conn.jobs += fleetScope.launch { app.projects.collect { onHostProjects(recordId, it) } }
        conn.jobs += fleetScope.launch { app.workspaces.collect { onHostWorkspaces(recordId, it) } }
        conn.jobs += fleetScope.launch { app.archivedWorkspaces.collect { onHostArchivedWorkspaces(recordId, it) } }
        conn.jobs += fleetScope.launch { app.usageSnapshot.collect { onHostUsage(recordId, it) } }
        var lost = false
        publishing { pub ->
            if (conns[recordId] != null) {
                lost = true
                return@publishing
            }
            conns[recordId] = conn
            stageApps(pub)
        }
        if (lost) {
            // Same teardown `close(recordId)` does, minus the registry work — this one was never in.
            conn.jobs.forEach { it.cancel() }
            conn.app.close()
        }
    }

    /** Card #121's Retry: every host that is not connected dials again now. */
    fun retryNow() {
        synchronized(lock) { conns.values.toList() }.forEach { it.app.retryNow() }
    }

    private val snapshotWrites = Mutex()

    /**
     * Card #121: keep every host's offline cache current, so the next launch draws the chat list and
     * the recent chats at once, even with no connection. Sampled: at most one write per [periodMs]
     * while things change. Platforms also call [writeSnapshots] when the app goes to the background.
     */
    @OptIn(kotlinx.coroutines.FlowPreview::class)
    suspend fun keepSnapshots(periodMs: Long = 20_000) {
        combine(combine(sessions, workspaces, projects, messages, lastRead) { _, _, _, _, _ -> }, activeApplets) { _, _ -> }
            .sample(periodMs)
            .collect { writeSnapshots() }
    }

    /** Write each host's live sessions, workspaces, projects and recent messages to the offline cache. */
    suspend fun writeSnapshots() {
        val cache = snapshots ?: return
        // Not while the archived rows are loading: the cache needs them to leave out archived-only projects.
        if (archivedPending.value) return
        val now = nowMs()
        val records = store.list()
        val rows = synchronized(lock) {
            records.mapNotNull { host ->
                val mine = sessionsByHost[host.recordId].orEmpty()
                if (mine.isEmpty()) return@mapNotNull null
                val workspaces = workspacesByHost[host.recordId].orEmpty()
                // The live sidebar hides a project whose workspaces are all archived; the cache has no
                // archived rows to tell, so it leaves those projects out instead of drawing them empty.
                val liveProjects = workspaces.mapNotNull { it.projectId }.toSet()
                val archivedOnly = archivedWorkspacesByHost[host.recordId].orEmpty().mapNotNull { it.projectId }.toSet() - liveProjects
                val logs = messagesByHost[host.recordId].orEmpty()
                HostSnapshot(
                    recordId = host.recordId,
                    sessions = mine,
                    fetchedAt = now,
                    brokerVersion = host.version,
                    workspaces = workspaces,
                    projects = projectsByHost[host.recordId].orEmpty().filter { it.id !in archivedOnly },
                    lastMessages = mine.mapNotNull { s -> logs[s.id]?.lastOrNull()?.let { s.id to it } }.toMap(),
                    recentLogs = recentLogs(mine, logs),
                    lastRead = lastReadByHost[host.recordId].orEmpty().filterKeys { id -> mine.any { it.id == id } },
                    // #117: the applets as last listed, and their icons, keyed by this host and the applet's id.
                    applets = conns[host.recordId]?.app?.applets?.value,
                    appletIcons = conns[host.recordId]?.app?.cachedAppletIcons().orEmpty(),
                )
            }
        }
        snapshotWrites.withLock {
            withContext(Dispatchers.Default) {
                cache.retainOnly(records.map { it.recordId })
                rows.forEach { cache.replace(it.recordId, it.sessions, it.fetchedAt, it.brokerVersion, it.workspaces, it.projects, it.lastMessages, it.recentLogs, it.lastRead, it.applets, it.appletIcons) }
            }
        }
    }

    /** Detach [recordId]'s connection. The socket teardown runs OUTSIDE [lock]. */
    fun close(recordId: String) {
        val c = synchronized(lock) {
            conns.remove(recordId)?.also { onlineHosts[recordId] = false }
        } ?: return
        c.jobs.forEach { it.cancel() }
        c.app.close()
        publishing { pub ->
            // Only when the record is really gone — a URL/token rebuild closes and reopens the same host.
            if (store.list().none { it.recordId == recordId }) snapshots?.remove(recordId)
            stageApps(pub)
        }
    }

    // ── Per-host fold callbacks ──────────────────────────────────────────────────────

    private fun onHostSessions(recordId: String, sessions: List<SessionInfo>) = publishing { pub ->
        // A freshly opened HostStore emits an empty list before its first Snapshot; that must not
        // wipe a bucket seeded from the offline cache. Once the host is online its list is
        // authoritative, empty included.
        val seedHolds = sessions.isEmpty() &&
            onlineHosts[recordId] != true &&
            sessionsByHost[recordId]?.isNotEmpty() == true
        if (seedHolds) return@publishing
        sessionsByHost[recordId] = sessions
        stageSessions(pub)
        if (sessions.isNotEmpty()) dev.supermux.util.PerfTrace.once("fleet.sessions.published", "sessions" to sessions.size)
    }

    private fun onHostMessages(recordId: String, messages: Map<String, List<LogEntry>>) = publishing { pub ->
        messagesByHost[recordId] = messages
        stageMessages(pub)
    }

    private fun onHostAgent(recordId: String, agent: Map<String, AgentStatus>) = publishing { pub ->
        agentByHost[recordId] = agent
        stageAgent(pub)
    }

    private fun onHostLastRead(recordId: String, reads: Map<String, String>) = publishing { pub ->
        lastReadByHost[recordId] = reads
        stageLastRead(pub)
    }

    /** Socket connect/disconnect for a host — drives the offline/greyed chip (spec §5) and stamps
     *  lastSeen on connect. The session bucket is retained on disconnect so its last snapshot stays
     *  visible. */
    private fun onConnState(recordId: String, online: Boolean) {
        publishing { pub ->
            onlineHosts[recordId] = online
            if (online) {
                store.updateSeen(recordId, nowMs())
                rejectedHosts.remove(recordId)
            }
            stageHostViews(pub)
        }
        if (online) {
            backfillHostIdentity(recordId)
            learnRelay(recordId)
        } else {
            checkTokenOf(recordId)
        }
    }

    /**
     * A host that won't connect (#200): ask its broker whether it still knows this device. Only a broker's own 401
     * marks it rejected; anything else (the computer asleep, no network) leaves it plain "can't reach".
     */
    private fun checkTokenOf(recordId: String) {
        val api = synchronized(lock) {
            val now = nowMs()
            val last = tokenCheckedAt[recordId]
            if (last != null && now - last < TOKEN_CHECK_INTERVAL_MS) return
            tokenCheckedAt[recordId] = now
            conns[recordId]?.app?.api
        } ?: return
        fleetScope.launch {
            val verdict = api.checkToken()
            if (verdict is TokenCheck.Unknown) return@launch
            publishing { pub ->
                if (verdict is TokenCheck.Rejected && onlineHosts[recordId] != true) rejectedHosts.add(recordId)
                else rejectedHosts.remove(recordId)
                stageHostViews(pub)
            }
        }
    }

    /**
     * A host paired on a home-network address (#200) stops answering when the phone leaves that Wi-Fi or the router
     * moves the computer. While it is reachable, learn its relay from GET /me and dial that from now on.
     */
    private fun learnRelay(recordId: String) {
        val current = store.list().firstOrNull { it.recordId == recordId } ?: return
        if (!current.relayUrl.isNullOrBlank() || !isPrivateLanUrl(current.directUrl)) return
        val api = conns[recordId]?.app?.api ?: return
        fleetScope.launch {
            val me = (api.checkToken() as? TokenCheck.Accepted)?.me ?: return@launch
            val relay = me.relayUrl?.takeIf { it.startsWith("https://") } ?: return@launch
            val learned = synchronized(lock) { store.learnRelayUrl(recordId, relay) }
            if (learned) onHostsChanged()
        }
    }

    /** Once a host's socket is up, learn its durable hostId from GET /host and backfill the record
     *  (spec §3.1/§5): a migrated `hostId == null` record gets its real id, and if that id already
     *  belongs to another record the two collapse into one (the shared store merges them). Best-effort
     *  and idempotent — skipped once the id is known, so it doesn't refetch on every reconnect. */
    private fun backfillHostIdentity(recordId: String) {
        val current = store.list().firstOrNull { it.recordId == recordId } ?: return
        if (!current.hostId.isNullOrBlank() && !isLegacyHostDisplayName(current.displayName)) return
        val api = conns[recordId]?.app?.api ?: return
        fleetScope.launch {
            val identity = runCatching { api.getHost() }.getOrNull() ?: return@launch
            val hostId = identity.hostId.takeIf { it.isNotBlank() } ?: return@launch
            val displayName = if (isLocalDirectUrl(current.directUrl)) {
                localHostDisplayName()
            } else {
                identity.name
            }
            val merged = synchronized(lock) {
                val before = store.list().map { it.recordId }.toSet()
                store.backfillHostIdentity(recordId, hostId, displayName)
                (before - store.list().map { it.recordId }.toSet()).also { removed ->
                    removed.forEach {
                        sessionsByHost.remove(it); messagesByHost.remove(it)
                        agentByHost.remove(it); lastReadByHost.remove(it); archivedByHost.remove(it); onlineHosts.remove(it)
                        projectsByHost.remove(it)
                        workspacesByHost.remove(it); archivedWorkspacesByHost.remove(it)
                    }
                }
            }
            // A duplicate collapsed into this record → reconcile connections (close the removed one).
            if (merged.isNotEmpty()) onHostsChanged()
            publishing { stageAll(it) }
        }
    }

    private fun isLocalDirectUrl(url: String?): Boolean {
        val normalized = url?.lowercase() ?: return false
        return normalized.startsWith("http://127.0.0.1:") ||
            normalized.startsWith("http://localhost:")
    }

    /** Every projection at once. Callers hold [lock]. */
    private fun stageAll(pub: Publication) {
        stageSessions(pub); stageMessages(pub); stageAgent(pub); stageLastRead(pub)
        stageArchived(pub); stageProjects(pub); stageWorkspaceHost(pub); stageHostViews(pub)
    }

    private fun stageSessions(pub: Publication) {
        val merged = mergeSessions(store.list().map { it.recordId }, sessionsByHost)
        pub.sessions = merged.sessions
        pub.sessionHost = merged.sessionHost
    }

    private fun stageMessages(pub: Publication) {
        // Ids are globally unique across hosts → a straight union in store order.
        val out = LinkedHashMap<String, List<LogEntry>>()
        store.list().forEach { h -> messagesByHost[h.recordId]?.let { out.putAll(it) } }
        messagesByHost.forEach { (rid, m) -> if (store.list().none { it.recordId == rid }) out.putAll(m) }
        pub.messages = out
    }

    private fun stageAgent(pub: Publication) {
        val out = LinkedHashMap<String, AgentStatus>()
        store.list().forEach { h -> agentByHost[h.recordId]?.let { out.putAll(it) } }
        agentByHost.forEach { (rid, a) -> if (store.list().none { it.recordId == rid }) out.putAll(a) }
        pub.agent = out
    }

    private fun stageLastRead(pub: Publication) {
        val out = LinkedHashMap<String, String>()
        store.list().forEach { h -> lastReadByHost[h.recordId]?.let { out.putAll(it) } }
        lastReadByHost.forEach { (rid, m) -> if (store.list().none { it.recordId == rid }) out.putAll(m) }
        pub.lastRead = out
    }

    private fun onHostUsage(recordId: String, usage: UsageResponse?) = publishing { pub ->
        usageByHost[recordId] = usage
        stageUsage(pub)
    }

    /** The recordId [activeApp] resolves to, or null when nothing is connected. */
    private fun activeRecordId(): String? =
        _activeHost.value?.takeIf { conns.containsKey(it) } ?: conns.keys.firstOrNull()

    /** Stage the active host's usage snapshot. Callers hold [lock]. */
    private fun stageUsage(pub: Publication) {
        val active = if (pub.activeHostStaged) {
            pub.activeHost?.takeIf { conns.containsKey(it) } ?: conns.keys.firstOrNull()
        } else {
            activeRecordId()
        }
        pub.usageStaged = true
        pub.usage = active?.let { usageByHost[it] }
    }

    /**
     * Record [app]'s held snapshot against the host the call STARTED on — never whatever is active
     * by the time it returns, or a switch mid-flight would file host A's numbers under host B.
     *
     * The per-host collector in [open] already carries `usage_updated` frames here, but it resumes
     * on whichever thread the HTTP call completed on, so a fetch publishes too and `usage()`
     * returning is the point at which [usageSnapshot] is up to date. It publishes what the host
     * HOLDS, read under the lock, never the answer it got: a frame that overtook the answer (card
     * #101) is newer, and the collector may already have filed it.
     */
    private fun publishUsage(recordId: String?, app: HostStore) = publishing { pub ->
        val target = recordId ?: return@publishing
        usageByHost[target] = app.usageSnapshot.value
        stageUsage(pub)
    }

    private fun onHostArchived(recordId: String, archived: List<ArchivedDto>) = publishing { pub ->
        archivedByHost[recordId] = archived
        stageArchived(pub)
    }

    private fun stageArchived(pub: Publication) {
        val out = ArrayList<ArchivedDto>()
        store.list().forEach { h -> archivedByHost[h.recordId]?.let { out.addAll(it) } }
        archivedByHost.forEach { (rid, list) -> if (store.list().none { it.recordId == rid }) out.addAll(list) }
        pub.archived = out
    }

    private fun onHostProjects(recordId: String, projects: List<ProjectDto>) = publishing { pub ->
        projectsByHost[recordId] = projects
        stageProjects(pub)
    }

    /** Every host's catalog tagged with its recordId, in store order (then any stray host). */
    private fun stageProjects(pub: Publication) {
        val out = ArrayList<HostProject>()
        val known = store.list().map { it.recordId }
        known.forEach { rid -> projectsByHost[rid]?.forEach { out.add(HostProject(rid, it)) } }
        projectsByHost.forEach { (rid, list) -> if (rid !in known) list.forEach { out.add(HostProject(rid, it)) } }
        pub.projects = out
    }

    private fun onHostWorkspaces(recordId: String, workspaces: List<WorkspaceDto>) = publishing { pub ->
        workspacesByHost[recordId] = workspaces
        stageWorkspaceHost(pub)
    }

    private fun onHostArchivedWorkspaces(recordId: String, workspaces: List<WorkspaceDto>) = publishing { pub ->
        archivedWorkspacesByHost[recordId] = workspaces
        stageWorkspaceHost(pub)
    }

    /** workspaceId → owning recordId, both live and archived, every connection (then any stray host). */
    private fun stageWorkspaceHost(pub: Publication) {
        val out = LinkedHashMap<String, String>()
        val known = store.list().map { it.recordId }
        val hostIds = known + (workspacesByHost.keys + archivedWorkspacesByHost.keys).filter { it !in known }
        hostIds.forEach { rid ->
            workspacesByHost[rid]?.forEach { out[it.id] = rid }
            archivedWorkspacesByHost[rid]?.forEach { out[it.id] = rid }
        }
        pub.workspaceHost = out
    }

    private fun stageHostViews(pub: Publication) {
        pub.hostViews = hostViewsFrom(store.list(), onlineHosts, rejectedHosts)
    }

    // ── Routing ──────────────────────────────────────────────────────────────────────

    /** The [HostStore] owning [sessionId] (per-session routing), or the active host as a
     *  fallback when the owner is unknown (a state frame racing ahead of its session_added). */
    fun appFor(sessionId: String): HostStore? =
        _sessionHost.value[sessionId]?.let { conns[it]?.app } ?: activeApp()

    /** The [HostStore] for a host recordId, or null if it isn't connected/known. */
    fun appForRecord(recordId: String?): HostStore? = recordId?.let { conns[it]?.app }

    /**
     * Where a spawn goes: [recordId] when connected, else the host that owns [workspaceId] (a chat
     * joining a workspace must be born on that workspace's broker — any other broker doesn't know
     * the id and mints a second workspace), else the active host.
     */
    private fun spawnTarget(recordId: String?, workspaceId: String? = null): HostStore? = synchronized(lock) {
        val owner = workspaceId?.let { ws ->
            conns.entries.firstOrNull { (_, c) ->
                c.app.workspaces.value.any { it.id == ws } || c.app.archivedWorkspaces.value.any { it.id == ws }
            }?.key
        }
        val id = recordId?.takeIf { conns.containsKey(it) } ?: owner ?: activeRecordId() ?: return@synchronized null
        conns[id]?.app
    }

    /** The active host's app (host-global ops), falling back to the first connected host. */
    fun activeApp(): HostStore? = conns[_activeHost.value]?.app ?: conns.values.firstOrNull()?.app

    /** The broker identity (`GET /host` hostId) of the host [sessionId] lives on, when its record knows it. */
    fun hostIdOfSession(sessionId: String): String? = synchronized(lock) {
        _sessionHost.value[sessionId]?.let { id -> store.list().firstOrNull { it.recordId == id }?.hostId }
    }

    /** The broker identity (`GET /host` hostId) of the active host, when its record knows it. */
    fun activeHostId(): String? = synchronized(lock) {
        activeRecordId()?.let { id -> store.list().firstOrNull { it.recordId == id }?.hostId }
    }

    /** Route host-global operations to a chosen host — the launcher's host picker + opening a chat. */
    fun setActiveHost(recordId: String) {
        _activeHost.value = recordId
        publishing { stageUsage(it) }
    }

    /**
     * Report the foreground chat (`null` = the list) + visibility to the OWNING host, making that
     * host active, and clear the previously-viewed host so its broker stops treating a since-closed
     * chat as foreground (mirrors Android's clientFor(session) viewing routing).
     */
    fun updateViewing(sessionId: String?, visible: Boolean) {
        val owner = sessionId?.let { _sessionHost.value[it] }
        if (owner != null) {
            _activeHost.value = owner
            publishing { stageUsage(it) }
        }
        val prev = lastViewingHost
        if (prev != null && prev != owner) conns[prev]?.app?.updateViewing(null, visible)
        (owner?.let { conns[it]?.app } ?: activeApp())?.updateViewing(sessionId, visible)
        lastViewingHost = owner
    }

    /**
     * Report the workspace viewing snapshot (or null = not looking at a workspace).
     * A workspace switch publishes a non-visible frame to the host that owned
     * the previous snapshot's ids first so that host's tracker cannot linger
     * after switching to a workspace on another host. Visible chat ids are
     * marked read optimistically.
     */
    fun updateViewing(snapshot: WorkspaceViewingSnapshot?) {
        val previous = viewingSnapshot
        val clearOn = previousHostClearSessionId(previous, snapshot)
        if (clearOn != null || (previous != null && snapshot != null && previous.workspaceId != snapshot.workspaceId)) {
            val target = clearOn?.let { appFor(it) } ?: activeApp()
            target?.updateViewing(null, false)
        }
        viewingSnapshot = snapshot
        val ids = snapshot?.takeIf { it.appForeground }?.visibleChatSessionIds.orEmpty()
        ids.firstOrNull()?.let { sid ->
            _sessionHost.value[sid]?.let(::setActiveHost)
        }
        if (snapshot?.appForeground == true) {
            for (id in ids) appFor(id)?.markRead(id)
        }
        val owner = ids.firstOrNull()?.let { _sessionHost.value[it] }
        val dest = owner?.let { conns[it]?.app } ?: activeApp()
        dest?.let { app ->
            for (frame in framesForSnapshot(snapshot)) {
                applyViewingFrame(app, frame)
            }
        }
        lastViewingHost = owner
    }

    /**
     * Re-assert the active host's viewing presence against the broker's 5-minute TTL
     * (`src/core/push/viewing-tracker.ts:22`). Only the ACTIVE app: the viewing snapshot is
     * single-workspace, and [updateViewing] has already cleared every other host's entry, so
     * re-asserting on the rest would resurrect presence the fleet deliberately dropped.
     */
    /**
     * Card #62: live text for [sessionIds] without their being on screen (the assistant overlay's Agent), asked of
     * the host that owns each; every other host's pins are cleared. Presence for nothing ([HostStore.pinLive]).
     */
    fun pinLive(sessionIds: Set<String>) {
        val byHost = sessionIds.groupBy { appFor(it) }
        for (conn in conns.values) conn.app.pinLive(byHost[conn.app].orEmpty())
    }

    fun reassertViewing() {
        activeApp()?.reassertViewing()
    }

    private fun applyViewingFrame(app: HostStore, frame: ClientFrame.Viewing) {
        val sessions = frame.sessions
        when {
            sessions != null && sessions.isNotEmpty() -> app.updateViewingSessions(sessions, frame.visible)
            else -> app.updateViewing(frame.session, frame.visible)
        }
    }

    fun saveHostFilter(recordId: String?) {
        fleetScope.launch { deps.settings.putString(SettingsKeys.HOST_FILTER, recordId) }
    }

    fun refreshArchived() {
        conns.values.forEach { it.app.refreshArchived() }
    }

    /** Rename a paired host (the merged-list chip/badge label). */
    fun renameHost(recordId: String, name: String) {
        val trimmed = name.trim()
        if (trimmed.isBlank()) return
        store.rename(recordId, trimmed)
        publishing { stageHostViews(it) }
    }

    /** True when a typed add-host URL is plain HTTP to a non-loopback host. */
    fun urlNeedsInsecureOptIn(rawUrl: String): Boolean {
        val url = normalizeHostUrl(rawUrl) ?: return false
        return !TransportPolicy.isPlainHttpAllowedWithoutOptIn(url)
    }

    // ── Add host (spec §3.4 / §5) ──────────────────────────────────────────────────

    /**
     * Claim a host from a scanned/pasted [PairingPayload]: POST /pair/claim, ABORT if the returned
     * `host.hostId` differs from the payload's (identity-mismatch guard — [redeem], the same check
     * the first-run connect page uses), then persist via the store and open its connection. Mirrors
     * Android AppViewModel.addHost.
     */
    suspend fun addHost(payload: PairingPayload, deviceName: String): AddHostResult {
        val res = when (val r = payload.redeem(deviceName) { url, secret, name -> claim(url, secret, name) }) {
            is ClaimRedemption.Failed -> return AddHostResult.Error(r.message)
            is ClaimRedemption.Redeemed -> r.result
        }
        val host = synchronized(lock) {
            store.addOrUpdate(
                displayName = payload.name.ifBlank { res.host?.name?.ifBlank { null } ?: "New host" },
                token = res.deviceToken,
                relayUrl = payload.relayUrl,
                directUrl = payload.directUrl,
                hostId = payload.hostId,
                platform = res.host?.platform,
                version = res.host?.version,
            )
        }
        onHostsChanged()
        return AddHostResult.Added(host)
    }

    /**
     * Typed-URL add-host (Tailscale/VPN/reverse-proxy — spec §5): GET /host to confirm it is a
     * supermux broker, then try a secret-less claim. A fresh/unclaimed broker mints a device
     * (trust-on-first-connect) and we persist it; an already-set-up host returns [AddHostResult.NeedsClaim]
     * so the user pastes a claim minted from the host's own UI. Mirrors Android AppViewModel.addHostByUrl.
     */
    suspend fun addHostByUrl(
        rawUrl: String,
        deviceName: String,
        /** Transport guard (spec §3.5): pass the UI's explicit opt-in when the client offers one, so
         *  nothing is sent to an unencrypted non-loopback host until the user has ticked it. Defaults
         *  to `true` for clients that have no such checkbox. */
        allowInsecure: Boolean = true,
    ): AddHostResult {
        val url = normalizeHostUrl(rawUrl) ?: return AddHostResult.Error("Enter a valid http(s) or ws(s) URL.")
        if (!allowInsecure && !TransportPolicy.isPlainHttpAllowedWithoutOptIn(url)) {
            return AddHostResult.Error(
                "That's an unencrypted (HTTP) address. Tick \u201cConnect over an unencrypted connection\u201d " +
                    "to add it on a trusted/VPN network.",
            )
        }
        val identity = probeHost(url)
            ?: return AddHostResult.Error("That doesn't look like a supermux host (no /host response).")
        val res = claim(url, "", deviceName)
        if (res == null || res.deviceToken.isBlank()) return AddHostResult.NeedsClaim(identity)
        res.host?.hostId?.takeIf { it.isNotBlank() }?.let { returned ->
            if (identity.hostId.isNotBlank() && returned != identity.hostId) {
                return AddHostResult.Error("Host identity mismatch — aborting.")
            }
        }
        val host = synchronized(lock) {
            store.addOrUpdate(
                displayName = identity.name.ifBlank { "New host" },
                token = res.deviceToken,
                directUrl = url,
                hostId = identity.hostId.ifBlank { null },
                platform = res.host?.platform ?: identity.platform,
                version = res.host?.version ?: identity.version,
            )
        }
        onHostsChanged()
        return AddHostResult.Added(host)
    }

    /** Forget a host: drop its record/token, close its socket, and prune its cached sessions from
     *  the merged list. */
    fun forgetHost(recordId: String) {
        val record = store.list().firstOrNull { it.recordId == recordId }
        val app = conns[recordId]?.app
        publishing { pub ->
            store.remove(recordId)
            sessionsByHost.remove(recordId)
            messagesByHost.remove(recordId)
            agentByHost.remove(recordId)
            lastReadByHost.remove(recordId)
            archivedByHost.remove(recordId)
            projectsByHost.remove(recordId)
            workspacesByHost.remove(recordId)
            archivedWorkspacesByHost.remove(recordId)
            usageByHost.remove(recordId)
            onlineHosts.remove(recordId)
            rejectedHosts.remove(recordId)
            tokenCheckedAt.remove(recordId)
            snapshots?.remove(recordId)
            pendingFirstHost.entries.removeAll { it.value == recordId }
            if (_activeHost.value == recordId) {
                pub.activeHostStaged = true
                pub.activeHost = store.list().firstOrNull()?.recordId
            }
            stageUsage(pub)
        }
        onHostsChanged()
        publishing { stageAll(it) }
        // After the host's store is closed (and unbound), so nothing can write its files again.
        deps.media?.let { cache -> fleetScope.launch { cache.removeHost(recordId) } }
        _forgotten.tryEmit(ForgottenHost(recordId, record?.let(::webOriginsOf).orEmpty(), app))
    }

    /**
     * Re-read [store] after something outside the fleet wrote to it (desktop's hosting wizard pairs
     * "This computer" straight into the store): dials new records, drops removed ones.
     */
    fun refreshFromStore() = onHostsChanged()

    private fun onHostsChanged() {
        sync(store.list())
        publishing { pub ->
            if (_activeHost.value == null) {
                pub.activeHostStaged = true
                pub.activeHost = store.list().firstOrNull()?.recordId
            }
            stageHostViews(pub)
        }
    }

    private suspend fun claim(url: String, secret: String, deviceName: String): PairClaimResult? {
        claimOverride?.let { return it(url, secret, deviceName) }
        return runCatching { BrokerApi(url, "", http).pairClaim(secret, deviceName) }.getOrNull()
    }

    private suspend fun probeHost(url: String): HostIdentity? {
        hostProbeOverride?.let { return it(url) }
        return runCatching { BrokerApi(url, "", http).getHost() }.getOrNull()
    }

    /** Stop every host's connection + fold, and release the throwaway claim/probe HttpClient. */
    fun close() {
        // Downloads first, as the user's Cancel does them: each is listed Cancelled and its source told at once,
        // before the hosts below close under a transfer the media cache runs on its own scope.
        downloads.close()
        audio.close()
        fleetScope.cancel()
        // Detach first, then tear the sockets down WITHOUT [lock]: `HostStore.close()` cancels
        // scopes and releases HTTP clients, and a caller waiting on this store must not wait on
        // that too.
        val live = synchronized(lock) { conns.values.toList().also { conns.clear(); pendingFirstHost.clear() } }
        live.forEach { it.app.close() }
        publishing { stageApps(it) }
        http.close()
    }


    // ── Routing forwarders ───────────────────────────────────────────────────────────
    // Screens call every action on the fleet; the fleet picks the owning host. Per-session ops go
    // to appFor(sessionId), workspace ops to appForWorkspace(workspaceId), host-global ops to
    // activeApp(). One line each — the behaviour lives in HostStore.

    /** The [HostStore] owning [workspaceId] (live or archived), else the active host. */
    fun appForWorkspace(workspaceId: String): HostStore? =
        conns.values.firstOrNull { c ->
            c.app.workspaces.value.any { it.id == workspaceId } ||
                c.app.archivedWorkspaces.value.any { it.id == workspaceId }
        }?.app ?: activeApp()

    /** recordId of the host owning [workspaceId] (live or archived), or null when none does. */
    fun hostIdForWorkspace(workspaceId: String): String? = _workspaceHost.value[workspaceId]

    // ── Persistent projects — routed to the OWNING host by recordId (no active-host fallback:
    //    a project id means nothing on another broker). Null / false / Failed when it is gone.

    suspend fun createProject(hostId: String, name: String): ProjectDto? =
        appForRecord(hostId)?.createProject(name)

    suspend fun renameProject(hostId: String, projectId: String, name: String): ProjectDto? =
        appForRecord(hostId)?.renameProject(projectId, name)

    suspend fun reorderProjects(hostId: String, orderedIds: List<String>): Boolean =
        appForRecord(hostId)?.reorderProjects(orderedIds) ?: false

    suspend fun addProjectLocation(hostId: String, projectId: String, path: String): ProjectLocationResult =
        appForRecord(hostId)?.addProjectLocation(projectId, path) ?: ProjectLocationResult.Failed

    suspend fun moveProjectLocation(hostId: String, locationId: String, projectId: String): ProjectDto? =
        appForRecord(hostId)?.moveProjectLocation(locationId, projectId)

    suspend fun setProjectImage(hostId: String, projectId: String, bytes: ByteArray, mime: String): ProjectDto? =
        appForRecord(hostId)?.setProjectImage(projectId, bytes, mime)

    suspend fun clearProjectImage(hostId: String, projectId: String): ProjectDto? =
        appForRecord(hostId)?.clearProjectImage(projectId)

    /** POST /paths/validate on the project's OWN host (a path means nothing on another broker). */
    suspend fun validatePathOn(hostId: String, path: String): PathValidation? =
        appForRecord(hostId)?.validatePath(path)

    fun projectImageUrl(project: HostProject): String? =
        appForRecord(project.hostId)?.projectImageUrl(project.project)

    suspend fun projectImageBytes(project: HostProject): ByteArray? =
        appForRecord(project.hostId)?.projectImageBytes(project.project)

    private fun requireHost(app: HostStore?): HostStore =
        app ?: error("No host connected")

    private fun sessionInfo(sessionId: String): SessionInfo? =
        _sessions.value.firstOrNull { it.id == sessionId }

    /** Workspace hosting [sessionId] as a chat view on [recordId] (or on the owning host). */
    fun workspaceForSession(recordId: String?, sessionId: String): WorkspaceDto? {
        val app = appForRecord(recordId) ?: appFor(sessionId) ?: return null
        return workspaceForSession(app.workspaces.value, sessionId)
    }

    // Per-session ------------------------------------------------------------------
    fun markRead(sessionId: String) { appFor(sessionId)?.markRead(sessionId) }
    /** Persisted mark-read, each id routed to the host that owns it. */
    fun markReadOnServer(sessionIds: List<String>) {
        sessionIds.groupBy { appFor(it) }.forEach { (app, ids) -> app?.markReadOnServer(ids) }
    }
    fun interrupt(id: String) { appFor(id)?.interrupt(id) }
    fun rename(id: String, name: String) { appFor(id)?.rename(id, name) }
    fun setMute(id: String, muted: Boolean) { appFor(id)?.setMute(id, muted) }
    fun kill(id: String, onDone: () -> Unit = {}) { appFor(id)?.kill(id, onDone) ?: onDone() }
    fun appendLocalEcho(sessionId: String, text: String) { appFor(sessionId)?.appendLocalEcho(sessionId, text) }
    fun markPendingSend(sessionId: String) { appFor(sessionId)?.markPendingSend(sessionId) }
    fun sendMessage(sessionId: String, text: String, attachments: List<String> = emptyList()) {
        appFor(sessionId)?.sendMessage(sessionId, text, attachments)
    }
    fun sendWith(sessionId: String, text: String, attachments: List<String>) {
        appFor(sessionId)?.sendWith(sessionId, text, attachments)
    }
    /** #104: a click in an html card sends [text] from [card]: null once the broker took it, else why not. */
    suspend fun sendFromCard(sessionId: String, card: dev.supermux.proto.FromCardDto, text: String): String? {
        val app = appFor(sessionId) ?: return "not connected"
        return app.sendFromCard(sessionId, card, text)
    }
    /** #104: the html card [id]'s page on the session's host, kept in memory there. */
    suspend fun htmlPage(sessionId: String, id: String): String? = appFor(sessionId)?.htmlPages?.get(id)
    fun peekHtmlPage(sessionId: String, id: String): String? = appFor(sessionId)?.htmlPages?.peek(id)
    fun setPendingFirst(sessionId: String, message: HostStore.PendingFirstMessage) {
        appFor(sessionId)?.setPendingFirst(sessionId, message)
    }
    /**
     * The launcher's first message, from the host it was ARMED on.
     *
     * NOT `appFor(sessionId)`: that falls back to the active host while `_sessionHost` is still
     * catching up with `session_added`, and the composer asks exactly once — a wrong answer there
     * drops the message for good. [pendingFirstHost] remembers the arming record until it is
     * consumed.
     */
    fun consumePendingFirst(sessionId: String): HostStore.PendingFirstMessage? {
        val armed = synchronized(lock) { pendingFirstHost[sessionId]?.let { conns[it]?.app } }
        val app = armed ?: appFor(sessionId) ?: return null
        return app.consumePendingFirst(sessionId)
            ?.also { synchronized(lock) { pendingFirstHost.remove(sessionId) } }
    }
    fun ensureMessagesLoaded(sessionId: String) { appFor(sessionId)?.ensureMessagesLoaded(sessionId) }
    // Settings writes go straight to [HostStoreDeps.settings] — the same place the reads below come
    // from — so a draft typed while every host is offline is still persisted.
    fun saveDraft(sessionId: String, text: String) {
        fleetScope.launch { deps.settings.putString(SettingsKeys.draft(sessionId), text.ifBlank { null }) }
    }
    /** One-shot read of the persisted draft (the composer restores it on open). */
    suspend fun loadDraft(sessionId: String): String = draft(sessionId).first().orEmpty()
    fun draft(sessionId: String): Flow<String?> = deps.settings.string(SettingsKeys.draft(sessionId))

    fun connectTerminal(sessionId: String, terminalId: String = "main"): TerminalClient =
        requireHost(appFor(sessionId)).connectTerminal(sessionId, terminalId)
    fun connectAgentTerminal(sessionId: String): TerminalClient =
        requireHost(appFor(sessionId)).connectAgentTerminal(sessionId)
    suspend fun listTerminals(sessionId: String): List<TerminalSummary> =
        appFor(sessionId)?.listTerminals(sessionId).orEmpty()
    fun closeTerminal(sessionId: String, terminalId: String) { appFor(sessionId)?.closeTerminal(sessionId, terminalId) }

    suspend fun gitFetch(id: String): GitOpResult? = appFor(id)?.gitFetch(id)
    suspend fun gitPr(id: String): dev.supermux.net.PrRead? = appFor(id)?.gitPr(id)
    suspend fun gitPull(id: String): GitOpResult? = appFor(id)?.gitPull(id)
    suspend fun gitPush(id: String): GitOpResult? = appFor(id)?.gitPush(id)
    suspend fun gitPublish(id: String): GitOpResult? = appFor(id)?.gitPublish(id)

    // Callback forms for callers outside a coroutine (the chat header's git badge menu).
    fun gitFetch(id: String, onResult: (GitOpResult?) -> Unit) { fleetScope.launch { onResult(gitFetch(id)) } }
    fun gitPull(id: String, onResult: (GitOpResult?) -> Unit) { fleetScope.launch { onResult(gitPull(id)) } }
    fun gitPush(id: String, onResult: (GitOpResult?) -> Unit) { fleetScope.launch { onResult(gitPush(id)) } }
    fun gitPublish(id: String, onResult: (GitOpResult?) -> Unit) { fleetScope.launch { onResult(gitPublish(id)) } }

    fun mergeIntoBase(id: String, onKickoff: (Boolean) -> Unit = {}) {
        val app = appFor(id) ?: return onKickoff(false)
        app.mergeIntoBase(id, onKickoff)
    }

    suspend fun finishReadiness(id: String): FinishReadiness? = appFor(id)?.finishReadiness(id)

    suspend fun sessionModels(id: String): ModelsResponse? = appFor(id)?.sessionModels(id)
    suspend fun sessionReasoning(id: String): ReasoningResponse? = appFor(id)?.sessionReasoning(id)
    suspend fun sessionReasoningFor(id: String, model: String?): ReasoningResponse? =
        appFor(id)?.sessionReasoningFor(id, model)
    /**
     * Switch the session's model / thinking level and report whether the broker ACCEPTED it.
     *
     * Suspending with a real Boolean (rather than the old fire-and-forget launch) so a caller can
     * tell an accepted switch from a rejected one: the shared chat panel optimistically rewrites
     * the shown catalog `current` on true, and must not on false. The broker's session_state
     * broadcast still confirms (or rolls back) the pill either way.
     */
    suspend fun switchModel(id: String, model: String): Boolean =
        appFor(id)?.switchModel(id, model) == true
    suspend fun switchReasoning(id: String, level: String): Boolean =
        appFor(id)?.switchReasoning(id, level) == true
    suspend fun sessionContext(id: String): dev.supermux.net.SessionContextDto? = appFor(id)?.sessionContext(id)
    suspend fun compact(id: String, note: String?): Boolean = appFor(id)?.compact(id, note) == true
    suspend fun switchFastMode(id: String, fastMode: Boolean): Boolean =
        appFor(id)?.switchFastMode(id, fastMode) == true
    fun fastSupported(id: String, model: String?): Boolean {
        val agent = sessions.value.firstOrNull { it.id == id }?.agent ?: return false
        return appFor(id)?.fastSupported(agent, model) == true
    }
    fun setPermissionMode(id: String, mode: String) {
        appFor(id)?.setPermissionMode(id, mode)
    }
    fun respondRequest(sessionId: String, requestId: String, answer: kotlinx.serialization.json.JsonObject) {
        appFor(sessionId)?.respondRequest(sessionId, requestId, answer)
    }
    /** Routed to the session's owning host; `ok=false` (no error) when no host owns it. */
    suspend fun messageSubagent(sessionId: String, subagentId: String, text: String): dev.supermux.net.SubagentActionResult =
        appFor(sessionId)?.messageSubagent(sessionId, subagentId, text) ?: dev.supermux.net.SubagentActionResult(ok = false)
    suspend fun stopSubagent(sessionId: String, subagentId: String): dev.supermux.net.SubagentActionResult =
        appFor(sessionId)?.stopSubagent(sessionId, subagentId) ?: dev.supermux.net.SubagentActionResult(ok = false)

    /** Resume from archive on the owning host, then re-pull that host's archived list so the row
     *  leaves the Archived screen (the resume produces no session_removed frame).
     *  Suspend/Boolean like [HostStore.resume] since cluster F1 — the caller sees the refusal. */
    suspend fun resume(id: String): Boolean {
        val app = appFor(id) ?: activeApp() ?: return false
        val ok = app.resume(id)
        app.refreshArchived()
        return ok
    }
    suspend fun archivedLogs(sessionId: String): List<LogEntry> = appFor(sessionId)?.archivedLogs(sessionId).orEmpty()

    suspend fun uploadResumable(
        sessionId: String,
        source: ChunkSource,
        name: String,
        mime: String,
        kind: String? = null,
        onProgress: (Long, Long) -> Unit,
    ): String? = appFor(sessionId)?.uploadResumable(sessionId, source, name, mime, kind, onProgress)

    /** Dictation: a session id routes to its host, null (the launcher) to the active host.
     *  [mime] is the RECORDED container (`audio/wav` from every client today) and becomes the
     *  multipart part's content-type, so the broker is never told a default that lies. */
    suspend fun transcribeAudio(
        sessionId: String?, bytes: ByteArray, filename: String, mime: String = "audio/wav",
    ): String? =
        (sessionId?.let(::appFor) ?: activeApp())?.transcribeAudio(sessionId, bytes, filename, mime)?.text
    suspend fun transcribeDraft(sessionId: String?, draft: String): String? =
        (sessionId?.let(::appFor) ?: activeApp())?.transcribeDraft(sessionId, draft)?.text
    suspend fun transcribePartial(
        sessionId: String?, bytes: ByteArray, filename: String, mime: String,
        fromMs: Long = 0, previousText: String = "",
        dictationId: String? = null, final: Boolean = false,
    ): TranscribeResponse? =
        (sessionId?.let(::appFor) ?: activeApp())
            ?.transcribePartial(sessionId, bytes, filename, mime, fromMs, previousText, dictationId, final)
    suspend fun transcribeWarm(sessionId: String?, dictationId: String) {
        (sessionId?.let(::appFor) ?: activeApp())?.transcribeWarm(dictationId)
    }
    suspend fun transcribeEdit(sessionId: String?, text: String, newWords: String): String? =
        (sessionId?.let(::appFor) ?: activeApp())?.transcribeEdit(text, newWords)
    /** Live dictation stream to the host a dictation would go to. THROWS when there is none or it fails. */
    suspend fun openDictationStream(
        sessionId: String?,
        dictationId: String,
        session: suspend (dev.supermux.net.DictationStreamSocket) -> Unit,
    ) {
        val app = (sessionId?.let(::appFor) ?: activeApp()) ?: error("no host for this dictation")
        app.openDictationStream(sessionId, dictationId, session)
    }
    /** The probed voice capabilities of the host a dictation would go to. */
    suspend fun voiceConfig(sessionId: String?): AppConfigDto? =
        (sessionId?.let(::appFor) ?: activeApp())?.appConfig()

    // Session-scoped filesystem / editor / review (id → SessionInfo on the owning host) ------
    suspend fun fsRead(sessionId: String, path: String): Result<String> =
        withSession(sessionId) { app, s -> app.fsRead(s, path) } ?: Result.failure(IllegalStateException("host offline"))
    suspend fun fsWrite(sessionId: String, path: String, content: String): Boolean =
        withSession(sessionId) { app, s -> app.fsWrite(s, path, content) } == true
    suspend fun fsSearch(sessionId: String, q: String): List<FsSearchResult> =
        withSession(sessionId) { app, s -> app.fsSearch(s, q) }.orEmpty()
    suspend fun fsDiff(sessionId: String, base: String? = null): FsDiffResult? =
        withSession(sessionId) { app, s -> app.fsDiff(s, base) }

    suspend fun changesBlob(sessionId: String, repo: String, sha: String, force: Boolean): BlobText =
        withSession(sessionId) { app, s -> app.changesBlob(s, repo, sha, force) } ?: BlobText.Failed("Host offline")
    suspend fun fsRefs(sessionId: String): FsRefsResult? = withSession(sessionId) { app, s -> app.fsRefs(s) }
    suspend fun reviewAddComment(sessionId: String, body: AddCommentBody): ReviewComment? =
        withSession(sessionId) { app, s -> app.reviewAddComment(s, body) }
    suspend fun reviewResolve(sessionId: String, commentId: String): Boolean =
        withSession(sessionId) { app, s -> app.reviewResolve(s, commentId) } == true
    suspend fun reviewSubmit(sessionId: String): ReviewSubmitResult? =
        withSession(sessionId) { app, s -> app.reviewSubmit(s) }
    suspend fun reviewComments(sessionId: String): List<ReviewComment> =
        withSession(sessionId) { app, s -> app.reviewComments(s) }.orEmpty()
    suspend fun getWalkthrough(sessionId: String): Walkthrough? =
        withSession(sessionId) { app, s -> app.getWalkthrough(s) }

    /**
     * The owning host's walkthrough holder for [sessionId], or null when no host owns it.
     * Cluster G1: the shared shell's [dev.supermux.ui.shell.ShellActions] needs the holder the same
     * way the single-host wiring reaches [HostStore.walkthroughState] — the CAP check (a store
     * built without a `WalkthroughSeam` throws) stays at the call site, as it already did.
     */
    fun <T : Any> walkthroughState(sessionId: String): T? = appFor(sessionId)?.walkthroughState<T>(sessionId)

    /** Continue a conversation on the session's OWN host; null when the broker refused. */
    suspend fun continueConversation(
        source: SessionInfo,
        message: String,
        agent: String? = null,
        model: String? = null,
        reasoningLevel: String? = null,
    ): String? = appFor(source.id)?.continueConversation(source, message, agent, model, reasoningLevel)

    fun lspStatusQuery(sessionId: String, path: String) {
        withSessionSync(sessionId) { app, s -> app.lspStatusQuery(s, path) }
    }
    fun lspOpen(sessionId: String, serverId: String) { withSessionSync(sessionId) { app, s -> app.lspOpen(s, serverId) } }
    fun lspRpcOut(sessionId: String, serverId: String, message: String) {
        withSessionSync(sessionId) { app, s -> app.lspRpcOut(s, serverId, message) }
    }
    fun lspClose(sessionId: String, serverId: String) { withSessionSync(sessionId) { app, s -> app.lspClose(s, serverId) } }

    private suspend fun <R> withSession(sessionId: String, block: suspend (HostStore, SessionInfo) -> R): R? {
        val app = appFor(sessionId) ?: return null
        val s = sessionInfo(sessionId) ?: return null
        return block(app, s)
    }

    private fun withSessionSync(sessionId: String, block: (HostStore, SessionInfo) -> Unit) {
        val app = appFor(sessionId) ?: return
        val s = sessionInfo(sessionId) ?: return
        block(app, s)
    }

    // Workspace-scoped -------------------------------------------------------------
    fun setActiveView(workspaceId: String, viewId: String) { appForWorkspace(workspaceId)?.setActiveView(workspaceId, viewId) }
    fun addWorkspaceView(
        workspaceId: String,
        kind: String,
        state: JsonObject,
        id: String? = null,
        groupId: String? = null,
    ) { appForWorkspace(workspaceId)?.addWorkspaceView(workspaceId, kind, state, id, groupId) }
    suspend fun addView(workspaceId: String, body: AddViewBody): ViewDto? =
        appForWorkspace(workspaceId)?.addView(workspaceId, body)
    fun closeWorkspaceView(workspaceId: String, viewId: String) {
        appForWorkspace(workspaceId)?.closeWorkspaceView(workspaceId, viewId)
    }
    fun bindChatView(workspaceId: String, viewId: String, sessionId: String) {
        appForWorkspace(workspaceId)?.bindChatView(workspaceId, viewId, sessionId)
    }
    fun archiveWorkspace(workspaceId: String) { appForWorkspace(workspaceId)?.archiveWorkspace(workspaceId) }
    fun restoreWorkspace(workspaceId: String) { appForWorkspace(workspaceId)?.restoreWorkspace(workspaceId) }
    fun moveViewToWorkspace(viewId: String, toWorkspaceId: String) {
        appForWorkspace(toWorkspaceId)?.moveViewToWorkspace(viewId, toWorkspaceId)
    }
    suspend fun patchWorkspaceLayout(workspaceId: String, layout: LayoutNodeDto) {
        appForWorkspace(workspaceId)?.patchWorkspaceLayout(workspaceId, layout)
    }
    /**
     * A reorder scope can span hosts (the Agents, the flat list), so every host that owns one of
     * the rows gets the WHOLE order: its broker renumbers only the rows it has, each to its index in
     * the merged list, and the merged sidebar keeps exactly the order that was dropped.
     */
    fun reorderWorkspaces(orderedIds: List<String>) {
        val ids = orderedIds.toSet()
        val owners = conns.values.map { it.app }.filter { app -> app.workspaces.value.any { it.id in ids } }
        owners.ifEmpty { listOfNotNull(activeApp()) }.forEach { it.reorderWorkspaces(orderedIds) }
    }
    fun reorderSessions(orderedIds: List<String>) {
        val app = orderedIds.firstOrNull()?.let(::appFor) ?: activeApp()
        app?.reorderSessions(orderedIds)
    }
    fun connectWorkspaceTerminal(workspaceId: String, terminalId: String): TerminalClient =
        requireHost(appForWorkspace(workspaceId)).connectWorkspaceTerminal(workspaceId, terminalId)
    fun closeWorkspaceTerminal(workspaceId: String, terminalId: String) {
        appForWorkspace(workspaceId)?.closeWorkspaceTerminal(workspaceId, terminalId)
    }
    suspend fun listWorkspaceTerminals(workspaceId: String): List<TerminalSummary> =
        appForWorkspace(workspaceId)?.listWorkspaceTerminals(workspaceId).orEmpty()
    suspend fun workspaceFsRead(workspaceId: String, path: String): Result<String> =
        appForWorkspace(workspaceId)?.workspaceFsRead(workspaceId, path)
            ?: Result.failure(IllegalStateException("host offline"))
    suspend fun workspaceFsWrite(workspaceId: String, path: String, content: String): Boolean =
        appForWorkspace(workspaceId)?.workspaceFsWrite(workspaceId, path, content) == true
    /** #72: the Source Control seam of the host owning [workspaceId], or null when no host has it. */
    fun sourceControl(workspaceId: String, sessionId: String?): SourceControlApi? = appForWorkspace(workspaceId)?.sourceControl(workspaceId, sessionId)

    suspend fun workspaceStage(workspaceId: String, repo: String, paths: List<String>, staged: Boolean): Boolean =
        appForWorkspace(workspaceId)?.workspaceStage(workspaceId, repo, paths, staged) == true
    suspend fun workspaceFsDiff(workspaceId: String, base: String? = null): FsDiffResult? =
        appForWorkspace(workspaceId)?.workspaceFsDiff(workspaceId, base)

    suspend fun workspaceChangesBlob(workspaceId: String, repo: String, sha: String, force: Boolean): BlobText =
        appForWorkspace(workspaceId)?.workspaceChangesBlob(workspaceId, repo, sha, force) ?: BlobText.Failed("Host offline")
    suspend fun workspaceFsRefs(workspaceId: String): FsRefsResult? =
        appForWorkspace(workspaceId)?.workspaceFsRefs(workspaceId)

    // Host-global (active host, or an explicit recordId where the caller knows it) ----------
    fun spawn(workdir: String, name: String?, agent: String, model: String? = null, permissionMode: String? = null) {
        activeApp()?.spawn(workdir, name, agent, model, permissionMode)
    }
    fun revoke(n: String) { activeApp()?.revoke(n) }
    /**
     * Restart the active host's broker; true when the POST was accepted (cluster E3).
     *
     * Was a fire-and-forget launch into [fleetScope]: a 5xx or an unreachable broker looked exactly
     * like a successful restart, so Android spun for four seconds and claimed success. The shared
     * machine page surfaces the failure off this Boolean.
     */
    suspend fun restartBroker(): Boolean = activeApp()?.restartBroker() == true
    suspend fun restartBrokerResult(): dev.supermux.net.BrokerRestart =
        activeApp()?.restartBrokerResult() ?: dev.supermux.net.BrokerRestart.Failed
    fun bindMessageTts() { activeApp()?.bindMessageTts() }
    // Voice settings mutations (cluster E5). These were fire-and-forget `Unit`s launched into
    // [fleetScope], so a rejected save looked exactly like an accepted one and the picked chip
    // stayed on a value the broker never stored. They now carry [HostStore]'s Boolean, which the
    // shared `VoiceSettingsScreen` uses to revert the chip and show "couldn't save".
    suspend fun saveVoiceStt(engine: String?): Boolean = activeApp()?.saveVoiceStt(engine) == true
    suspend fun saveVoiceTts(engine: String?): Boolean = activeApp()?.saveVoiceTts(engine) == true
    suspend fun saveVoiceLanguages(languages: List<String>): Boolean =
        activeApp()?.saveVoiceLanguages(languages) == true
    suspend fun saveVoiceCleanup(engine: String?, model: String?): Boolean =
        activeApp()?.saveVoiceCleanup(engine, model) == true
    // Agents settings mutations (cluster E2). These used to be fire-and-forget `Unit`s that
    // launched into [fleetScope] and swallowed the result, so a failed save looked identical to a
    // successful one in the UI. They now carry [HostStore]'s typed suspend shapes — the shared
    // `AgentSettingsScreen` reports "couldn't save" off the returned Boolean.
    suspend fun agentSendCode(kind: String, code: String) { activeApp()?.sendAgentLoginCode(kind, code) }
    suspend fun agentCancelLogin(kind: String) { activeApp()?.cancelAgentLogin(kind) }
    suspend fun agentSaveSecret(kind: String, value: String): Boolean =
        activeApp()?.saveAgentSecret(kind, value) == true
    suspend fun openCodeSetKey(providerId: String, key: String): Boolean =
        activeApp()?.setOpenCodeKey(providerId, key) == true
    suspend fun openCodeFinishOAuth(providerId: String, method: Int, code: String): Boolean =
        activeApp()?.finishOpenCodeOAuth(providerId, method, code) == true
    /**
     * Disconnect a forge account; true when the broker accepted the delete (cluster E3).
     *
     * Was fire-and-forget, so Android dropped the row optimistically and a rejected delete left the
     * UI lying until the next reload. The shared `GitHostingScreen` keeps the row on false.
     */
    suspend fun forgeRemove(id: String): Boolean = activeApp()?.forgeRemove(id) == true
    /**
     * Proxies for the Settings section; `null` = the call failed (cluster E4).
     *
     * [proxies] stays the fire-and-forget list the session-links menu reads — it cannot tell a
     * transport failure from "no proxies", which is exactly the distinction the shared
     * machine page's Shared links need.
     */
    suspend fun proxiesForSettings(): List<ProxyDto>? = activeApp()?.proxiesForSettings()

    /**
     * The three proxy mutations, typed as the broker answers them (cluster E4).
     *
     * All three used to be fire-and-forget `launch`es into [fleetScope]: a rejected create, a
     * refused visibility flip and a failed delete each looked exactly like success, so Android's
     * page flipped the switch locally and dropped the row whatever the broker said.
     */
    suspend fun createProxy(sessionName: String, port: Int, domain: String? = null): CreateProxyResponse? =
        activeApp()?.createProxy(sessionName, port, domain)
    suspend fun setProxyPublic(domain: String, isPublic: Boolean): Boolean =
        activeApp()?.setProxyPublic(domain, isPublic) == true
    suspend fun removeProxy(domain: String): Boolean = activeApp()?.removeProxy(domain) == true

    /**
     * Session names on the ACTIVE host — what the expose-port form offers.
     *
     * Mirrors Android's `activeHostSessions`: with a single paired host (or none selected) every
     * session belongs to it, so the whole list stands. A Flow rather than a snapshot: a session
     * spawned (or the active host switched) while the Proxies screen is open must reach the form,
     * which a `.value` read at composition time never did.
     */
    val activeHostSessionNames: Flow<List<String>> =
        combine(sessions, sessionHost, hostViews, activeHost) { all, owner, hosts, active ->
            val scoped = if (hosts.size >= 2 && active != null) {
                all.filter { owner[it.id] == active }
            } else {
                all
            }
            scoped.map { it.name }
        }

    // Launcher prefs/draft moved to `dev.supermux.ui.prefs.UiPrefs` in cluster F1 — same two
    // settings keys, one owner, so the shared launcher does not care which store built its actions.

    suspend fun appConfig(): AppConfigDto? = activeApp()?.appConfig()
    /** PUT the active host's `onboarded` flag; false when there is no host or the write failed. */
    suspend fun setOnboarded(value: Boolean): Boolean = activeApp()?.setOnboarded(value) == true
    suspend fun usage(): UsageResponse? {
        val target = synchronized(lock) { activeRecordId() }
        val app = activeApp() ?: return null
        return app.usage()?.also { publishUsage(target, app) }
    }
    /** POST /usage/refresh on the active host — the snapshot comes back with `refreshing` set. */
    suspend fun refreshUsage(): UsageResponse? {
        val target = synchronized(lock) { activeRecordId() }
        val app = activeApp() ?: return null
        return app.refreshUsage()?.also { publishUsage(target, app) }
    }
    suspend fun redeemCodexReset(): CodexResetResult? = activeApp()?.redeemCodexReset()
    suspend fun redeemClaudeReset(): ClaudeResetResult? = activeApp()?.redeemClaudeReset()
    /** Replace the active host's held snapshot (the Codex redeem updates one provider in place). */
    fun applyUsage(usage: UsageResponse) {
        val target = synchronized(lock) { activeRecordId() }
        val app = activeApp() ?: return
        app.applyUsage(usage)
        publishUsage(target, app)
    }
    /** Null = the load FAILED (or no active host); empty = a real, empty glossary (cluster E5). */
    suspend fun fetchGlossary(): List<String>? = activeApp()?.fetchGlossary()
    suspend fun updateGlossary(terms: List<String>): List<String>? = activeApp()?.updateGlossary(terms)
    suspend fun curatorSettings(): CuratorSettingsResponse? = activeApp()?.curatorSettings()
    suspend fun saveCurator(
        enabled: Boolean,
        hour: Int,
        minute: Int,
        agent: String = "claude",
        model: String? = null,
        reasoningLevel: String? = null,
    ): CuratorSettingsResponse? = activeApp()?.saveCurator(enabled, hour, minute, agent, model, reasoningLevel)
    suspend fun runCuratorNow(): Boolean = activeApp()?.runCuratorNow() == true
    suspend fun listAgents(): AccountResult<List<PADto>> =
        activeApp()?.listAgents() ?: AccountResult.Failed(null, null, "No host is connected.")
    suspend fun createAgent(name: String, provider: String, model: String?, avatar: String? = null, effort: String? = null): AccountResult<Unit> =
        activeApp()?.createAgent(name, provider, model, avatar, effort) ?: AccountResult.Failed(null, null, "No host is connected.")
    suspend fun setAgentAvatar(id: String, json: String): AccountResult<Unit> =
        (appFor(id) ?: activeApp())?.setAgentAvatar(id, json) ?: AccountResult.Failed(null, null, "No host is connected.")
    suspend fun killAgent(id: String): AccountResult<Unit> =
        (appFor(id) ?: activeApp())?.killAgent(id) ?: AccountResult.Failed(null, null, "No host is connected.")
    suspend fun setDefaultAgent(id: String): AccountResult<Unit> =
        (appFor(id) ?: activeApp())?.setDefaultAgent(id) ?: AccountResult.Failed(null, null, "No host is connected.")
    suspend fun renameAgent(id: String, name: String): AccountResult<Unit> =
        (appFor(id) ?: activeApp())?.renameAgent(id, name) ?: AccountResult.Failed(null, null, "No host is connected.")
    /** Paired devices; `null` = the call failed (cluster E4 — Android showed "No devices" for it). */
    suspend fun devices(): List<DeviceDto>? = activeApp()?.devices()
    suspend fun addDevice(name: String): AddDeviceResponse? = activeApp()?.addDevice(name)
    /** Rename a device on the active host (#97). */
    suspend fun renameDevice(name: String, newName: String): AccountResult<DeviceDto> =
        activeApp()?.renameDevice(name, newName) ?: AccountResult.Failed(null, null, "No host is connected.")
    /** Revoke a device; true when the broker accepted the DELETE (cluster E4). */
    suspend fun revokeDevice(name: String): Boolean = activeApp()?.revokeDevice(name) == true
    // ── Worktrees ─────────────────────────────────────────────────────────
    /** #169: the active machine's importable conversations, and importing them. */
    suspend fun importableSessions(agent: String, days: Int) = activeApp()?.importableSessions(agent, days)
    suspend fun importSessions(agent: String, ids: List<String>) = activeApp()?.importSessions(agent, ids)
    suspend fun worktrees(refresh: Boolean = false) = activeApp()?.worktrees(refresh)
    suspend fun worktreeOrphans(offset: Int, limit: Int) = activeApp()?.worktreeOrphans(offset, limit)
    suspend fun worktreeChanges(id: String) = activeApp()?.worktreeChanges(id)
    /** Archive-dialog lookups go to the host that OWNS the session / workspace (not the active
     *  host), the same routing the archive-and-delete calls below use. */
    suspend fun worktreeForSessionWorkdir(sessionId: String, workdir: String) = appFor(sessionId)?.worktreeForWorkdir(workdir)
    suspend fun worktreeForWorkspaceWorkdir(workspaceId: String, workdir: String) =
        appForWorkspace(workspaceId)?.worktreeForWorkdir(workdir)
    suspend fun worktreeSizeForSession(sessionId: String, id: String) = appFor(sessionId)?.worktreeSize(id)
    suspend fun worktreeSizeForWorkspace(workspaceId: String, id: String) = appForWorkspace(workspaceId)?.worktreeSize(id)
    suspend fun deleteWorktrees(ids: List<String>) = activeApp()?.deleteWorktrees(ids)
    suspend fun killAndDeleteWorktree(id: String, worktreeIds: List<String>) = appFor(id)?.killAndDeleteWorktree(id, worktreeIds)
    suspend fun archiveWorkspaceAndDeleteWorktree(id: String, worktreeIds: List<String>) =
        appForWorkspace(id)?.archiveWorkspaceAndDeleteWorktree(id, worktreeIds)
    suspend fun closeViewAndDeleteWorktree(workspaceId: String, viewId: String, worktreeIds: List<String>) =
        appForWorkspace(workspaceId)?.closeViewAndDeleteWorktree(workspaceId, viewId, worktreeIds)
    /** Fire-and-forget variants (see [HostStore.killAndDeleteWorktree]); no owning host → onDone(null). */
    fun killAndDeleteWorktree(id: String, worktreeIds: List<String>, onDone: (List<WorktreeDeleteResultDto>?) -> Unit) {
        appFor(id)?.killAndDeleteWorktree(id, worktreeIds, onDone) ?: onDone(null)
    }
    fun archiveWorkspaceAndDeleteWorktree(id: String, worktreeIds: List<String>, onDone: (List<WorktreeDeleteResultDto>?) -> Unit) {
        appForWorkspace(id)?.archiveWorkspaceAndDeleteWorktree(id, worktreeIds, onDone) ?: onDone(null)
    }
    suspend fun archived(): List<ArchivedDto> = activeApp()?.archived().orEmpty()
    suspend fun updateStatus(): UpdateStatus? = activeApp()?.updateStatus()
    suspend fun getTelemetry(): dev.supermux.net.TelemetryState? = activeApp()?.getTelemetry()
    suspend fun setTelemetry(enabled: Boolean): dev.supermux.net.TelemetryState? = activeApp()?.setTelemetry(enabled)
    suspend fun getTelemetryRecent(): dev.supermux.net.TelemetryRecent? = activeApp()?.getTelemetryRecent()
    suspend fun getSearchEngine(): dev.supermux.net.SearchEngineSetting? = activeApp()?.getSearchEngine()
    suspend fun setSearchEngine(engine: String): dev.supermux.net.SearchEngineSetting? = activeApp()?.setSearchEngine(engine)
    suspend fun checkUpdate(): UpdateStatus? = activeApp()?.checkUpdate()
    suspend fun runUpdate(): RunUpdateResult? = activeApp()?.runUpdate()
    /** How [sessionId]'s chat reads its attachments — through the OWNING host's media cache. */
    fun media(sessionId: String): AttachmentMedia = object : AttachmentMedia {
        override fun peek(att: Attachment): ByteArray? = appFor(sessionId)?.media?.peek(att)

        override suspend fun bytes(att: Attachment, refresh: Boolean): ByteArray? =
            appFor(sessionId)?.media?.bytes(att, refresh)

        override suspend fun playableUri(att: Attachment): String? = appFor(sessionId)?.media?.playableUri(att)

        override suspend fun download(att: Attachment, progress: (received: Long, total: Long?) -> Unit): DownloadedFile? =
            appFor(sessionId)?.media?.download(att, progress)

        override fun cancelDownload(att: Attachment) {
            appFor(sessionId)?.media?.cancelDownload(att)
        }

        override fun downloadKey(att: Attachment): String? = appFor(sessionId)?.media?.downloadKey(att)
    }

    suspend fun listProjects(): List<String> = activeApp()?.listProjects().orEmpty()
    suspend fun validatePath(path: String): PathValidation? = activeApp()?.validatePath(path)
    suspend fun launcherModels(agent: String): List<ModelInfo> = activeApp()?.launcherModels(agent).orEmpty()
    suspend fun launcherReasoning(agent: String, model: String? = null): ReasoningResponse? =
        activeApp()?.launcherReasoning(agent, model)
    suspend fun launcherRepoInfo(workdir: String, fetch: Boolean = false): RepoInfo? =
        activeApp()?.launcherRepoInfo(workdir, fetch)
    suspend fun launcherProjectBranches(dir: String): GitBranches? = activeApp()?.launcherProjectBranches(dir)
    suspend fun launcherFolderState(dir: String): ProjectFolderState? = activeApp()?.launcherFolderState(dir)
    suspend fun launcherProjectPrefs(dir: String): ProjectPrefs? = activeApp()?.launcherProjectPrefs(dir)
    suspend fun launcherProjectPrs(dir: String, q: String = ""): OpenPrList? = activeApp()?.launcherProjectPrs(dir, q)
    suspend fun branchPrefixSetting(): BranchPrefixSetting? = activeApp()?.branchPrefixSetting()
    suspend fun setBranchPrefixSetting(prefix: String?): BranchPrefixSetting? = activeApp()?.setBranchPrefixSetting(prefix)
    suspend fun launcherProjectPr(dir: String, ref: String): OpenPrRead? = activeApp()?.launcherProjectPr(dir, ref)
    suspend fun launcherSwitchFolder(dir: String, name: String): GitSwitchResult? = activeApp()?.launcherSwitchFolder(dir, name)
    suspend fun setLauncherProjectPrefs(dir: String, workIn: String?, branchPrefix: String? = null): ProjectPrefs? =
        activeApp()?.setLauncherProjectPrefs(dir, workIn, branchPrefix)
    suspend fun launcherCommands(agent: String, workdir: String): List<SlashCommand> =
        activeApp()?.launcherCommands(agent, workdir).orEmpty()

    suspend fun lspLoad(): List<LspServer> = activeApp()?.lspLoad().orEmpty()
    suspend fun lspToggle(id: String, enabled: Boolean): List<LspServer>? = activeApp()?.lspToggle(id, enabled)
    suspend fun lspInstall(id: String): LspInstallResult? = activeApp()?.lspInstall(id)
    suspend fun lspAddCustom(
        id: String,
        label: String,
        command: String,
        extensions: List<String>,
        args: List<String> = emptyList(),
        languageId: String? = null,
        installCmd: String? = null,
    ): LspMutationResult? = activeApp()?.lspAddCustom(id, label, command, extensions, args, languageId, installCmd)
    suspend fun lspRemoveCustom(id: String): LspMutationResult? = activeApp()?.lspRemoveCustom(id)

    /**
     * Agent install/auth statuses off the active host.
     *
     * `null` — no active host, or the request failed — is DISTINCT from an empty list (a broker
     * that genuinely reports no agents), which is what the settings screen needs to tell "couldn't
     * load" from "nothing installed". Callers that only want kinds use `.orEmpty()`.
     */
    suspend fun agentStatuses(): List<AgentInstallStatus>? = activeApp()?.agentStatuses()
    suspend fun startAgentLogin(kind: String): AgentLoginState? = activeApp()?.startAgentLogin(kind)
    suspend fun startAgentInstall(kind: String): AgentInstallJob? = activeApp()?.startAgentInstall(kind)
    suspend fun agentInstallState(kind: String): AgentInstallJob? = activeApp()?.agentInstallState(kind)
    suspend fun agentLoginState(kind: String): AgentLoginState? = activeApp()?.agentLoginState(kind)
    suspend fun openCodeProviders(): List<OpenCodeProvider> = activeApp()?.openCodeProviders().orEmpty()
    suspend fun startOpenCodeOAuth(providerId: String, method: Int): OpenCodeOAuthStart? =
        activeApp()?.startOpenCodeOAuth(providerId, method)

    suspend fun forgesLoad(): ForgeConnectionsResponse? = activeApp()?.forgesLoad()
    suspend fun forgeAdd(kind: String, token: String, host: String?, transport: String): Boolean =
        activeApp()?.forgeAdd(kind, token, host, transport) == true
    suspend fun forgeImport(kind: String, transport: String): Boolean = activeApp()?.forgeImport(kind, transport) == true
    suspend fun listForges(): List<ForgeConnection> = activeApp()?.listForges().orEmpty()
    /**
     * The chat find bar's "All chats" across EVERY connected host, newest first. Null only when
     * every host failed; a host that failed alongside one that answered just contributes nothing.
     */
    suspend fun searchMessages(q: String, limit: Int = 50): List<dev.supermux.net.MessageSearchHit>? {
        val apps = synchronized(lock) { conns.values.map { it.app } }
        if (apps.isEmpty()) return null
        val results = kotlinx.coroutines.coroutineScope {
            apps.map { app -> async { app.searchMessages(q, limit) } }.awaitAll()
        }
        if (results.all { it == null }) return null
        return results.filterNotNull().flatten().sortedByDescending { it.ts }.take(limit)
    }

    suspend fun searchForge(query: String): ForgeSearchResponse? = activeApp()?.searchForge(query)
    suspend fun cloneForge(connectionId: String, owner: String, name: String): String? =
        activeApp()?.cloneForge(connectionId, owner, name)
    suspend fun createLocalRepo(name: String): String? = activeApp()?.createLocalRepo(name)
    suspend fun createForge(connectionId: String, name: String): String? = activeApp()?.createForge(connectionId, name)

    suspend fun proxies(): List<ProxyDto> = activeApp()?.proxies().orEmpty()
    suspend fun listDisplays(): List<DisplayStream> = activeApp()?.listDisplays().orEmpty()
    suspend fun startDisplay(
        sessionName: String,
        provider: String? = null,
        device: String? = null,
        width: Int? = null,
        height: Int? = null,
    ): DisplayStream? = activeApp()?.startDisplay(sessionName, provider, device, width, height)
    suspend fun stopDisplay(id: String) { activeApp()?.stopDisplay(id) }
    fun connectVnc(streamId: String): VncClient = requireHost(activeApp()).connectVnc(streamId)
    fun connectScrcpy(streamId: String): ScrcpyClient = requireHost(activeApp()).connectScrcpy(streamId)

    suspend fun createDraftSession(
        workdir: String,
        agent: String,
        model: String?,
        text: String,
        name: String? = null,
        reasoningLevel: String? = null,
        attachments: List<DraftAttachmentDto> = emptyList(),
        replaceDraftId: String? = null,
    ): String? = activeApp()?.createDraftSession(workdir, agent, model, text, name, reasoningLevel, attachments, replaceDraftId)

    suspend fun createSessionWithFirstMessage(
        workdir: String,
        agent: String,
        model: String?,
        reasoningLevel: String?,
        text: String,
        staged: List<StagedUpload>,
        worktree: Boolean,
        baseBranch: String?,
        replaceDraftId: String? = null,
        workspaceId: String? = null,
        name: String? = null,
        inheritFrom: String? = null,
        firstMessage: String? = null,
        hostRecordId: String? = null,
        permissionMode: String? = null,
    ): String? {
        val app = spawnTarget(hostRecordId, workspaceId) ?: return null
        val newId = app.createSessionWithFirstMessage(
            workdir, agent, model, reasoningLevel, text, staged, worktree, baseBranch,
            replaceDraftId, workspaceId, name, inheritFrom, firstMessage,
            permissionMode = permissionMode,
        ) ?: return null
        return newId
    }

    /**
     * Throwing twin used by the launcher so the broker's own refusal reaches the screen
     * (invalid workdir / spawn 4xx) instead of a generic failure. Same side effects.
     */
    suspend fun createSessionWithFirstMessageOrThrow(
        workdir: String,
        agent: String,
        model: String?,
        reasoningLevel: String?,
        text: String,
        staged: List<StagedUpload>,
        worktree: Boolean,
        baseBranch: String?,
        replaceDraftId: String? = null,
        workspaceId: String? = null,
        name: String? = null,
        inheritFrom: String? = null,
        firstMessage: String? = null,
        hostRecordId: String? = null,
        viewId: String? = null,
        permissionMode: String? = null,
        account: String? = null,
        /** #152: what the launcher picked (it wins over [worktree] / [baseBranch]). */
        source: SessionSourceBody? = null,
    ): String {
        val app = spawnTarget(hostRecordId, workspaceId)
            ?: throw IllegalStateException("No host connected")
        val newId = app.createSessionWithFirstMessageOrThrow(
            workdir, agent, model, reasoningLevel, text, staged, worktree, baseBranch,
            replaceDraftId, workspaceId, name, inheritFrom, firstMessage, viewId, permissionMode, account, source,
        )
        return newId
    }

    /**
     * "Continue in a new conversation" on [recordId]: build the shared spawn request from the source
     * session, create it on that host, then activate the chat view the broker adds for it.
     * Throws (not null) so the dialog can show the reason.
     */
    suspend fun continueInNewConversation(
        recordId: String,
        sourceSessionId: String,
        handoff: ContinueHandoff,
    ): String {
        val app = appForRecord(recordId) ?: activeApp() ?: throw IllegalStateException("No host connected")
        val source = app.sessions.value.firstOrNull { it.id == sourceSessionId }
            ?: _sessions.value.firstOrNull { it.id == sourceSessionId }
            ?: throw IllegalStateException("Source session not found")
        val text = handoff.message.trim()
        if (text.isEmpty() || source.workdir.isBlank()) {
            throw IllegalArgumentException("Need a workdir and a handoff message")
        }
        setActiveHost(recordId)
        val req = continueSpawnRequest(
            sourceWorkdir = source.workdir,
            sourceSessionId = source.id,
            sourceName = source.name,
            sourceAgent = source.agent,
            workspaceId = workspaceForSession(app.workspaces.value, sourceSessionId)?.id,
            handoff = handoff,
        )
        val newId = app.createSessionWithFirstMessage(
            workdir = req.workdir,
            agent = req.agent ?: "claude",
            model = req.model,
            reasoningLevel = req.reasoningLevel,
            text = text,
            staged = emptyList(),
            worktree = false,
            baseBranch = null,
            workspaceId = req.workspaceId,
            name = req.name,
            inheritFrom = req.inheritFrom,
            firstMessage = req.firstMessage,
        ) ?: throw IllegalStateException("Broker refused to start the session")
        activateChatView(recordId, newId)
        return newId
    }

    /** Spec §9.1: spawn a blank chat that joins [workspaceId] in that workspace's workdir. */
    suspend fun newChatInWorkspace(
        recordId: String,
        workspaceId: String,
        workdir: String,
        agent: String? = null,
        model: String? = null,
    ): String {
        setActiveHost(recordId)
        val app = appForRecord(recordId) ?: activeApp() ?: throw IllegalStateException("No host connected")
        if (workdir.isBlank()) throw IllegalArgumentException("Need a working directory")
        val validation = app.validatePath(workdir) ?: throw IllegalArgumentException("Could not validate path")
        val resolvedPath = validation.path
        if (!validation.ok || resolvedPath.isNullOrBlank()) {
            throw IllegalArgumentException(validation.error ?: "Invalid working directory")
        }
        val workspace = app.workspaces.value.firstOrNull { it.id == workspaceId }
            ?: workspaces.value.firstOrNull { it.id == workspaceId }
        val primaryAgent = workspace?.primarySessionId?.let { sid ->
            app.sessions.value.firstOrNull { it.id == sid }?.agent
                ?: _sessions.value.firstOrNull { it.id == sid }?.agent
        }
        val resolvedAgent = agent?.trim()?.takeIf { it.isNotEmpty() } ?: HandoffPrefill.defaultAgent(primaryAgent)
        val sessionId = try {
            app.spawnRequest(newChatHereRequest(workspaceId, resolvedPath, resolvedAgent, model))
        } catch (t: Throwable) {
            remapSpawnFailure(t)
        } ?: throw IllegalStateException("Session created but id not available yet")
        activateChatView(recordId, sessionId)
        return sessionId
    }

    private suspend fun activateChatView(recordId: String, sessionId: String) {
        val target = awaitChatViewForSession(workspaces, sessionId)
            ?: throw IllegalStateException("Chat view didn't appear in the workspace ($recordId)")
        setActiveView(target.workspaceId, target.viewId)
    }

    /**
     * Add a pre-multi-host broker from its legacy `/pair?t=…` QR. That URL already carries a durable
     * device bearer, so sending it to `/pair/claim` would incorrectly reject it as an expired claim.
     * Validate the bearer with endpoints old brokers have, then persist it directly.
     */
    suspend fun addLegacyHost(pair: PairUrl): AddHostResult {
        val api = BrokerApi(pair.baseUrl, pair.token, http)
        val validPairJson = runCatching { api.pairJson(pair.token) }.getOrNull()?.token == pair.token
        val validMe = if (validPairJson) false else runCatching { api.me() }.getOrNull()?.paired == true
        if (!validPairJson && !validMe) {
            return AddHostResult.Error(
                "The host rejected this pairing token. Check that it is reachable and generate a fresh QR if needed.",
            )
        }
        val identity = runCatching { api.getHost() }.getOrNull()
        val displayName = identity?.name?.takeIf { it.isNotBlank() } ?: legacyHostDisplayName(pair.baseUrl)
        val host = synchronized(lock) {
            store.addOrUpdate(
                displayName = displayName,
                token = pair.token,
                relayUrl = pair.baseUrl.takeIf(::isRelayHostUrl),
                directUrl = pair.baseUrl.takeUnless(::isRelayHostUrl),
                hostId = identity?.hostId?.takeIf { it.isNotBlank() },
                platform = identity?.platform,
                version = identity?.version,
            )
        }
        onHostsChanged()
        return AddHostResult.Added(host)
    }

    private fun legacyHostDisplayName(url: String): String =
        runCatching { io.ktor.http.Url(url).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Host"

    private fun isRelayHostUrl(url: String): Boolean = runCatching {
        val host = io.ktor.http.Url(url).host.lowercase()
        host == "relay.supermux.dev" || host.endsWith(".relay.supermux.dev")
    }.getOrDefault(false)

    companion object {
        /** #200: how often a host that will not connect has its token asked about. */
        internal const val TOKEN_CHECK_INTERVAL_MS = 60_000L

        /** The http(s) origins [h]'s pages come from: its relay's and its direct URL's (ws → http, wss → https). */
        fun webOriginsOf(h: PairedHost): Set<String> = listOfNotNull(h.relayUrl, h.directUrl)
            .filter { it.isNotBlank() }
            .mapNotNull { url ->
                val scheme = url.substringBefore("://", "").lowercase()
                val web = when (scheme) { "wss", "https" -> "https"; "ws", "http" -> "http"; else -> return@mapNotNull null }
                val authority = url.substringAfter("://").substringBefore('/').substringBefore('?').lowercase()
                authority.takeIf { it.isNotEmpty() }?.let { "$web://$it" }
            }
            .toSet()

        /** Transport preference for a paired host: relay first, else the direct/BYO URL (spec §3). */
        fun effectiveUrl(h: PairedHost): String? =
            h.relayUrl?.takeIf { it.isNotBlank() } ?: h.directUrl?.takeIf { it.isNotBlank() }

        /** Normalize a typed host URL (bare host → https://…, trim trailing slash); reject a
         *  non-http(s)/ws(s) scheme. Mirrors Android AppViewModel.normalizeHostUrl. */
        fun normalizeHostUrl(raw: String): String? {
            // platform-ok: a URL
            val t = raw.trim().trimEnd('/')
            if (t.isBlank()) return null
            return when {
                t.startsWith("http://") || t.startsWith("https://") ||
                    t.startsWith("ws://") || t.startsWith("wss://") -> t
                t.contains("://") -> null
                else -> "https://$t"
            }
        }
    }
}

/** A persistent project plus the recordId of the host whose broker owns it. */
data class HostProject(val hostId: String, val project: ProjectDto)

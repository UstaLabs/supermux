// Ported from apps/android/.../AppViewModel.kt (M1 scope) — keep reducer semantics in sync.
//
// This is the LOGIC CORE of the desktop client: it wires the shared BrokerClient (WS) and
// BrokerApi (HTTP) and reduces inbound ServerFrames into StateFlows the Compose UI observes.
// The Milestone-1 surface is ported here — sessions / messages / activity / agentState / bgTasks /
// commands + the send/viewing/control paths — plus the M3 editor filesystem surface (fsList/fsRead/
// fsWrite/fsSearch) and the finish job's surface (the finish_job + session_git reducer branches,
// finishReadiness, and #72's mergeIntoBase). Still-out-of-scope frames (LSP, displays) and features (uploads beyond
// Send args, dictation, models/reasoning, drafts, push, notifications) are deliberately no-op'd so the
// reducer stays a faithful subset of AppViewModel's `when (frame)`.
package dev.supermux.state

import dev.supermux.proto.NotificationPrefsPatch

import dev.supermux.proto.NotificationPrefs

import dev.supermux.ui.isAbsoluteEditorPath
import dev.supermux.state.AgentReplyEvent
import dev.supermux.state.StagedUpload
import dev.supermux.net.AddCommentBody
import dev.supermux.net.AddDeviceResponse
import dev.supermux.net.AgentInstallJob
import dev.supermux.net.AgentModelsResponse
import dev.supermux.net.AgentInstallStatus
import dev.supermux.net.AgentLoginState
import dev.supermux.net.AccountDto
import dev.supermux.net.AccountLoginStateDto
import dev.supermux.net.AccountRemovalPlanDto
import dev.supermux.net.SessionAccountResult
import dev.supermux.net.AppConfigDto
import dev.supermux.net.ArchivedDto
import dev.supermux.net.BlobText
import dev.supermux.net.BrokerApi
import dev.supermux.net.BrokerClient
import dev.supermux.util.PerfTrace
import dev.supermux.util.perfClientLogs
import dev.supermux.net.ChunkSource
import dev.supermux.chat.mimeForFileName
import dev.supermux.media.AttachmentMedia
import dev.supermux.media.MediaCache
import dev.supermux.media.MediaKey
import dev.supermux.media.RangeDownload
import dev.supermux.media.StoredFile
import dev.supermux.work.DownloadSource
import dev.supermux.work.DownloadedFile
import dev.supermux.work.hostFileId
import kotlin.random.Random
import dev.supermux.net.CreateProxyResponse
import dev.supermux.net.CuratorConfig
import dev.supermux.net.CuratorSettingsResponse
import dev.supermux.net.DeviceDto
import dev.supermux.net.DisplayStream
import dev.supermux.net.FinishReadiness
import dev.supermux.net.HostRequirements
import dev.supermux.net.KeepAwakeState
import dev.supermux.net.TelemetryRecent
import dev.supermux.net.TelemetryState
import dev.supermux.net.InstallGitResult
import dev.supermux.net.ForgeConnection
import dev.supermux.net.ForgeConnectionsResponse
import dev.supermux.net.ForgeSearchResponse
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
import dev.supermux.net.PathValidation
import dev.supermux.net.ProjectLocationConflict
import dev.supermux.net.AppletDto
import dev.supermux.net.ProxyDto
import dev.supermux.net.ReasoningResponse
import dev.supermux.net.RemoteRepo
import dev.supermux.net.RepoInfo
import dev.supermux.net.BranchPrefixSetting
import dev.supermux.net.OpenPrList
import dev.supermux.net.OpenPrRead
import dev.supermux.net.ProjectFolderState
import dev.supermux.net.ProjectPrefs
import dev.supermux.net.SessionSourceBody
import dev.supermux.net.ClaudeResetResult
import dev.supermux.net.CodexResetResult
import dev.supermux.net.ReviewComment
import dev.supermux.net.ReviewSubmitResult
import dev.supermux.net.RunUpdateResult
import dev.supermux.net.SpawnRequest
import dev.supermux.net.SpawnResponse
import dev.supermux.net.TerminalClient
import dev.supermux.net.toFsDiffResult
import dev.supermux.net.TerminalSummary
import dev.supermux.net.TranscribeResponse
import dev.supermux.net.UpdateCommentBody
import dev.supermux.net.UpdateStatus
import dev.supermux.net.Walkthrough
import dev.supermux.net.UsageResponse
import dev.supermux.net.ScrcpyClient
import dev.supermux.net.VncClient
import dev.supermux.net.WorktreeChangesDto
import dev.supermux.net.WorktreeDeleteResultDto
import dev.supermux.net.WorktreeForWorkdirDto
import dev.supermux.net.ImportResultDto
import dev.supermux.net.ImportableSessionsDto
import dev.supermux.net.WorktreeListDto
import dev.supermux.net.WorktreeOrphanPageDto
import dev.supermux.host.viewingFramesFor
import dev.supermux.proto.ActivityEvent
import dev.supermux.proto.Attachment
import dev.supermux.proto.AgentStatus
import dev.supermux.net.AddViewBody
import dev.supermux.net.PatchWorkspaceBody
import dev.supermux.net.MoveViewBody
import dev.supermux.net.PatchViewBody
import kotlin.concurrent.Volatile
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import dev.supermux.proto.ClientFrame
import dev.supermux.proto.CardRef
import dev.supermux.proto.FromCardDto
import dev.supermux.proto.FinishJobDto
import dev.supermux.proto.LogEntry
import dev.supermux.proto.ProjectDto
import dev.supermux.proto.SendArgs
import dev.supermux.proto.ServerFrame
import dev.supermux.proto.SessionInfo
import dev.supermux.proto.SlashCommand
import dev.supermux.proto.ViewDto
import dev.supermux.proto.WorkspaceDto
import dev.supermux.workspace.activeViewPatchBody
import dev.supermux.workspace.chatSessionIds
import io.ktor.client.HttpClient
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The `session` label on a launcher upload. The session does not exist yet when the file goes up
 * (the broker delivers it with the spawn's first turn); the broker only checks the device.
 */
internal const val LAUNCHER_UPLOAD_SESSION = "launcher"

/**
 * @param connectOnInit when false (tests), the constructor does NOT collect frames, launch the
 *   WS client, or start the viewing heartbeat — so [reduce] and the send helpers can run without
 *   a network. Production uses the default `true`.
 * @param sendFrameOverride injectable outbound-frame seam; defaults to `client.send`. Tests pass
 *   a capturing lambda to assert outbound ClientFrames without a live WebSocket.
 * @param apiOverride injectable HTTP seam mirroring [sendFrameOverride]. NOTE: BrokerApi is a
 *   FINAL concrete class (not open, no interface), so this cannot take a mock subclass — tests
 *   exercising HTTP paths construct a real BrokerApi against a ktor MockEngine HttpClient and
 *   pass it here.
 * @param onConnectionChange optional per-connection reachability signal (multi-host fleet UI —
 *   [FleetStore]): invoked `true` right after the control socket opens
 *   and `false` when it drops, forwarded straight to [BrokerClient]. Default null keeps every
 *   existing single-host caller/test unchanged.
 */
class HostStore(
    val baseUrl: String,
    private val token: String,
    scope: CoroutineScope,
    private val deps: HostStoreDeps,
    connectOnInit: Boolean = true,
    sendFrameOverride: (suspend (ClientFrame) -> Unit)? = null,
    apiOverride: BrokerApi? = null,
    onConnectionChange: ((Boolean) -> Unit)? = null,
    private val walkthroughSeam: WalkthroughSeam<*>? = null,
    private val bindTts: ((
        resolveEngine: suspend () -> String,
        speakRemoteStream: suspend (String, (ByteArray) -> Unit) -> Unit,
        speakRemoteUrl: suspend (String) -> String?,
    ) -> Unit)? = null,
) {
    /** #165: the address and key an iPhone's applet widgets call this host with (kept in the shared keychain). */
    fun widgetCredentials(): Pair<String, String> = baseUrl to token

    /** Own child scope — supervised and parented to the caller's [scope] — so [close] can cancel
     *  the collector / WS run-loop / heartbeat without tearing down the caller's scope, and one
     *  failed child never cancels its siblings. */
    private val stateScope =
        CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    /**
     * Collectors for [stateIn] projections. Sibling of [stateScope] (both children of the caller's
     * Job) so [close] can cancel WS/heartbeat without freezing projections, and so the caller
     * cancelling still tears projections down as a structured child.
     */
    private val projectionJob = SupervisorJob(scope.coroutineContext[Job])
    private val projectionScope = CoroutineScope(Dispatchers.Unconfined + projectionJob)
    internal val projectionsActive: Boolean get() = projectionJob.isActive

    private val http = deps.httpFactory(null)
    /** Card #76: the user's "Show replies as they're written" (on unless turned off), as the next subscribe sends it. */
    private val liveRepliesWanted = MutableStateFlow(true)
    val client = BrokerClient(
        baseUrl, token, http,
        onConnectionChange = onConnectionChange,
        subscribeFrame = { req ->
            subscribeFrameJson(viewingSessionIds, trace = PerfTrace.launchId, req = req, streams = liveRepliesWanted.value && deps.clientInfo?.surface in LIVE_REPLY_SURFACES)
        },
        clientInfo = deps.clientInfo,
    )
    val api = apiOverride ?: BrokerApi(baseUrl, token, http)

    // CIO's default per-request timeout is 15s — too short for the mic-dictation POST (M5-1): the
    // broker's whisper /transcribe is a real ASR job that routinely runs 20-30s (longer on a
    // GPU-less host / cold model load), so a 15s ceiling would time the dictation out before any
    // text comes back. Rather than raise the timeout for EVERY desktop HTTP call — which would let
    // a genuinely hung fs/git/usage/session endpoint block the UI for 120s instead of failing fast
    // at 15s — [transcribeAudio] gets its own [HttpClient]/[BrokerApi] pair with a longer, still-
    // bounded 120s timeout; every other call keeps [api]'s snappy CIO default. In tests, [apiOverride]
    // (a MockEngine-backed BrokerApi) backs BOTH [api] and [apiDictate] so a single fake covers the
    // whole surface, same as before this split.
    private val httpDictate = deps.httpFactory(120_000)
    private val apiDictate = apiOverride ?: BrokerApi(baseUrl, token, httpDictate)

    // Worktree calls (final review I-1): the broker deletes a batch SEQUENTIALLY (a big
    // `rm -rf node_modules` alone can pass 15 s) and by-workdir/changes run `du`, so on the 15 s
    // default a slow-but-successful call would read as "Broker unreachable" while the broker keeps
    // working. Lists/lookups share the 2-minute dictation client; deletes (plain and the three
    // archive-and-delete calls) get a lazily built 10-minute one. [apiOverride] backs both in tests.
    private val apiWorktreeRead = apiDictate
    private val httpWorktreeDelete = lazy { deps.httpFactory(WORKTREE_DELETE_TIMEOUT_MS) }
    private val apiWorktreeDelete by lazy { apiOverride ?: BrokerApi(baseUrl, token, httpWorktreeDelete.value) }
    // Read-aloud streams for as long as the broker is still synthesizing (a long message: well past a
    // minute), so on the 15 s default the stream was cut mid-message and nothing played. Own client.
    private val httpSpeak = lazy { deps.httpFactory(SPEAK_TIMEOUT_MS) }
    private val apiSpeak by lazy { apiOverride ?: BrokerApi(baseUrl, token, httpSpeak.value) }
    // Attachment downloads (the media cache): one 4 MB range per request, each allowed two minutes,
    // so a slow phone link finishes a long clip instead of hitting CIO's 15 s per-request ceiling.
    // Host-file downloads (#95) use it too: /fs/raw has no ranges, so a whole file (up to the host's
    // 64 MB cap) comes in one request.
    private val httpMedia = lazy { deps.httpFactory(MEDIA_TIMEOUT_MS) }
    private val apiMedia by lazy { apiOverride ?: BrokerApi(baseUrl, token, httpMedia.value) }
    // Session starts (card #75): POST /sessions answers once the worktree is made and the agent is up,
    // and CIO's 15 s default cut that short on desktop and Android. Its own client where the platform's
    // deadline is too short ([SESSION_START_TIMEOUT_MS]); elsewhere [api].
    private val httpStart = lazy { SESSION_START_TIMEOUT_MS?.let { deps.httpFactory(it) } }
    private val apiStart by lazy { apiOverride ?: httpStart.value?.let { BrokerApi(baseUrl, token, it) } ?: api }

    /** This host's record id in the fleet, set by [FleetStore] when it dials; null = no media cache. */
    @Volatile private var mediaHost: String? = null

    internal fun bindMedia(recordId: String) {
        mediaHost = recordId
    }

    private fun rangeDownload(fileId: String): RangeDownload = { from, to, sink ->
        runApi("fileRange") { apiMedia.fileRange(fileId, from, to, sink) }
    }

    /** #104: html cards' pages on this host, kept in memory by id. */
    val htmlPages: dev.supermux.net.HtmlPages = dev.supermux.net.HtmlPages(fetch = { id -> apiMedia.htmlPage(id) })

    /** How the chat reads this host's attachments: through the media cache once [bindMedia] ran. */
    val media: AttachmentMedia = object : AttachmentMedia {
        override fun peek(att: Attachment): ByteArray? {
            val host = mediaHost ?: return null
            return deps.media?.peek(host, att)
        }

        override suspend fun bytes(att: Attachment, refresh: Boolean): ByteArray? {
            val cache = deps.media
            val host = mediaHost
            if (cache == null || host == null) return fileBytes(att.file_id)
            return cache.bytes(
                host,
                att,
                fetch = { runApi("fileBytes") { apiMedia.fileBytes(att.file_id) } },
                download = rangeDownload(att.file_id),
                refresh = refresh,
            )
        }

        override suspend fun playableUri(att: Attachment): String? {
            val cache = deps.media ?: return null
            val host = mediaHost ?: return null
            return cache.playableUri(host, att, rangeDownload(att.file_id))
        }

        // #95: to a file through the media cache — the same transfer an inline clip of it plays from — or, on the
        // web, which has no files, into a Blob the browser fetches and holds itself.
        override suspend fun download(att: Attachment, progress: (received: Long, total: Long?) -> Unit): DownloadedFile? {
            val host = mediaHost ?: return null
            val name = att.name ?: att.file_id
            val mime = att.mime ?: "application/octet-stream"
            deps.browserDownload?.let { browser ->
                val (blob, size) = browser.fetch(api.fileUrl(att.file_id), api.authHeaders(), progress) ?: return null
                return DownloadedFile(name, mime, size, path = null, handle = blob)
            }
            val stored = deps.media?.file(host, att, rangeDownload(att.file_id), progress) ?: return null
            return DownloadedFile(name, mime, stored.size, stored.path)
        }

        // #95: what the store already holds, as a finished download — a look, never a request. The web keeps no
        // files (a browser Blob does not outlive the page): nothing is stored there.
        override suspend fun stored(att: Attachment): DownloadedFile? {
            if (deps.browserDownload != null) return null
            val host = mediaHost ?: return null
            val file = deps.media?.storedFile(host, att) ?: return null
            return DownloadedFile(att.name ?: att.file_id, att.mime ?: "application/octet-stream", file.size, file.path)
        }

        override fun cancelDownload(att: Attachment) {
            val host = mediaHost ?: return
            deps.media?.cancelFile(host, att.file_id)
        }

        override fun downloadKey(att: Attachment): String? {
            if (deps.media == null && deps.browserDownload == null) return null
            return mediaHost?.let { "att:$it/${att.file_id}" }
        }
    }

    /**
     * A host file for the DownloadCenter (#95: Files / editor "Save and open…"): its key, `fs:<host>:<path>@<version>`
     * (a fresh one each time when [version] is unknown), and its source. Null where this app keeps no downloads (no
     * media cache and no browser download) or once this host is closed.
     *
     * The file lands in the media store under an id made of its path, mtime and size from `/fs/stat`, so an unchanged
     * file is not fetched twice and Storage › Clear covers it. It can change between that stat and the read: the write
     * is kept only when as many bytes came as the stat said and a second stat after the transfer still sees the same
     * mtime and size; otherwise nothing is kept and the download fails, retryable (`/fs/raw` has no ranges, so a retry
     * starts over). On the web the browser streams `/fs/raw` into a Blob instead. The transfer runs inside `fetch`, so
     * cancelling the job stops it: the source needs no `cancel`.
     */
    fun hostFileDownload(path: String, version: String?): Pair<String, DownloadSource>? {
        val host = mediaHost ?: return null
        val cache = deps.media
        val browser = deps.browserDownload
        if (cache == null && browser == null) return null
        val name = dev.supermux.fs.pathLeaf(path)
        val mime = mimeForFileName(name) ?: "application/octet-stream"
        val source = object : DownloadSource {
            override suspend fun fetch(progress: (received: Long, total: Long?) -> Unit): DownloadedFile? {
                // Closed since: a closed host starts no download (and builds no client) again.
                if (mediaHost == null) return null
                if (browser != null) {
                    val (blob, size) = browser.fetch(api.hostFsRawUrl(path), api.authHeaders(), progress) ?: return null
                    return DownloadedFile(name, mime, size, path = null, handle = blob)
                }
                val stored = storeHostFile(cache ?: return null, host, path, name, progress) ?: return null
                return DownloadedFile(name, mime, stored.size, stored.path)
            }
        }
        val at = version ?: Random.nextInt().toUInt().toString(16).padStart(8, '0')
        return "fs:$host:$path@$at" to source
    }

    /** [path] into [cache]'s store as the version `/fs/stat` sees now; null when no whole copy of it came (see [hostFileDownload]). */
    private suspend fun storeHostFile(
        cache: MediaCache,
        host: String,
        path: String,
        name: String,
        progress: (received: Long, total: Long?) -> Unit,
    ): StoredFile? {
        val stat = apiMedia.hostFsStat(path)
        val size = stat.size ?: return null
        val mtime = stat.mtime ?: return null
        val key = MediaKey.of(host, hostFileId(path, mtime, size), name, null) ?: return null
        return cache.storeFile(key) { append ->
            var received = 0L
            apiMedia.hostFsRawTo(path) { buf, n ->
                append(buf, n)
                received += n
                progress(received, size)
            }
            // Whole, and still the version the first stat saw: it did not change while it came.
            received == size && apiMedia.hostFsStat(path).let { it.mtime == mtime && it.size == size }
        }
    }
    private val sendFrame: suspend (ClientFrame) -> Unit = sendFrameOverride ?: { client.send(it) }
    /** [sendFrame] that reports whether the frame reached the socket (a throwing override = not sent). */
    private val trySendFrame: suspend (ClientFrame) -> Boolean =
        if (sendFrameOverride == null) { f -> client.trySend(f) } else { f ->
            try {
                sendFrameOverride(f); true
            } catch (c: CancellationException) {
                currentCoroutineContext().ensureActive(); false
            } catch (e: Throwable) {
                false
            }
        }

    /** The host's file-system service (spec 2026-09-27): shared folder listings for every pane. */
    val fileSystem = dev.supermux.fs.FileSystemService(api, send = { sendFrame(it) }, scope = stateScope)

    // ── Viewing presence (mirrors iOS BrokerSession / web useViewing) ──────────────
    /** Session ids of chats currently on screen (one per visible group), or empty. */
    @Volatile private var viewingSessionIds: List<String> = emptyList()
    /** True when the window is foregrounded on the session list (no chat selected). */
    private var viewingOnList: Boolean = false
    private var viewingVisible: Boolean = false
    private var lastSentViewing: List<ClientFrame.Viewing>? = null
    private val _chatsOnScreen = MutableStateFlow<Set<String>>(emptySet())

    /**
     * Card #154: the chats on screen with this app in front, as its viewing presence reports them (a desktop window
     * counts only while focused). The assistant overlay stays quiet about a reply in one of these.
     */
    val chatsOnScreen: StateFlow<Set<String>> = _chatsOnScreen.asStateFlow()
    /** Card #62: chats whose live text this app wants without their being on screen ([pinLive]). */
    @Volatile private var livePinned: List<String> = emptyList()
    /** The optional frames the broker said it takes (its last snapshot's `accepts`): nothing until it says. */
    @Volatile private var brokerAccepts: Set<String> = emptySet()
    private val _brokerSnapshots = MutableStateFlow(0)
    /** #191: how many snapshots arrived (one per (re)connect): per-socket state is said again after each. */
    val brokerSnapshots: StateFlow<Int> = _brokerSnapshots.asStateFlow()
    /** Whether the broker takes the optional client frame [type] (its last snapshot's `accepts`). */
    fun brokerTakes(type: String): Boolean = type in brokerAccepts
    /** A broker answered "unknown frame type" on this store already: said once in the log, never to the user. */
    @Volatile private var unknownFrameLogged = false
    private var viewingHeartbeat: Job? = null

    // ── StateFlows (M1 read surface) ───────────────────────────────────────────────
    /** The public flows lag [_state] by one dispatch; read [state.value] for a synchronous view. */
    private val _state = MutableStateFlow(HostState())
    val state: StateFlow<HostState> = _state.asStateFlow()
    val sessions: StateFlow<List<SessionInfo>> =
        _state.map { it.sessions }.stateIn(projectionScope, SharingStarted.Eagerly, emptyList())
    val workspaces: StateFlow<List<WorkspaceDto>> =
        _state.map { it.workspaces }.stateIn(projectionScope, SharingStarted.Eagerly, emptyList())
    /** See [HostState.archivedPending]. */
    val archivedPending: StateFlow<Boolean> =
        _state.map { it.archivedPending }.stateIn(projectionScope, SharingStarted.Eagerly, false)
    val archivedWorkspaces: StateFlow<List<WorkspaceDto>> =
        _state.map { it.archivedWorkspaces }.stateIn(projectionScope, SharingStarted.Eagerly, emptyList())
    val messages: StateFlow<Map<String, List<LogEntry>>> =
        _state.map { it.messages }.stateIn(projectionScope, SharingStarted.Eagerly, emptyMap())
    val activity: StateFlow<Map<String, List<ActivityEvent>>> =
        _state.map { it.activity }.stateIn(projectionScope, SharingStarted.Eagerly, emptyMap())
    val requests: StateFlow<Map<String, List<dev.supermux.proto.PromptRequest>>> =
        _state.map { it.requests }.stateIn(projectionScope, SharingStarted.Eagerly, emptyMap())
    val closedRequests: StateFlow<Map<String, List<ClosedRequest>>> =
        _state.map { it.closedRequests }.stateIn(projectionScope, SharingStarted.Eagerly, emptyMap())
    val lastError: StateFlow<String?> =
        _state.map { it.lastError }.stateIn(projectionScope, SharingStarted.Eagerly, null)
    val permissionModes: StateFlow<Map<String, List<dev.supermux.proto.PermissionModeInfo>>> =
        _state.map { it.permissionModes }.stateIn(projectionScope, SharingStarted.Eagerly, emptyMap())
    val muxHome: StateFlow<String?> =
        _state.map { it.muxHome }.stateIn(projectionScope, SharingStarted.Eagerly, null)
    /** The broker host's home folder: each host's own, where `inferHomeDir` guesses one from a path. */
    val homeDir: StateFlow<String?> =
        _state.map { it.homeDir }.stateIn(projectionScope, SharingStarted.Eagerly, null)
    val agentState: StateFlow<Map<String, AgentStatus>> =
        _state.map { it.agentStateWithAgents() }.stateIn(projectionScope, SharingStarted.Eagerly, emptyMap())
    val agentErrors: StateFlow<Map<String, ServerFrame.AgentError>> =
        _state.map { it.agentErrors }.stateIn(projectionScope, SharingStarted.Eagerly, emptyMap())
    val bgTasks: StateFlow<Map<String, List<ServerFrame.BgTask>>> =
        _state.map { it.bgTasks }.stateIn(projectionScope, SharingStarted.Eagerly, emptyMap())
    /** Session id → subagents (running + recent finished), ordered by start. */
    val subagents: StateFlow<Map<String, List<dev.supermux.proto.Subagent>>> =
        _state.map { it.subagents }.stateIn(projectionScope, SharingStarted.Eagerly, emptyMap())
    /** Caller session id → the councils it called (spec §5), ordered by creation. */
    val councils: StateFlow<Map<String, List<dev.supermux.proto.CouncilView>>> =
        _state.map { it.councils }.stateIn(projectionScope, SharingStarted.Eagerly, emptyMap())
    /** Card #76: session → its live reply / thinking (only the chats on screen get any). */
    val liveReplies: StateFlow<Map<String, List<LiveReply>>> =
        _state.map { it.live }.stateIn(projectionScope, SharingStarted.Eagerly, emptyMap())
    private val _pendingSend = MutableStateFlow<Set<String>>(emptySet())
    val pendingSend: StateFlow<Set<String>> = _pendingSend
    /** Chat messages written while the socket was down, in order; sent after the next snapshot. */
    private val outbox = MutableStateFlow<List<ClientFrame.Send>>(emptyList())
    val commands: StateFlow<Map<String, List<SlashCommand>>> =
        _state.map { it.commands }.stateIn(projectionScope, SharingStarted.Eagerly, emptyMap())
    /** Sessions whose chat holds its whole history page and extras (card #54's "fully shown"). */
    val loadedChats: StateFlow<Set<String>> =
        _state.map { it.completeLogs intersect it.completeExtras }.stateIn(projectionScope, SharingStarted.Eagerly, emptySet())
    /** Per-session resolution state of the slash-command set (true = fully resolved). */
    val commandsResolved: StateFlow<Map<String, Boolean>> =
        _state.map { it.commandsResolved }.stateIn(projectionScope, SharingStarted.Eagerly, emptyMap())
    /** #144: sessions whose compaction is running (session id → compaction id). */
    val compacting: StateFlow<Map<String, String>> =
        _state.map { it.compacting }.stateIn(projectionScope, SharingStarted.Eagerly, emptyMap())
    /** Per-session walkthrough holders. Created and updated by [walkthroughSeam] on first frame. */
    private val walkthroughs = mutableMapOf<String, Any>()

    /** #122 phase 4: the Browser tab comments this host has stored, by id, as the agents answer them. */
    private val _browserComments = MutableStateFlow<Map<String, dev.supermux.net.BrowserCommentDto>>(emptyMap())
    val browserComments: StateFlow<Map<String, dev.supermux.net.BrowserCommentDto>> = _browserComments.asStateFlow()

    /** Keeps [comments] (what the broker answered a send), so their pins follow before any frame arrives. */
    fun rememberBrowserComments(comments: List<dev.supermux.net.BrowserCommentDto>) {
        _browserComments.update { map -> map + comments.associateBy { it.id } }
    }

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> walkthroughState(sessionId: String): T {
        val seam = requireNotNull(walkthroughSeam) { "HostStore was built without a WalkthroughSeam" } as WalkthroughSeam<Any>
        return walkthroughs.getOrPut(sessionId) { seam.create(sessionId) } as T
    }
    /**
     * Session id → ISO last_read_at. Seeded from snapshot `reads`, updated by `session_read`
     * frames and optimistic [markRead] when the user opens a chat (web/Android parity).
     */
    val lastRead: StateFlow<Map<String, String>> =
        _state.map { it.lastRead }.stateIn(projectionScope, SharingStarted.Eagerly, emptyMap())

    // ── The finish job ─────────────────────────────────────────────────────────────
    // The last/in-flight finish job per session, keyed by session id. Seeded from each
    // SessionInfo.finish_job in the Snapshot and kept current by the FinishJobFrame reducer;
    // #72's "Merge into <base>" line reads it.
    val finishJobs: StateFlow<Map<String, FinishJobDto>> =
        _state.map { it.finishJobs }.stateIn(projectionScope, SharingStarted.Eagerly, emptyMap())


    // ── Notifications (M5-3) ────────────────────────────────────────────────────────
    // Raw agent-reply pulses (direction="outbound", op="reply" MessageAppend entries only),
    // folded by [reduce] and consumed by AppShell's NotificationController — see
    // NotifyDecision.kt for the PURE viewed/muted decision this flow feeds. A replay-0 +
    // bounded buffer with DROP_OLDEST (transient signal, not state): DROP_OLDEST keeps the freshest reply flowing rather
    // than suspending the reducer on a full buffer — a burst of replies while the collector is
    // briefly busy shouldn't block message delivery, and NotificationDedup coalesces the burst
    // into one toast regardless.
    private val _agentReplies = MutableSharedFlow<AgentReplyEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val agentReplies: SharedFlow<AgentReplyEvent> = _agentReplies.asSharedFlow()

    /** #190: notifications seen on another device (`notifications_cleared`): the app takes them off this one at once. */
    private val _notificationsCleared = MutableSharedFlow<List<String>>(
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val notificationsCleared: SharedFlow<List<String>> = _notificationsCleared.asSharedFlow()

    /** #189: this host's applets' notices (supermux.notify), for an app without push (the desktop) to show itself. */
    private val _appletNotices = MutableSharedFlow<ServerFrame.AppletNotice>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val appletNotices: SharedFlow<ServerFrame.AppletNotice> = _appletNotices.asSharedFlow()

    // ── LSP (M4g-3/M4g-4) ───────────────────────────────────────────────────────────
    // lsp_status keyed "session|path" (mirrors AppViewModel:163-166); lsp_ready/lsp_error/lsp_exit
    // patch matching entries via [markLspState] since they only carry session+serverId. lsp_rpc
    // (inbound) is a raw relay SharedFlow — LspBridge (Task 2) filters it by session+serverId.
    val lspStatus: StateFlow<Map<String, ServerFrame.LspStatus>> =
        _state.map { it.lspStatus }.stateIn(projectionScope, SharingStarted.Eagerly, emptyMap())

    private val _lspRpc = MutableSharedFlow<ServerFrame.LspRpcIn>(extraBufferCapacity = 256)
    val lspRpc: SharedFlow<ServerFrame.LspRpcIn> = _lspRpc.asSharedFlow()

    // Live install progress/result per LSP serverId (M4g-4). Drives LspSettingsScreen's streamed
    // install log + terminal result row — mirrors AppViewModel:173-180.
    val lspInstallLog: StateFlow<Map<String, List<String>>> =
        _state.map { it.lspInstallLog }.stateIn(projectionScope, SharingStarted.Eagerly, emptyMap())

    val lspInstallDone: StateFlow<Map<String, ServerFrame.LspInstallDone>> =
        _state.map { it.lspInstallDone }.stateIn(projectionScope, SharingStarted.Eagerly, emptyMap())

    // ── Displays (M5-2) ─────────────────────────────────────────────────────────────
    // Live display streams, kept in sync via display_added/display_removed frames (seeded on
    // demand by [listDisplays]) — mirrors AppViewModel:158-161.
    val displays: StateFlow<List<DisplayStream>> =
        _state.map { it.displays }.stateIn(projectionScope, SharingStarted.Eagerly, emptyList())

    /** The broker's persistent project catalog (snapshot + `projects_changed`). */
    val projects: StateFlow<List<ProjectDto>> =
        _state.map { it.projects }.stateIn(projectionScope, SharingStarted.Eagerly, emptyList())

    /** False until a frame carried a project catalog — an old broker never sets it (path grouping only). */
    val projectCatalogKnown: StateFlow<Boolean> =
        _state.map { it.projectCatalogKnown }.stateIn(projectionScope, SharingStarted.Eagerly, false)

    private val _archivedSessions = MutableStateFlow<List<ArchivedDto>>(emptyList())
    val archivedSessions: StateFlow<List<ArchivedDto>> = _archivedSessions.asStateFlow()

    // Last GET /usage (or usage_updated) snapshot. The Usage popover renders this immediately
    // on open and updates in place when a usage_updated frame arrives — never waits on the
    // network to draw. Seeded by [usage]/[refreshUsage]; WS [ServerFrame.UsageUpdated] replaces it.
    // The launcher's model catalog (GET /agents/models), fetched on every snapshot (= connect or
    // reconnect) and on `agent_models_changed` — never per New Session open. Null until the first
    // answer, and stays null on a broker older than the endpoint (the launcher then asks per call).
    private val _agentModels = MutableStateFlow<AgentModelsResponse?>(null)
    val agentModels: StateFlow<AgentModelsResponse?> = _agentModels
    private var agentModelsJob: Job? = null

    private val _usage = MutableStateFlow<UsageResponse?>(null)
    val usageSnapshot: StateFlow<UsageResponse?> = _usage
    /** Bumped by every write of [_usage], under [usageLock], so an HTTP answer can tell a newer snapshot overtook it. */
    private var usageVersion = 0L
    private val usageLock = SynchronizedObject()

    /**
     * What this host still needs to run agents (git), from the `host_requirements` frame the
     * broker sends after every snapshot and on every change. Null until it speaks (or forever on
     * an older broker) — render nothing for null.
     */
    private val _hostRequirements = MutableStateFlow<HostRequirements?>(null)
    val hostRequirements: StateFlow<HostRequirements?> = _hostRequirements.asStateFlow()

    /**
     * "Keep this computer awake" on this host, from the `keep_awake` frame (after every snapshot
     * and on every change) and from [getKeepAwake]/[setKeepAwake]. Null until the broker speaks
     * (or forever on an older broker).
     */
    private val _keepAwake = MutableStateFlow<KeepAwakeState?>(null)
    val keepAwake: StateFlow<KeepAwakeState?> = _keepAwake.asStateFlow()

    /** Anonymous telemetry on this host, from [getTelemetry]/[setTelemetry] and the `telemetry` frame. */
    private val _telemetry = MutableStateFlow<TelemetryState?>(null)
    val telemetry: StateFlow<TelemetryState?> = _telemetry.asStateFlow()

    /**
     * Has this broker finished first-run setup? `null` until the first snapshot arrives — a host
     * that gates a setup wizard on this must not decide while it is null (it would flash the wizard
     * or the shell before the broker has spoken). Live: every snapshot republishes it, and
     * [setOnboarded] flips it on a successful write.
     *
     * Declared above `init` by this class's convention (state first, wiring after), not to dodge a
     * race: the frame collector `init` starts feeds [reduce], and `BrokerClient`'s frame flow has
     * replay 0, so no snapshot can be delivered into an uninitialised field however this is ordered.
     */
    private val _onboarded = MutableStateFlow<Boolean?>(null)
    val onboarded: StateFlow<Boolean?> = _onboarded.asStateFlow()

    // ── Applets (#117): the host's applets and their pins, for the sidebar grid and All applets. Null = not loaded yet,
    // or a broker without applets (its GET /applets fails): the app then shows no Applets section at all.
    private val _applets = MutableStateFlow<List<AppletDto>?>(null)
    val applets: StateFlow<List<AppletDto>?> = _applets.asStateFlow()
    private var appletsJob: Job? = null

    // ── Notification settings (#163) ──────────────────────────────────────────────────────────
    // The person's, kept on the broker: fetched at every snapshot, replaced by `notification_prefs` frames (a change on
    // any device). Null while unknown or on an older broker, which has no such settings (the app then shows Mute).
    private val _notificationPrefs = MutableStateFlow<NotificationPrefs?>(null)
    val notificationPrefs: StateFlow<NotificationPrefs?> = _notificationPrefs.asStateFlow()
    private var notificationPrefsJob: Job? = null

    fun refreshNotificationPrefs() {
        notificationPrefsJob?.cancel()
        notificationPrefsJob = stateScope.launch {
            runApi("notificationPrefs") { api.getNotificationPrefs() }?.let { _notificationPrefs.value = it }
        }
    }

    /**
     * Applies [patch] at once (the page and the menus show it), then keeps what the broker answers. Null on success,
     * else why it failed; a failure puts the settings back as they were.
     */
    suspend fun patchNotificationPrefs(patch: NotificationPrefsPatch): String? {
        val before = _notificationPrefs.value ?: return "not connected"
        _notificationPrefs.value = patch.applyTo(before)
        return try {
            _notificationPrefs.value = api.patchNotificationPrefs(patch)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _notificationPrefs.value = before
            e.message ?: "couldn't save"
        }
    }
    /**
     * Each applet's icon as last fetched, by applet id, with the [AppletDto.updatedAt] it was fetched for: served while
     * the host is out of reach, and written to the offline cache with the list (FleetStore.writeSnapshots).
     */
    private val appletIcons = mutableMapOf<String, Pair<String, ByteArray>>()
    /** Guards [appletIcons] (a SynchronizedObject: Kotlin/Native's synchronized takes nothing else). */
    private val appletIconsLock = SynchronizedObject()

    /** The icons [appletIcons] holds, base64 by applet id, for the offline cache. */
    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    fun cachedAppletIcons(): Map<String, String> = synchronized(appletIconsLock) {
        appletIcons.mapValues { (_, v) -> kotlin.io.encoding.Base64.encode(v.second) }
    }

    // ── Accounts state (slice A3b) — the calls live with the other settings calls below.
    private val _accounts = MutableStateFlow<List<AccountDto>?>(null)
    /** Every agent's accounts (system first per agent), live once [ensureAccounts] ran. */
    val accounts: StateFlow<List<AccountDto>?> = _accounts.asStateFlow()
    private var accountsWanted = false
    private var accountsJob: Job? = null

    private val _accountsAutoSwitch = MutableStateFlow<Boolean?>(null)
    /** GET/PUT /settings/accounts `autoSwitch`, kept current by `accounts_settings`. */
    val accountsAutoSwitch: StateFlow<Boolean?> = _accountsAutoSwitch.asStateFlow()
    private val _accountsAutoResume = MutableStateFlow<Boolean?>(null)
    /** #92: GET/PUT /settings/accounts `autoResume`, kept current by `accounts_settings`. */
    val accountsAutoResume: StateFlow<Boolean?> = _accountsAutoResume.asStateFlow()
    private val _accountsCompactBeforeWait = MutableStateFlow<Boolean?>(null)
    /** #146: GET/PUT /settings/accounts `compactBeforeWait`, kept current by `accounts_settings`. */
    val accountsCompactBeforeWait: StateFlow<Boolean?> = _accountsCompactBeforeWait.asStateFlow()

    private val _accountLogins = MutableSharedFlow<AccountLoginStateDto>(extraBufferCapacity = 32)
    /** Every `account_login_state` frame (all logins; filter by `loginId`). */
    val accountLogins: SharedFlow<AccountLoginStateDto> = _accountLogins.asSharedFlow()

    private val _agentsChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    /** Every `agents_changed` frame: the Agent list is stale, reload it. */
    val agentsChanged: SharedFlow<Unit> = _agentsChanged.asSharedFlow()

    private val _resynced = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    /** Every snapshot (= connect or reconnect): anything fetched before it may be stale. */
    val resynced: SharedFlow<Unit> = _resynced.asSharedFlow()

    /** Reload the Agent list: on `agents_changed`, and after a reconnect (frames sent while the
     *  socket was down are lost, so a change made then would otherwise never show). */
    val agentsReload: Flow<Unit> = merge(agentsChanged, resynced)

    /** Whether the client has a fresh snapshot from the broker (i.e. we're synced/connected). */
    val connected: Boolean get() = client.sync.synced

    /** Dial the broker now instead of waiting out the reconnect backoff (card #121's Retry). */
    fun retryNow() = client.retryNow()

    init {
        PerfTrace.milestone("host.init", "host" to baseUrl)
        attachMessageTts()
        if (connectOnInit) {
            // Guarded per-frame: one poison frame drops one update, never the whole collector.
            // The socket opens only once this collector listens: `frames` keeps no replay, so a
            // snapshot that arrived while the caller's (UI) thread was still busy — before it first
            // ran this coroutine — was dropped, and the app showed no sessions until a reconnect
            // (card #76; HostStoreStartupRaceTest).
            stateScope.launch {
                client.frames
                    // Off the UI thread: on the caller's (UI) dispatcher the connect waited for the
                    // first, heavy frame to finish (~0.9 s at launch on desktop, card #54), and every
                    // frame — the 2.3 MB snapshot included — was decoded there. Frames still reduce
                    // in [stateScope].
                    .onSubscription {
                        stateScope.launch(Dispatchers.Default) {
                            // The first subscribe already carries the stored choice: a device that turned live
                            // replies off never asks for them, not even once before a resubscribe.
                            liveRepliesWanted.value = liveRepliesOn(deps.settings.string(SettingsKeys.LIVE_REPLIES).first())
                            client.run()
                        }
                    }
                    .collect { guarded("reduce") { reduce(it) } }
            }
            // Card #76: turning live replies on or off in Settings applies at once: the socket reconnects and its
            // subscribe asks (or no longer asks); the snapshot that follows carries live text only if it asked.
            stateScope.launch {
                deps.settings.string(SettingsKeys.LIVE_REPLIES).collect { stored ->
                    val on = liveRepliesOn(stored)
                    if (on != liveRepliesWanted.value) {
                        liveRepliesWanted.value = on
                        client.resubscribe()
                    }
                }
            }
            ensureViewingHeartbeat()
        }
    }

    /** Run [block], swallowing (and logging) any failure — used to guard the frame collector so
     *  a throwing reducer branch never cancels the collecting coroutine. Internal for tests. */
    internal fun guarded(op: String, block: () -> Unit) {
        runCatching(block).onFailure { e -> println("[HostStore] $op error: $e") }
    }

    /**
     * Run a suspending broker call, logging any failure and returning null — EXCEPT a real
     * cancellation, which must propagate. A bare `runCatching { suspend call }` (the previous
     * pattern here) swallows the CancellationException a cancelled [stateScope] injects mid-call,
     * letting the coroutine "complete normally" after cancellation — a structured-concurrency trap.
     *
     * SUBTLETY: rethrowing every CancellationException would be wrong too. [BrokerApi.decode]
     * deliberately surfaces HTTP / decode / transport failures AS CancellationException (its SKIE
     * graceful-degradation contract — see its KDoc), so e.g. a 404 from /api/term/list arrives
     * here as a CancellationException that does NOT mean "cancelled". `ensureActive()`
     * discriminates: it rethrows only when THIS coroutine's job was actually cancelled; the
     * BrokerApi sentinel falls through to the log-and-null path (graceful degradation preserved).
     */
    private suspend fun <T> runApi(op: String, block: suspend () -> T): T? =
        try {
            block()
        } catch (c: CancellationException) {
            currentCoroutineContext().ensureActive()
            println("[HostStore] $op failed: ${c.message}")
            null
        } catch (e: Throwable) {
            println("[HostStore] $op failed: $e")
            null
        }

    /** True once a broker answered a bare 404 on `/changes` (route missing); reset on a Snapshot (reconnect). */
    @Volatile private var noChangesRoute = false

    @Suppress("UNCHECKED_CAST")
    private fun applyWalkthroughFrame(sessionId: String, frame: ServerFrame) {
        val seam = (walkthroughSeam ?: return) as WalkthroughSeam<Any>
        seam.apply(walkthroughs.getOrPut(sessionId) { seam.create(sessionId) }, frame)
    }

    // ── ServerFrame reducer (ported subset of AppViewModel's when(frame)) ──────────

    /** Fold one inbound frame into HostState plus side effects. Public for reducer tests. */
    fun reduce(frame: ServerFrame) {
        val start = PerfTrace.elapsedMicros()
        _state.update { reduceHostFrame(it, frame) }
        val micros = PerfTrace.elapsedMicros() - start
        PerfTrace.countReduce(frame::class.simpleName ?: "?", micros)
        if (PerfTrace.startActive) markStartFrame(frame)
        if (frame is ServerFrame.Snapshot) {
            PerfTrace.milestone(
                "state.snapshot.reduced",
                "ms" to micros / 1000,
                "sessions" to frame.sessions.size,
                "workspaces" to frame.workspaces.size,
                "archivedWorkspaces" to frame.archivedWorkspaces.size,
                "host" to baseUrl,
            )
        }
        onFrameEffects(frame)
    }

    /** Card #75: the first frames of the session a launcher Send is creating, under its start trace. */
    private fun markStartFrame(frame: ServerFrame) {
        when (frame) {
            is ServerFrame.SessionAdded -> PerfTrace.startTraceFor(frame.session.id, frame.session.workdir, frame.session.repo_root)
                ?.let { PerfTrace.once("start.session_added", "session" to frame.session.id, trace = it) }
            is ServerFrame.MessageAppend -> PerfTrace.startTraceFor(frame.session)?.let { trace ->
                when {
                    frame.entry.direction.startsWith("in") -> PerfTrace.once("start.message.echoed", trace = trace)
                    frame.entry.direction == "outbound" && frame.entry.op == "reply" ->
                        PerfTrace.once("start.reply.arrived", "chars" to frame.entry.text?.length, trace = trace)
                }
            }
            is ServerFrame.AgentState -> if (frame.working) {
                // Card #75: "starting" is the session being woken; the agent is working once it says so.
                val mark = if (frame.detail == "starting") "start.agent.starting" else "start.agent.working"
                PerfTrace.startTraceFor(frame.session)?.let { PerfTrace.once(mark, "detail" to frame.detail, trace = it) }
            }
            is ServerFrame.ActivityAppend -> PerfTrace.startTraceFor(frame.session)?.let { PerfTrace.once("start.activity", trace = it) }
            is ServerFrame.CommandsChanged -> PerfTrace.startTraceFor(frame.session)?.let { PerfTrace.once("start.commands", "count" to frame.commands.size, trace = it) }
            else -> {}
        }
    }

    // ── Load-time trace shipping (card #54) ─────────────────────────────────────────────────────
    // A broker with tracing on says so in its snapshot; from then on this host gets every trace
    // event the app records (launch, chat opens, requests, per-type frame stats), every 2 s.

    private var perfJob: Job? = null
    private var perfCursor = 0L

    private fun setPerfShipping(on: Boolean) {
        PerfTrace.setShipping(baseUrl, on)
        if (!on) {
            perfJob?.cancel()
            perfJob = null
            return
        }
        if (perfJob?.isActive == true) return
        perfJob = stateScope.launch {
            var ticks = 0
            while (isActive) {
                if (++ticks % PERF_STATS_EVERY == 0) {
                    PerfTrace.takeStats()?.let { stats -> PerfTrace.event("client.stats", *stats.toList().toTypedArray()) }
                }
                shipPerf()
                delay(PERF_SHIP_MS)
            }
        }
    }

    private suspend fun shipPerf() {
        while (true) {
            val events = PerfTrace.since(perfCursor, max = 300)
            if (events.isEmpty()) return
            val meta = mapOf(
                "t" to PerfTrace.elapsedMs(),
                "launch" to PerfTrace.launchId,
                "surface" to deps.clientInfo?.surface,
                "version" to deps.clientInfo?.version,
                "host" to baseUrl,
            )
            if (!trySendFrame(perfClientLogs(events, meta))) return
            perfCursor = events.last().seq
        }
    }

    private fun onFrameEffects(frame: ServerFrame) {
        when (frame) {
            is ServerFrame.Snapshot -> {
                setPerfShipping(frame.perf)
                _onboarded.value = frame.onboarded
                noChangesRoute = false
                lastSentViewing = null
                sendViewingIfChanged()
                brokerAccepts = frame.accepts.toSet()
                _brokerSnapshots.value += 1
                // The broker keeps live pins per socket: a new socket is told again (if it takes them at all).
                if (livePinned.isNotEmpty()) sendLivePins()
                refreshAgentModels()
                refreshApplets()
                refreshNotificationPrefs()
                if (accountsWanted) refreshAccounts()
                if (!frame.partialLogs.isNullOrEmpty() || !frame.partialExtras.isNullOrEmpty()) prefetchRecentLogs()
                // Anything may have been archived or resumed while we were away (card #54: this
                // replaced the shell's refetch on every change to the live list).
                refreshArchived("snapshot")
                if (frame.archivedLazy) refreshArchivedWorkspaces()
                fileSystem.onReconnect()
                flushOutbox()
                refreshPreviewRoutes()
                _resynced.tryEmit(Unit)
            }
            is ServerFrame.FsDir, is ServerFrame.FsGone, is ServerFrame.FsErr -> fileSystem.onFrame(frame)
            ServerFrame.AgentModelsChanged -> refreshAgentModels()
            is ServerFrame.SessionRemoved -> {
                walkthroughs.remove(frame.id)
                refreshArchived("session_removed")
            }
            // A resumed session leaves the archive.
            is ServerFrame.SessionAdded -> if (_archivedSessions.value.any { it.id == frame.session.id }) refreshArchived("resumed")
            is ServerFrame.NotificationPrefsChanged -> _notificationPrefs.value = frame.prefs
            is ServerFrame.MessageAppend -> {
                frame.entry.message_id?.let { cardAnswers.value[it]?.complete("") }
                if (frame.entry.direction == "outbound" && frame.entry.op == "reply") {
                    _agentReplies.tryEmit(AgentReplyEvent(frame.session, frame.entry, frame.alert))
                }
            }
            is ServerFrame.AgentState -> {
                _pendingSend.update { it - frame.session }
            }
            // Legacy per-session watcher pulse from an older broker. The "changed on disk" banner
            // now comes from fs_sub folder subscriptions (FileSystemService), so it is ignored.
            is ServerFrame.FsChanged -> Unit
            is ServerFrame.WalkthroughUpdated -> applyWalkthroughFrame(frame.sessionId, frame)
            is ServerFrame.ReviewCommentFrame -> applyWalkthroughFrame(frame.sessionId, frame)
            is ServerFrame.BrowserCommentFrame -> rememberBrowserComments(listOf(frame.comment))
            is ServerFrame.LspRpcIn -> _lspRpc.tryEmit(frame)
            is ServerFrame.UsageUpdated -> holdUsage(frame.usage)
            ServerFrame.AccountsChanged -> if (accountsWanted) refreshAccounts()
            ServerFrame.AgentsChanged -> _agentsChanged.tryEmit(Unit)
            is ServerFrame.ProxyCreated, is ServerFrame.ProxyUpdated, is ServerFrame.ProxyRemoved -> refreshPreviewRoutes()
            ServerFrame.AppletsChanged -> refreshApplets()
            is ServerFrame.NotificationsCleared -> _notificationsCleared.tryEmit(frame.keys)
            is ServerFrame.AppletNotice -> _appletNotices.tryEmit(frame)
            // #183: the Agent side's Channels repository collects these from client.frames itself.
            is ServerFrame.ChannelsMessage, is ServerFrame.ChannelsDraft -> Unit
            is ServerFrame.AccountLoginState -> _accountLogins.tryEmit(frame.toDto())
            is ServerFrame.AccountsSettings -> {
                _accountsAutoSwitch.value = frame.autoSwitch
                _accountsAutoResume.value = frame.autoResume
                _accountsCompactBeforeWait.value = frame.compactBeforeWait
            }
            is ServerFrame.HostRequirementsChanged -> _hostRequirements.value = frame.requirements
            is ServerFrame.KeepAwakeChanged -> _keepAwake.value = frame.keepAwake
            is ServerFrame.TelemetryChanged -> _telemetry.value = TelemetryState(frame.enabled, frame.source, frame.noticeShown)
            // An older broker didn't know a frame this app sent: said once in the log (the reducer shows the user nothing).
            is ServerFrame.Error -> if (frame.clientMessageId != null) {
                cardAnswers.value[frame.clientMessageId]?.complete(frame.reason.ifBlank { "refused" })
            } else if (frame.reason == UNKNOWN_FRAME_TYPE && !unknownFrameLogged) {
                unknownFrameLogged = true
                println("[HostStore] the broker answered \"$UNKNOWN_FRAME_TYPE\": it is older than this app; carrying on without it")
            }
            else -> {}
        }
    }

    /**
     * Start installing git ON THIS HOST (`POST /system/install-git`): Apple's installer on a Mac,
     * winget on Windows. Null on a transport failure; a manual host answers `error="manual"`.
     * The banner clears itself when the broker's re-check finds git and pushes the frame.
     */
    suspend fun installGit(): InstallGitResult? = runApi("installGit") { api.installGit() }

    /** `GET /settings/keep-awake`; updates [keepAwake]. Null on failure. */
    suspend fun getKeepAwake(): KeepAwakeState? =
        runApi("getKeepAwake") { api.getKeepAwake() }?.also { _keepAwake.value = it }

    /**
     * `PUT /settings/keep-awake` (only the fields given change); updates [keepAwake]. Only works
     * from the host computer itself — elsewhere the broker refuses it and this returns null.
     */
    suspend fun setKeepAwake(enabled: Boolean? = null, onBattery: Boolean? = null): KeepAwakeState? =
        runApi("setKeepAwake") { api.setKeepAwake(enabled, onBattery) }?.also { _keepAwake.value = it }

    /** `GET /settings/telemetry`; updates [telemetry]. Null on failure or an older broker. */
    suspend fun getTelemetry(): TelemetryState? =
        runApi("getTelemetry") { api.getTelemetry() }?.also { _telemetry.value = it }

    /** `PUT /settings/telemetry`; updates [telemetry]. Null on failure. */
    suspend fun setTelemetry(enabled: Boolean): TelemetryState? =
        runApi("setTelemetry") { api.setTelemetry(enabled) }?.also { _telemetry.value = it }

    /** `GET /settings/search-engine` (#196): the Browser bar's search engine. Null on failure or an older broker. */
    suspend fun getSearchEngine(): dev.supermux.net.SearchEngineSetting? =
        runApi("getSearchEngine") { api.searchEngineSetting() }

    /** `PUT /settings/search-engine` (#196). Null on failure; [dev.supermux.net.SearchEngineSetting.refused] on a 400. */
    suspend fun setSearchEngine(engine: String): dev.supermux.net.SearchEngineSetting? =
        runApi("setSearchEngine") { api.setSearchEngineSetting(engine) }

    /** `GET /settings/telemetry/recent`. Null on failure. */
    suspend fun getTelemetryRecent(): TelemetryRecent? =
        runApi("getTelemetryRecent") { api.getTelemetryRecent() }

        // ── Viewing presence ───────────────────────────────────────────────────────────

    /**
     * Report the foreground chat (`null` = the session list) + whether the app is visible.
     * Single-chat path, still used by the multi-host fleet wrapper. Deduped; starts the
     * keep-alive heartbeat.
     */
    fun updateViewing(session: String?, visible: Boolean) {
        noteOpenings(if (visible && session != null) listOf(session) else emptyList())
        viewingSessionIds = if (visible && session != null) listOf(session) else emptyList()
        viewingOnList = visible && session == null
        viewingVisible = visible
        _chatsOnScreen.value = viewingSessionIds.toSet()
        // Optimistic clear (web useUnread.markRead / Android parity). Server confirms via
        // session_read after the viewing frame advances the read pointer.
        if (visible && session != null) markRead(session)
        sendViewingIfChanged()
        ensureViewingHeartbeat()
    }

    /**
     * Report every chat session currently on screen (one per active group). Spec §11.
     * A workspace can show two chats at once, so this is the shell's normal path.
     * Background tabs are not in [sessionIds]. Empty + [visible]=true means the list;
     * empty + [visible]=false means the window is backgrounded.
     */
    fun updateViewingSessions(sessionIds: List<String>, visible: Boolean) {
        noteOpenings(if (visible) sessionIds.distinct() else emptyList())
        viewingSessionIds = if (visible) sessionIds.distinct() else emptyList()
        viewingOnList = visible && viewingSessionIds.isEmpty()
        viewingVisible = visible
        _chatsOnScreen.value = viewingSessionIds.toSet()
        if (visible) {
            for (id in viewingSessionIds) markRead(id)
        }
        sendViewingIfChanged()
        ensureViewingHeartbeat()
    }

    /** Card #121: each chat on screen → its read mark from just before it came on screen. */
    private val _openedAt = MutableStateFlow<Map<String, String>>(emptyMap())

    /**
     * Card #121: the read mark a chat opens with: for a chat on screen, its mark from just before it came on
     * screen (viewing moves the mark to now at once); for any other chat, its mark now, which is what it will
     * open with. The chat opens at its first message newer than this.
     */
    val readMarksAtOpen: StateFlow<Map<String, String>> =
        combine(_state.map { it.lastRead }, _openedAt) { read, opened -> read + opened }
            .stateIn(projectionScope, SharingStarted.Eagerly, emptyMap())

    /** Record the read mark of each chat in [onScreen] that was not on screen before; forget the rest. */
    private fun noteOpenings(onScreen: List<String>) {
        val before = viewingSessionIds.toSet()
        val read = _state.value.lastRead
        _openedAt.update { held ->
            onScreen.mapNotNull { id ->
                (if (id in before) held[id] else read[id])?.let { id to it }
            }.toMap()
        }
    }

    /** Optimistically advance this session's read pointer to now so the list un-bolds immediately. */
    fun markRead(sessionId: String) {
        val now = deps.nowIso()
        _state.update { cur ->
            val next = dev.supermux.session.advanceLastRead(cur.lastRead[sessionId], now)
            if (cur.lastRead[sessionId] == next) cur else cur.copy(lastRead = cur.lastRead + (sessionId to next))
        }
    }

    /** Mark [sessionIds] read without opening them (list batch "Mark as read"): optimistic local
     *  clear, then the broker persists it and broadcasts `session_read` to the other clients. */
    fun markReadOnServer(sessionIds: List<String>) {
        if (sessionIds.isEmpty()) return
        for (id in sessionIds) markRead(id)
        stateScope.launch {
            for (id in sessionIds) runApi("markSessionRead") { api.markSessionRead(id) }
        }
    }

    private fun currentViewingFrames(): List<ClientFrame.Viewing> = when {
        viewingOnList -> listOf(ClientFrame.Viewing(null, true))
        !viewingVisible -> listOf(ClientFrame.Viewing(null, false))
        else -> viewingFramesFor(viewingSessionIds)
    }

    private fun sendViewingIfChanged() {
        val next = currentViewingFrames()
        if (lastSentViewing == next) return
        lastSentViewing = next
        stateScope.launch {
            // No diffing: each frame carries the COMPLETE current state, because
            // `Viewing(s, true)` replaces the broker's set and the multi-chat form
            // sets it atomically. Sending the whole truth every time is also what
            // makes the 60s heartbeat and the reconnect re-assert correct by
            // construction. Spec §11.
            for (frame in next) {
                runApi("viewing send") { sendFrame(frame) }
            }
        }
    }

    /**
     * Card #62: ask for [sessionIds]' live text without claiming they are on screen. The assistant overlay floats an
     * Agent's reply over other apps as it is written; unlike [updateViewing] this is presence for nothing, so nothing
     * is read and pushes still go out. Replaces the last set, and is sent again on every reconnect. Only an app that
     * asked for live replies (Settings) gets any; an older broker ignores it.
     */
    fun pinLive(sessionIds: Collection<String>) {
        val next = sessionIds.distinct()
        if (next == livePinned) return
        livePinned = next
        sendLivePins()
    }

    private fun sendLivePins() {
        // An older broker answers `live` with "unknown frame type": it gets none, and the overlay shows stored replies.
        if (LIVE_FRAME !in brokerAccepts) return
        val frame = ClientFrame.Live(livePinned)
        stateScope.launch { runApi("live pins") { sendFrame(frame) } }
    }

    /**
     * Re-send the last viewing frame(s) verbatim, without changing any state.
     *
     * The broker forgets a device's viewing entry 5 minutes after it last heard about it
     * (`src/core/push/viewing-tracker.ts:22`), so a client that sits in one chat has to keep
     * saying so. [ensureViewingHeartbeat] does that from this store's own timer; this is the
     * same assertion exposed to a HOST that wants to drive the cadence itself — the browser,
     * whose tab can be throttled or restored from bfcache with a coroutine timer that never
     * fired. Nothing is sent before a first [updateViewing]/[updateViewingSessions]: there is
     * no presence to keep alive yet. No dedupe, deliberately — re-asserting the frame the
     * broker already has IS the point.
     */
    fun reassertViewing() {
        val frames = lastSentViewing ?: return
        stateScope.launch {
            for (frame in frames) {
                runApi("viewing re-assert") { sendFrame(frame) }
            }
        }
    }

    /** Re-assert the viewing frame every 60s so the broker's 5-min TTL never lapses while the user
     *  reads a long, quiet turn. Only refreshes while visible; [close] cancels it via [stateScope]. */
    private fun ensureViewingHeartbeat() {
        if (viewingHeartbeat?.isActive == true) return
        viewingHeartbeat = stateScope.launch {
            while (isActive) {
                delay(60_000)
                if (viewingVisible) {
                    for (frame in currentViewingFrames()) {
                        if (frame.session == null && !frame.visible) continue
                        runApi("viewing heartbeat") { sendFrame(frame) }
                    }
                }
            }
        }
    }

    // ── Send path ──────────────────────────────────────────────────────────────────

    /** ISO-8601 (UTC) timestamp so an optimistic entry sorts LAST under the broker's lexicographic
     *  `ts` ordering (the broker emits ISO-8601 too). */
    private fun nowIso(): String = deps.nowIso()

    /** Append an optimistic outbound bubble so the user's message shows instantly, before the
     *  broker echoes it back as an inbound message (iOS BrokerSession.send parity). Replaced in the
     *  MessageAppend reducer by the broker's copy of the message sent as [clientMessageId] (card #75).
     *  Only echoes when there is text (attachments-only stay quiet). */
    fun appendLocalEcho(sessionId: String, text: String, clientMessageId: String? = null, fromCard: FromCardDto? = null) {
        if (text.isEmpty()) return
        val optimistic = LogEntry(
            id = clientMessageId?.let(::localEchoId) ?: "local-${(_state.value.messages[sessionId]?.size ?: 0)}-${text.hashCode()}",
            ts = nowIso(),
            direction = "inbound",
            text = text,
            fromCard = fromCard,
        )
        _state.update {
            it.copy(messages = it.messages + (sessionId to ((it.messages[sessionId] ?: emptyList()) + optimistic)))
        }
    }

    /** Optimistic "Sending…" marker until the next agent_state clears it. */
    fun markPendingSend(sessionId: String) {
        _pendingSend.update { it + sessionId }
    }

    /** Send a chat message, or keep it in [outbox] when the socket is down so it is not lost. */
    private suspend fun deliverOrQueue(frame: ClientFrame.Send) {
        if (!trySendFrame(frame)) outbox.update { it + frame }
    }

    /**
     * After a (re)connect snapshot: the snapshot carries every session's real agent state, so a
     * "Sending…" marker with nothing still queued is stale (its agent_state went out while we were
     * gone) and is dropped — otherwise the chat stays on "Sending…" with Send disabled for good.
     * Queued messages then go out in order; the snapshot replaced the log, so their local echo is
     * put back until the broker's own copy arrives.
     */
    private fun flushOutbox() {
        val queued = outbox.getAndUpdate { emptyList() }
        val queuedSessions = queued.map { it.session }.toSet()
        _pendingSend.update { it intersect queuedSessions }
        if (queued.isEmpty()) return
        queued.forEach { appendLocalEcho(it.session, it.args.text.trim(), it.clientMessageId) }
        stateScope.launch { queued.forEach { deliverOrQueue(it) } }
    }

    /** Send a reply over the WS (ClientFrame.Send op="reply"); optionally with attachment ids.
     *  While the socket is down the message waits in [outbox] (still "Sending…") and goes out
     *  after the reconnect snapshot. */
    fun sendMessage(sessionId: String, text: String, attachments: List<String> = emptyList()) {
        if (text.isBlank() && attachments.isEmpty()) return
        // Card #75: one id for this message wherever it goes: the frame, a retry after a reconnect,
        // the broker's log and dedupe, and the local copy the broker's copy replaces.
        val clientMessageId = newClientMessageId()
        appendLocalEcho(sessionId, text.trim(), clientMessageId)
        markPendingSend(sessionId)
        val frame = ClientFrame.Send(sessionId, args = SendArgs(text, attachments.ifEmpty { null }), clientMessageId = clientMessageId)
        stateScope.launch { deliverOrQueue(frame) }
    }

    /** #104: card sends waiting for the broker's answer, by their client message id: "" taken, else its reason. */
    private val cardAnswers = MutableStateFlow<Map<String, CompletableDeferred<String>>>(emptyMap())

    /**
     * #104: a click in [card] sends [text] as the user's message: a `send` frame with `from_card`, no attachments. It
     * returns null once the broker has taken it (its copy of the message arrived), or why not: the broker refused it (an
     * unknown card, a second send within a second), the app isn't connected (a click's send is never kept for later),
     * or no answer came in [CARD_SEND_TIMEOUT_MS]. A refused send's own bubble goes.
     */
    suspend fun sendFromCard(sessionId: String, card: FromCardDto, text: String): String? {
        if (text.isEmpty()) return "the text is empty"
        val clientMessageId = newClientMessageId()
        val answer = CompletableDeferred<String>()
        cardAnswers.update { it + (clientMessageId to answer) }
        try {
            appendLocalEcho(sessionId, text, clientMessageId, fromCard = card)
            markPendingSend(sessionId)
            val frame = ClientFrame.Send(sessionId, args = SendArgs(text, fromCard = CardRef(card.id)), clientMessageId = clientMessageId)
            if (!trySendFrame(frame)) {
                dropCardEcho(sessionId, clientMessageId)
                return "not connected"
            }
            val said = withTimeoutOrNull(CARD_SEND_TIMEOUT_MS) { answer.await() } ?: return "no answer from the host"
            if (said.isEmpty()) return null
            dropCardEcho(sessionId, clientMessageId)
            return said
        } finally {
            cardAnswers.update { it - clientMessageId }
        }
    }

    private fun dropCardEcho(sessionId: String, clientMessageId: String) {
        _pendingSend.update { it - sessionId }
        val echo = localEchoId(clientMessageId)
        _state.update { st ->
            val log = st.messages[sessionId] ?: return@update st
            st.copy(messages = st.messages + (sessionId to log.filterNot { it.id == echo }))
        }
    }


    /** Android name for [sendMessage] with attachments. */
    fun sendWith(sessionId: String, text: String, attachments: List<String>) =
        sendMessage(sessionId, text, attachments)

    data class PendingFirstMessage(val text: String, val attachments: List<String> = emptyList())

    private var pendingFirst: Pair<String, PendingFirstMessage>? = null

    fun setPendingFirst(sessionId: String, message: PendingFirstMessage) {
        pendingFirst = sessionId to message
    }

    fun consumePendingFirst(sessionId: String): PendingFirstMessage? {
        val entry = pendingFirst ?: return null
        if (entry.first != sessionId) return null
        pendingFirst = null
        return entry.second
    }

    /**
     * Fire-and-forget POST /sessions. Distinct from [createSessionWithFirstMessage] (validate path,
     * upload staged files, resolve spawn id). Android's launcher-picker `spawn` is this simpler
     * path, not a rename of createSessionWithFirstMessage.
     */
    fun spawn(workdir: String, name: String?, agent: String, model: String? = null, permissionMode: String? = null) {
        stateScope.launch {
            runApi("spawn") {
                apiStart.spawn(
                    SpawnRequest(
                        workdir = workdir.trim(),
                        name = name?.trim()?.ifBlank { null },
                        agent = agent,
                        model = model?.ifBlank { null },
                        permissionMode = permissionMode?.ifBlank { null },
                    ),
                )
            }
        }
    }

    fun setActiveView(workspaceId: String, viewId: String) {
        _state.update { st ->
            st.copy(
                workspaces = st.workspaces.map { w ->
                    if (w.id == workspaceId) w.copy(activeViewId = viewId) else w
                },
            )
        }
        stateScope.launch {
            runApi("setActiveView") { api.patchWorkspace(workspaceId, activeViewPatchBody(viewId)) }
        }
    }

    private var archivedJob: Job? = null
    private var archivedWorkspacesJob: Job? = null

    /** GET /archived-workspaces?slim=1 after a `lazyArchived` snapshot (card #54). */
    private fun refreshArchivedWorkspaces() {
        archivedWorkspacesJob?.cancel()
        archivedWorkspacesJob = stateScope.launch {
            val rows = runApi("archivedWorkspaces") { api.listArchivedWorkspaces(slim = true) }
            // A failed fetch must not hide empty projects for good: stop waiting either way.
            _state.update { it.copy(archivedWorkspaces = rows ?: it.archivedWorkspaces, archivedPending = false) }
            PerfTrace.event("archived.workspaces.loaded", "rows" to (rows?.size ?: -1), "host" to baseUrl)
        }
    }

    /** GET /archived-sessions; a newer refresh supersedes one still in flight. */
    fun refreshArchived(reason: String = "asked") {
        PerfTrace.event("archived.refresh", "reason" to reason, "host" to baseUrl)
        archivedJob?.cancel()
        archivedJob = stateScope.launch {
            _archivedSessions.value = runApi("archived") { api.archived() } ?: emptyList()
        }
    }

    fun agentSendCode(kind: String, code: String) {
        stateScope.launch { runApi("agentSendCode") { api.sendAgentLoginCode(kind, code) } }
    }

    fun agentCancelLogin(kind: String) {
        stateScope.launch { runApi("agentCancelLogin") { api.cancelAgentLogin(kind) } }
    }

    fun agentSaveSecret(kind: String, value: String) {
        stateScope.launch { saveAgentSecret(kind, value) }
    }

    fun openCodeSetKey(providerId: String, key: String) {
        stateScope.launch { runApi("openCodeSetKey") { api.setOpenCodeKey(providerId, key) } }
    }

    fun openCodeFinishOAuth(providerId: String, method: Int, code: String) {
        stateScope.launch { runApi("openCodeFinishOAuth") { api.finishOpenCodeOAuth(providerId, method, code) } }
    }

    /** Re-bind read-aloud using GET /settings/config + POST /speak. No-op without [bindTts]. */
    fun bindMessageTts() = attachMessageTts()

    private fun attachMessageTts() {
        bindTts?.invoke(
            { runCatching { api.getConfig().voiceTtsEngine }.getOrNull()?.ifBlank { null } ?: "platform" },
            { text, onChunk -> apiSpeak.speakStream(text = text, engine = "codex", onChunk = onChunk) },
            { text -> api.startSpeakAudio(text = text, engine = "codex") },
        )
    }

    fun saveDraft(sessionId: String, text: String) {
        stateScope.launch { deps.settings.putString(SettingsKeys.draft(sessionId), text.ifBlank { null }) }
    }

    fun draft(sessionId: String): Flow<String?> = deps.settings.string(SettingsKeys.draft(sessionId))

    // The launcher's prefs/draft used to live here as well as on [FleetStore], over the SAME two
    // settings keys. Cluster F1 gave them ONE owner — `dev.supermux.ui.prefs.UiPrefs` — so the
    // shared launcher reads and writes them without asking which store it was handed.

    // ── Session controls (HTTP via BrokerApi) ───────────────────────────────────────

    /** Soft-stop the running agent (POST /sessions/<id>/interrupt). */
    fun interrupt(id: String) {
        stateScope.launch { runApi("interrupt") { api.interrupt(id) } }
    }

    fun rename(id: String, name: String) {
        stateScope.launch { runApi("rename") { api.rename(id, name) } }
    }

    fun setMute(id: String, muted: Boolean) {
        stateScope.launch { runApi("setMute") { api.setMute(id, muted) } }
    }

    /** [onDone] fires even when the DELETE fails — mirrors Android AppViewModel.kill, which
     *  invokes the callback unconditionally after the guarded call. (On a REAL scope cancellation
     *  the coroutine dies before onDone — acceptable: the whole app state is being torn down.) */
    fun kill(id: String, onDone: () -> Unit = {}) {
        stateScope.launch {
            runApi("kill") { api.kill(id) }
            onDone()
        }
    }

    /** Stop council: the broker ends the council and stops its members (a `council_update` follows). */
    fun endCouncil(id: String) {
        stateScope.launch { runApi("endCouncil") { api.endCouncil(id) } }
    }

    // ── Git ops + proxies (M4c; mirrors AppViewModel.gitFetch/gitPush/gitPull/gitPublish:566-569
    //    + proxies:871) ───────────────────────────────────────────────────────────────────────
    // Android exposes these as fire-and-forget calls taking an `onResult` callback
    // (`runCatching { api.gitOp(id) }.getOrNull()`); desktop instead exposes plain suspend funs
    // returning the same getOrNull-degraded result through [runApi] — the caller (the header's
    // GitBadgeMenu, M4c Task 2) awaits it directly from a coroutine rather than passing a lambda.
    // All four are bare `POST /sessions/<id>/git/<op>` with no body, decoding to [GitOpResult]
    // (BrokerApi.gitOp) — Android's naming (GitOpResult vs a push/pull-specific type) doesn't
    // apply here; the real BrokerApi has ONE flat result shape for all four ops.

    /** POST /sessions/<id>/git/fetch. Null on any failure. */
    /** #72: the chat's branch's pull / merge request (the footer's #12 ✓ / ✗). */
    suspend fun gitPr(id: String): dev.supermux.net.PrRead? = runApi("gitPr") { api.gitPr("sessions", id) }

    suspend fun gitFetch(id: String): GitOpResult? =
        runApi("gitFetch") { api.gitFetch(id) }

    /** POST /sessions/<id>/git/pull. Null on any failure. */
    suspend fun gitPull(id: String): GitOpResult? =
        runApi("gitPull") { api.gitPull(id) }

    /** POST /sessions/<id>/git/push. Null on any failure. */
    suspend fun gitPush(id: String): GitOpResult? =
        runApi("gitPush") { api.gitPush(id) }

    /** POST /sessions/<id>/git/publish. Null on any failure. */
    suspend fun gitPublish(id: String): GitOpResult? =
        runApi("gitPublish") { api.gitPublish(id) }

    /** GET /proxies — all exposed proxies (session-links menu filters by session). Empty on
     *  any failure. */
    suspend fun proxies(): List<ProxyDto> =
        runApi("proxies") { api.proxies() } ?: emptyList()

    // ── A Browser tab's routes (#155) ───────────────────────────────────────────────────────────
    // Every tab used to ask for both, one after the other, before its first page: two broker round trips (~90 ms each
    // over the relay). Now they are asked at the same time, once, and kept until a preview changes or the socket
    // reconnects, when they are asked again behind the kept answer.

    @Volatile private var previewRoutesKept: PreviewRoutes? = null
    @Volatile private var previewRoutesLoad: Deferred<PreviewRoutes>? = null
    @Volatile private var previewRoutesGeneration = 0

    /** The host's by-port template and previews: the kept answer at once, else both asked at the same time. */
    suspend fun previewRoutes(): PreviewRoutes = previewRoutesKept ?: loadPreviewRoutes().await()

    /** A preview changed, or the socket reconnected: ask again, if a Browser tab has asked before, keeping the old answer meanwhile. */
    private fun refreshPreviewRoutes() {
        previewRoutesGeneration++
        if (previewRoutesKept != null || previewRoutesLoad?.isActive == true) loadPreviewRoutes(force = true)
    }

    private fun loadPreviewRoutes(force: Boolean = false): Deferred<PreviewRoutes> {
        previewRoutesLoad?.takeIf { it.isActive && !force }?.let { return it }
        val generation = previewRoutesGeneration
        return stateScope.async {
            val routes = coroutineScope {
                val byPort = async { runApi("byPortTemplate") { api.byPortTemplate() } }
                val proxies = async { runApi("proxies") { api.proxies() } }
                PreviewRoutes(byPort.await(), proxies.await())
            }
            // Kept only when both answered, and nothing changed while they were asked; a failed ask is asked again next time.
            if (routes.proxies != null && generation == previewRoutesGeneration) previewRoutesKept = routes
            routes
        }.also { previewRoutesLoad = it }
    }

    // ── Proxies management (desktop-parity Task 5) ─────────────────────────────────────────────
    // Session-links menu only *reads* proxies; the Settings Proxies section creates/toggles/removes.
    // [proxiesForSettings] returns null on failure so the UI can distinguish Error from Empty
    // (same contract as [devices]).

    /**
     * GET /proxies for the Settings Proxies section.
     * `null` = transport/decode failure; empty list = none configured.
     */
    suspend fun proxiesForSettings(): List<ProxyDto>? =
        runApi("proxiesForSettings") { api.proxies() }

    /** POST /proxies {sessionName, port, domain?} — null on failure. */
    suspend fun createProxy(sessionName: String, port: Int, domain: String? = null): CreateProxyResponse? =
        runApi("createProxy") { api.createProxy(sessionName, port, domain) }?.also { refreshPreviewRoutes() }

    /** PATCH /proxies/<domain> {isPublic}. False on failure. */
    suspend fun setProxyPublic(domain: String, isPublic: Boolean): Boolean =
        (runApi("setProxyPublic") { api.setProxyPublic(domain, isPublic); true } ?: false).also { if (it) refreshPreviewRoutes() }

    /** DELETE /proxies/<domain>. False on failure. */
    suspend fun removeProxy(domain: String): Boolean =
        (runApi("removeProxy") { api.removeProxy(domain); true } ?: false).also { if (it) refreshPreviewRoutes() }

    // ── Persistent project catalog ─────────────────────────────────────────────────────────────
    // Each mutation upserts the returned project at once; the broker's `projects_changed`
    // broadcast (which also carries membership) then replaces the whole catalog.

    /** GET /project-catalog — null on failure. Also refreshes [projects]. */
    suspend fun listProjectCatalog(): List<ProjectDto>? =
        runApi("listProjectCatalog") { api.listProjectCatalog() }?.also { list ->
            _state.update { it.copy(projects = list, projectCatalogKnown = true) }
        }

    /** POST /project-catalog — null on failure. */
    suspend fun createProject(name: String): ProjectDto? =
        runApi("createProject") { api.createProject(name) }?.also(::upsertProject)

    /** PATCH /project-catalog/{id} {name} — null on failure. */
    suspend fun renameProject(id: String, name: String): ProjectDto? =
        runApi("renameProject") { api.renameProject(id, name) }?.also(::upsertProject)

    /** PATCH /project-catalog/reorder — optimistic sortOrder; false on failure, and the optimistic
     *  write is rolled back to the pre-call list so a failed PATCH never leaves a sortOrder the
     *  broker never agreed to. */
    suspend fun reorderProjects(orderedIds: List<String>): Boolean {
        val order = orderedIds.withIndex().associate { (i, id) -> id to i }
        if (order.isEmpty()) return true
        val previous = _state.value.projects
        _state.update { cur ->
            cur.copy(projects = cur.projects.map { p -> order[p.id]?.let { p.copy(sortOrder = it) } ?: p })
        }
        val ok = runApi("reorderProjects") { api.reorderProjects(orderedIds); true } ?: false
        if (!ok) _state.update { cur -> cur.copy(projects = previous) }
        return ok
    }

    /**
     * POST /project-catalog/{id}/locations. A 409 comes back as [ProjectLocationResult.Conflict]
     * naming the project that already owns the path, so the UI can offer to move it instead.
     */
    suspend fun addProjectLocation(id: String, path: String): ProjectLocationResult {
        var conflict: String? = null
        val project = runApi("addProjectLocation") {
            try {
                api.addProjectLocation(id, path)
            } catch (c: ProjectLocationConflict) {
                conflict = c.projectId
                null
            }
        }
        conflict?.let { return ProjectLocationResult.Conflict(it) }
        return project?.let { upsertProject(it); ProjectLocationResult.Added(it) } ?: ProjectLocationResult.Failed
    }

    /**
     * PATCH /project-catalog/locations/{locationId} {projectId} — the target project, null on
     * failure. Only the TARGET project is upserted here; the source project (the one the
     * location moved OUT of) is not touched by this response at all — it refreshes when the
     * broker's `projects_changed` broadcast (which carries the updated membership for both sides
     * of the move) arrives.
     */
    suspend fun moveProjectLocation(locationId: String, projectId: String): ProjectDto? =
        runApi("moveProjectLocation") { api.moveProjectLocation(locationId, projectId) }?.also(::upsertProject)

    /** PUT /project-catalog/{id}/image — null on failure (415 bad type, 413 over 5 MB, 404). */
    suspend fun setProjectImage(id: String, bytes: ByteArray, mime: String): ProjectDto? =
        runApi("setProjectImage") { api.setProjectImage(id, bytes, mime) }?.also(::upsertProject)

    /** DELETE /project-catalog/{id}/image — null on failure. */
    suspend fun clearProjectImage(id: String): ProjectDto? =
        runApi("clearProjectImage") { api.clearProjectImage(id) }?.also(::upsertProject)

    /** The cache-busted image URL for [project], or null when it has none. Authenticated. */
    fun projectImageUrl(project: ProjectDto): String? =
        project.imageId?.let { api.projectImageUrl(project.id, it) }

    /** The project's image bytes over the authenticated client, or null (no image / any failure). */
    suspend fun projectImageBytes(project: ProjectDto): ByteArray? {
        val imageId = project.imageId ?: return null
        return runApi("projectImageBytes") { api.projectImageBytes(project.id, imageId) ?: error("no image") }
    }

    /**
     * INSERT-only: a returned project is added when its id is not yet in [HostState.projects] (so
     * e.g. [createProject] shows up immediately), but an id already present is left alone.
     *
     * A mutation's HTTP response and the broker's `projects_changed` broadcast race independently,
     * and the response can land AFTER a newer broadcast already updated (or removed) the same
     * project — overwriting it here would resurrect the response's now-stale fields over data the
     * broadcast just made current. The broadcast is authoritative for every UPDATE; this only ever
     * seeds an id the broadcast hasn't announced yet.
     */
    private fun upsertProject(p: ProjectDto) {
        _state.update { cur ->
            if (cur.projects.any { it.id == p.id }) cur else cur.copy(projects = cur.projects + p)
        }
    }

    // ── Curator (desktop-parity Task 5) ─────────────────────────────────────────────────────────
    // Backs the Curator section. Mirrors AppViewModel curatorSettings/saveCurator/runCuratorNow.

    /** GET /settings/curator. Null on failure. */
    suspend fun curatorSettings(): CuratorSettingsResponse? =
        runApi("curatorSettings") { api.getCuratorSettings() }

    /** PUT /settings/curator. Null on failure. */
    suspend fun saveCurator(
        enabled: Boolean,
        hour: Int,
        minute: Int,
        agent: String = "claude",
        model: String? = null,
        reasoningLevel: String? = null,
    ): CuratorSettingsResponse? =
        runApi("saveCurator") {
            api.saveCuratorSettings(
                CuratorConfig(
                    enabled = enabled,
                    hour = hour,
                    minute = minute,
                    agent = agent,
                    model = model,
                    reasoningLevel = reasoningLevel,
                ),
            )
        }

    /** POST /settings/curator/run-now. False on failure. */
    suspend fun runCuratorNow(): Boolean =
        runApi("runCuratorNow") { api.runCuratorNow(); true } ?: false

    // ── Voice settings (desktop-parity Task 5) ─────────────────────────────────────────────────
    // STT / TTS / cleanup engines + glossary. MessageTts already reads voiceTtsEngine via
    // getConfig() (init above); Dictation posts multipart audio. Saving config here integrates —
    // do not reimplement speak/transcribe in the settings UI.

    /** GET /settings/config. Null on failure. */
    suspend fun appConfig(): AppConfigDto? =
        runApi("appConfig") { api.getConfig() }

    /** PUT /settings/config {"onboarded": v} (partial patch). False on failure, flow unchanged. */
    suspend fun setOnboarded(value: Boolean): Boolean =
        runApi("setOnboarded") {
            api.saveConfig(onboarded = value)
            _onboarded.value = value
            true
        } ?: false

    /** Persist STT engine (null = broker default). False on failure. */
    suspend fun saveVoiceStt(engine: String?): Boolean =
        runApi("saveVoiceStt") { api.saveConfig(voiceSttEngine = engine); true } ?: false

    /** Persist read-aloud engine (platform | codex). False on failure. */
    suspend fun saveVoiceTts(engine: String?): Boolean =
        runApi("saveVoiceTts") { api.saveConfig(voiceTtsEngine = engine); true } ?: false

    /** Persist the dictation languages (empty = auto-detect). False on failure. */
    suspend fun saveVoiceLanguages(languages: List<String>): Boolean =
        runApi("saveVoiceLanguages") { api.saveConfig(voiceLanguages = languages); true } ?: false

    /** Persist cleanup engine and/or model. False on failure. */
    suspend fun saveVoiceCleanup(engine: String?, model: String?): Boolean =
        runApi("saveVoiceCleanup") {
            api.saveConfig(voiceCleanupEngine = engine, voiceCleanupModel = model)
            true
        } ?: false

    /**
     * GET /config/voice-glossary.
     * `null` = transport/decode failure (UI Error + Retry); empty list = no terms yet.
     * Never collapse failure into empty — adding a term after a failed load would overwrite
     * the real glossary.
     */
    suspend fun fetchGlossary(): List<String>? =
        runApi("fetchGlossary") { api.fetchGlossary() }

    /**
     * PUT /config/voice-glossary. Returns the persisted list, or null on failure so the UI can
     * revert (Android VoiceGlossaryPage parity).
     */
    suspend fun updateGlossary(terms: List<String>): List<String>? =
        runApi("updateGlossary") { api.updateGlossary(terms) }

    // ── #72 "Merge into <base>": the broker's merge job; its progress lands on the finish_job frame ──

    /** #72: "Merge into <base>" — the merge job, never archiving the chat; [onKickoff] says whether
     *  the broker ACCEPTED it (progress and outcome arrive on the finish_job frame, [finishJobs]). */
    fun mergeIntoBase(id: String, onKickoff: (Boolean) -> Unit = {}) {
        stateScope.launch { onKickoff(runCatching { api.finish(id, "merge", keep = true) }.isSuccess) }
    }

    /** Preflight snapshot for the finish menu (branch sync / diff / conflict / dirty). Null on failure. */
    suspend fun finishReadiness(id: String): FinishReadiness? =
        runApi("finishReadiness") { api.finishReadiness(id) }


    // ── Scratch / agent terminals (Android AppViewModel:439-444 parity) ──────────────

    /** Factory for a scratch (shell) terminal client bound to one tmux terminal id. Called once
     *  per tab and remembered by the desktop terminal panel; the broker
     *  defaults [terminalId] to "main" when connecting a scratch kind. */
    fun connectTerminal(sessionId: String, terminalId: String): TerminalClient =
        TerminalClient(baseUrl, token, http, sessionId, terminalId = terminalId)

    /** Factory for the raw agent-PTY terminal (kind="agent") behind the Native tab; the scratch
     *  tabs use [connectTerminal]. */
    fun connectAgentTerminal(sessionId: String): TerminalClient =
        TerminalClient(baseUrl, token, http, sessionId, kind = "agent")

    /** Factory for a workspace-scoped scratch terminal (`/ws/term?workspace=`). Spec §7.3. */
    fun connectWorkspaceTerminal(workspaceId: String, terminalId: String): TerminalClient =
        TerminalClient(baseUrl, token, http, sessionId = "", terminalId = terminalId, workspaceId = workspaceId)

    /** GET /api/term/list — the session's persisted scratch terminals (source of truth = tmux),
     *  used to rebuild the tab strip on open. Never throws (except real cancellation): any
     *  failure logs and yields []. */
    suspend fun listTerminals(sessionId: String): List<TerminalSummary> =
        runApi("listTerminals") { api.listTerminals(sessionId) } ?: emptyList()

    /** POST /api/term/close — destroy one scratch terminal (its tmux session + viewers).
     *  Fire-and-forget; the tab is removed locally regardless of the outcome (best-effort, web
     *  parity: the tmux session may already be gone). */
    fun closeTerminal(sessionId: String, terminalId: String) {
        stateScope.launch { runApi("closeTerminal") { api.closeTerminal(sessionId, terminalId) } }
    }

    /** GET /api/term/list?workspace= — workspace-scoped scratch terminals. */
    suspend fun listWorkspaceTerminals(workspaceId: String): List<TerminalSummary> =
        runApi("listWorkspaceTerminals") { api.listWorkspaceTerminals(workspaceId) } ?: emptyList()

    /** POST /api/term/close for a workspace terminal. */
    fun closeWorkspaceTerminal(workspaceId: String, terminalId: String) {
        stateScope.launch {
            runApi("closeWorkspaceTerminal") { api.closeWorkspaceTerminal(workspaceId, terminalId) }
        }
    }

    // ── Displays (M5-2; mirrors AppViewModel.listDisplays/connectVnc/startDisplay/stopDisplay:
    //    446-470) ─────────────────────────────────────────────────────────────────────────────

    /** GET /displays. Also seeds [displays] (the StateFlow then stays live via
     *  display_added/display_removed frames). On failure, returns (and leaves) the CURRENT flow
     *  value rather than clobbering it with an empty list — a transient GET failure must not blank
     *  out streams the WS frames already told us are running. */
    suspend fun listDisplays(): List<DisplayStream> {
        val list = runApi("listDisplays") { api.listDisplays() } ?: return _state.value.displays
        _state.update { it.copy(displays = list) }
        return list
    }

    /** Factory for this session's VNC transport client; called once per connected stream and
     *  remembered by the Display panel (mirrors [connectAgentTerminal]). */
    fun connectVnc(streamId: String): VncClient = VncClient(baseUrl, token, http, streamId)
    fun connectScrcpy(streamId: String): ScrcpyClient = ScrcpyClient(baseUrl, token, http, streamId)

    /** POST /displays → the started stream (the display_added frame also folds it into [displays]
     *  for every connected client, including this one). Null on any failure. [provider] defaults
     *  to null so the broker picks the right transport for its own host OS (linux-xvfb /
     *  macos-screen) — desktop has no provider picker (see this plan's Goal, scoping decision 3). */
    suspend fun startDisplay(
        sessionName: String,
        provider: String? = null,
        device: String? = null,
        width: Int? = null,
        height: Int? = null,
    ): DisplayStream? =
        runApi("startDisplay") { api.startDisplay(sessionName, provider, device, width, height) }

    /** DELETE /displays/<id> — stop a running display stream (tears down the broker-host Xvfb/VNC
     *  process or macOS Screen Sharing session). Fire-and-forget; the display_removed frame updates
     *  [displays] for every connected client once the broker confirms the teardown. */
    suspend fun stopDisplay(id: String) {
        runApi("stopDisplay") { api.stopDisplay(id) }
    }

    // ── Editor filesystem (M3; mirrors AppViewModel.fsList/fsRead/fsWrite/fsSearch) ────────────────────────────────────────────────────────────────
    // The EditorPanel binds these to path-only lambdas capturing the session, exactly as Android's
    // ChatScreen binds the AppViewModel wrappers. All broker calls run through [runApi] EXCEPT
    // [fsRead] (see its note — it must preserve the FsException message for the editor's error UI).

    /**
     * GET /workspaces/<id>/fs/read → file text. Same Result shape as [fsRead] (preserves
     * FsException messages for the editor load-error UI).
     */
    suspend fun workspaceFsRead(workspaceId: String, path: String): Result<String> =
        try {
            // An absolute path is a file outside the workdir: the host routes, not the relative ones.
            Result.success(if (isAbsoluteEditorPath(path)) api.hostFsRead(path) else api.workspaceFsRead(workspaceId, path))
        } catch (c: CancellationException) {
            currentCoroutineContext().ensureActive()
            Result.failure(c)
        } catch (e: Throwable) {
            Result.failure(e)
        }

    /** PUT /workspaces/<id>/fs/write → true on success. */
    suspend fun workspaceFsWrite(workspaceId: String, path: String, content: String): Boolean =
        runApi("workspaceFsWrite") {
            if (isAbsoluteEditorPath(path)) { api.hostFsWrite(path, content); true } else api.workspaceFsWrite(workspaceId, path, content)
        } ?: false

    /** #72: puts whole files into the next commit, or takes them out → true on success. */
    /** #72: the Source Control pane's calls for [workspaceId] and the chat in it ([sessionId]). */
    // Source Control's network and agent calls (push, pull, gh, the agent-written PR text) on the 2-minute client.
    fun sourceControl(workspaceId: String, sessionId: String?): SourceControlApi = SourceControlApi(api, workspaceId, sessionId, finishJobs, net = apiDictate)

    suspend fun workspaceStage(workspaceId: String, repo: String, paths: List<String>, staged: Boolean): Boolean =
        runApi("workspaceStage") { api.workspaceStage(workspaceId, repo, paths, staged); true } ?: false

    /** The Changes list (`/changes`, lazy files); the old full-patch `fs/diff` only on a broker that has no `/changes`. */
    suspend fun workspaceFsDiff(workspaceId: String, base: String? = null): FsDiffResult? {
        if (!noChangesRoute) {
            var missing = false
            runApi("workspaceChanges") { api.workspaceChanges(workspaceId, base).also { missing = it == null } }
                ?.let { return it.toFsDiffResult() }
            if (!missing) return null
            noChangesRoute = true
        }
        return runApi("workspaceFsDiff") { api.workspaceFsDiff(workspaceId, base) }
    }

    suspend fun workspaceChangesBlob(workspaceId: String, repo: String, sha: String, force: Boolean): BlobText =
        runApi("workspaceChangesBlob") { api.workspaceChangesBlob(workspaceId, repo, sha, force) } ?: BlobText.Failed("Couldn't load the base text")

    /** GET /workspaces/<id>/fs/refs. Null on any failure. */
    suspend fun workspaceFsRefs(workspaceId: String): FsRefsResult? =
        runApi("workspaceFsRefs") { api.workspaceFsRefs(workspaceId) }

    /**
     * GET /sessions/<id>/fs/read → file text as a Result (mirrors AppViewModel.fsRead). Deliberately
     * NOT run through [runApi]: the FsException message (413 too large / 415 binary) must reach the
     * editor's load-error UI, and runApi log-and-nulls it. runApi's cancellation discipline is
     * preserved inline — a REAL scope cancel rethrows (structured concurrency), any other failure is
     * captured into Result.failure so the caller can surface `err.message`.
     */
    suspend fun fsRead(session: SessionInfo, path: String): Result<String> =
        try {
            Result.success(if (isAbsoluteEditorPath(path)) api.hostFsRead(path) else api.fsRead(session.id, path))
        } catch (c: CancellationException) {
            currentCoroutineContext().ensureActive() // real cancel → propagate
            Result.failure(c)
        } catch (e: Throwable) {
            Result.failure(e)
        }

    /** PUT /sessions/<id>/fs/write → true on success, false on any failure. */
    suspend fun fsWrite(session: SessionInfo, path: String, content: String): Boolean =
        runApi("fsWrite") {
            if (isAbsoluteEditorPath(path)) { api.hostFsWrite(path, content); true } else api.fsWrite(session.id, path, content)
        } ?: false

    /** GET /sessions/<id>/fs/search → filename matches. Empty on any failure. */
    suspend fun fsSearch(session: SessionInfo, q: String): List<FsSearchResult> =
        runApi("fsSearch") { api.fsSearch(session.id, q) } ?: emptyList()

    // ── Diff + inline code-review (M4g-2; mirrors AppViewModel.fsDiff/reviewAddComment/
    //    reviewResolve/reviewSubmit:805-819) ────────────────────────────────────────────
    // Pure HTTP, like fsList/fsRead/fsWrite/fsSearch above — no ServerFrame/reduce()/WS
    // involvement. All four take a [SessionInfo] (the DiffView call site in
    // SessionDetail.DesktopEditorPanel already has it in hand), degrading through [runApi]
    // exactly like the fs* wrappers.

    /** The Changes list (`/changes`, lazy files); the old full-patch `fs/diff` only on a broker that has no `/changes`. */
    suspend fun fsDiff(session: SessionInfo, base: String? = null): FsDiffResult? {
        if (!noChangesRoute) {
            var missing = false
            runApi("sessionChanges") { api.sessionChanges(session.id, base).also { missing = it == null } }
                ?.let { return it.toFsDiffResult() }
            if (!missing) return null
            noChangesRoute = true
        }
        return runApi("fsDiff") { api.fsDiff(session.id, base) }
    }

    /** A lazy file's base text by blob. Never throws: a transport failure is [BlobText.Failed]. */
    suspend fun changesBlob(session: SessionInfo, repo: String, sha: String, force: Boolean): BlobText =
        runApi("changesBlob") { api.sessionChangesBlob(session.id, repo, sha, force) } ?: BlobText.Failed("Couldn't load the base text")

    /** GET the current authored walkthrough. Null on a missing/failed endpoint. */
    suspend fun getWalkthrough(session: SessionInfo): Walkthrough? =
        runApi("getWalkthrough") { api.getWalkthrough(session.id) }

    /** GET /sessions/<id>/fs/refs → branches + recent commits per repo, for the diff-base picker's
     *  "Previous commit…" / "Another branch…" submenus. Null on any failure. */
    suspend fun fsRefs(session: SessionInfo): FsRefsResult? =
        runApi("fsRefs") { api.fsRefs(session.id) }

    /** POST /sessions/<id>/review/comments → the created comment. Null on any failure. */
    suspend fun reviewAddComment(session: SessionInfo, body: AddCommentBody): ReviewComment? =
        runApi("reviewAddComment") { api.reviewAddComment(session.id, body) }

    /** GET existing roots and replies so a reopened walkthrough is complete before live frames. */
    suspend fun reviewComments(session: SessionInfo): List<ReviewComment> =
        runApi("reviewComments") { api.reviewComments(session.id) } ?: emptyList()

    /** PATCH a comment to status="resolved" (iOS/Android reviewResolve parity). False on any failure. */
    suspend fun reviewResolve(session: SessionInfo, commentId: String): Boolean =
        runApi("reviewResolve") { api.reviewUpdateComment(session.id, commentId, UpdateCommentBody(status = "resolved")) }
            ?: false

    /** POST /sessions/<id>/review/submit → delivers open comments to the agent. Null on any
     *  failure. DANGER: this is the one remote-MUTATING op in this group — callers must never
     *  fire it outside an explicit user "Submit review" click (see DiffView's submit bar). */
    suspend fun reviewSubmit(session: SessionInfo): ReviewSubmitResult? =
        runApi("reviewSubmit") { api.reviewSubmit(session.id) }

    // ── LSP control-plane senders (M4g-3; mirrors AppViewModel.lspStatusQuery/lspOpen/lspRpcOut/
    //    lspClose:832-843) ───────────────────────────────────────────────────────────────────────
    // lspClose is threaded for parity but NOT called by the connect flow in this milestone (Android
    // doesn't call it either — EditorScreen only ever calls engine.lspDisconnect() on the JS side);
    // reserved for a future explicit-teardown / settings-screen path.

    fun lspStatusQuery(session: SessionInfo, path: String) {
        stateScope.launch { runApi("lspStatusQuery") { sendFrame(ClientFrame.LspStatusQuery(session.id, path)) } }
    }

    fun lspOpen(session: SessionInfo, serverId: String) {
        stateScope.launch { runApi("lspOpen") { sendFrame(ClientFrame.LspOpen(session.id, serverId)) } }
    }

    fun lspRpcOut(session: SessionInfo, serverId: String, message: String) {
        stateScope.launch { runApi("lspRpcOut") { sendFrame(ClientFrame.LspRpcOut(session.id, serverId, message)) } }
    }

    fun lspClose(session: SessionInfo, serverId: String) {
        stateScope.launch { runApi("lspClose") { sendFrame(ClientFrame.LspClose(session.id, serverId)) } }
    }

    // ── Archived sessions (M4e; mirrors AppViewModel.archived/resume:677-678) ─────────
    // Backs the ArchivedScreen (M4e Task 2): a searchable, project-filtered list of archived
    // sessions with a read-only transcript (via [archivedLogs] below) + resume.

    /** GET /archived-sessions — every killed/archived session. Empty on any failure. */
    fun reorderSessions(orderedIds: List<String>) {
        // Optimistic sort_order so the list doesn't snap back while the PATCH is
        // in flight. Peers re-sort from the sessions_reordered WS frame.
        _state.update { current ->
            val order = orderedIds.withIndex().associate { (i, id) -> id to i }
            current.copy(sessions = current.sessions.map { s -> order[s.id]?.let { s.copy(sortOrder = it) } ?: s })
        }
        stateScope.launch {
            runCatching { api.reorderSessions(orderedIds) }
        }
    }

    /** PATCH /workspaces/reorder — optimistic sortOrder; peers via workspaces_reordered. */
    fun reorderWorkspaces(orderedIds: List<String>) {
        val order = orderedIds.withIndex().associate { (i, id) -> id to i }
        if (order.isEmpty()) return
        _state.update { current ->
            current.copy(workspaces = current.workspaces.map { w -> order[w.id]?.let { w.copy(sortOrder = it) } ?: w })
        }
        stateScope.launch {
            runCatching { api.reorderWorkspaces(orderedIds) }
        }
    }

    /**
     * Add a view to a workspace as a new tab in [groupId].
     *
     * Terminal / editor / display only — a chat needs an agent session, so that
     * path goes through the launcher (spec §9.2). The broker answers with
     * view_added + workspace_changed, which is what actually draws the tab.
     */
    fun addWorkspaceView(
        workspaceId: String,
        kind: dev.supermux.workspace.NewViewKind,
        groupId: String,
        /** Called when the broker did not create it. */
        onFailed: () -> Unit = {},
        /** Called with the new view id once the broker has created it. */
        onCreated: (String) -> Unit = {},
    ) {
        val state: JsonObject = when (kind) {
            dev.supermux.workspace.NewViewKind.TERMINAL -> buildJsonObject {
                put("scope", JsonPrimitive("workspace"))
                // Unique per tab so two terminals in one workspace are two shells.
                put("terminalId", JsonPrimitive("t" + deps.nowMs().toString().takeLast(6)))
            }
            dev.supermux.workspace.NewViewKind.EDITOR -> buildJsonObject { put("mode", JsonPrimitive("tree")) }
            // Same `editor` kind, different mode — a diff pane. No `diffBase`: the pane defaults to
            // the working tree and the base picker writes one when the user chooses another.
            dev.supermux.workspace.NewViewKind.DIFF -> buildJsonObject { put("mode", JsonPrimitive("diff")) }
            dev.supermux.workspace.NewViewKind.DISPLAY -> buildJsonObject { put("displayId", JsonPrimitive("")) }
            // A new tab: no page yet (BrowserViewState.Empty), the address bar takes the focus.
            dev.supermux.workspace.NewViewKind.BROWSER -> buildJsonObject { }
            // A pending chat: no sessionId yet. The tab renders the new-session
            // composer, and binds to a real session on first send (bindChatView).
            dev.supermux.workspace.NewViewKind.CHAT -> buildJsonObject { }
        }
        stateScope.launch {
            runCatching { api.addView(workspaceId, AddViewBody(kind = kind.wire, state = state, groupId = groupId)) }
                .onSuccess { onCreated(it.id) }
                .onFailure {
                    println("[HostStore] addWorkspaceView failed: $it")
                    onFailed()
                }
        }
    }

    /**
     * Close a view. Used for a pending chat tab the user backed out of — it has no
     * session behind it, so nothing is ended; the broker just drops the view.
     */
    /** A New tab (#91) in [groupId]: a view of kind "new", holding nothing, that asks what to show. */
    fun addNewTab(workspaceId: String, groupId: String, onCreated: (String) -> Unit = {}) {
        stateScope.launch {
            runCatching { api.addView(workspaceId, AddViewBody(kind = "new", state = buildJsonObject { }, groupId = groupId)) }
                .onSuccess { onCreated(it.id) }
                .onFailure { println("[HostStore] addNewTab failed: $it") }
        }
    }

    /** #135: the same closed session back in [workspaceId], as a chat tab in [groupId]. */
    fun reopenClosedSession(workspaceId: String, sessionId: String, groupId: String?, onFailed: () -> Unit = {}, onReopened: (String) -> Unit = {}) {
        stateScope.launch {
            runCatching { api.reopenClosedSession(workspaceId, sessionId, groupId) }
                .onSuccess { onReopened(it.id) }
                .onFailure {
                    println("[HostStore] reopenClosedSession failed: $it")
                    onFailed()
                }
        }
    }

    fun closeWorkspaceView(workspaceId: String, viewId: String, onDone: () -> Unit = {}, onFailed: () -> Unit = {}) {
        stateScope.launch {
            runCatching { api.closeView(workspaceId, viewId) }
                .onSuccess { onDone() }
                .onFailure {
                    println("[HostStore] closeWorkspaceView failed: $it")
                    onFailed()
                }
        }
    }

    /**
     * Save a pending chat tab's composer text into the tab's own state (see
     * [dev.supermux.proto.pendingChatDraft]). The broker refuses this once the tab is bound, so a
     * late save racing the spawn can't turn the tab back into a composer.
     */
    fun savePendingChatDraft(workspaceId: String, viewId: String, text: String) {
        stateScope.launch {
            runCatching {
                api.patchView(
                    workspaceId, viewId,
                    PatchViewBody(
                        state = buildJsonObject {
                            if (text.isNotBlank()) put(dev.supermux.proto.PENDING_CHAT_DRAFT_KEY, JsonPrimitive(text))
                        },
                    ),
                )
            }.onFailure { println("[HostStore] savePendingChatDraft failed: $it") }
        }
    }

    /** Replace a view's state (the broker stores it whole): #72 keeps a Source Control preview tab. */
    fun setWorkspaceViewState(workspaceId: String, viewId: String, state: JsonObject) {
        stateScope.launch {
            runCatching { api.patchView(workspaceId, viewId, PatchViewBody(state = state)) }
                .onFailure { println("[HostStore] setWorkspaceViewState failed: $it") }
        }
    }

    /**
     * Bind a pending chat view to the session that was just created for it, so
     * the tab stops being a composer and becomes the conversation. Same tab, same
     * position — only its contents change.
     */
    fun bindChatView(workspaceId: String, viewId: String, sessionId: String) {
        stateScope.launch {
            runCatching {
                api.patchView(
                    workspaceId, viewId,
                    PatchViewBody(state = buildJsonObject { put("sessionId", JsonPrimitive(sessionId)) }),
                )
            }.onFailure { println("[HostStore] bindChatView failed: $it") }
        }
    }

    /**
     * Archive a whole workspace: the broker archives its chat sessions AND the
     * workspace row, then broadcasts workspace_removed.
     *
     * Killing the chat sessions one by one is NOT equivalent and was the bug the
     * user hit: a workspace whose sessions were already archived had nothing left
     * to kill, so the row never left the sidebar and looked un-archivable.
     */
    fun archiveWorkspace(workspaceId: String) {
        markWorkspaceArchivedLocally(workspaceId)
        stateScope.launch {
            runCatching { api.archiveWorkspace(workspaceId) }
                .onFailure { println("[HostStore] archiveWorkspace failed: $it") }
        }
    }

    /** Optimistic: live list drops [workspaceId], archived fold gains it. workspace_removed
     *  is authoritative for peers (they still have the DTO in live list). Shared by
     *  [archiveWorkspace] and [archiveWorkspaceAndDeleteWorktree]. */
    private fun markWorkspaceArchivedLocally(workspaceId: String) {
        _state.update { st ->
            val moving = st.workspaces.find { it.id == workspaceId } ?: return@update st
            val archived = moving.copy(status = "archived")
            st.copy(
                workspaces = st.workspaces.filter { it.id != workspaceId },
                archivedWorkspaces = if (st.archivedWorkspaces.any { it.id == workspaceId }) {
                    st.archivedWorkspaces
                } else {
                    st.archivedWorkspaces + archived
                },
            )
        }
    }

    /**
     * Restore an archived workspace: unarchive the row and resume every chat.
     * Optimistic move live; workspace_added is authoritative.
     */
    fun restoreWorkspace(workspaceId: String) {
        _state.update { st ->
            val moving = st.archivedWorkspaces.find { it.id == workspaceId } ?: return@update st
            val live = moving.copy(status = "active", archivedAt = null)
            st.copy(
                archivedWorkspaces = st.archivedWorkspaces.filter { it.id != workspaceId },
                workspaces = if (st.workspaces.any { it.id == workspaceId }) {
                    st.workspaces.map { if (it.id == workspaceId) live else it }
                } else {
                    st.workspaces + live
                },
            )
        }
        stateScope.launch {
            runCatching { api.restoreWorkspace(workspaceId) }
                .onFailure { println("[HostStore] restoreWorkspace failed: $it") }
        }
    }

    /**
     * Move a view to another workspace via POST /views/:id/move.
     *
     * Spec §9.4: the session's work directory does NOT change — a chat view in a
     * workspace with a different workdir is valid. The broker broadcasts the
     * resulting workspace_changed frames; we do not optimistically edit layouts
     * here (the move can land in any group on the target).
     */
    fun moveViewToWorkspace(viewId: String, toWorkspaceId: String) {
        stateScope.launch {
            runCatching {
                api.moveView(viewId, MoveViewBody(toWorkspaceId = toWorkspaceId))
            }.onFailure { println("[HostStore] moveViewToWorkspace failed: $it") }
        }
    }

    suspend fun createDraftSession(
        workdir: String,
        agent: String,
        model: String?,
        text: String,
        name: String? = null,
        reasoningLevel: String? = null,
        attachments: List<dev.supermux.net.DraftAttachmentDto> = emptyList(),
        replaceDraftId: String? = null,
    ): String? = runCatching {
        if (!replaceDraftId.isNullOrBlank()) {
            runCatching { api.kill(replaceDraftId) }
        }
        apiStart.spawn(
            dev.supermux.net.SpawnRequest(
                workdir = workdir,
                name = name?.ifBlank { null },
                agent = agent,
                model = model?.ifBlank { null },
                reasoningLevel = reasoningLevel,
                userStatus = "draft",
                draftPayload = dev.supermux.net.DraftPayloadDto(
                    text = text,
                    attachments = attachments.ifEmpty { null },
                ),
            ),
        )?.id
    }.getOrNull()

    suspend fun archived(): List<ArchivedDto> =
        runApi("archived") { api.archived() } ?: emptyList()

    /**
     * Kick off a resume for an archived session. Fire-and-forget like [finish]: returns only
     * whether the POST completed — the resumed session itself arrives live via a
     * session_added/snapshot frame on the WS ([reduce]), not in this response. Mirrors Android's
     * `runCatching{api.resume}` (fire-and-forget, no return). The desktop ArchivedScreen closes the
     * overlay unconditionally on tap (matching Android — it never waits on this Boolean); the return
     * is surfaced only so callers/tests that DO care can observe transport success.
     *
     * NOTE unlike [finish]/[gitFetch]/etc, [BrokerApi.resume] is a bare `http.post` with no
     * [BrokerApi.decode]/status check, so a 4xx/5xx from the broker does NOT throw — this only
     * degrades to false on a genuine transport failure (connection refused, timeout, ...), not on
     * an HTTP error status. See DesktopArchivedTest for both cases.
     */
    suspend fun resume(id: String): Boolean =
        runCatching { api.resume(id) }.isSuccess

    // ── Lazy transcript load ─────────────────────────────────────────────────────────

    /** GET /sessions/<id>/messages — a (possibly archived) session's transcript. Empty on any
     *  failure. Public: also backs the ArchivedScreen's read-only chat view (M4e Task 2), not
     *  just [ensureMessagesLoaded] below. */
    suspend fun archivedLogs(sessionId: String): List<LogEntry> =
        runApi("archivedLogs") { api.archivedLogs(sessionId) } ?: emptyList()

    /** The chat find bar's "All chats" on this host; null = the search failed (or an older broker). */
    suspend fun searchMessages(q: String, limit: Int = 50): List<dev.supermux.net.MessageSearchHit>? =
        runApi("searchMessages") { api.searchMessages(q, limit) }

    /** Sessions whose chat fetch is in flight, so a chat pane and the shell asking for the same
     *  session at once make one request. */
    private val logFetches = MutableStateFlow<Set<String>>(emptySet())
    private var prefetchJob: Job? = null

    /** Holds everything an open chat shows: the full history page and its activity/commands. */
    private fun chatLoaded(st: HostState, id: String) = id in st.completeLogs && id in st.completeExtras

    /**
     * Fetch what a chat needs that we don't already hold: its history unless we have the full
     * page ([HostState.completeLogs]), its activity + slash commands unless they are current
     * ([HostState.completeExtras]). A trimmed snapshot carries neither for sessions that were not
     * on screen at connect, and a session resumed from archive arrives via SessionAdded with no
     * history at all; opening its chat calls this. Web/iOS parity: ChatView.loadMessages /
     * BrokerSession.ensureMessagesLoaded (GET /sessions/:id/messages).
     */
    fun ensureMessagesLoaded(sessionId: String) {
        stateScope.launch { loadChat(sessionId) }
    }

    private suspend fun loadChat(sessionId: String) {
        val st = _state.value
        if (chatLoaded(st, sessionId)) return
        if (sessionId in logFetches.getAndUpdate { it + sessionId }) return
        // Card #54: a fetch the user's chat open caused runs under that open's trace; the rest
        // (the startup prefetch, a reconnect) under the launch's.
        val chatTrace = PerfTrace.chatTrace(sessionId)
        val trace = chatTrace ?: PerfTrace.launchId
        val needLogs = sessionId !in st.completeLogs
        val needExtras = sessionId !in st.completeExtras
        val kind = if (chatTrace != null) "open" else "prefetch"
        PerfTrace.event("chat.fetch", "session" to sessionId, "logs" to needLogs, "extras" to needExtras, "kind" to kind, trace = trace)
        val start = PerfTrace.elapsedMs()
        try {
            coroutineScope {
                if (needLogs) launch { loadFullLog(sessionId, trace) }
                if (needExtras) launch { loadExtras(sessionId, trace) }
            }
        } finally {
            logFetches.update { it - sessionId }
            val now = _state.value
            PerfTrace.event(
                "chat.loaded",
                "session" to sessionId,
                "kind" to kind,
                "ms" to PerfTrace.elapsedMs() - start,
                "messages" to (now.messages[sessionId]?.size ?: 0),
                "activity" to (now.activity[sessionId]?.size ?: 0),
                trace = trace,
            )
        }
    }

    /**
     * Card #54: draw this host's last-known sessions, workspaces and projects before its socket
     * opens (the desktop has nothing else to show for the ~5 s a launch takes). Only into an empty,
     * not-yet-synced store; the first live snapshot replaces every part of it.
     */
    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    fun seedFromCache(snap: dev.supermux.host.HostSnapshot) {
        var seeded = false
        _state.update { st ->
            if (client.sync.synced || st.sessions.isNotEmpty() || st.workspaces.isNotEmpty()) {
                st
            } else {
                seeded = true
                st.copy(
                    sessions = snap.sessions,
                    workspaces = snap.workspaces,
                    projects = snap.projects,
                    projectCatalogKnown = snap.projects.isNotEmpty(),
                    messages = snap.lastMessages.mapValues { listOf(it.value) } + snap.recentLogs,
                    lastRead = snap.lastRead,
                )
            }
        }
        // #117: the applets grid and its icons too, until the host lists them again.
        if (_applets.value == null && snap.applets != null) {
            _applets.value = snap.applets
            val byId = snap.applets.associateBy { it.id }
            synchronized(appletIconsLock) {
                for ((id, b64) in snap.appletIcons) {
                    val a = byId[id] ?: continue
                    if (appletIcons[id] == null) runCatching { kotlin.io.encoding.Base64.decode(b64) }.getOrNull()?.let { appletIcons[id] = a.updatedAt to it }
                }
            }
        }
        if (seeded) {
            PerfTrace.milestone("cache.seeded", "sessions" to snap.sessions.size, "workspaces" to snap.workspaces.size, "applets" to (snap.applets?.size ?: 0), "host" to baseUrl)
        }
    }

    /** Has this session's chat everything it shows (history page + activity/commands)? */
    fun chatLoaded(sessionId: String): Boolean = chatLoaded(_state.value, sessionId)

    private suspend fun loadFullLog(sessionId: String, trace: String? = null) {
        val fetched = runApi("loadFullLog") { api.archivedLogs(sessionId, trace) } ?: return
        // Live MessageAppends / optimistic sends may have landed while the fetch was in flight.
        _state.update {
            it.copy(
                messages = it.messages + (sessionId to mergeFetchedLog(fetched, it.messages[sessionId].orEmpty())),
                completeLogs = it.completeLogs + sessionId,
            )
        }
    }

    private suspend fun loadExtras(sessionId: String, trace: String? = null) {
        val fetched = runApi("loadExtras") { api.chatExtras(sessionId, trace) } ?: return
        _state.update {
            it.copy(
                activity = it.activity +
                    (sessionId to mergeFetchedActivity(fetched.activity, it.activity[sessionId].orEmpty())),
                commands = it.commands + (sessionId to fetched.commands),
                commandsResolved = it.commandsResolved + (sessionId to fetched.commandsResolved),
                // A `slimSubagents` snapshot sent only the running ones; null from an older broker.
                subagents = fetched.subagents?.let { full ->
                    it.subagents + (sessionId to mergeFetchedSubagents(full, it.subagents[sessionId].orEmpty()))
                } ?: it.subagents,
                completeExtras = it.completeExtras + sessionId,
            )
        }
    }

    /**
     * After a trimmed snapshot: reload the chats on screen whose extras it left out (opened in
     * the moment between our `subscribe` and its answer), then quietly load the few most
     * recently active sessions so switching to one of them is instant — one at a time, behind
     * whatever the UI asked for first. The most recent N overall, minus those already loaded —
     * NOT the next N unloaded ones, or every reconnect would warm four more sessions until the
     * whole fleet was fetched.
     */
    private fun prefetchRecentLogs() {
        for (id in viewingSessionIds) if (!chatLoaded(_state.value, id)) ensureMessagesLoaded(id)
        prefetchJob?.cancel()
        prefetchJob = stateScope.launch {
            delay(PREFETCH_DELAY_MS)
            val st = _state.value
            val recent = st.messages.entries
                .filter { (_, log) -> log.isNotEmpty() }
                .sortedByDescending { (_, log) -> log.last().ts }
                .take(PREFETCH_SESSIONS)
                .filter { (id, _) -> !chatLoaded(st, id) }
            for ((id, _) in recent) loadChat(id)
        }
    }

    // ── Usage panel (M4f Task 1) ───────────────────────────────────────────────────────
    // Backs the header's Usage overlay (M4f Task 2): per-provider rate-limit windows +
    // the banked Codex reset redemption. Both go through [runApi] and getOrNull-degrade like
    // [archived]/[finishReadiness] — BrokerApi.usage/redeemCodexReset decode a typed body and
    // throw (SKIE-safe) on a non-2xx, so a broker hiccup here yields null, not an exception.

    /** GET /usage — per-provider usage (Claude / Codex / Cursor / opencode) + partial-failure
     *  [UsageResponse.errors]. Null on any transport/decode failure. A successful decode is
     *  also held on [usageSnapshot] (unless a newer frame overtook it, see [fetchUsage]) so the
     *  popover can paint immediately on the next open; the snapshot held is what returns. */
    suspend fun usage(): UsageResponse? = fetchUsage("usage") { api.usage() }

    /** POST /usage/refresh — kick a live refresh (force ignores the 5-min throttle) and return
     *  the current snapshot immediately with [UsageResponse.refreshing] populated. Null on
     *  any transport/decode failure. */
    suspend fun refreshUsage(providers: List<String>? = null, force: Boolean = true): UsageResponse? =
        fetchUsage("refreshUsage") { api.refreshUsage(providers, force) }

    /** Replace the held snapshot (Codex redeem updates one provider in place). */
    fun applyUsage(usage: UsageResponse) { holdUsage(usage) }

    private fun holdUsage(usage: UsageResponse) = synchronized(usageLock) {
        usageVersion++
        _usage.value = usage
    }

    /**
     * [call]'s answer, held unless a newer snapshot (a `usage_updated` frame, a redeem's swap) landed while it was in
     * flight; returns the held one, or null when the call failed. A refresh's answer is snapshotted as its fetches
     * start. When they all settle at once (no sign-in found), the broker's last `usage_updated`, nothing refreshing,
     * reaches the app before that answer (card #101: Windows, 3 runs of 3), and holding the answer kept every card's
     * spinner going for good.
     */
    private suspend fun fetchUsage(op: String, call: suspend () -> UsageResponse): UsageResponse? {
        val asked = synchronized(usageLock) { usageVersion }
        val answer = runApi(op) { call() } ?: return null
        return synchronized(usageLock) {
            if (usageVersion == asked) {
                usageVersion++
                _usage.value = answer
            }
            _usage.value
        }
    }

    /** POST /usage/codex/reset — redeem one banked Codex rate-limit reset; returns the refreshed
     *  Codex usage so the card can update in place. Null on any failure. */
    suspend fun redeemCodexReset(): CodexResetResult? =
        runApi("redeemCodexReset") { api.redeemCodexReset() }

    /** POST /usage/claude/reset — spend one banked Claude limit reset; returns the refreshed
     *  Claude usage so the card can update in place. Null on any failure. */
    suspend fun redeemClaudeReset(): ClaudeResetResult? =
        runApi("redeemClaudeReset") { api.redeemClaudeReset() }

    /** GET /api/pas. A refusal or transport failure is a [AccountResult.Failed], never an empty list. */
    suspend fun listAgents(): AccountResult<List<PADto>> = accountCall { api.listPAs() }

    /** POST /api/pas. [model] null = the provider's default. */
    suspend fun createAgent(name: String, provider: String, model: String?, avatar: String? = null, effort: String? = null): AccountResult<Unit> =
        accountCall { api.createPA(name, provider, model, avatar, effort) }

    /** PUT /agents/<id>/avatar — the sidebar's "Change character…". */
    suspend fun setAgentAvatar(id: String, json: String): AccountResult<Unit> = accountCall { api.putAgentAvatar(id, json) }

    /** DELETE /sessions/<id> for an Agent. */
    suspend fun killAgent(id: String): AccountResult<Unit> = accountCall { api.kill(id) }

    /** PATCH /api/pas/<id> {isDefault:true}. */
    suspend fun setDefaultAgent(id: String): AccountResult<Unit> = accountCall { api.updatePA(id, isDefault = true) }

    /** PATCH /api/pas/<id> {name}. The Agent keeps its folder and memory (keyed by id). */
    suspend fun renameAgent(id: String, name: String): AccountResult<Unit> = accountCall { api.updatePA(id, name = name) }

    // ── Agents settings (desktop-parity Task 1) ───────────────────────────────────────────
    // Backs the Agents section of the Settings hub. Mirrors AppViewModel.agent* +
    // openCode* (Android) and BrokerSession agent install/login (iOS). All go through [runApi]
    // and degrade to empty/null — never throw into the UI.

    /**
     * GET /agents/status — install + auth state per agent CLI.
     * Returns `null` on transport/decode failure so the UI can distinguish Error from a
     * legitimate empty list (both used to collapse to `emptyList()`, leaving Settings stale).
     */
    suspend fun agentStatuses(): List<AgentInstallStatus>? =
        runApi("agentStatuses") { api.agentStatuses() }

    /** POST /agents/<kind>/install — start (or resume) the broker-owned install job. */
    suspend fun startAgentInstall(kind: String): AgentInstallJob? =
        runApi("startAgentInstall") { api.startAgentInstall(kind) }

    /** GET /agents/<kind>/install — poll the latest install job. */
    suspend fun agentInstallState(kind: String): AgentInstallJob? =
        runApi("agentInstallState") { api.agentInstallState(kind) }

    /** POST /agents/<kind>/login — start a CLI device-code / link login. */
    suspend fun startAgentLogin(kind: String): AgentLoginState? =
        runApi("startAgentLogin") { api.startAgentLogin(kind) }

    /** GET /agents/<kind>/login — poll the current login state. */
    suspend fun agentLoginState(kind: String): AgentLoginState? =
        runApi("agentLoginState") { api.agentLoginState(kind) }

    /** POST /agents/<kind>/login/code — hand the CLI a pasted device code. */
    suspend fun sendAgentLoginCode(kind: String, code: String) {
        runApi("sendAgentLoginCode") { api.sendAgentLoginCode(kind, code); true }
    }

    /** POST /agents/<kind>/login/cancel — abort an in-progress login. */
    suspend fun cancelAgentLogin(kind: String) {
        runApi("cancelAgentLogin") { api.cancelAgentLogin(kind); true }
    }

    /**
     * Save an API key / OAuth token for a CLI-login agent via PUT /settings/config.
     * Mirrors AppViewModel.agentSaveSecret: claude → claudeOauthToken, codex → codexApiKey,
     * cursor → cursorApiKey, antigravity → geminiApiKey. Returns false for unknown kinds or
     * transport failure.
     */
    suspend fun saveAgentSecret(kind: String, value: String): Boolean =
        runApi("saveAgentSecret") {
            when (kind) {
                "claude" -> api.saveConfig(claudeOauthToken = value)
                "codex" -> api.saveConfig(codexApiKey = value)
                "cursor" -> api.saveConfig(cursorApiKey = value)
                "antigravity" -> api.saveConfig(geminiApiKey = value)
                else -> return@runApi false
            }
            true
        } ?: false

    /** GET /opencode/providers — providers with auth methods. Empty on failure. */
    suspend fun openCodeProviders(): List<OpenCodeProvider> =
        runApi("openCodeProviders") { api.openCodeProviders() } ?: emptyList()

    /** POST /opencode/auth/key — save an API key for a provider. */
    suspend fun setOpenCodeKey(providerId: String, key: String): Boolean =
        runApi("setOpenCodeKey") { api.setOpenCodeKey(providerId, key); true } ?: false

    /** POST /opencode/auth/oauth/start — begin browser OAuth for a provider method. */
    suspend fun startOpenCodeOAuth(providerId: String, method: Int): OpenCodeOAuthStart? =
        runApi("startOpenCodeOAuth") { api.startOpenCodeOAuth(providerId, method) }

    /** POST /opencode/auth/oauth/finish — complete OAuth with a pasted code. */
    suspend fun finishOpenCodeOAuth(providerId: String, method: Int, code: String): Boolean =
        runApi("finishOpenCodeOAuth") { api.finishOpenCodeOAuth(providerId, method, code); true } ?: false

    // ── Applets (#117) ────────────────────────────────────────────────────────────────────────
    // Fetched at every snapshot (connect, reconnect) and on `applets_changed`. A broker without applets answers 404:
    // the list stays null and the app shows no Applets section (an older host can't do it, so it isn't offered).

    fun refreshApplets() {
        appletsJob?.cancel()
        appletsJob = stateScope.launch {
            runApi("applets") { api.applets() }?.let { _applets.value = it }
        }
    }

    /** Pins or unpins an applet in the host's sidebar grid. Null on success, else the broker's reason (shown where he clicked). */
    suspend fun pinApplet(name: String, pinned: Boolean): String? =
        try {
            api.pinApplet(name, pinned)
            refreshApplets()
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            e.message ?: "couldn't change the pins"
        }

    /** An applet's icon: fetched (and remembered) while the host answers, the remembered one while it doesn't. */
    suspend fun appletIconBytes(applet: AppletDto): ByteArray? {
        val held = synchronized(appletIconsLock) { appletIcons[applet.id] }
        if (held != null && held.first == applet.updatedAt) return held.second
        val fresh = runApi("appletIcon") { api.appletIconBytes(applet) }
        if (fresh != null) synchronized(appletIconsLock) { appletIcons[applet.id] = applet.updatedAt to fresh }
        return fresh ?: held?.second
    }

    /** Applet info's facts; null when the host can't say (offline, or the applet is gone). */
    suspend fun appletDetail(name: String): dev.supermux.net.AppletDetailDto? = runApi("appletDetail") { api.appletDetail(name) }

    suspend fun appletJobRuns(name: String, job: String): List<dev.supermux.net.AppletJobRunDto>? = runApi("appletJobRuns") { api.appletJobRuns(name, job) }

    /**
     * One owner action on an applet (Run now, a secret, a setting, Name, Stop, Delete): the result, or the broker's
     * reason, which the screen shows where he clicked. The list refreshes after anything but a run.
     */
    suspend fun <T> appletAction(block: suspend (dev.supermux.net.BrokerApi) -> T): Result<T> =
        try {
            Result.success(block(api)).also { refreshApplets() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(IllegalStateException(e.message ?: "the machine didn't answer"))
        }

    // ── Accounts (slice A3b; HTTP + frames are A3a's) ────────────────────────────────────────
    // Fetched lazily: nothing asks for GET /accounts until a screen does ([ensureAccounts]), and
    // from then on every snapshot (reconnect) and `accounts_changed` refreshes it. Null = never
    // loaded, or a broker older than the accounts routes.

    /** Start following the accounts list (idempotent); the first call fetches it. */
    fun ensureAccounts() {
        if (accountsWanted) return
        accountsWanted = true
        refreshAccounts()
    }

    fun refreshAccounts() {
        accountsJob?.cancel()
        accountsJob = stateScope.launch {
            runApi("accounts") { api.accounts() }?.let { _accounts.value = it }
        }
    }

    /** One-shot GET /accounts (null on failure) — also seeds [accounts]. */
    suspend fun loadAccounts(): List<AccountDto>? =
        runApi("accounts") { api.accounts() }?.also { _accounts.value = it; accountsWanted = true }

    suspend fun addAccount(agent: String, method: String, secret: String, label: String? = null): AccountResult<AccountDto> =
        accountCall { api.addAccount(agent, method, secret, label) }.also { if (it is AccountResult.Ok) refreshAccounts() }

    suspend fun removeAccount(id: String, deleteHome: Boolean = false): AccountResult<Unit> =
        accountCall { api.removeAccount(id, deleteHome) }.also { if (it is AccountResult.Ok) refreshAccounts() }

    suspend fun startAccountLogin(agent: String, loginAs: String? = null, label: String? = null, email: String? = null): AccountResult<AccountLoginStateDto> =
        accountCall { api.startAccountLogin(agent, loginAs = loginAs, email = email, label = label) }

    /** GET /accounts/<id>/removal; null when the broker cannot say (older broker, offline). */
    suspend fun accountRemovalPlan(id: String): AccountRemovalPlanDto? =
        runApi("accountRemovalPlan") { api.accountRemovalPlan(id) }

    suspend fun accountLoginState(loginId: String): AccountLoginStateDto? =
        runApi("accountLoginState") { api.accountLoginState(loginId) }

    suspend fun sendAccountLoginCode(loginId: String, code: String): AccountResult<Unit> =
        accountCall { api.sendAccountLoginCode(loginId, code) }

    suspend fun cancelAccountLogin(loginId: String): AccountResult<Unit> =
        accountCall { api.cancelAccountLogin(loginId) }

    /** POST /sessions/<id>/account. A 409 keeps its code (session_busy / session_not_running). */
    suspend fun setSessionAccount(sessionId: String, account: String): AccountResult<SessionAccountResult> =
        accountCall { api.setSessionAccount(sessionId, account) }

    suspend fun loadAccountsAutoSwitch(): Boolean? =
        runApi("accountsSettings") { api.accountsSettings() }?.also { _accountsAutoResume.value = it.autoResume; _accountsCompactBeforeWait.value = it.compactBeforeWait }?.autoSwitch
            ?.also { _accountsAutoSwitch.value = it }

    suspend fun setAccountsAutoSwitch(enabled: Boolean): AccountResult<Boolean> =
        accountCall { api.setAccountsAutoSwitch(enabled).autoSwitch }.also {
            if (it is AccountResult.Ok) _accountsAutoSwitch.value = it.value
        }

    suspend fun setAccountsAutoResume(enabled: Boolean): AccountResult<Boolean> =
        accountCall { api.setAccountsAutoResume(enabled).autoResume }.also {
            if (it is AccountResult.Ok) _accountsAutoResume.value = it.value
        }

    suspend fun setAccountsCompactBeforeWait(enabled: Boolean): AccountResult<Boolean> =
        accountCall { api.setAccountsCompactBeforeWait(enabled).compactBeforeWait }.also {
            if (it is AccountResult.Ok) _accountsCompactBeforeWait.value = it.value
        }

    /** #92: the session no longer resumes by itself after its usage limit. */
    suspend fun cancelLimitWait(sessionId: String): AccountResult<Unit> = accountCall { api.cancelLimitWait(sessionId) }

    /** #92: resume a session waiting for its usage limit now. */
    suspend fun resumeLimitWait(sessionId: String): AccountResult<Unit> = accountCall { api.resumeLimitWait(sessionId) }

    // ── Devices settings (desktop-parity Task 2) ───────────────────────────────────────────
    // Backs the Devices section of the Settings hub. Mirrors AppViewModel devices / addDevice /
    // revokeDevice (Android MoreScreens). All go through [runApi] and degrade to null/false.

    /**
     * GET /devices — paired devices with last_seen.
     * Returns `null` on transport/decode failure so the UI can distinguish Error from empty.
     */
    suspend fun devices(): List<DeviceDto>? =
        runApi("devices") { api.devices() }

    /** POST /devices {name} → one-time pairing URL. Null on failure. */
    suspend fun addDevice(name: String): AddDeviceResponse? =
        runApi("addDevice") { api.addDevice(name) }

    /** PATCH /devices/<name> {name} — rename a paired device (#97); a refusal keeps the broker's status and code. */
    suspend fun renameDevice(name: String, newName: String): AccountResult<DeviceDto> =
        accountCall { api.renameDevice(name, newName) }

    /** DELETE /devices/<name> — revoke a paired device. False on failure. */
    suspend fun revokeDevice(name: String): Boolean =
        runApi("revokeDevice") { api.revokeDevice(name); true } ?: false

    // ── Worktrees ─────────────────────────────────────────────────────────
    /** #169: what can be imported from [agent] on this machine; null = couldn't ask. */
    suspend fun importableSessions(agent: String, days: Int): ImportableSessionsDto? =
        runApi("importableSessions") { api.importableSessions(agent, days) }
    /** #169: import [ids] (each a copy, asleep, in its own folder); null = couldn't ask. */
    suspend fun importSessions(agent: String, ids: List<String>): List<ImportResultDto>? =
        runApi("importSessions") { api.importSessions(agent, ids) }
    suspend fun worktrees(refresh: Boolean = false): WorktreeListDto? = runApi("worktrees") { apiWorktreeRead.worktrees(refresh) }
    suspend fun worktreeOrphans(offset: Int, limit: Int): WorktreeOrphanPageDto? =
        runApi("worktreeOrphans") { apiWorktreeRead.worktreeOrphans(offset, limit) }
    suspend fun worktreeSize(id: String): Long? = runApi("worktreeSize") { apiWorktreeRead.worktreeSize(id) }
    suspend fun worktreeChanges(id: String): WorktreeChangesDto? = runApi("worktreeChanges") { apiWorktreeRead.worktreeChanges(id) }
    suspend fun worktreeForWorkdir(workdir: String): WorktreeForWorkdirDto? = runApi("worktreeForWorkdir") { apiWorktreeRead.worktreeForWorkdir(workdir) }
    suspend fun deleteWorktrees(ids: List<String>): List<WorktreeDeleteResultDto>? = runApi("deleteWorktrees") { apiWorktreeDelete.deleteWorktrees(ids) }
    suspend fun killAndDeleteWorktree(id: String, worktreeIds: List<String>): List<WorktreeDeleteResultDto>? =
        runApi("killAndDeleteWorktree") { apiWorktreeDelete.killAndDeleteWorktree(id, worktreeIds) }
    suspend fun archiveWorkspaceAndDeleteWorktree(id: String, worktreeIds: List<String>): List<WorktreeDeleteResultDto>? {
        // Same optimistic move as archiveWorkspace(): the row leaves the sidebar immediately.
        markWorkspaceArchivedLocally(id)
        return runApi("archiveWorkspaceAndDeleteWorktree") { apiWorktreeDelete.archiveWorkspaceAndDeleteWorktree(id, worktreeIds) }
    }
    suspend fun closeViewAndDeleteWorktree(workspaceId: String, viewId: String, worktreeIds: List<String>): List<WorktreeDeleteResultDto>? =
        runApi("closeViewAndDeleteWorktree") { apiWorktreeDelete.closeViewAndDeleteWorktree(workspaceId, viewId, worktreeIds) }

    // Fire-and-forget variants for the archive/settle/close dialogs (final review m1): a delete can
    // take minutes, so the dialog is dismissed first and the call runs on [stateScope] — navigation
    // or a closed dialog never cancels it — reporting its per-worktree results (null = the archive
    // request itself failed) through [onDone], like [kill].
    fun killAndDeleteWorktree(id: String, worktreeIds: List<String>, onDone: (List<WorktreeDeleteResultDto>?) -> Unit) {
        stateScope.launch { onDone(killAndDeleteWorktree(id, worktreeIds)) }
    }
    fun archiveWorkspaceAndDeleteWorktree(id: String, worktreeIds: List<String>, onDone: (List<WorktreeDeleteResultDto>?) -> Unit) {
        stateScope.launch { onDone(archiveWorkspaceAndDeleteWorktree(id, worktreeIds)) }
    }
    fun closeViewAndDeleteWorktree(
        workspaceId: String, viewId: String, worktreeIds: List<String>, onDone: (List<WorktreeDeleteResultDto>?) -> Unit,
    ) {
        stateScope.launch { onDone(closeViewAndDeleteWorktree(workspaceId, viewId, worktreeIds)) }
    }

    /** Fire-and-forget Android name for [revokeDevice]. */
    fun revoke(n: String) {
        stateScope.launch { runApi("revoke") { api.revokeDevice(n) } }
    }

    // ── System / maintenance (desktop-parity Task 3) ───────────────────────────────────
    // Backs the System section of the Settings hub. Mirrors AppViewModel updateStatus /
    // checkUpdate / runUpdate / restartBroker. Broker self-update is distinct from the
    // desktop app's own AppUpdate (File ▸ "Check for Updates…").

    /** GET /api/update/status — cached broker updater state. Null on transport/decode failure. */
    suspend fun updateStatus(): UpdateStatus? =
        runApi("updateStatus") { api.updateStatus() }

    /**
     * POST /api/update/check — force the broker to poll versions.json and return post-check
     * status. Null on failure. Used by System "Recheck" so the UI does not only re-read cache.
     */
    suspend fun checkUpdate(): UpdateStatus? =
        runApi("checkUpdate") { api.checkUpdate() }

    /** POST /api/update/run — start broker self-update (binary mode). Null on transport failure. */
    suspend fun runUpdate(): RunUpdateResult? =
        runApi("runUpdate") { api.runUpdate() }

    /**
     * POST /system/restart — ask the broker to restart. Kills this client's connection;
     * [BrokerClient] reconnects when the broker is back.
     *
     * @return true when the POST is accepted (2xx); false on 4xx/5xx or transport failure so the
     *   System settings UI can surface an error instead of a blind "Restarting…" spinner.
     */
    suspend fun restartBroker(): Boolean =
        runApi("restartBroker") { api.restartBroker(); true } ?: false

    /** POST /system/restart, telling a broker that can't restart itself (409) from one that failed. */
    suspend fun restartBrokerResult(): dev.supermux.net.BrokerRestart =
        runApi("restartBroker") { api.restartBrokerResult() } ?: dev.supermux.net.BrokerRestart.Failed


    // ── LSP settings (M4g-4 Task 1) ────────────────────────────────────────────────────
    // Backs the LspSettingsScreen overlay (M4g-4 Task 2/3): enable/disable + install + add/remove
    // custom language servers. [lspInstallLog]/[lspInstallDone] (above) already stream the live
    // install progress/result via lsp_install_progress/lsp_install_done frames; these wrappers are
    // the HTTP half — mirrors AppViewModel.lspLoad/lspToggle/lspInstall/lspAddCustom/
    // lspRemoveCustom:736-747.

    /** GET /settings/editor → the server list. Empty (not null) on any failure, mirroring
     *  Android's `?: emptyList()` — a load failure shows an empty list rather than an error
     *  banner, since this is the FIRST load and there is no prior state to preserve. */
    suspend fun lspLoad(): List<LspServer> =
        runApi("lspLoad") { api.getEditorSettings().lsp.servers } ?: emptyList()

    /** PUT /settings/editor {lsp:{servers:{id:{enabled}}}} → the updated server list. Null (not a
     *  fallback list) on failure — the caller leaves the row exactly as it was rather than
     *  guessing at the new state. */
    suspend fun lspToggle(id: String, enabled: Boolean): List<LspServer>? =
        runApi("lspToggle") { api.setLspEnabled(id, enabled).lsp.servers }

    /** POST /settings/editor/lsp/<id>/install → {ok, lines}. The LIVE install log/result the
     *  caller actually renders arrives over the WS as lsp_install_progress/lsp_install_done
     *  ([lspInstallLog]/[lspInstallDone] above); this response only signals the HTTP round-trip
     *  finished so the caller can reload the server list (mirrors AppViewModel.lspInstall +
     *  EditorLspSection's `lspInstall(id); reload()` idiom). DANGER: runs a REAL install command
     *  on the broker host — see this plan's Ground rules. */
    suspend fun lspInstall(id: String): LspInstallResult? =
        runApi("lspInstall") { api.installEditorLsp(id) }

    /** POST /settings/editor/lsp/custom → {ok, error?, lsp?}. Null only on a transport failure —
     *  a validation rejection from the broker still decodes 2xx with ok=false + error (see
     *  BrokerApi.addCustomEditorLsp), which [runApi] does NOT swallow; the caller surfaces
     *  `.error` in the add-form. */
    suspend fun lspAddCustom(
        id: String,
        label: String,
        command: String,
        extensions: List<String>,
        args: List<String> = emptyList(),
        languageId: String? = null,
        installCmd: String? = null,
    ): LspMutationResult? =
        runApi("lspAddCustom") {
            api.addCustomEditorLsp(id, label, command, extensions, args, languageId, installCmd)
        }

    /** DELETE /settings/editor/lsp/custom/<id> → {ok, error?, lsp?}. */
    suspend fun lspRemoveCustom(id: String): LspMutationResult? =
        runApi("lspRemoveCustom") { api.removeCustomEditorLsp(id) }

    // ── New-session launcher + spawn (M4a; mirrors AppViewModel.launcher* +
    //    createSessionWithFirstMessage) ────────────────────────────────────────────────
    // These back the SessionLauncherScreen (M4a Task 4/5). All go through [runApi] and
    // getOrNull-degrade like Android's launcher helpers — a broker hiccup yields an empty/null
    // result, never an exception the launcher UI has to catch.

    /** GET /projects → known project working directories (absolute paths). Empty on any failure. */
    suspend fun listProjects(): List<String> =
        runApi("listProjects") { api.listProjects() } ?: emptyList()

    suspend fun launcherAgents(): List<String> =
        runApi("launcherAgents") { api.agentStatuses().filter { it.installed }.map { it.kind } } ?: emptyList()

    /** POST /paths/validate → {ok, path?, error?} (resolves ~, checks existence). Null on any
     *  transport/decode failure; an *invalid* path is still a non-null PathValidation(ok=false). */
    suspend fun validatePath(path: String): PathValidation? =
        runApi("validatePath") { api.validatePath(path) }

    /** [agent]'s entry in the cached catalog when it has models; null → ask the broker. */
    private fun cachedAgent(agent: String) = _agentModels.value?.agent(agent)?.takeIf { it.models.isNotEmpty() }

    /** The agent's models: the cached catalog, else GET /models?agent=. Empty on failure. */
    suspend fun launcherModels(agent: String): List<ModelInfo> =
        cachedAgent(agent)?.models
            ?: runApi("launcherModels") { api.listModels(agent).models } ?: emptyList()

    /** Refetch [agentModels]; a newer request supersedes one still in flight. Failure keeps the last answer. */
    fun refreshAgentModels() {
        agentModelsJob?.cancel()
        agentModelsJob = stateScope.launch {
            runApi("agentModels") { api.agentModels() }?.let { _agentModels.value = it }
        }
    }

    /** Thinking levels for [agent]/[model]: the cached catalog, else GET /reasoning-levels. Null on failure. */
    suspend fun launcherReasoning(agent: String, model: String? = null): ReasoningResponse? =
        cachedAgent(agent)?.reasoningFor(model)?.let { ReasoningResponse(agent, levels = it.levels, visible = it.visible) }
            ?: runApi("launcherReasoning") { api.getReasoningLevels(agent, model) }

    /** GET /repos/info?path= → git status for the launcher's worktree picker. Null on failure. */
    suspend fun launcherRepoInfo(workdir: String, fetch: Boolean = false): RepoInfo? =
        runApi("launcherRepoInfo") { api.getRepoInfo(workdir, fetch) }

    /** #152: the project folder's branches (where each is open), its state, and the user's Local / Worktree pick. Null on failure. */
    suspend fun launcherProjectBranches(dir: String): GitBranches? =
        runApi("launcherProjectBranches") { api.projectBranches(dir) }
    suspend fun launcherFolderState(dir: String): ProjectFolderState? =
        runApi("launcherFolderState") { api.projectFolderState(dir) }
    suspend fun launcherProjectPrefs(dir: String): ProjectPrefs? =
        runApi("launcherProjectPrefs") { api.projectPrefs(dir) }
    suspend fun branchPrefixSetting(): BranchPrefixSetting? = runApi("branchPrefixSetting") { api.branchPrefixSetting() }
    suspend fun setBranchPrefixSetting(prefix: String?): BranchPrefixSetting? = runApi("setBranchPrefixSetting") { api.setBranchPrefixSetting(prefix) }
    suspend fun launcherProjectPrs(dir: String, q: String = ""): OpenPrList? =
        runApi("launcherProjectPrs") { api.projectPrs(dir, q) }
    suspend fun launcherProjectPr(dir: String, ref: String): OpenPrRead? =
        runApi("launcherProjectPr") { api.projectPr(dir, ref) }
    /** #152: the project folder to [name] (only when it is clean), for "Move the folder to main, then use it here". */
    suspend fun launcherSwitchFolder(dir: String, name: String): GitSwitchResult? =
        runApi("launcherSwitchFolder") { api.projectSwitch(dir, name) }
    suspend fun setLauncherProjectPrefs(dir: String, workIn: String?, branchPrefix: String? = null): ProjectPrefs? =
        runApi("setLauncherProjectPrefs") { api.setProjectPrefs(dir, workIn, branchPrefix) }

    /** GET /commands/preview?agent=&workdir= → the agent's slash commands for the launcher (no
     *  session yet). Empty on failure OR a blank workdir (AppViewModel.launcherCommands parity —
     *  a blank workdir would 4xx, so short-circuit it). */
    suspend fun launcherCommands(agent: String, workdir: String): List<SlashCommand> =
        if (workdir.isBlank()) emptyList()
        else runApi("launcherCommands") { api.previewCommands(agent, workdir).commands } ?: emptyList()

    // ── Git hosting / forges (desktop-parity Task 4; mirrors AppViewModel.forges* + listForges) ──
    // Settings hub manages accounts; the New-Session launcher project picker uses the search /
    // clone / create half. All go through [runApi] and getOrNull-degrade like Android.

    /** GET /forge/connections → configured accounts + CLI availability. Null on transport failure. */
    suspend fun forgesLoad(): ForgeConnectionsResponse? =
        runApi("forgesLoad") { api.listForges() }

    /** POST /forge/connections — connect with a PAT. True on success. */
    suspend fun forgeAdd(kind: String, token: String, host: String?, transport: String): Boolean =
        runApi("forgeAdd") { api.addForge(kind, token, host, transport); true } ?: false

    /** POST /forge/connections/import — import from `gh`/`glab` CLI auth. True on success. */
    suspend fun forgeImport(kind: String, transport: String): Boolean =
        runApi("forgeImport") { api.importForge(kind, transport); true } ?: false

    /**
     * DELETE /forge/connections/<id> — disconnect. True only when the account is gone afterwards.
     * [BrokerApi.removeForge] does not check HTTP status, so we re-list to distinguish a 5xx no-op
     * from a real removal (and surface failures in the settings UI).
     */
    suspend fun forgeRemove(id: String): Boolean =
        runApi("forgeRemove") {
            api.removeForge(id)
            val stillThere = api.listForges().connections.any { it.id == id }
            if (stillThere) error("forge $id still present after remove")
            true
        } ?: false

    /** GET /forge/connections → connection list only (launcher omnibox). Empty on failure. */
    suspend fun listForges(): List<ForgeConnection> =
        runApi("listForges") { api.listForges().connections } ?: emptyList()

    /**
     * POST /forge/search → remote repos (+ per-connection errors) across connected forges.
     * Null on transport/5xx so the UI can distinguish failure from an empty success.
     */
    suspend fun searchForge(query: String): ForgeSearchResponse? =
        runApi("searchForge") { api.searchForge(query) }

    /** POST /forge/clone → local path of the new checkout. Null on failure / blank path. */
    suspend fun cloneForge(connectionId: String, owner: String, name: String): String? =
        runApi("cloneForge") { api.cloneForge(connectionId, owner, name).localPath }
            ?.ifBlank { null }

    /** POST /forge/create-local → local path of a fresh `git init`. Null on failure / blank path. */
    suspend fun createLocalRepo(name: String): String? =
        runApi("createLocalRepo") { api.createLocalRepo(name).localPath }?.ifBlank { null }

    /** POST /forge/create → create remote + clone; returns local path. Null on failure / blank. */
    suspend fun createForge(connectionId: String, name: String): String? =
        runApi("createForge") { api.createForge(connectionId, name).localPath }?.ifBlank { null }

    // ── In-session model + reasoning selection (mirrors AppViewModel's per-session model/reasoning
    //    helpers) ─────────────────────────────────────────────────────────────────────────────────
    // Back DesktopComposer's model/reasoning pills. All go through [runApi] and degrade to
    // null/false so a broker hiccup just leaves the pills showing their last-known state.

    // The session pickers answer from the cached catalog too: its agent's models, with `current`
    // from the live session row (which the composer prefers anyway). The broker is asked only when
    // the catalog can't answer (older broker, or the agent has no models cached).
    private fun sessionRow(id: String): SessionInfo? = _state.value.sessions.firstOrNull { it.id == id }

    /** The session's pickable models + current selection (catalog, else GET /sessions/<id>/models). */
    suspend fun sessionModels(id: String): ModelsResponse? {
        val s = sessionRow(id)
        val cached = s?.let { cachedAgent(it.agent) }
        if (s != null && cached != null) return ModelsResponse(agent = s.agent, current = s.model, models = cached.models)
        return runApi("sessionModels") { api.models(id) }
    }

    /** The session's thinking levels + current + visibility (catalog, else GET /sessions/<id>/reasoning-levels). */
    suspend fun sessionReasoning(id: String): ReasoningResponse? =
        sessionRow(id)?.let { cachedSessionReasoning(it, it.model) }
            ?: runApi("sessionReasoning") { api.reasoningLevels(id) }

    /**
     * The levels for [model] (null = Default) on this session — what the composer shows right after
     * a switch, before the session row carries the new model. Broker fallback as [sessionReasoning].
     */
    suspend fun sessionReasoningFor(id: String, model: String?): ReasoningResponse? =
        sessionRow(id)?.let { cachedSessionReasoning(it, model) } ?: sessionReasoning(id)

    private fun cachedSessionReasoning(s: SessionInfo, model: String?): ReasoningResponse? =
        cachedAgent(s.agent)?.reasoningFor(model)?.let {
            ReasoningResponse(agent = s.agent, current = s.reasoningLevel, levels = it.levels, visible = it.visible)
        }

    /** POST /sessions/<id>/model {"model"} — switch the session's model (persists broker-side).
     *  Returns true on success, false on any failure. */
    /** Optimistic local update (web parity): the pill flips as soon as the PUT succeeds; the
     *  broker's session_state broadcast confirms it (or rolls it back on a failed live switch). */
    suspend fun switchModel(id: String, model: String): Boolean {
        val ok = runApi("switchModel") { api.switchModel(id, model); true } ?: false
        if (ok) patchSession(id) { it.copy(model = model) }
        return ok
    }

    /** POST /sessions/<id>/reasoning-level {"reasoningLevel"} — switch the session's thinking level.
     *  Returns true on success, false on any failure. */
    suspend fun switchReasoning(id: String, level: String): Boolean {
        val ok = runApi("switchReasoning") { api.switchReasoning(id, level); true } ?: false
        if (ok) patchSession(id) { it.copy(reasoningLevel = level) }
        return ok
    }

    /** POST /sessions/<id>/fast-mode — Claude relaunches and Codex reconfigures, at the end of a running turn. */
    /** #144: what fills [id]'s context window and what it used; null when the broker can't say. */
    suspend fun sessionContext(id: String): dev.supermux.net.SessionContextDto? =
        runApi("sessionContext") { api.sessionContext(id) }

    /** #144 Compact, queued like a message. False when the broker refused (it says why in the log). */
    suspend fun compact(id: String, note: String?): Boolean =
        runApi("compact") { api.compact(id, note); true } ?: false

    suspend fun switchFastMode(id: String, fastMode: Boolean): Boolean {
        val ok = runApi("switchFastMode") { api.switchFastMode(id, fastMode); true } ?: false
        if (ok) patchSession(id) { it.copy(fastMode = fastMode) }
        return ok
    }

    /** Whether [agent]/[model] offers fast mode, from the cached catalog (false until it loads). */
    fun fastSupported(agent: String, model: String?): Boolean =
        _agentModels.value?.agent(agent)?.fastFor(model) == true

    fun setPermissionMode(id: String, mode: String) {
        patchSession(id) { it.copy(permissionMode = mode) }
        stateScope.launch {
            runApi("setPermissionMode") { sendFrame(ClientFrame.SetPermissionMode(id, mode)) }
        }
    }

    fun respondRequest(sessionId: String, requestId: String, answer: kotlinx.serialization.json.JsonObject) {
        stateScope.launch {
            runApi("respondRequest") {
                sendFrame(ClientFrame.RequestRespond(sessionId, requestId, answer))
            }
        }
    }

    /**
     * Send [text] to one subagent. The broker answers `via` direct|relay, or `ok=false` with its
     * reason (e.g. a Codex v2 child that refuses input); a transport failure is `ok=false` with
     * no error. The transcript line ("↪ to …") arrives as a normal `message_append`.
     */
    suspend fun messageSubagent(sessionId: String, subagentId: String, text: String): dev.supermux.net.SubagentActionResult =
        runApi("messageSubagent") { api.messageSubagent(sessionId, subagentId, text) }
            ?: dev.supermux.net.SubagentActionResult(ok = false)

    /** Stop one subagent without interrupting the parent's turn. Same result contract. */
    suspend fun stopSubagent(sessionId: String, subagentId: String): dev.supermux.net.SubagentActionResult =
        runApi("stopSubagent") { api.stopSubagent(sessionId, subagentId) }
            ?: dev.supermux.net.SubagentActionResult(ok = false)

    /** Patch one session row in place (optimistic pill updates). No-op for an unknown id. */
    private fun patchSession(id: String, f: (SessionInfo) -> SessionInfo) {
        _state.update { st ->
            if (st.sessions.none { it.id == id }) st
            else st.copy(sessions = st.sessions.map { if (it.id == id) f(it) else it })
        }
    }

    // ── Voice dictation (M5-1) ──────────────────────────────────────────────────────────────
    // Backs DesktopComposer's MicButton (chat) and SessionLauncherScreen's MicButton (launcher,
    // id-less pre-spawn /transcribe) — mirrors AppViewModel's transcribeAudio wrapper; the shared
    // multipart wire shape (BrokerApi.transcribeAudio) is already proven by BrokerApiVoiceTest.

    /** POST {/sessions/<id>,}/transcribe (multipart "audio") → cleaned dictation text (whisper
     *  path). [sessionId] is OPTIONAL — null routes to the id-less `/transcribe` (the pre-spawn
     *  launcher composer); a live chat session passes its id so the broker's cleanup pass gets
     *  session context. Null (not an empty TranscribeResponse) on any failure — the caller keeps
     *  showing its own "mic unavailable"/"transcription failed" state rather than silently
     *  succeeding with empty text. */
    suspend fun transcribeAudio(
        sessionId: String?,
        bytes: ByteArray,
        filename: String,
        mime: String = "audio/wav",
    ): TranscribeResponse? =
        runApi("transcribeAudio") { apiDictate.transcribeAudio(sessionId, bytes, filename, mime) }

    /** A live mid-recording dictation pass (`?partial=1`). Uses the short-timeout client: a pass
     *  that has not answered by the user's next pause is stale anyway. Null on any failure. */
    suspend fun transcribePartial(
        sessionId: String?,
        bytes: ByteArray,
        filename: String,
        mime: String,
        fromMs: Long = 0,
        previousText: String = "",
        dictationId: String? = null,
        final: Boolean = false,
    ): TranscribeResponse? =
        runApi("transcribePartial") {
            api.transcribeAudio(
                sessionId, bytes, filename, mime, partial = true, fromMs = fromMs, previousText = previousText,
                dictationId = dictationId, final = final,
            )
        }

    /** Mic start: have the broker open the STT connection this recording's passes will reuse.
     *  Best effort — a failure only means the first pass opens its own. */
    suspend fun transcribeWarm(dictationId: String) {
        runApi("transcribeWarm") { api.transcribeWarm(dictationId) }
    }

    /** Spoken-edit check for live dictation: the edited text, or null (dictation, or any failure). */
    suspend fun transcribeEdit(text: String, newWords: String): String? =
        runApi("transcribeEdit") { apiDictate.transcribeEdit(text, newWords) }?.text

    /**
     * Live dictation as a stream (`/transcribe/stream`, see [dev.supermux.net.DictationStreamClient]):
     * runs [session] with the open socket and closes it when [session] returns. THROWS when the
     * socket cannot be opened or breaks — the dictation then falls back to uploading its recording.
     */
    suspend fun openDictationStream(
        sessionId: String?,
        dictationId: String,
        session: suspend (dev.supermux.net.DictationStreamSocket) -> Unit,
    ) = dev.supermux.net.DictationStreamClient(baseUrl, token, http).open(dictationId, sessionId, session)

    /** The phone's poster for a clip it just uploaded (POST /files/<clip>/poster). False on any failure. */
    suspend fun linkPoster(clipFileId: String, posterFileId: String): Boolean =
        runApi("linkPoster") { api.linkPoster(clipFileId, posterFileId) } ?: false

    /** GET /files/<id> — raw attachment bytes for chat media download / open. Null on any failure. */
    suspend fun fileBytes(fileId: String): ByteArray? =
        runApi("fileBytes") {
            // api.fileBytes already returns null on non-2xx; promote to a throw so runApi's T is
            // non-null ByteArray (avoids a nested ByteArray?? return type).
            api.fileBytes(fileId) ?: error("file not found")
        }

    /**
     * Resumable/chunked upload from a [ChunkSource] (bounded RAM), reporting absolute progress
     * `(bytesAcked, total)`. Returns the finalized file_id, or null on any failure.
     *
     * DELIBERATELY THROUGH [runApi] (unlike [fsRead], which bypasses it to preserve the FsException
     * message for the editor's error UI): the launcher only needs the id-or-null result, never the
     * failure message — a failed upload just drops that attachment chip. runApi's log-and-null +
     * cancellation discipline is exactly right (Android's AppViewModel.uploadResumable does the
     * same via `runCatching{…}.getOrNull()`).
     */
    suspend fun uploadResumable(
        session: String,
        source: ChunkSource,
        name: String,
        mime: String,
        kind: String? = null,
        onProgress: (Long, Long) -> Unit,
    ): String? =
        runApi("uploadResumable") {
            val res = api.uploadResumable(session, source, name, mime, kind, onProgress)
            // The user's own file: keep it, so it never has to come back over the network.
            val host = mediaHost
            if (host != null) deps.media?.seed(host, res.file_id, res.name.ifEmpty { name }, res.mime.ifEmpty { mime }, res.size, source)
            res.file_id
        }

    /**
     * Create a new session whose first turn the BROKER delivers; returns the new session id, or
     * null when the workdir is invalid or the spawn fails.
     *
     * Flow: validate the workdir (POST /paths/validate) and resolve the real path → upload each
     * staged file via [uploadResumable] (BEFORE the spawn — an upload's session field is only a
     * label, ownership is the device) → POST /sessions carrying [text] as `firstMessage` plus the
     * uploaded ids as `firstAttachments` → resolve the (possibly-BLANK) spawn id against the live
     * session list ([resolveSpawnId]). A staged file that fails to upload is skipped. Nothing
     * about the first turn is left to the client after the POST returns, so a caller whose UI
     * goes away mid-flight (a workspace tab flipping to its chat) cannot lose it.
     * [worktree]/[baseBranch] are only honored when the workdir is an eligible git repo;
     * baseBranch null → cut from the repo's current branch.
     *
     * The whole body runs through [runApi]: any broker failure (invalid path, spawn 4xx, transport)
     * logs and yields null, so the launcher can surface "couldn't create session" without a catch.
     */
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
        viewId: String? = null,
        permissionMode: String? = null,
        /** Account id for [agent] (GET /accounts); null = Auto (the broker picks the account with the most room left). */
        account: String? = null,
        /** #152: what the launcher picked (it wins over [worktree] / [baseBranch]). */
        source: SessionSourceBody? = null,
    ): String? = runApi("createSessionWithFirstMessage") {
        createSessionWithFirstMessageOrThrow(
            workdir, agent, model, reasoningLevel, text, staged, worktree, baseBranch,
            replaceDraftId, workspaceId, name, inheritFrom, firstMessage, viewId, permissionMode, account, source,
        )
    }

    /**
     * Throwing twin of [createSessionWithFirstMessage] for the launcher, which shows the broker's
     * OWN reason instead of a generic "couldn't create the session": an unusable workdir raises
     * [IllegalArgumentException] carrying [PathValidation.error], and a refused POST /sessions goes
     * through [remapSpawnFailure] so the JSON `error` field surfaces. Same side effects otherwise
     * (draft replaced, staged files uploaded, first turn handed to the broker).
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
        /** Join this workspace rather than creating a new one (spec decision 5). */
        workspaceId: String? = null,
        /** Display-name seed (e.g. Continue handoff reuses the source session's name base). */
        name: String? = null,
        /** Source session id for "Continue in new conversation" (broker inheritFrom). */
        inheritFrom: String? = null,
        /** Overrides [text] as the broker-delivered first turn (continue handoff). */
        firstMessage: String? = null,
        /** The pending chat tab in [workspaceId] this session fills (see [SpawnRequest.viewId]). */
        viewId: String? = null,
        permissionMode: String? = null,
        /** Account id for [agent] (GET /accounts); null = Auto (the broker picks the account with the most room left). */
        account: String? = null,
        /** #152: what the launcher picked (it wins over [worktree] / [baseBranch]). */
        source: SessionSourceBody? = null,
    ): String {
        // Card #75: the launcher's Send began a start trace; its requests and frames join it.
        val startTrace = PerfTrace.pendingStart()
        if (!replaceDraftId.isNullOrBlank()) {
            runCatching { api.kill(replaceDraftId) }
        }
        var t = PerfTrace.elapsedMs()
        val validation = runCatching { api.validatePath(workdir) }.getOrNull()
            ?: throw IllegalArgumentException("Could not validate path")
        val resolvedPath = validation.path
        if (startTrace != null) {
            PerfTrace.event("start.validated", "ms" to PerfTrace.elapsedMs() - t, trace = startTrace)
            if (!resolvedPath.isNullOrBlank()) PerfTrace.startResolved(startTrace, resolvedPath)
        }
        if (!validation.ok || resolvedPath.isNullOrBlank()) {
            throw IllegalArgumentException(validation.error ?: "Invalid working directory")
        }
        // Before the spawn: the broker delivers them with the first turn (see the KDoc).
        t = PerfTrace.elapsedMs()
        val attachmentIds = staged.mapNotNull { s ->
            uploadResumable(LAUNCHER_UPLOAD_SESSION, s.source, s.name, s.mime, s.kind) { _, _ -> }
        }
        if (startTrace != null && staged.isNotEmpty()) PerfTrace.event("start.uploaded", "ms" to PerfTrace.elapsedMs() - t, "files" to attachmentIds.size, trace = startTrace)
        t = PerfTrace.elapsedMs()
        val resp = try {
            apiStart.spawn(
                SpawnRequest(
                    workdir = resolvedPath,
                    name = name?.ifBlank { null },
                    agent = agent,
                    model = model?.ifBlank { null },
                    // Explicit false: the broker defaults an omitted worktree to ON (worktree-by-default).
                    worktree = worktree,
                    baseBranch = baseBranch?.ifBlank { null },
                    reasoningLevel = reasoningLevel?.ifBlank { null },
                    permissionMode = permissionMode?.ifBlank { null },
                    account = account?.ifBlank { null },
                    workspaceId = workspaceId,
                    viewId = viewId?.ifBlank { null },
                    inheritFrom = inheritFrom?.ifBlank { null },
                    firstMessage = (firstMessage ?: text).ifBlank { null },
                    firstAttachments = attachmentIds.ifEmpty { null },
                    clientMessageId = if ((firstMessage ?: text).isNotBlank() || attachmentIds.isNotEmpty()) newClientMessageId() else null,
                    source = source,
                ),
                trace = startTrace,
            )
        } catch (e: Throwable) {
            if (startTrace != null) {
                PerfTrace.event("start.failed", "ms" to PerfTrace.elapsedMs() - t, "error" to e.message?.take(200), trace = startTrace)
                PerfTrace.endStart(startTrace)
            }
            remapSpawnFailure(e)
        }
        val id = resolveSpawnId(resp, _state.value.sessions)
        if (startTrace != null) {
            PerfTrace.event("start.response", "ms" to PerfTrace.elapsedMs() - t, "session" to id, trace = startTrace)
            if (id != null) PerfTrace.bindStart(startTrace, id)
        }
        return id ?: throw IllegalStateException("Session created but id not available yet")
    }

    /**
     * "Continue in a new conversation": same workdir as [source], no new worktree, inherit
     * display/worktree metadata via [SpawnRequest.inheritFrom], and pass [message] as
     * [SpawnRequest.firstMessage] so the broker delivers the first turn after spawn.
     * [agent]/[model]/[reasoningLevel] come from the continue dialog (web/iOS parity);
     * blank [agent] falls back to [dev.supermux.session.HandoffPrefill.defaultAgent].
     * Returns the new session id, or null on failure.
     */
    suspend fun continueConversation(
        source: SessionInfo,
        message: String,
        agent: String? = null,
        model: String? = null,
        reasoningLevel: String? = null,
    ): String? {
        val text = message.trim()
        if (text.isEmpty() || source.workdir.isBlank()) return null
        val chosen = agent?.trim()?.ifEmpty { null }
            ?: dev.supermux.session.HandoffPrefill.defaultAgent(source.agent)
        val workspaceId = workspaceIdForSession(source.id)
        val newId = createSessionWithFirstMessage(
            workdir = source.workdir,
            agent = chosen,
            model = model,
            reasoningLevel = reasoningLevel,
            text = text,
            staged = emptyList(),
            worktree = false,
            baseBranch = null,
            workspaceId = workspaceId,
            name = source.name,
            inheritFrom = source.id,
            firstMessage = text,
        ) ?: return null
        return newId
    }

    /** Workspace that currently hosts [sessionId] as a chat view, if any. */
    internal fun workspaceIdForSession(sessionId: String): String? =
        _state.value.workspaces.firstOrNull { w ->
            w.status != "archived" && w.chatSessionIds().contains(sessionId)
        }?.id

    // ── Android-parity extras (Task 5 cutover) ─────────────────────────────────────

    /** POST /sessions with an already-built request; resolves the new session id (falling back to a
     *  name match when the broker returns a blank id). Throws on a broker refusal so the caller can
     *  surface it via [remapSpawnFailure] — unlike the fire-and-forget [spawn]. */
    suspend fun spawnRequest(request: SpawnRequest): String? =
        resolveSpawnId(apiStart.spawn(request), _state.value.sessions)

    /** On-device-STT path: JSON draft → cleaned text (long-timeout dictation client). */
    suspend fun transcribeDraft(sessionId: String?, draft: String): TranscribeResponse? =
        runApi("transcribeDraft") { apiDictate.transcribeDraft(sessionId, draft) }

    /** POST /workspaces/:id/views with an explicit wire body (Android's view host builds its own
     *  state object). Returns the created view, or null on failure. */
    suspend fun addView(workspaceId: String, body: AddViewBody): dev.supermux.proto.ViewDto? =
        runApi("addView") { api.addView(workspaceId, body) }

    /** Add a view from an already-built wire `kind` + `state` (Android's WorkspaceScreen). */
    fun addWorkspaceView(
        workspaceId: String,
        kind: String,
        state: JsonObject,
        id: String? = null,
        groupId: String? = null,
        /** #151: the broker made it (its id). */
        onDone: (String) -> Unit = {},
        /** #151: the broker did not make it. */
        onFailed: () -> Unit = {},
    ) {
        stateScope.launch {
            val view = addView(workspaceId, AddViewBody(kind = kind, state = state, id = id, groupId = groupId))
            if (view != null) onDone(view.id) else onFailed()
        }
    }

    /** PATCH /workspaces/:id with a new layout tree (drag-resize / split commits). */
    suspend fun patchWorkspaceLayout(workspaceId: String, layout: dev.supermux.proto.LayoutNodeDto) {
        runApi("patchWorkspaceLayout") { api.patchWorkspace(workspaceId, PatchWorkspaceBody(layout = layout)) }
    }

    /** Stop all owned coroutines (collector, WS run-loop, heartbeat, in-flight ops) and release
     *  the shared HttpClients (WS + HTTP, and the dictation-only long-timeout client). Counterpart
     *  of AppViewModel.onCleared, plus the explicit scope cancel a plain (non-ViewModel) class needs. */
    fun close(cancelProjections: Boolean = true) {
        // Unbound first: a closed host must not start a cache download (or build a client) again.
        mediaHost = null
        stateScope.cancel()
        if (cancelProjections) projectionJob.cancel()
        http.close()
        httpDictate.close()
        if (httpWorktreeDelete.isInitialized()) httpWorktreeDelete.value.close()
        if (httpSpeak.isInitialized()) httpSpeak.value.close()
        if (httpMedia.isInitialized()) httpMedia.value.close()
        if (httpStart.isInitialized()) httpStart.value?.close()
    }

    private companion object {
        /** Ceiling for a worktree delete batch (final review I-1); the Settings screen also chunks. */
        const val WORKTREE_DELETE_TIMEOUT_MS = 600_000L
        const val SPEAK_TIMEOUT_MS = 600_000L
        /** #104: how long a card's send waits for the broker's answer. */
        const val CARD_SEND_TIMEOUT_MS = 10_000L
        /** One 4 MB range of an attachment download. */
        const val MEDIA_TIMEOUT_MS = 120_000L
    }
}

/**
 * Resolve the session id from a [SpawnResponse]. The broker sometimes returns a BLANK id on the
 * early (pre-register) session_added, so fall back to matching the response name against the known
 * session list (Android AppViewModel:593 pattern) — returns null when neither yields an id yet.
 *
 * Pure + top-level (no [HostStore] state captured) so it's unit-testable without a broker.
 */
internal fun resolveSpawnId(resp: SpawnResponse, sessions: List<SessionInfo>): String? =
    if (resp.id.isNotBlank()) resp.id
    else sessions.firstOrNull { it.name == resp.name }?.id

/** Card #54: trace events go to a tracing broker this often; per-type stats every Nth time. */
/** Card #62: the `live` frame's name, as a broker lists it in its snapshot's `accepts`. */
private const val LIVE_FRAME = "live"

private const val PERF_SHIP_MS = 2_000L
private const val PERF_STATS_EVERY = 15

/** How many recent sessions [HostStore] prefetches after a trimmed snapshot, and after how long. */
private const val PREFETCH_SESSIONS = 4
private const val PREFETCH_DELAY_MS = 1_000L

/** Entries the snapshot carries for a session that is not on screen: its sidebar preview. */
internal const val SNAPSHOT_LOG_TAIL = 1

/**
 * The `subscribe` frame: full logs, activity and slash commands only for the chats on screen
 * ([fullLogs]); a [SNAPSHOT_LOG_TAIL]-entry tail and nothing else for every other session; and
 * archived workspaces without their views/layout. A broker that predates these fields ignores
 * them and sends everything.
 */
/**
 * Card #76: the surfaces that ask for live replies. Desktop first; Android, iOS and the web client joined once each
 * had been checked (the ink edge, and its reduced-motion fallback) on the emulator, the simulator and a browser.
 */
internal val LIVE_REPLY_SURFACES = setOf("desktop", "android", "ios", "web")

internal fun subscribeFrameJson(fullLogs: Collection<String>, trace: String? = null, req: String? = null, streams: Boolean = false): String = buildJsonObject {
    put("type", "subscribe")
    // Card #54: the launch's trace and this connection's request, so the broker records its
    // snapshot build under them (ignored by a broker that does not trace).
    if (trace != null) put("trace", trace)
    if (req != null) put("req", req)
    put("logTail", SNAPSHOT_LOG_TAIL)
    put("fullLogs", JsonArray(fullLogs.distinct().map(::JsonPrimitive)))
    // Activity + slash commands only for [fullLogs] too; archived workspaces without views/layout.
    put("trimExtras", true)
    put("slimArchived", true)
    // Card #54: only running subagents for chats not on screen (the rest come with chat-extras),
    // and no archived workspaces (fetched right after the snapshot, off the first screen's path).
    put("slimSubagents", true)
    put("lazyArchived", true)
    // Card #76: replies while they are written (reply_stream frames), for the chats on screen.
    if (streams) put("streams", 1)
}.toString()

/** A Browser tab's routes (#155): the host's by-port template (null from a broker without one) and its previews (null: unknown). */
data class PreviewRoutes(val byPort: String?, val proxies: List<ProxyDto>?)

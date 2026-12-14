// The one chat surface both hosts render (cluster D4).
//
// Base: desktop's `desktop/chat/ChatPanel.kt` — the optional header (project breadcrumb / session
// name / live status dot / links slot / Chat⇄Native toggle / overflow slot), the keyed timeline,
// the shared [Composer] + [ComposerFooter], the walkthrough unread chip, the dead banner and the
// keep-alive Native pair. Android's `chat/ChatPanel.kt` folded in feature by feature:
//
//   • starter prompts on an empty session (`chat_starter_N`)                — both hosts now
//   • background-task chips, working / sending / waiting transcript rows    — see [showStatusRows]
//   • the floating composer (measured height → transcript contentPadding, ime + navbar insets)
//     and tap-to-dismiss-focus                                              — the TOUCH branch
//   • the slash control routing that needs a host dialog (rename / kill)    — [onRequestRename] etc.
//   • `TestIds.CHAT_VIEW` on the root
//
// The size/input branch is `LocalPointerAvailable`, not the host: a pointer host stacks the
// composer under the transcript with the edge fade (there is no soft keyboard to track), a touch
// host floats it over the transcript and follows the ime inset. Android tablets keep the floating
// shape they have today because they are still touch.
//
// State and behaviour arrive as [ChatState] + [ChatActions] (the portable shape); a host that
// already holds a [dev.supermux.state.HostStore] builds them with [rememberChatActions] /
// [rememberChatState], which keep desktop's ergonomics.
package dev.supermux.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Square
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.filled.Search
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameMillis
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.supermux.chat.TimelineItem
import dev.supermux.chat.mergeTimeline
import dev.supermux.chat.parseChatTs
import dev.supermux.fs.inferHomeDir
import dev.supermux.net.ChunkSource
import dev.supermux.net.ModelsResponse
import dev.supermux.net.ProxyDto
import dev.supermux.net.ReasoningResponse
import dev.supermux.proto.ActivityEvent
import dev.supermux.proto.AgentStatus
import dev.supermux.proto.LogEntry
import dev.supermux.proto.PromptRequest
import dev.supermux.proto.ServerFrame
import dev.supermux.proto.SessionInfo
import dev.supermux.proto.SlashCommand
import kotlinx.serialization.json.JsonObject
import dev.supermux.session.projectLabel
import dev.supermux.state.HostStore
import dev.supermux.ui.ChatDetailLevel
import dev.supermux.ui.FilePathRef
import dev.supermux.ui.TestIds
import dev.supermux.ui.retain.rememberRetained
import dev.supermux.ui.adaptive.LocalPointerAvailable
import dev.supermux.ui.adaptive.LocalWindowWidthClass
import dev.supermux.ui.adaptive.WindowWidthClass
import dev.supermux.ui.countToolsSince
import dev.supermux.ui.editor.WalkthroughState
import dev.supermux.ui.effectiveChatDetail
import dev.supermux.ui.keys.AppCommands
import dev.supermux.ui.keys.LocalShortcutDispatcher
import dev.supermux.ui.keys.RegisterCommand
import dev.supermux.ui.keys.matchesKey
import dev.supermux.ui.prefs.LocalUiPrefs
import dev.supermux.ui.theme.HapticKind
import dev.supermux.ui.theme.LocalSemantics
import dev.supermux.ui.theme.MonoFontFamily
import dev.supermux.ui.theme.Radii
import dev.supermux.ui.theme.Space
import dev.supermux.ui.theme.rememberHaptics
import dev.supermux.ui.turnBoundaryMs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import dev.supermux.ui.keys.LocalKeyScopeActive
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.exp
import kotlin.math.max
import kotlin.time.Clock
import dev.supermux.ui.accounts.LimitWaitStrip
import dev.supermux.ui.i18n.Plurals
import dev.supermux.ui.i18n.localizedPlural
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.localized

/** Reading-width cap for the composer so it lines up with the timeline's own cap. */
private val CONTENT_MAX_WIDTH = 860.dp

/** Height of the fade that carries the transcript into the header above it. */
private val EDGE_FADE = 28.dp

/** How far short of the very end a reader may stop and still have the transcript follow new content. */
private val FOLLOW_SLOP = 48.dp


/**
 * Whether the end of the transcript is on screen, within [slopPx]: the last item's bottom edge plus
 * the after-content padding, against the viewport's end (the measure [transcriptEdge] uses). Exactly
 * at the end always counts, even when the rows that end the list draw nothing.
 */
internal fun transcriptAtEnd(state: LazyListState, slopPx: Float): Boolean {
    if (!state.canScrollForward) return true
    val info = state.layoutInfo
    val last = info.visibleItemsInfo.lastOrNull() ?: return true
    if (last.index != info.totalItemsCount - 1) return false
    return last.offset + last.size + info.afterContentPadding - info.viewportEndOffset <= slopPx
}

/** How far the transcript's end is below the viewport's end, in px: 0 at the end, MAX_VALUE when the last row is off screen. */
internal fun distanceToEnd(state: LazyListState): Float {
    if (!state.canScrollForward) return 0f
    val info = state.layoutInfo
    val last = info.visibleItemsInfo.lastOrNull() ?: return Float.MAX_VALUE
    if (last.index != info.totalItemsCount - 1) return Float.MAX_VALUE
    return (last.offset + last.size + info.afterContentPadding - info.viewportEndOffset).toFloat()
}

/** Card #76: how fast the transcript eases toward a revealing reply's end; past [GLIDE_MAX_PX] it jumps as before. */
private const val GLIDE_TAU_MS = 90.0
private const val GLIDE_MAX_PX = 400f

/**
 * Eases [state] to the transcript's end: each frame covers `1 - exp(-dt / GLIDE_TAU_MS)` of what is left, then it
 * settles exactly there. A reader's drag outranks it (their scroll cancels ours).
 */
internal suspend fun glideToEnd(state: LazyListState) {
    var last = withFrameMillis { it }
    while (true) {
        val left = distanceToEnd(state)
        if (left <= 0.5f || left > GLIDE_MAX_PX) break
        val now = withFrameMillis { it }
        val dt = (now - last).coerceIn(1L, 64L).toDouble()
        last = now
        state.scrollBy(max(1f, left * (1 - exp(-dt / GLIDE_TAU_MS)).toFloat()))
    }
    if (state.canScrollForward) state.scrollBy(100_000f)
}

/**
 * What the chat panel paints behind its transcript: what shows around a message, and behind an html card's transparent
 * page (its [dev.supermux.webview.WebSettings.underlay]).
 */
internal val androidx.compose.material3.ColorScheme.chatBackground: androidx.compose.ui.graphics.Color
    get() = surfaceContainerLow

/** Fade, not a rule: a short scrim of the panel's own background. Non-interactive. */
@Composable
private fun EdgeFade(bg: androidx.compose.ui.graphics.Color, modifier: Modifier = Modifier) {
    Box(
        modifier
            .fillMaxWidth()
            .height(EDGE_FADE)
            .background(
                Brush.verticalGradient(
                    0.00f to bg,
                    0.45f to bg.copy(alpha = 0.72f),
                    0.75f to bg.copy(alpha = 0.28f),
                    1.00f to bg.copy(alpha = 0f),
                ),
            ),
    )
}

/**
 * Everything the chat surface READS. A host that owns a [HostStore] builds it with
 * [rememberChatState]; Android's screen passes the values its view-model already collected.
 */
data class ChatState(
    val messages: List<LogEntry> = emptyList(),
    val activity: List<ActivityEvent> = emptyList(),
    val agent: AgentStatus? = null,
    val bgTasks: List<ServerFrame.BgTask> = emptyList(),
    val sending: Boolean = false,
    val commands: List<SlashCommand> = emptyList(),
    val commandsResolved: Boolean = false,
    /** Walkthrough replies the user has not opened yet — drives the unread chip. */
    val walkthroughUnread: Int = 0,
    val walkthroughUnreadStepId: String? = null,
    val requests: List<PromptRequest> = emptyList(),
    /** Prompts that closed moments ago; the card leaves a one-line receipt for them. */
    val closedRequests: List<dev.supermux.state.ClosedRequest> = emptyList(),
    val lastError: String? = null,
    val permissionModes: List<dev.supermux.proto.PermissionModeInfo> = emptyList(),
    /** The session's subagents (running + recently finished), ordered by start. */
    val subagents: List<dev.supermux.proto.Subagent> = emptyList(),
    /** The councils this session called (spec §5), ordered by creation: one card each in the chat. */
    val councils: List<dev.supermux.proto.CouncilView> = emptyList(),
    /** What each council member is doing right now (member session id → "Searching the web…"), live. */
    val councilActivity: Map<String, String> = emptyMap(),
    /**
     * Ids of the sessions this chat's host lists (what the sidebar shows): an inbox message's sender
     * opens its chat on a tap only when it is one of them. A hidden child or a council is in no list.
     */
    val listedSessions: Set<String> = emptySet(),
    /** The host holds this chat's whole history page and extras (card #54's "fully shown" mark). */
    val historyLoaded: Boolean = true,
    /** Card #76: this chat's reply / thinking being written now (thinking first). */
    val live: List<dev.supermux.state.LiveReply> = emptyList(),
    /**
     * Card #121: the chat's read mark from when it was opened (ISO; [HostStore.readMarksAtOpen]). It opens at its
     * first agent message newer than this, under a "N new messages" line. Null: nothing is known, so it opens at
     * the end.
     */
    val readMarkAtOpen: String? = null,
    /** #144: this chat's agent is compacting the conversation now. */
    val compacting: Boolean = false,
)

/**
 * Everything the chat surface DOES, already bound to ONE session. The portable shape: no store, no
 * session ids. [rememberChatActions] builds it from a [HostStore] for a host that has one.
 */
class ChatActions(
    val send: (text: String, fileIds: List<String>) -> Unit = { _, _ -> },
    val interrupt: () -> Unit = {},
    /** Chat uploads go against the LIVE session (unlike the launcher's pre-spawn staging). */
    val upload: (suspend (ChunkSource, String, String, String?, (Long, Long) -> Unit) -> String?)? = null,
    val transcribeAudio: (suspend (ByteArray, String, String) -> String?)? = null,
    /** How the chat reads attachments — the host's media cache in production. */
    val media: dev.supermux.media.AttachmentMedia = dev.supermux.media.AttachmentMedia.None,
    /** #104: the html cards' pages and their sends; null shows a card without its page. */
    val htmlCards: HtmlCardHost? = null,
    /** The composer's non-hot seams (drafts, slash cleanup, glossary, pending-first, git ops). */
    val composer: ComposerActions = ComposerActions(),
    val loadModels: suspend () -> ModelsResponse? = { null },
    val loadReasoning: suspend () -> ReasoningResponse? = { null },
    /** Levels for a just-picked [model] (null = Default), before the session row carries it. */
    val loadReasoningFor: suspend (model: String?) -> ReasoningResponse? = { loadReasoning() },
    /** Returns true when the switch took, so the panel can update its shown `current`. */
    val pickModel: suspend (String) -> Boolean = { false },
    val pickReasoning: suspend (String) -> Boolean = { false },
    /** Whether a model (null = Default) offers fast mode; false hides the toggle. */
    val fastSupported: (model: String?) -> Boolean = { false },
    val pickFast: suspend (Boolean) -> Boolean = { false },
    /** Transcript loaded lazily on open (archive-resumed sessions have no snapshot history). */
    val ensureMessagesLoaded: suspend () -> Unit = {},
    /** Session proxies for the header's links slot. */
    val loadProxies: suspend () -> List<ProxyDto> = { emptyList() },
    val respondRequest: (requestId: String, answer: JsonObject) -> Unit = { _, _ -> },
    val setPermissionMode: (String) -> Unit = {},
    /** Send text to one subagent / stop it; a host without the seam answers "not available". */
    val messageSubagent: suspend (subagentId: String, text: String) -> dev.supermux.net.SubagentActionResult =
        { _, _ -> dev.supermux.net.SubagentActionResult(ok = false, error = "Not available on this client") },
    val stopSubagent: suspend (subagentId: String) -> dev.supermux.net.SubagentActionResult =
        { dev.supermux.net.SubagentActionResult(ok = false, error = "Not available on this client") },
    /**
     * End a session of this chat's host: a council member (the council card's Stop). The same kill
     * the header's Kill does. Null = this client cannot, and the card shows no Stop.
     */
    val endCouncil: ((councilId: String) -> Unit)? = null,
    /** The session's host's accounts (every agent), live; null until loaded. Drives the run-settings Account row. */
    val accounts: kotlinx.coroutines.flow.Flow<List<dev.supermux.net.AccountDto>?> = kotlinx.coroutines.flow.flowOf(null),
    /** Start following [accounts] (the first call fetches GET /accounts). */
    val ensureAccounts: () -> Unit = {},
    /** POST /sessions/<id>/account — a refusal keeps the broker's code (session_busy, …). */
    val setAccount: suspend (accountId: String) -> dev.supermux.state.AccountResult<dev.supermux.net.SessionAccountResult> =
        { dev.supermux.state.AccountResult.Failed(null, null, "Not available on this client") },
    /** Opens Settings ▸ Providers & accounts (the Account list's link when the session's account is unavailable); null = no link. */
    val openAccounts: (() -> Unit)? = null,
    /** #72: the footer's ⟳ / ☁: fetch | pull | push | publish on this chat's branch; null = no sync here. */
    val gitSync: (suspend (op: String) -> dev.supermux.net.GitOpResult?)? = null,
    /** #72: the chat's branch's pull / merge request, for the footer's #12 ✓ / ✗; null = none here. */
    val gitPr: (suspend () -> dev.supermux.net.PrRead?)? = null,
    /** Opens the agent's own sign-in, Settings ▸ Providers & accounts (the link when the system login's sign-in expired); null = none. */
    val openSignIn: (() -> Unit)? = null,
    /** #92: the wait for a usage-limit reset — drop it, or resume now. */
    val cancelLimitWait: suspend () -> Unit = {},
    val resumeLimitWait: suspend () -> Unit = {},
    /** #144: what fills the context window and what this chat used (GET /sessions/<id>/context); null = can't say. */
    val loadContext: suspend () -> dev.supermux.net.SessionContextDto? = { null },
    /** #144 Compact, with a note on what to keep where the agent takes one. False when it was refused. */
    val compact: suspend (note: String?) -> Boolean = { false },
)

/** [ChatActions] wired to a [HostStore] for one session — desktop's ergonomics, kept. */
@Composable
fun rememberChatActions(
    app: HostStore,
    session: SessionInfo,
    /** Override the proxy load (the headless SM_LINKS_MENU hook injects a canned list). */
    loadProxies: (suspend () -> List<ProxyDto>)? = null,
    openAccounts: (() -> Unit)? = null,
    openSignIn: (() -> Unit)? = null,
): ChatActions {
    val composerActions = rememberComposerActions(app, session.id, session.workdir)
    return remember(app, session.id, composerActions, loadProxies, openAccounts, openSignIn) {
        ChatActions(
            send = { text, fileIds -> app.sendMessage(session.id, text, fileIds) },
            interrupt = { app.interrupt(session.id) },
            upload = { source, name, mime, kind, onProgress ->
                app.uploadResumable(session.id, source, name, mime, kind, onProgress)
            },
            transcribeAudio = { bytes, name, mime -> app.transcribeAudio(session.id, bytes, name, mime)?.text },
            media = app.media,
            htmlCards = HtmlCardHost(
                page = { id -> app.htmlPages.get(id) },
                send = { card, text -> app.sendFromCard(session.id, card, text) },
                peek = { id -> app.htmlPages.peek(id) },
            ),
            composer = composerActions,
            loadModels = { app.sessionModels(session.id) },
            loadReasoning = { app.sessionReasoning(session.id) },
            loadReasoningFor = { model -> app.sessionReasoningFor(session.id, model) },
            pickModel = { model -> app.switchModel(session.id, model) },
            pickReasoning = { level -> app.switchReasoning(session.id, level) },
            fastSupported = { model -> app.fastSupported(session.agent, model) },
            pickFast = { on -> app.switchFastMode(session.id, on) },
            loadContext = { app.sessionContext(session.id) },
            compact = { note -> app.compact(session.id, note) },
            ensureMessagesLoaded = { app.ensureMessagesLoaded(session.id) },
            loadProxies = loadProxies ?: { app.proxies() },
            respondRequest = { requestId, answer -> app.respondRequest(session.id, requestId, answer) },
            setPermissionMode = { mode -> app.setPermissionMode(session.id, mode) },
            messageSubagent = { id, text -> app.messageSubagent(session.id, id, text) },
            stopSubagent = { id -> app.stopSubagent(session.id, id) },
            endCouncil = { id -> app.endCouncil(id) },
            accounts = app.accounts,
            ensureAccounts = { app.ensureAccounts() },
            setAccount = { id -> app.setSessionAccount(session.id, id) },
            openAccounts = openAccounts,
            openSignIn = openSignIn,
            gitSync = { op -> when (op) { "pull" -> app.gitPull(session.id); "push" -> app.gitPush(session.id); "publish" -> app.gitPublish(session.id); else -> app.gitFetch(session.id) } },
            gitPr = { app.gitPr(session.id) },
            cancelLimitWait = { app.cancelLimitWait(session.id) },
            resumeLimitWait = { app.resumeLimitWait(session.id) },
        )
    }
}

/** [ChatState] collected off a [HostStore] for one session. */
@Composable
fun rememberChatState(app: HostStore, sessionId: String): ChatState {
    val messagesMap by app.messages.collectAsState()
    val activityMap by app.activity.collectAsState()
    val agentMap by app.agentState.collectAsState()
    val pending by app.pendingSend.collectAsState()
    val bgTasksMap by app.bgTasks.collectAsState()
    val commandsMap by app.commands.collectAsState()
    val commandsResolvedMap by app.commandsResolved.collectAsState()
    val compactingMap by app.compacting.collectAsState()
    val walkthrough = app.walkthroughState<WalkthroughState>(sessionId)
    val requestsMap by app.requests.collectAsState()
    val closedRequestsMap by app.closedRequests.collectAsState()
    val lastError by app.lastError.collectAsState()
    val permissionModesMap by app.permissionModes.collectAsState()
    val subagentsMap by app.subagents.collectAsState()
    val councilsMap by app.councils.collectAsState()
    val sessions by app.sessions.collectAsState()
    val sessionAgent = sessions.find { it.id == sessionId }?.agent
    val listedSessions = remember(sessions) { sessions.mapTo(HashSet()) { it.id } }
    val loadedChats by app.loadedChats.collectAsState()
    val historyLoaded = sessionId in loadedChats
    val liveMap by app.liveReplies.collectAsState()
    val openMarks by app.readMarksAtOpen.collectAsState()
    return ChatState(
        messages = messagesMap[sessionId].orEmpty(),
        activity = activityMap[sessionId].orEmpty(),
        agent = agentMap[sessionId],
        bgTasks = bgTasksMap[sessionId].orEmpty(),
        sending = sessionId in pending,
        commands = commandsMap[sessionId].orEmpty(),
        commandsResolved = commandsResolvedMap[sessionId] ?: false,
        compacting = sessionId in compactingMap,
        walkthroughUnread = walkthrough.unreadReplies,
        walkthroughUnreadStepId = walkthrough.unreadStepId,
        requests = requestsMap[sessionId].orEmpty(),
        closedRequests = closedRequestsMap[sessionId].orEmpty(),
        lastError = lastError,
        permissionModes = sessionAgent?.let { permissionModesMap[it] }.orEmpty(),
        subagents = subagentsMap[sessionId].orEmpty(),
        councils = councilsMap[sessionId].orEmpty(),
        councilActivity = councilActivityOf(councilsMap[sessionId].orEmpty(), agentMap, activityMap),
        listedSessions = listedSessions,
        historyLoaded = historyLoaded,
        live = liveMap[sessionId].orEmpty(),
        readMarkAtOpen = openMarks[sessionId],
    )
}

/**
 * Stable list key so the optimistic→real id swap (local-echo → broker MessageAppend) doesn't
 * flicker or lose scroll position: tool rows key off callId (falling back to kind:seq:ts), message
 * rows off the entry id. Identical on both hosts before the merge.
 */
internal fun uniqueTimelineKeys(items: List<TimelineItem>): List<String> {
    val seen = HashMap<String, Int>()
    return items.map { item ->
        val base = timelineItemKey(item)
        val n = seen.getOrElse(base) { 0 }
        seen[base] = n + 1
        if (n == 0) base else "$base#$n"
    }
}

private fun timelineItemKey(item: TimelineItem): String = when (item) {
    // Card #76: a stored row with a stream keeps the key its live row had, so the swap keeps its slot.
    is TimelineItem.Msg -> "m:${item.entry.stream ?: item.entry.id}"
    is TimelineItem.Tool -> "t:${item.event.callId ?: "${item.event.kind}:${item.event.seq}:${item.event.ts}"}"
    is TimelineItem.Activity -> item.event.stream?.let { "a:$it" } ?: "a:${item.event.kind}:${item.event.seq}:${item.event.ts}"
    is TimelineItem.SubagentCard -> "s:${item.subagent.id}"
    is TimelineItem.CouncilCard -> "c:${item.council.id}"
}

/** Card #76: a live row's key, the same one its stored row will have (see [timelineItemKey]). */
private fun liveRowKey(row: dev.supermux.state.LiveReply): String = if (row.thinking) "a:${row.stream}" else "m:${row.stream}"

/**
 * Full chat surface for [session].
 *
 * @param showHeader when false the host owns the identity bar (Android's `ChatScreen`, the tablet
 *   `ChatViewChrome`) and this panel draws none — the dead banner is shown regardless. When false
 *   the live status also moves INTO the transcript (working / sending / waiting rows), because
 *   there is no header line to carry it.
 * @param draft hoisted per-session draft text; a send clears it via `onDraftChange("")`.
 */
@Composable
fun ChatPanel(
    session: SessionInfo,
    state: ChatState,
    actions: ChatActions,
    draft: String,
    onDraftChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
    /** False while another panel/tab is on top — suspends the autoscroll effects. */
    active: Boolean = true,
    onOpenFile: (FilePathRef) -> Unit = {},
    // Slash control commands that need a host-owned dialog. Null = this host cannot perform it, and
    // the composer filters it out of the slash menu rather than offering a dead row.
    onRequestRename: (() -> Unit)? = null,
    onRequestMute: (() -> Unit)? = null,
    onRequestKill: (() -> Unit)? = null,
    // Headless hooks (desktop's SM_CHAT_ATTACH / SM_DICTATE / Edit ▸ Paste image), routed straight
    // through to the shared [Composer]; null in normal operation.
    externalAttach: ComposerExternalAttach? = null,
    onExternalAttachConsumed: () -> Unit = {},
    externalDictate: ComposerExternalDictate? = null,
    onExternalDictateConsumed: () -> Unit = {},
    /** Put the cursor in the composer once (#134: the chat the app opens on, with a pointer). */
    focusComposer: Boolean = false,
    onComposerFocusConsumed: () -> Unit = {},
    pasteImageRequestNonce: Long = 0L,
    onPasteImageRequestConsumed: () -> Unit = {},
    /** The host's own attach chips above the composer's field (see [Composer]'s `leadingChips`). */
    composerChips: (@Composable RowScope.() -> Unit)? = null,
    // ── Header slots ────────────────────────────────────────────────────────────────
    /** This session's proxies, loaded on open and only when [showHeader]. */
    forceLinksMenu: Boolean = false,
    onForceLinksMenuConsumed: () -> Unit = {},
    /** The globe/links affordance; receives the loaded proxies + the one-shot force-open flag. */
    headerLinks: @Composable RowScope.(List<ProxyDto>, Boolean, () -> Unit) -> Unit = { _, _, _ -> },
    /** The ⋮ overflow (rename/mute/kill/continue) — the host owns it; cluster G moves it here. */
    headerActions: @Composable RowScope.() -> Unit = {},
    /** Opens the workspace's singleton Changes pane in walkthrough mode. */
    onOpenWalkthrough: (stepId: String?) -> Unit = {},
    /** Reveals the workspace's Changes view (#72: the composer footer's git sign). */
    onOpenChanges: (() -> Unit)? = null,
    /**
     * Reports scroll-to-hide on a narrow view (see [ChatChromeAutoHide]): true while the transcript
     * has been scrolled down and the chrome is tucked away. A host that draws its OWN header above
     * a header-less panel (the BAR shape) hides that header on it.
     */
    onChromeHiddenChange: (Boolean) -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    val sem = LocalSemantics.current
    val scope = rememberCoroutineScope()
    val pointer = LocalPointerAvailable.current
    val haptic = rememberHaptics()

    val agent = state.agent
    val working = agent?.working == true
    val sending = state.sending
    val dead = agent?.state == "dead"

    LaunchedEffect(session.id) { actions.ensureMessagesLoaded() }
    // The session's account lives in the composer's run-settings panel (with or without a header):
    // which one it runs on, and the switch to another, which outlives the panel.
    val sessionAccounts by actions.accounts.collectAsState(null)
    LaunchedEffect(actions) { actions.ensureAccounts() }
    val accountSwitch = remember(session.id, actions) { SessionAccountSwitch(scope, actions.setAccount) }
    LaunchedEffect(accountSwitch, session.account) { accountSwitch.clearRefusal() }
    val runAccount = RunSettingsAccount.forChat(
        agent = session.agent,
        accountId = session.account,
        accountLabel = session.accountLabel,
        accounts = sessionAccounts,
        switch = accountSwitch,
        onOpenAccounts = actions.openAccounts,
        onSignIn = actions.openSignIn,
    )

    var pendingRespondIds by remember(session.id) { mutableStateOf(setOf<String>()) }
    val liveRequestIds = remember(state.requests) { state.requests.map { it.requestId }.toSet() }
    LaunchedEffect(liveRequestIds) {
        pendingRespondIds = pendingRespondIds.filter { it in liveRequestIds }.toSet()
    }
    val platform = dev.supermux.ui.platform.LocalPlatform.current
    LaunchedEffect(state.lastError) {
        val err = state.lastError
        if (!err.isNullOrBlank()) platform.notices.show(err)
    }

    // ── Model + reasoning catalogs ────────────────────────────────────────────────────────────
    // Owned here so the panel can fetch-on-open, optimistically update `current` after a switch and
    // refetch reasoning when the model changes (effort visibility is model-dependent).
    // remember(session.id) resets on switch so a stale catalog never flashes.
    var modelsData by remember(session.id) { mutableStateOf<ModelsResponse?>(null) }
    var reasoningData by remember(session.id) { mutableStateOf<ReasoningResponse?>(null) }
    var catalogsLoaded by remember(session.id) { mutableStateOf(false) }
    var openModelPicker by remember(session.id) { mutableLongStateOf(0L) }
    suspend fun refreshCatalogs() {
        try {
            modelsData = actions.loadModels()
            reasoningData = actions.loadReasoning()
        } finally {
            catalogsLoaded = true
        }
    }
    LaunchedEffect(session.id) { refreshCatalogs() }
    // Re-read when the model or a catalog refresh changes; the catalog itself is the host's cache.
    val fastSupported = remember(session.model, modelsData, actions) { actions.fastSupported(session.model?.takeIf { it.isNotBlank() }) }

    // Control commands THIS panel can perform. rename/mute/kill only when the host handed us a
    // dialog for them; the composer filters everything else out of the slash menu.
    val handledControls = remember(onRequestRename, onRequestMute, onRequestKill) {
        buildSet {
            add("model"); add("stop")
            if (onRequestRename != null) add("rename")
            if (onRequestMute != null) add("mute")
            if (onRequestKill != null) add("kill")
        }
    }
    val onControl: (SlashCommand) -> Unit = { cmd ->
        when (cmd.action?.kind) {
            "rename" -> onRequestRename?.invoke()
            "mute" -> onRequestMute?.invoke()
            "kill" -> onRequestKill?.invoke()
            "model" -> scope.launch { refreshCatalogs(); openModelPicker++ }
            "stop" -> actions.interrupt()
            else -> {}
        }
    }

    val chatDetail by LocalUiPrefs.current.chatDetailLevel.collectAsState(ChatDetailLevel.MEDIUM)
    val detailMode = effectiveChatDetail(chatDetail)
    val hideTools = detailMode == ChatDetailLevel.LOW
    val highDetail = detailMode == ChatDetailLevel.HIGH
    val messages = state.messages
    val activity = state.activity
    val subagents = state.subagents
    val councils = state.councils
    // Card #76: while anything is live, the redacted "Thinking…" spinner row is not needed: the live rows are the progress.
    val live = state.live
    val liveIdle = live.isEmpty()
    val timelineItems = remember(messages, activity, hideTools, subagents, working, councils, liveIdle) {
        mergeTimeline(messages, activity, hideTools = hideTools, subagents = subagents, working = working && liveIdle, councils = councils)
    }
    // Card #54: the chat-open trace's two screen marks — the first frame that draws any of this
    // chat, and the first that draws it with its whole history loaded.
    SideEffect { dev.supermux.util.PerfTrace.countRecompose("chat") }
    LaunchedEffect(session.id, timelineItems.isNotEmpty(), state.historyLoaded) {
        val trace = dev.supermux.util.PerfTrace.chatTrace(session.id) ?: return@LaunchedEffect
        if (timelineItems.isEmpty()) return@LaunchedEffect
        withFrameNanos { }
        dev.supermux.util.PerfTrace.firstMilestone("chat.firstFrame", "items" to timelineItems.size, "messages" to messages.size, trace = trace)
        if (state.historyLoaded) {
            dev.supermux.util.PerfTrace.firstMilestone("chat.complete", "items" to timelineItems.size, "messages" to messages.size, "activity" to activity.size, trace = trace)
        }
    }
    // Card #75: a session the launcher just started — the first frame that draws its chat, and the
    // first that draws its agent's reply, end that start's trace.
    val firstReplyId = remember(messages) { messages.firstOrNull { it.direction == "outbound" && it.op == "reply" }?.id }
    LaunchedEffect(session.id, firstReplyId) {
        if (!dev.supermux.util.PerfTrace.startActive) return@LaunchedEffect
        val trace = dev.supermux.util.PerfTrace.startTraceFor(session.id) ?: return@LaunchedEffect
        withFrameNanos { }
        dev.supermux.util.PerfTrace.firstMilestone("start.chat.shown", "session" to session.id, trace = trace)
        if (firstReplyId != null) {
            dev.supermux.util.PerfTrace.firstMilestone("start.reply.drawn", "session" to session.id, trace = trace)
            dev.supermux.util.PerfTrace.endStart(trace)
        }
    }
    // LazyColumn throws (and freezes the whole Compose UI) on a duplicate key, so make every key
    // unique even if two items ever resolve to the same id: later duplicates get a #n suffix.
    val timelineKeys = remember(timelineItems) { uniqueTimelineKeys(timelineItems) }
    // Card #76: what is being written now. A live row whose stored row already arrived is not drawn twice
    // (two rows with one key would throw).
    // Card #76: the reveals of this chat's live replies, by stream (the stored reply finishes an unfinished one).
    val reveals = remember(session.id) { LiveReveals() }
    val liveRows = remember(live, timelineKeys) {
        if (live.isEmpty()) live else timelineKeys.toHashSet().let { taken -> live.filterNot { liveRowKey(it) in taken } }
    }
    // Medium: runs of consecutive tool rows render as one tool-call group.
    val toolRuns = remember(timelineItems, highDetail) { if (highDetail) emptyMap() else toolRuns(timelineItems) }
    val foldedRows = remember(toolRuns) { foldedRows(toolRuns) }

    // ── Media: every picture and clip in this chat — the fullscreen viewer's swipe set ──────────
    // Markdown host media join only where this chat reads host files, resolved against the same
    // base folder its markdown images use.
    val markdownFiles = LocalMarkdownFiles.current
    val mediaItems = remember(timelineItems, markdownFiles) {
        chatMediaItems(timelineItems, hostFiles = markdownFiles != null, baseDir = markdownFiles?.baseDir)
    }
    val latestMedia by androidx.compose.runtime.rememberUpdatedState(mediaItems)
    // Who sent each one and when, for the viewer's line under its counter.
    val mediaEntries = remember(timelineItems) { timelineItems.mapNotNull { (it as? TimelineItem.Msg)?.entry }.associateBy { it.id } }
    val mediaAgentName = remember(session.agent) { dev.supermux.ui.accounts.agentDisplayName(session.agent) }
    // The open viewer and the item it shows, kept outside this composition: a rotation or a width
    // change closed it (#89). Zoom and a clip's playback position still start afresh.
    val viewer = rememberRetained("chat.viewer:${session.id}") { MediaViewerPlace() }
    var viewerKey by viewer::open
    val mediaOpener = remember(session.id, viewer) {
        ChatMediaOpener { key ->
            latestMedia.any { it.key == key }.also { found ->
                if (found) {
                    viewer.current = key
                    viewer.open = key
                }
            }
        }
    }

    // The live agent state is carried by the header status line when there IS a header, and by the
    // transcript's own rows when there is not (Android's phone/tablet chat, which owns its header).
    val showStatusRows = !showHeader
    val toolCountSinceTurn: () -> Int = {
        val since = turnBoundaryMs(
            messages = messages.map { it.direction to it.ts },
            isUserDirection = { it == "inbound" },
            tsToEpochMs = { ts -> parseChatTs(ts) ?: 0L },
            workingSinceMs = agent?.workingSince,
        )
        countToolsSince(activity.filter { it.kind == "tool" }.map { parseChatTs(it.ts) ?: 0L }, since)
    }

    // ── Autoscroll ────────────────────────────────────────────────────────────────────────────
    // Where the reader is, kept outside this composition: an Android rotation rebuilds the panel,
    // and a width-class change rebuilds it somewhere else in the tree, and either one used to put a
    // reader who had scrolled up back at the end (#89).
    val place = rememberRetained("chat.place:${session.id}") { TranscriptPlace() }
    // Card #121: where this chat opens. Its read mark from the opening, kept while it stays open, so the
    // "N new messages" line does not vanish when viewing marks the chat read.
    // The place is kept for the life of the app (#89), so a rebuilt panel (a rotation, a width change) keeps the
    // reader where they were. A new opening (a different read mark) is placed afresh: at its first unread message,
    // or at its end. Starting it at the old place made the follow below scroll down through every new row on
    // screen (card #121, Agents chats on iOS). A kept-alive panel coming back on screen is a new opening too: it
    // kept its first opening's line until the app restarted.
    val onScreen = active && LocalKeyScopeActive.current
    val opened = remember(session.id) { ChatOpening(state.readMarkAtOpen, place.rows < 0 || place.openMark != state.readMarkAtOpen) }
    val cameBack = opened.track(onScreen)
    if (cameBack) opened.restart(state.readMarkAtOpen, place.openMark)
    val openMark = opened.mark
    val reopened = opened.reopened
    val unreadRows = remember(timelineItems, openMark) { unreadRowIndices(timelineItems, openMark) }
    val firstUnread = unreadRows.firstOrNull() ?: -1
    val openAt = if (firstUnread >= 0) firstUnread else timelineItems.lastIndex.coerceAtLeast(0)
    // At the end, the offset is past any row: the list settles the last row's end at the viewport's end.
    val openOffset = if (firstUnread >= 0) 0 else Int.MAX_VALUE / 4
    val listState = rememberLazyListState(
        if (!reopened) place.index else openAt,
        if (!reopened) place.offset else openOffset,
    )
    val density = LocalDensity.current
    val scroll = remember(listState, place) { TranscriptScroll(listState, place, with(density) { FOLLOW_SLOP.toPx() }) }
    // An opening sets the mode, once: at its first unread message READING, else FOLLOWING. Placed before the next
    // frame draws, so the old place is never on screen.
    if (opened.placing && reopened) scroll.following = firstUnread < 0
    if (cameBack && reopened) listState.requestScrollToItem(openAt, openOffset)
    LaunchedEffect(opened, openMark, onScreen) {
        if (!opened.placing || !onScreen) return@LaunchedEffect
        // New messages that all fit leave the opening at the end: that is FOLLOWING.
        snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it > 0 }
        withFrameNanos { }
        if (scroll.atEnd()) scroll.following = true
        opened.placing = false
    }
    // The line fades a moment after every new message has been on screen (or was scrolled past), and the jump
    // button stops counting them: they are seen.
    val lastUnread = unreadRows.lastOrNull() ?: -1
    LaunchedEffect(session.id, lastUnread, openMark, onScreen) {
        if (lastUnread < 0 || opened.seen || !onScreen) return@LaunchedEffect
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.any { it.index >= lastUnread } }.first { it }
        delay(NEW_LINE_SEEN_MS)
        opened.seen = true
    }
    LaunchedEffect(listState, place) {
        snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
            .collect { (index, offset) ->
                place.index = index
                place.offset = offset
            }
    }
    // The find bar (open, its query, its scope) outlives this composition: a rotation or a width
    // change closed it and dropped what was typed (#89).
    val find = rememberRetained("chat.find:${session.id}") { ChatFindState() }
    // This chat's hits; All chats leaves the transcript alone.
    val findMatches = remember(timelineItems, find.open, find.query, find.scope) {
        if (find.open && find.scope == ChatSearchScope.ThisChat) chatFindMatches(timelineItems, find.query) else emptyList()
    }

    // ── Subagents ─────────────────────────────────────────────────────────────────────────────
    // Cards are collapsed by default; the set of open ones is hoisted here so the running strip can
    // open one and scroll to it. Kept outside this composition with the replies seen below: a
    // rebuilt panel (a rotation, a width change) closed every card and marked every reply read (#89).
    val cards = rememberRetained("chat.subagents:${session.id}") { SubagentCards() }
    var openSubagents by cards::open
    // The latest actions, so a host's new ChatActions (each time it recomposes) give the subagent cards nothing new.
    val currentActions by rememberUpdatedState(actions)
    val subagentActions = remember(session.id) {
        SubagentActions(
            message = { id, text -> currentActions.messageSubagent(id, text) },
            stop = { id -> currentActions.stopSubagent(id) },
            sessionId = session.id,
        )
    }
    // Unread replies are client-side: the reply count the user has "seen" per subagent. A subagent
    // first seen counts as read (a reload does not light every card up); an OPEN card keeps up with
    // its replies; a collapsed one falls behind, and the gap is its "N new replies" badge.
    var seenReplies by cards::seen
    LaunchedEffect(subagents, openSubagents) {
        var next = seenReplies
        for (s in subagents) {
            val r = s.replies ?: 0
            if (s.id !in next || (s.id in openSubagents && next[s.id] != r)) next = next + (s.id to r)
        }
        if (next !== seenReplies) seenReplies = next
    }
    val openSubagentCard: (String) -> Unit = { id ->
        openSubagents = openSubagents + id
        val index = timelineItems.indexOfFirst { it is TimelineItem.SubagentCard && it.subagent.id == id }
        if (index >= 0) scope.launch { scroll.jump { animateScrollToItem(index) } }
    }
    val subagentNames = remember(subagents) { subagents.associate { it.id to it.displayName } }
    // What the rows get stays the same object while what it does is the same: a host that recomposes hands this panel
    // new lambdas and new actions each time (ViewHost's ChatViewPane does), and a row given a new one recomposes, its
    // markdown with it. Each reads the latest one when called; state they read (the open cards, the replies seen) is
    // read as they run, in the composition that calls them, so it still updates the rows that show it.
    val currentOpenSubagentCard by rememberUpdatedState(openSubagentCard)
    val currentSubagentNames by rememberUpdatedState(subagentNames)
    val subagentUi = remember(cards, subagentActions) {
        SubagentUi(
            isExpanded = { it in cards.open },
            onToggle = { id -> cards.open = if (id in cards.open) cards.open - id else cards.open + id },
            actions = subagentActions,
            unread = { s -> s.unreadReplies(cards.seen[s.id] ?: (s.replies ?: 0)) },
            open = { id -> currentOpenSubagentCard(id) },
            nameOf = { currentSubagentNames[it] },
        )
    }
    // An inbox sender's chat opens from its card only when this host lists it.
    val listedSessions = state.listedSessions
    val canOpenChat = remember(listedSessions) { { id: String -> id in listedSessions } }
    val rowOpenFile = rememberLatest(onOpenFile)
    val currentOpenWalkthrough by rememberUpdatedState(onOpenWalkthrough)
    val rowOpenWalkthrough = remember { { currentOpenWalkthrough(null) } }
    val endCouncilNow = actions.endCouncil
    val currentEndCouncil by rememberUpdatedState(endCouncilNow)
    // Null where this client can't end one (the card shows no Stop): only that changing makes a new one.
    val rowEndCouncil = remember(endCouncilNow != null) { endCouncilNow?.let { { id: String -> currentEndCouncil?.invoke(id); Unit } } }

    // ── The one scroll owner (card #121) ────────────────────────────────────────────────────────
    // FOLLOWING holds the end through every change; READING is left alone (the list keeps its top row). See
    // [TranscriptScroll]. A find hit on screen holds the transcript where it is.
    // Card #76: live rows come after the timeline, so the last of them is the transcript's last row.
    val rowCount = timelineItems.size + liveRows.size
    // Card #76: a revealing reply (the live row, or the stored row finishing its reveal) grows a word at a time;
    // while following, the transcript eases after it instead of jumping a line at a time. Reduced motion jumps.
    val reduceMotion = dev.supermux.ui.theme.LocalReduceMotion.current
    val revealingTail = !reduceMotion && (
        liveRows.lastOrNull()?.let { !it.thinking } == true ||
            (liveRows.isEmpty() && (timelineItems.lastOrNull() as? TimelineItem.Msg)?.entry?.stream?.let { reveals.unfinished(it) } != null)
        )
    val lastRow by rememberUpdatedState(rowCount - 1)
    val glideNow by rememberUpdatedState(revealingTail)
    val holding by rememberUpdatedState(onScreen && find.current < 0)
    SideEffect {
        if (onScreen) place.rows = rowCount
        if (holding && !revealingTail) scroll.keepEnd(rowCount - 1)
    }
    LaunchedEffect(scroll) { scroll.watchReader() }
    LaunchedEffect(scroll) { scroll.holdEnd({ if (holding) lastRow else -1 }, { glideNow }) }

    // ── Find ──────────────────────────────────────────────────────────────────────────────────
    // After the autoscroll above on purpose: a jump's scroll must land after the first-content one.
    val searchHost = LocalChatSearch.current
    // The message a picked All-chats hit lands on, held until the transcript has it.
    var findTarget by remember(session.id) { mutableStateOf<String?>(null) }
    var findQueryShown by remember(session.id) { mutableStateOf("") }
    // A download's row opens its chat here (#95): the message it asks for, held until the transcript has it —
    // or, once the whole history is in without it, said to be gone.
    var revealTarget by remember(session.id) { mutableStateOf<String?>(null) }
    var revealed by remember(session.id) { mutableStateOf<RevealMark?>(null) }
    val revealGlow = remember(session.id) { androidx.compose.animation.core.Animatable(0f) }
    val pendingJump = searchHost?.jump?.collectAsState()?.value
    LaunchedEffect(pendingJump, session.id) {
        val jump = pendingJump?.takeIf { it.sessionId == session.id } ?: return@LaunchedEffect
        searchHost.consume(jump)
        if (jump.reveal && jump.messageId != null) {
            revealTarget = jump.messageId
        } else if (jump.messageId == null) {
            find.show()
        } else {
            findTarget = jump.messageId
            find.query = jump.query
            find.show(ChatSearchScope.ThisChat)
        }
    }
    LaunchedEffect(findMatches) {
        val target = findTarget
        if (target != null) {
            val at = findMatches.indexOfFirst { (timelineItems[it] as? TimelineItem.Msg)?.entry?.id == target }
            if (at < 0) return@LaunchedEffect // not loaded yet
            findTarget = null
            find.current = at
        } else if (find.query != findQueryShown || find.current !in findMatches.indices) {
            find.current = findMatches.lastIndex // newest first
        }
        findQueryShown = find.query
    }
    val revealGoneNotice = localized(Str.composer_reveal_gone)
    // #183: the room view's "<Agent>'s chat ›" lines find their turn through the room cards here.
    val channelsIndex = dev.supermux.ui.channels.LocalChannelsUi.current
    if (channelsIndex != null) LaunchedEffect(timelineItems) { channelsIndex.indexChat(session.id, timelineItems) }
    LaunchedEffect(revealTarget, timelineItems, state.historyLoaded) {
        val target = revealTarget ?: return@LaunchedEffect
        if (timelineItems.none { (it as? TimelineItem.Msg)?.entry?.id == target }) {
            if (state.historyLoaded) {
                revealTarget = null
                platform.notices.show(revealGoneNotice)
            }
            return@LaunchedEffect
        }
        revealTarget = null
        revealed = RevealMark(target)
    }
    LaunchedEffect(revealed) {
        val mark = revealed ?: return@LaunchedEffect
        val index = timelineItems.indexOfFirst { (it as? TimelineItem.Msg)?.entry?.id == mark.messageId }
        if (index < 0) return@LaunchedEffect
        revealGlow.snapTo(1f)
        scroll.jump { animateScrollToItem(index, scrollOffset = -with(density) { 96.dp.roundToPx() }) }
        // A short tint that fades: the one place the transcript fades anything.
        delay(REVEAL_HOLD_MS)
        revealGlow.animateTo(0f, tween(REVEAL_FADE_MS))
    }
    val revealedId = revealed?.messageId
    val findCurrentIndex = findMatches.getOrNull(find.current) ?: -1
    val findCurrentKey = timelineKeys.getOrNull(findCurrentIndex)
    val findMatchSet = remember(findMatches) { findMatches.toHashSet() }
    LaunchedEffect(findCurrentKey) {
        if (findCurrentKey == null) return@LaunchedEffect
        val index = timelineKeys.indexOf(findCurrentKey)
        // Clear of the find bar floating over the transcript's top.
        if (index >= 0) scroll.jump { animateScrollToItem(index, scrollOffset = -with(density) { 96.dp.roundToPx() }) }
    }

    // ── Header status line ─────────────────────────────────────────────────────────────────────
    // Priority: dead (banner) > working > sending > agents working > waiting.
    val statusText: String? = when {
        dead -> null
        working && agent != null -> {
            if (hideTools) {
                val base = when (agent.detail) {
                    "running" -> localized(Str.composer_status_running)
                    "starting" -> localized(Str.composer_status_starting)
                    else -> localized(Str.composer_status_thinking)
                }
                localizedLowWorkingStatus(base, agent.detail, agent.tool, toolCountSinceTurn(), "")
            } else {
                when (agent.detail) {
                    "running" -> localized(Str.composer_status_running_tool, agent.tool ?: localized(Str.composer_status_tool))
                    "starting" -> localized(Str.composer_status_starting_now)
                    else -> localized(Str.composer_status_thinking_now)
                }
            }
        }
        sending -> localized(Str.composer_status_sending_now)
        agent != null && agent.agentsRunning > 0 -> agentsWorkingLabel(agent.agentsRunning)
        agent?.waiting == true -> localized(Str.composer_status_waiting_background, agent.bgOpen)
        else -> null
    }
    val statusColor = if (agent?.waiting == true && agent.agentsRunning == 0 && !working && !sending) sem.warning else cs.primary

    // Proxies are a plain load-on-open; cleared first so the previous session's list can't
    // transiently render filtered-for-the-new-session while the fresh load is in flight.
    var proxies by remember(session.id) { mutableStateOf<List<ProxyDto>>(emptyList()) }
    LaunchedEffect(session.id, showHeader) {
        if (!showHeader) return@LaunchedEffect
        proxies = emptyList()
        proxies = actions.loadProxies()
    }

    val focusManager = LocalFocusManager.current
    // Card #121: a chat whose history has not loaded (an uncached chat opened offline, or still on its way) is not
    // an empty session; it shows no starters.
    val emptySession = timelineItems.isEmpty() && !working && state.historyLoaded

    // ── Scroll-to-hide chrome ──────────────────────────────────────────────────────────────────
    // Only on a NARROW view (phone-width, whatever the device): scrolling down tucks the header and
    // the composer away, scrolling up brings them back. Never on an empty session (the starters
    // need the composer), and never on a touch host while the composer has
    // focus — the soft keyboard is up, you are typing. A pointer host keeps focus in the composer
    // while you read, so there focus does not pin it; typing into it brings it back instead.
    val chrome = remember(session.id, listState) {
        val edgeZone = with(density) { 160.dp.toPx() }
        ChatChromeAutoHide(with(density) { 24.dp.toPx() }, edge = { transcriptEdge(listState, edgeZone) })
    }
    var panelWidth by remember { mutableStateOf(0.dp) }
    var composerFocused by remember(session.id) { mutableStateOf(false) }
    // #134: the chat the app opens on takes the cursor once, after its composer is laid out.
    val composerFocus = remember(session.id) { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(focusComposer) {
        if (!focusComposer) return@LaunchedEffect
        androidx.compose.runtime.withFrameNanos { }
        runCatching { composerFocus.requestFocus() }
        onComposerFocusConsumed()
    }
    val narrowView = panelWidth > 0.dp && panelWidth < CHAT_CHROME_AUTO_HIDE_MAX_WIDTH
    val autoHideAllowed = narrowView && !emptySession && !(composerFocused && !pointer)
    LaunchedEffect(autoHideAllowed) { if (!autoHideAllowed) chrome.show() }
    LaunchedEffect(draft) { chrome.show() }
    val chromeCollapsed = autoHideAllowed && chrome.hidden
    val chromeFraction by animateFloatAsState(
        targetValue = if (chromeCollapsed) 0f else 1f,
        animationSpec = tween(200),
        label = "chatChrome", // i18n-ok: an animation label
    )
    LaunchedEffect(chromeCollapsed) { onChromeHiddenChange(chromeCollapsed) }
    // The list's bottom inset follows the chrome: with the composer tucked away the last row would sit on the window's
    // edge, so it gets the breathing room the composer's own padding gave it. Read as the list MEASURES (it asks for its
    // padding then), so the slide relayouts the list each frame without recomposing the transcript.
    // The composer growing back shrinks the viewport; FOLLOWING keeps the end on screen through it (TranscriptScroll).

    // The WHOLE panel accepts dropped files, not just the composer card: a drop on the transcript
    // stages into the composer through the same funnel (the card highlights while dragging).
    val dropState = remember(session.id) { ComposerDropState() }

    // ⌘F / Ctrl+F: this chat's find bar, also right after a click in the transcript (which leaves no focus).
    // Not while another panel is on top (Android's chat tabs keep it composed, hidden): the key is that panel's.
    RegisterCommand(AppCommands.Find, enabled = active) { find.show(); true }
    Column(
        modifier
            .fillMaxSize()
            .background(cs.chatBackground)
            .onSizeChanged { panelWidth = with(density) { it.width.toDp() } }
            // Hosts without a ShortcutRoot (the assistant overlay) keep the chat's own ⌘F.
            .then(
                if (LocalShortcutDispatcher.current == null) {
                    Modifier.onPreviewKeyEvent { if (AppCommands.Find.matchesKey(it)) { find.show(); true } else false }
                } else {
                    Modifier
                },
            )
            .externalFileDropTarget(
                enabled = actions.upload != null,
                onDragOver = { dropState.dragOver = it },
                onFiles = { dropState.deliver(it) },
            )
            .testTag(TestIds.CHAT_VIEW),
    ) {
        if (showHeader) {
            // One fixed-height line: the name and the live status share a baseline, so the header
            // never grows/shrinks (and the transcript never shifts) as the agent starts and stops
            // working. No bar and no rule — it shares the panel's background and the transcript
            // dissolves into it through the scrim below.
            // Responsive: the same header at every width, shedding the least important parts as it
            // narrows — the project crumb first, then the status words (the dot stays), then the
            // Chat/Native labels.
            androidx.compose.foundation.layout.BoxWithConstraints(
                Modifier.fillMaxWidth().collapseVertically({ chromeFraction }, slideUp = true),
            ) {
            val headerWidth = maxWidth
            val showProject = headerWidth >= 560.dp
            val showStatusText = headerWidth >= 460.dp
            Row(
                Modifier.fillMaxWidth().height(44.dp).padding(start = if (pointer) Space.lg else Space.md, end = Space.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    // Breadcrumb, not a title: the PROJECT the session belongs to, then the session.
                    val projectName = projectLabel(session, inferHomeDir(session.workdir))
                    if (showProject && projectName.isNotEmpty()) {
                        // #149: on this computer the crumb opens the session's folder in Finder / Explorer.
                        val openFolder = dev.supermux.ui.platform.rememberOpenFolder(session.id, session.workdir)
                        Row(
                            Modifier
                                .weight(1f, fill = false)
                                .then(
                                    if (openFolder != null) {
                                        Modifier
                                            .clip(RoundedCornerShape(4.dp))
                                            .clickable(onClickLabel = openFolder.label) { openFolder.open() }
                                            .pointerHoverIcon(androidx.compose.ui.input.pointer.PointerIcon.Hand)
                                    } else {
                                        Modifier
                                    },
                                )
                                .testTag("chat_header_folder"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                Icons.Outlined.FolderOpen,
                                contentDescription = null,
                                tint = cs.onSurfaceVariant,
                                modifier = Modifier.size(14.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = projectName,
                                fontSize = 13.sp,
                                color = cs.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            text = "/",
                            fontSize = 13.sp,
                            color = cs.outline,
                            modifier = Modifier.padding(horizontal = 7.dp),
                        )
                    }
                    // #183 approach D: an Agent's name opens its details (rooms, requests, next summaries), like a
                    // contact's info in a messenger; a tag beside it says when a draft or a request waits.
                    val channelsChat = dev.supermux.ui.channels.LocalChannelsChatSession.current?.takeIf { it.id == session.id }
                    val channelsUi = dev.supermux.ui.channels.LocalChannelsUi.current
                    Text(
                        text = session.name,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = cs.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .then(
                                if (channelsChat != null && channelsUi != null) {
                                    Modifier
                                        .clip(RoundedCornerShape(5.dp))
                                        .clickable(onClickLabel = localized(Str.chagent_menu_details, session.name)) { channelsUi.openDetails(session.id) }
                                        .pointerHoverIcon(androidx.compose.ui.input.pointer.PointerIcon.Hand)
                                        .padding(horizontal = 3.dp)
                                        .testTag("chat_header_agent_name")
                                } else {
                                    Modifier
                                },
                            ),
                    )
                    if (channelsChat != null && channelsUi != null) dev.supermux.ui.channels.AgentWaitingTag(session.id) { channelsUi.openDetails(session.id) }
                    if (statusText != null) {
                        Spacer(Modifier.width(Space.sm))
                        Box(Modifier.size(5.dp).clip(CircleShape).background(statusColor))
                        if (showStatusText) {
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = statusText,
                            fontFamily = MonoFontFamily,
                            fontSize = 11.sp,
                            color = cs.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        }
                    }
                    // #152 C4: a session started from a pull / merge request says so after the crumb, and whether
                    // its pushes reach it ("#123 · pushes update it") or can't (a fork that allows no edits).
                    val pr = session.pr
                    if (pr != null && showStatusText) {
                        val number = (if (pr.forge == "gitlab") "!" else "#") + pr.number // i18n-ok: GitHub's / GitLab's number signs
                        Text(
                            text = localized(if (session.push_remote != null) Str.chat_pr_crumb_pushes else Str.chat_pr_crumb_review, number),
                            fontSize = 11.5.sp,
                            color = cs.primary,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier
                                .padding(start = 8.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(cs.primary.copy(alpha = 0.12f))
                                .padding(horizontal = 8.dp, vertical = 2.dp)
                                .testTag("chat_header_pr"),
                        )
                    }
                }
                IconButton(
                    onClick = { find.show() },
                    modifier = Modifier.size(32.dp).testTag("chat_find_open"),
                ) {
                    Icon(
                        Icons.Filled.Search,
                        contentDescription = localized(Str.composer_search_chats),
                        tint = cs.onSurfaceVariant,
                        modifier = Modifier.size(17.dp),
                    )
                }
                headerLinks(proxies, forceLinksMenu, onForceLinksMenuConsumed)
                headerActions()
            }
            }
        }
        // "Not responding" dead banner (error-tinted strip).
        if (dead) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(cs.errorContainer)
                    .padding(horizontal = Space.lg, vertical = Space.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = localized(Str.composer_not_responding),
                    color = cs.onErrorContainer,
                    fontWeight = FontWeight.Medium,
                    fontSize = 13.sp,
                )
            }
        }

        // #144: the context ring, its panel and the near-autocompact line, per chat.
        var contextOpen by remember(session.id) { mutableStateOf(false) }
        var contextOnCompact by remember(session.id) { mutableStateOf(false) }
        var contextThreshold by remember(session.id) { mutableStateOf<Long?>(null) }
        var contextHintDismissed by remember(session.id) { mutableStateOf(false) }
        // #146: "Not now" on the limit line holds for this window (a new reset time shows it again).
        var limitHintDismissedFor by remember(session.id) { mutableStateOf<Long?>(null) }
        val agentName = dev.supermux.ui.accounts.agentDisplayName(session.agent)
        val lastCompaction = remember(state.messages) { state.messages.lastOrNull { it.compaction != null }?.compaction }
        // #144/#146: one prompt to compact: a chip by the ring under a pointer, the composer's first line on touch.
        val pointerHost = dev.supermux.ui.adaptive.LocalPointerAvailable.current
        val nearPrompt = nearLimitPrompt(
            session.context, contextThreshold, session.compactAdvice, state.compacting,
            session.capabilities?.compact == true, contextHintDismissed, limitHintDismissedFor,
        )
        val openCompact: () -> Unit = { contextOnCompact = true; contextOpen = true }
        val dismissPrompt: (NearLimitPrompt) -> Unit = { prompt ->
            if (prompt is NearLimitPrompt.Limit) limitHintDismissedFor = prompt.resetsAt else contextHintDismissed = true
        }
        val composer: @Composable () -> Unit = {
            Composer(
                draft = draft,
                onDraftChange = onDraftChange,
                cardTopLine = if (!pointerHost && nearPrompt != null) {
                    { NearLimitLine(nearPrompt, agentName, onCompact = openCompact, onDismiss = { dismissPrompt(nearPrompt) }) }
                } else null,
                contextControl = {
                    if (pointerHost) nearPrompt?.let { prompt ->
                        NearLimitChip(prompt, agentName, onCompact = openCompact, onDismiss = { dismissPrompt(prompt) })
                    }
                    ContextRingControl(
                        alert = nearPrompt != null,
                        agentName = agentName,
                        context = session.context,
                        canCompact = session.capabilities?.compact == true,
                        compactNote = session.capabilities?.compactNote == true,
                        compacting = state.compacting,
                        lastCompaction = lastCompaction,
                        actions = actions,
                        pointer = pointerHost,
                        open = contextOpen,
                        onOpenChange = { contextOpen = it; if (!it) contextOnCompact = false },
                        startOnCompact = contextOnCompact,
                        onStartOnCompactConsumed = { contextOnCompact = false },
                        threshold = contextThreshold,
                        onThreshold = { contextThreshold = it },
                    )
                },
                sending = sending,
                // Stop lives in the composer's trailing slot on every host.
                agentWorking = working,
                // Scope staged attachments to this session: the panel stays composed across a
                // switch, so without this a chip staged against A would leak into B's send.
                sessionKey = session.id,
                onSend = { text, fileIds ->
                    actions.send(text, fileIds)
                    onDraftChange("")
                },
                onInterrupt = actions.interrupt,
                onUpload = actions.upload,
                onTranscribeAudio = actions.transcribeAudio,
                actions = actions.composer,
                commands = state.commands,
                commandsResolved = state.commandsResolved,
                onControl = onControl,
                handledControlKinds = handledControls,
                openModelPickerNonce = openModelPicker,
                placeholder = defaultComposerPlaceholder(),
                externalAttach = externalAttach,
                onExternalAttachConsumed = onExternalAttachConsumed,
                leadingChips = composerChips,
                dropState = dropState,
                externalDictate = externalDictate,
                onExternalDictateConsumed = onExternalDictateConsumed,
                focusRequester = composerFocus,
                pasteImageRequestNonce = pasteImageRequestNonce,
                onPasteImageRequestConsumed = onPasteImageRequestConsumed,
                models = modelsData,
                reasoning = reasoningData,
                catalogsLoading = !catalogsLoaded,
                sessionModel = session.model,
                sessionReasoning = session.reasoningLevel,
                sessionAgent = session.agent,
                permissionModes = state.permissionModes,
                sessionPermissionMode = session.permissionMode,
                onSetPermissionMode = actions.setPermissionMode,
                onPickModel = { model ->
                    scope.launch {
                        if (actions.pickModel(model)) {
                            modelsData = modelsData?.copy(current = model.ifBlank { null })
                            reasoningData = actions.loadReasoningFor(model.ifBlank { null })
                        }
                    }
                },
                onPickReasoning = { level ->
                    scope.launch {
                        if (actions.pickReasoning(level)) {
                            reasoningData = reasoningData?.copy(current = level)
                        }
                    }
                },
                fastMode = (session.fastMode == true).takeIf { fastSupported },
                onToggleFast = { on -> scope.launch { actions.pickFast(on) } },
                account = runAccount,
                // Re-fetch when a picker opens so a catalog that changed since open is current; an
                // old refusal of an account switch has nothing left to say.
                onPickerOpened = {
                    accountSwitch.clearRefusal()
                    scope.launch { refreshCatalogs() }
                },
                tray = {
                    ComposerFooter(session = session, onOpenChanges = onOpenChanges, onGitSync = actions.gitSync, onGitPr = actions.gitPr)
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }

        val transcript: @Composable () -> Unit = {
            androidx.compose.runtime.CompositionLocalProvider(
                LocalCouncilActivity provides state.councilActivity,
                LocalChatMediaViewer provides mediaOpener,
                LocalChatSessionId provides session.id,
                LocalChatTitle provides session.name,
                LocalLiveReveals provides reveals,
                LocalHtmlCards provides actions.htmlCards,
            ) {
            LocalChatCompositionProbe.current?.let { probe -> androidx.compose.runtime.SideEffect { probe("transcript") } }
            // #198: the list fills the chat and the reading width is its side padding, so a wheel or a drag in the
            // margins beside the column scrolls it too.
            androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
            val side = timelineSidePadding(maxWidth, compact = LocalWindowWidthClass.current == WindowWidthClass.Compact, gutter = if (pointer) Space.lg else Space.md)
            val contentPadding = remember(side) { ChromeFollowingPadding(top = Space.md, side = side) { Space.xl * (1f - chromeFraction) } }
            LazyColumn(
                state = listState,
                modifier = Modifier
                    // Card #121: the keyboard, the composer or the chrome changing the transcript's height keep a
                    // FOLLOWING end on screen in the same layout pass (before the list measures), not a frame later.
                    .then(scroll.holdEndThroughResize { if (holding) lastRow else -1 })
                    .fillMaxSize(),
                // Insets as CONTENT padding, not a Modifier pad: a Modifier pad clips the scroll viewport so rows pop
                // into view at a hard edge instead of scrolling under the scrim, and leaves the sides out of the list.
                contentPadding = contentPadding,
                verticalArrangement = Arrangement.spacedBy(0.dp),
            ) {
                itemsIndexed(timelineItems, key = { i, _ -> timelineKeys[i] }) { i, item ->
                    val findTint = when {
                        i == findCurrentIndex -> cs.primary.copy(alpha = 0.14f)
                        i in findMatchSet -> cs.primary.copy(alpha = 0.05f)
                        else -> null
                    }
                    val isRevealed = revealedId != null && (item as? TimelineItem.Msg)?.entry?.id == revealedId
                    val revealTint = cs.primary
                    Column {
                    if (i == firstUnread) {
                        androidx.compose.animation.AnimatedVisibility(
                            visible = !opened.seen,
                            exit = fadeOut() + androidx.compose.animation.shrinkVertically(),
                        ) { NewMessagesLine(unreadRows.size) }
                    }
                    Box(
                        Modifier
                            .then(
                                if (!isRevealed) Modifier
                                else Modifier.testTag(CHAT_REVEALED_TAG).drawBehind {
                                    val a = REVEAL_ALPHA * revealGlow.value
                                    if (a > 0f) drawRoundRect(revealTint.copy(alpha = a), cornerRadius = androidx.compose.ui.geometry.CornerRadius(Radii.sm.toPx()))
                                },
                            )
                            .then(
                                if (findTint == null) Modifier
                                else Modifier.background(findTint, RoundedCornerShape(Radii.sm)).padding(horizontal = Space.sm),
                            ),
                    ) {
                        val run = toolRuns[i]
                        when {
                            run != null -> ToolRunGroup(run.tools, active = working && i + run.span - 1 == timelineItems.lastIndex)
                            i in foldedRows -> Unit
                            else -> TimelineItemRow(
                                item = item,
                                agentName = dev.supermux.ui.accounts.agentDisplayName(session.agent),
                                media = actions.media,
                                onOpenFile = rowOpenFile,
                                highDetail = highDetail,
                                onOpenWalkthrough = rowOpenWalkthrough,
                                subagentUi = subagentUi,
                                canOpenChat = canOpenChat,
                                endCouncil = rowEndCouncil,
                            )
                        }
                    }
                    }
                }
                // Card #76: what the agent is writing right now, keyed like the stored rows that replace it.
                items(liveRows, key = ::liveRowKey) { row ->
                    if (row.thinking) LiveThinkingRow(row, folded = liveRows.any { !it.thinking })
                    else LiveReplyRow(row, reveals.of(row.stream), rowOpenFile)
                }
                // Running background tasks live in the strip over the composer (with the running
                // subagents), not as chips in the transcript: one place for "still going".
                if (showStatusRows) {
                    if (working && agent != null) {
                        item(key = "__working__") {
                            WorkingIndicator(
                                agent = agent,
                                onStop = actions.interrupt,
                                detailLow = hideTools,
                                toolCount = if (hideTools) toolCountSinceTurn() else 0,
                            )
                        }
                    } else if (sending) {
                        item(key = "__sending__") { SendingIndicator(onStop = actions.interrupt) }
                    } else if (agent != null && agent.agentsRunning > 0) {
                        item(key = "__agents_working__") { AgentsWorkingIndicator(agent.agentsRunning) }
                    } else if (agent?.waiting == true) {
                        item(key = "__waiting__") { WaitingIndicator(agent.bgOpen) }
                    }
                }
            }
            }
            }
        }

        val starters: @Composable () -> Unit = {
            Column(
                modifier = Modifier.fillMaxSize().padding(Space.xl),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Space.md),
            ) {
                Spacer(Modifier.height(36.dp))
                Icon(
                    Icons.Filled.AutoAwesome,
                    contentDescription = null,
                    tint = cs.primary,
                    modifier = Modifier.size(32.dp),
                )
                Text(
                    localized(Str.composer_start_conversation),
                    style = MaterialTheme.typography.titleMedium,
                    color = cs.onSurface,
                )
                listOf(
                    localized(Str.composer_starter_state),
                    localized(Str.composer_starter_tests),
                    localized(Str.composer_starter_summarize),
                )
                    .forEachIndexed { i, prompt ->
                        Surface(
                            onClick = {
                                haptic.perform(HapticKind.Confirm)
                                actions.send(prompt, emptyList())
                            },
                            shape = RoundedCornerShape(Radii.md),
                            color = cs.surfaceContainer,
                            modifier = Modifier.fillMaxWidth().testTag("chat_starter_$i"),
                        ) {
                            Text(
                                prompt,
                                style = MaterialTheme.typography.bodyMedium,
                                color = cs.onSurface,
                                modifier = Modifier.padding(horizontal = Space.md, vertical = Space.md),
                            )
                        }
                    }
            }
        }

        viewerKey?.let { key ->
            androidx.compose.runtime.CompositionLocalProvider(LocalChatSessionId provides session.id) {
            ChatMediaViewer(
                items = mediaItems,
                startKey = viewer.current ?: key,
                resolve = { item -> chatMediaHandle(item, actions.media, markdownFiles, platform.files::probeMime) },
                onDismiss = {
                    viewerKey = null
                    viewer.current = null
                },
                caption = { item ->
                    mediaEntries[item.entryId]?.let { mediaCaption(it, mediaAgentName, Clock.System.now().toEpochMilliseconds()) }
                },
                onCurrentChange = { viewer.current = it },
            )
            }
        }

        // Body: transcript + composer.
        Box(Modifier.fillMaxWidth().weight(1f)) {
            run {
                // Docked composer under the transcript on every host; a tap on the transcript drops focus.
                // A tap while the chrome is tucked away brings it back (the reading-app convention).
                Column(Modifier.testTag("chat_body").pointerInput(chrome) { detectTapGestures(onTap = { focusManager.clearFocus(); chrome.show() }) }) {
                    Box(Modifier.fillMaxWidth().weight(1f).nestedScroll(chrome.connection), contentAlignment = Alignment.TopCenter) {
                        if (emptySession) starters() else transcript()
                        // Fade, not a rule: a short scrim of the panel's own background so a
                        // message scrolling up dissolves into the header. Non-interactive.
                        EdgeFade(cs.chatBackground, Modifier.align(Alignment.TopCenter))
                        if (find.open) {
                            ChatFindBar(
                                find = find,
                                matchCount = findMatches.size,
                                onOlder = {
                                    if (findMatches.isNotEmpty()) {
                                        find.current = if (find.current <= 0) findMatches.lastIndex else find.current - 1
                                    }
                                },
                                onNewer = {
                                    if (findMatches.isNotEmpty()) find.current = (find.current + 1) % findMatches.size
                                },
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(Space.sm)
                                    .widthIn(max = 440.dp)
                                    .fillMaxWidth(),
                            )
                        }
                        if (!emptySession) {
                            JumpToBottomButton(
                                newCount = if (opened.seen) 0 else unreadRows.size,
                                scroll = scroll,
                                listState = listState,
                                onJumped = { chrome.show() },
                                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = Space.md),
                            )
                        }
                    }
                    WalkthroughUnreadChip(state, onOpenWalkthrough, Modifier.align(Alignment.CenterHorizontally))
                    // Card #121: offline or reconnecting, just above the composer.
                    dev.supermux.ui.shell.ConnectionStrip(inChat = true)
                    // A pointer host can still raise a soft keyboard (a tablet with a mouse, DeX
                    // with the phone as touchpad), so the composer clears it here too; the inset
                    // is zero on a desktop, where this is the layout it always was.
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .collapseVertically({ chromeFraction }, slideUp = false)
                            .onFocusChanged { composerFocused = it.hasFocus }
                            .testTag("chat_composer_dock")
                            .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        Column(
                            Modifier
                                .widthIn(max = CONTENT_MAX_WIDTH)
                                .padding(start = Space.lg, end = Space.lg, bottom = Space.sm),
                        ) {
                            androidx.compose.runtime.CompositionLocalProvider(LocalCouncilActivity provides state.councilActivity) {
                                CouncilStrips(
                                    cards = remember(timelineItems) { timelineItems.filterIsInstance<TimelineItem.CouncilCard>() },
                                    onOpenFile = onOpenFile,
                                    endCouncil = actions.endCouncil,
                                )
                            }
                            RunningStrip(
                                subagents = subagents,
                                bgTasks = state.bgTasks,
                                onOpenSubagent = openSubagentCard,
                                activity = activity,
                                agent = session.agent,
                            )
                            RequestCards(
                                requests = state.requests,
                                closed = state.closedRequests,
                                disabledIds = pendingRespondIds,
                                onRespond = { requestId, answer ->
                                    pendingRespondIds = pendingRespondIds + requestId
                                    actions.respondRequest(requestId, answer)
                                },
                                modifier = Modifier.padding(bottom = Space.sm),
                            )
                            // #92: docked above the composer while every account waits for its reset.
                            session.limitWait?.let { wait ->
                                LimitWaitStrip(
                                    wait = wait,
                                    onCancel = { scope.launch { actions.cancelLimitWait() } },
                                    onResumeNow = { scope.launch { actions.resumeLimitWait() } },
                                )
                            }
                            composer()
                        }
                    }
                }
}
        }
    }
}

@Composable
private fun WalkthroughUnreadChip(
    state: ChatState,
    onOpenWalkthrough: (String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (state.walkthroughUnread <= 0) return
    TextButton(
        onClick = { onOpenWalkthrough(state.walkthroughUnreadStepId) },
        modifier = modifier.testTag("walkthrough_unread_chip"),
    ) {
        Text(localizedPlural(Plurals.composer_walkthrough_unread, state.walkthroughUnread, state.walkthroughUnread))
    }
}

/**
 * Round "jump to the latest" button floated over the bottom of the transcript. It only appears once
 * the reader has scrolled well away from the end — more than about a screen, or two whole rows below
 * the viewport — so the ordinary small drift of reading the last reply never summons it.
 */
@Composable
private fun JumpToBottomButton(
    /** Card #121: the messages that were new when the chat opened; shown on the button while there are any. */
    newCount: Int,
    scroll: TranscriptScroll,
    listState: androidx.compose.foundation.lazy.LazyListState,
    onJumped: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val haptic = rememberHaptics()
    val visible by remember(listState) {
        derivedStateOf {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull() ?: return@derivedStateOf false
            if (!listState.canScrollForward) return@derivedStateOf false
            val viewport = info.viewportEndOffset - info.viewportStartOffset
            val below = last.offset + last.size - info.viewportEndOffset
            last.index < info.totalItemsCount - 2 || below > viewport
        }
    }
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn() + scaleIn(initialScale = 0.8f),
        exit = fadeOut() + scaleOut(targetScale = 0.8f),
        modifier = modifier,
    ) {
        Box {
        Surface(
            onClick = {
                haptic.perform(HapticKind.Confirm)
                scope.launch {
                    val lastIndex = listState.layoutInfo.totalItemsCount - 1
                    if (lastIndex < 0) return@launch
                    scroll.jump {
                        animateScrollToItem(lastIndex)
                        // The last row may be taller than the viewport: settle on its end, not its top.
                        scrollBy(100_000f)
                    }
                    onJumped()
                }
            },
            // A crisp disc with a hairline rim and a low shadow: a heavy default-black shadow on a
            // near-background fill read as a muddy grey smudge in light mode.
            shape = CircleShape,
            color = cs.surface,
            contentColor = cs.onSurfaceVariant,
            border = BorderStroke(1.dp, cs.outlineVariant),
            shadowElevation = 2.dp,
            modifier = Modifier
                .size(36.dp)
                .testTag("chat_jump_to_bottom"),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.KeyboardArrowDown, contentDescription = localized(Str.composer_scroll_to_bottom), modifier = Modifier.size(22.dp))
            }
        }
        if (newCount > 0) {
            Text(
                newCount.toString(),
                color = cs.onPrimary,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = 6.dp, y = (-6).dp)
                    .background(cs.primary, RoundedCornerShape(9.dp))
                    .padding(horizontal = 6.dp)
                    .testTag("chat_jump_new_count"),
            )
        }
        }
    }
}

/** Card #121: the line above a chat's first unread message when it opened. */
@Composable
private fun NewMessagesLine(count: Int) {
    val cs = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(vertical = Space.sm).testTag("chat_new_messages_line"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f).height(1.dp).background(cs.primary.copy(alpha = 0.45f)))
        Text(
            localizedPlural(Plurals.chat_new_messages, count, count),
            color = cs.primary,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = Space.md),
        )
        Box(Modifier.weight(1f).height(1.dp).background(cs.primary.copy(alpha = 0.45f)))
    }
}

/**
 * Card #121: the rows of [items] that are new since [mark]: the agent's messages newer than it. The user's own
 * messages and unsent local copies never count. Empty when [mark] is null.
 */
internal fun unreadRowIndices(items: List<TimelineItem>, mark: String?): List<Int> {
    if (mark.isNullOrEmpty()) return emptyList()
    return items.indices.filter { i ->
        val e = (items[i] as? TimelineItem.Msg)?.entry ?: return@filter false
        e.direction == "outbound" && !e.id.startsWith("local-") && e.ts > mark
    }
}

/** Epoch millis without `java.time` — `:ui` commonMain has to compile for iOS too. */
private fun nowMs(): Long = Clock.System.now().toEpochMilliseconds()

/**
 * Live "working… · Ns" indicator pinned to the bottom of the transcript (iOS workingIndicator
 * parity): a mono phase label + elapsed duration, and a Stop capsule that interrupts the agent.
 * Ticks every 1s, recomputing elapsed from `agent.workingSince` (epoch-ms).
 */
@Composable
private fun WorkingIndicator(
    agent: AgentStatus,
    onStop: () -> Unit,
    detailLow: Boolean = false,
    toolCount: Int = 0,
) {
    val cs = MaterialTheme.colorScheme
    var now by remember { mutableLongStateOf(nowMs()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            now = nowMs()
        }
    }
    val elapsed = agent.workingSince?.let { ((now - it).coerceAtLeast(0)) / 1000 }
    val durationLabel = elapsed?.let { localizedDuration(it) } ?: ""
    // Medium: platform baseline (working/thinking + tool). Low: shared enrichment with tool count.
    val label = if (detailLow) {
        localizedLowWorkingStatus(
            baseLabel = localizedWorkingBase(agent.detail),
            detail = agent.detail,
            tool = agent.tool,
            toolCount = toolCount,
            durationLabel = durationLabel,
        )
    } else {
        val base = localizedWorkingBase(agent.detail) +
            (agent.tool?.takeIf { agent.detail == "running" }?.let { " · $it" } ?: "")
        base + (if (durationLabel.isNotEmpty()) " · $durationLabel" else "")
    }
    StatusRow(label = label, color = cs.primary, stopTag = "working_stop", onStop = onStop)
}

/**
 * Client-local "sending" indicator shown between the user tapping Send and the first `agent_state`
 * frame arriving. No timer; same Stop capsule so the user can cancel immediately after sending.
 */
@Composable
private fun SendingIndicator(onStop: () -> Unit) {
    StatusRow(
        label = localized(Str.composer_status_sending),
        color = MaterialTheme.colorScheme.primary,
        stopTag = "sending_stop",
        onStop = onStop,
    )
}

/**
 * "waiting · N background tasks" — the turn is over but the harness will wake the agent when its
 * background tasks finish. Amber = attention-not-error; no Stop (the agent is idle).
 */
@Composable
private fun WaitingIndicator(bgOpen: Int) {
    StatusRow(
        label = localizedPlural(Plurals.composer_status_waiting_tasks, bgOpen, bgOpen),
        color = LocalSemantics.current.warning,
        stopTag = null,
        onStop = {},
    )
}

private fun agentsWorkingLabel(n: Int): String = localizedPlural(Plurals.composer_status_agents_working, n, n)

/**
 * What a working session is doing, from its agent_state detail: "starting" while a session that was not up is being
 * woken (card #75), "working" while it runs a tool, else "thinking".
 */
private fun localizedWorkingBase(detail: String?): String = when (detail) {
    "starting" -> localized(Str.composer_status_starting)
    "running" -> localized(Str.composer_status_working)
    else -> localized(Str.composer_status_thinking)
}

/** Low-detail working status: [baseLabel] + the running tool + the tool count + [durationLabel], joined with " · ". */
private fun localizedLowWorkingStatus(
    baseLabel: String,
    detail: String?,
    tool: String?,
    toolCount: Int,
    durationLabel: String,
): String {
    val parts = mutableListOf(baseLabel)
    if (detail == "running" && !tool.isNullOrBlank()) parts.add(tool)
    if (toolCount > 0) parts.add(localizedPlural(Plurals.composer_status_tools, toolCount, toolCount))
    if (durationLabel.isNotEmpty()) parts.add(durationLabel)
    return parts.joinToString(" · ")
}

/** Elapsed time in its two largest units ("5 seconds", "3 minutes 5 seconds", "1 hour 2 minutes"). */
private fun localizedDuration(totalSeconds: Long): String {
    val s = maxOf(0L, totalSeconds)
    val days = (s / 86400).toInt()
    val hours = ((s % 86400) / 3600).toInt()
    val minutes = ((s % 3600) / 60).toInt()
    val seconds = (s % 60).toInt()
    val d = localizedPlural(Plurals.composer_duration_days, days, days)
    val h = localizedPlural(Plurals.composer_duration_hours, hours, hours)
    val m = localizedPlural(Plurals.composer_duration_minutes, minutes, minutes)
    val sec = localizedPlural(Plurals.composer_duration_seconds, seconds, seconds)
    return when {
        days > 0 -> if (hours > 0) "$d $h" else d
        hours > 0 -> if (minutes > 0) "$h $m" else h
        minutes > 0 -> if (seconds > 0) "$m $sec" else m
        else -> sec
    }
}

/**
 * The parent's turn is over but agents it started are still running: the session is working.
 * No Stop here — each agent stops from its lane in the running strip.
 */
@Composable
private fun AgentsWorkingIndicator(agentsRunning: Int) {
    StatusRow(
        label = localized(Str.composer_status_ellipsis, agentsWorkingLabel(agentsRunning)),
        color = MaterialTheme.colorScheme.primary,
        stopTag = null,
        onStop = {},
    )
}

/** Minimal live status: mono label + optional compact stop capsule — no gutter pulse dots. */
@Composable
private fun StatusRow(label: String, color: androidx.compose.ui.graphics.Color, stopTag: String?, onStop: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val haptic = rememberHaptics()
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = Space.sm, bottom = Space.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label, fontFamily = MonoFontFamily, fontSize = 12.sp, color = color)
        if (stopTag != null) {
            Spacer(Modifier.width(Space.sm))
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(Radii.sm))
                    .clickable { haptic.perform(HapticKind.Tick); onStop() }
                    .testTag(stopTag)
                    .padding(horizontal = Space.sm, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    Icons.Filled.Square,
                    contentDescription = localized(Str.composer_stop),
                    tint = cs.error,
                    modifier = Modifier.size(10.dp),
                )
                Text(localized(Str.composer_status_stop), fontFamily = MonoFontFamily, fontSize = 11.sp, color = cs.error)
            }
        }
    }
}

/** Where a reader is in one session's transcript, kept for a rebuilt [ChatPanel] (`rememberRetained`, #89). */
internal class TranscriptPlace {
    var index = 0
    var offset = 0
    /** Rows already shown; -1 before the first content, which jumps to the end. */
    var rows by mutableIntStateOf(-1)
    var autoFollow by mutableStateOf(true)
    /** Card #121: the read mark the chat was last opened with; a different one is a new opening. */
    var openMark: String? = null
}

/** Card #121: how long the "N new messages" line stays once every new message has been on screen. */
private const val NEW_LINE_SEEN_MS = 2_000L

/**
 * Card #121: one opening of a chat: the read mark it opened with, whether it is placed afresh ([reopened]: at its
 * first unread message or its end) or keeps a rebuilt panel's place, and whether its new messages were [seen].
 */
private class ChatOpening(mark: String?, reopened: Boolean) {
    var mark by mutableStateOf(mark)
    var reopened by mutableStateOf(reopened)
    /** The follow effect has yet to place this opening. */
    var placing by mutableStateOf(true)
    var seen by mutableStateOf(false)
    private var wasOnScreen = true

    /** True once, when a kept-alive panel comes back on screen. */
    fun track(onScreen: Boolean): Boolean {
        val back = onScreen && !wasOnScreen
        wasOnScreen = onScreen
        return back
    }

    fun restart(mark: String?, lastOpenMark: String?) {
        this.mark = mark
        reopened = mark != lastOpenMark
        placing = true
        seen = false
    }
}

/** One session's open media viewer, kept for a rebuilt [ChatPanel] (`rememberRetained`, #89). */
private class MediaViewerPlace {
    /** The item the viewer was opened on; null when it is closed. */
    var open by mutableStateOf<String?>(null)
    /** The item on screen as the user pages, where a rebuilt viewer starts. Read once, so not observed. */
    var current: String? = null
}

/** One session's open subagent cards and the replies seen, kept for a rebuilt [ChatPanel] (`rememberRetained`, #89). */
private class SubagentCards {
    var open by mutableStateOf(setOf<String>())
    var seen by mutableStateOf(mapOf<String, Int>())
}

/** Where a [ChatSearchHost.reveal] landed: a new mark each time, so revealing the same message again tints it again. */
private class RevealMark(val messageId: String)

/** The revealed message's tint: how strong, how long it holds, how long it fades. */
private const val REVEAL_ALPHA = 0.16f
private const val REVEAL_HOLD_MS = 900L
private const val REVEAL_FADE_MS = 1_200

/**
 * A lazy list's content padding: [top], [side] left and right, and a [bottom] that follows the chrome's slide. A lazy list asks for its padding
 * as it measures, so [bottom] is read in the layout phase and an animation drives it without recomposing the list.
 */
private class ChromeFollowingPadding(
    private val top: androidx.compose.ui.unit.Dp,
    private val side: androidx.compose.ui.unit.Dp,
    private val bottom: () -> androidx.compose.ui.unit.Dp,
) : PaddingValues {
    override fun calculateLeftPadding(layoutDirection: androidx.compose.ui.unit.LayoutDirection) = side
    override fun calculateTopPadding() = top
    override fun calculateRightPadding(layoutDirection: androidx.compose.ui.unit.LayoutDirection) = side
    override fun calculateBottomPadding() = bottom()
}

/** [f] as one lambda for the life of this composition, which calls the latest [f]: a caller's new lambda recomposes nothing. */
@Composable
private fun <T> rememberLatest(f: (T) -> Unit): (T) -> Unit {
    val current by rememberUpdatedState(f)
    return remember { { t: T -> current(t) } }
}

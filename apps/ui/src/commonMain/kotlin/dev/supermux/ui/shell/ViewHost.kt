// Cluster G7: ONE view host for both apps.
//
// Desktop's `shell/ViewHost.kt` is the base — every view kind, the three editor modes, the
// walkthrough / LSP / review wiring — re-expressed over the [ShellActions] holder (G1) so it names
// no store. Android's `workspace/AndroidViewHost.kt` is folded in as the Compact/Touch branch: the
// only thing it did differently was the CHAT view's chrome (a phone pane has none, a tablet pane
// has its own [ChatViewHeader]), which is now
// [ChatHeaderMode]. Everything Android lacked — walkthrough state, the review endpoints, the
// per-session LSP routing, the `display` pending hint — it gains by adoption.
//
// Removed: Android's `previewModes` read. `WorkspaceSession.previewModes` is written only by
// desktop's file TAB (the tab owns the markdown-preview toggle); Android's tab strip has no such
// affordance, so `session.previewModes[path]` there was permanently false — a slot nothing writes.
// The shared host takes desktop's [previewModeFor] lambda, which Android simply does not pass.
package dev.supermux.ui.shell

import dev.supermux.net.BlobText
import dev.supermux.ui.editor.scmDiffTab
import dev.supermux.ui.editor.ScmDiffTab
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import dev.supermux.ui.editor.ScmGroup
import dev.supermux.ui.editor.SourceControlPane
import dev.supermux.ui.editor.SourceControlState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.runtime.CompositionLocalProvider
import dev.supermux.ui.browser.trackClickModifiers
import dev.supermux.fs.hostJoin
import dev.supermux.ui.editor.repoPath
import dev.supermux.ui.isAbsoluteEditorPath
import dev.supermux.ui.terminal.LocalTerminalFindKey
import dev.supermux.ui.terminal.LocalTerminalTitleSink
import dev.supermux.ui.terminal.TerminalTitles
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import dev.supermux.net.ProxyDto
import dev.supermux.net.TerminalClient
import dev.supermux.proto.SessionInfo
import dev.supermux.proto.ViewDto
import dev.supermux.proto.chatSessionId
import dev.supermux.proto.stateString
import dev.supermux.fs.inferHomeDir
import dev.supermux.ui.FilePathRef
import dev.supermux.ui.TestIds
import dev.supermux.ui.adaptive.LocalPointerAvailable
import dev.supermux.ui.adaptive.LocalWindowWidthClass
import dev.supermux.ui.adaptive.WindowWidthClass
import dev.supermux.ui.chat.ChatActions
import dev.supermux.ui.chat.collapseVertically
import dev.supermux.ui.chat.ChatPanel
import dev.supermux.ui.chat.LocalMarkdownFiles
import dev.supermux.ui.chat.MarkdownFiles
import dev.supermux.ui.chat.ChatState
import dev.supermux.ui.chat.ComposerExternalAttach
import dev.supermux.ui.chat.ComposerExternalDictate
import dev.supermux.ui.display.DisplayPanel
import dev.supermux.ui.editor.DiffPane
import dev.supermux.ui.editor.DiffState
import dev.supermux.ui.editor.DocumentStore
import dev.supermux.ui.editor.ExplorerPane
import dev.supermux.ui.files.TreeViewEdits
import dev.supermux.ui.files.TreeViewStates
import dev.supermux.ui.files.editorAbsolutePath
import dev.supermux.ui.files.fileNotFoundNotice
import dev.supermux.ui.files.parentOf
import dev.supermux.ui.files.tappedFileMissing
import dev.supermux.fs.FileSystemService
import dev.supermux.ui.editor.FilePane
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.platform.LocalPlatform
import dev.supermux.ui.prefs.EDITOR_FONT_DEFAULT
import dev.supermux.ui.prefs.EDITOR_LINE_WRAP_DEFAULT
import dev.supermux.ui.prefs.LocalUiPrefs
import dev.supermux.ui.retain.rememberRetained
import dev.supermux.ui.theme.MonoFontFamily
import dev.supermux.ui.theme.Space
import dev.supermux.ui.toEditorPath
import kotlinx.coroutines.launch
import dev.supermux.ui.i18n.localized

/** Journey + desktop-parity tags for the workspace chat pane. */
object WorkspaceChatPaneTestIds {
    const val CHAT_VIEW = TestIds.CHAT_VIEW
    const val VIEW_CHAT = "view_chat"
}

/**
 * How a `chat` view carries its identity/actions chrome.
 *
 * Not a platform switch — a SHAPE switch, and both hosts can ask for any of the three:
 *  - [PANEL] — the chat panel's own one-line header, with the links + overflow SLOTS filled by
 *    [SessionLinksMenu] / [OverflowMenu]. Desktop's shape.
 *  - [BAR] — a separate [ChatViewHeader] above a header-less panel. Android's tablet-workspace
 *    shape.
 *  - [NONE] — no chrome at all: the host above draws it (Android's phone tab strip, whose trailing
 *    slot holds [PhoneTabChatOverflow]).
 */
enum class ChatHeaderMode { PANEL, BAR, NONE }

/**
 * The shape a host gets when it does not ask for one: the panel's own (desktop) header on every
 * device and width. The header itself sheds its least important parts as it narrows.
 */
@Composable
fun defaultChatHeaderMode(): ChatHeaderMode = ChatHeaderMode.PANEL

/**
 * Draw one view's body.
 *
 * Only the ACTIVE view of each group reaches here — PaneHost composes nothing else. That is
 * load-bearing, not an optimization: a terminal renders and an editor pane borrows its document's
 * view only while shown. Do not compose an inactive tab.
 *
 * An unknown kind draws a hint rather than throwing. A future view kind must degrade to "this
 * client does not draw that yet".
 *
 * Terminals are mounted through `Platform.terminalView()` (cluster G1) rather than by naming an
 * engine here. [workspaceTerminalContent] is a test seam: a SwingPanel/AndroidView cannot be hosted
 * under runComposeUiTest, so UI tests inject a pure-Compose stand-in. Production always uses the
 * default, which is the platform's own engine.
 *
 * The kind `editor` is not one pane but three (spec §7.2), chosen by its view state's `mode`:
 * `tree` draws the explorer, `file` draws ONE document, `diff` draws the diff. An absent or unknown
 * mode draws the tree, which is what an `editor` view has always drawn — an old row must keep
 * working.
 */
@Composable
fun ViewHost(
    view: ViewDto,
    workspaceId: String,
    workdir: String,
    actions: ShellActions,
    drafts: SnapshotStateMap<String, String>,
    modifier: Modifier = Modifier,
    /**
     * The WORKSPACE's open documents. One store for the whole workspace is the point of the
     * split: two `file` panes on one path are two views of one buffer, so a split shows the same
     * unsaved text on both sides and a drag between groups cannot lose an edit.
     */
    documents: DocumentStore? = null,
    /**
     * The WORKSPACE's Files-pane view states, one per view id. Held by the workspace (next to
     * [documents]) so a Files pane's open folders survive a drag/split/re-tab. Null → a holder
     * scoped to this host (correct, just forgetful across remounts).
     */
    treeStates: TreeViewStates? = null,
    /** Workdir-relative path of the workspace's active `file` view — the Files tree highlights it. */
    activeFilePath: String? = null,
    /**
     * "Open this workdir-relative path" — from the explorer, from a search result, from a file
     * path tapped in a chat transcript. The workspace decides which group it lands in.
     */
    onOpenFile: (path: String, line: Int?, endLine: Int?) -> Unit = { _, _, _ -> },
    /**
     * #72: open a Source Control file's diff (repo, path, the blob it is compared from; null: HEAD's) as a tab next to
     * the chat, as VS Code does. Null (a phone: no panes): the diff opens inside the Source Control pane.
     */
    onOpenScmDiff: ((tab: ScmDiffTab, keep: Boolean) -> Unit)? = null,
    /**
     * A Files pane renamed (`old → new`) or deleted (`old → null`) an entry; ABSOLUTE host paths.
     * The workspace retargets or flags the file tabs open under it (WorkspaceSession.applyEntryMoved).
     */
    onEntryMoved: (oldAbsolutePath: String, newAbsolutePath: String?) -> Unit = { _, _ -> },
    /** Reveal/create the singleton Changes pane and switch it into walkthrough mode. */
    onOpenWalkthrough: (sessionId: String, stepId: String?) -> Unit = { _, _ -> },
    /** Reveal/create the singleton Changes pane (#72: the composer footer's git sign). */
    onOpenChanges: (() -> Unit)? = null,
    /** Session whose walkthrough the singleton Changes pane currently presents. */
    walkthroughSessionId: String? = null,
    onWalkthroughClosed: () -> Unit = {},
    /** Markdown preview per view id — the file's TAB owns the toggle, so the state is hoisted. A
     *  host whose tabs have no preview affordance leaves this at the default. */
    previewModeFor: (String) -> Boolean = { false },
    /** Close THIS view — the diff pane's close button is a tab close, not a mode toggle. */
    onCloseView: () -> Unit = {},
    /**
     * Workspace primary session — used only for LSP + review (still session-keyed in this phase).
     * A workspace with no chat view passes null and the editor says so.
     */
    primarySessionId: String? = null,
    /** After continue-in-new-conversation — select the new chat session. */
    onSelectSession: (String) -> Unit = {},
    /** Which chat chrome this host wants; see [ChatHeaderMode]. */
    chatHeaderMode: ChatHeaderMode = defaultChatHeaderMode(),
    /** What the chat panel READS, per session id. A host with a store passes its own builder. */
    chatState: @Composable (sessionId: String) -> ChatState = { ChatState() },
    /** What the chat panel DOES, per session. A host with a store passes its own builder. */
    chatActions: @Composable (session: SessionInfo) -> ChatActions = { ChatActions() },
    workspaceTerminalContent: @Composable (connect: () -> TerminalClient, modifier: Modifier) -> Unit =
        { connect, mod ->
            LocalPlatform.current.terminalView()
                .TerminalView(connect = connect, modifier = mod, active = true, onExit = null)
        },
    /** Off-by-default headless hook (SM_LINKS_MENU): the session whose links menu to force-open. */
    forceLinksMenuFor: String? = null,
    onForceLinksMenuConsumed: () -> Unit = {},
    /**
     * One-shot composer requests, each addressed to ONE session so only that session's chat view
     * consumes it: `SM_CHAT_ATTACH`, `SM_DICTATE`, and — the one that is NOT a test hook — Edit ▸
     * Paste image in the native menu bar, which targets the SELECTED session.
     */
    externalAttach: Pair<String, ComposerExternalAttach>? = null,
    onExternalAttachConsumed: () -> Unit = {},
    externalDictate: Pair<String, ComposerExternalDictate>? = null,
    onExternalDictateConsumed: () -> Unit = {},
    /** The chat whose composer takes the cursor once (#134). */
    focusComposerFor: String? = null,
    onComposerFocusConsumed: () -> Unit = {},
    pasteImageFor: String? = null,
    pasteImageRequestNonce: Long = 0L,
    onPasteImageRequestConsumed: () -> Unit = {},
) {
    when (view.kind) {
        "chat" -> {
            val sessionId = view.chatSessionId()
            if (sessionId == null) UnknownViewHint(view.kind, modifier)
            else {
                // Its links go through the workspace (#105), with the modifiers of the press that clicked them.
                val links = dev.supermux.ui.browser.LocalLinkOpener.current
                val clicks = remember { dev.supermux.ui.browser.ClickModifiers() }
                val openLink = remember(links, view.id) { links?.let { o -> { url: String -> o.open(url, view.id, clicks.modified) } } }
                CompositionLocalProvider(dev.supermux.ui.browser.LocalOpenLink provides openLink) {
                    ChatViewPane(
                        actions = actions,
                        sessionId = sessionId,
                        workdir = workdir,
                        drafts = drafts,
                        headerMode = chatHeaderMode,
                        chatState = chatState,
                        chatActions = chatActions,
                        onSelectSession = onSelectSession,
                        onOpenFile = onOpenFile,
                        onOpenWalkthrough = { stepId -> onOpenWalkthrough(sessionId, stepId) },
                        onOpenChanges = onOpenChanges,
                        forceLinksMenu = forceLinksMenuFor == sessionId,
                        onForceLinksMenuConsumed = onForceLinksMenuConsumed,
                        externalAttach = externalAttach?.takeIf { it.first == sessionId }?.second,
                        onExternalAttachConsumed = onExternalAttachConsumed,
                        externalDictate = externalDictate?.takeIf { it.first == sessionId }?.second,
                        onExternalDictateConsumed = onExternalDictateConsumed,
                        focusComposer = focusComposerFor == sessionId,
                        onComposerFocusConsumed = onComposerFocusConsumed,
                        // Addressed to one session so a workspace showing two chats pastes into the
                        // selected one, not both.
                        pasteImageRequestNonce = if (pasteImageFor == sessionId) pasteImageRequestNonce else 0L,
                        onPasteImageRequestConsumed = onPasteImageRequestConsumed,
                        modifier = modifier.then(Modifier.trackClickModifiers(clicks)),
                    )
                }
            }
        }
        "terminal" -> {
            val scope = view.stateString("scope") ?: "workspace"
            val terminalId = view.stateString("terminalId") ?: "main"
            if (scope == "session") {
                val sessionId = view.stateString("sessionId")
                if (sessionId == null) UnknownViewHint(view.kind, modifier)
                else AgentTerminalForSession(actions, sessionId, terminalId, modifier)
            } else {
                key(workspaceId, terminalId) {
                    // The program's title goes to this view's TAB, which the pane strip draws. The
                    // terminal's name keeps its find bar through a rotation or a width change (#89).
                    val viewId = view.id
                    CompositionLocalProvider(
                        LocalTerminalTitleSink provides { title -> TerminalTitles.set(viewId, title) },
                        LocalTerminalFindKey provides "$workspaceId:$terminalId",
                    ) {
                        workspaceTerminalContent(
                            { actions.connectWorkspaceTerminal(workspaceId, terminalId).orFail(workspaceId) },
                            modifier.fillMaxSize().testTag("terminal-$workspaceId-$terminalId"),
                        )
                    }
                }
            }
        }
        "editor" -> {
            val path = view.stateString("path")
            // An absent or unrecognised mode is the tree — the behaviour every existing
            // `editor` row already has. Only a "file" WITH a path is a document pane.
            when (view.stateString("mode")) {
                "file" ->
                    if (path == null) UnknownViewHint(view.kind, modifier)
                    else FilePaneForWorkspace(
                        previewMode = previewModeFor(view.id),
                        actions = actions,
                        workspaceId = workspaceId,
                        workdir = workdir,
                        path = path,
                        documents = documents ?: rememberWorkspaceDocuments(actions, workspaceId),
                        // LSP is still keyed by session. A workspace with no chat view gets no code
                        // intelligence — say so rather than looking broken.
                        lspSessionId = primarySessionId,
                        onNavigate = { p, line -> onOpenFile(p, line, null) },
                        onOpenFile = onOpenFile,
                        modifier = modifier.testTag("editor-$workdir"),
                    )
                "diff" -> DiffPaneForWorkspace(
                    actions = actions,
                    documents = documents,
                    workspaceId = workspaceId,
                    viewId = view.id,
                    base = view.stateString("diffBase"),
                    lspSessionId = primarySessionId,
                    walkthroughSessionId = walkthroughSessionId,
                    onWalkthroughClosed = onWalkthroughClosed,
                    onClose = onCloseView,
                    onOpenFile = onOpenFile,
                    onOpenScmDiff = onOpenScmDiff,
                    onOpenChat = onSelectSession,
                    modifier = modifier.testTag("editor-$workdir"),
                )
                // #72: one Source Control file's diff, as a tab next to the chat.
                "scmdiff" -> DiffPaneForWorkspace(
                    actions = actions,
                    documents = documents,
                    workspaceId = workspaceId,
                    viewId = view.id,
                    base = "head",
                    lspSessionId = primarySessionId,
                    walkthroughSessionId = null,
                    onWalkthroughClosed = {},
                    onClose = onCloseView,
                    onOpenFile = onOpenFile,
                    file = ScmOpenFile(view.stateString("repo").orEmpty(), view.stateString("path").orEmpty(), view.stateString("base"), view.stateString("work")),
                    modifier = modifier.testTag("editor-$workdir"),
                )
                else -> ExplorerPaneForWorkspace(
                    actions = actions,
                    workspaceId = workspaceId,
                    viewId = view.id,
                    workdir = workdir,
                    treeStates = treeStates ?: remember(workspaceId) { TreeViewStates() },
                    activeRelativePath = activeFilePath,
                    onOpenFile = { p -> onOpenFile(p, null, null) },
                    onEntryMoved = onEntryMoved,
                    modifier = modifier.testTag("editor-$workdir"),
                )
            }
        }
        "display" -> {
            // Not `?: hint`: BOTH hosts mint a Display view with an EMPTY displayId (the stream is
            // started separately), and `stateString` hands that back as "". A blank id therefore
            // means "whatever is running here", not "a stream that has gone away".
            DisplayPanelForStream(actions, view.stateString("displayId").orEmpty(), "$workspaceId:${view.id}", modifier)
        }
        // A web page (#105): its view's state is the page, synced to every client.
        "browser" -> {
            // Desktop: the tab's page stays live while it's in the back ([BrowserTabKeeper]); elsewhere the pool parks it.
            val keeper = dev.supermux.ui.browser.LocalBrowserTabKeeper.current
            dev.supermux.ui.browser.BrowserAgentHooks.ui?.Shown(view.id)
            if (keeper != null) keeper.Show(view, workspaceId, actions.browser, modifier)
            else {
                // #191: a tab a session uses keeps running while a phone holds its pane out of sight.
                val held = dev.supermux.ui.browser.BrowserAgentHooks.ui?.holds(view.id) == true
                dev.supermux.ui.browser.BrowserPane(view, workspaceId, actions.browser, modifier, keepRunning = held, preload = held)
            }
        }
        else -> UnknownViewHint(view.kind, modifier)
    }
}

/**
 * Chat adapter. [headerMode] picks the chrome:
 *  - PANEL: the panel's own header, with the links/overflow slots filled.
 *  - BAR:   a [ChatViewHeader] above a header-less panel.
 *  - NONE:  a bare panel.
 */
@Composable
private fun ChatViewPane(
    actions: ShellActions,
    sessionId: String,
    workdir: String,
    drafts: SnapshotStateMap<String, String>,
    headerMode: ChatHeaderMode,
    chatState: @Composable (String) -> ChatState,
    chatActions: @Composable (SessionInfo) -> ChatActions,
    onSelectSession: (String) -> Unit,
    onOpenFile: (path: String, line: Int?, endLine: Int?) -> Unit,
    onOpenWalkthrough: (stepId: String?) -> Unit,
    onOpenChanges: (() -> Unit)?,
    forceLinksMenu: Boolean,
    onForceLinksMenuConsumed: () -> Unit,
    externalAttach: ComposerExternalAttach?,
    onExternalAttachConsumed: () -> Unit,
    externalDictate: ComposerExternalDictate?,
    onExternalDictateConsumed: () -> Unit,
    focusComposer: Boolean = false,
    onComposerFocusConsumed: () -> Unit = {},
    pasteImageRequestNonce: Long,
    onPasteImageRequestConsumed: () -> Unit,
    modifier: Modifier,
) {
    val sessions by actions.sessions.collectAsState()
    val finishJobs by actions.finishJobs.collectAsState()
    val session = sessions.firstOrNull { it.id == sessionId }
    if (session == null) {
        UnknownViewHint("chat", modifier)
        return
    }
    // A tap on a file path in the transcript opens a `file` pane.
    val tapFileSystem = actions.sessionFileSystem(sessionId)
    val openTappedPath = rememberOpenTappedPath(workdir, tapFileSystem, onOpenFile)
    val state = chatState(sessionId)
    val acts = chatActions(session)
    // Images an agent writes as host paths (`![](out/shot.png)`) read through this host; relative
    // ones resolve against the session's workdir.
    val markdownFiles = remember(tapFileSystem, workdir) {
        tapFileSystem?.let { fs -> MarkdownFiles(workdir.ifEmpty { null }) { abs -> fs.raw(abs) } }
    }

    if (headerMode == ChatHeaderMode.PANEL) {
        CompositionLocalProvider(LocalMarkdownFiles provides markdownFiles) {
            // #183: an Agent's chat carries its Channels panel (details, a room) beside it, or over it on a phone.
            dev.supermux.ui.channels.ChannelsChatFrame(
                sessionId = session.id,
                agentName = session.name,
                isAgent = session.role == "personal_assistant",
                agentSubtitle = listOf(session.agent.replaceFirstChar { it.uppercase() }, session.workdir).filter { it.isNotEmpty() }.joinToString(" · "), // i18n-ok: an agent kind and a path
                modifier = modifier.fillMaxSize(),
            ) { chatModifier ->
                ChatPanel(
                    session = session,
                    state = state,
                    actions = acts,
                    draft = drafts[sessionId] ?: "",
                    onDraftChange = { drafts[sessionId] = it },
                    modifier = chatModifier.testTag(WorkspaceChatPaneTestIds.VIEW_CHAT),
                    showHeader = true,
                    onOpenWalkthrough = onOpenWalkthrough,
                    onOpenChanges = onOpenChanges,
                    // Mute is the one session control this panel can perform without a dialog; rename/kill
                    // live in OverflowMenu (the header slot below), so they stay out of the slash menu here.
                    onRequestMute = { actions.setMute(sessionId, !(session.mute ?: false)) },
                    forceLinksMenu = forceLinksMenu,
                    onForceLinksMenuConsumed = onForceLinksMenuConsumed,
                    headerLinks = { proxies, force, onForceConsumed ->
                        SessionLinksMenu(
                            session = session,
                            proxies = proxies,
                            forceOpen = force,
                            onForceOpenConsumed = onForceConsumed,
                        )
                    },
                    headerActions = {
                        // A phone workspace's tab switcher lives here, Chrome-style, beside the ⋮.
                        LocalPhoneTabsButton.current?.let { PhoneTabCountButton(it) }
                        OverflowMenu(
                            session = session,
                            onRename = { name -> actions.rename(sessionId, name) },
                            onToggleMute = { muted -> actions.setMute(sessionId, muted) },
                            onKill = { actions.kill(sessionId) },
                            onContinue = { handoff ->
                                actions.continueConversation(
                                    session,
                                    handoff.message,
                                    handoff.agent,
                                    handoff.model,
                                    handoff.reasoningLevel,
                                )
                            },
                            loadContinueAgents = { actions.launcherAgents() },
                            loadContinueModels = { actions.launcherModels(it) },
                            loadContinueReasoning = { agent, model -> actions.launcherReasoning(agent, model) },
                            onContinued = onSelectSession,
                            showManagementRows = false,
                        )
                    },
                    externalAttach = externalAttach,
                    onExternalAttachConsumed = onExternalAttachConsumed,
                    externalDictate = externalDictate,
                    onExternalDictateConsumed = onExternalDictateConsumed,
                    focusComposer = focusComposer,
                    onComposerFocusConsumed = onComposerFocusConsumed,
                    pasteImageRequestNonce = pasteImageRequestNonce,
                    onPasteImageRequestConsumed = onPasteImageRequestConsumed,
                    onOpenFile = openTappedPath,
                )
            }
        }
        return
    }

    // ── Touch branches: the panel draws no header of its own ──────────────────────────────────
    // The panel's scroll-to-hide on a short view; the BAR shape tucks its own header away with it.
    var chromeHidden by remember(sessionId) { mutableStateOf(false) }
    val body: @Composable (Modifier) -> Unit = { paneMod ->
        CompositionLocalProvider(LocalMarkdownFiles provides markdownFiles) {
            ChatPanel(
                session = session,
                state = state,
                actions = acts,
                draft = drafts[sessionId] ?: "",
                onDraftChange = { drafts[sessionId] = it },
                showHeader = false,
                onOpenWalkthrough = onOpenWalkthrough,
                onOpenChanges = onOpenChanges,
                onRequestMute = { actions.setMute(sessionId, !(session.mute ?: false)) },
                externalAttach = externalAttach,
                onExternalAttachConsumed = onExternalAttachConsumed,
                externalDictate = externalDictate,
                onExternalDictateConsumed = onExternalDictateConsumed,
                focusComposer = focusComposer,
                onComposerFocusConsumed = onComposerFocusConsumed,
                pasteImageRequestNonce = pasteImageRequestNonce,
                onPasteImageRequestConsumed = onPasteImageRequestConsumed,
                onOpenFile = openTappedPath,
                onChromeHiddenChange = { chromeHidden = it },
                modifier = paneMod.fillMaxSize().testTag(WorkspaceChatPaneTestIds.VIEW_CHAT),
            )
        }
    }
    if (headerMode == ChatHeaderMode.NONE) {
        Box(modifier.fillMaxSize().testTag(WorkspaceChatPaneTestIds.CHAT_VIEW)) { body(Modifier) }
        return
    }

    var sessionLinks by remember(sessionId) { mutableStateOf<List<ProxyDto>>(emptyList()) }
    // Load-on-open through the panel's OWN holder, so the bar and the panel header cannot disagree
    // about which proxies a session has.
    LaunchedEffect(sessionId, session.name, acts) { sessionLinks = acts.loadProxies() }
    val gitOp = rememberGitOpRunner(sessionId, actions)
    val headerFraction by animateFloatAsState(
        targetValue = if (chromeHidden) 0f else 1f,
        animationSpec = tween(200),
        label = "chatBarHeader", // i18n-ok: animation label
    )
    Column(modifier.fillMaxSize().testTag(WorkspaceChatPaneTestIds.CHAT_VIEW)) {
        ChatViewHeader(
            modifier = Modifier.collapseVertically({ headerFraction }, slideUp = true),
            session = session,
            working = state.agent?.busy == true,
            sessionLinks = sessionLinks,
            onGitOp = gitOp,
            onRename = { name -> actions.rename(sessionId, name) },
            onToggleMute = { muted -> actions.setMute(sessionId, muted) },
            onKill = { actions.kill(sessionId) },
            onContinue = { handoff ->
                actions.continueConversation(
                    session,
                    handoff.message,
                    handoff.agent,
                    handoff.model,
                    handoff.reasoningLevel,
                )
            },
            loadContinueAgents = { actions.launcherAgents() },
            loadContinueModels = { actions.launcherModels(it) },
            loadContinueReasoning = { agent, model -> actions.launcherReasoning(agent, model) },
            onContinued = onSelectSession,
        )
        Box(Modifier.weight(1f).fillMaxSize()) { body(Modifier) }
    }
}

/**
 * [id] when a live session actually carries it, else null.
 *
 * Desktop resolved every session-keyed pane parameter off the store's own list before handing it
 * down; the holder is keyed by id, so the check lives here.
 */
@Composable
private fun ShellActions.resolvedSessionId(id: String?): String? {
    if (id == null) return null
    val live by sessions.collectAsState()
    return id.takeIf { wanted -> live.any { it.id == wanted } }
}

/**
 * The holder's terminal members are nullable ("no host owns that id"); the engine seam is not, and
 * both real builders return a client for every id a mounted view can name. A null here is a wiring
 * bug in the shell above, not a state the pane can draw — say which id, loudly. The call is LAZY
 * (see `LazyTerminalClient`), so nothing is evaluated until a terminal is actually shown.
 */
private fun TerminalClient?.orFail(id: String): TerminalClient =
    this ?: error("No host owns '$id' — cannot open a terminal")

/**
 * A tapped file-path reference as an editor key: workdir-relative inside the workspace, absolute
 * outside it; null only for the workspace folder itself. Split out of the composable so the
 * conversion is testable without hosting a transcript.
 */
fun workspaceOpenPath(ref: FilePathRef, workdir: String): String? =
    toEditorPath(ref.path, workdir, inferHomeDir(workdir))

/**
 * The editor keys a tapped [ref] may name, in the order to try them. A relative path is tried under
 * [relativeTo] first (a markdown file's own folder, absolute: what its links mean), then at the
 * workspace root (where an agent's paths start). Empty only for the workspace folder itself.
 */
fun tappedPathCandidates(ref: FilePathRef, workdir: String, relativeTo: String? = null): List<String> {
    val path = ref.path.trim()
    val relative = !isAbsoluteEditorPath(path) && !path.startsWith("~")
    val inFolder = if (relativeTo != null && relative) workspaceOpenPath(FilePathRef(hostJoin(relativeTo, path)), workdir) else null
    return listOfNotNull(inFolder, workspaceOpenPath(ref, workdir)).distinct()
}

/**
 * Opens a file path tapped in markdown (a chat transcript, a file's preview) as a `file` pane, by its
 * absolute path when it lies outside the workspace: the first of [tappedPathCandidates] the host
 * does not say is gone. One that is gone everywhere is reported rather than opened.
 */
@Composable
private fun rememberOpenTappedPath(
    workdir: String,
    fileSystem: FileSystemService?,
    onOpenFile: (path: String, line: Int?, endLine: Int?) -> Unit,
    relativeTo: String? = null,
): (FilePathRef) -> Unit {
    val notices = LocalPlatform.current.notices
    val scope = rememberCoroutineScope()
    val workspaceFolderItself by androidx.compose.runtime.rememberUpdatedState(localized(Str.shell_workspace_folder_itself))
    // One lambda while what it opens is the same: a new one each recomposition recomposed every markdown row it reached.
    val currentOpenFile by androidx.compose.runtime.rememberUpdatedState(onOpenFile)
    val currentFileSystem by androidx.compose.runtime.rememberUpdatedState(fileSystem)
    return remember(notices, scope, workdir, relativeTo) { { ref ->
        val fileSystem = currentFileSystem
        val onOpenFile = currentOpenFile
        val candidates = tappedPathCandidates(ref, workdir, relativeTo)
        if (candidates.isEmpty()) {
            notices.show(workspaceFolderItself)
        } else {
            scope.launch {
                val found = candidates.firstOrNull { !tappedFileMissing(fileSystem, editorAbsolutePath(workdir, it)) }
                if (found == null) notices.show(fileNotFoundNotice(ref.path))
                else onOpenFile(found, ref.line, ref.endLine)
            }
        }
    } }
}

/**
 * Session-scoped terminal adapter:
 * - terminalId "agent" → the agent PTY
 * - any other id → a session scratch terminal
 *
 * key(sessionId, terminalId) so a view switch does not reuse the wrong terminal client.
 */
@Composable
private fun AgentTerminalForSession(
    actions: ShellActions,
    sessionId: String,
    terminalId: String,
    modifier: Modifier,
) {
    val terminals = LocalPlatform.current.terminalView()
    key(sessionId, terminalId) {
        // Named, so its find bar outlives a rotation or a width change (#89).
        CompositionLocalProvider(LocalTerminalFindKey provides "$sessionId:$terminalId") {
            terminals.TerminalView(
                connect = {
                    if (terminalId == "agent") actions.connectAgentTerminal(sessionId).orFail(sessionId)
                    else actions.connectTerminal(sessionId, terminalId).orFail(sessionId)
                },
                modifier = modifier.fillMaxSize().testTag(
                    if (terminalId == "agent") "view_terminal_agent" else "view_terminal",
                ),
                active = true,
                onExit = null,
            )
        }
    }
}

/**
 * Fallback store for a `file` pane whose caller did not hand one down. Correct but NOT what the
 * workspace does: a store made here is scoped to THIS pane, so two panes on one path would hold two
 * buffers. The shells always pass the workspace's own store; this exists so a `file` view still
 * draws (rather than crashing) at any call site that has not been wired yet.
 */
@Composable
private fun rememberWorkspaceDocuments(actions: ShellActions, workspaceId: String): DocumentStore {
    val scope = rememberCoroutineScope()
    val store = remember(workspaceId, actions) {
        DocumentStore(
            fsRead = { p -> actions.workspaceFsRead(workspaceId, p) },
            fsWrite = { p, content -> actions.workspaceFsWrite(workspaceId, p, content) },
            scope = scope,
        )
    }
    androidx.compose.runtime.DisposableEffect(store) { onDispose { store.disposeNative() } }
    return store
}

/** Explorer adapter — the live host tree ([FileSystemService]) + filename search. */
@Composable
private fun ExplorerPaneForWorkspace(
    actions: ShellActions,
    workspaceId: String,
    viewId: String,
    workdir: String,
    treeStates: TreeViewStates,
    activeRelativePath: String?,
    onOpenFile: (String) -> Unit,
    onEntryMoved: (String, String?) -> Unit,
    modifier: Modifier,
) {
    // Per-VIEW state held outside the pane (the holder outlives it): two explorer panes may sit at
    // different roots/depths, and a drag or split must not reset either. Its open dialog or
    // in-place field, the name typed in it and the "Go to file…" query outlive the workspace's
    // composition too, which a rotation or a width change rebuilds (#89).
    val edits = rememberRetained("files:$workspaceId:$viewId:$workdir") { TreeViewEdits() }
    val view = remember(treeStates, viewId, workdir, edits) { treeStates.forView(viewId, workdir, edits) }
    ExplorerPane(
        fileSystem = actions.fileSystemFor(workspaceId),
        view = view,
        workdir = workdir,
        onOpenFile = onOpenFile,
        activeRelativePath = activeRelativePath,
        onEntryMoved = onEntryMoved,
        modifier = modifier.fillMaxSize(),
    )
}

/**
 * File adapter. The document comes from the workspace's [documents]; files read/write through
 * `/workspaces/:id/fs*`. LSP stays session-keyed: with [lspSessionId] set we drive LSP through that
 * session, and with it null the pane still edits and shows a quiet one-line note.
 */
@Composable
private fun FilePaneForWorkspace(
    previewMode: Boolean,
    actions: ShellActions,
    workspaceId: String,
    workdir: String,
    path: String,
    documents: DocumentStore,
    lspSessionId: String?,
    onNavigate: (path: String, line: Int) -> Unit,
    onOpenFile: (path: String, line: Int?, endLine: Int?) -> Unit,
    modifier: Modifier,
) {
    // Resolve the id against the LIVE session list: a workspace whose primary session has been
    // killed still carries its id, and claiming LSP for a session no host owns would light the
    // pane's status up while every call no-ops. Unresolved -> the quiet "code intelligence is off"
    // note the pane already draws for a chat-less workspace.
    val lspSession = actions.resolvedSessionId(lspSessionId)
    // A file link in the markdown preview opens the way a path tapped in chat does, tried in this
    // file's own folder first.
    val openLink = rememberOpenTappedPath(
        workdir,
        actions.fileSystemFor(workspaceId),
        onOpenFile,
        relativeTo = parentOf(editorAbsolutePath(workdir, path)),
    )
    // Editor prefs come from the shared SettingsStore (ui/prefs/UiPrefs.kt): the collected values
    // start at the defaults for one frame, then settle on what was persisted.
    val prefs = LocalUiPrefs.current
    val scope = rememberCoroutineScope()
    val lineWrap by prefs.editorLineWrap.collectAsState(EDITOR_LINE_WRAP_DEFAULT)
    val fontSize by prefs.editorFontSize.collectAsState(EDITOR_FONT_DEFAULT)

    FilePane(
        previewMode = previewMode,
        path = path,
        documents = documents,
        fsRead = { p -> actions.workspaceFsRead(workspaceId, p) },
        workdir = workdir,
        lspSessionId = lspSession,
        lspStatus = actions.lspStatus,
        lspRpc = actions.lspRpc,
        lspStatusQuery = { id, p -> actions.lspStatusQuery(id, p) },
        lspOpen = { id, serverId -> actions.lspOpen(id, serverId) },
        lspRpcOut = { id, serverId, message -> actions.lspRpcOut(id, serverId, message) },
        lspClose = { id, serverId -> actions.lspClose(id, serverId) },
        lineWrap = lineWrap,
        fontSize = fontSize,
        onFontSize = { px -> scope.launch { prefs.putEditorFontSize(px) } },
        onNavigate = onNavigate,
        onOpenFile = openLink,
        rawBytes = { abs -> actions.fileSystemFor(workspaceId)?.raw(abs) ?: Result.failure(IllegalStateException("Host offline")) },
        fileSystem = actions.fileSystemFor(workspaceId),
        // A binary file's "Save and open…" as one of the fleet's downloads (#95): closing the tab no longer stops it.
        hostFileDownload = { abs -> actions.hostFileDownloadFor(workspaceId, abs) },
        modifier = modifier.fillMaxSize(),
    )
}

/** Diff adapter — `/workspaces/:id/fs/diff` plus the session-keyed review endpoints. */
@Composable
private fun DiffPaneForWorkspace(
    actions: ShellActions,
    documents: DocumentStore?,
    workspaceId: String,
    viewId: String,
    base: String?,
    lspSessionId: String?,
    walkthroughSessionId: String?,
    onWalkthroughClosed: () -> Unit,
    onClose: () -> Unit,
    onOpenFile: (path: String, line: Int?, endLine: Int?) -> Unit,
    modifier: Modifier,
    /** #72: a Source Control file's diff as a tab next to the chat; null: inside the pane. */
    onOpenScmDiff: ((tab: ScmDiffTab, keep: Boolean) -> Unit)? = null,
    /** #72: this view IS one file's diff (a "scmdiff" tab): no Source Control list, no way back. */
    file: ScmOpenFile? = null,
    /** #72: another chat, by id ("Open that chat" in the branch picker). */
    onOpenChat: (String) -> Unit = {},
) {
    // Same resolution rule as the file pane: review and walkthrough are session-keyed, and a
    // stale id would offer comment/submit affordances that can only no-op.
    val reviewSessionId = actions.resolvedSessionId(lspSessionId)
    val selectedWalkthroughId = actions.resolvedSessionId(walkthroughSessionId ?: lspSessionId)
    // Per-diff-pane state, seeded from the view's own `diffBase` so a saved row reopens on the
    // base it was looking at. A base picked in the menu is never written to the view, so it is
    // kept here (per saved base) for a pane a rotation or a width change rebuilds (#89).
    val picked = rememberRetained("diff:$workspaceId:$viewId:base:${base.orEmpty()}") { DiffBasePick() }
    val diff = remember(workspaceId, viewId, base, picked) {
        DiffState().apply { (picked.base ?: base)?.let { diffBase = it } }
    }
    LaunchedEffect(diff, picked) { snapshotFlow { diff.diffBase }.collect { picked.base = it } }
    // The holder is null where the host installed no walkthrough seam (the builder checks the cap).
    val walkthrough = selectedWalkthroughId?.let { actions.walkthroughState(it) }
    val reviewWalkthrough = reviewSessionId?.let { actions.walkthroughState(it) }
    // #72 v4: the workspace's Changes view IS VS Code's Source Control; a file's diff opens in it, with a way back.
    val sourceControl = if (file != null) null else remember(workspaceId, reviewSessionId) { actions.sourceControl(workspaceId, reviewSessionId)?.let { SourceControlState(it) } }
    var openFile by remember(workspaceId) { mutableStateOf<ScmOpenFile?>(null) }
    // The review of everything since the chat started (comments, the base menu, the agent's walkthrough) stays one
    // click away, and opens by itself when a chat opens its walkthrough. Kept through a rotation like the base (#89).
    val scmMode = rememberRetained("scm:$workspaceId:$viewId") { ScmMode() }
    val reviewing = scmMode.review || walkthroughSessionId != null
    if (sourceControl != null && openFile == null && !reviewing) {
        SourceControlPane(
            onReview = { scmMode.review = true },
            state = sourceControl,
            onOpenDiff = { repo, f, group, keep ->
                val tab = scmDiffTab(repo, f, group)
                if (onOpenScmDiff != null) onOpenScmDiff(tab, keep) else openFile = ScmOpenFile(repo, f.path, tab.base, tab.work)
            },
            onOpenFile = { repo, path -> onOpenFile(repoPath(repo, path), null, null) },
            onOpenChat = onOpenChat,
            modifier = modifier.fillMaxSize(),
        )
        return
    }
    val shown = file ?: openFile
    if ((sourceControl != null || file != null) && shown != null) {
        LaunchedEffect(shown) {
            diff.diffBase = "head"
            diff.reloadDiff { spec -> actions.workspaceFsDiff(workspaceId, spec) }
        }
    }
    Column(modifier.fillMaxSize()) {
    // platform-ok: a git path, repo-relative, always / on every OS
    if (sourceControl != null && shown != null) ScmBackRow(shown.path.substringAfterLast('/')) { openFile = null }
    else if (sourceControl != null && reviewing) ScmBackRow(localized(Str.scm_review)) {
        scmMode.review = false
        if (walkthroughSessionId != null) onWalkthroughClosed()
    }
    DiffPane(
        diff = diff,
        walkthrough = walkthrough,
        reviewWalkthrough = reviewWalkthrough,
        fsDiff = { spec -> actions.workspaceFsDiff(workspaceId, spec) },
        fsRefs = { actions.workspaceFsRefs(workspaceId) },
        getWalkthrough = { selectedWalkthroughId?.let { actions.getWalkthrough(it) } },
        getWalkthroughComments = {
            selectedWalkthroughId?.let { actions.reviewComments(it) }.orEmpty()
        },
        getReviewComments = { reviewSessionId?.let { actions.reviewComments(it) }.orEmpty() },
        readWalkthroughFile = { repo, path ->
            // "(Index)": the working side is the staged blob, not the file on disk.
            val work = shown?.work
            if (work != null && shown.repo == repo && shown.path == path) {
                when (val b = actions.workspaceChangesBlob?.invoke(workspaceId, repo, work, false)) {
                    is BlobText.Text -> Result.success(b.text)
                    is BlobText.Failed -> Result.failure(IllegalStateException(b.message))
                    else -> Result.failure(IllegalStateException(localized(Str.editor_file_unavailable)))
                }
            } else actions.workspaceFsRead(workspaceId, repoPath(repo, path))
        },
        onOpenWalkthroughFile = { repo, path, line ->
            onOpenFile(repoPath(repo, path), line, null)
        },
        // Review stays session-keyed; only available when we have a primary chat.
        onReviewAddComment = { body -> reviewSessionId?.let { actions.reviewAddComment(it, body) } },
        onReviewResolve = { commentId -> reviewSessionId?.let { actions.reviewResolve(it, commentId) } == true },
        onWalkthroughAddComment = { body ->
            selectedWalkthroughId?.let { actions.reviewAddComment(it, body) }
        },
        onWalkthroughResolve = { commentId ->
            selectedWalkthroughId?.let { actions.reviewResolve(it, commentId) } == true
        },
        onWalkthroughClosed = onWalkthroughClosed,
        onReviewSubmit = { reviewSessionId?.let { actions.reviewSubmit(it) } },
        onClose = onClose,
        // An "(Index)" diff shows the staged version: nothing on disk to write back.
        writeDiffFile = if (shown?.work != null) null else { repo, path, text -> actions.workspaceFsWrite(workspaceId, repoPath(repo, path), text) },
        diffDocuments = documents,
        baseText = actions.workspaceChangesBlob?.let { f -> { repo, sha, force -> f(workspaceId, repo, sha, force) } },
        // The review drafts outlive the workspace's composition, which a rotation rebuilds (#89).
        retainKey = "diff:$workspaceId:$viewId",
        // #72: the "in the next commit" boxes wait for the commit bar (car 4b); a box with no way to commit is half a feature.
        onlyFile = shown?.let { it.repo to it.path },
        baseBlobFor = shown?.base,
        modifier = Modifier.weight(1f).fillMaxSize(),
    )
    }
}

/** #72: whether the Changes view shows the review instead of Source Control (retained through a rotation). */
private class ScmMode {
    var review by mutableStateOf(false)
}

/** #72: the Source Control file whose diff is open in its pane, and the blob it is compared from (null: HEAD's). */
private data class ScmOpenFile(val repo: String, val path: String, val base: String?, val work: String? = null)

/** #72: back from a file's diff to the Source Control list. */
@Composable
private fun ScmBackRow(name: String, onBack: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().background(cs.surfaceContainer).clickable(onClick = onBack).heightIn(min = 34.dp)
            .padding(horizontal = Space.sm).testTag("scm_back"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = localized(Str.scm_back), tint = cs.onSurfaceVariant, modifier = Modifier.size(18.dp))
        Text(localized(Str.scm_title), fontSize = 12.sp, color = cs.onSurfaceVariant, modifier = Modifier.padding(start = Space.sm))
        Text(" · $name", fontSize = 12.sp, color = cs.onSurface, maxLines = 1)
    }
}

/**
 * Display adapter for a view that names a stream by id. Resolves the stream's session name and
 * reuses the shared [DisplayPanel] (cluster G4).
 */
@Composable
private fun DisplayPanelForStream(
    actions: ShellActions,
    displayId: String,
    /** The view, named so its VNC password survives a rotation or the width swap, and only that (#89). */
    retainKey: String,
    modifier: Modifier,
) {
    val live by actions.display.displays.collectAsState()
    LaunchedEffect(displayId) { actions.display.listDisplays() }
    // A named id resolves to THAT stream; a blank one (a view added before any stream exists —
    // both hosts create it that way) adopts whichever stream is running.
    val stream =
        if (displayId.isNotBlank()) live.firstOrNull { it.id == displayId }
        else live.firstOrNull { it.status == "running" }
    if (stream == null) {
        Box(
            modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
                .testTag("view_display_pending"),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                if (displayId.isBlank()) localized(Str.shell_no_display_running)
                else localized(Str.shell_display_not_running, displayId),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 13.sp,
            )
        }
        return
    }
    DisplayPanel(
        sessionName = stream.sessionName,
        actions = actions.display,
        modifier = modifier.fillMaxSize().testTag("view_display"),
        retainKey = retainKey,
    )
}

/** Unknown or incomplete view — never throw; a future kind must degrade gracefully. */
@Composable
fun UnknownViewHint(kind: String, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier
            .fillMaxSize()
            .background(cs.surfaceVariant.copy(alpha = 0.4f))
            .testTag("view-unknown"),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                localized(Str.shell_unknown_view, kind),
                color = cs.onSurface,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.height(Space.xs))
            Text(
                localized(Str.shell_unknown_view_update),
                color = cs.onSurfaceVariant,
                fontFamily = MonoFontFamily,
                fontSize = 12.sp,
            )
        }
    }
}

/** The diff base a pane's user picked from its menu, kept by the fleet (see `DiffPaneForWorkspace`). */
private class DiffBasePick {
    var base: String? = null
}

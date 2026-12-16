package dev.supermux.proto

import dev.supermux.net.AccountDto
import dev.supermux.net.DisplayStream
import dev.supermux.net.FinishResult
import dev.supermux.net.ReviewComment
import dev.supermux.net.UsageResponse
import dev.supermux.net.Walkthrough
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

@Serializable
data class SessionInfo(
    val id: String = "",
    val name: String,
    val workdir: String,
    val agent: String,
    val status: String? = null,
    val mute: Boolean? = null,
    val connected: Boolean? = null,
    val model: String? = null,
    /** Thinking/effort level (claude/codex); carried on the snapshot + session_state. */
    val reasoningLevel: String? = null,
    /** Fast mode the session runs with (asked for AND offered by its model); null on an older broker. */
    val fastMode: Boolean? = null,
    /** Catalog permission mode id for this session (resolved; never null on a current broker). */
    val permissionMode: String? = null,
    val repo_root: String? = null,
    val role: String? = null,
    /** The default Agent (where messages without a target land). */
    val isDefault: Boolean? = null,
    /** An Agent's avatar content hash; fetch GET /agents/<id>/avatar when it changes. Null = none. */
    val avatar: String? = null,
    /** Worktree session's pinned branch (present only for worktree-backed sessions). */
    val session_branch: String? = null,
    /** At-a-glance worktree-vs-base (or branch-vs-remote) divergence; null when not a git repo. */
    val git: GitLiteStatusDto? = null,
    /** Last/in-flight finish job for this session (mirrors the broker session record). */
    val finish_job: FinishJobDto? = null,
    /** #152 B5: what the launcher started it from (new | existing | pr | local | reuse); null: an older session. */
    val source: String? = null,
    /** #152 B5: the pull / merge request it works on (its own head branch). */
    val pr: SessionPrDto? = null,
    /** #152 B5: the remote its pushes go to when they update [pr] ("origin", "pr-<owner>"); null with a [pr]: review only. */
    val push_remote: String? = null,
    /**
     * User-facing task state (independent of lifecycle [status]):
     * draft | in_progress | settled. Broker JSON uses snake_case.
     */
    @SerialName("user_status")
    val userStatus: String? = null,
    /** Manual order within a (project, userStatus) section; lower first. */
    @SerialName("sort_order")
    val sortOrder: Int = 0,
    /** Launcher draft body when [userStatus] is draft. */
    @SerialName("draft_payload")
    val draftPayload: DraftPayload? = null,
    /** Account id the session runs on (`<agent>:system` = the CLI's own login); null on an older broker. */
    val account: String? = null,
    /** Display label for [account]. */
    val accountLabel: String? = null,
    /** #92: every account of its agent is out and it waits for the first reset; null = no wait. */
    val limitWait: LimitWaitDto? = null,
    /** How full the agent's context window is (#144), when the agent reports it; null until it does. */
    val context: ContextUsageDto? = null,
    /** Broker-derived behaviour flags; only #144's Compact flags are read here. Null on an older broker. */
    val capabilities: SessionCapabilitiesDto? = null,
    /** #146: compact now, before the usage limit's wait (the agent's 5-hour window is close to its wall). */
    val compactAdvice: CompactAdviceDto? = null,
)

/** #92: when a session resumes by itself after a usage limit, and on which account. ISO times. */
@Serializable
data class LimitWaitDto(
    val resumeAt: String,
    /** Null: the reset time was not reported; the session tries again at [resumeAt]. */
    val resetsAt: String? = null,
    val account: String = "",
    val accountLabel: String = "",
)

/** A finish job's outcome/state machine, broadcast on the `finish_job` WS frame and
 *  carried on the session snapshot. Mirrors the broker's `FinishJob`
 *  (src/core/worktree/finish-job.ts): the terminal result lives in [outcome]. */
@Serializable
data class FinishJobDto(
    val sessionId: String = "",
    val action: String = "merge",     // merge | pr | keep | discard
    val status: String = "running",   // running | done | failed
    val stage: String? = null,
    val outcome: FinishResult? = null,
    val startedAt: Double = 0.0,       // epoch millis (Date.now())
    val endedAt: Double? = null,
)

/** #152 B5: a session's pull request (GitHub) or merge request (GitLab). */
@Serializable
data class SessionPrDto(val forge: String = "github", val number: Int = 0, val url: String = "")

@Serializable
data class GitLiteStatusDto(
    val mode: String = "base",        // base | remote
    val compareRef: String = "",
    val ahead: Int = 0,
    val behind: Int = 0,
    val dirty: Int = 0,
    val unpublished: Boolean? = null,
    val touched: Boolean = false,
    /** #72: the branch checked out now (null: detached or an older broker), for the footer. */
    val branch: String? = null,
    /** #72: ↑↓ against the branch's upstream; null: not published (or an older broker). */
    val sync: GitSyncDto? = null,
    /** #72: the repo has any remote; false: Publish offers GitHub / GitLab / Add Remote. Null: an older broker. */
    val hasRemote: Boolean? = null,
    val computedAt: Double = 0.0,     // epoch millis
)

@Serializable
data class GitSyncDto(val ahead: Int = 0, val behind: Int = 0,
    /** #72 v5: the upstream by name ("origin/feature"), for VS Code's tooltip; null: an older broker. */
    val upstream: String? = null)

@Serializable
data class LogEntry(
    val id: String,
    val ts: String,
    val direction: String,
    val text: String? = null,
    val op: String? = null,
    val channel: String? = null,
    val chat_id: String? = null,
    val message_id: String? = null,
    val attachments: List<Attachment>? = null,
    /**
     * Set on the user's line to one subagent ("↪ to <subagent>: <text>", the broker writes that
     * text): which subagent it went to. Absent on every other entry and on an older broker.
     */
    val subagent_id: String? = null,
    /** An inbox message (channel "inbox"): the sending session's id, or "supermux", or a council's id. */
    val from_session_id: String? = null,
    /** The sender's display name when it was delivered (a session's name, "supermux", a council's name). */
    val from_session_name: String? = null,
    /** The sending session's agent kind ("claude", "codex", …), when the sender is a session. */
    val from_agent: String? = null,
    /** A council's forwarded report: which council, round and member letter. */
    val council_id: String? = null,
    val council_round: Int? = null,
    val council_letter: String? = null,
    /** The agent's turn ended in this error (the broker's error reply). */
    val error: Boolean = false,
    /** Card #76: the live stream this stored reply replaces (only on the live `message_append`; never stored). */
    val stream: String? = null,
    /** #104: an html card the agent showed (show_html); its page is GET /html/<id>. */
    val card: HtmlCardDto? = null,
    /** #104: on the user's message a click in an html card sent. */
    @SerialName("from_card") val fromCard: FromCardDto? = null,
    /** #144: the "Compacted" line (op "compaction"): how it went, the context before → after, Claude's summary. */
    val compaction: CompactionDto? = null,
    /** #183 Channels: a room turn in an Agent's chat (woke · sent · draft · draft_result · edited · summary · request). */
    val room_card: RoomCard? = null,
)

/**
 * #104: an agent's html card. [id] is the page's SHA-256. The heights are the page's first-paint heights in CSS px,
 * measured by the broker at phone width ([height]) and at the desktop chat column's width ([desktopHeight]).
 */
@Serializable
data class HtmlCardDto(
    val id: String,
    val title: String,
    val height: Int? = null,
    @SerialName("desktop_height") val desktopHeight: Int? = null,
)

/** #104: the card a user's message was sent from. */
@Serializable
data class FromCardDto(val id: String, val title: String)

/** #104: the card a `send` names (`args.from_card`); the broker finds its title. */
@Serializable
data class CardRef(val id: String)

@Serializable
data class Attachment(
    val file_id: String,
    val kind: String? = null,
    val mime: String? = null,
    val size: Long? = null,
    val name: String? = null,
    /**
     * The DISPLAYED size (EXIF orientation and a clip's rotation applied) and a clip's length,
     * read by the broker from the file's own header — known before anything is downloaded. Absent
     * for a file that is not media, and from a broker older than these fields.
     */
    val width: Int? = null,
    val height: Int? = null,
    val duration_ms: Long? = null,
    /** The picture the sending phone made of a clip: another broker file, fetched like any picture. */
    val poster_file_id: String? = null,
)

/** Composer text + attachments saved on a draft session. */
@Serializable
data class DraftPayload(
    val text: String? = null,
    val attachments: List<Attachment>? = null,
)

/**
 * Structured tool payload for High-detail chat (bash terminal / file diffs).
 * Mirrors broker `ActivityToolBody` — all fields optional; [kind] discriminates.
 */
@Serializable
data class ActivityToolBody(
    val kind: String, // bash | edit | write | generic
    val command: String? = null,
    val output: String? = null,
    val exitCode: Int? = null,
    val path: String? = null,
    val rawPath: String? = null,
    val mode: String? = null,
    val diff: String? = null,
    val oldText: String? = null,
    val newText: String? = null,
    val content: String? = null,
    val input: String? = null,
)

@Serializable
data class ActivityEvent(
    val ts: String,
    val kind: String,
    val title: String? = null,
    val seq: Int? = null,
    val tool: String? = null,
    val detail: String? = null,
    /** Human "why" label when the agent provided one. */
    val description: String? = null,
    val phase: String? = null,
    val callId: String? = null,
    val truncated: Boolean? = null,
    /** Structured High-detail payload (bash/edit/write/generic). */
    val body: ActivityToolBody? = null,
    /** Reasoning card: true when the model redacted the thought stream. */
    val redacted: Boolean? = null,
    /** Task card kind (shell / subagent / collab / …). */
    val taskKind: String? = null,
    /**
     * Set on every row a SUBAGENT produced (its tool calls, results, reasoning): the row belongs
     * under that subagent's card, not in the parent's timeline. Parent rows never carry it.
     */
    val subagentId: String? = null,
    /** `subagent_message` rows: full text (<= 8000 chars; [title] is its first line). */
    val text: String? = null,
    /** `subagent_message` rows: "from" (the subagent said it) | "to" (sent to it). */
    val direction: String? = null,
    /** `subagent_message` rows with direction "to": "user" | "parent". */
    val sender: String? = null,
    /** Card #76: on a reasoning row, the live thinking stream it replaces. */
    val stream: String? = null,
)

/** A subagent's own counters, as far as the agent reports them (or the broker derives them). */
@Serializable
data class SubagentStats(
    val toolCalls: Int? = null,
    val tokens: Long? = null,
    val durationMs: Long? = null,
    val turns: Int? = null,
)

/**
 * Latest view of one subagent (broker `SubagentStore`): snapshot `subagents` and the
 * `subagent_update` frame, which always carries the FULL view (idempotent upsert by [id]).
 *
 * Linkage: [parentCallId] is the `callId` of the parent's tool row that spawned it (Claude
 * Agent/Task, Grok spawn_subagent, OpenCode task, Cursor Task). Rows the subagent itself
 * produced carry [ActivityEvent.subagentId] == [id].
 */
@Serializable
data class Subagent(
    val id: String,
    val name: String? = null,
    val description: String? = null,
    val prompt: String? = null,
    val background: Boolean? = null,
    /** running | completed | failed | cancelled */
    val status: String = "running",
    /** Live one-liner ("Reading sub/secret.txt", "Bash: ls -la"). */
    val activity: String? = null,
    val stats: SubagentStats = SubagentStats(),
    /** Final answer/summary; clipped to ~8k chars by the broker ([resultClipped]). */
    val result: String? = null,
    val resultClipped: Boolean? = null,
    val model: String? = null,
    /** direct | relay | none — whether (and how) the user can message it. */
    val messaging: String? = null,
    val parentCallId: String? = null,
    val nativeId: String? = null,
    /** Epoch millis. */
    val startedAt: Long = 0,
    val endedAt: Long? = null,
    val lastActivityAt: Long = 0,
    /** Who ended it (terminal statuses only): self | parent | client. */
    val endedBy: String? = null,
    /** Wire `canMessage`; null from an older broker (see [canMessage]). */
    @SerialName("canMessage") val canMessageFlag: Boolean? = null,
    /** Wire `canStop`; null from an older broker (see [canStop]). */
    @SerialName("canStop") val canStopFlag: Boolean? = null,
    /** native | derived — where the action flags come from. */
    val actionsSource: String? = null,
    val cannotMessageReason: String? = null,
    val cannotStopReason: String? = null,
    /** Monotonic count of the subagent's own reply messages; unread tracking is client-side. */
    val replies: Int? = null,
) {
    val running: Boolean get() = status == "running"
    /** Truthful: the broker's flag, else (older broker) `messaging` direct or relay. */
    val canMessage: Boolean get() = canMessageFlag ?: (messaging == "direct" || messaging == "relay")
    /** Truthful: the broker's flag, else (older broker) whether it is still running. */
    val canStop: Boolean get() = canStopFlag ?: running
    /** Replies not yet seen, given the reply count when its card was last opened. */
    fun unreadReplies(seen: Int): Int = ((replies ?: 0) - seen).coerceAtLeast(0)
    /** Short human label: description, else name, else the id's first 8 chars. */
    val label: String get() = description?.takeIf { it.isNotBlank() } ?: name?.takeIf { it.isNotBlank() } ?: id.take(8)
}

/**
 * A council as its caller sees it (broker `CouncilView`, spec 2026-10-28 §5): snapshot `councils`
 * (caller session id → its councils) and the `council_update` frame, which carries the FULL view
 * (upsert by [id]). [members]' statuses are for the current [round]; [rounds] hold every report.
 */
@Serializable
data class CouncilView(
    val id: String,
    val name: String = "",
    val question: String = "",
    val round: Int = 1,
    /** The current round's focus (round 1 has none). */
    val focus: String? = null,
    /** "open" or "ended" (its caller's council_end, the user's Stop council, or no member left). */
    val status: String = "open",
    /** Who ended it: "caller", "user" or "empty". */
    val endedBy: String? = null,
    /** The caller's conclusion, given when it ended the council. */
    val verdict: String? = null,
    /** ISO-8601. */
    val endedAt: String? = null,
    /** The caller's `council` tool call that opened it, when the agent reported one. */
    val callId: String? = null,
    /** ISO-8601. */
    val createdAt: String = "",
    val members: List<CouncilMember> = emptyList(),
    val rounds: List<CouncilRound> = emptyList(),
)

@Serializable
data class CouncilMember(
    val letter: String,
    /** The member's session id. */
    val session: String,
    val name: String = "",
    /** Agent kind ("claude", "codex", …). */
    val agent: String = "",
    val model: String? = null,
    /** How the caller sees it: its model's name, else the agent's ("GPT-6", "Grok"). */
    val label: String = "",
    /** In the current round: reported | failed | crashed | killed | working. */
    val status: String = "working",
)

@Serializable
data class CouncilRound(
    val round: Int,
    val focus: String? = null,
    val startedAt: String = "",
    val completedAt: String? = null,
    val reports: List<CouncilReport> = emptyList(),
)

@Serializable
data class CouncilReport(
    val id: String,
    val letter: String,
    val seq: Int = 0,
    val text: String = "",
    val at: String = "",
)

@Serializable
data class AgentStatus(
    val phase: String,               // legacy alias (idle|thinking|running|stalled)
    val state: String = "idle",      // idle | working | dead
    val working: Boolean = false,
    val detail: String? = null,      // thinking | running (when working)
    val tool: String? = null,
    val since: Long? = null,
    val workingSince: Long? = null,
    val waiting: Boolean = false,    // idle but background tasks still open
    val bgOpen: Int = 0,             // open background-task count
    val agentsRunning: Int = 0,      // background subagents still running — filled in by HostStore, not sent
) {
    /** Shown as working: the agent's own turn, or subagents it started that are still running. */
    val busy: Boolean get() = working || agentsRunning > 0
}

@Serializable
data class SendArgs(
    val text: String = "",
    val attachments: List<String>? = null,
    /** #104: a click in this card sent the text. Left out when null: the broker reads any from_card as a card's. */
    @SerialName("from_card") val fromCard: CardRef? = null,
)

@Serializable
data class ControlAction(val kind: String, val muted: Boolean? = null)

@Serializable
data class SlashCommand(
    val id: String,
    val family: String,
    val name: String,
    val sigil: String = "/",
    val description: String? = null,
    val insertText: String? = null,
    /** The agent's own hint for the arguments, e.g. "[interval] [prompt]". */
    val argumentHint: String? = null,
    /** Other names the agent accepts for the command ("review" for "code-review"). */
    val aliases: List<String> = emptyList(),
    /**
     * Where the command comes from — [SOURCE_BUILTIN], [SOURCE_PLUGIN], [SOURCE_PROJECT] or
     * [SOURCE_USER] — and only when the agent (or the folder it was read from) says so. Null means
     * nobody vouched for one, and the menu shows none rather than a guess.
     */
    val source: String? = null,
    /** With [source] "plugin": the plugin's name. */
    val plugin: String? = null,
    val action: ControlAction? = null,
) {
    companion object {
        const val SOURCE_BUILTIN = "builtin"
        const val SOURCE_PLUGIN = "plugin"
        const val SOURCE_PROJECT = "project"
        const val SOURCE_USER = "user"
    }
}

/**
 * The workspace layout tree (spec §5.3). A polymorphic sealed interface keyed by
 * the "type" discriminator, which is exactly how the broker writes it.
 */
@Serializable
sealed interface LayoutNodeDto {
    @Serializable @SerialName("group")
    data class Group(
        val id: String,
        val viewIds: List<String> = emptyList(),
        val activeViewId: String? = null,
    ) : LayoutNodeDto

    @Serializable @SerialName("split")
    data class Split(
        val direction: String,
        val sizes: List<Double> = emptyList(),
        val children: List<LayoutNodeDto> = emptyList(),
    ) : LayoutNodeDto
}

/**
 * One view in a workspace.
 *
 * [state] stays an untyped JsonObject on purpose: its shape depends on [kind],
 * and a sealed hierarchy here would make every unknown future kind a hard decode
 * failure instead of a view the client simply does not draw yet. Read it with
 * the helpers below.
 */
@Serializable
data class ViewDto(
    val id: String,
    @SerialName("workspace_id") val workspaceId: String,
    val kind: String,
    val title: String? = null,
    val state: JsonObject = JsonObject(emptyMap()),
)

/** A single string field out of [ViewDto.state], or null when absent or not a string. */
fun ViewDto.stateString(key: String): String? =
    (state[key] as? JsonElement)?.jsonPrimitive?.contentOrNull

/** The session a chat view points at, or null for any other kind. */
fun ViewDto.chatSessionId(): String? =
    if (kind == "chat") stateString("sessionId") else null

/**
 * The composer text typed into a PENDING chat tab (no session yet). It lives in the tab's own state
 * so it syncs across devices and dies with the tab: the broker replaces the state with
 * `{sessionId}` when it binds the tab, and closing the tab drops the row.
 */
fun ViewDto.pendingChatDraft(): String =
    if (kind == "chat" && chatSessionId() == null) stateString(PENDING_CHAT_DRAFT_KEY).orEmpty() else ""

const val PENDING_CHAT_DRAFT_KEY = "draftText"

@Serializable
data class WorkspaceDto(
    val id: String,
    val name: String,
    val status: String = "active",
    val workdir: String,
    @SerialName("repo_root") val repoRoot: String? = null,
    @SerialName("base_branch") val baseBranch: String? = null,
    val branch: String? = null,
    val layout: LayoutNodeDto? = null,
    @SerialName("active_view_id") val activeViewId: String? = null,
    @SerialName("primary_session_id") val primarySessionId: String? = null,
    @SerialName("name_locked") val nameLocked: Boolean = false,
    @SerialName("sort_order") val sortOrder: Int = 0,
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("archived_at") val archivedAt: String? = null,
    val views: List<ViewDto> = emptyList(),
    /**
     * The persistent project this workspace's `repo_root ?: workdir` resolves to. Omitted by the
     * broker when unresolved, and always absent from a broker older than persistent projects.
     */
    @SerialName("project_id") val projectId: String? = null,
)

/** One filesystem location a persistent project claims (broker-normalized absolute path). */
@Serializable
data class ProjectLocationDto(val id: String, val path: String)

/**
 * A persistent, broker-local project: user-owned name, optional image, manual order and one or
 * more locations. Workspace membership is still computed from paths — see [WorkspaceDto.projectId].
 */
@Serializable
data class ProjectDto(
    val id: String,
    val name: String,
    @SerialName("image_id") val imageId: String? = null,
    @SerialName("sort_order") val sortOrder: Int = 0,
    @SerialName("created_at") val createdAt: String = "",
    val locations: List<ProjectLocationDto> = emptyList(),
)

/** One worktree's disk usage, as broadcast on `worktree_sizes`. */
@Serializable
data class WorktreeSizeDto(val id: String, val bytes: Long)

@Serializable
data class PermissionModeInfo(
    val id: String,
    val label: String,
    val description: String,
    val default: Boolean = false,
)

/** Card #76: an open live stream handed over in the snapshot (`streams`), so a reconnect shows the text so far. */
@Serializable
data class LiveStreamDto(val stream: String, val kind: String = "reply", val text: String = "")

@Serializable
sealed interface ServerFrame {
    @Serializable @SerialName("snapshot")
    data class Snapshot(
        val sessions: List<SessionInfo> = emptyList(),
        val logs: Map<String, List<LogEntry>> = emptyMap(),
        val activity: Map<String, List<ActivityEvent>> = emptyMap(),
        val bgTasks: Map<String, List<BgTask>> = emptyMap(),
        /** Session id → its subagents (running + recent finished). Empty from an older broker. */
        val subagents: Map<String, List<Subagent>> = emptyMap(),
        /** Caller session id → the councils it called. Empty from an older broker. */
        val councils: Map<String, List<CouncilView>> = emptyMap(),
        val agentState: Map<String, AgentStatus> = emptyMap(),
        val commands: Map<String, List<SlashCommand>> = emptyMap(),
        val commandsResolved: Map<String, Boolean> = emptyMap(),
        /**
         * Server-authoritative read pointers: session id → ISO `last_read_at`.
         * Seeded on connect; live updates arrive as [SessionRead]. Same map the web
         * unread store seeds from (`stores/unread.ts`).
         */
        val reads: Map<String, String> = emptyMap(),
        /** Empty from a broker older than the workspaces change — never null. */
        val workspaces: List<WorkspaceDto> = emptyList(),
        /** Archived workspaces for the desktop sidebar fold. Empty on older brokers. */
        val archivedWorkspaces: List<WorkspaceDto> = emptyList(),
        /**
         * Has the broker been through first-run setup? Sent on every snapshot
         * (`src/channels/web/index.ts`); a broker too old to send it reads as `false`.
         * Hosts that own a setup surface (the browser) gate the first-run wizard on it —
         * see `HostStore.onboarded`, which distinguishes "no snapshot yet" as null.
         */
        val onboarded: Boolean = false,
        /** Persistent project catalog. Empty from a broker older than persistent projects. */
        val projects: List<ProjectDto> = emptyList(),
        /**
         * The broker's mux home (`MUX_HOME`, in the host's own path form) — see
         * `isMuxInternalPath`. Null from an older broker.
         */
        val muxHome: String? = null,
        /** The broker host's home folder, in the host's own path form. Null from an older broker. */
        val homeDir: String? = null,
        /** workspaceId → projectId for active AND archived workspaces. Empty on older brokers. */
        val projectMembership: Map<String, String> = emptyMap(),
        val requests: Map<String, List<PromptRequest>> = emptyMap(),
        /** Catalog of permission modes per agent so clients do not hardcode labels. */
        val permissionModes: Map<String, List<PermissionModeInfo>> = emptyMap(),
        /**
         * Sessions whose [logs] entry is only the newest few entries, because the `subscribe`
         * asked for a `logTail` and did not list them in `fullLogs`. Null from a broker that
         * ignores `logTail` (every log is the full page).
         */
        val partialLogs: List<String>? = null,
        /**
         * Sessions the snapshot sent without [activity] / [commands] (the `subscribe` asked for
         * `trimExtras`); fetched on chat open. Null from a broker that ignores `trimExtras`.
         */
        val partialExtras: List<String>? = null,
        /** The broker is tracing load times (card #54): ship ours (`client_logs`, category "perf"). */
        val perf: Boolean = false,
        /**
         * The `subscribe` asked for `lazyArchived` and the broker left [archivedWorkspaces] (and
         * their [projectMembership]) out; fetch `GET /archived-workspaces?slim=1` (card #54).
         */
        val archivedLazy: Boolean = false,
        /** Card #76: session → its open live streams (only when `subscribe` asked for `streams`). */
        val streams: Map<String, List<LiveStreamDto>> = emptyMap(),
        /**
         * Card #62: the optional client frames this broker takes ([ClientFrame.Live]). An older broker answers a frame
         * it doesn't know with an error, so the app sends one of these only when the broker lists it here.
         */
        val accepts: List<String> = emptyList(),
    ) : ServerFrame

    /**
     * The project catalog or membership changed (any catalog mutation, or a workspace resolved
     * to a different project). Full replacement of both: a workspace absent from
     * [projectMembership] is unresolved.
     */
    @Serializable @SerialName("projects_changed")
    data class ProjectsChanged(
        val projects: List<ProjectDto> = emptyList(),
        val projectMembership: Map<String, String> = emptyMap(),
    ) : ServerFrame

    /**
     * An installed agent's model list changed, or an agent was installed: the cached
     * GET /agents/models is stale. No payload — the client refetches the catalog.
     */
    @Serializable @SerialName("agent_models_changed")
    data object AgentModelsChanged : ServerFrame

    /**
     * What the host still needs to run agents (git). Sent right after every snapshot and on every
     * change — git installed, or the install action changed. Full replacement.
     */
    @Serializable @SerialName("host_requirements")
    data class HostRequirementsChanged(
        val requirements: dev.supermux.net.HostRequirements = dev.supermux.net.HostRequirements(),
    ) : ServerFrame

    /**
     * "Keep this computer awake" on the host: sent right after every snapshot and whenever it
     * changes (toggled, released on battery, re-acquired, gave up). Full replacement.
     */
    @Serializable @SerialName("keep_awake")
    data class KeepAwakeChanged(
        val keepAwake: dev.supermux.net.KeepAwakeState = dev.supermux.net.KeepAwakeState(),
    ) : ServerFrame

    /** Telemetry was turned on or off from some device (TELEMETRY.md). Full replacement. */
    @Serializable @SerialName("telemetry")
    data class TelemetryChanged(
        val enabled: Boolean = false,
        val source: String = "default",
        val noticeShown: Boolean = false,
    ) : ServerFrame

    @Serializable @SerialName("session_added")
    data class SessionAdded(val session: SessionInfo) : ServerFrame

    @Serializable @SerialName("session_removed")
    data class SessionRemoved(val id: String) : ServerFrame

    @Serializable @SerialName("session_renamed")
    data class SessionRenamed(
        val id: String,
        val old: String,
        @SerialName("new") val newName: String,
    ) : ServerFrame

    /**
     * Batch renumber of [SessionInfo.sortOrder] after PATCH /sessions/reorder.
     * [orderedIds] is the full section order (index = new sort_order). Broker
     * broadcasts this so every client re-sorts live; the drag origin already
     * applied the same mapping optimistically.
     */
    @Serializable @SerialName("sessions_reordered")
    data class SessionsReordered(
        val orderedIds: List<String> = emptyList(),
    ) : ServerFrame

    /** Async worktree disk-usage results, pushed as `du` finishes for each worktree
     *  (spec 2026-09-22-explicit-worktree-cleanup). Merge into existing sizes by id. */
    @Serializable @SerialName("worktree_sizes")
    data class WorktreeSizes(val sizes: List<WorktreeSizeDto> = emptyList()) : ServerFrame

    /** Worktree ids deleted (by this device's explicit delete, another device, or an
     *  archive-with-worktree) since this client connected. */
    @Serializable @SerialName("worktrees_removed")
    data class WorktreesRemoved(val ids: List<String> = emptyList()) : ServerFrame

    @Serializable @SerialName("workspace_added")
    data class WorkspaceAdded(val workspace: WorkspaceDto) : ServerFrame

    @Serializable @SerialName("workspace_removed")
    data class WorkspaceRemoved(val id: String) : ServerFrame

    /** The name, the layout, the active view, or the paths changed. Full replacement. */
    @Serializable @SerialName("workspace_changed")
    data class WorkspaceChanged(val workspace: WorkspaceDto) : ServerFrame

    @Serializable @SerialName("workspaces_reordered")
    data class WorkspacesReordered(val orderedIds: List<String> = emptyList()) : ServerFrame

    @Serializable @SerialName("view_added")
    data class ViewAdded(val workspaceId: String, val view: ViewDto) : ServerFrame

    @Serializable @SerialName("view_removed")
    data class ViewRemoved(val workspaceId: String, val viewId: String) : ServerFrame

    @Serializable @SerialName("view_changed")
    data class ViewChanged(val workspaceId: String, val view: ViewDto) : ServerFrame

    @Serializable @SerialName("view_moved")
    data class ViewMoved(
        val viewId: String,
        val fromWorkspaceId: String,
        val toWorkspaceId: String,
    ) : ServerFrame

    /** Per-session live config/state patch (mute toggles, shim connect, model/effort
     *  switches). Every field except [session] is optional — apply only what's present.
     *  Was silently dropped by natives before 2026-07-11 (no serializer) → stale
     *  model/effort pills until app restart. */
    @Serializable @SerialName("session_state")
    data class SessionState(
        val session: String,
        val mute: Boolean? = null,
        val connected: Boolean? = null,
        val model: String? = null,
        val reasoningLevel: String? = null,
        val fastMode: Boolean? = null,
        val permissionMode: String? = null,
        /** The session switched account (manually or on a usage limit). */
        val account: String? = null,
        val accountLabel: String? = null,
        /** Card #75: its lifecycle status changed (active once woken, suspended when put back to sleep). */
        val status: String? = null,
    ) : ServerFrame

    /** An account was added or removed: the cached GET /accounts is stale (no payload). */
    @Serializable @SerialName("accounts_changed")
    data object AccountsChanged : ServerFrame

    /**
     * The Agent list changed (created, killed/archived, made default, renamed). No payload — a
     * client showing the Agents screen reloads GET /api/pas.
     */
    @Serializable @SerialName("agents_changed")
    data object AgentsChanged : ServerFrame

    /** A port preview was made, changed or removed (#155): a client holding the previews (a Browser tab's routes) reloads them. */
    @Serializable @SerialName("proxy_created")
    data class ProxyCreated(val proxy: kotlinx.serialization.json.JsonObject? = null) : ServerFrame

    @Serializable @SerialName("proxy_updated")
    data class ProxyUpdated(val proxy: kotlinx.serialization.json.JsonObject? = null) : ServerFrame

    @Serializable @SerialName("proxy_removed")
    data class ProxyRemoved(val domain: String? = null) : ServerFrame

    /** #117: the host's applets (or their pins) changed. No payload: a client showing applets reloads GET /applets. */
    @Serializable @SerialName("applets_changed")
    data object AppletsChanged : ServerFrame

    /**
     * #190: these notifications were seen on some device (a chat read, a prompt answered, a tap or a swipe): take them
     * off this one. Each key is a push's `key` (`chat:<sessionId>`, `request:<id>`, `applet:…`, `channels:…`); see
     * [dev.supermux.push.NotificationKeys].
     */
    @Serializable @SerialName("notifications_cleared")
    data class NotificationsCleared(val keys: List<String>) : ServerFrame

    /**
     * #189: an applet's supermux.notify, for the desktop app (which has no push): it shows it as an OS notification
     * whose click opens the applet ([open] = `/a/<applet>/<place>`) and whose buttons run [actions]. Sent only when the
     * person's notification settings let it through. Phones and the web get it as a push instead and ignore this.
     */
    @Serializable @SerialName("applet_notice")
    data class AppletNotice(
        val applet: String,
        val title: String,
        val text: String,
        val open: String? = null,
        val actions: List<AppletNoticeAction> = emptyList(),
    ) : ServerFrame

    /** #183 Channels: a new or changed room message (edited, deleted, a reaction, a state moved). */
    @Serializable @SerialName("channels_message")
    data class ChannelsMessage(val room_id: String, val message: RoomMessage) : ServerFrame

    /** #183 Channels: a draft made or decided. */
    @Serializable @SerialName("channels_draft")
    data class ChannelsDraft(val draft: ChannelDraft) : ServerFrame

    /** An Agent's avatar changed (set_avatar or an edit on disk); [avatar] is the new hash, null = none. */
    @Serializable @SerialName("agent_avatar_changed")
    data class AgentAvatarChanged(val id: String = "", val avatar: String? = null) : ServerFrame

    /** Progress of a guided account login (POST /accounts/login); same shape as AccountLoginStateDto. */
    @Serializable @SerialName("account_login_state")
    data class AccountLoginState(
        val loginId: String = "",
        val agent: String = "",
        val phase: String = "",
        val url: String? = null,
        val code: String? = null,
        val needsCode: Boolean = false,
        val error: String? = null,
        val errorCode: String? = null,
        val account: AccountDto? = null,
    ) : ServerFrame

    /** The accounts settings changed (PUT /settings/accounts). */
    @Serializable @SerialName("accounts_settings")
    data class AccountsSettings(val autoSwitch: Boolean = false, val autoResume: Boolean = true, val compactBeforeWait: Boolean = false) : ServerFrame

    /** #92: a session's wait for a usage-limit reset was made, replaced or dropped ([wait] null). */
    @Serializable @SerialName("limit_wait")
    data class LimitWait(val session: String, val wait: LimitWaitDto? = null) : ServerFrame

    @Serializable @SerialName("agent_state")
    data class AgentState(
        val session: String,
        val phase: String,                 // legacy alias (idle|thinking|running|stalled)
        val state: String = "idle",        // idle | working | dead
        val working: Boolean = false,
        val detail: String? = null,        // thinking | running (when working)
        val tool: String? = null,
        val since: Long? = null,
        val workingSince: Long? = null,
        val waiting: Boolean = false,      // idle but background tasks still open
        val bgOpen: Int = 0,               // open background-task count
    ) : ServerFrame

    @Serializable @SerialName("agent_error")
    data class AgentError(
        val session: String,
        val errorType: String? = null,
        val errorMessage: String? = null,
    ) : ServerFrame

    /** [alert] (#163): whether the person's notification settings let this reply alert them; null from an older broker. */
    @Serializable @SerialName("message_append")
    data class MessageAppend(val session: String, val entry: LogEntry, val alert: Boolean? = null) : ServerFrame

    /** #163: the person's notification settings changed (on any device, or by an older mute path). */
    @Serializable @SerialName("notification_prefs")
    data class NotificationPrefsChanged(val prefs: NotificationPrefs) : ServerFrame

    // ── #79 Channels: accounts, rooms, requests and logins (Settings ▸ Channels, #182). Messages and drafts are the
    // Agent side's (#183) frames.

    /** An account was added or changed (status, label, a re-link); [capabilities] is its connector's, if open. */
    @Serializable @SerialName("channels_account")
    data class ChannelsAccountChanged(val account: ChannelAccount, val capabilities: ChannelCaps? = null) : ServerFrame

    @Serializable @SerialName("channels_account_removed")
    data class ChannelsAccountRemoved(val id: String) : ServerFrame

    @Serializable @SerialName("channels_room")
    data class ChannelsRoomChanged(val room: ChannelRoom) : ServerFrame

    @Serializable @SerialName("channels_room_removed")
    data class ChannelsRoomRemoved(val id: String) : ServerFrame

    /** A stranger's request, new or decided. */
    @Serializable @SerialName("channels_request")
    data class ChannelsRequestChanged(val request: ChannelRequest) : ServerFrame

    /** An account's login moved on: a fresh QR, a phone pairing code, done, or failed. */
    @Serializable @SerialName("channels_login")
    data class ChannelsLogin(
        val account: String,
        val step: String,
        val qr: String? = null,
        val code: String? = null,
        val expires_at: String? = null,
        val address_masked: String? = null,
        val error: String? = null,
    ) : ServerFrame

    /**
     * Card #76: more of a reply (or, `kind` "thinking", of the agent's thinking) while it is written. [at] is the
     * offset of [text] in the stream; `at` 0 is the whole text so far.
     */
    @Serializable @SerialName("reply_stream")
    data class ReplyStream(val session: String, val stream: String, val kind: String = "reply", val at: Int = 0, val text: String = "") : ServerFrame

    /** Card #76: a live stream ended with nothing stored for it: drop it. */
    @Serializable @SerialName("reply_stream_end")
    data class ReplyStreamEnd(val session: String, val stream: String) : ServerFrame

    /**
     * Read-status advance for one session. Broadcast when any device views a chat
     * (or POST /sessions/:id/read). Clients compare [last_read_at] to the last
     * message timestamp to decide unread (web/watch parity).
     */
    @Serializable @SerialName("session_read")
    data class SessionRead(
        val session: String,
        @SerialName("last_read_at") val lastReadAt: String,
    ) : ServerFrame

    @Serializable @SerialName("activity_append")
    data class ActivityAppend(val session: String, val event: ActivityEvent) : ServerFrame

    // One background task (bg shell / subagent / workflow) as mirrored from the
    // broker's BackgroundTaskStore. `kind`: shell | agent | workflow | task.
    @Serializable
    data class BgTask(
        val id: String,
        val kind: String = "task",
        val label: String = "",
        val startedAt: Long = 0,
        val status: String = "running",    // running | completed | failed
        val endedAt: Long? = null,
        val summary: String? = null,
        val callId: String? = null,        // launching tool_use id (broker plumbing)
    )

    @Serializable @SerialName("bg_tasks")
    data class BgTasks(val session: String, val tasks: List<BgTask> = emptyList()) : ServerFrame

    /** One subagent changed; [subagent] is its full latest view (upsert by id). */
    @Serializable @SerialName("subagent_update")
    data class SubagentUpdate(val session: String, val subagent: Subagent) : ServerFrame

    /** The session's subagent list was dropped (session archived/killed). */
    @Serializable @SerialName("subagents_cleared")
    data class SubagentsCleared(val session: String) : ServerFrame

    /** One of [session]'s councils changed; [council] is its full latest view (upsert by id). */
    @Serializable @SerialName("council_update")
    data class CouncilUpdate(val session: String, val council: CouncilView) : ServerFrame

    /** #146: a session's "compact before the limit" advice changed (null: none now). */
    @Serializable @SerialName("compact_advice")
    data class CompactAdvice(val session: String, val advice: CompactAdviceDto? = null) : ServerFrame

    /** #144: a session's compaction started ("in_progress") or ended (its line follows as a message_append). */
    @Serializable @SerialName("compaction")
    data class Compaction(
        val session: String,
        val id: String,
        val status: String,
    ) : ServerFrame

    /** How full a session's context window is (#144): pushed as the agent reports it. */
    @Serializable @SerialName("context_usage")
    data class ContextUsage(
        val session: String,
        val used: Long,
        val size: Long,
    ) : ServerFrame

    @Serializable @SerialName("commands_changed")
    data class CommandsChanged(
        val session: String,
        val commands: List<SlashCommand> = emptyList(),
        val resolved: Boolean = false,
    ) : ServerFrame

    /** Legacy: the per-session recursive watcher's pulse, removed from the broker. Kept decodable
     *  because an older broker still sends it; the app ignores it (the stale banner comes from
     *  [FsDir] folder subscriptions now). */
    @Serializable @SerialName("fs_changed")
    data class FsChanged(
        val session: String,
        /** Present since the workspaces change; null from an older broker. */
        val workspace: String? = null,
        val paths: List<String> = emptyList(),
    ) : ServerFrame

    /** Host fs service: a folder snapshot, or `unchanged` when the client's `since` is current. */
    @Serializable @SerialName("fs_dir")
    data class FsDir(
        val path: String,
        /** realpath of [path] (the broker's sharing key); null from an older broker. */
        val real: String? = null,
        val version: String,
        val entries: List<dev.supermux.net.FsEntry> = emptyList(),
        val unchanged: Boolean = false,
        val truncated: dev.supermux.fs.FsTruncated? = null,
    ) : ServerFrame

    /** The subscribed folder was deleted or moved; the broker dropped the subscription. */
    @Serializable @SerialName("fs_gone")
    data class FsGone(val path: String) : ServerFrame

    /** A subscription could not be made (ENOENT, EACCES, ENOTDIR, EINVAL, TOO_MANY_SUBS). */
    @Serializable @SerialName("fs_err")
    data class FsErr(val path: String, val code: String, val message: String = "") : ServerFrame

    /** The session's current walkthrough was created, replaced, or re-anchored. */
    @Serializable @SerialName("walkthrough_updated")
    data class WalkthroughUpdated(
        val sessionId: String,
        val walkthrough: Walkthrough,
    ) : ServerFrame

    /** One review-thread mutation, including live agent replies. */
    @Serializable @SerialName("review_comment")
    data class ReviewCommentFrame(
        val sessionId: String,
        val comment: ReviewComment,
    ) : ServerFrame

    /** #122 phase 4: a Browser tab comment stored, or the agent's answer to it (its pin follows). */
    @Serializable @SerialName("browser_comment")
    data class BrowserCommentFrame(
        val sessionId: String,
        val comment: dev.supermux.net.BrowserCommentDto,
    ) : ServerFrame

    // Finish job lifecycle: the broker broadcasts `{type:"finish_job",session,job}`
    // on every job state change (running → done|failed) — src/main.ts:onUpdate.
    @Serializable @SerialName("finish_job")
    data class FinishJobFrame(val session: String = "", val job: FinishJobDto? = null) : ServerFrame

    // Per-session git status delta: broker broadcasts `{type:"session_git",session,git}`
    // on every recompute — src/main.ts: gitStatusService onChange.
    @Serializable @SerialName("session_git")
    data class SessionGit(val session: String = "", val git: GitLiteStatusDto? = null) : ServerFrame

    // Display stream lifecycle: the broker broadcasts these on the control WS
    // (src/main.ts: `{type:"display_added",display}` / `{type:"display_removed",id}`).
    @Serializable @SerialName("display_added")
    data class DisplayAdded(val display: DisplayStream) : ServerFrame

    @Serializable @SerialName("display_removed")
    data class DisplayRemoved(val id: String) : ServerFrame

    // Usage snapshot: the broker broadcasts `{type:"usage_updated",usage}` to every web
    // client whenever the in-memory snapshot changes (any source). `usage` is the same
    // shape as GET /usage (UsageResponse + fetchedAt/source/refreshing).
    @Serializable @SerialName("usage_updated")
    data class UsageUpdated(val usage: UsageResponse) : ServerFrame

    @Serializable @SerialName("lsp_status")
    data class LspStatus(
        val session: String? = null,
        val path: String? = null,
        val supported: Boolean = false,
        val serverId: String? = null,
        val label: String? = null,
        val languageId: String? = null,
        val state: String? = null,
        val installLabel: String? = null,
        val requires: String? = null,
        val error: String? = null,
    ) : ServerFrame

    @Serializable @SerialName("lsp_ready")
    data class LspReady(val session: String, val serverId: String) : ServerFrame

    @Serializable @SerialName("lsp_error")
    data class LspError(
        val session: String? = null,
        val serverId: String? = null,
        val error: String? = null,
    ) : ServerFrame

    @Serializable @SerialName("lsp_rpc")
    data class LspRpcIn(val session: String, val serverId: String, val message: String) : ServerFrame

    @Serializable @SerialName("lsp_exit")
    data class LspExit(val session: String, val serverId: String) : ServerFrame

    @Serializable @SerialName("lsp_install_progress")
    data class LspInstallProgress(val serverId: String, val line: String = "") : ServerFrame

    @Serializable @SerialName("lsp_install_done")
    data class LspInstallDone(
        val serverId: String,
        val ok: Boolean = false,
        val error: String? = null,
    ) : ServerFrame

    @Serializable @SerialName("request_open")
    data class RequestOpen(val session: String, val request: PromptRequest) : ServerFrame

    @Serializable @SerialName("request_closed")
    data class RequestClosed(
        val session: String,
        val requestId: String,
        val outcome: String,
        /** What was actually chosen ("Allow always", "Reject — too risky"); absent on an older broker. */
        val answerLabel: String? = null,
        /** #143: who answered (a device name now, a user once supermux has users); absent when not known. */
        val answeredBy: String? = null,
    ) : ServerFrame

    /** Broker `{type:"error", reason}` — switch/respond failures surface here. */
    @Serializable @SerialName("error")
    data class Error(
        val reason: String = "",
        /** #104: the app's id of the send this refuses, when the broker names one (a send from an html card). */
        @SerialName("client_message_id") val clientMessageId: String? = null,
    ) : ServerFrame

    /**
     * #191: a session's `supermux browser …` command for one Browser tab ([view]) this device runs. [verb] is open,
     * navigate, read, click, type…; [args] its arguments as the CLI sent them. Answer with [ClientFrame.BrowserResult]
     * under the same [id].
     */
    @Serializable @SerialName("browser_cmd")
    data class BrowserCmd(
        val id: String,
        val view: String,
        val verb: String,
        val args: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap()),
        val session: BrowserCmdSession,
    ) : ServerFrame
}

/** #191: who sent a [ServerFrame.BrowserCmd]: the strip says "<name> is using this tab". */
@Serializable
data class BrowserCmdSession(val id: String, val name: String = "")

@Serializable
data class PromptRequestOption(
    val id: String,
    val label: String,
    val kind: String? = null,
    /**
     * Secondary text under a question option. Already on the wire: the broker's question body is
     * the JSON-stringified question list and each option there carries the agent's `description`
     * (AskUserQuestion sends one). Absent on permission options and on older brokers.
     */
    val description: String? = null,
)

@Serializable
data class PromptRequest(
    val requestId: String,
    val kind: String,
    val title: String = "",
    val body: String = "",
    val options: List<PromptRequestOption> = emptyList(),
    val allowFreeText: Boolean = false,
    val blocking: Boolean = true,
    /** Set when a subagent (not the parent) is asking; see [Subagent.id]. */
    val subagentId: String? = null,
    val subagentName: String? = null,
    val subagentDescription: String? = null,
    /**
     * #143: the agent's own reason for asking, in its words (Claude Code's decision_reason, e.g. a safety check that
     * asks even in bypassPermissions). Absent when the agent gave none, and on older brokers.
     */
    val reason: String? = null,
)

/** One question inside a `kind=question` request. Broker JSON-stringifies the list into [PromptRequest.body]. */
@Serializable
data class PromptQuestion(
    val id: String,
    val prompt: String = "",
    val header: String? = null,
    val multiSelect: Boolean = false,
    val allowFreeText: Boolean = false,
    val options: List<PromptRequestOption> = emptyList(),
)

private val promptQuestionJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

fun PromptRequest.parsedQuestions(): List<PromptQuestion> {
    if (kind != "question" || body.isBlank()) return emptyList()
    return runCatching { promptQuestionJson.decodeFromString<List<PromptQuestion>>(body) }.getOrDefault(emptyList())
}

@Serializable
sealed interface ClientFrame {
    @Serializable @SerialName("inbound")
    data class Inbound(val session: String, val text: String) : ClientFrame

    @Serializable @SerialName("presence")
    data class Presence(val present: Boolean, val session: String? = null) : ClientFrame

    /** Which chat the user is foregrounding (null = the session list) + whether the app is
     *  visible. The broker's viewing-tracker uses it to suppress a push for a chat you're
     *  already looking at (parity with the web `useViewing` composable). NOTE: `session` has
     *  NO default — kotlinx omits a property that equals its default, and the broker rejects a
     *  frame with a MISSING `session`; a null session (on the list) MUST serialize as
     *  `"session":null`. */
    /**
     * Which chat(s) this device is looking at, so the broker can suppress their
     * pushes.
     *
     * [session] deliberately has NO default — the broker rejects a frame without
     * it, and a null session (sitting on the list) must serialize as
     * `"session":null` rather than vanish.
     *
     * [sessions] is the multi-chat form: a client that shows several chats at
     * once (the desktop workspace layout) sends the whole visible set here, and
     * the broker replaces its set atomically. Senders should ALSO fill [session]
     * with one of them — an older broker ignores [sessions] and still gets
     * correct single-chat behaviour. Bare `Viewing(s, true)` always means
     * "viewing exactly s", so single-session clients need no change.
     */
    @Serializable @SerialName("viewing")
    data class Viewing(
        val session: String?,
        val visible: Boolean,
        val sessions: List<String>? = null,
    ) : ClientFrame

    /**
     * Card #62: live text (`reply_stream`) for [sessions] without their being on screen: the assistant overlay
     * floats its Agent's reply over other apps as it is written. Replaces the last such set. Unlike [Viewing] it
     * is presence for nothing, so nothing is read and pushes still go out. An older broker ignores it, and the
     * overlay shows the stored reply instead.
     */
    @Serializable @SerialName("live")
    data class Live(val sessions: List<String>) : ClientFrame

    @Serializable @SerialName("set_permission_mode")
    data class SetPermissionMode(val session: String, val mode: String) : ClientFrame

    @Serializable @SerialName("request_respond")
    data class RequestRespond(
        val session: String,
        val requestId: String,
        val answer: JsonObject,
    ) : ClientFrame

    @Serializable @SerialName("send")
    data class Send(
        val session: String,
        @OptIn(ExperimentalSerializationApi::class)
        @EncodeDefault(EncodeDefault.Mode.ALWAYS) val op: String = "reply",
        val args: SendArgs,
        /** Card #75: the app's own id for this message (`web-<uuid>`); the broker logs and dedupes it under it. */
        @SerialName("client_message_id") val clientMessageId: String? = null,
    ) : ClientFrame

    @Serializable @SerialName("fs_sub")
    data class FsSub(val path: String, val since: String? = null) : ClientFrame

    /** App log lines for the broker's log; category "perf" is the load-time trace (card #54). */
    @Serializable @SerialName("client_logs")
    data class ClientLogs(val entries: List<ClientLogEntry>, val meta: JsonObject? = null) : ClientFrame

    @Serializable @SerialName("fs_unsub")
    data class FsUnsub(val path: String) : ClientFrame

    @Serializable @SerialName("lsp_status_query")
    data class LspStatusQuery(val session: String, val path: String) : ClientFrame

    @Serializable @SerialName("lsp_open")
    data class LspOpen(val session: String, val serverId: String) : ClientFrame

    @Serializable @SerialName("lsp_rpc")
    data class LspRpcOut(val session: String, val serverId: String, val message: String) : ClientFrame

    @Serializable @SerialName("lsp_install")
    data class LspInstall(val serverId: String) : ClientFrame

    @Serializable @SerialName("lsp_close")
    data class LspClose(val session: String, val serverId: String) : ClientFrame

    /** #191: the answer to [ServerFrame.BrowserCmd] [id]: a [value], or an [error] with a [code] the CLI turns into its exit. */
    @Serializable @SerialName("browser_result")
    data class BrowserResult(
        val id: String,
        val ok: Boolean,
        val value: kotlinx.serialization.json.JsonElement? = null,
        val error: String? = null,
        val code: String? = null,
        val hint: String? = null,
    ) : ClientFrame

    /**
     * #191: the Browser tabs this device can run for sessions now ([views], their ids), whether it can at all ([drive]:
     * false on the web app), and what each is doing (`acting`, `paused`, `waiting`). Sent when that changes.
     */
    @Serializable @SerialName("browser_live")
    data class BrowserLive(
        val views: List<String>,
        val drive: Boolean,
        val platform: String? = null,
        val states: Map<String, String> = emptyMap(),
    ) : ClientFrame

    /** #191: the user pressed Stop on [view] while [session] used it: refuse it there until their next message to it. */
    @Serializable @SerialName("browser_stop")
    data class BrowserStop(val view: String, val session: String) : ClientFrame
}

/** One `client_logs` entry: [ts] is the app's own clock (ms since launch for "perf"). */
@Serializable
data class ClientLogEntry(val category: String, val event: String, val ts: Long, val data: JsonObject? = null)

/** How full an agent's context window is (#144): tokens in use of the model's window. */
@Serializable
data class ContextUsageDto(val used: Long, val size: Long)

/** #144: whether the agent can Compact on request, and whether its Compact takes a note on what to keep. */
@Serializable
data class SessionCapabilitiesDto(val compact: Boolean = false, val compactNote: Boolean = false)

/** #144: a "Compacted" line. [status]: completed | failed | cancelled. Sizes in tokens, where the agent says. */
@Serializable
data class CompactionDto(
    val status: String,
    val before: Long? = null,
    val after: Long? = null,
    /** manual (the user's Compact) or auto (the agent's own). */
    val trigger: String? = null,
    /** What the user asked to keep. */
    val note: String? = null,
    /** The summary the agent kept (Claude). */
    val summary: String? = null,
    val error: String? = null,
    /** Who started it: a paired device (by name), supermux (#146's automatic Compact) or the agent itself. */
    val actor: CompactionActorDto? = null,
)

/** [kind]: device | supermux | agent; [name] for a device. */
@Serializable
data class CompactionActorDto(val kind: String, val name: String? = null)

/** #146: the 5-hour window is [usedPct] full and resets at [resetsAt] (epoch ms); [auto]: at 95%+, where the opt-in mode acts. */
@Serializable
data class CompactAdviceDto(val usedPct: Int, val resetsAt: Long, val auto: Boolean = false)

/** #189: one button of an [ServerFrame.AppletNotice]: one of the applet's declared actions, with its arguments. */
@Serializable
data class AppletNoticeAction(
    val action: String,
    val title: String,
    val args: kotlinx.serialization.json.JsonObject? = null,
    val confirm: Boolean = false,
)

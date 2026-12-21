package dev.supermux.net

import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.head
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.put
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.readUTF8Line
import dev.supermux.media.RangeResult
import dev.supermux.util.PerfTrace
import dev.supermux.proto.ClientLogEntry
import dev.supermux.proto.LayoutNodeDto
import dev.supermux.proto.LogEntry
import dev.supermux.proto.AccountPatch
import dev.supermux.proto.AccountResponse
import dev.supermux.proto.ApproveBody
import dev.supermux.proto.ChannelAccount
import dev.supermux.proto.ChannelAccountSetup
import dev.supermux.proto.ChannelAccountSetupResponse
import dev.supermux.proto.ChannelChatInfo
import dev.supermux.proto.ChannelChatsResponse
import dev.supermux.proto.ChannelsSnapshot
import dev.supermux.proto.CreateAccountBody
import dev.supermux.proto.LoginBody
import dev.supermux.proto.NewRoom
import dev.supermux.proto.NotificationPrefs
import dev.supermux.proto.RoomPatch
import dev.supermux.proto.NotificationPrefsPatch
import dev.supermux.proto.ProjectDto
import dev.supermux.proto.SlashCommand
import dev.supermux.proto.ViewDto
import dev.supermux.proto.WorkspaceDto
import dev.supermux.push.NativePushRegistration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.Clock

// ─── DTOs ────────────────────────────────────────────────────────────────────

/** GET /pair.json?t=<token> → confirmed device bearer + its display name. */
@Serializable
data class PairJsonResult(val token: String = "", val name: String = "")

/** GET /me → bearer-validity probe. paired=true with the device name when the token is good. */
@Serializable
data class MeResult(val paired: Boolean = false, val device: String? = null, val relayUrl: String? = null)

/**
 * What GET /me says about this client's token (#200). [Rejected] only when the BROKER itself answered 401 with
 * `{"paired":false}`: a relay with the computer away, a captive portal or a timeout is [Unknown], never a reason
 * to tell the user to pair again.
 */
sealed interface TokenCheck {
    data class Accepted(val me: MeResult) : TokenCheck
    data object Rejected : TokenCheck
    data object Unknown : TokenCheck
}

/** GET /host → public broker identity (spec §3.3). `platform`/`version` are present only for
 *  an authed caller; unauthenticated pairing/adoption probes get identity fields only. */
@Serializable
data class HostIdentity(
    val hostId: String = "",
    val name: String = "",
    val protocolVersion: Int = 0,
    val platform: String? = null,
    val version: String? = null,
    /** Local-only (direct loopback callers): version + commit, e.g. "1.5.0 (abc1234)". */
    val build: String? = null,
    /** Local-only: "binary" | "source" | "docker". */
    val mode: String? = null,
    /** Local-only: "desktop" when the desktop app manages this broker. */
    val managedBy: String? = null,
    /** Local-only: the broker's state dir. */
    val stateDir: String? = null,
    /** Local-only, legacy: false when the broker found no usable git. Prefer [requirements]. */
    val gitAvailable: Boolean? = null,
    /** Authed and local callers: what this computer still needs to run agents. Null from an older broker. */
    val requirements: HostRequirements? = null,
    /** Authed and local callers: "Keep this computer awake". Null from an older broker. */
    val keepAwake: KeepAwakeState? = null,
    /** Authed and local callers: a broker run from a checkout that moved under it. Null otherwise, or from an older broker. */
    val checkoutMoved: CheckoutMoved? = null,
)

/**
 * `GET /host`'s `checkoutMoved`: the broker runs from a checkout whose HEAD moved since it started ([runs] → [checkout],
 * short commits), so what it starts now loads code it does not run. [message] is the sentence the apps show. A warning:
 * the broker refuses nothing.
 */
@Serializable
data class CheckoutMoved(val runs: String = "", val checkout: String = "", val message: String = "")

/**
 * "Keep this computer awake" on a host (spec "Keep the computer awake while hosting"): `GET /host`'s
 * `keepAwake`, `GET|PUT /settings/keep-awake` and the `keep_awake` frame. [enabled] and
 * [onBattery] are the settings ("Also on battery"); [active] says the inhibitor holds right now;
 * [supported] is false where the computer has no way to hold one. [reason] says why it isn't held
 * although enabled, and [reasonCode] tells the cases apart: "unsupported", "denied" (the desktop
 * refused every inhibitor; [hint] names the fix; [retrying] while the broker keeps trying, e.g.
 * "Waiting for you to log in…" at boot), "gave_up" (it kept exiting) or "on_battery".
 * Only the host computer itself may change it: the broker answers a PUT from anywhere else with 403.
 */
@Serializable
data class KeepAwakeState(
    val enabled: Boolean = false,
    val onBattery: Boolean = true,
    val active: Boolean = false,
    val supported: Boolean = true,
    val reason: String? = null,
    val reasonCode: String? = null,
    val hint: String? = null,
    /** "denied" on Linux: the broker keeps re-trying (e.g. until the desktop session starts). */
    val retrying: Boolean = false,
) {
    companion object {
        const val REASON_DENIED = "denied"
        const val REASON_UNSUPPORTED = "unsupported"
        const val REASON_GAVE_UP = "gave_up"
        const val REASON_ON_BATTERY = "on_battery"
    }
}

/**
 * Anonymous telemetry on this host (TELEMETRY.md): `GET|PUT /settings/telemetry` and the `telemetry`
 * frame. [source] is why it is on or off: "env" (an environment variable on the host), "build" (an
 * automated test broker, which never sends), "setting" (the toggle) or "default".
 */
@Serializable
data class TelemetryState(val enabled: Boolean = false, val source: String = "default", val noticeShown: Boolean = false)

@Serializable
data class TelemetryPatch(val enabled: Boolean)

/** `GET /settings/telemetry/recent`: the last 50 events, exactly as sent (or queued), newest first. */
@Serializable
data class TelemetryRecent(val events: List<kotlinx.serialization.json.JsonObject> = emptyList())

/** PUT /settings/keep-awake body: only the fields that change (explicitNulls=false omits the rest). */
@Serializable
data class KeepAwakePatch(val enabled: Boolean? = null, val onBattery: Boolean? = null)

/**
 * The broker's git requirement (spec "Git is required for hosting agents"). [install] says what
 * the one-click action does on that computer: "xcode-select" (macOS), "winget" (Windows),
 * "browser" (Windows without winget: the Git download page opens there), or "manual" (Linux: no
 * button; follow [hint]).
 */
@Serializable
data class GitRequirement(
    val ok: Boolean = true,
    val install: String = INSTALL_MANUAL,
    val hint: String = "",
    /** A tracked install (winget) is running on that computer now. */
    val installing: Boolean = false,
    /** The last tracked install ended without git (declined, cancelled or failed). */
    val installError: String? = null,
    /** What the running install does differently (e.g. MinGit failed and winget is the fallback). */
    val installNote: String? = null,
) {
    /** Is there a one-click install on that computer? */
    val installable: Boolean get() = install != INSTALL_MANUAL

    companion object {
        const val INSTALL_XCODE_SELECT = "xcode-select"
        const val INSTALL_WINGET = "winget"
        /** Windows: MinGit unpacked for this user, no UAC prompt. */
        const val INSTALL_MINGIT = "mingit"
        const val INSTALL_BROWSER = "browser"
        const val INSTALL_MANUAL = "manual"
    }
}

/** What a host still needs to run agents: `GET /host`'s `requirements` and the `host_requirements` frame. */
@Serializable
data class HostRequirements(val git: GitRequirement = GitRequirement()) {
    /** The host has no git: git features (worktrees, diffs, change status) are off. */
    val gitMissing: Boolean get() = !git.ok
}

/**
 * POST /system/install-git: `{ok:true}` when the installer started on that computer (or git is
 * already there), `{ok:true, inProgress:true}` while one is already up (the broker debounces),
 * 400 `{error:"manual", hint}` where there is no one-click install.
 */
@Serializable
data class InstallGitResult(
    val ok: Boolean = false,
    val alreadyInstalled: Boolean = false,
    val inProgress: Boolean = false,
    val error: String? = null,
    val hint: String? = null,
)

/** POST /pair/claim body — a one-time claimSecret + this device's chosen display name. */
@Serializable
data class PairClaimBody(val claimSecret: String, val deviceName: String)

/** POST /pair/claim → the minted device bearer plus the host's identity, so the client can
 *  verify `host.hostId` matches the scanned QR before persisting (spec §3.4). On a brand-new
 *  broker the trust-on-first-connect branch may omit `host`. */
@Serializable
data class PairClaimResult(
    val host: HostIdentity? = null,
    val deviceToken: String = "",
    val name: String = "",
)

/** POST /pair/claim body with no secret — trust-on-first-connect from a browser. */
@Serializable
data class SecretlessClaimBody(val name: String)

/**
 * `POST /pair/claim` WITHOUT a secret (src/channels/web/index.ts:1741) — a different shape from
 * [PairClaimResult]: no host, no bearer (the broker answers with a session cookie instead).
 * `paired=false` + [error] is what a broker that already has a device says, via 403.
 */
@Serializable
data class SecretlessClaimResult(val paired: Boolean = false, val name: String = "", val error: String? = null)

@Serializable
data class AppConfigDto(
    val webPublicUrl: String = "",
    val telegramConfigured: Boolean = false,
    val claudeConfigured: Boolean = false,
    val anthropicConfigured: Boolean = false,
    val codexConfigured: Boolean = false,
    val cursorConfigured: Boolean = false,
    val geminiConfigured: Boolean = false,
    val onboarded: Boolean = false,
    /** Broker STT engine for mic audio (codex-realtime | claude-voice | whisper).
     *  null = broker default (codex-realtime). */
    val voiceSttEngine: String? = null,
    /** Direct-API engine for voice cleanup (codex | opencode-zen | opencode-go |
     *  cursor | claude). null = broker default (codex). */
    val voiceCleanupEngine: String? = null,
    /** Model the cleanup engine uses. null/empty = that engine's own default. */
    val voiceCleanupModel: String? = null,
    /** Read-aloud backend: platform (OS TTS) | codex (ChatGPT pronunciation). null = platform. */
    /** #72: Source Control's Commit ▾ pick (commit | push | sync) and its "no staged changes" answer (ask | always | never). */
    val gitPostCommit: String? = null,
    val gitSmartCommit: String? = null,
    /** #72 v5: Create Pull Request with unpushed commits: "ask" (default) or "always" push first. */
    val gitPrPush: String? = null,
    val voiceTtsEngine: String? = null,
    /** ISO-639-1 codes the user dictates in (e.g. ["tr", "en"]). null/empty = auto-detect. */
    val voiceLanguages: List<String>? = null,
    /** Probed, not stored: the broker has a ChatGPT (Codex) login its codex STT can use. Decides
     *  the default dictation mode on a device that also has an on-device recogniser. */
    val voiceCodexAvailable: Boolean = false,
    /** Probed, not stored: the configured STT engine is fast enough for live partial passes. */
    val voiceLivePartials: Boolean = false,
    /** Probed, not stored: the broker takes live dictation as a stream (`/transcribe/stream`) —
     *  it hears the pauses and owns the text, so the app only sends audio. */
    val voiceStreaming: Boolean = false,
)

@Serializable
data class CuratorConfig(
    val enabled: Boolean = false,
    val hour: Int = 1,
    val minute: Int = 0,
    /** Agent kind for the nightly curator session (claude/codex/cursor/opencode/grok/antigravity). */
    val agent: String = "claude",
    /** Optional model id; null → agent default. */
    val model: String? = null,
    /** Optional thinking/effort level; null → agent default. */
    val reasoningLevel: String? = null,
)

@Serializable
data class CuratorSettingsResponse(
    val config: CuratorConfig = CuratorConfig(),
    val nextRun: String? = null,
)

@Serializable
data class DeviceDto(
    val name: String,
    val created_at: String? = null,
    val last_seen_at: String? = null,
    /** True on the device whose token made the request ("This device"); an older broker leaves it out → false. */
    val current: Boolean = false,
)

@Serializable
data class ArchivedDto(
    val id: String,
    val name: String,
    val workdir: String = "",
    val agent: String = "claude",
    val killed_at: String? = null,
    val repo_root: String? = null,
    /** "personal_assistant" for an archived Agent; null on an older broker. */
    val role: String? = null,
    /** An archived Agent's avatar content hash. */
    val avatar: String? = null,
)

@Serializable
data class ModelInfo(
    val id: String,
    val displayName: String,
    /** Fast mode is offered on this model (GET /agents/models only). */
    val supportsFast: Boolean = false,
)

/** #144: GET /sessions/<id>/context. [breakdown] only where the agent reports one (Claude, Grok). */
@Serializable
data class SessionContextDto(
    val context: dev.supermux.proto.ContextUsageDto? = null,
    val breakdown: ContextBreakdownDto? = null,
    /** Tools this chat called, most first; a Skill call as `Skill:<skill>`. Counted since the broker started. */
    val used: List<ToolUseDto> = emptyList(),
)

@Serializable
data class ContextBreakdownDto(
    val used: Long,
    val size: Long,
    /** Where the agent compacts by itself, when it says. */
    val threshold: Long? = null,
    val categories: List<ContextCategoryDto> = emptyList(),
    val mcpTools: List<McpToolCostDto> = emptyList(),
    val mcpInstructions: List<McpInstructionsCostDto> = emptyList(),
    val skills: List<SkillCostDto> = emptyList(),
    val memoryFiles: List<MemoryFileCostDto> = emptyList(),
)

/** [kind]: used | deferred (loaded on use, not counted) | buffer | free. */
@Serializable data class ContextCategoryDto(val id: String, val name: String, val tokens: Long, val kind: String)
@Serializable data class McpToolCostDto(val server: String, val name: String, val tokens: Long, val loaded: Boolean = true)
@Serializable data class McpInstructionsCostDto(val server: String, val tokens: Long)
@Serializable data class SkillCostDto(val name: String, val tokens: Long, val source: String? = null)
@Serializable data class MemoryFileCostDto(val path: String, val type: String? = null, val tokens: Long)
@Serializable data class ToolUseDto(val name: String, val count: Int)

@Serializable
data class ModelsResponse(
    val agent: String,
    val current: String? = null,
    val models: List<ModelInfo> = emptyList(),
)

/** GET /models?agent= → models pickable in the launcher (no session yet). */
@Serializable
data class LauncherModels(val models: List<ModelInfo> = emptyList())

@Serializable
data class ReasoningLevel(val id: String, val description: String? = null)

@Serializable
data class ReasoningResponse(
    val agent: String,
    val current: String? = null,
    val levels: List<ReasoningLevel> = emptyList(),
    val visible: Boolean = true,
)

/** Reasoning levels on offer and whether the picker shows (the GET /reasoning-levels rule). */
@Serializable
data class ReasoningOptions(val levels: List<ReasoningLevel> = emptyList(), val visible: Boolean = false)

/** One installed agent in GET /agents/models: its models plus reasoning for Default and per model. */
@Serializable
data class AgentModels(
    val kind: String,
    val models: List<ModelInfo> = emptyList(),
    /** Fast mode with no model picked (the agent's Default). */
    val fast: Boolean = false,
    val reasoning: ReasoningOptions = ReasoningOptions(),
    val modelReasoning: Map<String, ReasoningOptions> = emptyMap(),
    /** #161: the effort this user last picked for the agent, on any device (null = never: the agent's own default). */
    val lastEffort: String? = null,
) {
    /** The reasoning for [model] (null = Default), as GET /reasoning-levels would answer it. */
    fun reasoningFor(model: String?): ReasoningOptions = model?.let { modelReasoning[it] } ?: reasoning

    /** Whether [model] (null = Default) offers fast mode. */
    fun fastFor(model: String?): Boolean =
        if (model == null) fast else models.firstOrNull { it.id == model }?.supportsFast == true
}

/**
 * GET /agents/models — the launcher's per-host model catalog, cached by [dev.supermux.state.HostStore]
 * and refetched only on the broker's `agent_models_changed` frame (or a reconnect).
 */
@Serializable
data class AgentModelsResponse(val agents: List<AgentModels> = emptyList()) {
    fun agent(kind: String): AgentModels? = agents.firstOrNull { it.kind == kind }
}

@Serializable
data class SpawnRequest(
    val workdir: String,
    val name: String? = null,
    val agent: String? = null,
    val model: String? = null,
    /** Run the session in an isolated git worktree (only honored when the workdir is an eligible repo). */
    val worktree: Boolean? = null,
    /** Base branch the worktree is cut from (defaults to the repo's current branch when null). */
    val baseBranch: String? = null,
    /** Reasoning ("thinking") effort to start the session at (agent-specific; ignored when unsupported). */
    val reasoningLevel: String? = null,
    /** Catalog permission-mode id for the chosen agent (absent = broker default). */
    val permissionMode: String? = null,
    /** Absent = Auto: the broker picks the agent's account with the most room left. "<agent>:system" = the system login. */
    val account: String? = null,
    /** draft | in_progress — draft creates without spawning an agent process. */
    val userStatus: String? = null,
    /**
     * Join an existing workspace instead of getting a fresh one.
     *
     * Absent, the broker calls createForSession and the session lands in a NEW
     * workspace. Present, it calls addChatSession and the session joins this one,
     * sharing its work tree — spec decision 5. The broker has accepted this since
     * Phase 1b; the client simply had no field to send it in.
     */
    val workspaceId: String? = null,
    /**
     * The pending chat tab (a chat view with no sessionId yet) in [workspaceId] that this session
     * fills. The broker binds that tab instead of adding a second chat view beside it.
     */
    val viewId: String? = null,
    /**
     * Already-uploaded file_ids that ride with [firstMessage]: the launcher uploads its staged
     * files BEFORE the spawn so the broker owns the whole first turn (text + files).
     */
    val firstAttachments: List<String>? = null,
    /** Composer body when [userStatus] is draft (broker camelCase on POST body). */
    val draftPayload: DraftPayloadDto? = null,
    /**
     * Source session id for "Continue in new conversation": broker reuses that session's
     * display-name base and worktree metadata (repo_root, session_branch) instead of deriving
     * a name from the workdir basename (often a uuid under ~/.mux/worktrees).
     */
    val inheritFrom: String? = null,
    /**
     * First user turn the broker delivers after the session is live (continue
     * handoff). The client must not also WS-send this text — that raced spawn.
     */
    val firstMessage: String? = null,
    /** Card #75: the app's own id for [firstMessage] (`web-<uuid>`), the one the broker logs it under. */
    @SerialName("client_message_id") val clientMessageId: String? = null,
    /** #152: what the launcher picked; it wins over [worktree] and [baseBranch]. */
    val source: SessionSourceBody? = null,
)

/** Draft composer payload on POST /sessions (mirrors web draftPayload). */
@Serializable
data class DraftPayloadDto(
    val text: String? = null,
    val attachments: List<DraftAttachmentDto>? = null,
)

@Serializable
data class DraftAttachmentDto(
    val file_id: String,
    val name: String? = null,
    val mime: String? = null,
    val size: Long? = null,
    val kind: String? = null,
)

@Serializable
data class ReorderSessionsBody(val orderedIds: List<String>)

@Serializable
data class LinkPosterBody(val poster_file_id: String)

@Serializable
data class WorkspacesResponse(val workspaces: List<WorkspaceDto> = emptyList())

@Serializable
data class CreateWorkspaceBody(
    val name: String? = null,
    val workdir: String,
    val worktree: Boolean? = null,
    val baseBranch: String? = null,
)

@Serializable
data class PatchWorkspaceBody(
    val name: String? = null,
    val layout: LayoutNodeDto? = null,
    val activeViewId: String? = null,
)

@Serializable
data class AddViewBody(
    val kind: String,
    val state: JsonObject,
    val id: String? = null,
    val title: String? = null,
    val groupId: String? = null,
)

/** A session closed in a workspace (#135): what its New tab page lists to reopen. */
@Serializable
data class ClosedSessionDto(val id: String, val name: String, val agent: String, val closedAt: String? = null)

@Serializable
data class ClosedSessionsResponse(val sessions: List<ClosedSessionDto> = emptyList())

@Serializable
data class ReopenClosedSessionBody(val groupId: String? = null)

@Serializable
data class PatchViewBody(
    val title: String? = null,
    val state: JsonObject? = null,
)

@Serializable
data class MoveViewBody(
    val toWorkspaceId: String,
    val toGroupId: String? = null,
)

@Serializable
data class ReorderWorkspacesBody(val orderedIds: List<String>)

/** GET /project-catalog */
@Serializable
data class ProjectCatalogResponse(val projects: List<ProjectDto> = emptyList())

@Serializable
data class ProjectNameBody(val name: String)

@Serializable
data class ReorderProjectsBody(val orderedIds: List<String>)

@Serializable
data class ProjectLocationBody(val path: String)

@Serializable
data class MoveProjectLocationBody(val projectId: String)

@Serializable
data class SubagentMessageBody(val text: String)

/**
 * Answer of POST /sessions/<id>/subagents/<subagentId>/{message,stop}. [via] is `direct` (the
 * child got it now) or `relay` (a parent turn forwards it) on a sent message. A refusal
 * (409 unsupported / 400 / 404) comes back as `ok=false` with the broker's [error].
 */
@Serializable
data class SubagentActionResult(
    val ok: Boolean = false,
    val via: String? = null,
    val error: String? = null,
)

/** The 409 body of POST /project-catalog/:id/locations. */
@Serializable
private data class ProjectLocationConflictBody(val error: String? = null, val projectId: String? = null)

@Serializable
data class SpawnResponse(
    val id: String = "",
    val name: String,
    val workdir: String,
    val agent: String,
    val model: String? = null,
    val permissionMode: String? = null,
)

@Serializable
data class UploadResponse(
    val file_id: String,
    val size: Long = 0,
    val mime: String = "",
    val name: String = "",
)

/** POST /upload/init → a new resumable upload handle + the server-dictated chunk size. */
@Serializable
data class InitResponse(val upload_id: String, val offset: Long = 0, val chunk_size: Long = 0)

/** PATCH /upload/<id> → either the new byte offset, or (on the final chunk) the
 *  finalized attachment. `file_id != null` means the upload is complete. */
@Serializable
data class PatchResponse(
    val offset: Long? = null,
    val file_id: String? = null,
    val size: Long = 0,
    val mime: String = "",
    val name: String = "",
)

@Serializable
private data class InitRequest(
    val session: String, val mime: String, val name: String,
    val kind: String? = null, val total_size: Long,
)

/** POST /sessions/<id>/transcribe → cleaned composer text. `degraded`=true means cleanup
 *  was skipped/failed and `text` is the raw whisper draft. */
@Serializable
data class TranscribeResponse(
    val text: String = "",
    val degraded: Boolean = false,
    /** A live partial pass the broker declined (its STT engine is too slow for one). */
    val skipped: Boolean = false,
    /** Live pass: the offset [text] starts at — the requested cut, or 0 for the whole clip. */
    val fromMs: Long = 0,
    /** Live pass: the whole clip's length as the broker measured it. */
    val durationMs: Long? = null,
    /** Live pass: [text] is the complete dictated text (merged with `previousText`). */
    val full: Boolean = false,
    /** Live pass: the words this pass added — what `/transcribe/edit` checks for a spoken edit. */
    val added: String? = null,
)

/** POST /transcribe/edit → the edited text, or null when the new words were dictation. */
@Serializable
data class DictationEditResponse(val text: String? = null)

@Serializable
private data class DictationEditBody(val text: String, val newWords: String)

/** GET/PUT /config/voice-glossary → { glossary: [...] }. */
@Serializable
data class GlossaryResponse(val glossary: List<String> = emptyList())

@Serializable
data class ProxyDto(
    val domain: String,
    val sessionName: String = "",
    val port: Int = 0,
    val createdAt: String? = null,
    val isPublic: Boolean = false,
    /// Canonical URL built by the broker (subdomain or /p/<slug>/ sub-path).
    val url: String? = null,
)

@Serializable
data class CreateProxyResponse(
    val url: String = "",
    val domain: String = "",
    val port: Int = 0,
)

/** The cookie the broker asks a Browser tab to keep (#105 car 2): its preview-only token, for this host's previews. */
@Serializable
data class PreviewCookieDto(
    val name: String,
    val value: String,
    val url: String,
    val path: String = "/",
    val domain: String? = null,
    val httpOnly: Boolean = true,
    val secure: Boolean = true,
    val sameSite: String = "Lax",
    val maxAge: Long? = null,
)

/** POST /devices/preview-token's answer. */
@Serializable
data class PreviewTokenResponse(val token: String, val cookie: PreviewCookieDto)

/** GET /html/<id>'s answer (#104): an html card's page text. */
@Serializable
data class HtmlPageDto(val id: String, val html: String)

/** GET /proxies/by-port's answer: the host's by-port preview URL, `{port}` standing for the port. */
@Serializable
data class ByPortDto(val url: String)

/** POST /devices → one-time pairing URL for a freshly minted device token. */
@Serializable
data class AddDeviceResponse(val url: String = "", val name: String = "")

/**
 * GET /me → paired status and the broker's relays. `relayUrl` is the connectivity relay when one is
 * on, and the push relay on an older broker without one; `pushRelayUrl` is always the push relay
 * (card #86).
 */
@Serializable
data class MeResponse(
    val paired: Boolean = false,
    val device: String? = null,
    val relayUrl: String? = null,
    val pushRelayUrl: String? = null,
)

// ─── Usage (GET /usage → fetchAllUsage) ──────────────────────────────────────
// `resetsAt` is an ISO string for Claude but epoch-seconds for Codex, so each
// provider gets its own window type (kotlinx.serialization can't union them).
@Serializable
data class ClaudeWindow(val used: Double = 0.0, val resetsAt: String? = null)

@Serializable
data class ClaudeExtraUsage(
    val enabled: Boolean = false,
    val monthlyLimit: Double = 0.0,
    val usedCredits: Double = 0.0,
    val currency: String = "",
)

/** One banked usage-limit reset grant (Claude Code's `/limit-reset`). [endsAtIso] is the use-by date. */
@Serializable
data class ClaudeResetGrant(
    val id: String = "",
    val label: String = "",
    val resetsTotal: Int = 0,
    val resetsLeft: Int = 0,
    val startsAtIso: String? = null,
    val endsAtIso: String? = null,
    /** Limit windows one use refills (five_hour, seven_day, …). */
    val clears: List<String> = emptyList(),
    val paused: Boolean = false,
    val usableNow: Boolean = false,
    /** true = only usable while at a limit; false = usable any time. */
    val useRequiresLimit: Boolean = true,
)

@Serializable
data class ClaudeResets(
    val eligible: Boolean = false,
    val ineligibleReason: String? = null,
    val atLimit: Boolean = false,
    val grants: List<ClaudeResetGrant> = emptyList(),
    /** The grant a redeem spends next; null when none is usable right now. */
    val nextGrantId: String? = null,
    val resetsLeft: Int = 0,
    val cooldownUntilIso: String? = null,
)

@Serializable
data class ClaudeUsage(
    val fiveHour: ClaudeWindow = ClaudeWindow(),
    val sevenDay: ClaudeWindow = ClaudeWindow(),
    // Per-model weekly caps: null when Anthropic returns no such limit (row hidden).
    val sevenDaySonnet: ClaudeWindow? = null,
    val sevenDayFable: ClaudeWindow? = null,
    val extraUsage: ClaudeExtraUsage? = null,
    /** Banked limit resets; null on an account without the program or an older broker. */
    val resets: ClaudeResets? = null,
)

@Serializable
data class CodexWindow(
    val id: String = "",
    val used: Double = 0.0,
    val resetsAt: Double? = null,
    val label: String = "",
    val windowSeconds: Double? = null,
)

@Serializable
data class CodexCredits(val hasCredits: Boolean = false, val balance: String = "")

/**
 * A per-model gate from the payload's `model_usage` map (this is what shipped with the
 * Astra models). Independent of the 5h/7d windows: a model can be locked while both
 * windows still have room. [availableAt] is epoch SECONDS, like [CodexWindow.resetsAt].
 */
@Serializable
data class CodexModelUsage(
    val id: String = "",
    val label: String = "",
    val available: Boolean = false,
    val availableAt: Double? = null,
    val creditsWouldEnable: Boolean = false,
)

@Serializable
data class CodexUsage(
    val plan: String = "",
    val windows: List<CodexWindow> = emptyList(),
    /** Per-model gates; empty on a broker that predates `model_usage`. */
    val models: List<CodexModelUsage> = emptyList(),
    val credits: CodexCredits? = null,
    val limitReached: Boolean = false,
    val resetCredits: Int = 0,
)

@Serializable
data class CursorUsage(
    val totalPercentUsed: Double = 0.0,
    val totalSpendCents: Double = 0.0,
    val includedCents: Double = 0.0,
    val limitCents: Double = 0.0,
    val spendAvailable: Boolean = false,
    val billingCycleStart: String? = null,
    val billingCycleEnd: String? = null,
)

@Serializable
data class OpenCodeUsage(
    val sessions: Int = 0,
    val messages: Int = 0,
    val totalCostUsd: Double = 0.0,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cacheReadTokens: Long = 0,
    val cacheWriteTokens: Long = 0,
    /** The OpenCode Go plan's limits (broker ≥ #109); null from an older broker. */
    val plan: OpenCodePlan? = null,
)

/** One OpenCode Go window: how much of its allowance is used, and when it resets. */
@Serializable
data class OpenCodeGoMeter(
    val percent: Double = 0.0,
    /** Go refuses requests until the window resets. */
    val limited: Boolean = false,
    val resetsAtIso: String? = null,
)

/** OpenCode Go's 5-hour ("rolling"), weekly and monthly windows. */
@Serializable
data class OpenCodeGoUsage(
    val rolling: OpenCodeGoMeter = OpenCodeGoMeter(),
    val weekly: OpenCodeGoMeter = OpenCodeGoMeter(),
    val monthly: OpenCodeGoMeter = OpenCodeGoMeter(),
)

/**
 * The OpenCode login's plan: `status` active (meters in [go]) · none (no Go plan) · signed_out · expired · unavailable
 * ([error] says why). [via] console = the OpenCode sign-in, api_key = an OpenCode key.
 */
@Serializable
data class OpenCodePlan(
    val status: String = "",
    val go: OpenCodeGoUsage? = null,
    val via: String? = null,
    val email: String? = null,
    val error: String? = null,
    /** The free models' daily limit (broker ≥ #109); null from an older broker. */
    val free: OpenCodeFreeTier? = null,
)

/**
 * OpenCode's free models: a daily limit per network that OpenCode exposes nowhere, so no numbers — only when it
 * resets and whether a session hit it ([reached]).
 */
@Serializable
data class OpenCodeFreeTier(
    val resetsAtIso: String? = null,
    val reached: Boolean = false,
    val reachedAtIso: String? = null,
)

/** One row of Grok's `productUsage` breakdown (e.g. GrokBuild) under unified billing. */
@Serializable
data class GrokProductUsage(val product: String = "", val percentUsed: Double = 0.0)

/**
 * SuperGrok subscription credit pool from cli-chat-proxy `/billing`. Unified billing moved
 * the quota to a WEEKLY window, so [periodType] names the cadence of the period below —
 * "weekly" | "monthly" | "unknown", and "monthly" on a broker that predates the field.
 */
@Serializable
data class GrokUsage(
    val plan: String = "",
    val percentUsed: Double = 0.0,
    val used: Double = 0.0,
    val monthlyLimit: Double = 0.0,
    val onDemandCap: Double = 0.0,
    val onDemandUsed: Double = 0.0,
    val prepaidBalance: Double = 0.0,
    val periodType: String = "monthly",
    val products: List<GrokProductUsage> = emptyList(),
    val billingPeriodStart: String? = null,
    val billingPeriodEnd: String? = null,
)

/** One Antigravity limit as agy reports it: a model group's 5-hour or weekly window. [resetsAt] is ISO-8601. */
@Serializable
data class AntigravityWindow(
    val id: String = "",
    /** "<agy's group name> · 5-hour" or "· weekly" ("Gemini Models · 5-hour"), made by the broker. */
    val label: String = "",
    val used: Double = 0.0,
    val resetsAt: String? = null,
)

/** Antigravity's limits per model group. agy reports no plan. */
@Serializable
data class AntigravityUsage(val windows: List<AntigravityWindow> = emptyList())

@Serializable
data class UsageResponse(
    val claude: ClaudeUsage? = null,
    val codex: CodexUsage? = null,
    val cursor: CursorUsage? = null,
    val opencode: OpenCodeUsage? = null,
    val grok: GrokUsage? = null,
    /** Absent on brokers older than #103. */
    val antigravity: AntigravityUsage? = null,
    /** Per-provider failure text. Values are nullable: the broker records a null for a provider
     *  it could not reach without a message, and a null map VALUE is not something
     *  `coerceInputValues` can rescue (it only defaults properties). */
    val errors: Map<String, String?> = emptyMap(),
    /** Why a provider's [errors] entry, when the broker knows: `account_expired` = its login was refused,
     *  sign in again. Absent on older brokers. */
    val errorCodes: Map<String, String?> = emptyMap(),
    /** ISO timestamp of when each provider's data was last obtained. Absent on older brokers. */
    val fetchedAt: Map<String, String?> = emptyMap(),
    /** live | agent | local | cache — where each provider's current data came from. */
    val source: Map<String, String?> = emptyMap(),
    /** Providers with a live fetch in flight right now. */
    val refreshing: List<String> = emptyList(),
    /** The accounts added beside each agent's system login (the top-level data). Absent on older brokers. */
    val accounts: List<AccountUsage> = emptyList(),
)

/**
 * One added account's usage. It sits under the agent's key, shaped like that provider's own;
 * [quota] false = nothing to fetch (an API key, billed per token).
 */
@Serializable
data class AccountUsage(
    val id: String = "",
    val agent: String = "",
    val label: String = "",
    val method: String = "",
    val quota: Boolean = true,
    val claude: ClaudeUsage? = null,
    val codex: CodexUsage? = null,
    val cursor: CursorUsage? = null,
    val grok: GrokUsage? = null,
    val error: String? = null,
    /** Why [error], when the broker knows (`account_expired`: the login was refused). */
    val errorCode: String? = null,
    val fetchedAt: String? = null,
    val refreshing: Boolean = false,
)

// Result of redeeming a banked Codex rate-limit reset (POST /usage/codex/reset).
// `code` ∈ reset | nothing_to_reset | no_credit | already_redeemed; `codex` is the
// refreshed usage so the card can update in place.
@Serializable
data class CodexResetResult(
    val code: String = "",
    val windowsReset: Int = 0,
    val codex: CodexUsage? = null,
)

// Result of redeeming a banked Claude limit reset (POST /usage/claude/reset).
// `result` ∈ reset | already_used | not_limited | cooldown | ineligible | unavailable |
// no_reset (broker: nothing usable to spend); `claude` is the refreshed usage.
@Serializable
data class ClaudeResetResult(
    val result: String = "",
    val reason: String? = null,
    val resetsLeft: Int? = null,
    val cleared: List<String> = emptyList(),
    val claude: ClaudeUsage? = null,
)

// ─── Git status + finish (chat header) ───────────────────────────────────────
@Serializable
data class GitRemoteStatus(
    val isRepo: Boolean = false,
    val hasRemote: Boolean = false,
    /** #72 v5: the remotes by name: Publish asks which when there are several (VS Code). Empty: an older broker. */
    val remotes: List<String> = emptyList(),
    val branch: String? = null,
    val detachedSha: String? = null,
    val upstream: String? = null,
    val ahead: Int = 0,
    val behind: Int = 0,
    /** #72: with no remote, the project's folder name: the repository name Publish suggests. */
    val project: String? = null,
)

/**
 * #72: the message of a write whose route the host's broker doesn't have yet (the app is newer than the broker):
 * the pane says "update supermux on the host", never the router's bare "not found".
 */
const val ROUTE_MISSING = "\u0000route_missing"

/** Flat result for git push/pull/fetch/publish — `status` discriminates. */
@Serializable
data class GitOpResult(
    val status: String = "",
    val message: String? = null,
    val files: List<String> = emptyList(),
)

/**
 * Flat result for a finish outcome — `status` discriminates the 13 variants
 * (integrated | pr_opened | branch_published | push_rejected | kept | discarded |
 *  push_auth_failed | nothing_to_do | sync_conflict | dirty_overlap | non_ff |
 *  uncommitted | error).
 *
 * NOTE: `POST /sessions/<id>/finish` no longer returns this directly — it kicks off
 * an async finish *job* and returns a [dev.supermux.proto.FinishJobDto] (initially
 * `status:"running"`). The real outcome arrives on the WS `finish_job` frame as the
 * job's `outcome`. [FinishResult] is the shape of that outcome (and of the legacy
 * `finish()` decode, which — via ignoreUnknownKeys — sees only the job's top-level
 * `status:"running"`).
 */
@Serializable
data class FinishResult(
    val status: String = "",
    val base: String? = null,
    val branch: String? = null,
    val mergedSha: String? = null,
    val verified: String? = null,
    val files: List<String> = emptyList(),
    val command: String? = null,
    val output: String? = null,
    val message: String? = null,
    val prUrl: String? = null,
    val compareUrl: String? = null,
    val prError: String? = null,
    val draft: Boolean? = null,
    val cleanedUp: Boolean? = null,
)

// ─── Finish readiness + verify (chat finish menu) ────────────────────────────
/** GET /sessions/<id>/finish/readiness — preflight snapshot for the finish menu. */
@Serializable
data class FinishReadiness(
    val branch: String = "",
    val base: String = "",
    val ahead: Int = 0,
    val behind: Int = 0,
    val dirtyFiles: List<String> = emptyList(),
    val filesChanged: Int = 0,
    val insertions: Int = 0,
    val deletions: Int = 0,
    val hasRemote: Boolean = false,
    val baseHasUpstream: Boolean = false,
    val ghAvailable: Boolean = false,
    val conflictPreflight: String = "unknown", // "clean" | "will_conflict" | "unknown"
    val recommended: String = "merge",         // "merge" | "pr"
    val nothingToLand: Boolean = false,
)

// ─── Agents (GET/POST /api/pas) ─────────────────────────────────
@Serializable
data class PADto(
    val id: String,
    val name: String,
    val workdir: String = "",
    val mute: Boolean = false,
    val connected: Boolean = false,
    val agent: String? = null,
    val model: String? = null,
    val role: String? = null,
    val isDefault: Boolean = false,
    val status: String? = null,
)

@Serializable
data class PAListResponse(val pas: List<PADto> = emptyList())

@Serializable
data class ProjectEntry(val path: String)

@Serializable
data class ProjectsResponse(val projects: List<ProjectEntry> = emptyList())

@Serializable
data class LauncherCommands(
    val commands: List<SlashCommand> = emptyList(),
    val resolved: Boolean = false,
)

@Serializable
data class PathValidation(val ok: Boolean = false, val path: String? = null, val error: String? = null)

// ─── Repo info + worktree branches (GET /repos/info) ─────────────────────────
@Serializable
data class RepoBranches(
    val local: List<String> = emptyList(),
    val remote: List<String> = emptyList(),
)

/** GET /repos/info?path=&fetch= → git status for the launcher's worktree picker.
 *  `eligible` means the workdir is a repo we can cut an isolated worktree from. */
@Serializable
data class RepoInfo(
    val isGitRepo: Boolean = false,
    val eligible: Boolean = false,
    val repoRoot: String? = null,
    val currentBranch: String? = null,
    val branches: RepoBranches? = null,
)

// ─── Git hosting / forges (GET/POST /forge/*) ────────────────────────────────
@Serializable
data class ForgeAccount(
    val login: String = "",
    val name: String? = null,
    val avatarUrl: String? = null,
)

@Serializable
data class ForgeSsh(val fingerprint: String = "", val registered: Boolean = false)

/** A configured GitHub/GitLab connection. `kind` is "github" | "gitlab". */
@Serializable
data class ForgeConnection(
    val id: String,
    val kind: String = "github",
    val host: String = "",
    val apiBase: String = "",
    val label: String = "",
    val account: ForgeAccount = ForgeAccount(),
    val source: String = "pat",        // "pat" | "cli"
    val transport: String = "https",   // "https" | "ssh"
    val ssh: ForgeSsh? = null,
    val status: String = "ok",         // "ok" | "needs_reconnect"
)

@Serializable
data class ForgeCliPresence(val available: Boolean = false, val login: String? = null)

@Serializable
data class ForgeCliStatus(
    val github: ForgeCliPresence = ForgeCliPresence(),
    val gitlab: ForgeCliPresence = ForgeCliPresence(),
)

@Serializable
data class ForgeConnectionsResponse(
    val connections: List<ForgeConnection> = emptyList(),
    val cli: ForgeCliStatus? = null,
)

/** A repository on a remote forge (search result / create result). */
@Serializable
data class RemoteRepo(
    val connectionId: String = "",
    val kind: String = "",
    val host: String = "",
    val owner: String = "",
    val name: String = "",
    val fullName: String = "",
    val private: Boolean = false,
    val description: String? = null,
    val defaultBranch: String = "",
    val language: String? = null,
    val updatedAt: String? = null,
    val cloneUrl: String = "",
    val webUrl: String = "",
)

@Serializable
data class ForgeSearchError(val connectionId: String = "", val code: String = "", val message: String = "")

@Serializable
data class ForgeSearchResponse(
    val repos: List<RemoteRepo> = emptyList(),
    val errors: List<ForgeSearchError> = emptyList(),
)

/** Result of resolving a clone/create to a local checkout (POST /forge/clone, /forge/create-local). */
@Serializable
data class ResolvedRepo(val localPath: String = "")

/** Result of creating a remote repo then cloning it (POST /forge/create). */
@Serializable
data class CreatedRepo(val repo: RemoteRepo? = null, val localPath: String = "")

@Serializable
data class FsEntry(
    val name: String,
    val type: String,            // "dir" | "file" | "symlink" (symlink only from the host fs service)
    val size: Long = 0,
    val modified: String? = null, // legacy routes only
    val ignored: Boolean = false,
    val mtime: Long? = null,      // host fs service, epoch ms
    val git: String? = null,      // "M" | "A" | "D" | "R" | "?" | "U" | "*"
    val target: String? = null,   // symlinks: "file" | "dir"
)

/** One message hit from `GET /search/messages` (the chat find bar's "All chats"). */
@Serializable
data class MessageSearchHit(
    val session_id: String,
    val session_name: String = "",
    val workdir: String = "",
    val agent: String = "",
    val message_id: String,
    val ts: String = "",
    val direction: String = "",
    /** "inbox" for a message from another session (or supermux, or a council). */
    val channel: String = "",
    /** Who sent an inbox message. */
    val from_session_name: String? = null,
    /** The match with context either side; `…` marks a cut. */
    val snippet: String = "",
)

@Serializable
data class MessageSearchResponse(val hits: List<MessageSearchHit> = emptyList())

@Serializable
data class FsSearchResult(
    val path: String,
    val name: String,
    val type: String,
    val ignored: Boolean = false,
)

// createdAt is epoch-millis (a JSON number), NOT an ISO string like the other
// *createdAt fields here — keep it Long so decoding the /api/term/list response works.
@Serializable
data class TerminalSummary(val id: String, val createdAt: Long)

@Serializable
data class TerminalListResponse(val terminals: List<TerminalSummary> = emptyList())

@Serializable
data class TermCloseBody(val session: String, val terminal: String)

@Serializable
data class CloseWorkspaceTerminalBody(val workspace: String, val terminal: String)

@Serializable
data class DisplayStream(
    val id: String,
    val sessionName: String = "",
    val provider: String = "",
    val transport: String = "",     // "vnc" | "h264"
    val display: String = "",
    val status: String = "",        // "running" | "errored"
    val createdAt: String? = null,
)

// ─── Editor diff + code review (GET /sessions/<id>/fs/diff, /review/*) ────────
@Serializable
data class FsDiffResult(
    val repos: List<RepoDiff> = emptyList(),
    val comments: List<ReviewComment> = emptyList(),
)

@Serializable
data class RepoDiff(
    val repo: String,
    val files: List<DiffFile> = emptyList(),
    /** Lazy (`/changes`) only: the resolved base commit, the cap flag, the real count, a git error. */
    val baseSha: String? = null,
    val truncated: Boolean = false,
    val total: Int? = null,
    val error: String? = null,
    /** #72: a merge is in progress here (conflicts, or settled and waiting for "Continue"). */
    val merging: Boolean = false,
)

@Serializable
data class DiffFile(
    val path: String,
    val status: String,
    /** The unified patch; "" for a [lazy] file (its texts load on expand). */
    val diff: String = "",
    val binary: Boolean = false,
    val modeChange: Boolean = false,
    /** Lazy (`/changes`) only: +/- line counts (null: binary or not counted), the base-side path of
     *  a rename, the base blob SHA (null: the file is new), the working-copy size. */
    val added: Int? = null,
    val removed: Int? = null,
    val oldPath: String? = null,
    val baseBlob: String? = null,
    val size: Long? = null,
    val lazy: Boolean = false,
    /** #72: how much of it is in the next commit (all | partial | none); null: nothing uncommitted. */
    val staged: String? = null,
    /** #72: the staged version's blob when part or all of it is staged ("(Index)" / "(Working Tree)" diffs). */
    val indexBlob: String? = null,
)

/** GET …/changes — the Changes pane's list (spec 2026-09-29 §2.1): no file text. */
@Serializable
data class ChangesResult(
    val repos: List<RepoChanges> = emptyList(),
    val comments: List<ReviewComment> = emptyList(),
)

@Serializable
data class RepoChanges(
    val repo: String,
    val baseSha: String? = null,
    val files: List<ChangedFile> = emptyList(),
    val truncated: Boolean = false,
    val total: Int = 0,
    val error: String? = null,
    /** #72: a merge is in progress here. */
    val merging: Boolean = false,
)

@Serializable
data class ChangedFile(
    val path: String,
    val status: String,
    val added: Int? = null,
    val removed: Int? = null,
    val binary: Boolean = false,
    val oldPath: String? = null,
    val baseBlob: String? = null,
    val size: Long? = null,
    val staged: String? = null,
    val indexBlob: String? = null,
)

@Serializable
internal data class UndoLatestBody(val before: String, val after: String)
@Serializable
internal data class SwitchBody(val name: String, val create: Boolean)
@Serializable
internal data class PrNumberBody(val number: Int)
@Serializable
internal data class PrTextBody(val target: String? = null)

/** POST …/git/stage (#72): whole files into the next commit, or out of it. */
@Serializable
data class StageRequest(val repo: String, val paths: List<String>, val staged: Boolean)

/** POST …/git/discard (#72): the files' unstaged changes, or the whole Changes group ([all]). One of the two. */
@Serializable
data class DiscardRequest(val repo: String, val paths: List<String>? = null, val all: Boolean? = null)

/** POST …/git/{commit,uncommit,resolve,abort} (#72): {repo} plus what the op needs. */
@Serializable
data class CommitRequest(
    val repo: String,
    val message: String? = null,
    val all: Boolean = false,
    val amend: Boolean = false,
    /** resolve: the conflicted file and the side kept (mine | theirs | both). */
    val path: String? = null,
    val side: String? = null,
)

/** What a git write did: ok (a commit's sha/subject, the files discarded), or why not. */
@Serializable
data class GitWriteResult(
    val ok: Boolean = false,
    val sha: String? = null,
    val subject: String? = null,
    val discarded: List<String> = emptyList(),
    /** nothing | failed | none | merge | pushed | conflict (discard: [paths] are in a conflict) | moved (undo latest) */
    val reason: String? = null,
    val paths: List<String> = emptyList(),
    val message: String? = null,
    val error: String? = null,
)

/** GET …/git/history: the chat's commits (its branch minus its base) and the base's recent ones. */
@Serializable
data class GitHistory(
    val branch: String? = null,
    val base: String? = null,
    val chat: List<LogCommit> = emptyList(),
    val baseCommits: List<LogCommit> = emptyList(),
    /** #72: how many commits the base has that this chat doesn't yet (the Graph's "Incoming Changes"). */
    val incoming: Int = 0,
)

@Serializable
data class LogCommit(val sha: String, val subject: String = "", val author: String = "", val at: Long = 0, val pushed: Boolean? = null)

/** POST /sessions/<id>/git/latest: the base merged in (clean, with [before]/[after] for its undo), up_to_date, conflict, or failed. */
@Serializable
data class LatestResult(
    val status: String = "failed",
    val from: String? = null,
    val commits: Int = 0,
    val before: String? = null,
    val after: String? = null,
    val files: List<String> = emptyList(),
    val message: String? = null,
)

/** GET /sessions/<id>/git/branches: each branch's default flag, upstream with ↑↓, and where it is open. */
@Serializable
data class GitBranches(
    val current: String? = null,
    val detachedSha: String? = null,
    val local: List<GitLocalBranch> = emptyList(),
    val remote: List<GitRemoteBranch> = emptyList(),
)

@Serializable
data class GitLocalBranch(
    val name: String,
    val isDefault: Boolean = false,
    val upstream: String? = null,
    val ahead: Int = 0,
    val behind: Int = 0,
    val openIn: GitOpenIn? = null,
    /** #152: the last commit's author and time (epoch ms), the launcher's "who · ago". */
    val author: String = "",
    val at: Long = 0,
)

@Serializable
data class GitRemoteBranch(val name: String, val isDefault: Boolean = false, val author: String = "", val at: Long = 0)

/** GET /projects/folder-state?dir= (#152): the project folder's branch, and whether it has changes. */
@Serializable
data class ProjectFolderState(val branch: String? = null, val detachedSha: String? = null, val clean: Boolean = true, val changed: Int = 0)

/** GET/PUT /projects/prefs (#152): the user's Local / Worktree pick for a project ("local" | "worktree"), and their branch prefix. */
@Serializable
data class ProjectPrefs(val workIn: String = "worktree", val branchPrefix: String = "")

@Serializable
data class ProjectPrefsPatch(val dir: String, val workIn: String? = null, val branchPrefix: String? = null)

@Serializable
data class ProjectSwitchBody(val dir: String, val name: String)

/**
 * POST /sessions `source` (#152): what the launcher picked. kind: new ([base], [name], [auto]) | existing ([branch]) |
 * local ([switchTo]) | reuse ([sessionId]). A refused one answers 409 with `code` (held_elsewhere, dirty, branch_exists…).
 */
@Serializable
data class SessionSourceBody(
    val kind: String,
    val base: String? = null,
    val name: String? = null,
    val auto: Boolean? = null,
    val branch: String? = null,
    val switchTo: String? = null,
    val sessionId: String? = null,
    /** pr: the pull / merge request, and whose version wins when the local branch has commits it lacks ("pr" | "mine"). */
    val number: Int? = null,
    val divergedPolicy: String? = null,
)

/**
 * An open pull request (GitHub) / merge request (GitLab) as the launcher lists it (GET /projects/prs, /projects/pr,
 * #152): its own [head] branch, the repo it lives in, whether it comes from a fork (and the author lets maintainers
 * push to it), its [checks] rolled up (ok | bad | run | none), and how many commits a local branch of the same name
 * has that it doesn't.
 */
@Serializable
data class OpenPr(
    val forge: String = "github",
    val number: Int = 0,
    val title: String = "",
    val url: String = "",
    val author: String = "",
    val base: String = "",
    val head: String = "",
    val headRepo: String = "",
    val isFork: Boolean = false,
    val headOwner: String? = null,
    val maintainerCanModify: Boolean = false,
    val draft: Boolean = false,
    val checks: String = "none",
    val localAhead: Int? = null,
)

/**
 * GET/PUT /settings/branch-prefix (#152): the user's prefix as kept (null = automatic, "" = none), and what automatic
 * gives. [refused]: the PUT's 400, a prefix git won't take; the broker never sends it.
 */
@Serializable
data class BranchPrefixSetting(val branchPrefix: String? = null, val automatic: String = "", val refused: Boolean = false)

/**
 * GET/PUT /settings/search-engine (#196): the Browser address bar's search engine, the user's own: a preset's id
 * (`google`, `duckduckgo`…) or a custom URL template with `%s`. [refused]: the PUT's 400; the broker never sends it.
 */
@Serializable
data class SearchEngineSetting(val engine: String = "google", val refused: Boolean = false)

/** GET /projects/prs: status ok ([repo] "host/owner/repo", [prs]) | unavailable ([reason]: no_remote | no_cli | not_authed | error). */
@Serializable
data class OpenPrList(val status: String = "unavailable", val forge: String? = null, val repo: String? = null, val prs: List<OpenPr> = emptyList(), val reason: String? = null, val message: String? = null)

/** GET /projects/pr: found ([pr]) | none | not_open ([state]) | other_repo | bad_ref | unavailable ([reason]). */
@Serializable
data class OpenPrRead(val status: String = "unavailable", val pr: OpenPr? = null, val forge: String? = null, val state: String? = null, val repo: String? = null, val reason: String? = null, val message: String? = null)

/** kind: this | folder (the main folder) | session (with [id], [name]) | external (a worktree no session owns, at [path]) */
@Serializable
data class GitOpenIn(val kind: String = "", val id: String? = null, val name: String? = null, val path: String? = null)

/** POST /sessions/<id>/git/switch: switched | dirty ([changed], with requireClean) | clobber ([files]) |
 *  checked_out_elsewhere ([path], [openIn] when a session has it) | merge_in_progress | invalid_name | error */
@Serializable
data class GitSwitchResult(
    val status: String = "error",
    val branch: String? = null,
    val files: List<String> = emptyList(),
    val changed: Int = 0,
    val path: String? = null,
    val openIn: GitOpenIn? = null,
    val message: String? = null,
)

/** GET …/git/pr: the branch's pull request (GitHub) / merge request (GitLab). status: found | none | unavailable ([reason]). */
@Serializable
data class PrRead(val status: String = "unavailable", val forge: String? = null, val reason: String? = null, val message: String? = null, val pr: PrInfo? = null)

@Serializable
data class PrInfo(
    val forge: String = "github",
    val number: Int = 0,
    val url: String = "",
    val title: String = "",
    /** open | merged | closed */
    val state: String = "open",
    val draft: Boolean = false,
    val target: String = "",
    val head: String = "",
    val review: PrReview = PrReview(),
    val checks: List<PrCheck> = emptyList(),
    val comments: List<PrComment> = emptyList(),
)

/** state: approved | changes | required | none; GitLab adds [got] of [need] approvals. */
@Serializable
data class PrReview(val state: String = "none", val by: List<String> = emptyList(), val got: Int? = null, val need: Int? = null)

/** state: ok | bad | run | skip */
@Serializable
data class PrCheck(val name: String, val state: String = "run", val url: String? = null)

@Serializable
data class PrComment(val who: String = "", val body: String = "", val file: String? = null, val line: Int? = null, val url: String? = null)

@Serializable
data class PrCreateRequest(val title: String, val body: String, val target: String, val draft: Boolean,
    /** The answers to the extension's questions: publish the branch / push its commits first. */
    val publish: Boolean = false, val push: Boolean = false,
    /** "Continue Without Pushing": made from what the remote already has. */
    val skipPush: Boolean = false)

/** opened | exists | publish_failed | unavailable ([reason]) */
@Serializable
data class PrCreateResult(val status: String = "unavailable", val url: String? = null, val number: Int? = null, val reason: String? = null, val message: String? = null,
    /** status "ask": the extension's question first ("publish" | "push"), and how many commits to push. */
    val ask: String? = null, val count: Int = 0)

/** The Create form's start: by: agent | commits */
@Serializable
data class PrText(val title: String = "", val body: String = "", val by: String = "commits")

/** POST …/git/publish-new: the new repo's URL, or why not (bad | no_cli | not_authed | error). */
@Serializable
data class PublishNewResult(val ok: Boolean = false, val url: String? = null, val reason: String? = null, val message: String? = null)

/** #72 GET …/git/pr/base: can a PR/MR into [target] be opened (on origin? here? how far ahead?). */
@Serializable
data class PrBaseCheck(val target: String = "", val onRemote: Boolean = false, val ahead: Int? = null)

@Serializable
internal data class RemoteBody(val name: String, val url: String)

@Serializable
internal data class PublishToBody(val remote: String)
@Serializable
internal data class PublishNewBody(val forge: String, val visibility: String, val name: String? = null)

@Serializable
data class PrCheckLog(val ok: Boolean = false, val log: String? = null, val reason: String? = null, val message: String? = null)

/** The list in the shape the pane already renders: every file [DiffFile.lazy], no patch. */
fun ChangesResult.toFsDiffResult(): FsDiffResult = FsDiffResult(
    repos = repos.map { r ->
        RepoDiff(
            repo = r.repo,
            files = r.files.map { f ->
                DiffFile(
                    path = f.path, status = f.status, binary = f.binary,
                    added = f.added, removed = f.removed, oldPath = f.oldPath,
                    baseBlob = f.baseBlob, size = f.size, lazy = true, staged = f.staged, indexBlob = f.indexBlob,
                )
            },
            baseSha = r.baseSha, truncated = r.truncated, total = r.total, error = r.error, merging = r.merging,
        )
    },
    comments = comments,
)

/** GET …/changes/blob: a base text, or why there is none. */
sealed interface BlobText {
    data class Text(val text: String) : BlobText
    data class TooLarge(val size: Long) : BlobText
    data object Binary : BlobText
    data class Failed(val message: String) : BlobText
}

/** GET /sessions/<id>/fs/refs → branches + recent commits per repo, to populate the
 *  diff base picker's "Previous commit…" / "Another branch…" submenus. */
@Serializable
data class FsRefsResult(
    val repos: List<RepoRefs> = emptyList(),
)

@Serializable
data class RepoRefs(
    val repo: String,
    val branches: List<String> = emptyList(),
    val commits: List<RefCommit> = emptyList(),
)

@Serializable
data class RefCommit(
    val sha: String,
    val subject: String = "",
)

/**
 * One Browser tab comment (#122 phase 4) as the broker stored it in the session it went to: its pin [number], the
 * element ([selector], [text]), the person's words ([comment]), and what the agent did with it ([status]: sent, seen,
 * done, answered or dismissed, with its one-line [note]).
 */
@Serializable
data class BrowserCommentDto(
    val id: String,
    val sessionId: String,
    val batchId: String,
    val number: Int,
    val url: String? = null,
    val viewedAs: String? = null,
    val selector: String,
    val text: String = "",
    val comment: String,
    val picture: String? = null,
    val status: String,
    val note: String? = null,
    val createdAt: String,
    val updatedAt: String,
)

@Serializable
data class BrowserCommentInput(val number: Int, val comment: String, val selector: String, val text: String = "", val picture: String? = null)

@Serializable
data class BrowserCommentsBody(val url: String? = null, val viewedAs: String? = null, val comments: List<BrowserCommentInput>)

/** #122 phase 4: the session whose process listens on a port (its dev server). */
@Serializable
data class PortOwnerDto(val sessionId: String, val sessionName: String)

@Serializable
data class BrowserCommentsResult(val comments: List<BrowserCommentDto> = emptyList())

@Serializable
data class ReviewComment(
    val id: String,
    val parentId: String? = null,
    val repo: String,
    val path: String,
    val side: String,
    val anchorLine: Int,
    val anchorContext: String = "",
    val body: String,
    val author: String = "",
    val status: String,
    val currentLine: Int? = null,
    val outdated: Boolean = false,
    val rangeStart: Int? = null,
    val rangeEnd: Int? = null,
    val resolvedBy: String? = null,
)

@Serializable
data class ReviewCommentsResult(val comments: List<ReviewComment> = emptyList())

@Serializable
data class AddCommentBody(
    val repo: String,
    val path: String,
    val side: String,
    val anchorLine: Int,
    val anchorContext: String,
    val body: String,
    val diffHunkHeader: String? = null,
    /** "instant" delivers the comment to the agent immediately (walkthrough). */
    val deliver: String? = null,
    val parentId: String? = null,
)

/** One authored walkthrough for a session. The broker returns only the current walkthrough. */
@Serializable
data class Walkthrough(
    val id: String,
    val sessionId: String = "",
    val title: String,
    val baseSpec: String = "session-start",
    val revision: Int = 1,
    val createdAt: String = "",
    val current: Boolean = true,
    val steps: List<WalkthroughStep> = emptyList(),
)

@Serializable
data class WalkthroughStep(
    val id: String,
    val walkthroughId: String = "",
    val ord: Int = 0,
    val title: String,
    val bodyMd: String = "",
    val repo: String = "",
    val path: String? = null,
    val side: String = "RIGHT",
    val anchorLine: Int? = null,
    val rangeStart: Int? = null,
    val rangeEnd: Int? = null,
    val anchorContext: String? = null,
    val anchorStatus: String = "ok",
    val currentLine: Int? = null,
    val outdated: Boolean = false,
)

@Serializable
data class WalkthroughResult(
    val walkthrough: Walkthrough? = null,
)

@Serializable
data class UpdateCommentBody(
    val status: String? = null,
    val body: String? = null,
    val resolvedBy: String? = null,
)

@Serializable
data class ReviewSubmitResult(
    val ok: Boolean = false,
    val delivered: Int = 0,
    val reason: String? = null,
)

// ─── Agents: install status + link/code login (GET/POST /agents/*) ─────────────
/** GET /agents/status → per-CLI install + auth state (detectAllAgents).
 *  Named `AgentInstallStatus` to avoid colliding with proto.AgentStatus (which is
 *  the agent's *runtime phase*). `kind`: "claude" | "codex" | "cursor" | "opencode" | "grok" |
 *  "antigravity". */
@Serializable
data class AgentInstallStatus(
    val kind: String = "",
    val installed: Boolean = false,
    val authed: Boolean = false,
    /** The provider refused the login on disk (an expired sign-in): [authed] is false, sign in again. */
    val signInExpired: Boolean = false,
)

/** Broker-owned background job for installing one agent CLI. */
@Serializable
data class AgentInstallJob(
    val state: String = "", // "running" | "done" | "failed"
    val log: String = "",
    val exitCode: Int? = null,
    /** Why it failed, in a sentence (e.g. "not supported on Windows"); null while running or done. */
    val error: String? = null,
)

/** State of an in-progress agent CLI login (POST/GET /agents/<kind>/login).
 *  Mirrors the broker `LoginState` (src/core/agents/login/session.ts):
 *  `phase`: "starting" | "awaiting_user" | "success" | "failed" | "cancelled".
 *  `url`/`code` are the device-flow auth URL + code to show; `needsCode` means the
 *  CLI is waiting for the user to paste a code back (POST .../login/code). */
@Serializable
data class AgentLoginState(
    val kind: String = "",
    val phase: String = "",
    val url: String? = null,
    val code: String? = null,
    val needsCode: Boolean = false,
    val error: String? = null,
)

// ─── Accounts (GET/POST /accounts, /accounts/login…, POST /sessions/<id>/account) ──
/** One rate-limit window the broker saw for an account (`usedPercent` 0–100). */
@Serializable
data class AccountUsageWindowDto(
    val name: String = "",
    val usedPercent: Double = 0.0,
    /** ISO-8601; absent when the agent reported no reset time. */
    val resetsAt: String? = null,
)

/**
 * The agent's API refused this account (401/403: login revoked, subscription access disabled, …)
 * and no turn has completed on it since. A label only: it can still be picked by hand.
 */
@Serializable
data class AccountUnavailableDto(
    val reason: String = "",
    /** ISO-8601. */
    val since: String = "",
    /** A refusal clients act on: `account_expired` = the login must be signed in again. */
    val code: String? = null,
)

/** Who an account is signed in as (whatever the agent's login exposes). */
@Serializable
data class AccountIdentityDto(
    val email: String? = null,
    val org: String? = null,
    val accountId: String? = null,
)

/**
 * One login an agent can run on (mirrors the broker `AccountView`, no secrets). Every agent has a
 * built-in `<agent>:system` account ([system] = true): the CLI's own login, today's behaviour.
 * `method`: system | api_key | token | subscription. [label] is what to show.
 */
@Serializable
data class AccountDto(
    val id: String = "",
    val agent: String = "",
    val method: String = "",
    val label: String = "",
    val customLabel: String? = null,
    val identity: AccountIdentityDto? = null,
    val isolated: Boolean = false,
    val system: Boolean = false,
    val createdAt: String = "",
    val usage: List<AccountUsageWindowDto> = emptyList(),
    val unavailable: AccountUnavailableDto? = null,
    /** The account "Auto" would start a new chat of this agent on now (the broker's pick). */
    val auto: Boolean = false,
)

@Serializable
data class AccountsListResponse(val accounts: List<AccountDto> = emptyList())

/**
 * A guided account login (POST /accounts/login, GET /accounts/login/<loginId>, and the
 * `account_login_state` WS frame). `phase`: starting | awaiting_user | verifying | done | failed |
 * cancelled. Show [url] (+ [code] for device logins); [needsCode] = paste the page's code back
 * (POST .../code). [account] is the new account once `done`.
 */
@Serializable
data class AccountLoginStateDto(
    val loginId: String = "",
    val agent: String = "",
    val phase: String = "",
    val url: String? = null,
    val code: String? = null,
    val needsCode: Boolean = false,
    val error: String? = null,
    val errorCode: String? = null,
    val account: AccountDto? = null,
)

/** GET /accounts/<id>/removal: removing [account] moves its [sessions] chats to [to] ([toLabel] for display). */
@Serializable
data class AccountRemovalPlanDto(
    val account: String = "",
    val sessions: Int = 0,
    val to: String = "",
    val toLabel: String = "",
)

/** GET/PUT /settings/accounts. [autoSwitch]: move a session to another account on a usage limit (default off).
 *  [autoResume] (#92): when every account is out, wait for the first reset and carry on (default on). */
@Serializable
data class AccountsSettingsDto(val autoSwitch: Boolean = false, val autoResume: Boolean = true, val compactBeforeWait: Boolean = false)

/** PUT /settings/accounts body: only the toggle being written. A null field is left out (explicitNulls=false),
 *  so writing one never resets the other (encodeDefaults would send its default). */
@Serializable
private data class AccountsSettingsPatch(val autoSwitch: Boolean? = null, val autoResume: Boolean? = null, val compactBeforeWait: Boolean? = null)

/** POST /sessions/<id>/account → the session's account after the switch. */
@Serializable
data class SessionAccountResult(
    val ok: Boolean = false,
    val session: String = "",
    val account: String = "",
    val accountLabel: String = "",
)

// ─── opencode providers (GET/POST /opencode/*) ────────────────────────────────
/** One auth method on an opencode provider. `index` is the method's position,
 *  passed back as the `method` arg to oauth start/finish. `type`: "oauth" | "api". */
@Serializable
data class OpenCodeAuthMethod(
    val type: String = "",
    val label: String = "",
    val index: Int = 0,
)

/** GET /opencode/providers → providers with their auth methods + configured flag.
 *  (There is NO top-level `label`; render `id` / a method's `label`.) */
@Serializable
data class OpenCodeProvider(
    val id: String = "",
    val configured: Boolean = false,
    val methods: List<OpenCodeAuthMethod> = emptyList(),
)

/** POST /opencode/auth/oauth/start → the authorization URL, guidance, and callback style. */
@Serializable
data class OpenCodeOAuthStart(
    val url: String = "",
    val instructions: String? = null,
    /** "auto" for device flows completed by the provider; "code" when the user pastes a code. */
    val method: String = "code",
)

// ─── Editor / LSP settings (GET/PUT /settings/editor) ─────────────────────────
/** One language server row. `state`: "ready" | "missing" | "prereq-missing". */
@Serializable
data class LspServer(
    val id: String = "",
    val label: String = "",
    val extensions: List<String> = emptyList(),
    val enabled: Boolean = false,
    val state: String = "",
    val installLabel: String? = null,
    val installable: Boolean = false,
    val requires: String? = null,
    val custom: Boolean = false,
    val command: String? = null,
)

@Serializable
data class LspConfig(val servers: List<LspServer> = emptyList())

/** GET /settings/editor → { lsp: { servers: [...] } }. */
@Serializable
data class EditorSettingsResponse(val lsp: LspConfig = LspConfig())

/** POST /settings/editor/lsp/<id>/install → { ok, lines }. */
@Serializable
data class LspInstallResult(val ok: Boolean = false, val lines: List<String> = emptyList())

/** Result of add/remove custom LSP → { ok, error?, lsp? }. */
@Serializable
data class LspMutationResult(
    val ok: Boolean = false,
    val error: String? = null,
    val lsp: LspConfig? = null,
)

// ─── System: in-app updater (GET /api/update/status) ──────────────────────────
/** Mirrors the broker UpdateStatus (src/core/update/checker.ts).
 *  `mode`: "binary" | "source" | "docker" | "managed".
 *  `state`: "idle" | "checking" | "downloading" | "swapping" | "restart-required" | "failed".
 *  `lastChecked` is epoch-millis. `disabled` is true only in the no-checker fallback. */
@Serializable
data class UpdateStatus(
    val current: String = "",
    val commit: String = "",
    val latest: String? = null,
    val updateAvailable: Boolean = false,
    val notesUrl: String? = null,
    val mode: String = "",
    val state: String = "",
    val lastChecked: Double? = null,
    val lastError: String? = null,
    val disabled: Boolean = false,
)

/** What came of asking a broker to restart (`POST /system/restart`). */
enum class BrokerRestart {
    Accepted,
    /** 409: no service manager runs it, so it can't bring itself back. */
    CantRestartItself,
    Failed,
}

/** Result of POST /api/update/run. `started=true` (HTTP 202) means the broker
 *  began self-updating — poll [UpdateStatus] for progress. `error="busy"` (409)
 *  means an update is already in flight. For source/docker/disabled installs the
 *  broker returns 400 with `error` + a human-readable `instruction`. */
@Serializable
data class RunUpdateResult(
    val started: Boolean = false,
    val error: String? = null,
    val instruction: String? = null,
)

// ─── Exceptions ────────────────────────────────────────────────────────────────

class FsException(val status: Int, message: String) : Exception(message)

/**
 * POST /project-catalog/:id/locations answered 409: the path already belongs to [projectId].
 * The UI offers to move that location instead (PATCH /project-catalog/locations/:locationId).
 */
class ProjectLocationConflict(val projectId: String) :
    Exception("Location already belongs to project $projectId")

// ─── Private request bodies ───────────────────────────────────────────────────

@Serializable
private data class ModelBody(val model: String)

@Serializable
private data class ReasoningLevelBody(val reasoningLevel: String)

@Serializable
private data class FastModeBody(val fastMode: Boolean)

@Serializable
private data class CompactBody(val note: String? = null)

@Serializable
private data class RenameBody(val name: String)

@Serializable
private data class MuteBody(val muted: Boolean)

/** #143: a prompt's answer as `POST /sessions/<id>/requests/<requestId>` takes it. */
@Serializable
private data class OptionAnswer(val optionId: String)

@Serializable
private data class RequestAnswerBody(val answer: OptionAnswer)

@Serializable
private data class NotificationsSeenBody(val keys: List<String>)

@Serializable
private data class CreateProxyBody(val sessionName: String, val port: Int, val domain: String? = null)

@Serializable
private data class SetProxyPublicBody(val isPublic: Boolean)

@Serializable
private data class AddDeviceBody(val name: String)

@Serializable
private data class FinishBody(
    val action: String? = null,
    val commitFirst: Boolean? = null,
    val commitMessage: String? = null,
    val prTitle: String? = null,
    val prBody: String? = null,
    val draft: Boolean? = null,
    /** #72: never archive the chat after a merge. */
    val keep: Boolean? = null,
)

@Serializable
private data class MessageBody(val text: String)

@Serializable
private data class ShareSendBody(val text: String, val attachments: List<String>, val client_message_id: String)

// Voice dictation request bodies.
@Serializable
private data class DraftBody(val draft: String)

@Serializable
private data class TranscribeWarmBody(val dictationId: String)

@Serializable
private data class GlossaryBody(val glossary: List<String>)

@Serializable
private data class CreatePABody(
    val name: String,
    val agent: String? = null,
    val model: String? = null,
    /** The avatar JSON (FORMAT.md) picked in the gallery; an older broker ignores it. */
    val avatar: String? = null,
    /** The effort (reasoning level) the Agent runs at. */
    val reasoningLevel: String? = null,
)

@Serializable
private data class UpdatePABody(val isDefault: Boolean? = null, val name: String? = null)

@Serializable
private data class PathBody(val path: String)

@Serializable
private data class StartDisplayBody(
    val sessionName: String,
    val provider: String? = null,
    val device: String? = null,
    val width: Int? = null,
    val height: Int? = null,
)

@Serializable
private data class ForgeSearchBody(val query: String)

@Serializable
private data class ForgeCloneBody(val connectionId: String, val owner: String, val name: String)

@Serializable
private data class ForgeCreateBody(
    val connectionId: String, val name: String, val owner: String? = null, val private: Boolean = true,
)

@Serializable
private data class ForgeCreateLocalBody(val name: String)

// Agent login / opencode / config-patch / forge-write request bodies.
@Serializable
private data class AgentCodeBody(val code: String)

@Serializable
private data class AddAccountBody(val agent: String, val method: String, val secret: String, val label: String? = null)

@Serializable
private data class AccountLoginBody(
    val agent: String,
    @SerialName("as") val loginAs: String? = null,
    val email: String? = null,
    val label: String? = null,
)

@Serializable
private data class SessionAccountBody(val account: String)

@Serializable
private data class OpenCodeKeyBody(val providerId: String, val key: String)

@Serializable
private data class OpenCodeOAuthStartBody(val providerId: String, val method: Int)

@Serializable
private data class OpenCodeOAuthFinishBody(val providerId: String, val method: Int, val code: String)

@Serializable
private data class GitPrefsBody(val gitPostCommit: String? = null, val gitSmartCommit: String? = null, val gitPrPush: String? = null)

/** Partial PUT /settings/config body. explicitNulls=false omits unset fields, so
 *  this never clobbers config the caller didn't touch. */
@Serializable
private data class ConfigPatchBody(
    val onboarded: Boolean? = null,
    val voiceSttEngine: String? = null,
    val voiceCleanupModel: String? = null,
    val voiceCleanupEngine: String? = null,
    val voiceTtsEngine: String? = null,
    val voiceLanguages: List<String>? = null,
    val claudeOauthToken: String? = null,
    val anthropicApiKey: String? = null,
    val codexApiKey: String? = null,
    val cursorApiKey: String? = null,
    val geminiApiKey: String? = null,
)

@Serializable
private data class SpeakBody(val text: String, val engine: String? = null, val lang: String? = null)

@Serializable
private data class SpeakStartResponse(val id: String, val url: String)

@Serializable
private data class LspServerEnable(val enabled: Boolean)

@Serializable
private data class LspEnablePatch(val servers: Map<String, LspServerEnable>)

@Serializable
private data class LspTogglePatch(val lsp: LspEnablePatch)

@Serializable
private data class AddCustomLspBody(
    val id: String,
    val label: String,
    val command: String,
    val args: List<String> = emptyList(),
    val extensions: List<String> = emptyList(),
    val languageId: String? = null,
    val installCmd: String? = null,
)

@Serializable
private data class AddForgeBody(
    val kind: String,
    val token: String,
    val host: String? = null,
    val source: String = "pat",
    val transport: String = "https",
)

@Serializable
private data class ImportForgeBody(val kind: String, val transport: String = "https")

/** POST $httpBase/push/device body. */
@Serializable
private data class RegisterPushDeviceBody(
    val platform: String,
    val routingToken: String,
    val pubkey: String,
)

/** GET /push/vapid-public-key → `{publicKey}` (503 with no body field when unconfigured). */
@Serializable
private data class VapidKeyResponse(val publicKey: String? = null)

/** The `keys` object of a W3C `PushSubscription.toJSON()`. */
@Serializable
private data class WebPushKeys(val p256dh: String, val auth: String)

/** POST /push/subscribe body. Field ORDER is the wire shape the broker validates by name;
 *  keep `endpoint` first and `keys` nested, never flattened. */
@Serializable
private data class WebPushSubscribeBody(
    val endpoint: String,
    val keys: WebPushKeys,
    /** #123: the app's language, so the broker words this device's notifications in it. Omitted when null. */
    val lang: String? = null,
)

/** POST /usage/refresh body. [force] is always encoded (the Kotlin default is true; the
 *  broker treats an omitted force as false). [providers] is omitted when null. */
@Serializable
private data class RefreshUsageBody(
    val providers: List<String>? = null,
    val force: Boolean,
)

/**
 * A Channels request the broker refused ([status] 4xx/5xx, with its own words as the message) or could not be made
 * ([status] 0). A CancellationException like every other BrokerApi failure (see `decode`): it must never escape as a
 * crash on iOS, and the Channels repository catches it and shows the message.
 */
class ChannelsApiException(val status: Int, message: String) : CancellationException(message)

/** How every BrokerApi failure's message starts: they are all CancellationExceptions (see `decode`). */
private const val UNAVAILABLE = "BrokerApi request unavailable"

/** POST /client-logs body: app log lines for the broker's own log. */
@Serializable
private data class ClientLogsBody(val entries: List<ClientLogEntry>)

/** POST $relayUrl/register body. */
@Serializable
private data class RegisterPushRelayBody(
    val platform: String,
    val pushToken: String,
)

/** POST $relayUrl/register response (202). routingToken lets the client skip waiting for bootstrap FCM/APNs. */
@Serializable
private data class RegisterPushRelayResponse(
    val status: String? = null,
    val routingToken: String? = null,
)

/** Empty JSON object body (`{}`) for POSTs that take no params but return data. */
@Serializable
private class EmptyBody

// ─── Client ──────────────────────────────────────────────────────────────────

/**
 * Thin REST wrapper around the Supermux broker's session-control endpoints.
 *
 * JSON encoding/decoding is done explicitly via [json] rather than relying on
 * ContentNegotiation being installed on the caller's [HttpClient]. This makes
 * [BrokerApi] self-contained: any HttpClient with only the core engine works.
 */
class BrokerApi(
    baseUrl: String,
    private val token: String,
    private val http: HttpClient,
) {
    companion object {
        /** How an unreachable host or a refusal starts the message of the CancellationException every call throws. */
        const val UNAVAILABLE_PREFIX: String = UNAVAILABLE
    }

    init {
        // Card #54: every request this client sends lands in the load-time trace.
        http.installPerfTrace()
    }

    internal val httpBase: String = baseUrl
        .replaceFirst("ws://", "http://")
        .replaceFirst("wss://", "https://")
        // platform-ok: a URL
        .trimEnd('/')

    // explicitNulls=false: partial PATCH bodies (e.g. review-comment resolve) must OMIT unset
    // optional fields, not send them as JSON null — an explicit null would overwrite stored data.
    //
    // encodeDefaults=true (card #97): a field that HAS a value is always sent, even when it equals
    // the Kotlin default. The broker merges a write over what it stored and reads a missing field as
    // "unchanged", so dropping defaults made the user's choice vanish whenever it was the default:
    // "Switch accounts automatically" could not be turned off (`{autoSwitch:false}` went out as `{}`)
    // and the curator could not go back to Off, 01:00 or Claude. Null stays the one way to say "not
    // set" — explicitNulls=false above still leaves it out.
    //
    // coerceInputValues=true (cluster E6): an explicit `null` on a non-nullable field falls back to
    // that field's DEFAULT instead of throwing — the per-field leniency Android's hand-written
    // usage parser had, and which the typed decode has to keep now that it replaced it (a broker
    // sending `"plan": null` must not blank the entire Usage screen). It does not loosen type
    // mismatches, and — the limit worth knowing — it can only rescue a property that HAS a
    // default. Plenty of DTOs here deliberately declare none for the fields that IDENTIFY the row
    // (`DeviceDto.name`, `ArchivedDto.id`/`name`, `ProxyDto.domain`, `DiffFile.path`, …, from
    // `:120` onwards), because a record without them means nothing; an explicit null on one of
    // those still fails that decode, which is the behaviour we want.
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
        coerceInputValues = true
    }
    internal var spawnTimeoutMillis: Long = 120_000

    // ── helpers ──────────────────────────────────────────────────────────────

    /** This client's bearer, or nothing at all when the token is blank — see [bearer]. */
    private fun HttpRequestBuilder.authHeader() = bearer(token)

    /**
     * [authHeader] as plain headers, for a request this client does not make itself: the web's browser download
     * (#95). Empty for a blank token, as there — the browser sends its own cookie.
     */
    internal fun authHeaders(): Map<String, String> =
        if (token.isNotBlank()) mapOf(HttpHeaders.Authorization to "Bearer $token") else emptyMap()

    /**
     * Read [resp] into [T] WITHOUT ever aborting the app on failure.
     *
     * SKIE bridges each Swift→Kotlin suspend call into its OWN StandaloneCoroutine that has
     * NO CoroutineExceptionHandler, run on a dispatcher that masks cancellation from the body
     * (SwiftCoroutineDispatcher.executeWithoutCancellation). So any NON-CancellationException
     * that escapes this body — a 401 "unauthorized" text body fed to decodeFromString, a
     * transient transport/decode error, a mid-flight teardown during iPad multi-pane layout
     * churn — cannot reach the (already resumed/cancelled) Swift continuation and instead
     * crashes the whole process via handleJobException. (`ensureActive()` can't discriminate
     * here: executeWithoutCancellation hides the real cancel state.)
     *
     * CancellationException is the one throwable that completes that coroutine cleanly, so on
     * any non-2xx / decode / transport failure we log and surface it AS cancellation. Every
     * caller wraps the call in `try?`, so Swift just sees nil/empty (disconnected, no displays,
     * empty list, …) — graceful degradation instead of a SIGABRT.
     */
    private suspend inline fun <reified T> decode(resp: HttpResponse): T {
        try {
            val bodyStart = PerfTrace.elapsedMicros()
            val text = resp.bodyAsText()
            if (resp.status.isSuccess()) {
                val decodeStart = PerfTrace.elapsedMicros()
                val value: T = json.decodeFromString(text)
                // Card #54: the body's read and decode, joined to its request by id.
                resp.call.request.attributes.getOrNull(PerfRequestKey)?.let { perf ->
                    PerfTrace.event(
                        "http.body",
                        "req" to perf.req,
                        "chars" to text.length,
                        "bodyMs" to (decodeStart - bodyStart) / 1000.0,
                        "decodeMs" to (PerfTrace.elapsedMicros() - decodeStart) / 1000.0,
                        trace = perf.trace,
                    )
                }
                return value
            }
            println("[BrokerApi] HTTP ${resp.status.value}: ${text.take(120)}")
            throw CancellationException("$UNAVAILABLE: HTTP ${resp.status.value} ${text.take(200)}")
        } catch (c: CancellationException) {
            throw c
        } catch (e: Throwable) {
            println("[BrokerApi] request failed: ${e.message?.take(160)}")
            throw CancellationException("$UNAVAILABLE: ${e.message}")
        }
    }

    /** GET [url] as [T]; [trace] files the request under a chat open rather than the launch (card #54). */
    private suspend inline fun <reified T> getJson(url: String, trace: String? = null): T =
        decode(
            http.get(url) {
                authHeader()
                if (trace != null) attributes.put(PerfRequestKey, PerfRequest(trace, PerfTrace.nextReq()))
            },
        )

    /**
     * Fire-and-forget JSON mutations (POST/PUT/PATCH with no decoded body). Non-2xx MUST throw
     * so callers that do `mutation(); true` (or runCatching.isSuccess) do not treat HTTP 4xx/5xx
     * as success. Matches [decode]'s SKIE-safe CancellationException contract.
     */
    private suspend fun ensureMutationSuccess(resp: HttpResponse) {
        if (resp.status.isSuccess()) return
        val text = try {
            resp.bodyAsText()
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            ""
        }
        println("[BrokerApi] HTTP ${resp.status.value}: ${text.take(120)}")
        throw CancellationException("$UNAVAILABLE: HTTP ${resp.status.value} ${text.take(200)}")
    }

    private suspend inline fun <reified B> postJson(url: String, body: B) {
        ensureMutationSuccess(http.post(url) {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(body))
        })
    }

    private suspend inline fun <reified B> putJson(url: String, body: B) {
        ensureMutationSuccess(http.put(url) {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(body))
        })
    }

    private suspend inline fun <reified B> patchJson(url: String, body: B) {
        ensureMutationSuccess(http.patch(url) {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(body))
        })
    }

    /** POST a JSON body and decode the JSON response (for endpoints that return data). */
    private suspend inline fun <reified B, reified T> postReturningJson(url: String, body: B): T =
        decode(http.post(url) {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(body))
        })

    private fun urlEncode(s: String): String = s
        .replace("%", "%25")
        .replace("/", "%2F")
        .replace("?", "%3F")
        .replace("#", "%23")
        .replace("&", "%26")
        .replace("+", "%2B")
        .replace(" ", "%20")

    /** Uppercase hex alphabet for [percentEncode] (RFC 3986 §2.1). */
    private val hexDigits = "0123456789ABCDEF"

    /**
     * RFC 3986 percent-encode [s] over its UTF-8 bytes so the broker can recover
     * the original name via `decodeURIComponent()`. Keeps the unreserved set
     * `A–Z a–z 0–9 - _ . ~` and encodes every other byte as `%XX`.
     *
     * Unlike [urlEncode] (a small ASCII-only replace chain for path segments) this
     * handles spaces and non-ASCII, so an arbitrary filename is safe to carry in
     * the `X-Mux-Filename` request header — a raw non-ASCII value would be a
     * malformed HTTP header.
     */
    private fun percentEncode(s: String): String {
        val unreserved = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_.~"
        val out = StringBuilder(s.length)
        for (byte in s.encodeToByteArray()) {
            val c = byte.toInt() and 0xFF
            if (c < 0x80 && c.toChar() in unreserved) {
                out.append(c.toChar())
            } else {
                out.append('%')
                out.append(hexDigits[c shr 4])
                out.append(hexDigits[c and 0x0F])
            }
        }
        return out.toString()
    }

    // ── public API ───────────────────────────────────────────────────────────

    /**
     * GET /pair.json?t=<token> — confirms the candidate token against the broker
     * and echoes {token,name} (the native pairing shim; /pair only sets a cookie).
     * 401 → CancellationException (graceful) → caller treats as an invalid token.
     */
    suspend fun pairJson(token: String): PairJsonResult =
        getJson("$httpBase/pair.json?t=${urlEncode(token)}")

    /** GET /me — bearer-validity probe; {paired, device?}. Used to validate a manually-typed token. */
    suspend fun me(): MeResult =
        getJson("$httpBase/me")

    /** GET /me read for its answer instead of thrown away on a 401 (#200): see [TokenCheck]. Never throws but to cancel. */
    suspend fun checkToken(): TokenCheck {
        val (status, text) = try {
            val resp = http.get("$httpBase/me") { authHeader() }
            resp.status.value to resp.bodyAsText()
        } catch (c: CancellationException) {
            currentCoroutineContext().ensureActive()
            return TokenCheck.Unknown
        } catch (_: Throwable) {
            return TokenCheck.Unknown
        }
        val me = runCatching { json.decodeFromString<MeResult>(text) }.getOrNull()
        return when {
            status in 200..299 && me?.paired == true -> TokenCheck.Accepted(me)
            status == 401 && me != null && !me.paired && text.contains("\"paired\"") -> TokenCheck.Rejected
            else -> TokenCheck.Unknown
        }
    }

    /** GET /host — public broker identity (spec §3.3). No auth required; used by the add-host
     *  typed-URL path to confirm a URL is a supermux broker and learn its hostId/name before
     *  claiming. Non-2xx/transport failure → CancellationException (caller treats as "not a host"). */
    suspend fun getHost(): HostIdentity =
        getJson("$httpBase/host")

    /**
     * POST /pair/claim {claimSecret, deviceName} → {host, deviceToken, name} (spec §3.4).
     * Consumes a one-time claim and mints a device bearer even on an already-paired host. A
     * blank/expired/reused secret 401s → CancellationException (caller treats as failure). The
     * caller MUST verify `host.hostId` equals the scanned payload's hostId before persisting.
     */
    suspend fun pairClaim(claimSecret: String, deviceName: String): PairClaimResult =
        postReturningJson("$httpBase/pair/claim", PairClaimBody(claimSecret, deviceName))

    /** POST /logout — expire the browser's `cmux_token` cookie. Native hosts never call it. */
    suspend fun logout() {
        http.post("$httpBase/logout") { authHeader() }
    }

    /**
     * POST /pair/claim with NO claim secret — trust-on-first-connect on a brand-new broker. The
     * broker answers `{paired:true,name}` and sets the session cookie; once any device exists (or
     * onboarding finished) it answers 403 with `{error}`. Unlike every other call here a non-2xx
     * is NOT a failure — "someone already owns this broker" is the answer the browser bootstrap
     * asked for — so this one decodes the body itself instead of going through [decode].
     */
    suspend fun claimSecretless(deviceName: String): SecretlessClaimResult {
        val res = http.post("$httpBase/pair/claim") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(SecretlessClaimBody(deviceName)))
        }
        val text = try {
            res.bodyAsText()
        } catch (c: CancellationException) {
            throw c
        } catch (e: Throwable) {
            println("[BrokerApi] secretless claim body unreadable: ${e.message?.take(160)}")
            ""
        }
        return runCatching { json.decodeFromString<SecretlessClaimResult>(text) }
            .getOrElse { SecretlessClaimResult(paired = false, error = "HTTP ${res.status.value}") }
            .let { if (!res.status.isSuccess() && it.error == null) it.copy(paired = false, error = "HTTP ${res.status.value}") else it }
    }

    /** GET /sessions/<id>/models */
    suspend fun models(id: String): ModelsResponse =
        getJson("$httpBase/sessions/$id/models")

    /** GET /sessions/<id>/context (#144): how full the context window is, what fills it, what this chat used. */
    suspend fun sessionContext(id: String): SessionContextDto =
        getJson("$httpBase/sessions/${urlEncode(id)}/context")

    /** GET /models?agent= — models for the launcher (no session). */
    suspend fun listModels(agent: String): LauncherModels =
        getJson("$httpBase/models?agent=${urlEncode(agent)}")

    /** GET /agents/models — every installed agent's models + reasoning (404 on older brokers). */
    suspend fun agentModels(): AgentModelsResponse = getJson("$httpBase/agents/models")

    /** GET /reasoning-levels?agent=&model= — reasoning levels for the launcher (no session). */
    suspend fun getReasoningLevels(agent: String, model: String? = null): ReasoningResponse =
        getJson(
            "$httpBase/reasoning-levels?agent=${urlEncode(agent)}" +
                (if (model != null) "&model=${urlEncode(model)}" else ""),
        )

    /** GET /commands/preview?agent=&workdir= — agent slash commands for the launcher (no session). */
    suspend fun previewCommands(agent: String, workdir: String): LauncherCommands =
        getJson("$httpBase/commands/preview?agent=${urlEncode(agent)}&workdir=${urlEncode(workdir)}")

    /** GET /api/term/list?session= — scratch terminals (source of truth = tmux). */
    suspend fun listTerminals(session: String): List<TerminalSummary> =
        getJson<TerminalListResponse>("$httpBase/api/term/list?session=${urlEncode(session)}").terminals

    /** POST /api/term/close {"session","terminal"} — destroy one scratch terminal. */
    suspend fun closeTerminal(session: String, terminal: String) =
        postJson("$httpBase/api/term/close", TermCloseBody(session, terminal))

    /** GET /api/term/list?workspace= */
    suspend fun listWorkspaceTerminals(workspaceId: String): List<TerminalSummary> =
        getJson<TerminalListResponse>("$httpBase/api/term/list?workspace=${urlEncode(workspaceId)}").terminals

    /** POST /api/term/close for a workspace terminal. */
    suspend fun closeWorkspaceTerminal(workspaceId: String, terminal: String) =
        postJson("$httpBase/api/term/close", CloseWorkspaceTerminalBody(workspaceId, terminal))

    /** POST /sessions/<id>/model {"model": ...} */
    suspend fun switchModel(id: String, model: String) =
        postJson("$httpBase/sessions/$id/model", ModelBody(model))

    /** GET /sessions/<id>/reasoning-levels */
    suspend fun reasoningLevels(id: String): ReasoningResponse =
        getJson("$httpBase/sessions/$id/reasoning-levels")

    /** POST /sessions/<id>/reasoning-level {"reasoningLevel": ...} */
    suspend fun switchReasoning(id: String, level: String) =
        postJson("$httpBase/sessions/$id/reasoning-level", ReasoningLevelBody(level))

    /** #144 POST /sessions/<id>/compact {"note"?}: queued like a message (202). */
    suspend fun compact(id: String, note: String? = null) =
        postJson("$httpBase/sessions/${urlEncode(id)}/compact", CompactBody(note?.takeIf { it.isNotBlank() }))

    /** POST /sessions/<id>/fast-mode {"fastMode": ...} */
    suspend fun switchFastMode(id: String, fastMode: Boolean) =
        postJson("$httpBase/sessions/$id/fast-mode", FastModeBody(fastMode))

    /** POST /sessions/<id>/rename {"name": ...} */
    suspend fun rename(id: String, name: String) =
        postJson("$httpBase/sessions/$id/rename", RenameBody(name))

    /** #163: GET /notifications, the person's notification settings. 404 from an older broker (throws). */
    suspend fun getNotificationPrefs(): NotificationPrefs = getJson("$httpBase/notifications")

    /** #163: PATCH /notifications with only what changed; answers the settings as kept. */
    suspend fun patchNotificationPrefs(patch: NotificationPrefsPatch): NotificationPrefs =
        decode(http.patch("$httpBase/notifications") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(patch.toJson().toString())
        })

    // ── #79 Channels (Settings ▸ Channels, #182) ─────────────────────────────
    // Accounts, rooms, requests, the room picker and the connect flow. Every write is recorded under this client's
    // own identity by the broker; nothing here sends an actor. A refused write throws [ChannelsApiException] with the
    // broker's own words, which the page shows.

    /** GET /channels: services, accounts, rooms, waiting drafts and requests, and each account's capabilities. */
    suspend fun getChannels(): ChannelsSnapshot = channelsCall(HttpMethod.Get, "/channels")

    /** POST /channels/accounts: a new account (`connecting`); its login comes next. Secrets go to the broker's store. */
    suspend fun createChannelAccount(body: CreateAccountBody): ChannelAccount =
        channelsCall<AccountResponse>(HttpMethod.Post, "/channels/accounts", json.encodeToString(body)).account

    /** PATCH /channels/accounts/<id>: a new name, signing, whose number it is, pause or resume, new secrets. */
    suspend fun patchChannelAccount(id: String, patch: AccountPatch): ChannelAccount =
        channelsCall<AccountResponse>(HttpMethod.Patch, "/channels/accounts/${urlEncode(id)}", json.encodeToString(patch)).account

    /** DELETE /channels/accounts/<id>: disconnect it. Agents stop reading at once; its rooms go with it. */
    suspend fun deleteChannelAccount(id: String) {
        channelsCall<JsonObject>(HttpMethod.Delete, "/channels/accounts/${urlEncode(id)}")
    }

    /** POST /channels/accounts/<id>/login (202): progress arrives as `channels_login` frames. */
    suspend fun loginChannelAccount(id: String, body: LoginBody) {
        channelsCall<JsonObject>(HttpMethod.Post, "/channels/accounts/${urlEncode(id)}/login", json.encodeToString(body))
    }

    /** GET /channels/accounts/<id>/chats: the chats the connector can see, for the room picker. */
    suspend fun channelChats(accountId: String): List<ChannelChatInfo> =
        channelsCall<ChannelChatsResponse>(HttpMethod.Get, "/channels/accounts/${urlEncode(accountId)}/chats").chats

    /** POST /channels/rooms: a picked chat becomes a room with its Agent. */
    suspend fun addChannelRoom(room: NewRoom) {
        channelsCall<JsonObject>(HttpMethod.Post, "/channels/rooms", json.encodeToString(room))
    }

    /** PATCH /channels/rooms/<id>: its Agent, when it looks, what it may do, who can wake it, its trigger word. */
    suspend fun patchChannelRoom(id: String, patch: RoomPatch) {
        channelsCall<JsonObject>(HttpMethod.Patch, "/channels/rooms/${urlEncode(id)}", roomPatchJson(patch))
    }

    /**
     * [patch] as the broker reads it. A null field is left out, except a cleared trigger word ("" here), which goes as
     * JSON null: the broker's "back to the default". An empty string would be kept as the word and match every message.
     */
    internal fun roomPatchJson(patch: RoomPatch): String {
        if (patch.trigger_word?.isBlank() != true) return json.encodeToString(patch)
        val o = json.parseToJsonElement(json.encodeToString(patch.copy(trigger_word = null))).jsonObject
        return JsonObject(o + ("trigger_word" to kotlinx.serialization.json.JsonNull)).toString()
    }

    /** DELETE /channels/rooms/<id>: the Agent stops reading it. */
    suspend fun deleteChannelRoom(id: String) {
        channelsCall<JsonObject>(HttpMethod.Delete, "/channels/rooms/${urlEncode(id)}")
    }

    /** POST /channels/requests/<id>/approve: let the stranger in, where the request says they land. */
    suspend fun approveChannelRequest(id: String, agent: String? = null) {
        channelsCall<JsonObject>(HttpMethod.Post, "/channels/requests/${urlEncode(id)}/approve", json.encodeToString(ApproveBody(agent)))
    }

    /** GET /channels/accounts/<id>/setup: what to paste into the service (a webhook); null when it needs nothing. */
    suspend fun channelAccountSetup(id: String): ChannelAccountSetup? = try {
        channelsCall<ChannelAccountSetupResponse>(HttpMethod.Get, "/channels/accounts/${urlEncode(id)}/setup").setup
            ?.takeIf { it.callback_url != null || it.verify_token != null }
    } catch (e: ChannelsApiException) {
        if (e.status == 404 || e.status == 422) null else throw e
    }

    /** POST /channels/requests/<id>/ignore: they are not told. */
    suspend fun ignoreChannelRequest(id: String) {
        channelsCall<JsonObject>(HttpMethod.Post, "/channels/requests/${urlEncode(id)}/ignore", "{}")
    }

    /** The JSON every Channels call encodes and decodes with (the client's own settings). */
    internal val channelsJson: Json get() = json

    /**
     * One Channels request: [body] is JSON (or none), the answer decodes as [T] (an empty answer as `{}`). A refusal
     * throws [ChannelsApiException] carrying the broker's `error` text, so a page can say what went wrong; a broker
     * without Channels answers 404. Internal so the Agent side's calls (ChannelMessagesApi.kt) use the same path.
     */
    internal suspend inline fun <reified T> channelsCall(method: HttpMethod, path: String, body: String? = null): T {
        val text = channelsText(method, path, body)
        return try {
            channelsJson.decodeFromString(text.ifBlank { "{}" })
        } catch (e: Throwable) {
            throw ChannelsApiException(200, "unexpected answer: ${e.message?.take(160)}")
        }
    }

    /** [channelsCall]'s request: the answer's text on success, else [ChannelsApiException]. */
    internal suspend fun channelsText(method: HttpMethod, path: String, body: String? = null): String {
        val resp = try {
            http.request("$httpBase$path") {
                this.method = method
                authHeader()
                if (body != null) {
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
            }
        } catch (c: CancellationException) {
            throw c
        } catch (e: Throwable) {
            throw ChannelsApiException(0, e.message ?: "unreachable")
        }
        val text = try {
            resp.bodyAsText()
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            ""
        }
        if (!resp.status.isSuccess()) {
            val said = runCatching {
                json.parseToJsonElement(text).jsonObject["error"]?.jsonPrimitive?.contentOrNull
            }.getOrNull()
            throw ChannelsApiException(resp.status.value, said ?: text.take(200).ifBlank { "HTTP ${resp.status.value}" })
        }
        return text
    }

    /** POST /sessions/<id>/mute {"muted": ...} */
    suspend fun setMute(id: String, muted: Boolean) =
        postJson("$httpBase/sessions/$id/mute", MuteBody(muted))

    /**
     * #143: POST /sessions/<id>/requests/<requestId> — answer an agent's prompt with one of its options, without the
     * WebSocket (a notification's Allow / Deny with the app closed). Non-2xx throws: 409 means the prompt is gone.
     */
    suspend fun answerRequest(sessionId: String, requestId: String, optionId: String) =
        postJson("$httpBase/sessions/${sessionId.encodeURLPathPart()}/requests/${requestId.encodeURLPathPart()}", RequestAnswerBody(OptionAnswer(optionId)))

    /**
     * #190: POST /notifications/seen — these notifications were tapped or swiped away here; the broker takes them off
     * every other device. Non-2xx throws.
     */
    suspend fun notificationsSeen(keys: List<String>) =
        postJson("$httpBase/notifications/seen", NotificationsSeenBody(keys))

    /** POST /sessions/<id>/read — advance last_read_at to now (broadcasts `session_read`). */
    suspend fun markSessionRead(id: String) {
        ensureMutationSuccess(http.post("$httpBase/sessions/$id/read") {
            authHeader()
        })
    }

    /** DELETE /sessions/<id>. Non-2xx throws (SKIE-safe, see [ensureMutationSuccess]). */
    suspend fun kill(id: String) {
        ensureMutationSuccess(http.delete("$httpBase/sessions/$id") {
            authHeader()
        })
    }

    /** POST /councils/<id>/end — the user's Stop council: ends it and stops its members. Non-2xx throws. */
    suspend fun endCouncil(id: String) {
        ensureMutationSuccess(http.post("$httpBase/councils/$id/end") {
            authHeader()
        })
    }

    /** PATCH /sessions/reorder — renumber sort_order for a whole section (ordered ids). */
    suspend fun reorderSessions(orderedIds: List<String>) {
        http.patch("$httpBase/sessions/reorder") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(ReorderSessionsBody(orderedIds)))
        }
    }

    /** GET /workspaces */
    suspend fun listWorkspaces(): List<WorkspaceDto> =
        getJson<WorkspacesResponse>("$httpBase/workspaces").workspaces

    /** POST /workspaces */
    suspend fun createWorkspace(body: CreateWorkspaceBody): WorkspaceDto =
        decode(http.post("$httpBase/workspaces") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(body))
        })

    /** PATCH /workspaces/{id} — name, layout, or active view. */
    suspend fun patchWorkspace(id: String, body: PatchWorkspaceBody): WorkspaceDto =
        decode(http.patch("$httpBase/workspaces/$id") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(body))
        })

    /** DELETE /workspaces/{id} — archives it and its chat sessions. */
    suspend fun archiveWorkspace(id: String) {
        ensureMutationSuccess(http.delete("$httpBase/workspaces/$id") {
            authHeader()
        })
    }

    // ── Worktrees (spec 2026-09-22-explicit-worktree-cleanup) ──────────────


    /** #169: GET /sessions/importable — [agent]'s conversations on the machine, newest first; [days] 0 = all. */
    suspend fun importableSessions(agent: String, days: Int): ImportableSessionsDto =
        getJson("$httpBase/sessions/importable?agent=${percentEncode(agent)}" + if (days > 0) "&days=$days" else "")

    /** #169: POST /sessions/import — each id becomes a session (a copy, in its own folder, asleep); one result per id. */
    suspend fun importSessions(agent: String, ids: List<String>): List<ImportResultDto> =
        postReturningJson<ImportSessionsBody, ImportSessionsResponse>("$httpBase/sessions/import", ImportSessionsBody(agent, ids)).results
    /** GET /worktrees — the broker's cached inventory (orphans summarized); sizes follow as
     *  `worktree_sizes` frames. [refresh] asks for a background rescan. */
    suspend fun worktrees(refresh: Boolean = false): WorktreeListDto =
        getJson("$httpBase/worktrees" + if (refresh) "?refresh=1" else "")

    /** GET /worktrees/orphans — one page of the worktrees whose repository is gone. */
    suspend fun worktreeOrphans(offset: Int, limit: Int): WorktreeOrphanPageDto =
        getJson("$httpBase/worktrees/orphans?offset=$offset&limit=$limit")

    /** GET /worktrees/{id}/size — cached or measured now; null when the worktree is gone (404). */
    suspend fun worktreeSize(id: String): Long? {
        val resp = http.get("$httpBase/worktrees/${percentEncode(id)}/size") { authHeader() }
        if (resp.status == HttpStatusCode.NotFound) return null
        return decode<WorktreeSizeDto>(resp).bytes
    }

    /** GET /worktrees/{id}/changes — id is "<slug>/<uuid>": [percentEncode] (RFC 3986, UTF-8)
     *  makes it ONE path segment, slash included. Same encoding for the worktree query params. */
    suspend fun worktreeChanges(id: String): WorktreeChangesDto =
        getJson("$httpBase/worktrees/${percentEncode(id)}/changes")

    /** GET /worktrees/by-workdir — null when the workdir is not an existing worktree (404). */
    suspend fun worktreeForWorkdir(workdir: String): WorktreeForWorkdirDto? {
        val resp = http.get("$httpBase/worktrees/by-workdir?path=${percentEncode(workdir)}") { authHeader() }
        if (resp.status == HttpStatusCode.NotFound) return null
        return decode(resp)
    }

    /** DELETE /worktrees {ids} — deletes regardless of changes; refuses live-owned ones per id. */
    suspend fun deleteWorktrees(ids: List<String>): List<WorktreeDeleteResultDto> {
        val resp = http.delete("$httpBase/worktrees") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(WorktreeDeleteBody(ids)))
        }
        return decode<WorktreeDeleteResponse>(resp).results
    }

    /** `deleteWorktree=<id>` once per worktree id the archive dialog displayed and the user
     *  confirmed ("a%2Fb" — the id's slash is encoded). The broker deletes EXACTLY these ids
     *  after the archive, never ids it derives itself (live owners are still refused per id). */
    private fun deleteWorktreeQuery(worktreeIds: List<String>): String =
        worktreeIds.joinToString("&") { "deleteWorktree=${percentEncode(it)}" }

    /** DELETE /sessions/{id}?deleteWorktree=<id>[&deleteWorktree=<id>…] — archive, then delete exactly those worktrees. */
    suspend fun killAndDeleteWorktree(id: String, worktreeIds: List<String>): List<WorktreeDeleteResultDto> =
        decode<ArchiveWithWorktreeResponse>(http.delete("$httpBase/sessions/$id?${deleteWorktreeQuery(worktreeIds)}") { authHeader() }).worktree

    /** DELETE /workspaces/{id}?deleteWorktree=<id>[&deleteWorktree=<id>…] */
    suspend fun archiveWorkspaceAndDeleteWorktree(id: String, worktreeIds: List<String>): List<WorktreeDeleteResultDto> =
        decode<ArchiveWithWorktreeResponse>(http.delete("$httpBase/workspaces/$id?${deleteWorktreeQuery(worktreeIds)}") { authHeader() }).worktree

    /** DELETE /workspaces/{wid}/views/{vid}?deleteWorktree=<id>[&deleteWorktree=<id>…] */
    suspend fun closeViewAndDeleteWorktree(workspaceId: String, viewId: String, worktreeIds: List<String>): List<WorktreeDeleteResultDto> =
        decode<ArchiveWithWorktreeResponse>(http.delete("$httpBase/workspaces/$workspaceId/views/$viewId?${deleteWorktreeQuery(worktreeIds)}") { authHeader() }).worktree

    /** GET /archived-workspaces; [slim] = without views and layout (card #54). */
    suspend fun listArchivedWorkspaces(slim: Boolean = false): List<WorkspaceDto> =
        getJson<WorkspacesResponse>("$httpBase/archived-workspaces${if (slim) "?slim=1" else ""}").workspaces

    /** POST /workspaces/{id}/restore — unarchives the workspace and resumes its chats. */
    suspend fun restoreWorkspace(id: String): WorkspaceDto =
        decode(http.post("$httpBase/workspaces/$id/restore") {
            authHeader()
        })

    /** PATCH /workspaces/reorder */
    suspend fun reorderWorkspaces(orderedIds: List<String>) {
        ensureMutationSuccess(http.patch("$httpBase/workspaces/reorder") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(ReorderWorkspacesBody(orderedIds)))
        })
    }

    // ── Persistent project catalog ─────────────────────────────────────────────
    // `GET /projects` stays the path-only listing; the persistent catalog lives under
    // /project-catalog. Every mutation is also broadcast as a `projects_changed` frame.

    /** GET /project-catalog */
    suspend fun listProjectCatalog(): List<ProjectDto> =
        getJson<ProjectCatalogResponse>("$httpBase/project-catalog").projects

    /** POST /project-catalog — a new, location-less project. */
    suspend fun createProject(name: String): ProjectDto =
        postReturningJson("$httpBase/project-catalog", ProjectNameBody(name))

    /** PATCH /project-catalog/{id} */
    suspend fun renameProject(id: String, name: String): ProjectDto =
        decode(http.patch("$httpBase/project-catalog/${urlEncode(id)}") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(ProjectNameBody(name)))
        })

    /** PATCH /project-catalog/reorder — [orderedIds] index = new sort_order. */
    suspend fun reorderProjects(orderedIds: List<String>) {
        patchJson("$httpBase/project-catalog/reorder", ReorderProjectsBody(orderedIds))
    }

    /**
     * POST /project-catalog/{id}/locations.
     *
     * @throws ProjectLocationConflict when the path already belongs to another project (409).
     */
    @Throws(ProjectLocationConflict::class, CancellationException::class)
    suspend fun addProjectLocation(id: String, path: String): ProjectDto {
        val resp = http.post("$httpBase/project-catalog/${urlEncode(id)}/locations") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(ProjectLocationBody(path)))
        }
        if (resp.status.value == 409) {
            val owner = runCatching {
                json.decodeFromString<ProjectLocationConflictBody>(resp.bodyAsText()).projectId
            }.getOrNull()
            if (owner != null) throw ProjectLocationConflict(owner)
        }
        return decode(resp)
    }

    /** PATCH /project-catalog/locations/{locationId} — returns the TARGET project. */
    suspend fun moveProjectLocation(locationId: String, projectId: String): ProjectDto =
        decode(http.patch("$httpBase/project-catalog/locations/${urlEncode(locationId)}") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(MoveProjectLocationBody(projectId)))
        })

    /** PUT /project-catalog/{id}/image — raw bytes; [mime] is image/png|jpeg|webp|gif, ≤ 5 MB. */
    suspend fun setProjectImage(id: String, bytes: ByteArray, mime: String): ProjectDto =
        decode(http.put("$httpBase/project-catalog/${urlEncode(id)}/image") {
            authHeader()
            contentType(ContentType.parse(mime))
            setBody(bytes)
        })

    /** DELETE /project-catalog/{id}/image */
    suspend fun clearProjectImage(id: String): ProjectDto =
        decode(http.delete("$httpBase/project-catalog/${urlEncode(id)}/image") {
            authHeader()
        })

    /**
     * GET /project-catalog/{id}/image. The `v` query is the current [ProjectDto.imageId], so a
     * changed image is a new URL and busts any image cache. The endpoint is authenticated —
     * load it with this client's bearer.
     */
    fun projectImageUrl(id: String, imageId: String): String =
        "$httpBase/project-catalog/${urlEncode(id)}/image?v=${urlEncode(imageId)}"

    /** GET [projectImageUrl] with this client's bearer — raw image bytes, null on non-2xx. */
    suspend fun projectImageBytes(id: String, imageId: String): ByteArray? {
        val resp = http.get(projectImageUrl(id, imageId)) { authHeader() }
        return if (resp.status.isSuccess()) resp.bodyAsBytes() else null
    }

    /** POST /workspaces/{id}/views */
    suspend fun addView(workspaceId: String, body: AddViewBody): ViewDto =
        decode(http.post("$httpBase/workspaces/$workspaceId/views") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(body))
        })

    /** GET /workspaces/{id}/closed-sessions — the sessions closed in it, newest first (#135). */
    suspend fun closedSessions(workspaceId: String): List<ClosedSessionDto> =
        getJson<ClosedSessionsResponse>("$httpBase/workspaces/$workspaceId/closed-sessions").sessions

    /** POST /workspaces/{id}/closed-sessions/{sid}/reopen — the same session back, as a chat tab in [groupId]. */
    suspend fun reopenClosedSession(workspaceId: String, sessionId: String, groupId: String?): ViewDto =
        decode(http.post("$httpBase/workspaces/$workspaceId/closed-sessions/$sessionId/reopen") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(ReopenClosedSessionBody(groupId)))
        })

    /** PATCH /workspaces/{wid}/views/{vid} */
    suspend fun patchView(workspaceId: String, viewId: String, body: PatchViewBody): ViewDto =
        decode(http.patch("$httpBase/workspaces/$workspaceId/views/$viewId") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(body))
        })

    /**
     * DELETE /workspaces/{wid}/views/{vid}
     *
     * This ENDS the work behind the view: a chat archives its session, a terminal
     * is killed, a display is stopped (spec §9.3). The caller must have asked the
     * user first — the broker does not confirm.
     */
    suspend fun closeView(workspaceId: String, viewId: String) {
        ensureMutationSuccess(http.delete("$httpBase/workspaces/$workspaceId/views/$viewId") {
            authHeader()
        })
    }

    /** POST /views/{id}/move */
    suspend fun moveView(viewId: String, body: MoveViewBody) {
        ensureMutationSuccess(http.post("$httpBase/views/$viewId/move") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(body))
        })
    }

    /** POST /sessions; [trace] files it under a session start (card #75) rather than the launch. */
    suspend fun spawn(req: SpawnRequest, trace: String? = null): SpawnResponse = withTimeout(spawnTimeoutMillis) {
        decode(http.post("$httpBase/sessions") {
            authHeader()
            if (trace != null) attributes.put(PerfRequestKey, PerfRequest(trace, PerfTrace.nextReq()))
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(req))
        })
    }

    /** PUT /settings/config with only #72's git preferences (null: unchanged). */
    suspend fun saveGitPrefs(postCommit: String? = null, smartCommit: String? = null, prPush: String? = null) =
        putJson("$httpBase/settings/config", GitPrefsBody(postCommit, smartCommit, prPush))

    /** GET /settings/config */
    suspend fun getConfig(): AppConfigDto =
        getJson("$httpBase/settings/config")

    /**
     * PUT /settings/config — partial patch. Only non-null args are serialized
     * (explicitNulls=false), so unset fields are never overwritten on the broker.
     * Secret fields (tokens) are write-only — they read back redacted, not echoed.
     */
    suspend fun saveConfig(
        onboarded: Boolean? = null,
        voiceSttEngine: String? = null,
        voiceCleanupModel: String? = null,
        voiceCleanupEngine: String? = null,
        voiceTtsEngine: String? = null,
        voiceLanguages: List<String>? = null,
        claudeOauthToken: String? = null,
        anthropicApiKey: String? = null,
        codexApiKey: String? = null,
        cursorApiKey: String? = null,
        geminiApiKey: String? = null,
    ) = putJson(
        "$httpBase/settings/config",
        ConfigPatchBody(
            onboarded = onboarded,
            voiceSttEngine = voiceSttEngine,
            voiceCleanupModel = voiceCleanupModel,
            voiceCleanupEngine = voiceCleanupEngine,
            voiceTtsEngine = voiceTtsEngine,
            voiceLanguages = voiceLanguages,
            claudeOauthToken = claudeOauthToken,
            anthropicApiKey = anthropicApiKey,
            codexApiKey = codexApiKey,
            cursorApiKey = cursorApiKey,
            geminiApiKey = geminiApiKey,
        ),
    )

    /**
     * POST /speak — server TTS as NDJSON stream of audio chunks.
     * Invokes [onChunk] as each piece arrives so the UI can start playback immediately
     * while later pieces are still being synthesized.
     *
     * Line shape: `{"i":0,"n":3,"mime":"audio/mpeg","audio":"<base64>","engine":"codex"}`
     */
    suspend fun speakStream(
        text: String,
        engine: String? = "codex",
        lang: String? = null,
        // Non-suspend for clean SKIE/Swift interop; callers that need suspend hop themselves.
        onChunk: (ByteArray) -> Unit,
    ) {
        // `preparePost().execute {}`, NOT `post {}`: a plain `post` reads the WHOLE body into memory
        // before it returns, so every chunk would arrive at once after the last one is synthesized.
        // Only inside `execute` is `bodyAsChannel()` the live socket.
        http.preparePost("$httpBase/speak") {
            authHeader()
            header(HttpHeaders.Accept, "application/x-ndjson")
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(SpeakBody(text = text, engine = engine, lang = lang)))
        }.execute { resp ->
            if (!resp.status.isSuccess()) {
                val detail = runCatching { resp.bodyAsText() }.getOrNull().orEmpty()
                error("speak ${resp.status.value}: $detail")
            }
            val channel = resp.bodyAsChannel()
            while (true) {
                val line = channel.readUTF8Line() ?: break
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                val obj = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: continue
                obj["error"]?.jsonPrimitive?.contentOrNull?.let { error("speak: $it") }
                val b64 = obj["audio"]?.jsonPrimitive?.contentOrNull ?: continue
                val bytes = decodeBase64(b64)
                onChunk(bytes)
            }
        }
    }

    /**
     * POST /speak/start → the absolute URL of ONE progressive MP3 for [text], for the platform's
     * own media player: playback starts on the first bytes, ~1 s after this returns, instead of
     * after each piece is fully synthesized. The URL needs no auth header (the id is the
     * capability), which is what lets AVPlayer/MediaPlayer/ffplay open it.
     *
     * Null when the broker predates the route (404), so the caller can fall back to [speakStream].
     * Any other failure throws.
     */
    suspend fun startSpeakAudio(text: String, engine: String? = "codex", lang: String? = null): String? {
        val resp = http.post("$httpBase/speak/start") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(SpeakBody(text = text, engine = engine, lang = lang)))
        }
        if (resp.status == HttpStatusCode.NotFound) return null
        val body = resp.bodyAsText()
        if (!resp.status.isSuccess()) error("speak/start ${resp.status.value}: ${body.take(200)}")
        return httpBase + json.decodeFromString<SpeakStartResponse>(body).url
    }

    /** Collect full /speak stream into one byte array (tests / simple callers). */
    suspend fun speak(text: String, engine: String? = "codex", lang: String? = null): ByteArray {
        val parts = ArrayList<ByteArray>()
        speakStream(text, engine, lang) { parts.add(it) }
        if (parts.isEmpty()) return ByteArray(0)
        if (parts.size == 1) return parts[0]
        val total = parts.sumOf { it.size }
        val out = ByteArray(total)
        var off = 0
        for (p in parts) {
            p.copyInto(out, off)
            off += p.size
        }
        return out
    }

    // ── Agents: install status + link/code login ───────────────────────────────

    /** GET /agents/status → install + auth state per agent CLI. */
    suspend fun agentStatuses(): List<AgentInstallStatus> =
        getJson("$httpBase/agents/status")

    /** POST /agents/<kind>/install → start (or resume) the broker-owned install job. */
    suspend fun startAgentInstall(kind: String): AgentInstallJob {
        val response = http.post("$httpBase/agents/${urlEncode(kind)}/install") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(EmptyBody()))
        }
        // The broker intentionally returns 409 with the live job when an install is
        // already running. Treat that as a resumable success, like the web client.
        if (response.status.isSuccess() || response.status.value == 409) {
            return json.decodeFromString(response.bodyAsText())
        }
        return decode(response)
    }

    /** GET /agents/<kind>/install → poll the latest install job. */
    suspend fun agentInstallState(kind: String): AgentInstallJob =
        getJson("$httpBase/agents/${urlEncode(kind)}/install")

    /** POST /agents/<kind>/login → starts a CLI login, returns the initial state. */
    suspend fun startAgentLogin(kind: String): AgentLoginState =
        postReturningJson("$httpBase/agents/${urlEncode(kind)}/login", EmptyBody())

    /** GET /agents/<kind>/login → poll the current login state. */
    suspend fun agentLoginState(kind: String): AgentLoginState =
        getJson("$httpBase/agents/${urlEncode(kind)}/login")

    /** POST /agents/<kind>/login/code {code} — hand the CLI a pasted device code. */
    suspend fun sendAgentLoginCode(kind: String, code: String) =
        postJson("$httpBase/agents/${urlEncode(kind)}/login/code", AgentCodeBody(code))

    /** POST /agents/<kind>/login/cancel — abort an in-progress login. */
    suspend fun cancelAgentLogin(kind: String) {
        http.post("$httpBase/agents/${urlEncode(kind)}/login/cancel") {
            authHeader()
        }
    }

    // ── Accounts ───────────────────────────────────────────────────────────────

    /** GET /accounts[?agent=] → every agent's accounts (system ones first), without secrets. */
    suspend fun accounts(agent: String? = null): List<AccountDto> =
        getJson<AccountsListResponse>(
            if (agent == null) "$httpBase/accounts" else "$httpBase/accounts?agent=${urlEncode(agent)}",
        ).accounts

    /** POST /accounts — add an API key (`api_key`) or setup token (`token`) account. */
    suspend fun addAccount(agent: String, method: String, secret: String, label: String? = null): AccountDto =
        postReturningJson("$httpBase/accounts", AddAccountBody(agent, method, secret, label))

    /** DELETE /accounts/<id>[?deleteHome=1] — [deleteHome] also removes a subscription's login home. */
    suspend fun removeAccount(id: String, deleteHome: Boolean = false) {
        val q = if (deleteHome) "?deleteHome=1" else ""
        ensureMutationSuccess(http.delete("$httpBase/accounts/${urlEncode(id)}$q") { authHeader() })
    }

    /** GET /accounts/<id>/removal → how many chats removing it moves, and to which account (#106). */
    suspend fun accountRemovalPlan(id: String): AccountRemovalPlanDto = getJson("$httpBase/accounts/${urlEncode(id)}/removal")

    /** POST /accounts/login — start a guided login (`loginAs`: subscription | token; Codex defaults to token). */
    suspend fun startAccountLogin(agent: String, loginAs: String? = null, email: String? = null, label: String? = null): AccountLoginStateDto =
        postReturningJson("$httpBase/accounts/login", AccountLoginBody(agent, loginAs, email, label))

    /** GET /accounts/login/<loginId> → poll a guided login. */
    suspend fun accountLoginState(loginId: String): AccountLoginStateDto =
        getJson("$httpBase/accounts/login/${urlEncode(loginId)}")

    /** POST /accounts/login/<loginId>/code — the code from the sign-in page (Claude). */
    suspend fun sendAccountLoginCode(loginId: String, code: String) =
        postJson("$httpBase/accounts/login/${urlEncode(loginId)}/code", AgentCodeBody(code))

    /** POST /accounts/login/<loginId>/cancel. */
    suspend fun cancelAccountLogin(loginId: String) =
        postJson("$httpBase/accounts/login/${urlEncode(loginId)}/cancel", EmptyBody())

    /** POST /sessions/<id>/account — switch a running session to another account of its agent. */
    suspend fun setSessionAccount(sessionId: String, account: String): SessionAccountResult =
        postReturningJson("$httpBase/sessions/${urlEncode(sessionId)}/account", SessionAccountBody(account))

    /** GET /settings/accounts. */
    suspend fun accountsSettings(): AccountsSettingsDto = getJson("$httpBase/settings/accounts")

    /** PUT /settings/accounts {autoSwitch}. */
    suspend fun setAccountsAutoSwitch(enabled: Boolean): AccountsSettingsDto =
        decode(http.put("$httpBase/settings/accounts") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(AccountsSettingsPatch(autoSwitch = enabled)))
        })

    /** PUT /settings/accounts {autoResume} (#92). */
    suspend fun setAccountsAutoResume(enabled: Boolean): AccountsSettingsDto =
        decode(http.put("$httpBase/settings/accounts") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(AccountsSettingsPatch(autoResume = enabled)))
        })

    /** PUT /settings/accounts {compactBeforeWait} (#146). */
    suspend fun setAccountsCompactBeforeWait(enabled: Boolean): AccountsSettingsDto =
        decode(http.put("$httpBase/settings/accounts") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(AccountsSettingsPatch(compactBeforeWait = enabled)))
        })

    /** DELETE /sessions/<id>/limit-wait — the session no longer resumes by itself (#92). */
    suspend fun cancelLimitWait(sessionId: String) {
        ensureMutationSuccess(http.delete("$httpBase/sessions/${urlEncode(sessionId)}/limit-wait") { authHeader() })
    }

    /** POST /sessions/<id>/limit-wait/resume — resume a waiting session now (#92). */
    suspend fun resumeLimitWait(sessionId: String) {
        ensureMutationSuccess(http.post("$httpBase/sessions/${urlEncode(sessionId)}/limit-wait/resume") { authHeader() })
    }

    // ── opencode providers (key + oauth) ───────────────────────────────────────

    /** GET /opencode/providers → providers with their auth methods (bare array). */
    suspend fun openCodeProviders(): List<OpenCodeProvider> =
        getJson("$httpBase/opencode/providers")

    /** POST /opencode/auth/key {providerId, key} — save an API key for a provider. */
    suspend fun setOpenCodeKey(providerId: String, key: String) =
        postJson("$httpBase/opencode/auth/key", OpenCodeKeyBody(providerId, key))

    /** POST /opencode/auth/oauth/start {providerId, method} → { url, instructions? }.
     *  `method` is the [OpenCodeAuthMethod.index] of the oauth method. */
    suspend fun startOpenCodeOAuth(providerId: String, method: Int): OpenCodeOAuthStart =
        postReturningJson("$httpBase/opencode/auth/oauth/start", OpenCodeOAuthStartBody(providerId, method))

    /** POST /opencode/auth/oauth/finish {providerId, method, code} — complete oauth. */
    suspend fun finishOpenCodeOAuth(providerId: String, method: Int, code: String) =
        postJson("$httpBase/opencode/auth/oauth/finish", OpenCodeOAuthFinishBody(providerId, method, code))

    // ── Editor / LSP settings ──────────────────────────────────────────────────

    /** GET /settings/editor → { lsp: { servers } }. */
    suspend fun getEditorSettings(): EditorSettingsResponse =
        getJson("$httpBase/settings/editor")

    /** PUT /settings/editor {lsp:{servers:{<id>:{enabled}}}} → updated settings.
     *  Partial: only the named server's `enabled` is changed. */
    suspend fun setLspEnabled(id: String, enabled: Boolean): EditorSettingsResponse =
        decode(http.put("$httpBase/settings/editor") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(LspTogglePatch(LspEnablePatch(mapOf(id to LspServerEnable(enabled))))))
        })

    /** POST /settings/editor/lsp/<id>/install → { ok, lines } (install log). */
    suspend fun installEditorLsp(id: String): LspInstallResult =
        postReturningJson("$httpBase/settings/editor/lsp/${urlEncode(id)}/install", EmptyBody())

    /** POST /settings/editor/lsp/custom — register a custom LSP server → { ok, error?, lsp? }. */
    suspend fun addCustomEditorLsp(
        id: String,
        label: String,
        command: String,
        extensions: List<String>,
        args: List<String> = emptyList(),
        languageId: String? = null,
        installCmd: String? = null,
    ): LspMutationResult =
        postReturningJson(
            "$httpBase/settings/editor/lsp/custom",
            AddCustomLspBody(id, label, command, args, extensions, languageId, installCmd),
        )

    /** DELETE /settings/editor/lsp/custom/<id> → { ok, error?, lsp? }. */
    suspend fun removeCustomEditorLsp(id: String): LspMutationResult =
        decode(http.delete("$httpBase/settings/editor/lsp/custom/${urlEncode(id)}") {
            authHeader()
        })

    // ── System: restart + update status ────────────────────────────────────────

    /**
     * POST /system/restart — restart the broker service.
     * Non-2xx throws [CancellationException] (same SKIE-safe contract as other mutations) so
     * callers can distinguish accepted restarts from 5xx / unreachable failures.
     */
    suspend fun restartBroker() {
        ensureMutationSuccess(
            http.post("$httpBase/system/restart") { authHeader() },
        )
    }

    /**
     * POST /system/restart, read for the machine page: a 409 is a broker no service manager runs, which refuses
     * rather than stop for good ([BrokerRestart.CantRestartItself]); any other non-2xx is [BrokerRestart.Failed].
     * Transport failures throw, as every call here does.
     */
    suspend fun restartBrokerResult(): BrokerRestart {
        val resp = http.post("$httpBase/system/restart") { authHeader() }
        return when {
            resp.status.isSuccess() -> BrokerRestart.Accepted
            resp.status.value == 409 -> BrokerRestart.CantRestartItself
            else -> BrokerRestart.Failed
        }
    }


    /**
     * POST /system/install-git — start the OS's own git installer ON THE HOST (macOS:
     * `xcode-select --install`; Windows: winget). The body is decoded for every status, so a
     * manual host answers `error="manual"` + `hint` instead of throwing; an empty or undecodable
     * non-2xx body becomes a synthetic `error`.
     */
    suspend fun installGit(): InstallGitResult {
        val resp = http.post("$httpBase/system/install-git") { authHeader() }
        val text = resp.bodyAsText()
        val decoded = runCatching { json.decodeFromString<InstallGitResult>(text) }.getOrNull()
            ?: InstallGitResult(error = text.ifBlank { "HTTP ${resp.status.value}" })
        if (!resp.status.isSuccess() && decoded.error.isNullOrBlank()) {
            return decoded.copy(ok = false, error = "HTTP ${resp.status.value}")
        }
        return decoded
    }

    /** GET /api/update/status → in-app updater state (cached; no network re-poll). */
    suspend fun updateStatus(): UpdateStatus =
        getJson("$httpBase/api/update/status")

    /**
     * POST /api/update/check → force the broker to poll versions.json now and
     * return the post-check status (same shape as [updateStatus]). Used by
     * client Recheck buttons so they don't only re-read a stale cache.
     */
    suspend fun checkUpdate(): UpdateStatus {
        val resp = http.post("$httpBase/api/update/check") { authHeader() }
        return decode(resp)
    }

    /** POST /api/update/run → start the broker's self-update (binary mode only).
     *  The broker returns 202 `{started:true}` and updates asynchronously (poll
     *  [updateStatus] for downloading→swapping→restart-required), 409 `{error:"busy"}`
     *  if an update is already running, or 400 `{error,instruction}` for
     *  source/docker/disabled installs. The body is decoded for every status.
     *  Empty / uninformative non-2xx bodies (e.g. `500 {}`) get a synthetic `error` so
     *  clients never treat "nothing happened" as success. */
    suspend fun runUpdate(): RunUpdateResult {
        val resp = http.post("$httpBase/api/update/run") { authHeader() }
        val text = resp.bodyAsText()
        val decoded = try {
            json.decodeFromString<RunUpdateResult>(text)
        } catch (e: Throwable) {
            RunUpdateResult(error = text.ifBlank { "HTTP ${resp.status.value}" })
        }
        if (!resp.status.isSuccess() &&
            !decoded.started &&
            decoded.error.isNullOrBlank() &&
            decoded.instruction.isNullOrBlank()
        ) {
            return decoded.copy(error = "HTTP ${resp.status.value}")
        }
        return decoded
    }


    /** GET /settings/keep-awake → the setting and whether it holds right now. */
    suspend fun getKeepAwake(): KeepAwakeState =
        getJson("$httpBase/settings/keep-awake")

    /**
     * PUT /settings/keep-awake → the new state. Only the host computer itself may call it (a
     * direct loopback caller, i.e. the desktop app on that computer); from anywhere else the
     * broker answers 403 `{error:"only on this computer"}`, which throws like every non-2xx.
     */
    suspend fun setKeepAwake(enabled: Boolean? = null, onBattery: Boolean? = null): KeepAwakeState =
        decode(http.put("$httpBase/settings/keep-awake") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(KeepAwakePatch(enabled, onBattery)))
        })

    /** GET /settings/telemetry → whether this host sends anonymous usage events, and why. */
    suspend fun getTelemetry(): TelemetryState =
        getJson("$httpBase/settings/telemetry")

    /** PUT /settings/telemetry → the new state. Any paired device may change it. */
    suspend fun setTelemetry(enabled: Boolean): TelemetryState =
        decode(http.put("$httpBase/settings/telemetry") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(TelemetryPatch(enabled)))
        })

    /** GET /settings/telemetry/recent → the last 50 events, as sent. */
    suspend fun getTelemetryRecent(): TelemetryRecent =
        getJson("$httpBase/settings/telemetry/recent")

    /** GET /settings/curator → {config:{enabled,hour,minute,agent,model,reasoningLevel}, nextRun} */
    suspend fun getCuratorSettings(): CuratorSettingsResponse =
        getJson("$httpBase/settings/curator")

    /**
     * PUT /settings/curator → updated {config, nextRun}. A null model or effort ("Default") goes out
     * as "", the broker's "back to the agent's own": null itself is never sent, and a key left out
     * keeps whatever model was stored before.
     */
    suspend fun saveCuratorSettings(config: CuratorConfig): CuratorSettingsResponse =
        decode(http.put("$httpBase/settings/curator") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(config.copy(model = config.model ?: "", reasoningLevel = config.reasoningLevel ?: "")))
        })

    /** POST /settings/curator/run-now — non-2xx throws (same contract as postJson/putJson). */
    suspend fun runCuratorNow() {
        ensureMutationSuccess(http.post("$httpBase/settings/curator/run-now") {
            authHeader()
        })
    }

    /** GET /usage → typed per-provider usage (Claude / Codex / Cursor / opencode / grok) */
    suspend fun usage(): UsageResponse = getJson("$httpBase/usage")

    /** POST /usage/refresh → kick a live refresh; returns the current snapshot immediately
     *  with [UsageResponse.refreshing] populated. [force] ignores the 5-min throttle. */
    suspend fun refreshUsage(providers: List<String>? = null, force: Boolean = true): UsageResponse =
        postReturningJson("$httpBase/usage/refresh", RefreshUsageBody(providers, force))

    /** POST /usage/codex/reset → redeem one banked Codex rate-limit reset. */
    suspend fun redeemCodexReset(): CodexResetResult =
        postReturningJson("$httpBase/usage/codex/reset", EmptyBody())

    /** POST /usage/claude/reset → spend one banked Claude limit reset. */
    suspend fun redeemClaudeReset(): ClaudeResetResult =
        postReturningJson("$httpBase/usage/claude/reset", EmptyBody())

    /** GET /devices */
    suspend fun devices(): List<DeviceDto> =
        getJson("$httpBase/devices")

    /** POST /devices {name} → { url, name }: a one-time pairing URL for the device */
    suspend fun addDevice(name: String): AddDeviceResponse =
        decode(http.post("$httpBase/devices") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(AddDeviceBody(name)))
        })

    /**
     * PATCH /devices/<urlencoded name> {name} → the renamed device (#97). Non-2xx throws: 409 `name_taken`
     * (another device has it), 404 (not paired any more), 400 `name_invalid` (blank or too long).
     */
    suspend fun renameDevice(name: String, newName: String): DeviceDto =
        decode(http.patch("$httpBase/devices/${urlEncode(name)}") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(AddDeviceBody(newName)))
        })

    /** DELETE /devices/<urlencoded name> — non-2xx throws (same contract as postJson/putJson). */
    suspend fun revokeDevice(name: String) {
        ensureMutationSuccess(http.delete("$httpBase/devices/${urlEncode(name)}") {
            authHeader()
        })
    }

    /** GET /archived-sessions */
    suspend fun archived(): List<ArchivedDto> =
        getJson("$httpBase/archived-sessions")

    /** POST /sessions/<id>/resume */
    suspend fun resume(id: String) {
        http.post("$httpBase/sessions/$id/resume") {
            authHeader()
        }
    }

    /** POST /sessions/<id>/interrupt — soft-stop the running agent */
    suspend fun interrupt(id: String) {
        http.post("$httpBase/sessions/$id/interrupt") {
            authHeader()
        }
    }

    /** POST /sessions/<id>/subagents/<subagentId>/message {text}. */
    suspend fun messageSubagent(id: String, subagentId: String, text: String): SubagentActionResult =
        subagentAction(http.post("$httpBase/sessions/${urlEncode(id)}/subagents/${urlEncode(subagentId)}/message") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(SubagentMessageBody(text)))
        })

    /** POST /sessions/<id>/subagents/<subagentId>/stop. */
    suspend fun stopSubagent(id: String, subagentId: String): SubagentActionResult =
        subagentAction(http.post("$httpBase/sessions/${urlEncode(id)}/subagents/${urlEncode(subagentId)}/stop") {
            authHeader()
        })

    /** A 4xx with the broker's `{ok:false,error}` is an answer, not a failure: say why. */
    private suspend fun subagentAction(resp: HttpResponse): SubagentActionResult {
        if (resp.status.value in 400..499) {
            val refused = runCatching { json.decodeFromString<SubagentActionResult>(resp.bodyAsText()) }.getOrNull()
            if (refused != null) return refused.copy(ok = false)
        }
        return decode(resp)
    }

    /** GET /sessions/<id>/git/status */
    suspend fun gitStatus(id: String): GitRemoteStatus = gitStatus("sessions", id)

    /** GET /<sessions|workspaces>/<id>/git/status (#72: a chat in a folder has it too). */
    suspend fun gitStatus(scope: String, id: String): GitRemoteStatus =
        getJson("$httpBase/$scope/$id/git/status")

    /** POST /<sessions|workspaces>/<id>/git/<fetch|publish|push|pull> */
    suspend fun gitOp(scope: String, id: String, op: String): GitOpResult =
        decode(http.post("$httpBase/$scope/$id/git/$op") {
            authHeader()
        })

    /** POST …/git/publish to a remote picked (VS Code's Publish Branch with several remotes). */
    suspend fun gitPublishTo(scope: String, id: String, remote: String): GitOpResult =
        decode(http.post("$httpBase/$scope/$id/git/publish") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(PublishToBody(remote)))
        })
    suspend fun gitFetch(id: String): GitOpResult = gitOp("sessions", id, "fetch")
    suspend fun gitPublish(id: String): GitOpResult = gitOp("sessions", id, "publish")
    suspend fun gitPush(id: String): GitOpResult = gitOp("sessions", id, "push")
    suspend fun gitPull(id: String): GitOpResult = gitOp("sessions", id, "pull")

    // ── #72 Source Control: every write answers, a refusal (4xx) included, so the pane can say why ──

    private suspend inline fun <reified R> answer(url: String, body: String, fallback: (String) -> R): R {
        val resp = http.post(url) {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        val text = resp.bodyAsText()
        // The router's plain "not found" (no JSON): this broker predates the route, so say that, not "not found".
        if (resp.status == HttpStatusCode.NotFound && !text.trimStart().startsWith("{")) return fallback(ROUTE_MISSING)
        return runCatching { json.decodeFromString<R>(text) }.getOrElse { fallback(text.take(200)) }
    }

    /** POST /<sessions|workspaces>/<id>/git/<commit|uncommit|resolve|abort> */
    suspend fun gitWrite(scope: String, id: String, op: String, body: CommitRequest): GitWriteResult =
        answer("$httpBase/$scope/$id/git/$op", json.encodeToString(body)) { GitWriteResult(reason = "failed", message = it) }

    /** POST /<sessions|workspaces>/<id>/git/discard */
    suspend fun gitDiscard(scope: String, id: String, body: DiscardRequest): GitWriteResult =
        answer("$httpBase/$scope/$id/git/discard", json.encodeToString(body)) { GitWriteResult(reason = "failed", message = it) }

    /** GET /<sessions|workspaces>/<id>/git/history?repo= */
    suspend fun gitHistory(scope: String, id: String, repo: String): GitHistory =
        getJson("$httpBase/$scope/$id/git/history?repo=${urlEncode(repo)}")

    /** POST /sessions/<id>/git/latest: the chat's base merged in. */
    suspend fun gitLatest(sessionId: String): LatestResult =
        answer("$httpBase/sessions/$sessionId/git/latest", "{}") { LatestResult(message = it) }

    /** POST /sessions/<id>/git/latest/undo: back to [before], only while the branch is still at [after]. */
    suspend fun gitLatestUndo(sessionId: String, before: String, after: String): GitWriteResult =
        answer("$httpBase/sessions/$sessionId/git/latest/undo", json.encodeToString(UndoLatestBody(before, after))) { GitWriteResult(reason = "failed", message = it) }

    /** GET /sessions/<id>/git/branches */
    suspend fun gitBranches(sessionId: String): GitBranches =
        getJson("$httpBase/sessions/$sessionId/git/branches")

    /** GET /projects/branches?dir= (#152): the project folder's branches, each with where it is open. */
    suspend fun projectBranches(dir: String): GitBranches =
        getJson("$httpBase/projects/branches?dir=${urlEncode(dir)}")

    /** GET /projects/folder-state?dir= (#152) */
    suspend fun projectFolderState(dir: String): ProjectFolderState =
        getJson("$httpBase/projects/folder-state?dir=${urlEncode(dir)}")

    /** POST /projects/switch (#152): the project folder to [name], only when it is clean (else `dirty`). */
    suspend fun projectSwitch(dir: String, name: String): GitSwitchResult =
        answer("$httpBase/projects/switch", json.encodeToString(ProjectSwitchBody(dir, name))) { GitSwitchResult(message = it) }

    /** GET /projects/prs?dir=&q= (#152): origin's open PRs / MRs, searched. */
    suspend fun projectPrs(dir: String, q: String = ""): OpenPrList =
        getJson("$httpBase/projects/prs?dir=${urlEncode(dir)}" + if (q.isBlank()) "" else "&q=${urlEncode(q.trim())}")

    /** GET /projects/pr?dir=&ref= (#152): one by #N, !N, N or its URL. */
    suspend fun projectPr(dir: String, ref: String): OpenPrRead =
        getJson("$httpBase/projects/pr?dir=${urlEncode(dir)}&ref=${urlEncode(ref.trim())}")

    /** GET /settings/branch-prefix (#152) */
    suspend fun branchPrefixSetting(): BranchPrefixSetting = getJson("$httpBase/settings/branch-prefix")

    /**
     * PUT /settings/branch-prefix (#152): [prefix] null = back to automatic, "" = none. The null goes as JSON null. A
     * 400 is a prefix git won't take: [BranchPrefixSetting.refused], so the page can say that rather than "no answer".
     */
    suspend fun setBranchPrefixSetting(prefix: String?): BranchPrefixSetting {
        val resp = http.put("$httpBase/settings/branch-prefix") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(if (prefix == null) "{\"branchPrefix\":null}" else json.encodeToString(BranchPrefixSetting(branchPrefix = prefix)))
        }
        if (resp.status.value == 400) return BranchPrefixSetting(refused = true)
        return decode(resp)
    }

    /** GET /settings/search-engine (#196) */
    suspend fun searchEngineSetting(): SearchEngineSetting = getJson("$httpBase/settings/search-engine")

    /** PUT /settings/search-engine (#196): [engine] a preset's id or a `%s` template. A 400 is [SearchEngineSetting.refused]. */
    suspend fun setSearchEngineSetting(engine: String): SearchEngineSetting {
        val resp = http.put("$httpBase/settings/search-engine") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(SearchEngineSetting(engine = engine)))
        }
        if (resp.status.value == 400) return SearchEngineSetting(refused = true)
        return decode(resp)
    }

    /** GET /projects/prefs?dir= (#152) */
    suspend fun projectPrefs(dir: String): ProjectPrefs =
        getJson("$httpBase/projects/prefs?dir=${urlEncode(dir)}")

    /** PUT /projects/prefs (#152): remembers the user's pick; answers the prefs as they now are. */
    suspend fun setProjectPrefs(dir: String, workIn: String? = null, branchPrefix: String? = null): ProjectPrefs =
        decode(http.put("$httpBase/projects/prefs") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(ProjectPrefsPatch(dir, workIn, branchPrefix)))
        })

    /** POST /sessions/<id>/git/switch: to a branch, or a new one ([create]). */
    suspend fun gitSwitch(sessionId: String, name: String, create: Boolean): GitSwitchResult =
        answer("$httpBase/sessions/$sessionId/git/switch", json.encodeToString(SwitchBody(name, create))) { GitSwitchResult(message = it) }

    /** GET /<sessions|workspaces>/<id>/git/pr[?fresh=1] */
    suspend fun gitPr(scope: String, id: String, fresh: Boolean = false): PrRead =
        getJson("$httpBase/$scope/$id/git/pr" + if (fresh) "?fresh=1" else "")

    /** POST /<sessions|workspaces>/<id>/git/pr: opens it (the branch is published first when it must be). */
    suspend fun gitPrCreate(scope: String, id: String, body: PrCreateRequest): PrCreateResult =
        answer("$httpBase/$scope/$id/git/pr", json.encodeToString(body)) { PrCreateResult(message = it) }

    /** POST /<sessions|workspaces>/<id>/git/pr/ready */
    suspend fun gitPrReady(scope: String, id: String, number: Int): GitWriteResult =
        answer("$httpBase/$scope/$id/git/pr/ready", json.encodeToString(PrNumberBody(number))) { GitWriteResult(reason = "failed", message = it) }

    /** POST /<sessions|workspaces>/<id>/git/pr/text: the title and description for the Create form. */
    suspend fun gitPrText(scope: String, id: String, target: String?): PrText =
        answer("$httpBase/$scope/$id/git/pr/text", json.encodeToString(PrTextBody(target))) { PrText() }

    /** POST /<sessions|workspaces>/<id>/git/remote: add a remote (reason exists | bad on a refusal). */
    suspend fun gitAddRemote(scope: String, id: String, name: String, url: String): GitWriteResult =
        answer("$httpBase/$scope/$id/git/remote", json.encodeToString(RemoteBody(name, url))) { GitWriteResult(reason = "failed", message = it) }

    /** POST /<sessions|workspaces>/<id>/git/publish-new: create the repo on GitHub / GitLab from this folder and push. */
    suspend fun gitPublishNew(scope: String, id: String, forge: String, visibility: String, name: String? = null): PublishNewResult =
        answer("$httpBase/$scope/$id/git/publish-new", json.encodeToString(PublishNewBody(forge, visibility, name))) { PublishNewResult(message = it) }

    /** GET /<sessions|workspaces>/<id>/git/pr/base?target=: the extension's two checks; no target: the default one. */
    suspend fun gitPrBase(scope: String, id: String, target: String?, fresh: Boolean = false): PrBaseCheck =
        getJson("$httpBase/$scope/$id/git/pr/base?target=${urlEncode(target.orEmpty())}" + if (fresh) "&fresh=1" else "")

    /** GET /<sessions|workspaces>/<id>/git/pr/check-log?url=: a failing check's log tail. */
    suspend fun gitPrCheckLog(scope: String, id: String, checkUrl: String): PrCheckLog =
        getJson("$httpBase/$scope/$id/git/pr/check-log?url=${urlEncode(checkUrl)}")

    /**
     * POST /sessions/<id>/finish — kick off the finish job for the session branch.
     * `action`: "merge" | "pr" | "keep" | "discard" (broker defaults to "merge").
     *
     * Returns the *initial* [FinishResult] decode of the launched job (typically
     * `status:"running"`); the terminal outcome is delivered on the WS `finish_job`
     * frame ([dev.supermux.proto.FinishJobFrame]).
     */
    suspend fun finish(
        id: String,
        action: String? = null,
        commitFirst: Boolean? = null,
        commitMessage: String? = null,
        prTitle: String? = null,
        prBody: String? = null,
        draft: Boolean? = null,
        keep: Boolean? = null,
    ): FinishResult =
        decode(http.post("$httpBase/sessions/$id/finish") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(FinishBody(
                action, commitFirst, commitMessage, prTitle, prBody, draft, keep,
            )))
        })

    /** GET /sessions/<id>/finish/readiness — preflight for the finish menu. */
    suspend fun finishReadiness(id: String): FinishReadiness =
        getJson("$httpBase/sessions/$id/finish/readiness")

    /** POST /sessions/<id>/message — post a message to the agent (e.g. a "Send to agent" fix request). */
    suspend fun sendMessage(id: String, text: String) {
        http.post("$httpBase/sessions/$id/message") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(MessageBody(text)))
        }
    }

    /** #167: what POST /sessions/<id>/send answered. */
    sealed interface ShareSendOutcome {
        data object Ok : ShareSendOutcome
        data class Refused(val status: Int, val error: String) : ShareSendOutcome
    }

    /**
     * #167: POST /sessions/<id>/send — a share as a normal user message, with uploads this device made. The broker
     * accepts one [clientMessageId] once (`web-…`), so a queued share can be retried safely. A refusal comes back as
     * [ShareSendOutcome.Refused]; an unreachable host throws, like every other call here.
     */
    suspend fun sendShare(id: String, clientMessageId: String, text: String, attachments: List<String>): ShareSendOutcome {
        val resp = try {
            http.post("$httpBase/sessions/${urlEncode(id)}/send") {
                authHeader()
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(ShareSendBody(text, attachments, clientMessageId)))
            }
        } catch (c: CancellationException) {
            throw c
        } catch (e: Throwable) {
            throw CancellationException("$UNAVAILABLE: ${e.message}")
        }
        if (resp.status.isSuccess()) return ShareSendOutcome.Ok
        val body = runCatching { resp.bodyAsText() }.getOrDefault("")
        val err = runCatching { json.parseToJsonElement(body).jsonObject["error"]?.jsonPrimitive?.content }.getOrNull()
        return ShareSendOutcome.Refused(resp.status.value, err ?: "HTTP ${resp.status.value}")
    }

    /** GET /api/pas — the Agents (kept on the old path so pre-Agents brokers answer too). */
    suspend fun listPAs(): List<PADto> = getJson<PAListResponse>("$httpBase/api/pas").pas

    /** POST /api/pas {name, agent?, model?, avatar?} — create an Agent. Non-2xx throws. */
    suspend fun createPA(name: String, agent: String? = null, model: String? = null, avatar: String? = null, reasoningLevel: String? = null) =
        postJson("$httpBase/api/pas", CreatePABody(name, agent, model, avatar, reasoningLevel))

    suspend fun updatePA(id: String, isDefault: Boolean? = null, name: String? = null) =
        patchJson("$httpBase/api/pas/${urlEncode(id)}", UpdatePABody(isDefault, name))

    /** GET /applets (#117): this host's applets, with their pins. */
    suspend fun applets(): List<AppletDto> =
        getJson("$httpBase/applets")

    /** GET an applet's icon ([AppletDto.iconUrl]) with this client's bearer: raw bytes, null on non-2xx. */
    suspend fun appletIconBytes(applet: AppletDto): ByteArray? {
        val path = applet.iconUrl ?: return null
        val resp = http.get("$httpBase$path?v=${urlEncode(applet.updatedAt)}") { authHeader() }
        return if (resp.status.isSuccess()) resp.bodyAsBytes() else null
    }

    /**
     * POST /applets/<name>/pin or /unpin: the host's one list of sidebar applets. The broker's reason when it
     * refuses (the grid is full, the applet is gone) is the error message.
     */
    suspend fun pinApplet(name: String, pinned: Boolean) {
        val resp = http.post("$httpBase/applets/${urlEncode(name)}/${if (pinned) "pin" else "unpin"}") { authHeader() }
        if (!resp.status.isSuccess()) {
            val body = resp.bodyAsText()
            throw IllegalStateException(
                runCatching { json.parseToJsonElement(body).jsonObject["error"]?.jsonPrimitive?.contentOrNull }.getOrNull() ?: "HTTP ${resp.status.value}",
            )
        }
    }

    /**
     * #165: POST /applets/<name>/widget/actions/<action> {args}: a widget button or toggle. The applet's new widget
     * document, or null when it has none; the broker's reason when it refuses is the error message.
     */
    suspend fun appletWidgetAction(name: String, action: String, args: JsonObject?): JsonObject? {
        val body = appletCall(http.post("$httpBase/applets/${urlEncode(name)}/widget/actions/${urlEncode(action)}") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { args?.let { put("args", it) } }.toString())
        })
        return runCatching { json.parseToJsonElement(body).jsonObject["widget"] as? JsonObject }.getOrNull()
    }

    /** #165: an applet's page ([path] relative to the host, e.g. its widget.html) as text, with this client's key. */
    suspend fun authedGetText(path: String): String {
        val resp = http.get("$httpBase$path") { authHeader() }
        if (!resp.status.isSuccess()) throw IllegalStateException("HTTP ${resp.status.value}")
        return resp.bodyAsText()
    }

    /** GET /applets/<name>: Applet info. */
    suspend fun appletDetail(name: String): AppletDetailDto =
        getJson("$httpBase/applets/${urlEncode(name)}")

    /** One owner call on an applet; the broker's reason when it refuses is the exception's message. */
    private suspend fun appletCall(resp: HttpResponse): String {
        val body = resp.bodyAsText()
        if (!resp.status.isSuccess()) {
            throw IllegalStateException(
                runCatching { json.parseToJsonElement(body).jsonObject["error"]?.jsonPrimitive?.contentOrNull }.getOrNull() ?: "HTTP ${resp.status.value}",
            )
        }
        return body
    }

    /** POST /applets/<name>/jobs/<job>/run: runs it now and waits for its end. */
    suspend fun runAppletJob(name: String, job: String): AppletJobRunDto =
        json.decodeFromString(AppletJobRunDto.serializer(), appletCall(http.post("$httpBase/applets/${urlEncode(name)}/jobs/${urlEncode(job)}/run") { authHeader() }))

    /** GET /applets/<name>/jobs/<job>/runs: its last runs, newest first. */
    suspend fun appletJobRuns(name: String, job: String): List<AppletJobRunDto> =
        getJson("$httpBase/applets/${urlEncode(name)}/jobs/${urlEncode(job)}/runs")

    /** PUT /applets/<name>/secrets/<secret> (owner only): the value goes to the applet's server and jobs, never back here. */
    suspend fun setAppletSecret(name: String, secret: String, value: String, expiresAt: String? = null) {
        appletCall(http.put("$httpBase/applets/${urlEncode(name)}/secrets/${urlEncode(secret)}") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(AppletValueBody.serializer(), AppletValueBody(value, expiresAt)))
        })
    }

    suspend fun removeAppletSecret(name: String, secret: String) {
        appletCall(http.delete("$httpBase/applets/${urlEncode(name)}/secrets/${urlEncode(secret)}") { authHeader() })
    }

    /** PUT /applets/<name>/settings/<key>: a value for one of the applet's own options. */
    suspend fun setAppletSetting(name: String, key: String, value: String) {
        appletCall(http.put("$httpBase/applets/${urlEncode(name)}/settings/${urlEncode(key)}") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(AppletValueBody.serializer(), AppletValueBody(value)))
        })
    }

    /** PATCH /applets/<name> {title}: Settings ▸ Name. */
    suspend fun setAppletTitle(name: String, title: String) {
        appletCall(http.patch("$httpBase/applets/${urlEncode(name)}") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(AppletTitleBody.serializer(), AppletTitleBody(title)))
        })
    }

    /** POST /applets/<name>/stop or /start. */
    suspend fun setAppletStopped(name: String, stopped: Boolean) {
        appletCall(http.post("$httpBase/applets/${urlEncode(name)}/${if (stopped) "stop" else "start"}") { authHeader() })
    }

    /** POST /applets/<name>/ask: supermux.agent.ask, after his click in the applet's window. */
    suspend fun askApplet(name: String, text: String, agent: String? = null): AppletAskResponse =
        json.decodeFromString(AppletAskResponse.serializer(), appletCall(http.post("$httpBase/applets/${urlEncode(name)}/ask") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(AppletAskBody.serializer(), AppletAskBody(text, agent)))
        }))

    /** POST /applets/<name>/chat: the applet's own chat ("Change it in a chat"), made if needed. */
    suspend fun appletChat(name: String): AppletAskResponse =
        json.decodeFromString(AppletAskResponse.serializer(), appletCall(http.post("$httpBase/applets/${urlEncode(name)}/chat") { authHeader() }))

    /** POST /applets/<name>/installs {where}: this device put the applet on its launcher. */
    suspend fun addAppletInstall(name: String, where: String) {
        appletCall(http.post("$httpBase/applets/${urlEncode(name)}/installs") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(AppletWhereBody.serializer(), AppletWhereBody(where)))
        })
    }

    /** DELETE /applets/<name> (owner only): gone from every device, kept 30 days. */
    suspend fun deleteApplet(name: String) {
        appletCall(http.delete("$httpBase/applets/${urlEncode(name)}") { authHeader() })
    }

    /** GET /proxies */
    suspend fun proxies(): List<ProxyDto> =
        getJson("$httpBase/proxies")

    /** POST /proxies {sessionName, port, domain?} */
    suspend fun createProxy(sessionName: String, port: Int, domain: String? = null): CreateProxyResponse =
        decode(http.post("$httpBase/proxies") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(CreateProxyBody(sessionName, port, domain)))
        })

    /** POST /devices/preview-token: a token that opens this host's port previews and nothing else (#105). Bearer only. */
    suspend fun previewToken(): PreviewTokenResponse =
        decode(http.post("$httpBase/devices/preview-token") { authHeader() })

    /** GET /proxies/by-port: the host's `/p/<port>/` template (#105), or null from a broker without by-port previews. */
    suspend fun byPortTemplate(): String? = runCatching { getJson<ByPortDto>("$httpBase/proxies/by-port").url }.getOrNull()

    /** GET /html/<id> (#104): an html card's page text, or null when the broker hasn't it. Never loaded from the broker's origin. */
    suspend fun htmlPage(id: String): String? =
        runCatching { getJson<HtmlPageDto>("$httpBase/html/${urlEncode(id)}").html }.getOrNull()

    /** PATCH /proxies/<domain> {isPublic} */
    suspend fun setProxyPublic(domain: String, isPublic: Boolean) =
        patchJson("$httpBase/proxies/${urlEncode(domain)}", SetProxyPublicBody(isPublic))

    /** DELETE /proxies/<domain> — non-2xx throws (same contract as [revokeDevice]/postJson). */
    suspend fun removeProxy(domain: String) {
        ensureMutationSuccess(http.delete("$httpBase/proxies/${urlEncode(domain)}") {
            authHeader()
        })
    }

    /**
     * POST /upload — raw-body streaming upload.
     *
     * Sends the file bytes verbatim as an `application/octet-stream` body with the
     * metadata in headers, so the broker can stream the body straight to disk
     * without buffering it (the streaming `/upload` contract). The signature is
     * unchanged from the old multipart form, so the iOS/Android call sites are
     * untouched.
     *
     *  - `X-Mux-Session`  — required; the owning session id.
     *  - `X-Mux-Mime`     — the real MIME (the octet-stream body type hides it).
     *  - `X-Mux-Filename` — RFC3986 percent-encoded (header-safe) original name.
     *  - `X-Mux-Kind`     — sent ONLY when [kind] is non-null; else the broker infers it.
     */
    suspend fun upload(
        session: String,
        bytes: ByteArray,
        filename: String,
        mime: String,
        kind: String? = null,
    ): UploadResponse {
        val resp = http.post("$httpBase/upload") {
            authHeader()
            header("X-Mux-Session", session)
            header("X-Mux-Mime", mime)
            header("X-Mux-Filename", percentEncode(filename))
            if (kind != null) header("X-Mux-Kind", kind)
            contentType(ContentType.Application.OctetStream)
            setBody(bytes)
        }
        return decode(resp)
    }

    /** Upload from a base64 payload (iOS hands us `Data` as base64 — fast Kotlin decode). */
    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    suspend fun uploadBase64(
        session: String, base64: String, filename: String, mime: String, kind: String? = null,
    ): UploadResponse =
        upload(session, kotlin.io.encoding.Base64.decode(base64), filename, mime, kind)

    // ── Resumable / chunked upload ───────────────────────────────────────────

    /** Threshold below which a file uploads in a single POST (no init round-trip).
     *  Only decides single-POST vs chunked entry; both handle any size ≤ server cap.
     *  `internal var` so commonTest can force the chunked path with tiny bodies. */
    internal var resumableThresholdBytes = 5L * 1024 * 1024

    /**
     * Upload [source] via the chunked/resumable protocol, reporting absolute
     * progress `(bytesAcked, total)` after each step. Small files take a single
     * POST /upload; large files init → PATCH loop → finalize, resuming from the
     * server offset (HEAD) if a chunk throws. Returns the finalized attachment.
     */
    suspend fun uploadResumable(
        session: String,
        source: ChunkSource,
        filename: String,
        mime: String,
        kind: String? = null,
        onProgress: (sent: Long, total: Long) -> Unit = { _, _ -> },
    ): UploadResponse {
        val total = source.size
        if (total <= resumableThresholdBytes) {
            onProgress(0, total)
            val res = upload(session, source.read(0, total.toInt()), filename, mime, kind)
            onProgress(total, total)
            return res
        }
        return uploadChunked(session, source, filename, mime, kind, total, onProgress)
    }

    private suspend fun uploadChunked(
        session: String, source: ChunkSource, filename: String, mime: String,
        kind: String?, total: Long, onProgress: (Long, Long) -> Unit,
    ): UploadResponse {
        // 1) init
        val init: InitResponse = decode(http.post("$httpBase/upload/init") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(InitRequest(session, mime, filename, kind, total)))
        })
        val uploadId = init.upload_id
        val chunkSize = if (init.chunk_size > 0) init.chunk_size else resumableThresholdBytes

        // 2) PATCH loop, resuming from the server offset on a network throw.
        var offset = init.offset
        var attempts = 0
        val maxAttempts = 5
        while (true) {
            val len = minOf(chunkSize, total - offset).toInt()
            val chunk = source.read(offset, len)
            try {
                val resp = http.patch("$httpBase/upload/$uploadId") {
                    authHeader()
                    header("Upload-Offset", offset.toString())
                    contentType(ContentType.Application.OctetStream)
                    setBody(chunk)
                }
                when (resp.status.value) {
                    200 -> {
                        val pr: PatchResponse = decode(resp)
                        if (pr.file_id != null) {
                            onProgress(total, total)
                            return UploadResponse(pr.file_id, pr.size, pr.mime, pr.name)
                        }
                        offset = pr.offset ?: (offset + len)
                        attempts = 0
                        onProgress(offset, total)
                    }
                    409 -> offset = resp.headers["Upload-Offset"]?.toLongOrNull() ?: offset // resync
                    else -> throw IllegalStateException("resumable upload failed: HTTP ${resp.status.value}")
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Throwable) {
                // Network drop: resync from the server offset and retry (capped).
                if (++attempts > maxAttempts) throw e
                val serverOffset = headUpload(uploadId)
                    ?: throw IllegalStateException("resumable upload lost (HEAD 404 after ${e.message})")
                offset = serverOffset
            }
        }
    }

    /** HEAD /upload/<id> → the server's current stored offset, or null if the
     *  upload is unknown (never created, or already finalized/GC'd). */
    private suspend fun headUpload(uploadId: String): Long? {
        val resp = http.head("$httpBase/upload/$uploadId") {
            authHeader()
        }
        return if (resp.status.value == 200) resp.headers["Upload-Offset"]?.toLongOrNull() else null
    }

    /** GET /files/<urlencoded file_id> — raw bytes of a stored attachment. */
    suspend fun fileBytes(fileId: String): ByteArray? {
        val resp = http.get(fileUrl(fileId)) {
            authHeader()
        }
        return if (resp.status.isSuccess()) resp.bodyAsBytes() else null
    }

    /** Where a stored attachment is served: also what the web's browser download fetches (#95). */
    internal fun fileUrl(fileId: String): String = "$httpBase/files/${urlEncode(fileId)}"

    /**
     * POST /files/<clip>/poster — make an uploaded picture an uploaded clip's poster (both this
     * device's own uploads). False when the broker refused it, or is older than posters.
     */
    suspend fun linkPoster(clipFileId: String, posterFileId: String): Boolean {
        val resp = http.post("$httpBase/files/${urlEncode(clipFileId)}/poster") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(LinkPosterBody(posterFileId)))
        }
        return resp.status.isSuccess()
    }

    /**
     * GET /files/<id> for bytes [from]..[to], streamed to [sink] as they arrive — the media cache's
     * download, so a 500 MB clip never sits in memory and no single request outlives its timeout.
     * Returns the file's total size, or null on any failure. The broker answers an end past the size
     * with 416 and the real size instead of clamping it; that is retried once, clamped. A 200 (range
     * ignored) is only usable from byte 0 — anywhere else it would restart the file mid-way.
     */
    suspend fun fileRange(fileId: String, from: Long, to: Long, sink: suspend (ByteArray, Int) -> Unit): RangeResult? {
        var end = to
        repeat(2) {
            var retryEnd: Long? = null
            val result = http.prepareGet(fileUrl(fileId)) {
                authHeader()
                header(HttpHeaders.Range, "bytes=$from-$end")
            }.execute { resp ->
                when (resp.status.value) {
                    206 -> {
                        val range = parseContentRange(resp.headers[HttpHeaders.ContentRange])
                        if (range == null || range.first != from) {
                            null
                        } else {
                            pump(resp.bodyAsChannel(), sink)
                            RangeResult(range.total)
                        }
                    }
                    200 -> if (from != 0L) null else RangeResult(pump(resp.bodyAsChannel(), sink))
                    416 -> {
                        val total = parseUnsatisfiedRangeTotal(resp.headers[HttpHeaders.ContentRange])
                        when {
                            total == null -> null
                            from >= total -> RangeResult(total)
                            else -> {
                                retryEnd = total - 1
                                null
                            }
                        }
                    }
                    else -> null
                }
            }
            if (result != null) return result
            end = retryEnd ?: return null
        }
        return null
    }

    private suspend fun pump(channel: ByteReadChannel, sink: suspend (ByteArray, Int) -> Unit): Long {
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = channel.readAvailable(buf, 0, buf.size)
            if (n < 0) break
            if (n > 0) {
                sink(buf, n)
                total += n
            }
        }
        return total
    }

    // ── Voice dictation (transcribe + cleanup glossary) ──────────────────────────

    /** POST {/sessions/<id>,}/transcribe — JSON { draft } → cleaned text. (on-device-STT path)
     *  `sessionId` is OPTIONAL: null/blank (e.g. the pre-spawn launcher) posts to the id-less
     *  `/transcribe`; the session only enriches cleanup context server-side, it isn't required. */
    suspend fun transcribeDraft(sessionId: String?, draft: String): TranscribeResponse =
        postReturningJson(transcribePath(sessionId), DraftBody(draft))

    /** POST {/sessions/<id>,}/transcribe — multipart field "audio" → cleaned text. (whisper path)
     *  [partial] = a live mid-recording pass (`?partial=1`): raw STT, no cleanup, `skipped` when
     *  the broker's engine is too slow for one. [fromMs] > 0 makes it incremental: only the audio
     *  after the cut is sent, and the broker answers with [previousText] (the dictation so far)
     *  merged with it — the complete text, `full`.
     *  Mirrors `upload()`'s multipart shape; field name is "audio" (NOT "file"), and there is
     *  no `kind`/`session` part — the route derives the session from the URL (or none).
     *  `sessionId` is OPTIONAL (see [transcribeDraft]). */
    suspend fun transcribeAudio(
        sessionId: String?, bytes: ByteArray, filename: String, mime: String = "audio/mp4",
        partial: Boolean = false,
        fromMs: Long = 0,
        previousText: String = "",
        dictationId: String? = null,
        final: Boolean = false,
    ): TranscribeResponse {
        val path = transcribePath(sessionId).let { if (partial) "$it?partial=1" else it }
        val resp = http.post(path) {
            authHeader()
            setBody(MultiPartFormDataContent(formData {
                append("audio", bytes, Headers.build {
                    append(HttpHeaders.ContentType, mime)
                    append(HttpHeaders.ContentDisposition, "filename=\"$filename\"")
                })
                // An incremental live pass: the audio from the cut on, merged into previousText.
                if (fromMs > 0) {
                    append("fromMs", fromMs.toString())
                    append("previousText", previousText)
                }
                // The recording this pass belongs to: the broker reuses one STT connection for all
                // of its passes, and closes it after the [final] one.
                if (dictationId != null) append("dictationId", dictationId)
                if (final) append("final", "1")
            }))
        }
        return decode(resp)
    }

    /** POST /transcribe/warm — at mic start: the broker opens the STT connection that recording
     *  [dictationId]'s passes will reuse. Answers at once (202); an older broker answers 404. */
    suspend fun transcribeWarm(dictationId: String) =
        postJson("$httpBase/transcribe/warm", TranscribeWarmBody(dictationId))

    /** POST /transcribe/edit — were [newWords] a spoken edit of [text]? The edited text, or null. */
    suspend fun transcribeEdit(text: String, newWords: String): DictationEditResponse =
        postReturningJson("$httpBase/transcribe/edit", DictationEditBody(text, newWords))

    /** Cleanup endpoint URL — id-less `/transcribe` when [sessionId] is null/blank, else
     *  `/sessions/<id>/transcribe`. The session id is never required (it only adds context). */
    private fun transcribePath(sessionId: String?): String =
        if (sessionId.isNullOrBlank()) "$httpBase/transcribe"
        else "$httpBase/sessions/$sessionId/transcribe"

    /** GET /config/voice-glossary → the glossary terms (default-seeded server-side). */
    suspend fun fetchGlossary(): List<String> =
        getJson<GlossaryResponse>("$httpBase/config/voice-glossary").glossary

    /** PUT /config/voice-glossary { glossary } → the persisted list. */
    suspend fun updateGlossary(terms: List<String>): List<String> =
        decode<GlossaryResponse>(http.put("$httpBase/config/voice-glossary") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(GlossaryBody(terms)))
        }).glossary

    /** GET /sessions/<id>/messages — the message log for a (possibly archived) session. */
    suspend fun archivedLogs(sessionId: String, trace: String? = null): List<LogEntry> =
        getJson("$httpBase/sessions/$sessionId/messages", trace)

    /** GET /search/messages?q= — live sessions' messages containing [q], newest first. */
    suspend fun searchMessages(q: String, limit: Int = 50): List<MessageSearchHit> =
        getJson<MessageSearchResponse>("$httpBase/search/messages?q=${percentEncode(q)}&limit=$limit").hits

    /** GET /sessions/<id>/chat-extras — an open chat's activity + slash commands, which a
     *  `trimExtras` snapshot leaves out for chats that were not on screen. */
    suspend fun chatExtras(sessionId: String, trace: String? = null): ChatExtras =
        getJson("$httpBase/sessions/$sessionId/chat-extras", trace)

    /** GET /projects → known project working directories (absolute paths). */
    suspend fun listProjects(): List<String> =
        getJson<ProjectsResponse>("$httpBase/projects").projects.map { it.path }

    /** POST /paths/validate {path} → {ok, path?, error?}. Resolves ~ and checks existence. */
    suspend fun validatePath(path: String): PathValidation =
        decode(http.post("$httpBase/paths/validate") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(PathBody(path)))
        })

    /** GET /repos/info?path=&fetch=1 — git repo status + branch lists for the worktree picker. */
    suspend fun getRepoInfo(path: String, fetch: Boolean = false): RepoInfo =
        getJson("$httpBase/repos/info?path=${urlEncode(path)}" + if (fetch) "&fetch=1" else "")

    // ── Git hosting / forges ───────────────────────────────────────────────────

    /** GET /forge/connections → configured GitHub/GitLab connections (+ CLI availability). */
    suspend fun listForges(): ForgeConnectionsResponse =
        getJson("$httpBase/forge/connections")

    /** POST /forge/search {query} → matching remote repos across all connections. */
    suspend fun searchForge(query: String): ForgeSearchResponse =
        postReturningJson("$httpBase/forge/search", ForgeSearchBody(query))

    /** POST /forge/clone {connectionId, owner, name} → { localPath } of the new local checkout. */
    suspend fun cloneForge(connectionId: String, owner: String, name: String): ResolvedRepo =
        postReturningJson("$httpBase/forge/clone", ForgeCloneBody(connectionId, owner, name))

    /** POST /forge/create {connectionId, name, private} → creates the remote repo and clones it.
     *  Param is `isPrivate` (not `private`) so the Swift call site isn't a keyword collision;
     *  the JSON field stays `private` via [ForgeCreateBody]. */
    suspend fun createForge(connectionId: String, name: String, isPrivate: Boolean = true): CreatedRepo =
        postReturningJson("$httpBase/forge/create", ForgeCreateBody(connectionId, name, null, isPrivate))

    /** POST /forge/create-local {name} → { localPath } of a freshly `git init`'d local repo. */
    suspend fun createLocalRepo(name: String): ResolvedRepo =
        postReturningJson("$httpBase/forge/create-local", ForgeCreateLocalBody(name))

    /** POST /forge/connections {kind, token, host?, source:"pat", transport} → the new connection.
     *  `host` is set for self-hosted GitLab/GitHub Enterprise; null = the public host. */
    suspend fun addForge(
        kind: String, token: String, host: String? = null, transport: String = "https",
    ): ForgeConnection =
        postReturningJson("$httpBase/forge/connections", AddForgeBody(kind, token, host, "pat", transport))

    /** POST /forge/connections/import {kind, transport} → connection imported from the CLI's auth. */
    suspend fun importForge(kind: String, transport: String = "https"): ForgeConnection =
        postReturningJson("$httpBase/forge/connections/import", ImportForgeBody(kind, transport))

    /** DELETE /forge/connections/<id> — disconnect a forge account. */
    suspend fun removeForge(id: String) {
        http.delete("$httpBase/forge/connections/${urlEncode(id)}") {
            authHeader()
        }
    }

    // ── Editor filesystem ──────────────────────────────────────────────────────

    /** GET /sessions/<id>/fs?path=<rel> → directory listing relative to the workdir. */
    suspend fun fsList(sessionId: String, path: String): List<FsEntry> =
        getJson("$httpBase/sessions/$sessionId/fs?path=${urlEncode(path)}")

    /** GET /sessions/<id>/fs/read?path=<rel> → file text. Throws FsException on non-2xx (413 too large / 415 binary). */
    suspend fun fsRead(sessionId: String, path: String): String {
        val resp = http.get("$httpBase/sessions/$sessionId/fs/read?path=${urlEncode(path)}") {
            authHeader()
        }
        if (!resp.status.isSuccess()) {
            val body = resp.bodyAsText()
            throw FsException(resp.status.value, body.ifBlank { "read failed (${resp.status.value})" })
        }
        return resp.bodyAsText()
    }

    /** PUT /sessions/<id>/fs/write?path=<rel> (text/plain body) → true on success. */
    suspend fun fsWrite(sessionId: String, path: String, content: String): Boolean {
        val resp = http.put("$httpBase/sessions/$sessionId/fs/write?path=${urlEncode(path)}") {
            authHeader()
            contentType(ContentType.Text.Plain)
            setBody(content)
        }
        return resp.status.isSuccess()
    }

    /** GET /sessions/<id>/fs/search?q=<query> → filename matches relative to the workdir. */
    suspend fun fsSearch(sessionId: String, q: String): List<FsSearchResult> =
        getJson("$httpBase/sessions/$sessionId/fs/search?q=${urlEncode(q)}")

    // ── Host file system (absolute paths; spec 2026-09-27) ─────────────────────

    /** GET /fs/list?path=<abs> → a folder snapshot. */
    suspend fun hostFsList(path: String): dev.supermux.fs.DirSnapshot =
        hostFsGet("$httpBase/fs/list?path=${urlEncode(path)}")

    /**
     * GET + decode for the host fs routes. Not [getJson]: that maps a non-2xx to a
     * CancellationException (SKIE contract), which FileSystemService.call rethrows — so a 404/403
     * would cancel the caller instead of reaching it as a failure.
     */
    private suspend inline fun <reified T> hostFsGet(url: String): T {
        val resp = http.get(url) { authHeader() }
        if (!resp.status.isSuccess()) throw FsException(resp.status.value, resp.bodyAsText())
        return json.decodeFromString(resp.bodyAsText())
    }

    /** GET /fs/stat?path=<abs> → metadata for one entry. Throws FsException on non-2xx (404 = no such entry). */
    suspend fun hostFsStat(path: String): dev.supermux.fs.FsStat =
        hostFsGet("$httpBase/fs/stat?path=${urlEncode(path)}")

    /** GET /fs/read?path=<abs> → file text. Throws FsException on non-2xx (413 too large / 415 binary / 404 / 403). */
    suspend fun hostFsRead(path: String): String {
        val resp = http.get("$httpBase/fs/read?path=${urlEncode(path)}") {
            authHeader()
        }
        if (!resp.status.isSuccess()) {
            throw FsException(resp.status.value, hostFsErrorMessage(resp.bodyAsText()) ?: "read failed (${resp.status.value})")
        }
        return resp.bodyAsText()
    }

    /** GET /fs/raw?path=<abs> → the file's bytes (image/binary previews). Throws FsException on non-2xx (413 over 64 MB / 404 / 403). */
    suspend fun hostFsRaw(path: String): ByteArray {
        val resp = http.get(hostFsRawUrl(path)) {
            authHeader()
        }
        if (!resp.status.isSuccess()) {
            throw FsException(resp.status.value, hostFsErrorMessage(resp.bodyAsText()) ?: "read failed (${resp.status.value})")
        }
        return resp.bodyAsBytes()
    }

    /**
     * [hostFsRaw] streamed to [sink] as it arrives, for a download to a file (#95): the file is never held in memory
     * whole. Answers how many bytes came. Throws FsException on non-2xx, as [hostFsRaw] does.
     */
    suspend fun hostFsRawTo(path: String, sink: suspend (ByteArray, Int) -> Unit): Long =
        http.prepareGet(hostFsRawUrl(path)) { authHeader() }.execute { resp ->
            if (!resp.status.isSuccess()) {
                throw FsException(resp.status.value, hostFsErrorMessage(resp.bodyAsText()) ?: "read failed (${resp.status.value})")
            }
            pump(resp.bodyAsChannel(), sink)
        }

    /** Where [hostFsRaw] reads [path]: also what the web's browser download fetches (#95). */
    internal fun hostFsRawUrl(path: String): String = "$httpBase/fs/raw?path=${urlEncode(path)}"

    /** A host fs route's `{ error, message }` body as its message (what the editor shows); null when blank. */
    private fun hostFsErrorMessage(body: String): String? {
        if (body.isBlank()) return null
        return runCatching { json.parseToJsonElement(body).jsonObject["message"]?.jsonPrimitive?.contentOrNull }.getOrNull() ?: body
    }

    /** PUT /fs/write?path=<abs> (text/plain body) → { size, mtime }. Throws FsException on non-2xx. */
    suspend fun hostFsWrite(path: String, content: String): dev.supermux.fs.FsWriteResult {
        val resp = http.put("$httpBase/fs/write?path=${urlEncode(path)}") {
            authHeader()
            contentType(ContentType.Text.Plain)
            setBody(content)
        }
        if (!resp.status.isSuccess()) {
            throw FsException(resp.status.value, resp.bodyAsText())
        }
        return json.decodeFromString(resp.bodyAsText())
    }

    /** GET /fs/search?scope=<abs>&q=<query>&limit=<n> → fuzzy filename matches under scope. */
    suspend fun hostFsSearch(scope: String, q: String, limit: Int = 50): List<dev.supermux.fs.SearchHit> =
        hostFsGet("$httpBase/fs/search?scope=${urlEncode(scope)}&q=${urlEncode(q)}&limit=$limit")

    /** POST /fs/ops {op,path,to?} → 204. Throws FsException on non-2xx (400/403/404/409). */
    suspend fun hostFsOp(op: dev.supermux.fs.FsOpRequest) {
        val resp = http.post("$httpBase/fs/ops") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(op))
        }
        if (!resp.status.isSuccess()) {
            throw FsException(resp.status.value, resp.bodyAsText())
        }
    }

    /** GET /sessions/<id>/fs/diff?base=<spec> → { repos: RepoDiff[], comments: ReviewComment[] }.
     *  [base] is the diff-base spec: null/"session-start" (default) · "head" · "commit:<sha>" · "branch:<name>". */
    suspend fun fsDiff(sessionId: String, base: String? = null): FsDiffResult =
        getJson("$httpBase/sessions/$sessionId/fs/diff" + if (base != null) "?base=${urlEncode(base)}" else "")

    /** PUT /agents/<id>/avatar (the avatar JSON as the body). Non-2xx throws. */
    suspend fun putAgentAvatar(agentId: String, json: String) {
        val resp = http.put("$httpBase/agents/${urlEncode(agentId)}/avatar") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json)
        }
        if (!resp.status.isSuccess()) throw IllegalStateException("avatar not saved (${resp.status.value}): ${resp.bodyAsText().take(200)}")
    }

    /** GET /agents/<id>/avatar → the Agent's avatar JSON (FORMAT.md); null when it has none. */
    suspend fun getAgentAvatar(agentId: String): String? {
        val resp = http.get("$httpBase/agents/${urlEncode(agentId)}/avatar") { authHeader() }
        return if (resp.status.isSuccess()) resp.bodyAsText() else null
    }

    /** GET /sessions/<id>/walkthrough → { walkthrough } envelope; null when none authored. */
    suspend fun getWalkthrough(sessionId: String): Walkthrough? =
        getJson<WalkthroughResult>("$httpBase/sessions/$sessionId/walkthrough").walkthrough

    /** GET /sessions/<id>/fs/refs → { repos: RepoRefs[] } (branches + recent commits per repo). */
    suspend fun fsRefs(sessionId: String): FsRefsResult =
        getJson("$httpBase/sessions/$sessionId/fs/refs")

    // ── Workspace-scoped editor filesystem (mirrors the session routes) ────────

    /** GET /workspaces/<id>/fs?path=<rel> */
    suspend fun workspaceFsList(workspaceId: String, path: String): List<FsEntry> =
        getJson("$httpBase/workspaces/$workspaceId/fs?path=${urlEncode(path)}")

    /** GET /workspaces/<id>/fs/read?path=<rel> */
    suspend fun workspaceFsRead(workspaceId: String, path: String): String {
        val resp = http.get("$httpBase/workspaces/$workspaceId/fs/read?path=${urlEncode(path)}") {
            authHeader()
        }
        if (!resp.status.isSuccess()) {
            val body = resp.bodyAsText()
            throw FsException(resp.status.value, body.ifBlank { "read failed (${resp.status.value})" })
        }
        return resp.bodyAsText()
    }

    /** PUT /workspaces/<id>/fs/write?path=<rel> (text/plain body) */
    suspend fun workspaceFsWrite(workspaceId: String, path: String, content: String): Boolean {
        val resp = http.put("$httpBase/workspaces/$workspaceId/fs/write?path=${urlEncode(path)}") {
            authHeader()
            contentType(ContentType.Text.Plain)
            setBody(content)
        }
        return resp.status.isSuccess()
    }

    /** GET /workspaces/<id>/fs/search?q=<query> */
    suspend fun workspaceFsSearch(workspaceId: String, q: String): List<FsSearchResult> =
        getJson("$httpBase/workspaces/$workspaceId/fs/search?q=${urlEncode(q)}")

    /** GET /workspaces/<id>/fs/diff?base=<spec> */
    suspend fun workspaceFsDiff(workspaceId: String, base: String? = null): FsDiffResult =
        getJson("$httpBase/workspaces/$workspaceId/fs/diff" + if (base != null) "?base=${urlEncode(base)}" else "")

    /** POST /workspaces/<id>/git/stage — throws when the broker refuses. */
    suspend fun workspaceStage(workspaceId: String, repo: String, paths: List<String>, staged: Boolean) =
        postJson("$httpBase/workspaces/$workspaceId/git/stage", StageRequest(repo, paths, staged))

    /** GET /workspaces/<id>/changes?base=<spec>; null when the broker predates it (404). */
    suspend fun workspaceChanges(workspaceId: String, base: String? = null): ChangesResult? =
        changesAt("$httpBase/workspaces/$workspaceId/changes" + baseQuery(base))

    /** GET /sessions/<id>/changes?base=<spec>; null when the broker predates it (404). */
    suspend fun sessionChanges(sessionId: String, base: String? = null): ChangesResult? =
        changesAt("$httpBase/sessions/$sessionId/changes" + baseQuery(base))

    /** GET /workspaces/<id>/changes/blob?repo=&sha=[&force=1] */
    suspend fun workspaceChangesBlob(workspaceId: String, repo: String, sha: String, force: Boolean = false): BlobText =
        blobAt("$httpBase/workspaces/$workspaceId/changes/blob", repo, sha, force)

    /** GET /sessions/<id>/changes/blob?repo=&sha=[&force=1] */
    suspend fun sessionChangesBlob(sessionId: String, repo: String, sha: String, force: Boolean = false): BlobText =
        blobAt("$httpBase/sessions/$sessionId/changes/blob", repo, sha, force)

    private fun baseQuery(base: String?): String = if (base != null) "?base=${urlEncode(base)}" else ""

    private suspend fun changesAt(url: String): ChangesResult? {
        val resp = http.get(url) { authHeader() }
        if (resp.status == HttpStatusCode.NotFound) {
            // The route is missing (an older broker's plain-text catch-all 404) unless the body is the
            // broker's own JSON error object, which means an unknown session/workspace id.
            val body = resp.bodyAsText()
            val unknownId = runCatching { json.parseToJsonElement(body).jsonObject.containsKey("error") }.getOrDefault(false)
            if (!unknownId) return null
            throw FsException(404, body)
        }
        return decode(resp)
    }

    private suspend fun blobAt(url: String, repo: String, sha: String, force: Boolean): BlobText {
        val resp = http.get("$url?repo=${urlEncode(repo)}&sha=${urlEncode(sha)}" + if (force) "&force=1" else "") { authHeader() }
        val body = resp.bodyAsText()
        return when {
            resp.status.isSuccess() -> BlobText.Text(body)
            resp.status.value == 413 -> BlobText.TooLarge(
                runCatching { json.parseToJsonElement(body).jsonObject["size"]?.jsonPrimitive?.contentOrNull?.toLong() }.getOrNull() ?: 0L,
            )
            resp.status.value == 415 -> BlobText.Binary
            else -> BlobText.Failed(
                runCatching { json.parseToJsonElement(body).jsonObject["error"]?.jsonPrimitive?.contentOrNull }.getOrNull()
                    ?: "HTTP ${resp.status.value}",
            )
        }
    }

    /** GET /workspaces/<id>/fs/refs */
    suspend fun workspaceFsRefs(workspaceId: String): FsRefsResult =
        getJson("$httpBase/workspaces/$workspaceId/fs/refs")

    /** #122 phase 4: GET /ports/<port>/owner → whose dev server listens there; null when no session's does (404). */
    suspend fun portOwner(port: Int): PortOwnerDto? {
        val res = http.get("$httpBase/ports/$port/owner") { authHeader() }
        return if (res.status.value == 200) json.decodeFromString(PortOwnerDto.serializer(), res.bodyAsText()) else null
    }

    /** #122 phase 4: POST /sessions/<id>/browser/comments → the comments as stored, with their ids. */
    suspend fun addBrowserComments(sessionId: String, body: BrowserCommentsBody): List<BrowserCommentDto> =
        postReturningJson<BrowserCommentsBody, BrowserCommentsResult>("$httpBase/sessions/$sessionId/browser/comments", body).comments

    /** POST /sessions/<id>/review/comments {repo,path,side,anchorLine,anchorContext,body,diffHunkHeader?} → the created comment. */
    suspend fun reviewAddComment(sessionId: String, body: AddCommentBody): ReviewComment =
        postReturningJson("$httpBase/sessions/$sessionId/review/comments", body)

    /** GET all existing review threads for a session. */
    suspend fun reviewComments(sessionId: String): List<ReviewComment> =
        getJson<ReviewCommentsResult>("$httpBase/sessions/$sessionId/review/comments").comments

    /** PATCH /sessions/<id>/review/comments/<commentId> {status?,body?,resolvedBy?} → true on success (response ignored). */
    suspend fun reviewUpdateComment(sessionId: String, commentId: String, patch: UpdateCommentBody): Boolean {
        val resp = http.patch("$httpBase/sessions/$sessionId/review/comments/${urlEncode(commentId)}") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(patch))
        }
        return resp.status.isSuccess()
    }

    /** POST /sessions/<id>/review/submit {} → { ok, delivered, reason? }. */
    suspend fun reviewSubmit(sessionId: String): ReviewSubmitResult =
        postReturningJson("$httpBase/sessions/$sessionId/review/submit", EmptyBody())

    // ── Displays ─────────────────────────────────────────────────────────────────

    /** GET /displays → active display streams. */
    suspend fun listDisplays(): List<DisplayStream> =
        getJson("$httpBase/displays")

    /** POST /displays {sessionName, provider?, device?, width?, height?} → the started stream. */
    suspend fun startDisplay(sessionName: String, provider: String? = null, device: String? = null, width: Int? = null, height: Int? = null): DisplayStream =
        decode(http.post("$httpBase/displays") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(StartDisplayBody(sessionName, provider, device, width, height)))
        })

    /** DELETE /displays/<id> */
    suspend fun stopDisplay(id: String) {
        http.delete("$httpBase/displays/${urlEncode(id)}") {
            authHeader()
        }
    }

    // ── Push registration ─────────────────────────────────────────────────────

    /**
     * GET /me → the broker's push relay: `pushRelayUrl`, or `relayUrl` from a broker older than
     * card #86; null when it names neither. With the hosted connectivity relay on, an older
     * broker's `relayUrl` is the tunnel, which answers /register with a 404.
     */
    suspend fun pushRelayUrl(): String? {
        val me = getJson<MeResponse>("$httpBase/me")
        return me.pushRelayUrl?.takeIf { it.isNotBlank() } ?: me.relayUrl
    }

    /**
     * One phone's native-push registration with this broker: its push relay takes [pushToken]
     * and returns a routing token, which this broker then stores with [pubkey]. How it ended also
     * goes to the broker's log (client log, category "push", never a token): from 10-27 every
     * phone failed here and only the phone's own log said so (card #86). A real cancellation is
     * rethrown; every other failure is the result.
     */
    suspend fun registerNativePush(platform: String, pushToken: String, pubkey: String): NativePushRegistration {
        val outcome = attemptNativePush(platform, pushToken, pubkey)
        reportPush(platform, outcome)
        return outcome
    }

    private suspend fun attemptNativePush(platform: String, pushToken: String, pubkey: String): NativePushRegistration {
        val relayUrl = try {
            pushRelayUrl()
        } catch (e: Throwable) {
            return NativePushRegistration.Failed("me", failureOf(e))
        }
        if (relayUrl.isNullOrBlank()) return NativePushRegistration.NoPushRelay
        val routingToken = try {
            registerPushTokenWithRelay(relayUrl, platform, pushToken)
        } catch (e: Throwable) {
            return NativePushRegistration.Failed("relay", failureOf(e), relayUrl)
        } ?: return NativePushRegistration.AwaitingBootstrap(relayUrl)
        try {
            registerPushDevice(platform, routingToken, pubkey)
        } catch (e: Throwable) {
            return NativePushRegistration.Failed("broker", failureOf(e), relayUrl)
        }
        return NativePushRegistration.Registered(routingToken, relayUrl)
    }

    /** Best effort: a broker that cannot take the report has the registration all the same. */
    private suspend fun reportPush(platform: String, outcome: NativePushRegistration) {
        val (event, details) = when (outcome) {
            is NativePushRegistration.Registered -> "push_registered" to mapOf("relay" to outcome.relayUrl)
            is NativePushRegistration.NoPushRelay -> "push_register_skipped" to mapOf("reason" to "no_push_relay")
            is NativePushRegistration.AwaitingBootstrap ->
                "push_register_pending" to mapOf("relay" to outcome.relayUrl, "reason" to "awaiting_bootstrap")
            is NativePushRegistration.Failed -> "push_register_failed" to buildMap {
                put("stage", outcome.stage)
                put("error", outcome.error)
                outcome.relayUrl?.let { put("relay", it) }
            }
        }
        val data = JsonObject((details + ("platform" to platform)).mapValues { JsonPrimitive(it.value) })
        val entry = ClientLogEntry("push", event, Clock.System.now().toEpochMilliseconds(), data)
        try {
            postJson("$httpBase/client-logs", ClientLogsBody(listOf(entry)))
        } catch (e: Throwable) {
            failureOf(e)
        }
    }

    /** A failed request as text. Every BrokerApi failure arrives as a CancellationException
     *  (see [decode]); a real cancellation is rethrown. */
    private fun failureOf(e: Throwable): String {
        if (e is CancellationException && e.message?.startsWith(UNAVAILABLE) != true) throw e
        return (e.message ?: e::class.simpleName ?: "failed").take(300)
    }

    /**
     * POST /push/device — registers this device with the broker after the app has
     * received its `routingToken` from the relay bootstrap push.
     * Body: `{platform, routingToken, pubkey}`.
     */
    suspend fun registerPushDevice(platform: String, routingToken: String, pubkey: String) =
        postJson("$httpBase/push/device", RegisterPushDeviceBody(platform, routingToken, pubkey))

    /**
     * POST <relayUrl>/register — tells the relay this device's FCM/APNs token and
     * returns the sealed `routingToken` (also best-effort bootstrap-pushed).
     *
     * Prefer the HTTP return value for [registerPushDevice]: data-only FCM bootstrap
     * is often dropped (killed app / OEM / flaky Play Services), which used to leave
     * Android with zero `device_push_tokens` rows even after a successful /register.
     *
     * Body: `{platform, pushToken}`. Response 202: `{status, routingToken}`.
     * Returns null only if the body lacks a usable routingToken (old relay).
     */
    suspend fun registerPushTokenWithRelay(relayUrl: String, platform: String, pushToken: String): String? {
        // platform-ok: a URL
        val url = relayUrl.trimEnd('/') + "/register"
        val resp = postReturningJson<RegisterPushRelayBody, RegisterPushRelayResponse>(
            url,
            RegisterPushRelayBody(platform, pushToken),
        )
        return resp.routingToken?.takeIf { it.isNotBlank() }
    }

    // ── Web Push (browser, VAPID) ─────────────────────────────────────────────
    //
    // The browser host subscribes through the standard W3C Push API and hands the
    // resulting endpoint + keys to the broker. All three calls are QUIET: a non-2xx
    // is an answer ("not configured", "not authorised"), never an exception — the
    // registrar that drives them runs inside a Compose composition and must not throw.
    //
    // On the browser the token is blank and `authHeader()` sends nothing; the
    // HttpOnly `cmux_token` cookie is what the broker's `requireAuth` reads.

    /**
     * GET /push/vapid-public-key → the base64url VAPID application server key, or null when
     * the broker has no push keys (503), the body has no `publicKey`, or the call failed.
     */
    suspend fun pushVapidPublicKey(): String? {
        val resp = try {
            http.get("$httpBase/push/vapid-public-key") { authHeader() }
        } catch (c: CancellationException) {
            throw c
        } catch (e: Throwable) {
            println("[BrokerApi] vapid key fetch failed: ${e.message?.take(160)}")
            return null
        }
        if (!resp.status.isSuccess()) return null
        val text = try {
            resp.bodyAsText()
        } catch (c: CancellationException) {
            throw c
        } catch (e: Throwable) {
            return null
        }
        return runCatching { json.decodeFromString<VapidKeyResponse>(text).publicKey }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    }

    /**
     * POST /push/subscribe `{"endpoint":…,"keys":{"p256dh":…,"auth":…}}` — idempotent upsert
     * keyed by the calling device.
     *
     * TRI-STATE on purpose, unlike [pushUnsubscribe]:
     *  - `true`  — the broker stored it.
     *  - `false` — the broker ANSWERED and refused (401/404/503). It will never push to this
     *              subscription, so the caller should drop it locally and re-subscribe later.
     *  - `null`  — the call never completed (offline, DNS, a suspended tab). The subscription is
     *              still perfectly good and the next launch reconciles it; a caller that treated
     *              this as a refusal would throw away a working subscription on a network blip.
     *
     * That third case is exactly what the browser registrar needs, and it is why this method does
     * not follow the `Boolean` shape of its neighbours.
     */
    suspend fun pushSubscribe(endpoint: String, p256dh: String, auth: String, lang: String? = null): Boolean? = try {
        http.post("$httpBase/push/subscribe") {
            authHeader()
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(WebPushSubscribeBody(endpoint, WebPushKeys(p256dh, auth), lang)))
        }.status.isSuccess()
    } catch (c: CancellationException) {
        throw c
    } catch (e: Throwable) {
        println("[BrokerApi] push subscribe did not complete: ${e.message?.take(160)}")
        null
    }

    /** DELETE /push/subscribe — drop this device's browser subscription. */
    suspend fun pushUnsubscribe(): Boolean = try {
        http.delete("$httpBase/push/subscribe") { authHeader() }.status.isSuccess()
    } catch (c: CancellationException) {
        throw c
    } catch (e: Throwable) {
        println("[BrokerApi] push unsubscribe failed: ${e.message?.take(160)}")
        false
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun decodeBase64(s: String): ByteArray = Base64.decode(s)
}

/** Body of GET /sessions/<id>/chat-extras. */
@Serializable
data class ChatExtras(
    val activity: List<dev.supermux.proto.ActivityEvent> = emptyList(),
    val commands: List<dev.supermux.proto.SlashCommand> = emptyList(),
    val commandsResolved: Boolean = false,
    /** The session's full subagent list (card #54); null from an older broker. */
    val subagents: List<dev.supermux.proto.Subagent>? = null,
)

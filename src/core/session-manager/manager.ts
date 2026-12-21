import { RuntimeRegistry, type SessionRuntime } from "./runtime"
import { readFileSync } from "fs"
import { AVATAR_EXAMPLE, AVATAR_FORMAT_DOC, avatarRev, checkAvatar, writeAvatar, writeAvatarPreview } from "../agents/avatar"
import { deliverInbound, type InboundDeliveryResult } from "./inbound-delivery"
import { RecentInboundIds } from "./recent-inbound-ids"
import { isPersistentRuntimeSession } from "./types"
import type { Registry, ProxyEntry, Session } from "./registry"
import type { AgentAdapter } from "../agents/types"
import { CoreAdapter } from "../agents/core-bridge/core-adapter"
import type { CodexSpawnHandle } from "../agents/codex/spawn"
import { agents } from "../agents/registry"
import type { ResumeCtx, ResumeRow } from "../agents/session-types"
import { PendingReapply, shouldDeferReapply, changedSince, type PreChangeConfig } from "./pending-reapply"
import { clampSessionReasoningLevel } from "../models/session-agent-settings"
import { supportedReasoningLevels } from "../models/reasoning-levels"
import { supportsFastMode } from "../models/fast-mode"
import type { ModelInfo } from "../models/discovery"
import { listModels, type AgentReadiness, type ModelGate } from "../models/list-models"
import { claudeSessionHome } from "../agents/claude/core-host"
import { ensureUnique, resolveSelfRename } from "./naming"
import { randomBytes } from "crypto"
import { resumedSessionPid } from "./resume-pid"
import type { SessionBackend } from "../runtime/session-backend"
import { AgentKind, isAgentKind } from "../../shared/agents"
import { isPermissionMode, isUnattendedMode, resolvePermissionMode, unattendedModesFor } from "../agents/permission-modes"

import { isDraftSession } from "./supervisor"
import { transformOutbound, parseAddress } from "../routing"
import { resolveDownloadAttachment, type DownloadableApi } from "./download"
import { propagateSessionRename } from "../workspace/name"
import { checkSessionRename, createAgentFromTool, type CreateAgentDeps } from "./create-agent"

import { buildProxyPublicUrl } from "../../channels/web/proxy"
import { listDevices } from "../display/scrcpy/adb"
import { host } from "@supermux/platform"
import { join } from "path"
import { INBOX_DIR, SOCKETS_DIR, STATE_DIR } from "../../shared/paths"
import { cliAdoption, processHasCli, sessionKnowsCli, withCliNote } from "../cli/adoption"
import { agentPidOf } from "../../../packages/supermux-core/src/keeper/index.js"
import { SUPERMUX_BIN_DIR } from "../agents/session-cli-env"
import type { RegisterReply, OpResult } from "./socket-server"
import type { RegisterFrame, OutboundFrame, OrchestrationFrame, ToolOperation } from "../../shared/socket-frames"
import { shimTools } from "../../shim/tools"
import type { Channel, OutboundAction } from "../../channels/channel"
import type { FileStore } from "../files/store"
import type { Db } from "../storage/db"
import type { MessageStore } from "./messages"
import type { SearchStore } from "../search/store"
import type { CommandRegistry } from "../slash-commands"
import type { AgentStateStore, AgentPhase } from "./agent-state-store"
import type { BackgroundTaskStore } from "./background-task-store"
import type { TerminalManager } from "../terminal/manager"
import type { DisplayManager } from "../display/manager"
import type { ProxyStatus } from "../proxy/liveness"
import type { SpawnResult } from "./spawn-helper"
import type { WorkspaceDto } from "../workspace/dto"
import type { ProviderName } from "../display/types"
import { makeLogger } from "../../shared/log"
import { computeWorkdirDiff } from "../editor/workdir-diff"
import type { BrowserCommentStore } from "../browser-comments/store"
import type { ReviewStore } from "../review/store"
import type { WalkthroughStore } from "../walkthrough/store"
import { authorSteps, toWalkthroughDto, type ToolStepInput } from "../walkthrough/author"
import { letterAt } from "../council/letters"
import { BROWSER_OP_SET } from "../../shared/browser-ops"
import { agentChoices, effortError, type AgentChoices } from "../models/agent-choices"

const log = makeLogger("session-manager")

/** How long a settled orchestration call's result is shared with identical calls. */
export const ORCH_DEDUP_MS = 10_000
/**
 * #156: the operator socket. `supermux` run outside any session (a timer, a script, a terminal) acts as the machine's
 * OWNER, never as a session: these ops, nothing that needs a session of its own (spawn, delegate, ports, cards…).
 */
export const OPERATOR_SESSION = "operator"
// #79: `supermux room …` from outside a session is the owner (the composer): room_* ops run as the owner there.
export const OPERATOR_OPS = new Set(["list_sessions", "find_sessions", "read_session", "memory_search", "list_proxies", "cli_adoption", "message_session", "room_ls", "room_read", "room_send"])
/** Who acted through the operator socket: the OS user who owns this broker (team-ready: the id names the user). */
export type OperatorActor = { id: string; name: string; pid?: number; uid?: number | null }

/** Orchestration ops that only read: never served from a settled call (see orchestration()). */
export const READ_OPS = new Set(["list_sessions", "find_sessions", "read_session", "memory_search", "list_models", "list_devices", "list_proxies", "browser_comments"])
/** Why the session tools refuse a draft (a launcher chat nothing has been sent in): its id is temporary too. */
const DRAFT_HAS_NO_AGENT = "a draft has no agent until its first message is sent"

/**
 * Narrow ports into the rest of the broker. Injected ONCE at construction —
 * never per-call deps bags. Members that main.ts `let`-assigns after
 * construction (webChannel, agentRpc, the socket server) are lazy thunks or
 * late-binding closures: capturing the value at construction time would
 * capture undefined.
 */
export type SessionManagerPorts = {
  /** `let webChannel` in main.ts is assigned after construction — deref lazily, never capture. */
  getWebChannel: () => { broadcastToAll(frame: object): void } | undefined
  /** `let agentRpc` in main.ts is assigned after construction — deref lazily, never capture. */
  getAgentRpc: () => { settle(requestId: string, data: unknown): void; fail(requestId: string, error: string): void }
  /** `let inboxDelivery` in main.ts is assigned after construction — deref lazily, never capture. */
  getInbox?: () => {
    send(from: { name: string; id: string }, to: string[], text: string, busy: "queue" | "interrupt" | "stop"): { ids: Record<string, string> }
  } | undefined
  /** Collaborators of the deliver() funnel. */
  inbound: {
    /** Fired after a successful hand-off (incl. an idempotent re-send) so the
     *  broker can re-broadcast the session's CURRENT agent_state — clears the
     *  client's "Sending…" bubble even if the turn-start hook is dropped. */
    onDelivered?: (sessionId: string) => void
    /** Fired on every inbound turn with the chat it arrived on (undefined for
     *  system-generated turns). The broker records it as the session's reply
     *  destination — the agent never names one. */
    onTarget?: (sessionId: string, chat_id?: string) => void
    /** Fired when a turn's input is handed to the adapter (not for a deduped retry or a missing adapter). */
    onAccepted?: (sessionId: string, meta: any, how: { steered: boolean }) => void
  }
  /** Claude's persistent-terminal runtime (tmux window addressing). */
  backend: {
    /** Heals a missing tmux_window_id via a name→id resolve; lives in main.ts because the resume paths use it too. */
    runtimeTargetIdOf(s: { id: string; name: string; tmux_window_id?: string }): Promise<string | null>
    kill(targetId: string): Promise<void>
    /** The broker session id the window's agent was started for (its pane's MUX_SESSION_ID), or
     *  null when there is no such window or it can't be read. When present, a stored window id is
     *  only killed if it is this session's: tmux reuses ids after its server restarts, so a stale id
     *  can address another session's window. Window NAMES don't work for this: a renamed session's
     *  window keeps its old name. */
    windowOwner?(targetId: string): Promise<string | null>
  }
  /** Per-session teardown collaborators (the kill/unregister ladder). */
  cleanup: {
    terminals: Pick<TerminalManager, "killAllForSession">
    stopClaudeTailer(sessionUuid: string): void
    releaseDraftAttachments(payload: { attachments?: Array<{ file_id?: string }> } | null | undefined): void
    /** Card #75: drop the session's wake in flight and the deliveries queued behind it (SessionChain.cancel). */
    cancelWake?(sessionId: string): void

    /** gitStatusService.sync over the current visible-session set. */
    syncGitStatus(): void
    /** Forget the chat the session last answered (replyTargets). */
    forgetReplyTarget(sessionId: string): void
    /** main.ts archiveWorkspaceIfEmpty: retire a workspace once nothing live is left in it. */
    retireWorkspaceIfEmpty(workspaceId: string): void
  }
  /** Delegated children (spec §3): main.ts's DelegatedChildren hears a child's archive. */
  children: {
    archived(session: Session, how: { cascade?: boolean; endedBy?: "parent" | "client" }): void
  }
  /** Council membership (spec §5): a member gets council_report, and list_sessions shows its council. */
  councils: {
    isMember(sessionId: string): boolean
    membership(sessionId: string): { councilId: string; letter: string } | undefined
  }
  /** Display streams: teardown on kill AND the start/stop/get orchestration ops. */
  displays: Pick<DisplayManager, "killAllForSession" | "start" | "get" | "stop">
  agentState: Pick<AgentStateStore, "applyEvent" | "clear" | "get">
  bgTasks: Pick<BackgroundTaskStore, "clear">
  commands: Pick<CommandRegistry, "remove" | "refresh">
  /** Model cache, agent detection and model gates (applyConfig, list_models); they live in main.ts. */
  config: {
    lookupModels(agent: AgentKind): ModelInfo[]
    /** Install and sign-in state of every agent kind (the data behind GET /agents/status). */
    agentStatuses(): AgentReadiness[]
    /** Per-model gates where the agent reports them (Codex usage); [] for the others. */
    modelGates(agent: AgentKind): ModelGate[]
    /** Ask [agent] itself for its models again, whatever is held as fresh (list_models refresh, #201). */
    refreshModels?(agent: AgentKind): Promise<void>
  }
  /** Register/attach-path collaborators. */
  register: {
    interruptClaudePane(sessionId: string): Promise<void>
    notifyAgentError(sessionId: string, sessionName: string, errorType: string, errorMessage: string): Promise<void>
    ensureClaudeTailer(sessionUuid: string, name: string, workdir: string, seekToEnd?: boolean): void
  }
  /** Outbound delivery (shim reply/react/edit ops). */
  outbound: {
    /** Send text (and any files) to the user. It takes no destination — the
     *  broker resolves that from the chat the session last heard from. It
     *  reports what happened; it does not throw for a delivery failure. */
    onAssistantMessage(
      sessionId: string,
      ev: { text: string; reply_to?: string; files?: string[]; format?: "text" | "markdownv2"; keyboard?: string[] },
    ): Promise<{ ok: true; delivered: number } | { ok: false; error: string }>
    getChannel(name: string): Channel | undefined
    /** show_html (#104): check the page and post its card for session `sessionId`. Unset: the tool says it is unavailable. */
    showHtml?(sessionId: string, args: Record<string, unknown>): Promise<{ ok: true; value?: unknown } | { ok: false; error: string }>
    /** Boot-time constant: telegram token/getFile when telegram is configured. */
    telegramApi: DownloadableApi | undefined
  }
  /** Orchestration-op collaborators that stay in main.ts. */
  orchestration: {
    /** spawn_session: the app's create path (workspace and frames included). */
    spawnSession(args: { workdir: string; requestedName?: string; agent?: AgentKind; model?: string; reasoningLevel?: string }): Promise<SpawnResult>
    refreshTelegramMenu(): Promise<void>
    wsDto(id: string): WorkspaceDto | undefined
    exposedProxyLinksBaseUrl(): string | undefined
    proxyWsPayload(entry: ProxyEntry, status?: ProxyStatus): object
    proxyLiveness: { getStatus(domain: string): ProxyStatus; refresh(): Promise<void> }
    /** Broker-authored chat card (walkthrough ready, etc.). */
    postBrokerInbound(sessionId: string, text: string): void
    /** The one Agent create path's deps (create_agent tool). */
    createAgentDeps(): CreateAgentDeps
    /** set_avatar saved a new avatar for this Agent: tell the clients. */
    agentAvatarChanged?(agentId: string): void
    /** #79: `supermux room …` ops (room_*). sessionId null = the owner (operator socket). The handler decides who may
     *  do what (only Agents have rooms); undefined = Channels isn't running on this broker. */
    roomOp?(sessionId: string | null, name: string, args: Record<string, unknown> | undefined): Promise<OpResult>
    /** #191: `supermux browser …` ops (BROWSER_OPS), open to every session; undefined = no app connection. */
    browserOp?(sessionId: string, name: string, args: Record<string, unknown> | undefined): Promise<OpResult>
    /** #117: `supermux applet …` ops (applet_*), open to every session; undefined = no applets on this broker. */
    appletOp?(sessionId: string, name: string, args: Record<string, unknown> | undefined): Promise<{ ok: true; value: unknown } | { ok: false; error: string }>
    /** delegate (spec §3): start a child session for parentId and hand it the task. */
    delegate(args: { parentId: string; task: string; agent: AgentKind; model?: string; effort?: string; access: string; checkout: "shared" | "worktree"; title?: string; callId?: string }): Promise<{ session: string; agent: AgentKind; model: string | null; access: string }>
    /** council (spec §5): start the members and send them the question. */
    council(args: { callerId: string; question: string; members: Array<{ agent: AgentKind; model?: string; effort?: string; access: string }>; checkout: "shared" | "worktree"; callId?: string }): Promise<{ council: string; name: string; note?: string; members: Array<{ letter: string; session: string; agent: AgentKind; model: string | null }> }>
    councilRound(args: { callerId: string; council: string; focus: string }): Promise<{ round: number }>
    /** council_add / council_remove / council_end (design 2026-10-31 §2): the caller runs its council. */
    councilAdd(args: { callerId: string; council: string; members: Array<{ agent: AgentKind; model?: string; effort?: string; access: string }>; checkout: "shared" | "worktree" }): Promise<{ added: Array<{ letter: string; session: string; agent: AgentKind; model: string | null }> }>
    councilRemove(args: { callerId: string; council: string; letters: string[] }): Promise<{ removed: string[] }>
    councilEnd(args: { callerId: string; council: string; verdict: string }): Promise<{ ended: true }>
    councilReport(args: { memberId: string; text: string }): Promise<{ id: string }>
  }
  stores: {
    fileStore: FileStore
    messageLog: Pick<MessageStore, "get" | "update" | "addReaction" | "findByChannelMessageId">
    searchStore: Pick<SearchStore, "searchKnowledge" | "searchSessions">
    db: Db
    reviewStore: Pick<ReviewStore, "add" | "get" | "update">
    /** #122 phase 4: the Browser tab's comments, answered through the mux tools. */
    browserCommentStore: Pick<BrowserCommentStore, "get" | "listOpen" | "setStatus" | "markdown">
    walkthroughStore: Pick<WalkthroughStore, "replaceCurrent" | "getCurrent">
  }
  /** Resume-flow collaborators that stay in main.ts (the rest are module imports). */
  resume: {
    /** Socket bind — the server is constructed after the component (late-bound). */
    bind(sessionId: string): Promise<void>
    /** Recreate a merged-away worktree at the SAME path before any respawn. */
    ensureSessionWorktree(session: { id: string; name: string; workdir: string; repo_root?: string | null; session_branch?: string | null; base_branch?: string | null; source_kind?: string | null }): Promise<void>
    /** Resolved CLI effort for a session (model cache lives in main.ts). */
    sessionEffort(s: { agent?: string; model?: string; reasoningLevel?: string }): string | undefined
    /** Resolved fast mode for a session (model cache lives in main.ts). */
    sessionFast(s: { agent?: string; model?: string; fastMode?: boolean }): boolean
    resolveAttachment(file_id: string): Promise<string>
    /** Adapter event fan-out (activity/state/commands sinks live in main.ts). */
    wireAdapterEvents(adapter: AgentAdapter, sessionId: string): void
    sessionBackend: SessionBackend
    tmuxSession: string
    /** Boot: the session's agent still runs under its keeper (the broker died without stopping it, e.g. an
     *  OOM kill; a reboot or a graceful restart stops every agent). */
    agentRunning(session: Session): Promise<boolean>
    /** Boot: its CLI keeps scheduled tasks on disk that run only while the session is open (Grok). */
    hasScheduledTasks(session: Session): boolean
  }
}

function isBusyApply(r: { ok: true } | { ok: false; busy?: true; error?: string }): r is { ok: false; busy: true } {
  return r.ok === false && r.busy === true
}

/**
 * The component that owns per-session runtime state (Move 2 of the
 * session-consolidation spec). It grows stage by stage: it owns the ONE
 * runtime store, the kill/unregister flow, and the socket handlers;
 * spawn/resume arrive with the resume unification (PR 3).
 *
 * Rules: no agent-kind checks leak OUT of this layer into services, and no
 * shared broker state lives anywhere else. Collaborators are injected once at
 * construction — never per-call deps bags.
 */
export class SessionManager {
  readonly registry: Registry
  readonly runtimes = new RuntimeRegistry()
  /** Sessions owing a deferred model/effort apply (marked mid-turn, drained on idle). */
  private readonly pendingReapply = new PendingReapply()
  /** One-shot follow-up drain after a typed-busy apply while broker phase is idle. */
  private readonly reapplyBusyFollowup = new Set<string>()
  /** Serialize native reapply/configure per session so M2 waits for M1 to settle. */
  private readonly reapplyTail = new Map<string, Promise<void>>()
  /** Dedupe window for inbound message_ids — owned here so deliver() is idempotent. */
  readonly recentInbound = new RecentInboundIds()
  private readonly ports: SessionManagerPorts
  /** Orchestration single-flight (see orchestration()). */
  private readonly orchInflight = new Map<string, Promise<OpResult>>()
  /** resumeAtBoot's cap per session (env MUX_BOOT_RESUME_TIMEOUT_MS; tests set it directly). */
  bootResumeTimeoutMs = bootResumeTimeoutMs(process.env.MUX_BOOT_RESUME_TIMEOUT_MS)
  /** resumeAtBoot's resumes until they settle (a timed-out one keeps running without an adapter). */
  private readonly bootResumes = new Map<string, Promise<void>>()
  /** The error of each session's last failed resumeSuspended (see resumeFailure). */
  private readonly resumeFailures = new Map<string, unknown>()

  constructor(registry: Registry, ports: SessionManagerPorts) {
    this.registry = registry
    this.ports = ports
  }

  /** True while resumeAtBoot's resume of this session has not settled: it owns the session, so
   *  nothing else may start a second runtime for it (the supervisor skips it). */
  bootResumeInFlight(sessionId: string): boolean {
    return this.bootResumes.has(sessionId)
  }

  /** That resume, while it has not settled (card #75: a wake waits for it instead of starting a second runtime). */
  bootResume(sessionId: string): Promise<void> | undefined {
    return this.bootResumes.get(sessionId)
  }

  adapterFor(sessionId: string): AgentAdapter | undefined {
    return this.runtimes.get(sessionId)?.adapter
  }

  /** list_sessions' state (spec §4): suspended, crashed, working or idle. */
  private sessionState(s: Session): "working" | "idle" | "suspended" | "crashed" {
    if (s.status === "suspended") return "suspended"
    const phase = this.ports.agentState.get(s.id).phase
    const adapter = this.adapterFor(s.id)
    if (phase === "dead" || (adapter instanceof CoreAdapter && !adapter.isAlive())) return "crashed"
    return phase === "thinking" || phase === "running" ? "working" : "idle"
  }

  /** Whether session `s`'s running agent process has the CLI in its env (undefined: unknown). See processHasCli. */
  private agentHasCli(s: Session): boolean | undefined {
    const pid = isPersistentRuntimeSession(s) ? (s.pid || undefined) : agentPidOf(join(STATE_DIR, "core", s.agent), s.id)
    return pid ? processHasCli(pid, SUPERMUX_BIN_DIR) : undefined
  }

  /**
   * THE one inbound door: adapter.send() for every agent (all run through supermux-core). Every
   * broker-side sender (channels, curator, agent-rpc, reviews) must call this.
   */
  deliver(sessionId: string, text: string, meta: any): Promise<InboundDeliveryResult> {
    // #156: a session whose agent process started before the CLI gets one note about it, on a turn it gets anyway.
    const s = this.registry.get(sessionId)
    if (s) text = withCliNote(sessionId, !!s.internal, text, { binDir: SUPERMUX_BIN_DIR, socketsDir: SOCKETS_DIR, platform: host.os(), hasCli: () => this.agentHasCli(s) })
    // Record where this session is talking, for the reply that comes back. This
    // is the one place every inbound turn passes through — including the ones
    // that never reach the message log (curator wakes, agent-rpc calls).
    this.ports.inbound.onTarget?.(sessionId, meta?.chat_id)
    return deliverInbound({
      getAdapter: (id) => this.runtimes.get(id)?.adapter,
      seen: this.recentInbound,
      onDelivered: (id) => this.ports.inbound.onDelivered?.(id),
      onAccepted: (id, m, how) => this.ports.inbound.onAccepted?.(id, m, how),
    }, sessionId, text, meta)
  }

  /**
   * Kind-aware "can a turn land right now": a persistent-runtime (claude)
   * session is deliverable once a shim reports CONNECTED; adapter-driven kinds
   * once their adapter is registered. Readiness waits must use this — polling
   * `connected` alone is claude-shaped and never comes true for e.g. a codex
   * session that has no channel shim.
   */
  isDeliverable(sessionId: string): boolean {
    const s = this.registry.get(sessionId)
    if (!s) return false
    return isPersistentRuntimeSession(s) ? !!s.connected : !!this.adapterFor(sessionId)
  }

  /** Poll isDeliverable until it turns true or timeoutMs elapses. */
  async waitDeliverable(sessionId: string, timeoutMs: number, pollMs = 100): Promise<boolean> {
    const deadline = Date.now() + timeoutMs
    while (Date.now() < deadline) {
      if (this.isDeliverable(sessionId)) return true
      await new Promise<void>(r => setTimeout(r, pollMs))
    }
    log.warn("wait_deliverable_timeout", { sessionId, timeoutMs })
    return false
  }

  registerRuntime(sessionId: string, runtime: SessionRuntime): void {
    this.runtimes.set(sessionId, runtime)
  }

  deleteRuntime(sessionId: string): void {
    this.runtimes.delete(sessionId)
  }

  registerCoreRuntime(sessionId: string, name: string, adapter: CoreAdapter, handle?: CodexSpawnHandle): void {
    const kind = adapter.kind
    if (kind === AgentKind.Codex) this.registerCodexRuntime(sessionId, name, adapter, handle)
    else if (kind === AgentKind.Cursor) this.registerCursorRuntime(sessionId, adapter)
    else if (kind === AgentKind.OpenCode) this.registerOpenCodeRuntime(sessionId, adapter)
    else if (kind === AgentKind.Grok) this.registerGrokRuntime(sessionId, adapter)
    else if (kind === AgentKind.Antigravity) this.registerAntigravityRuntime(sessionId, adapter)
    else this.registerClaudeRuntime(sessionId, adapter)
  }

  registerClaudeRuntime(sessionId: string, adapter: CoreAdapter): void {
    this.registerRuntime(sessionId, { kind: AgentKind.Claude, adapter })
  }

  registerCodexRuntime(sessionId: string, name: string, adapter: CoreAdapter, handle?: CodexSpawnHandle): void {
    this.registerRuntime(sessionId, { kind: AgentKind.Codex, adapter, handle })
    handle?.onExit?.((code: number | null) => {
      log.info("codex_app_server_exited", { name, code })
      this.deleteRuntime(sessionId)
    })
  }

  registerCursorRuntime(sessionId: string, adapter: CoreAdapter): void {
    this.registerRuntime(sessionId, { kind: AgentKind.Cursor, adapter })
  }

  registerGrokRuntime(sessionId: string, adapter: CoreAdapter): void {
    this.registerRuntime(sessionId, { kind: AgentKind.Grok, adapter })
  }

  registerAntigravityRuntime(sessionId: string, adapter: CoreAdapter): void {
    this.registerRuntime(sessionId, { kind: AgentKind.Antigravity, adapter })
  }

  registerOpenCodeRuntime(sessionId: string, adapter: CoreAdapter): void {
    this.registerRuntime(sessionId, { kind: AgentKind.OpenCode, adapter })
  }

  /**
   * Kill a session: stop its agent and close its terminals, displays and proxies. Every kill path
   * ends here (the app's kill and archive, workspace archive, Finish, /kill, the curator,
   * kill_session), so this is where killing a parent kills its children (spec §4): each child, its
   * own children first, is killed and archived before the session itself is touched. The session
   * itself is archived by the caller, as before.
   */
  async kill(id: string): Promise<void> {
    await this.killTree(id, new Set())
  }

  private async killTree(id: string, seen: Set<string>): Promise<void> {
    // A parent link is set once, at creation, to a session that already exists, so the tree has
    // no cycles; `seen` keeps a hand-edited database from looping forever anyway.
    seen.add(id)
    // A start in flight ends here: its arm stops what it started (abandonIfGone), and the messages
    // waiting for it are dropped (they stay in the chat).
    this.ports.cleanup.cancelWake?.(id)
    const s = this.registry.get(id)
    if (!s) return

    for (const child of this.registry.childrenOf(s.id)) {
      if (seen.has(child.id)) continue
      await this.killTree(child.id, seen)
      this.unregister(child.id, { cascade: true })
      this.ports.getWebChannel()?.broadcastToAll({ type: "session_removed", id: child.id })
    }

    // A draft is a cached session row with no process, no tmux window, and no
    // proxies. Deleting it must DISCARD (hard-delete) the row — never archive it
    // to user_status='settled', which would leave a phantom settled session.
    if (isDraftSession(s)) {
      this.ports.cleanup.releaseDraftAttachments(s.draft_payload)
      this.registry.sessions.deleteById(s.id)
      this.ports.getWebChannel()?.broadcastToAll({ type: "session_removed", id: s.id })
      return
    }

    const displayName = s.name

    await this.ports.cleanup.terminals.killAllForSession(displayName)
    void this.ports.displays.killAllForSession(displayName)

    const removedProxies = this.registry.removeProxiesForSession(s.id)
    if (removedProxies.length > 0) {
      for (const domain of removedProxies) {
        this.ports.getWebChannel()?.broadcastToAll({ type: "proxy_removed", domain })
      }
    }

    if (s.agent === AgentKind.Claude && !s.core) {
      const wid = await this.ports.backend.runtimeTargetIdOf(s)
      if (wid) await this.ports.backend.kill(wid)
      else log.warn("kill_session_no_runtime_target", { name: displayName })
    } else {
      // Every other session (Cursor and Codex included) runs through a core adapter that owns its
      // agent process, so stop() is the kill. It must finish before the runtime is dropped, the
      // session archived or its worktree reclaimed.
      await this.runtimes.get(s.id)?.adapter.stop()
    }
    this.deleteRuntime(s.id)
    this.ports.cleanup.stopClaudeTailer(s.id)   // also clears the session's background tasks
    this.ports.agentState.clear(s.id)
    this.recentInbound.clear(s.id)
    this.pendingReapply.clear(s.id)
    // Do NOT delete agent_home — needed for resume
    // Nor the worktree: cleanup is explicit and user-confirmed only. A worktree
    // can be shared (Continue-in-new-conversation) and can hold git-ignored work.
  }

  unregister(id: string, how: { cascade?: boolean; endedBy?: "parent" | "client" } = {}): void {
    const s = this.registry.get(id)
    this.registry.unregister(id)  // archives the session (resumable via resumeFromArchive)
    if (s) this.deleteRuntime(s.id)
    this.ports.cleanup.forgetReplyTarget(id)
    if (s) this.ports.commands.remove(s.name)  // the command registry is keyed by name
    this.ports.agentState.clear(id)  // drop any lingering working/dead state for the now-archived session
    this.ports.bgTasks.clear(id)      // archived sessions cannot be "waiting"
    // NOTE: do NOT delete agent_home here — archived sessions are resumable, so
    // their home (cursor runtime symlink + per-session state/history) must
    // survive. Truly orphaned dirs (no registry entry) are reclaimed by the
    // startup orphan-GC instead.
    this.ports.cleanup.syncGitStatus()  // release fs-watch for the now-archived session
    if (s?.parent_session_id) this.ports.children.archived(s, how)
  }

  /**
   * The app's kill (DELETE /sessions/:id), also used by kill_session and /kill (spec §4): kill (its
   * children included, see kill()), archive, refresh the Telegram menu, tell the clients, and retire
   * the session's workspace once nothing live is left in it. A workspace with a terminal, editor or
   * display view survives: closing the last chat does not close the workspace.
   * `how.endedBy` is who ended a delegated child: you ("client") or its parent.
   */
  async killAndArchive(id: string, how: { endedBy?: "parent" | "client" } = {}): Promise<void> {
    const s = this.registry.get(id)
    if (!s) throw new Error("session not found")
    // SessionRecord carries no workspace_id (the column exists, the type does not): read it
    // straight from the row before the session goes.
    const workspaceId = (this.registry.db
      .query("SELECT workspace_id FROM sessions WHERE id = ?")
      .get(s.id) as { workspace_id?: string | null } | null)?.workspace_id
    await this.kill(s.id)
    this.unregister(s.id, how)
    await this.ports.orchestration.refreshTelegramMenu()
    this.ports.getWebChannel()?.broadcastToAll({ type: "session_removed", id: s.id })
    if (workspaceId) this.ports.cleanup.retireWorkspaceIfEmpty(workspaceId)
  }

  async handleRegister(msg: RegisterFrame & { session_id: string }): Promise<RegisterReply> {
    const sessionUuid = msg.session_id as string  // UUID from MUX_SESSION_ID
    const requested = msg.requested_name as string | undefined
    const workdir = msg.workdir as string
    const agentSessionId = msg.agent_session_id as string | undefined

    // Attach path: the spawn path created the row before claude started, so
    // every legitimate register frame finds it here (first connect and
    // reconnect look identical).
    const existing = this.registry.get(sessionUuid)
    if (existing) {
      log.info("shim_attach", { name: existing.name, id: sessionUuid, old_pid: existing.pid, new_pid: msg.pid, core: existing.core })
      // The shim serves this broker's tool list, not its own build's: after a restart or an update
      // it tells the agent when the list changed (src/shim/index.ts).
      const councilMember = this.ports.councils.isMember(sessionUuid)
      const tools = shimTools(msg.server, { councilMember, choices: agentChoices((kind) => this.ports.config.lookupModels(kind)) })
      const reply: RegisterReply = { name: existing.name, session_id: sessionUuid, ...(councilMember ? { council_member: true } : {}), ...(tools ? { tools } : {}) }
      if (existing.core) {
        if (agentSessionId && !existing.agent_session_id) {
          this.registry.sessions.setAgentSessionId(sessionUuid, agentSessionId)
        }
        if (existing.status === "suspended" && typeof msg.pid === "number") {
          this.registry.sessions.activate(sessionUuid, msg.pid)
        }
        return reply
      }
      if (agentSessionId) {
        this.registry.sessions.setAgentSessionId(sessionUuid, agentSessionId)
      }
      if (existing.status === "suspended") {
        this.registry.sessions.activate(sessionUuid, msg.pid as number)
      }
      void this.ports.commands.refresh(existing.name)
      return reply
    }

    // No row → nothing to attach to. The spawn path creates every legitimate
    // row before claude starts, and the shim can only reach a socket the
    // broker bound for a spawn. An unknown id means the session was killed
    // in the ~1s startup gap. Refuse; never create rows here.
    log.warn("register_unknown_session", { session_id: sessionUuid, requested, workdir })
    throw new Error(`unknown session: ${sessionUuid} — the broker did not spawn this session`)
  }

  /** The external shim's socket path (`outbound` frame): the socket's bound session id is the caller. */
  handleOutbound(msg: OutboundFrame & { session_id: string }): Promise<OpResult> {
    cliAdoption().recordCall(msg.session_id, String(msg.call_id ?? "").startsWith("cli-") ? "cli" : "mcp", msg.op.name)
    return this.outbound(msg.session_id, msg.op)
  }

  /** The external shim's socket path (`orchestration` frame). */
  handleOrchestration(msg: OrchestrationFrame & { session_id: string }): Promise<OpResult> {
    // #156: a `supermux` CLI command is one explicit call from its own process (call ids "cli-…"), never a retry or a
    // second shim's copy, so it is not deduplicated: re-running a command must run it, and must read fresh state.
    const fromCli = String(msg.call_id ?? "").startsWith("cli-")
    cliAdoption().recordCall(msg.session_id, fromCli ? "cli" : "mcp", msg.op.name)
    return this.orchestration(msg.session_id, msg.op, { dedup: !fromCli })
  }

  /**
   * An outbound tool call (attach, show_html, react, edit_message, download_attachment) from session
   * `fromSession`. Shared by the external shim's socket and the broker's host MCP server
   * (src/core/mux-tools): the caller's identity is the socket's bound session id or the host
   * server's ctx.sessionId, never anything the agent says.
   */
  async outbound(fromSession: string, op: ToolOperation): Promise<OpResult> {
    // fromSession is now UUID; adapters are keyed by UUID
    // Channel resolution lives in ONE place (core/routing/address). The local
    // copy this replaced turned the bare value `web` into `telegram:web`, so a
    // web session's react/edit_message was dispatched to Telegram.
    function resolveChannel(rawChatId: string): { channelName: string; chat_id: string } {
      const a = parseAddress(rawChatId)
      return a ? { channelName: a.channel, chat_id: a.chatId } : { channelName: "", chat_id: rawChatId }
    }
    try {
      if (op.name === "attach") {
        // Files only, for every agent kind: assistant text is streamed to the user as the
        // reply, so a text-only call would just duplicate it.
        const files = optionalStringArrayArg(op.args, "files")
        if (!files?.length) {
          return { ok: false, error: "attach needs files[] — your normal assistant output is already your reply" }
        }
        // Synchronously await onAssistantMessage so the shim's attach tool
        // call doesn't return until the channel send completes.
        // The agent does not choose the destination — onAssistantMessage
        // resolves it from the chat this session last heard from.
        try {
          const r = await this.ports.outbound.onAssistantMessage(fromSession, {
            text: optionalStringArg(op.args, "text") ?? "",
            files,
          })
          if (!r.ok) return { ok: false, error: r.error }
          return { ok: true, value: { message_id: undefined } }
        } catch (err) {
          return { ok: false, error: String(err instanceof Error ? err.message : err) }
        }
      } else if (op.name === "show_html") {
        if (!this.ports.outbound.showHtml) return { ok: false, error: "show_html is not available on this broker" }
        return await this.ports.outbound.showHtml(fromSession, op.args)
      } else if (op.name === "react") {
        const rawChatId = stringArg(op.args, "chat_id")
        const messageId = stringArg(op.args, "message_id")
        const emoji = stringArg(op.args, "emoji")
        const { channelName, chat_id } = resolveChannel(rawChatId)
        const ch = this.ports.outbound.getChannel(channelName)
        if (!ch) return { ok: false, error: `unknown channel for chat_id ${chat_id}` }
        // Ask the channel BEFORE the wire. A channel that cannot react must say
        // so here — the agent used to be told `ok` for a reaction that never
        // happened anywhere.
        if (!ch.capabilities.supportsReactions) {
          return { ok: false, error: `the ${channelName} channel does not support reactions` }
        }
        const initial: OutboundAction = { op: "react", chat_id, message_id: messageId, emoji }
        const action = await transformOutbound(initial, fromSession, ch.capabilities, this.ports.stores.fileStore, this.registry)
        if (action.op !== "react") return { ok: false, error: "transformOutbound dropped react" }
        const res = await ch.send(action)
        if (!res.ok) return { ok: false, error: res.error }
        // The store reports whether the row was found. Report a miss instead of
        // discarding it: the entry id is derived from the channel's message id,
        // so a mismatch means the reaction is on the wire but not in the log.
        // Find the row by the id the CHANNEL gave it. The old code guessed the
        // entry id as `out:<chat>:<channel id>`, which stopped being true once
        // the entry is minted before the send.
        const row = this.ports.stores.messageLog.findByChannelMessageId(fromSession, chat_id, messageId)
        const stored = row ? this.ports.stores.messageLog.addReaction(fromSession, row.id, emoji, new Date().toISOString()) : false
        if (!stored) log.warn("react_not_recorded", { session: fromSession, chat_id, message_id: messageId })
        return { ok: true, value: res.value }
      } else if (op.name === "edit_message") {
        const rawChatId = stringArg(op.args, "chat_id")
        const messageId = stringArg(op.args, "message_id")
        const { channelName, chat_id } = resolveChannel(rawChatId)
        const ch = this.ports.outbound.getChannel(channelName)
        if (!ch) return { ok: false, error: `unknown channel for chat_id ${chat_id}` }
        if (!ch.capabilities.supportsEdit) {
          return { ok: false, error: `the ${channelName} channel does not support message edits` }
        }
        const initial: OutboundAction = { op: "edit_message", chat_id, message_id: messageId, text: stringArg(op.args, "text"), format: optionalFormatArg(op.args, "format") }
        const action = await transformOutbound(initial, fromSession, ch.capabilities, this.ports.stores.fileStore, this.registry)
        if (action.op !== "edit_message") return { ok: false, error: "transformOutbound dropped edit_message" }
        const res = await ch.send(action)
        if (!res.ok) return { ok: false, error: res.error }
        const row = this.ports.stores.messageLog.findByChannelMessageId(fromSession, chat_id, messageId)
        const stored = row ? this.ports.stores.messageLog.update(fromSession, row.id, { text: action.text, edited_at: new Date().toISOString() }) : false
        if (!stored) log.warn("edit_not_recorded", { session: fromSession, chat_id, message_id: messageId })
        return { ok: true, value: res.value }
      } else if (op.name === "download_attachment") {
        try {
          const fileId = stringArg(op.args, "file_id")
          const r = await resolveDownloadAttachment({
            file_id: fileId,
            fileStore: this.ports.stores.fileStore,
            telegramApi: this.ports.outbound.telegramApi,
            inboxDir: INBOX_DIR,
          })
          log.info(r.via === "filestore" ? "download.completed.synthetic" : "download.completed", {
            session: fromSession, file_id: fileId, path: r.path,
          })
          return { ok: true, value: { path: r.path } }
        } catch (err: any) {
          return { ok: false, error: String(err?.message ?? err) }
        }
      }
      return { ok: false, error: `unknown op: ${op.name}` }
    } catch (err) {
      return { ok: false, error: String(err instanceof Error ? err.message : err) }
    }
  }

  /** #156: an op from the operator socket, i.e. the machine's owner from a script (no dedup: one explicit command). */
  handleOperator(op: ToolOperation, actor: OperatorActor): Promise<OpResult> {
    log.info("operator_call", { op_name: op.name, owner: actor.id, pid: actor.pid, uid: actor.uid })
    return this.runOrchestration(OPERATOR_SESSION, op, actor).catch((err: unknown): OpResult => ({ ok: false, error: `handler threw: ${err instanceof Error ? err.message : String(err)}` }))
  }

  /**
   * An orchestration tool call from session `fromSession`, shared by the external shim's socket and
   * the host MCP server. Single-flight per session + op + args for ORCH_DEDUP_MS after it settles:
   * a duplicate (an agent calling twice, or two copies of mux-shim attached to one agent) shares the
   * first call's result instead of running again, so spawn_session never creates two sessions.
   *
   * Cancellation: the call is never aborted midway. A host-server call whose agent cancels it, or
   * whose session is interrupted, gets "Cancelled" from the core while the handler here runs to the
   * end (a mutation is applied completely, never half), and a retry within the window gets the
   * same result instead of a second mutation.
   */
  orchestration(fromSession: string, op: ToolOperation, opts: { dedup?: boolean } = {}): Promise<OpResult> {
    if (opts.dedup === false) return this.runOrchestration(fromSession, op).catch((err: unknown): OpResult => ({ ok: false, error: `handler threw: ${err instanceof Error ? err.message : String(err)}` }))
    // #117: `supermux applet` comes from a shell, never an MCP retry: an info right after a backup, or a second
    // `applet run`, must not get the previous call's answer.
    if (op.name.startsWith("applet_") || op.name.startsWith("room_") || BROWSER_OP_SET.has(op.name)) return this.runOrchestration(fromSession, op).catch((err: unknown): OpResult => ({ ok: false, error: `handler threw: ${err instanceof Error ? err.message : String(err)}` }))
    const key = `${fromSession}|${op.name}|${JSON.stringify(op.args)}`
    const inflight = this.orchInflight.get(key)
    if (inflight) {
      log.info("broker_call_deduped", { session_id: fromSession, op_name: op.name })
      return inflight
    }
    const p = this.runOrchestration(fromSession, op).catch((err: unknown): OpResult => ({ ok: false, error: `handler threw: ${err instanceof Error ? err.message : String(err)}` }))
    this.orchInflight.set(key, p)
    // A read shares a call only while it is in flight: after it settles the next one reads fresh state (#156: `port ls`
    // after `port private` within 10 s showed the old link). A mutation keeps the window, so a retry never runs it twice.
    void p.finally(() => {
      if (READ_OPS.has(op.name)) { if (this.orchInflight.get(key) === p) this.orchInflight.delete(key); return }
      const t = setTimeout(() => { if (this.orchInflight.get(key) === p) this.orchInflight.delete(key) }, ORCH_DEDUP_MS); t.unref?.()
    })
    return p
  }

  private async runOrchestration(fromSession: string, op: ToolOperation, operator?: OperatorActor): Promise<OpResult> {
    if (operator && !OPERATOR_OPS.has(op.name)) {
      return { ok: false, error: `not allowed from outside a session: ${op.name} acts for a session. From a script, supermux can list, find, read and search sessions, message them, and list links.` }
    }
    // Permission check — fromSession is UUID
    const s = operator ? undefined : this.registry.get(fromSession)  // Look up by UUID
    // The ops listed here are open to every session. Any other op needs can_orchestrate, which
    // personal assistants have: today that leaves mute_session, set_active and get_active (spec §4).
    // A new tool meant for every session must be added here.
    const NO_ORCHESTRATE_REQUIRED = new Set(["rename_session", "expose_port", "unexpose_port", "set_proxy_public", "start_display", "stop_display", "list_devices", "rpc_resolve", "rpc_reject", "memory_search", "find_sessions", "read_session", "walkthrough", "reply_comment", "browser_comments", "resolve_browser_comment", "reply_browser_comment", "dismiss_browser_comment", "message_session", "list_models", "spawn_session", "kill_session", "list_sessions", "delegate", "council", "council_round", "council_add", "council_remove", "council_end", "council_report", "preview_avatar", "set_avatar", "list_proxies", "cli_adoption"])
    if (op.name.startsWith("room_")) {
      const rooms = this.ports.orchestration.roomOp
      if (!rooms) return { ok: false, error: "Channels are not available on this broker", code: "service_error" }
      if (operator) return await rooms(null, op.name, op.args)
      if (!s) return { ok: false, error: "unknown session", code: "not_found" }
      return await rooms(s.id, op.name, op.args)
    }
    if (BROWSER_OP_SET.has(op.name)) {
      if (!s) return { ok: false, error: "browser commands act for a session; run them from a session's shell", code: "usage" }
      const browser = this.ports.orchestration.browserOp
      return browser ? await browser(s.id, op.name, op.args) : { ok: false, error: "the Browser is not available on this broker", code: "not_found" }
    }
    if (op.name.startsWith("applet_")) {
      if (!s) return { ok: false, error: "unknown session" }
      const applets = this.ports.orchestration.appletOp
      return applets ? await applets(s.id, op.name, op.args) : { ok: false, error: "applets are not available on this broker" }
    }
    if (!operator && !s?.can_orchestrate && !NO_ORCHESTRATE_REQUIRED.has(op.name)) {
      return { ok: false, error: "permission denied (can_orchestrate=false)" }
    }
    try {
    switch (op.name) {
      case "spawn_session":  {
        if (!s) return { ok: false, error: "unknown session" }
        try {
          const requestedAgent = op.args.agent
          if (requestedAgent != null && !isAgentKind(requestedAgent)) {
            return { ok: false, error: `unknown agent kind: ${String(requestedAgent)}` }
          }
          const agent = requestedAgent ?? undefined
          // effort checked like delegate's; model and effort omitted: the agent's defaults.
          const effort = optionalStringArg(op.args, "effort")
          const badEffort = effortError(agentChoices((kind) => this.ports.config.lookupModels(kind)), agent ?? AgentKind.Claude, effort)
          if (badEffort) return { ok: false, error: badEffort }
          // The app's create path (main.ts createSessionWithWorkspace): the workspace, its frame,
          // the full session_added and the Telegram menu all happen there.
          const r = await this.ports.orchestration.spawnSession({ workdir: stringArg(op.args, "workdir"), requestedName: optionalStringArg(op.args, "name"), agent, model: optionalStringArg(op.args, "model"), reasoningLevel: effort })
          // Auto-bind the requesting chat to the new session if the
          // caller included a chat_id.  Claude sessions register
          // asynchronously via socket, so poll until the session
          // appears in the registry before calling setActive.
          const chatId = optionalStringArg(op.args, "chat_id")
          if (chatId) {
            const pollSetActive = async (sessionId: string, chatId: string, attempts = 60) => {
              for (let i = 0; i < attempts; i++) {
                if (this.registry.get(sessionId)) {
                  this.registry.setActive(chatId, sessionId)
                  return
                }
                await new Promise(res => setTimeout(res, 50))
              }
              log.warn("spawn_session_route_timeout", { sessionId, chatId })
            }
            pollSetActive(r.session_id, chatId)
          }
          return { ok: true, value: r }
        } catch (err: any) {
          return { ok: false, error: String(err?.message ?? err) }
        }
      }
      case "message_session": {
        // From the operator socket the sender is the owner ("You (from a script)"), never a session.
        const sender = operator ? { name: operator.name, id: operator.id } : s ? { name: s.name, id: s.id } : undefined
        if (!sender) return { ok: false, error: "unknown session" }
        const inbox = this.ports.getInbox?.()
        if (!inbox) return { ok: false, error: "inbox is not ready" }
        const to = op.args.to
        if (!Array.isArray(to) || to.length === 0 || to.some((x) => typeof x !== "string" || x.length === 0)) {
          return { ok: false, error: "to must be a non-empty array of session ids" }
        }
        if (typeof op.args.interrupt !== "boolean") return { ok: false, error: "interrupt must be true or false" }
        // #143: interrupt=true lets a running tool call finish first; stop_now cuts it off.
        const stopNow = op.args.stop_now === true
        if (stopNow && !op.args.interrupt) return { ok: false, error: "stop_now needs interrupt=true" }
        const drafts = (to as string[]).filter((id) => { const r = this.registry.get(id); return !!r && isDraftSession(r) })
        if (drafts.length) return { ok: false, error: `draft session id: ${drafts.join(", ")} (${DRAFT_HAS_NO_AGENT})` }
        const text = stringArg(op.args, "text")
        return { ok: true, value: inbox.send(sender, to as string[], text, stopNow ? "stop" : op.args.interrupt ? "interrupt" : "queue") }
      }
      case "kill_session": {
        if (!s) return { ok: false, error: "unknown session" }
        const id = stringArg(op.args, "id")
        const target = this.registry.sessions.getById(id)
        if (!target) return { ok: false, error: `unknown session id: ${id}` }
        if (target.status === "archived") return { ok: false, error: `session ${id} is already archived` }
        if (isDraftSession(target)) return { ok: false, error: `session ${id} is a draft (${DRAFT_HAS_NO_AGENT})` }
        await this.killAndArchive(id, target.parent_session_id === s.id ? { endedBy: "parent" } : {})
        return { ok: true, value: "killed" }
      }
      case "rename_session": {
        // Self-targeting: a session renames *itself* (resolved from its UUID),
        // so no `old` is needed and any session — including can_orchestrate=false
        // workers — can name itself.
        if (!s) return { ok: false, error: "unknown session" }
        const isAgent = s.role === "personal_assistant"
        // A worker names itself once; an Agent is long-lived and may rename itself any time,
        // under the same name rules as renaming it from the app (checkSessionRename).
        const res = resolveSelfRename(stringArg(op.args, "name"), s.name, this.registry.list().map((x) => x.name), !isAgent && !!s.self_renamed)
        if (!res.ok) return { ok: false, error: res.error }
        if (isAgent && res.name !== s.name) {
          const check = checkSessionRename(s, res.name, () => new Set(this.registry.list().map((x) => x.name)))
          if (!check.ok) return { ok: false, error: check.error }
        }
        const oldName = s.name
        if (res.name !== oldName) {
          this.registry.rename(s.id, res.name)
          if (!isAgent) this.registry.markSelfRenamed(s.id)
          await this.ports.orchestration.refreshTelegramMenu()
          this.ports.getWebChannel()?.broadcastToAll({ type: "session_renamed", id: s.id, old: oldName, new: res.name })
          // Spec §9.5: the workspace name follows its primary session, and an
          // AGENT renaming itself through this tool is the main way that
          // happens — the web renameSession opt above is the rarer path. Both
          // frames go out; an old client only knows the first one.
          const wsId = propagateSessionRename(this.registry.workspaces, s.id, res.name)
          if (wsId) {
            const dto = this.ports.orchestration.wsDto(wsId)
            if (dto) this.ports.getWebChannel()?.broadcastToAll({ type: "workspace_changed", workspace: dto })
          }
        }
        return { ok: true, value: { name: res.name } }
      }
      case "mute_session": {
        const name = stringArg(op.args, "name")
        const mutedValue = optionalBooleanArg(op.args, "muted")
        if (mutedValue === undefined) return { ok: false, error: "muted must be a boolean" }
        const muted = this.registry.resolveName(name)
        if (!muted) return { ok: false, error: `no such session: ${name}` }
        this.registry.setMuted(muted.id, mutedValue)
        this.ports.getWebChannel()?.broadcastToAll({ type: "session_state", session: muted.id, mute: mutedValue })
        return { ok: true, value: "ok" }
      }
      case "list_sessions": {
        if (!s && !operator) return { ok: false, error: "unknown session" }
        // Children included (spec §4): this is the agents' list, not a client one.
        const sessions = this.registry.list().filter((x) => !x.internal && !isDraftSession(x))
        return {
          ok: true,
          value: sessions.map((x) => {
            const m = this.ports.councils.membership(x.id)
            return {
              id: x.id,
              name: x.name,
              agent: x.agent,
              model: x.model ?? null,
              workdir: x.workdir,
              mute: x.mute,
              state: this.sessionState(x),
              ...(x.parent_session_id ? { parent: x.parent_session_id } : {}),
              ...(m ? { council: { id: m.councilId, letter: m.letter } } : {}),
              children: sessions.filter((c) => c.parent_session_id === x.id).map((c) => c.id),
            }
          }),
        }
      }
      case "list_models": {
        if (!s) return { ok: false, error: "unknown session" }
        const agent = op.args.agent
        if (agent !== undefined && !isAgentKind(agent)) return { ok: false, error: `unknown agent kind: ${String(agent)}` }
        if (op.args.refresh === true && this.ports.config.refreshModels) {
          const kinds = agent !== undefined ? [agent] : this.ports.config.agentStatuses().filter((st) => st.installed).map((st) => st.kind)
          await Promise.all(kinds.map((kind) => this.ports.config.refreshModels!(kind).catch(() => {})))
        }
        return {
          ok: true,
          value: listModels({
            you: { agent: s.agent, model: s.model ?? null, effort: this.ports.resume.sessionEffort(s) ?? null, access: resolvePermissionMode(s.agent, s.permissionMode) },
            agent,
            statuses: this.ports.config.agentStatuses(),
            lookupModels: (kind) => this.ports.config.lookupModels(kind),
            modelGates: (kind) => this.ports.config.modelGates(kind),
          }),
        }
      }
      case "delegate": {
        if (!s) return { ok: false, error: "unknown session" }
        const agent = op.args.agent
        if (!isAgentKind(agent)) return { ok: false, error: `unknown agent kind: ${String(agent)}` }
        const access = stringArg(op.args, "access")
        if (!isUnattendedMode(agent, access)) return { ok: false, error: `access must be one of ${unattendedModesFor(agent).map((m) => m.id).join(", ")} for ${agent} (a hidden session can't wait for a person to approve)` }
        const badEffort = effortError(agentChoices((kind) => this.ports.config.lookupModels(kind)), agent, optionalStringArg(op.args, "effort"))
        if (badEffort) return { ok: false, error: badEffort }
        const checkout = op.args.checkout
        if (checkout !== "shared" && checkout !== "worktree") return { ok: false, error: 'checkout must be "shared" or "worktree"' }
        const task = stringArg(op.args, "task")
        if (!task.trim()) return { ok: false, error: "task must not be empty" }
        try {
          return {
            ok: true,
            value: await this.ports.orchestration.delegate({
              parentId: s.id, task, agent, model: optionalStringArg(op.args, "model"), effort: optionalStringArg(op.args, "effort"),
              access, checkout, title: optionalStringArg(op.args, "title"), callId: op.callId,
            }),
          }
        } catch (err) {
          return { ok: false, error: err instanceof Error ? err.message : String(err) }
        }
      }
      case "council": {
        if (!s) return { ok: false, error: "unknown session" }
        const question = stringArg(op.args, "question")
        if (!question.trim()) return { ok: false, error: "question must not be empty" }
        const members = councilMembersArg(op.args.members, agentChoices((kind) => this.ports.config.lookupModels(kind)))
        if ("error" in members) return { ok: false, error: members.error }
        const checkout = op.args.checkout
        if (checkout !== "shared" && checkout !== "worktree") return { ok: false, error: 'checkout must be "shared" or "worktree"' }
        try {
          return { ok: true, value: await this.ports.orchestration.council({ callerId: s.id, question, members: members.list, checkout, callId: op.callId }) }
        } catch (err) {
          return { ok: false, error: err instanceof Error ? err.message : String(err) }
        }
      }
      case "council_add": {
        if (!s) return { ok: false, error: "unknown session" }
        const members = councilMembersArg(op.args.members, agentChoices((kind) => this.ports.config.lookupModels(kind)))
        if ("error" in members) return { ok: false, error: members.error }
        const checkout = op.args.checkout
        if (checkout !== "shared" && checkout !== "worktree") return { ok: false, error: 'checkout must be "shared" or "worktree"' }
        try {
          return { ok: true, value: await this.ports.orchestration.councilAdd({ callerId: s.id, council: stringArg(op.args, "council"), members: members.list, checkout }) }
        } catch (err) {
          return { ok: false, error: err instanceof Error ? err.message : String(err) }
        }
      }
      case "council_remove": {
        if (!s) return { ok: false, error: "unknown session" }
        const letters = op.args.letters
        if (!Array.isArray(letters) || letters.length === 0 || letters.some((l) => typeof l !== "string")) return { ok: false, error: "letters must be a non-empty array of member letters" }
        try {
          return { ok: true, value: await this.ports.orchestration.councilRemove({ callerId: s.id, council: stringArg(op.args, "council"), letters: letters as string[] }) }
        } catch (err) {
          return { ok: false, error: err instanceof Error ? err.message : String(err) }
        }
      }
      case "council_end": {
        if (!s) return { ok: false, error: "unknown session" }
        const verdict = stringArg(op.args, "verdict")
        if (!verdict.trim()) return { ok: false, error: "verdict must not be empty" }
        try {
          return { ok: true, value: await this.ports.orchestration.councilEnd({ callerId: s.id, council: stringArg(op.args, "council"), verdict }) }
        } catch (err) {
          return { ok: false, error: err instanceof Error ? err.message : String(err) }
        }
      }
      case "council_round": {
        if (!s) return { ok: false, error: "unknown session" }
        const council = stringArg(op.args, "council")
        const focus = stringArg(op.args, "focus")
        if (!focus.trim()) return { ok: false, error: "focus must not be empty" }
        try {
          return { ok: true, value: await this.ports.orchestration.councilRound({ callerId: s.id, council, focus }) }
        } catch (err) {
          return { ok: false, error: err instanceof Error ? err.message : String(err) }
        }
      }
      case "council_report": {
        if (!s) return { ok: false, error: "unknown session" }
        const text = stringArg(op.args, "text")
        if (!text.trim()) return { ok: false, error: "text must not be empty" }
        try {
          return { ok: true, value: await this.ports.orchestration.councilReport({ memberId: s.id, text }) }
        } catch (err) {
          return { ok: false, error: err instanceof Error ? err.message : String(err) }
        }
      }
      case "set_active":     { const t = this.registry.resolveName(stringArg(op.args, "name")); if (!t) return { ok: false, error: "no such session" }; this.registry.setActive(stringArg(op.args, "chat_id"), t.id); return { ok: true, value: "ok" } }
      case "get_active":     { return { ok: true, value: this.registry.getActive(stringArg(op.args, "chat_id")) } }
      // can_orchestrate is checked above; createAgentFromTool additionally requires the Agent role.
      case "create_agent":   { return await createAgentFromTool(s, op.args, this.ports.orchestration.createAgentDeps()) }
      case "preview_avatar":
      case "set_avatar": {
        const json = optionalStringArg(op.args, "json")
        const path = optionalStringArg(op.args, "path")
        if (!json && !path) {
          if (op.name === "set_avatar") return { ok: false, error: "pass the avatar as json or path" }
          return { ok: true, value: { format: AVATAR_FORMAT_DOC, example: AVATAR_EXAMPLE } }
        }
        let input: string
        try { input = json ?? readFileSync(path!, "utf8") } catch (e) { return { ok: false, error: `can't read ${path}: ${e instanceof Error ? e.message : String(e)}` } }
        const check = checkAvatar(input)
        if (op.name === "set_avatar") {
          if (s?.role !== "personal_assistant") return { ok: false, error: "only Agents have an avatar; use preview_avatar to design one" }
          if (!check.ok) return { ok: false, error: `avatar not saved — fix these:\n${check.errors.join("\n")}` }
          writeAvatar(s.id, check.text!)
          this.ports.orchestration.agentAvatarChanged?.(s.id)
        }
        const preview = check.spec ? writeAvatarPreview(check.spec, s?.id ?? "preview") : undefined
        return { ok: true, value: {
          ...(op.name === "set_avatar" ? { saved: true } : { valid: check.ok }),
          errors: check.errors, warnings: check.warnings, preview, format: AVATAR_FORMAT_DOC,
        } }
      }
      case "memory_search": {
        const q = stringArg(op.args, "query")
        const limit = typeof op.args?.limit === "number" ? op.args.limit : 10
        // An Agent also searches its own memory (never another Agent's); a worker sees neither personal/ nor agent memory.
        const isAgent = s?.role === "personal_assistant"
        return { ok: true, value: this.ports.stores.searchStore.searchKnowledge(q, { includePersonal: isAgent, agentId: isAgent ? s!.id : undefined, limit }) }
      }
      case "find_sessions": {
        const q = stringArg(op.args, "query")
        const limit = typeof op.args?.limit === "number" ? op.args.limit : 10
        return { ok: true, value: this.ports.stores.searchStore.searchSessions(q, {
          project: typeof op.args?.project === "string" ? op.args.project : undefined,
          since: typeof op.args?.since === "string" ? op.args.since : undefined,
          agent: typeof op.args?.agent === "string" ? op.args.agent : undefined,
          limit,
        }) }
      }
      case "read_session": {
        const id = stringArg(op.args, "session_id")
        const row = this.ports.stores.db.query("SELECT workdir, agent, agent_session_id FROM sessions WHERE id = ? AND internal = 0").get(id) as { workdir: string; agent: string; agent_session_id: string | null } | null
        if (!row) return { ok: false, error: "no such session" }
        return { ok: true, value: { transcript: false, note: "no JSONL transcript for this agent; use the broker message history", messages: this.ports.stores.messageLog.get(id, 200) } }
      }
      case "expose_port": {
        if (!s) return { ok: false, error: "unknown session" }
        const port = optionalNumberArg(op.args, "port")
        if (!port || port < 1 || port > 65535) return { ok: false, error: "port must be 1-65535" }
        let domain = optionalStringArg(op.args, "domain")
        if (!domain) {
          domain = "px-" + randomBytes(4).toString("hex")
        }
        try {
          const isPublic = optionalBooleanArg(op.args, "public") === true
          const entry = this.registry.addProxy({ domain, sessionId: s.id, port, isPublic })
          const url = buildProxyPublicUrl(entry.domain, {
            baseDomain: process.env.MUX_PROXY_BASE_DOMAIN,
            publicUrl: this.ports.orchestration.exposedProxyLinksBaseUrl(),
          })
          this.ports.getWebChannel()?.broadcastToAll({ type: "proxy_created", proxy: this.ports.orchestration.proxyWsPayload(entry, this.ports.orchestration.proxyLiveness.getStatus(entry.domain)) })
          void this.ports.orchestration.proxyLiveness.refresh()
          return { ok: true, value: { url, domain: entry.domain, port: entry.port, isPublic: entry.isPublic } }
        } catch (err: any) {
          return { ok: false, error: err?.message ?? String(err) }
        }
      }
      // #156: the CLI's `supermux port ls`. No MCP tool lists links, so an agent asked to change "the fold preview
      // link" had no way to find its name (0/3 with MCP in the eval, 3/3 with this).
      case "list_proxies": {
        if (!s && !operator) return { ok: false, error: "unknown session" }
        const base = { baseDomain: process.env.MUX_PROXY_BASE_DOMAIN, publicUrl: this.ports.orchestration.exposedProxyLinksBaseUrl() }
        return { ok: true, value: this.registry.listProxies().map((p) => ({ domain: p.domain, port: p.port, isPublic: p.isPublic, sessionName: p.sessionName, mine: p.sessionId === s?.id, createdAt: p.createdAt, url: buildProxyPublicUrl(p.domain, base) })) }
      }
      // #156: who knows the CLI yet, and is any moved MCP tool still in use (`supermux api cli_adoption`).
      case "cli_adoption": {
        const live = this.registry.list().filter((x) => !x.internal && !isDraftSession(x) && x.status !== "archived")
        const rows = live.map((x) => ({ id: x.id, name: x.name, agent: x.agent, state: this.sessionState(x), knows: sessionKnowsCli(x.id, () => this.agentHasCli(x)), processHasCli: this.agentHasCli(x) ?? null, ...(cliAdoption().get(x.id) ?? { cliCalls: 0, mcpMovedCalls: 0 }) }))
        const lastMcpMoved = Object.values(cliAdoption().all()).map((r) => r.lastMcpMovedAt).filter(Boolean).sort().pop() ?? null
        return { ok: true, value: { live: rows.length, know: rows.filter((r) => r.knows).length, lastMcpMovedAt: lastMcpMoved, notYet: rows.filter((r) => !r.knows).map((r) => r.name), sessions: rows } }
      }
      case "unexpose_port": {
        if (!s) return { ok: false, error: "unknown session" }
        const domain = stringArg(op.args, "domain")
        if (!domain) return { ok: false, error: "domain required" }
        const existing = this.registry.getProxy(domain)
        if (!existing) return { ok: false, error: `no proxy registered for domain "${domain}"` }
        if (existing.sessionName !== s.name) return { ok: false, error: "can only remove your own proxies" }
        this.registry.removeProxy(domain)
        this.ports.getWebChannel()?.broadcastToAll({ type: "proxy_removed", domain })
        return { ok: true, value: { removed: true } }
      }
      case "set_proxy_public": {
        if (!s) return { ok: false, error: "unknown session" }
        const domain = stringArg(op.args, "domain")
        if (!domain) return { ok: false, error: "domain required" }
        const publicValue = optionalBooleanArg(op.args, "public")
        if (publicValue === undefined) return { ok: false, error: "public (boolean) required" }
        const existing = this.registry.getProxy(domain)
        if (!existing) return { ok: false, error: `no proxy registered for domain "${domain}"` }
        if (existing.sessionName !== s.name) return { ok: false, error: "can only update your own proxies" }
        try {
          const entry = this.registry.setProxyPublic(domain, publicValue)
          this.ports.getWebChannel()?.broadcastToAll({ type: "proxy_updated", proxy: this.ports.orchestration.proxyWsPayload(entry, this.ports.orchestration.proxyLiveness.getStatus(entry.domain)) })
          return { ok: true, value: { domain: entry.domain, isPublic: entry.isPublic } }
        } catch (err: any) {
          return { ok: false, error: err?.message ?? String(err) }
        }
      }
      case "list_devices": {
        return { ok: true, value: await listDevices() }
      }
      case "start_display": {
        if (!s) return { ok: false, error: "unknown session" }
        try {
          const info = await this.ports.displays.start({
            sessionDisplayName: s.name,
            provider: optionalProviderArg(op.args, "provider"),
            device: optionalStringArg(op.args, "device"),
            width: optionalNumberArg(op.args, "width"),
            height: optionalNumberArg(op.args, "height"),
          })
          const hint = info.provider === "linux-xvfb" ? `run apps with DISPLAY=${info.display}`
            : info.provider === "scrcpy" ? `streaming device ${info.display} via scrcpy`
            : "streaming the macOS real screen"
          return { ok: true, value: { id: info.id, provider: info.provider, display: info.display, hint } }
        } catch (err: any) {
          return { ok: false, error: err?.message ?? String(err) }
        }
      }
      case "stop_display": {
        if (!s) return { ok: false, error: "unknown session" }
        const id = stringArg(op.args, "id")
        if (!id) return { ok: false, error: "id required" }
        const existing = this.ports.displays.get(id)
        if (!existing) return { ok: false, error: `no display stream "${id}"` }
        if (existing.sessionName !== s.name) return { ok: false, error: "can only stop your own display streams" }
        await this.ports.displays.stop(id)
        return { ok: true, value: { stopped: true } }
      }
      case "rpc_resolve": { this.ports.getAgentRpc().settle(String(op.args.request_id), op.args.data); return { ok: true, value: "ok" } }
      case "rpc_reject":  { this.ports.getAgentRpc().fail(String(op.args.request_id), String(op.args.error ?? "rejected")); return { ok: true, value: "ok" } }
      case "walkthrough": {
        if (!s) return { ok: false, error: "unknown session" }
        const title = stringArg(op.args, "title")
        const base = optionalStringArg(op.args, "base") ?? ""
        const rawSteps = op.args.steps
        if (!Array.isArray(rawSteps)) return { ok: false, error: "steps must be an array" }
        const inputs: ToolStepInput[] = rawSteps.map((raw, i) => {
          if (!raw || typeof raw !== "object") throw new Error(`steps[${i}] must be an object`)
          const step = raw as Record<string, unknown>
          if (typeof step.title !== "string" || typeof step.body !== "string") {
            throw new Error(`steps[${i}] needs title and body strings`)
          }
          return {
            title: step.title,
            body: step.body,
            file: typeof step.file === "string" ? step.file : undefined,
            repo: typeof step.repo === "string" ? step.repo : undefined,
            lines: typeof step.lines === "string" ? step.lines : undefined,
          }
        })
        const repos = await computeWorkdirDiff(s.workdir, s.base_commits ?? {}, s.created_at, base || undefined)
        const { steps, results } = authorSteps(s.workdir, repos, inputs)
        const wt = this.ports.stores.walkthroughStore.replaceCurrent(s.id, title, base, steps)
        this.ports.getWebChannel()?.broadcastToAll({
          type: "walkthrough_updated",
          sessionId: s.id,
          walkthrough: toWalkthroughDto(wt),
        })
        const n = steps.length
        this.ports.orchestration.postBrokerInbound(
          s.id,
          `📖 Walkthrough ready — ${title} (${n} step${n === 1 ? "" : "s"})`,
        )
        return { ok: true, value: { id: wt.id, revision: wt.revision, steps: results } }
      }
      case "browser_comments": {
        if (!s) return { ok: false, error: "unknown session" }
        // The session's open comments; reading them is the agent having seen them.
        const store = this.ports.stores.browserCommentStore
        const open = store.listOpen(s.id)
        const now = new Date().toISOString()
        for (const c of open) {
          if (c.status !== "sent") continue
          const seen = store.setStatus(c.id, "seen", null, now)
          if (seen) this.ports.getWebChannel()?.broadcastToAll({ type: "browser_comment", sessionId: s.id, comment: seen })
        }
        return { ok: true, value: store.markdown(store.listOpen(s.id)) }
      }
      case "resolve_browser_comment":
      case "reply_browser_comment":
      case "dismiss_browser_comment": {
        if (!s) return { ok: false, error: "unknown session" }
        const store = this.ports.stores.browserCommentStore
        const id = stringArg(op.args, "comment_id")
        const comment = store.get(id)
        // Only the session it was sent to answers it.
        if (!comment || comment.sessionId !== s.id) return { ok: false, error: `no browser comment ${id} sent to you` }
        const [status, key] = op.name === "resolve_browser_comment" ? ["done", "note"] as const
          : op.name === "reply_browser_comment" ? ["answered", "text"] as const
          : ["dismissed", "why"] as const
        const note = stringArg(op.args, key)
        const updated = store.setStatus(id, status, note, new Date().toISOString())
        if (updated) this.ports.getWebChannel()?.broadcastToAll({ type: "browser_comment", sessionId: s.id, comment: updated })
        return { ok: true, value: { id, status } }
      }
      case "reply_comment": {
        const commentId = stringArg(op.args, "comment_id")
        const body = stringArg(op.args, "body")
        const resolve = optionalBooleanArg(op.args, "resolve")
        const parent = this.ports.stores.reviewStore.get(commentId)
        if (!parent) return { ok: false, error: `unknown comment_id: ${commentId}` }
        const reply = this.ports.stores.reviewStore.add({
          sessionId: parent.sessionId,
          repo: parent.repo,
          path: parent.path,
          side: parent.side,
          baseSha: parent.baseSha,
          headBlobSha: parent.headBlobSha,
          anchorLine: parent.anchorLine,
          rangeStart: parent.rangeStart,
          rangeEnd: parent.rangeEnd,
          anchorContext: parent.anchorContext,
          diffHunkHeader: parent.diffHunkHeader,
          parentId: commentId,
          body,
          author: "agent",
          createdAt: new Date().toISOString(),
        })
        this.ports.getWebChannel()?.broadcastToAll({
          type: "review_comment",
          sessionId: parent.sessionId,
          comment: reply,
        })
        if (resolve === true) {
          let root = parent
          while (root.parentId) {
            const up = this.ports.stores.reviewStore.get(root.parentId)
            if (!up) break
            root = up
          }
          this.ports.stores.reviewStore.update(root.id, { status: "resolved", resolvedBy: "agent" })
          const updated = this.ports.stores.reviewStore.get(root.id)
          if (updated) {
            this.ports.getWebChannel()?.broadcastToAll({
              type: "review_comment",
              sessionId: updated.sessionId,
              comment: updated,
            })
          }
        }
        return { ok: true, value: { id: reply.id, parent_id: commentId, resolved: resolve === true } }
      }
    }
    return { ok: false, error: "unknown orchestration op" }
    } catch (err) {
      return { ok: false, error: String(err instanceof Error ? err.message : err) }
    }
  }

  /** Register a freshly spawned adapter under its session and wire its events.
   *  One implementation of the instanceof dispatch that main.ts used to
   *  duplicate 3× verbatim (and the supervisor silently lacked — the
   *  half-filled-bag PA bug). The name→id fallback is preserved as-is. */
  registerSpawnedAdapter(name: string, adapter: AgentAdapter, handle?: unknown): void {
    const session = this.registry.resolveName(name)
    const sid = session?.id ?? name
    if (adapter instanceof CoreAdapter) {
      this.registerCoreRuntime(sid, name, adapter, handle as CodexSpawnHandle | undefined)
    }
    this.ports.resume.wireAdapterEvents(adapter, sid)
  }

  // ── applyConfig: one entry for model/effort changes (the last kind ladder) ─
  //
  // The per-kind DIALECT (what a model/effort change does to a live session)
  // lives in each agents/<kind>/session.ts applyConfig. This component owns
  // the STATE half: the registry writes, the pendingReapply queue (claude's
  // queue-until-idle rule), and the runtime swap for restart-style kinds.

  /** The one entry for a session model/effort change. Result shape matches the
   *  old main.ts switchSessionModel/switchSessionReasoningLevel contract. */
  async applyConfig(
    sessionId: string,
    change: { model?: string; effort?: string; fast?: boolean; applyNow?: boolean },
  ): Promise<{ ok: true; status: "applied" | "queued" } | { ok: false; error: string }> {
    if (change.model !== undefined) {
      const r = await this.switchModel(sessionId, change.model, change.applyNow)
      if (!r.ok || (change.effort === undefined && change.fast === undefined)) return r
    }
    if (change.effort !== undefined) {
      const r = await this.switchReasoningLevel(sessionId, change.effort, change.applyNow)
      if (!r.ok || change.fast === undefined) return r
    }
    if (change.fast !== undefined) {
      return this.switchFastMode(sessionId, change.fast)
    }
    return { ok: true, status: "applied" }
  }

  async switchPermissionMode(
    sessionId: string,
    mode: string,
  ): Promise<{ ok: true; status: "applied"; applied: "now" | "next-turn" } | { ok: false; error: string }> {
    const session = this.registry.get(sessionId)
    if (!session) return { ok: false, error: `no such session: ${sessionId}` }
    if (!isPermissionMode(session.agent, mode)) return { ok: false, error: "unknown mode" }
    const adapter = this.runtimes.get(session.id)?.adapter as
      | { setPermissionMode?: (id: string) => Promise<{ applied: "now" | "next-turn" } | void> }
      | undefined
    let applied: "now" | "next-turn" = "now"
    if (adapter?.setPermissionMode) {
      try {
        const result = await adapter.setPermissionMode(mode)
        if (result && result.applied) applied = result.applied
      } catch (err) {
        const code = typeof err === "object" && err !== null && "code" in err ? String((err as { code: unknown }).code) : ""
        if (code === "session_busy") return { ok: false, error: "session_busy" }
        return { ok: false, error: err instanceof Error ? err.message : String(err) }
      }
    }
    this.registry.setPermissionMode(sessionId, mode)
    this.ports.getWebChannel()?.broadcastToAll({
      type: "session_state",
      session: session.id,
      permissionMode: mode,
      applied,
    })
    return { ok: true, status: "applied", applied }
  }

  private async switchModel(
    sessionId: string,
    newModel: string,
    applyNow?: boolean,
  ): Promise<{ ok: true; status: "applied" | "queued" } | { ok: false; error: string }> {
    const session = this.registry.get(sessionId)
    if (!session) return { ok: false, error: `no such session: ${sessionId}` }

    const oldModel = session.model
    const oldReasoningLevel = session.reasoningLevel
    const oldFastMode = session.fastMode
    this.pendingReapply.bump(sessionId)
    this.registry.setModel(sessionId, newModel)
    if (session.reasoningLevel) {
      const clamped = clampSessionReasoningLevel({ ...session, model: newModel }, newModel, this.ports.config.lookupModels)
      if (clamped !== session.reasoningLevel) {
        this.registry.setReasoningLevel(sessionId, clamped)
      }
    }

    // cursor and opencode read their adapter's `model` field fresh on each
    // turn (opencode re-parses it in send() via parseModel()), so a model
    // switch is a live in-process update. Grok native configure restarts the
    // child and must wait until idle — even when applyNow is true — so it
    // cannot kill an in-flight turn.
    if (session.agent === AgentKind.Cursor || session.agent === AgentKind.OpenCode) {
      const adapter = this.runtimes.get(session.id)?.adapter
      if (adapter) {
        await agents[session.agent].applyConfig(
          { ...this.resumeCtx(session.id), adapter },
          session, session.name,
          { model: newModel, changed: { model: true, effort: false } },
        )
      }
      this.ports.getWebChannel()?.broadcastToAll({ type: "session_state", session: session.id, model: newModel })
      return { ok: true, status: "applied" }
    }

    // Claude switches are typed into the TUI, which is only safe on an idle
    // composer — force queue-until-idle (user decision: never type mid-turn).
    // Grok configure is likewise unsafe mid-turn.
    const effectiveApplyNow = (session.agent === AgentKind.Claude || session.agent === AgentKind.Grok || session.agent === AgentKind.Antigravity || session.agent === AgentKind.Codex)
      ? false
      : applyNow ?? false
    return this.applyOrDeferReapply(sessionId, { oldModel, oldReasoningLevel, oldFastMode }, effectiveApplyNow)
  }

  private async switchReasoningLevel(
    sessionId: string,
    newLevel: string,
    applyNow?: boolean,
  ): Promise<{ ok: true; status: "applied" | "queued" } | { ok: false; error: string }> {
    const session = this.registry.get(sessionId)
    if (!session) return { ok: false, error: `no such session: ${sessionId}` }

    if (session.agent === AgentKind.Cursor) {
      return { ok: false, error: "cursor sessions use model selection for reasoning depth" }
    }

    const models = this.ports.config.lookupModels(session.agent)
    const levels = supportedReasoningLevels(session.agent, models, session.model)
    if (!levels.some((l) => l.id === newLevel)) {
      return { ok: false, error: `unsupported reasoning level: ${newLevel}` }
    }

    const oldReasoningLevel = session.reasoningLevel
    this.pendingReapply.bump(sessionId)
    this.registry.setReasoningLevel(sessionId, newLevel)

    // Same queue-until-idle rule as switchModel for claude and grok.
    const effectiveApplyNow = (session.agent === AgentKind.Claude || session.agent === AgentKind.Grok || session.agent === AgentKind.Antigravity || session.agent === AgentKind.Codex)
      ? false
      : applyNow ?? false
    return this.applyOrDeferReapply(sessionId, { oldModel: session.model, oldReasoningLevel, oldFastMode: session.fastMode }, effectiveApplyNow)
  }

  /** Claude relaunches and Codex reconfigures, so both wait for an idle session. */
  private async switchFastMode(
    sessionId: string,
    fast: boolean,
  ): Promise<{ ok: true; status: "applied" | "queued" } | { ok: false; error: string }> {
    const session = this.registry.get(sessionId)
    if (!session) return { ok: false, error: `no such session: ${sessionId}` }
    if (fast && !supportsFastMode(session.agent, this.ports.config.lookupModels(session.agent), session.model)) {
      return { ok: false, error: "fast mode is not available on this model" }
    }
    if (session.fastMode === fast) return { ok: true, status: "applied" }
    const olds: PreChangeConfig = { oldModel: session.model, oldReasoningLevel: session.reasoningLevel, oldFastMode: session.fastMode }
    this.pendingReapply.bump(sessionId)
    this.registry.setFastMode(sessionId, fast)
    return this.applyOrDeferReapply(sessionId, olds, false)
  }

  // Apply a model/effort change now if the session is idle (or applyNow), else
  // record a deferred respawn to run when the turn ends. The registry was already
  // updated by the caller; `olds` are restored only if a (now or deferred) apply fails.
  private async applyOrDeferReapply(
    sessionId: string,
    olds: PreChangeConfig,
    applyNow: boolean,
  ): Promise<{ ok: true; status: "applied" | "queued" } | { ok: false; error: string }> {
    const phase = this.ports.agentState.get(sessionId).phase
    this.pendingReapply.mark(sessionId, olds)
    if (shouldDeferReapply(phase, applyNow)) {
      return { ok: true, status: "queued" }
    }
    return this.enqueueReapply(sessionId, async () => this.runReapplyAttempt(sessionId, false))
  }

  /**
   * Apply the registry's current desired config. Snapshot the desired revision
   * so a stale failure cannot overwrite a newer request, and a stale success
   * cannot take a newer pending entry.
   */
  private async runReapplyAttempt(
    sessionId: string,
    followup: boolean,
  ): Promise<{ ok: true; status: "applied" | "queued" } | { ok: false; error: string }> {
    const attemptRevision = this.pendingReapply.currentRevision(sessionId)
    const baseline = this.pendingReapply.peek(sessionId)
    const current = this.registry.get(sessionId)
    const attemptApplied: PreChangeConfig = { oldModel: current?.model, oldReasoningLevel: current?.reasoningLevel, oldFastMode: current?.fastMode }
    const result = await this.reapplyAgentConfig(
      sessionId,
      current && baseline ? changedSince(baseline, current) : undefined,
    )
    if (isBusyApply(result)) {
      if (baseline) this.pendingReapply.mark(sessionId, baseline)
      if (!followup) this.scheduleBusyFollowup(sessionId)
      return { ok: true as const, status: "queued" as const }
    }
    if (!result.ok) {
      if (this.pendingReapply.currentRevision(sessionId) > attemptRevision) {
        if (baseline) this.pendingReapply.mark(sessionId, baseline)
        return { ok: false as const, error: result.error }
      }
      const olds = baseline ?? { oldModel: current?.model, oldReasoningLevel: current?.reasoningLevel, oldFastMode: current?.fastMode }
      this.registry.setModel(sessionId, olds.oldModel)
      this.registry.setReasoningLevel(sessionId, olds.oldReasoningLevel)
      this.registry.setFastMode(sessionId, olds.oldFastMode ?? false)
      this.pendingReapply.takeIfCovered(sessionId, attemptRevision)
      return { ok: false as const, error: result.error }
    }
    this.pendingReapply.advanceBaseline(sessionId, attemptApplied)
    this.pendingReapply.takeIfCovered(sessionId, attemptRevision)
    return { ok: true as const, status: "applied" as const }
  }

  /** Drain hook: called on every agent-state change (main.ts listener). When a
   *  session settles to idle with a deferred apply owed, run it; a failure
   *  rolls the registry back, tells the clients, and notifies the user. The
   *  returned promise is for tests — production fires and forgets. */
  drainPendingReapply(sessionId: string, phase: AgentPhase): Promise<void> {
    return this.enqueueReapply(sessionId, () => this.drainPendingReapplyInner(sessionId, phase, false))
  }

  private async drainPendingReapplyInner(sessionId: string, phase: AgentPhase, followup: boolean): Promise<void> {
    if (phase !== "idle" || !this.pendingReapply.has(sessionId)) return
    try {
      let usedFollowup = followup
      while (this.pendingReapply.has(sessionId)) {
        const before = this.pendingReapply.currentRevision(sessionId)
        const r = await this.runReapplyAttempt(sessionId, usedFollowup)
        usedFollowup = true
        if (r.ok && r.status === "queued") return
        if (!r.ok && !this.pendingReapply.has(sessionId)) {
          const s = this.registry.get(sessionId)
          this.ports.getWebChannel()?.broadcastToAll({ type: "session_state", session: sessionId, model: s?.model, reasoningLevel: this.ports.resume.sessionEffort(s ?? {}), fastMode: this.ports.resume.sessionFast(s ?? {}) })
          void this.ports.register.notifyAgentError(sessionId, s?.name ?? sessionId, "config", `Failed to apply model/effort/fast change: ${r.error}`)
          return
        }
        if (this.pendingReapply.has(sessionId) && this.pendingReapply.currentRevision(sessionId) <= before) return
      }
    } catch (err) {
      log.warn("drain_reapply_failed", { sessionId, err: String(err) })
    }
  }

  private enqueueReapply<T>(sessionId: string, fn: () => Promise<T>): Promise<T> {
    const prev = this.reapplyTail.get(sessionId) ?? Promise.resolve()
    const run = prev.then(fn, fn)
    this.reapplyTail.set(sessionId, run.then(() => {}, () => {}))
    return run
  }

  /** After a typed-busy apply, retry once when this settlement's chain finishes if the
   *  broker is still idle. Tied to the serialized apply tail — not a recursive busy loop. */
  private scheduleBusyFollowup(sessionId: string): void {
    if (this.reapplyBusyFollowup.has(sessionId)) return
    if (this.ports.agentState.get(sessionId).phase !== "idle") return
    this.reapplyBusyFollowup.add(sessionId)
    const prev = this.reapplyTail.get(sessionId) ?? Promise.resolve()
    const follow = prev.then(async () => {
      this.reapplyBusyFollowup.delete(sessionId)
      await this.drainPendingReapplyInner(sessionId, this.ports.agentState.get(sessionId).phase, true)
    })
    this.reapplyTail.set(sessionId, follow.then(() => {}, () => {}))
  }

  /** Re-apply the session's stored model/effort to its LIVE runtime — the
   *  per-kind dispatch. `changed` narrows to what the user actually touched. */
  private async reapplyAgentConfig(
    sessionId: string,
    changed?: { model: boolean; effort: boolean; fast: boolean },
  ): Promise<{ ok: true } | { ok: false; busy: true } | { ok: false; error: string }> {
    const session = this.registry.get(sessionId)
    if (!session) return { ok: false, error: `no such session: ${sessionId}` }

    const effort = this.ports.resume.sessionEffort(session)
    const fast = this.ports.resume.sessionFast(session)

    // A sleeping session has nothing to apply to: its next wake launches with the stored config (#106).
    if (!this.runtimes.get(session.id)) {
      this.ports.getWebChannel()?.broadcastToAll({ type: "session_state", session: session.id, model: session.model, reasoningLevel: effort, fastMode: fast })
      return { ok: true }
    }

    if (session.agent === AgentKind.Claude) {
      const runtime = this.runtimes.get(session.id)
      const result = await agents.claude.applyConfig(
        { ...this.resumeCtx(session.id), adapter: runtime?.adapter },
        session, session.name,
        { model: session.model, effort, fast, changed },
      )
      if (!result.ok) return result
      this.ports.getWebChannel()?.broadcastToAll({
        type: "session_state",
        session: session.id,
        model: session.model,
        reasoningLevel: effort,
        fastMode: fast,
      })
      return { ok: true }
    }

    if (session.agent === AgentKind.Codex) {
      try {
        const runtime = this.runtimes.get(session.id)
        if (runtime?.kind !== AgentKind.Codex) {
          if (!session.agent_home) return { ok: false, error: "codex session missing agent_home" }
          return { ok: false, error: "codex session has no live adapter" }
        }
        const result = await agents.codex.applyConfig(
          { ...this.resumeCtx(session.id), adapter: runtime.adapter },
          session, session.name,
          { model: session.model, effort, fast, changed },
        )
        if (!result.ok) return result
        this.ports.getWebChannel()?.broadcastToAll({
          type: "session_state",
          session: session.id,
          model: session.model,
          reasoningLevel: effort,
          fastMode: fast,
        })
        return { ok: true }
      } catch (err: any) {
        return { ok: false, error: `agent config apply failed: ${err?.message ?? String(err)}` }
      }
    }

    if (session.agent === AgentKind.Grok) {
      try {
        const runtime = this.runtimes.get(session.id)
        if (runtime?.kind !== AgentKind.Grok) return { ok: false, error: "grok session has no live adapter" }
        const result = await agents.grok.applyConfig(
          { ...this.resumeCtx(session.id), adapter: runtime.adapter },
          session, session.name,
          { model: session.model, effort, changed },
        )
        if (!result.ok) return result
        this.ports.getWebChannel()?.broadcastToAll({
          type: "session_state",
          session: session.id,
          model: session.model,
          reasoningLevel: effort,
        })
        return { ok: true }
      } catch (err: any) {
        return { ok: false, error: `agent config apply failed: ${err?.message ?? String(err)}` }
      }
    }

    if (session.agent === AgentKind.Antigravity) {
      try {
        const runtime = this.runtimes.get(session.id)
        if (runtime?.kind !== AgentKind.Antigravity) return { ok: false, error: "antigravity session has no live adapter" }
        const result = await agents.antigravity.applyConfig(
          { ...this.resumeCtx(session.id), adapter: runtime.adapter },
          session, session.name,
          { model: session.model, effort, changed },
        )
        if (!result.ok) return result
        this.ports.getWebChannel()?.broadcastToAll({
          type: "session_state",
          session: session.id,
          model: session.model,
          reasoningLevel: effort,
        })
        return { ok: true }
      } catch (err: any) {
        return { ok: false, error: `agent config apply failed: ${err?.message ?? String(err)}` }
      }
    }

    return { ok: false, error: `agent does not support reasoning level: ${session.agent}` }
  }

  // ── Resume: one flow, three sources, five kinds (Move 3) ──────────────────
  //
  // The per-kind ARMS are shared by every source. The per-source FRAMES keep
  // their behavior (logging, activate-vs-resume, broadcast) from the three old
  // main.ts ladders. Fixed here by structure: preambles are rewritten on EVERY
  // resume; opencode/grok have suspended arms; the cursor arm passes pluginArgs
  // from every source (boot silently dropped them before).

  // Genuinely claude-only: called from the claude resume arms, where the shim
  // connect IS the readiness signal. Kind-agnostic waits use waitDeliverable.
  private async waitForConnected(sessionId: string, timeoutMs: number): Promise<boolean> {
    const deadline = Date.now() + timeoutMs
    while (Date.now() < deadline) {
      if (this.registry.get(sessionId)?.connected) return true
      await new Promise<void>(r => setTimeout(r, 100))
    }
    log.warn("wait_session_connected_timeout", { sessionId, timeoutMs })
    return false
  }

  // TODO(core re-attach replay): these arms resume (Core replays the keeper's journal) before wireAdapterEvents, so replayed events never reach broker users yet (agents/*/session.ts).
  private async resumeCodexArm(session: ResumeRow, name: string): Promise<void> {
    const { adapter } = await agents.codex.resume(this.resumeCtx(session.id), session, name)
    this.registerCodexRuntime(session.id, name, adapter)
    this.ports.resume.wireAdapterEvents(adapter, session.id)
  }

  private async resumeCursorArm(session: ResumeRow, name: string): Promise<void> {
    const { adapter } = await agents.cursor.resume(this.resumeCtx(session.id), session, name)
    this.registerCursorRuntime(session.id, adapter)
    this.ports.resume.wireAdapterEvents(adapter, session.id)
  }

  private async resumeOpenCodeArm(session: ResumeRow, name: string): Promise<void> {
    const { adapter } = await agents.opencode.resume(this.resumeCtx(session.id), session, name)
    this.registerOpenCodeRuntime(session.id, adapter)
    this.ports.resume.wireAdapterEvents(adapter, session.id)
  }

  /** The dialect's narrow view of this component (see agents/session-types.ts):
   *  effort resolution, attachment resolution, and agent-session-id persistence
   *  for ONE session. Registration + event wiring stay out — that's the state
   *  half, done by the arms after the dialect returns. */
  private resumeCtx(sessionId: string): ResumeCtx {
    return {
      sessionEffort: (s) => this.ports.resume.sessionEffort(s),
      sessionFast: (s) => this.ports.resume.sessionFast(s),
      resolveAttachment: this.ports.resume.resolveAttachment,
      persistAgentSessionId: (sid) => { this.registry.sessions.setAgentSessionId(sessionId, sid) },
    }
  }

  private async resumeGrokArm(session: ResumeRow, name: string): Promise<void> {
    const { adapter } = await agents.grok.resume(this.resumeCtx(session.id), session, name)
    this.registerGrokRuntime(session.id, adapter)
    this.ports.resume.wireAdapterEvents(adapter, session.id)
  }

  private async resumeAntigravityArm(session: ResumeRow, name: string): Promise<void> {
    const { adapter } = await agents.antigravity.resume(this.resumeCtx(session.id), session, name)
    this.registerAntigravityRuntime(session.id, adapter)
    this.ports.resume.wireAdapterEvents(adapter, session.id)
  }

  private async resumeClaudeCoreArm(session: ResumeRow, name: string): Promise<void> {
    const row = this.registry.get(session.id)
    await this.retireTmuxWindow({ id: session.id, name, core: row?.core, tmux_window_id: row?.tmux_window_id })
    const { adapter } = await agents.claude.resume!(this.resumeCtx(session.id), session, name)
    this.registerClaudeRuntime(session.id, adapter)
    this.ports.resume.wireAdapterEvents(adapter, session.id)
  }

  /** A tmux-era Claude row (core=0) may still have its interactive `claude`
   *  running in the old window. Resuming the same claude session id through
   *  Core while that process lives would put two writers on one conversation,
   *  so the window is killed first; a Core row never has one. */
  private async retireTmuxWindow(session: { id: string; name: string; core?: boolean; tmux_window_id?: string | null }): Promise<void> {
    if (session.core) return
    let wid: string | null = null
    try { wid = await this.ports.backend.runtimeTargetIdOf({ id: session.id, name: session.name, tmux_window_id: session.tmux_window_id ?? undefined }) } catch { return }
    if (!wid) return
    if (this.ports.backend.windowOwner) {
      let owner: string | null = null
      try { owner = await this.ports.backend.windowOwner(wid) } catch { owner = null }
      if (owner !== session.id) {
        // Not provably this session's window (gone, unreadable, or a reused id): never kill it.
        log.warn("claude_tmux_window_not_owned", { name: session.name, window: wid, owner })
        if (owner !== null) this.registry.sessions.setTmuxWindowId(session.id, undefined)
        return
      }
    }
    try {
      await this.ports.backend.kill(wid)
      log.info("claude_tmux_window_retired", { name: session.name, window: wid })
    } catch (err) {
      log.warn("claude_tmux_window_retire_failed", { name: session.name, window: wid, err: String(err) })
    }
  }

  /** Suspended → live (lazy, triggered by the next inbound message). */
  async resumeSuspended(session: { id: string; name: string; agent: string; workdir: string; model?: string; reasoningLevel?: string; pid?: number; agent_session_id?: string; agent_home?: string; tmux_window_id?: string | null; repo_root?: string | null; session_branch?: string | null; base_branch?: string | null; core?: boolean; account?: string | null }): Promise<boolean> {
    const { sessionBackend, tmuxSession } = this.ports.resume
    let resumedRuntimePid: number | null = null
    this.resumeFailures.delete(session.id)
    try {
      log.info("resume_suspended_begin", {
        name: session.name,
        id: session.id,
        agent: session.agent,
        status: this.registry.get(session.id)?.status,
        has_agent_session_id: !!session.agent_session_id,
      })
      await this.ports.resume.ensureSessionWorktree(session)
      if (session.agent === "claude") {
        await this.ports.resume.bind(session.id)
        const agentHome = session.agent_home || claudeSessionHome(session.name)
        await this.resumeClaudeCoreArm({ ...session, agent_home: agentHome }, session.name)
        this.registry.sessions.setCore(session.id, true)
        this.registry.sessions.setAgentHome(session.id, agentHome)
      } else if (session.agent === "codex" && session.agent_home) {
        await this.ports.resume.bind(session.id)
        await this.resumeCodexArm({ ...session, agent_home: session.agent_home }, session.name)
      } else if (session.agent === "cursor" && session.agent_home) {
        await this.resumeCursorArm({ ...session, agent_home: session.agent_home }, session.name)
      } else if (session.agent === "opencode" && session.agent_home) {
        await this.ports.resume.bind(session.id)
        await this.resumeOpenCodeArm({ ...session, agent_home: session.agent_home }, session.name)
      } else if (session.agent === AgentKind.Grok && session.agent_home) {
        await this.ports.resume.bind(session.id)
        await this.resumeGrokArm({ ...session, agent_home: session.agent_home }, session.name)
      } else if (session.agent === AgentKind.Antigravity && session.agent_home) {
        await this.ports.resume.bind(session.id)
        await this.resumeAntigravityArm({ ...session, agent_home: session.agent_home }, session.name)
      } else {
        log.warn("resume_suspended_no_path", { name: session.name, agent: session.agent })
        return false
      }
      if (await this.abandonIfGone(session.id, session.name)) return false
      this.registry.sessions.activate(session.id, resumedSessionPid(resumedRuntimePid, session.pid))
      return true
    } catch (err: any) {
      log.error("resume_suspended_failed", { name: session.name, err: String(err) })
      this.resumeFailures.set(session.id, err)
      return false
    }
  }

  /**
   * Card #75: the session was archived, killed or deleted while its agent was starting. The arm
   * registered the agent anyway; stop it and drop it, so no live agent is left on a session that is
   * gone. True when it did.
   */
  private async abandonIfGone(id: string, name: string): Promise<boolean> {
    if (this.registry.get(id)) return false
    log.info("resume_abandoned_session_gone", { name, id })
    try { await this.runtimes.get(id)?.adapter.stop() } catch (err) { log.warn("resume_abandon_stop_failed", { name, id, err: String(err) }) }
    this.deleteRuntime(id)
    return true
  }

  /**
   * Card #75: Stop came while the session was starting. What started goes back to sleep: its agent
   * stopped, its runtime dropped, the row suspended, so it wakes on its next message like any dozing session.
   */
  async putToSleep(id: string): Promise<void> {
    if (!this.registry.get(id)) return   // archived or deleted: abandonIfGone already stopped it
    try {
      await this.runtimes.get(id)?.adapter.stop()
    } finally {
      this.deleteRuntime(id)
      this.ports.cleanup.stopClaudeTailer(id)
      this.ports.agentState.clear(id)
      this.registry.sessions.suspend(id)
      log.info("session_put_back_to_sleep", { id })
    }
  }

  /** Why the last resumeSuspended of `id` failed, when it threw (the chat notice says it, e.g. an expired sign-in). */
  resumeFailure(id: string): unknown {
    return this.resumeFailures.get(id)
  }

  /** Archived → live. */
  /**
   * A live session whose workspace is still archived is invisible: the sidebar lists sessions
   * through their workspaces. Restoring a session on its own (resumeFromArchive — the Agents ▸
   * Archived fold, a tool) used to leave it like that; this brings the workspace back too and
   * announces it. True when it did.
   */
  reviveArchivedWorkspaceOf(sessionId: string): boolean {
    const row = this.registry.db.query("SELECT workspace_id FROM sessions WHERE id = ?").get(sessionId) as { workspace_id?: string | null } | null
    const wsId = row?.workspace_id
    if (!wsId) return false
    const ws = this.registry.workspaces.getById(wsId)
    if (!ws || ws.status !== "archived") return false
    this.registry.workspaces.unarchive(wsId)
    const dto = this.ports.orchestration.wsDto(wsId)
    if (dto) this.ports.getWebChannel()?.broadcastToAll({ type: "workspace_added", workspace: dto })
    log.info("workspace_revived_with_session", { session_id: sessionId, workspace_id: wsId })
    return true
  }

  async resumeFromArchive(sessionId: string): Promise<{ ok: boolean; name?: string; error?: string }> {
    const { sessionBackend, tmuxSession } = this.ports.resume
    const session = this.registry.sessions.getById(sessionId) // bypasses archived filter in registry.get()
    if (!session || session.status !== "archived") {
      return { ok: false, error: "Session not found or not archived" }
    }
    let name = session.name
    const takenRuntimeNames = session.agent === AgentKind.Claude
      ? new Set((await sessionBackend.list(tmuxSession)).map(target => target.name))
      : new Set<string>()
    const takenNames = new Set([...this.registry.takenNames(), ...takenRuntimeNames])
    // In any letter case, as the folder it becomes (ensureUnique): an exact match missed "Test" beside "test".
    name = ensureUnique(name, takenNames)

    let resumedRuntimeTargetId: string | undefined
    let resumedRuntimePid: number | null = null
    try {
      await this.ports.resume.ensureSessionWorktree(session)
      if (session.agent === "claude") {
        await this.ports.resume.bind(sessionId)
        const agentHome = session.agent_home || claudeSessionHome(name)
        await this.resumeClaudeCoreArm({ ...session, agent_home: agentHome }, name)
        this.registry.sessions.setCore(sessionId, true)
        this.registry.sessions.setAgentHome(sessionId, agentHome)
      } else if (session.agent === "codex" && session.agent_home) {
        await this.ports.resume.bind(sessionId)
        await this.resumeCodexArm({ ...session, agent_home: session.agent_home }, name)
      } else if (session.agent === "cursor" && session.agent_home) {
        await this.resumeCursorArm({ ...session, agent_home: session.agent_home }, name)
      } else if (session.agent === "opencode" && session.agent_home) {
        await this.ports.resume.bind(sessionId)
        await this.resumeOpenCodeArm({ ...session, agent_home: session.agent_home }, name)
      } else if (session.agent === AgentKind.Grok && session.agent_home) {
        await this.ports.resume.bind(sessionId)
        await this.resumeGrokArm({ ...session, agent_home: session.agent_home }, name)
      } else if (session.agent === AgentKind.Antigravity && session.agent_home) {
        await this.ports.resume.bind(sessionId)
        await this.resumeAntigravityArm({ ...session, agent_home: session.agent_home }, name)
      } else {
        return { ok: false, error: `Cannot resume agent type: ${session.agent}` }
      }

      const resumed = this.registry.resume(sessionId, name, resumedRuntimePid ?? process.pid)
      if (resumedRuntimeTargetId) this.registry.sessions.setTmuxWindowId(sessionId, resumedRuntimeTargetId)

      // Use the post-resume row (in_progress + top sort_order), not the stale archived snapshot.
      const live = resumed ?? this.registry.sessions.getById(sessionId) ?? session
      // A delegated child is restored hidden (spec §3).
      if (!live.parent_session_id) {
        this.ports.getWebChannel()?.broadcastToAll({
          type: "session_added",
          session: {
            id: sessionId,
            name: live.name,
            workdir: live.workdir,
            agent: live.agent,
            status: "active",
            repo_root: live.repo_root || undefined,
            session_branch: live.session_branch || undefined,
            finish_job: live.finish_job,
            user_status: live.user_status,
            sort_order: live.sort_order,
            draft_payload: live.draft_payload,
            // Same as main.ts sessionAddedPayload: a restored Agent must arrive as an Agent, not a worker.
            role: live.role,
            isDefault: live.is_default,
            // Its character comes back with it (clients fetch GET /agents/<id>/avatar on this hash).
            avatar: live.role === "personal_assistant" ? avatarRev(sessionId) : undefined,
          },
        })
      }

      // Its workspace comes back with it, or the restored session has nowhere to show.
      if (!live.parent_session_id) this.reviveArchivedWorkspaceOf(sessionId)
      await this.ports.orchestration.refreshTelegramMenu()
      return { ok: true, name }
    } catch (err: any) {
      log.error("resume_from_archive_failed", { name: session.name, err: String(err) })
      return { ok: false, error: String(err?.message ?? err) }
    }
  }

  /** Broker boot: re-attach or relaunch the ACTIVE Agents; every other active session is put to
   *  sleep (suspended) and wakes on its next message, unless that would lose something (wakesAtBoot).
   *  (reconcileOnStartup runs first: a tmux-era Claude row with a surviving pane stays active and is
   *  moved to Core here; one with neither pid nor pane is suspended.) Failures log and continue.
   *
   *  Sequential (one agent launch at a time, as before), but each session gets at most
   *  `bootResumeTimeoutMs`: a resume that never settles (2026-10-05: a Codex keeper lost in
   *  setup hung `core.sessions.resume` and the web port never opened) is left running in the
   *  background, logged `boot_resume_timeout`, and boot moves on. Its own ok/failed line is
   *  still logged if it settles later. */
  async resumeAtBoot(): Promise<void> {
    for (const s of this.registry.list()) {
      // Only sessions that were running: a suspended one stays asleep and resumes lazily on its
      // next message (resumeSuspended), so boot never starts agents nobody is using.
      if (s.status === "suspended") continue
      // A draft has no conversation yet; its agent starts when it is first sent.
      if (s.user_status === "draft") continue
      // Ahmet, 2026-11-05: "on boot we should only resume the agents, that's it." (A reboot brought
      // back 132 sessions at ~230 MB each.) Asleep is the state every door wakes before it delivers.
      if (!(await this.wakesAtBoot(s))) {
        this.registry.sessions.suspend(s.id)
        log.info("session_suspended", { id: s.id, name: s.name, reason: "boot_not_agent" })
        continue
      }
      const work = this.resumeOneAtBoot(s).finally(() => { this.bootResumes.delete(s.id) })
      this.bootResumes.set(s.id, work)
      let timer: ReturnType<typeof setTimeout> | undefined
      const timedOut = await Promise.race([
        work.then(() => false),
        new Promise<boolean>((resolve) => { timer = setTimeout(() => resolve(true), this.bootResumeTimeoutMs) }),
      ])
      clearTimeout(timer)
      if (timedOut) log.warn("boot_resume_timeout", { name: s.name, agent: s.agent, timeout_ms: this.bootResumeTimeoutMs })
    }
  }

  /** An Agent always. Any other session only when leaving it asleep would lose what runs without a
   *  message: its agent still runs under its keeper (the broker crashed or was killed: re-attaching
   *  starts no process, and its crons, /loop and background tasks go on), or its CLI keeps scheduled
   *  tasks on disk that only fire while the session is open. A probe that fails resumes it, as before. */
  private async wakesAtBoot(s: Session): Promise<boolean> {
    if (s.role === "personal_assistant") return true
    try {
      if (await this.ports.resume.agentRunning(s)) {
        log.info("boot_resume_worker", { name: s.name, reason: "agent_running" })
        return true
      }
      if (this.ports.resume.hasScheduledTasks(s)) {
        log.info("boot_resume_worker", { name: s.name, reason: "scheduled_tasks" })
        return true
      }
      return false
    } catch (err) {
      log.warn("boot_resume_worker", { name: s.name, reason: "probe_failed", err: String(err) })
      return true
    }
  }

  /** One session of resumeAtBoot. Never rejects: every outcome is logged here. */
  private async resumeOneAtBoot(s: ReturnType<Registry["list"]>[number]): Promise<void> {
    if (s.agent === "claude") {
      const agentHome = s.agent_home || claudeSessionHome(s.name)
      try {
        if (s.agent_session_id) {
          await this.resumeClaudeCoreArm({ ...s, agent_home: agentHome }, s.name)
        } else {
          await this.resumeClaudeCoreArm({ ...s, agent_home: agentHome, agent_session_id: undefined }, s.name)
        }
        this.registry.sessions.setCore(s.id, true)
        this.registry.sessions.setAgentHome(s.id, agentHome)
        if (s.status === "suspended") this.registry.sessions.activate(s.id, 0)
        log.info("claude_core_resume_ok", { name: s.name, session_id: s.agent_session_id ?? "(fresh)" })
      } catch (err: any) {
        log.warn("claude_core_resume_failed", { name: s.name, err: String(err) })
      }
    } else if (s.agent === "codex") {
      // No thread yet (born asleep, card #75) is a fresh start, as for the other kinds.
      if (!s.agent_home) {
        log.warn("codex_resume_skip", { name: s.name, reason: "missing agent_home" })
        return
      }
      try {
        await this.resumeCodexArm({ ...s, agent_home: s.agent_home }, s.name)
        if (s.status === "suspended") this.registry.sessions.activate(s.id, process.pid)
        log.info("codex_resume_ok", { name: s.name, thread: s.agent_session_id ?? "(fresh)" })
      } catch (err: any) {
        log.warn("codex_resume_failed", { name: s.name, err: String(err) })
      }
    } else if (s.agent === "cursor") {
      // Cursor sessions are per-turn — no persistent process. The adapter
      // just needs agent_home (config + auth dir). agent_session_id may be
      // absent if the session never received a first message yet; that's OK —
      // initialSessionId=undefined means the first turn starts fresh.
      if (!s.agent_home) {
        log.warn("cursor_resume_skip", { name: s.name, reason: "missing agent_home" })
        return
      }
      try {
        await this.resumeCursorArm({ ...s, agent_home: s.agent_home }, s.name)
        if (s.status === "suspended") this.registry.sessions.activate(s.id, process.pid)
        log.info("cursor_resume_ready", { name: s.name, session_id: s.agent_session_id ?? "(first turn pending)" })
      } catch (err: any) {
        log.warn("cursor_resume_failed", { name: s.name, err: String(err) })
      }
    } else if (s.agent === "opencode") {
      // opencode's worker (in-process adapter + broker-child `opencode serve`)
      // dies with the broker; without this respawn the row survives but the
      // runtime is empty → inbound hits adapter_not_ready and never replies.
      if (!s.agent_home) {
        log.warn("opencode_resume_skip", { name: s.name, reason: "missing agent_home" })
        return
      }
      try {
        await this.resumeOpenCodeArm({ ...s, agent_home: s.agent_home }, s.name)
        if (s.status === "suspended") this.registry.sessions.activate(s.id, process.pid)
        log.info("opencode_resume_ok", { name: s.name, session_id: s.agent_session_id ?? "(fresh)" })
      } catch (err: any) {
        log.warn("opencode_resume_failed", { name: s.name, err: String(err) })
      }
    } else if (s.agent === AgentKind.Grok) {
      // grok's worker (in-process adapter + `grok agent stdio` child) dies with
      // the broker; same rationale as opencode. agent_home holds the private
      // ~/.grok (config + credential path) the child needs.
      if (!s.agent_home) {
        log.warn("grok_resume_skip", { name: s.name, reason: "missing agent_home" })
        return
      }
      try {
        await this.resumeGrokArm({ ...s, agent_home: s.agent_home }, s.name)
        if (s.status === "suspended") this.registry.sessions.activate(s.id, process.pid)
        log.info("grok_resume_ok", { name: s.name, session_id: s.agent_session_id ?? "(fresh)" })
      } catch (err: any) {
        log.warn("grok_resume_failed", { name: s.name, err: String(err) })
      }
    } else if (s.agent === AgentKind.Antigravity) {
      // Same as grok: the in-process adapter + agy child die with the broker. agent_home holds
      // the session's shadow HOME (refreshed by the host prepare hook on resume).
      if (!s.agent_home) {
        log.warn("antigravity_resume_skip", { name: s.name, reason: "missing agent_home" })
        return
      }
      try {
        await this.resumeAntigravityArm({ ...s, agent_home: s.agent_home }, s.name)
        if (s.status === "suspended") this.registry.sessions.activate(s.id, process.pid)
        log.info("antigravity_resume_ok", { name: s.name, session_id: s.agent_session_id ?? "(fresh)" })
      } catch (err: any) {
        log.warn("antigravity_resume_failed", { name: s.name, err: String(err) })
      }
    }
  }
}

/** Longer than any healthy launch (Codex: `codex debug models` 15 s + keeper connect + setup
 *  30 s + failed-start cleanup is about a minute), short enough that boot cannot stall. */
export const BOOT_RESUME_TIMEOUT_MS = 90_000

export function bootResumeTimeoutMs(env: string | undefined): number {
  const value = Number(env)
  return Number.isSafeInteger(value) && value > 0 ? value : BOOT_RESUME_TIMEOUT_MS
}

// ---- socket-op argument parsing (moved with the handlers from main.ts) ----

function stringArg(args: Record<string, unknown>, key: string): string {
  const value = args[key]
  if (typeof value !== "string") throw new Error(`${key} must be a string`)
  return value
}

function optionalStringArg(args: Record<string, unknown>, key: string): string | undefined {
  const value = args[key]
  if (value === undefined) return undefined
  if (typeof value !== "string") throw new Error(`${key} must be a string`)
  return value
}

function optionalStringArrayArg(args: Record<string, unknown>, key: string): string[] | undefined {
  const value = args[key]
  if (value === undefined) return undefined
  if (!Array.isArray(value) || !value.every((item) => typeof item === "string")) {
    throw new Error(`${key} must be an array of strings`)
  }
  return value
}

function optionalFormatArg(args: Record<string, unknown>, key: string): "text" | "markdownv2" | undefined {
  const value = args[key]
  if (value === undefined) return undefined
  if (value === "text" || value === "markdownv2") return value
  throw new Error(`${key} must be text or markdownv2`)
}

function optionalNumberArg(args: Record<string, unknown>, key: string): number | undefined {
  const value = args[key]
  if (value === undefined) return undefined
  if (typeof value !== "number") throw new Error(`${key} must be a number`)
  return value
}

function optionalBooleanArg(args: Record<string, unknown>, key: string): boolean | undefined {
  const value = args[key]
  if (value === undefined) return undefined
  if (typeof value !== "boolean") throw new Error(`${key} must be a boolean`)
  return value
}

function optionalProviderArg(args: Record<string, unknown>, key: string): ProviderName | undefined {
  const value = optionalStringArg(args, key)
  if (value === undefined || value === "linux-xvfb" || value === "macos-screen" || value === "scrcpy") return value
  throw new Error(`${key} must be a known display provider`)
}

/** council / council_add: the members to start, each checked like the old inline loop (letters follow the order). */
function councilMembersArg(raw: unknown, choices: AgentChoices): { list: Array<{ agent: AgentKind; model?: string; effort?: string; access: string }> } | { error: string } {
  if (!Array.isArray(raw) || raw.length === 0) return { error: "members must be a non-empty array" }
  const list: Array<{ agent: AgentKind; model?: string; effort?: string; access: string }> = []
  for (const [i, m] of raw.entries()) {
    const who = `member ${letterAt(i)}`
    const entry = (m && typeof m === "object" ? m : {}) as Record<string, unknown>
    if (!isAgentKind(entry.agent)) return { error: `${who}: unknown agent kind: ${String(entry.agent)}` }
    const access = typeof entry.access === "string" ? entry.access : ""
    if (!isUnattendedMode(entry.agent, access)) return { error: `${who}: access must be one of ${unattendedModesFor(entry.agent).map((x) => x.id).join(", ")} for ${entry.agent} (a hidden session can't wait for a person to approve)` }
    const badEffort = effortError(choices, entry.agent, optionalStringArg(entry, "effort"))
    if (badEffort) return { error: `${who}: ${badEffort}` }
    list.push({ agent: entry.agent, model: optionalStringArg(entry, "model"), effort: optionalStringArg(entry, "effort"), access })
  }
  return { list }
}

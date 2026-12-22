import { cleanKeys } from "../../core/push/clear"
import type { Channel, ChannelCapabilities, InboundAttachment, InboundMessage, OutboundAction, OutboundContext, OutboundResult } from "../channel"
import { checkAvatar, readAvatar, writeAvatar } from "../../core/agents/avatar"
import { DeviceStore, DEVICE_NAME_MAX } from "./device-store"
import { timingSafeEqual } from "node:crypto"
import { LiveReplies, type LiveKind, type LiveSocket } from "./live-replies"
import { watchRowExtras } from "./watch-session-row"
import { serveStatic } from "./static-serve"
import { makeLogger } from "../../shared/log"
import { FrameStats, LoopLag, lapTimer, perfPath, type PerfLog } from "../../core/perf/perf-log"
import { home } from "../../shared/home"
import { MUX_HOME, isMuxInternalPath } from "../../shared/paths"
import { existsSync, writeFileSync, mkdirSync, rmSync, realpathSync } from "fs"
import { tmpdir } from "os"
import { basename, dirname, join, resolve, sep } from "path"
import { gitAsync } from "../../core/git/exec"
import { CardSendGuard } from "../../core/show-html/card-send"
import { kindFromMime, type AttachmentKind } from "../../core/files/kinds"
import { PayloadTooLargeError, EmptyUploadError, OffsetConflictError, UploadOverflowError, UploadNotFoundError } from "../../core/files/store"
import { buildProxyPublicUrl, extractSubdomain, handleProxyRequest, matchProxyPath, parseCookie, portFromSlug } from "./proxy"
import { deviceViaId, handleAppletRequest, matchAppletPath, type AppletCaller } from "./applet-route"
import { handleAppletApi } from "./applet-api"
import { isOwnerOnly } from "../../core/applets/manifest"
import { AUTH_COOKIE, PREVIEW_COOKIE, authToken, authedViaBearer, bearerToken, buildAuthCookie, buildClearCookie, crossSiteRefusal, previewCookieSpec, previewCookieToken, sameOriginOk } from "./cookies"
import { browserStateError } from "../../core/workspace/browser-state"
import { BrowserRelay } from "./browser-relay"

const isEmptyObject = (v: unknown): boolean => typeof v === "object" && v !== null && !Array.isArray(v) && Object.keys(v).length === 0
import { FileSystemService } from "../../core/fs/file-system-service"
import { toFsError } from "../../core/fs/errors"
import { WorkdirFs } from "../../core/fs/legacy"
import { UnsupportedAudioError } from "../../core/transcription/wav"
import { computeWorkdirDiff, listRepoRefs } from "../../core/editor/workdir-diff"
import { listChanges, readBaseBlob, discoverReposCached } from "../../core/editor/changes"
import { safeRepoPath, setStaged } from "../../core/git/stage"
import { discard } from "../../core/git/discard"
import { commit as gitCommit, uncommit as gitUncommit } from "../../core/git/commit"
import { abortMerge, getLatest, resolveConflict, undoLatest } from "../../core/git/latest"
import { createRef, history, revert } from "../../core/git/history"
import { reanchor } from "../../core/review/anchor"
import { formatInstantComment, matchingStep, toWalkthroughDto } from "../../core/walkthrough/author"
import { LspConnection } from "../../core/lsp/bridge"
import { encodeTouch, encodeKey, encodeText, TouchAction } from "../../core/display/scrcpy/control"
import { redactAppConfig } from "../../core/settings/app-config"
import { pairJsonResponse, pairingRefusal } from "./pair-json"
import { parseClientInfo, featureForRequest, featureForUpgrade, featureNeedsBody, type FeatureContext, type FeatureUse } from "../../core/telemetry/sanitize"
import { parseTelemetryBody, type TelemetryState } from "../../core/telemetry/config"
import type { EventName, Surface } from "../../core/telemetry/events"
import { buildHostBody } from "./host-route"
import { TickGap } from "../../core/power/wake"
import type { KeepAwakeState } from "../../core/power/keep-awake"
import type { KeepAwakeSettings } from "../../core/settings/keep-awake-config"
import { parseKeepAwakeBody } from "../../core/settings/keep-awake-config"
import { normalizeExistingWorkdir, uniqueKnownWorkdirs } from "../../core/session-manager/workdir-paths"
import { isImportableAgent, type ImportableAgent, type ImportableDto, type ImportResult } from "../../core/import/service"
import { parseSessionSource, SourceRefused } from "../../core/session-manager/born-asleep"
import { parsePatch } from "../../core/push/notification-prefs"
import { branchPrefixSetting, launcherPrefs, OWNER, searchEngineSetting, setBranchPrefixSetting, setLauncherPrefs, setSearchEngineSetting, type UserPrefs, type WorkIn } from "../../core/settings/user-prefs"
import { worktreesRoot } from "../../core/worktree/manager"

import { getRepoInfo } from "../../core/git/repo-info"
import { remoteStatus, fetchRemote, publishBranch, pushBranch, pullBranch } from "../../core/git/remote"
import { branchList, folderState, liveBranch, realPath, repoToplevel, samePath, switchBranch, type BranchOwner, type OpenIn, type SwitchResult } from "../../core/git/branches"
import { addRemote, checkLog, createPr, listOpenPrs, markReady, prBase, prDefaultTarget, prPreflight, publishNew, readPr, readPrByNumber, type PrBase, type PrRead } from "../../core/git/forge"
import { prInput, writePrText, type PrTextWriter } from "../../core/git/pr-text"
import type { AgentKind } from "../../core/agents/types"
import { AGENT_KINDS, isAgentKind } from "../../shared/agents"
import { isPermissionMode, permissionCatalog } from "../../core/agents/permission-modes"
import type { SlashCommand } from "../../core/slash-commands/types"
import type { UpdateChecker } from "../../core/update/checker"
import { detectUpdateMode } from "../../core/update/mode"
import { resolveAndApply, restartService } from "../../core/update/apply"
import { type HostRequirements, type InstallGitResponse } from "../../core/git/requirement"
import { BUILD_COMMIT, BUILD_VERSION } from "../../shared/build-info"
import { workspaceScope, parseScope } from "../../core/workspace/scope"
import {
  TerminalFrameLane,
  decodeClientControl,
  decodeReplyPayload,
  dimension,
  parseTerminalRevision,
} from "./terminal-protocol"
import { ProjectConflictError, ProjectNotFoundError } from "../../core/project/service"
import { PROJECT_IMAGE_MAX_BYTES } from "../../core/project/images"
import { auditPushTargets } from "../../core/push/audit"
import { PushRegistrationWatch } from "../../core/push/registration-watch"
import { paths } from "@supermux/platform"
import { CHANNELS_HOOK_PREFIX, matchChannelsHook } from "./channels-hook"

const VALID_KINDS: AttachmentKind[] = ["photo", "document", "voice", "audio", "video", "video_note"]

// Browser KeyboardEvent.key -> Android keycode (subset relevant for control).
const SCRCPY_KEYCODES: Record<string, number> = {
  Enter: 66,
  Backspace: 67,
  Tab: 61,
  ArrowUp: 19,
  ArrowDown: 20,
  ArrowLeft: 21,
  ArrowRight: 22,
  Escape: 111,
}

const log = makeLogger("channels/web")

const RATE_LIMIT_WINDOW_MS = 5 * 60_000
const RATE_LIMIT_MAX = 16

// Bun.serve's socket idle timeout (seconds): the connection is dropped if it goes quiet — no
// bytes sent OR received — for this long. This is an IDLE timeout, not a deadline on the
// whole request: a handler may run far longer than this as long as it keeps the socket from
// going silent for this many consecutive seconds (it doesn't here — the response is written
// once, atomically, at the end). Bun's default is 10s, which is why routes slower than that
// used to get "Empty reply from server" while the broker stayed healthy:
//  - GET /worktrees over a large ~/.mux/worktrees root (tens of thousands of folders): ~15-35s
//  - GET /repos?fetch=1 (a real network `git fetch`): up to a 15s budget
// 255 is Bun's own hard maximum for this option (0 would disable it, which risks a socket
// held open forever by a client that never closes). Client-side fetch timeouts (2min list,
// 10min delete) are meaningless while the SERVER drops the connection first, so this must be
// raised too. See src/channels/web/serve-idle-timeout.test.ts.
export const SERVE_IDLE_TIMEOUT_SECONDS = 255

/** What a proxied WebSocket may send before its upstream socket has opened: past either bound the client is closed with 1009. */
export const PROXY_WS_PENDING_MAX_BYTES = 1024 * 1024
export const PROXY_WS_PENDING_MAX_MESSAGES = 256

// Only a proxy we actually sit behind may name the peer for us. The relay tunnel and the nginx
// exposure recipe both forward from loopback and set X-Forwarded-For; anyone else reaching
// the port directly is quoting a header they invented. Trusting it from every caller let a
// brute-forcer mint a fresh rate-limit bucket per guess just by varying one header.
//
// Loopback is the default trust set because that is where the relay tunnel/nginx forward from. It does
// mean a LOCAL process can still spoof the header — which is acceptable: anything running
// as this user can simply read the device token out of the state dir, so the limiter was
// never a boundary against it. The boundary that matters is remote traffic, which arrives
// either directly (peer IP, header ignored) or via the proxy (bucketed per real client).
const LOOPBACK_PEERS = new Set(["127.0.0.1", "::1", "::ffff:127.0.0.1"])
export const DEFAULT_TRUSTED_PROXY_PEERS = [...LOOPBACK_PEERS]

// Resolved once per request at the single entry point, where Bun's `server` — and so the
// real socket peer — is in scope. Without a peer fallback every direct client (the native
// macOS app included) shared one "unknown" bucket, so any one client's auth failures
// throttled every other client on the host.
const rateLimitBucket = new WeakMap<Request, string>()

// Set per request in classifyPeer: a loopback socket peer with NO proxy-declared client AND a
// loopback Host header (a DNS-rebinding page reaches us from loopback but carries its own domain).
// The relay tunnel and nginx forward from loopback but always add X-Forwarded-For, so relay traffic
// never counts as local.
const directLoopback = new WeakMap<Request, boolean>()
/** The /ws heartbeat; a socket with no pong for 60 s is closed. */
const HEARTBEAT_MS = 30_000
/** Card #54 tracing: how often the event-loop lag probe ticks, and how often frame stats are written. */
const PERF_LAG_TICK_MS = 500
const PERF_STATS_MS = 60_000
/** Close code that asks a client to reconnect and resubscribe (a fresh snapshot), e.g. after a wake. */
export const WS_CLOSE_RESYNC = 4000
const LOOPBACK_HOSTS = new Set(["127.0.0.1", "localhost", "[::1]", "::1"])

function clientIp(req: Request): string {
  return rateLimitBucket.get(req) ?? "unknown"
}

/** An app-minted message id (`web-<uuid>`): the broker logs and dedupes the message under it. Anything else is ignored. */
function clientMessageIdOf(value: unknown): string | undefined {
  return typeof value === "string" && /^web-[A-Za-z0-9._:-]{1,120}$/.test(value) ? value : undefined
}

/** #104: the send a card refusal answers, as the app named it, for the error frame. */
function cardSendId(value: unknown): { client_message_id?: string } {
  const id = clientMessageIdOf(value)
  return id ? { client_message_id: id } : {}
}

// Auth-failure rate-limit state is now per-WebChannel-instance (see the
// `authFailures` field on the class), so there is no process-global bucket to
// clear. Kept as an exported no-op for tests that build a fresh channel per
// case — each new instance already starts with an empty bucket.
export function __resetAuthFailures(): void {}

/** `scheme://host` of the request itself, from its Host header (undefined when absent). */
/**
 * The base previews are served on, which their links (GET /proxies/by-port) and the preview cookie both use, so a Browser
 * tab's cookie is for the host its pages load from: the relay's (named proxies' links), else MUX_WEB_PUBLIC_URL, else the
 * host the request reached (#105: with no public URL the cookie had no host, and /p/<port>/ asked to pair).
 */
function previewLinksBase(o: { proxyLinksBaseUrl?: () => string | undefined; publicUrl?: string }, req: Request): string | undefined {
  return o.proxyLinksBaseUrl?.() ?? o.publicUrl ?? hostOrigin(req)
}

function hostOrigin(req: Request): string | undefined {
  const host = req.headers.get("host")
  if (!host) return undefined
  const proto = req.headers.get("x-forwarded-proto") ?? new URL(req.url).protocol.replace(":", "")
  return `${proto}://${host}`
}

/** Largest body PUT /fs/write accepts (the editor reads at most 1 MB). */
const FS_WRITE_MAX_BYTES = 8 * 1024 * 1024

/** #72: the project's own folder name (a chat's copy lives in a uuid folder; the repo's common dir is the project's .git). */
async function projectFolderName(workdir: string): Promise<string> {
  const common = await gitAsync(workdir, ["rev-parse", "--path-format=absolute", "--git-common-dir"]).catch(() => "")
  return common ? basename(dirname(common)) : basename(workdir)
}

/** How long a read PR/MR is reused (#72): the pane polls while open; gh / glab calls take a second or two. */
const PR_CACHE_MS = 15_000
const API_PREFIXES = ["/api", "/ports", "/sessions", "/archived-sessions", "/archived-workspaces", "/projects", "/project-catalog", "/paths", "/commands", "/devices", "/pair.json", "/pair", "/me", "/logout", "/ws", "/files", "/upload", "/push", "/usage", "/proxies", "/fs", "/displays", "/settings", "/config", "/agents", "/accounts", "/opencode", "/client-logs", "/debug", "/models", "/reasoning-levels", "/system", "/repos", "/forge", "/host", "/transcribe", "/speak", "/workspaces", "/views", "/worktrees", "/search", "/html", "/applets", "/notifications", "/channels"]
const MAX_CLIENT_LOG_RING = 800
// randomUUID() shape: version 4, RFC 4122 variant. A client-minted view id must
// match what the store would have generated itself — it ends up in layout trees
// and in URLs, so anything looser is a foothold for an arbitrary string.
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i

// Vue routes and REST APIs share several top-level paths (/settings, /devices,
// /usage, /proxies, /displays). API_PREFIXES keeps fetch() from those prefixes
// from being swallowed by the SPA shell — but a browser document navigation
// (refresh, open-in-new-tab, PWA relaunch) must still get index.html so
// vue-router can mount. Sec-Fetch-Dest: document is the modern signal; Accept:
// text/html covers older/non-browser clients that still mean "HTML page".
// XHR/fetch default to Accept: */* and Sec-Fetch-Dest: empty, so they keep
// hitting the JSON handlers.
export function isDocumentNavigation(req: Request): boolean {
  const dest = req.headers.get("sec-fetch-dest")
  if (dest === "document") return true
  if (dest != null && dest !== "") return false
  const accept = req.headers.get("accept") ?? ""
  return accept.includes("text/html")
}

// A few GETs must be answered by the server even when the browser asks for a
// document, because their whole job is a redirect + Set-Cookie that the SPA
// cannot perform. `/pair?t=…` is the pairing link a QR scan opens: the handler
// verifies the token, sets the HttpOnly auth cookie and 302s to "/". Serving the
// SPA shell there instead silently downgrades every pairing link to the manual
// paste screen — the device never gets a cookie.
//
// Bare `/pair` (no token) IS a real SPA route (the paste-a-URL screen), so only
// the token-carrying form is excluded.
export function isServerHandledDocumentGet(path: string, url: URL): boolean {
  return path === "/pair" && !!url.searchParams.get("t")
}

export function isApiPath(path: string): boolean {
  return API_PREFIXES.some((p) => path === p || path.startsWith(p + "/"))
}

export type StoredClientLogEntry = {
  ts: number
  category: string
  event: string
  data?: Record<string, unknown>
  device: string
  serverTs: number
  meta?: Record<string, unknown>
}
const MUTATING_METHODS = new Set(["POST", "PUT", "DELETE", "PATCH"])

// Pause feeding a terminal viewer's output once this many bytes are queued on
// its socket; resume on the websocket `drain`. Bounds the broker's per-viewer
// send-buffer memory and how far a slow client falls behind. NB: getBufferedAmount
// reports POST-compression (permessage-deflate) wire bytes — terminal streams
// deflate ~5-10x, so 256KB here is several MB of logical redraws: a generous bound
// that won't trip on burst repaints. Tune via the perf measurement.
const TERMINAL_BP_HIGH_WATER = 256 * 1024

/** A websocket binary payload as bytes, without copying a Buffer. */
function toBytes(msg: Buffer | ArrayBuffer): Uint8Array {
  return msg instanceof ArrayBuffer
    ? new Uint8Array(msg)
    : new Uint8Array(msg.buffer, msg.byteOffset, msg.byteLength)
}

function makeDeferred(): { promise: Promise<void>; resolve: () => void } {
  let resolve!: () => void
  const promise = new Promise<void>((r) => { resolve = r })
  return { promise, resolve }
}

/**
 * One terminal SOCKET's viewer identity, and its protocol epoch.
 *
 * A device is not a viewer: one browser can hold two tabs on the same terminal,
 * and until each connection carried its own id they shared a slot in
 * `TerminalManager` — the second attach detached the first tab's backend viewer
 * behind its back, and the first tab's eventual close then took the second
 * tab's live viewer down with it. One id per connection, and neither tab can
 * reach the other's viewer.
 */
function newTerminalViewerId(): string {
  return `c${Date.now().toString(36)}${Math.random().toString(36).slice(2, 8)}`
}

type WSData = { deviceName: string; openedAt: number; surface?: Surface; lastPongAt?: number; terminal?: true; terminalKind?: "scratch" | "agent"; terminalSession?: string; terminalId?: string; terminalViewerId?: string; terminalAgentTarget?: string; terminalIntent?: import("../../core/terminal/manager").TerminalAttachIntent; terminalRevision?: 1 | 2; terminalRevisionError?: string; _termLane?: TerminalFrameLane; display?: true; scrcpy?: true; displayStreamId?: string; dictation?: { id: string; sessionId?: string }; _dictation?: ReturnType<NonNullable<WebChannelOpts["openDictationStream"]>>; _termDrain?: { promise: Promise<void>; resolve: () => void }; perfTrace?: string }

/** #144: GET /sessions/:id/context. */
export interface SessionContextReport {
  context?: { used: number; size: number }
  breakdown?: import("../../../packages/supermux-core/src/types.js").ContextBreakdown
  /** Tools this chat called (main thread), most first; a Skill call as `Skill:<skill>`. Since the broker started. */
  used: Array<{ name: string; count: number }>
}

export interface SessionSnapshot {
  id?: string
  name: string
  workdir: string
  mute: boolean
  connected: boolean
  agent: AgentKind
  /** Broker-derived behavior flags (core/agents/capabilities.ts) so clients do
   *  not branch on `agent` for behavior. Optional only for old fixtures —
   *  main.ts always sends it. */
  capabilities?: import("../../core/agents/capabilities").SessionCapabilities
  role?: "personal_assistant" | "worker"
  isDefault?: boolean
  /** An Agent's avatar content hash (FORMAT.md); fetch GET /agents/<id>/avatar when it changes. */
  avatar?: string
  model?: string
  permissionMode?: string
  /** How full the agent's context window is (#144), when the agent reports it. */
  context?: { used: number; size: number }
  session_branch?: string
  repo_root?: string
  /** #152: where its work comes from (new | existing | pr | local | reuse), its pull / merge request, and where pushes go. */
  source?: string
  pr?: { forge: "github" | "gitlab"; number: number; url: string }
  push_remote?: string
  git?: import("../../core/worktree/lite-status").GitLiteStatus
  finish_job?: import("../../core/worktree/finish-job").FinishJob
}

export interface ArchivedSessionSnapshot {
  id: string
  name: string
  workdir: string
  agent: AgentKind
  model?: string
  killed_at?: string
  repo_root?: string
  /** "personal_assistant" for an archived Agent (the sidebar's Agents ▸ Archived fold). */
  role?: "personal_assistant" | "worker"
  /** An archived Agent's avatar content hash (GET /agents/<id>/avatar). */
  avatar?: string
}

/** Accounts over HTTP (GET/POST /accounts, /accounts/login…, POST /sessions/:id/account,
 *  GET/PUT /settings/accounts). Broadcasts: accounts_changed, account_login_state, session_state. */
export interface WebAccountsApi {
  list(agent?: string): Promise<unknown[]>
  add(body: Record<string, unknown>): Promise<unknown>
  remove(id: string, options: { deleteHome?: boolean }): Promise<void>
  /** What removing the account would do: how many chats move, and to which account (#106). */
  removalPlan(id: string): Promise<unknown>
  /** Debug (#106): mark a login signed out, as a refused sign-in does; false when there is no such account. */
  markExpired?(id: string): Promise<boolean>
  startLogin(body: Record<string, unknown>): unknown
  loginState(loginId: string): unknown | undefined
  submitCode(loginId: string, code: string): void
  cancelLogin(loginId: string): void
  setSessionAccount(sessionId: string, account: string): Promise<unknown>
  /** #92: drop the session's wait for a limit reset; false when it had none. */
  cancelLimitWait?(sessionId: string): boolean
  /** #92: resume a waiting session now; false when it had no wait. */
  resumeLimitWait?(sessionId: string): Promise<boolean>
  /** #92 demo: a real wait on the session, resuming in `minutes`; false when there is no such session. */
  forceLimitWait?(sessionId: string, minutes: number): boolean
  getSettings(): { autoSwitch: boolean; autoResume?: boolean; compactBeforeWait?: boolean }
  setSettings(patch: Record<string, unknown>): { autoSwitch: boolean; autoResume?: boolean; compactBeforeWait?: boolean }
}

export interface WebChannelOpts {
  port: number
  devicesFile: string
  /** Peers allowed to declare the real client via X-Forwarded-For / CF-Connecting-IP.
   *  Defaults to loopback (where the relay tunnel/nginx forward from). See DEFAULT_TRUSTED_PROXY_PEERS. */
  trustedProxyPeers?: string[]
  publicUrl: string
  staticDir?: string
  staticEmbedded?: Record<string, string>
  getSessionsSnapshot: () => SessionSnapshot[]
  /** #72: the agent writing a PR's title and description (agent-rpc "pr_text"); without it, the commits' subjects. */
  writePrText?: PrTextWriter
  /** Newest `limit` entries (the store's default when omitted), oldest first. */
  getSessionLog: (name: string, limit?: number) => unknown[]
  /**
   * Fill in what a log's attachments say about their files (displayed size, a clip's length, a
   * phone's poster) before the log goes out — reading, once, the header of any older file that was
   * stored before those existed. In place. Absent in tests that do not care.
   */
  enrichAttachments?: (entries: unknown[]) => Promise<void>
  getSessionActivity?: (name: string) => unknown[]
  /**
   * #144: a session's context window: the live numbers, what fills it (asked of the agent when it can say) and the
   * tools this chat used. Undefined for an unknown session.
   */
  getSessionContext?: (id: string) => Promise<SessionContextReport | undefined>
  /** #144 Compact: queued like a message; the note is kept only where the agent takes one. */
  compactSession?: (id: string, note: string | undefined, actor: import("../../core/session-manager/messages").CompactionActor) => Promise<{ ok: true } | { ok: false; status: number; error: string }>
  getSessionBgTasks?: (name: string) => unknown[]
  /** Latest view of each subagent of a session (snapshot `subagents`; live `subagent_update`). */
  getSessionSubagents?: (id: string) => unknown[]
  /** The councils a session called (snapshot `councils`; live `council_update`). */
  getSessionCouncils?: (id: string) => unknown[]
  /** POST /councils/:id/end: the user's Stop council (design 2026-10-31 §3). */
  endCouncil?: (councilId: string) => Promise<{ ok: true } | { ok: false; status: number; error: string }>
  /** POST /sessions/:id/subagents/:subagentId/message and …/stop. */
  messageSubagent?: (sessionId: string, subagentId: string, text: string) => Promise<{ ok: true; via?: "direct" | "relay" } | { ok: false; status: number; error: string }>
  stopSubagent?: (sessionId: string, subagentId: string) => Promise<{ ok: true } | { ok: false; status: number; error: string }>
  setMute: (name: string, muted: boolean) => void
  onSendFromWeb: (msg: InboundMessage) => void
  fileStore?: import("../../core/files/store").FileStore
  /** show_html pages (#104) for GET /html/<id>. */
  htmlPages?: { read(id: string): string | undefined }
  /** The html card with this id in the session's log, for a `send` frame from a card. */
  findCard?: (session: string, cardId: string) => { title: string } | undefined
  pushStore?: import("../../core/push/subscriptions").PushSubscriptionStore
  deviceTokenStore?: import("../../core/push/device-tokens").DevicePushTokenStore
  vapidPublicKey?: string
  viewingTracker?: import("../../core/push/viewing-tracker").ViewingTracker
  getReads?: () => Record<string, string>          // sessionId -> last_read_at (snapshot)
  getDrafts?: () => Record<string, string>         // sessionId -> draft text (snapshot)
  setDraft?: (sessionId: string, text: string | null) => void
  markRead?: (sessionId: string) => void           // advance read + broadcast session_read
  /** #190: notifications [device] saw (tapped, swiped away): they come off every other device. */
  notificationsSeen?: (device: string, keys: string[]) => void
  /** #190: the clears [device] missed while away, sent right after its snapshot (and forgotten). */
  takeNotificationClears?: (device: string) => string[]
  getModels?: (agent: AgentKind) => { id: string; displayName: string }[]
  refreshModels?: (agent: AgentKind) => Promise<void>
  switchModel?: (sessionName: string, model: string, applyNow?: boolean) => Promise<{ ok: true; status: "applied" | "queued" } | { ok: false; error: string }>
  getSessionReasoningLevels?: (id: string) => { agent: string; current?: string; levels: { id: string; description?: string }[]; visible: boolean } | undefined
  // Session-less reasoning levels for the New Session launcher (no session id yet):
  // resolves the levels an agent+model offers before spawn. Codex's are per-model.
  getReasoningLevels?: (agent: AgentKind, model?: string) => { agent: string; levels: { id: string; description?: string }[]; visible: boolean }
  /** GET /agents/models — every installed agent's models + reasoning in one answer (see core/models/agent-models). */
  getAgentModels?: () => { agents: import("../../core/models/agent-models").AgentModelsEntry[] }
  switchReasoningLevel?: (id: string, level: string, applyNow?: boolean) => Promise<{ ok: true; status: "applied" | "queued" } | { ok: false; error: string }>
  switchFastMode?: (id: string, fastMode: boolean) => Promise<{ ok: true; status: "applied" | "queued" } | { ok: false; error: string }>
  switchPermissionMode?: (id: string, mode: string) => Promise<{ ok: true; status: "applied"; applied?: "now" | "next-turn" } | { ok: false; error: string }>
  getSessionRequests?: (id: string) => unknown[]
  /** [who].by: the answering device's name (#143: request_closed says who answered; a user, once there are users). */
  respondRequest?: (sessionId: string, requestId: string, answer: unknown, who?: { by: string }) => Promise<{ ok: true } | { ok: false; error: string }>
  /** #79 Channels: everything under /channels (src/core/channels/routes.ts); the caller is an authenticated device. */
  channelsRoute?: (req: Request, path: string, method: string, device: string) => Promise<Response | null>
  /** #167: whether a session already has this inbound (channel, client message id), so a retried share is accepted once. */
  hasInboundMessage?: (sessionId: string, chatId: string, messageId: string) => boolean
  getSessionAgent?: (name: string) => { agent: AgentKind; model?: string; reasoningLevel?: string } | undefined
  interruptSession?: (id: string) => Promise<{ ok: boolean; reason?: string }>
  finishSession?: (id: string, req: { action: "merge"|"pr"|"keep"|"discard"; commitFirst?: boolean; commitMessage?: string; draft?: boolean; prTitle?: string; prBody?: string; keep?: boolean }) => Promise<import("../../core/worktree/finish-job").FinishJob | { error: string }>
  finishReadiness?: (id: string) => import("../../core/worktree/readiness").FinishReadiness | { error: string }
  reviewList?: (id: string) => import("../../core/review/store").Comment[]
  reviewAdd?: (id: string, c: Omit<import("../../core/review/store").NewComment, "sessionId">) => import("../../core/review/store").Comment
  reviewUpdate?: (commentId: string, patch: { status?: "open" | "submitted" | "resolved"; body?: string; resolvedBy?: string }) => void
  reviewDelete?: (commentId: string) => void
  /** #122 phase 4: store a Browser tab's comments in a session (and tell every client); its stored ones. */
  browserCommentsAdd?: (sessionId: string, batch: import("../../core/browser-comments/store").BrowserCommentBatch) => import("../../core/browser-comments/store").BrowserComment[] | null
  browserCommentsList?: (sessionId: string) => import("../../core/browser-comments/store").BrowserComment[]
  /** #122 phase 4: the session whose process listens on [port] (its dev server), or null. */
  portOwner?: (port: number) => { sessionId: string; sessionName: string } | null
  reviewSubmit?: (id: string) => Promise<{ ok: boolean; delivered: number; reason?: string }>
  sendUserMessage?: (id: string, text: string) => Promise<{ ok: boolean; reason?: string }>
  getWalkthrough?: (id: string) => import("../../core/walkthrough/store").Walkthrough | undefined
  reviewSession?: (id: string) => { workdir: string; repoRoot?: string; baseCommits?: Record<string, string> } | undefined
  /** #152 B4: the user's own choices (the launcher's Local / Worktree per project, the branch prefix). */
  userPrefs?: UserPrefs
  /** #161: a person picked [level] for [agent] (launcher, session picker, an Agent's settings): their new default. */
  effortPicked?: (agent: AgentKind, level: string) => void
  /** #163: whether a reply from this session may alert the person (decidePush), sent as message_append's `alert`. */
  replyAlerts?: (sessionId: string) => boolean
  /** #163: the person's notification settings (GET / PATCH /notifications); [by] is the actor's JSON. */
  notificationPrefs?: {
    get: () => import("../../core/push/notification-prefs").NotificationPrefs
    apply: (patch: import("../../core/push/notification-prefs").NotificationPrefsPatch, by: string) => import("../../core/push/notification-prefs").NotificationPrefs
  }
  /** #169: importable conversations of an agent on this computer (`days` 0 = all). */
  listImportable?: (agent: ImportableAgent, days: number) => ImportableDto[]
  /** #169: import the listed ids (each a fork, in its own folder, asleep); `createdBy` is the actor (JSON). */
  importSessions?: (agent: ImportableAgent, ids: string[], createdBy: string) => Promise<ImportResult[]>
  spawnSession?: (args: { name?: string; workdir: string; agent?: AgentKind; model?: string; reasoningLevel?: string; permissionMode?: string; account?: string; worktree?: boolean; baseBranch?: string; inheritFrom?: string; workspaceId?: string; viewId?: string; firstMessage?: string; firstAttachments?: InboundAttachment[]; /** Card #75: the app's own id for the first message (`web-<uuid>`). */ firstMessageId?: string; device?: string; /** Card #75: the app's session-start trace (`x-mux-trace: S…/<req>`). */ perfTrace?: string; /** #152: what the launcher picked, and who asked (JSON). */ source?: import("../../core/session-manager/born-asleep").SessionSource; createdBy?: string }) => Promise<{ id?: string; name: string; workdir: string; agent: AgentKind; model?: string; reasoningLevel?: string; permissionMode?: string; repo_root?: string; session_branch?: string }>
  createDraft?: (args: { name?: string; workdir: string; agent?: AgentKind; model?: string; reasoningLevel?: string; draftPayload?: { text?: string; attachments?: unknown[] } }) => Promise<{ id: string; name: string; workdir: string; agent: AgentKind }>
  killSession?: (name: string) => Promise<void>
  /** Explicit worktree cleanup (spec 2026-09-22-explicit-worktree-cleanup). */
  worktrees?: {
    root: () => string
    list: (opts?: { refresh?: boolean }) => Promise<object>
    orphans: (offset: number, limit: number) => Promise<object>
    size: (id: string) => Promise<number | undefined>
    changes: (id: string) => Promise<unknown>
    forWorkdir: (workdir: string) => Promise<unknown | undefined>
    remove: (ids: string[]) => Promise<Array<{ id: string; ok: boolean; error?: string; inUseBy?: string[] }>>
  }
  renameSession?: (oldName: string, newName: string) => Promise<void>
  reorderSessions?: (orderedIds: string[]) => void
  listWorkspaces?: () => import("../../core/workspace/dto").WorkspaceDto[]
  getWorkspace?: (id: string) => import("../../core/workspace/dto").WorkspaceDto | undefined
  createWorkspace?: (args: { name?: string; workdir: string; worktree?: boolean; baseBranch?: string })
    => Promise<import("../../core/workspace/dto").WorkspaceDto>
  patchWorkspace?: (id: string, patch: { name?: string; layout?: unknown; activeViewId?: string })
    => import("../../core/workspace/dto").WorkspaceDto
  archiveWorkspace?: (id: string) => Promise<void>
  restoreWorkspace?: (id: string) => Promise<import("../../core/workspace/dto").WorkspaceDto>
  /** `slim`: rows without views/layout (no views query per workspace) — the app's lazy fetch, card #54. */
  listArchivedWorkspaces?: (opts?: { slim?: boolean }) => ArchivedWorkspaceRow[]
  // Persistent project catalog (plan 2026-09-21). Mutations throw
  // ProjectNotFoundError (→ 404), ProjectConflictError (→ 409) or Error (→ 400).
  listProjectCatalog?: () => unknown[]
  /** workspaceId → projectId over active AND archived workspaces. */
  /** `includeArchived: false` leaves archived workspaces out (a `lazyArchived` snapshot, card #54). */
  getProjectMembership?: (opts?: { includeArchived?: boolean }) => Record<string, string>
  createProject?: (name: string) => unknown
  renameProject?: (id: string, name: string) => unknown
  reorderProjects?: (ids: string[]) => void
  addProjectLocation?: (id: string, path: string) => unknown
  moveProjectLocation?: (locationId: string, projectId: string) => unknown
  setProjectImage?: (id: string, bytes: Uint8Array, mime: string) => unknown
  clearProjectImage?: (id: string) => unknown
  /** Where the image should be. Not stat'ed by the caller — the route 404s on a missing file. */
  projectImageFile?: (id: string) => { path: string; mime: string } | undefined
  reorderWorkspaces?: (orderedIds: string[]) => void
  addWorkspaceView?: (workspaceId: string, args: { id?: string; kind: string; state: unknown; title?: string; groupId?: string })
    => import("../../core/workspace/dto").ViewDto
  /** #135: the sessions closed in a workspace, newest first. */
  getClosedSessions?: (workspaceId: string) => import("../../core/workspace/store").ClosedSession[]
  /** #135: resume a session closed in a workspace and add its chat tab to [groupId] (or the first pane). */
  reopenClosedSession?: (workspaceId: string, sessionId: string, groupId?: string)
    => Promise<import("../../core/workspace/dto").ViewDto>
  /** Look up a view by id, so the route can reject a client-minted duplicate with 409 before insert. */
  /** #191: a session's display name, for the "<name> is using this tab" strip. */
  sessionName?: (sessionId: string) => string | undefined
  getWorkspaceView?: (viewId: string) => import("../../core/workspace/dto").ViewDto | undefined
  patchWorkspaceView?: (viewId: string, patch: { title?: string; state?: unknown })
    => import("../../core/workspace/dto").ViewDto
  closeWorkspaceView?: (viewId: string) => Promise<void>
  moveWorkspaceView?: (viewId: string, toWorkspaceId: string, toGroupId?: string) => void
  /** Workdir of a workspace, for the fs and terminal routes in Phase 4. */
  getWorkspaceWorkdir?: (id: string) => string | undefined
  /**
   * Diff baseline for a workspace: the base commits and creation time of the
   * workspace's oldest session, so "session-start" means the same thing on the
   * workspace-scoped diff route as on the session-scoped one.
   */
  getWorkspaceDiffBase?: (id: string) => { baseCommits: Record<string, string>; createdAt?: string } | undefined
  /**
   * `partial` = a live, mid-recording pass (the client re-sends everything said so far at each
   * pause): no cleanup, no fallback engine, and `skipped` when the engine is too slow for it.
   */
  /** Open the STT connection live dictation [dictationId]'s passes will reuse (mic start). */
  transcribeWarm?: (dictationId: string) => Promise<boolean>
  transcribe?: (sessionId: string | undefined, input: { draft?: string; audioPath?: string; partial?: boolean; fromMs?: number; previousText?: string; dictationId?: string; final?: boolean }) => Promise<{ text: string; degraded?: boolean; skipped?: boolean; durationMs?: number; fromMs?: number; full?: boolean; added?: string }>
  /** Spoken-edit check for live dictation: the edited text, or null when the new words are dictation. */
  dictationEdit?: (input: { text: string; newWords: string }) => Promise<{ text: string | null }>
  /** What the dictation client needs to pick a default mode: is the codex (ChatGPT login) STT
   *  usable, and does the configured engine answer fast enough for live partial passes. */
  voiceCaps?: () => { codexAvailable: boolean; livePartials: boolean; streaming?: boolean }
  /**
   * A streamed dictation (`/transcribe/stream`): the app sends raw 16 kHz mono s16le audio as
   * binary frames while it records, plus `{type:"edit"|"stop"|"cancel"}` JSON; the broker hears
   * the pauses and sends `{type:"text"|"final"|"done"|"error"}` back through [send], and calls
   * [close] when it is finished with the socket.
   */
  openDictationStream?: (input: {
    dictationId: string
    sessionId?: string
    send: (event: object) => void
    close: () => void
  }) => {
    audio: (bytes: Uint8Array) => void
    control: (msg: { type?: unknown; text?: unknown; seq?: unknown }) => void
    closed: () => void
  }
  /**
   * Server-side TTS (codex). Returns either a soft platform error, or an async
   * iterable of audio chunks (streamed NDJSON: play first while later synth).
   */
  speak?: (input: { text: string; engine?: string; lang?: string }) => Promise<
    | { error: string; status: 400 }
    | {
        engine: string
        chunks: AsyncIterable<{
          audio: Uint8Array
          mime: string
          index: number
          total: number
        }>
      }
  >
  /**
   * Read-aloud as one progressive MP3 at a URL (see core/tts/audio-stream.ts). `start` is authed
   * and answers at once with an id; `open` serves `GET /speak/audio/<id>.mp3` WITHOUT auth — the
   * id is the capability, because native media players cannot attach the bearer header.
   */
  speakAudio?: {
    start: (input: { text: string; engine?: string; lang?: string }) => { id: string } | { error: string; status: 400 | 503 }
    open: (id: string) => ReadableStream<Uint8Array> | null
  }
  /** The one Agent create path. Refusals throw with `status` + `code` (name_invalid, name_taken, agent_not_installed, provider_invalid). */
  createAgent?: (args: { name: string; provider?: AgentKind; model?: string; reasoningLevel?: string }) => Promise<{ id: string; name: string; workdir: string; provider: AgentKind }>
  listPAs?: () => SessionSnapshot[]
  /** An Agent's avatar file changed: tell the clients (agent_avatar_changed). */
  agentAvatarChanged?: (id: string) => void
  /** [key] is an Agent id (new clients) or name (old clients). */
  updatePA?: (key: string, patch: { model?: string; reasoningLevel?: string; isDefault?: true; name?: string }) => Promise<{ ok: boolean; error?: string; status?: number; code?: string }>
  proxyBaseDomain?: string
  proxyMainHost?: string
  proxyLookup?: (domain: string) => { port: number; sessionName: string; isPublic: boolean } | undefined
  proxyAuth?: (token: string) => boolean
  /** #117: the host's applets, served at /a/<name>/. */
  applets?: import("../../core/applets/service").AppletService
  /** #79 Channels: a connector's public webhook. No device auth: the connector verifies the service's signature. */
  channelsWebhook?: (service: string, account: string, req: Request) => Promise<Response>
  /** The base URL named proxies' links are built on (main.ts: the relay's, else MUX_WEB_PUBLIC_URL); GET /proxies/by-port builds on it too. Defaults to [publicUrl]. */
  proxyLinksBaseUrl?: () => string | undefined
  internalSecret?: string
  /**
   * The per-boot token of POST /internal/stop (src/core/session-manager/stop-token.ts). With [onStopRequest], a request
   * carrying it in `x-supermux-stop-token` stops the broker gracefully: the desktop app's stop on Windows, where every
   * external stop is otherwise TerminateProcess.
   */
  stopToken?: string
  onStopRequest?: () => void
  /**
   * With [stopToken]: POST /internal/restart restarts the broker under whatever runs it (update/apply.ts
   * restartService), for `supermux connect --restart`. False when nothing would bring it back (answered 409).
   */
  onRestartRequest?: () => boolean
  /**
   * With [stopToken]: POST /internal/expect-restart says the broker's next stop is a restart (update/apply.ts
   * expectRestart), so its graceful shutdown leaves the agents running. The desktop app's Restart sends it before it
   * restarts the broker itself.
   */
  onExpectRestart?: () => void
  getCuratorSettings?: () => { config: unknown; nextRun: string | null }
  setCuratorSettings?: (cfg: unknown) => { config: unknown; nextRun: string | null }
  runCuratorNow?: () => Promise<void>
  getEditorConfig?: () => import("../../core/settings/editor-config").EditorConfig
  getEditorSettings?: () => { lsp: { servers: import("../../core/lsp/editor-settings").LspServerSettingsRow[] } }
  setEditorSettings?: (patch: unknown) => { lsp: { servers: import("../../core/lsp/editor-settings").LspServerSettingsRow[] } }
  installEditorLspServer?: (serverId: string) => Promise<{ ok: boolean; lines: string[] }>
  addCustomEditorLspServer?: (body: unknown) => { ok: boolean; error?: string; lsp?: { servers: import("../../core/lsp/editor-settings").LspServerSettingsRow[] } }
  removeCustomEditorLspServer?: (serverId: string) => { ok: boolean; error?: string; lsp?: { servers: import("../../core/lsp/editor-settings").LspServerSettingsRow[] } }
  listChatIds?: () => string[]
  createProxy?: (args: { sessionName: string; port: number; domain?: string }) => { url: string; domain: string; port: number }
  removeProxy?: (domain: string) => void
  listProxies?: () => { domain: string; sessionName: string; port: number; createdAt: string; isPublic: boolean; url: string }[]
  updateProxy?: (domain: string, isPublic: boolean) => { domain: string; sessionName: string; port: number; createdAt: string; isPublic: boolean }
  terminalManager?: import("../../core/terminal/manager").TerminalManager
  getSessionWorkdir?: (name: string) => string | undefined
  /** #72: a worktree session's repo root and explicit base, for "Get latest from <base>". */
  getSessionGitBase?: (id: string) => { repoRoot: string; base: string } | undefined
  /**
   * Card #75: resolves once a folder the broker is making exists (a session born asleep has its
   * worktree checked out on its first wake), at once for any other path. The files routes, folder
   * subscriptions and terminals wait on it instead of failing with a missing folder.
   */
  folderReady?: (path: string) => Promise<void>
  /** Resolve a claude session's tmux "session:window" target (for kind=agent
   * terminals). Returns undefined for non-claude/unknown sessions. When this opt
   * is absent, all kind=agent requests return 404 (the feature is opt-in). */
  getSessionTmuxTarget?: (name: string) => Promise<string | undefined>
  getSessionBaseCommits?: (name: string) => Record<string, string> | undefined
  getSessionCreatedAt?: (name: string) => string | undefined
  listArchivedSessions?: () => ArchivedSessionSnapshot[]
  resumeFromArchive?: (id: string) => Promise<{ ok: boolean; name?: string; error?: string }>
  /** What this computer still needs to run agents (git). Absent = no requirements checked. */
  getHostRequirements?: () => HostRequirements
  /** POST /system/install-git: start the OS's own git installer (never throws). */
  installGit?: () => InstallGitResponse
  /** "Keep this computer awake": the setting plus whether the inhibitor holds right now. */
  getKeepAwake?: () => KeepAwakeState
  /** Persist a new choice and apply it. Only reachable from a direct loopback caller. */
  setKeepAwake?: (patch: Partial<KeepAwakeSettings>) => KeepAwakeState
  /** Anonymous telemetry (TELEMETRY.md). Absent = nothing recorded and /settings/telemetry answers 503. */
  telemetry?: {
    record: (event: EventName, props: Record<string, unknown>) => void
    getState: () => TelemetryState
    setEnabled: (enabled: boolean) => TelemetryState
    recent: () => unknown[]
  }
  getDisplayPort?: (id: string) => number | undefined
  getScrcpy?: (id: string) => import("../../core/display/scrcpy/backend").ScrcpyInstance | undefined
  listDisplays?: () => import("../../core/display/types").DisplayStreamInfo[]
  startDisplay?: (args: { sessionName: string; provider?: string; device?: string; width?: number; height?: number }) => Promise<import("../../core/display/types").DisplayStreamInfo>
  stopDisplay?: (id: string) => Promise<void>
  onAgentHook?: (event: string, body: any) => void
  getSessionAgentState?: (name: string) => unknown
  getSessionCommands?: (name: string) => unknown[]
  getSessionCommandsResolved?: (name: string) => boolean
  previewAgentCommands?: (args: { agent: AgentKind; workdir: string }) => Promise<{ commands: SlashCommand[]; resolved: boolean }>
  getAppConfig?: () => import("../../core/settings/app-config").AppConfig
  setAppConfig?: (patch: Partial<import("../../core/settings/app-config").AppConfig>) => import("../../core/settings/app-config").AppConfig
  getAgentStatuses?: () => import("../../core/agents/detect").AgentStatus[]
  startAgentLogin?: (kind: string) => import("../../core/agents/login/session").LoginState
  getAgentLogin?: (kind: string) => import("../../core/agents/login/session").LoginState | undefined
  cancelAgentLogin?: (kind: string) => void
  sendAgentLoginCode?: (kind: string, code: string) => void
  /** Accounts (slice A3a). Errors carry an HTTP `status` (and a core `code`). */
  accounts?: WebAccountsApi
  startAgentInstall?: (kind: string) => { job: import("../../core/agents/install").InstallJob; alreadyRunning: boolean }
  getAgentInstall?: (kind: string) => import("../../core/agents/install").InstallJob | undefined
  listOpenCodeProviders?: () => Promise<import("../../core/agents/opencode/auth-ops").OpenCodeProviderInfo[]>
  setOpenCodeApiKey?: (providerId: string, key: string) => Promise<void>
  startOpenCodeOAuth?: (providerId: string, method: number) => Promise<{
    url: string
    instructions?: string
    method: "auto" | "code"
  }>
  finishOpenCodeOAuth?: (providerId: string, method: number, code: string) => Promise<void>
  getExposure?: () => { exposureMode: string; publicUrl: string; snippets: import("../../core/settings/exposure").ExposureSnippets }
  validateExposure?: () => Promise<{ reachable: boolean; status?: number; error?: string }>
  getForgeConnections?: () => import("../../core/forge/types").ForgeConnection[]
  getForgeCliStatus?: () => Promise<{ github: { available: boolean; login?: string }; gitlab: { available: boolean; login?: string } }> | { github: { available: boolean; login?: string }; gitlab: { available: boolean; login?: string } }
  addForgeConnection?: (o: { kind: string; host?: string; apiBase?: string; token: string; source: "pat" | "cli"; transport?: "https" | "ssh" }) => Promise<import("../../core/forge/types").ForgeConnection>
  importForgeCli?: (kind: string, transport?: "https" | "ssh") => Promise<import("../../core/forge/types").ForgeConnection>
  removeForgeConnection?: (id: string) => void
  searchForgeRepos?: (query: string) => Promise<{ repos: unknown[]; errors: unknown[] }>
  /** The chat find bar's "All chats" (`GET /search/messages`): messages containing the query. */
  searchMessages?: (query: string, opts: { limit?: number; sessionId?: string }) => import("../../core/search/store").MessageHit[]
  cloneForgeRepo?: (connectionId: string, owner: string, name: string) => Promise<{ localPath: string }>
  createForgeRepo?: (input: { connectionId: string; name: string; owner?: string; private: boolean }) => Promise<{ repo: unknown; localPath: string }>
  createLocalRepo?: (name: string) => Promise<{ localPath: string }>
  listClonedRepos?: () => unknown[]
  removeClonedRepo?: (path: string) => void
  pullClonedRepo?: (path: string) => unknown
  // null = update checks disabled (MUX_UPDATE_CHECK=0); undefined = same as null.
  updateChecker?: UpdateChecker | null
  relayUrl?: string
  getHostInfo?: () => import("./host-route").HostInfo
  claimStore?: import("./pair-claim").ClaimStore
  mintDeviceToken?: (name: string) => { token: string; name: string }
  getRelayUrl?: () => string | undefined
  /**
   * Load-time tracing (card #54, `core/perf/perf-log.ts`). While it is on, the snapshot carries
   * `perf: true` (the apps then ship their own timings as `client_logs` with category "perf"),
   * every API response and the snapshot record what they cost under the caller's trace id, and
   * broadcasts are counted per frame type. Off: nothing on the wire changes.
   */
  perf?: PerfLog
}

/** What [WebChannel.json] put in a response body, for the perf trace (set on the Response). */
const PERF_BYTES = Symbol("perfBytes")
/** The JSON text itself, so a big answer can be gzipped on the way out ([WebChannel.gzipped]). */
const PERF_TEXT = Symbol("perfText")
/** JSON answers this long or longer are gzipped for a client that accepts it (card #54). */
const GZIP_MIN_CHARS = 8_192

/** An archived workspace as listed: the full DTO, or (slim) the DTO without views and layout. */
export type ArchivedWorkspaceRow = Omit<import("../../core/workspace/dto").WorkspaceDto, "views" | "layout"> &
  Partial<Pick<import("../../core/workspace/dto").WorkspaceDto, "views" | "layout">>

/** What the web channel can do. main.ts also formats a delegated child's row with it, web channel or not. */
/** Card #62: client frames an older broker doesn't know, which this one takes; listed in every snapshot (`accepts`). */
/** #191 adds browser_live: an app announces the tabs it runs for sessions only to a broker that routes them. */
const ACCEPTED_OPTIONAL_FRAMES = ["live", "browser_live"]

export const WEB_CAPABILITIES: ChannelCapabilities = {
  multiplexesSessions: false,
  supportsReactions: false,
  supportsEdit: false,
  supportsAttachments: true,
}

export class WebChannel implements Channel {
  readonly name = "web"
  readonly capabilities = WEB_CAPABILITIES

  private server?: ReturnType<typeof Bun.serve>
  private heartbeatTimer?: NodeJS.Timeout
  private readonly store: DeviceStore
  private readonly fileStore?: import("../../core/files/store").FileStore
  private readonly cardSends: CardSendGuard
  private readonly pushStore?: import("../../core/push/subscriptions").PushSubscriptionStore
  private readonly deviceTokenStore?: import("../../core/push/device-tokens").DevicePushTokenStore
  private readonly pushWatch?: PushRegistrationWatch
  private readonly vapidPublicKey?: string
  private readonly relayUrl?: string
  private readonly getHostInfo?: () => import("./host-route").HostInfo
  private readonly claimStore?: import("./pair-claim").ClaimStore
  private readonly mintDeviceToken?: (name: string) => { token: string; name: string }
  private readonly getRelayUrl?: () => string | undefined
  private inboundHandlers: Array<(m: InboundMessage) => void> = []
  /** Fixture-only: last client WS frames of interest (`request_respond`, …). */
  private lastClientFrames: unknown[] = []
  private wsConnections = new Set<{ ws: import("bun").ServerWebSocket<WSData>; deviceName: string }>()
  /** Card #76: replies being written, for the apps that asked (`subscribe.streams`). */
  private readonly live = new LiveReplies()
  private readonly liveSockets = new WeakMap<import("bun").ServerWebSocket<WSData>, LiveSocket>()
  /** Card #76: the chats a socket shows, as its last viewing frame said. Their live text follows them. */
  private readonly liveShown = new WeakMap<import("bun").ServerWebSocket<WSData>, string[]>()
  /** Card #62: the chats a socket asked live text for without showing them (`live`: the assistant overlay's Agent). */
  private readonly livePinned = new WeakMap<import("bun").ServerWebSocket<WSData>, string[]>()
  private displaySockets = new WeakMap<object, import("bun").Socket>()
  /** The host's single file-system service (spec 2026-09-27). */
  readonly fss: FileSystemService<import("bun").ServerWebSocket<WSData>>
  private readonly clientLogRing: StoredClientLogEntry[] = []
  /** Card #54: broadcasts per frame type, the event loop's lateness, who asked for each request. */
  private readonly frameStats = new FrameStats()
  private readonly loopLag = new LoopLag(PERF_LAG_TICK_MS)
  private perfTimers: Array<ReturnType<typeof setInterval>> = []
  private readonly perfReqDevice = new WeakMap<Request, string>()
  /** Extra fields a route adds to its request's `http` perf event (where its time went). */
  private readonly perfNotes = new WeakMap<Request, Record<string, unknown>>()
  // Per-instance auth-failure rate-limit buckets, keyed by client IP. Instance
  // (not module) scope keeps concurrent channels — e.g. the many WebChannels a
  // single `bun test` process spins up, all seeing clientIp() === "unknown" —
  // from sharing one bucket and spuriously rate-limiting each other's requests.
  private readonly authFailures = new Map<string, { count: number; firstAt: number }>()

  /** #191: sessions driving the user's Browser tabs; `supermux browser …` lands in `browser.op`. */
  readonly browser: BrowserRelay

  constructor(private readonly opts: WebChannelOpts) {
    this.browser = new BrowserRelay({
      listWorkspaces: () => opts.listWorkspaces?.() ?? [],
      getView: (id) => opts.getWorkspaceView?.(id),
      addView: (workspaceId, url, title) => {
        if (!opts.addWorkspaceView) throw new Error("workspaces are not available on this broker")
        const view = opts.addWorkspaceView(workspaceId, { kind: "browser", state: { url }, title })
        this.broadcastToAll({ type: "view_added", workspaceId, view })
        const w = opts.getWorkspace?.(workspaceId)
        if (w) this.broadcastToAll({ type: "workspace_changed", workspace: w })
        return view
      },
      closeView: async (viewId) => {
        const workspaceId = opts.getWorkspaceView?.(viewId)?.workspace_id
        await opts.closeWorkspaceView?.(viewId)
        if (!workspaceId) return
        this.broadcastToAll({ type: "view_removed", workspaceId, viewId })
        const w = opts.getWorkspace?.(workspaceId)
        if (w) this.broadcastToAll({ type: "workspace_changed", workspace: w })
      },
      sendToDevice: (device, frame) => this.sendToDevice(device, frame),
      sessionName: (id) => opts.sessionName?.(id),
      // #191 upload: a session's files, stored for the device that runs its tab (collected unused after 24 h).
      stageFile: async (session, path) => {
        if (!this.fileStore) throw new Error("file store not mounted")
        const file = Bun.file(path)
        const name = path.split(/[\\/]/).pop() || "file"
        const mime = (file.type || "application/octet-stream").split(";")[0]!
        const bytes = new Uint8Array(await file.arrayBuffer())
        const r = await this.fileStore.put({ kind: kindFromMime(mime), mime, name, session, origin: "session-outbound", bytes })
        return { id: r.file_id, name, mime, size: r.size }
      },
    })
    this.store = new DeviceStore(opts.devicesFile)
    this.fileStore = opts.fileStore
    this.cardSends = new CardSendGuard((session, id) => opts.findCard?.(session, id))
    this.pushStore = opts.pushStore
    this.deviceTokenStore = opts.deviceTokenStore
    if (opts.deviceTokenStore) this.pushWatch = new PushRegistrationWatch(opts.deviceTokenStore, log)
    this.vapidPublicKey = opts.vapidPublicKey
    this.relayUrl = opts.relayUrl
    this.getHostInfo = opts.getHostInfo
    this.claimStore = opts.claimStore
    this.mintDeviceToken = opts.mintDeviceToken
    this.getRelayUrl = opts.getRelayUrl
    this.fss = new FileSystemService<import("bun").ServerWebSocket<WSData>>({
      emit: (ws, frame) => { try { ws.send(JSON.stringify(frame)) } catch {} },
    })
  }

  get boundPort(): number {
    return this.server?.port ?? this.opts.port
  }

  on(event: "inbound", handler: (m: InboundMessage) => void): void {
    if (event === "inbound") this.inboundHandlers.push(handler)
  }

  /** Classify this request's origin: (1) its rate-limit bucket — the proxy-declared client when
   *  we trust the peer to declare one, otherwise the socket peer itself; (2) whether it is a
   *  direct local caller (loopback peer, no forwarding headers, loopback Host), which /host uses
   *  to decide whether to reveal local-only facts. */
  private classifyPeer(req: Request, server: import("bun").Server<WSData>): void {
    const peer = server.requestIP(req)?.address ?? ""
    const trusted = this.opts.trustedProxyPeers ?? DEFAULT_TRUSTED_PROXY_PEERS
    const forwarded = trusted.includes(peer)
      ? (req.headers.get("cf-connecting-ip") ?? req.headers.get("x-forwarded-for")?.split(",")[0]?.trim())
      : undefined
    rateLimitBucket.set(req, forwarded || peer || "unknown")
    const proxied = req.headers.has("x-forwarded-for") || req.headers.has("cf-connecting-ip")
    let hostName = ""
    try { hostName = new URL(`http://${req.headers.get("host") ?? ""}`).hostname } catch { /* malformed Host */ }
    directLoopback.set(req, LOOPBACK_PEERS.has(peer) && !proxied && LOOPBACK_HOSTS.has(hostName))
  }

  private checkRateLimit(req: Request): boolean {
    const ip = clientIp(req)
    const now = Date.now()
    const rec = this.authFailures.get(ip)
    if (!rec || now - rec.firstAt > RATE_LIMIT_WINDOW_MS) {
      this.authFailures.set(ip, { count: 0, firstAt: now })
      return true
    }
    return rec.count < RATE_LIMIT_MAX
  }

  private recordAuthFailure(req: Request): void {
    const ip = clientIp(req)
    const rec = this.authFailures.get(ip) ?? { count: 0, firstAt: Date.now() }
    rec.count++
    this.authFailures.set(ip, rec)
  }

  /**
   * Verify the credential FIRST, and throttle only failures.
   *
   * The limiter exists to stop credential GUESSING, so it must gate wrong answers, never
   * right ones. Checking it before `verify` meant a burst of 401s — e.g. the Mac app
   * retrying config() 20x with a token left stale by a state reset — rejected every later
   * request from that bucket, including ones bearing a freshly minted, valid token. The
   * whole onboarding wizard then reported the host as unreachable while the broker was
   * healthy and the credential was good.
   *
   * Verifying first is also why a success must NOT clear the failure counter: a valid token
   * is already immune to throttling, so clearing would buy legitimate clients nothing while
   * handing anyone sharing their bucket a fresh budget on every success. The Mac app polls
   * about once a second, which would have reset a co-bucketed brute-forcer's count forever.
   */
  private authenticate(req: Request): { ok: true; device: { name: string; token: string } } | { ok: false; throttled: boolean } {
    const token = authToken(req)
    if (token) {
      const dev = this.store.verify(token)
      if (dev) {
        this.store.touch(token)
        if (this.opts.perf) this.perfReqDevice.set(req, dev.name)
        return { ok: true, device: { name: dev.name, token } }
      }
    }
    // Presenting NO credential is not a guess, so it must not spend the brute-force budget.
    // /host is public and merely asks whether the caller is authed before adding its
    // authed-only fields — and MacBrokerSidecar.pollForHost probes it anonymously up to 60x
    // at 500ms on every app start. Counting those meant the sidecar's own health check blew
    // the 16-failure budget and throttled the broker it had just spawned.
    if (!token) return { ok: false, throttled: false }
    const throttled = !this.checkRateLimit(req)
    if (!throttled) this.recordAuthFailure(req)
    return { ok: false, throttled }
  }

  async start(): Promise<void> {
    if (this.pushStore) {
      this.store.addRevokeListener((name) => { this.pushStore!.remove(name) })
    }
    if (this.deviceTokenStore) {
      this.store.addRevokeListener((name) => { this.deviceTokenStore!.remove(name) })
      this.store.addRenameListener((from, to) => { this.deviceTokenStore!.rename(from, to) })
    }
    if (this.pushStore) this.store.addRenameListener((from, to) => { this.pushStore!.rename(from, to) })
    if (this.fileStore) this.store.addRenameListener((from, to) => { this.fileStore!.renameDevice(from, to) })
    this.store.addRenameListener((from, to) => this.onDeviceRenamed(from, to))
    auditPushTargets({ paired: new Set(this.store.list().map((d) => d.name)), deviceTokenStore: this.deviceTokenStore, pushStore: this.pushStore, log })
    this.server = Bun.serve<WSData>(this.buildServeOptions())
    this.heartbeatTimer = setInterval(() => this.pingAll(), HEARTBEAT_MS)
    if (this.opts.perf) {
      this.perfTimers.push(setInterval(() => this.loopLag.tick(), PERF_LAG_TICK_MS), setInterval(() => this.flushPerfStats(), PERF_STATS_MS))
      for (const t of this.perfTimers) (t as { unref?: () => void }).unref?.()
    }
    log.info("web channel listening", { port: this.boundPort })
  }

  /** Split out of `start()` so a test can assert on the options object itself — including
   *  that `idleTimeout` is actually the value `Bun.serve` receives, not just that the
   *  constant is big enough — without needing to spin up a real socket to check it. */
  private buildServeOptions(): Parameters<typeof Bun.serve<WSData>>[0] {
    return {
      port: this.opts.port,
      // See SERVE_IDLE_TIMEOUT_SECONDS above: without this, any response slower than Bun's
      // 10s default gets its connection dropped mid-flight.
      idleTimeout: SERVE_IDLE_TIMEOUT_SECONDS,
      fetch: (req, server) => this.serveTraced(req, server),
      websocket: {
        // Negotiated per-connection (clients that don't support it are unaffected).
        // Terminal + control-channel JSON are highly compressible; the heavy win
        // is on slow links. NOTE: this is server-wide, so it also applies to the
        // /ws/display + /ws/scrcpy binary streams, whose payloads are already
        // compressed — deflate achieves a near-1.0 ratio on them (small header
        // overhead) but still costs CPU. If that CPU shows up on this shared box,
        // the fallback is terminal-only app-level deflate (see the perf plan).
        perMessageDeflate: true,
        open: (ws) => {
          if ((ws.data as any)?.proxyUpstream) {
            const { proxyUpstream, proxyPath, proxyWsProtocol } = ws.data as any
            const wsUrl = `ws://127.0.0.1:${proxyUpstream.port}${proxyPath}`
            // Forward the client's requested subprotocol(s) upstream. Dev-server
            // HMR sockets (e.g. Vite's `vite-hmr`) are only handled when the
            // upgrade carries the matching Sec-WebSocket-Protocol; without it the
            // upstream accepts the socket but never speaks, so HMR silently dies.
            const protocols: string[] | undefined = proxyWsProtocol
              ? String(proxyWsProtocol).split(",").map((s: string) => s.trim()).filter(Boolean)
              : undefined
            const upstream = protocols && protocols.length
              ? new WebSocket(wsUrl, protocols)
              : new WebSocket(wsUrl)
            ;(ws.data as any)._proxyWs = upstream
            // A client that speaks first sends before this dial has finished; keep those frames and flush them on open.
            const pending: { frames: Array<string | Buffer>; bytes: number } = { frames: [], bytes: 0 }
            ;(ws.data as any)._proxyPending = pending
            upstream.addEventListener("open", () => {
              for (const frame of pending.frames.splice(0)) { try { upstream.send(frame) } catch {} }
              pending.bytes = 0
            })
            upstream.addEventListener("message", (e) => { try { ws.send(e.data) } catch {} })
            upstream.addEventListener("close", () => { try { ws.close() } catch {} })
            upstream.addEventListener("error", () => { try { ws.close() } catch {} })
            return
          }
          if (ws.data.scrcpy) { this.onScrcpyWsOpen(ws); return }
          if (ws.data.display) { this.onDisplayWsOpen(ws); return }
          if (ws.data.dictation) { this.onDictationWsOpen(ws); return }
          if (ws.data.terminal) {
            void this.onTerminalWsOpen(ws)
            return
          }
          this.onWsOpen(ws)
        },
        message: (ws, msg) => {
          if ((ws.data as any)?._proxyWs) {
            const upstream = (ws.data as any)._proxyWs as WebSocket
            if (upstream.readyState === WebSocket.CONNECTING) {
              const pending = (ws.data as any)._proxyPending as { frames: Array<string | Buffer>; bytes: number }
              const size = typeof msg === "string" ? Buffer.byteLength(msg) : msg.byteLength
              if (pending.frames.length >= PROXY_WS_PENDING_MAX_MESSAGES || pending.bytes + size > PROXY_WS_PENDING_MAX_BYTES) {
                pending.frames.length = 0
                pending.bytes = 0
                try { upstream.close() } catch {}
                try { ws.close(1009, "too much sent before the app's socket opened") } catch {}
                return
              }
              pending.frames.push(typeof msg === "string" ? msg : Buffer.from(msg)) // a copy: the socket reuses its buffer
              pending.bytes += size
              return
            }
            try { upstream.send(msg) } catch {}
            return
          }
          if (ws.data.scrcpy) { this.onScrcpyWsMessage(ws, msg); return }
          if (ws.data.display) { this.onDisplayWsMessage(ws, msg); return }
          if (ws.data.dictation) { this.onDictationWsMessage(ws, msg); return }
          if (ws.data.terminal) {
            this.onTerminalWsMessage(ws, msg)
            return
          }
          this.onWsMessage(ws, String(msg))
        },
        close: (ws) => {
          if ((ws.data as any)?._proxyWs) {
            const upstream = (ws.data as any)._proxyWs as WebSocket
            try { upstream.close() } catch {}
            return
          }
          if (ws.data.scrcpy) { this.onScrcpyWsClose(ws); return }
          if (ws.data.display) { this.onDisplayWsClose(ws); return }
          if (ws.data.dictation) { this.onDictationWsClose(ws); return }
          if (ws.data.terminal) {
            this.onTerminalWsClose(ws)
            return
          }
          this.onWsClose(ws)
        },
        drain: (ws) => {
          // Socket buffer emptied — release any terminal viewer we paused.
          const d = ws.data._termDrain
          if (d) { ws.data._termDrain = undefined; d.resolve() }
        },
      },
    }
  }

  async stop(): Promise<void> {
    this.live.stop()
    if (this.heartbeatTimer) clearInterval(this.heartbeatTimer)
    this.heartbeatTimer = undefined
    for (const t of this.perfTimers.splice(0)) clearInterval(t)
    this.opts.perf?.flush()
    this.fss.close()
    // Force-close active/keep-alive connections (the `true`). A graceful stop
    // leaves idle keep-alive sockets open, so a stopped channel keeps serving on
    // them — which on an in-process restart (and across reused ports under
    // `bun test`) lets a client's pooled connection hit the dead-but-not-closed
    // old server and read its now-removed state, yielding stale/401 responses.
    this.server?.stop(true)
  }

  async send(action: OutboundAction, ctx?: OutboundContext): Promise<OutboundResult> {
    // A channel must not report success for work it did not do. react and
    // edit_message have no web representation, so they fail here and the agent
    // learns it. (The broker also refuses them earlier, on capabilities.)
    if (action.op !== "reply") return { ok: false, error: `the web channel does not support ${action.op}` }
    if (action.chat_id !== "web" && !action.chat_id.startsWith("web:")) return { ok: false, error: `unexpected chat_id for web channel: ${action.chat_id}` }

    // THIS is the web transport. Telegram makes an HTTPS call here; we write a
    // WebSocket frame.
    //
    // Bug I1 (do not undo): a frame without the `session` field lands in the
    // client's bySession[undefined]. That is why the entry and its session id
    // arrive in `ctx` — the broker stores the row BEFORE this call, so the
    // frame is always addressed. Refuse to send an unaddressed frame.
    if (!ctx) return { ok: false, error: "web send needs the stored entry (no OutboundContext)" }

    // #163: whether the person's notification settings let this reply alert them; the overlay's bubble and the
    // desktop's own notifications follow it, so every alert is the one decidePush.
    const alert = this.opts.replyAlerts?.(ctx.sessionId)
    this.broadcastToAll({ type: "message_append", session: ctx.sessionId, entry: ctx.entry, ...(alert === undefined ? {} : { alert }) })

    // No open socket is NOT a failure. The message is already in the transcript,
    // and the client reads it when it connects. The agent keeps running; it is
    // not bound to a present client.
    return { ok: true, value: { message_id: ctx.entry.id, clients: this.wsConnections.size } }
  }

  private liveSocket(ws: import("bun").ServerWebSocket<WSData>): LiveSocket {
    let socket = this.liveSockets.get(ws)
    if (!socket) {
      socket = { send: (json) => { ws.send(json) }, bufferedAmount: () => ws.getBufferedAmount() }
      this.liveSockets.set(ws, socket)
    }
    return socket
  }

  /** Card #76: the chats this socket shows, for live text (an app that never asked has no live socket). */
  private watchLive(ws: import("bun").ServerWebSocket<WSData>, sessions: string[]): void {
    this.liveShown.set(ws, sessions)
    this.rewatchLive(ws)
  }

  /** Card #62: chats this socket wants live text for without showing them. Presence, read and push are untouched. */
  private pinLive(ws: import("bun").ServerWebSocket<WSData>, sessions: string[]): void {
    this.livePinned.set(ws, sessions)
    this.rewatchLive(ws)
  }

  /** Live text follows the chats shown and the chats pinned alike. */
  private rewatchLive(ws: import("bun").ServerWebSocket<WSData>): void {
    const socket = this.liveSockets.get(ws)
    if (socket) this.live.watch(socket, [...(this.liveShown.get(ws) ?? []), ...(this.livePinned.get(ws) ?? [])])
  }

  /** Card #76: more of a reply (or thinking) being written in `session`. */
  liveAppend(session: string, stream: string, kind: LiveKind, text: string): void {
    this.live.append(session, stream, kind, text)
  }

  /** Card #76: a live stream ended; `final` = its stored form follows with the same id. */
  liveClose(stream: string, final: boolean): void {
    this.live.close(stream, final)
  }

  /** Card #76: the session's turn ended; anything still streaming there is dropped. */
  liveEndSession(session: string): void {
    this.live.endSession(session)
  }

  broadcastToAll(frame: object): void {
    const json = JSON.stringify(frame)
    for (const c of this.wsConnections) c.ws.send(json)
    if (this.opts.perf?.enabled()) this.frameStats.add(String((frame as { type?: unknown }).type), json.length, this.wsConnections.size)
  }

  /**
   * Card #54: write the frames broadcast since the last call (per type: frames, bytes, socket
   * sends) and how late the event loop ran, as one `ws.frames` event. Every minute while tracing.
   */
  flushPerfStats(): void {
    const perf = this.opts.perf
    if (!perf?.enabled()) {
      this.frameStats.take()
      this.loopLag.take()
      return
    }
    perf.record({ event: "ws.frames", periodMs: PERF_STATS_MS, clients: this.wsConnections.size, frames: this.frameStats.take(), loopLag: this.loopLag.take() })
  }

  /**
   * A JSON answer of [GZIP_MIN_CHARS] or more, gzipped for a client that accepts it (card #54: a
   * chat open's history and extras and the archive list crossed the relay at 4–5× their gzipped
   * size). Anything else — small, already encoded, not JSON from [json] — passes through.
   */
  private gzipped(req: Request, res: Response): Response {
    const text = (res as unknown as Record<symbol, unknown>)[PERF_TEXT]
    if (typeof text !== "string" || text.length < GZIP_MIN_CHARS) return res
    if (!/\bgzip\b/.test(req.headers.get("accept-encoding") ?? "") || res.headers.has("content-encoding")) return res
    const body = Bun.gzipSync(text, { level: 4 })
    const headers = new Headers(res.headers)
    headers.set("content-encoding", "gzip")
    headers.append("vary", "accept-encoding")
    const out = new Response(body, { status: res.status, statusText: res.statusText, headers })
    ;(out as unknown as Record<symbol, unknown>)[PERF_BYTES] = text.length
    return out
  }

  /**
   * Every HTTP request goes through here. With tracing on, an API response records how long the
   * broker took to build it (to the Response; the transfer is not in it), its size, and the
   * caller's `x-mux-trace: <trace>/<req>` header, and tells the caller in `server-timing`.
   */
  private async serveTraced(req: Request, server: import("bun").Server<WSData>): Promise<Response | undefined> {
    const perf = this.opts.perf?.enabled() ? this.opts.perf : undefined
    const t0 = perf ? performance.now() : 0
    const routed = await this.routeRequestOrUpgrade(req, server)
    if (!routed) return routed
    const res = this.gzipped(req, routed)
    if (!perf) return res
    const path = new URL(req.url).pathname
    if (!isApiPath(path)) return res
    const ms = Math.round((performance.now() - t0) * 10) / 10
    try { res.headers.set("server-timing", `app;dur=${ms}`) } catch { /* immutable (proxied) headers */ }
    const [trace, reqId] = (req.headers.get("x-mux-trace") ?? "").split("/")
    perf.record({
      event: "http",
      trace: trace || undefined,
      req: reqId || undefined,
      method: req.method,
      path,
      route: perfPath(path),
      status: res.status,
      bytes: (res as unknown as Record<symbol, number | undefined>)[PERF_BYTES],
      gzipBytes: res === routed ? undefined : Number(res.headers.get("content-length")) || undefined,
      ms,
      device: this.perfReqDevice.get(req),
      ...this.perfNotes.get(req),
    })
    return res
  }

  /**
   * After a wake: every main `/ws` client reconnects and resubscribes, so it gets a fresh
   * snapshot (plus host_requirements and keep_awake) through the normal path — with ITS current
   * subscribe options, which a snapshot pushed from here could not know. Terminal and display
   * sockets are left alone. Returns how many sockets were asked to resync.
   */
  resyncClients(reason = "resync"): number {
    let n = 0
    for (const c of [...this.wsConnections]) {
      const d = c.ws.data
      if (d.terminal || d.display || d.scrcpy) continue
      try { c.ws.close(WS_CLOSE_RESYNC, reason); n++ } catch { /* already closing */ }
    }
    return n
  }

  /**
   * Full-replacement project catalog frame: every project plus the membership of
   * active AND archived workspaces. Sent after every catalog mutation, and by the
   * broker when a workspace creation registered a new project.
   */
  broadcastProjects(): void {
    this.broadcastToAll({
      type: "projects_changed",
      projects: this.opts.listProjectCatalog?.() ?? [],
      projectMembership: this.opts.getProjectMembership?.() ?? {},
    })
  }

  broadcastToOthers(frame: object, except: import("bun").ServerWebSocket<WSData>): void {
    const json = JSON.stringify(frame)
    for (const c of this.wsConnections) if (c.ws !== except) c.ws.send(json)
    if (this.opts.perf?.enabled()) this.frameStats.add(String((frame as { type?: unknown }).type), json.length, Math.max(0, this.wsConnections.size - 1))
  }

  private async routeRequestOrUpgrade(req: Request, server: import("bun").Server<WSData>): Promise<Response | undefined> {
    this.classifyPeer(req, server)
    const url = new URL(req.url)
    const sub = this.opts.proxyBaseDomain
      ? extractSubdomain(req.headers.get("host") ?? "", this.opts.proxyBaseDomain, this.opts.proxyMainHost)
      : undefined
    // Path-based proxy (active only when no base domain is configured). A digits slug is a port and needs no lookup.
    const pathMatch = !this.opts.proxyBaseDomain ? matchProxyPath(url.pathname) : null
    const pm = pathMatch && (this.opts.proxyLookup || portFromSlug(pathMatch.slug) !== undefined) ? pathMatch : undefined
    // #117: /a/<name>/ on the app's own host, in both proxy modes (per-applet origins come with #114).
    const am = this.opts.applets && !sub ? matchAppletPath(url.pathname) : null
    // Before any route, so a new route can't miss it (cookies.ts explains the rules).
    const appOrigins = [this.opts.publicUrl, this.getRelayUrl?.(), hostOrigin(req)]
    if (crossSiteRefusal(req, { appOrigins, proxied: Boolean(sub || pm || am) })) {
      return new Response("bad origin", { status: 403 })
    }
    if (am) return this.handleAppletRoute(req, server)
    // #79 Channels: Meta / Telegram call a connector back here, on the main host only.
    if (this.opts.channelsWebhook && !sub && url.pathname.startsWith(CHANNELS_HOOK_PREFIX)) {
      const hook = matchChannelsHook(url.pathname)
      if (!hook) return new Response("not found", { status: 404 })
      try {
        return await this.opts.channelsWebhook(hook.service, hook.account, req)
      } catch (err) {
        log.error("channels_hook_threw", { service: hook.service, err: (err as Error)?.message ?? String(err) })
        return new Response("error", { status: 500 })
      }
    }
    // #117: an applet's server or job calling supermux.* with its own token (never a device credential).
    if (this.opts.applets && url.pathname === "/applet-api/notify" && req.method === "POST") {
      const v = this.opts.applets.appletForToken(req.headers.get("x-supermux-applet-token") ?? "")
      if (!v) return this.json({ error: "not an applet token" }, 401)
      const b = await req.json().catch(() => ({})) as Record<string, unknown>
      const r = await this.opts.applets.notify(v.row.name, b.title, b.body, b.needsYou, { path: b.path, actions: b.actions })
      return r.ok ? this.json({ ok: true }) : this.json({ error: r.error }, 400)
    }
    // ...and telling supermux its widget summary changed, so phone widgets follow now rather than within 15 minutes.
    if (this.opts.applets && url.pathname === "/applet-api/widget" && req.method === "POST") {
      const v = this.opts.applets.appletForToken(req.headers.get("x-supermux-applet-token") ?? "")
      if (!v) return this.json({ error: "not an applet token" }, 401)
      const r = await this.opts.applets.refreshWidget(v.row.name)
      return r.ok ? this.json({ ok: true, summary: r.summary, problems: r.problems }) : this.json({ error: r.error }, 400)
    }
    if (sub) {
      return this.handleProxyRoute(req, sub, server)
    }
    if (pm) {
      // A digits slug that is not a usable port is a 404 whatever follows it (no 301 on the way to one).
      if (portFromSlug(pm.slug) !== undefined && !this.proxyTarget(pm.slug)) return new Response("not found", { status: 404 })
      if (pm.rest === null) {
        // bare /p/<slug> → 301 so the browser anchors relative URLs correctly
        return new Response(null, { status: 301, headers: { location: `/p/${pm.slug}/${url.search}` } })
      }
      return this.handleProxyRoute(req, pm.slug, server, {
        prefix: `/p/${pm.slug}`,
        upstreamPath: pm.rest + url.search,
      })
    }
    if (url.pathname === "/ws") {
      const authStart = performance.now()
      const auth = this.authenticate(req)
      const authMs = Math.round((performance.now() - authStart) * 10) / 10
      if (!auth.ok) return this.authFailureResponse(auth)
      // Same rule as /ws/term: a cookie-authenticated socket must come from the app's own origin, so a
      // proxied page on `<slug>.<base>` (which gets the `Domain=.<base>` cookie) can't open it and, e.g.,
      // list any folder on the host with fs_sub. Native clients use a bearer token and are unaffected.
      // The request's own Host counts as same-origin too, so a LAN/localhost address that isn't the
      // configured public URL keeps working.
      if (!authedViaBearer(req) && !sameOriginOk(req, this.opts.publicUrl, this.getRelayUrl?.(), hostOrigin(req))) {
        return new Response("bad origin", { status: 403 })
      }
      const dev = auth.device
      const client = parseClientInfo(url.searchParams)
      // Card #54: the app's launch trace id, so the broker's half of its startup joins it.
      const perfTrace = url.searchParams.get("trace")?.slice(0, 40) || undefined
      const upgraded = server.upgrade(req, { data: { deviceName: dev.name, openedAt: Date.now(), surface: client.surface, perfTrace } as WSData })
      if (upgraded) {
        this.noteClientConnected(dev, client)
        if (this.opts.perf?.enabled()) {
          this.opts.perf.record({ event: "ws.upgrade", trace: perfTrace, req: url.searchParams.get("req")?.slice(0, 40) || undefined, device: dev.name, surface: client.surface, authMs })
        }
        return undefined  // 101 returned by Bun automatically
      }
      return new Response("upgrade failed", { status: 500 })
    }
    if (url.pathname === "/ws/term") {
      // Either ?session=<name> (a session-scoped terminal, incl. the agent pane)
      // or ?workspace=<id> (a plain shell in the workspace work directory).
      // Exactly one is accepted. Spec §7.3.
      const sessionName = url.searchParams.get("session") ?? ""
      const workspaceId = url.searchParams.get("workspace") ?? ""
      const kind = url.searchParams.get("kind") === "agent" ? "agent" : "scratch"
      const terminalId = kind === "agent"
        ? "agent"
        : ((url.searchParams.get("terminal") ?? "").replace(/[^A-Za-z0-9]/g, "").slice(0, 64) || "main")
      // NEW TERMINAL vs RECONNECT. `tmux new-session -A` conflated them, which
      // is how a reconnect to a terminal whose shell had exited came back alive
      // and empty with the exit never reported. The backend splits creation
      // from attachment, so the client has to say which it means:
      //
      //   ?create=1   a UI "new terminal"
      //   ?create=0   a reconnect; a missing terminal is an error, never a
      //               fresh shell
      //
      // Omitting it is what every client sends today, and it keeps the old
      // behaviour by the safest route available: attach first, create only if
      // there is genuinely nothing there. Plan 4 Task 1 is where the clients
      // start saying it and this default goes away.
      const createParam = url.searchParams.get("create")
      const intent = createParam === null
        ? undefined
        : (createParam === "1" || createParam === "true" ? "create" as const : "attach" as const)
      // WHICH WIRE. `?terminalProtocol=2` is the ordered revision-2 stream;
      // omitting it is the legacy framing, which lives only until Plan 4
      // Tasks 3-5 delete the last client that speaks it. A revision we do not
      // speak is refused BY NAME over the socket (below) rather than dropped,
      // because "your client is too old" is actionable and a closed socket
      // looks exactly like a network fault.
      const revisionChoice = parseTerminalRevision(url.searchParams.get("terminalProtocol"))
      const auth = this.authenticate(req)
      if (!auth.ok) return this.authFailureResponse(auth)
      const dev = auth.device

      // ORIGIN. The CSRF guard in `routeRequest` exempts websockets — "GET/WS
      // are exempt" — which was defensible when this socket carried a live
      // screen and no history. It does not carry a live screen and no history
      // any more: a revision-2 attach opens with the target's FULL SCROLLBACK
      // replayed (measured at ~797 KB against ~6.9 KB before), so one socket
      // opened by page JS reads back everything the user has typed and
      // everything their shell has printed.
      //
      // The same rule the mutating HTTP routes use, for the same reason and
      // with the same two exemptions:
      //
      //   * BEARER-AUTHED CLIENTS ARE SKIPPED. The native apps authenticate
      //     with `Authorization: Bearer` (`KtorTerminalTransport`), carry no
      //     ambient cookie, and there is nothing for a third party to ride.
      //   * A MISSING `Origin` IS ALLOWED, and here that is not the soft
      //     judgement it is for HTTP: a browser is REQUIRED to send `Origin`
      //     on a WebSocket handshake it opens (WHATWG WebSocket, step 10), so
      //     no header means no browser, which means no ambient cookie. The
      //     desktop and mobile clients are the ones that land here.
      //
      // WHAT THIS DOES NOT CLOSE, said plainly. In PATH proxy mode the broker
      // serves arbitrary proxied content at `/p/<slug>/…` on its OWN origin,
      // so JS in a proxied page sends an `Origin` that matches by construction
      // and this check waves it through. Subdomain mode is different — the
      // proxied page is on `<slug>.<base>`, which is not the app origin, so it
      // is rejected here even though the `Domain=.<base>` cookie is attached.
      // Closing the path-mode case means giving proxied content an origin of
      // its own, which is a structural change and not this one.
      if (!authedViaBearer(req) && !sameOriginOk(req, this.opts.publicUrl, this.getRelayUrl?.())) {
        return new Response("bad origin", { status: 403 })
      }

      if (sessionName && workspaceId) {
        return new Response("pass session or workspace, not both", { status: 400 })
      }

      // The scope key TerminalManager namespaces by, and the workdir it spawns in.
      let scopeKey: string
      if (workspaceId) {
        // An agent pane belongs to an agent, never to a workspace.
        if (kind === "agent") return new Response("agent terminal needs a session", { status: 400 })
        const wd = this.opts.getWorkspaceWorkdir?.(workspaceId)
        if (!wd) return new Response("workspace not found", { status: 404 })
        scopeKey = workspaceScope(workspaceId)
      } else {
        if (!sessionName || !this.opts.getSessionWorkdir?.(sessionName)) {
          return new Response("session not found", { status: 404 })
        }
        scopeKey = sessionName
      }

      let agentTarget: string | undefined
      if (kind === "agent") {
        agentTarget = await this.opts.getSessionTmuxTarget?.(sessionName)
        if (!agentTarget) return new Response("agent terminal unsupported", { status: 404 })
      }
      // An agent pane is a window inside the agent's own tmux: it has no
      // replay boundary and no size lease, so it cannot honour revision 2's
      // contract. Saying so is better than serving a stream that silently
      // never closes a replay.
      const revisionError = !revisionChoice.ok
        ? revisionChoice.message
        : (revisionChoice.revision === 2 && kind === "agent"
          ? "terminal protocol 2 is for workspace terminals; an agent pane has no replay boundary"
          : undefined)
      const upgraded = server.upgrade(req, {
        data: {
          deviceName: dev.name, openedAt: Date.now(), terminal: true, terminalKind: kind,
          terminalSession: scopeKey, terminalId, terminalAgentTarget: agentTarget, terminalIntent: intent,
          // This CONNECTION's viewer identity. Two tabs of one browser may show
          // one terminal; without it they share a viewer slot in
          // TerminalManager and each one's close tears down the other's.
          terminalViewerId: newTerminalViewerId(),
          terminalRevision: revisionChoice.ok ? revisionChoice.revision : 2,
          terminalRevisionError: revisionError,
        } as WSData,
      })
      if (upgraded) {
        this.recordFeature(featureForUpgrade(url.pathname), dev.token)
        return undefined
      }
      return new Response("upgrade failed", { status: 500 })
    }
    if (url.pathname === "/transcribe/stream") {
      const auth = this.authenticate(req)
      if (!auth.ok) return this.authFailureResponse(auth)
      const dev = auth.device
      if (!this.opts.openDictationStream) return new Response("not configured", { status: 503 })
      const dictationId = (url.searchParams.get("dictationId") ?? "").trim()
      if (!dictationId || dictationId.length > 100) return new Response("dictationId required", { status: 400 })
      const sessionId = url.searchParams.get("session")?.trim() || undefined
      const upgraded = server.upgrade(req, {
        data: { deviceName: dev.name, openedAt: Date.now(), dictation: { id: dictationId, ...(sessionId ? { sessionId } : {}) } } as WSData,
      })
      if (upgraded) {
        this.recordFeature(featureForUpgrade(url.pathname), dev.token)
        return undefined
      }
      return new Response("upgrade failed", { status: 500 })
    }
    if (url.pathname === "/ws/display") {
      const id = url.searchParams.get("id") ?? ""
      const auth = this.authenticate(req)
      if (!auth.ok) return this.authFailureResponse(auth)
      const dev = auth.device
      if (!id || this.opts.getDisplayPort?.(id) === undefined) {
        return new Response("display stream not found", { status: 404 })
      }
      const upgraded = server.upgrade(req, {
        data: { deviceName: dev.name, openedAt: Date.now(), display: true, displayStreamId: id } as WSData,
      })
      if (upgraded) {
        this.recordFeature(featureForUpgrade(url.pathname), dev.token)
        return undefined
      }
      return new Response("upgrade failed", { status: 500 })
    }
    if (url.pathname === "/ws/scrcpy") {
      const id = url.searchParams.get("id") ?? ""
      const auth = this.authenticate(req)
      if (!auth.ok) return this.authFailureResponse(auth)
      const dev = auth.device
      if (!id || this.opts.getScrcpy?.(id) === undefined) {
        return new Response("scrcpy stream not found", { status: 404 })
      }
      const upgraded = server.upgrade(req, {
        data: { deviceName: dev.name, openedAt: Date.now(), scrcpy: true, displayStreamId: id } as WSData,
      })
      if (upgraded) {
        this.recordFeature(featureForUpgrade(url.pathname), dev.token)
        return undefined
      }
      return new Response("upgrade failed", { status: 500 })
    }
    if (!this.opts.telemetry) return this.routeRequest(req)
    const featureCtx = featureNeedsBody(req.method, url.pathname) ? await this.peekFeatureContext(req, url.pathname) : {}
    const res = await this.routeRequest(req)
    if (res.status < 400) {
      const use = featureForRequest(req.method, url.pathname, featureCtx)
      if (use) {
        const auth = this.authenticate(req)
        if (auth.ok) this.recordFeature(use, auth.device.token)
      }
    }
    return res
  }

  // ── Telemetry (TELEMETRY.md) ────────────────────────────────────────────
  // Last app surface each device connected /ws with (by token for HTTP, by name for inbound
  // messages). Memory only; the only thing that ever leaves is the closed `surface` enum.
  private readonly surfaceByToken = new Map<string, Surface>()
  private readonly surfaceByDeviceName = new Map<string, Surface>()
  // Devices minted by /pair/claim whose first /ws connect is reported as pair.device.
  private readonly newlyPairedTokens = new Set<string>()

  private noteClientConnected(dev: { name: string; token: string }, client: ReturnType<typeof parseClientInfo>): void {
    if (!client.surface) return
    this.surfaceByToken.set(dev.token, client.surface)
    this.surfaceByDeviceName.set(dev.name, client.surface)
    const t = this.opts.telemetry
    if (!t) return
    t.record("client.connected", client)
    if (this.newlyPairedTokens.delete(dev.token)) t.record("feature.used", { feature: "pair.device", variant: client.surface })
  }

  /**
   * A renamed device's open sockets still carry its old name, which its next upload would no longer match:
   * they reconnect as the new name (#97). Terminal and display sockets keep their old name until they close.
   */
  private onDeviceRenamed(from: string, to: string): void {
    const surface = this.surfaceByDeviceName.get(from)
    if (surface) { this.surfaceByDeviceName.delete(from); this.surfaceByDeviceName.set(to, surface) }
    for (const c of [...this.wsConnections]) {
      if (c.deviceName !== from) continue
      const d = c.ws.data
      if (d.terminal || d.display || d.scrcpy) continue
      try { c.ws.close(WS_CLOSE_RESYNC, "device renamed") } catch { /* already closing */ }
    }
  }

  /** The app a device last connected from, for turn.requested. Undefined when it never said. */
  surfaceForDevice(deviceName: string): Surface | undefined {
    return this.surfaceByDeviceName.get(deviceName)
  }

  private recordFeature(use: FeatureUse | undefined, token: string): void {
    if (!use || !this.opts.telemetry) return
    const surface = this.surfaceByToken.get(token)
    this.opts.telemetry.record("feature.used", { ...use, ...(surface ? { surface } : {}) })
  }

  private recordFrameFeature(ws: import("bun").ServerWebSocket<WSData>, use: FeatureUse & { agent?: AgentKind }): void {
    this.opts.telemetry?.record("feature.used", { ...use, ...(ws.data.surface ? { surface: ws.data.surface } : {}) })
  }

  /** Read only the closed values a feature needs, from a clone, so the route still gets the body. */
  private async peekFeatureContext(req: Request, path: string): Promise<FeatureContext> {
    try {
      const b = (await req.clone().json()) as Record<string, unknown>
      if (path === "/sessions") return { worktree: b?.worktree === true }
      if (path.endsWith("/mute")) return { muted: !!b?.muted }
      const conn = this.opts.getForgeConnections?.().find((c) => c.id === b?.connectionId)
      return conn ? { forgeKind: conn.kind } : {}
    } catch { return {} }
  }

  private onWsOpen(ws: import("bun").ServerWebSocket<WSData>): void {
    this.wsConnections.add({ ws, deviceName: ws.data.deviceName })
    this.pushWatch?.connected(ws.data.deviceName, ws.data.surface)
  }

  // Lazily create the per-connection LSP bridge, stored on ws.data so its
  // language-server child processes live and die with this socket.
  private lspFor(ws: import("bun").ServerWebSocket<WSData>): LspConnection {
    let conn = (ws.data as any)._lsp as LspConnection | undefined
    if (!conn) {
      conn = new LspConnection({
        send: (frame) => { try { ws.send(JSON.stringify(frame)) } catch {} },
        getWorkdir: (session) => this.opts.getSessionWorkdir?.(session),
        getEditorConfig: () => this.opts.getEditorConfig?.() ?? { lsp: { servers: {} } },
        log: (event, data) => log.info(event, data),
      })
      ;(ws.data as any)._lsp = conn
    }
    return conn
  }

  private onWsClose(ws: import("bun").ServerWebSocket<WSData>): void {
    this.fss.dropSocket(ws)
    const liveSocket = this.liveSockets.get(ws)
    if (liveSocket) this.live.leave(liveSocket)
    ;((ws.data as any)?._lsp as LspConnection | undefined)?.dispose()
    for (const c of this.wsConnections) {
      if (c.ws === ws) { this.wsConnections.delete(c); break }
    }
    this.opts.viewingTracker?.clear(ws.data.deviceName)
    if (!ws.data.terminal && !ws.data.display && !ws.data.scrcpy && ![...this.wsConnections].some((c) => c.deviceName === ws.data.deviceName && !c.ws.data.terminal && !c.ws.data.display && !c.ws.data.scrcpy)) {
      this.browser.onDeviceGone(ws.data.deviceName)
    }
  }

  /** #191: one frame to every app socket of one device (not its terminal or display sockets). False: none open. */
  private sendToDevice(deviceName: string, frame: object): boolean {
    const data = JSON.stringify(frame)
    let sent = false
    for (const c of this.wsConnections) {
      if (c.deviceName !== deviceName) continue
      const d = c.ws.data
      if (d.terminal || d.display || d.scrcpy) continue
      try { c.ws.send(data); sent = true } catch { /* closing */ }
    }
    return sent
  }

  /** Bytes out, plus the drain promise that turns a congested socket into
   * backpressure on the target instead of a queue in the broker. */
  private sendTerminalBytes(ws: import("bun").ServerWebSocket<WSData>, data: Uint8Array): Promise<void> | void {
    try { ws.sendBinary(data) } catch { return }
    if (ws.getBufferedAmount() > TERMINAL_BP_HIGH_WATER) {
      const d = ws.data._termDrain ?? makeDeferred()
      ws.data._termDrain = d
      return d.promise
    }
  }

  /**
   * REVISION 2. One lane owns the socket, and the backend's events are the
   * only thing that writes to it — no reset invented here at open time, no
   * second callback that could overtake the bytes it invalidates.
   */
  private async onTerminalWsOpenV2(ws: import("bun").ServerWebSocket<WSData>): Promise<void> {
    const lane = new TerminalFrameLane({
      text: (payload) => { try { ws.send(payload) } catch {} },
      binary: (bytes) => this.sendTerminalBytes(ws, bytes),
      close: (code, reason) => { try { ws.close(code, reason.slice(0, 120)) } catch {} },
    }, ws.data.terminalViewerId ?? newTerminalViewerId())
    ws.data._termLane = lane

    const refuse = (code: string, recoverable: boolean, message: string) => lane.failure(code, recoverable, message)
    if (ws.data.terminalRevisionError) {
      await refuse("protocol-unsupported", false, ws.data.terminalRevisionError)
      return
    }
    const tm = this.opts.terminalManager
    if (!tm) { await refuse("backend-unavailable", false, "terminal not configured"); return }
    const sessionName = ws.data.terminalSession!
    const terminalId = ws.data.terminalId!
    const scope = parseScope(sessionName)
    const workdir = scope.kind === "workspace"
      ? this.opts.getWorkspaceWorkdir?.(scope.id)
      : this.opts.getSessionWorkdir?.(scope.id)
    if (!workdir) { await refuse("target-not-found", false, "session not found"); return }

    await lane.ready()
    // A session born asleep gets its folder on its first wake: its terminal waits for it (card #75).
    await this.opts.folderReady?.(workdir)
    let result: Awaited<ReturnType<typeof tm.attach>>
    try {
      result = await tm.attach({
        deviceName: ws.data.deviceName,
        viewerId: ws.data.terminalViewerId,
        sessionName,
        terminalId,
        workdir,
        cols: 80,
        rows: 24,
        kind: "scratch",
        intent: ws.data.terminalIntent,
        // The single ordered lane. Every frame this connection will ever send
        // after `ready` is produced here, from a backend event.
        onEvent: (event) => lane.event(event),
        // Unused on this path (onEvent takes precedence) but the manager's
        // interface still requires them.
        onData: () => {},
        onExit: () => {},
      })
    } catch (error) {
      // A helper we could not reach is a FAILURE, not a shell that exited:
      // one reconnects, the other closes the tab.
      const message = error instanceof Error ? error.message : String(error)
      const code = (error as { code?: string })?.code
      const recoverable = (error as { recoverable?: boolean })?.recoverable
      await refuse(typeof code === "string" ? code : "backend-unavailable", recoverable === true, message)
      return
    }
    if (!result.ok) {
      await refuse(result.code ?? "backend-unavailable", result.recoverable === true, result.error)
    }
  }

  private async onTerminalWsOpen(ws: import("bun").ServerWebSocket<WSData>): Promise<void> {
    if (ws.data.terminalRevision === 2 || ws.data.terminalRevisionError) {
      await this.onTerminalWsOpenV2(ws)
      return
    }
    const tm = this.opts.terminalManager
    if (!tm) { ws.close(1011, "terminal not configured"); return }
    const sessionName = ws.data.terminalSession!
    const terminalId = ws.data.terminalId!
    const scope = parseScope(sessionName)
    const workdir = scope.kind === "workspace"
      ? this.opts.getWorkspaceWorkdir?.(scope.id)
      : this.opts.getSessionWorkdir?.(scope.id)
    if (!workdir) { ws.close(1011, "session not found"); return }
    // REVISION 1 ONLY. This reset is the channel's own invention, sent outside
    // the backend's ordering and carrying no epoch — which is exactly why
    // revision 2 has none: there, every frame comes from a backend event
    // through the lane. It stays here because a revision-1 client has no other
    // way to learn that the screen it is about to be handed is a fresh one,
    // and it goes when the last such client does (Plan 4 Tasks 3-5).
    try {
      ws.send(JSON.stringify({ type: "reset" }))
    } catch {
      try { ws.close(1011, "terminal reset failed") } catch {}
      return
    }
    await this.opts.folderReady?.(workdir)
    let result: Awaited<ReturnType<typeof tm.attach>>
    try {
      result = await tm.attach({
        deviceName: ws.data.deviceName,
        viewerId: ws.data.terminalViewerId,
        sessionName,
        terminalId,
        workdir,
        cols: 80,
        rows: 24,
        kind: ws.data.terminalKind ?? "scratch",
        agentTarget: ws.data.terminalAgentTarget,
        intent: ws.data.terminalIntent,
        // The backing target re-synchronised (a new replay epoch): everything
        // drawn so far is void. Same frame the open above sends, so no client
        // needs to learn anything new to stop drawing over a stale screen.
        onReset: () => { try { ws.send(JSON.stringify({ type: "reset" })) } catch {} },
        onData: (data) => this.sendTerminalBytes(ws, data),
        onExit: (code) => { try { ws.send(JSON.stringify({ type: "exit", code })); ws.close() } catch {} },
        onFailure: (reason) => { try { ws.close(1011, reason.slice(0, 120)) } catch {} },
      })
    } catch (error) {
      const reason = error instanceof Error ? error.message : String(error)
      try { ws.send(JSON.stringify({ type: "error", reason })) } catch {}
      try { ws.close(1011, reason.slice(0, 120)) } catch {}
      return
    }
    if (!result.ok) {
      try { ws.send(JSON.stringify({ type: "error", reason: result.error })) } catch {}
      try { ws.close(1011, result.error.slice(0, 120)) } catch {}
    }
  }

  private onTerminalWsMessage(ws: import("bun").ServerWebSocket<WSData>, msg: string | Buffer | ArrayBuffer): void {
    const tm = this.opts.terminalManager
    if (!tm) return
    const sessionName = ws.data.terminalSession!
    const terminalId = ws.data.terminalId!
    const viewerId = ws.data.terminalViewerId
    const lane = ws.data._termLane
    if (lane) {
      // A LANE THAT IS OVER TAKES NOTHING. `lane.finished` is set by the
      // `failure`/`exit` that ended this connection — including the
      // `protocol-unsupported` refusal sent to a client whose revision we do
      // not speak, before it was ever attached to anything. That client was
      // told "no" and its socket is closing, and `{"type":"close"}` from it
      // still reached `tm.close`, which DESTROYS the target: a client too old
      // to be served could still kill a shell two other viewers were watching.
      if (lane.finished) {
        log.debug("terminal_frame_after_end", { device: ws.data.deviceName })
        return
      }
      // Revision 2. Binary is user input — typing is typing, it reaches the
      // pty from any viewer and never moves size ownership.
      if (typeof msg !== "string") {
        tm.write(ws.data.deviceName, sessionName, terminalId, toBytes(msg), viewerId)
        return
      }
      const decoded = decodeClientControl(msg)
      if (!decoded.ok) {
        log.debug("terminal_frame_refused", { device: ws.data.deviceName, reason: decoded.reason })
        return
      }
      const frame = decoded.frame
      switch (frame.type) {
        case "resize":
          tm.resize(ws.data.deviceName, sessionName, terminalId, frame.cols, frame.rows, viewerId)
          return
        case "focus":
          tm.focus(ws.data.deviceName, sessionName, terminalId, frame.focused,
            frame.cols || undefined, frame.rows || undefined, viewerId)
          return
        case "reply": {
          // A REPLY, not typing. It is owner-only and epoch-bound, and the
          // lane is what remembers both — a stale one is dropped here rather
          // than typed into the shell. Nothing is sent back: the viewer was
          // told it did not own the answer before it produced one, so a drop
          // is not news and certainly not a retry signal.
          if (!lane.acceptsReply(frame)) {
            log.debug("terminal_reply_dropped", { device: ws.data.deviceName, epoch: frame.epoch })
            return
          }
          const bytes = decodeReplyPayload(frame.data)
          if (!bytes) return
          tm.reply(ws.data.deviceName, sessionName, terminalId, bytes, viewerId)
          return
        }
        case "close":
          void tm.close(sessionName, terminalId)
          try { ws.close() } catch {}
          return
      }
      return
    }
    if (typeof msg === "string") {
      try {
        const frame = JSON.parse(msg)
        // `dimension`, not `typeof === "number"`. This branch is revision 1 and
        // it was reading geometry with a bare type test, so it accepted 1e9,
        // 2 ** 40 and -0 alike and handed them straight to a backend — the same
        // values `decodeClientControl` refuses on the revision-2 path beside it.
        // A bound that one of two doors enforces is not a bound.
        if (frame.type === "resize") {
          const cols = dimension(frame.cols)
          const rows = dimension(frame.rows)
          if (cols !== null && rows !== null) {
            tm.resize(ws.data.deviceName, sessionName, terminalId, cols, rows, viewerId)
          }
        } else if (frame.type === "focus" && typeof frame.focused === "boolean") {
          tm.focus(
            ws.data.deviceName,
            sessionName,
            terminalId,
            frame.focused,
            dimension(frame.cols) ?? undefined,
            dimension(frame.rows) ?? undefined,
            viewerId,
          )
        } else if (frame.type === "close") {
          // Explicit close: destroy the backing target, then drop the socket.
          void tm.close(sessionName, terminalId)
          try { ws.close() } catch {}
        }
      } catch {}
      return
    }
    tm.write(ws.data.deviceName, sessionName, terminalId, toBytes(msg), viewerId)
  }

  private onTerminalWsClose(ws: import("bun").ServerWebSocket<WSData>): void {
    // Wake a paused pumpOutput so it can observe the (about-to-be-killed) stream
    // ending — otherwise it would await a drain that never comes.
    const d = ws.data._termDrain
    if (d) { ws.data._termDrain = undefined; d.resolve() }
    // Socket dropped (reload / nav / network): DETACH — the backing target lives on.
    this.opts.terminalManager?.detach(ws.data.deviceName, ws.data.terminalSession!, ws.data.terminalId!,
      ws.data.terminalViewerId)
  }

  // A streamed dictation: binary frames are mic audio, text frames are JSON control messages.
  private onDictationWsOpen(ws: import("bun").ServerWebSocket<WSData>): void {
    const d = ws.data.dictation!
    try {
      ws.data._dictation = this.opts.openDictationStream!({
        dictationId: d.id,
        ...(d.sessionId ? { sessionId: d.sessionId } : {}),
        send: (event) => { try { ws.send(JSON.stringify(event)) } catch { /* socket gone */ } },
        close: () => { try { ws.close() } catch { /* already closed */ } },
      })
    } catch (err: any) {
      log.warn("dictation_stream_open_failed", { dictationId: d.id, err: err?.message ?? String(err) })
      try { ws.send(JSON.stringify({ type: "error", message: "dictation stream unavailable", fatal: true })) } catch { /* gone */ }
      ws.close(1011, "dictation stream unavailable")
    }
  }

  private onDictationWsMessage(ws: import("bun").ServerWebSocket<WSData>, msg: string | Buffer): void {
    const h = ws.data._dictation
    if (!h) return
    if (typeof msg === "string") {
      let m: unknown
      try { m = JSON.parse(msg) } catch { return }
      if (m && typeof m === "object") h.control(m as { type?: unknown; text?: unknown; seq?: unknown })
      return
    }
    h.audio(new Uint8Array(msg.buffer, msg.byteOffset, msg.byteLength))
  }

  private onDictationWsClose(ws: import("bun").ServerWebSocket<WSData>): void {
    const h = ws.data._dictation
    ws.data._dictation = undefined
    h?.closed()
  }

  private onDisplayWsOpen(ws: import("bun").ServerWebSocket<WSData>): void {
    const id = ws.data.displayStreamId!
    const port = this.opts.getDisplayPort?.(id)
    if (port === undefined) { ws.close(1011, "display stream not found"); return }
    Bun.connect({
      hostname: "127.0.0.1",
      port,
      socket: {
        data: (_sock, data) => { try { ws.sendBinary(data) } catch {} },
        close: () => { try { ws.close() } catch {} },
        error: () => { try { ws.close() } catch {} },
      },
    }).then((sock) => {
      this.displaySockets.set(ws, sock)
    }).catch(() => { try { ws.close(1011, "upstream connect failed") } catch {} })
  }

  private onDisplayWsMessage(ws: import("bun").ServerWebSocket<WSData>, msg: string | Buffer | ArrayBuffer): void {
    const sock = this.displaySockets.get(ws)
    if (!sock) return
    const data = typeof msg === "string"
      ? new TextEncoder().encode(msg)
      : msg instanceof ArrayBuffer ? new Uint8Array(msg) : new Uint8Array(msg.buffer, msg.byteOffset, msg.byteLength)
    try { sock.write(data) } catch {}
  }

  private onDisplayWsClose(ws: import("bun").ServerWebSocket<WSData>): void {
    const sock = this.displaySockets.get(ws)
    if (sock) { try { sock.end() } catch {} this.displaySockets.delete(ws) }
  }

  private onScrcpyWsOpen(ws: import("bun").ServerWebSocket<WSData>): void {
    const id = ws.data.displayStreamId!
    const inst = this.opts.getScrcpy?.(id)
    if (!inst) { ws.close(1011, "scrcpy stream not found"); return }
    ws.send(JSON.stringify({ type: "init", codec: "avc", width: inst.width, height: inst.height }))
    // scrcpy only emits frames on screen change; replay the cached config + last
    // keyframe immediately so an idle/static screen paints instantly on connect.
    if (inst.configData && inst.lastKeyFrame) {
      const payload = new Uint8Array(inst.configData.length + inst.lastKeyFrame.length)
      payload.set(inst.configData, 0)
      payload.set(inst.lastKeyFrame, inst.configData.length)
      const msg = new Uint8Array(1 + payload.length)
      msg[0] = 0x01 // keyframe flag
      msg.set(payload, 1)
      try { ws.sendBinary(msg) } catch {}
    }
    inst.onAccessUnit((au) => {
      if ((ws.data as any)._scrcpyClosed) return
      // WebCodecs annexB: skip standalone config AUs; the decoder gets SPS/PPS
      // prepended on each keyframe instead.
      if (au.config) return
      const config = inst.configData
      const payload = au.keyFrame && config
        ? (() => { const m = new Uint8Array(config.length + au.data.length); m.set(config); m.set(au.data, config.length); return m })()
        : au.data
      const msg = new Uint8Array(1 + payload.length)
      msg[0] = au.keyFrame ? 0x01 : 0x00
      msg.set(payload, 1)
      try { ws.sendBinary(msg) } catch {}
    })
  }

  private onScrcpyWsMessage(ws: import("bun").ServerWebSocket<WSData>, msg: string | Buffer | ArrayBuffer): void {
    if (typeof msg !== "string") return
    const inst = this.opts.getScrcpy?.(ws.data.displayStreamId!)
    if (!inst) return
    let frame: any
    try { frame = JSON.parse(msg) } catch { return }
    if (frame.type === "touch") {
      const bytes = encodeTouch({
        action: frame.action as TouchAction,
        x: frame.x,
        y: frame.y,
        width: frame.width,
        height: frame.height,
      })
      inst.sendControl(bytes)
      return
    }
    if (frame.type === "text" && typeof frame.text === "string") {
      inst.sendControl(encodeText(frame.text))
      return
    }
    if (frame.type === "key" && typeof frame.key === "string") {
      const code = SCRCPY_KEYCODES[frame.key]
      if (code === undefined) return
      inst.sendControl(encodeKey(code, frame.action ?? 0))
      return
    }
  }

  private onScrcpyWsClose(ws: import("bun").ServerWebSocket<WSData>): void {
    // Teardown of the stream is owned by the DisplayManager, not the ws.
    // Just stop forwarding access units to this (now-dead) socket.
    ;(ws.data as any)._scrcpyClosed = true
  }

  /** Sleep is not silence: the heartbeat's own wall-clock gap check (see `pingAll`). */
  private readonly heartbeatGap = new TickGap(HEARTBEAT_MS)

  /** Exposed for tests: one heartbeat at [now]. */
  pingAll(now = Date.now()): void {
    // After a sleep, no client could have answered: move every pong baseline forward by the slept
    // time instead of closing every socket on the first tick after the wake.
    const slept = this.heartbeatGap.gap(now)
    if (slept > 0) {
      for (const c of this.wsConnections) {
        c.ws.data.lastPongAt = (c.ws.data.lastPongAt ?? c.ws.data.openedAt) + slept
      }
    }
    for (const c of [...this.wsConnections]) {
      const lastPong = c.ws.data.lastPongAt ?? c.ws.data.openedAt
      if (now - lastPong > 60_000) {
        try { c.ws.close() } catch {}
        continue
      }
      try { c.ws.send(JSON.stringify({ type: "ping" })) } catch {}
    }
  }

  private async onWsMessage(ws: import("bun").ServerWebSocket<WSData>, raw: string): Promise<void> {
    let frame: any
    try { frame = JSON.parse(raw) } catch { ws.send(JSON.stringify({ type: "error", reason: "bad json" })); return }
    if (frame.type === "pong") {
      ws.data.lastPongAt = Date.now()
      return
    }
    if (frame.type === "subscribe") {
      // Card #54: each phase of the build is timed; with tracing on the total, the phases and the
      // size land in the perf log under the app's trace id (`trace`/`req` on the subscribe).
      const perf = this.opts.perf?.enabled() ? this.opts.perf : undefined
      const laps = lapTimer()
      const sessions = this.opts.getSessionsSnapshot()
      laps.lap("sessions")
      const logs: Record<string, unknown[]> = {}
      const activity: Record<string, unknown[]> = {}
      const bgTasks: Record<string, unknown[]> = {}
      const subagents: Record<string, unknown[]> = {}
      const councils: Record<string, unknown[]> = {}
      const agentState: Record<string, unknown> = {}
      const commands: Record<string, unknown[]> = {}
      const commandsResolved: Record<string, boolean> = {}
      // A client that sends `logTail` only needs the newest few entries for sessions it isn't
      // showing (sidebar preview + unread); it lists the ones it shows in `fullLogs` and fetches
      // the rest over GET /sessions/:id/messages when opened. A client that sends neither gets
      // full logs. `partialLogs` names every session that may have been cut short.
      const logTail = Number.isInteger(frame.logTail) && frame.logTail >= 1 ? frame.logTail as number : undefined
      const fullLogs = new Set<string>(Array.isArray(frame.fullLogs) ? frame.fullLogs.filter((x: unknown) => typeof x === "string") : [])
      const partialLogs: string[] = []
      // `trimExtras` (with `logTail`): activity and slash commands only matter inside an open
      // chat, so sessions outside `fullLogs` get neither; the client loads them over
      // GET /sessions/:id/chat-extras when the chat opens. `partialExtras` names those sessions.
      const trimExtras = logTail !== undefined && frame.trimExtras === true
      const partialExtras: string[] = []
      // `slimSubagents` (with `trimExtras`, card #54): a chat not on screen gets only its RUNNING
      // subagents — the sidebar shows a running count — and its full list over chat-extras when
      // opened. Finished ones carried up to 8,000-char prompts and results: ~860 KB of 2.3 MB.
      const slimSubagents = trimExtras && frame.slimSubagents === true
      // `lazyArchived` (card #54): no archived workspaces (or their project links) here; the app
      // fetches `/archived-workspaces?slim=1` after the snapshot, off its first screen's path.
      const lazyArchived = frame.lazyArchived === true
      // Card #76: `streams: 1` asks for replies while they are written (reply_stream frames) for the chats
      // this socket shows. Old apps never ask, so they never get them.
      const liveSocket = typeof frame.streams === "number" && frame.streams >= 1 ? this.liveSocket(ws) : undefined
      if (liveSocket) this.live.join(liveSocket)
      for (const s of sessions) {
        const sessionKey = s.id ?? s.name
        if (logTail !== undefined && !fullLogs.has(sessionKey)) {
          const tail = this.opts.getSessionLog(sessionKey, logTail)
          logs[sessionKey] = tail
          if (tail.length >= logTail) partialLogs.push(sessionKey)
        } else {
          logs[sessionKey] = this.opts.getSessionLog(sessionKey)
        }
        bgTasks[sessionKey] = this.opts.getSessionBgTasks?.(sessionKey) ?? []
        // Small and needed by the session list (running badges), so never trimmed.
        const sessionSubagents = this.opts.getSessionSubagents?.(sessionKey) ?? []
        subagents[sessionKey] = slimSubagents && !fullLogs.has(sessionKey)
          ? sessionSubagents.filter((s) => (s as { status?: unknown }).status === "running")
          : sessionSubagents
        councils[sessionKey] = this.opts.getSessionCouncils?.(sessionKey) ?? []
        agentState[sessionKey] = this.opts.getSessionAgentState?.(sessionKey)
        if (trimExtras && !fullLogs.has(sessionKey)) {
          partialExtras.push(sessionKey)
        } else {
          activity[sessionKey] = this.opts.getSessionActivity?.(sessionKey) ?? []
          commands[sessionKey] = this.opts.getSessionCommands?.(sessionKey) ?? []
          commandsResolved[sessionKey] = this.opts.getSessionCommandsResolved?.(sessionKey) ?? false
        }
      }
      laps.lap("perSession")
      await this.opts.enrichAttachments?.(Object.values(logs).flat())
      laps.lap("attachments")
      const proxies = this.opts.listProxies?.() ?? []
      const displays = this.opts.listDisplays?.() ?? []
      const workspaces = this.opts.listWorkspaces?.() ?? []
      laps.lap("workspaces")
      // `slimArchived`: an archived workspace's views and layout are only needed once it is
      // restored, and restoring sends the full record (`workspace_added`). ~40% of the list.
      const archivedWorkspaces = lazyArchived ? undefined : (this.opts.listArchivedWorkspaces?.() ?? []).map((w) => {
        if (frame.slimArchived !== true) return w
        const { views: _views, layout: _layout, ...rest } = w as Record<string, unknown>
        return rest
      })
      laps.lap("archivedWorkspaces")
      const projects = this.opts.listProjectCatalog?.() ?? []
      const projectMembership = this.opts.getProjectMembership?.(lazyArchived ? { includeArchived: false } : undefined) ?? {}
      laps.lap("projects")
      const onboarded = this.opts.getAppConfig?.()?.onboarded ?? false
      const reads = this.opts.getReads?.() ?? {}
      const drafts = this.opts.getDrafts?.() ?? {}
      const requests: Record<string, unknown[]> = {}
      for (const s of sessions) {
        const sessionKey = s.id ?? s.name
        requests[sessionKey] = this.opts.getSessionRequests?.(sessionKey) ?? []
      }
      const permissionModes = permissionCatalog()
      laps.lap("rest")
      // Card #62: the optional frames this broker takes. An older one answers a frame it doesn't know with an
      // error, which an app would show, so an app sends one of these only to a broker that lists it here.
      const accepts = ACCEPTED_OPTIONAL_FRAMES
      const snapshot = { type: "snapshot", accepts, sessions, logs, activity, bgTasks, subagents, councils, agentState, proxies, displays, workspaces, ...(lazyArchived ? { archivedLazy: true } : { archivedWorkspaces }), projects, projectMembership, commands, commandsResolved, homeDir: home(), muxHome: resolve(MUX_HOME), onboarded, reads, drafts, requests, permissionModes, ...(logTail !== undefined ? { partialLogs } : {}), ...(trimExtras ? { partialExtras } : {}), ...(liveSocket ? { streams: this.live.snapshot(liveSocket, logTail !== undefined ? fullLogs : sessions.map((s) => s.id ?? s.name)) } : {}), ...(perf ? { perf: true } : {}) }
      const text = JSON.stringify(snapshot)
      laps.lap("stringify")
      const sent = ws.send(text)
      laps.lap("send")
      // Right after the snapshot, so every (re)connect learns whether this computer can run agents.
      const requirements = this.opts.getHostRequirements?.()
      if (requirements) ws.send(JSON.stringify({ type: "host_requirements", requirements }))
      const keepAwake = this.opts.getKeepAwake?.()
      if (keepAwake) ws.send(JSON.stringify({ type: "keep_awake", keepAwake }))
      // #190: notifications seen on another device while this one was away: it takes them off now.
      const cleared = this.opts.takeNotificationClears?.(ws.data.deviceName)
      if (cleared?.length) ws.send(JSON.stringify({ type: "notifications_cleared", keys: cleared }))
      if (perf) {
        // After the send, so measuring what the bytes are made of never delays the app.
        const keyBytes = Object.fromEntries(Object.entries(snapshot).map(([k, v]) => [k, JSON.stringify(v)?.length ?? 0]))
        perf.record({
          event: "snapshot.built",
          trace: (typeof frame.trace === "string" ? frame.trace.slice(0, 40) : undefined) ?? ws.data.perfTrace,
          req: typeof frame.req === "string" ? frame.req.slice(0, 40) : undefined,
          device: ws.data.deviceName,
          surface: ws.data.surface,
          sessions: sessions.length,
          workspaces: workspaces.length,
          archivedWorkspaces: archivedWorkspaces?.length ?? "lazy",
          trimmed: logTail !== undefined,
          bytes: text.length,
          sent,
          ms: laps.total(),
          laps: laps.laps,
          keyBytes,
        })
      }
      return
    }
    if (frame.type === "ping") {
      ws.send(JSON.stringify({ type: "pong" }))
      return
    }
    // Card #62: `live` asks for these chats' live text without showing them: the assistant overlay floats its
    // Agent's reply over other apps as it is written. It replaces the last such set. Unlike `viewing` it is
    // presence for nothing (the overlay is not a chat on screen), so nothing is read and pushes still go out.
    if (frame.type === "live") {
      const sessions = Array.isArray(frame.sessions)
        ? frame.sessions.filter((s: unknown): s is string => typeof s === "string" && s.length > 0)
        : []
      this.pinLive(ws, sessions)
      return
    }
    // #191: a device's drivable tabs, a command's result, the user pressing Stop on a tab a session used.
    if (frame.type === "browser_live") { this.browser.onLive(ws.data.deviceName, frame); return }
    if (frame.type === "browser_result") { this.browser.onResult(ws.data.deviceName, frame); return }
    if (frame.type === "browser_stop") { this.browser.onStop(ws.data.deviceName, frame); return }
    if (frame.type === "viewing") {
      const visible = typeof frame.visible === "boolean" ? frame.visible : undefined
      if (visible) this.browser.touch(ws.data.deviceName)
      if (visible === undefined) {
        log.warn("ws.viewing.bad_frame", { device: ws.data.deviceName })
        return
      }
      // Multi-chat form: a client showing several chats at once (the desktop
      // workspace layout) sends the whole set in ONE frame. Single-session
      // clients keep sending `session` and keep replace-on-true semantics.
      if (Array.isArray(frame.sessions)) {
        const many = frame.sessions.filter((s: unknown): s is string => typeof s === "string" && s.length > 0)
        this.opts.viewingTracker?.setSessions(ws.data.deviceName, many, visible)
        this.watchLive(ws, visible ? many : [])
        if (visible) for (const s of many) this.opts.markRead?.(s)
        return
      }
      const session = typeof frame.session === "string" || frame.session === null ? frame.session : undefined
      if (session === undefined) {
        log.warn("ws.viewing.bad_frame", { device: ws.data.deviceName })
        return
      }
      this.opts.viewingTracker?.update(ws.data.deviceName, { session, visible })
      this.watchLive(ws, session === null ? [] : visible ? [session] : (this.liveShown.get(ws) ?? []).filter((s) => s !== session))
      // A visible device sitting on an exact session has read it up to its
      // newest message. (Sitting on the list, session===null, does not count.)
      if (visible && typeof session === "string") this.opts.markRead?.(session)
      return
    }
    if (frame.type === "draft_set" && typeof frame.session === "string" && typeof frame.text === "string") {
      // Empty text is a clear — normalize so an empty draft never lingers.
      if (frame.text.length === 0) {
        this.opts.setDraft?.(frame.session, null)
        this.broadcastToOthers({ type: "draft_clear", session: frame.session }, ws)
      } else {
        this.opts.setDraft?.(frame.session, frame.text)
        this.broadcastToOthers({ type: "draft_set", session: frame.session, text: frame.text }, ws)
      }
      return
    }
    if (frame.type === "draft_clear" && typeof frame.session === "string") {
      this.opts.setDraft?.(frame.session, null)
      this.broadcastToOthers({ type: "draft_clear", session: frame.session }, ws)
      return
    }
    if (frame.type === "send" && frame.session && frame.op === "reply") {
      // #104: a click in an html card. Only an existing card of this session may speak, once a second, in 2000 characters.
      const fromCardId = frame.args?.from_card?.id
      let fromCard: { id: string; title: string } | undefined
      if (frame.args?.from_card !== undefined) {
        // A refusal names the send it refuses, so the card can tell its page why.
        const refuse = (reason: string) => ws.send(JSON.stringify({ type: "error", reason, ...cardSendId(frame.client_message_id) }))
        const ok = this.cardSends.check(String(frame.session), fromCardId, frame.args?.text)
        if (!ok.ok) {
          refuse(ok.reason)
          return
        }
        if (Array.isArray(frame.args?.attachments) && frame.args.attachments.length > 0) {
          refuse("a card message carries no attachments")
          return
        }
        fromCard = { id: fromCardId, title: ok.title }
      }
      const requestedIds: string[] = Array.isArray(frame.args?.attachments) ? frame.args.attachments : []
      const sent = await this.acceptSend(ws.data.deviceName, String(frame.session), {
        text: frame.args?.text, attachmentIds: requestedIds, clientMessageId: clientMessageIdOf(frame.client_message_id), fromCard,
      })
      if (!sent.ok) {
        ws.send(JSON.stringify({ type: "error", reason: sent.reason }))
        return
      }
      // The draft just became a real message — clear it for this session on the
      // user's other devices too (the sender's composer already cleared locally).
      this.opts.setDraft?.(frame.session, null)
      this.broadcastToOthers({ type: "draft_clear", session: frame.session }, ws)
      return
    }
    if (frame.type === "set_permission_mode" && frame.session && typeof frame.mode === "string") {
      if (!this.opts.switchPermissionMode) {
        ws.send(JSON.stringify({ type: "error", reason: "permission mode not available" }))
        return
      }
      const result = await this.opts.switchPermissionMode(frame.session, frame.mode)
      if (!result.ok) ws.send(JSON.stringify({ type: "error", reason: result.error }))
      else if (result.applied === "next-turn") {
        ws.send(JSON.stringify({ type: "error", reason: "Applies from the next turn" }))
      }
      if (result.ok) {
        const agent = this.opts.getSessionAgent?.(frame.session)?.agent
        if (agent) this.recordFrameFeature(ws, { feature: "permission_mode.set", variant: frame.mode, agent })
      }
      return
    }
    if (frame.type === "request_respond" && frame.session && frame.requestId) {
      if (process.env.MUX_TEST_BROKER === "1") this.lastClientFrames.push(frame)
      if (!this.opts.respondRequest) {
        ws.send(JSON.stringify({ type: "error", reason: "requests not available" }))
        return
      }
      const result = await this.opts.respondRequest(frame.session, frame.requestId, frame.answer, { by: ws.data.deviceName })
      if (!result.ok) ws.send(JSON.stringify({ type: "error", reason: result.error }))
      return
    }
    if (frame.type === "fs_sub" && typeof frame.path === "string") {
      const path = frame.path
      const since = typeof frame.since === "string" ? frame.since : undefined
      void (this.opts.folderReady?.(path) ?? Promise.resolve()).then(() => this.fss.subscribe(ws, path, since))
      return
    }
    if (frame.type === "fs_unsub" && typeof frame.path === "string") {
      this.fss.unsubscribe(ws, frame.path)
      return
    }
    // Older apps still send these on editor mount/unmount. They used to start a per-session
    // recursive watcher that answered with fs_changed; the "changed on disk" banner now comes from
    // fs_sub folder subscriptions, so they are accepted and ignored (not "unknown frame type").
    if (frame.type === "editor_open") { this.recordFrameFeature(ws, { feature: "editor.open" }); return }
    if (frame.type === "editor_close") return
    if (typeof frame.type === "string" && frame.type.startsWith("lsp_")) {
      this.lspFor(ws).handle(frame)
      return
    }
    if (frame.type === "client_error") {
      log.warn("client_error", {
        kind: frame.kind,
        message: String(frame.message ?? "").slice(0, 500),
        url: frame.url,
        stack: String(frame.stack ?? "").slice(0, 1500),
        device: ws.data.deviceName,
      })
      return
    }
    if (frame.type === "client_logs") {
      this.ingestClientLogs(ws.data.deviceName, frame.entries ?? [], frame.meta)
      return
    }
    ws.send(JSON.stringify({ type: "error", reason: "unknown frame type" }))
  }

  /** Recent HTTP sends by client id, so a retried share (the phone lost the answer) never posts twice. */
  private recentSendIds = new Set<string>()

  /**
   * One user message from a device, with uploads it owns as attachments: the WS `send` frame and the
   * HTTP `/sessions/:id/send` (#167, a share from another app) both end here.
   */
  private async acceptSend(
    deviceName: string,
    session: string,
    args: { text?: string; attachmentIds: string[]; clientMessageId?: string; fromCard?: { id: string; title: string } },
  ): Promise<{ ok: true } | { ok: false; reason: string; status: number }> {
    let attachments: InboundAttachment[] | undefined = undefined
    if (args.attachmentIds.length > 0) {
      if (!this.fileStore) return { ok: false, reason: "file store not mounted", status: 500 }
      attachments = []
      for (const id of args.attachmentIds) {
        const meta = typeof id === "string" ? await this.fileStore.resolveOwnedWebUpload(id, deviceName) : null
        if (!meta) return { ok: false, reason: "invalid attachment reference", status: 400 }
        attachments.push({ kind: meta.kind, file_id: meta.file_id, mime: meta.mime, size: meta.size, name: meta.name })
      }
    }
    if (!args.text && !(attachments && attachments.length > 0)) {
      return { ok: false, reason: "send must include text or attachments", status: 400 }
    }
    const msg: InboundMessage = {
      channel: "web",
      // Web is one logical channel — a constant chat_id. The device identity
      // lives in user/user_id (+ presence/push), not the routing key.
      chat_id: "web",
      message_id: args.clientMessageId ?? `${Date.now()}-${Math.random().toString(36).slice(2, 8)}`,
      user: deviceName,
      user_id: deviceName,
      ts: new Date().toISOString(),
      text: args.text,
      target_session_id: session,
      ...(attachments && attachments.length > 0 ? { attachments } : {}),
      ...(args.fromCard ? { from_card: args.fromCard } : {}),
    }
    this.browser.noteSend(deviceName, session)
    this.opts.onSendFromWeb(msg)
    for (const h of this.inboundHandlers) h(msg)
    return { ok: true }
  }

  private requireAuth(req: Request): { ok: true; device: { name: string; token: string } } | { ok: false; throttled: boolean } {
    return this.authenticate(req)
  }

  /**
   * 429 for throttling, 401 for a genuinely bad credential — never conflate the two.
   * Reporting throttling as 401 told correctly-paired clients their credential was
   * rejected, which is what sent the previous fix hunting through the client.
   */
  private authFailureStatus(a: { ok: false; throttled: boolean }): number {
    return a.throttled ? 429 : 401
  }

  private authFailureResponse(a: { ok: false; throttled: boolean }): Response {
    return a.throttled
      ? new Response("rate limited", { status: 429 })
      : new Response("unauthorized", { status: 401 })
  }

  /**
   * /project-catalog routes (plan 2026-09-21 "Wire contract"). `GET /projects` stays
   * the path-only list for older clients. Every successful mutation broadcasts
   * projects_changed. Undefined = no route matched (falls through to 404).
   */
  private async handleProjectCatalog(req: Request, method: string, path: string): Promise<Response | undefined> {
    const o = this.opts
    const body = async () => await req.json().catch(() => ({})) as Record<string, unknown>
    const mutate = (fn: () => unknown, status = 200): Response => {
      try {
        const out = fn()
        this.broadcastProjects()
        return this.json(out ?? { ok: true }, status)
      } catch (err) {
        return projectErrorResponse(err)
      }
    }
    const notConfigured = () => this.json({ error: "not configured" }, 503)
    // decodeURIComponent throws URIError on malformed percent-encoding (e.g. "%E0");
    // undefined here means the caller should answer 400 rather than let it escape as a 500.
    const decodeId = (raw: string): string | undefined => {
      try { return decodeURIComponent(raw) } catch { return undefined }
    }
    const badId = () => this.json({ error: "bad id" }, 400)

    if (path === "/project-catalog") {
      if (method === "GET") return this.json({ projects: o.listProjectCatalog?.() ?? [] })
      if (method === "POST") {
        if (!o.createProject) return notConfigured()
        const name = (await body()).name
        if (typeof name !== "string") return this.json({ error: "name required" }, 400)
        return mutate(() => o.createProject!(name), 201)
      }
      return undefined
    }
    // Fixed segments before /:id.
    if (method === "PATCH" && path === "/project-catalog/reorder") {
      if (!o.reorderProjects) return notConfigured()
      const ids = (await body()).orderedIds
      if (!Array.isArray(ids) || !ids.every((x) => typeof x === "string")) {
        return this.json({ error: "orderedIds must be a string array" }, 400)
      }
      return mutate(() => { o.reorderProjects!(ids as string[]); return { ok: true } })
    }
    const loc = path.match(/^\/project-catalog\/locations\/([^/]+)$/)
    if (loc && method === "PATCH") {
      if (!o.moveProjectLocation) return notConfigured()
      const locId = decodeId(loc[1]!)
      if (locId === undefined) return badId()
      const projectId = (await body()).projectId
      if (typeof projectId !== "string" || !projectId) return this.json({ error: "projectId required" }, 400)
      return mutate(() => o.moveProjectLocation!(locId, projectId))
    }
    const m = path.match(/^\/project-catalog\/([^/]+)(\/locations|\/image)?$/)
    if (!m) return undefined
    const id = decodeId(m[1]!)
    if (id === undefined) return badId()
    const sub = m[2]

    if (!sub && method === "PATCH") {
      if (!o.renameProject) return notConfigured()
      const name = (await body()).name
      if (name === undefined) {
        // Nothing to change: answer with the current record (or 404).
        const cur = (o.listProjectCatalog?.() ?? []).find((p) => (p as { id?: string }).id === id)
        return cur ? this.json(cur) : this.json({ error: "project not found" }, 404)
      }
      if (typeof name !== "string") return this.json({ error: "name must be a string" }, 400)
      return mutate(() => o.renameProject!(id, name))
    }
    if (sub === "/locations" && method === "POST") {
      if (!o.addProjectLocation) return notConfigured()
      const raw = (await body()).path
      if (typeof raw !== "string" || !raw.trim()) return this.json({ error: "path required" }, 400)
      // Registering a location is a user action on a live directory: expand ~ and
      // require it to exist. Reads never stat.
      let normalized: string
      try {
        normalized = normalizeExistingWorkdir(raw, home())
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, 400)
      }
      return mutate(() => o.addProjectLocation!(id, normalized))
    }
    if (sub === "/image") {
      if (method === "GET") {
        const f = o.projectImageFile?.(id)
        const file = f ? Bun.file(f.path) : undefined
        if (!f || !file || !(await file.exists())) return this.json({ error: "image not found" }, 404)
        return new Response(file, {
          headers: {
            "content-type": f.mime,
            "cache-control": "private, max-age=300",
            "x-content-type-options": "nosniff",
          },
        })
      }
      if (method === "PUT") {
        if (!o.setProjectImage) return notConfigured()
        const mime = (req.headers.get("content-type") ?? "").split(";")[0]!.trim().toLowerCase()
        if (!PROJECT_IMAGE_MIMES.has(mime)) return this.json({ error: "unsupported image type" }, 415)
        const declared = Number(req.headers.get("content-length") ?? 0)
        if (declared > PROJECT_IMAGE_MAX_BYTES) return this.json({ error: "image too large" }, 413)
        if (!req.body) return this.json({ error: "empty image" }, 400)
        // No (or an understated) content-length can't be trusted for a chunked
        // body, so cap it as bytes stream in rather than buffering the whole
        // request first — a lying/absent-length client can't force a large read.
        let bytes: Uint8Array
        try {
          bytes = await readCappedBody(req.body, PROJECT_IMAGE_MAX_BYTES)
        } catch (err) {
          if (err instanceof PayloadTooLargeError) return this.json({ error: "image too large" }, 413)
          throw err
        }
        if (bytes.byteLength === 0) return this.json({ error: "empty image" }, 400)
        return mutate(() => o.setProjectImage!(id, bytes, mime))
      }
      if (method === "DELETE") {
        if (!o.clearProjectImage) return notConfigured()
        return mutate(() => o.clearProjectImage!(id))
      }
    }
    return undefined
  }

  /** After an archive the user confirmed with "also delete": delete EXACTLY the worktree ids
   *  the dialog displayed (the repeatable `deleteWorktree=<id>` query param) — never ids derived
   *  from the archived rows, which would include worktrees the user deliberately kept. A live
   *  owner still refuses per id (in_use). The archive already succeeded: a failed delete is
   *  reported per id, never undone and never a failed request.
   *  Spec: docs/superpowers/specs/2026-09-22-explicit-worktree-cleanup-design.md §3.3 */
  private async deleteConfirmedWorktrees(ids: string[]): Promise<Array<{ id: string; ok: boolean; error?: string; inUseBy?: string[] }>> {
    if (!this.opts.worktrees) return ids.map((id) => ({ id, ok: false, error: "not configured" }))
    try {
      return await this.opts.worktrees.remove(ids)
    } catch (e: any) {
      const error = String(e?.message ?? e)
      return [...new Set(ids)].map((id) => ({ id, ok: false, error }))
    }
  }

  /**
   * POST …/git/{stage,commit,uncommit} (#72), all with {repo}:
   * stage {paths, staged} puts whole files into the next commit or takes them out;
   * discard {paths} | {all: true} throws unstaged edits away and deletes new files (staged edits stay);
   * commit {message?, all?, amend?} commits it (an empty message is written from the files);
   * uncommit undoes the last commit and keeps its changes in the next one;
   * resolve {path, side: mine|theirs|both} settles one conflicted file; abort cancels the merge;
   * revert {sha} adds a commit that undoes one; branch|tag {sha, name} names one, moving nothing.
   */
  /** #72: the other sessions, as owners of the copies their branches are open in (#152's project folder: all of them). */
  private branchOwners(except?: string): BranchOwner[] {
    return this.opts.getSessionsSnapshot().flatMap((s) => (s.id && s.id !== except && s.workdir ? [{ id: s.id, name: s.name, workdir: s.workdir }] : []))
  }

  /** A switch git refused because another copy has the branch: which session's, when a session has it. */
  private withOpenIn(r: SwitchResult, owners: BranchOwner[]): SwitchResult & { openIn?: OpenIn } {
    if (r.status !== "checked_out_elsewhere") return r
    const at = realPath(r.path), owner = owners.find((o) => samePath(realPath(o.workdir), at))
    return owner ? { ...r, openIn: { kind: "session", id: owner.id, name: owner.name } } : r
  }

  /** #72: a branch's PR/MR as last read, per checkout and branch (GET …/git/pr). */
  private readonly prCache = new Map<string, { at: number; r: PrRead }>()
  /** #72: whether a PR/MR into a target can be opened (GET …/git/pr/base), per checkout, target and branch. */
  private readonly prBaseCache = new Map<string, { at: number; r: PrBase }>()

  private async gitWrite(workdir: string, op: string, req: Request): Promise<Response> {
    let body: { repo?: unknown; paths?: unknown; staged?: unknown; message?: unknown; all?: unknown; amend?: unknown; path?: unknown; side?: unknown; sha?: unknown; name?: unknown }
    try { body = (await req.json()) as typeof body } catch { return this.json({ error: "bad json" }, 400) }
    if (!body || typeof body !== "object") return this.json({ error: "bad request" }, 400)
    const repo = typeof body.repo === "string" ? body.repo : ""
    const found = (await discoverReposCached(workdir)).find((r) => r.relPath === repo)
      ?? (await discoverReposCached(workdir, { fresh: true })).find((r) => r.relPath === repo)
    if (op === "stage") {
      const paths = Array.isArray(body.paths) ? body.paths : []
      if (!paths.length || paths.length > 5000 || !paths.every(safeRepoPath) || typeof body.staged !== "boolean") {
        return this.json({ error: "bad request" }, 400)
      }
      if (!found) return this.json({ error: "repo not found" }, 404)
      try {
        await setStaged(found.absPath, paths as string[], body.staged)
        return this.json({ ok: true })
      } catch (err) {
        return this.json({ error: err instanceof Error ? err.message : String(err) }, 409)
      }
    }
    if (op === "discard") {
      const all = body.all === true, paths = Array.isArray(body.paths) ? body.paths : null
      if (all === !!paths || (paths && (!paths.length || paths.length > 5000 || !paths.every(safeRepoPath)))) {
        return this.json({ error: "bad request" }, 400)
      }
      if (!found) return this.json({ error: "repo not found" }, 404)
      try {
        const r = await discard(found.absPath, all ? "all" : paths as string[])
        return r.ok ? this.json(r) : this.json(r, 409)
      } catch (err) {
        return this.json({ ok: false, reason: "failed", message: err instanceof Error ? err.message : String(err) }, 409)
      }
    }
    if (!found) return this.json({ error: "repo not found" }, 404)
    if (op === "commit") {
      if (body.message !== undefined && typeof body.message !== "string") return this.json({ error: "bad request" }, 400)
      const r = await gitCommit(found.absPath, { message: body.message as string | undefined, all: body.all === true, amend: body.amend === true })
      return r.ok ? this.json(r) : this.json(r, 409)
    }
    if (op === "resolve") {
      const side = body.side
      if (!safeRepoPath(body.path) || (side !== "mine" && side !== "theirs" && side !== "both")) return this.json({ error: "bad request" }, 400)
      try { await resolveConflict(found.absPath, body.path, side); return this.json({ ok: true }) }
      catch (err) { return this.json({ ok: false, reason: "failed", message: err instanceof Error ? err.message : String(err) }, 409) }
    }
    if (op === "revert" || op === "branch" || op === "tag") {
      const sha = typeof body.sha === "string" ? body.sha : ""
      const r = op === "revert" ? await revert(found.absPath, sha)
        : await createRef(found.absPath, op, typeof body.name === "string" ? body.name : "", sha)
      return r.ok ? this.json(r) : this.json(r, r.reason === "bad" ? 400 : 409)
    }
    if (op === "abort") {
      try { await abortMerge(found.absPath); return this.json({ ok: true }) }
      catch (err) { return this.json({ ok: false, reason: "failed", message: err instanceof Error ? err.message : String(err) }, 409) }
    }
    const r = await gitUncommit(found.absPath)
    return r.ok ? this.json(r) : this.json(r, 409)
  }

  /** GET …/changes/blob for a resolved workdir (spec §2.2). */
  private async changesBlob(workdir: string, url: URL, req: Request): Promise<Response> {
    const repo = url.searchParams.get("repo") ?? ""
    const sha = url.searchParams.get("sha") ?? ""
    if (!/^[0-9a-f]{40}$/.test(sha)) return this.json({ error: "BAD_SHA" }, 400)
    const etag = `"${sha}"`
    const cacheHeaders = { etag, "cache-control": "private, max-age=31536000, immutable" }
    if (req.headers.get("if-none-match") === etag) return new Response(null, { status: 304, headers: cacheHeaders })
    let found = (await discoverReposCached(workdir)).find((r) => r.relPath === repo)
    if (!found) found = (await discoverReposCached(workdir, { fresh: true })).find((r) => r.relPath === repo)
    if (!found) return this.json({ error: "repo not found" }, 404)
    const r = await readBaseBlob(found.absPath, sha, { force: url.searchParams.get("force") === "1" })
    if (r.ok) {
      return new Response(r.text, {
        headers: {
          "content-type": "text/plain; charset=utf-8",
          ...cacheHeaders,
        },
      })
    }
    if (r.code === "TOO_LARGE") return this.json({ error: "TOO_LARGE", size: r.size }, 413)
    if (r.code === "BINARY") return this.json({ error: "BINARY" }, 415)
    if (r.code === "BAD_SHA") return this.json({ error: "BAD_SHA" }, 400)
    return this.json({ error: "MISSING" }, 404)
  }

  /** `/settings/config` plus the live voice capabilities, which are probed, not stored. */
  private withVoiceCaps(cfg: Record<string, unknown>): Record<string, unknown> {
    const caps = this.opts.voiceCaps?.()
    return caps ? { ...cfg, voiceCodexAvailable: caps.codexAvailable, voiceLivePartials: caps.livePartials, voiceStreaming: caps.streaming === true && this.opts.openDictationStream !== undefined } : cfg
  }

  private json(body: unknown, status = 200): Response {
    const text = JSON.stringify(body)
    const res = new Response(text, { status, headers: { "content-type": "application/json" } })
    ;(res as unknown as Record<symbol, unknown>)[PERF_BYTES] = text.length
    ;(res as unknown as Record<symbol, unknown>)[PERF_TEXT] = text
    return res
  }

  /** [json], gzipped when the client accepts it and the body is big enough to be worth it. */
  private jsonGzip(req: Request, body: unknown): Response {
    const text = JSON.stringify(body)
    if (text.length < 8192 || !/\bgzip\b/.test(req.headers.get("accept-encoding") ?? "")) {
      return new Response(text, { headers: { "content-type": "application/json" } })
    }
    return new Response(Bun.gzipSync(text), {
      headers: { "content-type": "application/json", "content-encoding": "gzip", vary: "accept-encoding" },
    })
  }

  /** An /fs/* failure as `{ error: <code>, message }` with a status that matches the code. */
  private fsErrorResponse(e: unknown): Response {
    const err = toFsError(e)
    const status: Record<string, number> = {
      EINVAL: 400, ENOTDIR: 400, EISDIR: 400, ELOOP: 400, ENAMETOOLONG: 400,
      EACCES: 403, ENOENT: 404, EEXIST: 409, ENOTEMPTY: 409, EXDEV: 409,
      TOO_LARGE: 413, BINARY: 415,
    }
    return this.json({ error: err.code, message: err.message }, status[err.code] ?? 500)
  }

  // Mode-specific instruction text shown when self-update isn't possible
  // (source/docker installs, or checks disabled). Mirrors the CLI's wording.
  private updateInstruction(mode: import("../../core/update/checker").UpdateMode): string {
    if (mode === "managed") return "Updated with the supermux app."
    if (mode === "docker") return "Docker install — update with: docker compose pull && docker compose up -d"
    return "Source install — update via git (git pull && restart)."
  }

  /**
   * POST /api/update/check handler. Forces a live UpdateChecker.checkNow() so
   * client "Recheck" buttons don't just re-read a cached status (the background
   * poller only runs every 6h after boot jitter). Returns the post-check status
   * body (same shape as GET /api/update/status).
   *
   * When checks are disabled (no checker) we return the disabled stub — same as
   * GET status. When an apply is mid-flight (downloading/swapping) we skip the
   * network poll so we don't clobber apply progress via setState("checking"),
   * and return the current status instead.
   */
  private async handleUpdateCheck(): Promise<Response> {
    const checker = this.opts.updateChecker
    if (!checker) {
      return this.json({
        current: BUILD_VERSION,
        commit: BUILD_COMMIT,
        mode: detectUpdateMode(),
        updateAvailable: false,
        latest: null,
        notesUrl: null,
        state: "idle",
        lastChecked: null,
        lastError: null,
        disabled: true,
      })
    }
    const s = checker.status()
    if (s.state === "downloading" || s.state === "swapping") {
      return this.json(s)
    }
    await checker.checkNow()
    return this.json(checker.status())
  }

  /**
   * POST /api/update/run handler. The checker's STATE is the in-flight guard:
   * if it's already checking/downloading/swapping we 409 rather than starting a
   * second apply. Only `binary` mode self-updates; source/docker (and the
   * checks-disabled / no-checker case) return 400 with the instruction text.
   *
   * On a green light we kick off resolveAndApply ASYNC (never awaited in the
   * handler) and return 202 immediately. Progress is pushed into the checker via
   * onState so the PWA's status poll reflects downloading→swapping; on success we
   * either restart via systemd (the process dies — the PWA reconnects to the new
   * version) or land in restart-required; on failure we record state "failed".
   */
  private handleUpdateRun(): Response {
    const checker = this.opts.updateChecker
    // No checker (MUX_UPDATE_CHECK=0) → can't self-update; tell the caller how.
    if (!checker) {
      return this.json(
        { error: "update checks disabled", instruction: this.updateInstruction(detectUpdateMode()) },
        400,
      )
    }
    const status = checker.status()
    if (status.mode !== "binary") {
      return this.json(
        { error: `self-update not available in ${status.mode} mode`, instruction: this.updateInstruction(status.mode) },
        400,
      )
    }
    // Busy guard: the checker's own state IS the in-flight flag.
    if (status.state === "checking" || status.state === "downloading" || status.state === "swapping") {
      return this.json({ error: "busy" }, 409)
    }
    // Claim the slot synchronously so a second concurrent POST sees "checking" → 409.
    checker.setState("checking")

    // Green light. Fire-and-forget the apply; surface progress via the checker.
    void (async () => {
      try {
        const result = await resolveAndApply({
          url: process.env.MUX_UPDATE_URL ?? "https://supermux.dev/versions.json",
          currentVersion: BUILD_VERSION,
          onState: (s) => checker.setState(s),
        })
        if (result.ok) {
          if (restartService()) {
            // Process is about to die; systemd/launchd restarts → PWA reconnects
            // to the new version. Nothing more to do here.
          } else {
            checker.setState("restart-required")
          }
        } else {
          checker.setState("failed", result.error.kind)
        }
      } catch (err) {
        checker.setState("failed", err instanceof Error ? err.message : String(err))
      }
    })()

    return this.json({ started: true }, 202)
  }

  ingestClientLogs(device: string, entries: unknown[], meta?: Record<string, unknown>): void {
    const serverTs = Date.now()
    for (const raw of entries) {
      if (!raw || typeof raw !== "object") continue
      const e = raw as Record<string, unknown>
      const category = String(e.category ?? "client")
      const event = String(e.event ?? "log")
      if (category === "perf") {
        this.ingestPerfEntry(device, event, e, meta)
        continue
      }
      const stored: StoredClientLogEntry = {
        ts: Number(e.ts) || serverTs,
        category,
        event,
        data: e.data && typeof e.data === "object" ? (e.data as Record<string, unknown>) : undefined,
        device,
        serverTs,
        meta,
      }
      this.clientLogRing.push(stored)
      log.info("client_log", {
        device,
        category,
        event,
        data: stored.data ? JSON.stringify(stored.data).slice(0, 800) : undefined,
        meta: meta ? JSON.stringify(meta).slice(0, 300) : undefined,
      })
    }
    while (this.clientLogRing.length > MAX_CLIENT_LOG_RING) this.clientLogRing.shift()
  }

  /**
   * Card #54: an app's own timing. `ts` is the app's ms-since-launch when it happened and
   * `meta.t` the same clock when the batch was sent, so the event is placed `meta.t - ts` before
   * the batch arrived here (off by the batch's one-way latency, a small frame's).
   */
  private ingestPerfEntry(device: string, event: string, e: Record<string, unknown>, meta?: Record<string, unknown>): void {
    const perf = this.opts.perf
    if (!perf?.enabled()) return
    const t = Number(e.ts)
    const sentAt = Number(meta?.t)
    const lag = Number.isFinite(t) && Number.isFinite(sentAt) ? Math.max(0, sentAt - t) : 0
    const data = e.data && typeof e.data === "object" ? (e.data as Record<string, unknown>) : {}
    perf.record({
      ...data,
      event,
      src: "client",
      ts: Math.round(perf.now() - lag),
      t: Number.isFinite(t) ? t : undefined,
      device,
      surface: typeof meta?.surface === "string" ? meta.surface : undefined,
      launch: typeof meta?.launch === "string" ? meta.launch : undefined,
      version: typeof meta?.version === "string" ? meta.version : undefined,
    })
  }

  /**
   * What a preview slug opens. A digits slug is a PORT on this host (never a name; Registry.addProxy refuses digits-only
   * names), always private. It is looked up nowhere, so a digits-only named proxy stored before that rule is shadowed:
   * the by-port route wins. Nothing for a digits slug that is no usable port, nor for this broker's own port: a request
   * forwarded to it would arrive from loopback with Host 127.0.0.1 and no forwarding header, which classifyPeer takes
   * for the desktop app on this computer and answers GET /host with the local-only facts (state dir, install mode).
   */
  private proxyTarget(slug: string): { port: number; sessionName: string; isPublic: boolean } | undefined {
    const port = portFromSlug(slug)
    if (port === undefined) return this.opts.proxyLookup?.(slug)
    if (port === null || port === this.boundPort || port === this.opts.port) return undefined
    return { port, sessionName: `port ${port}`, isPublic: false }
  }

  /**
   * Who asks for an applet: a native client's bearer device token, or the preview-only cookie (#105) the native applet
   * window sets for /a/. NEVER the device cookie: in path mode the applet shares the app's origin, so a page that got
   * the cookie would hold the owner's whole API. The web client hides applets until #114 gives them their own origins.
   */
  private appletCaller(req: Request): AppletCaller | undefined {
    const bearer = bearerToken(req)
    const dev = bearer ? this.store.verify(bearer) : undefined
    if (dev) return { kind: "device", id: deviceViaId(dev.token_hash), name: dev.name }
    const preview = previewCookieToken(req)
    const pdev = preview ? this.store.verifyPreview(preview) : undefined
    return pdev ? { kind: "device", id: deviceViaId(pdev.token_hash), name: pdev.name } : undefined
  }

  private async handleAppletRoute(req: Request, server: import("bun").Server<WSData>): Promise<Response | undefined> {
    const applets = this.opts.applets!
    if (req.headers.get("upgrade")?.toLowerCase() === "websocket") {
      // A server applet's own socket: same checks as its pages, then the proxy's websocket bridge.
      const url = new URL(req.url)
      const m = matchAppletPath(url.pathname)
      const v = m?.rest ? applets.get(m.name) : undefined
      const caller = this.appletCaller(req)
      if (!m || !m.rest || !v?.manifest?.run || !caller) return new Response("not found", { status: 404 })
      if (caller.kind !== "device" && isOwnerOnly(m.rest, v.manifest.ownerOnly)) return new Response("forbidden", { status: 403 })
      const port = applets.supervisor.port(v.row.id)
      if (!port) return new Response("applet not running", { status: 503 })
      const wsProtocol = req.headers.get("sec-websocket-protocol")
      const selectedProtocol = wsProtocol?.split(",")[0]?.trim()
      const upgraded = server.upgrade(req, {
        data: { proxyUpstream: { port, sessionName: `applet ${m.name}` }, proxyPath: m.rest + url.search, proxyWsProtocol: wsProtocol } as any,
        ...(selectedProtocol ? { headers: { "Sec-WebSocket-Protocol": selectedProtocol } } : {}),
      })
      return upgraded ? undefined : new Response("ws upgrade failed", { status: 500 })
    }
    return handleAppletRequest(req, {
      applets,
      caller: (r) => this.appletCaller(r),
      own: { cookies: [AUTH_COOKIE, PREVIEW_COOKIE], isOwnBearer: (t) => !!this.store.verify(t) },
    })
  }

  private async handleProxyRoute(
    req: Request,
    slug: string,
    server?: import("bun").Server<WSData>,
    pathOpts?: { prefix: string; upstreamPath: string },
  ): Promise<Response | undefined> {
    if (!this.opts.proxyLookup && portFromSlug(slug) === undefined) return new Response("proxy not configured", { status: 500 })
    const upstream = this.proxyTarget(slug)
    if (!upstream) return new Response("not found", { status: 404 })

    if (!upstream.isPublic) {
      // The cmux_token cookie is host-only (path mode) or Domain=.<base>
      // (subdomain mode), so a paired device already sends it here. A static
      // 401 (no reflected input) replaces the old /proxy-auth redirect dance.
      const token = authToken(req)
      const preview = previewCookieToken(req)
      if (!(token && this.opts.proxyAuth?.(token)) && !(preview && this.store.verifyPreview(preview))) {
        return new Response(
          `<!DOCTYPE html><meta charset="utf-8"><title>Preview link expired</title><body style="font-family:system-ui;background:#0a0a0a;color:#e5e5e5;display:flex;justify-content:center;align-items:center;min-height:100vh;margin:0"><p>This preview link has expired. Reload the page to open it again.</p></body>`,
          { status: 401, headers: { "content-type": "text/html" } },
        )
      }
    }

    // WebSocket upgrade
    const upgradeHeader = req.headers.get("upgrade")?.toLowerCase()
    if (upgradeHeader === "websocket" && server) {
      const url = new URL(req.url)
      const wsProtocol = req.headers.get("sec-websocket-protocol")
      // A server selects at most one subprotocol; echo the first offered token
      // back in the 101 so strict clients accept the handshake. The full list is
      // forwarded to the upstream dial in the websocket `open` handler.
      const selectedProtocol = wsProtocol?.split(",")[0]?.trim()
      const wsPath = pathOpts ? pathOpts.upstreamPath : url.pathname + url.search
      const upgraded = server.upgrade(req, {
        data: { proxyUpstream: upstream, proxyPath: wsPath, proxyWsProtocol: wsProtocol } as any,
        ...(selectedProtocol ? { headers: { "Sec-WebSocket-Protocol": selectedProtocol } } : {}),
      })
      return upgraded ? undefined : new Response("ws upgrade failed", { status: 500 })
    }

    return handleProxyRequest(req, upstream, pathOpts, { cookies: [AUTH_COOKIE, PREVIEW_COOKIE], isOwnBearer: (t) => !!this.store.verify(t) })
  }

  private async routeRequest(req: Request): Promise<Response> {
    const url = new URL(req.url)
    const path = url.pathname
    const method = req.method.toUpperCase()

    // CSRF guard: state-changing API requests must come from the app's own
    // origin. SameSite=Lax already blocks cross-site POST cookies; this also
    // rejects a missing Origin. /internal/* carries its own secret (not in
    // API_PREFIXES); GET/WS are exempt.
    if (MUTATING_METHODS.has(method) && isApiPath(path)) {
      // Bearer-authed native clients carry no ambient cookie, so CSRF doesn't
      // apply; the same-origin guard is only meaningful for cookie browsers.
      if (!authedViaBearer(req) && !sameOriginOk(
        req,
        this.opts.publicUrl,
        this.getRelayUrl?.(),
      )) {
        return new Response("bad origin", { status: 403 })
      }
    }

    // static-serve: GETs that aren't API calls try the static directory first.
    // Document navigations also try static even when the path is under an API
    // prefix, because several vue-router pages share those prefixes (see
    // isDocumentNavigation). Cache-Control matters here because the broker is
    // typically fronted by Cloudflare, which caches asset-shaped responses by
    // default — without explicit headers, CF can serve a stale index.html or
    // sw.js that points to old hashed bundles, and PWAs see no update. Hashed
    // files in /assets/ are content-addressed (e.g. index-DaYj1-bp.js) and safe
    // to cache forever; everything else (HTML shell, SW, manifest, registerSW)
    // is an entry point and must revalidate every request. Resolution
    // (disk-first, then embedded PWA for compiled binaries, then SPA fallback)
    // lives in serveStatic.
    if (method === "GET" && !isServerHandledDocumentGet(path, url) && (!isApiPath(path) || isDocumentNavigation(req))) {
      // #203: index.html stands in for an unknown path only on a page load. A client's fetch of a route this broker
      // doesn't know (a newer app, a typo, a prefix not in API_PREFIXES) falls through to the JSON 404 at the end.
      const res = serveStatic({ staticDir: this.opts.staticDir, embedded: this.opts.staticEmbedded ?? {}, path, acceptEncoding: req.headers.get("accept-encoding") ?? undefined, spaFallback: isDocumentNavigation(req) })
      if (res) return res
    }

    if (process.env.MUX_TEST_BROKER === "1" && path === "/debug/inject-frame" && method === "POST") {
      const authResult = this.requireAuth(req)
      if (!authResult.ok) return new Response("unauthorized", { status: 401 })
      let body: unknown
      try { body = await req.json() } catch { return new Response("bad json", { status: 400 }) }
      if (!body || typeof body !== "object") return new Response("bad json", { status: 400 })
      this.broadcastToAll(body as Record<string, unknown>)
      return new Response("ok", { status: 200 })
    }
    if (process.env.MUX_TEST_BROKER === "1" && path === "/debug/last-client-frames" && method === "GET") {
      const authResult = this.requireAuth(req)
      if (!authResult.ok) return new Response("unauthorized", { status: 401 })
      return Response.json(this.lastClientFrames)
    }

    // Machine-to-machine: the desktop app or the CLI (same user) read the token from the state directory. Nothing else
    // knows it. /internal/stop stops the broker gracefully; /internal/restart restarts it under what runs it;
    // /internal/expect-restart says the stop coming next is a restart.
    const stopTokenGiven = (kind: string): boolean => {
      const given = req.headers.get("x-supermux-stop-token") ?? ""
      const expected = this.opts.stopToken ?? ""
      const ok = expected !== "" && given.length === expected.length && timingSafeEqual(Buffer.from(given), Buffer.from(expected))
      if (!ok) log.warn(`${kind}_request_rejected`, { hasToken: given !== "" })
      return ok
    }
    if (path === "/internal/stop" && this.opts.stopToken && this.opts.onStopRequest) {
      if (method !== "POST") return new Response("method not allowed", { status: 405 })
      if (!stopTokenGiven("stop")) return new Response("forbidden", { status: 403 })
      log.info("stop_request_accepted")
      const stop = this.opts.onStopRequest
      setTimeout(() => stop(), 0) // after this response has gone out
      return new Response("stopping", { status: 202 })
    }
    if (path === "/internal/restart" && this.opts.stopToken && this.opts.onRestartRequest) {
      if (method !== "POST") return new Response("method not allowed", { status: 405 })
      if (!stopTokenGiven("restart")) return new Response("forbidden", { status: 403 })
      // restartService schedules the restart a moment later, so this answer still goes out.
      if (!this.opts.onRestartRequest()) return new Response("not under a service manager", { status: 409 })
      log.info("restart_request_accepted")
      return new Response("restarting", { status: 202 })
    }
    if (path === "/internal/expect-restart" && this.opts.stopToken && this.opts.onExpectRestart) {
      if (method !== "POST") return new Response("method not allowed", { status: 405 })
      if (!stopTokenGiven("expect_restart")) return new Response("forbidden", { status: 403 })
      this.opts.onExpectRestart()
      log.info("restart_expected")
      return new Response(null, { status: 204 })
    }

    if (method === "POST" && path.startsWith("/internal/agent-hook/")) {
      // Machine-to-machine (Claude hooks curl this from localhost). Gated by a
      // persistent secret embedded in the hook URL so a reachable web port can't
      // forge agent-state/error/push events. Legacy hooks files (written before
      // secret support, or clobbered by tests) omit ?s= — accept those until the
      // file is regenerated with a secret on the next broker restart. A mismatch
      // is worth a log line: hooks drive agent status, the sending curl discards
      // its own failures (`|| true`), and a silent 403 here once froze every
      // pre-restart session at "idle" for days before anyone could see why.
      if (this.opts.internalSecret) {
        const provided = url.searchParams.get("s")
        const mismatch = provided !== this.opts.internalSecret
        if (mismatch) {
          log.warn("agent_hook_rejected", { path, hasSecret: provided !== null })
          return new Response("forbidden", { status: 403 })
        }
      }
      const event = path.slice("/internal/agent-hook/".length)
      let body: any = {}
      try { body = await req.json() } catch {}
      try { this.opts.onAgentHook?.(event, body) } catch {}
      return new Response("ok", { status: 200 })
    }

    if (method === "POST" && path === "/upload") {
      log.info("upload.start", {
        ip: clientIp(req),
        contentType: req.headers.get("content-type"),
        contentLength: req.headers.get("content-length"),
      })
      const authResult = this.requireAuth(req)
      if (!authResult.ok) {
        log.warn("upload.unauth", { ip: clientIp(req) })
        return new Response("unauthorized", { status: 401 })
      }
      if (!this.fileStore) {
        log.error("upload.no_store")
        return new Response("file store not mounted", { status: 500 })
      }

      // Streaming path gets the full cap (it never buffers). The legacy buffered
      // multipart path keeps a smaller in-RAM cap so an old/hostile client can't
      // OOM the broker with a huge multipart body.
      const MAX_UPLOAD_BYTES = Number(process.env.MUX_WEB_UPLOAD_MAX_MB ?? 500) * 1024 * 1024
      const MAX_MULTIPART_BYTES = Number(process.env.MUX_WEB_UPLOAD_MULTIPART_MAX_MB ?? 25) * 1024 * 1024
      const contentType = req.headers.get("content-type") ?? ""

      // ── Legacy buffered path: multipart/form-data (old app-store builds) ──
      // RFC media types are case-insensitive, so normalize before matching.
      if (contentType.toLowerCase().includes("multipart/form-data")) {
        const contentLength = Number(req.headers.get("content-length") ?? 0)
        if (contentLength > MAX_MULTIPART_BYTES) {
          log.warn("upload.too_large_header", { contentLength, cap: MAX_MULTIPART_BYTES, device: authResult.device.name })
          return new Response("payload too large", { status: 413 })
        }

        let form: Awaited<ReturnType<Request["formData"]>>
        try {
          form = await req.formData()
        } catch (err: any) {
          log.warn("upload.bad_multipart", { err: err?.message ?? String(err), device: authResult.device.name })
          return new Response("bad multipart", { status: 400 })
        }

        const file = form.get("file")
        const session = form.get("session")
        const kindHint = form.get("kind")
        if (!(file instanceof Blob)) {
          log.warn("upload.no_file_field", { device: authResult.device.name })
          return new Response("file field required", { status: 400 })
        }
        if (typeof session !== "string" || session.length === 0) {
          log.warn("upload.no_session_field", { device: authResult.device.name })
          return new Response("session field required", { status: 400 })
        }
        if (file.size > MAX_MULTIPART_BYTES) {
          log.warn("upload.too_large_body", { size: file.size, cap: MAX_MULTIPART_BYTES, device: authResult.device.name })
          return new Response("payload too large", { status: 413 })
        }
        if (file.size === 0) {
          log.warn("upload.empty_file", { device: authResult.device.name })
          return new Response("empty file", { status: 400 })
        }

        const bytes = new Uint8Array(await file.arrayBuffer())
        const mime = file.type || undefined
        const name = (file as any).name as string | undefined
        const kind: AttachmentKind = (typeof kindHint === "string" && VALID_KINDS.includes(kindHint as AttachmentKind))
          ? (kindHint as AttachmentKind)
          : kindFromMime(mime)

        try {
          const { file_id, size } = await this.fileStore.put({
            kind, mime, name, session, origin: "web-upload",
            device: authResult.device.name, bytes,
          })
          log.info("upload.ok", { file_id, kind, mime, size, name, session, device: authResult.device.name, via: "multipart" })
          return this.json({ file_id, size, mime, name })
        } catch (err: any) {
          log.error("upload.store_failed", { err: err?.message ?? String(err), device: authResult.device.name, session, mime, size: bytes.length })
          return new Response("file store error", { status: 500 })
        }
      }

      // ── Streaming path: raw request body (updated clients) ───────────────
      const session = req.headers.get("x-mux-session") ?? ""
      if (session.length === 0) {
        log.warn("upload.no_session_header", { device: authResult.device.name })
        return new Response("session header required", { status: 400 })
      }
      const contentLength = Number(req.headers.get("content-length") ?? 0)
      if (contentLength > MAX_UPLOAD_BYTES) {
        log.warn("upload.too_large_header", { contentLength, cap: MAX_UPLOAD_BYTES, device: authResult.device.name })
        return new Response("payload too large", { status: 413 })
      }
      if (!req.body) {
        log.warn("upload.no_body", { device: authResult.device.name })
        return new Response("empty body", { status: 400 })
      }

      const mime = req.headers.get("x-mux-mime") || undefined
      const filenameHeader = req.headers.get("x-mux-filename")
      let name: string | undefined
      if (filenameHeader) {
        try { name = decodeURIComponent(filenameHeader) } catch { name = filenameHeader }
      }
      const kindHint = req.headers.get("x-mux-kind")
      const kind: AttachmentKind = (kindHint && VALID_KINDS.includes(kindHint as AttachmentKind))
        ? (kindHint as AttachmentKind)
        : kindFromMime(mime)

      try {
        const { file_id, size } = await this.fileStore.putStream(
          { kind, mime, name, session, origin: "web-upload", device: authResult.device.name, maxBytes: MAX_UPLOAD_BYTES },
          req.body,
        )
        log.info("upload.ok", { file_id, kind, mime, size, name, session, device: authResult.device.name, via: "stream" })
        return this.json({ file_id, size, mime, name })
      } catch (err: any) {
        if (err instanceof PayloadTooLargeError) {
          log.warn("upload.too_large_stream", { device: authResult.device.name, cap: MAX_UPLOAD_BYTES })
          return new Response("payload too large", { status: 413 })
        }
        if (err instanceof EmptyUploadError) {
          log.warn("upload.empty_body", { device: authResult.device.name })
          return new Response("empty body", { status: 400 })
        }
        log.error("upload.store_failed", { err: err?.message ?? String(err), device: authResult.device.name, session, mime, via: "stream" })
        return new Response("file store error", { status: 500 })
      }
    }

    // ── Resumable/chunked upload: init → PATCH chunks → HEAD probe ────────
    if (method === "POST" && path === "/upload/init") {
      const authResult = this.requireAuth(req)
      if (!authResult.ok) return this.authFailureResponse(authResult)
      if (!this.fileStore) return new Response("file store not mounted", { status: 500 })
      const MAX_UPLOAD_BYTES = Number(process.env.MUX_WEB_UPLOAD_MAX_MB ?? 500) * 1024 * 1024

      let body: any
      try { body = await req.json() } catch { return new Response("bad json", { status: 400 }) }
      const session = typeof body?.session === "string" ? body.session : ""
      if (session.length === 0) return new Response("session required", { status: 400 })
      const totalSize = Number(body?.total_size)
      if (!Number.isFinite(totalSize) || totalSize <= 0) return new Response("total_size required", { status: 400 })
      if (totalSize > MAX_UPLOAD_BYTES) return new Response("payload too large", { status: 413 })

      const mime = typeof body?.mime === "string" ? body.mime : undefined
      const name = typeof body?.name === "string" ? body.name : undefined
      const kindHint = typeof body?.kind === "string" ? body.kind : undefined
      const kind: AttachmentKind = (kindHint && VALID_KINDS.includes(kindHint as AttachmentKind))
        ? (kindHint as AttachmentKind)
        : kindFromMime(mime)

      try {
        const { upload_id, chunk_size } = await this.fileStore.createPending({
          session, kind, mime, name, totalSize, device: authResult.device.name, origin: "web-upload",
        })
        log.info("upload.init", { upload_id, kind, mime, name, session, totalSize, device: authResult.device.name })
        return this.json({ upload_id, offset: 0, chunk_size })
      } catch (err: any) {
        log.error("upload.init_failed", { err: err?.message ?? String(err), device: authResult.device.name, session })
        return new Response("file store error", { status: 500 })
      }
    }

    if (method === "PATCH" && path.startsWith("/upload/")) {
      const authResult = this.requireAuth(req)
      if (!authResult.ok) return this.authFailureResponse(authResult)
      if (!this.fileStore) return new Response("file store not mounted", { status: 500 })
      const upload_id = decodeURIComponent(path.slice("/upload/".length))

      const offset = Number(req.headers.get("upload-offset"))
      if (!Number.isInteger(offset) || offset < 0) return new Response("Upload-Offset required", { status: 400 })
      if (!req.body) return new Response("empty body", { status: 400 })

      const chunk = new Uint8Array(await req.arrayBuffer())
      try {
        const { received, done } = await this.fileStore.appendChunk(upload_id, offset, chunk)
        if (!done) return this.json({ offset: received })
        const fin = await this.fileStore.finalizePending(upload_id)
        log.info("upload.finalized", { upload_id, size: fin.size, device: authResult.device.name })
        return this.json({ file_id: fin.file_id, size: fin.size, mime: fin.mime, name: fin.name })
      } catch (err: any) {
        if (err instanceof UploadNotFoundError) return new Response("upload not found", { status: 404 })
        if (err instanceof OffsetConflictError) {
          return new Response("offset conflict", { status: 409, headers: { "upload-offset": String(err.offset) } })
        }
        if (err instanceof UploadOverflowError) return new Response("chunk exceeds total size", { status: 400 })
        log.error("upload.patch_failed", { err: err?.message ?? String(err), upload_id, device: authResult.device.name })
        return new Response("file store error", { status: 500 })
      }
    }

    if (method === "HEAD" && path.startsWith("/upload/")) {
      const authResult = this.requireAuth(req)
      if (!authResult.ok) return this.authFailureResponse(authResult)
      if (!this.fileStore) return new Response(null, { status: 500 })
      const upload_id = decodeURIComponent(path.slice("/upload/".length))
      const offset = await this.fileStore.pendingOffset(upload_id)
      if (offset === null) return new Response(null, { status: 404 })
      return new Response(null, { status: 200, headers: { "upload-offset": String(offset) } })
    }

    if (method === "GET" && path === "/push/vapid-public-key") {
      if (!this.vapidPublicKey) return new Response("not configured", { status: 503 })
      return this.json({ publicKey: this.vapidPublicKey })
    }

    if (method === "POST" && path === "/push/subscribe") {
      const auth = this.requireAuth(req)
      if (!auth.ok) return this.authFailureResponse(auth)
      if (!this.pushStore) return new Response("push not configured", { status: 503 })
      let body: any
      try { body = await req.json() } catch { return new Response("bad json", { status: 400 }) }
      const endpoint: unknown = body?.endpoint
      const p256dh: unknown = body?.keys?.p256dh
      const authKey: unknown = body?.keys?.auth
      if (typeof endpoint !== "string" || typeof p256dh !== "string" || typeof authKey !== "string") {
        return new Response("endpoint + keys.p256dh + keys.auth required", { status: 400 })
      }
      // #123: the app's language, so this device's previews and notices are worded in it. A short tag or nothing.
      const lang: unknown = body?.lang
      this.pushStore.upsert({
        device: auth.device.name,
        endpoint,
        keys: { p256dh, auth: authKey },
        userAgent: req.headers.get("user-agent") ?? undefined,
        ...(typeof lang === "string" && /^[A-Za-z]{2,3}(?:[-_][A-Za-z0-9]{1,8})?$/.test(lang) ? { lang } : {}),
      })
      return this.json({ ok: true })
    }

    if (method === "DELETE" && path === "/push/subscribe") {
      const auth = this.requireAuth(req)
      if (!auth.ok) return this.authFailureResponse(auth)
      if (!this.pushStore) return new Response("push not configured", { status: 503 })
      this.pushStore.remove(auth.device.name)
      return this.json({ ok: true })
    }

    if (method === "POST" && path === "/push/device") {
      const auth = this.requireAuth(req); if (!auth.ok) return this.authFailureResponse(auth)
      if (!this.deviceTokenStore) return new Response("push not configured", { status: 503 })
      let body: any; try { body = await req.json() } catch { return new Response("bad json", { status: 400 }) }
      const platform = body?.platform, rt = body?.routingToken, pubkey = body?.pubkey
      if ((platform !== "ios" && platform !== "android") || typeof rt !== "string" || typeof pubkey !== "string")
        return new Response("platform + routingToken + pubkey required", { status: 400 })
      this.deviceTokenStore.putNative(auth.device.name, platform, rt, pubkey)
      this.pushWatch?.registered(auth.device.name, platform)
      return this.json({ ok: true })
    }

    if (method === "DELETE" && path === "/push/device") {
      const auth = this.requireAuth(req); if (!auth.ok) return this.authFailureResponse(auth)
      if (!this.deviceTokenStore) return new Response("push not configured", { status: 503 })
      this.deviceTokenStore.remove(auth.device.name)
      return this.json({ ok: true })
    }

    // The poster a phone made of a clip it sent: both are this device's own uploads. A refusal reads
    // like an unknown id, so probing someone else's file ids learns nothing.
    if (method === "POST" && /^\/files\/[^/]+\/poster$/.test(path)) {
      const auth = this.requireAuth(req)
      if (!auth.ok) return this.authFailureResponse(auth)
      if (!this.fileStore) return new Response("file store not mounted", { status: 500 })
      const clip = decodeURIComponent(path.split("/")[2]!)
      const body = await req.json().catch(() => null) as { poster_file_id?: unknown } | null
      const poster = typeof body?.poster_file_id === "string" ? body.poster_file_id : ""
      if (!poster) return new Response("poster_file_id required", { status: 400 })
      const linked = await this.fileStore.setPoster(clip, poster, auth.device.name)
      return linked ? new Response(null, { status: 204 }) : new Response("not found", { status: 404 })
    }

    // #104: a show_html page, as TEXT inside JSON. Never text/html: a page served from here would run on the
    // broker's origin, with the login cookie. The app puts the string in its own sandboxed blob: frame.
    if (method === "GET" && path.startsWith("/html/")) {
      const auth = this.requireAuth(req)
      if (!auth.ok) return this.authFailureResponse(auth)
      let id = ""
      try { id = decodeURIComponent(path.slice("/html/".length)) } catch { return new Response("not found", { status: 404 }) }
      const html = this.opts.htmlPages?.read(id)
      if (html === undefined) return new Response("not found", { status: 404 })
      return new Response(JSON.stringify({ id, html }), {
        headers: {
          "content-type": "application/json; charset=utf-8",
          "x-content-type-options": "nosniff",
          "content-security-policy": "sandbox",
          "cache-control": "private, max-age=3600",
        },
      })
    }

    if (method === "GET" && path.startsWith("/files/")) {
      const auth = this.requireAuth(req)
      if (!auth.ok) return this.authFailureResponse(auth)
      if (!this.fileStore) return new Response("file store not mounted", { status: 500 })
      const file_id = decodeURIComponent(path.slice("/files/".length))
      const meta = await this.fileStore.get(file_id)
      if (!meta) return new Response("not found", { status: 404 })
      // Bun.file() is lazy — ENOENT only surfaces when the body streams, after
      // the handler has returned. Stat eagerly so the row-without-file case
      // produces a real HTTP 404 instead of a TCP-level error.
      if (!existsSync(meta.path)) {
        log.error("file_missing_on_disk", { file_id, path: meta.path })
        return new Response("not found", { status: 404 })
      }
      try {
        return await serveFile(req, meta)
      } catch (err: any) {
        log.error("/files served fail", { file_id, err: err?.message ?? String(err) })
        return new Response("file gone", { status: 404 })
      }
    }

    // ── Public auth routes (before the auth gate) ───────────────────────────
    // Pairing: a valid token in this one-time navigation becomes an HttpOnly
    // cookie; the token never reaches JS.
    if (method === "GET" && path === "/pair") {
      const t = url.searchParams.get("t") ?? ""
      // A pairing link pairs once, within 10 minutes (#119).
      const claim = this.store.claimPairing(t)
      if (claim.ok) {
        this.store.touch(t)
        return new Response(null, {
          status: 302,
          headers: { location: "/", "set-cookie": buildAuthCookie(t, { publicUrl: this.opts.publicUrl, proxyBaseDomain: this.opts.proxyBaseDomain }) },
        })
      }
      const message = claim.reason === "unknown" ? "This pairing link is not valid. Make a new one." : pairingRefusal(claim.reason).error
      return new Response(
        `<!DOCTYPE html><meta charset="utf-8"><title>Pairing failed</title><body style="font-family:system-ui;background:#0a0a0a;color:#e5e5e5;display:flex;justify-content:center;align-items:center;min-height:100vh;margin:0"><p>${message}</p></body>`,
        { status: 401, headers: { "content-type": "text/html" } },
      )
    }
    if (method === "GET" && path === "/pair.json") {
      const t = url.searchParams.get("t") ?? ""
      const res = pairJsonResponse(t, this.store)
      if (res.ok) this.store.touch(t)
      return res
    }
    // Logout: clear the cookie (Origin-checked as a mutating route above).
    if (method === "POST" && path === "/logout") {
      return new Response(null, {
        status: 200,
        headers: { "set-cookie": buildClearCookie({ publicUrl: this.opts.publicUrl, proxyBaseDomain: this.opts.proxyBaseDomain }) },
      })
    }
    // Public host identity (pairing verification + adoption probe). Identity-only
    // without auth; platform/version added when authed (spec §3.3).
    if (method === "GET" && path === "/host") {
      const info = this.getHostInfo?.()
      if (!info) return this.json({ error: "host identity unavailable" }, 503)
      return this.json(buildHostBody(info, this.requireAuth(req).ok, directLoopback.get(req) === true))
    }
    // Read-aloud audio, BEFORE the auth gate: AVPlayer / MediaPlayer / ffplay cannot send the
    // bearer header, so the unguessable 144-bit id minted by the authed POST /speak/start is the
    // credential. Any Range request is answered with the whole stream (200), as an internet radio
    // stream would be — the players all accept that for audio/mpeg.
    if (method === "GET" && path.startsWith("/speak/audio/")) {
      const id = path.slice("/speak/audio/".length).replace(/\.mp3$/, "")
      const body = /^[A-Za-z0-9_-]{16,64}$/.test(id) ? this.opts.speakAudio?.open(id) : null
      if (!body) return new Response("not found", { status: 404 })
      return new Response(body, {
        status: 200,
        headers: {
          "content-type": "audio/mpeg",
          "cache-control": "no-store",
          "accept-ranges": "none",
        },
      })
    }
    // Paired-status probe for the PWA (200 when the cookie is valid, else 401/429).
    // Under throttling this must NOT claim `paired: false` — the device may well be paired
    // and simply throttled, and answering "unpaired" sends clients into a re-pair flow.
    // `relayUrl` is the connectivity relay when one is on (the desktop pairs phones with it) and
    // the push relay otherwise, which older phone apps read. `pushRelayUrl` is always the push
    // relay: with the connectivity relay on, phones registering at `relayUrl` reached this broker
    // and got a 404, so no phone could receive push (card #86).
    if (method === "GET" && path === "/me") {
      const a = this.requireAuth(req)
      const relayUrl = this.getRelayUrl?.() ?? this.relayUrl
      if (a.ok) return this.json({ paired: true, device: a.device.name, relayUrl, pushRelayUrl: this.relayUrl }, 200)
      return this.json(a.throttled ? { error: "rate limited" } : { paired: false }, this.authFailureStatus(a))
    }

    // Native pairing claim (spec §3.4). Two paths, independent of whether a
    // claimStore exists (it always does in production):
    //   • a claimSecret is supplied → consume it → mint (add a device to any host).
    //   • no secret → trust-on-first-connect, permitted ONLY on a brand-new broker
    //     (no devices, not onboarded). This is how the FIRST device bootstraps —
    //     it must work with the claimStore present, or fresh onboarding deadlocks.
    if (method === "POST" && path === "/pair/claim") {
      const info = this.getHostInfo?.()
      const body = (await req.json().catch(() => ({}))) as Record<string, unknown>
      const name = (((body.deviceName as string | undefined) ?? (body.name as string | undefined))?.trim()) || undefined
      const mint = this.mintDeviceToken ?? ((n: string) => this.store.mint(n))
      const secret = typeof body.claimSecret === "string" ? body.claimSecret : ""

      if (secret) {
        if (!this.claimStore || !this.claimStore.consume(secret)) return new Response("unauthorized", { status: 401 })
        const minted = mint(name ?? "device")
        this.store.touch(minted.token)
        if (this.opts.telemetry) this.newlyPairedTokens.add(minted.token)
        const host = info ? { hostId: info.hostId, name: info.name, platform: info.platform, version: info.version } : undefined
        return this.json({ host, deviceToken: minted.token, name: minted.name })
      }

      // Secretless: trust-on-first-connect, brand-new broker only.
      const onboarded = this.opts.getAppConfig?.()?.onboarded ?? false
      if (this.store.list().length > 0 || onboarded) {
        return this.json({ error: "already set up — use normal pairing" }, 403)
      }
      const minted = mint(name ?? "setup")
      this.store.touch(minted.token)
      if (this.opts.telemetry) this.newlyPairedTokens.add(minted.token)
      return new Response(JSON.stringify({ paired: true, name: minted.name }), {
        status: 200,
        headers: {
          "content-type": "application/json",
          "set-cookie": buildAuthCookie(minted.token, { publicUrl: this.opts.publicUrl, proxyBaseDomain: this.opts.proxyBaseDomain }),
        },
      })
    }

    const auth = this.requireAuth(req)
    if (!auth.ok) return this.authFailureResponse(auth)

    // #79 Channels: accounts, rooms, drafts and requests (owner-only: every paired device is the owner).
    if (path === "/channels" || path.startsWith("/channels/")) {
      const r = this.opts.channelsRoute ? await this.opts.channelsRoute(req, path, method, auth.device.name) : null
      return r ?? this.json({ error: "Channels isn't running on this broker" }, 503)
    }

    // Mint a one-time pairing claim so an already-paired client (or the local
    // desktop wizard) can add ANOTHER device (spec §3.4). Authed-only.
    if (method === "POST" && path === "/pair/mint-claim") {
      if (!this.claimStore) return this.json({ error: "pairing claims unavailable" }, 503)
      const claim = this.claimStore.mintWithExpiry()
      return this.json({ claimSecret: claim.secret, expiresAt: new Date(claim.expiresAt).toISOString() })
    }

    // ── System: broker restart ──────────────────────────────────────────
    // Only a service manager (systemd / launchd) can bring the broker back, so a
    // broker that isn't under one — e.g. spawned by the desktop app — refuses
    // rather than stopping for good.
    if (method === "POST" && path === "/system/restart") {
      if (!restartService()) {
        return this.json({ ok: false, error: "the broker is not running under a service manager, so it can't restart itself" }, 409)
      }
      return this.json({ ok: true })
    }

    // ── System: one-click git install (spec "Git is required for hosting agents") ──
    // macOS: Apple's `xcode-select --install` opens on THIS computer; Windows: winget. Linux and
    // Windows without winget answer 400 {error:"manual", hint}. Same auth + CSRF as restart.
    if (method === "POST" && path === "/system/install-git") {
      if (!this.opts.installGit) return this.json({ error: "not configured" }, 503)
      try {
        const r = this.opts.installGit()
        return this.json(r.body, r.status)
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, 500)
      }
    }

    // ── Settings: nightly curator ───────────────────────────────────────────
    if (method === "GET" && path === "/settings/curator") {
      const cur = this.opts.getCuratorSettings?.()
      if (!cur) return this.json({ error: "curator unavailable" }, 503)
      return this.json({ ...cur, chats: this.opts.listChatIds?.() ?? [] })
    }
    if (method === "PUT" && path === "/settings/curator") {
      if (!this.opts.setCuratorSettings) return this.json({ error: "curator unavailable" }, 503)
      const body = await req.json().catch(() => ({}))
      const result = this.opts.setCuratorSettings(body)
      return this.json({ ...result, chats: this.opts.listChatIds?.() ?? [] })
    }
    if (method === "POST" && path === "/settings/curator/run-now") {
      if (!this.opts.runCuratorNow) return this.json({ error: "curator unavailable" }, 503)
      void this.opts.runCuratorNow() // fire-and-forget; run.ts guards re-entrancy
      return this.json({ ok: true })
    }

    // ── Settings: keep this computer awake (spec "Keep the computer awake while hosting") ──
    // Any authed caller may read it; only the host computer itself may change it — the decision
    // is "controls on the host computer only", enforced here, not just by hiding the toggle.
    if (method === "GET" && path === "/settings/keep-awake") {
      const state = this.opts.getKeepAwake?.()
      if (!state) return this.json({ error: "keep-awake unavailable" }, 503)
      return this.json(state)
    }
    if (method === "PUT" && path === "/settings/keep-awake") {
      if (directLoopback.get(req) !== true) return this.json({ error: "only on this computer" }, 403)
      if (!this.opts.setKeepAwake) return this.json({ error: "keep-awake unavailable" }, 503)
      const parsed = parseKeepAwakeBody(await req.json().catch(() => undefined))
      if ("error" in parsed) return this.json(parsed, 400)
      return this.json(this.opts.setKeepAwake(parsed))
    }

    // ── Settings: telemetry (TELEMETRY.md) ──
    // Any paired device may turn it off (unlike keep-awake): it's the owner's data, and someone who
    // only uses the phone app must be able to opt out.
    if (method === "GET" && path === "/settings/telemetry") {
      const t = this.opts.telemetry
      if (!t) return this.json({ error: "telemetry unavailable" }, 503)
      return this.json(t.getState())
    }
    if (method === "PUT" && path === "/settings/telemetry") {
      const t = this.opts.telemetry
      if (!t) return this.json({ error: "telemetry unavailable" }, 503)
      const parsed = parseTelemetryBody(await req.json().catch(() => undefined))
      if ("error" in parsed) return this.json(parsed, 400)
      const state = t.setEnabled(parsed.enabled)
      this.broadcastToAll({ type: "telemetry", ...state })
      return this.json(state)
    }
    if (method === "GET" && path === "/settings/telemetry/recent") {
      const t = this.opts.telemetry
      if (!t) return this.json({ error: "telemetry unavailable" }, 503)
      return this.json({ events: t.recent() })
    }

    // ── Forge: git connections + repo management ───────────────────────────
    if (path === "/forge/connections" && method === "GET") {
      const conns = this.opts.getForgeConnections?.(); if (!conns) return this.json({ error: "forge unavailable" }, 503)
      let cli = null; try { cli = await this.opts.getForgeCliStatus?.() ?? null } catch { cli = null }
      return this.json({ connections: conns, cli })
    }
    if (path === "/forge/connections" && method === "POST") {
      if (!this.opts.addForgeConnection) return this.json({ error: "forge unavailable" }, 503)
      const b = await req.json().catch(() => ({})) as any
      try {
        return this.json(await this.opts.addForgeConnection({
          kind: String(b.kind ?? ""), host: b.host ? String(b.host) : undefined, apiBase: b.apiBase ? String(b.apiBase) : undefined,
          token: String(b.token ?? ""), source: b.source === "cli" ? "cli" : "pat", transport: b.transport === "ssh" ? "ssh" : "https",
        }))
      } catch (e: any) { return this.json({ error: e?.message ?? String(e) }, 400) }
    }
    if (path === "/forge/connections/import" && method === "POST") {
      if (!this.opts.importForgeCli) return this.json({ error: "forge unavailable" }, 503)
      const b = await req.json().catch(() => ({})) as any
      try { return this.json(await this.opts.importForgeCli(String(b.kind ?? ""), b.transport === "ssh" ? "ssh" : "https")) }
      catch (e: any) { return this.json({ error: e?.message ?? String(e) }, 400) }
    }
    {
      const fm = path.match(/^\/forge\/connections\/(.+)$/)
      if (fm && method === "DELETE") {
        if (!this.opts.removeForgeConnection) return this.json({ error: "forge unavailable" }, 503)
        this.opts.removeForgeConnection(decodeURIComponent(fm[1]!)); return this.json({ ok: true })
      }
    }
    if (path === "/forge/search" && method === "POST") {
      if (!this.opts.searchForgeRepos) return this.json({ error: "forge unavailable" }, 503)
      const b = await req.json().catch(() => ({})) as any
      try { return this.json(await this.opts.searchForgeRepos(String(b.query ?? ""))) }
      catch (e: any) { return this.json({ error: e?.message ?? String(e) }, 400) }
    }
    if (path === "/forge/clone" && method === "POST") {
      if (!this.opts.cloneForgeRepo) return this.json({ error: "forge unavailable" }, 503)
      const b = await req.json().catch(() => ({})) as any
      try { return this.json(await this.opts.cloneForgeRepo(String(b.connectionId ?? ""), String(b.owner ?? ""), String(b.name ?? ""))) }
      catch (e: any) { return this.json({ error: e?.message ?? String(e) }, 400) }
    }
    if (path === "/forge/create" && method === "POST") {
      if (!this.opts.createForgeRepo) return this.json({ error: "forge unavailable" }, 503)
      const b = await req.json().catch(() => ({})) as any
      try { return this.json(await this.opts.createForgeRepo({ connectionId: String(b.connectionId ?? ""), name: String(b.name ?? ""), owner: b.owner ? String(b.owner) : undefined, private: b.private !== false })) }
      catch (e: any) { return this.json({ error: e?.message ?? String(e) }, 400) }
    }
    if (path === "/forge/create-local" && method === "POST") {
      if (!this.opts.createLocalRepo) return this.json({ error: "forge unavailable" }, 503)
      const b = await req.json().catch(() => ({})) as any
      try { return this.json(await this.opts.createLocalRepo(String(b.name ?? ""))) }
      catch (e: any) { return this.json({ error: e?.message ?? String(e) }, 400) }
    }
    if (path === "/forge/cloned" && method === "GET") {
      const list = this.opts.listClonedRepos?.(); if (!list) return this.json({ error: "forge unavailable" }, 503)
      return this.json({ repos: list })
    }
    if (path === "/forge/cloned" && method === "DELETE") {
      if (!this.opts.removeClonedRepo) return this.json({ error: "forge unavailable" }, 503)
      const b = await req.json().catch(() => ({})) as any
      try { this.opts.removeClonedRepo(String(b.path ?? "")); return this.json({ ok: true }) }
      catch (e: any) { return this.json({ error: e?.message ?? String(e) }, 400) }
    }
    if (path === "/forge/cloned/pull" && method === "POST") {
      if (!this.opts.pullClonedRepo) return this.json({ error: "forge unavailable" }, 503)
      const b = await req.json().catch(() => ({})) as any
      try { return this.json(this.opts.pullClonedRepo(String(b.path ?? ""))) }
      catch (e: any) { return this.json({ error: e?.message ?? String(e) }, 400) }
    }

    // ── Model discovery ────────────────────────────────────────────────────
    if (method === "GET" && path === "/models") {
      const agent = url.searchParams.get("agent")
      if (!agent || !isAgentKind(agent)) return this.json({ error: "invalid agent" }, 400)
      let models = this.opts.getModels?.(agent) ?? []
      if (models.length === 0 && this.opts.refreshModels) {
        await this.opts.refreshModels(agent)
        models = this.opts.getModels?.(agent) ?? []
      }
      return this.json({ models })
    }

    // ── Settings: app config ────────────────────────────────────────────────
    if (method === "GET" && path === "/settings/config") {
      const cfg = this.opts.getAppConfig?.()
      if (!cfg) return this.json({ error: "config unavailable" }, 503)
      return this.json(this.withVoiceCaps(redactAppConfig(cfg)))
    }
    if (method === "PUT" && path === "/settings/config") {
      if (!this.opts.setAppConfig) return this.json({ error: "config unavailable" }, 503)
      const body = await req.json().catch(() => ({}))
      const updated = this.opts.setAppConfig(body as Partial<import("../../core/settings/app-config").AppConfig>)
      return this.json(this.withVoiceCaps(redactAppConfig(updated)))
    }

    // ── Voice cleanup glossary ──────────────────────────────────────────────
    // The app reads/edits the project-term glossary fed to the voice-cleanup
    // prompt (and, later, the on-device recognizer). Persisted via app-config;
    // GET always returns a list (default-seeded by resolveAppConfig).
    if (method === "GET" && path === "/config/voice-glossary") {
      const cfg = this.opts.getAppConfig?.()
      if (!cfg) return this.json({ error: "config unavailable" }, 503)
      return this.json({ glossary: cfg.voiceCleanupGlossary ?? [] })
    }
    if (method === "PUT" && path === "/config/voice-glossary") {
      if (!this.opts.setAppConfig) return this.json({ error: "config unavailable" }, 503)
      const body = await req.json().catch(() => ({})) as { glossary?: unknown }
      const updated = this.opts.setAppConfig({ voiceCleanupGlossary: body.glossary as string[] | undefined })
      return this.json({ glossary: updated.voiceCleanupGlossary ?? [] })
    }

    // ── Settings: exposure ─────────────────────────────────────────────────
    if (method === "GET" && path === "/settings/exposure") {
      const e = this.opts.getExposure?.()
      if (!e) return this.json({ error: "exposure unavailable" }, 503)
      return this.json(e)
    }
    if (method === "POST" && path === "/settings/exposure/validate") {
      if (!this.opts.validateExposure) return this.json({ error: "validate unavailable" }, 503)
      return this.json(await this.opts.validateExposure())
    }

    // ── Settings: soul (retired, spec §6) ───────────────────────────────────
    if (path === "/settings/soul") {
      return this.json({ error: "soul.md is retired: each agent has its own memory in ~/.mux/agent-memory/<id>.md" }, 410)
    }
    // ── Settings: web editor (LSP servers, etc.) ─────────────────────────────
    if (method === "GET" && path === "/settings/editor") {
      const view = this.opts.getEditorSettings?.()
      if (!view) return this.json({ error: "editor settings unavailable" }, 503)
      return this.json(view)
    }
    if (method === "PUT" && path === "/settings/editor") {
      if (!this.opts.setEditorSettings) return this.json({ error: "editor settings unavailable" }, 503)
      const body = await req.json().catch(() => ({}))
      return this.json(this.opts.setEditorSettings(body))
    }
    if (method === "POST" && path.match(/^\/settings\/editor\/lsp\/[^/]+\/install$/)) {
      if (!this.opts.installEditorLspServer) return this.json({ error: "editor settings unavailable" }, 503)
      const serverId = decodeURIComponent(path.split("/")[4]!)
      const result = await this.opts.installEditorLspServer(serverId)
      return this.json(result)
    }
    if (method === "POST" && path === "/settings/editor/lsp/custom") {
      if (!this.opts.addCustomEditorLspServer) return this.json({ error: "editor settings unavailable" }, 503)
      const body = await req.json().catch(() => ({}))
      const result = this.opts.addCustomEditorLspServer(body)
      return this.json(result, result.ok ? 200 : 400)
    }
    if (method === "DELETE" && path.match(/^\/settings\/editor\/lsp\/custom\/[^/]+$/)) {
      if (!this.opts.removeCustomEditorLspServer) return this.json({ error: "editor settings unavailable" }, 503)
      const serverId = decodeURIComponent(path.split("/")[5]!)
      const result = this.opts.removeCustomEditorLspServer(serverId)
      return this.json(result, result.ok ? 200 : 400)
    }

    if (method === "GET" && path === "/agents/models") {
      const catalog = this.opts.getAgentModels?.()
      if (!catalog) return this.json({ error: "agent models unavailable" }, 503)
      return this.json(catalog)
    }

    // An Agent's avatar JSON (core/agents/avatar). 404 when it has none (the client draws its default).
    const avatarMatch = method === "GET" ? /^\/agents\/([A-Za-z0-9_-]+)\/avatar$/.exec(path) : null
    // PUT: set an Agent's avatar from a client (the sidebar's "Change character…").
    const avatarPut = method === "PUT" ? /^\/agents\/([A-Za-z0-9_-]+)\/avatar$/.exec(path) : null
    if (avatarPut) {
      const id = avatarPut[1]!
      const agent = this.opts.getSessionsSnapshot?.().find((s) => s.id === id)
      if (!agent || agent.role !== "personal_assistant") return this.json({ error: "not an agent" }, 404)
      const check = checkAvatar(await req.text())
      if (!check.ok) return this.json({ error: "invalid avatar", errors: check.errors }, 400)
      writeAvatar(id, check.text!)
      this.opts.agentAvatarChanged?.(id)
      return this.json({ ok: true })
    }
    if (avatarMatch) {
      const text = readAvatar(avatarMatch[1]!)
      if (text == null || !checkAvatar(text).ok) return this.json({ error: "no avatar" }, 404)
      return new Response(text, { headers: { "content-type": "application/json", "cache-control": "no-cache" } })
    }
    if (method === "GET" && path === "/agents/status") {
      const statuses = this.opts.getAgentStatuses?.()
      if (!statuses) return this.json({ error: "agent detection unavailable" }, 503)
      return this.json(statuses)
    }

    if (method === "POST" && path.match(/^\/agents\/[^/]+\/login$/)) {
      const kind = decodeURIComponent(path.split("/")[2]!)
      if (!this.opts.startAgentLogin) return this.json({ error: "login unavailable" }, 503)
      return this.json(this.opts.startAgentLogin(kind))
    }
    if (method === "GET" && path.match(/^\/agents\/[^/]+\/login$/)) {
      const kind = decodeURIComponent(path.split("/")[2]!)
      const st = this.opts.getAgentLogin?.(kind)
      return st ? this.json(st) : this.json({ error: "no login in progress" }, 404)
    }
    if (method === "POST" && path.match(/^\/agents\/[^/]+\/login\/cancel$/)) {
      const kind = decodeURIComponent(path.split("/")[2]!)
      this.opts.cancelAgentLogin?.(kind)
      return this.json({ ok: true })
    }
    if (method === "POST" && path.match(/^\/agents\/[^/]+\/login\/code$/)) {
      const kind = decodeURIComponent(path.split("/")[2]!)
      const body = (await req.json().catch(() => ({}))) as { code?: string }
      if (!body.code) return this.json({ error: "code required" }, 400)
      this.opts.sendAgentLoginCode?.(kind, body.code)
      return this.json({ ok: true })
    }

    // ── #92 demo: force a wait for a usage-limit reset on a session (paired clients only, like every /debug route) ──
    if (path === "/debug/limit-wait" && method === "POST" && this.opts.accounts?.forceLimitWait) {
      const body = (await req.json().catch(() => ({}))) as { session?: unknown; minutes?: unknown }
      const minutes = Number(body.minutes)
      if (typeof body.session !== "string" || !body.session || !Number.isFinite(minutes) || minutes <= 0 || minutes > 24 * 60) {
        return this.json({ error: "session and minutes (1..1440) required" }, 400)
      }
      return this.opts.accounts.forceLimitWait(body.session, minutes) ? this.json({ ok: true }) : this.json({ error: "no such session" }, 404)
    }

    // ── a session's wait for a usage-limit reset (#92): Cancel, Resume now ──
    const limitWait = path.match(/^\/sessions\/([^/]+)\/limit-wait(\/resume)?$/)
    if (limitWait) {
      const api = this.opts.accounts
      const id = decodeURIComponent(limitWait[1]!)
      if (method === "DELETE" && !limitWait[2] && api?.cancelLimitWait) {
        return api.cancelLimitWait(id) ? this.json({ ok: true }) : this.json({ error: "no limit wait" }, 404)
      }
      if (method === "POST" && limitWait[2] && api?.resumeLimitWait) {
        return (await api.resumeLimitWait(id)) ? this.json({ ok: true }) : this.json({ error: "no limit wait" }, 404)
      }
      return this.json({ error: "not found" }, 404)
    }

    // ── #106 demo: mark a login signed out to try that state (paired clients only, like every /debug route) ──
    if (path === "/debug/account-expired" && method === "POST" && this.opts.accounts?.markExpired) {
      const body = (await req.json().catch(() => ({}))) as { account?: unknown }
      if (typeof body.account !== "string" || !body.account) return this.json({ error: "account required" }, 400)
      return (await this.opts.accounts.markExpired(body.account)) ? this.json({ ok: true }) : this.json({ error: "no such account" }, 404)
    }

    // ── accounts (one registry for every agent; secrets go in, never out) ──
    if (path === "/accounts" || path.startsWith("/accounts/") || path === "/settings/accounts" || path.match(/^\/sessions\/[^/]+\/account$/)) {
      const api = this.opts.accounts
      if (!api) return this.json({ error: "accounts unavailable" }, 503)
      try {
        if (method === "GET" && path === "/accounts") {
          const agent = url.searchParams.get("agent") || undefined
          return this.json({ accounts: await api.list(agent) })
        }
        if (method === "POST" && path === "/accounts") {
          const body = (await req.json().catch(() => ({}))) as Record<string, unknown>
          return this.json(await api.add(body))
        }
        if (method === "POST" && path === "/accounts/login") {
          const body = (await req.json().catch(() => ({}))) as Record<string, unknown>
          return this.json(api.startLogin(body))
        }
        const login = path.match(/^\/accounts\/login\/([^/]+)(?:\/(code|cancel))?$/)
        if (login) {
          const loginId = decodeURIComponent(login[1]!)
          if (method === "GET" && !login[2]) {
            const st = api.loginState(loginId)
            return st ? this.json(st) : this.json({ error: "no such login" }, 404)
          }
          if (method === "POST" && login[2] === "code") {
            const body = (await req.json().catch(() => ({}))) as { code?: unknown }
            if (typeof body.code !== "string" || !body.code.trim()) return this.json({ error: "code required" }, 400)
            api.submitCode(loginId, body.code)
            return this.json({ ok: true })
          }
          if (method === "POST" && login[2] === "cancel") {
            api.cancelLogin(loginId)
            return this.json({ ok: true })
          }
        }
        const removal = path.match(/^\/accounts\/([^/]+)\/removal$/)
        if (removal && method === "GET") return this.json(await api.removalPlan(decodeURIComponent(removal[1]!)))
        const one = path.match(/^\/accounts\/([^/]+)$/)
        if (one && method === "DELETE") {
          const deleteHome = url.searchParams.get("deleteHome")
          await api.remove(decodeURIComponent(one[1]!), { deleteHome: deleteHome === "1" || deleteHome === "true" })
          return this.json({ ok: true })
        }
        const sessionAccount = path.match(/^\/sessions\/([^/]+)\/account$/)
        if (sessionAccount && method === "POST") {
          const body = (await req.json().catch(() => ({}))) as { account?: unknown }
          if (typeof body.account !== "string" || !body.account.trim()) return this.json({ error: "account required" }, 400)
          return this.json(await api.setSessionAccount(decodeURIComponent(sessionAccount[1]!), body.account.trim()))
        }
        if (path === "/settings/accounts" && method === "GET") return this.json(api.getSettings())
        if (path === "/settings/accounts" && method === "PUT") {
          const body = (await req.json().catch(() => ({}))) as Record<string, unknown>
          return this.json(api.setSettings(body))
        }
        return this.json({ error: "not found" }, 404)
      } catch (err: any) {
        const status = typeof err?.status === "number" ? err.status : 500
        return this.json({ error: err?.message ?? String(err), ...(err?.code ? { code: err.code } : {}) }, status)
      }
    }

    // ── agent install (broker shells out to the agent's official installer) ──
    if (method === "POST" && path.match(/^\/agents\/[^/]+\/install$/)) {
      const kind = decodeURIComponent(path.split("/")[2]!)
      if (!this.opts.startAgentInstall) return this.json({ error: "install unavailable" }, 503)
      if (!isAgentKind(kind)) return this.json({ error: `unknown agent: ${kind}` }, 400)
      const { job, alreadyRunning } = this.opts.startAgentInstall(kind)
      // 409 (with the live job) when one is already running, so the client can
      // just resume polling instead of starting a duplicate.
      return this.json(job, alreadyRunning ? 409 : 200)
    }
    if (method === "GET" && path.match(/^\/agents\/[^/]+\/install$/)) {
      const kind = decodeURIComponent(path.split("/")[2]!)
      const job = this.opts.getAgentInstall?.(kind)
      if (!job) return this.json({ error: "no install in progress" }, 404)
      return this.json(job)
    }

    // ── opencode provider auth (multi-provider: OAuth browser login + API key) ──
    if (method === "GET" && path === "/opencode/providers") {
      if (!this.opts.listOpenCodeProviders) return this.json({ error: "unavailable" }, 503)
      try { return this.json(await this.opts.listOpenCodeProviders()) }
      catch (e: any) { return this.json({ error: e?.message ?? "failed to list providers" }, 500) }
    }
    if (method === "POST" && path === "/opencode/auth/key") {
      const body = (await req.json().catch(() => ({}))) as { providerId?: string; key?: string }
      if (!body.providerId || !body.key) return this.json({ error: "providerId and key required" }, 400)
      try {
        await this.opts.setOpenCodeApiKey?.(body.providerId, body.key)
        const pairedOpenCodeProvider = body.providerId === "opencode"
          ? "opencode-go"
          : body.providerId === "opencode-go"
            ? "opencode"
            : undefined
        if (pairedOpenCodeProvider) {
          await this.opts.setOpenCodeApiKey?.(pairedOpenCodeProvider, body.key)
        }
        return this.json({ ok: true })
      }
      catch (e: any) { return this.json({ error: e?.message ?? "failed to save key" }, 500) }
    }
    if (method === "POST" && path === "/opencode/auth/oauth/start") {
      const body = (await req.json().catch(() => ({}))) as { providerId?: string; method?: number }
      if (!body.providerId || body.method == null) return this.json({ error: "providerId and method required" }, 400)
      try { return this.json((await this.opts.startOpenCodeOAuth?.(body.providerId, body.method)) ?? {}) }
      catch (e: any) { return this.json({ error: e?.message ?? "failed to start oauth" }, 500) }
    }
    if (method === "POST" && path === "/opencode/auth/oauth/finish") {
      const body = (await req.json().catch(() => ({}))) as { providerId?: string; method?: number; code?: string }
      if (!body.providerId || body.method == null || !body.code) return this.json({ error: "providerId, method, code required" }, 400)
      try { await this.opts.finishOpenCodeOAuth?.(body.providerId, body.method, body.code); return this.json({ ok: true }) }
      catch (e: any) { return this.json({ error: e?.message ?? "failed to finish oauth" }, 500) }
    }

    // ── Editor filesystem routes ────────────────────────────────────────────
    if (method === "GET" && path.match(/^\/sessions\/[^/]+\/fs$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const workdir = this.opts.getSessionWorkdir?.(id)
      if (!workdir) return this.json({ error: "session not found" }, 404)
      const fs = new WorkdirFs(this.fss, workdir)
      const relPath = url.searchParams.get("path") ?? "."
      try {
        return this.json(await fs.listDir(relPath))
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, err?.code === "ENOENT" ? 404 : 400)
      }
    }
    if (method === "GET" && path.match(/^\/sessions\/[^/]+\/fs\/read$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const workdir = this.opts.getSessionWorkdir?.(id)
      if (!workdir) return this.json({ error: "session not found" }, 404)
      const fs = new WorkdirFs(this.fss, workdir)
      const filePath = url.searchParams.get("path") ?? ""
      try {
        const content = await fs.readFile(filePath)
        return new Response(content, { headers: { "content-type": "text/plain; charset=utf-8" } })
      } catch (err: any) {
        const msg = err?.message ?? String(err)
        const status = err?.code === "TOO_LARGE" ? 413 : err?.code === "BINARY" ? 415 : err?.code === "ENOENT" ? 404 : 400
        return new Response(msg, { status })
      }
    }
    if (method === "PUT" && path.match(/^\/sessions\/[^/]+\/fs\/write$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const workdir = this.opts.getSessionWorkdir?.(id)
      if (!workdir) return this.json({ error: "session not found" }, 404)
      const fs = new WorkdirFs(this.fss, workdir)
      const filePath = url.searchParams.get("path") ?? ""
      const content = await req.text()
      try {
        const result = await fs.writeFile(filePath, content)
        return this.json(result)
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, 400)
      }
    }
    if (method === "GET" && path.match(/^\/sessions\/[^/]+\/fs\/search$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const workdir = this.opts.getSessionWorkdir?.(id)
      if (!workdir) return this.json({ error: "session not found" }, 404)
      const fs = new WorkdirFs(this.fss, workdir)
      const query = url.searchParams.get("q") ?? ""
      try {
        const results = await fs.searchFiles(query)
        return this.json(results)
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, err?.code === "ENOENT" ? 404 : 400)
      }
    }
    // Deprecated: shipped clients only. Current clients use /changes + /changes/blob.
    if (method === "GET" && path.match(/^\/sessions\/[^/]+\/fs\/diff$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const workdir = this.opts.getSessionWorkdir?.(id)
      if (!workdir) return this.json({ error: "session not found" }, 404)
      const baseCommits = this.opts.getSessionBaseCommits?.(id) ?? {}
      const createdAt = this.opts.getSessionCreatedAt?.(id)
      const baseSpec = url.searchParams.get("base") ?? undefined
      const repos = await computeWorkdirDiff(workdir, baseCommits, createdAt, baseSpec)
      const comments = await Promise.all((this.opts.reviewList?.(id) ?? []).map(async (c) => {
        const sess = this.opts.reviewSession?.(id)
        const repoAbs = c.repo ? join(sess?.workdir ?? workdir, c.repo) : (sess?.workdir ?? workdir)
        const { currentLine, outdated } = await reanchor(repoAbs, c)
        return { ...c, currentLine, outdated }
      }))
      return this.json({ repos, comments })
    }
    if (method === "GET" && path.match(/^\/sessions\/[^/]+\/fs\/refs$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const workdir = this.opts.getSessionWorkdir?.(id)
      if (!workdir) return this.json({ error: "session not found" }, 404)
      return this.json({ repos: await listRepoRefs(workdir) })
    }
    if (method === "GET" && path.match(/^\/sessions\/[^/]+\/changes$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const workdir = this.opts.getSessionWorkdir?.(id)
      if (!workdir) return this.json({ error: "session not found" }, 404)
      const baseCommits = this.opts.getSessionBaseCommits?.(id) ?? {}
      const createdAt = this.opts.getSessionCreatedAt?.(id)
      const { repos } = await listChanges(workdir, baseCommits, createdAt, url.searchParams.get("base") ?? undefined)
      const comments = await Promise.all((this.opts.reviewList?.(id) ?? []).map(async (c) => {
        const sess = this.opts.reviewSession?.(id)
        const repoAbs = c.repo ? join(sess?.workdir ?? workdir, c.repo) : (sess?.workdir ?? workdir)
        const { currentLine, outdated } = await reanchor(repoAbs, c)
        return { ...c, currentLine, outdated }
      }))
      return this.json({ repos, comments })
    }
    if (method === "GET" && path.match(/^\/(sessions|workspaces)\/[^/]+\/git\/history$/)) {
      const [, scope, rawId] = path.split("/")
      const id = decodeURIComponent(rawId!)
      const workdir = scope === "sessions" ? this.opts.getSessionWorkdir?.(id) : this.opts.getWorkspaceWorkdir?.(id)
      if (!workdir) return this.json({ error: `${scope === "sessions" ? "session" : "workspace"} not found` }, 404)
      const repo = url.searchParams.get("repo") ?? ""
      const found = (await discoverReposCached(workdir)).find((r) => r.relPath === repo)
        ?? (await discoverReposCached(workdir, { fresh: true })).find((r) => r.relPath === repo)
      if (!found) return this.json({ error: "repo not found" }, 404)
      // The chat's own base, only for the chat's own repo; a workspace has none of its own.
      const base = scope === "sessions" && repo === "" ? this.opts.getSessionGitBase?.(id)?.base ?? null : null
      return this.json(await history(found.absPath, base))
    }
    if (method === "POST" && path.match(/^\/sessions\/[^/]+\/git\/latest$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const workdir = this.opts.getSessionWorkdir?.(id)
      if (!workdir) return this.json({ error: "session not found" }, 404)
      const g = this.opts.getSessionGitBase?.(id)
      if (!g) return this.json({ status: "failed", message: "this chat has no base branch" }, 409)
      const r = await getLatest(workdir, g.repoRoot, g.base)
      return this.json(r, r.status === "failed" ? 409 : 200)
    }
    // #72: undo a clean Get latest ({before, after} from its answer); refused once the branch moved on.
    if (method === "POST" && path.match(/^\/sessions\/[^/]+\/git\/latest\/undo$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const workdir = this.opts.getSessionWorkdir?.(id)
      if (!workdir) return this.json({ error: "session not found" }, 404)
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      const sha = /^[0-9a-f]{7,64}$/i
      if (typeof body.before !== "string" || typeof body.after !== "string" || !sha.test(body.before) || !sha.test(body.after)) {
        return this.json({ error: "bad request" }, 400)
      }
      const r = await undoLatest(workdir, body.before, body.after)
      return this.json(r, r.ok ? 200 : 409)
    }
    if (method === "POST" && path.match(/^\/sessions\/[^/]+\/git\/(stage|discard|commit|uncommit|resolve|abort|revert|branch|tag)$/)) {
      const workdir = this.opts.getSessionWorkdir?.(decodeURIComponent(path.split("/")[2]!))
      if (!workdir) return this.json({ error: "session not found" }, 404)
      return this.gitWrite(workdir, path.split("/")[4]!, req)
    }
    if (method === "GET" && path.match(/^\/sessions\/[^/]+\/changes\/blob$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const workdir = this.opts.getSessionWorkdir?.(id)
      if (!workdir) return this.json({ error: "session not found" }, 404)
      return this.changesBlob(workdir, url, req)
    }

    // ── Editor filesystem routes, workspace-scoped ──────────────────────────
    // Byte-for-byte the same handlers as the /sessions/:id/fs* block above,
    // resolving the workdir from the workspace instead of the session. Spec §7.4.
    //
    // WorkdirFs (src/core/fs/legacy.ts) enforces containment server-side for these
    // legacy RELATIVE routes: a path that escapes the root throws, and that is their
    // boundary (the client's own guard is redundant defense). It is not the host's
    // security boundary in general: /fs/* below takes any absolute path and is trusted
    // at the device level (a paired device's token), like a terminal.
    if (method === "GET" && path.match(/^\/workspaces\/[^/]+\/fs$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const workdir = this.opts.getWorkspaceWorkdir?.(id)
      if (!workdir) return this.json({ error: "workspace not found" }, 404)
      const fs = new WorkdirFs(this.fss, workdir)
      const relPath = url.searchParams.get("path") ?? "."
      try {
        return this.json(await fs.listDir(relPath))
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, err?.code === "ENOENT" ? 404 : 400)
      }
    }
    if (method === "GET" && path.match(/^\/workspaces\/[^/]+\/fs\/read$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const workdir = this.opts.getWorkspaceWorkdir?.(id)
      if (!workdir) return this.json({ error: "workspace not found" }, 404)
      const fs = new WorkdirFs(this.fss, workdir)
      const filePath = url.searchParams.get("path") ?? ""
      try {
        const content = await fs.readFile(filePath)
        return new Response(content, { headers: { "content-type": "text/plain; charset=utf-8" } })
      } catch (err: any) {
        const msg = err?.message ?? String(err)
        const status = err?.code === "TOO_LARGE" ? 413 : err?.code === "BINARY" ? 415 : err?.code === "ENOENT" ? 404 : 400
        return new Response(msg, { status })
      }
    }
    if (method === "PUT" && path.match(/^\/workspaces\/[^/]+\/fs\/write$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const workdir = this.opts.getWorkspaceWorkdir?.(id)
      if (!workdir) return this.json({ error: "workspace not found" }, 404)
      const fs = new WorkdirFs(this.fss, workdir)
      const filePath = url.searchParams.get("path") ?? ""
      const content = await req.text()
      try {
        const result = await fs.writeFile(filePath, content)
        return this.json(result)
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, 400)
      }
    }
    if (method === "GET" && path.match(/^\/workspaces\/[^/]+\/fs\/search$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const workdir = this.opts.getWorkspaceWorkdir?.(id)
      if (!workdir) return this.json({ error: "workspace not found" }, 404)
      const fs = new WorkdirFs(this.fss, workdir)
      const query = url.searchParams.get("q") ?? ""
      try {
        const results = await fs.searchFiles(query)
        return this.json(results)
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, err?.code === "ENOENT" ? 404 : 400)
      }
    }
    // Deprecated: shipped clients only. Current clients use /changes + /changes/blob.
    if (method === "GET" && path.match(/^\/workspaces\/[^/]+\/fs\/diff$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const workdir = this.opts.getWorkspaceWorkdir?.(id)
      if (!workdir) return this.json({ error: "workspace not found" }, 404)
      // Workspace id is not a session id, but "session-start" must still mean the
      // start of the work — resolve the baseline from the workspace's oldest
      // session. With no baseline at all every tracked file diffs against the
      // empty tree, which is why the whole repo used to show up as added.
      const base = this.opts.getWorkspaceDiffBase?.(id)
      const baseCommits: Record<string, string> = base?.baseCommits ?? {}
      const createdAt = base?.createdAt
      const baseSpec = url.searchParams.get("base") ?? undefined
      const repos = await computeWorkdirDiff(workdir, baseCommits, createdAt, baseSpec)
      const comments: unknown[] = []
      return this.json({ repos, comments })
    }
    if (method === "GET" && path.match(/^\/workspaces\/[^/]+\/fs\/refs$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const workdir = this.opts.getWorkspaceWorkdir?.(id)
      if (!workdir) return this.json({ error: "workspace not found" }, 404)
      return this.json({ repos: await listRepoRefs(workdir) })
    }
    if (method === "GET" && path.match(/^\/workspaces\/[^/]+\/changes$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const workdir = this.opts.getWorkspaceWorkdir?.(id)
      if (!workdir) return this.json({ error: "workspace not found" }, 404)
      const base = this.opts.getWorkspaceDiffBase?.(id)
      const { repos } = await listChanges(workdir, base?.baseCommits ?? {}, base?.createdAt, url.searchParams.get("base") ?? undefined)
      return this.json({ repos, comments: [] })
    }
    if (method === "POST" && path.match(/^\/workspaces\/[^/]+\/git\/(stage|discard|commit|uncommit|resolve|abort|revert|branch|tag)$/)) {
      const workdir = this.opts.getWorkspaceWorkdir?.(decodeURIComponent(path.split("/")[2]!))
      if (!workdir) return this.json({ error: "workspace not found" }, 404)
      return this.gitWrite(workdir, path.split("/")[4]!, req)
    }
    if (method === "GET" && path.match(/^\/workspaces\/[^/]+\/changes\/blob$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const workdir = this.opts.getWorkspaceWorkdir?.(id)
      if (!workdir) return this.json({ error: "workspace not found" }, 404)
      return this.changesBlob(workdir, url, req)
    }

    // ── Host file system (spec 2026-09-27 §4.4) ─────────────────────────────
    // Absolute paths anywhere on the host, no deny-list: the same trust as a terminal.
    // That is only sound because this block sits BELOW the device-token gate above
    // (`requireAuth`): the credential is a paired device's token (Bearer or the
    // cmux_token cookie, which holds the same token), and requests addressed to a
    // proxied port — subdomain host or /p/<slug>/ — are routed to the proxy before
    // `routeRequest`, so a public proxy link can never reach here. fs-routes.test.ts
    // pins both.
    if (path === "/fs/list" || path === "/fs/stat" || path === "/fs/read" || path === "/fs/raw" || path === "/fs/write" || path === "/fs/search" || path === "/fs/ops") {
      const p = url.searchParams.get("path") ?? ""
      try {
        await this.opts.folderReady?.(p)
        if (method === "GET" && path === "/fs/list") return this.json(await this.fss.list(p))
        if (method === "GET" && path === "/fs/stat") return this.json(await this.fss.stat(p))
        if (method === "GET" && path === "/fs/read") {
          return new Response(await this.fss.read(p), { headers: { "content-type": "text/plain; charset=utf-8" } })
        }
        if (method === "GET" && path === "/fs/raw") {
          const f = await this.fss.raw(p)
          // Bytes for an in-app preview, never a page: `attachment` + a sandbox CSP + nosniff keep
          // an HTML or SVG file from running script on this origin if it is ever navigated to.
          return new Response(Bun.file(f.path), {
            headers: {
              "content-type": Bun.file(f.path).type || "application/octet-stream",
              "content-length": String(f.size),
              "content-disposition": "attachment",
              "content-security-policy": "sandbox",
              "x-content-type-options": "nosniff",
              "cache-control": "private, no-store",
            },
          })
        }
        if (method === "PUT" && path === "/fs/write") {
          // The editor can't open files over 1 MB anyway; don't buffer a huge body twice.
          if (Number(req.headers.get("content-length") ?? "0") > FS_WRITE_MAX_BYTES) {
            return this.json({ error: "TOO_LARGE", message: `body over ${FS_WRITE_MAX_BYTES} bytes` }, 413)
          }
          return this.json(await this.fss.write(p, await req.text()))
        }
        if (method === "GET" && path === "/fs/search") {
          const limit = Math.min(Math.max(Number(url.searchParams.get("limit") ?? "50") || 50, 1), 200)
          return this.json(await this.fss.search(url.searchParams.get("scope") ?? "", url.searchParams.get("q") ?? "", limit))
        }
        if (method === "POST" && path === "/fs/ops") {
          const body = await req.json().catch(() => null) as Record<string, unknown> | null
          const op = body?.op
          if (!body || typeof op !== "string" || typeof body.path !== "string") {
            return this.json({ error: "EINVAL", message: "op and path required" }, 400)
          }
          // `permanent` (a real, recursive delete instead of the trash) is only valid on delete,
          // and only as an explicit boolean: the app sends it after the user confirmed an EXDEV.
          if (body.permanent !== undefined && (op !== "delete" || typeof body.permanent !== "boolean")) {
            return this.json({ error: "EINVAL", message: "permanent must be a boolean and is only valid for delete" }, 400)
          }
          if (op === "rename" || op === "move") {
            if (typeof body.to !== "string") return this.json({ error: "EINVAL", message: `${op} needs to` }, 400)
            await this.fss.op({ op, path: body.path, to: body.to })
          } else if (op === "delete") {
            await this.fss.op(body.permanent === true ? { op, path: body.path, permanent: true } : { op, path: body.path })
          } else if (op === "mkdir" || op === "touch") {
            await this.fss.op({ op, path: body.path })
          } else {
            return this.json({ error: "EINVAL", message: `unknown op: ${op}` }, 400)
          }
          return new Response(null, { status: 204 })
        }
        return this.json({ error: "method not allowed" }, 405)
      } catch (e) {
        return this.fsErrorResponse(e)
      }
    }

    // #169: the conversations an agent already has on this computer, and importing the ones picked (always a copy,
    // in its own folder; see core/import/service.ts). Only ids the list offered can be imported, never a path.
    if (method === "GET" && path === "/sessions/importable") {
      if (!this.opts.listImportable) return this.json({ error: "not configured" }, 503)
      const agent = url.searchParams.get("agent") ?? "claude"
      if (!isImportableAgent(agent)) return this.json({ error: `can't import from ${agent}` }, 400)
      const days = Number(url.searchParams.get("days") ?? "0")
      try {
        return this.json({ agent, sessions: this.opts.listImportable(agent, Number.isFinite(days) && days > 0 ? Math.floor(days) : 0) })
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, 500)
      }
    }
    if (method === "POST" && path === "/sessions/import") {
      if (!this.opts.importSessions) return this.json({ error: "not configured" }, 503)
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      const agent = body.agent ?? "claude"
      if (!isImportableAgent(agent)) return this.json({ error: `can't import from ${String(agent)}` }, 400)
      const ids = Array.isArray(body.ids) ? body.ids.filter((v): v is string => typeof v === "string" && v.length > 0) : []
      if (ids.length === 0) return this.json({ error: "ids required" }, 400)
      if (ids.length > 200) return this.json({ error: "at most 200 at a time" }, 400)
      try {
        const results = await this.opts.importSessions(agent, ids, JSON.stringify({ kind: "device", name: auth.device.name }))
        return this.json({ results })
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, 500)
      }
    }
    if (method === "GET" && path === "/sessions") {
      // Watch-only enrichment: fold in agent phase, a last-message preview, and unread —
      // the signals the watch can't get over WebSocket. Reuses opts the route already has,
      // keyed exactly like the WS `subscribe` snapshot above (s.id ?? s.name).
      const reads = this.opts.getReads?.() ?? {}
      const enriched = this.opts.getSessionsSnapshot().map((s) => {
        const key = s.id ?? s.name
        const log = this.opts.getSessionLog(key)
        const extras = watchRowExtras(
          this.opts.getSessionAgentState?.(key) as { phase?: string; tool?: string } | undefined,
          log[log.length - 1] as { ts?: string; direction?: string; text?: string } | undefined,
          reads[key],
        )
        return { ...s, ...extras }
      })
      return this.json(enriched)
    }
    if (method === "GET" && path.match(/^\/sessions\/[^/]+\/chat-extras$/)) {
      // What an open chat needs beyond its messages; the snapshot leaves these out for chats
      // that were not on screen (`trimExtras`).
      const id = decodeURIComponent(path.split("/")[2]!)
      const activity = this.opts.getSessionActivity?.(id) ?? []
      const commands = this.opts.getSessionCommands?.(id) ?? []
      // The full subagent list, finished ones included: a `slimSubagents` snapshot sent only running ones.
      const subagents = this.opts.getSessionSubagents?.(id) ?? []
      if (this.opts.perf) this.perfNotes.set(req, { activity: activity.length, commands: commands.length, subagents: subagents.length })
      return this.json({
        activity,
        commands,
        commandsResolved: this.opts.getSessionCommandsResolved?.(id) ?? false,
        subagents,
      })
    }
    if (method === "GET" && path === "/search/messages") {
      if (!this.opts.searchMessages) return this.json({ error: "search unavailable" }, 503)
      const limit = Number(url.searchParams.get("limit") ?? "")
      return this.json({
        hits: this.opts.searchMessages(url.searchParams.get("q") ?? "", {
          limit: Number.isFinite(limit) && limit > 0 ? limit : undefined,
          sessionId: url.searchParams.get("session") || undefined,
        }),
      })
    }
    if (method === "GET" && path.startsWith("/sessions/") && path.endsWith("/messages")) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const t0 = performance.now()
      const log = this.opts.getSessionLog(id)
      const t1 = performance.now()
      await this.opts.enrichAttachments?.(log)
      if (this.opts.perf) {
        const round = (ms: number) => Math.round(ms * 10) / 10
        this.perfNotes.set(req, { count: log.length, logMs: round(t1 - t0), enrichMs: round(performance.now() - t1) })
      }
      return this.json(log)
    }
    if (method === "POST" && path.startsWith("/sessions/") && path.endsWith("/mute")) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      this.opts.setMute(id, !!body.muted)
      this.broadcastToAll({ type: "session_state", session: id, mute: !!body.muted })
      return this.json({ ok: true })
    }
    if (method === "POST" && path === "/notifications/seen") {
      // #190: a notification tapped or swiped away here (often from a closed app or the service worker): the same one
      // comes off the device's other screens. Body {keys: string[]}, each a notification's `key` as its push carried it.
      const auth = this.authenticate(req)
      if (!auth.ok) return this.json({ ok: false, error: "unauthorized" }, 401)
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      const keys = cleanKeys(body.keys)
      if (!keys.length) return this.json({ ok: false, error: "keys must be a non-empty list of notification keys" }, 400)
      this.opts.notificationsSeen?.(auth.device.name, keys)
      return this.json({ ok: true })
    }
    if (method === "POST" && path.match(/^\/sessions\/[^/]+\/read$/)) {
      // The watch (no WS, so no `viewing` frame) clears unread on open via this route.
      const id = decodeURIComponent(path.split("/")[2]!)
      this.opts.markRead?.(id)   // advances last_read_at + broadcasts session_read (main.ts:1121)
      return this.json({ ok: true })
    }
    {
      // #143: answer an agent's prompt over HTTP, e.g. from a notification's Allow / Deny with the app closed. Same
      // answer as the WebSocket's request_respond; like every API route, only a paired device's token gets here.
      const ask = method === "POST" ? path.match(/^\/sessions\/([^/]+)\/requests\/([^/]+)$/) : null
      if (ask) {
        if (!this.opts.respondRequest) return this.json({ ok: false, error: "requests not available" }, 503)
        const body = await req.json().catch(() => ({})) as Record<string, unknown>
        if (!body.answer || typeof body.answer !== "object") return this.json({ ok: false, error: "answer is required" }, 400)
        const auth = this.authenticate(req)
        const who = auth.ok ? { by: auth.device.name } : undefined
        const result = await this.opts.respondRequest(decodeURIComponent(ask[1]!), decodeURIComponent(ask[2]!), body.answer, who)
        return result.ok ? this.json({ ok: true }) : this.json({ ok: false, error: result.error }, 409)
      }
    }
    {
      const sub = method === "POST" ? path.match(/^\/sessions\/([^/]+)\/subagents\/([^/]+)\/(message|stop)$/) : null
      if (sub) {
        const id = decodeURIComponent(sub[1]!)
        const subagentId = decodeURIComponent(sub[2]!)
        if (sub[3] === "message") {
          if (!this.opts.messageSubagent) return this.json({ error: "not configured" }, 503)
          const body = await req.json().catch(() => ({})) as Record<string, unknown>
          const text = typeof body.text === "string" ? body.text.trim() : ""
          if (!text) return this.json({ error: "text required" }, 400)
          const result = await this.opts.messageSubagent(id, subagentId, text)
          return result.ok ? this.json(result) : this.json({ ok: false, error: result.error }, result.status)
        }
        if (!this.opts.stopSubagent) return this.json({ error: "not configured" }, 503)
        const result = await this.opts.stopSubagent(id, subagentId)
        return result.ok ? this.json(result) : this.json({ ok: false, error: result.error }, result.status)
      }
    }
    {
      const end = method === "POST" ? path.match(/^\/councils\/([^/]+)\/end$/) : null
      if (end) {
        if (!this.opts.endCouncil) return this.json({ error: "not configured" }, 503)
        const result = await this.opts.endCouncil(decodeURIComponent(end[1]!))
        return result.ok ? this.json(result) : this.json({ ok: false, error: result.error }, result.status)
      }
    }
    if (method === "POST" && path.match(/^\/sessions\/[^/]+\/interrupt$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      if (!this.opts.interruptSession) return this.json({ error: "not configured" }, 503)
      const result = await this.opts.interruptSession(id)
      if (!result.ok) return this.json({ error: result.reason ?? "interrupt failed" }, 400)
      return this.json({ ok: true })
    }
    if (method === "GET" && path.match(/^\/sessions\/[^/]+\/finish\/readiness$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      if (!this.opts.finishReadiness) return this.json({ error: "not configured" }, 503)
      const r = this.opts.finishReadiness(id)
      if (r && typeof r === "object" && "error" in r) return this.json(r, 404)
      return this.json(r)
    }
    if (method === "POST" && path.match(/^\/sessions\/[^/]+\/finish$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      if (!this.opts.finishSession) return this.json({ error: "not configured" }, 503)
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      const action = body.action === "pr" || body.action === "keep" || body.action === "discard" ? body.action : "merge"
      const result = await this.opts.finishSession(id, {
        action,
        commitFirst: body.commitFirst === true,
        commitMessage: typeof body.commitMessage === "string" ? body.commitMessage : undefined,
        draft: body.draft === true,
        prTitle: typeof body.prTitle === "string" ? body.prTitle : undefined,
        prBody: typeof body.prBody === "string" ? body.prBody : undefined,
        keep: body.keep === true,
      })
      if (result && typeof result === "object" && "error" in result) return this.json(result, 400)
      return this.json(result)
    }
    // #72: the pull request (GitHub) / merge request (GitLab) of the branch the chat is on, read with the user's own
    // gh / glab sign-in. Cached for a few seconds per checkout, so a pane polling it costs little; ?fresh=1 skips that.
    const prOp = path.match(/^\/(sessions|workspaces)\/([^/]+)\/git\/pr$/)
    if (method === "GET" && prOp) {
      const [, scope, rawId] = prOp
      const id = decodeURIComponent(rawId!)
      const workdir = scope === "sessions" ? this.opts.getSessionWorkdir?.(id) : this.opts.getWorkspaceWorkdir?.(id)
      if (!workdir) return this.json({ error: `${scope === "sessions" ? "session" : "workspace"} not found` }, 404)
      const branch = liveBranch(workdir)
      const key = `${workdir}\0${branch}`
      const hit = this.prCache.get(key)
      if (hit && url.searchParams.get("fresh") !== "1" && Date.now() - hit.at < PR_CACHE_MS) return this.json(hit.r)
      const r: PrRead = branch ? await readPr(workdir, branch) : { status: "unavailable", reason: "no_branch" }
      this.prCache.set(key, { at: Date.now(), r })
      return this.json(r)
    }
    // #72: open a PR/MR from the branch the chat is on (published first when it isn't yet), mark one ready,
    // and read a failing check's log for "Ask the agent to fix".
    const prWrite = path.match(/^\/(sessions|workspaces)\/([^/]+)\/git\/pr(\/ready|\/check-log|\/text|\/base)?$/)
    if (prWrite && (method === "POST" || (method === "GET" && (prWrite[3] === "/check-log" || prWrite[3] === "/base")))) {
      const [, scope, rawId, sub] = prWrite
      const id = decodeURIComponent(rawId!)
      const workdir = scope === "sessions" ? this.opts.getSessionWorkdir?.(id) : this.opts.getWorkspaceWorkdir?.(id)
      // Can a PR/MR into ?target= be opened: is it on origin (else: here, to publish), and is this branch ahead of it?
      if (sub === "/base" && method === "GET") {
        if (!workdir) return this.json({ error: `${scope === "sessions" ? "session" : "workspace"} not found` }, 404)
        // No target: the default one, as the GitHub Pull Requests extension picks it (the branch it was made from,
        // else the remote's default; never the branch itself).
        const branch = liveBranch(workdir) ?? ""
        const asked = (url.searchParams.get("target") ?? "").trim()
        const target = asked || (await prDefaultTarget(workdir, branch, scope === "sessions" ? this.opts.getSessionGitBase?.(id)?.base : undefined)) || ""
        if (!target) return this.json({ error: "no target" }, 409)
        const key = `${workdir}\0base\0${target}\0${branch}`
        const hit = this.prBaseCache.get(key)
        if (hit && url.searchParams.get("fresh") !== "1" && Date.now() - hit.at < PR_CACHE_MS) return this.json(hit.r)
        const r = await prBase(workdir, target)
        if (!r) return this.json({ error: "bad request" }, 400)
        this.prBaseCache.set(key, { at: Date.now(), r })
        return this.json(r)
      }
      if (sub === "/check-log") {
        const checkUrl = url.searchParams.get("url") ?? ""
        if (!/^https?:\/\/\S+$/.test(checkUrl)) return this.json({ error: "bad request" }, 400)
        if (!workdir) return this.json({ error: `${scope === "sessions" ? "session" : "workspace"} not found` }, 404)
        return this.json(await checkLog(workdir, checkUrl))
      }
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      if (sub === "/text") {
        // The Create form's title and description: by the agent from the branch's commits, else the commits' subjects.
        const own = scope === "sessions" ? this.opts.getSessionGitBase?.(id)?.base : undefined
        const target = typeof body.target === "string" && body.target.trim() ? body.target.trim() : own
        if (!target) return this.json({ error: "bad request" }, 400)
        if (!workdir) return this.json({ error: `${scope === "sessions" ? "session" : "workspace"} not found` }, 404)
        const branch = liveBranch(workdir)
        if (!branch) return this.json({ status: "unavailable", reason: "no_branch" }, 409)
        return this.json(await writePrText(await prInput(workdir, target, branch), this.opts.writePrText))
      }
      if (sub === "/ready") {
        if (typeof body.number !== "number" || !Number.isInteger(body.number) || body.number <= 0) return this.json({ error: "bad request" }, 400)
        if (!workdir) return this.json({ error: `${scope === "sessions" ? "session" : "workspace"} not found` }, 404)
        const r = await markReady(workdir, body.number)
        this.prCache.clear()
        return this.json(r, r.ok ? 200 : 409)
      }
      const title = typeof body.title === "string" ? body.title.trim() : ""
      const target = typeof body.target === "string" ? body.target.trim() : ""
      if (!title || !target || (body.body !== undefined && typeof body.body !== "string")) return this.json({ error: "bad request" }, 400)
      if (!workdir) return this.json({ error: `${scope === "sessions" ? "session" : "workspace"} not found` }, 404)
      const branch = liveBranch(workdir)
      if (!branch) return this.json({ status: "unavailable", reason: "no_branch" }, 409)
      const remote = remoteStatus(workdir)
      if (!remote.hasRemote) return this.json({ status: "unavailable", reason: "no_remote" }, 409)
      // The extension's questions first: publish the branch, push its unpushed commits. The app asks (or "Always"),
      // then sends publish / push: true.
      const pre = prPreflight(workdir)
      if (pre.ask === "publish") {
        if (body.publish !== true) return this.json({ status: "ask", ask: "publish" }, 409)
        const pub = publishBranch(workdir)
        if (pub.status !== "pushed" && pub.status !== "up_to_date") return this.json({ status: "publish_failed", publish: pub }, 409)
      } else if (pre.ask === "push") {
        // "Continue Without Pushing" (skipPush): the PR is made from what is on the remote already.
        if (body.push !== true && body.skipPush !== true) return this.json({ status: "ask", ask: "push", count: pre.count }, 409)
        if (body.push === true) {
          const push = pushBranch(workdir)
          if (push.status !== "pushed" && push.status !== "up_to_date") return this.json({ status: "push_failed", publish: push }, 409)
        }
      }
      const r = await createPr(workdir, branch, { title, body: (body.body as string | undefined) ?? "", target, draft: body.draft === true })
      this.prCache.clear()
      return this.json(r, r.status === "opened" || r.status === "exists" ? 200 : 409)
    }
    // #72 G10: a project with no remote yet: add one by URL, or publish to GitHub / GitLab (VS Code's "Publish Branch").
    const remoteOp = path.match(/^\/(sessions|workspaces)\/([^/]+)\/git\/(remote|publish-new)$/)
    if (method === "POST" && remoteOp) {
      const [, scope, rawId, op] = remoteOp
      const id = decodeURIComponent(rawId!)
      const workdir = scope === "sessions" ? this.opts.getSessionWorkdir?.(id) : this.opts.getWorkspaceWorkdir?.(id)
      if (!workdir) return this.json({ error: `${scope === "sessions" ? "session" : "workspace"} not found` }, 404)
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      if (op === "remote") {
        const name = typeof body.name === "string" ? body.name : "origin", url = typeof body.url === "string" ? body.url : ""
        const r = await addRemote(workdir, name, url)
        return this.json(r, r.ok ? 200 : r.reason === "bad" ? 400 : 409)
      }
      const forge = body.forge === "github" || body.forge === "gitlab" ? body.forge : null
      const visibility = body.visibility === "public" ? "public" : body.visibility === "private" ? "private" : null
      // No name: the project's own folder (a chat's copy sits in a uuid folder; its repo's common dir knows the real one).
      const given = typeof body.name === "string" ? body.name.trim() : ""
      const name = given || (await projectFolderName(workdir)).replace(/[^A-Za-z0-9._-]+/g, "-")
      if (!forge || !visibility || !/^[A-Za-z0-9._-]+$/.test(name)) return this.json({ error: "bad request" }, 400)
      const r = await publishNew(workdir, { forge, name, visibility, branch: liveBranch(workdir) ?? undefined })
      this.prBaseCache.clear()
      this.prCache.clear()
      return this.json(r, r.ok ? 200 : 409)
    }
    // A branch's sync with origin, for a chat with its own copy (sessions) and a chat in a folder (workspaces) alike.
    const syncOp = path.match(/^\/(sessions|workspaces)\/([^/]+)\/git\/(status|fetch|publish|push|pull)$/)
    if (syncOp && (method === "GET") === (syncOp[3] === "status")) {
      const [, scope, rawId, op] = syncOp
      const id = decodeURIComponent(rawId!)
      const workdir = scope === "sessions" ? this.opts.getSessionWorkdir?.(id) : this.opts.getWorkspaceWorkdir?.(id)
      if (!workdir) return this.json({ error: `${scope === "sessions" ? "session" : "workspace"} not found` }, 404)
      if (op === "status") {
        // No remote yet: the project's folder name too, the repository name Publish suggests (VS Code's).
        const st = remoteStatus(workdir)
        return this.json(st.hasRemote ? st : { ...st, project: await projectFolderName(workdir) })
      }
      if (op === "fetch") return this.json(fetchRemote(workdir))
      if (op === "publish") {
        // VS Code's Publish Branch: to the remote picked (several remotes), else the default one.
        const body = await req.json().catch(() => ({})) as Record<string, unknown>
        return this.json(publishBranch(workdir, typeof body.remote === "string" && body.remote.trim() ? body.remote.trim() : undefined))
      }
      if (op === "push") return this.json(pushBranch(workdir))
      return this.json(pullBranch(workdir))
    }
    // #72: every chat can switch branch, a chat with its own copy too; the copy follows. Each branch says where it is
    // open (this chat, the main folder, another session, a worktree no session owns): git refuses one checked out twice.
    // The same service (core/git/branches.ts) serves the main folder for #152's launcher.
    if (method === "GET" && path.match(/^\/sessions\/[^/]+\/git\/branches$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const workdir = this.opts.getSessionWorkdir?.(id)
      if (!workdir) return this.json({ error: "session not found" }, 404)
      return this.json(branchList(workdir, this.branchOwners(id)))
    }
    if (method === "POST" && path.match(/^\/sessions\/[^/]+\/git\/switch$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const workdir = this.opts.getSessionWorkdir?.(id)
      if (!workdir) return this.json({ error: "session not found" }, 404)
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      const name = String(body.name ?? "").trim()
      if (!name) return this.json({ error: "name required" }, 400)
      const r = switchBranch(workdir, name, { create: body.create === true, requireClean: body.requireClean === true })
      return this.json(this.withOpenIn(r, this.branchOwners(id)))
    }
    // #163: Settings › Notifications, the person's own (never the device's): every device gets the change at once.
    if (path === "/notifications" && (method === "GET" || method === "PATCH")) {
      const np = this.opts.notificationPrefs
      if (!np) return this.json({ error: "not configured" }, 503)
      if (method === "GET") return this.json(np.get())
      const parsed = parsePatch(await req.json().catch(() => null))
      if (!parsed.ok) return this.json({ error: parsed.error }, 400)
      const auth = this.authenticate(req)
      const by = JSON.stringify(auth.ok ? { kind: "device", name: auth.device.name } : { kind: "supermux" })
      const prefs = np.apply(parsed.patch, by)
      this.broadcastToAll({ type: "notification_prefs", prefs })
      return this.json(prefs)
    }
    // #152: Settings › Worktrees' branch prefix, the user's own (never the device's): null = automatic, "" = none.
    if (path === "/settings/branch-prefix" && (method === "GET" || method === "PUT")) {
      const prefs = this.opts.userPrefs
      if (!prefs) return this.json({ error: "not configured" }, 503)
      if (method === "PUT") {
        const body = await req.json().catch(() => ({})) as Record<string, unknown>
        if (body.branchPrefix !== null && typeof body.branchPrefix !== "string") return this.json({ error: "branchPrefix must be a string or null" }, 400)
        try { await setBranchPrefixSetting(prefs, OWNER, home(), body.branchPrefix as string | null) } catch (err: any) { return this.json({ error: err?.message ?? String(err) }, 400) }
      }
      return this.json(await branchPrefixSetting(prefs, OWNER, home()))
    }
    // #196: the Browser address bar's search engine, the user's own (every device searches the same way).
    if (path === "/settings/search-engine" && (method === "GET" || method === "PUT")) {
      const prefs = this.opts.userPrefs
      if (!prefs) return this.json({ error: "not configured" }, 503)
      if (method === "PUT") {
        const body = await req.json().catch(() => ({})) as Record<string, unknown>
        if (body.engine !== null && typeof body.engine !== "string") return this.json({ error: "engine must be a string or null" }, 400)
        try { setSearchEngineSetting(prefs, OWNER, body.engine as string | null) } catch (err: any) { return this.json({ error: err?.message ?? String(err) }, 400) }
      }
      return this.json(searchEngineSetting(prefs, OWNER))
    }
    // #152: the launcher reads and switches the project folder itself, every session an owner. Local mode switches
    // a folder only when it is clean (VS Code's rule): changes git could carry over are refused too. prefs: the
    // user's Local / Worktree pick for the folder and their branch prefix (B4). prs / pr: the Pull request tab, origin's
    // open PRs/MRs (searched with ?q=) or one by ?ref= (#N, !N, N or its URL), read with the user's own gh / glab (B2).
    const projectGit = path.match(/^\/projects\/(branches|folder-state|switch|prefs|prs|pr)$/)
    const projectMethods = projectGit?.[1] === "switch" ? ["POST"] : projectGit?.[1] === "prefs" ? ["GET", "PUT"] : ["GET"]
    if (projectGit && projectMethods.includes(method)) {
      const op = projectGit[1]
      const body = method === "GET" ? {} : await req.json().catch(() => ({})) as Record<string, unknown>
      const raw = method === "GET" ? url.searchParams.get("dir") : body.dir
      if (typeof raw !== "string" || !raw.trim()) return this.json({ error: "dir required" }, 400)
      let dir: string
      try { dir = normalizeExistingWorkdir(raw, home()) } catch (err: any) { return this.json({ error: err?.message ?? String(err) }, 400) }
      if (op === "prefs") {
        const prefs = this.opts.userPrefs
        if (!prefs) return this.json({ error: "not configured" }, 503)
        // The user's own, never the device's (the team rule); the owner's until users exist.
        if (method === "PUT") {
          if (body.branchPrefix !== undefined && typeof body.branchPrefix !== "string") return this.json({ error: "branchPrefix must be a string" }, 400)
          const patch = { ...(body.workIn !== undefined ? { workIn: body.workIn as WorkIn } : {}), ...(typeof body.branchPrefix === "string" ? { branchPrefix: body.branchPrefix } : {}) }
          try { await setLauncherPrefs(prefs, OWNER, dir, patch) } catch (err: any) { return this.json({ error: err?.message ?? String(err) }, 400) }
        }
        const logins = (host: string) => (this.opts.getForgeConnections?.() ?? []).filter((c) => c.host.toLowerCase() === host.toLowerCase()).map((c) => c.account.login)
        return this.json(await launcherPrefs(prefs, OWNER, dir, logins))
      }
      if (!repoToplevel(dir)) return this.json({ error: "not a git repository" }, 409)
      if (op === "branches") return this.json(branchList(dir, this.branchOwners()))
      if (op === "folder-state") return this.json(folderState(dir))
      if (op === "prs") return this.json(await listOpenPrs(dir, url.searchParams.get("q") ?? ""))
      if (op === "pr") return this.json(await readPrByNumber(dir, url.searchParams.get("ref") ?? ""))
      const name = String(body.name ?? "").trim()
      if (!name) return this.json({ error: "name required" }, 400)
      return this.json(this.withOpenIn(switchBranch(dir, name, { requireClean: true }), this.branchOwners()))
    }
    // #167: a share from another app (the phone's share sheet): text and/or the device's own uploads, as a
    // normal user message. client_message_id is required and idempotent: a queued share retried after a lost
    // answer is accepted once.
    if (method === "POST" && path.match(/^\/sessions\/[^/]+\/send$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const auth = this.authenticate(req)
      if (!auth.ok) return this.json({ error: "unauthorized" }, 401)
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      const clientMessageId = clientMessageIdOf(body.client_message_id)
      if (!clientMessageId) return this.json({ error: "client_message_id required (web-…)" }, 400)
      const text = typeof body.text === "string" ? body.text.trim() : ""
      if (text.length > 100_000) return this.json({ error: "text too long" }, 400)
      const ids = Array.isArray(body.attachments) ? body.attachments : []
      if (ids.length > 50 || ids.some((x) => typeof x !== "string")) return this.json({ error: "attachments is up to 50 upload ids" }, 400)
      if (!this.opts.getSessionAgent?.(id)) return this.json({ error: "session not found" }, 404)
      const key = `${id}\u0000${clientMessageId}`
      if (this.recentSendIds.has(key) || this.opts.hasInboundMessage?.(id, "web", clientMessageId)) return this.json({ ok: true, duplicate: true })
      this.recentSendIds.add(key)
      if (this.recentSendIds.size > 2000) this.recentSendIds.delete(this.recentSendIds.values().next().value!)
      const sent = await this.acceptSend(auth.device.name, id, { text: text || undefined, attachmentIds: ids as string[], clientMessageId })
      if (!sent.ok) {
        this.recentSendIds.delete(key)
        return this.json({ error: sent.reason }, sent.status)
      }
      return this.json({ ok: true })
    }
    if (method === "POST" && path.match(/^\/sessions\/[^/]+\/message$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      if (!this.opts.sendUserMessage) return this.json({ error: "not configured" }, 503)
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      const text = String(body.text ?? "").trim()
      if (!text) return this.json({ error: "text required" }, 400)
      return this.json(await this.opts.sendUserMessage(id, text))
    }
    // #122 phase 4: whose dev server a port's preview is, so its comments go to that session by default.
    if (method === "GET" && path.match(/^\/ports\/\d+\/owner$/)) {
      const port = Number(path.split("/")[2])
      if (!Number.isInteger(port) || port < 1 || port > 65535) return this.json({ error: "not a port" }, 400)
      if (!this.opts.portOwner) return this.json({ error: "not configured" }, 503)
      const owner = this.opts.portOwner(port)
      return owner ? this.json(owner) : this.json({ error: "no session listens on that port" }, 404)
    }
    // #122 phase 4: a Browser tab's comments, sent to a session; its agent answers each through its mux tools.
    if (method === "GET" && path.match(/^\/sessions\/[^/]+\/browser\/comments$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      if (!this.opts.browserCommentsList) return this.json({ error: "not configured" }, 503)
      return this.json({ comments: this.opts.browserCommentsList(id) })
    }
    if (method === "POST" && path.match(/^\/sessions\/[^/]+\/browser\/comments$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      if (!this.opts.browserCommentsAdd) return this.json({ error: "not configured" }, 503)
      const b = await req.json().catch(() => ({})) as Record<string, unknown>
      const str = (v: unknown) => (typeof v === "string" ? v : null)
      const raw = Array.isArray(b.comments) ? b.comments as Record<string, unknown>[] : []
      const comments = raw.map((c, i) => ({
        number: typeof c.number === "number" && Number.isInteger(c.number) && c.number > 0 ? c.number : i + 1,
        comment: str(c.comment)?.trim() ?? "",
        selector: str(c.selector)?.trim() ?? "",
        text: str(c.text) ?? "",
        picture: str(c.picture),
      }))
      if (!comments.length || comments.length > 50) return this.json({ error: "a batch is 1 to 50 comments" }, 400)
      if (comments.some((c) => !c.comment || !c.selector || c.comment.length > 4000 || c.selector.length > 2000)) {
        return this.json({ error: "each comment needs its words and its element's selector" }, 400)
      }
      // A picture is its attachment's file name (the picture itself goes to the chat as an attachment): short, a name.
      if (comments.some((c) => c.picture !== null && (c.picture.length > 200 || !/^[\w.-]+$/.test(c.picture) || c.picture.startsWith(".")))) {
        return this.json({ error: "a comment's picture is its file's name, such as comment-1.png" }, 400)
      }
      const url = str(b.url), viewedAs = str(b.viewedAs)
      if ((url?.length ?? 0) > 4000 || (viewedAs?.length ?? 0) > 200) return this.json({ error: "url or viewedAs too long" }, 400)
      const added = this.opts.browserCommentsAdd(id, { url, viewedAs, comments })
      if (!added) return this.json({ error: "session not found" }, 404)
      return this.json({ comments: added })
    }
    if (method === "GET" && path.match(/^\/sessions\/[^/]+\/review\/comments$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      return this.json({ comments: this.opts.reviewList?.(id) ?? [] })
    }
    if (method === "POST" && path.match(/^\/sessions\/[^/]+\/review\/comments$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      if (!this.opts.reviewAdd) return this.json({ error: "not configured" }, 503)
      const b = await req.json().catch(() => ({})) as Record<string, unknown>
      const commentPath = String(b.path ?? "").trim()
      const anchorLine = Number(b.anchorLine)
      if (!commentPath || !Number.isFinite(anchorLine)) return this.json({ error: "path and numeric anchorLine required" }, 400)
      const sess = this.opts.reviewSession?.(id)
      // capture the blob sha for the file at comment time (best-effort)
      // use the same tree the re-anchor uses: workdir-relative sub-repo if b.repo is set
      let headBlobSha: string | undefined
      try {
        const repoAbs = b.repo ? join(String(sess?.workdir), String(b.repo)) : sess?.workdir
        if (repoAbs) headBlobSha = (await import("child_process")).execFileSync("git", ["-C", repoAbs, "hash-object", "--", commentPath], { encoding: "utf-8" }).trim()
      } catch { /* untracked/new file → no blob */ }
      const c = this.opts.reviewAdd(id, {
        repo: String(b.repo ?? ""), path: commentPath, side: (b.side === "LEFT" ? "LEFT" : "RIGHT"),
        anchorLine, anchorContext: String(b.anchorContext ?? ""),
        rangeStart: b.rangeStart != null ? Number(b.rangeStart) : undefined,
        rangeEnd: b.rangeEnd != null ? Number(b.rangeEnd) : undefined,
        diffHunkHeader: b.diffHunkHeader != null ? String(b.diffHunkHeader) : undefined,
        parentId: b.parentId != null ? String(b.parentId) : undefined,
        body: String(b.body ?? ""), author: "user", createdAt: new Date().toISOString(), headBlobSha,
      })
      if (b.deliver === "instant" && this.opts.sendUserMessage) {
        const wt = this.opts.getWalkthrough?.(id)
        const step = wt ? matchingStep(wt.steps, commentPath, anchorLine, String(b.repo ?? "") || undefined) : undefined
        const text = formatInstantComment({
          id: c.id,
          repo: c.repo || undefined,
          path: c.path,
          line: c.anchorLine,
          body: c.body,
          stepN: step?.n,
          stepTitle: step?.title,
        })
        await this.opts.sendUserMessage(id, text)
      }
      return this.json(c)
    }
    if (method === "GET" && path.match(/^\/sessions\/[^/]+\/walkthrough$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const wt = this.opts.getWalkthrough?.(id)
      if (!wt) return this.json({ walkthrough: null })
      const sess = this.opts.reviewSession?.(id)
      const workdir = sess?.workdir
      const steps = await Promise.all(wt.steps.map(async (s) => {
        if (!s.path || !workdir || s.anchorLine == null) {
          return { ...s, currentLine: null as number | null, outdated: false }
        }
        const repoAbs = s.repo ? join(workdir, s.repo) : workdir
        const { currentLine, outdated } = await reanchor(repoAbs, {
          path: s.path,
          anchorLine: s.anchorLine,
          anchorContext: s.anchorContext ?? "",
        })
        return {
          ...s,
          currentLine,
          outdated,
          anchorStatus: outdated ? "outdated" : s.anchorStatus,
        }
      }))
      return this.json({ walkthrough: toWalkthroughDto({ ...wt, steps }) })
    }
    if (method === "PATCH" && path.match(/^\/sessions\/[^/]+\/review\/comments\/[^/]+$/)) {
      const commentId = decodeURIComponent(path.split("/")[5]!)
      const b = await req.json().catch(() => ({})) as Record<string, unknown>
      this.opts.reviewUpdate?.(commentId, { status: b.status as never, body: b.body as never, resolvedBy: b.resolvedBy as never })
      return this.json({ ok: true })
    }
    if (method === "DELETE" && path.match(/^\/sessions\/[^/]+\/review\/comments\/[^/]+$/)) {
      const commentId = decodeURIComponent(path.split("/")[5]!)
      this.opts.reviewDelete?.(commentId)
      return this.json({ ok: true })
    }
    if (method === "POST" && path.match(/^\/sessions\/[^/]+\/review\/submit$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      if (!this.opts.reviewSubmit) return this.json({ error: "not configured" }, 503)
      return this.json(await this.opts.reviewSubmit(id))
    }
    if (method === "GET" && path.match(/^\/sessions\/[^/]+\/models$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const info = this.opts.getSessionAgent?.(id)
      if (!info) return this.json({ error: "session not found" }, 404)
      let models = this.opts.getModels?.(info.agent) ?? []
      if (models.length === 0 && this.opts.refreshModels) {
        await this.opts.refreshModels(info.agent)
        models = this.opts.getModels?.(info.agent) ?? []
      }
      return this.json({ agent: info.agent, current: info.model, models })
    }
    if (method === "POST" && path.match(/^\/sessions\/[^/]+\/model$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      const model = body.model as string | undefined
      const applyNow = body.applyNow === true
      if (!model) return this.json({ error: "model required" }, 400)
      if (!this.opts.switchModel) return this.json({ error: "not configured" }, 503)
      const result = await this.opts.switchModel(id, model, applyNow)
      if (!result.ok) return this.json({ error: result.error }, 400)
      return this.json({ ok: true, status: result.status }, result.status === "queued" ? 202 : 200)
    }
    if (method === "GET" && path.match(/^\/sessions\/[^/]+\/reasoning-levels$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const info = this.opts.getSessionReasoningLevels?.(id)
      if (!info) return this.json({ error: "session not found" }, 404)
      return this.json(info)
    }
    if (method === "GET" && path === "/reasoning-levels") {
      const url = new URL(req.url)
      const agent = url.searchParams.get("agent")
      const model = url.searchParams.get("model") || undefined
      if (!isAgentKind(agent)) {
        return this.json({ error: `agent required (${AGENT_KINDS.join("|")})` }, 400)
      }
      const info = this.opts.getReasoningLevels?.(agent, model)
      return this.json(info ?? { agent, levels: [], visible: false })
    }
    if (method === "POST" && path.match(/^\/sessions\/[^/]+\/reasoning-level$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      const reasoningLevel = body.reasoningLevel as string | undefined
      const applyNow = body.applyNow === true
      if (!reasoningLevel) return this.json({ error: "reasoningLevel required" }, 400)
      if (!this.opts.switchReasoningLevel) return this.json({ error: "not configured" }, 503)
      const result = await this.opts.switchReasoningLevel(id, reasoningLevel, applyNow)
      if (!result.ok) return this.json({ error: result.error }, 400)
      const picked = this.opts.getSessionAgent?.(id)
      if (picked) this.opts.effortPicked?.(picked.agent, reasoningLevel)
      return this.json({ ok: true, status: result.status }, result.status === "queued" ? 202 : 200)
    }
    if (method === "POST" && path.match(/^\/sessions\/[^/]+\/compact$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      if (body.note !== undefined && typeof body.note !== "string") return this.json({ error: "note must be a string" }, 400)
      if (!this.opts.compactSession) return this.json({ error: "not configured" }, 503)
      // Who asked: the paired device (the team rule: the actor goes with what it changed).
      const auth = this.authenticate(req)
      const actor = auth.ok ? { kind: "device" as const, name: auth.device.name } : { kind: "supermux" as const }
      const result = await this.opts.compactSession(id, body.note as string | undefined, actor)
      return result.ok ? this.json({ ok: true }, 202) : this.json({ error: result.error }, result.status)
    }
    if (method === "GET" && path.match(/^\/sessions\/[^/]+\/context$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      if (!this.opts.getSessionContext) return this.json({ error: "not configured" }, 503)
      const report = await this.opts.getSessionContext(id)
      return report ? this.json(report) : this.json({ error: "unknown session" }, 404)
    }
    if (method === "POST" && path.match(/^\/sessions\/[^/]+\/fast-mode$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      if (typeof body.fastMode !== "boolean") return this.json({ error: "fastMode (boolean) required" }, 400)
      if (!this.opts.switchFastMode) return this.json({ error: "not configured" }, 503)
      const result = await this.opts.switchFastMode(id, body.fastMode)
      if (!result.ok) return this.json({ error: result.error }, 400)
      return this.json({ ok: true, status: result.status }, result.status === "queued" ? 202 : 200)
    }
    if (method === "GET" && path === "/projects") {
      // A worktree-backed session lives under ~/.mux/worktrees; surface its real
      // checkout (repo_root) instead, and drop any leftover worktree paths so the
      // project picker only ever shows real repos.
      const wtRoot = worktreesRoot()
      const active = this.opts.getSessionsSnapshot().map((s) => s.repo_root ?? s.workdir)
      const archived = this.opts.listArchivedSessions?.().map((s) => s.workdir) ?? []
      const projects = uniqueKnownWorkdirs([...active, ...archived], home())
        .filter((p) => !paths.isInside(p, wtRoot))
        // The mux home and agent folders are supermux's own, not projects to pick.
        .filter((p) => !isMuxInternalPath(p))
        .map((p) => ({ path: p }))
      return this.json({ projects })
    }
    if (path === "/project-catalog" || path.startsWith("/project-catalog/")) {
      const res = await this.handleProjectCatalog(req, method, path)
      if (res) return res
    }
    if (method === "POST" && path === "/paths/validate") {
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      const input = body.path as string | undefined
      if (!input?.trim()) return this.json({ ok: false, error: "path required" })
      try {
        return this.json({ ok: true, path: normalizeExistingWorkdir(input, home()) })
      } catch (err: any) {
        return this.json({ ok: false, error: err?.message ?? String(err) })
      }
    }
    if (method === "GET" && path === "/repos/info") {
      const url = new URL(req.url)
      const p = url.searchParams.get("path")
      if (!p?.trim()) return this.json({ error: "path required" }, 400)
      const doFetch = url.searchParams.get("fetch") === "1"
      try {
        return this.json(await getRepoInfo(normalizeExistingWorkdir(p, home()), { fetch: doFetch }))
      } catch (err: any) {
        return this.json({ isGitRepo: false, eligible: false, error: err?.message ?? String(err) })
      }
    }
    if (method === "GET" && path === "/commands/preview") {
      if (!this.opts.previewAgentCommands) return this.json({ error: "not configured" }, 503)
      const url = new URL(req.url)
      const agent = url.searchParams.get("agent")
      const workdirInput = url.searchParams.get("workdir")
      if (!isAgentKind(agent)) {
        return this.json({ error: `agent required (${AGENT_KINDS.join("|")})` }, 400)
      }
      if (!workdirInput?.trim()) return this.json({ error: "workdir required" }, 400)
      let workdir: string
      try {
        workdir = normalizeExistingWorkdir(workdirInput, home())
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, 400)
      }
      try {
        return this.json(await this.opts.previewAgentCommands({ agent, workdir }))
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, 500)
      }
    }
    if (method === "POST" && path === "/sessions") {
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      const workdir = body.workdir as string | undefined
      if (!workdir) return this.json({ error: "workdir required" }, 400)
      if (!this.opts.spawnSession) return this.json({ error: "not configured" }, 503)
      let normalizedWorkdir: string
      try {
        normalizedWorkdir = normalizeExistingWorkdir(workdir, home())
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, 400)
      }
      try {
        const requestedAgent = body.agent
        if (requestedAgent != null && !isAgentKind(requestedAgent)) {
          return this.json({ error: `unknown agent: ${String(requestedAgent)}` }, 400)
        }
        const agent = requestedAgent == null ? undefined : requestedAgent
        const parsedSource = parseSessionSource(body.source)
        if ("error" in parsedSource) return this.json({ error: parsedSource.error }, 400)
        if (typeof body.reasoningLevel === "string" && body.reasoningLevel) this.opts.effortPicked?.(agent ?? ("claude" as AgentKind), body.reasoningLevel)
        const userStatus = body.userStatus as string | undefined
        if (userStatus === "draft") {
          if (!this.opts.createDraft) return this.json({ error: "not configured" }, 503)
          const draft = await this.opts.createDraft({
            name: body.name as string | undefined,
            workdir: normalizedWorkdir,
            agent,
            model: body.model as string | undefined,
            reasoningLevel: body.reasoningLevel as string | undefined,
            draftPayload: body.draftPayload as { text?: string; attachments?: unknown[] } | undefined,
          })
          return this.json(draft)
        }
        const inheritFrom = typeof body.inheritFrom === "string" && body.inheritFrom.trim()
          ? body.inheritFrom.trim()
          : undefined
        const workspaceId = typeof body.workspaceId === "string" && body.workspaceId.trim()
          ? body.workspaceId.trim()
          : undefined
        // The pending "+ → Chat" tab this spawn fills (only meaningful with workspaceId).
        const viewId = typeof body.viewId === "string" && body.viewId.trim()
          ? body.viewId.trim()
          : undefined
        const firstMessage = typeof body.firstMessage === "string" && body.firstMessage.trim()
          ? body.firstMessage
          : undefined
        const permissionModeRaw = typeof body.permissionMode === "string" ? body.permissionMode.trim() : ""
        let permissionMode: string | undefined
        if (permissionModeRaw) {
          const kind = agent ?? "claude"
          if (!isPermissionMode(kind, permissionModeRaw)) {
            return this.json({ error: "unknown permission mode" }, 400)
          }
          permissionMode = permissionModeRaw
        }
        // The launcher uploads its staged files BEFORE the spawn and names them here, so
        // the broker owns the whole first turn (text + files). Same ownership rule as a
        // WS `send`: only this device's own web uploads.
        const requestedAttachments: unknown[] = Array.isArray(body.firstAttachments) ? body.firstAttachments : []
        let firstAttachments: InboundAttachment[] | undefined
        if (requestedAttachments.length > 0) {
          if (!this.fileStore) return this.json({ error: "file store not mounted" }, 500)
          firstAttachments = []
          for (const id of requestedAttachments) {
            const meta = typeof id === "string" ? await this.fileStore.resolveOwnedWebUpload(id, auth.device.name) : null
            if (!meta) return this.json({ error: "invalid attachment reference" }, 400)
            firstAttachments.push({ kind: meta.kind, file_id: meta.file_id, mime: meta.mime, size: meta.size, name: meta.name })
          }
        }
        const result = await this.opts.spawnSession({
          name: body.name as string | undefined,
          workdir: normalizedWorkdir,
          agent,
          model: body.model as string | undefined,
          reasoningLevel: body.reasoningLevel as string | undefined,
          permissionMode,
          account: typeof body.account === "string" && body.account.trim() ? body.account.trim() : undefined,
          worktree: body.worktree as boolean | undefined,
          baseBranch: body.baseBranch as string | undefined,
          inheritFrom,
          workspaceId,
          viewId,
          firstMessage,
          firstAttachments,
          firstMessageId: clientMessageIdOf(body.client_message_id),
          device: auth.device.name,
          perfTrace: (req.headers.get("x-mux-trace") ?? "").split("/")[0] || undefined,
          source: parsedSource.source,
          // Who asked: the paired device (the team rule: the actor goes with what it made).
          createdBy: JSON.stringify({ kind: "device", name: auth.device.name }),
        })
        return this.json(result)
      } catch (err: any) {
        log.warn("session_create_failed", {
          workdir: normalizedWorkdir,
          agent: body.agent as string | undefined,
          model: body.model as string | undefined,
          err: err?.message ?? String(err),
        })
        // A rejected account (unknown, another agent's, unsupported) is the caller's error; so is a refused
        // source (#152), with what the launcher needs to offer a way out (who holds the branch, …).
        const status = typeof err?.status === "number" ? err.status : 500
        return this.json({ ...(err?.code ? { code: err.code } : {}), ...(err?.agent ? { agent: err.agent } : {}), error: err?.message ?? String(err), ...(err instanceof SourceRefused ? err.details : {}) }, status)
      }
    }
    if (method === "DELETE" && path.match(/^\/sessions\/[^/]+$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      if (!this.opts.killSession) return this.json({ error: "not configured" }, 503)
      const worktreeIds = url.searchParams.getAll("deleteWorktree")
      try {
        await this.opts.killSession(id)
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, 500)
      }
      if (!url.searchParams.has("deleteWorktree")) return new Response(null, { status: 204 })
      return this.json({ worktree: await this.deleteConfirmedWorktrees(worktreeIds) })
    }
    if (method === "PATCH" && path === "/sessions/reorder") {
      const body = await req.json().catch(() => ({})) as { orderedIds?: unknown }
      const ids = Array.isArray(body.orderedIds) ? body.orderedIds.filter((x): x is string => typeof x === "string") : []
      if (!this.opts.reorderSessions) return this.json({ error: "not configured" }, 503)
      this.opts.reorderSessions(ids)
      return this.json({ ok: true })
    }
    // ── Worktrees ───────────────────────────────────────────────────────────
    // Spec: docs/superpowers/specs/2026-09-22-explicit-worktree-cleanup-design.md §3.3
    // Deletion is explicit only. No route here runs on a timer.
    if (method === "GET" && path === "/worktrees") {
      if (!this.opts.worktrees) return this.json({ error: "not configured" }, 503)
      const listing = await this.opts.worktrees.list({ refresh: url.searchParams.get("refresh") === "1" })
      return this.jsonGzip(req, { root: this.opts.worktrees.root(), ...listing })
    }
    if (method === "GET" && path === "/worktrees/orphans") {
      if (!this.opts.worktrees) return this.json({ error: "not configured" }, 503)
      const offset = Math.max(0, Number(url.searchParams.get("offset")) || 0)
      const limit = Math.min(500, Math.max(1, Number(url.searchParams.get("limit")) || 200))
      return this.jsonGzip(req, await this.opts.worktrees.orphans(offset, limit))
    }
    if (method === "GET" && path === "/worktrees/by-workdir") {
      if (!this.opts.worktrees) return this.json({ error: "not configured" }, 503)
      const found = await this.opts.worktrees.forWorkdir(url.searchParams.get("path") ?? "")
      return found ? this.json(found) : this.json({ error: "not a worktree" }, 404)
    }
    {
      const m = method === "GET" ? /^\/worktrees\/([^/]+)\/size$/.exec(path) : null
      if (m) {
        if (!this.opts.worktrees) return this.json({ error: "not configured" }, 503)
        const bytes = await this.opts.worktrees.size(decodeURIComponent(m[1]!))
        return bytes === undefined ? this.json({ error: "not found" }, 404) : this.json({ bytes })
      }
    }
    {
      const m = method === "GET" ? /^\/worktrees\/([^/]+)\/changes$/.exec(path) : null
      if (m) {
        if (!this.opts.worktrees) return this.json({ error: "not configured" }, 503)
        try {
          return this.json(await this.opts.worktrees.changes(decodeURIComponent(m[1]!)))
        } catch (err: any) {
          return this.json({ error: err?.message ?? String(err) }, 404)
        }
      }
    }
    if (method === "DELETE" && path === "/worktrees") {
      if (!this.opts.worktrees) return this.json({ error: "not configured" }, 503)
      const body = await req.json().catch(() => ({})) as { ids?: unknown }
      const ids = Array.isArray(body.ids) ? body.ids.filter((x): x is string => typeof x === "string") : []
      try {
        return this.json({ results: await this.opts.worktrees.remove(ids) })
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, 500)
      }
    }
    // ── Workspaces ──────────────────────────────────────────────────────────
    // Spec: docs/superpowers/specs/2026-08-06-workspaces-and-views-design.md §7
    //
    // Every mutation below broadcasts. A route that only writes SQLite leaves
    // every other device stale until reconnect — that was the sessions_reordered
    // defect, and it is the single easiest bug to reintroduce here.
    if (method === "GET" && path === "/workspaces") {
      return this.json({ workspaces: this.opts.listWorkspaces?.() ?? [] })
    }
    if (method === "GET" && path === "/archived-workspaces") {
      const slim = url.searchParams.get("slim") === "1"
      return this.json({ workspaces: this.opts.listArchivedWorkspaces?.(slim ? { slim: true } : undefined) ?? [] })
    }
    if (method === "POST" && path === "/workspaces") {
      if (!this.opts.createWorkspace) return this.json({ error: "not configured" }, 503)
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      const workdir = body.workdir as string | undefined
      if (!workdir) return this.json({ error: "workdir required" }, 400)
      try {
        const ws = await this.opts.createWorkspace({
          name: body.name as string | undefined,
          workdir,
          worktree: body.worktree as boolean | undefined,
          baseBranch: body.baseBranch as string | undefined,
        })
        this.broadcastToAll({ type: "workspace_added", workspace: ws })
        return this.json(ws)
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, 400)
      }
    }
    if (method === "PATCH" && path === "/workspaces/reorder") {
      if (!this.opts.reorderWorkspaces) return this.json({ error: "not configured" }, 503)
      const body = await req.json().catch(() => ({})) as { orderedIds?: unknown }
      const ids = Array.isArray(body.orderedIds) ? body.orderedIds.filter((x): x is string => typeof x === "string") : []
      this.opts.reorderWorkspaces(ids)
      this.broadcastToAll({ type: "workspaces_reordered", orderedIds: ids })
      return this.json({ ok: true })
    }
    if (method === "PATCH" && path.match(/^\/workspaces\/[^/]+$/)) {
      if (!this.opts.patchWorkspace) return this.json({ error: "not configured" }, 503)
      const id = decodeURIComponent(path.split("/")[2]!)
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      try {
        const ws = this.opts.patchWorkspace(id, {
          name: body.name as string | undefined,
          layout: body.layout,
          activeViewId: body.activeViewId as string | undefined,
        })
        this.broadcastToAll({ type: "workspace_changed", workspace: ws })
        return this.json(ws)
      } catch (err: any) {
        // An invalid layout tree is the client's fault, not the server's.
        return this.json({ error: err?.message ?? String(err) }, 400)
      }
    }
    if (method === "DELETE" && path.match(/^\/workspaces\/[^/]+$/)) {
      if (!this.opts.archiveWorkspace) return this.json({ error: "not configured" }, 503)
      const id = decodeURIComponent(path.split("/")[2]!)
      const worktreeIds = url.searchParams.getAll("deleteWorktree")
      try {
        await this.opts.archiveWorkspace(id)
        this.broadcastToAll({ type: "workspace_removed", id })
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, 500)
      }
      if (!url.searchParams.has("deleteWorktree")) return new Response(null, { status: 204 })
      return this.json({ worktree: await this.deleteConfirmedWorktrees(worktreeIds) })
    }
    if (method === "POST" && path.match(/^\/workspaces\/[^/]+\/restore$/)) {
      if (!this.opts.restoreWorkspace) return this.json({ error: "not configured" }, 503)
      const id = decodeURIComponent(path.split("/")[2]!)
      try {
        const ws = await this.opts.restoreWorkspace(id)
        this.broadcastToAll({ type: "workspace_added", workspace: ws })
        return this.json(ws)
      } catch (err: any) {
        const msg = err?.message ?? String(err)
        const code = msg.includes("not found") ? 404 : 500
        return this.json({ error: msg }, code)
      }
    }
    if (method === "POST" && path.match(/^\/workspaces\/[^/]+\/views$/)) {
      if (!this.opts.addWorkspaceView) return this.json({ error: "not configured" }, 503)
      const workspaceId = decodeURIComponent(path.split("/")[2]!)
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      const kind = body.kind as string | undefined
      if (!kind || !["chat", "terminal", "editor", "display", "browser", "new"].includes(kind)) {
        return this.json({ error: `unknown view kind: ${String(kind)}` }, 400)
      }
      if (body.state == null) return this.json({ error: "state required" }, 400)
      const browserError = kind === "browser" ? browserStateError(body.state) : undefined
      if (browserError) return this.json({ error: browserError }, 400)
      // A New tab holds nothing: a pick replaces it with a real view.
      if (kind === "new" && !isEmptyObject(body.state)) return this.json({ error: "a new tab's state is {}" }, 400)
      const rawId = body.id
      if (rawId !== undefined && typeof rawId !== "string") {
        return this.json({ error: "id must be a string" }, 400)
      }
      const id = rawId as string | undefined
      if (id !== undefined && !UUID_RE.test(id)) {
        return this.json({ error: `id must be a UUID: ${id}` }, 400)
      }
      if (id !== undefined && this.opts.getWorkspaceView?.(id)) {
        return this.json({ error: `view already exists: ${id}` }, 409)
      }
      try {
        const view = this.opts.addWorkspaceView(workspaceId, {
          id, kind, state: body.state,
          title: body.title as string | undefined,
          groupId: body.groupId as string | undefined,
        })
        this.broadcastToAll({ type: "view_added", workspaceId, view })
        // The layout and the active view moved too, so the workspace frame follows.
        const ws = this.opts.getWorkspace?.(workspaceId)
        if (ws) this.broadcastToAll({ type: "workspace_changed", workspace: ws })
        return this.json(view)
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, 400)
      }
    }
    if (method === "GET" && path.match(/^\/workspaces\/[^/]+\/closed-sessions$/)) {
      if (!this.opts.getClosedSessions) return this.json({ error: "not configured" }, 503)
      const workspaceId = decodeURIComponent(path.split("/")[2]!)
      return this.json({ sessions: this.opts.getClosedSessions(workspaceId) })
    }
    if (method === "POST" && path.match(/^\/workspaces\/[^/]+\/closed-sessions\/[^/]+\/reopen$/)) {
      if (!this.opts.reopenClosedSession) return this.json({ error: "not configured" }, 503)
      const parts = path.split("/")
      const workspaceId = decodeURIComponent(parts[2]!)
      const sessionId = decodeURIComponent(parts[4]!)
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      const groupId = typeof body.groupId === "string" ? body.groupId : undefined
      try {
        const view = await this.opts.reopenClosedSession(workspaceId, sessionId, groupId)
        this.broadcastToAll({ type: "view_added", workspaceId, view })
        const ws = this.opts.getWorkspace?.(workspaceId)
        if (ws) this.broadcastToAll({ type: "workspace_changed", workspace: ws })
        return this.json(view)
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, 400)
      }
    }
    if (method === "PATCH" && path.match(/^\/workspaces\/[^/]+\/views\/[^/]+$/)) {
      if (!this.opts.patchWorkspaceView) return this.json({ error: "not configured" }, 503)
      const parts = path.split("/")
      const workspaceId = decodeURIComponent(parts[2]!)
      const viewId = decodeURIComponent(parts[4]!)
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      if (body.state !== undefined && this.opts.getWorkspaceView?.(viewId)?.kind === "browser") {
        const browserError = browserStateError(body.state)
        if (browserError) return this.json({ error: browserError }, 400)
      }
      try {
        const view = this.opts.patchWorkspaceView(viewId, {
          title: body.title as string | undefined,
          state: body.state,
        })
        this.broadcastToAll({ type: "view_changed", workspaceId, view })
        return this.json(view)
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, 400)
      }
    }
    if (method === "DELETE" && path.match(/^\/workspaces\/[^/]+\/views\/[^/]+$/)) {
      if (!this.opts.closeWorkspaceView) return this.json({ error: "not configured" }, 503)
      const parts = path.split("/")
      const workspaceId = decodeURIComponent(parts[2]!)
      const viewId = decodeURIComponent(parts[4]!)
      const worktreeIds = url.searchParams.getAll("deleteWorktree")
      try {
        await this.opts.closeWorkspaceView(viewId)
        this.broadcastToAll({ type: "view_removed", workspaceId, viewId })
        const ws = this.opts.getWorkspace?.(workspaceId)
        if (ws) this.broadcastToAll({ type: "workspace_changed", workspace: ws })
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, 500)
      }
      if (!url.searchParams.has("deleteWorktree")) return new Response(null, { status: 204 })
      return this.json({ worktree: await this.deleteConfirmedWorktrees(worktreeIds) })
    }
    if (method === "POST" && path.match(/^\/views\/[^/]+\/move$/)) {
      if (!this.opts.moveWorkspaceView) return this.json({ error: "not configured" }, 503)
      const viewId = decodeURIComponent(path.split("/")[2]!)
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      const to = body.toWorkspaceId as string | undefined
      if (!to) return this.json({ error: "toWorkspaceId required" }, 400)
      try {
        const from = this.opts.listWorkspaces?.().find((w) => w.views.some((v) => v.id === viewId))?.id
        this.opts.moveWorkspaceView(viewId, to, body.toGroupId as string | undefined)
        this.broadcastToAll({ type: "view_moved", viewId, fromWorkspaceId: from ?? "", toWorkspaceId: to })
        for (const id of [from, to]) {
          const ws = id ? this.opts.getWorkspace?.(id) : undefined
          if (ws) this.broadcastToAll({ type: "workspace_changed", workspace: ws })
        }
        return this.json({ ok: true })
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, 400)
      }
    }
    if (method === "POST" && path.match(/^\/sessions\/[^/]+\/rename$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      const newName = body.name as string | undefined
      if (!newName) return this.json({ error: "name required" }, 400)
      if (!this.opts.renameSession) return this.json({ error: "not configured" }, 503)
      try {
        await this.opts.renameSession(id, newName)
        return this.json({ ok: true })
      } catch (err: any) {
        // An Agent name refusal (CreateAgentError: name_invalid / name_taken) keeps its status and code.
        if (err?.code && typeof err?.status === "number") return this.json({ error: err.message, code: err.code }, err.status)
        return this.json({ error: err?.message ?? String(err) }, 500)
      }
    }
    // ── Read-aloud TTS (server engines; platform is client-native) ──────────
    // Streams NDJSON audio chunks so the client can start playback on the first
    // piece while later pieces are still being synthesized.
    // Line shape: {"i":0,"n":3,"mime":"audio/mpeg","audio":"<base64>","engine":"codex"}
    if (method === "POST" && path === "/speak/start") {
      if (!this.opts.speakAudio) return this.json({ error: "not configured" }, 404)
      const body = await req.json().catch(() => ({})) as { text?: string; engine?: string; lang?: string }
      if (typeof body.text !== "string" || !body.text.trim()) {
        return this.json({ error: "text required" }, 400)
      }
      const r = this.opts.speakAudio.start({
        text: body.text,
        engine: typeof body.engine === "string" ? body.engine : undefined,
        lang: typeof body.lang === "string" ? body.lang : undefined,
      })
      if ("error" in r) return this.json({ error: r.error }, r.status)
      return this.json({ id: r.id, url: `/speak/audio/${r.id}.mp3`, mime: "audio/mpeg" })
    }

    if (method === "POST" && path === "/speak") {
      if (!this.opts.speak) return this.json({ error: "not configured" }, 503)
      const body = await req.json().catch(() => ({})) as { text?: string; engine?: string; lang?: string }
      if (typeof body.text !== "string" || !body.text.trim()) {
        return this.json({ error: "text required" }, 400)
      }
      try {
        const result = await this.opts.speak({
          text: body.text,
          engine: typeof body.engine === "string" ? body.engine : undefined,
          lang: typeof body.lang === "string" ? body.lang : undefined,
        })
        if ("error" in result) {
          return this.json({ error: result.error }, result.status)
        }
        const enc = new TextEncoder()
        const stream = new ReadableStream<Uint8Array>({
          async start(controller) {
            try {
              for await (const c of result.chunks) {
                const b64 = Buffer.from(c.audio).toString("base64")
                const line = JSON.stringify({
                  i: c.index,
                  n: c.total,
                  mime: c.mime || "audio/mpeg",
                  audio: b64,
                  engine: result.engine,
                }) + "\n"
                controller.enqueue(enc.encode(line))
              }
              controller.close()
            } catch (e) {
              try {
                const msg = e instanceof Error ? e.message : String(e)
                controller.enqueue(enc.encode(JSON.stringify({ error: msg }) + "\n"))
              } catch { /* ignore */ }
              controller.close()
            }
          },
        })
        return new Response(stream, {
          status: 200,
          headers: {
            "content-type": "application/x-ndjson; charset=utf-8",
            "x-tts-engine": result.engine,
            "x-tts-stream": "1",
            "cache-control": "no-store",
          },
        })
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, 502)
      }
    }
    if (method === "POST" && path === "/transcribe/warm") {
      // JSON { dictationId } at mic start: open the connection that recording's live passes will
      // reuse, so even the first one skips the setup. Answers at once; a failure only means the
      // first pass opens its own.
      const body = await req.json().catch(() => ({})) as { dictationId?: unknown }
      const dictationId = typeof body.dictationId === "string" ? body.dictationId.trim() : ""
      if (!dictationId || dictationId.length > 100) return this.json({ error: "dictationId required" }, 400)
      const warm = this.opts.transcribeWarm
      if (warm) {
        warm(dictationId).catch((err: any) => log.warn("transcribe_warm_failed", { dictationId, err: err?.message ?? String(err) }))
      }
      return this.json({ ok: true, warming: Boolean(warm) }, 202)
    }
    if (method === "POST" && path === "/transcribe/edit") {
      // JSON { text, newWords } → { text: edited | null }. A failure answers null too: the client
      // then simply keeps the words as dictated.
      if (!this.opts.dictationEdit) return this.json({ text: null })
      const body = await req.json().catch(() => ({})) as { text?: unknown; newWords?: unknown }
      if (typeof body.text !== "string" || typeof body.newWords !== "string") return this.json({ error: "text and newWords required" }, 400)
      try {
        return this.json(await this.opts.dictationEdit({ text: body.text, newWords: body.newWords }))
      } catch (err: any) {
        log.warn("dictation_edit_failed", { err: err?.message ?? String(err) })
        return this.json({ text: null })
      }
    }
    if (method === "POST" && (path === "/transcribe" || path.match(/^\/sessions\/[^/]+\/transcribe$/))) {
      // The session id is OPTIONAL. `/transcribe` (id-less — e.g. the pre-spawn launcher)
      // or `/transcribe?session=<id>` or the legacy `/sessions/<id>/transcribe`. When present
      // it only enriches cleanup context (recent messages + skills); the cleanup engine/model/
      // glossary always come from global config, so a live session is never required.
      //
      // MUST catch throws: runStt throws when every engine is unavailable (common on
      // fresh/docker installs without Codex login + whisper-cli). An uncaught throw
      // becomes Bun's opaque 500 "Something went wrong!" — which is what clients
      // show as an "instant 500" on voice over the relay.
      const id = path === "/transcribe"
        ? (url.searchParams.get("session")?.trim() || undefined)
        : decodeURIComponent(path.split("/")[2]!)
      if (!this.opts.transcribe) return this.json({ error: "not configured" }, 503)
      const partial = url.searchParams.get("partial") === "1"
      let scratch: string | undefined
      try {
        const ctype = req.headers.get("content-type") ?? ""
        let input: { draft?: string; audioPath?: string; partial?: boolean; fromMs?: number; previousText?: string }
        if (partial) {
          // A live pass is throwaway: the same audio comes again, longer, at the next pause and
          // in full at Stop. It goes to a scratch file rather than the file store (no row, no GC).
          const form = ctype.includes("multipart/form-data") ? await req.formData().catch(() => null) : null
          const file = form?.get("audio")
          if (!(file instanceof Blob)) return this.json({ error: "audio field required" }, 400)
          const dir = join(tmpdir(), "mux-voice-partial")
          mkdirSync(dir, { recursive: true })
          const ext = (((file as any).name as string | undefined)?.match(/\.[a-z0-9]{1,5}$/i)?.[0]) ?? ".bin"
          scratch = join(dir, `${crypto.randomUUID()}${ext}`)
          writeFileSync(scratch, new Uint8Array(await file.arrayBuffer()))
          // Incremental pass: transcribe from `fromMs` on, continuing `previousText`.
          const fromMs = Number(form?.get("fromMs") ?? 0)
          const previousText = form?.get("previousText")
          // The recording this pass belongs to: its passes share one STT connection, which the
          // last one (`final`, sent at Stop) closes.
          const dictationId = form?.get("dictationId")
          const final = form?.get("final") === "1"
          input = {
            audioPath: scratch,
            partial: true,
            ...(typeof dictationId === "string" && dictationId && dictationId.length <= 100 ? { dictationId } : {}),
            ...(final ? { final } : {}),
            ...(Number.isFinite(fromMs) && fromMs > 0 ? { fromMs } : {}),
            ...(typeof previousText === "string" && previousText ? { previousText } : {}),
          }
        } else if (ctype.includes("multipart/form-data")) {
          if (!this.fileStore) return this.json({ error: "file store not mounted" }, 503)
          const form = await req.formData().catch(() => null)
          const file = form?.get("audio")
          if (!(file instanceof Blob)) return this.json({ error: "audio field required" }, 400)
          const bytes = new Uint8Array(await file.arrayBuffer())
          const { file_id } = await this.fileStore.put({ kind: "voice", mime: file.type || undefined, name: (file as any).name, session: id, origin: "web-upload", device: "web", bytes })
          const meta = await this.fileStore.get(file_id)
          if (!meta?.path) return this.json({ error: "audio store failed" }, 500)
          input = { audioPath: meta.path }
        } else {
          const body = await req.json().catch(() => ({})) as { draft?: string }
          if (typeof body.draft !== "string") return this.json({ error: "draft required" }, 400)
          input = { draft: body.draft }
        }
        const result = await this.opts.transcribe(id, input)
        return this.json(result)
      } catch (err: any) {
        const msg = err?.message ?? String(err)
        log[partial ? "warn" : "error"](partial ? "transcribe_partial_failed" : "transcribe_failed", { sessionId: id ?? null, err: msg })
        // A recording the broker cannot read (not WAV — an outdated client) → 415.
        // Engine missing / no auth → 503 (client can show "speech not configured").
        // Everything else (network/mint) → 502.
        if (err instanceof UnsupportedAudioError) return this.json({ error: msg }, 415)
        const unavailable = /unavailable|not configured|no access_token|file store/i.test(msg)
        return this.json({ error: msg }, unavailable ? 503 : 502)
      } finally {
        if (scratch) rmSync(scratch, { force: true })
      }
    }
    if (method === "GET" && path === "/devices") {
      // `current` marks the device whose token made this request, so a client can label its own row and keep it unrevocable.
      return this.json(this.store.list().map((d) => ({ name: d.name, created_at: d.created_at, last_seen_at: d.last_seen_at, current: d.name === auth.device.name })))
    }
    if (method === "POST" && path === "/devices") {
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      const requested = ((body.name as string | undefined) ?? "").trim()
      if (!requested) return this.json({ error: "name required" }, 400)
      // A pending device: its link pairs once, within 10 minutes; this device's next code revokes it (#119).
      const { token, name: finalName } = this.store.mintPairing(requested, { by: auth.device.name })
      // A desktop host normally listens on localhost and publishes through the built-in
      // relay. Pairing links leave the host, so prefer the relay's LIVE URL; using the
      // configured localhost publicUrl here produces a perfectly valid but unusable QR.
      const pairBase = this.getRelayUrl?.() ?? this.opts.publicUrl
      const url = `${pairBase.replace(/\/$/, "")}/pair?t=${token}`
      return this.json({ url, name: finalName })
    }
    if (method === "POST" && path === "/devices/preview-token") {
      // Native apps only: the web app never shows private previews, and a token in page JavaScript is one to lose.
      if (!authedViaBearer(req)) return this.json({ error: "preview tokens are for the native apps" }, 403)
      const token = this.store.mintPreview(bearerToken(req))
      if (!token) return this.json({ error: "unknown device" }, 401)
      const linksBase = previewLinksBase(this.opts, req)
      if (!linksBase) return this.json({ error: "this broker has no address its previews are served on" }, 503)
      return this.json({ token, cookie: previewCookieSpec(token, { publicUrl: linksBase, proxyBaseDomain: this.opts.proxyBaseDomain }) })
    }
    if (method === "PATCH" && path.startsWith("/devices/")) {
      let name: string
      try { name = decodeURIComponent(path.slice("/devices/".length)) } catch { return this.json({ error: "unknown device" }, 404) }
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      if (typeof body.name !== "string") return this.json({ error: "name required", code: "name_invalid" }, 400)
      const r = this.store.rename(name, body.name)
      if (!r.ok) {
        if (r.reason === "unknown") return this.json({ error: "unknown device" }, 404)
        if (r.reason === "taken") return this.json({ error: "Another device already has that name.", code: "name_taken" }, 409)
        return this.json({ error: body.name.trim() ? `Use a name of ${DEVICE_NAME_MAX} characters or fewer.` : "name required", code: "name_invalid" }, 400)
      }
      const d = r.device
      return this.json({ name: d.name, created_at: d.created_at, last_seen_at: d.last_seen_at, current: name === auth.device.name })
    }
    if (method === "DELETE" && path.startsWith("/devices/")) {
      const name = decodeURIComponent(path.slice("/devices/".length))
      const ok = this.store.revoke(name)
      return new Response(null, { status: ok ? 204 : 404 })
    }

    if (method === "GET" && path === "/usage") {
      const { getUsageStore } = await import("../../core/usage/store")
      const store = getUsageStore()
      const force = url.searchParams.get("refresh") === "1" || url.searchParams.get("force") === "1"
      if (force) void store.refresh(undefined, { force: true })
      else store.ensureFresh()
      return this.json(store.snapshot())
    }

    if (method === "POST" && path === "/usage/refresh") {
      const { getUsageStore, isUsageProvider } = await import("../../core/usage/store")
      const body = await req.json().catch(() => ({})) as { providers?: unknown; force?: unknown }
      const providers = Array.isArray(body.providers)
        ? body.providers.filter(isUsageProvider)
        : undefined
      const store = getUsageStore()
      void store.refresh(providers, { force: body.force === true })
      return this.json(store.snapshot())
    }

    if (method === "POST" && path === "/usage/codex/reset") {
      const { redeemCodexReset, fetchCodexUsage } = await import("../../core/usage/index")
      const { getUsageStore } = await import("../../core/usage/store")
      try {
        const result = await redeemCodexReset()
        const codex = await fetchCodexUsage().catch(() => null) // best-effort refresh
        if (codex) getUsageStore().apply("codex", codex, "live")
        return this.json({ ...result, codex })
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, 502)
      }
    }

    if (method === "POST" && path === "/usage/claude/reset") {
      const { redeemClaudeReset, fetchClaudeUsage } = await import("../../core/usage/index")
      const { getUsageStore } = await import("../../core/usage/store")
      try {
        // Spend the grant the server offers next — re-read it rather than trust
        // a client's possibly stale snapshot.
        const before = await fetchClaudeUsage()
        const grantId = before?.resets?.nextGrantId
        if (!grantId) {
          return this.json({ result: "no_reset", reason: before?.resets?.ineligibleReason ?? null, resetsLeft: before?.resets?.resetsLeft ?? 0, cleared: [], claude: before })
        }
        const result = await redeemClaudeReset(grantId)
        const claude = await fetchClaudeUsage().catch(() => null) // best-effort refresh
        if (claude) getUsageStore().apply("claude", claude, "live")
        return this.json({ ...result, claude })
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, 502)
      }
    }

    // The by-port URL as a template, `{port}` where the port goes, built the way a named proxy's URL is.
    if (method === "GET" && path === "/proxies/by-port") {
      return this.json({
        url: buildProxyPublicUrl("{port}", {
          baseDomain: this.opts.proxyBaseDomain,
          publicUrl: previewLinksBase(this.opts, req),
        }),
      })
    }
    // #117: the host's applets, for this device's Applets grid and Applet info. Agents use `supermux applet …` instead.
    if (path === "/applets" || path.startsWith("/applets/")) {
      if (!this.opts.applets) return this.json({ error: "applets are not available on this host" }, 404)
      return handleAppletApi(req, { applets: this.opts.applets, device: auth.device.name, json: (b, st) => this.json(b, st) })
    }
    if (method === "GET" && path === "/proxies") {
      const proxies = this.opts.listProxies?.() ?? []
      return this.json(proxies)
    }
    if (method === "POST" && path === "/proxies") {
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      const sessionName = body.sessionName as string | undefined
      const port = body.port as number | undefined
      const domain = body.domain as string | undefined
      if (!sessionName || !port) return this.json({ error: "sessionName and port required" }, 400)
      if (!this.opts.createProxy) return this.json({ error: "not configured" }, 503)
      try {
        const result = this.opts.createProxy({ sessionName, port, domain: domain || undefined })
        return this.json(result)
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, 400)
      }
    }
    if (method === "PATCH" && path.match(/^\/proxies\/[^/]+$/)) {
      const domain = decodeURIComponent(path.slice("/proxies/".length))
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      if (typeof body.isPublic !== "boolean") return this.json({ error: "isPublic (boolean) required" }, 400)
      if (!this.opts.updateProxy) return this.json({ error: "not configured" }, 503)
      try {
        const updated = this.opts.updateProxy(domain, body.isPublic)
        return this.json(updated)
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, 400)
      }
    }
    if (method === "DELETE" && path.match(/^\/proxies\/[^/]+$/)) {
      const domain = decodeURIComponent(path.slice("/proxies/".length))
      if (!this.opts.removeProxy) return this.json({ error: "not configured" }, 503)
      try {
        this.opts.removeProxy(domain)
        return new Response(null, { status: 204 })
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, 400)
      }
    }
    if (method === "GET" && path === "/displays") {
      const a = this.requireAuth(req); if (!a.ok) return this.authFailureResponse(a)
      return this.json(this.opts.listDisplays?.() ?? [])
    }
    if (method === "POST" && path === "/displays") {
      const a = this.requireAuth(req); if (!a.ok) return this.authFailureResponse(a)
      if (!this.opts.startDisplay) return this.json({ error: "not configured" }, 503)
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      try {
        const info = await this.opts.startDisplay({
          sessionName: (body.sessionName as string) || "web",
          provider: body.provider as string | undefined,
          device: body.device as string | undefined,
          width: body.width as number | undefined,
          height: body.height as number | undefined,
        })
        return this.json(info)
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, 400)
      }
    }
    if (method === "DELETE" && path.match(/^\/displays\/[^/]+$/)) {
      const a = this.requireAuth(req); if (!a.ok) return this.authFailureResponse(a)
      if (!this.opts.stopDisplay) return this.json({ error: "not configured" }, 503)
      const id = decodeURIComponent(path.slice("/displays/".length))
      try { await this.opts.stopDisplay(id); return new Response(null, { status: 204 }) }
      catch (err: any) { return this.json({ error: err?.message ?? String(err) }, 400) }
    }

    if (method === "GET" && path === "/archived-sessions") {
      const sessions = this.opts.listArchivedSessions?.() ?? []
      return this.json(sessions)
    }

    if (method === "POST" && path.match(/^\/sessions\/[^/]+\/resume$/)) {
      const id = decodeURIComponent(path.split("/")[2]!)
      if (!this.opts.resumeFromArchive) return this.json({ error: "not configured" }, 503)
      try {
        const result = await this.opts.resumeFromArchive(id)
        if (!result.ok) return this.json({ error: result.error }, 400)
        return this.json({ ok: true, name: result.name })
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, 500)
      }
    }

    // ── Agent CRUD (/api/pas kept for old clients; /api/agents is the new name) ──
    const agentsBase = path === "/api/agents" || path.startsWith("/api/agents/") ? "/api/agents"
      : path === "/api/pas" || path.startsWith("/api/pas/") ? "/api/pas" : undefined
    if (agentsBase && method === "POST" && path === agentsBase) {
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      if (!this.opts.createAgent) return this.json({ error: "not configured" }, 503)
      // `provider` is the new key; `agent` stays for old clients.
      const provider = (body.provider ?? body.agent) as AgentKind | undefined
      if (provider != null && !isAgentKind(provider)) {
        return this.json({ code: "provider_invalid", error: `unknown provider: ${String(provider)}` }, 400)
      }
      try {
        const r = await this.opts.createAgent({
          name: typeof body.name === "string" ? body.name : "",
          provider,
          model: body.model as string | undefined,
          reasoningLevel: body.reasoningLevel as string | undefined,
        })
        if (typeof body.reasoningLevel === "string" && body.reasoningLevel) this.opts.effortPicked?.(r.provider, body.reasoningLevel)
        // The avatar picked in the create dialog's gallery (FORMAT.md). Invalid → the Agent keeps
        // the generated default; creating it never fails over its look.
        if (body.avatar != null) {
          const check = checkAvatar(body.avatar)
          if (check.ok) { writeAvatar(r.id, check.text!); this.opts.agentAvatarChanged?.(r.id) }
        }
        return this.json({ id: r.id, name: r.name, workdir: r.workdir, agent: r.provider, provider: r.provider, model: body.model, reasoningLevel: body.reasoningLevel })
      } catch (err: any) {
        const status = typeof err?.status === "number" ? err.status : 500
        return this.json({ ...(err?.code ? { code: err.code } : {}), ...(err?.agent ? { agent: err.agent } : {}), error: err?.message ?? String(err) }, status)
      }
    }
    if (agentsBase && method === "GET" && path === agentsBase) {
      const pas = this.opts.listPAs?.() ?? this.opts.getSessionsSnapshot?.().filter((s) => s.role === "personal_assistant") ?? []
      return this.json({ pas, agents: pas })
    }
    if (agentsBase && method === "PATCH" && path.startsWith(`${agentsBase}/`) && path.length > agentsBase.length + 1 && !path.slice(agentsBase.length + 1).includes("/")) {
      // The segment is an Agent id (new clients) or name (old clients); updateAgent resolves both.
      const key = decodeURIComponent(path.slice(agentsBase.length + 1))
      const body = await req.json().catch(() => ({})) as Record<string, unknown>
      const patch: { model?: string; reasoningLevel?: string; isDefault?: true; name?: string } = {}
      if (typeof body.model === "string") patch.model = body.model
      if (typeof body.reasoningLevel === "string") patch.reasoningLevel = body.reasoningLevel
      if (body.isDefault === true) patch.isDefault = true
      if (typeof body.name === "string") patch.name = body.name
      if (!this.opts.updatePA) return this.json({ error: "not configured" }, 503)
      try {
        const result = await this.opts.updatePA(key, patch)
        if (!result.ok) return this.json({ ...(result.code ? { code: result.code } : {}), error: result.error ?? "update failed" }, result.status ?? 400)
        const pa = patch.reasoningLevel ? this.opts.getSessionAgent?.(key) : undefined
        if (pa && patch.reasoningLevel) this.opts.effortPicked?.(pa.agent, patch.reasoningLevel)
        return this.json({ ok: true })
      } catch (err: any) {
        return this.json({ error: err?.message ?? String(err) }, 500)
      }
    }

    // ── Web terminals ────────────────────────────────────────────────────────
    // List a session's persisted terminals (source of truth: the workspace terminal backend —
    // zmx on POSIX, sessiond/ConPTY on Windows) so the PWA can rebuild its tab strip across
    // reloads.
    if (method === "GET" && path === "/api/term/list") {
      const session = url.searchParams.get("session") ?? ""
      const workspace = url.searchParams.get("workspace") ?? ""
      if (session && workspace) return this.json({ error: "pass session or workspace, not both" }, 400)
      let scopeKey: string
      if (workspace) {
        if (!this.opts.getWorkspaceWorkdir?.(workspace)) return this.json({ error: "workspace not found" }, 404)
        scopeKey = workspaceScope(workspace)
      } else {
        if (!session || !this.opts.getSessionWorkdir?.(session)) return this.json({ error: "session not found" }, 404)
        scopeKey = session
      }
      const terminals = (await this.opts.terminalManager?.listForSession(scopeKey)) ?? []
      return this.json({ terminals })
    }
    // Explicitly destroy one terminal (its backend shell + any viewers).
    if (method === "POST" && path === "/api/term/close") {
      const body = (await req.json().catch(() => ({}))) as Record<string, unknown>
      const session = typeof body.session === "string" ? body.session : ""
      const workspace = typeof body.workspace === "string" ? body.workspace : ""
      const terminal = typeof body.terminal === "string" ? body.terminal : ""
      if (!terminal) return this.json({ error: "terminal required" }, 400)
      if (!session && !workspace) return this.json({ error: "session or workspace required" }, 400)
      const scopeKey = workspace ? workspaceScope(workspace) : session
      await this.opts.terminalManager?.close(scopeKey, terminal)
      return this.json({ ok: true })
    }

    // ── In-app updater ──────────────────────────────────────────────────────
    // (auth already enforced by the gate above; mirrors the /api/pas routes).
    // When MUX_UPDATE_CHECK=0 the broker passes updateChecker=null: status still
    // returns a renderable shape (disabled:true) rather than 404, and run reports
    // it can't self-update with the mode-specific instruction text.
    if (method === "GET" && path === "/api/update/status") {
      const checker = this.opts.updateChecker
      if (!checker) {
        return this.json({
          current: BUILD_VERSION,
          commit: BUILD_COMMIT,
          mode: detectUpdateMode(),
          updateAvailable: false,
          latest: null,
          notesUrl: null,
          state: "idle",
          lastChecked: null,
          lastError: null,
          disabled: true,
        })
      }
      return this.json(checker.status())
    }
    if (method === "POST" && path === "/api/update/check") {
      return this.handleUpdateCheck()
    }
    if (method === "POST" && path === "/api/update/run") {
      return this.handleUpdateRun()
    }

    if (method === "POST" && path === "/client-logs") {
      const auth = this.requireAuth(req)
      if (!auth.ok) return this.authFailureResponse(auth)
      let body: any
      try { body = await req.json() } catch { return this.json({ error: "invalid json" }, 400) }
      this.ingestClientLogs(auth.device.name, body?.entries ?? [], body?.meta)
      return this.json({ ok: true, count: (body?.entries ?? []).length })
    }

    // Card #54: the load-time trace. GET reads the in-memory ring (`?trace=&since=&limit=`), PUT
    // `{enabled}` turns tracing on or off (the same flag `bun scripts/perf-timeline.ts on` writes).
    if (path === "/debug/perf" && (method === "GET" || method === "PUT")) {
      const auth = this.requireAuth(req)
      if (!auth.ok) return this.authFailureResponse(auth)
      const perf = this.opts.perf
      if (!perf) return this.json({ error: "tracing unavailable" }, 503)
      if (method === "PUT") {
        const body = await req.json().catch(() => ({})) as { enabled?: unknown }
        if (typeof body.enabled !== "boolean") return this.json({ error: "enabled must be true or false" }, 400)
        perf.setEnabled(body.enabled)
        return this.json({ enabled: perf.enabled() })
      }
      const since = Number(url.searchParams.get("since") ?? "")
      const limit = Number(url.searchParams.get("limit") ?? "")
      return this.json({
        enabled: perf.enabled(),
        events: perf.events({
          trace: url.searchParams.get("trace") ?? undefined,
          since: Number.isFinite(since) && since > 0 ? since : undefined,
          limit: Number.isFinite(limit) && limit > 0 ? limit : 2_000,
        }),
      })
    }

    if (method === "GET" && path === "/debug/client-logs") {
      const auth = this.requireAuth(req)
      if (!auth.ok) return this.authFailureResponse(auth)
      const category = url.searchParams.get("category") ?? undefined
      const limit = Math.min(500, Math.max(1, Number(url.searchParams.get("limit") ?? "200") || 200))
      let entries = [...this.clientLogRing]
      if (category) entries = entries.filter((e) => e.category === category)
      return this.json({ entries: entries.slice(-limit) })
    }

    // The catch-all stays PLAIN TEXT on purpose: clients tell "this broker has no such route" (this body) from a
    // handler's own JSON `{"error": …}` 404 ("no such session/workspace") — see BrokerApi.changesAt. #203: what
    // matters is that a client's fetch reaches here instead of getting the SPA page with 200.
    return new Response("not found", { status: 404, headers: { "content-type": "text/plain; charset=utf-8" } })
  }
}

/** Mirrors ProjectImages.isSupported, checked here so a bad type is rejected before the body is read. */
const PROJECT_IMAGE_MIMES = new Set(["image/png", "image/jpeg", "image/webp", "image/gif"])

/**
 * Reads `source` chunk-by-chunk, tracking a running byte total so a chunked or
 * absent/understated content-length body can't force an unbounded in-memory read
 * (mirrors FileStore.putStream's streaming cap, in memory rather than to a file).
 * Aborts and cancels the stream, throwing PayloadTooLargeError, the instant the
 * running total exceeds maxBytes — before reading any further chunks.
 */
async function readCappedBody(source: ReadableStream<Uint8Array>, maxBytes: number): Promise<Uint8Array> {
  const reader = source.getReader()
  const chunks: Uint8Array[] = []
  let total = 0
  try {
    while (true) {
      const { done, value } = await reader.read()
      if (done) break
      if (!value || value.byteLength === 0) continue
      total += value.byteLength
      if (total > maxBytes) {
        try { await reader.cancel() } catch { /* ignore — best-effort */ }
        throw new PayloadTooLargeError()
      }
      chunks.push(value)
    }
  } finally {
    try { reader.releaseLock() } catch { /* ignore — best-effort (cancel may already have released) */ }
  }
  const out = new Uint8Array(total)
  let offset = 0
  for (const c of chunks) { out.set(c, offset); offset += c.byteLength }
  return out
}

function projectErrorResponse(err: unknown): Response {
  const json = (body: unknown, status: number) =>
    new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json" } })
  if (err instanceof ProjectNotFoundError) return json({ error: err.message }, 404)
  if (err instanceof ProjectConflictError) return json({ error: err.message, projectId: err.projectId }, 409)
  return json({ error: err instanceof Error ? err.message : String(err) }, 400)
}

/**
 * Whether a browser opening this type would run it as a page or a script: HTML, any XML (SVG included)
 * and JavaScript. Matched on the essence, so case and parameters don't hide it.
 */
function isActiveMime(mime: string | undefined): boolean {
  const essence = mime?.split(";")[0]!.trim().toLowerCase() ?? ""
  return essence === "text/html" || essence === "text/xml" || essence === "application/xml" || essence.endsWith("+xml") ||
    /(java|ecma)script|jscript|livescript/.test(essence)
}

async function serveFile(req: Request, meta: { path: string; mime?: string; name?: string; size: number }): Promise<Response> {
  const file = Bun.file(meta.path)
  const headers: Record<string, string> = {
    "content-type": meta.mime ?? "application/octet-stream",
    "cache-control": "private, max-age=31536000, immutable",
    "accept-ranges": "bytes",
    // These bytes are served on the app's own origin: the browser may not guess another type, and
    // anything opened as a page gets no script and no origin.
    "x-content-type-options": "nosniff",
    "content-security-policy": "sandbox",
  }
  const filename = meta.name ? `; filename="${meta.name.replace(/"/g, "")}"` : ""
  if (isActiveMime(meta.mime)) headers["content-disposition"] = `attachment${filename}`
  else if (meta.name) headers["content-disposition"] = `inline${filename}`

  const rangeHeader = req.headers.get("range")
  if (rangeHeader) {
    const m = /^bytes=(\d+)-(\d+)?$/.exec(rangeHeader)
    if (!m) return new Response("invalid range", { status: 416 })
    const start = parseInt(m[1]!, 10)
    const end = m[2] != null ? parseInt(m[2], 10) : meta.size - 1
    if (isNaN(start) || isNaN(end) || start > end || end >= meta.size) {
      return new Response("range not satisfiable", { status: 416, headers: { "content-range": `bytes */${meta.size}` } })
    }
    headers["content-range"] = `bytes ${start}-${end}/${meta.size}`
    headers["content-length"] = String(end - start + 1)
    return new Response(file.slice(start, end + 1), { status: 206, headers })
  }

  headers["content-length"] = String(meta.size)
  return new Response(file, { headers })
}

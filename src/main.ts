// src/main.ts
import { avatarRev } from "./core/agents/avatar"
import { PerfLog } from "./core/perf/perf-log"
import { msSince, startTraces } from "./core/perf/start-trace"
import { setPerfMarkSink } from "../packages/supermux-core/src/perf-marks.js"
import { getMuxHome } from "./core/memory/init"
import { paneSessionId } from "./core/session-manager/pane-owner"
import { TelegramChannel } from "./channels/telegram"
import { WhatsAppChannel } from "./channels/whatsapp"
import { WebChannel, WEB_CAPABILITIES, type WebChannelOpts } from "./channels/web"
import { checkPage } from "./core/show-html/check"
import { FsHtmlPageStore, showHtml, type HtmlCard } from "./core/show-html/service"
import { buildProxyPublicUrl } from "./channels/web/proxy"
import { EMBEDDED_STATIC } from "./channels/web/static-manifest.generated"
import { requireAtLeastOneChannel } from "./shared/channels"
import { handleWebInbound } from "./channels/web/inbound-handler"
import type { Channel, InboundMessage, OutboundAction } from "./channels/channel"
import { classifyInbound, transformOutbound, ReplyTargets, lastInboundChatId, parseAddress, isWebChat, WEB_CHAT_ID } from "./core/routing"
const WEB_CHANNEL = "web"
import { handleSlash } from "./core/commands"
import { Registry, type ProxyEntry } from "./core/session-manager/registry"
import { WorkspaceService } from "./core/workspace/service"
import { workspaceDto, viewDto } from "./core/workspace/dto"
import type { WorkspaceRecord } from "./core/workspace/types"
import { ProjectService } from "./core/project/service"
import { ProjectImages } from "./core/project/images"
import { propagateSessionRename } from "./core/workspace/name"
import { makeReadAdvancer } from "./core/session-manager/read-status"
import { AppletService } from "./core/applets/service"
import { createWidgetPusher } from "./core/applets/widget-push"
import { handleAppletOp } from "./core/applets/ops"
import { appletOpenRoute } from "./core/applets/notify"
import { ChannelsCore, handleRoomOp } from "./core/channels/core"
import { builtinConnectors } from "./core/channels/connectors"
import { WhatsAppBusinessConnector } from "./channels/whatsapp-business/connector"
import { channelsRoute } from "./core/channels/routes"
import { appendAgentNote } from "./core/channels/agent-chat"
import { channelsHookUrl } from "./channels/web/channels-hook"
import { LoopbackConnector } from "./core/channels/loopback"
import { fileVault } from "../packages/supermux-core/src/accounts/vault.js"
import { ProxyLivenessMonitor, type ProxyStatus } from "./core/proxy/liveness"
import { exposedLinksPublicUrl, hostRelayUrl } from "./core/relay/public-url"

function proxyWsPayload(entry: ProxyEntry, status: ProxyStatus = "unknown") {
  return {
    domain: entry.domain,
    sessionName: entry.sessionName,
    port: entry.port,
    createdAt: entry.createdAt,
    isPublic: entry.isPublic,
    status,
    url: buildProxyPublicUrl(entry.domain, {
      baseDomain: process.env.MUX_PROXY_BASE_DOMAIN,
      publicUrl: exposedProxyLinksBaseUrl(),
    }),
  }
}

import { socketsDirInUse, startSocketServer } from "./core/session-manager/socket-server"
import { createSupervisor, isDraftSession, reconcileOnStartup } from "./core/session-manager/supervisor"
import { claimBroker } from "./core/session-manager/broker-instance"
import { writeStopToken } from "./core/session-manager/stop-token"
import { isProcessAlive, releasePidFile } from "./core/session-manager/pid-file"
import { ensureWindowId } from "./core/session-manager/window-id"
import { resumedSessionPid } from "./core/session-manager/resume-pid"
import { captureBaseCommits, spawnSession as spawnSessionHelper, spawnPA } from "./core/session-manager/spawn-helper"
import { createAsleep, type CreateAsleepDeps, type SessionSource } from "./core/session-manager/born-asleep"
import { lastEffort, OWNER, rememberEffort, UserPrefs } from "./core/settings/user-prefs"
import { NotificationPrefsStore, decidePush, type NotificationPrefs, type PushSource, type PushTrigger } from "./core/push/notification-prefs"
import { sessionSourceFields } from "./core/session-manager/source-fields"
import { folderReady } from "./core/session-manager/folder-ready"
import { SessionChain, deliverOnChain, ensureLiveWith, isLiveWith, type ChainDelivery, type LivenessDeps } from "./core/session-manager/session-chain"
import { SessionManager } from "./core/session-manager/manager"
import { catalogModelId, SessionImporter } from "./core/import/service"
import { claudeRoot, codexRoot } from "../packages/supermux-core/src/accounts/homes.js"
import { uuidv7 } from "./core/import/codex"
import { opencodeDbPath } from "./core/import/opencode"
import { antigravityRoot } from "./core/import/antigravity"
import { grokRoot } from "./core/import/grok"
import { announceCreated, createSession, type CreateSessionArgs, type CreateSessionDeps, type CreatedSession } from "./core/session-manager/create-session"
import { closeGrokCoreHost, getGrokCoreHost } from "./core/agents/grok/core-host-provider"
import { setSessionRoleLookup } from "./core/agents/instructions"
import { closeAntigravityCoreHost, getAntigravityCoreHost } from "./core/agents/antigravity/core-host-provider"
import { closeCodexCoreHost, getCodexCoreHost } from "./core/agents/codex/core-host-provider"
import { attachmentMeta } from "./core/agents/attachment-meta"
import { closeOpenCodeCoreHost, getOpenCodeCoreHost } from "./core/agents/opencode/core-host-provider"
import { closeCursorCoreHost, getCursorCoreHost } from "./core/agents/cursor/core-host-provider"
import { closeClaudeCoreHost, getClaudeCoreHost } from "./core/agents/claude/core-host-provider"
import {
  AUTO_ACCOUNT,
  AccountsApiError,
  BrokerAccounts,
  SETTINGS_KEY_ACCOUNTS,
  isSystemAccount,
  markSignInExpired,
  migrateSettingsCredentials,
  parseAccountsSettings,
  setAccountsAutoSwitchSource,
  setAccountsChangedListener,
  sharedAccounts,
  type AccountAgent,
} from "./core/accounts/broker-accounts"
import { setSessionAccount as moveSessionAccount } from "./core/accounts/session-account"
import { LimitWaits, clockTime, resumeAfterLimit, type LimitWait } from "./core/accounts/limit-wait"
import { CompactAdvisor } from "./core/usage/compact-advisor"
import type { CompactionActor } from "./core/session-manager/messages"
import { getSessionBackend } from "./core/runtime"
import { createAgentRpc } from "./core/agent-rpc"
import { buildRpcPrompt } from "./core/agent-rpc/prompts"
import { livePartialsUsable, runStt, selectStt, VOICE_STT_ENGINE, warmStt } from "./core/transcription/stt"
import { isDigitalSilence } from "./core/transcription/silence"
import { buildVoicePayload } from "./core/transcription/voice-context"
import { cleanupDraft, VOICE_CLEANUP_MODEL } from "./core/transcription/voice-cleanup"
import { joinContinuation } from "./core/transcription/continuation"
import { checkDictationEdit } from "./core/transcription/dictation-edit"
import { DictationStream } from "./core/transcription/stream/dictation-stream"
import { speechModels } from "./core/transcription/stream/speech-models"
import { encodeWav16 } from "./core/transcription/wav"
import { codexAdapter } from "./core/agent-api/adapters/codex"
import { runTtsStream, selectTts, VOICE_TTS_ENGINE } from "./core/tts/tts"
import { TtsAudioStreams } from "./core/tts/audio-stream"
import { ensureOpenCodePluginScopes, ensureGrokPluginScopes, ensureAntigravityPluginScopes, migrateOverridesToSessionIds } from "./core/plugins"
import { agentModules } from "./core/agents/registry"
import type { CodexAdapter } from "./core/agents/codex/adapter"
import { getUsageStore, isUsageProvider, type UsageFailed, type UsageFetched } from "./core/usage/store"
import { clearSignInMark, recordFailed, recordFetched, systemSignInExpired } from "./core/accounts/provider-usage"
import { ensureMuxCoreSkills, ensureMuxCoreRegistered } from "./core/plugins/mux-core"
import { CommandRegistry, ClaudeCommandProvider, CodexCommandProvider, CursorCommandProvider, OpenCodeCommandProvider, GrokCommandProvider, AntigravityCommandProvider, sqliteCommandStore } from "./core/slash-commands"
import { AgentKind, agentDisplayName } from "./shared/agents"
import { resolvePermissionMode } from "./core/agents/permission-modes"
import { writeRpcWorkerMcpConfig, removeBrokerShimEntries, ensureBrokerShimEntries } from "./core/session-manager/trust"
import { SETTINGS_KEY_MUX_SHIM, muxShimMode, resolveMuxShimMode, setMuxShimMode } from "./core/mux-tools/mode"
import { bindMuxTools } from "./core/mux-tools/server"
import { bindCreatedBy } from "./core/agents/instructions"
import { DelegatedChildren, SUPERMUX_SENDER } from "./core/delegate/children"
import { agentChoices } from "./core/models/agent-choices"
import { failedTurn } from "./core/delegate/failed-turn"
import { ChildSettle, NUDGE_PREFIX, nudgeText, quietText, seedFor, type SettleSource } from "./core/delegate/settle"
import { CouncilStore } from "./core/council/store"
import { Council, MEMBER_NUDGE_PREFIX } from "./core/council/service"
import { addCouncilMembers, createCouncil, type AddMembersArgs, type StartCouncilArgs, type StartCouncilDeps, type StartedCouncil } from "./core/council/start"
import { nameFromTask } from "./core/delegate/name"
import { sweepAdapterLiveness } from "./core/session-manager/adapter-liveness"
import { waitForRegisteredSession } from "./core/session-manager/spawn-registration"
import { normalizeExistingWorkdir } from "./core/session-manager/workdir-paths"
import { resolveDownloadAttachment } from "./core/session-manager/download"
import { runInterrupt } from "./core/session-manager/interrupt"
import type { InboundDeliveryResult } from "./core/session-manager/inbound-delivery"
import { isPersistentRuntimeSession, type Session } from "./core/session-manager/types"
import { agentGreetingPrompt, checkSessionRename, createAgent, CreateAgentError, updateAgent, type CreateAgentDeps } from "./core/session-manager/create-agent"
import { runAgentMemoryMigrationOnce } from "./core/session-manager/agent-memory-migration"
import { buildMenuEntries, menuRefresher } from "./channels/telegram/menu"
import { MessageStore } from "./core/session-manager/messages"
import { openDb, runMigrations } from "./core/storage/db"
import { MIGRATIONS } from "./core/storage/migrations"
import { AnsweredBy } from "./core/agents/answered-by"
import { initStorage } from "./core/storage/open"
import { checkSchemaStamp, writeSchemaStamp } from "./core/storage/schema-stamp"
import { sweepRuntimeAssets } from "./core/runtime-assets-gc"
import { BUILD_VERSION, BUILD_COMMIT, IS_COMPILED, versionString } from "./shared/build-info"
import { createCheckoutWatch } from "./core/checkout-watch"
import { gitAsync } from "./core/git/exec"
import { runSyncOrThrow } from "./core/git/exec-sync"
import { liveBranch } from "./core/git/branches"
import { agentsCloseMode, captureWindowsTaskFlag, expectRestart, restartService } from "./core/update/apply"
import { installMinGit, realMinGitDeps } from "./core/git/mingit"
import { loadOrCreateHostKey } from "./core/host-identity"
import { ClaimStore } from "./channels/web/pair-claim"
import { NullRelayProvider } from "./core/relay/provider"
import { FrpRelayProvider } from "./core/relay/frp-provider"
import { embeddedFrpc } from "./core/relay/embedded-frpc"
import { UpdateChecker } from "./core/update/checker"
import { detectInstallMode, detectUpdateMode } from "./core/update/mode"
import { TelemetryService } from "./core/telemetry/service"
import { resolveTelemetry, mergeTelemetrySetting, telemetryEnv, SETTINGS_KEY_TELEMETRY } from "./core/telemetry/config"
import { telemetryModel, telemetryEffort } from "./core/telemetry/sanitize"
import { BrowserCommentStore } from "./core/browser-comments/store"
import { ReviewStore } from "./core/review/store"
import { WalkthroughStore } from "./core/walkthrough/store"
import { formatInstantComment, matchingStep, toWalkthroughDto } from "./core/walkthrough/author"
import { serializeReview } from "./core/review/serialize"
import { FileStore } from "./core/files/store"
import { loadOrGenerateVapid } from "./core/push/vapid"
import { PushSubscriptionStore } from "./core/push/subscriptions"
import { createPushSender } from "./core/push/sender"
import { firePushForReply, firePushForRequest, firePushToAll } from "./core/push/hook"
import { createNotificationLedger } from "./core/push/clear"
import { brokerLang, t as brokerText, type MessageKey } from "./core/i18n/messages"
import { DevicePushTokenStore } from "./core/push/device-tokens"
import { createRelayClient } from "./core/push/relay-adapter"
import { ViewingTracker } from "./core/push/viewing-tracker"
import {
  MUX_HOME, MUX_HOME_NOTE, STATE_DIR, PID_FILE, SOCKETS_DIR, ENV_FILE, INBOX_DIR, HTML_DIR, SESSION_INBOX_DIR, DEVICES_FILE, HOST_KEY_FILE,
} from "./shared/paths"
import { validateWebEnv } from "./shared/web-env"
import { readEnvText } from "./shared/env-file"
import { readFileSync, writeFileSync, mkdirSync, rmSync, existsSync, readdirSync, cpSync, chmodSync, statSync, unlinkSync } from "fs"
import { watchDir } from "./core/fs/dir-watchers"
import { randomBytes, randomUUID } from "crypto"
import type { ChildProcess } from "child_process"
import { makeLogger } from "./shared/log"
import { resolveCommand, spawnCommand, spawnCommandSync } from "./core/process/launcher"
import { checkPreflight, hasBinary, workspaceTerminalReadiness } from "./shared/preflight"
import { AgentNotInstalledError, applySignInExpiry, detectAllAgents, detectAgent, hasStoredCredential } from "./core/agents/detect"
import { startFailureNotice, wakeFailureNotice } from "./core/agents/start-failure"
import { sessionCapabilities } from "./core/agents/capabilities"
import { createInstallManager } from "./core/agents/install"
import { refreshPathFromRegistry, withAgentBinDirs } from "./core/agents/bin-dirs"
import {
  GitInstaller, GitRequirementMonitor, bunWhich, readRegistryPath,
  setTmuxGlobalPath, spawnDetached, xcodeSelectExit,
} from "./core/git/requirement"
import { hostname, tmpdir } from "os"
import { home } from "./shared/home"
import { join, dirname, resolve, isAbsolute, sep } from "path"
import { fileURLToPath } from "url"
import type { AgentAdapter, LiveDeltaEvent, LiveEndEvent, RequestOpenEvent, SubagentActivityEvent, SubagentEvent, SubagentSnapshotEvent, TaskEvent, TurnCompleteEvent, TurnFailedEvent } from "./core/agents/types"
import { ModelCache } from "./core/models/cache"
import { discoverClaude, discoverClaudeModelsViaCli, installedClaudeVersion } from "./core/models/claude-models"
import { discoverClaudeModels, discoverCodexModels, discoverCursorModels, discoverOpenCodeModels, discoverWithAccounts, type DiscoveryLaunch, type ModelInfo } from "./core/models/discovery"
import { followAdapterModels, LearnedModels } from "./core/models/learned"
import { discoverGrokModels } from "./core/agents/grok/model-discovery"
import { grokHasScheduledTasks } from "./core/agents/grok/scheduled-tasks"
import { keeperAgentRunning, keeperInfoOf } from "../packages/supermux-core/src/keeper/index.js"
import { checkPeer, operatorCheck } from "./core/session-manager/peer-identity"
import { userInfo } from "node:os"
import { discoverAntigravityModels } from "./core/agents/antigravity/model-discovery"
import { refreshModelCache, seedModelCache, SharedRefreshes, type ModelDiscoverers } from "./core/models/refresh"
import { listOpenCodeProviders, setOpenCodeApiKey, startOpenCodeOAuth, finishOpenCodeOAuth } from "./core/agents/opencode/auth-ops"
import { openCodeConsoleFingerprint } from "./core/agents/opencode/console"
import { onOpenCodeFreeLimit } from "./core/usage/opencode-free"
import { openCodeDataDir } from "./core/agents/opencode/auth"
import { resolveSessionEffort } from "./core/models/session-agent-settings"
import { resolveSessionFast, supportsFastMode } from "./core/models/fast-mode"
import { clampReasoningLevel, supportedReasoningLevels, shouldShowReasoningControl } from "./core/models/reasoning-levels"
import { DeviceStore } from "./channels/web/device-store"
import { TerminalManager } from "./core/terminal/manager"
import { DisplayManager } from "./core/display/manager"
import { LinuxXvfbProvider } from "./core/display/providers/linux-xvfb"
import { MacosScreenProvider } from "./core/display/providers/macos-screen"
import { ActivityStore } from "./core/session-manager/activity-store"
import { AgentStateStore, type AgentState } from "./core/session-manager/agent-state-store"
import { toAgentStateFrame } from "./core/session-manager/agent-state-frame"
import { BackgroundTaskStore, type BgTaskKind } from "./core/session-manager/background-task-store"
import { SubagentStore } from "./core/session-manager/subagent-store"
import { subagentActionError, type SubagentActionResult } from "./core/session-manager/subagent-action-error"

import { normalizeToolName } from "./core/agents/tool-normalize"
import { gcOrphanAgentHomes, reclaimCursorHomes } from "./core/agents/shared-runtime"
import { CuratorScheduler } from "./core/curator/scheduler"
import { runCurator, type CuratorDeps } from "./core/curator/run"
import { removeCuratorCopy, unmergedReason, type CuratorCopy } from "./core/curator/cleanup"
import { curatorPromptPath } from "./core/runtime-assets"
import { SettingsStore } from "./core/settings/store"
import { KeepAwake, batteryProbe, loginSessionProbe, spawnInhibitor } from "./core/power/keep-awake"
import { WakeDetector, runWakeActions } from "./core/power/wake"
import { SearchStore } from "./core/search/store"
import { ForgeStore } from "./core/forge/store"
import { ForgeService } from "./core/forge/service"
import { detectForgeClis, importCliToken } from "./core/forge/cli-import"
import { installSupermuxLauncher } from "./cli/launcher"
import { bindCliAdoption, CliAdoption } from "./core/cli/adoption"
import { installCredentialLauncher } from "./core/forge/launcher"
import { SETTINGS_KEY_CURATOR, parseCuratorConfig, type CuratorConfig } from "./core/settings/curator-config"
import { listLspServerSettingsRows } from "./core/lsp/editor-settings"
import { getServerById } from "./core/lsp/registry"
import { isServerInstalled } from "./core/lsp/detect"
import { runInstallToCompletion } from "./core/lsp/install-sync"
import { hydrateCredentialEnv, applyCredentialEnv } from "./core/settings/app-config"
import { reverseProxySnippets } from "./core/settings/exposure"
import { toActivityEvents } from "./core/agents/adapter-activity"
import { isCoreBacked } from "./core/agents/core-bridge/activity-dispatch"
import { CoreAdapter } from "./core/agents/core-bridge/core-adapter"
import { LoginManager } from "./core/agents/login/manager"
import { loginSpawnCommands } from "./core/agents/login/spawn-command"
import { conptyLoginProc } from "./core/agents/login/conpty"
import { claudeCliIsAuthenticated } from "./core/agents/claude/auth"
import { antigravityKeyringLogin } from "./core/agents/antigravity/keyring"
import { claudeStoredLoginPresent } from "./core/agents/claude/stored-login"
import { getRepoInfo } from "./core/git/repo-info"
import { buildAgentModels } from "./core/models/agent-models"
import { createSessionBranch, createWorktree, ensureWorktreeAt, existingBranchNames, removeWorktree, worktreesRoot, type WorktreeHandle } from "./core/worktree/manager"
import { startFinishJob, getFinishJob, clearFinishJob, type FinishJob, type FinishJobOpts, type FinishAction } from "./core/worktree/finish-job"
import { computeReadiness, type FinishReadiness } from "./core/worktree/readiness"
import { loadFinishConfig } from "./core/worktree/finish-config"
import { computeLiteStatus } from "./core/worktree/lite-status"
import { GitStatusService, type ServiceSession } from "./core/worktree/git-status-service"
import { WorktreeService } from "./core/worktree/service"
import type { OwnerRow } from "./core/worktree/inventory"
import { deriveName, ensureUnique } from "./core/session-manager/naming"
import { InboxStore } from "./core/inbox/store"
import { InboxCursorStore } from "./core/inbox/cursor"
import { InboxDelivery } from "./core/inbox/delivery"
import { dirs, files as platformFiles, host, paths, ports, proc } from "@supermux/platform"

const log = makeLogger("main")
// Under the desktop app's Windows Scheduled Task loop? Captured once and removed from the env so
// nothing this broker spawns inherits it (see restartViaWindowsTask).
if (captureWindowsTaskFlag()) log.info("windows_host_task", {})
const relayLog = makeLogger("core/relay/frp-provider")

const __dirname = dirname(fileURLToPath(import.meta.url))
const STATIC_DIR = join(__dirname, "channels/web/static")
const IS_TEST_BROKER = process.env.MUX_TEST_BROKER === "1"

// The browser-journey fixture boots this real entrypoint, but it must never
// mutate a developer's ~/.agents / agent runtimes or bind the live broker port.
// Require explicit, nested throwaway state before honoring the side-effect-free
// boot path so a stray MUX_TEST_BROKER=1 fails closed.
if (IS_TEST_BROKER) {
  const configuredHome = process.env.MUX_HOME
  const configuredState = process.env.MUX_STATE_DIR
  const configuredPort = Number(process.env.MUX_WEB_PORT)
  const nestedState = configuredHome && configuredState
    ? paths.isStrictlyInside(resolve(configuredState), resolve(configuredHome))
    : false
  if (!configuredHome || !configuredState || !nestedState || !Number.isInteger(configuredPort) || configuredPort <= 0 || configuredPort === 9898) {
    log.error("test_broker_isolation_invalid", {
      has_home: !!configuredHome,
      has_state: !!configuredState,
      state_nested_under_home: nestedState,
      port: process.env.MUX_WEB_PORT,
    })
    process.exit(1)
  }
}

// A freshly-installed agent CLI (via the settings install button) lands in a
// per-user bin dir the installer added to shell rc — which this long-running
// process never sourced. Put those dirs on PATH up front so both detection
// (hasBinary) and spawning can see an agent the user installs at runtime.
process.env.PATH = withAgentBinDirs(process.env.PATH, home())

// Git is optional: agents run in any folder, git only adds worktrees, diffs and change status. On a
// Mac without the Xcode Command Line Tools /usr/bin/git is Apple's stub, which opens an install
// dialog on EVERY run: before anything spawns git, a failing `git` goes ahead of it on PATH so the
// broker and every session it starts get a plain error. While missing it is re-checked every 10 s;
// once found, the shim leaves PATH and git features turn on (no restart).
const gitRequirement = new GitRequirementMonitor({
  platform: host.os(),
  // Windows: the one-click install is MinGit, per user (core/git/mingit.ts).
  minGit: host.windows(),
  which: bunWhich,
  // Synchronous only for the boot check (before listen); every re-check is async.
  runXcodeSelectSync: () => {
    try {
      return spawnCommandSync("xcode-select", ["-p"], { stdio: "ignore", timeout: 5_000 }).status ?? 1
    } catch {
      return 1
    }
  },
  runXcodeSelect: xcodeSelectExit,
  // Windows: an installer updates the registry Path, never ours — read it fresh on each re-check.
  readRegistryPath,
  stateDir: STATE_DIR,
  env: process.env,
  log: (event, data) => log.info(event, data),
  // New tmux windows (claude sessions) inherit tmux's global env, not ours: drop the shim there too.
  onPathChanged: (path) => setTmuxGlobalPath(path),
})
/** POST /system/install-git, debounced (60 s cooldown; a running winget blocks a second one). */
const gitInstaller = new GitInstaller({
  platform: host.os(),
  requirement: () => gitRequirement.git,
  hasWinget: () => bunWhich("winget", process.env.PATH ?? "") !== null,
  spawn: (cmd) => {
    log.info("install_git_started", { cmd: cmd[0] })
    return spawnDetached(cmd, (event, data) => log.warn(event, data))
  },
  onStatus: (status) => gitRequirement.setInstallStatus(status),
  installMinGit: host.windows()
    ? async () => {
        log.info("install_git_started", { cmd: "mingit" })
        try {
          const r = await installMinGit(realMinGitDeps())
          log.info("install_git_mingit_done", { cmdDir: r.cmdDir })
        } catch (err) {
          log.warn("install_git_mingit_failed", { err: String(err) })
          throw err
        }
      }
    : undefined,
  onInstalled: () => { void gitRequirement.recheck() },
})
{
  const git = gitRequirement.start()
  if (!git.ok) log.warn("preflight", { warning: "git is missing: git features stay off until it is installed", install: git.install })
}

// Fail fast before any filesystem side-effects (state dirs, pid file, db).
// The workspace-terminal probe is a packaging question (is the verified zmx
// bundle this build ships actually here?), so it is asked once at boot and
// logged either way: "workspace terminals are unavailable" is exactly the kind
// of thing a user should learn from the log, not from a terminal that will not
// open half an hour later.
const workspaceTerminals = workspaceTerminalReadiness()
const preflight = checkPreflight(hasBinary, host.os(), workspaceTerminals)
if (workspaceTerminals.ok) log.info("preflight", { workspaceTerminals: workspaceTerminals.detail })
for (const w of preflight.warnings) log.warn("preflight", { warning: w })
if (preflight.fatal.length) {
  for (const f of preflight.fatal) log.error("preflight", { error: f })
  process.exit(1)
}

// `mode` is applied by mkdir only when it CREATES the directory, and is masked
// by umask even then — so a STATE_DIR that already exists keeps whatever mode it
// has. An upgrade from a build that made it 0755, a restore from an archive, a
// `mkdir ~/.mux/state` by hand: all leave a world-readable directory holding the
// device tokens, the session database and the sockets. Tightened explicitly, and
// only when it is wrong, so the common path does no syscall it does not need.
const tighten = (dir: string): void => {
  try {
    platformFiles.mkdirPrivate(dir)
    if ((statSync(dir).mode & 0o077) !== 0) platformFiles.makePrivate(dir)
  } catch (error) {
    log.warn("state_dir_mode", { dir, error: error instanceof Error ? error.message : String(error) })
  }
}
tighten(STATE_DIR)
tighten(SOCKETS_DIR)

// load .env
try {
  for (const [key, value] of readEnvText(readFileSync(ENV_FILE, "utf8"))) {
    if (process.env[key] === undefined) process.env[key] = value
  }
} catch {}

// One broker per state directory (#36): the kernel lock first, then broker.pid. A second broker stops here, before
// it touches broker.pid, .core.lock or the port, so the first keeps everything it holds. An older broker (no lock)
// is still caught by broker.pid.
await claimBroker(STATE_DIR, PID_FILE).catch((error: unknown) => {
  const message = error instanceof Error ? error.message : String(error)
  if ((error as { code?: string }).code === "already_running") log.error("broker_already_running", { stateDir: STATE_DIR })
  else log.error("broker_claim_failed", { error: message })
  console.error(message)
  process.exit(1)
})
process.on("exit", () => releasePidFile(PID_FILE))
// The sockets dir is claimed too (#156): a broker started inside a session has its own state dir but inherits that
// session's MUX_SOCKETS_DIR, the live one, and would serve sockets the live broker owns (2026-11-22).
if (await socketsDirInUse(SOCKETS_DIR)) {
  const message = `supermux: another broker already serves ${SOCKETS_DIR}. Started from inside a session? Give this one its own MUX_SOCKETS_DIR (or start it with env -i).`
  log.error("sockets_dir_in_use", { socketsDir: SOCKETS_DIR, stateDir: STATE_DIR })
  console.error(message)
  process.exit(1)
}
// Windows, Q2: a .mux kept under a POSIX shell's $HOME (shared/paths.ts defaultMuxHome) is said, never moved silently.
if (MUX_HOME_NOTE) log.warn("mux_home_under_shell_home", { muxHome: MUX_HOME, note: MUX_HOME_NOTE })
// The per-boot token of the desktop app's graceful stop request (POST /internal/stop): on Windows, where every
// external stop is otherwise TerminateProcess, it is how the broker gets to run gracefulShutdown.
const STOP_TOKEN = writeStopToken(STATE_DIR)

// Schema downgrade guard: refuse to start if state was written by a newer build.
// Must run BEFORE openDb so we never touch a DB we can't safely migrate.
// NOTE: this is also the rollback-into-older-migration tripwire — if a forward
// update added migrations and the user then runs `supermux rollback`, the older
// binary lands here and exits. Recovery is a forward `supermux update`, not another rollback.
{
  const stampCheck = checkSchemaStamp(STATE_DIR, MIGRATIONS.length)
  if (!stampCheck.ok) {
    log.error("schema_downgrade_refused", {
      stamp: stampCheck.stamp,
      supported: MIGRATIONS.length,
      hint: `This binary is OLDER than the schema the on-disk state was migrated to (stamp=${stampCheck.stamp} > supported=${MIGRATIONS.length}). An older binary cannot safely run against forward-migrated state. Recover by installing a build at least as new as the one that wrote this state (e.g. \`supermux update\`). NOTE: \`supermux rollback\` will NOT help here — it selects an even older binary.`,
    })
    process.exit(1)
  }
}

// DB creation BEFORE registry
const dbPath = join(STATE_DIR, "db.sqlite3")
// Load-time tracing (card #54): off unless MUX_PERF=1 or `bun scripts/perf-timeline.ts on`.
const perfLog = new PerfLog({ dir: join(STATE_DIR, "perf"), envEnabled: process.env.MUX_PERF === "1" })
// Card #75: a session start's trace (StartTraces), and the core's own launch marks (keeper, initialize,
// first frames) joined to it by session id. While tracing is off begin() hands out no trace, so no
// session is ever bound and every mark is a no-op.
startTraces.setLog(perfLog)
setPerfMarkSink((sessionId, event, fields) => startTraces.markSession(sessionId, event, fields, true))
let db: ReturnType<typeof openDb>
try {
  // A lock still held after a crash (a credential helper, `supermux connect`, WAL recovery) is waited out, not fatal:
  // under systemd or launchd an exit here would be a restart loop.
  db = initStorage(() => {
    const opened = openDb(dbPath)
    try {
      runMigrations(opened, MIGRATIONS)
    } catch (err) {
      opened.close()
      throw err
    }
    return opened
  }, {
    onRetry: (attempt, waitMs, err) => log.warn("storage_locked_retry", { dbPath, attempt, wait_ms: waitMs, holders: proc.holders(dbPath), err: String((err as Error)?.message ?? err) }),
  })
  writeSchemaStamp(STATE_DIR, MIGRATIONS.length)
} catch (err: any) {
  log.error("storage_init_failed", { dbPath, err: err?.message ?? String(err), holders: proc.holders(dbPath) })
  process.exit(1)
}

const registry = new Registry(db)
// Agent preambles come from the session row, for every provider (spec §5.1).
setSessionRoleLookup((id) => registry.sessions.getById(id)?.role)
// Repair any session that has no workspace before anything reads the tables.
// A heal logs at warn — it means a crash between the session insert and the
// workspace insert, not a normal path. Called once at startup, never from the
// Registry constructor.
// Persistent projects (spec 2026-09-21). Membership is computed from paths on
// every read; only registration and the catalog mutations write.
const projectService = new ProjectService(registry.projects, {
  home: home(),
  managedWorktreesRoot: worktreesRoot(),
  images: new ProjectImages(join(STATE_DIR, "project-images")),
})
registry.healWorkspaces((w) => {
  // An internal session (e.g. an rpc-worker) still gets its workspace healed —
  // that's a normal, hidden shape — but must never gain a project: its
  // workspace is filtered out of every user-facing listing (listWorkspaces
  // below), so a project for it would be an invisible/empty group.
  if (w.internal) return
  try { projectService.ensureLocation(w) }
  catch (err) { log.error("project_register_failed", { workdir: w.workdir, err: String(err) }) }
})
// After the heal, so healed rows are registered even if the heal callback failed.
// Registers every location left unknown by legacy creation paths (and the first-run
// backfill). Normal reads never reconcile.
try {
  const created = projectService.reconcile(registry.db)
  if (created.length) log.info("projects_reconciled", { created: created.length })
} catch (err) {
  log.error("projects_reconcile_failed", { err: String(err) })
}
const reviewStore = new ReviewStore(db)
// #122 phase 4: a Browser tab's comments, answered by agents through their mux tools.
const browserCommentStore = new BrowserCommentStore(db)
const walkthroughStore = new WalkthroughStore(db)
const settings = new SettingsStore(db)
// #163: what may notify the person, per account (the same on every device). Every push and the overlay's bubble go
// through decidePush with it; presence and internal workers are checked before.
const notificationPrefs = new NotificationPrefsStore(db)
const sessionPushSource = (id: string): PushSource => ({ kind: "session", id, agent: registry.get(id)?.role === "personal_assistant" })
const pushVerdict = (source: PushSource, trigger: PushTrigger, needsYou = false) => decidePush(notificationPrefs.get(OWNER), source, trigger, needsYou)
// An older path muted or unmuted a session: muted is that session's Off; unmuting clears an Off (and only an Off).
registry.onMuted = (id, muted) => {
  const cur = notificationPrefs.get(OWNER).overrides.session[id]
  if (muted && cur !== "off") notificationPrefs.setItem(OWNER, "session", id, "off", '{"kind":"supermux","via":"mute"}')
  else if (!muted && cur === "off") notificationPrefs.setItem(OWNER, "session", id, null, '{"kind":"supermux","via":"mute"}')
  else return
  webChannel?.broadcastToAll({ type: "notification_prefs", prefs: notificationPrefs.get(OWNER) })
}

// Anonymous product telemetry (TELEMETRY.md). On by default; DO_NOT_TRACK=1, MUX_TELEMETRY=0 or the
// in-app toggle turn it off. Dev builds send too, tagged env:"dev"; test brokers never send. Created this early because
// adapters wired during boot resume record turns.
const telemetryState = () =>
  resolveTelemetry(settings.get(SETTINGS_KEY_TELEMETRY), process.env, { buildVersion: BUILD_VERSION, testBroker: IS_TEST_BROKER })
// sessionId → when the user's message was handed to the agent (turn.completed durationMs).
const turnStartedAt = new Map<string, number>()
// sessionId → a Stop was requested during this turn, so its end is reported as "interrupted".
const turnInterrupted = new Set<string>()
// sessionId → last turn time, for broker.heartbeat's activeSessions24h.
const lastTurnAt = new Map<string, number>()
// Telegram/WhatsApp have no /ws connect; their first message after boot counts as the connection.
const chatSurfacesSeen = new Set<string>()
const telemetry = new TelemetryService({
  db,
  settings,
  url: process.env.MUX_TELEMETRY_URL ?? "https://telemetry.supermux.dev/v1/batch",
  isEnabled: () => telemetryState().enabled,
  common: { version: BUILD_VERSION, commit: BUILD_COMMIT, installMode: detectUpdateMode(), env: telemetryEnv(BUILD_VERSION, process.env.MUX_TELEMETRY_ENV), os: host.os(), arch: process.arch },
  heartbeat: () => {
    const since = Date.now() - 24 * 3600 * 1000
    return { ...brokerTelemetryProps(), activeSessions24h: [...lastTurnAt.values()].filter((t) => t >= since).length }
  },
})
if (!telemetryState().enabled) telemetry.onDisabled()

function brokerTelemetryProps() {
  const internal = internalSessionIds()
  return {
    sessionCount: registry.listVisible().length,
    workspaceCount: registry.workspaces.list().filter((w) => isVisibleWorkspace(w, internal)).length,
    agentsInstalled: detectAgentStatuses().filter((a) => a.installed).map((a) => a.kind as AgentKind),
    channels: { web: !!webChannel, telegram: !!telegram, whatsapp: !!whatsapp },
  }
}

/** The surface a user message came from; undefined for broker-originated deliveries. */
function telemetrySurface(meta: any): string | undefined {
  const chat = typeof meta?.chat_id === "string" ? meta.chat_id : ""
  if (chat === "web" || chat.startsWith("web:")) return typeof meta?.user === "string" ? webChannel?.surfaceForDevice(meta.user) ?? "unknown" : "unknown"
  if (chat.startsWith("telegram:")) return "telegram"
  if (chat.startsWith("whatsapp:")) return "whatsapp"
  return undefined
}

function sessionTelemetryProps(s: { agent: AgentKind; model?: string; reasoningLevel?: string; fastMode?: boolean }) {
  return {
    agent: s.agent,
    model: telemetryModel(s.agent, s.model, lookupModels),
    effort: telemetryEffort(sessionEffort(s)),
    fast: sessionFast(s),
  }
}

/** Record turn.requested and start the turn's clock. Returns the session id, or undefined when not counted. */
function openTelemetryTurn(sessionId: string, meta: any): string | undefined {
  const surface = telemetrySurface(meta)
  const s = registry.get(sessionId)
  if (!surface || !s || s.internal) return undefined
  if ((surface === "telegram" || surface === "whatsapp") && !chatSurfacesSeen.has(surface)) {
    chatSurfacesSeen.add(surface)
    telemetry.record("client.connected", { surface })
  }
  turnStartedAt.set(s.id, Date.now())
  turnInterrupted.delete(s.id)
  lastTurnAt.set(s.id, Date.now())
  telemetry.record("turn.requested", { agent: s.agent, ...(surface !== "unknown" ? { surface } : {}) })
  return s.id
}

/** One turn.completed per user turn: only a turn the broker saw start is reported. */
function recordTurnCompleted(sessionId: string, status: "completed" | "error"): void {
  const started = turnStartedAt.get(sessionId)
  if (started === undefined) return
  turnStartedAt.delete(sessionId)
  const interrupted = turnInterrupted.delete(sessionId)
  const s = registry.get(sessionId)
  if (!s || s.internal) return
  telemetry.record("turn.completed", {
    ...sessionTelemetryProps(s),
    status: interrupted ? "interrupted" : status,
    durationMs: Date.now() - started,
  })
}

async function withModelSwitchTelemetry<T extends { ok: boolean }>(sessionId: string, run: () => Promise<T>): Promise<T> {
  const before = registry.get(sessionId)
  const from = before ? sessionTelemetryProps(before) : undefined
  const r = await run()
  const after = registry.get(sessionId)
  if (r.ok && from && after && !after.internal) {
    const to = sessionTelemetryProps(after)
    if (to.model !== from.model || to.effort !== from.effort) {
      telemetry.record("model.switched", { agent: after.agent, fromModel: from.model, toModel: to.model, fromEffort: from.effort, toEffort: to.effort })
    }
  }
  return r
}

// "Keep this computer awake" while hosting (spec 2026-09-30-desktop-hosting-lifecycle-design): a
// parent-bound inhibitor child, held while the setting is on (released on battery when "Also on
// battery" is off). Default on for a desktop-managed broker; MUX_KEEP_AWAKE=1|0 overrides that.
const keepAwakeLog = makeLogger("core/power/keep-awake")
const keepAwake = new KeepAwake({
  platform: host.os(),
  spawn: spawnInhibitor,
  which: (bin) => bunWhich(bin, process.env.PATH ?? ""),
  onBattery: batteryProbe(host.os()),
  // Linux: a denial at boot (no active session yet) is re-tried once loginctl shows one.
  ...(host.os() === "linux" ? { sessionActive: loginSessionProbe(process.getuid?.()) } : {}),
  log: (event, data) => keepAwakeLog.info(event, data),
}, settings.getKeepAwake(process.env))
keepAwake.start()
// A broker run from its checkout keeps the code it started with, while keepers and sessions load the files on disk: when
// the checkout moves under it, say so (log, /host), never refuse (the keeper-error card). Compiled releases carry their code.
const checkoutWatch = IS_COMPILED ? undefined : createCheckoutWatch({
  readHead: () => gitAsync(join(import.meta.dir, ".."), ["rev-parse", "HEAD"], { timeoutMs: 10_000 }).catch(() => null),
  log: (event, fields) => log.warn(event, fields),
  intervalMs: 60_000,
})
void checkoutWatch?.start()
// Wall-clock gap detection: after a sleep the relay, clients and idle timers are refreshed (below).
const wakeDetector = new WakeDetector({ log: (event, data) => log.info(event, data) })
const credentialHelperPath = join(STATE_DIR, "bin", "mux-credential")
try { installCredentialLauncher(join(STATE_DIR, "bin"), join(import.meta.dir, "..")) }
catch (err) { log.error("forge_credential_launcher_failed", { err: String(err) }) }
// #156: the `supermux` CLI agents run from their shell (session-cli-env.ts puts this bin dir first on their PATH).
try { installSupermuxLauncher(join(STATE_DIR, "bin"), join(import.meta.dir, "..")) }
catch (err) { log.error("supermux_launcher_failed", { err: String(err) }) }
// #156: which sessions know the CLI (launched with it, or told once), and whether moved MCP tools are still used.
bindCliAdoption(new CliAdoption(join(STATE_DIR, "cli-adoption.json")))
const forgeStore = new ForgeStore(db)
const forgeService = new ForgeService(forgeStore, {
  projectsRoot: join(STATE_DIR, "projects"),
  sshRoot: join(STATE_DIR, "ssh"),
  credentialHelperPath,
  gitAvailable: () => gitRequirement.ok,
})
// Onboarding-editable config: stored values layer over env over built-in defaults.
// Empty store (every existing install) ⇒ resolves exactly to the old env reads.
const appConfigEnv = {
  MUX_TELEGRAM_BOT_TOKEN: process.env.MUX_TELEGRAM_BOT_TOKEN,
  MUX_WEB_PUBLIC_URL: process.env.MUX_WEB_PUBLIC_URL,
  MUX_WEB_PORT: process.env.MUX_WEB_PORT,
  MUX_WHATSAPP_GOWA_URL: process.env.MUX_WHATSAPP_GOWA_URL,
  MUX_WHATSAPP_GOWA_BASIC_AUTH: process.env.MUX_WHATSAPP_GOWA_BASIC_AUTH,
  MUX_WHATSAPP_GOWA_DEVICE_ID: process.env.MUX_WHATSAPP_GOWA_DEVICE_ID,
  MUX_WHATSAPP_WEBHOOK_PORT: process.env.MUX_WHATSAPP_WEBHOOK_PORT,
  MUX_WHATSAPP_WEBHOOK_SECRET: process.env.MUX_WHATSAPP_WEBHOOK_SECRET,
}
const appConfig = settings.getAppConfig(appConfigEnv)
// C3b: how agents get the broker's own tools (mux-shim / mux-rpc): "external" (the shim process
// over the session socket, C3a) or "host" (a host MCP server in this process, through the core's
// bridge). Setting `muxShim` → env MUX_SHIM → "external"; fixed for this process.
setMuxShimMode(resolveMuxShimMode(settings.get(SETTINGS_KEY_MUX_SHIM), process.env.MUX_SHIM))
log.info("mux_shim_mode", { mode: muxShimMode() })
// "host": the broker's own ~/.claude.json entries go, once, before any Claude launch (only when
// they are this broker's shim spawn spec; see trust.ts). "external": they are repaired to point at
// this broker's shim.
if (muxShimMode() === "host") removeBrokerShimEntries()
else ensureBrokerShimEntries()
// Inject stored agent credentials into the broker env (non-clobbering) so every
// spawn path inherits them: claude's `bash -lc` pane inherits process.env; codex
// reads OPENAI_API_KEY; cursor reads CURSOR_API_KEY. Empty store ⇒ sets nothing
// ⇒ existing-install behavior unchanged.
const appliedCreds = hydrateCredentialEnv(appConfig, process.env)
if (appliedCreds.length) log.info("credentials_hydrated", { vars: appliedCreds })
// Stored-credential oracle shared by agent-status detection and the
// LoginManager: a key the user saved in supermux settings counts as logged in.
// STORED SETTINGS ONLY — the darwin Keychain probe and the credential-file
// probe live in `agents/claude/auth.ts`, which detectAgent's CRED_PROBE calls
// for claude; folding the Keychain in here would probe it twice per detect
// and mislabel the auth mode as "stored_credential".
const agentHasCredential = (kind: AgentKind): boolean =>
  hasStoredCredential(kind, settings.getAppConfig(appConfigEnv))

// ── Accounts (slice A3a): one registry under STATE_DIR/accounts, shared by every agent's Core host.
// No account added ⇒ every session runs on its agent's system account (the CLI's own login plus
// the global credential env above), exactly as before.
const accountsSettings = () => parseAccountsSettings(settings.get(SETTINGS_KEY_ACCOUNTS))
setAccountsAutoSwitchSource(() => accountsSettings().autoSwitch)
const brokerAccounts = new BrokerAccounts({
  ...sharedAccounts(),
  coreFor: (agent: AccountAgent) => {
    if (agent === "claude") return getClaudeCoreHost().core
    if (agent === "codex") return getCodexCoreHost().core
    if (agent === "cursor") return getCursorCoreHost().core
    if (agent === "grok") return getGrokCoreHost().core
    if (agent === "antigravity") return getAntigravityCoreHost().core
    return getOpenCodeCoreHost().core
  },
  broadcast: (frame) => webChannel?.broadcastToAll(frame),
  // A new account may be the only working login: retry discovery for agents whose picker is empty.
  onChanged: () => {
    for (const kind of Object.keys(modelDiscoverers) as AgentKind[]) {
      if (lookupModels(kind).length === 0) void refreshAgentModels(kind)
    }
  },
  // Auto (decision #18) picks by fresh usage: the agent's system login and added accounts, where stale.
  refreshUsage: async (agent) => { if (isUsageProvider(agent)) await getUsageStore().refreshAgent(agent) },
  // Card #106: a removal first moves the account's sessions; an archived one just takes the account for its unarchive.
  sessionsOn: (account) => registry.sessions.onAccount(account),
  rehome: async (sessionId, account) => {
    if (registry.sessions.getById(sessionId)?.status === "archived") registry.sessions.setAccount(sessionId, isSystemAccount(account) ? null : account)
    else await setSessionAccount(sessionId, account)
  },
  // #92: a wait for a removed account's reset is dropped (or re-targeted) with it.
  onRemoved: (account) => { limitWaits.dropAccount(account) },
})
// Provider usage reaches the account policy (decision #18): Auto and the limit switch pick by it. It merges
// once the saved windows are loaded (a fetch can land first at boot). A provider that refused the login
// (an expired Cursor sign-in) marks the account unavailable; a fetch that works again clears that mark.
getUsageStore().on("fetched", (e: UsageFetched) => {
  void recordFetched(sharedAccounts().usage, e)
    .then((changed) => { if (changed) brokerAccounts.notifyChanged() })
    .catch((err) => log.warn("provider_usage_record_failed", { provider: e.provider, account: e.account, err: String(err) }))
})
getUsageStore().on("failed", (e: UsageFailed) => {
  void recordFailed(sharedAccounts().usage, e)
    .then((changed) => { if (changed) brokerAccounts.notifyChanged() })
    .catch((err) => log.warn("provider_usage_record_failed", { provider: e.provider, account: e.account, err: String(err) }))
})
// Agent statuses read the marks synchronously (detectAgentStatuses): have them in memory from boot.
void sharedAccounts().usage.load()
// A session that opened onto a login its agent refused (Cursor's expired sign-in) marks the account there.
setAccountsChangedListener(() => brokerAccounts.notifyChanged())
// The stored agent credentials become selectable token/api_key accounts, once. Sessions that pick
// no account keep the global env injection (hydrateCredentialEnv), so nothing changes for them.
void (async () => {
  if (!accountsSettings().settingsMigrated) {
    try {
      const created = await migrateSettingsCredentials(sharedAccounts().registry, appConfig)
      settings.set(SETTINGS_KEY_ACCOUNTS, { ...accountsSettings(), settingsMigrated: true })
      if (created.length) log.info("accounts_settings_migrated", { ids: created })
    } catch (err) { log.warn("accounts_settings_migration_failed", { err: String(err) }) }
  }
  await brokerAccounts.refreshLabels()
})()
/**
 * The agent's own login just succeeded (Settings ▸ Providers): an expired sign-in's mark goes at once, since
 * Settings reads the statuses again right after, and the usage is read again with the new login.
 */
async function signedInAgain(kind: AgentKind): Promise<void> {
  const { usage } = sharedAccounts()
  await usage.load()
  if (clearSignInMark(usage, `${kind}:system`)) brokerAccounts.notifyChanged()
  if (isUsageProvider(kind)) await getUsageStore().refresh([kind], { force: true })
}
/** `account` + `accountLabel` on every session frame (system account when none is set). */
function sessionAccountFields(s: { agent?: string; account?: string | null }): { account: string; accountLabel: string } {
  const account = s.account || `${s.agent ?? "claude"}:system`
  return { account, accountLabel: brokerAccounts.label(account) }
}
/** Every agent kind's install/auth status — GET /agents/status and the /agents/models catalog. A login
 *  its provider refused reads as signed out (`signInExpired`), whatever credential file is still on disk. */
const detectAgentStatuses = () => applySignInExpiry(detectAllAgents(
  { hasBinary, resolveBinary: (bin: string) => resolveCommand([bin], process.env, host.os()), fileExists: existsSync, hasCredential: agentHasCredential },
  {
    home: home(), ...dirs.baseDirs(), platform: host.os(),
    env: process.env,
  },
), (kind) => systemSignInExpired(sharedAccounts().usage, kind))
/** Throws [AgentNotInstalledError] when [kind]'s CLI is not on PATH. Every agent spawn calls it. */
function assertAgentInstalled(kind: AgentKind): void {
  const probes = { hasBinary, resolveBinary: (bin: string) => resolveCommand([bin], process.env, host.os()), fileExists: existsSync }
  if (!detectAgent(kind, probes, { home: home() }).installed) throw new AgentNotInstalledError(kind)
}
const TG_TOKEN = appConfig.telegramBotToken || undefined
const hasTelegram = !!TG_TOKEN
// First-boot seed: curator config comes from env once, then the DB is the source
// of truth (edited from the settings page).
if (!settings.has(SETTINGS_KEY_CURATOR)) {
  settings.setCurator(
    parseCuratorConfig({
      enabled: process.env.MUX_CURATOR_ENABLED === "1",
      hour: process.env.MUX_CURATOR_HOUR ? Number(process.env.MUX_CURATOR_HOUR) : undefined,
      chatId: process.env.MUX_CURATOR_CHAT_ID,
    }),
  )
}
// Curator scheduler + run-now are built later (they need spawn/registry helpers),
// but the web settings routes (constructed earlier) reference them at request
// time via these holders.
let curatorScheduler: CuratorScheduler | undefined
let runCuratorNow: () => Promise<void> = async () => {}

// registry.json one-time migration
const REGISTRY_FILE = join(STATE_DIR, "registry.json")
if (existsSync(REGISTRY_FILE)) {
  try {
    const raw = JSON.parse(readFileSync(REGISTRY_FILE, "utf8"))
    for (const s of raw.sessions ?? []) {
      if (!s.agent) s.agent = "claude"
      try {
        registry.register({
          name: s.name,
          agent: s.agent,
          workdir: s.workdir,
          tmux_target: s.tmux_target ?? `${process.env.MUX_TMUX_SESSION ?? "mux"}:${s.name}`,
          pid: s.pid ?? 0,
          model: s.model,
          can_orchestrate: s.can_orchestrate,
          role: s.role ?? "worker",
          is_default: s.is_default ?? false,
          agent_session_id: s.agent_session_id,
          agent_home: s.agent_home,
        })
      } catch (err: any) {
        log.warn("registry_import_session_failed", { name: s.name, err: String(err) })
      }
    }
    // Import chat routing
    const chats = raw.chats ?? {}
    for (const [chat_id, state] of Object.entries(chats)) {
      const cs = state as { active?: string; history?: string[] }
      // Migrate legacy un-namespaced chat_ids
      const normalizedChatId = /^-?\d+$/.test(chat_id) ? `telegram:${chat_id}` : chat_id
      if (cs.active) {
        try {
          registry.setActive(normalizedChatId, cs.active)
        } catch (err: any) {
          log.warn("registry_import_chat_failed", { chat_id, active: cs.active, err: String(err) })
        }
      }
    }
    unlinkSync(REGISTRY_FILE)
    log.info("registry_json_imported_and_deleted")
  } catch (err: any) {
    log.warn("registry_json_import_failed", { err: String(err) })
  }
}

const filesDir = join(STATE_DIR, "files")
const fileStore = new FileStore(db, filesDir)
const htmlPages = new FsHtmlPageStore(HTML_DIR)
const messageLog = new MessageStore(db, fileStore)
const searchStore = new SearchStore(db, MUX_HOME)
try {
  searchStore.rebuildKnowledge()
  searchStore.rebuildSessions()
} catch (err: any) {
  log.warn("search_index_rebuild_failed", { err: err?.message ?? String(err) })
}
// Keep find_sessions fresh: index each new broker message as it lands.
messageLog.on("append", (sessionId: string, entry: any) => {
  try { searchStore.indexMessage(sessionId, entry.ts, entry.text ?? "") } catch { /* index is rebuildable */ }
})
const activityStore = new ActivityStore()
const agentStateStore = new AgentStateStore()
// Card #92: a session whose every account is out waits for the first reset, then carries on by itself.
// Saved under the accounts directory; loaded once the broker is up (end of boot).
const limitWaits = new LimitWaits({
  file: join(sharedAccounts().registry.directory, "limit-waits.json"),
  now: () => Date.now(),
  setTimer: (fn, ms) => setTimeout(fn, ms),
  clearTimer: (timer) => clearTimeout(timer as ReturnType<typeof setTimeout>),
  enabled: () => accountsSettings().autoResume,
  changed: (sessionId, wait) => webChannel?.broadcastToAll({ type: "limit_wait", session: sessionId, wait: limitWaitFields(wait) }),
  onError: (sessionId, err) => log.warn("limit_wait_failed", { session: sessionId, err: String(err) }),
  resume: (wait, how) => resumeAfterLimit(wait, {
    exists: (id) => !!registry.get(id),
    busy: (id) => { const phase = agentStateStore.get(id).phase; return phase === "thinking" || phase === "running" },
    account: (id) => { const s = registry.get(id); return s?.account || `${s?.agent ?? "claude"}:system` },
    registered: async (account) => isSystemAccount(account) || !!(await brokerAccounts.get(account)),
    switchAccount: async (id, account) => {
      // A live session reopens on it; a sleeping one wakes on it.
      if (runtimes.get(id)?.adapter) await setSessionAccount(id, account)
      else applySessionAccount(id, account)
    },
    label: (account) => brokerAccounts.label(account),
    notify: (id, text) => notifySession(id, text),
    deliver: async (id, text) => {
      const sent = await deliverToSession(id, text, { channel: "web", chat_id: "web", message_id: `limit-reset-${Date.now()}` })
      if (sent.handed) await sent.turn
    },
  }, how),
})
/** A session's wait as clients see it (null: none). */
function limitWaitFields(wait: LimitWait | undefined) {
  return wait ? { resumeAt: wait.resumeAt, resetsAt: wait.resetsAt ?? null, account: wait.account, accountLabel: brokerAccounts.label(wait.account) } : null
}
const bgTaskStore = new BackgroundTaskStore()
// Survives broker restarts: subagent cards (views + each subagent's conversation) come back.
const subagentStore = new SubagentStore({ file: join(STATE_DIR, "subagents.json") })
subagentStore.load()
// The conversation rows go back into the activity timeline so the cards render them again.
for (const sessionId of subagentStore.sessionIds()) {
  for (const row of subagentStore.messages(sessionId)) activityStore.append(sessionId, { ...row })
}
// Councils (spec §5, §6): a member's membership is recorded before it starts.
const councilStore = new CouncilStore(db)
/** "Opus 5.5": a model's display name from the catalog, else its id. */
const modelLabel = (agent: AgentKind, model: string | undefined): string | undefined =>
  model ? (lookupModels(agent).find((m) => m.id === model)?.displayName ?? model) : undefined
// Delegated children (spec §3): their cards in the parent's subagent list, and the notices.
const delegatedChildren = new DelegatedChildren({
  session: (id) => registry.sessions.getById(id),
  isLive: (id) => !!registry.get(id),
  subagents: subagentStore,
  lastReply: (id) => messageLog.lastReply(id),
  describe: (child) => {
    const model = modelLabel(child.agent, child.model)
    return model ? `${agentDisplayName(child.agent)} · ${model}` : agentDisplayName(child.agent)
  },
  notify: (sessionId, text) => {
    try { inboxDelivery!.send(SUPERMUX_SENDER, [sessionId], text, "queue") }
    catch (err) { log.warn("delegate_notice_failed", { session: sessionId, err: String(err) }) }
  },
  isCouncilMember: (id) => !!councilStore.membership(id),
})
// Councils (spec §5): reports, rounds, forwards, notices, and the caller's council card.
const councils = new Council({
  store: councilStore,
  session: (id) => registry.sessions.getById(id),
  isLive: (id) => !!registry.get(id),
  label: (s) => modelLabel(s.agent, s.model) ?? agentDisplayName(s.agent),
  send: (from, to, text, tag) => {
    try { inboxDelivery!.send(from, [to], text, "queue", tag) }
    catch (err) { log.warn("council_send_failed", { to, err: String(err) }) }
  },
  notify: (to, text) => {
    try { inboxDelivery!.send(SUPERMUX_SENDER, [to], text, "queue") }
    catch (err) { log.warn("council_notice_failed", { to, err: String(err) }) }
  },
  lastReply: (id) => messageLog.lastReply(id),
  kill: (id): Promise<void> => sessionManager.killAndArchive(id, { endedBy: "parent" }),
  // A member holds its caller's settle only while it really works (decision #21).
  busy: (id: string): boolean => turnRunning(id) || !!inboxDelivery?.pending(id) || corePendingInput(id) > 0,
  changed: (caller, view) => {
    webChannel?.broadcastToAll({ type: "council_update", session: caller, council: view })
    // A report or round moves whether a delegated caller still waits on its council (decision #21).
    childSettle.changed(caller)
  },
})
// A delegated child or council member that goes quiet without reporting (decision #21): nudged once, then
// its parent (or the council's caller) is told once.
const parentOfChild = (id: string): string | undefined =>
  councilStore.membership(id) ? undefined : registry.sessions.getById(id)?.parent_session_id ?? undefined
/** Where a session's tasks come from: a child's parent, a member's council (its question and rounds). */
function settleSource(id: string): SettleSource | undefined {
  const membership = councilStore.membership(id)
  // Only members of an open council are watched: an ended one is never touched again (design 2026-10-31 §4).
  if (membership) return councils.watched(id) ? { kind: "member", from: membership.councilId } : undefined
  const parent = parentOfChild(id)
  return parent ? { kind: "child", from: parent } : undefined
}
/** Who hears about it: a child's parent, a member's council caller. */
function settleListener(id: string): string | undefined {
  const membership = councilStore.membership(id)
  return membership ? councilStore.get(membership.councilId)?.callerSessionId : parentOfChild(id)
}
/**
 * Re-check a session and the session that created it: a member's or child's turn and input move whether
 * its caller still waits on it (decision #21).
 */
function settleChanged(id: string): void {
  childSettle.changed(id)
  const parent = registry.sessions.getById(id)?.parent_session_id
  if (parent) childSettle.changed(parent)
}
/** Input queued in the session's core adapter (0 for none). */
function corePendingInput(id: string): number {
  const adapter: AgentAdapter | undefined = sessionManager.adapterFor(id)
  return adapter instanceof CoreAdapter ? adapter.pendingInput() : 0
}
/** A turn of the session runs (its agent state, or its core adapter's own turn). */
function turnRunning(id: string): boolean {
  const phase = agentStateStore.get(id).phase
  const adapter = sessionManager.adapterFor(id)
  return phase === "thinking" || phase === "running" || (adapter instanceof CoreAdapter && adapter.turnIsRunning())
}
/**
 * Work a session waits on: its background subagents and tasks, its own delegated children still working
 * (their card runs, or their turn does), and a council it called still waiting on a member's report.
 * Without it a child waiting on its own children counts as settled (decision #21).
 */
function waitsOnOthers(id: string): boolean {
  if (bgOpenCount(id) > 0 || councils.waiting(id)) return true
  return registry.childrenOf(id).some((kid) =>
    !councilStore.membership(kid.id) && (subagentStore.find(id, kid.id)?.status === "running" || turnRunning(kid.id)))
}
const childSettle = new ChildSettle({
  source: settleSource,
  inputs: (id) => {
    const listener = settleListener(id)
    // An archived child or member has its own notices; a message to an archived parent or caller would restore it.
    if (!listener || !registry.get(id) || !registry.get(listener)) return undefined
    const adapter = sessionManager.adapterFor(id)
    const core = adapter instanceof CoreAdapter ? adapter : undefined
    return {
      alive: !!adapter && agentStateStore.get(id).phase !== "dead" && (adapter.isAlive?.() ?? true),
      asleep: registry.get(id)?.status === "suspended",
      running: turnRunning(id),
      queuedInput: !!inboxDelivery?.pending(id) || (core?.pendingInput() ?? 0) > 0,
      backgroundWork: waitsOnOthers(id),
      pendingRequest: (adapter?.openRequests?.() ?? []).length > 0,
    }
  },
  nudge: (childId) => {
    if (councilStore.membership(childId)) return councils.nudgeMember(childId)
    const parent = registry.sessions.getById(parentOfChild(childId) ?? "")
    if (!parent) return
    try { inboxDelivery!.send(SUPERMUX_SENDER, [childId], nudgeText(parent), "queue") }
    catch (err) { log.warn("delegate_nudge_failed", { session: childId, err: String(err) }) }
  },
  notify: (childId) => {
    if (councilStore.membership(childId)) return councils.memberQuiet(childId)
    const child = registry.sessions.getById(childId)
    const parentId = parentOfChild(childId)
    if (!child || !parentId) return
    try { inboxDelivery!.send(SUPERMUX_SENDER, [parentId], quietText(child, messageLog.lastReply(childId)), "queue") }
    catch (err) { log.warn("delegate_quiet_notice_failed", { session: parentId, err: String(err) }) }
  },
  timer: { set: (fn, ms) => setTimeout(fn, ms), clear: (t) => clearTimeout(t as ReturnType<typeof setTimeout>) },
})
/** "Waiting · N background": open background tasks plus background subagents still running. */
function bgOpenCount(sessionId: string): number {
  return bgTaskStore.openCount(sessionId) + subagentStore.backgroundRunning(sessionId)
}

function resolveGitDirs(workdir: string): { gitDir: string; commonDir: string } | null {
  try {
    const gitDir = runSyncOrThrow("git", ["rev-parse", "--absolute-git-dir"], { cwd: workdir, timeoutMs: 10_000 })
    const raw = runSyncOrThrow("git", ["rev-parse", "--git-common-dir"], { cwd: workdir, timeoutMs: 10_000 })
    return { gitDir, commonDir: isAbsolute(raw) ? raw : resolve(workdir, raw) }
  } catch { return null }
}

const gitStatusService = new GitStatusService({
  compute: (s) => computeLiteStatus(s),
  resolveGitDirs: (s) => resolveGitDirs(s.workdir),
  watch: (dir, onEvent) => watchDir(dir, () => onEvent()),
  onChange: (id, git) => webChannel?.broadcastToAll({ type: "session_git", session: id, git }),
  schedule: (fn, ms) => setTimeout(fn, ms),
  cancel: (h) => clearTimeout(h as ReturnType<typeof setTimeout>),
  debounceMs: 400,
})

function gitServiceSessions(): ServiceSession[] {
  return registry.listVisible().map((s) => ({
    id: s.id, workdir: s.workdir,
    repo_root: s.repo_root, base_branch: s.base_branch, session_branch: s.session_branch,
    // base_commits is a { repoRelPath -> HEAD-at-creation } map; a worktree session is single-repo,
    // so its base commit is the sole value. Used for the `touched` (pristine-vs-did-work) flag.
    base_commit: s.base_commits ? Object.values(s.base_commits)[0] ?? null : null,
  }))
}

function ensureClaudeTailer(_sessionUuid: string, _name: string, _workdir: string, _seekToEnd = false): void {}

function stopClaudeTailer(sessionUuid: string): void {
  activityStore.clear(sessionUuid)
  bgTaskStore.clear(sessionUuid)
  subagentStore.clear(sessionUuid)
}

const answeredBy = new AnsweredBy()
const modelCache = new ModelCache()
/** Model lists an agent reported at a session start (#102: Cursor's ACP options), kept across restarts. */
const learnedModels = new LearnedModels(join(STATE_DIR, "learned-models"))

/**
 * The added (non-system) accounts of `agent` as launch envs for model discovery: ones the API has
 * not refused first, then the refused ones, each in Settings order. Materialized lazily, so a
 * working system login never touches the vault.
 */
async function accountDiscoveryLaunches(agent: AgentKind): Promise<(() => Promise<DiscoveryLaunch>)[]> {
  const { registry, usage } = sharedAccounts()
  const accounts = (await registry.list(agent))
    .filter((a) => a.method !== "system")
    .sort((a, b) =>
      Number(Boolean(usage.unavailable(a.id))) - Number(Boolean(usage.unavailable(b.id)))
      || a.createdAt.localeCompare(b.createdAt))
  return accounts.map((account) => () => registry.materialize(account))
}

/** Discover with the system login, falling back to each added account of the agent. */
function accountAware(agent: AgentKind, discover: (launch?: DiscoveryLaunch) => Promise<ModelInfo[]>) {
  return () => discoverWithAccounts(discover, () => accountDiscoveryLaunches(agent))
}

const modelDiscoverers: ModelDiscoverers = {
  // #129: Claude's list from Claude Code itself (a live session's initialize, else a control-only claude), the API as
  // the fallback: no credential of ours, so a Mac's Keychain login lists its models without any prompt.
  [AgentKind.Claude]: (opts) => discoverClaude({
    learned: learnedModels,
    installedVersion: () => installedClaudeVersion(),
    force: opts?.force,
    cli: (launch) => discoverClaudeModelsViaCli({ launch }),
    api: (launch) => discoverClaudeModels({ launch }),
    accounts: () => accountDiscoveryLaunches(AgentKind.Claude),
  }),
  [AgentKind.Codex]: accountAware(AgentKind.Codex, (launch) => discoverCodexModels({ launch })),
  [AgentKind.Cursor]: accountAware(AgentKind.Cursor, (launch) => discoverCursorModels({ launch, learned: () => learnedModels.get(AgentKind.Cursor) })),
  [AgentKind.OpenCode]: accountAware(AgentKind.OpenCode, (launch) => discoverOpenCodeModels({ launch })),
  [AgentKind.Grok]: accountAware(AgentKind.Grok, (launch) => discoverGrokModels({ launch })),
  [AgentKind.Antigravity]: accountAware(AgentKind.Antigravity, (launch) => discoverAntigravityModels({ launch })),
}

// The model cache is otherwise frozen at boot. If discovery fails transiently
// at startup (OAuth token not yet refreshed, network not ready), the picker
// would stay empty until the next broker restart. Re-discover every agent on a
// timer to recover, and to pick up newly-installed/updated CLIs (e.g. a new
// Codex model) without a restart. All discoverers are async (Claude over the
// network; the CLI-based ones via non-blocking exec), so polling never stalls
// the event loop.
const MODEL_REFRESH_INTERVAL_MS = 15 * 60_000

// One discovery per agent at a time: the boot or periodic refresh and a GET /models join the same one, so Claude Code
// (Claude's discovery) never runs twice at once. Resolves to whether the agent's cached list changed.
const modelRefreshes = new SharedRefreshes<boolean>()

function discoverAgentModels(agent: AgentKind, force = false): Promise<boolean> {
  const discover = modelDiscoverers[agent]
  if (!discover) return Promise.resolve(false)
  return modelRefreshes.run(agent, () => refreshModelCache(modelCache, { [agent]: discover }, {
    onEmpty: (empty) => log.warn("model_discovery_empty", { agent: empty }),
    force,
  }).then((changed) => changed.length > 0), { fresh: force })
}

/** Every agent's models, announced once for all the lists that changed. */
async function refreshModels(): Promise<void> {
  const agents = Object.keys(modelDiscoverers) as AgentKind[]
  const changed = await Promise.all(agents.map((agent) => discoverAgentModels(agent)))
  const announced = agents.filter((_, i) => changed[i])
  if (announced.length > 0) announceAgentModelsChanged(announced)
}

/**
 * Tell every client its cached GET /agents/models is stale (a model list changed, or an agent was
 * installed). No payload: clients refetch the catalog, so there is one shape to keep in sync.
 */
function announceAgentModelsChanged(agents: AgentKind[]): void {
  log.info("agent_models_changed", { agents })
  webChannel?.broadcastToAll({ type: "agent_models_changed" })
}

/** [force] (a sign-in, a new credential, `supermux session models --refresh`): ask the agent itself again (#201). */
function refreshAgentModels(agent: AgentKind, force = false): Promise<void> {
  return discoverAgentModels(agent, force).then((changed) => {
    if (changed) announceAgentModelsChanged([agent])
  })
}

function lookupModels(agent: AgentKind) {
  return modelCache.get(agent)
}

function sessionEffort(session: { agent: AgentKind; model?: string; reasoningLevel?: string }): string | undefined {
  return resolveSessionEffort(session, lookupModels)
}

let userPrefsStore: UserPrefs | undefined
/** The users' own choices (user_prefs), opened on first use: db is assigned at boot. */
function userPrefs(): UserPrefs {
  return userPrefsStore ??= new UserPrefs(db)
}

/**
 * #161: the effort a new session gets when its door names none: the user's last pick for the agent, fitted to the
 * model; undefined when they never picked one (no --effort, the agent's own default; never the highest level).
 */
function defaultEffort(agent: AgentKind, model: string | undefined): string | undefined {
  const last = lastEffort(userPrefs(), OWNER, agent)
  return last ? clampReasoningLevel(agent, lookupModels(agent), model, last) : undefined
}

/** #161: a person picked [level] for [agent]: it becomes their default, and every client's catalog shows it. */
function effortPicked(agent: AgentKind, level: string): void {
  if (rememberEffort(userPrefs(), OWNER, agent, level)) announceAgentModelsChanged([agent])
}

function sessionFast(session: { agent: AgentKind; model?: string; fastMode?: boolean }): boolean {
  return resolveSessionFast(session, lookupModels)
}

const vapidSubject = process.env.MUX_WEB_VAPID_SUBJECT ?? (() => {
  try {
    const u = new URL(process.env.MUX_WEB_PUBLIC_URL ?? "https://localhost")
    return `mailto:supermux@${u.hostname}`
  } catch { return "mailto:supermux@localhost" }
})()
const vapid = loadOrGenerateVapid(join(STATE_DIR, "push-keys.json"), vapidSubject)
const pushStore = new PushSubscriptionStore(db)
/** #123: a web device's language, as its app said when it subscribed (undefined = English). */
const pushLangOf = (device: string): string | undefined => pushStore.get(device)?.lang
const deviceTokenStore = new DevicePushTokenStore(db)
const relayUrl = process.env.MUX_PUSH_RELAY_URL ?? "https://push.supermux.dev"
const relayClient = createRelayClient({ store: deviceTokenStore, relayUrl })
// #190: a notification seen on one device comes off the others. Every push goes through the ledger, which tags it with
// its key and remembers where it went; a clear reaches the phones as a silent push (iOS: a background one, sent only
// through a relay that has /push/silent), the open apps as a frame, and everything else with its next notification.
const notificationLedger = createNotificationLedger({
  nativePlatform: (device) => deviceTokenStore.get(device)?.platform,
  sendClear: (device, payload, platform) => platform === "ios"
    ? (relayClient.sendSilentToDevice?.(device, payload) ?? Promise.resolve())
    : relayClient.sendToDevice(device, payload),
  broadcast: (frame) => webChannel?.broadcastToAll(frame),
  hostId: () => hostIdentity.hostId,
})
const pushSender = notificationLedger.wrapWeb(createPushSender({ vapid, store: pushStore }))
const nativeSender = notificationLedger.wrapNative(relayClient)
const nativeDevices = () => deviceTokenStore.all().filter((r) => r.routing_token).map((r) => r.device)
const viewingTracker = new ViewingTracker()
log.info("push_ready", { publicKey: vapid.publicKey.slice(0, 16) + "…", subject: vapid.subject })

// hourly GC sweep — orphan attachments (24h) + abandoned in-flight uploads (TTL)
const pendingTtlHours = Number(process.env.MUX_UPLOAD_PENDING_TTL_HOURS ?? 24)
const gcInterval = setInterval(() => {
  fileStore.gcOnce({ graceHours: 24 }).catch((err) => log.error("filestore_gc_failed", { err: err?.message ?? String(err) }))
  fileStore.gcPendingOnce({ ttlHours: pendingTtlHours }).catch((err) => log.error("filestore_gc_pending_failed", { err: err?.message ?? String(err) }))
}, 60 * 60 * 1000)

const TMUX_SESSION = process.env.MUX_TMUX_SESSION ?? "mux"
const sessionBackend = getSessionBackend()
// The addressable persistent runtime target ID for a session, healing a missing ID once via a
// name->id resolve (then persisted), so every kill/interrupt/liveness/consent
// path routes by id — never by window name. Returns null when no live window
// can be found, so callers no-op + log instead of routing by a stale name.
const runtimeTargetIdOf = (s: { id: string; name: string; tmux_window_id?: string }) =>
  ensureWindowId(s, {
    tmuxSession: TMUX_SESSION,
    resolve: (group, name) => sessionBackend.resolve(group, name),
    persist: (id, wid) => registry.sessions.setTmuxWindowId(id, wid),
  })
const replyOwner = new Map<string, string>()              // key: `${chat_id}:${message_id}`
// Where each session's replies go. Written by THE inbound funnel, read by every
// outbound path — the agent never names a destination itself.
const replyTargets = new ReplyTargets()

/** The chat a session's reply goes to: the one it last heard from. */
function resolveReplyTarget(sessionId: string): string | undefined {
  return replyTargets.get(sessionId) ?? lastInboundChatId(messageLog.get(sessionId))
}
// agent-rpc registry. Assigned once below, after spawnSession/killSession/
// deliverInbound (its deps) are all defined; declared here so it's in scope for
// the orchestration dispatch (rpc_resolve / rpc_reject) further up.
let agentRpc: ReturnType<typeof createAgentRpc>

const telegram: TelegramChannel | undefined = hasTelegram
  ? new TelegramChannel({ token: TG_TOKEN!, fileStore })
  : undefined
// The Telegram /command menu (one entry per session). A session start refreshes it in the background
// (card #75); a failure is logged once until a refresh succeeds.
const telegramMenu = menuRefresher(
  async () => { if (telegram) await telegram.refreshMenu(buildMenuEntries(registry), { tr: buildMenuEntries(registry, "tr") }) },
  (err) => log.warn("refresh_telegram_menu_failed", { err }),
)
const WA_GOWA_URL = appConfig.whatsappGowaUrl || undefined
const hasWhatsApp = !!WA_GOWA_URL
const whatsapp: WhatsAppChannel | undefined = hasWhatsApp
  ? new WhatsAppChannel({
      gowaUrl: WA_GOWA_URL!,
      gowaBasicAuth: appConfig.whatsappGowaBasicAuth || undefined,
      gowaDeviceId: appConfig.whatsappGowaDeviceId || undefined,
      webhookPort: Number(appConfig.whatsappWebhookPort) || 3001,
      webhookSecret: appConfig.whatsappWebhookSecret || "secret",
      fileStore,
    })
  : undefined
const channels: Record<string, Channel> = {
  ...(telegram ? { telegram } : {}),
  ...(whatsapp ? { whatsapp } : {}),
}

// Session inboxes (inbox spec §1). Created up front: Antigravity gets it as --add-dir (agy has no
// read-only flag), Claude a read-only --allowedTools Read rule and OpenCode an external_directory
// allow, so it must exist before any session launches.
platformFiles.mkdirPrivate(SESSION_INBOX_DIR)
// Assigned right after the SessionManager below (its deps need the manager); the getInbox port is a lazy thunk.
let inboxDelivery: InboxDelivery | undefined
const inboxStore = new InboxStore(SESSION_INBOX_DIR)

// Card #75: one chain per session, the only place a session's agent is woken (a new session's first
// start, a dozing one's resume, a crashed one's revive) and the queue its messages wait in meanwhile.
// The inbox, the app's and Telegram's messages and the doors that start a session all go through it.
// Its deps are lazy thunks: the SessionManager is constructed just below.
const liveness = {
  session: (id) => registry.sessions.getById(id),
  resumeFromArchive: (id) => sessionManager.resumeFromArchive(id),
  resumeSuspended: (s) => sessionManager.resumeSuspended(s),
  resumeFailure: (id) => sessionManager.resumeFailure(id),
  adapterState: (id) => {
    const adapter = sessionManager.adapterFor(id)
    if (!adapter) return "none"
    return adapter instanceof CoreAdapter && !adapter.isAlive() ? "dead" : "alive"
  },
  resumeAdapter: async (id) => { await sessionManager.adapterFor(id)?.resume() },
  waitDeliverable: (id, ms) => sessionManager.waitDeliverable(id, ms),
  isDeliverable: (id) => sessionManager.isDeliverable(id),
  bootResume: (id) => sessionManager.bootResume(id),
} satisfies LivenessDeps
/** Sessions whose first wake a door (spawn_session, delegate, council, …) waits for: a failure is its caller's to report. */
const doorStarts = new Set<string>()
/** The folders git is checking a session's worktree out into right now (the files pane and terminals wait for them). */
const checkoutsInFlight = new Set<string>()
/** gracefulShutdown has begun (declared here: the session chain reads it). */
let shuttingDown = false
/** #144: a "Compacted" line in words, for an app that predates it. */
function compactionText(c: { status: string; before?: number; after?: number; error?: string }): string {
  const k = (n: number) => (n >= 1000 ? `${Math.round(n / 100) / 10}k`.replace(".0k", "k") : String(n))
  if (c.status === "failed") return `Compaction failed${c.error ? `: ${c.error}` : ""}`
  if (c.status === "cancelled") return "Compaction cancelled"
  return c.before != null && c.after != null ? `Compacted · ${k(c.before)} → ${k(c.after)}` : c.before != null ? `Compacted · was ${k(c.before)}` : "Compacted"
}

/** #146: suggest compacting before a usage-limit wait (and, opted in, do it). */
const compactAdvisor = new CompactAdvisor({
  now: () => Date.now(),
  autoEnabled: () => accountsSettings().compactBeforeWait,
  onAdvice: (id, advice, change) => {
    // Every set/clear is logged, so whether the advice reached a chat can be proven later (#146, 2026-11-16).
    log.info(advice ? "compact_advice_set" : "compact_advice_clear", {
      session: id, account: change.account, usedPct: change.usedPct, threshold: change.threshold, reason: change.reason,
    })
    webChannel?.broadcastToAll({ type: "compact_advice", session: id, advice })
  },
  // The 5-hour meter is the account's: a reading from one chat re-judges the advice shown in every chat on it.
  accountOf: (id) => {
    const s = registry.get(id)
    return s?.agent === "claude" ? sessionAccountFields(s).account : undefined
  },
  sessionsOn: (account) => registry.list().filter((s) => s.agent === "claude" && sessionAccountFields(s).account === account).map((s) => s.id),
  contextOf: (id) => contextUsage.get(id)?.used,
  // Team seats: auto-switch would carry the chat to another seat of the same Anthropic org (cache warm there).
  teammateCanTakeOver: async (id, threshold) => {
    const s = registry.get(id)
    if (!s || s.agent !== "claude" || !accountsSettings().autoSwitch) return false
    return brokerAccounts.sameOrgSeatHasRoom(sessionAccountFields(s).account, threshold)
  },
  compact: (id) => {
    void compactSession(id, undefined, { kind: "supermux" }).then((r) => {
      if (!r.ok) log.warn("auto_compact_refused", { session: id, err: r.error })
      else log.info("auto_compact_before_wait", { session: id })
    })
  },
})

/** #144: a Compact's note and who asked, until its compaction ends (both go on the "Compacted" line). */
const pendingCompacts = new Map<string, { note?: string; actor: CompactionActor }>()

/** #144 Compact: queued like a message; refused for an agent that can't, or a session that isn't running. */
async function compactSession(id: string, note: string | undefined, actor: CompactionActor): Promise<{ ok: true } | { ok: false; status: number; error: string }> {
  const s = registry.get(id)
  if (!s) return { ok: false, status: 404, error: "unknown session" }
  const caps = sessionCapabilities(s.agent)
  if (!caps.compact) return { ok: false, status: 400, error: `${agentDisplayName(s.agent)} can't be asked to compact` }
  const adapter = sessionManager.adapterFor(s.id) as unknown as { compact?: (note?: string) => Promise<void> } | undefined
  if (!adapter?.compact) return { ok: false, status: 409, error: "the agent isn't running" }
  const kept = caps.compactNote ? note?.trim() || undefined : undefined
  pendingCompacts.set(s.id, { ...(kept ? { note: kept } : {}), actor })
  try {
    await adapter.compact(kept)
    return { ok: true }
  } catch (err) {
    pendingCompacts.delete(s.id)
    return { ok: false, status: 409, error: err instanceof Error ? err.message : String(err) }
  }
}

/** Each session's context window, as its agent last reported it (#144). In memory: the next request reports again. */
const contextUsage = new Map<string, { used: number; size: number }>()

const sessionChain = new SessionChain({
  isLive: (id) => isLiveWith(liveness, id),
  ensureLive: (id) => ensureLiveWith(liveness, id),
  // "starting" while a wake is in flight; the session's real state once it is over, and its status
  // (active, or still suspended after a failure) for every client, not only one taking a new snapshot.
  onWaking: (id, waking) => {
    webChannel?.broadcastToAll(agentStateFrame(id))
    if (!waking) broadcastSessionStatus(id)
  },
  putToSleep: async (id) => {
    await sessionManager.putToSleep(id)
    broadcastSessionStatus(id)
  },
  onWakeFailed: (id, err) => {
    const s = registry.sessions.getById(id)
    log.warn("session_wake_failed", { id, name: s?.name, err: err instanceof Error ? err.message : String(err) })
    // A draft is not started from here (its first message in the app does): nothing to say in its chat.
    if (!s || doorStarts.has(id) || isDraftSession(s)) return
    // A start cut short by the broker stopping: the reason is the restart, not what failed under it
    // (git's half-written progress, a keeper that went away).
    void notifySession(id, wakeFailureNotice(s.agent, shuttingDown ? new Error("supermux restarted while it was starting") : err))
  },
})

/** Card #75: a session's lifecycle status (active, suspended) changed: every client hears it. */
function broadcastSessionStatus(id: string): void {
  const status = registry.sessions.getById(id)?.status
  if (status) webChannel?.broadcastToAll({ type: "session_state", session: id, status })
}

/** A session's agent_state frame: "starting" while its chain wakes it, else what the store says. */
function agentStateFrame(id: string, st: AgentState = agentStateStore.get(id)) {
  return toAgentStateFrame(id, st, bgOpenCount(id), sessionChain.wakingSince(id))
}

// The SessionManager component owns per-session runtime state (Move 2). The
// thin aliases below keep existing call sites unchanged while the handlers
// migrate into the component stage by stage.
// Collaborators enter as narrow ports, once, here. Everything declared later in
// this file (terminalManager, displayManager, commandRegistry, the
// socket server, …) is deref'd lazily inside a closure — and webChannel/agentRpc
// are `let`-assigned much later, so their thunks must never capture the value.
const sessionManager = new SessionManager(registry, {
  getWebChannel: () => webChannel,
  getAgentRpc: () => agentRpc,
  getInbox: () => inboxDelivery,
  inbound: {
    // Re-broadcast the session's CURRENT agent_state on a successful hand-off so
    // clients clear their local "Sending…" bubble even when the turn-start
    // UserPromptSubmit hook is dropped (fire-and-forget curl) and the turn emits
    // no other state change. Mutates nothing — it just re-emits the same frame
    // the change-listener would send (keeps delivery a pure reflector).
    onDelivered: (id) => webChannel?.broadcastToAll(agentStateFrame(id)),
    onTarget: (id, chat_id) => replyTargets.note(id, chat_id),
    // Input from its parent (inbox) or the user begins a delegated child's task (decision #21). Fired only
    // for a real hand-over: a deduped retry or a missing adapter starts nothing.
    onAccepted: (id, meta, how) => childSettle.inbound(id, meta?.system_generated === "inbox" ? meta.user_id : undefined, how),
  },
  backend: {
    runtimeTargetIdOf,
    kill: (targetId) => sessionBackend.kill(targetId),
    windowOwner: async (targetId) => {
      const pid = await sessionBackend.livePid(targetId)
      return pid ? paneSessionId(pid) : null
    },
  },
  cleanup: {
    terminals: { killAllForSession: (name) => terminalManager.killAllForSession(name) },
    stopClaudeTailer,
    releaseDraftAttachments: (payload) => releaseDraftAttachmentRefs(payload),

    syncGitStatus: () => gitStatusService.sync(gitServiceSessions()),
    forgetReplyTarget: (id) => replyTargets.forget(id),
    retireWorkspaceIfEmpty: (workspaceId) => archiveWorkspaceIfEmpty(workspaceId),
    cancelWake: (id) => sessionChain.cancel(id),
  },
  children: { archived: (s, how) => { childSettle.forget(s.id); delegatedChildren.archived(s, how); councils.memberArchived(s, how) } },
  councils: {
    isMember: (id) => !!councilStore.membership(id),
    membership: (id) => {
      const m = councilStore.membership(id)
      return m ? { councilId: m.councilId, letter: m.letter } : undefined
    },
  },
  displays: {
    killAllForSession: (name) => displayManager.killAllForSession(name),
    start: (args) => displayManager.start(args),
    get: (id) => displayManager.get(id),
    stop: (id) => displayManager.stop(id),
  },
  agentState: agentStateStore,
  // Archiving clears both: an archived session can neither be "waiting" nor own live subagents.
  bgTasks: { clear: (id: string) => { bgTaskStore.clear(id); subagentStore.clear(id) } },
  commands: {
    remove: (name) => commandRegistry.remove(name),
    refresh: (name) => commandRegistry.refresh(name),
  },
  config: {
    lookupModels,
    refreshModels: (agent) => refreshAgentModels(agent, true),
    agentStatuses: () => detectAgentStatuses().map((s) => ({ kind: s.kind, installed: s.installed, authed: s.authed, usableWithoutAuth: s.capabilities.usableWithoutAuth })),
    modelGates: (agent) => agent === AgentKind.Codex
      ? (getUsageStore().snapshot().codex?.models ?? []).map((m) => ({ id: m.id, available: m.available, availableAtIso: m.availableAtIso }))
      : [],
  },
  register: {
    interruptClaudePane,
    notifyAgentError,
    ensureClaudeTailer,
  },
  outbound: {
    onAssistantMessage,
    getChannel: (name) => channels[name],
    showHtml: (sessionId, args) => showHtml(sessionId, args, {
      workdir: (id) => registry.get(id)?.workdir,
      check: (html) => checkPage(html),
      store: htmlPages,
      post: async (id, card) => {
        const r = await onAssistantMessage(id, { text: "", card })
        return r.ok ? { ok: true } : { ok: false, error: r.error }
      },
      // The broker's own state (tokens, the database) is never a card's source, even from an agent's folder.
      forbidden: [STATE_DIR],
    }),
    telegramApi: telegram ? { token: TG_TOKEN!, getFile: (id: string) => telegram.getFile(id) } : undefined,
  },
  orchestration: {
    // #117: `supermux applet …` from any session's shell.
    appletOp: (sessionId, name, args) => handleAppletOp(appletService, name, args, { sessionId, publicUrl: exposedProxyLinksBaseUrl() }),
    // #79: `supermux room …` — an Agent's rooms; from the operator socket (null), the owner's.
    // #191: `supermux browser …` from any session's shell; the web channel relays it to the device with the tab.
    browserOp: (sessionId, name, args) => webChannel ? webChannel.browser.op(sessionId, name, args ?? {}) : Promise.resolve({ ok: false, error: "the app connection is not running", code: "not_found" }),
    roomOp: (sessionId, name, args) => handleRoomOp(channelsCore, sessionId, name, args, { kind: "owner", user: OWNER, device: "cli" }),
    // spawn_session: the app's create path, so the new session gets its workspace and the full frames.
    spawnSession: async (args) => {
      const trace = startTraces.begin()
      startTraces.mark(trace, "request", { via: "spawn_session", agent: args.agent ?? AgentKind.Claude, model: args.model, worktree: true, firstMessage: false })
      const t0 = performance.now()
      const created = await createSessionWithWorkspace({ workdir: args.workdir, name: args.requestedName, agent: args.agent, model: args.model, reasoningLevel: args.reasoningLevel, perfTrace: trace })
        .catch((err) => {
          startTraces.mark(trace, "failed", { ms: msSince(t0), err: String(err).slice(0, 200) })
          throw err
        })
      startTraces.mark(trace, "created", { ms: msSince(t0), session: created.id, workdir: created.workdir })
      return { name: created.name, session_id: created.id }
    },
    refreshTelegramMenu,
    wsDto: (id) => wsDto(id),
    exposedProxyLinksBaseUrl,
    proxyWsPayload,
    proxyLiveness: {
      getStatus: (domain) => proxyLivenessMonitor.getStatus(domain),
      refresh: () => proxyLivenessMonitor.refresh(),
    },
    postBrokerInbound: (sessionId, text) => postBrokerInbound(sessionId, text),
    createAgentDeps: () => createAgentDeps,
    agentAvatarChanged: (id) => announceAgentAvatar(id),
    delegate: (args) => delegateSession(args),
    council: (args) => councilSession(args),
    councilRound: async (args) => councils.startRound(args.callerId, args.council, args.focus),
    councilAdd: (args) => councilAddMembers(args),
    councilRemove: (args) => councils.remove(args.callerId, args.council, args.letters),
    councilEnd: async (args) => {
      await councils.end(args.council, "caller", { callerId: args.callerId, verdict: args.verdict })
      return { ended: true as const }
    },
    councilReport: async (args) => {
      const report = councils.report(args.memberId, args.text)
      childSettle.reported(args.memberId)
      return report
    },
  },
  stores: { fileStore, messageLog, searchStore, db, reviewStore, walkthroughStore, browserCommentStore },
  resume: {
    bind: (sid) => server.bind(sid),
    ensureSessionWorktree: (s) => ensureSessionWorktree(s),
    sessionEffort: (s) => sessionEffort(s as any),
    sessionFast: (s) => sessionFast(s as any),
    resolveAttachment: (file_id) => resolveAttachmentPath(file_id),
    wireAdapterEvents: (adapter, sid) => wireAdapterEvents(adapter, sid),
    sessionBackend,
    tmuxSession: TMUX_SESSION,
    // A tmux-era Claude pane that survived (reconcileOnStartup adopted its pid), else the session's keeper:
    // every core host keeps its keepers under STATE_DIR/core/<kind>, one directory per broker session id.
    agentRunning: (s) => isPersistentRuntimeSession(s) ? Promise.resolve(isProcessAlive(s.pid)) : keeperAgentRunning(join(STATE_DIR, "core", s.agent), s.id),
    // Claude's crons, /loop and ScheduleWakeup live only in its process ("nothing is written to disk"), so
    // none outlive it; grok saves its scheduled tasks with the session and runs them only while it is open.
    hasScheduledTasks: (s) => s.agent === AgentKind.Grok && !!s.agent_home && !!s.agent_session_id && grokHasScheduledTasks(s.agent_home, s.agent_session_id),
  },
})
inboxDelivery = new InboxDelivery({
  store: inboxStore,
  cursor: new InboxCursorStore(db),
  messageLog,
  ...liveness,
  chain: sessionChain,
  deliver: (id, text, meta) => sessionManager.deliver(id, text, meta),
  agentOf: (id) => registry.sessions.getById(id)?.agent,
  sent: (from, to) => childSettle.sent(from, to),
  changed: (id) => settleChanged(id),
})
// The broker's host MCP servers (mux-shim / mux-rpc, C3b) call the same shared handlers as the
// external shim's socket. Bound in both modes: a record that names the host server can resume
// after a flip back to "external" and still be served while it runs.
bindMuxTools({
  outbound: (sessionId, op) => sessionManager.outbound(sessionId, op),
  orchestration: (sessionId, op) => sessionManager.orchestration(sessionId, op),
  councilMember: (id) => !!councilStore.membership(id),
  choices: () => agentChoices((kind) => lookupModels(kind)),
})
// A delegated child's preamble names the session that created it (spec §3); a council member's, its council (spec §5).
bindCreatedBy((sessionId) => {
  const membership = councilStore.membership(sessionId)
  const council = membership ? councilStore.get(membership.councilId) : undefined
  if (council) return { kind: "council", name: council.name, id: council.id }
  const parentId = registry.sessions.getById(sessionId)?.parent_session_id
  const parent = parentId ? registry.sessions.getById(parentId) : undefined
  return parent ? { name: parent.name, id: parent.id, agent: parent.agent, model: modelLabel(parent.agent, parent.model) } : undefined
})
const runtimes = sessionManager.runtimes

const deleteRuntime = (sessionId: string) => sessionManager.deleteRuntime(sessionId)

// Slash-command discovery: per-session command list (control + agent commands
// tapped from each CLI's native protocol). Broadcast to web on change.

/** Live adapters of one kind — preview commandContext leaves borrow one (a preview probe has no session of its own). */
function adaptersOfKind(kind: AgentKind): unknown[] {
  const out: unknown[] = []
  for (const s of registry.list()) {
    if (((s.agent ?? "claude") as AgentKind) !== kind) continue
    const adapter = runtimes.get(s.id)?.adapter
    if (adapter) out.push(adapter)
  }
  return out
}

// Slash commands come from what each live session's agent reports (card #13): nothing is spawned or
// prompted to learn them. Lists are stored per agent and folder, for restarts and New Session.
// Annotated to cut the top-level inference cycle (sessionManager → commandRegistry → runtimes → sessionManager).
const commandRegistry: CommandRegistry = new CommandRegistry({
  providers: {
    claude: new ClaudeCommandProvider(),
    codex: new CodexCommandProvider(),
    cursor: new CursorCommandProvider(),
    opencode: new OpenCodeCommandProvider(),
    grok: new GrokCommandProvider(),
    antigravity: new AntigravityCommandProvider(),
  },
  store: sqliteCommandStore(db),
  resolveSession: (name) => {
    const s = registry.resolveName(name)
    if (!s) return undefined
    const kind = ((s.agent ?? "claude") as AgentKind)
    return {
      name: s.name,
      id: s.id,
      kind,
      workdir: s.workdir,
      repoRoot: s.repo_root ?? undefined,
      muted: !!s.mute,
      agentContext: agentModules[kind]?.commandContext?.({ sessionName: s.name, sessionId: s.id, adapter: runtimes.get(s.id)?.adapter }),
    }
  },
  // Key the broadcast by session *id* (UUID), not name: the snapshot frame and
  // every frontend lookup (route /s/:id) are keyed by id. Keying this by name
  // wrote to commands[name], which the UI never reads → new sessions sat stuck
  // on "loading agent commands…" until a reconnect resent the (id-keyed)
  // snapshot. See registry.onChange, which hands us the name.
  onChange: (name, commands) => {
    const id = registry.resolveName(name)?.id ?? name
    webChannel?.broadcastToAll({ type: "commands_changed", session: id, commands, resolved: true })
  },
})

const unregisterSession = (id: string) => { limitWaits.cancel(id); return sessionManager.unregister(id) }   // also forgets its reply target

// Resolve an inbound attachment file_id to a local path, for codex/cursor
// sessions. Claude gets attachments via the download_attachment MCP tool; the
// other agents have no such tool, so their adapters resolve the file themselves
// and feed it into the turn (codex: localImage item / path-in-prompt; cursor:
// path-in-prompt). Mirrors the download_attachment op resolution below.
async function resolveAttachmentPath(file_id: string): Promise<string> {
  const r = await resolveDownloadAttachment({
    file_id,
    fileStore,
    telegramApi: telegram ? { token: TG_TOKEN!, getFile: (id: string) => telegram.getFile(id) } : undefined,
    inboxDir: INBOX_DIR,
  })
  return r.path
}

/** What happened to one outbound message. Every producer gets this same answer,
 *  whatever agent it came from — Claude used to learn about a failure while the
 *  stream agents' replies were dropped into a log file. */
export type DispatchResult = { ok: true; delivered: number } | { ok: false; error: string }

async function onAssistantMessage(
  sessionId: string,
  ev: { text: string; reply_to?: string; files?: string[]; format?: "text" | "markdownv2"; keyboard?: string[]; error?: boolean; system?: boolean; stream?: string; card?: HtmlCard },
): Promise<DispatchResult> {
  // A broker notice ("Resuming session…") is not the agent finishing a turn.
  if (!ev.system) agentStateStore.applyEvent(sessionId, "Stop")
  const sessionEntry = registry.get(sessionId)
  // A delegated child (spec §3) has no chat in any client: its output only goes into its own log
  // (no channel send, no push, no desktop notification), and broker notices are not logged for it.
  // getById, not get: get hides archived rows, and a just-killed child's late reply is still a child's.
  const child = !!registry.sessions.getById(sessionId)?.parent_session_id
  if (child && ev.system) return { ok: true, delivered: 0 }
  // Claude has no adapter turn-complete event (it replies through the shim), so
  // this is where its activity feeds the usage store's 5-minute refresh gate.
  if (!ev.system) {
    const kind = sessionEntry?.agent ?? "claude"
    if (isUsageProvider(kind)) getUsageStore().noteActivity(kind)
    // Same reason: Claude's turn ends here. Other agents end theirs on the adapter's turn-complete,
    // and their assistant messages can arrive mid-turn, so only Claude is counted here.
    if (kind === "claude") recordTurnCompleted(sessionId, ev.error ? "error" : "completed")
  }
  const sessionName = sessionEntry?.name ?? sessionId

  // Resolve file paths relative to the session's working directory.
  // Agents pass relative paths (e.g. "./output.png") from their cwd, but
  // transformOutbound reads from the broker's cwd which is different.
  const workdir = sessionEntry?.workdir ?? process.cwd()
  const resolvedFiles = ev.files?.map((fp) => resolve(workdir, fp))

  // The destination is the broker's call, never the agent's:
  //   1. the chat this session last heard from;
  //   2. else the chats where this session is active (a Telegram concept);
  //   3. else web — every session has its own chat there, so a session that has
  //      never received a turn (one agent spawned by another) is still visible.
  // Without (3) such a reply had no target at all and was dropped in silence.
  const destination = child ? undefined : resolveReplyTarget(sessionId)
  const targets: { channelName: string; chat_id: string }[] = []
  const addressed = parseAddress(destination)
  if (addressed) {
    targets.push({ channelName: addressed.channel, chat_id: addressed.chatId })
  } else {
    if (!child) {
      for (const [rawChatId, state] of registry.chats.allChats()) {
        if (state.active_session_id !== sessionId) continue
        const a = parseAddress(rawChatId)
        if (!a || !channels[a.channel]) continue
        targets.push({ channelName: a.channel, chat_id: a.chatId })
      }
    }
    if (targets.length === 0 && (child || channels[WEB_CHANNEL])) {
      targets.push({ channelName: WEB_CHANNEL, chat_id: WEB_CHAT_ID })
    }
  }
  let dispatchedCount = 0
  let lastError: string | undefined
  for (const { channelName, chat_id } of targets) {
    // A chat can name a channel this broker does not run (a telegram id held by
    // a session after the token was removed, say). Say so; do not throw.
    // A child's row needs no live channel: it is only logged.
    const ch = channels[channelName]
    if (!ch && !child) {
      lastError = `no ${channelName} channel is configured`
      log.warn("dispatch_unknown_channel", { sessionName, chat_id, channel: channelName })
      continue
    }
    // A card has no text of its own: the web app draws it, so any other channel gets the title.
    const initial: OutboundAction = {
      op: "reply", chat_id, text: ev.card && !ev.text && channelName !== WEB_CHANNEL ? ev.card.title : ev.text,
      reply_to: ev.reply_to, files: resolvedFiles, format: ev.format, keyboard: ev.keyboard,
    }
    try {
      const action = await transformOutbound(initial, sessionId, ch?.capabilities ?? WEB_CAPABILITIES, fileStore, registry)
      if (action.op !== "reply") continue

      // Store BEFORE the send. Two reasons:
      //   1. The transcript is the durable record. A channel that fails must
      //      not take the message with it — the user can still read it.
      //   2. The web channel's wire format IS this row, and its frame must
      //      carry the session id (Bug I1). Minting the entry here is what
      //      makes the frame addressable.
      // The entry id is our own; the channel's id lands in `message_id` after
      // the send. It used to be built FROM the channel id, which is why the
      // order could not be this way before.
      const entry = {
        id: `out:${chat_id}:${randomUUID()}`,
        ts: new Date().toISOString(),
        direction: "outbound" as const,
        channel: channelName,
        chat_id,
        op: "reply" as const,
        text: action.text,
        error: ev.error,
        // Card #76: the app swaps the live text with this stream id for this stored reply.
        ...(ev.stream ? { stream: ev.stream } : {}),
        // #104: an html card (show_html); the app fetches the page by this id.
        ...(ev.card ? { card: ev.card } : {}),
        attachments: action.attachments?.map((a) => ({
          file_id: a.file_id, kind: a.kind, mime: a.mime, size: a.size, name: a.name,
        })),
      }
      messageLog.append(sessionId, entry)
      if (child || !ch) {
        if (child && !ev.error) delegatedChildren.replied(sessionId, action.text ?? ev.text)
        dispatchedCount++
        continue
      }

      const res = await ch.send(action, { sessionId, entry })
      if (!res.ok) {
        log.warn("dispatch_reply_failed", { sessionName, chat_id, err: res.error })
        lastError = res.error ?? "channel send failed"
        continue
      }
      dispatchedCount++
      firePushForReply({
        sender: pushSender, action, sessionName, sessionId,
        decide: () => pushVerdict(sessionPushSource(sessionId), "reply"),
        isInternal: () => !!registry.get(sessionId)?.internal,
        devices: () => pushStore.all().map((s) => s.device),
        langOf: pushLangOf,
        presentOn: (sid) => viewingTracker.presentDevicesFor(sid),
        nativeSender,
        nativeDevices,
        hostId: hostIdentity.hostId,
        at: entry.ts,
      }).catch((err) => log.warn("push_hook_failed", { err: err?.message ?? String(err) }))
      const mid = (res.value as any)?.message_id
      // Store the immutable session ID, not the name: classifyInbound's quote-reply
      // path looks this up via registry.get() (id-only), and names change via /rename.
      // Storing the name made every reply-to silently miss → fell through to the
      // active session (masked on Telegram when replying to the already-active one).
      if (mid) {
        replyOwner.set(`${chat_id}:${mid}`, sessionId)
        // The channel's own id, recorded on the row we already stored. react and
        // edit_message address a message by it.
        messageLog.setChannelMessageId(sessionId, entry.id, String(mid))
      }
    } catch (err: any) {
      log.warn("dispatch_reply_threw", { sessionName, chat_id, err: String(err) })
      lastError = String(err)
    }
  }
  if (dispatchedCount === 0) return { ok: false, error: lastError ?? "no dispatch targets" }
  return { ok: true, delivered: dispatchedCount }
}

/**
 * The broker's own sentence about a session — "Resuming session…", "Failed to
 * start…". It goes out the same way a reply does, so it reaches the user on
 * whatever channel the session is talking on.
 *
 * These used to call webChannel.send() directly, which delivered nothing on web
 * while reporting success. Telegram showed them; the PWA showed silence.
 */
async function notifySession(sessionId: string, text: string): Promise<void> {
  const r = await onAssistantMessage(sessionId, { text, system: true })
  if (!r.ok) log.warn("broker_notice_undelivered", { session: sessionId, err: r.error, text })
}

/** Persist a session's account (system ⇒ NULL) and push it to every client. */
function applySessionAccount(sessionId: string, account: string): void {
  const s = registry.get(sessionId)
  if (!s) return
  registry.sessions.setAccount(s.id, isSystemAccount(account) ? null : account)
  webChannel?.broadcastToAll({ type: "session_state", session: s.id, ...sessionAccountFields({ agent: s.agent, account }) })
}

/** Manual account switch: a running session reopens on it now, a sleeping one takes it on its next wake (#106). */
async function setSessionAccount(sessionId: string, account: string): Promise<{ ok: true; session: string; account: string; accountLabel: string; applied: "now" | "next_wake" }> {
  const r = await moveSessionAccount({
    session: (id) => registry.get(id),
    resolve: (agent, id) => brokerAccounts.resolveSessionAccount(agent, id),
    adapter: (id) => runtimes.get(id)?.adapter as (AgentAdapter & { setAccount?: (id: string) => Promise<void> }) | undefined,
    waking: (id) => sessionChain.waking(id),
    // The adapter's "account" event already persisted a real switch; same-account is a no-op there.
    store: applySessionAccount,
  }, sessionId, account)
  const s = registry.get(r.session)!
  return { ok: true, session: r.session, ...sessionAccountFields({ agent: s.agent, account: r.account }), applied: r.applied }
}

async function notifyAgentError(sessionId: string, sessionName: string, errorType: string, errorMessage: string): Promise<void> {
  // clear the live status (the turn ended in failure)
  agentStateStore.applyEvent(sessionId, "Stop")
  recordTurnCompleted(sessionId, "error")
  // In-app toast for any open PWA; none for a delegated child, archived ones included: it has no chat to open (spec §3).
  if (!registry.sessions.getById(sessionId)?.parent_session_id) {
    webChannel?.broadcastToAll({ type: "agent_error", session: sessionName, errorType, errorMessage })
  }
  // Deliver the error into the chat transcript, same fan-out as an assistant
  // reply, so the failure is visible in the conversation history on every
  // channel (not just as an ephemeral toast). The text is the agent's error
  // verbatim; error:true flags the entry so clients render it as an error.
  // onAssistantMessage also fires the push hook, so when this succeeds the
  // legacy push below is skipped.
  try {
    // Same destination as a normal reply: the chat the user last spoke from.
    // onAssistantMessage resolves it, so pass no chat_id.
    await onAssistantMessage(sessionId, { text: `${errorType}: ${errorMessage}`, error: true })
    return
  } catch (err) {
    log.warn("agent_error_reply_failed", { session: sessionName, err: String(err) })
  }
  // push to the session's most-recent web chat (so it lands even if the PWA is closed)
  try {
    const entries = messageLog.get(sessionId)
    // Both web spellings count: the current bare `web` and the legacy
    // `web:<device>`. Matching only `web:` made this whole branch dead code,
    // because every modern web row is written as the bare `web`.
    let lastWeb: string | undefined
    for (let i = entries.length - 1; i >= 0; i--) {
      const c = entries[i]?.chat_id
      if (isWebChat(c)) { lastWeb = c; break }
    }
    if (lastWeb && !registry.get(sessionId)?.mute) {
      await pushSender.sendToChat(lastWeb, { session: sessionName, text: `⚠️ ${errorType}: ${errorMessage}`.slice(0, 180), ts: new Date().toISOString() })
      for (const r of deviceTokenStore.all()) if (r.routing_token) void nativeSender.sendToDevice(r.device, { session: sessionName, text: `⚠️ ${errorType}: ${errorMessage}`.slice(0, 180), ts: new Date().toISOString() })
    }
  } catch (err) { log.warn("agent_error_push_failed", { session: sessionName, err: String(err) }) }
}

// Soft-interrupt a Claude session by sending a single Esc to its persistent terminal —
// Claude's native "stop generating" key. The pane runs Claude as the foreground
// process, so send-keys to its window reaches the REPL. Addressed strictly by
// window id (healed from the registry) so a rename can't aim us at a stale name.
async function interruptClaudePane(_sessionId: string): Promise<void> {}

// The one funnel every Stop surface (web button, /stop command) routes through:
// dispatch to the agent's own interrupt(). The broker does NOT flip the live
// status itself — idle is reflected from the session: Claude's interrupt marker
// in the transcript, or codex/cursor turn-complete.
async function interruptSessionById(sessionId: string): Promise<{ ok: boolean; reason?: string }> {
  // Card #75: Stop while the session is starting ends the start: what started goes back to sleep and
  // the messages waiting for it are not delivered (they stay in the chat).
  if (sessionChain.waking(sessionId)) {
    sessionChain.cancel(sessionId)
    return { ok: true }
  }
  const r = await runInterrupt({ adapter: runtimes.get(sessionId)?.adapter })
  if (r.ok && turnStartedAt.has(sessionId)) turnInterrupted.add(sessionId)
  return r
}

type FinishRequest = { action: FinishAction; commitFirst?: boolean; commitMessage?: string; draft?: boolean; prTitle?: string; prBody?: string; /** #72: never archive the chat after a merge (the new UI's merge leaves it open). */ keep?: boolean }

async function finishSessionById(sessionId: string, req: FinishRequest): Promise<FinishJob | { error: string }> {
  const s = registry.get(sessionId)
  if (!s) return { error: "no such session" }
  if (!s.repo_root || !s.session_branch || !s.base_branch) return { error: "session is not worktree-backed" }
  const prev = getFinishJob(sessionId)
  if (prev && prev.status !== "running") clearFinishJob(sessionId)
  // discard must stop the live agent BEFORE its worktree is force-removed
  if (req.action === "discard") await killSession(sessionId).catch(() => {})
  // #72: a chat follows its copy's branch (it can switch), so merge and PR use the branch checked out now. Discard
  // removes the copy and only ever deletes the branch supermux made for it (session_branch), never one switched to.
  const branch = req.action === "discard" ? s.session_branch : liveBranch(s.workdir)
  if (!branch) return { error: "this chat isn't on a branch" }
  const session = { id: sessionId, repoRoot: s.repo_root, worktreeDir: s.workdir, sessionBranch: branch, baseBranch: s.base_branch, keepBranch: s.source_kind === "existing" || s.source_kind === "pr" }
  const opts: FinishJobOpts = { ...req, cleanup: false }  // worktree removal handled by the archive path below
  const sessionName = s.name
  return startFinishJob(session, opts, {
    onUpdate: (job) => webChannel?.broadcastToAll({ type: "finish_job", session: sessionId, job }),
    persist: (job) => { try { registry.sessions.setFinishJob(sessionId, job) } catch {} },
    notify: (job) => { void onFinishTerminal(sessionId, sessionName, job, req.keep === true) },
  })
}

async function onFinishTerminal(sessionId: string, sessionName: string, job: FinishJob, keep = false): Promise<void> {
  fireFinishPush(sessionName, sessionId, job)
  const status = job.outcome?.status
  const s = registry.get(sessionId)
  const archiveMerge = !keep && job.action === "merge" && status === "integrated" && (!s?.repo_root || loadFinishConfig(s.repo_root).archiveOnMerge)
  const archiveDiscard = job.action === "discard" && status === "discarded"
  if (archiveMerge || archiveDiscard) {
    try {
      if (archiveMerge) await killSession(sessionId).catch(() => {})  // discard already killed before the job
      unregisterSession(sessionId)
      await refreshTelegramMenu().catch(() => {})
      webChannel?.broadcastToAll({ type: "session_removed", id: sessionId })
    } catch (e) { log.warn("finish_archive_failed", { id: sessionId, err: String(e) }) }
  }
}

function fireFinishPush(sessionName: string, sessionId: string, job: FinishJob): void {
  const o = job.outcome
  if (!o) return
  const vars: Record<string, string> = { branch: sessionName }
  let key: MessageKey | null = null
  switch (o.status) {
    case "integrated": key = "finish.integrated"; vars.base = o.base; break
    case "pr_opened": key = "finish.pr_opened"; break
    case "branch_published": key = "finish.branch_published"; break
    case "discarded": key = "finish.discarded"; break
    case "sync_conflict": case "dirty_overlap": key = "finish.conflicts"; break
    case "push_auth_failed": key = "finish.push_auth_failed"; break
    case "push_rejected": key = "finish.push_rejected"; break
    case "uncommitted": key = "finish.uncommitted"; break
    case "non_ff": key = "finish.non_ff"; break
    case "error": key = "finish.error"; break
    // kept / nothing_to_do → no push
  }
  if (!key) return
  const notice = key
  // #123: each web device gets the notice in its language; native devices and the payload's own text are English.
  void firePushToAll({
    sender: pushSender, nativeSender, nativeDevices,
    devices: () => pushStore.all().map((s) => s.device),
    langOf: pushLangOf,
    textFor: (lang) => brokerText(lang, notice, vars),
    payload: { session: sessionName, sessionId, text: brokerText("en", notice, vars), ts: new Date().toISOString() },
    trigger: "finish",
    decide: () => pushVerdict({ kind: "supermux" }, "notice"),
  }).catch((err) => log.warn("push_hook_failed", { err: err?.message ?? String(err) }))
}

function finishReadinessById(sessionId: string): FinishReadiness | { error: string } {
  const s = registry.get(sessionId)
  if (!s) return { error: "no such session" }
  if (!s.repo_root || !s.session_branch || !s.base_branch) return { error: "session is not worktree-backed" }
  const cfg = loadFinishConfig(s.repo_root)
  return computeReadiness({ repoRoot: s.repo_root, worktreeDir: s.workdir, sessionBranch: liveBranch(s.workdir) ?? s.session_branch, baseBranch: s.base_branch, defaultAction: cfg.defaultAction })
}

const TASK_KIND: Record<TaskEvent["taskKind"], BgTaskKind> = {
  shell: "shell", workflow: "workflow", agent: "agent", subagent: "agent", collab: "agent", monitor: "task",
}

/** Core `task` bodies (Claude background Bash, workflows, monitors) feed the bg-task chips. */
function applyTaskEvent(sessionId: string, ev: TaskEvent): void {
  const ts = Date.now()
  if (ev.phase === "started") {
    bgTaskStore.upsertOpen(sessionId, { id: ev.taskId, kind: TASK_KIND[ev.taskKind] ?? "task", label: ev.label || ev.taskId, ts, ...(ev.parentCallId ? { callId: ev.parentCallId } : {}) })
  } else if (ev.phase === "completed" || ev.phase === "failed" || ev.phase === "interrupted") {
    bgTaskStore.close(sessionId, {
      id: ev.taskId,
      status: ev.phase === "completed" ? "completed" : "failed",
      ts,
      ...(ev.phase === "interrupted" ? { summary: "interrupted" } : {}),
      ...(ev.parentCallId ? { callId: ev.parentCallId } : {}),
    })
  }
  // "interacted" / "wake" move nothing the chips show.
}



/**
 * A message typed in a delegated child's card (spec §3.1; decided 2026-10-29): it reaches the child
 * from you, like a message typed in its own chat, once the child is woken (restored, resumed or
 * revived). The parent's transcript gets the same "↪ to" line a native subagent's message gets.
 */
async function messageChild(parent: Session, childId: string, text: string): Promise<SubagentActionResult> {
  try {
    await inboxDelivery!.wake(childId)
  } catch (err) {
    return { ok: false, status: 409, error: `the subagent could not be woken: ${err instanceof Error ? err.message : String(err)}` }
  }
  // Core adapters resolve a send when the TURN completes: hand it over, don't wait for the turn.
  void deliverUserMessage(childId, text).then(
    (r) => { if (!r.ok) log.warn("subagent_child_message_failed", { child: childId, reason: r.reason }) },
    (err) => log.warn("subagent_child_message_failed", { child: childId, reason: String(err) }),
  )
  const label = registry.sessions.getById(childId)?.name ?? childId.slice(0, 8)
  const messageId = `msg-${Date.now()}`
  try {
    messageLog.append(parent.id, {
      id: `in:web:${messageId}`, ts: new Date().toISOString(), direction: "inbound", channel: "web", chat_id: "web",
      message_id: messageId, text: `↪ to ${label}: ${text}`, subagent_id: childId,
    })
  } catch (err: any) { log.error("subagent_message_append_failed", { session: parent.name, err: err?.message ?? String(err) }) }
  return { ok: true, via: "direct" }
}

/**
 * POST /sessions/:id/subagents/:subagentId/message. The transcript gets ONE compact line in
 * the user's own words — "↪ to <subagent>: <text>" — tagged with `subagent_id`; the relay
 * boilerplate a Claude/Cursor parent receives is never logged.
 */
async function messageSubagent(id: string, subagentId: string, text: string): Promise<SubagentActionResult> {
  const s = registry.get(id)
  if (!s) return { ok: false, status: 404, error: "session not found" }
  if (delegatedChildren.isChild(s.id, subagentId)) return messageChild(s, subagentId, text)
  const adapter = sessionManager.adapterFor(s.id)
  if (!adapter?.messageSubagent) return { ok: false, status: 409, error: `${s.agent} sessions cannot message subagents` }
  const known = subagentStore.find(s.id, subagentId)
  // The agent itself said it cannot take a message now: say why, never pretend.
  if (known?.canMessage === false) return { ok: false, status: 409, error: known.cannotMessageReason ?? "this subagent cannot take a message now" }
  if (known?.messaging === "none") return { ok: false, status: 409, error: "this subagent does not accept messages" }
  let via: "direct" | "relay"
  let delivery: Promise<{ status: string }> | undefined
  try {
    ;({ via, delivery } = await adapter.messageSubagent(subagentId, text))
  } catch (err) {
    return subagentActionError(err)
  }
  const label = known?.description || known?.name || subagentId.slice(0, 8)
  const messageId = `msg-${Date.now()}`
  const logLine = () => {
    try {
      messageLog.append(s.id, {
        id: `in:web:${messageId}`, ts: new Date().toISOString(), direction: "inbound", channel: "web", chat_id: "web",
        message_id: messageId, text: `↪ to ${label}: ${text}`, subagent_id: subagentId,
      })
    } catch (err: any) { log.error("subagent_message_append_failed", { session: s.name, err: err?.message ?? String(err) }) }
  }
  // A relay is only "sent" once the parent forwarded it; a refusal (Claude: "was stopped by the
  // user") is never logged as a sent message — the card's Message turns off with that reason.
  if (via === "direct" || !delivery) logLine()
  else void delivery.then((outcome) => { if (outcome.status === "delivered") logLine() }).catch(() => {})
  return { ok: true, via }
}

async function stopSubagent(id: string, subagentId: string): Promise<SubagentActionResult> {
  const s = registry.get(id)
  if (!s) return { ok: false, status: 404, error: "session not found" }
  if (delegatedChildren.isChild(s.id, subagentId)) {
    if (!registry.get(subagentId)) return { ok: false, status: 409, error: "the subagent was already killed" }
    try {
      await sessionManager.killAndArchive(subagentId, { endedBy: "client" })
      return { ok: true }
    } catch (err) {
      return { ok: false, status: 500, error: err instanceof Error ? err.message : String(err) }
    }
  }
  const adapter = sessionManager.adapterFor(s.id)
  if (!adapter?.stopSubagent) return { ok: false, status: 409, error: `${s.agent} sessions cannot stop subagents` }
  const known = subagentStore.find(s.id, subagentId)
  if (known?.canStop === false) return { ok: false, status: 409, error: known.cannotStopReason ?? "this subagent cannot be stopped now" }
  try {
    await adapter.stopSubagent(subagentId)
    return { ok: true }
  } catch (err) {
    return subagentActionError(err)
  }
}

// Wire a codex/cursor adapter's structured events into the agent-agnostic
// activity timeline + live status. (Claude uses its own transcript/hook path.)
function wireAdapterEvents(adapter: AgentAdapter, sessionId: string): void {
  if (adapter.kind === AgentKind.Codex) {
    const store = getUsageStore()
    const codex = adapter as CodexAdapter
    codex.onUsageUpdate = (data) => store.apply("codex", data, "agent")
    codex.getPrevUsage = () => store.snapshot().codex
  }
  // What happened since a failed turn ended, for its report a grace period later (decision #17): a newer
  // turn owns the card, and a crash speaks for the turn even when the agent was revived meanwhile.
  let turnsStarted = 0
  let crashes = 0
  adapter.on("assistant-message", (ev: any) => {
    startTraces.markSession(sessionId, "reply.first", { chars: typeof ev?.text === "string" ? ev.text.length : undefined }, true)
    // Same answer as the Claude path gets through the shim. A failure here used
    // to be a log line only: the reply was discarded and the user saw the turn
    // end with nothing. The message itself is stored before the send now, so a
    // channel failure still leaves the text in the transcript.
    void onAssistantMessage(sessionId, ev)
      .then((r) => { if (!r.ok) log.warn("dispatch_assistant_failed", { session: sessionId, err: r.error }) })
      .catch((err) => log.warn("dispatch_assistant_threw", { session: sessionId, err: String(err) }))
  })
  // Card #76: the reply (and thinking) while it is written, to the apps that show this chat.
  adapter.on("live-delta", (ev: LiveDeltaEvent) => webChannel?.liveAppend(sessionId, ev.stream, ev.streamKind, ev.text))
  adapter.on("live-end", (ev: LiveEndEvent) => webChannel?.liveClose(ev.stream, ev.final))
  adapter.on("tool-call", (ev: any) => {
    const now = Date.now()
    const session = registry.get(sessionId)
    const workdir = session?.workdir
    if (!isCoreBacked(adapter)) {
      try {
        for (const a of toActivityEvents(adapter.kind, ev, now, workdir)) activityStore.append(sessionId, a)
      } catch (err) { log.warn("adapter_tool_call_activity_failed", { err: String(err) }) }
    }
    if (ev?.phase === "started") agentStateStore.applyEvent(sessionId, "PreToolUse", normalizeToolName(adapter.kind, ev.tool), now)
    else agentStateStore.applyEvent(sessionId, "PostToolUse", undefined, now)
  })
  adapter.on("activity", (ev: any) => {
    startTraces.markSession(sessionId, "activity.first", { kind: ev?.events?.[0]?.kind, tool: ev?.events?.[0]?.tool }, true)
    try {
      for (const a of ev?.events ?? []) {
        // A subagent's conversation is kept (and persisted) with its card as well.
        if (a?.kind === "subagent_message" && typeof a.subagentId === "string") activityStore.append(sessionId, subagentStore.recordMessage(sessionId, a))
        else activityStore.append(sessionId, a)
      }
    } catch (err) { log.warn("adapter_activity_append_failed", { err: String(err) }) }
  })
  adapter.on("subagent-snapshot", (ev: SubagentSnapshotEvent) => {
    try { for (const snap of ev.subagents) subagentStore.applySnapshot(sessionId, snap) } catch (err) { log.warn("adapter_subagent_snapshot_failed", { err: String(err) }) }
  })
  adapter.on("subagent", (ev: SubagentEvent) => {
    try { subagentStore.applyBody(sessionId, ev.body) } catch (err) { log.warn("adapter_subagent_failed", { err: String(err) }) }
  })
  adapter.on("subagent-activity", (ev: SubagentActivityEvent) => {
    try { subagentStore.applyChildActivity(sessionId, ev.subagentId, ev.activity) } catch (err) { log.warn("adapter_subagent_activity_failed", { err: String(err) }) }
  })
  adapter.on("task", (ev: TaskEvent) => applyTaskEvent(sessionId, ev))
  adapter.on("turn-start", () => {
    startTraces.markSession(sessionId, "turn.started", undefined, true)
    turnsStarted++
    // The card first: the state change below writes "Thinking" into it, and alone it would recreate an evicted card without its name.
    delegatedChildren.turnStarted(sessionId)
    councils.memberTurnStarted(sessionId)
    agentStateStore.applyEvent(sessionId, "turn-start")
    childSettle.turnStarted(sessionId)
    settleChanged(sessionId)
  })
  adapter.on("turn-complete", (ev?: TurnCompleteEvent) => {
    // Card #76: nothing still streaming in this session will be stored now.
    webChannel?.liveEndSession(sessionId)
    // Card #75: the first turn is the end of a new session's start trace.
    if (startTraces.traceOf(sessionId)) {
      startTraces.markSession(sessionId, "turn.completed", { error: ev?.error ? String(ev.error).slice(0, 200) : undefined }, true)
      startTraces.close(sessionId)
    }
    agentStateStore.applyEvent(sessionId, "Stop")
    // Codex pushes no reliable change event (skills/changed never fired, 0.164.0): ask its app-server again,
    // so a skill the turn added shows up.
    if (adapter.kind === AgentKind.Codex) {
      const name = registry.get(sessionId)?.name
      if (name) void commandRegistry.refresh(name)
    }
    recordTurnCompleted(sessionId, "completed")
    if (isUsageProvider(adapter.kind)) getUsageStore().noteActivity(adapter.kind)
    if (!ev?.error) {
      delegatedChildren.turnCompleted(sessionId)
      settleChanged(sessionId)
      return
    }
    // Told already while the turn still ran (turn-failed).
    if (ev.reported) {
      settleChanged(sessionId)
      return
    }
    reportFailedTurn(ev.error)
  })
  // A turn that failed but stays open (an unconfirmed stall): told now, its turn-complete may never come.
  adapter.on("turn-failed", (ev: TurnFailedEvent) => reportFailedTurn(ev.error))
  /**
   * A failed turn (decision #17): a delegated child's parent, or a council member's caller, hears it,
   * unless the agent died with it (session-failed speaks for it) or an account switch moves it on.
   * willSwitchAccount is read now, while the switch is still pending.
   */
  function reportFailedTurn(error: Error): void {
    const turnAtEnd = turnsStarted
    const crashesAtEnd = crashes
    // Not settled while it is decided: a failed-turn notice tells the parent already (decision #21).
    const hold = childSettle.hold(sessionId)
    void failedTurn(error.message, {
      isAlive: () => crashes === crashesAtEnd && (adapter.isAlive?.() ?? true),
      newerTurn: () => turnsStarted !== turnAtEnd,
      continues: adapter.willSwitchAccount?.() ?? Promise.resolve(false),
      report: (error, card) => {
        hold.told()
        delegatedChildren.turnFailed(sessionId, error, { card })
        councils.memberTurnFailed(sessionId, error, { status: card })
      },
      wait: (ms) => new Promise((resolve) => setTimeout(resolve, ms)),
    }).catch((err) => log.warn("failed_turn_report_failed", { session: sessionId, err: String(err) })).finally(hold.release)
  }
  // Accounts: a switch (manual, or Core's auto-switch on a limit or a refused account) is persisted,
  // pushed to every client and said in the chat; so is an account the API refused, and an
  // auto-switch that found no other account. A refused account's mark (set or cleared) reaches the
  // Accounts screens through accounts_changed.
  adapter.on("account", (ev: { event: string; from?: string; to?: string; reason?: string; why?: string; account?: string; resetsAt?: Date; background?: boolean }) => {
    if (ev.event === "switched" && ev.to) {
      applySessionAccount(sessionId, ev.to)
      const why = ev.reason === "limit" ? "usage limit reached"
        : ev.reason === "unavailable" ? `${brokerAccounts.label(ev.from)} is unavailable`
        : "switched manually"
      // Why the auto-switch picked this account (#159): a seat in the same organization keeps the prompt cache warm.
      const picked = ev.why === "same_org" ? "; same organization, so the prompt cache stays warm" : ev.why === "most_room" ? "; the account with the most room left" : ""
      log.info("account_switched", { session: sessionId, from: ev.from, to: ev.to, reason: ev.reason, why: ev.why })
      void notifySession(sessionId, `Switched to ${brokerAccounts.label(ev.to)} — ${why}${picked}`)
    } else if (ev.event === "exhausted") {
      // A limit with auto-resume on: the "waiting" event that follows says it, with the time.
      if (ev.reason === "limit" && accountsSettings().autoResume) return
      const what = ev.reason === "unavailable" ? `${brokerAccounts.label(ev.account)} is unavailable` : `Usage limit reached on ${brokerAccounts.label(ev.account)}`
      void notifySession(sessionId, `${what} — no other ${adapter.kind} account is available`)
    } else if (ev.event === "waiting" && ev.account) {
      const wait = limitWaits.wait(sessionId, { account: ev.account, resetsAt: ev.resetsAt, background: ev.background === true })
      const label = brokerAccounts.label(ev.account)
      if (!wait) void notifySession(sessionId, `Usage limit reached on ${label} — automatic resume is off`)
      else if (wait.resetsAt) void notifySession(sessionId, `Usage limit reached — resumes automatically on ${label} at ${clockTime(wait.resumeAt)}`)
      else void notifySession(sessionId, `Usage limit reached — no reset time was given, trying again on ${label} at ${clockTime(wait.resumeAt)}`)
    } else if (ev.event === "unavailable") {
      brokerAccounts.notifyChanged()
      void notifySession(sessionId, `${brokerAccounts.label(ev.account)} is unavailable: ${ev.reason ?? "refused by the API"}. Check it in Settings ▸ Accounts.`)
    } else if (ev.event === "available") {
      brokerAccounts.notifyChanged()
    }
  })
  // /clear (or /reset, /new) in Claude: the agent goes on in a new, empty conversation and the session stays. The
  // chat keeps everything above, so it says where the agent's memory now starts.
  adapter.on("conversation-reset", () => {
    void notifySession(sessionId, `Context cleared — ${agentDisplayName(adapter.kind)} starts a new conversation and won't remember the messages above`)
  })
  adapter.on("error", (ev: any) => {
    const session = registry.get(sessionId)
    void notifyAgentError(sessionId, session?.name ?? sessionId, "error", String(ev?.error?.message ?? ev?.error ?? "agent error"))
  })
  // A delegated child's crash reaches its card and its parent (spec §3); a council member's, its council (spec §5).
  // One macrotask later: a reply still in flight (onAssistantMessage awaits transformOutbound) is logged first, so the notice can quote it.
  adapter.on("session-failed", () => {
    crashes++
    setTimeout(() => { childSettle.told(sessionId); delegatedChildren.crashed(sessionId); councils.memberCrashed(sessionId) }, 0)
  })
  // The agent pushed a fresh command/skill list (grok: ACP
  // available_commands_update) — recompute this session's slash commands. The
  // provider reads the adapter's cached list via resolveSession.
  adapter.on("request-open", (ev: RequestOpenEvent) => {
    childSettle.changed(sessionId)
    const request = {
      requestId: ev.requestId,
      kind: ev.requestKind,
      title: ev.title,
      body: ev.body,
      options: ev.options,
      allowFreeText: ev.allowFreeText,
      blocking: ev.blocking,
      ...(ev.reason ? { reason: ev.reason } : {}),
      ...(ev.subagentId ? { subagentId: ev.subagentId } : {}),
      ...(ev.subagentName ? { subagentName: ev.subagentName } : {}),
      ...(ev.subagentDescription ? { subagentDescription: ev.subagentDescription } : {}),
    }
    webChannel?.broadcastToAll({ type: "request_open", session: sessionId, request })
    const session = registry.get(sessionId)
    // #143: a prompt blocks the agent until someone answers; a notification makes sure someone knows.
    firePushForRequest({
      sender: pushSender, sessionName: session?.name ?? sessionId, sessionId,
      request: { requestId: ev.requestId, kind: ev.requestKind, title: ev.title, body: ev.body, options: ev.options, ...(ev.reason ? { reason: ev.reason } : {}) },
      isInternal: () => !!registry.get(sessionId)?.internal,
      decide: () => pushVerdict(sessionPushSource(sessionId), "request"),
      devices: () => pushStore.all().map((s) => s.device),
      presentOn: (sid) => viewingTracker.presentDevicesFor(sid),
      nativeSender,
      nativeDevices,
      hostId: hostIdentity.hostId,
    }).catch((err) => log.warn("push_hook_failed", { err: err?.message ?? String(err) }))
    const destination = resolveReplyTarget(sessionId)
    const addressed = parseAddress(destination)
    if (addressed?.channel === "telegram" && telegram) {
      const labels = ev.options.map((o) => o.label)
      const asker = ev.subagentId ? ` (subagent ${ev.subagentDescription ?? ev.subagentName ?? ev.subagentId})` : ""
      const text = `${session?.name ?? sessionId}${asker}: ${ev.title}\n${ev.body}`
      void telegram.send({
        op: "reply",
        chat_id: addressed.chatId,
        text,
        keyboard: labels,
        disable_notification: false,
      })
    }
  })
  adapter.on("request-closed", (ev: { requestId: string; outcome: "answered" | "expired" | "cancelled"; answerLabel?: string }) => {
    childSettle.changed(sessionId)
    // #143 (team rule): who answered, recorded with the close and logged.
    const by = answeredBy.take(sessionId, ev.requestId)
    log.info("request_closed", { session: sessionId, requestId: ev.requestId, outcome: ev.outcome, ...(ev.answerLabel ? { answer: ev.answerLabel } : {}), ...(by ? { answered_by: by } : {}) })
    // #190: an answered (or gone) prompt's notification comes off every device.
    notificationLedger.cleared([`request:${ev.requestId}`], { reason: `request_${ev.outcome}` })
    webChannel?.broadcastToAll({
      type: "request_closed",
      session: sessionId,
      requestId: ev.requestId,
      outcome: ev.outcome,
      ...(ev.answerLabel ? { answerLabel: ev.answerLabel } : {}),
      ...(by ? { answeredBy: by } : {}),
    })
    const destination = resolveReplyTarget(sessionId)
    const addressed = parseAddress(destination)
    if (addressed?.channel === "telegram" && telegram) {
      void telegram.send({
        op: "reply",
        chat_id: addressed.chatId,
        text: `answered: ${ev.answerLabel ?? ev.outcome}`,
        disable_notification: true,
      })
    }
  })
  // Cursor's own model list (#102): its ACP selects only these, so the picker offers exactly them from now on.
  followAdapterModels({
    agent: registry.get(sessionId)?.agent,
    adapter: adapter as unknown as Parameters<typeof followAdapterModels>[0]["adapter"],
    learned: learnedModels,
    onLearned: (agent, models) => {
      modelCache.set(agent, models)
      announceAgentModelsChanged([agent])
    },
  })
  // #146: the agent's own limit readings, and at each turn's end whether to compact before the wall.
  adapter.on("rate-limits", (raw: unknown) => compactAdvisor.noteRateLimits(sessionId, adapter.kind, raw))
  adapter.on("turn-start", () => compactAdvisor.turnStarted(sessionId))
  adapter.on("cache-ttl", (ttl: "1h" | "5m") => compactAdvisor.noteCacheLife(sessionId, adapter.kind, ttl === "5m" ? 5 * 60_000 : 60 * 60_000))
  adapter.on("turn-complete", () => { void compactAdvisor.turnCompleted(sessionId, adapter.kind, contextUsage.get(sessionId)?.used) })
  // #144: a compaction starts (every client shows it at once) and ends as a "Compacted" line kept in the chat.
  adapter.on("compaction", (c: { compactionId: string; status: "in_progress" | "completed" | "failed" | "cancelled"; before?: number; after?: number; trigger?: "manual" | "auto"; summary?: string; error?: string }) => {
    webChannel?.broadcastToAll({ type: "compaction", session: sessionId, id: c.compactionId, status: c.status })
    if (c.status === "in_progress") return
    if (c.status === "completed") compactAdvisor.compacted(sessionId)
    const pending = pendingCompacts.get(sessionId)
    pendingCompacts.delete(sessionId)
    const note = pending?.note
    // Who started it: whoever asked through the Compact route (or #146's automatic mode); the agent on its own.
    const actor: CompactionActor | undefined = pending?.actor ?? (c.trigger === "auto" ? { kind: "agent" } : undefined)
    if (c.status === "completed" && c.after != null) {
      // The window holds what the compaction left: the ring drops now, not at the next request.
      const size = contextUsage.get(sessionId)?.size
      if (size != null) {
        contextUsage.set(sessionId, { used: c.after, size })
        webChannel?.broadcastToAll({ type: "context_usage", session: sessionId, used: c.after, size })
      }
    }
    const id = `compaction:${sessionId}:${c.compactionId}:${Date.now()}`
    const entry = {
      // The text is for apps that predate the line (they show it as a reply); new ones draw `compaction`.
      id, ts: new Date().toISOString(), direction: "outbound" as const, channel: "web", chat_id: "web", op: "compaction" as const, text: compactionText(c),
      compaction: {
        status: c.status,
        ...(c.before != null ? { before: c.before } : {}), ...(c.after != null ? { after: c.after } : {}),
        ...(c.trigger ? { trigger: c.trigger } : {}), ...(note ? { note } : {}), ...(actor ? { actor } : {}),
        ...(c.summary ? { summary: c.summary } : {}), ...(c.error ? { error: c.error } : {}),
      },
    }
    try {
      messageLog.append(sessionId, entry)
      // An outbound web row is not mirrored by the log's listener (the web channel sends its own): send this one here.
      webChannel?.broadcastToAll({ type: "message_append", session: sessionId, entry })
    } catch (err: any) { log.error("compaction_line_failed", { session: sessionId, err: err?.message ?? String(err) }) }
  })
  // How full the agent's context window is (#144): kept for the snapshot, pushed to every client as it changes.
  adapter.on("context-update", (ctx: { used: number; size: number }) => {
    contextUsage.set(sessionId, { used: ctx.used, size: ctx.size })
    webChannel?.broadcastToAll({ type: "context_usage", session: sessionId, used: ctx.used, size: ctx.size })
  })
  adapter.on("commands-update", () => {
    const name = registry.get(sessionId)?.name
    if (name) {
      commandRegistry.invalidate(name)
      void commandRegistry.refresh(name)
    }
  })
  // The codex/cursor adapter is now wired (and, for codex, its app-server client
  // is reachable) — discover this session's slash commands.
  const wiredName = registry.get(sessionId)?.name
  if (wiredName) void commandRegistry.refresh(wiredName)
}

const webEnv = validateWebEnv(process.env.MUX_WEB_PORT, process.env.MUX_WEB_PUBLIC_URL)
if (webEnv.error) { log.error("web_env_invalid", { error: webEnv.error }); process.exit(1) }
const channelCheck = requireAtLeastOneChannel(hasTelegram, webEnv.enabled, hasWhatsApp)
if (channelCheck.error) { log.error("no_channel_configured", { error: channelCheck.error }); process.exit(1) }
const MUX_WEB_PORT = process.env.MUX_WEB_PORT ? parseInt(process.env.MUX_WEB_PORT, 10) : undefined
const MUX_WEB_PUBLIC_URL = process.env.MUX_WEB_PUBLIC_URL
let webChannel: WebChannel | undefined
// agents_changed: the Agent list changed (create, kill/archive, rename, default). No payload —
// a client that knows it refetches GET /api/agents; an older client drops the unknown frame.
registry.onAgentsChanged(() => webChannel?.broadcastToAll({ type: "agents_changed" }))
// agent_avatar_changed: an Agent's avatar file changed (set_avatar, or edited on disk). Clients
// refetch GET /agents/<id>/avatar when `avatar` (the content hash) differs from what they hold.
function announceAgentAvatar(id: string): void {
  webChannel?.broadcastToAll({ type: "agent_avatar_changed", id, avatar: avatarRev(id) ?? null })
  webChannel?.broadcastToAll({ type: "agents_changed" })
}
// Hand edits (an editor, git pull) are picked up too: watch agent-memory/ for *.avatar.json.
try {
  const dir = join(getMuxHome(), "agent-memory")
  platformFiles.mkdirPrivate(dir)
  const pending = new Map<string, ReturnType<typeof setTimeout>>()
  watchDir(dir, (file) => {
    const m = file ? /^([A-Za-z0-9_-]+)\.avatar\.json$/.exec(file) : null
    const id = m?.[1]
    if (!id) return
    clearTimeout(pending.get(id))
    pending.set(id, setTimeout(() => { pending.delete(id); announceAgentAvatar(id) }, 200))
  })
} catch (err) { log.warn("avatar_watch_failed", { error: err instanceof Error ? err.message : String(err) }) }
// Explicit worktree cleanup (spec 2026-09-22-explicit-worktree-cleanup). Constructed
// BEFORE the WebChannel so its opts can call into it; its broadcast closes over
// webChannel the same way every other service below does — only invoked at
// request/event time, well after webChannel is assigned.
const worktreeService = new WorktreeService({
  root: worktreesRoot(),
  owners: () => registry.db
    .query("SELECT id, name, status, user_status, workdir, base_branch, session_branch, source_kind FROM sessions")
    .all() as OwnerRow[],
  broadcast: (frame) => webChannel?.broadcastToAll(frame),
  watch: (dir, onEvent) => watchDir(dir, onEvent),
})
// Background liveness poller for exposed proxies. Constructed BEFORE the
// WebChannel so the channel opts (listProxies/createProxy/updateProxy) can call
// monitor.getStatus; its onChange closes over webChannel (assigned just below)
// and only fires after start(), well after webChannel is set — same pattern the
// proxy create/remove opts already use. Started after webChannel.start().
const proxyLivenessMonitor = new ProxyLivenessMonitor({
  listTargets: () => registry.listProxies().map((p) => ({ domain: p.domain, port: p.port })),
  onChange: (domain, status) => webChannel?.broadcastToAll({ type: "proxy_status", domain, status }),
})
// #165: "an applet's widget changed" → a push that shows nothing, to the owner's phones (see widget-push.ts).
const widgetPusher = createWidgetPusher({
  devices: () => deviceTokenStore.all().filter((r) => r.routing_token).map((r) => ({ device: r.device, platform: r.platform })),
  // iOS: only ever silent (/push/silent); a relay without it gets nothing rather than a normal, visible push.
  send: (device, payload, platform) => platform === "ios" ? (nativeSender.sendSilentToDevice?.(device, payload) ?? Promise.resolve()) : nativeSender.sendToDevice(device, payload),
  // Read when a push goes out: the host identity is loaded further down.
  hostId: () => hostIdentity.hostId,
})
// #117: the host's applets (~/.mux/applets/<name>/), served at /a/<name>/ and kept running with no session involved.
// Started after webChannel.start(); servers outlive a broker restart and are adopted by the next one.
const appletService = new AppletService({
  db, appletsDir: join(MUX_HOME, "applets"), stateDir: join(STATE_DIR, "applets"), backupsDir: join(MUX_HOME, "backups", "applets"),
  rescanMs: 15_000, jobTickMs: 30_000, maintenanceMs: 10 * 60_000, widgetMs: 15 * 60_000, settings,
  brokerUrl: () => (webChannel?.boundPort ? `http://127.0.0.1:${webChannel.boundPort}` : undefined),
  actorName: (by) => by.startsWith("agent:") ? registry.get(by.slice("agent:".length))?.name : undefined,
  // supermux.agent.ask: the applet's own chat (a visible session in its folder), or the named Agent's.
  ask: async (applet, text, opts) => {
    let target = opts.agent ? registry.resolveName(opts.agent) : (opts.chatId ? registry.get(opts.chatId) : undefined)
    if (opts.agent && (!target || target.role !== "personal_assistant")) throw new Error(`no Agent named "${opts.agent}"`)
    if (!target) {
      const made = await createSessionWithWorkspace({ workdir: applet.folder, name: `${applet.title} applet`, worktree: false, asleep: true })
      target = registry.get(made.id)
      if (!target) throw new Error("the chat could not be made")
    }
    // Answered as soon as the message is in the chat: waking the agent can take a while, and the page is waiting.
    const chat = target
    if (!text) return { sessionId: chat.id, name: chat.name }
    void deliverUserMessage(chat.id, text).then((sent) => { if (!sent.ok) log.warn("applet_ask_not_delivered", { session: chat.name, reason: sent.reason }) })
    return { sessionId: chat.id, name: chat.name }
  },
  // supermux.notify: every device, like a broker notice; the applet's title is the sender.
  notify: async (applet, title, body, opts) => {
    // #189: the desktop app has no push: it shows the notice from this frame (the same settings decide).
    const verdict = pushVerdict({ kind: "applet", id: applet.id }, "applet", opts.needsYou)
    if (verdict.send) {
      webChannel?.broadcastToAll({
        type: "applet_notice", applet: applet.name, title: applet.title, text: body ? `${title}: ${body}` : title,
        open: appletOpenRoute(applet.name, opts.path), ...(opts.actions?.length ? { actions: opts.actions } : {}),
      })
    }
    await firePushToAll({
      sender: pushSender, nativeSender, nativeDevices,
      devices: () => pushStore.all().map((s) => s.device),
      // #189: a tap opens the applet itself (at its path); its buttons run the applet's declared actions.
      payload: {
        session: applet.title, text: body ? `${title}: ${body}` : title, ts: new Date().toISOString(), applet: applet.name,
        open: appletOpenRoute(applet.name, opts.path),
        ...(opts.actions?.length ? { actions: opts.actions } : {}),
        hostId: hostIdentity.hostId,
      },
      trigger: "applet_notify",
      decide: () => pushVerdict({ kind: "applet", id: applet.id }, "applet", opts.needsYou),
    })
  },
  widgetChanged: (applet, except) => widgetPusher.changed(applet.name, except),
  // No payload: a device showing applets reloads GET /applets (older apps skip the unknown frame).
  onChange: () => webChannel?.broadcastToAll({ type: "applets_changed" }),
})
// #79 Channels: connected accounts → rooms → one Agent per room. The core decides (router, room rules, drafts,
// requests, the summary schedule); connectors only read and send. Wake turns go through the same chain as a user's
// message, logged in the Agent's chat with a room card; drafts and requests are "needs you" notifications.
const CHANNELS_DIR = join(STATE_DIR, "channels")
const channelsSecrets = fileVault(join(CHANNELS_DIR, "secrets"))
const channelsIsAgent = (id: string) => { const s = registry.get(id); return !!s && s.role === "personal_assistant" && !s.internal && !s.parent_session_id }
const channelsCore = new ChannelsCore(db, {
  sessions: {
    get: (id) => { const s = registry.get(id); return s ? { id: s.id, name: s.name, isAgent: channelsIsAgent(s.id) } : null },
    agents: () => registry.list().filter((s) => channelsIsAgent(s.id)).map((s) => ({ id: s.id, name: s.name, isAgent: true })),
  },
  wake: async (agent, text, card) => {
    const s = registry.get(agent)
    if (!s) return { handed: false }
    const messageId = `room-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`
    try {
      messageLog.append(s.id, { id: `in:web:${messageId}`, ts: new Date().toISOString(), direction: "inbound", channel: "web", chat_id: "web", message_id: messageId, text, room_card: card })
    } catch (err: any) { log.error("channels_wake_append_failed", { session: s.name, err: err?.message ?? String(err) }) }
    // chat_id "web": the Agent answers in its own chat; a room is only ever written to with `supermux room send`.
    const sent = await deliverToSession(s.id, text, { channel: "web", chat_id: "web", message_id: messageId })
    return sent.handed ? { handed: true, turn: sent.turn } : { handed: false }
  },
  // An outbound web row is never mirrored by the log's append listener: appendAgentNote broadcasts it itself.
  note: (agent, text, card) => {
    const s = registry.get(agent)
    if (!s) return
    try { appendAgentNote(messageLog, (f) => webChannel?.broadcastToAll(f), s.id, text, card) }
    catch (err: any) { log.error("channels_note_append_failed", { session: s.name, err: err?.message ?? String(err) }) }
  },
  broadcast: (frame) => webChannel?.broadcastToAll(frame),
  needsYou: (n) => {
    const agent = n.agent ? registry.get(n.agent) : undefined
    void firePushToAll({
      sender: pushSender, nativeSender, nativeDevices,
      devices: () => pushStore.all().map((s) => s.device),
      payload: {
        session: agent?.name ?? "Channels", ...(agent ? { sessionId: agent.id } : {}), text: `${n.title}: ${n.body}`, ts: new Date().toISOString(),
        ...(agent && n.actions.length ? { request: { requestId: `ch:${n.key}`, kind: "question" as const, options: n.actions } } : {}),
        ...(n.open ? { open: n.open } : {}),
        key: `channels:${n.key}`,
      },
      trigger: "channels",
      decide: () => pushVerdict(agent ? sessionPushSource(agent.id) : { kind: "supermux" }, "request", true),
    }).catch((err) => log.warn("channels_push_failed", { err: err?.message ?? String(err) }))
  },
  // #190: handled (approved, ignored, sent, dropped, expired, re-linked): its notification comes off every device.
  clearNeedsYou: (key) => notificationLedger.cleared([`channels:${key}`], { reason: "channels" }),
  secrets: { get: (id) => channelsSecrets.get(id), put: (id, v) => channelsSecrets.put(id, v), delete: (id) => channelsSecrets.delete(id) },
  files: {
    put: async (path, meta) => {
      const bytes = readFileSync(path)
      const mime = meta.mime
      const kind = mime?.startsWith("image/") ? "photo" : mime?.startsWith("video/") ? "video" : mime?.startsWith("audio/") ? "audio" : "document"
      const r = await fileStore.put({ kind, ...(mime ? { mime } : {}), ...(meta.name ? { name: meta.name } : {}), origin: "channels", bytes })
      // Room history references it (the room view, `supermux file get`); keep it past the unreferenced-file GC.
      await fileStore.bumpRef(r.file_id)
      return r.file_id
    },
    path: async (fileId) => { const f = await fileStore.get(fileId); return f ? { path: f.path, name: f.name ?? fileId, ...(f.mime ? { mime: f.mime } : {}) } : null },
  },
  dataDir: CHANNELS_DIR,
  webhookUrl: (service, account) => { const base = exposedProxyLinksBaseUrl(); return base ? channelsHookUrl(base, service, account) : undefined },
  ownerName: () => "the owner",
  log: { info: (ev, f) => log.info(ev, f), error: (ev, f) => log.error(ev, f) },
})
for (const c of builtinConnectors({ env: process.env, dataDir: CHANNELS_DIR, log: { info: (ev, f) => log.info(ev, f), error: (ev, f) => log.error(ev, f) }, telegramRemoteControlToken: () => TG_TOKEN })) channelsCore.register(c)
// #185: WhatsApp Business shows Meta a callback URL on this broker's public origin (the relay URL can change).
{ const wab = channelsCore.connector("whatsapp_business"); if (WhatsAppBusinessConnector.is(wab)) wab.setPublicOrigin(() => exposedProxyLinksBaseUrl()) }

/** A Channels notification's button (requestId "ch:draft:<id>" / "ch:request:<id>"), answered from a device. */
async function answerChannelsNotification(requestId: string, answer: unknown, by: string): Promise<{ ok: true } | { ok: false; error: string }> {
  const [, kind, id] = requestId.split(":")
  const option = typeof answer === "object" && answer && "optionId" in answer ? String((answer as { optionId: unknown }).optionId) : String(answer ?? "")
  const actor = { kind: "owner" as const, user: OWNER, device: by }
  const r = kind === "draft" && option === "send" ? await channelsCore.draftSend(id ?? "", undefined, actor)
    : kind === "draft" && option === "drop" ? channelsCore.draftDrop(id ?? "", undefined, actor)
    : kind === "request" && option === "approve" ? await channelsCore.requestApprove(id ?? "", undefined, actor)
    : kind === "request" && option === "ignore" ? channelsCore.requestIgnore(id ?? "", actor)
    : { ok: false as const, code: "usage" as const, error: `unknown answer ${option}` }
  return r.ok ? { ok: true } : { ok: false, error: r.error }
}

// loginManager is declared here (before webChannel opts, which close over it) and
// assigned after webChannel is constructed (so its onChange can reference webChannel).
// Both closures are arrow functions that run at request/event time — well after both
// are assigned. TypeScript sees the definite-assignment gap; the nullable guard on
// webChannel inside onChange covers the window before webChannel is assigned.
let loginManager: LoginManager
const terminalManager = new TerminalManager()
const displayManager = new DisplayManager({
  providers: [new LinuxXvfbProvider(), new MacosScreenProvider()],
  onAdded: (info) => webChannel?.broadcastToAll({ type: "display_added", display: info }),
  onRemoved: (id) => webChannel?.broadcastToAll({ type: "display_removed", id }),
})
// Workspace behaviour layer: close-a-view side effects and create-for-session.
// archiveSession closes over killSession/unregisterSession/webChannel, which are
// only invoked after startup wiring.
// New tabs an app left behind (it crashed, or lost the broker) only ask what to show: none outlives a restart.
const droppedNewTabs = registry.workspaces.dropNewTabs()
if (droppedNewTabs > 0) log.info("new_tabs_dropped", { count: droppedNewTabs })
const workspaceService = new WorkspaceService(
  registry.workspaces,
  {
    archiveSession: async (id) => {
      const s = registry.get(id)
      if (!s) return
      // #151: the tab is already gone, so the session is archived whatever the kill does: never left half-alive.
      try {
        await killSession(s.id)
      } finally {
        unregisterSession(s.id)
        webChannel?.broadcastToAll({ type: "session_removed", id: s.id })
      }
    },
    onViewClosed: (e) => {
      if (e.ok) log.info("view_closed", e)
      else log.error("view_closed", e)
    },
    resumeSession: async (id) => {
      const r = await resumeFromArchive(id)
      if (!r.ok) throw new Error(r.error ?? "resume failed")
    },
    closeTerminal: async (scope, terminalId) => {
      await terminalManager.close(scope, terminalId)
    },
    // `killAllForSession` is named for the caller it was written for, but what
    // it takes is a SCOPE and what it does is exactly this: drop every viewer
    // under it, then `closeScope` the backing targets. A workspace scope is
    // one of those, and its terminals are `kind: "scratch"`, so the agent
    // branch inside it is not reached.
    closeTerminalScope: async (scope) => {
      await terminalManager.killAllForSession(scope)
    },
    stopDisplay: async (id) => {
      await displayManager.stop(id)
    },
    // Inside createForSession's transaction: a throw aborts the workspace insert.
    // Internal sessions (rpc-workers) never register a project — see the
    // matching comment on healWorkspaces above.
    ensureProject: (w) => {
      if (w.internal) return
      if (projectService.ensureLocation(w)?.created) projectCatalogDirty = true
    },
  },
  registry.db,
)

/**
 * Set when a workspace creation registered a NEW project. The creator checks it
 * after the transaction commits and broadcasts projects_changed, so a rolled-back
 * creation never announces a project that does not exist.
 */
let projectCatalogDirty = false

/**
 * projects_changed: every project plus active AND archived membership. The frame is
 * built by the web channel from the listProjectCatalog/getProjectMembership opts, so
 * this and the catalog routes can never disagree on its shape.
 */
function broadcastProjects(): void {
  webChannel?.broadcastProjects()
}

/**
 * Archive a workspace once nothing live remains in it.
 *
 * "Live" means a chat view whose session is still active/suspended, or any
 * non-chat view (terminal / editor / display). Spec §9.3 is explicit that
 * closing the last CHAT does not close the workspace — a workspace holding a
 * terminal is still a workspace. This only retires the empty shells that a
 * session archive would otherwise strand in the sidebar.
 */
function archiveWorkspaceIfEmpty(workspaceId: string): void {
  const ws = registry.workspaces.getById(workspaceId)
  if (!ws || ws.status !== "active") return
  const views = registry.workspaces.listViews(workspaceId)
  if (views.some((v) => v.kind !== "chat")) return
  const liveChat = registry.workspaces.chatSessionIds(workspaceId).some((sid) => {
    const row = registry.db
      .query("SELECT status FROM sessions WHERE id = ?")
      .get(sid) as { status?: string } | null
    return row?.status === "active" || row?.status === "suspended"
  })
  if (liveChat) return
  registry.workspaces.archive(workspaceId)
  webChannel?.broadcastToAll({ type: "workspace_removed", id: workspaceId })
}

/** Ids of every session marked internal (e.g. an rpc-worker). Workspaces and
 * projects owned by one of these are hidden from every user-facing listing. */
const internalSessionIds = (): Set<string> =>
  new Set(
    (registry.db.query("SELECT id FROM sessions WHERE internal = 1").all() as Array<{ id: string }>)
      .map((r) => r.id),
  )
/** A workspace is user-visible unless its primary session is internal. */
const isVisibleWorkspace = (w: { primary_session_id?: string | null }, internal: Set<string>) =>
  !w.primary_session_id || !internal.has(w.primary_session_id)

const toWsDto = (w: WorkspaceRecord) =>
  workspaceDto(w, registry.workspaces.listViews(w.id), projectService.resolve(w))
const wsDto = (id: string) => {
  const w = registry.workspaces.getById(id)
  return w ? toWsDto(w) : undefined
}

/** A just-created session joins or gets a workspace, then every client hears about it
 *  (workspace_added/changed before session_added, spec §9.1 step 6). The announce half of the one
 *  create path (src/core/session-manager/create-session.ts). */
function announceCreatedSession(entry: Session, opts: { workspaceId?: string; viewId?: string; inheritFrom?: string } = {}): void {
  announceCreated(sessionCreateDeps(), entry, opts)
}

/** #169 "Import sessions": made on first use (a scan reads the agents' own files, never at boot). */
let sessionImporterInstance: SessionImporter | undefined
function sessionImporter(): SessionImporter {
  return sessionImporterInstance ??= new SessionImporter({
    db,
    // The user's own Claude config, which every account that shares history links its projects/ to.
    claudeRoots: () => [claudeRoot()],
    // sessions/<pid>.json is private per config: the user's own, and each account home's.
    claudeLiveDirs: () => {
      const homes = join(STATE_DIR, "accounts", "homes", "claude")
      let accounts: string[] = []
      try { accounts = readdirSync(homes).map((a) => join(homes, a)) } catch { /* no accounts */ }
      return [claudeRoot(), ...accounts]
    },
    folderExists: (cwd) => existsSync(cwd),
    normalizeWorkdir: (cwd) => normalizeExistingWorkdir(cwd),
    createAsleep: async ({ workdir, name, agent, agentSessionId, model: recordedModel, effort, createdBy }) => {
      // The model and effort the conversation ran on, as supermux names them; an effort it didn't record is the
      // user's last pick (#161, in spawnSession), else none.
      const kind = agent as AgentKind
      const model = catalogModelId(agent, recordedModel, lookupModels(kind))
      const reasoningLevel = clampReasoningLevel(kind, lookupModels(kind), model, effort)
      const r = await spawnSession({ workdir, requestedName: name, agent: kind, model, reasoningLevel, worktree: false, asleep: true, source: { kind: "imported", agentSessionId }, createdBy })
      const agentHome = registry.get(r.session_id)?.agent_home
      if (!agentHome) throw new Error("the imported session has no agent home")
      return { id: r.session_id, name: r.name, agentHome }
    },
    discard: (sessionId) => { registry.unregister(sessionId) },
    codexRoots: () => [codexRoot()],
    opencodeDbs: () => [opencodeDbPath(process.env, home())],
    antigravityRoots: () => [antigravityRoot(home())],
    grokRoots: () => [grokRoot(process.env, home())],
    runOpencode: (args, cwd) => new Promise((done) => {
      const child = proc.spawnCommand("opencode", args, { cwd, stdio: ["ignore", "pipe", "pipe"] })
      let stdout = "", stderr = ""
      child.stdout?.on("data", (d) => { stdout += String(d) })
      child.stderr?.on("data", (d) => { stderr += String(d) })
      child.on("error", (err) => done({ code: -1, stdout, stderr: String(err) }))
      child.on("close", (code) => done({ code: code ?? -1, stdout, stderr }))
    }),
    announce: (sessionId) => {
      const entry = registry.get(sessionId)
      if (entry) announceCreatedSession(entry)
    },
    appendHistory: (sessionId, rows) => messageLog.appendMany(sessionId, rows),
    newId: (agent) => (agent === "codex" || agent === "grok" ? uuidv7() : randomUUID()),
    now: () => new Date(),
  })
}

/** main.ts's collaborators for the one create path; a function declaration, so closures built earlier can call it. */
function sessionCreateDeps(): CreateSessionDeps {
  return {
    spawn: (a) => spawnSession(a),
    getSession: (id) => registry.get(id),
    workspaceOf: (id) => (db.query("SELECT workspace_id FROM sessions WHERE id = ?").get(id) as { workspace_id: string | null } | null)?.workspace_id || undefined,
    workspaceExists: (id) => !!registry.workspaces.getById(id),
    joinWorkspace: (workspaceId, sessionId, viewId) => { workspaceService.addChatSession(workspaceId, sessionId, viewId) },
    createWorkspace: (entry) => {
      projectCatalogDirty = false
      const ws = workspaceService.createForSession({
        sessionId: entry.id,
        name: entry.name,
        workdir: entry.workdir,
        repo_root: entry.repo_root || undefined,
        base_branch: entry.base_branch || undefined,
        branch: entry.session_branch || undefined,
        sort_order: entry.sort_order,
        internal: entry.internal,
      })
      const projectsChanged = projectCatalogDirty
      projectCatalogDirty = false
      return { id: ws.id, projectsChanged }
    },
    workspaceDto: (id) => wsDto(id),
    broadcast: (frame) => webChannel?.broadcastToAll(frame),
    broadcastProjects,
    sessionFrame: (entry) => sessionAddedPayload(entry),
    sessionEffort: (entry) => sessionEffort(entry),
  }
}

function sessionAddedPayload(entry: Session) {
  return {
    id: entry.id,
    name: entry.name,
    workdir: entry.workdir,
    mute: !!entry.mute,
    connected: true,
    agent: entry.agent,
    capabilities: sessionCapabilities(entry.agent),
    model: entry.model,
    reasoningLevel: sessionEffort(entry),
    fastMode: sessionFast(entry),
    permissionMode: resolvePermissionMode(entry.agent, entry.permissionMode),
    ...sessionAccountFields(entry),
    limitWait: limitWaitFields(limitWaits.get(entry.id)),
    repo_root: entry.repo_root || undefined,
    session_branch: entry.session_branch || undefined,
    ...sessionSourceFields(entry),
    finish_job: entry.finish_job,
    user_status: entry.user_status,
    sort_order: entry.sort_order,
    draft_payload: entry.draft_payload,
    // An Agent must arrive pinned: the snapshot (getSessionsSnapshot) carries these too.
    role: entry.role,
    isDefault: entry.is_default,
    avatar: entry.role === "personal_assistant" ? avatarRev(entry.id) : undefined,
  }
}

/** Rename a session and tell every client; the workspace name follows its primary session (spec §9.5). */
async function renameSessionAndAnnounce(id: string, newName: string): Promise<void> {
  const s = registry.get(id)
  if (!s) throw new Error("session not found")
  const checked = checkSessionRename(s, newName, () => registry.takenNames())
  if (!checked.ok) throw new CreateAgentError(checked.error, checked.status, checked.code)
  newName = checked.name
  const oldName = s.name
  registry.rename(s.id, newName)
  await refreshTelegramMenu()
  webChannel?.broadcastToAll({ type: "session_renamed", id: s.id, old: oldName, new: newName })
  // Spec §9.5: the workspace name follows its primary session. Both frames
  // go out — an old client only knows the first one. propagateSessionRename
  // returns undefined when the name did not change (loop guard).
  const wsId = propagateSessionRename(registry.workspaces, s.id, newName)
  if (wsId) {
    const dto = wsDto(wsId)
    if (dto) webChannel?.broadcastToAll({ type: "workspace_changed", workspace: dto })
  }
}

function persistAgentSessionIdByName(name: string, sid: string): void {
  const s = registry.resolveName(name)
  if (s) registry.sessions.setAgentSessionId(s.id, sid)
}

/** The one Agent create path's broker half (spec §3): web, Telegram and the create_agent tool share it. */
const createAgentDeps: CreateAgentDeps = {
  muxHome: MUX_HOME,
  takenNames: () => registry.takenNames(),
  // registry.list() is active + suspended only: a folder left by archived sessions is reused.
  workdirInUse: (workdir) => registry.list().some((s) => resolve(s.workdir) === resolve(workdir)),
  assertInstalled: (provider) => assertAgentInstalled(provider),
  spawn: async (a) => {
    const r = await spawnPA({
      registry,
      id: a.id,
      name: a.name,
      agent: a.provider,
      workdir: a.workdir,
      model: a.model,
      reasoningLevel: a.reasoningLevel,
      bind: (sid: string) => server.bind(sid),
      tmuxSession: TMUX_SESSION,
      resolveEffort: (s) => sessionEffort(s),
      registerAdapter: (name, adapter, handle) => sessionManager.registerSpawnedAdapter(name, adapter, handle),
      onCodexSessionId: (brokerSessionId, sid) => {
        if (registry.get(brokerSessionId)) registry.sessions.setAgentSessionId(brokerSessionId, sid)
      },
      onCursorSessionId: persistAgentSessionIdByName,
      onOpenCodeSessionId: persistAgentSessionIdByName,
      onGrokSessionId: persistAgentSessionIdByName,
      onAntigravitySessionId: persistAgentSessionIdByName,
      onClaudeSessionId: persistAgentSessionIdByName,
      // Every Agent spawn resolves inbound files (the Telegram path used to omit this).
      resolveAttachment: resolveAttachmentPath,
    })
    return { id: r.id, name: r.name }
  },
  announce: async (id) => {
    const entry = registry.get(id)
    await refreshTelegramMenu()
    if (entry) announceCreatedSession(entry)
  },
  greet: (id, name) => { void greetNewAgent(id, name) },
}

/** A new Agent's first turn: it says hello in the user's language. Not in the message log, so the
 *  chat opens with the Agent's own greeting. chat_id "web" routes the answer to its visible chat. */
async function greetNewAgent(id: string, name: string): Promise<void> {
  try {
    if (!(await sessionManager.waitDeliverable(id, 60_000))) return
    const r = await sessionManager.deliver(id, agentGreetingPrompt(name, messageLog.recentUserTexts(8)), { channel: "web", chat_id: "web", message_id: `greet-${id}` })
    if (!r.ok) log.warn("agent_greet_not_delivered", { id, reason: (r as { reason?: string }).reason })
  } catch (err: any) {
    log.warn("agent_greet_failed", { id, err: err?.message ?? String(err) })
  }
}

function spawnLoginProc(kind: string) {
  // Per-kind command lines live in each agents/<kind>/auth.ts; this stays a
  // generic runner. null descriptor = the kind has no CLI device login.
  const spec = loginSpawnCommands[kind as AgentKind]?.() ?? null
  let outCb: (c: string) => void = () => {}
  let exitCb: (code: number | null) => void = () => {}
  if (!spec) {
    queueMicrotask(() => { outCb(`no device login for ${kind}`); exitCb(127) })
    return { onStdout: (cb: (c: string) => void) => { outCb = cb }, onExit: (cb: (code: number | null) => void) => { exitCb = cb }, kill: () => {}, write: () => {} }
  }
  const { cmd, args, cwd } = spec
  const detached = spec.detached ?? false
  const env = spec.env ?? ({ ...process.env } as Record<string, string>)
  let cleaned = false
  const cleanup = () => {
    if (cleaned) return
    cleaned = true
    try { spec.cleanup?.() } catch (err: any) { log.warn("login_cleanup_failed", { kind, err: err?.message ?? String(err) }) }
  }
  // Windows PTY logins (claude, agy): the account login's ConPTY spawner.
  if (spec.conpty) return conptyLoginProc(spec, env, cleanup, (err) => log.warn("login_spawn_failed", { kind, cmd, err }))
  let child: ChildProcess
  try {
    // The launcher spawner equals a plain spawn on POSIX and only wraps the
    // Windows shim formats (.cmd/.ps1) — safe for every kind. PTY needs are
    // met inside the descriptor's own command line (`script`; a ConPTY above on Windows).
    child = spawnCommand(cmd, args, { env, detached, ...(cwd ? { cwd } : {}) })
  } catch (err: any) {
    // Missing binary (ENOENT) etc — report failure instead of crashing the broker.
    cleanup()
    log.warn("login_spawn_failed", { kind, cmd, err: err?.message ?? String(err) })
    queueMicrotask(() => { outCb(`${cmd} is not available: ${err?.message ?? err}`); exitCb(127) })
    return { onStdout: (cb: (c: string) => void) => { outCb = cb }, onExit: (cb: (code: number | null) => void) => { exitCb = cb }, kill: () => {}, write: () => {} }
  }
  // Async spawn errors (rare path) must also not throw unhandled.
  child.on("error", (err: any) => { cleanup(); outCb(`${cmd} error: ${err?.message ?? err}`); exitCb(1) })
  child.on("exit", cleanup)
  return {
    onStdout: (cb: (c: string) => void) => {
      outCb = cb
      child.stdout?.on("data", (d) => cb(d.toString()))
      child.stderr?.on("data", (d) => cb(d.toString()))
    },
    onExit: (cb: (code: number | null) => void) => { exitCb = cb; child.on("exit", cb) },
    // The CLI and what it started: its group when detached, its tree on Windows (a .cmd shim's cmd.exe is the root).
    kill: () => {
      if (child.pid) proc.killTree(child.pid)
      else try { child.kill() } catch {}
    },
    write: (data: string) => { try { child.stdin?.write(data) } catch {} },
  }
}

// Secret gating the localhost-only /internal/agent-hook endpoint (embedded in
// the Claude hook curl URLs). Stable across restarts — Claude Code snapshots
// hook config at CLI startup, so rotating this per boot would silently 403 the
// hooks of every session that outlives a restart, freezing their status at
// "idle". Generated once, persisted next to the hooks file it's embedded in.
const INTERNAL_SECRET = randomBytes(24).toString("hex")

// In-app update checker. Kill switch MUX_UPDATE_CHECK=0 → no checker at all
// (the web routes then report disabled). Otherwise it polls versions.json on a
// boot-jittered interval; failures are recorded as lastError, never thrown, so a
// refused/offline update host can't crash the broker. Surfaced to the PWA via
// the web channel's /api/update/* routes; stopped in gracefulShutdown.
const updateChecker = process.env.MUX_UPDATE_CHECK === "0" ? null : new UpdateChecker({
  url: process.env.MUX_UPDATE_URL ?? "https://supermux.dev/versions.json",
  currentVersion: BUILD_VERSION,
  commit: BUILD_COMMIT,
  mode: detectUpdateMode(),
})
updateChecker?.start()

// Read status: a session is "read" up to its newest message whenever a device
// is actively viewing it. advanceRead persists last_read_at and broadcasts
// session_read to every client — idempotent, so it no-ops when nothing changed.
const advanceRead = makeReadAdvancer({
  sessions: registry.sessions,
  messages: messageLog,
  broadcast: (frame) => {
    webChannel?.broadcastToAll(frame)
    // #190: read here, so its notifications come off every other device (not the ones looking at it: they did it).
    notificationLedger.cleared([`chat:${frame.session}`], { except: viewingTracker.presentDevicesFor(frame.session), reason: "read" })
  },
})

// Host identity (Ed25519 keypair, derived hostId) + one-time pairing claims.
const hostIdentity = loadOrCreateHostKey(HOST_KEY_FILE)
const claimStore = new ClaimStore()
setInterval(() => claimStore.sweep(), 60_000).unref()
const hostPlatform = host.os() === "darwin" ? "macos" : host.windows() ? "windows" : "linux"
const advertisedHostName = process.env.MUX_HOST_NAME?.trim() || hostname()

// Relay data plane (frp, in-process). Fresh native CLI + desktop setups enable the hosted
// relay by default; an empty/absent MUX_RELAY_DOMAIN keeps the broker LAN-only.
// The provider boundary still permits custom/self-hosted relay implementations.
const relayProvider = process.env.MUX_RELAY_DOMAIN
  ? new FrpRelayProvider({
      identity: hostIdentity,
      relayBase: process.env.MUX_RELAY_BASE ?? `https://control.${process.env.MUX_RELAY_DOMAIN}`,
      relayDomain: process.env.MUX_RELAY_DOMAIN,
      localPort: MUX_WEB_PORT ?? 9898,
      getNonce: async (signal) => {
        const r = await fetch(`${process.env.MUX_RELAY_BASE ?? `https://control.${process.env.MUX_RELAY_DOMAIN}`}/relay/nonce`, { signal })
        return ((await r.json()) as { nonce: string }).nonce
      },
      ...(process.env.MUX_RELAY_FRPS_PORT ? { serverPort: Number(process.env.MUX_RELAY_FRPS_PORT) } : {}),
      // The tunnel runs in-process (@supermux/frp-client): no frpc binary, which Windows Defender
      // quarantines as PUA:Win32/FRProxy. It verifies the relay's certificate; MUX_RELAY_TLS_VERIFY=0
      // skips that for a self-hosted frps without a real one. http_proxy is honoured as frpc did.
      start: embeddedFrpc({ verifyTls: process.env.MUX_RELAY_TLS_VERIFY !== "0", httpProxy: process.env.http_proxy || undefined, log: relayLog }),
      log: relayLog,
    })
  : new NullRelayProvider()
void relayProvider.start()

function exposedProxyLinksBaseUrl(): string | undefined {
  return exposedLinksPublicUrl({
    hostId: hostIdentity.hostId,
    relayDomain: process.env.MUX_RELAY_DOMAIN,
    relayUrl: relayProvider.status().relayUrl,
    publicUrl: process.env.MUX_WEB_PUBLIC_URL,
  })
}

if (MUX_WEB_PORT && MUX_WEB_PUBLIC_URL) {
  // One install job per agent; "installed" is re-probed (binary on PATH) after
  // the installer exits. Referenced lazily by the startAgentInstall closures.
  const installManager = createInstallManager({
    isInstalled: (kind) => detectAgent(kind, { hasBinary, resolveBinary: (bin: string) => resolveCommand([bin], process.env, host.os()), fileExists: existsSync }, { home: home() }).installed,
    // Windows: an installer that set the user PATH (codex, cursor, …) changed only the registry —
    // fold its dirs into ours so detection and new sessions/terminals see the agent, no restart.
    refreshPath: async () => {
      const added = await refreshPathFromRegistry(process.env, readRegistryPath)
      if (added.length) log.info("agent_install_path_refreshed", { added })
    },
    // A new agent joins the launcher's catalog: discover its models, then announce either way.
    onSettled: (kind) => {
      void refreshAgentModels(kind).finally(() => announceAgentModelsChanged([kind]))
    },
  })
  const ttsAudio = new TtsAudioStreams()
  // One long-lived store so its parsed-records cache survives across requests.
  const proxyDeviceStore = new DeviceStore(DEVICES_FILE)
  // Voice transcription: pluggable STT engine (when audio) → optional agent cleanup →
  // composer-ready text. A named function rather than inline in the WebChannel options because
  // a streamed dictation's Stop runs the same pipeline for engines too slow for live passes.
  const transcribeVoice: NonNullable<WebChannelOpts["transcribe"]> = async (sessionId, input) => {
    // The session id is OPTIONAL (id-less /transcribe is used by the pre-spawn launcher). When
    // present it enriches the cleanup with prior messages + the session's agent skills; when
    // absent the cleanup still runs off the draft + global glossary/engine/model.
    const s = sessionId ? registry.get(sessionId) : undefined
    const cfg = settings.getAppConfig(appConfigEnv)
    let draft = input.draft ?? ""
    let sttMs = 0
    let sttEngine = "client"
    let prefersCleanup = true
    if (input.partial) {
      // A live dictation pass: the text so far + the audio since the last pass → the complete
      // text (`full: true`), which the client puts in place of everything dictated.
      // No silence probe (the next pass or Stop will catch a dead mic), no whisper fallback (it
      // would take longer than the user's next pause). A slow engine declines outright.
      const engine = cfg.voiceSttEngine ?? VOICE_STT_ENGINE
      if (!input.audioPath || !livePartialsUsable(engine)) return { text: "", skipped: true }
      const currentText = input.previousText ?? ""
      const lang = cfg.voiceLanguages?.length === 1 ? cfg.voiceLanguages[0] : cfg.whisperLang
      const t0 = Date.now()
      // Transcribe only the new audio when the engine can cut, and append it to the text so far;
      // otherwise the whole recording is the text. (A gpt-realtime merge that also applied
      // spoken edits was tried and dropped 2026-10-11: like every conversational model it
      // INVENTS sentences for clips with little or no speech in them.)
      const r = await runStt(input.audioPath, {
        engine,
        lang,
        languages: cfg.voiceLanguages,
        keyterms: cfg.voiceCleanupGlossary,
        fromMs: input.fromMs,
        previousText: currentText,
        stream: input.dictationId,
        endStream: input.final,
        fallback: false,
      })
      const cut = (r.fromMs ?? 0) > 0
      const text = cut ? joinContinuation(currentText, r.text) : r.text
      // What this pass added, for the client's spoken-edit check (`/transcribe/edit`).
      const added = cut ? text.slice(currentText.trim().length).trim() : ""
      log.info("voice_transcribe_partial", { sessionId: sessionId ?? null, dictationId: input.dictationId ?? null, final: input.final ?? false, mode: cut ? "append" : "whole", sttEngine: r.engine, ms: Date.now() - t0, chars: text.length, fromMs: r.fromMs ?? 0, durationMs: r.durationMs ?? null })
      return {
        text,
        full: true,
        ...(added ? { added } : {}),
        ...(r.durationMs !== undefined ? { durationMs: r.durationMs } : {}),
      }
    }
    if (input.audioPath) {
      // A cut-off mic uploads exact zeros, and STT models invent a sentence from silence —
      // answer "" (the client shows "Didn't catch that") instead of made-up text. Measured in
      // parallel with the STT call so real speech pays no extra latency.
      const silent = isDigitalSilence(input.audioPath)
      const t0 = Date.now()
      const stt = runStt(input.audioPath, {
        engine: cfg.voiceSttEngine ?? VOICE_STT_ENGINE,
        // whisper-specific knobs stay on app-config until engines grow their own model fields
        model: cfg.whisperModel,
        // Single-language engines get a pin only when the user dictates in exactly one
        // language; with several (e.g. tr + en) they auto-detect, and codex-realtime gets the
        // whole list as a prompt hint instead.
        lang: cfg.voiceLanguages?.length === 1 ? cfg.voiceLanguages[0] : cfg.whisperLang,
        languages: cfg.voiceLanguages,
        // claude-voice biases recognition with the voice glossary (x-config-keyterms);
        // codex-realtime puts it in its transcription prompt.
        keyterms: cfg.voiceCleanupGlossary,
      })
      if (await silent) {
        stt.catch(() => {})
        log.warn("voice_transcribe_silent", { sessionId: sessionId ?? null, note: "all-zero audio — client mic likely denied or held by another app" })
        return { text: "" }
      }
      const r = await stt
      sttMs = Date.now() - t0
      draft = r.text
      sttEngine = r.fellBack ? `${r.engine}(fallback)` : r.engine
      prefersCleanup = r.prefersCleanup
    }
    if (!draft.trim()) { log.info("voice_transcribe_empty", { sessionId: sessionId ?? null, sttEngine, sttMs }); return { text: "" } }
    const skills = s ? commandRegistry.get(s.name).filter((c) => c.family === "agent").map((c) => c.name) : []
    const messages = sessionId ? messageLog.get(s?.id ?? sessionId, 10) : []
    const payload = buildVoicePayload(draft, messages, skills)
    // Client-side STT drafts (no audioPath) always go through cleanup; engine-produced
    // drafts honor prefersCleanup (whisper: true; codex-realtime / claude-voice / cursor-stt: false).
    if (!prefersCleanup) {
      log.info("voice_transcribe_out", { sessionId: sessionId ?? null, draft, text: draft, sttMs, cleanupMs: 0, sttEngine, cleanupEngine: "skipped" })
      return { text: draft }
    }
    log.info("voice_transcribe_in", { sessionId: sessionId ?? null, sttEngine, draft, sttMs, ctxMsgs: messages.length, skills, model: cfg.voiceCleanupModel ?? VOICE_CLEANUP_MODEL })
    try {
      const t1 = Date.now()
      const out = await cleanupDraft(
        { draft, recentMessages: payload.context.recentMessages, skills, glossary: cfg.voiceCleanupGlossary ?? [] },
        { engine: cfg.voiceCleanupEngine, model: cfg.voiceCleanupModel },
      )
      const cleanupMs = Date.now() - t1
      const text = out.text || draft
      log.info("voice_transcribe_out", { sessionId: sessionId ?? null, draft, text, sttMs, cleanupMs, sttEngine, cleanupEngine: out.engine, model: cfg.voiceCleanupModel ?? VOICE_CLEANUP_MODEL })
      return { text }
    } catch (e) {
      log.warn("voice_cleanup_failed", { sessionId: sessionId ?? null, draft, sttMs, sttEngine, err: String(e) })
      return { text: draft, degraded: true }
    }
  }
  webChannel = new WebChannel({
    sessionName: (id) => registry.get(id)?.name,
    updateChecker,
    perf: perfLog,
    getHostInfo: () => ({
      hostId: hostIdentity.hostId,
      name: advertisedHostName,
      platform: hostPlatform,
      version: BUILD_VERSION,
      protocolVersion: 1,
      build: versionString(),
      mode: detectInstallMode(),
      managedBy: process.env.MUX_MANAGED_BY || undefined,
      stateDir: STATE_DIR,
      // Kept for desktops that predate `requirements`.
      gitAvailable: gitRequirement.ok,
      requirements: gitRequirement.requirements(),
      keepAwake: keepAwake.state(),
      checkoutMoved: checkoutWatch?.current(),
    }),
    getHostRequirements: () => gitRequirement.requirements(),
    installGit: () => gitInstaller.install(),
    getKeepAwake: () => keepAwake.state(),
    telemetry: {
      record: (event, props) => telemetry.record(event, props),
      getState: () => telemetryState(),
      setEnabled: (enabled) => {
        settings.set(SETTINGS_KEY_TELEMETRY, mergeTelemetrySetting(settings.get(SETTINGS_KEY_TELEMETRY), { enabled }))
        const state = telemetryState()
        if (!state.enabled) telemetry.onDisabled()
        return state
      },
      recent: () => telemetry.recent(),
    },
    setKeepAwake: (patch) => keepAwake.update(settings.setKeepAwake(patch, process.env)),
    claimStore,
    // #79: a service calling a connector back (Meta's webhook); the connector verifies the service's signature.
    channelsWebhook: (service, account, req) => channelsCore.webhook(service, account, req),
    // CSRF trusts this as a second allowed Origin for cookie browsers on the
    // hosted relay. Prefer the live online URL, but fall back to the
    // deterministic host URL whenever MUX_RELAY_DOMAIN is set — the tunnel can be
    // mid-reconnect (status.state !== "online", relayUrl cleared) while a
    // browser still POSTs from https://h-<hostId>.relay… and must not get
    // "bad origin". Same fallback as exposedLinksPublicUrl.
    getRelayUrl: () =>
      relayProvider.status().relayUrl
      ?? (process.env.MUX_RELAY_DOMAIN
        ? hostRelayUrl(hostIdentity.hostId, process.env.MUX_RELAY_DOMAIN)
        : undefined),
    port: MUX_WEB_PORT,
    devicesFile: DEVICES_FILE,
    publicUrl: MUX_WEB_PUBLIC_URL,
    staticDir: STATIC_DIR,
    staticEmbedded: EMBEDDED_STATIC,
    internalSecret: INTERNAL_SECRET,
    stopToken: STOP_TOKEN,
    onStopRequest: () => { void gracefulShutdown("stop-request") },
    // `supermux connect --restart`: under whatever runs this broker (systemd, launchd, the desktop app's task).
    onRestartRequest: () => restartService(),
    // The desktop app's Restart (it restarts this broker itself): its stop, coming next, leaves the agents running.
    onExpectRestart: () => expectRestart(),
    getCuratorSettings: () => ({ config: settings.getCurator(), nextRun: curatorScheduler?.nextRun()?.toISOString() ?? null }),
    setCuratorSettings: (cfg) => {
      const c = parseCuratorConfig(cfg, settings.getCurator())
      settings.setCurator(c)
      curatorScheduler?.reconfigure(c)
      return { config: c, nextRun: curatorScheduler?.nextRun()?.toISOString() ?? null }
    },
    runCuratorNow: () => runCuratorNow(),
    getEditorConfig: () => settings.getEditorConfig(),
    getEditorSettings: () => ({ lsp: { servers: listLspServerSettingsRows(settings.getEditorConfig()) } }),
    setEditorSettings: (patch) => {
      settings.setEditorConfig(patch as import("./core/settings/editor-config").EditorConfig)
      return { lsp: { servers: listLspServerSettingsRows(settings.getEditorConfig()) } }
    },
    installEditorLspServer: async (serverId) => {
      const cfg = settings.getEditorConfig()
      const spec = getServerById(serverId, cfg)
      if (!spec?.install) return { ok: false, lines: ["not installable"] }
      const result = await runInstallToCompletion(spec.install)
      const ok = result.ok && isServerInstalled(spec)
      return { ok, lines: result.lines }
    },
    addCustomEditorLspServer: (body) => {
      try {
        const o = (body ?? {}) as Record<string, unknown>
        settings.addCustomLspServer(String(o.id ?? ""), {
          label: o.label,
          command: o.command,
          args: o.args,
          extensions: o.extensions,
          languageId: o.languageId,
          installCmd: o.installCmd,
        } as import("./core/settings/editor-config").CustomLspServerDef)
        return { ok: true, lsp: { servers: listLspServerSettingsRows(settings.getEditorConfig()) } }
      } catch (e: any) {
        return { ok: false, error: e?.message ?? "invalid server" }
      }
    },
    removeCustomEditorLspServer: (serverId) => {
      try {
        settings.removeCustomLspServer(serverId)
        return { ok: true, lsp: { servers: listLspServerSettingsRows(settings.getEditorConfig()) } }
      } catch (e: any) {
        return { ok: false, error: e?.message ?? "not found" }
      }
    },
    listChatIds: () =>
      (db.query("SELECT DISTINCT chat_id FROM messages WHERE chat_id LIKE 'web:%' ORDER BY chat_id").all() as { chat_id: string }[]).map((r) => r.chat_id),
    getSessionsSnapshot: () => {
      gitStatusService.sync(gitServiceSessions())
      return registry.listVisible().map((s) => ({
        id: s.id,
        name: s.name,
        workdir: s.workdir,
        mute: !!s.mute,
        connected: !!s.connected,
        agent: s.agent,
        capabilities: sessionCapabilities(s.agent),
        role: s.role,
        isDefault: s.is_default,
        avatar: s.role === "personal_assistant" ? avatarRev(s.id) : undefined,
        model: s.model,
        reasoningLevel: s.reasoningLevel,
        fastMode: sessionFast(s),
        permissionMode: resolvePermissionMode(s.agent, s.permissionMode),
        ...sessionAccountFields(s),
        limitWait: limitWaitFields(limitWaits.get(s.id)),
        context: contextUsage.get(s.id),
        compactAdvice: compactAdvisor.current(s.id),
        status: s.status,
        session_branch: s.session_branch || undefined,
        repo_root: s.repo_root || undefined,
        ...sessionSourceFields(s),
        git: gitStatusService.get(s.id),
        finish_job: s.finish_job,
        user_status: s.user_status,
        sort_order: s.sort_order,
        draft_payload: s.draft_payload,
      }))
    },
    getSessionLog: (id, limit) => {
      const s = registry.get(id)
      return messageLog.get(s?.id ?? id, limit)
    },
    // A message stored before attachments carried sizes gets them on its first request: the
    // file's header is read once (FileStore remembers it) and the answer carries it.
    enrichAttachments: async (entries) => {
      const withFiles = entries as Array<{ attachments?: Array<{ file_id: string }> }>
      await fileStore.ensureMediaMeta(withFiles.flatMap((e) => e.attachments?.map((a) => a.file_id) ?? []))
      for (const e of withFiles) if (e.attachments?.length) e.attachments = fileStore.withMediaMeta(e.attachments)
    },
    getSessionActivity: (id) => {
      const s = registry.get(id)
      return s ? activityStore.get(s.id) : []
    },
    compactSession: (id, note, actor) => compactSession(id, note, actor),
    getSessionContext: async (id) => {
      const s = registry.get(id)
      if (!s) return undefined
      // #144: the core adapter asks its agent what fills the window and counts the tools this chat started.
      const adapter = sessionManager.adapterFor(s.id) as unknown as {
        contextBreakdown?: () => Promise<import("../packages/supermux-core/src/types.js").ContextBreakdown | undefined>
        toolUses?: Map<string, number>
      } | undefined
      const breakdown = await adapter?.contextBreakdown?.()
      const used = [...(adapter?.toolUses ?? new Map<string, number>())].map(([name, count]) => ({ name, count })).sort((a, b) => b.count - a.count)
      return { ...(contextUsage.has(s.id) ? { context: contextUsage.get(s.id) } : {}), ...(breakdown ? { breakdown } : {}), used }
    },
    getSessionAgentState: (id) => {
      const s = registry.get(id)
      const st = s ? agentStateStore.get(s.id) : { phase: "idle" as const, since: 0 }
      const { type: _type, session: _session, ...payload } = agentStateFrame(s?.id ?? id, st)
      return payload
    },
    getSessionBgTasks: (id) => {
      const s = registry.get(id)
      return s ? bgTaskStore.get(s.id) : []
    },
    getSessionSubagents: (id) => {
      const s = registry.get(id)
      return s ? subagentStore.get(s.id) : []
    },
    getSessionCouncils: (id) => councils.forCaller(id),
    messageSubagent: (id, subagentId, text) => messageSubagent(id, subagentId, text),
    stopSubagent: (id, subagentId) => stopSubagent(id, subagentId),
    endCouncil: async (councilId) => {
      if (!councilStore.get(councilId)) return { ok: false, status: 404, error: "council not found" }
      try {
        await councils.end(councilId, "user")
        return { ok: true }
      } catch (err) {
        return { ok: false, status: 409, error: err instanceof Error ? err.message : String(err) }
      }
    },
    getSessionCommands: (id) => {
      const s = registry.get(id)
      return s ? commandRegistry.get(s.name) : []
    },
    getSessionCommandsResolved: (id) => {
      const s = registry.get(id)
      return s ? commandRegistry.isResolved(s.name) : false
    },
    previewAgentCommands: async ({ agent, workdir }) => {
      const kind = agent as import("./core/agents/types").AgentKind
      return commandRegistry.preview({
        kind,
        workdir,
        agentContext: agentModules[kind]?.commandContext?.({ sessionName: "__preview__", kindAdapters: () => adaptersOfKind(kind) }),
      })
    },
    onAgentHook: (_event, _body) => {},
    setMute: (id, muted) => {
      const s = registry.get(id)
      if (s) registry.setMuted(s.id, muted)
    },
    onSendFromWeb: () => {},                                // wired below via webChannel.on('inbound')
    fileStore,
    userPrefs: userPrefs(),
    effortPicked,
    replyAlerts: (id) => pushVerdict(sessionPushSource(id), "reply").send,
    notificationPrefs: {
      get: () => notificationPrefs.get(OWNER),
      apply: (patch, by) => {
        const prefs = notificationPrefs.apply(OWNER, patch, by)
        // Older apps only know `mute`: a session at Off reads as muted, any other level as not.
        for (const id of Object.keys(patch.session ?? {})) {
          const muted = prefs.overrides.session[id] === "off"
          if (!!registry.get(id)?.mute !== muted) {
            registry.mirrorMuted(id, muted)
            webChannel?.broadcastToAll({ type: "session_state", session: id, mute: muted })
          }
        }
        return prefs
      },
    },
    htmlPages,
    findCard: (session, id) => messageLog.findCard(session, id),
    pushStore,
    deviceTokenStore,
    relayUrl,
    vapidPublicKey: vapid.publicKey,
    viewingTracker,
    getReads: () => registry.sessions.allReads(),
    getDrafts: () => registry.sessions.allDrafts(),
    setDraft: (id, text) => registry.sessions.setDraft(id, text),
    markRead: (id) => advanceRead(id),
    // #190: a notification tapped or swiped away on [device] comes off the others; the clears it missed, on connect.
    notificationsSeen: (device, keys) => notificationLedger.cleared(keys, { except: [device], reason: "seen" }),
    takeNotificationClears: (device) => notificationLedger.takeForConnect(device),
    getModels: (agent) => modelCache.get(agent).map((m) => ({ id: m.id, displayName: m.displayName })),
    refreshModels: (agent) => refreshAgentModels(agent),
    switchModel: async (id, model, applyNow) => {
      const s = registry.get(id)
      if (!s) return { ok: false, error: "session not found" }
      return switchSessionModel(s.id, model, { applyNow })
    },
    getSessionReasoningLevels: (id) => {
      const s = registry.get(id)
      if (!s) return undefined
      const models = lookupModels(s.agent)
      const levels = supportedReasoningLevels(s.agent, models, s.model)
      if (!shouldShowReasoningControl(s.agent, models, s.model)) {
        return { agent: s.agent, current: sessionEffort(s), levels: [], visible: false }
      }
      return {
        agent: s.agent,
        current: sessionEffort(s),
        levels,
        visible: true,
      }
    },
    switchReasoningLevel: async (id, reasoningLevel, applyNow) => {
      const s = registry.get(id)
      if (!s) return { ok: false, error: "session not found" }
      return switchSessionReasoningLevel(s.id, reasoningLevel, { applyNow })
    },
    switchFastMode: async (id, fastMode) => {
      const s = registry.get(id)
      if (!s) return { ok: false, error: "session not found" }
      return sessionManager.applyConfig(s.id, { fast: fastMode })
    },
    switchPermissionMode: async (id, mode) => {
      const s = registry.get(id)
      if (!s) return { ok: false, error: "session not found" }
      return sessionManager.switchPermissionMode(s.id, mode)
    },
    getSessionRequests: (id) => {
      const s = registry.get(id)
      const adapter = s ? sessionManager.adapterFor(s.id) : undefined
      return adapter?.openRequests?.() ?? []
    },
    channelsRoute: async (req, path, method, device) => {
      // Throwaway/test brokers only: play "the other people" in a Loopback chat (the manual e2e drives this).
      if (path === "/channels/debug/loopback" && method === "POST" && (process.env.MUX_TEST_BROKER === "1" || process.env.MUX_CHANNELS_LOOPBACK === "1")) {
        const lb = channelsCore.connector("loopback") as LoopbackConnector | undefined
        if (!lb) return new Response(JSON.stringify({ error: "no loopback" }), { status: 503 })
        const b = await req.json().catch(() => ({})) as any
        if (b.add_chat) lb.addChat(String(b.account), b.add_chat)
        const ext = b.text !== undefined ? lb.inject(String(b.account), String(b.chat), b) : null
        if (b.edit) lb.injectEdit(String(b.account), String(b.chat), String(b.edit.ext_id), String(b.edit.text))
        if (b.fail !== undefined) lb.setFailure(String(b.account), b.fail ?? undefined)
        await channelsCore.idle(); await channelsCore.flushWakes()
        return new Response(JSON.stringify({ ok: true, ext_id: ext, sent: lb.sent }), { headers: { "content-type": "application/json" } })
      }
      return channelsRoute(channelsCore, req, path, method, { kind: "owner", user: OWNER, device })
    },
    respondRequest: async (sessionId, requestId, answer, who) => {
      // #79: a Channels draft or stranger request answered from its notification (Send / Drop, Let in / Ignore).
      if (requestId.startsWith("ch:")) return answerChannelsNotification(requestId, answer, who?.by ?? "notification")
      const s = registry.get(sessionId)
      if (!s) return { ok: false, error: "session not found" }
      const adapter = sessionManager.adapterFor(s.id)
      if (!adapter?.respondRequest) return { ok: false, error: "session cannot answer requests" }
      if (who?.by) answeredBy.note(s.id, requestId, who.by)
      try {
        await adapter.respondRequest(requestId, answer as import("./core/agents/types").RequestAnswerInput)
        return { ok: true }
      } catch (err) {
        return { ok: false, error: err instanceof Error ? err.message : String(err) }
      }
    },
    getAgentModels: () => {
      const installed = detectAgentStatuses().filter((s) => s.installed).map((s) => s.kind as AgentKind)
      // An installed agent with nothing cached yet (boot discovery failed): retry in the
      // background; a non-empty result announces agent_models_changed and clients refetch.
      for (const kind of installed) if (lookupModels(kind).length === 0) void refreshAgentModels(kind)
      return buildAgentModels(installed, lookupModels, (agent) => lastEffort(userPrefs(), OWNER, agent))
    },
    getReasoningLevels: (agent, model) => {
      const models = lookupModels(agent)
      const visible = shouldShowReasoningControl(agent, models, model)
      return { agent, levels: visible ? supportedReasoningLevels(agent, models, model) : [], visible }
    },
    hasInboundMessage: (sessionId, chatId, messageId) => !!messageLog.findByChannelMessageId(sessionId, chatId, messageId),
    getSessionAgent: (id) => {
      const s = registry.get(id)
      if (!s) return undefined
      return { agent: s.agent, model: s.model, reasoningLevel: sessionEffort(s) }
    },
    interruptSession: async (id) => {
      const s = registry.get(id)
      if (!s) return { ok: false, reason: "session not found" }
      return interruptSessionById(s.id)
    },
    finishSession: async (id, req) => finishSessionById(id, req),
    finishReadiness: (id) => finishReadinessById(id),
    listImportable: (agent, days) => sessionImporter().list(agent, { days }),
    importSessions: (agent, ids, createdBy) => sessionImporter().import(agent, ids, createdBy),
    spawnSession: async (args) => {
      // Card #75: one trace per start, the app's own when it sent one.
      const trace = startTraces.begin(args.perfTrace)
      startTraces.mark(trace, "request", { via: "launcher", agent: args.agent ?? AgentKind.Claude, model: args.model, worktree: args.worktree !== false, firstMessage: !!args.firstMessage?.trim(), attachments: args.firstAttachments?.length ?? 0, device: args.device })
      const t0 = performance.now()
      const created = await createSessionWithWorkspace({
        workdir: args.workdir,
        name: args.name,
        agent: args.agent,
        model: args.model,
        reasoningLevel: args.reasoningLevel,
        permissionMode: args.permissionMode,
        account: args.account,
        worktree: args.worktree,
        baseBranch: args.baseBranch,
        inheritFrom: args.inheritFrom,
        workspaceId: args.workspaceId,
        viewId: args.viewId,
        perfTrace: trace,
        // Card #75: answered as soon as the session exists; its agent starts on the wake below.
        asleep: true,
        source: args.source,
        createdBy: args.createdBy,
      }).catch((err) => {
        startTraces.mark(trace, "failed", { ms: msSince(t0), err: String(err).slice(0, 200) })
        throw err
      })
      startTraces.mark(trace, "created", { ms: msSince(t0), session: created.id, workdir: created.workdir })
      // The first turn, after session_added (the create path sent it) so the client already has the
      // row when message_append lands: logged now under the app's own id, then handed to the
      // session's chain, which wakes it. It may carry files (uploaded before the create). Without a
      // first message the session is woken anyway, as a launched session always started. The
      // launcher waits for neither; a wake that fails is said in the chat by the chain.
      if (registry.get(created.id)) {
        const first = args.firstMessage?.trim()
        if (first || args.firstAttachments?.length) {
          void routeWebInbound({
            channel: "web",
            chat_id: "web",
            message_id: args.firstMessageId ?? `web-${randomUUID()}`,
            user: args.device ?? "web",
            user_id: args.device ?? "web",
            ts: new Date().toISOString(),
            text: first,
            target_session_id: created.id,
            ...(args.firstAttachments?.length ? { attachments: args.firstAttachments } : {}),
          }).catch((err) => log.warn("spawn_first_message_failed", { id: created.id, reason: String(err) }))
        } else {
          void sessionChain.wake(created.id).catch(() => {})
        }
      }
      return created
    },
    createDraft: async (args) => {
      // Drafts have no process, so they never get a tmux window; a unique
      // DISPLAY name is all we need. Derive one exactly like the spawn path
      // (requestedName ?? deriveName(workdir)) and uniquify against every
      // taken name plus outstanding reservations so a draft can't collide
      // with a live session or an in-flight spawn.
      const base = args.name ?? deriveName(args.workdir)
      const name = ensureUnique(base, registry.takenNames())
      const draftPayload = args.draftPayload as import("./core/session-manager/types").DraftPayload | undefined
      const s = registry.sessions.register({
        name,
        agent: (args.agent ?? "claude"),
        workdir: args.workdir,
        pid: 0,
        model: args.model,
        reasoningLevel: args.reasoningLevel,
        user_status: "draft",
        draft_payload: draftPayload,
      })
      // Hold attachment refs while the draft exists (released on kill/start).
      bumpDraftAttachmentRefs(draftPayload)
      await refreshTelegramMenu()
      webChannel?.broadcastToAll({
        type: "session_added",
        session: {
          id: s.id,
          name: s.name,
          workdir: s.workdir,
          mute: !!s.mute,
          connected: false,
          agent: s.agent,
          capabilities: sessionCapabilities(s.agent),
          model: s.model,
          reasoningLevel: sessionEffort(s),
          fastMode: sessionFast(s),

          permissionMode: resolvePermissionMode(s.agent, s.permissionMode),

          ...sessionAccountFields(s),
          repo_root: s.repo_root || undefined,
          session_branch: s.session_branch || undefined,
          finish_job: s.finish_job,
          user_status: s.user_status,
          sort_order: s.sort_order,
          draft_payload: s.draft_payload,
        },
      })
      return { id: s.id, name: s.name, workdir: s.workdir, agent: s.agent }
    },
    createAgent: (args) => createAgent(createAgentDeps, args),
    agentAvatarChanged: (id) => announceAgentAvatar(id),
    listPAs: () => registry.listPAs().map((s) => ({
      id: s.id,
      name: s.name,
      workdir: s.workdir,
      mute: !!s.mute,
      connected: !!s.connected,
      agent: s.agent,
      role: s.role,
      isDefault: s.is_default,
      avatar: avatarRev(s.id),
      model: s.model,
      reasoningLevel: s.reasoningLevel,
      status: s.status,
      user_status: s.user_status,
      sort_order: s.sort_order,
    })),
    updatePA: (key, patch) => updateAgent({
      find: (k) => registry.get(k) ?? registry.resolveName(k),
      takenNames: () => registry.takenNames(),
      setDefault: (id) => registry.setDefaultAgent(id),
      // The workdir (~/.mux/workspace/<old name>) deliberately stays: memory is keyed by id
      // and the running session keeps that folder.
      rename: renameSessionAndAnnounce,
      switchModel: (id, model) => switchSessionModel(id, model),
      switchReasoning: (id, level) => switchSessionReasoningLevel(id, level),
    }, key, patch),
    // The app's kill and archive: SessionManager.killAndArchive (kill_session and /kill use it too).
    killSession: (id) => sessionManager.killAndArchive(id, { endedBy: "client" }),
    worktrees: {
      root: () => worktreesRoot(),
      list: (opts) => worktreeService.list(opts),
      orphans: (offset, limit) => worktreeService.orphans(offset, limit),
      size: (id) => worktreeService.size(id),
      changes: (id) => worktreeService.changes(id),
      forWorkdir: (w) => worktreeService.forWorkdir(w),
      remove: (ids) => worktreeService.remove(ids),
    },
    renameSession: (id, newName) => renameSessionAndAnnounce(id, newName),
    reorderSessions: (orderedIds) => {
      registry.sessions.reorder(orderedIds)
      // Fan out so every connected client (web / native) re-sorts live —
      // the drag origin already applied optimistically; peers need this frame.
      webChannel?.broadcastToAll({ type: "sessions_reordered", orderedIds })
    },
    listWorkspaces: () => {
      // Hide workspaces owned by an INTERNAL session, as the session list does via
      // registry.listVisible() (which also leaves out delegated children). Without this
      // the rpc-worker sessions — invisible in the session sidebar since forever —
      // reappear as workspace rows, which is what the user hit.
      const internal = internalSessionIds()
      return registry.workspaces
        .list()
        .filter((w) => isVisibleWorkspace(w, internal))
        .map(toWsDto)
    },
    getWorkspace: (id) => wsDto(id),
    createWorkspace: async (args) => {
      // One transaction: a failed registration leaves no workspace behind.
      const { ws, created } = registry.db.transaction(() => {
        const reg = projectService.ensureLocation({ workdir: args.workdir })
        return { ws: registry.workspaces.create({ name: args.name ?? "Workspace", workdir: args.workdir }), created: !!reg?.created }
      })()
      // The route broadcasts workspace_added after this returns; the catalog goes first.
      if (created) broadcastProjects()
      return toWsDto(ws)
    },
    patchWorkspace: (id, patch) => {
      // byUser: true is deliberate — a rename on this HTTP route came from a
      // human, and spec §9.5 rule 5 locks the name against agent propagation.
      if (patch.name !== undefined) registry.workspaces.rename(id, patch.name, { byUser: true })
      if (patch.layout !== undefined) registry.workspaces.setLayout(id, patch.layout as any)
      if (patch.activeViewId !== undefined) registry.workspaces.setActiveView(id, patch.activeViewId)
      const dto = wsDto(id)
      if (!dto) throw new Error("workspace not found")
      return dto
    },
    archiveWorkspace: async (id) => { await workspaceService.archiveWorkspace(id) },
    restoreWorkspace: async (id) => {
      await workspaceService.restoreWorkspace(id)
      const dto = wsDto(id)
      if (!dto) throw new Error("workspace not found")
      return dto
    },
    listArchivedWorkspaces: (o) => {
      const internal = internalSessionIds()
      const rows = registry.workspaces
        .list({ includeArchived: true })
        .filter((w) => w.status === "archived")
        .filter((w) => isVisibleWorkspace(w, internal))
      if (!o?.slim) return rows.map(toWsDto)
      // Slim (card #54): no views query per workspace, and no views or layout in the answer.
      return rows.map((w) => {
        const { views: _views, layout: _layout, ...rest } = workspaceDto(w, [], projectService.resolve(w))
        return rest
      })
    },
    reorderWorkspaces: (orderedIds) => registry.workspaces.reorder(orderedIds),
    // Project catalog. The routes broadcast projects_changed after each mutation.
    listProjectCatalog: () => projectService.list(),
    // Membership input excludes internal workspaces for consistency — they're
    // not sent to clients anyway (see listWorkspaces/listArchivedWorkspaces
    // above), and a resolved membership entry for one would be dead data.
    getProjectMembership: (o) => {
      const internal = internalSessionIds()
      return projectService.membership(
        registry.workspaces.list({ includeArchived: o?.includeArchived !== false }).filter((w) => isVisibleWorkspace(w, internal)),
      )
    },
    createProject: (name) => projectService.create(name),
    renameProject: (id, name) => projectService.rename(id, name),
    reorderProjects: (ids) => projectService.reorder(ids),
    addProjectLocation: (id, path) => projectService.addLocation(id, path),
    moveProjectLocation: (locationId, projectId) => projectService.moveLocation(locationId, projectId),
    setProjectImage: (id, bytes, mime) => projectService.setImage(id, bytes, mime),
    clearProjectImage: (id) => projectService.clearImage(id),
    projectImageFile: (id) => projectService.imageFile(id),
    addWorkspaceView: (workspaceId, args) => {
      const v = registry.workspaces.addView(workspaceId, {
        id: args.id, kind: args.kind as any, state: args.state as any, title: args.title, groupId: args.groupId,
      })
      return viewDto(v)
    },
    getClosedSessions: (workspaceId) => registry.workspaces.closedSessions(workspaceId),
    reopenClosedSession: async (workspaceId, sessionId, groupId) =>
      viewDto(await workspaceService.reopenClosedSession(workspaceId, sessionId, groupId)),
    getWorkspaceView: (viewId) => {
      const v = registry.workspaces.getView(viewId)
      return v ? viewDto(v) : undefined
    },
    patchWorkspaceView: (viewId, patch) => {
      // A bound chat tab never goes back to pending: a late launcher-draft PATCH
      // ({draft}) racing the spawn that bound it must not wipe its sessionId.
      const before = registry.workspaces.getView(viewId)
      if (patch.state !== undefined && before?.kind === "chat"
          && (before.state as { sessionId?: string } | null)?.sessionId
          && !(patch.state as { sessionId?: string } | null)?.sessionId) {
        throw new Error("chat view is already bound to a session")
      }
      if (patch.title !== undefined) registry.workspaces.setViewTitle(viewId, patch.title)
      if (patch.state !== undefined) registry.workspaces.setViewState(viewId, patch.state as any)
      const v = registry.workspaces.getView(viewId)
      if (!v) throw new Error("view not found")
      return viewDto(v)
    },
    // #151: answer once the view is gone; ending its work (the agent's exit, a shell's) follows in the background.
    closeWorkspaceView: async (viewId) => { workspaceService.beginClose(viewId) },
    moveWorkspaceView: (viewId, toWorkspaceId, toGroupId) =>
      registry.workspaces.moveView(viewId, toWorkspaceId, toGroupId),
    getWorkspaceWorkdir: (id) => registry.workspaces.getById(id)?.workdir,
    // A workspace has no base commits of its own — its sessions do. Take the
    // oldest live session in the workspace (the one that started the work) and
    // use its captured baseline; fall back to the workspace's own creation time
    // so "session-start" still resolves by timestamp instead of the empty tree.
    getWorkspaceDiffBase: (id) => {
      const ws = registry.workspaces.getById(id)
      if (!ws) return undefined
      const ids = [
        ...(ws.primary_session_id ? [ws.primary_session_id] : []),
        ...registry.workspaces.chatSessionIds(id),
      ]
      const sessions = [...new Set(ids)]
        .map((sid) => registry.get(sid))
        .filter((s): s is NonNullable<typeof s> => !!s)
        .sort((a, b) => (a.created_at ?? "").localeCompare(b.created_at ?? ""))
      const oldest = sessions[0]
      return {
        baseCommits: oldest?.base_commits ?? {},
        createdAt: oldest?.created_at ?? ws.created_at,
      }
    },
    proxyBaseDomain: process.env.MUX_PROXY_BASE_DOMAIN,
    proxyMainHost: MUX_WEB_PUBLIC_URL ? new URL(MUX_WEB_PUBLIC_URL).host : undefined,
    proxyLookup: (domain: string) => {
      const entry = registry.getProxy(domain)
      if (!entry) return undefined
      return { port: entry.port, sessionName: entry.sessionName, isPublic: entry.isPublic }
    },
    proxyAuth: (token: string) => !!proxyDeviceStore.verify(token),
    applets: appletService,
    proxyLinksBaseUrl: exposedProxyLinksBaseUrl,
    listProxies: () => registry.listProxies().map((e) => proxyWsPayload(e, proxyLivenessMonitor.getStatus(e.domain))),
    createProxy: (args) => {
      const session = registry.resolveName(args.sessionName)
      if (!session) throw new Error(`no such session: ${args.sessionName}`)
      let domain = args.domain
      if (!domain) {
        domain = "px-" + randomBytes(4).toString("hex")
      }
      const entry = registry.addProxy({ domain, sessionId: session.id, port: args.port })
      webChannel?.broadcastToAll({ type: "proxy_created", proxy: proxyWsPayload(entry, proxyLivenessMonitor.getStatus(entry.domain)) })
      // Probe the new exposure promptly so its badge reflects reality within a
      // tick instead of waiting for the next poll interval (a live port → up,
      // so no false "Down" flash).
      void proxyLivenessMonitor.refresh()
      return {
        url: buildProxyPublicUrl(entry.domain, {
          baseDomain: process.env.MUX_PROXY_BASE_DOMAIN,
          publicUrl: exposedProxyLinksBaseUrl(),
        }),
        domain: entry.domain,
        port: entry.port,
      }
    },
    updateProxy: (domain, isPublic) => {
      const entry = registry.setProxyPublic(domain, isPublic)
      const status = proxyLivenessMonitor.getStatus(entry.domain)
      webChannel?.broadcastToAll({ type: "proxy_updated", proxy: proxyWsPayload(entry, status) })
      return proxyWsPayload(entry, status)
    },
    removeProxy: (domain) => {
      const existing = registry.getProxy(domain)
      if (!existing) throw new Error(`no proxy registered for "${domain}"`)
      registry.removeProxy(domain)
      webChannel?.broadcastToAll({ type: "proxy_removed", domain })
    },
    terminalManager,
    getDisplayPort: (id) => displayManager.getPort(id),
    getScrcpy: (id) => displayManager.getScrcpy(id),
    listDisplays: () => displayManager.list(),
    startDisplay: (args) => displayManager.start({ sessionDisplayName: args.sessionName, provider: args.provider as any, device: args.device, width: args.width, height: args.height }),
    stopDisplay: (id) => displayManager.stop(id),
    getSessionWorkdir: (id) => registry.get(id)?.workdir,
    // #72: a PR's title and description, by a one-shot agent worker (agent-rpc), like voice clean-up.
    writePrText: (input) => agentRpc.callAgent({ key: "pr-text", taskType: "pr_text", payload: input, timeoutMs: 45_000 }),
    getSessionGitBase: (id) => {
      const s = registry.get(id)
      return s?.repo_root && s.base_branch && s.base_branch !== "HEAD" ? { repoRoot: s.repo_root, base: s.base_branch } : undefined
    },
    folderReady: (path) => folderReady({
      sessions: () => registry.list(),
      pending: (id) => sessionChain.pending(id),
      exists: (p) => existsSync(p),
      checkoutsInFlight: () => [...checkoutsInFlight],
      sleep: (ms) => Bun.sleep(ms),
      now: () => Date.now(),
    }, path),
    getSessionTmuxTarget: async (id) => {
      const s = registry.get(id)
      if (!s || !isPersistentRuntimeSession(s)) return undefined
      // Heal-on-read: resolve and persist the window-id if not yet stored.
      // For sessions that already have tmux_window_id, runtimeTargetIdOf short-circuits with
      // no tmux call. Legacy/unhealed sessions resolve by name once, then persist,
      // so the agent terminal no longer 404s on first attach.
      return (await runtimeTargetIdOf(s)) ?? undefined
    },
    getSessionBaseCommits: (id) => registry.get(id)?.base_commits,
    getSessionCreatedAt: (id) => registry.get(id)?.created_at,
    listArchivedSessions: () =>
      registry.sessions.listArchived().filter((s) => !s.parent_session_id).map((s) => ({
        id: s.id,
        name: s.name,
        workdir: s.workdir,
        agent: s.agent,
        model: s.model,
        killed_at: s.killed_at,
        repo_root: s.repo_root,
        role: s.role,
        avatar: s.role === "personal_assistant" ? avatarRev(s.id) : undefined,
      })),
    resumeFromArchive: (id: string) => resumeFromArchive(id),
    getAppConfig: () => settings.getAppConfig(appConfigEnv),
    setAppConfig: (patch) => {
      settings.setAppConfig(patch)
      const next = settings.getAppConfig(appConfigEnv)
      // Explicit PUT is authoritative — overwrite so a corrected/rotated key
      // takes effect for new spawns. Already-running sessions keep their old
      // env until respawn (acceptable for v1).
      applyCredentialEnv(next, process.env)
      if ("claudeOauthToken" in patch || "anthropicApiKey" in patch) {
        void refreshAgentModels(AgentKind.Claude, true)
      }
      return next
    },
    getAgentStatuses: () => {
      return detectAgentStatuses()
    },
    startAgentLogin: (kind) => loginManager.start(kind as any),
    getAgentLogin: (kind) => loginManager.get(kind as any),
    cancelAgentLogin: (kind) => loginManager.cancel(kind as any),
    sendAgentLoginCode: (kind, code) => loginManager.sendCode(kind as any, code),
    accounts: {
      list: (agent) => brokerAccounts.list(agent),
      add: (body) => brokerAccounts.add(body),
      remove: (id, options) => brokerAccounts.remove(id, options),
      removalPlan: (id) => brokerAccounts.removalPlan(id),
      markExpired: async (id) => {
        if (!(await brokerAccounts.get(id))) return false
        // Cleared like a real one: by a usage fetch that works, or by signing in again.
        markSignInExpired(id, "Marked signed out from /debug/account-expired (#106 demo)")
        return true
      },
      startLogin: (body) => brokerAccounts.startLogin(body),
      loginState: (loginId) => brokerAccounts.loginState(loginId),
      submitCode: (loginId, code) => brokerAccounts.submitLoginCode(loginId, code),
      cancelLogin: (loginId) => brokerAccounts.cancelLogin(loginId),
      setSessionAccount: (sessionId, account) => setSessionAccount(sessionId, account),
      cancelLimitWait: (sessionId) => limitWaits.cancel(sessionId),
      resumeLimitWait: (sessionId) => limitWaits.resumeNow(sessionId),
      forceLimitWait: (sessionId, minutes) => {
        const s = registry.get(sessionId)
        if (!s) return false
        const account = s.account || `${s.agent}:system`
        return !!limitWaits.wait(s.id, { account, resetsAt: new Date(Date.now() + minutes * 60_000), background: false })
      },
      getSettings: () => ({ autoSwitch: accountsSettings().autoSwitch, autoResume: accountsSettings().autoResume, compactBeforeWait: accountsSettings().compactBeforeWait }),
      setSettings: (patch) => {
        if (patch.autoSwitch !== undefined && typeof patch.autoSwitch !== "boolean") throw new AccountsApiError(400, "autoSwitch must be a boolean", "invalid_input")
        if (patch.autoResume !== undefined && typeof patch.autoResume !== "boolean") throw new AccountsApiError(400, "autoResume must be a boolean", "invalid_input")
        if (patch.compactBeforeWait !== undefined && typeof patch.compactBeforeWait !== "boolean") throw new AccountsApiError(400, "compactBeforeWait must be a boolean", "invalid_input")
        if (typeof patch.compactBeforeWait === "boolean") settings.set(SETTINGS_KEY_ACCOUNTS, { ...accountsSettings(), compactBeforeWait: patch.compactBeforeWait })
        if (typeof patch.autoSwitch === "boolean") settings.set(SETTINGS_KEY_ACCOUNTS, { ...accountsSettings(), autoSwitch: patch.autoSwitch })
        if (typeof patch.autoResume === "boolean") settings.set(SETTINGS_KEY_ACCOUNTS, { ...accountsSettings(), autoResume: patch.autoResume })
        // Turned off: nothing that waits now resumes by itself.
        if (patch.autoResume === false) for (const wait of limitWaits.list()) limitWaits.cancel(wait.sessionId)
        const next = { autoSwitch: accountsSettings().autoSwitch, autoResume: accountsSettings().autoResume, compactBeforeWait: accountsSettings().compactBeforeWait }
        webChannel?.broadcastToAll({ type: "accounts_settings", ...next })
        return next
      },
    },
    startAgentInstall: (kind) => installManager.start(kind as AgentKind),
    getAgentInstall: (kind) => installManager.get(kind as AgentKind),
    listOpenCodeProviders: () => listOpenCodeProviders(),
    setOpenCodeApiKey: (id, key) => setOpenCodeApiKey(id, key),
    startOpenCodeOAuth: (id, method) => startOpenCodeOAuth(id, method),
    finishOpenCodeOAuth: (id, method, code) => finishOpenCodeOAuth(id, method, code),
    getExposure: () => {
      const c = settings.getAppConfig(appConfigEnv)
      return { exposureMode: c.exposureMode, publicUrl: c.webPublicUrl, snippets: reverseProxySnippets({ publicUrl: c.webPublicUrl, port: c.webPort }) }
    },
    validateExposure: async () => {
      const url = settings.getAppConfig(appConfigEnv).webPublicUrl
      if (!url) return { reachable: false, error: "no public URL set" }
      try {
        const ctrl = new AbortController(); const t = setTimeout(() => ctrl.abort(), 4000)
        const r = await fetch(url.replace(/\/$/, "") + "/me", { signal: ctrl.signal, redirect: "manual" })
        clearTimeout(t)
        return { reachable: r.status === 200 || r.status === 401, status: r.status }
      } catch (e: any) { return { reachable: false, error: e?.message ?? String(e) } }
    },
    reviewList: (id) => reviewStore.list(id),
    browserCommentsAdd: (id, batch) => {
      if (!registry.get(id)) return null
      const added = browserCommentStore.addBatch(id, batch, new Date().toISOString())
      for (const comment of added) webChannel?.broadcastToAll({ type: "browser_comment", sessionId: id, comment })
      return added
    },
    browserCommentsList: (id) => browserCommentStore.list(id),
    portOwner: (port) => {
      const byPid = new Map(registry.list().filter((s) => s.pid > 0).map((s) => [s.pid, s] as const))
      const pid = ports.ownerAmong(port, new Set(byPid.keys()))
      const owner = pid === null ? undefined : byPid.get(pid)
      return owner ? { sessionId: owner.id, sessionName: owner.name } : null
    },
    reviewAdd: (id, c) => {
      const comment = reviewStore.add({ ...c, sessionId: id })
      webChannel?.broadcastToAll({ type: "review_comment", sessionId: id, comment })
      return comment
    },
    reviewUpdate: (cid, patch) => {
      reviewStore.update(cid, patch)
      const comment = reviewStore.get(cid)
      if (comment) webChannel?.broadcastToAll({ type: "review_comment", sessionId: comment.sessionId, comment })
    },
    reviewDelete: (cid) => reviewStore.delete(cid),
    reviewSubmit: (id) => submitReview(id),
    sendUserMessage: (id, text) => deliverUserMessage(id, text),
    getWalkthrough: (id) => walkthroughStore.getCurrent(id),
    reviewSession: (id) => { const s = registry.get(id); return s ? { workdir: s.workdir, repoRoot: s.repo_root ?? undefined, baseCommits: s.base_commits ?? undefined } : undefined },
    getForgeConnections: () => forgeService.connections(),
    getForgeCliStatus: () => detectForgeClis(),
    addForgeConnection: (o) => forgeService.addConnection(o as any),
    importForgeCli: async (kind, transport) => {
      if (kind !== "github" && kind !== "gitlab") throw new Error(`unsupported forge kind: ${kind}`)
      return forgeService.addConnection({ kind, token: importCliToken(kind), source: "cli", transport })
    },
    removeForgeConnection: (id) => forgeService.removeConnection(id),
    searchForgeRepos: (q) => forgeService.search(q),
    searchMessages: (q, o) => searchStore.searchMessages(q, o),
    cloneForgeRepo: (id, owner, name) => forgeService.clone(id, owner, name),
    createForgeRepo: (input) => forgeService.create(input as any),
    createLocalRepo: (name) => forgeService.createLocal(name),
    listClonedRepos: () => forgeService.listCloned(),
    removeClonedRepo: (p) => forgeService.removeCloned(p),
    pullClonedRepo: (p) => forgeService.pullCloned(p),
    // Voice: pluggable STT engine (when audio) → optional agent cleanup → composer-ready text.
    // STT engines live under src/core/transcription/ (see stt.ts). Closes over `agentRpc`
    // at request time (same pattern as the login closures below).
    transcribeWarm: async (dictationId) => {
      const cfg = settings.getAppConfig(appConfigEnv)
      const engine = cfg.voiceSttEngine ?? VOICE_STT_ENGINE
      if (!livePartialsUsable(engine)) return false
      const lang = cfg.voiceLanguages?.length === 1 ? cfg.voiceLanguages[0] : cfg.whisperLang
      // The same hints the first pass will use, so it needs no session.update either.
      return warmStt(engine, dictationId, { lang, languages: cfg.voiceLanguages, keyterms: cfg.voiceCleanupGlossary })
    },
    transcribe: transcribeVoice,
    // Spoken edits: were the newly dictated words an instruction to change the text? (Luna, text only.)
    dictationEdit: (input) => checkDictationEdit(input, codexAdapter()),
    // Streamed dictation (`/transcribe/stream`): the app sends its mic audio as it records; the
    // broker hears the pauses (Silero), judges sentence ends (Smart Turn), transcribes, and sends
    // the whole dictated text back. See src/core/transcription/stream/dictation-stream.ts.
    openDictationStream: ({ dictationId, sessionId, send, close }) => {
      const cfg = settings.getAppConfig(appConfigEnv)
      const engine = cfg.voiceSttEngine ?? VOICE_STT_ENGINE
      const lang = cfg.voiceLanguages?.length === 1 ? cfg.voiceLanguages[0] : cfg.whisperLang
      const hints = { lang, languages: cfg.voiceLanguages, keyterms: cfg.voiceCleanupGlossary }
      const livePasses = livePartialsUsable(engine)
      // Two engine connections: one for the passes at pauses and Stop, one for the passes while
      // talking, so the first never waits behind the second.
      const liveStream = `${dictationId}~live`
      if (livePasses) {
        for (const key of [dictationId, liveStream]) {
          warmStt(engine, key, hints).catch((err) => log.warn("dictation_stream_warm_failed", { dictationId: key, err: String(err) }))
        }
      }
      const models = speechModels()
      // Engines take a file: each pass writes its stretch as a WAV and removes it straight after.
      const scratch = join(tmpdir(), "mux-voice-stream")
      const fileId = dictationId.replace(/[^\w-]/g, "").slice(0, 64)
      let files = 0
      const withWav = async <T,>(pcm: Int16Array, run: (path: string) => Promise<T>): Promise<T> => {
        mkdirSync(scratch, { recursive: true })
        const path = join(scratch, `${fileId}-${++files}.wav`)
        writeFileSync(path, encodeWav16(new Uint8Array(pcm.buffer, pcm.byteOffset, pcm.byteLength), 16_000))
        try {
          return await run(path)
        } finally {
          try { unlinkSync(path) } catch { /* already gone */ }
        }
      }
      const stream = new DictationStream({
        id: dictationId,
        vad: (onProbs, onError) => models.openVad(onProbs, onError),
        turn: (audio) => models.turn(audio),
        livePasses,
        transcribe: (pcm, o) => withWav(pcm, async (path) => (await runStt(path, {
          engine, ...hints, context: o.context, stream: o.lane === "live" ? liveStream : dictationId, endStream: o.final, fallback: false,
        })).text),
        transcribeWhole: (pcm) => withWav(pcm, async (path) => (await transcribeVoice(sessionId, { audioPath: path })).text),
        checkEdit: async (text, newWords) => (await checkDictationEdit({ text, newWords }, codexAdapter())).text,
        endStream: () => {
          const e = selectStt(engine)
          e.endStream?.(dictationId)
          e.endStream?.(liveStream)
        },
        send: (ev) => {
          send(ev)
          if (ev.type === "done" || (ev.type === "error" && ev.fatal)) close()
        },
      })
      return {
        audio: (bytes) => stream.pushAudio(bytes),
        control: (msg) => {
          if (msg.type === "stop") void stream.stop()
          else if (msg.type === "cancel") stream.cancel()
          else if (msg.type === "edit" && typeof msg.text === "string") stream.edit(msg.text, typeof msg.seq === "number" ? msg.seq : undefined)
        },
        closed: () => stream.cancel(),
      }
    },
    voiceCaps: () => {
      const cfg = settings.getAppConfig(appConfigEnv)
      const streaming = process.env.MUX_VOICE_STREAMING !== "0"
      // Every composer asks for these when it opens, so a dictation may follow: warm the speech
      // models now rather than on the first words (a cold start cost several seconds).
      if (streaming && livePartialsUsable(cfg.voiceSttEngine ?? VOICE_STT_ENGINE)) speechModels().prewarm?.()
      return {
        codexAvailable: selectStt("codex-realtime").isAvailable(),
        livePartials: livePartialsUsable(cfg.voiceSttEngine ?? VOICE_STT_ENGINE),
        // Apps stream their mic here instead of judging pauses themselves (MUX_VOICE_STREAMING=0 = off).
        streaming,
      }
    },
    // Read-aloud as a progressive MP3 URL (current clients). `platform` is client-native.
    speakAudio: {
      start: (input) => {
        const cfg = settings.getAppConfig(appConfigEnv)
        const name = input.engine ?? cfg.voiceTtsEngine ?? VOICE_TTS_ENGINE
        if (name === "platform") return { error: "platform", status: 400 as const }
        const engine = selectTts(name)
        if (!engine?.speakStream || !engine.isAvailable()) {
          return { error: `tts engine unavailable: ${name}`, status: 503 as const }
        }
        try {
          return { id: ttsAudio.start(engine, input.text, { lang: input.lang }) }
        } catch (e) {
          return { error: String(e instanceof Error ? e.message : e), status: 400 as const }
        }
      },
      open: (id) => ttsAudio.open(id),
    },
    // Read-aloud: server-side TTS stream (codex), NDJSON — kept for app builds before speakAudio.
    // Yields audio chunks as soon as each is synthesized (one-ahead pipeline).
    speak: async (input) => {
      const cfg = settings.getAppConfig(appConfigEnv)
      const engine = input.engine ?? cfg.voiceTtsEngine ?? VOICE_TTS_ENGINE
      if (engine === "platform") {
        return { error: "platform", status: 400 as const }
      }
      const t0 = Date.now()
      // Validate engine/auth before opening the stream body (so clients get 502 JSON
      // instead of a half-open NDJSON error mid-stream when possible).
      try {
        const stream = runTtsStream(input.text, { engine, lang: input.lang })
        // Peek first chunk so auth/empty failures surface as HTTP error responses.
        const iter = stream[Symbol.asyncIterator]()
        const first = await iter.next()
        if (first.done) throw new Error("tts: empty stream")
        // Bind the narrowed chunk to a const: inside rest() the `first.done` check
        // above no longer narrows (closure boundary), so `first.value` would widen
        // back to `void | TtsStreamChunk` and the generator's element type with it.
        const firstChunk = first.value
        log.info("voice_speak_stream_start", {
          engine: firstChunk.engine,
          chars: input.text.length,
          total: firstChunk.total,
          firstBytes: firstChunk.audio.byteLength,
          ms: Date.now() - t0,
        })
        async function* rest(): AsyncGenerator<typeof firstChunk, void, unknown> {
          yield firstChunk
          let n = 1
          try {
            while (true) {
              const nres = await iter.next()
              if (nres.done) break
              n++
              yield nres.value
            }
            log.info("voice_speak_stream_done", {
              engine: firstChunk.engine,
              chunks: n,
              ms: Date.now() - t0,
            })
          } catch (e) {
            log.warn("voice_speak_stream_failed", { engine, err: String(e), after: n, ms: Date.now() - t0 })
            throw e
          }
        }
        return {
          engine: firstChunk.engine,
          chunks: rest(),
        }
      } catch (e) {
        log.warn("voice_speak_failed", { engine, err: String(e), ms: Date.now() - t0 })
        throw e
      }
    },
  })
  // loginManager constructed AFTER webChannel so its onChange can reference webChannel.
  // The startAgentLogin/getAgentLogin/cancelAgentLogin closures above close over `loginManager`
  // (the `let` binding) — they run at request time, by which point loginManager is assigned.
  loginManager = new LoginManager({
    paths: {
      home: home(), ...dirs.baseDirs(), platform: host.os(),
    },
    fileExists: existsSync,
    // Every kind answers with the stored-settings oracle, so a stored
    // codex/cursor API key short-circuits the login flow the same way a CLI
    // cred file does. Claude adds the darwin Keychain probe: `claude login`
    // can finish without ever writing the credential file this manager polls.
    // Claude and Antigravity add Windows' Credential Manager: agy keeps its login
    // there and writes no token file at all, and Claude Code does too when
    // Anthropic's tengu_windows_credman rollout is on (#101).
    hasCredential: (kind) =>
      agentHasCredential(kind) || (kind === AgentKind.Claude && (claudeCliIsAuthenticated() || claudeStoredLoginPresent()))
        || (kind === AgentKind.Antigravity && antigravityKeyringLogin()),
    // OpenCode's Console (Go) sign-in lives in opencode.db beside any API key in auth.json.
    signInProbe: (kind) => kind === AgentKind.OpenCode
      ? () => openCodeConsoleFingerprint(join(openCodeDataDir({ home: home() }), "opencode.db"))
      : undefined,
    spawnLogin: spawnLoginProc,
    onChange: (kind, st) => {
      webChannel?.broadcastToAll({ type: "agent_login_state", kind, state: st })
      if (st.phase === "success") {
        void refreshAgentModels(kind, true)
        void signedInAgain(kind).catch((err) => log.warn("signed_in_again_failed", { kind, err: String(err) }))
      }
    },
  })
  channels.web = webChannel as Channel
  getUsageStore().on("updated", (snap) => webChannel?.broadcastToAll({ type: "usage_updated", usage: snap }))
  // A session hit OpenCode's free limit: the usage card says so now, not on its next 5-minute refresh.
  onOpenCodeFreeLimit(() => { void getUsageStore().refresh(["opencode"], { force: true }) })
}
void getUsageStore().seedFromLocal()

async function refreshTelegramMenu() {
  await telegramMenu.refresh()
}


/** Keep FileStore ref_counts in sync with draft_payload.attachments so hourly GC
 *  doesn't reap files that are still staged on a draft. Mirrors MessageStore's
 *  bump/release on message append/remove. */
function bumpDraftAttachmentRefs(payload: { attachments?: Array<{ file_id?: string }> } | null | undefined) {
  const atts = payload?.attachments
  if (!atts?.length) return
  for (const a of atts) {
    if (!a?.file_id) continue
    fileStore.bumpRef(a.file_id).catch((err) =>
      log.error("draft_bumpref_failed", { file_id: a.file_id, err: err?.message ?? String(err) }),
    )
  }
}
function releaseDraftAttachmentRefs(payload: { attachments?: Array<{ file_id?: string }> } | null | undefined) {
  const atts = payload?.attachments
  if (!atts?.length) return
  for (const a of atts) {
    if (!a?.file_id) continue
    fileStore.release(a.file_id).catch((err) =>
      log.error("draft_release_failed", { file_id: a.file_id, err: err?.message ?? String(err) }),
    )
  }
}

const killSession = (id: string) => sessionManager.kill(id)


// Before a session's agent starts (resume), its worktree is checked out if it isn't there: a session
// born asleep's, for the first time (card #75), or one whose folder was removed (e.g. its branch was
// merged via finish). Spawning `claude --resume` into a missing cwd makes it die on startup, so it is
// made at the SAME path, which keeps claude's cwd-keyed transcript matching. A fresh checkout gets the
// base commits review diffs against, and the git pane starts watching it. A checkout that fails fails
// the start with git's reason; it never falls back to the main repo. No-op when the workdir is
// healthy or the session isn't worktree-backed.
async function ensureSessionWorktree(session: { id: string; name: string; workdir: string; repo_root?: string | null; session_branch?: string | null; base_branch?: string | null; source_kind?: string | null }): Promise<void> {
  if (!session.repo_root || !session.session_branch) return
  if (existsSync(session.workdir) && readdirSync(session.workdir).length > 0) return
  const t = performance.now()
  checkoutsInFlight.add(session.workdir)
  const { created } = await ensureWorktreeAt({
    repoRoot: session.repo_root,
    workdir: session.workdir,
    sessionBranch: session.session_branch,
    baseBranch: session.base_branch || "HEAD",
    // #152: a branch the user picked is theirs, checked out as it is.
    asIs: session.source_kind === "existing" || session.source_kind === "pr",
    onCheckedOut: () => { checkoutsInFlight.delete(session.workdir) },
  }).finally(() => { checkoutsInFlight.delete(session.workdir) })
  startTraces.markSession(session.id, "worktree", { ms: msSince(t), created })
  if (!created) return
  registry.sessions.setBaseCommits(session.id, captureBaseCommits(session.workdir))
  gitStatusService.sync(gitServiceSessions())
  gitStatusService.retrack(session.id)   // its git dirs exist now
  log.info("worktree_checked_out", { id: session.id, name: session.name, workdir: session.workdir, branch: session.session_branch })
}

const resumeFromArchive = (sessionId: string) => sessionManager.resumeFromArchive(sessionId)

/**
 * A session's "connected" edge (the UI dot, a crash → "dead"). Sources: the shim socket
 * ("external" mode, and tmux-era Claude rows in both modes) or, in "host" mode, the adapter
 * liveness sweep below (no shim connects for a core session any more).
 */
function applyConnectionStatus(session_id: string, connected: boolean, last_pong_at?: number): void {
  // session_id is the UUID from the socket. NOTE: liveness can fire slightly
  // ahead of registration (markAlive runs before onRegister completes) — that's
  // safe here: "connected" is a no-op unless the session was "dead", and "dead"
  // only applies to a registered, non-suspended session.
  registry.sessions.setConnectionStatus(session_id, connected, last_pong_at)
  const s = registry.get(session_id)
  webChannel?.broadcastToAll({ type: "session_state", session: session_id, connected, model: s?.model })
  if (connected) {
    agentStateStore.applyEvent(session_id, "connected")          // revives a dead session; no-op otherwise
  } else if (s && s.status !== "suspended") {
    // A Core-backed session's liveness is the Core session, not the shim socket:
    // a model/permission-mode change restarts the native process, whose shim
    // drops and reconnects seconds later. Only a session with no live Core
    // session behind it is dead.
    const adapter = sessionManager.adapterFor(session_id)
    const coreAlive = adapter instanceof CoreAdapter && adapter.isAlive()
    if (coreAlive) return
    agentStateStore.applyEvent(session_id, "dead")               // crash/shim-gone — but NOT an intentional suspend
    bgTaskStore.clear(session_id)  // a dead harness can never deliver its wakes — no fake "waiting"
    subagentStore.abandonRunning(session_id, Date.now(), (id) => delegatedChildren.isChild(session_id, id))  // a delegated child is a session of its own
  }
}

/** "host" mode: core sessions take their connected edge from the adapter, not the socket. */
const adapterLivenessSource = (session_id: string): boolean => {
  if (muxShimMode() !== "host") return false
  const s = registry.get(session_id)
  return !!s && !isPersistentRuntimeSession(s)
}
if (muxShimMode() === "host") {
  setInterval(() => {
    sweepAdapterLiveness(
      registry.list().filter((s) => !isPersistentRuntimeSession(s)),
      (id) => { const a = sessionManager.adapterFor(id); return a instanceof CoreAdapter && a.isAlive() },
      (id, connected) => applyConnectionStatus(id, connected),
    )
  }, 2_000).unref()
}

/** #156: every live session's root process (its keeper, or a persistent-runtime session's own pid) → its name, now. */
function sessionRootPids(): Map<number, string> {
  const map = new Map<number, string>()
  for (const s of registry.list()) {
    if (s.status === "archived") continue
    const root = isPersistentRuntimeSession(s) ? s.pid || undefined : keeperInfoOf(join(STATE_DIR, "core", s.agent), s.id)?.pid
    if (root) map.set(root, s.name)
  }
  return map
}

const server = await startSocketServer({
  socketsDir: SOCKETS_DIR,
  onStatusChange: (session_id, connected, last_pong_at) => {
    // In "host" mode a core session's connected state is the adapter's (sweep above); a shim
    // that still connects (a leftover) must not flip it.
    if (adapterLivenessSource(session_id)) return
    applyConnectionStatus(session_id, connected, last_pong_at)
  },
  handler: {
    onRegister: (m) => sessionManager.handleRegister(m),
    onOutbound: (m) => sessionManager.handleOutbound(m),
    onOrchestration: (m) => sessionManager.handleOrchestration(m),
  },
  // #156: is a connection's process part of the socket's session? Its root is the session's keeper (a persistent-runtime
  // session's own pid). MUX_PEER_AUTH: "log" (default while it beds in: would-be denials are only logged) | "enforce" | "off".
  peerAuth: {
    mode: (["off", "log", "enforce"] as const).find((m) => m === process.env.MUX_PEER_AUTH) ?? "log",
    check: async (session_id, socket) => {
      const s = registry.get(session_id)
      if (!s) return checkPeer(socket, undefined)
      if (isPersistentRuntimeSession(s)) return checkPeer(socket, s.pid || undefined, { rootSubreaper: false })
      const keeper = keeperInfoOf(join(STATE_DIR, "core", s.agent), s.id)
      return checkPeer(socket, keeper?.pid, { rootSubreaper: keeper?.subreaper })
    },
  },
  // #156: `supermux` from outside any session (a timer, a script, a terminal) acts as the machine's OWNER: recorded as
  // the OS user (team-ready), shown to the user as "You (from a script)". A session's own process is refused there.
  operator: {
    check: operatorCheck(sessionRootPids),
    handle: (op, peer) => sessionManager.handleOperator(op, { id: `owner:${userInfo().username}`, name: "You (from a script)", pid: peer.pid, uid: peer.uid }),
  },
})

// Thin alias over THE inbound funnel (SessionManager.deliver): adapter.send for
// every agent, message_id dedupe, and the "Sending…" reconcile broadcast. Kept as a local function so the many
// existing call sites read unchanged.
async function deliverInbound(sessionId: string, text: string, meta: any): Promise<InboundDeliveryResult> {
  // Card #75: a new session's first message on its way to the agent (a no-op once its start is over).
  startTraces.markSession(sessionId, "message.delivering", { chars: text.length, channel: meta?.channel }, true)
  // The turn can finish before deliver() resolves (a fast agent answers inside the hand-off), so
  // the turn is opened first and dropped again if the hand-off fails.
  const opened = openTelemetryTurn(sessionId, meta)
  const r = await sessionManager.deliver(sessionId, text, meta).catch((err) => {
    if (opened) turnStartedAt.delete(opened)
    throw err
  })
  if (opened && (!r.ok || (r as { deduped?: boolean }).deduped)) turnStartedAt.delete(opened)
  return r
}

/**
 * Card #75: the one way a user's message reaches a session's agent, once it is logged: on the
 * session's chain, waking the session first when its agent isn't up. Resolves when the message is
 * handed over (`turn` resolves when that turn ends) or isn't: Stop, archive or kill dropped it, or
 * the wake failed, which the chain reports in the chat once. Nothing is re-sent on its own.
 */
async function deliverToSession(sessionId: string, text: string, meta: any): Promise<ChainDelivery<InboundDeliveryResult>> {
  // #92: a message carries the session on now; a limit it hits again makes a new wait.
  limitWaits.cancel(sessionId)
  // This message's chat is where anything about it goes, a failed wake included.
  if (typeof meta?.chat_id === "string" && meta.chat_id) replyTargets.note(sessionId, meta.chat_id)
  return deliverOnChain(sessionChain, sessionId, () => deliverInbound(sessionId, text, meta))
}

function postBrokerInbound(sessionId: string, text: string): void {
  const s = registry.get(sessionId)
  if (!s) return
  const messageId = `broker-${Date.now()}`
  try {
    messageLog.append(s.id, {
      id: `in:web:${messageId}`,
      ts: new Date().toISOString(),
      direction: "inbound",
      channel: "web",
      chat_id: "web",
      message_id: messageId,
      text,
    })
  } catch (err: any) {
    log.error("broker_inbound_append_failed", { session: s.name, err: err?.message ?? String(err) })
  }
}

async function submitReview(sessionId: string): Promise<{ ok: boolean; delivered: number; reason?: string }> {
  const s = registry.get(sessionId)
  if (!s) return { ok: false, delivered: 0, reason: "no such session" }
  const open = reviewStore.listOpen(sessionId)
  if (!open.length) return { ok: true, delivered: 0 }
  const text = serializeReview(open)
  // Record a readable summary in the chat transcript so the submission is VISIBLE
  // (the agent receives the full structured review separately, below).
  const messageId = `review-${Date.now()}`
  const summary = `📝 Submitted code review — ${open.length} comment${open.length === 1 ? "" : "s"}:\n` +
    open.map((c) => `• ${c.repo ? c.repo + "/" : ""}${c.path}:${c.anchorLine} — ${c.body}`).join("\n")
  try {
    messageLog.append(s.id, {
      id: `in:web:${messageId}`,
      ts: new Date().toISOString(),
      direction: "inbound",
      channel: "web",
      chat_id: "web",
      message_id: messageId,
      text: summary,
    })
  } catch (err: any) {
    log.error("review_submit_append_failed", { session: s.name, err: err?.message ?? String(err) })
  }
  // Deliver the full review to the agent as a normal user turn (same path as a web
  // message): adapter.send for every agent.
  // chat_id "web" so the agent's reply routes back to the visible web chat.
  const meta = { channel: "web", chat_id: "web", message_id: messageId }
  const sent = await deliverToSession(s.id, text, meta)
  if (!sent.handed) return { ok: false, delivered: 0, reason: sent.why === "cancelled" ? "stopped" : "the session did not start" }
  const r = await sent.turn
  if (!r.ok) return { ok: false, delivered: 0, reason: "agent adapter not ready" }
  for (const c of open) reviewStore.update(c.id, { status: "submitted" })
  return { ok: true, delivered: open.length }
}

// Deliver a plain message to a session's agent AND record it in the chat
// transcript (so it's visible), using the same path as a web user message.
async function deliverUserMessage(sessionId: string, text: string): Promise<{ ok: boolean; reason?: string }> {
  const s = registry.get(sessionId)
  if (!s) return { ok: false, reason: "no such session" }
  if (!text.trim()) return { ok: false, reason: "empty message" }
  const messageId = `msg-${Date.now()}`
  try {
    messageLog.append(s.id, { id: `in:web:${messageId}`, ts: new Date().toISOString(), direction: "inbound", channel: "web", chat_id: "web", message_id: messageId, text })
  } catch (err: any) { log.error("deliver_message_append_failed", { session: s.name, err: err?.message ?? String(err) }) }
  const meta = { channel: "web", chat_id: "web", message_id: messageId }
  const sent = await deliverToSession(s.id, text, meta)
  if (!sent.handed) return { ok: false, reason: sent.why === "cancelled" ? "stopped" : "the session did not start" }
  const r = await sent.turn
  if (!r.ok) return { ok: false, reason: "agent adapter not ready" }
  return { ok: true }
}

/**
 * The direct start: the agent is started here, before anything else can reach the session. Only
 * agent-rpc workers use it now: their MCP config is not a row field, so a resume could not rebuild
 * them. Every other session is born asleep (spawnSession).
 */
async function spawnSessionDirect(args: {
  workdir: string
  requestedName?: string
  agent?: AgentKind
  model?: string
  reasoningLevel?: string
  permissionMode?: string
  /** Account id (validated here). Absent or "auto" = Auto, the account with the most room left; `<agent>:system` = the system login. */
  account?: string
  worktree?: boolean
  baseBranch?: string
  /** When set (e.g. "continue in new conversation"), reuse that session's display-name base and worktree metadata instead of deriving a name from the workdir basename (often a uuid under ~/.mux/worktrees). */
  inheritFromSessionId?: string
  internal?: boolean
  rpcMcpConfig?: string
  /** delegate (spec §3): fail instead of falling back to the folder when the worktree can't be made. */
  requireWorktree?: boolean
  /** delegate / council (spec §3): the creating session, and the workspace the child joins hidden. */
  parentSessionId?: string
  workspaceId?: string
  /** council: the member's id, minted first so its membership is recorded before it starts (spec §5). */
  id?: string
  /** council: a worktree made beforehand (all of a council's are made before any member starts). */
  worktreeHandle?: WorktreeHandle
  /** Card #75: this start's trace id (StartTraces.begin), when tracing is on. */
  perfTrace?: string
  /** #152: what the launcher picked, and who asked (JSON). */
  source?: SessionSource
  createdBy?: string
}) {
  const agent = args.agent ?? AgentKind.Claude
  const trace = args.perfTrace
  let t = performance.now()
  // An agent that is not installed is refused here so every door (web, shim spawn_session, /spawn,
  // drafts' first message, agent-rpc workers) says so, instead of a keeper that never comes up.
  assertAgentInstalled(agent)
  startTraces.mark(trace, "installed", { ms: msSince(t), agent })
  t = performance.now()
  // Before any worktree/name work: an unknown, foreign or unsupported account fails the request. No
  // account, or "auto", is Auto (decision #18): the account with the most room left.
  const auto = !args.account || args.account === AUTO_ACCOUNT
  const asked = auto ? await brokerAccounts.autoAccount(agent) : args.account
  const requestedAccount = await brokerAccounts.resolveSessionAccount(agent, asked)
  const account = isSystemAccount(requestedAccount) ? undefined : requestedAccount
  startTraces.mark(trace, "account", { ms: msSince(t), auto, account: account ?? "system" })
  const inheritSrc = args.inheritFromSessionId
    ? registry.sessions.getById(args.inheritFromSessionId)
    : undefined
  const workdir = normalizeExistingWorkdir(args.workdir)
  // Prefer an explicit name, then the inherited session's name, then (for new worktrees) the project basename.
  const requestedName = args.requestedName?.trim() || inheritSrc?.name || undefined
  // Worktree-by-default: when the path is a single git repo and worktree isn't
  // explicitly disabled, spawn the agent in an isolated external worktree.
  let effectiveWorkdir = workdir
  let wt: WorktreeHandle | undefined
  if (args.worktreeHandle) {
    wt = args.worktreeHandle
    effectiveWorkdir = wt.worktreeDir
  } else if (args.worktree !== false) {
    t = performance.now()
    const info = await getRepoInfo(workdir)
    startTraces.mark(trace, "repo", { ms: msSince(t), eligible: info.eligible })
    if (info.eligible && info.repoRoot) {
      t = performance.now()
      try {
        wt = await createWorktree({
          repoRoot: info.repoRoot,
          baseBranch: args.baseBranch || info.currentBranch || "HEAD",
          sessionName: requestedName || deriveName(workdir),
          onPhase: trace ? (name, fields) => startTraces.mark(trace, `worktree.${name}`, fields) : undefined,
        })
        effectiveWorkdir = wt.worktreeDir
        startTraces.mark(trace, "worktree", { ms: msSince(t) })
      } catch (err) {
        log.warn("worktree_create_failed", { workdir, error: String(err) })
        startTraces.mark(trace, "worktree", { ms: msSince(t), failed: String(err).slice(0, 200) })
        if (args.requireWorktree) throw new Error(`could not create a worktree: ${err instanceof Error ? err.message : String(err)}`)
        // Fall back to spawning directly in the repo (today's behavior).
      }
    } else if (args.requireWorktree) {
      throw new Error(`${workdir} is not a single git repository, so no worktree can be made`)
    }
  }
  const effort = resolveSessionEffort(
    { agent, model: args.model, reasoningLevel: args.reasoningLevel },
    lookupModels,
  )
  // Card #75: the id is minted here (every agent's spawn takes it) so the agent's own startup marks
  // (keeper, initialize, first frames) find this start's trace.
  const spawnId = args.id ?? (trace ? randomUUID() : undefined)
  if (spawnId) startTraces.bind(spawnId, trace)
  t = performance.now()
  const r = await spawnSessionHelper(
    {
      registry,
      bind: (sid: string) => server.bind(sid),
      tmuxSession: TMUX_SESSION,
      resolveAttachment: resolveAttachmentPath,
      registerAdapter: (name, adapter, handle) => sessionManager.registerSpawnedAdapter(name, adapter, handle),
      onThreadId: (name: string, threadId: string) => {
        const session = registry.resolveName(name)
        if (session) registry.sessions.setAgentSessionId(session.id, threadId)
      },
      onCursorSessionId: (name: string, sessionId: string) => {
        const session = registry.resolveName(name)
        if (session) registry.sessions.setAgentSessionId(session.id, sessionId)
      },
      onGrokSessionId: (name: string, sessionId: string) => {
        const session = registry.resolveName(name)
        if (session) registry.sessions.setAgentSessionId(session.id, sessionId)
      },
      onAntigravitySessionId: (name: string, sessionId: string) => {
        const session = registry.resolveName(name)
        if (session) registry.sessions.setAgentSessionId(session.id, sessionId)
      },
      onOpenCodeSessionId: (name: string, sessionId: string) => {
        // Persist opencode's session id so it can be RESUMED (history intact)
        // after a broker restart, like codex/cursor. Without this the id is lost
        // and a restart can only start a fresh opencode session.
        const session = registry.resolveName(name)
        if (session) registry.sessions.setAgentSessionId(session.id, sessionId)
      },
      onClaudeSessionId: (name: string, sessionId: string) => {
        const session = registry.resolveName(name)
        if (session) registry.sessions.setAgentSessionId(session.id, sessionId)
      },
    },
    // Worktree-backed: derive the session name from the ORIGINAL repo, not the
    // worktree dir (whose basename is a uuid) — otherwise the session is named after the uuid.
    { workdir: effectiveWorkdir, requestedName: requestedName ?? (wt ? deriveName(workdir) : undefined), agent: args.agent, model: args.model, reasoningLevel: args.reasoningLevel, permissionMode: args.permissionMode, account, effort, internal: args.internal, rpcMcpConfig: args.rpcMcpConfig, parentSessionId: args.parentSessionId, workspaceId: args.workspaceId, id: spawnId },
  ).catch((err) => {
    startTraces.mark(trace, "spawn_failed", { ms: msSince(t), err: String(err).slice(0, 200) })
    if (spawnId) startTraces.close(spawnId)
    throw err
  })
  startTraces.mark(trace, "spawned", { ms: msSince(t), session: r.session_id, agent })
  // Claude's row now exists synchronously (born in the spawn path). Wait for
  // the shim to CONNECT — proof the window survived and the agent came up —
  // while polling window liveness so an instant death fast-fails instead of
  // waiting out the full timeout.
  let registered = registry.get(r.session_id)
  if (registered && isPersistentRuntimeSession(registered)) {
    registered = await waitForRegisteredSession({
      id: r.session_id,
      name: r.name,
      lookup: (id) => {
        const s = registry.get(id)
        return s?.connected ? s : undefined
      },
      stillAlive: async () => {
        const wid = registry.get(r.session_id)?.tmux_window_id
        return wid ? (await sessionBackend.livePid(wid)) !== null : false
      },
    }).catch((err) => {
      log.warn("spawn_post_check_failed", { name: r.name, workdir })
      throw err
    })
    // onRegister no longer broadcasts (it only attaches) — announce the born
    // session from the spawn path. Duplicate session_added frames are safe:
    // clients upsert by id (see web sessions.add).
    const bornRow = registry.get(r.session_id)
    if (bornRow && !bornRow.internal && !bornRow.parent_session_id) {
      webChannel?.broadcastToAll({
        type: "session_added",
        session: { id: bornRow.id, name: bornRow.name, workdir: bornRow.workdir, mute: false, connected: bornRow.connected, agent: bornRow.agent, capabilities: sessionCapabilities(bornRow.agent), user_status: bornRow.user_status, sort_order: bornRow.sort_order, draft_payload: bornRow.draft_payload },
      })
      // The one menu refresh of a start, never waited for (card #75).
      telegramMenu.inBackground()
    }
  } else if (registered?.core && !registered.internal && !registered.parent_session_id) {
    webChannel?.broadcastToAll({
      type: "session_added",
      session: { id: registered.id, name: registered.name, workdir: registered.workdir, mute: false, connected: true, agent: registered.agent, capabilities: sessionCapabilities(registered.agent), user_status: registered.user_status, sort_order: registered.sort_order, draft_payload: registered.draft_payload, ...sessionAccountFields(registered) },
    })
    // The one menu refresh of a start, never waited for (card #75).
    telegramMenu.inBackground()
  }
  if (args.model && registered) {
    registry.sessions.setModel(registered.id, args.model)
  }
  if (args.reasoningLevel && registered) {
    registry.sessions.setReasoningLevel(registered.id, args.reasoningLevel)
  }
  if (registered && !registered.internal) {
    telemetry.record("session.created", sessionTelemetryProps(registry.get(registered.id) ?? registered))
  }
  if (wt && registry.get(r.session_id)) {
    registry.sessions.setWorktree(r.session_id, {
      repo_root: wt.repoRoot, base_branch: wt.baseBranch, session_branch: wt.sessionBranch,
    })
  } else if (registry.get(r.session_id)) {
    // Same-workdir continue (worktree: false): copy project/worktree metadata so
    // the new session groups under the real project and Finish stays available.
    // Prefer explicit inheritFrom, else any peer already bound to this workdir.
    const peer =
      (inheritSrc?.repo_root && inheritSrc.session_branch
        ? inheritSrc
        : undefined)
      ?? [...registry.list(), ...registry.listArchived()].find(
        (s) => s.id !== r.session_id && s.workdir === effectiveWorkdir && !!s.repo_root && !!s.session_branch,
      )
    if (peer?.repo_root && peer.session_branch) {
      registry.sessions.setWorktree(r.session_id, {
        repo_root: peer.repo_root,
        base_branch: peer.base_branch || "HEAD",
        session_branch: peer.session_branch,
      })
    }
  }
  gitStatusService.sync(gitServiceSessions())
  return r
}

type SpawnSessionArgs = Parameters<typeof spawnSessionDirect>[0] & {
  /** The launcher: answer as soon as the row exists; its first message (or a background wake) starts it. */
  asleep?: boolean
}

/**
 * Card #75: a session exists the moment it is asked for. Its row is registered asleep, with its name,
 * branch, account and agent's home, and its agent starts on its first wake, through resume, like a
 * session that dozed off. A door that starts a session (spawn_session, delegate, council, the curator,
 * /spawn, a draft's first message) waits for that wake and answers once the agent is up, as before;
 * the launcher (`asleep`) answers at once.
 */
async function spawnSession(args: SpawnSessionArgs): Promise<{ name: string; session_id: string }> {
  if (args.rpcMcpConfig) return spawnSessionDirect(args)
  const agent = args.agent ?? AgentKind.Claude
  const trace = args.perfTrace
  let t = performance.now()
  // An agent that is not installed is refused here so every door says so, instead of a start that never comes up.
  assertAgentInstalled(agent)
  startTraces.mark(trace, "installed", { ms: msSince(t), agent })
  t = performance.now()
  // An unknown, foreign or unsupported account fails the request. No account, or "auto", is Auto
  // (decision #18): the account with the most room left, picked from what is known now (fix 2, card #75).
  const auto = !args.account || args.account === AUTO_ACCOUNT
  const asked = auto ? await brokerAccounts.autoAccount(agent) : args.account
  const requestedAccount = await brokerAccounts.resolveSessionAccount(agent, asked)
  const account = isSystemAccount(requestedAccount) ? undefined : requestedAccount
  startTraces.mark(trace, "account", { ms: msSince(t), auto, account: account ?? "system" })
  const inheritSrc = args.inheritFromSessionId ? registry.sessions.getById(args.inheritFromSessionId) : undefined
  const workdir = normalizeExistingWorkdir(args.workdir)
  // #161: an explicit effort is kept (an imported conversation's own, when it recorded one); none = the user's last
  // pick for this agent, or none at all (never max).
  const reasoningLevel = args.reasoningLevel || defaultEffort(agent, args.model)
  t = performance.now()
  const row = await createAsleep(bornAsleepDeps(), {
    workdir,
    // An explicit name, then the inherited session's; else derived from the folder (the repo, not a worktree).
    requestedName: args.requestedName?.trim() || inheritSrc?.name || undefined,
    agent,
    model: args.model,
    reasoningLevel,
    permissionMode: args.permissionMode,
    account,
    worktree: args.worktree,
    baseBranch: args.baseBranch,
    requireWorktree: args.requireWorktree,
    internal: args.internal,
    parentSessionId: args.parentSessionId,
    workspaceId: args.workspaceId,
    id: args.id,
    worktreeHandle: args.worktreeHandle,
    source: args.source,
    createdBy: args.createdBy,
  }).catch((err) => {
    startTraces.mark(trace, "create_failed", { ms: msSince(t), err: String(err).slice(0, 200) })
    throw err
  })
  // The start's own marks from here on (the worktree at wake, the keeper, initialize) find it by the session's id.
  startTraces.bind(row.id, trace)
  startTraces.mark(trace, "row", { ms: msSince(t), session: row.id, worktree: !!row.session_branch })
  // What this start made, read now: the copy below writes a peer's worktree fields into the same row
  // object, and a failed start must remove only its own branch, never the peer's checkout.
  // #152: a branch the user picked, or another session's copy, was not made by this start.
  const made = row.session_branch && row.repo_root && !args.worktreeHandle && (!row.source_kind || row.source_kind === "new")
    ? { repoRoot: row.repo_root, workdir: row.workdir, branch: row.session_branch }
    : undefined
  if (!row.session_branch) {
    // Same-workdir continue (worktree: false): copy project/worktree metadata so the new session
    // groups under the real project and Finish stays available. Prefer explicit inheritFrom, else any
    // peer already bound to this folder.
    const peer =
      (inheritSrc?.repo_root && inheritSrc.session_branch ? inheritSrc : undefined)
      ?? [...registry.list(), ...registry.listArchived()].find(
        (s) => s.id !== row.id && s.workdir === row.workdir && !!s.repo_root && !!s.session_branch,
      )
    if (peer?.repo_root && peer.session_branch) {
      registry.sessions.setWorktree(row.id, { repo_root: peer.repo_root, base_branch: peer.base_branch || "HEAD", session_branch: peer.session_branch })
    }
  }
  if (!args.asleep) await wakeForDoor(row, made)
  const s = registry.get(row.id) ?? row
  if (!s.internal && !s.parent_session_id) {
    // A door's session is announced once it is up, as before (the create path's full frame replaces
    // this thin one); the launcher's create path announces it itself. One menu refresh, never waited for.
    if (!args.asleep) {
      webChannel?.broadcastToAll({
        type: "session_added",
        session: { id: s.id, name: s.name, workdir: s.workdir, mute: false, connected: true, agent: s.agent, capabilities: sessionCapabilities(s.agent), user_status: s.user_status, sort_order: s.sort_order, draft_payload: s.draft_payload, ...sessionAccountFields(s) },
      })
    }
    telegramMenu.inBackground()
  }
  if (!s.internal) telemetry.record("session.created", sessionTelemetryProps(s))
  gitStatusService.sync(gitServiceSessions())
  return { name: s.name, session_id: s.id }
}

/**
 * A door waits for its session's first wake. One that fails is removed again and its caller hears
 * why, as when a spawn failed before: the row archived, and the branch made for it at Send (with its
 * worktree, if the wake got that far) deleted, since nothing was done in them. Only what this start
 * made (`made`): a shared checkout is its owner's, and a worktree made beforehand (a council's) is its
 * maker's to remove.
 */
async function wakeForDoor(row: Session, made: { repoRoot: string; workdir: string; branch: string } | undefined): Promise<void> {
  doorStarts.add(row.id)
  try {
    await sessionChain.wake(row.id)
  } catch (err) {
    log.warn("session_start_failed", { id: row.id, name: row.name, err: err instanceof Error ? err.message : String(err) })
    try { await sessionManager.kill(row.id) } catch (killErr) { log.warn("session_start_cleanup_failed", { id: row.id, err: String(killErr) }) }
    registry.unregister(row.id)
    if (made) {
      await removeWorktree(made.repoRoot, made.workdir, made.branch, { force: true }).catch((rmErr) => log.warn("session_start_branch_cleanup_failed", { id: row.id, err: String(rmErr) }))
    }
    throw err
  } finally {
    doorStarts.delete(row.id)
  }
}

/** createAsleep's collaborators (card #75); a function declaration, so a start at any point of boot can use it. */
function bornAsleepDeps(): CreateAsleepDeps {
  return {
    registry,
    repoInfo: (dir) => getRepoInfo(dir),
    existingBranches: (repoRoot) => existingBranchNames(repoRoot),
    createBranch: (repoRoot, branch, baseBranch) => createSessionBranch(repoRoot, branch, baseBranch),
    worktreesRoot: () => worktreesRoot(),
    stateDir: STATE_DIR,
    captureBaseCommits: (dir) => captureBaseCommits(dir),
    newId: () => randomUUID(),
  }
}

/** The one create path (spec §4): the launcher (POST /sessions) and spawn_session call it. */
function createSessionWithWorkspace(args: CreateSessionArgs): Promise<CreatedSession> {
  return createSession(sessionCreateDeps(), args)
}

/**
 * delegate (spec §3): a child of `parentId`, linked and hidden in its workspace from the moment its
 * row exists, in the parent's folder ("shared") or a new worktree from the parent's current branch
 * ("worktree", or nothing at all). Its card goes into the parent's subagents, then the task is its
 * first message, from the parent, through the inbox.
 */
async function delegateSession(args: {
  parentId: string; task: string; agent: AgentKind; model?: string; effort?: string; access: string
  checkout: "shared" | "worktree"; title?: string; callId?: string
}): Promise<{ session: string; agent: AgentKind; model: string | null; access: string }> {
  const parent = registry.get(args.parentId)
  if (!parent) throw new Error("unknown session")
  const workspaceId = (db.query("SELECT workspace_id FROM sessions WHERE id = ?").get(parent.id) as { workspace_id: string | null } | null)?.workspace_id ?? undefined
  const trace = startTraces.begin()
  startTraces.mark(trace, "request", { via: "delegate", agent: args.agent, model: args.model, worktree: args.checkout === "worktree", firstMessage: true })
  const t0 = performance.now()
  const r = await spawnSession({
    workdir: parent.workdir,
    requestedName: args.title?.trim() || nameFromTask(args.task),
    agent: args.agent,
    model: args.model,
    reasoningLevel: args.effort,
    permissionMode: args.access,
    worktree: args.checkout === "worktree",
    requireWorktree: args.checkout === "worktree",
    parentSessionId: parent.id,
    workspaceId,
    perfTrace: trace,
  }).catch((err) => {
    startTraces.mark(trace, "failed", { ms: msSince(t0), err: String(err).slice(0, 200) })
    throw err
  })
  startTraces.mark(trace, "created", { ms: msSince(t0), session: r.session_id })
  const child = registry.get(r.session_id)
  if (!child) throw new Error("the child session ended before it was given its task")
  delegatedChildren.started(child, args.task, args.callId)
  inboxDelivery!.send({ name: parent.name, id: parent.id }, [child.id], args.task, "queue")
  return { session: child.id, agent: child.agent, model: child.model ?? null, access: resolvePermissionMode(child.agent, child.permissionMode) }
}

/**
 * council (spec §5): the council is saved and returned at once (createCouncil); its members start in
 * the background, and the card and the caller hear each one start or fail.
 */
async function councilSession(args: StartCouncilArgs): Promise<StartedCouncil> {
  const created = await createCouncil(councilStartDeps(), args)
  void created.run().catch((err) => log.warn("council_start_failed", { council: created.started.council, err: String(err) }))
  return created.started
}

/** council_add (design 2026-10-31 §2): more members for an open council, started like the first ones. */
async function councilAddMembers(args: AddMembersArgs): Promise<{ added: StartedCouncil["members"] }> {
  const created = await addCouncilMembers(councilStartDeps(), args)
  void created.run().catch((err) => log.warn("council_add_failed", { council: args.council, err: String(err) }))
  return { added: created.added }
}

function councilStartDeps(): StartCouncilDeps {
  return {
    store: councilStore,
    session: (id) => registry.sessions.getById(id),
    isLive: (id) => !!registry.get(id),
    assertInstalled: (agent) => assertAgentInstalled(agent),
    workspaceOf: (id) => (db.query("SELECT workspace_id FROM sessions WHERE id = ?").get(id) as { workspace_id: string | null } | null)?.workspace_id ?? undefined,
    repoInfo: (workdir) => getRepoInfo(workdir),
    createWorktree: (opts) => createWorktree(opts),
    removeWorktree: (repoRoot, worktreeDir, sessionBranch, opts) => removeWorktree(repoRoot, worktreeDir, sessionBranch, opts),
    newId: () => randomUUID(),
    spawn: (a) => spawnSession(a),
    kill: (id) => sessionManager.killAndArchive(id, { endedBy: "parent" }),
    opened: (councilId) => councils.opened(councilId),
    memberStarted: (id) => councils.memberStarted(id),
    memberStartFailed: (id, error) => councils.memberStartFailed(id, error),
  }
}

// Model/effort switching lives in SessionManager.applyConfig (the last
// agent-kind ladder moved into the component; per-kind dialects live in
// src/core/agents/<kind>/session.ts). These aliases keep the REST/WS/slash
// call sites' contracts byte-identical.
function switchSessionModel(sessionId: string, newModel: string, opts?: { applyNow?: boolean }): Promise<{ ok: true; status: "applied" | "queued" } | { ok: false; error: string }> {
  return withModelSwitchTelemetry(sessionId, () => sessionManager.applyConfig(sessionId, { model: newModel, applyNow: opts?.applyNow }))
}

function switchSessionReasoningLevel(sessionId: string, newLevel: string, opts?: { applyNow?: boolean }): Promise<{ ok: true; status: "applied" | "queued" } | { ok: false; error: string }> {
  return withModelSwitchTelemetry(sessionId, () => sessionManager.applyConfig(sessionId, { effort: newLevel, applyNow: opts?.applyNow }))
}

// Wire telegram inbound through routing
// Channel-agnostic inbound pipeline — registered for every configured channel.
// The body only touches Channel-interface methods (ch.send) plus in-scope
// closures (classifyInbound/handleSlash/deliverInbound/registry/messageLog/…),
// so the same routing applies to Telegram and WhatsApp alike.
const wireInbound = (ch: Channel) => {
ch.on("inbound", async (msg: InboundMessage) => {
  log.debug(`${ch.name}.inbound`, {
    chat_id: msg.chat_id,
    user_id: msg.user_id,
    text: (msg.text ?? "").slice(0, 80),
    reply_to: msg.reply_to_message_id,
  })
  // #123: this channel's replies are worded in the sender's language (Telegram's language_code), English otherwise.
  const lang = brokerLang(msg.lang)
  const decision = classifyInbound(
    { chat_id: msg.chat_id, text: msg.text ?? "", reply_to: msg.reply_to_message_id },
    registry,
    (cid, mid) => replyOwner.get(`${cid}:${mid}`),
  )
  log.debug("classify", {
    kind: decision.kind,
    ...(decision.kind === "session" ? { name: decision.name } : {}),
    ...(decision.kind === "slash"   ? { cmd:  decision.command } : {}),
    ...(decision.kind === "error"   ? { reason: decision.reason } : {}),
  })

  if (decision.kind === "slash") {
    // Wrap spawnSession for the slash dispatcher: when /spawn fires, we don't
    // yet have a registered session, but we want the new session to become
    // this chat's active once the shim connects back. Record a pending intent.
    const cmdCtx = {
      registry,
      messageLog,
      chat_id: msg.chat_id,
      fromSession: undefined,
      lang: msg.lang,
      spawnSession: async (workdir: string, name?: string, agent?: AgentKind, model?: string, reasoningLevel?: string, permissionMode?: string) => {
        const r = await spawnSession({ workdir, requestedName: name, agent, model, reasoningLevel, permissionMode })
        // The row exists when spawnSession resolves (all agents) — flip the
        // chat's active session directly.
        registry.setActive(msg.chat_id, r.session_id)
        return r
      },
      killSession: (id: string) => sessionManager.killAndArchive(id, { endedBy: "client" }),
      refreshMenu: refreshTelegramMenu,
      listModels: (agent: AgentKind) => modelCache.get(agent).map((m) => ({ id: m.id, displayName: m.displayName })),
      switchModel: switchSessionModel,
      // #161: /effort from a person's chat is their pick, the default for what they start next.
      switchReasoningLevel: async (id: string, level: string, opts?: { applyNow?: boolean }) => {
        const r = await switchSessionReasoningLevel(id, level, opts)
        const s = registry.get(id)
        if (r.ok && s) effortPicked(s.agent, level)
        return r
      },
      switchPermissionMode: (id: string, mode: string) => sessionManager.switchPermissionMode(id, mode),
      listReasoningLevels: (agent: AgentKind, model?: string) =>
        supportedReasoningLevels(agent, lookupModels(agent), model),
      resolveReasoningLevel: (sessionName: string) => {
        const s = registry.get(sessionName)
        return s ? sessionEffort(s) : undefined
      },
      switchFastMode: (id: string, fast: boolean) => sessionManager.applyConfig(id, { fast }),
      fastModeState: (id: string) => {
        const s = registry.get(id)
        if (!s) return { on: false, supported: false }
        return { on: sessionFast(s), supported: supportsFastMode(s.agent, lookupModels(s.agent), s.model) }
      },
      proxyBaseDomain: process.env.MUX_PROXY_BASE_DOMAIN,
      proxyPublicUrl: exposedProxyLinksBaseUrl(),
      resumeFromArchive: (id: string) => resumeFromArchive(id),
      createAgent: (args: { name: string; provider?: AgentKind; model?: string }) => createAgent(createAgentDeps, args),
      interrupt: async (name: string) => {
        const s = registry.get(name)
        return s ? interruptSessionById(s.id) : { ok: false, reason: "no such session" }
      },
    }
    const reply = await handleSlash(decision, cmdCtx)
    await ch.send({ op: "reply", chat_id: msg.chat_id, text: reply.text, disable_notification: false })
    return
  }

  if (decision.kind === "error") {
    const text = decision.reason === "no_active_session"
      ? brokerText(lang, "chat.no_active_session")
      : brokerText(lang, "chat.routing_error", { reason: decision.reason })
    await ch.send({ op: "reply", chat_id: msg.chat_id, text, disable_notification: false })
    return
  }

  // session route
  const session = registry.get(decision.id)
  if (!session) {
    await ch.send({ op: "reply", chat_id: msg.chat_id, text: brokerText(lang, "cmd.no_such_session", { name: decision.name }), disable_notification: false })
    return
  }

  // A suspended session is woken by this message on its chain, after it is logged (below); a failed
  // wake is said in this chat once. Telegram shows no "starting", so it says so here.
  if (session.status === "suspended") {
    await ch.send({ op: "reply", chat_id: msg.chat_id, text: brokerText(lang, "chat.resuming", { name: session.name }), disable_notification: true })
  }

  const activeId = registry.getActive(msg.chat_id)
  if (ch.name === "telegram" && activeId === session.id) {
    const adapter = sessionManager.adapterFor(session.id)
    const pending = adapter?.openRequests?.() ?? []
    if (pending.length > 0) {
      const open = pending[0]!
      const { answerFromTelegramText } = await import("./core/agents/core-bridge/request-map")
      const answer = answerFromTelegramText(open, decision.text)
      if (answer && adapter?.respondRequest) {
        try {
          await adapter.respondRequest(open.requestId, answer)
          const label = open.options.find((o) => o.id === ("optionId" in answer ? answer.optionId : undefined))?.label
            ?? decision.text
          await ch.send({ op: "reply", chat_id: msg.chat_id, text: brokerText(lang, "chat.answered", { label }), disable_notification: true })
        } catch (err) {
          log.warn("request_respond_failed", { session: session.id, err: String(err) })
        }
        return
      }
    }
  }
  log.debug("send_inbound.before", { session: session.name, text: decision.text.slice(0, 80) })
  // chat_id is namespaced ("telegram:<id>" / "whatsapp:<jid>"), so embedding it in
  // the entry id disambiguates the same message_id arriving in DM vs group.
  try {
    messageLog.append(session.id, {
      id: `in:${msg.chat_id}:${msg.message_id}`,
      ts: msg.ts,
      direction: "inbound",
      channel: ch.name,
      chat_id: msg.chat_id,
      message_id: msg.message_id,
      text: decision.text,
      attachments: msg.attachments,
    })
  } catch (err: any) {
    log.error("messages_append_failed", { session: session.name, err: err?.message ?? String(err) })
  }
  try {
    const meta = {
      chat_id: msg.chat_id,
      message_id: msg.message_id,
      user: msg.user,
      user_id: msg.user_id,
      ts: msg.ts,
        ...attachmentMeta(msg.attachments),
    }
    const sent = await deliverToSession(session.id, decision.text, meta)
    if (!sent.handed) {
      log.info("send_inbound.not_delivered", { session: session.name, why: sent.why })
      return
    }
    const r = await sent.turn
    if (!r.ok) {
      log.warn("send_inbound.adapter_missing", { session: session.name, agent: session.agent ?? "claude" })
      await ch.send({
        op: "reply", chat_id: msg.chat_id,
        text: brokerText(lang, "chat.not_responding", { agent: session.agent ?? "claude", name: session.name }),
        disable_notification: false,
      })
    } else {
      log.debug("send_inbound.after", { session: session.name, ok: true })
    }
  } catch (err: any) {
    const msgText = err?.message ?? String(err)
    log.error("send_inbound.error", { session: session.name, err: msgText })
    // Safety net: adapters should emit `error` themselves, but if send() throws
    // without that (or the event is missed), still surface the real reason so the
    // user isn't left on a silent stuck/idle session (seen with grok handoff).
    void notifyAgentError(session.id, session.name, "error", msgText)
  }
})
}
if (telegram) wireInbound(telegram)
if (whatsapp) wireInbound(whatsapp)

// The PWA mirrors a session's WHOLE conversation, including the half that
// happens on Telegram or WhatsApp. That mirror is this listener.
//
// It is no longer the web TRANSPORT: an outbound web row was already broadcast
// by WebChannel.send(), so re-broadcasting it here would show it twice. Every
// other row — inbound from any channel, outbound to telegram/whatsapp — is
// mirrored so the PWA shows the full conversation.
messageLog.on("append", (sessionId, entry) => {
  const deliveredByWebChannel = entry.direction === "outbound" && entry.channel === "web"
  if (!deliveredByWebChannel) {
    webChannel?.broadcastToAll({ type: "message_append", session: sessionId, entry })
  }
  // If a device is actively viewing this session, the new message is already
  // read — advance read status so the unread badge stays clear on every device.
  if (viewingTracker.isAnyExactViewing(sessionId)) advanceRead(sessionId)
})
activityStore.on("append", (sessionId: string, event) => {
  webChannel?.broadcastToAll({ type: "activity_append", session: sessionId, event })
})
bgTaskStore.on("change", (sessionId: string) => {
  childSettle.changed(sessionId)
  webChannel?.broadcastToAll({ type: "bg_tasks", session: sessionId, tasks: bgTaskStore.get(sessionId) })
  // waiting/bgOpen live on agent_state — re-derive whenever tasks move.
  webChannel?.broadcastToAll(agentStateFrame(sessionId))
})
subagentStore.on("change", (sessionId: string, subagent: { background?: boolean }) => {
  childSettle.changed(sessionId)
  webChannel?.broadcastToAll({ type: "subagent_update", session: sessionId, subagent })
  // A background subagent starting or finishing moves the "waiting · N background" count.
  if (subagent.background === true) {
    webChannel?.broadcastToAll(agentStateFrame(sessionId))
  }
})
subagentStore.on("clear", (sessionId: string) => {
  childSettle.changed(sessionId)
  webChannel?.broadcastToAll({ type: "subagents_cleared", session: sessionId })
  webChannel?.broadcastToAll(agentStateFrame(sessionId))
})
agentStateStore.on("change", (sessionId: string, state) => {
  webChannel?.broadcastToAll(agentStateFrame(sessionId, state))
  // Deferred model/effort applies drain on the idle transition (the queue and
  // the rollback-on-failure live in the SessionManager). Fire and forget.
  void sessionManager.drainPendingReapply(sessionId, state.phase)
  settleChanged(sessionId)
  if (state.phase === "running") delegatedChildren.activity(sessionId, state.tool ?? "Working")
  else if (state.phase === "thinking") delegatedChildren.activity(sessionId, "Thinking")
})
agentStateStore.on("change", (sessionId: string, state) => {
  if (state.phase !== "idle") return
  gitStatusService.scheduleRecompute(sessionId)
  const workdir = registry.get(sessionId)?.workdir
  if (workdir) worktreeService.touchWorkdir(workdir)
})
// #122 phase 4: a turn the agent starts after a Browser tab's comments were sent is it having seen them: their pins say so.
agentStateStore.on("change", (sessionId: string, state: { phase: string; workingSince?: number }) => {
  if (state.phase !== "thinking" && state.phase !== "running") return
  if (state.workingSince === undefined) return
  for (const comment of browserCommentStore.markSeen(sessionId, state.workingSince, new Date().toISOString())) {
    webChannel?.broadcastToAll({ type: "browser_comment", sessionId, comment })
  }
})
agentStateStore.on("thoughtComplete", (sessionId: string, durationMs: number, now: number) => {
  const sec = Math.max(1, Math.round(durationMs / 1000))
  activityStore.append(sessionId, { ts: new Date(now).toISOString(), kind: "thinking", title: `Thought for ${sec}s` })
})
messageLog.on("update", (sessionId, entry_id, patch) => {
  webChannel?.broadcastToAll({ type: "message_update", session: sessionId, entry_id, text: patch.text, edited_at: patch.edited_at })
})
messageLog.on("reaction", (sessionId, entry_id, emoji, ts) => {
  webChannel?.broadcastToAll({ type: "message_reaction", session: sessionId, entry_id, emoji, ts })
})
// "remove" and "rename" listeners removed — we no longer broadcast remove on kill,
// and messages reference UUIDs so renaming doesn't affect them

/**
 * Log + deliver one web turn to a live session — the tail of the WS `send` path,
 * shared with the spawn's broker-owned first message so both record and route a
 * turn (text AND attachments) identically.
 */
function routeWebInbound(msg: InboundMessage): Promise<void> {
  return handleWebInbound(msg, {
    messageLog,
    hasSession: (id) => !!registry.get(id),
    // The app sent to a session the broker does not have — it was killed or
    // archived while that client was away. There is no session to hang a
    // message on, so this stays a log line. The app is what must not send
    // into a session it no longer has.
    replyNoSuchSession: async (chat_id, sessionId) => {
      log.warn("web_inbound_no_session", { chat_id, sessionId })
    },
    deliver: async (sid, text, meta) => {
      const sessionEntry = registry.get(sid)
      const sessionId = sessionEntry?.id ?? sid
      log.info("web_inbound_routing", { sid, agent: sessionEntry?.agent ?? "claude" })
      // On the session's chain: a sleeping session (a new one, a dozing one) is woken first.
      const sent = await deliverToSession(sessionId, text, meta)
      if (!sent.handed) {
        log.info("web_inbound_not_delivered", { sid, why: sent.why })
        return
      }
      try {
        const r = await sent.turn
        if (!r.ok) log.warn("web_inbound_adapter_missing", { sid, agent: sessionEntry?.agent ?? "claude" })
      } catch (err: any) {
        const msgText = err?.message ?? String(err)
        log.error("web_inbound_adapter_failed", { sid, err: msgText })
        // Safety net for agents that throw from send() without emitting `error`
        // (or when that event is missed) — show the real message to the user.
        void notifyAgentError(sessionId, sessionEntry?.name ?? sid, "error", msgText)
      }
    },
  })
}

// Wire web inbound → routing → shim
if (webChannel) {
  webChannel.on("inbound", async (msg) => {
    log.info("web_inbound", { target: msg.target_session_id, chat_id: msg.chat_id, text: (msg.text ?? "").slice(0, 80) })
    // Lazy-resume suspended sessions before routing.
    // target_session_id is the session UUID, so resolve by id — registry.get()
    // is keyed by UUID (getById). Resolving a display name instead needs
    // resolveName(); the rest of the web path (hasSession/adapterSend) also
    // uses getById.
    // A sleeping session (born asleep, or dozing) is woken by its message, on its chain, after the
    // message is logged (routeWebInbound): the app shows it starting meanwhile (card #75).
    const targetSession = msg.target_session_id ? registry.get(msg.target_session_id) : undefined
    // First message to a draft (card #75): the draft's own row becomes a session born asleep, with the
    // same id and name, so the chat the user is typing in is the session's, and this message wakes it
    // (routeWebInbound below). The draft row is replaced rather than adopted: deleting it first frees its
    // name for the session. If the session can't be made (its agent isn't installed, the branch can't be
    // made), the draft is put back as it was, with the reason in its chat.
    if (targetSession && targetSession.user_status === "draft") {
      const draftSnapshot = {
        id: targetSession.id,
        name: targetSession.name,
        agent: targetSession.agent,
        workdir: targetSession.workdir,
        model: targetSession.model,
        reasoningLevel: targetSession.reasoningLevel,
        pid: 0,
        user_status: "draft" as const,
        sort_order: targetSession.sort_order,
        draft_payload: targetSession.draft_payload,
      }
      releaseDraftAttachmentRefs(draftSnapshot.draft_payload)
      registry.sessions.deleteById(targetSession.id)   // frees the name, no ghost
      try {
        const started = await spawnSession({
          id: draftSnapshot.id,
          workdir: draftSnapshot.workdir,
          requestedName: draftSnapshot.name,
          agent: draftSnapshot.agent,
          model: draftSnapshot.model,
          reasoningLevel: draftSnapshot.reasoningLevel,
          asleep: true,
        })
        const row = registry.get(started.session_id)
        if (row) announceCreatedSession(row)
      } catch (err: any) {
        log.error("draft_spawn_failed", { id: draftSnapshot.id, name: draftSnapshot.name, err: err?.message ?? String(err) })
        // Restore the draft (same id, still a draft) and re-add it client-side.
        if (!registry.sessions.getById(draftSnapshot.id)) registry.sessions.register(draftSnapshot)
        bumpDraftAttachmentRefs(draftSnapshot.draft_payload)
        webChannel?.broadcastToAll({
          type: "session_added",
          session: {
            id: draftSnapshot.id,
            name: draftSnapshot.name,
            workdir: draftSnapshot.workdir,
            mute: false,
            connected: false,
            agent: draftSnapshot.agent,
            capabilities: sessionCapabilities(draftSnapshot.agent),
            model: draftSnapshot.model,
            reasoningLevel: draftSnapshot.reasoningLevel,
            status: "active",
            user_status: "draft",
            sort_order: draftSnapshot.sort_order,
            draft_payload: draftSnapshot.draft_payload,
          },
        })
        // The draft row was restored just above, so the session exists again and the notice has a home.
        await notifySession(draftSnapshot.id, startFailureNotice("start", draftSnapshot.name, err, undefined, draftSnapshot.agent))
        return
      }
    }
    void routeWebInbound(msg)
  })
}

// Wire the agent-rpc registry now that all its broker-side deps exist
// (spawnSession, killSession, deliverInbound). Workers are claude/haiku sessions
// spawned with a strict rpc-only mcp config, marked internal, and run in a
// neutral scratch workdir. The orchestration dispatch (rpc_resolve/rpc_reject,
// above) settles/fails pending calls against this instance.
const RPC_WORKER_IDLE_MS = Number(process.env.RPC_WORKER_IDLE_SEC ?? 600) * 1000
const RPC_WORKERS_DIR = join(STATE_DIR, "rpc-workers")        // neutral scratch workdir
mkdirSync(RPC_WORKERS_DIR, { recursive: true })
agentRpc = createAgentRpc({
  defaultAgent: AgentKind.Claude,
  defaultModel: "haiku",
  defaultTimeoutMs: 30_000,
  newRequestId: () => randomUUID(),
  now: () => Date.now(),
  buildPrompt: buildRpcPrompt,
  // Kind-aware worker liveness (was: a claude-shaped `connected` poll — a
  // codex/cursor worker would look dead and be respawned on every call):
  // claude workers are alive while a shim reports CONNECTED, adapter-driven
  // workers while their adapter is registered.
  isAlive: (sessionId) => sessionManager.isDeliverable(sessionId),
  killWorker: async (sessionId) => { await killSession(sessionId); unregisterSession(sessionId) },
  deliver: async (sessionId, text) => { await deliverInbound(sessionId, text, {}) },
  spawnWorker: async ({ key, agent, model }) => {
    const safe = key.replace(/[^a-z0-9_-]/gi, "_")
    mkdirSync(join(STATE_DIR, "agents", "rpc"), { recursive: true })
    const mcpPath = join(STATE_DIR, "agents", "rpc", `${safe}.json`)
    writeRpcWorkerMcpConfig(mcpPath)
    const r = await spawnSession({ workdir: RPC_WORKERS_DIR, requestedName: `rpc-${safe}`, agent, model, internal: true, rpcMcpConfig: mcpPath })
    return { sessionId: r.session_id }
  },
})
const supervisor = createSupervisor({
  registry,
  bindSocket: (sid) => server.bind(sid),
  // Agents restart through the same paths as every session: the adapter's own revive, then the
  // normal resume (resolveAttachment and native-id persistence included, for every provider).
  sessionManager: {
    registerSpawnedAdapter: (name, adapter, handle) => sessionManager.registerSpawnedAdapter(name, adapter as never, handle),
    adapterFor: (id) => sessionManager.adapterFor(id),
    resumeSuspended: (s) => sessionManager.resumeSuspended(s as never),
    bootResumeInFlight: (id) => sessionManager.bootResumeInFlight(id),
    reviveArchivedWorkspaceOf: (id) => sessionManager.reviveArchivedWorkspaceOf(id),
  },
  // A row that cannot resume (never had a conversation): start it under its own id, through the
  // same spawn deps as createAgent, so attachments resolve and native ids persist for every provider.
  startAgentFresh: async (s) => {
    await createAgentDeps.spawn({ id: s.id, name: s.name, provider: s.agent as AgentKind, workdir: s.workdir, model: s.model, reasoningLevel: s.reasoningLevel })
  },
  // The tick leaves Agents alone until the boot pass below (after resumeAtBoot) has run.
  awaitBootPass: true,
  // check() first: if the computer just woke, the wake shifts the idle baselines before the reap
  // judges them (this 30 s timer can fire before the wake detector's own tick).
  reapInternalWorkers: () => { wakeDetector.check(); return agentRpc.reapIdle(RPC_WORKER_IDLE_MS) },
})
// Existing installs (any prior sessions, active/suspended/archived) are implicitly
// onboarded and skip the wizard. Only a pristine instance
// stays un-onboarded. Uses SESSIONS, not devices: a fresh install mid-onboarding has
// a claimed device but no sessions yet, so it must not get seeded.
if (!settings.getAppConfig(appConfigEnv).onboarded &&
    (registry.list().length > 0 || registry.listArchived().length > 0)) {
  settings.setAppConfig({ onboarded: true })
  log.info("onboarded_seeded_existing_install", {})
}
// Spec §6: soul.md / focus.md become Agent memory once per install (marker in settings; originals untouched).
try {
  if (runAgentMemoryMigrationOnce({ muxHome: MUX_HOME, settings, log: (id) => log.warn("agent_memory_migration_skipped_bad_id", { id }), agents: registry.listAllAgents().map(s => ({ id: s.id, workdir: s.workdir, is_default: !!s.is_default, created_at: s.created_at })) })) {
    log.info("agent_memory_migrated", {})
  }
} catch (err) { log.warn("agent_memory_migration_failed", { err: String(err) }) }
await reconcileOnStartup({ registry, bindSocket: (sid) => server.bind(sid), supervisor, sessionBackend })


// Sync the first-party plugin and the registry BEFORE resuming sessions: every session's plugins
// reach its agent through its session context at launch (C3; no Codex marketplace install any
// more). Never throws — logs and continues so plugin config can't block boot.
if (!IS_TEST_BROKER) {
  try {
    if (ensureMuxCoreSkills()) {
      log.info("mux_core_skills_synced")
    }
    // Register + enable mux-core in plugins.json if absent — without this a fresh
    // install spawns sessions with zero plugins (no mux skills).
    if (ensureMuxCoreRegistered()) {
      log.info("mux_core_plugin_registered")
    }
    if (ensureOpenCodePluginScopes()) {
      log.info("opencode_plugin_scopes_synced")
    }
    if (ensureGrokPluginScopes()) {
      log.info("grok_plugin_scopes_synced")
    }
    if (ensureAntigravityPluginScopes()) {
      log.info("antigravity_plugin_scopes_synced")
    }
    // Overrides are keyed by session id since #102: re-key the ones written by name, once.
    if (migrateOverridesToSessionIds([...registry.list(), ...registry.listArchived()].map((s) => ({ id: s.id, name: s.name })))) {
      log.info("plugin_overrides_keyed_by_id")
    }
  } catch (err: any) {
    log.warn("mux_core_skill_sync_failed", { err: err?.message ?? String(err) })
  }
}

await sessionManager.resumeAtBoot()
// Agents that resumeAtBoot could not bring back (e.g. a Codex Agent with no thread yet) start here,
// AFTER the normal resume, so the supervisor never races it for the host registration.
await supervisor.superviseAgents()
// Inbox messages appended but not delivered before the last shutdown (inbox spec §1.3, step 5).
// Fire-and-forget: a recipient that never becomes deliverable waits up to a minute, and boot must not.
void inboxDelivery.recoverOnStartup()
// #79: open the stored Channels accounts, redeliver wakes a restart interrupted, start the summary schedule.
void channelsCore.start().catch((err) => log.error("channels_start_failed", { err: err?.message ?? String(err) }))
  .catch((err) => log.warn("inbox_recover_failed", { err: err instanceof Error ? err.message : String(err) }))
  .then(seedChildTasks)

/**
 * Decision #21 across a restart: watch again each live delegated child whose newest input from its parent
 * (its inbox) or the user (its message log) is newer than its newest message to its parent.
 */
function seedChildTasks(): void {
  for (const s of registry.list()) {
    const parent = parentOfChild(s.id)
    if (!parent) continue
    try {
      const own = inboxStore.read(s.id)
      const parents = inboxStore.read(parent)
      const seed = seedFor({
        inputs: [own.filter((m) => m.sender.id === parent).at(-1)?.at, messageLog.lastUserInbound(s.id)],
        lastReport: parents.filter((m) => m.sender.id === s.id).at(-1)?.at,
        // Any supermux notice naming it (quiet, failed turn, crash) told the parent already.
        toldAt: parents.filter((m) => m.sender.id === SUPERMUX_SENDER.id && m.text.includes(`:${s.id}]`)).at(-1)?.at,
        nudgedAt: own.filter((m) => m.sender.id === SUPERMUX_SENDER.id && m.text.startsWith(NUDGE_PREFIX)).at(-1)?.at,
        repliedAt: messageLog.lastReplyAt(s.id),
      })
      if (seed !== "none") childSettle.seed(s.id, { nudged: seed !== "watch", turnSinceNudge: seed === "nudged-turn" })
    } catch (err) { log.warn("delegate_seed_failed", { session: s.id, err: String(err) }) }
  }
  seedMemberTasks()
}

/**
 * The same for council members: the newest council message to a member (its round's question or focus)
 * against its reports for the current round; a supermux notice to the caller naming it told the caller.
 */
function seedMemberTasks(): void {
  for (const s of registry.list()) {
    const membership = councilStore.membership(s.id)
    const council = membership ? councilStore.get(membership.councilId) : undefined
    if (!membership || !council || council.status !== "open" || !registry.get(council.callerSessionId)) continue
    try {
      const own = inboxStore.read(s.id)
      const seed = seedFor({
        inputs: [own.filter((m) => m.sender.id === council.id).at(-1)?.at],
        lastReport: councilStore.reports(council.id, council.currentRound).filter((r) => r.memberSessionId === s.id).at(-1)?.at,
        toldAt: inboxStore.read(council.callerSessionId)
          .filter((m) => m.sender.id === SUPERMUX_SENDER.id && m.text.includes(`:${s.id}]`)).at(-1)?.at,
        nudgedAt: own.filter((m) => m.sender.id === SUPERMUX_SENDER.id && m.text.startsWith(MEMBER_NUDGE_PREFIX)).at(-1)?.at,
        repliedAt: messageLog.lastReplyAt(s.id),
      })
      if (seed !== "none") childSettle.seed(s.id, { nudged: seed !== "watch", turnSinceNudge: seed === "nudged-turn" })
    } catch (err) { log.warn("council_member_seed_failed", { session: s.id, err: String(err) }) }
  }
}
// Git appearing (or its install action changing) reaches every client.
gitRequirement.onChange((requirements) => {
  webChannel?.broadcastToAll({ type: "host_requirements", requirements })
})
// Keep-awake changes (toggled, released on battery, gave up) reach every client.
keepAwake.onChange((state) => {
  webChannel?.broadcastToAll({ type: "keep_awake", keepAwake: state })
})
// After a sleep (spec "Wake reconnect, sleep ≠ idle"): sleep is not idleness, the relay reconnects
// now instead of after the tunnel's keepalive timeout, every client resubscribes for a fresh snapshot, and the
// git requirement and the power source are re-checked.
wakeDetector.onWake((sleptMs) => {
  runWakeActions({
    shiftIdle: (ms) => agentRpc.shiftIdle(ms),
    refreshRelay: () => relayProvider.refreshAfterWake?.() ?? Promise.resolve(),
    recheckGit: () => gitRequirement.recheck(),
    refreshKeepAwake: () => keepAwake.refresh(),
    broadcast: (frames) => { for (const f of frames) webChannel?.broadcastToAll(f) },
    resyncClients: () => webChannel?.resyncClients("resync after wake") ?? 0,
    log: (event, data) => log.info(event, data),
  }, sleptMs, () => [
    { type: "host_requirements", requirements: gitRequirement.requirements() },
    { type: "keep_awake", keepAwake: keepAwake.state() },
  ])
})
wakeDetector.start()
// Housekeeping at boot is intentionally NON-DESTRUCTIVE: collapse every cursor
// home's runtime to a symlink at the shared copy (safe, idempotent) and only
// LOG any orphan-looking homes. Actual deletion lives solely in the explicit
// scripts/reclaim-agent-homes.ts, which reads every session row from the DB.
// `knownHomes` MUST union active+archived — archived sessions are resumable
// (resumeFromArchive) but absent from registry.list()'s in-memory cache.
if (!IS_TEST_BROKER) {
  const knownHomes = new Set(
    [...registry.list(), ...registry.listArchived()]
      .filter((s) => s.agent_home)
      .map((s) => s.agent_home as string),
  )
  const { linked } = reclaimCursorHomes()
  const { candidates } = gcOrphanAgentHomes(knownHomes, { dryRun: true })
  if (linked.length || candidates.length) {
    log.info("agent_home_housekeeping", {
      cursor_linked: linked.length,
      orphan_candidates: candidates.length,
      note: candidates.length ? "run scripts/reclaim-agent-homes.ts to reclaim" : undefined,
    })
  }
}
// Sweep stale runtime-assets directories from previous versions.
try {
  const swept = sweepRuntimeAssets(STATE_DIR, BUILD_VERSION)
  if (swept.length) log.info("runtime_assets_swept", { removed: swept })
} catch (err) { log.warn("runtime_assets_sweep_failed", { err: String(err) }) }
await refreshTelegramMenu()
if (webChannel) {
  // No named proxy may point at the broker itself (Registry.refuseProxyPort says why). Both: the configured port, and the
  // one actually bound (they differ only for port 0).
  if (MUX_WEB_PORT) registry.refuseProxyPort(MUX_WEB_PORT)
  await webChannel.start()
  registry.refuseProxyPort(webChannel.boundPort)
}
log.info("limit_waits_loaded", limitWaits.load())
telemetry.start()
{
  const t = telemetryState()
  if (t.enabled && !t.noticeShown) {
    log.info("telemetry_notice", { message: "supermux sends anonymous usage events (no prompts, code, paths or names). Every field, and how to turn it off: https://github.com/UstaLabs/supermux/blob/main/TELEMETRY.md" })
    settings.set(SETTINGS_KEY_TELEMETRY, mergeTelemetrySetting(settings.get(SETTINGS_KEY_TELEMETRY), { noticeShown: true }))
  }
  telemetry.record("broker.started", brokerTelemetryProps())
}
// Begin probing exposed proxies (kicks an immediate refresh, then polls). Only
// meaningful with a web channel, but harmless otherwise; onChange no-ops when
// webChannel is undefined.
proxyLivenessMonitor.start()
void appletService.start().catch((err) => log.warn("applets_start_failed", { err: err?.message ?? String(err) }))
worktreeService.start()
if (!IS_TEST_BROKER) {
  // The lists learned last run answer GET /models at once; the refresh below replaces them.
  seedModelCache(modelCache, learnedModels, Object.keys(modelDiscoverers) as AgentKind[])
  refreshModels().catch((err) => log.warn("model_cache_init_failed", { err: String(err) }))
}
const modelRefreshInterval = IS_TEST_BROKER ? undefined : setInterval(() => {
  refreshModels()
    .catch((err) => log.warn("model_refresh_failed", { err: String(err) }))
}, MODEL_REFRESH_INTERVAL_MS)
// --- Nightly knowledge curator ---------------------------------------------
// At MUX_CURATOR_HOUR:00 local, spawn a short-lived claude session that reads the
// last 24h of sessions and curates ~/.mux (commit + push + digest to the
// chat). Disabled unless MUX_CURATOR_ENABLED=1. MUX_CURATOR_RUN_NOW=1 fires one run
// ~10s after boot for testing.
{
  const curatorDeps: CuratorDeps = {
      // Web is one logical channel: the curator targets the constant "web" chat
      // and its digest/notice fans out to all devices.
      chatId: "web",
      repoPath: MUX_HOME,
      promptPath: curatorPromptPath(STATE_DIR),
      spawn: async ({ workdir, name }) => {
        // Agent/model/effort come from curator settings (Settings → Curator),
        // same knobs as session launch / PA create. Read live so a Save mid-day
        // applies to the next run without restarting the broker.
        const c = settings.getCurator()
        const r = await spawnSession({
          workdir,
          requestedName: name,
          agent: c.agent,
          model: c.model,
          reasoningLevel: c.reasoningLevel,
        })
        return { name: r.name }
      },
      waitReady: async (name) => {
        // Kind-aware readiness (was: a claude-shaped `connected` poll — a codex
        // curator never attaches a channel shim, so the old wait burned the full
        // budget and delivery then queued into inbound_undeliverable): claude is
        // ready when its shim reports CONNECTED; adapter-driven kinds when their
        // adapter lands in the runtime map. ~30s budget (cold start + connect).
        for (let i = 0; i < 600; i++) {
          const s = registry.get(name) ?? registry.resolveName(name)
          if (s && sessionManager.isDeliverable(s.id)) return s.id
          await new Promise((res) => setTimeout(res, 50))
        }
        const s = registry.get(name) ?? registry.resolveName(name)
        return s?.id // fall back to whatever we have; deliver-retry is the backstop
      },
      sendInbound: async (sid, content, cid) => {
        // Through the ONE funnel (adapter for codex/cursor/…, shim socket for
        // claude). Deliberately NO message_id in meta: run.ts re-sends on a
        // refused delivery and the funnel's dedupe would swallow that retry. A
        // not-ready result is logged and returned as false — the deliverUntilActive
        // retry/backstop in core/curator/run.ts owns recovery.
        const r = await sessionManager.deliver(sid, content, { chat_id: cid })
        if (!r.ok) log.warn("curator_deliver_not_ready", { sid, reason: r.reason })
        return r.ok
      },
      isIdle: (sid) => (agentStateStore.get(sid)?.phase ?? "idle") === "idle",
      getActive: (cid) => registry.getActive(cid),
      setActive: (cid, name) => {
        const s = registry.get(name) ?? registry.resolveName(name)
        if (s) registry.setActive(cid, s.id)
      },
      // #193: by session ID — the curator renames itself on its first turn, so the old
      // archive-by-name found nothing and every night's session (and copy) was left behind.
      unmerged: async (sid) => {
        const copy = curatorCopyOf(sid)
        return copy ? unmergedReason(copy) : undefined
      },
      cleanup: async (sid) => {
        const copy = curatorCopyOf(sid) // read before the session is archived
        if (registry.get(sid)) await sessionManager.killAndArchive(sid)
        if (copy) await removeCuratorCopy(copy)
      },
      postNotice: async (_cid, text) => {
        await firePushToAll({
          sender: pushSender, nativeSender, nativeDevices,
          devices: () => pushStore.all().map((s) => s.device),
          payload: { session: "curator", text, ts: new Date().toISOString() },
          trigger: "curator",
          decide: () => pushVerdict({ kind: "supermux" }, "notice"),
        })
      },
      reindex: () => { searchStore.rebuildKnowledge() },
  }
  function curatorCopyOf(sid: string): CuratorCopy | undefined {
    const s = registry.get(sid)
    if (!s?.repo_root || !s.session_branch || !s.base_branch) return undefined
    return { repoRoot: s.repo_root, worktreeDir: s.workdir, sessionBranch: s.session_branch, baseBranch: s.base_branch }
  }
  curatorScheduler = new CuratorScheduler(() => runCurator(curatorDeps))
  curatorScheduler.reconfigure(settings.getCurator())
  runCuratorNow = () => runCurator(curatorDeps)
  if (process.env.MUX_CURATOR_RUN_NOW === "1") {
    setTimeout(() => void runCurator(curatorDeps), 10_000)
    log.info("curator_run_now_armed")
  }
}

// The graceful shutdown's listeners, before the channels start: Telegram's long poll below never returns until
// shutdown, and listeners registered after it were never registered at all (#29). A broker with Telegram on then
// died at every SIGTERM without its graceful shutdown, and stopped or restarted alike.
process.on("SIGTERM", () => gracefulShutdown("SIGTERM"))
process.on("SIGINT",  () => gracefulShutdown("SIGINT"))

// Telegram long-polling (grammy bot.start()) does not resolve until shutdown, so it
// MUST be the last awaited call at boot — anything awaited after it never runs.
// WhatsApp's start() is quick (bind webhook + one status probe), so start it BEFORE
// the Telegram gate; otherwise the channel silently never comes up.
if (whatsapp) await whatsapp.start()
if (telegram) await telegram.start()

async function gracefulShutdown(signal: string) {
  if (shuttingDown) return
  shuttingDown = true
  // A restart (one this broker scheduled, or one the desktop app announced before restarting it) leaves the agents to
  // the broker that comes back; a plain stop shuts them down.
  const agents = agentsCloseMode()
  log.info("graceful_shutdown", { signal, agents })
  try {
    terminalManager.shutdown()
  } catch (err: any) { log.warn("terminal_shutdown_failed", { err: err?.message }) }
  try {
    await displayManager.stopAll()
  } catch (err: any) { log.warn("display_shutdown_failed", { err: err?.message }) }
  try {
    proxyLivenessMonitor.stop()
  } catch (err: any) { log.warn("proxy_liveness_stop_failed", { err: err?.message }) }
  try {
    appletService.shutdown()
  } catch (err: any) { log.warn("applets_shutdown_failed", { err: err?.message }) }
  try {
    if (webChannel) await webChannel.stop()
  } catch (err: any) { log.warn("webChannel_stop_failed", { err: err?.message }) }
  try {
    updateChecker?.stop()
  } catch (err: any) { log.warn("update_checker_stop_failed", { err: err?.message }) }
  try {
    wakeDetector.stop()
    keepAwake.stop()
  } catch (err: any) { log.warn("keep_awake_stop_failed", { err: err?.message ?? String(err) }) }
  try {
    await relayProvider.stop()
  } catch (err: any) { log.warn("relay_provider_stop_failed", { err: err?.message ?? String(err) }) }
  if (telegram) try {
    await telegram.stop()
  } catch (err: any) { log.warn("telegram_stop_failed", { err: err?.message }) }
  if (whatsapp) try {
    await whatsapp.stop()
  } catch (err: any) { log.warn("whatsapp_stop_failed", { err: err?.message ?? String(err) }) }
  try {
    supervisor.stop()
  } catch (err: any) { log.warn("supervisor_stop_failed", { err: err?.message }) }
  try {
    brokerAccounts.close()
  } catch (err: any) { log.warn("accounts_close_failed", { err: err?.message ?? String(err) }) }
  try {
    await closeGrokCoreHost(agents)
  } catch (err: any) { log.warn("grok_core_host_close_failed", { err: err?.message ?? String(err) }) }
  try {
    await closeAntigravityCoreHost(agents)
  } catch (err: any) { log.warn("antigravity_core_host_close_failed", { err: err?.message ?? String(err) }) }
  try {
    await closeCodexCoreHost(agents)
  } catch (err: any) { log.warn("codex_core_host_close_failed", { err: err?.message ?? String(err) }) }
  try {
    await closeOpenCodeCoreHost(agents)
  } catch (err: any) { log.warn("opencode_core_host_close_failed", { err: err?.message ?? String(err) }) }
  try {
    await closeCursorCoreHost(agents)
  } catch (err: any) { log.warn("cursor_core_host_close_failed", { err: err?.message ?? String(err) }) }
  try {
    await closeClaudeCoreHost(agents)
  } catch (err: any) { log.warn("claude_core_host_close_failed", { err: err?.message ?? String(err) }) }
  try {
    curatorScheduler?.stop()
  } catch (err: any) { log.warn("curator_scheduler_stop_failed", { err: err?.message }) }
  try {
    clearInterval(gcInterval)
    if (modelRefreshInterval) clearInterval(modelRefreshInterval)
  } catch (err: any) { log.warn("gc_interval_clear_failed", { err: err?.message ?? String(err) }) }
  try {
    await telemetry.stop()
  } catch (err: any) { log.warn("telemetry_stop_failed", { err: err?.message ?? String(err) }) }
  try {
    db.close()
  } catch (err: any) { log.warn("db_close_failed", { err: err?.message ?? String(err) }) }
  process.exit(0)
}

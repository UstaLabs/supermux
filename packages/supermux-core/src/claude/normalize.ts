/** Claude headless stream-json mapper. */
import type { AgentUpdate, ContextBreakdown, SubagentSnapshot } from "../types.js"
import type { AgentCommandEntry, AgentModelEntry, NormalizedBody, PlanEntryStatus, SubagentEndedBy, SubagentStats, TaskKind } from "../events/normalized.js"
import { ACCOUNT_UNAVAILABLE_ERROR, NOT_SIGNED_IN_ERROR } from "../accounts/policy.js"
import { REASON, SUBAGENT_STATE_METHOD, actionFields, actionsKey, endedReason, shortReason, type SubagentActions } from "../subagent-actions.js"

function rec(value: unknown): Record<string, unknown> | undefined {
  if (!value || typeof value !== "object" || Array.isArray(value)) return
  return value as Record<string, unknown>
}

function str(value: unknown): string | undefined {
  return typeof value === "string" && value ? value : undefined
}

function num(value: unknown): number | undefined {
  return typeof value === "number" && Number.isFinite(value) ? value : undefined
}

/**
 * Claude's command list (the `initialize` / `reload_plugins` reply and the `commands_changed` push):
 * `{name, description, argumentHint, aliases, builtin}` rows. Undefined when `value` is not a list.
 */
/**
 * An initialize (or reload_plugins) reply as it goes to the host: everything but the signed-in `account` (its e-mail,
 * organization, plan), which the reply carries and which no event, record, log or client may hold (#129).
 */
export function initializeReplyForHost(reply: unknown): unknown {
  const outer = rec(reply)
  const inner = rec(outer?.response)
  if (!outer || !inner || !("account" in inner)) return reply
  const { account: _account, ...rest } = inner
  return { ...outer, response: rest }
}

/** The models an initialize reply lists (Claude Code 2.1.308's shape); undefined when it lists none. */
function claudeModels(value: unknown): AgentModelEntry[] | undefined {
  if (!Array.isArray(value)) return undefined
  const out: AgentModelEntry[] = []
  for (const item of value) {
    const row = rec(item)
    const id = str(row?.value)
    if (!row || !id) continue
    // Effort levels count only on a model that takes an effort.
    const efforts = row.supportsEffort === true && Array.isArray(row.supportedEffortLevels)
      ? row.supportedEffortLevels.filter((e): e is string => typeof e === "string" && e !== "")
      : []
    out.push({
      value: id,
      name: str(row.displayName) ?? id,
      ...(typeof row.description === "string" ? { description: row.description } : {}),
      ...(str(row.resolvedModel) ? { resolved: str(row.resolvedModel)! } : {}),
      ...(efforts.length ? { efforts } : {}),
      ...(row.supportsFastMode === true ? { fast: true as const } : {}),
    })
  }
  return out.length ? out : undefined
}

function claudeCommands(value: unknown): AgentCommandEntry[] | undefined {
  if (!Array.isArray(value)) return undefined
  const out: AgentCommandEntry[] = []
  for (const item of value) {
    const row = rec(item)
    const name = str(row?.name)
    if (!row || !name) continue
    const hint = str(row.argumentHint)
    const aliases = Array.isArray(row.aliases) ? row.aliases.filter((a): a is string => typeof a === "string" && a !== "") : []
    out.push({
      name,
      ...(typeof row.description === "string" ? { description: row.description } : {}),
      ...(hint ? { argumentHint: hint } : {}),
      ...(aliases.length ? { aliases } : {}),
      ...(row.builtin === true ? { builtin: true } : {}),
    })
  }
  return out
}

function planStatus(status: unknown): PlanEntryStatus {
  if (status === "in_progress" || status === "inProgress") return "in_progress"
  if (status === "completed") return "completed"
  return "pending"
}

function outputText(value: unknown): unknown {
  if (typeof value === "string") return value
  if (Array.isArray(value)) {
    return value.map(part => {
      if (typeof part === "string") return part
      const row = rec(part)
      if (row && typeof row.text === "string") return row.text
      return JSON.stringify(part)
    }).join("")
  }
  return value
}

function bashOutput(input: Record<string, unknown> | undefined, result: unknown): string | undefined {
  const fromResult = outputText(result)
  if (typeof fromResult === "string" && fromResult) return fromResult
  const cmd = str(input?.command)
  return cmd
}

function fileDiffFrom(input: Record<string, unknown> | undefined, result: unknown): { path: string; diff: string; changeKind?: string } | undefined {
  const path = str(input?.file_path) ?? str(input?.path)
  if (!path) return
  const oldText = typeof input?.old_string === "string" ? input.old_string : undefined
  const newText = typeof input?.new_string === "string" ? input.new_string : typeof input?.content === "string" ? input.content : undefined
  if (typeof input?.diff === "string") return { path, diff: input.diff }
  const row = rec(result)
  if (row && typeof row.diff === "string") return { path, diff: row.diff, ...(typeof row.kind === "string" ? { changeKind: row.kind } : {}) }
  if (newText != null) {
    const diff = oldText != null ? `--- a/${path}\n+++ b/${path}\n@@\n${editLines(oldText, newText).join("\n")}` : newText
    return { path, diff, changeKind: oldText != null ? "update" : "add" }
  }
  return
}

/**
 * The lines of an Edit's diff, from the text it replaces and the text it puts there: the lines both start and end
 * with are context, and every line between has its own `-` or `+` (an edit of several lines is one change, not a
 * minimal diff). A newline both texts end in ends their last line.
 */
function editLines(oldText: string, newText: string): string[] {
  const shared = oldText.endsWith("\n") && newText.endsWith("\n")
  const before = (shared ? oldText.slice(0, -1) : oldText).split("\n")
  const after = (shared ? newText.slice(0, -1) : newText).split("\n")
  let start = 0
  while (start < before.length && start < after.length && before[start] === after[start]) start++
  let end = 0
  while (end < before.length - start && end < after.length - start && before.at(-1 - end) === after.at(-1 - end)) end++
  return [
    ...before.slice(0, start).map(line => ` ${line}`),
    ...before.slice(start, before.length - end).map(line => `-${line}`),
    ...after.slice(start, after.length - end).map(line => `+${line}`),
    ...before.slice(before.length - end).map(line => ` ${line}`),
  ]
}

export type ClaudeNormalizer = ((update: AgentUpdate) => NormalizedBody[]) & {
  flush: () => NormalizedBody[]
  /** Subagent that owns a child tool_use id (for permission attribution). */
  subagentForTool: (toolUseId: string) => string | undefined
  /** Look a subagent up by its id, task_id or spawning tool_use id. */
  subagent: (id: string) => { id: string; taskId: string; open: boolean } | undefined
  /** The client asked Claude to stop it (stop_task): its `cancelled` end is `endedBy: "client"`. */
  markClientStop: (id: string) => void
  /** Undo markClientStop when stop_task itself failed. */
  clearClientStop: (id: string) => void
  /** Seed subagents remembered from before a resume; returns their state as this process sees it. */
  restore: (snapshots: SubagentSnapshot[], options: { stillRunning: boolean }) => SubagentSnapshot[]
}

type Tool = { name: string; input?: Record<string, unknown> }

type Subagent = {
  id: string
  /** task_id once known (when the id is a provisional tool_use id). */
  taskId?: string
  toolUseId?: string
  name?: string
  description?: string
  prompt?: string
  background?: boolean
  activity?: string
  stats?: SubagentStats
  /** A run is open (started/resumed and no terminal yet). */
  open: boolean
  /** Terminal status announced by task_updated, waiting for task_notification's summary. */
  pendingStatus?: string
  tools: Map<string, Tool>
  blocks: Map<string, number>
  /** Last terminal phase (when not open). */
  ended?: "completed" | "failed" | "cancelled"
  endedBy?: SubagentEndedBy
  /** The client sent stop_task for this run. */
  clientStop?: boolean
  /** The parent model called TaskStop on this run. */
  parentStop?: boolean
  /** Claude refused a SendMessage to it (its own words, shortened). */
  refusal?: string
  /** Resumed by SendMessage with no record of its spawn call: the next unknown child frame is its. */
  awaitingSpawn?: boolean
  /** Flags last put on a body (to emit a progress when they change). */
  emitted?: string
}

type BackgroundTask = { taskId: string; kind: TaskKind; label?: string; parentCallId?: string; subagentId?: string; done: boolean }

const MAX_TRACKED = 512

function bounded<K, V>(map: Map<K, V>, key: K, value: V): void {
  if (map.has(key)) map.delete(key)
  map.set(key, value)
  while (map.size > MAX_TRACKED) {
    const oldest = map.keys().next().value
    if (oldest === undefined) break
    map.delete(oldest)
  }
}

function taskKindOf(type: string | undefined): TaskKind {
  if (type === "local_bash") return "shell"
  if (type && type.includes("monitor")) return "monitor"
  return "workflow"
}

function isAgentTask(frame: Record<string, unknown>): boolean {
  const type = str(frame.task_type)
  return type === "local_agent" || type === "remote_agent" || (type === undefined && str(frame.subagent_type) !== undefined)
}

function terminalOf(status: string | undefined): "completed" | "failed" | "cancelled" | undefined {
  if (!status) return
  if (status === "completed" || status === "success") return "completed"
  if (status === "failed" || status === "error" || status === "errored") return "failed"
  if (status === "stopped" || status === "killed" || status === "cancelled" || status === "canceled" || status === "aborted" || status === "interrupted") return "cancelled"
  return
}

function statsOf(usage: unknown): SubagentStats | undefined {
  const row = rec(usage)
  if (!row) return
  const stats: SubagentStats = {}
  const toolCalls = num(row.tool_uses)
  const tokens = num(row.total_tokens)
  const durationMs = num(row.duration_ms)
  if (toolCalls !== undefined) stats.toolCalls = toolCalls
  if (tokens !== undefined) stats.tokens = tokens
  if (durationMs !== undefined) stats.durationMs = durationMs
  return Object.keys(stats).length ? stats : undefined
}

const CATEGORY_KINDS = new Set(["used", "deferred", "buffer", "free"])

/** Claude's get_context_usage reply → the breakdown (#144). Its grid and colours are the TUI's; they are dropped. */
export function claudeContextBreakdown(reply: unknown): ContextBreakdown | undefined {
  const r = rec(reply)
  const used = num(r?.totalTokens)
  const size = num(r?.maxTokens)
  if (!r || used == null || size == null) return undefined
  const rows = (value: unknown) => (Array.isArray(value) ? value : []).map(rec).filter((row): row is Record<string, unknown> => !!row)
  const categories = rows(r.categories).flatMap(row => {
    const id = str(row.id), name = str(row.name), tokens = num(row.tokens), kind = str(row.kind)
    return id && name && tokens != null && kind && CATEGORY_KINDS.has(kind)
      ? [{ id, name, tokens, kind: kind as ContextBreakdown["categories"][number]["kind"] }] : []
  })
  const mcpTools = rows(r.mcpTools).flatMap(row => {
    const server = str(row.serverName), full = str(row.name), tokens = num(row.tokens)
    if (!server || !full || tokens == null) return []
    // mcp__<server>__<tool>: the tool's own name is what follows the server's prefix.
    const name = full.startsWith(`mcp__${server}__`) ? full.slice(`mcp__${server}__`.length) : full
    return [{ server, name, tokens, loaded: row.isLoaded !== false }]
  })
  const mcpInstructions = rows(r.mcpInstructions).flatMap(row => {
    const server = str(row.serverName), tokens = num(row.tokens)
    return server && tokens != null ? [{ server, tokens }] : []
  })
  const skills = rows(rec(r.skills)?.skillFrontmatter).flatMap(row => {
    const name = str(row.name), tokens = num(row.tokens), source = str(row.source)
    return name && tokens != null ? [{ name, tokens, ...(source ? { source } : {}) }] : []
  })
  const memoryFiles = rows(r.memoryFiles).flatMap(row => {
    const path = str(row.path), tokens = num(row.tokens), type = str(row.type)
    return path && tokens != null ? [{ path, ...(type ? { type } : {}), tokens }] : []
  })
  const threshold = r.isAutoCompactEnabled !== false ? num(r.autoCompactThreshold) : undefined
  return {
    used, size, ...(threshold != null ? { threshold } : {}), categories,
    ...(mcpTools.length ? { mcpTools } : {}),
    ...(mcpInstructions.length ? { mcpInstructions } : {}),
    ...(skills.length ? { skills } : {}),
    ...(memoryFiles.length ? { memoryFiles } : {}),
  }
}

/** The window of the model the conversation runs on, from a result's modelUsage (the largest one if it isn't listed). */
function contextWindow(modelUsage: Record<string, unknown> | undefined, model: string | undefined): number | undefined {
  if (!modelUsage) return undefined
  const own = model ? num(rec(modelUsage[model])?.contextWindow) : undefined
  if (own != null) return own
  const all = Object.values(modelUsage).map(v => num(rec(v)?.contextWindow)).filter((v): v is number => v != null)
  return all.length ? Math.max(...all) : undefined
}

export function createClaudeNormalizer(): ClaudeNormalizer {
  let streamMessageId = "message"
  /** Index of the stream block currently open (content_block_start), per streamed message. */
  let streamBlock: { messageId: string; index: number } | undefined
  const assistant = new Map<string, string>()
  const reasoning = new Map<string, string>()
  const tools = new Map<string, Tool>()
  /** Per-message count of blocks already seen in assistant frames (Claude sends one frame per block). */
  const mainBlocks = new Map<string, number>()
  const subagents = new Map<string, Subagent>()
  /** tool_use_id (Agent call, SendMessage call) and task_id → canonical subagent id. */
  const aliases = new Map<string, string>()
  /** Child tool_use_id → subagent id (for tasks a subagent owns). */
  const childTools = new Map<string, string>()
  const tasks = new Map<string, BackgroundTask>()
  /** Non-agent tasks announced in the foreground (not yet a `task`), in case they get backgrounded. */
  const foregroundTasks = new Map<string, BackgroundTask>()
  /** Listed by background_tasks_changed before their task_started arrived. */
  const listedTasks = new Set<string>()
  /**
   * Claude's own synthetic message for an API error that ends the turn (`is_api_error_message`, e.g. "Not logged
   * in · Please run /login"): its result repeats the text as the turn's error, so it is held, not a reply (#110).
   */
  let apiError: { code?: string; bodies: NormalizedBody[] } | undefined
  /**
   * How full the context window is (#144): the main thread's latest request (its input, cache reads and cache writes),
   * and the window, which only the result's modelUsage carries. `reported` is the last size sent, so the several
   * frames of one request report once.
   */
  const context: { used?: number; size?: number; model?: string; reported?: number } = {}
  /** #146: the cache life the main thread's requests last wrote at, so it is reported once per change. */
  let cacheTtl: "1h" | "5m" | undefined
  function cacheTtlUpdate(message: Record<string, unknown>): NormalizedBody[] {
    const cc = rec(rec(message.usage)?.cache_creation)
    if (!cc) return []
    const hour = num(cc.ephemeral_1h_input_tokens) ?? 0, five = num(cc.ephemeral_5m_input_tokens) ?? 0
    const next = hour > 0 ? "1h" as const : five > 0 ? "5m" as const : undefined
    if (!next || next === cacheTtl) return []
    cacheTtl = next
    return [{ kind: "usage", cacheTtl: next }]
  }
  /**
   * A compaction under way (#144): "compacting" opens it, compact_boundary gives its sizes, and Claude's summary (a
   * synthetic replayed user frame) or the turn's result completes it.
   */
  let compaction: { id: string; trigger?: "manual" | "auto"; before?: number; after?: number; bounded?: boolean } | undefined
  const COMPACT_SUMMARY = "This session is being continued from a previous conversation"

  function compactionDone(summary?: string): NormalizedBody[] {
    if (!compaction?.bounded) return []
    const done = compaction
    compaction = undefined
    return [{
      kind: "compaction", compactionId: done.id, status: "completed",
      ...(done.trigger ? { trigger: done.trigger } : {}),
      ...(done.before != null ? { before: done.before } : {}),
      ...(done.after != null ? { after: done.after } : {}),
      ...(summary ? { summary } : {}),
    }]
  }

  function requestSize(message: Record<string, unknown>): number | undefined {
    const usage = rec(message.usage)
    if (!usage || message.model === "<synthetic>") return undefined
    const used = (num(usage.input_tokens) ?? 0) + (num(usage.cache_read_input_tokens) ?? 0) + (num(usage.cache_creation_input_tokens) ?? 0)
    return used > 0 ? used : undefined
  }
  function contextUpdate(): NormalizedBody[] {
    if (context.used == null || context.size == null || context.used === context.reported) return []
    context.reported = context.used
    return [{ kind: "usage", context: { used: context.used, size: context.size } }]
  }

  function take(kind: "assistant" | "reasoning"): NormalizedBody[] {
    const map = kind === "assistant" ? assistant : reasoning
    if (!map.size) return []
    const out: NormalizedBody[] = []
    for (const [id, text] of map) {
      if (kind === "assistant") out.push({ kind: "assistant-message", messageId: id, text })
      else out.push({ kind: "reasoning", reasoningId: id, redacted: !text, ...(text ? { text } : {}) })
    }
    map.clear()
    return out
  }

  function attribute<T extends NormalizedBody>(body: T, subagentId: string | undefined): T {
    return subagentId ? { ...body, subagentId } : body
  }

  function subagentBody(sub: Subagent, phase: Extract<NormalizedBody, { kind: "subagent" }>["phase"], extra: Partial<Extract<NormalizedBody, { kind: "subagent" }>> = {}): NormalizedBody {
    const body: Extract<NormalizedBody, { kind: "subagent" }> = { kind: "subagent", subagentId: sub.id, phase }
    if (phase === "started" || phase === "resumed") {
      if (sub.toolUseId) body.parentCallId = sub.toolUseId
      if (sub.name) body.name = sub.name
      if (sub.description) body.description = sub.description
      if (sub.prompt) body.prompt = sub.prompt
      if (sub.background !== undefined) body.background = sub.background
      body.messaging = "relay"
    }
    if (sub.taskId && sub.taskId !== sub.id) body.nativeId = sub.taskId
    if (!sub.open && sub.endedBy && (phase === "completed" || phase === "failed" || phase === "cancelled")) body.endedBy = sub.endedBy
    const actions = actionsOf(sub)
    sub.emitted = actionsKey(actions)
    return { ...body, ...actionFields(actions), ...extra }
  }

  /**
   * Claude's own rule (Claude Code bundle, verified live 2026-10-03): SendMessage reaches a running
   * agent (queued for its next tool round) and resumes a completed one or one its parent stopped
   * with TaskStop, but refuses one the USER stopped (stop_task) — and keeps refusing after a
   * restart. Stop (stop_task) only means something while it runs.
   */
  function actionsOf(sub: Subagent): SubagentActions {
    if (sub.open) return { canMessage: true, canStop: true, actionsSource: "derived" }
    const stop = endedReason(sub.ended)
    if (sub.refusal) return { canMessage: false, cannotMessageReason: sub.refusal, canStop: false, cannotStopReason: stop, actionsSource: "derived" }
    if (sub.ended === "cancelled" && sub.endedBy === "client") {
      return { canMessage: false, cannotMessageReason: REASON.claudeClientStopped, canStop: false, cannotStopReason: stop, actionsSource: "derived" }
    }
    return { canMessage: true, canStop: false, cannotStopReason: stop, actionsSource: "derived" }
  }

  /** Close a run: who ended it follows Claude's own signals (our stop_task, its TaskStop call). */
  function close(sub: Subagent, phase: "completed" | "failed" | "cancelled"): void {
    sub.open = false
    sub.ended = phase
    sub.endedBy = phase !== "cancelled" ? "self" : sub.clientStop ? "client" : sub.parentStop ? "parent" : undefined
    sub.clientStop = false
    sub.parentStop = false
  }

  function reopenRun(sub: Subagent): void {
    sub.open = true
    sub.ended = undefined
    sub.endedBy = undefined
    sub.refusal = undefined
    sub.clientStop = false
    sub.parentStop = false
  }

  function subagentFor(parentToolUseId: string): { sub: Subagent; created: NormalizedBody[] } {
    const known = aliases.get(parentToolUseId)
    const existing = known ? subagents.get(known) : undefined
    if (existing) return { sub: existing, created: [] }
    // A resumed agent's frames still name its ORIGINAL spawn call, which this process may never
    // have seen (restart without a remembered spawn): it belongs to the one run waiting for it.
    const waiting = [...subagents.values()].filter(sub => sub.open && sub.awaitingSpawn)
    if (waiting.length === 1) {
      const sub = waiting[0]!
      sub.awaitingSpawn = false
      bounded(aliases, parentToolUseId, sub.id)
      return { sub, created: [] }
    }
    // A child frame arrived before task_started: the tool_use id stands in, and stays the id.
    const sub: Subagent = { id: parentToolUseId, toolUseId: parentToolUseId, open: true, tools: new Map(), blocks: new Map() }
    bounded(subagents, sub.id, sub)
    bounded(aliases, parentToolUseId, sub.id)
    return { sub, created: [subagentBody(sub, "started")] }
  }

  function blockIndex(blocks: Map<string, number>, messageId: string, contentLength: number, position: number, streamed?: number): number {
    if (contentLength > 1) return position
    if (streamed !== undefined) {
      blocks.set(messageId, Math.max(blocks.get(messageId) ?? 0, streamed + 1))
      return streamed
    }
    const next = blocks.get(messageId) ?? 0
    bounded(blocks, messageId, next + 1)
    return next
  }

  function extrasForTool(name: string, callId: string, input: Record<string, unknown> | undefined, result: unknown): NormalizedBody[] {
    const extra: NormalizedBody[] = []
    if (name === "Bash" || name === "BashOutput") {
      const delta = bashOutput(input, result)
      if (delta) extra.push({ kind: "command-output", callId, stream: "merged", delta })
    }
    if (name === "Write" || name === "Edit") {
      const diff = fileDiffFrom(input, result)
      if (diff) extra.push({ kind: "file-diff", callId, path: diff.path, diff: diff.diff, ...(diff.changeKind ? { changeKind: diff.changeKind } : {}) })
    }
    if (name === "TodoWrite") {
      const todos = Array.isArray(input?.todos) ? input.todos : []
      extra.push({
        kind: "plan",
        entries: todos.map(todo => {
          const row = rec(todo) ?? {}
          return { content: str(row.content) ?? "", status: planStatus(row.status) }
        }),
      })
    }
    // Task/Agent calls are described by system/task_* frames as `subagent` bodies.
    return extra
  }

  function mapAssistantContent(message: Record<string, unknown>, sub?: Subagent): NormalizedBody[] {
    const messageId = str(message.id) ?? "message"
    const content = Array.isArray(message.content) ? message.content : []
    const blocks = sub ? sub.blocks : mainBlocks
    const streamed = !sub && streamBlock && streamBlock.messageId === messageId ? streamBlock.index : undefined
    const ids = content.map((_block, position) => `${messageId}:${blockIndex(blocks, messageId, content.length, position, streamed)}`)
    const out: NormalizedBody[] = []
    if (!sub) {
      // The full assistant frame supersedes whatever the partial stream accumulated for the SAME
      // blocks: drop those before flushing, otherwise each block gets two finals. Only unrelated
      // open runs are flushed here.
      for (const own of ids) { assistant.delete(own); reasoning.delete(own) }
      out.push(...take("reasoning"), ...take("assistant"))
    }
    const toolMap = sub ? sub.tools : tools
    const subagentId = sub?.id
    content.forEach((block, position) => {
      const row = rec(block)
      if (!row) return
      const type = row.type
      const id = ids[position]!
      if (type === "text") {
        const text = typeof row.text === "string" ? row.text : ""
        out.push(attribute({ kind: "assistant-message", messageId: id, text }, subagentId))
        return
      }
      if (type === "thinking") {
        const text = typeof row.thinking === "string" ? row.thinking : typeof row.text === "string" ? row.text : ""
        out.push(attribute({ kind: "reasoning", reasoningId: id, redacted: !text, ...(text ? { text } : {}) }, subagentId))
        return
      }
      if (type === "tool_use") {
        const callId = str(row.id) ?? id
        const name = str(row.name) ?? "tool"
        const input = rec(row.input) ?? (row.input as Record<string, unknown> | undefined)
        bounded(toolMap, callId, { name, input })
        if (subagentId) bounded(childTools, callId, subagentId)
        if (!sub && name === "TaskStop") {
          // The parent model stopping its own subagent: that run ends `endedBy: "parent"`.
          const target = subagentByTask(str(input?.task_id) ?? str(input?.shell_id))
          if (target?.open) target.parentStop = true
        }
        out.push(attribute({ kind: "tool-call", callId, tool: name, phase: "started", input: row.input }, subagentId))
        for (const extra of extrasForTool(name, callId, input, undefined)) out.push(attribute(extra, subagentId))
      }
    })
    return out
  }

  function mapUserContent(message: Record<string, unknown>, sub?: Subagent, frame?: Record<string, unknown>): NormalizedBody[] {
    const content = Array.isArray(message.content) ? message.content : []
    const out: NormalizedBody[] = sub ? [] : [...take("reasoning"), ...take("assistant")]
    const toolMap = sub ? sub.tools : tools
    const subagentId = sub?.id
    for (const block of content) {
      const row = rec(block)
      if (!row || row.type !== "tool_result") continue
      const callId = str(row.tool_use_id) ?? "tool"
      const failed = row.is_error === true
      const prior = toolMap.get(callId)
      const name = str(row.name) ?? prior?.name ?? "tool"
      const input = rec(row.input) ?? prior?.input
      const output = outputText(row.content ?? row.output)
      out.push(attribute({ kind: "tool-call", callId, tool: name, phase: failed ? "failed" : "completed", output }, subagentId))
      for (const extra of extrasForTool(name, callId, input, row.content ?? row.output)) out.push(attribute(extra, subagentId))
      toolMap.delete(callId)
      if (!sub) out.push(...foregroundFallback(callId, name, failed, output))
      if (!sub && name === "SendMessage") out.push(...sendMessageOutcome(input, content.length === 1 ? frame?.tool_use_result : undefined, output, failed))
    }
    return out
  }

  /**
   * The parent's SendMessage result is Claude's own verdict on a relayed message:
   * `{success:true, message:"Message queued…"|"Resuming agent…"}` or `{success:false, message:
   * "Agent … was stopped by the user and was not resumed…"}`. A refusal turns Message off with
   * Claude's reason, so the UI stops offering what cannot work.
   */
  function sendMessageOutcome(input: Record<string, unknown> | undefined, structured: unknown, output: unknown, failed: boolean): NormalizedBody[] {
    const target = subagentByTask(str(input?.to) ?? str(input?.recipient))
    if (!target) return []
    let result = rec(structured)
    if (!result && typeof output === "string") {
      try { result = rec(JSON.parse(output)) } catch { /* plain text */ }
    }
    const success = result ? result.success !== false : !failed
    if (success) {
      target.refusal = undefined
      return [subagentBody(target, "progress", { delivery: { status: "delivered" } })]
    }
    const message = str(result?.message) ?? (typeof output === "string" ? output : "Claude refused the message")
    const userStopped = /stopped by the user/i.test(message)
    if (userStopped && !target.open) {
      target.endedBy = "client"
      target.ended ??= "cancelled"
    }
    target.refusal = userStopped ? REASON.claudeClientStopped : shortReason(message)
    return [subagentBody(target, "progress", { delivery: { status: "refused", reason: target.refusal } })]
  }

  /** A foreground Agent call's tool_result closes its subagent if task_notification never did. */
  function foregroundFallback(callId: string, name: string, failed: boolean, output: unknown): NormalizedBody[] {
    if (name !== "Agent" && name !== "Task") return []
    const id = aliases.get(callId)
    const sub = id ? subagents.get(id) : undefined
    if (!sub || !sub.open || sub.background || sub.toolUseId !== callId) return []
    close(sub, failed ? "failed" : "completed")
    const text = typeof output === "string" ? output : undefined
    return [subagentBody(sub, failed ? "failed" : "completed", text ? { result: text } : {})]
  }

  function mapStreamEvent(event: Record<string, unknown>): NormalizedBody[] {
    const type = event.type
    if (type === "message_start") {
      const message = rec(event.message)
      streamMessageId = str(message?.id) ?? "message"
      streamBlock = undefined
      return []
    }
    if (type === "content_block_start") {
      const index = typeof event.index === "number" ? event.index : 0
      streamBlock = { messageId: streamMessageId, index }
      return []
    }
    if (type !== "content_block_delta") return []
    const index = typeof event.index === "number" ? event.index : 0
    const delta = rec(event.delta) ?? {}
    const id = `${streamMessageId}:${index}`
    if (delta.type === "text_delta") {
      const text = typeof delta.text === "string" ? delta.text : ""
      assistant.set(id, (assistant.get(id) ?? "") + text)
      return [{ kind: "assistant-delta", messageId: id, text }]
    }
    if (delta.type === "thinking_delta") {
      const text = typeof delta.thinking === "string" ? delta.thinking : typeof delta.text === "string" ? delta.text : ""
      reasoning.set(id, (reasoning.get(id) ?? "") + text)
      return [{ kind: "reasoning-delta", reasoningId: id, text }]
    }
    return []
  }

  function taskStarted(frame: Record<string, unknown>): NormalizedBody[] {
    const taskId = str(frame.task_id)
    if (!taskId) return []
    const toolUseId = str(frame.tool_use_id)
    if (!isAgentTask(frame)) {
      // Background shell/workflow/monitor tasks stay `task` bodies. Foreground bash inside a
      // turn is already a tool call; only backgrounded work gets its own lifecycle.
      if (tasks.has(taskId)) return []
      const task: BackgroundTask = {
        taskId,
        kind: taskKindOf(str(frame.task_type)),
        done: false,
        ...(str(frame.description) ? { label: str(frame.description) } : {}),
        ...(toolUseId ? { parentCallId: toolUseId } : {}),
        ...(toolUseId && childTools.get(toolUseId) ? { subagentId: childTools.get(toolUseId) } : {}),
      }
      if (frame.is_backgrounded !== true && !listedTasks.has(taskId)) {
        bounded(foregroundTasks, taskId, task)
        return []
      }
      listedTasks.delete(taskId)
      bounded(tasks, taskId, task)
      return [taskBody(task, "started")]
    }
    const canonical = aliases.get(taskId) ?? (toolUseId ? aliases.get(toolUseId) : undefined)
    const existing = canonical ? subagents.get(canonical) : undefined
    const description = str(frame.description)
    const name = str(frame.subagent_type)
    const prompt = str(frame.prompt)
    const background = typeof frame.is_backgrounded === "boolean" ? frame.is_backgrounded : undefined
    if (existing) {
      bounded(aliases, taskId, existing.id)
      if (toolUseId) bounded(aliases, toolUseId, existing.id)
      if (existing.id !== taskId) existing.taskId = taskId
      if (description) existing.description = description
      if (name) existing.name = name
      if (background !== undefined) existing.background = background
      if (existing.open) {
        // First task_started for a provisional (tool_use id) subagent: enrich, it already started.
        if (prompt) existing.prompt = prompt
        return [subagentBody(existing, "progress", {
          ...(existing.name ? { name: existing.name } : {}),
          ...(existing.description ? { description: existing.description } : {}),
          ...(existing.prompt ? { prompt: existing.prompt } : {}),
          ...(existing.background !== undefined ? { background: existing.background } : {}),
        })]
      }
      // task_started for a finished task_id: SendMessage resumed it.
      reopenRun(existing)
      existing.pendingStatus = undefined
      existing.activity = undefined
      existing.prompt = prompt
      const resumeCall = toolUseId
      const body = subagentBody(existing, "resumed")
      if (resumeCall) (body as Extract<NormalizedBody, { kind: "subagent" }>).parentCallId = resumeCall
      if (!prompt) delete (body as { prompt?: string }).prompt
      return [body]
    }
    // Unknown task started by the parent's SendMessage: an agent from before a restart resuming.
    const viaSendMessage = toolUseId !== undefined && tools.get(toolUseId)?.name === "SendMessage"
    if (viaSendMessage) {
      const sub: Subagent = {
        id: taskId, taskId, open: true, tools: new Map(), blocks: new Map(), awaitingSpawn: true,
        ...(name ? { name } : {}),
        ...(description ? { description } : {}),
        ...(prompt ? { prompt } : {}),
        ...(background !== undefined ? { background } : {}),
      }
      bounded(subagents, sub.id, sub)
      bounded(aliases, taskId, sub.id)
      const body = subagentBody(sub, "resumed") as Extract<NormalizedBody, { kind: "subagent" }>
      body.parentCallId = toolUseId
      return [body]
    }
    const sub: Subagent = {
      id: taskId,
      taskId,
      open: true,
      tools: new Map(),
      blocks: new Map(),
      ...(toolUseId ? { toolUseId } : {}),
      ...(name ? { name } : {}),
      ...(description ? { description } : {}),
      ...(prompt ? { prompt } : {}),
      ...(background !== undefined ? { background } : {}),
    }
    bounded(subagents, sub.id, sub)
    bounded(aliases, taskId, sub.id)
    if (toolUseId) bounded(aliases, toolUseId, sub.id)
    return [subagentBody(sub, "started")]
  }

  function taskBody(task: BackgroundTask, phase: Extract<NormalizedBody, { kind: "task" }>["phase"]): NormalizedBody {
    return {
      kind: "task",
      taskId: task.taskId,
      taskKind: task.kind,
      phase,
      ...(task.label ? { label: task.label } : {}),
      ...(task.parentCallId ? { parentCallId: task.parentCallId } : {}),
      ...(task.subagentId ? { subagentId: task.subagentId } : {}),
    }
  }

  function subagentByTask(taskId: string | undefined): Subagent | undefined {
    if (!taskId) return
    const id = aliases.get(taskId)
    return id ? subagents.get(id) : undefined
  }

  function taskProgress(frame: Record<string, unknown>): NormalizedBody[] {
    const sub = subagentByTask(str(frame.task_id))
    if (!sub || !sub.open) return []
    const activity = str(frame.description)
    const stats = statsOf(frame.usage)
    const changed = (activity !== undefined && activity !== sub.activity)
      || (stats !== undefined && JSON.stringify(stats) !== JSON.stringify(sub.stats))
    if (!changed) return []
    if (activity !== undefined) sub.activity = activity
    if (stats) sub.stats = stats
    return [subagentBody(sub, "progress", {
      ...(sub.activity ? { activity: sub.activity } : {}),
      ...(sub.stats ? { stats: sub.stats } : {}),
    })]
  }

  function taskUpdated(frame: Record<string, unknown>): NormalizedBody[] {
    const taskId = str(frame.task_id)
    const patch = rec(frame.patch) ?? {}
    const sub = subagentByTask(taskId)
    if (sub) {
      const out: NormalizedBody[] = []
      if (patch.is_backgrounded === true && sub.background !== true && sub.open) {
        sub.background = true
        out.push(subagentBody(sub, "progress", { background: true }))
      }
      const status = str(patch.status)
      if (sub.open && terminalOf(status)) sub.pendingStatus = status
      return out
    }
    return []
  }

  function taskNotification(frame: Record<string, unknown>): NormalizedBody[] {
    const taskId = str(frame.task_id)
    const status = str(frame.status)
    const summary = str(frame.summary)
    const sub = subagentByTask(taskId)
    if (sub) {
      if (!sub.open) return []
      const phase = terminalOf(status) ?? terminalOf(sub.pendingStatus) ?? "completed"
      close(sub, phase)
      sub.pendingStatus = undefined
      const stats = statsOf(frame.usage)
      if (stats) sub.stats = stats
      return [subagentBody(sub, phase, {
        ...(summary && phase === "completed" ? { result: summary } : summary && phase === "failed" ? { result: summary } : {}),
        ...(stats ? { stats } : {}),
      })]
    }
    if (taskId) foregroundTasks.delete(taskId)
    const task = taskId ? tasks.get(taskId) : undefined
    if (!task || task.done) return []
    task.done = true
    const terminal = terminalOf(status) ?? "completed"
    return [taskBody(task, terminal === "cancelled" ? "interrupted" : terminal)]
  }

  function backgroundTasksChanged(frame: Record<string, unknown>): NormalizedBody[] {
    const list = Array.isArray(frame.tasks) ? frame.tasks : []
    const out: NormalizedBody[] = []
    for (const entry of list) {
      const row = rec(entry)
      const taskId = str(row?.task_id)
      if (!row || !taskId) continue
      if (str(row.task_type) === "local_agent") {
        const sub = subagentByTask(taskId)
        if (sub && sub.open && sub.background !== true) {
          sub.background = true
          out.push(subagentBody(sub, "progress", { background: true }))
        }
        continue
      }
      if (tasks.has(taskId)) continue
      const foreground = foregroundTasks.get(taskId)
      if (foreground) {
        // A foreground task that got backgrounded: it becomes a background task now.
        foregroundTasks.delete(taskId)
        bounded(tasks, taskId, foreground)
        out.push(taskBody(foreground, "started"))
        continue
      }
      // Usually listed just before its own task_started (which carries the tool_use id).
      if (listedTasks.size >= MAX_TRACKED) listedTasks.clear()
      listedTasks.add(taskId)
    }
    return out
  }

  function mapFrame(frame: Record<string, unknown>): NormalizedBody[] {
    const type = frame.type
    if (frame.method === SUBAGENT_STATE_METHOD) {
      const sub = subagentByTask(str(rec(frame.params)?.subagentId))
      if (!sub || sub.emitted === actionsKey(actionsOf(sub))) return []
      return [subagentBody(sub, "progress")]
    }
    const parent = str(frame.parent_tool_use_id)
    if (parent && (type === "assistant" || type === "user" || type === "stream_event")) {
      // Subagent frames: never touch main-thread message state or flush the parent's text.
      if (type === "stream_event") return []
      const message = rec(frame.message)
      if (!message) return []
      const { sub, created } = subagentFor(parent)
      return [...created, ...(type === "assistant" ? mapAssistantContent(message, sub) : mapUserContent(message, sub))]
    }
    if (type === "system") {
      const subtype = str(frame.subtype)
      if (subtype === "init") {
        return [{
          kind: "session-info",
          ...(typeof frame.cwd === "string" ? { cwd: frame.cwd } : {}),
          ...(typeof frame.model === "string" ? { model: frame.model } : {}),
        }]
      }
      if (subtype && (subtype.startsWith("hook_") || subtype === "hook")) return []
      if (subtype === "status") {
        if (frame.status === "compacting") {
          compaction = { id: str(frame.uuid) ?? "compact" }
          return [{ kind: "compaction", compactionId: compaction.id, status: "in_progress" }]
        }
        const result = str(frame.compact_result)
        if (result && result !== "success" && compaction) {
          const id = compaction.id
          compaction = undefined
          return [{ kind: "compaction", compactionId: id, status: "failed", error: str(frame.compact_error) ?? "Compaction failed" }]
        }
        return []
      }
      if (subtype === "compact_boundary") {
        const meta = rec(frame.compact_metadata)
        const trigger = meta?.trigger === "manual" || meta?.trigger === "auto" ? meta.trigger : undefined
        const before = num(meta?.pre_tokens), after = num(meta?.post_tokens)
        compaction = { id: compaction?.id ?? str(frame.uuid) ?? "compact", ...(trigger ? { trigger } : {}), ...(before != null ? { before } : {}), ...(after != null ? { after } : {}), bounded: true }
        if (after != null) context.used = after
        return contextUpdate()
      }
      if (subtype === "commands_changed") {
        const commands = claudeCommands(frame.commands)
        return commands ? [{ kind: "commands-update", commands }] : []
      }
      if (subtype === "thinking_tokens" || subtype === "thinking") {
        const text = typeof frame.text === "string" ? frame.text : typeof frame.thinking === "string" ? frame.thinking : ""
        return [{ kind: "reasoning", reasoningId: str(frame.uuid) ?? "thinking", redacted: !text, ...(text ? { text } : {}) }]
      }
      if (subtype === "task_started") return taskStarted(frame)
      if (subtype === "task_progress") return taskProgress(frame)
      if (subtype === "task_updated") return taskUpdated(frame)
      if (subtype === "task_notification") return taskNotification(frame)
      if (subtype === "background_tasks_changed") return backgroundTasksChanged(frame)
      return []
    }
    if (type === "thinking" || type === "thinking_tokens") {
      const text = typeof frame.text === "string" ? frame.text : typeof frame.thinking === "string" ? frame.thinking : ""
      return [{ kind: "reasoning", reasoningId: str(frame.uuid) ?? "thinking", redacted: !text, ...(text ? { text } : {}) }]
    }
    if (type === "command_lifecycle") return []
    if (type === "stream_event") {
      const event = rec(frame.event)
      if (!event) return []
      return mapStreamEvent(event)
    }
    if (type === "assistant") {
      const message = rec(frame.message)
      if (!message) return []
      if (frame.is_api_error_message === true) {
        const bodies = mapAssistantContent(message)
        apiError = { code: str(frame.error), bodies: [...(apiError?.bodies ?? []), ...bodies.filter(b => b.kind === "assistant-message")] }
        return bodies.filter(b => b.kind !== "assistant-message")
      }
      const used = requestSize(message)
      if (used != null) {
        context.used = used
        if (typeof message.model === "string") context.model = message.model
      }
      return [...mapAssistantContent(message), ...contextUpdate(), ...(message.model === "<synthetic>" ? [] : cacheTtlUpdate(message))]
    }
    if (type === "user") {
      const message = rec(frame.message)
      if (!message) return []
      if (compaction?.bounded && frame.isSynthetic === true && typeof message.content === "string" && message.content.startsWith(COMPACT_SUMMARY)) {
        const at = message.content.indexOf("Summary:")
        return compactionDone((at >= 0 ? message.content.slice(at) : message.content).trim())
      }
      return mapUserContent(message, undefined, frame)
    }
    if (type === "rate_limit_event") {
      return [{ kind: "usage", rateLimits: frame.rate_limit_info ?? frame }]
    }
    if (type === "result") {
      const usage = rec(frame.usage)
      const tokens = usage
        ? {
            input: num(usage.input_tokens) ?? 0,
            output: num(usage.output_tokens) ?? 0,
            total: (num(usage.input_tokens) ?? 0) + (num(usage.output_tokens) ?? 0)
              + (num(usage.cache_creation_input_tokens) ?? 0) + (num(usage.cache_read_input_tokens) ?? 0),
          }
        : undefined
      const cost = typeof frame.total_cost_usd === "number"
        ? { amount: frame.total_cost_usd, currency: "USD" }
        : undefined
      const window = contextWindow(rec(frame.modelUsage), context.model)
      if (window != null) context.size = window
      const ctx = context.used != null && context.size != null ? { used: context.used, size: context.size } : undefined
      if (ctx) context.reported = ctx.used
      const out: NormalizedBody[] = [...take("reasoning"), ...take("assistant"), ...compactionDone(), {
        kind: "usage",
        ...(tokens ? { tokens } : {}),
        ...(cost ? { cost } : {}),
        ...(ctx ? { context: ctx } : {}),
      }]
      // An interrupted turn (Claude's abort signal fired) ends as error_during_execution with only Claude's own
      // "[ede_diagnostic] ..." line: no failure. The driver settles the turn as cancelled.
      const aborted = frame.terminal_reason === "aborted_streaming" || frame.terminal_reason === "aborted_tools"
      const failed = frame.is_error === true && !aborted
      const held = apiError
      apiError = undefined
      if (held && !failed) out.splice(out.length - 1, 0, ...held.bodies)
      if (failed) {
        const message = Array.isArray(frame.errors) ? frame.errors.find(x => typeof x === "string") as string | undefined : undefined
        // 401/403 from the API (e.g. `oauth_not_allowed_for_organization` after a cancelled
        // subscription): the account itself is refused, which Core's account switch acts on.
        const refused = frame.api_error_status === 401 || frame.api_error_status === 403
        out.push({
          kind: "error",
          message: message ?? (typeof frame.result === "string" ? frame.result : "Claude turn failed"),
          ...(refused ? { errorType: ACCOUNT_UNAVAILABLE_ERROR } : held?.code === "authentication_failed" ? { errorType: NOT_SIGNED_IN_ERROR } : {}),
        })
      }
      return out
    }
    if (type === "control_request") {
      // can_use_tool is answered via context.requestPermission; Session emits the event.
      return []
    }
    if (type === "control_response") {
      // The driver forwards the replies that list commands (initialize, reload_plugins). The initialize reply also
      // lists the account's models (#129), read with Claude's own login.
      const reply = rec(rec(frame.response)?.response)
      const commands = claudeCommands(reply?.commands)
      const models = claudeModels(reply?.models)
      return [
        ...(commands ? [{ kind: "commands-update" as const, commands }] : []),
        // #201: the list is the one this Claude Code version knows, so it carries the version.
        ...(models ? [{ kind: "models-update" as const, models, ...(str(reply?.claude_code_version) ? { version: str(reply?.claude_code_version)! } : {}) }] : []),
      ]
    }
    return []
  }

  const normalize = ((update: AgentUpdate): NormalizedBody[] => {
    if (update.protocol !== "native") return []
    const frame = rec(update.value)
    if (!frame) return []
    return mapFrame(frame)
  }) as ClaudeNormalizer

  normalize.flush = () => {
    const out = [...take("reasoning"), ...take("assistant"), ...(apiError?.bodies ?? [])]
    apiError = undefined
    return out
  }
  normalize.subagentForTool = (toolUseId: string) => childTools.get(toolUseId)
  normalize.subagent = (id: string) => {
    const canonical = aliases.get(id)
    const sub = canonical ? subagents.get(canonical) : undefined
    return sub ? { id: sub.id, taskId: sub.taskId ?? sub.id, open: sub.open } : undefined
  }
  normalize.markClientStop = (id: string) => { const sub = subagentByTask(id); if (sub?.open) sub.clientStop = true }
  normalize.clearClientStop = (id: string) => { const sub = subagentByTask(id); if (sub) sub.clientStop = false }
  normalize.restore = (snapshots, { stillRunning }) => {
    const out: SubagentSnapshot[] = []
    for (const snap of snapshots) {
      if (!snap?.subagentId || subagents.has(snap.subagentId)) continue
      const running = snap.status === "running" && stillRunning
      const ended = snap.status === "running" ? "cancelled" : snap.status
      const sub: Subagent = {
        id: snap.subagentId,
        taskId: snap.nativeId ?? snap.subagentId,
        open: running,
        tools: new Map(),
        blocks: new Map(),
        ...(snap.spawnCallId ? { toolUseId: snap.spawnCallId } : {}),
        ...(snap.name ? { name: snap.name } : {}),
        ...(snap.description ? { description: snap.description } : {}),
        ...(snap.background !== undefined ? { background: snap.background } : {}),
        ...(running ? {} : { ended, ...(snap.endedBy ? { endedBy: snap.endedBy } : {}) }),
        // A refusal Claude gave before the restart still stands (it persists natively too).
        ...(!running && snap.canMessage === false && snap.cannotMessageReason && snap.endedBy !== "client" ? { refusal: snap.cannotMessageReason } : {}),
      }
      bounded(subagents, sub.id, sub)
      for (const alias of [snap.subagentId, snap.nativeId, snap.spawnCallId, snap.parentCallId]) if (alias) bounded(aliases, alias, sub.id)
      const actions = actionsOf(sub)
      sub.emitted = actionsKey(actions)
      const { cannotMessageReason: _m, cannotStopReason: _s, ...base } = snap
      out.push({
        ...base,
        status: running ? "running" : ended,
        ...(sub.endedBy ? { endedBy: sub.endedBy } : {}),
        canMessage: actions.canMessage,
        canStop: actions.canStop,
        actionsSource: actions.actionsSource,
        ...(!actions.canMessage && actions.cannotMessageReason ? { cannotMessageReason: actions.cannotMessageReason } : {}),
        ...(!actions.canStop && actions.cannotStopReason ? { cannotStopReason: actions.cannotStopReason } : {}),
      })
    }
    return out
  }
  return normalize
}

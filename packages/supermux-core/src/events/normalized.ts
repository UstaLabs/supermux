export type NativeProtocol =
  | "codex-app-server"
  | "claude-stream-json"
  | "antigravity-stream-json"
  | "acp"
  | "core"

export type EventOrigin = "live" | "replay"

export type ToolCallPhase = "started" | "updated" | "completed" | "failed"
export type ToolCategory =
  | "read"
  | "edit"
  | "delete"
  | "move"
  | "search"
  | "execute"
  | "fetch"
  | "mcp"
  | "web-search"
  | "think"
  | "other"

export type TurnCompleteReason = "ok" | "interrupt" | "error" | "stall"

export type PlanEntryStatus = "pending" | "in_progress" | "completed"
export type PlanEntryPriority = "high" | "medium" | "low"

/** One command an agent says it accepts as `/name`. The optional fields are the agent's own, passed through. */
/** One model an agent offers, as its own picker lists it (an ACP `model` select option). */
export type AgentModelEntry = {
  /** The wire value the agent takes back (`session/set_config_option`), e.g. `gpt-5.6-sol[context=272k,…]`. */
  value: string
  /** The agent's own name for it, e.g. `gpt-5.6-sol`, `Auto`. */
  name: string
  /** What the agent says the model is for (Claude's initialize reply). */
  description?: string
  /** The model an alias stands for now, e.g. `opus` → `claude-opus-5-5` (Claude). */
  resolved?: string
  /** The reasoning-effort levels the model takes, as the agent names them (Claude). */
  efforts?: string[]
  /** Fast mode is offered on this model (set only when true; Claude). */
  fast?: true
}

export type AgentCommandEntry = {
  name: string
  description?: string
  /** Claude `argumentHint`; ACP `input.hint`. */
  argumentHint?: string
  /** Claude: other names the command answers to ("review" for "code-review"). */
  aliases?: string[]
  /** Claude: a built-in command rather than a skill, plugin or custom command. */
  builtin?: boolean
  /** ACP `_meta` as sent (Grok: `scope` and the SKILL.md `path`). */
  _meta?: Record<string, unknown>
}

export type TaskKind = "shell" | "agent" | "workflow" | "monitor" | "subagent" | "collab"
export type TaskPhase = "started" | "interacted" | "interrupted" | "completed" | "failed" | "wake"

export type CompactionStatus = "in_progress" | "completed" | "failed" | "cancelled"

/**
 * Subagent lifecycle. Exactly one `started` per subagent, `progress` whenever activity or stats
 * change, exactly one terminal phase (`completed` | `failed` | `cancelled`) per run. A subagent
 * that is resumed after a terminal phase (Claude SendMessage, a direct Codex/ACP turn, a Cursor
 * Task resume) emits `resumed` with the same subagentId and later a fresh terminal phase.
 */
export type SubagentPhase = "started" | "progress" | "completed" | "failed" | "cancelled" | "resumed"

/**
 * How a client reaches a subagent. `direct`: the library can address the child itself
 * (Codex child thread, Grok/OpenCode child session). `relay`: only through the parent model
 * (Claude SendMessage, Cursor Task resume). `none`: not addressable.
 */
export type SubagentMessaging = "direct" | "relay" | "none"

/** Who ended a subagent run: it finished on its own, its parent model closed/killed it, or the client stopped it. */
export type SubagentEndedBy = "self" | "parent" | "client"

/**
 * Where a subagent's `canMessage` / `canStop` come from. `native`: the agent itself reports the
 * capability (Codex thread/read `canAcceptDirectInput` + active turn). `derived`: computed from
 * that agent's own lifecycle signals by the agent's own rules (Claude stop_task vs TaskStop,
 * Grok subagent_finished, …). Never a generic state machine.
 */
export type SubagentActionsSource = "native" | "derived"

/** The outcome of a relayed message (the parent model's SendMessage / Task resume tool result). */
export type SubagentDelivery = { status: "delivered" | "refused"; reason?: string }

export type SubagentStats = { toolCalls?: number; tokens?: number; durationMs?: number; turns?: number }

export type NativeRef = {
  protocol: NativeProtocol
  method?: string
  payload: unknown
}

export type EventEnvelope = {
  sessionId: string
  agent: string
  seq: number
  ts: string
  turnId?: string
  replay: boolean
  origin: EventOrigin
  native: NativeRef
}

export type NormalizedBodyBase =
  | { kind: "turn-start" }
  | { kind: "turn-complete"; reason: TurnCompleteReason }
  | { kind: "assistant-delta"; messageId: string; text: string }
  | { kind: "assistant-message"; messageId: string; text: string }
  | { kind: "reasoning-delta"; reasoningId: string; text: string }
  | { kind: "reasoning"; reasoningId: string; text?: string; redacted: boolean; summary?: string[] }
  | {
      kind: "tool-call"
      callId: string
      tool: string
      title?: string
      phase: ToolCallPhase
      category?: ToolCategory
      locations?: { path: string }[]
      input?: unknown
      output?: unknown
      exitCode?: number
      /** Agent-provided "why" label (Bash description, Grok rawInput.description, …). */
      description?: string
    }
  | { kind: "command-output"; callId: string; stream: "stdout" | "stderr" | "merged"; delta: string }
  | { kind: "file-diff"; callId?: string; path: string; diff: string; changeKind?: string }
  | { kind: "web-search"; callId: string; phase: "started" | "completed" | "failed"; query?: string; results?: unknown }
  | {
      kind: "mcp-tool"
      callId: string
      server: string
      tool: string
      phase: "started" | "progress" | "completed" | "failed"
      arguments?: unknown
      result?: unknown
    }
  | {
      kind: "plan"
      entries: { content: string; status: PlanEntryStatus; priority?: PlanEntryPriority }[]
      explanation?: string
    }
  | {
      kind: "task"
      taskId: string
      taskKind: TaskKind
      phase: TaskPhase
      label?: string
      parentCallId?: string
    }
  | {
      kind: "user-question"
      requestId: string
      blocking: boolean
      questions: {
        id: string
        prompt: string
        header?: string
        multiSelect: boolean
        allowFreeText: boolean
        options: { id: string; label: string; description?: string }[]
      }[]
    }
  | {
      kind: "permission-request"
      requestId: string
      toolCall: {
        callId: string
        tool: string
        title: string
        input?: unknown
        category?: ToolCategory
      }
      options: {
        id: string
        kind: "allow_once" | "allow_always" | "reject_once" | "reject_always"
        label: string
      }[]
      detail?: { command?: string; cwd?: string; blockedPath?: string; reason?: string }
    }
  | {
      kind: "request-resolved"
      requestId: string
      outcome: "answered" | "expired" | "cancelled"
      /**
       * What the user actually chose. Present only for `outcome: "answered"` — an expired or
       * cancelled request was never answered, so there is nothing truthful to put here.
       * Question answers are the OPTION LABELS (or the free text), the same values handed to
       * the agent; a permission answer keeps the option id, which only the request's own
       * option list can turn into a label. Shaped like `RequestAnswer` in ../types.ts, spelled
       * out here so the event vocabulary does not depend on the API surface.
       */
      answer?:
        | { optionId: string; message?: string }
        | { answers: Record<string, string | string[]> }
        | { decline: true }
    }
  | { kind: "commands-update"; commands: AgentCommandEntry[] }
  /** The models the agent offers, from a session start (ACP `configOptions`); sent again only when the list changes. */
  /** [version]: the agent CLI's own version where it reports one (Claude's `claude_code_version`, #201). */
  | { kind: "models-update"; models: AgentModelEntry[]; version?: string }
  | { kind: "mode-update"; modeId?: string; model?: string }
  | { kind: "permissions-update"; spec: import("../types.js").PermissionsSpec; applied: "now" | "next-turn" }
  | {
      kind: "permission-auto"
      toolCall: { callId: string; tool: string; title: string; input?: unknown; category?: ToolCategory }
      optionId: string
    }
  | { kind: "session-info"; title?: string | null; cwd?: string; model?: string }
  | {
      kind: "usage"
      context?: { used: number; size: number }
      /** #146: how long the agent's prompt cache lives, as its latest request's cache writes said (Claude: 1h or 5m). */
      cacheTtl?: "1h" | "5m"
      tokens?: { input: number; output: number; total: number }
      cost?: { amount: number; currency: string }
      rateLimits?: unknown
    }
  | {
      kind: "compaction"; compactionId: string; status: CompactionStatus; summary?: string; error?: string
      /** #144: who started it (the user's Compact, or the agent on its own), and the context before → after, when known. */
      trigger?: "manual" | "auto"; before?: number; after?: number
    }
  /** The agent started a new, empty conversation in place of the old one (Claude /clear); the session runs on in it. */
  | { kind: "conversation-reset"; agentSessionId: string; previousAgentSessionId: string; trigger?: string }
  /**
   * `code` names a warning a host can act on: `opencode_free_limit` = OpenCode's free models hit today's limit and
   * OpenCode waits until `resetsAt` (ISO) before it retries.
   */
  | { kind: "warning"; message: string; source?: string; code?: string; resetsAt?: string }
  | { kind: "error"; message: string; errorType?: string; recoverable?: boolean }
  | {
      kind: "subagent"
      subagentId: string
      phase: SubagentPhase
      /** Parent tool call that spawned (or resumed) it. */
      parentCallId?: string
      /** subagent_type / nickname / agentPath / Cursor name. */
      name?: string
      /** Short human label ("Inspect work dir"). */
      description?: string
      /** The task given to it, when the CLI exposes it. */
      prompt?: string
      background?: boolean
      /** Live one-liner: "Reading sub/secret.txt", "Running ls -la". */
      activity?: string
      stats?: SubagentStats
      /** Final answer/summary (terminal phases). */
      result?: string
      model?: string
      messaging?: SubagentMessaging
      /** Child thread/session id when it differs from subagentId. */
      nativeId?: string
      /** Terminal phases: who ended this run. */
      endedBy?: SubagentEndedBy
      /**
       * What a client can do right now. Every `subagent` body a driver emits carries the current
       * values; a `progress` body is emitted whenever they change without a lifecycle change.
       */
      canMessage?: boolean
      canStop?: boolean
      actionsSource?: SubagentActionsSource
      /** Short, user-facing: why Message is not offered ("Stopped by you — Claude can't resume it"). */
      cannotMessageReason?: string
      /** Short, user-facing: why Stop is not offered ("Cursor can't stop subagents"). */
      cannotStopReason?: string
      /** Set on the body that reports a relayed message's outcome (Claude SendMessage tool result). */
      delivery?: SubagentDelivery
    }

/**
 * Every body may carry `subagentId`: set on bodies produced BY a subagent (its tool calls,
 * command output, assistant/reasoning text, requests). Main-thread bodies leave it unset.
 * Distributes over the union so every member gets the optional field.
 */
type WithSubagent<T> = T extends unknown ? T & { subagentId?: string } : never
export type NormalizedBody = WithSubagent<NormalizedBodyBase>

export type NormalizedEvent = EventEnvelope & { event: NormalizedBody }

export type CoreNormalizedEvent = {
  type: "session.event"
  sessionId: string
  event: EventEnvelope & NormalizedBody
}

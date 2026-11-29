import type { AgentKind } from "../agents/types"
import { AgentKind as Agent } from "../../shared/agents"
import type { ModelInfo } from "./discovery"

export type ReasoningLevelInfo = {
  id: string
  description?: string
}

/** Claude `--effort` values, low → high. */
export const CLAUDE_EFFORT_ORDER = ["low", "medium", "high", "xhigh", "max"] as const

const CLAUDE_DESCRIPTIONS: Record<string, string> = {
  low: "Fast responses with lighter reasoning",
  medium: "Balanced speed and depth",
  high: "Greater reasoning depth",
  xhigh: "Extra high reasoning depth",
  max: "Maximum reasoning depth",
}

const GENERIC_ORDER = ["minimal", "low", "medium", "high", "xhigh", "max", "extra_high"]

function known(level: string): boolean {
  return (CLAUDE_EFFORT_ORDER as readonly string[]).includes(level) || GENERIC_ORDER.includes(level)
}

function rank(level: string): number {
  const claudeIdx = CLAUDE_EFFORT_ORDER.indexOf(level as typeof CLAUDE_EFFORT_ORDER[number])
  if (claudeIdx >= 0) return claudeIdx
  const genericIdx = GENERIC_ORDER.indexOf(level)
  if (genericIdx >= 0) return 100 + genericIdx
  return 50
}

/**
 * #161: [level] fitted to what is on offer: itself when offered, else the highest offered level that is not above
 * it, else the lowest offered (also for a level we can't rank). Never climbs above what was asked, so an unsupported pick can't become max.
 */
export function fitReasoningLevel(levels: ReasoningLevelInfo[], level: string): string | undefined {
  if (levels.length === 0) return undefined
  if (levels.some((l) => l.id === level)) return level
  const sorted = [...levels].sort((a, b) => rank(a.id) - rank(b.id))
  if (!known(level)) return sorted[0]!.id // a level we can't place: the lightest, never the heaviest
  const want = rank(level)
  const below = sorted.filter((l) => rank(l.id) <= want)
  return (below.length > 0 ? below[below.length - 1]! : sorted[0]!).id
}

export function claudeReasoningLevels(): ReasoningLevelInfo[] {
  return CLAUDE_EFFORT_ORDER.map((id) => ({ id, description: CLAUDE_DESCRIPTIONS[id] }))
}

export function codexReasoningLevelsForModel(models: ModelInfo[], modelId?: string): ReasoningLevelInfo[] {
  if (!modelId) return []
  const m = models.find((x) => x.id === modelId)
  return m?.reasoningLevels ?? []
}

export function supportedReasoningLevels(
  agent: AgentKind,
  models: ModelInfo[],
  modelId?: string,
): ReasoningLevelInfo[] {
  if (agent === Agent.Cursor || agent === Agent.OpenCode || agent === Agent.Antigravity) return [] // antigravity: effort is part of the model id
  if (agent === Agent.Claude) return claudeReasoningLevels()
  return codexReasoningLevelsForModel(models, modelId)
}

export function effectiveReasoningLevel(
  agent: AgentKind,
  models: ModelInfo[],
  modelId: string | undefined,
  stored: string | undefined,
): string | undefined {
  // #161: nothing stored = no --effort at all (the agent's own default, e.g. Claude's effortLevel setting). Never the
  // highest level: that launched every unset Claude session at max (2.24x the usage in the A/B).
  if (!stored) return undefined
  return fitReasoningLevel(supportedReasoningLevels(agent, models, modelId), stored)
}

export function clampReasoningLevel(
  agent: AgentKind,
  models: ModelInfo[],
  modelId: string | undefined,
  level: string | undefined,
): string | undefined {
  if (!level) return undefined
  return fitReasoningLevel(supportedReasoningLevels(agent, models, modelId), level)
}

export function shouldShowReasoningControl(
  agent: AgentKind,
  models: ModelInfo[],
  modelId?: string,
): boolean {
  return supportedReasoningLevels(agent, models, modelId).length > 1
}

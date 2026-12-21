// Model lists an agent itself reported at a session start (#102: Cursor's ACP options), kept across broker restarts
// in one JSON file per agent. Model discovery prefers them to a CLI listing.
import { existsSync, mkdirSync, readFileSync, renameSync, writeFileSync } from "fs"
import { join } from "path"
import type { AgentKind } from "../agents/types"
import { AgentKind as Agent } from "../../shared/agents"
import { cursorModelsFromAcp, type ModelInfo } from "./discovery"
import { claudeModelsFromAgent } from "./claude-models"
import type { AgentModelEntry } from "../../../packages/supermux-core/src/events/normalized.js"

export class LearnedModels {
  private readonly cache = new Map<AgentKind, ModelInfo[] | undefined>()
  /** When each agent's list was last learned or confirmed (ms), for a freshness check. */
  private readonly at = new Map<AgentKind, number>()
  /** The agent CLI version each list came from, where known (#201). */
  private readonly versions = new Map<AgentKind, string>()

  constructor(private readonly dir: string) {}

  private file(agent: AgentKind): string {
    return join(this.dir, `${agent}.json`)
  }

  /** The list last learned for [agent]; undefined before its first start reported one. */
  get(agent: AgentKind): ModelInfo[] | undefined {
    if (this.cache.has(agent)) return this.cache.get(agent)
    let models: ModelInfo[] | undefined
    try {
      if (existsSync(this.file(agent))) {
        const parsed = JSON.parse(readFileSync(this.file(agent), "utf8")) as { models?: unknown; learnedAt?: unknown; version?: unknown }
        if (Array.isArray(parsed.models) && parsed.models.length) models = parsed.models as ModelInfo[]
        const when = typeof parsed.learnedAt === "string" ? Date.parse(parsed.learnedAt) : NaN
        if (models && Number.isFinite(when) && !this.at.has(agent)) this.at.set(agent, when)
        if (models && typeof parsed.version === "string" && parsed.version && !this.versions.has(agent)) this.versions.set(agent, parsed.version)
      }
    } catch { /* unreadable: learned again at the next start */ }
    this.cache.set(agent, models)
    return models
  }

  /** When [agent]'s list was last learned or confirmed (ms); undefined before the first. */
  learnedAt(agent: AgentKind): number | undefined {
    this.get(agent)
    return this.at.get(agent)
  }

  /** The agent CLI version [agent]'s list came from; undefined when unknown (an older record, or Cursor). */
  versionOf(agent: AgentKind): string | undefined {
    this.get(agent)
    return this.versions.get(agent)
  }

  /**
   * Keeps [models] as [agent]'s list, learned or confirmed at [now]. Returns true when it changed; an empty list is
   * never kept.
   *
   * #201: a list is the one its CLI version knows (Claude Code's models ship with the CLI), so a [version]ed list is
   * never confirmed nor replaced by an older CLI's (a session still running last week's binary), nor by one that
   * names no version. [authoritative] (the installed CLI asked directly) replaces it whatever the versions say, so a
   * downgrade is followed too.
   */
  learn(agent: AgentKind, models: ModelInfo[], now: number = Date.now(), opts?: { version?: string; authoritative?: boolean }): boolean {
    if (!models.length) return false
    const version = opts?.version || undefined
    const held = this.versionOf(agent)
    if (held && !opts?.authoritative && (!version || compareCliVersions(version, held) < 0)) return false
    this.at.set(agent, now)
    const sameModels = JSON.stringify(this.get(agent)) === JSON.stringify(models)
    const keptVersion = version ?? held
    if (sameModels && keptVersion === held) return false
    mkdirSync(this.dir, { recursive: true })
    const file = this.file(agent)
    writeFileSync(`${file}.tmp`, JSON.stringify({ models, learnedAt: new Date(now).toISOString(), ...(keptVersion ? { version: keptVersion } : {}) }, null, 2) + "\n")
    renameSync(`${file}.tmp`, file)
    this.cache.set(agent, models)
    if (keptVersion) this.versions.set(agent, keptVersion)
    else this.versions.delete(agent)
    return !sameModels
  }
}

/**
 * Makes the models a session's agent reports its catalog: Cursor's ACP options (#102), Claude's initialize reply
 * (#129). The list its adapter already holds (a session opens, and reports, before the resume arms wire the adapter's
 * events) and every later models-update. [onLearned] gets each list that changed what was learned.
 */
export function followAdapterModels(o: {
  agent: AgentKind | undefined
  adapter: { offeredModels?: AgentModelEntry[]; offeredModelsVersion?: string; on(event: "models-update", listener: () => void): unknown }
  learned: LearnedModels
  onLearned: (agent: AgentKind, models: ModelInfo[]) => void
}): void {
  const agent = o.agent
  if (agent !== Agent.Cursor && agent !== Agent.Claude) return
  const learn = () => {
    const entries = o.adapter.offeredModels
    if (!entries?.length) return
    const models = agent === Agent.Claude ? claudeModelsFromAgent(entries) : cursorModelsFromAcp(entries)
    if (o.learned.learn(agent, models, Date.now(), { version: o.adapter.offeredModelsVersion })) o.onLearned(agent, models)
  }
  o.adapter.on("models-update", learn)
  learn()
}

/**
 * Orders two CLI versions (`2.1.354`, `2.1.354 (Claude Code)`) by their numeric parts; < 0 when [a] is older. Text
 * after the numbers is ignored.
 */
export function compareCliVersions(a: string, b: string): number {
  const parts = (v: string) => (v.match(/\d+(?:\.\d+)*/)?.[0] ?? "").split(".").filter(Boolean).map(Number)
  const x = parts(a)
  const y = parts(b)
  for (let i = 0; i < Math.max(x.length, y.length); i++) {
    const d = (x[i] ?? 0) - (y[i] ?? 0)
    if (d !== 0) return d
  }
  return 0
}

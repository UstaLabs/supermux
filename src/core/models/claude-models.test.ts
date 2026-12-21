// #129: Claude's model list comes from Claude Code itself: the `models` its initialize reply lists, read with its own
// login (on a Mac, its own Keychain item), so the broker needs no credential and can never raise a prompt.
import { afterEach, expect, test } from "bun:test"
import { mkdtempSync, readFileSync, rmSync } from "fs"
import { tmpdir } from "os"
import { join } from "path"
import { EventEmitter } from "events"
import { claudeModelsFromAgent, discoverClaude, discoverClaudeModelsViaCli, gatewayDiscoveryGraceMs, CLAUDE_INIT_ARGS, type ClaudeControlProcess } from "./claude-models"
import { followAdapterModels, LearnedModels } from "./learned"
import { AgentKind } from "../../shared/agents"
import type { AgentModelEntry } from "../../../packages/supermux-core/src/events/normalized.js"

const dirs: string[] = []
afterEach(() => { for (const d of dirs.splice(0)) rmSync(d, { recursive: true, force: true }) })
const learnedDir = () => { const d = mkdtempSync(join(tmpdir(), "claude-models-")); dirs.push(d); return join(d, "learned") }

const ENTRIES = [
  { value: "default", name: "Default (recommended)", resolved: "claude-opus-5-5", efforts: ["low", "max"], fast: true as const },
  { value: "opus", name: "Opus 5.5", description: "For complex work", resolved: "claude-opus-5-5", efforts: ["low", "medium", "high", "max"], fast: true as const },
  { value: "claude-haiku-4-5-20251001", name: "Haiku 4.5" },
]
const MODELS = claudeModelsFromAgent(ENTRIES)

test("Claude's own entries become the picker's models: its Default is the picker's own, efforts and fast mode kept", () => {
  expect(MODELS).toEqual([
    { id: "opus", displayName: "Opus 5.5", agent: AgentKind.Claude, reasoningLevels: [{ id: "low" }, { id: "medium" }, { id: "high" }, { id: "max" }], supportsFast: true },
    { id: "claude-haiku-4-5-20251001", displayName: "Haiku 4.5", agent: AgentKind.Claude },
  ])
})

// As T3 Code does: an alias and a pinned ID that are the same model are listed once ([1m] suffixes aside), and effort
// levels count only on a model that takes an effort.
test("the same model reported twice is listed once, by value or resolved model; efforts only where effort is supported", () => {
  const models = claudeModelsFromAgent([
    { value: "fable", name: "Fable 5.1", resolved: "claude-fable-5-1", efforts: ["low"] },
    { value: "claude-fable-5-1", name: "Fable 5.1 (pinned)", resolved: "claude-fable-5-1" },
    { value: "sonnet[1m]", name: "Sonnet 1M", resolved: "claude-sonnet-5-5[1m]" },
    { value: "claude-sonnet-5-5", name: "Sonnet 5.5", resolved: "claude-sonnet-5-5" },
    { value: "claude-haiku-4-5-20251001", name: "Haiku 4.5", efforts: [] },
  ])
  expect(models.map((m) => m.id)).toEqual(["fable", "sonnet[1m]", "claude-haiku-4-5-20251001"])
  expect(models[2]!.reasoningLevels).toBeUndefined()
})

test("a live Claude session's initialize models are learned for Claude", () => {
  const learned = new LearnedModels(learnedDir())
  const adapter = Object.assign(new EventEmitter(), { offeredModels: undefined as typeof ENTRIES | undefined })
  const seen: unknown[] = []
  followAdapterModels({ agent: AgentKind.Claude, adapter, learned, onLearned: (agent, models) => seen.push([agent, models]) })
  adapter.offeredModels = ENTRIES
  adapter.emit("models-update")
  expect(learned.get(AgentKind.Claude)).toEqual(MODELS)
  expect(seen).toEqual([[AgentKind.Claude, MODELS]])
})

/** A fake `claude` that answers the one initialize request with [models] (or never, or exits). */
function fakeClaude(answer: "models" | "silent" | "exit", models: unknown[] = []) {
  const calls = { args: [] as string[], env: {} as Record<string, string | undefined>, written: [] as string[], killed: 0 }
  const spawn = (args: string[], env: Record<string, string | undefined>): ClaudeControlProcess => {
    calls.args = args
    calls.env = env
    let onLine: (line: string) => void = () => {}
    let onExit: () => void = () => {}
    return {
      write(line) {
        calls.written.push(line)
        const req = JSON.parse(line)
        // As Claude Code answers: the account rides along with the models (#129: it must never be kept).
        if (answer === "models") queueMicrotask(() => onLine(JSON.stringify({ type: "control_response", response: { subtype: "success", request_id: req.request_id, response: { models, account: ACCOUNT } } })))
        if (answer === "exit") queueMicrotask(() => onExit())
      },
      onLine(fn) { onLine = fn },
      onExit(fn) { onExit = fn },
      kill() { calls.killed++ },
    }
  }
  return { spawn, calls }
}

const ACCOUNT = { email: "someone@example.com", organization: "Example Org", subscriptionType: "Claude Team", apiProvider: "firstParty" }

const RAW = [
  { value: "opus", displayName: "Opus 5.5", resolvedModel: "claude-opus-5-5", supportsEffort: true, supportedEffortLevels: ["low", "high"], supportsFastMode: true },
  { value: "sonnet", displayName: "Sonnet 5.5", resolvedModel: "claude-sonnet-5-5" },
]

test("a control-only claude: hooks off, one initialize and nothing else (no turn), its models, then it is stopped", async () => {
  const fake = fakeClaude("models", RAW)
  const models = await discoverClaudeModelsViaCli({ spawn: fake.spawn, timeoutMs: 1000 })
  expect(models.map((m) => [m.id, m.displayName])).toEqual([["opus", "Opus 5.5"], ["sonnet", "Sonnet 5.5"]])
  expect(models[0]!.reasoningLevels).toEqual([{ id: "low" }, { id: "high" }])
  expect(models[0]!.supportsFast).toBe(true)
  expect(fake.calls.args).toEqual(CLAUDE_INIT_ARGS)
  expect(CLAUDE_INIT_ARGS.join(" ")).toContain(`--settings {"disableAllHooks":true}`)
  expect(fake.calls.written.map((l) => JSON.parse(l).request.subtype)).toEqual(["initialize"])
  expect(fake.calls.killed).toBe(1)
})

test("the probe starts no MCP server, no claude.ai connector and no IDE link (only the models are wanted)", async () => {
  const fake = fakeClaude("models", RAW)
  await discoverClaudeModelsViaCli({ spawn: fake.spawn, timeoutMs: 1000 })
  expect(CLAUDE_INIT_ARGS).toContain("--strict-mcp-config")
  expect(fake.calls.env.ENABLE_CLAUDEAI_MCP_SERVERS).toBe("false")
  expect(fake.calls.env.CLAUDE_CODE_AUTO_CONNECT_IDE).toBe("0")
  expect(fake.calls.env.CLAUDE_CODE_IDE_SKIP_AUTO_INSTALL).toBe("1")
})

// With gateway model discovery on, Claude Code refreshes its model cache after initialize: the probe lives that long.
test("with gateway model discovery on, the probe is stopped only after the gateway's discovery time", async () => {
  const fake = fakeClaude("models", RAW)
  const launch = { env: { CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY: "1", ANTHROPIC_BASE_URL: "https://gw.example", CLAUDE_CODE_GATEWAY_MODEL_DISCOVERY_TIMEOUT_MS: "80" } }
  await discoverClaudeModelsViaCli({ spawn: fake.spawn, timeoutMs: 1000, launch })
  expect(fake.calls.killed).toBe(0)
  await new Promise((r) => setTimeout(r, 150))
  expect(fake.calls.killed).toBe(1)
  expect(gatewayDiscoveryGraceMs({ CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY: "1" })).toBe(0)
  expect(gatewayDiscoveryGraceMs({ CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY: "true", ANTHROPIC_BASE_URL: "https://gw" })).toBe(3000)
  expect(gatewayDiscoveryGraceMs({ CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY: "false", ANTHROPIC_BASE_URL: "https://gw" })).toBe(0)
})

test("an account's discovery runs claude with that account's env", async () => {
  const fake = fakeClaude("models", RAW)
  await discoverClaudeModelsViaCli({ spawn: fake.spawn, timeoutMs: 1000, launch: { env: { CLAUDE_CONFIG_DIR: "/acct" } } })
  expect(fake.calls.env.CLAUDE_CONFIG_DIR).toBe("/acct")
})

test("a claude that never answers, or exits, gives an empty list and is stopped", async () => {
  for (const answer of ["silent", "exit"] as const) {
    const fake = fakeClaude(answer)
    expect(await discoverClaudeModelsViaCli({ spawn: fake.spawn, timeoutMs: 50 })).toEqual([])
    expect(fake.calls.killed).toBe(1)
  }
})

// Muxie: the reply's account (e-mail, organization) is never kept, logged or shipped; only the models are.
test("only the models are kept: the reply's account never reaches the learned record", async () => {
  const dir = learnedDir()
  const learned = new LearnedModels(dir)
  const fake = fakeClaude("models", RAW)
  await discoverClaude({ learned, now: () => 0, cli: () => discoverClaudeModelsViaCli({ spawn: fake.spawn, timeoutMs: 1000 }), api: async () => [], accounts: async () => [] })
  const record = readFileSync(join(dir, "claude.json"), "utf8")
  for (const leak of [ACCOUNT.email, ACCOUNT.organization, "email", "organization", "subscriptionType"]) expect(record).not.toContain(leak)
  expect(JSON.parse(record).models.map((m: { id: string }) => m.id)).toEqual(["opus", "sonnet"])
})

test("discovery order: a fresh list from a live session; else the control-only claude (learned); else the API", async () => {
  const learned = new LearnedModels(learnedDir())
  const order: string[] = []
  let now = 1_000_000
  const deps = {
    learned,
    now: () => now,
    cli: async () => { order.push("cli"); return MODELS },
    api: async () => { order.push("api"); return [] },
    accounts: async () => [],
  }
  // No list yet: the control-only claude runs, and what it found is learned.
  expect(await discoverClaude(deps)).toEqual(MODELS)
  expect(order).toEqual(["cli"])
  expect(learned.get(AgentKind.Claude)).toEqual(MODELS)
  // Fresh: no process at all.
  now += 60_000
  expect(await discoverClaude(deps)).toEqual(MODELS)
  expect(order).toEqual(["cli"])
  // Stale (over 6 hours): asked again.
  now += 7 * 3_600_000
  await discoverClaude(deps)
  expect(order).toEqual(["cli", "cli"])
})

test("when claude lists nothing, the API is the fallback (a readable token), then the added accounts", async () => {
  const learned = new LearnedModels(learnedDir())
  const order: string[] = []
  const api = [{ id: "claude-opus-5-5", displayName: "Claude Opus 5.5", agent: AgentKind.Claude }]
  const models = await discoverClaude({
    learned, now: () => 0,
    cli: async (launch) => { order.push(`cli:${launch ? "acct" : "system"}`); return [] },
    api: async (launch) => { order.push(`api:${launch ? "acct" : "system"}`); return launch ? api : [] },
    accounts: async () => [async () => ({ env: { CLAUDE_CONFIG_DIR: "/acct" } })],
  })
  expect(order).toEqual(["cli:system", "api:system", "cli:acct", "api:acct"])
  expect(models).toEqual(api)
})

// #201: Opus 5.6 came with Claude Code 2.1.354, while 25 live sessions still ran 2.1.332 and kept "confirming" the old
// list, so its 6 h freshness never ran out and the installed claude was never asked.
const OLD = claudeModelsFromAgent([{ value: "opus", name: "Opus 5.5", resolved: "claude-opus-5-5" }])
const NEW = claudeModelsFromAgent([{ value: "opus", name: "Opus 5.6", resolved: "claude-opus-5-6" }, { value: "claude-opus-5-5", name: "Opus 5.5" }])

test("an older Claude Code's session can neither replace nor keep fresh a newer version's list", () => {
  const learned = new LearnedModels(learnedDir())
  const adapter = (offeredModels: AgentModelEntry[], offeredModelsVersion?: string) => Object.assign(new EventEmitter(), { offeredModels, offeredModelsVersion })
  const follow = (a: ReturnType<typeof adapter>) => followAdapterModels({ agent: AgentKind.Claude, adapter: a, learned, onLearned: () => {} })
  follow(adapter([{ value: "opus", name: "Opus 5.6", resolved: "claude-opus-5-6" }, { value: "claude-opus-5-5", name: "Opus 5.5" }], "2.1.354"))
  expect(learned.get(AgentKind.Claude)).toEqual(NEW)
  const at = learned.learnedAt(AgentKind.Claude)
  // An old session re-initializes (a broker restart re-attaches it): its list is ignored, and confirms nothing.
  follow(adapter([{ value: "opus", name: "Opus 5.5", resolved: "claude-opus-5-5" }], "2.1.332"))
  follow(adapter([{ value: "opus", name: "Opus 5.5", resolved: "claude-opus-5-5" }]))
  expect(learned.get(AgentKind.Claude)).toEqual(NEW)
  expect(learned.learnedAt(AgentKind.Claude)).toBe(at)
  expect(learned.versionOf(AgentKind.Claude)).toBe("2.1.354")
  // Kept across restarts with its version.
  const dir = (learned as unknown as { dir: string }).dir
  expect(new LearnedModels(dir).versionOf(AgentKind.Claude)).toBe("2.1.354")
  // A newer one replaces it.
  follow(adapter([{ value: "opus", name: "Opus 5.7", resolved: "claude-opus-5-7" }], "2.1.360"))
  expect(learned.get(AgentKind.Claude)?.[0]?.displayName).toBe("Opus 5.7")
})

test("a fresh list from an older Claude Code than the installed one is stale: the installed claude is asked", async () => {
  const learned = new LearnedModels(learnedDir())
  learned.learn(AgentKind.Claude, OLD, 1_000_000, { version: "2.1.332" })
  const order: string[] = []
  let installed = "2.1.332"
  const deps = {
    learned,
    now: () => 1_000_000 + 60_000,
    installedVersion: async () => installed,
    cli: async () => { order.push("cli"); return NEW },
    api: async () => [],
    accounts: async () => [],
  }
  // Same version, fresh: no process.
  expect(await discoverClaude(deps)).toEqual(OLD)
  expect(order).toEqual([])
  // claude updated: asked at once, though the list is minutes old; learned with the installed version.
  installed = "2.1.354"
  expect(await discoverClaude(deps)).toEqual(NEW)
  expect(order).toEqual(["cli"])
  expect(learned.versionOf(AgentKind.Claude)).toBe("2.1.354")
  expect(await discoverClaude(deps)).toEqual(NEW)
  expect(order).toEqual(["cli"])
})

test("a forced refresh asks the installed claude whatever is fresh, and what it says stands even over a newer record", async () => {
  const learned = new LearnedModels(learnedDir())
  learned.learn(AgentKind.Claude, NEW, 0, { version: "2.1.354" })
  const order: string[] = []
  const deps = { learned, now: () => 1, installedVersion: async () => "2.1.350", cli: async () => { order.push("cli"); return OLD }, api: async () => [], accounts: async () => [] }
  // A downgraded claude: the installed version differs, so it is asked, and its answer is authoritative.
  expect(await discoverClaude(deps)).toEqual(OLD)
  expect(learned.versionOf(AgentKind.Claude)).toBe("2.1.350")
  expect(await discoverClaude({ ...deps, force: true })).toEqual(OLD)
  expect(order).toEqual(["cli", "cli"])
})

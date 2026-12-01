import { test, expect } from "bun:test"
import {
  claudeReasoningLevels,
  effectiveReasoningLevel,
  fitReasoningLevel,
  shouldShowReasoningControl,
  clampReasoningLevel,
} from "../src/core/models/reasoning-levels"
import type { ModelInfo } from "../src/core/models/discovery"

test("fitReasoningLevel keeps an offered level, else steps DOWN to the nearest offered, never up to max", () => {
  expect(fitReasoningLevel(claudeReasoningLevels(), "medium")).toBe("medium")
  expect(fitReasoningLevel([{ id: "low" }, { id: "medium" }, { id: "xhigh" }], "high")).toBe("medium")
  expect(fitReasoningLevel([{ id: "high" }, { id: "xhigh" }], "low")).toBe("high")
  expect(fitReasoningLevel([], "low")).toBeUndefined()
  expect(fitReasoningLevel(claudeReasoningLevels(), "bogus")).toBe("low")
})

// #161: no effort chosen must mean no --effort (the agent's own default), never the highest level (Claude max = 2.24x usage).
test("effectiveReasoningLevel is undefined when unset, for every agent", () => {
  const models: ModelInfo[] = [{
    id: "gpt-5.5",
    displayName: "GPT-5.5",
    agent: "codex",
    reasoningLevels: [{ id: "low" }, { id: "medium" }, { id: "high" }, { id: "xhigh" }],
  }]
  expect(effectiveReasoningLevel("codex", models, "gpt-5.5", undefined)).toBeUndefined()
  expect(effectiveReasoningLevel("claude", [], undefined, undefined)).toBeUndefined()
  expect(effectiveReasoningLevel("grok", [{ id: "g", displayName: "G", agent: "grok", reasoningLevels: [{ id: "low" }, { id: "high" }] }], "g", undefined)).toBeUndefined()
})

test("effectiveReasoningLevel respects explicit stored level", () => {
  expect(effectiveReasoningLevel("claude", [], undefined, "medium")).toBe("medium")
})

test("clampReasoningLevel steps down to the nearest supported level", () => {
  const models: ModelInfo[] = [{
    id: "small",
    displayName: "Small",
    agent: "codex",
    reasoningLevels: [{ id: "low" }, { id: "medium" }],
  }]
  expect(clampReasoningLevel("codex", models, "small", "xhigh")).toBe("medium")
})

test("shouldShowReasoningControl hidden for cursor and single-level codex", () => {
  expect(shouldShowReasoningControl("cursor", [], "auto")).toBe(false)
  const models: ModelInfo[] = [{
    id: "only",
    displayName: "Only",
    agent: "codex",
    reasoningLevels: [{ id: "medium" }],
  }]
  expect(shouldShowReasoningControl("codex", models, "only")).toBe(false)
  expect(shouldShowReasoningControl("claude", [], undefined)).toBe(true)
})

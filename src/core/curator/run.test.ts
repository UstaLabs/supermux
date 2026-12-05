import { test, expect, beforeEach } from "bun:test"
import { mkdtempSync, writeFileSync, rmSync } from "fs"
import { tmpdir } from "os"
import { join } from "path"
import { runCurator, type CuratorDeps } from "./run"
import { Registry } from "../session-manager/registry"
import { SessionManager, type SessionManagerPorts } from "../session-manager/manager"
import type { CoreAdapter } from "../agents/core-bridge/core-adapter"
import type { CodexSpawnHandle } from "../agents/codex/spawn"

let promptPath: string
let root: string

beforeEach(() => {
  root = mkdtempSync(join(tmpdir(), "curator-"))
  promptPath = join(root, "prompt.md")
  writeFileSync(promptPath, "do the curation")
})

function makeDeps(over: Partial<CuratorDeps> = {}): { deps: CuratorDeps; calls: string[] } {
  const calls: string[] = []
  // Becomes active for a few polls once the prompt is delivered, then idle.
  let activePolls = 0
  const deps: CuratorDeps = {
    chatId: "web:test",
    repoPath: root,
    promptPath,
    spawn: async ({ name }) => {
      calls.push(`spawn:${name}`)
      return { name }
    },
    waitReady: async (name) => {
      calls.push(`ready:${name}`)
      return "sid-1"
    },
    sendInbound: async (sid, _content, chatId) => {
      calls.push(`inbound:${sid}:${chatId}`)
      activePolls = 4 // the agent picks up the task
      return true
    },
    isIdle: () => {
      if (activePolls > 0) {
        activePolls--
        return false
      }
      return true
    },
    getActive: () => "dockie",
    setActive: (chatId, name) => calls.push(`setActive:${chatId}:${name}`),
    unmerged: async (sid) => {
      calls.push(`unmerged:${sid}`)
      return undefined
    },
    cleanup: async (sid) => {
      calls.push(`cleanup:${sid}`)
    },
    postNotice: async (_chatId, text) => {
      calls.push(`notice:${text}`)
    },
    sleep: async () => {},
    ...over,
  }
  return { deps, calls }
}

test("happy path: spawn → route → deliver(once) → merged? → clean up by id → restore active", async () => {
  const { deps, calls } = makeDeps()
  await runCurator(deps)
  expect(calls).toEqual([
    "spawn:nightly-curator",
    "ready:nightly-curator",
    "setActive:web:test:nightly-curator", // route replies to the chat
    "inbound:sid-1:web:test",
    "unmerged:sid-1",
    "cleanup:sid-1", // #193: by session id, so a curator that renamed itself is still ended
    "setActive:web:test:dockie", // restore previous active session
  ])
})

test("delivery is retried until the agent goes active", async () => {
  let sends = 0
  let activePolls = 0
  const { deps, calls } = makeDeps({
    sendInbound: async () => {
      sends++
      if (sends < 3) return false // first two sends are refused; third lands
      activePolls = 4
      return true
    },
    isIdle: () => {
      if (activePolls > 0) {
        activePolls--
        return false
      }
      return true
    },
  })
  await runCurator(deps)
  expect(sends).toBe(3)
  expect(calls).toContain("cleanup:sid-1")
})

// #193 regression: a claude session's delivery resolves only when the turn it started has ENDED.
// The old code awaited it, then polled, saw an idle agent, resent the prompt four times and
// reported "did not start" on a run that had worked — every night since at least 2026-12-01.
test("a delivery that resolves only at the end of its turn: one send, success, cleaned up", async () => {
  let sends = 0
  let working = false
  let endTurn!: () => void
  const { deps, calls } = makeDeps({
    sendInbound: async () => {
      sends++
      working = true
      await new Promise<void>((r) => (endTurn = r)) // resolves when the turn ends
      return true
    },
    isIdle: () => {
      if (!working) return true
      if (sends > 0 && endTurn) {
        // the turn runs for one poll, then ends
        working = false
        endTurn()
      }
      return false
    },
  })
  await runCurator(deps)
  expect(sends).toBe(1)
  expect(calls.some((c) => c.startsWith("notice:"))).toBe(false)
  expect(calls).toContain("cleanup:sid-1")
})

test("never accepted → error notice, session and worktree KEPT, active restored", async () => {
  const { deps, calls } = makeDeps({
    isIdle: () => true, // never picks up
    sendInbound: async () => false,
  })
  await runCurator(deps)
  const notice = calls.find((c) => c.startsWith("notice:"))
  expect(notice).toContain("did not start")
  expect(notice).toContain("kept")
  expect(calls.some((c) => c.startsWith("cleanup:"))).toBe(false)
  expect(calls).toContain("setActive:web:test:dockie")
})

test("accepted but never seen working → times out, KEPT (never cleaned up mid-run)", async () => {
  const { deps, calls } = makeDeps({ isIdle: () => true, sendInbound: async () => true })
  await runCurator(deps)
  expect(calls.find((c) => c.startsWith("notice:"))).toContain("did not finish")
  expect(calls.some((c) => c.startsWith("cleanup:"))).toBe(false)
})

test("work not merged into main → notice names why, session and worktree KEPT", async () => {
  const { deps, calls } = makeDeps({ unmerged: async () => "2 commit(s) in /wt are not in main" })
  await runCurator(deps)
  const notice = calls.find((c) => c.startsWith("notice:"))
  expect(notice).toContain("2 commit(s) in /wt are not in main")
  expect(notice).toContain("kept")
  expect(calls.some((c) => c.startsWith("cleanup:"))).toBe(false)
  expect(calls).toContain("setActive:web:test:dockie")
})

test("a failing cleanup is reported, not thrown", async () => {
  const { deps, calls } = makeDeps({
    cleanup: async () => {
      throw new Error("worktree busy")
    },
  })
  await runCurator(deps)
  expect(calls.find((c) => c.startsWith("notice:"))).toContain("worktree busy")
  expect(calls).toContain("setActive:web:test:dockie")
})

test("spawn that never becomes ready → error notice + no inbound, no crash", async () => {
  const { deps, calls } = makeDeps({ waitReady: async () => undefined })
  await runCurator(deps)
  expect(calls.some((c) => c.startsWith("inbound:"))).toBe(false)
  expect(calls.some((c) => c.startsWith("notice:"))).toBe(true)
  expect(calls).toContain("setActive:web:test:dockie")
})

// Regression pin for the Aug-2026 nightly failure: the curator agent was
// switched to codex while main.ts still delivered over the claude shim socket
// (inbound_queued → inbound_undeliverable → curator_run_error) and waited on
// the claude `connected` flag. With the SessionManager funnel, a codex-kind
// curator must (a) become ready via ADAPTER PRESENCE — `connected` stays false
// here — and (b) receive the prompt through adapter.send, never the socket.
test("codex-kind curator: prompt lands via the adapter funnel, readiness is adapter presence", async () => {
  const registry = new Registry() // in-memory test db
  const socketSends: string[] = []
  // deliver()/isDeliverable() only touch registry, runtimes, and these two
  // ports — the rest of the bag is never crossed in this test.
  const manager = new SessionManager(registry, {
    socket: { sendInbound: async (id: string) => { socketSends.push(id) } },
    inbound: {},
  } as unknown as SessionManagerPorts)
  const row = registry.register({ name: "nightly-curator", workdir: root, pid: 0, agent: "codex", connected: false })
  const sent: Array<{ text: string; meta: any }> = []
  // The adapter registers a beat AFTER waitReady starts (codex app-server spin-up).
  setTimeout(() => {
    manager.registerRuntime(row.id, {
      kind: "codex",
      adapter: { send: async (text: string, meta: any) => { sent.push({ text, meta }) } } as unknown as CoreAdapter,
      handle: {} as CodexSpawnHandle,
    })
  }, 20)
  let activePolls = 0
  const deps: CuratorDeps = {
    chatId: "web:test",
    repoPath: root,
    promptPath,
    spawn: async ({ name }) => ({ name }),
    // Mirrors the main.ts wiring: kind-aware readiness through the SessionManager.
    waitReady: async (name) => {
      const s = registry.resolveName(name)
      if (!s) return undefined
      return (await manager.waitDeliverable(s.id, 2_000, 5)) ? s.id : undefined
    },
    sendInbound: async (sid, content, cid) => {
      const r = await manager.deliver(sid, content, { chat_id: cid })
      if (r.ok) activePolls = 4 // the agent picks up the task
      return r.ok
    },
    isIdle: () => {
      if (activePolls > 0) {
        activePolls--
        return false
      }
      return true
    },
    getActive: () => undefined,
    setActive: () => {},
    unmerged: async () => undefined,
    cleanup: async () => {},
    postNotice: async () => {},
    sleep: async () => {},
  }
  await runCurator(deps)
  expect(sent).toEqual([{ text: "do the curation", meta: { chat_id: "web:test" } }])
  expect(socketSends).toEqual([]) // the claude shim socket is never touched
})

test("re-entrancy: a second concurrent run is skipped", async () => {
  let release: () => void
  const gate = new Promise<void>((r) => (release = r))
  const { deps, calls } = makeDeps({
    spawn: async ({ name }) => {
      calls.push(`spawn:${name}`)
      await gate
      return { name }
    },
  })
  const first = runCurator(deps)
  const second = runCurator(deps) // should no-op while first holds the lock
  await second
  release!()
  await first
  expect(calls.filter((c) => c.startsWith("spawn:")).length).toBe(1)
})

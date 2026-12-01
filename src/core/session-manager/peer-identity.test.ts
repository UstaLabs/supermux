import { afterAll, expect, test } from "bun:test"
import { createServer, type Socket } from "node:net"
import { spawn } from "node:child_process"
import { mkdtempSync, rmSync } from "node:fs"
import { tmpdir } from "node:os"
import { join } from "node:path"
import { checkOperator, checkPeer, descendsFrom, operatorCheck, parentOf, peerOf } from "./peer-identity"

const posix = process.platform === "linux" || process.platform === "darwin"
const dir = mkdtempSync(join(tmpdir(), "sm-peer-"))
afterAll(() => rmSync(dir, { recursive: true, force: true }))

/** Accept one connection from a child `bun` process and hand the server-side socket to `fn`. */
async function withChildPeer<T>(fn: (s: Socket, childPid: number) => Promise<T>): Promise<T> {
  const path = join(dir, `${Math.random().toString(36).slice(2)}.sock`)
  let resolve!: (v: T) => void, reject!: (e: unknown) => void
  const done = new Promise<T>((a, b) => { resolve = a; reject = b })
  let child: ReturnType<typeof spawn>
  const srv = createServer((s) => { fn(s, child.pid!).then(resolve, reject).finally(() => { s.end(); srv.close() }) })
  await new Promise<void>((r) => srv.listen(path, () => r()))
  child = spawn(process.execPath, ["-e", `require("net").connect(${JSON.stringify(path)}).on("end",()=>process.exit(0))`], { stdio: "ignore" })
  return done
}

test.if(posix)("the kernel names the connecting process and its user", async () => {
  const r = await withChildPeer(async (s, childPid) => ({ peer: await peerOf(s), childPid }))
  expect(r.peer).toEqual({ pid: r.childPid, uid: process.getuid!() })
})

test.if(posix)("a child of the session's root passes; the same process under another root does not", async () => {
  const ok = await withChildPeer((s) => checkPeer(s, process.pid))
  expect(ok.ok).toBe(true)
  const other = spawn("sleep", ["5"], { stdio: "ignore" })
  try {
    const bad = await withChildPeer((s) => checkPeer(s, other.pid!, { rootSubreaper: true }))
    expect(bad.ok).toBe(false)
    expect(bad.why).toContain("is not part of this session")
  } finally { other.kill() }
})

test.if(posix)("another OS user is refused outright; an unknown root passes with a reason", async () => {
  const foreign = await withChildPeer((s) => checkPeer(s, process.pid, { uid: 12345 }))
  expect(foreign).toMatchObject({ ok: false })
  expect(foreign.why).toContain("another OS user")
  const unknown = await withChildPeer((s) => checkPeer(s, undefined))
  expect(unknown).toMatchObject({ ok: true, why: "session root unknown" })
})

test.if(posix)("parents: this process descends from its parent, not from an unrelated process", async () => {
  expect((await parentOf(process.pid))?.ppid).toBe(process.ppid)
  expect(await descendsFrom(process.pid, process.ppid)).toBe(true)
  const other = spawn("sleep", ["5"], { stdio: "ignore" })
  try { expect(await descendsFrom(process.pid, other.pid!)).toBe(false) } finally { other.kill() }
})

test("a peer the OS cannot name (a pre-#156 Windows named pipe; another host OS) passes, saying why", async () => {
  const fake = { _handle: { fd: 3 } } as unknown as Socket
  expect(await checkPeer(fake, 1, { platform: "win32" })).toEqual({ ok: true, peer: null, why: "peer unknown on win32" })
})

test.if(posix)("a keeper from before #156 (no subreaper flag): outside its tree is unverifiable, so allowed with the reason", async () => {
  const other = spawn("sleep", ["5"], { stdio: "ignore" })
  try {
    const old = await withChildPeer((s) => checkPeer(s, other.pid!))           // rootSubreaper undefined
    expect(old).toMatchObject({ ok: true })
    expect(old.why).toContain("unverifiable")
    const fresh = await withChildPeer((s) => checkPeer(s, other.pid!, { rootSubreaper: true }))
    expect(fresh.ok).toBe(false)
  } finally { other.kill() }
})

test.if(posix)("operator socket: a process outside every session acts as the owner; a session's process is refused, named", async () => {
  const outside = await withChildPeer((s) => checkOperator(s, () => undefined))
  expect(outside.ok).toBe(true)
  // this test process stands for a session's keeper: its child is inside "Trend Scout"
  const inside = await withChildPeer((s) => checkOperator(s, (pid) => (pid === process.pid ? "Trend Scout" : undefined)))
  expect(inside.ok).toBe(false)
  expect(inside.why).toContain('part of session "Trend Scout"')
  const foreign = await withChildPeer((s) => checkOperator(s, () => undefined, { uid: 12345 }))
  expect(foreign.ok).toBe(false)
})

/** A "keeper": a child `bun` that starts its own child, which connects to `path` at once. Returns the keeper. */
function startKeeperWhoseChildConnects(path: string) {
  const inner = `require("net").connect(${JSON.stringify(path)}).on("end",()=>process.exit(0))`
  return spawn(process.execPath, ["-e", `const c=require("child_process").spawn(process.execPath,["-e",${JSON.stringify(inner)}],{stdio:"ignore"});c.on("exit",()=>process.exit(0))`], { stdio: "ignore" })
}

test.if(posix)("operator socket: a process inside a keeper that JUST started is refused, even right after another check (#156, v0.18.5 gate race)", async () => {
  const roots = new Map<number, string>()                       // the live sessions' root pids, as the broker sees them now
  const check = operatorCheck(() => new Map(roots))
  // a check a moment earlier (a timer's `supermux session ls`), before the new keeper existed
  expect((await withChildPeer((s) => check(s))).ok).toBe(true)
  // a session starts: its keeper is registered, and a process inside it calls the operator socket immediately
  const path = join(dir, `${Math.random().toString(36).slice(2)}.sock`)
  let keeper!: ReturnType<typeof spawn>
  const verdict = new Promise<Awaited<ReturnType<typeof check>>>((resolve, reject) => {
    const srv = createServer((s) => { check(s).then(resolve, reject).finally(() => { s.end(); srv.close() }) })
    srv.listen(path, () => { keeper = startKeeperWhoseChildConnects(path); roots.set(keeper.pid!, "Fresh Session") })
  })
  try {
    const v = await verdict
    expect(v.ok).toBe(false)
    expect(v.why).toContain('part of session "Fresh Session"')
  } finally { keeper?.kill() }
})

test.if(posix)("operator socket: a session that ended no longer refuses a process that now has its pid's place (#156)", async () => {
  const roots = new Map<number, string>([[process.pid, "Gone Session"]])
  const check = operatorCheck(() => new Map(roots))
  expect((await withChildPeer((s) => check(s))).ok).toBe(false)   // inside it while it is live
  roots.clear()                                                    // the session ends (its root pid is no session's any more)
  expect((await withChildPeer((s) => check(s))).ok).toBe(true)
})

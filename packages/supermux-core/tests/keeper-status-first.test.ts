// supermux #156: the broker tells a session's processes by their keeper's pid, read from the keeper's status.json. The
// keeper writes that status BEFORE it starts its agent, so even the agent's very first child already descends from a
// keeper the broker can see (a status written only once the socket listened left a few milliseconds in which a process
// inside the session looked like nobody's, and could act as the machine's owner on the operator socket).
import { expect, setDefaultTimeout, test } from 'bun:test'
import { mkdtempSync, readFileSync, realpathSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { connectKeeper, keeperInfoOf } from '../src/keeper/index.js'
import { stopKeeper } from '../src/keeper/client.js'

setDefaultTimeout(60_000)

test.if(process.platform !== 'win32')("the agent's very first child already finds its keeper's pid in status.json", async () => {
  const dir = realpathSync(mkdtempSync(join(tmpdir(), 'keeper-status-first-')))
  const state = join(dir, 'state'), sessionId = 'first-child'
  const seen = join(dir, 'seen.json'), keeperPidFile = join(dir, 'keeper.pid')
  try {
    const conn = await connectKeeper({
      stateDirectory: state,
      sessionId,
      spec: {
        // The agent's first act starts a child (cat) that reads the status, then records who its own parent is.
        command: 'sh',
        args: ['-c', 'cat "$STATUS" > "$SEEN" 2>/dev/null; echo $PPID > "$KEEPER_PID"; exec sleep 30'],
        cwd: dir,
        env: { ...(process.env as Record<string, string>), STATUS: join(state, 'keepers', sessionId, 'status.json'), SEEN: seen, KEEPER_PID: keeperPidFile },
        frameShape: 'jsonrpc', captureStderr: false,
      },
      limits: { maxFrameBytes: 4096, shutdownTimeoutMs: 1_000, parkedDeadlineMs: 5_000, journalMaxBytes: 64_000, connectTimeoutMs: 30_000 },
      cursor: 0,
    })
    const deadline = Date.now() + 20_000
    while (Date.now() < deadline) { try { if (readFileSync(keeperPidFile, 'utf8').trim()) break } catch { /* not yet */ } await Bun.sleep(20) }
    const keeperPid = Number(readFileSync(keeperPidFile, 'utf8').trim())
    expect(keeperPid).toBeGreaterThan(1)
    const text = readFileSync(seen, 'utf8')
    expect(text).not.toBe('')                                        // there was a status before the agent ran
    expect(JSON.parse(text).keeperPid).toBe(keeperPid)              // and it named this keeper
    expect(keeperInfoOf(state, sessionId)?.pid).toBe(keeperPid)
    await conn.shutdown()
    await stopKeeper({ stateDirectory: state, sessionId, limits: { shutdownTimeoutMs: 1_000, connectTimeoutMs: 5_000 } })
  } finally { rmSync(dir, { recursive: true, force: true }) }
})

/**
 * Keeper process: unix-socket client + agent child + NDJSON journal.
 * The full journal is held in memory (`journal: JournalEntry[]`) up to
 * `journalMaxBytes` (default 64 MiB ⇒ ~64 MiB RAM per keeper). Replay
 * reads that in-memory array, not the file. Disk rewrites use hysteresis:
 * when bytes exceed the cap, one rewrite trims to 75% of the cap (parked
 * lines are never dropped).
 *
 * Its files are never reached through a symbolic link (see private-files.ts):
 * the journal is appended through one descriptor of a file it made new, every
 * other write replaces a file whole, and the directory is checked each time.
 */
import type { ChildProcess } from 'node:child_process'
import { chmodSync, closeSync, constants, existsSync, readdirSync, readFileSync, renameSync, unlinkSync } from 'node:fs'
import { createServer, type Server, type Socket } from 'node:net'
import { join } from 'node:path'
import { TextDecoder } from 'node:util'
import { assertNoLinksIn, assertRealDirectory, createPrivateFile, present, stagingPath, writeAll, writePrivateFile } from '../private-files.js'
import { KEEPER_ENV, requestId, responseId, type FrameShape, type JournalEntry, type KeeperLimits, type KeeperMessage, type KeeperStatus } from './protocol.js'
import { files, host, proc } from '@supermux/platform'
import { files as platformFiles } from "@supermux/platform"

const STATUS_COALESCE_MS = 250
/** How much of the agent's stderr the keeper keeps for its exit report (a crash usually says why there). */
const STDERR_TAIL_LINES = 20
const STDERR_TAIL_LINE_CHARS = 500

type Parked = { seq: number; line: string; id: string | number; timer: ReturnType<typeof setTimeout> }

function requiredEnv(name: string): string {
  const v = process.env[name]
  if (typeof v !== 'string' || v === '') throw new TypeError(`missing env ${name}`)
  return v
}

function parseJson<T>(name: string, raw: string): T {
  try { return JSON.parse(raw) as T } catch { throw new TypeError(`invalid JSON in ${name}`) }
}

function validateLimits(limits: KeeperLimits): KeeperLimits {
  for (const key of ['maxFrameBytes', 'shutdownTimeoutMs', 'parkedDeadlineMs', 'journalMaxBytes', 'connectTimeoutMs'] as const) {
    const v = limits[key]
    if (typeof v !== 'number' || !Number.isFinite(v) || v < 0 || !Number.isInteger(v)) throw new TypeError(`invalid limits.${key}`)
  }
  if (limits.maxFrameBytes < 1) throw new TypeError('invalid limits.maxFrameBytes')
  if (limits.journalMaxBytes < 1) throw new TypeError('invalid limits.journalMaxBytes')
  if (limits.connectTimeoutMs < 1) throw new TypeError('invalid limits.connectTimeoutMs')
  return limits
}

function encode(msg: KeeperMessage): string { return JSON.stringify(msg) + '\n' }

function parseLine(line: string): unknown {
  const message = JSON.parse(line)
  if (!message || typeof message !== 'object' || Array.isArray(message)) throw new Error('Invalid message')
  return message
}

function rpcIdKey(id: unknown): string { return JSON.stringify(id) }

function deadlineReply(shape: FrameShape, id: string | number): string {
  // Unreachable in practice: ndjson frames never classify as requests, so nothing parks.
  if (shape === 'ndjson') return ''
  if (shape === 'claude-control') {
    return JSON.stringify({ type: 'control_response', response: { request_id: id, subtype: 'error', error: 'no client attached within deadline' } })
  }
  return JSON.stringify({ id, error: { code: -32001, message: 'no client attached within deadline' } })
}

/** Whether [pid] is a live process: the platform's rule, where EPERM (someone else's live process) is alive. */
const alive = (pid: number): boolean => proc.isAlive(pid)

/** The slice of bun:ffi the subreaper uses (typed here: Node's types, which this package checks with, lack it). */
type BunFfi = {
  dlopen: (lib: string, symbols: Record<string, { args: unknown[]; returns: unknown }>) => {
    symbols: { prctl: (option: number, a2: number, a3: number, a4: number, a5: number) => number; waitpid: (pid: number, status: unknown, options: number) => number }
  }
  FFIType: Record<'i32' | 'u64' | 'ptr', unknown>
  ptr: (view: ArrayBufferView) => unknown
}

/**
 * prctl(PR_SET_CHILD_SUBREAPER, 1) on Linux, and the reaping that comes with it: orphans re-parented here must be
 * waited for when they exit, or they stay zombies for the keeper's whole life. Bun waits only for children it spawned
 * (the agent), so every minute the zombies among this process's OTHER children (read from /proc) are reaped one pid at
 * a time; the agent's own exit is never touched. Any failure is harmless: detached processes then lose their session.
 * Returns a function that reaps now and reports how many (tests); a no-op elsewhere.
 */
export async function becomeChildSubreaper(isAgent: (pid: number) => boolean, everyMs = 60_000): Promise<(() => number) & { active: boolean }> {
  const off = Object.assign(() => 0, { active: false })
  if (host.os() !== 'linux') return off
  try {
    // Through a variable: this package typechecks with Node's types only, which have no 'bun:ffi' (a Bun builtin).
    const ffiModule = 'bun:ffi'
    const { dlopen, FFIType, ptr } = (await import(ffiModule)) as BunFfi
    const libc = dlopen('libc.so.6', {
      prctl: { args: [FFIType.i32, FFIType.u64, FFIType.u64, FFIType.u64, FFIType.u64], returns: FFIType.i32 },
      waitpid: { args: [FFIType.i32, FFIType.ptr, FFIType.i32], returns: FFIType.i32 },
    })
    if (libc.symbols.prctl(36 /* PR_SET_CHILD_SUBREAPER */, 1, 0, 0, 0) !== 0) return off
    const status = new Int32Array(1)
    const reap = (): number => {
      let n = 0
      for (const entry of readdirSync('/proc')) {
        const pid = Number(entry)
        if (!Number.isInteger(pid) || pid <= 0 || isAgent(pid)) continue
        let stat: string
        try { stat = readFileSync(`/proc/${pid}/stat`, 'utf8') } catch { continue }
        const f = stat.slice(stat.lastIndexOf(')') + 2).split(' ')
        if (f[0] !== 'Z' || Number(f[1]) !== process.pid) continue
        if (libc.symbols.waitpid(pid, ptr(status), 1 /* WNOHANG */) === pid) n++
      }
      return n
    }
    setInterval(reap, everyMs).unref()
    return Object.assign(reap, { active: true })
  } catch { return off /* not under Bun, or no libc.so.6: carry on without */ }
}

async function main() {
  const sessionDir = requiredEnv(KEEPER_ENV.sessionDir)
  const command = requiredEnv(KEEPER_ENV.command)
  const args = parseJson<string[]>(KEEPER_ENV.args, requiredEnv(KEEPER_ENV.args))
  const cwd = requiredEnv(KEEPER_ENV.cwd)
  const agentEnv = parseJson<NodeJS.ProcessEnv>(KEEPER_ENV.agentEnv, requiredEnv(KEEPER_ENV.agentEnv))
  const token = requiredEnv(KEEPER_ENV.token)
  const limits = validateLimits(parseJson<KeeperLimits>(KEEPER_ENV.limits, requiredEnv(KEEPER_ENV.limits)))
  const frameShapeRaw = requiredEnv(KEEPER_ENV.frameShape)
  if (frameShapeRaw !== 'jsonrpc' && frameShapeRaw !== 'claude-control' && frameShapeRaw !== 'ndjson') throw new TypeError('invalid spec.frameShape')
  const frameShape: FrameShape = frameShapeRaw
  const captureStderrRaw = requiredEnv(KEEPER_ENV.captureStderr)
  if (captureStderrRaw !== 'true' && captureStderrRaw !== 'false') throw new TypeError('invalid spec.captureStderr')
  const captureStderr = captureStderrRaw === 'true'
  if (!Array.isArray(args) || args.some(a => typeof a !== 'string')) throw new TypeError('invalid args')

  // A process the agent detaches (setsid, nohup, &) is re-parented to this keeper instead of init, so it stays a
  // descendant: the broker tells a session's processes by their ancestry (supermux #156). Linux only; elsewhere a no-op.
  // (The agent is spawned below; until then no pid is the agent's.)
  let agentPidForReaper = 0
  const subreaper = (await becomeChildSubreaper((pid) => pid === agentPidForReaper)).active

  // The client made the directory and passes its real path: a directory of this user's, with no link to it or in it.
  const verify = () => assertRealDirectory(sessionDir)
  verify()
  platformFiles.makePrivate(sessionDir)
  assertNoLinksIn(sessionDir)

  // A short path elsewhere when this one would not fit sun_path (the client picks it: keeperSocketPath).
  const sockPath = process.env[KEEPER_ENV.socket] || join(sessionDir, 'keeper.sock')
  const journalPath = join(sessionDir, 'journal.ndjson')
  const statusPath = join(sessionDir, 'status.json')
  const tokenPath = join(sessionDir, 'token')
  const skipStatus = process.env.SUPERMUX_KEEPER_SKIP_STATUS === '1'

  /** Replaces a file whole; the directory is checked first and again right before the rename. */
  function writeSecure(path: string, body: string) {
    verify()
    writePrivateFile(path, body, verify)
  }

  writeSecure(tokenPath, token)

  let lastSeq = 0
  let firstSeq = 1
  let ackedSeq = 0
  let journalBytes = 0
  const journal: JournalEntry[] = []
  // A keeper starting means a NEW agent process (re-attach only ever joins a live keeper).
  // A journal left by a previous keeper of the same session belongs to a dead process and
  // must not be replayed into a fresh handshake; keep it aside for inspection, start at seq 1.
  if (present(journalPath)) {
    try { renameSync(journalPath, journalPath + '.prev') } catch { /* best effort */ }
  }
  // Appended to through this descriptor only: a link put at the path later is never followed.
  let journalFd = createPrivateFile(journalPath, constants.O_WRONLY | constants.O_APPEND)
  // The file journalFd writes to: the journal, or a rewrite's staging file whose rename onto it failed.
  let journalFile = journalPath

  const startedAt = Date.now()
  let meta: Record<string, unknown> = {}
  let agentExited: number | null | undefined
  let agentSignal: string | undefined
  const stderrTail: string[] = []
  let statusError: string | undefined
  /** The last problem the keeper went on through (a journal or status write that failed): kept in the status. */
  let warning: string | undefined
  let client: Socket | undefined
  let maxRequestId = 0
  const parked = new Map<string, Parked>()
  const inflight = new Map<string, { seq: number; line: string; id: string | number }>()
  const staleIds = new Set<string>()
  const currentAttacherRequestIds = new Set<string>()
  let shuttingDown = false
  let exitedKeeper = false
  // Whether a client has attached yet, and, while none has, the wait for it after the agent exited (see 'close').
  let attachedOnce = false
  let awaitingFirstClient: ReturnType<typeof setTimeout> | undefined
  let journalRewrites = 0
  let statusTimer: ReturnType<typeof setTimeout> | undefined
  let lastFlushedKeys = { agentPid: 0, agentExited: undefined as number | null | undefined, metaKey: '', error: undefined as string | undefined, warning: undefined as string | undefined, firstSeq: 1 }
  const decoder = new TextDecoder('utf-8', { fatal: true })
  let stdoutBuffer = Buffer.alloc(0)

  function parkedSeqs(): Set<number> {
    const s = new Set<number>()
    for (const p of parked.values()) s.add(p.seq)
    return s
  }

  function rewriteJournal() {
    const keep = parkedSeqs()
    const target = Math.floor(limits.journalMaxBytes * 0.75)
    let bytes = journal.reduce((n, e) => n + Buffer.byteLength(JSON.stringify(e) + '\n'), 0)
    while (bytes > target && journal.length) {
      const idx = journal.findIndex(e => e.seq <= ackedSeq && !keep.has(e.seq))
      if (idx < 0) break
      const [removed] = journal.splice(idx, 1)
      bytes -= Buffer.byteLength(JSON.stringify(removed) + '\n')
    }
    firstSeq = journal[0]?.seq ?? lastSeq + 1
    const body = journal.map(e => JSON.stringify(e) + '\n').join('')
    journalBytes = Buffer.byteLength(body)
    // A new file renamed onto the journal; appends then go to it.
    verify()
    const staging = stagingPath(journalPath)
    const fd = createPrivateFile(staging, constants.O_WRONLY | constants.O_APPEND)
    try {
      writeAll(fd, body)
      verify()
    } catch (error) {
      closeSync(fd)
      try { unlinkSync(staging) } catch { /* already gone */ }
      throw error
    }
    // Windows refuses to rename onto a file that is still open, this keeper's own descriptor included: close the old
    // journal first. Appends go to the new file from here on, under the journal's name, or under the staging name
    // while another process still holds the journal (the next rewrite tries the rename again).
    const previous = journalFile
    try { closeSync(journalFd) } catch { /* */ }
    journalFd = fd
    journalFile = staging
    journalRewrites += 1
    try {
      files.replaceSync(staging, journalPath)
      journalFile = journalPath
    } finally {
      if (previous !== journalPath && previous !== journalFile) { try { unlinkSync(previous) } catch { /* */ } }
    }
  }

  /** The journal file is for inspection (a replay reads the array): failing to write it costs the file, never the agent. */
  function appendJournal(entry: JournalEntry) {
    journal.push(entry)
    const line = JSON.stringify(entry) + '\n'
    journalBytes += Buffer.byteLength(line)
    try { writeAll(journalFd, line) } catch (error) { note('journal write', error) }
    // The array is trimmed before the rewrite touches a file, so it stays capped when those writes fail.
    if (journalBytes > limits.journalMaxBytes) {
      try { rewriteJournal() } catch (error) { note('journal rewrite', error) }
    } else firstSeq = journal[0]?.seq ?? lastSeq + 1
  }

  function note(what: string, error: unknown) {
    warning = `${what}: ${error instanceof Error ? error.message : String(error)}`
    writeStatus()
  }

  function flushStatus() {
    if (skipStatus) return
    if (statusTimer) { clearTimeout(statusTimer); statusTimer = undefined }
    const status: KeeperStatus & { journalRewrites: number } = {
      keeperPid: process.pid,
      agentPid: agentPidForReaper,
      subreaper,
      startedAt,
      lastSeq,
      firstSeq,
      ackedSeq,
      updatedAt: Date.now(),
      meta,
      socket: sockPath,
      journalRewrites,
    }
    if (agentExited !== undefined) {
      status.agentExited = agentExited
      if (agentSignal) status.agentSignal = agentSignal
      if (stderrTail.length) status.agentStderr = [...stderrTail]
    }
    if (statusError) status.error = statusError
    if (warning) status.warning = warning
    try { writeSecure(statusPath, JSON.stringify(status) + '\n') } catch (error) {
      // Windows refuses the rename while another process has status.json open: try again shortly.
      warning = `status write: ${error instanceof Error ? error.message : String(error)}`
      if (!statusTimer) statusTimer = setTimeout(() => flushStatus(), STATUS_COALESCE_MS)
      return
    }
    lastFlushedKeys = {
      agentPid: status.agentPid,
      agentExited,
      metaKey: JSON.stringify(meta),
      error: statusError,
      warning,
      firstSeq,
    }
  }

  function writeStatus(immediate = false) {
    const keysChanged =
      agentPidForReaper !== lastFlushedKeys.agentPid ||
      agentExited !== lastFlushedKeys.agentExited ||
      JSON.stringify(meta) !== lastFlushedKeys.metaKey ||
      statusError !== lastFlushedKeys.error ||
      warning !== lastFlushedKeys.warning ||
      firstSeq !== lastFlushedKeys.firstSeq
    if (immediate || keysChanged) {
      flushStatus()
      return
    }
    if (!statusTimer) statusTimer = setTimeout(() => flushStatus(), STATUS_COALESCE_MS)
  }

  function sendClient(sock: Socket | undefined, msg: KeeperMessage) {
    if (!sock || sock.destroyed) return
    try { sock.write(encode(msg)) } catch { /* closed */ }
  }

  // Through @supermux/platform's spawnCommand: never a shell, and on Windows an npm shim (codex.cmd) through cmd.exe with
  // every argument escaped, which node's spawn alone cannot start. Its defaults include windowsHide: the keeper has no
  // console, so a console agent (claude.exe) would otherwise get a visible one of its own.
  // supermux #156: the status (this keeper's pid) is on disk BEFORE the agent starts, so the broker already sees every
  // process the agent starts, its very first included, as this session's. Written once the socket listened, there were
  // a few milliseconds in which a process inside the session looked like nobody's (on the operator socket: the owner).
  // Atomic (a staging file renamed over the old one); agentPid is 0 until the agent runs, and the socket follows.
  flushStatus()
  const agent: ChildProcess = proc.spawnCommand(command, args, {
    cwd,
    env: agentEnv,
    stdio: ['pipe', 'pipe', 'pipe'],
  })
  agentPidForReaper = agent.pid ?? 0
  // The last stderr lines are always kept for the exit report. Some agents (OpenCode with --print-logs) also report
  // provider failures only on stderr: with captureStderr, every line is journaled and sent to the client too.
  let errBuffer = ''
  agent.stderr?.on('data', (chunk: Buffer) => {
    errBuffer += chunk.toString('utf8')
    let nl: number
    while ((nl = errBuffer.indexOf('\n')) >= 0) {
      const line = errBuffer.slice(0, nl).replace(/\r$/, ''); errBuffer = errBuffer.slice(nl + 1)
      if (!line.trim()) continue
      keepStderr(line)
      if (!captureStderr) continue
      if (Buffer.byteLength(line) > limits.maxFrameBytes) continue
      lastSeq += 1
      const seq = lastSeq
      appendJournal({ seq, dir: 'err', line })
      writeStatus()
      sendClient(client, { type: 'stderr', seq, line })
    }
    // A line still unterminated (a crash may end without a newline) stays bounded, and is kept at exit.
    if (errBuffer.length > STDERR_TAIL_LINE_CHARS * 4) errBuffer = errBuffer.slice(-STDERR_TAIL_LINE_CHARS)
  })
  agent.stderr?.on('end', () => { if (errBuffer.trim()) keepStderr(errBuffer.replace(/\r$/, '')); errBuffer = '' })

  function keepStderr(line: string) {
    stderrTail.push(line.length > STDERR_TAIL_LINE_CHARS ? line.slice(0, STDERR_TAIL_LINE_CHARS) + '…' : line)
    if (stderrTail.length > STDERR_TAIL_LINES) stderrTail.shift()
  }

  function exitMessage(): KeeperMessage {
    return { type: 'exit', code: agentExited ?? null, ...(agentSignal ? { signal: agentSignal } : {}), ...(stderrTail.length ? { stderr: [...stderrTail] } : {}) }
  }

  function fail(message: string) {
    statusError = message
    writeStatus(true)
    sendClient(client, { type: 'error', message })
    void shutdownAgent()
  }

  function onAgentChunk(chunk: Buffer) {
    if (shuttingDown) return
    let offset = 0
    while (offset < chunk.length) {
      const newline = chunk.indexOf(10, offset)
      const end = newline < 0 ? chunk.length : newline
      if (stdoutBuffer.length + end - offset > limits.maxFrameBytes) {
        fail('frame exceeds size limit')
        return
      }
      stdoutBuffer = Buffer.concat([stdoutBuffer, chunk.subarray(offset, end)])
      offset = end + 1
      if (newline < 0) break
      let line: string
      try {
        line = decoder.decode(stdoutBuffer).trim()
        stdoutBuffer = Buffer.alloc(0)
      } catch (e) {
        fail(e instanceof Error ? e.message : String(e))
        return
      }
      if (!line) continue
      lastSeq += 1
      const seq = lastSeq
      appendJournal({ seq, dir: 'out', line })
      writeStatus()
      const req = requestId(line, frameShape)
      const resp = responseId(line, frameShape)
      if (!client && req !== undefined) {
        const key = rpcIdKey(req)
        const timer = setTimeout(() => {
          parked.delete(key)
          staleIds.add(key)
          const reply = deadlineReply(frameShape, req)
          lastSeq += 1
          appendJournal({ seq: lastSeq, dir: 'in', line: reply })
          try { agent.stdin?.write(reply + '\n') } catch { /* gone */ }
          writeStatus()
        }, limits.parkedDeadlineMs)
        parked.set(key, { seq, line, id: req, timer })
        writeStatus()
        continue
      }
      const stale = Boolean(resp !== undefined && !currentAttacherRequestIds.has(rpcIdKey(resp)))
      sendClient(client, stale ? { type: 'frame', seq, line, stale: true } : { type: 'frame', seq, line })
      if (req !== undefined) inflight.set(rpcIdKey(req), { seq, line, id: req })
    }
  }

  // Anything else that escapes (a bug): say what it was, in the status and to the host, instead of vanishing silently.
  const guard = (error: unknown) => fail(`keeper error: ${error instanceof Error ? error.message : String(error)}`)
  process.on('uncaughtException', guard)
  process.on('unhandledRejection', guard)

  agent.stdout?.on('data', onAgentChunk)
  // A write to an agent that stopped reading fails later, as an 'error' on its stdin (EPIPE): one that exits before it
  // reads (Claude's "No conversation found") leaves a gap before 'close' says so. Unheard, that error was the keeper's
  // own crash ("keeper error: EPIPE", #166) and hid how the agent ended; 'close' reports that.
  agent.stdin?.on('error', () => { /* the agent is gone or done reading */ })
  agent.on('error', err => fail(err.message))
  agent.on('close', (code, signal) => {
    agentExited = code ?? (signal ? 1 : 0)
    agentSignal = signal ?? undefined
    writeStatus(true)
    if (client || attachedOnce || shuttingDown) {
      sendClient(client, exitMessage())
      finish()
      return
    }
    // No client has attached yet: the one that started this keeper is still on its way, and an agent that fails as it
    // starts (a refused login, an ineligible account) is gone within milliseconds. That client gets the agent's output
    // and exit when it attaches (attach); a keeper no client attaches to within connectTimeoutMs goes.
    awaitingFirstClient = setTimeout(finish, limits.connectTimeoutMs)
  })

  function finish() {
    if (exitedKeeper) return
    exitedKeeper = true
    clearTimeout(awaitingFirstClient)
    try { server.close() } catch { /* */ }
    try { unlinkSync(sockPath) } catch { /* */ }
    writeStatus(true)
    setTimeout(() => process.exit(0), 10)
  }

  async function shutdownAgent() {
    if (shuttingDown) return
    shuttingDown = true
    for (const p of parked.values()) clearTimeout(p.timer)
    parked.clear()
    if (!alive(agent.pid ?? 0)) { finish(); return }
    // A tree stop: on Windows a .cmd agent runs behind cmd.exe, and ending cmd.exe alone would leave the agent running.
    // Elsewhere SIGTERM, then SIGKILL after shutdownTimeoutMs, to the agent (its process group, when it leads one).
    // Never once the agent has exited: the SIGKILL can come after that (a program it started may hold its pipes open),
    // and its pid be another's.
    proc.stop(agent, { graceMs: limits.shutdownTimeoutMs })
  }

  function attach(sock: Socket, cursor: number) {
    if (client && client !== sock) {
      sendClient(client, { type: 'replaced' })
      try { client.end() } catch { /* */ }
    }
    client = sock
    attachedOnce = true
    currentAttacherRequestIds.clear()
    sendClient(sock, {
      type: 'welcome',
      lastSeq,
      firstSeq,
      ackedSeq,
      agentRunning: alive(agent.pid ?? 0) && agentExited === undefined,
      agentExited: agentExited ?? null,
      meta,
      maxRequestId,
    })
    const keep = parkedSeqs()
    // Replay only agent -> client frames. Client -> agent ('in') lines stay in the journal
    // for audit and maxRequestId; replaying them would make a re-attaching driver read its
    // own past requests as if the agent had sent them.
    for (const e of journal) {
      if (e.seq <= cursor) continue
      if (e.dir === 'in') continue
      if (e.dir === 'err') { sendClient(sock, { type: 'stderr', seq: e.seq, line: e.line }); continue }
      if (keep.has(e.seq)) continue
      const resp = responseId(e.line, frameShape)
      const stale = Boolean(resp !== undefined && !currentAttacherRequestIds.has(rpcIdKey(resp)))
      sendClient(sock, stale ? { type: 'frame', seq: e.seq, line: e.line, stale: true } : { type: 'frame', seq: e.seq, line: e.line })
      const req = requestId(e.line, frameShape)
      if (req !== undefined) inflight.set(rpcIdKey(req), { seq: e.seq, line: e.line, id: req })
    }
    for (const p of [...parked.values()].sort((a, b) => a.seq - b.seq)) {
      sendClient(sock, { type: 'parked', seq: p.seq, line: p.line })
    }
    if (agentExited !== undefined) {
      // The agent went before this first client came (see 'close'): after its output, its exit, as a client attached
      // all along would have had them; the keeper goes once they are written.
      sendClient(sock, exitMessage())
      sock.end(() => finish())
    }
  }

  function onClientLine(sock: Socket, raw: string) {
    let msg: any
    try { msg = parseLine(raw.trim()) } catch { sendClient(sock, { type: 'error', message: 'invalid json' }); sock.end(); return }
    if (sock !== client && msg.type !== 'hello') { sock.end(); return }
    if (msg.type === 'hello') {
      if (typeof msg.token !== 'string' || msg.token !== token) {
        sendClient(sock, { type: 'error', message: 'invalid token' })
        sock.end()
        return
      }
      if (msg.cursor === 'acked') {
        attach(sock, ackedSeq)
        return
      }
      if (typeof msg.cursor !== 'number' || !Number.isInteger(msg.cursor) || msg.cursor < 0) {
        sendClient(sock, { type: 'error', message: 'invalid cursor' })
        sock.end()
        return
      }
      attach(sock, msg.cursor)
      return
    }
    if (msg.type === 'ack') {
      if (typeof msg.seq !== 'number' || !Number.isInteger(msg.seq) || msg.seq < 0) {
        sendClient(sock, { type: 'error', message: 'invalid ack' })
        return
      }
      if (msg.seq > ackedSeq) ackedSeq = msg.seq
      writeStatus()
      return
    }
    if (msg.type === 'meta') {
      if (!msg.value || typeof msg.value !== 'object' || Array.isArray(msg.value)) {
        sendClient(sock, { type: 'error', message: 'invalid meta' })
        return
      }
      meta = { ...meta, ...msg.value }
      writeStatus(true)
      return
    }
    if (msg.type === 'shutdown') {
      void shutdownAgent()
      return
    }
    if (msg.type === 'signal') {
      if (msg.signal !== 'SIGINT') { sendClient(sock, { type: 'error', message: 'invalid signal' }); return }
      // To the recorded pid as the root of the agent's tree: on Windows an interrupt is TerminateProcess, and a .cmd
      // agent's pid is cmd.exe's, so ending it alone would leave the agent behind it running. Nothing once the agent
      // has exited: the keeper outlives it (up to its parked deadline), and the pid may be another process's by then.
      proc.killChildTree(agent, { signal: 'SIGINT' })
      return
    }
    if (msg.type === 'frame') {
      if (typeof msg.line !== 'string') { sendClient(sock, { type: 'error', message: 'invalid frame' }); return }
      // An agent that exited reads nothing: its stdin is closed, and writing there would only fail.
      if (agentExited !== undefined) return
      const line = msg.line.endsWith('\n') ? msg.line.slice(0, -1) : msg.line
      const bytes = Buffer.byteLength(line + '\n')
      if (bytes > limits.maxFrameBytes) {
        fail('outgoing frame exceeds size limit')
        return
      }
      const resp = responseId(line, frameShape)
      if (resp !== undefined) {
        const key = rpcIdKey(resp)
        const p = parked.get(key)
        inflight.delete(key)
        if (p) { clearTimeout(p.timer); parked.delete(key) }
        else if (staleIds.has(key)) {
          lastSeq += 1
          appendJournal({ seq: lastSeq, dir: 'in', line, stale: true })
          writeStatus()
          return
        }
      }
      const req = requestId(line, frameShape)
      if (req !== undefined) {
        currentAttacherRequestIds.add(rpcIdKey(req))
        if (frameShape === 'jsonrpc' && typeof req === 'number') maxRequestId = Math.max(maxRequestId, req)
      }
      lastSeq += 1
      appendJournal({ seq: lastSeq, dir: 'in', line })
      writeStatus()
      try { agent.stdin?.write(line + '\n') } catch (e) { fail(e instanceof Error ? e.message : String(e)) }
      return
    }
  }

  function bindSocket(sock: Socket) {
    let buffer = Buffer.alloc(0)
    sock.on('data', (chunk: Buffer) => {
      let offset = 0
      while (offset < chunk.length) {
        const newline = chunk.indexOf(10, offset)
        const end = newline < 0 ? chunk.length : newline
        if (buffer.length + end - offset > limits.maxFrameBytes) {
          sendClient(sock, { type: 'error', message: 'frame exceeds size limit' })
          sock.end()
          return
        }
        buffer = Buffer.concat([buffer, chunk.subarray(offset, end)])
        offset = end + 1
        if (newline < 0) break
        const line = buffer.toString('utf8')
        buffer = Buffer.alloc(0)
        if (line.trim()) onClientLine(sock, line)
      }
    })
    function parkInflight() {
      for (const [key, item] of inflight) {
        if (parked.has(key)) continue
        const parsedId = item.id
        const timer = setTimeout(() => {
          parked.delete(key)
          staleIds.add(key)
          const reply = deadlineReply(frameShape, parsedId)
          lastSeq += 1
          appendJournal({ seq: lastSeq, dir: 'in', line: reply })
          try { agent.stdin?.write(reply + '\n') } catch { /* gone */ }
          writeStatus()
        }, limits.parkedDeadlineMs)
        parked.set(key, { seq: item.seq, line: item.line, id: item.id, timer })
      }
      inflight.clear()
    }
    sock.on('close', () => {
      if (client === sock) { client = undefined; parkInflight() }
      writeStatus(true)
    })
    sock.on('error', () => {
      if (client === sock) { client = undefined; parkInflight() }
      writeStatus(true)
    })
  }

  try { unlinkSync(sockPath) } catch { /* */ }
  const server: Server = createServer(bindSocket)
  await new Promise<void>((resolve, reject) => {
    // The socket is made 0600 as listen() binds it, rather than chmod'ed by path afterwards (which follows a link).
    const umask = process.umask(0o177)
    try {
      server.listen(sockPath, () => {
        writeStatus(true)
        resolve()
      })
    } finally { process.umask(umask) }
    server.on('error', reject)
  })

  process.on('SIGTERM', () => { void shutdownAgent() })
  process.on('SIGINT', () => { void shutdownAgent() })
}

const isEntry = existsSync(process.argv[1] ?? '') && (
  process.argv[1]?.endsWith('keeper.ts') || process.argv[1]?.endsWith('keeper.js')
)
if (isEntry || process.env[KEEPER_ENV.token]) {
  main().catch(err => {
    process.stderr.write(String(err) + '\n')
    process.exit(1)
  })
}


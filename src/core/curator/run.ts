import { readFileSync } from "fs"
import { makeLogger } from "../../shared/log"

const log = makeLogger("curator/run")

export type CuratorDeps = {
  chatId: string
  repoPath: string
  promptPath: string
  /** Spawn a claude session; returns its registry name. */
  spawn: (args: { workdir: string; name: string }) => Promise<{ name: string }>
  /** Wait until the named session is CONNECTED (shim attached); resolve its session id (or undefined on timeout). */
  waitReady: (name: string) => Promise<string | undefined>
  /** Deliver the task prompt to the session, tagged for the given chat. True once the agent accepted it
   *  (for a claude session that is when the turn it started has ENDED); false when it could not land. */
  sendInbound: (sessionId: string, content: string, chatId: string) => Promise<boolean>
  /** True when the session's agent state is idle. */
  isIdle: (sessionId: string) => boolean
  getActive: (chatId: string) => string | undefined
  setActive: (chatId: string, name: string) => void
  /** #193: why the curator's work is NOT all in main yet (uncommitted files, commits only on its copy), or
   *  undefined when it all is (a session without a worktree has nothing to merge). */
  unmerged: (sessionId: string) => Promise<string | undefined>
  /** #193: end the curator session and remove its worktree + branch. By ID: the curator renames itself. */
  cleanup: (sessionId: string) => Promise<void>
  /** Post a plain notice into the chat (used for error surfacing). */
  postNotice: (chatId: string, text: string) => Promise<void>
  /** Rebuild the search index after the curator's edits land. */
  reindex?: () => void
  sleep?: (ms: number) => Promise<void>
}

let running = false

const defaultSleep = (ms: number) => new Promise<void>((r) => setTimeout(r, ms))

/**
 * Deliver the task and confirm the agent actually picks it up. A freshly
 * spawned claude session has TWO shims (tools + channel) connecting in a churn;
 * delivering during that churn loses the frame (it lands on the tools shim or a
 * socket being replaced, and isn't queued). So: wait a settle grace after the
 * session reports connected, then send and watch the agent state — if it
 * doesn't leave idle within the window, resend.
 *
 * #193: the send is watched WHILE it is in flight, not awaited first. A claude
 * session's delivery resolves only when the turn it started has ended, so the
 * old await-then-poll saw a finished, idle agent every night, resent the prompt
 * four more times and reported the run as failed. Now: the agent seen active →
 * started; the send accepted → started (no resend); the send refused → resend
 * after the window; still in flight → keep watching, no resend.
 */
async function deliverUntilActive(
  deps: CuratorDeps,
  sid: string,
  prompt: string,
  opts: { graceMs?: number; attempts?: number; windowMs?: number; pollMs?: number; maxInFlightMs?: number } = {},
): Promise<{ started: boolean; sawActive: boolean }> {
  const sleep = deps.sleep ?? defaultSleep
  const graceMs = opts.graceMs ?? 8_000
  const attempts = opts.attempts ?? 5
  const windowMs = opts.windowMs ?? 15_000
  const pollMs = opts.pollMs ?? 2_000
  const maxInFlightMs = opts.maxInFlightMs ?? 20 * 60_000

  const pollsPerAttempt = Math.max(1, Math.ceil(windowMs / pollMs))
  const maxPolls = Math.max(pollsPerAttempt, Math.ceil(maxInFlightMs / pollMs))
  await sleep(graceMs)
  for (let attempt = 1; attempt <= attempts; attempt++) {
    let accepted: boolean | undefined // undefined while the send is in flight
    deps.sendInbound(sid, prompt, deps.chatId).then((ok) => { accepted = ok }, () => { accepted = false })
    log.info("curator_inbound_sent", { sid, attempt })
    for (let p = 1; p <= maxPolls; p++) {
      await sleep(pollMs)
      if (!deps.isIdle(sid)) {
        log.info("curator_active", { sid, attempt })
        return { started: true, sawActive: true }
      }
      if (p < pollsPerAttempt || accepted === undefined) continue
      if (accepted) {
        log.info("curator_accepted", { sid, attempt })
        return { started: true, sawActive: false }
      }
      break // refused: send again
    }
  }
  return { started: false, sawActive: false }
}

/**
 * Wait for the curator to finish its turn: it must go active (received the
 * task) and then return to idle. A 20-minute ceiling backstops a hung run.
 * Curator runs take minutes (dump → read → edit → git → reply), so the
 * "active across a 5s poll" assumption is safe. False on the ceiling.
 */
async function waitForCompletion(
  deps: CuratorDeps,
  sid: string,
  opts: { maxMs?: number; pollMs?: number; sawActive?: boolean } = {},
): Promise<boolean> {
  const sleep = deps.sleep ?? defaultSleep
  const maxMs = opts.maxMs ?? 20 * 60_000
  const pollMs = opts.pollMs ?? 5_000
  const maxPolls = Math.max(1, Math.ceil(maxMs / pollMs))
  let sawActive = opts.sawActive ?? false
  for (let p = 0; p < maxPolls; p++) {
    await sleep(pollMs)
    if (!deps.isIdle(sid)) sawActive = true
    else if (sawActive) return true
  }
  log.warn("curator_completion_timeout", { sid })
  return false
}

/**
 * Run one curation pass: spawn a curator session bound to the chat, deliver the
 * task, wait for it to finish, then restore the chat's previously-active session.
 * #193: only a run that finished with ALL its work in main ends the curator
 * session and removes its worktree + branch; a failed run keeps both for a look
 * and says so in the notice. Re-entrancy guarded; never throws.
 */
export async function runCurator(deps: CuratorDeps): Promise<void> {
  if (running) {
    log.info("curator_skip_already_running")
    return
  }
  running = true
  const prevActive = deps.getActive(deps.chatId)
  let sid: string | undefined
  let curatorName: string | undefined
  let succeeded = false
  try {
    const prompt = readFileSync(deps.promptPath, "utf8").replace(/\r\n?/g, "\n")  // LF from a CRLF (Windows) checkout too
    const { name } = await deps.spawn({ workdir: deps.repoPath, name: "nightly-curator" })
    curatorName = name
    sid = await deps.waitReady(name)
    if (!sid) throw new Error("curator session did not become ready in time")
    deps.setActive(deps.chatId, name) // route the curator's replies into the chat
    const delivery = await deliverUntilActive(deps, sid, prompt)
    if (!delivery.started) throw new Error("curator did not start after delivery retries")
    if (!(await waitForCompletion(deps, sid, { sawActive: delivery.sawActive }))) {
      throw new Error("curator did not finish within 20 minutes")
    }
    log.info("curator_run_complete", { name })
    try { deps.reindex?.() } catch (err: any) { log.warn("curator_reindex_failed", { err: err?.message ?? String(err) }) }
    const unmerged = await deps.unmerged(sid)
    if (unmerged) throw new Error(`its work is not all in main: ${unmerged}`)
    succeeded = true
  } catch (err: any) {
    const msg = err?.message ?? String(err)
    log.warn("curator_run_error", { err: msg, sid, kept: !!sid })
    const kept = sid ? ` Session ${sid.slice(0, 8)} (${curatorName}) and its worktree are kept.` : ""
    await deps.postNotice(deps.chatId, `🌙 Nightly curator failed: ${msg}`.slice(0, 200) + kept).catch(() => {})
  } finally {
    if (succeeded && sid) {
      try {
        await deps.cleanup(sid)
        log.info("curator_cleaned_up", { sid })
      } catch (err: any) {
        const msg = err?.message ?? String(err)
        log.warn("curator_cleanup_failed", { sid, err: msg })
        await deps.postNotice(deps.chatId, `🌙 Nightly curator ran, but its cleanup failed: ${msg}`.slice(0, 200)).catch(() => {})
      }
    }
    if (prevActive) {
      try {
        deps.setActive(deps.chatId, prevActive)
      } catch {
        /* best effort */
      }
    }
    running = false
  }
}

export { waitForCompletion, deliverUntilActive }

import { resolve } from "path"
import { paths } from "@supermux/platform"
import { gitAsync } from "../git/exec"
import { dirtyFiles } from "../git/integrate"
import { removeWorktree, worktreesRoot } from "../worktree/manager"

/** The copy supermux made for a curator session (the session row's worktree fields). */
export type CuratorCopy = { repoRoot: string; worktreeDir: string; sessionBranch: string; baseBranch: string }

/**
 * #193: why the curator's copy is NOT safe to throw away, or undefined when it is: no
 * uncommitted files, and every commit checked out in it is already in the base branch
 * (the curator commits into ~/.mux main itself, so its own branch normally has none).
 * HEAD, not the session branch, so a branch the curator switched to counts too.
 */
export async function unmergedReason(c: CuratorCopy): Promise<string | undefined> {
  const dirty = dirtyFiles(c.worktreeDir)
  if (dirty.length) return `${dirty.length} uncommitted file(s) in ${c.worktreeDir}`
  let ahead: string
  try {
    ahead = await gitAsync(c.worktreeDir, ["rev-list", "--count", `${c.baseBranch}..HEAD`])
  } catch (err: any) {
    return `could not compare ${c.worktreeDir} with ${c.baseBranch}: ${err?.message ?? String(err)}`
  }
  if (ahead.trim() !== "0") return `${ahead.trim()} commit(s) in ${c.worktreeDir} are not in ${c.baseBranch}`
  return undefined
}

/**
 * Remove the curator's copy and the branch supermux made for it. Only ever a copy under
 * supermux's own worktrees folder; the caller has checked unmergedReason first.
 */
export async function removeCuratorCopy(c: CuratorCopy): Promise<void> {
  if (!paths.isStrictlyInside(resolve(c.worktreeDir), resolve(worktreesRoot()))) {
    throw new Error(`not a supermux worktree: ${c.worktreeDir}`)
  }
  await removeWorktree(c.repoRoot, c.worktreeDir, c.sessionBranch, { force: true })
}

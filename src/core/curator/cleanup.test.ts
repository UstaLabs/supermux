import { test, expect, beforeEach, afterEach } from "bun:test"
import { mkdtempSync, writeFileSync, existsSync, rmSync } from "fs"
import { tmpdir } from "os"
import { join } from "path"
import { execFileSync } from "child_process"
import { unmergedReason, removeCuratorCopy, type CuratorCopy } from "./cleanup"

// #193: the nightly curator's copy of ~/.mux is removed only when everything in it is already in main.

let root: string
let repo: string
let wtRoot: string
let copy: CuratorCopy
const prevRoot = process.env.MUX_WORKTREES_ROOT

const git = (cwd: string, ...args: string[]) =>
  execFileSync("git", ["-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false", ...args], { cwd, encoding: "utf8" }).trim()

beforeEach(() => {
  root = mkdtempSync(join(tmpdir(), "curator-cleanup-"))
  repo = join(root, "mux-home")
  wtRoot = join(root, "worktrees")
  process.env.MUX_WORKTREES_ROOT = wtRoot
  execFileSync("git", ["init", "-q", "-b", "main", repo])
  writeFileSync(join(repo, "a.md"), "a\n")
  git(repo, "add", "-A")
  git(repo, "commit", "-qm", "init")
  const dir = join(wtRoot, ".mux-x", "sess-1")
  git(repo, "worktree", "add", "-q", "-b", "mux/nightly-curator-1", dir, "main")
  copy = { repoRoot: repo, worktreeDir: dir, sessionBranch: "mux/nightly-curator-1", baseBranch: "main" }
})

afterEach(() => {
  if (prevRoot === undefined) delete process.env.MUX_WORKTREES_ROOT
  else process.env.MUX_WORKTREES_ROOT = prevRoot
  rmSync(root, { recursive: true, force: true })
})

test("a clean copy whose branch is in main (the curator committed to main itself) is removable", async () => {
  // The curator commits straight into ~/.mux main; its own branch stays behind it.
  writeFileSync(join(repo, "b.md"), "b\n")
  git(repo, "add", "-A")
  git(repo, "commit", "-qm", "curation")
  expect(await unmergedReason(copy)).toBeUndefined()
})

test("uncommitted files keep the copy", async () => {
  writeFileSync(join(copy.worktreeDir, "new.md"), "x\n")
  expect(await unmergedReason(copy)).toContain("uncommitted")
})

test("a commit only on the curator's copy keeps it", async () => {
  writeFileSync(join(copy.worktreeDir, "c.md"), "c\n")
  git(copy.worktreeDir, "add", "-A")
  git(copy.worktreeDir, "commit", "-qm", "only here")
  expect(await unmergedReason(copy)).toContain("1 commit(s)")
})

test("…until it is merged into main", async () => {
  writeFileSync(join(copy.worktreeDir, "c.md"), "c\n")
  git(copy.worktreeDir, "add", "-A")
  git(copy.worktreeDir, "commit", "-qm", "only here")
  git(repo, "merge", "-q", "--ff-only", copy.sessionBranch)
  expect(await unmergedReason(copy)).toBeUndefined()
})

test("removeCuratorCopy removes the worktree and its branch", async () => {
  await removeCuratorCopy(copy)
  expect(existsSync(copy.worktreeDir)).toBe(false)
  expect(git(repo, "branch", "--list", copy.sessionBranch)).toBe("")
  expect(git(repo, "worktree", "list")).not.toContain("sess-1")
})

test("removeCuratorCopy refuses a folder outside supermux's worktrees", async () => {
  await expect(removeCuratorCopy({ ...copy, worktreeDir: repo })).rejects.toThrow("not a supermux worktree")
  expect(existsSync(join(repo, "a.md"))).toBe(true)
})

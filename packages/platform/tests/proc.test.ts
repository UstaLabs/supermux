import { expect, test } from "bun:test"
import { spawnSync } from "node:child_process"
import { mkdirSync, mkdtempSync, readFileSync, writeFileSync } from "node:fs"
import { tmpdir } from "node:os"
import { join } from "node:path"
import { proc } from "@supermux/platform"

test("a live process is alive, a pid that never existed is not", () => {
  expect(proc.isAlive(process.pid)).toBe(true)
  expect(proc.isAlive(0)).toBe(false)
  expect(proc.isAlive(-1)).toBe(false)
  expect(proc.isAlive(2 ** 31 - 2)).toBe(false)
})

// #36: kill(pid, 0) answering EPERM means the process exists but belongs to someone else (on Windows another session
// or an elevated one). The broker's pid file counted it as dead and took over a live broker's claim.
test("EPERM means alive, ESRCH means gone", () => {
  const thrower = (code: string) => () => { throw Object.assign(new Error(code), { code }) }
  expect(proc.isAliveWith(1234, thrower("EPERM"))).toBe(true)
  expect(proc.isAliveWith(1234, thrower("ESRCH"))).toBe(false)
  expect(proc.isAliveWith(1234, () => true)).toBe(true)
})

const windowsFiles = (...files: string[]) => ({
  platform: "win32" as const,
  fileExists: (path: string) => files.some((file) => file.toLowerCase() === path.toLowerCase()),
})

// The PATH is read from the environment given, at the call. Bun.which without one searches the PATH the process
// started with, so a folder added later (main.ts adds the agent bin folders) was never searched.
test("resolve searches the PATH of the environment it is given, at the call", () => {
  const dir = mkdtempSync(join(tmpdir(), "mux-resolve-"))
  const file = process.platform === "win32" ? "mux-tool.cmd" : "mux-tool"
  writeFileSync(join(dir, file), process.platform === "win32" ? "@echo off\r\n" : "#!/bin/sh\n", { mode: 0o755 })
  expect(proc.resolve(["mux-tool"], { PATH: dir })).toBe(join(dir, file))
  expect(proc.resolve(["mux-tool"], { PATH: "" })).toBeNull()
})

test("resolve on Windows: .exe, then .cmd, then .ps1 within a name, names in the caller's order, Path in any case", () => {
  const env = { Path: "C:\\One;D:\\Two", PathExt: ".Ps1;.CmD;.Exe" }
  expect(proc.resolve(["tool"], env, windowsFiles("C:\\One\\tool.cmd", "D:\\Two\\tool.exe"))).toBe("D:\\Two\\tool.exe")
  expect(proc.resolve(["cursor-agent", "agent"], { PATH: "C:\\Cursor" }, windowsFiles("C:\\Cursor\\agent.exe"))).toBe("C:\\Cursor\\agent.exe")
  expect(proc.resolve(["C:\\Tools\\codex"], {}, windowsFiles("C:\\Tools\\codex.CMD"))).toBe("C:\\Tools\\codex.cmd")
})

// Real files and a ":"-separated PATH: a Windows temp folder (C:\...) cannot be put in one.
test.skipIf(process.platform === "win32")("resolve on POSIX: a folder named like the command is not the command", () => {
  const dir = mkdtempSync(join(tmpdir(), "mux-resolve-"))
  mkdirSync(join(dir, "first", "tool"), { recursive: true })
  mkdirSync(join(dir, "second"))
  writeFileSync(join(dir, "second", "tool"), "#!/bin/sh\n", { mode: 0o755 })
  const path = `${join(dir, "first")}:${join(dir, "second")}`
  expect(proc.resolve(["tool"], { PATH: path }, { platform: "linux" })).toBe(join(dir, "second", "tool"))
})

test("envValue reads a Windows variable in any letter case, and elsewhere by its exact name", () => {
  expect(proc.envValue({ ComSpec: "C:\\Windows\\cmd.exe" }, "COMSPEC", "win32")).toBe("C:\\Windows\\cmd.exe")
  expect(proc.envValue({ Path: "/x" }, "PATH", "linux")).toBeUndefined()
  expect(proc.envValue({ PATH: "/x" }, "PATH", "linux")).toBe("/x")
})

// Bun.spawn without `env` passes the environment the process started with (tests/runtime-assumptions.test.ts), and
// windowsHide is false by default in Bun and Node: a console window flashes up for each child on a Windows desktop.
test("spawnDefaults: the environment as it is at the call, and no console window", () => {
  process.env.MUX_SPAWN_DEFAULTS_PROBE = "now"
  try {
    const defaults = proc.spawnDefaults()
    expect(defaults.windowsHide).toBe(true)
    expect(defaults.env.MUX_SPAWN_DEFAULTS_PROBE).toBe("now")
    defaults.env.MUX_SPAWN_DEFAULTS_PROBE = "changed"
    expect(process.env.MUX_SPAWN_DEFAULTS_PROBE).toBe("now")
  } finally {
    delete process.env.MUX_SPAWN_DEFAULTS_PROBE
  }
})

// Eight ways to end a process tree, three of them in the broker and core: on Windows a .cmd shim's cmd.exe is the root,
// so killing only the child left the real CLI running; elsewhere only a detached child leads a group to signal.
test("killTree on Windows runs taskkill over the whole tree, with no window", () => {
  const started: unknown[][] = []
  const spawn = (...args: unknown[]) => { started.push(args); return { on: () => undefined } }
  proc.killTree(4321, { platform: "win32", spawn })
  expect(started).toEqual([["taskkill", ["/PID", "4321", "/T", "/F"], { stdio: "ignore", windowsHide: true }]])
})

test("killTree elsewhere signals the group the process leads, else the process, and a gone one is no error", () => {
  const sent: [number, string][] = []
  const noGroup = (pid: number, signal: string) => {
    sent.push([pid, signal])
    if (pid < 0) throw Object.assign(new Error("ESRCH"), { code: "ESRCH" })
  }
  proc.killTree(77, { platform: "linux", kill: noGroup })
  expect(sent).toEqual([[-77, "SIGTERM"], [77, "SIGTERM"]])
  const leader: [number, string][] = []
  proc.killTree(78, { platform: "darwin", signal: "SIGKILL", kill: (pid, signal) => { leader.push([pid, signal]) } })
  expect(leader).toEqual([[-78, "SIGKILL"]])
  const gone = () => { throw Object.assign(new Error("ESRCH"), { code: "ESRCH" }) }
  expect(() => proc.killTree(79, { platform: "linux", kill: gone })).not.toThrow()
})

test("killTree on Windows ends the process itself when taskkill cannot be started", () => {
  const sent: number[] = []
  const missing = () => { throw Object.assign(new Error("spawn taskkill ENOENT"), { code: "ENOENT" }) }
  proc.killTree(4322, { platform: "win32", spawn: missing, kill: (pid) => { sent.push(pid) } })
  expect(sent).toEqual([4322])
})

// #29: the keeper stopped its agent with child.kill(), which Node never sends to a child that has exited. Its pid may be
// another process's by then (Windows reuses pids quickly), and a tree kill of that pid would end that process instead.
test("killChildTree ends a running child's tree, and nothing once the child has exited", () => {
  const sent: [number, string][] = []
  const kill = (pid: number, signal: NodeJS.Signals) => { sent.push([pid, signal]) }
  proc.killChildTree({ pid: 41, exitCode: null, signalCode: null }, { platform: "linux", kill })
  proc.killChildTree({ pid: 42, exitCode: 0, signalCode: null }, { platform: "linux", signal: "SIGKILL", kill })
  proc.killChildTree({ pid: 43, exitCode: null, signalCode: "SIGTERM" }, { platform: "linux", signal: "SIGKILL", kill })
  proc.killChildTree({ pid: undefined, exitCode: null, signalCode: null }, { platform: "linux", kill })
  expect(sent).toEqual([[-41, "SIGTERM"]])
  const started: unknown[][] = []
  const spawn = (...args: unknown[]) => { started.push(args); return { on: () => undefined } }
  proc.killChildTree({ pid: 4323, exitCode: 1, signalCode: null }, { platform: "win32", spawn })
  proc.killChildTree({ pid: 4324, exitCode: null, signalCode: null }, { platform: "win32", spawn })
  expect(started.map((call) => call[1])).toEqual([["/PID", "4324", "/T", "/F"]])
})

// #29 signals: feature code asked (SIGTERM), waited, then insisted (SIGKILL), each with its own timer. Windows has no
// polite request (every kill is TerminateProcess) and a second kill there can only reach a pid that is not ours.
test("stop on POSIX: SIGTERM to the tree now, SIGKILL after the grace while it still runs, nothing once it stopped", async () => {
  const sent: [number, string][] = []
  const kill = (pid: number, signal: NodeJS.Signals | 0) => { if (signal !== 0) sent.push([pid, signal]) }
  const stubborn = { pid: 61, exitCode: null as number | null, signalCode: null }
  proc.stop(stubborn, { graceMs: 20, platform: "linux", kill })
  expect(sent).toEqual([[-61, "SIGTERM"]])
  await Bun.sleep(60)
  expect(sent).toEqual([[-61, "SIGTERM"], [-61, "SIGKILL"]])

  sent.length = 0
  const polite = { pid: 62, exitCode: null as number | null, signalCode: null }
  proc.stop(polite, { graceMs: 20, platform: "linux", kill })
  polite.exitCode = 0
  await Bun.sleep(60)
  expect(sent).toEqual([[-62, "SIGTERM"]])

  sent.length = 0
  proc.stop({ pid: 63, exitCode: 0, signalCode: null }, { graceMs: 20, platform: "linux", kill })
  proc.stop({ pid: undefined, exitCode: null, signalCode: null }, { platform: "linux", kill })
  await Bun.sleep(60)
  expect(sent).toEqual([])
})

test("stop without a grace ends the target at once; alone, it signals the process and not its group", async () => {
  const sent: [number, string][] = []
  const kill = (pid: number, signal: NodeJS.Signals | 0) => { if (signal !== 0) sent.push([pid, signal]) }
  proc.stop({ pid: 64, exitCode: null, signalCode: null }, { platform: "darwin", kill })
  proc.stop({ pid: 65, exitCode: null, signalCode: null }, { graceMs: 20, alone: true, platform: "linux", kill })
  await Bun.sleep(60)
  expect(sent).toEqual([[-64, "SIGKILL"], [65, "SIGTERM"], [65, "SIGKILL"]])
})

test("stop of a pid asks whether it is alive, and a caller's own test of running wins", async () => {
  const sent: [number, string][] = []
  const living = new Set([66, 67])
  const kill = (pid: number, signal: NodeJS.Signals | 0) => {
    if (signal === 0) { if (!living.has(Math.abs(pid))) throw Object.assign(new Error("ESRCH"), { code: "ESRCH" }); return }
    sent.push([pid, signal])
  }
  proc.stop(66, { graceMs: 20, alone: true, platform: "linux", kill })
  living.delete(66)
  proc.stop(68, { platform: "linux", kill })
  // An exited child whose group still holds its pipes: the caller says it still runs.
  proc.stop({ pid: 67, exitCode: 0, signalCode: null }, { graceMs: 20, running: () => true, platform: "linux", kill })
  await Bun.sleep(60)
  expect(sent).toEqual([[66, "SIGTERM"], [-67, "SIGTERM"], [-67, "SIGKILL"]])
})

test("stop on Windows ends the tree at once, with or without a grace, and never twice", async () => {
  const started: unknown[][] = []
  const spawn = (...args: unknown[]) => { started.push(args); return { on: () => undefined } }
  proc.stop({ pid: 4401, exitCode: null, signalCode: null }, { graceMs: 20, platform: "win32", spawn })
  proc.stop({ pid: 4402, exitCode: null, signalCode: null }, { alone: true, platform: "win32", spawn })
  proc.stop({ pid: 4403, exitCode: 1, signalCode: null }, { platform: "win32", spawn })
  await Bun.sleep(60)
  expect(started.map((call) => call[1])).toEqual([["/PID", "4401", "/T", "/F"], ["/PID", "4402", "/T", "/F"]])
})

// Worktree hooks are POSIX scripts (.mux/worktree-setup.sh, .mux/verify.sh). The broker ran them with `bash` from PATH
// (on Windows: missing, since Git's installer puts only Git\cmd there, or WSL's launcher, which runs them inside Linux)
// and through cmd.exe.
test("posixShell elsewhere is the bash on PATH", () => {
  expect(proc.posixShell({ PATH: "/usr/bin:/bin" }, { platform: "linux", fileExists: (p) => p === "/bin/bash" })).toBe("/bin/bash")
  expect(proc.posixShell({ PATH: "/usr/bin" }, { platform: "linux", fileExists: () => false })).toBeNull()
})

test("posixShell on Windows is Git for Windows' bash, beside its git or where Git installs, never WSL's", () => {
  const env = { Path: "C:\\Windows\\System32;D:\\Tools\\Git\\cmd", SystemRoot: "C:\\Windows", ProgramFiles: "C:\\Program Files" }
  const beside = windowsFiles("C:\\Windows\\System32\\bash.exe", "D:\\Tools\\Git\\cmd\\git.exe", "D:\\Tools\\Git\\bin\\bash.exe")
  expect(proc.posixShell(env, beside)).toBe("D:\\Tools\\Git\\bin\\bash.exe")
  const installed = windowsFiles("C:\\Windows\\System32\\bash.exe", "C:\\Program Files\\Git\\bin\\bash.exe")
  expect(proc.posixShell({ ...env, Path: "C:\\Windows\\System32" }, installed)).toBe("C:\\Program Files\\Git\\bin\\bash.exe")
  expect(proc.posixShell({ ...env, Path: "C:\\Windows\\System32" }, windowsFiles("C:\\Windows\\System32\\bash.exe"))).toBeNull()
})

// One rule for starting a Windows shim without a shell reading its arguments (BatBadBut), for the launcher and core's
// login alike. Core's own rule refused " % ! anywhere, the resolved .cmd path included: a user named "Ana!" could not
// sign in. The launcher's (cross-spawn's) escapes them, with delayed expansion off.
test("windowsLaunch: a .cmd or .bat shim runs through cmd.exe, delayed expansion off, its line passed verbatim", () => {
  const env = { ComSpec: "C:\\Windows\\system32\\cmd.exe" }
  const shim = "C:\\Users\\Ana!\\AppData\\Roaming\\npm\\claude.cmd"
  const args = ["--email", 'a!b%PATH%"c&d']
  expect(proc.windowsLaunch(shim, args, { env })).toEqual({
    command: "C:\\Windows\\system32\\cmd.exe",
    args: ["/d", "/v:off", "/s", "/c", proc.windowsCmdCommandLine(shim, args)],
    windowsVerbatimArguments: true,
  })
  expect(proc.windowsCmdCommandLine(shim, args).startsWith('"C:\\Users\\Ana^!\\')).toBe(true)
  expect(proc.windowsLaunch("tool.BAT", [], { env: {} }).command).toBe("cmd.exe")
})

test("windowsLaunch: a .ps1 runs through PowerShell -File with its arguments quoted by the runtime; an .exe as it is", () => {
  const env = { PATH: "C:\\PS" }
  const fileExists = (path: string) => path.toLowerCase() === "c:\\ps\\pwsh.exe"
  expect(proc.windowsLaunch("C:\\npm\\tool.ps1", ["a b"], { env, fileExists })).toEqual({
    command: "C:\\PS\\pwsh.exe",
    args: ["-NoLogo", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", "C:\\npm\\tool.ps1", "a b"],
  })
  expect(() => proc.windowsLaunch("C:\\npm\\tool.ps1", [], { env: { PATH: "" }, fileExists: () => false })).toThrow("PowerShell")
  expect(proc.windowsLaunch("C:\\bin\\claude.exe", ["x y"], { env })).toEqual({ command: "C:\\bin\\claude.exe", args: ["x y"] })
})

test.skipIf(process.platform !== "win32")("windowsLaunch: a .cmd shim in a folder named Ana! gets every argument intact", () => {
  const dir = join(mkdtempSync(join(tmpdir(), "launch-")), "Ana!")
  mkdirSync(dir)
  const script = join(dir, "argv.js")
  writeFileSync(script, "require('fs').writeFileSync(process.argv[2], JSON.stringify(process.argv.slice(3)))")
  const shim = join(dir, "tool.cmd")
  writeFileSync(shim, `@"${process.execPath}" "${script}" %*\r\n`)
  const out = join(dir, "out.json")
  const args = ["plain", "a b", 'q"uote', "bang!", "%PATH%", "amp&er", "car^et", "pipe|x", "lt<gt>", "trail\\", ""]
  const plan = proc.windowsLaunch(shim, [out, ...args], { env: process.env })
  const result = spawnSync(plan.command, plan.args, { windowsVerbatimArguments: plan.windowsVerbatimArguments, windowsHide: true })
  expect(result.status).toBe(0)
  expect(JSON.parse(readFileSync(out, "utf8"))).toEqual(args)
})

// Storage init names who holds db.sqlite3 when it is locked.
test("holders lists the processes with a file open; off Linux it knows none", () => {
  const dir = mkdtempSync(join(tmpdir(), "holders-"))
  const path = join(dir, "held")
  writeFileSync(path, "x")
  const { openSync, closeSync } = require("node:fs") as typeof import("node:fs")
  const fd = openSync(path, "r")
  try {
    if (process.platform === "linux") expect(proc.holders(path)).toContain(process.pid)
    expect(proc.holders(path, { platform: "win32" })).toEqual([])
    expect(proc.holders(join(dir, "nobody-has-this"))).toEqual([])
  } finally {
    closeSync(fd)
  }
})

test("holders on macOS asks lsof for the pids, and an lsof that fails or is missing knows none", () => {
  const asked: string[][] = []
  const lsof = (argv: string[]) => { asked.push(argv); return { exitCode: 0, stdout: "123\n456\n" } }
  expect(proc.holders("/s/db.sqlite3", { platform: "darwin", run: lsof })).toEqual([123, 456])
  expect(asked).toEqual([["/usr/sbin/lsof", "-t", "--", "/s/db.sqlite3"]])
  expect(proc.holders("/s/db.sqlite3", { platform: "darwin", run: () => ({ exitCode: 1, stdout: "" }) })).toEqual([])
  expect(proc.holders("/s/db.sqlite3", { platform: "darwin", run: () => { throw new Error("ENOENT") } })).toEqual([])
})

test("shellLine: sh -c elsewhere, cmd.exe verbatim on Windows (#117)", () => {
  expect(proc.shellLine("bun server.ts --port $PORT", { platform: "linux" })).toEqual({ command: "/bin/sh", args: ["-c", "bun server.ts --port $PORT"] })
  expect(proc.shellLine("python app.py", { platform: "win32", env: { ComSpec: "C:\\Windows\\system32\\cmd.exe" } })).toEqual({
    command: "C:\\Windows\\system32\\cmd.exe", args: ["/d", "/s", "/c", '"python app.py"'], windowsVerbatimArguments: true,
  })
})

// #202: a detached child has no console on Windows, so a cmd.exe or PowerShell started detached opened a console WINDOW
// for every program it ran (an applet's server and each of its job's commands, every run).
test("windowsConsoleOptions: a Windows interpreter is never started detached while hidden; anything else as given", () => {
  const hidden = { detached: true, windowsHide: true }
  expect(proc.windowsConsoleOptions("C:\\Windows\\system32\\cmd.exe", hidden, "win32")).toEqual({ detached: false, windowsHide: true })
  expect(proc.windowsConsoleOptions("CMD", hidden, "win32").detached).toBe(false)
  expect(proc.windowsConsoleOptions("C:\\PS\\pwsh.exe", hidden, "win32").detached).toBe(false)
  expect(proc.windowsConsoleOptions("powershell.exe", hidden, "win32").detached).toBe(false)
  // A window shown on purpose (an installer the user watches), any other program, any other OS: untouched.
  expect(proc.windowsConsoleOptions("cmd.exe", { detached: true, windowsHide: false }, "win32").detached).toBe(true)
  expect(proc.windowsConsoleOptions("C:\\sm\\mux-sessiond.exe", hidden, "win32").detached).toBe(true)
  expect(proc.windowsConsoleOptions("C:\\tools\\cmdline.exe", hidden, "win32").detached).toBe(true)
  expect(proc.windowsConsoleOptions("/bin/sh", hidden, "linux").detached).toBe(true)
  expect(proc.windowsConsoleOptions("cmd.exe", hidden, "darwin").detached).toBe(true)
})

test("spawnShellLine and spawnCommand start a Windows interpreter attached, still hidden; POSIX keeps its group (#202)", () => {
  const calls: { command: string; options: { detached?: boolean; windowsHide?: boolean } }[] = []
  const spawn = ((command: string, _args: readonly string[], options: { detached?: boolean; windowsHide?: boolean }) => {
    calls.push({ command, options })
    return {} as never
  }) as unknown as proc.SpawnLike
  proc.spawnShellLine("bun job.ts", { platform: "win32", env: { ComSpec: "C:\\Windows\\system32\\cmd.exe" }, detached: true, spawn })
  proc.spawnShellLine("bun job.ts", { platform: "linux", env: {}, detached: true, spawn })
  proc.spawnCommand("C:\\npm\\codex.cmd", [], { platform: "win32", env: {}, detached: true, spawn })
  proc.spawnCommand("C:\\sm\\keeper.exe", [], { platform: "win32", env: {}, detached: true, spawn })
  expect(calls.map(c => [c.command, c.options.detached, c.options.windowsHide])).toEqual([
    ["C:\\Windows\\system32\\cmd.exe", false, true],
    ["/bin/sh", true, true],
    ["cmd.exe", false, true],
    ["C:\\sm\\keeper.exe", true, true],
  ])
})

// The real thing: what a detached shell line runs must not get a visible console window. Before #202 its cmd.exe had no
// console, so the program it ran got a new one, with a window.
test.skipIf(process.platform !== "win32")("a detached shell line's program gets no visible console window (#202)", async () => {
  const dir = mkdtempSync(join(tmpdir(), "console-"))
  const script = join(dir, "window.ts")
  writeFileSync(script, [
    'import { dlopen } from "bun:ffi"',
    'const k = dlopen("kernel32.dll", { GetConsoleWindow: { args: [], returns: "ptr" } })',
    'const u = dlopen("user32.dll", { IsWindowVisible: { args: ["ptr"], returns: "bool" } })',
    "const w = k.symbols.GetConsoleWindow()",
    'process.stdout.write(w && u.symbols.IsWindowVisible(w) ? "visible" : "hidden")',
  ].join("\n"))
  const child = proc.spawnShellLine(`"${process.execPath}" "${script}"`, {
    detached: true, stdio: ["ignore", "pipe", "pipe"], env: { ...process.env, BUN_BE_BUN: "1" },
  })
  let out = ""
  child.stdout!.on("data", (chunk: Buffer) => { out += chunk.toString() })
  const code = await new Promise<number | null>((resolve) => child.on("close", resolve))
  expect({ code, out }).toEqual({ code: 0, out: "hidden" })
})

test("startToken: Linux reads field 22 after the last ')', macOS asks ps, Windows asks PowerShell (#117)", () => {
  const stat = "4242 (a (weird) name) S 1 4242 4242 0 -1 4194560 100 0 0 0 1 2 0 0 20 0 1 0 987654 1000 10"
  expect(proc.startToken(4242, { platform: "linux", readFile: () => stat })).toBe("987654")
  expect(proc.startToken(4242, { platform: "darwin", run: () => ({ exitCode: 0, stdout: "Sun Nov 15 10:00:00 2026\n" }) })).toBe("Sun Nov 15 10:00:00 2026")
  expect(proc.startToken(4242, { platform: "darwin", run: () => ({ exitCode: 1, stdout: "" }) })).toBeNull()
  expect(proc.startToken(4242, { platform: "win32", run: (argv) => ({ exitCode: 0, stdout: argv.join(" ").includes("Get-Process -Id 4242") ? "133456789012345678\r\n" : "" }) })).toBe("133456789012345678")
  expect(proc.startToken(4242, { platform: "win32", run: () => ({ exitCode: 1, stdout: "" }) })).toBeNull()
  expect(proc.startToken(4242, { platform: "linux", readFile: () => { throw new Error("gone") } })).toBeNull()
})

// #152 B4: the launcher's Local / Worktree pick per project, and the new-branch prefix, kept on the broker per user.
import { afterEach, expect, test } from "bun:test"
import { execFileSync } from "child_process"
import { mkdtempSync, realpathSync } from "fs"
import { join } from "path"
import { tmpdir } from "os"
import { WebChannel } from "./index"
import { DeviceStore } from "./device-store"
import { openDb, runMigrations } from "../../core/storage/db"
import { MIGRATIONS } from "../../core/storage/migrations"
import { UserPrefs } from "../../core/settings/user-prefs"

let channel: WebChannel | undefined
afterEach(async () => { if (channel) { await channel.stop(); channel = undefined } })

function repo(): string {
  const dir = realpathSync(mkdtempSync(join(tmpdir(), "mux-project-prefs-")))
  execFileSync("git", ["init", "-q", "-b", "main", dir])
  execFileSync("git", ["-C", dir, "config", "user.name", "Deniz Ak"])
  return dir
}

async function boot(connections: Array<{ host: string; account: { login: string } }> = []) {
  const db = openDb(":memory:"); runMigrations(db, MIGRATIONS)
  const devicesFile = join(mkdtempSync(join(tmpdir(), "mux-project-prefs-dev-")), "devices.json")
  channel = new WebChannel({
    port: 0, devicesFile, publicUrl: "http://localhost", updateChecker: null,
    getSessionsSnapshot: () => [], getSessionLog: () => [], setMute: () => {}, onSendFromWeb: () => {},
    userPrefs: new UserPrefs(db),
    getForgeConnections: () => connections as any,
  })
  await channel.start()
  const store = new DeviceStore(devicesFile)
  const phone = store.mint("phone").token, laptop = store.mint("laptop").token
  const call = (token: string, method: string, path: string, body?: unknown) => fetch(`http://127.0.0.1:${channel!.boundPort}${path}`, {
    method, headers: { authorization: `Bearer ${token}`, "content-type": "application/json" }, body: body === undefined ? undefined : JSON.stringify(body),
  })
  return { phone, laptop, call }
}

test("a project starts on Worktree; a pick made on one device is the user's on every device", async () => {
  const { phone, laptop, call } = await boot()
  const a = repo(), b = repo()
  expect(await (await call(phone, "GET", `/projects/prefs?dir=${encodeURIComponent(a)}`)).json()).toEqual({ workIn: "worktree", branchPrefix: "deniz/" })
  const put = await call(phone, "PUT", "/projects/prefs", { dir: a, workIn: "local" })
  expect(await put.json()).toEqual({ workIn: "local", branchPrefix: "deniz/" })
  expect(await (await call(laptop, "GET", `/projects/prefs?dir=${encodeURIComponent(a)}`)).json()).toMatchObject({ workIn: "local" })
  expect(await (await call(laptop, "GET", `/projects/prefs?dir=${encodeURIComponent(b)}`)).json()).toMatchObject({ workIn: "worktree" })
  expect(await (await call(laptop, "PUT", "/projects/prefs", { dir: b, branchPrefix: "dak/" })).json()).toEqual({ workIn: "worktree", branchPrefix: "dak/" })
  expect(await (await call(phone, "GET", `/projects/prefs?dir=${encodeURIComponent(a)}`)).json()).toEqual({ workIn: "local", branchPrefix: "dak/" })
})

test("a value it can't keep, or no folder, is a 400 and changes nothing", async () => {
  const { phone, call } = await boot()
  const a = repo()
  expect((await call(phone, "PUT", "/projects/prefs", { dir: a, workIn: "cloud" })).status).toBe(400)
  expect((await call(phone, "PUT", "/projects/prefs", { dir: a, branchPrefix: "a b/" })).status).toBe(400)
  expect((await call(phone, "PUT", "/projects/prefs", { dir: a, branchPrefix: 7 })).status).toBe(400)
  expect((await call(phone, "PUT", "/projects/prefs", { workIn: "local" })).status).toBe(400)
  expect(await (await call(phone, "GET", `/projects/prefs?dir=${encodeURIComponent(a)}`)).json()).toEqual({ workIn: "worktree", branchPrefix: "deniz/" })
})

test("a user with a forge account connected for the project's origin gets its login as the prefix", async () => {
  const { phone, call } = await boot([{ host: "github.com", account: { login: "OctoCat" } }])
  const a = repo()
  execFileSync("git", ["-C", a, "remote", "add", "origin", "https://github.com/acme/storefront.git"])
  expect(await (await call(phone, "GET", `/projects/prefs?dir=${encodeURIComponent(a)}`)).json()).toEqual({ workIn: "worktree", branchPrefix: "octocat/" })
})

test("Settings: the branch prefix is the user's own, automatic until set, None is a choice, and it can go back to automatic", async () => {
  const { phone, laptop, call } = await boot()
  const first = (await (await call(phone, "GET", "/settings/branch-prefix")).json()) as any
  expect(first.branchPrefix).toBeNull()
  expect(typeof first.automatic).toBe("string")
  expect(await (await call(phone, "PUT", "/settings/branch-prefix", { branchPrefix: "dak/" })).json()).toMatchObject({ branchPrefix: "dak/" })
  expect(await (await call(laptop, "GET", "/settings/branch-prefix")).json()).toMatchObject({ branchPrefix: "dak/" })
  expect(await (await call(phone, "PUT", "/settings/branch-prefix", { branchPrefix: "" })).json()).toMatchObject({ branchPrefix: "" })
  const a = repo()
  expect(await (await call(phone, "GET", `/projects/prefs?dir=${encodeURIComponent(a)}`)).json()).toMatchObject({ branchPrefix: "" })
  expect(await (await call(phone, "PUT", "/settings/branch-prefix", { branchPrefix: null })).json()).toMatchObject({ branchPrefix: null })
  expect(await (await call(phone, "GET", `/projects/prefs?dir=${encodeURIComponent(a)}`)).json()).toMatchObject({ branchPrefix: "deniz/" })
  expect((await call(phone, "PUT", "/settings/branch-prefix", { branchPrefix: "a b/" })).status).toBe(400)
  expect((await call(phone, "PUT", "/settings/branch-prefix", { branchPrefix: 3 })).status).toBe(400)
})

test("#196 Settings: the search engine is the user's own on every device, Google until picked, a preset or a custom %s template", async () => {
  const { phone, laptop, call } = await boot()
  expect(await (await call(phone, "GET", "/settings/search-engine")).json()).toEqual({ engine: "google" })
  expect(await (await call(phone, "PUT", "/settings/search-engine", { engine: "duckduckgo" })).json()).toEqual({ engine: "duckduckgo" })
  expect(await (await call(laptop, "GET", "/settings/search-engine")).json()).toEqual({ engine: "duckduckgo" })
  const custom = "https://search.example.org/find?q=%s&lang=tr"
  expect(await (await call(laptop, "PUT", "/settings/search-engine", { engine: custom })).json()).toEqual({ engine: custom })
  expect(await (await call(phone, "GET", "/settings/search-engine")).json()).toEqual({ engine: custom })
  for (const bad of ["yahoo", "https://s.test/?q=", "javascript:%s", "https://%s.test/", "s.test/?q=%s", "https://s.test/?q=%s x", 7]) {
    expect((await call(phone, "PUT", "/settings/search-engine", { engine: bad })).status).toBe(400)
  }
  expect(await (await call(phone, "GET", "/settings/search-engine")).json()).toEqual({ engine: custom })
  expect(await (await call(phone, "PUT", "/settings/search-engine", { engine: null })).json()).toEqual({ engine: "google" })
})

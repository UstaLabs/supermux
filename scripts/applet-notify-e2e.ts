#!/usr/bin/env bun
/**
 * #189 — an applet's notification end to end on a THROWAWAY broker (never the live one): the broker runs from this
 * checkout under an explicit env with its own HOME, state, sockets and port, with one applet whose server declares two
 * widget actions ("tested", and "drop" which the applet confirms itself).
 *
 *   bun scripts/applet-notify-e2e.ts            # exits 0 when every step passed
 *   KEEP=1 bun scripts/applet-notify-e2e.ts     # keep the scratch dir (broker + applet logs) for a look
 *
 * Steps: the applet's server notifies with its token, a path and both actions → a paired desktop's socket gets the
 * applet_notice frame with the route and the buttons → a bad path, an undeclared action and four actions are refused
 * with the reason → the "tested" button, as a phone's tap sends it, reaches the applet's server signed as a
 * widget-action and naming the device → the page API script sends path and actions.
 */
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "fs"
import { homedir } from "os"
import { dirname, join } from "path"

const REPO = join(import.meta.dir, "..")
const base = join(homedir(), "work", ".scratch")
mkdirSync(base, { recursive: true })
const dir = mkdtempSync(join(base, "applet-notify-e2e-"))
const state = join(dir, "state"), home = join(dir, "home"), stub = join(dir, "stubbin")
const appletDir = join(dir, "applets", "issues")
for (const d of [state, home, stub, join(appletDir, "data"), join(appletDir, "public")]) mkdirSync(d, { recursive: true, mode: 0o700 })

let broker: ReturnType<typeof Bun.spawn> | undefined
let failed = 0
const step = (name: string, ok: boolean, detail?: unknown) => {
  console.log(`${ok ? "✓" : "✗"} ${name}${!ok && detail !== undefined ? `\n    ${typeof detail === "string" ? detail : JSON.stringify(detail)}` : ""}`)
  if (!ok) failed++
}
async function cleanup() {
  broker?.kill()
  await broker?.exited.catch(() => {})
  if (process.env.KEEP === "1") console.log(`scratch kept at ${dir}`)
  else {
    // Applet backups are read-only folders: writable again first.
    Bun.spawnSync(["chmod", "-R", "u+w", dir])
    rmSync(dir, { recursive: true, force: true })
  }
}

try {
  // The applet: a server that keeps its token where this script can read it, and records every action call.
  writeFileSync(join(appletDir, "applet.json"), JSON.stringify({
    title: "Issues", run: "bun server.ts",
    widget: { data: "/widget.json", actions: {
      tested: { title: "Tested", path: "/api/issues/{id}/tested" },
      drop: { title: "Drop", path: "/api/issues/{id}", method: "DELETE", confirm: true },
    } },
  }))
  writeFileSync(join(appletDir, "public", "index.html"), "<!doctype html><title>Issues</title><p>issues</p>")
  writeFileSync(join(appletDir, "server.ts"), `
    import { appendFileSync, writeFileSync } from "fs"
    writeFileSync("data/token.txt", process.env.SUPERMUX_APPLET_TOKEN ?? "")
    Bun.serve({ port: Number(process.env.PORT), hostname: "127.0.0.1", async fetch(req) {
      const u = new URL(req.url)
      if (u.pathname === "/widget.json") return Response.json({ v: 3, body: { type: "text", text: "1 to test" } })
      if (u.pathname.startsWith("/api/issues/")) {
        appendFileSync("data/calls.jsonl", JSON.stringify({ method: req.method, path: u.pathname, via: req.headers.get("x-mux-via"),
          actor: req.headers.get("x-mux-actor"), body: await req.json().catch(() => null) }) + "\\n")
        return new Response(null, { status: 204 })
      }
      return new Response("issues", { headers: { "content-type": "text/html" } })
    } })
  `)

  const seed = Bun.spawnSync(["bun", "-e", `
    const { join } = require("path")
    const { DeviceStore } = require("${REPO}/src/channels/web/device-store")
    console.log(new DeviceStore(join("${state}", "devices.json")).mint("e2e-desktop").token)
  `], { cwd: REPO, env: { ...process.env, HOME: home, MUX_HOME: dir, MUX_STATE_DIR: state } })
  const token = seed.stdout.toString().trim().split("\n").at(-1)!
  if (seed.exitCode !== 0 || !token) throw new Error(`seed failed: ${seed.stderr.toString()}`)
  writeFileSync(join(stub, "claude"), "#!/bin/sh\nexit 0\n"); chmodSync(join(stub, "claude"), 0o755)

  const port = (() => { const l = Bun.listen({ hostname: "127.0.0.1", port: 0, socket: { data() {} } }); const p = l.port; l.stop(true); return p })()
  if (port === 9898) throw new Error("refusing the live broker port")
  const url = `http://127.0.0.1:${port}`
  broker = Bun.spawn(["bun", "src/main.ts"], {
    cwd: REPO,
    env: {
      HOME: home, PATH: `${stub}:${dirname(process.execPath)}:/usr/bin:/bin`,
      MUX_TEST_BROKER: "1", MUX_HOME: dir, MUX_STATE_DIR: state, MUX_SOCKETS_DIR: join(state, "sockets"),
      MUX_WEB_PORT: String(port), MUX_WEB_PUBLIC_URL: url, MUX_UPDATE_CHECK: "0", MUX_CURATOR_ENABLED: "0",
    },
    stdout: Bun.file(join(dir, "broker.log")), stderr: Bun.file(join(dir, "broker.err.log")),
  })
  for (let i = 0; ; i++) {
    const code = await fetch(`${url}/me`).then((r) => r.status).catch(() => 0)
    if (code === 401) break
    if (i > 240 || broker.exitCode !== null) throw new Error(`broker did not start (see ${dir}/broker*.log)`)
    await Bun.sleep(250)
  }
  const api = async (method: string, path: string, body?: unknown, headers: Record<string, string> = { authorization: `Bearer ${token}` }) => {
    const r = await fetch(url + path, { method, headers: { ...headers, "content-type": "application/json" }, body: body === undefined ? undefined : JSON.stringify(body) })
    const text = await r.text()
    let json: any; try { json = JSON.parse(text) } catch { json = text }
    return { status: r.status, json }
  }

  // The applet's server is up (it wrote its token).
  const tokenFile = join(appletDir, "data", "token.txt")
  for (let i = 0; !(existsSync(tokenFile) && readFileSync(tokenFile, "utf8")); i++) {
    if (i === 0) await api("GET", "/applets") // first scan
    if (i > 120) throw new Error("the applet's server never started")
    await Bun.sleep(250)
  }
  const appletToken = readFileSync(tokenFile, "utf8")
  step("the applet's server started with its token", /^[0-9a-f]{64}$/.test(appletToken))

  // A paired desktop's socket.
  const frames: any[] = []
  const ws = new WebSocket(`ws://127.0.0.1:${port}/ws`, { headers: { authorization: `Bearer ${token}` } } as any)
  ws.onmessage = (e) => { try { frames.push(JSON.parse(String(e.data))) } catch {} }
  await new Promise<void>((res, rej) => { ws.onopen = () => res(); ws.onerror = () => rej(new Error("ws failed")) })

  const asApplet = { "x-supermux-applet-token": appletToken }
  const sent = await api("POST", "/applet-api/notify", {
    title: "#164 waits", body: "ready to test", needsYou: true, path: "#card/164",
    actions: [{ action: "tested", args: { id: 164 } }, { action: "drop", args: { id: 164 } }],
  }, asApplet)
  step("notify with a path and two actions is taken", sent.status === 200, sent)
  for (let i = 0; i < 40 && !frames.some((f) => f.type === "applet_notice"); i++) await Bun.sleep(100)
  const notice = frames.find((f) => f.type === "applet_notice")
  step("the desktop's socket gets the notice with the applet's route", notice?.applet === "issues" && notice?.open === "/a/issues/#card/164" && notice?.title === "Issues" && notice?.text === "#164 waits: ready to test", notice)
  step("…and its buttons, titled by applet.json, the confirm one marked", JSON.stringify(notice?.actions) === JSON.stringify([
    { action: "tested", title: "Tested", args: { id: 164 } }, { action: "drop", title: "Drop", args: { id: 164 }, confirm: true }]), notice?.actions)

  const badPath = await api("POST", "/applet-api/notify", { title: "x", path: "/../mail/" }, asApplet)
  step("a path out of the applet is refused with the reason", badPath.status === 400 && /inside the applet/.test(badPath.json?.error), badPath)
  const badAction = await api("POST", "/applet-api/notify", { title: "x", actions: ["nope"] }, asApplet)
  step("an undeclared action is refused with the reason", badAction.status === 400 && /widget\.actions/.test(badAction.json?.error), badAction)
  const tooMany = await api("POST", "/applet-api/notify", { title: "x", actions: ["tested", "tested", "tested", "tested"] }, asApplet)
  step("a fourth button is refused", tooMany.status === 400, tooMany)

  // The "Tested" button, as Android, iOS, the web worker and the desktop send it.
  const ran = await api("POST", "/applets/issues/widget/actions/tested", { args: { id: 164 } })
  step("the button's action runs on the broker", ran.status === 200 && ran.json?.ok === true, ran)
  const calls = existsSync(join(appletDir, "data", "calls.jsonl"))
    ? readFileSync(join(appletDir, "data", "calls.jsonl"), "utf8").trim().split("\n").map((l) => JSON.parse(l)) : []
  step("…reaching the applet's server signed as a widget action, naming the device", calls.length === 1 && calls[0].method === "POST"
    && calls[0].path === "/api/issues/164/tested" && calls[0].via === "supermux:widget-action" && calls[0].actor === "device:e2e-desktop"
    && calls[0].body?.action === "tested", calls)

  // The page API: supermux.notify(title, body, {path, actions}) sends them.
  const js = await fetch(`${url}/a/issues/_supermux/api.js`, { headers: { authorization: `Bearer ${token}` } }).then((r) => r.text())
  step("the page API sends path and actions", js.includes("path: opts && opts.path") && js.includes("actions: opts && opts.actions"))

  ws.close()
} catch (err) {
  step("e2e ran", false, (err as Error).message)
} finally {
  await cleanup()
}
console.log(failed === 0 ? "\nall steps passed" : `\n${failed} step(s) failed`)
process.exit(failed === 0 ? 0 : 1)

// A stand-in for supermux-wa that speaks protocol 1 over stdio, for the broker-side tests. It keeps no state on disk.
// Behaviour is steered by FAKE_* env vars and by special ops:
//   op "crash"        exit(9) at once (the broker must restart it and re-open accounts)
//   op "emit"         write params.line verbatim as an event line
//   op "slow"         never answer (timeouts)
//   FAKE_PROTOCOL=2   answer hello with another protocol
//   FAKE_DIE_AT_START=1  exit before the ready line
export {}

const proto = Number(process.env.FAKE_PROTOCOL ?? 1)
if (process.env.FAKE_DIE_AT_START === "1") process.exit(7)
const out = (o: unknown) => process.stdout.write(JSON.stringify(o) + "\n")
const opened = new Map<string, { linked: boolean }>()
out({ event: "ready", data: { pid: process.pid } })
let buf = ""
for await (const chunk of Bun.stdin.stream()) {
  buf += new TextDecoder().decode(chunk)
  let i: number
  while ((i = buf.indexOf("\n")) >= 0) {
    const line = buf.slice(0, i); buf = buf.slice(i + 1)
    if (!line.trim()) continue
    const { id, op, params } = JSON.parse(line)
    const ok = (result: unknown) => out({ id, ok: true, result })
    const err = (code: string, message: string) => out({ id, ok: false, error: { code, message } })
    switch (op) {
      case "hello": ok({ protocol: proto, sidecar: "fake", whatsmeow: "v0.0.0-fake", wa_web: "2.3000.1", wa_web_state: "current", engine_age_days: 1 }); break
      case "open": {
        const linked = params.device_jid === "auto" && String(params.store).includes("linked")
        opened.set(params.account, { linked })
        out({ event: "status", data: { account: params.account, status: linked ? "connected" : "connecting" } })
        ok(linked ? { linked, device_jid: "15550000001:3@s.whatsapp.net" } : { linked })
        break
      }
      case "close": opened.delete(params.account); ok({}); break
      case "send":
        if (!opened.get(params.account)?.linked) { err("logged_out", "not linked"); break }
        ok({ ext_id: "3EB0FAKE" + (params.files?.length ?? 0), at: "2026-12-02T00:00:00Z" }); break
      case "media": {
        await Bun.write(params.dest, "fake-bytes")
        ok({ path: params.dest, mime: "image/jpeg" }); break
      }
      case "login":
        ok({})
        out({ event: "login", data: { account: params.account, step: "qr", qr: "2@fake", expires_at: "2026-12-02T00:01:00Z" } })
        break
      case "crash": process.exit(9)
      case "emit": out(params.line); ok({}); break
      case "slow": break
      case "ping": ok({ now: new Date().toISOString(), opened: [...opened.keys()] }); break
      default: err("unsupported", "unknown op: " + op)
    }
  }
}

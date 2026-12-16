// #184 Live e2e of WhatsApp (linked number) through a THROWAWAY broker: real sidecar, real router, real room CLI,
// real WhatsApp. It only ever writes in the linked number's own "Message yourself" chat.
//
//   cp <a linked session.db> /some/scratch/session.db     # a COPY: never run two programs on one session
//   MUX_TEST_SEED_AGENT=1 MUX_PEER_AUTH=log MUX_TEST_SKIP_WEB_BUILD=1 \
//   MUX_WA_SIDECAR_BIN=$PWD/build/wa-sidecar/out-native/bin/supermux-wa \
//   WA_E2E_STORE=/some/scratch/session.db WA_E2E_PHOTO=/path/to/a.png WA_REPO=$PWD \
//     sh scripts/test-broker.sh bun scripts/channels-whatsapp-e2e.ts
//
// MUX_PEER_AUTH=log: this driver runs the room CLI as the seeded Agent from outside that Agent's process tree.
const base = process.env.MUX_TEST_BASE_URL!, token = process.env.MUX_TEST_PAIR_TOKEN!, sid = process.env.MUX_TEST_SESSION_ID!
const store = process.env.WA_E2E_STORE!
const repo = process.env.WA_REPO!
const mask = (s: string) => s.replace(/\d{8,}/g, (m) => m.slice(0, 4) + "…" + m.slice(-2))
const H = { authorization: `Bearer ${token}`, "content-type": "application/json", origin: base }
async function api(method: string, path: string, body?: unknown) {
  const r = await fetch(base + path, { method, headers: H, body: body ? JSON.stringify(body) : undefined })
  const t = await r.text()
  let j: any; try { j = JSON.parse(t) } catch { j = t }
  console.log(`${method} ${path} -> ${r.status} ${mask(JSON.stringify(j)).slice(0, 400)}`)
  return { status: r.status, j }
}
function cli(...args: string[]) {
  const p = Bun.spawnSync(["bun", `${repo}/src/cli.ts`, ...args], { env: { ...process.env, MUX_SESSION_ID: sid }, cwd: repo })
  const out = (p.stdout.toString() + p.stderr.toString()).trim()
  console.log(`$ supermux ${args.join(" ")} -> exit ${p.exitCode} ${mask(out).slice(0, 500)}`)
  try { return { code: p.exitCode, j: JSON.parse(p.stdout.toString()) } } catch { return { code: p.exitCode, j: null } }
}
const step = (s: string) => console.log(`\n=== ${s}`)
const results: Record<string, boolean> = {}

step("services")
const snap0 = await api("GET", "/channels")
const wa = (snap0.j.services ?? []).find((s: any) => s.service === "whatsapp")
results.service_available = !!wa?.available

step("create account (adopt the linked session copy)")
const acc = await api("POST", "/channels/accounts", { service: "whatsapp", how: "linked_number", label: "Test number", own_identity: true, config: { store } })
const accountId = acc.j.account?.id
let status = ""
for (let i = 0; i < 60; i++) {
  const s = await fetch(base + "/channels", { headers: H }).then((r) => r.json()) as any
  status = s.accounts?.find((a: any) => a.id === accountId)?.status
  if (status === "connected") break
  await Bun.sleep(1000)
}
console.log("account status:", status)
results.connected = status === "connected"

step("room picker")
const chats = await api("GET", `/channels/accounts/${accountId}/chats`)
const self = (chats.j.chats ?? []).find((c: any) => c.name === "Message yourself")
results.chats = !!self

step("create room on the self-chat")
const room = await api("POST", "/channels/rooms", { account_id: accountId, chat_ref: self.chat_ref, kind: self.kind, people_count: 1, agent: sid, name: "WA e2e self", may: "send", looks: "mention" })
const roomId = room.j.room?.id
results.room = !!roomId

step("Agent sends (room send)")
const s1 = cli("room", "send", roomId, "[supermux e2e via broker] 1: the Agent says hello", "--json")
results.agent_send = s1.j?.status === "sent"
const m1 = s1.j?.message?.id ?? s1.j?.message
step("Agent replies to its own message")
const s2 = cli("room", "send", roomId, "[supermux e2e via broker] 2: a reply", "--reply", m1, "--json")
results.agent_reply = s2.j?.status === "sent"
const m2 = s2.j?.message?.id ?? s2.j?.message
await Bun.sleep(1500)
step("Agent edits 1")
const e1 = cli("room", "send", roomId, "[supermux e2e via broker] 1: the Agent says hello (edited)", "--edit", m1, "--json")
results.agent_edit = e1.code === 0
step("Agent reacts to 2")
const r1 = cli("room", "send", roomId, "--react", "👍", "--reply", m2, "--json")
results.agent_react = r1.code === 0
step("Agent sends a photo")
const f1 = cli("room", "send", roomId, "[supermux e2e via broker] 3: a photo", "--file", process.env.WA_E2E_PHOTO!, "--json")
results.agent_file = f1.j?.status === "sent"
step("Agent sends and deletes 4")
const s4 = cli("room", "send", roomId, "[supermux e2e via broker] 4: to be deleted", "--json")
const m4 = s4.j?.message?.id ?? s4.j?.message
await Bun.sleep(1500)
const d4 = cli("room", "send", roomId, "--delete", m4, "--json")
results.agent_delete = d4.code === 0
step("Owner composer send")
const o1 = await api("POST", `/channels/rooms/${roomId}/send`, { text: "[supermux e2e via broker] 5: the owner writes from the composer" })
results.owner_send = o1.status < 300
step("room read")
const rd = cli("room", "read", roomId, "--json")
results.room_read = (rd.j?.messages?.length ?? 0) >= 4
console.log("\nRESULTS", JSON.stringify(results))
if (Object.values(results).some((v) => !v)) process.exit(1)

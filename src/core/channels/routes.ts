// #79 Channels — the HTTP routes under /channels (api.ts has the shapes). Called by the web channel AFTER its auth
// gate, so every caller here is a paired device = the owner. Returns null for a path that isn't ours.
import type { ChannelsCore, CoreErrorCode, OpResult } from "./core"
import type { Actor } from "./types"

const STATUS: Partial<Record<CoreErrorCode, number>> = {
  usage: 400, ambiguous: 400, not_found: 404, owner_only: 403, not_an_agent: 400, read_only: 403, draft_closed: 409,
  account_logged_out: 409, window_closed: 422, unsupported: 422, too_large: 422, rate_limited: 429, service_error: 502, logged_out: 409,
}

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json" } })

function reply<T>(r: OpResult<T>, wrap?: (v: T) => unknown): Response {
  if (r.ok) return json(wrap ? wrap(r.value) : r.value)
  return json({ error: r.error, code: r.code, ...(r.hint ? { hint: r.hint } : {}), ...(r.retry_after_sec ? { retry_after_sec: r.retry_after_sec } : {}) }, STATUS[r.code] ?? 400)
}

async function body(req: Request): Promise<Record<string, any>> {
  const b = await req.json().catch(() => null)
  return b && typeof b === "object" && !Array.isArray(b) ? b : {}
}

export async function channelsRoute(core: ChannelsCore | undefined, req: Request, path: string, method: string, by: Actor): Promise<Response | null> {
  try { return await route(core, req, path, method, by) } catch (err) {
    return json({ error: (err as Error)?.message ?? String(err), code: "service_error" }, 500)
  }
}

async function route(core: ChannelsCore | undefined, req: Request, path: string, method: string, by: Actor): Promise<Response | null> {
  if (path !== "/channels" && !path.startsWith("/channels/")) return null
  if (!core) return json({ error: "Channels isn't running on this broker" }, 503)
  const url = new URL(req.url)
  const seg = path.split("/").filter(Boolean).slice(1) // platform-ok: url (the request path, after "/channels")
  const [a, id, b] = seg

  if (seg.length === 0 && method === "GET") return json(core.snapshot())

  if (a === "accounts") {
    if (!id && method === "POST") return reply(await core.createAccount(await body(req) as any, by), (account) => ({ account }))
    if (id && !b && method === "PATCH") return reply(await core.updateAccount(id, await body(req), by), (account) => ({ account }))
    if (id && !b && method === "DELETE") return reply(await core.deleteAccount(id, { deleteMessages: url.searchParams.get("delete_messages") === "1" }, by))
    if (id && b === "login" && method === "POST") {
      const bd = await body(req)
      const m = bd.method === "phone" ? { method: "phone" as const, phone: String(bd.phone ?? "") } : bd.method === "qr" ? { method: "qr" as const } : { method: "secrets" as const }
      if (m.method === "phone" && !/^\+?\d{6,16}$/.test(m.phone.replace(/[\s-]/g, ""))) return json({ error: "phone must be a full number with country code", code: "usage" }, 400)
      const r = await core.login(id, m)
      return r.ok ? json({ ok: true }, 202) : reply(r)
    }
    if (id && b === "chats" && method === "GET") return reply(await core.chats(id), (chats) => ({ chats }))
    if (id && b === "templates" && method === "GET") return reply(await core.templates(id))
    if (id && b === "setup" && method === "GET") return reply(await core.setupInfo(id))
  }

  if (a === "rooms") {
    if (!id && method === "POST") return reply(core.createRoom(await body(req) as any, by), (room) => ({ room }))
    if (id && !b && method === "PATCH") return reply(core.updateRoom(id, await body(req), by), (room) => ({ room }))
    if (id && !b && method === "DELETE") {
      if (url.searchParams.get("delete_messages") === "1") core.store.deleteRoomMessages(id)
      return reply(core.deleteRoom(id, by))
    }
    if (id && b === "messages" && method === "GET") {
      const limit = Number(url.searchParams.get("limit") ?? "50")
      return reply(core.messagesForOwner(id, {
        ...(url.searchParams.get("before") ? { before: url.searchParams.get("before")! } : {}),
        limit: Number.isFinite(limit) ? Math.max(1, Math.min(limit, 200)) : 50,
        agentOnly: url.searchParams.get("agent_only") === "1",
      }))
    }
    if (id && b === "send" && method === "POST") return reply(await core.ownerSend(id, await body(req), by))
    if (id && b === "summaries" && method === "GET") return reply(core.summaries(id))
  }

  if (a === "drafts" && id && method === "POST") {
    const bd = await body(req)
    if (b === "send") return reply(await core.draftSend(id, typeof bd.text === "string" ? bd.text : undefined, by))
    if (b === "drop") return reply(core.draftDrop(id, typeof bd.reason === "string" ? bd.reason : undefined, by))
  }

  if (a === "requests" && id && method === "POST") {
    const bd = await body(req)
    if (b === "approve") return reply(await core.requestApprove(id, typeof bd.agent === "string" ? bd.agent : undefined, by))
    if (b === "ignore") return reply(core.requestIgnore(id, by))
  }

  return json({ error: "not found", code: "not_found" }, 404)
}

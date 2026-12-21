package dev.supermux.host

import dev.supermux.proto.SessionInfo
import dev.supermux.proto.WorkspaceDto
import dev.supermux.workspace.chatSessionIds
import dev.supermux.ui.oklchToArgb
import dev.supermux.util.TimeAgo
import dev.supermux.util.timeAgo

/**
 * Pure, framework-free fleet-view model (spec §5) — the SINGLE source of truth every native client
 * reuses for the merged multi-host session list. Everything the list needs that ISN'T platform UI:
 * a per-host badge color slot, a compact badge label, an offline "last seen" time, the host
 * filter, and the fixed OKLCH dot palette. Kept in commonMain so Android (Compose) and iOS (SwiftUI)
 * render byte-identical badge colors from ONE algorithm — no per-platform reimplementation (spec D5).
 *
 * Colors are single-sourced too: [hostDotArgb] resolves a slot to a packed 0xAARRGGBB via the shared
 * [oklchToArgb], so a host's dot is the exact same color on every platform.
 */

/** Number of distinct badge colors the palette provides; [hostColorIndex] maps into `0 until` this. */
const val HOST_PALETTE_SIZE = 6

/**
 * One paired host as the fleet list renders it: identity + live reachability + a stable badge
 * color slot. [colorIndex]/[shortLabel] are derived so the same host always looks the same.
 */
data class HostView(
    val recordId: String,
    val hostId: String?,
    val displayName: String,
    val online: Boolean,
    val lastSeenAt: Long = 0L,
    /** It can't connect because this device has no valid token for it (#200): pair again, it is not asleep. */
    val needsPairing: Boolean = false,
) {
    /** Stable 0..[HOST_PALETTE_SIZE)-1 color slot — seeded by the durable hostId when known,
     *  else the recordId, so the dot color survives a hostId backfill. */
    val colorIndex: Int get() = hostColorIndex(hostId ?: recordId)

    /** Human-facing name with obsolete local-only prefixes removed. */
    val displayLabel: String get() = hostDisplayLabel(displayName)

    /** Compact label for the per-row badge (first word, capped) — the chip row uses the full name. */
    val shortLabel: String get() = hostShortLabel(displayName)
}

/**
 * Old desktop builds persisted names such as `This computer (Ahmet's MacBook)`; in a fleet every
 * host then appeared as the identical `This` badge. Preserve custom names, but unwrap that legacy
 * local-only prefix everywhere so existing installs become clear without a destructive migration.
 */
/** What an unnamed host is called in stored data and in [hostDisplayLabel]; the UI words it in the app's language. */
const val HOST_FALLBACK = "Host"

fun hostDisplayLabel(displayName: String): String {
    val trimmed = displayName.trim()
    val wrapped = Regex("^This\\s+(?:computer|host)\\s*\\((.+)\\)$", RegexOption.IGNORE_CASE)
        .matchEntire(trimmed)
        ?.groupValues
        ?.getOrNull(1)
        ?.trim()
        .orEmpty()
    if (wrapped.isNotEmpty()) return wrapped
    if (trimmed.equals("This computer", ignoreCase = true) ||
        trimmed.equals("This host", ignoreCase = true)
    ) return HOST_FALLBACK
    return trimmed.ifEmpty { HOST_FALLBACK }
}

fun isLegacyHostDisplayName(displayName: String): Boolean =
    hostDisplayLabel(displayName) != displayName.trim()

/**
 * Deterministic badge-color slot for [seed] (a hostId or recordId). FNV-1a over the chars so it
 * is stable across processes (unlike relying on any platform hashCode) and spreads similar
 * recordIds/UUIDs across the palette. Always in `0 until paletteSize`.
 */
fun hostColorIndex(seed: String, paletteSize: Int = HOST_PALETTE_SIZE): Int {
    if (seed.isEmpty() || paletteSize <= 1) return 0
    var h = -0x7ee3623b // 2166136261 (FNV offset basis) as a signed Int
    for (c in seed) {
        h = h xor c.code
        h *= 0x01000193 // FNV prime
    }
    return ((h % paletteSize) + paletteSize) % paletteSize
}

/** Compact badge text: the first whitespace-delimited token of the display name, capped at 14
 *  chars (the chip row shows the full name; the row badge must stay short). */
fun hostShortLabel(displayName: String): String {
    val label = hostDisplayLabel(displayName)
    val firstToken = label.split(Regex("\\s+")).firstOrNull().orEmpty()
    return firstToken.take(14).ifEmpty { HOST_FALLBACK }
}

/**
 * When an offline host was last seen, for its group header — null when it never was
 * ([lastSeenAt] is epoch-millis, 0 = never). Same buckets as the list's other "ago" times.
 */
fun lastSeenAgo(nowMs: Long, lastSeenAt: Long): TimeAgo? =
    if (lastSeenAt <= 0L) null else timeAgo(nowMs, lastSeenAt)

/**
 * The sessions visible under the current host [filter] (a recordId, or null = "All"). An unknown
 * filter (host forgotten while selected) falls back to All so the list never blanks out.
 */
fun filterSessions(
    sessions: List<SessionInfo>,
    sessionHost: Map<String, String>,
    filter: String?,
): List<SessionInfo> {
    if (filter == null) return sessions
    if (sessionHost.values.none { it == filter }) return sessions
    return sessions.filter { sessionHost[it.id] == filter }
}

// ── Fixed OKLCH dot palette (shared so Android + iOS paint the identical color per slot) ──────────
// Six fixed hues spread around the wheel; L/C tuned per theme for a legible small dot. Held FIXED
// across any dynamic/wallpaper color — a host's dot color is its identity.
// No red: the dot is a host's identity, and a red one reads as an error beside "Running" (#134, ADEMark). 110° took
// 22°'s slot, so a host there changes colour once.
private val HOST_HUES = doubleArrayOf(195.0, 300.0, 70.0, 110.0, 250.0, 150.0)

/** Hue (degrees) for a badge color slot — wraps into the palette. */
fun hostHueDegrees(colorIndex: Int): Double =
    HOST_HUES[((colorIndex % HOST_HUES.size) + HOST_HUES.size) % HOST_HUES.size]

/**
 * The fixed dot color for a host color slot as packed 0xAARRGGBB, theme-aware. L/C are tuned for a
 * legible small dot on each theme's surface (dark: brighter+less chroma; light: darker+more chroma).
 * Callers wrap the Int in their platform Color (Compose `Color(argb)` / SwiftUI via ARGB channels).
 */
fun hostDotArgb(colorIndex: Int, dark: Boolean): Int {
    val h = hostHueDegrees(colorIndex)
    return if (dark) oklchToArgb(0.74, 0.135, h) else oklchToArgb(0.55, 0.15, h)
}

/** A merged fleet session list plus the sessionId → owning-host recordId map that drives per-row
 *  badges and per-session routing. */
data class MergedSessions(
    val sessions: List<SessionInfo>,
    val sessionHost: Map<String, String>,
)

/**
 * Flatten the per-host session buckets into ONE merged list (in store [order], then any cached
 * bucket whose host is no longer in the store) plus the sessionId → recordId owner map. Session
 * ids are globally unique across hosts, so a duplicate id (should not happen) keeps its FIRST
 * owner in store order rather than double-rendering. Mirrors Android AppViewModel.rebuildSessions.
 */
fun mergeSessions(
    order: List<String>,
    sessionsByHost: Map<String, List<SessionInfo>>,
): MergedSessions {
    val ids = LinkedHashSet(order).apply { addAll(sessionsByHost.keys) }
    val flat = ArrayList<SessionInfo>()
    val owner = LinkedHashMap<String, String>()
    for (rid in ids) {
        sessionsByHost[rid]?.forEach { s ->
            if (owner[s.id] == null) {
                flat += s
                owner[s.id] = rid
            }
        }
    }
    return MergedSessions(flat, owner)
}

/** Derive the [HostView] list from the store's [hosts] (source of order + identity + lastSeenAt),
 *  the live [online] reachability map (recordId → connected) and the hosts whose broker [rejected] this device's token. */
fun hostViewsFrom(hosts: List<PairedHost>, online: Map<String, Boolean>, rejected: Set<String> = emptySet()): List<HostView> =
    hosts.map { h ->
        val up = online[h.recordId] == true
        HostView(
            recordId = h.recordId,
            hostId = h.hostId,
            displayName = h.displayName,
            online = up,
            lastSeenAt = h.lastSeenAt,
            needsPairing = !up && (h.needsPairing || h.recordId in rejected),
        )
    }

/**
 * A home-network address (#200): RFC 1918 or mDNS `.local`. It stops working when the phone leaves that Wi-Fi or the
 * router hands the computer another address, so a host known only by one is worth dialing through its relay. Loopback
 * (this computer's own broker), Tailscale's 100.64/10 and public names go wherever the phone goes, so they are not.
 */
fun isPrivateLanUrl(url: String?): Boolean {
    val host = url?.substringAfter("://", "")?.substringBefore('/')?.substringBefore('?')
        ?.substringAfterLast('@')?.substringBeforeLast(':')?.lowercase().orEmpty()
    if (host.isEmpty()) return false
    if (host.endsWith(".local")) return true
    val o = host.split('.').map { it.toIntOrNull() ?: return false }
    if (o.size != 4) return false
    return o[0] == 10 || (o[0] == 192 && o[1] == 168) || (o[0] == 172 && o[1] in 16..31)
}

/** Workspace that currently hosts [sessionId] as a chat view, if any. Pure; shared by the
 *  fleet routing (`FleetStore.workspaceForSession`) and by any screen holding a workspace list. */
fun workspaceForSession(workspaces: List<WorkspaceDto>, sessionId: String): WorkspaceDto? =
    workspaces.firstOrNull { w ->
        w.status != "archived" && w.chatSessionIds().contains(sessionId)
    }

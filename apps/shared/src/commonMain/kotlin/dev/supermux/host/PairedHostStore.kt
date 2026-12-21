package dev.supermux.host

/** Pure multi-host list logic. `newId` supplies recordIds (platform RNG in prod,
 *  fixed in tests). Persists through HostPersistence after every mutation. */
class PairedHostStore(
    private val persistence: HostPersistence,
    private val newId: () -> String,
) {
    private val hosts: MutableList<PairedHost> = persistence.loadAll().toMutableList()

    /**
     * Whether any host was stored when this store was loaded, i.e. before this launch did anything. A first install pairs
     * "This computer" during its very first launch (the desktop host wizard), so [list] being non-empty can't tell an
     * install from an update; this can (What's new, #90).
     */
    val hadHostsAtStart: Boolean = hosts.isNotEmpty()

    fun list(): List<PairedHost> = hosts.toList()

    fun add(displayName: String, token: String, relayUrl: String? = null,
            directUrl: String? = null, hostId: String? = null,
            platform: String? = null, version: String? = null,
            ambientAuth: Boolean = false): PairedHost {
        val h = PairedHost(recordId = newId(), hostId = hostId, displayName = displayName,
            token = token, relayUrl = relayUrl, directUrl = directUrl, platform = platform, version = version,
            ambientAuth = ambientAuth)
        hosts.add(h); flush(); return h
    }

    /** Add a host, or — if a record with this non-blank [hostId] already exists — update THAT record
     *  in place (fresh token + URLs + platform/version) and return it, so re-adding a host already in
     *  the fleet never creates a duplicate. A rename the user made is preserved (the existing display
     *  name wins unless it was blank or the unnamed fallback). With a blank/null [hostId] the same [relayUrl]
     *  still finds the record (#200); otherwise it adds (can't be deduped yet).
     *  Deliberately takes no `ambientAuth`: this is the token-pairing path, and a merge preserves
     *  whatever flag the existing record already carries. */
    fun addOrUpdate(displayName: String, token: String, relayUrl: String? = null,
                    directUrl: String? = null, hostId: String? = null,
                    platform: String? = null, version: String? = null): PairedHost {
        // The same relay is the same computer (#200): a record that lost its token updates in place, no stale twin.
        val idx = (if (hostId.isNullOrBlank()) -1 else hosts.indexOfFirst { it.hostId == hostId })
            .takeIf { it >= 0 }
            ?: relayUrl?.takeIf { it.isNotBlank() }?.let { r -> hosts.indexOfFirst { sameUrl(it.relayUrl, r) } }
            ?: -1
        if (idx < 0) return add(displayName, token, relayUrl, directUrl, hostId, platform, version)
        val prev = hosts[idx]
        val merged = prev.copy(
            token = token,
            relayUrl = relayUrl ?: prev.relayUrl,
            directUrl = directUrl ?: prev.directUrl,
            platform = platform ?: prev.platform,
            version = version ?: prev.version,
            hostId = prev.hostId ?: hostId?.takeIf { it.isNotBlank() },
            displayName = if (prev.displayName.isBlank() || isLegacyHostDisplayName(prev.displayName) ||
                hostDisplayLabel(prev.displayName) == HOST_FALLBACK) {
                hostDisplayLabel(displayName)
            } else {
                prev.displayName
            },
        )
        hosts[idx] = merged; flush(); return merged
    }

    /** One-time seed of the pre-multi-host (token, baseUrl). No-op if any host exists. */
    fun migrateFromSingleHost(token: String, baseUrl: String) {
        if (hosts.isNotEmpty()) return
        val isRelay = baseUrl.contains(".relay.")
        hosts.add(PairedHost(recordId = newId(), displayName = "This host", token = token,
            relayUrl = if (isRelay) baseUrl else null, directUrl = if (isRelay) null else baseUrl))
        flush()
    }

    /**
     * The pairing the first-run screen saved (#200), offered to the fleet on every launch. A record on the same address
     * with NO token takes it: that is a phone whose secure store was reset and was paired again. With no record on that
     * address and no host able to dial at all, it becomes a host of its own. A record that has a token keeps it (the
     * legacy one may be older), and a host the user forgot is not brought back while another one works.
     */
    fun adoptLegacyPairing(token: String, baseUrl: String): Boolean {
        if (token.isBlank() || baseUrl.isBlank()) return false
        val at = hosts.indexOfFirst { sameUrl(it.relayUrl, baseUrl) || sameUrl(it.directUrl, baseUrl) }
        if (at >= 0) {
            if (!hosts[at].needsPairing) return false
            hosts[at] = hosts[at].copy(token = token)
            flush()
            return true
        }
        if (hosts.any { !it.needsPairing }) return false
        val isRelay = baseUrl.contains(".relay.")
        hosts.add(PairedHost(recordId = newId(), displayName = "This host", token = token,
            relayUrl = if (isRelay) baseUrl else null, directUrl = if (isRelay) null else baseUrl))
        flush()
        return true
    }

    /** A record known only by its direct address learns its relay (#200), from GET /me. False when nothing changed. */
    fun learnRelayUrl(recordId: String, relayUrl: String): Boolean {
        val i = hosts.indexOfFirst { it.recordId == recordId }
        if (i < 0 || relayUrl.isBlank() || !hosts[i].relayUrl.isNullOrBlank()) return false
        // platform-ok: a URL
        hosts[i] = hosts[i].copy(relayUrl = relayUrl.trimEnd('/'))
        flush()
        return true
    }

    private fun sameUrl(a: String?, b: String?): Boolean {
        // platform-ok: a URL
        fun norm(u: String) = u.trim().trimEnd('/').lowercase().replaceFirst("wss://", "https://").replaceFirst("ws://", "http://")
        return !a.isNullOrBlank() && !b.isNullOrBlank() && norm(a) == norm(b)
    }

    /** Learn a record's hostId from GET /host; merge if another record already has it. */
    fun backfillHostId(recordId: String, hostId: String) {
        backfillHostIdentity(recordId, hostId, "")
    }

    /** Learn durable identity and replace only legacy auto-generated names, never user renames. */
    fun backfillHostIdentity(recordId: String, hostId: String, displayName: String) {
        val idx = hosts.indexOfFirst { it.recordId == recordId }
        if (idx < 0) return
        val dupe = hosts.indexOfFirst { it.hostId == hostId && it.recordId != recordId }
        if (dupe >= 0) {
            // Same host reached two ways — collapse to one record at the earliest
            // position. Keep the backfilled record (the one the user has been
            // using): its display name and token, only falling back to the
            // duplicate's name if the user never set one.
            val keepAt = minOf(idx, dupe)
            val merged = hosts[idx].copy(
                hostId = hostId,
                displayName = resolvedIdentityName(hosts[idx].displayName, displayName)
                    .ifBlank { hosts[dupe].displayName },
            )
            hosts[keepAt] = merged
            hosts.removeAt(maxOf(idx, dupe))
        } else {
            hosts[idx] = hosts[idx].copy(
                hostId = hostId,
                displayName = resolvedIdentityName(hosts[idx].displayName, displayName),
            )
        }
        flush()
    }

    private fun resolvedIdentityName(current: String, identity: String): String {
        if (!isLegacyHostDisplayName(current) && current.isNotBlank()) return current
        val unwrappedCurrent = hostDisplayLabel(current)
        return when {
            unwrappedCurrent != "Host" -> unwrappedCurrent
            identity.isNotBlank() -> hostDisplayLabel(identity)
            else -> unwrappedCurrent
        }
    }

    /** Convert a record to ambient credentials: blank token, [PairedHost.ambientAuth] set. The web
     *  host calls this to repair records written before the flag existed, which carried a sentinel
     *  token that `sync` would otherwise keep spending against the broker's brute-force budget. */
    fun markAmbient(recordId: String) = mutate(recordId) { it.copy(token = "", ambientAuth = true) }

    fun rename(recordId: String, name: String) = mutate(recordId) { it.copy(displayName = name) }
    fun updateSeen(recordId: String, at: Long) = mutate(recordId) { it.copy(lastSeenAt = at) }
    fun remove(recordId: String) { hosts.removeAll { it.recordId == recordId }; flush() }

    private fun mutate(recordId: String, f: (PairedHost) -> PairedHost) {
        val i = hosts.indexOfFirst { it.recordId == recordId }; if (i < 0) return
        hosts[i] = f(hosts[i]); flush()
    }
    private fun flush() = persistence.saveAll(hosts)
}

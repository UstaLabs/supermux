package dev.supermux.android.host

import android.content.Context
import android.util.Log
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.supermux.auth.DeviceSecrets
import dev.supermux.host.HostMetaCodec
import dev.supermux.host.HostPersistence
import dev.supermux.host.PairedHost
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/**
 * Android [HostPersistence] (spec §3.2). The multi-host fleet is stored SPLIT:
 *
 *  - **Metadata** (recordId, hostId, displayName, direct/relay URLs, platform, version,
 *    lastSeenAt) → a single JSON string in a Jetpack **DataStore** (`host_registry`), i.e.
 *    ordinary app storage, mirroring how the app already persists drafts/launcher prefs.
 *  - **Tokens** → [DeviceSecrets] (Keystore AES-GCM, #200), **one entry per recordId** keyed
 *    `host_token:<recordId>`. Deliberately NOT one encrypted blob for the whole fleet: a single
 *    undecryptable/lost token must cost at most one host (re-pair), never wipe the list.
 *
 * The [dev.supermux.host.PairedHostStore] list logic sits on top of this and is platform-agnostic
 * — this class only moves bytes.
 */
class AndroidHostPersistence(context: Context) : HostPersistence {
    private val appContext = context.applicationContext
    private val tokens = HostTokenStore(appContext)
    private val metaKey = stringPreferencesKey(META_KEY)

    /**
     * The registry could not be read this launch (#200). It is then NOT empty, only unknown: the store runs on an empty
     * list, but nothing is written back, so the next launch still finds the hosts and their tokens. Before this a failed
     * read looked like "no hosts", the legacy migration re-seeded one unnamed host over the real list, and the save that
     * followed pruned every other host's token.
     */
    @Volatile private var unreadable = false

    override fun loadAll(): List<PairedHost> {
        var failure: Throwable? = null
        repeat(READ_ATTEMPTS) {
            val read = runCatching { runBlocking { appContext.hostRegistryDataStore.data.first()[metaKey] } }
            read.onSuccess { metaJson ->
                unreadable = false
                return HostMetaCodec.decode(metaJson) { tokens.get(it) }
            }
            failure = read.exceptionOrNull()
        }
        Log.e(TAG, "host registry unreadable; keeping it untouched this launch", failure)
        unreadable = true
        return emptyList()
    }

    override fun saveAll(hosts: List<PairedHost>) {
        if (unreadable) {
            Log.w(TAG, "host registry was unreadable at launch; not overwriting it")
            return
        }
        // Tokens first, metadata second: metadata is the source of truth on load, so a crash
        // between the two writes leaves at worst an orphan token (pruned next save) — never a
        // host that exists in metadata with no token.
        val liveIds = hosts.map { it.recordId }.toSet()
        (tokens.recordIds() - liveIds).forEach { tokens.remove(it) }   // best-effort local revoke on forget
        hosts.forEach { tokens.put(it.recordId, it.token) }
        val metaJson = HostMetaCodec.encodeMeta(hosts)
        runCatching {
            runBlocking { appContext.hostRegistryDataStore.edit { it[metaKey] = metaJson } }
        }.onFailure { Log.w(TAG, "host metadata save failed", it) }
    }

    private companion object {
        const val TAG = "SupermuxHostStore"
        const val META_KEY = "hosts"
        const val READ_ATTEMPTS = 3
    }
}

/** App-scoped DataStore holding the host-registry metadata JSON (tokens live in the secure store). */
private val Context.hostRegistryDataStore by preferencesDataStore(name = "host_registry")

/**
 * One token per host in [DeviceSecrets] (#200), keyed `host_token:<recordId>`. A token that can't be decrypted reads as
 * absent, so THAT host shows "pair again" while every other host keeps working; its ciphertext is kept in case the
 * Keystore recovers. Nothing here ever deletes the whole store.
 */
internal class HostTokenStore(context: Context) {
    private val secrets = DeviceSecrets.get(context.applicationContext)

    fun get(recordId: String): String? = secrets.get(key(recordId))
    fun put(recordId: String, token: String) {
        if (token.isBlank()) return
        if (secrets.get(key(recordId)) != token) secrets.put(key(recordId), token)
    }
    fun remove(recordId: String) = secrets.remove(key(recordId))

    /** recordIds that currently have a stored token (used to prune orphans on save). */
    fun recordIds(): Set<String> =
        secrets.names().asSequence()
            .filter { it.startsWith(PREFIX) }
            .map { it.removePrefix(PREFIX) }
            .toSet()

    private fun key(recordId: String) = "$PREFIX$recordId"

    private companion object {
        const val PREFIX = "host_token:"
    }
}

package dev.supermux.auth

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.io.encoding.Base64

/**
 * Encrypts one secret with the key of key generation [gen]. On Android the key lives in the Keystore; tests use a fake.
 * Every call may throw: the caller decides what a failure means.
 */
interface SecretCipher {
    /** Seal [plain] under [gen]'s key → (iv, ciphertext). [mayCreateKey]: the key is new and may be made now. */
    fun seal(gen: Int, plain: ByteArray, mayCreateKey: Boolean): Pair<ByteArray, ByteArray>

    /** Open what [seal] made. Never creates a key: a missing one is a failure, never a reason to make another. */
    fun open(gen: Int, iv: ByteArray, ciphertext: ByteArray): ByteArray
}

/** Where the sealed document lives. [write] must be atomic (all of the new text or all of the old). */
interface SecretFile {
    fun read(): String?
    fun write(text: String)

    /** Move an unparseable file aside instead of writing over it, so nothing in it is destroyed. */
    fun preserveCorrupt()
}

/**
 * The device's secrets (#200): pairing tokens and the like, each sealed on its own with AES-GCM under a Keystore key,
 * in one versioned file written atomically. It replaces EncryptedSharedPreferences, whose answer to a Keystore hiccup
 * (common on Xiaomi phones) was a reset that deleted every pairing at once.
 *
 * What it promises instead:
 *  - A secret that cannot be opened reads as absent but is KEPT: if the Keystore comes back, so does the secret. Only
 *    that one entry is lost to the caller, so only that host has to be paired again.
 *  - A key that seems missing is never re-created under the same name (that would make the old ciphertexts garbage for
 *    good). When the current key cannot seal, a new key GENERATION is started and older entries keep theirs.
 *  - An unparseable file is moved aside, never overwritten.
 *  - A secret that cannot be sealed at all is still held in memory for this process, so a pairing works until the app
 *    restarts instead of failing on the spot.
 */
class RecoveringSecretStore(
    private val file: SecretFile,
    private val cipher: SecretCipher,
    private val attempts: Int = 2,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) {
    @Serializable
    internal data class Entry(val gen: Int, val iv: String, val ct: String)

    @Serializable
    internal data class Doc(
        val v: Int = VERSION,
        /** The generation new secrets are sealed under. */
        val gen: Int = 1,
        /** Generations whose key this store made (so a "missing" one is a failure, not a blank slate). */
        val keys: Set<Int> = emptySet(),
        val entries: Map<String, Entry> = emptyMap(),
        /** The one-time copy from the old EncryptedSharedPreferences file is done. */
        val migrated: Boolean = false,
    )

    private val lock = SynchronizedObject()
    /** False when the file could not be READ (not merely absent): then nothing is written over it this run. */
    private var writable = true
    private var doc: Doc = load()
    private val memoryOnly = HashMap<String, String>()
    private val opened = HashMap<String, String>()

    val migrated: Boolean get() = synchronized(lock) { doc.migrated }

    fun get(name: String): String? = synchronized(lock) { getLocked(name) }

    private fun getLocked(name: String): String? {
        memoryOnly[name]?.let { return it }
        opened[name]?.let { return it }
        val e = doc.entries[name] ?: return null
        val plain = retry("open $name") {
            cipher.open(e.gen, Base64.decode(e.iv), Base64.decode(e.ct)).decodeToString()
        } ?: return null
        opened[name] = plain
        return plain
    }

    /** Names stored that cannot be opened right now (kept, not deleted). */
    fun unreadable(): Set<String> = synchronized(lock) {
        doc.entries.keys.filter { it !in memoryOnly && getLocked(it) == null }.toSet()
    }

    fun names(): Set<String> = synchronized(lock) { doc.entries.keys + memoryOnly.keys }

    /** True when [value] is on disk; false when it could only be kept in memory for this process. */
    fun put(name: String, value: String): Boolean = synchronized(lock) {
        opened.remove(name)
        memoryOnly.remove(name)
        val plain = value.encodeToByteArray()
        val sealed = sealUnder(doc.gen, plain) ?: run {
            // The current key won't seal: start a new generation. Entries under the old one keep their key.
            val next = (doc.keys + doc.gen).max() + 1
            log("secret store: key generation ${doc.gen} unusable, starting generation $next", null)
            sealUnder(next, plain)?.also { doc = doc.copy(gen = next) }
        }
        if (sealed == null) {
            log("secret store: could not seal $name; kept in memory for this run only", null)
            memoryOnly[name] = value
            return false
        }
        val (gen, iv, ct) = sealed
        doc = doc.copy(
            keys = doc.keys + gen,
            entries = doc.entries + (name to Entry(gen, Base64.encode(iv), Base64.encode(ct))),
        )
        opened[name] = value
        save()
    }

    fun remove(name: String) = synchronized(lock) {
        memoryOnly.remove(name)
        opened.remove(name)
        if (name in doc.entries) {
            doc = doc.copy(entries = doc.entries - name)
            save()
        }
    }

    /**
     * Copy the old store's [old] values in, once (#200 migration). Null [old] means the old store could not be read
     * now: nothing is marked, so the next launch tries again. A value already here wins (it is newer).
     * True when the copy is complete and the old store may be deleted.
     */
    fun migrateFrom(old: Map<String, String>?): Boolean = synchronized(lock) {
        if (doc.migrated) return true
        if (old == null) return false
        var all = true
        for ((k, v) in old) if (k !in doc.entries && k !in memoryOnly) all = put(k, v) && all
        if (!all) return false
        doc = doc.copy(migrated = true)
        save()
    }

    private fun sealUnder(gen: Int, plain: ByteArray): Triple<Int, ByteArray, ByteArray>? =
        retry("seal gen $gen") {
            val (iv, ct) = cipher.seal(gen, plain, mayCreateKey = gen !in doc.keys)
            Triple(gen, iv, ct)
        }

    private inline fun <T> retry(what: String, op: () -> T): T? {
        var last: Throwable? = null
        repeat(attempts) {
            try {
                return op()
            } catch (t: Throwable) {
                last = t
            }
        }
        log("secret store: $what failed", last)
        return null
    }

    private fun save(): Boolean = if (!writable) {
        log("secret store: the file was unreadable at start; not writing over it", null)
        false
    } else try {
        file.write(json.encodeToString(Doc.serializer(), doc))
        true
    } catch (t: Throwable) {
        log("secret store: write failed", t)
        false
    }

    private fun load(): Doc {
        val text = try {
            file.read()
        } catch (t: Throwable) {
            log("secret store: read failed; leaving the file untouched this run", t)
            writable = false
            null
        } ?: return Doc()
        return try {
            json.decodeFromString(Doc.serializer(), text)
        } catch (t: Throwable) {
            log("secret store: unparseable, moved aside", t)
            runCatching { file.preserveCorrupt() }
            Doc()
        }
    }

    companion object {
        const val VERSION = 1
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}

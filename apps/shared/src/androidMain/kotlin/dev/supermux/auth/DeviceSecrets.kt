package dev.supermux.auth

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.io.File
import java.io.FileNotFoundException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The device's one secret store on Android (#200): pairing tokens for every host plus the first-run pairing, in
 * `files/device_secrets.json`, each sealed with AES-256-GCM under a non-exportable Android Keystore key. See
 * [RecoveringSecretStore] for what it promises when the Keystore misbehaves, which on Xiaomi phones it does.
 *
 * It replaces the `supermux_secure` EncryptedSharedPreferences file (deprecated by AndroidX, and reset wholesale on any
 * Keystore error). That file is copied in once and deleted only after the copy is on disk; if it can't be opened now,
 * it is left alone and the next launch tries again.
 */
object DeviceSecrets {
    private const val TAG = "SupermuxSecrets"
    private const val FILE = "device_secrets.json"
    private const val OLD_PREFS = "supermux_secure"

    @Volatile private var instance: RecoveringSecretStore? = null

    fun get(context: Context): RecoveringSecretStore =
        instance ?: synchronized(this) {
            instance ?: open(context.applicationContext).also { instance = it }
        }

    private fun open(ctx: Context): RecoveringSecretStore {
        val store = RecoveringSecretStore(
            file = AtomicSecretFile(File(ctx.filesDir, FILE)),
            cipher = KeystoreSecretCipher(),
            log = { msg, t -> Log.w(TAG, msg, t) },
        )
        migrateOldPrefs(ctx, store)
        return store
    }

    private fun migrateOldPrefs(ctx: Context, store: RecoveringSecretStore) {
        if (store.migrated) return
        val oldFile = File(ctx.filesDir.parentFile, "shared_prefs/$OLD_PREFS.xml")
        val old: Map<String, String>? = if (!oldFile.exists()) {
            emptyMap()
        } else {
            readOldPrefs(ctx)
        }
        if (store.migrateFrom(old) && oldFile.exists()) {
            Log.i(TAG, "moved ${old?.size ?: 0} secret(s) out of $OLD_PREFS")
            ctx.deleteSharedPreferences(OLD_PREFS)
        }
    }

    /** The old file's strings, or null when it can't be opened now (it is NEVER deleted on failure). */
    private fun readOldPrefs(ctx: Context): Map<String, String>? {
        repeat(2) { attempt ->
            try {
                val prefs = EncryptedSharedPreferences.create(
                    ctx, OLD_PREFS,
                    MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
                )
                val out = HashMap<String, String>()
                for ((k, v) in prefs.all) if (v is String) out[k] = v
                return out
            } catch (e: Exception) {
                Log.w(TAG, "old $OLD_PREFS unreadable (attempt ${attempt + 1}); kept for next launch", e)
            }
        }
        return null
    }
}

/** AES-256-GCM under one Android Keystore key per generation (`supermux_device_secrets_<gen>`). */
internal class KeystoreSecretCipher : SecretCipher {
    private fun keyStore() = KeyStore.getInstance(PROVIDER).apply { load(null) }
    private fun alias(gen: Int) = "supermux_device_secrets_$gen"

    private fun key(gen: Int, create: Boolean): SecretKey {
        (keyStore().getKey(alias(gen), null) as? SecretKey)?.let { return it }
        check(create) { "Keystore has no key for generation $gen" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
            init(
                KeyGenParameterSpec.Builder(alias(gen), KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }
    }

    override fun seal(gen: Int, plain: ByteArray, mayCreateKey: Boolean): Pair<ByteArray, ByteArray> {
        val c = Cipher.getInstance(TRANSFORMATION)
        c.init(Cipher.ENCRYPT_MODE, key(gen, mayCreateKey))
        return c.iv to c.doFinal(plain)
    }

    override fun open(gen: Int, iv: ByteArray, ciphertext: ByteArray): ByteArray {
        val c = Cipher.getInstance(TRANSFORMATION)
        c.init(Cipher.DECRYPT_MODE, key(gen, create = false), GCMParameterSpec(128, iv))
        return c.doFinal(ciphertext)
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}

/** [AtomicFile]: a write lands whole or not at all, even if the process is killed mid-write. */
internal class AtomicSecretFile(private val path: File) : SecretFile {
    private val atomic = AtomicFile(path)

    override fun read(): String? = try {
        atomic.readFully().decodeToString()
    } catch (_: FileNotFoundException) {
        null
    }

    override fun write(text: String) {
        val out = atomic.startWrite()
        try {
            out.write(text.encodeToByteArray())
            atomic.finishWrite(out)
        } catch (t: Throwable) {
            atomic.failWrite(out)
            throw t
        }
    }

    override fun preserveCorrupt() {
        if (path.exists()) path.renameTo(File(path.parentFile, "${path.name}.corrupt-${System.currentTimeMillis()}"))
    }
}

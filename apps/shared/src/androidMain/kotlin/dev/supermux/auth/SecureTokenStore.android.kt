package dev.supermux.auth

import android.content.Context

// The app calls SecureTokenStoreContext.init(applicationContext) once in onCreate.
object SecureTokenStoreContext {
    @Volatile var appContext: Context? = null
    fun init(ctx: Context) { appContext = ctx.applicationContext }
}

/**
 * The first-run pairing (token + broker base URL), kept in [DeviceSecrets] (#200). It used to be its own
 * EncryptedSharedPreferences file, reset — with every host's token in it — on any Keystore error.
 */
actual class SecureTokenStore actual constructor() {
    private val secrets by lazy {
        DeviceSecrets.get(
            requireNotNull(SecureTokenStoreContext.appContext) {
                "SecureTokenStoreContext.init(context) must be called before use"
            },
        )
    }

    actual fun save(token: String) { secrets.put(TOKEN, token) }
    actual fun load(): String? = secrets.get(TOKEN)
    actual fun clear() { secrets.remove(TOKEN); secrets.remove(BASE_URL) }
    actual fun saveBaseUrl(url: String) { secrets.put(BASE_URL, url) }
    actual fun loadBaseUrl(): String? = secrets.get(BASE_URL)

    private companion object {
        const val TOKEN = "token"
        const val BASE_URL = "base_url"
    }
}

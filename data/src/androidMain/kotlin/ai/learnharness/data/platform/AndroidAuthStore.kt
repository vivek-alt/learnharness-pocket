package ai.learnharness.data.platform

import android.content.Context
import android.content.SharedPreferences
import ai.learnharness.core.ports.AuthStore
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Android BYOK key store: an EncryptedSharedPreferences map whose master key
 * lives in the Android Keystore. Values are opaque strings (the same flat
 * {VAR: value} map as desktop auth.json); unknown vars ride along untouched.
 *
 * Reads never throw (a keystore/prefs failure degrades to "no keys yet", the
 * port's documented state). Writes COMMIT and throw when the platform refuses
 * — silently dropping a key the user just entered is worse than surfacing it.
 *
 * This is a deliberate platform deviation from the JSON-file AuthStore: no
 * plaintext API keys at rest on Android.
 */
class AndroidAuthStore(context: Context) : AuthStore {
    private val appContext = context.applicationContext

    private val prefs: SharedPreferences by lazy {
        val masterKey = MasterKey.Builder(appContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            appContext,
            PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    override fun authVars(): Map<String, String> = try {
        prefs.all.mapNotNull { (name, value) ->
            (value as? String)?.let { name to it }
        }.toMap()
    } catch (_: Exception) {
        emptyMap()
    }

    override fun setAuthVar(name: String, value: String) {
        val written = prefs.edit().putString(name, value).commit()
        if (!written) throw IllegalStateException("Could not persist the credential")
    }

    override fun deleteAuthVar(name: String) {
        if (!prefs.contains(name)) return // absent = silent success
        val written = prefs.edit().remove(name).commit()
        if (!written) throw IllegalStateException("Could not remove the credential")
    }

    private companion object {
        const val PREFS_NAME = "learnharness_auth"
    }
}

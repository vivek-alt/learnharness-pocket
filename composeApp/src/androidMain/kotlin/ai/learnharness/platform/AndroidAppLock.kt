package ai.learnharness.platform

import android.app.KeyguardManager
import android.content.Context
import android.content.DialogInterface
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import ai.learnharness.AppLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Biometric app lock: a preference-backed gate shown before app content,
 * authenticated with the platform BiometricPrompt and an AndroidKeyStore key
 * that requires user authentication for every use.
 *
 * Hardware/enrollment gaps fail open (the app is usable rather than trapped);
 * the Settings switch is disabled when [available] is false. The preference is
 * stored in a private SharedPreferences file — this is a UI gate, not a secret.
 *
 * NOTE: androidx.biometric.BiometricPrompt requires a FragmentActivity, while
 * the Compose host is a ComponentActivity. The platform BiometricPrompt is the
 * equivalent API and works directly on this activity (API 28+).
 */
class AndroidAppLock(private val activity: ComponentActivity) : AppLock {
    private val prefs: SharedPreferences =
        activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _enabled = MutableStateFlow(prefs.getBoolean(KEY_ENABLED, false))
    override val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _unlocked = MutableStateFlow(!prefs.getBoolean(KEY_ENABLED, false) || !available)
    override val unlocked: StateFlow<Boolean> = _unlocked.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    override val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private var prompting = false

    override val available: Boolean
        get() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
            val keyguard = activity.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            if (keyguard?.isDeviceSecure != true) return false
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val manager = activity.getSystemService(Context.BIOMETRIC_SERVICE) as? BiometricManager
                manager?.canAuthenticate() == BiometricManager.BIOMETRIC_SUCCESS
            } else {
                // API 28: BiometricManager does not exist; the fingerprint/face
                // feature flags are the honest pre-Q check.
                val pm = activity.packageManager
                pm.hasSystemFeature(PackageManager.FEATURE_FINGERPRINT) ||
                    pm.hasSystemFeature("android.hardware.biometrics.face") ||
                    pm.hasSystemFeature("android.hardware.biometrics.iris")
            }
        }

    override fun setEnabled(enabled: Boolean) {
        val canEnable = enabled && available
        prefs.edit().putBoolean(KEY_ENABLED, canEnable).apply()
        _enabled.value = canEnable
        if (canEnable) {
            // The current session stays open; the gate latches on next stop.
            _unlocked.value = true
            _lastError.value = null
        } else {
            _unlocked.value = true
            _lastError.value = if (enabled) {
                "Biometric unlock isn't available on this device — no secure lock screen or enrolled biometric."
            } else {
                null
            }
        }
    }

    override fun requestUnlock() {
        if (!_enabled.value) {
            _unlocked.value = true
            return
        }
        if (!available) {
            // Fail open: never trap the learner behind unavailable hardware.
            _unlocked.value = true
            _lastError.value = "Biometric unlock isn't available on this device."
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            _unlocked.value = true
            return
        }
        if (prompting) return
        showPrompt(createCipher())
    }

    /** Called from the activity's onStop: re-latch the gate when backgrounded. */
    fun onActivityStopped() {
        if (_enabled.value && available && !prompting) {
            _unlocked.value = false
        }
    }

    private fun showPrompt(cipher: Cipher?) {
        prompting = true
        val executor = ContextCompat.getMainExecutor(activity)
        val callback = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                prompting = false
                // With a CryptoObject the Keystore key must actually release:
                // doFinal is the proof the biometric gate opened the key.
                val keyUsable = if (cipher != null) {
                    try {
                        result.cryptoObject?.cipher?.doFinal(CHALLENGE)
                        true
                    } catch (_: Exception) {
                        false
                    }
                } else {
                    // Fallback prompt (no Keystore cipher): biometric-only gate.
                    true
                }
                if (keyUsable) {
                    _unlocked.value = true
                    _lastError.value = null
                } else {
                    _lastError.value = "Authentication succeeded but the encryption key was unusable. Try again."
                }
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                prompting = false
                _lastError.value = errString.toString()
            }
        }

        try {
            val prompt = BiometricPrompt.Builder(activity)
                .setTitle("Unlock LearnHarness")
                .setSubtitle("Confirm your fingerprint or face to open your lessons")
                .setNegativeButton("Cancel", executor, DialogInterface.OnClickListener { _, _ ->
                    prompting = false
                })
                .build()
            val cancellation = CancellationSignal()
            if (cipher != null) {
                prompt.authenticate(BiometricPrompt.CryptoObject(cipher), cancellation, executor, callback)
            } else {
                prompt.authenticate(cancellation, executor, callback)
            }
        } catch (err: Exception) {
            prompting = false
            _lastError.value = "Biometric prompt unavailable: ${err.message ?: "unknown error"}"
        }
    }

    /**
     * A GCM cipher over the auth-required Keystore key. `init` only prepares
     * the operation; `doFinal` after authentication is what requires the key.
     * A permanently invalidated key (biometric enrollment changed) is deleted
     * and regenerated once. Null tells the prompt to run without crypto.
     */
    private fun createCipher(): Cipher? {
        buildCipher()?.let { return it }
        deleteKey()
        return buildCipher()
    }

    private fun buildCipher(): Cipher? = try {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        cipher
    } catch (err: KeyPermanentlyInvalidatedException) {
        null
    } catch (_: Exception) {
        null
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
        if (existing != null) return existing.secretKey

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private fun deleteKey() {
        try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (keyStore.containsAlias(KEY_ALIAS)) keyStore.deleteEntry(KEY_ALIAS)
        } catch (_: Exception) {
            // Best effort — the next generate creates a fresh key if needed.
        }
    }

    private companion object {
        const val PREFS_NAME = "learnharness_platform"
        const val KEY_ENABLED = "biometric_lock_enabled"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "learnharness.biometric.lock"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        val CHALLENGE = ByteArray(32) { (it + 1).toByte() }
    }
}

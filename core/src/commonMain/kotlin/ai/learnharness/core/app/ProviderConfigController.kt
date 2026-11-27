package ai.learnharness.core.app

import ai.learnharness.core.ports.AuthStore
import ai.learnharness.core.ports.SettingsStore
import ai.learnharness.core.service.CUSTOM_PROVIDER
import ai.learnharness.core.settings.CustomAuthMode
import ai.learnharness.core.settings.CustomProviderSettings
import ai.learnharness.core.settings.UserSettings
import ai.learnharness.core.settings.normalizeBaseUrl

/** The provider editor's current values (no secret is ever returned). */
data class ProviderConfigView(
    val baseUrl: String,
    val keyless: Boolean,
    val hasStoredKey: Boolean,
    val modelIds: List<String>,
)

sealed interface ProviderConfigSaveResult {
    data object Saved : ProviderConfigSaveResult
    data class Invalid(val problems: List<String>) : ProviderConfigSaveResult
}

/**
 * The settings-screen seam for the user-entered OpenAI-compatible endpoint.
 * URL/models are non-secret settings; the key goes straight to [AuthStore]
 * (Keystore-backed on Android) and is never read back into the UI.
 */
interface ProviderConfigController {
    fun read(): ProviderConfigView

    /**
     * Save the endpoint. An empty [baseUrl] clears the provider. A blank
     * [apiKey] keeps the stored key (unless [keyless]); [keyless] removes it.
     */
    fun save(
        baseUrl: String,
        apiKey: String?,
        keyless: Boolean,
        modelIds: List<String>,
    ): ProviderConfigSaveResult
}

class StoreProviderConfigController(
    private val settingsStore: SettingsStore,
    private val authStore: AuthStore,
) : ProviderConfigController {
    override fun read(): ProviderConfigView {
        val custom = settingsStore.readSettings()?.customProvider
        val storedKey = authStore.authVars()[CUSTOM_PROVIDER.envVar]?.takeIf { it.isNotBlank() }
        return ProviderConfigView(
            baseUrl = custom?.baseUrl.orEmpty(),
            keyless = custom?.authMode == CustomAuthMode.KEYLESS,
            hasStoredKey = storedKey != null,
            modelIds = ((custom?.manualModels ?: emptyList()) + (custom?.models?.map { it.id } ?: emptyList()))
                .distinct(),
        )
    }

    override fun save(
        baseUrl: String,
        apiKey: String?,
        keyless: Boolean,
        modelIds: List<String>,
    ): ProviderConfigSaveResult {
        val trimmedUrl = baseUrl.trim()
        val normalized = normalizeBaseUrl(trimmedUrl)
        val ids = modelIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val existingKey = authStore.authVars()[CUSTOM_PROVIDER.envVar]?.takeIf { it.isNotBlank() }

        val problems = mutableListOf<String>()
        if (trimmedUrl.isNotEmpty() && normalized.isEmpty()) {
            problems.add("Base URL must be an absolute http(s) URL.")
        }
        if (trimmedUrl.isNotEmpty() && ids.isEmpty()) {
            problems.add("Add at least one model id.")
        }
        if (trimmedUrl.isNotEmpty() && !keyless && apiKey.isNullOrBlank() && existingKey == null) {
            problems.add("Enter an API key, or choose a keyless endpoint.")
        }
        if (problems.isNotEmpty()) return ProviderConfigSaveResult.Invalid(problems)

        val current = settingsStore.readSettings()
        val existing = current?.customProvider
        val nextCustom = if (normalized.isEmpty()) {
            null
        } else {
            CustomProviderSettings(
                credentialBindingId = existing?.credentialBindingId,
                authMode = if (keyless) CustomAuthMode.KEYLESS else CustomAuthMode.API_KEY,
                baseUrl = normalized,
                // Discovery snapshots and pins survive an edit of the manual list.
                models = existing?.models ?: emptyList(),
                overrides = existing?.overrides ?: emptyMap(),
                manualModels = ids,
            )
        }
        settingsStore.writeSettings((current ?: UserSettings()).copy(customProvider = nextCustom))

        when {
            keyless -> authStore.deleteAuthVar(CUSTOM_PROVIDER.envVar)
            !apiKey.isNullOrBlank() -> authStore.setAuthVar(CUSTOM_PROVIDER.envVar, apiKey.trim())
        }
        return ProviderConfigSaveResult.Saved
    }
}

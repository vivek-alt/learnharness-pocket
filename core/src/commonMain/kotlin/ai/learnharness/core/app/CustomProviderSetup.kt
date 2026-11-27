package ai.learnharness.core.app

import ai.learnharness.core.agent.EngineFactory
import ai.learnharness.core.agent.ProviderConnection
import ai.learnharness.core.agent.ProviderModel
import ai.learnharness.core.agent.dynamicEngineFactory
import ai.learnharness.core.agent.openAiCompatibleConnection
import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.ports.AuthStore
import ai.learnharness.core.ports.SettingsStore
import ai.learnharness.core.service.CUSTOM_PROVIDER
import ai.learnharness.core.service.ConnectionSeams
import ai.learnharness.core.settings.CUSTOM_MODEL_DEFAULT_CONTEXT_WINDOW
import ai.learnharness.core.settings.CUSTOM_MODEL_DEFAULT_MAX_TOKENS
import ai.learnharness.core.settings.CustomAuthMode
import ai.learnharness.core.settings.CustomModel
import ai.learnharness.core.settings.CustomModelOverride
import ai.learnharness.core.settings.CustomProviderSettings
import ai.learnharness.core.settings.DEFAULT_THINKING_ORDER
import ai.learnharness.core.settings.UserSettings

/**
 * The user-configured OpenAI-compatible endpoint.
 *
 * URL and key are USER INPUT, never baked presets:
 *   - `settings.customProvider.baseUrl` (non-secret, normalized by the
 *     settings parser),
 *   - the API key in the platform [AuthStore] under
 *     [CUSTOM_PROVIDER]'s env var (`CUSTOM_OPENAI_API_KEY`), or no key at all
 *     for a keyless local server (`authMode = KEYLESS`).
 *
 * Returns null when the endpoint is unconfigured (no base URL) or offers no
 * models — an honest "not available" rather than a silent fallback.
 */
fun customProviderConnection(
    settings: UserSettings?,
    authStore: AuthStore,
    providerId: String = CUSTOM_PROVIDER.id,
): ProviderConnection? {
    val custom = settings?.customProvider ?: return null
    val baseUrl = custom.baseUrl?.trim().orEmpty()
    if (baseUrl.isEmpty()) return null
    val models = customProviderModels(custom, providerId)
    if (models.isEmpty()) return null
    val apiKey = if (custom.authMode == CustomAuthMode.KEYLESS) {
        null
    } else {
        authStore.authVars()[CUSTOM_PROVIDER.envVar]?.takeIf { it.isNotBlank() }
    }
    // Authentication intent is explicit: only KEYLESS may omit the key.
    if (custom.authMode != CustomAuthMode.KEYLESS && apiKey == null) return null
    return openAiCompatibleConnection(
        providerId = providerId,
        baseUrl = baseUrl,
        models = models,
        apiKey = apiKey,
    )
}

/** The endpoint's discovered/manual models as loop models, with user pins applied. */
fun customProviderModels(
    custom: CustomProviderSettings,
    providerId: String = CUSTOM_PROVIDER.id,
): List<ProviderModel> {
    val ids = linkedSetOf<String>()
    for (model in custom.models) if (model.id.isNotBlank()) ids.add(model.id)
    for (id in custom.manualModels) if (id.isNotBlank()) ids.add(id)
    val byId = custom.models.associateBy { it.id }
    return ids.map { id ->
        val model = byId[id]
        val override = custom.overrides[id]
        val reasoning = override?.reasoning ?: model?.reasoning ?: false
        ProviderModel(
            id = id,
            provider = providerId,
            reasoning = reasoning,
            input = if (model?.image == true) listOf("text", "image") else listOf("text"),
            contextWindow = override?.context ?: model?.context ?: CUSTOM_MODEL_DEFAULT_CONTEXT_WINDOW,
            maxTokens = override?.maxTokens ?: model?.maxTokens ?: CUSTOM_MODEL_DEFAULT_MAX_TOKENS,
            // A reasoning endpoint accepts the app's standard effort order;
            // a text-only one only ever resolves "off".
            supportedThinkingLevels = if (reasoning) {
                (listOf(ThinkingLevel.OFF) + DEFAULT_THINKING_ORDER).distinct()
            } else {
                listOf(ThinkingLevel.OFF)
            },
        )
    }
}

/**
 * Install the custom endpoint's availability gate (the turn/job refusal checks
 * read `providerKeyPresent("custom")`). Call once at startup; the provider is
 * declared available iff the user's URL + at least one model resolve.
 */
fun installCustomProviderAvailability(settingsStore: SettingsStore, authStore: AuthStore) {
    ConnectionSeams.customProviderAvailable = {
        customProviderConnection(settingsStore.readSettings(), authStore) != null
    }
}

/**
 * The platform engine factory over USER configuration: the custom
 * OpenAI-compatible endpoint is re-read on every resolution (settings +
 * AuthStore), so editing the URL/key/models needs no runtime rebuild.
 * [staticConnections] (e.g. Gemini with a key) stay fixed; [extraConnections]
 * may add more dynamic sources.
 */
fun configuredEngineFactory(
    settingsStore: SettingsStore,
    authStore: AuthStore,
    staticConnections: List<ProviderConnection> = emptyList(),
    extraConnections: () -> List<ProviderConnection> = { emptyList() },
): EngineFactory =
    dynamicEngineFactory(staticConnections) {
        listOfNotNull(customProviderConnection(settingsStore.readSettings(), authStore)) + extraConnections()
    }

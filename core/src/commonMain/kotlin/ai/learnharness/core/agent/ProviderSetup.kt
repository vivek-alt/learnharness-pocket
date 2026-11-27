package ai.learnharness.core.agent

import ai.learnharness.core.agent.loop.LlmModel
import ai.learnharness.core.agent.loop.StreamFunction
import ai.learnharness.core.agent.providers.GeminiProvider
import ai.learnharness.core.agent.providers.OpenAiCompatibleProvider
import ai.learnharness.core.contracts.ModelCost
import ai.learnharness.core.contracts.ThinkingLevel

/**
 * Platform-facing provider setup: one connection = a provider id, its stream
 * function, and the models it serves. The Android composition root supplies
 * the presets (base URLs, keys, catalogs); core stays free of provider URLs.
 */
data class ProviderConnection(
    val providerId: String,
    val streamFn: StreamFunction,
    val models: List<LlmModel>,
)

/**
 * A plain [LlmModel] for platform-supplied catalog rows. The reference gets
 * these shapes from pi-ai's federated catalogs; the Android port registers
 * the models its provider presets expose.
 */
data class ProviderModel(
    override val id: String,
    override val provider: String,
    override val reasoning: Boolean = false,
    override val input: List<String> = listOf("text"),
    override val contextWindow: Long? = null,
    override val maxTokens: Long? = null,
    override val supportedThinkingLevels: List<ThinkingLevel> = listOf(ThinkingLevel.OFF),
    override val cost: ModelCost? = null,
) : LlmModel

/** Build the registry from platform connections (models must match their provider). */
fun providerRegistryOf(connections: List<ProviderConnection>): ProviderRegistry {
    val registry = ProviderRegistry()
    for (connection in connections) {
        for (model in connection.models) {
            require(model.provider == connection.providerId) {
                "Model ${model.id} declares provider ${model.provider}, not ${connection.providerId}"
            }
            registry.registerModel(model)
        }
        registry.registerProvider(connection.providerId, connection.streamFn)
    }
    return registry
}

/** The engine factory over the platform's provider connections. */
fun engineFactoryOf(connections: List<ProviderConnection>): EngineFactory =
    EngineFactory(providerRegistryOf(connections))

/**
 * An engine factory whose registry is rebuilt from [dynamicConnections] on
 * every resolution: user-edited endpoint URLs/keys/models land immediately,
 * while [staticConnections] stay fixed.
 */
fun dynamicEngineFactory(
    staticConnections: List<ProviderConnection>,
    dynamicConnections: () -> List<ProviderConnection>,
): EngineFactory = EngineFactory {
    providerRegistryOf(staticConnections + dynamicConnections())
}

/**
 * The OpenAI-compatible workhorse (OpenAI, OpenRouter, Groq, Together,
 * `opencode-go`, local Ollama/llama.cpp, custom endpoints).
 */
fun openAiCompatibleConnection(
    providerId: String,
    baseUrl: String,
    models: List<LlmModel>,
    apiKey: String? = null,
    extraHeaders: Map<String, String> = emptyMap(),
): ProviderConnection = ProviderConnection(
    providerId = providerId,
    streamFn = OpenAiCompatibleProvider(
        baseUrl = baseUrl,
        apiKey = apiKey,
        providerId = providerId,
        extraHeaders = extraHeaders,
    ).streamFunction(),
    models = models,
)

/** The native Gemini provider (google). */
fun geminiConnection(
    providerId: String = "google",
    apiKey: String?,
    models: List<LlmModel>,
    baseUrl: String = "https://generativelanguage.googleapis.com/v1beta",
): ProviderConnection = ProviderConnection(
    providerId = providerId,
    streamFn = GeminiProvider(baseUrl = baseUrl, apiKey = apiKey, providerId = providerId).streamFunction(),
    models = models,
)

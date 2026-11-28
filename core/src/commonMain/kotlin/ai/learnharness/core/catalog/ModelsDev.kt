package ai.learnharness.core.catalog

import ai.learnharness.core.agent.ProviderConnection
import ai.learnharness.core.agent.ProviderModel
import ai.learnharness.core.agent.geminiConnection
import ai.learnharness.core.agent.openAiCompatibleConnection
import ai.learnharness.core.contracts.ModelCost
import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.serial.CoreJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * The remote model catalog (models.dev), ported to the phone.
 *
 * WHY THIS EXISTS: the desktop gets its model list from pi-ai's federated
 * catalogs, which are a build-time snapshot of https://models.dev/api.json.
 * The Android port has no pi-ai, so without this the registry only ever knew
 * about the ONE custom endpoint — adding an OpenAI or OpenRouter key produced
 * no models, because no catalog for those providers existed on the device.
 * That was the bug behind "the catalog is empty after I add a key".
 *
 * The fetch is one unauthenticated GET of a public JSON document (gzip ~0.6 MB),
 * cached to the data dir and projected to a compact shape: only providers this
 * build can actually stream, only the fields the picker shows. Stale data is
 * still useful (ids and prices drift slowly), so a failed refresh keeps what is
 * on disk and says so.
 */
object ModelsDev {
    const val URL = "https://models.dev/api.json"

    /** Refresh policy: a catalog older than this is refetched on app start. */
    const val STALE_AFTER_MILLIS: Long = 7L * 24 * 60 * 60 * 1000

    /**
     * models.dev ids that differ from the app's provider ids (the app's ids are
     * the reference's auth-catalog ids). Only aliases we can verify are listed;
     * an unknown provider simply contributes nothing.
     */
    val PROVIDER_ALIASES: Map<String, String> = mapOf(
        "fireworks" to "fireworks-ai",
        "together" to "togetherai",
        "vercel-ai-gateway" to "vercel",
        "zai-coding-cn" to "zai-coding-plan",
        "kimi-coding" to "kimi-code-plan-global",
    )

    /**
     * Base URLs for providers whose models.dev entry carries no `api` field.
     * Only entries this build can stream appear; everything else is excluded by
     * [transportFor] anyway.
     */
    val FALLBACK_BASE_URLS: Map<String, String> = mapOf(
        "openai" to "https://api.openai.com/v1",
        "groq" to "https://api.groq.com/openai/v1",
        "mistral" to "https://api.mistral.ai/v1",
        "xai" to "https://api.x.ai/v1",
        "cerebras" to "https://api.cerebras.ai/v1",
        // Keyed by BOTH the app's provider id and the models.dev id: the lookup
        // runs over the remote document, where `togetherai`/`vercel` are the ids.
        "together" to "https://api.together.xyz/v1",
        "togetherai" to "https://api.together.xyz/v1",
        "vercel-ai-gateway" to "https://ai-gateway.vercel.sh/v1",
        "vercel" to "https://ai-gateway.vercel.sh/v1",
    )

    /** How this build talks to a provider family. */
    enum class Transport { OPENAI_COMPATIBLE, GEMINI }

    /**
     * models.dev's `npm` field names the SDK family, which is exactly the
     * transport question: only families with a ported stream function are
     * runnable. Anything else (Anthropic Messages, Bedrock, Vertex, Cohere…)
     * is excluded rather than shown and then failing at the first token.
     */
    fun transportFor(npm: String?): Transport? = when (npm) {
        // Every one of these families speaks the OpenAI chat-completions wire
        // format; the ported OpenAI-compatible provider drives them all. Only
        // providers whose SDK shapes differ from that (Anthropic Messages,
        // Bedrock, Vertex, Cohere) are absent on purpose.
        "@ai-sdk/openai-compatible",
        "@ai-sdk/openai",
        "@openrouter/ai-sdk-provider",
        "@ai-sdk/groq",
        "@ai-sdk/mistral",
        "@ai-sdk/xai",
        "@ai-sdk/cerebras",
        "@ai-sdk/deepseek",
        "@ai-sdk/togetherai",
        "@ai-sdk/gateway",
        "@ai-sdk/fireworks",
        -> Transport.OPENAI_COMPATIBLE

        "@ai-sdk/google" -> Transport.GEMINI
        else -> null
    }

    /** The runnable slice of one provider from the remote document. */
    data class RemoteProvider(
        val id: String,
        val name: String,
        val baseUrl: String?,
        val transport: Transport,
        val models: List<ProviderModel>,
        /** The provider's env var name as models.dev names it, for the UI hint. */
        val env: List<String> = emptyList(),
    )

    /**
     * Parse + project the whole document. Tolerant by design: one malformed
     * provider or model is skipped, never a throw — a catalog refresh must not
     * be able to take the app down.
     */
    fun parse(body: String): List<RemoteProvider> {
        val root = runCatching { CoreJson.json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            ?: return emptyList()
        val out = mutableListOf<RemoteProvider>()
        for ((id, value) in root) {
            val provider = value as? JsonObject ?: continue
            val transport = transportFor(provider.str("npm")) ?: continue
            val baseUrl = provider.str("api")?.trimEnd('/')?.takeIf { it.isNotEmpty() }
                ?: FALLBACK_BASE_URLS[id]
            // Gemini is addressed by the SDK, not by a base URL; the rest need one.
            if (transport != Transport.GEMINI && baseUrl == null) continue
            val models = (provider["models"] as? JsonObject)?.mapNotNull { (modelId, modelValue) ->
                (modelValue as? JsonObject)?.let { row -> mapModel(id, modelId, row, transport) }
            }.orEmpty()
            if (models.isEmpty()) continue
            out.add(
                RemoteProvider(
                    id = id,
                    name = provider.str("name") ?: id,
                    baseUrl = baseUrl,
                    transport = transport,
                    models = models.sortedBy { it.id },
                    env = (provider["env"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty(),
                ),
            )
        }
        return out.sortedBy { it.id }
    }

    private fun mapModel(
        providerId: String,
        modelId: String,
        row: JsonObject,
        transport: Transport,
    ): ProviderModel? = runCatching {
        val id = row.str("id") ?: modelId
        if (id.isBlank()) return null
        val cost = row["cost"] as? JsonObject
        val limit = row["limit"] as? JsonObject
        val modalities = row["modalities"] as? JsonObject
        val input = (modalities?.get("input") as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?.filter { it == "text" || it == "image" }
            ?.ifEmpty { listOf("text") }
            ?: listOf("text")
        val reasoning = (row["reasoning"] as? JsonPrimitive)?.booleanOrNull == true
        ProviderModel(
            id = id,
            provider = providerId,
            reasoning = reasoning,
            input = input,
            contextWindow = limit?.long("context"),
            maxTokens = limit?.long("output"),
            supportedThinkingLevels = thinkingLevels(row, reasoning),
            cost = cost?.let { c ->
                ModelCost(
                    input = c.double("input") ?: 0.0,
                    output = c.double("output") ?: 0.0,
                    cacheRead = c.double("cache_read") ?: 0.0,
                    cacheWrite = c.double("cache_write") ?: 0.0,
                )
            },
        )
    }.getOrNull()

    /**
     * Thinking levels from `reasoning_options[].values` (effort family). A
     * reasoning model whose options are unstated gets the conventional
     * off/low/medium/high ladder rather than an empty list, because the picker
     * must offer something a request can actually carry; a non-reasoning model
     * only ever resolves "off".
     */
    fun thinkingLevels(row: JsonObject, reasoning: Boolean): List<ThinkingLevel> {
        if (!reasoning) return listOf(ThinkingLevel.OFF)
        val values = mutableListOf<String>()
        for (option in (row["reasoning_options"] as? JsonArray).orEmpty()) {
            val obj = option as? JsonObject ?: continue
            if (obj.str("type") != "effort") continue
            for (v in (obj["values"] as? JsonArray).orEmpty()) {
                (v as? JsonPrimitive)?.contentOrNull?.let { values.add(it) }
            }
        }
        val mapped = values.mapNotNull { levelOf(it) }.distinct().sortedBy { it.ordinal }
        return if (mapped.isEmpty()) {
            listOf(ThinkingLevel.OFF, ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH)
        } else {
            (listOf(ThinkingLevel.OFF) + mapped).distinct().sortedBy { it.ordinal }
        }
    }

    private fun levelOf(value: String): ThinkingLevel? = when (value.lowercase()) {
        "none", "off" -> ThinkingLevel.OFF
        "minimal" -> ThinkingLevel.MINIMAL
        "low" -> ThinkingLevel.LOW
        "medium" -> ThinkingLevel.MEDIUM
        "high" -> ThinkingLevel.HIGH
        "xhigh", "extra-high" -> ThinkingLevel.XHIGH
        "max" -> ThinkingLevel.MAX
        else -> null
    }

    /** The app provider id → remote provider, honouring [PROVIDER_ALIASES]. */
    fun find(all: List<RemoteProvider>, providerId: String): RemoteProvider? {
        val wanted = PROVIDER_ALIASES[providerId] ?: providerId
        return all.firstOrNull { it.id == wanted }
    }

    /**
     * Build the engine connections for the providers whose KEY is present.
     * This is the whole point of the fetch: a keyed provider that also exists in
     * the remote catalog becomes a real, runnable provider in the registry — and
     * therefore appears in the picker.
     */
    fun connections(
        all: List<RemoteProvider>,
        keyedProviderIds: Set<String>,
        apiKeyFor: (providerId: String) -> String?,
        customProviderId: String = "custom",
    ): List<ProviderConnection> = keyedProviderIds.sorted().mapNotNull { providerId ->
        if (providerId == customProviderId) return@mapNotNull null
        val remote = find(all, providerId) ?: return@mapNotNull null
        val key = apiKeyFor(providerId)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        when (remote.transport) {
            Transport.OPENAI_COMPATIBLE -> remote.baseUrl?.let { base ->
                openAiCompatibleConnection(
                    providerId = providerId,
                    baseUrl = base,
                    models = remote.models.map { it.asProvider(providerId) },
                    apiKey = key,
                )
            }
            Transport.GEMINI -> geminiConnection(
                models = remote.models.map { it.asProvider(providerId) },
                apiKey = key,
            )
        }
    }
}

/** Re-key a catalog row onto the app's provider id (ids differ from models.dev's). */
private fun ProviderModel.asProvider(providerId: String): ProviderModel =
    if (provider == providerId) this else copy(provider = providerId)

private fun JsonObject.str(field: String): String? =
    (this[field] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.long(field: String): Long? =
    (this[field] as? JsonPrimitive)?.longOrNull

private fun JsonObject.double(field: String): Double? =
    (this[field] as? JsonPrimitive)?.doubleOrNull

private fun JsonElement.booleanOrDefault(): Boolean =
    (this as? JsonPrimitive)?.booleanOrNull == true

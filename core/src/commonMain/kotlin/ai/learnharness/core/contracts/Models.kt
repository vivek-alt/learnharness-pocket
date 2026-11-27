package ai.learnharness.core.contracts

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Model-catalog contracts (model-control wave) — the client-safe shapes of
 * the model picker and resolved pins.
 */

/**
 * Thinking level scale (mirrors config.ts ThinkingLevel — the app's own
 * scale; the provider layer clamps per-model later).
 */
@Serializable
enum class ThinkingLevel {
    @SerialName("off") OFF,
    @SerialName("minimal") MINIMAL,
    @SerialName("low") LOW,
    @SerialName("medium") MEDIUM,
    @SerialName("high") HIGH,
    @SerialName("xhigh") XHIGH,
    @SerialName("max") MAX,
}

/** One picker row: everything the UI shows about a model. Costs are USD per 1M tokens. */
@Serializable
data class ModelCatalogEntry(
    val id: String,
    val name: String,
    val provider: String,
    val reasoning: Boolean,
    val input: List<String> = emptyList(), // "text" | "image"
    val supportedLevels: List<ThinkingLevel> = emptyList(),
    /** Null when the app cannot estimate prices for this connection. */
    val cost: ModelCost? = null,
    /** Null for native CLI aliases whose effective limits are session-specific. */
    val contextWindow: Long? = null,
    val maxTokens: Long? = null,
)

@Serializable
data class ModelCost(
    val input: Double,
    val output: Double,
    val cacheRead: Double,
    val cacheWrite: Double,
)

/** Conversation default resolved from the strong slot. */
@Serializable
data class CatalogDefaults(
    val model: ModelPin,
    val thinkingLevel: ThinkingLevel? = null,
)

@Serializable
data class ModelPin(
    val provider: String,
    val id: String,
)

/**
 * Resolved model choice per background role: role override, then its assigned
 * tier slot. Null means no model is configured and work requiring that role
 * is unavailable; there is no implicit factory model fallback.
 */
typealias RolePins = Map<String, ModelPinWithLevel?>

@Serializable
data class ModelPinWithLevel(
    val model: ModelPin,
    val thinkingLevel: ThinkingLevel? = null,
    /** Slot pins carry the tier's retention preference; role pins omit it. */
    val cacheRetention: ai.learnharness.core.settings.CacheRetention? = null,
)

/** GET /api/models response. */
@Serializable
data class ModelCatalogResponse(
    val models: List<ModelCatalogEntry> = emptyList(),
    val defaults: CatalogDefaults? = null,
    val rolePins: Map<String, ModelPinWithLevel?> = emptyMap(),
    val slots: Map<String, ModelPinWithLevel?> = emptyMap(),
    val providers: List<CatalogProvider> = emptyList(),
)

/** The manual-refresh outcome (`POST /api/models`). */
enum class ModelCatalogRefreshOutcome {
    @SerialName("updated")
    UPDATED,

    @SerialName("unchanged")
    UNCHANGED,

    @SerialName("no-providers")
    NO_PROVIDERS,
}

/** `POST /api/models` response — the outcome plus the catalog as refetched. */
@Serializable
data class ModelCatalogRefreshResponse(
    val outcome: ModelCatalogRefreshOutcome,
    val catalog: ModelCatalogResponse,
)

/** One row of the providers surface. */
@Serializable
data class CatalogProvider(
    val id: String,
    /** Credential environment-variable name; empty for subscription/native CLI routes. */
    val envVar: String,
    /** Host credential/connection availability flag, not a remote health check. */
    val keyPresent: Boolean,
)

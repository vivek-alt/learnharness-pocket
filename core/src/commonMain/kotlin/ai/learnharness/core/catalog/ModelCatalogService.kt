package ai.learnharness.core.catalog

import ai.learnharness.core.agent.ProviderConnection
import ai.learnharness.core.catalog.ModelsDev.RemoteProvider
import ai.learnharness.core.net.HttpGet
import ai.learnharness.core.net.HttpJsonGet
import ai.learnharness.core.ports.ModelCatalogStore
import ai.learnharness.core.serial.CoreJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The catalog runtime: fetch, cache, project, and hand the engine factory the
 * contacts it needs.
 *
 * Read path is synchronous and cheap after the first parse (the projected
 * document is a few hundred KB, parsed once and kept in memory). The fetch is a
 * suspend call the composition root runs at boot when stale, and the Models
 * screen runs on demand.
 */
class ModelCatalogService(
    private val store: ModelCatalogStore,
    private val http: HttpJsonGet? = null,
    private val clock: () -> Long = { ai.learnharness.core.serial.epochMillis() },
    private val url: String = ModelsDev.URL,
) {
    private var cached: List<RemoteProvider>? = null

    /** Everything on disk, parsed once. Never throws. */
    fun providers(): List<RemoteProvider> {
        cached?.let { return it }
        val raw = runCatching { store.read() }.getOrNull()
        val parsed = if (raw.isNullOrBlank()) emptyList() else runCatching { decodeCatalog(raw) }.getOrDefault(emptyList())
        cached = parsed
        return parsed
    }

    fun isEmpty(): Boolean = providers().isEmpty()

    fun isStale(now: Long = clock()): Boolean {
        val at = runCatching { store.fetchedAt() }.getOrDefault(0L)
        return at <= 0L || now - at > ModelsDev.STALE_AFTER_MILLIS
    }

    /**
     * Fetch the public catalog and replace the cache. Returns a human line for
     * the screen. Failure NEVER clears the cache: yesterday's ids still let a
     * keyed provider work, and the message says what happened.
     */
    suspend fun refresh(): CatalogRefresh {
        val client = http ?: HttpGet.client
        val response = try {
            client.get(url)
        } catch (err: Throwable) {
            return CatalogRefresh(false, providers().sumOf { it.models.size }, "Could not reach the model catalog: ${err.message ?: "network error"}. Showing what is already on this device.")
        }
        if (response.status != 200 || response.body.isBlank()) {
            return CatalogRefresh(false, providers().sumOf { it.models.size }, "The model catalog answered ${response.status}. Showing what is already on this device.")
        }
        val fresh = runCatching { project(response.body) }.getOrElse {
            return CatalogRefresh(false, providers().sumOf { it.models.size }, "The model catalog was unreadable. Showing what is already on this device.")
        }
        if (fresh.isEmpty()) {
            return CatalogRefresh(false, providers().sumOf { it.models.size }, "The model catalog had no provider this build can run. Showing what is already on this device.")
        }
        return runCatching {
            store.write(encodeCatalog(fresh), clock())
            cached = fresh
            val modelCount = fresh.sumOf { it.models.size }
            CatalogRefresh(true, modelCount, "Catalog refreshed — $modelCount models from ${fresh.size} providers.")
        }.getOrElse { err ->
            CatalogRefresh(false, providers().sumOf { it.models.size }, "Could not save the catalog: ${err.message ?: "storage error"}.")
        }
    }

    /** Boot policy: only fetch when there is nothing usable, or the data is old. */
    suspend fun refreshIfStale(): CatalogRefresh? =
        if (isEmpty() || isStale()) refresh() else null

    /**
     * Engine connections for [keyed]: a keyed provider that also exists in the
     * remote catalog becomes runnable, which is what makes it appear in the
     * picker (`modelCatalog()` federates over registry providers).
     */
    fun connections(
        keyed: Set<String>,
        apiKeyFor: (providerId: String) -> String?,
        customProviderId: String = "custom",
    ): List<ProviderConnection> =
        ModelsDev.connections(providers(), keyed, apiKeyFor, customProviderId)

    /**
     * Projection: parse the source document into the runnable slice. The cache
     * on disk is the COMPACT shape ([encodeCatalog]), not the source, so a
     * restart reads a few hundred KB instead of the 6 MB document.
     */
    private fun project(raw: String): List<RemoteProvider> = ModelsDev.parse(raw)

    companion object {
        /** The projected-cache shape's version; a mismatch refetches rather than misreads. */
        const val CACHE_VERSION = 1
    }
}

data class CatalogRefresh(
    val ok: Boolean,
    val modelCount: Int,
    val message: String,
)

/** Encode the runnable slice for the on-disk cache (used by the store adapter). */
fun encodeCatalog(providers: List<RemoteProvider>): String = buildJsonObject {
    put("version", ModelCatalogService.CACHE_VERSION)
    put(
        "providers",
        buildJsonArray {
            for (p in providers) {
                add(
                    buildJsonObject {
                        put("id", p.id)
                        put("name", p.name)
                        p.baseUrl?.let { put("baseUrl", it) }
                        put("transport", p.transport.name)
                        put("env", JsonArray(p.env.map { JsonPrimitive(it) }))
                        put(
                            "models",
                            buildJsonArray {
                                for (m in p.models) {
                                    add(
                                        buildJsonObject {
                                            put("id", m.id)
                                            put("provider", m.provider)
                                            put("reasoning", m.reasoning)
                                            put("input", JsonArray(m.input.map { JsonPrimitive(it) }))
                                            m.contextWindow?.let { put("context", it) }
                                            m.maxTokens?.let { put("maxTokens", it) }
                                            put(
                                                "levels",
                                                JsonArray(m.supportedThinkingLevels.map { JsonPrimitive(it.wire()) }),
                                            )
                                            m.cost?.let { c ->
                                                put(
                                                    "cost",
                                                    buildJsonObject {
                                                        put("input", c.input)
                                                        put("output", c.output)
                                                        put("cacheRead", c.cacheRead)
                                                        put("cacheWrite", c.cacheWrite)
                                                    },
                                                )
                                            }
                                        },
                                    )
                                }
                            },
                        )
                    },
                )
            }
        },
    )
}.let { CoreJson.json.encodeToString(JsonObject.serializer(), it) }

/**
 * Read the projected cache. A record with an unknown version reads as empty, so
 * an app upgrade refetches instead of trusting a shape it no longer understands.
 */
fun decodeCatalog(raw: String): List<RemoteProvider> {
    val root = runCatching { CoreJson.json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return emptyList()
    val version = (root["version"] as? JsonPrimitive)?.let { it.content.toIntOrNull() } ?: 0
    if (version != ModelCatalogService.CACHE_VERSION) return emptyList()
    val providers = root["providers"] as? JsonArray ?: return emptyList()
    return providers.mapNotNull { element ->
        val p = element as? JsonObject ?: return@mapNotNull null
        val id = p.str("id") ?: return@mapNotNull null
        val transport = ModelsDev.Transport.entries.firstOrNull { it.name == p.str("transport") } ?: return@mapNotNull null
        val models = (p["models"] as? JsonArray).orEmpty().mapNotNull { m ->
            val row = m as? JsonObject ?: return@mapNotNull null
            val modelId = row.str("id") ?: return@mapNotNull null
            ai.learnharness.core.agent.ProviderModel(
                id = modelId,
                provider = row.str("provider") ?: id,
                reasoning = (row["reasoning"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false,
                input = (row["input"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content },
                contextWindow = (row["context"] as? JsonPrimitive)?.content?.toLongOrNull(),
                maxTokens = (row["maxTokens"] as? JsonPrimitive)?.content?.toLongOrNull(),
                supportedThinkingLevels = (row["levels"] as? JsonArray).orEmpty()
                    .mapNotNull { lvl -> thinkingLevelOf((lvl as? JsonPrimitive)?.content) },
                cost = (row["cost"] as? JsonObject)?.let { c ->
                    ai.learnharness.core.contracts.ModelCost(
                        input = c.num("input"),
                        output = c.num("output"),
                        cacheRead = c.num("cacheRead"),
                        cacheWrite = c.num("cacheWrite"),
                    )
                },
            )
        }
        RemoteProvider(
            id = id,
            name = p.str("name") ?: id,
            baseUrl = p.str("baseUrl"),
            transport = transport,
            models = models,
            env = (p["env"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content },
        )
    }
}

private fun JsonObject.str(field: String): String? = (this[field] as? JsonPrimitive)?.content
private fun JsonObject.num(field: String): Double =
    (this[field] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: 0.0

private fun thinkingLevelOf(wire: String?): ai.learnharness.core.contracts.ThinkingLevel? =
    ai.learnharness.core.contracts.ThinkingLevel.entries.firstOrNull { it.wire() == wire }

private fun ai.learnharness.core.contracts.ThinkingLevel.wire(): String =
    name.lowercase()

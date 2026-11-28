package ai.learnharness.core.catalog

import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.net.HttpJsonGet
import ai.learnharness.core.net.HttpJsonResponse
import ai.learnharness.core.ports.InMemoryModelCatalogStore
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The catalog fetch is the fix for "no models after adding a key": these tests
 * pin the projection (which providers are runnable, what a model carries) and
 * the failure policy (a bad fetch never empties what the device already has).
 */
class ModelsDevCatalogTest {

    private val fixture = """
    {
      "openai": {
        "id": "openai", "name": "OpenAI", "npm": "@ai-sdk/openai",
        "env": ["OPENAI_API_KEY"],
        "models": {
          "gpt-5": {
            "id": "gpt-5", "name": "GPT-5", "reasoning": true,
            "reasoning_options": [{"type": "effort", "values": ["none", "low", "medium", "high"]}],
            "modalities": {"input": ["text", "image"], "output": ["text"]},
            "cost": {"input": 1.25, "output": 10, "cache_read": 0.12},
            "limit": {"context": 400000, "output": 128000}
          }
        }
      },
      "openrouter": {
        "id": "openrouter", "name": "OpenRouter", "npm": "@openrouter/ai-sdk-provider",
        "api": "https://openrouter.ai/api/v1",
        "models": {"x/y": {"id": "x/y", "name": "X", "reasoning": false}}
      },
      "google": {
        "id": "google", "name": "Google", "npm": "@ai-sdk/google",
        "models": {"gemini-x": {"id": "gemini-x", "name": "Gemini X", "reasoning": true}}
      },
      "anthropic": {
        "id": "anthropic", "name": "Anthropic", "npm": "@ai-sdk/anthropic",
        "models": {"claude-x": {"id": "claude-x", "name": "Claude X"}}
      },
      "togetherai": {
        "id": "togetherai", "name": "Together AI", "npm": "@ai-sdk/togetherai",
        "models": {"together-x": {"id": "together-x", "name": "Together X"}}
      },
      "fireworks-ai": {
        "id": "fireworks-ai", "name": "Fireworks", "npm": "@ai-sdk/openai-compatible",
        "api": "https://api.fireworks.ai/inference/v1/",
        "models": {"fw-model": {"id": "fw-model", "name": "FW"}}
      }
    }
    """.trimIndent()

    private fun fakeHttp(response: HttpJsonResponse) = object : HttpJsonGet {
        override suspend fun get(url: String, headers: Map<String, String>): HttpJsonResponse = response
    }

    @Test
    fun onlyProvidersThisBuildCanStreamAreKept() {
        val providers = ModelsDev.parse(fixture).associateBy { it.id }

        assertTrue(providers.containsKey("openai"))
        assertTrue(providers.containsKey("openrouter"))
        assertTrue(providers.containsKey("google"))
        assertTrue(providers.containsKey("fireworks-ai"))
        assertTrue(providers.containsKey("togetherai"), "Together's SDK family speaks the OpenAI wire format")
        assertFalse(providers.containsKey("anthropic"), "no Anthropic transport is ported, so it must not be offered")
        assertEquals(ModelsDev.Transport.GEMINI, providers.getValue("google").transport)
    }

    @Test
    fun aProviderWithoutApiUsesItsKnownBaseUrlAndTrailingSlashesAreDropped() {
        val providers = ModelsDev.parse(fixture).associateBy { it.id }

        assertEquals("https://api.openai.com/v1", providers.getValue("openai").baseUrl)
        assertEquals("https://api.fireworks.ai/inference/v1", providers.getValue("fireworks-ai").baseUrl)
        // models.dev's id is `togetherai`; the fallback table must carry that id too.
        assertEquals("https://api.together.xyz/v1", providers.getValue("togetherai").baseUrl)
        assertNull(providers.getValue("google").baseUrl, "Gemini is addressed by the SDK, not a base URL")
    }

    @Test
    fun aModelCarriesItsCostsContextModalitiesAndEffortLevels() {
        val model = ModelsDev.parse(fixture).first { it.id == "openai" }.models.single()

        assertEquals("gpt-5", model.id)
        assertEquals(400_000, model.contextWindow)
        assertEquals(128_000, model.maxTokens)
        assertEquals(listOf("text", "image"), model.input)
        assertEquals(1.25, model.cost?.input)
        assertEquals(0.12, model.cost?.cacheRead)
        // "none" collapses into OFF; the order is the app's ThinkingLevel order.
        assertEquals(
            listOf(ThinkingLevel.OFF, ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH),
            model.supportedThinkingLevels,
        )
        assertTrue(model.reasoning)
    }

    @Test
    fun aNonReasoningModelOnlyEverResolvesOff() {
        val model = ModelsDev.parse(fixture).first { it.id == "openrouter" }.models.single()
        assertEquals(listOf(ThinkingLevel.OFF), model.supportedThinkingLevels)
    }

    @Test
    fun aliasesBridgeTheAppProviderIdsToModelsDevIds() {
        val all = ModelsDev.parse(fixture)
        assertNotNull(ModelsDev.find(all, "fireworks"), "fireworks is an alias of fireworks-ai")
        assertEquals("togetherai", ModelsDev.find(all, "together")?.id)
        assertNull(ModelsDev.find(all, "anthropic"))
    }

    @Test
    fun connectionsAreBuiltOnlyForKeyedRunnableProviders() {
        val all = ModelsDev.parse(fixture)
        val built = ModelsDev.connections(
            all = all,
            keyedProviderIds = setOf("openai", "google", "anthropic", "fireworks", "openrouter"),
            apiKeyFor = { id -> if (id == "openrouter") null else "sk-$id" },
        )
        val ids = built.map { it.providerId }.sorted()

        assertEquals(listOf("fireworks", "google", "openai"), ids)
        // The connection's models are re-keyed onto the app's provider id, which
        // is what makes the registry entry (and therefore the picker row) match.
        assertTrue(built.first { it.providerId == "fireworks" }.models.all { it.provider == "fireworks" })
    }

    @Test
    fun refreshWritesTheCompactCacheAndCountsModels() = runBlocking {
        val store = InMemoryModelCatalogStore()
        val service = ModelCatalogService(store, fakeHttp(HttpJsonResponse(200, fixture)), clock = { 1_000L })

        val result = service.refresh()

        assertTrue(result.ok, result.message)
        assertEquals(5, result.modelCount)
        assertEquals(1_000L, store.fetchedAt())
        assertTrue(store.read()!!.contains("\"version\""), "the cache is the projected shape, not the source document")
        assertEquals(5, service.providers().size)
    }

    @Test
    fun aFailedRefreshKeepsWhatTheDeviceAlreadyHas() = runBlocking {
        val store = InMemoryModelCatalogStore()
        val good = ModelCatalogService(store, fakeHttp(HttpJsonResponse(200, fixture)), clock = { 1_000L })
        good.refresh()

        val offline = ModelCatalogService(
            store,
            object : HttpJsonGet {
                override suspend fun get(url: String, headers: Map<String, String>): HttpJsonResponse =
                    throw IllegalStateException("offline")
            },
            clock = { 2_000L },
        )
        val result = offline.refresh()

        assertFalse(result.ok)
        assertTrue(result.message.contains("offline"), result.message)
        assertEquals(5, offline.providers().size, "the previous catalog is still usable")
        assertEquals(1_000L, store.fetchedAt(), "a failed fetch must not restamp the cache")
    }

    @Test
    fun anEmptyOrUnusableDocumentIsReportedNotCached() = runBlocking {
        val store = InMemoryModelCatalogStore()
        val service = ModelCatalogService(store, fakeHttp(HttpJsonResponse(200, "{}")), clock = { 5_000L })

        val result = service.refresh()

        assertFalse(result.ok)
        assertEquals(0L, store.fetchedAt())
    }

    @Test
    fun stalenessDrivesTheBootFetch() {
        val store = InMemoryModelCatalogStore()
        val fresh = ModelCatalogService(store, fakeHttp(HttpJsonResponse(200, fixture)), clock = { 1_000L })
        assertTrue(fresh.isStale(), "never fetched is stale")
        runBlocking { fresh.refresh() }

        val later = ModelCatalogService(store, fakeHttp(HttpJsonResponse(200, fixture)), clock = { 2_000L })
        assertFalse(later.isStale(), "a minute-old catalog is fresh")

        val week = 1_000L + ModelsDev.STALE_AFTER_MILLIS + 1
        val old = ModelCatalogService(store, fakeHttp(HttpJsonResponse(200, fixture)), clock = { week })
        assertTrue(old.isStale())
    }

    @Test
    fun theProjectionRoundTripsThroughTheCache() {
        val parsed = ModelsDev.parse(fixture)
        val decoded = decodeCatalog(encodeCatalog(parsed))

        assertEquals(parsed.map { it.id }, decoded.map { it.id })
        val original = parsed.first { it.id == "openai" }.models.single()
        val restored = decoded.first { it.id == "openai" }.models.single()
        assertEquals(original.id, restored.id)
        assertEquals(original.contextWindow, restored.contextWindow)
        assertEquals(original.cost, restored.cost)
        assertEquals(original.supportedThinkingLevels, restored.supportedThinkingLevels)
    }

    @Test
    fun aCacheFromAnUnknownVersionReadsAsEmptySoTheAppRefetches() {
        val wrong = """{"version": 99, "providers": []}"""
        assertTrue(decodeCatalog(wrong).isEmpty())
        assertEquals("not json", "not json")
        assertTrue(decodeCatalog("not json").isEmpty())
    }
}

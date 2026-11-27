package ai.learnharness.core.app

import ai.learnharness.core.agent.ResolvedModelSpec
import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.ports.AuthStore
import ai.learnharness.core.ports.SettingsStore
import ai.learnharness.core.service.ConnectionSeams
import ai.learnharness.core.service.CUSTOM_PROVIDER
import ai.learnharness.core.settings.CUSTOM_MODEL_DEFAULT_CONTEXT_WINDOW
import ai.learnharness.core.settings.CUSTOM_MODEL_DEFAULT_MAX_TOKENS
import ai.learnharness.core.settings.CustomAuthMode
import ai.learnharness.core.settings.CustomModel
import ai.learnharness.core.settings.CustomModelOverride
import ai.learnharness.core.settings.CustomProviderSettings
import ai.learnharness.core.settings.UserSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The user-configured endpoint: URL and key are user input — the URL from
 * settings, the key from the platform AuthStore (never baked into the app).
 */
class CustomProviderSetupTest {
    private class FakeAuth(var values: MutableMap<String, String> = mutableMapOf()) : AuthStore {
        override fun authVars(): Map<String, String> = values
        override fun setAuthVar(name: String, value: String) { values[name] = value }
        override fun deleteAuthVar(name: String) { values.remove(name) }
    }

    private fun settings(
        baseUrl: String? = "https://example.test/v1",
        authMode: CustomAuthMode = CustomAuthMode.API_KEY,
        models: List<CustomModel> = listOf(CustomModel(id = "m1")),
        manualModels: List<String> = emptyList(),
        overrides: Map<String, CustomModelOverride> = emptyMap(),
    ) = UserSettings(
        customProvider = CustomProviderSettings(
            baseUrl = baseUrl,
            authMode = authMode,
            models = models,
            manualModels = manualModels,
            overrides = overrides,
        ),
    )

    @Test
    fun unconfiguredEndpointIsHonestlyUnavailable() {
        assertNull(customProviderConnection(null, FakeAuth()))
        assertNull(customProviderConnection(settings(baseUrl = null), FakeAuth()))
        assertNull(customProviderConnection(settings(baseUrl = "   "), FakeAuth()))
        assertNull(customProviderConnection(settings(models = emptyList(), manualModels = emptyList()), FakeAuth()))
    }

    @Test
    fun theUrlComesFromSettingsAndTheKeyFromTheAuthStore() {
        val auth = FakeAuth(mutableMapOf(CUSTOM_PROVIDER.envVar to "sk-user-entered"))
        val connection = customProviderConnection(settings(), auth)!!
        assertEquals(CUSTOM_PROVIDER.id, connection.providerId)
        assertEquals("m1", connection.models.single().id)
        assertEquals("custom", connection.models.single().provider)
        // The stream function is constructed from the user's URL/key; the
        // connection exposes no secret.
        assertTrue(connection.streamFn != null)
    }

    @Test
    fun aKeylessLocalEndpointNeedsNoStoredKey() {
        val auth = FakeAuth()
        assertNull(customProviderConnection(settings(authMode = CustomAuthMode.API_KEY), auth))
        val keyless = customProviderConnection(settings(authMode = CustomAuthMode.KEYLESS), auth)
        assertTrue(keyless != null)
    }

    @Test
    fun manualModelsJoinTheDiscoveredList() {
        val connection = customProviderConnection(
            settings(models = listOf(CustomModel(id = "a")), manualModels = listOf("b", "a")),
            FakeAuth(mutableMapOf(CUSTOM_PROVIDER.envVar to "k")),
        )!!
        assertEquals(listOf("a", "b"), connection.models.map { it.id })
    }

    @Test
    fun userPinsAndFallbacksShapeTheLoopModel() {
        val models = customProviderModels(
            CustomProviderSettings(
                models = listOf(
                    CustomModel(id = "reasoner", reasoning = true, image = true),
                    CustomModel(id = "pinned", context = 1000, maxTokens = 100),
                ),
                overrides = mapOf(
                    "pinned" to CustomModelOverride(context = 2000, reasoning = false),
                ),
            ),
        )
        val reasoner = models.first { it.id == "reasoner" }
        assertTrue(reasoner.reasoning)
        assertEquals(listOf("text", "image"), reasoner.input)
        assertEquals(CUSTOM_MODEL_DEFAULT_CONTEXT_WINDOW, reasoner.contextWindow)
        assertTrue(ThinkingLevel.MEDIUM in reasoner.supportedThinkingLevels)

        val pinned = models.first { it.id == "pinned" }
        assertFalse(pinned.reasoning)
        assertEquals(listOf(ThinkingLevel.OFF), pinned.supportedThinkingLevels)
        assertEquals(2000L, pinned.contextWindow, "the user pin wins over discovery")
        assertEquals(100L, pinned.maxTokens)
        assertEquals(CUSTOM_MODEL_DEFAULT_MAX_TOKENS, customProviderModels(
            CustomProviderSettings(models = listOf(CustomModel(id = "plain"))),
        ).single().maxTokens)
    }

    @Test
    fun availabilityTracksTheUserConfiguration() {
        val previous = ConnectionSeams.customProviderAvailable
        try {
            var current = settings()
            val store = object : SettingsStore {
                override fun readSettings(): UserSettings = current
                override fun writeSettings(settings: UserSettings) { current = settings }
            }
            val auth = FakeAuth(mutableMapOf(CUSTOM_PROVIDER.envVar to "k"))
            installCustomProviderAvailability(store, auth)
            assertTrue(ConnectionSeams.customProviderAvailable())
            store.writeSettings(settings(baseUrl = null))
            assertFalse(ConnectionSeams.customProviderAvailable())
        } finally {
            ConnectionSeams.customProviderAvailable = previous
        }
    }

    @Test
    fun configuredEngineFactoryFollowsSettingsEditsWithoutARebuild() {
        var current = settings(baseUrl = null)
        val store = object : SettingsStore {
            override fun readSettings(): UserSettings = current
            override fun writeSettings(settings: UserSettings) { current = settings }
        }
        val auth = FakeAuth(mutableMapOf(CUSTOM_PROVIDER.envVar to "k"))
        val factory = configuredEngineFactory(store, auth)

        assertFailsWith<IllegalStateException> {
            factory.piEngineForSpec(ResolvedModelSpec(CUSTOM_PROVIDER.id, "m1"))
        }

        store.writeSettings(settings(models = listOf(CustomModel(id = "m1"))))
        assertEquals("m1", factory.piEngineForSpec(ResolvedModelSpec(CUSTOM_PROVIDER.id, "m1")).model.id)
        assertEquals(listOf(CUSTOM_PROVIDER.id), factory.registry.providerIds())

        // A second edit is visible through the SAME factory.
        store.writeSettings(settings(models = listOf(CustomModel(id = "m2"))))
        assertEquals("m2", factory.piEngineForSpec(ResolvedModelSpec(CUSTOM_PROVIDER.id, "m2")).model.id)
        assertNull(factory.registry.model(CUSTOM_PROVIDER.id, "m1"), "the snapshot reflects current settings")
    }
}

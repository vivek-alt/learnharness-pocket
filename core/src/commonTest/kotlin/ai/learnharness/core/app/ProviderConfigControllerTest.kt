package ai.learnharness.core.app

import ai.learnharness.core.ports.AuthStore
import ai.learnharness.core.ports.SettingsStore
import ai.learnharness.core.service.CUSTOM_PROVIDER
import ai.learnharness.core.settings.CustomAuthMode
import ai.learnharness.core.settings.CustomModel
import ai.learnharness.core.settings.CustomProviderSettings
import ai.learnharness.core.settings.UserSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The provider editor's save/read seam. */
class ProviderConfigControllerTest {
    private class FakeAuth(var values: MutableMap<String, String> = mutableMapOf()) : AuthStore {
        override fun authVars(): Map<String, String> = values
        override fun setAuthVar(name: String, value: String) { values[name] = value }
        override fun deleteAuthVar(name: String) { values.remove(name) }
    }

    private class FakeSettings(var current: UserSettings? = null) : SettingsStore {
        override fun readSettings(): UserSettings? = current
        override fun writeSettings(settings: UserSettings) { current = settings }
    }

    @Test
    fun readNeverReturnsTheSecretAndMergesModelIds() {
        val auth = FakeAuth(mutableMapOf(CUSTOM_PROVIDER.envVar to "sk-secret"))
        val settings = FakeSettings(
            UserSettings(
                customProvider = CustomProviderSettings(
                    baseUrl = "https://example.test/v1",
                    authMode = CustomAuthMode.API_KEY,
                    models = listOf(CustomModel(id = "discovered")),
                    manualModels = listOf("manual", "discovered"),
                ),
            ),
        )
        val view = StoreProviderConfigController(settings, auth).read()
        assertEquals("https://example.test/v1", view.baseUrl)
        assertEquals(listOf("manual", "discovered"), view.modelIds)
        assertTrue(view.hasStoredKey)
        assertFalse(view.keyless)
    }

    @Test
    fun saveNormalizesTheUrlStoresTheKeyAndPersistsManualModels() {
        val auth = FakeAuth()
        val settings = FakeSettings()
        val result = StoreProviderConfigController(settings, auth).save(
            baseUrl = "  https://Example.test/v1/// ",
            apiKey = "  sk-user  ",
            keyless = false,
            modelIds = listOf(" a ", "b", "a", ""),
        )
        assertEquals(ProviderConfigSaveResult.Saved, result)
        val custom = settings.current!!.customProvider!!
        assertEquals("https://example.test/v1", custom.baseUrl)
        assertEquals(CustomAuthMode.API_KEY, custom.authMode)
        assertEquals(listOf("a", "b"), custom.manualModels)
        assertEquals("sk-user", auth.values[CUSTOM_PROVIDER.envVar])
    }

    @Test
    fun aBlankKeyKeepsTheExistingOne() {
        val auth = FakeAuth(mutableMapOf(CUSTOM_PROVIDER.envVar to "existing"))
        val settings = FakeSettings()
        val result = StoreProviderConfigController(settings, auth).save(
            "https://example.test/v1", apiKey = null, keyless = false, modelIds = listOf("m"),
        )
        assertEquals(ProviderConfigSaveResult.Saved, result)
        assertEquals("existing", auth.values[CUSTOM_PROVIDER.envVar])
    }

    @Test
    fun keylessSaveRemovesTheStoredKey() {
        val auth = FakeAuth(mutableMapOf(CUSTOM_PROVIDER.envVar to "existing"))
        val settings = FakeSettings()
        val result = StoreProviderConfigController(settings, auth).save(
            "http://localhost:1234/v1", apiKey = null, keyless = true, modelIds = listOf("local"),
        )
        assertEquals(ProviderConfigSaveResult.Saved, result)
        assertEquals(CustomAuthMode.KEYLESS, settings.current!!.customProvider!!.authMode)
        assertFalse(auth.values.containsKey(CUSTOM_PROVIDER.envVar))
    }

    @Test
    fun invalidInputIsRejectedWithoutWriting() {
        val auth = FakeAuth()
        val settings = FakeSettings()
        val controller = StoreProviderConfigController(settings, auth)

        val badUrl = controller.save("not a url", "k", false, listOf("m")) as ProviderConfigSaveResult.Invalid
        assertTrue(badUrl.problems.any { it.contains("http(s)") })

        val noModels = controller.save("https://example.test/v1", "k", false, emptyList()) as ProviderConfigSaveResult.Invalid
        assertTrue(noModels.problems.any { it.contains("model id") })

        val noKey = controller.save("https://example.test/v1", null, false, listOf("m")) as ProviderConfigSaveResult.Invalid
        assertTrue(noKey.problems.any { it.contains("API key") })

        assertEquals(null, settings.current)
        assertTrue(auth.values.isEmpty())
    }

    @Test
    fun anEmptyUrlClearsTheProvider() {
        val auth = FakeAuth(mutableMapOf(CUSTOM_PROVIDER.envVar to "existing"))
        val settings = FakeSettings(
            UserSettings(customProvider = CustomProviderSettings(baseUrl = "https://example.test/v1")),
        )
        val result = StoreProviderConfigController(settings, auth).save("   ", null, false, emptyList())
        assertEquals(ProviderConfigSaveResult.Saved, result)
        assertEquals(null, settings.current!!.customProvider)
    }
}

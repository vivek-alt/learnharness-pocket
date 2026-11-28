package ai.learnharness.data.platform

import ai.learnharness.core.app.HarnessRuntime
import ai.learnharness.core.catalog.CatalogRuntime
import ai.learnharness.core.catalog.ModelCatalogService
import ai.learnharness.core.service.AUTH_PROVIDER_KEYS
import ai.learnharness.core.service.keyValue
import ai.learnharness.core.app.configuredEngineFactory
import ai.learnharness.core.app.installCustomProviderAvailability
import ai.learnharness.data.createRuntime
import kotlinx.coroutines.CoroutineScope

/**
 * Android composition root: build the user-configured engine factory from the
 * settings/auth stores, install the custom-endpoint availability gate, and
 * wire the storage adapters into the app-facing service band.
 *
 * The caller owns [scope] (single dispatcher — turns must not interleave) and
 * must call [HarnessRuntime.boot] once before accepting turns.
 */
fun AndroidPlatform.createRuntime(scope: CoroutineScope): HarnessRuntime {
    // The remote model catalog (models.dev). Without it the registry only ever
    // knew the ONE custom endpoint, so a keyed OpenAI/OpenRouter/… provider had
    // no models to offer — the picker stayed empty no matter what key you added.
    val catalog = ModelCatalogService(stores.modelCatalog)
    CatalogRuntime.install(catalog)

    val engineFactory = configuredEngineFactory(
        settingsStore = stores.settings,
        authStore = stores.auth,
        // Lazy on purpose: resolved per engine build, so a saved key or a
        // refreshed catalog takes effect on the next turn without a restart.
        extraConnections = {
            val keyed = AUTH_PROVIDER_KEYS.filter { keyValue(it.envVar) != null }.map { it.id }.toSet()
            catalog.connections(
                keyed = keyed,
                apiKeyFor = { id -> AUTH_PROVIDER_KEYS.firstOrNull { it.id == id }?.let { keyValue(it.envVar) } },
            )
        },
    )
    installCustomProviderAvailability(stores.settings, stores.auth)
    return stores.createRuntime(engineFactory = engineFactory, scope = scope)
}

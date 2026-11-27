package ai.learnharness.data.platform

import ai.learnharness.core.app.HarnessRuntime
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
    val engineFactory = configuredEngineFactory(
        settingsStore = stores.settings,
        authStore = stores.auth,
    )
    installCustomProviderAvailability(stores.settings, stores.auth)
    return stores.createRuntime(engineFactory = engineFactory, scope = scope)
}

package ai.learnharness.core.app

import ai.learnharness.core.ports.AuthStore
import ai.learnharness.core.service.ChatHandler
import ai.learnharness.core.service.ServiceEnv
import ai.learnharness.core.service.Stores
import ai.learnharness.core.service.installServiceRuntime
import kotlinx.coroutines.CoroutineScope

/**
 * The wired, app-facing runtime: the composition root's stores, the one turn
 * handler, and the in-process [HarnessService] the UI codes against.
 *
 * The platform still owns construction of [Stores] (storage adapters, provider
 * engine factory) and the scope; this runtime owns the service-band wiring so
 * every entry point sees the same singletons.
 */
class HarnessRuntime(
    val stores: Stores,
    val handler: ChatHandler,
    val service: TurnHarnessService,
) {
    /** Install worker admission policy and run boot-time service tasks. */
    suspend fun boot() = stores.boot()
}

/**
 * Wire the service band and the app-facing service.
 *
 * Call once at startup, on the platform's turn dispatcher scope. [compacting]
 * reports the compaction service's per-chat state (the service owns it; the
 * default reports false).
 */
fun createHarnessRuntime(
    stores: Stores,
    scope: CoroutineScope,
    authStore: AuthStore? = null,
    compacting: (chatId: String) -> Boolean = { false },
    env: ServiceEnv = ServiceEnv(),
): HarnessRuntime {
    // installServiceRuntime before the handler: keys/catalog/side-chat/wake
    // singletons must be live before any turn composes.
    installServiceRuntime(stores, authStore = authStore, scope = scope)
    val handler = ChatHandler(stores = stores, scope = scope, env = env)
    return HarnessRuntime(
        stores = stores,
        handler = handler,
        service = TurnHarnessService(stores = stores, handler = handler, compacting = compacting),
    )
}

package ai.learnharness.data

import ai.learnharness.core.agent.EngineFactory
import ai.learnharness.core.agent.tools.FileAccessPolicy
import ai.learnharness.core.app.HarnessRuntime
import ai.learnharness.core.app.createHarnessRuntime
import ai.learnharness.core.service.Stores
import kotlinx.coroutines.CoroutineScope

/**
 * The storage composition root's bridge to the service band: build the core
 * [Stores] from the concrete adapters and wire the app-facing runtime.
 *
 * The platform supplies [engineFactory] (provider connections → registry) and
 * the turn dispatcher [scope]; this function supplies the ONE store instance
 * every service reads and installs the settings-backed file-access policy
 * (the reference's composition-root responsibility).
 */
fun LearnHarnessStores.createRuntime(
    engineFactory: EngineFactory,
    scope: CoroutineScope,
): HarnessRuntime {
    val stores = Stores(
        chatStore = chats,
        graphStore = graph,
        jobStore = jobs,
        settingsStore = settings,
        engineFactory = engineFactory,
        reviewStore = reviewStore,
        sourceOrganizationStore = sourceOrganization,
        themeStore = themes,
        promptOverrides = prompts,
        fileAccessPolicyProvider = {
            val fileAccess = settings.readSettings()?.agent?.fileAccess
            if (fileAccess == null) {
                FileAccessPolicy(restricted = false, folders = emptyList())
            } else {
                FileAccessPolicy(restricted = fileAccess.restricted, folders = fileAccess.folders)
            }
        },
    )
    return createHarnessRuntime(stores = stores, scope = scope, authStore = auth)
}

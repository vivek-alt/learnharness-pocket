package ai.learnharness.data

import ai.learnharness.core.ports.AuthStore
import ai.learnharness.data.db.LearnHarnessDatabase
import ai.learnharness.data.filestore.FileStore
import ai.learnharness.data.store.JsonPromptOverrideStore
import ai.learnharness.data.store.JsonModelCatalogStore
import ai.learnharness.data.store.JsonPluginStateStore
import ai.learnharness.data.store.JsonSettingsStore
import ai.learnharness.data.store.JsonSourceOrganizationStore
import ai.learnharness.data.store.JsonThemeStore
import ai.learnharness.data.store.RoomChatStore
import ai.learnharness.data.store.RoomGraphStore
import ai.learnharness.data.store.RoomJobStore
import ai.learnharness.data.store.RoomRenderSettingsStore
import ai.learnharness.data.store.RoomReviewStore
import ai.learnharness.data.transfer.DesktopTransfer

/**
 * The ONE composition of the storage adapters. The app wires this exactly
 * once (Android with AndroidPlatform, JVM/desktop with JvmPlatform); nothing
 * else constructs stores. One writer per store is the caller's discipline —
 * the adapters are synchronous and single-process.
 */
class LearnHarnessStores(
    val database: LearnHarnessDatabase,
    val files: FileStore,
    val auth: AuthStore,
) {
    val chats = RoomChatStore(database)
    val graph = RoomGraphStore(database)
    val jobs = RoomJobStore(database)
    val settings = JsonSettingsStore(files)
    val themes = JsonThemeStore(files)
    val prompts = JsonPromptOverrideStore(files)
    val sourceOrganization = JsonSourceOrganizationStore(files)
    val renderSettings = RoomRenderSettingsStore(database)
    /** Plugin enable choices (`plugins-state.json`), one writer, like every store. */
    val pluginState = JsonPluginStateStore(files)
    /** The cached remote model catalog (`model-catalog.json`). */
    val modelCatalog = JsonModelCatalogStore(files)
    val reviewStore = RoomReviewStore(database)

    val transfer = DesktopTransfer(
        chats = chats,
        graph = graph,
        settings = settings,
        renderSettings = renderSettings,
        themes = themes,
        prompts = prompts,
        sourceOrganization = sourceOrganization,
        auth = auth,
    )

    fun close() {
        database.close()
    }
}

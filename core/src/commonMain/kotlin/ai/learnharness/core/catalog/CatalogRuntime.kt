package ai.learnharness.core.catalog

/**
 * The process-wide catalog service, installed once by the composition root (the
 * [ai.learnharness.core.agent.prompts.PromptAssets] pattern).
 *
 * Two callers: the app start path (`refreshIfStale`, so a fresh install or a
 * week-old cache refetches in the background) and the Models screen's refresh
 * action (`refresh`, explicit). The engine factory reads
 * [ModelCatalogService.connections] through its own dynamic lambda, so a
 * successful refresh lands without a restart.
 */
object CatalogRuntime {
    private var installed: ModelCatalogService? = null

    fun install(service: ModelCatalogService?) {
        installed = service
    }

    fun service(): ModelCatalogService? = installed

    /** Boot policy; null when nothing needed fetching. Never throws. */
    suspend fun refreshIfStale(): CatalogRefresh? =
        runCatching { installed?.refreshIfStale() }.getOrNull()

    /** Explicit refresh for the Models screen; null when no service is installed. */
    suspend fun refresh(): CatalogRefresh? =
        runCatching { installed?.refresh() }.getOrNull()
}

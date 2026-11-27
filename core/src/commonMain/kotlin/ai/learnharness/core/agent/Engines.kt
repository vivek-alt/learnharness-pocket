package ai.learnharness.core.agent

import ai.learnharness.core.agent.loop.LlmModel
import ai.learnharness.core.agent.loop.PiEngine
import ai.learnharness.core.agent.loop.StreamFunction
import ai.learnharness.core.agent.loop.SubscriptionDispatchLifecycle
import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.settings.defaultOrderLevel

/**
 * Engine resolution (port of the role→spec→engine half of src/agent/models.ts).
 * The reference resolves against pi-ai's federated catalogs; the Android port
 * resolves against a [ProviderRegistry] the platform populates from its
 * provider configuration. BYOK all the way down: a chain that ends empty
 * refuses honestly, never silently chooses another provider.
 */
data class ResolvedModelSpec(
    val provider: String,
    val id: String,
    /** Unset → the baked default order (first entry the model supports). */
    val thinkingLevel: ThinkingLevel? = null,
)

/** The platform-populated model catalog + provider stream functions. */
class ProviderRegistry {
    private val models = mutableMapOf<String, LlmModel>()
    private val providers = mutableMapOf<String, StreamFunction>()

    private fun key(provider: String, id: String) = "$provider:$id"

    fun registerModel(model: LlmModel) {
        models[key(model.provider, model.id)] = model
    }

    fun model(provider: String, id: String): LlmModel? = models[key(provider, id)]

    fun registerProvider(providerId: String, streamFn: StreamFunction) {
        providers[providerId] = streamFn
    }

    fun streamFn(provider: String): StreamFunction? = providers[provider]

    /**
     * Catalog enumeration for the picker projection (model-catalog.ts's
     * piModels().getProviders()/getModels()). Additive: the reference's
     * catalog is queryable, so the port exposes the same reads.
     */
    fun allModels(): List<LlmModel> = models.values.toList()

    fun providerIds(): List<String> = providers.keys.toList()
}

/**
 * Engine resolution over a registry snapshot. The snapshot may be DYNAMIC
 * ([registryProvider]): the configured-provider seam rebuilds it from the
 * user's settings on each resolution, so a URL/key/model edit lands without
 * reconstructing the composition root.
 */
class EngineFactory(
    private val registryProvider: () -> ProviderRegistry,
) {
    constructor(registry: ProviderRegistry) : this({ registry })

    /** The current registry snapshot (catalog reads use this). */
    val registry: ProviderRegistry get() = registryProvider()

    /**
     * The production engine for a resolved spec (catalog lookup + thinking clamp).
     * [lifecycle] observes subscription admission for the calls this engine
     * makes; [cacheRetention] is read per operation, exactly like the
     * reference's closure (an unset retention adds nothing).
     */
    fun piEngineForSpec(
        spec: ResolvedModelSpec,
        lifecycle: SubscriptionDispatchLifecycle? = null,
        cacheRetention: (() -> String?)? = null,
    ): PiEngine {
        val registry = registryProvider()
        val model = registry.model(spec.provider, spec.id)
            ?: throw IllegalStateException("${spec.provider} catalog has no model ${spec.id}")
        val baseStreamFn = registry.streamFn(spec.provider)
            ?: throw IllegalStateException("no provider registered for ${spec.provider}")
        // UNSET level → the baked default order (first entry the model
        // supports); SET level → pi's native nearest-clamp (model swaps keep
        // the user's intent and adapt honestly).
        val level = spec.thinkingLevel
            ?.let { clampThinkingLevel(model, it) }
            ?: defaultThinkingLevel(model)
        // The reference's wrapper: every operation re-reads the slot's
        // retention, pins the engine's clamped level, and hands subscription
        // streams the admission lifecycle.
        val streamFn = StreamFunction { requestModel, context, options, onDelta ->
            var requestOptions = options.copy(
                reasoning = if (level == ThinkingLevel.OFF) null else level,
            )
            val retention = cacheRetention?.invoke()
            if (retention != null) requestOptions = requestOptions.copy(cacheRetention = retention)
            if (lifecycle != null) requestOptions = requestOptions.copy(lifecycle = lifecycle)
            baseStreamFn.generate(requestModel, context, requestOptions, onDelta)
        }
        return PiEngine(model = model, streamFn = streamFn, level = level)
    }

    /**
     * pi-ai's clampThinkingLevel: an unsupported level translates to the
     * nearest supported one on the full scale; ties choose the HIGHER level.
     * (A model whose map cannot disable thinking clamps "off" UP to its
     * lowest supported level — the owner-pinned GLM/Claude Code behavior.)
     * Mirrors model-catalog's clamp-on-write helper; keep the two in sync.
     */
    private fun clampThinkingLevel(model: LlmModel, level: ThinkingLevel): ThinkingLevel {
        val supported = model.supportedThinkingLevels
        if (supported.isEmpty() || level in supported) return level
        val target = THINKING_SCALE.indexOf(level).coerceAtLeast(0)
        var best = supported.first()
        var bestDistance = kotlin.math.abs(THINKING_SCALE.indexOf(best) - target)
        for (candidate in supported.drop(1)) {
            val distance = kotlin.math.abs(THINKING_SCALE.indexOf(candidate) - target)
            if (distance < bestDistance ||
                (distance == bestDistance && THINKING_SCALE.indexOf(candidate) > THINKING_SCALE.indexOf(best))
            ) {
                best = candidate
                bestDistance = distance
            }
        }
        return best
    }

    /** The first entry of the baked default order the model supports. */
    private fun defaultThinkingLevel(model: LlmModel): ThinkingLevel =
        defaultOrderLevel(model.supportedThinkingLevels)
}

/** The thinking-level scale's order — pi's clamp distance is defined over it. */
private val THINKING_SCALE: List<ThinkingLevel> = listOf(
    ThinkingLevel.OFF,
    ThinkingLevel.MINIMAL,
    ThinkingLevel.LOW,
    ThinkingLevel.MEDIUM,
    ThinkingLevel.HIGH,
    ThinkingLevel.XHIGH,
    ThinkingLevel.MAX,
)

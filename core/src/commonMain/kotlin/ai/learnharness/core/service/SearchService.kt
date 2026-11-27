package ai.learnharness.core.service

import ai.learnharness.core.agent.tools.SEARCH_ENGINES
import ai.learnharness.core.agent.tools.SearchEngineId as ToolSearchEngineId
import ai.learnharness.core.agent.tools.SearchProvider
import ai.learnharness.core.agent.tools.SearchStatus
import ai.learnharness.core.agent.tools.providerForEngine
import ai.learnharness.core.agent.tools.resolveSearchEngineFor
import ai.learnharness.core.settings.SearchEngineId as SettingsSearchEngineId

/**
 * The search engines' server composition (search port + model slots wave,
 * 2026-09-20): the live-engine resolution the settings UI and the agent-layer
 * tool both read. The adapters themselves live in `agent/tools/Web.kt` (the
 * core search port); this module owns only the key/settings composition.
 *
 * Owner decisions (2026-09-20) baked in:
 *  - NO default engine: an engine is live iff its key is present (auth store
 *    or env — env wins, keyed via keys.ts keyValue).
 *  - Setting a key is ALL the user does — auto-detection: an explicit
 *    agent.search.engine pins the preference (when several keys are present
 *    the order is Tavily → Brave → Exa → Firecrawl → Ollama); without a pin,
 *    the first keyed engine wins.
 *  - An explicit choice does NOT silently fall back to another engine:
 *    engine pinned but its key missing = honestly unavailable.
 */

/** The engine's key (env-or-file; env wins) — null when the engine is not
 *  keyed, which by owner decision means NOT LIVE. */
private fun engineKey(id: ToolSearchEngineId): String? {
    val envVar = SEARCH_ENGINES.find { it.id == id }?.envVar
    val value = envVar?.let { keyValue(it) }
    return value?.takeIf { it.isNotEmpty() }
}

/** Every engine's live key, read fresh (the resolver's input). */
private fun engineKeys(): Map<ToolSearchEngineId, String?> {
    val keys = linkedMapOf<ToolSearchEngineId, String?>()
    for (engine in SEARCH_ENGINES) {
        val key = engineKey(engine.id)
        if (key != null) keys[engine.id] = key
    }
    return keys
}

/**
 * The live search state (the honest availability signal): reads the settings
 * record's pin + the auth store fresh each call, so a key saved mid-session
 * activates on the next check (no restart).
 */
fun searchStatus(): SearchStatus {
    val pinned = effectiveSettings().agent.search.engine?.let { it.toToolEngine() }
    val resolved = resolveSearchEngineFor(pinned, engineKeys())
    return SearchStatus(
        available = resolved.available,
        engine = resolved.engine,
        reason = resolved.reason,
    )
}

/** Search status only — research itself remains available without a key. */
fun searchAvailable(): Boolean = searchStatus().available

/**
 * The LIVE adapter, or null when unavailable. Composed fresh each call — the
 * tool layer calls this once per search, so key rotations take effect
 * immediately.
 */
fun searchProvider(): SearchProvider? {
    val pinned = effectiveSettings().agent.search.engine?.let { it.toToolEngine() }
    val resolved = resolveSearchEngineFor(pinned, engineKeys())
    if (!resolved.available) return null
    val key = resolved.key ?: return null
    val engine = resolved.engine ?: return null
    return providerForEngine(engine, key)
}

/**
 * RECONCILE: settings.SearchEngineId and agent.tools.SearchEngineId are two
 * mirrors of core/search.ts (the settings sanitizer declared its own before
 * the search port landed). Collapse them when the search port exposes the
 * settings type.
 */
private fun SettingsSearchEngineId.toToolEngine(): ToolSearchEngineId = when (this) {
    SettingsSearchEngineId.TAVILY -> ToolSearchEngineId.tavily
    SettingsSearchEngineId.BRAVE -> ToolSearchEngineId.brave
    SettingsSearchEngineId.EXA -> ToolSearchEngineId.exa
    SettingsSearchEngineId.FIRECRAWL -> ToolSearchEngineId.firecrawl
    SettingsSearchEngineId.OLLAMA -> ToolSearchEngineId.ollama
}

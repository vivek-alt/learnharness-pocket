package ai.learnharness.core.app

import ai.learnharness.core.agent.tools.SEARCH_ENGINES
import ai.learnharness.core.agent.tools.SearchStatus
import ai.learnharness.core.ports.AuthStore
import ai.learnharness.core.service.AUTH_KEYS
import ai.learnharness.core.service.AUTH_PROVIDER_ENV_VARS
import ai.learnharness.core.service.AUTH_PROVIDER_KEYS
import ai.learnharness.core.service.AuthEnvRecord
import ai.learnharness.core.service.AuthEnvStore
import ai.learnharness.core.service.AuthEnvironment
import ai.learnharness.core.service.AuthKeyInfo
import ai.learnharness.core.service.AuthKeyStatus
import ai.learnharness.core.service.AuthProviderInfo
import ai.learnharness.core.service.CUSTOM_AUTH_BINDING
import ai.learnharness.core.service.CUSTOM_PROVIDER
import ai.learnharness.core.service.KeyShapeResult
import ai.learnharness.core.service.authEnvRecord
import ai.learnharness.core.service.genericProviderKeyGuard
import ai.learnharness.core.service.isProviderEnvVar
import ai.learnharness.core.service.isWritableAuthKey
import ai.learnharness.core.service.resolveKeyStatuses
import ai.learnharness.core.service.validateKeyShape

/**
 * The Connections surface (Providers & keys) — the mobile face of the desktop
 * `components/settings/keys-section.tsx`.
 *
 * Reads project the catalog through [resolveKeyStatuses] (the same pure
 * projection the service band uses), so env precedence and masking can never
 * drift from `GET /api/keys`. Writes reuse the two shared shape gates
 * ([validateKeyShape] for curated tool keys, [genericProviderKeyGuard] for
 * model providers) and then mirror the service's env bookkeeping: a file write
 * is reflected into the env unless a REAL env var owns the name, and a delete
 * only un-reflects a value we put there.
 *
 * The store is constructor-injected (like [StoreSettingsController]) so the
 * whole surface is unit-testable with a fake [AuthStore]; [env] and
 * [envRecord] default to the process-wide env seam the service uses, so a
 * device build behaves exactly like `saveKey`/`deleteKey`.
 */

/** One key row — a model provider, a curated tool key, or (later) anything else. */
data class ConnectionsKeyRow(
    /** Stable row identity: the provider id (unique) or the curated key id. */
    val id: String,
    val label: String,
    /** The auth-store / env name the row writes to. */
    val envVar: String,
    val present: Boolean,
    val masked: String?,
    /** "env" | "file" | "none" — exactly the service's vocabulary. */
    val source: String,
    val description: String? = null,
    val docsUrl: String? = null,
) {
    /** A real environment variable owns this name: the UI must not offer delete. */
    val readOnlyWhenEnv: Boolean get() = source == "env"

    fun matches(query: String): Boolean = rowMatches(this, query)
}

/** The live search line the screen prints above the key groups. */
data class SearchLine(
    val available: Boolean,
    val engineName: String?,
    val reason: String,
)

/** The custom OpenAI-compatible endpoint, as the screen summarises it. */
data class CustomEndpointSummary(
    val configured: Boolean,
    val baseUrl: String?,
    /** The base URL, or "not set" — the exact string the card prints. */
    val summary: String,
)

/** Everything the screen renders, already resolved and ordered. */
data class ConnectionsView(
    /** The 36 plain-key model providers, A–Z by label. */
    val providers: List<ConnectionsKeyRow>,
    /** Deepgram first, then the search engines in catalog preference order. */
    val tools: List<ConnectionsKeyRow>,
    val search: SearchLine,
    val customEndpoint: CustomEndpointSummary,
)

sealed interface KeySaveOutcome {
    data class Saved(val row: ConnectionsKeyRow) : KeySaveOutcome
    data class Rejected(val message: String) : KeySaveOutcome
}

sealed interface KeyDeleteOutcome {
    data class Deleted(val row: ConnectionsKeyRow) : KeyDeleteOutcome
    data class Refused(val message: String) : KeyDeleteOutcome
}

interface ConnectionsController {
    fun read(): ConnectionsView

    /** The search line, re-read fresh — a saved key activates without a restart. */
    fun searchLine(): SearchLine

    fun searchEngineName(): String?

    /** Save one key by its env-var name; rejected pastes carry the shape message. */
    fun save(id: String, value: String): KeySaveOutcome

    fun delete(id: String): KeyDeleteOutcome

    fun customEndpointSummary(baseUrl: String?): CustomEndpointSummary
}

class StoreConnectionsController(
    private val authStore: AuthStore,
    private val env: AuthEnvStore = AuthEnvironment,
    private val envRecord: AuthEnvRecord = authEnvRecord(),
    private val searchStatusProvider: () -> SearchStatus = { ai.learnharness.core.service.searchStatus() },
    private val customEndpointUrl: () -> String? = { null },
) : ConnectionsController {

    override fun read(): ConnectionsView {
        val statuses = statuses()
        val providers = AUTH_PROVIDER_KEYS
            .map { providerRow(it, statuses) }
            .sortedWith(compareBy({ it.label.lowercase() }, { it.id }))
        val tools = curatedInfos().map { curatedRow(it, statuses) }
        return ConnectionsView(
            providers = providers,
            tools = tools,
            search = searchLine(),
            customEndpoint = customEndpointSummary(customEndpointUrl()),
        )
    }

    override fun searchLine(): SearchLine {
        val status = searchStatusProvider()
        val name = status.engine?.let { active ->
            SEARCH_ENGINES.firstOrNull { it.id == active }?.label
        }
        return SearchLine(
            available = status.available && name != null,
            engineName = if (status.available) name else null,
            reason = status.reason,
        )
    }

    override fun searchEngineName(): String? = searchLine().engineName

    override fun save(id: String, value: String): KeySaveOutcome {
        if (!isWritableAuthKey(id)) {
            return KeySaveOutcome.Rejected(notEditableMessage(id))
        }
        val shape = if (isProviderEnvVar(id)) {
            genericProviderKeyGuard(id, value)
        } else {
            validateKeyShape(id, value)
        }
        if (shape is KeyShapeResult.Invalid) return KeySaveOutcome.Rejected(shape.error)

        val trimmed = value.trim()
        authStore.setAuthVar(id, trimmed)
        reflect(id, trimmed)
        val row = rowFor(id) ?: return KeySaveOutcome.Rejected(notEditableMessage(id))
        return KeySaveOutcome.Saved(row)
    }

    override fun delete(id: String): KeyDeleteOutcome {
        if (!isWritableAuthKey(id)) return KeyDeleteOutcome.Refused(notEditableMessage(id))
        val before = rowFor(id) ?: return KeyDeleteOutcome.Refused(notEditableMessage(id))
        if (before.readOnlyWhenEnv) {
            return KeyDeleteOutcome.Refused(
                "${before.label} is set by the environment, so it cannot be removed here.",
            )
        }
        authStore.deleteAuthVar(id)
        unreflect(id)
        val after = rowFor(id) ?: before.copy(present = false, masked = null, source = "none")
        return KeyDeleteOutcome.Deleted(after)
    }

    override fun customEndpointSummary(baseUrl: String?): CustomEndpointSummary {
        val clean = baseUrl?.trim().orEmpty()
        return CustomEndpointSummary(
            configured = clean.isNotEmpty(),
            baseUrl = clean.takeIf { it.isNotEmpty() },
            summary = if (clean.isEmpty()) "not set" else clean,
        )
    }

    // ─── projection ─────────────────────────────────────────────────────────

    private fun statuses(): Map<String, AuthKeyStatus> {
        val fileVars = authStore.authVars()
        val snapshot = if (envKeysIgnored()) {
            emptyMap()
        } else {
            managedNames(fileVars).associateWith { name -> env.get(name) }
        }
        return resolveKeyStatuses(
            fileVars = fileVars,
            env = snapshot,
            realEnv = if (envKeysIgnored()) emptySet() else envRecord.realEnv.toSet(),
            providerEnvVars = AUTH_PROVIDER_ENV_VARS + CUSTOM_PROVIDER.envVar,
        ).associateBy { it.id }
    }

    private fun managedNames(fileVars: Map<String, String>): Set<String> {
        val names = linkedSetOf<String>()
        names.addAll(AUTH_KEYS.map { it.id })
        names.addAll(AUTH_PROVIDER_ENV_VARS)
        names.add(CUSTOM_PROVIDER.envVar)
        names.addAll(fileVars.keys.filter { it != CUSTOM_AUTH_BINDING })
        return names
    }

    private fun providerRow(
        info: AuthProviderInfo,
        statuses: Map<String, AuthKeyStatus>,
    ): ConnectionsKeyRow {
        val status = statuses[info.envVar]
        return ConnectionsKeyRow(
            id = info.id,
            label = info.label,
            envVar = info.envVar,
            present = status?.present == true,
            masked = status?.masked,
            source = status?.source ?: "none",
        )
    }

    private fun curatedRow(info: AuthKeyInfo, statuses: Map<String, AuthKeyStatus>): ConnectionsKeyRow {
        val status = statuses[info.id]
        return ConnectionsKeyRow(
            id = info.id,
            label = info.label,
            envVar = info.id,
            present = status?.present == true,
            masked = status?.masked,
            source = status?.source ?: "none",
            description = info.description,
            docsUrl = info.docsUrl,
        )
    }

    /** Deepgram (dictation) first, the search engines in catalog order, then any future key. */
    private fun curatedInfos(): List<AuthKeyInfo> {
        val dictation = AUTH_KEYS.filter { it.id == DICTATION_KEY_ID }
        val engines = SEARCH_ENGINES.mapNotNull { engine ->
            AUTH_KEYS.firstOrNull { it.id == engine.envVar }
        }
        val leading = dictation + engines
        return leading + AUTH_KEYS.filter { key -> leading.none { it.id == key.id } }
    }

    private fun rowFor(envVar: String): ConnectionsKeyRow? {
        val statuses = statuses()
        AUTH_PROVIDER_KEYS.firstOrNull { it.envVar == envVar }?.let { return providerRow(it, statuses) }
        return curatedInfos().firstOrNull { it.id == envVar }?.let { curatedRow(it, statuses) }
    }

    // ─── the env seam (mirrors Keys.saveKey/deleteKey) ──────────────────────

    private fun reflect(id: String, value: String) {
        // A REAL env var always wins: persist the file copy for when the env
        // goes away, but never shadow the process value.
        if (id in envRecord.realEnv) return
        env.set(id, value)
        envRecord.fillGap.add(id)
    }

    private fun unreflect(id: String) {
        if (id in envRecord.fillGap && id !in envRecord.realEnv) {
            env.delete(id)
            envRecord.fillGap.remove(id)
        }
    }

    private fun envKeysIgnored(): Boolean = env.get(LH_IGNORE_ENV_KEYS) == "1"

    private fun notEditableMessage(id: String): String = when (id) {
        CUSTOM_PROVIDER.envVar, CUSTOM_AUTH_BINDING -> "Use the custom endpoint editor for that key"
        else -> "Unknown key \"$id\""
    }

    private companion object {
        const val DICTATION_KEY_ID = "DEEPGRAM_API_KEY"
        const val LH_IGNORE_ENV_KEYS = "LH_IGNORE_ENV_KEYS"
    }
}

/**
 * Providers with no key yet — the Add-provider sheet's list. Present (file or
 * env) providers are omitted: adding a second key is a save, not an add.
 */
fun providersMissingKey(rows: List<ConnectionsKeyRow>): List<ConnectionsKeyRow> =
    rows.filter { !it.present }

/** Case-insensitive filter over label, id and env var; subsequence as a fuzzy fallback. */
fun filterProviderRows(rows: List<ConnectionsKeyRow>, query: String): List<ConnectionsKeyRow> =
    rows.filter { rowMatches(it, query) }

private fun rowMatches(row: ConnectionsKeyRow, query: String): Boolean {
    val needle = query.trim().lowercase()
    if (needle.isEmpty()) return true
    val haystacks = listOf(row.label, row.id, row.envVar).map { it.lowercase() }
    return needle.split(' ').filter { it.isNotEmpty() }.all { token ->
        haystacks.any { it.contains(token) || it.isSubsequenceOf(token) }
    }
}

/** "tvly" matches "TAVILY_API_KEY" the way a quick thumb-type expects. */
private fun String.isSubsequenceOf(needle: String): Boolean {
    var at = 0
    for (char in this) {
        if (at < needle.length && char == needle[at]) at += 1
    }
    return at == needle.length
}

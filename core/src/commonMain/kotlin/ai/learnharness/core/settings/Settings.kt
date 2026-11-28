package ai.learnharness.core.settings

import ai.learnharness.core.contracts.CLAUDE_CODE_PROVIDER
import ai.learnharness.core.contracts.ModelPin
import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.theme.AppearanceColorOverrides
import ai.learnharness.core.theme.isThemeId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.math.floor
import kotlin.math.round

/**
 * THE USER SETTINGS RECORD's shape + sanitizer (settings-storage wave,
 * 2026-09-19): one versioned, DELTA-shaped record at the data-dir seam
 * holding every non-secret product preference.
 *
 * DELTA SEMANTICS (owner decision, 2026-09-19): the record stores EXPLICIT
 * user choices only — ABSENT keys resolve to the factory defaults compiled
 * into this module (FACTORY_SETTINGS). MODELS are the exception (owner,
 * 2026-09-22 — BYOK all the way down): no factory pins exist, so an absent
 * model key resolves to EMPTY and the per-need gates refuse honestly. A
 * software update that ADDS a knob therefore needs no migration: old
 * records simply lack the new keys. `version` is a PRIVATE schema counter
 * for BREAKING shape changes only (field renamed / meaning changed) —
 * unrelated to the app release version.
 *
 * Sanitizer contract (mirrors render-settings.ts discipline): whatever
 * arrives from disk or the network passes through sanitizeUserSettings
 * before use — never trusted raw. Strict on known fields, PRESERVES
 * unknown keys verbatim (a newer record must never be destroyed by an
 * older app reading it). Invalid known values degrade gracefully:
 * out-of-range numbers CLAMP, wrong-typed/invalid fields DROP (resolve to
 * factory default), never throw. File-access policy is the exception:
 * malformed policy stays restricted/empty, never default-unrestricted.
 *
 * The resolved (fully concrete) view lives in settings-resolution.ts.
 */

/** The schema version this code understands. Bump ONLY for breaking shape
 *  changes (a field renamed/meaning changed); pure additions never bump. */
const val CURRENT_SETTINGS_VERSION = 1

/**
 * The background-agent roles whose models the Agent settings expose.
 * The conversation pair (prober/teacher) stays out — chat-controlled via
 * the strong slot (one controller, the model picker).
 */
@Serializable
enum class BackgroundModelRole {
    @SerialName("researcher") RESEARCHER,
    @SerialName("demoBuilder") DEMO_BUILDER,
    @SerialName("visualMaker") VISUAL_MAKER,
    @SerialName("extractor") EXTRACTOR,
    @SerialName("auditor") AUDITOR,
    // Side questions (#16): listed here for the schema-level override only
    // (agent.models.sideQuestion). The role itself runs in the foreground,
    // despite the list's name.
    @SerialName("sideQuestion") SIDE_QUESTION,
}

val BACKGROUND_MODEL_ROLES: List<BackgroundModelRole> = listOf(
    BackgroundModelRole.RESEARCHER,
    BackgroundModelRole.DEMO_BUILDER,
    BackgroundModelRole.VISUAL_MAKER,
    BackgroundModelRole.EXTRACTOR,
    BackgroundModelRole.AUDITOR,
    BackgroundModelRole.SIDE_QUESTION,
)

/** A per-role model/thinking override — every field independent (absent
 *  field = that aspect falls back to config.ts's pin for the role). */
@Serializable
data class RoleModelOverride(
    /** The model swap: both coordinates or neither (mirrors ChatSettings.model). */
    val model: ModelPin? = null,
    /** The thinking budget swap. */
    val thinkingLevel: ThinkingLevel? = null,
)

// ─── Model slots (model slots wave, 2026-09-20) ──────────────────────────────

/**
 * The capability tiers a user can pin models into (owner-settled mapping):
 * strong = prober + teacher (also the per-session default-teacher
 * starting point); cheap = researcher, demo-builder, extractor, auditor;
 * vision = visual-maker + pdf-reader. Resolution per role:
 * ROLE OVERRIDE → slot → factory pin.
 */
@Serializable
enum class ModelSlotName {
    @SerialName("strong") STRONG,
    @SerialName("cheap") CHEAP,
    @SerialName("vision") VISION,
}

val MODEL_SLOTS: List<ModelSlotName> = listOf(
    ModelSlotName.STRONG,
    ModelSlotName.CHEAP,
    ModelSlotName.VISION,
)

/**
 * The DEFAULT thinking level for UNSET levels only (owner, 2026-09-22):
 * a slot/override/chat that names a model but no thinking level resolves
 * to the FIRST entry in this order that the model supports; a
 * non-reasoning model resolves "off" regardless. EXPLICITLY set levels
 * never consult this list — they clamp nearest on model switches.
 */
val DEFAULT_THINKING_ORDER: List<ThinkingLevel> = listOf(
    ThinkingLevel.MEDIUM,
    ThinkingLevel.LOW,
    ThinkingLevel.HIGH,
    ThinkingLevel.MINIMAL,
    ThinkingLevel.XHIGH,
    ThinkingLevel.MAX,
)

/**
 * The level a fresh pick of `supported` populates with. Empty support
 * (shouldn't happen — the catalog always reports at least ["off"]) resolves
 * "off", matching the server's fallback. (Port of
 * `components/thinking-default.ts`; the ordering's ONLY purpose is first
 * assignment.)
 */
fun defaultOrderLevel(supported: List<ThinkingLevel>): ThinkingLevel {
    for (level in DEFAULT_THINKING_ORDER) {
        if (level in supported) return level
    }
    return supported.firstOrNull() ?: ThinkingLevel.OFF
}

/**
 * An EXPLICIT level always rides — even when the fresh pick's model doesn't
 * support it: the WRITE clamps it to the nearest supported level
 * server-side, and the cross-surface signal re-reads so the clamped truth
 * displays. The ordering only assigns FIRST: when no explicit level exists,
 * a fresh model pick populates the ordering's level for that model (the
 * unset state can never re-enter).
 */
fun populateLevel(explicit: ThinkingLevel?, supported: List<ThinkingLevel>): ThinkingLevel =
    explicit ?: defaultOrderLevel(supported)

/**
 * The machine-readable NOT-CONFIGURED refusal envelope (owner, 2026-09-22):
 * every per-need gate — the turn gate, a job spawn, a notes import —
 * refuses with this exact shape. HTTP callers get 503 + this JSON;
 * in-band consumers (the job record's error field) carry the human
 * `error` line. `missing` names the slot TIER(S) the refused action needs
 * and found unset.
 */
const val MODELS_NOT_CONFIGURED_CODE = "models_not_configured"

@Serializable
data class ModelsNotConfigured(
    /** Human-readable — safe to render as-is. */
    val error: String,
    /** The machine discriminator the client switches on. */
    val code: String,
    /** Which slot tiers the refused action needs ("strong" | "cheap" | "vision"). */
    val missing: List<ModelSlotName> = emptyList(),
)

private const val MODELS_REFUSAL_ERROR = "No model configured — set up your models first"

fun modelsNotConfigured(missing: List<ModelSlotName>): ModelsNotConfigured {
    return ModelsNotConfigured(
        error = MODELS_REFUSAL_ERROR,
        code = MODELS_NOT_CONFIGURED_CODE,
        missing = missing,
    )
}

/**
 * The refusal error text (BYOK, 2026-09-22): job/turn surfaces compose the
 * record wording around this prefix; UI consumers detect refused work by
 * it (info tone, not scary-error) — the envelope's home module owns the
 * string so the writer and the matcher can never drift.
 */
fun isModelsRefusal(error: String?): Boolean {
    return error != null && error.startsWith(MODELS_REFUSAL_ERROR)
}

/** The typed throw for in-process seams (extraction pipeline): callers
 *  catch it to skip honestly (trigger) or surface the 503 envelope
 *  (routes) instead of logging a failure. */
class ModelsNotConfiguredError(missing: List<ModelSlotName>) : Exception() {
    val envelope: ModelsNotConfigured = modelsNotConfigured(missing)
    override val message: String? = envelope.error
}

/**
 * The key-presence refusal (provider-key interlude, owner, 2026-09-25):
 * a PINNED model is not enough — its provider's key must be present, or
 * the action dies mid-stream masked to a generic error. Same envelope
 * family as modelsNotConfigured: HTTP callers get 503 + this JSON;
 * in-band consumers carry the human `error` line. `provider` names whose
 * key is gone; `slots` names the slot tier(s) the refused action resolves
 * to that provider.
 */
const val PROVIDER_KEY_MISSING_CODE = "provider_key_missing"

@Serializable
data class ProviderKeyMissing(
    /** Human-readable — safe to render as-is. */
    val error: String,
    /** The machine discriminator the client switches on. */
    val code: String,
    /** The provider whose key is gone, e.g. "openrouter". */
    val provider: String,
    /** Which slot tiers the refused action resolves to that provider. */
    val slots: List<ModelSlotName> = emptyList(),
)

/** The refusal wording's invariant tail — the matcher below keys on it
 *  (the label prefix varies by provider). */
private const val PROVIDER_KEY_MISSING_TAIL = "key is set — add one in Settings → Keys"
private const val CLAUDE_CODE_UNAVAILABLE =
    "Claude Code is unavailable. Enable and set it up in Settings → Providers."

// RECONCILE: private mirror of auth-keys.ts AUTH_PROVIDER_KEYS (id + label
// only — the fields providerKeyMissing reads). The auth-keys port owns the
// full catalog (descriptions, docs urls, env vars); this mirror exists so
// the refusal label lookup cannot drift before that port lands.
private val AUTH_PROVIDER_LABELS: List<Pair<String, String>> = listOf(
    "ant-ling" to "Ant Ling",
    "anthropic" to "Anthropic",
    "baseten" to "Baseten",
    "cerebras" to "Cerebras",
    "deepseek" to "DeepSeek",
    "fireworks" to "Fireworks",
    "google" to "Google",
    "groq" to "Groq",
    "huggingface" to "Hugging Face",
    "kimi-coding" to "Kimi For Coding",
    "meta" to "Meta",
    "minimax" to "MiniMax",
    "minimax-cn" to "MiniMax CN",
    "mistral" to "Mistral",
    "moonshotai" to "Moonshot AI",
    "moonshotai-cn" to "Moonshot AI CN",
    "nvidia" to "NVIDIA",
    "openai" to "OpenAI",
    "opencode" to "OpenCode Zen",
    "opencode-go" to "OpenCode Go",
    "openrouter" to "OpenRouter",
    "qwen-token-plan" to "Qwen Token Plan",
    "qwen-token-plan-cn" to "Qwen Token Plan CN",
    "qwen-token-plan-individual" to "Qwen Token Plan Individual",
    "radius" to "Radius",
    "together" to "Together",
    "typesafe" to "TypeSafe",
    "vercel-ai-gateway" to "Vercel AI Gateway",
    "xai" to "xAI",
    "xiaomi" to "Xiaomi",
    "xiaomi-token-plan-ams" to "Xiaomi Token Plan AMS",
    "xiaomi-token-plan-cn" to "Xiaomi Token Plan CN",
    "xiaomi-token-plan-sgp" to "Xiaomi Token Plan SGP",
    "zai" to "Z.AI",
    "zai-coding-cn" to "Z.AI Coding CN",
)

fun providerKeyMissing(provider: String, slots: List<ModelSlotName>): ProviderKeyMissing {
    val label = AUTH_PROVIDER_LABELS.firstOrNull { it.first == provider }?.second ?: provider
    val error = if (provider == CLAUDE_CODE_PROVIDER) {
        CLAUDE_CODE_UNAVAILABLE
    } else {
        "No $label $PROVIDER_KEY_MISSING_TAIL"
    }
    return ProviderKeyMissing(
        error = error,
        code = PROVIDER_KEY_MISSING_CODE,
        provider = provider,
        slots = slots,
    )
}

/**
 * The refusal error text (same discipline as isModelsRefusal): UI
 * consumers detect key-refused work by the wording (info tone, not
 * scary-error) — the envelope's home module owns the string so the
 * writer and the matcher can never drift.
 */
fun isProviderKeyRefusal(error: String?): Boolean {
    return error != null && (error.endsWith(PROVIDER_KEY_MISSING_TAIL) || error == CLAUDE_CODE_UNAVAILABLE)
}

/** The typed throw for in-process seams (extraction pipeline) — the
 *  ProviderKeyMissing sibling of ModelsNotConfiguredError: callers catch
 *  it to skip honestly (trigger) or surface the 503 envelope (routes). */
class ProviderKeyMissingError(provider: String, slots: List<ModelSlotName>) : Exception() {
    val envelope: ProviderKeyMissing = providerKeyMissing(provider, slots)
    override val message: String? = envelope.error
}

// RECONCILE: pi-ai's CacheRetention ("none" | "short" | "long") — declared
// here because the settings record is its only core consumer.
@Serializable
enum class CacheRetention {
    @SerialName("none") NONE,
    @SerialName("short") SHORT,
    @SerialName("long") LONG,
}

val CACHE_RETENTIONS: List<CacheRetention> = listOf(
    CacheRetention.NONE,
    CacheRetention.SHORT,
    CacheRetention.LONG,
)

/** Stored model-slot preferences. A slot is configured only when model is
 *  present; sanitized level-only records can be retained but resolve as unset.
 *  A thinking level alone does not select an implicit fallback model. */
@Serializable
data class ModelSlot(
    /** Native Pi preference. Absent leaves Pi/environment behavior unchanged. */
    val cacheRetention: CacheRetention? = null,
    /** Configured model coordinates; provider and id must be supplied together. */
    val model: ModelPin? = null,
    /** Optional thinking level used with this slot's configured model. */
    val thinkingLevel: ThinkingLevel? = null,
)

/**
 * The `models` settings section (owner decision 2026-09-20: a dedicated
 * section — slots are engine-level choices, not one session's). All slots
 * optional: an absent slot means every role of its tier runs whatever the
 * deeper tiers of the chain resolve to (per-role override → factory pin).
 */
@Serializable
data class ModelsSettings(
    val strong: ModelSlot? = null,
    val cheap: ModelSlot? = null,
    val vision: ModelSlot? = null,
)

// ─── Custom OpenAI-compatible endpoint ───────────────────────────────────────
// ONE user-configured OpenAI-compatible server (vLLM / Ollama / a proxy). It is
// one more provider in the Keys list, keyed by a base URL instead of an env var.
// NON-SECRET config only (base URL + discovered model ids); the API key is a
// secret in the auth store, never here.

/** Budget fallbacks only; custom endpoint pricing is unknown. */
const val CUSTOM_MODEL_DEFAULT_CONTEXT_WINDOW = 8192L
const val CUSTOM_MODEL_DEFAULT_MAX_TOKENS = 4096L

/** Custom budgets accept every positive integer, including small output caps. */
const val CUSTOM_MODEL_PIN_FLOOR = 1L

/**
 * One discovered custom model. `image`/`reasoning`/`context`/`maxTokens` are
 * detected from the endpoint's /models metadata; anything it omits falls back
 * to a default.
 */
@Serializable
data class CustomModel(
    val id: String,
    /** Accepts image input (Vision-capable). Default false (text-only). */
    val image: Boolean? = null,
    /** Accepts a reasoning effort (thinking). Default false → the only
     *  thinking level is "off", exactly like a non-reasoning built-in. */
    val reasoning: Boolean? = null,
    /** Context window in tokens, from the endpoint. Absent → the default. */
    val context: Long? = null,
    /** Max output tokens, from the endpoint. Absent → the default. */
    val maxTokens: Long? = null,
)

/**
 * A user pin for one custom model: it beats what the endpoint publishes
 * (owner ruling — explicit user intent wins; a local server's number is
 * often wrong or absent). Absent field = no pin. `reasoning` is tri-state:
 * true declares reasoning support, false removes that declaration, absent
 * uses discovery. This is NOT a backend execution/disable switch.
 */
@Serializable
data class CustomModelOverride(
    val context: Long? = null,
    val maxTokens: Long? = null,
    val reasoning: Boolean? = null,
)

/** The single custom endpoint's stored config (delta section). */
@Serializable
data class CustomProviderSettings(
    /** Server-owned random authorization nonce; never a credential hash. */
    val credentialBindingId: String? = null,
    /** Explicit authentication intent; never inferred from a saved key. */
    val authMode: CustomAuthMode? = null,
    /** Normalized base URL (see normalizeBaseUrl). Empty/absent = not configured. */
    val baseUrl: String? = null,
    /** Models this endpoint offers: advertised ids merged with the typed
     *  manual ones (rewritten on connect; a failed probe keeps the same
     *  endpoint's last snapshot). */
    val models: List<CustomModel> = emptyList(),
    /** User pins keyed by model id — pure user intent, never rewritten by
     *  discovery, pruned on connect to the ids that connect offers. */
    val overrides: Map<String, CustomModelOverride> = emptyMap(),
    /** Model ids the user typed by hand, for an endpoint that publishes no
     *  usable /models list. Kept apart from the snapshot so a reconnect can
     *  re-merge them after discovery refreshes. */
    val manualModels: List<String> = emptyList(),
)

@Serializable
enum class CustomAuthMode {
    @SerialName("keyless") KEYLESS,
    @SerialName("apiKey") API_KEY,
}

fun parseModelIds(raw: JsonElement?): List<String> {
    val items: List<JsonElement> = when {
        raw is JsonPrimitive && raw.isString ->
            raw.content.split(Regex("[\\s,]+")).map { JsonPrimitive(it) }
        raw is JsonArray -> raw.toList()
        else -> emptyList()
    }
    val ids = linkedSetOf<String>()
    for (item in items) {
        val s = item.elementStr() ?: continue
        val trimmed = s.trim()
        if (trimmed.isNotEmpty()) ids.add(trimmed)
    }
    return ids.toList()
}

private val URL_SCHEME = Regex("^([a-zA-Z][a-zA-Z0-9+.\\-]*):")
private val TRAILING_SLASHES = Regex("/+$")

/**
 * Canonical base-URL form (single source): trims, requires absolute http(s),
 * drops trailing slashes. Returns "" for anything invalid ("not configured").
 *
 * Hand-rolled WHATWG-subset parsing (no java.net.URL in commonMain): skips
 * authority slashes like the special-scheme state, refuses credentials
 * (any non-empty userinfo before "@"), query/hash, and non-numeric ports;
 * lowercases the host and strips default ports. Deviations from the
 * reference's `new URL`: backslash-as-slash is not honored, and path
 * percent-encoding only covers spaces.
 */
fun normalizeBaseUrl(raw: String): String {
    val value = raw.trim()
    if (value.isEmpty()) return ""
    if (value.contains("?") || value.contains("#")) return ""
    val schemeMatch = URL_SCHEME.find(value) ?: return ""
    val scheme = schemeMatch.groupValues[1].lowercase()
    if (scheme != "http" && scheme != "https") return ""
    var rest = value.substring(schemeMatch.value.length)
    while (rest.startsWith("/")) rest = rest.substring(1)
    val slash = rest.indexOf('/')
    val authority = if (slash >= 0) rest.substring(0, slash) else rest
    val path = if (slash >= 0) rest.substring(slash) else "/"
    if (authority.any { it.isWhitespace() }) return ""
    // url.username || url.password: any non-empty userinfo before "@"
    // refuses; a bare "@host" (empty userinfo) is legal.
    val at = authority.lastIndexOf('@')
    val hostPort = if (at >= 0) {
        if (authority.substring(0, at).isNotEmpty()) return ""
        authority.substring(at + 1)
    } else {
        authority
    }
    var host = hostPort
    var port: String? = null
    if (host.startsWith("[")) {
        val close = host.indexOf(']')
        if (close < 0) return ""
        val after = host.substring(close + 1)
        if (after.isNotEmpty()) {
            if (!after.startsWith(":")) return ""
            port = after.substring(1)
        }
        host = host.substring(0, close + 1)
    } else {
        val colon = host.indexOf(':')
        if (colon >= 0) {
            if (host.indexOf(':', colon + 1) >= 0) return ""
            port = host.substring(colon + 1)
            host = host.substring(0, colon)
        }
    }
    if (port != null && port.isNotEmpty()) {
        if (!port.all { it.isDigit() } || port.toIntOrNull() == null || port.toInt() > 65535) return ""
        val isDefault = (port == "80" && scheme == "http") || (port == "443" && scheme == "https")
        if (!isDefault) host = "$host:$port"
        // an empty port string reads as the default port — stripped, like
        // the URL class's normalization.
    }
    if (host.isEmpty()) return ""
    host = host.lowercase()
    return scheme + "://" + host + path.replace(" ", "%20").replace(TRAILING_SLASHES, "")
}

/**
 * THE single source of "is the custom endpoint usable?": a non-empty base URL.
 * Key presence is deliberately excluded (keyless local servers are allowed).
 */
fun customProviderUsable(cp: CustomProviderSettings?): Boolean {
    return !cp?.baseUrl.isNullOrEmpty()
}

/**
 * First-run gate (model-slots wave, owner 2026-09-20): the app refuses
 * to start chats until the user has actively picked all three slots —
 * there ARE no defaults for 33 providers; a configured app is one whose
 * models section carries a model in every slot. Thinking levels stay
 * optional (absent = the resolved tier's budget).
 */
fun slotsConfigured(models: ModelsSettings?): Boolean {
    return models?.strong?.model != null && models?.cheap?.model != null && models?.vision?.model != null
}

// RECONCILE: mirrors config.ts ModelRole — declared here because ROLE_SLOT
// (below) is its only core consumer. The conversation pair (prober/teacher)
// resolves chat.model → strong slot; background roles resolve their own
// override → tier slot.
@Serializable
enum class ModelRole {
    @SerialName("prober") PROBER,
    @SerialName("teacher") TEACHER,
    @SerialName("researcher") RESEARCHER,
    @SerialName("demoBuilder") DEMO_BUILDER,
    @SerialName("visualMaker") VISUAL_MAKER,
    @SerialName("pdfReader") PDF_READER,
    @SerialName("extractor") EXTRACTOR,
    @SerialName("auditor") AUDITOR,
    @SerialName("sideQuestion") SIDE_QUESTION,
}

/**
 * Which slot a role draws from (model slots wave, 2026-09-20). Includes the
 * conversation pair and pdfReader (not BackgroundModelRoles — the slot
 * tier spans every role; only background roles surface per-role overrides).
 */
val ROLE_SLOT: Map<ModelRole, ModelSlotName> = mapOf(
    ModelRole.PROBER to ModelSlotName.STRONG,
    ModelRole.TEACHER to ModelSlotName.STRONG,
    ModelRole.RESEARCHER to ModelSlotName.CHEAP,
    ModelRole.DEMO_BUILDER to ModelSlotName.CHEAP,
    ModelRole.EXTRACTOR to ModelSlotName.CHEAP,
    ModelRole.AUDITOR to ModelSlotName.CHEAP,
    ModelRole.VISUAL_MAKER to ModelSlotName.VISION,
    ModelRole.PDF_READER to ModelSlotName.VISION,
    // the conversation chain, like prober/teacher (resolveSideQuestionSpec)
    ModelRole.SIDE_QUESTION to ModelSlotName.STRONG,
)

/** General settings — app-level behavior. Version DISPLAY and plans login
 *  live outside the record by owner decision. */
@Serializable
data class GeneralSettings(
    /** Automatic startup/24h update checks (default ON). Manual checks bypass this. */
    val autoUpdate: Boolean? = null,
)

// RECONCILE: mirrors core/dictation.ts DictationLanguage (Nova-3 monolingual
// codes + "multi"). The dictation port owns the canonical table + labels;
// the sanitizer needs only the membership check, so the codes are mirrored
// here to keep the read side exact until then.
typealias DictationLanguage = String

/** One app-wide dictation preference, shared by every composer. */
@Serializable
data class DictationSettings(
    val language: DictationLanguage? = null,
)

/** Agent settings — everything about the non-conversation machinery. */
@Serializable
data class AgentSettings(
    /** Maximum simultaneous background-worker model requests (default 8).
     *  Direct conversations bypass this limit. Positive safe integers only:
     *  no arbitrary ceiling, rounding, or clamping. */
    val workerRequestConcurrency: Long? = null,
    /** Background-role model/thinking overrides (absent role = config pin). */
    val models: Map<BackgroundModelRole, RoleModelOverride> = emptyMap(),
    /** Tool toggles keyed by tool id (absent key = enabled). User-level
     *  only — no per-chat override (owner decision 2026-09-19). */
    val tools: Map<String, Boolean> = emptyMap(),
    /** Search-engine preference (search wave, 2026-09-20). OPTIONAL by
     *  owner decision: setting a key auto-activates its engine — the user
     *  never chooses an engine to make search work. An explicit choice only
     *  pins the preference (e.g. when BOTH keys are present); the chosen
     *  engine must still have its key, else search is honestly unavailable.
     *  Absent + no key = unavailable (no silent fallback, no default). */
    val search: SearchSettings? = null,
    /** Prober graph tools (wave 7, owner ruling 2026-09-23): read-only
     *  knowledge-graph views for the prober agent. Its SUBJECT is the graph
     *  but its MECHANISM is agent capability (tool registration), so it
     *  lives here in its OWN subsection, not in the tool-toggles map.
     *  Absent = enabled (the toggle discipline); the effective gate
     *  composes graph.enabled AND this switch. */
    val graphTools: GraphToolsSettings? = null,
    /** System-prompt override SWITCHES keyed by segment path (absent key =
     *  off). Switch-on requires the override file to exist; the switch is
     *  explicit so users keep a file on disk but run the source default to
     *  compare (owner decision 2026-09-19). */
    val prompts: Map<String, Boolean> = emptyMap(),
    /** Optional learner-source boundary, OFF when absent. ON with no folders
     *  refuses all learner-source reads. Paths are absolute or ~/ anchored;
     *  the current policy is read per new tool call/job start. Existing
     *  sensitive-location/credential denials always win, not a whole-data ban. */
    val fileAccess: FileAccessSettings? = null,
)

// RECONCILE: mirrors core/search.ts SearchEngineId — the sanitizer needs the
// membership check only; the search port owns the engine table + labels.
@Serializable
enum class SearchEngineId {
    @SerialName("tavily") TAVILY,
    @SerialName("brave") BRAVE,
    @SerialName("exa") EXA,
    @SerialName("firecrawl") FIRECRAWL,
    @SerialName("ollama") OLLAMA,
}

@Serializable
data class SearchSettings(
    val engine: SearchEngineId? = null,
)

@Serializable
data class GraphToolsSettings(
    val enabled: Boolean? = null,
)

@Serializable
data class ClaudeCodeSettings(
    val enabled: Boolean? = null,
)

// RECONCILE: mirrors core/file-access.ts (small module, folded here until its
// port lands) — security-sensitive preferences use the SAME strict
// read/write parser: malformed policy must not disappear into a
// default-unrestricted value.
@Serializable
data class FileAccessSettings(
    val restricted: Boolean = false,
    val folders: List<String> = emptyList(),
)

/** Markdown-rendering knobs — the bare-bones set (owner decision). */
@Serializable
data class MdRenderingSettings(
    /** Heading font weight (100–900, default 900). CSS resolves the nearest
     *  available weight of the chosen font — no font introspection needed. */
    val headingWeight: Int? = null,
    /** Color for **bold** spans (default #ffffff). */
    val boldColor: String? = null,
    /** Color for *italic* spans (default #ffffff). */
    val italicColor: String? = null,
)

/** Appearance settings — theme, color overrides, type, markdown emphasis. */
@Serializable
data class AppearanceSettings(
    /** The active theme id (core/themes.ts presets or a custom file under
     *  THEMES_DIR). Absent or gone = "default". The theme declares the
     *  mode (dark/light) — the old `mode`/`lightBackground` keys are no
     *  longer read (theme wave, 2026-11-04). */
    val theme: String? = null,
    /** ANDROID DEVIATION (adaptive palette): "system" | "light" | "dark".
     *  The reference lets each theme declare its single mode; a phone follows
     *  the OS day/night switch, so the palette's other side is derived
     *  tonally (see `ui/Palettes.kt`). Absent = "system". Unknown values fall
     *  back to "system" on read; the UI never writes an invalid one. */
    val themeMode: String? = null,
    /** The background override (null = the theme's). Kept at its pre-theme
     *  key so existing records keep their color. */
    val background: String? = null,
    /** Per-color overrides on top of the theme (null/absent = the theme's).
     *  Preserved across theme switches. Bold/italic live in mdRendering. */
    val colors: AppearanceColorOverrides? = null,
    /** The main reading font (everything that is Source Sans 3 today), by
     *  name — user-chosen from installed fonts. null = Source Sans 3. */
    val fontFamily: String? = null,
    /** Reading font size in px (12–24, default 16). Headings render as
     *  multiples of this, so one knob scales the document coherently. */
    val proseFontSize: Int? = null,
    /** Permit normal font ligatures in code (including inline code and code
     *  editors). Default false; prose is unaffected. */
    val codeLigatures: Boolean? = null,
    /** Session names in CMU Serif (default true — today's look). */
    val sessionNameSerif: Boolean? = null,
    /** Single-line monospace rows in the session sidebar. Default false. */
    val compactSessionList: Boolean? = null,
    /** Session transcript maximum width in rem (TRANSCRIPT_WIDTH_MIN_REM–
     *  TRANSCRIPT_WIDTH_MAX_REM, even steps). Absent = Full (no cap). Caps
     *  everything in the transcript, centered; narrow windows keep the
     *  column's own margins. It is also the adapted question card's limit. */
    val transcriptMaxWidth: Int? = null,
    /** Native questions adapt the bottom region's width/layout while
     *  expanded (wide content; question/answers side by side). Default true. */
    val adaptiveQuestions: Boolean? = null,
    val mdRendering: MdRenderingSettings? = null,
)

/**
 * Transcript width bounds (rem). The minimum is the default composer
 * width; the slider's top step before Full is the maximum.
 */
const val TRANSCRIPT_WIDTH_MIN_REM = 46
const val TRANSCRIPT_WIDTH_MAX_REM = 120
const val TRANSCRIPT_WIDTH_STEP_REM = 2

/** A valid stored transcript width: an even integer rem inside the bounds. */
fun isTranscriptMaxWidth(value: Any?): Boolean {
    val number = value as? Number ?: return false
    val wide = number.toInt()
    if (number.toDouble() != wide.toDouble()) return false
    return wide in TRANSCRIPT_WIDTH_MIN_REM..TRANSCRIPT_WIDTH_MAX_REM &&
        (wide - TRANSCRIPT_WIDTH_MIN_REM) % TRANSCRIPT_WIDTH_STEP_REM == 0
}

/**
 * Knowledge-graph settings — a strict dependency ladder (owner decision
 * 2026-09-19); all default true. The wave-7 collapse (owner ruling
 * 2026-09-23) deleted the three subordinate rungs (embedding/clustering/
 * labeling): clustering is derived on read, labels ARE session names, and
 * the prober graph tools read the ledgers directly — there is nothing left
 * to configure. Data stays stored either way.
 */
@Serializable
data class GraphSettings(
    /** MASTER (and, since wave 7, ONLY): off = no extraction, no auditor. */
    val enabled: Boolean? = null,
    /** GRAPH RENDERING (owner, 2026-10-06): gates ONLY the home's main view.
     *  Off = the home shows the chains view instead of the canvas; the
     *  ledgers, the extraction pipeline, and every write path are untouched
     *  — this is a display switch, not a data switch (the extraction master
     *  above is the data switch). Default on. */
    val rendering: Boolean? = null,
    /** The chunk budget (extraction-UX redesign, owner 2026-09-24): the
     *  transcript-token share of the extractor's context — a run fires
     *  when a chat's UNCOVERED tokens reach it, and the run batches the
     *  oldest uncovered messages into runs of ≤ this many tokens. It
     *  bounds both cost and chunk size (the extractor prompt also
     *  carries the whole graph + instructions, so a smaller budget means
     *  more, smaller runs — each paying that fixed overhead).
     *
     *  FACTORY DEFAULT 4096 (owner, 2026-10-13: halved back from the
     *  digest-era 8192). Only the FACTORY moves: an explicit user value
     *  always wins.
     *
     *  FLOOR 500 (EXTRACTION_CHUNK_TOKENS_FLOOR): every run pays the
     *  graph-carrying prompt overhead — a budget below ~500 tokens would
     *  fire penny-batches that cost more per extracted token than the
     *  content is worth, so the sanitizer clamps and the PUT rejects below
     *  it. NO CEILING on purpose: a large budget just delays extraction —
     *  the user's stated cost/thoroughness tradeoff, not a
     *  misconfiguration to police. */
    val extractionChunkTokens: Long? = null,
)

/**
 * COMPACTION (owner round 14, 2026-10-05): the context-fitting mechanic's
 * user-facing controls: the trigger threshold and opt-in reasoning
 * accounting. The effective trigger is min(this, model contextWindow − 16k
 * reserve) (owner ruling: on big models the setting rules; on small ones
 * the window rules before the provider overflows).
 *
 * FACTORY DEFAULT 150_000 (owner ruling).
 *
 * FLOOR 32_000 (implementer's call, the chunk-budget discipline): below
 * the kept tail (20k) + a summary the chat would re-compact every turn —
 * a burn, not a preference. NO CEILING: a huge threshold just means "fit
 * everything" until the window rule binds.
 */
@Serializable
data class CompactionSettings(
    val thresholdTokens: Long? = null,
    /** Use saved output usage for replayable same-model Responses reasoning.
     *  Absent = false: preserve the original readable-content heuristic. */
    val includeReasoning: Boolean? = null,
)

/**
 * THE record. Every section optional (delta); unknown top-level keys are
 * preserved verbatim by the sanitizer (forward-compat with newer records).
 */
@Serializable
data class UserSettings(
    val version: Int = CURRENT_SETTINGS_VERSION,
    val general: GeneralSettings? = null,
    val dictation: DictationSettings? = null,
    /** Explicit app-wide opt-in; absent/invalid is off, including older records. */
    val claudeCode: ClaudeCodeSettings? = null,
    val agent: AgentSettings? = null,
    /** The strong/cheap/vision model slots (model slots wave, 2026-09-20). */
    val models: ModelsSettings? = null,
    /** The custom OpenAI-compatible endpoint (non-secret config only). */
    val customProvider: CustomProviderSettings? = null,
    val appearance: AppearanceSettings? = null,
    val graph: GraphSettings? = null,
    val compaction: CompactionSettings? = null,
    /**
     * Unknown top-level keys ride along untouched (forward-compat). The
     * reference spreads them back onto the record top-level; the Kotlin
     * fixed shape nests them here — a serialization deviation the store
     * adapter must account for on write (re-flatten).
     */
    val extras: Map<String, JsonElement> = emptyMap(),
)

@Serializable
data class FactoryAgent(
    val workerRequestConcurrency: Long,
)

@Serializable
data class ResolvedGeneral(
    val autoUpdate: Boolean,
)

@Serializable
data class ResolvedDictation(
    val language: DictationLanguage,
)

@Serializable
data class ResolvedGraph(
    val enabled: Boolean,
    val rendering: Boolean,
    val extractionChunkTokens: Long,
)

@Serializable
data class ResolvedCompaction(
    val thresholdTokens: Long,
    val includeReasoning: Boolean,
)

/**
 * Factory defaults for everything core can pin (owner decisions
 * 2026-09-19). NO factory models exist anywhere (owner, 2026-09-22 — BYOK
 * all the way down): the chat section and every slot stay empty until the
 * user picks, and the per-need gates refuse honestly; tools default on;
 * prompts default off — hence their absence here.
 */
@Serializable
data class FactorySettings(
    val version: Int,
    val agent: FactoryAgent,
    val general: ResolvedGeneral,
    val dictation: ResolvedDictation,
    val appearance: EffectiveAppearance,
    val graph: ResolvedGraph,
    val compaction: ResolvedCompaction,
)

val FACTORY_SETTINGS: FactorySettings = FactorySettings(
    version = CURRENT_SETTINGS_VERSION,
    agent = FactoryAgent(workerRequestConcurrency = 8L),
    general = ResolvedGeneral(autoUpdate = true),
    dictation = ResolvedDictation(language = "en"),
    appearance = EffectiveAppearance(
        theme = "default",
        // null = the active theme's background
        background = null,
        // no overrides: every color is the theme's
        colors = AppearanceColorOverrides(),
        // Source Sans 3
        fontFamily = null,
        proseFontSize = 16,
        codeLigatures = false,
        sessionNameSerif = true,
        compactSessionList = false,
        // null = Full (no transcript cap)
        transcriptMaxWidth = null,
        adaptiveQuestions = true,
        mdRendering = EffectiveMdRendering(headingWeight = 900, boldColor = null, italicColor = null),
    ),
    graph = ResolvedGraph(enabled = true, rendering = true, extractionChunkTokens = 4096L),
    compaction = ResolvedCompaction(thresholdTokens = 150_000L, includeReasoning = false),
)

/** The chunk budget's validated floor (GraphSettings.extractionChunkTokens
 *  — see its doc for the penny-batch rationale; the settings PUT names this
 *  in its rejection, the sanitizer clamps to it). */
const val EXTRACTION_CHUNK_TOKENS_FLOOR = 500L

// ─── Sanitizer ─────────────────────────────────────────────────────────────

/** Sanitizer's prose-size bounds (also used by the settings controller). */
const val PROSE_FONT_MIN = 12
const val PROSE_FONT_MAX = 24

private fun clampInt(v: Int, min: Int, max: Int): Int = v.coerceIn(min, max)

// Strict typeof-gated readers (the sanitizer's discipline): the reference
// checks `typeof x === "string" | "boolean" | "number"`, so a JSON string
// "true" is NOT a boolean and a number 5 is NOT a string. CoreJson's
// str/bool helpers are lenient (they accept any primitive's content) —
// wrong for this module's drops.
private fun JsonElement?.elementStr(): String? {
    val p = this as? JsonPrimitive ?: return null
    return if (p.isString) p.content else null
}

private fun JsonElement?.elementBool(): Boolean? {
    val p = this as? JsonPrimitive ?: return null
    if (p.isString) return null
    return p.contentOrNull?.toBooleanStrictOrNull()
}

private fun JsonElement?.elementNum(): Double? {
    val p = this as? JsonPrimitive ?: return null
    if (p.isString) return null
    return p.contentOrNull?.toDoubleOrNull()
}

private fun isSafeInteger(v: Double): Boolean =
    v % 1.0 == 0.0 && v >= -9_007_199_254_740_991.0 && v <= 9_007_199_254_740_991.0

/** #rgb / #rrggbb (case-insensitive) — the only color format we accept. */
fun isHexColor(value: String): Boolean {
    return Regex("^#[0-9a-fA-F]{3}$").matches(value) || Regex("^#[0-9a-fA-F]{6}$").matches(value)
}

/** Coerce an arbitrary hex-or-null field: null and valid hex pass through,
 *  anything else becomes null (the factory/per-mode default). */
private fun sanitizeHexOrNull(value: JsonElement?): String? {
    val s = value.elementStr() ?: return null
    return if (isHexColor(s)) s else null
}

private fun boolOrDrop(value: JsonElement?): Boolean? = value.elementBool()

private fun sanitizeGeneral(raw: JsonObject): GeneralSettings {
    return GeneralSettings(autoUpdate = boolOrDrop(raw["autoUpdate"]))
}

private val THINKING_LEVELS: List<String> = listOf(
    "off", "minimal", "low", "medium", "high", "xhigh", "max",
)

private fun thinkingLevelOf(s: String): ThinkingLevel? = when (s) {
    "off" -> ThinkingLevel.OFF
    "minimal" -> ThinkingLevel.MINIMAL
    "low" -> ThinkingLevel.LOW
    "medium" -> ThinkingLevel.MEDIUM
    "high" -> ThinkingLevel.HIGH
    "xhigh" -> ThinkingLevel.XHIGH
    "max" -> ThinkingLevel.MAX
    else -> null
}

private fun cacheRetentionOf(s: String?): CacheRetention? = when (s) {
    "none" -> CacheRetention.NONE
    "short" -> CacheRetention.SHORT
    "long" -> CacheRetention.LONG
    else -> null
}

private fun backgroundModelRoleOf(s: String?): BackgroundModelRole? = when (s) {
    "researcher" -> BackgroundModelRole.RESEARCHER
    "demoBuilder" -> BackgroundModelRole.DEMO_BUILDER
    "visualMaker" -> BackgroundModelRole.VISUAL_MAKER
    "extractor" -> BackgroundModelRole.EXTRACTOR
    "auditor" -> BackgroundModelRole.AUDITOR
    "sideQuestion" -> BackgroundModelRole.SIDE_QUESTION
    else -> null
}

private fun searchEngineIdOf(s: String?): SearchEngineId? = when (s) {
    "tavily" -> SearchEngineId.TAVILY
    "brave" -> SearchEngineId.BRAVE
    "exa" -> SearchEngineId.EXA
    "firecrawl" -> SearchEngineId.FIRECRAWL
    "ollama" -> SearchEngineId.OLLAMA
    else -> null
}

private fun ModelSlotName.wire(): String = when (this) {
    ModelSlotName.STRONG -> "strong"
    ModelSlotName.CHEAP -> "cheap"
    ModelSlotName.VISION -> "vision"
}

private fun sanitizeRoleOverride(raw: JsonElement?): RoleModelOverride? {
    val r = raw as? JsonObject ?: return null
    val model = r["model"] as? JsonObject
    val provider = model?.get("provider").elementStr()
    val id = model?.get("id").elementStr()
    val thinkingLevelRaw = r["thinkingLevel"].elementStr()
    val out = RoleModelOverride(
        // The model swap: both coordinates or neither.
        model = if (provider != null && id != null) ModelPin(provider = provider, id = id) else null,
        thinkingLevel = if (thinkingLevelRaw != null && thinkingLevelRaw in THINKING_LEVELS) {
            thinkingLevelOf(thinkingLevelRaw)
        } else {
            null
        },
    )
    return if (out.model != null || out.thinkingLevel != null) out else null
}

/**
 * The models section (model slots wave, 2026-09-20): each slot keeps
 * only well-formed parts — the same shape rules as a role override, so a
 * stale client can't park junk in a slot.
 */
private fun sanitizeModels(raw: JsonObject): ModelsSettings {
    var out = ModelsSettings()
    for (slot in MODEL_SLOTS) {
        val value = raw[slot.wire()]
        val cleanedRole = sanitizeRoleOverride(value)
        var retention: CacheRetention? = null
        if (value is JsonObject) {
            retention = cacheRetentionOf(value["cacheRetention"].elementStr())
        }
        val cleaned = ModelSlot(
            cacheRetention = retention,
            model = cleanedRole?.model,
            thinkingLevel = cleanedRole?.thinkingLevel,
        )
        if (cleaned.cacheRetention != null || cleaned.model != null || cleaned.thinkingLevel != null) {
            out = when (slot) {
                ModelSlotName.STRONG -> out.copy(strong = cleaned)
                ModelSlotName.CHEAP -> out.copy(cheap = cleaned)
                ModelSlotName.VISION -> out.copy(vision = cleaned)
            }
        }
    }
    return out
}

/** A positive integer, or undefined — keeps only meaningful token counts. */
private fun positiveInt(value: JsonElement?): Long? {
    val d = value.elementNum() ?: return null
    return if (d > 0 && d % 1.0 == 0.0) d.toLong() else null
}

/** One pin, clamped up to the floor (clamp-never-reject on read). */
private fun sanitizeCustomModelOverride(raw: JsonElement?): CustomModelOverride? {
    val rec = raw as? JsonObject ?: return null
    val context = positiveInt(rec["context"])
    val maxTokens = positiveInt(rec["maxTokens"])
    val out = CustomModelOverride(
        context = context?.let { maxOf(CUSTOM_MODEL_PIN_FLOOR, it) },
        maxTokens = maxTokens?.let { maxOf(CUSTOM_MODEL_PIN_FLOOR, it) },
        reasoning = rec["reasoning"].elementBool(),
    )
    return if (out.context != null || out.maxTokens != null || out.reasoning != null) out else null
}

/**
 * THE pins map + THE prune law: well-formed entries only, ids trimmed, and
 * when `liveIds` is given every entry for a model the endpoint no longer
 * advertises drops. POST passes the discovered ids, PATCH the stored list.
 */
fun sanitizeCustomModelOverrides(
    raw: JsonElement?,
    liveIds: Iterable<String>? = null,
): Map<String, CustomModelOverride> {
    val out = linkedMapOf<String, CustomModelOverride>()
    val rec = raw as? JsonObject ?: return out
    val live = liveIds?.toSet()
    for ((key, value) in rec) {
        val id = key.trim()
        if (id.isEmpty() || (live != null && id !in live)) continue
        val pin = sanitizeCustomModelOverride(value)
        if (pin != null) out[id] = pin
    }
    return out
}

/**
 * The customProvider section: normalized base URL (invalid → dropped) and
 * discovered models (ids trimmed, dupes/empties dropped; image kept only when
 * true; token counts only as positive ints). Clamp-never-reject.
 */
private fun sanitizeCustomProvider(raw: JsonObject): CustomProviderSettings {
    val binding = raw["credentialBindingId"].elementStr()
    val authMode = when (raw["authMode"].elementStr()) {
        "keyless" -> CustomAuthMode.KEYLESS
        "apiKey" -> CustomAuthMode.API_KEY
        else -> null
    }
    val baseUrl = raw["baseUrl"].elementStr()
        ?.let { normalizeBaseUrl(it) }
        ?.takeIf { it.isNotEmpty() }
    var models: List<CustomModel> = emptyList()
    (raw["models"] as? JsonArray)?.let { arr ->
        val byId = linkedMapOf<String, CustomModel>()
        for (m in arr) {
            val rec = m as? JsonObject ?: continue
            val id = rec["id"].elementStr()?.trim()
            if (id.isNullOrEmpty()) continue
            val model = CustomModel(
                id = id,
                image = if (rec["image"].elementBool() == true) true else null,
                reasoning = if (rec["reasoning"].elementBool() == true) true else null,
                context = positiveInt(rec["context"]),
                maxTokens = positiveInt(rec["maxTokens"]),
            )
            // Map.set semantics: a duplicate id replaces the value in place.
            byId[id] = model
        }
        models = byId.values.toList()
    }
    val overrides = sanitizeCustomModelOverrides(raw["overrides"])
    val manualModels = parseModelIds(raw["manualModels"])
    return CustomProviderSettings(
        credentialBindingId = if (binding != null && Regex("^[a-f0-9]{32}$").matches(binding)) binding else null,
        authMode = authMode,
        baseUrl = baseUrl,
        models = models,
        overrides = overrides,
        manualModels = manualModels,
    )
}

private fun sanitizeBooleanMap(raw: JsonElement?): Map<String, Boolean>? {
    val obj = raw as? JsonObject ?: return null
    val out = linkedMapOf<String, Boolean>()
    for ((key, value) in obj) {
        val b = value.elementBool() ?: continue
        out[key] = b
    }
    return if (out.isEmpty()) null else out
}

private fun sanitizeAgent(raw: JsonObject): AgentSettings {
    var out = AgentSettings()
    // Invalid disk values drop: absence resolves to 8, never a silent clamp.
    val concurrency = raw["workerRequestConcurrency"].elementNum()
    if (concurrency != null && isSafeInteger(concurrency) && concurrency > 0) {
        out = out.copy(workerRequestConcurrency = concurrency.toLong())
    }
    val modelsRaw = raw["models"]
    if (modelsRaw is JsonObject) {
        val models = linkedMapOf<BackgroundModelRole, RoleModelOverride>()
        for ((roleKey, override) in modelsRaw) {
            val role = backgroundModelRoleOf(roleKey) ?: continue
            val cleaned = sanitizeRoleOverride(override)
            if (cleaned != null) models[role] = cleaned
        }
        if (models.isNotEmpty()) out = out.copy(models = models)
    }
    sanitizeBooleanMap(raw["tools"])?.let { out = out.copy(tools = it) }
    sanitizeBooleanMap(raw["prompts"])?.let { out = out.copy(prompts = it) }
    // Search preference: lenient read side (an unknown engine id drops;
    // the write side's parser is strict — a stale client can't brick the
    // record, it just loses the pin and auto-detection resumes).
    val searchRaw = raw["search"]
    if (searchRaw is JsonObject) {
        val engine = searchEngineIdOf(searchRaw["engine"].elementStr())
        if (engine != null) out = out.copy(search = SearchSettings(engine = engine))
    }
    // Prober graph tools (wave 7): its own agent-section subsection —
    // lenient read side (a bad shape drops the key and the default ON
    // resumes; the write side's parser is strict).
    val graphToolsRaw = raw["graphTools"]
    if (graphToolsRaw is JsonObject) {
        val enabled = graphToolsRaw["enabled"].elementBool()
        out = when {
            !graphToolsRaw.containsKey("enabled") -> out.copy(graphTools = GraphToolsSettings())
            enabled != null -> out.copy(graphTools = GraphToolsSettings(enabled = enabled))
            else -> out
        }
    }
    // Never drop a malformed access policy into the unrestricted default.
    // The strict store reader separately reports its configuration error;
    // this safe view also preserves the boundary during unrelated UI writes.
    if (raw.containsKey("fileAccess")) {
        val parsed = parseFileAccessSettings(raw["fileAccess"])
        out = out.copy(
            fileAccess = if (parsed.ok) parsed.settings else FileAccessSettings(restricted = true, folders = emptyList()),
        )
    }
    return out
}

private fun sanitizeMdRendering(raw: JsonElement?): MdRenderingSettings {
    val r = raw as? JsonObject ?: return MdRenderingSettings()
    val headingWeightRaw = r["headingWeight"].elementNum()
    return MdRenderingSettings(
        headingWeight = if (headingWeightRaw != null && headingWeightRaw.isFinite()) {
            clampInt(round(headingWeightRaw).toInt(), 100, 900)
        } else {
            null
        },
        boldColor = sanitizeHexOrNull(r["boldColor"]),
        italicColor = sanitizeHexOrNull(r["italicColor"]),
    )
}

private fun sanitizeAppearance(raw: JsonObject): AppearanceSettings {
    var out = AppearanceSettings()
    // Theme wave (2026-11-04): `mode`/`lightBackground` (light-mode wave)
    // are no longer read — the theme declares the mode. Dropped here like
    // the graph's dead rungs; the next appearance write flushes them.
    val theme = raw["theme"].elementStr()
    if (theme != null && isThemeId(theme)) out = out.copy(theme = theme)
    // Android deviation: a tri-state mode preference (system/light/dark).
    val themeMode = raw["themeMode"].elementStr()
    if (themeMode == "system" || themeMode == "light" || themeMode == "dark") {
        out = out.copy(themeMode = themeMode)
    }
    if (raw.containsKey("background")) {
        out = out.copy(background = sanitizeHexOrNull(raw["background"]))
    }
    val colorsRaw = raw["colors"]
    if (colorsRaw is JsonObject) {
        // The COLOR_OVERRIDE_KEYS loop unrolled: AppearanceColorOverrides is a
        // Kotlin data class (not a keyed Map), so each override key maps to a
        // named field. Absent and null read identically (both fall back to the
        // theme's color), matching the reference's `c[key] !== undefined` +
        // sanitizeHexOrNull.
        out = out.copy(colors = AppearanceColorOverrides(
            surface = sanitizeHexOrNull(colorsRaw["surface"]),
            border = sanitizeHexOrNull(colorsRaw["border"]),
            text = sanitizeHexOrNull(colorsRaw["text"]),
            textMuted = sanitizeHexOrNull(colorsRaw["textMuted"]),
            accent = sanitizeHexOrNull(colorsRaw["accent"]),
            code = sanitizeHexOrNull(colorsRaw["code"]),
            error = sanitizeHexOrNull(colorsRaw["error"]),
            success = sanitizeHexOrNull(colorsRaw["success"]),
            warning = sanitizeHexOrNull(colorsRaw["warning"]),
        ))
    }
    if (raw.containsKey("fontFamily")) {
        val family = raw["fontFamily"].elementStr()
        out = out.copy(fontFamily = if (family != null && family.trim().isNotEmpty()) family else null)
    }
    val proseRaw = raw["proseFontSize"].elementNum()
    if (proseRaw != null && proseRaw.isFinite()) {
        out = out.copy(proseFontSize = clampInt(round(proseRaw).toInt(), PROSE_FONT_MIN, PROSE_FONT_MAX))
    }
    raw["codeLigatures"].elementBool()?.let { out = out.copy(codeLigatures = it) }
    raw["sessionNameSerif"].elementBool()?.let { out = out.copy(sessionNameSerif = it) }
    raw["compactSessionList"].elementBool()?.let { out = out.copy(compactSessionList = it) }
    // Invalid widths drop on read (= Full); the PUT parser rejects them.
    val transcriptWidth = raw["transcriptMaxWidth"].elementNum()
    if (transcriptWidth != null && isTranscriptMaxWidth(transcriptWidth)) {
        out = out.copy(transcriptMaxWidth = transcriptWidth.toInt())
    }
    raw["adaptiveQuestions"].elementBool()?.let { out = out.copy(adaptiveQuestions = it) }
    if (raw.containsKey("mdRendering")) {
        out = out.copy(mdRendering = sanitizeMdRendering(raw["mdRendering"]))
    }
    return out
}

private fun sanitizeGraph(raw: JsonObject): GraphSettings {
    // Wave 7 collapse (owner ruling 2026-09-23): the section is the master
    // switch ONLY. The dead rungs' keys in existing records are simply
    // UNREAD and DROPPED by this reconstruction — the migration story: the
    // next graph-section write (PUT is replace-whole) persists the
    // collapsed shape, and no active code ever looks at the stale fields.
    //
    // extractionChunkTokens (extraction-UX redesign, 2026-09-24): the chunk
    // budget — clamp-never-reject: a finite positive number floors to
    // EXTRACTION_CHUNK_TOKENS_FLOOR (fractions floor to integers), anything
    // else drops to the factory default at resolution. A disk record below
    // the floor (older app, hand edit) clamps UP — the floor is a cost
    // protection, not data to honor.
    var out = GraphSettings()
    raw["enabled"].elementBool()?.let { out = out.copy(enabled = it) }
    raw["rendering"].elementBool()?.let { out = out.copy(rendering = it) }
    val rawTokens = raw["extractionChunkTokens"].elementNum()
    if (rawTokens != null && rawTokens.isFinite() && rawTokens > 0) {
        out = out.copy(extractionChunkTokens = maxOf(EXTRACTION_CHUNK_TOKENS_FLOOR, floor(rawTokens).toLong()))
    }
    return out
}

/** clamp-never-reject (the sanitizer's discipline): a finite positive
 *  number floors to COMPACTION_THRESHOLD_FLOOR, anything else drops (the
 *  factory default resolves at read time). Exported for the PUT parser's
 *  reject-with-rationale (the graph chunk-budget precedent). */
const val COMPACTION_THRESHOLD_FLOOR = 32_000L

private fun sanitizeCompaction(raw: JsonObject?): CompactionSettings {
    // The reference's guard is `!== undefined && !== null && typeof ===
    // "object"` — arrays pass the typeof check (no Array.isArray) and
    // sanitize to an empty section. The caller mirrors that: arrays arrive
    // here as null (their field reads all miss), preserving the quirk.
    var out = CompactionSettings()
    raw?.get("includeReasoning")?.elementBool()?.let { out = out.copy(includeReasoning = it) }
    val rawTokens = raw?.get("thresholdTokens").elementNum()
    if (rawTokens != null && rawTokens.isFinite() && rawTokens > 0) {
        out = out.copy(thresholdTokens = maxOf(COMPACTION_THRESHOLD_FLOOR, floor(rawTokens).toLong()))
    }
    return out
}

// RECONCILE: mirror of dictation.ts NOVA_3_LANGUAGES codes + "multi" — the
// dictation port owns the canonical table (names, labels, ordering); the
// sanitizer needs only the membership set, mirrored here so the read side
// stays exact until that port lands.
private val DICTATION_LANGUAGE_CODES: Set<String> = setOf(
    "multi",
    "af", "af-ZA",
    "ar", "ar-AE", "ar-SA", "ar-QA", "ar-KW", "ar-SY", "ar-LB", "ar-PS", "ar-JO", "ar-EG", "ar-SD", "ar-TD", "ar-MA", "ar-DZ", "ar-TN", "ar-IQ", "ar-IR",
    "hy",
    "as", "as-IN",
    "be",
    "bn",
    "bs",
    "bg",
    "ca",
    "zh-HK",
    "zh", "zh-CN", "zh-Hans",
    "zh-TW", "zh-Hant",
    "hr",
    "cs", "cs-CZ",
    "da", "da-DK",
    "nl",
    "en", "en-US", "en-AU", "en-GB", "en-IN", "en-NZ",
    "et",
    "fi",
    "nl-BE",
    "fr", "fr-CA",
    "ka", "ka-GE",
    "de",
    "de-CH",
    "el",
    "gu", "gu-IN",
    "he",
    "hi",
    "hu",
    "id",
    "it",
    "ja",
    "kn",
    "kk", "kk-KZ",
    "ko", "ko-KR",
    "lv",
    "lt",
    "mk",
    "ms",
    "mr",
    "mn",
    "ne",
    "no",
    "ps", "ps-AF",
    "fa",
    "pl",
    "pt", "pt-BR", "pt-PT",
    "pa", "pa-IN",
    "ro",
    "ru",
    "sr",
    "sk",
    "sl",
    "es", "es-419",
    "sv", "sv-SE",
    "tl",
    "ta",
    "te",
    "th", "th-TH",
    "tr", "tr-TR",
    "uk",
    "ur",
    "vi",
)

private fun isDictationLanguage(value: String?): Boolean {
    return value != null && value in DICTATION_LANGUAGE_CODES
}

private data class FileAccessParse(
    val ok: Boolean,
    val settings: FileAccessSettings?,
    val error: String?,
)

/** Portable syntax for the editor/parser. The server additionally checks
 *  whether a path is absolute on ITS filesystem before enforcing it. */
private fun isFileAccessFolder(folder: String): Boolean {
    return !folder.contains("\u0000") &&
        (folder == "~" || folder.startsWith("~/") || folder.startsWith("/") ||
            Regex("^[A-Za-z]:[\\\\/]").containsMatchIn(folder) || folder.startsWith("\\\\"))
}

/** Security-sensitive preferences use the SAME strict read/write parser:
 *  malformed policy must not disappear into a default-unrestricted value. */
private fun parseFileAccessSettings(raw: JsonElement?): FileAccessParse {
    val value = raw as? JsonObject
    if (value == null) return FileAccessParse(ok = false, settings = null, error = "fileAccess must be an object")
    if (value.keys.any { it != "restricted" && it != "folders" }) {
        return FileAccessParse(ok = false, settings = null, error = "fileAccess contains unsupported fields")
    }
    if (value.containsKey("restricted") && value["restricted"].elementBool() == null) {
        return FileAccessParse(ok = false, settings = null, error = "fileAccess.restricted must be a boolean")
    }
    val foldersRaw = value["folders"]
    if (value.containsKey("folders") && foldersRaw !is JsonArray) {
        return FileAccessParse(ok = false, settings = null, error = "fileAccess.folders must be an array")
    }
    val folders = mutableListOf<String>()
    for (entry in foldersRaw as? JsonArray ?: emptyList()) {
        val s = entry.elementStr()
        if (s == null || !isFileAccessFolder(s.trim())) {
            return FileAccessParse(
                ok = false,
                settings = null,
                error = "fileAccess.folders entries must be absolute paths (or start with ~/), without NUL characters",
            )
        }
        val folder = s.trim()
        if (!folders.contains(folder)) folders.add(folder)
    }
    return FileAccessParse(
        ok = true,
        settings = FileAccessSettings(restricted = value["restricted"].elementBool() == true, folders = folders),
        error = null,
    )
}

/**
 * Coerce arbitrary JSON (disk file, network body) into a valid delta record:
 * known fields validated strictly (invalid ones drop/clamp per module doc),
 * UNKNOWN KEYS PRESERVED VERBATIM (a newer record must survive an older
 * app). Never throws. Non-objects → null.
 */
fun sanitizeUserSettings(raw: JsonElement?): UserSettings? {
    val r = raw as? JsonObject ?: return null
    val versionValue = r["version"].elementNum()
    val version = if (versionValue != null && versionValue % 1.0 == 0.0 && versionValue >= 1.0) {
        // The schema counter is realistically tiny; a value beyond Int range
        // wraps (a store stamping such versions is out of contract).
        versionValue.toInt()
    } else {
        CURRENT_SETTINGS_VERSION
    }
    var out = UserSettings(version = version)
    // Which top-level keys this run actually assigned — the extras walk
    // below copies every key NOT assigned (except the dead `chat` key)
    // verbatim, mirroring the reference's `key in out` check. A known
    // section whose guard failed (e.g. `general: null`) rides along as an
    // extra exactly like a truly unknown key.
    val assigned = mutableSetOf("version")

    val generalRaw = r["general"]
    if (generalRaw is JsonObject) {
        out = out.copy(general = sanitizeGeneral(generalRaw))
        assigned += "general"
    }
    if (r.containsKey("dictation")) {
        val d = r["dictation"] as? JsonObject
        val language = d?.get("language").elementStr()
        out = out.copy(
            dictation = if (language != null && isDictationLanguage(language)) {
                DictationSettings(language = language)
            } else {
                DictationSettings()
            },
        )
        assigned += "dictation"
    }
    if (r.containsKey("claudeCode")) {
        val c = r["claudeCode"] as? JsonObject
        val enabled = c?.get("enabled").elementBool()
        out = out.copy(claudeCode = if (enabled != null) ClaudeCodeSettings(enabled = enabled) else ClaudeCodeSettings())
        assigned += "claudeCode"
    }
    val agentRaw = r["agent"]
    if (agentRaw is JsonObject) {
        out = out.copy(agent = sanitizeAgent(agentRaw))
        assigned += "agent"
    }
    val appearanceRaw = r["appearance"]
    if (appearanceRaw is JsonObject) {
        out = out.copy(appearance = sanitizeAppearance(appearanceRaw))
        assigned += "appearance"
    }
    val modelsRaw = r["models"]
    if (modelsRaw is JsonObject) {
        val models = sanitizeModels(modelsRaw)
        if (models.strong != null || models.cheap != null || models.vision != null) {
            out = out.copy(models = models)
            assigned += "models"
        }
    }
    val customProviderRaw = r["customProvider"]
    if (customProviderRaw is JsonObject) {
        out = out.copy(customProvider = sanitizeCustomProvider(customProviderRaw))
        assigned += "customProvider"
    }
    val graphRaw = r["graph"]
    if (graphRaw is JsonObject) {
        out = out.copy(graph = sanitizeGraph(graphRaw))
        assigned += "graph"
    }
    // The reference's compaction guard has no Array.isArray check: arrays
    // pass `typeof === "object"` and sanitize to an empty section.
    val compactionRaw = r["compaction"]
    if (compactionRaw != null && (compactionRaw is JsonObject || compactionRaw is JsonArray)) {
        out = out.copy(compaction = sanitizeCompaction(compactionRaw as? JsonObject))
        assigned += "compaction"
    }
    // Unknown top-level keys ride along untouched (forward-compat). One
    // known-DEAD key is stripped instead of riding: `chat` (the old
    // default-settings section) died with per-session models (owner,
    // 2026-09-28) — a fossil copy on disk must never resurrect through
    // reads (and any later write flushes it from the file for good).
    val extras = mutableMapOf<String, JsonElement>()
    for ((key, value) in r) {
        if (key == "chat") continue
        if (key in assigned) continue
        extras[key] = value
    }
    return out.copy(extras = if (extras.isEmpty()) emptyMap() else extras)
}

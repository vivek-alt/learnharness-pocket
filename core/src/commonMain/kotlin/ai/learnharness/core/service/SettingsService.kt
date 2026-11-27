package ai.learnharness.core.service

import ai.learnharness.core.agent.tools.SEARCH_ENGINES
import ai.learnharness.core.agent.tools.isSearchEngineId
import ai.learnharness.core.contracts.ChatSettings
import ai.learnharness.core.contracts.ModelPin
import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.pending.WRITABLE_TOOL_KEYS
import ai.learnharness.core.settings.AgentSettings
import ai.learnharness.core.settings.AppearanceSettings
import ai.learnharness.core.settings.BACKGROUND_MODEL_ROLES
import ai.learnharness.core.settings.BackgroundModelRole
import ai.learnharness.core.settings.COMPACTION_THRESHOLD_FLOOR
import ai.learnharness.core.settings.CUSTOM_MODEL_PIN_FLOOR
import ai.learnharness.core.settings.CacheRetention
import ai.learnharness.core.settings.ClaudeCodeSettings
import ai.learnharness.core.settings.CompactionSettings
import ai.learnharness.core.settings.CustomModelOverride
import ai.learnharness.core.settings.DictationSettings
import ai.learnharness.core.settings.EXTRACTION_CHUNK_TOKENS_FLOOR
import ai.learnharness.core.settings.FileAccessSettings
import ai.learnharness.core.settings.GeneralSettings
import ai.learnharness.core.settings.GraphSettings
import ai.learnharness.core.settings.GraphToolsSettings
import ai.learnharness.core.settings.MODEL_SLOTS
import ai.learnharness.core.settings.MdRenderingSettings
import ai.learnharness.core.settings.ModelSlot
import ai.learnharness.core.settings.ModelSlotName
import ai.learnharness.core.settings.ModelsSettings
import ai.learnharness.core.settings.RoleModelOverride
import ai.learnharness.core.settings.SearchEngineId
import ai.learnharness.core.settings.SearchSettings
import ai.learnharness.core.settings.TRANSCRIPT_WIDTH_MAX_REM
import ai.learnharness.core.settings.TRANSCRIPT_WIDTH_MIN_REM
import ai.learnharness.core.settings.isHexColor
import ai.learnharness.core.settings.isTranscriptMaxWidth
import ai.learnharness.core.theme.AppearanceColorOverrides
import ai.learnharness.core.theme.COLOR_OVERRIDE_KEYS
import ai.learnharness.core.theme.isThemeId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.math.floor

/**
 * The shared settings-PUT body parsers — one seam per settings surface.
 *
 * Replace-whole semantics: the client sends the complete desired SECTION;
 * absent fields are absent overrides ({} clears everything). No merges, so a
 * stale client can never resurrect a cleared override. Unknown body keys are
 * dropped; unknown DISK keys are preserved by the sanitizer (settings.ts).
 *
 * PORT NOTE: the reference casts any string to ThinkingLevel. Kotlin's
 * ThinkingLevel is an enum, so an unrecognized wire string cannot be stored;
 * known values round-trip exactly and unknown values drop (the same outcome
 * the read-side sanitizer produces).
 */

/** Parsed-or-rejected — `Invalid` carries the 400's error message. */
sealed interface SettingsBodyResult<out T> {
    val ok: Boolean
    data class Ok<T>(val settings: T) : SettingsBodyResult<T> {
        override val ok: Boolean get() = true
    }
    data class Invalid(val error: String) : SettingsBodyResult<Nothing> {
        override val ok: Boolean get() = false
    }
}

private fun invalid(error: String): SettingsBodyResult.Invalid = SettingsBodyResult.Invalid(error)

private fun asRecord(body: JsonElement?): JsonObject? =
    body as? JsonObject

// Strict typeof-gated readers: a JSON string "true" is NOT a boolean and a
// number 5 is NOT a string.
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

private fun thinkingLevelOf(s: String?): ThinkingLevel? = when (s) {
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

private fun searchEngineOf(s: String?): SearchEngineId? = when (s) {
    "tavily" -> SearchEngineId.TAVILY
    "brave" -> SearchEngineId.BRAVE
    "exa" -> SearchEngineId.EXA
    "firecrawl" -> SearchEngineId.FIRECRAWL
    "ollama" -> SearchEngineId.OLLAMA
    else -> null
}

internal fun ModelSlotName.wire(): String = when (this) {
    ModelSlotName.STRONG -> "strong"
    ModelSlotName.CHEAP -> "cheap"
    ModelSlotName.VISION -> "vision"
}

internal fun BackgroundModelRole.wire(): String = when (this) {
    BackgroundModelRole.RESEARCHER -> "researcher"
    BackgroundModelRole.DEMO_BUILDER -> "demoBuilder"
    BackgroundModelRole.VISUAL_MAKER -> "visualMaker"
    BackgroundModelRole.EXTRACTOR -> "extractor"
    BackgroundModelRole.AUDITOR -> "auditor"
    BackgroundModelRole.SIDE_QUESTION -> "sideQuestion"
}

// ─── chat settings (PUT /api/chats/[id]/settings) ──────────────────────────

fun parseSettingsBody(body: JsonElement?): SettingsBodyResult<ChatSettings> {
    if (body !is JsonObject) return invalid("Invalid JSON body")
    val settings = ChatSettings()
    var model: ModelPin? = null
    val rawModel = body["model"]
    if (rawModel != null) {
        val obj = rawModel as? JsonObject
        val provider = obj?.get("provider").elementStr()
        val id = obj?.get("id").elementStr()
        if (obj == null || provider == null || id == null) {
            return invalid("model must be {provider, id}")
        }
        model = ModelPin(provider = provider, id = id)
    }
    var level: ThinkingLevel? = null
    if (body.containsKey("thinkingLevel")) {
        val value = body["thinkingLevel"].elementStr()
            ?: return invalid("thinkingLevel must be a string")
        level = thinkingLevelOf(value)
    }
    // Wave 7 killed the graph-context injection; its budget dial is gone with
    // it. A stale client sending the old key has it silently dropped here.
    return SettingsBodyResult.Ok(settings.copy(model = model, thinkingLevel = level))
}

/** general: { autoUpdate?: boolean } */
fun parseGeneralSettingsBody(body: JsonElement?): SettingsBodyResult<GeneralSettings> {
    val raw = asRecord(body) ?: return invalid("Invalid JSON body")
    var settings = GeneralSettings()
    if (raw.containsKey("autoUpdate")) {
        val value = raw["autoUpdate"].elementBool() ?: return invalid("autoUpdate must be a boolean")
        settings = settings.copy(autoUpdate = value)
    }
    return SettingsBodyResult.Ok(settings)
}

/** claudeCode: explicit app-wide opt-in. Empty section resets to off. */
fun parseClaudeCodeSettingsBody(body: JsonElement?): SettingsBodyResult<ClaudeCodeSettings> {
    val raw = asRecord(body) ?: return invalid("Invalid JSON body")
    if (!raw.containsKey("enabled")) return SettingsBodyResult.Ok(ClaudeCodeSettings())
    val enabled = raw["enabled"].elementBool() ?: return invalid("enabled must be a boolean")
    return SettingsBodyResult.Ok(ClaudeCodeSettings(enabled = enabled))
}

/** agent.models: only the six known background roles; each override's fields
 *  mirror ChatSettings (model pair + independent thinkingLevel). */
private fun parseRoleOverride(
    value: JsonElement?,
    role: String,
): Any /* RoleModelOverride | String error */ {
    val raw = asRecord(value) ?: return "$role must be an object"
    var parsedOverride = RoleModelOverride()
    val rawModel = raw["model"]
    if (rawModel != null) {
        val obj = rawModel as? JsonObject
        val provider = obj?.get("provider").elementStr()
        val id = obj?.get("id").elementStr()
        if (obj == null || provider == null || id == null) {
            return "$role.model must be {provider, id}"
        }
        parsedOverride = parsedOverride.copy(model = ModelPin(provider = provider, id = id))
    }
    if (raw.containsKey("thinkingLevel")) {
        val value = raw["thinkingLevel"].elementStr()
            ?: return "$role.thinkingLevel must be a string"
        parsedOverride = parsedOverride.copy(thinkingLevel = thinkingLevelOf(value))
    }
    return parsedOverride
}

/** A boolean map (tools / prompts switches): every value must be boolean. */
private class BooleanMapResult(
    val map: Map<String, Boolean>? = null,
    val error: String? = null,
)

private fun parseBooleanMap(value: JsonElement?, field: String): BooleanMapResult {
    if (value == null) return BooleanMapResult()
    val raw = asRecord(value) ?: return BooleanMapResult(error = "$field must be an object")
    val out = linkedMapOf<String, Boolean>()
    for ((key, entry) in raw) {
        val b = entry.elementBool() ?: return BooleanMapResult(error = "$field.$key must be a boolean")
        out[key] = b
    }
    return BooleanMapResult(map = out)
}

/**
 * agent: { workerRequestConcurrency?, models?, tools?, prompts?, search?,
 * graphTools?, fileAccess? } — model/thinking validity against the catalog is
 * checked by the route (validateChatSettings discipline); prompt switch-on
 * membership is checked by the route (needs the store).
 */
fun parseAgentSettingsBody(body: JsonElement?): SettingsBodyResult<AgentSettings> {
    val raw = asRecord(body) ?: return invalid("Invalid JSON body")
    var settings = AgentSettings()
    if (raw.containsKey("workerRequestConcurrency")) {
        val value = raw["workerRequestConcurrency"].elementNum()
        if (value == null || !isSafeInteger(value) || value <= 0.0) {
            return invalid("workerRequestConcurrency must be a positive, safely representable whole number")
        }
        settings = settings.copy(workerRequestConcurrency = value.toLong())
    }
    if (raw.containsKey("models")) {
        val models = asRecord(raw["models"]) ?: return invalid("models must be an object")
        val parsed = linkedMapOf<BackgroundModelRole, RoleModelOverride>()
        for ((roleKey, value) in models) {
            val role = BACKGROUND_MODEL_ROLES.find { it.wire() == roleKey }
                ?: return invalid("unknown role \"$roleKey\" (supported: ${BACKGROUND_MODEL_ROLES.joinToString(", ") { it.wire() }})")
            val parsedOverride = parseRoleOverride(value, roleKey)
            if (parsedOverride is String) return invalid(parsedOverride)
            val overrideValue = parsedOverride as RoleModelOverride
            if (overrideValue.model != null || overrideValue.thinkingLevel != null) parsed[role] = overrideValue
        }
        if (parsed.isNotEmpty()) settings = settings.copy(models = parsed)
    }
    val tools = parseBooleanMap(raw["tools"], "tools")
    val toolsError = tools.error
    if (toolsError != null) return invalid(toolsError)
    val toolMap = tools.map
    if (toolMap != null) {
        // Unknown tool keys are rejected at WRITE time (user decision
        // 2026-09-19): the read-side sanitizer stays lenient for forward-compat.
        for (key in toolMap.keys) {
            if (key !in WRITABLE_TOOL_KEYS) {
                return invalid("unknown tool \"$key\" (supported: ${WRITABLE_TOOL_KEYS.joinToString(", ")})")
            }
        }
        settings = settings.copy(tools = toolMap)
    }
    val prompts = parseBooleanMap(raw["prompts"], "prompts")
    val promptsError = prompts.error
    if (promptsError != null) return invalid(promptsError)
    val promptMap = prompts.map
    if (promptMap != null) settings = settings.copy(prompts = promptMap)
    if (raw.containsKey("search")) {
        val search = asRecord(raw["search"]) ?: return invalid("search must be an object")
        if (search.containsKey("engine")) {
            val engine = search["engine"].elementStr()
            if (!isSearchEngineId(engine)) {
                return invalid("search.engine must be ${SEARCH_ENGINES.joinToString(", ") { "\"${it.id.name}\"" }}")
            }
            settings = settings.copy(search = SearchSettings(engine = searchEngineOf(engine)))
        }
    }
    // Prober graph tools (wave 7): strict write side — object shape only;
    // `enabled` boolean when present. Absent = ON.
    if (raw.containsKey("graphTools")) {
        val graphTools = asRecord(raw["graphTools"]) ?: return invalid("graphTools must be an object")
        if (graphTools.containsKey("enabled")) {
            val enabled = graphTools["enabled"].elementBool()
                ?: return invalid("graphTools.enabled must be a boolean")
            settings = settings.copy(graphTools = GraphToolsSettings(enabled = enabled))
        } else {
            settings = settings.copy(graphTools = GraphToolsSettings())
        }
    }
    if (raw.containsKey("fileAccess")) {
        val parsed = parseFileAccessSettingsService(raw["fileAccess"])
        val fileAccess = parsed.settings ?: return invalid(parsed.error ?: "fileAccess must be an object")
        if (fileAccess.folders.any { it != "~" && !it.startsWith("~/") && !isAbsoluteServerPath(it) }) {
            return invalid("fileAccess.folders must be absolute on the server filesystem (or start with ~/)")
        }
        settings = settings.copy(fileAccess = fileAccess)
    }
    return SettingsBodyResult.Ok(settings)
}

// ─── appearance ─────────────────────────────────────────────────────────────

private class HexParse(val color: String? = null, val error: String? = null)

/** A hex-or-null color field (appearance colors): null = default. */
private fun parseHexOrNull(value: JsonElement?, field: String): HexParse {
    if (value is JsonNull) return HexParse(color = null)
    val s = value.elementStr()
    if (s == null || !isHexColor(s)) return HexParse(error = "$field must be a #hex color or null")
    return HexParse(color = s)
}

private fun AppearanceColorOverrides.withColor(key: String, value: String?): AppearanceColorOverrides = when (key) {
    "surface" -> copy(surface = value)
    "border" -> copy(border = value)
    "text" -> copy(text = value)
    "textMuted" -> copy(textMuted = value)
    "accent" -> copy(accent = value)
    "code" -> copy(code = value)
    "error" -> copy(error = value)
    "success" -> copy(success = value)
    "warning" -> copy(warning = value)
    else -> this
}

/**
 * appearance: { theme?, background?, colors?, fontFamily?, proseFontSize?,
 * codeLigatures?, sessionNameSerif?, mdRendering? } — `theme` is shape-checked
 * here (slug); whether it EXISTS is the route's check.
 */
fun parseAppearanceSettingsBody(body: JsonElement?): SettingsBodyResult<AppearanceSettings> {
    val raw = asRecord(body) ?: return invalid("Invalid JSON body")
    var settings = AppearanceSettings()
    if (raw.containsKey("theme")) {
        val theme = raw["theme"].elementStr()
        if (theme == null || !isThemeId(theme)) return invalid("theme must be a theme id (lowercase slug)")
        settings = settings.copy(theme = theme)
    }
    if (raw.containsKey("background")) {
        val parsed = parseHexOrNull(raw["background"], "background")
        if (parsed.error != null) return invalid(parsed.error)
        settings = settings.copy(background = parsed.color)
    }
    if (raw.containsKey("colors")) {
        val colors = asRecord(raw["colors"]) ?: return invalid("colors must be an object")
        var out = AppearanceColorOverrides()
        for ((key, value) in colors) {
            if (key !in COLOR_OVERRIDE_KEYS) {
                return invalid("unknown color \"$key\" (supported: ${COLOR_OVERRIDE_KEYS.joinToString(", ")})")
            }
            val parsed = parseHexOrNull(value, "colors.$key")
            if (parsed.error != null) return invalid(parsed.error)
            out = out.withColor(key, parsed.color)
        }
        settings = settings.copy(colors = out)
    }
    if (raw.containsKey("fontFamily")) {
        val value = raw["fontFamily"]
        if (value !is JsonNull && (value.elementStr()?.trim()?.isNotEmpty() != true)) {
            return invalid("fontFamily must be a non-empty string or null")
        }
        settings = settings.copy(fontFamily = value.elementStr())
    }
    if (raw.containsKey("proseFontSize")) {
        val value = raw["proseFontSize"].elementNum()
        if (value == null || value % 1.0 != 0.0 || value < 12.0 || value > 24.0) {
            return invalid("proseFontSize must be an integer between 12 and 24")
        }
        settings = settings.copy(proseFontSize = value.toInt())
    }
    if (raw.containsKey("codeLigatures")) {
        val value = raw["codeLigatures"].elementBool() ?: return invalid("codeLigatures must be a boolean")
        settings = settings.copy(codeLigatures = value)
    }
    if (raw.containsKey("sessionNameSerif")) {
        val value = raw["sessionNameSerif"].elementBool() ?: return invalid("sessionNameSerif must be a boolean")
        settings = settings.copy(sessionNameSerif = value)
    }
    if (raw.containsKey("compactSessionList")) {
        val value = raw["compactSessionList"].elementBool() ?: return invalid("compactSessionList must be a boolean")
        settings = settings.copy(compactSessionList = value)
    }
    if (raw.containsKey("transcriptMaxWidth")) {
        val value = raw["transcriptMaxWidth"].elementNum()
        if (value == null || !isTranscriptMaxWidth(value)) {
            return invalid(
                "transcriptMaxWidth must be an even integer between $TRANSCRIPT_WIDTH_MIN_REM and " +
                    "$TRANSCRIPT_WIDTH_MAX_REM (rem); omit it for Full",
            )
        }
        settings = settings.copy(transcriptMaxWidth = value.toInt())
    }
    if (raw.containsKey("adaptiveQuestions")) {
        val value = raw["adaptiveQuestions"].elementBool() ?: return invalid("adaptiveQuestions must be a boolean")
        settings = settings.copy(adaptiveQuestions = value)
    }
    if (raw.containsKey("mdRendering")) {
        val md = asRecord(raw["mdRendering"]) ?: return invalid("mdRendering must be an object")
        var rendering = MdRenderingSettings()
        if (md.containsKey("headingWeight")) {
            val value = md["headingWeight"].elementNum()
            if (value == null || value % 1.0 != 0.0 || value < 100.0 || value > 900.0) {
                return invalid("mdRendering.headingWeight must be an integer between 100 and 900")
            }
            rendering = rendering.copy(headingWeight = value.toInt())
        }
        if (md.containsKey("boldColor")) {
            val parsed = parseHexOrNull(md["boldColor"], "mdRendering.boldColor")
            if (parsed.error != null) return invalid(parsed.error)
            rendering = rendering.copy(boldColor = parsed.color)
        }
        if (md.containsKey("italicColor")) {
            val parsed = parseHexOrNull(md["italicColor"], "mdRendering.italicColor")
            if (parsed.error != null) return invalid(parsed.error)
            rendering = rendering.copy(italicColor = parsed.color)
        }
        // The reference assigns the section only when it has keys; md has a
        // key exactly when one of the three fields was present.
        if (md.containsKey("headingWeight") || md.containsKey("boldColor") || md.containsKey("italicColor")) {
            settings = settings.copy(mdRendering = rendering)
        }
    }
    return SettingsBodyResult.Ok(settings)
}

// ─── graph ──────────────────────────────────────────────────────────────────

/**
 * graph: the collapsed section { enabled?, rendering?, extractionChunkTokens? }.
 * Old-shape keys in a body are ignored, not rejected.
 */
fun parseGraphSettingsBody(body: JsonElement?): SettingsBodyResult<GraphSettings> {
    val raw = asRecord(body) ?: return invalid("Invalid JSON body")
    var settings = GraphSettings()
    if (raw.containsKey("enabled")) {
        val enabled = raw["enabled"].elementBool() ?: return invalid("enabled must be a boolean")
        settings = settings.copy(enabled = enabled)
    }
    if (raw.containsKey("rendering")) {
        val rendering = raw["rendering"].elementBool() ?: return invalid("rendering must be a boolean")
        settings = settings.copy(rendering = rendering)
    }
    if (raw.containsKey("extractionChunkTokens")) {
        val value = raw["extractionChunkTokens"].elementNum()
        if (value == null || !value.isFinite()) return invalid("extractionChunkTokens must be a number")
        val floored = floor(value).toLong()
        if (floored < EXTRACTION_CHUNK_TOKENS_FLOOR) {
            // every run pays the graph-carrying prompt overhead — penny-batches
            // cost more per extracted token than the content is worth.
            return invalid(
                "extractionChunkTokens must be at least $EXTRACTION_CHUNK_TOKENS_FLOOR " +
                    "(smaller batches waste the per-run graph overhead)",
            )
        }
        settings = settings.copy(extractionChunkTokens = floored)
    }
    return SettingsBodyResult.Ok(settings)
}

// ─── models ─────────────────────────────────────────────────────────────────

/**
 * models: { strong?, cheap?, vision? } — the slot tiers. Each slot is the same
 * shape as a role override; a present-but-empty slot object is rejected
 * (absent slot = unset; say what you mean). Catalog validity is checked by
 * the route (validateChatSettings discipline).
 */
fun parseModelsSettingsBody(body: JsonElement?): SettingsBodyResult<ModelsSettings> {
    val raw = asRecord(body) ?: return invalid("Invalid JSON body")
    var settings = ModelsSettings()
    for (key in raw.keys) {
        val name = MODEL_SLOTS.find { it.wire() == key }
            ?: return invalid("unknown slot \"$key\" (supported: ${MODEL_SLOTS.joinToString(", ") { it.wire() }})")
        val parsed = parseRoleOverride(raw[key], key)
        if (parsed is String) return invalid(parsed)
        val overrideValue = parsed as RoleModelOverride
        // BYOK (owner, 2026-09-22): a slot IS a model choice — no factory
        // floor exists, so a thinkingLevel alone can never run; every slot
        // write must carry the model (the level is an optional rider).
        val model = overrideValue.model
            ?: return invalid("slot \"$key\" must set a model (thinkingLevel alone cannot run — absent slot = unset)")
        val rawSlot = raw[key] as JsonObject
        val retention: CacheRetention? = if (rawSlot.containsKey("cacheRetention")) {
            cacheRetentionOf(rawSlot["cacheRetention"].elementStr())
                ?: return invalid("$key.cacheRetention must be none, short, or long")
        } else {
            null
        }
        val slot = ModelSlot(cacheRetention = retention, model = model, thinkingLevel = overrideValue.thinkingLevel)
        settings = when (name) {
            ModelSlotName.STRONG -> settings.copy(strong = slot)
            ModelSlotName.CHEAP -> settings.copy(cheap = slot)
            ModelSlotName.VISION -> settings.copy(vision = slot)
        }
    }
    return SettingsBodyResult.Ok(settings)
}

// ─── compaction / dictation / custom overrides ─────────────────────────────

/**
 * compaction: opt-in reasoning accounting (boolean, default off) and the
 * projected-token budget over which a session summarizes its own history.
 * A present thresholdTokens must be a number at or above the floor (anti-
 * churn). Absent = factory default 150k at resolution. Replace-whole.
 */
fun parseCompactionSettingsBody(body: JsonElement?): SettingsBodyResult<CompactionSettings> {
    val raw = asRecord(body) ?: return invalid("Invalid JSON body")
    var settings = CompactionSettings()
    if (raw.containsKey("includeReasoning")) {
        val value = raw["includeReasoning"].elementBool()
            ?: return invalid("includeReasoning must be true or false")
        settings = settings.copy(includeReasoning = value)
    }
    if (raw.containsKey("thresholdTokens")) {
        val value = raw["thresholdTokens"].elementNum()
        if (value == null || !value.isFinite()) return invalid("thresholdTokens must be a number")
        val floored = floor(value).toLong()
        if (floored < COMPACTION_THRESHOLD_FLOOR) {
            return invalid(
                "thresholdTokens must be at least $COMPACTION_THRESHOLD_FLOOR " +
                    "(compaction keeps a ~20k-token recent tail — smaller budgets would churn it)",
            )
        }
        settings = settings.copy(thresholdTokens = floored)
    }
    return SettingsBodyResult.Ok(settings)
}

/** dictation: { language?: one of Nova-3's supported language codes } */
fun parseDictationSettingsBody(body: JsonElement?): SettingsBodyResult<DictationSettings> {
    val raw = asRecord(body) ?: return invalid("Invalid JSON body")
    if (!raw.containsKey("language")) return SettingsBodyResult.Ok(DictationSettings())
    val language = raw["language"].elementStr()
    if (!isDictationLanguageService(language)) return invalid("Unsupported dictation language")
    return SettingsBodyResult.Ok(DictationSettings(language = language))
}

/**
 * The custom endpoint's per-model pins (PATCH /api/custom-provider): the whole
 * desired map, replace-whole like every section. Strict write side — a token
 * count must be a whole number at or above the floor (the read side clamps,
 * this rejects). `reasoning` is the tri-state capability pin.
 */
fun parseCustomModelOverridesBody(body: JsonElement?): SettingsBodyResult<Map<String, CustomModelOverride>> {
    val raw = asRecord(body) ?: return invalid("Invalid JSON body")
    val map = asRecord(raw["overrides"])
        ?: return invalid("overrides must be a { modelId: { context?, maxTokens?, reasoning? } } map")
    val out = linkedMapOf<String, CustomModelOverride>()
    for ((key, value) in map) {
        val id = key.trim()
        if (id.isEmpty()) return invalid("override keys must be non-empty model ids")
        val entry = asRecord(value) ?: return invalid("override for $id must be an object")
        var pin = CustomModelOverride()
        for (field in listOf("context", "maxTokens")) {
            if (!entry.containsKey(field)) continue
            val v = entry[field].elementNum()
            if (v == null || v % 1.0 != 0.0 || v < CUSTOM_MODEL_PIN_FLOOR.toDouble()) {
                return invalid("$field for $id must be a whole number of tokens at least $CUSTOM_MODEL_PIN_FLOOR")
            }
            pin = if (field == "context") pin.copy(context = v.toLong()) else pin.copy(maxTokens = v.toLong())
        }
        if (entry.containsKey("reasoning")) {
            val reasoning = entry["reasoning"].elementBool()
                ?: return invalid("reasoning for $id must be true or false")
            pin = pin.copy(reasoning = reasoning)
        }
        // LinkedHashMap assignment is prototype-safe (the TS defineProperty
        // guard against a "__proto__" model id).
        out[id] = pin
    }
    return SettingsBodyResult.Ok(out)
}

/**
 * The section→parser map for PUT /api/settings/[section]. The custom endpoint
 * is NOT a section — it connects via POST /api/custom-provider.
 */
val SETTINGS_SECTIONS: Map<String, (JsonElement?) -> SettingsBodyResult<*>> = linkedMapOf(
    "general" to ::parseGeneralSettingsBody,
    "chat" to ::parseSettingsBody,
    "agent" to ::parseAgentSettingsBody,
    "appearance" to ::parseAppearanceSettingsBody,
    "graph" to ::parseGraphSettingsBody,
    "compaction" to ::parseCompactionSettingsBody,
    "models" to ::parseModelsSettingsBody,
    "dictation" to ::parseDictationSettingsBody,
    "claudeCode" to ::parseClaudeCodeSettingsBody,
)

typealias SettingsSectionName = String

// ─── private mirrors of core/file-access.ts + core/dictation.ts ────────────
// RECONCILE: both modules' parsers are private inside settings/Settings.kt;
// these mirrors keep the write side exact until their ports expose the helpers.

private class FileAccessParse(
    val settings: FileAccessSettings? = null,
    val error: String? = null,
)

private fun isFileAccessFolder(folder: String): Boolean =
    !folder.contains("\u0000") &&
        (folder == "~" || folder.startsWith("~/") || folder.startsWith("/") ||
            Regex("^[A-Za-z]:[\\\\/]").containsMatchIn(folder) || folder.startsWith("\\\\"))

/** The server-filesystem absolute check (node path.isAbsolute on either style). */
private fun isAbsoluteServerPath(folder: String): Boolean =
    folder.startsWith("/") || Regex("^[A-Za-z]:[\\\\/]").containsMatchIn(folder) || folder.startsWith("\\\\")

/** Security-sensitive preferences use the SAME strict read/write parser:
 *  malformed policy must not disappear into a default-unrestricted value. */
private fun parseFileAccessSettingsService(raw: JsonElement?): FileAccessParse {
    val value = raw as? JsonObject ?: return FileAccessParse(error = "fileAccess must be an object")
    if (value.keys.any { it != "restricted" && it != "folders" }) {
        return FileAccessParse(error = "fileAccess contains unsupported fields")
    }
    if (value.containsKey("restricted") && value["restricted"].elementBool() == null) {
        return FileAccessParse(error = "fileAccess.restricted must be a boolean")
    }
    val foldersRaw = value["folders"]
    if (value.containsKey("folders") && foldersRaw !is JsonArray) {
        return FileAccessParse(error = "fileAccess.folders must be an array")
    }
    val folders = mutableListOf<String>()
    for (entry in foldersRaw as? JsonArray ?: emptyList()) {
        val s = entry.elementStr()
        if (s == null || !isFileAccessFolder(s.trim())) {
            return FileAccessParse(
                error = "fileAccess.folders entries must be absolute paths (or start with ~/), without NUL characters",
            )
        }
        val folder = s.trim()
        if (folder !in folders) folders.add(folder)
    }
    return FileAccessParse(
        settings = FileAccessSettings(
            restricted = value["restricted"].elementBool() == true,
            folders = folders,
        ),
    )
}

// RECONCILE: mirror of dictation.ts NOVA_3_LANGUAGES codes + "multi".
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

private fun isDictationLanguageService(value: String?): Boolean =
    value != null && value in DICTATION_LANGUAGE_CODES

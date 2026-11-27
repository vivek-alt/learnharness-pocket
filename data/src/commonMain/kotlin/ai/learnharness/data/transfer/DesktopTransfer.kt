package ai.learnharness.data.transfer

import ai.learnharness.core.contracts.CURRENT_CHAT_VERSION
import ai.learnharness.core.contracts.CURRENT_GRAPH_FORMAT_VERSION
import ai.learnharness.core.contracts.ChatRecord
import ai.learnharness.core.contracts.CoverageEntry
import ai.learnharness.core.contracts.GraphChain
import ai.learnharness.core.contracts.GraphNode
import ai.learnharness.core.contracts.NotesSource
import ai.learnharness.core.contracts.Position
import ai.learnharness.core.contracts.SessionCheckpoint
import ai.learnharness.core.ports.AuthStore
import ai.learnharness.core.ports.LedgerRewrite
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.settings.sanitizeUserSettings
import ai.learnharness.core.theme.ThemeFileData
import ai.learnharness.core.theme.isBuiltinThemeId
import ai.learnharness.core.theme.isThemeId
import ai.learnharness.core.theme.sanitizeThemeFile
import ai.learnharness.core.prompt.isValidSegmentPath
import ai.learnharness.data.filestore.FileStore
import ai.learnharness.data.json.toJsonLines
import ai.learnharness.data.json.toPrettyJson
import ai.learnharness.data.store.JsonPromptOverrideStore
import ai.learnharness.data.store.JsonSettingsStore
import ai.learnharness.data.store.JsonSourceOrganizationStore
import ai.learnharness.data.store.JsonThemeStore
import ai.learnharness.data.store.RoomChatStore
import ai.learnharness.data.store.RoomGraphStore
import ai.learnharness.data.store.RoomRenderSettingsStore
import ai.learnharness.data.store.isValidChatId
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

/**
 * DESKTOP-FORMAT TRANSFER (the v1 cross-device seam).
 *
 * Export writes the reference app's data layout into any [FileStore]:
 *
 *   chats/<id>.json          ChatRecord (the full native record)
 *   graph/nodes.jsonl        raw append-order node lines
 *   graph/chains.jsonl       raw chain-assertion lines
 *   graph/sessions.jsonl     emission checkpoints
 *   graph/coverage.jsonl     per-message extraction coverage
 *   graph/sources.json       { srcId: NotesSource }
 *   graph/positions.json     { positions: { nodeId: {x,y} }, updatedAt }
 *   graph/render-settings.json
 *   graph/source-organization.json
 *   graph/format.json        { version: 1 }
 *   settings.json            the flattened UserSettings record
 *   themes/<id>.json         ThemeFile (only when includeThemes)
 *   prompts/**/[name].md      override text (only when includePrompts)
 *   auth.json                ONLY when includeCredentials (SECRETS)
 *
 * Import reads the same layout. Chats replace their whole local record;
 * graph ledgers append (MERGE) or replace each present ledger atomically
 * (REPLACE). Settings and render settings, when present, are applied.
 * Credentials are skipped unless explicitly requested.
 *
 * This helper is intentionally NOT an automatic background sync: the v1
 * feature is an explicit user-triggered export/import, one writer at a time.
 */
class DesktopTransfer(
    private val chats: RoomChatStore,
    private val graph: RoomGraphStore,
    private val settings: JsonSettingsStore,
    private val renderSettings: RoomRenderSettingsStore? = null,
    private val themes: JsonThemeStore? = null,
    private val prompts: JsonPromptOverrideStore? = null,
    private val sourceOrganization: JsonSourceOrganizationStore? = null,
    private val auth: AuthStore? = null,
) {

    enum class ImportMode { MERGE, REPLACE }

    data class ExportReport(
        val chats: Int,
        val nodes: Int,
        val chains: Int,
        val checkpoints: Int,
        val coverage: Int,
        val sources: Int,
        val positions: Int,
        val settings: Boolean,
        val renderSettings: Boolean,
        val sourceOrganization: Boolean,
        val themes: Int,
        val prompts: Int,
        val credentials: Int,
        val filesWritten: Int,
    )

    data class ImportReport(
        val chats: Int,
        val nodes: Int,
        val chains: Int,
        val checkpoints: Int,
        val coverage: Int,
        val sources: Int,
        val positions: Int,
        val settings: Boolean,
        val renderSettings: Boolean,
        val sourceOrganization: Boolean,
        val themes: Int,
        val prompts: Int,
        val credentials: Int,
        /** Paths that were unreadable, newer-versioned, or malformed. */
        val skipped: List<String>,
    )

    fun exportTo(
        target: FileStore,
        includeThemes: Boolean = true,
        includePrompts: Boolean = true,
        includeCredentials: Boolean = false,
    ): ExportReport {
        val renderStore = renderSettings
        val themeStore = themes
        val promptStore = prompts
        val organizationStore = sourceOrganization
        val authStore = auth

        var filesWritten = 0
        fun write(path: String, text: String) {
            target.writeText(path, text)
            filesWritten++
        }

        var records = 0
        for (summary in chats.listChats()) {
            val record = chats.getChat(summary.id) ?: continue
            write(
                "chats/${record.id}.json",
                encode(ChatRecord.serializer(), record.copy(version = CURRENT_CHAT_VERSION)).toPrettyJson(),
            )
            records++
        }

        val nodes = graph.readNodes()
        val chains = graph.readChains()
        val checkpoints = graph.readCheckpoints()
        val coverage = graph.readCoverage()
        write("graph/nodes.jsonl", nodes.map { encode(GraphNode.serializer(), it) }.toJsonLines())
        write("graph/chains.jsonl", chains.map { encode(GraphChain.serializer(), it) }.toJsonLines())
        write("graph/sessions.jsonl", checkpoints.map { encode(SessionCheckpoint.serializer(), it) }.toJsonLines())
        write("graph/coverage.jsonl", coverage.map { encode(CoverageEntry.serializer(), it) }.toJsonLines())

        val sources = graph.readSources()
        write(
            "graph/sources.json",
            JsonObject(sources.associate { it.id to encode(NotesSource.serializer(), it) }).toPrettyJson(),
        )

        val positions = graph.readPositions()
        val positionsJson = JsonObject(
            positions.mapValues { (_, position) ->
                JsonObject(
                    mapOf(
                        "x" to JsonPrimitive(position.x),
                        "y" to JsonPrimitive(position.y),
                    ),
                )
            },
        )
        write(
            "graph/positions.json",
            JsonObject(
                mapOf(
                    "positions" to positionsJson,
                    "updatedAt" to JsonPrimitive(nowStamp()),
                ),
            ).toPrettyJson(),
        )

        write(
            "graph/format.json",
            JsonObject(mapOf("version" to JsonPrimitive(CURRENT_GRAPH_FORMAT_VERSION))).toPrettyJson() + "\n",
        )

        val settingsWritten = settings.readSettings()?.let {
            write("settings.json", settings.encodeRecord(it).toPrettyJson())
            true
        } ?: false

        val renderWritten = renderStore?.read()?.let {
            write("graph/render-settings.json", encode(ai.learnharness.core.render.GraphRenderSettings.serializer(), it).toPrettyJson())
            true
        } ?: false

        val organizationWritten = organizationStore?.let {
            write("graph/source-organization.json", it.read().toPrettyJson() + "\n")
            true
        } ?: false

        var themesWritten = 0
        if (includeThemes && themeStore != null) {
            for (theme in themeStore.listThemes()) {
                val stored = themeStore.readTheme(theme.id) ?: continue
                val file = ThemeFileData(name = stored.name, mode = stored.mode, colors = stored.colors)
                write(
                    "themes/${stored.id}.json",
                    encode(ThemeFileData.serializer(), file).toPrettyJson() + "\n",
                )
                themesWritten++
            }
        }

        var promptsWritten = 0
        if (includePrompts && promptStore != null) {
            for (path in promptStore.listOverrides()) {
                val text = promptStore.readOverride(path) ?: continue
                write("prompts/$path", text)
                promptsWritten++
            }
        }

        var credentials = 0
        if (includeCredentials && authStore != null) {
            val vars = authStore.authVars()
            write(
                "auth.json",
                JsonObject(vars.mapValues { JsonPrimitive(it.value) }).toPrettyJson() + "\n",
            )
            credentials = vars.size
        }

        return ExportReport(
            chats = records,
            nodes = nodes.size,
            chains = chains.size,
            checkpoints = checkpoints.size,
            coverage = coverage.size,
            sources = sources.size,
            positions = positions.size,
            settings = settingsWritten,
            renderSettings = renderWritten,
            sourceOrganization = organizationWritten,
            themes = themesWritten,
            prompts = promptsWritten,
            credentials = credentials,
            filesWritten = filesWritten,
        )
    }

    fun importFrom(
        source: FileStore,
        mode: ImportMode = ImportMode.MERGE,
        includeCredentials: Boolean = false,
    ): ImportReport {
        val renderStore = renderSettings
        val organizationStore = sourceOrganization
        val themeStore = themes
        val promptStore = prompts
        val authStore = auth
        val skipped = mutableListOf<String>()

        var chatsImported = 0
        for (name in source.listFiles("chats")) {
            if (!name.endsWith(".json")) continue
            val path = "chats/$name"
            val text = source.readText(path)
            if (text == null) {
                skipped += path
                continue
            }
            val element = runCatching { CoreJson.json.parseToJsonElement(text) }.getOrNull()
            if (element == null) {
                skipped += path
                continue
            }
            val version = recordVersion(element)
            if (version != null && version > CURRENT_CHAT_VERSION) {
                skipped += path
                continue
            }
            val record = runCatching {
                CoreJson.json.decodeFromJsonElement(ChatRecord.serializer(), element)
            }.getOrNull()
            if (record == null || !isValidChatId(record.id) || !chats.importRecord(record)) {
                skipped += path
                continue
            }
            chatsImported++
        }

        // The graph-family format sidecar: a newer-stamped export is refused
        // as a whole (the reference's honest-refusal rule), never guessed at.
        val graphVersion = recordVersion(readElement(source, "graph/format.json") ?: JsonNull)
        val graphRefused = graphVersion != null && graphVersion > CURRENT_GRAPH_FORMAT_VERSION
        if (graphRefused) skipped += "graph/format.json"

        val nodes = if (graphRefused) null else readLedger(source, "graph/nodes.jsonl", GraphNode.serializer(), skipped)
        val chains = if (graphRefused) null else readLedger(source, "graph/chains.jsonl", GraphChain.serializer(), skipped)
        val checkpoints = if (graphRefused) null else readLedger(source, "graph/sessions.jsonl", SessionCheckpoint.serializer(), skipped)
        val coverage = if (graphRefused) null else readLedger(source, "graph/coverage.jsonl", CoverageEntry.serializer(), skipped)

        if (!graphRefused) {
            if (mode == ImportMode.REPLACE) {
                graph.rewriteLedgers(
                    LedgerRewrite(
                        nodes = nodes,
                        chains = chains,
                        checkpoints = checkpoints,
                        coverage = coverage,
                    ),
                )
            } else {
                nodes?.let { graph.appendNodes(it) }
                chains?.let { graph.appendChains(it) }
                checkpoints?.let { graph.appendCheckpoints(it) }
                coverage?.let { graph.appendCoverage(it) }
            }
        }

        val importedSources = if (graphRefused) null else readSources(source)
        if (importedSources != null) {
            if (mode == ImportMode.REPLACE) {
                graph.replaceSources(importedSources)
            } else {
                importedSources.forEach { graph.upsertSource(it) }
            }
        }

        var positionsImported = 0
        val importedPositions = if (graphRefused) null else readPositions(source)
        if (importedPositions != null) {
            val next = when (mode) {
                ImportMode.REPLACE -> importedPositions
                ImportMode.MERGE -> graph.readPositions() + importedPositions
            }
            graph.writePositions(next)
            positionsImported = importedPositions.size
        }

        var renderImported = false
        if (!graphRefused) {
            readElement(source, "graph/render-settings.json")?.let { element ->
                if (renderStore != null) {
                    runCatching { renderStore.writeRaw(element) }.onSuccess { renderImported = true }
                        .onFailure { skipped += "graph/render-settings.json" }
                }
            }
        }

        var organizationImported = false
        if (!graphRefused) {
            readElement(source, "graph/source-organization.json")?.let { element ->
                if (organizationStore != null) {
                    organizationStore.write(element)
                    organizationImported = true
                }
            }
        }

        var settingsImported = false
        readElement(source, "settings.json")?.let { element ->
            val clean = sanitizeUserSettings(element)
            if (clean != null) {
                settings.writeSettings(clean)
                settingsImported = true
            } else {
                skipped += "settings.json"
            }
        }

        var themesImported = 0
        if (themeStore != null) {
            for (name in source.listFiles("themes")) {
                if (!name.endsWith(".json")) continue
                val id = name.dropLast(".json".length)
                if (!isThemeId(id) || isBuiltinThemeId(id)) {
                    skipped += "themes/$name"
                    continue
                }
                val element = readElement(source, "themes/$name") ?: continue
                val parsed = sanitizeThemeFile(element)
                if (parsed == null) {
                    skipped += "themes/$name"
                    continue
                }
                themeStore.writeTheme(id, parsed)
                themesImported++
            }
        }

        var promptsImported = 0
        if (promptStore != null) {
            for (path in source.listFilesRecursive("prompts")) {
                if (!path.endsWith(".md") || !isValidSegmentPath(path)) {
                    skipped += "prompts/$path"
                    continue
                }
                val text = source.readText("prompts/$path") ?: continue
                promptStore.writeOverride(path, text)
                promptsImported++
            }
        }

        var credentials = 0
        if (includeCredentials && authStore != null) {
            readElement(source, "auth.json")?.let { element ->
                val obj = element as? JsonObject
                if (obj == null) {
                    skipped += "auth.json"
                } else {
                    for ((name, value) in obj) {
                        val primitive = value as? JsonPrimitive ?: continue
                        if (!primitive.isString) continue
                        authStore.setAuthVar(name, primitive.content)
                        credentials++
                    }
                }
            }
        }

        return ImportReport(
            chats = chatsImported,
            nodes = nodes?.size ?: 0,
            chains = chains?.size ?: 0,
            checkpoints = checkpoints?.size ?: 0,
            coverage = coverage?.size ?: 0,
            sources = importedSources?.size ?: 0,
            positions = positionsImported,
            settings = settingsImported,
            renderSettings = renderImported,
            sourceOrganization = organizationImported,
            themes = themesImported,
            prompts = promptsImported,
            credentials = credentials,
            skipped = skipped,
        )
    }

    // ─── internals ─────────────────────────────────────────────────────────

    private fun <T> readLedger(
        source: FileStore,
        path: String,
        serializer: kotlinx.serialization.KSerializer<T>,
        skipped: MutableList<String>,
    ): List<T>? {
        val text = source.readText(path) ?: return null
        val out = mutableListOf<T>()
        for (line in text.split('\n')) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val element = runCatching { CoreJson.json.parseToJsonElement(trimmed) }.getOrNull()
            val record = element?.let { runCatching { CoreJson.json.decodeFromJsonElement(serializer, it) }.getOrNull() }
            if (record == null) skipped += path else out += record
        }
        return out
    }

    private fun readSources(source: FileStore): List<NotesSource>? {
        val element = readElement(source, "graph/sources.json") ?: return null
        val obj = element as? JsonObject ?: return emptyList()
        return obj.values.mapNotNull { value ->
            runCatching { CoreJson.json.decodeFromJsonElement(NotesSource.serializer(), value) }.getOrNull()
        }
    }

    private fun readPositions(source: FileStore): Map<String, Position>? {
        val element = readElement(source, "graph/positions.json") ?: return null
        val positions = ((element as? JsonObject)?.get("positions") as? JsonObject) ?: return emptyMap()
        val out = linkedMapOf<String, Position>()
        for ((nodeId, value) in positions) {
            val obj = value as? JsonObject ?: continue
            val x = strictDouble(obj["x"]) ?: continue
            val y = strictDouble(obj["y"]) ?: continue
            out[nodeId] = Position(x = x, y = y)
        }
        return out
    }

    private fun readElement(source: FileStore, path: String): JsonElement? {
        val text = source.readText(path) ?: return null
        return runCatching { CoreJson.json.parseToJsonElement(text) }.getOrNull()
    }

    private fun recordVersion(element: JsonElement): Int? {
        val value = (element as? JsonObject)?.get("version") ?: return null
        val primitive = value as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.content.toIntOrNull()
    }

    private fun strictDouble(element: JsonElement?): Double? {
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.content.toDoubleOrNull()?.takeIf { it.isFinite() }
    }

    private fun nowStamp(): String = ai.learnharness.data.platform.currentIsoTime()

    private fun <T> encode(serializer: kotlinx.serialization.KSerializer<T>, value: T): JsonElement =
        CoreJson.json.encodeToJsonElement(serializer, value)
}

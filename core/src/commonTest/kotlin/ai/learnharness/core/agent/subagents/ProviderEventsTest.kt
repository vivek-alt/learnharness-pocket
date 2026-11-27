package ai.learnharness.core.agent.subagents

import ai.learnharness.core.agent.tools.PathOps
import ai.learnharness.core.serial.CoreJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/provider-events.test.ts` — the raw-wire recorder
 * pins (owner, 2026-10-04).
 *
 * The recorder is env-gated debug tooling (LH_PROVIDER_EVENTS=1); these
 * pins hold its mechanics: off = zero surface (no observer, no file), on =
 * one JSONL per chat under data/debug/provider-events/, safe degradation,
 * and the byte cap that stops a runaway turn from filling the disk.
 *
 * The reference's `fs`/`process.env` calls become the platform seams
 * ([ProviderEventsFiles], [ProviderEventsEnvironment]) — an in-memory writer
 * here. SKIPPED: "non-serializable adapter payloads degrade to a type note"
 * — Kotlin events are [JsonElement] (already serializable), so a cyclic /
 * BigInt payload cannot reach `encodeEvent`; the degrade branch has no
 * Kotlin analogue (the port note in ProviderEvents.kt records this).
 */
class ProviderEventsTest {

    private val env = "LH_PROVIDER_EVENTS"
    private val realCap = 20L * 1024L * 1024L

    /** In-memory [ProviderEventsFiles] — append-only per-file text. */
    private class MemoryFiles : ProviderEventsFiles {
        val contents: MutableMap<String, String> = linkedMapOf()

        override fun exists(file: String): Boolean = contents.containsKey(file)

        override fun size(file: String): Long =
            contents[file]?.encodeToByteArray()?.size?.toLong() ?: 0L

        override fun mkdirs(dir: String) = Unit

        override fun append(file: String, text: String) {
            contents[file] = (contents[file] ?: "") + text
        }
    }

    private lateinit var files: MemoryFiles
    private var savedEnv: Map<String, String?> = emptyMap()
    private var savedDir: String = ""
    private var savedCap: Long = 0L
    private lateinit var savedFiles: ProviderEventsFiles

    @BeforeTest
    fun installSeams() {
        savedEnv = ProviderEventsEnvironment.env
        savedDir = providerEventsDir.current
        savedCap = providerEventsCap.current
        savedFiles = ProviderEventsFilesHolder.current
        files = MemoryFiles()
        ProviderEventsFilesHolder.current = files
    }

    @AfterTest
    fun restoreSeams() {
        ProviderEventsEnvironment.env = savedEnv
        providerEventsDir.current = savedDir
        providerEventsCap.current = savedCap
        ProviderEventsFilesHolder.current = savedFiles
    }

    private fun readLines(dir: String, chatId: String): List<JsonObject> {
        val file = PathOps.join(dir, "$chatId.jsonl")
        val text = assertNotNull(files.contents[file], "expected $file")
        return text.trim().split("\n").map { CoreJson.json.parseToJsonElement(it).jsonObject }
    }

    @Test
    fun envOffNoObserverNoNoteNoFileZeroSurface() {
        val dir = "test-provider-events-off"
        providerEventsDir.current = dir
        ProviderEventsEnvironment.env = emptyMap()

        assertFalse(providerEventsEnabled())
        assertNull(providerEventObserver("chat_x", "teacher"))
        providerEventNote("chat_x", "teacher", "run start") // must be a silent no-op
        assertFalse(files.exists(PathOps.join(dir, "chat_x.jsonl")), "nothing written while off")
    }

    @Test
    fun envOnObserverWritesPinnedShapeJsonlLines() {
        val dir = "test-provider-events-on"
        providerEventsDir.current = dir
        ProviderEventsEnvironment.env = mapOf(env to "1")

        val observe = providerEventObserver("chat_y", "teacher")
        assertNotNull(observe, "enabled → observer exists")
        observe(
            buildJsonObject {
                put("type", "raw")
                put("delta", "hello")
            },
            ProviderEventModel(provider = "openrouter", id = "z-ai/glm-5.3-flash"),
        )
        providerEventNote("chat_y", "teacher", "run end")

        val lines = readLines(dir, "chat_y")
        assertEquals(2, lines.size)
        // Strip the wall-clock stamp (the reference pins `{ ...line, t: 0 }`).
        val zeroed = JsonObject(lines[0] + ("t" to JsonPrimitive(0)))
        assertEquals(
            buildJsonObject {
                put("t", 0)
                put("ctx", "teacher")
                put("provider", "openrouter")
                put("model", "z-ai/glm-5.3-flash")
                put(
                    "event",
                    buildJsonObject {
                        put("type", "raw")
                        put("delta", "hello")
                    },
                )
            },
            zeroed,
            "event line: {t, ctx, provider, model, event}",
        )
        assertTrue(lines[1]["note"]!!.jsonPrimitive.content.contains("run end"))
    }

    @Test
    fun theByteCapWritesOneMarkerAndStopsRecording() {
        val dir = "test-provider-events-cap"
        providerEventsDir.current = dir
        ProviderEventsEnvironment.env = mapOf(env to "1")
        // Deterministic sizing: cap 250, each event line ≈ 85B base + 200B pad
        // ≈ 285B → the FIRST line already crosses; every later line is dropped.
        providerEventsCap.current = 250L

        val observe = providerEventObserver("chat_cap", "teacher")
        assertNotNull(observe)
        observe(
            buildJsonObject {
                put("type", "a")
                put("pad", "x".repeat(200))
            },
            ProviderEventModel(provider = "p", id = "m"),
        ) // crosses → written + marker
        observe(
            buildJsonObject { put("type", "b") },
            ProviderEventModel(provider = "p", id = "m"),
        ) // capped: dropped

        val lines = readLines(dir, "chat_cap")
        assertEquals(2, lines.size, "one event + one cap marker")
        assertTrue(lines.last()["note"]!!.jsonPrimitive.content.contains("cap 250 bytes reached"))
        assertFalse(
            lines.any { (it["event"] as? JsonObject)?.get("type")?.jsonPrimitive?.content == "b" },
            "post-cap event dropped",
        )
    }
}

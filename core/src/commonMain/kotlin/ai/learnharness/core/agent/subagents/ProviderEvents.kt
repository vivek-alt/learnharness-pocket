package ai.learnharness.core.agent.subagents

import ai.learnharness.core.agent.tools.PathOps
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.serial.epochMillis
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * provider-events — the raw-wire recorder (owner, 2026-10-04). Port of
 * src/agent/provider-events.ts.
 *
 * pi-ai's onProviderStreamEvent observer fires for each PARSED provider stream
 * event BEFORE pi normalizes it — the exact layer where our provider-quirk
 * incident class lives: GLM-flash truncating tool-call arguments mid-JSON
 * (2026-09-25), DeepSeek resetting tool-call ids every response (2026-10-04).
 * This module turns that observer into an inspectable artifact.
 *
 * Gating (owner choice): env var only — `LH_PROVIDER_EVENTS=1`. Default off:
 * raw events carry full prompts (privacy) and unbounded volume (disk).
 *
 * Artifact: one JSONL file per chat at
 * `data/debug/provider-events/<chatId>.jsonl`. Each line:
 *   {"t":<epoch ms>,"ctx":"teacher|prober|job:<role>","provider":…,"model":…,"event":<raw>}
 * plus {"note":…} run markers. A per-file byte cap (~20 MB) writes one
 * truncation marker and stops. A non-serializable event degrades to a type
 * note, never throws (an observer exception must not kill a stream).
 *
 * PORT NOTE / VERIFY: commonMain has no `process.env` and no synchronous
 * filesystem. The platform installs [ProviderEventsEnvironment.env] and a
 * synchronous [ProviderEventsFiles.current] writer. Until then the recorder
 * is inert (the default writer throws; writeLine swallows it) — the same
 * behavior as an observer never being attached. The Kotlin agent loop does not
 * yet surface raw provider stream events, so [providerEventObserver] has no
 * attach point today; the seam is retained for the platform provider layer.
 */

/** Max bytes per chat's JSONL before recording stops (with a marker). */
private const val CAP_BYTES: Long = 20L * 1024L * 1024L

/** Test seam (the toolTimeoutMs idiom): shrink the cap to exercise it. */
object providerEventsCap {
    var current: Long = CAP_BYTES
}

/** Test seam: redirect the output directory. Platform installs the data root. */
object providerEventsDir {
    // VERIFY: platform data root (reference PATHS.debug/provider-events).
    var current: String = "debug/provider-events"
}

/** Platform env access (reference reads process.env per call). */
object ProviderEventsEnvironment {
    // VERIFY: platform env
    var env: Map<String, String?> = emptyMap()
}

/** A synchronous JSONL writer. The platform owns mkdir/append (append-only). */
interface ProviderEventsFiles {
    fun exists(file: String): Boolean
    fun size(file: String): Long
    fun mkdirs(dir: String)
    fun append(file: String, text: String)
}

/** Inert default: recording is disabled until the platform installs a writer. */
private object UnavailableProviderEventsFiles : ProviderEventsFiles {
    override fun exists(file: String): Boolean = throw IllegalStateException("provider-events writer not installed")
    override fun size(file: String): Long = throw IllegalStateException("provider-events writer not installed")
    override fun mkdirs(dir: String) = throw IllegalStateException("provider-events writer not installed")
    override fun append(file: String, text: String) = throw IllegalStateException("provider-events writer not installed")
}

object ProviderEventsFilesHolder {
    var current: ProviderEventsFiles = UnavailableProviderEventsFiles
}

/** The model shape the observer receives (structural — pi passes Model). */
data class ProviderEventModel(
    val provider: String? = null,
    val id: String? = null,
)

typealias ProviderEventObserver = (JsonElement, ProviderEventModel) -> Unit

/** Per-file accounting so the cap marker writes exactly once. */
private data class FileState(val bytes: Long, val capped: Boolean)

private val files = MutableStateFlow<Map<String, FileState>>(emptyMap())

private fun fileFor(chatId: String): String {
    // chat ids are app-minted (chat_<base36>) — sanitize against any future id
    // scheme putting path-hostile characters in here.
    val safe = chatId.replace(Regex("[^a-zA-Z0-9_-]"), "_")
    return PathOps.join(providerEventsDir.current, "$safe.jsonl")
}

private fun writeLine(file: String, line: JsonObject) {
    val state = files.value[file]
    if (state?.capped == true) return
    val text = CoreJson.json.encodeToString(
        JsonObject.serializer(),
        buildJsonObject {
            put("t", epochMillis())
            for ((key, value) in line) put(key, value)
        },
    ) + "\n"
    try {
        val io = ProviderEventsFilesHolder.current
        val before = state?.bytes ?: if (io.exists(file)) io.size(file) else 0L
        io.mkdirs(PathOps.dirname(file))
        io.append(file, text)
        val bytes = before + text.encodeToByteArray().size
        if (bytes > providerEventsCap.current) {
            files.update { it + (file to FileState(bytes, capped = true)) }
            val marker = CoreJson.json.encodeToString(
                JsonObject.serializer(),
                buildJsonObject {
                    put("t", epochMillis())
                    put("note", "cap ${providerEventsCap.current} bytes reached — recording stopped")
                },
            ) + "\n"
            io.append(file, marker)
        } else {
            files.update { it + (file to FileState(bytes, capped = false)) }
        }
    } catch (_: Exception) {
        // The debug recorder must never take a run down with it.
    }
}

/**
 * Encode an adapter-owned event safely: JSON when it cooperates, a type note
 * when it does not (cyclic/BigInt payloads). Kotlin events are JsonElement —
 * already serializable — so the payload passes through untouched.
 */
private fun encodeEvent(data: JsonElement): JsonElement = data

/** True when recording is on (read per call — toggling needs no restart). */
fun providerEventsEnabled(): Boolean =
    !ProviderEventsEnvironment.env["LH_PROVIDER_EVENTS"].isNullOrEmpty()

/**
 * The observer for one agent run, or null when disabled. Pass the result as
 * the provider layer's raw-event observer.
 */
fun providerEventObserver(chatId: String, context: String): ProviderEventObserver? {
    if (!providerEventsEnabled()) return null
    return { data, model ->
        writeLine(
            fileFor(chatId),
            buildJsonObject {
                put("ctx", context)
                model.provider?.let { put("provider", it) }
                model.id?.let { put("model", it) }
                put("event", encodeEvent(data))
            },
        )
    }
}

/**
 * A run marker (start/end/abort notes) so events correlate with the persisted
 * record; no-op when disabled.
 */
fun providerEventNote(chatId: String, context: String, text: String) {
    if (!providerEventsEnabled()) return
    writeLine(
        fileFor(chatId),
        buildJsonObject {
            put("ctx", context)
            put("note", text)
        },
    )
}

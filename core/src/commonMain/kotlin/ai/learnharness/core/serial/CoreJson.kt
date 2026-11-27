package ai.learnharness.core.serial

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The one JSON configuration for the app's persisted records and wire
 * payloads. Mirrors the reference's JSON usage: unknown keys are ignored
 * (forward-compat leniency), nulls are omitted, and defaults are encoded.
 */
object CoreJson {
    val json: Json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }
}

// ─── JsonElement helpers (readers of `unknown` payloads) ────────────────────

/** Cast to JsonObject, or null. */
fun JsonElement?.obj(): JsonObject? = this as? JsonObject

/** The string field [field], or null. */
fun JsonElement?.str(field: String): String? =
    ((this as? JsonObject)?.get(field) as? JsonPrimitive)?.contentOrNull

/** The boolean field [field], or null. */
fun JsonElement?.bool(field: String): Boolean? =
    ((this as? JsonObject)?.get(field) as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()

/** The array field [field], or null. */
fun JsonElement?.arr(field: String): List<JsonElement>? =
    ((this as? JsonObject)?.get(field) as? JsonArray)?.toList()

/** The number field [field] as Long, or null. */
fun JsonElement?.long(field: String): Long? =
    ((this as? JsonObject)?.get(field) as? JsonPrimitive)?.contentOrNull?.toLongOrNull()

/** The number field [field] as Double, or null. */
fun JsonElement?.double(field: String): Double? =
    ((this as? JsonObject)?.get(field) as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()

/** The nested object field [field], or null. */
fun JsonElement?.nested(field: String): JsonElement? =
    (this as? JsonObject)?.get(field)

/** The string value of this primitive element, or null. */
fun JsonElement?.asStringOrNull(): String? = (this as? JsonPrimitive)?.contentOrNull

/** Current wall-clock time in milliseconds since epoch (platform actual). */
expect fun epochMillis(): Long

/** A random UUID string (platform actual; used by id minting). */
expect fun randomUuid(): String


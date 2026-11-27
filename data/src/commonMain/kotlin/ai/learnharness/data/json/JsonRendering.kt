package ai.learnharness.data.json

import ai.learnharness.core.serial.CoreJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Render [this] element as indented JSON. kotlinx.serialization's pretty
 * printer uses four spaces; the desktop app has always written tab-indented
 * files (`JSON.stringify(value, null, "\t")`), and the cross-device transfer
 * helper deliberately matches that shape. Whitespace is not semantic — the
 * reader is the same CoreJson on both sides — but matching it keeps exported
 * files hand-editable and diffable against desktop data.
 */
fun JsonElement.toPrettyJson(indent: String = "\t"): String {
    val sb = StringBuilder()
    write(sb, this, indent, 0)
    return sb.toString()
}

private fun write(sb: StringBuilder, element: JsonElement, indent: String, depth: Int) {
    when (element) {
        is JsonObject -> {
            if (element.isEmpty()) {
                sb.append("{}")
                return
            }
            sb.append("{\n")
            val entries = element.entries.toList()
            for ((index, entry) in entries.withIndex()) {
                sb.append(indent.repeat(depth + 1))
                sb.append(JsonPrimitive(entry.key).toString())
                sb.append(": ")
                write(sb, entry.value, indent, depth + 1)
                if (index < entries.size - 1) sb.append(',')
                sb.append('\n')
            }
            sb.append(indent.repeat(depth)).append('}')
        }

        is JsonArray -> {
            if (element.isEmpty()) {
                sb.append("[]")
                return
            }
            sb.append("[\n")
            for ((index, item) in element.withIndex()) {
                sb.append(indent.repeat(depth + 1))
                write(sb, item, indent, depth + 1)
                if (index < element.size - 1) sb.append(',')
                sb.append('\n')
            }
            sb.append(indent.repeat(depth)).append(']')
        }

        // JsonNull is a JsonPrimitive; its toString() is the JSON literal null.
        is JsonPrimitive -> sb.append(element.toString())
    }
}

/** One compact JSONL line (the reference's `JSON.stringify(record)`). */
fun JsonElement.toJsonLine(): String = toString()

/** A whole JSONL ledger: one compact record per line, trailing newline. */
fun List<JsonElement>.toJsonLines(): String =
    if (isEmpty()) "" else joinToString("\n") { it.toJsonLine() } + "\n"

/** Every non-empty line parsed as JSON; corrupt lines are skipped. */
fun parseJsonLines(text: String): List<JsonElement> = text.split('\n').mapNotNull { line ->
    val trimmed = line.trim()
    if (trimmed.isEmpty()) null else runCatching { CoreJson.json.parseToJsonElement(trimmed) }.getOrNull()
}

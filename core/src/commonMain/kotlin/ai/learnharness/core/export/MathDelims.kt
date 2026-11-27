package ai.learnharness.core.export

/**
 * Shared Markdown/TeX boundaries for legacy delimiter compatibility and
 * display-only tool-content recovery. Port of src/core/math-delims.ts.
 * Source arguments are never rewritten.
 */

private fun escaped(text: String, index: Int): Boolean {
    var i = index
    var n = 0
    while (i > 0 && text[--i] == '\\') n++
    return n % 2 == 1
}

/** Preserve the legacy list-continuation policy: indented display math
 * degrades to inline rather than disrupting list structure. */
private fun indented(text: String, index: Int): Boolean {
    val prefix = text.substring(text.lastIndexOf('\n', index - 1) + 1, index)
    return prefix.isNotEmpty() && Regex("^[ \\t]+$").matches(prefix)
}

private fun blockPosition(text: String, index: Int): Boolean {
    return Regex("^[ \\t]*$").matches(text.substring(text.lastIndexOf('\n', index - 1) + 1, index))
}

/** Replace an intended literal dollar with equivalent dollar-free TeX before
 * tokenization. Code, prose, unbalanced spans and display dollars stay raw. */
private fun replaceEscapedDollars(content: String): String {
    val out = StringBuilder()
    var i = 0
    while (i < content.length) {
        if (content[i] == '\\' && i + 1 < content.length && content[i + 1] == '$' && !escaped(content, i)) {
            out.append("\\text{\\textdollar}")
            i++
        } else {
            out.append(content[i])
        }
        i++
    }
    return out.toString()
}

/** Read old \(...\)/\[...\] syntax without touching literal content or
 * reparsing native math as Markdown. Dollar authoring remains native. */
fun transformMathDelimiters(markdown: String): String {
    var offset = 0
    return readContentSpans(markdown).joinToString("") { span ->
        val start = offset
        offset += span.raw.length
        if (span !is ContentSpan.Math) return@joinToString span.raw
        if (span.open == "$") return@joinToString "$" + replaceEscapedDollars(span.body) + span.close
        if (span.open != "\\(" && span.open != "\\[") return@joinToString span.raw
        val body = span.body.trim()
        if (body.isEmpty()) return@joinToString span.raw
        if (span.open == "\\(") return@joinToString "$$$body$$"
        if (indented(markdown, start)) return@joinToString "$$${body.replace(Regex("\\s*\\n\\s*"), " ")}$$"
        val before = if (blockPosition(markdown, start)) "" else "\n\n"
        val end = start + span.raw.length
        val after = if (end == markdown.length || markdown[end] == '\n') "" else "\n\n"
        before + "$$\n" + body + "\n$$" + after
    }
}

private val DEBRIS: Map<Char, String> = mapOf(
    '\b' to "\\b",
    '\t' to "\\t",
    '\u000b' to "\\v",
    '\u000c' to "\\f",
    '\r' to "\\r",
)

/** Recover JSON-swallowed command prefixes only in recognized math, never in
 * code or genuine TeX comments. Restore all debris in one pass. */
fun restoreMathEscapes(text: String): String {
    if (!Regex("[\\u0008\\t\\n\\u000b\\u000c\\r]").containsMatchIn(text)) return text
    return mapMathContent(text) { body, display ->
        outsideTexComments(body) { part ->
            val restored = Regex("[\\u0008\\t\\u000b\\u000c\\r]").replace(part) { m ->
                val char = part[m.range.first]
                if (char == '\r' && m.range.first + 1 < part.length && part[m.range.first + 1] == '\n') return@replace char.toString()
                val suffix = Regex("^[A-Za-z]+").find(part.substring(m.range.first + 1))?.value
                val debris = DEBRIS[char]!!
                if (suffix != null && TexEngine.knownTexCommand(debris.drop(1) + suffix)) debris else char.toString()
            }
            if (display) {
                restored
            } else {
                Regex("\\n([A-Za-z]+)").replace(restored) { m ->
                    val suffix = m.groupValues[1]
                    if (TexEngine.knownTexCommand("n" + suffix)) "\\n" + suffix else m.value
                }
            }
        }
    }
}

private val COMMAND_SYMBOL = Regex("[,;:!|{}%]")

/** Decode prefixes and row separators according to ORIGINAL TeX context. */
private fun recoverCommandRuns(inner: String, display: Boolean): String {
    val ranges = texRanges(inner)
    val recovered = Regex("\\\\+").replace(inner) { m ->
        val run = m.value
        val offset = m.range.first
        val contexts = ranges.filter { offset >= it.start && offset < it.end }
        if (contexts.any { it.kind == "row" || it.kind == "comment" } || run.length % 2 != 0) return@replace run
        val next = if (offset + run.length < inner.length) inner[offset + run.length] else null
        val encoded = contexts.lastOrNull { it.kind == "encoded" }
        val word = Regex("^[A-Za-z]+").find(inner.substring(offset + run.length))?.value
        if (encoded != null) {
            val factor = encoded.factor!!
            val rows = run.length % (2 * factor) == 0
            val command = if (word != null) TexEngine.knownTexCommand(word) else (next != null && COMMAND_SYMBOL.matches(next.toString()))
            return@replace if (run.length % factor == 0 && (rows || command)) "\\".repeat(run.length / factor) else run
        }
        if (next != null && next == '%') return@replace if (numericPercentEscape(inner, offset + run.length)) "\\" else run
        if (word != null) return@replace if (word.length > 1 && TexEngine.knownTexCommand(word)) "\\" else run
        return@replace if (next != null && COMMAND_SYMBOL.matches(next.toString())) "\\" else run
    }
    // Structural evidence is primary; never turn parseable source into a
    // parse failure through partial command recovery.
    if (recovered != inner && !TexEngine.canParseTex(recovered, display) && TexEngine.canParseTex(inner, display)) return inner
    return recovered
}

fun healOverescapedCommands(text: String): String {
    return if (text.contains("\\\\")) mapMathContent(text) { body, display -> recoverCommandRuns(body, display) } else text
}

/** Presentation-only, language-independent recovery. Shape parsing, saved
 * identities, grading and model history must use the unprojected source. */
fun repairMathForDisplay(text: String): String {
    return healOverescapedCommands(restoreMathEscapes(recoverDocumentLayout(text)))
}

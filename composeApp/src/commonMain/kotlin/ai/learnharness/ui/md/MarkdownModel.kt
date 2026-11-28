package ai.learnharness.ui.md

import ai.learnharness.core.export.transformMathDelimiters

/**
 * A small CommonMark subset, parsed into a flat block list with inline spans.
 *
 * Why hand-rolled: the transcript must render on Android without a WebView and
 * without a 300 kB parser dependency; lessons use a bounded subset (headings,
 * lists, quotes, fenced code, tables, rules, emphasis, inline code, links,
 * `$…$` math). Every rule here is pinned by `MarkdownParseTest`, so extending
 * the subset is a test-first change.
 *
 * Pure Kotlin: no Compose imports — this file runs in plain JVM unit tests.
 */

enum class MdAlign { LEFT, CENTER, RIGHT }

sealed interface MdBlock {
    data class Heading(val level: Int, val inlines: List<MdSpan>) : MdBlock
    data class Paragraph(val inlines: List<MdSpan>) : MdBlock
    data class Code(val info: String, val source: String) : MdBlock
    data class Quote(val blocks: List<MdBlock>) : MdBlock
    data class ListBlock(val ordered: Boolean, val start: Int, val items: List<MdItem>) : MdBlock
    data class Table(
        val header: List<List<MdSpan>>,
        val rows: List<List<List<MdSpan>>>,
        val align: List<MdAlign>,
    ) : MdBlock
    data object Rule : MdBlock
    data class Math(val tex: String) : MdBlock
    data class Image(val alt: String, val src: String) : MdBlock
}

data class MdItem(
    /** 0 = top level; each two spaces of indent adds one. */
    val level: Int,
    val number: Int?,
    val inlines: List<MdSpan>,
)

sealed interface MdSpan {
    data class Text(val text: String) : MdSpan
    data class Bold(val children: List<MdSpan>) : MdSpan
    data class Italic(val children: List<MdSpan>) : MdSpan
    data class Strike(val children: List<MdSpan>) : MdSpan
    data class Code(val text: String) : MdSpan
    data class Link(val children: List<MdSpan>, val url: String) : MdSpan
    data class Math(val tex: String) : MdSpan
}

private val HEADING = Regex("^(#{1,6})\\s+(.*?)\\s*#*$")
private val RULE = Regex("^ {0,3}([-*_])(?:\\s*\\1){2,}\\s*$")
private val LIST_ITEM = Regex("^(\\s*)([-*+]|(\\d{1,9})[.)])\\s+(.*)$")
private val IMAGE_LINE = Regex("^!\\[([^\\]]*)]\\(\\s*([^)\\s]+)(?:\\s+\"[^\"]*\")?\\s*\\)\\s*$")
private val TABLE_DIVIDER = Regex("^\\s*\\|?\\s*:?-{2,}:?\\s*(\\|\\s*:?-{2,}:?\\s*)*\\|?\\s*$")

/** Parse a markdown document into blocks. Legacy `\\(…\\)` math is normalised first. */
fun parseMarkdown(source: String): List<MdBlock> {
    if (source.isBlank()) return emptyList()
    val normalized = transformMathDelimiters(
        source.replace("\r\n", "\n").replace('\r', '\n').replace("\t", "    "),
    )
    return parseBlocks(normalized.split('\n'))
}

private fun parseBlocks(lines: List<String>): List<MdBlock> {
    val out = mutableListOf<MdBlock>()
    val paragraph = StringBuilder()
    var i = 0

    fun flushParagraph() {
        val text = paragraph.toString().trim()
        paragraph.clear()
        if (text.isNotEmpty()) out += MdBlock.Paragraph(parseInline(text))
    }

    while (i < lines.size) {
        val line = lines[i]
        val trimmed = line.trim()

        when {
            trimmed.isEmpty() -> {
                flushParagraph()
                i++
            }

            fenceMarker(trimmed) != null -> {
                flushParagraph()
                val fence = fenceMarker(trimmed)!!
                val info = trimmed.drop(fence.length).trim()
                val body = StringBuilder()
                i++
                while (i < lines.size) {
                    val candidate = lines[i].trim()
                    if (candidate.startsWith(fence) && candidate.drop(fence.length).isBlank()) {
                        i++
                        break
                    }
                    body.append(lines[i]).append('\n')
                    i++
                }
                out += MdBlock.Code(info = info, source = body.toString().trimEnd('\n'))
            }

            RULE.matches(trimmed) -> {
                flushParagraph()
                out += MdBlock.Rule
                i++
            }

            HEADING.matchEntire(trimmed) != null -> {
                flushParagraph()
                val match = HEADING.matchEntire(trimmed)!!
                out += MdBlock.Heading(match.groupValues[1].length, parseInline(match.groupValues[2]))
                i++
            }

            trimmed.startsWith("$$") -> {
                flushParagraph()
                if (trimmed.length > 4 && trimmed.endsWith("$$")) {
                    out += MdBlock.Math(trimmed.removeSurrounding("$$").trim())
                    i++
                } else {
                    val body = StringBuilder(trimmed.removePrefix("$$"))
                    i++
                    while (i < lines.size && !lines[i].trim().startsWith("$$")) {
                        body.append('\n').append(lines[i])
                        i++
                    }
                    if (i < lines.size) i++
                    out += MdBlock.Math(body.toString().trim())
                }
            }

            trimmed.startsWith(">") -> {
                flushParagraph()
                val body = StringBuilder()
                while (i < lines.size && (lines[i].trim().startsWith(">") || lines[i].trim().isEmpty())) {
                    val quoted = lines[i].trim()
                    if (quoted.isEmpty()) break
                    body.append(quoted.removePrefix(">").removePrefix(" ")).append('\n')
                    i++
                }
                out += MdBlock.Quote(parseBlocks(body.toString().trimEnd('\n').split('\n')))
            }

            isTableStart(lines, i) -> {
                flushParagraph()
                val header = splitRow(lines[i])
                val align = alignments(lines[i + 1], header.size)
                i += 2
                val rows = mutableListOf<List<List<MdSpan>>>()
                while (i < lines.size && lines[i].contains('|') && lines[i].trim().isNotEmpty()) {
                    val cells = splitRow(lines[i])
                    if (cells.size == header.size) rows += cells.map(::parseInline)
                    i++
                }
                out += MdBlock.Table(header.map(::parseInline), rows, align)
            }

            LIST_ITEM.matches(line) -> {
                flushParagraph()
                val items = mutableListOf<MdItem>()
                var ordered = false
                var start = 1
                while (i < lines.size) {
                    val match = LIST_ITEM.matchEntire(lines[i]) ?: break
                    val indent = match.groupValues[1].length
                    val marker = match.groupValues[2]
                    val number = match.groupValues[3].toIntOrNull()
                    ordered = number != null
                    if (items.isEmpty() && number != null) start = number
                    val content = StringBuilder(match.groupValues[4])
                    i++
                    // Continuation lines (indented, not a new item) belong to this item.
                    while (i < lines.size) {
                        val next = lines[i]
                        if (next.isBlank() || LIST_ITEM.matches(next)) break
                        if (!next.startsWith(" ")) break
                        content.append(' ').append(next.trim())
                        i++
                    }
                    items += MdItem(level = indent / 2, number = number, inlines = parseInline(content.toString()))
                }
                out += MdBlock.ListBlock(ordered = ordered, start = start, items = items)
            }

            IMAGE_LINE.matches(trimmed) -> {
                flushParagraph()
                val match = IMAGE_LINE.matchEntire(trimmed)!!
                out += MdBlock.Image(alt = match.groupValues[1], src = match.groupValues[2])
                i++
            }

            else -> {
                if (paragraph.isNotEmpty()) paragraph.append('\n')
                paragraph.append(trimmed)
                i++
            }
        }
    }
    flushParagraph()
    return out
}

private fun fenceMarker(trimmed: String): String? = when {
    trimmed.startsWith("```") -> "```"
    trimmed.startsWith("~~~") -> "~~~"
    else -> null
}

private fun isTableStart(lines: List<String>, index: Int): Boolean {
    if (index + 1 >= lines.size) return false
    val head = lines[index]
    if (!head.contains('|') || head.trim().isEmpty()) return false
    return TABLE_DIVIDER.matches(lines[index + 1].trim())
}

/** Split a table row on unescaped pipes; edge pipes are not cells. */
private fun splitRow(line: String): List<String> {
    val cells = mutableListOf<String>()
    val current = StringBuilder()
    var escaped = false
    for (ch in line.trim()) {
        when {
            escaped -> {
                current.append(ch)
                escaped = false
            }
            ch == '\\' -> {
                current.append(ch)
                escaped = true
            }
            ch == '|' -> {
                cells += current.toString().trim()
                current.clear()
            }
            else -> current.append(ch)
        }
    }
    cells += current.toString().trim()
    val cleaned = cells.toMutableList()
    if (cleaned.firstOrNull().isNullOrEmpty()) cleaned.removeAt(0)
    if (cleaned.lastOrNull().isNullOrEmpty()) cleaned.removeAt(cleaned.lastIndex)
    return cleaned
}

private fun alignments(divider: String, columns: Int): List<MdAlign> {
    val raw = splitRow(divider)
    return (0 until columns).map { index ->
        val cell = raw.getOrNull(index)?.trim().orEmpty()
        when {
            cell.startsWith(":") && cell.endsWith(":") -> MdAlign.CENTER
            cell.endsWith(":") -> MdAlign.RIGHT
            else -> MdAlign.LEFT
        }
    }
}

private fun isEscapable(ch: Char): Boolean = ch in "\\`*_{}[]()#+-.!>|~$"

private fun isWordChar(ch: Char): Boolean = ch.isLetterOrDigit()

/** Parse inline markdown into spans. Recursive for emphasis nesting. */
fun parseInline(text: String): List<MdSpan> {
    val out = mutableListOf<MdSpan>()
    val literal = StringBuilder()
    var i = 0

    fun flushLiteral() {
        if (literal.isNotEmpty()) {
            out += MdSpan.Text(literal.toString())
            literal.clear()
        }
    }

    while (i < text.length) {
        val ch = text[i]

        when {
            ch == '\\' && i + 1 < text.length && isEscapable(text[i + 1]) -> {
                literal.append(text[i + 1])
                i += 2
            }

            ch == '`' -> {
                val run = text.countRun(i, '`')
                val close = text.indexOfRun(i + run, '`', run)
                if (close < 0) {
                    literal.append("`".repeat(run))
                    i += run
                } else {
                    var content = text.substring(i + run, close)
                    if (content.length > 2 && content.startsWith(" ") && content.endsWith(" ")) {
                        content = content.substring(1, content.length - 1)
                    }
                    flushLiteral()
                    out += MdSpan.Code(content)
                    i = close + run
                }
            }

            ch == '$' -> {
                val close = text.indexOfDollar(i + 1)
                if (close < 0) {
                    literal.append(ch)
                    i++
                } else {
                    val body = text.substring(i + 1, close)
                    if (body.isBlank()) {
                        literal.append(ch)
                        i++
                    } else {
                        flushLiteral()
                        out += MdSpan.Math(body.trim())
                        i = close + 1
                    }
                }
            }

            ch == '!' && i + 1 < text.length && text[i + 1] == '[' -> {
                val link = matchLink(text, i + 1)
                if (link == null) {
                    literal.append(ch)
                    i++
                } else {
                    // Inline images keep their alt text; block images are handled
                    // by the block parser.
                    flushLiteral()
                    out += MdSpan.Text(if (link.label.isBlank()) "" else link.label)
                    i = link.end
                }
            }

            ch == '[' -> {
                val link = matchLink(text, i)
                if (link == null) {
                    literal.append(ch)
                    i++
                } else {
                    flushLiteral()
                    out += MdSpan.Link(parseInline(link.label), link.url)
                    i = link.end
                }
            }

            ch == '*' && i + 1 < text.length && text[i + 1] == '*' -> {
                val close = text.indexOf("**", i + 2)
                if (close <= i + 2) {
                    literal.append("**")
                    i += 2
                } else {
                    flushLiteral()
                    out += MdSpan.Bold(parseInline(text.substring(i + 2, close)))
                    i = close + 2
                }
            }

            ch == '_' && i + 1 < text.length && text[i + 1] == '_' -> {
                val close = text.indexOf("__", i + 2)
                if (close <= i + 2) {
                    literal.append("__")
                    i += 2
                } else {
                    flushLiteral()
                    out += MdSpan.Bold(parseInline(text.substring(i + 2, close)))
                    i = close + 2
                }
            }

            ch == '~' && i + 1 < text.length && text[i + 1] == '~' -> {
                val close = text.indexOf("~~", i + 2)
                if (close <= i + 2) {
                    literal.append("~~")
                    i += 2
                } else {
                    flushLiteral()
                    out += MdSpan.Strike(parseInline(text.substring(i + 2, close)))
                    i = close + 2
                }
            }

            (ch == '*' || ch == '_') -> {
                val close = text.findClosingEmphasis(i + 1, ch)
                if (close < 0) {
                    literal.append(ch)
                    i++
                } else {
                    flushLiteral()
                    out += MdSpan.Italic(parseInline(text.substring(i + 1, close)))
                    i = close + 1
                }
            }

            else -> {
                literal.append(ch)
                i++
            }
        }
    }
    flushLiteral()
    return mergeText(out)
}

private data class LinkMatch(val label: String, val url: String, val end: Int)

private fun matchLink(text: String, openBracket: Int): LinkMatch? {
    val closeBracket = text.indexOf(']', openBracket + 1)
    if (closeBracket < 0 || closeBracket + 1 >= text.length || text[closeBracket + 1] != '(') return null
    val closeParen = text.indexOf(')', closeBracket + 2)
    if (closeParen < 0) return null
    val url = text.substring(closeBracket + 2, closeParen).trim().substringBefore(' ')
    val label = text.substring(openBracket + 1, closeBracket)
    return LinkMatch(label, url, closeParen + 1)
}

private fun CharSequence.countRun(start: Int, ch: Char): Int {
    var i = start
    while (i < length && this[i] == ch) i++
    return i - start
}

private fun CharSequence.indexOfRun(start: Int, ch: Char, count: Int): Int {
    var i = start
    while (i + count <= length) {
        var matched = 0
        while (matched < count && this[i + matched] == ch) matched++
        if (matched == count) return i
        i++
    }
    return -1
}

private fun CharSequence.indexOfDollar(start: Int): Int {
    var i = start
    while (i < length) {
        if (this[i] == '$' && (i == 0 || this[i - 1] != '\\')) return i
        i++
    }
    return -1
}

private fun CharSequence.findClosingEmphasis(start: Int, ch: Char): Int {
    var i = start
    while (i < length) {
        if (this[i] == ch && this[i - 1] != ' ' && (i + 1 >= length || this[i + 1] != ch)) {
            // `_` inside a word is not emphasis (snake_case stays literal).
            if (ch == '_' && i > 0 && isWordChar(this[i - 1]) && i + 1 < length && isWordChar(this[i + 1])) {
                i++
                continue
            }
            return i
        }
        i++
    }
    return -1
}

/** Coalesce adjacent Text spans so the renderer builds fewer style runs. */
private fun mergeText(spans: List<MdSpan>): List<MdSpan> {
    val out = mutableListOf<MdSpan>()
    for (span in spans) {
        val last = out.lastOrNull()
        if (span is MdSpan.Text && last is MdSpan.Text) {
            out[out.lastIndex] = MdSpan.Text(last.text + span.text)
        } else if (span is MdSpan.Text && span.text.isEmpty()) {
            // drop empties
        } else {
            out += span
        }
    }
    return out
}

/** Plain text of an inline span list — used by accessibility labels and copy. */
fun plainText(spans: List<MdSpan>): String = buildString {
    fun walk(list: List<MdSpan>) {
        for (span in list) {
            when (span) {
                is MdSpan.Text -> append(span.text)
                is MdSpan.Bold -> walk(span.children)
                is MdSpan.Italic -> walk(span.children)
                is MdSpan.Strike -> walk(span.children)
                is MdSpan.Code -> append(span.text)
                is MdSpan.Link -> walk(span.children)
                is MdSpan.Math -> append(texToReadable(span.tex))
            }
        }
    }
    walk(spans)
}

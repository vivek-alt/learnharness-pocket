package ai.learnharness.core.export

/**
 * Source-preserving boundaries for tool-authored Markdown. Port of
 * src/core/content-reader.ts. Recovery never mutates input or reserializes
 * Markdown. Native literals are protected; standalone extra-encoded fences
 * have one explicit display-only recovery.
 *
 * RECONCILE: the reference uses `mdast-util-from-markdown` + `mdast-util-math`
 * + `micromark-extension-math` for literal-range detection and `katex` for TeX
 * validation. CommonMain has no equivalent, so:
 *   - `literalRanges` uses a conservative fenced-code + inline-code scanner
 *     (VERIFY: replace with a CommonMark parser if exact parity is needed).
 *   - `TexEngine` is the katex seam (VERIFY: wire a real TeX validator, or
 *     accept the curated command set).
 * These modules are DISPLAY-ONLY recovery; the agent loop, extraction, and
 * grading never depend on them.
 */

sealed interface ContentSpan {
    /** The exact source slice this span covers (all span kinds). */
    val raw: String

    data class Prose(override val raw: String) : ContentSpan
    data class Code(override val raw: String, val escapedFence: Boolean = false) : ContentSpan
    data class Math(
        override val raw: String,
        val open: String,
        val body: String,
        val close: String,
        val display: Boolean,
    ) : ContentSpan
}

private val BLANK_LINE = Regex("^\\r?\\n[ \\t]*\\r?\\n")

private fun escaped(text: String, index: Int): Boolean {
    var i = index
    var n = 0
    while (i > 0 && text[--i] == '\\') n++
    return n % 2 == 1
}

private fun runLength(text: String, index: Int, char: Char): Int {
    var n = 0
    while (index + n < text.length && text[index + n] == char) n++
    return n
}

private data class LiteralRange(val start: Int, val end: Int, val escapedFence: Boolean = false)

/**
 * Conservative markdown literal scan (fenced code + inline code). The
 * reference derives these from the actual CommonMark AST; this scanner is
 * source-preserving and covers the common cases.
 */
private fun literalRanges(text: String): List<LiteralRange> {
    val ranges = mutableListOf<LiteralRange>()
    val fenceOpen = Regex("^[ ]{0,3}(`{3,}|~{3,})")
    val fenceClose = Regex("^[ ]{0,3}(`{3,}|~{3,})[ \\t]*$")
    var opening: Pair<Int, String>? = null
    var lineStart = 0
    while (lineStart <= text.length) {
        val newline = text.indexOf('\n', lineStart)
        val lineEnd = if (newline < 0) text.length else newline
        val line = text.substring(lineStart, lineEnd)
        val openingMatch = fenceOpen.find(line)
        if (opening == null) {
            if (openingMatch != null) {
                val fence = openingMatch.groupValues[1]
                val info = line.substring(openingMatch.range.last + 1)
                if (!(fence[0] == '`' && info.contains('`'))) {
                    opening = lineStart to fence
                }
            }
        } else {
            val close = fenceClose.find(line)?.groupValues?.get(1)
            if (close != null && close[0] == opening.second[0] && close.length >= opening.second.length) {
                ranges.add(LiteralRange(opening.first, lineEnd, escapedFence = false))
                opening = null
            }
        }
        if (newline < 0) break
        lineStart = newline + 1
    }
    opening?.let { ranges.add(LiteralRange(it.first, text.length, escapedFence = false)) }

    // Inline code spans (outside fenced ranges).
    fun inFence(index: Int): Boolean = ranges.any { index >= it.start && index < it.end }
    var i = 0
    while (i < text.length) {
        if (text[i] == '`' && !escaped(text, i) && !inFence(i)) {
            val size = runLength(text, i, '`')
            var j = i + size
            var found = -1
            while (j < text.length) {
                if (text[j] == '`' && !escaped(text, j)) {
                    val n = runLength(text, j, '`')
                    if (n == size) { found = j; break }
                    j += n
                } else {
                    // inline code does not cross a blank line
                    if (text[j] == '\n' && j + 1 < text.length && text[j + 1] == '\n') break
                    j++
                }
            }
            if (found >= 0) {
                ranges.add(LiteralRange(i, found + size))
                i = found + size
                continue
            }
        }
        i++
    }
    return ranges.sortedBy { it.start }
}

/** Mirrors the app's native dollar-run and legacy-delimiter conventions,
 * with code and blank paragraphs as inline boundaries. */
fun readContentSpans(text: String): List<ContentSpan> {
    val spans = mutableListOf<ContentSpan>()
    val literals = literalRanges(text)
    var literal = 0
    var i = 0
    var plain = 0

    fun opaque(range: LiteralRange) {
        if (plain < i) spans.add(ContentSpan.Prose(text.substring(plain, i)))
        spans.add(ContentSpan.Code(text.substring(i, range.end), escapedFence = range.escapedFence))
        i = range.end
        plain = range.end
    }

    while (i < text.length) {
        while (literal < literals.size && literals[literal].end <= i) literal++
        val barrier = literals.getOrNull(literal)?.start ?: Int.MAX_VALUE
        if (i >= barrier) {
            opaque(literals[literal])
            continue
        }
        var open = ""
        var close = ""
        var display = false
        var after = -1
        var at = -1
        if (text[i] == '\\' && !escaped(text, i) && (i + 1 < text.length) && (text[i + 1] == '(' || text[i + 1] == '[')) {
            open = text.substring(i, i + 2)
            close = if (open == "\\(") "\\)" else "\\]"
            display = open == "\\["
            var j = i + 2
            while (j < text.length - 1) {
                if (j >= barrier || (!display && BLANK_LINE.containsMatchIn(text.substring(j)))) break
                if (text.startsWith(close, j) && !escaped(text, j)) {
                    at = j
                    after = j + 2
                    break
                }
                j++
            }
        } else if (text[i] == '$' && !escaped(text, i)) {
            val size = runLength(text, i, '$')
            open = "$".repeat(size)
            val eol = text.indexOf('\n', i + size)
            val lineStart = text.lastIndexOf('\n', i - 1) + 1
            val before = text.substring(lineStart, i)
            display = size >= 2 && Regex("^[ \\t]{0,3}$").matches(before) &&
                !text.substring(i + size, if (eol < 0) text.length else eol).contains('$')
            if (display) {
                var start = eol
                while (start >= 0 && start < text.length) {
                    start++
                    val next = text.indexOf('\n', start)
                    val line = text.substring(start, if (next < 0) text.length else next)
                    val match = Regex("^([ \\t]{0,3})(\\$+)[ \\t]*\\r?$").find(line)
                    if (match != null && match.groupValues[2].length >= size) {
                        at = start + match.groupValues[1].length
                        close = match.groupValues[2]
                        after = at + close.length
                        break
                    }
                    start = next
                }
            } else {
                var j = i + size
                while (j < text.length) {
                    if (j >= barrier || BLANK_LINE.containsMatchIn(text.substring(j))) break
                    if (text[j] == '$' && !escaped(text, j)) {
                        val n = runLength(text, j, '$')
                        if (n == size) {
                            at = j
                            close = open
                            after = j + n
                            break
                        }
                        j += n
                    } else {
                        j++
                    }
                }
            }
        }
        if (at >= 0) {
            if (plain < i) spans.add(ContentSpan.Prose(text.substring(plain, i)))
            spans.add(
                ContentSpan.Math(
                    raw = text.substring(i, after),
                    open = open,
                    body = text.substring(i + open.length, at),
                    close = close,
                    display = display,
                ),
            )
            i = after
            plain = after
        } else {
            i += if (open.isNotEmpty()) open.length else 1
        }
    }
    if (plain < text.length) spans.add(ContentSpan.Prose(text.substring(plain)))
    return spans
}

fun mapMathContent(text: String, transform: (body: String, display: Boolean) -> String): String =
    readContentSpans(text).joinToString("") { span ->
        when (span) {
            is ContentSpan.Math -> span.open + transform(span.body, span.display) + span.close
            is ContentSpan.Prose -> span.raw
            is ContentSpan.Code -> span.raw
        }
    }

/** The katex seam (display-only validation). */
object TexEngine {
    /** VERIFY: curated command set replaces katex's `\newcommand` probe. */
    private val KNOWN = setOf(
        "nabla", "frac", "sqrt", "sum", "int", "oint", "prod", "lim", "infty", "partial",
        "alpha", "beta", "gamma", "delta", "epsilon", "varepsilon", "zeta", "eta", "theta",
        "iota", "kappa", "lambda", "mu", "nu", "xi", "pi", "rho", "sigma", "tau", "upsilon",
        "phi", "varphi", "chi", "psi", "omega", "Gamma", "Delta", "Theta", "Lambda", "Pi",
        "Sigma", "Phi", "Psi", "Omega",
        "in", "notin", "subset", "supset", "subseteq", "supseteq", "cup", "cap", "setminus",
        "forall", "exists", "neg", "land", "lor", "implies", "iff", "to", "rightarrow",
        "leftarrow", "leftrightarrow", "Rightarrow", "Leftarrow", "Leftrightarrow",
        "cdot", "times", "div", "pm", "mp", "le", "leq", "ge", "geq", "ne", "neq",
        "approx", "equiv", "sim", "simeq", "propto", "cong", "ll", "gg",
        "mathbf", "mathrm", "mathit", "mathsf", "mathtt", "mathcal", "mathbb", "mathfrak",
        "text", "textbf", "textit", "textrm", "operatorname",
        "left", "right", "middle", "begin", "end", "quad", "qquad", "hspace", "vspace",
        "hat", "bar", "vec", "dot", "ddot", "tilde", "overline", "underline", "widehat",
        "binom", "choose", "ldots", "cdots", "vdots", "ddots", "dots",
        "langle", "rangle", "lfloor", "rfloor", "lceil", "rceil", "mid", "parallel", "perp",
        "angle", "triangle", "circ", "bullet", "star", "ast", "oplus", "otimes", "odot",
        "textdollar", "substack", "overbrace", "underbrace", "stackrel", "overset", "underset",
    )

    fun knownTexCommand(name: String): Boolean {
        if (!Regex("^[A-Za-z]+$").matches(name)) return false
        return name in KNOWN
    }

    /** VERIFY: a conservative heuristic (balanced braces/brackets). */
    fun canParseTex(body: String, display: Boolean): Boolean {
        var braces = 0
        var brackets = 0
        for (ch in body) {
            when (ch) {
                '{' -> braces++
                '}' -> { braces--; if (braces < 0) return false }
                '[' -> brackets++
                ']' -> { brackets--; if (brackets < 0) return false }
            }
        }
        return braces == 0 && brackets == 0
    }
}

fun numericPercentEscape(inner: String, percent: Int): Boolean {
    var start = percent
    while (start > 0 && inner[start - 1] == '\\') start--
    if (percent - start < 2 || (percent - start) % 2 != 0 || !Regex("\\d[ \\t]*$").containsMatchIn(inner.substring(0, start))) return false
    val tail = inner.substring(percent + 1)
    if (Regex("^[\\s.)\\]}]*$").matches(tail)) return true
    return !Regex("[\\r\\n]").containsMatchIn(tail) && !Regex("^[ \\t]*[A-Za-z]").containsMatchIn(tail)
}

data class TexRange(
    val start: Int,
    val end: Int,
    val kind: String, // "row" | "encoded" | "comment"
    val factor: Int? = null,
)

/** TeX boundaries shared by document decoding and command recovery. */
fun texRanges(inner: String): List<TexRange> {
    val ranges = mutableListOf<TexRange>()
    val stack = ArrayDeque<Triple<String, Int, Int>>() // name, start, factor
    var i = 0
    while (i < inner.length) {
        if (inner[i] == '%' && !escaped(inner, i)) {
            var start = i
            while (start > 0 && inner[start - 1] == '\\') start--
            val factor = stack.lastOrNull()?.third
                ?: ranges.lastOrNull { it.kind == "encoded" && i >= it.start && i < it.end }?.factor
            val encodedLiteral = factor != null && factor > 1 && (i - start) % factor == 0 && ((i - start) / factor) % 2 == 1
            val native = stack.any { it.third == 1 } || ranges.any { it.kind == "row" && i >= it.start && i < it.end }
            if (encodedLiteral || (!native && numericPercentEscape(inner, i))) { i++; continue }
            val newline = inner.indexOf('\n', i)
            val end = if (newline < 0) inner.length else newline + 1
            ranges.add(TexRange(i, end, "comment"))
            i = end
            continue
        }
        if (inner[i] != '\\') { i++; continue }
        var end = i + 1
        while (end < inner.length && inner[end] == '\\') end++
        val count = end - i
        val marker = Regex("^(begin|end)\\s*\\{([^{}]+)\\}").find(inner.substring(end))
        if (marker != null) {
            val factor = if (count % 2 == 1) 1 else count
            val keyword = marker.groupValues[1]
            val name = marker.groupValues[2]
            if (keyword == "begin") {
                stack.addLast(Triple(name, i, factor))
            } else if (stack.lastOrNull()?.first == name && stack.lastOrNull()?.third == factor) {
                val open = stack.removeLast()
                ranges.add(TexRange(open.second, end + marker.value.length, if (factor == 1) "row" else "encoded", factor))
            }
            i = end + marker.value.length
            continue
        }
        val substack = Regex("^substack\\s*\\{").find(inner.substring(end))
        if (substack != null) {
            var depth = 1
            var j = end + substack.value.length
            while (j < inner.length && depth > 0) {
                if (inner[j] == '%' && !escaped(inner, j)) {
                    val lf = inner.indexOf('\n', j)
                    j = if (lf < 0) inner.length else lf
                    continue
                }
                if (!escaped(inner, j)) {
                    if (inner[j] == '{') depth++ else if (inner[j] == '}') depth--
                }
                j++
            }
            if (depth == 0) {
                ranges.add(TexRange(i, j, if (count % 2 == 1) "row" else "encoded", if (count % 2 == 1) 1 else count))
            }
        }
        i = end
    }
    return ranges.sortedBy { it.start }
}

fun outsideTexComments(body: String, transform: (String) -> String): String {
    var from = 0
    val out = mutableListOf<String>()
    for (range in texRanges(body).filter { it.kind == "comment" }) {
        out.add(transform(body.substring(from, range.start)))
        out.add(body.substring(range.start, range.end))
        from = range.end
    }
    out.add(transform(body.substring(from)))
    return out.joinToString("")
}

/** Document escapes are not arbitrary string decoding. Complete known TeX
 * words win over the prefix `\\n`; native code is never rewritten. */
fun recoverDocumentLayout(text: String): String {
    val spans = readContentSpans(text)
    val candidates = spans.filter { it !is ContentSpan.Code }.joinToString("\u0000") {
        when (it) {
            is ContentSpan.Prose -> it.raw
            is ContentSpan.Math -> it.raw
            is ContentSpan.Code -> ""
        }
    }
    val declared = mutableSetOf<String>()
    Regex("\\\\(?:newcommand|renewcommand|providecommand)\\*?\\s*(?:\\{\\s*)?\\\\(n[A-Za-z]+)").findAll(candidates)
        .forEach { declared.add(it.groupValues[1]) }
    Regex("\\\\(?:def|gdef|edef)\\s*\\\\(n[A-Za-z]+)").findAll(candidates)
        .forEach { declared.add(it.groupValues[1]) }
    fun knownN(name: String) = name in declared || TexEngine.knownTexCommand(name)
    val tokens = Regex("(\\\\+)(n[A-Za-z]*)").findAll(candidates).toList()
    val evidence = tokens.filter { it.groupValues[1].length % 2 == 1 && !knownN(it.groupValues[2]) }
    val structural = evidence.size >= 2 || candidates.contains("\\n\\n") ||
        (evidence.isNotEmpty() && Regex("(\\\\+)([A-Za-z]+)").findAll(candidates)
            .any { it.groupValues[1].length % 2 == 0 && TexEngine.knownTexCommand(it.groupValues[2]) })
    if (!structural) return text

    fun decode(part: String): String = Regex("(\\\\+)(n[A-Za-z]*)").replace(part) { m ->
        val slashes = m.groupValues[1]
        val name = m.groupValues[2]
        val offset = m.range.first
        if (slashes.length % 2 == 0 || knownN(name)) return@replace m.value
        val word = part.substring(0, offset).split(Regex("\\s")).lastOrNull() ?: ""
        if (Regex("^(?:[A-Za-z]:[\\\\/]|https?://|/)").containsMatchIn(word + m.value)) return@replace m.value
        slashes.dropLast(1) + "\n" + name.drop(1)
    }

    val projected = spans.map { span ->
        span to when (span) {
            is ContentSpan.Math -> outsideTexComments(span.body, ::decode)
            is ContentSpan.Code -> span.raw
            is ContentSpan.Prose -> decode(span.raw)
        }
    }
    val out = StringBuilder()
    for (idx in projected.indices) {
        val (span, body) = projected[idx]
        if (span is ContentSpan.Code && body != span.raw) {
            val lastLine = out.substring(out.lastIndexOf("\n") + 1)
            if (!Regex("^[ \\t]{0,3}$").matches(lastLine)) out.append("\n\n")
            out.append(body)
            val next = projected.getOrNull(idx + 1)
            if (next != null) {
                val nextStart = if (next.first is ContentSpan.Math) (next.first as ContentSpan.Math).open else next.second
                if (!Regex("^[\\r\\n]").containsMatchIn(nextStart)) out.append("\n\n")
            }
            continue
        }
        if (span !is ContentSpan.Math) { out.append(body); continue }
        if (Regex("""^\${'$'}{2,}${'$'}""").matches(span.open) && body != span.body && body.contains("\n")) {
            val lastLine = out.substring(out.lastIndexOf("\n") + 1)
            if (!Regex("^[ \\t]{0,3}$").matches(lastLine)) out.append("\n\n")
            out.append(span.open)
            if (!body.startsWith("\n")) out.append("\n")
            out.append(body)
            if (!body.endsWith("\n")) out.append("\n")
            out.append(span.close)
            val next = projected.getOrNull(idx + 1)
            if (next != null) {
                val nextStart = if (next.first is ContentSpan.Math) (next.first as ContentSpan.Math).open else next.second
                if (!Regex("^[\\r\\n]").containsMatchIn(nextStart)) out.append("\n\n")
            }
        } else {
            out.append(span.open).append(body).append(span.close)
        }
    }
    return out.toString()
}

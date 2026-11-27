package ai.learnharness.core.filepath

/** A lossless projection of plain learner text, not a Markdown parser. Port of
 * src/core/file-paths.ts. */
sealed interface FilePathPart {
    val text: String
    val start: Int
    val end: Int

    data class Text(override val text: String, override val start: Int, override val end: Int) : FilePathPart

    data class PathRef(
        override val text: String,
        val path: String,
        override val start: Int,
        override val end: Int,
    ) : FilePathPart
}

private fun isWindowsDrive(path: String): Boolean =
    path.length >= 3 && path[0].isLetter() && path[1] == ':' && (path[2] == '\\' || path[2] == '/')

private fun isWindowsPath(path: String): Boolean = isWindowsDrive(path) || path.startsWith("\\\\")

private fun isUnc(path: String): Boolean {
    if (!path.startsWith("\\\\")) return false
    val after = path.substring(2)
    val firstSep = after.indexOfFirst { it == '\\' || it == '/' }
    if (firstSep <= 0) return false
    val rest = after.substring(firstSep + 1)
    val secondSep = rest.indexOfFirst { it == '\\' || it == '/' }
    return if (secondSep < 0) rest.isNotEmpty() else rest.substring(0, secondSep).isNotEmpty()
}

private fun hasControlChars(path: String): Boolean = path.any { c ->
    c.code <= 0x1f || (c.code in 0x7f..0x9f) || c == '\u2028' || c == '\u2029'
}

/** No filesystem access or normalization: only rooted syntax is required. */
fun isFilePath(path: String): Boolean {
    if (hasControlChars(path)) return false
    return path.startsWith("/") || path.startsWith("~/") || isWindowsDrive(path) || isUnc(path)
}

/** Wrap a rooted path for storage/transmission as ordinary, lossless text.
 * CommonMark's one-space padding prevents edge backticks joining delimiters. */
fun quoteFilePath(path: String): String {
    if (!isFilePath(path)) throw IllegalArgumentException("Expected a single-line rooted file path")
    var width = 1
    for (match in Regex("`+").findAll(path)) width = maxOf(width, match.value.length + 1)
    val delimiter = "`".repeat(width)
    val padding = if (path.startsWith("`") || path.endsWith("`")) " " else ""
    return "$delimiter$padding$path$padding$delimiter"
}

private data class BacktickRun(val start: Int, val end: Int, val width: Int)

/** Recognize every complete backtick-wrapped rooted path, even beside words. */
fun parseFilePaths(text: String): List<FilePathPart> {
    val runs = Regex("`+").findAll(text).map { m ->
        BacktickRun(start = m.range.first, end = m.range.last + 1, width = m.value.length)
    }.toList()

    val next = mutableMapOf<Int, Int>()
    val closing = mutableMapOf<Int, Int>()
    for (i in runs.indices.reversed()) {
        val width = runs[i].width
        next[width]?.let { match -> closing[i] = match }
        next[width] = i
    }

    val parts = mutableListOf<FilePathPart>()
    var plainStart = 0
    var i = 0
    while (i < runs.size) {
        val closeIndex = closing[i]
        if (closeIndex == null) {
            i++
            continue
        }
        val open = runs[i]
        val close = runs[closeIndex]
        var path = text.substring(open.end, close.start)
        // CommonMark strips exactly one space at each edge.
        if (path.startsWith(" ") && path.endsWith(" ") && path.contains(Regex("[^ ]"))) {
            path = path.substring(1, path.length - 1)
        }
        if (isFilePath(path)) {
            if (plainStart < open.start) {
                parts.add(FilePathPart.Text(text.substring(plainStart, open.start), plainStart, open.start))
            }
            parts.add(
                FilePathPart.PathRef(
                    text = text.substring(open.start, close.end),
                    path = path,
                    start = open.start,
                    end = close.end,
                ),
            )
            plainStart = close.end
        }
        i = closeIndex + 1
    }
    if (plainStart < text.length) {
        parts.add(FilePathPart.Text(text.substring(plainStart), plainStart, text.length))
    }
    return parts
}

/** Directory syntax, not a filesystem probe. */
fun isDirectoryReference(path: String): Boolean =
    path.endsWith("/") || (isWindowsPath(path) && path.endsWith("\\"))

/** Only call for a positively known directory. */
fun directoryReferencePath(path: String): String {
    quoteFilePath(path)
    return if (isDirectoryReference(path)) path else path + (if (isWindowsPath(path)) "\\" else "/")
}

/** Basename for display only; the original full path remains untouched. */
fun filePathLabel(path: String): String {
    val windows = isWindowsPath(path)
    val trimmed = if (windows) path.replace(Regex("[\\\\/]+$"), "") else path.replace(Regex("/+$"), "")
    if (trimmed.isEmpty() ||
        (windows && Regex("^[a-z]:$", RegexOption.IGNORE_CASE).matches(trimmed)) ||
        trimmed == "~"
    ) return path
    val separator = if (windows) Regex("[\\\\/]") else Regex("/")
    return trimmed.split(separator).lastOrNull { it.isNotEmpty() } ?: path
}

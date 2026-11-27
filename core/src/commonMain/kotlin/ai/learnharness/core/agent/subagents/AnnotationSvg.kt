package ai.learnharness.core.agent.subagents

import ai.learnharness.core.contracts.ImageSnapshot

/**
 * Structural annotation protocol, not a claim to prove visibility or mark
 * accuracy. Port of src/agent/subagents/annotation-svg.ts.
 *
 * Annotation rendering keeps strict native input, without ordinary figure
 * repairs.
 *
 * PORT NOTE: the reference parses with linkom (a lenient XML DOM). commonMain
 * has no XML DOM, so [parseSvgDocument] is a small, dependency-free XML reader
 * that preserves LinkeDOM's useful behavior here: qualified tag/attribute names
 * stay verbatim (`xlink:href`, `svg:rect`), document order is source order, and
 * parent links exist for the XLink namespace walk. Malformed documents are
 * rejected through the same "expected a complete SVG document" branch.
 */

/** The placeholder href the model gives the learner's picture. */
const val LEARNER_IMAGE_HREF: String = "learner-image"

private val SVG_ENTITY_OR_DOCTYPE = Regex("<!DOCTYPE|<!ENTITY", RegexOption.IGNORE_CASE)
private val SVG_NAMESPACE = "http://www.w3.org/2000/svg"
private val XLINK_NAMESPACE = "http://www.w3.org/1999/xlink"
private val FRAGMENT_REFERENCE = Regex("^#[A-Za-z_][\\w:.-]*$")
private val URL_REFERENCE = Regex("^url\\(\\s*['\"]?#[A-Za-z_][\\w:.-]*['\"]?\\s*\\)$")
private val URL_FUNCTION = Regex("url\\s*\\(", RegexOption.IGNORE_CASE)
private val ESCAPED_RESOURCE_SYNTAX = Regex("""\\|@import""", RegexOption.IGNORE_CASE)
private val EVENT_HANDLER = Regex("^on", RegexOption.IGNORE_CASE)
private val STATIC_MARK_BLOCKLIST = setOf(
    "script",
    "foreignobject",
    "style",
    "animate",
    "animatemotion",
    "animatetransform",
    "set",
    "discard",
)

fun annotationPlacementProblem(svg: String, width: Int, height: Int): String? {
    if (SVG_ENTITY_OR_DOCTYPE.containsMatchIn(svg)) {
        return "annotation SVGs cannot declare entities or a document type"
    }
    if (svg.contains("<?")) return "annotation SVGs cannot contain processing instructions"
    val document = parseSvgDocument(svg)
    val documentElement = document.root ?: return "expected a complete SVG document"
    if (documentElement.localName != "svg") return "expected a complete SVG document"
    val elements = document.elements
    val images = elements.filter { it.localName == "image" }
    if (images.size != 1) {
        return "the SVG must place the learner's image exactly once with " +
            "<image href=\"$LEARNER_IMAGE_HREF\" …/> (found ${images.size})"
    }
    val image = images[0]
    val hrefs = image.attributes.filter { it.name == "href" || it.name == "xlink:href" }
    if (hrefs.size != 1 || hrefs[0].value != LEARNER_IMAGE_HREF) {
        return "the image must use exactly one href=\"$LEARNER_IMAGE_HREF\""
    }
    if (embedLearnerImage(svg, "image/png", "") == svg) {
        return "use the literal learner-image placeholder in the image href"
    }
    if (toNumber(image.getAttribute("width")) != width.toDouble() ||
        toNumber(image.getAttribute("height")) != height.toDouble()
    ) {
        return "place the image at its natural ${width}×${height} pixel size"
    }
    for (element in elements) {
        // The reader preserves qualified names in localName. Keep the
        // protocol's ordinary SVG spelling instead of trusting namespace
        // identity resolution.
        if (element.localName.contains(":")) return "annotation SVG elements cannot use namespace prefixes"
        if (element.localName.lowercase() in STATIC_MARK_BLOCKLIST) {
            return "annotation SVGs must use static SVG marks and inline styling"
        }
        for (attribute in element.attributes) {
            if (attribute.name == "xmlns" && attribute.value != SVG_NAMESPACE) {
                return "annotation SVGs must use the SVG namespace"
            }
            if (attribute.name.startsWith("xmlns:") &&
                (attribute.name != "xmlns:xlink" || attribute.value != XLINK_NAMESPACE)
            ) {
                return "annotation SVGs cannot declare namespace aliases"
            }
            if (attribute.name.contains(":") &&
                attribute.name !in setOf("xmlns:xlink", "xlink:href", "xml:lang", "xml:space")
            ) {
                return "annotation SVGs cannot use qualified attribute aliases"
            }
            if (attribute.name == "xlink:href") {
                var owner: SvgElement? = element
                while (owner != null && !owner.hasAttribute("xmlns:xlink")) owner = owner.parent
                if (owner?.getAttribute("xmlns:xlink") != XLINK_NAMESPACE) {
                    return "xlink:href requires the standard XLink namespace declaration"
                }
            }
            if (EVENT_HANDLER.containsMatchIn(attribute.name)) {
                return "annotation SVGs cannot contain event handlers"
            }
            if (attribute.name == "xml:base" || ESCAPED_RESOURCE_SYNTAX.containsMatchIn(attribute.value)) {
                return "annotation SVGs cannot change resource bases or use escaped resource syntax"
            }
            if ((attribute.name == "href" || attribute.name == "xlink:href") &&
                element !== image && !FRAGMENT_REFERENCE.matches(attribute.value)
            ) {
                return "annotation SVGs cannot reference other files or URLs"
            }
            if (URL_FUNCTION.containsMatchIn(attribute.value) && !URL_REFERENCE.matches(attribute.value)) {
                return "annotation SVG resources must be local fragment references"
            }
        }
    }
    return null
}

// ─── the minimal XML reader ─────────────────────────────────────────────────

private class SvgAttribute(val name: String, val value: String)

private class SvgElement(
    val localName: String,
    val attributes: List<SvgAttribute>,
    val parent: SvgElement?,
) {
    fun getAttribute(name: String): String? = attributes.firstOrNull { it.name == name }?.value

    fun hasAttribute(name: String): Boolean = attributes.any { it.name == name }
}

private class SvgDocument(val root: SvgElement?, val elements: List<SvgElement>)

/** Find the tag-closing `>` while respecting quoted attribute values. */
private fun findTagEnd(source: String, from: Int): Int? {
    var quote: Char? = null
    var i = from
    while (i < source.length) {
        val c = source[i]
        if (quote != null) {
            if (c == quote) quote = null
        } else if (c == '"' || c == '\'') {
            quote = c
        } else if (c == '>') {
            return i
        }
        i++
    }
    return null
}

private fun parseStartTag(body: String): Pair<String, List<SvgAttribute>> {
    var i = 0
    while (i < body.length && !body[i].isWhitespace() && body[i] != '/' && body[i] != '>') i++
    val name = body.substring(0, i)
    val attributes = mutableListOf<SvgAttribute>()
    while (i < body.length) {
        while (i < body.length && body[i].isWhitespace()) i++
        if (i >= body.length) break
        val nameStart = i
        while (i < body.length && !body[i].isWhitespace() && body[i] != '=' && body[i] != '/' && body[i] != '>') i++
        if (i == nameStart) {
            i++
            continue
        }
        val attributeName = body.substring(nameStart, i)
        while (i < body.length && body[i].isWhitespace()) i++
        var value = ""
        if (i < body.length && body[i] == '=') {
            i++
            while (i < body.length && body[i].isWhitespace()) i++
            if (i < body.length && (body[i] == '"' || body[i] == '\'')) {
                val quote = body[i]
                i++
                val valueStart = i
                while (i < body.length && body[i] != quote) i++
                value = body.substring(valueStart, i)
                if (i < body.length) i++
            } else {
                val valueStart = i
                while (i < body.length && !body[i].isWhitespace() && body[i] != '>') i++
                value = body.substring(valueStart, i)
            }
        }
        attributes.add(SvgAttribute(attributeName, decodeXmlEntities(value)))
    }
    return name to attributes
}

private val XML_ENTITY = Regex("&(#x[0-9A-Fa-f]+|#[0-9]+|amp|lt|gt|quot|apos);")

/** LinkeDOM decodes XML entities in attribute values; mirror that here. */
private fun decodeXmlEntities(value: String): String {
    if (!value.contains('&')) return value
    return XML_ENTITY.replace(value) { match ->
        val body = match.groupValues[1]
        when (body) {
            "amp" -> "&"
            "lt" -> "<"
            "gt" -> ">"
            "quot" -> "\""
            "apos" -> "'"
            else -> {
                val code = if (body.startsWith("#x") || body.startsWith("#X")) {
                    body.substring(2).toIntOrNull(16)
                } else {
                    body.substring(1).toIntOrNull()
                }
                if (code == null) match.value else code.toChar().toString()
            }
        }
    }
}

private fun parseSvgDocument(source: String): SvgDocument {
    val elements = mutableListOf<SvgElement>()
    val roots = mutableListOf<SvgElement>()
    val stack = ArrayDeque<SvgElement>()
    var i = 0
    while (i < source.length) {
        val lt = source.indexOf('<', i)
        if (lt < 0) break
        i = lt
        if (source.startsWith("<!--", i)) {
            val end = source.indexOf("-->", i + 4)
            i = if (end < 0) source.length else end + 3
            continue
        }
        if (source.startsWith("<![CDATA[", i)) {
            val end = source.indexOf("]]>", i + 9)
            i = if (end < 0) source.length else end + 3
            continue
        }
        if (source.startsWith("<?", i)) {
            val end = source.indexOf("?>", i + 2)
            i = if (end < 0) source.length else end + 2
            continue
        }
        if (source.startsWith("<!", i)) {
            val end = findTagEnd(source, i + 2)
            i = if (end == null) source.length else end + 1
            continue
        }
        if (source.startsWith("</", i)) {
            val end = findTagEnd(source, i + 2)
            if (end == null) break
            if (stack.isNotEmpty()) stack.removeLast()
            i = end + 1
            continue
        }
        val end = findTagEnd(source, i + 1) ?: break
        val raw = source.substring(i + 1, end)
        val trimmed = raw.trimEnd()
        val selfClosing = trimmed.endsWith("/")
        val body = if (selfClosing) trimmed.dropLast(1) else raw
        val (name, attributes) = parseStartTag(body)
        if (name.isEmpty()) {
            i = end + 1
            continue
        }
        val element = SvgElement(localName = name, attributes = attributes, parent = stack.lastOrNull())
        elements.add(element)
        if (element.parent == null) roots.add(element)
        if (!selfClosing) stack.addLast(element)
        i = end + 1
    }
    return SvgDocument(root = roots.firstOrNull(), elements = elements)
}

/**
 * JavaScript `Number(value)` for the attribute values this protocol reads:
 * null → 0, "" → 0, whitespace trimmed, hex/binary/octal accepted, anything
 * else NaN.
 */
private fun toNumber(value: String?): Double {
    if (value == null) return 0.0
    val text = value.trim()
    if (text.isEmpty()) return 0.0
    if (text == "Infinity" || text == "+Infinity") return Double.POSITIVE_INFINITY
    if (text == "-Infinity") return Double.NEGATIVE_INFINITY
    text.toDoubleOrNull()?.let { return it }
    if (text.startsWith("0x") || text.startsWith("0X")) {
        return text.substring(2).toLongOrNull(16)?.toDouble() ?: Double.NaN
    }
    if (text.startsWith("0b") || text.startsWith("0B")) {
        return text.substring(2).toLongOrNull(2)?.toDouble() ?: Double.NaN
    }
    if (text.startsWith("0o") || text.startsWith("0O")) {
        return text.substring(2).toLongOrNull(8)?.toDouble() ?: Double.NaN
    }
    return Double.NaN
}

// ─── learner-image embedding (src/core/learner-image-svg.ts) ────────────────

private val SVG_TOKEN = Regex(
    """<!--[\s\S]*?(?:-->|\z)|<!\[CDATA\[[\s\S]*?(?:\]\]>|\z)|<\?[\s\S]*?(?:\?>|\z)|</?[a-zA-Z](?:[^<>"']|"[^"]*"|'[^']*')*>""",
)
private val IMAGE_OPEN = Regex("^<image(?=[\\s/>])")
private val IMAGE_ATTRIBUTE = Regex("""(\s+)([^\s=/>]+)(\s*=\s*)("[^"]*"|'[^']*')""")

/** Substitute only an actual image element's href, never text/comments/CDATA. */
fun embedLearnerImage(svg: String, image: ImageSnapshot): String =
    embedLearnerImage(svg, image.mimeType, image.data)

fun embedLearnerImage(svg: String, mimeType: String, data: String): String {
    val uri = "data:$mimeType;base64,$data"
    return SVG_TOKEN.replace(svg) { match -> replaceImageToken(match.value, uri) }
}

private fun replaceImageToken(token: String, uri: String): String {
    if (!IMAGE_OPEN.containsMatchIn(token)) return token
    // Consume whole attribute values so href-like text inside another value
    // cannot match.
    return IMAGE_ATTRIBUTE.replace(token) { match ->
        val space = match.groupValues[1]
        val name = match.groupValues[2]
        val equals = match.groupValues[3]
        val value = match.groupValues[4]
        if (name != "href" && name != "xlink:href") {
            match.value
        } else if (value.substring(1, value.length - 1) != LEARNER_IMAGE_HREF) {
            match.value
        } else {
            val quote = value[0]
            "$space$name$equals$quote$uri$quote"
        }
    }
}

package ai.learnharness.core.agent.tools

import kotlinx.coroutines.withTimeout

/**
 * safe-fetch — fetch for model-chosen URLs (research web_fetch / web_fetch_pdf):
 * only public internet addresses. A fetched page can steer the researcher, so
 * without this it could read loopback services, the LAN, or cloud metadata
 * (169.254.169.254) and hand the response back to the model.
 * Port of src/agent/tools/safe-fetch.ts.
 *
 * PLATFORM SEAM: the reference installs an undici Agent whose connector checks
 * the address each connection actually reaches — after DNS and before any
 * request bytes are sent — so redirects, IP-literal URLs and DNS rebinding all
 * go through it. commonMain has no sockets or DNS, so the check is split:
 *
 * - the pure predicates ([isPublicAddress], [BlockedAddressError]) live here;
 * - the installed [HttpClient] MUST apply [isPublicAddress] to every resolved
 *   peer address, each redirect hop included (`// VERIFY: platform HTTP/PDF`);
 * - [safeFetch] still adds what is checkable here: literal-IP hosts.
 */

// ── platform HTTP seam ──────────────────────────────────────────────────────

/** The platform HTTP transport (one installed client). */
interface HttpClient {
    suspend fun get(url: String, headers: Map<String, String> = emptyMap()): HttpResult
}

/**
 * POST is required by the search adapters' wire protocol (Tavily / Exa /
 * Firecrawl / Ollama carry a JSON body). Additive capability: a client that
 * only implements [HttpClient] leaves search honestly unavailable.
 */
interface HttpPostClient {
    suspend fun post(
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: String = "",
    ): HttpResult
}

/** Binary GET — a String body cannot carry PDF bytes (web_fetch_pdf). */
interface HttpBinaryClient {
    suspend fun getBytes(url: String, headers: Map<String, String> = emptyMap()): HttpBytesResult
}

data class HttpResult(
    val status: Int,
    val body: String,
    val contentType: String?,
    /** Final URL after redirects (WHATWG `Response.url`); null when unknown. */
    val finalUrl: String? = null,
    /** Declared Content-Length, when the transport exposes it. */
    val contentLength: Long? = null,
    /** Status reason phrase; null = derive from the standard table. */
    val statusText: String? = null,
) {
    /** WHATWG `Response.ok`. */
    val ok: Boolean get() = status in 200..299
}

data class HttpBytesResult(
    val status: Int,
    val body: ByteArray,
    val contentType: String?,
    val finalUrl: String? = null,
    val contentLength: Long? = null,
    val statusText: String? = null,
) {
    val ok: Boolean get() = status in 200..299
}

/** The one installed transport. */
object Http {
    private var installed: HttpClient? = null

    var client: HttpClient
        get() = installed ?: error("HttpClient not installed")
        set(value) {
            installed = value
        }

    fun install(c: HttpClient) {
        installed = c
    }
}

// ── safe fetch ──────────────────────────────────────────────────────────────

private val NON_PUBLIC_V4: List<Pair<Int, Int>> = listOf(
    0x00000000 to 8, // "this network"
    0x0a000000 to 8, // private
    0x64400000 to 10, // carrier-grade NAT
    0x7f000000 to 8, // loopback
    0xa9fe0000.toInt() to 16, // link-local, cloud metadata
    0xac100000.toInt() to 12, // private
    0xc0000000.toInt() to 24, // IETF protocol assignments
    0xc0000200.toInt() to 24, // documentation
    0xc0586300.toInt() to 24, // 6to4 relay anycast
    0xc0a80000.toInt() to 16, // private
    0xc6120000.toInt() to 15, // benchmarking
    0xc6336400.toInt() to 24, // documentation
    0xcb007100.toInt() to 24, // documentation
    0xe0000000.toInt() to 4, // multicast
    0xf0000000.toInt() to 4, // reserved, broadcast
)

/** IPv6 networks, parsed with the same gate the addresses go through. */
private val NON_PUBLIC_V6: List<Pair<ByteArray, Int>> = listOf(
    "::" to 128, // unspecified
    "::1" to 128, // loopback
    "64:ff9b::" to 96, // NAT64
    "64:ff9b:1::" to 48, // local-use NAT64
    "100::" to 64, // discard-only
    "2001:db8::" to 32, // documentation
    "2002::" to 16, // 6to4
    "fc00::" to 7, // unique local
    "fe80::" to 10, // link-local
    "ff00::" to 8, // multicast
).mapNotNull { (text, prefix) -> parseIpv6(text)?.let { it to prefix } }

/** True when an IP address is on the public internet. IPv4-mapped IPv6
 *  (::ffff:a.b.c.d) is judged as the IPv4 address it carries. */
fun isPublicAddress(address: String): Boolean {
    val unbracketed = address.replace(Regex("^\\[|\\]$"), "")
    val mapped = Regex("^::ffff:(\\d{1,3}(?:\\.\\d{1,3}){3})$", RegexOption.IGNORE_CASE)
        .find(unbracketed)?.groupValues?.get(1)
    val ip = mapped ?: unbracketed
    return when (ipFamily(ip)) {
        4 -> parseIpv4(ip)?.let { value ->
            NON_PUBLIC_V4.none { (network, prefix) -> inIpv4Subnet(value, network, prefix) }
        } ?: false

        6 -> parseIpv6(ip)?.let { bytes ->
            NON_PUBLIC_V6.none { (network, prefix) -> inIpv6Subnet(bytes, network, prefix) }
        } ?: false

        else -> false
    }
}

class BlockedAddressError(message: String) : Exception(message)

/** The connector's refusal message (safeFetch rethrows its message). */
internal fun blockedAddressMessage(hostname: String): String =
    "refusing to connect to a private or local address ($hostname)"

/**
 * A fetch() limited to public addresses. A refusal surfaces as its own message
 * instead of undici's generic "fetch failed".
 *
 * `init` mirrors the reference's RequestInit subset the tools use (headers +
 * AbortSignal.timeout → [SafeFetchInit.timeoutMs]).
 */
data class SafeFetchInit(
    val headers: Map<String, String> = emptyMap(),
    val timeoutMs: Long = 30_000L,
)

/** The Response subset the web tools read (status, final URL, headers, text). */
data class SafeFetchResponse(
    val status: Int,
    val statusText: String,
    /** Final URL after redirects (`Response.url`; falls back to the request URL). */
    val url: String,
    val contentType: String?,
    val contentLength: Long?,
    val body: String,
) {
    /** WHATWG `Response.ok`. */
    val ok: Boolean get() = status in 200..299

    /** `headers.get(name)` for the two headers the tools read. */
    fun header(name: String): String? = when (name.lowercase()) {
        "content-type" -> contentType
        "content-length" -> contentLength?.toString()
        else -> null
    }
}

/** The binary twin ([HttpBinaryClient] results). */
data class SafeFetchBytesResponse(
    val status: Int,
    val statusText: String,
    val url: String,
    val contentType: String?,
    val contentLength: Long?,
    val body: ByteArray,
) {
    val ok: Boolean get() = status in 200..299
}

/** Test seam — null in production. Tests that drive the research tools offline
 *  set a canned responder here. */
object safeFetchOverride {
    var current: (suspend (url: String, init: SafeFetchInit) -> SafeFetchResponse)? = null
}

suspend fun safeFetch(url: String, init: SafeFetchInit = SafeFetchInit()): SafeFetchResponse {
    val override = safeFetchOverride.current
    if (override != null) return override(url, init)
    return unwrapBlocked {
        guardLiteralHost(url) // VERIFY: platform HTTP/PDF
        val result = withTimeout(init.timeoutMs) {
            Http.client.get(url, init.headers) // VERIFY: platform HTTP/PDF
        }
        SafeFetchResponse(
            status = result.status,
            statusText = result.statusText ?: httpStatusText(result.status),
            url = result.finalUrl ?: url,
            contentType = result.contentType,
            contentLength = result.contentLength,
            body = result.body,
        )
    }
}

/** [safeFetch] for bytes (the PDF download path). */
suspend fun safeFetchBytes(url: String, init: SafeFetchInit = SafeFetchInit()): SafeFetchBytesResponse {
    return unwrapBlocked {
        guardLiteralHost(url) // VERIFY: platform HTTP/PDF
        val client = Http.client
        val binary = client as? HttpBinaryClient
            ?: error("HttpClient does not support binary GET requests (the PDF download path)")
        val result = withTimeout(init.timeoutMs) {
            binary.getBytes(url, init.headers) // VERIFY: platform HTTP/PDF
        }
        SafeFetchBytesResponse(
            status = result.status,
            statusText = result.statusText ?: httpStatusText(result.status),
            url = result.finalUrl ?: url,
            contentType = result.contentType,
            contentLength = result.contentLength,
            body = result.body,
        )
    }
}

/** The reference unwraps `err.cause instanceof BlockedAddressError` into a
 *  plain Error carrying the connector's message. */
private suspend fun <T> unwrapBlocked(call: suspend () -> T): T {
    try {
        return call()
    } catch (err: Throwable) {
        var cursor: Throwable? = err
        while (cursor != null) {
            if (cursor is BlockedAddressError) throw Exception(cursor.message ?: "")
            cursor = cursor.cause
        }
        throw err
    }
}

/**
 * The part of the peer check that survives without DNS: a literal-IP host
 * reaches itself, so it can be judged before the request. The platform client
 * owns the resolved-peer check for hostnames and every redirect hop.
 */
private fun guardLiteralHost(url: String) {
    val parsed = parseWebUrl(url) ?: return
    if (ipFamily(parsed.hostname) == 0) return
    if (!isPublicAddress(parsed.hostname)) {
        throw BlockedAddressError(blockedAddressMessage(parsed.hostname))
    }
}

// ── address parsing (node:net isIP + BlockList, in pure string logic) ────────

private fun ipFamily(text: String): Int {
    if (parseIpv4(text) != null) return 4
    if (parseIpv6(text) != null) return 6
    return 0
}

/** inet_pton v4: four decimal octets, no leading zeros. */
private fun parseIpv4(text: String): Int? {
    val parts = text.split(".")
    if (parts.size != 4) return null
    var value = 0
    for (part in parts) {
        if (part.isEmpty() || part.length > 3) return null
        if (part.any { it !in '0'..'9' }) return null
        if (part.length > 1 && part[0] == '0') return null
        val n = part.toInt()
        if (n > 255) return null
        value = (value shl 8) or n
    }
    return value
}

/** inet_pton v6 (compression, embedded IPv4; zone ids rejected). */
private fun parseIpv6(text: String): ByteArray? {
    if (text.isEmpty() || text.contains('%')) return null
    val index = text.indexOf("::")
    if (index >= 0 && text.indexOf("::", index + 1) >= 0) return null
    val groups: List<Int>
    if (index < 0) {
        val all = parseIpv6Groups(text) ?: return null
        if (all.size != 8) return null
        groups = all
    } else {
        val head = parseIpv6Groups(text.substring(0, index)) ?: return null
        val tail = parseIpv6Groups(text.substring(index + 2)) ?: return null
        if (head.size + tail.size > 7) return null
        groups = head + List(8 - head.size - tail.size) { 0 } + tail
    }
    val bytes = ByteArray(16)
    for (i in 0 until 8) {
        bytes[i * 2] = ((groups[i] shr 8) and 0xff).toByte()
        bytes[i * 2 + 1] = (groups[i] and 0xff).toByte()
    }
    return bytes
}

private fun parseIpv6Groups(part: String): List<Int>? {
    if (part.isEmpty()) return emptyList()
    val segments = part.split(":")
    val out = mutableListOf<Int>()
    for ((i, segment) in segments.withIndex()) {
        if (segment.isEmpty()) return null
        if (segment.contains('.')) {
            if (i != segments.lastIndex) return null
            val v4 = parseIpv4(segment) ?: return null
            out.add((v4 shr 8) and 0xff)
            out.add(v4 and 0xff)
        } else {
            if (segment.length > 4) return null
            if (segment.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) return null
            out.add(segment.toInt(16))
        }
    }
    return out
}

private fun inIpv4Subnet(value: Int, network: Int, prefix: Int): Boolean {
    if (prefix <= 0) return true
    return (value ushr (32 - prefix)) == (network ushr (32 - prefix))
}

private fun inIpv6Subnet(value: ByteArray, network: ByteArray, prefix: Int): Boolean {
    val full = prefix / 8
    for (i in 0 until full) if (value[i] != network[i]) return false
    val rem = prefix % 8
    if (rem == 0) return true
    val mask = (0xff shl (8 - rem)) and 0xff
    return (value[full].toInt() and mask) == (network[full].toInt() and mask)
}

// ── minimal WHATWG-URL subset (no java.net in commonMain) ───────────────────

/**
 * The parts of `new URL(...)` the research tools read. `protocol` carries the
 * trailing colon, exactly like WHATWG (`"https:"`) — the reference's
 * owner-reported bug was comparing it colon-less.
 *
 * PORT NOTE: a subset parser (scheme, authority, host/port, pathname,
 * search); it rejects what the tools care about rejecting (no scheme, empty
 * special host, bad port, spaces/forbidden chars in the host).
 */
internal data class WebUrl(
    val href: String,
    /** Includes the trailing colon ("https:"). */
    val protocol: String,
    /** Authority host as written (IPv6 keeps its brackets). */
    val host: String,
    /** Host without brackets, lowercased (IPv6 included). */
    val hostname: String,
    /** Explicit port only (null = the scheme default). */
    val port: Int?,
    val pathname: String,
    /** Query string including its leading "?" ("" when absent). */
    val search: String,
)

internal fun parseWebUrl(raw: String): WebUrl? {
    val s = raw.trim { it <= ' ' }
    if (s.isEmpty()) return null
    val colon = s.indexOf(':')
    if (colon <= 0) return null
    val scheme = s.substring(0, colon)
    if (!Regex("^[A-Za-z][A-Za-z0-9+.\\-]*${'$'}").matches(scheme)) return null
    val protocol = scheme.lowercase() + ":"
    val special = protocol == "http:" || protocol == "https:"
    var rest = s.substring(colon + 1)
    if (!rest.startsWith("//")) {
        // WHATWG tolerates "http:example.com"; other schemes read as opaque.
        if (special) rest = "//$rest"
    }
    if (!rest.startsWith("//")) {
        val hash = rest.indexOf('#')
        return WebUrl(
            href = raw,
            protocol = protocol,
            host = "",
            hostname = "",
            port = null,
            pathname = if (hash >= 0) rest.substring(0, hash) else rest,
            search = "",
        )
    }
    val afterSlashes = rest.substring(2)
    var authorityEnd = afterSlashes.length
    for (i in afterSlashes.indices) {
        val ch = afterSlashes[i]
        if (ch == '/' || ch == '?' || ch == '#') {
            authorityEnd = i
            break
        }
    }
    var authority = afterSlashes.substring(0, authorityEnd)
    var remainder = afterSlashes.substring(authorityEnd)
    if (authority.contains('@')) authority = authority.substringAfterLast('@')

    var host: String
    var port: Int? = null
    if (authority.startsWith("[")) {
        val close = authority.indexOf(']')
        if (close < 0) return null
        host = authority.substring(0, close + 1)
        val after = authority.substring(close + 1)
        if (after.isNotEmpty()) {
            if (!after.startsWith(":")) return null
            port = parsePort(after.substring(1)) ?: return null
        }
    } else {
        val c = authority.lastIndexOf(':')
        if (c >= 0) {
            host = authority.substring(0, c)
            val portText = authority.substring(c + 1)
            if (portText.isNotEmpty()) port = parsePort(portText) ?: return null
        } else {
            host = authority
        }
    }
    if (special && host.isEmpty()) return null
    if (host.any { it <= ' ' || it in "<>\"`{}|\\^" }) return null

    val hash = remainder.indexOf('#')
    if (hash >= 0) remainder = remainder.substring(0, hash)
    var search = ""
    var path = remainder
    val q = remainder.indexOf('?')
    if (q >= 0) {
        path = remainder.substring(0, q)
        search = remainder.substring(q)
    }
    if (path.isEmpty()) path = "/"
    val hostname = host.removePrefix("[").removeSuffix("]").lowercase()
    return WebUrl(
        href = raw,
        protocol = protocol,
        host = host,
        hostname = hostname,
        port = port,
        pathname = path,
        search = search,
    )
}

private fun parsePort(text: String): Int? {
    if (text.isEmpty() || text.any { it !in '0'..'9' }) return null
    val value = text.toLongOrNull() ?: return null
    if (value > 65535) return null
    return value.toInt()
}

/** The standard reason phrase for a status, when the transport did not supply
 *  one (`Response.statusText` is part of the reference's HTTP error strings). */
internal fun httpStatusText(status: Int): String = when (status) {
    200 -> "OK"
    201 -> "Created"
    202 -> "Accepted"
    204 -> "No Content"
    206 -> "Partial Content"
    301 -> "Moved Permanently"
    302 -> "Found"
    303 -> "See Other"
    304 -> "Not Modified"
    307 -> "Temporary Redirect"
    308 -> "Permanent Redirect"
    400 -> "Bad Request"
    401 -> "Unauthorized"
    403 -> "Forbidden"
    404 -> "Not Found"
    405 -> "Method Not Allowed"
    406 -> "Not Acceptable"
    408 -> "Request Timeout"
    409 -> "Conflict"
    410 -> "Gone"
    413 -> "Content Too Large"
    415 -> "Unsupported Media Type"
    418 -> "I'm a Teapot"
    422 -> "Unprocessable Content"
    429 -> "Too Many Requests"
    500 -> "Internal Server Error"
    501 -> "Not Implemented"
    502 -> "Bad Gateway"
    503 -> "Service Unavailable"
    504 -> "Gateway Timeout"
    else -> ""
}

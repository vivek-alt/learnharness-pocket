package ai.learnharness.core.agent.tools

import ai.learnharness.core.msg.LhTextBlock
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/safe-fetch.test.ts` — the research fetch tools
 * follow model-chosen URLs, and a fetched page can steer the model. They must
 * reach only public addresses: never loopback, the LAN, or cloud metadata,
 * whether named directly, by hostname, or through a redirect.
 *
 * PORT ADAPTATIONS (same assertions, Kotlin seams):
 *  - The reference starts local HTTP servers and then proves they were never
 *    reached. commonMain has no sockets or DNS, so the check is split
 *    (SafeFetch.kt): literal-IP hosts are refused by `safeFetch` itself, while
 *    the installed [HttpClient] owns the resolved-peer check (hostnames and
 *    every redirect hop). The fake client below models that documented
 *    connector law: it refuses a local peer BEFORE counting/answering a
 *    request, so `requests == 0` keeps the reference's "no request ever
 *    reached the local server" meaning.
 *  - No real network call is made; the "allowed destinations fetch normally"
 *    case uses the fake transport too.
 *  - The reference's `createAddressCheckedAgent` redirect group has no Kotlin
 *    analogue (`safeFetch` does not follow redirects; the platform client
 *    does, per the seam note). That group is skipped — see the class comment
 *    at the end of this file.
 */
class SafeFetchTest {

    /** Models the platform connector law over the one installed transport. */    private class PeerCheckingHttp(private val body: String) : HttpClient {
        var requests: Int = 0

        override suspend fun get(url: String, headers: Map<String, String>): HttpResult {
            val parsed = parseWebUrl(url)
            val host = parsed?.hostname ?: ""
            val resolved = if (host == "localhost") "127.0.0.1" else host
            // The installed client MUST apply isPublicAddress to every resolved
            // peer address, each redirect hop included (SafeFetch.kt).
            if (looksLikeIp(resolved) && !isPublicAddress(resolved)) {
                throw BlockedAddressError(blockedAddressMessage(host))
            }
            requests++
            return HttpResult(
                status = 200,
                body = body,
                contentType = "text/plain",
                finalUrl = url,
            )
        }
    }

    private object NoHttp : HttpClient {
        override suspend fun get(url: String, headers: Map<String, String>): HttpResult =
            error("HttpClient not installed")
    }

    private fun textOf(result: ai.learnharness.core.agent.loop.ToolResult): String =
        result.content.filterIsInstance<LhTextBlock>().joinToString("") { it.text }

    private fun urlInput(url: String): JsonElement = buildJsonObject { put("url", url) }

    // ─── isPublicAddress ────────────────────────────────────────────────────

    @Test
    fun refusesLoopbackPrivateLinkLocalMetadataAndReservedRangesInEverySpelling() {
        for (ip in listOf(
            "127.0.0.1", "127.255.255.254", "10.0.0.1", "172.16.0.1", "172.31.255.255", "192.168.1.1",
            "169.254.169.254", "100.64.0.1", "0.0.0.0", "224.0.0.1", "255.255.255.255", "198.18.0.1",
            "::1", "::", "fd00::1", "fc00::1", "fe80::1", "ff02::1", "64:ff9b::a00:1", "2002:a00:1::",
            "::ffff:127.0.0.1", "::ffff:10.0.0.1", "[::1]", "::FFFF:169.254.169.254",
            "not an ip", "",
        )) {
            assertFalse(isPublicAddress(ip), ip)
        }
    }

    @Test
    fun allowsPublicIpv4AndIpv6Addresses() {
        for (ip in listOf(
            "93.184.215.14", "8.8.8.8", "1.1.1.1", "172.32.0.1",
            "2606:4700:4700::1111", "2a00:1450:4001:80b::200e", "::ffff:8.8.8.8",
        )) {
            assertTrue(isPublicAddress(ip), ip)
        }
    }

    // ─── research fetch tools refuse local destinations ────────────────────

    @Test
    fun webFetchRefusesLocalHostsAndNoRequestEverReachesTheServer() = runBlocking {
        val target = PeerCheckingHttp("internal secret")
        Http.install(target)
        try {
            val webFetch = createWebTools { null }["web_fetch"]!!
            for (host in listOf("127.0.0.1", "localhost", "[::ffff:127.0.0.1]")) {
                val text = textOf(webFetch.execute("call-1", urlInput("http://$host:9/secret")))
                assertTrue(
                    Regex("refusing to connect to a private or local address").containsMatchIn(text),
                    host,
                )
                assertFalse(text.contains("internal secret"), host)
            }
            // No fetch tool ever handed a request to the transport.
            assertEquals(0, target.requests)
        } finally {
            Http.install(NoHttp)
        }
    }

    @Test
    fun webFetchPdfRefusesALocalAddress() = runBlocking {
        val target = PeerCheckingHttp("internal secret")
        Http.install(target)
        try {
            val webFetchPdf = createPdfReadTools("unused")["web_fetch_pdf"]!!
            val text = textOf(
                webFetchPdf.execute("call-1", urlInput("http://127.0.0.1:9/paper.pdf")),
            )
            assertTrue(Regex("refusing to connect to a private or local address").containsMatchIn(text))
            assertEquals(0, target.requests)
        } finally {
            Http.install(NoHttp)
        }
    }

    // ─── allowed destinations ──────────────────────────────────────────────

    @Test
    fun allowedDestinationsFetchNormally() = runBlocking {
        val ok = PeerCheckingHttp("hello")
        Http.install(ok)
        try {
            val response = safeFetch("http://93.184.215.14/")
            assertEquals(200, response.status)
            assertEquals("hello", response.body)
            assertEquals(1, ok.requests)
        } finally {
            Http.install(NoHttp)
        }
    }
}

// SKIPPED GROUP — "redirects are checked at every hop"
// (reference: createAddressCheckedAgent + an allowed page redirecting to a
// refused address). The Kotlin safe-fetch port has no undici Agent seam:
// redirect following lives in the platform-installed HttpClient, which MUST
// apply isPublicAddress to every hop (`// VERIFY: platform HTTP/PDF` in
// SafeFetch.kt). There is no production redirect logic in commonMain to pin,
// so this group is listed as skipped rather than tested against a fake that
// would only assert its own behavior.

/** The fake connector's literal-IP test (no inet_pton in commonMain tests). */
private fun looksLikeIp(value: String): Boolean =
    value.contains(':') || Regex("^\\d{1,3}(?:\\.\\d{1,3}){3}$").matches(value)

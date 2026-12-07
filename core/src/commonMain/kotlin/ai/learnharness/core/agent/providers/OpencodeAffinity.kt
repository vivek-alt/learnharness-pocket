package ai.learnharness.core.agent.providers

import ai.learnharness.core.serial.randomUuid

/**
 * Conversation-affinity headers for the OpenCode relay (`opencode` / `opencode-go`).
 *
 * opencode.ai answers a chat request that does not carry `x-opencode-session`
 * with HTTP 400 `missing_session_id` ("cannot be routed efficiently") — the
 * header is mandatory, not an optimization. It also pins every request sharing
 * the value onto one upstream backend, which keeps that conversation's prompt
 * cache warm, so the value must be stable for a whole conversation
 * ([ai.learnharness.core.agent.loop.LlmRequestContext.sessionId]) and is only a
 * last resort when there is no conversation handle at all (a request with no
 * handle still sends a fresh `oneshot-<uuid>` rather than omitting the header).
 *
 * The relay also asks clients to identify themselves with their own user agent
 * instead of an HTTP library's default, so a relay request carries one.
 *
 * The target test is the relay's own rule, not just the built-in ids: the relay
 * decides by its hostname, so a custom endpoint pointed at opencode.ai gets the
 * same headers.
 */
const val OPENCODE_SESSION_HEADER: String = "x-opencode-session"

/** What the relay sees as the client — never the HTTP library's default. */
const val LEARNHARNESS_USER_AGENT: String = "learnharness-pocket/1.0"

/** True when [providerId] or [baseUrl] addresses the OpenCode relay. */
fun isOpenCodeTarget(providerId: String, baseUrl: String): Boolean {
    val id = providerId.trim().lowercase()
    if (id == "opencode" || id.startsWith("opencode-")) return true
    val host = hostOf(baseUrl)
    return host == "opencode.ai" || host.endsWith(".opencode.ai")
}

/**
 * The affinity headers for one request: `{}` for every non-relay provider,
 * otherwise the session header plus the client's own user agent. [sessionId]
 * wins when present; otherwise an ephemeral id is minted so the request is
 * still routable.
 */
fun opencodeAffinityHeaders(
    providerId: String,
    baseUrl: String,
    sessionId: String?,
): Map<String, String> {
    if (!isOpenCodeTarget(providerId, baseUrl)) return emptyMap()
    val key = sessionId?.trim()?.takeIf { it.isNotEmpty() } ?: "oneshot-${randomUuid()}"
    return linkedMapOf(
        OPENCODE_SESSION_HEADER to key,
        "User-Agent" to LEARNHARNESS_USER_AGENT,
    )
}

/** The host of a base URL without scheme, user info or port. */
private fun hostOf(baseUrl: String): String {
    val withoutScheme = baseUrl.trim().substringAfter("://", baseUrl.trim())
    return withoutScheme
        .substringBefore('/')
        .substringAfterLast('@')
        .substringBefore(':')
        .lowercase()
}

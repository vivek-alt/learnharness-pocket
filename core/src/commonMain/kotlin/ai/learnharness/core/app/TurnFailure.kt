package ai.learnharness.core.app

import ai.learnharness.core.settings.isModelsRefusal
import ai.learnharness.core.settings.isProviderKeyRefusal

/**
 * The error matrix from `UI_AND_FEATURE_PLAN.md` §4.8, as data.
 *
 * A turn can stop for a dozen reasons and the ported agent loop reports all
 * of them the same way — one human string on `AgentEvent.Error` (the reference
 * surfaces the same text over SSE). A phone cannot show a stack trace, so the
 * transcript needs to say three things instead: what happened, whose problem it
 * is, and the one action that unblocks it.
 *
 * This type is that decision, made once and unit-tested, so every surface
 * (chat card, job row, import dialog) can agree about the wording. The
 * machine-readable refusals keep their own identity: [isModelsRefusal] and
 * [isProviderKeyRefusal] are checked FIRST, because their wording happens to
 * contain words ("key", "configured") that looser matching would misfile.
 */
enum class TurnFailureKind {
    MODELS_NOT_CONFIGURED,
    PROVIDER_KEY_MISSING,
    AUTH,
    RATE_LIMIT,
    CONTEXT,
    NETWORK,
    ABORTED,
    UNKNOWN,
}

/** The one place the user can go to fix the failure, when there is one. */
enum class TurnFailureAction { OPEN_MODELS, OPEN_CONNECTIONS }

/**
 * One classified failure. [canRetry] is false when retrying cannot help until
 * something is configured — a retry button that always fails again is a lie.
 */
data class TurnFailure(
    val kind: TurnFailureKind,
    val title: String,
    val body: String,
    val canRetry: Boolean,
    val action: TurnFailureAction?,
    /** The provider's own words, for the copy-details affordance. */
    val detail: String?,
)

private fun has(message: String, vararg needles: String): Boolean =
    needles.any { message.contains(it, ignoreCase = true) }

/**
 * Classify one `AgentEvent.Error` string (or a thrown turn failure carrying
 * the same text). Never throws; an empty/absent message is [TurnFailureKind.UNKNOWN]
 * with retry allowed, because a bare transport drop is usually transient.
 */
fun classifyTurnFailure(message: String?): TurnFailure {
    val text = message?.trim().orEmpty()
    if (text.isEmpty()) {
        return TurnFailure(
            kind = TurnFailureKind.UNKNOWN,
            title = "That turn stopped",
            body = "The tutor's reply ended before it finished. Retrying picks up from the last saved message.",
            canRetry = true,
            action = null,
            detail = null,
        )
    }

    // The two machine-readable refusals own their identity: check them first.
    if (isModelsRefusal(text)) {
        return TurnFailure(
            kind = TurnFailureKind.MODELS_NOT_CONFIGURED,
            title = "No model set yet",
            body = "A lesson needs a model before the tutor can answer. Pick one on the Strong tier and this chat will use it.",
            canRetry = false,
            action = TurnFailureAction.OPEN_MODELS,
            detail = text,
        )
    }
    if (isProviderKeyRefusal(text)) {
        return TurnFailure(
            kind = TurnFailureKind.PROVIDER_KEY_MISSING,
            title = "The provider's key is missing",
            body = "$text Keys are stored on this device, so adding one takes effect on the next turn.",
            canRetry = false,
            action = TurnFailureAction.OPEN_CONNECTIONS,
            detail = text,
        )
    }

    if (has(text, "429", "rate limit", "rate-limit", "quota", "overloaded", "too many requests")) {
        return TurnFailure(
            kind = TurnFailureKind.RATE_LIMIT,
            title = "The provider is throttling",
            body = "Your provider is limiting requests right now. Waiting a minute and retrying is usually enough; switching to a cheaper model also helps.",
            canRetry = true,
            action = TurnFailureAction.OPEN_MODELS,
            detail = text,
        )
    }
    if (has(text, "401", "403", "unauthorized", "forbidden", "invalid api key", "invalid_api_key", "authentication")) {
        return TurnFailure(
            kind = TurnFailureKind.AUTH,
            title = "The provider rejected the key",
            body = "The key was refused. If it was rotated or revoked, replace it and retry — nothing else about this lesson changes.",
            canRetry = true,
            action = TurnFailureAction.OPEN_CONNECTIONS,
            detail = text,
        )
    }
    if (has(text, "context length", "context window", "context_length", "too many tokens", "maximum context", "token limit")) {
        return TurnFailure(
            kind = TurnFailureKind.CONTEXT,
            title = "This lesson outgrew the model",
            body = "The conversation is longer than the model can hold. Switch this chat to a model with a larger context, or start a fresh lesson on the same topic.",
            canRetry = false,
            action = TurnFailureAction.OPEN_MODELS,
            detail = text,
        )
    }
    if (has(
            text,
            "network",
            "timeout",
            "timed out",
            "connect",
            "offline",
            "unreachable",
            "socket",
            "failed to fetch",
            "dns",
            "ssl",
            "tls",
        )
    ) {
        return TurnFailure(
            kind = TurnFailureKind.NETWORK,
            title = "No connection to the provider",
            body = "The request never reached the model. Check the connection and retry — the lesson is saved on this device either way.",
            canRetry = true,
            action = null,
            detail = text,
        )
    }
    if (has(text, "aborted", "cancelled", "canceled", "stopped by user")) {
        return TurnFailure(
            kind = TurnFailureKind.ABORTED,
            title = "Turn stopped",
            body = "You stopped this turn. Everything written before the stop is kept.",
            canRetry = true,
            action = null,
            detail = text,
        )
    }

    return TurnFailure(
        kind = TurnFailureKind.UNKNOWN,
        title = "That turn stopped",
        body = text,
        canRetry = true,
        action = null,
        detail = text,
    )
}

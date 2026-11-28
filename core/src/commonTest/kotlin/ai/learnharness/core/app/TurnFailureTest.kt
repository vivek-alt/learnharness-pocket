package ai.learnharness.core.app

import ai.learnharness.core.settings.modelsNotConfigured
import ai.learnharness.core.settings.providerKeyMissing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TurnFailureTest {

    @Test
    fun modelRefusalIsCheckedBeforeAnyProviderWording() {
        val envelope = modelsNotConfigured(listOf(ai.learnharness.core.settings.ModelSlotName.STRONG))
        val failure = classifyTurnFailure(envelope.error)

        assertEquals(TurnFailureKind.MODELS_NOT_CONFIGURED, failure.kind)
        assertEquals(TurnFailureAction.OPEN_MODELS, failure.action)
        assertFalse(failure.canRetry, "a retry cannot configure a model")
    }

    @Test
    fun providerKeyRefusalPointsAtTheKeyStore() {
        val envelope = providerKeyMissing("openrouter", listOf(ai.learnharness.core.settings.ModelSlotName.STRONG))
        val failure = classifyTurnFailure(envelope.error)

        assertEquals(TurnFailureKind.PROVIDER_KEY_MISSING, failure.kind)
        assertEquals(TurnFailureAction.OPEN_CONNECTIONS, failure.action)
        assertFalse(failure.canRetry)
        // The providers own wording is carried into the body verbatim.
        assertTrue(failure.body.contains("OpenRouter"), failure.body)
    }

    @Test
    fun throttlingIsRetryableAndCaseInsensitive() {
        val failure = classifyTurnFailure("HTTP 429: Rate Limit reached for gpt-x")

        assertEquals(TurnFailureKind.RATE_LIMIT, failure.kind)
        assertTrue(failure.canRetry)
    }

    @Test
    fun authFailuresPointAtTheKeyScreen() {
        for (message in listOf("401 Unauthorized", "{\"error\":\"invalid_api_key\"}", "Authentication failed")) {
            val failure = classifyTurnFailure(message)
            assertEquals(TurnFailureKind.AUTH, failure.kind, message)
            assertEquals(TurnFailureAction.OPEN_CONNECTIONS, failure.action, message)
        }
    }

    @Test
    fun contextOverflowIsNotRetryable() {
        val failure = classifyTurnFailure("This model's maximum context length is 128000 tokens")

        assertEquals(TurnFailureKind.CONTEXT, failure.kind)
        assertFalse(failure.canRetry)
        assertEquals(TurnFailureAction.OPEN_MODELS, failure.action)
    }

    @Test
    fun transportFailuresAreRetryableWithoutAnAction() {
        for (message in listOf("java.net.SocketTimeoutException: timeout", "Failed to fetch", "connection reset by peer")) {
            val failure = classifyTurnFailure(message)
            assertEquals(TurnFailureKind.NETWORK, failure.kind, message)
            assertTrue(failure.canRetry, message)
            assertNull(failure.action, message)
        }
    }

    @Test
    fun abortsAreNamedAsTheUsersOwn() {
        val failure = classifyTurnFailure("aborted")

        assertEquals(TurnFailureKind.ABORTED, failure.kind)
        assertTrue(failure.canRetry)
    }

    @Test
    fun unknownTextIsShownVerbatimSoNothingIsLost() {
        val failure = classifyTurnFailure("tool 'graphRead' exploded while writing the ledger")

        assertEquals(TurnFailureKind.UNKNOWN, failure.kind)
        assertEquals("tool 'graphRead' exploded while writing the ledger", failure.body)
        assertEquals("tool 'graphRead' exploded while writing the ledger", failure.detail)
        assertTrue(failure.canRetry)
    }

    @Test
    fun emptyMessageStillProducesAUsableCard() {
        for (message in listOf(null, "", "   ")) {
            val failure = classifyTurnFailure(message)
            assertEquals(TurnFailureKind.UNKNOWN, failure.kind)
            assertTrue(failure.body.isNotBlank())
            assertTrue(failure.canRetry)
        }
    }
}

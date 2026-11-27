package ai.learnharness.core.service

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/auth-keys.test.ts` — the curated auth-key catalog +
 * shape rules (auth-keys wave, 2026-09-19; search wave 2026-09-20: the Google
 * CSE pair retired, Tavily + Brave in). PURE module, so this file owns no fs.
 * Owner decisions being pinned:
 *  - the catalog contains the known keys, ids = env-var names;
 *  - validation is SHAPE-ONLY (no live pings) and bad pastes are 400s;
 *  - masking is last-4 + length — plaintext never leaves the store.
 */
class AuthKeysTest {

    private fun assertOk(id: String, value: String) {
        assertEquals(KeyShapeResult.Ok, validateKeyShape(id, value), "$id should accept the value")
    }

    private fun assertRejected(id: String, value: String) {
        assertTrue(
            validateKeyShape(id, value) is KeyShapeResult.Invalid,
            "$id should reject the value",
        )
    }

    private fun invalidError(result: KeyShapeResult): String =
        assertIs<KeyShapeResult.Invalid>(result).error

    // ─── the catalog ────────────────────────────────────────────────────────

    @Test
    fun listsTheCuratedAppServiceKeysProviderKeysLiveInTheProviderTable() {
        assertEquals(
            listOf(
                "DEEPGRAM_API_KEY",
                "TAVILY_API_KEY",
                "BRAVE_API_KEY",
                "EXA_API_KEY",
                "FIRECRAWL_API_KEY",
                "OLLAMA_API_KEY",
            ),
            AUTH_KEYS.map { it.id },
        )
        for (k in AUTH_KEYS) {
            assertTrue(k.label.isNotEmpty(), "${k.id} has a label")
            assertTrue(k.description.isNotEmpty(), "${k.id} has a description")
            assertTrue(k.docsUrl.startsWith("https://"), "${k.id} has a docs link")
        }
        // OPENROUTER_API_KEY graduated to the provider table (owner decision,
        // provider-keys interlude) — not curated anymore. The Google CSE
        // pair retired with its engine (search wave, 2026-09-20).
        assertFalse(isKnownAuthKey("OPENROUTER_API_KEY"))
        assertFalse(isKnownAuthKey("GOOGLE_SEARCH_API_KEY"), "the CSE pair is retired")
        assertFalse(isKnownAuthKey("GOOGLE_CSE_ID"))
    }

    @Test
    fun isKnownAuthKeyIsTrueForTheCatalogAndFalseForEverythingElse() {
        assertTrue(isKnownAuthKey("DEEPGRAM_API_KEY"))
        assertTrue(isKnownAuthKey("TAVILY_API_KEY"))
        assertTrue(isKnownAuthKey("BRAVE_API_KEY"))
        assertTrue(isKnownAuthKey("EXA_API_KEY"))
        assertTrue(isKnownAuthKey("FIRECRAWL_API_KEY"))
        assertTrue(isKnownAuthKey("OLLAMA_API_KEY"))
        assertFalse(isKnownAuthKey("OPENROUTER_API_KEY"))
        assertFalse(isKnownAuthKey("OPENAI_API_KEY"), "provider vars are a separate surface")
        assertFalse(isKnownAuthKey("FUTURE_PLANS_TOKEN"))
        assertFalse(isKnownAuthKey(""))
    }

    // ─── validateKeyShape (the 400 gate — curated keys) ─────────────────────

    @Test
    fun tavilyRequiresThePrefixAndALengthFloorPastIt() {
        assertOk("TAVILY_API_KEY", "tvly-abc123def456ghi78")
        assertRejected("TAVILY_API_KEY", "sk-or-v1-abcdefghij") // wrong family
        assertRejected("TAVILY_API_KEY", "tvly-") // prefix alone is a truncation
        assertRejected("TAVILY_API_KEY", "  ") // empty fails
    }

    @Test
    fun firecrawlRequiresThePrefixAndALengthFloorPastIt() {
        assertOk("FIRECRAWL_API_KEY", "fc-0123456789abcdef0123456789abcdef")
        assertRejected("FIRECRAWL_API_KEY", "tvly-abc123def456ghi78") // wrong family
        assertRejected("FIRECRAWL_API_KEY", "fc-") // prefix alone is a truncation
        assertRejected("FIRECRAWL_API_KEY", "fc-0123456789 abcdef0123") // whitespace
        assertRejected("FIRECRAWL_API_KEY", "  ") // empty fails
    }

    @Test
    fun braveHasNoPublicFormatSoA20CharTruncationGuardAndNoWhitespace() {
        assertOk("BRAVE_API_KEY", "b".repeat(40))
        assertRejected("BRAVE_API_KEY", "b".repeat(19)) // truncated paste
        assertRejected("BRAVE_API_KEY", "has whitespace here")
    }

    @Test
    fun deepgramHasNoPublicFormatSoA20CharTruncationGuardAndNoWhitespace() {
        assertOk("DEEPGRAM_API_KEY", "a".repeat(40))
        assertRejected("DEEPGRAM_API_KEY", "a".repeat(19)) // truncated paste
        assertRejected("DEEPGRAM_API_KEY", "a b c d e f g h i j k l m n o p q r s") // whitespace
    }

    @Test
    fun exaAcceptsWhitespaceFreeKeysWithoutAssumingAPrefix() {
        assertOk("EXA_API_KEY", "exa-test-12345678")
        assertRejected("EXA_API_KEY", "short")
        assertRejected("EXA_API_KEY", "exa key with spaces")
    }

    @Test
    fun ollamaHostedSearchUsesOrdinaryKeyPasteHygieneNotAModelUrl() {
        assertOk("OLLAMA_API_KEY", "  ollama-fake-key-123456  ")
        assertRejected("OLLAMA_API_KEY", "short")
        assertRejected("OLLAMA_API_KEY", "ollama fake key 123456")
        assertFalse(isKnownAuthKey("OLLAMA_BASE_URL"))
    }

    @Test
    fun trimsSurroundingPasteWhitespaceBeforeChecking() {
        assertOk("DEEPGRAM_API_KEY", "  ${"d".repeat(40)}  ")
    }

    @Test
    fun unknownIdsAreRejectedWithTheSupportedList() {
        val error = invalidError(validateKeyShape("SOMETHING_ELSE", "whatever"))
        assertTrue(
            Regex("SOMETHING_ELSE.*DEEPGRAM_API_KEY").containsMatchIn(error),
            "the error names the unknown id and the supported list",
        )
    }

    // ─── genericProviderKeyGuard (model-provider keys — paste hygiene) ──────

    @Test
    fun genericGuardAcceptsAny12CharWhitespaceFreeValueFamiliesVary() {
        assertEquals(KeyShapeResult.Ok, genericProviderKeyGuard("OPENROUTER_API_KEY", "sk-or-v1-abc123"))
        assertEquals(KeyShapeResult.Ok, genericProviderKeyGuard("OPENAI_API_KEY", "whaterver-value-here"))
        assertEquals(KeyShapeResult.Ok, genericProviderKeyGuard("HF_TOKEN", "hf_xxxxxxxx9999"))
    }

    @Test
    fun genericGuardRejectsTruncationsAndWhitespaceTheOnlyGuards() {
        val short = genericProviderKeyGuard("ZAI_API_KEY", "short")
        assertIs<KeyShapeResult.Invalid>(short)
        assertTrue(Regex("at least 12").containsMatchIn(short.error))
        assertTrue(genericProviderKeyGuard("OPENAI_API_KEY", "has whitespace now") is KeyShapeResult.Invalid)
        assertTrue(genericProviderKeyGuard("OPENAI_API_KEY", "   ") is KeyShapeResult.Invalid)
    }

    @Test
    fun genericGuardTrimsBeforeChecking() {
        assertTrue(genericProviderKeyGuard("OPENROUTER_API_KEY", "  sk-or-v1-xyz999  ") is KeyShapeResult.Ok)
    }

    // ─── maskKey (plaintext never leaves) ───────────────────────────────────

    @Test
    fun maskShowsTheLastFourOnly() {
        assertEquals("…1234", maskKey("sk-or-v1-abcdefgh1234"))
    }

    @Test
    fun maskNeverRevealsADegenerateShortValueInFull() {
        assertEquals("…ab", maskKey("ab"))
        assertEquals("…abcd", maskKey("abcd"))
        assertEquals("…bcde", maskKey("abcde"))
    }

    @Test
    fun maskTrimsBeforeMasking() {
        assertEquals("…yzw9", maskKey("  sk-or-v1-xyzw9  "))
    }
}

package ai.learnharness.core.service

import ai.learnharness.core.contracts.CLAUDE_CODE_PROVIDER
import ai.learnharness.core.support.FakeAuthStore
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/server-keys.test.ts` — the keys composition
 * (auth-keys wave, 2026-09-19): env-reflecting store + env-wins precedence +
 * the masked status view. Owner decisions pinned here:
 *  - real env always wins; a PUT to an env-owned var persists to the file
 *    but never overwrites the env copy (status reports shadowedByEnv);
 *  - saves/deletes take effect immediately (file + env together);
 *  - unknown file vars are preserved and surfaced, never editable.
 *
 * PORT ADAPTATIONS (same assertions, Kotlin seams):
 *  - The reference redirects `LH_AUTH_FILE` to a tmp dir and sets the process
 *    env BEFORE the module import, so the module-load boot snapshot sees the
 *    real env. commonMain has no `process.env` or module-load hook, so every
 *    test recreates the same boot world in `setUp()`: [FakeAuthStore] holds the
 *    pre-boot file, [AuthEnvironment] the live env, the boot record is cleared
 *    and [initAuthEnv] runs explicitly. Tests are therefore independent even
 *    though the reference file is one ordered module-level sequence.
 *  - `externalCliEnv()` is not ported to commonMain; the test helper below is
 *    the literal `reference/src/core/auth-env.ts` projection (drop fill-gap
 *    names not owned by the real env), so those assertions stay meaningful.
 *  - All values are throwaway test strings — never real secrets.
 *
 * The `providerKeyPresent` gate group has no counterpart in
 * `server-keys.test.ts`; it pins the branches of the ported gate
 * (`providerKeyPresent`) plus the reference's claude-code gate pinned in
 * `model-catalog.test.ts`. It is kept here because the keys gate is this
 * module's surface (see the task's custom-keyless/subscription checklist).
 */
class KeysTest {

    private val envOwned = "sk-or-v1-envvalue99"

    private lateinit var auth: FakeAuthStore

    // Connection seams are process-wide in the port; save and restore them so
    // one test's override never leaks into the next suite.
    private lateinit var savedIsSubscriptionProvider: (String?) -> Boolean
    private lateinit var savedSubscriptionConnected: (String) -> Boolean
    private lateinit var savedConnectionBackgroundAllowed: (String?) -> Boolean
    private lateinit var savedCustomProviderAvailable: () -> Boolean
    private lateinit var savedClaudeCodeAvailable: () -> Boolean

    @BeforeTest
    fun setUp() {
        savedIsSubscriptionProvider = ConnectionSeams.isSubscriptionProvider
        savedSubscriptionConnected = ConnectionSeams.subscriptionConnected
        savedConnectionBackgroundAllowed = ConnectionSeams.connectionBackgroundAllowed
        savedCustomProviderAvailable = ConnectionSeams.customProviderAvailable
        savedClaudeCodeAvailable = ConnectionSeams.claudeCodeAvailable

        // The file BEFORE first boot: a shadowed OpenRouter (env will differ)
        // + an unknown var that must survive every write and surface as a
        // generic row.
        auth = FakeAuthStore(
            linkedMapOf(
                "OPENROUTER_API_KEY" to "sk-or-v1-filefilefile",
                "FUTURE_PLANS_TOKEN" to "opaque-plans-token",
            ),
        )
        // Real env (set before the boot snapshot):
        AuthEnvironment.replace(mapOf("OPENROUTER_API_KEY" to envOwned))
        // The boot snapshot is process-global; reset it so each test starts
        // from the reference's pre-import state.
        authEnvRecord().realEnv.clear()
        authEnvRecord().fillGap.clear()
        ServiceRuntime.authStore = auth
        initAuthEnv()

        ConnectionSeams.isSubscriptionProvider = { false }
        ConnectionSeams.subscriptionConnected = { false }
        ConnectionSeams.connectionBackgroundAllowed = { true }
        ConnectionSeams.customProviderAvailable = { false }
        ConnectionSeams.claudeCodeAvailable = { false }
    }

    @AfterTest
    fun tearDown() {
        ConnectionSeams.isSubscriptionProvider = savedIsSubscriptionProvider
        ConnectionSeams.subscriptionConnected = savedSubscriptionConnected
        ConnectionSeams.connectionBackgroundAllowed = savedConnectionBackgroundAllowed
        ConnectionSeams.customProviderAvailable = savedCustomProviderAvailable
        ConnectionSeams.claudeCodeAvailable = savedClaudeCodeAvailable

        ServiceRuntime.authStore = null
        AuthEnvironment.replace(emptyMap())
        authEnvRecord().realEnv.clear()
        authEnvRecord().fillGap.clear()
    }

    /**
     * The reference's `externalCliEnv()` (`core/auth-env.ts`): external CLIs
     * own their authentication, so file-only fill-gap injections are dropped.
     * Not ported to commonMain — mirrored here as the test's oracle.
     */
    private fun externalCliEnv(): Map<String, String?> {
        val result = AuthEnvironment.snapshot().toMutableMap()
        val record = authEnvRecord()
        for (name in record.fillGap) {
            if (name !in record.realEnv) result.remove(name)
        }
        return result
    }

    private fun statusOf(id: String): AuthKeyStatus {
        val row = keyStatuses().find { it.id == id }
        assertNotNull(row, "$id must have a status row")
        return row
    }

    // ─── boot fill-gap + precedence ─────────────────────────────────────────

    @Test
    fun envOwnedVarEnvWinsShadowReportedFileCopyKept() {
        val row = statusOf("OPENROUTER_API_KEY")
        assertEquals("env", row.source)
        assertTrue(row.shadowedByEnv, "file value differs from the env value")
        assertEquals("…ue99 (19 chars)", row.masked)
        assertEquals("sk-or-v1-filefilefile", auth.authVars()["OPENROUTER_API_KEY"], "file copy untouched")
        assertEquals(envOwned, externalCliEnv()["OPENROUTER_API_KEY"], "external CLIs retain launch-env ownership")
    }

    @Test
    fun unknownFileVarIsFillGappedIntoEnvAndSurfacedAsAGenericRow() {
        assertEquals(
            "opaque-plans-token",
            AuthEnvironment.get("FUTURE_PLANS_TOKEN"),
            "reflected at boot",
        )
        assertNull(
            externalCliEnv()["FUTURE_PLANS_TOKEN"],
            "external CLIs exclude unknown file-only injections too",
        )
        val row = statusOf("FUTURE_PLANS_TOKEN")
        assertNull(row.info, "no curated form")
        assertEquals("file", row.source)
        assertTrue(row.present)
    }

    @Test
    fun absentCuratedKeysAreNotPresentWithSourceNone() {
        val row = statusOf("DEEPGRAM_API_KEY")
        assertFalse(row.present)
        assertEquals("none", row.source)
        assertNull(row.masked)
        assertNotNull(row.info, "catalog metadata still present for the page form")
    }

    @Test
    fun keyValueResolvesEnvFirst() {
        assertEquals(envOwned, keyValue("OPENROUTER_API_KEY"))
        assertEquals("opaque-plans-token", keyValue("FUTURE_PLANS_TOKEN"))
        assertNull(keyValue("DEEPGRAM_API_KEY"))
    }

    // ─── saveKey / deleteKey (immediate effect, no restart) ─────────────────

    @Test
    fun saveReflectsIntoEnvAndFileFillGapSet() {
        val value = "d".repeat(40) // throwaway, ≥ Deepgram floor
        val ok = assertIs<SaveKeyResult.Ok>(saveKey("DEEPGRAM_API_KEY", value))
        assertEquals(value, AuthEnvironment.get("DEEPGRAM_API_KEY"), "env updated immediately")
        assertNull(externalCliEnv()["DEEPGRAM_API_KEY"])
        assertEquals(value, auth.authVars()["DEEPGRAM_API_KEY"], "file updated")
        assertEquals(
            "file",
            ok.status.source,
            "the reflected copy is the store's — the file is its origin of truth",
        )
        assertFalse(ok.status.shadowedByEnv)
    }

    @Test
    fun saveToAnEnvOwnedVarUpdatesTheFileButNeverOverwritesTheEnv() {
        val ok = assertIs<SaveKeyResult.Ok>(
            saveKey("OPENROUTER_API_KEY", "sk-or-v1-newvalue12345"),
        )
        assertEquals(envOwned, AuthEnvironment.get("OPENROUTER_API_KEY"), "real env untouched")
        assertEquals(
            envOwned,
            externalCliEnv()["OPENROUTER_API_KEY"],
            "saving a shadowed key cannot remove real env ownership",
        )
        assertEquals(
            "sk-or-v1-newvalue12345",
            auth.authVars()["OPENROUTER_API_KEY"],
            "file updated for later",
        )
        assertTrue(ok.status.shadowedByEnv)
    }

    @Test
    fun badShapeIsRejectedWithNothingStoredOrReflected() {
        val value = "d".repeat(40)
        // The reference's accumulated state: a good key is already saved.
        assertIs<SaveKeyResult.Ok>(saveKey("DEEPGRAM_API_KEY", value))
        val before = auth.authVars()
        val invalid = assertIs<SaveKeyResult.Invalid>(saveKey("DEEPGRAM_API_KEY", "short"))
        assertTrue(Regex("at least 20").containsMatchIn(invalid.error))
        assertEquals(before, auth.authVars())
        assertEquals(value, AuthEnvironment.get("DEEPGRAM_API_KEY"))
    }

    @Test
    fun unknownIdIsRejectedWithTheSupportedList() {
        val invalid = assertIs<SaveKeyResult.Invalid>(
            saveKey("FUTURE_PLANS_TOKEN", "anything-at-all-here"),
        )
        assertTrue(invalid.error.contains("FUTURE_PLANS_TOKEN"))
    }

    @Test
    fun deleteRemovesEnvAndFileForFillGapVars() {
        val value = "d".repeat(40)
        assertIs<SaveKeyResult.Ok>(saveKey("DEEPGRAM_API_KEY", value))
        val row = assertNotNull(deleteKey("DEEPGRAM_API_KEY"))
        assertFalse(row.present)
        assertNull(AuthEnvironment.get("DEEPGRAM_API_KEY"), "env copy was ours — removed")
        assertFalse("DEEPGRAM_API_KEY" in auth.authVars())
    }

    @Test
    fun deleteOfAnEnvOwnedVarRemovesTheFileButTheEnvRemains() {
        assertIs<SaveKeyResult.Ok>(
            saveKey("OPENROUTER_API_KEY", "sk-or-v1-newvalue12345"),
        )
        val row = assertNotNull(deleteKey("OPENROUTER_API_KEY"))
        assertEquals("env", row.source)
        assertTrue(row.present, "still live from the real env")
        assertFalse(row.shadowedByEnv, "nothing left in the file to shadow")
        assertEquals(envOwned, AuthEnvironment.get("OPENROUTER_API_KEY"))
    }

    @Test
    fun rerunningInitAuthEnvIsIdempotentAndDeletedVarsNeverResurrect() {
        assertIs<SaveKeyResult.Ok>(saveKey("DEEPGRAM_API_KEY", "d".repeat(40)))
        deleteKey("DEEPGRAM_API_KEY")
        initAuthEnv()
        assertNull(AuthEnvironment.get("DEEPGRAM_API_KEY"), "file entry gone → no re-fill")
    }

    // ─── model-provider keys (provider-keys interlude) ──────────────────────

    @Test
    fun absentProviderKeysDoNotSpamStatusRowsTheDropdownIsDiscovery() {
        val rows = keyStatuses().map { it.id }
        assertFalse(rows.contains("OPENAI_API_KEY"), "never saved → no row")
        assertFalse(rows.contains("ZAI_API_KEY"))
    }

    @Test
    fun saveViaProviderEnvVarUsesTheGenericGuardAndReflectsImmediately() {
        val value = "sk-throwaway-openai-0123456789" // never a real secret
        assertIs<SaveKeyResult.Ok>(saveKey("OPENAI_API_KEY", value))
        assertEquals(value, AuthEnvironment.get("OPENAI_API_KEY"), "env updated immediately")
        assertEquals(value, auth.authVars()["OPENAI_API_KEY"], "file updated")
        val row = statusOf("OPENAI_API_KEY")
        assertTrue(row.present)
        assertEquals("file", row.source, "fill-gap reflection — origin is the store")
    }

    @Test
    fun providerTruncationsAndWhitespaceAreRejectedPasteHygieneOnly() {
        assertIs<SaveKeyResult.Invalid>(saveKey("OPENAI_API_KEY", "short"))
        assertIs<SaveKeyResult.Invalid>(saveKey("OPENAI_API_KEY", "has whitespace now"))
        // no family check anymore — any ≥12-char token passes
        assertIs<SaveKeyResult.Ok>(saveKey("OPENROUTER_API_KEY", "not-sk-or-but-12chars"))
    }

    @Test
    fun isWritableAuthKeyCoversCuratedAndProviderEnvVarsButNotUnknown() {
        assertTrue(isWritableAuthKey("DEEPGRAM_API_KEY"))
        assertTrue(isWritableAuthKey("OPENROUTER_API_KEY"))
        assertTrue(isWritableAuthKey("OPENAI_API_KEY"))
        assertFalse(isWritableAuthKey("FUTURE_PLANS_TOKEN"))
        assertFalse(isWritableAuthKey("ANTHROPIC_AUTH_TOKEN"), "anthropic alternates stay env-only")
    }

    @Test
    fun deleteOfAProviderKeyClearsEnvAndFile() {
        assertIs<SaveKeyResult.Ok>(
            saveKey("OPENAI_API_KEY", "sk-throwaway-openai-0123456789"),
        )
        assertIs<SaveKeyResult.Ok>(saveKey("OPENROUTER_API_KEY", "not-sk-or-but-12chars"))
        deleteKey("OPENAI_API_KEY")
        assertNull(AuthEnvironment.get("OPENAI_API_KEY"))
        assertFalse("OPENAI_API_KEY" in auth.authVars())
        // cleanup the openrouter save from the guard test too
        deleteKey("OPENROUTER_API_KEY")
        assertFalse("OPENROUTER_API_KEY" in auth.authVars())
    }

    // ─── resolveKeyStatuses (pure projection) ───────────────────────────────

    @Test
    fun sameValueInEnvAndFileIsNotShadowedRedundantNotMisleading() {
        val value = "BSA-same-value-throwaway-01234"
        val row = resolveKeyStatuses(
            fileVars = mapOf("BRAVE_API_KEY" to value),
            env = mapOf("BRAVE_API_KEY" to value),
            realEnv = setOf("BRAVE_API_KEY"),
        ).find { it.id == "BRAVE_API_KEY" }
        assertNotNull(row, "the curated id is always in the projection")
        assertEquals("env", row.source)
        assertFalse(row.shadowedByEnv, "same value both places: redundant, not shadowed")
    }

    // ─── providerKeyPresent (the keys gate) ─────────────────────────────────
    //
    // The gate reads through keyValue — the SAME env-first lookup pi-ai
    // performs at every request — so an env-shadowed key counts as present.

    @Test
    fun providerKeyPresentReadsTheProvidersKeyEnvFirst() {
        assertFalse(providerKeyPresent("openai"))
        AuthEnvironment.set("OPENAI_API_KEY", "sk-test-env-key-1234567890")
        try {
            assertTrue(providerKeyPresent("openai"))
        } finally {
            AuthEnvironment.delete("OPENAI_API_KEY")
        }
        // File-only keys count too (the same fallback keyValue performs).
        auth.setAuthVar("OPENAI_API_KEY", "sk-test-file-key-1234567890")
        try {
            assertTrue(providerKeyPresent("openai"))
        } finally {
            auth.deleteAuthVar("OPENAI_API_KEY")
        }
        // Providers absent from AUTH_PROVIDER_KEYS take no key at all:
        // nothing to gate, present by definition.
        assertTrue(providerKeyPresent("not-a-provider"))
    }

    @Test
    fun customProviderGateIsTheAvailabilitySeamNotAStoredKey() {
        ConnectionSeams.customProviderAvailable = { false }
        assertFalse(providerKeyPresent(CUSTOM_PROVIDER.id))
        ConnectionSeams.customProviderAvailable = { true }
        // Keyless local servers are allowed: availability is the whole gate.
        assertNull(keyValue(CUSTOM_PROVIDER.envVar), "no custom key stored")
        assertTrue(providerKeyPresent(CUSTOM_PROVIDER.id))
    }

    @Test
    fun claudeCodeGateRequiresTheInstallationOptInSeam() {
        ConnectionSeams.claudeCodeAvailable = { false }
        assertFalse(providerKeyPresent(CLAUDE_CODE_PROVIDER))
        ConnectionSeams.claudeCodeAvailable = { true }
        assertTrue(providerKeyPresent(CLAUDE_CODE_PROVIDER))
    }

    @Test
    fun subscriptionProviderGateReadsTheConnectedSeam() {
        ConnectionSeams.isSubscriptionProvider = { it == "chatgpt" }
        ConnectionSeams.subscriptionConnected = { false }
        assertFalse(providerKeyPresent("chatgpt"))
        ConnectionSeams.subscriptionConnected = { it == "chatgpt" }
        assertTrue(providerKeyPresent("chatgpt"))
    }
}

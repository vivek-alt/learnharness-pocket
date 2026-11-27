package ai.learnharness.core.service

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
 * LH_IGNORE_ENV_KEYS=1 — the fresh-user switch (owner, interlude,
 * 2026-09-22): env keys invisible app-wide; only auth.json counts.
 *
 * The reference file is deliberately its OWN PROCESS under node:test: the
 * switch is BOOT-TIME (initAuthEnv deletes the managed env vars once per
 * process), so the switched boot can only be pinned in a process that
 * starts with the switch set. The UNSET behavior (env wins, fill-gap,
 * shadow semantics) is pinned byte-for-byte by tests/server-keys.test.ts
 * ([KeysTest] here) — that file IS the visible case; this file is the
 * hidden one.
 *
 * The engine path is the critical subtlety this file pins: pi-ai reads
 * provider keys from process.env NATIVELY at every request, so the switch
 * works by DELETING the vars from the process — assert the deletion
 * directly, because that is what a fresh user's engines see. In the
 * commonMain port engines read [AuthEnvironment], the platform-installed
 * live env view, so that is this file's "process.env".
 *
 * PORT ADAPTATIONS (same assertions, Kotlin seams):
 *  - commonMain has no `process.env`, no module-load hook and no
 *    `LH_AUTH_FILE`: [FakeAuthStore] is the pre-boot auth.json and
 *    [AuthEnvironment] the live env. Each test's [setUp] recreates the
 *    reference's pre-import world (the stripped inherited catalog vars are
 *    exactly the three vars installed here) and runs [initAuthEnv]
 *    explicitly. Tests are therefore independent even though the reference
 *    file is one ordered module-level sequence; the re-init test still calls
 *    [initAuthEnv] itself to pin idempotence.
 *  - All values are throwaway test strings — never real secrets.
 */
class FreshEnvKeysTest {

    private val fileOpenAi = "sk-file-fresh-file-fresh"

    private lateinit var auth: FakeAuthStore

    @BeforeTest
    fun setUp() {
        // The file BEFORE first boot: one file-only key.
        auth = FakeAuthStore(linkedMapOf("OPENAI_API_KEY" to fileOpenAi))
        // The env the switch must hide — set BEFORE the boot:
        //  - an env-ONLY provider key (the engine-path specimen)
        //  - the SAME var the file holds (the collision specimen: under the
        //    switch the FILE value must win, and the env copy must be deleted)
        // plus THE SWITCH, exactly how the launcher boots.
        AuthEnvironment.replace(
            mapOf(
                "LH_IGNORE_ENV_KEYS" to "1",
                "OPENROUTER_API_KEY" to "sk-or-env-env-env",
                "OPENAI_API_KEY" to "sk-openai-env-env-env",
            ),
        )
        // The boot record is process-global; reset it so each test starts
        // from the reference's pre-import state.
        authEnvRecord().realEnv.clear()
        authEnvRecord().fillGap.clear()
        ServiceRuntime.authStore = auth
        // Module init runs the boot deletion + fill-gap.
        initAuthEnv()
    }

    @AfterTest
    fun tearDown() {
        ServiceRuntime.authStore = null
        AuthEnvironment.replace(emptyMap())
        authEnvRecord().realEnv.clear()
        authEnvRecord().fillGap.clear()
    }

    @Test
    fun theSwitchReadsLiveTheLauncherExportsItBeforeBoot() {
        assertEquals(true, envKeysIgnored())
    }

    @Test
    fun theEnginePathEnvOnlyKeysAreDeletedFromTheProcess() {
        // pi-ai's native per-request env resolution finds nothing.
        assertNull(
            AuthEnvironment.get("OPENROUTER_API_KEY"),
            "deleted from process.env at boot",
        )
    }

    @Test
    fun theEnvCopyOfAFileBackedVarIsDeletedAndTheFileValueFillsTheEnv() {
        assertEquals(
            fileOpenAi,
            AuthEnvironment.get("OPENAI_API_KEY"),
            "the env copy died; the fill-gap reflected the file value",
        )
        assertEquals(fileOpenAi, auth.authVars()["OPENAI_API_KEY"])
    }

    @Test
    fun keyValueEnvKeysInvisibleFileKeysVisibleAndPostBootReintroductionStaysInvisible() {
        assertNull(keyValue("OPENROUTER_API_KEY"), "env key invisible under the switch")
        assertEquals(fileOpenAi, keyValue("OPENAI_API_KEY"), "file key visible")
        // A stray consumer re-sets an env key AFTER boot: the seam still
        // ignores it (the deletion is boot-time; the read guard is live).
        AuthEnvironment.set("OPENROUTER_API_KEY", "sk-or-reintroduced-late")
        try {
            assertNull(
                keyValue("OPENROUTER_API_KEY"),
                "reintroduced env key stays invisible to the seam",
            )
        } finally {
            AuthEnvironment.delete("OPENROUTER_API_KEY")
        }
    }

    @Test
    fun unsetSwitchIsTodaysEnvWinsBehaviorTheReadSeamLiveChecked() {
        // The dynamic half of the seam: WITHOUT the switch, keyValue reads
        // env first — today's behavior, byte-for-byte (the boot-snapshot
        // half is pinned in [KeysTest], the visible case).
        AuthEnvironment.delete("LH_IGNORE_ENV_KEYS")
        AuthEnvironment.set("OPENROUTER_API_KEY", "sk-or-env-wins")
        try {
            assertEquals(
                "sk-or-env-wins",
                keyValue("OPENROUTER_API_KEY"),
                "env wins without the switch",
            )
            assertEquals(
                fileOpenAi,
                keyValue("OPENAI_API_KEY"),
                "file is the fallback without the switch",
            )
        } finally {
            AuthEnvironment.delete("OPENROUTER_API_KEY")
            AuthEnvironment.set("LH_IGNORE_ENV_KEYS", "1")
        }
    }

    @Test
    fun theStatusViewIsTheFreshMachinesFileSourcesOnlyNoEnvRowsNoShadowing() {
        val rows = keyStatuses()
        val openai = rows.find { it.id == "OPENAI_API_KEY" }
        assertNotNull(openai, "the file-backed provider key has a row")
        assertTrue(openai.present)
        assertEquals("file", openai.source, "realEnv is empty under the switch — nothing reports as env")
        assertFalse(openai.shadowedByEnv)
        assertFalse(
            rows.any { it.id == "OPENROUTER_API_KEY" },
            "the env-only key is gone everywhere — no row",
        )
        assertFalse(
            rows.any { it.source == "env" },
            "no env-owned key under the switch",
        )
    }

    @Test
    fun aFreshUserCanAddKeysMidSessionSaveReflectsFileToEnvEnginesSeeItNoRestart() {
        val result = saveKey("ZAI_API_KEY", "zai-fresh-sim-key-1234567890")
        assertIs<SaveKeyResult.Ok>(result)
        assertEquals(
            "zai-fresh-sim-key-1234567890",
            auth.authVars()["ZAI_API_KEY"],
            "persisted to the file",
        )
        assertEquals(
            "zai-fresh-sim-key-1234567890",
            AuthEnvironment.get("ZAI_API_KEY"),
            "reflected into env for pi-ai",
        )
        val row = keyStatuses().find { it.id == "ZAI_API_KEY" }
        assertNotNull(row)
        assertEquals("file", row.source, "the status honestly reports the file as the source")
        // and DELETE removes both (fill-gap semantics hold under the switch)
        deleteKey("ZAI_API_KEY")
        assertNull(AuthEnvironment.get("ZAI_API_KEY"))
        assertNull(auth.authVars()["ZAI_API_KEY"])
    }

    @Test
    fun rerunningInitAuthEnvIsIdempotentDeletedEnvKeysNeverResurrect() {
        AuthEnvironment.set("OPENROUTER_API_KEY", "sk-or-zombie")
        initAuthEnv()
        assertNull(
            AuthEnvironment.get("OPENROUTER_API_KEY"),
            "a reintroduced env key is re-deleted",
        )
        assertEquals(
            fileOpenAi,
            AuthEnvironment.get("OPENAI_API_KEY"),
            "the file reflection survives re-init",
        )
    }
}

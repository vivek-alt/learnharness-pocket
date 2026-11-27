package ai.learnharness.core.agent

import ai.learnharness.core.agent.tools.PathOps
import ai.learnharness.core.agent.tools.isSensitivePath
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/provider-tracing.test.ts` — the portable
 * secret-exclusion policy.
 *
 * The reference suite is a Next.js **build-output tracing** check: it imports
 * `next.config.ts`, Next's compiled `picomatch`, and `makeIgnoreFn`, then
 * asserts how the standalone payload's `outputFileTracingExcludes` /
 * `outputFileTracingIncludes` globs treat data directories, dependency
 * suffixes, and credential files.
 *
 * The Android port has no Next build, no standalone output-file tracing
 * config, and no picomatch dependency — there is nothing to trace. What DOES
 * survive is the policy those globs exist to enforce: credential stores and
 * secret files must never enter an agent-visible surface, while ordinary
 * dependency files whose names merely CONTAIN a data-ish substring must not be
 * swept up. The Android port enforces that policy at runtime in
 * [isSensitivePath] (the file-tool credential denylist), so this suite pins the
 * same secret names against the surface that actually exists.
 *
 * ADAPTATIONS:
 * - The reference's “data directory” exclusion is the INVERSE policy in the
 *   Android port: learner notes/data stay readable, and only credentials are
 *   denied. `data/canary.json` is therefore asserted NON-sensitive (the
 *   reference asserts it IS excluded from the Next payload) — documented in
 *   [dependencyLookalikesAreNotTreatedAsDataOrSecrets].
 * - The reference's `chatgpt-credentials.json*` / `xai-credentials.json*`
 *   suffix globs also exclude arbitrary `.fixture.tmp` suffixes. Android's
 *   temp rule is writer-exact (`.auth.json.tmp-<digits>` and the three
 *   subscription UUID temp names), so arbitrary suffixes are NOT sensitive.
 *   [writerExactCredentialTempsAreDeniedArbitrarySuffixesAreNot] pins that.
 * - The Next matcher (`picomatch` contains/dot/windows), `makeIgnoreFn`, the
 *   `outputFileTracingExcludes` exact list, and the Turbopack closure include
 *   list have no Kotlin counterpart and are SKIPPED.
 */
class ProviderTracingTest {

    private val posixRoot = "/build/learnharness"
    private val windowsRoot = "C:\\build\\learnharness"

    private var savedWindows: Boolean = false

    @BeforeTest
    fun capturePathFlavor() {
        savedWindows = PathOps.windows
    }

    @AfterTest
    fun restorePathFlavor() {
        PathOps.windows = savedWindows
    }

    private fun join(root: String, windows: Boolean, relative: String): String =
        root + (if (windows) "\\" else "/") +
            (if (windows) relative.replace("/", "\\") else relative)

    private fun sensitive(root: String, windows: Boolean, relative: String): Boolean {
        PathOps.windows = windows
        val authFile = join(root, windows, "auth.json")
        return isSensitivePath(join(root, windows, relative), home = root, authFile = authFile)
    }

    @Test
    fun excludesEveryCredentialFileTheTracingPolicyNames() {
        for (windows in listOf(false, true)) {
            val root = if (windows) windowsRoot else posixRoot
            for (relative in listOf(
                "auth.json",
                ".env",
                ".env.local",
                "chatgpt-credentials.json",
                "github-copilot-credentials.json",
                "xai-credentials.json",
            )) {
                assertTrue(sensitive(root, windows, relative), relative)
            }
            // The home denylist (credential stores, browser profiles, keys)
            // is the runtime equivalent of the build-payload exclusions.
            assertTrue(sensitive(root, windows, ".ssh/id_rsa"), ".ssh/id_rsa")
            assertTrue(sensitive(root, windows, ".aws/credentials"), ".aws/credentials")
            assertTrue(sensitive(root, windows, ".config/gcloud/credentials.db"), "gcloud credentials")
        }
    }

    @Test
    fun dependencyLookalikesAreNotTreatedAsDataOrSecrets() {
        for (windows in listOf(false, true)) {
            val root = if (windows) windowsRoot else posixRoot
            for (relative in listOf(
                "node_modules/gcp-metadata/build/src/index.js",
                "node_modules/form-data/lib/form_data.js",
                "node_modules/@swc/helpers/_/_ts_metadata.js",
                "node_modules/@swc/helpers/_/_ts_metadata/index.js",
                "node_modules/somedata/runtime.js",
                "node_modules/unrelated/runtime.js",
            )) {
                assertFalse(sensitive(root, windows, relative), relative)
            }
            // Learner data is readable by design in the Android port (the
            // reference excludes it from a distributable build payload).
            assertFalse(sensitive(root, windows, "data/canary.json"), "learner data stays readable")
            assertFalse(sensitive(root, windows, "nested/data/private.json"), "learner data stays readable")
        }
    }

    @Test
    fun writerExactCredentialTempsAreDeniedArbitrarySuffixesAreNot() {
        for (windows in listOf(false, true)) {
            val root = if (windows) windowsRoot else posixRoot
            assertTrue(sensitive(root, windows, ".auth.json.tmp-1234"), "auth atomic temp")
            assertTrue(
                sensitive(
                    root,
                    windows,
                    "chatgpt-credentials.json.123e4567-e89b-42d3-a456-426614174000.tmp",
                ),
                "subscription atomic temp",
            )
            // The reference's suffix globs also cover these; Android's temp
            // rule is writer-exact, so they are not credentials.
            for (relative in listOf(
                "chatgpt-credentials.json.fixture.tmp",
                "github-copilot-credentials.json.fixture.tmp",
                "xai-credentials.json.fixture.tmp",
            )) {
                assertFalse(sensitive(root, windows, relative), relative)
            }
        }
    }

    @Test
    fun theSecretSetIsExactAndDoesNotSweepSimilarNames() {
        for (windows in listOf(false, true)) {
            val root = if (windows) windowsRoot else posixRoot
            for (relative in listOf(
                "notes/.envrc",
                "notes/environment.md",
                "notes/auth.json.md",
                "notes/chatgpt-credentials.json.md",
                "notes/credentials.md",
            )) {
                assertFalse(sensitive(root, windows, relative), relative)
            }
        }
    }
}

package ai.learnharness.core.service

import org.junit.Ignore
import kotlin.test.Test

/**
 * Port of `reference/tests/job-write-integration.test.ts`.
 *
 * SKIPPED (fs store): this suite is an integration test of the filesystem job
 * adapter (`src/store/jobs.ts` + `atomic-write.ts`), not of core law. It mocks
 * `fs.renameSync` to throw `EPERM` under a faked `win32` platform and asserts
 * the adapter's Windows behavior: native records retry the held rename and
 * fall back to an in-place write (two `console.warn`s), while plugin /
 * plugin-linked records fail atomically after the retries without announcing
 * or truncating. `android/data`'s job adapter is not compiled by this harness,
 * and `core/service/JobDelivery.kt` owns the *delivery* pipeline only — it
 * never writes job files or emits `jobs-changed` (the data layer has no event
 * bus; `android/data` README §7). There is no commonMain seam to observe, so
 * inventing an in-memory stand-in here would pin the stand-in, not the port.
 *
 * What the reference pins (kept as the checklist for the data adapter):
 *   - native create/update retain the modeled Windows in-place compatibility
 *     fallback: reads see `running` then `done`, the held rename is retried
 *     more than twice, exactly two warnings, and `jobs-changed` fires once per
 *     landed write (`["native", "native"]`).
 *   - plugin, plugin+metadata, and research+metadata records throw `EPERM`
 *     from both `updateJob` and `createJob` after the retries, emit no
 *     `jobs-changed`, leave the original file byte-identical, leave no
 *     `strict-new` jobs, and leave no `.tmp-*` leftovers.
 */
class JobWriteIntegrationTest {

    @Ignore
    @Test
    fun nativeJobCreationAndUpdatesRetainTheModeledWindowsInPlaceCompatibilityFallback() {
        // BLOCKED (fs store): the assertions live in the Windows EPERM retry
        // and in-place fallback of the data-layer job adapter (see class doc).
        // Core has no job-file writer to drive.
    }

    @Ignore
    @Test
    fun pluginAndPluginLinkedNativeJobsFailAtomicallyAfterWindowsRetriesNeverAnnounceOrTruncate() {
        // BLOCKED (fs store): atomic multi-step failure (original file
        // untouched, no temp leftovers, zero announcements) is the data-layer
        // adapter's contract; core has no job-file writer to drive.
    }
}

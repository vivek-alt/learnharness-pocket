package ai.learnharness.core.settings

import ai.learnharness.core.contracts.ThinkingLevel
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Port of `reference/tests/thinking-default.test.ts` — the default-order
 * resolution, client-side: the UI populates a fresh model pick's thinking
 * level with the SAME level the engine build runs for an unset record — the
 * first DEFAULT_THINKING_ORDER entry the model supports. Pinned against the
 * server's defaultThinkingLevel semantics.
 */
class ThinkingDefaultTest {

    private fun tl(vararg levels: ThinkingLevel): List<ThinkingLevel> = levels.toList()

    // ─── defaultOrderLevel — the ordering's first supported ──────────────────

    @Test
    fun aReasoningModelTakingTheLaddersHeadMediumResolvesMedium() {
        assertEquals(
            ThinkingLevel.MEDIUM,
            defaultOrderLevel(tl(ThinkingLevel.MINIMAL, ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH)),
        )
    }

    @Test
    fun aModelWithoutMediumFallsToTheNextOrderEntryItSupports() {
        // order: medium, low, high, minimal, xhigh, max — low wins here
        assertEquals(
            ThinkingLevel.LOW,
            defaultOrderLevel(tl(ThinkingLevel.MINIMAL, ThinkingLevel.LOW, ThinkingLevel.HIGH)),
        )
        assertEquals(
            ThinkingLevel.HIGH,
            defaultOrderLevel(tl(ThinkingLevel.HIGH, ThinkingLevel.XHIGH, ThinkingLevel.MAX)),
        )
    }

    @Test
    fun aNonReasoningModelPiReportsExactlyOffResolvesOff() {
        assertEquals(ThinkingLevel.OFF, defaultOrderLevel(tl(ThinkingLevel.OFF)))
    }

    @Test
    fun emptySupportResolvesOffTheServersFallbackNeverCrashes() {
        assertEquals(ThinkingLevel.OFF, defaultOrderLevel(tl()))
    }

    @Test
    fun theFullLadderResolvesItsHead() {
        val full = tl(
            ThinkingLevel.OFF,
            ThinkingLevel.MINIMAL,
            ThinkingLevel.LOW,
            ThinkingLevel.MEDIUM,
            ThinkingLevel.HIGH,
            ThinkingLevel.XHIGH,
            ThinkingLevel.MAX,
        )
        assertEquals(DEFAULT_THINKING_ORDER[0], defaultOrderLevel(full))
    }

    // ─── populateLevel — an explicit pick always rides; absence populates ────

    @Test
    fun aSupportedExplicitLevelRidesUnchanged() {
        assertEquals(
            ThinkingLevel.HIGH,
            populateLevel(ThinkingLevel.HIGH, tl(ThinkingLevel.LOW, ThinkingLevel.HIGH)),
        )
    }

    @Test
    fun anUnsupportedExplicitLevelStillRidesTheWriteClampsServerSideAndTheSignalReReadsTheClampedTruth() {
        // xhigh rides even though unsupported here; never re-populated client-side
        assertEquals(
            ThinkingLevel.XHIGH,
            populateLevel(
                ThinkingLevel.XHIGH,
                tl(ThinkingLevel.MINIMAL, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH),
            ),
        )
    }

    @Test
    fun noExplicitLevelPopulatesTheOrderingsLevelTheFreshPickCase() {
        assertEquals(
            ThinkingLevel.LOW,
            populateLevel(null, tl(ThinkingLevel.LOW, ThinkingLevel.HIGH)),
        )
    }

    @Test
    fun offAsAnExplicitLevelRidesWhenSupported() {
        assertEquals(
            ThinkingLevel.OFF,
            populateLevel(ThinkingLevel.OFF, tl(ThinkingLevel.OFF)),
        )
    }
}

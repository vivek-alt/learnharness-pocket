package ai.learnharness.core.review

import ai.learnharness.core.ports.InMemoryReviewStore
import ai.learnharness.core.serial.CoreJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * FSRS-6 scheduler reference tests.
 *
 * Expected values are published py-fsrs **6.3.0** outputs, not recomputed from
 * this implementation:
 *
 * - `py_fsrs_v6_3_0_fixture.json` (review trace, reschedule trace,
 *   retrievability points):
 *   <https://github.com/lulucatdev/fsrs_ex/blob/v0.1.2/test/fixtures/py_fsrs_v6_3_0_fixture.json>
 * - `test_review_card` interval history (`[0, 2, 11, 46, 163, 498, 0, 0, 2,
 *   4, 7, 12, 21]`) from py-fsrs `tests/test_basic.py`:
 *   <https://github.com/open-spaced-repetition/py-fsrs/blob/main/tests/test_basic.py>
 * - `test_same_day_hard_review_does_not_decrease_stability`, same file.
 * - Desired-retention interval vectors (D=5/S=100 -> 250 days,
 *   D=10/S=100 -> 125 days), computed with fsrs 6.1.1 and the same FSRS-6
 *   defaults:
 *   <https://kuroahna.github.io/anki_srs_kai/guide/fsrs.html>
 *
 * Tolerances: 1e-9 absolute for stability/difficulty (published values are
 * printed to ~16 significant digits; Java and CPython libm may differ in the
 * last bits), exact equality for epoch-millisecond due dates and day counts.
 */
class FsrsTest {
    private val scheduler = FsrsScheduler()

    // ─── fixture helpers ─────────────────────────────────────────────────────

    private fun assertApprox(expected: Double?, actual: Double?, tolerance: Double = 1e-9) {
        if (expected == null) {
            assertNull(actual)
        } else {
            val value = assertNotNull(actual)
            assertEquals(expected, value, tolerance)
        }
    }

    private fun assertCard(
        card: ReviewCard,
        state: ReviewState,
        step: Int?,
        stability: Double?,
        difficulty: Double?,
        due: Long,
        lastReview: Long,
        reps: Int,
        lapses: Int,
    ) {
        assertEquals(state, card.state, "state")
        assertEquals(step, card.step, "step")
        assertApprox(stability, card.stability)
        assertApprox(difficulty, card.difficulty)
        assertEquals(due, card.due, "due")
        assertEquals(lastReview, card.lastReview, "lastReview")
        assertEquals(reps, card.reps, "reps")
        assertEquals(lapses, card.lapses, "lapses")
    }

    private fun dueCard(id: String, due: Long) = ReviewCard(
        nodeId = id,
        due = due,
        stability = 10.0,
        difficulty = 5.0,
        lastReview = due - DAY_MILLIS,
        state = ReviewState.Review,
    )

    // ─── card creation / queue ───────────────────────────────────────────────

    @Test
    fun newCardStartsInLearningImmediatelyDue() {
        val now = utc(2024, 1, 1, 8, 0)
        val card = scheduler.newCard("node-1", now)

        assertEquals("node-1", card.nodeId)
        assertEquals(now, card.due)
        assertEquals(ReviewState.Learning, card.state)
        assertEquals(0, card.step)
        assertNull(card.stability)
        assertNull(card.difficulty)
        assertNull(card.lastReview)
        assertEquals(0, card.reps)
        assertEquals(0, card.lapses)
        assertTrue(card.isNew)

        assertTrue(scheduler.isDue(card, now))
        assertFalse(scheduler.isDue(card, now - 1))
        assertEquals(0.0, scheduler.retrievability(card, now))
    }

    @Test
    fun retrievabilityMatchesPublishedPyFsrsPoints() {
        val lastReview = utc(2024, 6, 1, 0, 0)
        val card = ReviewCard(
            nodeId = "retrievability",
            due = utc(2024, 6, 2, 0, 0),
            stability = 2.5,
            difficulty = 5.0,
            lastReview = lastReview,
            state = ReviewState.Review,
        )

        assertEquals(1.0, scheduler.retrievability(card, utc(2024, 6, 1, 0, 0)), 1e-12)
        assertEquals(1.0, scheduler.retrievability(card, utc(2024, 6, 1, 23, 59)), 1e-12)
        assertEquals(
            0.9502637499730153,
            scheduler.retrievability(card, utc(2024, 6, 2, 0, 0)),
            1e-12,
        )
        assertEquals(
            0.8458846451494336,
            scheduler.retrievability(card, utc(2024, 6, 6, 0, 0)),
            1e-12,
        )
    }

    @Test
    fun learningTraceMatchesPublishedPyFsrsFixture() {
        var card = scheduler.newCard("trace", utc(2024, 1, 1, 8, 0))

        card = scheduler.review(card, ReviewRating.Good, utc(2024, 1, 1, 8, 0))
        assertCard(
            card,
            ReviewState.Learning, step = 1,
            stability = 2.3065, difficulty = 2.118103970459016,
            due = utc(2024, 1, 1, 8, 10), lastReview = utc(2024, 1, 1, 8, 0),
            reps = 1, lapses = 0,
        )

        card = scheduler.review(card, ReviewRating.Again, utc(2024, 1, 1, 8, 2))
        assertCard(
            card,
            ReviewState.Learning, step = 0,
            stability = 0.7750839828558984, difficulty = 7.394502741279718,
            due = utc(2024, 1, 1, 8, 3), lastReview = utc(2024, 1, 1, 8, 2),
            reps = 2, lapses = 0,
        )

        card = scheduler.review(card, ReviewRating.Good, utc(2024, 1, 4, 8, 3))
        assertCard(
            card,
            ReviewState.Learning, step = 1,
            stability = 4.308886950836501, difficulty = 7.382336607835277,
            due = utc(2024, 1, 4, 8, 13), lastReview = utc(2024, 1, 4, 8, 3),
            reps = 3, lapses = 0,
        )

        card = scheduler.review(card, ReviewRating.Hard, utc(2024, 1, 14, 8, 0))
        assertCard(
            card,
            ReviewState.Learning, step = 1,
            stability = 10.70891165892449, difficulty = 8.24750142646382,
            due = utc(2024, 1, 14, 8, 10), lastReview = utc(2024, 1, 14, 8, 0),
            reps = 4, lapses = 0,
        )

        card = scheduler.review(card, ReviewRating.Easy, utc(2024, 2, 20, 8, 0))
        assertCard(
            card,
            ReviewState.Review, step = null,
            stability = 53.32131679129381, difficulty = 7.647126438918395,
            due = utc(2024, 4, 13, 8, 0), lastReview = utc(2024, 2, 20, 8, 0),
            reps = 5, lapses = 0,
        )
    }

    @Test
    fun publishedRatingSequenceMatchesIntervalHistory() {
        val ratings = List(6) { ReviewRating.Good } +
            listOf(ReviewRating.Again, ReviewRating.Again) +
            List(5) { ReviewRating.Good }
        val expectedIntervals = listOf(0L, 2L, 11L, 46L, 163L, 498L, 0L, 0L, 2L, 4L, 7L, 12L, 21L)

        var now = utc(2022, 11, 29, 12, 30)
        var card = scheduler.newCard("sequence", now)
        val actualIntervals = mutableListOf<Long>()

        for ((index, rating) in ratings.withIndex()) {
            val next = scheduler.review(card, rating, now)
            actualIntervals += (next.due - now) / DAY_MILLIS

            // Reviews 7 and 8 are the lapse (Review -> Relearning) and a
            // repeated Again while relearning (which does not add a lapse).
            if (index == 6) {
                assertEquals(ReviewState.Relearning, next.state)
                assertEquals(0, next.step)
                assertEquals(1, next.lapses)
            }
            if (index == 7) {
                assertEquals(ReviewState.Relearning, next.state)
                assertEquals(0, next.step)
                assertEquals(1, next.lapses)
            }

            now = next.due
            card = next
        }

        assertEquals(expectedIntervals, actualIntervals)
        assertEquals(ratings.size, card.reps)
        assertEquals(1, card.lapses)
        assertEquals(ReviewState.Review, card.state)
        assertNull(card.step)
    }

    @Test
    fun reviewAgainLapsesIntoRelearningThenRecovers() {
        var now = utc(2024, 5, 1, 9, 0)
        var card = scheduler.newCard("lapse", now)

        card = scheduler.review(card, ReviewRating.Good, now)
        now = card.due
        card = scheduler.review(card, ReviewRating.Good, now)
        assertEquals(ReviewState.Review, card.state)
        now = card.due

        val stabilityBefore = assertNotNull(card.stability)
        val difficultyBefore = assertNotNull(card.difficulty)

        card = scheduler.review(card, ReviewRating.Again, now)
        assertEquals(ReviewState.Relearning, card.state)
        assertEquals(0, card.step)
        assertEquals(1, card.lapses)
        assertEquals(now + 10 * MINUTE_MILLIS, card.due)
        assertTrue(assertNotNull(card.stability) < stabilityBefore)
        assertTrue(assertNotNull(card.difficulty) > difficultyBefore)

        // A repeated Again during relearning keeps the same step and does not
        // count as a second lapse.
        now = card.due
        card = scheduler.review(card, ReviewRating.Again, now)
        assertEquals(ReviewState.Relearning, card.state)
        assertEquals(0, card.step)
        assertEquals(1, card.lapses)
        assertEquals(now + 10 * MINUTE_MILLIS, card.due)

        // Good on the last relearning step graduates back to Review (in days).
        now = card.due
        card = scheduler.review(card, ReviewRating.Good, now)
        assertEquals(ReviewState.Review, card.state)
        assertNull(card.step)
        assertEquals(1, card.lapses)
        assertTrue(card.due - now >= DAY_MILLIS)
    }

    @Test
    fun rescheduleTraceMatchesPublishedPyFsrsFixture() {
        var card = scheduler.newCard("reschedule", utc(2024, 3, 1, 9, 0))

        card = scheduler.review(card, ReviewRating.Good, utc(2024, 3, 1, 9, 0))
        card = scheduler.review(card, ReviewRating.Again, utc(2024, 3, 1, 9, 2))
        assertCard(
            card,
            ReviewState.Learning, step = 0,
            stability = 0.7750839828558984, difficulty = 7.394502741279718,
            due = utc(2024, 3, 1, 9, 3), lastReview = utc(2024, 3, 1, 9, 2),
            reps = 2, lapses = 0,
        )

        card = scheduler.review(card, ReviewRating.Easy, utc(2024, 3, 8, 9, 0))
        assertCard(
            card,
            ReviewState.Review, step = null,
            stability = 9.719632887522758, difficulty = 6.5090953428844935,
            due = utc(2024, 3, 18, 9, 0), lastReview = utc(2024, 3, 8, 9, 0),
            reps = 3, lapses = 0,
        )
    }

    @Test
    fun dueCardsFiltersSortsAndLimits() {
        val now = utc(2024, 7, 1, 0, 0)
        val a = dueCard("a", now - 3 * DAY_MILLIS)
        val b = dueCard("b", now - DAY_MILLIS)
        val c = dueCard("c", now - DAY_MILLIS)
        val d = dueCard("d", now)
        val future = dueCard("e", now + 1)

        // Deliberately unsorted; ties on `due` break on nodeId.
        val cards = listOf(future, c, d, a, b)

        assertEquals(listOf(a, b, c, d), scheduler.dueCards(cards, now))
        assertEquals(listOf(a, b), scheduler.dueCards(cards, now, limit = 2))
        assertTrue(scheduler.dueCards(cards, now, limit = 0).isEmpty())
        assertTrue(scheduler.dueCards(emptyList(), now).isEmpty())

        assertTrue(scheduler.isDue(d, now), "due exactly now is due (inclusive)")
        assertFalse(scheduler.isDue(future, now))
    }

    // ─── formulas ────────────────────────────────────────────────────────────

    @Test
    fun desiredRetentionIntervalMatchesPublishedVectors() {
        // Published: with S=100, R=0.9, desired retention 0.9, Good gives
        // D=5 -> S'=250.08939883952408 / 250 days and
        // D=10 -> S'=125.01489980658735 / 125 days.
        val now = utc(2024, 6, 1, 0, 0)
        val lastReview = now - 100 * DAY_MILLIS
        val vectors = listOf(
            Triple(5.0, 250.08939883952408, 250L),
            Triple(10.0, 125.01489980658735, 125L),
        )

        for ((difficulty, expectedStability, expectedDays) in vectors) {
            val card = ReviewCard(
                nodeId = "retention-$difficulty",
                due = now,
                stability = 100.0,
                difficulty = difficulty,
                lastReview = lastReview,
                state = ReviewState.Review,
            )
            // By construction R(t=S, S) = 0.9.
            assertEquals(0.9, scheduler.retrievability(card, now), 1e-12)

            val reviewed = scheduler.review(card, ReviewRating.Good, now)
            assertEquals(expectedStability, assertNotNull(reviewed.stability), 1e-9)
            assertEquals(now + expectedDays * DAY_MILLIS, reviewed.due)
        }
    }

    @Test
    fun sameDayHardReviewDoesNotDecreaseStability() {
        val noLearningSteps = FsrsScheduler(learningStepsMillis = emptyList())
        val now = utc(2026, 1, 1, 0, 0)

        var card = noLearningSteps.review(noLearningSteps.newCard("hard", now), ReviewRating.Good, now)
        assertEquals(ReviewState.Review, card.state)
        val previousStability = assertNotNull(card.stability)

        card = noLearningSteps.review(card, ReviewRating.Hard, now + MINUTE_MILLIS)
        assertEquals(ReviewState.Review, card.state)
        assertEquals(previousStability, assertNotNull(card.stability))
    }

    @Test
    fun maximumIntervalCapsTheNextInterval() {
        val capped = FsrsScheduler(maximumIntervalDays = 1)
        val now = utc(2024, 1, 1, 0, 0)

        // Easy sets S=w3=8.2956 -> 8 days, clamped to the 1-day maximum.
        val card = capped.review(capped.newCard("cap", now), ReviewRating.Easy, now)
        assertEquals(ReviewState.Review, card.state)
        assertEquals(now + DAY_MILLIS, card.due)
    }

    @Test
    fun reviewIsPureAndDeterministic() {
        val now = utc(2024, 1, 1, 8, 0)
        val before = scheduler.newCard("pure", now)
        val snapshot = before.copy()

        val first = scheduler.review(before, ReviewRating.Good, now)
        val second = scheduler.review(before, ReviewRating.Good, now)

        // No clock read, no hidden mutation: same state + same `now` = same card.
        assertEquals(snapshot, before)
        assertEquals(first, second)
        assertNotEquals(before, first)
    }

    // ─── persistence ─────────────────────────────────────────────────────────

    @Test
    fun persistedCardRoundTripsThroughCoreJson() {
        val now = utc(2024, 1, 1, 8, 0)
        val card = scheduler.review(scheduler.newCard("node-1", now), ReviewRating.Good, now)

        val encoded = CoreJson.json.encodeToString(ReviewCard.serializer(), card)
        val decoded = CoreJson.json.decodeFromString(ReviewCard.serializer(), encoded)

        assertEquals(card, decoded)
        assertTrue(encoded.contains("\"nodeId\":\"node-1\""))
        assertTrue(encoded.contains("\"state\":\"learning\""))
    }

    @Test
    fun inMemoryReviewStoreUpsertsAndDeletes() {
        val b = dueCard("b", utc(2024, 1, 2))
        val a = dueCard("a", utc(2024, 1, 1))
        val store = InMemoryReviewStore(listOf(b, a))

        assertEquals(listOf("a", "b"), store.readCards().map { it.nodeId })

        val updated = a.copy(reps = 9)
        store.upsertCard(updated)
        assertEquals(9, store.readCards().first { it.nodeId == "a" }.reps)

        assertTrue(store.deleteCard("a"))
        assertFalse(store.deleteCard("a"))
        assertEquals(listOf("b"), store.readCards().map { it.nodeId })
    }
}

private const val MINUTE_MILLIS: Long = 60_000L
private const val DAY_MILLIS: Long = 86_400_000L

/**
 * UTC civil instant -> epoch millis. Howard Hinnant's `days_from_civil`, so the
 * tests need no platform clock/date library in commonTest.
 */
private fun utc(
    year: Int,
    month: Int,
    day: Int,
    hour: Int = 0,
    minute: Int = 0,
    second: Int = 0,
): Long {
    val adjustedYear = if (month <= 2) year - 1 else year
    val era = (if (adjustedYear >= 0) adjustedYear else adjustedYear - 399) / 400
    val yearOfEra = adjustedYear - era * 400
    val monthPrime = (month + 9) % 12
    val dayOfYear = (153 * monthPrime + 2) / 5 + day - 1
    val dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
    val days = era.toLong() * 146_097L + dayOfEra - 719_468L
    return days * DAY_MILLIS +
        hour * 3_600_000L +
        minute * MINUTE_MILLIS +
        second * 1_000L
}

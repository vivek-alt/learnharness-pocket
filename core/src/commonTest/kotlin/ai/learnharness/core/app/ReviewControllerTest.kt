package ai.learnharness.core.app

import ai.learnharness.core.ports.InMemoryReviewStore
import ai.learnharness.core.review.FsrsScheduler
import ai.learnharness.core.review.ReviewCard
import ai.learnharness.core.review.ReviewRating
import ai.learnharness.core.review.ReviewState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The app-facing review controller (store + scheduler + injected clock). */
class ReviewControllerTest {
    private val scheduler = FsrsScheduler()

    private fun reviewCard(
        id: String,
        due: Long,
        lastReview: Long = due - DAY_MILLIS,
    ) = ReviewCard(
        nodeId = id,
        due = due,
        stability = 10.0,
        difficulty = 5.0,
        reps = 4,
        lapses = 0,
        lastReview = lastReview,
        state = ReviewState.Review,
        step = null,
    )

    // ─── due queue / counts ──────────────────────────────────────────────────

    @Test
    fun dueQueueIsSortedLimitedAndCountsTheWholeStore() {
        val now = BASE_MILLIS
        val store = InMemoryReviewStore(
            listOf(
                reviewCard("b", now - 1_000L),
                reviewCard("a", now - 1_000L),
                reviewCard("c", now - 2_000L),
                reviewCard("future", now + 1L),
            ),
        )
        val controller = ReviewController(store, scheduler, clock = { now }, dueLimit = 2)

        val state = controller.refresh()

        // Earliest due first; the a/b tie breaks on node id; the limit applies
        // only to the rendered queue.
        assertEquals(listOf("c", "a"), state.dueCards.map { it.nodeId })
        assertEquals(3, state.dueCount, "dueCount covers the limited-out card too")
        assertEquals(4, state.totalCount)

        val unbounded = ReviewController(store, scheduler, clock = { now }).refresh()
        assertEquals(listOf("c", "a", "b"), unbounded.dueCards.map { it.nodeId })
        assertEquals(3, unbounded.dueCount)
    }

    @Test
    fun aZeroLimitRendersNoQueueButStillReportsCounts() {
        val now = BASE_MILLIS
        val controller = ReviewController(
            InMemoryReviewStore(listOf(reviewCard("a", now - 1L))),
            scheduler,
            clock = { now },
            dueLimit = 0,
        )

        val state = controller.refresh()

        assertEquals(emptyList(), state.dueCards)
        assertEquals(1, state.dueCount)
        assertEquals(1, state.totalCount)
    }

    // ─── grading transitions ────────────────────────────────────────────────

    @Test
    fun goodWalksTheLearningStepsAndPersistsEachReview() {
        var now = BASE_MILLIS
        val store = InMemoryReviewStore()
        val controller = ReviewController(store, scheduler, clock = { now })

        val first = controller.grade("node-1", ReviewRating.Good)

        assertEquals(1, first.reps)
        assertEquals(ReviewState.Learning, first.state)
        assertEquals(1, first.step, "Good advances to the second learning step")
        assertEquals(BASE_MILLIS + 600_000L, first.due)
        assertEquals(BASE_MILLIS, first.lastReview)
        assertNotNull(first.stability)
        assertNotNull(first.difficulty)
        assertFalse(first.isNew)
        assertEquals(listOf(first), store.readCards())
        assertEquals(0, controller.state.value.dueCount, "the card is now 10 minutes out")
        assertEquals(1, controller.state.value.totalCount)

        now = first.due
        val second = controller.grade("node-1", ReviewRating.Good)

        assertEquals(2, second.reps)
        assertEquals(ReviewState.Review, second.state)
        assertNull(second.step)
        assertTrue(second.due > now, "a Review-state card is scheduled in whole days")
        assertEquals(second, store.readCards().single())
        assertEquals(0, controller.state.value.dueCount)
        assertEquals(1, controller.state.value.totalCount)
    }

    @Test
    fun againOnANewCardStaysInLearningAtStepZero() {
        val now = BASE_MILLIS
        val store = InMemoryReviewStore()
        val controller = ReviewController(store, scheduler, clock = { now })

        val card = controller.grade("node-1", ReviewRating.Again)

        assertEquals(1, card.reps)
        assertEquals(0, card.lapses, "there is no lapse before the first Review state")
        assertEquals(ReviewState.Learning, card.state)
        assertEquals(0, card.step)
        assertEquals(BASE_MILLIS + 60_000L, card.due)
        assertEquals(card, store.readCards().single())
    }

    @Test
    fun againOnAReviewCardLapsesIntoRelearning() {
        val now = BASE_MILLIS
        val store = InMemoryReviewStore(listOf(reviewCard("node-1", due = now)))
        val controller = ReviewController(store, scheduler, clock = { now })

        val card = controller.grade("node-1", ReviewRating.Again)

        assertEquals(5, card.reps)
        assertEquals(1, card.lapses, "Review -> Again is the one lapse transition")
        assertEquals(ReviewState.Relearning, card.state)
        assertEquals(0, card.step)
        assertEquals(BASE_MILLIS + 600_000L, card.due)
        assertEquals(card, store.readCards().single())
        assertEquals(0, controller.state.value.dueCount)
    }

    @Test
    fun gradingAFreshNodeSeedsItFromTheScheduler() {
        val now = BASE_MILLIS
        val store = InMemoryReviewStore()
        val controller = ReviewController(store, scheduler, clock = { now })

        val card = controller.grade("never-seen", ReviewRating.Easy)

        assertFalse(card.isNew)
        assertEquals(1, card.reps)
        assertEquals(ReviewState.Review, card.state, "Easy graduates immediately")
        assertEquals(card, store.readCards().single())
    }

    // ─── ensureCard / idempotence ───────────────────────────────────────────

    @Test
    fun ensureCardSeedsOnceAndDoesNotMoveTheDueInstant() {
        var now = BASE_MILLIS
        val store = InMemoryReviewStore()
        val controller = ReviewController(store, scheduler, clock = { now })

        val seeded = controller.ensureCard("node-1")

        assertTrue(seeded.isNew)
        assertEquals(BASE_MILLIS, seeded.due)
        assertEquals(ReviewState.Learning, seeded.state)
        assertEquals(0, seeded.step)
        assertEquals(1, controller.state.value.totalCount)
        assertEquals(1, controller.state.value.dueCount)

        now += DAY_MILLIS
        val second = controller.ensureCard("node-1")

        assertEquals(seeded, second, "an existing card is returned untouched")
        assertEquals(BASE_MILLIS, second.due, "the due instant is not reseeded")
        assertEquals(1, store.readCards().size)
    }

    @Test
    fun ensureCardOnAnExistingCardDoesNotReadTheClock() {
        var now = BASE_MILLIS
        var clockReads = 0
        val stored = reviewCard("node-1", due = now)
        val controller = ReviewController(
            InMemoryReviewStore(listOf(stored)),
            scheduler,
            clock = {
                clockReads++
                now
            },
        )
        assertEquals(1, clockReads, "the initial synchronous load reads the clock once")

        val returned = controller.ensureCard("node-1")

        assertEquals(stored, returned)
        assertEquals(1, clockReads, "an idempotent ensure must not read the clock")
    }

    // ─── persistence through the store ──────────────────────────────────────

    @Test
    fun aSecondControllerSeesThePersistedCard() {
        var now = BASE_MILLIS
        val store = InMemoryReviewStore()
        val writer = ReviewController(store, scheduler, clock = { now })
        val graded = writer.grade("node-1", ReviewRating.Good)

        now = graded.due
        val reader = ReviewController(store, scheduler, clock = { now })

        assertEquals(1, reader.state.value.dueCount)
        assertEquals(graded, reader.ensureCard("node-1"))
    }

    @Test
    fun stateFlowRepublishesAfterRefreshAndGrade() {
        var now = BASE_MILLIS
        val store = InMemoryReviewStore()
        val controller = ReviewController(store, scheduler, clock = { now })

        assertEquals(0, controller.state.value.totalCount)
        controller.ensureCard("node-1")
        assertEquals(1, controller.state.value.totalCount)
        assertEquals(1, controller.state.value.dueCount)

        controller.grade("node-1", ReviewRating.Good)
        assertEquals(0, controller.state.value.dueCount)
        assertEquals(1, controller.state.value.totalCount)
    }

    // ─── clock injection ────────────────────────────────────────────────────

    @Test
    fun theInjectedClockDrivesDueMembershipAndReviewInstants() {
        var now = BASE_MILLIS
        val store = InMemoryReviewStore()
        val controller = ReviewController(store, scheduler, clock = { now })
        controller.ensureCard("node-1")

        assertEquals(1, controller.refresh().dueCount)
        now = BASE_MILLIS - 1L
        assertEquals(0, controller.refresh().dueCount, "not due one millisecond early")
        now = BASE_MILLIS + MINUTE_MILLIS
        assertEquals(1, controller.refresh().dueCount)

        now = BASE_MILLIS + DAY_MILLIS
        val graded = controller.grade("node-1", ReviewRating.Good)
        assertEquals(now, graded.lastReview, "grade uses the injected instant, not wall time")
        assertTrue(graded.due > now)
    }

    // ─── scope lifecycle ────────────────────────────────────────────────────

    @Test
    fun aScopeLoadsTheInitialQueueInTheBackground() = runBlocking {
        val now = BASE_MILLIS
        val store = InMemoryReviewStore(listOf(reviewCard("a", due = now - 1L)))
        val controller = ReviewController(store, scheduler, scope = this, clock = { now })

        val loaded = withTimeout(5_000L) { controller.state.first { it.totalCount == 1 } }

        assertEquals(listOf("a"), loaded.dueCards.map { it.nodeId })
        assertEquals(1, loaded.dueCount)
        assertEquals(1, loaded.totalCount)
    }
}

private const val BASE_MILLIS: Long = 1_700_000_000_000L
private const val MINUTE_MILLIS: Long = 60_000L
private const val DAY_MILLIS: Long = 86_400_000L

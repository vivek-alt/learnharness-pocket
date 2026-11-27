package ai.learnharness.core.app

import ai.learnharness.core.ports.ReviewStore
import ai.learnharness.core.review.FsrsScheduler
import ai.learnharness.core.review.ReviewCard
import ai.learnharness.core.review.ReviewRating
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The review screen's read model: the due queue (earliest first, capped by the
 * controller's due limit) plus the true due/total counts over the whole store.
 *
 * [dueCount] is deliberately independent of [dueCards]: the queue is limited
 * for rendering, while the badge should report every card that is due.
 */
data class ReviewScreenState(
    val dueCards: List<ReviewCard> = emptyList(),
    val dueCount: Int = 0,
    val totalCount: Int = 0,
)

/**
 * The app-facing review seam — the pure composition of [ReviewStore] and
 * [FsrsScheduler]. The Compose layer collects [state]; every mutation
 * ([refresh], [grade], [ensureCard]) republishes it.
 *
 * The scheduler never reads a clock; this controller reads only the injected
 * [clock], once per operation. [scope] is a lifecycle convenience: when
 * present (the Compose composition), the initial read is launched on it so
 * construction never blocks the caller. When null (tests/headless), the
 * initial read runs synchronously.
 *
 * @property dueLimit maximum queue length rendered in [ReviewScreenState.dueCards]
 */
class ReviewController(
    private val store: ReviewStore,
    private val scheduler: FsrsScheduler,
    scope: CoroutineScope? = null,
    private val clock: () -> Long,
    private val dueLimit: Int = DEFAULT_DUE_LIMIT,
) {
    init {
        require(dueLimit >= 0) { "dueLimit must be >= 0, got $dueLimit" }
    }

    private val _state = MutableStateFlow(ReviewScreenState())

    /** The collectable review queue for the UI. */
    val state: StateFlow<ReviewScreenState> = _state.asStateFlow()

    init {
        if (scope == null) {
            refresh()
        } else {
            scope.launch { refresh() }
        }
    }

    /**
     * Re-read the store at [clock] and republish [state]. Returns the same
     * snapshot that was published.
     */
    fun refresh(): ReviewScreenState {
        val now = clock()
        return snapshot(now, store.readCards()).also { _state.value = it }
    }

    /**
     * Apply one FSRS grade to [nodeId]. A missing card is seeded through the
     * scheduler first (so grading a freshly extracted node is safe), the
     * reviewed card is upserted, and the queue is republished using the same
     * [clock] instant. Returns the stored card.
     */
    fun grade(nodeId: String, rating: ReviewRating): ReviewCard {
        require(nodeId.isNotBlank()) { "nodeId must not be blank" }
        val now = clock()
        val cards = store.readCards()
        val current = cards.firstOrNull { it.nodeId == nodeId }
            ?: scheduler.newCard(nodeId, now)
        val reviewed = scheduler.review(current, rating, now)
        val stored = store.upsertCard(reviewed)
        val nextCards = cards.filterNot { it.nodeId == nodeId } + stored
        _state.value = snapshot(now, nextCards)
        return stored
    }

    /**
     * Seed a brand-new card for [nodeId] if the store has none; return the
     * existing card untouched otherwise. Idempotent: an existing card is not
     * re-seeded, does not move its due instant, and does not read the clock.
     */
    fun ensureCard(nodeId: String): ReviewCard {
        require(nodeId.isNotBlank()) { "nodeId must not be blank" }
        val cards = store.readCards()
        val existing = cards.firstOrNull { it.nodeId == nodeId }
        if (existing != null) return existing

        val now = clock()
        val stored = store.upsertCard(scheduler.newCard(nodeId, now))
        _state.value = snapshot(now, cards + stored)
        return stored
    }

    private fun snapshot(now: Long, cards: List<ReviewCard>): ReviewScreenState =
        ReviewScreenState(
            dueCards = scheduler.dueCards(cards, now, dueLimit),
            dueCount = cards.count { scheduler.isDue(it, now) },
            totalCount = cards.size,
        )

    companion object {
        /** Mobile-sized first screen; the rest of the queue stays behind counts. */
        const val DEFAULT_DUE_LIMIT: Int = 50
    }
}

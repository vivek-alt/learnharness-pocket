package ai.learnharness.data.store

import ai.learnharness.core.ports.ReviewStore
import ai.learnharness.core.review.ReviewCard
import ai.learnharness.core.review.ReviewState
import ai.learnharness.data.db.LearnHarnessDatabase
import ai.learnharness.data.db.ReviewCardEntity

/**
 * Room-backed [ReviewStore]. FSRS state is stored column-per-field (not as a
 * JSON blob) because `nodeId` is the key and `due` drives the queue scan; the
 * shape is small, fixed, and scheduler-owned.
 *
 * A row whose `state` is not a known enum name is skipped on read (the same
 * honesty as the JSON adapters' `runCatching` decode): one corrupt card must
 * not take down the whole review queue.
 */
class RoomReviewStore(private val db: LearnHarnessDatabase) : ReviewStore {
    private val cards = db.reviewDao()

    override fun readCards(): List<ReviewCard> = blockingIo {
        cards.all().mapNotNull { decode(it) }
    }

    override fun upsertCard(card: ReviewCard): ReviewCard {
        blockingIo { cards.upsert(entityOf(card)) }
        return card
    }

    override fun deleteCard(nodeId: String): Boolean = blockingIo {
        cards.delete(nodeId) > 0
    }

    private fun entityOf(card: ReviewCard) = ReviewCardEntity(
        nodeId = card.nodeId,
        due = card.due,
        stability = card.stability,
        difficulty = card.difficulty,
        reps = card.reps,
        lapses = card.lapses,
        lastReview = card.lastReview,
        state = card.state.name,
        step = card.step,
    )

    private fun decode(entity: ReviewCardEntity): ReviewCard? {
        val state = ReviewState.entries.firstOrNull { it.name == entity.state } ?: return null
        return ReviewCard(
            nodeId = entity.nodeId,
            due = entity.due,
            stability = entity.stability,
            difficulty = entity.difficulty,
            reps = entity.reps,
            lapses = entity.lapses,
            lastReview = entity.lastReview,
            state = state,
            step = entity.step,
        )
    }
}

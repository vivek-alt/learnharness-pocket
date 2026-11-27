package ai.learnharness.core.review

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.round

/**
 * FSRS-6 spaced-repetition scheduler — net-new (no TypeScript reference).
 *
 * ## Version / provenance
 *
 * Algorithm generation **FSRS-6** (21 weights `w0..w20`). The default weight
 * vector, desired retention, learning steps, relearning step, and maximum
 * interval below are the published py-fsrs **6.3.0** defaults, which are the
 * same values as `fsrs-rs`'s `FSRS6_DEFAULT_PARAMETERS`:
 *
 * - Algorithm: <https://github.com/open-spaced-repetition/awesome-fsrs/wiki/The-Algorithm>
 * - Reference implementation (formulas, defaults): <https://github.com/open-spaced-repetition/py-fsrs/blob/main/fsrs/scheduler.py>
 * - Rust reference defaults: <https://github.com/open-spaced-repetition/fsrs-rs/blob/main/src/inference.rs>
 * - Exact expected values pinned by [ai.learnharness.core.review.FsrsTest]:
 *   py-fsrs 6.3.0 output fixture
 *   <https://github.com/lulucatdev/fsrs_ex/blob/v0.1.2/test/fixtures/py_fsrs_v6_3_0_fixture.json>
 *
 * The memory state is `(stability S, difficulty D)`. Retrievability is
 * `R(t,S) = (1 + FACTOR * t/S)^DECAY` with `DECAY = -w20` and
 * `FACTOR = 0.9^(1/DECAY) - 1`, so `R(S,S) = 0.9`.
 *
 * ## Deliberate deviations from py-fsrs 6.3.0
 *
 * 1. **No fuzzing.** py-fsrs defaults to `enable_fuzzing=True`; here intervals
 *    are deterministic (`enable_fuzzing=False` semantics). Fuzzing exists only
 *    to spread reviews across days and has no algorithmic meaning.
 * 2. **Graph identity.** A card is keyed by a graph [ReviewCard.nodeId]
 *    (`String`) instead of py-fsrs's integer `card_id`. The node id is opaque.
 * 3. **Bookkeeping counters.** [ReviewCard.reps] / [ReviewCard.lapses] are not
 *    part of py-fsrs's `Card`; they are additive scheduling metadata.
 *    `lapses` counts only `Review -> Again` transitions (a lapse); repeated
 *    `Again` while already in Relearning does not increment it.
 * 4. **Time type.** All instants are UTC epoch milliseconds (`Long`). Elapsed
 *    days use floor division to reproduce Python `timedelta.days` for negative
 *    deltas as well. No clock is read inside the math — callers pass `now`.
 * 5. **Parameter validation** is limited to the 21-weight cardinality and a
 *    sane retention. py-fsrs additionally validates every weight against its
 *    published clamp range; the optimizer that produces custom weights is out
 *    of scope for v1.
 *
 * A freshly created card starts in [ReviewState.Learning] at step 0 (py-fsrs
 * `Card()` semantics). "New" is therefore `state == Learning && lastReview ==
 * null`, exposed by [ReviewCard.isNew].
 *
 * Instances are immutable configuration objects and are safe to share.
 */
class FsrsScheduler(
    val parameters: List<Double> = DEFAULT_PARAMETERS,
    val desiredRetention: Double = DEFAULT_DESIRED_RETENTION,
    /** Small intraday learning steps, in milliseconds (default 1 min, 10 min). */
    val learningStepsMillis: List<Long> = DEFAULT_LEARNING_STEPS_MILLIS,
    /** Intraday relearning steps after a lapse (default 10 min). */
    val relearningStepsMillis: List<Long> = DEFAULT_RELEARNING_STEPS_MILLIS,
    val maximumIntervalDays: Int = DEFAULT_MAXIMUM_INTERVAL_DAYS,
) {
    init {
        require(parameters.size == PARAMETER_COUNT) {
            "FSRS-6 expects $PARAMETER_COUNT weights, got ${parameters.size}"
        }
        require(desiredRetention > 0.0 && desiredRetention <= 1.0) {
            "desiredRetention must be in (0, 1], got $desiredRetention"
        }
        require(maximumIntervalDays >= 1) {
            "maximumIntervalDays must be >= 1, got $maximumIntervalDays"
        }
        require(learningStepsMillis.all { it > 0L }) { "learning steps must be positive" }
        require(relearningStepsMillis.all { it > 0L }) { "relearning steps must be positive" }
    }

    /** `DECAY = -w20` (was the fixed `-0.5` before FSRS-6). */
    private val decay: Double = -parameters[20]

    /** `FACTOR = 0.9^(1/DECAY) - 1`. */
    private val factor: Double = 0.9.pow(1.0 / decay) - 1.0

    // ─── Public API ─────────────────────────────────────────────────────────

    /**
     * A brand-new card for [nodeId], due immediately at [now] (epoch millis).
     * Stability/difficulty are undefined until the first review.
     */
    fun newCard(nodeId: String, now: Long): ReviewCard = ReviewCard(
        nodeId = nodeId,
        due = now,
        stability = null,
        difficulty = null,
        reps = 0,
        lapses = 0,
        lastReview = null,
        state = ReviewState.Learning,
        step = 0,
    )

    /**
     * Apply one [rating] at [now] (epoch millis) and return the updated card.
     * The input card is not mutated. Implements py-fsrs `review_card`
     * exactly: initial stability/difficulty, same-day short-term stability,
     * long-term recall/forget stability, difficulty damping + mean reversion,
     * interval rounding, and the Learning/Review/Relearning interval rules.
     */
    fun review(card: ReviewCard, rating: ReviewRating, now: Long): ReviewCard {
        val days = card.lastReview?.let { elapsedDays(now, it) }

        var stability = card.stability
        var difficulty = card.difficulty
        var state = card.state
        var step = card.step
        var lapses = card.lapses
        val intervalMillis: Long

        when (card.state) {
            ReviewState.Learning -> {
                val currentStability = stability
                val currentDifficulty = difficulty
                if (currentStability == null || currentDifficulty == null) {
                    stability = initialStability(rating)
                    difficulty = initialDifficulty(rating, clamp = true)
                } else if (days != null && days < 1) {
                    stability = shortTermStability(currentStability, rating)
                    difficulty = nextDifficulty(currentDifficulty, rating)
                } else {
                    stability = nextStability(
                        difficulty = currentDifficulty,
                        stability = currentStability,
                        retrievability = retrievability(card, now),
                        rating = rating,
                    )
                    difficulty = nextDifficulty(currentDifficulty, rating)
                }

                val stabilityAfter = requireNotNull(stability)
                val stepIndex = step ?: 0
                if (learningStepsMillis.isEmpty() ||
                    (stepIndex >= learningStepsMillis.size && rating != ReviewRating.Again)
                ) {
                    state = ReviewState.Review
                    step = null
                    intervalMillis = daysToMillis(nextIntervalDays(stabilityAfter))
                } else {
                    when (rating) {
                        ReviewRating.Again -> {
                            step = 0
                            intervalMillis = learningStepsMillis[0]
                        }
                        ReviewRating.Hard -> {
                            step = stepIndex
                            intervalMillis = hardInterval(learningStepsMillis, stepIndex)
                        }
                        ReviewRating.Good -> {
                            if (stepIndex + 1 == learningStepsMillis.size) {
                                state = ReviewState.Review
                                step = null
                                intervalMillis = daysToMillis(nextIntervalDays(stabilityAfter))
                            } else {
                                step = stepIndex + 1
                                intervalMillis = learningStepsMillis[stepIndex + 1]
                            }
                        }
                        ReviewRating.Easy -> {
                            state = ReviewState.Review
                            step = null
                            intervalMillis = daysToMillis(nextIntervalDays(stabilityAfter))
                        }
                    }
                }
            }

            ReviewState.Review -> {
                val currentStability = requireNotNull(stability) {
                    "Review-state card ${card.nodeId} has no stability"
                }
                val currentDifficulty = requireNotNull(difficulty) {
                    "Review-state card ${card.nodeId} has no difficulty"
                }

                stability = if (days != null && days < 1) {
                    shortTermStability(currentStability, rating)
                } else {
                    nextStability(
                        difficulty = currentDifficulty,
                        stability = currentStability,
                        retrievability = retrievability(card, now),
                        rating = rating,
                    )
                }
                difficulty = nextDifficulty(currentDifficulty, rating)

                val stabilityAfter = requireNotNull(stability)
                if (rating == ReviewRating.Again) {
                    lapses += 1
                    if (relearningStepsMillis.isEmpty()) {
                        intervalMillis = daysToMillis(nextIntervalDays(stabilityAfter))
                    } else {
                        state = ReviewState.Relearning
                        step = 0
                        intervalMillis = relearningStepsMillis[0]
                    }
                } else {
                    intervalMillis = daysToMillis(nextIntervalDays(stabilityAfter))
                }
            }

            ReviewState.Relearning -> {
                val currentStability = requireNotNull(stability) {
                    "Relearning-state card ${card.nodeId} has no stability"
                }
                val currentDifficulty = requireNotNull(difficulty) {
                    "Relearning-state card ${card.nodeId} has no difficulty"
                }

                stability = if (days != null && days < 1) {
                    shortTermStability(currentStability, rating)
                } else {
                    nextStability(
                        difficulty = currentDifficulty,
                        stability = currentStability,
                        retrievability = retrievability(card, now),
                        rating = rating,
                    )
                }
                difficulty = nextDifficulty(currentDifficulty, rating)

                val stabilityAfter = requireNotNull(stability)
                val stepIndex = step ?: 0
                if (relearningStepsMillis.isEmpty() ||
                    (stepIndex >= relearningStepsMillis.size && rating != ReviewRating.Again)
                ) {
                    state = ReviewState.Review
                    step = null
                    intervalMillis = daysToMillis(nextIntervalDays(stabilityAfter))
                } else {
                    when (rating) {
                        ReviewRating.Again -> {
                            step = 0
                            intervalMillis = relearningStepsMillis[0]
                        }
                        ReviewRating.Hard -> {
                            step = stepIndex
                            intervalMillis = hardInterval(relearningStepsMillis, stepIndex)
                        }
                        ReviewRating.Good -> {
                            if (stepIndex + 1 == relearningStepsMillis.size) {
                                state = ReviewState.Review
                                step = null
                                intervalMillis = daysToMillis(nextIntervalDays(stabilityAfter))
                            } else {
                                step = stepIndex + 1
                                intervalMillis = relearningStepsMillis[stepIndex + 1]
                            }
                        }
                        ReviewRating.Easy -> {
                            state = ReviewState.Review
                            step = null
                            intervalMillis = daysToMillis(nextIntervalDays(stabilityAfter))
                        }
                    }
                }
            }
        }

        return card.copy(
            due = now + intervalMillis,
            stability = stability,
            difficulty = difficulty,
            reps = card.reps + 1,
            lapses = lapses,
            lastReview = now,
            state = state,
            step = step,
        )
    }

    /**
     * The probability that the card is recalled at [now] (epoch millis):
     * `(1 + FACTOR * elapsedDays / S)^DECAY`. Returns `0.0` for a card that has
     * never been reviewed (py-fsrs `get_card_retrievability`).
     */
    fun retrievability(card: ReviewCard, now: Long): Double {
        val lastReview = card.lastReview ?: return 0.0
        val stability = card.stability ?: return 0.0
        val days = maxOf(0L, elapsedDays(now, lastReview))
        return (1.0 + factor * days.toDouble() / stability).pow(decay)
    }

    /** True when the card is due at or before [now] (inclusive, as in py-fsrs). */
    fun isDue(card: ReviewCard, now: Long): Boolean = card.due <= now

    /**
     * Due cards at [now], earliest due first; ties break on [ReviewCard.nodeId]
     * for a stable queue. Returns at most [limit] cards (default: all).
     */
    fun dueCards(
        cards: List<ReviewCard>,
        now: Long,
        limit: Int = Int.MAX_VALUE,
    ): List<ReviewCard> {
        require(limit >= 0) { "limit must be >= 0, got $limit" }
        if (limit == 0) return emptyList()
        return cards
            .asSequence()
            .filter { isDue(it, now) }
            .sortedWith(compareBy<ReviewCard> { it.due }.thenBy { it.nodeId })
            .take(limit)
            .toList()
    }

    // ─── FSRS-6 formulas (py-fsrs 6.3.0) ────────────────────────────────────

    /** `S0(G) = w[G-1]`, clamped to the stability floor. */
    private fun initialStability(rating: ReviewRating): Double =
        clampStability(parameters[rating.value - 1])

    /** `D0(G) = w4 - e^(w5 * (G - 1)) + 1`, clamped to [1, 10] when asked. */
    private fun initialDifficulty(rating: ReviewRating, clamp: Boolean): Double {
        val difficulty = parameters[4] - exp(parameters[5] * (rating.value - 1)) + 1.0
        return if (clamp) clampDifficulty(difficulty) else difficulty
    }

    /**
     * Same-day stability: `S' = S * e^(w17 * (G - 3 + w18)) * S^(-w19)`,
     * with the increase floored at 1 for Hard/Good/Easy (FSRS-6 may only
     * shorten stability for Again on the same day).
     */
    private fun shortTermStability(stability: Double, rating: ReviewRating): Double {
        var increase = exp(parameters[17] * (rating.value - 3 + parameters[18])) *
            stability.pow(-parameters[19])
        if (rating != ReviewRating.Again) {
            increase = increase.coerceAtLeast(1.0)
        }
        return clampStability(stability * increase)
    }

    /**
     * Difficulty damping + mean reversion:
     * `delta = -w6 * (G - 3)`; `D' = w7 * D0(Easy) + (1 - w7) * (D + (10-D)*delta/9)`.
     */
    private fun nextDifficulty(difficulty: Double, rating: ReviewRating): Double {
        val meanReversionTarget = initialDifficulty(ReviewRating.Easy, clamp = false)
        val deltaDifficulty = -(parameters[6] * (rating.value - 3))
        val damped = difficulty + (10.0 - difficulty) * deltaDifficulty / 9.0
        val next = parameters[7] * meanReversionTarget + (1.0 - parameters[7]) * damped
        return clampDifficulty(next)
    }

    /** Dispatch to the lapse (Again) or recall (Hard/Good/Easy) formula. */
    private fun nextStability(
        difficulty: Double,
        stability: Double,
        retrievability: Double,
        rating: ReviewRating,
    ): Double {
        val next = if (rating == ReviewRating.Again) {
            nextForgetStability(difficulty, stability, retrievability)
        } else {
            nextRecallStability(difficulty, stability, retrievability, rating)
        }
        return clampStability(next)
    }

    /**
     * Post-lapse stability:
     * `min(w11 * D^-w12 * ((S+1)^w13 - 1) * e^((1-R)*w14), S / e^(w17*w18))`.
     */
    private fun nextForgetStability(
        difficulty: Double,
        stability: Double,
        retrievability: Double,
    ): Double {
        val longTerm = parameters[11] *
            difficulty.pow(-parameters[12]) *
            ((stability + 1.0).pow(parameters[13]) - 1.0) *
            exp((1.0 - retrievability) * parameters[14])
        val shortTerm = stability / exp(parameters[17] * parameters[18])
        return minOf(longTerm, shortTerm)
    }

    /**
     * Post-recall stability:
     * `S * (1 + e^w8 * (11-D) * S^-w9 * (e^((1-R)*w10) - 1) * hardPenalty * easyBonus)`.
     */
    private fun nextRecallStability(
        difficulty: Double,
        stability: Double,
        retrievability: Double,
        rating: ReviewRating,
    ): Double {
        val hardPenalty = if (rating == ReviewRating.Hard) parameters[15] else 1.0
        val easyBonus = if (rating == ReviewRating.Easy) parameters[16] else 1.0
        return stability * (
            1.0 +
                exp(parameters[8]) *
                (11.0 - difficulty) *
                stability.pow(-parameters[9]) *
                (exp((1.0 - retrievability) * parameters[10]) - 1.0) *
                hardPenalty *
                easyBonus
            )
    }

    /**
     * Days until [stability] decays to [desiredRetention], rounded to whole
     * days (ties-to-even, matching Python `round`), at least 1, at most
     * [maximumIntervalDays].
     */
    private fun nextIntervalDays(stability: Double): Long {
        val raw = (stability / factor) *
            (desiredRetention.pow(1.0 / decay) - 1.0)
        val rounded = round(raw)
        return rounded.toLong().coerceIn(1L, maximumIntervalDays.toLong())
    }

    /** One or two learning/relearning steps; Hard averages the first two. */
    private fun hardInterval(steps: List<Long>, index: Int): Long = when {
        index == 0 && steps.size == 1 -> (steps[0] * 1.5).toLong()
        index == 0 && steps.size >= 2 -> ((steps[0] + steps[1]) / 2.0).toLong()
        index < steps.size -> steps[index]
        else -> steps.last()
    }

    private fun daysToMillis(days: Long): Long = days * DAY_MILLIS

    companion object {
        /** FSRS algorithm generation implemented by this file. */
        const val FSRS_VERSION: String = "FSRS-6"

        /** Number of FSRS-6 weights (`w0..w20`). */
        const val PARAMETER_COUNT: Int = 21

        /**
         * py-fsrs 6.3.0 / fsrs-rs `FSRS6_DEFAULT_PARAMETERS`
         * (w20 is `FSRS6_DEFAULT_DECAY = 0.1542`).
         */
        val DEFAULT_PARAMETERS: List<Double> = listOf(
            0.212, 1.2931, 2.3065, 8.2956, 6.4133, 0.8334, 3.0194, 0.001,
            1.8722, 0.1666, 0.796, 1.4835, 0.0614, 0.2629, 1.6483, 0.6014,
            1.8729, 0.5425, 0.0912, 0.0658, 0.1542,
        )

        /** py-fsrs default: schedule reviews when recall probability hits 90%. */
        const val DEFAULT_DESIRED_RETENTION: Double = 0.9

        /** py-fsrs default learning steps: 1 minute, then 10 minutes. */
        val DEFAULT_LEARNING_STEPS_MILLIS: List<Long> = listOf(60_000L, 600_000L)

        /** py-fsrs default relearning step after a lapse: 10 minutes. */
        val DEFAULT_RELEARNING_STEPS_MILLIS: List<Long> = listOf(600_000L)

        /** py-fsrs `maximum_interval` default (100 years). */
        const val DEFAULT_MAXIMUM_INTERVAL_DAYS: Int = 36500

        private const val DAY_MILLIS: Long = 86_400_000L
        private const val MIN_STABILITY: Double = 0.001
        private const val MIN_DIFFICULTY: Double = 1.0
        private const val MAX_DIFFICULTY: Double = 10.0

        private fun clampStability(stability: Double): Double =
            stability.coerceAtLeast(MIN_STABILITY)

        private fun clampDifficulty(difficulty: Double): Double =
            difficulty.coerceIn(MIN_DIFFICULTY, MAX_DIFFICULTY)

        /**
         * Whole days between two instants with Python `timedelta.days`
         * semantics (floor division, including for clock-skew negatives).
         */
        private fun elapsedDays(now: Long, lastReview: Long): Long {
            val delta = now - lastReview
            val quotient = delta / DAY_MILLIS
            return if (delta < 0L && quotient * DAY_MILLIS != delta) quotient - 1L else quotient
        }
    }
}

/**
 * The four FSRS grades. [value] is the numeric grade used by the formulas
 * (`Again=1`, `Hard=2`, `Good=3`, `Easy=4`), matching py-fsrs `Rating`.
 */
@Serializable
enum class ReviewRating(val value: Int) {
    @SerialName("again")
    Again(1),

    @SerialName("hard")
    Hard(2),

    @SerialName("good")
    Good(3),

    @SerialName("easy")
    Easy(4),
}

/**
 * py-fsrs `State` values: a card is Learning until its first multi-step pass,
 * Review once scheduled in days, and Relearning after a lapse.
 */
@Serializable
enum class ReviewState(val value: Int) {
    @SerialName("learning")
    Learning(1),

    @SerialName("review")
    Review(2),

    @SerialName("relearning")
    Relearning(3),
}

/**
 * Persisted FSRS memory state for one graph node.
 *
 * Field names are the JSON keys. `due` / `lastReview` are UTC epoch
 * milliseconds; `lastReview == null` means the node has never been reviewed.
 * [step] is the index into the learning/relearning steps and is `null` once in
 * [ReviewState.Review] (py-fsrs `Card` shape, plus the graph [nodeId]).
 *
 * @property nodeId graph node this review state belongs to (opaque id)
 * @property due next review instant, epoch millis
 * @property stability FSRS stability S in days, or null before the first review
 * @property difficulty FSRS difficulty D in [1, 10], or null before the first review
 * @property reps total reviews applied (scheduler bookkeeping)
 * @property lapses number of `Review -> Again` lapses (scheduler bookkeeping)
 * @property lastReview instant of the previous review, epoch millis
 * @property state current FSRS state
 * @property step learning/relearning step index, null in Review
 */
@Serializable
data class ReviewCard(
    val nodeId: String,
    val due: Long,
    val stability: Double? = null,
    val difficulty: Double? = null,
    val reps: Int = 0,
    val lapses: Int = 0,
    val lastReview: Long? = null,
    val state: ReviewState = ReviewState.Learning,
    val step: Int? = null,
) {
    /** True until the first review is applied. */
    val isNew: Boolean
        get() = state == ReviewState.Learning && lastReview == null
}

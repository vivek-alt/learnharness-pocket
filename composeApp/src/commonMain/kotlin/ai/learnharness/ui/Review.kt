package ai.learnharness.ui

import ai.learnharness.core.app.ReviewController
import ai.learnharness.core.review.ReviewRating
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** Human label for a graph node id (`arg_12` → "Argument 12"). */
fun prettyNodeName(id: String): String {
    val cleaned = id.substringAfterLast(':').replace('_', ' ').trim()
    return cleaned.split(' ')
        .filter { it.isNotEmpty() }
        .joinToString(" ") { word -> word.replaceFirstChar { it.uppercase() } }
}

/**
 * The spaced-repetition queue. One card at a time on phones: the front is the
 * idea, the four grades are the whole interaction, and the queue count is
 * never a fake progress bar.
 */
@Composable
fun ReviewContent(controller: ReviewController, modifier: Modifier = Modifier) {
    val state by controller.state.collectAsState()

    Column(modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LhPill("${state.dueCount} due")
            Spacer(Modifier.padding(horizontal = 4.dp))
            LhPill("${state.totalCount} saved", tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (state.dueCards.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                EmptyState(
                    icon = LhIcon.Book,
                    title = if (state.totalCount == 0) "Nothing to review yet" else "Queue is clear",
                    body = if (state.totalCount == 0) {
                        "Cards appear as lessons add ideas to your graph."
                    } else {
                        "Come back later — the scheduler will surface the next batch when it is due."
                    },
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(state.dueCards, key = { it.nodeId }) { card ->
                    LhCard {
                        Column(Modifier.padding(18.dp)) {
                            Text(
                                prettyNodeName(card.nodeId),
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "Seen ${card.reps}× · ${card.lapses} lapses · ${card.state.name.lowercase()}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(14.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                GradeChip("Again", ReviewRating.Again) { controller.grade(card.nodeId, it) }
                                GradeChip("Hard", ReviewRating.Hard) { controller.grade(card.nodeId, it) }
                                GradeChip("Good", ReviewRating.Good) { controller.grade(card.nodeId, it) }
                                GradeChip("Easy", ReviewRating.Easy) { controller.grade(card.nodeId, it) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GradeChip(label: String, rating: ReviewRating, onGrade: (ReviewRating) -> Unit) {
    val accents = LocalHarnessAccents.current
    val tint = when (rating) {
        ReviewRating.Again -> MaterialTheme.colorScheme.error
        ReviewRating.Hard -> accents.warning
        ReviewRating.Good -> MaterialTheme.colorScheme.primary
        ReviewRating.Easy -> accents.success
    }
    androidx.compose.material3.OutlinedButton(
        onClick = { onGrade(rating) },
        shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, tint.copy(alpha = 0.55f)),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp),
        modifier = Modifier.height(40.dp),
    ) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = tint)
    }
}

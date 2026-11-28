package ai.learnharness.ui

import ai.learnharness.core.app.PracticeHistoryView
import ai.learnharness.core.practice.PracticeHistoryEntry
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * The practice log (UI plan A1/A6).
 *
 * Read-only on purpose: a problem is a moment, not a form. Every card is the
 * transcript's own record — the statement the tutor posed, what the learner
 * wrote, the verdict, and the solution that was hidden until the conclusion.
 * Tapping a card returns to the lesson it belongs to.
 */
@Composable
fun PracticeHistoryScreen(
    view: PracticeHistoryView,
    onBack: () -> Unit,
    onOpenChat: (String) -> Unit,
    onStartPractice: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        LhTopBar(
            title = "Practice",
            subtitle = view.totals.summary(),
            onBack = onBack,
        )
        PracticeHistoryList(
            view = view,
            onOpenChat = onOpenChat,
            onStartPractice = onStartPractice,
            modifier = Modifier.weight(1f),
        )
    }
}

/**
 * The log's body, without a top bar — used by the Practice home tab, where the
 * shelf header already names the surface.
 */
@Composable
fun PracticeHistoryList(
    view: PracticeHistoryView,
    onOpenChat: (String) -> Unit,
    onStartPractice: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (view.entries.isEmpty()) {
        EmptyState(
            icon = LhIcon.Dumbbell,
            title = "No practice yet",
            body = "Practice problems appear here after you solve one. Each shows your thinking, the verdict and the solution you worked toward.",
            modifier = modifier,
            action = { PrimaryButton("Start a practice session", onClick = onStartPractice, icon = LhIcon.Play) },
        )
        return
    }
    Column(
        modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Group by session without mutating state mid-composition.
        val grouped = remember(view) {
            view.entries.groupBy { it.chatTitle }.map { (title, rows) -> title to rows }
        }
        for ((title, rows) in grouped) {
            SectionLabel(title, modifier = Modifier.padding(start = 4.dp, top = 4.dp))
            for (entry in rows) {
                PracticeCard(entry = entry, onOpen = { onOpenChat(entry.chatId) })
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(
            "Practice history is read from your lessons. Nothing is stored twice, so deleting a session removes its problems here too.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun PracticeCard(entry: PracticeHistoryEntry, onOpen: () -> Unit) {
    val accents = LocalHarnessAccents.current
    val attempt = entry.attempt
    var showThinking by remember(attempt.problemCallId) { mutableStateOf(false) }
    var showSolution by remember(attempt.problemCallId) { mutableStateOf(false) }

    val (statusText, statusTint) = when {
        !attempt.concluded -> "open" to MaterialTheme.colorScheme.onSurfaceVariant
        attempt.outcome == "dismissed" -> "skipped" to MaterialTheme.colorScheme.onSurfaceVariant
        attempt.outcome == "correct" -> "correct" to accents.success
        attempt.outcome == "partial" -> "partly right" to accents.warning
        attempt.outcome == "incorrect" -> "not yet" to MaterialTheme.colorScheme.error
        else -> "concluded" to MaterialTheme.colorScheme.onSurfaceVariant
    }

    LhCard(onClick = onOpen) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val mode = attempt.mode
                if (mode != null) {
                    LhPill(mode, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(6.dp))
                }
                if (attempt.drewAnswer) {
                    LhPill("drawn", tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(6.dp))
                }
                Spacer(Modifier.weight(1f))
                LhPill(statusText, tint = statusTint)
            }
            Spacer(Modifier.height(10.dp))
            Text(
                attempt.statement,
                style = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Serif),
                maxLines = if (showThinking || showSolution) Int.MAX_VALUE else 4,
                overflow = TextOverflow.Ellipsis,
            )

            val thinking = attempt.thinking
            if (thinking != null) {
                Spacer(Modifier.height(10.dp))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
                        .clickable { showThinking = !showThinking }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    Column {
                        Text(
                            if (showThinking) "Hide your thinking" else "Your thinking",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (showThinking) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                thinking,
                                style = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic),
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            } else {
                Spacer(Modifier.height(8.dp))
                Text(
                    if (attempt.concluded) "You moved on without writing your thinking." else "Waiting for your answer.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            attempt.verdict?.let { verdict ->
                Spacer(Modifier.height(10.dp))
                Text(
                    verdict,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            val solution = attempt.solution
            if (solution != null && attempt.concluded) {
                Spacer(Modifier.height(10.dp))
                Row(
                    Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { showSolution = !showSolution }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LhIconView(
                        LhIcon.ChevronRight,
                        size = 13.dp,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (showSolution) "Hide the model solution" else "Show the model solution",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (showSolution) {
                    Spacer(Modifier.height(6.dp))
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Text(
                            solution,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
    }
}

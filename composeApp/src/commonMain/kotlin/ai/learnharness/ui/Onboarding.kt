package ai.learnharness.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

private data class TourPage(
    val icon: LhIcon,
    val title: String,
    val body: String,
)

private val TOUR = listOf(
    TourPage(
        LhIcon.Sparkle,
        "A tutor, not a search box",
        "LearnHarness probes what you already know, plans a route, then teaches one reasoning step at a time — with the step you're on always in view.",
    ),
    TourPage(
        LhIcon.Dumbbell,
        "Practice beats re-reading",
        "You write your thinking first. The solution stays hidden until you commit, then the teacher grades the reasoning, not just the answer.",
    ),
    TourPage(
        LhIcon.Graph,
        "Everything you learn is connected",
        "Each lesson folds into a knowledge graph. Review pulls due ideas back on a spaced schedule, and the graph shows the gaps worth filling next.",
    ),
)

/**
 * The first-run tour. Deliberately short (three swipes), skippable, and
 * replayable from Settings → About. It teaches the three things the app does
 * that a chat box does not: probing, practice, and the graph.
 */
@Composable
fun OnboardingOverlay(onDone: () -> Unit) {
    val pager = rememberPagerState(pageCount = { TOUR.size })
    val scope = rememberCoroutineScope()
    val last = pager.currentPage == TOUR.lastIndex

    Box(
        Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(
                        MaterialTheme.colorScheme.background,
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.10f),
                    ),
                ),
            )
            .statusBarsPadding(),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "LearnHarness",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onDone) { Text("Skip") }
        }

        HorizontalPager(
            state = pager,
            modifier = Modifier.fillMaxSize().padding(top = 44.dp),
        ) { page ->
            val item = TOUR[page]
            Column(
                Modifier.fillMaxSize().padding(horizontal = 32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    Modifier
                        .size(104.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.13f)),
                    contentAlignment = Alignment.Center,
                ) {
                    LhIconView(item.icon, tint = MaterialTheme.colorScheme.primary, size = 46.dp, stroke = 1.6.dp)
                }
                Spacer(Modifier.height(28.dp))
                Text(
                    item.title,
                    style = MaterialTheme.typography.headlineMedium,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    item.body,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }

        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 20.dp),
        ) {
            Dots(TOUR.size, pager.currentPage)
            Spacer(Modifier.height(18.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!last) {
                    TextButton(onClick = onDone) { Text("Skip tour") }
                }
                Spacer(Modifier.weight(1f))
                PrimaryButton(
                    text = if (last) "Start learning" else "Next",
                    onClick = {
                        if (last) {
                            onDone()
                        } else {
                            scope.launch { pager.animateScrollToPage(pager.currentPage + 1) }
                        }
                    },
                    icon = if (last) LhIcon.Sparkle else LhIcon.ChevronRight,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "Swipe to move between pages",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp),
            )
            Spacer(Modifier.width(1.dp))
        }
    }
}

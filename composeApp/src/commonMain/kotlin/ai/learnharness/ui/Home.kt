package ai.learnharness.ui

import ai.learnharness.core.app.GraphController
import ai.learnharness.core.app.HarnessService
import ai.learnharness.core.app.PracticeHistoryController
import ai.learnharness.core.app.PracticeHistoryView
import ai.learnharness.core.app.ReviewController
import ai.learnharness.core.contracts.ChatKind
import ai.learnharness.core.contracts.ChatListItem
import ai.learnharness.core.practice.practiceTotals
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType

enum class HomeTab(val label: String, val icon: LhIcon) {
    Lessons("Lessons", LhIcon.Book),
    Practice("Practice", LhIcon.Dumbbell),
    Review("Review", LhIcon.Layers),
    Graph("Graph", LhIcon.Graph),
}

/**
 * The home surface: one scrolling shelf of lessons, the review queue and the
 * graph as tabs, plus the two ways to start work. Long-press a row for
 * rename/delete instead of putting two buttons on every card.
 */
@Composable
fun HomeScreen(
    service: HarnessService,
    onOpenChat: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenProviders: () -> Unit,
    reviewController: ReviewController?,
    graphController: GraphController?,
    practiceHistory: PracticeHistoryController? = null,
    onCapturePage: (() -> Unit)?,
    onStartTutorial: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var tab by remember { mutableStateOf(HomeTab.Lessons) }
    var sessions by remember { mutableStateOf(service.listSessions()) }
    var query by remember { mutableStateOf("") }
    var practiceView by remember {
        mutableStateOf(practiceHistory?.read() ?: PracticeHistoryView(emptyList(), practiceTotals(emptyList())))
    }
    var actionsFor by remember { mutableStateOf<ChatListItem?>(null) }
    var renaming by remember { mutableStateOf<ChatListItem?>(null) }
    var deleting by remember { mutableStateOf<ChatListItem?>(null) }
    val haptics = LocalHapticFeedback.current

    LaunchedEffect(tab) {
        sessions = service.listSessions()
        // Practice history is a fold over the records: re-read it whenever the
        // shelf is touched, so a problem solved in a lesson shows up here.
        if (tab == HomeTab.Practice) practiceView = practiceHistory?.read() ?: practiceView
    }

    fun reload() {
        sessions = service.listSessions()
    }

    fun start(kind: ChatKind) {
        val record = service.createSession(
            if (kind == ChatKind.PRACTICE) "Practice" else "New lesson",
            kind,
        )
        reload()
        onOpenChat(record.id)
    }

    Column(modifier.fillMaxSize()) {
        Column(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 20.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("LearnHarness", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        when (tab) {
                            HomeTab.Lessons -> "Your lessons"
                            HomeTab.Practice -> "Practice log"
                            HomeTab.Review -> "Review queue"
                            HomeTab.Graph -> "Knowledge graph"
                        },
                        style = MaterialTheme.typography.headlineMedium,
                    )
                }
                LhIconButton(LhIcon.Palette, onClick = onOpenProviders, contentDescription = "Providers")
                LhIconButton(LhIcon.Settings, onClick = onOpenSettings, contentDescription = "Settings")
            }
        }

        Box(Modifier.weight(1f)) {
            when (tab) {
                HomeTab.Lessons -> LessonsTab(
                    sessions = sessions,
                    query = query,
                    onQueryChange = { query = it },
                    onStart = { start(ChatKind.TEACH) },
                    onPractice = { start(ChatKind.PRACTICE) },
                    onOpen = onOpenChat,
                    onLongPress = { session ->
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        actionsFor = session
                    },
                    onCapturePage = onCapturePage,
                    onStartTutorial = onStartTutorial,
                )
                HomeTab.Practice -> if (practiceHistory != null) {
                    PracticeHistoryList(
                        view = practiceView,
                        onOpenChat = onOpenChat,
                        onStartPractice = { start(ChatKind.PRACTICE) },
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("Practice history isn't wired in this build.")
                    }
                }
                HomeTab.Review -> if (reviewController != null) {
                    ReviewContent(reviewController)
                } else {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("Reviews aren't wired in this build.")
                    }
                }
                HomeTab.Graph -> if (graphController != null) {
                    GraphContent(graphController)
                } else {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("The graph isn't wired in this build.")
                    }
                }
            }
        }

        NavigationBar(
            containerColor = MaterialTheme.colorScheme.surface,
            tonalElevation = 0.dp,
            modifier = Modifier.navigationBarsPadding(),
        ) {
            HomeTab.entries.forEach { entry ->
                NavigationBarItem(
                    selected = tab == entry,
                    onClick = { tab = entry },
                    icon = { LhIconView(entry.icon, size = 21.dp) },
                    label = { Text(entry.label, style = MaterialTheme.typography.labelSmall) },
                    colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = MaterialTheme.colorScheme.primary,
                        selectedTextColor = MaterialTheme.colorScheme.primary,
                        indicatorColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                        unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
                )
            }
        }
    }

    actionsFor?.let { session ->
        LhActionSheet(onDismiss = { actionsFor = null }) {
            SheetHandle()
            Text(
                session.title,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            ActionRow(LhIcon.Play, "Open") {
                actionsFor = null
                onOpenChat(session.id)
            }
            ActionRow(LhIcon.Edit, "Rename") {
                actionsFor = null
                renaming = session
            }
            ActionRow(LhIcon.Trash, "Delete", danger = true) {
                actionsFor = null
                deleting = session
            }
            Spacer(Modifier.height(8.dp))
            HorizontalDivider()
            ActionRow(LhIcon.Search, "Find another lesson") {
                actionsFor = null
                tab = HomeTab.Lessons
            }
        }
    }

    renaming?.let { session ->
        var draft by remember(session.id) { mutableStateOf(session.title) }
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text("Rename lesson") },
            text = {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val title = draft.trim()
                    if (title.isNotEmpty()) {
                        service.renameSession(session.id, title)
                        reload()
                    }
                    renaming = null
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text("Cancel") } },
        )
    }

    deleting?.let { session ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete this lesson?") },
            text = {
                Text("\"${session.title}\" and its background jobs will be removed. The knowledge graph is kept.")
            },
            confirmButton = {
                TextButton(onClick = {
                    service.deleteSession(session.id)
                    reload()
                    deleting = null
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun ActionRow(icon: LhIcon, label: String, danger: Boolean = false, onClick: () -> Unit) {
    val tint = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    Row(
        Modifier
            .fillMaxWidth()
            .clickableRow(onClick)
            .padding(horizontal = 24.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LhIconView(icon, tint = tint, size = 20.dp)
        Spacer(Modifier.width(14.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge, color = tint)
    }
}

private fun Modifier.clickableRow(onClick: () -> Unit): Modifier = this.clickable(onClick = onClick)

@Composable
private fun LessonsTab(
    sessions: List<ChatListItem>,
    query: String,
    onQueryChange: (String) -> Unit,
    onStart: () -> Unit,
    onPractice: () -> Unit,
    onOpen: (String) -> Unit,
    onLongPress: (ChatListItem) -> Unit,
    onCapturePage: (() -> Unit)?,
    onStartTutorial: () -> Unit,
) {
    val filtered = remember(sessions, query) {
        if (query.isBlank()) sessions
        else sessions.filter { it.title.contains(query, ignoreCase = true) }
    }

    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(horizontal = 20.dp)) {
            SearchField(query, onQueryChange)
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PrimaryButton("New lesson", onStart, modifier = Modifier.weight(1f), icon = LhIcon.Add)
                QuietButton("Practice", onPractice, modifier = Modifier.weight(1f), icon = LhIcon.Dumbbell)
            }
            if (onCapturePage != null) {
                Spacer(Modifier.height(10.dp))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .clickableRow(onCapturePage)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LhIconView(LhIcon.Search, size = 18.dp, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Scan a page", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Camera OCR, or share text/PDFs into LearnHarness",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    LhIconView(LhIcon.ChevronRight, size = 16.dp, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Spacer(Modifier.height(14.dp))
        }

        if (sessions.isEmpty()) {
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                EmptyState(
                    icon = LhIcon.Book,
                    title = "No lessons yet",
                    body = "Start with a question you can't quite answer. The tutor probes first, then teaches.",
                    action = { PrimaryButton("Start a lesson", onStart, icon = LhIcon.Add) },
                )
                TextButton(onClick = onStartTutorial) { Text("See how it works") }
            }
        } else if (filtered.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    "No lesson matches “$query”.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 20.dp, end = 20.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(filtered, key = { it.id }) { session ->
                    SessionCard(
                        session = session,
                        onClick = { onOpen(session.id) },
                        onLongClick = { onLongPress(session) },
                    )
                }
            }
        }
    }
}

@Composable
private fun SessionCard(session: ChatListItem, onClick: () -> Unit, onLongClick: () -> Unit) {
    LhCard(onClick = onClick, onLongClick = onLongClick) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    session.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontFamily = FontFamily.Serif,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    LhPill(
                        if (session.kind == ChatKind.PRACTICE) "Practice" else "Lesson",
                        tint = if (session.kind == ChatKind.PRACTICE) MaterialTheme.colorScheme.tertiary
                        else MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "${session.messageCount} messages · ${session.phase.name.lowercase()}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            AnimatedVisibility(session.busy, enter = fadeIn(), exit = fadeOut()) {
                Box(
                    Modifier
                        .padding(start = 8.dp)
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary),
                )
            }
            Spacer(Modifier.width(8.dp))
            LhIconView(LhIcon.ChevronRight, size = 16.dp, tint = MaterialTheme.colorScheme.outline)
        }
    }
}

@Composable
private fun SearchField(query: String, onChange: (String) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surface)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LhIconView(LhIcon.Search, size = 18.dp, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(10.dp))
        Box(Modifier.weight(1f)) {
            if (query.isEmpty()) {
                Text(
                    "Search lessons",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            BasicTextField(
                value = query,
                onValueChange = onChange,
                singleLine = true,
                textStyle = LocalTextStyle.current.merge(MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface)),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (query.isNotEmpty()) {
            LhIconButton(LhIcon.Close, onClick = { onChange("") }, size = 32.dp, iconSize = 16.dp, contentDescription = "Clear search")
        }
    }
}

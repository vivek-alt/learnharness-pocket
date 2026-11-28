package ai.learnharness.ui

import ai.learnharness.DictationController
import ai.learnharness.DictationState
import ai.learnharness.SpeechOutput
import ai.learnharness.core.agent.loop.AgentEvent
import ai.learnharness.core.app.HarnessService
import ai.learnharness.core.contracts.PlanNodeStatus
import ai.learnharness.core.contracts.PlanTree
import ai.learnharness.core.contracts.derivedNodeStatus
import ai.learnharness.core.contracts.derivePlanStatusesLh
import ai.learnharness.core.input.AnswerInput
import ai.learnharness.core.input.ChatInput
import ai.learnharness.core.input.NextInput
import ai.learnharness.core.input.TextInput
import ai.learnharness.core.input.ThinkingInput
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.activeProblemOf
import ai.learnharness.core.question.QuestionKind
import ai.learnharness.core.question.buildAnswer
import ai.learnharness.core.question.pendingQuestionOf
import ai.learnharness.core.question.questionDataForDock
import ai.learnharness.core.serial.str
import ai.learnharness.core.view.LhViewMessage
import ai.learnharness.core.view.LhViewPart
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private val STARTERS = listOf(
    "Explain why a hash table lookup is O(1) on average",
    "I keep confusing variance and standard deviation",
    "Quiz me on the Krebs cycle",
)

/**
 * The lesson transcript.
 *
 * Structure is deliberately flat: one thin header, the transcript, then a
 * dock (question/practice) or the composer — never both. That is what makes
 * the back gesture, the IME and the answer card agree about where the bottom
 * of the screen is.
 */
@Composable
fun ChatScreen(
    service: HarnessService,
    chatId: String,
    onBack: () -> Unit,
    dictation: DictationController? = null,
    speech: SpeechOutput? = null,
    modifier: Modifier = Modifier,
) {
    var messages by remember(chatId) { mutableStateOf(service.view(chatId)) }
    var draft by remember(chatId) { mutableStateOf("") }
    var busy by remember(chatId) { mutableStateOf(service.isBusy(chatId)) }
    var showPlan by remember(chatId) { mutableStateOf(false) }
    var error by remember(chatId) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val snackbar = remember { SnackbarHostState() }

    val record = service.getRecord(chatId)
    val title = record?.title ?: "Lesson"
    val planTree = record?.tree
    val practiceProblem = record?.let { activeProblemOf(it.messages) }
    val hadConcludedProblem = messages.any { message -> message.parts.any { it.type == "tool-conclude" } }
    val pending = pendingQuestionOf(messages)
    val dockQuestion = pending?.let { questionDataForDock(it.toolCallId, it.tool, it.input) }
    val dictationState = rememberDictationState(dictation)

    val submit: (ChatInput) -> Unit = { input ->
        if (!busy) {
            busy = true
            error = null
            scope.launch {
                try {
                    service.send(chatId, input).collect { event ->
                        if (event is AgentEvent.MessageEnd) messages = service.view(chatId)
                        messages = service.view(chatId)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    error = failure.message?.takeIf { it.isNotBlank() } ?: "The turn stopped. Try again."
                } finally {
                    busy = false
                    messages = service.view(chatId)
                }
            }
        }
    }

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.size - 1)
    }

    LaunchedEffect(error) {
        error?.let { snackbar.showSnackbar(it) }
    }

    // Dictation result: append the final transcript to whatever is drafted.
    LaunchedEffect(dictationState) {
        val result = dictationState
        if (result is DictationState.Result) {
            draft = if (draft.isBlank()) result.text else draft.trimEnd() + " " + result.text
            dictation?.clear()
        }
    }

    val atBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull() ?: return@derivedStateOf true
            last.index >= info.totalItemsCount - 1
        }
    }

    Box(modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            LhTopBar(
                title = title,
                subtitle = buildString {
                    append(if (record?.kind?.name == "PRACTICE") "Practice" else "Lesson")
                    append(" · ")
                    append("${messages.size} messages")
                    if (busy) append(" · thinking…")
                },
                onBack = onBack,
                actions = {
                    if (planTree?.nodes?.isNotEmpty() == true) {
                        LhIconButton(LhIcon.Layers, onClick = { showPlan = true }, contentDescription = "Plan")
                    }
                    if (busy) {
                        LhIconButton(
                            LhIcon.Stop,
                            onClick = {
                                service.abort(chatId)
                                busy = false
                                messages = service.view(chatId)
                            },
                            tint = MaterialTheme.colorScheme.error,
                            contentDescription = "Stop",
                        )
                    }
                },
            )

            if (messages.isEmpty()) {
                StarterPanel(
                    modifier = Modifier.weight(1f),
                    onStarter = { submit(TextInput(it)) },
                )
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    state = listState,
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(
                        start = 18.dp, end = 18.dp, top = 16.dp, bottom = 24.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    items(messages, key = { it.id }) { message ->
                        MessageRow(message, speech)
                    }
                    if (busy) {
                        item("thinking-indicator") {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                PulseBar(58.dp)
                                Spacer(Modifier.width(8.dp))
                                PulseBar(34.dp)
                            }
                        }
                    }
                }
            }

            if (hadConcludedProblem && !busy && dockQuestion == null && practiceProblem == null) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.End,
                ) {
                    QuietButton("Next step", onClick = { submit(NextInput) }, icon = LhIcon.ChevronRight)
                }
            }

            when {
                dockQuestion != null && pending != null -> QuestionDock(
                    question = dockQuestion,
                    busy = busy,
                    onSubmit = { request ->
                        submit(
                            AnswerInput(
                                toolCallId = pending.toolCallId,
                                answer = buildAnswer(dockQuestion, request, pending.tool),
                            ),
                        )
                    },
                )
                practiceProblem != null -> PracticeDock(
                    statement = practiceProblem.input.str("statement") ?: "Practice problem",
                    busy = busy,
                    onSubmit = { thinking -> submit(ThinkingInput(practiceProblem.toolCallId, thinking)) },
                )
                else -> Composer(
                    draft = draft,
                    onDraftChange = { draft = it },
                    busy = busy,
                    dictation = dictation,
                    dictationState = dictationState,
                    onSend = {
                        val text = draft.trim()
                        if (text.isNotEmpty()) {
                            draft = ""
                            submit(TextInput(text))
                        }
                    },
                    onStop = {
                        service.abort(chatId)
                        busy = false
                    },
                )
            }
        }

        AnimatedVisibility(
            visible = !atBottom && messages.isNotEmpty(),
            modifier = Modifier.align(Alignment.BottomEnd).padding(end = 18.dp, bottom = 96.dp),
            enter = fadeIn() + scaleIn(initialScale = 0.8f),
            exit = fadeOut(),
        ) {
            Box(
                Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surface)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape)
                    .clickable {
                        scope.launch {
                            if (messages.isNotEmpty()) listState.animateScrollToItem(messages.size - 1)
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                LhIconView(LhIcon.ArrowUp, size = 20.dp, tint = MaterialTheme.colorScheme.primary)
            }
        }

        SnackbarHost(snackbar, modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding())
    }

    if (showPlan && planTree != null) {
        LhActionSheet(onDismiss = { showPlan = false }) {
            SheetHandle()
            PlanSheetContent(planTree, record?.messages.orEmpty())
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun PlanSheetContent(tree: PlanTree, messages: List<LhMessage>) {
    val statuses = derivePlanStatusesLh(tree, messages)
    Column(Modifier.padding(horizontal = 22.dp)) {
        Text("Plan", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(10.dp))
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            for (node in tree.nodes) {
                val status = derivedNodeStatus(statuses, node.id)
                val marker = when (status) {
                    PlanNodeStatus.CURRENT -> "▸"
                    PlanNodeStatus.VISITED -> "✓"
                    PlanNodeStatus.UPCOMING -> "·"
                }
                Row(verticalAlignment = Alignment.Top) {
                    Text(
                        marker,
                        style = MaterialTheme.typography.titleMedium,
                        color = if (status == PlanNodeStatus.CURRENT) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.width(24.dp),
                    )
                    Column {
                        Text(
                            node.title,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = if (status == PlanNodeStatus.CURRENT) FontWeight.SemiBold else FontWeight.Normal,
                        )
                        node.summary?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StarterPanel(modifier: Modifier = Modifier, onStarter: (String) -> Unit) {
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .size(72.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center,
        ) {
            LhIconView(LhIcon.Sparkle, tint = MaterialTheme.colorScheme.primary, size = 32.dp)
        }
        Spacer(Modifier.height(16.dp))
        Text("What should we learn?", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(6.dp))
        Text(
            "Ask in your own words. The tutor probes first, then teaches one step at a time.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
        Spacer(Modifier.height(22.dp))
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            STARTERS.forEach { starter ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
                        .clickable { onStarter(starter) }
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(starter, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    LhIconView(LhIcon.ChevronRight, size = 15.dp, tint = MaterialTheme.colorScheme.outline)
                }
            }
        }
    }
}

@Composable
private fun Composer(
    draft: String,
    onDraftChange: (String) -> Unit,
    busy: Boolean,
    dictation: DictationController?,
    dictationState: DictationState,
    onSend: () -> Unit,
    onStop: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        val listening = dictationState as? DictationState.Listening
        if (listening != null && listening.text.isNotBlank()) {
            Text(
                listening.text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        if (dictationState is DictationState.Failed) {
            Text(
                dictationState.message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        Row(verticalAlignment = Alignment.Bottom) {
            Box(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(22.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f), RoundedCornerShape(22.dp))
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                if (draft.isEmpty()) {
                    Text(
                        "Ask anything, or reply…",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                BasicTextField(
                    value = draft,
                    onValueChange = onDraftChange,
                    enabled = !busy,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (dictation != null && dictation.available) {
                Spacer(Modifier.width(6.dp))
                LhIconButton(
                    icon = if (dictationState is DictationState.Listening) LhIcon.Stop else LhIcon.Mic,
                    onClick = {
                        if (dictationState is DictationState.Listening) dictation.stop() else dictation.start()
                    },
                    tint = if (dictationState is DictationState.Listening) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    contentDescription = "Dictate",
                )
            }
            Spacer(Modifier.width(6.dp))
            if (busy) {
                LhIconButton(
                    LhIcon.Stop,
                    onClick = onStop,
                    tint = MaterialTheme.colorScheme.error,
                    background = MaterialTheme.colorScheme.error.copy(alpha = 0.12f),
                    contentDescription = "Stop",
                )
            } else {
                LhIconButton(
                    LhIcon.Send,
                    onClick = onSend,
                    enabled = draft.isNotBlank(),
                    tint = if (draft.isNotBlank()) MaterialTheme.colorScheme.onPrimary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    background = if (draft.isNotBlank()) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.surfaceVariant,
                    contentDescription = "Send",
                )
            }
        }
    }
}

@Composable
private fun MessageRow(message: LhViewMessage, speech: SpeechOutput?) {
    val isUser = message.role == "user"
    if (isUser) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            Column(
                Modifier
                    .fillMaxWidth(0.86f)
                    .clip(RoundedCornerShape(20.dp))
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f))
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                for (part in message.parts) {
                    if (part.type == "text" && part.text != null) {
                        Text(part.text ?: "", style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        }
        return
    }

    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Teacher",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            if (message.parts.any { it.type == "reasoning" }) {
                Spacer(Modifier.width(6.dp))
                LhPill("reasoning", tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.height(6.dp))
        for (part in message.parts) {
            PartRow(part)
        }
        val spokenText = message.parts
            .mapNotNull { part -> if (part.type == "text") part.text else null }
            .joinToString("\n\n")
            .trim()
        if (spokenText.isNotEmpty() && speech != null && speech.available) {
            val reading by speech.speaking.collectAsState()
            Spacer(Modifier.height(4.dp))
            Row(
                Modifier
                    .clip(CircleShape)
                    .clickable { if (reading) speech.stop() else speech.speak(spokenText) }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LhIconView(LhIcon.Play, size = 14.dp, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(6.dp))
                Text(
                    if (reading) "Stop" else "Read aloud",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun PartRow(part: LhViewPart) {
    val accents = LocalHarnessAccents.current
    when {
        part.type == "text" && part.text != null -> {
            Text(
                part.text ?: "",
                style = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Serif),
            )
            Spacer(Modifier.height(6.dp))
        }
        part.type == "reasoning" && part.text != null -> {
            var open by remember(part.text) { mutableStateOf(false) }
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                    .clickable { open = !open }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(
                    if (open) "Hide reasoning" else "Show reasoning",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (open) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        part.text ?: "",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
        }
        part.type.startsWith("tool-") -> {
            LhPill(
                part.type.removePrefix("tool-"),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 2.dp),
            )
        }
        part.type == "image" && part.image != null -> {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(140.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(accents.surface),
                contentAlignment = Alignment.Center,
            ) {
                LhIconView(LhIcon.Layers, size = 26.dp, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        else -> Unit
    }
}

/** Compose-safe read of a nullable controller's dictation state. */
@Composable
private fun rememberDictationState(controller: DictationController?): DictationState {
    if (controller == null) return DictationState.Idle
    return controller.state.collectAsState().value
}

package ai.learnharness.ui

import ai.learnharness.DictationController
import ai.learnharness.DictationState
import ai.learnharness.core.question.AnswerRequest
import ai.learnharness.core.question.QuestionData
import ai.learnharness.core.question.QuestionKind
import ai.learnharness.core.question.QuestionMode
import ai.learnharness.ui.md.MarkdownText
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp

/** A small labelled text area used by the docks and the composer. */
@Composable
fun LhTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    minHeight: Int = 0,
    enabled: Boolean = true,
    singleLine: Boolean = false,
    /** When set, the field grows a mic: the answer docks are where you talk. */
    dictation: DictationController? = null,
) {
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            if (dictation != null && dictation.available) {
                DictationMic(
                    dictation = dictation,
                    enabled = enabled,
                    onText = { spoken ->
                        val joined = if (value.isBlank()) spoken else value.trimEnd() + " " + spoken
                        onValueChange(joined)
                    },
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                .border(
                    1.dp,
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                    RoundedCornerShape(14.dp),
                )
                .then(if (minHeight > 0) Modifier.height(minHeight.dp) else Modifier)
                .padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                enabled = enabled,
                singleLine = singleLine,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                keyboardOptions = KeyboardOptions(imeAction = if (singleLine) ImeAction.Done else ImeAction.Default),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/**
 * The mic shared by every dictating field: start/stop, and hand the final
 * transcript back exactly once. State is cleared after delivery so the same
 * result cannot be appended twice by a recomposition.
 */
@Composable
private fun DictationMic(
    dictation: DictationController,
    enabled: Boolean,
    onText: (String) -> Unit,
) {
    val state = dictation.state.collectAsState().value
    val listening = state is DictationState.Listening
    LaunchedEffect(state) {
        if (state is DictationState.Result) {
            val text = state.text.trim()
            dictation.clear()
            if (text.isNotEmpty()) onText(text)
        }
    }
    LhIconButton(
        icon = if (listening) LhIcon.Stop else LhIcon.Mic,
        onClick = { if (listening) dictation.stop() else dictation.start() },
        enabled = enabled,
        size = 30.dp,
        iconSize = 17.dp,
        tint = if (listening) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        contentDescription = if (listening) "Stop dictation" else "Dictate",
    )
}

/**
 * The dock that hosts whatever the teacher is asking. It sits above the
 * composer, never covers the transcript, and every option is a full-width
 * tap target with a letter badge (A/B/C…), matching the desktop's answer
 * letters without the keyboard-first chrome.
 */
@Composable
fun QuestionDock(
    question: QuestionData,
    busy: Boolean,
    onSubmit: (AnswerRequest) -> Unit,
    modifier: Modifier = Modifier,
    dictation: DictationController? = null,
) {
    var selected by remember(question.id) { mutableStateOf(emptySet<String>()) }
    var text by remember(question.id) { mutableStateOf("") }
    var other by remember(question.id) { mutableStateOf("") }
    var thinking by remember(question.id) { mutableStateOf("") }
    var showThinking by remember(question.id) { mutableStateOf(false) }

    val heading = when (question.kind) {
        QuestionKind.QUIZ -> "Quiz"
        QuestionKind.EXPLAIN -> "Explain it back"
        QuestionKind.ASK -> "A question"
    }
    val canSubmit = selected.isNotEmpty() || text.isNotBlank() || other.isNotBlank()

    Column(
        modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .border(
                1.dp,
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
            )
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            LhPill(heading, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(8.dp))
            if (question.mode == QuestionMode.MULTI_SELECT) {
                LhPill("choose all", tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        MarkdownText(question.question, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold))
        question.context?.let {
            MarkdownText(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        if (question.options.isNotEmpty()) {
            question.options.forEachIndexed { index, option ->
                val value = option.value ?: option.label
                val checked = value in selected
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(
                            if (checked) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                        )
                        .border(
                            1.dp,
                            if (checked) MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                            RoundedCornerShape(14.dp),
                        )
                        .clickable(enabled = !busy) {
                            selected = when {
                                checked -> selected - value
                                question.mode == QuestionMode.MULTI_SELECT -> selected + value
                                else -> setOf(value)
                            }
                        }
                        .padding(horizontal = 12.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier
                            .size(26.dp)
                            .clip(CircleShape)
                            .background(
                                if (checked) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.surfaceVariant,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            ('A' + index).toString(),
                            style = MaterialTheme.typography.labelMedium,
                            color = if (checked) MaterialTheme.colorScheme.onPrimary
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    MarkdownText(option.label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                }
            }
            if (question.kind == QuestionKind.ASK) {
                LhTextField(
                    other,
                    { other = it },
                    label = "Something else (optional)",
                    enabled = !busy,
                    singleLine = true,
                    dictation = dictation,
                )
            }
        }

        if (question.kind == QuestionKind.EXPLAIN || (question.kind == QuestionKind.ASK && question.mode == QuestionMode.TEXT)) {
            LhTextField(
                text,
                { text = it },
                label = if (question.kind == QuestionKind.EXPLAIN) "Your explanation" else "Your answer",
                minHeight = 96,
                enabled = !busy,
                dictation = dictation,
            )
        }

        if (showThinking) {
            LhTextField(
                thinking,
                { thinking = it },
                label = "Thinking (optional)",
                minHeight = 64,
                enabled = !busy,
                dictation = dictation,
            )
        } else {
            Text(
                "Add your reasoning",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.clickable(enabled = !busy) { showThinking = true },
            )
        }

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PrimaryButton(
                text = "Submit",
                onClick = {
                    onSubmit(
                        AnswerRequest(
                            values = selected.toList().takeIf { it.isNotEmpty() },
                            text = text.trim().takeIf { it.isNotEmpty() },
                            other = other.trim().takeIf { it.isNotEmpty() },
                            thinking = thinking.trim().takeIf { it.isNotEmpty() },
                        ),
                    )
                },
                enabled = !busy && canSubmit,
                modifier = Modifier.weight(1f),
            )
            if (question.kind == QuestionKind.QUIZ) {
                QuietButton(
                    text = "I don't know",
                    onClick = {
                        onSubmit(
                            AnswerRequest(
                                dontKnow = true,
                                thinking = thinking.trim().takeIf { it.isNotEmpty() },
                            ),
                        )
                    },
                    enabled = !busy,
                )
            }
        }
    }
}

/**
 * The practice dock: statement + the learner's thinking, with the one rule
 * that matters spelled out — the model solution stays hidden until this is
 * committed.
 */
@Composable
fun PracticeDock(
    statement: String,
    busy: Boolean,
    onSubmit: (String) -> Unit,
    modifier: Modifier = Modifier,
    dictation: DictationController? = null,
) {
    var thinking by remember(statement) { mutableStateOf("") }
    Column(
        modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .border(
                1.dp,
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
            )
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            LhPill("Practice", tint = MaterialTheme.colorScheme.tertiary)
            Spacer(Modifier.width(8.dp))
            Text(
                "solution hidden until you commit",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        MarkdownText(statement, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold))
        LhTextField(
            thinking,
            { thinking = it },
            label = "Your thinking",
            minHeight = 116,
            enabled = !busy,
            dictation = dictation,
        )
        PrimaryButton(
            text = "Submit thinking",
            onClick = { onSubmit(thinking.trim()) },
            enabled = !busy && thinking.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
            icon = LhIcon.Send,
        )
    }
}

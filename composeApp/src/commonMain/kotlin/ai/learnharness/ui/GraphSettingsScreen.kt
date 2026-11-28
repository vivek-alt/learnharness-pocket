package ai.learnharness.ui

import ai.learnharness.core.app.GraphDepthController
import ai.learnharness.core.app.GraphDepthView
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp

/**
 * Graph depth: how much transcript one extraction run may carry, and whether
 * the home draws the canvas or the chain list.
 *
 * The budget is the only knob with a real cost story (small batches pay the
 * graph-carrying prompt overhead more often), so it is the only number on the
 * screen. Its floor comes from core — never hard-coded here — and there is no
 * ceiling on purpose: a large budget only delays extraction.
 */
@Composable
fun GraphSettingsScreen(
    controller: GraphDepthController,
    onBack: () -> Unit,
    onChange: () -> Unit,
) {
    var epoch by remember { mutableStateOf(0) }
    val view = remember(epoch) { controller.read() }

    fun refresh() {
        epoch += 1
        onChange()
    }

    Column(Modifier.fillMaxSize()) {
        LhTopBar(
            title = "Knowledge graph",
            subtitle = "Extraction depth and how the graph is drawn",
            onBack = onBack,
        )
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SectionLabel("Extraction")
            LhCard {
                LhRow(
                    "Extract ideas from lessons",
                    hint = "Turns finished lessons into graph nodes and review cards",
                    icon = LhIcon.Graph,
                    trailing = {
                        Switch(checked = view.enabled, onCheckedChange = {
                            controller.setEnabled(it)
                            refresh()
                        })
                    },
                )
                GraphDivider()
                ChunkBudgetRow(view) { tokens ->
                    controller.setChunkTokens(tokens)
                    refresh()
                }
            }
            Text(
                "Smaller batches extract sooner and stay closer to what was just said, larger " +
                    "batches cost less per run but arrive later — every run also carries the " +
                    "whole graph, so nothing below ${view.chunkFloor} tokens is accepted.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            if (!view.enabled) {
                Text(
                    "Extraction is off, so the budget is unused until you turn it back on.",
                    style = MaterialTheme.typography.bodySmall,
                    color = LocalHarnessAccents.current.warning,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }

            SectionLabel("Canvas")
            LhCard {
                LhRow(
                    "Render the graph canvas",
                    hint = "Off shows the chain list instead. Your graph data is untouched.",
                    icon = LhIcon.Layers,
                    trailing = {
                        Switch(checked = view.rendering, onCheckedChange = {
                            controller.setRendering(it)
                            refresh()
                        })
                    },
                )
            }
            Text(
                "The canvas is a display choice, not a data switch: turning it off never " +
                    "deletes nodes, chains or review cards.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun ChunkBudgetRow(view: GraphDepthView, onPick: (Long) -> Unit) {
    LhRow(
        "Chunk budget",
        hint = "Tokens batched into one extraction run",
        icon = LhIcon.Dumbbell,
        trailing = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ChunkStepButton("−") {
                    onPick((view.extractionChunkTokens - CHUNK_STEP).coerceAtLeast(view.chunkFloor))
                }
                Text(
                    formatTokens(view.extractionChunkTokens),
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(horizontal = 6.dp),
                )
                ChunkStepButton("+") {
                    onPick(view.extractionChunkTokens + CHUNK_STEP)
                }
            }
        },
    )
}

/** Matches the private StepButton in Settings.kt (copied, not shared). */
@Composable
private fun ChunkStepButton(label: String, onClick: () -> Unit) {
    Box(
        Modifier
            .size(34.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
    }
}

/** Same metrics as the private divider in Settings.kt (copied, not shared). */
@Composable
private fun GraphDivider() {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(start = 62.dp)
            .height(1.dp)
            .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)),
    )
}

/** 4,096 — the settings record stores a plain Long; the screen groups it. */
private fun formatTokens(value: Long): String {
    val digits = value.toString()
    val out = StringBuilder()
    for ((index, char) in digits.withIndex()) {
        if (index > 0 && (digits.length - index) % 3 == 0) out.append(',')
        out.append(char)
    }
    return out.toString()
}

/** The stepper's grain. The floor itself comes from core. */
private const val CHUNK_STEP = 512L

package ai.learnharness.ui

import ai.learnharness.core.app.PluginRow
import ai.learnharness.core.app.PluginsController
import ai.learnharness.core.plugins.spi.GuidanceAgent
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp

/**
 * Plugins (Phase 7, native SPI).
 *
 * The one thing this screen must not do is imply a marketplace. Plugins here
 * are compiled into the app; the list is honest about which are live, which are
 * declared but unimplemented, and which the host refused and why. Enabling one
 * has a visible effect on the very next turn (prompt guidance, and the problem
 * type's tool), which is why the screen shows the exact text each package adds.
 */
@Composable
fun PluginsScreen(
    controller: PluginsController,
    onBack: () -> Unit,
    onChange: () -> Unit,
) {
    var revision by remember { mutableStateOf(0) }
    val view = remember(controller, revision) { controller.read() }
    var notice by remember { mutableStateOf<String?>(null) }
    var previewAgent by remember { mutableStateOf<GuidanceAgent?>(null) }

    fun refresh() {
        revision += 1
        onChange()
    }

    Column(Modifier.fillMaxSize()) {
        LhTopBar(title = "Plugins", subtitle = view.summary(), onBack = onBack)
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "Plugins are compiled into this app — nothing is downloaded or evaluated at runtime, and a plugin never sees your keys or files.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )

            for (row in view.rows) {
                PluginCard(
                    row = row,
                    onToggle = { enabled ->
                        val refusal = controller.setEnabled(row.id, enabled)
                        notice = refusal
                        refresh()
                    },
                    onPreviewGuidance = if (row.enabled && row.available && row.id == "drawing") {
                        { previewAgent = GuidanceAgent.PRACTICE }
                    } else {
                        null
                    },
                )
            }

            notice?.let { message ->
                Text(
                    message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }

            val agent = previewAgent
            if (agent != null) {
                val text = controller.guidance(agent)
                SectionLabel("What a plugin adds to the ${agent.name.lowercase()} prompt")
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                ) {
                    Text(
                        if (text.isBlank()) "No plugin currently adds anything to this prompt." else text,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Serif),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }

            Spacer(Modifier.height(10.dp))
            Text(
                "A package that fails admission contributes nothing and says why — a half-live plugin is harder to explain than a disabled one.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun PluginCard(
    row: PluginRow,
    onToggle: (Boolean) -> Unit,
    onPreviewGuidance: (() -> Unit)?,
) {
    val accents = LocalHarnessAccents.current
    LhCard {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(row.name, style = MaterialTheme.typography.titleMedium)
                    Text(
                        "v${row.version} · ${row.author}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                when {
                    !row.available -> LhPill("not yet", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    row.error != null -> LhPill("refused", tint = MaterialTheme.colorScheme.error)
                    else -> Switch(checked = row.enabled, onCheckedChange = onToggle, enabled = row.canEnable)
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                row.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    row.contribution,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (row.error != null) MaterialTheme.colorScheme.error else accents.success,
                    modifier = Modifier.weight(1f),
                )
                if (onPreviewGuidance != null) {
                    Text(
                        "See prompt text",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onPreviewGuidance() }
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                    )
                }
            }
            if (onPreviewGuidance != null) {
                Spacer(Modifier.height(2.dp))
                Text(
                    "Takes effect on the next practice turn.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

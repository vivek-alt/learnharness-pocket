package ai.learnharness.ui

import ai.learnharness.core.app.MODEL_CACHE_CHOICES
import ai.learnharness.core.app.ModelsController
import ai.learnharness.core.app.ModelsView
import ai.learnharness.core.app.PickerModel
import ai.learnharness.core.app.RoleModelView
import ai.learnharness.core.app.SlotModelView
import ai.learnharness.core.app.cacheHint
import ai.learnharness.core.app.cacheLabel
import ai.learnharness.core.app.slotTitle
import ai.learnharness.core.app.thinkingLabel
import ai.learnharness.core.settings.BackgroundModelRole
import ai.learnharness.core.settings.CacheRetention
import ai.learnharness.core.settings.MODEL_SLOTS
import ai.learnharness.core.settings.ModelSlotName
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * Models: the three capability slots (strong / cheap / vision), each with a
 * catalog-picked model, a thinking level and a prompt-cache preference, plus
 * per-role overrides for the background agents.
 *
 * Stateless in shape: everything persistent lives behind [ModelsController];
 * this screen keeps only its own transient state (which tab is open, the search
 * text, the open sheet).
 */
@Composable
fun ModelsScreen(
    controller: ModelsController,
    onBack: () -> Unit,
    onChange: () -> Unit,
) {
    var view by remember(controller) { mutableStateOf(controller.read()) }
    var slotName by remember { mutableStateOf(ModelSlotName.STRONG) }
    var query by remember(slotName) { mutableStateOf("") }
    var sheetRole by remember { mutableStateOf<RoleModelView?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var refreshing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun reload() {
        view = controller.read()
        onChange()
    }

    Column(Modifier.fillMaxSize()) {
        LhTopBar(
            title = "Models",
            subtitle = "Strong runs the lesson; cheap runs the background jobs",
            onBack = onBack,
            actions = {
                LhIconButton(
                    LhIcon.Refresh,
                    onClick = {
                        if (!refreshing) {
                            refreshing = true
                            scope.launch {
                                status = controller.refresh()
                                view = controller.read()
                                refreshing = false
                            }
                        }
                    },
                    enabled = !refreshing,
                    contentDescription = "Refresh the model catalog",
                )
            },
        )

        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (view.modelsNotConfigured) NotConfiguredBanner()
            status?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }

            SlotTabs(slotName) { picked ->
                slotName = picked
                confirmClear = false
            }

            val slot = view.slot(slotName)
            Text(
                slot.caption,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )

            if (slot.configured) {
                SlotCard(slot, onClear = { confirmClear = true })
            } else {
                EmptyState(
                    icon = LhIcon.Sparkle,
                    title = "No ${slot.title.lowercase()} model yet",
                    body = "${slot.caption}. Pick one from the catalog below.",
                )
            }

            if (slot.configured && slot.thinkingLevels.isNotEmpty()) {
                ThinkingSection(slot) { level ->
                    controller.setSlotThinking(slotName, level)
                    reload()
                }
            } else if (slot.configured) {
                Text(
                    "This model does not publish thinking levels, so it always runs at its own default.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }

            if (slot.configured) {
                CacheSection(slot) { retention ->
                    controller.setSlotCache(slotName, retention)
                    reload()
                }
            }

            ModelCatalogSection(
                controller = controller,
                view = view,
                query = query,
                onQueryChange = { query = it },
                selectedSlot = slot,
                onPick = { model ->
                    controller.setSlotModel(slotName, model.provider, model.id)
                    reload()
                },
            )

            RoleOverridesSection(view.roles) { role -> sheetRole = role }

            Text(
                "A role uses its own model when you set one, otherwise its slot's model. Thinking levels ride with the model and clamp to what it supports.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            Spacer(Modifier.height(8.dp))
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear the ${view.slot(slotName).title.lowercase()} model?") },
            text = {
                Text(
                    "New lessons wait until a model is picked again. The thinking level and cache preference are kept.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    controller.clearSlot(slotName)
                    confirmClear = false
                    reload()
                }) { Text("Clear", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("Cancel") }
            },
        )
    }

    sheetRole?.let { role ->
        RolePickerSheet(
            controller = controller,
            role = role,
            models = view.models,
            onPick = { model ->
                if (model == null) {
                    controller.clearRole(role.role)
                } else {
                    controller.setRoleModel(role.role, model.provider, model.id)
                }
                sheetRole = null
                reload()
            },
            onDismiss = { sheetRole = null },
        )
    }
}

@Composable
private fun NotConfiguredBanner() {
    val warning = LocalHarnessAccents.current.warning
    LhCard {
        LhRow(
            title = "Models are not configured",
            hint = "Lessons cannot start until the strong slot has a model.",
            icon = LhIcon.Info,
            iconTint = warning,
            trailing = { LhPill("not configured", tint = warning) },
        )
    }
}

@Composable
private fun SlotTabs(selected: ModelSlotName, onPick: (ModelSlotName) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        MODEL_SLOTS.forEach { name ->
            val active = name == selected
            Box(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(13.dp))
                    .background(if (active) MaterialTheme.colorScheme.surface else Color.Transparent)
                    .clickable { onPick(name) }
                    .heightIn(min = 44.dp)
                    .padding(horizontal = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    slotTitle(name),
                    style = MaterialTheme.typography.labelLarge,
                    color = if (active) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun SlotCard(slot: SlotModelView, onClear: () -> Unit) {
    LhCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        slot.label.orEmpty(),
                        style = MaterialTheme.typography.titleMedium,
                        fontFamily = FontFamily.Serif,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "${slot.provider.orEmpty()} · ${slot.contextLabel}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(8.dp))
                LhPill(slot.slot.wireName(), tint = MaterialTheme.colorScheme.primary)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (slot.vision) LhPill("vision")
                if (slot.reasoning) LhPill("reasoning")
                val level = slot.thinkingLevel
                if (level != null) LhPill("thinking ${thinkingLabel(level)}")
                val retention = slot.cacheRetention
                if (retention != null) LhPill("cache ${cacheLabel(retention)}")
            }
            Text(
                slot.costLabel ?: "No published price for this connection.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!slot.inCatalog) {
                Text(
                    "This model is not in the catalog on this device. Refresh, or check its provider key in Connections.",
                    style = MaterialTheme.typography.bodySmall,
                    color = LocalHarnessAccents.current.warning,
                )
            }
            if (slot.slot == ModelSlotName.VISION && slot.inCatalog && !slot.vision) {
                Text(
                    "This model cannot read images. Figures and PDF pages in the vision slot need an image-capable model.",
                    style = MaterialTheme.typography.bodySmall,
                    color = LocalHarnessAccents.current.warning,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                QuietButton("Clear", onClick = onClear, icon = LhIcon.Trash)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ThinkingSection(slot: SlotModelView, onPick: (String) -> Unit) {
    SectionLabel("Thinking level")
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        slot.thinkingLevels.forEach { level ->
            LhChip(
                label = thinkingLabel(level),
                selected = slot.thinkingLevel == level,
                onClick = { onPick(level) },
            )
        }
    }
    Text(
        "Only the levels this model supports are offered; a model swap clamps the choice to the nearest one.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 4.dp),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CacheSection(slot: SlotModelView, onPick: (CacheRetention?) -> Unit) {
    SectionLabel("Prompt cache")
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        MODEL_CACHE_CHOICES.forEach { retention ->
            val active = slot.cacheRetention == retention
            LhChip(
                label = cacheLabel(retention),
                selected = active,
                onClick = { onPick(if (active) null else retention) },
            )
        }
    }
    val currentRetention = slot.cacheRetention
    Text(
        if (currentRetention == null) {
            "Not set — the provider's own retention applies. ${cacheHint(CacheRetention.SHORT)}"
        } else {
            cacheHint(currentRetention)
        },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 4.dp),
    )
}

@Composable
private fun LhChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .clip(CircleShape)
            .background(
                if (selected) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
            )
            .clickable(onClick = onClick)
            .heightIn(min = 44.dp)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun ModelCatalogSection(
    controller: ModelsController,
    view: ModelsView,
    query: String,
    onQueryChange: (String) -> Unit,
    selectedSlot: SlotModelView,
    onPick: (PickerModel) -> Unit,
) {
    SectionLabel(slotTitle(selectedSlot.slot) + " model")
    LhTextField(query, onQueryChange, label = "Search provider, name or id", singleLine = true)

    val rows = remember(query, view.models) { controller.pickList(query) }
    val shown = rows.take(MAX_PICKER_ROWS)

    when {
        view.models.isEmpty() -> {
            LhCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("No models in the catalog yet", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Add a provider key in Connections, then tap refresh. A custom OpenAI-compatible endpoint shows its models here too.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        rows.isEmpty() -> {
            LhCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("No model matches \"${query.trim()}\"", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Try a provider name, a model family or part of an id.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        else -> {
            LhCard {
                shown.forEachIndexed { index, model ->
                    if (index > 0) RowDivider()
                    ModelRow(
                        model = model,
                        selected = selectedSlot.provider == model.provider && selectedSlot.id == model.id,
                        onClick = { onPick(model) },
                    )
                }
            }
            if (rows.size > shown.size) {
                Text(
                    "Showing the first ${shown.size} of ${rows.size}. Narrow the search to see the rest.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun ModelRow(model: PickerModel, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                model.label,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "${model.provider} · ${model.contextLabel}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (model.vision) LhPill("vision")
                if (model.reasoning) LhPill("reasoning")
                Text(
                    model.costLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (selected) {
            Spacer(Modifier.width(8.dp))
            LhIconView(LhIcon.Check, size = 18.dp, tint = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun RoleOverridesSection(roles: List<RoleModelView>, onOpen: (RoleModelView) -> Unit) {
    SectionLabel("Role overrides")
    LhCard {
        roles.forEachIndexed { index, role ->
            if (index > 0) RowDivider()
            LhRow(
                title = role.title,
                hint = when {
                    role.overridden -> "${role.effectiveLabel ?: role.overrideId} · ${role.overrideProvider}"
                    role.effectiveLabel != null -> "Inherits ${role.slotTitle} · ${role.effectiveLabel}"
                    else -> "Inherits ${role.slotTitle} · no model in that slot yet"
                },
                icon = roleIcon(role.role),
                onClick = { onOpen(role) },
                trailing = {
                    LhPill(
                        if (role.overridden) "override" else "inherits",
                        tint = if (role.overridden) LocalHarnessAccents.current.bold
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(6.dp))
                    LhIconView(LhIcon.ChevronRight, size = 15.dp, tint = MaterialTheme.colorScheme.outline)
                },
            )
        }
    }
}

@Composable
private fun RolePickerSheet(
    controller: ModelsController,
    role: RoleModelView,
    models: List<PickerModel>,
    onPick: (PickerModel?) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val rows = remember(query, models) { controller.pickList(query) }.take(MAX_PICKER_ROWS)

    LhActionSheet(onDismiss = onDismiss) {
        SheetHandle()
        Column(
            Modifier.padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                role.title,
                style = MaterialTheme.typography.titleMedium,
                fontFamily = FontFamily.Serif,
            )
            Text(
                "Uses the ${role.slotTitle} model unless you pin one here.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            LhRow(
                title = "Inherit the ${role.slotTitle} model",
                hint = if (role.overridden) "Removes this role's override" else "Already inheriting",
                icon = if (role.overridden) LhIcon.Check else null,
                onClick = { onPick(null) },
            )
            LhTextField(query, { query = it }, label = "Search models", singleLine = true)

            if (rows.isEmpty()) {
                Text(
                    if (models.isEmpty()) {
                        "No models in the catalog yet. Add a provider key in Connections, then refresh."
                    } else {
                        "No model matches \"${query.trim()}\"."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                )
            } else {
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(rows, key = { it.provider + ":" + it.id }) { model ->
                        ModelRow(
                            model = model,
                            selected = role.overrideProvider == model.provider && role.overrideId == model.id,
                            onClick = { onPick(model) },
                        )
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
        }
    }
}

@Composable
private fun RowDivider() {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(start = 62.dp)
            .height(1.dp)
            .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)),
    )
}

private fun roleIcon(role: BackgroundModelRole): LhIcon = when (role) {
    BackgroundModelRole.RESEARCHER -> LhIcon.Search
    BackgroundModelRole.DEMO_BUILDER -> LhIcon.Play
    BackgroundModelRole.VISUAL_MAKER -> LhIcon.Palette
    BackgroundModelRole.EXTRACTOR -> LhIcon.Graph
    BackgroundModelRole.AUDITOR -> LhIcon.Shield
    BackgroundModelRole.SIDE_QUESTION -> LhIcon.Info
}

/** The slot's own wire name, for the small pill on the card. */
private fun ModelSlotName.wireName(): String = when (this) {
    ModelSlotName.STRONG -> "strong"
    ModelSlotName.CHEAP -> "cheap"
    ModelSlotName.VISION -> "vision"
}

private const val MAX_PICKER_ROWS = 40

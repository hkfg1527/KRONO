package com.example.myapplication.presentation.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selectableGroup
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.itemsIndexed
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.FilledTonalIconButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.OutlinedButton
import androidx.wear.compose.material3.RadioButton
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.Text
import com.example.myapplication.BuildConfig
import com.example.myapplication.R
import com.example.myapplication.agent.ReasoningEffort
import com.example.myapplication.presentation.RotaryBus
import com.example.myapplication.presentation.ui.metrics.rememberScreenMetrics
import com.example.myapplication.presentation.ui.settings.stylekit.TerminalPalette
import com.example.myapplication.presentation.ui.settings.stylekit.TerminalText
import com.example.myapplication.presentation.ui.theme.Wear
import com.example.myapplication.presentation.ui.theme.dangerButtonColors
import com.example.myapplication.presentation.ui.theme.errorNoticeCardColors
import kotlinx.coroutines.launch
import kotlin.math.floor

/** 终端页的表冠闸门持有者：退出必须释放（`RotaryBus` 按持有者计数，不是布尔量）。 */
private const val TerminalValveOwner = "settings-terminal"

/**
 * 终端档设置页：外层列表、分组头、开关、按钮、编辑/调校/记忆浮层统一采用
 * Wear Compose Material 3 官方组件；等宽终端状态预览与文本输入保留在官方 `Card` 内。
 */
@Composable
fun TerminalSettingsScreen(
    store: SettingsStore,
    onBack: () -> Unit,
    migrationAvailable: Boolean = false,
    initialValues: SettingsValues? = null,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val listState = rememberTransformingLazyColumnState()

    val valuesState = remember(store) { mutableStateOf(initialValues ?: store.uiSnapshot()) }
    val editingState = remember { mutableStateOf<SettingsKey?>(null) }
    val overlayState = remember { mutableStateOf<SettingsKey?>(null) }
    val fetchingModelsState = remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val requestBackgroundTaskChange = rememberBackgroundTaskToggle(store) {
        valuesState.value = store.uiSnapshot()
    }

    val values = valuesState.value
    val sections = remember(values, migrationAvailable) {
        buildSettingsSections(values, migrationAvailable)
    }

    DisposableEffect(Unit) {
        RotaryBus.acquire(TerminalValveOwner)
        onDispose { RotaryBus.release(TerminalValveOwner) }
    }

    val overlay = overlayState.value
    LaunchedEffect(store, overlay) {
        if (overlay == null) {
            store.refreshActionLabels()
            valuesState.value = store.withActionLabels(valuesState.value)
        }
    }

    if (overlay == SettingsKey.LOCAL_TASK_DETAILS) {
        val close = { overlayState.value = null }
        BackHandler(onBack = close)
        LocalTaskDetailsPage(onBack = close)
        return
    }
    if (overlay == SettingsKey.REMINDERS_MANAGE) {
        val close = { overlayState.value = null }
        BackHandler(onBack = close)
        RemindersPage(onBack = close)
        return
    }
    if (overlay == SettingsKey.CURRENT_CAPABILITIES) {
        val close = { overlayState.value = null }
        BackHandler(onBack = close)
        CurrentCapabilitiesPage(onBack = close)
        return
    }
    if (overlay == SettingsKey.OWNER_ARTIFACTS) {
        val close = { overlayState.value = null }
        BackHandler(onBack = close)
        OwnerArtifactsPage(onBack = close)
        return
    }
    if (overlay == SettingsKey.LEGACY_HISTORY_MIGRATION) {
        val close = { overlayState.value = null }
        BackHandler(onBack = close)
        LegacyHistoryMaintenancePage(onBack = close)
        return
    }
    if (overlay == SettingsKey.MODEL_REVIEW_OPEN) {
        val close = { overlayState.value = null }
        BackHandler(onBack = close)
        OwnerToolsPage(onBack = close, initialPage = OwnerToolEntry.MODELS)
        return
    }
    if (overlay == SettingsKey.EXTENSIONS_OPEN) {
        val close = { overlayState.value = null }
        BackHandler(onBack = close)
        OwnerToolsPage(onBack = close, initialPage = OwnerToolEntry.EXTENSIONS)
        return
    }
    if (overlay == SettingsKey.LOCAL_PTY_OPEN) {
        val close = { overlayState.value = null }
        BackHandler(onBack = close)
        OwnerToolsPage(onBack = close, initialPage = OwnerToolEntry.TERMINAL)
        return
    }
    if (overlay == SettingsKey.ABOUT) {
        val close = {
            valuesState.value = store.uiSnapshot()
            overlayState.value = null
        }
        BackHandler(onBack = close)
        AboutPage(onBack = close)
        return
    }

    val editKey = editingState.value
    if (editKey != null) {
        val editItem = sections.flatMap { it.items }.firstOrNull { it.key == editKey }
        if (editItem != null) {
            TerminalTextEditor(
                titleRes = editItem.titleRes,
                key = editKey,
                secret = (editItem.control as? SettingControl.Text)?.secret == true,
                store = store,
                onDone = {
                    valuesState.value = store.uiSnapshot()
                    editingState.value = null
                },
                onCancel = { editingState.value = null },
            )
            return
        } else {
            editingState.value = null
        }
    }

    when (overlay) {
        SettingsKey.MODEL_CONFIG -> {
            val tuning = sections.flatMap { it.items }
                .firstOrNull { it.key == SettingsKey.MODEL_CONFIG }
                ?.control as? SettingControl.ModelTuning
            if (tuning != null) {
                TerminalModelTuningOverlay(
                    tuning = tuning,
                    values = values,
                    store = store,
                    onChanged = { valuesState.value = store.uiSnapshot() },
                    onClose = { overlayState.value = null },
                )
                return
            } else {
                overlayState.value = null
            }
        }
        SettingsKey.MEMORY_MANAGE -> {
            TerminalMemoryOverlay(
                store = store,
                onChanged = { valuesState.value = store.uiSnapshot() },
                onClose = { overlayState.value = null },
            )
            return
        }
        else -> Unit
    }

    val monoStyle = remember {
        TextStyle(
            color = TerminalPalette.Foreground,
            fontFamily = FontFamily.Monospace,
            fontSize = TerminalGrid.FontSizeSp.sp,
            lineHeight = TerminalGrid.FontSizeSp.sp,
        )
    }
    val monoDimStyle = remember(monoStyle) {
        monoStyle.copy(color = TerminalPalette.ForegroundDim)
    }
    val screenMetrics = rememberScreenMetrics()
    val measurer = rememberTextMeasurer()
    val charPx = remember(measurer, monoStyle) {
        measurer.measure(AnnotatedString("0"), monoStyle).size.width.toFloat().coerceAtLeast(1f)
    }
    val previewCells = remember(screenMetrics.widthDp, density.density, charPx) {
        val screenPx = with(density) { screenMetrics.widthDp.dp.toPx() }
        val linePx = TerminalGrid.linePx(density.density)
        val marginPx = TerminalGrid.marginPx(density.density)
        val lines = TerminalGrid.linesFor(
            screenSizePx = screenPx,
            linePx = linePx,
            marginPx = marginPx,
            minRowWidthPx = TerminalGrid.minRowWidthPx(density.density),
        )
        val centerRowWidth = TerminalGrid.rowWidthPx(screenPx, lines, lines / 2, linePx, marginPx)
        floor(centerRowWidth / charPx).toInt().coerceIn(12, TerminalText.RULE_CELLS)
    }

    fun activateAction(item: SettingItem, control: SettingControl.Action) {
        when {
            control.actionId == ACTION_MODEL_REVIEW ||
                control.actionId == ACTION_EXTENSIONS ||
                control.actionId == ACTION_LOCAL_PTY ||
                control.actionId == ACTION_ABOUT ||
                control.actionId == ACTION_LEGACY_HISTORY_MIGRATION ||
                control.actionId == ACTION_OWNER_ARTIFACTS ||
                control.actionId == ACTION_CURRENT_CAPABILITIES ||
                control.actionId == ACTION_LOCAL_TASK_DETAILS ||
                control.actionId == ACTION_REMINDERS -> {
                overlayState.value = item.key
                context.vibrateConfirm()
            }
            control.actionId == ACTION_DIAG_EXPORT -> {
                val path = store.exportDiagnostics()
                if (path.isEmpty()) context.vibrateTick() else context.vibrateConfirm()
            }
            control.actionId == ACTION_REPLAY_ONBOARDING -> {
                if (store.replayOnboarding()) context.vibrateConfirm() else context.vibrateTick()
            }
            control.actionId == ACTION_FETCH_MODELS && !fetchingModelsState.value -> {
                fetchingModelsState.value = true
                context.vibrateTick()
                scope.launch {
                    val outcome = store.fetchRemoteModels()
                    fetchingModelsState.value = false
                    valuesState.value = store.uiSnapshot()
                    if (outcome is ModelFetchOutcome.Success) {
                        context.vibrateConfirm()
                    } else {
                        context.vibrateTick()
                    }
                }
            }
            control.actionId == ACTION_NET_DIAG && !fetchingModelsState.value -> {
                fetchingModelsState.value = true
                context.vibrateTick()
                scope.launch {
                    runCatching { store.runNetworkDiagnostics() }
                    fetchingModelsState.value = false
                    valuesState.value = store.uiSnapshot()
                    context.vibrateConfirm()
                }
            }
            else -> context.vibrateTick()
        }
        valuesState.value = store.uiSnapshot()
    }

    fun nudgeNumber(item: SettingItem, control: SettingControl.Number, steps: Int) {
        if (!item.enabled) return
        store.applyNumber(
            item.key,
            stepNumber(control.value, steps, control.min, control.max, control.step),
        )
        valuesState.value = store.uiSnapshot()
        context.vibrateTick()
    }

    val totalItems = remember(sections) { sections.sumOf { it.items.size } }

    BackHandler(enabled = true) { onBack() }

    SettingsScreenScaffold(
        state = listState,
        onBack = onBack,
        rowSpacing = SettingsLayout.DetailRowSpacing,
    ) { motion ->
        item(key = "terminal_banner") {
            SettingsRowFrame(index = 0, motion = motion) {
                ListHeader(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "${TerminalText.BANNER_NAME} ${TerminalText.versionLabel(BuildConfig.VERSION_NAME)}".trim(),
                        color = TerminalPalette.Foreground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        item(key = "terminal_preview") {
            SettingsRowFrame(index = 1, motion = motion) {
                Card(
                    shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.cardColors(containerColor = TerminalPalette.Background),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        BasicText(
                            text = TerminalText.sectionHeader(
                                stringResource(R.string.settings_style_terminal),
                                previewCells,
                            ),
                            style = monoDimStyle,
                            maxLines = 1,
                            overflow = TextOverflow.Clip,
                        )
                        BasicText(
                            text = "${TerminalText.ROW_PREFIX}${values.modelName.ifBlank { "-" }}",
                            style = monoStyle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        BasicText(
                            text = "${TerminalText.READONLY_INDENT}${sections.size}s / ${totalItems}i  ${TerminalText.CURSOR_BLOCK}",
                            style = monoDimStyle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        var rowIndex = 2
        sections.forEach { section ->
            val sectionHeaderIndex = rowIndex++
            item(key = "section_${section.id}") {
                SettingsRowFrame(index = sectionHeaderIndex, motion = motion) {
                    ListHeader(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = stringResource(section.titleRes),
                            color = TerminalPalette.Foreground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            items(section.items, key = { item -> "item_${item.key.name}" }) { item ->
                val currentRowIndex = rowIndex++
                SettingsRowFrame(index = currentRowIndex, motion = motion) {
                    TerminalSettingItemRow(
                        item = item,
                        monoStyle = monoStyle,
                        monoDimStyle = monoDimStyle,
                        onToggle = { next ->
                            if (item.key == SettingsKey.BACKGROUND_TASKS) {
                                requestBackgroundTaskChange(next)
                            } else {
                                store.applyToggle(item.key, next)
                            }
                            context.vibrateConfirm()
                            valuesState.value = store.uiSnapshot()
                        },
                        onCycleChoice = { control ->
                            store.applyChoice(item.key, store.nextChoice(item.key, control))
                            context.vibrateConfirm()
                            valuesState.value = store.uiSnapshot()
                        },
                        onEditText = {
                            editingState.value = item.key
                            context.vibrateConfirm()
                        },
                        onNudgeNumber = { control, steps ->
                            nudgeNumber(item, control, steps)
                        },
                        onCopyInfo = { control ->
                            val label = context.getString(item.titleRes)
                            if (context.copySettingText(label, control.copyText)) {
                                context.vibrateConfirm()
                            } else {
                                context.vibrateTick()
                            }
                        },
                        onOpenOverlay = {
                            overlayState.value = item.key
                            context.vibrateConfirm()
                        },
                        onRunAction = { control -> activateAction(item, control) },
                    )
                }
            }
        }

        val backIndex = rowIndex
        item(key = "terminal_back") {
            SettingsRowFrame(index = backIndex, motion = motion) {
                OutlinedButton(
                    onClick = onBack,
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                    label = {
                        Text(
                            text = stringResource(R.string.settings_detail_back),
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                )
            }
        }
    }
}

@Composable
private fun TerminalSettingItemRow(
    item: SettingItem,
    monoStyle: TextStyle,
    monoDimStyle: TextStyle,
    onToggle: (Boolean) -> Unit,
    onCycleChoice: (SettingControl.Choice) -> Unit,
    onEditText: () -> Unit,
    onNudgeNumber: (SettingControl.Number, Int) -> Unit,
    onCopyInfo: (SettingControl.Info) -> Unit,
    onOpenOverlay: () -> Unit,
    onRunAction: (SettingControl.Action) -> Unit,
) {
    val title = stringResource(item.titleRes)
    val valueText = terminalValueText(item)

    when (val control = item.control) {
        is SettingControl.Toggle -> SwitchButton(
            checked = control.on,
            onCheckedChange = onToggle,
            enabled = item.enabled,
            modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
            label = {
                Text(
                    text = title,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            },
        )
        is SettingControl.Choice -> FilledTonalButton(
            onClick = { onCycleChoice(control) },
            enabled = item.enabled,
            modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
            label = {
                Text(
                    text = title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            secondaryLabel = {
                Text(
                    text = valueText,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = TerminalPalette.Foreground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
        )
        is SettingControl.Number -> Card(
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            contentPadding = SettingsLayout.RowContentPadding,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                BasicText(
                    text = valueText,
                    style = if (item.enabled) monoStyle else monoDimStyle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedButton(
                        onClick = { onNudgeNumber(control, -1) },
                        enabled = item.enabled,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = Wear.Size.Touch)
                            .semantics { contentDescription = "$title -" },
                        label = {
                            Text(
                                text = "-",
                                style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace),
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        },
                    )
                    OutlinedButton(
                        onClick = { onNudgeNumber(control, 1) },
                        enabled = item.enabled,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = Wear.Size.Touch)
                            .semantics { contentDescription = "$title +" },
                        label = {
                            Text(
                                text = "+",
                                style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace),
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        },
                    )
                }
            }
        }
        is SettingControl.Text -> FilledTonalButton(
            onClick = onEditText,
            enabled = item.enabled,
            modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
            icon = {
                Icon(
                    painter = painterResource(R.drawable.ic_edit_24),
                    contentDescription = null,
                    tint = TerminalPalette.Foreground,
                    modifier = Modifier.size(18.dp),
                )
            },
            label = {
                Text(
                    text = title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            secondaryLabel = {
                Text(
                    text = valueText,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = TerminalPalette.Foreground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
        )
        is SettingControl.Info -> Card(
            onClick = { onCopyInfo(control) },
            enabled = item.enabled,
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = TerminalPalette.Background),
            contentPadding = SettingsLayout.RowContentPadding,
            modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                CardHeaderRow(
                    iconRes = R.drawable.ic_m3_network_24,
                    title = title,
                    iconTint = TerminalPalette.Foreground,
                    titleColor = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.bodyMedium,
                    iconSize = 18.dp,
                    maxLines = 1,
                )
                BasicText(
                    text = "${TerminalText.ROW_PREFIX}$valueText",
                    style = monoStyle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        is SettingControl.ModelTuning -> FilledTonalButton(
            onClick = onOpenOverlay,
            enabled = item.enabled,
            modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
            icon = {
                Icon(
                    painter = painterResource(R.drawable.ic_drawer_settings),
                    contentDescription = null,
                    tint = TerminalPalette.Foreground,
                    modifier = Modifier.size(18.dp),
                )
            },
            label = {
                Text(
                    text = title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            secondaryLabel = {
                Text(
                    text = valueText,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = TerminalPalette.Foreground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
        )
        is SettingControl.Action -> FilledTonalButton(
            onClick = { onRunAction(control) },
            enabled = item.enabled,
            modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
            icon = {
                Icon(
                    painter = painterResource(terminalActionIconRes(control.actionId)),
                    contentDescription = null,
                    tint = TerminalPalette.Foreground,
                    modifier = Modifier.size(18.dp),
                )
            },
            label = {
                Text(
                    text = title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            secondaryLabel = {
                Text(
                    text = valueText,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = TerminalPalette.Foreground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
        )
        is SettingControl.MemoryList -> FilledTonalButton(
            onClick = onOpenOverlay,
            enabled = item.enabled,
            modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
            icon = {
                Icon(
                    painter = painterResource(R.drawable.ic_m3_history_24),
                    contentDescription = null,
                    tint = TerminalPalette.Foreground,
                    modifier = Modifier.size(18.dp),
                )
            },
            label = {
                Text(
                    text = title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            secondaryLabel = {
                Text(
                    text = valueText,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = TerminalPalette.Foreground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
        )
    }
}

private fun terminalActionIconRes(actionId: String): Int = when (actionId) {
    ACTION_FETCH_MODELS -> R.drawable.ic_m3_refresh_24
    ACTION_NET_DIAG -> R.drawable.ic_m3_network_24
    ACTION_DIAG_EXPORT -> R.drawable.ic_m3_export_24
    ACTION_LEGACY_HISTORY_MIGRATION -> R.drawable.ic_m3_archive_24
    ACTION_OWNER_ARTIFACTS -> R.drawable.ic_m3_storage_24
    ACTION_CURRENT_CAPABILITIES -> R.drawable.ic_m3_shield_24
    ACTION_LOCAL_TASK_DETAILS -> R.drawable.ic_m3_history_24
    ACTION_REMINDERS -> R.drawable.ic_m3_alarm_24
    ACTION_MODEL_REVIEW -> R.drawable.ic_m3_compare_24
    ACTION_EXTENSIONS -> R.drawable.ic_m3_code_24
    ACTION_LOCAL_PTY -> R.drawable.ic_drawer_bolt
    ACTION_REPLAY_ONBOARDING -> R.drawable.ic_m3_refresh_24
    ACTION_ABOUT -> R.drawable.ic_m3_info_24
    else -> R.drawable.ic_m3_terminal_24
}

/** 右列取值：开关是 `[ ON  ]`、选项是标签、数值是字符条 + 数字、文本是掩码或内容。 */
@Composable
private fun terminalValueText(item: SettingItem): String = when (val control = item.control) {
    is SettingControl.Toggle -> TerminalText.toggleValue(control.on)
    is SettingControl.Choice -> {
        val matched = control.options.firstOrNull { it.value == control.current }
            ?: ChoiceOption(control.current)
        val label = matched.labelRes?.let { stringResource(it) }
            ?: matched.label
            ?: matched.value.ifBlank { stringResource(R.string.settings_value_empty) }
        "$label ▸"
    }
    is SettingControl.Number -> {
        val unit = numberValueText(control)
        TerminalText.valueBar(control.value, control.min, control.max) + " " + unit
    }
    is SettingControl.Text -> when {
        !control.secret -> control.display.ifBlank { stringResource(R.string.settings_value_empty) }
        control.display == MASKED_SECRET -> stringResource(R.string.settings_value_secret_set)
        else -> stringResource(R.string.settings_value_secret_unset)
    }
    is SettingControl.Info -> when {
        control.address.isBlank() -> stringResource(R.string.settings_console_not_running)
        control.code.isNotBlank() -> control.code
        else -> stringResource(R.string.settings_console_code_missing)
    }
    is SettingControl.ModelTuning -> {
        val flags = buildString {
            append(if (control.supportsToolCall) "T" else "-")
            append(if (control.supportsVision) "V" else "-")
            append(if (control.supportsThinking) "R" else "-")
        }
        "$flags ${control.effort.name.take(3)} ▸"
    }
    is SettingControl.Action -> "${actionValueText(control)} ▸"
    is SettingControl.MemoryList -> "${stringResource(R.string.settings_section_items, control.count)} ▸"
}

/**
 * 编辑页的起始文本。
 *
 * 非密钥行用现值起步：改一个字符不必整串重打，直接按保存也不会把已有地址/提示词清空
 * （`MCP_ENDPOINT` 与系统提示词都允许空值，空值等于清空）。
 * **密钥原文永不回填** —— 它根本不在快照里。
 */
private fun currentTextFor(key: SettingsKey, store: SettingsStore): String {
    val values = store.uiSnapshot()
    return when (key) {
        SettingsKey.BASE_URL -> values.baseUrl
        SettingsKey.MODEL_ALIAS -> values.modelAliases[values.modelName.lowercase()].orEmpty()
        SettingsKey.MODEL_EFFORT_VALUE -> values.modelEffortValue
        SettingsKey.PROXY_URL -> values.proxyUrl
        SettingsKey.MCP_ENDPOINT -> values.mcpEndpoint
        SettingsKey.MCP_DISABLED_TOOLS -> values.mcpDisabledToolsDisplay
        SettingsKey.SUMMARY_MODEL -> values.summaryModel
        SettingsKey.SYSTEM_PROMPT -> values.systemPrompt
        else -> ""
    }
}

/**
 * 终端页内文本编辑浮层：官方 M3 列表骨架 + 官方 Card 内的等宽输入预览 + 官方按钮。
 */
@Composable
private fun TerminalTextEditor(
    @androidx.annotation.StringRes titleRes: Int,
    key: SettingsKey,
    secret: Boolean,
    store: SettingsStore,
    onDone: () -> Unit,
    onCancel: () -> Unit,
) {
    val state = rememberTransformingLazyColumnState()
    var draft by remember(key) { mutableStateOf(currentTextFor(key, store)) }
    var problem by remember { mutableStateOf<EndpointProblem?>(null) }
    var armed by remember(key) { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }
    val style = TextStyle(
        color = TerminalPalette.Foreground,
        fontFamily = FontFamily.Monospace,
        fontSize = TerminalGrid.FontSizeSp.sp,
        lineHeight = TerminalGrid.FontSizeSp.sp,
    )
    val dimStyle = style.copy(color = TerminalPalette.ForegroundDim)

    BackHandler { onCancel() }
    LaunchedEffect(Unit) { runCatching { focusRequester.requestFocus() } }

    fun save() {
        val error = validateSettingText(key, draft)
        if (error != null) {
            if (error == EndpointProblem.CLEAR_CONFIRM && armed) {
                store.applyText(key, draft)
                onDone()
                return
            }
            problem = error
            armed = error == EndpointProblem.CLEAR_CONFIRM
            return
        }
        store.applyText(key, draft)
        onDone()
    }

    SettingsScreenScaffold(
        state = state,
        onBack = onCancel,
        centered = true,
        rowSpacing = SettingsLayout.DetailRowSpacing,
    ) { motion ->
        item(key = "editor_header") {
            SettingsRowFrame(index = 0, motion = motion) {
                ListHeader(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(titleRes),
                        color = TerminalPalette.Foreground,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        item(key = "editor_input") {
            SettingsRowFrame(index = 1, motion = motion) {
                Card(
                    shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.cardColors(containerColor = TerminalPalette.Background),
                    contentPadding = SettingsLayout.RowContentPadding,
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BasicText(text = TerminalText.ROW_PREFIX, style = style)
                        Box(modifier = Modifier.weight(1f)) {
                            if (draft.isEmpty()) {
                                BasicText(text = TerminalText.CURSOR_BLOCK, style = dimStyle)
                            }
                            BasicTextField(
                                value = draft,
                                onValueChange = {
                                    draft = it
                                    problem = null
                                    armed = false
                                },
                                textStyle = style,
                                cursorBrush = SolidColor(TerminalPalette.Foreground),
                                singleLine = true,
                                visualTransformation = if (secret) {
                                    PasswordVisualTransformation()
                                } else {
                                    VisualTransformation.None
                                },
                                keyboardOptions = KeyboardOptions(
                                    imeAction = ImeAction.Done,
                                    keyboardType = if (secret) KeyboardType.Password else KeyboardType.Text,
                                ),
                                keyboardActions = KeyboardActions(onDone = { save() }),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(focusRequester),
                            )
                        }
                    }
                }
            }
        }
        val error = problem
        if (error != null) {
            item(key = "editor_error") {
                SettingsRowFrame(index = 2, motion = motion) {
                    Card(
                        colors = errorNoticeCardColors(),
                        contentPadding = SettingsLayout.RowContentPadding,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(error.messageRes()),
                            style = MaterialTheme.typography.bodySmall,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
        item(key = "editor_save") {
            SettingsRowFrame(index = 3, motion = motion) {
                Button(
                    onClick = ::save,
                    colors = if (armed) dangerButtonColors() else ButtonDefaults.buttonColors(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                    label = {
                        Text(
                            text = stringResource(
                                if (armed) R.string.settings_action_save_clear else R.string.settings_action_save,
                            ),
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                )
            }
        }
        item(key = "editor_cancel") {
            SettingsRowFrame(index = 4, motion = motion) {
                OutlinedButton(
                    onClick = onCancel,
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                    label = {
                        Text(
                            text = stringResource(R.string.settings_detail_back),
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                )
            }
        }
    }
}

/** 终端模式单模型调校与自定义模型追加浮层（官方 Wear M3 控件）。 */
@Composable
private fun TerminalModelTuningOverlay(
    tuning: SettingControl.ModelTuning,
    values: SettingsValues,
    store: SettingsStore,
    onChanged: () -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val state = rememberTransformingLazyColumnState()
    var customModelDraft by remember { mutableStateOf("") }
    val style = TextStyle(
        color = TerminalPalette.Foreground,
        fontFamily = FontFamily.Monospace,
        fontSize = TerminalGrid.FontSizeSp.sp,
        lineHeight = TerminalGrid.FontSizeSp.sp,
    )
    val dimStyle = style.copy(color = TerminalPalette.ForegroundDim)
    val efforts = ReasoningEffort.entries

    BackHandler { onClose() }

    SettingsScreenScaffold(
        state = state,
        onBack = onClose,
        rowSpacing = SettingsLayout.DetailRowSpacing,
    ) { motion ->
        item(key = "tuning_header") {
            SettingsRowFrame(index = 0, motion = motion) {
                ListHeader(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = tuning.modelId,
                        color = TerminalPalette.Foreground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        item(key = "tuning_tools") {
            SettingsRowFrame(index = 1, motion = motion) {
                SwitchButton(
                    checked = tuning.supportsToolCall,
                    onCheckedChange = { next ->
                        store.saveModelConfig(tuning.copy(supportsToolCall = next))
                        context.vibrateConfirm()
                        onChanged()
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                    label = {
                        Text(
                            text = stringResource(R.string.settings_model_cap_tools),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                )
            }
        }
        item(key = "tuning_vision") {
            SettingsRowFrame(index = 2, motion = motion) {
                SwitchButton(
                    checked = tuning.supportsVision,
                    onCheckedChange = { next ->
                        store.saveModelConfig(tuning.copy(supportsVision = next))
                        context.vibrateConfirm()
                        onChanged()
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                    label = {
                        Text(
                            text = stringResource(R.string.settings_row_vision_enabled),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                )
            }
        }
        item(key = "tuning_thinking") {
            SettingsRowFrame(index = 3, motion = motion) {
                SwitchButton(
                    checked = tuning.supportsThinking,
                    onCheckedChange = { next ->
                        store.saveModelConfig(tuning.copy(supportsThinking = next))
                        context.vibrateConfirm()
                        onChanged()
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                    label = {
                        Text(
                            text = stringResource(R.string.settings_row_default_thinking),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                )
            }
        }
        item(key = "tuning_effort_header") {
            SettingsRowFrame(index = 4, motion = motion) {
                ListHeader(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.settings_row_reasoning_effort),
                        color = TerminalPalette.Foreground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        item(key = "tuning_effort_group") {
            SettingsRowFrame(index = 5, motion = motion) {
                Column(
                    modifier = Modifier.fillMaxWidth().semantics { selectableGroup() },
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    efforts.forEach { effort ->
                        val isSelected = tuning.effort == effort
                        RadioButton(
                            selected = isSelected,
                            onSelect = {
                                store.saveModelConfig(tuning.copy(effort = effort))
                                context.vibrateConfirm()
                                onChanged()
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = SettingsLayout.RowMinHeight)
                                .semantics {
                                    role = Role.RadioButton
                                    this.selected = isSelected
                                },
                            label = {
                                Text(
                                    text = effort.name,
                                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                        )
                    }
                }
            }
        }
        item(key = "tuning_temp") {
            SettingsRowFrame(index = 6, motion = motion) {
                FilledTonalButton(
                    onClick = {
                        val base = tuning.tempOverride ?: values.temperature
                        val next = if (base >= TEMPERATURE_MAX) null else stepNumber(
                            base,
                            1,
                            TEMPERATURE_MIN,
                            TEMPERATURE_MAX,
                            TEMPERATURE_STEP,
                        )
                        store.saveModelConfig(tuning.copy(tempOverride = next))
                        context.vibrateTick()
                        onChanged()
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                    label = {
                        Text(
                            text = stringResource(R.string.settings_row_temperature),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    secondaryLabel = {
                        Text(
                            text = tuning.tempOverride?.let { formatNumber(it, 1) } ?: formatNumber(values.temperature, 1),
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = TerminalPalette.Foreground,
                            maxLines = 1,
                        )
                    },
                )
            }
        }
        item(key = "tuning_top_p") {
            SettingsRowFrame(index = 7, motion = motion) {
                FilledTonalButton(
                    onClick = {
                        val base = tuning.topPOverride ?: values.samplingTopP
                        val next = if (base >= TOP_P_MAX) TOP_P_MIN else stepNumber(
                            base,
                            1,
                            TOP_P_MIN,
                            TOP_P_MAX,
                            TOP_P_STEP,
                        )
                        store.saveModelConfig(tuning.copy(topPOverride = next))
                        context.vibrateTick()
                        onChanged()
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                    label = {
                        Text(
                            text = stringResource(R.string.settings_row_top_p),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    secondaryLabel = {
                        Text(
                            text = tuning.topPOverride?.let { formatNumber(it, 2) } ?: formatNumber(values.samplingTopP, 2),
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = TerminalPalette.Foreground,
                            maxLines = 1,
                        )
                    },
                )
            }
        }
        item(key = "tuning_custom_header") {
            SettingsRowFrame(index = 8, motion = motion) {
                ListHeader(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.settings_model_custom_add),
                        color = TerminalPalette.Foreground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        item(key = "tuning_custom_input") {
            SettingsRowFrame(index = 9, motion = motion) {
                Card(
                    shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.cardColors(containerColor = TerminalPalette.Background),
                    contentPadding = SettingsLayout.RowContentPadding,
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BasicText(text = TerminalText.ROW_PREFIX, style = style)
                        Box(modifier = Modifier.weight(1f)) {
                            if (customModelDraft.isEmpty()) {
                                BasicText(text = stringResource(R.string.settings_text_placeholder), style = dimStyle)
                            }
                            BasicTextField(
                                value = customModelDraft,
                                onValueChange = { customModelDraft = it },
                                textStyle = style,
                                cursorBrush = SolidColor(TerminalPalette.Foreground),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
        item(key = "tuning_custom_save") {
            SettingsRowFrame(index = 10, motion = motion) {
                Button(
                    onClick = {
                        val trimmed = customModelDraft.trim()
                        if (store.addCustomModel(trimmed)) {
                            store.applyChoice(SettingsKey.MODEL, trimmed)
                            customModelDraft = ""
                            context.vibrateConfirm()
                            onChanged()
                        } else {
                            context.vibrateTick()
                        }
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                    label = {
                        Text(
                            text = stringResource(R.string.settings_action_save),
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                )
            }
        }
        item(key = "tuning_back") {
            SettingsRowFrame(index = 11, motion = motion) {
                OutlinedButton(
                    onClick = onClose,
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                    label = {
                        Text(
                            text = stringResource(R.string.settings_detail_back),
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                )
            }
        }
    }
}

/** 终端模式长期记忆条目查看、增删与独立清空浮层（官方 Wear M3 控件）。 */
@Composable
private fun TerminalMemoryOverlay(
    store: SettingsStore,
    onChanged: () -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val state = rememberTransformingLazyColumnState()
    var entries by remember { mutableStateOf(store.listMemoryEntries()) }
    var draft by remember { mutableStateOf("") }
    var clearArmed by remember { mutableStateOf(false) }
    val style = TextStyle(
        color = TerminalPalette.Foreground,
        fontFamily = FontFamily.Monospace,
        fontSize = TerminalGrid.FontSizeSp.sp,
        lineHeight = TerminalGrid.FontSizeSp.sp,
    )
    val dimStyle = style.copy(color = TerminalPalette.ForegroundDim)

    BackHandler { onClose() }

    SettingsScreenScaffold(
        state = state,
        onBack = onClose,
        rowSpacing = SettingsLayout.DetailRowSpacing,
    ) { motion ->
        item(key = "memory_header") {
            SettingsRowFrame(index = 0, motion = motion) {
                ListHeader(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.settings_row_memory_manage),
                        color = TerminalPalette.Foreground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        item(key = "memory_add_input") {
            SettingsRowFrame(index = 1, motion = motion) {
                Card(
                    shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.cardColors(containerColor = TerminalPalette.Background),
                    contentPadding = SettingsLayout.RowContentPadding,
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BasicText(text = TerminalText.ROW_PREFIX, style = style)
                        Box(modifier = Modifier.weight(1f)) {
                            if (draft.isEmpty()) {
                                BasicText(text = stringResource(R.string.settings_memory_add), style = dimStyle)
                            }
                            BasicTextField(
                                value = draft,
                                onValueChange = { draft = it },
                                textStyle = style,
                                cursorBrush = SolidColor(TerminalPalette.Foreground),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
        item(key = "memory_add_btn") {
            SettingsRowFrame(index = 2, motion = motion) {
                Button(
                    onClick = {
                        if (store.addMemoryEntry(draft) != null) {
                            draft = ""
                            clearArmed = false
                            entries = store.listMemoryEntries()
                            context.vibrateConfirm()
                            onChanged()
                        } else {
                            context.vibrateTick()
                        }
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                    label = {
                        Text(
                            text = stringResource(R.string.settings_memory_add),
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                )
            }
        }
        if (entries.isEmpty()) {
            item(key = "memory_empty") {
                SettingsRowFrame(index = 3, motion = motion) {
                    Card(
                        shape = MaterialTheme.shapes.large,
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                        contentPadding = SettingsLayout.RowContentPadding,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.settings_value_empty),
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = TerminalPalette.ForegroundDim,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        } else {
            itemsIndexed(entries, key = { _, entry -> "memory_entry_${entry.id}" }) { idx, entry ->
                SettingsRowFrame(index = 3 + idx, motion = motion) {
                    Card(
                        shape = MaterialTheme.shapes.large,
                        colors = CardDefaults.cardColors(containerColor = TerminalPalette.Background),
                        contentPadding = SettingsLayout.RowContentPadding,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            BasicText(
                                text = TerminalText.ROW_PREFIX + entry.content,
                                style = style,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            FilledTonalIconButton(
                                onClick = {
                                    if (store.deleteMemoryEntry(entry.id)) {
                                        entries = store.listMemoryEntries()
                                        clearArmed = false
                                        context.vibrateConfirm()
                                        onChanged()
                                    }
                                },
                                modifier = Modifier.size(Wear.Size.Touch),
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_delete_24),
                                    contentDescription = stringResource(R.string.settings_memory_delete),
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
        item(key = "memory_clear") {
            SettingsRowFrame(index = 4 + entries.size, motion = motion) {
                OutlinedButton(
                    onClick = {
                        if (clearArmed) {
                            store.clearOnlyMemory()
                            entries = store.listMemoryEntries()
                            clearArmed = false
                            context.vibrateConfirm()
                            onChanged()
                        } else {
                            clearArmed = true
                            context.vibrateTick()
                        }
                    },
                    colors = dangerButtonColors(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                    label = {
                        Text(
                            text = stringResource(
                                if (clearArmed) R.string.settings_memory_clear_confirm else R.string.settings_memory_clear,
                            ),
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                )
            }
        }
        item(key = "memory_back") {
            SettingsRowFrame(index = 5 + entries.size, motion = motion) {
                OutlinedButton(
                    onClick = onClose,
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                    label = {
                        Text(
                            text = stringResource(R.string.settings_detail_back),
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                )
            }
        }
    }
}

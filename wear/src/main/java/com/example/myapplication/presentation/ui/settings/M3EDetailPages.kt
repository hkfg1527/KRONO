package com.example.myapplication.presentation.ui.settings

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.height
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import kotlin.math.abs
import kotlin.math.roundToInt
import android.os.SystemClock
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.itemsIndexed
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Slider
import androidx.wear.compose.material3.Text
import com.example.myapplication.presentation.ui.theme.Wear
import com.example.myapplication.presentation.ui.theme.dangerButtonColors
import com.example.myapplication.presentation.ui.theme.dangerCardColors
import com.example.myapplication.presentation.ui.theme.dangerContainerColor
import com.example.myapplication.presentation.ui.theme.dangerContentColor
import com.example.myapplication.presentation.ui.theme.errorNoticeCardColors
import com.example.myapplication.presentation.ui.theme.segmentButtonColors
import com.example.myapplication.R
import com.example.myapplication.agent.ReasoningEffort
import com.example.myapplication.agent.contract.MemoryEntry
import com.example.myapplication.presentation.RotaryBus
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * M3E 的第三层：单个设置项的详情页。
 *
 * 三页共用同一个骨架 [SettingsScreenScaffold]，行都由 [SettingsRowFrame] 包一层 ——
 * 于是"缩进、对齐、行高、入场错峰、双模缩放"与第二层完全一致，切换层级不会跳。
 */

/** 数值详情页：标题 + 大号读数 + 官方滑杆 + 区间 + 说明。 */
@Composable
fun M3ENumberPage(
    item: SettingItem,
    control: SettingControl.Number,
    onValueChange: (Float) -> Unit,
    onBack: () -> Unit,
    onResetToGlobal: (() -> Unit)? = null,
    globalDefaultLabel: String? = null,
) {
    val context = LocalContext.current
    val latest by rememberUpdatedState(control)
    val change by rememberUpdatedState(onValueChange)

    val throttler = remember(item.key) {
        SliderCommitThrottler(
            min = control.min,
            max = control.max,
            commit = { change(it) },
            nowMillis = { SystemClock.elapsedRealtime() },
        )
    }
    var dragValue by remember(item.key) { mutableStateOf<Float?>(null) }
    var lastHapticPreview by remember(item.key) { mutableStateOf(control.value) }
    val isHapticStrength = item.key == SettingsKey.HAPTIC_STRENGTH

    LaunchedEffect(Unit) {
        RotaryBus.events.collectLatest { delta ->
            val current = latest
            val effectiveStep = if (isHapticStrength) 0.02f else current.step
            val next = stepNumber(
                current.value,
                if (delta > 0f) 1 else -1,
                current.min,
                current.max,
                effectiveStep,
            )
            if (next != current.value) {
                throttler.cancel()
                dragValue = null
                lastHapticPreview = next
                if (isHapticStrength) context.vibrateTick(overrideScale = next) else context.vibrateTick()
                change(next)
            }
        }
    }

    LaunchedEffect(dragValue) {
        if (dragValue == null) return@LaunchedEffect
        delay(SliderSettleMillis)
        if (throttler.commitIfSettled()) dragValue = null
    }
    DisposableEffect(item.key) {
        onDispose { throttler.flush() }
    }

    val state = rememberTransformingLazyColumnState()
    val summaryRes = item.summaryRes
    val summary = if (summaryRes != null) stringResource(summaryRes) else null
    val displayed = dragValue ?: control.value
    val fraction = if (control.max > control.min) {
        ((displayed - control.min) / (control.max - control.min)).coerceIn(0f, 1f)
    } else {
        0f
    }

    SettingsScreenScaffold(
        state = state,
        onBack = onBack,
        centered = true,
        rotaryTarget = false,
        userScrollEnabled = true,
        rowSpacing = SettingsLayout.DetailRowSpacing,
    ) { motion ->
        item(key = "title") {
            SettingsHeaderRow(title = stringResource(item.titleRes), motion = motion, onBack = onBack)
        }
        item(key = "value") {
            SettingsRowFrame(index = 1, motion = motion) {
                val animationsEnabled = LocalAnimationsEnabled.current
                val dialFractionState = animateFloatAsState(
                    targetValue = fraction,
                    animationSpec = motionSpec(animationsEnabled, Wear.Motion.quick()),
                    label = "numberDialFraction",
                )
                val trackBg = MaterialTheme.colorScheme.surfaceContainerHigh
                val trackAccent = MaterialTheme.colorScheme.primary
                Box(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(modifier = Modifier.size(width = 132.dp, height = 56.dp)) {
                        val drawFraction = dialFractionState.value.coerceIn(0f, 1f)
                        val strokeW = 4.dp.toPx()
                        // 只画椭圆上半圈，端点与读数都留在本行，不越界盖住滑杆。
                        val pad = 5.dp.toPx()
                        val arcSize = androidx.compose.ui.geometry.Size(size.width - 2 * pad, 2 * (size.height - 2 * pad))
                        val rx = arcSize.width * 0.5f
                        val ry = arcSize.height * 0.5f
                        val cy = size.height - pad
                        for (tick in 0..8) {
                            val tickFraction = tick / 8f
                            val tickAngle = kotlin.math.PI.toFloat() * tickFraction
                            val isMajor = tick % 2 == 0
                            val outerRatio = 0.79f
                            val innerRatio = if (isMajor) 0.64f else 0.71f
                            val cosTick = kotlin.math.cos(tickAngle)
                            val sinTick = kotlin.math.sin(tickAngle)
                            drawLine(
                                color = if (tickFraction <= drawFraction + 0.001f) {
                                    trackAccent.copy(alpha = 0.72f)
                                } else {
                                    trackBg
                                },
                                start = androidx.compose.ui.geometry.Offset(
                                    center.x - rx * innerRatio * cosTick,
                                    cy - ry * innerRatio * sinTick,
                                ),
                                end = androidx.compose.ui.geometry.Offset(
                                    center.x - rx * outerRatio * cosTick,
                                    cy - ry * outerRatio * sinTick,
                                ),
                                strokeWidth = if (isMajor) 1.5.dp.toPx() else 1.dp.toPx(),
                                cap = StrokeCap.Round,
                            )
                        }
                        drawArc(
                            color = trackBg,
                            startAngle = 180f,
                            sweepAngle = 180f,
                            useCenter = false,
                            topLeft = androidx.compose.ui.geometry.Offset(pad, pad),
                            size = arcSize,
                            style = Stroke(width = strokeW, cap = StrokeCap.Round),
                        )
                        drawArc(
                            color = trackAccent,
                            startAngle = 180f,
                            sweepAngle = 180f * drawFraction,
                            useCenter = false,
                            topLeft = androidx.compose.ui.geometry.Offset(pad, pad),
                            size = arcSize,
                            style = Stroke(width = strokeW, cap = StrokeCap.Round),
                        )
                        val angle = kotlin.math.PI.toFloat() * drawFraction
                        val tip = androidx.compose.ui.geometry.Offset(
                            center.x - rx * kotlin.math.cos(angle),
                            cy - ry * kotlin.math.sin(angle),
                        )
                        drawCircle(trackAccent.copy(alpha = 0.24f), strokeW * 1.85f, tip)
                        drawCircle(trackAccent, strokeW, tip)
                        drawCircle(trackBg, strokeW * 0.45f, tip)
                    }
                    Text(
                        text = numberText(control, displayed),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.primary,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        modifier = Modifier.padding(top = 14.dp),
                    )
                }
            }
        }
        item(key = "slider") {
            SettingsRowFrame(index = 2, motion = motion) {
                SteplessSlider(
                    value = displayed,
                    min = control.min,
                    max = control.max,
                    step = control.step,
                    continuous = control.continuous,
                    enabled = item.enabled,
                    onValueChange = { next ->
                        dragValue = next
                        if (isHapticStrength) {
                            if (abs(next - lastHapticPreview) >= 0.04f) {
                                lastHapticPreview = next
                                context.vibrateTick(overrideScale = next)
                            }
                        } else if (abs(next - lastHapticPreview) >= control.step * 0.9f) {
                            lastHapticPreview = next
                            context.vibrateTick()
                        }
                        if (control.continuous) {
                            throttler.onValueChange(next)
                        } else {
                            throttler.onValueChange(next)
                        }
                    },
                    onValueChangeFinished = { finalValue ->
                        throttler.cancel()
                        dragValue = null
                        if (isHapticStrength) {
                            lastHapticPreview = finalValue
                            context.vibrateTick(overrideScale = finalValue)
                        }
                        change(finalValue)
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        item(key = "range") {
            SettingsRowFrame(index = 3, motion = motion) {
                Text(
                    text = stringResource(
                        R.string.settings_detail_range,
                        numberText(control, control.min),
                        numberText(control, control.max),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        if (onResetToGlobal != null) {
            item(key = "reset_global") {
                SettingsRowFrame(index = 4, motion = motion) {
                    FilledTonalButton(
                        onClick = {
                            context.vibrateConfirm()
                            onResetToGlobal()
                        },
                        modifier = Modifier.fillMaxWidth(),
                        label = {
                            Text(
                                text = stringResource(
                                    R.string.settings_model_reset_global,
                                    globalDefaultLabel ?: numberText(control, control.value),
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                    )
                }
            }
        }
        if (summary != null) {
            item(key = "summary") {
                SettingsRowFrame(index = if (onResetToGlobal != null) 5 else 4, motion = motion) {
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

/** 供应商档案列表页：切档 + 删除 + 在手表端直接基于当前接口/密钥新增供应商档案。 */
@Composable
internal fun M3EProviderProfilesPage(
    item: SettingItem,
    control: SettingControl.Choice,
    onPick: (String) -> Unit,
    onCreateProvider: (String) -> Boolean,
    onDeleteProvider: (String) -> Boolean,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val state = rememberTransformingLazyColumnState()
    val focusManager = LocalFocusManager.current
    var draftName by remember(item.key) { mutableStateOf("") }
    var feedback by remember(item.key) { mutableStateOf<String?>(null) }
    val selectedIdx = selectedChoiceIndex(control.options, control.current) { option, current ->
        option.value == current
    }
    val emptyErrorText = stringResource(R.string.settings_text_error_empty)
    val limitText = stringResource(R.string.settings_provider_limit_reached)

    SettingsScreenScaffold(state = state, onBack = onBack, rowSpacing = SettingsLayout.DetailRowSpacing) { motion ->
        item(key = "header") {
            SettingsHeaderRow(title = stringResource(item.titleRes), motion = motion, onBack = onBack)
        }
        if (control.options.isEmpty()) {
            item(key = "empty") {
                SettingsRowFrame(index = 1, motion = motion) {
                    Text(
                        text = stringResource(R.string.settings_value_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    )
                }
            }
        } else {
            itemsIndexed(control.options, key = { _, opt -> opt.value }) { idx, option ->
                val isSelected = idx == selectedIdx
                SettingsRowFrame(index = idx + 1, motion = motion) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            SettingsOptionRow(
                                text = optionLabel(option),
                                selected = isSelected,
                                enabled = item.enabled,
                                onClick = {
                                    context.vibrateConfirm()
                                    onPick(option.value)
                                },
                            )
                        }
                        if (!isSelected) {
                            // 破坏动作：走主题唯一的危险档（tonal = errorContainer / onErrorContainer）
                            FilledTonalButton(
                                onClick = {
                                    context.vibrateConfirm()
                                    onDeleteProvider(option.value)
                                },
                                shape = CircleShape,
                                colors = dangerButtonColors(),
                                contentPadding = PaddingValues(0.dp),
                                modifier = Modifier.size(36.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.settings_provider_delete),
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
            }
        }
        if (control.options.size < 5) {
            item(key = "add_provider_input") {
                SettingsRowFrame(index = control.options.size + 1, motion = motion) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(percent = 50))
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f), RoundedCornerShape(percent = 50))
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                    ) {
                        BasicTextField(
                            value = draftName,
                            onValueChange = {
                                draftName = it
                                feedback = null
                            },
                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                color = MaterialTheme.colorScheme.onSurface,
                                textAlign = TextAlign.Center,
                            ),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                            decorationBox = { inner ->
                                Box(modifier = Modifier.fillMaxWidth()) {
                                    if (draftName.isEmpty()) {
                                        Text(
                                            text = stringResource(R.string.settings_provider_name_hint),
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            textAlign = TextAlign.Center,
                                            maxLines = 1,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                    inner()
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            item(key = "add_provider_btn") {
                SettingsRowFrame(index = control.options.size + 2, motion = motion) {
                    // 主操作（新增供应商）= 官方 Button 默认色 primary / onPrimary，不传 colors
                    Button(
                        onClick = {
                            focusManager.clearFocus()
                            val name = draftName.trim()
                            if (name.isEmpty()) {
                                feedback = emptyErrorText
                            } else if (onCreateProvider(name)) {
                                context.vibrateConfirm()
                                draftName = ""
                                feedback = null
                            } else {
                                feedback = limitText
                            }
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                        label = {
                            Text(
                                text = stringResource(R.string.settings_provider_add_from_current),
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        },
                    )
                }
            }
            if (feedback != null) {
                item(key = "provider_feedback") {
                    SettingsRowFrame(index = control.options.size + 3, motion = motion) {
                        Text(
                            text = feedback.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}

/**
 * 选项详情页：候选一次列全，当前项莫奈主容器高亮并打勾。
 * 针对 [SettingsKey.ACCENT_PRESET] 自动绘制色板圆点，针对 [SettingsKey.FONT_SCALE] 附带比例徽标。
 */
@Composable
fun M3EChoicePage(
    item: SettingItem,
    control: SettingControl.Choice,
    onPick: (String) -> Unit,
    onBack: () -> Unit,
) {
    val state = rememberTransformingLazyColumnState()
    val selectedIdx = selectedChoiceIndex(control.options, control.current) { option, current ->
        option.value == current
    }

    SettingsScreenScaffold(state = state, onBack = onBack, rowSpacing = SettingsLayout.DetailRowSpacing) { motion ->
        item(key = "header") {
            SettingsHeaderRow(title = stringResource(item.titleRes), motion = motion, onBack = onBack)
        }
        item.summaryRes?.let { description ->
            item(key = "choice-help") {
                SettingsDetailHint(stringResource(description))
            }
        }
        when (item.key) {
            SettingsKey.ACCENT_PRESET -> {
                itemsIndexed(control.options, key = { _, opt -> opt.value }) { index, option ->
                    val swatch = AccentPreset.entries.firstOrNull { it.name == option.value }?.color
                    SettingsRowFrame(index = index + 1, motion = motion) {
                        SettingsOptionRow(
                            text = optionLabel(option),
                            selected = index == selectedIdx,
                            enabled = item.enabled,
                            onClick = { onPick(option.value) },
                            leading = {
                                val swatchModifier = Modifier
                                    .size(16.dp)
                                    .clip(CircleShape)
                                    .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape)
                                if (swatch != null) {
                                    Box(modifier = swatchModifier.background(swatch))
                                } else {
                                    Box(
                                        modifier = swatchModifier.background(
                                            Brush.sweepGradient(
                                                listOf(
                                                    MaterialTheme.colorScheme.primary,
                                                    MaterialTheme.colorScheme.secondary,
                                                    MaterialTheme.colorScheme.tertiary,
                                                    MaterialTheme.colorScheme.primary,
                                                ),
                                            ),
                                        ),
                                    )
                                }
                            },
                        )
                    }
                }
            }

            SettingsKey.FONT_SCALE -> {
                itemsIndexed(control.options, key = { _, opt -> opt.value }) { index, option ->
                    val tier = FontScaleTier.entries.firstOrNull { it.name == option.value }
                    SettingsRowFrame(index = index + 1, motion = motion) {
                        SettingsOptionRow(
                            text = optionLabel(option),
                            selected = index == selectedIdx,
                            enabled = item.enabled,
                            badge = tier?.percent,
                            onClick = { onPick(option.value) },
                        )
                    }
                }
            }

            else -> {
                choiceRows(
                    options = control.options,
                    selectedIndex = selectedIdx,
                    motion = motion,
                    keyOf = { it.value },
                    labelOf = { optionLabel(it) },
                    enabled = item.enabled,
                    onPick = { option -> onPick(option.value) },
                )
            }
        }
    }
}

@Composable
private fun SettingsDetailHint(text: String, error: Boolean = false) {
    val type = rememberSettingsType()
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall.copy(
            fontSize = type.secondary,
            lineHeight = type.secondaryLineHeight,
        ),
        color = if (error) dangerContentColor() else MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(horizontal = SettingsLayout.RowPadding),
    )
}

/** 文本详情页：输入 + 保存。 */
@Composable
fun M3ETextPage(
    item: SettingItem,
    onSave: (String) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val control = item.control as? SettingControl.Text
    val secret = control?.secret == true
    var draft by remember(item.key) {
        mutableStateOf(if (secret) "" else control?.display.orEmpty())
    }
    var problem by remember(item.key) { mutableStateOf<EndpointProblem?>(null) }
    var armed by remember(item.key) { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current

    fun submit() {
        val error = validateSettingText(item.key, draft)
        if (error != null) {
            if (error == EndpointProblem.CLEAR_CONFIRM && armed) {
                context.vibrateConfirm()
                onSave(draft)
                return
            }
            problem = error
            armed = error == EndpointProblem.CLEAR_CONFIRM
            return
        }
        context.vibrateConfirm()
        onSave(draft)
    }

    val state = rememberTransformingLazyColumnState()
    val hintRes = problem?.messageRes() ?: item.summaryRes
    val hint = if (hintRes != null) stringResource(hintRes) else null

    SettingsScreenScaffold(
        state = state,
        onBack = onBack,
        centered = true,
        rowSpacing = SettingsLayout.DetailRowSpacing,
    ) { motion ->
        item(key = "title") {
            SettingsHeaderRow(title = stringResource(item.titleRes), motion = motion, onBack = onBack)
        }
        if (hint != null) {
            item(key = "hint") {
                SettingsDetailHint(hint, error = problem != null)
            }
        }
        item(key = "field") {
            SettingsRowFrame(index = 1, motion = motion) {
                val fieldShape = MaterialTheme.shapes.medium
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(fieldShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, fieldShape)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    BasicTextField(
                        value = draft,
                        onValueChange = {
                            draft = it
                            problem = null
                            armed = false
                        },
                        textStyle = MaterialTheme.typography.bodyMedium.copy(
                            color = MaterialTheme.colorScheme.onSurface,
                            textAlign = TextAlign.Start,
                        ),
                        singleLine = secret,
                        maxLines = if (secret) 1 else 4,
                        keyboardOptions = KeyboardOptions(
                            imeAction = ImeAction.Done,
                            keyboardType = if (secret) KeyboardType.Password else KeyboardType.Text,
                        ),
                        keyboardActions = KeyboardActions(onDone = {
                            focusManager.clearFocus()
                            submit()
                        }),
                        decorationBox = { innerTextField ->
                            Box(modifier = Modifier.fillMaxWidth()) {
                                if (draft.isEmpty()) {
                                    Text(
                                        text = stringResource(
                                            if (secret) {
                                                R.string.settings_text_placeholder_secret
                                            } else {
                                                R.string.settings_text_placeholder
                                            },
                                        ),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        textAlign = TextAlign.Start,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                                innerTextField()
                            }
                        },
                        modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
                    )
                }
            }
        }
        if (!secret) {
            item(key = "count") {
                SettingsRowFrame(index = 2, motion = motion) {
                    Text(
                        text = stringResource(R.string.settings_text_chars, draft.length),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        item(key = "save") {
            SettingsRowFrame(index = 3, motion = motion) {
                // 保存是主操作（官方 Button 默认色）；已武装 = 下一步真的会清空，切到主题唯一的危险档
                Button(
                    onClick = {
                        focusManager.clearFocus()
                        submit()
                    },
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
        if (!secret) {
            item(key = "web") {
                SettingsRowFrame(index = 4, motion = motion) {
                    Text(
                        text = stringResource(R.string.settings_text_web_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

/** 只读信息页（网页控制台）：访问码 + 监听地址。 */
@Composable
fun M3EInfoPage(
    item: SettingItem,
    control: SettingControl.Info,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val state = rememberTransformingLazyColumnState()
    val summaryRes = item.summaryRes
    val summary = if (summaryRes != null) stringResource(summaryRes) else null
    val copyLabel = stringResource(item.titleRes)
    var flashRes by remember(item.key) { mutableStateOf<Int?>(null) }
    var flashSeq by remember(item.key) { mutableStateOf(0) }
    LaunchedEffect(flashSeq) {
        if (flashSeq > 0) {
            delay(FlashDurationMs)
            flashRes = null
        }
    }
    val flash = flashRes
    val feedback = if (flash != null) stringResource(flash) else summary
    val code = control.code.ifBlank { stringResource(R.string.settings_console_code_missing) }
    val address = control.address.ifBlank { stringResource(R.string.settings_console_not_running) }
    val copyable = control.copyText.isNotBlank()
    val qrMatrix = remember(control.copyText) {
        if (copyable) QrCodeEncoder.encode(control.copyText) else null
    }
    val onCopyUrl: () -> Unit = {
        flashRes = if (context.copySettingText(copyLabel, control.copyText)) {
            context.vibrateTick()
            R.string.settings_console_copied
        } else {
            R.string.settings_console_copy_failed
        }
        flashSeq++
    }

    SettingsScreenScaffold(
        state = state,
        onBack = onBack,
        centered = true,
        rowSpacing = SettingsLayout.DetailRowSpacing,
    ) { motion ->
        item(key = "title") {
            SettingsHeaderRow(title = stringResource(item.titleRes), motion = motion, onBack = onBack)
        }
        if (qrMatrix != null) {
            item(key = "qr") {
                SettingsRowFrame(index = 1, motion = motion) {
                    Box(
                        modifier = Modifier.fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) {
                        ConsoleQrCode(
                            matrix = qrMatrix,
                            modifier = Modifier
                                .size(116.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .clickable(onClick = onCopyUrl),
                        )
                    }
                }
            }
        }
        item(key = "console") {
            SettingsRowFrame(index = if (qrMatrix != null) 2 else 1, motion = motion) {
                val box = Modifier
                    .fillMaxWidth()
                    .heightIn(min = SettingsLayout.RowMinHeight)
                val body: @Composable () -> Unit = {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.settings_console_code_label),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                            Text(
                                text = code,
                                style = MaterialTheme.typography.titleLarge,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                            )
                        }
                        Text(
                            text = address,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                if (copyable) {
                    Card(
                        onClick = onCopyUrl,
                        shape = MaterialTheme.shapes.large,
                        modifier = box,
                    ) { body() }
                } else {
                    Card(shape = MaterialTheme.shapes.large, modifier = box) { body() }
                }
            }
        }
        if (feedback != null) {
            item(key = "feedback") {
                SettingsRowFrame(index = if (qrMatrix != null) 3 else 2, motion = motion) {
                    Text(
                        text = feedback,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

/** 网页控制台扫码用白底黑码二维码画布（含 quiet zone 留白，确保暗光环境手机秒扫）。 */
@Composable
private fun ConsoleQrCode(
    matrix: QrMatrix,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.background(Color.White)) {
        val quiet = 2
        val totalModules = matrix.size + quiet * 2
        val cell = minOf(size.width, size.height) / totalModules
        val offsetX = (size.width - cell * totalModules) / 2f
        val offsetY = (size.height - cell * totalModules) / 2f
        drawRect(color = Color.White)
        for (r in 0 until matrix.size) {
            for (c in 0 until matrix.size) {
                if (matrix.isDark(r, c)) {
                    drawRect(
                        color = Color.Black,
                        topLeft = androidx.compose.ui.geometry.Offset(
                            x = offsetX + (c + quiet) * cell,
                            y = offsetY + (r + quiet) * cell,
                        ),
                        // 微扩 0.5px 避免低分辨率屏幕抗锯齿出现白缝
                        size = androidx.compose.ui.geometry.Size(cell + 0.5f, cell + 0.5f),
                    )
                }
            }
        }
    }
}

/**
 * M3E 统一模型中心：把「切换模型 / 自定义模型 / 拉取远端模型 / 当前模型能力与采样参数」收敛为一页。
 *
 * 彻底移除在可滚列表内塞两个 +/- Slider 与表冠打架的旧实现，参数调节统一走独立无冲突的数值页。
 */
@Composable
internal fun M3EModelHubPage(
    item: SettingItem,
    choiceControl: SettingControl.Choice,
    tuningControl: SettingControl.ModelTuning,
    fetchStatus: String,
    onSelectModel: (String) -> Unit,
    onAddCustomModel: (String) -> Boolean,
    onFetchModels: suspend () -> ModelFetchOutcome,
    onSaveTuning: (SettingControl.ModelTuning) -> Unit,
    onOpenNumber: (SettingsKey) -> Unit,
    onBack: () -> Unit,
    onOpenModelNumber: (SettingsKey) -> Unit = onOpenNumber,
) {
    val context = LocalContext.current
    val state = rememberTransformingLazyColumnState()
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    var runningFetch by remember(item.key) { mutableStateOf(false) }
    var fetchOutcome by remember(item.key) { mutableStateOf<ModelFetchOutcome?>(null) }
    var customDraft by remember(item.key) { mutableStateOf("") }
    var tuning by remember(tuningControl.modelId, tuningControl) { mutableStateOf(tuningControl) }

    fun updateTuning(next: SettingControl.ModelTuning) {
        tuning = next
        onSaveTuning(next)
    }

    SettingsScreenScaffold(state = state, onBack = onBack, rowSpacing = SettingsLayout.DetailRowSpacing) { motion ->
        item(key = "header") {
            SettingsHeaderRow(title = stringResource(item.titleRes), motion = motion, onBack = onBack)
        }
        item(key = "active_pill") {
            SettingsRowFrame(index = 1, motion = motion) {
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text(
                        text = tuning.modelId.ifBlank { stringResource(R.string.settings_value_empty) },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .clip(RoundedCornerShape(percent = 50))
                            .background(MaterialTheme.colorScheme.primaryContainer)
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                    )
                }
            }
        }
        item(key = "fetch_models_btn") {
            SettingsRowFrame(index = 2, motion = motion) {
                FilledTonalButton(
                    onClick = {
                        if (!runningFetch) {
                            context.vibrateConfirm()
                            runningFetch = true
                            scope.launch {
                                fetchOutcome = onFetchModels()
                                runningFetch = false
                            }
                        }
                    },
                    enabled = !runningFetch,
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                    label = {
                        Text(
                            text = if (runningFetch) {
                                stringResource(R.string.settings_model_fetching)
                            } else {
                                stringResource(R.string.settings_model_fetch_now)
                            },
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                )
            }
        }
        val hasFetchStatus = fetchOutcome != null || fetchStatus.isNotBlank()
        if (hasFetchStatus) {
            item(key = "fetch_status") {
                val statusText = when (val res = fetchOutcome) {
                    is ModelFetchOutcome.Success -> "${res.modelIds.size} models · ${res.latencyMs}ms"
                    is ModelFetchOutcome.Failure -> if (res.reason == ModelFetchFailure.HTTP) {
                        stringResource(ModelCatalog.errorTextRes(res.reason), res.statusCode?.toString() ?: "?")
                    } else {
                        stringResource(ModelCatalog.errorTextRes(res.reason))
                    }
                    null -> fetchStatus
                }
                SettingsRowFrame(index = 3, motion = motion) {
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (fetchOutcome is ModelFetchOutcome.Failure) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        item(key = "custom_model_input") {
            SettingsRowFrame(index = 4, motion = motion) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(percent = 50))
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        BasicTextField(
                            value = customDraft,
                            onValueChange = { customDraft = it },
                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                color = MaterialTheme.colorScheme.onSurface,
                                textAlign = TextAlign.Center,
                            ),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                            decorationBox = { inner ->
                                Box(modifier = Modifier.fillMaxWidth()) {
                                    if (customDraft.isEmpty()) {
                                        Text(
                                            text = stringResource(R.string.settings_model_custom_add),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            textAlign = TextAlign.Center,
                                            maxLines = 1,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                    inner()
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    // 主操作（新增自定义模型）= 官方 Button 默认色
                    Button(
                        onClick = {
                            focusManager.clearFocus()
                            if (customDraft.isNotBlank() && onAddCustomModel(customDraft)) {
                                context.vibrateConfirm()
                                customDraft = ""
                            }
                        },
                        modifier = Modifier.heightIn(min = 40.dp),
                        label = {
                            Text(text = stringResource(R.string.settings_action_save), maxLines = 1)
                        },
                    )
                }
            }
        }
        item(key = "models_label") {
            SettingsRowFrame(index = 5, motion = motion) {
                SettingsGroupLabel(stringResource(R.string.settings_model_hub_picker))
            }
        }
        val selectedModelIdx = selectedChoiceIndex(choiceControl.options, choiceControl.current) { opt, cur ->
            opt.value == cur
        }
        itemsIndexed(choiceControl.options, key = { _, opt -> "hub_model_${opt.value}" }) { idx, option ->
            SettingsRowFrame(index = 6 + idx, motion = motion) {
                SettingsOptionRow(
                    text = optionLabel(option),
                    selected = idx == selectedModelIdx,
                    onClick = {
                        context.vibrateConfirm()
                        onSelectModel(option.value)
                    },
                )
            }
        }
        val tuningStart = 6 + choiceControl.options.size
        item(key = "tuning_label") {
            SettingsRowFrame(index = tuningStart, motion = motion) {
                SettingsGroupLabel(stringResource(R.string.settings_model_hub_tuning))
            }
        }
        item(key = "hub_tool_call") {
            SettingsRowFrame(index = tuningStart + 1, motion = motion) {
                SettingsToggleRow(
                    title = stringResource(R.string.settings_model_cap_tools),
                    checked = tuning.supportsToolCall,
                    onCheckedChange = { updateTuning(tuning.copy(supportsToolCall = it)) },
                )
            }
        }
        item(key = "hub_vision") {
            SettingsRowFrame(index = tuningStart + 2, motion = motion) {
                SettingsToggleRow(
                    title = stringResource(R.string.settings_row_vision_enabled),
                    checked = tuning.supportsVision,
                    onCheckedChange = { updateTuning(tuning.copy(supportsVision = it)) },
                )
            }
        }
        item(key = "hub_thinking") {
            SettingsRowFrame(index = tuningStart + 3, motion = motion) {
                SettingsToggleRow(
                    title = stringResource(R.string.settings_row_default_thinking),
                    checked = tuning.supportsThinking,
                    onCheckedChange = { updateTuning(tuning.copy(supportsThinking = it)) },
                )
            }
        }
        item(key = "hub_effort_chips") {
            SettingsRowFrame(index = tuningStart + 4, motion = motion) {
                ReasoningEffortPillRow(
                    selected = tuning.effort,
                    onSelect = { effort -> updateTuning(tuning.copy(effort = effort)) },
                )
            }
        }
        item(key = "hub_temp_nav") {
            SettingsRowFrame(index = tuningStart + 5, motion = motion) {
                SettingsNavRow(
                    title = stringResource(R.string.settings_row_temperature),
                    value = tuning.tempOverride?.let { formatNumber(it, 1) }
                        ?: stringResource(R.string.settings_model_global_badge),
                    onClick = { onOpenModelNumber(SettingsKey.TEMPERATURE) },
                )
            }
        }
        item(key = "hub_top_p_nav") {
            SettingsRowFrame(index = tuningStart + 6, motion = motion) {
                SettingsNavRow(
                    title = stringResource(R.string.settings_row_top_p),
                    value = tuning.topPOverride?.let { formatNumber(it, 2) }
                        ?: stringResource(R.string.settings_model_global_badge),
                    onClick = { onOpenModelNumber(SettingsKey.TOP_P) },
                )
            }
        }
    }
}

@Composable
private fun ReasoningEffortPillRow(
    selected: ReasoningEffort,
    onSelect: (ReasoningEffort) -> Unit,
) {
    val context = LocalContext.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        ReasoningEffort.entries.forEach { effort ->
            val labelRes = when (effort) {
                ReasoningEffort.NONE -> R.string.settings_reasoning_off
                ReasoningEffort.LOW -> R.string.settings_reasoning_low
                ReasoningEffort.MEDIUM -> R.string.settings_reasoning_medium
                ReasoningEffort.HIGH -> R.string.settings_reasoning_high
            }
            val isSelected = selected == effort
            FilledTonalButton(
                onClick = {
                    context.vibrateConfirm()
                    onSelect(effort)
                },
                shape = RoundedCornerShape(percent = 50),
                // 互斥分段选择：选中态是"当前档位"，不是主操作；色对只从主题的分段档来（官方
                // FilledTonalButton 默认没有选中态槽位，这里不自己拍色值，只引用主题里的那一对）
                colors = segmentButtonColors(isSelected),
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 40.dp)
                    .semantics { role = Role.RadioButton },
            ) {
                Text(
                    text = stringResource(labelRes),
                    style = MaterialTheme.typography.labelMedium,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/**
 * 单模型能力与采样参数调校页（[SettingControl.ModelTuning]）：
 * - 模型标识莫奈标签；
 * - Tool Call / Vision / Thinking 能力开关；
 * - [ReasoningEffort] M3E 横向胶囊切换；
 * - 采样参数跳入无冲突数值页调节（移除列表内嵌 Slider +/- 与滚轮冲突）。
 */
@Composable
internal fun M3EModelTuningPage(
    item: SettingItem,
    control: SettingControl.ModelTuning,
    onSaveTuning: (SettingControl.ModelTuning) -> Unit,
    onOpenNumber: (SettingsKey) -> Unit = {},
    onBack: () -> Unit,
    onOpenModelNumber: (SettingsKey) -> Unit = onOpenNumber,
) {
    val state = rememberTransformingLazyColumnState()
    var tuning by remember(control.modelId, control) { mutableStateOf(control) }

    fun update(next: SettingControl.ModelTuning) {
        tuning = next
        onSaveTuning(next)
    }

    SettingsScreenScaffold(
        state = state,
        onBack = onBack,
        rowSpacing = SettingsLayout.DetailRowSpacing,
    ) { motion ->
        item(key = "header") {
            SettingsHeaderRow(title = stringResource(item.titleRes), motion = motion, onBack = onBack)
        }
        item(key = "model_badge") {
            SettingsRowFrame(index = 1, motion = motion) {
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = tuning.modelId.ifBlank { stringResource(R.string.settings_value_empty) },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .clip(RoundedCornerShape(percent = 50))
                            .background(MaterialTheme.colorScheme.primaryContainer)
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                    )
                }
            }
        }
        item(key = "tool_call") {
            SettingsRowFrame(index = 2, motion = motion) {
                SettingsToggleRow(
                    title = stringResource(R.string.settings_model_cap_tools),
                    checked = tuning.supportsToolCall,
                    onCheckedChange = { update(tuning.copy(supportsToolCall = it)) },
                )
            }
        }
        item(key = "vision") {
            SettingsRowFrame(index = 3, motion = motion) {
                SettingsToggleRow(
                    title = stringResource(R.string.settings_row_vision_enabled),
                    checked = tuning.supportsVision,
                    onCheckedChange = { update(tuning.copy(supportsVision = it)) },
                )
            }
        }
        item(key = "thinking") {
            SettingsRowFrame(index = 4, motion = motion) {
                SettingsToggleRow(
                    title = stringResource(R.string.settings_row_default_thinking),
                    checked = tuning.supportsThinking,
                    onCheckedChange = { update(tuning.copy(supportsThinking = it)) },
                )
            }
        }
        item(key = "effort_label") {
            SettingsRowFrame(index = 5, motion = motion) {
                SettingsGroupLabel(stringResource(R.string.settings_row_reasoning_effort))
            }
        }
        item(key = "effort_pills") {
            SettingsRowFrame(index = 6, motion = motion) {
                ReasoningEffortPillRow(
                    selected = tuning.effort,
                    onSelect = { effort -> update(tuning.copy(effort = effort)) },
                )
            }
        }
        item(key = "temp_nav") {
            SettingsRowFrame(index = 7, motion = motion) {
                SettingsNavRow(
                    title = stringResource(R.string.settings_row_temperature),
                    value = tuning.tempOverride?.let { formatNumber(it, 1) }
                        ?: stringResource(R.string.settings_model_global_badge),
                    onClick = { onOpenModelNumber(SettingsKey.TEMPERATURE) },
                )
            }
        }
        item(key = "top_p_nav") {
            SettingsRowFrame(index = 8, motion = motion) {
                SettingsNavRow(
                    title = stringResource(R.string.settings_row_top_p),
                    value = tuning.topPOverride?.let { formatNumber(it, 2) }
                        ?: stringResource(R.string.settings_model_global_badge),
                    onClick = { onOpenModelNumber(SettingsKey.TOP_P) },
                )
            }
        }
    }
}

/**
 * 动作型详情页（[SettingControl.Action] — 一键拉取远端模型列表 & 状态回执）。
 */
@Composable
internal fun M3EActionPage(
    item: SettingItem,
    control: SettingControl.Action,
    onFetchModels: suspend () -> ModelFetchOutcome,
    onSelectModel: (String) -> Unit,
    onBack: () -> Unit,
) {
    val state = rememberTransformingLazyColumnState()
    val scope = rememberCoroutineScope()
    var running by remember(item.key) { mutableStateOf(false) }
    var outcome by remember(item.key) { mutableStateOf<ModelFetchOutcome?>(null) }

    val failureText = when (val result = outcome) {
        is ModelFetchOutcome.Failure -> if (result.reason == ModelFetchFailure.HTTP) {
            stringResource(ModelCatalog.errorTextRes(result.reason), result.statusCode?.toString() ?: "?")
        } else {
            stringResource(ModelCatalog.errorTextRes(result.reason))
        }
        else -> null
    }
    val fallbackHint = control.statusLabel.ifBlank {
        item.summaryRes?.let { stringResource(it) }.orEmpty()
    }

    SettingsScreenScaffold(
        state = state,
        onBack = onBack,
        centered = true,
        rowSpacing = SettingsLayout.DetailRowSpacing,
    ) { motion ->
        item(key = "header") {
            SettingsHeaderRow(title = stringResource(item.titleRes), motion = motion, onBack = onBack)
        }
        item(key = "trigger") {
            SettingsRowFrame(index = 1, motion = motion) {
                Card(
                    onClick = {
                        if (!running) {
                            running = true
                            scope.launch {
                                outcome = onFetchModels()
                                running = false
                            }
                        }
                    },
                    enabled = item.enabled && !running,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                    contentPadding = SettingsLayout.RowContentPadding,
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                ) {
                    Text(
                        text = if (running) {
                            stringResource(R.string.settings_model_fetching)
                        } else {
                            stringResource(R.string.settings_action_run)
                        },
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        when (val result = outcome) {
            is ModelFetchOutcome.Success -> {
                item(key = "fetch_summary") {
                    SettingsRowFrame(index = 2, motion = motion) {
                        Text(
                            text = "${result.modelIds.size} models · ${result.latencyMs}ms",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                itemsIndexed(result.modelIds.take(16), key = { _, id -> "fetched_$id" }) { idx, modelId ->
                    SettingsRowFrame(index = 3 + idx, motion = motion) {
                        SettingsOptionRow(
                            text = modelId,
                            selected = false,
                            onClick = {
                                onSelectModel(modelId)
                                onBack()
                            },
                        )
                    }
                }
            }

            is ModelFetchOutcome.Failure -> {
                item(key = "fetch_error") {
                    SettingsRowFrame(index = 2, motion = motion) {
                        Card(
                            // 错误提示面（非破坏动作）：主题里的 errorNotice 档
                            colors = errorNoticeCardColors(),
                            contentPadding = SettingsLayout.RowContentPadding,
                            modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                        ) {
                            Text(
                                text = failureText.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }

            null -> {
                if (fallbackHint.isNotBlank()) {
                    item(key = "status_hint") {
                        SettingsRowFrame(index = 2, motion = motion) {
                            Text(
                                text = fallbackHint,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 诊断包导出页（[SettingControl.Action] + [ACTION_DIAG_EXPORT]）。
 *
 * 骨架与其它详情页一致：标题条 + 一枚可点胶囊（[SettingsNavRow]）+ 导出后的只读胶囊
 * （[SettingsInfoRow]），没有自造行样式。摘要内容与落盘路径全由 [SettingsStore.exportDiagnostics]
 * 决定，本页只负责触发与回显 —— 于是 M3E 与终端导出的是同一份文本、同一个目录。
 *
 * 未导出时显示说明行（[SettingItem.summaryRes]，与 FETCH_MODELS 动作页同一种提示位置），
 * 导出后换成路径行：路径按文件名 + 完整路径两段给，文件名短、完整路径可读。
 */
@Composable
internal fun M3EDiagExportPage(
    item: SettingItem,
    onExport: () -> String,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val state = rememberTransformingLazyColumnState()
    var exportedPath by remember(item.key) { mutableStateOf("") }
    var failed by remember(item.key) { mutableStateOf(false) }
    val summaryText = item.summaryRes?.let { stringResource(it) }

    SettingsScreenScaffold(
        state = state,
        onBack = onBack,
        centered = true,
        rowSpacing = SettingsLayout.DetailRowSpacing,
    ) { motion ->
        item(key = "header") {
            SettingsHeaderRow(title = stringResource(item.titleRes), motion = motion, onBack = onBack)
        }
        item(key = "trigger") {
            SettingsRowFrame(index = 1, motion = motion) {
                SettingsNavRow(
                    title = stringResource(R.string.settings_row_diag_export),
                    value = stringResource(
                        if (failed) R.string.settings_diag_export_failed else R.string.settings_action_run,
                    ),
                    onClick = {
                        val path = onExport()
                        exportedPath = path
                        failed = path.isEmpty()
                        if (failed) context.vibrateTick() else context.vibrateConfirm()
                    },
                )
            }
        }
        if (exportedPath.isNotEmpty()) {
            item(key = "exported_path") {
                SettingsRowFrame(index = 2, motion = motion) {
                    SettingsInfoRow(
                        title = stringResource(R.string.settings_diag_export_written),
                        // 只回显文件名：完整路径有 80+ 字符，塞进 192dp 行里必被省略号截断，
                        // 而它又不在用户能打开的位置（应用私有目录），写成完整路径只是看起来详尽
                        value = exportedPath.substringAfterLast('/'),
                    )
                }
            }
        } else if (summaryText != null) {
            item(key = "status_hint") {
                SettingsRowFrame(index = 2, motion = motion) {
                    Text(
                        text = summaryText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        // 一行：这一页三块（标题 / 触发行 / 说明）已经占满 192dp，
                        // 说明占两行时底部月牙返回键被顶到圆屏外（真机 y=370..378，只剩 8px）
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

/** 网络 9 项自检页（[ACTION_NET_DIAG]）。 */
@Composable
internal fun M3ENetDiagPage(
    item: SettingItem,
    control: SettingControl.Action,
    onRunNetDiag: suspend () -> String,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val state = rememberTransformingLazyColumnState()
    val scope = rememberCoroutineScope()
    var running by remember(item.key) { mutableStateOf(false) }
    var reportText by remember(item.key) { mutableStateOf(control.statusLabel) }
    val summaryText = item.summaryRes?.let { stringResource(it) }

    SettingsScreenScaffold(
        state = state,
        onBack = onBack,
        centered = true,
        rowSpacing = SettingsLayout.DetailRowSpacing,
    ) { motion ->
        item(key = "header") {
            SettingsHeaderRow(title = stringResource(item.titleRes), motion = motion, onBack = onBack)
        }
        item(key = "trigger") {
            SettingsRowFrame(index = 1, motion = motion) {
                Card(
                    onClick = {
                        if (!running) {
                            context.vibrateConfirm()
                            running = true
                            scope.launch {
                                reportText = onRunNetDiag()
                                running = false
                                context.vibrateConfirm()
                            }
                        }
                    },
                    enabled = item.enabled && !running,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                    contentPadding = SettingsLayout.RowContentPadding,
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                ) {
                    Text(
                        text = if (running) {
                            stringResource(R.string.settings_net_diag_running)
                        } else {
                            stringResource(R.string.settings_action_run)
                        },
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        val body = reportText.ifBlank { summaryText.orEmpty() }
        if (body.isNotBlank()) {
            item(key = "net_diag_result") {
                SettingsRowFrame(index = 2, motion = motion) {
                    Text(
                        text = body,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        maxLines = 6,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

/**
 * 长期记忆条目管理页（[SettingControl.MemoryList]）：
 * 查看全部条目 / 新增记忆 / 逐条删除 / 二次确认仅清空记忆（绝不清除连接与偏好设置）。
 */
@Composable
internal fun M3EMemoryListPage(
    item: SettingItem,
    initialEntries: List<MemoryEntry>,
    onLoadEntries: () -> List<MemoryEntry>,
    onAddEntry: (String) -> MemoryEntry?,
    onDeleteEntry: (String) -> Boolean,
    onClearOnlyMemory: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val state = rememberTransformingLazyColumnState()
    val focusManager = LocalFocusManager.current
    var entries by remember(item.key) { mutableStateOf(initialEntries) }
    var draft by remember(item.key) { mutableStateOf("") }
    var feedback by remember(item.key) { mutableStateOf<String?>(null) }
    var clearArmed by remember(item.key) { mutableStateOf(false) }
    val emptyErrorText = stringResource(R.string.settings_text_error_empty)
    val dupOrFullText = stringResource(R.string.settings_memory_duplicate_or_full)

    fun submitNew() {
        val text = draft.trim()
        if (text.isEmpty()) {
            feedback = emptyErrorText
            return
        }
        val created = onAddEntry(text)
        if (created != null) {
            context.vibrateConfirm()
            draft = ""
            feedback = null
            clearArmed = false
            entries = onLoadEntries()
        } else {
            feedback = dupOrFullText
        }
    }

    SettingsScreenScaffold(
        state = state,
        onBack = onBack,
        rowSpacing = SettingsLayout.DetailRowSpacing,
    ) { motion ->
        item(key = "header") {
            SettingsHeaderRow(title = stringResource(item.titleRes), motion = motion, onBack = onBack)
        }
        item(key = "add_field") {
            SettingsRowFrame(index = 1, motion = motion) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(percent = 50))
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    BasicTextField(
                        value = draft,
                        onValueChange = {
                            draft = it
                            feedback = null
                            clearArmed = false
                        },
                        textStyle = MaterialTheme.typography.bodyMedium.copy(
                            color = MaterialTheme.colorScheme.onSurface,
                            textAlign = TextAlign.Center,
                        ),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = {
                            focusManager.clearFocus()
                            submitNew()
                        }),
                        decorationBox = { inner ->
                            Box(modifier = Modifier.fillMaxWidth()) {
                                if (draft.isEmpty()) {
                                    Text(
                                        text = stringResource(R.string.settings_text_placeholder),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        textAlign = TextAlign.Center,
                                        maxLines = 1,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                                inner()
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        item(key = "add_save") {
            SettingsRowFrame(index = 2, motion = motion) {
                // 主操作（添加记忆）= 官方 Button 默认色
                Button(
                    onClick = {
                        focusManager.clearFocus()
                        submitNew()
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
        if (feedback != null) {
            item(key = "mem_feedback") {
                SettingsRowFrame(index = 3, motion = motion) {
                    Text(
                        text = feedback.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        if (entries.isEmpty()) {
            item(key = "mem_empty") {
                SettingsRowFrame(index = 4, motion = motion) {
                    Text(
                        text = stringResource(R.string.settings_value_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    )
                }
            }
        } else {
            itemsIndexed(entries, key = { _, entry -> "mem_${entry.id}" }) { idx, entry ->
                SettingsRowFrame(index = 4 + idx, motion = motion) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                        contentPadding = SettingsLayout.RowContentPadding,
                        modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = entry.content,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(dangerContainerColor())
                                    .clickable(role = Role.Button) {
                                        if (onDeleteEntry(entry.id)) {
                                            context.vibrateConfirm()
                                            entries = onLoadEntries()
                                            clearArmed = false
                                        }
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = stringResource(R.string.settings_memory_delete),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = dangerContentColor(),
                                )
                            }
                        }
                    }
                }
            }
            item(key = "mem_clear_all") {
                SettingsRowFrame(index = 4 + entries.size, motion = motion) {
                    Card(
                        onClick = {
                            if (clearArmed) {
                                onClearOnlyMemory()
                                entries = onLoadEntries()
                                clearArmed = false
                            } else {
                                clearArmed = true
                            }
                        },
                        // 危险卡片也走同一档：静息 = 中性面 + 危险字，武装 = 危险容器 + 危险字
                        colors = dangerCardColors(clearArmed),
                        contentPadding = SettingsLayout.RowContentPadding,
                        modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                    ) {
                        Text(
                            text = stringResource(
                                if (clearArmed) R.string.settings_memory_clear_confirm else R.string.settings_memory_clear,
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = dangerContentColor(),
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}

/**
 * 无级连续拖动滑杆：替代只能点按步进的 Wear M3 1.7.1 Slider。
 * 拖拽期间在指针流消费横向事件，防止外层 settingsGestureBack 误判为左滑返回；
 * 同时支持点按轨道任意位置直达目标值。
 */
@Composable
internal fun SteplessSlider(
    value: Float,
    min: Float,
    max: Float,
    step: Float,
    continuous: Boolean,
    enabled: Boolean,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val latestOnChange by rememberUpdatedState(onValueChange)
    val latestOnFinished by rememberUpdatedState(onValueChangeFinished)
    val span = (max - min).takeIf { it > 0f } ?: 1f
    val fraction = ((value - min) / span).coerceIn(0f, 1f)
    val trackBg = MaterialTheme.colorScheme.surfaceContainerHigh
    val trackFill = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.24f)
    val thumbColor = if (enabled) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)

    fun valueForX(x: Float, width: Float): Float {
        if (width <= 0f) return value
        val rawFrac = (x / width).coerceIn(0f, 1f)
        val raw = min + rawFrac * span
        return if (continuous || step <= 0f) {
            ((raw * 100f).roundToInt() / 100f).coerceIn(min, max)
        } else {
            val stepsFromMin = ((raw - min) / step).roundToInt()
            (min + stepsFromMin * step).coerceIn(min, max)
        }
    }

    Box(
        modifier = modifier
            .height(36.dp)
            .clip(RoundedCornerShape(percent = 50))
            .background(trackBg)
            .pointerInput(enabled, min, max, step, continuous) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    val width = size.width.toFloat()
                    var current = valueForX(down.position.x, width)
                    latestOnChange(current)
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        change.consume()
                        if (!change.pressed) {
                            latestOnFinished(current)
                            break
                        }
                        val next = valueForX(change.position.x, width)
                        if (next != current) {
                            current = next
                            latestOnChange(next)
                        }
                    }
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Canvas(modifier = Modifier.fillMaxWidth().height(36.dp)) {
            val trackH = size.height
            val pad = trackH * 0.16f
            val innerH = trackH - pad * 2f
            val usableW = (size.width - pad * 2f).coerceAtLeast(1f)
            val fillW = (usableW * fraction).coerceAtLeast(innerH)
            drawRoundRect(
                color = trackFill,
                topLeft = androidx.compose.ui.geometry.Offset(pad, pad),
                size = androidx.compose.ui.geometry.Size(fillW.coerceAtMost(usableW), innerH),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(innerH / 2f, innerH / 2f),
            )
            val thumbCenterX = (pad + innerH / 2f + (usableW - innerH) * fraction)
                .coerceIn(pad + innerH / 2f, size.width - pad - innerH / 2f)
            drawCircle(
                color = thumbColor,
                radius = innerH * 0.30f,
                center = androidx.compose.ui.geometry.Offset(thumbCenterX, size.height / 2f),
            )
        }
    }
}

private const val FlashDurationMs = 1_400L

internal fun sliderSteps(control: SettingControl.Number): Int =
    (control.intervals - 1).coerceIn(0, 64)

@Composable
internal fun numberValueText(control: SettingControl.Number): String =
    numberText(control, control.value)

@Composable
internal fun numberText(control: SettingControl.Number, value: Float): String {
    val shown = if (control.percent) value * 100f else value
    val decimals = if (control.percent) 0 else control.decimals
    val number = formatNumber(shown, decimals)
    return control.unitRes?.let { stringResource(it, number) } ?: number
}

@Composable
internal fun optionLabel(option: ChoiceOption): String =
    option.labelRes?.let { stringResource(it) } ?: option.label ?: option.value

@Composable
internal fun settingValueText(item: SettingItem): String = when (val control = item.control) {
    is SettingControl.Toggle -> if (control.on) "ON" else "OFF"
    is SettingControl.Choice -> control.options
        .firstOrNull { it.value == control.current }
        ?.let { optionLabel(it) }
        ?: control.current
    is SettingControl.Number -> numberValueText(control)
    is SettingControl.Text -> when {
        !control.secret -> control.display.ifBlank { stringResource(R.string.settings_value_empty) }
        control.display == MASKED_SECRET -> stringResource(R.string.settings_value_secret_set)
        else -> stringResource(R.string.settings_value_secret_unset)
    }
    is SettingControl.Info -> control.address.ifBlank {
        stringResource(R.string.settings_console_not_running)
    }
    is SettingControl.ModelTuning -> control.modelId.ifBlank {
        stringResource(R.string.settings_value_empty)
    }
    is SettingControl.Action -> control.statusLabel.ifBlank {
        stringResource(R.string.settings_action_run)
    }
    is SettingControl.MemoryList -> stringResource(R.string.settings_section_items, control.count)
}

package com.example.myapplication.presentation.ui.settings

import android.os.SystemClock
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selectableGroup
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnScope
import androidx.wear.compose.foundation.lazy.itemsIndexed
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.AlertDialogDefaults
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.FilledTonalIconButton
import androidx.wear.compose.material3.Icon
import androidx.compose.ui.focus.onFocusChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.RadioButton
import androidx.wear.compose.material3.Text
import com.example.myapplication.R
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ApiProtocol
import com.example.myapplication.agent.ModelConfig
import com.example.myapplication.agent.ModelConfigCodec
import com.example.myapplication.agent.ProviderProfile
import com.example.myapplication.agent.ProviderProfileBook
import com.example.myapplication.agent.ReasoningEffort
import com.example.myapplication.agent.SamplingBounds
import com.example.myapplication.agent.SettingsChangeBus
import com.example.myapplication.agent.contract.MemoryEntry
import com.example.myapplication.agent.contract.MemoryFactBook
import com.example.myapplication.agent.net.NetworkTarget
import com.example.myapplication.agent.remote.ConsoleServer
import com.example.myapplication.agent.remote.ConsoleService
import com.example.myapplication.presentation.RotaryBus
import com.example.myapplication.presentation.ui.brand.BrandId
import com.example.myapplication.presentation.ui.scroll.SilkyMotion
import com.example.myapplication.presentation.ui.theme.Wear
import com.example.myapplication.presentation.ui.theme.dangerButtonColors
import com.example.myapplication.presentation.ui.theme.dangerContainerColor
import com.example.myapplication.presentation.ui.theme.dangerContentColor
import com.example.myapplication.presentation.ui.theme.errorNoticeCardColors
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * M3E 的第三层：单个设置项的详情页。
 *
 * 三页共用同一个骨架 [SettingsScreenScaffold]，行都由 [SettingsRowFrame] 包一层 ——
 * 于是"缩进、对齐、行高、入场错峰、双模缩放"与第二层完全一致，切换层级不会跳。
 */

internal const val M3E_DETAIL_HEADER_TAG = "m3e-detail-header"

/**
 * 三级详情页专用的 M3E hero header。
 *
 * 二级菜单继续使用原来的共享标题条。详情页需要同时表达返回、当前项和说明，
 * 因此把标题、摘要和返回动作收进一个低强调的主题容器，避免一行轻飘的文字和正文脱节，
 * 同时让主操作和详情上下文保留清晰的视觉层级。
 */
@Composable
private fun M3EDetailHeader(
    item: SettingItem,
    onBack: () -> Unit,
    showSummary: Boolean = true,
) {
    val context = LocalContext.current
    val title = stringResource(item.titleRes)
    val summary = if (showSummary) item.summaryRes?.let { stringResource(it) } else null
    val accent = MaterialTheme.colorScheme.primary
    Card(
        onClick = {
            context.vibrateTick()
            onBack()
        },
        shape = RoundedCornerShape(28.dp, 28.dp, 16.dp, 16.dp),
        colors = CardDefaults.cardColors(
            // 三级详情页标题承担导航和上下文提示，使用低强调表面避免把每页切成
            // 一块高对比色卡片。主操作仍保留 primary 档，层级靠排版和留白表达。
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        contentPadding = SettingsLayout.RowContentPadding,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = SettingsLayout.RowMinHeight)
            .testTag(M3E_DETAIL_HEADER_TAG),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_arrow_back_24),
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(24.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!summary.isNullOrBlank()) {
                    Text(
                        text = summary,
                        modifier = Modifier.fillMaxWidth(),
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            androidx.compose.foundation.layout.Spacer(Modifier.size(24.dp))
        }
    }
}

/** 统一 M3 风格输入框包装（圆角容器 + 主题光标 + 聚焦/错误描边）。 */
@Composable
internal fun M3ESettingsTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    fieldModifier: Modifier = Modifier,
    isError: Boolean = false,
    textAlign: TextAlign = TextAlign.Center,
    keyboardOptions: KeyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    paddingValues: PaddingValues = SettingsLayout.RowContentPadding,
    shape: androidx.compose.ui.graphics.Shape = RoundedCornerShape(percent = 50),
    enabled: Boolean = true,
    maxLines: Int = 1,
    hintLines: Int = 1,
) {
    var focused by remember { mutableStateOf(false) }
    val borderColor = when {
        isError -> MaterialTheme.colorScheme.error
        focused -> MaterialTheme.colorScheme.primary
        else -> null
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.5f)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .then(
                if (borderColor != null) {
                    Modifier.border(1.5.dp, borderColor, shape)
                } else {
                    Modifier
                },
            ),
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            visualTransformation = if (keyboardOptions.keyboardType == KeyboardType.Password) {
                PasswordVisualTransformation()
            } else VisualTransformation.None,
            textStyle = MaterialTheme.typography.bodyMedium.copy(
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = textAlign,
            ),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            enabled = enabled,
            singleLine = maxLines == 1,
            maxLines = maxLines,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            decorationBox = { inner ->
                Box(
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight).padding(paddingValues),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (value.isEmpty() && placeholder.isNotEmpty()) {
                        Text(
                            text = placeholder,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = textAlign,
                            maxLines = hintLines,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    inner()
                }
            },
            modifier = fieldModifier.fillMaxWidth().onFocusChanged { focused = it.isFocused },
        )
    }
}

@Composable
private fun BrandMarkIcon(baseUrl: String, modelId: String, size: Dp = 18.dp) {
    val brand = remember(baseUrl, modelId) { BrandId.fromEndpoint(baseUrl, modelId) }
    if (brand.officialRes != 0) {
        Image(
            painter = painterResource(brand.officialRes),
            contentDescription = null,
            modifier = Modifier.size(size),
        )
    } else {
        Icon(
            painter = painterResource(brand.markRes),
            contentDescription = null,
            tint = brand.accent,
            modifier = Modifier.size(size),
        )
    }
}

private fun providerProfileMeta(profile: ProviderProfile): String {
    val protocol = when (ModelConfigCodec.parseProtocol(profile.apiProtocol)) {
        ApiProtocol.OPENAI_CHAT -> "OpenAI"
        ApiProtocol.OPENAI_RESPONSES -> "Responses"
        ApiProtocol.ANTHROPIC_MESSAGES -> "Anthropic"
        ApiProtocol.GEMINI_NATIVE -> "Gemini"
        ApiProtocol.AZURE_OPENAI -> "Azure"
    }
    val host = NetworkTarget.hostOf(profile.baseUrl).orEmpty()
    return listOf(protocol, host, profile.modelName.trim())
        .filter { it.isNotEmpty() }
        .joinToString(" · ")
}

private fun profileProtocolStorage(protocol: ApiProtocol): String = when (protocol) {
    ApiProtocol.ANTHROPIC_MESSAGES -> "ANTHROPIC"
    ApiProtocol.GEMINI_NATIVE -> "GEMINI"
    ApiProtocol.OPENAI_RESPONSES -> "OPENAI_RESPONSES"
    ApiProtocol.AZURE_OPENAI -> "AZURE_OPENAI"
    ApiProtocol.OPENAI_CHAT -> ProviderProfile.DEFAULT_API_PROTOCOL
}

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
            M3EDetailHeader(item = item, onBack = onBack)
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
                        throttler.onValueChange(next)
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

/** 供应商档案列表页：切档 + 元数据摘要徽标 + 改名/覆盖 + 二次确认删除 + 竖排满宽新增。 */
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
    val prefs = remember(context) { AgentPreferences(context) }
    val state = rememberTransformingLazyColumnState()
    val focusManager = LocalFocusManager.current
    val animationsEnabled = LocalAnimationsEnabled.current
    var profileRev by remember(item.key) { mutableIntStateOf(0) }
    var draftName by remember(item.key) { mutableStateOf("") }
    var feedback by remember(item.key) { mutableStateOf<String?>(null) }
    var feedbackIsError by remember(item.key) { mutableStateOf(false) }
    var renamingId by remember(item.key) { mutableStateOf<String?>(null) }
    var renameDraft by remember(item.key) { mutableStateOf("") }
    var pendingDelete by remember(item.key) { mutableStateOf<ChoiceOption?>(null) }
    var pendingOverwrite by remember(item.key, control.current) { mutableStateOf<ChoiceOption?>(null) }

    val profileBook = remember(item.key, profileRev, control.options) { prefs.providerProfiles() }
    val selectedIdx = selectedChoiceIndex(control.options, control.current) { option, current ->
        option.value == current
    }
    val emptyErrorText = stringResource(R.string.settings_text_error_empty)
    val limitText = stringResource(R.string.settings_provider_limit_reached)
    val updatedText = stringResource(R.string.settings_provider_updated)
    val keySetLabel = stringResource(R.string.settings_provider_key_set)
    val keyUnsetLabel = stringResource(R.string.settings_provider_key_unset)
    val proxyLabel = stringResource(R.string.settings_provider_proxy_badge)
    val headersLabel = stringResource(R.string.settings_provider_headers_badge)
    val renameLabel = stringResource(R.string.settings_provider_rename)
    val deleteLabel = stringResource(R.string.settings_provider_delete)

    fun overwriteProfileWithCurrent(profileId: String) {
        val currentBook = prefs.providerProfiles()
        val activeCfg = ModelConfigCodec.decode(prefs.modelConfigsJson).findById(prefs.modelName)
        val protocol = profileProtocolStorage(activeCfg?.protocol ?: ApiProtocol.OPENAI_CHAT)
        val updatedProfiles = currentBook.profiles.map { profile ->
            if (profile.id == profileId) {
                profile.copy(
                    baseUrl = prefs.baseUrl,
                    apiKey = prefs.apiKey,
                    modelName = prefs.modelName,
                    apiProtocol = protocol,
                    customHeadersJson = prefs.customHeadersJson,
                    proxyUrl = prefs.proxyUrl,
                )
            } else {
                profile
            }
        }
        prefs.saveProviderProfiles(currentBook.copy(profiles = updatedProfiles))
        SettingsChangeBus.bump()
        profileRev++
        feedbackIsError = false
        feedback = updatedText
        context.vibrateConfirm()
    }

    SettingsScreenScaffold(state = state, onBack = onBack, rowSpacing = SettingsLayout.DetailRowSpacing) { motion ->
        item(key = "header") {
            M3EDetailHeader(item = item, onBack = onBack)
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
                val profile = profileBook.profiles.firstOrNull { it.id == option.value }
                val displayName = profile?.name?.ifBlank { option.value } ?: optionLabel(option)
                val isRenaming = renamingId == option.value
                SettingsRowFrame(index = idx + 1, motion = motion) {
                    Card(
                        onClick = {
                            context.vibrateConfirm()
                            onPick(option.value)
                        },
                        enabled = item.enabled,
                        shape = if (isSelected) RoundedCornerShape(18.dp) else MaterialTheme.shapes.large,
                        colors = CardDefaults.cardColors(
                            containerColor = if (isSelected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainer
                            },
                        ),
                        contentPadding = SettingsLayout.RowContentPadding,
                        modifier = Modifier
                            .fillMaxWidth()
                            .animateContentSize(animationSpec = if (animationsEnabled) spring() else snap())
                            .semantics { this.selected = isSelected },
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (profile != null) {
                                    BrandMarkIcon(profile.baseUrl, profile.modelName, size = 18.dp)
                                }
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = displayName,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = if (isSelected) {
                                            MaterialTheme.colorScheme.onPrimaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (profile != null) {
                                        val meta = providerProfileMeta(profile)
                                        if (meta.isNotEmpty()) {
                                            Text(
                                                text = meta,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = if (isSelected) {
                                                    MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                                                } else {
                                                    MaterialTheme.colorScheme.onSurfaceVariant
                                                },
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                                if (isSelected) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_check_24),
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                            if (profile != null) {
                                val hasKey = profile.apiKey.isNotBlank() || profile.apiKeys.any { it.isNotBlank() }
                                val hasProxy = profile.proxyUrl.isNotBlank()
                                val hasHeaders = profile.customHeadersJson.trim().let { it.isNotEmpty() && it != "{}" }
                                val flags = listOfNotNull(
                                    if (hasKey) keySetLabel else keyUnsetLabel,
                                    proxyLabel.takeIf { hasProxy },
                                    headersLabel.takeIf { hasHeaders },
                                ).joinToString(" · ")
                                Text(
                                    text = flags,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (isSelected) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                FilledTonalIconButton(
                                    onClick = {
                                        if (isRenaming) {
                                            renamingId = null
                                            focusManager.clearFocus()
                                        } else {
                                            renamingId = option.value
                                            renameDraft = displayName
                                        }
                                    },
                                    modifier = Modifier.size(Wear.Size.Touch),
                                ) {
                                    Icon(
                                        painter = painterResource(
                                            if (isRenaming) R.drawable.ic_close_24 else R.drawable.ic_edit_24,
                                        ),
                                        contentDescription = renameLabel,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                                if (!isSelected) {
                                    FilledTonalIconButton(
                                        onClick = { pendingDelete = option.copy(label = displayName) },
                                        modifier = Modifier.size(Wear.Size.Touch),
                                    ) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_delete_24),
                                            contentDescription = deleteLabel,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                }
                            }
                            if (isRenaming) {
                                Column(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    M3ESettingsTextField(
                                        value = renameDraft,
                                        onValueChange = { renameDraft = it },
                                        placeholder = stringResource(R.string.settings_provider_rename_hint),
                                        keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                                    )
                                    Button(
                                        onClick = {
                                            focusManager.clearFocus()
                                            val trimmed = renameDraft.trim()
                                            if (trimmed.isEmpty()) {
                                                feedbackIsError = true
                                                feedback = emptyErrorText
                                            } else {
                                                prefs.renameProviderProfile(option.value, trimmed)
                                                SettingsChangeBus.bump()
                                                profileRev++
                                                renamingId = null
                                                feedbackIsError = false
                                                feedback = updatedText
                                                context.vibrateConfirm()
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                                        label = {
                                            Text(
                                                text = renameLabel,
                                                textAlign = TextAlign.Center,
                                                maxLines = 1,
                                                modifier = Modifier.fillMaxWidth(),
                                            )
                                        },
                                    )
                                }
                            }
                            if (isSelected) {
                                FilledTonalButton(
                                    onClick = { pendingOverwrite = option.copy(label = displayName) },
                                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                                    label = {
                                        Text(
                                            text = stringResource(R.string.settings_provider_update_from_current),
                                            textAlign = TextAlign.Center,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
        if (control.options.size < ProviderProfileBook.MaxProfiles) {
            item(key = "add_provider_input") {
                SettingsRowFrame(index = control.options.size + 1, motion = motion) {
                    M3ESettingsTextField(
                        value = draftName,
                        onValueChange = {
                            draftName = it
                            feedback = null
                        },
                        placeholder = stringResource(R.string.settings_provider_name_hint),
                        isError = feedbackIsError && feedback != null,
                        keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                    )
                }
            }
            item(key = "add_provider_btn") {
                SettingsRowFrame(index = control.options.size + 2, motion = motion) {
                    Button(
                        onClick = {
                            focusManager.clearFocus()
                            val name = draftName.trim()
                            if (name.isEmpty()) {
                                feedbackIsError = true
                                feedback = emptyErrorText
                            } else if (onCreateProvider(name)) {
                                context.vibrateConfirm()
                                draftName = ""
                                feedback = null
                                feedbackIsError = false
                                profileRev++
                            } else {
                                feedbackIsError = true
                                feedback = limitText
                            }
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                        label = {
                            Text(
                                text = stringResource(R.string.settings_provider_add_from_current),
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        },
                    )
                }
            }
        }
        if (feedback != null) {
            item(key = "provider_feedback") {
                SettingsRowFrame(index = control.options.size + 3, motion = motion) {
                    SettingsDetailHint(feedback.orEmpty(), error = feedbackIsError)
                }
            }
        }
    }

    val target = pendingOverwrite ?: pendingDelete
    val overwriting = pendingOverwrite != null
    fun dismissProfileAction() {
        pendingDelete = null
        pendingOverwrite = null
    }
    AlertDialog(
        visible = target != null,
        onDismissRequest = ::dismissProfileAction,
        title = {
            Text(
                text = stringResource(
                    if (overwriting) R.string.settings_provider_overwrite_title
                    else R.string.settings_provider_delete_title,
                ),
                textAlign = TextAlign.Center,
            )
        },
        text = {
            if (target != null) {
                Text(
                    text = stringResource(
                        if (overwriting) R.string.settings_provider_overwrite_message
                        else R.string.settings_provider_delete_message,
                        optionLabel(target),
                    ),
                    textAlign = TextAlign.Center,
                )
            }
        },
        confirmButton = {
            AlertDialogDefaults.ConfirmButton(
                onClick = {
                    dismissProfileAction()
                    if (target != null) {
                        if (overwriting) {
                            overwriteProfileWithCurrent(target.value)
                        } else if (onDeleteProvider(target.value)) {
                            context.vibrateConfirm()
                            profileRev++
                        }
                    }
                },
            )
        },
        dismissButton = {
            AlertDialogDefaults.DismissButton(onClick = ::dismissProfileAction)
        },
    )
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
            M3EDetailHeader(item = item, onBack = onBack, showSummary = false)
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
                    useRadioButton = true,
                    onPick = { option -> onPick(option.value) },
                )
            }
        }
    }
}

@Composable
private fun SettingsDetailHint(text: String, error: Boolean = false) {
    val type = rememberSettingsType()
    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(
            containerColor = if (error) dangerContainerColor() else MaterialTheme.colorScheme.surfaceContainer,
        ),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = SettingsLayout.RowPadding),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall.copy(
                fontSize = type.secondary,
                lineHeight = type.secondaryLineHeight,
            ),
            color = if (error) dangerContentColor() else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
    }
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
            M3EDetailHeader(item = item, onBack = onBack)
        }
        if (hint != null) {
            item(key = "hint") {
                SettingsDetailHint(hint, error = problem != null)
            }
        }
        item(key = "field") {
            SettingsRowFrame(index = 1, motion = motion) {
                M3ESettingsTextField(
                    value = draft,
                    onValueChange = {
                        draft = it
                        problem = null
                        armed = false
                    },
                    placeholder = stringResource(
                        if (secret) {
                            R.string.settings_text_placeholder_secret
                        } else {
                            R.string.settings_text_placeholder
                        },
                    ),
                    isError = problem != null,
                    keyboardOptions = KeyboardOptions(
                        imeAction = ImeAction.Done,
                        keyboardType = if (secret) KeyboardType.Password else KeyboardType.Text,
                    ),
                    keyboardActions = KeyboardActions(onDone = {
                        focusManager.clearFocus()
                        submit()
                    }),
                    paddingValues = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                    fieldModifier = Modifier.focusRequester(focusRequester),
                )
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

/** 只读信息页（网页控制台）：实时运行状态 + 端口漂移提示 + 启停控制 + 访问码复制。 */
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
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var endpoint by remember(item.key) { mutableStateOf(ConsoleEndpoint()) }
    LaunchedEffect(flashSeq) {
        if (flashSeq > 0) {
            delay(FlashDurationMs)
            flashRes = null
        }
    }
    LaunchedEffect(lifecycle, item.key) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                endpoint = withContext(Dispatchers.IO) {
                    val server = ConsoleServer.peek()
                    val port = server?.port ?: -1
                    if (server == null || !server.isRunning || port <= 0) ConsoleEndpoint()
                    else ConsoleEndpoint(port, server.preferredPort, localIpv4())
                }
                delay(CONSOLE_POLL_MS)
            }
        }
    }
    val server = endpoint
    val isRunning = server.port > 0
    val drifted = isRunning && server.port != server.preferredPort
    val flash = flashRes
    val feedback = if (flash != null) stringResource(flash) else summary
    val code = control.code.ifBlank { stringResource(R.string.settings_console_code_missing) }
    val address = server.address.ifBlank { stringResource(R.string.settings_console_not_running) }
    val copyText = consoleUrl(server.address, control.code)
    val copyable = copyText.isNotBlank()

    SettingsScreenScaffold(
        state = state,
        onBack = onBack,
        centered = true,
        rowSpacing = SettingsLayout.DetailRowSpacing,
    ) { motion ->
        item(key = "title") {
            M3EDetailHeader(item = item, onBack = onBack)
        }
        item(key = "console_status") {
            SettingsRowFrame(index = 1, motion = motion) {
                SettingsInfoRow(
                    title = stringResource(
                        if (isRunning) R.string.settings_console_status_running else R.string.settings_console_status_stopped,
                    ),
                    value = if (isRunning) server.port.toString() else "",
                    leading = {
                        Icon(
                            painter = painterResource(R.drawable.ic_m3_network_24),
                            contentDescription = null,
                            tint = if (drifted) dangerContentColor() else MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    valueColor = if (drifted) dangerContentColor() else MaterialTheme.colorScheme.primary,
                    containerColor = if (isRunning) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainer
                    },
                )
            }
        }
        if (drifted) {
            item(key = "port_drift") {
                SettingsRowFrame(index = 2, motion = motion) {
                    SettingsDetailHint(
                        stringResource(
                            R.string.settings_console_port_drift,
                            server.preferredPort,
                            server.port,
                        ),
                        error = true,
                    )
                }
            }
        }
        item(key = "console") {
            SettingsRowFrame(index = 3, motion = motion) {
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
                            if (copyable) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_m3_content_copy_24),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                            Text(
                                text = stringResource(R.string.settings_console_code_label),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                            Text(
                                text = code,
                                style = MaterialTheme.typography.displaySmall,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                            )
                        }
                        Text(
                            text = address,
                            style = MaterialTheme.typography.bodyMedium,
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
                        onClick = {
                            flashRes = if (
                                context.copySettingText(copyLabel, copyText)
                            ) {
                                context.vibrateTick()
                                R.string.settings_console_copied
                            } else {
                                R.string.settings_console_copy_failed
                            }
                            flashSeq++
                        },
                        shape = MaterialTheme.shapes.large,
                        modifier = box,
                    ) { body() }
                } else {
                    Card(shape = MaterialTheme.shapes.large, modifier = box) { body() }
                }
            }
        }
        item(key = "console_toggle") {
            SettingsRowFrame(index = 4, motion = motion) {
                if (isRunning) {
                    Button(
                        onClick = {
                            context.vibrateConfirm()
                            ConsoleService.stop(context)
                        },
                        colors = dangerButtonColors(),
                        modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                        label = {
                            InlineIconLabel(
                                iconRes = R.drawable.ic_m3_stop_24,
                                label = stringResource(R.string.settings_console_stop),
                                maxLines = 1,
                            )
                        },
                    )
                } else {
                    Button(
                        onClick = {
                            context.vibrateConfirm()
                            ConsoleService.start(context)
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                        label = {
                            InlineIconLabel(
                                iconRes = R.drawable.ic_m3_play_24,
                                label = stringResource(R.string.settings_console_start),
                                maxLines = 1,
                            )
                        },
                    )
                }
            }
        }
        if (feedback != null) {
            item(key = "feedback") {
                SettingsRowFrame(index = 5, motion = motion) {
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

private data class ConsoleEndpoint(val port: Int = -1, val preferredPort: Int = -1, val host: String? = null) {
    val address: String get() = if (host == null) "" else "$host:$port"
}

private const val CONSOLE_POLL_MS = 1500L

private enum class ModelConfigNumericField {
    CONTEXT_WINDOW,
    MAX_OUTPUT,
    THINKING_BUDGET,
}

private fun updateModelNumericField(
    prefs: AgentPreferences,
    modelId: String,
    field: ModelConfigNumericField,
    value: Int?,
) {
    val id = modelId.trim()
    if (id.isEmpty()) return
    val book = ModelConfigCodec.decode(prefs.modelConfigsJson)
    val existing = book.findById(id) ?: ModelConfig(id = id)
    val updated = when (field) {
        ModelConfigNumericField.CONTEXT_WINDOW -> existing.copy(contextWindowTokens = value?.takeIf { it > 0 })
        ModelConfigNumericField.MAX_OUTPUT -> existing.copy(maxOutputTokensOverride = SamplingBounds.maxOutputTokens(value))
        ModelConfigNumericField.THINKING_BUDGET -> existing.copy(thinkingBudgetTokens = value?.takeIf { it > 0 })
    }
    prefs.modelConfigsJson = ModelConfigCodec.encode(book.upsert(updated))
    SettingsChangeBus.bump()
}

private fun removeModelEntry(
    prefs: AgentPreferences,
    modelId: String,
    fallbackSelect: (String) -> Unit,
) {
    val target = modelId.trim()
    if (target.isEmpty()) return
    val book = ModelConfigCodec.decode(prefs.modelConfigsJson)
    prefs.modelConfigsJson = ModelConfigCodec.encode(book.remove(target))
    val currentList = ModelCatalog
        .entriesFromCache(prefs.cachedRemoteModels, prefs.modelCatalogFromRemote)
        .map { it.id }
    val remaining = currentList.filterNot { it.equals(target, ignoreCase = true) }
    if (remaining.size != currentList.size) {
        prefs.cachedRemoteModels = remaining.joinToString(",")
    }
    if (prefs.modelName.equals(target, ignoreCase = true)) {
        val next = remaining.firstOrNull() ?: ModelCatalog.BUILT_IN_MODEL_IDS.first()
        fallbackSelect(next)
    }
    SettingsChangeBus.bump()
}

/**
 * M3E 统一模型中心：品牌图标、远端拉取与诊断、竖排自定义添加、竖排推理档位 RadioButton、
 * 共享 [modelTuningSection]（能力开关、Token 上限覆盖编辑器、移除模型）。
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
    onRunNetDiag: (suspend () -> String)? = null,
) {
    val context = LocalContext.current
    val prefs = remember(context) { AgentPreferences(context) }
    val state = rememberTransformingLazyColumnState()
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    var runningFetch by remember(item.key) { mutableStateOf(false) }
    var fetchOutcome by remember(item.key) { mutableStateOf<ModelFetchOutcome?>(null) }
    var runningDiag by remember(item.key) { mutableStateOf(false) }
    var diagReport by remember(item.key) { mutableStateOf("") }
    var customDraft by remember(item.key) { mutableStateOf("") }
    var tuning by remember(tuningControl.modelId, tuningControl) { mutableStateOf(tuningControl) }
    var configRev by remember(item.key) { mutableIntStateOf(0) }
    var confirmRemoveModel by remember(item.key, tuning.modelId) { mutableStateOf(false) }

    val baseUrl = remember(configRev, tuning.modelId) { prefs.baseUrl }
    val configBook = remember(configRev, tuning.modelId) { ModelConfigCodec.decode(prefs.modelConfigsJson) }
    val activeConfig = configBook.findById(tuning.modelId)
    val canRemoveModel = activeConfig != null ||
        ModelCatalog.BUILT_IN_MODEL_IDS.none { it.equals(tuning.modelId, ignoreCase = true) }

    fun updateTuning(next: SettingControl.ModelTuning) {
        tuning = next
        onSaveTuning(next)
        configRev++
    }

    SettingsScreenScaffold(state = state, onBack = onBack, rowSpacing = SettingsLayout.DetailRowSpacing) { motion ->
        item(key = "header") {
            M3EDetailHeader(item = item, onBack = onBack)
        }
        item(key = "active_pill") {
            SettingsRowFrame(index = 1, motion = motion) {
                SettingsInfoRow(
                    title = stringResource(R.string.ui_drawer_current_model),
                    value = tuning.modelId.ifBlank { stringResource(R.string.settings_value_empty) },
                    leading = { BrandMarkIcon(baseUrl, tuning.modelId, size = 20.dp) },
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    valueColor = MaterialTheme.colorScheme.onPrimaryContainer,
                )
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
                                val outcome = onFetchModels()
                                if (outcome is ModelFetchOutcome.Success) {
                                    configRev++
                                }
                                fetchOutcome = outcome
                                runningFetch = false
                            }
                        }
                    },
                    enabled = !runningFetch,
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                    label = {
                        InlineIconLabel(
                            iconRes = R.drawable.ic_m3_refresh_24,
                            label = if (runningFetch) {
                                stringResource(R.string.settings_model_fetching)
                            } else {
                                stringResource(R.string.settings_model_fetch_now)
                            },
                            maxLines = 1,
                        )
                    },
                )
            }
        }
        val hasFetchStatus = fetchOutcome != null || fetchStatus.isNotBlank()
        if (hasFetchStatus) {
            item(key = "fetch_status") {
                val statusText = when (val res = fetchOutcome) {
                    is ModelFetchOutcome.Success -> stringResource(
                        R.string.settings_model_fetch_summary,
                        res.modelIds.size,
                        res.latencyMs,
                    )
                    is ModelFetchOutcome.Failure -> if (res.reason == ModelFetchFailure.HTTP) {
                        stringResource(ModelCatalog.errorTextRes(res.reason), res.statusCode?.toString() ?: "?")
                    } else {
                        stringResource(ModelCatalog.errorTextRes(res.reason))
                    }
                    null -> fetchStatus
                }
                SettingsRowFrame(index = 3, motion = motion) {
                    val success = fetchOutcome as? ModelFetchOutcome.Success
                    if (success != null) {
                        M3EModelFetchSuccessSummary(success)
                    } else {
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
        }
        if (onRunNetDiag != null) {
            item(key = "net_diag_shortcut") {
                SettingsRowFrame(index = 4, motion = motion) {
                    FilledTonalButton(
                        onClick = {
                            if (!runningDiag) {
                                context.vibrateConfirm()
                                runningDiag = true
                                scope.launch {
                                    diagReport = onRunNetDiag()
                                    runningDiag = false
                                }
                            }
                        },
                        enabled = !runningDiag,
                        modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                        label = {
                            InlineIconLabel(
                                iconRes = R.drawable.ic_m3_network_24,
                                label = stringResource(
                                    if (runningDiag) R.string.settings_net_diag_running else R.string.settings_model_net_diag_shortcut,
                                ),
                                maxLines = 1,
                            )
                        },
                    )
                }
            }
            if (diagReport.isNotBlank()) {
                item(key = "hub_diag_report") {
                    SettingsRowFrame(index = 5, motion = motion) {
                        M3ENetDiagResult(diagReport)
                    }
                }
            }
        }
        item(key = "custom_model_input") {
            SettingsRowFrame(index = 6, motion = motion) {
                M3ESettingsTextField(
                    value = customDraft,
                    onValueChange = { customDraft = it },
                    placeholder = stringResource(R.string.settings_model_custom_add),
                    keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                )
            }
        }
        item(key = "custom_model_save") {
            SettingsRowFrame(index = 7, motion = motion) {
                Button(
                    onClick = {
                        focusManager.clearFocus()
                        if (customDraft.isNotBlank() && onAddCustomModel(customDraft)) {
                            context.vibrateConfirm()
                            customDraft = ""
                            configRev++
                        }
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                    label = {
                        InlineIconLabel(
                            iconRes = R.drawable.ic_drawer_add,
                            label = stringResource(R.string.settings_model_custom_add),
                            maxLines = 1,
                        )
                    },
                )
            }
        }
        item(key = "models_label") {
            SettingsRowFrame(index = 8, motion = motion) {
                SettingsGroupLabel(stringResource(R.string.settings_model_hub_picker))
            }
        }
        val selectedModelIdx = selectedChoiceIndex(choiceControl.options, choiceControl.current) { opt, cur ->
            opt.value == cur
        }
        itemsIndexed(choiceControl.options, key = { _, opt -> "hub_model_${opt.value}" }) { idx, option ->
            SettingsRowFrame(index = 9 + idx, motion = motion) {
                SettingsOptionRow(
                    text = optionLabel(option),
                    selected = idx == selectedModelIdx,
                    leading = { BrandMarkIcon(baseUrl, option.value, size = 18.dp) },
                    onClick = {
                        context.vibrateConfirm()
                        onSelectModel(option.value)
                    },
                )
            }
        }
        modelTuningSection(
            startIndex = 9 + choiceControl.options.size,
            motion = motion,
            tuning = tuning,
            activeConfig = activeConfig,
            canRemoveModel = canRemoveModel,
            sectionLabelRes = R.string.settings_model_hub_tuning,
            onUpdateTuning = ::updateTuning,
            onOpenModelNumber = onOpenModelNumber,
            onSaveNumericField = { field, value ->
                updateModelNumericField(prefs, tuning.modelId, field, value)
                configRev++
                context.vibrateConfirm()
            },
            onRequestRemoveModel = { confirmRemoveModel = true },
        )
    }

    AlertDialog(
        visible = confirmRemoveModel,
        onDismissRequest = { confirmRemoveModel = false },
        title = {
            Text(
                text = stringResource(R.string.settings_model_remove_title),
                textAlign = TextAlign.Center,
            )
        },
        text = {
            Text(
                text = stringResource(R.string.settings_model_remove_message, tuning.modelId),
                textAlign = TextAlign.Center,
            )
        },
        confirmButton = {
            AlertDialogDefaults.ConfirmButton(
                onClick = {
                    confirmRemoveModel = false
                    context.vibrateConfirm()
                    removeModelEntry(prefs, tuning.modelId, onSelectModel)
                    configRev++
                },
            )
        },
        dismissButton = {
            AlertDialogDefaults.DismissButton(onClick = { confirmRemoveModel = false })
        },
    )
}

/** 竖排官方 Wear M3 RadioButton 推理努力档位（192dp 大字体零裁字）。 */
@Composable
private fun ReasoningEffortRadioGroup(
    selected: ReasoningEffort,
    onSelect: (ReasoningEffort) -> Unit,
) {
    val context = LocalContext.current
    Column(
        modifier = Modifier.fillMaxWidth().semantics { selectableGroup() },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        ReasoningEffort.entries.forEach { effort ->
            val labelRes = when (effort) {
                ReasoningEffort.NONE -> R.string.settings_reasoning_off
                ReasoningEffort.LOW -> R.string.settings_reasoning_low
                ReasoningEffort.MEDIUM -> R.string.settings_reasoning_medium
                ReasoningEffort.HIGH -> R.string.settings_reasoning_high
            }
            val isSelected = selected == effort
            RadioButton(
                selected = isSelected,
                onSelect = {
                    context.vibrateConfirm()
                    onSelect(effort)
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
                        text = stringResource(labelRes),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
            )
        }
    }
}

private fun TransformingLazyColumnScope.modelTuningSection(
    startIndex: Int,
    motion: SilkyMotion,
    tuning: SettingControl.ModelTuning,
    activeConfig: ModelConfig?,
    canRemoveModel: Boolean,
    sectionLabelRes: Int?,
    onUpdateTuning: (SettingControl.ModelTuning) -> Unit,
    onOpenModelNumber: (SettingsKey) -> Unit,
    onSaveNumericField: (ModelConfigNumericField, Int?) -> Unit,
    onRequestRemoveModel: () -> Unit,
) {
    var cursor = startIndex
    if (sectionLabelRes != null) {
        val labelIdx = cursor++
        item(key = "tuning_label") {
            SettingsRowFrame(index = labelIdx, motion = motion) {
                SettingsGroupLabel(stringResource(sectionLabelRes))
            }
        }
    }
    val toolIdx = cursor++
    item(key = "tuning_tool_call") {
        SettingsRowFrame(index = toolIdx, motion = motion) {
            SettingsToggleRow(
                title = stringResource(R.string.settings_model_cap_tools),
                checked = tuning.supportsToolCall,
                onCheckedChange = { onUpdateTuning(tuning.copy(supportsToolCall = it)) },
            )
        }
    }
    val visionIdx = cursor++
    item(key = "tuning_vision") {
        SettingsRowFrame(index = visionIdx, motion = motion) {
            SettingsToggleRow(
                title = stringResource(R.string.settings_row_vision_enabled),
                checked = tuning.supportsVision,
                onCheckedChange = { onUpdateTuning(tuning.copy(supportsVision = it)) },
            )
        }
    }
    val thinkingIdx = cursor++
    item(key = "tuning_thinking") {
        SettingsRowFrame(index = thinkingIdx, motion = motion) {
            SettingsToggleRow(
                title = stringResource(R.string.settings_row_default_thinking),
                checked = tuning.supportsThinking,
                onCheckedChange = { onUpdateTuning(tuning.copy(supportsThinking = it)) },
            )
        }
    }
    val effortLabelIdx = cursor++
    item(key = "tuning_effort_label") {
        SettingsRowFrame(index = effortLabelIdx, motion = motion) {
            SettingsGroupLabel(stringResource(R.string.settings_row_reasoning_effort))
        }
    }
    val effortIdx = cursor++
    item(key = "tuning_effort_radios") {
        SettingsRowFrame(index = effortIdx, motion = motion) {
            ReasoningEffortRadioGroup(
                selected = tuning.effort,
                onSelect = { effort -> onUpdateTuning(tuning.copy(effort = effort)) },
            )
        }
    }
    val tempIdx = cursor++
    item(key = "tuning_temp_nav") {
        SettingsRowFrame(index = tempIdx, motion = motion) {
            SettingsNavRow(
                title = stringResource(R.string.settings_row_temperature),
                value = tuning.tempOverride?.let { formatNumber(it, 1) }
                    ?: stringResource(R.string.settings_model_global_badge),
                onClick = { onOpenModelNumber(SettingsKey.TEMPERATURE) },
            )
        }
    }
    val topPIdx = cursor++
    item(key = "tuning_top_p_nav") {
        SettingsRowFrame(index = topPIdx, motion = motion) {
            SettingsNavRow(
                title = stringResource(R.string.settings_row_top_p),
                value = tuning.topPOverride?.let { formatNumber(it, 2) }
                    ?: stringResource(R.string.settings_model_global_badge),
                onClick = { onOpenModelNumber(SettingsKey.TOP_P) },
            )
        }
    }
    val ctxIdx = cursor++
    item(key = "tuning_ctx_window") {
        SettingsRowFrame(index = ctxIdx, motion = motion) {
            ModelNumericConfigRow(
                labelRes = R.string.settings_model_context_window,
                currentValue = activeConfig?.contextWindowTokens,
                onSave = { onSaveNumericField(ModelConfigNumericField.CONTEXT_WINDOW, it) },
            )
        }
    }
    val maxOutIdx = cursor++
    item(key = "tuning_max_output") {
        SettingsRowFrame(index = maxOutIdx, motion = motion) {
            ModelNumericConfigRow(
                labelRes = R.string.settings_model_max_output_override,
                currentValue = activeConfig?.maxOutputTokensOverride,
                onSave = { onSaveNumericField(ModelConfigNumericField.MAX_OUTPUT, it) },
            )
        }
    }
    val budgetIdx = cursor++
    item(key = "tuning_thinking_budget") {
        SettingsRowFrame(index = budgetIdx, motion = motion) {
            ModelNumericConfigRow(
                labelRes = R.string.settings_model_thinking_budget,
                currentValue = activeConfig?.thinkingBudgetTokens,
                onSave = { onSaveNumericField(ModelConfigNumericField.THINKING_BUDGET, it) },
            )
        }
    }
    if (canRemoveModel) {
        val removeIdx = cursor
        item(key = "tuning_remove_model") {
            SettingsRowFrame(index = removeIdx, motion = motion) {
                Button(
                    onClick = onRequestRemoveModel,
                    colors = dangerButtonColors(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                    label = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_delete_24),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.settings_model_remove_config),
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun ModelNumericConfigRow(
    labelRes: Int,
    currentValue: Int?,
    onSave: (Int?) -> Unit,
) {
    val focusManager = LocalFocusManager.current
    val animationsEnabled = LocalAnimationsEnabled.current
    var expanded by remember(labelRes) { mutableStateOf(false) }
    var draft by remember(labelRes, currentValue) { mutableStateOf(currentValue?.toString().orEmpty()) }
    var invalid by remember(labelRes) { mutableStateOf(false) }
    val unsetLabel = stringResource(R.string.settings_model_field_unset)
    val valueText = currentValue?.toString() ?: unsetLabel

    Card(
        onClick = { expanded = !expanded },
        shape = if (expanded) RoundedCornerShape(18.dp) else RoundedCornerShape(percent = 50),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        contentPadding = SettingsLayout.RowContentPadding,
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize(animationSpec = if (animationsEnabled) spring() else snap()),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(labelRes),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = valueText,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (currentValue != null) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                )
            }
            if (expanded) {
                M3ESettingsTextField(
                    value = draft,
                    onValueChange = {
                        draft = it
                        invalid = false
                    },
                    placeholder = stringResource(R.string.settings_model_field_hint_tokens),
                    isError = invalid,
                    keyboardOptions = KeyboardOptions(
                        imeAction = ImeAction.Done,
                        keyboardType = KeyboardType.Number,
                    ),
                    keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                )
                if (invalid) {
                    Text(
                        text = stringResource(R.string.settings_model_field_invalid_number),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    FilledTonalButton(
                        onClick = {
                            focusManager.clearFocus()
                            draft = ""
                            invalid = false
                            expanded = false
                            onSave(null)
                        },
                        modifier = Modifier.weight(1f).heightIn(min = SettingsLayout.RowMinHeight),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                        label = {
                            Text(
                                text = stringResource(R.string.settings_model_reset_field),
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        },
                    )
                    Button(
                        onClick = {
                            focusManager.clearFocus()
                            val trimmed = draft.trim()
                            if (trimmed.isEmpty()) {
                                invalid = false
                                expanded = false
                                onSave(null)
                            } else {
                                val parsed = trimmed.toIntOrNull()
                                if (parsed == null || parsed <= 0) {
                                    invalid = true
                                } else {
                                    invalid = false
                                    expanded = false
                                    onSave(parsed)
                                }
                            }
                        },
                        modifier = Modifier.weight(1f).heightIn(min = SettingsLayout.RowMinHeight),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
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
        }
    }
}

/** 单模型能力与采样参数调校页（复用共享 [modelTuningSection]）。 */
@Composable
internal fun M3EModelTuningPage(
    item: SettingItem,
    control: SettingControl.ModelTuning,
    onSaveTuning: (SettingControl.ModelTuning) -> Unit,
    onOpenNumber: (SettingsKey) -> Unit = {},
    onBack: () -> Unit,
    onOpenModelNumber: (SettingsKey) -> Unit = onOpenNumber,
) {
    val context = LocalContext.current
    val prefs = remember(context) { AgentPreferences(context) }
    val state = rememberTransformingLazyColumnState()
    var tuning by remember(control.modelId, control) { mutableStateOf(control) }
    var configRev by remember(item.key) { mutableIntStateOf(0) }
    var confirmRemoveModel by remember(item.key, tuning.modelId) { mutableStateOf(false) }

    val baseUrl = remember(configRev, tuning.modelId) { prefs.baseUrl }
    val configBook = remember(configRev, tuning.modelId) { ModelConfigCodec.decode(prefs.modelConfigsJson) }
    val activeConfig = configBook.findById(tuning.modelId)
    val canRemoveModel = activeConfig != null ||
        ModelCatalog.BUILT_IN_MODEL_IDS.none { it.equals(tuning.modelId, ignoreCase = true) }

    fun update(next: SettingControl.ModelTuning) {
        tuning = next
        onSaveTuning(next)
        configRev++
    }

    SettingsScreenScaffold(
        state = state,
        onBack = onBack,
        rowSpacing = SettingsLayout.DetailRowSpacing,
    ) { motion ->
        item(key = "header") {
            M3EDetailHeader(item = item, onBack = onBack)
        }
        item(key = "model_badge") {
            SettingsRowFrame(index = 1, motion = motion) {
                SettingsInfoRow(
                    title = stringResource(R.string.ui_drawer_current_model),
                    value = tuning.modelId.ifBlank { stringResource(R.string.settings_value_empty) },
                    leading = { BrandMarkIcon(baseUrl, tuning.modelId, size = 20.dp) },
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    valueColor = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
        }
        modelTuningSection(
            startIndex = 2,
            motion = motion,
            tuning = tuning,
            activeConfig = activeConfig,
            canRemoveModel = canRemoveModel,
            sectionLabelRes = null,
            onUpdateTuning = ::update,
            onOpenModelNumber = onOpenModelNumber,
            onSaveNumericField = { field, value ->
                updateModelNumericField(prefs, tuning.modelId, field, value)
                configRev++
                context.vibrateConfirm()
            },
            onRequestRemoveModel = { confirmRemoveModel = true },
        )
    }

    AlertDialog(
        visible = confirmRemoveModel,
        onDismissRequest = { confirmRemoveModel = false },
        title = {
            Text(
                text = stringResource(R.string.settings_model_remove_title),
                textAlign = TextAlign.Center,
            )
        },
        text = {
            Text(
                text = stringResource(R.string.settings_model_remove_message, tuning.modelId),
                textAlign = TextAlign.Center,
            )
        },
        confirmButton = {
            AlertDialogDefaults.ConfirmButton(
                onClick = {
                    confirmRemoveModel = false
                    context.vibrateConfirm()
                    removeModelEntry(prefs, tuning.modelId) { fallback ->
                        prefs.modelName = fallback
                    }
                    onBack()
                },
            )
        },
        dismissButton = {
            AlertDialogDefaults.DismissButton(onClick = { confirmRemoveModel = false })
        },
    )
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
    val context = LocalContext.current
    val prefs = remember(context) { AgentPreferences(context) }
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
            M3EDetailHeader(item = item, onBack = onBack)
        }
        item(key = "trigger") {
            SettingsRowFrame(index = 1, motion = motion) {
                Button(
                    onClick = {
                        if (!running) {
                            context.vibrateConfirm()
                            running = true
                            scope.launch {
                                outcome = onFetchModels()
                                running = false
                            }
                        }
                    },
                    enabled = item.enabled && !running,
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                    label = {
                        InlineIconLabel(
                            iconRes = R.drawable.ic_m3_refresh_24,
                            label = if (running) {
                                stringResource(R.string.settings_model_fetching)
                            } else {
                                stringResource(R.string.settings_action_run)
                            },
                            maxLines = 1,
                        )
                    },
                )
            }
        }
        when (val result = outcome) {
            is ModelFetchOutcome.Success -> {
                item(key = "fetch_summary") {
                    SettingsRowFrame(index = 2, motion = motion) {
                        M3EModelFetchSuccessSummary(result)
                    }
                }
                itemsIndexed(result.modelIds.take(16), key = { _, id -> "fetched_$id" }) { idx, modelId ->
                    SettingsRowFrame(index = 3 + idx, motion = motion) {
                        SettingsOptionRow(
                            text = modelId,
                            selected = false,
                            leading = { BrandMarkIcon(prefs.baseUrl, modelId, size = 18.dp) },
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

/** 成功回执使用与详情页一致的信息胶囊，避免把英文状态文本裸贴在列表中。 */
@Composable
private fun M3EModelFetchSuccessSummary(result: ModelFetchOutcome.Success) {
    SettingsInfoRow(
        title = stringResource(R.string.settings_row_fetch_models),
        value = stringResource(
            R.string.settings_model_fetch_summary,
            result.modelIds.size,
            result.latencyMs,
        ),
        valueColor = MaterialTheme.colorScheme.primary,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    )
}

private const val DIAG_PREVIEW_LIMIT = 40

/** 诊断包导出页：展示缓冲条数、可展开最近脱敏日志预览与清空缓冲按钮。 */
@Composable
internal fun M3EDiagExportPage(
    item: SettingItem,
    onExport: () -> String,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val state = rememberTransformingLazyColumnState()
    val animationsEnabled = LocalAnimationsEnabled.current
    var exportedPath by remember(item.key) { mutableStateOf("") }
    var failed by remember(item.key) { mutableStateOf(false) }
    var logLines by remember(item.key) { mutableStateOf(DiagnosticLogBuffer.recentLines(DIAG_PREVIEW_LIMIT)) }
    var showLogs by remember(item.key) { mutableStateOf(false) }
    val summaryText = item.summaryRes?.let { stringResource(it) }

    SettingsScreenScaffold(
        state = state,
        onBack = onBack,
        centered = true,
        rowSpacing = SettingsLayout.DetailRowSpacing,
    ) { motion ->
        item(key = "header") {
            M3EDetailHeader(item = item, onBack = onBack)
        }
        item(key = "buffer_count") {
            SettingsRowFrame(index = 1, motion = motion) {
                SettingsInfoRow(
                    title = stringResource(R.string.settings_diag_buffer_count),
                    value = stringResource(R.string.settings_diag_buffer_lines, logLines.size),
                    leading = {
                        Icon(
                            painter = painterResource(R.drawable.ic_m3_history_24),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    valueColor = MaterialTheme.colorScheme.primary,
                )
            }
        }
        item(key = "trigger") {
            SettingsRowFrame(index = 2, motion = motion) {
                Button(
                    onClick = {
                        val path = onExport()
                        exportedPath = path
                        failed = path.isEmpty()
                        logLines = DiagnosticLogBuffer.recentLines(DIAG_PREVIEW_LIMIT)
                        if (failed) context.vibrateTick() else context.vibrateConfirm()
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                    label = {
                        InlineIconLabel(
                            iconRes = R.drawable.ic_m3_export_24,
                            label = stringResource(
                                if (failed) R.string.settings_diag_export_failed else R.string.settings_diag_export_btn,
                            ),
                            maxLines = 1,
                        )
                    },
                )
            }
        }
        if (exportedPath.isNotEmpty()) {
            item(key = "exported_path") {
                SettingsRowFrame(index = 3, motion = motion) {
                    SettingsInfoRow(
                        title = stringResource(R.string.settings_diag_export_written),
                        value = exportedPath.substringAfterLast('/'),
                    )
                }
            }
        } else if (summaryText != null) {
            item(key = "status_hint") {
                SettingsRowFrame(index = 3, motion = motion) {
                    Text(
                        text = summaryText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        item(key = "preview_toggle") {
            SettingsRowFrame(index = 4, motion = motion) {
                FilledTonalButton(
                    onClick = {
                        logLines = DiagnosticLogBuffer.recentLines(DIAG_PREVIEW_LIMIT)
                        showLogs = !showLogs
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                    label = {
                        InlineIconLabel(
                            iconRes = R.drawable.ic_m3_visibility_24,
                            label = stringResource(
                                if (showLogs) R.string.settings_diag_preview_hide else R.string.settings_diag_preview_show,
                            ),
                            maxLines = 1,
                        )
                    },
                )
            }
        }
        if (showLogs) {
            item(key = "preview_body") {
                SettingsRowFrame(index = 5, motion = motion) {
                    Card(
                        shape = MaterialTheme.shapes.large,
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .animateContentSize(animationSpec = if (animationsEnabled) spring() else snap()),
                    ) {
                        if (logLines.isEmpty()) {
                            Text(
                                text = stringResource(R.string.settings_diag_buffer_empty),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            Text(
                                text = logLines.joinToString("\n"),
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
        if (logLines.isNotEmpty()) {
            item(key = "clear_logs") {
                SettingsRowFrame(index = 6, motion = motion) {
                    FilledTonalButton(
                        onClick = {
                            context.vibrateConfirm()
                            DiagnosticLogBuffer.clear()
                            logLines = emptyList()
                            showLogs = false
                        },
                        colors = dangerButtonColors(),
                        modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                        label = {
                            InlineIconLabel(
                                iconRes = R.drawable.ic_delete_24,
                                label = stringResource(R.string.settings_diag_buffer_clear),
                                maxLines = 1,
                            )
                        },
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
            M3EDetailHeader(item = item, onBack = onBack)
        }
        item(key = "trigger") {
            SettingsRowFrame(index = 1, motion = motion) {
                Button(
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
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                    label = {
                        InlineIconLabel(
                            iconRes = R.drawable.ic_m3_network_24,
                            label = if (running) {
                                stringResource(R.string.settings_net_diag_running)
                            } else {
                                stringResource(R.string.settings_action_run)
                            },
                            maxLines = 1,
                        )
                    },
                )
            }
        }
        val body = reportText.ifBlank { summaryText.orEmpty() }
        if (body.isNotBlank()) {
            item(key = "net_diag_result") {
                SettingsRowFrame(index = 2, motion = motion) {
                    M3ENetDiagResult(body)
                }
            }
        }
    }
}

internal const val M3E_NET_DIAG_REPORT_TAG = "m3e-net-diagnostic-report"
internal const val M3E_NET_DIAG_TOGGLE_TAG = "m3e-net-diagnostic-toggle"

/** 紧凑摘要保留在首屏，长报告在同一张柔和容器内展开并参与外层列表滚动。 */
@Composable
internal fun M3ENetDiagResult(reportText: String) {
    if (reportText.isBlank()) return
    var expanded by remember(reportText) { mutableStateOf(false) }
    var hasOverflow by remember(reportText) { mutableStateOf(false) }
    val animationsEnabled = LocalAnimationsEnabled.current
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize(
                animationSpec = if (animationsEnabled) spring() else snap(),
            ),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = reportText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = if (expanded) Int.MAX_VALUE else 6,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().testTag(M3E_NET_DIAG_REPORT_TAG),
                onTextLayout = { result ->
                    if (!expanded && result.hasVisualOverflow && !hasOverflow) hasOverflow = true
                },
            )
            AnimatedVisibility(
                visible = hasOverflow,
                enter = if (animationsEnabled) androidx.compose.animation.expandVertically() else androidx.compose.animation.EnterTransition.None,
                exit = if (animationsEnabled) androidx.compose.animation.shrinkVertically() else androidx.compose.animation.ExitTransition.None,
            ) {
                FilledTonalButton(
                    onClick = { expanded = !expanded },
                    modifier = Modifier.heightIn(min = SettingsLayout.RowMinHeight).testTag(M3E_NET_DIAG_TOGGLE_TAG),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = stringResource(
                            if (expanded) R.string.settings_net_diag_collapse else R.string.settings_net_diag_expand,
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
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
internal const val M3E_MEMORY_DELETE_ACTION_TAG = "m3e-memory-delete-action"

@Composable
internal fun M3EMemoryDeleteAction(onClick: () -> Unit) {
    FilledTonalIconButton(
        onClick = onClick,
        modifier = Modifier
            .size(Wear.Size.Touch)
            .testTag(M3E_MEMORY_DELETE_ACTION_TAG),
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_delete_24),
            contentDescription = stringResource(R.string.settings_memory_delete),
            modifier = Modifier.size(18.dp),
        )
    }
}

internal const val M3E_MEMORY_ENTRY_TEXT_TAG = "m3e-memory-entry-text"
internal const val M3E_MEMORY_ENTRY_EXPAND_TAG = "m3e-memory-entry-expand"
internal const val M3E_MEMORY_ENTRY_EDIT_TAG = "m3e-memory-entry-edit"
internal const val M3E_MEMORY_ENTRY_EDIT_FIELD_TAG = "m3e-memory-entry-edit-field"
internal const val M3E_MEMORY_ENTRY_SAVE_TAG = "m3e-memory-entry-save"
internal const val M3E_MEMORY_ENTRY_CANCEL_TAG = "m3e-memory-entry-cancel"
internal const val M3E_MEMORY_ENTRY_SAVE_FAILED_TAG = "m3e-memory-entry-save-failed"

/** 长记忆默认保持紧凑，按需在同一柔和容器内展开，由外层圆屏列表负责滚动全文。 */
@Composable
internal fun M3EMemoryEntryCard(
    entry: MemoryEntry,
    onUpdate: ((id: String, content: String) -> Boolean)? = null,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    var expanded by remember(entry.id, entry.content) { mutableStateOf(false) }
    var hasOverflow by remember(entry.id, entry.content) { mutableStateOf(false) }
    var editing by remember(entry.id, entry.content) { mutableStateOf(false) }
    var draft by remember(entry.id, entry.content) { mutableStateOf(entry.content) }
    var saveFailed by remember(entry.id, entry.content) { mutableStateOf(false) }
    fun saveEdit() {
        focusManager.clearFocus()
        val saved = if (onUpdate != null) {
            onUpdate(entry.id, draft.trim())
        } else {
            MemoryEntryEditor.from(context).update(entry.id, draft.trim())
        }
        if (saved) editing = false else saveFailed = true
    }
    val animationsEnabled = LocalAnimationsEnabled.current
    val expandLabel = stringResource(R.string.settings_memory_entry_expand)
    val collapseLabel = stringResource(R.string.settings_memory_entry_collapse)
    val expandedState = stringResource(R.string.settings_memory_entry_expanded_state)
    val collapsedState = stringResource(R.string.settings_memory_entry_collapsed_state)

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        contentPadding = SettingsLayout.RowContentPadding,
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize(animationSpec = if (animationsEnabled) spring() else snap()),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (entry.category.isNotBlank()) {
                Text(entry.category, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            }
            if (editing) {
                M3ESettingsTextField(
                    value = draft,
                    maxLines = 3,
                    onValueChange = {
                        draft = it
                        saveFailed = false
                    },
                    placeholder = "",
                    isError = saveFailed,
                    textAlign = TextAlign.Start,
                    keyboardActions = KeyboardActions(onDone = { saveEdit() }),
                    paddingValues = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    shape = RoundedCornerShape(14.dp),
                    fieldModifier = Modifier.testTag(M3E_MEMORY_ENTRY_EDIT_FIELD_TAG),
                )
                if (saveFailed) {
                    Text(
                        text = stringResource(R.string.settings_memory_save_failed),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.fillMaxWidth().testTag(M3E_MEMORY_ENTRY_SAVE_FAILED_TAG),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FilledTonalButton(
                        onClick = {
                            draft = entry.content
                            saveFailed = false
                            editing = false
                            focusManager.clearFocus()
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        modifier = Modifier.weight(1f).heightIn(min = SettingsLayout.RowMinHeight).testTag(M3E_MEMORY_ENTRY_CANCEL_TAG),
                    ) {
                        Text(
                            text = stringResource(R.string.settings_memory_cancel),
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Button(
                        onClick = { saveEdit() },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        modifier = Modifier.weight(1f).heightIn(min = SettingsLayout.RowMinHeight).testTag(M3E_MEMORY_ENTRY_SAVE_TAG),
                    ) {
                        Text(
                            text = stringResource(R.string.settings_memory_save),
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            } else {
                Text(
                    text = entry.content,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = if (expanded) Int.MAX_VALUE else 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().testTag(M3E_MEMORY_ENTRY_TEXT_TAG),
                    onTextLayout = { result ->
                        if (!expanded && result.hasVisualOverflow && !hasOverflow) hasOverflow = true
                    },
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AnimatedVisibility(
                        visible = hasOverflow,
                        modifier = Modifier.weight(1f, fill = false),
                        enter = if (animationsEnabled) androidx.compose.animation.expandVertically() else androidx.compose.animation.EnterTransition.None,
                        exit = if (animationsEnabled) androidx.compose.animation.shrinkVertically() else androidx.compose.animation.ExitTransition.None,
                    ) {
                        FilledTonalButton(
                            onClick = { expanded = !expanded },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier
                                .heightIn(min = SettingsLayout.RowMinHeight)
                                .testTag(M3E_MEMORY_ENTRY_EXPAND_TAG)
                                .semantics {
                                    this.selected = expanded
                                    stateDescription = if (expanded) expandedState else collapsedState
                                },
                        ) {
                            Text(
                                text = if (expanded) collapseLabel else expandLabel,
                                style = MaterialTheme.typography.labelSmall,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    FilledTonalButton(
                        onClick = { editing = true; saveFailed = false },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        modifier = Modifier.heightIn(min = SettingsLayout.RowMinHeight).testTag(M3E_MEMORY_ENTRY_EDIT_TAG),
                    ) {
                        Text(
                            text = stringResource(R.string.settings_memory_edit),
                            style = MaterialTheme.typography.labelSmall,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                        )
                    }
                    M3EMemoryDeleteAction(onClick = onDelete)
                }
            }
        }
    }
}

@Composable
internal fun M3EMemoryListPage(
    item: SettingItem,
    initialEntries: List<MemoryEntry>,
    onLoadEntries: () -> List<MemoryEntry>,
    onAddEntry: (String) -> MemoryEntry?,
    onDeleteEntry: (String) -> Boolean,
    onClearOnlyMemory: () -> Unit,
    onBack: () -> Unit,
    onUpdateEntry: ((id: String, content: String) -> Boolean)? = null,
) {
    val context = LocalContext.current
    val state = rememberTransformingLazyColumnState()
    val focusManager = LocalFocusManager.current
    var entries by remember(item.key) { mutableStateOf(initialEntries) }
    var draft by remember(item.key) { mutableStateOf("") }
    var feedback by remember(item.key) { mutableStateOf<String?>(null) }
    var pendingDeleteEntry by remember(item.key) { mutableStateOf<MemoryEntry?>(null) }
    var showClearDialog by remember(item.key) { mutableStateOf(false) }
    val emptyErrorText = stringResource(R.string.settings_text_error_empty)
    val dupOrFullText = stringResource(R.string.settings_memory_duplicate_or_full)
    val zh = LocalConfiguration.current.locales[0].language == "zh"
    val maxLength = remember(context) { AgentPreferences(context).memoryMaxFactLength }
    var review by remember { mutableStateOf(false) }
    var tools by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var category by remember { mutableStateOf<String?>(null) }
    var order by remember { mutableStateOf(MemoryOrder.ORIGINAL) }
    val groups = remember(entries) { listOf<String?>(null) + entries.map { it.category }.distinct() }
    val selected = category?.takeIf { it in groups }
    val visible = remember(entries, query, selected, order) { entries.selectMemories(query, selected, order) }
    val filtering = query.isNotBlank() || selected != null
    val issue = remember(draft, entries, maxLength, zh) {
        if (draft.isBlank()) null else when (entries.checkMemoryDraft(draft, maxLength)) {
            MemoryFactBook.Status.DUPLICATE -> if (zh) "已记住相同内容" else "Already saved"
            MemoryFactBook.Status.FULL -> if (zh) "记忆已满，请先移除旧条目" else "Full. Remove an old memory."
            MemoryFactBook.Status.INVALID -> if (zh) "单条最多 $maxLength 字" else "Limit $maxLength characters"
            else -> null
        }
    }
    if (review) {
        MemoryCandidatePage(zh) {
            review = false
            entries = onLoadEntries()
        }
        return
    }

    fun submitNew() {
        if (issue != null) return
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
            M3EDetailHeader(item = item, onBack = onBack)
        }
        item(key = "memory_tools") {
            SettingsRowFrame(index = 1, motion = motion) {
                val atCap = entries.size >= AgentPreferences.MAX_MEMORY_FACTS
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    FilledTonalButton(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { tools = !tools },
                        label = {
                            InlineIconLabel(
                                iconRes = R.drawable.ic_drawer_search,
                                label = if (tools) {
                                    if (zh) "查看结果 · ${visible.size}" else "Results · ${visible.size}"
                                } else if (zh) "查找与管理" else "Find & manage",
                            )
                        },
                        secondaryLabel = {
                            val count = "${entries.size} / ${AgentPreferences.MAX_MEMORY_FACTS}"
                            Text(
                                text = if (zh) "已用 $count 条" else "$count saved",
                                modifier = Modifier.fillMaxWidth(),
                                textAlign = TextAlign.Center,
                            )
                        },
                    )
                    QuotaProgressBar(
                        used = entries.size.toLong(),
                        total = AgentPreferences.MAX_MEMORY_FACTS.toLong(),
                        fillColor = if (atCap) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
        if (tools) {
            item(key = "memory_query") {
                M3ESettingsTextField(
                    value = query, onValueChange = { query = it },
                    placeholder = if (zh) "正文或分类" else "Text or category",
                )
            }
            item(key = "memory_category") {
                val label = when (selected) {
                    null -> if (zh) "全部分类" else "All categories"
                    "" -> if (zh) "未分类" else "Uncategorized"
                    else -> selected
                }
                FilledTonalButton(
                    modifier = Modifier.fillMaxWidth(),
                    enabled = groups.size > 1,
                    onClick = { category = groups[(groups.indexOf(selected) + 1) % groups.size] },
                    label = { InlineIconLabel(iconRes = R.drawable.ic_m3_filter_24, label = label) },
                )
            }
            item(key = "memory_order") {
                FilledTonalButton(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { order = MemoryOrder.entries[(order.ordinal + 1) % MemoryOrder.entries.size] },
                    label = {
                        InlineIconLabel(
                            iconRes = R.drawable.ic_m3_sort_24,
                            label = if (zh) "排序 · ${order.zh}" else "Sort · ${order.en}",
                        )
                    },
                )
            }
            item(key = "memory_candidates") {
                Button(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { focusManager.clearFocus(); review = true },
                    label = {
                        InlineIconLabel(
                            iconRes = R.drawable.ic_m3_history_24,
                            label = if (zh) "候选记忆" else "Pending memories",
                        )
                    },
                )
            }
        }
        if (filtering || order != MemoryOrder.ORIGINAL) {
            item(key = "memory_reset") {
                FilledTonalButton(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { query = ""; category = null; order = MemoryOrder.ORIGINAL },
                    label = {
                        InlineIconLabel(
                            iconRes = R.drawable.ic_close_24,
                            label = if (zh) "重置筛选与排序" else "Reset view",
                        )
                    },
                )
            }
        }
        if (!filtering && !tools) {
            item(key = "add_field") {
                SettingsRowFrame(index = 1, motion = motion) {
                    M3ESettingsTextField(
                        value = draft,
                        onValueChange = {
                            draft = it
                            feedback = null
                        },
                        placeholder = stringResource(R.string.settings_text_placeholder),
                        isError = feedback != null || issue != null,
                        keyboardActions = KeyboardActions(onDone = {
                            focusManager.clearFocus()
                            submitNew()
                        }),
                    )
                }
            }
            item(key = "add_save") {
                SettingsRowFrame(index = 2, motion = motion) {
                    Button(
                        enabled = issue == null,
                        onClick = {
                            focusManager.clearFocus()
                            submitNew()
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                        label = {
                            InlineIconLabel(
                                iconRes = R.drawable.ic_drawer_add,
                                label = stringResource(R.string.settings_memory_add),
                            )
                        },
                    )
                }
            }
            if (feedback != null || issue != null) {
                item(key = "mem_feedback") {
                    SettingsRowFrame(index = 3, motion = motion) {
                        Text(
                            text = issue ?: feedback.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
        if (visible.isEmpty()) {
            item(key = "mem_empty") {
                SettingsRowFrame(index = 4, motion = motion) {
                    Text(
                        text = if (filtering) {
                            if (zh) "未找到匹配记忆" else "No matches"
                        } else stringResource(R.string.settings_value_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    )
                }
            }
        } else {
            itemsIndexed(visible, key = { _, entry -> "mem_${entry.id}" }) { idx, entry ->
                SettingsRowFrame(index = 4 + idx, motion = motion) {
                    M3EMemoryEntryCard(
                        entry = entry,
                        onUpdate = { id, content ->
                            val saved = if (onUpdateEntry != null) {
                                onUpdateEntry(id, content)
                            } else {
                                MemoryEntryEditor.from(context).update(id, content)
                            }
                            if (saved) {
                                if (onUpdateEntry == null) context.vibrateConfirm()
                                entries = onLoadEntries()
                            }
                            saved
                        },
                        onDelete = { pendingDeleteEntry = entry },
                    )
                }
            }
            if (!filtering && !tools) item(key = "mem_clear_all") {
                SettingsRowFrame(index = 4 + entries.size, motion = motion) {
                    FilledTonalButton(
                        onClick = { showClearDialog = true },
                        colors = dangerButtonColors(),
                        modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                        label = {
                            InlineIconLabel(
                                iconRes = R.drawable.ic_delete_24,
                                label = stringResource(R.string.settings_memory_clear),
                                maxLines = 1,
                            )
                        },
                    )
                }
            }
        }
    }

    val deleteTarget = pendingDeleteEntry
    AlertDialog(
        visible = deleteTarget != null,
        onDismissRequest = { pendingDeleteEntry = null },
        title = {
            Text(
                text = stringResource(R.string.settings_memory_delete_title),
                textAlign = TextAlign.Center,
            )
        },
        text = {
            if (deleteTarget != null) {
                Text(
                    text = deleteTarget.content,
                    textAlign = TextAlign.Center,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        confirmButton = {
            AlertDialogDefaults.ConfirmButton(
                onClick = {
                    val removeId = deleteTarget?.id
                    pendingDeleteEntry = null
                    if (removeId != null && onDeleteEntry(removeId)) {
                        context.vibrateConfirm()
                        entries = onLoadEntries()
                    }
                },
            )
        },
        dismissButton = {
            AlertDialogDefaults.DismissButton(onClick = { pendingDeleteEntry = null })
        },
    )

    AlertDialog(
        visible = showClearDialog,
        onDismissRequest = { showClearDialog = false },
        title = {
            Text(
                text = stringResource(R.string.settings_memory_clear_title),
                textAlign = TextAlign.Center,
            )
        },
        text = {
            Text(
                text = stringResource(R.string.settings_memory_clear_message),
                textAlign = TextAlign.Center,
            )
        },
        confirmButton = {
            AlertDialogDefaults.ConfirmButton(
                onClick = {
                    showClearDialog = false
                    context.vibrateConfirm()
                    onClearOnlyMemory()
                    entries = onLoadEntries()
                },
            )
        },
        dismissButton = {
            AlertDialogDefaults.DismissButton(onClick = { showClearDialog = false })
        },
    )
}

private const val FlashDurationMs = 1_400L

internal fun sliderSteps(control: SettingControl.Number): Int =
    (control.intervals - 1).coerceIn(0, 64)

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
        val raw = min + (x / width).coerceIn(0f, 1f) * span
        return if (continuous || step <= 0f) {
            (raw * 100f).roundToInt().div(100f).coerceIn(min, max)
        } else {
            (min + ((raw - min) / step).roundToInt() * step).coerceIn(min, max)
        }
    }

    Box(
        modifier = modifier
            .heightIn(min = 36.dp)
            .clip(RoundedCornerShape(percent = 50))
            .background(trackBg)
            .pointerInput(enabled, min, max, step, continuous) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    var current = valueForX(down.position.x, size.width.toFloat())
                    latestOnChange(current)
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        change.consume()
                        if (!change.pressed) {
                            latestOnFinished(current)
                            break
                        }
                        val next = valueForX(change.position.x, size.width.toFloat())
                        if (next != current) {
                            current = next
                            latestOnChange(next)
                        }
                    }
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Canvas(modifier = Modifier.fillMaxWidth().heightIn(min = 36.dp)) {
            val trackHeight = size.height
            val pad = trackHeight * 0.16f
            val innerHeight = trackHeight - pad * 2f
            val usableWidth = (size.width - pad * 2f).coerceAtLeast(1f)
            val fillWidth = (usableWidth * fraction).coerceAtLeast(innerHeight)
            drawRoundRect(
                color = trackFill,
                topLeft = androidx.compose.ui.geometry.Offset(pad, pad),
                size = androidx.compose.ui.geometry.Size(fillWidth.coerceAtMost(usableWidth), innerHeight),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(innerHeight / 2f, innerHeight / 2f),
            )
            val thumbCenterX = (pad + innerHeight / 2f + (usableWidth - innerHeight) * fraction)
                .coerceIn(pad + innerHeight / 2f, size.width - pad - innerHeight / 2f)
            drawCircle(
                color = thumbColor,
                radius = innerHeight * 0.30f,
                center = androidx.compose.ui.geometry.Offset(thumbCenterX, size.height / 2f),
            )
        }
    }
}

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
    is SettingControl.Action -> actionValueText(control)
    is SettingControl.MemoryList -> stringResource(R.string.settings_section_items, control.count)
}

@Composable
internal fun actionValueText(control: SettingControl.Action): String = control.statusLabel.ifBlank {
    when (control.actionId) {
        ACTION_LOCAL_TASK_DETAILS, ACTION_CURRENT_CAPABILITIES, ACTION_OWNER_ARTIFACTS,
        ACTION_REMINDERS, ACTION_MODEL_REVIEW, ACTION_EXTENSIONS, ACTION_LOCAL_PTY,
        ACTION_ABOUT -> stringResource(R.string.settings_action_view_details)
        else -> stringResource(R.string.settings_action_run)
    }
}

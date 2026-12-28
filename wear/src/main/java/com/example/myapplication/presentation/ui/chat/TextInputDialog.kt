package com.example.myapplication.presentation.ui.chat

import android.content.ActivityNotFoundException
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Color as AndroidColor
import android.graphics.Paint as AndroidPaint
import android.graphics.Path as AndroidPath
import android.util.Base64
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.LocalContentColor
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.OutlinedButton
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.ScrollIndicator
import androidx.wear.compose.material3.Text
import com.example.myapplication.R
import com.example.myapplication.presentation.isShortcutRequest
import com.example.myapplication.presentation.TextInputState
import com.example.myapplication.presentation.ui.M3eMotionRole
import com.example.myapplication.presentation.ui.M3eMotionRouting
import com.example.myapplication.presentation.ui.MinimalistKeyboardIcon
import com.example.myapplication.presentation.ui.metrics.rememberScreenMetrics
import com.example.myapplication.presentation.ui.settings.LocalAnimationsEnabled
import com.example.myapplication.presentation.ui.theme.Wear
import com.example.myapplication.presentation.ui.theme.dangerContainerColor
import com.example.myapplication.presentation.ui.theme.dangerContentColor
import com.example.myapplication.presentation.ui.theme.WearMaterialTheme
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** 形变状态机：宿主在 ChatScreen 无条件组合，由 visible 门控进出。 */
private enum class MorphPhase { Hidden, Opening, Open, Closing }

/**
 * 自定义文本输入弹窗（M3E 卡片语言 + 左翼 container transform，避让输入法）。
 *
 * 调用方**无条件组合**并传 [visible]（内部门控 Hidden/Opening/Open/Closing）：
 * 进入时内容从 [WingContainerTransformMath.wingStartRectDp] 弹开成卡片，
 * 退出时按同一条时间线收回。退出动画期间输入框继续显示快照文本 ——
 * Submit 会立刻清空 draft.text，不能让快照跟着变白。
 *
 * 卡片 rect 取自 [WingDialogCardMetrics] 的官方比例（屏宽 5.2% / 屏高 10% 边距）：
 * 官方 1.7.1 的 Dialog 是全屏独立窗口、装不下自绘形变宿主，尺寸语义退而取官方默认
 * 比例 —— 旧的内容自包裹尺寸（≈208×124dp @240 屏）在这里是抱怨点，必须保持官方比例的
 * 215×192dp。输入法弹出时 size() 被父约束收压，内容随 [androidx.compose.foundation.layout.Column]
 * 的 weight 自动收缩，按钮永远在卡内。
 *
 * 常规内容只有三样东西：输入框、取消、发送。
 */
@Composable
internal fun TextInputDialog(
    visible: Boolean,
    draft: TextInputState,
    onChange: (String) -> Unit,
    onCancel: () -> Unit,
    onSubmit: () -> Unit,
    visionEnabled: Boolean = false,
    onPickImage: () -> Unit = {},
    onRemoveImage: (Int) -> Unit = {},
    suppressClosingMorph: Boolean = false,
    modifier: Modifier = Modifier,
    /** 形变相位回调：(steadyOpen, morphActive) 供 ChatScreen 衔接底栏与左翼显隐，避免开合闪跳。 */
    onMorphPhaseChanged: (Boolean, Boolean) -> Unit = { _, _ -> },
    /**
     * 语音入口：唯一保留的显式起麦方式之一（另一处是底栏主键按住说话）。
     *
     * 传 null 表示调用方没有接入语音链路，按钮整块不出现；
     * 亮屏 / 锁屏 / 摇腕 / 常驻监听等自动唤起路径已因续航问题整体删除，这里不存在任何自动触发。
     */
    onVoiceInput: (() -> Unit)? = null,
    originalChatRequired: Boolean = false
) {
    val animationsEnabled = LocalAnimationsEnabled.current
    var phase by remember { mutableStateOf(MorphPhase.Hidden) }
    // 退出动画期的文本快照：Submit 路径会清空状态，收起途中不能再让输入框闪成空白
    var closingTextSnapshot by remember { mutableStateOf("") }

    // 双通道进度：位移吃 ElasticDisplacement（expressive 空间档，允许过冲），
    // 尺寸吃 DimensionalScale（scaleSafe 1.0/500，必不过冲 —— WearTokens.kt:104 硬约束）
    val positionProgress = remember { Animatable(0f) }
    val sizeProgress = remember { Animatable(0f) }

    LaunchedEffect(visible, animationsEnabled, suppressClosingMorph) {
        when {
            visible -> {
                if (phase != MorphPhase.Open) {
                    closingTextSnapshot = ""
                    phase = MorphPhase.Opening
                    onMorphPhaseChanged(false, true)
                    runMorphTo(positionProgress, sizeProgress, 1f, animationsEnabled)
                    phase = MorphPhase.Open
                    onMorphPhaseChanged(true, false)
                }
            }

            phase != MorphPhase.Hidden -> {
                if (suppressClosingMorph) {
                    positionProgress.snapTo(0f)
                    sizeProgress.snapTo(0f)
                    phase = MorphPhase.Hidden
                    onMorphPhaseChanged(false, false)
                    return@LaunchedEffect
                }
                if (phase != MorphPhase.Closing) closingTextSnapshot = draft.text
                phase = MorphPhase.Closing
                onMorphPhaseChanged(false, true)
                runMorphTo(positionProgress, sizeProgress, 0f, animationsEnabled)
                phase = MorphPhase.Hidden
                onMorphPhaseChanged(false, false)
            }
        }
    }

    if (phase == MorphPhase.Hidden && !visible) {
        // 宿主仍无条件组合，但完全隐藏时零像素出场
        return
    }

    val isClosing = phase == MorphPhase.Closing || (!visible && phase != MorphPhase.Hidden)
    // 返回键只关弹窗，绝不退 Activity；收起途中仍拦住返回：防双触发，也不把 Back 透传出去
    BackHandler(enabled = visible || isClosing) {
        if (!isClosing) {
            closingTextSnapshot = draft.text
            onCancel()
        }
    }

    val density = LocalDensity.current
    // 屏幕尺寸只从唯一真源来（以前这里自己读 LocalWindowInfo.containerSize）
    val screenMetrics = rememberScreenMetrics()
    val screenWidthDp = screenMetrics.widthDp.dp
    val screenHeightDp = screenMetrics.heightDp.dp
    val isRoundScreen = screenMetrics.isRound
    val (safeCardWidthDp, safeCardHeightDp) = WingDialogCardMetrics.safeCardSizeDp(
        screenWidthDp,
        screenHeightDp,
        isRoundScreen,
    )
    val wingStartRect = WingContainerTransformMath.wingStartRectDp(screenWidthDp, screenHeightDp)
    // 预计算最终卡片 rect：首帧无需等 onGloballyPositioned 就能定位，消除首帧中心卡片闪跳；
    // 若弹出 IME 压缩父约束，再由 onGloballyPositioned 实测覆盖。
    val defaultEndRect = WingDialogCardMetrics.safeCardRectDp(screenWidthDp, screenHeightDp, isRoundScreen)
    val measuredEndRect = remember { mutableStateOf<Rect?>(null) }
    val currentMorph: () -> WingMorphTransform = {
        val endRect = measuredEndRect.value ?: defaultEndRect
        WingContainerTransformMath.morphTransformOf(
            start = wingStartRect,
            end = endRect,
            positionProgress = positionProgress.value,
            sizeProgress = sizeProgress.value
        )
    }
    val shownText = if (isClosing) closingTextSnapshot else draft.text

    fun closeWithSnapshot(action: () -> Unit) {
        closingTextSnapshot = draft.text
        action()
    }

    // M3E 卡片语言：官方 colorScheme（含运行时强调色）与 shape 档只在这个主题里成立
    WearMaterialTheme {
        val cardColor = MaterialTheme.colorScheme.surfaceContainer
        val scrimColor = MaterialTheme.colorScheme.background
        TextInputModalHost(
            visible = visible || isClosing,
            modifier = modifier
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    // 遮罩与位移/圆角全部推迟到绘制/图层阶段读取 Animatable，杜绝形变期逐帧重组输入法树
                    .drawBehind {
                        drawRect(scrimColor.copy(alpha = currentMorph().scrimAlpha))
                    }
                    // 外层承接口感遮罩，内容整体抬到输入法上沿之上；
                    // 卡片自身的官方边距已烘焙进下面的固定尺寸，这里不再叠一层 padding
                    .imePadding(),
                contentAlignment = Alignment.Center
            ) {
            // 定位容器：按官方比例取固定卡片 rect（输入法收压时由父约束自动收紧），实测卡片最终 rect
            Box(
                modifier = Modifier
                    .size(
                        safeCardWidthDp,
                        safeCardHeightDp
                    )
                    .onGloballyPositioned { coords ->
                        val bounds = coords.boundsInRoot()
                        measuredEndRect.value = Rect(
                            bounds.left / density.density,
                            bounds.top / density.density,
                            bounds.right / density.density,
                            bounds.bottom / density.density
                        )
                    }
            ) {
                // 形变层：内容位于最终 rect，形变期逐帧只做 graphicsLayer（不触发 re-layout 与重组）
                Box(
                    modifier = Modifier.graphicsLayer {
                        val morph = currentMorph()
                        val cornerRadius = MultimodalDialogShape.cardCornerRadiusDp(sizeProgress.value)
                        // 裁切在缩放之前执行，先换算到图层内部尺寸，保证收尾仍是圆键。
                        shape = RoundedCornerShape(cornerRadius / minOf(morph.scaleX, morph.scaleY).coerceAtLeast(0.01f))
                        clip = true
                        scaleX = morph.scaleX
                        scaleY = morph.scaleY
                        transformOrigin = TransformOrigin.Center
                        translationX = morph.translationX * density.density
                        translationY = morph.translationY * density.density
                    }
                ) {
                    // 卡面：随尺寸进度淡出过渡到左翼容器色调圆面，消除退出终点跳变
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .drawBehind {
                                val surfaceAlpha = (sizeProgress.value / 0.18f).coerceIn(0f, 1f)
                                drawRect(cardColor.copy(alpha = surfaceAlpha))
                            }
                    ) {
                        // 翼残影层：形变起点就是左翼圆（surfaceContainerHigh 底 + 反缩放键盘字形），
                        // 键盘图标用 iconCounterScale 抵消容器缩小，退场时保持 15×11dp 顺滑归位
                        Box(
                            modifier = Modifier
                                .matchParentSize()
                                .graphicsLayer { alpha = currentMorph().wingGlyphAlpha }
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier.graphicsLayer {
                                    val morph = currentMorph()
                                    scaleX = WingContainerTransformMath.iconCounterScale(morph.scaleX)
                                    scaleY = WingContainerTransformMath.iconCounterScale(morph.scaleY)
                                }
                            ) {
                                MinimalistKeyboardIcon(tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }

                        val nominalCardHeightDp = safeCardHeightDp.value
                        val effectiveCardHeightDp = (measuredEndRect.value?.height ?: nominalCardHeightDp)
                            .coerceAtMost(nominalCardHeightDp)
                        val imeConstrained = effectiveCardHeightDp < nominalCardHeightDp - 4f
                        val hasAttachments = visionEnabled && draft.attachedImages.isNotEmpty()
                        val hasSecondaryRow = onVoiceInput != null || visionEnabled
                        val layoutSpec = MultimodalDialogLayoutPolicy.compute(
                            availableCardHeightDp = effectiveCardHeightDp,
                            hasAttachments = hasAttachments,
                            hasSecondaryRow = hasSecondaryRow,
                            imeVisible = imeConstrained
                        )
                        val isCompactLayout = imeConstrained || effectiveCardHeightDp <= 168f

                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(
                                    horizontal = if (isCompactLayout) 6.dp else Wear.Space.Md,
                                    vertical = if (isCompactLayout) 5.dp else Wear.Space.Sm
                                )
                                .graphicsLayer { alpha = currentMorph().contentAlpha },
                            horizontalAlignment = Alignment.CenterHorizontally,
                            // 192dp 与 IME 压缩态下将可滚动区域与底部主按钮区分离，确保发送键永远可见不被遮挡
                            verticalArrangement = Arrangement.spacedBy(if (isCompactLayout) 3.dp else Wear.Space.Xs)
                        ) {
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .verticalScroll(rememberScrollState()),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(if (isCompactLayout) 3.dp else Wear.Space.Xs)
                            ) {
                                if (originalChatRequired) {
                                    Text(stringResource(R.string.ui_draft_bound_to_previous_chat),
                                        style = Wear.TextBody, textAlign = TextAlign.Center)
                                }
                                // 输入框保持可用最小高度；超窄屏 IME 弹出时可通过内部滚动访问附加项
                                val inputInteraction = remember { MutableInteractionSource() }
                                val focused by inputInteraction.collectIsFocusedAsState()
                                val inputShape = RoundedCornerShape(MultimodalDialogShape.InputCornerRadiusDp)
                                val focusBorderModifier = if (focused) {
                                    Modifier.border(2.dp, MaterialTheme.colorScheme.primary, inputShape)
                                } else {
                                    Modifier
                                }
                                BasicTextField(
                                    interactionSource = inputInteraction,
                                    decorationBox = { inner ->
                                        Box(
                                            modifier = Modifier.fillMaxWidth().padding(
                                                horizontal = Wear.Space.Md,
                                                vertical = if (isCompactLayout || hasAttachments) 5.dp else 8.dp
                                            ),
                                            contentAlignment = Alignment.CenterStart
                                        ) {
                                            if (shownText.isEmpty()) {
                                                Text(
                                                    stringResource(R.string.ui_message_hint),
                                                    style = Wear.TextBody,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                            inner()
                                        }
                                    },
                                    value = shownText,
                                    onValueChange = onChange,
                                    textStyle = Wear.TextBody.copy(color = MaterialTheme.colorScheme.onSurface),
                                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                                    keyboardActions = KeyboardActions(
                                        onSend = { if (!originalChatRequired) closeWithSnapshot(onSubmit) }
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(
                                            min = layoutSpec.inputMinHeightDp.dp,
                                            max = layoutSpec.inputMaxHeightDp.dp
                                        )
                                        .clip(inputShape)
                                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                        .then(focusBorderModifier)
                                )

                                if (visionEnabled) {
                                    AttachedImageThumbnailStrip(
                                        attachedImages = draft.attachedImages,
                                        onRemoveImage = onRemoveImage,
                                        itemHeightDp = layoutSpec.thumbnailStripHeightDp.dp
                                    )
                                }

                                val secondaryPadding = if (isCompactLayout) {
                                    PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                } else {
                                    ButtonDefaults.ContentPadding
                                }

                                if (hasSecondaryRow) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(Wear.Space.Xs),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        if (onVoiceInput != null) {
                                            // 只有用户手指落到这颗按钮上才起麦：弹窗打开本身不触发录音
                                            OutlinedButton(
                                                onClick = onVoiceInput,
                                                contentPadding = secondaryPadding,
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .height(layoutSpec.actionButtonHeightDp.dp)
                                            ) {
                                                Text(
                                                    text = stringResource(R.string.wearchat_dialog_mic),
                                                    modifier = Modifier.fillMaxWidth(),
                                                    textAlign = TextAlign.Center,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                        if (visionEnabled) {
                                            // 次操作档 = OutlinedButton（透明 + outline 描边 + primary 内容色）。
                                            // 这里曾经是 FilledTonalButton：官方 tonal 容器就是 surfaceContainer，
                                            // 与本卡底色完全同色（真机取色 rgb(47,50,34) 两侧一致），屏幕上只剩图标和字、
                                            // 没有键面。判据由 ButtonStyleSourceGuardTest 钉住。
                                            // 图标吃按钮下发的 LocalContentColor，与麦克风那颗同色。
                                            OutlinedButton(
                                                onClick = onPickImage,
                                                contentPadding = secondaryPadding,
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .height(layoutSpec.actionButtonHeightDp.dp)
                                                    .testTag(MultimodalInputTestTags.ADD_IMAGE_BUTTON)
                                            ) {
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    MinimalistAddImageIcon(
                                                        tint = LocalContentColor.current
                                                    )
                                                    Text(
                                                        text = stringResource(R.string.ui_input_add_image),
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            val buttonContentPadding = if (isCompactLayout) {
                                PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                            } else {
                                ButtonDefaults.ContentPadding
                            }

                            // 两颗主按钮一律吃官方默认：发送 = Button(primary/onPrimary，禁用走 OnSurface@0.12/@0.38)，
                            // 取消 = OutlinedButton(透明 + outline 描边 + onSurface)。判据由 ButtonStyleSourceGuardTest 钉住
                            val submitEnabled = draft.text.isNotBlank() || draft.attachedImages.isNotEmpty()

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(Wear.Space.Xs),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                OutlinedButton(
                                    onClick = { closeWithSnapshot(onCancel) },
                                    contentPadding = buttonContentPadding,
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(layoutSpec.actionButtonHeightDp.dp)
                                ) {
                                    Text(
                                        text = stringResource(R.string.wearchat_dialog_cancel),
                                        // 官方单槽按钮的内容行是 Arrangement.Start（1.7.1 字节码实证），文字默认靠左
                                        modifier = Modifier.weight(1f),
                                        textAlign = TextAlign.Center,
                                        maxLines = 1
                                    )
                                }
                                Button(
                                    onClick = { closeWithSnapshot(onSubmit) },
                                    enabled = submitEnabled && !originalChatRequired,
                                    contentPadding = buttonContentPadding,
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(layoutSpec.actionButtonHeightDp.dp)
                                ) {
                                    Text(
                                        text = stringResource(
                                            if (draft.isShortcutRequest) R.string.ui_agent_menu
                                            else R.string.wearchat_dialog_send
                                        ),
                                        modifier = Modifier.weight(1f),
                                        textAlign = TextAlign.Center,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        }
    }
}

/**
 * 文本输入弹窗模态宿主：可见/退场动画期间提供顶层 `.zIndex(30f)` 与全屏兄弟拦截遮罩。
 */
@Composable
internal fun TextInputModalHost(
    visible: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .then(if (visible) Modifier.zIndex(30f) else Modifier),
        contentAlignment = Alignment.Center
    ) {
        if (visible) {
            ModalPointerBlockerScrim()
        }
        content()
    }
}

/**
 * 模态全屏同级拦截遮罩：仅在模态展开/可见态挂载，
 * 结合无涟漪 `clickable` 与 `PointerEventPass.Final` 消费全部点击与拖拽事件，阻断底层触摸透传。
 */
@Composable
internal fun ModalPointerBlockerScrim(modifier: Modifier = Modifier) {
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .fillMaxSize()
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = {}
            )
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Final)
                        event.changes.forEach { it.consume() }
                        if (event.changes.none { it.pressed }) break
                    }
                }
            }
    )
}

/**
 * 双通道形变的一次到位：位移（ElasticDisplacement，允许过冲）与尺寸（DimensionalScale，
 * 必不过冲）并行起弹簧，两条都落定才算形变结束；动画总开关关闭时 snap 直接到位、无弹簧传播。
 */
private suspend fun CoroutineScope.runMorphTo(
    positionProgress: Animatable<Float, AnimationVector1D>,
    sizeProgress: Animatable<Float, AnimationVector1D>,
    target: Float,
    animationsEnabled: Boolean
) {
    if (!animationsEnabled) {
        positionProgress.snapTo(target)
        sizeProgress.snapTo(target)
        return
    }
    val positionJob = launch {
        positionProgress.animateTo(
            targetValue = target,
            animationSpec = M3eMotionRouting.springFor(M3eMotionRole.ElasticDisplacement)
        )
    }
    sizeProgress.animateTo(
        targetValue = target,
        animationSpec = M3eMotionRouting.springFor(M3eMotionRole.DimensionalScale)
    )
    positionJob.join()
}

internal object MultimodalInputTestTags {
    const val ADD_IMAGE_BUTTON = "multimodal_add_image_button"
    const val THUMBNAIL_STRIP = "multimodal_thumbnail_strip"
    fun thumbnailItem(index: Int): String = "multimodal_thumbnail_item_$index"
    fun removeImageButton(index: Int): String = "multimodal_remove_image_$index"
    const val PICKER_SHEET = "multimodal_picker_sheet"
    const val PICKER_OPTION_GALLERY = "multimodal_picker_gallery"
    const val PICKER_OPTION_PHONE_PUSH = "multimodal_picker_phone_push"
    const val PICKER_OPTION_SAMPLE = "multimodal_picker_sample"
}

internal enum class SystemImagePickerOutcome {
    LaunchedVisualMedia,
    FellBackToGetContent,
    Unavailable,
}

/**
 * 安全启动系统图片选择器：先尝试 [launchVisualMedia]，若抛出 [ActivityNotFoundException]
 * 或 [SecurityException] 则自动回落至 [launchGetContent]；两者均不可用时返回 [SystemImagePickerOutcome.Unavailable]。
 */
internal fun launchSystemImagePickerSafe(
    launchVisualMedia: () -> Unit,
    launchGetContent: () -> Unit,
): SystemImagePickerOutcome {
    return try {
        launchVisualMedia()
        SystemImagePickerOutcome.LaunchedVisualMedia
    } catch (_: ActivityNotFoundException) {
        tryGetContentFallback(launchGetContent)
    } catch (_: SecurityException) {
        tryGetContentFallback(launchGetContent)
    }
}

private fun tryGetContentFallback(launchGetContent: () -> Unit): SystemImagePickerOutcome {
    return try {
        launchGetContent()
        SystemImagePickerOutcome.FellBackToGetContent
    } catch (_: ActivityNotFoundException) {
        SystemImagePickerOutcome.Unavailable
    } catch (_: SecurityException) {
        SystemImagePickerOutcome.Unavailable
    }
}

internal data class MultimodalDialogLayoutSpec(
    val inputMinHeightDp: Float,
    val inputMaxHeightDp: Float,
    val thumbnailStripHeightDp: Float,
    val actionButtonHeightDp: Float,
    val totalRequiredNonInputDp: Float,
    val fitsWithoutClipping: Boolean,
)

/**
 * 192dp 小圆屏多模态输入卡片竖向紧凑布局策略：
 * 在卡片受圆屏高度或输入法压缩时按优先级收紧边距、缩略图条与按钮高度，保证输入框与发送键始终在卡内可用。
 */
internal object MultimodalDialogLayoutPolicy {
    fun compute(
        availableCardHeightDp: Float,
        hasAttachments: Boolean,
        hasSecondaryRow: Boolean,
        imeVisible: Boolean = false,
    ): MultimodalDialogLayoutSpec {
        val isCompact = imeVisible || availableCardHeightDp <= 168f
        val verticalPaddingTotal = if (isCompact) 10f else 16f
        val itemSpacing = if (isCompact) 3f else 4f
        val rowCount = 2 + (if (hasAttachments) 1 else 0) + (if (hasSecondaryRow) 1 else 0)
        val spacingTotal = (rowCount - 1) * itemSpacing

        var thumbHeight = if (hasAttachments) (if (isCompact) 30f else 36f) else 0f
        var buttonHeight = if (isCompact) 32f else 44f
        var secondaryHeight = if (hasSecondaryRow) buttonHeight else 0f
        var nonInput = verticalPaddingTotal + spacingTotal + thumbHeight + secondaryHeight + buttonHeight

        val minUsableInput = 24f
        if (nonInput + minUsableInput > availableCardHeightDp) {
            buttonHeight = 28f
            secondaryHeight = if (hasSecondaryRow) buttonHeight else 0f
            if (hasAttachments) {
                val maxThumb = availableCardHeightDp - minUsableInput - verticalPaddingTotal - spacingTotal - secondaryHeight - buttonHeight
                thumbHeight = maxThumb.coerceIn(22f, thumbHeight)
            }
            nonInput = verticalPaddingTotal + spacingTotal + thumbHeight + secondaryHeight + buttonHeight
        }

        val remainingForInput = (availableCardHeightDp - nonInput).coerceAtLeast(0f)
        // 输入框吃满卡内剩余高度：旧实现把下界锁在 36dp，于是「选图行」与「发送/取消行」之间
        // 堆出 37.6dp 空白（192dp 卡实测）。留 0.01dp 浮点余量，避免 min + nonInput 溢出卡片。
        val inputMin = (remainingForInput - 0.01f).coerceAtLeast(minUsableInput)
        val inputMax = remainingForInput.coerceAtLeast(inputMin)
        return MultimodalDialogLayoutSpec(
            inputMinHeightDp = inputMin,
            inputMaxHeightDp = inputMax,
            thumbnailStripHeightDp = thumbHeight,
            actionButtonHeightDp = buttonHeight,
            totalRequiredNonInputDp = nonInput,
            fitsWithoutClipping = nonInput + inputMin <= availableCardHeightDp + 0.01f,
        )
    }
}

/** WCAG 2.1 相对对比度（L1 + 0.05）/（L2 + 0.05），配色决策的可计算判据。 */
internal fun colorContrastRatio(foreground: Color, background: Color): Float {
    val a = foreground.luminance() + 0.05f
    val b = background.luminance() + 0.05f
    return if (a > b) a / b else b / a
}

/**
 * 文字输入卡的圆角档（官方 1.7.1 阶梯 4 / 8 / 18 / 26 / 36，javap ShapeTokens 实证）。
 *
 * 卡片 26（官方 CornerLarge）、输入框 18（官方 CornerMedium）、缩略图 8（官方 CornerSmall）。
 */
internal object MultimodalDialogShape {

    /** 卡片落定圆角（官方 CornerLarge）。 */
    val CardCornerRadiusDp: Dp = 26.dp

    /** 输入框圆角（官方 CornerMedium）。 */
    val InputCornerRadiusDp: Dp = 18.dp

    /** 附件缩略图圆角（官方 CornerSmall，保持不变）。 */
    val ThumbnailCornerRadiusDp: Dp = 8.dp

    /**
     * 形变期卡片圆角：翼圆半径 17dp → [CardCornerRadiusDp]。
     *
     * 只走尺寸通道（scaleSafe 必不过冲），这里仍按 0..1 夹取保证纯函数自洽。
     */
    fun cardCornerRadiusDp(sizeProgress: Float): Dp =
        WingContainerTransformMath.arcRadiusDp(sizeProgress, endRadius = CardCornerRadiusDp)
}

/**
 * 附件缩略图条带：解码 Data URL 位图并支持逐张独立删除；无附件时不进入组合、零占位。
 */
@Composable
internal fun AttachedImageThumbnailStrip(
    attachedImages: List<String>,
    onRemoveImage: (Int) -> Unit,
    modifier: Modifier = Modifier,
    itemHeightDp: Dp = 32.dp,
) {
    if (attachedImages.isEmpty()) return
    val effectiveHeight = if (itemHeightDp > 22.dp) itemHeightDp else 32.dp
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(effectiveHeight)
            .horizontalScroll(rememberScrollState())
            .testTag(MultimodalInputTestTags.THUMBNAIL_STRIP),
        horizontalArrangement = Arrangement.spacedBy(Wear.Space.Xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        attachedImages.forEachIndexed { index, dataUrl ->
            val bitmap = remember(dataUrl) { decodeDataUrlImageBitmap(dataUrl) }
            val removeCd = stringResource(R.string.wearchat_attachment_remove_image_cd, index + 1)
            Box(
                modifier = Modifier
                    .size(effectiveHeight)
                    .testTag(MultimodalInputTestTags.thumbnailItem(index))
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        // 缩略图圆角只从 MultimodalDialogShape 取（官方 CornerSmall 8dp），不再手写第二份 8.dp
                        .clip(RoundedCornerShape(MultimodalDialogShape.ThumbnailCornerRadiusDp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                    contentAlignment = Alignment.Center
                ) {
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        MinimalistAddImageIcon(tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(16.dp)
                        .clip(CircleShape)
                        // 移除附件 = 丢数据，走主题唯一的危险档（tonal）
                        .background(dangerContainerColor())
                        .semantics {
                            role = Role.Button
                            contentDescription = removeCd
                        }
                        .testTag(MultimodalInputTestTags.removeImageButton(index))
                        .clickable { onRemoveImage(index) },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_close_24),
                        contentDescription = null,
                        tint = dangerContentColor(),
                        modifier = Modifier.size(10.dp)
                    )
                }
            }
        }
    }
}

/**
 * 应用内图片附件选择浮层：全屏官方 Wear M3 列表页，提供「系统相册（安全降级）/ 手机推图 / 本地样例图」三条可用路径。
 */
@Composable
internal fun ImageAttachmentPickerSheet(
    visible: Boolean,
    phonePushedImageDataUrl: String?,
    onPickFromGallery: () -> Unit,
    onAttachPhonePushImage: (String) -> Unit,
    onAttachSampleImage: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!visible) return
    BackHandler(enabled = true) { onDismiss() }

    val hasPhonePush = !phonePushedImageDataUrl.isNullOrBlank()
    val listState = rememberTransformingLazyColumnState()

    WearMaterialTheme {
        Box(
            modifier = modifier
                .fillMaxSize()
                .zIndex(40f)
                .background(MaterialTheme.colorScheme.background)
        ) {
            ModalPointerBlockerScrim()
            ScreenScaffold(
                scrollState = listState,
                timeText = null,
                scrollIndicator = { ScrollIndicator(listState) },
            ) { _ ->
                TransformingLazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(
                        horizontal = Wear.Space.Lg,
                        vertical = Wear.Space.Lg,
                    ),
                    verticalArrangement = Arrangement.spacedBy(Wear.Space.Xs),
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag(MultimodalInputTestTags.PICKER_SHEET),
                ) {
                    item(key = "header") {
                        ListHeader(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = stringResource(R.string.wearchat_attachment_picker_title),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.primary,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    item(key = "gallery") {
                        FilledTonalButton(
                            onClick = onPickFromGallery,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag(MultimodalInputTestTags.PICKER_OPTION_GALLERY),
                            label = {
                                Text(
                                    text = stringResource(R.string.wearchat_attachment_option_gallery),
                                    modifier = Modifier.fillMaxWidth(),
                                    textAlign = TextAlign.Center,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        )
                    }

                    item(key = "phone_push") {
                        FilledTonalButton(
                            onClick = { onAttachPhonePushImage(phonePushedImageDataUrl.orEmpty()) },
                            // 可选/未就绪的差异由文案表达（"手机推图" vs "手机推图已就绪"），不再靠容器上色区分
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag(MultimodalInputTestTags.PICKER_OPTION_PHONE_PUSH),
                            label = {
                                Text(
                                    text = stringResource(
                                        if (hasPhonePush) {
                                            R.string.wearchat_attachment_option_phone_push_ready
                                        } else {
                                            R.string.wearchat_attachment_option_phone_push
                                        }
                                    ),
                                    modifier = Modifier.fillMaxWidth(),
                                    textAlign = TextAlign.Center,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        )
                    }

                    item(key = "sample") {
                        FilledTonalButton(
                            onClick = { onAttachSampleImage(BuiltinSampleImages.samplePngDataUrl()) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag(MultimodalInputTestTags.PICKER_OPTION_SAMPLE),
                            label = {
                                Text(
                                    text = stringResource(R.string.wearchat_attachment_option_sample),
                                    modifier = Modifier.fillMaxWidth(),
                                    textAlign = TextAlign.Center,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        )
                    }

                    item(key = "dismiss") {
                        OutlinedButton(
                            onClick = onDismiss,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp),
                            label = {
                                Text(
                                    text = stringResource(R.string.wearchat_dialog_cancel),
                                    modifier = Modifier.fillMaxWidth(),
                                    textAlign = TextAlign.Center,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        )
                    }
                }
            }
        }
    }
}

/**
 * 极简图片框图标，避免引入额外 material-icons 依赖，同时保持高对比矢量清晰度。
 */
@Composable
private fun MinimalistAddImageIcon(tint: Color) {
    Canvas(modifier = Modifier.size(12.dp)) {
        val stroke = 1.3.dp.toPx()
        drawRoundRect(
            color = tint,
            topLeft = Offset(stroke / 2f, stroke / 2f),
            size = Size(size.width - stroke, size.height - stroke),
            cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx()),
            style = Stroke(width = stroke)
        )
        drawCircle(
            color = tint,
            radius = size.minDimension * 0.12f,
            center = Offset(size.width * 0.34f, size.height * 0.36f)
        )
        val ridge = Path().apply {
            moveTo(size.width * 0.2f, size.height * 0.78f)
            lineTo(size.width * 0.45f, size.height * 0.54f)
            lineTo(size.width * 0.62f, size.height * 0.68f)
            lineTo(size.width * 0.78f, size.height * 0.48f)
            lineTo(size.width * 0.86f, size.height * 0.78f)
        }
        drawPath(
            path = ridge,
            color = tint,
            style = Stroke(width = stroke, cap = StrokeCap.Round)
        )
    }
}

/**
 * 将 `data:image/...;base64,...` 安全解码为降采样后的 [ImageBitmap]，坏数据返回 null 优雅降级。
 */
internal fun decodeDataUrlImageBitmap(dataUrl: String): ImageBitmap? {
    if (!dataUrl.startsWith("data:image/", ignoreCase = true)) return null
    val markerIndex = dataUrl.indexOf(";base64,", ignoreCase = true)
    if (markerIndex < 0) return null
    val base64Payload = dataUrl.substring(markerIndex + 8).trim()
    if (base64Payload.isEmpty()) return null
    val bytes = try {
        Base64.decode(base64Payload, Base64.DEFAULT)
    } catch (_: IllegalArgumentException) {
        return null
    }
    if (bytes.isEmpty()) return null

    val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)
    if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null

    var sampleSize = 1
    while (boundsOpts.outWidth / sampleSize > 96 || boundsOpts.outHeight / sampleSize > 96) {
        sampleSize *= 2
    }
    val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
    val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) ?: return null
    return decoded.asImageBitmap()
}

/**
 * 内置多模态视觉样例图生成器：生成高对比几何图形 48x48 PNG Data URL，便于纯手表无相册环境一键验证多模态推理。
 */
internal object BuiltinSampleImages {
    private val cachedSampleDataUrl: String by lazy { buildSamplePngDataUrl() }

    fun samplePngDataUrl(): String = cachedSampleDataUrl

    private fun buildSamplePngDataUrl(): String {
        val size = 48
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        return try {
            val canvas = AndroidCanvas(bitmap)
            canvas.drawColor(AndroidColor.rgb(16, 24, 40))

            val paint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
                style = AndroidPaint.Style.FILL
                color = AndroidColor.rgb(56, 189, 248)
            }
            canvas.drawCircle(16f, 16f, 9f, paint)

            paint.color = AndroidColor.rgb(245, 158, 11)
            val triangle = AndroidPath().apply {
                moveTo(30f, 10f)
                lineTo(42f, 34f)
                lineTo(18f, 34f)
                close()
            }
            canvas.drawPath(triangle, paint)

            paint.color = AndroidColor.WHITE
            paint.style = AndroidPaint.Style.STROKE
            paint.strokeWidth = 2.5f
            canvas.drawRect(6f, 36f, 42f, 43f, paint)

            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            "data:image/png;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } finally {
            bitmap.recycle()
        }
    }
}

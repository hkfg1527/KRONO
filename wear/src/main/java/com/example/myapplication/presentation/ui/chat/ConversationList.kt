package com.example.myapplication.presentation.ui.chat

import com.example.myapplication.presentation.ErrorMessage

import android.os.SystemClock
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalView
import com.example.myapplication.presentation.ui.settings.ScrollHapticTracker
import com.example.myapplication.presentation.ui.settings.vibrateScrollTick
import kotlinx.coroutines.flow.distinctUntilChanged
import androidx.compose.foundation.gestures.ScrollableDefaults
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.rotary.onPreRotaryScrollEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.myapplication.R
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults

import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import com.example.myapplication.agent.ApprovalVisualState
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.presentation.ChatBodyGeometry
import com.example.myapplication.presentation.ui.AgentSquareBlurBox
import com.example.myapplication.presentation.ui.ChatVisualMetrics
import com.example.myapplication.presentation.ui.RenderableConversationItem
import com.example.myapplication.presentation.ui.SpringColoredToolPill
import com.example.myapplication.presentation.ui.SpringStreamingText
import com.example.myapplication.presentation.ui.ThoughtPill
import com.example.myapplication.presentation.ui.UserChatBubble
import com.example.myapplication.presentation.ui.metrics.rememberScreenMetrics
import com.example.myapplication.presentation.ui.chat.CapsuleExpansion
import com.example.myapplication.presentation.ui.chat.CapsuleKeys
import com.example.myapplication.presentation.ui.components.Tone
import com.example.myapplication.presentation.ui.components.WearBanner
import com.example.myapplication.presentation.ui.scroll.LocalRotaryGain
import com.example.myapplication.presentation.ui.theme.Wear

/** 连续列表：同说话者相邻两条的相接缝。
 *  不是 0：完全贴合会看起来像一张卡被切成两半，2dp 保留"这是两条消息"的暗示。 */
private val GroupSeamDp = 2.dp

/** 跨组的常规间距（与原先的 Space.Sm 一致：2dp + 10dp = 12dp）。 */
private val GroupGapDp = 10.dp

/** 列表条目 key：用户气泡用 block id，助手回合用回合 key，保证滚动位置稳定。 */
internal fun itemKeyOf(item: RenderableConversationItem): String = when (item) {
    is RenderableConversationItem.UserPrompt -> item.block.id
    is RenderableConversationItem.AssistantTurn -> item.key
}

/** 索引变化负责追加，已在屏内的回答按实测行高跟随。 */
internal object ConversationFollowPolicy {
    fun tailDelta(bottom: Int, safeEnd: Int, paused: Boolean): Int =
        if (paused) 0 else (bottom - safeEnd).coerceAtLeast(0)


    /** 列表项总数：items 之外，失败提示也占一个 item。 */
    fun listItemCount(itemCount: Int, errorBannerVisible: Boolean): Int =
        itemCount + if (errorBannerVisible) 1 else 0

    /**
     * 是否跟随到最新一条。
     *
     * - 没有追加 → 不跟（条目数没长，跟着动就是白抢镜头）；
     * - 用户自己滚走过 → 不跟（谁在动手指，谁就是当前方向；流式期间同样不抢）；
     * - 追加前就贴底 → 跟（主人正在看结尾，新内容不该落到视口外）；
     * - 追加前没贴底但正在流式 → 也跟：流式期间结尾一直在长，"贴底"探针读到的是上一帧的旧值，
     *   而主人没有用滚动手势表达过离开意愿，这时候把结尾留在视口里才是他要的。
     */
    fun shouldFollow(
        previousItemCount: Int,
        currentItemCount: Int,
        userScrolledAway: Boolean,
        atBottomBeforeAppend: Boolean,
        streaming: Boolean,
    ): Boolean {
        if (currentItemCount <= previousItemCount) return false
        if (userScrolledAway) return false
        return atBottomBeforeAppend || streaming
    }
}

/**
 * 文字与卡片一体联动滚动流 (M3 圆屏标准：边缘缩小淡出，不做整块抹除)。
 * 全屏纵向滑动，正文左右内缩 Wear.Space.Lg；靠近上下边缘时按位置自动缩小淡出，正文可与时钟/主键重叠。
 * 表冠事件由外部注入，列表只负责渲染与手势透传。
 */
@Composable
internal fun ConversationList(
    items: List<RenderableConversationItem>,
    listState: TransformingLazyColumnState,
    focusRequester: FocusRequester,
    listAlpha: Float,
    isApprovalFocus: Boolean,
    listBlurEffect: BlurEffect,
    errorMessage: String?,
    anchorPrompt: String? = null,
    isStreamingBurst: Boolean,
    approvalVisualState: ApprovalVisualState,
    expandedCapsules: Set<String>,
    onToggleCapsule: (String) -> Unit,
    /** 简洁模式（ChatUiState.compactMode）：只收紧正文行高与块间距，见 [ChatBodyGeometry]。 */
    compactMode: Boolean = false,
    /**
     * 判定层认定的"新入场"条目 key（MessageEntranceState.entrancePendingKeys）：
     * 只有这些 key 的条目允许播入场动效，播不播再由 AnimatedMessageCard 的一次性标记收敛成一次。
     */
    entrancePendingKeys: Set<String> = emptySet(),
    /**
     * 空态引导判定结果（EmptyStatePolicy 产出，R2-1）：Hidden 时入口与警示都不渲染。
     * 入口卡**不进** [items] —— 入场判定只认消息条目，入口天然无关。
     */
    emptyStateGuidance: EmptyStateGuidance = EmptyStateGuidance.Hidden,
    /** 空态「配置连接」入口与问候卡警示微行的统一深跳动作：进设置页连接分区。 */
    onConfigureConnection: () -> Unit = {},
    /** 空态「打开设置」入口：进设置根页。 */
    onOpenEmptyStateSettings: () -> Unit = {},
    /** 模态弹窗/审批态打开时禁止主列表用户滚动，避免手势透传到底层列表。 */
    userScrollEnabled: Boolean = true,
    modifier: Modifier = Modifier
) {
    val body = ChatBodyGeometry.of(compactMode)
    val screenWidthDp = rememberScreenMetrics().widthDp
    val cardMaxWidth = ChatVisualMetrics.agentCardMaxWidthDp(screenWidthDp).dp
    val listContentWidthDp = ChatVisualMetrics.listContentWidthDp(screenWidthDp)
    val userMaxWidth = ChatVisualMetrics.userBubbleWidthDp(listContentWidthDp).dp

    ConversationListScaffold(
        items = items,
        listState = listState,
        focusRequester = focusRequester,
        listAlpha = listAlpha,
        isApprovalFocus = isApprovalFocus,
        listBlurEffect = listBlurEffect,
        errorMessage = errorMessage,
        anchorPrompt = anchorPrompt,
        compactMode = compactMode,
        entrancePendingKeys = entrancePendingKeys,
        emptyStateGuidance = emptyStateGuidance,
        onConfigureConnection = onConfigureConnection,
        onOpenEmptyStateSettings = onOpenEmptyStateSettings,
        userScrollEnabled = userScrollEnabled,
        modifier = modifier,
    ) { index, item, hasUserPrompt, surfaceTransformation ->
        when (item) {
            is RenderableConversationItem.UserPrompt -> {
                // 用户指令：右对齐聊天气泡，跟随官方 TransformingLazyColumn 变换滚动
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.CenterEnd
                ) {
                    UserChatBubble(
                        transformation = surfaceTransformation,
                        modifier = Modifier.widthIn(
                            max = userMaxWidth
                        )
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (item.block.imageCount > 0) {
                                BasicText(
                                    text = stringResource(R.string.ui_chat_attached_images, item.block.imageCount),
                                    style = Wear.TextCaption.copy(
                                        color = Wear.Accent,
                                        textAlign = TextAlign.End
                                    )
                                )
                            }
                            BasicText(
                                text = item.block.content,
                                // CJK 行距 1.43×：旧值继承 bodyMedium 的 1.18 倍，
                                // 中文行间墨距只剩 3.5dp，整段读成一堵灰墙；简洁模式再收 2sp
                                style = Wear.TextBody.copy(lineHeight = body.lineHeightSp.sp)
                            )
                        }
                    }
                }
            }

            is RenderableConversationItem.AssistantTurn -> {
                // Agent 回复：绝不用聊天气泡，Surface 实底卡片 + 1dp 描边
                // 思考胶囊、工具调用与逐字流式文本 100% 完整包含在卡片内部
                // 问候卡且密钥未配置时在卡内补一条警示微行（只出现在空态，普通消息卡不带）
                val isGreetingCard = EmptyStatePolicy.isGreetingTurn(item)
                // 192dp 圆屏空态：问候卡正文降到 13sp/17sp，否则四行中文撑到主球上（见 EmptyStateLayout）
                val greetingBodyStyle = if (isGreetingCard && EmptyStateLayout.isCompact(screenWidthDp)) {
                    Wear.TextBody.copy(
                        fontSize = EmptyStateLayout.greetingFontSizeSp(screenWidthDp).sp,
                        lineHeight = EmptyStateLayout.greetingLineHeightSp(screenWidthDp).sp
                    )
                } else {
                    Wear.TextBody
                }
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = if (hasUserPrompt) Alignment.CenterStart else Alignment.Center
                ) {
                    AgentSquareBlurBox(
                        modifier = Modifier.widthIn(max = cardMaxWidth),
                        transformation = surfaceTransformation,
                        // 连续列表：上/下一条也是助手回复时，相接那一侧收口并贴紧
                        groupedWithPrevious = items.getOrNull(index - 1) is RenderableConversationItem.AssistantTurn,
                        groupedWithNext = items.getOrNull(index + 1) is RenderableConversationItem.AssistantTurn,
                        approvalVisualState = approvalVisualState,
                        // 192dp 空态：问候卡垂直内边距收窄，卡片底边才让得开主球顶部
                        verticalPaddingDp = if (isGreetingCard) {
                            EmptyStateLayout.greetingCardVerticalPaddingDp(
                                screenWidthDp = screenWidthDp,
                                defaultVerticalPaddingDp = ChatVisualMetrics.AgentCardVerticalPaddingDp
                            )
                        } else {
                            null
                        }
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            // 段间距随简洁模式收紧：常规 5dp，简洁 1dp
                            verticalArrangement = Arrangement.spacedBy(body.blockSpacingDp.dp)
                        ) {
                            item.blocks.forEach { block ->
                                when (block) {
                                    is ConversationBlock.Thought -> {
                                        // 思考小胶囊：标题随流式进度翻牌，展开态由 ViewModel 记住
                                        val key = CapsuleKeys.of(block)
                                        ThoughtPill(
                                            thought = block,
                                            isExpanded = CapsuleExpansion.isExpanded(expandedCapsules, key),
                                            onToggle = { onToggleCapsule(key) }
                                        )
                                    }

                                    is ConversationBlock.ToolCall -> {
                                        // 彩色工具调用小胶囊 (专属颜色、状态干了什么、弹性展开，内嵌在方框内)
                                        val key = CapsuleKeys.of(block)
                                        SpringColoredToolPill(
                                            toolCall = block,
                                            isExpanded = CapsuleExpansion.isExpanded(expandedCapsules, key),
                                            onToggle = { onToggleCapsule(key) }
                                        )
                                    }

                                    is ConversationBlock.Text -> {
                                        // 弹性逐字生成流式文本 (带弹簧微晶跃动与呼吸跳动光标)
                                        SpringStreamingText(
                                            text = block.content,
                                            isStreaming = block.isStreaming,
                                            textAlign = if (hasUserPrompt) TextAlign.Start else TextAlign.Center,
                                            bodyStyle = greetingBodyStyle,
                                            // 单次刷新吐出十几字以上就是"过快"：不做逐字动画，只直接刷新文本
                                        )
                                    }
                                }
                            }

                            // R2-1 问候卡内嵌警示微行：只在空态且 apiKey 为空时渲染整行。
                            // 放在问候卡自己的 Column 尾部，普通消息卡（判定为假）几何分毫不动。
                            if (isGreetingCard && emptyStateGuidance.connectionWarningVisible) {
                                ConnectionWarningRow(
                                    onConfigureConnection = onConfigureConnection,
                                    modifier = Modifier.padding(top = body.blockSpacingDp.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 对话滚动流骨架：采用 Google Wear 官方 [TransformingLazyColumn] + [SurfaceTransformation]，
 * 保证圆屏自然贴合与平滑滚动，杜绝自定义卡片缩放引起的重心晃动与左右裁切。
 */
@Composable
internal fun ConversationListScaffold(
    items: List<RenderableConversationItem>,
    listState: TransformingLazyColumnState,
    focusRequester: FocusRequester,
    listAlpha: Float,
    isApprovalFocus: Boolean,
    listBlurEffect: BlurEffect,
    errorMessage: String?,
    anchorPrompt: String? = null,
    compactMode: Boolean = false,
    entrancePendingKeys: Set<String> = emptySet(),
    emptyStateGuidance: EmptyStateGuidance = EmptyStateGuidance.Hidden,
    onConfigureConnection: () -> Unit = {},
    onOpenEmptyStateSettings: () -> Unit = {},
    userScrollEnabled: Boolean = true,
    modifier: Modifier = Modifier,
    renderItem: @Composable (
        index: Int,
        item: RenderableConversationItem,
        hasUserPrompt: Boolean,
        transformation: SurfaceTransformation
    ) -> Unit,
) {
    val screenWidthDp = rememberScreenMetrics().widthDp
    val horizontalPaddingDp = ChatVisualMetrics.listHorizontalPaddingDp(screenWidthDp).dp
    // 空态紧凑屏整列上提：问候卡底边必须让开主球顶部（EmptyStateLayout 已按实测几何定档）
    val density = LocalDensity.current
    val emptyStateLiftPx = with(density) { EmptyStateLayout.listLiftDp(screenWidthDp).dp.toPx() }
    val emptyStateLiftActive =
        emptyStateGuidance != EmptyStateGuidance.Hidden && emptyStateLiftPx > 0f
    val transformationSpec = rememberTransformationSpec()

    // 短回答留足下方空间，让提问能抵达时钟下方。正文增高时先消耗留白。
    val promptHeight = remember(anchorPrompt) { mutableIntStateOf(0) }
    val replyHeight = remember(anchorPrompt) { mutableIntStateOf(0) }
    val inset = Wear.Size.TopContentInset + Wear.Space.Sm
    val room = rememberScreenMetrics().heightDp.dp - inset - GroupSeamDp -
        with(density) { (promptHeight.intValue + replyHeight.intValue).toDp() }
    val bottom = if (anchorPrompt != null && promptHeight.intValue > 0 && errorMessage.isNullOrBlank())
        maxOf(Wear.Size.ListCenterReach, room) else Wear.Size.ListCenterReach

    val rotaryGain = LocalRotaryGain.current.coerceIn(0.5f, 3.0f)
    val view = LocalView.current
    val hapticTracker = remember(listState) { ScrollHapticTracker() }

    LaunchedEffect(listState, userScrollEnabled) {
        if (!userScrollEnabled) return@LaunchedEffect
        snapshotFlow { listState.anchorItemIndex }
            .distinctUntilChanged()
            .collect { idx ->
                if (hapticTracker.onItemBoundary(idx, SystemClock.elapsedRealtime())) {
                    view.context.vibrateScrollTick()
                }
            }
    }

    TransformingLazyColumn(
        state = listState,
        userScrollEnabled = userScrollEnabled,
        flingBehavior = ScrollableDefaults.flingBehavior(),
        rotaryScrollableBehavior = if (userScrollEnabled) {
            RotaryScrollableDefaults.behavior(listState)
        } else {
            null
        },
        overscrollEffect = null,
        // 两侧保留安全余量 (+2dp) + 顶部给曲面时钟留足清晰空间，避免圆边左右裁切卡片
        contentPadding = PaddingValues(
            start = horizontalPaddingDp + 2.dp,
            top = Wear.Size.TopContentInset + Wear.Space.Sm,
            end = horizontalPaddingDp + 2.dp,
            bottom = bottom
        ),
        modifier = modifier
            .fillMaxSize()
            .onPreRotaryScrollEvent { event ->
                if (userScrollEnabled) {
                    if (hapticTracker.onRotaryDelta(event.verticalScrollPixels, SystemClock.elapsedRealtime())) {
                        view.context.vibrateScrollTick()
                    }
                    if (kotlin.math.abs(rotaryGain - 1f) > 0.01f) {
                        listState.dispatchRawDelta(event.verticalScrollPixels * rotaryGain)
                        true
                    } else {
                        false
                    }
                } else {
                    false
                }
            }
            .focusRequester(focusRequester)
            // 审批沉浸：整列正文退到 35% 并轻度模糊（只糊列表图层，点阵画布保持清晰）
            .graphicsLayer {
                alpha = listAlpha
                renderEffect = if (listAlpha < 0.78f) listBlurEffect else null
                if (emptyStateLiftActive) translationY = -emptyStateLiftPx
            },
        horizontalAlignment = Alignment.Start,
        // 连续列表：项间距收到 2dp，组间呼吸由每项自己的 bottom padding 补足（见下）
        verticalArrangement = Arrangement.spacedBy(GroupSeamDp)
    ) {
        val hasUserPrompt = items.any { it is RenderableConversationItem.UserPrompt }

        items(
            count = items.size,
            key = { index -> itemKeyOf(items[index]) }
        ) { index ->
            val item = items[index]
            val itemKey = itemKeyOf(item)
            val continuesGroup = item is RenderableConversationItem.AssistantTurn &&
                items.getOrNull(index + 1) is RenderableConversationItem.AssistantTurn
            val transformation = SurfaceTransformation(transformationSpec)
            val hasNextSibling = index < items.lastIndex || !errorMessage.isNullOrBlank()
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .transformedHeight(this, transformationSpec)
                    .then(when {
                        itemKey == anchorPrompt -> Modifier.onSizeChanged { promptHeight.intValue = it.height }
                        anchorPrompt != null && index == items.lastIndex ->
                            Modifier.onSizeChanged { replyHeight.intValue = it.height }
                        else -> Modifier
                    })
            ) {
                AnimatedMessageCard(
                    key = itemKey,
                    enterAnimated = itemKey in entrancePendingKeys,
                    modifier = Modifier.padding(bottom = if (continuesGroup || !hasNextSibling) 0.dp else GroupGapDp)
                ) {
                    renderItem(index, item, hasUserPrompt, transformation)
                }
            }
        }

        // 错误提示 (随列表一体滚动)
        if (!errorMessage.isNullOrBlank()) {
            // 只说人话：原始 provider JSON 不进气泡（映射规则见 ErrorMessage）
            item { WearBanner(text = ErrorMessage.display(errorMessage), tone = Tone.DANGER) }
        }
    }
}

package com.example.myapplication.presentation.ui

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import com.example.myapplication.presentation.ui.settings.LocalAnimationsEnabled
import com.example.myapplication.presentation.ui.settings.motionSpec
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.stringResource
import com.example.myapplication.R
import com.example.myapplication.agent.ApprovalVisualState
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.presentation.ui.chat.ThoughtCapsuleState
import com.example.myapplication.presentation.ui.chat.ThoughtPillMetrics
import com.example.myapplication.presentation.ui.theme.Wear
import kotlinx.coroutines.delay
import kotlin.math.min

/** 思考胶囊展开后的正文高度上限：圆屏上再多就该给正文让位，全文靠胶囊内部滚动看。 */
private val ThoughtBodyMaxHeight = 96.dp

/** 思考进行中的秒数刷新节奏。 */
private const val ThoughtTickMs = 320L

/**
 * 思考小胶囊：折叠态是一条**全圆细标签**（高度 [ThoughtPillMetrics.CollapsedHeightDp]dp、
 * 宽度随文字走、不进卡片版心），与正文块拉开层级；进行中标题刷已用秒数，结束后翻成「思考完成 · Ns」。
 * 点开在胶囊内部流式滚动显示思考文本，展开态由 ViewModel 的展开集合持有，
 * 因此重组、列表滚动回收、切屏返回都不会把它折回去。
 */
@Composable
fun ThoughtPill(
    thought: ConversationBlock.Thought,
    isExpanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isStreaming = ThoughtCapsuleState.isStreaming(thought)
    val animate = LocalAnimationsEnabled.current
    // 秒数只在本胶囊内部读时钟：不把"每秒一次"的刷新扩散到整列列表
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    if (isStreaming) {
        LaunchedEffect(thought.id) {
            while (true) {
                nowMs = System.currentTimeMillis()
                delay(if (animate) ThoughtTickMs else 1_000L)
            }
        }
    }
    val elapsedSeconds = ThoughtCapsuleState.elapsedSeconds(thought, nowMs)

    // 省略号与秒数共用低频时钟，补齐等宽标点，避免标题和箭头反复伸缩。
    val dots = if (isStreaming && animate) {
        ThoughtCapsuleState.thinkingDots((nowMs / ThoughtTickMs % 3).toInt()).padEnd(3, '\u2008')
    } else ""

    val arrowRotation by animateFloatAsState(
        targetValue = if (isExpanded) 90f else 0f,
        animationSpec = motionSpec(animate, spring(dampingRatio = 0.82f, stiffness = 500f)),
        label = "thoughtArrowSpring"
    )

    // 折叠态几何全部来自 ThoughtPillMetrics：高度 30dp、全圆角、12sp 细标签
    val pillHeight = ThoughtPillMetrics.CollapsedHeightDp.dp
    val pillShape = RoundedCornerShape(ThoughtPillMetrics.cornerRadiusDp().dp)
    val labelStyle = Wear.TextCaption.copy(fontSize = ThoughtPillMetrics.LabelFontSp.sp)

    // 监听布局结果，避免每个 token 取消上一帧尚未执行的滚动。手动回读时保持位置。
    val bodyScroll = rememberScrollState()
    LaunchedEffect(thought.id, isExpanded, isStreaming) {
        // 流结束时停止收集，保留当前阅读位置。首次打开历史卡片时默认从头阅读。
        if (!isExpanded || !isStreaming) return@LaunchedEffect
        var follow = true
        var lastMax = -1
        snapshotFlow { Triple(bodyScroll.maxValue, bodyScroll.value, bodyScroll.isScrollInProgress) }
            .collect { (max, offset, scrolling) ->
                if (max == Int.MAX_VALUE) return@collect
                if (scrolling || max == lastMax) {
                    follow = offset >= max - 1
                } else if (follow && offset < max) {
                    bodyScroll.scrollTo(max)
                }
                lastMax = max
            }
    }

    Column(modifier = modifier.padding(vertical = Wear.Space.Xs)) {
        // 标题标签：整条可点；宽度只随文字走，看上去是一条细标签而不是一块卡片
        Row(
            modifier = Modifier
                .clip(pillShape)
                .background(Wear.Palette.SurfaceAlt)
                .border(1.dp, Wear.Palette.Border, pillShape)
                .height(pillHeight)
                .clickable { onToggle() }
                .animateContentSize(motionSpec(animate, Wear.Motion.scaleSafe()))
                .padding(horizontal = ThoughtPillMetrics.HorizontalPaddingDp.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Wear.Space.Xs)
        ) {
            Box(
                modifier = Modifier
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(if (isStreaming) Wear.Accent else Wear.Palette.TextMuted)
            )
            BasicText(
                text = if (isStreaming) {
                    stringResource(R.string.ui_thought_thinking) + dots
                } else {
                    stringResource(R.string.ui_thought_done, elapsedSeconds)
                },
                style = labelStyle,
                maxLines = 1
            )
            if (isStreaming && elapsedSeconds > 0) {
                BasicText(
                    text = stringResource(R.string.ui_thought_elapsed, elapsedSeconds),
                    style = labelStyle.copy(color = Wear.Palette.TextMuted),
                    maxLines = 1
                )
            }
            BasicText(
                text = "›",
                modifier = Modifier.graphicsLayer { rotationZ = arrowRotation },
                style = labelStyle.copy(color = Wear.Accent),
                maxLines = 1
            )
        }

        // 展开后的思考链：高度封顶 + 内部滚动，增量到达时自动跟到底
        AnimatedVisibility(
            visible = isExpanded,
            enter = expandVertically(motionSpec(animate, Wear.Motion.scaleSafe()), Alignment.Top) +
                fadeIn(motionSpec(animate, Wear.Motion.base())),
            exit = shrinkVertically(motionSpec(animate, Wear.Motion.scaleSafe()), Alignment.Top) +
                fadeOut(motionSpec(animate, Wear.Motion.quick()))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = Wear.Space.Xs)
                    .heightIn(max = ThoughtBodyMaxHeight)
                    .clip(RoundedCornerShape(Wear.Radius.Control))
                    .background(Wear.Palette.SurfaceAlt)
                    .border(1.dp, Wear.Palette.Border, RoundedCornerShape(Wear.Radius.Control))
                    .padding(Wear.Space.Md)
                    .verticalScroll(bodyScroll)
            ) {
                BasicText(
                    text = if (isStreaming && thought.reasoning.isEmpty()) {
                        stringResource(R.string.ui_chat_thinking)
                    } else thought.reasoning,
                    style = Wear.TextCaption.copy(color = Wear.Palette.TextMuted)
                )
            }
        }
    }
}

/** 工具调用无独立错误字段，按结果摘要判定失败态，用于状态取色。 */
private val toolFailureKeywords = listOf("失败", "错误", "异常", "error", "failed", "exception")

/**
 * 小胶囊里只放一条最关键的信息：摘要以 "·" 分段时只取第一段，其余细节留给展开态。
 * 首段为空（摘要以 "·" 开头）时回退到整条摘要，避免胶囊里只剩一个点。
 */
private fun primarySummary(summary: String?): String? {
    val first = summary?.substringBefore('·')?.trim()
    return first?.takeIf { it.isNotEmpty() } ?: summary?.trim()?.takeIf { it.isNotEmpty() }
}

private fun unconfirmed(summary: String?) = summary.isNullOrBlank() ||
    summary.startsWith("结果未确认") || summary.startsWith("工具已中止等待，结果未确认") ||
    summary == "权限规则直接放行" || summary == "命中已记住命令，跳过审批"

private fun toolStatusColor(toolCall: ConversationBlock.ToolCall, accent: Color): Color {
    val summary = toolCall.resultSummary
    return when {
        toolCall.isExecuting -> accent
        unconfirmed(summary) -> Wear.Palette.Warning
        summary == null -> Wear.Palette.Warning
        summary.startsWith("已拒绝") || summary.startsWith("未执行") ||
            summary.contains("已被主人拒绝") || summary.contains("已被权限规则拒绝") ||
            summary.contains("已被安全护栏拦截") -> Wear.Palette.Warning
        toolFailureKeywords.any { summary.contains(it, ignoreCase = true) } -> Wear.Palette.Danger
        else -> accent
    }
}

/**
 * 弹性工具调用胶囊 (令牌配色 · 明确调用哪个工具 · 执行中显示进度 · 弹性展开与旋转)
 */
@Composable
fun SpringColoredToolPill(
    toolCall: ConversationBlock.ToolCall,
    isExpanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier
) {
    val animationsEnabled = LocalAnimationsEnabled.current
    val isExecuting = toolCall.isExecuting
    val meta = ToolVisualMeta.resolve(toolCall.toolName)
    val statusColor = toolStatusColor(toolCall, Wear.Accent)
    // 工具专属染色：底色 14%、描边 60% 都由该工具的 tagColor 推导，和正文卡片的 Surface/Border 明确区分
    val tagColor = Color(meta.tagColorHex)
    val pillBackground = tagColor.copy(alpha = 0.14f)
    val pillBorder = tagColor.copy(alpha = 0.6f)
    val shape = RoundedCornerShape(Wear.Radius.Control)

    // 弹性展开箭头旋转
    val arrowRotation by animateFloatAsState(
        targetValue = if (isExpanded) 90f else 0f,
        animationSpec = motionSpec(
            animationsEnabled,
            spring(
                dampingRatio = 0.55f,
                stiffness = 400f
            )
        ),
        label = "toolArrowSpring"
    )

    // 执行中：圆点呼吸 (替代原来的旋转齿轮字形，保持无 emoji)
    val dotScale by if (animationsEnabled && isExecuting) {
        // 空闲时连 transition 都不创建：它在整个存活期都会请求帧
        val infiniteTransition = rememberInfiniteTransition(label = "executingPulse")
        infiniteTransition.animateFloat(
            initialValue = 0.55f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(620, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "dotPulse"
        )
    } else {
        remember { mutableStateOf(1f) }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        // 44dp 触控热区包住 26dp 视觉胶囊：一眼是"一粒小标签"，不是"一张卡片"
        Box(
            modifier = Modifier
                .heightIn(min = Wear.Size.Touch)
                .clickable { onToggle() }
        ) {
            Row(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .height(Wear.Size.BadgeHeight + 6.dp)
                    .clip(shape)
                    .background(pillBackground)
                    .border(1.dp, pillBorder, shape)
                    .padding(horizontal = Wear.Space.Sm),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Wear.Space.Xs)
            ) {
                // 图标位：6dp 纯色几何圆点 (tagColor)，执行中呼吸
                Canvas(modifier = Modifier.size(6.dp)) {
                    drawCircle(color = tagColor, radius = size.minDimension / 2f * dotScale)
                }

                // 胶囊标题写明"调用哪个工具"：工具名与设置页里的工具项同一个名字
                BasicText(
                    text = meta.displayNameRes?.let { stringResource(it) } ?: meta.toolName,
                    modifier = Modifier.weight(1f, fill = false),
                    style = Wear.TextCaption.copy(color = Wear.Palette.TextPrimary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                // 状态说明 (running/success/failed 只点缀在文字颜色上)
                // 摘要只留第一段，宽度不足时缩略摘要而不是工具名，完整信息在展开态
                val summaryLabel = if (isExecuting) {
                    stringResource(R.string.ui_tool_running)
                } else {
                    if (unconfirmed(toolCall.resultSummary)) stringResource(R.string.ui_receipt_unknown)
                    else primarySummary(toolCall.resultSummary).orEmpty()
                }
                BasicText(
                    text = "· $summaryLabel",
                    modifier = Modifier.weight(1f),
                    style = Wear.TextCaption.copy(color = statusColor),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                // 弹性箭头指示
                BasicText(
                    text = "›",
                    modifier = Modifier.graphicsLayer { rotationZ = arrowRotation },
                    style = Wear.TextCaption.copy(color = tagColor),
                    maxLines = 1
                )
            }
        }

        // 弹性展开详情卡片
        AnimatedVisibility(
            visible = isExpanded,
            enter = expandVertically(motionSpec(animationsEnabled, Wear.Motion.micro())) +
                fadeIn(motionSpec(animationsEnabled, Wear.Motion.base())),
            exit = shrinkVertically(motionSpec(animationsEnabled, Wear.Motion.micro())) +
                fadeOut(motionSpec(animationsEnabled, Wear.Motion.quick()))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = Wear.Space.Xs)
                    .clip(shape)
                    .background(Wear.Palette.SurfaceAlt)
                    .border(1.dp, tagColor.copy(alpha = 0.3f), shape)
                    .padding(Wear.Space.Md)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(Wear.Space.Xs)) {
                    if (toolCall.isExecuting) {
                        // 执行中：胶囊里先给出进度，参数与返回在拿到之后补上
                        BasicText(
                            text = stringResource(R.string.ui_tool_running),
                            style = Wear.TextMono.copy(color = Wear.Accent),
                            maxLines = 1
                        )
                    }
                    BasicText(
                        text = stringResource(R.string.ui_tool_args, toolCall.argsJson),
                        style = Wear.TextMono,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (!isExecuting && unconfirmed(toolCall.resultSummary)) {
                        BasicText(
                            text = stringResource(R.string.ui_receipt_check),
                            style = Wear.TextCaption.copy(color = Wear.Palette.Warning)
                        )
                    }
                    if (!isExecuting && !toolCall.resultSummary.isNullOrBlank()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(1.dp)
                                .background(tagColor.copy(alpha = 0.22f))
                        )
                        BasicText(
                            text = stringResource(R.string.ui_tool_result, toolCall.resultSummary),
                            style = Wear.TextMono.copy(color = statusColor),
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

/**
 * 逐字流式文本渲染 (呼吸跳动光标)
 *
 * [animateCursor] = false 用于"模型一次吐出十几字以上"的突发刷新：光标留在原位不动、不呼吸，
 * 只把文本直接换掉。突发时整段文字本来就是一跳一跳地长，再叠一层光标动画只会让手表更花。
 */
@Composable
fun SpringStreamingText(
    text: String,
    isStreaming: Boolean,
    modifier: Modifier = Modifier,
    animateCursor: Boolean = true,
    // 自适应对齐：整屏只剩回答时居中，有用户消息时靠左（见 ConversationList 的 hasUserPrompt）
    textAlign: TextAlign = TextAlign.Start,
    // 正文档位默认 bodyMedium；192dp 空态问候卡会传入更小的紧凑档（见 EmptyStateLayout）
    bodyStyle: TextStyle = Wear.TextBody
) {
    // 增量清洗 + 记忆化：
    //  1) StreamMarkdownStripper 只处理新增的完整行（否则 2000 字回复每 32ms 全量重算是 O(n²)）；
    //  2) remember(text, isStreaming) 保证只有内容真的变了才重建 AnnotatedString。
    val stripper = remember { StreamingMarkdownStripper() }
    val cleanedText = remember(text, isStreaming) {
        stripper.strip(text, hideUnclosedTail = isStreaming)
    }

    // 光标不再呼吸：原来 cursorAlpha 是在组合期读的动画值，导致**每一帧**都重建一遍
    // AnnotatedString（450ms 呼吸 ≈ 60 次/秒），这是流式期间最没意义的开销。
    // 而且流式时文字本身每 32ms 就换一次，闪烁根本看不出来 —— 改为静止实心光标后，
    // 重建次数从 60/秒降到「每次文本更新 1 次」。
    val accent = Wear.Accent
    val annotated = remember(cleanedText, isStreaming, accent) {
        buildAnnotatedString {
            // 渲染前做最小 Markdown 清洗：成对强调标记与反引号不外露，流式未闭合标记不闪烁
            append(cleanedText)
            if (isStreaming) {
                withStyle(SpanStyle(color = accent)) {
                    append(" ▌")
                }
            }
        }
    }

    BasicText(
        modifier = modifier,
        text = annotated,
        style = bodyStyle.copy(textAlign = textAlign)
    )
}

/**
 * 用户输入气泡（右对齐 · Google M3E 方正实体容器 · 12dp×10dp 对称内边距）
 */
@Composable
fun UserChatBubble(
    modifier: Modifier = Modifier,
    transformation: SurfaceTransformation? = null,
    content: @Composable () -> Unit
) {
    val shape = RoundedCornerShape(
        topStart = 14.dp,
        topEnd = 14.dp,
        bottomEnd = 6.dp,
        bottomStart = 14.dp
    )
    val container = lerp(Wear.AccentSurface, MaterialTheme.colorScheme.secondaryContainer, 0.35f)
    Box(
        modifier = modifier
            .then(
                if (transformation != null) {
                    Modifier.graphicsLayer { with(transformation) { applyContainerTransformation() } }
                } else {
                    Modifier
                }
            )
            .clip(shape)
            .background(color = container, shape = shape)
            .padding(
                horizontal = ChatVisualMetrics.AgentCardHorizontalPaddingDp.dp,
                vertical = ChatVisualMetrics.AgentCardVerticalPaddingDp.dp
            )
    ) {
        content()
    }
}

/**
 * Agent 回复卡片：官方 Wear M3E Card（方正 14dp 容器 + Group 合缝 4dp + 12dp×10dp 对称内边距）。
 * 移除渐变背景与左侧 2dp 竖线，把最大横向宽度留给 Agent 正文。
 */
@Composable
fun AgentSquareBlurBox(
    modifier: Modifier = Modifier,
    borderColor: Color = Wear.Palette.Border,
    groupedWithPrevious: Boolean = false,
    groupedWithNext: Boolean = false,
    approvalVisualState: ApprovalVisualState = ApprovalVisualState.NONE,
    verticalPaddingDp: Float? = null,
    transformation: SurfaceTransformation? = null,
    content: @Composable () -> Unit
) {
    val seam = 4.dp
    val cardRadius = 14.dp
    val shape = RoundedCornerShape(
        topStart = if (groupedWithPrevious) seam else cardRadius,
        topEnd = if (groupedWithPrevious) seam else cardRadius,
        bottomStart = if (groupedWithNext) seam else cardRadius,
        bottomEnd = if (groupedWithNext) seam else cardRadius
    )
    val approvalBorder = if (approvalVisualState == ApprovalVisualState.NONE) {
        null
    } else {
        BorderStroke(1.dp, borderColor)
    }
    val containerColor = lerp(
        MaterialTheme.colorScheme.surfaceContainer,
        Wear.Palette.Surface,
        0.5f
    )

    val cardColors = CardDefaults.cardColors(
        containerColor = containerColor,
        contentColor = MaterialTheme.colorScheme.onSurface
    )
    val contentPadding = PaddingValues(
        horizontal = ChatVisualMetrics.AgentCardHorizontalPaddingDp.dp,
        vertical = (verticalPaddingDp ?: ChatVisualMetrics.AgentCardVerticalPaddingDp).dp
    )

    if (transformation != null) {
        Card(
            modifier = modifier.fillMaxWidth(),
            shape = shape,
            colors = cardColors,
            border = approvalBorder,
            contentPadding = contentPadding,
            transformation = transformation
        ) {
            content()
        }
    } else {
        Card(
            modifier = modifier.fillMaxWidth(),
            shape = shape,
            colors = cardColors,
            border = approvalBorder,
            contentPadding = contentPadding
        ) {
            content()
        }
    }
}

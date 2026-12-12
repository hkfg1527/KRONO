package com.example.myapplication.presentation.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.MaterialTheme
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.presentation.ui.OnboardingTimeline.Stage
import com.example.myapplication.presentation.ui.metrics.ScreenMetrics
import com.example.myapplication.presentation.ui.metrics.rememberScreenMetrics
import com.example.myapplication.presentation.ui.settings.LocalAnimationsEnabled
import com.example.myapplication.presentation.ui.settings.motionSpec
import com.example.myapplication.presentation.ui.theme.Wear
import com.example.myapplication.presentation.ui.theme.WearMaterialTheme
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** 引导页的一页文案：标题与说明都必须单行放得下对应屏幕尺寸的正文列。 */
internal data class OnboardingPage(
    val title: String,
    val description: String
)

/**
 * 引导页的纯逻辑：第几页、按钮文案、页码点状态。
 *
 * 五页各对应一条**真实存在**的手势：
 * 1. 长按主键 340ms 起录、松手发送 —— BottomInteractiveBlock 的长按计时器
 * 2. 轻触主键：恒为语音起录（文字输入由左翼一步打开）
 * 3. 主键上滑超过 28dp 进设置
 * 4. 主键横滑超过 18dp 弹开左右两翼（左翼打开输入框，右翼打开会话抽屉）
 * 5. 审批滑轨与表冠：单击拒绝，左滑到 85% 才放行
 */
internal object OnboardingPager {
    /** 页数：与页码点个数恒等，不允许各自漂移。 */
    const val PageCount = 5

    /** 五页文案：标题 ≤8 字、说明 ≤20 字，且说明单行适配 192dp 与 233dp/240dp 正文列。 */
    val Pages: List<OnboardingPage> = listOf(
        OnboardingPage(
            title = "按住说话",
            description = "试试长按，松手发送"
        ),
        OnboardingPage(
            title = "轻触主键",
            description = "轻点麦克风开始说话"
        ),
        OnboardingPage(
            title = "上滑设置",
            description = "从主键向上滑动"
        ),
        OnboardingPage(
            title = "横滑主键",
            description = "左边打字，右边管理"
        ),
        OnboardingPage(
            title = "操作审批",
            description = "左滑放行，点按拒绝"
        )
    )

    /** 跳过键文案。 */
    const val SkipLabel: String = "跳过"

    /** 翻页：末页不再前进。 */
    fun next(current: Int): Int = (current + 1).coerceIn(0, PageCount - 1)

    /** 是否已经是最后一页。 */
    fun isLast(index: Int): Boolean = index >= PageCount - 1

    /** 跳过入口是否出现：最后一页的按钮已经是"开始"，不再并排两个出口。 */
    fun canSkip(index: Int): Boolean = index in 0 until PageCount && !isLast(index)

    /** 页脚按钮文案：末页是"开始"，其余是"继续"。 */
    fun actionLabel(index: Int): String = if (isLast(index)) "开始" else "继续"

    /** 页码点是否点亮：只有当前页那一个点亮。 */
    fun isDotActive(dot: Int, page: Int): Boolean = dot == page
}

/** 按屏幕直径计算后的引导页几何规格表。 */
internal data class OnboardingLayoutSpec(
    val circleDiameterDp: Float,
    val contentWidthDp: Float,
    val titleWidthDp: Float,
    val illustrationDp: Float,
    val frameRadiusDp: Float,
    val titleLineDp: Float,
    val descriptionLineDp: Float,
    val descriptionFontSp: Float,
    val textGroupGapDp: Float,
    val footerGapDp: Float,
    val footerHeightDp: Float,
    val skipWidthDp: Float,
    val actionWidthDp: Float,
    val dotsWidthDp: Float,
    val dotsRowHeightDp: Float,
    val footerMiddleGapDp: Float,
    val footerWidthDp: Float,
    val bodyHeightDp: Float,
    val contentHeightDp: Float,
    val contentTopDp: Float,
    val contentCenterOffsetDp: Float,
    val illustrationTopDp: Float,
    val titleTopDp: Float,
    val descriptionTopDp: Float,
    val dotsTopDp: Float,
    val footerTopDp: Float
)

internal data class OnboardingLayoutRow(
    val name: String,
    val widthDp: Float,
    val heightDp: Float,
    val topDp: Float
)

/**
 * 引导页响应式双屏几何：所有尺寸按屏幕最小直径计算，192dp(384px) 与 233dp/240dp(480px) 均零裁切。
 */
internal object OnboardingGeometry {
    /** 紧凑手表直径（dp）：384px @2x（真源：[ScreenMetrics.CompactDiameterDp]）。 */
    const val CompactCircleDiameterDp = ScreenMetrics.CompactDiameterDp

    /** 默认参考直径（dp）：466px @2x，保持已有大屏比例基准（真源：[ScreenMetrics.ReferenceDiameterDp]）。 */
    const val CircleDiameterDp = ScreenMetrics.ReferenceDiameterDp

    /** 模拟器参考直径（dp）：480px @2x（真源：[ScreenMetrics.WideDiameterDp]）。 */
    const val EmulatedCircleDiameterDp = ScreenMetrics.WideDiameterDp

    const val EntryShiftDp = 4f
    val GapDp: Float = Wear.Space.Xs.value
    val DotSizeDp: Float = Wear.Space.Xs.value
    val DotsWidthDp: Float =
        DotSizeDp * OnboardingPager.PageCount + GapDp * (OnboardingPager.PageCount - 1).coerceAtLeast(0)
    val DotsRowHeightDp: Float = DotSizeDp

    private val defaultSpec: OnboardingLayoutSpec = layoutFor(CircleDiameterDp)

    val ContentWidthDp: Float = defaultSpec.contentWidthDp
    val IllustrationDp: Float = defaultSpec.illustrationDp
    val TitleLineDp: Float = defaultSpec.titleLineDp
    val DescriptionLineDp: Float = defaultSpec.descriptionLineDp
    val TextGroupGapDp: Float = defaultSpec.textGroupGapDp
    val FooterGapDp: Float = defaultSpec.footerGapDp
    val FrameRadiusDp: Float = defaultSpec.frameRadiusDp
    val FooterHeightDp: Float = defaultSpec.footerHeightDp
    val SkipWidthDp: Float = defaultSpec.skipWidthDp
    val ActionWidthDp: Float = defaultSpec.actionWidthDp
    val FooterMiddleGapDp: Float = defaultSpec.footerMiddleGapDp
    val FooterWidthDp: Float = defaultSpec.footerWidthDp
    val BodyHeightDp: Float = defaultSpec.bodyHeightDp
    val ContentHeightDp: Float = defaultSpec.contentHeightDp
    val ContentTopDp: Float = defaultSpec.contentTopDp
    val ContentCenterOffsetDp: Float = defaultSpec.contentCenterOffsetDp
    val IllustrationTopDp: Float = defaultSpec.illustrationTopDp
    val TitleTopDp: Float = defaultSpec.titleTopDp
    val DescriptionTopDp: Float = defaultSpec.descriptionTopDp
    val DotsTopDp: Float = defaultSpec.dotsTopDp
    val FooterTopDp: Float = defaultSpec.footerTopDp

    /**
     * 按当前圆屏直径生成整套不越界布局参数：
     * - diameter <= 192dp：紧缩示意(56dp)、页脚间距(12dp)与行高，使角点半径 <= 92.91dp (< 96dp)；
     * - diameter >= 233dp：完整保留 96dp 示意与 176dp 正文列，角点半径 <= 114.40dp (< 116.5dp)；
     * - 中间尺寸线性插值，凸圆弦约束自然全部满足。
     */
    fun layoutFor(circleDiameterDp: Float): OnboardingLayoutSpec {
        // 直径夹取与 0..1 插值位置都由唯一真源给出（ScreenMetrics.onboardingProgress）
        val metrics = ScreenMetrics.of(circleDiameterDp, circleDiameterDp)
        val safeDiameter = metrics.circleDiameterDp
        val t = metrics.onboardingProgress

        val illustrationDp = lerp(56f, 96f, t)
        val frameRadiusDp = lerp(24f, 40f, t)
        val titleWidthDp = lerp(152f, 176f, t)
        val contentWidthDp = lerp(160f, 176f, t)
        val titleLineDp = lerp(22f, 24f, t)
        val descriptionLineDp = lerp(18f, 20f, t)
        val descriptionFontSp = lerp(14f, 15f, t)
        val textGroupGapDp = lerp(2f, Wear.Space.Xs.value, t)
        val footerGapDp = lerp(4f, Wear.Space.Sm.value, t)
        val skipWidthDp = Wear.Size.Touch.value
        val actionWidthDp = 48f
        val footerHeightDp = Wear.Size.Touch.value
        val fullMiddleGap = GapDp + DotsWidthDp + GapDp
        val footerMiddleGapDp = lerp(12f, fullMiddleGap, t)
        val footerWidthDp = skipWidthDp + footerMiddleGapDp + actionWidthDp
        val bodyHeightDp = illustrationDp + titleLineDp + descriptionLineDp
        val contentHeightDp =
            bodyHeightDp + textGroupGapDp + DotsRowHeightDp + footerGapDp + footerHeightDp
        val contentTopDp = lerp(-75f, -106f, t)
        val contentCenterOffsetDp = contentTopDp + contentHeightDp / 2f
        val illustrationTopDp = contentTopDp
        val titleTopDp = illustrationTopDp + illustrationDp
        val descriptionTopDp = titleTopDp + titleLineDp
        val dotsTopDp = descriptionTopDp + descriptionLineDp + textGroupGapDp
        val footerTopDp = dotsTopDp + DotsRowHeightDp + footerGapDp

        return OnboardingLayoutSpec(
            circleDiameterDp = safeDiameter,
            contentWidthDp = contentWidthDp,
            titleWidthDp = titleWidthDp,
            illustrationDp = illustrationDp,
            frameRadiusDp = frameRadiusDp,
            titleLineDp = titleLineDp,
            descriptionLineDp = descriptionLineDp,
            descriptionFontSp = descriptionFontSp,
            textGroupGapDp = textGroupGapDp,
            footerGapDp = footerGapDp,
            footerHeightDp = footerHeightDp,
            skipWidthDp = skipWidthDp,
            actionWidthDp = actionWidthDp,
            dotsWidthDp = DotsWidthDp,
            dotsRowHeightDp = DotsRowHeightDp,
            footerMiddleGapDp = footerMiddleGapDp,
            footerWidthDp = footerWidthDp,
            bodyHeightDp = bodyHeightDp,
            contentHeightDp = contentHeightDp,
            contentTopDp = contentTopDp,
            contentCenterOffsetDp = contentCenterOffsetDp,
            illustrationTopDp = illustrationTopDp,
            titleTopDp = titleTopDp,
            descriptionTopDp = descriptionTopDp,
            dotsTopDp = dotsTopDp,
            footerTopDp = footerTopDp
        )
    }

    /** 提取某套布局规格下的全部 5 行边界，用于单测零裁切校验。 */
    fun rowsFor(spec: OnboardingLayoutSpec): List<OnboardingLayoutRow> = listOf(
        OnboardingLayoutRow("示意图", spec.illustrationDp, spec.illustrationDp, spec.illustrationTopDp),
        OnboardingLayoutRow("标题", spec.titleWidthDp, spec.titleLineDp, spec.titleTopDp),
        OnboardingLayoutRow("说明", spec.contentWidthDp, spec.descriptionLineDp, spec.descriptionTopDp),
        OnboardingLayoutRow("页码点", spec.dotsWidthDp, spec.dotsRowHeightDp, spec.dotsTopDp),
        OnboardingLayoutRow("页脚", spec.footerWidthDp, spec.footerHeightDp, spec.footerTopDp)
    )

    /** 矩形最远角点到圆心的距离。 */
    fun farthestCornerRadiusDp(widthDp: Float, heightDp: Float, topDp: Float): Float {
        val halfWidth = widthDp / 2f
        val farY = maxOf(abs(topDp), abs(topDp + heightDp))
        return sqrt(halfWidth * halfWidth + farY * farY)
    }

    /** 整块是否落在圆内。 */
    fun fitsInCircle(
        widthDp: Float,
        heightDp: Float,
        topDp: Float,
        circleDiameterDp: Float = CircleDiameterDp
    ): Boolean = farthestCornerRadiusDp(widthDp, heightDp, topDp) <= circleDiameterDp / 2f

    private fun lerp(start: Float, stop: Float, fraction: Float): Float =
        start + (stop - start) * fraction
}

/**
 * 引导页：彩点汇聚、声波变为主键，随后展示五页手势教学。
 */
@Composable
fun OnboardingScreen(
    modifier: Modifier = Modifier,
    preferences: AgentPreferences,
    onFinish: () -> Unit
) {
    // 圆屏直径只从唯一真源来：短边、且不低于最窄真实圆屏（192dp）
    val screenDiameterDp = rememberScreenMetrics().circleDiameterDp
    val layout = remember(screenDiameterDp) { OnboardingGeometry.layoutFor(screenDiameterDp) }

    val animationsEnabled = LocalAnimationsEnabled.current
    var inGuide by remember(animationsEnabled) { mutableStateOf(!animationsEnabled) }
    var page by remember { mutableIntStateOf(0) }
    var rehearsal by remember(page) { mutableIntStateOf(0) }
    val spacing = remember { preferences.matrixSpacingDp }
    val allowThreshold = remember { preferences.approvalAllowThreshold }
    val introProgress = remember { Animatable(0f) }
    val finishOnboarding: () -> Unit = {
        preferences.hasCompletedOnboarding = true
        onFinish()
    }
    LaunchedEffect(animationsEnabled) {
        if (animationsEnabled) {
            introProgress.snapTo(0f)
            introProgress.animateTo(1f, tween(OnboardingTimeline.durationMs(true), easing = LinearEasing))
            inGuide = true
        }
    }

    WearMaterialTheme {
        Box(
            modifier = modifier
                .fillMaxSize()
                .background(Wear.Palette.Bg)
        ) {
            // 突出点阵的新手引导主角场：随页次产生波纹/气流/左右展开脉冲
            if (inGuide) OnboardingMatrixBackdrop(
                activePage = page,
                gridSpacingDp = spacing,
                rehearsal = rehearsal,
                animationsEnabled = animationsEnabled,
                modifier = Modifier.fillMaxSize(),
            )
            AnimatedContent(
                targetState = inGuide,
                transitionSpec = {
                    (
                        fadeIn(motionSpec(animationsEnabled, Wear.Motion.page())) +
                            slideInVertically(
                                animationSpec = motionSpec(animationsEnabled, Wear.Motion.page()),
                                initialOffsetY = { fullHeight ->
                                    (fullHeight * OnboardingGeometry.EntryShiftDp /
                                        layout.bodyHeightDp).toInt()
                                }
                            )
                        ) togetherWith fadeOut(motionSpec(animationsEnabled, Wear.Motion.page()))
                },
                label = "onboardingStage"
            ) { inTutorial ->
                Box(modifier = Modifier.fillMaxSize()) stage@{
                    if (!inTutorial) {
                        IntroTheaterBody({ introProgress.value }, layout, spacing, finishOnboarding)
                        return@stage
                    }
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .offset(y = layout.contentCenterOffsetDp.dp)
                            .width(layout.contentWidthDp.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(layout.bodyHeightDp.dp),
                            contentAlignment = Alignment.TopCenter
                        ) {
                            AnimatedContent(
                                targetState = page,
                                transitionSpec = {
                                    (
                                        fadeIn(motionSpec(animationsEnabled, Wear.Motion.page())) +
                                            slideInVertically(
                                                animationSpec = motionSpec(animationsEnabled, Wear.Motion.page()),
                                                initialOffsetY = { fullHeight ->
                                                    (fullHeight * OnboardingGeometry.EntryShiftDp /
                                                        layout.bodyHeightDp).toInt()
                                                }
                                            )
                                        ) togetherWith fadeOut(motionSpec(animationsEnabled, Wear.Motion.page()))
                                },
                                label = "onboardingPage"
                            ) { current ->
                                PageBody(current, layout, allowThreshold) { rehearsal++ }
                            }
                        }

                        Spacer(Modifier.height(layout.textGroupGapDp.dp))
                        PageDots(page = page, layout = layout)
                        Spacer(Modifier.height(layout.footerGapDp.dp))

                        OnboardingFooter(
                            page = page,
                            layout = layout,
                            onSkip = finishOnboarding,
                            onAction = {
                                if (OnboardingPager.isLast(page)) {
                                    finishOnboarding()
                                } else {
                                    page = OnboardingPager.next(page)
                                }
                            }
                        )
                    }
                }
            }
        }
    }
}

/** 圆屏开场与首页共用麦克风造型。 */
@Composable
private fun IntroTheaterBody(
    progress: () -> Float,
    layout: OnboardingLayoutSpec,
    spacing: Float,
    onSkip: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val colors = remember {
        listOf(Color(0xFFA4C6FF), Color(0xFFFFB2CC), Color(0xFFFFD878), Color(0xFF82E5C0))
    }
    val diameter = layout.circleDiameterDp
    val tile = remember { Path() }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        WelcomeMatrix(progress, spacing)
        Canvas(Modifier.fillMaxSize()) {
            val p = progress()
            val d = size.minDimension
            val bloom = Stage.Bloom.at(p)
            val mic = Stage.Mic.at(p)
            val brand = Stage.Brand.at(p)
            val bottom = Offset(center.x, size.height - ScreenMetrics.MatrixMicOriginOffsetDp.dp.toPx())
            val logo = center - Offset(0f, d * 0.12f)
            val hub = center + (bottom - center) * mic + (logo - bottom) * brand
            // 四个容器共用一组中心、长宽和角半径。大色块 → 花瓣 → 声波 → 主键 → 标志。
            for (i in 0 until OnboardingTimeline.TileCount) {
                val gather = Stage.Gather.at(p - i * 0.012f)
                val wave = Stage.Wave.at(p - i * 0.006f)
                val a = (i * 90f + 45f + 134f * bloom + 12f * p) * PI.toFloat() / 180f
                val radial = Offset(cos(a), sin(a))
                val axis = center + radial * d * (0.76f - 0.48f * gather - 0.09f * bloom)
                val bar = center + Offset((i - 1.5f) * 0.155f * d, 0f)
                val rhythm = 0.5f + 0.5f * sin(54f * p - i * 1.6f)
                val point = (axis + (bar - axis) * wave) * (1f - mic) +
                    (hub + radial * (d * 0.083f * brand)) * mic
                val width = d * ((0.385f - 0.108f * bloom - 0.157f * wave) * (1f - mic) + 0.118f * brand)
                val height = d * ((0.385f + 0.056f * bloom + wave * (0.34f * rhythm - 0.29f)) *
                    (1f - mic) + 0.146f * brand)
                if (width < 0.1f) continue
                val radius = minOf(width, height) * 0.5f
                val small = CornerRadius(radius * (0.18f + 0.82f * wave * (1f - brand)))
                val large = CornerRadius(radius)
                val rect = androidx.compose.ui.geometry.Rect(
                    point - Offset(width / 2f, height / 2f), Size(width, height)
                )
                tile.reset()
                tile.addRoundRect(RoundRect(rect, large, small, large, large))
                val tilt = (i * 90f + 134f * bloom + 12f * p) * (1f - wave) +
                    (i * 90f + 56f) * brand
                rotate(tilt, point) { drawPath(tile, colors[i]) }
            }
            val r = 23.dp.toPx() * mic * (1f - brand)
            if (r > 0.5f) {
                drawCircle(Color.White, r, hub)
                drawMicrophone(hub, r, Color.Black.copy(alpha = mic * (1f - brand)))
            }
        }
        WelcomeBubble("你好", 0.13f, -0.18f, diameter,
            scheme.primaryContainer, scheme.onPrimaryContainer) {
            Stage.Greeting.at(progress()) * (1f - Stage.Brand.at(progress()))
        }
        WelcomeBubble("我在，想聊什么？", -0.04f, 0.015f, diameter,
            scheme.surfaceContainerHigh, scheme.onSurface) {
            Stage.Reply.at(progress()) * (1f - Stage.Brand.at(progress()))
        }
        BasicText(
            OnboardingTimeline.ProjectName,
            style = Wear.TextTitle.copy(fontSize = 21.sp, color = Color.White, fontWeight = FontWeight.SemiBold),
            maxLines = 1,
            modifier = Modifier.offset(y = (diameter * 0.135f).dp).graphicsLayer {
                val shown = Stage.Brand.at(progress())
                alpha = shown
                translationY = (1f - shown) * 18.dp.toPx()
                scaleX = 0.85f + shown * 0.15f
                scaleY = scaleX
            },
        )
        Box(Modifier.offset(y = (-diameter * 0.36f).dp)) { IntroSkipFooter(layout, onSkip) }
    }
}

@Composable
private fun WelcomeBubble(
    text: String, x: Float, y: Float, diameter: Float, bg: Color, ink: Color, reveal: () -> Float,
) {
    // 气泡由圆形起点展开。只改变背景轮廓，字形始终等比。
    Box(
        modifier = Modifier.offset(x = (diameter * x).dp, y = (diameter * y).dp),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.matchParentSize()) {
            val t = reveal()
            val h = size.height * (0.64f + 0.36f * t)
            val w = h + (size.width - h) * t
            val radius = h * (0.5f - 0.11f * t)
            drawRoundRect(bg.copy(alpha = t), Offset((size.width - w) / 2f, (size.height - h) / 2f),
                Size(w, h), CornerRadius(radius))
        }
        BasicText(text, style = Wear.TextBody.copy(color = ink, fontSize = 13.sp),
            maxLines = 1, modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp)
                .graphicsLayer { alpha = ((reveal() - 0.6f) / 0.4f).coerceIn(0f, 1f) })
    }
}

@Composable
private fun WelcomeMatrix(progress: () -> Float, spacing: Float) {
    val p = progress()
    if (p < 0.46f) return
    UnifiedMatrixCanvas(
        modifier = Modifier.fillMaxSize().graphicsLayer {
            alpha = Stage.Mic.at(progress()) * (1f - 0.72f * Stage.Brand.at(progress()))
        },
        gridSpacingDp = spacing,
        shockwaveProgress = Stage.Ripple.at(p),
        keyPressAmplitude = sin(Stage.Ripple.at(p) * PI).toFloat(),
    )
}

private fun DrawScope.drawMicrophone(c: Offset, r: Float, ink: Color) {
    drawLine(ink, c - Offset(0f, 0.39f * r), c, 0.38f * r, StrokeCap.Round)
    drawArc(ink, 0f, 180f, false, c - Offset(r * 0.37f, r * 0.37f),
        Size(0.74f * r, 0.74f * r), style = Stroke(r * 0.105f, cap = StrokeCap.Round))
    drawLine(ink, c + Offset(0f, 0.37f * r), c + Offset(0f, 0.57f * r), r * 0.105f, StrokeCap.Round)
}

@Composable
private fun OnboardingMatrixBackdrop(
    activePage: Int,
    gridSpacingDp: Float,
    rehearsal: Int,
    animationsEnabled: Boolean,
    modifier: Modifier = Modifier,
) {
    if (!animationsEnabled) return
    val pulse = remember(activePage, rehearsal) { Animatable(0f) }
    LaunchedEffect(pulse) {
        pulse.animateTo(1f, tween(780, easing = LinearEasing))
    }
    UnifiedMatrixCanvas(
        modifier = modifier.graphicsLayer { alpha = 0.27f },
        gridSpacingDp = gridSpacingDp,
        shockwaveProgress = pulse.value,
    )
}

@Composable
private fun IntroSkipFooter(layout: OnboardingLayoutSpec, onSkip: () -> Unit) {
    Row(
        modifier = Modifier
            .width(layout.footerWidthDp.dp)
            .height(layout.footerHeightDp.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        val skipLabel = OnboardingPager.SkipLabel
        Box(
            modifier = Modifier
                .width(layout.skipWidthDp.dp)
                .fillMaxHeight()
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.65f))
                .clickable(onClickLabel = skipLabel, role = Role.Button, onClick = onSkip)
                .semantics { contentDescription = skipLabel },
            contentAlignment = Alignment.Center
        ) {
            BasicText(
                text = skipLabel,
                style = Wear.TextCaption,
                maxLines = 1
            )
        }
    }
}

/** 单页正文：几何色块拼接舞台 + 精简标题与说明。 */
@Composable
private fun PageBody(page: Int, layout: OnboardingLayoutSpec, threshold: Float, onPractice: () -> Unit) {
    val copy = OnboardingPager.Pages[page]
    var feedback by remember(page) { mutableStateOf<String?>(null) }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        ColorBlockCluster(page, layout, threshold) {
            feedback = it
            onPractice()
        }
        // 宽高都钉死成几何表里的数值：排版实测高矮与"落在圆周内"的判据是同一组数字
        BasicText(
            text = copy.title,
            modifier = Modifier
                .width(layout.titleWidthDp.dp)
                .height(layout.titleLineDp.dp),
            style = Wear.TextTitle.copy(
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        BasicText(
            text = feedback ?: copy.description,
            modifier = Modifier
                .width(layout.contentWidthDp.dp)
                .height(layout.descriptionLineDp.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
            style = Wear.TextBody.copy(
                fontSize = layout.descriptionFontSp.sp,
                color = Wear.Palette.TextSecondary.copy(alpha = if (feedback == null) 0.90f else 1f),
                textAlign = TextAlign.Center
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * 页脚：[跳过] …… [继续/开始]，采用 Material You 莫奈主键色块胶囊。
 */
@Composable
private fun OnboardingFooter(
    page: Int,
    layout: OnboardingLayoutSpec,
    onSkip: () -> Unit,
    onAction: () -> Unit
) {
    val pillBg = MaterialTheme.colorScheme.primary
    val pillFg = MaterialTheme.colorScheme.onPrimary
    val skipBg = MaterialTheme.colorScheme.surfaceContainerHigh
    Row(
        modifier = Modifier
            .width(if (OnboardingPager.isLast(page)) layout.actionWidthDp.dp else layout.footerWidthDp.dp)
            .height(layout.footerHeightDp.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        if (OnboardingPager.canSkip(page)) {
            val skipLabel = OnboardingPager.SkipLabel
            Box(
                modifier = Modifier
                    .width(layout.skipWidthDp.dp)
                    .fillMaxHeight()
                    .clip(CircleShape)
                    .background(skipBg)
                    .clickable(onClickLabel = skipLabel, role = Role.Button, onClick = onSkip)
                    .semantics { contentDescription = skipLabel },
                contentAlignment = Alignment.Center
            ) {
                BasicText(
                    text = skipLabel,
                    style = Wear.TextCaption,
                    maxLines = 1
                )
            }
        } else {
            Spacer(Modifier.width(0.dp))
        }

        val actionLabel = OnboardingPager.actionLabel(page)
        Box(
            modifier = Modifier
                .width(layout.actionWidthDp.dp)
                .fillMaxHeight()
                .clip(CircleShape)
                .clickable(onClickLabel = actionLabel, role = Role.Button, onClick = onAction)
                .semantics { contentDescription = actionLabel },
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .width(layout.actionWidthDp.dp)
                    .height(40.dp)
                    .clip(RoundedCornerShape(Wear.Radius.Pill))
                    .background(pillBg),
                contentAlignment = Alignment.Center
            ) {
                BasicText(
                    text = actionLabel,
                    style = Wear.TextCaption.copy(
                        color = pillFg,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    maxLines = 1
                )
            }
        }
    }
}

/**
 * 五个页码点：只有当前页点亮，与点阵几何语言统一。
 */
@Composable
private fun PageDots(page: Int, layout: OnboardingLayoutSpec) {
    val activeColor = MaterialTheme.colorScheme.primary
    Row(
        modifier = Modifier
            .width(layout.dotsWidthDp.dp)
            .height(layout.dotsRowHeightDp.dp)
            .semantics {
                contentDescription = "第 ${page + 1} 页，共 ${OnboardingPager.PageCount} 页"
            },
        horizontalArrangement = Arrangement.spacedBy(OnboardingGeometry.GapDp.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        repeat(OnboardingPager.PageCount) { index ->
            val active = OnboardingPager.isDotActive(index, page)
            Box(
                modifier = Modifier
                    .size(OnboardingGeometry.DotSizeDp.dp)
                    .graphicsLayer { scaleX = if (active) 1.75f else 0.78f }
                    .clip(CircleShape)
                    .background(
                        if (active) activeColor else Wear.Palette.TextMuted
                    )
            )
        }
    }
}

/** 只在练习控件里起手。实际操作控制形变进度，松手后由 M3E 弹簧完成剩余行程。 */
@Composable
private fun ColorBlockCluster(
    page: Int,
    layout: OnboardingLayoutSpec,
    threshold: Float,
    onFeedback: (String?) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val enabled = LocalAnimationsEnabled.current
    val motion = MaterialTheme.motionScheme
    val latestFeedback by rememberUpdatedState(onFeedback)
    var pressed by remember(page) { mutableStateOf(false) }
    var travel by remember(page) { mutableFloatStateOf(0f) }
    var active by remember(page) { mutableStateOf(false) }
    var selected by remember(page) { mutableIntStateOf(0) }
    val hold = remember(page) { Animatable(0f) }
    LaunchedEffect(pressed) {
        hold.snapTo(0f)
        if (pressed && page == 0 && enabled) {
            hold.animateTo(1f, tween(OnboardingPractice.HoldMs, easing = LinearEasing))
        }
    }
    val fraction by animateFloatAsState(
        targetValue = when {
            pressed && page >= 2 -> travel
            active || (pressed && page <= 1) -> 1f
            else -> 0f
        },
        animationSpec = motionSpec(enabled && !(pressed && page >= 2), motion.defaultSpatialSpec<Float>()),
        label = "practiceContainer",
    )
    val accent = when (page) {
        0, 3 -> scheme.primary
        1, 4 -> scheme.tertiary
        else -> scheme.secondary
    }
    val ink = when (page) {
        0, 3 -> scheme.onPrimary
        1, 4 -> scheme.onTertiary
        else -> scheme.onSecondary
    }
    val desc = OnboardingPager.Pages[page].description
    val width = when {
        page == 4 -> OnboardingPractice.TrackDp
        active && page == 3 -> 132f
        active && page == 2 -> 96f
        else -> 56f
    }
    Box(
        modifier = Modifier.fillMaxWidth().height(layout.illustrationDp.dp),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(
            Modifier.width(width.dp).height(56.dp)
                .semantics {
                    contentDescription = desc
                    if (page == 1 || page == 4) onClick {
                        active = page == 1 && !active
                        latestFeedback(if (active) "再点一次结束练习" else if (page == 4) "已练习拒绝" else desc)
                        true
                    }
                }
                .pointerInput(page, threshold) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        val start = down.position
                        val startSide = (start.x - size.width / 2f) / density
                        pressed = true
                        travel = if (active) 1f else 0f
                        try {
                            while (true) {
                                val change = awaitPointerEvent().changes.singleOrNull() ?: break
                                if (change.id != down.id || change.isConsumed) break
                                val delta = change.position - start
                                val dx = delta.x / density
                                val dy = delta.y / density
                                val tap = abs(dx) < 12f && abs(dy) < 12f
                                val ms = change.uptimeMillis - down.uptimeMillis
                                if (page >= 2 && !(active && tap)) {
                                    travel = OnboardingPractice.travel(page, dx, dy)
                                }
                                change.consume()
                                if (change.pressed) continue
                                val result = OnboardingPractice.feedback(page, dx, dy, ms, threshold)
                                when {
                                    page == 2 && active && tap -> {
                                        if (startSide < -16f) {
                                            active = false
                                            latestFeedback(null)
                                        } else {
                                            selected = 1 - selected
                                            latestFeedback(if (selected == 1) "练习开关已打开" else "练习开关已关闭")
                                        }
                                    }
                                    page == 3 && active && tap -> {
                                        selected = when {
                                            startSide < -22f -> -1
                                            startSide > 22f -> 1
                                            else -> 0
                                        }
                                        active = selected != 0
                                        latestFeedback(when (selected) {
                                            -1 -> "左键打开文字输入"
                                            1 -> "右键管理模型与会话"
                                            else -> null
                                        })
                                    }
                                    result == null -> {
                                        active = false
                                        latestFeedback(if (page == 0) "按住直到圆环亮起" else "再试一次")
                                    }
                                    page == 1 -> {
                                        active = !active
                                        latestFeedback(if (active) "模拟录音中，再点结束" else "录音练习已结束")
                                    }
                                    page == 2 -> {
                                        active = true
                                        latestFeedback("试试开关，点箭头返回")
                                    }
                                    page == 3 -> {
                                        selected = 0
                                        active = true
                                        latestFeedback("点两侧按钮试试")
                                    }
                                    else -> {
                                        active = page == 4 && dx < -22f
                                        latestFeedback(result)
                                    }
                                }
                                break
                            }
                        } finally {
                            pressed = false
                        }
                    }
                },
        ) {
            val t = fraction.coerceIn(0f, 1f)
            val u = 1.dp.toPx()
            fun pt(x: Float, y: Float) = center + Offset(x * u, y * u)
            fun line(a: Offset, b: Offset, w: Float, color: Color) =
                drawLine(color, a, b, w * u, StrokeCap.Round)
            fun disc(x: Float, radius: Float, color: Color) = drawCircle(color, radius * u, pt(x, 0f))
            fun check(c: Offset, tint: Color) {
                line(c + Offset(-7f, 0f) * u, c + Offset(-2f, 5f) * u, 2.5f, tint)
                line(c + Offset(-2f, 5f) * u, c + Offset(7f, -5f) * u, 2.5f, tint)
            }
            when (page) {
                0, 1 -> {
                    val w = 40f + 46f * t
                    val cr = (20f - 6f * t) * u
                    drawRoundRect(accent, pt(-w / 2f, -20f), Size(w * u, 40f * u), CornerRadius(cr))
                    if (t < 0.5f) {
                        drawMicrophone(center, 19f * u, ink)
                    } else {
                        for (i in -3..3) {
                            val h = 3f + (10f - abs(i) * 2f) *
                                (0.7f + 0.3f * cos(hold.value * 10f + i))
                            line(pt(i * 6f, -h), pt(i * 6f, h), 3f, ink)
                        }
                    }
                    if (page == 0 && pressed) {
                        drawArc(scheme.primary, -90f, 360f * (if (enabled) hold.value else 1f), false,
                            pt(-48f, -25f), Size(96f * u, 50f * u), style = Stroke(2f * u, cap = StrokeCap.Round))
                    }
                    if (page == 1 && active) {
                        disc(-31f, 3f, ink)
                        drawRoundRect(ink, pt(25f, -5f), Size(10f * u, 10f * u), CornerRadius(2f * u))
                    }
                }
                2 -> {
                    val w = 40f + t * 52f
                    val y = 6f * (1f - t)
                    drawRoundRect(accent, pt(-w / 2f, y - 20f), Size(w * u, 40f * u),
                        CornerRadius((20f - 6f * t) * u))
                    if (t < 0.65f) {
                        drawMicrophone(pt(0f, y), 18f * u, ink)
                        for (s in listOf(-1, 1)) line(pt(s * 5f, -18f), pt(0f, -23f), 2f, accent)
                    } else {
                        for (s in listOf(-1, 1)) line(pt(-25f, s * 6f), pt(-31f, 0f), 2.5f, ink)
                        line(pt(3f, 0f), pt(22f, 0f), 24f, ink.copy(alpha = if (selected == 1) 1f else 0.36f))
                        disc(if (selected == 1) 22f else 3f, 9f, if (selected == 1) accent else ink)
                    }
                }
                3 -> {
                    if (t < 0.1f) for (s in listOf(-1, 1)) {
                        for (j in listOf(-1, 1)) line(pt(31f * s, 4f * j), pt(35f * s, 0f), 2f, accent)
                    }
                    val reach = 44f * t
                    for (s in listOf(-1, 1)) {
                        val x = s * reach
                        val chosen = selected == s
                        disc(x, 18f, if (chosen) scheme.tertiary else scheme.surfaceContainerHigh)
                        val tint = if (chosen) scheme.onTertiary else scheme.onSurface
                        for (i in -1..1) {
                            if (s == 1) line(pt(x - 6f, i * 4f), pt(x + 6f, i * 4f), 1.7f, tint)
                            else for (j in -1..1) drawCircle(tint, 1.4f * u, pt(x + j * 5f, i * 4f))
                        }
                    }
                    disc(0f, 20f, accent)
                    drawMicrophone(center, 18f * u, ink)
                }
                else -> {
                    val x = 28f - 56f * t
                    line(pt(-28f, 0f), pt(28f, 0f), 40f, scheme.surfaceContainerHigh)
                    line(pt(28f, 0f), pt(x, 0f), 40f, accent.copy(alpha = 0.27f))
                    disc(x, 19f, accent)
                    if (t >= threshold) check(pt(x, 0f), ink)
                    else for (s in listOf(-1, 1)) line(pt(x + 3f, s * 6f), pt(x - 4f, 0f), 2.6f, ink)
                }
            }
        }
    }
}

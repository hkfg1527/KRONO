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
import androidx.wear.compose.material3.ColorScheme
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.MotionScheme
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.presentation.ui.OnboardingTimeline.Stage
import com.example.myapplication.presentation.ui.metrics.ScreenMetrics
import com.example.myapplication.presentation.ui.metrics.rememberScreenMetrics
import com.example.myapplication.presentation.ui.settings.LocalAnimationsEnabled
import com.example.myapplication.presentation.ui.settings.motionSpec
import com.example.myapplication.presentation.ui.theme.Wear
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

    val replay = remember { preferences.hasWatchedIntro }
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
    androidx.activity.compose.BackHandler(enabled = !replay && !inGuide) {}
    LaunchedEffect(animationsEnabled) {
        if (animationsEnabled) {
            introProgress.snapTo(0f)
            introProgress.animateTo(1f, tween(OnboardingTimeline.durationMs(true), easing = LinearEasing))
            preferences.hasWatchedIntro = true
            inGuide = true
        }
    }

    MaterialTheme(colorScheme = remember { ColorScheme() }, motionScheme = MotionScheme.expressive()) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
        ) {
            // 突出点阵的新手引导主角场：随页次产生波纹/气流/左右展开脉冲
            if (inGuide) OnboardingMatrixBackdrop(
                activePage = page,
                gridSpacingDp = spacing,
                rehearsal = rehearsal,
                animationsEnabled = animationsEnabled,
                modifier = Modifier.fillMaxSize(),
            )
            if (!inGuide) {
                IntroTheaterBody({ introProgress.value }, layout, spacing, if (replay) finishOnboarding else null)
            } else {
                // 上一帧的徽章已经落在首课主键上。只让新文案和页脚入场，主键不叠画。
                val reveal = remember { Animatable(if (animationsEnabled) 0f else 1f) }
                val effects = MaterialTheme.motionScheme
                LaunchedEffect(reveal) {
                    if (animationsEnabled) reveal.animateTo(1f, effects.defaultEffectsSpec())
                }
                val appear = Modifier.graphicsLayer {
                    alpha = reveal.value
                    translationY = (1f - reveal.value) * 5.dp.toPx()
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
                            PageBody(current, layout, allowThreshold, appear) { rehearsal++ }
                        }
                    }

                    Spacer(Modifier.height(layout.textGroupGapDp.dp))
                    Column(appear, horizontalAlignment = Alignment.CenterHorizontally) {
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
    onSkip: (() -> Unit)?,
) {
    val scheme = MaterialTheme.colorScheme
    val artwork = remember(scheme) { WelcomeArtwork(scheme) }
    val diameter = layout.circleDiameterDp
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        WelcomeMatrix(progress, spacing)
        Canvas(Modifier.fillMaxSize()) {
            with(artwork) { paint(progress(), layout) }
        }
        WelcomeCard("帮我校准时间", 0.055f, -0.18f, diameter,
            scheme.primaryContainer, scheme.onPrimaryContainer, Stage.Greeting, progress)
        WelcomeCard("Root 自动校时", -0.045f, 0.025f, diameter,
            scheme.secondaryContainer, scheme.onSecondaryContainer, Stage.Reply, progress)
        BasicText(
            OnboardingTimeline.ProjectName,
            style = Wear.TextTitle.copy(fontSize = 21.sp, color = scheme.onBackground, fontWeight = FontWeight.SemiBold),
            maxLines = 1,
            modifier = Modifier.offset(y = (diameter * 0.135f).dp).graphicsLayer {
                val shown = Stage.Title.at(progress())
                val dock = Stage.Dock.at(progress())
                alpha = (shown * 4f).coerceAtMost(1f) * (1f - dock * dock)
                val spring = Stage.Title.bounce(progress())
                translationY = (1f - spring) * 18.dp.toPx()
                scaleX = 0.72f + spring * 0.28f
                scaleY = scaleX
                rotationX = -52f * (1f - spring)
                cameraDistance = 16f * density
            },
        )
        BasicText(
            "腕上独立智能体",
            style = Wear.TextBody.copy(fontSize = 12.sp, color = scheme.primary),
            modifier = Modifier.offset(y = (diameter * 0.245f).dp).graphicsLayer {
                val enter = Stage.Title.at(progress() - 0.026f)
                alpha = (enter * 4f).coerceAtMost(1f) * (1f - Stage.Dock.at(progress()))
                translationY = 10.dp.toPx() * (1f - OnboardingTimeline.pop(enter))
            },
        )
        // 主键起跳前把跳过入口交给底部，保留整个动画的可操作性。
        if (onSkip == null) return@Box
        val lowerSkip by remember { androidx.compose.runtime.derivedStateOf { progress() >= 0.833f } }
        Box(Modifier.offset(y = (diameter * if (lowerSkip) 0.366f else -0.36f).dp)
            .graphicsLayer {
                val visible = (abs(progress() - 0.833f) / 0.014f).coerceIn(0f, 1f)
                alpha = visible * (1f - Stage.Dock.at(progress()))
                scaleX = OnboardingTimeline.pop(visible)
                scaleY = scaleX
            }) {
            IntroSkipFooter(layout, onSkip)
        }
    }
}

/** 动画只读取 Wear Material 3 默认色槽，空间运动共用一条欠阻尼响应。 */
private class WelcomeArtwork(private val scheme: ColorScheme) {
    private val primary = scheme.primary
    private val onPrimary = scheme.onPrimary
    private val secondary = scheme.secondary
    private val tertiary = scheme.tertiary
    private val strapColor = scheme.primaryContainer
    private val fills = arrayOf(primary, secondary, tertiary, scheme.primaryDim)
    private val starts = arrayOf(IntroContour.Clover, IntroContour.SoftBurst, IntroContour.Gem, IntroContour.Bloom)
    private val path = Path()
    private val x = FloatArray(IntroContour.Samples)
    private val y = FloatArray(IntroContour.Samples)

    private fun DrawScope.morph(
        at: Offset, rx: Float, ry: Float, from: IntroContour, to: IntroContour,
        mix: Float, color: Color, spin: Float = 0f,
    ) {
        if (rx < 0.6f || ry < 0.6f || color.alpha <= 0f) return
        val t = mix.coerceIn(0f, 1f)
        val a = from.radius
        val b = to.radius
        for (i in x.indices) {
            val r = a[i] + (b[i] - a[i]) * t
            val u = IntroContour.unitX[i]
            x[i] = at.x + rx * u * r
            y[i] = at.y + ry * IntroContour.unitY[i] * r
        }
        path.reset()
        path.moveTo((x.last() + x[0]) * 0.5f, (y.last() + y[0]) * 0.5f)
        for (i in x.indices) {
            val j = (i + 1) % x.size
            path.quadraticTo(x[i], y[i], (x[i] + x[j]) * 0.5f, (y[i] + y[j]) * 0.5f)
        }
        path.close()
        rotate(spin, at) { drawPath(path, color) }
    }

    // 分段圆弧在表圈上先拉长、后追尾。避开中央文字区。
    private fun DrawScope.sweepRim(t: Float, radius: Float, origin: Offset) {
        if (t <= 0f || t >= 1f) return
        val strength = sin(PI.toFloat() * t).coerceIn(0f, 1f)
        for (i in 0..2) {
            val r = radius * (0.84f + 0.16f * t - i * 0.055f)
            val span = (93f - 20f * i) * strength
            val start = 120f * i + 230f * OnboardingTimeline.pop(t) - span * 0.5f
            drawArc(fills[i].copy(alpha = 0.72f * strength), start, span, false,
                origin - Offset(r, r), Size(2f * r, 2f * r),
                style = Stroke(radius * (0.052f - 0.014f * i), cap = StrokeCap.Round))
        }
    }

    private fun DrawScope.waveRing(at: Offset, r: Float, progress: Float, phase: Float, ink: Color) {
        if (r < 1f || progress <= 0f) return
        path.reset()
        val count = (progress * 128f).toInt().coerceIn(1, 128)
        for (i in 0..count) {
            val a = (progress * i / count * 2f - 0.5f) * PI.toFloat()
            val radial = r * (1f + 0.052f * sin(10f * a - phase))
            val px = at.x + cos(a) * radial
            val py = at.y + sin(a) * radial
            if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        drawPath(path, ink, style = Stroke(0.061f * r, cap = StrokeCap.Round))
    }

    private fun DrawScope.clockFace(hub: Offset, d: Float, clock: Float, p: Float) {
        if (clock > 0f) {
            val unit = d * 0.176f * clock
            val ink = onPrimary.copy(alpha = clock)
            for (i in 0 until 12) {
                val a = i * PI.toFloat() / 6f
                drawCircle(ink, d * (if (i % 3 == 0) 0.011f else 0.005f) * clock,
                    hub + Offset(cos(a), sin(a)) * unit)
            }
            val sweep = OnboardingTimeline.pop((p - 0.183f) / 0.077f)
            fun hand(angle: Float, length: Float, color: Color) {
                val tip = hub + Offset(cos(angle), sin(angle)) * (unit * length * clock)
                drawLine(color, hub, tip, d * 0.024f * clock, StrokeCap.Round)
            }
            hand(-2.68f + 0.12f * sweep, 0.52f, ink)
            hand(-2.68f + 2.16f * sweep, 0.76f, strapColor.copy(alpha = clock))
            drawCircle(ink, d * 0.021f * clock, hub)
        }
    }

    fun DrawScope.paint(p: Float, layout: OnboardingLayoutSpec) {
        val d = size.minDimension
        val bloom = Stage.Bloom.at(p)
        val wave = Stage.Wave.at(p)
        val mic = Stage.Mic.at(p)
        val brand = Stage.Brand.at(p)
        val dock = Stage.Dock.at(p)
        // 中央花瓣留在原地，双星共用一条轨道，最后沿切线转正为表带。
        val turn = OnboardingTimeline.join(Stage.Twist.at(p))
        val join = OnboardingTimeline.join((turn - 0.54f) / 0.46f)
        val open = OnboardingTimeline.join(bloom * 1.8f)
        val dial = 1f - OnboardingTimeline.join(wave * 1.55f)
        val dialRadius = d * 0.195f
        if (dial > 0f) {
            val angle = OnboardingTimeline.orbit(p)
            val axis = Offset(cos(angle), sin(angle))
            val settle = OnboardingTimeline.pop((p - 0.144f) / 0.083f)
            val scale = d * dial * (1f + 0.46f * (settle - 1f).coerceAtLeast(0f))
            for (side in -1..1 step 2) {
                val enter = OnboardingTimeline.entry(if (side < 0) 1 else 2, p)
                val distance = 0.198f + 0.094f * sin(PI.toFloat() * turn) +
                    0.022f * join + 0.24f * (1f - enter)
                val lug = center + axis * (side * distance * scale)
                val r = scale * enter * (1f + 0.15f * sin(turn * PI.toFloat()))
                val spin = 270f * (turn - 1f)
                morph(lug, r * (0.068f + 0.073f * join), r * (0.068f + 0.066f * join),
                    if (side < 0) IntroContour.SoftBurst else IntroContour.Gem,
                    IntroContour.Cushion, join, if (side < 0) tertiary else secondary, spin)
                if (open > 0f) {
                    val at = center + axis * (side * scale * 0.278f)
                    val line = Offset(scale * 0.05f * open, 0f)
                    drawLine(onPrimary, at - line, at + line, scale * 0.012f, StrokeCap.Round)
                }
            }
            val crown = center + Offset(scale * 0.236f, 0f)
            morph(crown, scale * 0.037f * open, scale * 0.052f * open,
                IntroContour.Cushion, IntroContour.Circle, wave, tertiary)
            // 第四片自花芯后展开，收成圆角方壳，内缘保留一圈细边。
            val shell = scale * OnboardingTimeline.entry(3, p) * (0.152f + 0.096f * join)
            morph(center, shell, shell, IntroContour.Eight, IntroContour.Six,
                join, strapColor, 135f * (turn - 1f))
            drawCircle(scheme.primaryDim, scale * 0.206f * join, center)
        }
        if (join < 1f) {
            val lead = OnboardingTimeline.entry(0, p)
            val pulse = OnboardingTimeline.pop((p - 0.035f) / 0.073f)
            val r = d * (0.94f - 0.811f * lead + 0.066f * join -
                0.025f * (1f - pulse) * lead)
            val stage = turn * 3f
            val from = if (stage < 1f) IntroContour.Clover else if (stage < 2f) IntroContour.Pentagon else IntroContour.Six
            val to = if (stage < 1f) IntroContour.Pentagon else if (stage < 2f) IntroContour.Six else IntroContour.Cookie
            morph(center, r, r, from, to, stage - stage.toInt(), primary,
                -78f * (1f - lead) + 180f * turn)
        }
        if (bloom > 0f && bloom < 1f) {
            val strength = sin(PI.toFloat() * bloom)
            waveRing(center, d * 0.284f, (bloom * 1.45f).coerceAtMost(1f),
                bloom * 8f, primary.copy(alpha = strength))
        }

        // 聆听徽章与麦克风共用落点。
        val bottom = Offset(center.x, size.height - ScreenMetrics.MatrixMicOriginOffsetDp.dp.toPx())
        val badge = center - Offset(0f, d * 0.117f)
        val launch = OnboardingTimeline.pop((p - 0.826f) / 0.10f)
        val lift = launch - 0.82f * (launch - 1f).coerceAtLeast(0f)
        val lesson = center + Offset(0f, (layout.illustrationTopDp + layout.illustrationDp / 2f).dp.toPx())
        val land = mic + 0.32f * (Stage.Mic.bounce(p) - mic)
        val hub = center + (bottom - center) * land + (badge - bottom) * lift + (lesson - badge) * Stage.Dock.bounce(p)
        // 同一个表盘承载聆听状态。两侧波形沿中轴向外传播，回落后留出点阵。
        val listen = ((wave - 0.20f) / 0.8f).coerceIn(0f, 1f)
        val voice = listen * OnboardingTimeline.barVisibility(mic)
        val radius = dialRadius
        val key = 23.dp.toPx()
        val rest = radius + (d * 0.124f - radius) * (1f - dial)
        val face = rest + (key - rest) * Stage.Mic.bounce(p) + (d * 0.151f - key) * Stage.Brand.bounce(p)
        val finalRadius = face + (20.dp.toPx() - face) * Stage.Dock.bounce(p)
        val fill = primary
        if (join == 1f && finalRadius > 0f) {
            if (voice > 0f) {
                val breath = OnboardingTimeline.pop((p * 4f - 1f).coerceIn(0f, 1f))
                drawCircle(primary.copy(alpha = 0.13f * voice), finalRadius * (1f + voice * (0.15f + breath * 0.12f)), hub)
                for (side in -1..1 step 2) for (i in 0..4) {
                    val phase = (p * 23f - 0.12f * i + 0.035f * side) % 1f
                    val amplitude = OnboardingTimeline.pop(phase) * (1f - phase)
                    val energy = (1f - 0.17f * i) * voice
                    val at = hub + Offset(side * (finalRadius + d * (0.069f + 0.043f * i) * voice), 0f)
                    val end = Offset(0f, d * energy * (0.013f + 0.061f * amplitude))
                    drawLine(fills[i % fills.size], at - end, at + end, d * 0.023f * voice, StrokeCap.Round)
                }
            }
            morph(hub, finalRadius, finalRadius, IntroContour.Circle, IntroContour.Cookie,
                (dial + voice + brand).coerceAtMost(1f) * (1f - dock), fill, 180f * dial + 20f * voice + 38f * brand)
            val dialInk = OnboardingTimeline.dialVisibility(wave)
            if (dialInk > 0f) clockFace(hub, finalRadius / 0.215f, open * dialInk, p)
        }

        // 同一组三个节点依次点亮，再并入结果卡。
        val plan = Stage.Plan.at(p)
        if (plan > 0f && plan < 1f) for (i in 0..2) {
            val t = ((p - 0.463f - i * 0.014f) / 0.07f).coerceIn(0f, 1f)
            val pulse = OnboardingTimeline.pop(t) * (1f - plan * plan)
            val x = (i - 1) * 0.135f * (1f - plan * plan)
            val y = 0.05f - 0.054f * sin(PI.toFloat() * t)
            val r = d * 0.058f * pulse
            morph(center + Offset(x, y) * d, r, r, starts[i], IntroContour.Sunny,
                plan, fills[i], 135f * t)
        }

        // 任务完成时沿弧线描出进度，勾号从短边开始生长，最后收回主键。
        val confirm = Stage.Confirm.at(p)
        val fold = Stage.Fold.at(p)
        if (confirm > 0f && fold < 1f) {
            val pull = fold + 0.21f * (Stage.Fold.bounce(p) - fold)
            val seal = center + Offset(0.215f * sin(pull * PI.toFloat()), -0.07f * (1f - pull)) * d + (hub - center) * pull
            val r = d * 0.154f * Stage.Confirm.bounce(p) * (1f - fold) * (1f - fold)
            morph(seal, r, r, IntroContour.Clover, IntroContour.Cookie, confirm, secondary, 90f * confirm)
            val arc = OnboardingTimeline.pop((p - 0.733f) / 0.06f).coerceIn(0f, 1f)
            val outer = r * 1.16f
            waveRing(seal, outer, arc, confirm * 9f, primary)
            val start = seal + Offset(-0.42f, 0f) * r
            val joint = seal + Offset(-0.11f, 0.30f) * r
            val end = seal + Offset(0.44f, -0.32f) * r
            if (arc > 0.25f) drawLine(scheme.onSecondary, start,
                start + (joint - start) * ((arc - 0.25f) * 4f).coerceAtMost(1f), 0.15f * r, StrokeCap.Round)
            if (arc > 0.5f) drawLine(scheme.onSecondary, joint,
                joint + (end - joint) * (arc * 2f - 1f), 0.15f * r, StrokeCap.Round)
        }

        sweepRim(Stage.Fold.at(p - 0.025f), d * 0.267f, center)
        val glyph = OnboardingTimeline.micVisibility(wave)
        val iconSize = finalRadius * (1f - 0.29f * brand * (1f - dock)) - 1.dp.toPx() * dock
        if (glyph > 0f && glyph < 1f) {
            // 两列最靠里的声波进入表盘，一列成为拾音头，另一列展开成弧形支架。
            val lock = OnboardingTimeline.join(glyph)
            val spread = (finalRadius + d * 0.06f) * (1f - lock)
            val left = hub - Offset(spread, 0f)
            val right = hub + Offset(spread, 0f)
            val ink = onPrimary.copy(alpha = (glyph * 5f).coerceAtMost(1f))
            val width = d * 0.023f * (1f - lock) + iconSize * 0.38f * lock
            drawLine(ink, left - Offset(0f, iconSize * (0.2f + 0.19f * lock)),
                left + Offset(0f, iconSize * 0.2f * (1f - lock)), width, StrokeCap.Round)
            val bow = iconSize * 0.37f
            val start = 90f * (1f - lock)
            drawArc(ink, start, 180f - 2f * start, false, right - Offset(bow, bow),
                Size(2f * bow, 2f * bow), style = Stroke(iconSize * 0.105f, cap = StrokeCap.Round))
            drawLine(ink, right + Offset(0f, iconSize * (0.57f * lock - 0.2f)),
                right + Offset(0f, iconSize * (0.2f + 0.37f * lock)), iconSize * 0.105f, StrokeCap.Round)
        } else if (glyph == 1f) drawMicrophone(hub, iconSize, onPrimary)
        if (brand > 0f) for (side in -1..1 step 2) {
            val burst = Stage.Brand.bounce(p - 0.012f)
            val star = hub + Offset(side * 0.224f, side * -0.060f) * d * burst
            val r = d * (if (side == 1) 0.053f else 0.034f) * burst * (1f - dock)
            morph(star, r, r, IntroContour.Circle, IntroContour.Spark, brand,
                if (side == 1) secondary else tertiary, 90f * brand)
        }
    }
}

@Composable
private fun WelcomeCard(
    text: String, x: Float, y: Float, diameter: Float, bg: Color, ink: Color,
    stage: Stage, progress: () -> Float,
) {
    val side = if (x > 0f) 1f else -1f
    val result = stage == Stage.Reply
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier = Modifier.offset(x = (diameter * x).dp, y = (diameter * y).dp)
            .graphicsLayer {
                val p = progress()
                val exit = Stage.ClearChat.at(p - if (result) 0.006f else 0f)
                val slide = 1f - stage.bounce(p)
                alpha = (stage.at(p) * 7f).coerceAtMost(1f) * (1f - 2.2f * exit).coerceAtLeast(0f)
                translationX = side * size.width * (0.19f * slide - 0.20f * OnboardingTimeline.pop(exit))
                translationY = size.height * 0.52f * slide
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.matchParentSize()) {
            val p = progress()
            val grow = stage.bounce(p)
            val close = Stage.ClearChat.bounce(p - if (result) 0.006f else 0f)
            val h = size.height * (0.85f + 0.15f * grow)
            val w = (h + (size.width - h) * grow) * (1f - 0.38f * close)
            val corner = h * (0.5f - 0.18f * grow * (1f - close))
            drawRoundRect(bg, center - Offset(w, h) * 0.5f, Size(w, h), CornerRadius(corner))
        }
        Row(Modifier.padding(horizontal = 10.dp, vertical = 7.dp).graphicsLayer {
            val p = progress()
            alpha = ((stage.at(p) - 0.14f) * 10f).coerceIn(0f, 1f) *
                (1f - Stage.ClearChat.at(p) * 8f).coerceIn(0f, 1f)
        }, verticalAlignment = Alignment.CenterVertically) {
            if (result) {
                // 演示开关从关到开。滑块先放大再回弹，不调用 Root 或修改系统设置。
                Canvas(Modifier.width(26.dp).height(15.dp)) {
                    val t = OnboardingTimeline.pop((progress() - 0.593f) / 0.062f)
                    val r = size.height * 0.5f
                    val track = if (t < 0.5f) scheme.surfaceContainerHigh else scheme.primary
                    drawRoundRect(track, cornerRadius = CornerRadius(r))
                    val thumb = if (t < 0.5f) scheme.onSurface else scheme.onPrimary
                    val pos = r + (size.width - 2f * r) * (0.07f + 0.75f * t)
                    drawCircle(thumb, r * (0.55f + 0.14f * t), Offset(pos, r))
                }
                Spacer(Modifier.width(5.dp))
            }
            BasicText(text, style = Wear.TextBody.copy(color = ink, fontSize = 13.sp), maxLines = 1)
        }
    }
}

@Composable
private fun WelcomeMatrix(progress: () -> Float, spacing: Float, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Canvas(modifier.fillMaxSize()) {
        val p = progress()
        if (p < 0.352f) return@Canvas
        val step = spacing.coerceAtLeast(8f).dp.toPx()
        val origin = Offset(center.x, size.height - ScreenMetrics.MatrixMicOriginOffsetDp.dp.toPx())
        val n = (size.minDimension / (2f * step)).toInt()
        val base = Stage.Mic.at(p) * (0.22f - 0.10f * Stage.Brand.at(p))
        for (i in -n..n) for (j in -n..n) {
            val pos = center + Offset(i * step, j * step)
            if ((center - pos).getDistance() > size.minDimension * 0.49f) continue
            val lag = (origin - pos).getDistance() / size.minDimension
            val t = ((p - 0.385f - lag * 0.11f) / 0.092f).coerceIn(0f, 1f)
            val pulse = (OnboardingTimeline.pop(t) - OnboardingTimeline.pop((t - 0.21f) / 0.79f)).coerceIn(0f, 1.4f)
            drawCircle(colors.primary.copy(alpha = base + pulse * 0.42f),
                step * (0.115f + pulse * 0.12f), pos)
        }
    }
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
    WelcomeMatrix({ 1f }, gridSpacingDp, modifier.graphicsLayer { scaleX = 1f + 0.045f * (OnboardingTimeline.pop(pulse.value) - 1f); scaleY = scaleX })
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
                .clickable(onClickLabel = skipLabel, role = Role.Button, onClick = onSkip)
                .semantics { contentDescription = skipLabel },
            contentAlignment = Alignment.Center
        ) {
            BasicText(
                text = skipLabel,
                modifier = Modifier.background(MaterialTheme.colorScheme.background, CircleShape)
                    .padding(horizontal = 5.dp, vertical = 2.dp),
                style = Wear.TextCaption.copy(color = MaterialTheme.colorScheme.onSurface),
                maxLines = 1
            )
        }
    }
}

/** 单页正文：几何色块拼接舞台 + 精简标题与说明。 */
@Composable
private fun PageBody(
    page: Int,
    layout: OnboardingLayoutSpec,
    threshold: Float,
    appear: Modifier,
    onPractice: () -> Unit,
) {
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
            modifier = appear
                .width(layout.titleWidthDp.dp)
                .height(layout.titleLineDp.dp),
            style = Wear.TextTitle.copy(
                color = MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        BasicText(
            text = feedback ?: copy.description,
            modifier = appear
                .width(layout.contentWidthDp.dp)
                .height(layout.descriptionLineDp.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
            style = Wear.TextBody.copy(
                fontSize = layout.descriptionFontSp.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                    style = Wear.TextCaption.copy(color = MaterialTheme.colorScheme.onSurface),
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
                        if (active) activeColor else MaterialTheme.colorScheme.onSurfaceVariant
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

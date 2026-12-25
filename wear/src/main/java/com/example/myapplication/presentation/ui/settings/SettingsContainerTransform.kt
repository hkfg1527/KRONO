package com.example.myapplication.presentation.ui.settings

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import com.example.myapplication.R
import com.example.myapplication.presentation.ui.metrics.ScreenMetrics
import com.example.myapplication.presentation.ui.metrics.rememberScreenMetrics
import com.example.myapplication.presentation.ui.scroll.SilkyMotion
import kotlin.math.roundToInt

/**
 * 设置页的 60fps 单胶囊容器变形与路由转场宿主。
 *
 * 摒弃旧版 `SharedTransitionLayout` / `ResizeMode.RemeasureToBounds` / `settingsChordWidth`
 * 引发的每帧重排与双文本叠层残影：
 * - 分区列表 ↔ 分区页：只由被点击的那一颗胶囊按钮在独立 GPU 覆盖层里平滑缩小至紧贴居中标题文字
 *   的圆角胶囊框（带可见容器底色与边框环）并平稳升至顶部标题栏；全程由 `graphicsLayer` 与
 *   `drawBehind` 驱动，位置与宽度允许轻微回弹，遵守 [LocalAnimationsEnabled]；
 * - 分区页 ↔ 详情页：沿用方向对称的轻位移淡入淡出（[routeMotion]）。
 */
internal object SettingsContainerTransform {

    const val ContentFadeMs = 150
    const val ContentFadeDelayMs = 50
    const val ContentFadeOutMs = 90

    /**
     * M3E Expressive 轻弹性：去程落顶与返回归位都要有自然的小回弹。
     * 缩放/圆角仍走 0..1 夹取的确定性插值（不把过冲漏进尺寸通道），弹性只体现在位置与宽度上。
     */
    internal const val MorphDampingRatio = 0.78f
    internal const val MorphStiffness = 380f

    fun pillMorphSpring(): SpringSpec<Float> = spring(
        dampingRatio = MorphDampingRatio,
        stiffness = MorphStiffness,
    )

    fun titleSlideSpring(): SpringSpec<Float> = pillMorphSpring()
}

/** 三层路由的深度，供 [routeMotion] 判方向。 */
internal object SettingsRouteDepth {
    const val Sections = 0
    const val Section = 1
    const val Detail = 2
}

/** 层间动效的类型。 */
internal enum class SettingsRouteMotion {
    Shared,
    Forward,
    Backward,
}

internal fun routeMotion(fromDepth: Int, toDepth: Int): SettingsRouteMotion =
    if (fromDepth == SettingsRouteDepth.Detail || toDepth == SettingsRouteDepth.Detail) {
        if (toDepth > fromDepth) SettingsRouteMotion.Forward else SettingsRouteMotion.Backward
    } else {
        SettingsRouteMotion.Shared
    }

/** 单胶囊变形的起点快照：由被点击的分区按钮在根坐标系中采集。 */
internal class PillMorphOrigin(
    val sectionId: SettingsSectionId,
    val title: String,
    val boundsInRoot: Rect,
    val accentColor: Color,
    val containerColor: Color,
    val startStyle: TextStyle,
    // 起始模具的完整视觉要素：缺一个就不是 1:1，点击瞬间就会"掉元素"
    val icon: SectionIcon? = null,
    val badgeBg: Color = Color.Transparent,
    val badgeTint: Color = Color.White,
    val subtitle: String = "",
    val countText: String = "",
    /** 主标题相对卡片左边界的精确偏移（行内边距 + 图标直径 + 行内间距），不再写死 54dp。 */
    val titleStartOffsetPx: Float = 0f,
    val cardCornerRadiusPx: Float = 0f,
    /**
     * 源卡片在点击瞬间的可见缩放（[com.example.myapplication.presentation.ui.scroll.CircleFit]
     * 的 `graphicsLayer` 系数）。`boundsInRoot` 是布局边界，乘上它才是屏幕上真正看到的矩形；
     * 起点必须用可见矩形，否则圆屏边缘的行会"先跳一下"。
     */
    val visualScale: Float = 1f,
    /** 源卡片在点击瞬间的边缘透明度（由 silkyEdgeFade 计算），保证形变与列表归位无缝衔接零明暗跳变。 */
    val startEdgeAlpha: Float = 1f,
) {
    fun copyBoundsAndMetrics(
        boundsInRoot: Rect = this.boundsInRoot,
        visualScale: Float = this.visualScale,
        startEdgeAlpha: Float = this.startEdgeAlpha,
    ): PillMorphOrigin = PillMorphOrigin(
        sectionId = sectionId,
        title = title,
        boundsInRoot = boundsInRoot,
        accentColor = accentColor,
        containerColor = containerColor,
        startStyle = startStyle,
        icon = icon,
        badgeBg = badgeBg,
        badgeTint = badgeTint,
        subtitle = subtitle,
        countText = countText,
        titleStartOffsetPx = titleStartOffsetPx,
        cardCornerRadiusPx = cardCornerRadiusPx,
        visualScale = visualScale,
        startEdgeAlpha = startEdgeAlpha,
    )
}

/**
 * 单胶囊变形运行时状态，供 [SettingsRouteHost]、[M3ESectionsPage]、[M3ESectionPage] 共享协调：
 * 确保飞行期间源卡片与目标静态胶囊均抑制绘制，画面里始终只有这一个胶囊（零双文本残影）。
 */
internal class PillMorphController {
    var activeSectionId by mutableStateOf<SettingsSectionId?>(null)
    var isMorphing by mutableStateOf(false)
    var targetPillCenter by mutableStateOf<Offset?>(null)
    var targetPillSize by mutableStateOf<Size?>(null)
    var liveOriginProvider: ((SettingsSectionId) -> PillMorphOrigin?)? = null

    /** 返回需要重置到的进度。同一胶囊中途改向时返回 null，沿用当前帧和已测量的标题位置。 */
    fun beginMorph(sectionId: SettingsSectionId, entering: Boolean): Float? {
        if (isMorphing && activeSectionId == sectionId) return null
        if (entering) {
            targetPillCenter = null
            targetPillSize = null
        }
        activeSectionId = sectionId
        isMorphing = true
        return if (entering) 0f else 1f
    }
}

/**
 * 60fps 三层路由宿主的转场容器（无 `SharedTransitionLayout`、无每帧 relayout）。
 */
@Composable
internal fun <T> SettingsRouteHost(
    target: T,
    modifier: Modifier = Modifier,
    motionOf: (T, T) -> SettingsRouteMotion = { _, _ -> SettingsRouteMotion.Shared },
    pillOrigin: PillMorphOrigin? = null,
    sectionIdOf: (T) -> SettingsSectionId? = { null },
    isSectionsRoot: (T) -> Boolean = { false },
    pillController: PillMorphController = remember { PillMorphController() },
    content: @Composable (target: T) -> Unit,
) {
    val animated = LocalAnimationsEnabled.current
    val density = LocalDensity.current
    // 容器变形的屏幕参数与落顶回退位，全部来自唯一真源
    val screenMetrics = rememberScreenMetrics()
    val screenWidthPx = with(density) { screenMetrics.widthDp.dp.toPx() }
    val screenHeightPx = with(density) { screenMetrics.heightDp.dp.toPx() }
    val topFallbackYPx = with(density) { ScreenMetrics.SettingsHeaderFallbackTopDp.dp.toPx() }

    val progress = remember { Animatable(1f) }
    var previousTarget by remember { mutableStateOf(target) }
    var forwardMorph by remember { mutableStateOf(true) }
    var runningOrigin by remember { mutableStateOf<PillMorphOrigin?>(null) }

    val currentToSection = sectionIdOf(target)
    val currentFromSection = sectionIdOf(previousTarget)
    val pendingEnterOrigin = if (animated && isSectionsRoot(previousTarget) && currentToSection != null) {
        pillOrigin?.takeIf {
            it.sectionId == currentToSection &&
                !it.boundsInRoot.isEmpty &&
                it.boundsInRoot.bottom > 0f &&
                it.boundsInRoot.top < screenHeightPx
        }
    } else {
        null
    }
    val pendingReturnOrigin = if (animated && currentFromSection != null && isSectionsRoot(target)) {
        (pillController.liveOriginProvider?.invoke(currentFromSection) ?: pillOrigin)?.takeIf {
            it.sectionId == currentFromSection &&
                !it.boundsInRoot.isEmpty &&
                it.boundsInRoot.bottom > 0f &&
                it.boundsInRoot.top < screenHeightPx
        }
    } else {
        null
    }
    val pendingMorph = pendingEnterOrigin != null || pendingReturnOrigin != null

    LaunchedEffect(target, animated) {
        val from = previousTarget
        previousTarget = target
        val toSection = sectionIdOf(target)
        val fromSection = sectionIdOf(from)
        val enteringSection = isSectionsRoot(from) && toSection != null
        val returningSections = fromSection != null && isSectionsRoot(target)
        val candidateOrigin = if (returningSections) {
            pillController.liveOriginProvider?.invoke(fromSection) ?: pillOrigin
        } else {
            pillOrigin
        }
        val origin = candidateOrigin?.takeIf {
            val activeId = toSection ?: fromSection
            it.sectionId == activeId &&
                !it.boundsInRoot.isEmpty &&
                it.boundsInRoot.bottom > 0f &&
                it.boundsInRoot.top < screenHeightPx
        }

        if (animated && origin != null && (enteringSection || returningSections)) {
            runningOrigin = origin
            forwardMorph = enteringSection
            pillController.beginMorph(origin.sectionId, enteringSection)?.let { progress.snapTo(it) }
            progress.animateTo(
                targetValue = if (enteringSection) 1f else 0f,
                animationSpec = SettingsContainerTransform.pillMorphSpring(),
            )
            pillController.isMorphing = false
            pillController.activeSectionId = null
            runningOrigin = null
        } else {
            pillController.isMorphing = false
            pillController.activeSectionId = null
            runningOrigin = null
            progress.snapTo(1f)
        }
    }

    Box(modifier = modifier) {
        AnimatedContent(
            targetState = target,
            transitionSpec = {
                val activeMorphTransition = pillController.isMorphing ||
                    pendingMorph ||
                    (animated && (
                        (isSectionsRoot(initialState) && sectionIdOf(targetState) != null && pillOrigin?.sectionId == sectionIdOf(targetState)) ||
                            (sectionIdOf(initialState) != null && isSectionsRoot(targetState))
                        ))
                when {
                    !animated -> EnterTransition.None togetherWith ExitTransition.None

                    activeMorphTransition ->
                        fadeIn(tween(durationMillis = 80)) togetherWith fadeOut(tween(durationMillis = 80))

                    motionOf(initialState, targetState) == SettingsRouteMotion.Forward ->
                        (
                            fadeIn(
                                tween(
                                    durationMillis = SettingsContainerTransform.ContentFadeMs,
                                    delayMillis = SettingsContainerTransform.ContentFadeDelayMs,
                                ),
                            ) + slideInVertically(
                                tween(durationMillis = SettingsContainerTransform.ContentFadeMs),
                                initialOffsetY = { it / RouteSlideDivisor },
                            )
                            ).togetherWith(fadeOut(tween(durationMillis = SettingsContainerTransform.ContentFadeOutMs)))

                    motionOf(initialState, targetState) == SettingsRouteMotion.Backward ->
                        (
                            fadeIn(
                                tween(
                                    durationMillis = SettingsContainerTransform.ContentFadeMs,
                                    delayMillis = SettingsContainerTransform.ContentFadeDelayMs,
                                ),
                            ) + slideInVertically(
                                tween(durationMillis = SettingsContainerTransform.ContentFadeMs),
                                initialOffsetY = { -it / RouteSlideDivisor },
                            )
                            ).togetherWith(fadeOut(tween(durationMillis = SettingsContainerTransform.ContentFadeOutMs)))

                    else ->
                        fadeIn(
                            tween(
                                durationMillis = SettingsContainerTransform.ContentFadeMs,
                                delayMillis = SettingsContainerTransform.ContentFadeDelayMs,
                            ),
                        ).togetherWith(fadeOut(tween(durationMillis = SettingsContainerTransform.ContentFadeOutMs)))
                }
            },
            label = "settings-route",
        ) { state ->
            // 子列表延迟到「形状基本落位」（p >= 0.55）之后才淡入：标题先上去、列表后进来。
            // alpha 在 graphicsLayer 的绘制块里读进度 → 飞行期间只失效图层，不重组、不重排。
            val isSectionPage = !isSectionsRoot(state) && sectionIdOf(state) != null
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        // 中途返回时仍沿同一曲线退场，避免尚未显现的子列表突然全亮；Frame-0 待启动同步以 0 兜底防闪现。
                        val morphing = (pillController.isMorphing || pendingMorph) && isSectionPage
                        alpha = if (morphing) {
                            val effectiveProgress = if (runningOrigin != null) {
                                progress.value
                            } else if (pendingEnterOrigin != null) {
                                0f
                            } else {
                                1f
                            }
                            PillTakeoverTimeline.contentRevealAlpha(effectiveProgress)
                        } else {
                            1f
                        }
                    },
            ) {
                content(state)
            }
        }

        val activeOrigin = runningOrigin ?: pendingEnterOrigin ?: pendingReturnOrigin
        if ((pillController.isMorphing || pendingMorph) && activeOrigin != null) {
            val liveOrigin = if (runningOrigin != null && !forwardMorph) {
                pillController.liveOriginProvider?.invoke(activeOrigin.sectionId) ?: activeOrigin
            } else {
                activeOrigin
            }
            val progressProvider = remember(progress, runningOrigin, pendingEnterOrigin) {
                {
                    if (runningOrigin != null) {
                        progress.value
                    } else if (pendingEnterOrigin != null) {
                        0f
                    } else {
                        1f
                    }
                }
            }
            SinglePillMorphOverlay(
                origin = liveOrigin,
                progressProvider = progressProvider,
                targetCenter = pillController.targetPillCenter ?: Offset(screenWidthPx / 2f, topFallbackYPx),
                targetPillSize = pillController.targetPillSize,
            )
        }
    }
}

/**
 * 60fps GPU 驱动的单胶囊覆盖层：
 * - 胶囊底色与边框通过 `drawBehind` 直接绘制在 GPU 画布上（零每帧 relayout）；
 * - 单一标题 `Text` 仅在首次文本排版后通过 `graphicsLayer { translationX; translationY }` 移动，
 *   全过程无任何第二份文字出现。
 */
@Composable
private fun SinglePillMorphOverlay(
    origin: PillMorphOrigin,
    progressProvider: () -> Float,
    targetCenter: Offset,
    targetPillSize: Size?,
) {
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    // 终点胶囊 = 文本宽 + 左右各 14dp 内边距（与 SettingsHeaderRow 的落定形态逐像素对齐）
    val horizontalPadPx = with(density) { 28.dp.toPx() }
    val strokePx = with(density) { 1.5.dp.toPx() }
    val badgeLeftPadPx = with(density) { 14.dp.toPx() }
    val badgeRadiusPx = with(density) { 17.dp.toPx() }
    val subtitleGapPx = with(density) { 2.dp.toPx() }
    val countRightPadPx = with(density) { SettingsLayout.RowPadding.toPx() }
    val rowType = rememberSettingsType()
    val titleVerticalOffsetPx = with(density) { 9.dp.toPx() }
    val visualScale = if (origin.visualScale.isFinite()) {
        origin.visualScale.coerceIn(0.5f, 1.5f)
    } else {
        1f
    }
    // 起点 = 屏幕上真正看得到的那块矩形（含圆屏收边缩放），不是未缩放的布局边界
    val start = remember(origin) {
        PillTakeoverGeometry.scaledBounds(origin.boundsInRoot, visualScale)
    }
    val startHeightPx = start.height.coerceAtLeast(1f)
    val startHeightDp = with(density) { start.height.toDp().value }.coerceAtLeast(36f)
    // 起点圆角：显式给了就夹到半高，没给就跟随半高 —— Wear M3 的 Card 是整圆头（半径 = 半高），
    // 于是帧 0 的模具与屏幕上的源卡逐像素同形。
    val startCornerPx = if (origin.cardCornerRadiusPx > 0f) {
        origin.cardCornerRadiusPx.coerceAtMost(startHeightPx / 2f)
    } else {
        startHeightPx / 2f
    }
    val titleInsetPx = (if (origin.titleStartOffsetPx > 0f) {
        origin.titleStartOffsetPx
    } else {
        with(density) { PillTakeoverGeometry.titleStartOffsetDp(14f, 34f, 10f).dp.toPx() }
    }) * visualScale
    val endStyle = MaterialTheme.typography.bodyMedium
    // 用终点排版精确预测短标题胶囊目标宽度，消除“88dp 停顿后再突然贴合”
    val measuredEndTitleWidthPx = remember(origin.title, endStyle) {
        runCatching {
            textMeasurer.measure(text = origin.title, style = endStyle, maxLines = 1).size.width.toFloat()
        }.getOrDefault(0f)
    }
    val titleStylePhase by remember(progressProvider) {
        derivedStateOf { (PillTakeoverTimeline.clampProgress(progressProvider()) * 4f).roundToInt() / 4f }
    }
    val collapsedTitleSingleLine by remember(progressProvider) {
        derivedStateOf { PillTakeoverTimeline.clampProgress(progressProvider()) >= 0.65f }
    }
    val style = SettingsMorphText.transitionTextStyle(origin.startStyle, endStyle, titleStylePhase)
    val hasSecondary = origin.subtitle.isNotBlank() || origin.countText.isNotBlank()

    var textWidthPx by remember(origin.title) { mutableFloatStateOf(measuredEndTitleWidthPx) }
    var textHeightPx by remember(origin.title) { mutableFloatStateOf(with(density) { 20.dp.toPx() }) }

    val minWrappedPx = with(density) { 42.dp.toPx() }
    val maxWrappedPx = start.width.coerceAtLeast(1f)
    val targetMeasuredW = targetPillSize?.width?.takeIf { it > 0f }
    val wrappedWidthPx = targetMeasuredW?.coerceIn(minOf(minWrappedPx, maxWrappedPx), maxWrappedPx)
        ?: if (measuredEndTitleWidthPx > 0f) {
            (measuredEndTitleWidthPx + horizontalPadPx).coerceIn(minOf(minWrappedPx, maxWrappedPx), maxWrappedPx)
        } else if (textWidthPx > 0f) {
            (textWidthPx + horizontalPadPx).coerceIn(minOf(minWrappedPx, maxWrappedPx), maxWrappedPx)
        } else {
            maxWrappedPx * 0.55f
        }
    val endHeightDp = targetPillSize?.height?.takeIf { it > 0f }?.let { with(density) { it.toDp().value } }
        ?: ScreenMetrics.SettingsPillHeightDp
    val targetBg = MaterialTheme.colorScheme.surfaceContainerHigh

    fun computeBoxGeometry(rawProgress: Float): Pair<Offset, Size> {
        val p = PillTakeoverTimeline.clampProgress(rawProgress)
        val currentW = PillHeaderMorphMath.expressiveWidthPx(start.width, wrappedWidthPx, rawProgress)
        val currentH = with(density) {
            PillHeaderMorphMath.boxHeightDp(p, startDp = startHeightDp, endDp = endHeightDp).dp.toPx()
        }
        val springPos = rawProgress.coerceIn(-0.18f, 1.18f)
        val posCenterX = start.center.x + (targetCenter.x - start.center.x) * springPos
        val posCenterY = start.center.y + (targetCenter.y - start.center.y) * springPos
        return Offset(posCenterX, posCenterY) to Size(currentW, currentH)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .drawBehind {
                val rawProgress = progressProvider()
                val p = PillTakeoverTimeline.clampProgress(rawProgress)
                val currentW = PillHeaderMorphMath.expressiveWidthPx(start.width, wrappedWidthPx, rawProgress)
                val currentH = PillHeaderMorphMath.boxHeightDp(p, startDp = startHeightDp, endDp = endHeightDp).dp.toPx()
                val springPos = rawProgress.coerceIn(-0.18f, 1.18f)
                val posCenterX = start.center.x + (targetCenter.x - start.center.x) * springPos
                val posCenterY = start.center.y + (targetCenter.y - start.center.y) * springPos
                val cornerPx = PillTakeoverGeometry.cornerRadiusPx(p, startCornerPx, currentH / 2f)
                val edgeAlphaBlend = origin.startEdgeAlpha.coerceIn(0.3f, 1f) +
                    (1f - origin.startEdgeAlpha.coerceIn(0.3f, 1f)) * p
                val containerAlpha = SettingsHeaderMorphMath.containerAlpha(p) * edgeAlphaBlend
                val bgColor = androidx.compose.ui.graphics.lerp(origin.containerColor, targetBg, p)
                    .copy(alpha = containerAlpha.coerceIn(0f, 1f))
                val borderRamp = ((p - 0.12f) / 0.78f).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
                val borderColor = origin.accentColor.copy(
                    alpha = SettingsHeaderMorphMath.borderAlpha(p) * borderRamp
                )
                val left = posCenterX - currentW / 2f
                val top = posCenterY - currentH / 2f
                val radius = CornerRadius(cornerPx, cornerPx)
                drawRoundRect(
                    color = bgColor,
                    topLeft = Offset(left, top),
                    size = Size(currentW, currentH),
                    cornerRadius = radius,
                )
                if (borderColor.alpha > 0.01f) {
                    drawRoundRect(
                        color = borderColor,
                        topLeft = Offset(left, top),
                        size = Size(currentW, currentH),
                        cornerRadius = radius,
                        style = Stroke(width = strokePx),
                    )
                }
            },
    ) {
        val icon = origin.icon
        if (icon != null) {
            Box(
                modifier = Modifier.graphicsLayer {
                    val rawProgress = progressProvider()
                    val p = PillTakeoverTimeline.clampProgress(rawProgress)
                    val edgeAlphaBlend = origin.startEdgeAlpha.coerceIn(0.3f, 1f) +
                        (1f - origin.startEdgeAlpha.coerceIn(0.3f, 1f)) * p
                    val badgeAlpha = PillTakeoverTimeline.elementFade(p, PillTakeoverTimeline.BadgeFadeEnd) * edgeAlphaBlend
                    alpha = badgeAlpha
                    if (badgeAlpha > 0.01f) {
                        val (center, boxSize) = computeBoxGeometry(rawProgress)
                        translationX = (center.x - boxSize.width / 2f) + badgeLeftPadPx * visualScale
                        translationY = center.y - badgeRadiusPx * visualScale
                        transformOrigin = TransformOrigin(0f, 0f)
                        val badgeScale = (0.82f + 0.18f * badgeAlpha) * visualScale
                        scaleX = badgeScale
                        scaleY = badgeScale
                    }
                }
            ) {
                SectionTonalBadge(
                    icon = icon,
                    containerColor = origin.badgeBg,
                    tint = origin.badgeTint,
                )
            }
        }

        if (origin.subtitle.isNotBlank()) {
            Text(
                text = origin.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.graphicsLayer {
                    val rawProgress = progressProvider()
                    val p = PillTakeoverTimeline.clampProgress(rawProgress)
                    val edgeAlphaBlend = origin.startEdgeAlpha.coerceIn(0.3f, 1f) +
                        (1f - origin.startEdgeAlpha.coerceIn(0.3f, 1f)) * p
                    val subtitleAlpha = PillTakeoverTimeline.elementFade(p, PillTakeoverTimeline.SubtitleFadeEnd) * edgeAlphaBlend
                    alpha = subtitleAlpha
                    if (subtitleAlpha > 0.01f) {
                        val (center, boxSize) = computeBoxGeometry(rawProgress)
                        translationX = (center.x - boxSize.width / 2f) + titleInsetPx
                        transformOrigin = TransformOrigin(0f, 0f)
                        scaleX = visualScale
                        scaleY = visualScale
                        translationY = center.y + subtitleGapPx * visualScale
                    }
                },
            )
        }

        if (origin.countText.isNotBlank()) {
            Text(
                text = origin.countText,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = rowType.secondary),
                color = origin.badgeTint,
                maxLines = 1,
                modifier = Modifier.graphicsLayer {
                    val rawProgress = progressProvider()
                    val p = PillTakeoverTimeline.clampProgress(rawProgress)
                    val edgeAlphaBlend = origin.startEdgeAlpha.coerceIn(0.3f, 1f) +
                        (1f - origin.startEdgeAlpha.coerceIn(0.3f, 1f)) * p
                    val countAlpha = PillTakeoverTimeline.elementFade(p, PillTakeoverTimeline.CountFadeEnd) * edgeAlphaBlend
                    alpha = countAlpha
                    if (countAlpha > 0.01f) {
                        val (center, boxSize) = computeBoxGeometry(rawProgress)
                        transformOrigin = TransformOrigin(0f, 0f)
                        scaleX = visualScale
                        scaleY = visualScale
                        translationX = center.x + boxSize.width / 2f - (countRightPadPx + size.width) * visualScale
                        translationY = center.y - size.height * visualScale / 2f
                    }
                }.clip(RoundedCornerShape(percent = 50))
                    .background(origin.badgeBg.copy(alpha = 0.72f))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            )
        }

        Text(
            text = origin.title,
            style = style,
            color = MaterialTheme.colorScheme.onSurface,
            // 前半程允许两行兜底，后半程收束为单行居中以与 SettingsHeaderRow 像素对齐
            maxLines = if (collapsedTitleSingleLine) 1 else 2,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { result ->
                textWidthPx = result.size.width.toFloat()
                textHeightPx = result.size.height.toFloat()
            },
            modifier = Modifier.graphicsLayer {
                val rawProgress = progressProvider()
                val p = PillTakeoverTimeline.clampProgress(rawProgress)
                val edgeAlphaBlend = origin.startEdgeAlpha.coerceIn(0.3f, 1f) +
                    (1f - origin.startEdgeAlpha.coerceIn(0.3f, 1f)) * p
                val (center, boxSize) = computeBoxGeometry(rawProgress)
                alpha = edgeAlphaBlend
                transformOrigin = TransformOrigin(0f, 0.5f)
                scaleX = visualScale + (1f - visualScale) * p
                scaleY = scaleX
                val startY = center.y - textHeightPx / 2f - if (hasSecondary) {
                    titleVerticalOffsetPx * visualScale
                } else {
                    0f
                }
                val endY = center.y - textHeightPx / 2f
                translationX = PillTakeoverGeometry.titleTranslationX(
                    rowLeftPx = center.x - boxSize.width / 2f,
                    rowWidthPx = boxSize.width,
                    textWidthPx = textWidthPx,
                    startInsetPx = titleInsetPx,
                    progress = p,
                )
                translationY = startY + (endY - startY) * p
            },
        )
    }
}

private const val RouteSlideDivisor = 8

/**
 * 标题条是否参与容器变形（纯函数，保留 R1-3 降级契约供 [SettingsTitleSlideTest] 验证）。
 */
internal fun headerMorphActive(hasSharedScope: Boolean, animationsEnabled: Boolean): Boolean =
    hasSharedScope && animationsEnabled

internal class SettingsHeaderMorph(
    val progress: Float,
    val startStyle: TextStyle,
)

/**
 * 标题滑行几何（纯函数，保留 [SettingsTitleSlideTest] 契约）。
 */
internal object SettingsTitleSlide {
    fun startToCenterOffsetPx(containerWidthPx: Float, textWidthPx: Float, progress: Float): Float {
        if (!containerWidthPx.isFinite() || containerWidthPx <= 0f || !textWidthPx.isFinite()) return 0f
        val text = textWidthPx.coerceIn(0f, containerWidthPx)
        return (containerWidthPx - text) / 2f * progress
    }
}

internal fun Modifier.settingsTitleSlide(progress: Float): Modifier = layout { measurable, constraints ->
    if (!constraints.hasBoundedWidth) {
        val unbounded = measurable.measure(constraints)
        return@layout layout(unbounded.width, unbounded.height) { unbounded.place(0, 0) }
    }
    val placeable = measurable.measure(constraints.copy(minWidth = 0))
    val x = SettingsTitleSlide.startToCenterOffsetPx(
        containerWidthPx = constraints.maxWidth.toFloat(),
        textWidthPx = placeable.width.toFloat(),
        progress = progress,
    )
    layout(constraints.maxWidth, placeable.height) {
        placeable.place(x.roundToInt(), 0)
    }
}

/**
 * 二级页标题胶囊变形纯数学：
 * - `containerAlpha(1f) = 0.78f`（>= 0.70f，落定后保留清晰高对比底色，永不透明消失）；
 * - `borderAlpha(1f) = 0.80f`（>= 0.65f，落定后保留可见莫奈边框环）。
 */
internal object SettingsHeaderMorphMath {
    fun containerAlpha(progress: Float): Float {
        val p = progress.coerceIn(0f, 1f)
        return 1f - 0.22f * p
    }

    fun borderAlpha(progress: Float): Float {
        val p = progress.coerceIn(0f, 1f)
        return 0.25f + 0.55f * p
    }

    fun visualHeightDp(progress: Float, startDp: Float = 48f, endDp: Float = 32f): Float {
        val p = progress.coerceIn(0f, 1f)
        return startDp + (endDp - startDp) * p
    }

    fun verticalPaddingDp(progress: Float, startDp: Float = 12f, endDp: Float = 4f): Float {
        val p = progress.coerceIn(0f, 1f)
        return startDp + (endDp - startDp) * p
    }
}

/**
 * 单胶囊收窄变形数学：
 * - 宽度从全宽平滑收窄到紧贴标题文本宽度（p=1）；
 * - 高度从 56dp（p=0）平滑收窄到 36dp（p=1）；
 * - 单个标题在收窄盒内从 Start 滑向居中，无双文本叠层。
 */
internal object PillHeaderMorphMath {
    fun boxWidthPx(fullWidthPx: Float, wrappedTextWidthPx: Float, progress: Float): Float {
        if (!fullWidthPx.isFinite() || fullWidthPx <= 0f) return 0f
        val wrapped = if (!wrappedTextWidthPx.isFinite() || wrappedTextWidthPx <= 0f) {
            fullWidthPx
        } else {
            wrappedTextWidthPx.coerceIn(0f, fullWidthPx)
        }
        val p = progress.coerceIn(0f, 1f)
        return fullWidthPx + (wrapped - fullWidthPx) * p
    }

    /** 带 M3E 轻弹性过冲的宽带插值（位置/宽度共享同一条弹性时间轴，下界夹在 92% 目标宽内防止压裁文字）。 */
    fun expressiveWidthPx(fullWidthPx: Float, wrappedTextWidthPx: Float, progress: Float): Float {
        if (!fullWidthPx.isFinite() || fullWidthPx <= 0f) return 0f
        val wrapped = if (!wrappedTextWidthPx.isFinite() || wrappedTextWidthPx <= 0f) {
            fullWidthPx
        } else {
            wrappedTextWidthPx.coerceIn(0f, fullWidthPx)
        }
        val raw = fullWidthPx + (wrapped - fullWidthPx) * progress.coerceIn(-0.18f, 1.18f)
        return raw.coerceIn(wrapped * 0.92f, fullWidthPx * 1.04f)
    }

    fun boxHeightDp(progress: Float, startDp: Float = 56f, endDp: Float = 36f): Float {
        val p = progress.coerceIn(0f, 1f)
        return startDp + (endDp - startDp) * p
    }

    fun titleOffsetX(boxWidthPx: Float, textWidthPx: Float, progress: Float): Float {
        if (!boxWidthPx.isFinite() || boxWidthPx <= 0f || !textWidthPx.isFinite()) return 0f
        val text = textWidthPx.coerceIn(0f, boxWidthPx)
        val p = progress.coerceIn(0f, 1f)
        return (boxWidthPx - text) / 2f * p
    }
}

/** 兼容委托对象，指向 [PillHeaderMorphMath]。 */
internal object SettingsPillWrapperMorphMath {
    fun boxWidthPx(fullWidthPx: Float, wrappedTextWidthPx: Float, progress: Float): Float =
        PillHeaderMorphMath.boxWidthPx(fullWidthPx, wrappedTextWidthPx, progress)

    fun boxHeightDp(progress: Float, startDp: Float = 56f, endDp: Float = 36f): Float =
        PillHeaderMorphMath.boxHeightDp(progress, startDp, endDp)

    fun titleOffsetX(boxWidthPx: Float, textWidthPx: Float, progress: Float): Float =
        PillHeaderMorphMath.titleOffsetX(boxWidthPx, textWidthPx, progress)
}

/**
 * 接管过程的时间轴（纯函数）：谁在前半程退、谁在中途才进场。
 *
 * 层次是这一页的全部观感来源：点击后**先**看到徽章/副标题/计数按序缩淡、形状原地长成整页，
 * **再**看到子列表淡进来。三段不能同时发生，否则看起来就是"两个页面交叉淡入"。
 */
internal object PillTakeoverTimeline {

    /** 徽章退净的进度（最后退，因为它最靠视觉中心）。 */
    const val BadgeFadeEnd = 0.45f

    /** 副标题退净的进度。 */
    const val SubtitleFadeEnd = 0.40f

    /** 右侧计数退净的进度（最先退，信息量最低）。 */
    const val CountFadeEnd = 0.35f

    /** 子列表开始淡入的进度。 */
    const val ContentRevealStart = 0.55f

    /** 落定态进度：动画起点必须从这里出发（1f），不得从 0 起。 */
    const val SettleProgress = 1f

    fun elementFade(progress: Float, end: Float): Float {
        if (!end.isFinite() || end <= 0f) return 0f
        val p = clampProgress(progress)
        if (p >= end) return 0f
        val t = (p / end).coerceIn(0f, 1f)
        // 平滑退场：先稳住、后半段才加速消失，避免刚开始就"发灰"
        return 1f - t * t * (3f - 2f * t)
    }

    fun contentRevealAlpha(progress: Float): Float {
        val p = clampProgress(progress)
        if (p <= ContentRevealStart) return 0f
        val t = ((p - ContentRevealStart) / (1f - ContentRevealStart)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    fun clampProgress(progress: Float): Float =
        if (progress.isNaN()) 0f else progress.coerceIn(0f, 1f)
}

/**
 * 1:1 同形接管的几何（纯函数）：
 * - 圆角从源卡片的 14dp 连续长到胶囊半高，帧 0 与源卡完全同形；
 * - 标题从「卡片内衬链（14 + 34 + 10）」的起点滑到整行水平居中。
 */
internal object PillTakeoverGeometry {

    /**
     * 圆角：p=0 精确等于源卡圆角（同形），p=1 精确等于胶囊半高（完全圆头）。
     * 两端的值由调用方按密度给定，这里只做确定性插值。
     */
    fun cornerRadiusPx(progress: Float, startCornerPx: Float, endRadiusPx: Float): Float {
        if (!startCornerPx.isFinite() || !endRadiusPx.isFinite()) return 0f
        val p = PillTakeoverTimeline.clampProgress(progress)
        val start = startCornerPx.coerceAtLeast(0f)
        return start + (endRadiusPx.coerceAtLeast(0f) - start) * p
    }

    /** 标题相对卡片左边界的偏移 = 行内边距 + 徽章直径 + 行内间距（不写死 54dp/58dp）。 */
    fun titleStartOffsetDp(horizontalPaddingDp: Float, badgeDiameterDp: Float, gapDp: Float): Float {
        if (!horizontalPaddingDp.isFinite() || !badgeDiameterDp.isFinite() || !gapDp.isFinite()) return 0f
        return (horizontalPaddingDp + badgeDiameterDp + gapDp).coerceAtLeast(0f)
    }

    /**
     * 标题的水平位移：从「卡片内衬链起点」线性滑到「行内水平居中」。
     * 文本比行还宽时按行宽夹取，标题永远不向右冲出容器。
     */
    fun titleTranslationX(
        rowLeftPx: Float,
        rowWidthPx: Float,
        textWidthPx: Float,
        startInsetPx: Float,
        progress: Float,
    ): Float {
        if (!rowLeftPx.isFinite() || !rowWidthPx.isFinite() || rowWidthPx <= 0f) return 0f
        val p = PillTakeoverTimeline.clampProgress(progress)
        val text = if (textWidthPx.isFinite()) textWidthPx.coerceIn(0f, rowWidthPx) else 0f
        val inset = if (startInsetPx.isFinite()) startInsetPx else 0f
        val startX = rowLeftPx + inset
        val endX = rowLeftPx + (rowWidthPx - text) / 2f
        return startX + (endX - startX) * p
    }

    /** 以矩形中心为原点按 [scale] 缩放：把布局边界换成屏幕上真正看得到的可见矩形。 */
    fun scaledBounds(bounds: Rect, scale: Float): Rect {
        if (bounds.isEmpty) return bounds
        val s = if (scale.isFinite()) scale.coerceIn(0.1f, 2f) else 1f
        if (s == 1f) return bounds
        val width = bounds.width * s
        val height = bounds.height * s
        return Rect(
            left = bounds.center.x - width / 2f,
            top = bounds.center.y - height / 2f,
            right = bounds.center.x + width / 2f,
            bottom = bounds.center.y + height / 2f,
        )
    }
}

@Composable
internal fun SettingsHeaderCard(
    title: String,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    light: Boolean = false,
    morph: SettingsHeaderMorph? = null,
) {
    val visualHeight = morph?.let { SettingsHeaderMorphMath.visualHeightDp(it.progress).dp }
        ?: if (light) 36.dp else SettingsLayout.RowMinHeight
    val sizing = modifier.fillMaxWidth().heightIn(min = visualHeight)
    if (light) {
        val back = stringResource(R.string.settings_detail_back)
        val accent = MaterialTheme.colorScheme.primary
        Box(
            modifier = sizing
                .clip(RoundedCornerShape(percent = 50))
                .then(
                    if (onClick == null) Modifier else Modifier
                        .clickable(role = Role.Button, onClickLabel = back, onClick = onClick)
                        .drawBehind {
                            val at = Offset(16.dp.toPx(), center.y)
                            val reach = 4.dp.toPx()
                            val cap = androidx.compose.ui.graphics.StrokeCap.Round
                            drawLine(accent, at, at + Offset(reach, -reach), 2.dp.toPx(), cap)
                            drawLine(accent, at, at + Offset(reach, reach), 2.dp.toPx(), cap)
                        }
                        .padding(horizontal = 26.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
            SettingsHeaderTitle(title, morph)
        }
    } else if (morph != null) {
        val bgAlpha = SettingsHeaderMorphMath.containerAlpha(morph.progress)
        val vPad = SettingsHeaderMorphMath.verticalPaddingDp(morph.progress).dp
        val colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = bgAlpha)
        )
        val padding = PaddingValues(horizontal = 12.dp, vertical = vPad)
        if (onClick == null) {
            Card(modifier = sizing, colors = colors, contentPadding = padding) {
                SettingsHeaderTitle(title, morph)
            }
        } else {
            Card(onClick = onClick, modifier = sizing, colors = colors, contentPadding = padding) {
                SettingsHeaderTitle(title, morph)
            }
        }
    } else if (onClick == null) {
        Card(modifier = sizing) { SettingsHeaderTitle(title, morph) }
    } else {
        Card(onClick = onClick, modifier = sizing) { SettingsHeaderTitle(title, morph) }
    }
}

@Composable
private fun SettingsHeaderTitle(title: String, morph: SettingsHeaderMorph? = null) {
    val endStyle = if (morph != null) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge
    val style = morph
        ?.let { SettingsMorphText.transitionTextStyle(it.startStyle, endStyle, it.progress) }
        ?: endStyle
    if (morph == null) {
        Text(
            text = title,
            style = style,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    } else {
        Text(
            text = title,
            style = style,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().settingsTitleSlide(morph.progress),
        )
    }
}

/** 居中容器行（不再依赖 `settingsChordWidth`，缩放交由列表 `CircleFit` 双模曲线承担）。 */
@Composable
internal fun SettingsFittedRow(
    minScale: Float,
    content: @Composable () -> Unit,
) {
    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        content()
    }
}

/**
 * 一页顶部的标题条。
 *
 * - 当 [pillWrapped] 为 true（二级分区页落定态）时：渲染紧贴文字宽度的圆角胶囊（高度 36dp、
 *   可见容器底色 + 可见莫奈边框环），与单胶囊变形终点像素对齐；
 * - 当 [pillWrapped] 为 false（详情子页）时：渲染轻量化居中标题条。
 */
@Composable
internal fun SettingsHeaderRow(
    title: String,
    motion: SilkyMotion,
    onBack: (() -> Unit)? = null,
    pillWrapped: Boolean = false,
    pillBorderColor: Color? = null,
    pillContainerColor: Color? = null,
    alphaOverride: Float = 1f,
    onPillPositioned: ((center: Offset, size: Size) -> Unit)? = null,
) {
    if (pillWrapped) {
        val back = stringResource(R.string.settings_detail_back)
        val pillShape = RoundedCornerShape(percent = 50)
        val bg = (pillContainerColor ?: MaterialTheme.colorScheme.surfaceContainerHigh)
            .copy(alpha = SettingsHeaderMorphMath.containerAlpha(1f))
        val border = (pillBorderColor ?: MaterialTheme.colorScheme.primary)
            .copy(alpha = SettingsHeaderMorphMath.borderAlpha(1f))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer { alpha = alphaOverride },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .wrapContentWidth()
                    .heightIn(min = PillHeaderMorphMath.boxHeightDp(1f).dp)
                    .clip(pillShape)
                    .background(bg, pillShape)
                    .border(width = 1.5.dp, color = border, shape = pillShape)
                    .then(
                        if (onBack != null) {
                            Modifier.clickable(role = Role.Button, onClickLabel = back, onClick = onBack)
                        } else {
                            Modifier
                        },
                    )
                    .onGloballyPositioned { coords ->
                        if (coords.size.width > 0 && coords.size.height > 0) {
                            val pos = coords.positionInRoot()
                            onPillPositioned?.invoke(
                                Offset(
                                    pos.x + coords.size.width / 2f,
                                    pos.y + coords.size.height / 2f,
                                ),
                                Size(
                                    coords.size.width.toFloat(),
                                    coords.size.height.toFloat(),
                                ),
                            )
                        }
                    }
                    .padding(horizontal = 14.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
            }
        }
    } else {
        Box(
            modifier = Modifier.fillMaxWidth().graphicsLayer { alpha = alphaOverride },
            contentAlignment = Alignment.Center,
        ) {
            SettingsHeaderCard(
                title = title,
                onClick = onBack,
                light = true,
            )
        }
    }
}

package com.example.myapplication.presentation.ui.scroll

import android.os.SystemClock
import android.view.View
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import com.example.myapplication.presentation.ui.settings.ScrollHapticTracker
import com.example.myapplication.presentation.ui.settings.vibrateScrollTick
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.rotary.onPreRotaryScrollEvent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.util.WeakHashMap
import com.example.myapplication.presentation.ui.metrics.rememberScreenMetrics
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.ScrollIndicator
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeText
import com.example.myapplication.presentation.RotaryBus
import com.example.myapplication.presentation.ui.settings.LocalAnimationsEnabled
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 一个文件搞定「跟手的表冠滚动 + 圆屏等比收边 + 逐行错峰入场」。
 *
 * 这套是上一阶段在真机上反复调出来的，表冠手感已经被用户认可，**照抄即可，不要重新发明**。
 *
 * ## 三步用法
 *
 * ```kotlin
 * val state = rememberTransformingLazyColumnState()
 * ScreenScaffold(
 *     scrollState = state,
 *     timeText = { TimeText() },                 // 顶部时间（官方弧形时间）
 *     scrollIndicator = { ScrollIndicator(state) }, // 右侧滚动指示器
 * ) { padding ->
 *     TransformingLazyColumn(
 *         state = state,
 *         contentPadding = padding,              // 官方算好的百分比边距，别自己写死
 *         flingBehavior = ScrollableDefaults.snapFlingBehavior(state), // 松手吸附
 *         modifier = Modifier.silkyRotary(state), // ← 表冠接到列表上
 *     ) {
 *         items(rows) { row -> /* 见 SilkyListScreen */ }
 *     }
 * }
 * ```
 *
 * ## 四个坑（都踩过）
 *
 * 1. `TransformingLazyColumn` **不会自动接表冠**，必须 `rotaryScrollable(...)` + `focusRequester` + `focusable()`。
 * 2. `TransformingLazyColumnRotarySnapLayoutInfoProvider` 在 1.7.1 是 `internal`，只能走
 *    `RotaryScrollableDefaults.snapBehavior(state)` 重载。
 * 3. `snapFlingBehavior` 的 `snapOffset` **不能传行距**（它是相对屏心的锚点偏移），传了每格偏一行。
 * 4. 圆屏收边**只缩一次**（[CircleFit]）。再在边缘淡出里乘一次缩放 = 双重压缩，行会变扁。
 *
 * ## 为什么表冠还要 Activity 层兜底
 *
 * Compose 的焦点会被别处拿走（实测注入 `REL_WHEEL` 后 `onRotaryScrollEvent` 一行日志都没有），
 * 所以 `MainActivity` 里另有一条 `RotaryBus` 通路（音量键 / `ACTION_SCROLL`）。
 * 见 `com.example.myapplication.presentation.RotaryBus` 与 `MainActivity.dispatchKeyEvent`。
 */

// ---------------------------------------------------------------------------
// 1. 表冠 → 列表
// ---------------------------------------------------------------------------

private object ScrollInputModeRegistry {
    private val modes = WeakHashMap<View, MutableState<ScrollInputMode>>()

    fun stateFor(view: View): MutableState<ScrollInputMode> =
        synchronized(modes) {
            modes.getOrPut(view) { mutableStateOf(ScrollInputMode.TOUCH) }
        }
}

/**
 * 判定这一串指针事件到底算「点击」还是「真的在滑」。
 *
 * 为什么要这道闸：触摸与表冠是两套不同的收边曲线（触摸边缘 0.84、表冠边缘 0.74），
 * 切换靠 `crownWeight` 做弹簧插值。过去只要手指按下就切 TOUCH，于是**点一下列表项**
 * 也会把整套行缩放从表冠曲线弹到触摸曲线，屏幕上看到的是所有行原地抖一下再弹回。
 * 点击本身不产生位移，不该被判成滑动；只有累计位移超过 `touchSlop` 才切。
 */
internal class ScrollInputModeArbiter(private val touchSlopPx: Float) {
    private var accumulatedDragPx = 0f

    /**
     * @param pressed 这一帧是否还有手指按着
     * @param dragDistancePx 这一帧所有按着的手指点位相对上一帧的位移之和（像素）
     * @return 需要切换到的输入模式；`null` 表示保持现状
     */
    fun onPointerEvent(pressed: Boolean, dragDistancePx: Float): ScrollInputMode? {
        if (!pressed) {
            accumulatedDragPx = 0f
            return null
        }
        accumulatedDragPx += dragDistancePx
        return if (accumulatedDragPx > touchSlopPx) ScrollInputMode.TOUCH else null
    }

    /** 表冠一转就是表冠模式，同时清掉未完成的拖拽累计。 */
    fun onRotary(): ScrollInputMode {
        accumulatedDragPx = 0f
        return ScrollInputMode.CROWN
    }
}

/**
 * 把表冠接到 [TransformingLazyColumnState] 上，并追踪当前输入模式（触摸回 [ScrollInputMode.TOUCH]，旋转切 [ScrollInputMode.CROWN]）。
 *
 * `snapBehavior` 让表冠和触摸用同一套吸附逻辑，否则两种输入会打架（表冠滚半格、触摸吸附整格）。
 *
 * **两条输入通道都要接**：Wear 机型可能把表冠映射成音量键 / `ACTION_SCROLL`，那条路径由
 * `MainActivity` 接管后经 [RotaryBus] 广播（Compose 的焦点随时可能被别处拿走，实测收不到
 * `onRotaryScrollEvent`）。没有这条兜底时，页面 `RotaryBus.acquire` 了阀门却没人消费，
 * 表冠事件被 Activity 吞掉 —— 列表不动、光晕也永远停在 1.0。
 */
@Composable
fun Modifier.trackScrollInputMode(): Modifier {
    val view = LocalView.current
    val modeState = remember(view) { ScrollInputModeRegistry.stateFor(view) }
    LaunchedEffect(modeState) {
        RotaryBus.events.collect {
            modeState.value = ScrollInputMode.CROWN
        }
    }
    return this
        .trackPointerScrollIntent(modeState)
        .onPreRotaryScrollEvent {
            modeState.value = ScrollInputMode.CROWN
            false
        }
}

/**
 * 追踪手指：只有位移真的超过 touchSlop 才算滑动。
 *
 * 走 PointerEventPass.Initial 是必须的——它比子节点的滚动手势先拿到事件，
 * 这时 position - previousPosition 还没被消费，位移是真的。
 */
private fun Modifier.trackPointerScrollIntent(
    modeState: MutableState<ScrollInputMode>,
): Modifier = pointerInput(modeState) {
    val arbiter = ScrollInputModeArbiter(viewConfiguration.touchSlop)
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            var dragPx = 0f
            var pressed = false
            for (change in event.changes) {
                if (change.pressed) {
                    pressed = true
                    dragPx += (change.position - change.previousPosition).getDistance()
                }
            }
            arbiter.onPointerEvent(pressed = pressed, dragDistancePx = dragPx)
                ?.let { modeState.value = it }
        }
    }
}

@Composable
fun Modifier.silkyRotary(state: TransformingLazyColumnState): Modifier {
    val rotaryFocus = remember { FocusRequester() }
    val view = LocalView.current
    val modeState = remember(view) { ScrollInputModeRegistry.stateFor(view) }
    val rotaryGain = LocalRotaryGain.current.coerceIn(0.5f, 3.0f)
    val hapticTracker = remember(state) { ScrollHapticTracker() }
    // Activity 层表冠通道：像素语义增量，直接喂给同一个 ScrollableState，并补上被绕过的滚动震动。
    LaunchedEffect(state, modeState, rotaryGain) {
        RotaryBus.events.collect { delta ->
            modeState.value = ScrollInputMode.CROWN
            if (hapticTracker.onRotaryDelta(delta, SystemClock.elapsedRealtime())) {
                view.context.vibrateScrollTick()
            }
            state.dispatchRawDelta(delta * rotaryGain)
        }
    }
    // 触摸与惯性滚动：列表锚点项切换时触发轻柔刻度震动（参考 Wear OS 系统列表手感）。
    LaunchedEffect(state) {
        snapshotFlow { state.anchorItemIndex }
            .distinctUntilChanged()
            .collect { idx ->
                if (hapticTracker.onItemBoundary(idx, SystemClock.elapsedRealtime())) {
                    view.context.vibrateScrollTick()
                }
            }
    }
    return this
        .trackPointerScrollIntent(modeState)
        .onPreRotaryScrollEvent { event ->
            modeState.value = ScrollInputMode.CROWN
            if (hapticTracker.onRotaryDelta(event.verticalScrollPixels, SystemClock.elapsedRealtime())) {
                view.context.vibrateScrollTick()
            }
            if (abs(rotaryGain - 1f) > 0.01f) {
                state.dispatchRawDelta(event.verticalScrollPixels * rotaryGain)
                true
            } else {
                false
            }
        }
        .rotaryScrollable(
            behavior = RotaryScrollableDefaults.snapBehavior(scrollableState = state),
            focusRequester = rotaryFocus,
        )
        .focusRequester(rotaryFocus)
        .focusable()
}

/** 当前表冠滚动增益倍率（来自设置项 `rotary_scroll_gain`），供各列表与对话流统一消费。 */
val LocalRotaryGain = staticCompositionLocalOf { 1f }

/** 列表级驱动的统一表冠权重（避免每行 CircleFit 各自启动 animateFloatAsState 协程）。 */
val LocalCrownWeight = compositionLocalOf<State<Float>?> { null }

@Composable
fun rememberListCrownWeight(): State<Float> {
    val view = LocalView.current
    val modeState = remember(view) { ScrollInputModeRegistry.stateFor(view) }
    val animationsEnabled = LocalAnimationsEnabled.current
    return animateFloatAsState(
        targetValue = if (modeState.value == ScrollInputMode.CROWN) 1f else 0f,
        animationSpec = if (animationsEnabled) {
            spring(dampingRatio = 1f, stiffness = Spring.StiffnessMediumLow)
        } else {
            snap()
        },
        label = "list_crown_weight",
    )
}

// ---------------------------------------------------------------------------
// 2. 圆屏等比收边
// ---------------------------------------------------------------------------

/** 竖直位置 [y] 处的可用弦长（像素）。圆外返回 0。 */
fun chordWidthAt(y: Float, screenW: Float, screenH: Float): Float {
    val radius = min(screenW, screenH) / 2f
    val dy = abs(y - screenH / 2f)
    return if (dy < radius) 2f * sqrt(radius * radius - dy * dy) else 0f
}

/**
 * 等比缩放系数：取元素上边 / 中线 / 下边三处弦长的**最小值**，再除以屏宽。
 *
 * 三道边界：① 下限 [minScale]，缩到这里就不再缩；② 取最窄处，保证整块都在圆内；
 * ③ 只作用于 `graphicsLayer`，不改布局宽高（文本排版宽度不变，不会多出省略号）。
 */
fun circleFitScale(
    top: Float,
    bottom: Float,
    screenW: Float,
    screenH: Float,
    minScale: Float = 0.76f,
): Float {
    if (screenW <= 0f || screenH <= 0f) return 1f
    val mid = (top + bottom) / 2f
    val narrowest = minOf(
        chordWidthAt(top, screenW, screenH),
        chordWidthAt(mid, screenW, screenH),
        chordWidthAt(bottom, screenW, screenH),
    )
    return (narrowest / screenW).coerceIn(minScale.coerceIn(0.1f, 1f), 1f)
}

/** 贴到圆边时按双模曲线等比缩小（触摸保中段 1.0f，表冠随离屏心收窄，切换过程无超调）。 */
@Composable
fun CircleFit(
    modifier: Modifier = Modifier,
    minScale: Float = 0.76f,
    onScaleSampled: ((scale: Float, normDist: Float) -> Unit)? = null,
    connected: Boolean = false,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    // 屏高只从唯一真源来（原来这里读 LocalConfiguration.screenHeightDp）
    val screenH = with(density) { rememberScreenMetrics().heightDp.dp.toPx() }
    val view = LocalView.current
    val modeState = remember(view) { ScrollInputModeRegistry.stateFor(view) }
    val mode = modeState.value
    val animationsEnabled = LocalAnimationsEnabled.current
    val crownWeight = LocalCrownWeight.current ?: animateFloatAsState(
        targetValue = if (mode == ScrollInputMode.CROWN) 1f else 0f,
        animationSpec = if (animationsEnabled) {
            spring(dampingRatio = 1f, stiffness = Spring.StiffnessMediumLow)
        } else {
            snap()
        },
        label = "circle_fit_crown_weight",
    )

    // 同组卡片保留较宽的边缘，缩放时朝组内收拢。独立胶囊维持原表冠曲线。
    val crownFloor = if (connected) 0.89f else minOf(0.74f, minScale)
    var top by remember { mutableFloatStateOf(screenH / 2f - 24f) }
    var bottom by remember { mutableFloatStateOf(screenH / 2f + 24f) }

    Box(
        modifier = modifier
            .onGloballyPositioned { coords ->
                val pos = coords.positionInRoot()
                if (coords.size.height > 0) {
                    top = pos.y
                    bottom = pos.y + coords.size.height
                    val centerY = (top + bottom) / 2f
                    val scale = listScaleForMode(
                        centerY = centerY,
                        viewportHeight = screenH,
                        mode = modeState.value,
                        crownWeight = crownWeight.value,
                        touchMinEdgeScale = 0.84f,
                        crownMinScale = crownFloor,
                    )
                    val normDist = if (screenH > 0f) {
                        (abs(centerY - screenH / 2f) / (screenH / 2f)).coerceIn(0f, 1f)
                    } else {
                        1f
                    }
                    onScaleSampled?.invoke(scale, normDist)
                }
            }
            .graphicsLayer {
                // 缩放与表冠微展全部在绘制阶段求值：滚动时零重组、零重排。
                // 两轴同取 rowScaleFor 的一个值 —— 卡片只许等比缩放，上限 1.0 就是布局宽，
                // 越界会被圆屏剪掉，所以"只给 X 加 5%"的做法在这里被彻底拿掉。
                val rowScale = rowScaleScalarFor(
                    centerY = (top + bottom) / 2f,
                    viewportHeight = screenH,
                    mode = modeState.value,
                    crownWeight = crownWeight.value,
                    touchMinEdgeScale = 0.84f,
                    crownMinScale = crownFloor,
                )
                scaleX = rowScale
                scaleY = rowScale
                translationY = touchEdgeOffset(
                    (top + bottom) / 2f, screenH, size.height, rowScale, if (connected) 0f else crownWeight.value,
                )
            },
    ) {
        content()
    }
}

// ---------------------------------------------------------------------------
// 2b. 双模滚动缩放曲线（触摸 vs 表冠）
// ---------------------------------------------------------------------------

/**
 * 表冠模式下的「横向微展」：居中行水平方向轻展 1.04~1.06，边缘行回到 1.0。
 *
 * 触摸模式恒为 1.0（触摸滚动时行宽不得抖动）；只在表冠且靠近屏心时展开，
 * 与边缘收窄叠加形成"旋转表盘"的焦点透视感。
 */
fun crownFlareScaleX(
    normDist: Float,
    crownWeight: Float,
    flare: Float = 0.05f,
): Float {
    if (!normDist.isFinite() || !crownWeight.isFinite()) return 1f
    val w = crownWeight.coerceIn(0f, 1f)
    val centrality = (1f - normDist.coerceIn(0f, 1f)).let { it * it * (3f - 2f * it) }
    return 1f + flare.coerceIn(0f, 0.12f) * w * centrality
}

/** 列表当前的滚动输入模式：触摸拖动 / 旋转表冠。 */
enum class ScrollInputMode {
    TOUCH,
    CROWN,
}

/**
 * 皇冠微展接到行缩放上的唯一入口（纯函数）。
 *
 * `uniform = minOf(1f, CrownFlare.rowScaleX(baseScale, normDist, crownWeight))`：
 * 光晕是**乘法**，不替换收边系数 —— 否则边缘行（0.76）会被光晕补回 1.0，收边白做；
 * 乘完再夹 1.0，上限就是布局宽。这个数**同时给 scaleX 与 scaleY**（见 [rowScaleFor]），
 * 所以表冠居中行只会等比放大到"恰好撑满布局宽"，不会出现只变宽的帧。
 */
object CrownFlare {

    /** 屏心峰值：1.04–1.06 之间的手调值。 */
    const val PeakScaleX = 1.05f

    /**
     * 行在 `graphicsLayer` 里的最终 `scaleX`。
     *
     * - 触摸态 / 非有限输入 → 原样返回 [baseScale]（行宽绝不呼吸）；
     * - 表冠态 → 乘上 [crownFlareScaleX] 的中心权重曲线，屏心最多 ×1.05。
     */
    fun rowScaleX(baseScale: Float, normDist: Float, crownWeight: Float): Float {
        if (!baseScale.isFinite()) return 1f
        if (!normDist.isFinite() || !crownWeight.isFinite()) return baseScale
        return baseScale * crownFlareScaleX(normDist = normDist, crownWeight = crownWeight)
    }
}

/**
 * 一行在 `graphicsLayer` 里最终的 `(scaleX, scaleY)`。
 *
 * 硬规则：卡片宽度锁死、只许等比缩放。所以这里**只返回一个数给两轴**，并且在
 * [listScaleForMode] 的双模收边曲线之上乘表冠中心微展，最后夹到 1.0 ——
 * 1.0 就是布局宽（官方视口 `[20..364] = 344px`），越界就会被圆屏剪掉。
 */
internal fun rowScaleScalarFor(
    centerY: Float,
    viewportHeight: Float,
    mode: ScrollInputMode,
    crownWeight: Float = if (mode == ScrollInputMode.CROWN) 1f else 0f,
    touchMinEdgeScale: Float = 0.84f,
    crownMinScale: Float = 0.74f,
): Float {
    val baseScale = listScaleForMode(
        centerY = centerY,
        viewportHeight = viewportHeight,
        mode = mode,
        crownWeight = crownWeight,
        touchMinEdgeScale = touchMinEdgeScale,
        crownMinScale = crownMinScale,
    )
    if (viewportHeight <= 0f || !centerY.isFinite()) return baseScale
    val halfH = viewportHeight / 2f
    val normDist = (abs(centerY - halfH) / halfH).coerceIn(0f, 1f)
    return minOf(
        1f,
        CrownFlare.rowScaleX(baseScale = baseScale, normDist = normDist, crownWeight = crownWeight),
    )
}

fun rowScaleFor(
    centerY: Float,
    viewportHeight: Float,
    mode: ScrollInputMode,
    crownWeight: Float = if (mode == ScrollInputMode.CROWN) 1f else 0f,
    touchMinEdgeScale: Float = 0.84f,
    crownMinScale: Float = 0.74f,
): Pair<Float, Float> {
    val uniform = rowScaleScalarFor(
        centerY = centerY,
        viewportHeight = viewportHeight,
        mode = mode,
        crownWeight = crownWeight,
        touchMinEdgeScale = touchMinEdgeScale,
        crownMinScale = crownMinScale,
    )
    return uniform to uniform
}

// 触摸收边时锚定朝向屏幕中心的一侧，避免缩小的半行高度变成额外间距。
internal fun touchEdgeOffset(center: Float, viewport: Float, height: Float, scale: Float, crown: Float): Float {
    if (viewport <= 0f) return 0f
    val side = ((viewport / 2f - center) / (viewport * 0.3f)).coerceIn(-1f, 1f)
    return side * height * (1f - scale) * 0.5f * (1f - crown.coerceIn(0f, 1f))
}

/**
 * 按输入模式与混合权重计算列表行在竖直中心 [centerY] 处的缩放系数。
 *
 * - [ScrollInputMode.TOUCH] (`crownWeight = 0f`)：视口中部 60% 保持 `1.0f`，上下边缘平滑收窄至 [touchMinEdgeScale]。
 * - [ScrollInputMode.CROWN] (`crownWeight = 1f`)：仅屏心保持 `1.0f`，任意偏离屏心的行平滑收窄至 [crownMinScale]。
 */
fun listScaleForMode(
    centerY: Float,
    viewportHeight: Float,
    mode: ScrollInputMode,
    crownWeight: Float = if (mode == ScrollInputMode.CROWN) 1f else 0f,
    touchMinEdgeScale: Float = 0.84f,
    crownMinScale: Float = 0.74f,
): Float {
    if (viewportHeight <= 0f || !centerY.isFinite()) return 1f
    val weight = crownWeight.coerceIn(0f, 1f)
    val touchMin = touchMinEdgeScale.coerceIn(0.1f, 1f)
    val crownMin = crownMinScale.coerceIn(0.1f, 1f)

    val halfH = viewportHeight / 2f
    val normDist = (abs(centerY - halfH) / halfH).coerceIn(0f, 1f)

    // Middle 60% of viewport (|y - H/2| <= 0.30*H => normDist <= 0.60) stays exact 1.0f in TOUCH mode.
    val touchEdgeT = ((normDist - 0.60f) / 0.40f).coerceIn(0f, 1f)
    val touchSmooth = touchEdgeT * touchEdgeT * (3f - 2f * touchEdgeT)
    val touchScale = 1f - (1f - touchMin) * touchSmooth

    val crownSmooth = normDist * normDist * (3f - 2f * normDist)
    val crownScale = 1f - (1f - crownMin) * crownSmooth

    return (touchScale + (crownScale - touchScale) * weight).coerceIn(minOf(touchMin, crownMin), 1f)
}

// ---------------------------------------------------------------------------
// 3. 逐行错峰入场 + 边缘淡出
// ---------------------------------------------------------------------------

/**
 * 一套动效参数。时长都在 120–300ms ——「丝滑」来自吸附与错峰，不是靠拉长时长。
 */
data class SilkyMotion(
    /** 相邻两行入场的时间差。 */
    val staggerMs: Long,
    /** 单行入场时长。 */
    val enterMs: Int,
    /** 入场时的竖直位移（从下方浮上来）。 */
    val enterSlide: Dp,
    /** 圆屏收边下限（交给 [CircleFit]）。 */
    val edgeScaleMin: Float,
    /** 贴边时的最低透明度。 */
    val edgeAlphaMin: Float,
    /**
     * 只有前几行播入场动画；再往后的行**直接是完成态**。
     *
     * 这一条是修一个真机事故：入场延迟原来是 `行号 × staggerMs`，滚到列表深处时
     * 序号 20 的行要等 800ms，这段时间 alpha 还是 0 —— 使劲转一下表冠，屏幕整片全黑，
     * 然后才慢慢浮上来。现在超过这个行号的行一进组合就是 1f，不淡入也不滑入。
     */
    val enterMaxIndex: Int = 4,
)

/** 两套目标风格的推荐值（旧五套的实测值，可直接用）。 */
object SilkyMotions {
    val M3e = SilkyMotion(
        staggerMs = 32,
        enterMs = 200,
        enterSlide = 6.dp,
        edgeScaleMin = 0.76f,
        // 0.55 在刚进页面时会把第 2 行读到像 disabled（真机 A4 证据）。
        // 抬到 0.78：屏心仍是 1.0，越靠边越淡，但"可读"这条底线不被穿透。
        edgeAlphaMin = 0.78f,
        enterMaxIndex = 4,
    )
    val Terminal = SilkyMotion(
        staggerMs = 18,
        enterMs = 120,
        enterSlide = 0.dp,
        edgeScaleMin = 0.73f,
        edgeAlphaMin = 0.90f,
        enterMaxIndex = 2,
    )

    /**
     * 第 [index] 行开始入场的延迟。
     *
     * 夹到 [SilkyMotion.enterMaxIndex]：错峰只在首屏内起作用，否则延迟随行号线性增长，
     * 深行会先黑很久再出现。
     */
    fun enterDelayMs(index: Int, motion: SilkyMotion): Long =
        index.coerceIn(0, motion.enterMaxIndex) * motion.staggerMs

    /** 这一行要不要播入场动画：只有首屏内的行播。 */
    fun playsEnter(index: Int, motion: SilkyMotion): Boolean = index < motion.enterMaxIndex

    /** 边缘透明度：`distance` 0=屏心，1=边。 */
    fun edgeAlpha(distance: Float, motion: SilkyMotion): Float =
        1f - (1f - motion.edgeAlphaMin) * distance.coerceIn(0f, 1f)
}

/**
 * 取动效参数，并尊重系统「关掉动效」。
 *
 * 关掉时把错峰 / 时长 / 位移归零，但**保留边缘淡出**（那是圆屏可读性，不是装饰动画）。
 */
@Composable
fun rememberSilkyMotion(base: SilkyMotion): SilkyMotion {
    val enabled = LocalAnimationsEnabled.current
    return if (enabled) base else base.copy(staggerMs = 0, enterMs = 0, enterSlide = 0.dp)
}

/**
 * 入场进度 0f→1f。
 *
 * 用 [Animatable] 而不是 `animateFloatAsState`：测试能 `advanceTimeBy` 等它真跑完，
 * 断言不会因为动画没结束而随机失败。
 *
 * 两个刻意的行为：
 * 1. 只给首屏内的行播动画（见 [SilkyMotions.playsEnter]），其余行**一进组合就是完成态** ——
 *    否则使劲转表冠时，新进视口的行会先黑一段时间再慢慢浮上来。
 * 2. 用弹簧而不是 tween：落位带一点回弹，是谷歌 Material 的默认手感。
 */
@Composable
internal fun rememberEnterState(index: Int, motion: SilkyMotion): State<Float> {
    val animates = motion.enterMs > 0 && SilkyMotions.playsEnter(index, motion)
    val anim = remember(index, motion) { Animatable(if (animates) 0f else 1f) }
    LaunchedEffect(index, motion) {
        if (!SilkyMotions.playsEnter(index, motion) || motion.enterMs <= 0) {
            anim.snapTo(1f)
            return@LaunchedEffect
        }
        val delayMs = SilkyMotions.enterDelayMs(index, motion)
        if (delayMs > 0) delay(delayMs)
        anim.animateTo(
            targetValue = 1f,
            animationSpec = spring(
                dampingRatio = 0.85f,
                stiffness = Spring.StiffnessMediumLow,
            ),
        )
    }
    return anim.asState()
}

// 页面持有首屏各行的时间轴。Lazy 列表回收或重新创建行不会重置进度。
internal val LocalRowEntries = staticCompositionLocalOf<List<State<Float>>?> { null }

@Composable
fun rememberEnterProgress(index: Int, motion: SilkyMotion): Float =
    rememberEnterState(index, motion).value

/** 把入场进度用到一行上：透明度 + 竖直位移。 */
fun Modifier.silkyEnter(progress: Float, motion: SilkyMotion): Modifier = this.graphicsLayer {
    val p = progress.coerceIn(0f, 1f)
    alpha = p
    translationY = (1f - p) * motion.enterSlide.toPx()
}

/** 上报「离屏幕中心的比例」（0=正中，1=上下边缘）。 */
fun Modifier.reportEdgeDistance(state: MutableState<Float>): Modifier = this.onGloballyPositioned { coords ->
    val centerY = coords.positionInRoot().y + coords.size.height / 2f
    val parentHeight = coords.parentLayoutCoordinates?.size?.height?.toFloat() ?: 0f
    if (parentHeight > 0f) {
        val half = parentHeight / 2f
        state.value = (abs(centerY - half) / half).coerceIn(0f, 1f)
    }
}

/**
 * 边缘**只做淡出**。
 *
 * 几何缩放已经由 [CircleFit] 做过一次，这里再乘一次会让同一行被压两遍（越靠边越扁）。
 * 不用官方 `scrollProgress`：它在 material3 里是 `DrawScope` 的成员扩展属性，普通 lambda 取不到。
 */
fun Modifier.silkyEdgeFade(distance: () -> Float, motion: SilkyMotion): Modifier = this.graphicsLayer {
    // 距离在绘制阶段读：滚动时只失效绘制，不推翻整行的组合 —— 这是"文字乱跳而框没跟上"的根因
    alpha = SilkyMotions.edgeAlpha(distance(), motion)
}

/** 一行的完整装饰：上报边缘距离 → 边缘淡出 → 入场位移。 */
@Composable
fun Modifier.silkyRow(index: Int, motion: SilkyMotion, playEnter: Boolean = true): Modifier {
    val distance = remember { mutableFloatStateOf(0f) }
    val page = LocalRowEntries.current
    val entry = when {
        !playEnter || !SilkyMotions.playsEnter(index, motion) -> null
        page != null -> page.getOrNull(index)
        else -> rememberEnterState(index, motion)
    }
    return this
        .reportEdgeDistance(distance)
        .silkyEdgeFade({ distance.floatValue }, motion)
        .then(if (entry == null) Modifier else Modifier.graphicsLayer {
            val p = entry.value.coerceIn(0f, 1f)
            alpha = p
            translationY = (1f - p) * motion.enterSlide.toPx()
        })
}

// ---------------------------------------------------------------------------
// 4. 终端式「按行滚动」（不吸附）
// ---------------------------------------------------------------------------

/**
 * 把表冠的像素增量累计成整行数，余数留给下一次。
 *
 * 终端是连续日志流，逐行吸附会破坏 `tail -f` 的手感，所以它**不用** `snapBehavior`。
 *
 * @return `first` = 新的余数，`second` = 本次应滚的行数（可正可负）
 */
fun rotaryLinesToScroll(remainder: Float, deltaPx: Float, linePx: Float): Pair<Float, Int> {
    if (linePx <= 0f) return remainder to 0
    val total = remainder + deltaPx
    val lines = (total / linePx).toInt()
    return (total - lines * linePx) to lines
}

// ---------------------------------------------------------------------------
// 5. 可复制的整屏示例（含时间与指示器）
// ---------------------------------------------------------------------------

/**
 * 最小可用示例：时间、滚动指示器、吸附、表冠、圆屏收边、错峰入场一次配齐。
 *
 * 新设置页照这个骨架长，只把卡片内容换成真实行即可。
 */
@Composable
fun SilkyListScreen(
    rows: List<String>,
    onRowClick: (Int) -> Unit = {},
    motion: SilkyMotion = SilkyMotions.M3e,
) {
    val state = rememberTransformingLazyColumnState()
    val effective = rememberSilkyMotion(motion)

    ScreenScaffold(
        scrollState = state,
        timeText = { TimeText() },
        scrollIndicator = { ScrollIndicator(state) },
    ) { contentPadding ->
        TransformingLazyColumn(
            state = state,
            contentPadding = contentPadding,
            modifier = Modifier.silkyRotary(state),
        ) {
            items(rows.size) { index ->
                val label = rows[index]
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .silkyRow(index, effective),
                ) {
                    CircleFit(minScale = effective.edgeScaleMin) {
                        Card(onClick = { onRowClick(index) }, modifier = Modifier.fillMaxWidth()) {
                            Text(text = label)
                        }
                    }
                }
            }
        }
    }
}

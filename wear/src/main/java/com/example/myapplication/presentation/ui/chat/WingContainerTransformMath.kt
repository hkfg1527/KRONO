package com.example.myapplication.presentation.ui.chat

import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.myapplication.presentation.ui.metrics.ScreenMetrics
import com.example.myapplication.presentation.ui.theme.Wear
import kotlin.math.hypot
import kotlin.math.min

/**
 * P-M3E M2：左翼 → 文字输入框 container transform 的纯几何 / 纯插值层（JVM 可单测）。
 *
 * 翼几何常数一一对应 [com.example.myapplication.presentation.ui.BottomInteractiveBlock]
 * 的真实布局：底栏常驻高度 58dp（IdleBlockHeight）+ 底距 18dp → 翼中心 y = H − 47；
 * 翼命中区 44dp（Wear.Size.Touch）、翼中心 x = W/2 − 49dp。
 * 在 192dp（384px）小圆屏上，含 5% expressive 位移过冲时外缘仍 ≤ 93.1dp < 96dp（零裁切）。
 */
object WingContainerTransformMath {

    /**
     * 形变起始容器直径 = **翼的可见直径**（34dp，[BottomBarVisualMetrics.WingVisualDiameter]）。
     *
     * 曾经取的是命中区 44dp（`Wear.Size.Touch`）：收回到位那一刻画布还是 44dp 的圆，
     * 静态翼面（34dp）紧接着出现，真机上就是"先闪一下大一圈的旧圆，再突然缩小"。
     * 容器形变的起点必须是**看得见的那颗圆**，不是可点区域的方框。
     */
    val WingSizeDp: Dp = ScreenMetrics.WingVisualDiameterDp.dp

    /** 触控命中区直径（44dp）：只用于圆屏裁切校验，不参与形变几何。 */
    val WingTouchSizeDp: Dp = ScreenMetrics.WingTouchDiameterDp.dp

    /** 翼中心相对屏中线的水平偏移：x = W/2 − 49dp（与 52dp 主键留 1dp 缝，192dp 屏下过冲零裁切）。 */
    val WingCenterOffsetXDp: Dp = ScreenMetrics.WingCenterOffsetDp.dp

    /** 底栏常驻高度（IdleBlockHeight）：翼竖直居中于栏内。 */
    val BarHeightDp: Dp = ScreenMetrics.BottomBarBlockHeightDp.dp

    /** 底栏底距（ChatScreen.BottomBarBottomInset）：抬到 18dp 避开 192dp 圆屏底部窄弦裁切。 */
    val BottomInsetDp: Dp = ScreenMetrics.BottomBarBottomInsetDp.dp

    fun wingFitsInsideRoundScreen(
        metrics: ScreenMetrics,
        overshootMultiplier: Float = 1.05f,
    ): Boolean {
        val w = metrics.widthDp
        val h = metrics.heightDp
        val radius = min(w, h) / 2f
        if (radius <= 0f) return false
        val dx = WingCenterOffsetXDp.value * overshootMultiplier
        val wingCenterY = h - BottomInsetDp.value - BarHeightDp.value / 2f
        val dy = wingCenterY - h / 2f
        val wingRadius = WingTouchSizeDp.value / 2f
        return hypot(dx, dy) + wingRadius <= radius
    }

    fun wingFitsInsideRoundScreen(
        screenWidth: Dp,
        screenHeight: Dp,
        overshootMultiplier: Float = 1.05f,
    ): Boolean = wingFitsInsideRoundScreen(
        ScreenMetrics.of(screenWidth.value, screenHeight.value),
        overshootMultiplier,
    )

    /** 图标反缩放倍率：抵消容器缩小，让 15×11dp 键盘图标在退场全过程保持原始尺寸不糊缩。 */
    fun iconCounterScale(containerScale: Float): Float = 1f / containerScale.coerceAtLeast(0.20f)

    /** 形变起始圆角 = 翼半径 22dp。 */
    val StartArcRadiusDp: Dp = WingSizeDp / 2f

    /** 遮罩基线系数：终态遮罩 = Bg × 0.9（与旧弹窗同款观感）。 */
    const val ScrimAlphaFraction = 0.9f

    /**
     * 左翼的屏幕 rect（dp 系）：240dp 屏 = Rect(48,177,92,221)。
     */
    fun wingStartRectDp(metrics: ScreenMetrics, forRightWing: Boolean = false): Rect {
        val screenWidthDp = metrics.widthDp.dp
        val screenHeightDp = metrics.heightDp.dp
        val centerX = if (forRightWing) {
            screenWidthDp / 2f + WingCenterOffsetXDp
        } else {
            screenWidthDp / 2f - WingCenterOffsetXDp
        }
        val centerY = screenHeightDp - BottomInsetDp - BarHeightDp / 2f
        val half = WingSizeDp / 2f
        return Rect(
            (centerX - half).value,
            (centerY - half).value,
            (centerX + half).value,
            (centerY + half).value
        )
    }

    fun wingStartRectDp(w: Dp, h: Dp): Rect =
        wingStartRectDp(ScreenMetrics.of(w.value, h.value), forRightWing = false)

    /** 右翼的屏幕 rect（dp 系，左右翼对称镜像，供 SessionDrawer 悬浮 M3E 卡片容器变形起点使用）。 */
    fun rightWingStartRectDp(metrics: ScreenMetrics): Rect =
        wingStartRectDp(metrics, forRightWing = true)

    fun rightWingStartRectDp(w: Dp, h: Dp): Rect =
        rightWingStartRectDp(ScreenMetrics.of(w.value, h.value))

    /**
     * 容器圆角从翼圆半径连续长到 [endRadius]（默认卡片圆角 Wear.Radius.Card 24dp）。
     *
     * 左翼文字输入卡的落定圆角要吃官方 CornerLarge 26dp（见 MultimodalDialogShape），
     * 由调用方显式传 [endRadius]；默认 24dp 保持既有翼形变语义不变。
     * 属尺寸通道：scaleSafe 必不过冲，但这里仍按 0..1 夹取保证纯函数自洽。
     */
    fun arcRadiusDp(sizeProgress: Float, endRadius: Dp = Wear.Radius.Card): Dp {
        val p = sizeProgress.coerceIn(0f, 1f)
        return StartArcRadiusDp + (endRadius - StartArcRadiusDp) * p
    }

    /**
     * 逐帧形变量。内容布局在**最终 rect**，动画期只做 graphicsLayer 变换（不触发 re-layout）：
     * - scale：startSize→endSize 按 sizeProgress 插值（p=0 恰为 startSize/endSize）；
     * - 平移 = (start.center − end.center) × (1 − positionProgress)：p=0 把位于最终 rect 的
     *   内容搬到翼上、p=1 回到布局原位 —— 与"内容位于最终 rect"互补的标准 container-transform 式；
     * - 位置与尺寸双通道独立（位置过冲不拖动尺寸，尺寸滞后不拖动位置）；
     * - 四个 alpha 全部 clamp(0..1)：position 过冲（expressive 空间档允许）不泄漏到颜色上。
     */
    fun morphTransformOf(
        start: Rect,
        end: Rect,
        positionProgress: Float,
        sizeProgress: Float
    ): WingMorphTransform {
        val travel = 1f - positionProgress
        val position = positionProgress.coerceIn(0f, 1f)
        return WingMorphTransform(
            scaleX = scaleComponent(start.width, end.width, sizeProgress),
            scaleY = scaleComponent(start.height, end.height, sizeProgress),
            translationX = (start.center.x - end.center.x) * travel,
            translationY = (start.center.y - end.center.y) * travel,
            // 尺寸弹簧不会过冲。小于三成时仅显示翼图标，避免缩小的表单叠在图标上。
            contentAlpha = ((sizeProgress - 0.3f) / 0.7f).coerceIn(0f, 1f),
            wingGlyphAlpha = (1f - sizeProgress / 0.3f).coerceIn(0f, 1f),
            scrimAlpha = position * ScrimAlphaFraction,
            borderAlpha = position
        )
    }

    /** 单轴 scale 分量：startSize→endSize 按 sizeProgress 插值；end 为 0 时退化 1（防 NaN 毒化图层）。 */
    private fun scaleComponent(startSize: Float, endSize: Float, sizeProgress: Float): Float {
        if (endSize <= 0f) return 1f
        val startFraction = startSize / endSize
        return startFraction + (1f - startFraction) * sizeProgress
    }
}

/** 右翼两级菜单的层级（根级 → 模型管理 / 会话管理子页）。 */
enum class WingMenuPage {
    Root,
    Model,
    Session;

    companion object {
        /** 根级展开出来的子页，顺序即根级大条目的自上而下顺序。 */
        val subPages: List<WingMenuPage> = listOf(Model, Session)
    }
}

/** 右翼菜单的层级状态：[stack] 是来路，非空即有返回键可用。 */
data class WingMenuState(
    val page: WingMenuPage = WingMenuPage.Root,
    val stack: List<WingMenuPage> = emptyList(),
)

/**
 * 根级 ↔ 子页的状态机（纯逻辑，无 Compose）。
 *
 * 只保证一件事：**来路不丢**。`stack` 是完整的历史，返回时逐级回退；
 * 动画方向（正向推进 / 反向反演）由 `page` 与 [WingMenuState.stack] 的深度差决定，
 * 所以这里不需要额外的 `direction` 字段，也就没有"方向和状态对不上"的可能。
 */
object WingMenuHierarchy {

    fun initial(): WingMenuState = WingMenuState()

    fun enter(state: WingMenuState, page: WingMenuPage): WingMenuState =
        if (page == state.page) state else WingMenuState(page = page, stack = state.stack + state.page)

    fun back(state: WingMenuState): WingMenuState =
        if (state.page == WingMenuPage.Root || state.stack.isEmpty()) {
            // 根级再返回不是"退出抽屉"，而是没有可回退的层级 —— 由调用方决定是否 close
            state
        } else {
            WingMenuState(page = state.stack.last(), stack = state.stack.dropLast(1))
        }

    fun depth(state: WingMenuState): Int = state.stack.size

    fun isRoot(state: WingMenuState): Boolean = state.page == WingMenuPage.Root
}

/**
 * 右翼两级菜单「同一个圆角容器原地变形」的纯数学（JVM 可单测）。
 *
 * 与左翼的曲率语言保持同一族：左翼命中区是 44dp 圆（半径 22dp，见 [WingContainerTransformMath.arcRadiusDp]），
 * 根卡取其上的 24dp（= `Wear.Radius.Card`），子页再长到 34dp —— 22 / 24 / 34 是一条
 * "越像页面，圆角越大"的单调阶梯，两翼不会出现一套圆一套方的割裂。
 *
 * 三条硬约束（都有单测钉着）：
 * 1. **圆角 / 内缩 / 位移全部走 clamp(0..1) 的确定性插值**：expressive 弹簧允许过冲，
 *    但过冲只准留在时间轴上，绝不准漏进几何通道（否则真机上会看到卡片"抖一下"）；
 * 2. **内容缩放恒为 1f**：用户红线是"从已存在状态开始"，不许从 0 缩放冒出；
 * 3. **错峰只由行号决定**：`childProgress` 是唯一来源，UI 里不许再写 if (index == 0) 的延迟。
 *
 * 弹簧数字与设置页 T2 的接管手感同源（`SettingsContainerTransform` 的 0.78 / 380）：
 * 同一只手在设置页和会话抽屉里推开容器，回弹的"重量"必须一样。
 */
object WingMenuTransformMath {

    /** 根卡圆角：与 `Wear.Radius.Card` 同值，保证与设置页卡片同一族。 */
    val RootCornerDp: Dp = Wear.Radius.Card

    /** 子页圆角：容器接管整页后放大一档，读作"这是一页"，不再是一张卡。 */
    val SubPageCornerDp: Dp = 34.dp

    /** 根卡左右内缩：圆屏两侧留出安全弦。 */
    val RootInsetDp: Dp = 10.dp

    /** 子页左右内缩：几乎贴满，仍是圆角容器。 */
    val SubPageInsetDp: Dp = 2.dp

    /** 根卡顶部内缩：与标题行拉开呼吸。 */
    val RootTopInsetDp: Dp = 10.dp

    /** 子页顶部内缩：内容从标题行下沿直接开始。 */
    val SubPageTopInsetDp: Dp = 0.dp

    /** 内容缩放恒为 1f —— 不是"从 0 缩放冒出"的反面教材，而是唯一允许的取值。 */
    const val ContentScale = 1f

    /** 子项入场时的下沉位移。 */
    val ChildRiseDp: Dp = 10.dp

    /** 错峰总跨度：最后一项的窗口起点占 p 的比例（1 − StaggerSpan = 收尾窗口宽度）。 */
    const val StaggerSpan = 0.45f

    /** 单个子项的淡入窗口宽度（p 的比例）；StaggerSpan + ChildWindow = 1，保证 p=1 时全部落定。 */
    const val ChildWindow = 0.55f

    /** 与设置页 T2 接管同一组数字（见 `SettingsContainerTransform`）。 */
    const val MorphDampingRatio = 0.78f
    const val MorphStiffness = 380f

    fun morphSpring(): SpringSpec<Float> = spring(
        dampingRatio = MorphDampingRatio,
        stiffness = MorphStiffness,
    )

    fun cornerRadiusDp(progress: Float): Dp = lerpDp(RootCornerDp, SubPageCornerDp, progress)

    fun horizontalInsetDp(progress: Float): Dp = lerpDp(RootInsetDp, SubPageInsetDp, progress)

    fun topInsetDp(progress: Float): Dp = lerpDp(RootTopInsetDp, SubPageTopInsetDp, progress)

    /** 恒 1f（见类注释第 2 条）。保留函数形态是为了让 UI 只有一个取值入口。 */
    fun contentScale(progress: Float): Float = ContentScale

    /**
     * 第 [index] 个子项在整体进度 [progress] 下的自身进度（0..1）。
     *
     * - [count] ≤ 1 时没有错峰可言，直接返回整体进度；
     * - [reversed] 用于返回方向：窗口按行号镜像翻转，于是"最后进来的先走"；
     * - 任何 p 都 clamp(0..1)，弹簧过冲不会让透明度溢出。
     */
    fun childProgress(
        progress: Float,
        index: Int,
        count: Int,
        reversed: Boolean = false,
    ): Float {
        val safeCount = count.coerceAtLeast(1)
        val global = progress.coerceIn(0f, 1f)
        if (safeCount <= 1) return global
        val safeIndex = index.coerceIn(0, safeCount - 1)
        val slot = if (reversed) safeCount - 1 - safeIndex else safeIndex
        val start = slot.toFloat() / (safeCount - 1) * StaggerSpan
        return ((global - start) / ChildWindow).coerceIn(0f, 1f)
    }

    /** 第 [index] 个子项的下沉位移：进度 0 时沉 [distance]，落定后归零。 */
    fun childRiseDp(
        progress: Float,
        index: Int,
        count: Int,
        reversed: Boolean = false,
        distance: Dp = ChildRiseDp,
    ): Dp {
        val settled = childProgress(progress, index, count, reversed)
        return (distance.value * (1f - settled)).dp
    }

    /** 层级 → 容器变形进度的目标值：根级 0f，任何子页 1f。 */
    fun progressTarget(page: WingMenuPage): Float =
        if (page == WingMenuPage.Root) 0f else 1f

    /** 窄屏阈值（真源：[ScreenMetrics.CompactWidthThresholdDp]）：192dp 真表在此之下，240dp 模拟器在上。 */
    const val CompactPageWidthThreshold = ScreenMetrics.CompactWidthThresholdDp

    /**
     * 窄屏（小于 210dp）是否改用紧凑档：真机 384px/192dp 上「标题 + hero + 主按钮 + 两颗大条目」
     * 必须在**不滚动**的前提下全部进弧内，否则第二颗条目与「立即压缩」会被圆屏切掉（真机实测）。
     */
    fun heroIsCompact(screenWidthDp: Float): Boolean = ScreenMetrics.ofWidth(screenWidthDp).isCompact

    /** 紧凑档 hero 的高度上限；宽屏保持原来的三行版。 */
    fun heroMaxHeightDp(screenWidthDp: Float): Dp =
        ScreenMetrics.ofWidth(screenWidthDp).heroMaxHeightDp.dp

    /** hero 主文案允许的行数：紧凑档单行省略，宽屏两行。 */
    fun heroPrimaryMaxLines(screenWidthDp: Float): Int =
        ScreenMetrics.ofWidth(screenWidthDp).heroPrimaryMaxLines

    /** 根级大条目是否显示次行：紧凑档只留标题（把高度让给"不滚动看全"）。 */
    fun rootEntryShowsSubtitle(screenWidthDp: Float): Boolean =
        ScreenMetrics.ofWidth(screenWidthDp).rootEntryShowsSubtitle

    /** 两端插值并夹取到 0..1：几何通道绝不过冲。 */
    private fun lerpDp(from: Dp, to: Dp, progress: Float): Dp {
        val t = progress.coerceIn(0f, 1f)
        return (from.value + (to.value - from.value) * t).dp
    }
}

/** 一次逐帧形变的全部输出。alpha 值域 0..1（scrim 上限 [WingContainerTransformMath.ScrimAlphaFraction]）。 */
data class WingMorphTransform(
    val scaleX: Float,
    val scaleY: Float,
    val translationX: Float,
    val translationY: Float,
    val contentAlpha: Float,
    val wingGlyphAlpha: Float,
    val scrimAlpha: Float,
    val borderAlpha: Float
)

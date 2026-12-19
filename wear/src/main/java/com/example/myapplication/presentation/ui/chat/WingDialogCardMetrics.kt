package com.example.myapplication.presentation.ui.chat

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.myapplication.presentation.ui.metrics.ScreenMetrics
import kotlin.math.min
import kotlin.math.sqrt

/**
 * TextInputDialog 卡片的官方比例几何（JVM 可单测）。
 *
 * 官方 androidx.wear.compose.material3 1.7.1 的 Dialog 是全屏独立窗口（javap DialogKt 实证：
 * `Dialog(visible, onDismissRequest, modifier, properties, content)`，自带 fade/scale 进出场
 * 与 SwipeToDismissBox），容纳不了左翼 container transform 的自绘宿主 —— 因此按官方
 * 默认比例语义（javap PaddingDefaults / AlertDialogDefaults 实证）重排自绘卡片：
 * - 水平边距 = 屏宽 × 5.2%（`horizontalContentPaddingPercentage = 5.2f`）；
 * - 垂直边距 = 屏高 × 10%（`verticalContentPaddingPercentage = 10.0f`）；
 * - 内容组间距 = spacedBy(4.dp)（`AlertDialogDefaults.VerticalArrangement`）。
 *
 * 单位约定：入参出参都是 dp 系，卡片 rect 随屏尺寸纯比例推导，绝不写死尺寸。
 */
object WingDialogCardMetrics {

    /**
     * 水平边距占屏宽百分比（1.7.1 javap：PaddingDefaults.horizontalContentPaddingPercentage）。
     *
     * 数值本体收在 [ScreenMetrics]（容器变形与输入卡必须同一份比例），这里只做 dp 系包装。
     */
    const val HorizontalMarginPercent = ScreenMetrics.DialogHorizontalMarginPercent

    /** 垂直边距占屏高百分比（1.7.1 javap：PaddingDefaults.verticalContentPaddingPercentage）。 */
    const val VerticalMarginPercent = ScreenMetrics.DialogVerticalMarginPercent

    /** 单侧水平边距：屏宽 × 5.2%。 */
    fun horizontalMarginDp(screenWidth: Dp): Dp = screenWidth * (HorizontalMarginPercent / 100f)

    /** 单侧垂直边距：屏高 × 10%。 */
    fun verticalMarginDp(screenHeight: Dp): Dp = screenHeight * (VerticalMarginPercent / 100f)

    /** 卡片宽：屏宽减去两侧官方水平边距。 */
    fun cardWidthDp(screenWidth: Dp): Dp = screenWidth - horizontalMarginDp(screenWidth) * 2f

    /** 卡片高：屏高减去上下官方垂直边距。 */
    fun cardHeightDp(screenHeight: Dp): Dp = screenHeight - verticalMarginDp(screenHeight) * 2f

    /** 卡片在屏幕上的预估最终 rect（dp 系），首帧无需等待 onGloballyPositioned 即可直接定位。 */
    fun cardRectDp(screenWidth: Dp, screenHeight: Dp): Rect {
        val mx = horizontalMarginDp(screenWidth).value
        val my = verticalMarginDp(screenHeight).value
        return Rect(mx, my, screenWidth.value - mx, screenHeight.value - my)
    }

    /** 圆屏下卡片安全圆角（dp）：随直径适配，保证四角贴合圆屏弧线。 */
    fun roundCardCornerRadiusDp(screenWidth: Dp, screenHeight: Dp): Dp {
        val diameter = min(screenWidth.value, screenHeight.value)
        return if (diameter < 200f) 28.dp else 32.dp
    }

    /**
     * 圆屏安全内接卡片尺寸（dp）：在保留官方宽高比的前提下缩放，确保圆角矩形四个角
     * 严格落在物理圆周以内（留出 [edgeMarginDp] 余量），消除圆屏四角裁剪。
     * 非圆屏直接返回 [cardWidthDp] × [cardHeightDp]。
     */
    fun safeCardSizeDp(
        screenWidth: Dp,
        screenHeight: Dp,
        isRound: Boolean,
        cornerRadiusDp: Dp = if (isRound) roundCardCornerRadiusDp(screenWidth, screenHeight) else 26.dp,
        edgeMarginDp: Dp = 3.dp,
    ): Pair<Dp, Dp> {
        val baseW = cardWidthDp(screenWidth).value
        val baseH = cardHeightDp(screenHeight).value
        if (!isRound) return baseW.dp to baseH.dp
        val maxRadius = (min(screenWidth.value, screenHeight.value) / 2f - edgeMarginDp.value).coerceAtLeast(1f)
        val r = cornerRadiusDp.value.coerceIn(0f, min(baseW, baseH) / 2f)
        fun farthestCorner(scale: Float): Float {
            val dx = (baseW * scale / 2f - r).coerceAtLeast(0f)
            val dy = (baseH * scale / 2f - r).coerceAtLeast(0f)
            return sqrt(dx * dx + dy * dy) + r
        }
        if (farthestCorner(1f) <= maxRadius) return baseW.dp to baseH.dp
        var lo = 0.5f
        var hi = 1f
        repeat(20) {
            val mid = (lo + hi) / 2f
            if (farthestCorner(mid) <= maxRadius) lo = mid else hi = mid
        }
        return (baseW * lo).dp to (baseH * lo).dp
    }

    /** 圆屏感知的卡片最终 rect（dp 系），与 [safeCardSizeDp] 同源。 */
    fun safeCardRectDp(screenWidth: Dp, screenHeight: Dp, isRound: Boolean): Rect {
        val (w, h) = safeCardSizeDp(screenWidth, screenHeight, isRound)
        val left = (screenWidth.value - w.value) / 2f
        val top = (screenHeight.value - h.value) / 2f
        return Rect(left, top, left + w.value, top + h.value)
    }
}

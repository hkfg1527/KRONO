package com.example.myapplication.presentation.ui.chat

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 缺陷 B 的纯几何层：TextInputDialog 卡片按官方 M3 比例语义取尺寸。
 *
 * 官方 androidx.wear.compose.material3 1.7.1 的 Dialog 是全屏独立窗口（javap DialogKt），
 * 装不下左翼 container transform 的自绘宿主；自绘卡片改吃官方默认比例（javap PaddingDefaults）：
 * 水平边距 = 屏宽 × 5.2%、垂直边距 = 屏高 × 10%。断言数值即红光表 —— 旧实现是
 * 内容自包裹卡片（外层 padding Lg=16dp 约束下宽恒 208dp、高随内容 ≈124dp），
 * 这两条尺寸断言对旧行为都是红的。
 */
class WingDialogCardMetricsTest {

    @Test
    fun cardOnThe240dpScreenTakesTheOfficialMargins() {
        // 240dp 圆屏（480px ÷ 2.0 密度）：水平边距 12.48dp、垂直边距 24dp
        assertEquals(12.48f, WingDialogCardMetrics.horizontalMarginDp(240.dp).value, 1e-3f)
        assertEquals(24f, WingDialogCardMetrics.verticalMarginDp(240.dp).value, 1e-3f)
        assertEquals(
            "卡片宽 = 屏宽 − 两侧官方水平边距：208dp（旧自包裹宽）必须变成官方比例的 215.04dp",
            215.04f,
            WingDialogCardMetrics.cardWidthDp(240.dp).value,
            1e-2f
        )
        assertEquals(
            "卡片高 = 屏高 − 上下官方垂直边距：旧内容自包裹 ≈124dp 必须变成官方比例的 192dp",
            192f,
            WingDialogCardMetrics.cardHeightDp(240.dp).value,
            1e-2f
        )
    }

    @Test
    fun cardFollowsTheScreenSizeInsteadOfHardcoding() {
        // 192dp 屏（WearTokens 实测版面）：同一套比例推导，不出现任何写死的卡片尺寸
        assertEquals(172.032f, WingDialogCardMetrics.cardWidthDp(192.dp).value, 1e-2f)
        assertEquals(153.6f, WingDialogCardMetrics.cardHeightDp(192.dp).value, 1e-2f)
    }

    @Test
    fun theCardScalesProportionallyWithTheScreen() {
        // 差异化数据三角验证：尺寸是屏尺寸的纯比例函数，翻倍屏即翻倍卡
        assertEquals(
            WingDialogCardMetrics.cardWidthDp(240.dp).value * 2f,
            WingDialogCardMetrics.cardWidthDp(480.dp).value,
            1e-2f
        )
        assertEquals(
            WingDialogCardMetrics.cardHeightDp(240.dp).value * 2f,
            WingDialogCardMetrics.cardHeightDp(480.dp).value,
            1e-2f
        )
    }

    @Test
    fun theCardStaysInsideTheScreenAndClearsTheWingOrigin() {
        // 边界：卡片必须严格小于屏幕（四周留边），两轴都必须大于翼（44dp 形变起点）
        for (side in listOf(192.dp, 240.dp)) {
            val width = WingDialogCardMetrics.cardWidthDp(side)
            val height = WingDialogCardMetrics.cardHeightDp(side)
            assertTrue("卡片不能撑出圆屏", width < side && height < side)
            assertTrue(
                "卡片必须大于 44dp 的翼，container transform 才有收敛方向",
                width > WingContainerTransformMath.WingSizeDp &&
                    height > WingContainerTransformMath.WingSizeDp
            )
        }
    }

    @Test
    fun cardRectMatchesOfficialHorizontalAndVerticalMargins() {
        val rect240 = WingDialogCardMetrics.cardRectDp(240.dp, 240.dp)
        assertEquals(12.48f, rect240.left, 1e-2f)
        assertEquals(24f, rect240.top, 1e-2f)
        assertEquals(227.52f, rect240.right, 1e-2f)
        assertEquals(216f, rect240.bottom, 1e-2f)

        val rect192 = WingDialogCardMetrics.cardRectDp(192.dp, 192.dp)
        assertEquals(9.984f, rect192.left, 1e-2f)
        assertEquals(19.2f, rect192.top, 1e-2f)
    }

    @Test
    fun roundSafeCardKeepsAllFourCornersInsideTheCircle() {
        for (diameter in listOf(192f, 233f, 240f)) {
            val r = WingDialogCardMetrics.roundCardCornerRadiusDp(diameter.dp, diameter.dp).value
            val (w, h) = WingDialogCardMetrics.safeCardSizeDp(
                screenWidth = diameter.dp,
                screenHeight = diameter.dp,
                isRound = true,
                cornerRadiusDp = r.dp,
            )
            val dx = (w.value / 2f - r).coerceAtLeast(0f)
            val dy = (h.value / 2f - r).coerceAtLeast(0f)
            val farthest = kotlin.math.sqrt(dx * dx + dy * dy) + r
            assertTrue(
                "${diameter}dp 圆屏卡片最远角 ${farthest}dp 必须严格小于半径 ${diameter / 2f}dp",
                farthest <= diameter / 2f - 2.9f,
            )
        }
        // 非圆屏保持原始比例尺寸
        val (rectW, rectH) = WingDialogCardMetrics.safeCardSizeDp(240.dp, 280.dp, isRound = false)
        assertEquals(WingDialogCardMetrics.cardWidthDp(240.dp).value, rectW.value, 1e-2f)
        assertEquals(WingDialogCardMetrics.cardHeightDp(280.dp).value, rectH.value, 1e-2f)
    }
}

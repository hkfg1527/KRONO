package com.example.myapplication.presentation.ui.chat

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.dp
import com.example.myapplication.presentation.ui.BottomBarVisualMetrics
import com.example.myapplication.readProjectFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P-M3E M2 container transform 纯几何/纯插值层的 TDD 锁定。
 *
 * 翼几何对应 [com.example.myapplication.presentation.ui.BottomInteractiveBlock] 真实布局：
 * IdleBlockHeight 58dp + 底距 18dp → 翼中心 y = H − 47；翼**可见**直径 34dp
 * （BottomBarVisualMetrics.WingVisualDiameter，触控命中区另算 44dp）、翼中心 x = W/2 − 49dp。
 * 起始 rect 由常数推导（lead 已拍板 A 方案），绝不硬编码。
 *
 * 起始直径必须是可见圆而不是 44dp 命中框：否则收起尾帧会先闪一颗大一圈的旧圆再跳成小圆。
 *
 * 过冲分流（WearTokens.kt:104 硬约束）：位移通道允许过冲（expressive 空间档 0.75/350），
 * 尺寸通道必不过冲（scaleSafe 1.0/500）；四个 alpha 全部 clamp(0..1)。
 */
class WingContainerTransformMathTest {

    private val wingStart = WingContainerTransformMath.wingStartRectDp(240.dp, 240.dp)

    /** 与卡面（surfaceContainer 卡）同一族的 208×180 最终 rect，仅作插值参照。 */
    private val cardEnd = Rect(16f, 30f, 224f, 210f)

    @Test
    fun wingStartRectOnA240dpScreenMatchesTheLeftWingGeometry() {
        assertEquals(
            "起始 rect 必须落在左翼（中心 W/2−49, H−47）的 34dp 可见圆上",
            Rect(54f, 176f, 88f, 210f),
            wingStart
        )
    }

    @Test
    fun wingStartRectFollowsTheScreenSizeInsteadOfHardcoding() {
        assertEquals(
            "192dp 屏（WearTokens 实测版面）：中心 (47,145)，同一套常数推导",
            Rect(30f, 128f, 64f, 162f),
            WingContainerTransformMath.wingStartRectDp(192.dp, 192.dp)
        )
    }

    @Test
    fun bothWingsFitInsideRoundScreenWithoutClippingEvenWithOvershoot() {
        assertTrue(
            "192dp 圆屏含 5% 过冲时两翼外缘不得超出 96dp 半径",
            WingContainerTransformMath.wingFitsInsideRoundScreen(192.dp, 192.dp, overshootMultiplier = 1.05f)
        )
        assertTrue(
            "240dp 圆屏含 5% 过冲时两翼外缘不得超出 120dp 半径",
            WingContainerTransformMath.wingFitsInsideRoundScreen(240.dp, 240.dp, overshootMultiplier = 1.05f)
        )
    }

    @Test
    fun iconCounterScaleKeepsGlyphSizeStableAndSafe() {
        assertEquals(1f, WingContainerTransformMath.iconCounterScale(1f), 1e-4f)
        assertEquals(4f, WingContainerTransformMath.iconCounterScale(0.25f), 1e-4f)
        assertEquals(5f, WingContainerTransformMath.iconCounterScale(0.05f), 1e-4f)
    }

    @Test
    fun keyboardGlyphAndFormNeverOverlapEvenWhenTravelLeadsSize() {
        for (step in 0..100) {
            val size = step / 100f
            val t = WingContainerTransformMath.morphTransformOf(wingStart, cardEnd, 0.65f, size)
            assertEquals("size=$size", 0f, t.contentAlpha * t.wingGlyphAlpha, 0f)
            if (size == 0f) assertEquals(1f, t.wingGlyphAlpha, 0f)
            if (size == 1f) assertEquals(1f, t.contentAlpha, 0f)
        }
    }

    @Test
    fun atZeroProgressTheContentSitsAtTheWingScaleAndPosition() {
        val t = WingContainerTransformMath.morphTransformOf(wingStart, cardEnd, 0f, 0f)
        assertEquals("p=0：scale = startSize/endSize（34/208）", 34f / 208f, t.scaleX, 1e-4f)
        assertEquals("p=0：scaleY = startSize/endSize（34/180）", 34f / 180f, t.scaleY, 1e-4f)
        assertEquals(
            "p=0：位于最终 rect 的内容必须被平移到翼中心",
            wingStart.center.x - cardEnd.center.x,
            t.translationX,
            1e-4f
        )
        assertEquals(wingStart.center.y - cardEnd.center.y, t.translationY, 1e-4f)
        assertEquals("p=0：正文尚未浮现", 0f, t.contentAlpha, 0f)
        assertEquals("p=0：翼字形完整可见", 1f, t.wingGlyphAlpha, 0f)
        assertEquals("p=0：遮罩全透明", 0f, t.scrimAlpha, 0f)
    }

    @Test
    fun atFullProgressTheTransformIsIdentityAndScrimReachesItsBaseline() {
        val t = WingContainerTransformMath.morphTransformOf(wingStart, cardEnd, 1f, 1f)
        assertEquals(1f, t.scaleX, 1e-4f)
        assertEquals(1f, t.scaleY, 1e-4f)
        assertEquals("p=1：内容回到布局原位", 0f, t.translationX, 1e-4f)
        assertEquals(0f, t.translationY, 1e-4f)
        assertEquals("p=1：遮罩 = 基线 × 0.9", WingContainerTransformMath.ScrimAlphaFraction, t.scrimAlpha, 1e-4f)
        assertEquals(1f, t.contentAlpha, 0f)
        assertEquals(1f, t.borderAlpha, 0f)
        assertEquals("p=1：翼字形退场", 0f, t.wingGlyphAlpha, 0f)
    }

    @Test
    fun overshootingPositionClampsEveryAlpha() {
        val t = WingContainerTransformMath.morphTransformOf(wingStart, cardEnd, 1.7f, 1f)
        assertEquals("过冲分流：位移过冲时 scrim 钉在基线×0.9", 0.9f, t.scrimAlpha, 1e-4f)
        assertEquals(1f, t.contentAlpha, 0f)
        assertEquals(1f, t.borderAlpha, 0f)
        assertEquals(0f, t.wingGlyphAlpha, 0f)
    }

    @Test
    fun positionAndSizeChannelsInterpolateIndependently() {
        // 位置过冲（1.5）不得拖动尺寸插值；尺寸未到位（0.5）不得拖动位移插值
        val t = WingContainerTransformMath.morphTransformOf(wingStart, cardEnd, 1.5f, 0.5f)
        val expectedScale = 34f / 208f + (1f - 34f / 208f) * 0.5f
        assertEquals("scale 只认 sizeProgress", expectedScale, t.scaleX, 1e-4f)
        assertEquals(
            "平移只认 positionProgress（travel = 1 − 1.5 = −0.5，过冲方向继续外推）",
            (wingStart.center.x - cardEnd.center.x) * -0.5f,
            t.translationX,
            1e-4f
        )
    }

    @Test
    fun arcRadiusGrowsFromWingCircleToCardCorner() {
        assertEquals(17.dp, WingContainerTransformMath.arcRadiusDp(0f))
        // 终点圆角 = Wear.Radius.Card：0.0.0.331 起归位官方梯队 26dp（原 24dp），中点随之 20.5 → 21.5。
        assertEquals(21.5.dp, WingContainerTransformMath.arcRadiusDp(0.5f))
        assertEquals(26.dp, WingContainerTransformMath.arcRadiusDp(1f))
    }

    // ================= 收起尾帧：形变落地必须与静态翼同径 =================

    @Test
    fun morphStartCircleIsTheVisibleWingNotTheTouchBox() {
        assertEquals(
            "形变起点直径必须等于翼的可见直径",
            BottomBarVisualMetrics.WingVisualDiameter.value,
            wingStart.width,
            1e-4f,
        )
        assertTrue(
            "可见直径必须小于 44dp 命中框 —— 命中框不是画出来的东西，拿它当起点就会先闪一颗大圆",
            wingStart.width < WingContainerTransformMath.WingTouchSizeDp.value,
        )
    }

    @Test
    fun closingMorphLandsExactlyOnTheStaticWingCircle() {
        // 收回完成那一帧：内容被平移到翼中心、并按 startSize 压缩 ——
        // 反算出的圆直径必须正好是可见翼径，否则静态翼面一出现就"突然变小"。
        val t = WingContainerTransformMath.morphTransformOf(wingStart, cardEnd, 0f, 0f)
        assertEquals(wingStart.width, cardEnd.width * t.scaleX, 1e-4f)
        assertEquals(wingStart.height, cardEnd.height * t.scaleY, 1e-4f)
    }

    // ================= 源码守护（仓库既有守护风格） =================

    @Test
    fun chatScreenComposesTheDialogUnconditionallyWithTheVisibleFlag() {
        val source = readProjectFile(
            "src/main/java/com/example/myapplication/presentation/ui/chat/ChatScreen.kt"
        )
        assertTrue(
            "TextInputDialog 必须无条件组合并传 visible = state.draft.isOpen" +
                "（container transform 的退场动画需要常驻宿主，旧的 if 开关会把宿主拆掉）",
            source.contains("visible = state.draft.isOpen")
        )
    }

    @Test
    fun theDialogMorphRidesBothM3eSpringRoles() {
        val source = readProjectFile(
            "src/main/java/com/example/myapplication/presentation/ui/chat/TextInputDialog.kt"
        )
        assertTrue(
            "位移通道必须吃 ElasticDisplacement（expressive 空间档，允许过冲）",
            source.contains("M3eMotionRouting.springFor(M3eMotionRole.ElasticDisplacement)")
        )
        assertTrue(
            "尺寸通道必须吃 DimensionalScale（必不过冲，WearTokens.kt:104 硬约束）",
            source.contains("M3eMotionRouting.springFor(M3eMotionRole.DimensionalScale)")
        )
    }
}

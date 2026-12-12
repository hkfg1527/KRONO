package com.example.myapplication.presentation.ui.settings

import androidx.compose.animation.core.Spring
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T2「单胶囊 1:1 同形接管」的可执行规格。
 *
 * 真机上出过三种事故，这里各钉一条：
 * 1. **两个不同形状交叉淡入**：旧实现靠"目标卡片 fadeIn + 源卡片 fadeOut"，圈屏上能同时看到
 *    圆角矩形与胶囊边缘 —— 所以接管必须是一条连续几何曲线（[PillTakeoverGeometry]），
 *    并且起点圆角精确等于卡片圆角、终点精确等于胶囊半高。
 * 2. **点击瞬间掉元素**：源卡的图标徽章 / 副标题 / 计数在帧 0 凭空消失后又从别处长出来 ——
 *    所以它们必须在**前半程**按序缩淡（徽章 0.45 > 副标题 0.40 > 计数 0.35）。
 * 3. **子列表抢在标题前面出现**：内容必须等形状基本落位（p >= 0.55）之后才淡入，
 *    否则"标题先上去、列表后进来"的层次感就没了。
 *
 * 另外钉住两条运动参数：弹簧是手写常量（不是 Compose 默认），动画起点是 **1f（落定态）**，
 * 从 1f 出发而不是从 0 —— 返回方向同理。
 */
class SettingsMorphTakeoverTest {

    // ---------------- 弹簧与起点 ----------------

    @Test
    fun reversingInFlightKeepsTheCurrentFrameAndMeasuredHeader() {
        val controller = PillMorphController()
        val section = SettingsSectionId.CONTEXT
        assertEquals(0f, controller.beginMorph(section, entering = true))
        controller.targetPillCenter = Offset(192f, 76f)
        controller.targetPillSize = Size(128f, 72f)

        assertNull("飞入时返回不应重置进度", controller.beginMorph(section, entering = false))
        assertNull("返回时重进不应重置进度", controller.beginMorph(section, entering = true))
        assertEquals(Offset(192f, 76f), controller.targetPillCenter)
        assertEquals(Size(128f, 72f), controller.targetPillSize)
    }

    @Test
    fun freshReturnStartsAtTheHeaderAndAnotherSectionResetsMeasurements() {
        val controller = PillMorphController()
        controller.targetPillCenter = Offset(192f, 76f)
        controller.targetPillSize = Size(128f, 72f)
        assertEquals(1f, controller.beginMorph(SettingsSectionId.MCP, entering = false))
        assertEquals(Offset(192f, 76f), controller.targetPillCenter)
        assertEquals(0f, controller.beginMorph(SettingsSectionId.TOOLS, entering = true))
        assertNull(controller.targetPillCenter)
        assertNull(controller.targetPillSize)
    }

    @Test
    fun morphSpringIsHandTunedInsteadOfTheComposeDefault() {
        val spring = SettingsContainerTransform.pillMorphSpring()
        assertEquals("阻尼比必须是手调常量 0.78f（不是 Compose 默认）", 0.78f, spring.dampingRatio, 1e-4f)
        assertEquals("刚度必须是手调常量 380f（不是 Compose 默认）", 380f, spring.stiffness, 1e-4f)
        assertNotEquals(
            "不得回落到 Compose 默认无回弹阻尼",
            Spring.DampingRatioNoBouncy,
            spring.dampingRatio,
        )
        assertTrue(
            "阻尼比必须 < 1（落位要有一点点自然回弹，但不过冲）",
            spring.dampingRatio in 0.5f..0.95f,
        )
    }

    @Test
    fun morphStartsFromTheSettledStateOneNotFromZero() {
        assertEquals(
            "动画起点必须是 1f（落定态）：从 0 起会让第一帧的形状缩成一点",
            1f,
            PillTakeoverTimeline.SettleProgress,
            1e-6f,
        )
        assertEquals(
            "过冲帧（p > 1）在几何通道上必须夹回落定态",
            1f,
            PillTakeoverTimeline.clampProgress(1.18f),
            1e-6f,
        )
        assertEquals("负进度夹到 0", 0f, PillTakeoverTimeline.clampProgress(-0.2f), 1e-6f)
    }

    // ---------------- 子列表延迟出现 ----------------

    @Test
    fun sectionContentStaysInvisibleUntilTheShapeHasMostlyLanded() {
        assertEquals("p=0 时子列表必须完全不可见", 0f, PillTakeoverTimeline.contentRevealAlpha(0f), 1e-6f)
        assertEquals("p=0.30 时仍不可见", 0f, PillTakeoverTimeline.contentRevealAlpha(0.30f), 1e-6f)
        assertEquals("阈值前必须严格为 0（不是淡得很浅）", 0f, PillTakeoverTimeline.contentRevealAlpha(0.549f), 1e-6f)
        assertEquals("阈值 0.55 处仍为 0", 0f, PillTakeoverTimeline.contentRevealAlpha(0.55f), 1e-6f)
        assertTrue(
            "过了阈值必须开始出现（p=0.80 实得 ${PillTakeoverTimeline.contentRevealAlpha(0.80f)}）",
            PillTakeoverTimeline.contentRevealAlpha(0.80f) > 0f,
        )
        assertEquals("落定态完全不透明", 1f, PillTakeoverTimeline.contentRevealAlpha(1f), 1e-6f)
        assertEquals("过冲帧不得超过 1", 1f, PillTakeoverTimeline.contentRevealAlpha(1.2f), 1e-6f)
        assertTrue(
            "阈值必须落在 0.55（标题先上去、列表后进来）",
            PillTakeoverTimeline.ContentRevealStart in 0.54f..0.56f,
        )
    }

    @Test
    fun contentRevealIsMonotonicSoTheListNeverFlashesBack() {
        var previous = 0f
        var step = 0
        while (step <= 20) {
            val p = step / 20f
            val alpha = PillTakeoverTimeline.contentRevealAlpha(p)
            assertTrue("p=$p 的 reveal alpha 必须单调不减（$previous -> $alpha）", alpha >= previous - 1e-6f)
            assertTrue("p=$p 的 reveal alpha 必须在 [0,1]，实得 $alpha", alpha in 0f..1f)
            previous = alpha
            step++
        }
    }

    // ---------------- 次要元素在前半程退场 ----------------

    @Test
    fun secondaryElementsFadeOutInTheFirstHalfInsteadOfVanishingOnFrameZero() {
        assertEquals("帧 0 徽章必须完整可见", 1f, PillTakeoverTimeline.elementFade(0f, 0.45f), 1e-6f)
        assertEquals("帧 0 副标题必须完整可见", 1f, PillTakeoverTimeline.elementFade(0f, 0.40f), 1e-6f)
        assertEquals("帧 0 计数必须完整可见", 1f, PillTakeoverTimeline.elementFade(0f, 0.35f), 1e-6f)

        assertEquals("徽章在自己的阈值处退净", 0f, PillTakeoverTimeline.elementFade(0.45f, 0.45f), 1e-6f)
        assertEquals("阈值之后保持 0", 0f, PillTakeoverTimeline.elementFade(0.9f, 0.45f), 1e-6f)

        val halfBadge = PillTakeoverTimeline.elementFade(0.225f, 0.45f)
        assertTrue("徽章退场必须连续（p=0.225 实得 $halfBadge）", halfBadge in 0.3f..0.7f)
    }

    @Test
    fun badgeSubtitleAndCountLeaveInThatOrder() {
        assertTrue(
            "徽章必须比副标题活得久（${PillTakeoverTimeline.BadgeFadeEnd} > ${PillTakeoverTimeline.SubtitleFadeEnd}）",
            PillTakeoverTimeline.BadgeFadeEnd > PillTakeoverTimeline.SubtitleFadeEnd,
        )
        assertTrue(
            "副标题必须比计数活得久（${PillTakeoverTimeline.SubtitleFadeEnd} > ${PillTakeoverTimeline.CountFadeEnd}）",
            PillTakeoverTimeline.SubtitleFadeEnd > PillTakeoverTimeline.CountFadeEnd,
        )
        assertTrue(
            "三个阈值都必须在前半程（<= 0.5），否则会和列表淡入抢",
            PillTakeoverTimeline.BadgeFadeEnd <= 0.5f,
        )
        assertTrue("阈值必须 > 0，实得 ${PillTakeoverTimeline.CountFadeEnd}", PillTakeoverTimeline.CountFadeEnd > 0f)
    }

    // ---------------- 1:1 同形几何 ----------------

    @Test
    fun cornerRadiusStartsAtTheCardCornerAndEndsAtPillHalfHeight() {
        val cardCornerPx = 28f
        val endHalfHeightPx = 72f

        assertEquals(
            "p=0 的圆角必须精确等于卡片圆角 28px —— 同行同形，不是光秃秃的椭圆",
            28f,
            PillTakeoverGeometry.cornerRadiusPx(0f, cardCornerPx, endHalfHeightPx),
            1e-4f,
        )
        assertEquals(
            "p=1 的圆角必须等于胶囊半高（完全圆头）",
            72f,
            PillTakeoverGeometry.cornerRadiusPx(1f, cardCornerPx, endHalfHeightPx),
            1e-4f,
        )
        assertEquals(
            "p=0.5 平滑插值到中点 50px",
            50f,
            PillTakeoverGeometry.cornerRadiusPx(0.5f, cardCornerPx, endHalfHeightPx),
            1e-4f,
        )
        assertEquals(
            "过冲帧夹在落定值",
            72f,
            PillTakeoverGeometry.cornerRadiusPx(1.3f, cardCornerPx, endHalfHeightPx),
            1e-4f,
        )
    }

    @Test
    fun cornerRadiusIsMonotonicAndNeverExceedsTheEndRadius() {
        var previous = 0f
        var step = 0
        while (step <= 20) {
            val p = step / 20f
            val corner = PillTakeoverGeometry.cornerRadiusPx(p, 28f, 72f)
            assertTrue("p=$p 圆角必须单调不减（$previous -> $corner）", corner >= previous - 1e-4f)
            assertTrue("p=$p 圆角不得超过半高", corner <= 72f + 1e-4f)
            previous = corner
            step++
        }
    }

    @Test
    fun titleStartOffsetIsTheCardInsetChainNotAHardCodedConstant() {
        // 卡片内边距 14 + 徽章 34 + 行内间距 10 = 58dp
        assertEquals(
            "标题起点必须是 14+34+10=58dp 的完整内衬链",
            58f,
            PillTakeoverGeometry.titleStartOffsetDp(14f, 34f, 10f),
            1e-4f,
        )
        assertEquals(
            "换一套内衬（12+30+8）必须得到 50dp，而不是写死 58",
            50f,
            PillTakeoverGeometry.titleStartOffsetDp(12f, 30f, 8f),
            1e-4f,
        )
    }

    @Test
    fun titleTravelsFromTheRowInsetToTheHorizontalCentre() {
        val rowLeft = 6f
        val rowWidth = 280f
        val textWidth = 80f
        val inset = 58f
        // 终点：标题在行内水平居中 → 6 + (280-80)/2 = 106
        assertEquals(
            "p=0 标题必须落在行内衬链的起点",
            6f + 58f,
            PillTakeoverGeometry.titleTranslationX(rowLeft, rowWidth, textWidth, inset, 0f),
            1e-4f,
        )
        assertEquals(
            "p=1 标题必须精确水平居中",
            106f,
            PillTakeoverGeometry.titleTranslationX(rowLeft, rowWidth, textWidth, inset, 1f),
            1e-4f,
        )
        assertEquals(
            "p=0.5 位移线性推进",
            (6f + 58f + 106f) / 2f,
            PillTakeoverGeometry.titleTranslationX(rowLeft, rowWidth, textWidth, inset, 0.5f),
            1e-4f,
        )
        assertEquals(
            "文本比行还宽时不得向右冲出容器（夹到 0 位移）",
            0f,
            PillTakeoverGeometry.titleTranslationX(0f, 100f, 140f, 0f, 1f),
            1e-4f,
        )
    }

    @Test
    fun takeoverStartRectEqualsTheSourceCardVisualBounds() {
        // 起点必须是源卡片的可见矩形本身，任何内缩/外扩都会在点击瞬间"跳一下"
        val bounds = androidx.compose.ui.geometry.Rect(6f, 120f, 286f, 172f)
        val visualScale = 0.92f
        val start = PillTakeoverGeometry.scaledBounds(bounds, visualScale)
        assertEquals("缩放后中心 X 不得移动", bounds.center.x, start.center.x, 1e-4f)
        assertEquals("缩放后中心 Y 不得移动", bounds.center.y, start.center.y, 1e-4f)
        assertEquals("宽度按视觉缩放收窄", bounds.width * visualScale, start.width, 1e-4f)
        assertEquals("高度按视觉缩放收窄", bounds.height * visualScale, start.height, 1e-4f)
        assertEquals("scale=1 时必须是同一个矩形", bounds, PillTakeoverGeometry.scaledBounds(bounds, 1f))
    }
}

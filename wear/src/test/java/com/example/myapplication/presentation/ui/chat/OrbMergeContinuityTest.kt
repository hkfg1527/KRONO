package com.example.myapplication.presentation.ui.chat

import com.example.myapplication.presentation.ui.BottomBarVisualMetrics
import com.example.myapplication.readProjectFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 主球在「两翼融合回来」这一段的连续性（真机 2026-12-12 两个缺陷的回归钉子）。
 *
 * 主人原话：两个绒球结束动画还是闪一下，同时回去的时候，那个白球会突然缩一下，然后变大。
 *
 * 真机逐帧实测（12.08s / 60fps 重采样，脚本 `.dsh-shots/v329/measure_vid.py`）：
 *  - 闪：收回末段主球内部亮度 255 → 160（63%）→ 255，约 100ms，看起来就是「闪一下」。
 *    根因是同一颗球有两个绘制者，而那两个绘制者在这 40ms 里**都不透明**（实心盘 0.14、
 *    液桥层 0.09），叠在黑底上的合成覆盖率只剩 0.26 —— 球被擦掉一半再长回来。
 *  - 缩：主球可见半径 48px → 46.5px → 50.4px。前一段是拉伸内收（MAX_STRETCH_SHRINK）
 *    在收回方向照样生效，后一段是静息微放（+5%）只长在实心盘上 —— 液桥层里的主球少了这 5%。
 *
 * 所以这一组断言钉三件事：
 *  1. 收回方向主球完全不形变（尺寸只由静息微放单调放大）；
 *  2. 展开方向的内收与外鼓保持不变（那是「表面张力」的液体语言，不是缺陷）；
 *  3. 主球只有一个不透明绘制者，且两个绘制者读同一个半径倍率。
 */
class OrbMergeContinuityTest {
    @Test
    fun openingTailNeverInflatesWithLateBeads() {
        for (step in 94..100) {
            val wing = step / 100f
            for (bead in listOf(0f, 0.73f, 0.86f, 0.95f, 1f)) {
                assertEquals("翼已落位时液滴不能再撑大主键", 1f,
                    MetaballFieldMath.orbDeformScale(wing, wing, bead, bead, false), 0.0001f)
            }
        }
    }


    private val orbRadiusDp = BottomBarVisualMetrics.orbVisualRadiusDp

    @Test
    fun retractDoesNotDeformTheOrbAtAll() {
        // 收回时间线上的实际配对：翼进度由 1 降回 0，卫星珠在 p ≤ 0.88 之后从 0 飞回 1。
        val timeline = listOf(
            0.88f to 0.00f,
            0.62f to 0.22f,
            0.40f to 0.48f,
            0.28f to 0.66f,
            0.16f to 0.86f,
            0.08f to 0.94f,
        )
        for ((wing, bead) in timeline) {
            val scale = MetaballFieldMath.orbDeformScale(
                leftProgress = wing,
                rightProgress = wing,
                leftBeadProgress = bead,
                rightBeadProgress = bead,
                collapsing = true,
            )
            assertEquals(
                "收回时翼进度 $wing / 珠进度 $bead：主球不许再缩（体积正在回来，不是被拉走）",
                1f,
                scale,
                0.0001f,
            )
        }
    }

    @Test
    fun retractKeepsTheVisibleOrbRadiusMonotoneAndNeverBelowResting() {
        // 真机那条时间线：翼从 1 收回 0，主球只由静息微放单调放大。
        val samples = (0..50).map { 1f - it / 50f }
        var previous = 0f
        var minRadius = Float.MAX_VALUE
        val offending = StringBuilder()
        for (wing in samples) {
            val bead = ((0.88f - wing) / 0.88f).coerceIn(0f, 1f)
            val deform = MetaballFieldMath.orbDeformScale(wing, wing, bead, bead, collapsing = true)
            val radius = orbRadiusDp *
                WingLiquidMotion.orbRestBoost(wingOpenMax = wing, collapseFraction = 1f) *
                deform
            if (radius < previous - 0.0001f) {
                offending.append(" 翼=$wing 半径 $radius < 上一帧 $previous；")
            }
            minRadius = minOf(minRadius, radius)
            previous = radius
        }
        assertEquals("收回全程主球半径必须单调不减（任何一段回缩都是「缩一下」）", "", offending.toString())
        assertTrue(
            "收回全程主球半径不许小于静息基准 ${orbRadiusDp}dp（实测最小值 $minRadius），真机缺陷是掉到过 46.5px",
            minRadius >= orbRadiusDp - 0.0001f,
        )
    }

    @Test
    fun expandStillPullsVolumeAwayFromTheOrb() {
        // 三角验证的另一半：展开方向的内收与外鼓必须原样保留，别把缺陷修成没有液体感。
        val midPull = MetaballFieldMath.orbDeformScale(
            leftProgress = 0.34f,
            rightProgress = 0.34f,
            leftBeadProgress = 0f,
            rightBeadProgress = 0f,
            collapsing = false,
        )
        assertTrue("展开到 34% 时主球被拉走体积（当前=$midPull）", midPull < 0.999f)
        assertEquals("内收幅度仍是 5%", 0.95f, midPull, 0.01f)

        val afterBreak = MetaballFieldMath.orbDeformScale(
            leftProgress = MetaballFieldMath.BREAK_THRESHOLD,
            rightProgress = MetaballFieldMath.BREAK_THRESHOLD,
            leftBeadProgress = 0f,
            rightBeadProgress = 0f,
            collapsing = false,
        )
        assertEquals("断桥点内收恰好归零", 1f, afterBreak, 0.0001f)

        val impact = MetaballFieldMath.orbDeformScale(
            leftProgress = 0.90f,
            rightProgress = 0.90f,
            leftBeadProgress = 0.86f,
            rightBeadProgress = 0.86f,
            collapsing = false,
        )
        assertTrue("卫星珠撞回主球时仍然外鼓（当前=$impact）", impact > 1.0f)
    }

    @Test
    fun theSnapshotOrbRadiusComesFromTheSameSharedScale() {
        // 两个绘制者若各算各的，交接处就是一条台阶：钉住「液桥层主球半径 == 共享倍率 × 基准」。
        val cases = listOf(
            floatArrayOf(0.90f, 0.90f, 0.00f, 0.00f, 1f),
            floatArrayOf(0.34f, 0.34f, 0.00f, 0.00f, 0f),
            floatArrayOf(0.16f, 0.16f, 0.86f, 0.86f, 1f),
            floatArrayOf(0.90f, 0.90f, 0.86f, 0.86f, 0f),
        )
        for (case in cases) {
            val left = case[0]
            val right = case[1]
            val beadL = case[2]
            val beadR = case[3]
            val collapsing = case[4] == 1f
            val snapshot = MetaballFieldMath.evaluate(
                centerX = 240f,
                centerY = 360f,
                orbBaseRadiusPx = 48f,
                wingBaseRadiusPx = 34f,
                wingMaxOffsetPx = 98f,
                leftProgress = left,
                rightProgress = right,
                leftBeadProgress = beadL,
                rightBeadProgress = beadR,
                animationsEnabled = true,
                collapsing = collapsing,
            )
            val shared = MetaballFieldMath.orbDeformScale(left, right, beadL, beadR, collapsing)
            assertEquals(
                "配置 $left/$right/珠$beadL/收起$collapsing：液桥层主球半径必须等于共享倍率",
                48f * shared,
                snapshot.orb.radius,
                0.0001f,
            )
        }
    }

    @Test
    fun theOrbHasExactlyOneOpaquePainter() {
        val motion = cleanCode(MotionPath)
        val block = cleanCode(BlockPath)
        assertFalse(
            "主球实心面不许再有「飞行中降到 0.14」的半透明档：那是闪一下的来源之一",
            motion.contains("solidAlpha"),
        )
        assertFalse(
            "主球弧带必须满不透明绘制（不许 copy(alpha = solid)）",
            block.contains("copy(alpha = solid") || block.contains("val solid ="),
        )
    }

    @Test
    fun theLiquidOrbAndTheSolidOrbShareOneRadiusScale() {
        val block = cleanCode(BlockPath)
        assertFalse(
            "液桥层主球不许只吃收起进度：那样它比实心盘少 5% 静息微放，交接时球会突然变大",
            block.contains("orbRadiusScale = collapseFractionFor"),
        )
        assertTrue(
            "液桥层必须吃共享的半径倍率 orbRadiusScaleFor",
            block.contains("orbRadiusScale = orbRadiusScaleFor"),
        )
        assertTrue("共享倍率定义必须含静息微放", block.contains("idleRestBoostFor()"))
        assertTrue("共享倍率定义必须含按压缩放", block.contains("orbScaleAnim.value"))
        assertEquals(
            "共享倍率必须只有一处定义",
            1,
            Regex("val orbRadiusScaleFor").findAll(block).count(),
        )
    }

    private fun cleanCode(path: String): String =
        readProjectFile(path)
            .replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
            .replace(Regex("//[^\\n]*"), " ")

    private companion object {
        const val MotionPath =
            "src/main/java/com/example/myapplication/presentation/ui/chat/WingLiquidMotion.kt"
        const val BlockPath =
            "src/main/java/com/example/myapplication/presentation/ui/BottomInteractiveBlock.kt"
    }
}

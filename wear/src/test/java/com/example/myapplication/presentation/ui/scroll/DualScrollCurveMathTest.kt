package com.example.myapplication.presentation.ui.scroll

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 双模滚动缩放曲线（触摸 vs 表冠）纯数学规格（W3-A Phase RED）。
 */
class DualScrollCurveMathTest {

    private val viewportH = 400f

    @Test
    fun touchKeepsTheInnerEdgeFixedAndCrownKeepsTheCenterFixed() {
        assertEquals(8f, touchEdgeOffset(40f, 400f, 100f, 0.84f, 0f), 0.001f)
        assertEquals(-8f, touchEdgeOffset(360f, 400f, 100f, 0.84f, 0f), 0.001f)
        assertEquals(0f, touchEdgeOffset(40f, 400f, 100f, 0.74f, 1f), 0.001f)
        assertEquals(0f, touchEdgeOffset(200f, 400f, 100f, 1f, 0f), 0.001f)
    }

    @Test
    fun touchModeKeepsMiddleSixtyPercentAtExactOne() {
        val sampleRatios = listOf(0.22f, 0.35f, 0.50f, 0.65f, 0.78f)
        sampleRatios.forEach { ratio ->
            val scale = listScaleForMode(
                centerY = ratio * viewportH,
                viewportHeight = viewportH,
                mode = ScrollInputMode.TOUCH,
                crownWeight = 0f,
                touchMinEdgeScale = 0.84f,
                crownMinScale = 0.74f,
            )
            assertEquals("TOUCH middle band at ratio=$ratio must be exact 1.0f", 1.0f, scale, 1e-5f)
        }
    }

    @Test
    fun touchModeTapersOuterEdgesSmoothlyTowardTouchMinEdgeScale() {
        val topEdge = listScaleForMode(
            centerY = 0f,
            viewportHeight = viewportH,
            mode = ScrollInputMode.TOUCH,
            crownWeight = 0f,
            touchMinEdgeScale = 0.84f,
        )
        val topMidEdge = listScaleForMode(
            centerY = 0.10f * viewportH,
            viewportHeight = viewportH,
            mode = ScrollInputMode.TOUCH,
            crownWeight = 0f,
            touchMinEdgeScale = 0.84f,
        )
        val bottomMidEdge = listScaleForMode(
            centerY = 0.90f * viewportH,
            viewportHeight = viewportH,
            mode = ScrollInputMode.TOUCH,
            crownWeight = 0f,
            touchMinEdgeScale = 0.84f,
        )
        val bottomEdge = listScaleForMode(
            centerY = viewportH,
            viewportHeight = viewportH,
            mode = ScrollInputMode.TOUCH,
            crownWeight = 0f,
            touchMinEdgeScale = 0.84f,
        )

        assertEquals(0.84f, topEdge, 1e-4f)
        assertEquals(0.84f, bottomEdge, 1e-4f)
        assertTrue("Top outer band should taper smoothly between 0.84 and 1.0", topMidEdge in 0.841f..0.999f)
        assertEquals("Curve must be symmetric around viewport center", topMidEdge, bottomMidEdge, 1e-4f)
    }

    @Test
    fun crownModeKeepsCenterAtOneAndShrinksAnyOffCenterRowWithoutOvershoot() {
        val center = listScaleForMode(
            centerY = viewportH / 2f,
            viewportHeight = viewportH,
            mode = ScrollInputMode.CROWN,
            crownWeight = 1f,
            crownMinScale = 0.74f,
        )
        assertEquals("CROWN center item must stay 1.0f", 1.0f, center, 1e-5f)

        val offCenterUpper = listScaleForMode(
            centerY = 0.30f * viewportH,
            viewportHeight = viewportH,
            mode = ScrollInputMode.CROWN,
            crownWeight = 1f,
            crownMinScale = 0.74f,
        )
        val offCenterLower = listScaleForMode(
            centerY = 0.70f * viewportH,
            viewportHeight = viewportH,
            mode = ScrollInputMode.CROWN,
            crownWeight = 1f,
            crownMinScale = 0.74f,
        )
        assertTrue("Even inside middle 60%, CROWN mode must shrink off-center rows (was $offCenterUpper)", offCenterUpper < 0.99f)
        assertTrue("Off-center scale must stay above crownMinScale", offCenterUpper > 0.74f)
        assertEquals("CROWN curve must be symmetric", offCenterUpper, offCenterLower, 1e-4f)

        val topEdge = listScaleForMode(
            centerY = 0f,
            viewportHeight = viewportH,
            mode = ScrollInputMode.CROWN,
            crownWeight = 1f,
            crownMinScale = 0.74f,
        )
        val pastTopEdge = listScaleForMode(
            centerY = -80f,
            viewportHeight = viewportH,
            mode = ScrollInputMode.CROWN,
            crownWeight = 1f,
            crownMinScale = 0.74f,
        )
        val pastBottomEdge = listScaleForMode(
            centerY = viewportH + 80f,
            viewportHeight = viewportH,
            mode = ScrollInputMode.CROWN,
            crownWeight = 1f,
            crownMinScale = 0.74f,
        )

        assertEquals(0.74f, topEdge, 1e-4f)
        assertEquals("Must not overshoot below crownMinScale", 0.74f, pastTopEdge, 1e-4f)
        assertEquals("Must not overshoot below crownMinScale", 0.74f, pastBottomEdge, 1e-4f)
    }

    @Test
    fun blendedCrownWeightInterpolatesAndZeroViewportIsSafe() {
        val touchScale = listScaleForMode(0.30f * viewportH, viewportH, ScrollInputMode.TOUCH, crownWeight = 0f)
        val blendedScale = listScaleForMode(0.30f * viewportH, viewportH, ScrollInputMode.CROWN, crownWeight = 0.5f)
        val crownScale = listScaleForMode(0.30f * viewportH, viewportH, ScrollInputMode.CROWN, crownWeight = 1f)

        assertEquals(1.0f, touchScale, 1e-5f)
        assertTrue("Blended weight 0.5f must fall strictly between TOUCH and CROWN", blendedScale in (crownScale + 1e-4f)..(touchScale - 1e-4f))
        assertEquals(1.0f, listScaleForMode(0f, 0f, ScrollInputMode.CROWN), 1e-5f)
    }
}

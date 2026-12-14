package com.example.myapplication.presentation.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WingRetractPulseTest {
    @Test
    fun wingsPushOutAndGrowOnceBeforeMerging() {
        val samples = (0..100).map { WingLiquidMotion.retractPulse(1f, it / 100f) }
        assertEquals(0f, samples.first(), 0f)
        assertEquals(1f, samples[50], 0.001f)
        assertEquals(0f, samples.last(), 0f)
        assertTrue(samples.take(51).zipWithNext().all { (a, b) -> b >= a })
        assertTrue(samples.drop(50).zipWithNext().all { (a, b) -> b <= a })
    }

    @Test
    fun pulseEndsBeforeLiquidGeometryIsVisibleEvenWhenReversed() {
        for (motion in listOf(0f, 0.35f, 0.7f, 0.94f, 0.99f)) {
            assertEquals(0f, WingLiquidMotion.retractPulse(motion, 0.5f), 0f)
        }
        assertEquals(0f, WingLiquidMotion.retractPulse(1f, 0.91f), 0f)
        assertEquals(0f, WingLiquidMotion.retractPulse(1f, -0.1f), 0f)
    }
}

package com.example.myapplication.presentation.ui.settings

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrollHapticTrackerTest {

    @Test
    fun rotaryTicksAfterThresholdAndRespectsThrottleInterval() {
        val tracker = ScrollHapticTracker(tickThresholdPx = 36f, minIntervalMs = 40L)
        assertFalse(tracker.onRotaryDelta(18f, 100L))
        assertTrue(tracker.onRotaryDelta(18f, 110L))
        assertFalse("距上次不足 40ms 必须节流", tracker.onRotaryDelta(40f, 130L))
        assertTrue("超过 40ms 且满一格应触发", tracker.onRotaryDelta(40f, 160L))
    }

    @Test
    fun reversingDirectionResetsAccumulator() {
        val tracker = ScrollHapticTracker(tickThresholdPx = 36f, minIntervalMs = 40L)
        assertFalse(tracker.onRotaryDelta(30f, 100L))
        assertFalse("反向应清零原累计，不得直接凑满", tracker.onRotaryDelta(-10f, 110L))
        assertFalse(tracker.onRotaryDelta(-20f, 120L))
        assertTrue(tracker.onRotaryDelta(-10f, 160L))
    }

    @Test
    fun itemBoundarySkipsInitialSampleAndFiresOnChange() {
        val tracker = ScrollHapticTracker(tickThresholdPx = 36f, minIntervalMs = 40L)
        assertFalse("首次采样只做基准记录，不震动", tracker.onItemBoundary(0, 100L))
        assertFalse("同一索引不重复震动", tracker.onItemBoundary(0, 200L))
        assertTrue(tracker.onItemBoundary(1, 220L))
        assertFalse("节流期内不震动", tracker.onItemBoundary(2, 240L))
        assertTrue(tracker.onItemBoundary(3, 270L))
    }
}

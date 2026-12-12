package com.example.myapplication.presentation.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingTimelineTest {
    @Test
    fun fourTilesEndOnTheProjectNameAfterChat() {
        assertEquals(4, OnboardingTimeline.TileCount)
        assertEquals("Wrist Agent", OnboardingTimeline.ProjectName)
        assertEquals(1f, OnboardingTimeline.Stage.Reply.at(0.76f), 0f)
        assertEquals(0f, OnboardingTimeline.Stage.Brand.at(0.76f), 0f)
        assertEquals(1f, OnboardingTimeline.Stage.Brand.at(0.91f), 0f)
    }

    @Test
    fun controlsFollowTheFingerBeforeRelease() {
        assertEquals(0.5f, OnboardingPractice.travel(2, 0f, -14f), 0.001f)
        assertEquals(0f, OnboardingPractice.travel(2, 0f, 12f), 0f)
        assertEquals(0.5f, OnboardingPractice.travel(3, -18f, 0f), 0.001f)
        assertEquals(0.5f, OnboardingPractice.travel(4, -28f, 0f), 0.001f)
        assertEquals(1f, OnboardingPractice.travel(4, -80f, 0f), 0f)
        assertEquals(null, OnboardingPractice.feedback(4, -40f, 0f, 300, 0.85f))
    }

    @Test
    fun practiceDistinguishesTapsHoldsAndSwipeDirection() {
        fun tryIt(page: Int, x: Float = 0f, y: Float = 0f, ms: Long = 100L) =
            OnboardingPractice.feedback(page, x, y, ms, 0.85f)
        assertEquals(null, tryIt(0, ms = 339))
        assertEquals("已练习松手发送", tryIt(0, ms = 340))
        assertEquals("已练习轻触录音", tryIt(1))
        assertEquals(null, tryIt(2, y = 45f))
        assertEquals("已练习打开设置", tryIt(2, y = -45f))
        assertEquals("已展开键盘和管理", tryIt(3, x = 40f))
        assertEquals("已练习拒绝", tryIt(4))
        assertEquals("已练习放行", tryIt(4, x = -60f))
        assertEquals(null, tryIt(4, x = 60f))
    }

    @Test
    fun reducedMotionBypassesTheEntireIntro() {
        assertTrue(OnboardingTimeline.durationMs(true) in 4400..5600)
        assertEquals(0, OnboardingTimeline.durationMs(false))
    }

    @Test
    fun eachStageSettlesWithoutJumpingBack() {
        for (stage in OnboardingTimeline.Stage.entries) {
            var previous = 0f
            for (frame in -1..101) {
                val value = stage.at(frame / 100f)
                assertTrue("$stage $frame", value in previous..1f)
                assertTrue(value - previous < 0.2f)
                previous = value
            }
            assertEquals(1f, previous, 0f)
        }
    }

    @Test
    fun theMicrophoneTakesOverAfterTheWave() {
        val wave = OnboardingTimeline.Stage.Wave
        val mic = OnboardingTimeline.Stage.Mic
        assertEquals(1f, wave.at(0.46f), 0f)
        assertEquals(0f, mic.at(0.46f), 0f)
        assertEquals(1f, mic.at(0.60f), 0f)
    }
}

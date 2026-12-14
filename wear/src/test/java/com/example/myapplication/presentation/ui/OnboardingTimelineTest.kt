package com.example.myapplication.presentation.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingTimelineTest {
    @Test
    fun satellitesTurnTogetherFromHorizontalToVertical() {
        assertEquals(0f, OnboardingTimeline.orbit(0.06f), 0f)
        assertEquals(1.5f * kotlin.math.PI.toFloat(), OnboardingTimeline.orbit(0.18f), 0.0001f)
        for (i in 65..177) {
            assertTrue(OnboardingTimeline.orbit(i / 1000f) > OnboardingTimeline.orbit((i - 1) / 1000f))
        }
    }

    @Test
    fun tilesEnterInOrderBeforeTheWatchCloses() {
        for (i in 0..3) {
            val p = 0.025f + i * 0.016f
            assertTrue(OnboardingTimeline.entry(i, p) > 0f)
            if (i < 3) assertEquals(0f, OnboardingTimeline.entry(i + 1, p), 0f)
            assertEquals(1f, OnboardingTimeline.entry(i, 0.101f), 0.0001f)
        }
    }

    @Test
    fun fourTilesEndOnTheProjectNameAfterChat() {
        assertEquals(4, OnboardingTimeline.TileCount)
        assertEquals("Wrist Agent", OnboardingTimeline.ProjectName)
        assertEquals(1f, OnboardingTimeline.Stage.Reply.at(0.76f), 0f)
        assertEquals(0f, OnboardingTimeline.Stage.Brand.at(0.76f), 0f)
        assertEquals(1f, OnboardingTimeline.Stage.Brand.at(0.91f), 0f)
    }

    @Test
    fun everyContourIsClosedAndFitsInsideItsAllocatedRadius() {
        for (shape in IntroContour.entries) {
            assertEquals(IntroContour.Samples, shape.radius.size)
            for (i in 0 until IntroContour.Samples) {
                val r = shape.radius[i]
                assertTrue("$shape at $i radius $r", r in 0.45f..1.00001f)
                assertTrue(kotlin.math.abs(r - shape.radius[(i + 1) % IntroContour.Samples]) < 0.32f)
            }
        }
        assertTrue(IntroContour.Cookie.radius.toSet().size > 2)
        assertTrue(IntroContour.Clover.radius[0] < IntroContour.Clover.radius[8])
    }

    @Test
    fun theChatClearsBeforeTheBadgeReachesTheTitle() {
        assertEquals(1f, OnboardingTimeline.Stage.ClearChat.at(0.84f), 0f)
        assertEquals(0f, OnboardingTimeline.Stage.Title.at(0.84f), 0f)
        assertEquals(1f, OnboardingTimeline.Stage.Title.at(0.94f), 0f)
    }

    @Test
    fun theClockAndMicrophoneNeverDrawOverOneAnother() {
        for (i in 0..100) {
            val t = i / 100f
            assertEquals(0f, OnboardingTimeline.dialVisibility(t) * OnboardingTimeline.micVisibility(t), 0f)
        }
        assertEquals(1f, OnboardingTimeline.barVisibility(0f), 0f)
        assertEquals(0f, OnboardingTimeline.barVisibility(0.5f), 0f)
        assertEquals(1f, OnboardingTimeline.micVisibility(1f), 0f)
        assertEquals(0f, OnboardingTimeline.Stage.Dock.at(0.90f), 0f)
        assertEquals(1f, OnboardingTimeline.Stage.Dock.at(1f), 0f)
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
        assertEquals(13000, OnboardingTimeline.durationMs(true))
        assertEquals(0, OnboardingTimeline.durationMs(false))
    }

    @Test
    fun springOvershootsThenDampsToRest() {
        val samples = (0..100).map { OnboardingTimeline.pop(it / 100f) }
        assertEquals(0f, samples.first(), 0f)
        assertEquals(1f, samples.last(), 0f)
        assertTrue(samples.maxOrNull()!! in 1.10f..1.11f)
        assertTrue(samples[68] in 0.98f..1f)
        assertTrue(samples.drop(90).all { it in 0.99f..1.01f })
    }

    @Test
    fun joiningHalvesCannotCrossOrReopen() {
        val values = (-10..110).map { OnboardingTimeline.join(it / 100f) }
        assertEquals(0f, values.first(), 0f)
        assertEquals(1f, values.last(), 0f)
        assertTrue(values.zipWithNext().all { (a, b) -> a <= b })
    }

    @Test
    fun eachStageSettlesWithoutJumpingBack() {
        for (stage in OnboardingTimeline.Stage.entries) {
            var previous = 0f
            var peak = 0f
            for (frame in -1..781) {
                val value = stage.at(frame / 780f)
                peak = maxOf(peak, stage.bounce(frame / 780f))
                assertTrue("$stage $frame", value in previous..1f)
                assertTrue(value - previous < 0.05f)
                previous = value
            }
            assertEquals(1f, previous, 0f)
            assertTrue("$stage peak=$peak", peak in 1.10f..1.11f)
            assertEquals(1f, stage.bounce(1f), 0f)
        }
    }

    @Test
    fun theMicrophoneTakesOverAfterTheWave() {
        val wave = OnboardingTimeline.Stage.Wave
        val mic = OnboardingTimeline.Stage.Mic
        assertEquals(1f, wave.at(0.34f), 0f)
        assertEquals(0f, mic.at(0.34f), 0f)
        assertEquals(1f, mic.at(0.44f), 0f)
    }
}

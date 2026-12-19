package com.example.myapplication.presentation.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingTimelineTest {

    @Test
    fun brandWordmarkUsesKronoAndTrailingOAsHero() {
        assertEquals("KRONO", OnboardingTimeline.ProjectName)
        assertEquals("腕上独立智能体", OnboardingTimeline.Subtitle)
        assertEquals(5, OnboardingTimeline.ProjectName.length)
        assertEquals(4, OnboardingTimeline.HeroIndex)
        assertEquals('O', OnboardingTimeline.ProjectName[OnboardingTimeline.HeroIndex])
    }

    @Test
    fun charactersRevealStrictlyInLeftToRightOrder() {
        assertEquals(0f, OnboardingTimeline.charEnter(0, 0f), 0f)
        for (i in 0 until OnboardingTimeline.ProjectName.length) {
            val mid = 0.06f + i * 0.055f + 0.02f
            assertTrue("char $i should have started at $mid", OnboardingTimeline.charEnter(i, mid) > 0f)
            if (i < OnboardingTimeline.HeroIndex) {
                assertEquals(
                    "char ${i + 1} must not start before char $i begins",
                    0f,
                    OnboardingTimeline.charEnter(i + 1, mid),
                    0f
                )
            }
            assertEquals("char $i should settle by 0.40", 1f, OnboardingTimeline.charEnter(i, 0.40f), 0f)
            assertEquals(1f, OnboardingTimeline.charAlpha(i, 0.44f), 0f)
        }
    }

    @Test
    fun leadingFourCharactersRetreatWhileHeroOStaysVisible() {
        val holdP = 0.44f
        val endRetreatP = 0.68f
        for (i in 0 until OnboardingTimeline.HeroIndex) {
            assertEquals(1f, OnboardingTimeline.charAlpha(i, holdP), 0f)
            assertEquals(0f, OnboardingTimeline.charAlpha(i, endRetreatP), 0f)
            assertTrue(
                "char $i must drift outward left during retreat",
                OnboardingTimeline.charOffsetUnits(i, 0.60f) < OnboardingTimeline.charOffsetUnits(i, holdP)
            )
            assertTrue(
                "char $i must recede in scale during retreat",
                OnboardingTimeline.charScale(i, 0.60f) < OnboardingTimeline.charScale(i, holdP)
            )
        }
        assertEquals(1f, OnboardingTimeline.charAlpha(OnboardingTimeline.HeroIndex, holdP), 0f)
        assertTrue(
            "subtitle must clear before watch expansion peaks",
            OnboardingTimeline.subtitleAlpha(0.62f) < 0.05f
        )
    }

    @Test
    fun trailingOGlidesMonotonicallyToCenterBeforeExpandingIntoWatch() {
        val startOffset = OnboardingTimeline.charOffsetUnits(OnboardingTimeline.HeroIndex, 0.44f)
        assertEquals(2f, startOffset, 0.0001f)
        var prev = startOffset
        for (frame in 44..74) {
            val current = OnboardingTimeline.charOffsetUnits(OnboardingTimeline.HeroIndex, frame / 100f)
            assertTrue("hero offset jumped back at $frame: $current > $prev", current <= prev + 0.0001f)
            prev = current
        }
        assertEquals(0f, OnboardingTimeline.charOffsetUnits(OnboardingTimeline.HeroIndex, 0.74f), 0.0001f)
    }

    @Test
    fun heroGlyphHandsOffSmoothlyToRingWatchAndSolidCore() {
        val ringStart = OnboardingTimeline.heroRingRadiusFraction(0.45f)
        val ringPeak = OnboardingTimeline.heroRingRadiusFraction(0.80f)
        assertTrue("ring should expand smoothly into watch bezel", ringPeak > ringStart * 2.5f)
        assertTrue("ring must stay well inside circular safe bounds", ringPeak in 0.20f..0.28f)

        assertEquals(0f, OnboardingTimeline.watchDetailAlpha(0.50f), 0f)
        assertTrue("watch ticks/crown must appear at watch phase", OnboardingTimeline.watchDetailAlpha(0.76f) > 0.8f)
        assertEquals(0f, OnboardingTimeline.watchDetailAlpha(0.92f), 0f)

        assertEquals(0f, OnboardingTimeline.solidFillProgress(0.72f), 0f)
        assertEquals(1f, OnboardingTimeline.solidFillProgress(0.92f), 0f)
        assertEquals(0f, OnboardingTimeline.micVisibility(0.84f), 0f)
        assertEquals(1f, OnboardingTimeline.micVisibility(1.0f), 0f)
    }

    @Test
    fun heroGlyphAndWatchRingFadeNeverLeaveBlankGap() {
        for (step in 40..90) {
            val p = step / 100f
            val visibleWeight =
                OnboardingTimeline.heroGlyphAlpha(p) + OnboardingTimeline.heroRingAlpha(p) + OnboardingTimeline.solidFillProgress(p)
            assertTrue("blank frame detected at p=$p (weight=$visibleWeight)", visibleWeight >= 0.85f)
        }
    }

    @Test
    fun reducedMotionBypassesTheEntireIntro() {
        assertEquals(5200, OnboardingTimeline.durationMs(true))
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
            for (frame in -1..521) {
                val value = stage.at(frame / 520f)
                peak = maxOf(peak, stage.bounce(frame / 520f))
                assertTrue("$stage $frame", value in previous..1f)
                assertTrue(value - previous < 0.08f)
                previous = value
            }
            assertEquals(1f, previous, 0f)
            assertTrue("$stage peak=$peak", peak in 1.10f..1.11f)
            assertEquals(1f, stage.bounce(1f), 0f)
        }
    }

    @Test
    fun controlsFollowTheFingerBeforeRelease() {
        assertEquals(0.5f, OnboardingPractice.travel(2, 0f, -14f), 0.001f)
        assertEquals(0f, OnboardingPractice.travel(2, 0f, 12f), 0.001f)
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
}

package com.example.myapplication.presentation.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class BottomBarContinuousScrollTest {
    private fun scroll(state: PresenceState, time: Long) =
        BottomBarPresence.reduce(state, PresenceEvent.Scroll(time))

    @Test
    fun touchingTheStripResetsTimeWithoutLockingLaterScrolls() {
        val hidden = (0L..3000L step 100L).fold(PresenceState(), ::scroll)
        val shown = BottomBarPresence.reduce(hidden, PresenceEvent.TapStrip(3200))
        assertEquals(BarPresence.Expanded, shown.presence)
        assertEquals(1f, shown.alpha, 0f)
        val active = scroll(shown, 5000)
        assertEquals(0.55f, active.alpha, 0f)
        assertEquals(0L, active.scrolledMs)
        val almost = (5100L..7900L step 100L).fold(active, ::scroll)
        assertEquals(BarPresence.Expanded, almost.presence)
        assertEquals(BarPresence.Collapsed, scroll(almost, 8000).presence)
    }

    @Test
    fun aSingleCrownTickStaysDimThroughThePauseThenCollapsesAtThreeSeconds() {
        val faded = scroll(PresenceState(), 10)
        assertEquals(0.55f, faded.alpha, 0f)
        val idle = BottomBarPresence.reduce(faded, PresenceEvent.Idle(300))
        assertEquals(0.55f, idle.alpha, 0f)
        assertEquals(BarPresence.Expanded, idle.presence)
        val justBefore = BottomBarPresence.reduce(idle, PresenceEvent.Idle(3009))
        assertEquals(0.55f, justBefore.alpha, 0f)
        assertEquals(BarPresence.Expanded, justBefore.presence)
        assertEquals(BarPresence.Collapsed, BottomBarPresence.reduce(justBefore, PresenceEvent.Idle(3010)).presence)
    }

    @Test
    fun touchingDimmedOrbCancelsOldDeadlineAndNextScrollArmsANewOne() {
        val faded = scroll(PresenceState(), 1000)
        val tapped = BottomBarPresence.reduce(faded, PresenceEvent.TapStrip(3999))
        assertEquals(1f, tapped.alpha, 0f)
        assertEquals(tapped, BottomBarPresence.reduce(tapped, PresenceEvent.Idle(4000)))
        val next = scroll(tapped, 4010)
        assertEquals(0.55f, BottomBarPresence.reduce(next, PresenceEvent.Idle(7009)).alpha, 0f)
        assertEquals(BarPresence.Collapsed, BottomBarPresence.reduce(next, PresenceEvent.Idle(7010)).presence)
    }

    @Test
    fun subsequentScrollsDoNotRenewTheCustomDelay() {
        val policy = PresencePolicy(collapseAfterMs = 5300L)
        val first = BottomBarPresence.reduce(PresenceState(), PresenceEvent.Scroll(100), policy)
        val next = BottomBarPresence.reduce(first, PresenceEvent.Scroll(4700), policy)
        val stillVisible = BottomBarPresence.reduce(next, PresenceEvent.Idle(5399), policy)
        assertEquals(BarPresence.Expanded, stillVisible.presence)
        assertEquals(0.55f, stillVisible.alpha, 0f)
        assertEquals(BarPresence.Collapsed, BottomBarPresence.reduce(stillVisible, PresenceEvent.Idle(5400), policy).presence)
    }

    @Test
    fun readingOrRecordingTimeNeverCountsTowardThreeSeconds() {
        for (event in listOf(PresenceEvent.TurnStart(0), PresenceEvent.ReachedBottom(0), PresenceEvent.Forced(0))) {
            val restored = BottomBarPresence.reduce(PresenceState(), event)
            val first = scroll(restored, 60_000)
            assertEquals(0L, first.scrolledMs)
            assertEquals(BarPresence.Expanded, first.presence)
            assertEquals(0.55f, first.alpha, 0f)
        }
    }

    @Test
    fun aDelayedTimerCannotExtendTheDeadlineDuringAnotherGesture() {
        val near = (0L..2900L step 100L).fold(PresenceState(), ::scroll)
        val next = scroll(near, 3450)
        assertEquals(BarPresence.Collapsed, next.presence)
        val collapsed = (3550L..6450L step 100L).fold(next, ::scroll)
        assertEquals(BarPresence.Collapsed, collapsed.presence)
        val bottom = BottomBarPresence.reduce(collapsed, PresenceEvent.ReachedBottom(6500))
        assertEquals(BarPresence.Expanded, bottom.presence)
        assertEquals(1f, bottom.alpha, 0f)
    }
}

package com.example.myapplication.agent

import org.junit.Assert.*
import org.junit.Test

class ModelAttemptReceiptTest {
    @Test fun receiptsSnapshotActualRoutesAndDoNotShareBetweenTasks() {
        val tally = ModelDispatchTally()
        tally.mark(ModelDispatchRoute.MAIN, retry = false)
        tally.mark(ModelDispatchRoute.SUB_AGENT, retry = true)
        tally.mark(ModelDispatchRoute.OWNER_REVIEW, retry = false)
        val first = tally.snapshot()
        assertEquals(AttemptCount(1, 0), first.primary)
        assertEquals(AttemptCount(0, 1), first.subAgent)
        assertEquals(AttemptCount(1, 0), first.ownerReview)
        assertEquals(AttemptCount(0, 0), first.controlledWorker)
        tally.mark(ModelDispatchRoute.SUB_AGENT, retry = false)
        assertEquals(AttemptCount(0, 1), first.subAgent)
        assertEquals(AttemptCount(1, 1), tally.snapshot().subAgent)
        assertEquals(AttemptCount(0, 0), ModelDispatchTally().snapshot().primary)
    }
}

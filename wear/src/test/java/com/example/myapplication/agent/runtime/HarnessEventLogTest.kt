package com.example.myapplication.agent.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HarnessEventLogTest {
    @Test
    fun recordsBoundedMetadataAndSupportsCursorResume() {
        var now = 100L
        val log = HarnessEventLog(rawMaxEntries = 8, clockMs = { now++ })

        val first = log.append("task-1", HarnessEventKind.TASK_STARTED)
        val second = log.append("task-1", HarnessEventKind.TOOL_REQUESTED, detailCode = "run_shell")
        val page = log.read(afterSequence = first.sequence, limit = 1)

        assertEquals(listOf(second), page.events)
        assertEquals(second.sequence, page.nextCursor)
        assertFalse(page.hasMore)
        assertEquals(100L, first.timestampMs)
        assertEquals("run_shell", second.detailCode)
    }

    @Test
    fun retentionDropsOldestRowsWithoutReusingSequences() {
        val log = HarnessEventLog(rawMaxEntries = 8, clockMs = { 1L })
        val events = (1..10).map { log.append("task", HarnessEventKind.MODEL_TURN_STARTED) }

        val snapshot = log.checkpoint()
        assertEquals(8, snapshot.events.size)
        assertEquals(events[2].sequence, snapshot.oldestSequence)
        assertEquals(events.last().sequence, snapshot.nextCursor)
        assertEquals(8, log.size())
    }

    @Test
    fun pageReportsMoreRowsAndCheckpointIsStable() {
        val log = HarnessEventLog(clockMs = { 42L })
        repeat(3) { log.append("task", HarnessEventKind.TOOL_RESULT_RECORDED) }

        val first = log.read(limit = 2)
        assertEquals(2, first.events.size)
        assertTrue(first.hasMore)
        val second = log.read(afterSequence = first.nextCursor, limit = 2)
        assertEquals(1, second.events.size)
        assertFalse(second.hasMore)
        assertEquals(3, log.checkpoint().events.size)
    }

    @Test
    fun stopReasonIsStructuredAndInvalidIdentifiersAreRejected() {
        val log = HarnessEventLog(clockMs = { 9L })
        val stopped = log.append(
            taskId = "task:1",
            kind = HarnessEventKind.TASK_STOPPED,
            stopReason = HarnessStopReason.BUDGET_EXHAUSTED,
            detailCode = "model_call_budget_exceeded",
        )
        assertEquals(HarnessStopReason.BUDGET_EXHAUSTED, stopped.stopReason)
        assertEquals("model_call_budget_exceeded", stopped.detailCode)
        assertNull(log.read(afterSequence = stopped.sequence).events.firstOrNull())

        assertTrue(runCatching { log.append("bad task", HarnessEventKind.TASK_STARTED) }.isFailure)
        assertTrue(runCatching { log.append("task", HarnessEventKind.TASK_STARTED, detailCode = "bad code!") }.isFailure)
    }

    @Test
    fun acceptsStableDurableInvocationIdentityAndRejectsOverlongValues() {
        val log = HarnessEventLog(clockMs = { 9L })
        val stableId = "inv1_" + "a".repeat(64)

        val event = log.append(
            taskId = "task",
            kind = HarnessEventKind.TOOL_RESULT_RECORDED,
            invocationId = stableId,
            toolOutcome = HarnessToolOutcome.REPORTED_OK,
        )

        assertEquals(stableId, event.invocationId)
        assertTrue(
            runCatching {
                log.append(
                    taskId = "task",
                    kind = HarnessEventKind.TOOL_RESULT_RECORDED,
                    invocationId = "inv1_" + "b".repeat(124),
                    toolOutcome = HarnessToolOutcome.REPORTED_OK,
                )
            }.isFailure
        )
    }
}

package com.example.myapplication.agent.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DurableHarnessEventRecorderTest {
    @Test
    fun emittedEventsAreRecordedInSourceOrderAndQueryableByRun() {
        val source = HarnessEventLog()
        val store = FakeHarnessEventStore()
        val recorder = DurableHarnessEventRecorder(store)
        val started = source.append("session-a", HarnessEventKind.TASK_STARTED, runId = "run-a", ownerEpoch = 3L)
        val modelTurn = source.append("session-a", HarnessEventKind.MODEL_TURN_STARTED, runId = "run-a", ownerEpoch = 3L)
        val otherRun = source.append("session-a", HarnessEventKind.TASK_STARTED, runId = "run-b", ownerEpoch = 4L)

        val first = recorder.record(started)
        val second = recorder.record(modelTurn)
        recorder.record(otherRun)

        assertEquals(listOf(started, modelTurn, otherRun), store.appended)
        assertTrue(second.cursor > first.cursor)
        val runPage = recorder.readRun("run-a")
        assertEquals(listOf(started, modelTurn), runPage.events.map { it.event })
        assertEquals(2L, runPage.nextCursor)
    }

    @Test
    fun persistentAppendFailureIsThrownAndBlocksLaterSourceEventsUntilRetry() {
        val source = HarnessEventLog()
        val store = FakeHarnessEventStore().apply { failNextAppend = true }
        val recorder = DurableHarnessEventRecorder(store)
        val started = source.append("session-a", HarnessEventKind.TASK_STARTED, runId = "run-a")
        val modelTurn = source.append("session-a", HarnessEventKind.MODEL_TURN_STARTED, runId = "run-a")

        val persistenceFailure = runCatching { recorder.record(started) }.exceptionOrNull()
        assertTrue(persistenceFailure is IllegalStateException)
        assertEquals("Unable to durably append harness event", persistenceFailure?.message)
        val skippedSourceEvent = runCatching { recorder.record(modelTurn) }.exceptionOrNull()
        assertTrue(skippedSourceEvent is IllegalArgumentException)
        assertTrue(store.appended.isEmpty())

        recorder.record(started)
        recorder.record(modelTurn)
        assertEquals(listOf(started, modelTurn), store.appended)
    }

    @Test
    fun rejectsDuplicateOrNonMonotonicSourceSequence() {
        val source = HarnessEventLog()
        val recorder = DurableHarnessEventRecorder(FakeHarnessEventStore())
        val first = source.append("session", HarnessEventKind.TASK_STARTED, runId = "run")
        val second = source.append("session", HarnessEventKind.MODEL_TURN_STARTED, runId = "run")
        recorder.record(first)
        recorder.record(second)

        assertTrue(runCatching { recorder.record(first) }.exceptionOrNull() is IllegalArgumentException)
        val skipped = second.copy(sequence = second.sequence + 2)
        assertTrue(runCatching { recorder.record(skipped) }.exceptionOrNull() is IllegalArgumentException)
    }

    private class FakeHarnessEventStore : HarnessEventStore {
        val appended = mutableListOf<HarnessEvent>()
        var failNextAppend = false
        private var cursor = 0L

        override fun append(event: HarnessEvent): Result<StoredHarnessEvent> {
            if (failNextAppend) {
                failNextAppend = false
                return Result.failure(IllegalStateException("simulated durable write failure"))
            }
            appended += event
            cursor++
            val scope = event.runId ?: "legacy:${event.taskId}"
            return Result.success(StoredHarnessEvent(cursor, "$scope:${event.sequence}", event))
        }

        override fun readRun(runId: String, afterCursor: Long, limit: Int): Result<StoredHarnessEventPage> {
            val all = appended.mapIndexed { index, event ->
                val scope = event.runId ?: "legacy:${event.taskId}"
                StoredHarnessEvent(index + 1L, "$scope:${event.sequence}", event)
            }.filter { it.event.runId == runId && it.cursor > afterCursor }
            val page = all.take(limit)
            return Result.success(StoredHarnessEventPage(
                events = page,
                nextCursor = page.lastOrNull()?.cursor ?: afterCursor,
                hasMore = all.size > page.size,
                oldestCursor = appended.indices.firstOrNull()?.plus(1L),
            ))
        }

        override fun readLegacyTask(taskId: String, afterCursor: Long, limit: Int): Result<StoredHarnessEventPage> {
            val all = appended.mapIndexed { index, event ->
                StoredHarnessEvent(index + 1L, "legacy:${event.taskId}:${event.sequence}", event)
            }.filter { it.event.runId == null && it.event.taskId == taskId && it.cursor > afterCursor }
            val page = all.take(limit)
            return Result.success(StoredHarnessEventPage(
                events = page,
                nextCursor = page.lastOrNull()?.cursor ?: afterCursor,
                hasMore = all.size > page.size,
                oldestCursor = appended.indices.firstOrNull()?.plus(1L),
            ))
        }
    }
}

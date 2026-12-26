package com.example.myapplication.agent.runtime

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PersistentHarnessEventStoreTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun persistsOnlySanitizedMetadataAndReadsEventsByRunAfterReopen() {
        val file = File(temp.root, "harness-events.log")
        val store = PersistentHarnessEventStore(file, maxEntries = 8)
        val first = store.append(event("private-task-alpha", 1, HarnessEventKind.TASK_STARTED,
            runId = "private-run-alpha",
            detailCode = "user-private-prompt-token")).getOrThrow()
        val second = store.append(event("private-task-alpha", 2, HarnessEventKind.TOOL_RESULT_RECORDED,
            detailCode = "tool_result_unknown", toolOutcome = HarnessToolOutcome.UNKNOWN,
            invocationId = "private-invocation-token", runId = "private-run-alpha", ownerEpoch = 9L)).getOrThrow()
        store.append(event("private-task-beta", 1, HarnessEventKind.TASK_STARTED,
            runId = "private-run-beta")).getOrThrow()

        val reopened = PersistentHarnessEventStore(file, maxEntries = 8)
        val page = reopened.readRun("private-run-alpha", afterCursor = first.cursor, limit = 8).getOrThrow()
        assertEquals(listOf(second.cursor), page.events.map { it.cursor })
        assertEquals("tool_result_unknown", page.events.single().event.detailCode)
        assertEquals(HarnessToolOutcome.UNKNOWN, page.events.single().event.toolOutcome)
        assertFalse(page.events.single().event.taskId == "private-task-alpha")
        assertFalse(page.events.single().event.runId == "private-run-alpha")
        assertEquals(9L, page.events.single().event.ownerEpoch)
        assertNull(reopened.readRun("private-run-alpha").getOrThrow().events.first().event.detailCode)
        assertEquals(1, reopened.readRun("private-run-beta").getOrThrow().events.size)

        val raw = file.readText()
        assertFalse(raw.contains("private-run-alpha"))
        assertFalse(raw.contains("private-task-alpha"))
        assertFalse(raw.contains("user-private-prompt-token"))
        assertFalse(raw.contains("private-invocation-token"))
    }

    @Test
    fun cursorIsGloballyMonotonicAndDuplicateIdentityIsIdempotent() {
        val store = PersistentHarnessEventStore(File(temp.root, "harness-events.log"), maxEntries = 8)
        val firstInput = event("same-task", 1, HarnessEventKind.TASK_STARTED, runId = "run-a")
        val first = store.append(firstInput).getOrThrow()
        val duplicate = store.append(firstInput).getOrThrow()
        val next = store.append(event("same-task", 1, HarnessEventKind.TASK_STARTED, runId = "run-b")).getOrThrow()

        assertEquals(first.cursor, duplicate.cursor)
        assertEquals(first.eventId, duplicate.eventId)
        assertTrue(next.cursor > duplicate.cursor)
        assertEquals(1L, store.readRun("run-a").getOrThrow().events.single().cursor)
        assertEquals(2L, store.readRun("run-b").getOrThrow().events.single().cursor)
        assertEquals(2L, next.cursor)
    }

    @Test
    fun rejectsConflictingPayloadForTheSameStableEventIdentity() {
        val store = PersistentHarnessEventStore(File(temp.root, "harness-events.log"), maxEntries = 8)
        store.append(event("task", 1, HarnessEventKind.TASK_STARTED, runId = "run")).getOrThrow()

        val conflict = store.append(event("task", 1, HarnessEventKind.TASK_FAILED,
            stopReason = HarnessStopReason.ERROR, runId = "run"))
        assertTrue(conflict.isFailure)
        assertEquals(1, store.readRun("run").getOrThrow().events.size)
        assertEquals(1L, store.readRun("run").getOrThrow().nextCursor)
    }

    @Test
    fun refusesCapacityWithoutEvictingExistingEvidence() {
        val file = File(temp.root, "harness-events.log")
        val store = PersistentHarnessEventStore(file, maxEntries = 8)
        repeat(8) { index -> store.append(event("task-$index", 1, HarnessEventKind.TASK_STARTED,
            runId = "run-$index")).getOrThrow() }
        val before = Files.readAllBytes(file.toPath())

        assertTrue(store.append(event("new-task", 1, HarnessEventKind.TASK_STARTED,
            runId = "run-new")).isFailure)
        assertTrue(before.contentEquals(Files.readAllBytes(file.toPath())))
    }

    @Test
    fun corruptStoreFailsClosedForReadsAndWrites() {
        val file = File(temp.root, "harness-events.log")
        val store = PersistentHarnessEventStore(file, maxEntries = 8)
        store.append(event("task", 1, HarnessEventKind.TASK_STARTED, runId = "run")).getOrThrow()
        val bytes = Files.readAllBytes(file.toPath())
        val text = String(bytes, StandardCharsets.UTF_8)
        Files.write(file.toPath(), text.replace("TASK_STARTED", "TASK_FAILED").toByteArray(StandardCharsets.UTF_8))

        assertTrue(PersistentHarnessEventStore(file, maxEntries = 8).readRun("run").isFailure)
        assertTrue(PersistentHarnessEventStore(file, maxEntries = 8)
            .append(event("task", 2, HarnessEventKind.TASK_STOPPED, stopReason = HarnessStopReason.COMPLETED,
                runId = "run")).isFailure)
    }

    @Test
    fun isolatesRunsForTheSameTaskAndPersistsHashedRunIdentityAndOwnerEpoch() {
        val file = File(temp.root, "harness-events.log")
        val store = PersistentHarnessEventStore(file, maxEntries = 8)
        store.append(event("same-task", 1, HarnessEventKind.TASK_STARTED, runId = "run-one", ownerEpoch = 11L)).getOrThrow()
        store.append(event("same-task", 1, HarnessEventKind.TASK_STARTED, runId = "run-two", ownerEpoch = 12L)).getOrThrow()

        val reopened = PersistentHarnessEventStore(file, maxEntries = 8)
        val firstRun = reopened.readRun("run-one").getOrThrow().events.single().event
        val secondRun = reopened.readRun("run-two").getOrThrow().events.single().event
        assertEquals(11L, firstRun.ownerEpoch)
        assertEquals(12L, secondRun.ownerEpoch)
        assertFalse(firstRun.runId == "run-one")
        assertFalse(secondRun.runId == "run-two")
        assertFalse(firstRun.runId == secondRun.runId)
    }

    @Test
    fun legacyNullRunIdUsesOnlyExplicitTaskScopedFallback() {
        val file = File(temp.root, "harness-events.log")
        val store = PersistentHarnessEventStore(file, maxEntries = 8)
        store.append(event("legacy-task", 1, HarnessEventKind.TASK_STARTED)).getOrThrow()

        assertTrue(store.readRun("legacy-task").getOrThrow().events.isEmpty())
        val legacy = store.readLegacyTask("legacy-task").getOrThrow().events.single().event
        assertNull(legacy.runId)
        assertNull(legacy.ownerEpoch)
        assertFalse(legacy.taskId == "legacy-task")
    }

    @Test
    fun acceptsStableDurableInvocationIdentityAndRejectsOverlongValues() {
        val file = File(temp.root, "harness-events.log")
        val store = PersistentHarnessEventStore(file, maxEntries = 8)
        val stableId = "inv1_" + "a".repeat(64)

        val stored = store.append(
            event(
                taskId = "task",
                sequence = 1,
                kind = HarnessEventKind.TOOL_RESULT_RECORDED,
                invocationId = stableId,
                runId = "run",
                toolOutcome = HarnessToolOutcome.REPORTED_OK,
            )
        ).getOrThrow()

        assertEquals(64, stored.event.invocationId?.length)
        assertTrue(store.readRun("run").getOrThrow().events.single().event.invocationId?.matches(Regex("^[a-f0-9]{64}$")) == true)
        assertTrue(
            store.append(
                event(
                    taskId = "task",
                    sequence = 2,
                    kind = HarnessEventKind.TOOL_RESULT_RECORDED,
                    invocationId = "inv1_" + "b".repeat(124),
                    runId = "run",
                    toolOutcome = HarnessToolOutcome.REPORTED_OK,
                )
            ).isFailure
        )
    }

    @Test
    fun persistsDelegationEdgeAsHashedMetadataAndReopensIt() {
        val file = File(temp.root, "harness-events.log")
        val store = PersistentHarnessEventStore(file, maxEntries = 8)
        val identity = DelegationIdentity.create("run", "parent-invocation")
        store.append(
            event(
                taskId = "task",
                sequence = 1,
                kind = HarnessEventKind.TOOL_REQUESTED,
                invocationId = "child-invocation",
                runId = "run",
                delegationId = identity.delegationId,
                parentInvocationId = identity.parentInvocationId,
            )
        ).getOrThrow()

        val reopened = PersistentHarnessEventStore(file, maxEntries = 8)
        val stored = reopened.readRun("run").getOrThrow().events.single().event
        assertTrue(stored.delegationId?.matches(Regex("^[a-f0-9]{64}$")) == true)
        assertTrue(stored.parentInvocationId?.matches(Regex("^[a-f0-9]{64}$")) == true)
        assertTrue(!file.readText().contains(identity.delegationId))
        assertTrue(!file.readText().contains(identity.parentInvocationId))
    }

    @Test
    fun fillingPastDefaultCapacityCompactsOldestTerminalRunsAndPreservesActiveRuns() {
        val file = File(temp.root, "harness-events-default.log")
        val store = PersistentHarnessEventStore(file)
        // Keep one active non-terminal run from the very beginning.
        val activeStart = store.append(
            event("active-task", 1, HarnessEventKind.TASK_STARTED, runId = "active-run")
        ).getOrThrow()

        // Fill remaining 1023 slots with completed terminal runs (511 x 2 + 1? Use 512 terminal runs:
        // 1 active + 511*2 = 1023, then 1 more active or terminal event triggers compaction cleanly).
        repeat(511) { idx ->
            store.append(event("task-$idx", 1, HarnessEventKind.TASK_STARTED, runId = "run-$idx")).getOrThrow()
            store.append(
                event(
                    "task-$idx",
                    2,
                    HarnessEventKind.TASK_STOPPED,
                    stopReason = HarnessStopReason.COMPLETED,
                    runId = "run-$idx",
                )
            ).getOrThrow()
        }
        // Now exactly 1023 entries: add one more active run to hit 1024 exactly.
        val secondActive = store.append(
            event("active-task-2", 1, HarnessEventKind.TASK_STARTED, runId = "active-run-2")
        ).getOrThrow()

        // 1025th entry starts a brand-new run: must evict oldest completed run-0, keeping both active runs.
        val newRun = store.append(
            event("fresh-task", 1, HarnessEventKind.TASK_STARTED, runId = "fresh-run")
        ).getOrThrow()
        assertEquals(1025L, newRun.cursor)

        val reopened = PersistentHarnessEventStore(file)
        assertTrue("oldest terminal run should be evicted", reopened.readRun("run-0").getOrThrow().events.isEmpty())
        assertEquals(listOf(activeStart.cursor), reopened.readRun("active-run").getOrThrow().events.map { it.cursor })
        assertEquals(listOf(secondActive.cursor), reopened.readRun("active-run-2").getOrThrow().events.map { it.cursor })
        assertEquals(listOf(newRun.cursor), reopened.readRun("fresh-run").getOrThrow().events.map { it.cursor })
        assertEquals(1, reopened.readRun("run-510").getOrThrow().events.first().event.sequence.toInt())
        assertEquals(2, reopened.readRun("run-510").getOrThrow().events.size)
        assertEquals(activeStart.cursor, reopened.readRun("fresh-run").getOrThrow().oldestCursor)
    }

    @Test
    fun compactionEvictsOldestCompletedTerminalRunAndKeepsCursorMonotonicAtMinCapacity() {
        val file = File(temp.root, "harness-events-order.log")
        val store = PersistentHarnessEventStore(file, maxEntries = 4)
        // run-long starts first, finishes second; run-short starts second, finishes first.
        store.append(event("t-long", 1, HarnessEventKind.TASK_STARTED, runId = "run-long")).getOrThrow()
        store.append(event("t-short", 1, HarnessEventKind.TASK_STARTED, runId = "run-short")).getOrThrow()
        store.append(
            event("t-short", 2, HarnessEventKind.TASK_FAILED, stopReason = HarnessStopReason.ERROR, runId = "run-short")
        ).getOrThrow()
        store.append(
            event("t-long", 2, HarnessEventKind.TASK_STOPPED, stopReason = HarnessStopReason.COMPLETED, runId = "run-long")
        ).getOrThrow()

        val next = store.append(event("t-next", 1, HarnessEventKind.TASK_STARTED, runId = "run-next")).getOrThrow()
        assertEquals(5L, next.cursor)
        assertTrue(store.readRun("run-short").getOrThrow().events.isEmpty())
        assertEquals(2, store.readRun("run-long").getOrThrow().events.size)

        val singleFile = File(temp.root, "harness-events-single.log")
        val single = PersistentHarnessEventStore(singleFile, maxEntries = 1)
        val first = single.append(
            event("t1", 1, HarnessEventKind.TASK_STOPPED, stopReason = HarnessStopReason.COMPLETED, runId = "r1")
        ).getOrThrow()
        val second = single.append(event("t2", 1, HarnessEventKind.TASK_STARTED, runId = "r2")).getOrThrow()
        assertEquals(1L, first.cursor)
        assertEquals(2L, second.cursor)
        assertTrue(single.append(event("t3", 1, HarnessEventKind.TASK_STARTED, runId = "r3")).isFailure)
    }

    private fun event(
        taskId: String,
        sequence: Long,
        kind: HarnessEventKind,
        stopReason: HarnessStopReason? = null,
        detailCode: String? = null,
        toolOutcome: HarnessToolOutcome? = null,
        invocationId: String? = null,
        runId: String? = null,
        ownerEpoch: Long? = null,
        delegationId: String? = null,
        parentInvocationId: String? = null,
    ) = HarnessEvent(sequence, taskId, kind, 42L, stopReason, detailCode, toolOutcome, invocationId, runId, ownerEpoch,
        delegationId, parentInvocationId)
}

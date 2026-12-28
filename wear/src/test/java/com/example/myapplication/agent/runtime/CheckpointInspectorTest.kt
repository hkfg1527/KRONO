package com.example.myapplication.agent.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CheckpointInspectorTest {
    private val sampleManifestHash = "a".repeat(64)

    @Test
    fun diffCheckpointsTracksStateEpochCursorInvocationsAndNeverClaimsVerified() {
        val left = TaskCheckpoint(
            taskId = "task-1",
            status = TaskCheckpointStatus.WAITING_APPROVAL,
            cursor = 10L,
            requestId = "req-1",
            toolName = "run_shell",
            detailCode = "execution_in_progress",
            updatedAtMs = 1_000L,
            runId = "run-1",
            ownerEpoch = 1L,
            invocationId = "inv-1",
            evidenceCursor = 4L,
            receiptCursor = null,
        )
        val right = left.copy(
            status = TaskCheckpointStatus.RECOVERY_REQUIRED,
            cursor = 14L,
            detailCode = "tool_result_unknown",
            updatedAtMs = 2_500L,
            ownerEpoch = 2L,
            invocationId = "inv-2",
            receiptCursor = 9L,
        )

        val diff = CheckpointInspector.diffCheckpoints(left, right)

        assertTrue(diff.statusChanged)
        assertEquals(TaskCheckpointStatus.WAITING_APPROVAL, diff.leftStatus)
        assertEquals(TaskCheckpointStatus.RECOVERY_REQUIRED, diff.rightStatus)
        assertTrue(diff.ownerEpochChanged)
        assertEquals(1L, diff.ownerEpochDelta)
        assertEquals(4L, diff.cursorDelta)
        assertTrue(diff.leftEvidenceCursorPresent)
        assertTrue(diff.rightEvidenceCursorPresent)
        assertFalse(diff.leftReceiptCursorPresent)
        assertTrue(diff.rightReceiptCursorPresent)
        assertTrue(diff.receiptCursorPresent)
        assertFalse("receipt cursor presence never implies independent verification", diff.independentlyVerified)
        assertEquals(listOf("inv-2"), diff.unresolvedInvocationsAdded)
        assertEquals(listOf("inv-1"), diff.unresolvedInvocationsResolved)
        assertEquals(1_500L, diff.timestampDeltaMs)
    }

    @Test
    fun diffCheckpointsSupportsExplicitManifestUnresolvedSets() {
        val left = TaskCheckpoint(
            taskId = "task-2",
            status = TaskCheckpointStatus.COMPLETED,
            cursor = 5L,
            updatedAtMs = 1_000L,
            invocationId = "inv-done",
            receiptCursor = 3L,
        )
        val right = left.copy(updatedAtMs = 2_000L)

        val inferred = CheckpointInspector.diffCheckpoints(left, right)
        assertTrue(inferred.unresolvedInvocationsAdded.isEmpty())
        assertTrue(inferred.unresolvedInvocationsResolved.isEmpty())
        assertTrue(inferred.receiptCursorPresent)
        assertFalse(inferred.independentlyVerified)

        val explicit = CheckpointInspector.diffCheckpoints(
            left = left,
            right = right,
            leftUnresolvedIds = setOf("inv-a", "inv-b"),
            rightUnresolvedIds = setOf("inv-b", "inv-c"),
        )
        assertEquals(listOf("inv-c"), explicit.unresolvedInvocationsAdded)
        assertEquals(listOf("inv-a"), explicit.unresolvedInvocationsResolved)
    }

    @Test
    fun planStaleGcProtectsActiveWaitingRecoveryInterruptedManifestAndUnresolvedRows() {
        val nowMs = 100_000L
        val maxAgeMs = 10_000L
        val oldMs = 1_000L

        val checkpoints = listOf(
            TaskCheckpoint("task-active", TaskCheckpointStatus.COMPLETED, updatedAtMs = oldMs, runId = "run-live"),
            TaskCheckpoint("task-active-run", TaskCheckpointStatus.FAILED, updatedAtMs = oldMs, runId = "active-run-id"),
            TaskCheckpoint("task-approval", TaskCheckpointStatus.WAITING_APPROVAL, updatedAtMs = oldMs),
            TaskCheckpoint("task-recovery", TaskCheckpointStatus.RECOVERY_REQUIRED, updatedAtMs = oldMs),
            TaskCheckpoint("task-interrupted", TaskCheckpointStatus.INTERRUPTED, updatedAtMs = oldMs),
            TaskCheckpoint(
                "task-detail-open",
                TaskCheckpointStatus.FAILED,
                detailCode = "tool_result_unknown",
                updatedAtMs = oldMs,
            ),
            TaskCheckpoint(
                "task-manifest",
                TaskCheckpointStatus.COMPLETED,
                manifestRef = sampleManifestHash,
                updatedAtMs = oldMs,
            ),
            TaskCheckpoint(
                "task-unresolved-inv",
                TaskCheckpointStatus.COMPLETED,
                invocationId = "inv-open-9",
                updatedAtMs = oldMs,
            ),
            TaskCheckpoint("task-recent", TaskCheckpointStatus.COMPLETED, updatedAtMs = 95_000L),
            TaskCheckpoint("task-future", TaskCheckpointStatus.COMPLETED, updatedAtMs = 105_000L),
            TaskCheckpoint("task-stale-ok", TaskCheckpointStatus.COMPLETED, updatedAtMs = oldMs, receiptCursor = 7L),
            TaskCheckpoint("task-stale-cancel", TaskCheckpointStatus.CANCELLED, updatedAtMs = oldMs),
        )

        val plan = CheckpointInspector.planStaleGc(
            checkpoints = checkpoints,
            nowMs = nowMs,
            maxAgeMs = maxAgeMs,
            activeSessionIds = setOf("task-active", "active-run-id"),
            unresolvedInvocationIds = setOf("inv-open-9"),
        )

        assertTrue(plan.dryRun)
        val byTask = plan.entries.associateBy { it.taskId }

        assertEquals(CheckpointGcCategory.KEEP_ACTIVE, byTask.getValue("task-active").category)
        assertEquals(CheckpointGcCategory.KEEP_ACTIVE, byTask.getValue("task-active-run").category)
        assertEquals(CheckpointGcCategory.KEEP_UNRESOLVED, byTask.getValue("task-approval").category)
        assertEquals(CheckpointGcCategory.KEEP_UNRESOLVED, byTask.getValue("task-recovery").category)
        assertEquals(CheckpointGcCategory.KEEP_UNRESOLVED, byTask.getValue("task-interrupted").category)
        assertEquals(CheckpointGcCategory.KEEP_UNRESOLVED, byTask.getValue("task-detail-open").category)
        assertEquals(CheckpointGcCategory.KEEP_UNRESOLVED, byTask.getValue("task-manifest").category)
        assertEquals(CheckpointGcCategory.KEEP_UNRESOLVED, byTask.getValue("task-unresolved-inv").category)
        assertEquals(CheckpointGcCategory.KEEP_RECENT, byTask.getValue("task-recent").category)
        assertEquals(CheckpointGcCategory.KEEP_RECENT, byTask.getValue("task-future").category)
        assertEquals(CheckpointGcCategory.SAFE_TO_PRUNE, byTask.getValue("task-stale-ok").category)
        assertEquals(CheckpointGcCategory.SAFE_TO_PRUNE, byTask.getValue("task-stale-cancel").category)

        assertTrue(byTask.getValue("task-stale-ok").receiptCursorPresent)
        assertFalse(byTask.getValue("task-stale-ok").independentlyVerified)

        assertEquals(2, plan.reclaimableCount)
        assertEquals(
            CheckpointInspector.estimateRowBytes(checkpoints.first { it.taskId == "task-stale-ok" }) +
                CheckpointInspector.estimateRowBytes(checkpoints.first { it.taskId == "task-stale-cancel" }),
            plan.reclaimableBytesEst,
        )
        assertEquals(2, plan.countsByCategory[CheckpointGcCategory.KEEP_ACTIVE])
        assertEquals(6, plan.countsByCategory[CheckpointGcCategory.KEEP_UNRESOLVED])
        assertEquals(2, plan.countsByCategory[CheckpointGcCategory.KEEP_RECENT])
        assertEquals(2, plan.countsByCategory[CheckpointGcCategory.SAFE_TO_PRUNE])
    }
}

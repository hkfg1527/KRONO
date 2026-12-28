package com.example.myapplication.agent.runtime

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TaskCheckpointOwnerFenceTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun newOwnerAdmissionKeepsPriorRunAndFencesItsLateWrites() {
        val file = File(temp.root, "owner-fence-checkpoints.tsv")
        val store = TaskCheckpointStore(file)
        val currentOwner = TaskCheckpoint(
            taskId = "shared-session",
            status = TaskCheckpointStatus.RECOVERY_REQUIRED,
            cursor = 1L,
            requestId = "request-a",
            detailCode = "execution_in_progress",
            updatedAtMs = 10L,
            runId = "run-a",
            ownerEpoch = 1L,
        )
        store.saveWithSafeEviction(currentOwner, emptyList()).getOrThrow()
        val nextOwner = currentOwner.copy(
            cursor = 2L,
            requestId = "request-b",
            updatedAtMs = 11L,
            runId = "run-b",
            ownerEpoch = 2L,
        )
        store.saveWithSafeEviction(nextOwner, emptyList()).getOrThrow()
        assertEquals(nextOwner, store.load(currentOwner.taskId))
        assertTrue(store.loadAll().any { it.runId == currentOwner.runId && it.requestId == currentOwner.requestId })
        val afterHandoff = file.readBytes()

        assertTrue(store.saveOwned(currentOwner.copy(cursor = 99L, updatedAtMs = 99L)).isFailure)
        assertTrue("stale owner must not mutate its preserved evidence", afterHandoff.contentEquals(file.readBytes()))
        assertEquals(nextOwner, store.load(currentOwner.taskId))
    }

    @Test
    fun verifiedTerminalHandoffAllowsNewOwnerAndFencesLateWrites() {
        val file = File(temp.root, "verified-owner-handoff.tsv")
        val store = TaskCheckpointStore(file)
        val runA = TaskCheckpoint(
            taskId = "shared-session",
            status = TaskCheckpointStatus.RECOVERY_REQUIRED,
            cursor = 1L,
            requestId = "request-a",
            detailCode = "execution_in_progress",
            updatedAtMs = 10L,
            runId = "run-a",
            ownerEpoch = 1L,
        )
        store.saveWithSafeEviction(runA, emptyList()).getOrThrow()
        assertTrue(store.saveOwned(runA).isSuccess)
        val currentUpdate = runA.copy(cursor = 2L, updatedAtMs = 11L)
        assertTrue(store.saveOwned(currentUpdate).isSuccess)
        val terminalA = currentUpdate.copy(
            status = TaskCheckpointStatus.COMPLETED,
            detailCode = "completed",
            updatedAtMs = 12L,
        )
        assertTrue(store.saveOwned(terminalA).isSuccess)

        val runB = terminalA.copy(
            status = TaskCheckpointStatus.RECOVERY_REQUIRED,
            cursor = 3L,
            requestId = "request-b",
            detailCode = "execution_in_progress",
            updatedAtMs = 13L,
            runId = "run-b",
            ownerEpoch = 2L,
        )
        store.saveWithSafeEviction(runB, listOf(terminalA)).getOrThrow()
        val savedRunB = store.load(runB.taskId)!!
        assertEquals(runB.copy(updatedAtMs = savedRunB.updatedAtMs), savedRunB)
        assertTrue("a new run must advance the task's persisted timestamp", savedRunB.updatedAtMs > terminalA.updatedAtMs)
        val afterHandoff = file.readBytes()

        assertTrue(store.saveOwned(terminalA.copy(cursor = 99L, updatedAtMs = 99L)).isFailure)
        assertTrue(afterHandoff.contentEquals(file.readBytes()))
        assertTrue(store.saveOwned(runB.copy(ownerEpoch = 1L, cursor = 100L, updatedAtMs = 100L)).isFailure)
        assertTrue(afterHandoff.contentEquals(file.readBytes()))
        assertEquals(savedRunB, store.load(runB.taskId))
        assertFalse(afterHandoff.isEmpty())
    }
}

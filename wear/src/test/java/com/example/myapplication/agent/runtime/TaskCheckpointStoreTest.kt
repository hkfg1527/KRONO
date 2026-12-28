package com.example.myapplication.agent.runtime

import com.example.myapplication.agent.TaskStatus
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TaskCheckpointStoreTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun restartRestoresApprovalTerminalAndUnknownToolResultStates() {
        val file = File(temp.root, "task-checkpoints.json")
        val first = TaskCheckpointStore(file, clockMs = { 10L })
        first.save("approval", TaskCheckpointStatus.WAITING_APPROVAL, cursor = 4L, requestId = "req-4", toolName = "calendar", detailCode = "owner_review").getOrThrow()
        first.save("done", TaskCheckpointStatus.COMPLETED, cursor = 7L, detailCode = "completed").getOrThrow()
        first.save("unknown", TaskCheckpointStatus.RECOVERY_REQUIRED, cursor = 8L, toolName = "run_shell", detailCode = "tool_result_unknown").getOrThrow()

        val reopened = TaskCheckpointStore(file, clockMs = { 99L })
        assertEquals(TaskCheckpointStatus.WAITING_APPROVAL, reopened.load("approval")?.status)
        assertEquals("req-4", reopened.load("approval")?.requestId)
        assertEquals(TaskCheckpointStatus.COMPLETED, reopened.load("done")?.status)
        assertEquals(TaskCheckpointStatus.RECOVERY_REQUIRED, reopened.load("unknown")?.status)
        assertEquals("tool_result_unknown", reopened.load("unknown")?.detailCode)
    }

    @Test
    fun runningStateCannotBePersistedAndSensitiveFieldsNeverEnterFile() {
        val file = File(temp.root, "task-checkpoints.json")
        val store = TaskCheckpointStore(file)
        assertTrue(store.save("live", TaskStatus.WAITING_APPROVAL, requestId = "req").isSuccess)
        assertTrue(store.save("running", TaskStatus.RUNNING).isFailure)
        assertTrue(runCatching {
            store.save(TaskCheckpoint("bad id", TaskCheckpointStatus.COMPLETED, updatedAtMs = 1L)).getOrThrow()
        }.isFailure)
        val raw = file.readText()
        assertFalse(raw.contains("prompt"))
        assertFalse(raw.contains("arguments"))
        assertFalse(raw.contains("output"))
    }

    @Test
    fun removeIsDurableAndUnknownTaskIsAbsent() {
        val file = File(temp.root, "task-checkpoints.json")
        TaskCheckpointStore(file).save("done", TaskCheckpointStatus.COMPLETED, detailCode = "ok").getOrThrow()
        assertEquals(TaskCheckpointStatus.COMPLETED, TaskCheckpointStore(file).load("done")?.status)
        TaskCheckpointStore(file).remove("done").getOrThrow()
        assertNull(TaskCheckpointStore(file).load("done"))
    }

    @Test
    fun staleTerminalProjectionCannotEvictCheckpointThatBecameUnsettled() {
        val file = File(temp.root, "stale-projection-checkpoints.txt")
        val store = TaskCheckpointStore(file)
        store.save("candidate", TaskCheckpointStatus.COMPLETED, cursor = 1L,
            detailCode = "completed").getOrThrow()
        repeat(255) { index ->
            store.save("protected-$index", TaskCheckpointStatus.RECOVERY_REQUIRED, cursor = 1L,
                requestId = "request-$index", detailCode = "tool_result_unknown").getOrThrow()
        }
        val staleCandidate = store.load("candidate")!!
        store.save("candidate", TaskCheckpointStatus.RECOVERY_REQUIRED, cursor = 2L,
            requestId = "new-request", detailCode = "tool_result_unknown").getOrThrow()
        val before = file.readBytes()

        val result = store.saveWithSafeEviction(
            TaskCheckpoint("new-task", TaskCheckpointStatus.RECOVERY_REQUIRED,
                cursor = 1L, detailCode = "execution_in_progress", updatedAtMs = 20L),
            listOf(staleCandidate),
        )

        assertTrue(result.isFailure)
        assertTrue(before.contentEquals(file.readBytes()))
        assertEquals(TaskCheckpointStatus.RECOVERY_REQUIRED, store.load("candidate")?.status)
        assertNull(store.load("new-task"))
    }

}

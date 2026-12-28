package com.example.myapplication.agent.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class TaskCheckpointCapacityConcurrencyTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun fullProtectedIndexRejectsAdmissionWithoutChangingEvidenceOrBytes() {
        val file = File(temp.root, "protected-capacity.tsv")
        val store = TaskCheckpointStore(file)
        store.save("approval", TaskCheckpointStatus.WAITING_APPROVAL, cursor = 2L,
            requestId = "approval-request", toolName = "calendar", detailCode = "owner_review").getOrThrow()
        store.save("interrupted", TaskCheckpointStatus.INTERRUPTED, cursor = 3L,
            requestId = "interrupted-request", detailCode = "interrupted").getOrThrow()
        repeat(254) { index ->
            store.save("unknown-$index", TaskCheckpointStatus.RECOVERY_REQUIRED, cursor = 4L,
                requestId = "request-$index", detailCode = "tool_result_unknown").getOrThrow()
        }
        val before = file.readBytes()
        val originalRows = store.loadAll().associateBy { it.taskId }

        val result = store.saveWithSafeEviction(
            TaskCheckpoint(taskId = "new-run", status = TaskCheckpointStatus.RECOVERY_REQUIRED,
                cursor = 1L, requestId = "new-request", detailCode = "execution_in_progress", updatedAtMs = 10L,
                runId = "new-run-id", ownerEpoch = 1L),
            projectedTerminalRows = emptyList(),
        )

        assertTrue("protected evidence must block rather than be evicted", result.isFailure)
        assertTrue("failed admission must not rewrite the checkpoint file", before.contentEquals(file.readBytes()))
        assertEquals(256, store.loadAll().size)
        assertEquals(originalRows, store.loadAll().associateBy { it.taskId })
        assertEquals(TaskCheckpointStatus.WAITING_APPROVAL, store.load("approval")?.status)
        assertEquals(TaskCheckpointStatus.INTERRUPTED, store.load("interrupted")?.status)
    }

    @Test
    fun concurrentAdmissionsCannotReuseOneProjectedTerminalRowTwice() {
        val file = File(temp.root, "concurrent-capacity.tsv")
        val setup = TaskCheckpointStore(file)
        setup.save("projected-terminal", TaskCheckpointStatus.COMPLETED, cursor = 5L,
            requestId = "finished-request", detailCode = "completed").getOrThrow()
        setup.save("approval", TaskCheckpointStatus.WAITING_APPROVAL, cursor = 2L,
            requestId = "approval-request", toolName = "calendar", detailCode = "owner_review").getOrThrow()
        setup.save("interrupted", TaskCheckpointStatus.INTERRUPTED, cursor = 3L,
            requestId = "interrupted-request", detailCode = "interrupted").getOrThrow()
        repeat(253) { index ->
            setup.save("unknown-$index", TaskCheckpointStatus.RECOVERY_REQUIRED, cursor = 4L,
                requestId = "request-$index", detailCode = "tool_result_unknown").getOrThrow()
        }
        assertEquals(256, setup.loadAll().size)
        val observedProjection = setup.load("projected-terminal")!!

        val ready = CountDownLatch(2)
        val release = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val results = listOf("new-run-a", "new-run-b").mapIndexed { index, taskId ->
                executor.submit<Boolean> {
                    val store = TaskCheckpointStore(file)
                    ready.countDown()
                    check(release.await(5, TimeUnit.SECONDS)) { "concurrent admission gate timed out" }
                    store.saveWithSafeEviction(
                        TaskCheckpoint(taskId = taskId, status = TaskCheckpointStatus.RECOVERY_REQUIRED,
                            cursor = 1L, requestId = "request-$index", detailCode = "execution_in_progress",
                            updatedAtMs = 20L + index, runId = "run-$index", ownerEpoch = 1L),
                        projectedTerminalRows = listOf(observedProjection),
                    ).isSuccess
                }
            }

            assertTrue("both writers should reach the same admission boundary", ready.await(5, TimeUnit.SECONDS))
            release.countDown()
            val successCount = results.count { it.get(10, TimeUnit.SECONDS) }

            assertEquals("a stale projected row can be reclaimed by only one writer", 1, successCount)
            val rows = TaskCheckpointStore(file).loadAll()
            assertEquals(256, rows.size)
            assertEquals(253, rows.count { it.detailCode == "tool_result_unknown" })
            assertEquals(TaskCheckpointStatus.WAITING_APPROVAL, rows.single { it.taskId == "approval" }.status)
            assertEquals(TaskCheckpointStatus.INTERRUPTED, rows.single { it.taskId == "interrupted" }.status)
            assertEquals(1, rows.count { it.taskId == "new-run-a" || it.taskId == "new-run-b" })
            assertFalse(rows.any { it.taskId == "projected-terminal" })
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }
}

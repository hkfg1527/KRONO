package com.example.myapplication.agent.runtime

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TaskCheckpointIdentityMigrationTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun readsVersionsOneThroughThreeWithoutInventingInvocationIdentity() {
        val rows = listOf(
            Triple("task-checkpoint-v1", "legacy-v1", "legacy-request-v1"),
            Triple("task-checkpoint-v2", "legacy-v2", "legacy-request-v2"),
            Triple("task-checkpoint-v3", "legacy-v3", "legacy-request-v3"),
        )
        rows.forEachIndexed { index, (header, taskId, requestId) ->
            val file = File(temp.root, "$taskId.tsv")
            val row = if (header == "task-checkpoint-v1") {
                "$taskId\tRECOVERY_REQUIRED\t9\t$requestId\tcalendar\ttool_result_unknown\t123\n"
            } else {
                "$taskId\tRECOVERY_REQUIRED\t9\t$requestId\tcalendar\ttool_result_unknown\t123\tlegacy-run-$index\t$index\n"
            }
            file.writeText("$header\n$row")

            val checkpoint = TaskCheckpointStore(file).load(taskId)!!

            assertEquals(TaskCheckpointStatus.RECOVERY_REQUIRED, checkpoint.status)
            assertEquals(9L, checkpoint.cursor)
            assertEquals(requestId, checkpoint.requestId)
            assertEquals("calendar", checkpoint.toolName)
            assertEquals("tool_result_unknown", checkpoint.detailCode)
            assertEquals(123L, checkpoint.updatedAtMs)
            if (index == 0) assertNull(checkpoint.runId) else assertEquals("legacy-run-$index", checkpoint.runId)
            assertEquals(index.toLong(), checkpoint.ownerEpoch)
            assertNull(checkpoint.invocationId)
        }
    }

    @Test
    fun safeWriteUpgradesVersionsToVersionFourAndPreservesLegacyFields() {
        val file = File(temp.root, "task-checkpoints-upgrade.tsv")
        file.writeText(
            "task-checkpoint-v1\n" +
                "legacy-task\tCOMPLETED\t11\tlegacy-request\tcalendar\tcompleted\t123\n",
        )
        val store = TaskCheckpointStore(file, clockMs = { 456L })

        assertEquals("legacy-request", store.load("legacy-task")?.requestId)
        store.save(
            TaskCheckpoint(
                taskId = "new-task",
                status = TaskCheckpointStatus.RECOVERY_REQUIRED,
                cursor = 5L,
                requestId = "request-v2",
                toolName = "run_shell",
                detailCode = "execution_in_progress",
                updatedAtMs = 456L,
                runId = "run-v2",
                ownerEpoch = 7L,
                invocationId = "invocation-v4",
            ),
        ).getOrThrow()

        val rows = file.readLines()
        assertEquals("task-checkpoint-v4", rows.first())
        assertTrue(rows.drop(1).all { it.split('\t').size == 10 })

        val reopened = TaskCheckpointStore(file)
        val legacy = reopened.load("legacy-task")!!
        assertEquals(TaskCheckpointStatus.COMPLETED, legacy.status)
        assertEquals(11L, legacy.cursor)
        assertEquals("legacy-request", legacy.requestId)
        assertEquals("calendar", legacy.toolName)
        assertEquals("completed", legacy.detailCode)
        assertEquals(123L, legacy.updatedAtMs)
        assertNull(legacy.runId)
        assertEquals(0L, legacy.ownerEpoch)
        assertNull(legacy.invocationId)

        val current = reopened.load("new-task")!!
        assertEquals("run-v2", current.runId)
        assertEquals("request-v2", current.requestId)
        assertEquals(7L, current.ownerEpoch)
        assertEquals("invocation-v4", current.invocationId)
        val encodedCurrent = rows.drop(1).single { it.startsWith("new-task\t") }.split('\t')
        assertEquals("run-v2", encodedCurrent[7])
        assertEquals("7", encodedCurrent[8])
        assertEquals("invocation-v4", encodedCurrent[9])
    }
}

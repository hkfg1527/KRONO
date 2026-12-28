package com.example.myapplication.agent.runtime

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TaskCheckpointManifestCursorTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun extendedEvidenceWritesV5AndRoundTripsManifestAndSeparateCursors() {
        val file = File(temp.root, "checkpoint.tsv")
        val ref = "a".repeat(64)
        val store = TaskCheckpointStore(file, clockMs = { 100L })

        store.save(
            TaskCheckpoint(
                taskId = "task-a",
                status = TaskCheckpointStatus.RECOVERY_REQUIRED,
                cursor = 4L,
                requestId = "request-a",
                toolName = "fs_write",
                detailCode = "multiple_tool_results_unknown",
                updatedAtMs = 100L,
                runId = "run-a",
                ownerEpoch = 9L,
                manifestRef = ref,
                evidenceCursor = 17L,
                receiptCursor = 23L,
            ),
        ).getOrThrow()

        val rows = file.readLines()
        assertEquals("task-checkpoint-v5", rows.first())
        assertEquals(13, rows.drop(1).single().split('\t').size)

        val restored = TaskCheckpointStore(file).load("task-a")!!
        assertEquals(ref, restored.manifestRef)
        assertEquals(17L, restored.evidenceCursor)
        assertEquals(23L, restored.receiptCursor)
        assertNull(restored.invocationId)
        assertEquals(4L, restored.cursor)
    }

    @Test
    fun v4RowsRemainValidAndDoNotInventExtendedEvidence() {
        val file = File(temp.root, "legacy.tsv")
        file.writeText(
            "task-checkpoint-v4\n" +
                "task-b\tRECOVERY_REQUIRED\t2\trequest-b\tfs_write\ttool_result_unknown\t100\trun-b\t3\tinv-b\n",
        )

        val restored = TaskCheckpointStore(file).load("task-b")!!
        assertEquals("inv-b", restored.invocationId)
        assertNull(restored.manifestRef)
        assertNull(restored.evidenceCursor)
        assertNull(restored.receiptCursor)
        assertTrue(restored.cursor > 0L)
    }
}

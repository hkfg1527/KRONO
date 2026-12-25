package com.example.myapplication.agent.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

import java.io.File

/**
 * A04 contract for the checkpoint-to-journal correlation key.
 *
 * A single user request can contain multiple tool invocations, so requestId is
 * not enough to identify which durable receipt belongs to the checkpoint.
 */
class TaskCheckpointInvocationIdentityRedTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun checkpointModelMustCarryTheDurableInvocationId() {
        val fieldNames = TaskCheckpoint::class.java.declaredFields.map { it.name }.toSet()

        assertTrue(
            "TaskCheckpoint must persist invocationId to correlate a receipt without guessing",
            "invocationId" in fieldNames,
        )
    }

    @Test
    fun checkpointWireFormatMustVersionAndPersistInvocationId() {
        val file = File(temp.root, "invocation-identity-checkpoints.tsv")
        TaskCheckpointStore(file).save(
            TaskCheckpoint(
                taskId = "session-1",
                status = TaskCheckpointStatus.RECOVERY_REQUIRED,
                cursor = 7L,
                requestId = "request-1",
                toolName = "fs.write",
                detailCode = "tool_result_unknown",
                updatedAtMs = 1L,
                runId = "run-1",
                ownerEpoch = 2L,
                invocationId = "invocation-1",
            ),
        ).getOrThrow()

        val lines = file.readLines().filter(String::isNotEmpty)
        assertEquals("task-checkpoint-v4", lines.first())
        assertEquals(
            "v4 checkpoint rows must include invocationId alongside requestId",
            10,
            lines[1].split('\t').size,
        )
        assertEquals("invocation-1", lines[1].split('\t')[9])
        assertEquals("invocation-1", TaskCheckpointStore(file).load("session-1")?.invocationId)
    }
}

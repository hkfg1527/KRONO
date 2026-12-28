package com.example.myapplication.agent.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HarnessReceiptOutcomeContractTest {
    @Test
    fun toolResultCarriesOnlyBoundedOutcomeAndOpaqueInvocationId() {
        val log = HarnessEventLog(clockMs = { 17L })
        val invocationId = "a1b2c3d4-e5f6-4789-8123-abcdef012345"
        val requested = log.append(
            taskId = "task-1",
            kind = HarnessEventKind.TOOL_REQUESTED,
            detailCode = "fs_write",
            invocationId = invocationId,
        )
        val result = log.append(
            taskId = "task-1",
            kind = HarnessEventKind.TOOL_RESULT_RECORDED,
            detailCode = "fs_write",
            invocationId = invocationId,
            toolOutcome = HarnessToolOutcome.FAILED,
        )

        assertEquals(invocationId, requested.invocationId)
        assertEquals(invocationId, result.invocationId)
        assertEquals(HarnessToolOutcome.FAILED, result.toolOutcome)
        assertEquals("fs_write", result.detailCode)
        assertFalse(result.toString().contains("arguments"))
        assertFalse(result.toString().contains("output"))
    }

    @Test
    fun toolOutcomeTaxonomyCoversSuccessFailureRefusalUnknownAndNotRun() {
        assertEquals(
            setOf("REPORTED_OK", "FAILED", "DECLINED", "UNKNOWN", "NOT_RUN"),
            HarnessToolOutcome.entries.map { it.name }.toSet(),
        )
    }

    @Test
    fun invocationIdsAreBoundedAndOutcomesAreToolResultOnly() {
        val log = HarnessEventLog()

        assertTrue(runCatching {
            log.append(
                taskId = "task-1",
                kind = HarnessEventKind.TOOL_REQUESTED,
                invocationId = "private invocation id with spaces",
            )
        }.isFailure)
        assertTrue(runCatching {
            log.append(
                taskId = "task-1",
                kind = HarnessEventKind.TASK_STOPPED,
                toolOutcome = HarnessToolOutcome.REPORTED_OK,
            )
        }.isFailure)
    }
}

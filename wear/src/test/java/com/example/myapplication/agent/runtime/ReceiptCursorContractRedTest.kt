package com.example.myapplication.agent.runtime

import com.example.myapplication.agent.ToolInvocationIntent
import com.example.myapplication.agent.ToolInvocationOutcome
import com.example.myapplication.agent.ToolInvocationReceipt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * A04 regression contract for separating the legacy checkpoint ordering hint from
 * the durable tool-receipt cursor. The explicit checkpoint receipt cursor is now
 * required before a terminal decision can be published.
 */
class ReceiptCursorContractRedTest {
    private val intent = ToolInvocationIntent(
        runId = "run-1",
        requestId = "request-1",
        ownerEpoch = 4L,
        invocationId = "invocation-1",
        toolName = "fs.write",
        argumentDigest = "a".repeat(64),
    )

    private fun receipt(outcome: ToolInvocationOutcome) = ToolInvocationReceipt(
        intent = intent,
        outcome = outcome,
        receiptDigest = "b".repeat(64),
    )

    private fun input(
        receipt: ToolInvocationReceipt? = null,
        receiptCursor: Long? = null,
        checkpointCursor: Long? = null,
        checkpointReceiptCursor: Long? = null,
        dispatchMayHaveStarted: Boolean = true,
        sessionProjectionCommitted: Boolean = false,
        projectedInvocationId: String? = null,
    ) = ReceiptCheckpointReconciliationInput(
        expectedTaskId = "session-1",
        expectedRunId = "run-1",
        expectedRequestId = "request-1",
        expectedOwnerEpoch = 4L,
        intent = intent,
        receipt = receipt,
        dispatchMayHaveStarted = dispatchMayHaveStarted,
        receiptCursor = receiptCursor,
        checkpointReceiptCursor = checkpointReceiptCursor,
        // This is the legacy completion/terminal ordering hint. It must not
        // stand in for a missing TaskCheckpoint.receiptCursor.
        checkpointCursor = checkpointCursor,
        checkpointTaskId = "session-1",
        checkpointRunId = "run-1",
        checkpointRequestId = "request-1",
        checkpointOwnerEpoch = 4L,
        sessionProjectionCommitted = sessionProjectionCommitted,
        projectedTaskId = if (sessionProjectionCommitted) "session-1" else null,
        projectedInvocationId = projectedInvocationId,
    )

    @Test
    fun legacyCheckpointOrderingHintCannotCoverReceiptCursor() {
        val result = ReceiptCheckpointReconciler.reconcile(input(
            receipt = receipt(ToolInvocationOutcome.REPORTED_OK),
            receiptCursor = 7L,
            checkpointCursor = 999L,
            sessionProjectionCommitted = true,
            projectedInvocationId = intent.invocationId,
        ))

        assertEquals(ReceiptCheckpointDecision.NEEDS_RECONCILIATION, result.decision)
        assertFalse(result.safeToStartFreshInvocation)
    }

    @Test
    fun legacyCheckpointWithoutReceiptStaysUnknown() {
        val result = ReceiptCheckpointReconciler.reconcile(input(
            checkpointCursor = 999L,
            dispatchMayHaveStarted = true,
        ))

        assertEquals(ReceiptCheckpointDecision.UNKNOWN, result.decision)
        assertFalse(result.safeToStartFreshInvocation)
    }

    @Test
    fun exactReceiptCursorStillResolvesTerminalReceipt() {
        val result = ReceiptCheckpointReconciler.reconcile(input(
            receipt = receipt(ToolInvocationOutcome.REPORTED_OK),
            receiptCursor = 7L,
            checkpointReceiptCursor = 7L,
            checkpointCursor = 7L,
            sessionProjectionCommitted = true,
            projectedInvocationId = intent.invocationId,
        ))

        assertEquals(ReceiptCheckpointDecision.TERMINAL, result.decision)
        assertFalse(result.safeToStartFreshInvocation)
    }
}

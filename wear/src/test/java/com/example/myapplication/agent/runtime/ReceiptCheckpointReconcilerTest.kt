package com.example.myapplication.agent.runtime

import com.example.myapplication.agent.ToolInvocationIntent
import com.example.myapplication.agent.ToolInvocationOutcome
import com.example.myapplication.agent.ToolInvocationReceipt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiptCheckpointReconcilerTest {
    private val intent = ToolInvocationIntent(
        runId = "run-1",
        requestId = "request-1",
        ownerEpoch = 4L,
        invocationId = "invocation-1",
        toolName = "fs.write",
        argumentDigest = "a".repeat(64),
    )

    private fun input(
        intent: ToolInvocationIntent? = this.intent,
        receipt: ToolInvocationReceipt? = null,
        dispatchMayHaveStarted: Boolean = true,
        receiptCursor: Long? = 12L,
        checkpointCursor: Long? = 12L,
        checkpointReceiptCursor: Long? = checkpointCursor,
        checkpointTaskId: String? = "session-1",
        checkpointRunId: String? = "run-1",
        checkpointRequestId: String? = "request-1",
        checkpointOwnerEpoch: Long? = 4L,
        sessionProjectionCommitted: Boolean = false,
        projectedTaskId: String? = null,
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
        checkpointCursor = checkpointCursor,
        checkpointTaskId = checkpointTaskId,
        checkpointRunId = checkpointRunId,
        checkpointRequestId = checkpointRequestId,
        checkpointOwnerEpoch = checkpointOwnerEpoch,
        sessionProjectionCommitted = sessionProjectionCommitted,
        projectedTaskId = projectedTaskId ?: if (sessionProjectionCommitted) "session-1" else null,
        projectedInvocationId = projectedInvocationId,
    )

    private fun receipt(outcome: ToolInvocationOutcome) = ToolInvocationReceipt(
        intent = intent,
        outcome = outcome,
        receiptDigest = "b".repeat(64),
    )

    @Test
    fun durableIntentWithoutReceiptIsUnknownAndNeverReplayable() {
        val result = ReceiptCheckpointReconciler.reconcile(input())

        assertEquals(ReceiptCheckpointDecision.UNKNOWN, result.decision)
        assertFalse(result.safeToStartFreshInvocation)
        assertFalse(result.safeToReplaySameInvocation)
        assertEquals(12L, result.checkpointCursor)
    }

    @Test
    fun durableIntentBeforeDispatchWithoutReceiptStillCannotBeRetried() {
        val result = ReceiptCheckpointReconciler.reconcile(input(dispatchMayHaveStarted = false))

        assertEquals(ReceiptCheckpointDecision.UNKNOWN, result.decision)
        assertFalse(result.safeToStartFreshInvocation)
        assertFalse(result.safeToReplaySameInvocation)
    }

    @Test
    fun durableReceiptWithoutMatchingSessionProjectionNeedsReconciliation() {
        val result = ReceiptCheckpointReconciler.reconcile(input(receipt = receipt(ToolInvocationOutcome.REPORTED_OK)))

        assertEquals(ReceiptCheckpointDecision.NEEDS_RECONCILIATION, result.decision)
        assertFalse(result.safeToStartFreshInvocation)
        assertFalse(result.safeToReplaySameInvocation)
        assertEquals(ToolInvocationOutcome.REPORTED_OK, result.receiptOutcome)
    }

    @Test
    fun matchingCommittedProjectionMakesReceiptTerminalWithoutReplay() {
        val result = ReceiptCheckpointReconciler.reconcile(input(
            receipt = receipt(ToolInvocationOutcome.REPORTED_OK),
            sessionProjectionCommitted = true,
            projectedInvocationId = intent.invocationId,
        ))

        assertEquals(ReceiptCheckpointDecision.TERMINAL, result.decision)
        assertFalse(result.safeToStartFreshInvocation)
        assertFalse(result.safeToReplaySameInvocation)
    }

    @Test
    fun confirmedNotRunWithoutIntentCanStartOnlyAsANewInvocation() {
        val result = ReceiptCheckpointReconciler.reconcile(input(
            intent = null,
            dispatchMayHaveStarted = false,
            receiptCursor = null,
            checkpointCursor = null,
            checkpointTaskId = null,
            checkpointRunId = null,
            checkpointRequestId = null,
            checkpointOwnerEpoch = null,
        ))

        assertEquals(ReceiptCheckpointDecision.NOT_RUN, result.decision)
        assertTrue(result.safeToStartFreshInvocation)
        assertFalse(result.safeToReplaySameInvocation)
    }

    @Test
    fun absentIntentAfterPossibleDispatchIsUnknownNotReplayable() {
        val result = ReceiptCheckpointReconciler.reconcile(input(
            intent = null,
            dispatchMayHaveStarted = true,
            receiptCursor = null,
            checkpointCursor = null,
            checkpointTaskId = null,
            checkpointRunId = null,
            checkpointRequestId = null,
            checkpointOwnerEpoch = null,
        ))

        assertEquals(ReceiptCheckpointDecision.UNKNOWN, result.decision)
        assertFalse(result.safeToStartFreshInvocation)
    }

    @Test
    fun unknownReceiptStaysUnknownEvenWhenSessionProjectionClaimsCommit() {
        val result = ReceiptCheckpointReconciler.reconcile(input(
            receipt = receipt(ToolInvocationOutcome.UNKNOWN),
            sessionProjectionCommitted = true,
            projectedInvocationId = intent.invocationId,
        ))

        assertEquals(ReceiptCheckpointDecision.UNKNOWN, result.decision)
        assertFalse(result.safeToStartFreshInvocation)
        assertFalse(result.safeToReplaySameInvocation)
    }

    @Test
    fun crossRunOrOwnerCheckpointCannotResolveThisReceipt() {
        val wrongRun = ReceiptCheckpointReconciler.reconcile(input(
            receipt = receipt(ToolInvocationOutcome.REPORTED_OK),
            sessionProjectionCommitted = true,
            projectedInvocationId = intent.invocationId,
            checkpointRunId = "run-old",
        ))
        val wrongOwner = ReceiptCheckpointReconciler.reconcile(input(
            receipt = receipt(ToolInvocationOutcome.REPORTED_OK),
            sessionProjectionCommitted = true,
            projectedInvocationId = intent.invocationId,
            checkpointOwnerEpoch = 3L,
        ))
        val wrongRequest = ReceiptCheckpointReconciler.reconcile(input(
            receipt = receipt(ToolInvocationOutcome.REPORTED_OK),
            sessionProjectionCommitted = true,
            projectedInvocationId = intent.invocationId,
            checkpointRequestId = "request-old",
        ))
        val wrongTask = ReceiptCheckpointReconciler.reconcile(input(
            receipt = receipt(ToolInvocationOutcome.REPORTED_OK),
            sessionProjectionCommitted = true,
            projectedInvocationId = intent.invocationId,
            checkpointTaskId = "session-other",
        ))

        assertEquals(ReceiptCheckpointDecision.NEEDS_RECONCILIATION, wrongRun.decision)
        assertEquals(ReceiptCheckpointDecision.NEEDS_RECONCILIATION, wrongOwner.decision)
        assertEquals(ReceiptCheckpointDecision.NEEDS_RECONCILIATION, wrongRequest.decision)
        assertEquals(ReceiptCheckpointDecision.NEEDS_RECONCILIATION, wrongTask.decision)
        assertFalse(wrongRun.safeToStartFreshInvocation)
        assertFalse(wrongOwner.safeToStartFreshInvocation)
        assertFalse(wrongRequest.safeToStartFreshInvocation)
        assertFalse(wrongTask.safeToStartFreshInvocation)
    }

    @Test
    fun intentWithDifferentRequestOrOwnerCannotResolveReceipt() {
        val wrongRequest = ReceiptCheckpointReconciler.reconcile(input(
            intent = intent.copy(requestId = "request-other"),
        ))
        val wrongOwner = ReceiptCheckpointReconciler.reconcile(input(
            intent = intent.copy(ownerEpoch = 3L),
        ))

        assertEquals(ReceiptCheckpointDecision.NEEDS_RECONCILIATION, wrongRequest.decision)
        assertEquals(ReceiptCheckpointDecision.NEEDS_RECONCILIATION, wrongOwner.decision)
        assertFalse(wrongRequest.safeToStartFreshInvocation)
        assertFalse(wrongOwner.safeToReplaySameInvocation)
    }

    @Test
    fun projectionForAnotherInvocationCannotResolveThisReceipt() {
        val result = ReceiptCheckpointReconciler.reconcile(input(
            receipt = receipt(ToolInvocationOutcome.REPORTED_OK),
            sessionProjectionCommitted = true,
            projectedInvocationId = "invocation-other",
        ))

        assertEquals(ReceiptCheckpointDecision.NEEDS_RECONCILIATION, result.decision)
        assertFalse(result.safeToStartFreshInvocation)
        assertFalse(result.safeToReplaySameInvocation)
    }

    @Test
    fun projectionForAnotherTaskCannotResolveThisReceipt() {
        val result = ReceiptCheckpointReconciler.reconcile(input(
            receipt = receipt(ToolInvocationOutcome.REPORTED_OK),
            sessionProjectionCommitted = true,
            projectedTaskId = "session-other",
            projectedInvocationId = intent.invocationId,
        ))

        assertEquals(ReceiptCheckpointDecision.NEEDS_RECONCILIATION, result.decision)
        assertFalse(result.safeToStartFreshInvocation)
    }

    @Test
    fun receiptWithAnotherRequestOrMalformedDigestNeedsReconciliation() {
        val wrongRequestReceipt = receipt(ToolInvocationOutcome.REPORTED_OK).copy(
            intent = intent.copy(requestId = "request-other"),
        )
        val malformedDigestReceipt = receipt(ToolInvocationOutcome.REPORTED_OK).copy(receiptDigest = "not-a-digest")
        val wrongRequest = ReceiptCheckpointReconciler.reconcile(input(
            receipt = wrongRequestReceipt,
            sessionProjectionCommitted = true,
            projectedInvocationId = intent.invocationId,
        ))
        val malformedDigest = ReceiptCheckpointReconciler.reconcile(input(
            receipt = malformedDigestReceipt,
            sessionProjectionCommitted = true,
            projectedInvocationId = intent.invocationId,
        ))

        assertEquals(ReceiptCheckpointDecision.NEEDS_RECONCILIATION, wrongRequest.decision)
        assertEquals(ReceiptCheckpointDecision.NEEDS_RECONCILIATION, malformedDigest.decision)
        assertFalse(wrongRequest.safeToStartFreshInvocation)
        assertFalse(malformedDigest.safeToReplaySameInvocation)
    }

    @Test
    fun malformedIntentDigestOrNegativeCursorNeedsReconciliation() {
        val malformedIntent = ReceiptCheckpointReconciler.reconcile(input(
            intent = intent.copy(argumentDigest = "bad"),
        ))
        val negativeCursor = ReceiptCheckpointReconciler.reconcile(input(
            receipt = receipt(ToolInvocationOutcome.REPORTED_OK),
            receiptCursor = 11L,
            checkpointCursor = -1L,
            sessionProjectionCommitted = true,
            projectedInvocationId = intent.invocationId,
        ))

        assertEquals(ReceiptCheckpointDecision.NEEDS_RECONCILIATION, malformedIntent.decision)
        assertEquals(ReceiptCheckpointDecision.NEEDS_RECONCILIATION, negativeCursor.decision)
        assertFalse(malformedIntent.safeToStartFreshInvocation)
        assertFalse(negativeCursor.safeToReplaySameInvocation)
    }

    @Test
    fun checkpointCursorBeforeReceiptCannotClaimProjectionIsCommitted() {
        val result = ReceiptCheckpointReconciler.reconcile(input(
            receipt = receipt(ToolInvocationOutcome.REPORTED_OK),
            receiptCursor = 13L,
            checkpointCursor = 12L,
            sessionProjectionCommitted = true,
            projectedInvocationId = intent.invocationId,
        ))

        assertEquals(ReceiptCheckpointDecision.NEEDS_RECONCILIATION, result.decision)
        assertFalse(result.safeToStartFreshInvocation)
    }

    @Test
    fun aRecordedNotRunReceiptIsTerminalEvidenceButDoesNotReplayItsInvocation() {
        val result = ReceiptCheckpointReconciler.reconcile(input(
            receipt = receipt(ToolInvocationOutcome.NOT_RUN),
            sessionProjectionCommitted = true,
            projectedInvocationId = intent.invocationId,
        ))

        assertEquals(ReceiptCheckpointDecision.NOT_RUN, result.decision)
        assertTrue(result.safeToStartFreshInvocation)
        assertFalse(result.safeToReplaySameInvocation)
    }

    @Test
    fun durableNotRunReceiptStillNeedsProjectionBeforeFreshInvocation() {
        val result = ReceiptCheckpointReconciler.reconcile(input(receipt = receipt(ToolInvocationOutcome.NOT_RUN)))

        assertEquals(ReceiptCheckpointDecision.NEEDS_RECONCILIATION, result.decision)
        assertFalse(result.safeToStartFreshInvocation)
    }

    @Test
    fun everyPotentiallyEffectfulTerminalOutcomeIsNeverReplayable() {
        val effectfulOutcomes = listOf(
            ToolInvocationOutcome.REPORTED_OK,
            ToolInvocationOutcome.FAILED,
            ToolInvocationOutcome.DECLINED,
            ToolInvocationOutcome.NEEDS_USER_CONFIRMATION,
        )
        effectfulOutcomes.forEach { outcome ->
            val result = ReceiptCheckpointReconciler.reconcile(input(
                receipt = receipt(outcome),
                sessionProjectionCommitted = true,
                projectedInvocationId = intent.invocationId,
            ))
            assertEquals(outcome.name, ReceiptCheckpointDecision.TERMINAL, result.decision)
            assertFalse(outcome.name, result.safeToStartFreshInvocation)
            assertFalse(outcome.name, result.safeToReplaySameInvocation)
        }
    }
}

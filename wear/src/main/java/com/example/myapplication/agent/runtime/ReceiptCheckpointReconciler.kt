package com.example.myapplication.agent.runtime

import com.example.myapplication.agent.ToolInvocationIntent
import com.example.myapplication.agent.ToolInvocationOutcome
import com.example.myapplication.agent.ToolInvocationReceipt

/** Conservative recovery result for one run-scoped tool invocation. */
enum class ReceiptCheckpointDecision {
    UNKNOWN,
    NOT_RUN,
    TERMINAL,
    NEEDS_RECONCILIATION,
}

/**
 * Evidence gathered by the future runtime/session reconciliation adapter.
 * A projection is considered committed only when it names this exact invocation.
 */
data class ReceiptCheckpointReconciliationInput(
    val expectedTaskId: String,
    val expectedRunId: String,
    val expectedRequestId: String,
    val expectedOwnerEpoch: Long,
    val intent: ToolInvocationIntent?,
    val receipt: ToolInvocationReceipt?,
    val dispatchMayHaveStarted: Boolean,
    /** Durable event cursor attached to this invocation receipt, if one exists. */
    val receiptCursor: Long?,
    /** Explicit checkpoint field that records coverage of [receiptCursor]. */
    val checkpointReceiptCursor: Long? = null,
    val checkpointCursor: Long?,
    val checkpointTaskId: String?,
    val checkpointRunId: String?,
    val checkpointRequestId: String?,
    val checkpointOwnerEpoch: Long?,
    val sessionProjectionCommitted: Boolean,
    val projectedTaskId: String?,
    val projectedInvocationId: String?,
)

/**
 * `TERMINAL` describes a terminal tool receipt, not verified task completion.
 * `safeToStartFreshInvocation` never means replaying the same invocation ID.
 * It is true only when evidence proves that no side effect was dispatched, or an
 * explicit durable NOT_RUN receipt exists. An intent without a receipt is UNKNOWN.
 */
data class ReceiptCheckpointReconciliation(
    val decision: ReceiptCheckpointDecision,
    val checkpointCursor: Long?,
    val receiptOutcome: ToolInvocationOutcome?,
    val reasonCode: String,
    val safeToStartFreshInvocation: Boolean,
    val safeToReplaySameInvocation: Boolean = false,
)

/**
 * Pure contract for reconciling durable tool evidence with checkpoint/session projections.
 * The current journal exposes lookup by run/invocation, but Runtime recovery does not yet
 * enumerate that ledger or prove the projection tuple; wire this after those APIs exist.
 */
object ReceiptCheckpointReconciler {
    fun reconcile(input: ReceiptCheckpointReconciliationInput): ReceiptCheckpointReconciliation {
        fun needsReconciliation(reason: String, outcome: ToolInvocationOutcome? = input.receipt?.outcome) =
            ReceiptCheckpointReconciliation(
                decision = ReceiptCheckpointDecision.NEEDS_RECONCILIATION,
                checkpointCursor = input.checkpointCursor,
                receiptOutcome = outcome,
                reasonCode = reason,
                safeToStartFreshInvocation = false,
            )

        if (!IDENTIFIER.matches(input.expectedTaskId) || !IDENTIFIER.matches(input.expectedRunId) ||
            !IDENTIFIER.matches(input.expectedRequestId) ||
            input.expectedRunId == input.expectedRequestId || input.expectedOwnerEpoch < 0L ||
            input.checkpointCursor?.let { it < 0L } == true ||
            input.receiptCursor?.let { it < 0L } == true ||
            input.checkpointReceiptCursor?.let { it < 0L } == true
        ) return needsReconciliation("invalid_expected_identity_or_cursor")

        val hasCheckpointIdentity = input.checkpointTaskId != null || input.checkpointRunId != null || input.checkpointRequestId != null ||
            input.checkpointOwnerEpoch != null
        if (hasCheckpointIdentity && (
                input.checkpointTaskId != input.expectedTaskId || input.checkpointRunId != input.expectedRunId ||
                    input.checkpointRequestId != input.expectedRequestId ||
                    input.checkpointOwnerEpoch != input.expectedOwnerEpoch
                )
        ) return needsReconciliation("checkpoint_owner_or_request_mismatch")

        val intent = input.intent
        if (intent == null) {
            if (input.receipt != null) return needsReconciliation("receipt_without_intent")
            if (input.sessionProjectionCommitted || input.projectedTaskId != null ||
                input.projectedInvocationId != null || input.receiptCursor != null
            ) {
                return needsReconciliation("projection_without_durable_intent")
            }
            return if (input.dispatchMayHaveStarted) {
                ReceiptCheckpointReconciliation(
                    decision = ReceiptCheckpointDecision.UNKNOWN,
                    checkpointCursor = input.checkpointCursor,
                    receiptOutcome = null,
                    reasonCode = "dispatch_may_have_started_without_intent",
                    safeToStartFreshInvocation = false,
                )
            } else {
                ReceiptCheckpointReconciliation(
                    decision = ReceiptCheckpointDecision.NOT_RUN,
                    checkpointCursor = input.checkpointCursor,
                    receiptOutcome = null,
                    reasonCode = "no_intent_and_no_dispatch",
                    safeToStartFreshInvocation = true,
                )
            }
        }

        if (!validIntent(intent) || intent.runId != input.expectedRunId ||
            intent.requestId != input.expectedRequestId || intent.ownerEpoch != input.expectedOwnerEpoch
        ) return needsReconciliation("intent_owner_or_request_mismatch")

        val receipt = input.receipt
        if (receipt == null) {
            return ReceiptCheckpointReconciliation(
                decision = ReceiptCheckpointDecision.UNKNOWN,
                checkpointCursor = input.checkpointCursor,
                receiptOutcome = null,
                reasonCode = "durable_intent_without_terminal_receipt",
                safeToStartFreshInvocation = false,
            )
        }
        if (receipt.intent != intent || !RECEIPT_DIGEST.matches(receipt.receiptDigest)) {
            return needsReconciliation("receipt_intent_or_digest_mismatch")
        }

        if (receipt.outcome == ToolInvocationOutcome.UNKNOWN) {
            return ReceiptCheckpointReconciliation(
                decision = ReceiptCheckpointDecision.UNKNOWN,
                checkpointCursor = input.checkpointCursor,
                receiptOutcome = receipt.outcome,
                reasonCode = "durable_unknown_receipt",
                safeToStartFreshInvocation = false,
            )
        }

        val projectionMatches = hasCheckpointIdentity && input.sessionProjectionCommitted &&
            input.projectedTaskId == input.expectedTaskId &&
            input.projectedInvocationId == intent.invocationId
        if (!projectionMatches) return needsReconciliation("receipt_not_committed_to_session_projection", receipt.outcome)
        val receiptCursor = input.receiptCursor
        val checkpointCursor = input.checkpointCursor
        val checkpointReceiptCursor = input.checkpointReceiptCursor
        if (receiptCursor == null || checkpointReceiptCursor == null || checkpointReceiptCursor < receiptCursor) {
            return needsReconciliation("checkpoint_cursor_does_not_cover_receipt", receipt.outcome)
        }

        return if (receipt.outcome == ToolInvocationOutcome.NOT_RUN) {
            ReceiptCheckpointReconciliation(
                decision = ReceiptCheckpointDecision.NOT_RUN,
                checkpointCursor = input.checkpointCursor,
                receiptOutcome = receipt.outcome,
                reasonCode = "durable_not_run_receipt",
                safeToStartFreshInvocation = true,
            )
        } else {
            ReceiptCheckpointReconciliation(
                decision = ReceiptCheckpointDecision.TERMINAL,
                checkpointCursor = input.checkpointCursor,
                receiptOutcome = receipt.outcome,
                reasonCode = "durable_terminal_receipt_projected",
                safeToStartFreshInvocation = false,
            )
        }
    }

    private fun validIntent(intent: ToolInvocationIntent): Boolean =
        IDENTIFIER.matches(intent.runId) && IDENTIFIER.matches(intent.requestId) &&
            IDENTIFIER.matches(intent.invocationId) && intent.runId != intent.requestId &&
            TOOL_NAME.matches(intent.toolName) && RECEIPT_DIGEST.matches(intent.argumentDigest) &&
            intent.ownerEpoch >= 0L && (intent.approvalRef == null || IDENTIFIER.matches(intent.approvalRef))

    private val IDENTIFIER = Regex("^[A-Za-z0-9_.:-]{1,128}$")
    private val TOOL_NAME = Regex("^[A-Za-z][A-Za-z0-9_.:-]{0,127}$")
    private val RECEIPT_DIGEST = Regex("^[a-f0-9]{64}$")
}

package com.example.myapplication.agent.runtime

/**
 * Narrow metadata emitted by the Dispatcher when a durable tool invocation changes
 * lifecycle state. It deliberately contains no arguments, output, prompts or
 * model supplied tool-call IDs.
 */
data class InvocationObservation(
    val runId: String,
    val requestId: String,
    val ownerEpoch: Long,
    val invocationId: String,
    val toolName: String,
    val phase: Phase,
    val outcome: HarnessToolOutcome? = null,
    /** Cursor from PersistentHarnessEventStore; distinct from HarnessEvent.sequence. */
    val harnessStoreCursor: Long? = null,
    /** Cursor from ToolInvocationJournal; null until a durable terminal receipt exists. */
    val receiptCursor: Long? = null,
) {
    enum class Phase { REQUESTED, RESULT_RECORDED }
}

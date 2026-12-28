package com.example.myapplication.presentation.ui.settings

import com.example.myapplication.agent.runtime.AgentRuntimeSnapshot
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.ToolResult
import com.example.myapplication.agent.ToolTurnReceipts
import com.example.myapplication.agent.runtime.TaskRuntimeState

/** Runtime phase that can be shown without claiming an event timeline exists. */
internal enum class LocalTaskLoopPhase {
    IDLE,
    RUNNING,
    MODEL_THINKING,
    TOOL_EXECUTING,
    WAITING_APPROVAL,
    COMPLETED,
    FAILED,
    CANCELLED,
    INTERRUPTED,
}

/** Conservative classification of results visible in the current runtime snapshot. */
internal enum class LocalTaskEvidence {
    NONE,
    REPORTED_OK,
    FAILED,
    DECLINED,
    NOT_RUN,
    UNKNOWN,
}

/**
 * A bounded, read-only projection for the local task details page.
 *
 * The runtime snapshot does not carry the durable checkpoint identity tuple or a verifier
 * cursor. Consequently this model deliberately has no retry/replay or approve action and
 * never reports durable verification. It is a view of the current owner snapshot only.
 */
internal data class LocalTaskDetailsProjection(
    val status: TaskStatus,
    val loopPhase: LocalTaskLoopPhase,
    val evidence: LocalTaskEvidence,
    val completedToolCount: Int,
    val activeToolCount: Int,
    val unconfirmedCount: Int,
    val unconfirmedCountKnown: Boolean,
    val isCurrentSession: Boolean,
    val projectionLimited: Boolean,
    val historyReadOnly: Boolean,
    val historyRecoveryActive: Boolean,
    val hasPendingApproval: Boolean,
    val showStopAction: Boolean,
    val durableEvidenceExposed: Boolean,
    val evidenceIsCurrentHistoryOnly: Boolean,
    val modelAttempts: com.example.myapplication.agent.ModelAttemptReceipt?,
)

internal fun projectLocalTaskDetails(
    snapshot: AgentRuntimeSnapshot,
    sessionId: String,
    unconfirmedCount: Int? = null,
): LocalTaskDetailsProjection {
    val session = snapshot.sessions.firstOrNull { it.id == sessionId }
    val isCurrent = session != null && snapshot.activeSessionId == sessionId
    val task = snapshot.tasks[sessionId].takeIf { isCurrent }
    val safeUnconfirmed = (unconfirmedCount ?: 0).coerceAtLeast(0)
    val unconfirmedKnown = isCurrent && unconfirmedCount != null
    val results = task?.agentState?.completedToolResults.orEmpty()
    val outcomes = if (results.isEmpty()) emptyList() else {
        val receipts = ToolTurnReceipts()
        results.map { receipts.receipt(it) }
    }
    val evidence = when {
        !isCurrent -> LocalTaskEvidence.NONE
        outcomes.any { it == ToolTurnReceipts.Outcome.UNKNOWN } || safeUnconfirmed > 0 -> LocalTaskEvidence.UNKNOWN
        outcomes.any { it == ToolTurnReceipts.Outcome.FAILED } -> LocalTaskEvidence.FAILED
        outcomes.any { it == ToolTurnReceipts.Outcome.DECLINED } -> LocalTaskEvidence.DECLINED
        outcomes.any { it == ToolTurnReceipts.Outcome.NOT_RUN } -> LocalTaskEvidence.NOT_RUN
        outcomes.isNotEmpty() -> LocalTaskEvidence.REPORTED_OK
        else -> LocalTaskEvidence.NONE
    }
    val status = displayStatus(session?.taskStatus ?: TaskStatus.IDLE, task)
    val phase = displayPhase(status, task)
    val activeToolCount = if (isCurrent) {
        val declared = task?.agentState?.activeToolCalls.orEmpty().size
        if (task?.isExecuting != true) 0
        else if (task.agentState.isExecutingTool) maxOf(1, declared) else declared
    } else {
        0
    }
    return LocalTaskDetailsProjection(
        status = status,
        loopPhase = phase,
        evidence = evidence,
        completedToolCount = if (isCurrent) results.size else 0,
        activeToolCount = activeToolCount,
        unconfirmedCount = if (isCurrent) safeUnconfirmed else 0,
        unconfirmedCountKnown = unconfirmedKnown,
        isCurrentSession = isCurrent,
        projectionLimited = snapshot.projectionLimited,
        historyReadOnly = snapshot.historyReadOnly,
        historyRecoveryActive = snapshot.historyRecoveryActive,
        hasPendingApproval = isCurrent && task?.pendingApproval != null,
        showStopAction = isCurrent && task?.isExecuting == true,
        // Current RuntimeSnapshot does not expose durable receipt identity to this page.
        durableEvidenceExposed = false,
        evidenceIsCurrentHistoryOnly = isCurrent && safeUnconfirmed > 0 && results.isEmpty(),
        modelAttempts = if (isCurrent) task?.agentState?.modelAttempts else null,
    )
}

private fun displayStatus(sessionStatus: TaskStatus, task: TaskRuntimeState?): TaskStatus = when {
    task?.pendingApproval != null -> TaskStatus.WAITING_APPROVAL
    task?.isExecuting == true -> TaskStatus.RUNNING
    task?.isTaskCompleted == true -> TaskStatus.COMPLETED
    task?.lastTerminalStatus != null -> task.lastTerminalStatus
    else -> sessionStatus
}

private fun displayPhase(status: TaskStatus, task: TaskRuntimeState?): LocalTaskLoopPhase = when {
    task?.pendingApproval != null -> LocalTaskLoopPhase.WAITING_APPROVAL
    task?.isExecuting == true && (task.agentState.isExecutingTool || task.agentState.activeToolCalls.isNotEmpty()) ->
        LocalTaskLoopPhase.TOOL_EXECUTING
    task?.isExecuting == true && (task.isThinkingActive || task.agentState.isThinking) ->
        LocalTaskLoopPhase.MODEL_THINKING
    task?.isExecuting == true -> LocalTaskLoopPhase.RUNNING
    status == TaskStatus.COMPLETED -> LocalTaskLoopPhase.COMPLETED
    status == TaskStatus.FAILED -> LocalTaskLoopPhase.FAILED
    status == TaskStatus.CANCELLED -> LocalTaskLoopPhase.CANCELLED
    status == TaskStatus.INTERRUPTED -> LocalTaskLoopPhase.INTERRUPTED
    else -> LocalTaskLoopPhase.IDLE
}

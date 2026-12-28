package com.example.myapplication.presentation.ui.settings

import com.example.myapplication.agent.AgentExecutionState
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.ToolResult
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.agent.runtime.AgentRuntimeSnapshot
import com.example.myapplication.agent.runtime.RuntimePendingApproval
import com.example.myapplication.agent.runtime.TaskRuntimeState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalTaskDetailsProjectionTest {
    private fun snapshot(
        session: ChatSession,
        task: TaskRuntimeState? = null,
        activeSessionId: String = session.id,
        projectionLimited: Boolean = false,
        historyReadOnly: Boolean = false,
        historyRecoveryActive: Boolean = false,
    ) = AgentRuntimeSnapshot(
        sessions = listOf(session),
        activeSessionId = activeSessionId,
        tasks = task?.let { mapOf(session.id to it) } ?: emptyMap(),
        projectionLimited = projectionLimited,
        historyReadOnly = historyReadOnly,
        historyRecoveryActive = historyRecoveryActive,
    )

    private fun task(
        sessionId: String,
        status: TaskStatus = TaskStatus.IDLE,
        isExecuting: Boolean = false,
        isThinkingActive: Boolean = false,
        isExecutingTool: Boolean = false,
        activeTools: Int = 0,
        results: List<ToolResult> = emptyList(),
        pendingApproval: RuntimePendingApproval? = null,
    ) = TaskRuntimeState(
        sessionId = sessionId,
        agentState = AgentExecutionState(
            prompt = "task",
            activeToolCalls = List(activeTools) { com.example.myapplication.agent.ToolCall("call-$it", "tool", "{}") },
            completedToolResults = results,
            isThinking = isThinkingActive,
            isExecutingTool = isExecutingTool,
        ),
        isExecuting = isExecuting,
        isThinkingActive = isThinkingActive,
        isTaskCompleted = status == TaskStatus.COMPLETED,
        pendingApproval = pendingApproval,
        lastTerminalStatus = status.takeIf { it != TaskStatus.IDLE },
    )

    @Test
    fun runningToolShowsToolPhaseAndOnlyObservedOutcome() {
        val session = ChatSession(taskStatus = TaskStatus.RUNNING)
        val projection = projectLocalTaskDetails(
            snapshot(session, task(session.id, TaskStatus.RUNNING, isExecuting = true, isExecutingTool = true, activeTools = 2,
                results = listOf(ToolResult("call-0", "fs_read", "{\"status\":\"ok\"}")))),
            session.id,
            unconfirmedCount = 0,
        )

        assertEquals(LocalTaskLoopPhase.TOOL_EXECUTING, projection.loopPhase)
        assertEquals(LocalTaskEvidence.REPORTED_OK, projection.evidence)
        assertEquals(2, projection.activeToolCount)
        assertTrue(projection.showStopAction)
        assertTrue(projection.isCurrentSession)
    }

    @Test
    fun approvalWaitingStaysReadOnlyWithoutDurableEvidence() {
        val session = ChatSession(taskStatus = TaskStatus.WAITING_APPROVAL)
        val approval = RuntimePendingApproval(session.id, "shell", RiskAssessment(commandText = "pwd"))
        val projection = projectLocalTaskDetails(
            snapshot(session, task(session.id, TaskStatus.WAITING_APPROVAL, isExecuting = true, pendingApproval = approval)),
            session.id,
            unconfirmedCount = 0,
        )

        assertEquals(LocalTaskLoopPhase.WAITING_APPROVAL, projection.loopPhase)
        assertTrue(projection.hasPendingApproval)
        assertFalse(projection.durableEvidenceExposed)
    }

    @Test
    fun unknownHistoryIsShownAsUnconfirmedCurrentRecord() {
        val session = ChatSession(taskStatus = TaskStatus.INTERRUPTED)
        val projection = projectLocalTaskDetails(snapshot(session), session.id, unconfirmedCount = 2)

        assertEquals(LocalTaskEvidence.UNKNOWN, projection.evidence)
        assertEquals(2, projection.unconfirmedCount)
        assertTrue(projection.evidenceIsCurrentHistoryOnly)
        assertFalse(projection.durableEvidenceExposed)
    }

    @Test
    fun explicitReceiptStatesPreferTheMostConservativeOutcome() {
        val session = ChatSession(taskStatus = TaskStatus.COMPLETED)
        val results = listOf(
            ToolResult("a", "ok", "observed"),
            ToolResult("b", "pending", "[partial output: pending]"),
            ToolResult("c", "failed", "failure", isError = true),
        )
        val projection = projectLocalTaskDetails(snapshot(session, task(session.id, TaskStatus.COMPLETED, results = results)), session.id)

        assertEquals(LocalTaskEvidence.UNKNOWN, projection.evidence)
        assertEquals(3, projection.completedToolCount)
    }

    @Test
    fun staleSessionCannotExposeStopOrCurrentEvidence() {
        val old = ChatSession(id = "old", taskStatus = TaskStatus.RUNNING)
        val current = ChatSession(id = "current", taskStatus = TaskStatus.IDLE)
        val running = task(old.id, TaskStatus.RUNNING, isExecuting = true, isExecutingTool = true)
        val projection = projectLocalTaskDetails(
            AgentRuntimeSnapshot(sessions = listOf(old, current), activeSessionId = current.id, tasks = mapOf(old.id to running)),
            old.id,
        )

        assertFalse(projection.isCurrentSession)
        assertFalse(projection.showStopAction)
        assertEquals(LocalTaskEvidence.NONE, projection.evidence)
    }

    @Test
    fun projectionFlagsRemainVisibleWithoutCallingItDurableVerification() {
        val session = ChatSession(taskStatus = TaskStatus.IDLE)
        val projection = projectLocalTaskDetails(
            snapshot(session, projectionLimited = true, historyReadOnly = true, historyRecoveryActive = true),
            session.id,
        )

        assertTrue(projection.projectionLimited)
        assertTrue(projection.historyReadOnly)
        assertTrue(projection.historyRecoveryActive)
        assertFalse(projection.durableEvidenceExposed)
    }

    @Test
    fun terminalFailureDoesNotReuseStaleActiveToolOrThinkingFields() {
        val session = ChatSession(taskStatus = TaskStatus.FAILED)
        val projection = projectLocalTaskDetails(
            snapshot(session, task(session.id, TaskStatus.FAILED, isThinkingActive = true, isExecutingTool = true, activeTools = 1)),
            session.id,
        )

        assertEquals(LocalTaskLoopPhase.FAILED, projection.loopPhase)
        assertEquals(TaskStatus.FAILED, projection.status)
        assertEquals(0, projection.activeToolCount)
    }

    @Test
    fun activeModelTurnIsDistinctFromGenericRunningState() {
        val session = ChatSession(taskStatus = TaskStatus.RUNNING)
        val projection = projectLocalTaskDetails(
            snapshot(session, task(session.id, TaskStatus.RUNNING, isExecuting = true, isThinkingActive = true)),
            session.id,
        )

        assertEquals(LocalTaskLoopPhase.MODEL_THINKING, projection.loopPhase)
        assertEquals(TaskStatus.RUNNING, projection.status)
    }

    @Test
    fun historyCheckPendingIsNotRenderedAsNoUnknownEvidence() {
        val session = ChatSession(taskStatus = TaskStatus.IDLE)
        val projection = projectLocalTaskDetails(snapshot(session), session.id, unconfirmedCount = null)

        assertFalse(projection.unconfirmedCountKnown)
        assertEquals(LocalTaskEvidence.NONE, projection.evidence)
    }
}

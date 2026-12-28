package com.example.myapplication.agent.runtime

import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.session.SessionStore
import com.example.myapplication.agent.session.SessionProjectionMarker
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * A04 integration red test: recovery must pass the durable checkpoint evidence
 * through the reconciler before surfacing UNKNOWN, while keeping startup read-only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AgentRuntimeReceiptReconcilerSeamTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun recoveryCallsReconcilerAndKeepsUnknownNonReplayable() = runTest {
        val sessionStore = SessionStore(File(temp.root, "sessions.txt"))
        val checkpointStore = TaskCheckpointStore(File(temp.root, "checkpoints.tsv"))
        val session = ChatSession(
            id = "reconcile-seam-session",
            taskStatus = TaskStatus.IDLE,
        )
        sessionStore.save(listOf(session), session.id).getOrThrow()
        checkpointStore.save(
            TaskCheckpoint(
                taskId = session.id,
                status = TaskCheckpointStatus.RECOVERY_REQUIRED,
                cursor = 3L,
                requestId = "reconcile-request",
                detailCode = "tool_result_unknown",
                updatedAtMs = 1L,
                runId = "reconcile-run",
                ownerEpoch = 7L,
            )
        ).getOrThrow()

        var calls = 0
        var captured: ReceiptCheckpointReconciliationInput? = null
        val runtime = AgentRuntime(
            sessionStore = sessionStore,
            gatewayFactory = { error("recovery must not create a gateway") },
            scope = backgroundScope,
            checkpointStore = checkpointStore,
            recoveryReconciler = { input ->
                calls += 1
                captured = captured ?: input
                ReceiptCheckpointReconciler.reconcile(input)
            },
        )

        assertTrue("recovery must invoke the durable reconciliation seam", calls > 0)
        val evidence = captured
        assertNotNull(evidence)
        assertEquals(session.id, evidence!!.expectedTaskId)
        assertEquals("reconcile-run", evidence.expectedRunId)
        assertEquals("reconcile-request", evidence.expectedRequestId)
        assertTrue(evidence.dispatchMayHaveStarted)
        assertEquals(ReceiptCheckpointDecision.UNKNOWN,
            ReceiptCheckpointReconciler.reconcile(evidence).decision)
        assertEquals(TaskStatus.INTERRUPTED, runtime.state.value.activeSession.taskStatus)
        assertFalse(runtime.state.value.hasActiveTasks)
        runtime.shutdown()
    }

    @Test
    fun recoveryReadsMatchingProjectionMarkerWithoutAuthorizingMissingReceipt() = runTest {
        val sessionStore = SessionStore(File(temp.root, "marked-sessions.txt"))
        val checkpointStore = TaskCheckpointStore(File(temp.root, "marked-checkpoints.tsv"))
        val session = ChatSession(id = "marked-session", taskStatus = TaskStatus.FAILED)
        sessionStore.save(listOf(session), session.id).getOrThrow()
        sessionStore.saveProjectionMarker(
            SessionProjectionMarker(
                taskId = session.id,
                runId = "marked-run",
                requestId = "marked-request",
                ownerEpoch = 9L,
                invocationId = "marked-invocation",
                receiptCursor = 5L,
                evidenceCursor = 6L,
                taskStatus = TaskStatus.FAILED,
                committedAtMs = 10L,
            ),
        ).getOrThrow()
        checkpointStore.save(
            TaskCheckpoint(
                taskId = session.id,
                status = TaskCheckpointStatus.RECOVERY_REQUIRED,
                cursor = 4L,
                requestId = "marked-request",
                detailCode = "tool_result_unknown",
                updatedAtMs = 1L,
                runId = "marked-run",
                ownerEpoch = 9L,
                invocationId = "marked-invocation",
                receiptCursor = 5L,
            ),
        ).getOrThrow()

        var captured: ReceiptCheckpointReconciliationInput? = null
        val runtime = AgentRuntime(
            sessionStore = sessionStore,
            gatewayFactory = { error("recovery must not create a gateway") },
            scope = backgroundScope,
            checkpointStore = checkpointStore,
            recoveryReconciler = { input ->
                captured = captured ?: input
                ReceiptCheckpointReconciler.reconcile(input)
            },
        )

        assertNotNull(captured)
        assertTrue(captured!!.sessionProjectionCommitted)
        assertEquals(session.id, captured?.projectedTaskId)
        assertEquals("marked-invocation", captured?.projectedInvocationId)
        assertEquals(ReceiptCheckpointDecision.NEEDS_RECONCILIATION, ReceiptCheckpointReconciler.reconcile(captured!!).decision)
        runtime.shutdown()
    }
}

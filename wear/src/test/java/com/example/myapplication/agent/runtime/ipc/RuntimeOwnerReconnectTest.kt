package com.example.myapplication.agent.runtime.ipc

import com.example.myapplication.agent.AgentExecutionState
import com.example.myapplication.agent.AgentGateway
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ToolDefinition
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.agent.runtime.AgentRuntime
import com.example.myapplication.agent.session.SessionStore
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class RuntimeOwnerReconnectTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun clientLossLeavesOwnersApprovalAvailableForAnAuthenticatedReconnect() = runTest {
        val gateway = WaitingGateway()
        val runtime = AgentRuntime(null, { gateway }, scope = backgroundScope, approvalCollapseMs = 0)
        val policy = RuntimeIpcGate<Boolean>(1, { testScheduler.currentTime })
        val id = runtime.state.value.activeSessionId
        val old = policy.connect(1, 2, 2)!!
        assertEquals(IpcReply.Applied(true), policy.request(1, old, 1) { runtime.startTask(id, "review") })
        runCurrent()
        val pending = runtime.state.value.activeTask.pendingApproval!!
        policy.revoke(old)
        assertEquals(pending, runtime.state.value.activeTask.pendingApproval)
        assertEquals(IpcReply.Refused, policy.request(1, old, 2) { runtime.approveTask(id, pending.requestId) })
        val fresh = policy.connect(1, 2, 2)!!
        assertEquals(IpcReply.Applied(false), policy.request(1, fresh, 1) { runtime.approveTask(id, "stale-id") })
        assertEquals(IpcReply.Applied(true), policy.request(1, fresh, 2) { runtime.approveTask(id, pending.requestId) })
        assertEquals(IpcReply.Repeated(true), policy.request(1, fresh, 2) { error("already issued") })
        runCurrent()
        assertEquals(1, gateway.approvedCount)
        assertFalse(runtime.state.value.hasActiveTasks)
        runtime.shutdown()
    }

    @Test fun secondWriterCannotTakeTheSessionIndexUntilOwnerReleasesItsLease() {
        val first = RuntimeOwnerLock.acquire(temp.root)!!
        assertNull(RuntimeOwnerLock.acquire(temp.root))
        val written = java.io.File(temp.root, "final-snapshot")
        first.finishThenRelease {
            assertNull(RuntimeOwnerLock.acquire(temp.root))
            written.writeText("final")
        }
        RuntimeOwnerLock.acquire(temp.root)!!.use { assertEquals("final", written.readText()) }
    }

    @Test fun shutdownFlushesAnUndebouncedSessionBeforeNextOwnerCanAcquireTheLock() = runTest {
        val folder = temp.newFolder()
        val first = RuntimeOwnerLock.acquire(folder)!!
        val file = File(folder, "sessions.txt")
        val runtime = AgentRuntime(SessionStore(file), { WaitingGateway() }, scope = backgroundScope)
        val added = runtime.createSession("not yet debounced")
        first.finishThenRelease {
            assertNull(RuntimeOwnerLock.acquire(folder))
            runtime.shutdown()
            assertTrue(SessionStore(file).load()!!.sessions.any { it.id == added.id })
        }
        RuntimeOwnerLock.acquire(folder)!!.use {
            assertTrue(SessionStore(file).load()!!.sessions.any { it.id == added.id })
        }
    }

    private class WaitingGateway : AgentGateway {
        override var onRequireConfirmation: (suspend (String, String, RiskAssessment) -> Boolean)? = null
        override var onReasoningEffortIgnored: (() -> Unit)? = null
        var approvedCount = 0
        override suspend fun send(prompt: String, existingBlocks: List<ConversationBlock>,
            onStateUpdate: (AgentExecutionState) -> Unit) {
            if (onRequireConfirmation!!.invoke("query", "read status", RiskAssessment())) approvedCount++
            onStateUpdate(AgentExecutionState(prompt = prompt, conversationBlocks = existingBlocks, isFinished = true))
        }
        override fun stop() = Unit
        override fun clearSession() = Unit
        override fun loadSession(history: List<ChatMessage>) = Unit
        override fun snapshotHistory() = emptyList<ChatMessage>()
        override fun updatePreferences(update: (AgentPreferences) -> Unit) = Unit
        override fun registeredTools() = emptyList<ToolDefinition>()
        override fun clearLongTermMemory() = Unit
        override fun memoryFactCount() = 0
    }
}

package com.example.myapplication.agent.runtime

import com.example.myapplication.agent.AgentExecutionState
import com.example.myapplication.agent.AgentGateway
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.ToolDefinition
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.agent.runtime.ipc.RuntimeWire
import com.example.myapplication.agent.runtime.ipc.RuntimeIpcGate
import kotlinx.coroutines.test.advanceTimeBy
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class RuntimeTerminalStateTest {
    @Test fun finishCancelAndDeleteAreTerminalEvenWhenAnOldSinkKeepsEmitting() = runTest {
        val gateways = mutableListOf<LateGateway>()
        val owner = AgentRuntime(null, { LateGateway().also(gateways::add) },
            scope = backgroundScope, maxConcurrentTasks = { 1 },
            approvalCollapseMs = 0, nowMs = { testScheduler.currentTime })
        try {
            val first = owner.state.value.activeSessionId
            val other = owner.createSession("other").id
            assertTrue(owner.startTask(first, "needs approval", emptyList()))
            runCurrent()
            val held = checkNotNull(owner.state.value.tasks.getValue(first).pendingApproval)
            val late = gateways.first().sinks.single()
            assertFalse(owner.startTask(other, "capacity is held", emptyList()))
            owner.stopTask(first)
            assertEquals(TaskStatus.CANCELLED, owner.state.value.sessions.first { it.id == first }.taskStatus)
            assertNull(owner.state.value.tasks.getValue(first).pendingApproval)
            assertFalse(owner.approveTask(first, held.requestId))
            late(AgentExecutionState("old", isFinished = true))
            assertEquals(TaskStatus.CANCELLED, owner.state.value.sessions.first { it.id == first }.taskStatus)
            assertTrue(owner.startTask(other, "finish normally", emptyList()))
            runCurrent()
            val second = gateways.last().sinks.single()
            second(AgentExecutionState("done", isFinished = true))
            val terminal = owner.state.value
            second(AgentExecutionState("late failure", isFinished = true, errorMessage = "stale"))
            second(AgentExecutionState("late intermediate", isThinking = true))
            assertEquals(terminal, owner.state.value)
            assertEquals(TaskStatus.COMPLETED, terminal.sessions.first { it.id == other }.taskStatus)
            owner.deleteSession(other)
            assertFalse(owner.state.value.sessions.any { it.id == other })
            second(AgentExecutionState("deleted", isFinished = true))
            assertFalse(owner.state.value.tasks.containsKey(other))
            assertTrue(owner.startTask(first, "replacement", emptyList()))
            runCurrent()
            val running = owner.state.value
            late(AgentExecutionState("old epoch", isFinished = true))
            assertEquals(running, owner.state.value)
            gateways.first().sinks.last()(AgentExecutionState("new terminal", isFinished = true))
            assertEquals(0, owner.state.value.runningTaskCount)
        } finally {
            owner.shutdown()
        }
    }

    @Test fun stopAndDenyCanCancelAnApprovalDuringItsVisualCollapse() = runTest {
        for (deny in listOf(false, true)) {
            val gateway = LateGateway()
            val owner = AgentRuntime(null, { gateway }, scope = backgroundScope,
                approvalCollapseMs = 220, nowMs = { testScheduler.currentTime })
            try {
                val id = owner.state.value.activeSessionId
                assertTrue(owner.startTask(id, "needs approval", emptyList()))
                runCurrent()
                val request = checkNotNull(owner.state.value.tasks.getValue(id).pendingApproval)
                assertTrue(owner.approveTask(id, request.requestId))
                assertTrue(owner.state.value.tasks.getValue(id).isApprovalCollapsing)
                if (deny) assertTrue(owner.rejectTask(id, request.requestId))
                else owner.stopTask(id)
                runCurrent()
                assertNull(owner.state.value.tasks.getValue(id).pendingApproval)
                assertFalse(gateway.allowed)
                assertEquals(if (deny) TaskStatus.RUNNING else TaskStatus.CANCELLED,
                    owner.state.value.activeSession.taskStatus)
            } finally {
                owner.shutdown()
            }
        }
    }

    @Test fun boundedSlowSnapshotRetainsInactiveTerminalErrorAndLiveApproval() = runTest {
        val gateways = mutableListOf<LateGateway>()
        val owner = AgentRuntime(null, { LateGateway().also(gateways::add) },
            scope = backgroundScope, maxConcurrentTasks = { 3 })
        try {
            val a = owner.state.value.activeSessionId
            val b = owner.createSession("Background terminal").id
            val c = owner.createSession("Approver").id
            assertTrue(owner.startTask(a, "slow", emptyList()))
            assertTrue(owner.startTask(b, "will fail", emptyList()))
            assertTrue(owner.startTask(c, "needs approval", emptyList()))
            runCurrent()
            val approval = checkNotNull(owner.state.value.tasks.getValue(c).pendingApproval)
            val releaseConsumer = CompletableDeferred<Unit>()
            var deliveredFrames = 0
            val consumer = backgroundScope.launch {
                owner.state.collect {
                    deliveredFrames++
                    releaseConsumer.await()
                }
            }
            runCurrent()
            val last = gateways[0].sinks.single()
            repeat(1_000) { index ->
                last(AgentExecutionState("stream-$index", isThinking = true))
            }
            gateways[1].sinks.single()(AgentExecutionState("failed", isFinished = true, errorMessage = "bounded error"))
            assertEquals(1, deliveredFrames)
            releaseConsumer.complete(Unit)
            runCurrent()
            assertEquals(2, deliveredFrames)
            consumer.cancel()
            val encoded = RuntimeWire.snapshot(owner.state.value)
            assertTrue(encoded.size <= RuntimeWire.MAX_SNAPSHOT)
            val view = checkNotNull(RuntimeWire.decode(encoded))
            assertEquals("stream-999", view.tasks.getValue(a).agentState.prompt)
            assertEquals(approval.requestId, view.tasks.getValue(c).pendingApproval?.requestId)
            assertEquals("bounded error", view.tasks.getValue(b).agentState.errorMessage)
            assertEquals(TaskStatus.FAILED, view.sessions.first { it.id == b }.taskStatus)
            assertFalse(view.tasks.getValue(b).isExecuting)
            assertTrue(owner.startTask(b, "replacement after failure", emptyList()))
            runCurrent()
            val replaced = checkNotNull(RuntimeWire.decode(RuntimeWire.snapshot(owner.state.value)))
                .tasks.getValue(b)
            assertTrue(replaced.isExecuting)
            assertNull(replaced.agentState.errorMessage)
            assertEquals(TaskStatus.FAILED, replaced.lastTerminalStatus)
            assertEquals("bounded error", replaced.lastTerminalError)
        } finally { owner.shutdown() }
    }

    @Test fun oversizedApprovalCanOnlyBeDeniedAndElapsedExpiryBlocksRemember() = runTest {
        val gateway = LateGateway()
        var now = 0L
        var remembers = 0
        val owner = AgentRuntime(null, { gateway }, scope = backgroundScope, approvalWaitTimeoutMs = 100L,
            approvalCollapseMs = 0L, approvalClockMs = { now },
            rememberKeyProvider = { "fixture-key" }, updatePreferences = { remembers++ })
        try {
            val session = owner.state.value.activeSessionId
            assertTrue(owner.startTask(session, "needs oversized approval", emptyList()))
            runCurrent()
            val first = checkNotNull(owner.state.value.tasks.getValue(session).pendingApproval)
            assertTrue(owner.state.value.tasks.getValue(session).approvalDetailsUnavailable)
            assertFalse(owner.approveTask(session, first.requestId))
            assertFalse(owner.approveTaskAndRemember(session, first.requestId))
            assertTrue(owner.rejectTask(session, first.requestId))
            runCurrent()
            assertFalse(owner.state.value.tasks.getValue(session).approvalDetailsUnavailable)
            owner.stopTask(session)
            assertTrue(owner.startTask(session, "needs approval", emptyList()))
            runCurrent()
            val second = checkNotNull(owner.state.value.tasks.getValue(session).pendingApproval)
            assertFalse(owner.approveTask(session, first.requestId))
            now = 100L // sleep crossed the absolute deadline before the waiter woke
            assertFalse(owner.approveTaskAndRemember(session, second.requestId))
            assertEquals(0, remembers)
            assertFalse(gateway.allowed)
        } finally { owner.shutdown() }
    }

    @Test fun seededLongLifecycleWithThreeTasksApprovalAndReconnectDoesNotLeakSlots() = runTest {
        val seed = 0x4b524f4e
        val random = Random(seed)
        val bySession = linkedMapOf<String, LateGateway>()
        val createdGateways = mutableListOf<LateGateway>()
        var factoryId = ""
        var starts = 0
        var reconnects = 0
        var peakActive = 0
        var maxBytes = 0
        var approvals = 0
        val uid = 19
        var gate = RuntimeIpcGate<Boolean>(uid, { testScheduler.currentTime })
        var lease = checkNotNull(gate.connect(uid, 2, 2))
        val owner = AgentRuntime(null, {
            LateGateway().also { bySession[factoryId] = it; createdGateways += it }
        }, scope = backgroundScope, approvalCollapseMs = 20, maxConcurrentTasks = { 3 },
            approvalWaitTimeoutMs = 120, approvalClockMs = { testScheduler.currentTime })
        fun start(id: String, prompt: String) {
            factoryId = id
            if (owner.startTask(id, prompt, emptyList())) starts++
        }
        try {
            repeat(2) { owner.createSession("seed room $it") }
            owner.state.value.sessions.forEach { start(it.id, "needs approval") }
            runCurrent()
            assertEquals(3, owner.state.value.waitingApprovalCount)
            repeat(620) { index ->
                val snapshot = owner.state.value
                val id = snapshot.sessions[random.nextInt(snapshot.sessions.size)].id
                val pending = snapshot.tasks[id]?.pendingApproval
                when (random.nextInt(10)) {
                    0, 1 -> start(id, if (random.nextBoolean()) "needs approval" else "fixture")
                    2 -> if (pending != null && owner.approveTask(id, pending.requestId)) approvals++
                    3 -> if (pending != null) owner.rejectTask(id, pending.requestId)
                    4 -> owner.stopTask(id)
                    5 -> bySession[id]?.sinks?.lastOrNull()?.invoke(
                        AgentExecutionState("terminal fixture", isFinished = true,
                            errorMessage = "fixture failure".takeIf { random.nextBoolean() })
                    )
                    6 -> {
                        val late = bySession.remove(id)?.sinks?.lastOrNull()
                        owner.deleteSession(id)
                        late?.invoke(AgentExecutionState("late after deletion", isFinished = true))
                        assertTrue(owner.state.value.sessions.none { it.id == id })
                    }
                    7 -> owner.switchSession(id)
                    8 -> {
                        val old = lease
                        gate.revoke(old)
                        gate = RuntimeIpcGate(uid, { testScheduler.currentTime })
                        lease = checkNotNull(gate.connect(uid, 2, 2))
                        assertFalse(gate.authorized(uid, old))
                        assertTrue(gate.authorized(uid, lease))
                        val bytes = RuntimeWire.snapshot(owner.state.value)
                        maxBytes = maxOf(maxBytes, bytes.size)
                        val restored = checkNotNull(RuntimeWire.decode(bytes))
                        assertEquals(snapshot.activeSessionId, restored.activeSessionId)
                        // Reconnect reads state, not the recorded mutation or owner gesture.
                        reconnects++
                    }
                    9 -> if (snapshot.sessions.size < 5) owner.createSession("new room $index")
                }
                if (index % 7 == 0) advanceTimeBy(8)
                runCurrent()
                val current = owner.state.value
                peakActive = maxOf(peakActive, current.runningTaskCount)
                assertTrue(current.runningTaskCount <= 3)
                assertTrue(current.activeSessionId in current.sessions.map { it.id })
                for ((taskId, task) in current.tasks) {
                    assertTrue(current.sessions.any { it.id == taskId })
                    task.pendingApproval?.let { assertEquals(taskId, it.taskId) }
                }
            }
            assertEquals(3, peakActive)
            assertTrue(starts > 10)
            assertTrue(reconnects > 10)
            assertTrue(approvals > 0)
            assertTrue(maxBytes in 1..RuntimeWire.MAX_SNAPSHOT)
        } finally {
            owner.shutdown()
            runCurrent()
        }
        assertFalse(owner.state.value.hasActiveTasks)
        assertEquals(createdGateways.size, createdGateways.sumOf { it.closedCount })
        println("seed=$seed events=620 peakActive=$peakActive reconnects=$reconnects approvals=$approvals maxParcel=$maxBytes released=${createdGateways.size}")
    }

    private class LateGateway : AgentGateway {
        var allowed = false
        var closedCount = 0
        val sinks = mutableListOf<(AgentExecutionState) -> Unit>()
        override var onRequireConfirmation: (suspend (String, String, RiskAssessment) -> Boolean)? = null
        override var onReasoningEffortIgnored: (() -> Unit)? = null
        override suspend fun send(prompt: String, existingBlocks: List<ConversationBlock>,
            onStateUpdate: (AgentExecutionState) -> Unit) {
            sinks += onStateUpdate
            onStateUpdate(AgentExecutionState(prompt, conversationBlocks = existingBlocks, isThinking = true))
            if (prompt.startsWith("needs")) {
                val risk = if (prompt.contains("oversized")) RiskAssessment(commandText = "A".repeat(8_193))
                    else RiskAssessment()
                allowed = onRequireConfirmation?.invoke("fixture", "local fixture", risk) == true
            }
            awaitCancellation()
        }
        override fun stop() = Unit
        override fun closeSession() { closedCount++ }
        override fun clearSession() = Unit
        override fun loadSession(history: List<ChatMessage>) = Unit
        override fun snapshotHistory() = emptyList<ChatMessage>()
        override fun updatePreferences(update: (AgentPreferences) -> Unit) = Unit
        override fun registeredTools() = emptyList<ToolDefinition>()
        override fun clearLongTermMemory() = Unit
        override fun memoryFactCount() = 0
    }
}

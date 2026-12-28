package com.example.myapplication.agent.runtime

import com.example.myapplication.agent.AgentExecutionState
import com.example.myapplication.agent.AgentGateway
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ToolDefinition
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.agent.profile.ExecutionProfile
import com.example.myapplication.agent.profile.ProfileAdmission
import com.example.myapplication.agent.profile.ProfileAdmissionMode
import com.example.myapplication.agent.profile.ProfileAdmissionReason
import com.example.myapplication.agent.profile.ProfileSnapshot
import com.example.myapplication.presentation.FakeSharedPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AgentRuntimeProfileAdmissionTest {
    private class HoldingGateway : AgentGateway {
        override var onRequireConfirmation: (suspend (String, String, RiskAssessment) -> Boolean)? = null
        override var onReasoningEffortIgnored: (() -> Unit)? = null
        private val release = CompletableDeferred<Unit>()

        override suspend fun send(
            prompt: String,
            existingBlocks: List<ConversationBlock>,
            onStateUpdate: (AgentExecutionState) -> Unit,
        ) {
            onStateUpdate(AgentExecutionState(prompt = prompt, conversationBlocks = existingBlocks, isThinking = true))
            release.await()
        }

        override fun stop() { release.complete(Unit) }
        override fun clearSession() = Unit
        override fun loadSession(history: List<ChatMessage>) = Unit
        override fun snapshotHistory(): List<ChatMessage> = emptyList()
        override fun updatePreferences(update: (AgentPreferences) -> Unit) = Unit
        override fun registeredTools(): List<ToolDefinition> = emptyList()
        override fun clearLongTermMemory() = Unit
        override fun memoryFactCount(): Int = 0
    }

    private fun snapshot(
        mode: ProfileAdmissionMode,
        reason: ProfileAdmissionReason,
        profile: ExecutionProfile = ExecutionProfile.BALANCED,
    ) = ProfileSnapshot(
        profile = profile,
        strategyVersion = "test-v0",
        maxModelAttempts = 8,
        maxToolAttempts = 8,
        maxParallelTools = if (mode == ProfileAdmissionMode.SERIALIZED) 1 else 2,
        maxCandidateBranches = 0,
        maxSearchDepth = 0,
        frontierMechanismsEnabled = false,
        admission = ProfileAdmission(mode, reason),
    )

    @Test
    fun blockedAndPausedAdmissionFailClosedBeforeCreatingGateway() = runTest {
        var gateways = 0
        listOf(
            snapshot(ProfileAdmissionMode.BLOCKED, ProfileAdmissionReason.INSUFFICIENT_MEMORY),
            snapshot(ProfileAdmissionMode.PAUSED, ProfileAdmissionReason.THERMAL_PROTECTION),
        ).forEach { rejected ->
            val runtime = AgentRuntime(
                sessionStore = null,
                gatewayFactory = { gateways++; HoldingGateway() },
                scope = backgroundScope,
                profileSnapshotProvider = { rejected },
            )
            val id = runtime.state.value.activeSessionId
            assertFalse(runtime.startTask(id, "must be blocked"))
            assertEquals(0, gateways)
            assertTrue(runtime.state.value.tasks.getValue(id).agentState.errorMessage.orEmpty().contains("未启动"))
            runtime.shutdown()
        }
    }

    @Test
    fun serializedAdmissionAllowsOnlyOneActiveRun() = runTest {
        val gateway = HoldingGateway()
        val runtime = AgentRuntime(
            sessionStore = null,
            gatewayFactory = { gateway },
            scope = backgroundScope,
            profileSnapshotProvider = {
                snapshot(ProfileAdmissionMode.SERIALIZED, ProfileAdmissionReason.LOW_MEMORY)
            },
        )
        val first = runtime.state.value.activeSessionId
        val second = runtime.createSession("second").id
        assertTrue(runtime.startTask(first, "first"))
        runCurrent()
        assertFalse(runtime.startTask(second, "second"))
        assertEquals(ProfileAdmissionMode.SERIALIZED, runtime.profileSnapshotFor(first)?.admission?.mode)
        runtime.stopTask(first)
        runCurrent()
        runtime.shutdown()
    }

    @Test
    fun eachRunCapturesOneImmutableSnapshotAndDoesNotRefreshWhileExecuting() = runTest {
        val firstSnapshot = snapshot(ProfileAdmissionMode.READY, ProfileAdmissionReason.NONE, ExecutionProfile.HIGH)
        val secondSnapshot = snapshot(ProfileAdmissionMode.READY, ProfileAdmissionReason.NONE, ExecutionProfile.LITE)
        val snapshots = listOf(firstSnapshot, secondSnapshot)
        var calls = 0
        val gateway = HoldingGateway()
        val runtime = AgentRuntime(
            sessionStore = null,
            gatewayFactory = { gateway },
            scope = backgroundScope,
            profileSnapshotProvider = { snapshots[calls++].also { } },
        )
        val id = runtime.state.value.activeSessionId
        assertTrue(runtime.startTask(id, "first"))
        runCurrent()
        assertEquals(1, calls)
        assertEquals(firstSnapshot, runtime.profileSnapshotFor(id))
        assertEquals(firstSnapshot, runtime.profileSnapshotFor(id))
        runtime.stopTask(id)
        runCurrent()
        assertTrue(runtime.startTask(id, "second"))
        runCurrent()
        assertEquals(2, calls)
        assertEquals(secondSnapshot, runtime.profileSnapshotFor(id))
        runtime.stopTask(id)
        runCurrent()
        runtime.shutdown()
    }
}

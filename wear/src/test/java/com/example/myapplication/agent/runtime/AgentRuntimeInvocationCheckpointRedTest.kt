package com.example.myapplication.agent.runtime

import com.example.myapplication.agent.AgentExecutionState
import com.example.myapplication.agent.AgentGateway
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ToolCall
import com.example.myapplication.agent.ToolDefinition
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.presentation.FakeSharedPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * A04 integration red tests: Runtime must preserve the dispatcher-owned durable
 * invocation identity when a tool is still in flight. A tool-call id from the
 * model response is not a durable invocation identity and must not be guessed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AgentRuntimeInvocationCheckpointRedTest {
    @get:Rule
    val temp = TemporaryFolder()

    private class HangingGateway(
        private val toolCalls: List<ToolCall>,
        private val durableInvocationIds: List<String>,
    ) : AgentGateway {
        override var onRequireConfirmation: (suspend (String, String, RiskAssessment) -> Boolean)? = null
        override var onReasoningEffortIgnored: (() -> Unit)? = null
        private val hold = CompletableDeferred<Unit>()

        override suspend fun send(
            prompt: String,
            existingBlocks: List<ConversationBlock>,
            onStateUpdate: (AgentExecutionState) -> Unit,
        ) {
            onStateUpdate(
                AgentExecutionState(
                    prompt = prompt,
                    conversationBlocks = existingBlocks + ConversationBlock.ToolCall(
                        id = toolCalls.first().id,
                        toolName = toolCalls.first().name,
                        argsJson = toolCalls.first().arguments,
                        isExecuting = true,
                    ),
                    activeToolCalls = toolCalls,
                    isExecutingTool = true,
                    isThinking = true,
                ),
            )
            hold.await()
        }

        override suspend fun send(
            identity: AgentRunIdentity,
            prompt: String,
            existingBlocks: List<ConversationBlock>,
            imageDataUrls: List<String>,
            onStateUpdate: (AgentExecutionState) -> Unit,
            onInvocationObservation: (InvocationObservation) -> Unit,
        ) {
            durableInvocationIds.forEachIndexed { index, invocationId ->
                onInvocationObservation(
                    InvocationObservation(
                        runId = identity.runId,
                        requestId = identity.requestId,
                        ownerEpoch = identity.ownerEpoch,
                        invocationId = invocationId,
                        toolName = toolCalls[index].name,
                        phase = InvocationObservation.Phase.REQUESTED,
                    ),
                )
            }
            send(prompt, existingBlocks, onStateUpdate)
        }

        override fun stop() = Unit
        override fun clearSession() = Unit
        override fun loadSession(history: List<ChatMessage>) = Unit
        override fun snapshotHistory(): List<ChatMessage> = emptyList()
        override fun updatePreferences(update: (AgentPreferences) -> Unit) = Unit
        override fun registeredTools(): List<ToolDefinition> = emptyList()
        override fun clearLongTermMemory() = Unit
        override fun memoryFactCount(): Int = 0
    }

    @Test
    fun inFlightToolCheckpointMustCarryDispatcherInvocationIdentity() = runTest {
        val checkpoints = TaskCheckpointStore(File(temp.root, "invocation-checkpoints.tsv"))
        val gateway = HangingGateway(
            listOf(ToolCall("model-call-1", "fs_write", "{}")),
            listOf("durable-invocation-1"),
        )
        val runtime = AgentRuntime(
            sessionStore = null,
            gatewayFactory = { gateway },
            scope = backgroundScope,
            checkpointStore = checkpoints,
            ownerEpoch = 7L,
        )
        val sessionId = runtime.state.value.activeSessionId

        assertTrue(runtime.startTask(sessionId, "in-flight tool"))
        runCurrent()
        runtime.stopTask(sessionId)
        runCurrent()

        val checkpoint = checkpoints.load(sessionId)!!
        assertEquals(TaskCheckpointStatus.RECOVERY_REQUIRED, checkpoint.status)
        assertNotNull(
            "UNKNOWN checkpoint must retain the dispatcher-owned invocation identity",
            checkpoint.invocationId,
        )
        assertEquals("durable-invocation-1", checkpoint.invocationId)
        runtime.shutdown()
    }

    @Test
    fun multipleInFlightToolsMustNotGuessOneInvocationIdentity() = runTest {
        val checkpoints = TaskCheckpointStore(File(temp.root, "multi-invocation-checkpoints.tsv"))
        val gateway = HangingGateway(
            listOf(
                ToolCall("model-call-a", "fs_write", "{}"),
                ToolCall("model-call-b", "set_alarm", "{}"),
            ),
            listOf("durable-invocation-a", "durable-invocation-b"),
        )
        val runtime = AgentRuntime(
            sessionStore = null,
            gatewayFactory = { gateway },
            scope = backgroundScope,
            checkpointStore = checkpoints,
            ownerEpoch = 8L,
        )
        val sessionId = runtime.state.value.activeSessionId

        assertTrue(runtime.startTask(sessionId, "multiple in-flight tools"))
        runCurrent()
        runtime.stopTask(sessionId)
        runCurrent()

        val checkpoint = checkpoints.load(sessionId)!!
        assertEquals(TaskCheckpointStatus.RECOVERY_REQUIRED, checkpoint.status)
        assertEquals(
            "multiple_tool_results_unknown",
            checkpoint.detailCode,
        )
        runtime.shutdown()
    }
}

package com.example.myapplication.agent.runtime

import com.example.myapplication.agent.AgentDisplayPreferences
import com.example.myapplication.agent.AgentExecutionState
import com.example.myapplication.agent.AgentGateway
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.ToolDefinition
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.agent.session.SessionStore
import com.example.myapplication.presentation.FakeSharedPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * A04 red test: after a side effect has entered execution, Stop must persist the
 * later UNKNOWN receipt instead of leaving only a normal CANCELLED checkpoint.
 * The fake gateway models the production callback boundary; no production code is
 * changed by this test.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AgentRuntimeStopUnknownPersistenceRedTest {
    @get:Rule
    val temp = TemporaryFolder()

    private class CallbackGateway(private val preferences: AgentPreferences) : AgentGateway {
        override var onRequireConfirmation: (suspend (String, String, RiskAssessment) -> Boolean)? = null
        override var onReasoningEffortIgnored: (() -> Unit)? = null
        val entered = CompletableDeferred<Unit>()
        var identity: AgentRunIdentity? = null
        var callback: ((AgentExecutionState) -> Unit)? = null

        override suspend fun send(
            prompt: String,
            existingBlocks: List<ConversationBlock>,
            onStateUpdate: (AgentExecutionState) -> Unit,
        ) = error("identity overload is required")

        override suspend fun send(
            identity: AgentRunIdentity,
            prompt: String,
            existingBlocks: List<ConversationBlock>,
            imageDataUrls: List<String>,
            onStateUpdate: (AgentExecutionState) -> Unit,
        ) {
            this.identity = identity
            callback = onStateUpdate
            onStateUpdate(
                AgentExecutionState(
                    prompt = prompt,
                    conversationBlocks = existingBlocks + ConversationBlock.ToolCall(
                        id = "invoke-${identity.requestId}",
                        toolName = "fs_write",
                        argsJson = "{}",
                        isExecuting = true,
                    ),
                    isExecutingTool = true,
                )
            )
            entered.complete(Unit)
            awaitCancellation()
        }

        override fun stop() = Unit
        override fun clearSession() = Unit
        override fun loadSession(history: List<ChatMessage>) = Unit
        override fun snapshotHistory(): List<ChatMessage> = emptyList()
        override fun updatePreferences(update: (AgentPreferences) -> Unit) = update(preferences)
        override fun displayPreferences(): AgentDisplayPreferences = AgentDisplayPreferences()
        override fun registeredTools(): List<ToolDefinition> = emptyList()
        override fun clearLongTermMemory() = Unit
        override fun memoryFactCount(): Int = 0
    }

    @Test
    fun stopAfterSideEffectStartedPersistsUnknownInsteadOfCancelled() = runTest {
        val sessionFile = File(temp.root, "sessions.txt")
        val checkpointFile = File(temp.root, "checkpoints.tsv")
        val session = ChatSession(id = "stop-red", taskStatus = TaskStatus.IDLE)
        SessionStore(sessionFile).save(listOf(session), session.id).getOrThrow()
        val gateway = CallbackGateway(AgentPreferences(FakeSharedPreferences()))
        val runtime = AgentRuntime(
            sessionStore = SessionStore(sessionFile),
            gatewayFactory = { gateway },
            scope = backgroundScope,
            checkpointStore = TaskCheckpointStore(checkpointFile),
            ownerEpoch = 41L,
        )

        assertTrue(runtime.startTask(session.id, "write a file"))
        runCurrent()
        gateway.entered.await()
        val identity = gateway.identity!!

        runtime.stopTask(session.id)
        runCurrent()

        // The dispatcher reports UNKNOWN once cancellation reaches an in-flight
        // side effect. The callback must survive Stop long enough to persist it.
        gateway.callback!!.invoke(
            AgentExecutionState(
                prompt = "write a file",
                isFinished = true,
                errorMessage = "tool_result_unknown",
                terminalEvent = HarnessEvent(
                    sequence = 9L,
                    taskId = session.id,
                    kind = HarnessEventKind.TASK_STOPPED,
                    timestampMs = 10L,
                    stopReason = HarnessStopReason.RECOVERY_REQUIRED,
                    detailCode = "tool_result_unknown",
                    toolOutcome = HarnessToolOutcome.UNKNOWN,
                    invocationId = "invoke-${identity.requestId}",
                    runId = identity.runId,
                    ownerEpoch = identity.ownerEpoch,
                ),
            )
        )
        runCurrent()

        val checkpoint = TaskCheckpointStore(checkpointFile).load(session.id)
        assertEquals(TaskCheckpointStatus.RECOVERY_REQUIRED, checkpoint?.status)
        assertEquals("tool_result_unknown", checkpoint?.detailCode)
    }
}

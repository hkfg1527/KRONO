package com.example.myapplication.agent.runtime

import com.example.myapplication.agent.AgentExecutionState
import com.example.myapplication.agent.AgentGateway
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ToolDefinition
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.contract.RiskAssessment
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Evidence cursors must come from the durable Harness store observation. */
@OptIn(ExperimentalCoroutinesApi::class)
class AgentRuntimeInvocationCheckpointCursorIntegrationTest {
    @get:Rule
    val temp = TemporaryFolder()

    private class CursorGateway : AgentGateway {
        override var onRequireConfirmation: (suspend (String, String, RiskAssessment) -> Boolean)? = null
        override var onReasoningEffortIgnored: (() -> Unit)? = null
        private val hold = CompletableDeferred<Unit>()

        override suspend fun send(
            identity: AgentRunIdentity,
            prompt: String,
            existingBlocks: List<ConversationBlock>,
            imageDataUrls: List<String>,
            onStateUpdate: (AgentExecutionState) -> Unit,
            onInvocationObservation: (InvocationObservation) -> Unit,
        ) {
            onInvocationObservation(
                InvocationObservation(
                    runId = identity.runId,
                    requestId = identity.requestId,
                    ownerEpoch = identity.ownerEpoch,
                    invocationId = "invocation-cursor-1",
                    toolName = "fs_write",
                    phase = InvocationObservation.Phase.REQUESTED,
                    harnessStoreCursor = 41L,
                ),
            )
            onStateUpdate(
                AgentExecutionState(
                    prompt = prompt,
                    conversationBlocks = existingBlocks,
                    isExecutingTool = true,
                    isThinking = true,
                ),
            )
            hold.await()
        }

        override suspend fun send(
            prompt: String,
            existingBlocks: List<ConversationBlock>,
            onStateUpdate: (AgentExecutionState) -> Unit,
        ) = error("identity-aware send must be used")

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
    fun singleUnknownCheckpointPersistsHarnessStoreCursorWithoutGuessingLegacyCursor() = runTest {
        val store = TaskCheckpointStore(File(temp.root, "cursor.tsv"))
        val runtime = AgentRuntime(
            sessionStore = null,
            gatewayFactory = { CursorGateway() },
            scope = backgroundScope,
            checkpointStore = store,
            ownerEpoch = 12L,
        )
        val sessionId = runtime.state.value.activeSessionId

        assertTrue(runtime.startTask(sessionId, "cursor probe"))
        runCurrent()
        runtime.stopTask(sessionId)
        runCurrent()

        val checkpoint = store.load(sessionId)!!
        assertEquals(TaskCheckpointStatus.RECOVERY_REQUIRED, checkpoint.status)
        assertEquals(41L, checkpoint.evidenceCursor)
        assertNull("legacy ordering cursor must not stand in for evidence cursor", checkpoint.receiptCursor)
        runtime.shutdown()
    }
}

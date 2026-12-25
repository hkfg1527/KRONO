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
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class AgentRuntimeStopUnknownCheckpointTest {
    @get:Rule
    val temp = TemporaryFolder()

    private class InFlightToolGateway(
        private val preferences: AgentPreferences,
    ) : AgentGateway {
        override var onRequireConfirmation: (suspend (String, String, RiskAssessment) -> Boolean)? = null
        override var onReasoningEffortIgnored: (() -> Unit)? = null

        val toolEntered = CompletableDeferred<Unit>()
        val simulatedSideEffects = AtomicInteger()
        var receivedIdentity: AgentRunIdentity? = null
        private var history: List<ChatMessage> = emptyList()

        override suspend fun send(
            prompt: String,
            existingBlocks: List<ConversationBlock>,
            onStateUpdate: (AgentExecutionState) -> Unit,
        ) {
            error("Runtime should send the run identity")
        }

        override suspend fun send(
            identity: AgentRunIdentity,
            prompt: String,
            existingBlocks: List<ConversationBlock>,
            imageDataUrls: List<String>,
            onStateUpdate: (AgentExecutionState) -> Unit,
        ) {
            receivedIdentity = identity
            val blocks = existingBlocks + listOf(
                ConversationBlock.Text(identity.requestId, prompt, isUser = true),
                ConversationBlock.ToolCall(
                    id = "tool-${identity.requestId}",
                    toolName = "fs_write",
                    argsJson = "{}",
                    isExecuting = true,
                ),
            )
            history = listOf(ChatMessage(role = com.example.myapplication.agent.AgentRole.USER, content = prompt))
            onStateUpdate(AgentExecutionState(
                prompt = prompt,
                conversationBlocks = blocks,
                isThinking = false,
                isExecutingTool = true,
            ))
            simulatedSideEffects.incrementAndGet()
            toolEntered.complete(Unit)
            awaitCancellation()
        }

        override fun stop() = Unit
        override fun clearSession() { history = emptyList() }
        override fun loadSession(history: List<ChatMessage>) { this.history = history }
        override fun snapshotHistory(): List<ChatMessage> = history
        override fun updatePreferences(update: (AgentPreferences) -> Unit) = update(preferences)
        override fun displayPreferences(): AgentDisplayPreferences = AgentDisplayPreferences()
        override fun registeredTools(): List<ToolDefinition> = emptyList()
        override fun clearLongTermMemory() = Unit
        override fun memoryFactCount(): Int = 0
    }

    @Test
    fun stopDuringInFlightToolPreservesUnknownCheckpointAndWarnsOnOldIdleSnapshot() = runTest {
        val sessionFile = File(temp.root, "stop-unknown-sessions.txt")
        val checkpointFile = File(temp.root, "stop-unknown-checkpoints.tsv")
        val sessionStore = SessionStore(sessionFile)
        val checkpointStore = TaskCheckpointStore(checkpointFile)
        val original = ChatSession(
            id = "stop-unknown-session",
            taskStatus = TaskStatus.IDLE,
            conversationBlocks = listOf(ConversationBlock.Text("previous-turn", "previous", isUser = true)),
        )
        sessionStore.save(listOf(original), original.id).getOrThrow()
        val gateway = InFlightToolGateway(AgentPreferences(FakeSharedPreferences()))
        val runtime = AgentRuntime(
            sessionStore = sessionStore,
            gatewayFactory = { gateway },
            scope = backgroundScope,
            checkpointStore = checkpointStore,
            ownerEpoch = 17L,
        )

        assertTrue(runtime.startTask(original.id, "start a side effect"))
        runCurrent()
        gateway.toolEntered.await()
        val identity = gateway.receivedIdentity!!
        assertEquals(1, gateway.simulatedSideEffects.get())
        assertTrue(runtime.state.value.tasks.getValue(original.id).agentState.isExecutingTool)

        runtime.stopTask(original.id)
        runCurrent()

        val checkpoint = checkpointStore.load(original.id)!!
        assertEquals(TaskCheckpointStatus.RECOVERY_REQUIRED, checkpoint.status)
        assertEquals("tool_result_unknown", checkpoint.detailCode)
        assertEquals(identity.requestId, checkpoint.requestId)
        assertTrue("the debounce must leave the original IDLE snapshot in place",
            SessionStore(sessionFile).load()!!.sessions.single().taskStatus == TaskStatus.IDLE)

        val gatewayCreations = AtomicInteger()
        val recovered = AgentRuntime(
            sessionStore = sessionStore,
            gatewayFactory = {
                gatewayCreations.incrementAndGet()
                error("recovery must not create a gateway or replay the tool")
            },
            scope = backgroundScope,
            checkpointStore = TaskCheckpointStore(checkpointFile),
            ownerEpoch = 18L,
        )
        assertFalse(recovered.state.value.hasActiveTasks)
        assertTrue(recovered.state.value.activeTask.agentState.errorMessage.orEmpty().contains("核对"))
        assertEquals(0, gatewayCreations.get())

        recovered.shutdown()
        runtime.shutdown()
    }

    @Test
    fun matchingUnknownCheckpointStillWarnsWhenSessionSnapshotIsCancelled() = runTest {
        val sessionFile = File(temp.root, "cancelled-unknown-sessions.txt")
        val checkpointFile = File(temp.root, "cancelled-unknown-checkpoints.tsv")
        val identity = AgentRunIdentity.create(ownerEpoch = 23L)
        val session = ChatSession(
            id = "cancelled-unknown-session",
            taskStatus = TaskStatus.CANCELLED,
            conversationBlocks = listOf(
                ConversationBlock.Text(identity.requestId, "write may have taken effect", isUser = true),
            ),
        )
        SessionStore(sessionFile).save(listOf(session), session.id).getOrThrow()
        TaskCheckpointStore(checkpointFile).save(
            TaskCheckpoint(
                taskId = session.id,
                status = TaskCheckpointStatus.RECOVERY_REQUIRED,
                cursor = 1L,
                requestId = identity.requestId,
                detailCode = "tool_result_unknown",
                updatedAtMs = 1L,
                runId = identity.runId,
                ownerEpoch = identity.ownerEpoch,
            ),
        ).getOrThrow()

        val gatewayCreations = AtomicInteger()
        val runtime = AgentRuntime(
            sessionStore = SessionStore(sessionFile),
            gatewayFactory = {
                gatewayCreations.incrementAndGet()
                error("restore must not replay an unknown side effect")
            },
            scope = backgroundScope,
            checkpointStore = TaskCheckpointStore(checkpointFile),
            ownerEpoch = identity.ownerEpoch,
        )

        assertEquals(TaskStatus.CANCELLED, runtime.state.value.activeSession.taskStatus)
        assertTrue(runtime.state.value.activeTask.agentState.errorMessage.orEmpty().contains("核对"))
        assertFalse(runtime.state.value.hasActiveTasks)
        assertEquals(0, gatewayCreations.get())
        runtime.shutdown()
    }
}

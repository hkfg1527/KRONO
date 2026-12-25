package com.example.myapplication.agent.runtime

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.AgentDispatcher
import com.example.myapplication.agent.AgentExecutionState
import com.example.myapplication.agent.AgentGateway
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.AgentToolRegistry
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.ToolDefinition
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.presentation.FakeSharedPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN")
class AgentRunLifecycleContractTest {
    @get:Rule
    val temp = TemporaryFolder()

    private class LifecycleGateway : AgentGateway {
        private val preferences = AgentPreferences(FakeSharedPreferences())
        override var onRequireConfirmation: (suspend (String, String, RiskAssessment) -> Boolean)? = null
        override var onReasoningEffortIgnored: (() -> Unit)? = null

        val identities = mutableListOf<AgentRunIdentity>()
        var sendHandler: suspend (
            AgentRunIdentity,
            String,
            List<ConversationBlock>,
            (AgentExecutionState) -> Unit,
        ) -> Unit = { _, _, _, _ -> }

        override suspend fun send(
            prompt: String,
            existingBlocks: List<ConversationBlock>,
            onStateUpdate: (AgentExecutionState) -> Unit,
        ) = sendHandler(AgentRunIdentity.create(ownerEpoch = 0L), prompt, existingBlocks, onStateUpdate)

        override suspend fun send(
            identity: AgentRunIdentity,
            prompt: String,
            existingBlocks: List<ConversationBlock>,
            imageDataUrls: List<String>,
            onStateUpdate: (AgentExecutionState) -> Unit,
        ) {
            identities += identity
            sendHandler(identity, prompt, existingBlocks, onStateUpdate)
        }

        override fun stop() = Unit
        override fun clearSession() = Unit
        override fun loadSession(history: List<ChatMessage>) = Unit
        override fun snapshotHistory(): List<ChatMessage> = emptyList()
        override fun updatePreferences(update: (AgentPreferences) -> Unit) = update(preferences)
        override fun registeredTools(): List<ToolDefinition> = emptyList()
        override fun clearLongTermMemory() = Unit
        override fun memoryFactCount(): Int = 0
    }

    @Test
    fun cancellingWhileApprovalWaitsPersistsUserRequestAndRunIdentity() = runTest {
        val checkpointStore = TaskCheckpointStore(File(temp.root, "approval-cancel-checkpoints.tsv"))
        val gateway = LifecycleGateway().apply {
            sendHandler = { identity, prompt, blocks, emit ->
                val approved = onRequireConfirmation!!.invoke(
                    "calendar", "create event", RiskAssessment(commandText = "create event"),
                )
                emit(AgentExecutionState(prompt = prompt, conversationBlocks = blocks, isFinished = approved))
            }
        }
        val runtime = AgentRuntime(
            sessionStore = null,
            gatewayFactory = { gateway },
            scope = backgroundScope,
            checkpointStore = checkpointStore,
            ownerEpoch = 19L,
        )
        val sessionId = runtime.state.value.activeSessionId

        assertTrue(runtime.startTask(sessionId, "cancel at approval boundary"))
        runCurrent()
        val identity = gateway.identities.single()
        val waiting = checkpointStore.load(sessionId)!!
        assertEquals(TaskCheckpointStatus.WAITING_APPROVAL, waiting.status)
        assertEquals(identity.runId, waiting.runId)
        assertEquals(identity.ownerEpoch, waiting.ownerEpoch)
        assertNotNull(runtime.state.value.tasks[sessionId]?.pendingApproval)

        runtime.stopTask(sessionId)
        runCurrent()

        val cancelled = checkpointStore.load(sessionId)!!
        assertEquals(TaskCheckpointStatus.CANCELLED, cancelled.status)
        assertEquals("cancellation must retain the user request identity", identity.requestId, cancelled.requestId)
        assertEquals(identity.runId, cancelled.runId)
        assertEquals(identity.ownerEpoch, cancelled.ownerEpoch)
        assertEquals(TaskStatus.CANCELLED, runtime.state.value.sessions.single { it.id == sessionId }.taskStatus)
        runtime.shutdown()
    }

    @Test
    fun lateOldCallbackCannotReplaceTheCheckpointOfAStillRunningNewRun() = runTest {
        val checkpointStore = TaskCheckpointStore(File(temp.root, "active-old-callback-checkpoints.tsv"))
        val gateway = LifecycleGateway()
        val firstGate = CompletableDeferred<Unit>()
        val secondGate = CompletableDeferred<Unit>()
        val callbacks = mutableListOf<(AgentExecutionState) -> Unit>()
        var sends = 0
        gateway.sendHandler = { identity, prompt, blocks, emit ->
            callbacks += emit
            if (sends++ == 0) {
                firstGate.await()
            } else {
                emit(AgentExecutionState(prompt = prompt, conversationBlocks = blocks, isThinking = true))
                secondGate.await()
                emit(AgentExecutionState(prompt = prompt, conversationBlocks = blocks, isFinished = true))
            }
        }
        val runtime = AgentRuntime(
            sessionStore = null,
            gatewayFactory = { gateway },
            scope = backgroundScope,
            checkpointStore = checkpointStore,
            ownerEpoch = 23L,
        )
        val sessionId = runtime.state.value.activeSessionId

        assertTrue(runtime.startTask(sessionId, "old run"))
        runCurrent()
        val oldIdentity = gateway.identities.single()
        val oldCallback = callbacks.single()
        runtime.stopTask(sessionId)
        runCurrent()

        assertTrue(runtime.startTask(sessionId, "new run"))
        runCurrent()
        val newIdentity = gateway.identities.last()
        val newCheckpoint = checkpointStore.load(sessionId)!!
        assertTrue(oldIdentity.runId != newIdentity.runId)
        assertEquals(TaskCheckpointStatus.RECOVERY_REQUIRED, newCheckpoint.status)
        assertEquals(newIdentity.runId, newCheckpoint.runId)
        assertEquals(TaskStatus.RUNNING, runtime.state.value.sessions.single { it.id == sessionId }.taskStatus)

        oldCallback(AgentExecutionState(
            prompt = "old run",
            isFinished = true,
            errorMessage = "stale callback must be ignored",
        ))
        runCurrent()

        assertEquals(newCheckpoint, checkpointStore.load(sessionId))
        assertEquals(TaskStatus.RUNNING, runtime.state.value.sessions.single { it.id == sessionId }.taskStatus)
        assertEquals("new run", runtime.state.value.tasks[sessionId]?.agentState?.prompt)
        assertTrue(runtime.state.value.tasks[sessionId]?.isExecuting == true)

        secondGate.complete(Unit)
        runCurrent()
        assertEquals(TaskCheckpointStatus.COMPLETED, checkpointStore.load(sessionId)?.status)
        runtime.shutdown()
    }

    @Test
    fun legacyPositionalDispatcherCallWithImagesRemainsSourceCompatible() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val preferences = AgentPreferences(FakeSharedPreferences()).apply { apiKey = "" }
        val dispatcher = AgentDispatcher(context, AgentToolRegistry(context, preferences), preferences)
        val updates = mutableListOf<AgentExecutionState>()

        dispatcher.executeUserPrompt("legacy positional fixture", emptyList<ConversationBlock>(), emptyList<String>()) {
            updates += it
        }

        assertTrue(updates.isNotEmpty())
        assertTrue(updates.last().isFinished)
        assertTrue(updates.last().errorMessage.orEmpty().contains("未配置 API Key"))
    }
}

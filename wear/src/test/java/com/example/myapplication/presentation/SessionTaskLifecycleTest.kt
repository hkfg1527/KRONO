package com.example.myapplication.presentation

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.AgentDispatcher
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.AgentRepository
import com.example.myapplication.agent.AgentRole
import com.example.myapplication.agent.AgentToolRegistry
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.ToolCall
import com.example.myapplication.agent.ToolResult
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.agent.session.SessionStore
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TemporaryFolder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(ExperimentalCoroutinesApi::class)
class SessionTaskLifecycleTest {
    @get:Rule val temp = TemporaryFolder()
    private val store by lazy { SessionStore(File(temp.root, "sessions.txt")) }
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val gateway by lazy {
        val prefs = AgentPreferences(app).apply { sessionRetentionDays = 0 }
        AgentRepository(AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs), prefs)
    }

    @Test fun restoringADeadProcessNeverResumesToolExecutionOrLeavesStreamingIndicators() = runTest {
        val tasks = listOf(TaskStatus.RUNNING, TaskStatus.WAITING_APPROVAL).map { status ->
            ChatSession(
                id = status.name, taskStatus = status,
                conversationBlocks = listOf(
                    ConversationBlock.Thought("t", "summary", 1200, true, 101L),
                    ConversationBlock.ToolCall("c", "clock", "{}", isExecuting = true),
                    ConversationBlock.Text("a", "partial", isStreaming = true)
                ),
                history = listOf(
                    ChatMessage(AgentRole.ASSISTANT, toolCalls = listOf(ToolCall("1", "test", "{}"))),
                    ChatMessage(AgentRole.TOOL, "denied", toolCallId = "1", name = "test", toolError = true)
                )
            )
        }
        store.save(tasks, tasks.first().id).getOrThrow()
        val vm = ChatViewModel(app, gateway, store, scope = backgroundScope)
        val ui = vm.uiState.value
        assertEquals(listOf(TaskStatus.INTERRUPTED, TaskStatus.INTERRUPTED), ui.sessions.map { it.taskStatus })
        assertNull(ui.pendingApproval)
        assertFalse(ui.isExecuting)
        assertEquals(listOf(ToolResult("1", "test", "denied", true)), ui.agentState.completedToolResults)
        for (task in ui.sessions) {
            val blocks = task.conversationBlocks
            assertFalse((blocks[0] as ConversationBlock.Thought).isStreaming)
            assertEquals(1200L, (blocks[0] as ConversationBlock.Thought).durationMs)
            assertFalse((blocks[1] as ConversationBlock.ToolCall).isExecuting)
            assertFalse((blocks[2] as ConversationBlock.Text).isStreaming)
        }
        assertEquals(tasks.first().history, gateway.snapshotHistory())
    }

    @Test fun triggerAndStopRecordDistinctTaskPhasesWithoutStartingNetwork() = runTest {
        val vm = ChatViewModel(app, gateway, store, scope = backgroundScope)
        assertTrue(vm.triggerAgent("test"))
        val running = vm.uiState.value.activeSession.taskStatus
        vm.stopAgent()
        assertEquals(TaskStatus.RUNNING, running)
        assertEquals(TaskStatus.CANCELLED, vm.uiState.value.activeSession.taskStatus)
        advanceTimeBy(3000)
        assertEquals(TaskStatus.CANCELLED, store.load()!!.sessions.single().taskStatus)
    }

    @Test fun missingCredentialEndsTheTaskInFailedState() = runBlocking {
        val lifecycle = CoroutineScope(Dispatchers.Default)
        try {
            gateway.updatePreferences { it.apiKey = "" }
            val vm = ChatViewModel(app, gateway, store, scope = lifecycle, ioDispatcher = Dispatchers.IO)
            assertTrue(vm.triggerAgent("test"))
            val done = withTimeout(5000) { vm.uiState.first { it.isTaskCompleted } }
            assertTrue(!done.agentState.errorMessage.isNullOrBlank())
            assertEquals(TaskStatus.FAILED, done.activeSession.taskStatus)
        } finally {
            lifecycle.cancel()
        }
    }

    @Test fun approvalMovesFromWaitingToRunningWithoutPublishingAnyDecisionOnDisk() = runTest {
        val vm = ChatViewModel(app, gateway, store, scope = backgroundScope, approvalWaitTimeoutMs = 0)
        val decision = async(start = CoroutineStart.UNDISPATCHED) {
            gateway.onRequireConfirmation!!.invoke("clock", "check", RiskAssessment())
        }
        val waiting = vm.uiState.value.activeSession.taskStatus
        vm.rejectPending()
        runCurrent()
        assertFalse(decision.await())
        assertEquals(TaskStatus.WAITING_APPROVAL, waiting)
        assertEquals(TaskStatus.RUNNING, vm.uiState.value.activeSession.taskStatus)
    }

    @Test fun deletingTheLastSessionDoesNotRetainASecondCopyOnDisk() = runTest {
        val vm = ChatViewModel(app, gateway, store, scope = backgroundScope)
        val id = vm.uiState.value.activeSessionId
        advanceTimeBy(3000)
        vm.deleteSession(id)
        advanceTimeBy(3000)
        val sessions = store.load()!!.sessions
        assertFalse(sessions.any { it.id == id })
        assertEquals(1, sessions.size)
    }
}

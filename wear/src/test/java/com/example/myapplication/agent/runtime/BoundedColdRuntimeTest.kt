package com.example.myapplication.agent.runtime

import com.example.myapplication.agent.AgentDisplayPreferences
import com.example.myapplication.agent.AgentExecutionState
import com.example.myapplication.agent.AgentGateway
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.AgentRole
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.ToolDefinition
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.agent.session.SessionStore
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BoundedColdRuntimeTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun coldRuntimeNeverResumesThreeInterruptedTasksOrWritesReviewTextIntoCompactionHistory() = runTest {
        val path = File(tmp.root, "sessions.txt")
        val prompt = "历史片段\n".repeat(150)
        val original = List(3) { n ->
            ChatSession(
                id = "session-$n", title = "任务 $n", createdAt = n.toLong(),
                conversationBlocks = listOf(ConversationBlock.Text("owner-review:fixture-$n:zh",
                    "评审进行中\n仅供参考的异步评审 n=$n", isStreaming = true)),
                history = List(120) { ChatMessage(AgentRole.USER, "$it: $prompt") },
                taskStatus = if (n == 0) TaskStatus.RUNNING else TaskStatus.WAITING_APPROVAL,
            )
        }
        SessionStore(path).save(original, "session-0").getOrThrow()
        var sends = 0
        var compactions = 0
        fun gateway(): AgentGateway = object : AgentGateway {
            private var history = emptyList<ChatMessage>()
            override var onRequireConfirmation: (suspend (String, String, RiskAssessment) -> Boolean)? = null
            override var onReasoningEffortIgnored: (() -> Unit)? = null
            override suspend fun send(prompt: String, existingBlocks: List<ConversationBlock>,
                onStateUpdate: (AgentExecutionState) -> Unit) { sends++ }
            override fun stop() = Unit
            override fun clearSession() = Unit
            override fun loadSession(history: List<ChatMessage>) { this.history = history }
            override fun snapshotHistory() = history
            override fun updatePreferences(update: (AgentPreferences) -> Unit) = Unit
            override fun registeredTools() = emptyList<ToolDefinition>()
            override fun clearLongTermMemory() = Unit
            override fun memoryFactCount() = 0
            override suspend fun compactNow(): Boolean {
                compactions++
                assertFalse(history.any { it.content.orEmpty().contains("仅供参考的异步评审") })
                history = history.takeLast(2)
                return true
            }
        }
        val store = SessionStore(path)
        val owner = AgentRuntime(store, ::gateway, scope = backgroundScope,
            displayPreferences = { AgentDisplayPreferences(sessionRetentionDays = 0) })
        try {
            val cold = owner.state.value
            assertEquals(3, cold.sessions.size)
            assertTrue(cold.sessions.all { it.taskStatus == TaskStatus.INTERRUPTED })
            assertFalse(cold.hasActiveTasks)
            assertEquals(0, cold.waitingApprovalCount)
            assertFalse(owner.approveTask("session-1", "old-approval"))
            assertTrue(owner.compactSession("session-0"))
            assertEquals(1, compactions)
        } finally {
            owner.shutdown()
        }
        val restored = SessionStore(path).load()!!
        assertEquals(3, restored.sessions.size)
        assertEquals(listOf(2, 120, 120), restored.sessions.map { it.history.size })
        for ((index, session) in restored.sessions.withIndex()) {
            val text = session.conversationBlocks.single() as ConversationBlock.Text
            assertFalse(text.isStreaming)
            assertTrue(text.content.contains("仅供参考的异步评审 n=$index"))
            assertFalse(session.history.any { it.content.orEmpty().contains("仅供参考的异步评审") })
        }
        assertEquals(0, sends)
    }
}

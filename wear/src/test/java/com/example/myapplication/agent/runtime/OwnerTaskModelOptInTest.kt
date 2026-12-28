package com.example.myapplication.agent.runtime

import com.example.myapplication.agent.AgentExecutionState
import com.example.myapplication.agent.AgentGateway
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ToolDefinition
import com.example.myapplication.agent.broker.TaskModelOptIn
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.contract.RiskAssessment
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OwnerTaskModelOptInTest {
    @Test fun capabilityIsDeliveredOnlyToTheExplicitlyApprovedTurn() = runTest {
        val observed = mutableListOf<Set<String>?>()
        val gateway = object : AgentGateway {
            override var onRequireConfirmation: (suspend (String, String, RiskAssessment) -> Boolean)? = null
            override var onReasoningEffortIgnored: (() -> Unit)? = null
            override suspend fun send(
                prompt: String,
                existingBlocks: List<ConversationBlock>,
                onStateUpdate: (AgentExecutionState) -> Unit
            ) {
                observed += currentCoroutineContext()[TaskModelOptIn]?.profileIds
                onStateUpdate(AgentExecutionState(prompt = prompt, isFinished = true))
            }
            override fun stop() {}
            override fun clearSession() {}
            override fun loadSession(history: List<ChatMessage>) {}
            override fun snapshotHistory(): List<ChatMessage> = emptyList()
            override fun updatePreferences(update: (AgentPreferences) -> Unit) {}
            override fun registeredTools(): List<ToolDefinition> = emptyList()
            override fun clearLongTermMemory() {}
            override fun memoryFactCount(): Int = 0
        }
        val owner = AgentRuntime(null, { gateway }, scope = backgroundScope)
        try {
            val id = owner.state.value.activeSessionId
            val selected = mutableSetOf("alpha", "beta")
            val optIn = TaskModelOptIn(selected, loopback = false)
            selected += "changed"
            assertTrue(owner.startTaskWithModels(id, "owner selected", optIn))
            assertFalse(owner.startTaskWithModels(id, "conflicting turn", optIn))
            runCurrent()
            assertTrue(owner.startTask(id, "ordinary"))
            runCurrent()
            assertEquals(listOf(setOf("alpha", "beta"), null), observed)
        } finally {
            owner.shutdown()
        }
    }
}

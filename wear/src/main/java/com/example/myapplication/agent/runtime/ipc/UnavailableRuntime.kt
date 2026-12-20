package com.example.myapplication.agent.runtime.ipc

import com.example.myapplication.agent.AgentDisplayPreferences
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.ToolDefinition
import com.example.myapplication.agent.runtime.AgentRuntimeSnapshot
import com.example.myapplication.agent.runtime.RuntimeController
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A previous owner still holds the disk lease; fail closed, never duel for the session index. */
internal object UnavailableRuntime : RuntimeController {
    override val acceptsCalls = false
    private val placeholder = ChatSession(id = "unavailable", title = "KRONO", conversationBlocks = emptyList())
    override val state = MutableStateFlow(AgentRuntimeSnapshot(listOf(placeholder), placeholder.id, emptyMap())).asStateFlow()
    override fun startTask(sessionId: String, prompt: String, imageDataUrls: List<String>) = false
    override fun stopTask(sessionId: String) = Unit
    override fun approveTask(sessionId: String, requestId: String) = false
    override fun approveTaskAndRemember(sessionId: String, requestId: String) = false
    override fun rejectTask(sessionId: String, requestId: String) = false
    override fun switchSession(sessionId: String) = false
    override fun createSession(title: String): ChatSession = error("Runtime owner unavailable")
    override fun deleteSession(sessionId: String) = Unit
    override suspend fun compactSession(sessionId: String) = false
    override suspend fun pruneExpiredSessionsAsync(currentTimeMs: Long) = Unit
    override fun displayPreferencesSnapshot() = AgentDisplayPreferences()
    override fun updatePreferencesBlock(update: (AgentPreferences) -> Unit) = Unit
    override fun registeredTools() = emptyList<ToolDefinition>()
    override fun clearLongTermMemory() = Unit
    override fun memoryFactCount() = 0
}

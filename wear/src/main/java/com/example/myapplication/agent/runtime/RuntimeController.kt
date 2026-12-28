package com.example.myapplication.agent.runtime

import com.example.myapplication.agent.AgentDisplayPreferences
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.ToolDefinition
import kotlinx.coroutines.flow.StateFlow

/** Common local client contract. Only the current owner persists sessions and resolves approvals. */
interface RuntimeController {
    val state: StateFlow<AgentRuntimeSnapshot>
    val acceptsCalls: Boolean get() = true
    val requiresAsyncCommands: Boolean get() = false

    fun startTask(sessionId: String, prompt: String, imageDataUrls: List<String> = emptyList()): Boolean
    fun stopTask(sessionId: String)
    fun approveTask(sessionId: String, requestId: String): Boolean
    fun approveTaskAndRemember(sessionId: String, requestId: String): Boolean
    fun rejectTask(sessionId: String, requestId: String): Boolean
    fun switchSession(sessionId: String): Boolean
    suspend fun historyPage(offset: Int): RuntimeHistoryPage? =
        RuntimeHistoryPaging.fromSessions(state.value.sessions, offset)
    suspend fun historySearch(query: String, offset: Int): RuntimeHistoryPage? {
        val snapshot = state.value
        return RuntimeHistoryPaging.search(snapshot.sessions, query, offset, snapshot.activeSessionId)
    }
    suspend fun openHistorySession(sessionId: String): Boolean = switchSession(sessionId)
    fun createSession(title: String = "新对话"): ChatSession
    fun deleteSession(sessionId: String)
    suspend fun compactSession(sessionId: String): Boolean
    suspend fun pruneExpiredSessionsAsync(currentTimeMs: Long)
    fun displayPreferencesSnapshot(): AgentDisplayPreferences
    fun updatePreferencesBlock(update: (AgentPreferences) -> Unit)
    fun registeredTools(): List<ToolDefinition>
    fun clearLongTermMemory()
    fun memoryFactCount(): Int
}

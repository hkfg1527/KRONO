package com.example.myapplication.presentation

import com.example.myapplication.agent.AgentExecutionState
import com.example.myapplication.agent.AgentGateway
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.agent.runtime.AgentRuntime
import com.example.myapplication.agent.runtime.AgentRunIdentity
import com.example.myapplication.agent.runtime.InvocationObservation
import com.example.myapplication.agent.runtime.RuntimeController
import com.example.myapplication.agent.session.SessionStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Adapts the old callback-based single gateway. The same AgentRuntime still owns task
 * epochs, approvals, session state and persistence. Only the legacy UI switches by
 * stopping its prior task; process-owned runtimes continue work across switches.
 */
internal class LegacyGatewayRuntime private constructor(
    private val bridge: LegacyGatewayBridge,
    private val core: AgentRuntime,
    private val ioDispatcher: CoroutineDispatcher,
    sessionStore: SessionStore?,
) : RuntimeController by core {
    constructor(gateway: AgentGateway, store: SessionStore?, scope: CoroutineScope,
        ioDispatcher: CoroutineDispatcher, approvalTimeoutMs: Long, collapseMs: Long
    ) : this(LegacyGatewayBridge(gateway, scope), store, scope, ioDispatcher, approvalTimeoutMs, collapseMs)

    private constructor(bridge: LegacyGatewayBridge, store: SessionStore?, scope: CoroutineScope,
        ioDispatcher: CoroutineDispatcher, approvalTimeoutMs: Long, collapseMs: Long
    ) : this(bridge, AgentRuntime(
        sessionStore = store,
        gatewayFactory = bridge::newSlot,
        displayPreferences = bridge.gateway::displayPreferences,
        updatePreferences = bridge.gateway::updatePreferences,
        rememberKeyProvider = ApprovalRememberPolicy::keyOf,
        scope = scope,
        ioDispatcher = ioDispatcher,
        approvalWaitTimeoutMs = approvalTimeoutMs,
        approvalCollapseMs = collapseMs,
        initialSessionPrompt = DEFAULT_SESSION_PROMPT,
        maxConcurrentTasks = { 1 },
        legacySingleGateway = true,
    ), ioDispatcher, store)

    var visibleBlocksForStop: (String) -> List<ConversationBlock>? = { null }

    var onSnapshot: () -> Unit
        get() = bridge.onSnapshot
        set(value) { bridge.onSnapshot = value }

    init {
        bridge.fallbackApproval = { tool, _, risk -> core.legacyApproval(tool, risk, bridge.onSnapshot) }
        bridge.gateway.onRequireConfirmation = bridge.fallbackApproval
        if (sessionStore != null) bridge.loadForPresentation(state.value.activeSession.history)
    }

    override fun stopTask(sessionId: String) {
        if (state.value.tasks[sessionId]?.isApprovalCollapsing != true) {
            cancelSession(sessionId, alwaysStop = true)
        }
    }

    override fun switchSession(sessionId: String): Boolean {
        val selected = state.value.sessions.firstOrNull { it.id == sessionId } ?: return false
        if (state.value.activeSessionId != sessionId) {
            cancelSession(state.value.activeSessionId, alwaysStop = false)
            bridge.loadForPresentation(selected.history)
        }
        return core.switchSession(sessionId)
    }

    override suspend fun openHistorySession(sessionId: String): Boolean {
        val before = state.value
        if (!core.openHistorySession(sessionId)) return false
        val current = state.value
        if (current.activeSessionId != sessionId) return false
        if (before.activeSessionId != sessionId) {
            cancelSession(before.activeSessionId, alwaysStop = false)
            bridge.loadForPresentation(current.activeSession.history)
        }
        return true
    }

    fun createAndSelect(): Boolean {
        cancelSession(state.value.activeSessionId, alwaysStop = false)
        bridge.clearForPresentation()
        return core.switchSession(core.createSession().id)
    }

    override fun deleteSession(sessionId: String) {
        val before = state.value
        if (before.sessions.none { it.id == sessionId }) return
        core.deleteSession(sessionId)
        if (sessionId == before.activeSessionId) {
            if (before.sessions.size == 1) bridge.clearForPresentation()
            else bridge.loadForPresentation(state.value.activeSession.history)
        }
    }

    private fun cancelSession(id: String, alwaysStop: Boolean) =
        core.cancelLegacySession(id, alwaysStop, visibleBlocksForStop(id))

    fun close() {
        bridge.detach()
        cancelSession(state.value.activeSessionId, alwaysStop = true)
        visibleBlocksForStop = { null }
        // Legacy ownership ends with the ViewModel, without making teardown write on
        // the main thread. This tiny independent scope ends after the final flush.
        CoroutineScope(ioDispatcher).launch { core.shutdown() }
    }
}

private class LegacyGatewayBridge(val gateway: AgentGateway, private val scope: CoroutineScope) {
    private val io = Mutex()
    @Volatile private var leased: Slot? = null
    @Volatile private var detached = false
    @Volatile var onSnapshot: () -> Unit = {}
    var fallbackApproval: (suspend (String, String, RiskAssessment) -> Boolean)? = null

    fun newSlot(): AgentGateway = Slot()

    fun loadForPresentation(history: List<ChatMessage>) = afterCurrentTurn { gateway.loadSession(history) }
    fun clearForPresentation() = afterCurrentTurn { gateway.clearSession() }

    private fun afterCurrentTurn(action: () -> Unit) {
        if (io.tryLock()) {
            try { action() } finally { io.unlock() }
        } else {
            // Queue behind cancellation cleanup before a subsequently submitted turn.
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                io.withLock { if (!detached) action() }
            }
        }
    }

    fun detach() {
        detached = true
        onSnapshot = {}
        gateway.onRequireConfirmation = null
        gateway.onReasoningEffortIgnored = null
    }

    private inner class Slot : AgentGateway by gateway {
        private var history: List<ChatMessage> = emptyList()
        override var onRequireConfirmation: (suspend (String, String, RiskAssessment) -> Boolean)? = null
        override var onReasoningEffortIgnored: (() -> Unit)? = null

        override fun loadSession(history: List<ChatMessage>) { this.history = history }

        override suspend fun send(prompt: String, existingBlocks: List<ConversationBlock>,
            onStateUpdate: (AgentExecutionState) -> Unit) = send(prompt, existingBlocks, emptyList(), onStateUpdate)

        override suspend fun send(prompt: String, existingBlocks: List<ConversationBlock>,
            imageDataUrls: List<String>, onStateUpdate: (AgentExecutionState) -> Unit) {
            sendInternal(null, prompt, existingBlocks, imageDataUrls, onStateUpdate) {}
        }

        private suspend fun sendInternal(
            identity: AgentRunIdentity?,
            prompt: String,
            existingBlocks: List<ConversationBlock>,
            imageDataUrls: List<String>,
            onStateUpdate: (AgentExecutionState) -> Unit,
            onInvocationObservation: (InvocationObservation) -> Unit,
        ) {
            io.withLock {
                if (detached) return
                val terminal = CompletableDeferred<Unit>()
                leased = this
                gateway.onRequireConfirmation = onRequireConfirmation
                gateway.onReasoningEffortIgnored = onReasoningEffortIgnored
                try {
                    gateway.loadSession(history)
                    val callback: (AgentExecutionState) -> Unit = { state ->
                            onStateUpdate(state)
                            onSnapshot()
                            if (state.isFinished) terminal.complete(Unit)
                        }
                    if (identity == null) gateway.send(prompt, existingBlocks, imageDataUrls, callback)
                    else gateway.send(identity, prompt, existingBlocks, imageDataUrls, callback,
                        onInvocationObservation)
                    // Older gateways may return before their stream's last callback.
                    // Keep the kernel round live until that callback (or cancellation).
                    terminal.await()
                } finally {
                    gateway.onRequireConfirmation = if (detached) null else fallbackApproval
                    gateway.onReasoningEffortIgnored = null
                    leased = null
                }
            }
        }

        /**
         * AgentRuntime now calls the identity/observer overload. Kotlin interface
         * delegation would otherwise dispatch those overloads directly to the
         * shared legacy gateway, bypassing this Slot's terminal fence and mutex.
         * Route both forms through the Slot-owned adapter so the runtime keeps the
         * task live until the legacy callback publishes its terminal state.
         */
        override suspend fun send(
            identity: AgentRunIdentity,
            prompt: String,
            existingBlocks: List<ConversationBlock>,
            imageDataUrls: List<String>,
            onStateUpdate: (AgentExecutionState) -> Unit,
        ) = sendInternal(identity, prompt, existingBlocks, imageDataUrls, onStateUpdate) {}

        override suspend fun send(
            identity: AgentRunIdentity,
            prompt: String,
            existingBlocks: List<ConversationBlock>,
            imageDataUrls: List<String>,
            onStateUpdate: (AgentExecutionState) -> Unit,
            onInvocationObservation: (InvocationObservation) -> Unit,
        ) = sendInternal(identity, prompt, existingBlocks, imageDataUrls, onStateUpdate, onInvocationObservation)

        override suspend fun compactNow(): Boolean = io.withLock {
            gateway.loadSession(history)
            gateway.compactNow()
        }

        override fun stop() {
            val current = leased
            if (current == null || current === this) gateway.stop()
        }

        override fun closeSession() = Unit // one shared gateway, not a per-session resource
    }
}

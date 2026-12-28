package com.example.myapplication.agent

import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.agent.runtime.AgentRunIdentity
import com.example.myapplication.agent.runtime.InvocationObservation

/**
 * Agent 能力入口契约：UI 层只依赖这一层，不直接持有调度引擎。
 * 每个方法都与 [AgentDispatcher] 的现有签名一一对应，不做任何加工，
 * 因此风险闸门、审批挂起、工具执行与流式回调顺序全部留在引擎内部。
 */
interface AgentGateway {
    /** 审批挂起函数：返回 true 为允许，false 为拒绝。与 AgentDispatcher.onRequireConfirmation 同义。 */
    var onRequireConfirmation: (suspend (toolName: String, actionText: String, risk: RiskAssessment) -> Boolean)?

    /** 供应商不支持 reasoning_effort 时的回调：引擎已去掉字段重试，上层负责提示。 */
    var onReasoningEffortIgnored: (() -> Unit)?

    /** 发送用户指令并驱动多轮交错流回调；终态通过 [onStateUpdate] 的 isFinished 告知。 */
    suspend fun send(
        prompt: String,
        existingBlocks: List<ConversationBlock>,
        onStateUpdate: (AgentExecutionState) -> Unit
    )

    suspend fun send(
        prompt: String,
        existingBlocks: List<ConversationBlock>,
        imageDataUrls: List<String>,
        onStateUpdate: (AgentExecutionState) -> Unit
    ) = send(prompt, existingBlocks, onStateUpdate)

    /** A runtime-owned run identity; legacy gateway adapters keep source compatibility. */
    suspend fun send(
        identity: AgentRunIdentity,
        prompt: String,
        existingBlocks: List<ConversationBlock>,
        imageDataUrls: List<String>,
        onStateUpdate: (AgentExecutionState) -> Unit,
    ) = send(prompt, existingBlocks, imageDataUrls, onStateUpdate)

    /** Observer-aware extension retained as a separate overload for old gateway fakes. */
    suspend fun send(
        identity: AgentRunIdentity,
        prompt: String,
        existingBlocks: List<ConversationBlock>,
        imageDataUrls: List<String>,
        onStateUpdate: (AgentExecutionState) -> Unit,
        onInvocationObservation: (InvocationObservation) -> Unit,
    ) = send(identity, prompt, existingBlocks, imageDataUrls, onStateUpdate)

    /** 取消当前执行（引擎内的 isCancelled 闸门）。 */
    fun stop()

    /** Release resources owned by a deleted session, including detached shell jobs. */
    fun closeSession() = Unit

    /** 重置当前会话的上下文（重新装载 system 记忆头）。 */
    fun clearSession()

    /** 载入某个会话的历史消息。 */
    fun loadSession(history: List<ChatMessage>)

    /** 当前引擎上下文快照（持久化到会话记录时使用）。 */
    fun snapshotHistory(): List<ChatMessage>

    /** 手动触发一次上下文压缩（供右翼快捷菜单调用）。 */
    suspend fun compactNow(): Boolean = false

    /** 偏好写入的唯一入口：lambda 直接在真实 AgentPreferences 上生效。 */
    fun updatePreferences(update: (AgentPreferences) -> Unit)

    /**
     * 展示与出向语音的只读快照（紧凑模式 / 自动播报 / 边说边显示）。
     * 默认实现给出"全关"，测试替身不必实现就能编译。
     */
    fun displayPreferences(): AgentDisplayPreferences = AgentDisplayPreferences()

    /** 当前已注册的工具定义。 */
    fun registeredTools(): List<ToolDefinition>

    /** 清空长记忆。 */
    fun clearLongTermMemory()

    /** 长记忆条数。 */
    fun memoryFactCount(): Int
}

/**
 * [AgentGateway] 的唯一实现：把调用原样转交给 [AgentDispatcher]。
 * 这里刻意不含任何业务分支——一旦此处出现 if/else，就说明业务语义被改动了。
 */
class AgentRepository(
    private val dispatcher: AgentDispatcher,
    private val preferences: AgentPreferences
) : AgentGateway {

    override var onRequireConfirmation: (suspend (toolName: String, actionText: String, risk: RiskAssessment) -> Boolean)?
        get() = dispatcher.onRequireConfirmation
        set(value) {
            dispatcher.onRequireConfirmation = value
        }

    override var onReasoningEffortIgnored: (() -> Unit)?
        get() = dispatcher.onReasoningEffortIgnored
        set(value) {
            dispatcher.onReasoningEffortIgnored = value
        }

    override suspend fun send(
        prompt: String,
        existingBlocks: List<ConversationBlock>,
        onStateUpdate: (AgentExecutionState) -> Unit
    ) = dispatcher.executeUserPrompt(
        prompt = prompt,
        existingBlocks = existingBlocks,
        onStateUpdate = onStateUpdate
    )

    override suspend fun send(
        prompt: String,
        existingBlocks: List<ConversationBlock>,
        imageDataUrls: List<String>,
        onStateUpdate: (AgentExecutionState) -> Unit
    ) = dispatcher.executeUserPrompt(
        prompt = prompt,
        existingBlocks = existingBlocks,
        imageDataUrls = imageDataUrls,
        onStateUpdate = onStateUpdate
    )

    override suspend fun send(
        identity: AgentRunIdentity,
        prompt: String,
        existingBlocks: List<ConversationBlock>,
        imageDataUrls: List<String>,
        onStateUpdate: (AgentExecutionState) -> Unit,
        onInvocationObservation: (InvocationObservation) -> Unit,
    ) = dispatcher.executeUserPrompt(
        prompt = prompt,
        existingBlocks = existingBlocks,
        imageDataUrls = imageDataUrls,
        runIdentity = identity,
        onStateUpdate = onStateUpdate,
        invocationObserver = onInvocationObservation,
    )

    override fun stop() = dispatcher.cancelCurrentExecution()

    override fun closeSession() = dispatcher.closeSession()

    override fun clearSession() = dispatcher.resetConversation()

    override fun loadSession(history: List<ChatMessage>) = dispatcher.loadConversationHistory(history)

    override fun snapshotHistory(): List<ChatMessage> = dispatcher.getConversationHistory()

    override suspend fun compactNow(): Boolean = dispatcher.compactNow()

    override fun updatePreferences(update: (AgentPreferences) -> Unit) = update(preferences)

    override fun displayPreferences(): AgentDisplayPreferences = AgentDisplayPreferences(
        compactMode = preferences.compactMode,
        autoSpeakReplies = preferences.autoSpeakReplies,
        asrLiveTranscript = preferences.asrLiveTranscript,
        streamEmitIntervalMs = preferences.streamEmitIntervalMs,
        streamEmitChars = preferences.streamEmitChars,
        ttsSpeechRate = preferences.ttsSpeechRate,
        ttsVolume = preferences.ttsVolume,
        ttsQueueMode = preferences.ttsQueueMode,
        visionEnabled = preferences.visionEnabled,
        showThoughtChain = preferences.showThoughtChain,
        autoExpandThought = preferences.autoExpandThought,
        foldThought = preferences.foldThought,
        sessionRetentionDays = preferences.sessionRetentionDays,
        ttsInterruptMode = preferences.ttsInterruptMode,
    )

    override fun registeredTools(): List<ToolDefinition> = dispatcher.getRegisteredTools()

    override fun clearLongTermMemory() = dispatcher.clearLongTermMemory()

    override fun memoryFactCount(): Int = dispatcher.getMemoryFactCount()
}

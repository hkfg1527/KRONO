package com.example.myapplication.agent

import com.example.myapplication.agent.toolbox.DailyPages

import com.example.myapplication.presentation.ErrorMessage

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import com.example.myapplication.R
import com.example.myapplication.agent.net.NetworkGate
import com.example.myapplication.agent.broker.BrokerProfile
import com.example.myapplication.agent.broker.ModelAccessFailure
import com.example.myapplication.agent.broker.ProfileModelTransport
import com.example.myapplication.agent.broker.TaskModelAccess
import com.example.myapplication.agent.broker.TaskModelOptIn
import com.example.myapplication.agent.workspace.TaskWorkspaceContext
import com.example.myapplication.agent.context.dispatch.DispatchContextProjection
import com.example.myapplication.agent.context.dispatch.FolioEvidenceScanLimitException
import com.example.myapplication.agent.context.dispatch.FolioEvidenceSelector
import com.example.myapplication.agent.runtime.HarnessEvent
import com.example.myapplication.agent.runtime.HarnessEventKind
import com.example.myapplication.agent.runtime.HarnessEventLog
import com.example.myapplication.agent.runtime.HarnessStopReason
import com.example.myapplication.agent.runtime.HarnessToolOutcome
import com.example.myapplication.agent.runtime.InvocationObservation
import com.example.myapplication.agent.runtime.DurableHarnessEventRecorder
import com.example.myapplication.agent.runtime.AgentRunIdentity
import com.example.myapplication.agent.runtime.DelegationIdentity
import com.example.myapplication.agent.runtime.RunLoopLimits
import com.example.myapplication.agent.runtime.RunLoopPolicy
import com.example.myapplication.agent.runtime.RunLoopSnapshot
import com.example.myapplication.agent.runtime.RunStopReason
import com.example.myapplication.agent.runtime.ToolInvocationContextElement
import com.example.myapplication.agent.profile.ExecutionProfileContext
import com.example.myapplication.agent.profile.ProfileSnapshot
import com.example.myapplication.agent.broker.ModelUpstream
import com.example.myapplication.agent.broker.ReviewStatus
import com.example.myapplication.agent.broker.withReviewReport
import com.example.myapplication.presentation.ui.settings.DiagnosticLogBuffer
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.agent.contract.RiskLevel
import com.example.myapplication.agent.contract.SecurityGuardrail
import com.example.myapplication.agent.contract.SecurityMode
import com.example.myapplication.agent.privilege.PrivilegeManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.Reader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * 穿戴原生交错流 Agent 调度引擎
 * 1. 宿主原生 Wear OS 契约注入与长记忆持久化锁定
 * 2. 支持交错流：先说再调、边说边调、调后反思 (中间 content 实时流式上屏)
 * 3. 动态三级安全护栏审查 (硬黑名单、严格确认 3s 倒计时锁、风险后果说明) + AI 风险等级分级闸门
 * 4. 彻底免疫孤立 tool_call 导致的 HTTP 400 自愈中枢
 */
class AgentDispatcher internal constructor(
    private val context: Context,
    private val toolRegistry: AgentToolRegistry,
    private val preferences: AgentPreferences,
    /**
     * 特权层：run_shell 与自写工具都从这里拿到 root / Shizuku / 本进程三条后端。
     * 同进程的控制台和任务复用一个后端会话。
     */
    private val privilege: PrivilegeManager,
    private val brokerTransport: ModelUpstream,
) {
    constructor(context: Context, toolRegistry: AgentToolRegistry, preferences: AgentPreferences,
        privilege: PrivilegeManager = RuntimeDependencies.from(context).privilege,
    ) : this(context, toolRegistry, preferences, privilege, ProfileModelTransport::send)

    private val TAG = "AgentDispatcher"
    private val memory = RuntimeDependencies.from(context).memory

    /** Narrow, metadata-only lifecycle ledger for the top-level API loop. */
    internal val harnessEventLog = HarnessEventLog()
    /** Parent invocation IDs whose direct child tool was durably closed before dispatch. */
    private val preDispatchCancelledDelegations = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private val historyLock = Any()
    private val sessionGeneration = AtomicLong(0L)
    /** Monotonic content revision guarded by [historyLock], stable across read-only model turns. */
    private var historyRevision: Long = 0L

    /**
     * 会话系统提示词的装配闸门：记忆集合变了才重装（见 [SessionSystemPrompt]）。
     * 两个回调读的都是"现读"值，因此 remember_fact 与结构化条目写入后，下一次 sync 就能看见新内容。
     */
    private val sessionPrompt = SessionSystemPrompt(
        revision = {
            val activePresetPrompt = PromptPresetPolicy.resolveActivePrompt(
                preferences.promptPresetsJson,
                preferences.activePromptPresetId
            )
            memoryPromptRevision(
                enabled = preferences.memoryEnabled,
                notes = if (preferences.memoryEnabled) memory.longTermNotes else "",
                replyStyle = preferences.replyStyle,
                customSystemPrompt = preferences.customSystemPrompt,
                activePreset = "${preferences.activePromptPresetId.trim()}:$activePresetPrompt"
            )
        },
        assemble = { composeSystemPrompt() }
    )

    private inline fun <T> withHistoryLock(block: () -> T): T = synchronized(historyLock) { block() }

    private inline fun mutateTurnHistory(turnGeneration: Long, block: () -> Unit): Boolean =
        synchronized(historyLock) {
            if (sessionGeneration.get() != turnGeneration) return@synchronized false
            val previousSize = conversationHistory.size
            val previousTail = conversationHistory.lastOrNull()
            block()
            if (conversationHistory.size != previousSize || conversationHistory.lastOrNull() !== previousTail) {
                historyRevision++
            }
            true
        }

    private val guardrail = SecurityGuardrail()
    private val conversationHistory = mutableListOf<ChatMessage>()
    // 手势动作的执行点：按键层只入队，副作用统一在这里落地（见 GestureRuntime.applyDrained）
    private val gestureRuntime = GestureRuntime(preferences)

    // 审批挂起函数：返回 true 为允许，false 为拒绝。参数包含工具名、动作说明、风险评估
    var onRequireConfirmation: (suspend (toolName: String, actionText: String, risk: RiskAssessment) -> Boolean)? = null

    // 供应商拒收 reasoning_effort 并已去掉该字段重试：上层据此提示"该模型已忽略推理努力"
    var onReasoningEffortIgnored: (() -> Unit)? = null

    @Volatile
    private var isCancelled = false

    /**
     * 当前在途的流式连接。
     *
     * 取消时要靠它把阻塞的 `readLine()` 打断（见 [cancelCurrentExecution]）；
     * 主链路每次开连接都会写这里、`finally` 里清空。
     */
    @Volatile
    private var activeConnection: HttpURLConnection? = null
    private val activeConnections = java.util.Collections.synchronizedSet(HashSet<HttpURLConnection>())

    private fun registerConnection(conn: HttpURLConnection) {
        activeConnections.add(conn)
    }

    private fun unregisterConnection(conn: HttpURLConnection?) {
        if (conn != null) activeConnections.remove(conn)
    }

    private val activeModelAccess = AtomicReference<TaskModelAccess?>(null)

    // The expiry callback and owner detach are serialized: a late watchdog from one
    // send cannot disconnect a successor started on the same dispatcher.
    private val modelLifecycleLock = Any()

    private fun detachModelAccess(): TaskModelAccess? =
        synchronized(modelLifecycleLock) { activeModelAccess.getAndSet(null) }

    private class TaskBudgetElement(
        val budget: TaskBudget,
        val shareMainModelCalls: Boolean,
        // Main turns have a separate absolute deadline. Child admission keeps
        // its existing first-child-start timing and reads TaskBudget.deadlineMs.
        val shareMainModelTime: Boolean = false,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<TaskBudgetElement>
    }

    private class RunIdentityElement(val identity: AgentRunIdentity) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<RunIdentityElement>
    }

    /** Durable Harness sink for nested-agent tool calls, scoped to one task. */
    private fun interface HarnessToolRecorder {
        fun record(
            kind: HarnessEventKind,
            toolName: String,
            outcome: HarnessToolOutcome?,
            invocationId: String,
            delegation: DelegationIdentity?,
        )

        operator fun invoke(
            kind: HarnessEventKind,
            toolName: String,
            outcome: HarnessToolOutcome?,
            invocationId: String,
        ) = record(kind, toolName, outcome, invocationId, null)

        operator fun invoke(
            kind: HarnessEventKind,
            toolName: String,
            outcome: HarnessToolOutcome?,
            invocationId: String,
            delegation: DelegationIdentity?,
        ) = record(kind, toolName, outcome, invocationId, delegation)
    }

    private class HarnessToolRecorderElement(
        val record: HarnessToolRecorder,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<HarnessToolRecorderElement>
    }

    private fun newTaskBudget(
        maxModelCalls: Int = preferences.modelCallBudget,
        profileSnapshot: ProfileSnapshot? = null,
    ) = TaskBudget(
        tools = TaskBudgetCounter(
            minOf(preferences.maxAgentSteps, profileSnapshot?.maxToolAttempts ?: preferences.maxAgentSteps),
            minLimit = 0,
        ),
        subModelCalls = ModelCallBudget(
            minOf(maxModelCalls, profileSnapshot?.maxModelAttempts ?: maxModelCalls),
            preferences.modelRepeatLimit,
            minLimit = 0,
        ),
        modelRunTimeoutSeconds = preferences.modelRunTimeoutSeconds,
        clockMs = android.os.SystemClock::elapsedRealtime
    )

    private suspend fun sharedMainModelBudget(): TaskBudget? =
        coroutineContext[TaskBudgetElement]?.takeIf { it.shareMainModelCalls }?.budget

    private suspend fun parallelToolCallsAllowed(): Boolean =
        preferences.parallelToolCalls &&
            (coroutineContext[ExecutionProfileContext]?.snapshot?.maxParallelTools
                ?: ProfileSnapshot.MAX_TOOL_CONCURRENCY) > 1

    private suspend fun mainModelRemainingMs(): Int =
        coroutineContext[TaskBudgetElement]
            ?.takeIf { it.shareMainModelTime }
            ?.budget
            ?.requireMainModelTime()
            ?: Int.MAX_VALUE

    private fun configuredModelAccess(optIn: TaskModelOptIn, budget: TaskBudget,
        onDispatched: () -> Unit = {},
    ): TaskModelAccess {
        val saved = preferences.providerProfiles().profiles.associateBy { it.id }
        val profiles = optIn.profileIds.map { id ->
            val profile = saved[id] ?: throw ModelAccessFailure("model_not_allowed", 400)
            val keys = (listOf(profile.apiKey) + profile.apiKeys).map(String::trim)
                .filter(String::isNotEmpty).distinct()
            BrokerProfile(profile.id, profile.modelName, profile.baseUrl, keys,
                profile.apiProtocol.trim().lowercase(Locale.ROOT)).also {
                val route = runCatching { ProfileModelTransport.reviewRoute(it) }.getOrNull()
                if (route == null || (optIn.localReview != null && optIn.localReview.expected[id] != route)) {
                    throw ModelAccessFailure("model_not_allowed", 400)
                }
            }
        }
        return TaskModelAccess(
            profiles = profiles, budget = budget, isCancelled = { isCancelled },
            retries = minOf(preferences.requestRetries, optIn.localReview?.retries ?: Int.MAX_VALUE),
            retryDelayMs = preferences.retryBackoffMs.toLong(),
            onDispatched = onDispatched,
            transport = { profile, request, key, timeout, attempt ->
                if (preferences.wifiOnlyRequests && !hasWifiNetwork()) {
                    throw ModelAccessFailure("wifi_required", 503)
                }
                brokerTransport(profile, request, key, timeout, attempt)
            }
        )
    }

    private suspend fun newSubAgentRunner(
        taskBudget: TaskBudget,
        runIdentity: AgentRunIdentity,
        parentInvocationId: String? = null,
    ): SubAgentRunner {
        taskBudget.remainingModelMs() // arm the shared absolute clock at child admission
        val availableTools = { toolRegistry.getToolDefinitions() }
        val recordToolHarness = coroutineContext[HarnessToolRecorderElement]?.record
        val delegationIdentity = parentInvocationId?.let {
            DelegationIdentity.create(runIdentity.runId, it)
        }
        var subAgentTurnOrdinal = 0
        var subAgentCallOrdinal = 0
        return SubAgentRunner(
            requestTurn = { history, tools ->
                subAgentTurnOrdinal += 1
                subAgentCallOrdinal = 0
                requestSubAgentTurn(history, tools, taskBudget)
            },
            clock = taskBudget.clockMs,
            executeTool = { call ->
                val callOrdinal = subAgentCallOrdinal++
                executeSubAgentTool(
                    call, taskBudget, runIdentity, subAgentTurnOrdinal, callOrdinal,
                    recordToolHarness, delegationIdentity,
                )
            },
            availableTools = { toolRegistry.activeDefinitions(baseDefinitions = availableTools()) },
            isCancelled = { isCancelled },
            idleSpinStopAfter = preferences.subagentIdleSpinLimit,
            subagentMaxDepth = preferences.subagentMaxDepth,
            taskToolBudget = taskBudget.tools,
            sharedRemainingMs = taskBudget::remainingModelMs,
            sharedToolClaim = taskBudget.toolDispatch::claim,
        )
    }

    @Volatile
    private var lastPromptTokens: Int = 0

    private fun resolveEffectiveSettings(): EffectiveModelSettings {
        val book = ModelConfigCodec.decode(preferences.modelConfigsJson)
        val config = book.findById(preferences.modelName)
        return EffectiveModelSettings.resolve(
            modelId = preferences.modelName,
            config = config,
            globalTemperature = preferences.temperature.toDouble(),
            globalTopP = preferences.samplingTopP.toDouble(),
            globalMaxOutputTokens = preferences.maxOutputTokens,
            globalReasoningEffort = ReasoningEffort.fromStored(preferences.reasoningEffort)
        )
    }

    init {
        // 工具层要读自写工具账本与记住清单，也要能执行特权命令：在这里一次接好线
        toolRegistry.bindPreferences(preferences)
        toolRegistry.bindShellRunner(PrivilegeShellRunner(privilege))
        toolRegistry.bindAuditLogStore(RuntimeDependencies.from(context).auditLogStore)
        // 记忆仓储同一个实例交给工具层：remember_fact 写的就是下面系统头读到的那份
        toolRegistry.bindMemory(memory)
        // run_subagent 的执行体要用网络层 + 工具执行层，只有调度器具备：把嵌套循环接到工具层上
        val bindSubAgent: suspend (String, String?, Int, String?) -> JSONObject = { task, focus, parentDepth, parentInvocationId ->
            // 直接从注册表发起的独立任务也要限制工具与模型请求。
            val profileSnapshot = coroutineContext[ExecutionProfileContext]?.snapshot
            val taskBudget = coroutineContext[TaskBudgetElement]?.budget
                ?: newTaskBudget(profileSnapshot = profileSnapshot)
            val systemPrompt = buildSubAgentSystemPrompt()
            newSubAgentRunner(
                taskBudget,
                coroutineContext[RunIdentityElement]?.identity ?: AgentRunIdentity.create(ownerEpoch = 0L),
                parentInvocationId,
            ).run(
                parentDepth = parentDepth,
                systemPrompt = systemPrompt,
                task = task,
                focus = focus
            ).toJson()
        }
        toolRegistry.bindSubAgentRunnerWithIdentity(bindSubAgent)
        initSystemMessage()
    }

    /**
     * 取消当前一轮。
     *
     * 光置 `isCancelled` 不够：流式/非流式/子代理/风险说明的 read 都阻塞在 socket 上，
     * 这里同步断开全部在途 HttpURLConnection，让所有阻塞读立刻退出。
     */
    internal fun closeSession() {
        detachModelAccess()?.close()
        toolRegistry.closeShellSession()
    }

    fun cancelCurrentExecution() {
        isCancelled = true
        detachModelAccess()?.close()
        disconnectModelConnections()
    }

    private fun disconnectModelConnections() {
        runCatching { activeConnection?.disconnect() }
        activeConnection = null
        val snapshot = synchronized(activeConnections) { activeConnections.toList() }
        snapshot.forEach { conn -> runCatching { conn.disconnect() } }
        activeConnections.clear()
    }

    fun resetConversation() {
        initSystemMessage()
    }

    private fun buildDynamicTelemetryBlock(): String {
        val isWatch = runCatching {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_WATCH)
        }.getOrDefault(false)
        val hasWearableLibrary = runCatching {
            context.packageManager.systemSharedLibraryNames?.contains("com.google.android.wearable") == true
        }.getOrDefault(false)
        val isRound = runCatching { context.resources.configuration.isScreenRound }.getOrDefault(true)
        val hostShape = HostDeviceDescription.format(
            isWatch = isWatch,
            hasWearableLibrary = hasWearableLibrary,
            isRound = isRound,
            sdkInt = Build.VERSION.SDK_INT,
        )
        return "宿主环境：$hostShape。时间、电量与设备状态属于实时易变信息，需要准确值时请按需调用本轮工具查询，不要预设静态快照。"
    }

    /** 身份 / 能力 / 纪律 / 边界四段放在资源里（values 与 values-zh 各一份），长记忆头与遥测固定在最前面。 */
    private fun composeSystemPrompt(): String = AgentSystemPrompt.compose(
        sections = AgentSystemPrompt.SECTION_RES_IDS.map { resId ->
            runCatching { context.getString(resId) }.getOrDefault("")
        },
        // memoryEnabled 关掉时连记忆头都不拼：长期笔记因此也不会进入上下文
        memoryHeader = MemoryInjection.header(preferences.memoryEnabled, memory.buildSystemMemoryHeader()),
        telemetryBlock = buildDynamicTelemetryBlock(),
        customPrompt = styledCustomPrompt()
    )

    /** 用户自定义提示词、激活预设与回答风格并列；风格只约束表达，不覆盖用户与预设指令。 */
    private fun styledCustomPrompt(): String {
        val style = ReplyStylePolicy.instruction(
            context,
            ReplyStyle.fromStored(preferences.replyStyle)
        )
        val preset = PromptPresetPolicy.resolveActivePrompt(
            preferences.promptPresetsJson,
            preferences.activePromptPresetId
        )
        return listOf(preferences.customSystemPrompt.trim(), preset.trim(), style.trim())
            .filter { it.isNotEmpty() }
            .joinToString("\n\n")
    }

    /**
     * 新会话的系统头：资源段与自定义提示词都可能刚改过，因此强制重装一次。
     * 同一会话内的轮间走 [syncSystemMessageWithMemory]，只在记忆集合变化时重装。
     */
    private fun initSystemMessage() {
        withHistoryLock {
            sessionGeneration.incrementAndGet()
            conversationHistory.clear()
            sessionPrompt.sync(conversationHistory, force = true)
            historyRevision++
        }
    }

    /**
     * 每轮请求前的记忆同步。
     *
     * 系统头原本只在 [initSystemMessage] 装配一次，于是同一会话里 remember_fact 新写进去的
     * 记忆要等重开会话才进上下文 —— 这就是"记忆打开了却什么都没记住"。修订键没变时
     * [SessionSystemPrompt.sync] 直接返回 false，不做任何字符串拼装。
     */
    private fun syncSystemMessageWithMemory() {
        if (withHistoryLock {
                sessionPrompt.sync(conversationHistory).also { changed ->
                    if (changed) historyRevision++
                }
            }) {
            Log.i(TAG, "长期记忆已变化，重建系统提示词")
        }
    }

    internal fun syncSystemPromptNowForTest() = syncSystemMessageWithMemory()

    /** 清空长期记忆和待确认候选，按新会话重建系统头。 */
    fun clearLongTermMemory() {
        memory.clearLongTermMemory()
        initSystemMessage()
    }

    fun getMemoryFactCount(): Int = memory.listEntries().size

    fun getRegisteredTools(): List<ToolDefinition> =
        toolRegistry.currentModelDefinitions(resolveEffectiveSettings().capabilities.supportsToolCall)

    fun getConversationHistory(): List<ChatMessage> = withHistoryLock { conversationHistory.toList() }

    fun loadConversationHistory(history: List<ChatMessage>) {
        withHistoryLock {
            sessionGeneration.incrementAndGet()
            conversationHistory.clear()
            if (history.isEmpty()) {
                sessionPrompt.sync(conversationHistory, force = true)
            } else {
                conversationHistory.addAll(history)
                sessionPrompt.invalidate()
            }
            historyRevision++
        }
    }

    /**
     * 发送用户指令并启动真实多轮 Agent 交错流循环 (支持连贯追加历史对话)
     */
    /** 发送用户指令（可选附带降采样后的图片 data URLs）。 */
    suspend fun executeUserPrompt(
        prompt: String,
        existingBlocks: List<ConversationBlock> = emptyList(),
        onStateUpdate: (AgentExecutionState) -> Unit
    ) = executeUserPrompt(
        prompt = prompt,
        existingBlocks = existingBlocks,
        imageDataUrls = emptyList(),
        onStateUpdate = onStateUpdate,
    )

    /** Compatibility overload retained for callers that pass image data positionally. */
    suspend fun executeUserPrompt(
        prompt: String,
        existingBlocks: List<ConversationBlock> = emptyList(),
        imageDataUrls: List<String>,
        onStateUpdate: (AgentExecutionState) -> Unit,
    ) = executeUserPrompt(
        prompt = prompt,
        existingBlocks = existingBlocks,
        imageDataUrls = imageDataUrls,
        runIdentity = null,
        onStateUpdate = onStateUpdate
    )

    /** Identity-aware overload for runs that do not include image attachments. */
    suspend fun executeUserPrompt(
        prompt: String,
        existingBlocks: List<ConversationBlock> = emptyList(),
        runIdentity: AgentRunIdentity,
        onStateUpdate: (AgentExecutionState) -> Unit,
    ) = executeUserPrompt(
        prompt = prompt,
        existingBlocks = existingBlocks,
        imageDataUrls = emptyList(),
        runIdentity = runIdentity,
        onStateUpdate = onStateUpdate,
        invocationObserver = {},
    )

    /** Observer-aware identity overload; kept separate so old trailing-lambda calls remain source compatible. */
    suspend fun executeUserPrompt(
        prompt: String,
        existingBlocks: List<ConversationBlock> = emptyList(),
        runIdentity: AgentRunIdentity,
        onStateUpdate: (AgentExecutionState) -> Unit,
        invocationObserver: (InvocationObservation) -> Unit,
    ) = executeUserPrompt(
        prompt = prompt,
        existingBlocks = existingBlocks,
        imageDataUrls = emptyList(),
        runIdentity = runIdentity,
        onStateUpdate = onStateUpdate,
        invocationObserver = invocationObserver,
    )

    suspend fun executeUserPrompt(
        prompt: String,
        existingBlocks: List<ConversationBlock> = emptyList(),
        imageDataUrls: List<String>,
        runIdentity: AgentRunIdentity?,
        onStateUpdate: (AgentExecutionState) -> Unit,
        invocationObserver: (InvocationObservation) -> Unit = {},
    ) = withContext(Dispatchers.IO) {
        isCancelled = false
        val identity = runIdentity ?: AgentRunIdentity.create(ownerEpoch = 0L)
        val harnessTaskId = identity.requestId
        // HarnessEventLog keeps a process-local cursor across runs. Start a recorder at the
        // current ring cursor so its contiguous-source contract remains valid while the durable
        // store scopes identities by runId.
        val harnessEventRecorder = RuntimeDependencies.from(context)
            .createHarnessEventRecorder(harnessEventLog.checkpoint().nextCursor)
        var terminalEvent: HarnessEvent? = null
        fun harness(kind: HarnessEventKind, reason: HarnessStopReason? = null, code: String? = null) {
            // Tool names and model-derived labels are untrusted. Keep the event ledger
            // metadata-only and satisfy its bounded detail-code contract without ever
            // allowing arbitrary model text to abort the execution loop.
            val safeCode = code?.takeIf { HARNESS_DETAIL_CODE.matches(it) } ?: code?.let { "invalid_code" }
            val event = harnessEventLog.append(harnessTaskId, kind, reason, safeCode,
                runId = identity.runId, ownerEpoch = identity.ownerEpoch)
            harnessEventRecorder.record(event)
            if (kind == HarnessEventKind.TASK_STOPPED || kind == HarnessEventKind.TASK_FAILED) {
                terminalEvent = event
            }
        }
        harness(HarnessEventKind.TASK_STARTED)
        val attachedCount = imageDataUrls.size
        val initialBlocks = existingBlocks.toMutableList().apply {
            add(
                ConversationBlock.Text(
                    // The durable user turn and its terminal checkpoint share one opaque ID.
                    id = harnessTaskId,
                    content = prompt,
                    isUser = true,
                    imageCount = attachedCount
                )
            )
        }

        var state = AgentExecutionState(
            prompt = prompt,
            thoughtChain = "正在自主规划...",
            conversationBlocks = initialBlocks,
            isThinking = true
        )
        onStateUpdate(state)

        val effective = resolveEffectiveSettings()
        val attachmentError = validateImageAttachmentGate(
            imageCount = attachedCount,
            visionEnabled = preferences.visionEnabled,
            supportsVision = effective.capabilities.supportsVision
        )
        if (attachmentError != null) {
            val errorBlock = ConversationBlock.Text(
                id = UUID.randomUUID().toString(),
                content = attachmentError
            )
            state = state.copy(
                isThinking = false,
                isFinished = true,
                errorMessage = attachmentError,
                conversationBlocks = initialBlocks + errorBlock
            )
            harness(HarnessEventKind.TASK_FAILED, HarnessStopReason.ERROR, "invalid_image_attachment")
            onStateUpdate(state.copy(terminalEvent = terminalEvent))
            return@withContext
        }

        val optIn = coroutineContext[TaskModelOptIn]
        if (optIn != null) {
            val controlledUpdate: (AgentExecutionState) -> Unit = { update ->
                if (update.isFinished && terminalEvent == null) {
                    val failed = update.errorMessage != null
                    harness(
                        if (failed) HarnessEventKind.TASK_FAILED else HarnessEventKind.TASK_STOPPED,
                        if (failed) HarnessStopReason.ERROR else HarnessStopReason.COMPLETED,
                        if (failed) "controlled_task_failed" else "controlled_task_completed",
                    )
                }
                onStateUpdate(if (update.isFinished) update.copy(terminalEvent = terminalEvent) else update)
            }
            try {
                when {
                    optIn.loopback -> controlledUpdate(
                        controlledTaskResult(state, CONTROLLED_TASK_UNAVAILABLE, failed = true),
                    )
                    optIn.localReview != null -> executeOwnerReview(prompt, optIn, state, controlledUpdate)
                    else -> executeControlledTask(optIn, state, controlledUpdate)
                }
            } catch (cancelled: CancellationException) {
                harness(HarnessEventKind.TASK_STOPPED, HarnessStopReason.CANCELLED, "cancelled")
                throw cancelled
            }
            return@withContext
        }
        if (preferences.apiKey.isBlank()) {
            val errorBlock = ConversationBlock.Text(
                id = UUID.randomUUID().toString(),
                content = "未配置 API Key，请按住底栏上滑或点击右副键进入设置填入密钥。"
            )
            state = state.copy(
                isThinking = false,
                isFinished = true,
                errorMessage = "未配置 API Key",
                conversationBlocks = initialBlocks + errorBlock
            )
            harness(HarnessEventKind.TASK_FAILED, HarnessStopReason.ERROR, "missing_api_key")
            onStateUpdate(state.copy(terminalEvent = terminalEvent))
            return@withContext
        }

        val (turnGeneration, userTurnIndex, pendingUserMessage) = withHistoryLock {
            val gen = sessionGeneration.get()
            val idx = conversationHistory.size
            val msg = ChatMessage(
                role = AgentRole.USER,
                content = prompt,
                imageDataUrls = imageDataUrls,
                imageCount = attachedCount
            )
            conversationHistory.add(msg)
            historyRevision++
            Triple(gen, idx, msg)
        }

        // 空闲时按下的手势只能在这里结算：整批 drain 清空队列，其中的终止被丢弃 ——
        // 此刻还没有任务可终止，拿上一次按键去打断刚起来的任务就是误伤；
        // 切模型 / 忘掉清单则在第一次请求之前生效，于是本任务的第一个请求就用新模型。
        gestureRuntime.applyDrained(GestureRequestQueue.drain())

        val profileSnapshot = coroutineContext[ExecutionProfileContext]?.snapshot
        val taskBudget = newTaskBudget(profileSnapshot = profileSnapshot)
        // 主模型、重试、风险旁白和子代理必须共用同一个物理调用额度；否则
        // modelCallBudget 只限制子代理，普通多轮主循环仍可无限开新连接。
        val recordDurableToolHarness = HarnessToolRecorder { kind, toolName, outcome, invocationId, delegation ->
                val safeCode = toolName.takeIf { HARNESS_DETAIL_CODE.matches(it) } ?: "invalid_code"
                val event = harnessEventLog.append(
                    taskId = harnessTaskId,
                    kind = kind,
                    detailCode = safeCode,
                    toolOutcome = outcome,
                    invocationId = invocationId,
                    runId = identity.runId,
                    ownerEpoch = identity.ownerEpoch,
                    delegationId = delegation?.delegationId,
                    parentInvocationId = delegation?.parentInvocationId,
                )
                val storedHarnessEvent = harnessEventRecorder.record(event)
                val receiptCursor = if (kind == HarnessEventKind.TOOL_RESULT_RECORDED) {
                    RuntimeDependencies.from(context).auditLogStore
                        .findToolInvocation(identity.runId, invocationId)
                        .getOrNull()
                        ?.receipt
                        ?.receiptCursor
                } else null
                invocationObserver(
                    InvocationObservation(
                        runId = identity.runId,
                        requestId = identity.requestId,
                        ownerEpoch = identity.ownerEpoch,
                        invocationId = invocationId,
                        toolName = toolName,
                        phase = if (kind == HarnessEventKind.TOOL_REQUESTED) {
                            InvocationObservation.Phase.REQUESTED
                        } else {
                            InvocationObservation.Phase.RESULT_RECORDED
                        },
                        outcome = outcome,
                        harnessStoreCursor = storedHarnessEvent.cursor,
                        receiptCursor = receiptCursor,
                    ),
                )
            }
        withContext(
            TaskBudgetElement(taskBudget, shareMainModelCalls = true, shareMainModelTime = true) +
                RunIdentityElement(identity) + HarnessToolRecorderElement(recordDurableToolHarness)
        ) {
            executeInterleavedApiLoop(
                initialState = state,
                turnGeneration = turnGeneration,
                userTurnIndex = userTurnIndex,
                pendingUserMessage = pendingUserMessage,
                taskBudget = taskBudget,
                runIdentity = identity,
                recordHarness = ::harness,
                recordToolHarness = recordDurableToolHarness,
                onStateUpdate = { update ->
                    onStateUpdate(if (update.isFinished) update.copy(terminalEvent = terminalEvent) else update)
                }
            )
        }
    }

    private val CONTROLLED_TASK_UNAVAILABLE = "受控任务未完成：本地执行或模型授权不可用。"

    // No installed archive, model output, IPC input or prompt can choose a worker.
    // This branch accepts only a compiled, owner-bound peer and never opens a listener.
    private suspend fun executeControlledTask(
        optIn: TaskModelOptIn,
        state: AgentExecutionState,
        onStateUpdate: (AgentExecutionState) -> Unit
    ) {
        val worker = optIn.controlledWorker
        val workspace = coroutineContext[TaskWorkspaceContext]?.lease
        if (worker == null || workspace == null) {
            onStateUpdate(controlledTaskResult(state, CONTROLLED_TASK_UNAVAILABLE, failed = true))
            return
        }
        val budget = newTaskBudget(profileSnapshot = coroutineContext[ExecutionProfileContext]?.snapshot)
        var access: TaskModelAccess? = null
        val finished = try {
            val created = configuredModelAccess(optIn, budget)
            access = created
            synchronized(modelLifecycleLock) {
                if (isCancelled || !activeModelAccess.compareAndSet(null, created)) {
                    throw CancellationException("cancelled")
                }
            }
            created.activate(loopback = false) {
                synchronized(modelLifecycleLock) {
                    if (activeModelAccess.get() === created) disconnectModelConnections()
                }
            }
            coroutineContext.ensureActive()
            created.handoffToControlledWorker(workspace, worker)
            coroutineContext.ensureActive()
            if (isCancelled) throw CancellationException("cancelled")
            true
        } catch (cancelled: CancellationException) {
            // An expired lease cancels the peer, not the owner task. A user stop,
            // on the other hand, cancels the actual owner and must stay cancelled.
            coroutineContext.ensureActive()
            if (isCancelled) throw cancelled
            false
        } catch (_: Exception) {
            false
        } finally {
            access?.let {
                synchronized(modelLifecycleLock) { activeModelAccess.compareAndSet(it, null) }
                it.close()
            }
        }
        onStateUpdate(controlledTaskResult(state, if (finished) "受控任务已完成。" else CONTROLLED_TASK_UNAVAILABLE,
            failed = !finished).copy(modelAttempts = budget.dispatches.snapshot()))
    }

    private fun controlledTaskResult(
        state: AgentExecutionState, message: String, failed: Boolean
    ): AgentExecutionState = state.copy(
        isThinking = false, isFinished = true, errorMessage = message.takeIf { failed },
        conversationBlocks = state.conversationBlocks +
            ConversationBlock.Text(id = UUID.randomUUID().toString(), content = message)
    )

    /** This owner-only branch never writes either the prompt or quotations to model history. */
    private suspend fun executeOwnerReview(prompt: String, optIn: TaskModelOptIn, seed: AgentExecutionState,
        onStateUpdate: (AgentExecutionState) -> Unit,
    ) {
        val review = checkNotNull(optIn.localReview)
        val progress = checkNotNull(optIn.reviewProgress)
        val profileSnapshot = coroutineContext[ExecutionProfileContext]?.snapshot
        val budget = newTaskBudget(
            minOf(preferences.modelCallBudget, review.maxCalls),
            profileSnapshot = profileSnapshot,
        )
        var access: TaskModelAccess? = null
        fun emit(block: ConversationBlock.Text, failed: Boolean = false) {
            val done = !block.isStreaming
            onStateUpdate(seed.copy(isThinking = !done, isFinished = done,
                errorMessage = block.content.lineSequence().firstOrNull().takeIf { failed },
                modelAttempts = if (done) budget.dispatches.snapshot() else null,
                conversationBlocks = seed.conversationBlocks.withReviewReport(block)))
        }
        if (optIn.requireWorkspace && coroutineContext[TaskWorkspaceContext] == null) {
            emit(progress.workspaceUnavailable(), failed = true)
            return
        }
        emit(progress.snapshot())
        try {
            val opened = configuredModelAccess(optIn, budget) {
                emit(progress.dispatched())
            }
            access = opened
            synchronized(modelLifecycleLock) {
                if (isCancelled || !activeModelAccess.compareAndSet(null, opened)) throw CancellationException("cancelled")
            }
            opened.activate(loopback = false, onExpiry = {})
            val reviews = opened.collaborate(prompt, review.reviewers, review.rounds) { answer ->
                val label = opened.scrub(review.labels[answer.profileId].orEmpty())
                emit(progress.accept(label, answer.text))
            }
            val summary = review.synthesizer?.let { opened.synthesizeReview(prompt, it, reviews) }
            coroutineContext.ensureActive()
            if (isCancelled) throw CancellationException("cancelled")
            emit(progress.finish(ReviewStatus.COMPLETED, summary))
        } catch (cancelled: CancellationException) {
            // Runtime owns stop/cancellation and snapshots the same typed progress.
            throw cancelled
        } catch (failure: Exception) {
            val limited = failure is ModelCallRejected &&
                failure.errorType in setOf(StepBudgetGate.ERROR_MODEL_CALL_BUDGET_EXCEEDED,
                    StepBudgetGate.ERROR_MODEL_REPEAT_LIMIT_EXCEEDED)
            emit(progress.finishFailure(limited), failed = true)
        } finally {
            access?.let {
                synchronized(modelLifecycleLock) { activeModelAccess.compareAndSet(it, null) }
                it.close()
            }
        }
    }

    /**
     * 真实网络 API 循环调用回路 (放开上下文上限，自主决策完成为止)
     *
     * 轮数没有上限：主人要求工具轮数不再卡在 5 轮，原来的 `val maxTurns = 5` +
     * `for (turn in 1..maxTurns)` 硬上限已整体删除。防烧电不靠轮数，靠四条真实退出路径：
     * 1) cancelCurrentExecution() 置位 isCancelled → while 条件立刻为 false；
     * 2) 模型不再返回 tool_calls → 走下面的"自主收口"分支 return；
     * 3) 网络 / 解析异常 → turnResult.isFailure 分支 return；
     * 4) AgentLoopPolicy：连续 40 轮工具注入一次"立即总结"提示（只提示、不硬中断），
     *    同一份调用连续重复则先提示、第 5 次才收口——那是空转，不是轮数上限。
     */
    private suspend fun executeInterleavedApiLoop(
        initialState: AgentExecutionState,
        turnGeneration: Long,
        userTurnIndex: Int,
        pendingUserMessage: ChatMessage,
        taskBudget: TaskBudget,
        runIdentity: AgentRunIdentity,
        recordHarness: (HarnessEventKind, HarnessStopReason?, String?) -> Unit,
        recordToolHarness: HarnessToolRecorder,
        onStateUpdate: (AgentExecutionState) -> Unit
    ) {
        var currentState = initialState
        val blocks = currentState.conversationBlocks.toMutableList()
        val receipts = ToolTurnReceipts()
        fun publish(state: AgentExecutionState) {
            val summary = if (state.isFinished) receipts.incompleteSummary() else null
            val receiptState = if (state.isFinished) state.copy(modelAttempts = taskBudget.dispatches.snapshot()) else state
            if (summary == null) onStateUpdate(receiptState)
            else onStateUpdate(receiptState.copy(
                errorMessage = state.errorMessage ?: "有工具未完成或结果未确认",
                // Keep the durable receipt summary adjacent to the tool turn,
                // while preserving the terminal assistant explanation as the
                // last conversational block. Appending the summary after a
                // stop explanation made the UI and callers mistake the status
                // card for the final answer.
                conversationBlocks = listOf(
                    ConversationBlock.Text("tool-receipts:$turnGeneration", summary)
                ) + state.conversationBlocks,
            ))
        }
        // 轮数由步数预算硬熔断闸门与取消 / 无工具 / 异常 / 空转检测共同收敛
        var turn = 0
        var consecutiveToolTurns = 0
        var energyHintInjected = false
        var spinNudgeSignature: String? = null
        val spinDetector = IdleSpinDetector(preferences.idleSpinStopAfter)
        val initialProfileToolLimit = coroutineContext[ExecutionProfileContext]?.snapshot?.maxToolAttempts
        val initialMaxSteps = minOf(
            preferences.maxAgentSteps,
            initialProfileToolLimit ?: preferences.maxAgentSteps,
        ).coerceAtLeast(0)
        val clockNowAtStart = taskBudget.clockMs()
        val remainingMainMs = taskBudget.remainingMainModelMs()
        val deadlineAtMs = if (clockNowAtStart >= 0L && remainingMainMs > Long.MAX_VALUE - clockNowAtStart) {
            Long.MAX_VALUE
        } else {
            clockNowAtStart + remainingMainMs
        }
        val runLoopPolicy = RunLoopPolicy(
            limits = RunLoopLimits(
                maxSteps = initialMaxSteps,
                deadlineAtMs = deadlineAtMs,
                idleSpinLimit = preferences.idleSpinStopAfter,
            ),
            idleSpinDetector = spinDetector,
        )
        fun recordNotRunInvocations(calls: List<ToolCall>, firstCallOrdinal: Int = 0) {
            calls.forEachIndexed { index, pendingCall ->
                val invocationId = durableInvocationId(
                    runIdentity,
                    turn,
                    firstCallOrdinal + index,
                    pendingCall,
                )
                recordToolHarness(HarnessEventKind.TOOL_REQUESTED, pendingCall.name, null, invocationId)
                recordToolHarness(
                    HarnessEventKind.TOOL_RESULT_RECORDED,
                    pendingCall.name,
                    HarnessToolOutcome.NOT_RUN,
                    invocationId,
                )
                receipts.record(pendingCall.name, ToolTurnReceipts.Outcome.NOT_RUN)
            }
        }

        while (!isCancelled && sessionGeneration.get() == turnGeneration) {
            val profileToolLimit = coroutineContext[ExecutionProfileContext]?.snapshot?.maxToolAttempts
            val configuredMaxSteps = minOf(preferences.maxAgentSteps, profileToolLimit ?: preferences.maxAgentSteps)
            val maxSteps = configuredMaxSteps.coerceAtLeast(0)
            val loopDecision = runLoopPolicy.evaluateBeforeStep(
                RunLoopSnapshot(
                    stepsUsed = turn,
                    consecutiveFailures = runLoopPolicy.consecutiveFailures,
                    idleSpinRepeats = runLoopPolicy.idleSpinRepeats,
                    cancelled = isCancelled,
                    budgetExhausted = maxSteps == 0 ||
                        (maxSteps != initialMaxSteps && StepBudgetGate.check(turn, maxSteps) == StepBudgetDecision.HALT),
                    nowMs = taskBudget.clockMs(),
                )
            )
            if (!loopDecision.shouldContinue) {
                val (harnessStop, detailCode, haltText) = when (loopDecision.stopReason) {
                    RunStopReason.CANCELLED -> Triple(HarnessStopReason.CANCELLED, "cancelled", null)
                    RunStopReason.DEADLINE_EXCEEDED -> Triple(
                        HarnessStopReason.BUDGET_EXHAUSTED,
                        RunStopReason.DEADLINE_EXCEEDED.wire,
                        "已超过本次任务时限",
                    )
                    RunStopReason.BUDGET_EXHAUSTED -> Triple(
                        HarnessStopReason.BUDGET_EXHAUSTED,
                        StepBudgetGate.ERROR_TOOL_BUDGET_EXCEEDED,
                        if (maxSteps == 0) "已达到最大步数限制 (0/0)" else StepBudgetGate.haltMessage(turn, maxSteps),
                    )
                    RunStopReason.IDLE_SPIN -> Triple(
                        HarnessStopReason.DUPLICATE_SPIN,
                        "duplicate_spin",
                        "同一调用已连续重复 ${preferences.idleSpinStopAfter} 次，已自动停止以避免空转。",
                    )
                    RunStopReason.REPEAT_FAILURE -> Triple(
                        HarnessStopReason.ERROR,
                        RunStopReason.REPEAT_FAILURE.wire,
                        "连续工具失败次数已达上限 (${runLoopPolicy.consecutiveFailures}/${runLoopPolicy.effectiveMaxConsecutiveFailures})，已停止。",
                    )
                    RunStopReason.APPROVAL_REQUIRED -> Triple(
                        HarnessStopReason.APPROVAL_REQUIRED,
                        RunStopReason.APPROVAL_REQUIRED.wire,
                        null,
                    )
                    RunStopReason.VERIFICATION_FAILED -> Triple(
                        HarnessStopReason.ERROR,
                        RunStopReason.VERIFICATION_FAILED.wire,
                        null,
                    )
                    RunStopReason.COMPLETED, null -> Triple(
                        HarnessStopReason.COMPLETED,
                        RunStopReason.COMPLETED.wire,
                        null,
                    )
                }
                recordHarness(HarnessEventKind.TASK_STOPPED, harnessStop, detailCode)
                if (haltText != null) {
                    Log.w(TAG, haltText)
                    blocks.add(ConversationBlock.Text(id = UUID.randomUUID().toString(), content = haltText))
                    mutateTurnHistory(turnGeneration) {
                        conversationHistory.add(ChatMessage(role = AgentRole.ASSISTANT, content = haltText))
                    }
                }
                currentState = currentState.copy(
                    isThinking = false,
                    isExecutingTool = false,
                    isFinished = true,
                    conversationBlocks = blocks.toList()
                )
                publish(currentState)
                return
            }

            turn += 1

            recordHarness(HarnessEventKind.MODEL_TURN_STARTED, null, "turn_$turn")

            currentState = currentState.copy(isThinking = true)
            publish(currentState)

            val turnResult = streamChatCompletions(
                blocks = blocks,
                runIdentity = runIdentity,
                currentStateProvider = { currentState },
                onStateUpdate = { newState ->
                    currentState = newState
                    publish(currentState)
                }
            )

            if (turnResult.isFailure) {
                mutateTurnHistory(turnGeneration) {
                    val trackedIdx = if (
                        userTurnIndex in conversationHistory.indices &&
                        conversationHistory[userTurnIndex] === pendingUserMessage
                    ) {
                        userTurnIndex
                    } else {
                        conversationHistory.lastIndexOf(pendingUserMessage)
                    }
                    if (trackedIdx >= 0) {
                        rollbackUnsentUserTurn(conversationHistory, trackedIdx)
                    }
                }

                val ex = turnResult.exceptionOrNull()
                if (isCancelled || ex is CancellationException) {
                    recordHarness(HarnessEventKind.TASK_STOPPED, HarnessStopReason.CANCELLED, "model_cancelled")
                    currentState = currentState.copy(
                        isThinking = false,
                        isExecutingTool = false,
                        isFinished = true
                    )
                    publish(currentState)
                    return
                }
                val err = ex?.message ?: "网络通信异常"
                recordHarness(HarnessEventKind.TASK_FAILED, HarnessStopReason.ERROR, "model_request_failed")
                Log.e(TAG, "API 调用失败 (第 $turn 轮): $err")
                // 只说人话：err 里是 provider 的原始 JSON，绝不进气泡（映射规则见 ErrorMessage）
                val errorBlock = ConversationBlock.Text(
                    id = UUID.randomUUID().toString(),
                    content = ErrorMessage.display(err)
                )
                currentState = currentState.copy(
                    isThinking = false,
                    isFinished = true,
                    errorMessage = err,
                    conversationBlocks = blocks + errorBlock
                )
                publish(currentState)
                return
            }

            val modelTurn = turnResult.getOrNull()!!
            if (modelTurn.promptTokens > 0) {
                lastPromptTokens = modelTurn.promptTokens
            }
            val content = modelTurn.content
            val reasoningText = modelTurn.reasoning.takeIf { it.isNotBlank() }
            val normalizedCalls = taskBudget.toolDispatch.normalize(modelTurn.toolCalls)
            val currentCalls = normalizedCalls.calls

            // 检查是否有工具调用
            if (currentCalls.isNotEmpty()) {

                val currentSignature = AgentLoopPolicy.signatureOf(currentCalls)
                val spin = runLoopPolicy.recordStep(currentSignature)
                if (spin == IdleSpinDecision.CONTINUE) {
                    spinNudgeSignature = null
                }

                // 将 assistant 的消息记录加入历史（保留 reasoningContent 与 token/finish 元数据）
                mutateTurnHistory(turnGeneration) {
                    conversationHistory.add(
                        ChatMessage(
                            role = AgentRole.ASSISTANT,
                            content = if (content.isNotBlank()) content else null,
                            toolCalls = currentCalls,
                            reasoningContent = reasoningText,
                            promptTokens = modelTurn.promptTokens,
                            completionTokens = modelTurn.completionTokens,
                            finishReason = modelTurn.finishReason
                        )
                    )
                }

                if (spin == IdleSpinDecision.STOP) {
                    recordNotRunInvocations(currentCalls)
                    recordHarness(HarnessEventKind.TASK_STOPPED, HarnessStopReason.DUPLICATE_SPIN, "duplicate_spin")
                    Log.w(
                        TAG,
                        "空转收口：同一份调用连续重复 " + preferences.idleSpinStopAfter + " 次"
                    )
                    handleCancelledTools(currentCalls, turnGeneration)
                    val explainText = "同一调用已连续重复 ${preferences.idleSpinStopAfter} 次，已自动停止以避免空转。"
                    blocks.add(
                        ConversationBlock.Text(
                            id = UUID.randomUUID().toString(),
                            content = explainText
                        )
                    )
                    mutateTurnHistory(turnGeneration) {
                        conversationHistory.add(ChatMessage(role = AgentRole.ASSISTANT, content = explainText))
                    }
                    currentState = currentState.copy(
                        isThinking = false,
                        isExecutingTool = false,
                        isFinished = true,
                        conversationBlocks = blocks.toList()
                    )
                    publish(currentState)
                    return
                }

                // 遍历执行工具
                var budgetExhausted = false
                var budgetHaltText: String? = null
                for ((callIndex, call) in currentCalls.withIndex()) {
                    // 手势 / 侧键绑定的整批动作在这里落地：drain 是取走语义，同一批每个动作只执行一次，
                    // 于是长按停止不会连带把下一个任务在开头就打断；切模型 / 忘掉清单也在这里真正执行，
                    // 否则按键只是把动作投进一个没人消费的队列（假开关）。先执行其余动作、再判终止，
                    // 理由见 GestureRuntime.applyDrained。
                    val gestures = gestureRuntime.applyDrained(GestureRequestQueue.drain())
                    if (isCancelled || gestures.stopTurn || sessionGeneration.get() != turnGeneration) {
                        val pendingCalls = currentCalls.drop(callIndex)
                        recordNotRunInvocations(pendingCalls, firstCallOrdinal = callIndex)
                        recordHarness(HarnessEventKind.TASK_STOPPED, HarnessStopReason.CANCELLED, "tool_cancelled")
                        handleCancelledTools(pendingCalls, turnGeneration)
                        currentState = currentState.copy(
                            isThinking = false,
                            isExecutingTool = false,
                            isFinished = true
                        )
                        publish(currentState)
                        return
                    }

                    val invocationId = durableInvocationId(runIdentity, turn, callIndex, call)
                    recordToolHarness(HarnessEventKind.TOOL_REQUESTED, call.name, null, invocationId)
                    val duplicate = taskBudget.toolDispatch.claim(call,
                        ambiguousId = call.id in normalizedCalls.conflictingIds,
                        syntheticId = modelTurn.syntheticToolIds)
                    if (duplicate != null) {
                        recordHarness(HarnessEventKind.TOOL_REQUESTED, null, "duplicate_call")
                        recordToolHarness(
                            HarnessEventKind.TOOL_RESULT_RECORDED,
                            call.name,
                            HarnessToolOutcome.DECLINED,
                            invocationId,
                        )
                        receipts.record(call.name, ToolTurnReceipts.Outcome.DECLINED)
                        toolRegistry.recordDenial(call)
                        mutateTurnHistory(turnGeneration) {
                            conversationHistory.add(call.notExecuted(ToolDispatchLedger.refusal(duplicate)))
                        }
                        continue
                    }
                    // 安全审查评估
                    val risk = guardrail.assessTool(toolRegistry.policyName(call), call.arguments, preferences.securityMode)
                    // 特权工具（run_shell / 自写工具 / define_tool）绕开通用分级闸门，走下面的强制审批链
                    val forcedApproval = toolRegistry.requiresApprovalAlways(call.name)
                    val shellCommand = toolRegistry.shellCommandOf(call)
                    val rememberedFact = toolRegistry.memoryFactOf(call)
                    // 审批页要显示"到底要记住什么"：长期记忆写入的原文比工具名有用得多
                    val actionDesc = when {
                        !shellCommand.isNullOrBlank() ->
                            "执行 [" + call.name + "] " + ShellPolicy.normalize(shellCommand)
                        rememberedFact.isNotEmpty() -> "记住长期偏好：「" + rememberedFact + "」"
                        else -> "执行 [" + call.name + "]"
                    }

                    // A. 致命黑名单硬拦截：只对普通工具生效。
                    // 特权 shell 工具的危险命令一律走审批页——命令原文要给人看见并当场决定，不能被静默拦死。
                    if (!forcedApproval && risk.isHardBlocked) {
                        recordToolHarness(
                            HarnessEventKind.TOOL_RESULT_RECORDED,
                            call.name,
                            HarnessToolOutcome.DECLINED,
                            invocationId,
                        )
                        receipts.record(call.name, ToolTurnReceipts.Outcome.DECLINED)
                        toolRegistry.recordDenial(call)
                        val blockedMsg = "致命指令已被安全护栏拦截：${risk.riskSummary}"
                        val toolBlock = ConversationBlock.ToolCall(
                            id = UUID.randomUUID().toString(),
                            toolName = call.name,
                            argsJson = call.arguments,
                            resultSummary = blockedMsg,
                            isExecuting = false
                        )
                        blocks.add(toolBlock)
                        mutateTurnHistory(turnGeneration) {
                            conversationHistory.add(call.notExecuted(blockedMsg))
                        }
                        currentState = currentState.copy(conversationBlocks = blocks.toList())
                        publish(currentState)
                        continue
                    }

                    // B. 分级审批闸门。
                    // B1 特权 shell 命令：命令原文进审批页，破坏性命令永远要人批；
                    // B2 define_tool（以及命令为空的 run_shell）：能力面变更与参数错误同样强制审批；
                    // B3 其余工具沿用原分级闸门（AI 风险等级 + 安全模式）。
                    // 沙箱等级先于审批：等级不允许的命令直接挡下，不进审批页（问人也无用）
                    val sandboxBlock = shellCommand?.let { command ->
                        SandboxGate.blockMessage(preferences.sandboxLevel, ShellPolicy.dangerOf(command))
                    }
                    if (sandboxBlock != null) {
                        recordToolHarness(
                            HarnessEventKind.TOOL_RESULT_RECORDED,
                            call.name,
                            HarnessToolOutcome.DECLINED,
                            invocationId,
                        )
                        receipts.record(call.name, ToolTurnReceipts.Outcome.DECLINED)
                        toolRegistry.recordDenial(call)
                        val blockBlock = ConversationBlock.ToolCall(
                            id = UUID.randomUUID().toString(),
                            toolName = call.name,
                            argsJson = call.arguments,
                            resultSummary = sandboxBlock,
                            isExecuting = false
                        )
                        blocks.add(blockBlock)
                        mutateTurnHistory(turnGeneration) {
                            conversationHistory.add(call.notExecuted(sandboxBlock))
                        }
                        currentState = currentState.copy(conversationBlocks = blocks.toList())
                        publish(currentState)
                        continue
                    }

                    val preparedPolicy = toolRegistry.preparedToolPolicy(call)
                    val toolRule = ToolPermissionRule.valueOf(preparedPolicy.rule)
                    // A durable intent must exist before an approval surface is shown. The
                    // permit is consumed exactly once by the identity-aware execution path;
                    // it binds this call to the current run/request/owner epoch and prevents a
                    // process restart or duplicate model turn from replaying the side effect.
                    var durablePermit: PreparedToolInvocationPermit? = null
                    if (toolRule == ToolPermissionRule.DENY) {
                        recordToolHarness(
                            HarnessEventKind.TOOL_RESULT_RECORDED,
                            call.name,
                            HarnessToolOutcome.DECLINED,
                            invocationId,
                        )
                        receipts.record(call.name, ToolTurnReceipts.Outcome.DECLINED)
                        toolRegistry.recordDenial(call)
                        val denyMsg = "工具 [${call.name}] 已被权限规则拒绝"
                        val denyBlock = ConversationBlock.ToolCall(
                            id = UUID.randomUUID().toString(),
                            toolName = call.name,
                            argsJson = call.arguments,
                            resultSummary = denyMsg,
                            isExecuting = false
                        )
                        blocks.add(denyBlock)
                        mutateTurnHistory(turnGeneration) {
                            conversationHistory.add(call.notExecuted(denyMsg))
                        }
                        currentState = currentState.copy(conversationBlocks = blocks.toList())
                        publish(currentState)
                        continue
                    }

                    if (budgetExhausted || taskBudget.tools.isExhausted) {
                        recordHarness(HarnessEventKind.TOOL_REQUESTED, null, StepBudgetGate.ERROR_TOOL_BUDGET_EXCEEDED)
                        recordToolHarness(
                            HarnessEventKind.TOOL_RESULT_RECORDED,
                            call.name,
                            HarnessToolOutcome.NOT_RUN,
                            invocationId,
                        )
                        receipts.record(call.name, ToolTurnReceipts.Outcome.NOT_RUN)
                        val haltMsg = StepBudgetGate.haltMessage(taskBudget.tools.used, taskBudget.tools.limit)
                        budgetExhausted = true
                        budgetHaltText = haltMsg
                        val budgetJson = toolBudgetRefusalJson(haltMsg)
                        val budgetBlock = ConversationBlock.ToolCall(
                            id = UUID.randomUUID().toString(),
                            toolName = call.name,
                            argsJson = call.arguments,
                            resultSummary = haltMsg,
                            isExecuting = false
                        )
                        blocks.add(budgetBlock)
                        mutateTurnHistory(turnGeneration) {
                            conversationHistory.add(call.notExecuted(budgetJson))
                        }
                        currentState = currentState.copy(conversationBlocks = blocks.toList())
                        publish(currentState)
                        continue
                    }

                    val heuristicGate = ApprovalGate.decide(
                        risk,
                        preferences.securityMode,
                        preferences.toolApprovalPolicy
                    )
                    val gate: ApprovalGate.Decision
                    val evaluatedRisk: RiskAssessment
                    val autoAllowNote: String?
                    when {
                        // 特权工具不给规则签字的机会（见 ToolApprovalPolicy）：兜底落到下面的强制审批
                        allowRuleBeatsApproval(toolRule, forcedApproval) -> {
                            evaluatedRisk = risk
                            gate = ApprovalGate.Decision.AUTO_ALLOW
                            autoAllowNote = "权限规则直接放行"
                        }

                        toolRule == ToolPermissionRule.ASK && shellCommand == null -> {
                            evaluatedRisk = if (forcedApproval) forcedApprovalRisk(call.name) else risk
                            gate = ApprovalGate.Decision.REQUIRE_APPROVAL
                            autoAllowNote = null
                        }

                        shellCommand != null -> {
                            val baseRisk = ShellPolicy.assess(shellCommand, preferences.securityMode)
                            val remembered = call.name != "root_diagnose" && ShellPolicy.isRemembered(
                                shellCommand,
                                preferences.rememberedShellCommandList()
                            )
                            gate = ShellPolicy.gate(ShellPolicy.dangerOf(shellCommand), remembered)
                            // 破坏性与已知只读命令用确定性文案（免去额外往返延时），仅高风险/未知动作让 AI 补说明
                            evaluatedRisk = if (
                                gate == ApprovalGate.Decision.REQUIRE_APPROVAL &&
                                baseRisk.aiRiskLevel != RiskLevel.CRITICAL &&
                                baseRisk.aiRiskLevel != RiskLevel.LOW
                            ) {
                                ShellPolicy.enforceRiskFloor(
                                    baseRisk,
                                    applyNarration(call.name, actionDesc, baseRisk)
                                )
                            } else {
                                baseRisk
                            }
                            autoAllowNote = if (gate == ApprovalGate.Decision.AUTO_ALLOW) {
                                Log.i(TAG, "记住清单命中，跳过审批：tool=${call.name} command=$shellCommand")
                                "命中已记住命令，跳过审批"
                            } else {
                                null
                            }
                        }

                        forcedApproval -> {
                            gate = ApprovalGate.Decision.REQUIRE_APPROVAL
                            evaluatedRisk = forcedApprovalRisk(call.name)
                            autoAllowNote = null
                        }

                        heuristicGate == ApprovalGate.Decision.REQUIRE_APPROVAL -> {
                            evaluatedRisk = applyNarration(call.name, actionDesc, risk)
                            gate = ApprovalGate.decide(
                                evaluatedRisk,
                                preferences.securityMode,
                                preferences.toolApprovalPolicy
                            )
                            autoAllowNote = if (gate == ApprovalGate.Decision.AUTO_ALLOW) {
                                Log.i(
                                    TAG,
                                    "分级闸门自动放行：tool=${call.name} level=${evaluatedRisk.aiRiskLevel} mode=${preferences.securityMode}"
                                )
                                buildAutoAllowNote(call.name, actionDesc, evaluatedRisk)
                            } else {
                                null
                            }
                        }

                        else -> {
                            evaluatedRisk = risk
                            gate = heuristicGate
                            autoAllowNote = if (gate == ApprovalGate.Decision.AUTO_ALLOW) {
                                Log.i(
                                    TAG,
                                    "分级闸门自动放行：tool=${call.name} level=${evaluatedRisk.aiRiskLevel} mode=${preferences.securityMode}"
                                )
                                buildAutoAllowNote(call.name, actionDesc, evaluatedRisk)
                            } else {
                                null
                            }
                        }
                    }

                    if (gate == ApprovalGate.Decision.REQUIRE_APPROVAL) {
                        val preparation = toolRegistry.prepareToolInvocation(
                            call = call,
                            prepared = preparedPolicy,
                            runIdentity = runIdentity,
                            invocationId = invocationId,
                            approvalRef = invocationId,
                        )
                        if (preparation is ToolInvocationPreparation.Ready) {
                            durablePermit = preparation.permit
                        } else {
                            val failure = when (preparation) {
                                ToolInvocationPreparation.Unresolved -> "tool_result_unknown"
                                ToolInvocationPreparation.JournalUnavailable -> "tool_execution_journal_unavailable"
                                ToolInvocationPreparation.Conflict -> "tool_invocation_conflict"
                                is ToolInvocationPreparation.PreviouslyRecorded ->
                                    if (preparation.state.receipt?.outcome == ToolInvocationOutcome.UNKNOWN) {
                                        // An earlier UNKNOWN terminal receipt is still recovery
                                        // evidence. Preserve it instead of relabeling the call as
                                        // a clean NOT_RUN duplicate.
                                        "tool_result_unknown"
                                    } else {
                                        "tool_invocation_already_recorded"
                                    }
                                is ToolInvocationPreparation.Rejected -> preparation.errorType
                                else -> "tool_execution_journal_unavailable"
                            }
                            recordToolHarness(
                                HarnessEventKind.TOOL_RESULT_RECORDED,
                                call.name,
                                if (failure == "tool_result_unknown") HarnessToolOutcome.UNKNOWN else HarnessToolOutcome.NOT_RUN,
                                invocationId,
                            )
                            receipts.record(
                                call.name,
                                if (failure == "tool_result_unknown") ToolTurnReceipts.Outcome.UNKNOWN
                                else ToolTurnReceipts.Outcome.NOT_RUN,
                            )
                            mutateTurnHistory(turnGeneration) {
                                conversationHistory.add(call.notExecuted(
                                    JSONObject().put("status", "error").put("error_type", failure)
                                        .put("message", "持久执行意图未准备完成，工具没有执行。").toString()
                                ))
                            }
                            continue
                        }
                        // 触发审批态与红瀑光相变
                        val approvalRisk = approvalDetails(call, evaluatedRisk)
                        currentState = currentState.copy(
                            approvalVisualState = ApprovalVisualState.PENDING_CASCADE,
                            pendingRiskAssessment = approvalRisk
                        )
                        publish(currentState)
                        // 审批回调缺失时**一律拒绝**：曾经默认放行（?: true），而 ChatViewModel
                        // 在 onCleared 里会把它置空 —— 于是 ViewModel 被回收的瞬间，
                        // 正在排队的审批点直接自动通过，含破坏性命令。安全闸门的默认值必须是"关"。
                        val allowed = try {
                            onRequireConfirmation?.invoke(call.name, actionDesc, approvalRisk) ?: false
                        } catch (cancelled: CancellationException) {
                            // Cancellation can arrive while the approval surface is awaiting a
                            // decision. Close the currently requested invocation before letting
                            // structured cancellation escape; otherwise the audit ledger has a
                            // TOOL_REQUESTED without a terminal receipt.
                            val durableClosed = durablePermit?.let {
                                toolRegistry.completePreparedToolInvocation(
                                    it,
                                    ToolInvocationOutcome.NOT_RUN,
                                    "approval-cancelled",
                                )
                            } ?: true
                            val cancellationOutcome = if (durableClosed) {
                                HarnessToolOutcome.NOT_RUN
                            } else {
                                HarnessToolOutcome.UNKNOWN
                            }
                            val cancellationReceiptOutcome = if (durableClosed) {
                                ToolTurnReceipts.Outcome.NOT_RUN
                            } else {
                                ToolTurnReceipts.Outcome.UNKNOWN
                            }
                            recordToolHarness(
                                HarnessEventKind.TOOL_RESULT_RECORDED,
                                call.name,
                                cancellationOutcome,
                                invocationId,
                            )
                            receipts.record(call.name, cancellationReceiptOutcome)
                            if (!durableClosed) {
                                recordHarness(
                                    HarnessEventKind.TASK_FAILED,
                                    HarnessStopReason.RECOVERY_REQUIRED,
                                    "tool_receipt_write_failed",
                                )
                            }
                            val pendingCalls = currentCalls.drop(callIndex + 1)
                            recordNotRunInvocations(pendingCalls, firstCallOrdinal = callIndex + 1)
                            handleCancelledTools(currentCalls.drop(callIndex), turnGeneration)
                            recordHarness(
                                HarnessEventKind.TASK_STOPPED,
                                HarnessStopReason.CANCELLED,
                                "approval_cancelled",
                            )
                            throw cancelled
                        }
                        if (isCancelled || sessionGeneration.get() != turnGeneration) {
                            // The approval surface may return after Stop or a new session has
                            // invalidated this turn.  The intent was already durable, so close it
                            // before leaving; otherwise recovery sees an unresolved invocation
                            // even though no dispatch crossed the executor boundary.  If the
                            // terminal write fails, expose UNKNOWN so the caller cannot mistake
                            // this for a confirmed NOT_RUN outcome.
                            val durableClosed = durablePermit?.let {
                                toolRegistry.completePreparedToolInvocation(
                                    it,
                                    ToolInvocationOutcome.NOT_RUN,
                                    "approval-cancelled-before-dispatch",
                                )
                            } ?: true
                            val cancellationOutcome = if (durableClosed) {
                                HarnessToolOutcome.NOT_RUN
                            } else {
                                HarnessToolOutcome.UNKNOWN
                            }
                            val cancellationReceiptOutcome = if (durableClosed) {
                                ToolTurnReceipts.Outcome.NOT_RUN
                            } else {
                                ToolTurnReceipts.Outcome.UNKNOWN
                            }
                            recordToolHarness(
                                HarnessEventKind.TOOL_RESULT_RECORDED,
                                call.name,
                                cancellationOutcome,
                                invocationId,
                            )
                            receipts.record(call.name, cancellationReceiptOutcome)
                            recordNotRunInvocations(currentCalls.drop(callIndex + 1), firstCallOrdinal = callIndex + 1)
                            recordHarness(HarnessEventKind.TASK_STOPPED, HarnessStopReason.CANCELLED, "approval_cancelled")
                            handleCancelledTools(currentCalls.drop(callIndex), turnGeneration)
                            currentState = currentState.copy(
                                approvalVisualState = ApprovalVisualState.NONE,
                                pendingRiskAssessment = null,
                                isThinking = false,
                                isExecutingTool = false,
                                isFinished = true
                            )
                            publish(currentState)
                            return
                        }

                        if (allowed) {
                            // 批准转绿即刻进入工具执行：仅置位绿脉视觉态，不再阻塞 260ms 延后启动工具
                            currentState = currentState.copy(
                                approvalVisualState = ApprovalVisualState.APPROVED_GREEN,
                                pendingRiskAssessment = null
                            )
                            publish(currentState)
                        } else {
                            // 拒绝退潮：轻量退场后立即落地拒绝气泡
                            // Persist the rejection receipt before the visual ebb animation.
                            // A real coroutine cancellation during the delay must not erase the
                            // already-decided DENY outcome.
                            val durableClosed = durablePermit?.let {
                                toolRegistry.completePreparedToolInvocation(
                                    it,
                                    ToolInvocationOutcome.DECLINED,
                                    "user-declined",
                                )
                            } ?: true
                            val rejectionOutcome = if (durableClosed) {
                                HarnessToolOutcome.DECLINED
                            } else {
                                HarnessToolOutcome.UNKNOWN
                            }
                            val rejectionReceiptOutcome = if (durableClosed) {
                                ToolTurnReceipts.Outcome.DECLINED
                            } else {
                                ToolTurnReceipts.Outcome.UNKNOWN
                            }
                            recordToolHarness(
                                HarnessEventKind.TOOL_RESULT_RECORDED,
                                call.name,
                                rejectionOutcome,
                                invocationId,
                            )
                            receipts.record(call.name, rejectionReceiptOutcome)
                            if (!durableClosed) {
                                recordHarness(
                                    HarnessEventKind.TASK_FAILED,
                                    HarnessStopReason.RECOVERY_REQUIRED,
                                    "tool_receipt_write_failed",
                                )
                                val recoveryJson = JSONObject().apply {
                                    put("status", "error")
                                    put("error_type", "tool_result_unknown")
                                    put("message", "拒绝结果未能持久化，需恢复核对。")
                                }.toString()
                                mutateTurnHistory(turnGeneration) {
                                    conversationHistory.add(call.notExecuted(recoveryJson))
                                }
                                currentState = currentState.copy(
                                    approvalVisualState = ApprovalVisualState.NONE,
                                    pendingRiskAssessment = null,
                                    isThinking = false,
                                    isExecutingTool = false,
                                    isFinished = true,
                                    errorMessage = "tool_result_unknown",
                                )
                                publish(currentState)
                                return
                            }
                            toolRegistry.recordDenial(call)
                            val rejectJson = JSONObject().apply {
                                put("status", "rejected")
                                put("message", "主人已在手腕端拒绝执行此操作")
                            }.toString()
                            mutateTurnHistory(turnGeneration) {
                                conversationHistory.add(call.notExecuted(rejectJson))
                            }

                            currentState = currentState.copy(
                                approvalVisualState = ApprovalVisualState.REJECTED_EBB,
                                pendingRiskAssessment = null
                            )
                            publish(currentState)
                            try {
                                delay(60)
                            } catch (cancelled: CancellationException) {
                                val pendingCalls = currentCalls.drop(callIndex + 1)
                                recordNotRunInvocations(pendingCalls, firstCallOrdinal = callIndex + 1)
                                handleCancelledTools(pendingCalls, turnGeneration)
                                recordHarness(
                                    HarnessEventKind.TASK_STOPPED,
                                    HarnessStopReason.CANCELLED,
                                    "approval_rejected_cancelled",
                                )
                                throw cancelled
                            }
                            currentState = currentState.copy(approvalVisualState = ApprovalVisualState.NONE)
                            publish(currentState)
                            val toolBlock = ConversationBlock.ToolCall(
                                id = UUID.randomUUID().toString(),
                                toolName = call.name,
                                argsJson = call.arguments,
                                resultSummary = "已被主人拒绝取消",
                                isExecuting = false
                            )
                            blocks.add(toolBlock)
                            currentState = currentState.copy(conversationBlocks = blocks.toList())
                            publish(currentState)
                            continue
                        }
                    }

                    // C. 真实执行工具并生成【工具小胶囊】（执行前原子扣减父子共享额度）
                    if (!taskBudget.tools.tryConsume()) {
                        val durableClosed = durablePermit?.let {
                            toolRegistry.completePreparedToolInvocation(
                                it,
                                ToolInvocationOutcome.NOT_RUN,
                                "tool-budget-exhausted",
                            )
                        } ?: true
                        val budgetOutcome = if (durableClosed) {
                            HarnessToolOutcome.NOT_RUN
                        } else {
                            HarnessToolOutcome.UNKNOWN
                        }
                        val budgetReceiptOutcome = if (durableClosed) {
                            ToolTurnReceipts.Outcome.NOT_RUN
                        } else {
                            ToolTurnReceipts.Outcome.UNKNOWN
                        }
                        receipts.record(call.name, budgetReceiptOutcome)
                        recordToolHarness(
                            HarnessEventKind.TOOL_RESULT_RECORDED,
                            call.name,
                            budgetOutcome,
                            invocationId,
                        )
                        if (!durableClosed) {
                            recordHarness(
                                HarnessEventKind.TASK_FAILED,
                                HarnessStopReason.RECOVERY_REQUIRED,
                                "tool_receipt_write_failed",
                            )
                        }
                        val haltMsg = StepBudgetGate.haltMessage(taskBudget.tools.used, taskBudget.tools.limit)
                        budgetExhausted = true
                        budgetHaltText = haltMsg
                        val budgetJson = toolBudgetRefusalJson(haltMsg)
                        val budgetBlock = ConversationBlock.ToolCall(
                            id = UUID.randomUUID().toString(),
                            toolName = call.name,
                            argsJson = call.arguments,
                            resultSummary = haltMsg,
                            isExecuting = false
                        )
                        blocks.add(budgetBlock)
                        mutateTurnHistory(turnGeneration) {
                            conversationHistory.add(call.notExecuted(budgetJson))
                        }
                        currentState = currentState.copy(
                            approvalVisualState = ApprovalVisualState.NONE,
                            conversationBlocks = blocks.toList()
                        )
                        publish(currentState)
                        continue
                    }

                    val toolBlockId = UUID.randomUUID().toString()
                    val executingBlock = ConversationBlock.ToolCall(
                        id = toolBlockId,
                        toolName = call.name,
                        argsJson = call.arguments,
                        resultSummary = autoAllowNote,
                        isExecuting = true
                    )
                    blocks.add(executingBlock)
                    currentState = currentState.copy(
                        isExecutingTool = true,
                        conversationBlocks = blocks.toList()
                    )
                    publish(currentState)

                    val result = try {
                        withContext(ToolInvocationContextElement(invocationId)) {
                            durablePermit?.let { permit ->
                                toolRegistry.executePreparedTool(call, preparedPolicy, permit)
                            } ?: toolRegistry.executePreparedTool(
                                call,
                                preparedPolicy,
                                runIdentity,
                                invocationId,
                                approvalRef = invocationId,
                            )
                        }
                    } catch (cancelled: CancellationException) {
                        // The child marks only a cancellation after its durable intent was
                        // closed before dispatch. Do not infer this from an older NOT_RUN
                        // event in the shared run log: a dispatched sibling may be UNKNOWN.
                        if (preDispatchCancelledDelegations.remove(invocationId)) {
                            recordToolHarness(
                                HarnessEventKind.TOOL_RESULT_RECORDED,
                                call.name,
                                HarnessToolOutcome.NOT_RUN,
                                invocationId,
                            )
                            receipts.record(call.name, ToolTurnReceipts.Outcome.NOT_RUN)
                            val pendingCalls = currentCalls.drop(callIndex + 1)
                            recordNotRunInvocations(pendingCalls, firstCallOrdinal = callIndex + 1)
                            handleCancelledTools(pendingCalls, turnGeneration)
                            recordHarness(
                                HarnessEventKind.TASK_STOPPED,
                                HarnessStopReason.CANCELLED,
                                "subagent_tool_cancelled_before_dispatch",
                            )
                            currentState = currentState.copy(
                                isThinking = false,
                                isExecutingTool = false,
                                isFinished = true,
                            )
                            publish(currentState)
                            return
                        }
                        recordToolHarness(
                            HarnessEventKind.TOOL_RESULT_RECORDED,
                            call.name,
                            HarnessToolOutcome.UNKNOWN,
                            invocationId,
                        )
                        receipts.record(call.name, ToolTurnReceipts.Outcome.UNKNOWN)
                        mutateTurnHistory(turnGeneration) {
                            conversationHistory.add(ChatMessage(AgentRole.TOOL,
                                content = "{\"status\":\"error\",\"error_type\":\"tool_result_unknown\"}",
                                toolCallId = call.id, name = call.name, toolError = true))
                        }
                        val pendingCalls = currentCalls.drop(callIndex + 1)
                        recordNotRunInvocations(pendingCalls, firstCallOrdinal = callIndex + 1)
                        handleCancelledTools(pendingCalls, turnGeneration)
                        recordHarness(
                            HarnessEventKind.TASK_FAILED,
                            HarnessStopReason.RECOVERY_REQUIRED,
                            "tool_result_unknown",
                        )
                        throw cancelled
                    } catch (e: Exception) {
                        Log.e(TAG, "工具执行异常: " + e.javaClass.simpleName)
                        ToolResult(
                            toolCallId = call.id,
                            toolName = call.name,
                            output = JSONObject().apply {
                                put("status", "error")
                                put("error_type", "tool_result_unknown")
                                put("message", "未收到完整工具回执，不能确认结果。")
                            }.toString(),
                            isError = true,
                        )
                    }

                    val receipt = receipts.receipt(result)
                    when (receipt) {
                        ToolTurnReceipts.Outcome.REPORTED_OK -> runLoopPolicy.recordToolOutcome(failed = false)
                        ToolTurnReceipts.Outcome.FAILED -> runLoopPolicy.recordToolOutcome(failed = true)
                        ToolTurnReceipts.Outcome.DECLINED,
                        ToolTurnReceipts.Outcome.UNKNOWN,
                        ToolTurnReceipts.Outcome.NOT_RUN -> Unit
                    }
                    recordToolHarness(
                        HarnessEventKind.TOOL_RESULT_RECORDED,
                        call.name,
                        when (receipt) {
                            ToolTurnReceipts.Outcome.REPORTED_OK -> HarnessToolOutcome.REPORTED_OK
                            ToolTurnReceipts.Outcome.FAILED -> HarnessToolOutcome.FAILED
                            ToolTurnReceipts.Outcome.DECLINED -> HarnessToolOutcome.DECLINED
                            ToolTurnReceipts.Outcome.UNKNOWN -> HarnessToolOutcome.UNKNOWN
                            ToolTurnReceipts.Outcome.NOT_RUN -> HarnessToolOutcome.NOT_RUN
                        },
                        invocationId,
                    )
                    // 清洗并提取精炼摘要
                    val summaryText = extractToolSummary(toolRegistry.policyName(call), result.output)
                    val completedBlockIdx = blocks.indexOfFirst { it.id == toolBlockId }
                    if (completedBlockIdx != -1) {
                        blocks[completedBlockIdx] = ConversationBlock.ToolCall(
                            id = toolBlockId,
                            toolName = call.name,
                            argsJson = call.arguments,
                            resultSummary = listOfNotNull(receipt.takeUnless { it == ToolTurnReceipts.Outcome.REPORTED_OK }?.label, summaryText, autoAllowNote)
                                .joinToString(" · "),
                            isExecuting = false
                        )
                    }

                    mutateTurnHistory(turnGeneration) {
                        conversationHistory.add(
                            ChatMessage(
                                role = AgentRole.TOOL,
                                content = result.output,
                                toolCallId = result.toolCallId,
                                name = result.toolName,
                                toolError = result.isError || receipt != ToolTurnReceipts.Outcome.REPORTED_OK,
                            )
                        )
                    }

                    currentState = currentState.copy(
                        isExecutingTool = false,
                        approvalVisualState = ApprovalVisualState.NONE,
                        conversationBlocks = blocks.toList()
                    )
                    publish(currentState)
                    if (receipt == ToolTurnReceipts.Outcome.UNKNOWN) {
                        val remainder = currentCalls.dropWhile { it.id != call.id }.drop(1)
                        // Keep skipped calls tied to the same durable run/turn/call identity as
                        // every other dispatcher path. A random UUID here breaks replay/audit
                        // correlation precisely when UNKNOWN requires recovery.
                        recordNotRunInvocations(remainder, firstCallOrdinal = callIndex + 1)
                        handleNotRunTools(remainder, turnGeneration)
                        recordHarness(HarnessEventKind.TASK_FAILED, HarnessStopReason.RECOVERY_REQUIRED, "tool_result_unknown")
                        publish(currentState.copy(isThinking = false, isExecutingTool = false, isFinished = true))
                        return
                    }
                    if (call.name == SubAgentPolicy.TOOL_NAME &&
                        result.output.contains(StepBudgetGate.ERROR_TOOL_BUDGET_EXCEEDED)
                    ) {
                        budgetExhausted = true
                        budgetHaltText = StepBudgetGate.haltMessage(taskBudget.tools.used, taskBudget.tools.limit)
                    }
                }

                if (budgetExhausted) {
                    recordHarness(HarnessEventKind.TASK_STOPPED, HarnessStopReason.BUDGET_EXHAUSTED, StepBudgetGate.ERROR_TOOL_BUDGET_EXCEEDED)
                    val haltText = budgetHaltText ?: StepBudgetGate.haltMessage(
                        taskBudget.tools.used,
                        taskBudget.tools.limit
                    )
                    Log.w(TAG, haltText)
                    blocks.add(ConversationBlock.Text(id = UUID.randomUUID().toString(), content = haltText))
                    mutateTurnHistory(turnGeneration) {
                        conversationHistory.add(ChatMessage(role = AgentRole.ASSISTANT, content = haltText))
                    }
                    currentState = currentState.copy(
                        isThinking = false,
                        isExecutingTool = false,
                        isFinished = true,
                        conversationBlocks = blocks.toList()
                    )
                    publish(currentState)
                    return
                }

                if (spin == IdleSpinDecision.NUDGE && spinNudgeSignature != currentSignature) {
                    spinNudgeSignature = currentSignature
                    mutateTurnHistory(turnGeneration) {
                        conversationHistory.add(
                            ChatMessage(
                                role = AgentRole.USER,
                                content = AgentLoopPolicy.idleSpinText(
                                    currentCalls.first().name,
                                    AgentLoopPolicy.IDLE_SPIN_NUDGE_AFTER
                                )
                            )
                        )
                    }
                }
                consecutiveToolTurns += 1
                // 能量保护：连续 40 轮工具只提示一次，不做硬中断（主人要的是无上限，不是 5 轮）
                if (AgentLoopPolicy.shouldInjectEnergyHint(consecutiveToolTurns, energyHintInjected)) {
                    energyHintInjected = true
                    Log.i(TAG, "连续工具轮 " + consecutiveToolTurns + "，注入一次收尾提示")
                    mutateTurnHistory(turnGeneration) {
                        conversationHistory.add(
                            ChatMessage(
                                role = AgentRole.USER,
                                content = AgentLoopPolicy.energyHintText(consecutiveToolTurns)
                            )
                        )
                    }
                }

                // 进入下一轮，将工具结果喂给模型二次反思与自主决策
                delay(150)
            } else {
                // A final assistant message ends generation. It cannot turn a failed
                // tool result into a verified success or authorize another attempt.
                val completion = runLoopPolicy.complete(verificationOk = runLoopPolicy.consecutiveFailures == 0)
                if (completion.stopReason == RunStopReason.VERIFICATION_FAILED) {
                    recordHarness(HarnessEventKind.TASK_FAILED, HarnessStopReason.ERROR, RunStopReason.VERIFICATION_FAILED.wire)
                } else {
                    recordHarness(HarnessEventKind.TASK_STOPPED, HarnessStopReason.COMPLETED, RunStopReason.COMPLETED.wire)
                }
                Log.d(TAG, "第 $turn 轮：模型结束本次任务")
                mutateTurnHistory(turnGeneration) {
                    conversationHistory.add(
                        ChatMessage(
                            role = AgentRole.ASSISTANT,
                            content = content,
                            reasoningContent = reasoningText,
                            promptTokens = modelTurn.promptTokens,
                            completionTokens = modelTurn.completionTokens,
                            finishReason = modelTurn.finishReason
                        )
                    )
                }
                currentState = currentState.copy(
                    isThinking = false,
                    isExecutingTool = false,
                    isFinished = true
                )
                publish(currentState)
                return
            }
        }

        currentState = currentState.copy(
            isThinking = false,
            isExecutingTool = false,
            isFinished = true
        )
        recordHarness(
            HarnessEventKind.TASK_STOPPED,
            if (isCancelled) HarnessStopReason.CANCELLED else HarnessStopReason.RECOVERY_REQUIRED,
            if (isCancelled) "cancelled" else "loop_ended"
        )
        publish(currentState)
    }

    /**
     * 自动放行时的说明：把"调用了什么 / 改了什么"与最坏情况落进会话状态（工具小胶囊），
     * 走启发式而不额外发一次 LLM 请求，只读工具自动放行不该多等一个网络往返。
     */
    private fun buildAutoAllowNote(toolName: String, actionText: String, risk: RiskAssessment): String? {
        val narration = RiskNarrator.fallback(toolName, actionText, risk)
        return listOfNotNull(
            narration.whatItDoes.takeIf { it.isNotBlank() },
            narration.worstCase.takeIf { it.isNotBlank() }?.let { "最坏 $it" }
        ).joinToString(" · ").takeIf { it.isNotBlank() }
    }

    /**
     * define_tool 这类"不执行命令但扩大能力面"的特权动作的固定文案：
     * 不为一次审批多等一轮 AI 定级，审批页也永远有话说。
     */
    private fun forcedApprovalRisk(toolName: String): RiskAssessment {
        val isDefineTool = toolName == ShellPolicy.TOOL_DEFINE_TOOL
        val isMemoryTool = ShellPolicy.isMemoryTool(toolName)
        return RiskAssessment(
            isHardBlocked = false,
            isHighRisk = true,
            riskSummary = when {
                isDefineTool -> "定义新工具：Agent 会获得一个新的可执行入口"
                isMemoryTool -> "写入长期记忆：这条内容之后每一轮都会进系统提示词"
                else -> "特权工具：执行前必须由人放行"
            },
            requireCooldownSeconds = 0,
            whatItDoes = when {
                isDefineTool -> "注册一个带命令模板的新工具"
                isMemoryTool -> "把一条偏好写进长期记忆库"
                else -> "调用特权工具 " + toolName
            },
            worstCase = when {
                isDefineTool -> "新工具会留在工具清单里，之后每次调用都要单独审批"
                isMemoryTool -> "被写进去的内容之后一直生效，也会长期影响后续对话的判断"
                else -> "命令以最高可用权限执行，可能改动系统状态"
            },
            aiRiskLevel = RiskLevel.MEDIUM,
            commandText = "",
            rememberable = false
        )
    }

    /** Show the target on the watch without echoing the file body or URL query. */
    private fun approvalDetails(call: ToolCall, risk: RiskAssessment): RiskAssessment {
        val name = toolRegistry.policyName(call)
        val args = call.parseArgs()
        fun target(field: String) = args.optString(field).filterNot { it.isISOControl() }.take(96)
        val detail = when (name) {
            "fs.write" -> "写入或替换 " + target("path")
            "fs.edit" -> "编辑 " + target("path")
            "fs_copy" -> "复制 " + target("path") + " 到 " + target("target")
            "fs_append" -> "追加到 " + target("path")
            "web_fetch" -> "读取网页 " + runCatching { java.net.URI(args.optString("url")).host }.getOrNull().orEmpty()
            "memory_forget" -> "删除长期记忆 " + target("id")
            "memory_update" -> "修订长期记忆 " + target("id")
            "copy_to_clipboard" -> "将文字复制到手表剪贴板"
            "personal", "plan" -> {
                val area = if (name == "plan") "任务计划" else "个人清单"
                val action = when (args.optString("action")) {
                    "add" -> "添加"
                    "complete" -> "完成"
                    "remove" -> "删除"
                    "reopen" -> "重新打开"
                    else -> "查询"
                }
                "$area · $action " + target("list") + " " + target("id").ifBlank { target("text").take(32) }
            }
            in DailyPages.routes -> "请求打开 " + (DailyPages.target(name, args.optString("page"))?.label ?: "未知页面")
            "calendar_view" -> "打开日历 " + target("date")
            "reminder" -> {
                val action = when (args.optString("action")) {
                    "add" -> "创建"
                    "update" -> "修改"
                    "cancel" -> "取消"
                    "snooze" -> "稍后提醒"
                    else -> "查询"
                }
                val id = target("id").take(24)
                val label = if (args.optString("action") == "snooze") id else target("title").ifBlank { id }
                "定时提醒 · $action $label"
            }
            ShellPolicy.TOOL_RUN_SHELL -> when (args.optString("action", "exec").trim()) {
                "list" -> "查看后台命令任务列表"
                "poll" -> "查看后台任务输出 " + target("job_id").take(24)
                "stop" -> "停止后台任务 " + target("job_id").take(24)
                else -> return risk
            }
            else -> return risk
        }
        val impact = when (name) {
            "web_fetch" -> "将向网站发送请求，网页内容可能不可靠"
            "memory_forget", "memory_update" -> "更改将影响后续对话，原内容可能无法恢复"
            "copy_to_clipboard" -> "会覆盖手表剪贴板中的现有内容"
            in DailyPages.routes -> "将切换到系统界面，后续操作由你确认"
            "calendar_view" -> "将切换到手表日历"
            "personal", "plan" -> "操作仅针对手表上的本地记录"
            "reminder" -> "将变更本机持久化提醒与系统定时通知"
            ShellPolicy.TOOL_RUN_SHELL -> "将查看或停止本进程内已登记的后台命令任务"
            else -> "将更改应用工作区中的文件"
        }
        return risk.copy(riskSummary = detail, whatItDoes = detail, worstCase = impact, rememberable = false)
    }

    private fun extractToolSummary(toolName: String, outputJson: String): String {
        return try {
            val json = JSONObject(outputJson)
            if (json.optString("status") in setOf("rejected", "error", "failed", "http_error", "wifi_only")) {
                return json.optString("message", "执行失败").take(160)
            }
            when (toolName) {
                "get_device_status" -> listOfNotNull(
                    if (json.isNull("battery_level_percent")) null else "电量 ${json.optInt("battery_level_percent")}%",
                    if (json.isNull("battery_temperature_celsius")) null else "电池 ${json.optDouble("battery_temperature_celsius")}℃"
                ).joinToString(" · ").ifBlank { "未取得电池数据" }
                "web_search", "provider_web_search" -> "检索到 ${json.optInt("results_count", 0)} 条摘要"
                "plan", "personal" -> if (json.has("count")) "找到 ${json.optInt("count")} 条记录" else "清单已更新"
                "reminder" -> json.optString("message", if (json.has("count")) "共 ${json.optInt("count")} 条提醒" else "提醒已更新")
                "monitor" -> "可用存储 ${json.optLong("storage_free_bytes") / 1048576} MiB"
                "time_calc" -> json.optString("local", json.optString("date"))
                "fs_compare" -> if (json.optBoolean("equal")) "内容一致" else "内容不同"
                "fs_inspect" -> "${json.optInt("bytes")} 字节 · SHA-256 ${json.optString("sha256").take(8)}…"
                // 这个工具**从不**返回 temperature / weather 两个键（它只回 weather_status），
                // 以前带默认值 "22℃"/"晴朗" 就等于替用户编造了一条天气结果 ——
                // 工具胶囊上写着 22℃·晴朗，人会以为真查到了。
                "query_time_weather" -> json.optString("current_time", "未取得时间")
                "vibrate_device" -> "已请求振动"
                "set_system_power_mode" -> "应用省电偏好已更新"
                "adjust_matrix_density" -> "点阵网格已更新"
                "root_diagnose", ShellPolicy.TOOL_RUN_SHELL -> when {
                    json.has("jobs") -> "后台任务 ${json.optInt("count", 0)} 个"
                    json.isNull("exit_code") && json.has("job_id") ->
                        "任务 " + json.optString("state", json.optString("status", "running")) +
                            json.optString("backend", "").takeIf { it.isNotBlank() }?.let { " · 后端 $it" }.orEmpty()
                    else -> "exit " + json.optInt("exit_code", -1) + " · 后端 " + json.optString("backend", "?")
                }
                ShellPolicy.TOOL_DEFINE_TOOL -> "已注册工具 " + json.optString("name", "")
                ShellPolicy.TOOL_LIST_TOOLS -> "自写工具 " + json.optInt("count", 0) + " 个"
                ShellPolicy.TOOL_REMOVE_TOOL -> "已删除 " + json.optString("removed", "")
                ShellPolicy.TOOL_REMEMBER_FACT ->
                    "长期记忆 " + json.optInt("count", 0) + "/" + json.optInt("max", 0) + " 条"
                else -> json.optString("summary", json.optString("message", "执行成功"))
            }
        } catch (_: Exception) {
            "无法解析工具回执"
        }
    }

    /** History restores ToolResult.isError from this flag, independently of the provider text. */
    private fun ToolCall.notExecuted(receipt: String) = ChatMessage(
        role = AgentRole.TOOL, content = receipt, toolCallId = id, name = name, toolError = true
    )

    /**
     * 取消时给**还没有回执**的工具调用补一条 cancelled。
     *
     * 不能无脑遍历整批：同一轮里可能已有调用执行完（或已被审批拒绝）写了回执，
     * 再补一条会让同一个 `tool_call_id` 出现两条 `tool` 消息 —— 严格供应商（OpenAI/Azure/DeepSeek/vLLM）
     * 直接 400，宽松一点的会让模型看到两份互相矛盾的结果。这里按 id 去重。
     */
    private fun handleCancelledTools(pendingCalls: List<ToolCall>, turnGeneration: Long = sessionGeneration.get()) {
        mutateTurnHistory(turnGeneration) {
            val currentAssistant = conversationHistory.indexOfLast { it.role == AgentRole.ASSISTANT && !it.toolCalls.isNullOrEmpty() }
            val alreadyReplied = conversationHistory.asSequence().drop(currentAssistant + 1)
                .filter { it.role == AgentRole.TOOL }
                .mapNotNull { it.toolCallId }
                .toHashSet()
            for (call in pendingCalls) {
                if (!alreadyReplied.add(call.id)) continue
                val cancelJson = JSONObject().apply {
                    put("status", "cancelled")
                    put("message", "任务已被主人终止")
                }.toString()
                conversationHistory.add(call.notExecuted(cancelJson))
            }
        }
    }

    private fun handleNotRunTools(pendingCalls: List<ToolCall>, turnGeneration: Long = sessionGeneration.get()) {
        mutateTurnHistory(turnGeneration) {
            val currentAssistant = conversationHistory.indexOfLast { it.role == AgentRole.ASSISTANT && !it.toolCalls.isNullOrEmpty() }
            val alreadyReplied = conversationHistory.asSequence().drop(currentAssistant + 1)
                .filter { it.role == AgentRole.TOOL }
                .mapNotNull { it.toolCallId }
                .toHashSet()
            for (call in pendingCalls) {
                if (!alreadyReplied.add(call.id)) continue
                val notRunJson = JSONObject().apply {
                    put("status", "not_run")
                    put("message", "因前序工具结果未确认，本批剩余工具未执行")
                }.toString()
                conversationHistory.add(call.notExecuted(notRunJson))
            }
        }
    }

    /**
     * autoCompressContext 打开且命中 Token 预算或轮数上限时压缩历史；
     * 优先走摘要压缩（回退确定性摘要），最后兜底按条数裁剪。
     */
    private suspend fun applyAutoCompaction() {
        if (!preferences.autoCompressContext) return
        val maxTurns = preferences.maxContextTurns
        val effectiveWindow = resolveEffectiveSettings().capabilities.contextWindowTokens
            ?: preferences.contextWindowTokens
        val snapshot = withHistoryLock { conversationHistory.toList() }
        val shouldByToken = ContextCompactor.shouldCompact(
            history = snapshot,
            maxTurns = maxTurns,
            threshold = preferences.historyCompressThreshold,
            lastPromptTokens = lastPromptTokens,
            contextWindowTokens = effectiveWindow,
            manual = false
        )
        val shouldByCount = CompressPolicy.shouldCompress(
            snapshot.size,
            maxTurns,
            preferences.historyCompressThreshold
        )
        if (!shouldByToken && !shouldByCount) return
        compactHistoryInternal(manual = false)
    }

    /** 手动触发一次上下文压缩（供右翼快捷菜单 / AgentGateway 调用）。 */
    suspend fun compactNow(): Boolean = withContext(Dispatchers.IO) {
        compactHistoryInternal(manual = true)
    }

    private suspend fun compactHistoryInternal(manual: Boolean): Boolean {
        val (compactionGen, historySnapshot) = withHistoryLock {
            sessionGeneration.get() to conversationHistory.toList()
        }
        val beforeSize = historySnapshot.size
        val systemHead = historySnapshot.takeWhile { it.role == AgentRole.SYSTEM }
        val dialog = historySnapshot.drop(systemHead.size).filter { it.role != AgentRole.SYSTEM }
        if (dialog.size <= 2) return false

        val keepLastTurns = preferences.keepLastTurns
        val keptTail = ContextCompactor.selectTailPreservingToolPairs(dialog, keepLastTurns)
        val compacted: List<ChatMessage> = if (
            preferences.compactStrategy.equals("summary", ignoreCase = true) &&
            keptTail.size < dialog.size &&
            keptTail.isNotEmpty()
        ) {
            val toCompact = dialog.subList(0, (dialog.size - keptTail.size).coerceAtLeast(0))
            val summaryPrompt = ContextCompactor.buildSummaryPrompt(toCompact)
            val modelSummary = if (
                summaryPrompt.isNotBlank() &&
                preferences.apiKey.isNotBlank() &&
                !isCancelled
            ) {
                val summaryModelName = preferences.summaryModel.trim().ifBlank { preferences.modelName }
                withTimeoutOrNull(NARRATION_TIMEOUT_MS) {
                    requestNarration(summaryPrompt, modelOverride = summaryModelName)
                }?.trim()?.takeIf { it.isNotEmpty() }
            } else {
                null
            }
            val finalSummary = modelSummary ?: ContextCompactor.fallbackSummary(toCompact)
            if (finalSummary.isNotBlank()) {
                ContextCompactor.applyCompactedSummary(historySnapshot, finalSummary, keepLastTurns)
            } else {
                ContextCompactor.trimToMessages(
                    history = historySnapshot,
                    keepMessages = CompressPolicy.keepMessages(preferences.maxContextTurns)
                )
            }
        } else {
            ContextCompactor.trimToMessages(
                history = historySnapshot,
                keepMessages = if (manual) {
                    (keepLastTurns * 2).coerceAtLeast(CompressPolicy.MinKeptMessages)
                } else {
                    CompressPolicy.keepMessages(preferences.maxContextTurns)
                }
            )
        }

        if (compacted.size >= beforeSize) return false
        var applied = false
        mutateTurnHistory(compactionGen) {
            if (compacted.size < conversationHistory.size) {
                Log.i(TAG, "上下文压缩（manual=$manual）：${conversationHistory.size} -> ${compacted.size} 条")
                conversationHistory.clear()
                conversationHistory.addAll(compacted)
                lastPromptTokens = ContextCompactor.estimateTokens(conversationHistory)
                applied = true
            }
        }
        return applied
    }

    private fun sanitizeConversationHistory() {
        // 补缺失回执 + 丢孤儿回执：具体规则见 ConversationWindow（那边有纯逻辑单测）
        withHistoryLock {
            val sanitized = ConversationWindow.sanitizeForRequest(conversationHistory)
            if (sanitized != conversationHistory) {
                conversationHistory.clear()
                conversationHistory.addAll(sanitized)
                historyRevision++
            }
        }
    }

    private data class ModelTurnResult(
        val content: String,
        val reasoning: String,
        val toolCalls: List<ToolCall>,
        val promptTokens: Int = 0,
        val completionTokens: Int = 0,
        val finishReason: String? = null,
        val syntheticToolIds: Boolean = false,
    )

    /**
     * 为审批页生成 AI 三段说明（做什么 / 最坏情况 / 风险等级）。
     * 任何异常、超时或解析失败都回退到启发式；riskSummary 与 requireCooldownSeconds 原样保留。
     */
    private suspend fun applyNarration(
        toolName: String,
        actionText: String,
        risk: RiskAssessment
    ): RiskAssessment {
        val fallbackNarration = RiskNarrator.fallback(toolName, actionText, risk)
        val narration = if (preferences.apiKey.isBlank()) {
            fallbackNarration
        } else {
            try {
                val raw = withTimeoutOrNull(RISK_NARRATION_TIMEOUT_MS) {
                    requestNarration(RiskNarrator.buildPrompt(toolName, actionText))
                }
                raw?.let { RiskNarrator.parse(it) } ?: fallbackNarration
            } catch (e: Exception) {
                Log.w(TAG, "AI 风险说明生成失败，回退启发式: ${e.javaClass.simpleName}")
                fallbackNarration
            }
        }
        return risk.copy(
            whatItDoes = narration.whatItDoes,
            worstCase = narration.worstCase,
            aiRiskLevel = narration.level
        )
    }

    /** 轻量非流式补全：temperature 0、max_tokens 200、不携带工具定义，避免模型转去调工具。 */
    /**
     * 「仅 WiFi 请求」的判据：当前活动网络必须是已连接、具备 INTERNET 能力的 WiFi。
     *
     * 读不到网络状态时返回 true：宁可放过一次请求，也不要把"没有权限/服务缺失"误判成"不是 WiFi"。
     */
    private fun hasWifiNetwork(): Boolean = NetworkGate.hasWifiNetwork(context)

    private suspend fun requestNarration(
        prompt: String,
        modelOverride: String? = null
    ): String? = withContext(Dispatchers.IO) {
        if (isCancelled) return@withContext null
        if (preferences.wifiOnlyRequests && !hasWifiNetwork()) return@withContext null
        val shared = sharedMainModelBudget()
        var conn: HttpURLConnection? = null
        try {
            val effective = resolveEffectiveSettings()
            val modelId = modelOverride?.takeIf { it.isNotBlank() } ?: effective.modelId
            val narrationMsg = listOf(ChatMessage(role = AgentRole.USER, content = prompt))
            val spec = buildProtocolRequestSpec(
                preferences = preferences,
                history = narrationMsg,
                toolDefinitions = emptyList(),
                reasoningEffort = null,
                supportsToolCall = false,
                protocol = effective.protocol,
                imageDetail = preferences.imageDetail,
                effectiveSettings = effective.copy(
                    modelId = modelId,
                    temperature = 0.0,
                    maxOutputTokens = 200
                ),
                forceStream = false,
                allowParallelToolCalls = parallelToolCallsAllowed(),
            )
            val payload = mapToJsonObject(spec.body).toString()
            val remaining = mainModelRemainingMs()
            val payloadMeta = if (shared != null) streamPayloadMeta(spec.endpoint, payload) else null
            if (shared != null && payloadMeta != null) {
                shared.subModelCalls.consume(payloadMeta.fingerprint)
            }
            conn = NetworkGate.openConnection(URL(spec.endpoint), activeProxyUrl(preferences)).apply {
                requestMethod = "POST"
                spec.headers.forEach { (k, v) -> setRequestProperty(k, v) }
                setRequestProperty("Accept", "application/json")
                connectTimeout = NARRATION_SOCKET_TIMEOUT_MS.coerceAtMost(remaining)
                readTimeout = NARRATION_SOCKET_TIMEOUT_MS.coerceAtMost(remaining)
                if (payloadMeta != null) {
                    instanceFollowRedirects = false
                    if (payloadMeta.byteLength <= Int.MAX_VALUE) {
                        setFixedLengthStreamingMode(payloadMeta.byteLength.toInt())
                    } else {
                        setFixedLengthStreamingMode(payloadMeta.byteLength)
                    }
                }
                doOutput = true
            }
            registerConnection(conn)
            coroutineContext.ensureActive()
            if (isCancelled) return@withContext null
            mainModelRemainingMs()
            coroutineContext[TaskBudgetElement]?.budget?.dispatches?.mark(ModelDispatchRoute.RISK_NARRATION, false)
            conn.outputStream.use { writeUtf8Chunked(it, payload) }
            if (conn.responseCode !in 200..299) return@withContext null
            val riskBudget = coroutineContext[TaskBudgetElement]?.takeIf { it.shareMainModelTime }?.budget
            val bounded = InputStreamReader(conn.inputStream, Charsets.UTF_8).use { reader ->
                readBoundedText(reader, MAX_RESPONSE_CHARS) {
                    if (isCancelled) throw CancellationException("cancelled")
                    riskBudget?.requireMainModelTime()
                }
            }
            if (bounded.truncated) return@withContext null
            val events = parseProtocolWholeBodyEvents(bounded.text, effective.protocol)
            events.filterIsInstance<StreamDelta.Content>()
                .joinToString("") { it.text }
                .takeIf { it.isNotBlank() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "AI 风险说明请求失败: ${e.javaClass.simpleName}")
            null
        } finally {
            unregisterConnection(conn)
            conn?.disconnect()
        }
    }

    private suspend fun streamChatCompletions(
        blocks: MutableList<ConversationBlock>,
        runIdentity: AgentRunIdentity,
        currentStateProvider: () -> AgentExecutionState,
        onStateUpdate: (AgentExecutionState) -> Unit
    ): Result<ModelTurnResult> = withContext(Dispatchers.IO) {
        val shared = sharedMainModelBudget()
        var conn: HttpURLConnection? = null
        try {
            // 记忆同步先于压缩：remember_fact 落盘后系统头必须在本轮请求里就换上新的
            syncSystemMessageWithMemory()
            applyAutoCompaction()
            sanitizeConversationHistory()

            val effective = resolveEffectiveSettings()
            val activeTools = toolRegistry.currentModelDefinitions(
                supportsToolCall = effective.capabilities.supportsToolCall
            )

            // 推理努力只在推理模型上发出去，且受 defaultThinkingEnabled 总闸约束；
            // 供应商不认这个字段时置空后重试一次（取值唯一来源见 requestReasoningEffort）
            var reasoningEffortValue: String? = requestReasoningEffort(preferences)
            val hotMessageLimit = (preferences.maxContextTurns * 2).coerceIn(0, 512)
            val (historyRevisionSnapshot, historySnapshot) = withHistoryLock {
                val systemMessageCount = conversationHistory.takeWhile { it.role == AgentRole.SYSTEM }.size
                FolioEvidenceSelector.requireBoundedHistory(
                    messageCount = conversationHistory.size,
                    leadingSystemMessages = systemMessageCount,
                    hotMessageLimit = hotMessageLimit,
                )
                historyRevision to conversationHistory.toList()
            }
            val taskText = historySnapshot.lastOrNull { it.role == AgentRole.USER }?.content.orEmpty()
            val contextProjection = DispatchContextProjection.build(
                sessionId = runIdentity.requestId,
                runId = runIdentity.runId,
                historyRevision = historyRevisionSnapshot,
                authoritativeHistory = historySnapshot,
                taskText = taskText,
                activeTools = activeTools,
                hotMessageLimit = hotMessageLimit,
                pageSize = 8,
            )
            val selectedEvidence = contextProjection.selectEvidenceHandleIds(taskText)
            // Resolving older evidence is a bounded local read; it does not dispatch a model turn.
            val materializedHistory = contextProjection.materializeOutboundHistory(selectedEvidence)
            val hasOmittedEvidence = contextProjection.contextView.evidenceHandles.any { it.id !in selectedEvidence }
            val outboundHistory = if (!hasOmittedEvidence) {
                materializedHistory
            } else {
                val gapNote = if (selectedEvidence.isEmpty()) {
                    "[Context view note / 上下文视图说明：本轮仅包含当前热窗口，旧历史未检索进入本次请求；中间省略的历史不表示没有发生。UNKNOWN、NOT_RUN、待确认回执不得视为成功。]"
                } else {
                    "[Context view note / 上下文视图说明：本轮包含当前热窗口及部分检索出的旧证据；中间省略的历史不表示没有发生。UNKNOWN、NOT_RUN、待确认回执不得视为成功。]"
                }
                val systemIndex = materializedHistory.indexOfFirst { it.role == AgentRole.SYSTEM }
                if (systemIndex >= 0) {
                    materializedHistory.toMutableList().apply {
                        val system = this[systemIndex]
                        this[systemIndex] = system.copy(
                            content = listOfNotNull(system.content?.takeIf(String::isNotBlank), gapNote)
                                .joinToString("\n\n")
                        )
                    }
                } else {
                    listOf(ChatMessage(AgentRole.SYSTEM, gapNote)) + materializedHistory
                }
            }
            val selectedTools = contextProjection.outboundToolDefinitions
            val apiKeys = candidateApiKeys(preferences)
            var apiKeyIndex = 0
            val proxyUrl = activeProxyUrl(preferences)
            val allowParallelToolCalls = parallelToolCallsAllowed()

            fun currentApiKey(): String = apiKeys.getOrNull(apiKeyIndex) ?: preferences.apiKey.trim()

            fun buildSpec(includeBody: Boolean): ProtocolRequestSpec = buildProtocolRequestSpec(
                preferences = preferences,
                history = outboundHistory,
                toolDefinitions = selectedTools,
                reasoningEffort = reasoningEffortValue,
                supportsToolCall = effective.capabilities.supportsToolCall,
                protocol = effective.protocol,
                imageDetail = preferences.imageDetail,
                effectiveSettings = effective,
                apiKeyOverride = currentApiKey(),
                preprojectedContext = true,
                allowParallelToolCalls = allowParallelToolCalls,
                includeBody = includeBody,
            )

            fun buildRequestSpecAndPayload(): Pair<ProtocolRequestSpec, String> =
                if (effective.protocol == ApiProtocol.OPENAI_CHAT) {
                    val spec = buildSpec(includeBody = false)
                    val payload = buildMainRequestBody(
                        preferences = preferences,
                        history = outboundHistory,
                        toolDefinitions = selectedTools,
                        reasoningEffort = reasoningEffortValue,
                        supportsToolCall = effective.capabilities.supportsToolCall,
                        effectiveSettings = effective,
                        preprojectedContext = true,
                        allowParallelToolCalls = allowParallelToolCalls,
                    ).toString()
                    spec to payload
                } else {
                    val spec = buildSpec(includeBody = true)
                    spec to mapToJsonObject(spec.body).toString()
                }

            fun openConnection(spec: ProtocolRequestSpec, remaining: Int, bodyLength: Long?): HttpURLConnection {
                return NetworkGate.openConnection(URL(spec.endpoint), proxyUrl).apply {
                    requestMethod = "POST"
                    spec.headers.forEach { (k, v) -> setRequestProperty(k, v) }
                    setRequestProperty("Accept", if (preferences.streamMode) "text/event-stream" else "application/json")
                    if (preferences.streamMode) {
                        // 避免代理合并事件或压缩器攒满一批数据再吐出首个 SSE 帧。
                        useCaches = false
                        setRequestProperty("Accept-Encoding", "identity")
                        setRequestProperty("Cache-Control", "no-cache, no-transform")
                    }
                    connectTimeout = 15000.coerceAtMost(remaining)
                    if (bodyLength != null) {
                        instanceFollowRedirects = false
                        if (bodyLength <= Int.MAX_VALUE) {
                            setFixedLengthStreamingMode(bodyLength.toInt())
                        } else {
                            setFixedLengthStreamingMode(bodyLength)
                        }
                    }
                    // 读超时跟着设置走：表上网络抖动比手机大，默认给到 40s
                    readTimeout = (preferences.requestTimeoutSeconds * 1000).coerceAtMost(remaining)
                    doOutput = true
                }
            }

            if (preferences.wifiOnlyRequests && !hasWifiNetwork()) {
                return@withContext Result.failure(
                    IllegalStateException(NetworkGate.WIFI_ONLY_ERROR)
                )
            }

            var droppedEffort = false
            // 自动重试只吃一次预算：网络异常与服务端 429/5xx 各自消耗，reasoning_effort 的退化重试不算
            var retriesLeft = preferences.requestRetries
            // 思考耗时的起点 = 请求真正发出去的那一刻。以它为准，响应多久才回来都记作思考时间，
            // 非流式回显因此也不会退化成 0s（旧代码把起点记在了响应到达之后）。
            var requestStartedAtMs = 0L
            var dispatchedAttempts = 0
            while (true) {
                // 重试前先认取消：取消是靠 disconnect 打断阻塞读的，那条 IOException 会被
                // 下面的 catch 当成"可重试网络错误"，于是用户点了停止仍会再发 1~3 次真实请求
                // （默认 retries=1、超时 40s），最后还把"用户取消"显示成「请求失败 · Socket closed」。
                if (isCancelled) return@withContext Result.failure(CancellationException("cancelled"))
                conn?.disconnect()
                requestStartedAtMs = System.currentTimeMillis()
                coroutineContext.ensureActive()
                val (spec, payload) = buildRequestSpecAndPayload()
                val remaining = mainModelRemainingMs()
                val payloadMeta = if (shared != null) streamPayloadMeta(spec.endpoint, payload) else null
                if (shared != null && payloadMeta != null) {
                    shared.subModelCalls.consume(payloadMeta.fingerprint)
                }
                val activeConn = openConnection(spec, remaining, payloadMeta?.byteLength)
                conn = activeConn
                // 取消要能打断阻塞读：把在途连接挂到可被 cancelCurrentExecution() 找到的地方
                activeConnection = activeConn
                if (isCancelled) return@withContext Result.failure(CancellationException("cancelled"))
                val responseCode = try {
                    coroutineContext[TaskBudgetElement]?.budget?.dispatches?.mark(ModelDispatchRoute.MAIN,
                        dispatchedAttempts++ > 0)
                    activeConn.outputStream.use { writeUtf8Chunked(it, payload) }
                    activeConn.responseCode
                } catch (e: IOException) {
                    // 取消引起的 disconnect 不是网络故障，既不重试也不算失败
                    if (isCancelled) return@withContext Result.failure(CancellationException("cancelled"))
                    mainModelRemainingMs()
                    if (retriesLeft > 0) {
                        val attempt = preferences.requestRetries - retriesLeft
                        retriesLeft--
                        DiagnosticLogBuffer.record("W", TAG, "请求 IO 异常，重试 (${attempt + 1}): ${e.javaClass.simpleName}")
                        // 退避基数就是设置里的 retry_backoff_ms：旧写法在 `delayMs(...).takeIf { it > 0 }`
                        // 后面挂了一层 preferences 兜底，而 delayMs 永远返回 ≥1s，那截分支是死代码、
                        // 用户把退避调成 0 也没用。现在基数直接进策略。
                        val backoff = RetryBackoffPolicy.delayMs(
                            attempt = attempt,
                            baseDelayMs = preferences.retryBackoffMs.toLong(),
                        )
                        if (backoff > 0L) delay(backoff)
                        continue
                    }
                    DiagnosticLogBuffer.record("E", TAG, "请求失败: " + e.javaClass.simpleName)
                    return@withContext Result.failure(if (shared == null) e else IOException("模型请求失败"))
                }
                if (responseCode in 200..299) break

                val errorBody = readBoundedErrorStream(activeConn.errorStream)
                if (responseCode in setOf(401, 403, 429) && apiKeyIndex + 1 < apiKeys.size && retriesLeft > 0) {
                    apiKeyIndex++
                    retriesLeft--
                    DiagnosticLogBuffer.record("W", TAG, "HTTP $responseCode 触发多 Key 轮换 (index=$apiKeyIndex)")
                    continue
                }
                if (!droppedEffort && reasoningEffortValue != null &&
                    ReasoningEffortPolicy.isUnsupportedFieldError(responseCode, errorBody)
                ) {
                    // 供应商明确拒绝 reasoning_effort：去掉字段重试，并把"已忽略"提示交给上层
                    droppedEffort = true
                    reasoningEffortValue = null
                    onReasoningEffortIgnored?.invoke()
                    continue
                }
                if ((responseCode >= 500 || RetryBackoffPolicy.isRetryableStatus(responseCode)) && retriesLeft > 0) {
                    val attempt = preferences.requestRetries - retriesLeft
                    retriesLeft--
                    DiagnosticLogBuffer.record("W", TAG, "HTTP $responseCode 退避重试")
                    val retryAfter = activeConn.getHeaderField("Retry-After")
                    val backoff = RetryBackoffPolicy.delayMs(
                        attempt = attempt,
                        retryAfterHeader = retryAfter,
                        baseDelayMs = preferences.retryBackoffMs.toLong(),
                    )
                    if (backoff > 0L) delay(backoff)
                    continue
                }
                DiagnosticLogBuffer.record("E", TAG, "HTTP $responseCode")
                return@withContext Result.failure(Exception(if (shared == null) "HTTP $responseCode: $errorBody" else "HTTP $responseCode"))
            }

            val accumulator = StreamAccumulator()
            var textBlockId: String? = null
            // 思考胶囊的时间线：每个 reasoning 增量各自提交一次状态，起点固定在请求发出时刻
            val thoughtTimeline = ThoughtTimeline(requestStartedAtMs)
            val showReasoning = preferences.showThoughtChain
            val thoughtFrames = StreamFrameGate(preferences.streamEmitIntervalMs.toLong(), preferences.streamEmitChars)
            val textFrames = StreamFrameGate(preferences.streamEmitIntervalMs.toLong(), preferences.streamEmitChars)
            var lastPublishedReasoningLength = -1
            var lastPublishedContentLength = -1

            // 首个真实正文和胶囊终态须在同一份快照，后续正文不再启动思考计时。
            fun finishThought(): Boolean {
                if (!currentStateProvider().isThinking) return false
                thoughtTimeline.finish(blocks, accumulator.reasoning, System.currentTimeMillis())
                return true
            }

            /**
             * 思考胶囊：首帧立即建块；中间帧在构造字符串前合并，
             * 工具或正文边界和结束时仍使用完整累加结果。
             */
            fun publishReasoning(force: Boolean = false) {
                val reasoningLength = accumulator.reasoningLength
                if (thoughtTimeline.id != null && reasoningLength == lastPublishedReasoningLength) return
                if (!showReasoning || !thoughtFrames.allow(
                        reasoningLength, android.os.SystemClock.elapsedRealtime(), structural = force
                    )) return
                val reasoning = accumulator.reasoning
                if (!thoughtTimeline.onReasoning(blocks, reasoning)) return
                lastPublishedReasoningLength = reasoningLength
                Log.d(
                    TAG,
                    "思考增量 #${thoughtTimeline.incrementCount} +" +
                        "${reasoning.length} 字, 距请求 ${thoughtTimeline.elapsedMs()}ms"
                )
                onStateUpdate(
                    currentStateProvider().copy(
                        thoughtChain = reasoning,
                        conversationBlocks = blocks.toList()
                    )
                )
            }

            /** 正文块：与思考胶囊同一套增量上屏节奏。 */
            fun publishContent(force: Boolean = false) {
                val contentLength = accumulator.contentLength
                if (textBlockId != null && contentLength == lastPublishedContentLength && !currentStateProvider().isThinking) {
                    return
                }
                if (!textFrames.allow(contentLength, android.os.SystemClock.elapsedRealtime(),
                        structural = force || textBlockId == null)) return
                val content = accumulator.content
                if (textBlockId == null && content.isBlank()) return
                finishThought()
                if (textBlockId == null) {
                    textBlockId = UUID.randomUUID().toString()
                    blocks.add(
                        ConversationBlock.Text(
                            id = textBlockId!!,
                            content = content,
                            isStreaming = true
                        )
                    )
                } else {
                    val idx = blocks.indexOfFirst { it.id == textBlockId }
                    if (idx != -1) {
                        blocks[idx] = ConversationBlock.Text(
                            id = textBlockId!!,
                            content = content,
                            isStreaming = true
                        )
                    }
                }
                lastPublishedContentLength = contentLength
                onStateUpdate(
                    currentStateProvider().copy(
                        isThinking = false,
                        finalResponse = content,
                        conversationBlocks = blocks.toList()
                    )
                )
            }

            val thinkExtractor = ThinkTagExtractor()

            // 工具、正常结束、读流失败和取消共用收尾。保留已显示的文本，不把部分响应记成完整回复。
            fun finalizeStreamingVisuals() {
                var changed = finishThought()
                if (textBlockId != null) {
                    val idx = blocks.indexOfFirst { it.id == textBlockId }
                    val text = blocks.getOrNull(idx) as? ConversationBlock.Text
                    if (text?.isStreaming == true) {
                        blocks[idx] = text.copy(content = accumulator.content, isStreaming = false)
                        changed = true
                    }
                }
                if (changed) {
                    lastPublishedContentLength = accumulator.contentLength
                    onStateUpdate(currentStateProvider().copy(isThinking = false,
                        finalResponse = accumulator.content,
                        thoughtChain = if (showReasoning) accumulator.reasoning else "",
                        conversationBlocks = blocks.toList()))
                }
            }

            fun dispatchAccumulatedEvents(rawEvents: List<StreamDelta>): Boolean {
                var reachedDone = false
                val processed = mutableListOf<StreamDelta>()
                for (event in rawEvents) {
                    when (event) {
                        StreamDelta.Done -> {
                            reachedDone = true
                        }
                        is StreamDelta.Content -> {
                            processed.addAll(thinkExtractor.feed(event.text))
                        }
                        is StreamDelta.Finish -> {
                            // 未闭合的标签前缀（例如最后一个 "<"）也属于正文，先排空再摘光标。
                            processed.addAll(thinkExtractor.flush())
                            processed.add(event)
                        }
                        is StreamDelta.Error -> {
                            if (event.terminal) processed.addAll(thinkExtractor.flush())
                            processed.add(event)
                        }
                        else -> processed.add(event)
                    }
                }
                if (processed.isNotEmpty()) {
                    processed.forEach { event ->
                        // 同一条 data 行可同时包含摘要、正文和结束标记，按原顺序推进。
                        accumulator.applyDelta(event)
                        when (event) {
                            is StreamDelta.Reasoning -> publishReasoning()
                            is StreamDelta.Content -> publishContent()
                            is StreamDelta.ToolCall -> if (finishThought()) {
                                onStateUpdate(currentStateProvider().copy(isThinking = false, conversationBlocks = blocks.toList()))
                            }
                            is StreamDelta.Finish -> finalizeStreamingVisuals()
                            is StreamDelta.Error -> if (event.terminal) finalizeStreamingVisuals()
                            StreamDelta.Done, is StreamDelta.Usage -> Unit
                        }
                    }
                }
                return reachedDone
            }

            fun flushThinkTail() {
                val flushed = thinkExtractor.flush()
                if (flushed.isNotEmpty()) {
                    accumulator.applyAll(flushed)
                    if (flushed.any { it is StreamDelta.Reasoning }) publishReasoning()
                    if (flushed.any { it is StreamDelta.Content }) publishContent()
                }
            }

            val streamTimeBudget = coroutineContext[TaskBudgetElement]?.takeIf { it.shareMainModelTime }?.budget
            if (preferences.streamMode) {
                // 真正的 SSE 实时流式读取：按字符封顶（单行与累计均受 MAX_RESPONSE_CHARS 约束），
                // 并在每个数据块/心跳帧上持续检查绝对主模型 deadline。
                val lineReader = BoundedLineReader(
                    reader = InputStreamReader(conn.inputStream, Charsets.UTF_8),
                    maxLineChars = MAX_RESPONSE_CHARS,
                    maxTotalChars = MAX_RESPONSE_CHARS,
                    onProgress = {
                        if (isCancelled) throw CancellationException("cancelled")
                        streamTimeBudget?.requireMainModelTime()
                    },
                )
                val ndjson = conn.contentType?.substringBefore(';')?.trim()?.lowercase() in
                    setOf("application/x-ndjson", "application/ndjson", "application/jsonl")
                // 顺手留一份有界原始文本：网关忽略 Accept 直接回整段 JSON 时，靠它兜底
                val rawForFallback = java.lang.StringBuilder()
                var streamTooLarge = false
                try {
                    while (true) {
                        coroutineContext.ensureActive()
                        if (isCancelled) break
                        mainModelRemainingMs()
                        // Flush a coalesced tail before blocking for the next network chunk.
                        if (!lineReader.hasBufferedOrReady()) {
                            if (textBlockId != null && textFrames.hasPending(accumulator.contentLength)) publishContent(true)
                            else if (currentStateProvider().isThinking && thoughtFrames.hasPending(accumulator.reasoningLength)) publishReasoning(true)
                        }
                        val nextLine = lineReader.readLine()
                        if (isCancelled) break
                        mainModelRemainingMs()
                        val rawLine = when (nextLine) {
                            BoundedLine.Eof -> break
                            is BoundedLine.TooLarge -> {
                                streamTooLarge = true
                                break
                            }
                            is BoundedLine.Line -> nextLine.text
                        }
                        val currentLine = rawLine.trim()
                        if (currentLine.isEmpty()) continue
                        appendFallbackLine(rawForFallback, rawLine, FALLBACK_RAW_LIMIT)
                        // 兼容网关逐行裸发增量 JSON。逐行交给同一套解析器，避免一直等到 EOF。
                        val eventLine = if (ndjson && currentLine.startsWith("{")) "data: $currentLine" else currentLine
                        val parsedEvents = if (effective.protocol == ApiProtocol.ANTHROPIC_MESSAGES) {
                            ModelStreamParser.parseAnthropicLine(eventLine)
                        } else {
                            ModelStreamParser.parseLine(eventLine)
                        }
                        // 供应商的 [DONE] 是流结束标记：不等连接自然关闭，立刻去做收尾翻牌
                        if (dispatchAccumulatedEvents(parsedEvents)) break
                    }
                } catch (e: Exception) {
                    finalizeStreamingVisuals()
                    // 取消时是**我们主动 disconnect** 打断阻塞读的：这不是网络故障，
                    // 当成正常收尾（继续走下面的翻牌），否则用户点了取消却看到"网络通信异常"
                    if (!isCancelled || e !is IOException) throw e
                } finally {
                    runCatching { lineReader.close() }
                }
                if (streamTooLarge) {
                    finalizeStreamingVisuals()
                    return@withContext Result.failure(
                        IOException("流式响应体超过 " + (MAX_RESPONSE_CHARS / 1024) + "K 字符，已中止解析")
                    )
                }
                if (!isCancelled) {
                    flushThinkTail()
                }
                // 兜底：服务端回了 200 但根本没走 SSE（整段 JSON），此时所有行都不以 data: 开头，
                // 累加器一个字都没收到 —— 不兜的话界面表现是"模型回了空消息"，而且没有任何错误提示。
                if (!isCancelled && accumulator.content.isEmpty() && accumulator.reasoning.isEmpty() &&
                    accumulator.toolCalls().isEmpty() && accumulator.error == null && accumulator.finishReason == null
                ) {
                    val fallbackEvents = parseProtocolWholeBodyEvents(rawForFallback.toString(), effective.protocol)
                    if (fallbackEvents.isNotEmpty()) {
                        dispatchAccumulatedEvents(fallbackEvents)
                        flushThinkTail()
                    }
                }
            } else {
                // 非流式分支按字符封顶；超出就中止并如实报错，不在检查前调用无上限 readLine/readText。
                val bounded = try {
                    InputStreamReader(conn.inputStream, Charsets.UTF_8).use { reader ->
                        readBoundedText(reader, MAX_RESPONSE_CHARS) {
                            if (isCancelled) throw CancellationException("cancelled")
                            streamTimeBudget?.requireMainModelTime()
                        }
                    }
                } catch (e: IOException) {
                    if (!isCancelled) throw e
                    null
                }
                if (isCancelled || bounded == null) {
                    return@withContext Result.failure(CancellationException("cancelled"))
                }
                if (bounded.truncated) {
                    return@withContext Result.failure(
                        IOException("响应体超过 " + (MAX_RESPONSE_CHARS / 1024) + "K 字符，已中止解析")
                    )
                }

                val rootJson by lazy { JSONObject(bounded.text) }
                when (effective.protocol) {
                    ApiProtocol.ANTHROPIC_MESSAGES -> {
                        val events = parseAnthropicWholeBody(rootJson)
                        if (events.isNotEmpty()) {
                            dispatchAccumulatedEvents(events)
                            flushThinkTail()
                        }
                    }
                    ApiProtocol.GEMINI_NATIVE -> {
                        val events = ModelStreamParser.geminiEvents(
                            com.example.myapplication.agent.remote.ConsoleJson.parseObject(bounded.text).orEmpty()
                        )
                        if (events.isNotEmpty()) {
                            dispatchAccumulatedEvents(events)
                            flushThinkTail()
                        }
                    }
                    ApiProtocol.OPENAI_RESPONSES -> {
                        val events = parseResponsesWholeBody(rootJson)
                        if (events.isNotEmpty()) {
                            dispatchAccumulatedEvents(events)
                            flushThinkTail()
                        }
                    }
                    ApiProtocol.OPENAI_CHAT, ApiProtocol.AZURE_OPENAI -> {
                        val errObj = rootJson.optJSONObject("error")
                        if (errObj != null) {
                            dispatchAccumulatedEvents(ModelStreamParser.parseErrorObjectDeltas(errObj))
                        } else {
                            val firstChoice = rootJson.optJSONArray("choices")?.optJSONObject(0)
                            val message = firstChoice?.optJSONObject("message")
                            if (message != null) {
                                val events = ModelStreamParser.messageEvents(message)
                                dispatchAccumulatedEvents(events)
                                flushThinkTail()
                                val finishReason = firstChoice.optString("finish_reason").takeIf { it.isNotBlank() }
                                if (finishReason != null) accumulator.applyAll(listOf(StreamDelta.Finish(finishReason)))
                                val usageObj = rootJson.optJSONObject("usage")
                                if (usageObj != null) {
                                    accumulator.applyAll(
                                        listOf(
                                            StreamDelta.Usage(
                                                promptTokens = usageObj.optInt("prompt_tokens", 0),
                                                completionTokens = usageObj.optInt("completion_tokens", 0),
                                                totalTokens = usageObj.optInt("total_tokens", 0)
                                            )
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
                if (accumulator.content.isNotEmpty() || accumulator.reasoning.isNotEmpty()) {
                    onStateUpdate(
                        currentStateProvider().copy(
                            finalResponse = accumulator.content,
                            thoughtChain = accumulator.reasoning,
                            conversationBlocks = blocks.toList()
                        )
                    )
                }
            }

            if (isCancelled) {
                finalizeStreamingVisuals()
                return@withContext Result.failure(CancellationException("cancelled"))
            }

            finalizeStreamingVisuals()

            terminalModelFailure(accumulator)?.let { failure ->
                return@withContext Result.failure(IllegalStateException(failure))
            }

            val finalToolCalls = accumulator.toolCalls()

            Result.success(ModelTurnResult(
                content = accumulator.content,
                reasoning = accumulator.reasoning,
                toolCalls = finalToolCalls,
                promptTokens = accumulator.usage?.promptTokens ?: 0,
                completionTokens = accumulator.usage?.completionTokens ?: 0,
                finishReason = accumulator.finishReason,
                syntheticToolIds = effective.protocol == ApiProtocol.GEMINI_NATIVE,
            ))
        } catch (e: Exception) {
            Result.failure(if (shared == null || e is ModelCallRejected || e is CancellationException ||
                e is FolioEvidenceScanLimitException) e
                else IOException("模型请求失败"))
        } finally {
            conn?.disconnect()
            // 在途连接只在这一轮内有效：不清掉的话下一次取消会去断开一条已经关掉的连接
            activeConnection = null
        }
    }

    /**
     * 子代理里的单次工具执行：**不绕过审批**。
     *
     * 子代理执行的是同一批工具（run_subagent 之外的全集），所以这里复用主循环的同一组判定原语：
     * 护栏硬黑名单 → 特权工具强制审批 → ShellPolicy / ApprovalGate 分级闸门 → onRequireConfirmation。
     * 唯一省略的是主循环里的 AI 风险说明（applyNarration，一次外呼）：少了它只会让审批更保守，
     * 不会出现"主循环要批、子代理却静默执行"的情况。
     */
    private suspend fun executeSubAgentTool(
        call: ToolCall,
        taskBudget: TaskBudget,
        runIdentity: AgentRunIdentity,
        turnOrdinal: Int,
        callOrdinal: Int,
        harnessRecorder: HarnessToolRecorder? = null,
        delegationIdentity: DelegationIdentity? = null,
    ): ToolResult {
        val invocationId = durableInvocationId(runIdentity, turnOrdinal, callOrdinal, call)
        fun recordToolHarness(
            kind: HarnessEventKind,
            toolName: String,
            outcome: HarnessToolOutcome?,
            id: String,
        ) {
            harnessRecorder?.record(kind, toolName, outcome, id, delegationIdentity)
        }
        fun recordTerminal(outcome: HarnessToolOutcome) {
            recordToolHarness(HarnessEventKind.TOOL_RESULT_RECORDED, call.name, outcome, invocationId)
        }
        recordToolHarness(HarnessEventKind.TOOL_REQUESTED, call.name, null, invocationId)
        val risk = guardrail.assessTool(toolRegistry.policyName(call), call.arguments, preferences.securityMode)
        val forcedApproval = toolRegistry.requiresApprovalAlways(call.name)
        val shellCommand = toolRegistry.shellCommandOf(call)
        val rememberedFact = toolRegistry.memoryFactOf(call)
        val actionDesc = when {
            !shellCommand.isNullOrBlank() -> "执行 [" + call.name + "] " + ShellPolicy.normalize(shellCommand)
            rememberedFact.isNotEmpty() -> "记住长期偏好：「" + rememberedFact + "」"
            else -> "执行 [" + call.name + "]"
        }

        // 致命黑名单硬拦截：与主循环同一条判定，特权工具的原文仍然走审批页
        if (!forcedApproval && risk.isHardBlocked) {
            toolRegistry.recordDenial(call)
            return rejectedToolResult(call, "致命指令已被安全护栏拦截：" + risk.riskSummary).also {
                recordTerminal(HarnessToolOutcome.DECLINED)
            }
        }

        // 沙箱等级先于审批：与主循环同一处判定（等级不允许 → 直接挡下，不进审批页）。
        // 曾经只有主循环有这道闸门，子代理路径能执行 READ_ONLY 等级下本该死的 RISKY/DESTRUCTIVE 命令。
        val sandboxBlock = shellCommand?.let { command ->
            SandboxGate.blockMessage(preferences.sandboxLevel, ShellPolicy.dangerOf(command))
        }
        if (sandboxBlock != null) {
            toolRegistry.recordDenial(call)
            return rejectedToolResult(call, sandboxBlock).also { recordTerminal(HarnessToolOutcome.DECLINED) }
        }

        val preparedPolicy = toolRegistry.preparedToolPolicy(call)
        val toolRule = ToolPermissionRule.valueOf(preparedPolicy.rule)
        if (toolRule == ToolPermissionRule.DENY) {
            toolRegistry.recordDenial(call)
            return rejectedToolResult(call, "工具 [${call.name}] 已被权限规则拒绝").also {
                recordTerminal(HarnessToolOutcome.DECLINED)
            }
        }

        val gate = when {
            allowRuleBeatsApproval(toolRule, forcedApproval) -> ApprovalGate.Decision.AUTO_ALLOW
            toolRule == ToolPermissionRule.ASK && shellCommand == null -> ApprovalGate.Decision.REQUIRE_APPROVAL
            shellCommand != null -> ShellPolicy.gate(
                ShellPolicy.dangerOf(shellCommand),
                call.name != "root_diagnose" && ShellPolicy.isRemembered(shellCommand, preferences.rememberedShellCommandList())
            )
            forcedApproval -> ApprovalGate.Decision.REQUIRE_APPROVAL
            else -> ApprovalGate.decide(risk, preferences.securityMode, preferences.toolApprovalPolicy)
        }

        var durablePermit: PreparedToolInvocationPermit? = null
        if (gate == ApprovalGate.Decision.REQUIRE_APPROVAL) {
            val evaluatedRisk = if (forcedApproval) forcedApprovalRisk(call.name) else risk
            when (val preparation = toolRegistry.prepareToolInvocation(
                call, preparedPolicy, runIdentity, invocationId, approvalRef = invocationId,
            )) {
                is ToolInvocationPreparation.Ready -> durablePermit = preparation.permit
                // An existing durable intent without a terminal receipt is an unresolved
                // side-effect boundary. It must stay UNKNOWN so the parent loop enters
                // recovery; reporting a clean NOT_RUN would hide a possibly executed tool.
                ToolInvocationPreparation.Unresolved -> return unknownToolResult(
                    call,
                    "子代理调用已有未决执行意图，需恢复核对后才能继续。",
                ).also { recordTerminal(HarnessToolOutcome.UNKNOWN) }
                else -> return rejectedToolResult(call, "工具执行账本不可用，子代理调用未执行").also {
                    recordTerminal(HarnessToolOutcome.NOT_RUN)
                }
            }
            // 同主循环：回调缺失 = 没人能批准 = 拒绝，不能默认放行。
            // The callback can suspend across a UI lifecycle change.  Close the
            // durable intent before cancellation escapes; otherwise recovery
            // sees an in-flight invocation that the child loop will never run.
            val allowed = try {
                onRequireConfirmation?.invoke(call.name, actionDesc,
                    approvalDetails(call, evaluatedRisk)) ?: false
            } catch (cancelled: CancellationException) {
                // Cancellation may already mark this coroutine inactive before the
                // completion helper reaches its own journal write context. Keep the
                // pre-dispatch closure explicitly non-cancellable so the durable
                // intent cannot remain as an orphan INTENT row.
                delegationIdentity?.parentInvocationId?.let(preDispatchCancelledDelegations::add)
                val durableClosed = durablePermit?.let {
                    withContext(kotlinx.coroutines.NonCancellable) {
                        toolRegistry.completePreparedToolInvocation(
                            it,
                            ToolInvocationOutcome.NOT_RUN,
                            "subagent-approval-cancelled",
                        )
                    }
                } ?: true
                if (!durableClosed) {
                    Log.e(TAG, "子代理审批取消回执未持久化：tool=${call.name}")
                    recordTerminal(HarnessToolOutcome.UNKNOWN)
                    throw cancelled
                }
                recordTerminal(HarnessToolOutcome.NOT_RUN)
                throw cancelled
            }
            if (!allowed) {
                val durableClosed = durablePermit?.let {
                    toolRegistry.completePreparedToolInvocation(
                        it,
                        ToolInvocationOutcome.DECLINED,
                        "user-declined",
                    )
                } ?: true
                if (!durableClosed) {
                    // A failed terminal write is UNKNOWN, never a confirmed
                    // denial.  The parent loop must surface recovery instead of
                    // letting the child report a clean DECLINED result.
                    Log.e(TAG, "子代理拒绝回执未持久化：tool=${call.name}")
                    return unknownToolResult(call, "拒绝结果未能持久化，需恢复核对。").also {
                        recordTerminal(HarnessToolOutcome.UNKNOWN)
                    }
                }
                toolRegistry.recordDenial(call)
                Log.i(TAG, "子代理工具被拒绝：tool=" + call.name)
                return rejectedToolResult(call, "主人已在手腕端拒绝执行此操作").also {
                    recordTerminal(HarnessToolOutcome.DECLINED)
                }
            }
        }

        // 审批可能耗尽剩余时间。实际执行前再次核对，避免过期同意触发副作用。
        try {
            coroutineContext.ensureActive()
            if (isCancelled) throw CancellationException("cancelled")
            taskBudget.requireModelTime()
        } catch (cancelled: CancellationException) {
            delegationIdentity?.parentInvocationId?.let(preDispatchCancelledDelegations::add)
            val durableClosed = durablePermit?.let {
                withContext(kotlinx.coroutines.NonCancellable) {
                    toolRegistry.completePreparedToolInvocation(
                        it,
                        ToolInvocationOutcome.NOT_RUN,
                        "subagent-cancelled-before-dispatch",
                    )
                }
            } ?: true
            if (!durableClosed) {
                Log.e(TAG, "子代理取消前回执未持久化：tool=${call.name}")
                recordTerminal(HarnessToolOutcome.UNKNOWN)
                throw cancelled
            }
            recordTerminal(HarnessToolOutcome.NOT_RUN)
            throw cancelled
        } catch (expired: ModelCallRejected) {
            val durableClosed = durablePermit?.let {
                toolRegistry.completePreparedToolInvocation(
                    it,
                    ToolInvocationOutcome.NOT_RUN,
                    "subagent-model-time-exhausted",
                )
            } ?: true
            if (!durableClosed) {
                Log.e(TAG, "子代理超时回执未持久化：tool=${call.name}")
            }
            recordTerminal(if (durableClosed) HarnessToolOutcome.NOT_RUN else HarnessToolOutcome.UNKNOWN)
            toolRegistry.recordDenial(call)
            throw expired
        }
        return try {
            withContext(ToolInvocationContextElement(invocationId)) {
                (durablePermit?.let { toolRegistry.executePreparedTool(call, preparedPolicy, it) }
                    ?: toolRegistry.executePreparedTool(
                        call, preparedPolicy, runIdentity, invocationId, approvalRef = invocationId,
                    ))
            }.also { result ->
                    val status = runCatching { JSONObject(result.output).optString("status") }.getOrNull()
                    recordTerminal(
                        when {
                            status == "unknown" -> HarnessToolOutcome.UNKNOWN
                            result.isError || status == "failed" || status == "error" -> HarnessToolOutcome.FAILED
                            status == "rejected" -> HarnessToolOutcome.DECLINED
                            else -> HarnessToolOutcome.REPORTED_OK
                        }
                    )
                }
        } catch (cancelled: CancellationException) {
            // ToolRegistry records its durable invocation receipt before rethrowing
            // cancellation.  Keep the Harness sidecar in the same terminal state;
            // otherwise a TOOL_REQUESTED row would remain without a child terminal
            // event and recovery could not distinguish an interrupted call from an
            // in-flight one.  UNKNOWN is deliberate: cancellation may have crossed
            // the effect admission boundary, so NOT_RUN would be unsafe.
            recordTerminal(HarnessToolOutcome.UNKNOWN)
            throw cancelled
        }
    }

    private fun toolBudgetRefusalJson(message: String): String {
        val detail = runCatching {
            JSONObject().apply {
                put("status", "error")
                put("error_type", StepBudgetGate.ERROR_TOOL_BUDGET_EXCEEDED)
                put("message", message)
            }.toString()
        }.getOrNull()
        return detail?.takeIf { it.isNotBlank() }
            ?: (StepBudgetGate.ERROR_TOOL_BUDGET_EXCEEDED + ": " + message)
    }

    /** Stable, privacy-minimal identity for one logical tool call in a run. */
    private fun durableInvocationId(
        runIdentity: AgentRunIdentity,
        turnOrdinal: Int,
        callOrdinal: Int,
        call: ToolCall,
    ): String = DurableInvocationIdentity.create(
        runId = runIdentity.runId,
        turnOrdinal = turnOrdinal,
        callOrdinal = callOrdinal,
        providerCallId = call.id.takeIf { PROVIDER_CALL_ID.matches(it) },
        toolName = call.name,
        argumentDigest = AuditLogStore.digestArguments(call.arguments),
    )

    /** 子代理工具被拦下时回给它的结构化回执：让子代理知道这条路走不通，而不是当成功继续编。 */
    private fun rejectedToolResult(call: ToolCall, message: String): ToolResult = ToolResult(
        toolCallId = call.id,
        toolName = call.name,
        output = JSONObject().apply {
            put("status", "rejected")
            put("message", message)
        }.toString(),
        isError = true
    )

    /** Durable terminal write failed: never let the child turn this into a clean denial. */
    private fun unknownToolResult(call: ToolCall, message: String): ToolResult = ToolResult(
        toolCallId = call.id,
        toolName = call.name,
        output = JSONObject().apply {
            put("status", "unknown")
            put("error_type", "tool_result_unknown")
            put("message", message)
            put("verified", false)
        }.toString(),
        isError = true
    )

    /**
     * 子代理的模型请求：非流式、单次往返，用子代理自己的 history 与工具集组装请求。
     * 全程不碰 conversationHistory，主时间线状态也不参与。
     */
    private suspend fun requestSubAgentTurn(
        history: List<ChatMessage>,
        catalog: List<ToolDefinition>,
        taskBudget: TaskBudget
    ): SubAgentTurn = withContext(Dispatchers.IO) {
        val budget = taskBudget.subModelCalls
        val shared = sharedMainModelBudget() != null
        if (isCancelled) throw CancellationException("cancelled")
        if (preferences.wifiOnlyRequests && !hasWifiNetwork()) {
            throw IllegalStateException("已开启「仅 WiFi 请求」：当前没有可用的 WiFi 网络")
        }
        var conn: HttpURLConnection? = null
        try {
            val effective = resolveEffectiveSettings()
            val tools = toolRegistry.currentModelDefinitions(effective.capabilities.supportsToolCall,
                catalog.map { it.name }.toSet())
            var retriesLeft = preferences.requestRetries
            val usesLegacySubAgentBody =
                effective.protocol == ApiProtocol.OPENAI_CHAT || effective.protocol == ApiProtocol.AZURE_OPENAI
            val endpoint: String
            val requestHeaders: Map<String, String>
            val requestPayload: JSONObject
            if (usesLegacySubAgentBody) {
                endpoint = if (preferences.baseUrl.endsWith("/")) {
                    preferences.baseUrl + "chat/completions"
                } else {
                    preferences.baseUrl + "/chat/completions"
                }
                requestHeaders = mergedCustomHeaders(
                    preferences,
                    mapOf(
                        "Content-Type" to "application/json; charset=utf-8",
                        "Accept" to "application/json",
                        "Authorization" to "Bearer " + preferences.apiKey.trim()
                    )
                )
                val body = buildSubAgentRequestBody(
                    preferences,
                    history,
                    tools,
                    allowParallelToolCalls = parallelToolCallsAllowed(),
                )
                body.apply {
                    put("model", effective.modelId)
                    put("temperature", effective.temperature)
                    put("max_tokens", effective.maxOutputTokens)
                    put("top_p", effective.topP)
                    if (!parallelToolCallsAllowed() && has("tools")) {
                        put("parallel_tool_calls", false)
                    }
                    if (!effective.capabilities.supportsToolCall) {
                        remove("tools")
                        remove("tool_choice")
                        remove("parallel_tool_calls")
                    }
                }
                requestPayload = body
            } else {
                val spec = buildProtocolRequestSpec(
                    preferences = preferences,
                    history = history,
                    toolDefinitions = tools,
                    reasoningEffort = requestReasoningEffort(preferences),
                    supportsToolCall = effective.capabilities.supportsToolCall,
                    protocol = effective.protocol,
                    imageDetail = preferences.imageDetail,
                    effectiveSettings = effective,
                    forceStream = false,
                    // SubAgentRunner already supplied the bounded, request-scoped
                    // projection.  Preserve selected older evidence and recovery
                    // receipts instead of applying a second tail trim here.
                    preprojectedContext = true,
                )
                endpoint = spec.endpoint
                requestHeaders = spec.headers + ("Accept" to "application/json")
                requestPayload = mapToJsonObject(spec.body)
            }
            val payload = requestPayload.toString()
            val payloadMeta = streamPayloadMeta(endpoint, payload)
            var dispatchedAttempts = 0
            while (true) {
                if (isCancelled) throw CancellationException("cancelled")
                unregisterConnection(conn)
                runCatching { conn?.disconnect() }
                coroutineContext.ensureActive()
                val remainingMs = taskBudget.requireModelTime()
                budget.consume(payloadMeta.fingerprint)
                val activeConn = NetworkGate.openConnection(URL(endpoint), activeProxyUrl(preferences)).apply {
                    requestMethod = "POST"
                    requestHeaders.forEach { (k, v) -> setRequestProperty(k, v) }
                    connectTimeout = SUB_AGENT_CONNECT_TIMEOUT_MS.coerceAtMost(remainingMs)
                    readTimeout = preferences.subagentReadTimeoutMs.toInt().coerceAtMost(remainingMs)
                    if (shared) {
                        instanceFollowRedirects = false
                        if (payloadMeta.byteLength <= Int.MAX_VALUE) {
                            setFixedLengthStreamingMode(payloadMeta.byteLength.toInt())
                        } else {
                            setFixedLengthStreamingMode(payloadMeta.byteLength)
                        }
                    }
                    doOutput = true
                }
                conn = activeConn
                registerConnection(activeConn)
                if (isCancelled) throw CancellationException("cancelled")
                taskBudget.requireModelTime()
                val responseCode = try {
                    taskBudget.dispatches.mark(ModelDispatchRoute.SUB_AGENT, dispatchedAttempts++ > 0)
                    activeConn.outputStream.use { writeUtf8Chunked(it, payload) }
                    activeConn.responseCode
                } catch (e: IOException) {
                    if (isCancelled) throw CancellationException("cancelled")
                    coroutineContext.ensureActive()
                    taskBudget.requireModelTime()
                    if (retriesLeft > 0) {
                        val attempt = preferences.requestRetries - retriesLeft
                        retriesLeft--
                        val backoff = RetryBackoffPolicy.delayMs(
                            attempt = attempt,
                            baseDelayMs = preferences.retryBackoffMs.toLong(),
                        )
                        if (backoff > 0L) delay(backoff.coerceAtMost(taskBudget.remainingModelMs()))
                        continue
                    }
                    if (shared) throw IOException("子代理模型请求失败")
                    throw e
                }
                coroutineContext.ensureActive()
                taskBudget.requireModelTime()
                if (responseCode in 200..299) break
                val errorBody = readBoundedErrorStream(activeConn.errorStream)
                taskBudget.requireModelTime()
                if ((responseCode >= 500 || RetryBackoffPolicy.isRetryableStatus(responseCode)) && retriesLeft > 0) {
                    val attempt = preferences.requestRetries - retriesLeft
                    retriesLeft--
                    val retryAfter = activeConn.getHeaderField("Retry-After")
                    val backoff = RetryBackoffPolicy.delayMs(
                        attempt = attempt,
                        retryAfterHeader = retryAfter,
                        baseDelayMs = preferences.retryBackoffMs.toLong(),
                    )
                    if (backoff > 0L) delay(backoff.coerceAtMost(taskBudget.remainingModelMs()))
                    continue
                }
                throw IllegalStateException("HTTP " + responseCode + if (shared) "" else ": " + errorBody.take(200))
            }
            val bounded = try {
                InputStreamReader(conn!!.inputStream, Charsets.UTF_8).use { reader ->
                    readBoundedText(reader, MAX_RESPONSE_CHARS) {
                        if (isCancelled) throw CancellationException("cancelled")
                        taskBudget.requireModelTime()
                    }
                }
            } catch (e: IOException) {
                if (isCancelled) throw CancellationException("cancelled")
                throw e
            }
            coroutineContext.ensureActive()
            if (bounded.truncated) {
                throw IOException("子代理响应体超过 " + (MAX_RESPONSE_CHARS / 1024) + "K 字符")
            }
            val payloadText = bounded.text
            val events = if (usesLegacySubAgentBody) {
                val root = JSONObject(payloadText)
                val errObj = root.optJSONObject("error")
                if (errObj != null) {
                    ModelStreamParser.parseErrorObjectDeltas(errObj)
                } else {
                    val choice = root.optJSONArray("choices")?.optJSONObject(0)
                    val message = choice?.optJSONObject("message")
                        ?: throw IllegalStateException("响应缺少 choices[0].message")
                    buildList {
                        addAll(ModelStreamParser.messageEvents(message))
                        choice.optString("finish_reason").takeIf { it.isNotBlank() }?.let { add(StreamDelta.Finish(it)) }
                    }
                }
            } else {
                parseProtocolWholeBodyEvents(payloadText, effective.protocol)
            }

            // 复用主链路的同一套解析器与累加器：非流式回包的分片拼装规则不需要第二份实现
            val accumulator = StreamAccumulator()
            accumulator.applyAll(events)
            terminalModelFailure(accumulator)?.let { throw IllegalStateException(it) }
            SubAgentTurn(
                content = accumulator.content,
                reasoning = accumulator.reasoning,
                toolCalls = accumulator.toolCalls(),
                syntheticToolIds = effective.protocol == ApiProtocol.GEMINI_NATIVE,
            )
        } finally {
            unregisterConnection(conn)
            runCatching { conn?.disconnect() }
        }
    }

    /**
     * 子代理的 system 头：沿用宿主四段契约与实时遥测，再补一段子代理专属说明。
     * 子代理看不到主对话，因此必须在提示里明确"自己查清事实再回结论"。
     */
    private fun buildSubAgentSystemPrompt(): String {
        val sections = AgentSystemPrompt.SECTION_RES_IDS.map { resId ->
            runCatching { context.getString(resId) }.getOrDefault("")
        }
        val base = AgentSystemPrompt.compose(
            sections = sections,
            memoryHeader = "",
            telemetryBlock = buildDynamicTelemetryBlock(),
            customPrompt = styledCustomPrompt()
        )
        val subAgentRules = runCatching {
            context.getString(R.string.agent_subagent_system_prompt)
        }.getOrDefault("")
        return listOf(base, subAgentRules.trim()).filter { it.isNotEmpty() }.joinToString("\n\n")
    }

    companion object {
        private val HARNESS_DETAIL_CODE = Regex("^[A-Za-z0-9_.:-]{1,64}$")
        private val PROVIDER_CALL_ID = Regex("^[A-Za-z0-9_.:-]{1,256}$")
        // 上下文摘要上限 4 秒；审批风险说明收紧到 1.8 秒避免弹出延迟过久
        private const val NARRATION_TIMEOUT_MS = 4000L
        private const val RISK_NARRATION_TIMEOUT_MS = 1800L
        private const val NARRATION_SOCKET_TIMEOUT_MS = 1600

        // 子代理单次连接上限也受本次任务的剩余时间约束。
        private const val SUB_AGENT_CONNECT_TIMEOUT_MS = 15000

        suspend fun fetchRemoteModels(
            baseUrl: String,
            apiKey: String,
            context: Context? = null,
            wifiOnly: Boolean = false,
            proxyUrl: String = "",
            customHeadersJson: String = "",
        ): Pair<Long, List<String>> = withContext(Dispatchers.IO) {
            if (wifiOnly && !NetworkGate.hasWifiNetwork(context)) return@withContext -1L to emptyList()
            val startTime = System.currentTimeMillis()
            val urlStr = modelsUrl(baseUrl)
            if (urlStr.isEmpty()) return@withContext -1L to emptyList()
            var conn: HttpURLConnection? = null
            try {
                val url = URL(urlStr)
                conn = NetworkGate.openConnection(url, proxyUrl)
                conn.requestMethod = "GET"
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                if (apiKey.isNotBlank()) {
                    conn.setRequestProperty("Authorization", "Bearer ${apiKey.trim()}")
                }
                conn.setRequestProperty("Content-Type", "application/json")
                NetworkGate.parseHeadersJson(customHeadersJson).forEach { (k, v) ->
                    conn.setRequestProperty(k, v)
                }

                val code = conn.responseCode
                val latency = System.currentTimeMillis() - startTime
                if (code in 200..299) {
                    val bounded = InputStreamReader(conn.inputStream, Charsets.UTF_8).use { reader ->
                        readBoundedText(reader, MAX_RESPONSE_CHARS)
                    }
                    if (bounded.truncated) return@withContext -1L to emptyList()
                    val json = JSONObject(bounded.text)
                    val dataArr = json.optJSONArray("data")
                    val result = mutableListOf<String>()
                    if (dataArr != null) {
                        for (i in 0 until dataArr.length()) {
                            val id = dataArr.optJSONObject(i)?.optString("id")
                            if (!id.isNullOrBlank()) {
                                result.add(id)
                            }
                        }
                    }
                    latency to result
                } else {
                    // 非 2xx 也要把 errorStream 读掉/关掉，否则这条连接要等 GC 才归还
                    runCatching { conn.errorStream?.close() }
                    -1L to emptyList()
                }
            } catch (e: Exception) {
                -1L to emptyList()
            } finally {
                runCatching { conn?.disconnect() }
            }
        }

        /**
         * 模型清单的 URL：**别把版本段拼两遍**。
         *
         * 旧实现一律 `$base/v1/models` —— 用户把 Base URL 填成 OpenAI 风格
         * `https://api.openai.com/v1` 时就变成 `/v1/v1/models`，404 → 模型清单恒空，
         * 而且被 `-1L to emptyList()` 静默吞掉，界面上只表现为"实拉模型永远失败"。
         */
        internal fun modelsUrl(baseUrl: String): String {
            val base = baseUrl.trim().trimEnd('/')
            if (base.isEmpty()) return ""
            if (base.endsWith("/models")) return base
            if (base.endsWith("/v1")) return "$base/models"
            return "$base/v1/models"
        }

        /** SSE 兜底最多留多少原始字符：够装一整段 chat completion，又不至于让内存跟着响应体涨。 */
        internal const val FALLBACK_RAW_LIMIT = 512 * 1024

        /** 非流式与流式响应体上限（字符）。超过就中止，不把半截或巨型响应交给解析器。 */
        internal const val MAX_RESPONSE_CHARS = 4 * 1024 * 1024

        /** HTTP 错误响应体上限（字符）。超出时截断并附带标记。 */
        internal const val MAX_ERROR_CHARS = 64 * 1024
        internal const val ERROR_TRUNCATION_MARKER = "\n...[truncated]"
    }
}

internal data class BoundedReadResult(val text: String, val truncated: Boolean)

internal sealed class BoundedLine {
    data class Line(val text: String) : BoundedLine()
    object Eof : BoundedLine()
    data class TooLarge(val limitChars: Int, val cumulative: Boolean) : BoundedLine()
}

/**
 * Character-bounded line reader for SSE/NDJSON streams. Enforces both per-line and cumulative
 * character limits while reading into a fixed buffer, so a single giant line without newlines
 * never allocates an unbounded String first. [onProgress] runs before blocking reads and after
 * each buffer fill so callers can enforce wall-clock deadlines even on heartbeat-only streams.
 */
internal class BoundedLineReader(
    private val reader: Reader,
    private val maxLineChars: Int,
    private val maxTotalChars: Int,
    private val onProgress: () -> Unit = {},
) : java.io.Closeable {
    private val buffer = CharArray(minOf(8192, maxOf(1, minOf(maxLineChars, maxTotalChars))))
    private var pos = 0
    private var limit = 0
    private var totalChars = 0L
    private var skipNextLf = false
    private val lineBuilder = StringBuilder()

    fun hasBufferedOrReady(): Boolean = pos < limit || reader.ready()

    fun readLine(): BoundedLine {
        lineBuilder.setLength(0)
        while (true) {
            if (pos >= limit) {
                onProgress()
                val read = reader.read(buffer, 0, buffer.size)
                onProgress()
                if (read < 0) {
                    return if (lineBuilder.isNotEmpty()) {
                        val text = lineBuilder.toString()
                        lineBuilder.setLength(0)
                        BoundedLine.Line(text)
                    } else {
                        BoundedLine.Eof
                    }
                }
                pos = 0
                limit = read
            }
            while (pos < limit) {
                val ch = buffer[pos++]
                totalChars++
                if (totalChars > maxTotalChars.toLong()) {
                    lineBuilder.setLength(0)
                    return BoundedLine.TooLarge(maxTotalChars, cumulative = true)
                }
                if (skipNextLf) {
                    skipNextLf = false
                    if (ch == '\n') continue
                }
                if (ch == '\n') {
                    val text = lineBuilder.toString()
                    lineBuilder.setLength(0)
                    return BoundedLine.Line(text)
                }
                if (ch == '\r') {
                    skipNextLf = true
                    val text = lineBuilder.toString()
                    lineBuilder.setLength(0)
                    return BoundedLine.Line(text)
                }
                if (lineBuilder.length >= maxLineChars) {
                    lineBuilder.setLength(0)
                    return BoundedLine.TooLarge(maxLineChars, cumulative = false)
                }
                lineBuilder.append(ch)
            }
        }
    }

    override fun close() {
        reader.close()
    }
}

/** Reads at most [maxChars] characters from [reader], never constructing an unbounded String first. */
internal fun readBoundedText(
    reader: Reader,
    maxChars: Int,
    truncationMarker: String? = null,
    onChunk: (() -> Unit)? = null,
): BoundedReadResult {
    require(maxChars >= 0) { "maxChars must be non-negative" }
    val sb = StringBuilder()
    val bufSize = minOf(8192, maxOf(1, maxChars))
    val buffer = CharArray(bufSize)
    var totalRead = 0
    while (true) {
        onChunk?.invoke()
        val remainingBeforeOverflow = (maxChars.toLong() + 1L - totalRead.toLong()).coerceAtLeast(1L)
        val toRead = minOf(buffer.size.toLong(), remainingBeforeOverflow).toInt()
        val read = reader.read(buffer, 0, toRead)
        if (read < 0) break
        totalRead += read
        if (totalRead > maxChars) {
            val allowed = maxChars - sb.length
            if (truncationMarker == null) {
                return BoundedReadResult("", truncated = true)
            }
            if (allowed > 0) sb.append(buffer, 0, allowed)
            if (maxChars > truncationMarker.length) {
                var cut = maxChars - truncationMarker.length
                if (cut > 0 && cut <= sb.length && sb[cut - 1].isHighSurrogate()) cut--
                sb.setLength(cut)
                sb.append(truncationMarker)
            } else if (sb.length > maxChars) {
                sb.setLength(maxChars)
            }
            return BoundedReadResult(sb.toString(), truncated = true)
        }
        sb.append(buffer, 0, read)
    }
    return BoundedReadResult(sb.toString(), truncated = false)
}

internal fun readBoundedErrorStream(
    stream: InputStream?,
    maxChars: Int = AgentDispatcher.MAX_ERROR_CHARS,
): String {
    if (stream == null) return ""
    return InputStreamReader(stream, Charsets.UTF_8).use { reader ->
        readBoundedText(reader, maxChars, AgentDispatcher.ERROR_TRUNCATION_MARKER).text
    }
}

/** Appends [rawLine] (plus newline when room remains) without exceeding [limit] characters. */
internal fun appendFallbackLine(
    rawForFallback: StringBuilder,
    rawLine: String,
    limit: Int = AgentDispatcher.FALLBACK_RAW_LIMIT,
) {
    val remaining = limit - rawForFallback.length
    if (remaining <= 0) return
    if (rawLine.length <= remaining) {
        rawForFallback.append(rawLine)
        if (rawForFallback.length < limit) rawForFallback.append('\n')
    } else {
        rawForFallback.append(rawLine, 0, remaining)
    }
}

internal data class StreamedPayloadMeta(val fingerprint: ByteArray, val byteLength: Long)

private fun forEachUtf8Chunk(text: String, onChunk: (ByteArray, Int) -> Unit) {
    if (text.isEmpty()) return
    val encoder = Charsets.UTF_8.newEncoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    val charBuf = CharBuffer.allocate(2048)
    val byteArray = ByteArray(4096)
    val byteBuf = ByteBuffer.wrap(byteArray)
    var offset = 0
    while (offset < text.length) {
        val copyLen = minOf(charBuf.remaining(), text.length - offset)
        charBuf.put(text, offset, offset + copyLen)
        offset += copyLen
        charBuf.flip()
        val endOfInput = offset >= text.length
        while (true) {
            val result = encoder.encode(charBuf, byteBuf, endOfInput)
            if (byteBuf.position() > 0) {
                onChunk(byteArray, byteBuf.position())
                byteBuf.clear()
            }
            if (!result.isOverflow) break
        }
        charBuf.compact()
    }
    while (true) {
        val result = encoder.flush(byteBuf)
        if (byteBuf.position() > 0) {
            onChunk(byteArray, byteBuf.position())
            byteBuf.clear()
        }
        if (!result.isOverflow) break
    }
}

/**
 * Computes SHA-256(endpoint_utf8 || 0x00 || payload_utf8) and exact UTF-8 byte length incrementally
 * without allocating a full-size UTF-8 ByteArray copy of [payload].
 */
internal fun streamPayloadMeta(endpoint: String, payload: String): StreamedPayloadMeta {
    val digest = MessageDigest.getInstance("SHA-256")
    forEachUtf8Chunk(endpoint) { bytes, length -> digest.update(bytes, 0, length) }
    digest.update(0.toByte())
    var byteLength = 0L
    forEachUtf8Chunk(payload) { bytes, length ->
        digest.update(bytes, 0, length)
        byteLength += length
    }
    return StreamedPayloadMeta(digest.digest(), byteLength)
}

internal fun writeUtf8Chunked(output: OutputStream, payload: String) {
    forEachUtf8Chunk(payload) { bytes, length -> output.write(bytes, 0, length) }
    output.flush()
}

/**
 * 整段响应按普通 chat completion JSON 解析（SSE 兜底）。
 *
 * 什么时候需要它：网关忽略 `Accept: text/event-stream`、直接回 200 + 一整段 JSON。
 * 那时每一行都不以 `data:` 开头，SSE 累加器一个字都收不到 —— 界面上就是"模型回了空消息"，
 * 而且没有任何错误提示（比报错更难查）。
 *
 * @return 解析出的事件；不是合法 JSON / 没有 choices 时返回空表，调用方据此保持原样。
 */
internal fun parseWholeBodyEvents(raw: String): List<StreamDelta> =
    parseProtocolWholeBodyEvents(raw, ApiProtocol.OPENAI_CHAT)

internal fun parseProtocolWholeBodyEvents(raw: String, protocol: ApiProtocol): List<StreamDelta> {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return emptyList()
    return try {
        when (protocol) {
            ApiProtocol.ANTHROPIC_MESSAGES -> parseAnthropicWholeBody(JSONObject(trimmed))
            ApiProtocol.GEMINI_NATIVE -> ModelStreamParser.geminiEvents(
                com.example.myapplication.agent.remote.ConsoleJson.parseObject(trimmed).orEmpty()
            )
            ApiProtocol.OPENAI_RESPONSES -> parseResponsesWholeBody(JSONObject(trimmed))
            ApiProtocol.OPENAI_CHAT, ApiProtocol.AZURE_OPENAI -> {
                val root = JSONObject(trimmed)
                root.optJSONObject("error")?.let { errObj ->
                    return ModelStreamParser.parseErrorObjectDeltas(errObj)
                }
                val choice = root.optJSONArray("choices")?.optJSONObject(0)
                val message = choice?.optJSONObject("message") ?: return emptyList()
                buildList {
                    addAll(ModelStreamParser.messageEvents(message))
                    choice.optString("finish_reason").takeIf { it.isNotBlank() }?.let { add(StreamDelta.Finish(it)) }
                }
            }
        }
    } catch (_: Throwable) {
        emptyList()
    }
}

private fun parseResponsesWholeBody(root: JSONObject): List<StreamDelta> {
    val events = mutableListOf<StreamDelta>()
    root.optJSONObject("error")?.let { errObj ->
        val code = errObj.optString("code").ifBlank { errObj.optString("type") }.ifBlank { "response_failed" }
        val message = errObj.optString("message").ifBlank { "模型响应失败: $code" }
        events += StreamDelta.Error(code = code, message = message, terminal = true, onlyIfEmpty = false)
    }
    val outputArr = root.optJSONArray("output")
    if (outputArr != null) {
        for (i in 0 until outputArr.length()) {
            val item = outputArr.optJSONObject(i) ?: continue
            when (item.optString("type")) {
                "reasoning" -> {
                    val summaryArr = item.optJSONArray("summary")
                    if (summaryArr != null) {
                        for (j in 0 until summaryArr.length()) {
                            val part = summaryArr.optJSONObject(j) ?: continue
                            part.optString("text").takeIf { it.isNotEmpty() }?.let {
                                events += StreamDelta.Reasoning(it)
                            }
                        }
                    }
                    val contentArr = item.optJSONArray("content")
                    if (contentArr != null) {
                        for (j in 0 until contentArr.length()) {
                            val part = contentArr.optJSONObject(j) ?: continue
                            part.optString("text").takeIf { it.isNotEmpty() }?.let {
                                events += StreamDelta.Reasoning(it)
                            }
                        }
                    }
                }
                "function_call" -> {
                    val callId = item.optString("call_id").ifBlank { item.optString("id") }.ifBlank { null }
                    val name = item.optString("name")
                    val arguments = item.optString("arguments", "{}")
                    if (name.isNotBlank()) {
                        events += StreamDelta.ToolCall(
                            index = i,
                            id = callId,
                            nameDelta = name,
                            argumentsDelta = arguments
                        )
                    }
                }
                "refusal" -> {
                    val refusal = item.optString("refusal").ifBlank { item.optString("text") }.ifBlank { "模型拒绝了该请求" }
                    events += StreamDelta.Error(
                        code = "refusal",
                        message = refusal,
                        terminal = true,
                        onlyIfEmpty = true,
                        replaceMessage = true,
                    )
                }
                "message" -> {
                    val contentArr = item.optJSONArray("content")
                    if (contentArr != null) {
                        for (j in 0 until contentArr.length()) {
                            val part = contentArr.optJSONObject(j) ?: continue
                            val partType = part.optString("type")
                            if (partType == "refusal") {
                                val refusal = part.optString("refusal")
                                    .ifBlank { part.optString("text") }
                                    .ifBlank { "模型拒绝了该请求" }
                                events += StreamDelta.Error(
                                    code = "refusal",
                                    message = refusal,
                                    terminal = true,
                                    onlyIfEmpty = true,
                                    replaceMessage = true,
                                )
                            } else if (partType == "output_text" || partType == "text" || partType.isEmpty()) {
                                part.optString("text").takeIf { it.isNotEmpty() }?.let {
                                    events += StreamDelta.Content(it)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (events.none { it is StreamDelta.Content }) {
        root.optString("output_text").takeIf { it.isNotEmpty() }?.let {
            events += StreamDelta.Content(it)
        }
    }
    val status = root.optString("status").takeIf { it.isNotBlank() }
    if (status != null) {
        events += StreamDelta.Finish(status)
        when (status.lowercase(Locale.ROOT)) {
            "failed" -> if (events.none { it is StreamDelta.Error && !it.onlyIfEmpty }) {
                events += StreamDelta.Error(
                    code = "response_failed",
                    message = "模型响应失败",
                    terminal = true,
                    onlyIfEmpty = false,
                )
            }
            "incomplete" -> {
                val reason = root.optJSONObject("incomplete_details")?.optString("reason")
                    ?.takeIf { it.isNotBlank() } ?: "incomplete"
                events += StreamDelta.Error(
                    code = "incomplete",
                    message = "模型响应未完成: $reason",
                    terminal = true,
                    onlyIfEmpty = false,
                )
            }
        }
    }
    root.optJSONObject("usage")?.let { usage ->
        val inputTokens = usage.optInt("input_tokens", 0)
        val outputTokens = usage.optInt("output_tokens", 0)
        val totalTokens = usage.optInt("total_tokens", inputTokens + outputTokens)
        events += StreamDelta.Usage(inputTokens, outputTokens, totalTokens)
    }
    return events
}

/**
 * 请求体 model 字段的唯一取值点。
 *
 * 手势切模型改的是 preferences.modelName，而每一轮请求都在发车前现读这里 ——
 * 于是"按一下侧键"与"下一个请求用哪个模型"之间只有这一处取值，单测可以直接断言它跟着变
 * （见 GestureDrainConsumptionTest）。
 */
internal fun requestModelName(preferences: AgentPreferences): String = preferences.modelName

/**
 * 请求体 reasoning_effort 的唯一取值点（主循环与子代理共用）。
 *
 * 两道约束：defaultThinkingEnabled 总闸 + 模型是否认识这个字段。
 * 两个请求体都只从这里取值，任何一处漏掉都会让那条链路按供应商默认档跑。
 */
internal fun requestReasoningEffort(preferences: AgentPreferences): String? {
    if (!preferences.defaultThinkingEnabled) return null
    val id = preferences.modelName
    val config = ModelConfigCodec.decode(preferences.modelConfigsJson).findById(id)
    if (config?.supportsThinking == false) return null
    if (config?.protocol == ApiProtocol.ANTHROPIC_MESSAGES || config?.protocol == ApiProtocol.GEMINI_NATIVE) return null
    config?.customReasoningEffort?.let { return it }
    val effort = config?.reasoningEffortOverride ?: ReasoningEffort.fromStored(preferences.reasoningEffort)
    return if (config?.supportsThinking == true) effort.apiValue else ReasoningEffortPolicy.bodyValue(id, effort)
}

/**
 * 主循环请求体：系统头排最前、对话按 maxContextTurns 在请求侧裁剪、工具清单每轮现读。
 *
 * [reasoningEffort] 由调用方持有：供应商明确拒收该字段时，主循环要把它置空后重建一次请求体。
 */
internal fun buildMainRequestBody(
    preferences: AgentPreferences,
    history: List<ChatMessage>,
    toolDefinitions: List<ToolDefinition>,
    reasoningEffort: String?,
    supportsToolCall: Boolean = true,
    effectiveSettings: EffectiveModelSettings? = null,
    /** Input has already been projected and bounded by the dispatcher context adapter. */
    preprojectedContext: Boolean = false,
    allowParallelToolCalls: Boolean = preferences.parallelToolCalls,
): JSONObject = JSONObject().apply {
    val modelName = effectiveSettings?.modelId ?: requestModelName(preferences)
    put("model", modelName)
    put("temperature", effectiveSettings?.temperature ?: preferences.temperature)
    put("max_tokens", effectiveSettings?.maxOutputTokens ?: preferences.maxOutputTokens)
    put("top_p", preferences.samplingTopP)
    effectiveSettings?.topP?.let { put("top_p", it) }
    if (preferences.streamMode) {
        put("stream", true)
    }
    reasoningEffort?.let { put("reasoning_effort", it) }
    if (effectiveSettings != null) {
        val thinkingPayload = ThinkingPayloadPolicy.buildPayload(
            protocol = ApiProtocol.OPENAI_CHAT,
            modelId = modelName,
            supportsThinking = effectiveSettings.capabilities.supportsThinking && preferences.defaultThinkingEnabled,
            effort = effectiveSettings.reasoningEffort,
            thinkingBudgetTokens = effectiveSettings.capabilities.thinkingBudgetTokens
        )
        thinkingPayload.forEach { (k, v) ->
            if (k != "reasoning_effort" && k != "stub_unexpected") put(k, valueToJson(v))
        }
    }
    val msgs = JSONArray()
    val turnsLimit = preferences.maxContextTurns
    val systemMsg = history.firstOrNull { it.role == AgentRole.SYSTEM }
    // 按条数裁剪最容易切在"assistant 发起 → tool 返回"中间：切完必须以 assistant/user 开头，
    // 否则第一条是孤儿回执，上游整单 400（表现是整段对话卡在"网络通信异常"）。
    val sourceDialog = history.filter { it.role != AgentRole.SYSTEM }
    // A Folio projection may intentionally reinsert selected older evidence. Do not apply a
    // second tail trim here, or the selected evidence would be dropped again before serialization.
    val dialogMsgs = (if (preprojectedContext) sourceDialog else ConversationWindow.trimRecentTurns(sourceDialog, turnsLimit * 2))
        .let { ImageAttachmentProcessor.stripOlderHistoryImages(it, preferences.visionEnabled) }
    if (systemMsg != null) msgs.put(systemMsg.toJson(preferences.imageDetail))
    dialogMsgs.forEach { msgs.put(it.forPayload(preferences.toolResultMaxChars).toJson(preferences.imageDetail)) }
    put("messages", msgs)

    val filteredTools = if (supportsToolCall && ToolCallProtocolPolicy.shouldAttachTools(supportsToolCall, toolDefinitions)) {
        ToolCallProtocolPolicy.filterTools(supportsToolCall, toolDefinitions)
    } else {
        emptyList()
    }
    if (filteredTools.isNotEmpty()) {
        val tools = JSONArray()
        filteredTools.forEach { tools.put(it.toJson()) }
        put("tools", tools)
        put("tool_choice", "auto")
        if (!allowParallelToolCalls) {
            put("parallel_tool_calls", false)
        }
    }
}

private fun parseAnthropicWholeBody(root: JSONObject): List<StreamDelta> {
    if (root.optString("type") == "error") {
        val errObj = root.optJSONObject("error")
        return if (errObj != null) {
            ModelStreamParser.parseErrorObjectDeltas(errObj)
        } else {
            listOf(
                StreamDelta.Error(code = "provider_error", message = "模型服务返回错误", terminal = true, onlyIfEmpty = false),
                StreamDelta.Finish("error"),
                StreamDelta.Done,
            )
        }
    }
    root.optJSONObject("error")?.let { errObj ->
        return ModelStreamParser.parseErrorObjectDeltas(errObj)
    }
    val events = mutableListOf<StreamDelta>()
    val contentArr = root.optJSONArray("content")
    if (contentArr != null) {
        for (i in 0 until contentArr.length()) {
            val block = contentArr.optJSONObject(i) ?: continue
            when (block.optString("type")) {
                "thinking" -> block.optString("thinking").takeIf { it.isNotEmpty() }?.let {
                    events += StreamDelta.Reasoning(it)
                }
                "text" -> block.optString("text").takeIf { it.isNotEmpty() }?.let {
                    events += StreamDelta.Content(it)
                }
                "tool_use" -> {
                    val id = block.optString("id").ifBlank { null }
                    val name = block.optString("name")
                    val input = block.optJSONObject("input")?.toString() ?: "{}"
                    if (name.isNotBlank()) {
                        events += StreamDelta.ToolCall(index = i, id = id, nameDelta = name, argumentsDelta = input)
                    }
                }
            }
        }
    }
    root.optString("stop_reason").takeIf { it.isNotBlank() }?.let { events += StreamDelta.Finish(it) }
    root.optJSONObject("usage")?.let { usage ->
        val inputTokens = usage.optInt("input_tokens", 0)
        val outputTokens = usage.optInt("output_tokens", 0)
        events += StreamDelta.Usage(inputTokens, outputTokens, inputTokens + outputTokens)
    }
    return events
}


internal data class ProtocolRequestSpec(
    val protocol: ApiProtocol,
    val endpoint: String,
    val headers: Map<String, String>,
    val body: Map<String, Any?>
)

/**
 * 发送前校验图片附件闸门：
 * 未开 visionEnabled 或模型不支持识图时，在写入 conversationHistory 前直接拒绝。
 */
internal fun validateImageAttachmentGate(
    imageCount: Int,
    visionEnabled: Boolean,
    supportsVision: Boolean
): String? {
    if (imageCount <= 0) return null
    if (!visionEnabled) {
        return "未开启图片识别，请在设置 → 生成与模型中打开「图片识别」。"
    }
    if (!supportsVision) {
        return "当前模型不支持图片识别，请在模型设置中开启视觉能力或移除图片后再试。"
    }
    return null
}

/**
 * 当本轮 user 消息尚未获得任何 assistant 输出便发生 HTTP 400 / 网络失败时，
 * 回滚该未完成的用户轮次，防止失败的附带图片留在历史里污染后续文本轮。
 */
internal fun rollbackUnsentUserTurn(
    history: MutableList<ChatMessage>,
    userTurnIndex: Int
): Boolean {
    if (userTurnIndex !in history.indices) return false
    if (history[userTurnIndex].role != AgentRole.USER) return false
    val hasAssistantOutput = history.subList(userTurnIndex + 1, history.size)
        .any { it.role == AgentRole.ASSISTANT }
    if (hasAssistantOutput) return false
    while (history.size > userTurnIndex) {
        history.removeAt(history.lastIndex)
    }
    return true
}

/**
 * 纯 Kotlin 请求体装配规范（供 OpenAI Chat / Anthropic Messages / Gemini Native 复用与单测断言）。
 */
internal fun candidateApiKeys(preferences: AgentPreferences): List<String> {
    val primary = preferences.apiKey.trim()
    val profileKeys = preferences.providerProfiles().active()?.apiKeys.orEmpty()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
    return buildList {
        if (primary.isNotEmpty()) add(primary)
        profileKeys.forEach { if (it !in this) add(it) }
    }
}

internal fun activeProxyUrl(preferences: AgentPreferences): String {
    val profileProxy = preferences.providerProfiles().active()?.proxyUrl?.trim().orEmpty()
    return profileProxy.ifBlank { preferences.proxyUrl.trim() }
}

internal fun mergedCustomHeaders(
    preferences: AgentPreferences,
    baseHeaders: Map<String, String> = emptyMap(),
): Map<String, String> {
    val out = LinkedHashMap<String, String>(baseHeaders.size + 4)
    out.putAll(baseHeaders)
    out.putAll(NetworkGate.parseHeadersJson(preferences.customHeadersJson))
    val profileHeaders = preferences.providerProfiles().active()?.customHeadersJson
    out.putAll(NetworkGate.parseHeadersJson(profileHeaders))
    return out
}

internal fun buildProtocolRequestSpec(
    preferences: AgentPreferences,
    history: List<ChatMessage>,
    toolDefinitions: List<ToolDefinition>,
    reasoningEffort: String? = null,
    supportsToolCall: Boolean = true,
    protocol: ApiProtocol = ApiProtocol.OPENAI_CHAT,
    imageDetail: String = "auto",
    effectiveSettings: EffectiveModelSettings? = null,
    forceStream: Boolean? = null,
    apiKeyOverride: String? = null,
    /** Input has already been projected and bounded by the dispatcher context adapter. */
    preprojectedContext: Boolean = false,
    allowParallelToolCalls: Boolean = preferences.parallelToolCalls,
    /** Set false when the caller serializes the body through another builder to avoid duplicate work. */
    includeBody: Boolean = true,
): ProtocolRequestSpec {
    val streamFlag = forceStream ?: preferences.streamMode
    val resolvedApiKey = apiKeyOverride?.trim()?.ifEmpty { null } ?: preferences.apiKey.trim()
    val base = preferences.baseUrl.trim().trimEnd('/')
    val modelName = effectiveSettings?.modelId ?: requestModelName(preferences)
    val temperature = effectiveSettings?.temperature ?: preferences.temperature.toDouble()
    val topP = effectiveSettings?.topP ?: preferences.samplingTopP.toDouble()
    val maxTokens = effectiveSettings?.maxOutputTokens ?: preferences.maxOutputTokens

    if (!includeBody) {
        val endpoint = when (protocol) {
            ApiProtocol.ANTHROPIC_MESSAGES -> when {
                base.endsWith("/messages") -> base
                base.endsWith("/v1") -> "$base/messages"
                else -> "$base/v1/messages"
            }
            ApiProtocol.GEMINI_NATIVE -> if (base.contains(":generateContent") || base.contains(":streamGenerateContent")) {
                base
            } else {
                val action = if (streamFlag) "streamGenerateContent?alt=sse" else "generateContent"
                "$base/models/$modelName:$action"
            }
            ApiProtocol.OPENAI_RESPONSES -> if (base.endsWith("/responses")) base else "$base/responses"
            ApiProtocol.OPENAI_CHAT, ApiProtocol.AZURE_OPENAI ->
                if (base.endsWith("/chat/completions")) base else "$base/chat/completions"
        }
        val headers = when (protocol) {
            ApiProtocol.ANTHROPIC_MESSAGES -> mergedCustomHeaders(
                preferences,
                mapOf(
                    "Content-Type" to "application/json; charset=utf-8",
                    "x-api-key" to resolvedApiKey,
                    "anthropic-version" to "2023-06-01"
                )
            )
            ApiProtocol.GEMINI_NATIVE -> mergedCustomHeaders(
                preferences,
                mapOf(
                    "Content-Type" to "application/json; charset=utf-8",
                    "x-goog-api-key" to resolvedApiKey
                )
            )
            ApiProtocol.OPENAI_RESPONSES, ApiProtocol.OPENAI_CHAT, ApiProtocol.AZURE_OPENAI -> mergedCustomHeaders(
                preferences,
                mapOf(
                    "Content-Type" to "application/json; charset=utf-8",
                    "Authorization" to "Bearer $resolvedApiKey"
                )
            )
        }
        return ProtocolRequestSpec(protocol, endpoint, headers, emptyMap())
    }

    val turnsLimit = preferences.maxContextTurns
    val systemMsg = history.firstOrNull { it.role == AgentRole.SYSTEM }
    val sourceDialog = history.filter { it.role != AgentRole.SYSTEM }
    // Keep selected evidence in the actual request after Folio has made its bounded projection.
    val dialogMsgs = (if (preprojectedContext) sourceDialog else ConversationWindow.trimRecentTurns(sourceDialog, turnsLimit * 2))
        .let { ImageAttachmentProcessor.stripOlderHistoryImages(it, preferences.visionEnabled) }
        .map { it.forPayload(preferences.toolResultMaxChars) }

    val effectiveTools = if (
        supportsToolCall &&
        ToolCallProtocolPolicy.shouldAttachTools(supportsToolCall, toolDefinitions)
    ) {
        ToolCallProtocolPolicy.filterTools(supportsToolCall, toolDefinitions)
    } else {
        emptyList()
    }

    val thinkingExtras = if (effectiveSettings != null) {
        ThinkingPayloadPolicy.buildPayload(
            protocol = protocol,
            modelId = modelName,
            supportsThinking = effectiveSettings.capabilities.supportsThinking && preferences.defaultThinkingEnabled,
            effort = effectiveSettings.reasoningEffort,
            thinkingBudgetTokens = effectiveSettings.capabilities.thinkingBudgetTokens
        )
    } else {
        emptyMap()
    }

    return when (protocol) {
        ApiProtocol.ANTHROPIC_MESSAGES -> {
            val endpoint = when {
                base.endsWith("/messages") -> base
                base.endsWith("/v1") -> "$base/messages"
                else -> "$base/v1/messages"
            }
            val headers = mergedCustomHeaders(
                preferences,
                mapOf(
                    "Content-Type" to "application/json; charset=utf-8",
                    "x-api-key" to resolvedApiKey,
                    "anthropic-version" to "2023-06-01"
                )
            )
            val anthropicMsgs = dialogMsgs.map { msg ->
                when (msg.role) {
                    AgentRole.USER -> {
                        if (msg.imageDataUrls.isNotEmpty()) {
                            val blocks = mutableListOf<Map<String, Any?>>()
                            msg.imageDataUrls.forEach { url ->
                                val (mime, data) = parseDataUrl(url)
                                blocks += mapOf(
                                    "type" to "image",
                                    "source" to mapOf(
                                        "type" to "base64",
                                        "media_type" to mime,
                                        "data" to data
                                    )
                                )
                            }
                            if (!msg.content.isNullOrBlank()) {
                                blocks += mapOf("type" to "text", "text" to msg.content)
                            }
                            mapOf("role" to "user", "content" to blocks)
                        } else {
                            mapOf("role" to "user", "content" to msg.content.orEmpty())
                        }
                    }
                    AgentRole.ASSISTANT -> {
                        if (!msg.toolCalls.isNullOrEmpty()) {
                            val blocks = mutableListOf<Map<String, Any?>>()
                            if (!msg.content.isNullOrBlank()) {
                                blocks += mapOf("type" to "text", "text" to msg.content)
                            }
                            msg.toolCalls.forEach { call ->
                                blocks += mapOf(
                                    "type" to "tool_use",
                                    "id" to call.id,
                                    "name" to call.name,
                                    "input" to call.parseArgsMap()
                                )
                            }
                            mapOf("role" to "assistant", "content" to blocks)
                        } else {
                            mapOf("role" to "assistant", "content" to msg.content.orEmpty())
                        }
                    }
                    AgentRole.TOOL -> {
                        mapOf(
                            "role" to "user",
                            "content" to listOf(
                                mapOf(
                                    "type" to "tool_result",
                                    "tool_use_id" to msg.toolCallId.orEmpty(),
                                    "content" to msg.content.orEmpty()
                                )
                            )
                        )
                    }
                    else -> mapOf("role" to "user", "content" to msg.content.orEmpty())
                }
            }
            val body = linkedMapOf<String, Any?>(
                "model" to modelName,
                "max_tokens" to maxTokens,
                "temperature" to temperature,
                "top_p" to topP,
                "messages" to anthropicMsgs
            )
            if (streamFlag) body["stream"] = true
            if (!systemMsg?.content.isNullOrBlank()) {
                body["system"] = systemMsg!!.content
            }
            thinkingExtras.forEach { (k, v) -> if (k != "stub_unexpected") body[k] = v }
            if (effectiveTools.isNotEmpty()) {
                body["tools"] = effectiveTools.map { tool ->
                    mapOf(
                        "name" to tool.name,
                        "description" to tool.description,
                        "input_schema" to jsonObjectToMap(tool.parametersSchema)
                    )
                }
            }
            ProtocolRequestSpec(protocol, endpoint, headers, body)
        }

        ApiProtocol.GEMINI_NATIVE -> {
            val action = if (streamFlag) "streamGenerateContent?alt=sse" else "generateContent"
            val endpoint = if (base.contains(":generateContent") || base.contains(":streamGenerateContent")) {
                base
            } else {
                "$base/models/$modelName:$action"
            }
            val headers = mergedCustomHeaders(
                preferences,
                mapOf(
                    "Content-Type" to "application/json; charset=utf-8",
                    "x-goog-api-key" to resolvedApiKey
                )
            )
            val contents = dialogMsgs.map { msg ->
                when (msg.role) {
                    AgentRole.USER -> {
                        val parts = mutableListOf<Map<String, Any?>>()
                        if (!msg.content.isNullOrBlank()) {
                            parts += mapOf("text" to msg.content)
                        }
                        msg.imageDataUrls.forEach { url ->
                            val (mime, data) = parseDataUrl(url)
                            parts += mapOf(
                                "inlineData" to mapOf(
                                    "mimeType" to mime,
                                    "data" to data
                                )
                            )
                        }
                        mapOf("role" to "user", "parts" to parts)
                    }
                    AgentRole.ASSISTANT -> {
                        val parts = mutableListOf<Map<String, Any?>>()
                        if (!msg.content.isNullOrBlank()) {
                            parts += mapOf("text" to msg.content)
                        }
                        msg.toolCalls.orEmpty().forEach { call ->
                            parts += mapOf(
                                "functionCall" to mapOf(
                                    "name" to call.name,
                                    "args" to call.parseArgsMap()
                                )
                            )
                        }
                        mapOf("role" to "model", "parts" to parts)
                    }
                    AgentRole.TOOL -> {
                        mapOf(
                            "role" to "user",
                            "parts" to listOf(
                                mapOf(
                                    "functionResponse" to mapOf(
                                        "name" to (msg.name ?: "tool"),
                                        "response" to mapOf("result" to msg.content.orEmpty())
                                    )
                                )
                            )
                        )
                    }
                    else -> mapOf("role" to "user", "parts" to listOf(mapOf("text" to msg.content.orEmpty())))
                }
            }
            val genConfig = linkedMapOf<String, Any?>(
                "temperature" to temperature,
                "topP" to topP,
                "maxOutputTokens" to maxTokens
            )
            thinkingExtras.forEach { (k, v) -> if (k != "stub_unexpected") genConfig[k] = v }
            val body = linkedMapOf<String, Any?>(
                "contents" to contents,
                "generationConfig" to genConfig
            )
            if (!systemMsg?.content.isNullOrBlank()) {
                body["systemInstruction"] = mapOf(
                    "parts" to listOf(mapOf("text" to systemMsg!!.content!!))
                )
            }
            if (effectiveTools.isNotEmpty()) {
                body["tools"] = listOf(
                    mapOf(
                        "functionDeclarations" to effectiveTools.map { tool ->
                            mapOf(
                                "name" to tool.name,
                                "description" to tool.description,
                                "parameters" to jsonObjectToMap(tool.parametersSchema)
                            )
                        }
                    )
                )
            }
            ProtocolRequestSpec(protocol, endpoint, headers, body)
        }

        ApiProtocol.OPENAI_RESPONSES -> {
            val endpoint = when {
                base.endsWith("/responses") -> base
                else -> "$base/responses"
            }
            val headers = mergedCustomHeaders(
                preferences,
                mapOf(
                    "Content-Type" to "application/json; charset=utf-8",
                    "Authorization" to "Bearer $resolvedApiKey"
                )
            )
            val normalizedDetail = ImageAttachmentProcessor.imageDetailValue(imageDetail)
            val inputItems = mutableListOf<Map<String, Any?>>()
            dialogMsgs.forEach { msg ->
                when (msg.role) {
                    AgentRole.USER -> {
                        if (msg.imageDataUrls.isNotEmpty()) {
                            val parts = mutableListOf<Map<String, Any?>>()
                            if (!msg.content.isNullOrBlank()) {
                                parts += mapOf("type" to "input_text", "text" to msg.content)
                            }
                            msg.imageDataUrls.forEach { url ->
                                parts += mapOf(
                                    "type" to "input_image",
                                    "image_url" to url,
                                    "detail" to normalizedDetail
                                )
                            }
                            inputItems += mapOf("type" to "message", "role" to "user", "content" to parts)
                        } else {
                            inputItems += mapOf("type" to "message", "role" to "user", "content" to msg.content.orEmpty())
                        }
                    }
                    AgentRole.ASSISTANT -> {
                        if (!msg.content.isNullOrBlank()) {
                            inputItems += mapOf(
                                "type" to "message",
                                "role" to "assistant",
                                "content" to listOf(mapOf("type" to "output_text", "text" to msg.content))
                            )
                        }
                        msg.toolCalls.orEmpty().forEach { call ->
                            inputItems += mapOf(
                                "type" to "function_call",
                                "call_id" to call.id,
                                "name" to call.name,
                                "arguments" to call.arguments
                            )
                        }
                    }
                    AgentRole.TOOL -> {
                        inputItems += mapOf(
                            "type" to "function_call_output",
                            "call_id" to msg.toolCallId.orEmpty(),
                            "output" to msg.content.orEmpty()
                        )
                    }
                    AgentRole.SYSTEM -> Unit
                }
            }

            val body = linkedMapOf<String, Any?>(
                "model" to modelName,
                "temperature" to temperature,
                "top_p" to topP,
                "max_output_tokens" to maxTokens,
                "input" to inputItems
            )
            if (!systemMsg?.content.isNullOrBlank()) {
                body["instructions"] = systemMsg!!.content
            }
            if (streamFlag) body["stream"] = true
            reasoningEffort?.let { body["reasoning"] = mapOf("effort" to it) }
            thinkingExtras.forEach { (k, v) ->
                if (k != "reasoning_effort" && k != "stub_unexpected") body[k] = v
            }
            if (effectiveTools.isNotEmpty()) {
                body["tools"] = effectiveTools.map { tool ->
                    mapOf(
                        "type" to "function",
                        "name" to tool.name,
                        "description" to tool.description,
                        "parameters" to jsonObjectToMap(tool.parametersSchema)
                    )
                }
                body["tool_choice"] = "auto"
                if (!allowParallelToolCalls) {
                    body["parallel_tool_calls"] = false
                }
            }
            ProtocolRequestSpec(protocol, endpoint, headers, body)
        }

        ApiProtocol.OPENAI_CHAT, ApiProtocol.AZURE_OPENAI -> {
            val endpoint = when {
                base.endsWith("/chat/completions") -> base
                else -> "$base/chat/completions"
            }
            val headers = mergedCustomHeaders(
                preferences,
                mapOf(
                    "Content-Type" to "application/json; charset=utf-8",
                    "Authorization" to "Bearer $resolvedApiKey"
                )
            )
            val normalizedDetail = ImageAttachmentProcessor.imageDetailValue(imageDetail)
            val msgs = mutableListOf<Map<String, Any?>>()
            if (systemMsg != null) msgs += systemMsg.toOpenAiMap(normalizedDetail)
            dialogMsgs.forEach { msgs += it.toOpenAiMap(normalizedDetail) }

            val body = linkedMapOf<String, Any?>(
                "model" to modelName,
                "temperature" to temperature,
                "max_tokens" to maxTokens,
                "top_p" to topP,
                "messages" to msgs
            )
            if (streamFlag) body["stream"] = true
            reasoningEffort?.let { body["reasoning_effort"] = it }
            thinkingExtras.forEach { (k, v) -> if (k != "reasoning_effort" && k != "stub_unexpected") body[k] = v }
            if (effectiveTools.isNotEmpty()) {
                body["tools"] = effectiveTools.map { it.toOpenAiMap() }
                body["tool_choice"] = "auto"
                if (!allowParallelToolCalls) {
                    body["parallel_tool_calls"] = false
                }
            }
            ProtocolRequestSpec(protocol, endpoint, headers, body)
        }
    }
}

private fun parseDataUrl(url: String): Pair<String, String> {
    if (url.startsWith("data:") && url.contains(";base64,")) {
        val meta = url.substringAfter("data:").substringBefore(";base64,")
        val data = url.substringAfter(";base64,")
        return meta.ifBlank { "image/jpeg" } to data
    }
    return "image/jpeg" to url
}

internal fun mapToJsonObject(map: Map<*, *>): JSONObject {
    val obj = JSONObject()
    map.forEach { (k, v) ->
        val key = k?.toString() ?: return@forEach
        obj.put(key, valueToJson(v))
    }
    return obj
}

private fun listToJsonArray(list: List<*>): JSONArray {
    val arr = JSONArray()
    list.forEach { arr.put(valueToJson(it)) }
    return arr
}

private fun valueToJson(value: Any?): Any = when (value) {
    null -> JSONObject.NULL
    is JSONObject, is JSONArray, is String, is Boolean, is Int, is Long, is Double, is Float -> value
    is Map<*, *> -> mapToJsonObject(value)
    is List<*> -> listToJsonArray(value)
    else -> value.toString()
}

/**
 * 子代理请求体：非流式、单次往返。
 *
 * 推理档与主循环读同一个 [requestReasoningEffort] —— 子代理此前完全不发 reasoning_effort，
 * 于是主人选了推理努力档，主循环按它跑、子代理却永远按供应商默认档跑。
 */
internal fun buildSubAgentRequestBody(
    preferences: AgentPreferences,
    history: List<ChatMessage>,
    toolDefinitions: List<ToolDefinition>,
    allowParallelToolCalls: Boolean = preferences.parallelToolCalls,
): JSONObject = JSONObject().apply {
    put("model", requestModelName(preferences))
    put("temperature", preferences.temperature)
    put("max_tokens", preferences.maxOutputTokens)
    put("top_p", preferences.samplingTopP)
    put("stream", false)
    requestReasoningEffort(preferences)?.let { put("reasoning_effort", it) }
    // 子代理是第二个请求体出口：孤儿回执（发起方不在 / id 对不上）同样必须挡在这里。
    // 只清洗、不裁剪窗口 —— 子代理历史无上限是另一个行为问题，等产品结论。
    put("messages", JSONArray().apply {
        ConversationWindow.sanitizeForRequest(history).forEach {
            put(it.forPayload(preferences.toolResultMaxChars).toJson())
        }
    })
    if (toolDefinitions.isNotEmpty()) {
        put("tools", JSONArray().apply { toolDefinitions.forEach { put(it.toJson()) } })
        put("tool_choice", "auto")
        if (!allowParallelToolCalls) put("parallel_tool_calls", false)
    }
}

/**
 * 分级审批闸门：AI 风险等级决定要不要弹审批，安全模式决定无风险操作能否自动放行。
 * 判定顺序固定为 硬拦截 > 安全底线 > 风险等级，安全底线永远压过"低风险自动放行"。
 */
object ApprovalGate {
    enum class Decision {
        HARD_BLOCK,      // 命中硬黑名单：拦截且不执行，没有审批可谈
        AUTO_ALLOW,      // 无风险且当前模式允许：不弹审批直接执行
        REQUIRE_APPROVAL // 弹审批，由人滑动决定
    }

    fun decide(
        risk: RiskAssessment,
        mode: SecurityMode,
        policy: ToolApprovalPolicy = ToolApprovalPolicy.RISKY
    ): Decision {
        // 1. 硬黑名单优先级最高：任何策略、任何模式、任何等级一律拦截
        if (risk.isHardBlocked) return Decision.HARD_BLOCK

        // 2. 审批策略先于风险分级生效：ALWAYS 一律问人，NEVER 一律放行（硬拦截仍在上一步）
        when (policy) {
            ToolApprovalPolicy.ALWAYS -> return Decision.REQUIRE_APPROVAL
            ToolApprovalPolicy.NEVER -> return Decision.AUTO_ALLOW
            ToolApprovalPolicy.RISKY -> Unit
        }

        // 2. 无风险操作：LOW 且护栏没判高危
        if (risk.aiRiskLevel == RiskLevel.LOW && !risk.isHighRisk) {
            // 安全底线：严格确认模式（SecurityMode 未命名 STRICT，严格模式即 NOVICE）不允许自动放行
            return when (mode) {
                SecurityMode.NOVICE -> Decision.REQUIRE_APPROVAL
                SecurityMode.STANDARD, SecurityMode.EXPERT -> Decision.AUTO_ALLOW
            }
        }

        // 3. 自动执行模式沿用原契约：除硬黑名单与护栏高危外不弹审批
        if (mode == SecurityMode.EXPERT && !risk.isHighRisk) return Decision.AUTO_ALLOW

        // 4. 其余情况（MEDIUM/HIGH/CRITICAL 或护栏判了高危）：照常弹审批
        return Decision.REQUIRE_APPROVAL
    }
}

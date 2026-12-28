package com.example.myapplication.presentation

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.annotation.StringRes
import com.example.myapplication.R
import com.example.myapplication.agent.AgentExecutionState
import com.example.myapplication.agent.AgentGateway
import com.example.myapplication.agent.GestureAction
import com.example.myapplication.agent.GestureRequestQueue
import com.example.myapplication.agent.ReplySpeech
import com.example.myapplication.agent.ReplySpeaker
import com.example.myapplication.agent.VoiceDraftGate
import com.example.myapplication.agent.remote.ConsoleChatInbox
import com.example.myapplication.agent.remote.PhoneDraftPacket
import com.example.myapplication.agent.runtime.RuntimeController
import com.example.myapplication.agent.runtime.RuntimeCommandFailure
import com.example.myapplication.agent.runtime.RuntimeCommandQueue
import com.example.myapplication.agent.runtime.AgentRuntimeSnapshot
import com.example.myapplication.agent.session.SessionStore
import com.example.myapplication.agent.RuntimeDependencies
import kotlinx.coroutines.CancellationException
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.presentation.ui.BottomBarMode
import com.example.myapplication.presentation.ui.BottomBlockMode
import com.example.myapplication.presentation.ui.StreamingThrottleState
import com.example.myapplication.presentation.ui.chat.CapsuleExpansion
import com.example.myapplication.presentation.ui.chat.CapsuleKeys
import com.example.myapplication.presentation.ui.chat.StreamingTail
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/** 审批等待上限：放下手表 / 人走开之后不许把整轮永久挂死（超时按拒绝处理）。 */
internal const val ApprovalWaitTimeoutMs: Long = 90_000L

/**
 * 聊天主界面的状态所有者：会话、草稿、审批挂起项、底部块模式与瞬时提示全部收敛在这里，
 * Composable 只读 [uiState] 并回调本类的方法。
 *
 * [RuntimeController] owns task execution, approval decisions and persistence. This
 * ViewModel only projects those snapshots and owns transient input/display state.
 */
class ChatViewModel(
    application: Application,
    private val gateway: AgentGateway,
    /** 会话落盘出口：生产取 filesDir，单测注入临时目录或注定失败的路径。 */
    sessionStore: SessionStore? =
        application.filesDir?.let { RuntimeDependencies.from(application).sessions },
    /** 测试注入用：默认走 viewModelScope。 */
    scope: CoroutineScope? = null,
    /** 文件落盘调度器：生产默认切到 Dispatchers.IO，测试传入 TestScope 时保持同步测试调度。 */
    private val ioDispatcher: CoroutineDispatcher = if (scope != null) Dispatchers.Unconfined else Dispatchers.IO,
    /** 流式节流的时间基准：默认 uptimeMillis，单测注入假时钟。 */
    private val uptimeMs: () -> Long = { SystemClock.uptimeMillis() },
    private val noticeVisibleMs: Long = NOTICE_VISIBLE_MS,
    private val approvalCollapseMs: Long = ApprovalCollapseDurationMs.toLong(),
    /**
     * 审批等待上限：<= 0 表示不设上限（单测用 —— 虚拟时钟的 advanceUntilIdle 会立刻烧掉定时器）。
     */
    private val approvalWaitTimeoutMs: Long = ApprovalWaitTimeoutMs,
    /** 生产共享进程运行时；旧单 gateway 由 LegacyGatewayRuntime 适配到同一个内核。 */
    runtime: RuntimeController? = null
) : AndroidViewModel(application) {

    private val workScope: CoroutineScope = scope ?: viewModelScope
    private val legacyRuntime = if (runtime == null) LegacyGatewayRuntime(
        gateway, sessionStore, workScope, ioDispatcher, approvalWaitTimeoutMs, approvalCollapseMs
    ) else null
    private val controller: RuntimeController = runtime ?: checkNotNull(legacyRuntime)
    private val remoteCommands = if (controller.requiresAsyncCommands) RuntimeCommandQueue(workScope, uptimeMs) else null
    private val asyncStandardStart = ioDispatcher !== Dispatchers.Unconfined
    private val standardStartLock = Any()
    private val standardStartInFlight = mutableMapOf<String, Long>()
    private val standardStopSeq = mutableMapOf<String, Long>()
    private var standardStartSeq = 0L
    private var lastObservedSnapshot: AgentRuntimeSnapshot? = null
    private val draftVault = SessionDraftVault.forOwner(controller)
    private val historyRequests = HistoryDrawerRequests()
    private val historyOffsets = HistoryDrawerOffsets()
    private val _historyDrawer = MutableStateFlow(HistoryDrawerState())
    val historyDrawer: StateFlow<HistoryDrawerState> = _historyDrawer.asStateFlow()
    private var historyPageJob: Job? = null
    private var historyBeforeSearch = 0

    private fun commandFailed(reason: RuntimeCommandFailure) {
        showNotice(when (reason) {
            RuntimeCommandFailure.REPLY_TIMEOUT, RuntimeCommandFailure.RESULT_UNKNOWN ->
                R.string.settings_runtime_reply_timeout
            RuntimeCommandFailure.QUEUED_TOO_LONG -> R.string.ui_send_busy
            RuntimeCommandFailure.ACCESS_REVOKED -> R.string.settings_runtime_access_revoked
            RuntimeCommandFailure.NOT_SENT -> R.string.settings_task_worker_not_sent
            RuntimeCommandFailure.UNAVAILABLE -> R.string.settings_runtime_connecting
        }, isError = false)
    }

    private fun <T> runtimeCommand(
        key: String, action: () -> T, urgentSupersedes: Set<String>? = null, reply: (T) -> Unit = {},
    ): Boolean {
        val queue = remoteCommands
        if (queue == null) {
            val value = action()
            refreshLegacyProjection()
            reply(value)
            return true
        }
        val load: suspend () -> T = { runInterruptible(ioDispatcher) { action() } }
        return if (urgentSupersedes == null) queue.offer(key, load, reply, ::commandFailed)
        else queue.offerUrgent(key, urgentSupersedes, load, reply, ::commandFailed)
    }


    private val throttle = StreamingThrottleState()
    private var turnDisplay = gateway.displayPreferences()
    private var trailingJob: Job? = null
    private var trailingUpdate: (() -> Unit)? = null

    @Synchronized
    private fun discardTrailingUpdate() {
        trailingJob?.cancel()
        trailingJob = null
        trailingUpdate = null
    }
    private val _uiState = MutableStateFlow(
        ChatUiState.initial(gateway.displayPreferences().compactMode)
    )

    /** 自动播报的 Android 出口：只在真有内容要播时报建，播报失败只记日志。 */
    private var replySpeaker: ReplySpeaker? = null

    val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()

    private var noticeJob: Job? = null
    private var compactJob: Job? = null
    private var inboxJob: Job? = null
    private var runtimeObserverJob: Job? = null
    private var observedSessionId: String? = null
    private var lastCompletionSeq: Long = 0L
    private var lastTimeoutSeq: Long = 0L
    private var lastReasoningIgnoredSeq: Long = 0L

    // ==================== 跨屏存活的镜头/底栏状态 ====================
    // ChatScreen 在切到设置页时会离开组合，remember 全部丢失。若把这些状态留在 Compose 里，
    // 返回主界面时镜头会重新"对齐回合开头"、底栏会重置展开、3 秒静默计时会重开 —— 用户看到的就是抽搐。
    // 因此「已接管的回合」与「底栏形态」都提升到这里，随 ViewModel 存活。

    /** 已经接管过镜头的回合 key（每个回合只对齐一次）。 */
    private val cameraHandledTurns = mutableSetOf<String>()

    /** 已经驱动过"3 秒静默自动收起"的回合 key（每个回合只计时一次）。 */
    private val autoCollapseHandledTurns = mutableSetOf<String>()

    private val _bottomBarMode = MutableStateFlow(BottomBarMode.Expanded)
    val bottomBarMode: StateFlow<BottomBarMode> = _bottomBarMode.asStateFlow()

    /** 返回 true 表示这是该回合第一次请求接管，调用方可以开始镜头动画。 */
    fun claimCameraTurn(turnKey: String): Boolean = cameraHandledTurns.add(turnKey)

    /** 返回 true 表示这是该回合第一次请求计时，调用方可以开始 3 秒静默计时。 */
    fun claimAutoCollapseTurn(turnKey: String): Boolean = autoCollapseHandledTurns.add(turnKey)

    fun setBottomBarMode(mode: BottomBarMode) {
        _bottomBarMode.value = mode
    }

    /**
     * 列表的滚动位置。同样必须跨屏存活：ChatScreen 切走即销毁，
     * ScalingLazyListState 跟着一起没，返回时列表会跳回顶部 —— 用户看到的是"镜头抽搐/内容错位"。
     */
    // Int.MAX_VALUE 会被 ScalingLazyListState 夹到最后一项：冷启动直接落在最底部，
    // 不再"先渲染顶部再滚到底"（那是首次 0 -> 列表末尾的定位过程）。
    var savedCenterItemIndex: Int = Int.MAX_VALUE
        private set
    var savedCenterItemScrollOffset: Int = 0
        private set

    fun saveListPosition(centerItemIndex: Int, centerItemScrollOffset: Int) {
        savedCenterItemIndex = centerItemIndex
        savedCenterItemScrollOffset = centerItemScrollOffset
    }

    /**
     * 设置里改「简洁模式」要立刻生效。
     *
     * 以前 compactMode 只在 init 时读一次，之后全仓没有任何回写路径 ——
     * 打开开关后正文行高不变，必须杀进程重启。
     */
    fun syncCompactMode(enabled: Boolean) {
        if (_uiState.value.compactMode != enabled) {
            _uiState.update { it.copy(compactMode = enabled) }
        }
    }

    init {
        legacyRuntime?.let { adapter ->
            adapter.onSnapshot = ::refreshLegacyProjection
            adapter.visibleBlocksForStop = { id ->
                _uiState.value.let { ui -> if (ui.activeSessionId == id) ui.blocks else null }
            }
        }
        observeRuntime(controller)
        consumePendingPhoneDraft()
        observePhoneDraftInbox()
    }

    private fun refreshLegacyProjection() {
        if (legacyRuntime != null && runtimeObserverJob != null) applyRuntimeSnapshot(controller.state.value)
    }

    private fun observeRuntime(target: RuntimeController) {
        applyRuntimeSnapshot(target.state.value, flush = true)
        runtimeObserverJob = workScope.launch {
            target.state.collect { snapshot ->
                applyRuntimeSnapshot(snapshot)
            }
        }
    }

    @Synchronized
    private fun applyRuntimeSnapshot(snapshot: AgentRuntimeSnapshot, flush: Boolean = false) {
        if (controller.state.value !== snapshot || (!flush && lastObservedSnapshot === snapshot)) return
        lastObservedSnapshot = snapshot
        val activeSession = snapshot.activeSession
        val activeTask = snapshot.activeTask
        val sessionChanged = observedSessionId != activeSession.id
        if (sessionChanged) {
            observedSessionId = activeSession.id
            lastCompletionSeq = activeTask.completionSeq
            lastTimeoutSeq = activeTask.approvalTimeoutSeq
            lastReasoningIgnoredSeq = activeTask.reasoningIgnoredSeq
            discardTrailingUpdate()
            turnDisplay = gateway.displayPreferences()
            throttle.updateInterval(turnDisplay.streamEmitIntervalMs.toLong())
            throttle.updateCharsPerEmitThreshold(turnDisplay.streamEmitChars)
            throttle.reset()
        }

        val previousBlock = _uiState.value.blocks.lastOrNull()
        val blocks = activeTask.agentState.conversationBlocks
        val last = blocks.lastOrNull()
        val prompt = (last as? ConversationBlock.Text)?.takeIf { it.isUser }
        val waitingFor = prompt?.id?.takeIf {
            activeTask.isExecuting && turnDisplay.showThoughtChain && activeTask.agentState.isThinking &&
                !activeTask.agentState.isFinished && !activeTask.agentState.isExecutingTool &&
                activeTask.agentState.errorMessage.isNullOrBlank()
        }
        val live = (last as? ConversationBlock.Thought)?.takeIf { it.isStreaming }
        val sameStream = !sessionChanged && ((live != null && previousBlock is ConversationBlock.Thought &&
            previousBlock.isStreaming && live.id == previousBlock.id) ||
            (last is ConversationBlock.Text && last.isStreaming && previousBlock is ConversationBlock.Text &&
                previousBlock.isStreaming && last.id == previousBlock.id))
        val now = uptimeMs()
        val tail = StreamingTail.of(blocks)
        val emitNow = throttle.accept(
            newText = tail,
            nowMs = now,
            force = flush || sessionChanged || !activeTask.isExecuting || activeTask.agentState.isFinished ||
                activeTask.pendingApproval != null || !sameStream || tail.isEmpty()
        )
        if (emitNow) {
            discardTrailingUpdate()
        } else {
            trailingUpdate = { applyRuntimeSnapshot(snapshot, flush = true) }
            if (trailingJob == null) {
                val waitMs = (throttle.currentIntervalMs - (now - throttle.lastEmitMs)).coerceAtLeast(1L)
                trailingJob = workScope.launch {
                    delay(waitMs)
                    synchronized(this@ChatViewModel) {
                        if (trailingJob !== coroutineContext[Job]) return@synchronized
                        val deliver = trailingUpdate
                        trailingJob = null
                        trailingUpdate = null
                        deliver?.invoke()
                    }
                }
            }
        }

        if (emitNow) {
            val mappedApproval = activeTask.pendingApproval?.takeUnless { activeTask.approvalDetailsUnavailable }?.let {
                PendingApproval(toolName = it.toolName, risk = it.risk, command = it.command,
                    runtimeRequestId = it.requestId, runtimeSessionId = it.taskId)
            }
            _uiState.update { current ->
                val base = if (sessionChanged) {
                    current.copy(
                        pendingThought = null,
                        pendingThoughtTouched = false,
                        autoFoldKey = null,
                        replyPromptId = null,
                        draft = draftVault.project(activeSession.id, current.draftSessionId, current.draft),
                        approvalProgress = 0f
                    )
                } else {
                    current
                }
                val withThought = if (activeTask.isExecuting) {
                    base.withThought(waitingFor, live)
                } else {
                    base.withThought(null, null)
                }
                withThought.copy(
                    agentState = activeTask.agentState,
                    sessions = snapshot.sessions,
                    taskPhases = snapshot.tasks.filterValues { it.isExecuting }.mapValues { (_, task) ->
                        val agent = task.agentState
                        val tail = agent.conversationBlocks.lastOrNull() as? ConversationBlock.Text
                        when {
                            agent.isExecutingTool -> R.string.ui_live_tool
                            agent.isThinking || task.isThinkingActive -> R.string.ui_thought_thinking
                            tail?.isStreaming == true && !tail.isUser -> R.string.ui_live_writing
                            else -> R.string.ui_live_running
                        }
                    },
                    activeSessionId = activeSession.id,
                    isExecuting = activeTask.isExecuting,
                    isThinkingActive = activeTask.isThinkingActive,
                    isStreamingBurst = throttle.isBurst && activeTask.isExecuting,
                    isTaskCompleted = activeTask.isTaskCompleted,
                    pendingApproval = mappedApproval,
                    approvalProgress = if (withThought.pendingApproval?.runtimeRequestId != mappedApproval?.runtimeRequestId)
                        0f else withThought.approvalProgress,
                    isSessionDrawerOpen = withThought.isSessionDrawerOpen &&
                        activeTask.pendingApproval == null && !activeTask.approvalDetailsUnavailable,
                    isApprovalCollapsing = activeTask.isApprovalCollapsing,
                    bottomBlockMode = if (mappedApproval != null) BottomBlockMode.ACTION_ALLOW else BottomBlockMode.IDLE,
                    replyPromptId = prompt?.id ?: withThought.replyPromptId,
                    sessionSaveFailed = snapshot.sessionSaveFailed,
                    sessionSaveIssue = snapshot.saveIssue,
                    runtimeProjectionLimited = snapshot.projectionLimited,
                    historyRecoveryActive = snapshot.historyRecoveryActive,
                    historyReadOnly = snapshot.historyReadOnly,
                    runtimeApprovalDetailsUnavailable = activeTask.approvalDetailsUnavailable,
                    hiddenApprovalTarget = activeTask.pendingApproval
                        ?.takeIf { activeTask.approvalDetailsUnavailable && it.requestId.isNotBlank() }
                        ?.let { HiddenApprovalTarget(it.taskId, it.requestId) },
                    storedImagesLimited = snapshot.storedImagesLimited
                )
            }
        }

        if (activeTask.pendingApproval != null || activeTask.approvalDetailsUnavailable) leaveHistoryPage()

        if (!sessionChanged && activeTask.reasoningIgnoredSeq > lastReasoningIgnoredSeq) {
            lastReasoningIgnoredSeq = activeTask.reasoningIgnoredSeq
            showNotice(R.string.wearchat_notice_reasoning_effort_ignored, isError = false)
        }
        if (!sessionChanged && activeTask.approvalTimeoutSeq > lastTimeoutSeq) {
            lastTimeoutSeq = activeTask.approvalTimeoutSeq
            showNotice(R.string.ui_approval_timeout, isError = true)
        }
        if (!sessionChanged && activeTask.completionSeq > lastCompletionSeq) {
            lastCompletionSeq = activeTask.completionSeq
            if (!activeTask.isExecuting && activeTask.agentState.isFinished &&
                activeTask.lastTerminalStatus != com.example.myapplication.agent.TaskStatus.CANCELLED &&
                activeTask.lastTerminalStatus != com.example.myapplication.agent.TaskStatus.INTERRUPTED &&
                activeTask.agentState.errorMessage.isNullOrBlank()
            ) {
                speakReplyIfEnabled(activeTask.agentState.conversationBlocks)
            }
        }
    }

    /** 归档保留策略由运行时执行；仍允许测试注入磁盘调度器。 */
    suspend fun pruneExpiredSessionsAsync(nowMs: Long = System.currentTimeMillis()) {
        if (legacyRuntime != null && gateway.displayPreferences().sessionRetentionDays <= 0) return
        withContext(ioDispatcher) { controller.pruneExpiredSessionsAsync(nowMs) }
        refreshLegacyProjection()
    }

    /** 旧调用方仍可发起剪枝，但文件写入不再阻塞界面。 */
    fun pruneExpiredSessions(nowMs: Long = System.currentTimeMillis()) {
        workScope.launch { pruneExpiredSessionsAsync(nowMs) }
    }

    override fun onCleared() {
        remoteCommands?.close()
        discardTrailingUpdate()
        leaveHistoryPage()
        runtimeObserverJob?.cancel()
        runtimeObserverJob = null
        replySpeaker?.release()
        replySpeaker = null
        noticeJob?.cancel()
        compactJob?.cancel()
        inboxJob?.cancel()
        legacyRuntime?.close()
    }

    fun triggerAgent(prompt: String, imageDataUrls: List<String> = emptyList()): Boolean =
        submitPrompt(prompt, imageDataUrls) {}

    private fun submitPrompt(
        prompt: String,
        imageDataUrls: List<String>,
        targetSession: String? = null,
        onRejected: () -> Unit = {},
        accepted: () -> Unit,
    ): Boolean {
        if (controller.state.value.historyReadOnly) {
            showNotice(R.string.ui_history_read_only, isError = false)
            return false
        }
        val activeId = targetSession ?: _uiState.value.activeSessionId
        turnDisplay = gateway.displayPreferences()
        throttle.updateInterval(turnDisplay.streamEmitIntervalMs.toLong())
        throttle.updateCharsPerEmitThreshold(turnDisplay.streamEmitChars)
        discardTrailingUpdate()
        throttle.reset()
        fun receive(started: Boolean) {
            if (started) accepted()
            else {
                onRejected()
                val busy = controller.state.value.tasks[activeId]?.isExecuting == true
                showNotice(when {
                    controller.state.value.historyReadOnly -> R.string.ui_history_read_only
                    !controller.acceptsCalls -> R.string.settings_runtime_connecting
                    busy -> R.string.ui_send_busy
                    else -> R.string.ui_task_limit_reached
                }, isError = false)
            }
        }
        if (remoteCommands != null) {
            return runtimeCommand("send:$activeId",
                { controller.startTask(activeId, prompt, imageDataUrls) }, reply = ::receive)
        }
        if (asyncStandardStart) {
            val startGen = synchronized(standardStartLock) {
                if (activeId in standardStartInFlight) return@synchronized null
                val gen = ++standardStartSeq
                standardStartInFlight[activeId] = gen
                gen
            }
            if (startGen == null) {
                showNotice(R.string.ui_send_busy, isError = false)
                return false
            }
            fun isSupersededByStop(): Boolean = synchronized(standardStartLock) {
                (standardStopSeq[activeId] ?: 0L) > startGen
            }
            workScope.launch {
                var superseded = false
                val started = try {
                    withContext(ioDispatcher) {
                        if (isSupersededByStop()) {
                            superseded = true
                            return@withContext false
                        }
                        val ok = controller.startTask(activeId, prompt, imageDataUrls)
                        if (ok && isSupersededByStop()) {
                            superseded = true
                            controller.stopTask(activeId)
                            return@withContext false
                        }
                        ok
                    }
                } finally {
                    synchronized(standardStartLock) {
                        if (standardStartInFlight[activeId] == startGen) {
                            standardStartInFlight.remove(activeId)
                        }
                    }
                }
                refreshLegacyProjection()
                if (superseded) onRejected() else receive(started)
            }
            return true
        }
        val started = controller.startTask(activeId, prompt, imageDataUrls)
        refreshLegacyProjection()
        receive(started)
        return started
    }

    private fun ChatUiState.withThought(
        waitingFor: String?,
        live: ConversationBlock.Thought?
    ): ChatUiState {
        val liveKey = live?.let(CapsuleKeys::of)
        val pending = waitingFor?.let { id ->
            pendingThought?.takeIf { it.id == "waiting:$id" } ?: ConversationBlock.Thought(
                id = "waiting:$id", reasoning = "", isStreaming = true, startedAtMs = System.currentTimeMillis()
            )
        }
        val oldKey = pendingThought?.let(CapsuleKeys::of)
        var expanded = expandedCapsules
        var foldKey = autoFoldKey
        if (oldKey != null && pending == null) expanded = expanded - oldKey
        if (foldKey != null && liveKey != foldKey) {
            expanded = expanded - foldKey
            foldKey = null
        }
        if (liveKey != null && live.id != blocks.lastOrNull()?.id) {
            if (oldKey != null && pendingThoughtTouched) {
                if (oldKey in expandedCapsules) expanded = expanded + liveKey
            } else if (turnDisplay.autoExpandThought) {
                expanded = expanded + liveKey
                if (turnDisplay.foldThought) foldKey = liveKey
            }
        }
        if (expanded === expandedCapsules && pending === pendingThought && foldKey == autoFoldKey) return this
        return copy(
            expandedCapsules = expanded, autoFoldKey = foldKey,
            pendingThought = pending, pendingThoughtTouched = pending != null && pendingThoughtTouched
        )
    }

    /** 停止键同步闭麦；共享运行时负责取消任务和待审批操作。 */
    fun stopAgent() {
        replySpeaker?.stop()
        discardTrailingUpdate()
        val id = _uiState.value.activeSessionId
        requestStop(id)
    }

    fun stopDrawerTask(id: String) {
        val snapshot = controller.state.value
        if (!_uiState.value.isSessionDrawerOpen || snapshot.tasks[id]?.isExecuting != true) return
        if (id == snapshot.activeSessionId && id == _uiState.value.activeSessionId) {
            replySpeaker?.stop()
            discardTrailingUpdate()
        }
        requestStop(id)
    }

    private fun requestStop(id: String) {
        if (remoteCommands == null && asyncStandardStart) {
            synchronized(standardStartLock) {
                standardStopSeq[id] = ++standardStartSeq
            }
        }
        val approval = controller.state.value.tasks[id]?.pendingApproval?.requestId
        val supersedes = setOf("send:$id") + listOfNotNull(approval?.let { "approval:$it" })
        runtimeCommand("stop:$id", { controller.stopTask(id) }, urgentSupersedes = supersedes)
    }

    fun onGestureAction(action: GestureAction) {
        when (action) {
            GestureAction.NONE -> Unit
            GestureAction.STOP_TURN -> stopAgent()
            else -> GestureRequestQueue.post(action)
        }
    }

    /**
     * 流式回调的唯一落点：逐 token 提交等于每来一个字就重排整列正文，只按节拍提交；
     * 终态（一轮结束 / 报错）强制落地，绝不能被节流窗口挡掉。
     */
    @Synchronized
    /**
     * 自动播报：只有设置里打开"自动播报回答"且这一轮确有一段非空助手正文时才朗读。
     * 没有 TTS 引擎、初始化失败都只记日志（见 [ReplySpeaker]），绝不影响对话链路。
     */
    private fun speakReplyIfEnabled(blocks: List<ConversationBlock>) {
        val display = gateway.displayPreferences()
        val text = ReplySpeech.spokenText(display.autoSpeakReplies, blocks) ?: return
        val speaker = replySpeaker ?: ReplySpeaker(getApplication<Application>()).also { replySpeaker = it }
        speaker.speak(
            text = text,
            speechRate = display.ttsSpeechRate,
            volume = display.ttsVolume,
            queueMode = display.ttsQueueMode,
            interruptMode = display.ttsInterruptMode,
        )
    }

    // ======================== 胶囊展开态 ========================

    /**
     * 思考/工具胶囊的展开态：唯一真相在这里，Composable 只回调这个键。
     * 键与 block id 一对一，因此增量的重写不会把展开态冲掉。
     */
    fun toggleCapsule(key: String) {
        _uiState.update {
            it.copy(
                expandedCapsules = CapsuleExpansion.toggle(it.expandedCapsules, key),
                autoFoldKey = it.autoFoldKey?.takeUnless { auto -> auto == key },
                pendingThoughtTouched = it.pendingThoughtTouched || it.pendingThought?.let(CapsuleKeys::of) == key
            )
        }
    }

    // ======================== 审批 ========================

    /**
     * 审批等待上限（毫秒）：超时按**拒绝**处理。
     *
     * 旧实现是裸 `suspendCancellableCoroutine`，没有任何时限：主人把表放下、人走开之后，
     * 整轮永久挂死 —— `isApprovalFocus` 常驻、`isExecuting` 恒 true，之后每一次
     * `triggerAgent` 都在入口静默 return false，输入框的文本还会被清掉，现场毫无线索。
     */
    fun approvePending(approval: PendingApproval? = _uiState.value.pendingApproval) {
        answerApproval(approval, controller::approveTask)
    }

    fun approvePendingAndRemember(approval: PendingApproval? = _uiState.value.pendingApproval) {
        answerApproval(approval, controller::approveTaskAndRemember)
    }

    fun rejectPending(approval: PendingApproval? = _uiState.value.pendingApproval) {
        answerApproval(approval, controller::rejectTask, deny = true)
    }

    fun rejectHiddenApproval(target: HiddenApprovalTarget) {
        if (_uiState.value.hiddenApprovalTarget != target) return
        runtimeCommand("deny:${target.requestId}", {
            controller.rejectTask(target.sessionId, target.requestId)
        }, urgentSupersedes = setOf("approval:${target.requestId}"))
    }

    private fun visibleApproval(approval: PendingApproval?): Boolean {
        val view = _uiState.value
        val shown = view.pendingApproval ?: return false
        val target = approval ?: return false
        val session = target.runtimeSessionId ?: return false
        val request = target.runtimeRequestId ?: return false
        return shown.runtimeSessionId == session && shown.runtimeRequestId == request &&
            view.activeSessionId == session && !view.runtimeApprovalDetailsUnavailable
    }

    private fun answerApproval(approval: PendingApproval?, action: (String, String) -> Boolean, deny: Boolean = false) {
        if (!visibleApproval(approval)) return
        val target = checkNotNull(approval)
        val session = checkNotNull(target.runtimeSessionId)
        val request = checkNotNull(target.runtimeRequestId)
        val approvalKey = "approval:$request"
        if (deny) runtimeCommand("deny:$request", { action(session, request) }, urgentSupersedes = setOf(approvalKey))
        else runtimeCommand(approvalKey, { visibleApproval(approval) && action(session, request) })
    }

    fun onApprovalProgress(progress: Float, approval: PendingApproval? = _uiState.value.pendingApproval) {
        if (visibleApproval(approval)) _uiState.update { state ->
            if (state.pendingApproval?.runtimeRequestId == approval?.runtimeRequestId)
                state.copy(approvalProgress = progress.coerceIn(0f, 1f)) else state
        }
    }

    // ======================== 会话 ========================

    private fun stopReplyOnSessionChange() {
        val current = _uiState.value
        if (legacyRuntime == null || current.isExecuting || current.pendingApproval != null) {
            replySpeaker?.stop()
        }
    }

    fun switchToSession(id: String) {
        stopReplyOnSessionChange()
        runtimeCommand("switch:$id", { controller.switchSession(id) }) { switched ->
            if (switched) _uiState.update { it.copy(isSessionDrawerOpen = false) }
        }
    }

    @Synchronized
    fun showHistoryPage() {
        if (!_uiState.value.isSessionDrawerOpen) return
        historyOffsets.reset()
        historyRequests.open()
        requestHistoryPage(0)
    }

    @Synchronized
    fun leaveHistoryPage() {
        historyRequests.invalidate()
        historyOffsets.reset()
        historyBeforeSearch = 0
        historyPageJob?.cancel()
        historyPageJob = null
        _historyDrawer.value = HistoryDrawerState()
    }

    @Synchronized
    fun setHistoryQuery(value: String) {
        if (!_uiState.value.isSessionDrawerOpen) return
        val query = value.take(80)
        val current = _historyDrawer.value
        if (current.query == query) return
        if (current.query.isBlank() && query.isNotBlank()) {
            historyBeforeSearch = current.page?.offset ?: current.requestedOffset
        }
        _historyDrawer.update { it.copy(query = query) }
        historyOffsets.reset()
        historyRequests.cancelSelection()
        requestHistoryPage(if (query.isBlank()) historyBeforeSearch else 0)
    }

    @Synchronized
    fun requestHistoryPage(offset: Int) {
        if (offset < 0 || !_uiState.value.isSessionDrawerOpen) return
        val token = historyRequests.requestPage() ?: return
        historyPageJob?.cancel()
        _historyDrawer.update {
            it.copy(page = null, requestedOffset = offset, loading = true, pageFailed = false)
        }
        val query = _historyDrawer.value.query.trim()
        historyPageJob = workScope.launch {
            val page = try {
                if (query.isNotEmpty()) delay(180)
                withContext(ioDispatcher) {
                    if (query.isEmpty()) controller.historyPage(offset) else controller.historySearch(query, offset)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            synchronized(this@ChatViewModel) {
                if (historyRequests.acceptsPage(token) && _uiState.value.isSessionDrawerOpen) {
                    if (page != null && historyOffsets.generationChanged(page)) {
                        historyOffsets.reset()
                        historyRequests.cancelSelection()
                        _historyDrawer.update { it.copy(openingId = null, selectionFailed = false) }
                        if (offset != 0) {
                            requestHistoryPage(0)
                            return@launch
                        }
                    }
                    val displayPage = page?.let(historyOffsets::record)
                    _historyDrawer.update { it.copy(page = displayPage, loading = false, pageFailed = page == null) }
                }
            }
        }
    }

    @Synchronized
    fun openHistorySession(id: String) {
        val page = _historyDrawer.value.page ?: return
        if (!_uiState.value.isSessionDrawerOpen || _uiState.value.isApprovalFocus ||
            page.isUnavailable(id) || page.sessions.none { it.id == id }) return
        val token = historyRequests.requestSelection() ?: return
        _historyDrawer.update { it.copy(openingId = id, selectionFailed = false) }
        stopReplyOnSessionChange()
        workScope.launch {
            val opened = try {
                controller.openHistorySession(id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            synchronized(this@ChatViewModel) {
                if (!historyRequests.acceptsSelection(token) || !_uiState.value.isSessionDrawerOpen) return@launch
                if (opened) {
                    refreshLegacyProjection()
                    closeSessionDrawer()
                } else {
                    _historyDrawer.update { it.copy(openingId = null, selectionFailed = true) }
                }
            }
        }
    }

    @Synchronized
    fun createNewSession() {
        if (controller.state.value.historyReadOnly) {
            showNotice(R.string.ui_history_read_only, isError = false)
            return
        }
        // Invalidate immediately so a slower history response cannot dismiss a newly reopened drawer.
        closeSessionDrawer()
        stopReplyOnSessionChange()
        val create = {
            legacyRuntime?.createAndSelect() ?: run {
                val created = controller.createSession()
                controller.switchSession(created.id)
            }
        }
        if (remoteCommands != null) {
            runtimeCommand("create", create) { switched ->
                if (!switched) showNotice(R.string.settings_runtime_connecting, isError = false)
            }
        } else if (runCatching(create).getOrDefault(false)) {
            refreshLegacyProjection()
            _uiState.update { it.copy(isSessionDrawerOpen = false) }
        } else {
            showNotice(R.string.settings_runtime_connecting, isError = false)
        }
    }

    @Synchronized
    fun deleteSession(id: String) {
        if (controller.state.value.historyReadOnly) {
            showNotice(R.string.ui_history_read_only, isError = false)
            return
        }
        if (_uiState.value.activeSessionId == id) replySpeaker?.stop()
        val historyOffset = _historyDrawer.value.page?.offset
        val token = historyOffset?.let { historyRequests.currentPageRequest() }
        runtimeCommand("delete:$id", { controller.deleteSession(id) }) {
            synchronized(this) {
                if (token != null && historyRequests.acceptsPage(token)) {
                    requestHistoryPage(checkNotNull(historyOffset))
                }
            }
        }
    }

    fun openSessionDrawer() {
        _uiState.update {
            if (it.draft.isOpen || it.isApprovalFocus || it.runtimeApprovalDetailsUnavailable) it
            else it.copy(isSessionDrawerOpen = true, openAgentShortcuts = false)
        }
    }

    @Synchronized
    fun closeSessionDrawer() {
        leaveHistoryPage()
        _uiState.update { it.copy(isSessionDrawerOpen = false) }
    }

    /** 会话抽屉里的模型快捷切换：写偏好后顺手收起抽屉 —— 选完即走，与设置侧"选完返回"同语义。 */
    fun selectModel(modelName: String) {
        gateway.updatePreferences { it.modelName = modelName }
        closeSessionDrawer()
    }

    /** 手动触发上下文压缩：忙碌保护、异常可见，结束后通过瞬时提示条告知结果。 */
    fun compactContextNow() {
        if (_uiState.value.isExecuting || compactJob?.isActive == true) {
            showNotice(R.string.ui_compact_busy, isError = false)
            return
        }
        compactJob = workScope.launch {
            performCompactNow()
        }
    }

    private suspend fun performCompactNow(): Boolean = try {
        val compacted = controller.compactSession(_uiState.value.activeSessionId)
        if (compacted) {
            refreshLegacyProjection()
            showNotice(R.string.ui_compact_success, isError = false)
        } else {
            showNotice(R.string.ui_compact_skipped, isError = false)
        }
        compacted
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        val reason = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
        showNotice(R.string.ui_compact_failed, isError = true, args = listOf(reason))
        false
    }

    private fun observePhoneDraftInbox() {
        inboxJob = workScope.launch {
            ConsoleChatInbox.revision.collect {
                consumePendingPhoneDraft()
            }
        }
    }

    private fun consumePendingPhoneDraft() {
        val packet = ConsoleChatInbox.consumeLatest() ?: return
        applyPhoneDraftPacket(packet)
    }

    private fun applyPhoneDraftPacket(packet: PhoneDraftPacket) {
        if (packet.imageDataUrls.isEmpty() && packet.prompt.isBlank()) return
        packet.imageDataUrls.forEach { dataUrl -> addDraftImage(dataUrl) }
        if (packet.prompt.isNotBlank()) {
            changeDraft(packet.prompt)
        }
        openTextInput()
    }

    // ======================== 草稿与文字输入 ========================

    /** A shortcut only prepares an editable draft. Keep text and images bound to the same session. */
    @Synchronized
    fun startShortcutDraft(prefix: String) {
        val current = _uiState.value
        if (!current.isSessionDrawerOpen || current.historyReadOnly || current.isApprovalFocus ||
            current.activeSessionId != controller.state.value.activeSessionId) return
        val draft = current.draft.copy(isOpen = true, text = prefix + current.draft.text.removePrefix(prefix))
        if (!draftVault.save(current.activeSessionId, draft)) {
            showNotice(R.string.ui_draft_capacity, isError = true)
            return
        }
        _uiState.update {
            it.copy(draft = draft, draftSessionId = current.activeSessionId,
                isSessionDrawerOpen = false, openAgentShortcuts = false)
        }
        leaveHistoryPage()
    }

    fun openTextInput() = reduceDraft(TextInputEvent.Open)

    fun cancelTextInput() = reduceDraft(TextInputEvent.Cancel)

    fun changeDraft(text: String) = reduceDraft(TextInputEvent.Change(text))

    fun addDraftImage(dataUrl: String) = reduceDraft(TextInputEvent.AddImage(dataUrl))

    @Synchronized
    fun addPickedDraftImage(sessionId: String, dataUrl: String) {
        if (_uiState.value.draftSessionId != sessionId) return
        reduceDraft(TextInputEvent.AddImage(dataUrl))
    }

    fun removeDraftImage(index: Int) = reduceDraft(TextInputEvent.RemoveImage(index))

    /** 提交草稿：屏幕按钮与输入法 Action 键共用同一条路径。 */
    @Synchronized
    fun submitDraft() {
        val submittedState = _uiState.value
        if (submittedState.draft.isShortcutRequest) {
            val id = submittedState.draftSessionId ?: return
            if (id != submittedState.activeSessionId || id != controller.state.value.activeSessionId ||
                submittedState.isApprovalFocus || submittedState.runtimeApprovalDetailsUnavailable) {
                showNotice(R.string.ui_draft_bound_to_previous_chat, isError = false)
                return
            }
            val retained = submittedState.draft.copy(isOpen = false, text = "")
            if (!draftVault.save(id, retained)) return
            _uiState.update {
                it.copy(draft = retained, draftSessionId = null,
                    isSessionDrawerOpen = true, openAgentShortcuts = true)
            }
            return
        }
        if (submittedState.isExecuting) {
            showNotice(R.string.ui_send_busy, isError = false)
            return
        }
        val draft = submittedState.draft
        val afterSubmit = draft.reduce(TextInputEvent.Submit)
        if (afterSubmit === draft) return
        val prompt = afterSubmit.lastSent ?: return
        val id = submittedState.draftSessionId ?: return
        if (submittedState.activeSessionId != id || controller.state.value.activeSessionId != id) {
            showNotice(R.string.ui_draft_bound_to_previous_chat, isError = false)
            return
        }
        if (!draftVault.save(id, draft)) {
            showNotice(R.string.ui_draft_capacity, isError = true)
            return
        }
        val sent = draftVault.entry(id) ?: return
        submitPrompt(prompt, afterSubmit.lastSentImages, targetSession = id) {
            synchronized(this) {
                if (_uiState.value.activeSessionId == id && controller.state.value.activeSessionId == id && draftVault.clearIfSent(id, sent)) {
                    _uiState.update { state ->
                        if (state.draftSessionId == id ||
                            (state.draftSessionId == null && state.activeSessionId == id)
                        ) state.copy(
                            draftSessionId = null,
                            draft = if (state.activeSessionId == id) afterSubmit
                                else draftVault.project(state.activeSessionId, null, afterSubmit)
                        ) else state
                    }
                }
            }
        }
    }

    @Synchronized
    private fun reduceDraft(event: TextInputEvent) {
        val current = _uiState.value
        val draft = current.draft.reduce(event)
        val id = current.draftSessionId ?: current.activeSessionId
        if (!draftVault.save(id, draft)) {
            showNotice(R.string.ui_draft_capacity, isError = true)
            return
        }
        _uiState.update {
            it.copy(
                draft = if (draft.isOpen || id == it.activeSessionId) draft
                    else draftVault.project(it.activeSessionId, null, draft),
                draftSessionId = id.takeIf { draft.isOpen },
                isSessionDrawerOpen = it.isSessionDrawerOpen && !draft.isOpen
            )
        }
        if (!_uiState.value.isSessionDrawerOpen) leaveHistoryPage()
    }

    // ======================== 语音 ========================

    fun onVoiceListeningChanged(listening: Boolean) {
        _uiState.update { it.copy(isRecordingVoice = listening) }
    }

    /**
     * 语音识别的中间结果：只有设置里打开"边说边显示"才写进草稿；
     * 关闭时草稿一动不动，最终结果仍走 [onVoiceResult] 提交。
     */
    @Synchronized
    fun onVoicePartial(partial: String) {
        val current = _uiState.value.draft.text
        val merged = VoiceDraftGate.merge(current, partial, gateway.displayPreferences().asrLiveTranscript)
        if (merged != current) reduceDraft(TextInputEvent.Change(merged))
    }

    fun onVoiceResult(recognizedText: String) {
        _uiState.update {
            it.copy(isRecordingVoice = false)
        }
        triggerAgent(recognizedText)
    }

    fun onVoiceError(rawMessage: String?) {
        _uiState.update {
            it.copy(isRecordingVoice = false)
        }
        SpeechErrorNotice.notice(rawMessage)?.let {
            showNotice(textRes = it.textRes, isError = it.isError, args = it.args)
        }
    }

    // ======================== 瞬时提示 ========================

    fun showNotice(@StringRes textRes: Int, isError: Boolean, args: List<Any> = emptyList()) {
        noticeJob?.cancel()
        _uiState.update {
            it.copy(notice = ChatNotice(textRes = textRes, args = args, isError = isError))
        }
        noticeJob = workScope.launch {
            delay(noticeVisibleMs)
            _uiState.update { it.copy(notice = null) }
        }
    }

    // ======================== 外部 intent prompt ========================

    /**
     * 外部 intent prompt：进入主界面且空闲时消费一次。
     * 返回 true 表示已消费，调用方负责回清 externalPrompt。
     */
    fun consumeExternalPrompt(prompt: ExternalPrompt?, onAsyncConsumed: (Long) -> Unit = {}): Boolean {
        if (!ExternalPromptGate.shouldConsume(
                prompt = prompt,
                ready = !_uiState.value.isExecuting,
                lastConsumedSeq = null
            )
        ) {
            return false
        }
        val candidate = prompt!!
        if (!draftVault.claimExternal(candidate.seq)) return false
        val asyncSubmit = remoteCommands != null || asyncStandardStart
        val queued = submitPrompt(
            prompt = candidate.text.trim(),
            imageDataUrls = emptyList(),
            onRejected = { if (asyncSubmit) draftVault.releaseUnsent(candidate.seq) },
        ) {
            if (asyncSubmit) onAsyncConsumed(candidate.seq)
        }
        if (!queued) draftVault.releaseUnsent(candidate.seq)
        return queued && !asyncSubmit
    }

    companion object {
        /** 流式回答期间会话高频变化，合并成一次写盘，避免每条增量都碰磁盘。 */

        /**
         * 生产装配：把 Android 侧协作者（引擎 / 偏好）一次性接进 ViewModel。
         * 上下文取 Application —— 引擎内部只用注册广播、剪贴板与系统服务，与 Activity 上下文等价且不泄漏。
         */
        fun factory(
            application: Application,
            gateway: AgentGateway
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                ChatViewModel(
                    application = application,
                    gateway = gateway
                ) as T
        }

        fun factory(
            application: Application,
            runtime: RuntimeController
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                ChatViewModel(
                    application = application,
                    gateway = RuntimeObserverGateway(runtime),
                    sessionStore = null,
                    runtime = runtime
                ) as T
        }

        internal class RuntimeObserverGateway(private val runtime: RuntimeController) : AgentGateway {
            override var onRequireConfirmation: (suspend (String, String, RiskAssessment) -> Boolean)? = null
            override var onReasoningEffortIgnored: (() -> Unit)? = null
            override suspend fun send(prompt: String, existingBlocks: List<ConversationBlock>, onStateUpdate: (AgentExecutionState) -> Unit) = Unit
            override fun stop() = Unit
            override fun clearSession() = Unit
            override fun loadSession(history: List<com.example.myapplication.agent.ChatMessage>) = Unit
            override fun snapshotHistory(): List<com.example.myapplication.agent.ChatMessage> = emptyList()
            override fun updatePreferences(update: (com.example.myapplication.agent.AgentPreferences) -> Unit) =
                runtime.updatePreferencesBlock(update)
            override fun displayPreferences() = runtime.displayPreferencesSnapshot()
            override fun registeredTools(): List<com.example.myapplication.agent.ToolDefinition> =
                runtime.registeredTools()
            override fun clearLongTermMemory() = runtime.clearLongTermMemory()
            override fun memoryFactCount(): Int = runtime.memoryFactCount()
        }
    }
}


internal val TextInputState.isShortcutRequest: Boolean
    get() = isOpen && (text == "/" || text == "／")

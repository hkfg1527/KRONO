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
import com.example.myapplication.agent.ApprovalChoice
import com.example.myapplication.agent.GestureAction
import com.example.myapplication.agent.GestureRequestQueue
import com.example.myapplication.agent.ReplySpeech
import com.example.myapplication.agent.ReplySpeaker
import com.example.myapplication.agent.VoiceDraftGate
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.remote.ConsoleChatInbox
import com.example.myapplication.agent.remote.PhoneDraftPacket
import com.example.myapplication.agent.session.SessionStore
import com.example.myapplication.presentation.ui.settings.shouldKeep
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.presentation.ui.BottomBarMode
import com.example.myapplication.presentation.ui.BottomBlockMode
import com.example.myapplication.presentation.ui.StreamingThrottleState
import com.example.myapplication.presentation.ui.chat.CapsuleExpansion
import com.example.myapplication.presentation.ui.chat.CapsuleKeys
import com.example.myapplication.agent.ThoughtDuration
import com.example.myapplication.presentation.ui.chat.StreamingTail
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

/** 审批等待上限：放下手表 / 人走开之后不许把整轮永久挂死（超时按拒绝处理）。 */
internal const val ApprovalWaitTimeoutMs: Long = 90_000L

/**
 * 聊天主界面的状态所有者：会话、草稿、审批挂起项、底部块模式与瞬时提示全部收敛在这里，
 * Composable 只读 [uiState] 并回调本类的方法。
 *
 * 外部协作方只有 [AgentGateway] 一层：AgentDispatcher 的业务语义（风险闸门、审批挂起、
 * 工具执行、流式回调顺序）原样留在引擎内，本类只负责把回调映射成 UI 状态。
 */
class ChatViewModel(
    application: Application,
    private val gateway: AgentGateway,
    /** 会话落盘出口：生产取 filesDir，单测注入临时目录或注定失败的路径。 */
    private val sessionStore: SessionStore? =
        application.filesDir?.let { SessionStore(File(it, "sessions.txt")) },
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
    private val approvalWaitTimeoutMs: Long = ApprovalWaitTimeoutMs
) : AndroidViewModel(application) {

    private val workScope: CoroutineScope = scope ?: viewModelScope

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

    /** 审批挂起项的续体：放行/拒绝/停止/返回键都通过它交回结论，AtomicReference 防止跨线程重复恢复。 */
    private val pendingContinuation = AtomicReference<CancellableContinuation<ApprovalChoice>?>(null)
    private var executionJob: Job? = null
    private var executionEpoch: Long = 0L
    private var cancelledEpoch: Long = -1L
    private var noticeJob: Job? = null
    private var compactJob: Job? = null
    private var inboxJob: Job? = null
    private var consumedExternalSeq: Long? = null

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
        gateway.onRequireConfirmation = { toolName, _, risk -> awaitApprovalDecision(toolName, risk) }
        // 供应商拒收 reasoning_effort：引擎已去掉字段重试，这里只负责把"已忽略"讲清楚
        gateway.onReasoningEffortIgnored = {
            showNotice(R.string.wearchat_notice_reasoning_effort_ignored, isError = false)
        }

        restoreSessions()
        persistSessions()
        consumePendingPhoneDraft()
        observePhoneDraftInbox()
    }

    /** 启动时恢复上次会话；按保留天数清理已过期且非当前活跃的旧会话，历史同时灌回引擎。 */
    private fun restoreSessions(nowMs: Long = System.currentTimeMillis()) {
        val store = sessionStore ?: return
        val snapshot = store.load() ?: return
        val active = snapshot.sessions.firstOrNull { it.id == snapshot.activeSessionId }
            ?: snapshot.sessions.firstOrNull()
            ?: return
        val retentionDays = gateway.displayPreferences().sessionRetentionDays
        val retained = snapshot.sessions.filter { session ->
            session.id == active.id || shouldKeep(session.createdAt, nowMs, retentionDays)
        }
        val finalSessions = if (retained.size < snapshot.sessions.size) {
            if (store.save(retained, active.id).isSuccess) retained else snapshot.sessions
        } else {
            snapshot.sessions
        }
        _uiState.update { state ->
            state.copy(
                sessions = finalSessions,
                activeSessionId = active.id,
                agentState = state.agentState.copy(conversationBlocks = active.conversationBlocks)
            )
        }
        gateway.loadSession(active.history)
    }

    /** 异步剪枝过期非活跃会话：磁盘写入在 [ioDispatcher] 执行，避免阻塞主线程。 */
    suspend fun pruneExpiredSessionsAsync(nowMs: Long = System.currentTimeMillis()) {
        val store = sessionStore ?: return
        val retentionDays = gateway.displayPreferences().sessionRetentionDays
        if (retentionDays <= 0) return
        val current = _uiState.value
        val activeId = current.activeSessionId
        val retained = current.sessions.filter { session ->
            session.id == activeId || shouldKeep(session.createdAt, nowMs, retentionDays)
        }
        if (retained.size >= current.sessions.size) return
        val saved = withContext(ioDispatcher) { store.save(retained, activeId).isSuccess }
        if (saved) {
            _uiState.update { state ->
                val keptIds = retained.mapTo(HashSet()) { it.id }
                state.copy(
                    sessions = state.sessions.filter { it.id == state.activeSessionId || it.id in keptIds }
                )
            }
        }
    }

    /** 根据当前保留天数清理过期非活跃会话；先成功写盘再更新界面态，防止写失败丢数据。 */
    fun pruneExpiredSessions(nowMs: Long = System.currentTimeMillis()) {
        val store = sessionStore ?: return
        val retentionDays = gateway.displayPreferences().sessionRetentionDays
        if (retentionDays <= 0) return
        val current = _uiState.value
        val activeId = current.activeSessionId
        val retained = current.sessions.filter { session ->
            session.id == activeId || shouldKeep(session.createdAt, nowMs, retentionDays)
        }
        if (retained.size >= current.sessions.size) return
        if (store.save(retained, activeId).isSuccess) {
            _uiState.update { state ->
                val keptIds = retained.mapTo(HashSet()) { it.id }
                state.copy(
                    sessions = state.sessions.filter { it.id == state.activeSessionId || it.id in keptIds }
                )
            }
        }
    }

    /** 会话一变就落盘；流式回答期间变更密集，用 collectLatest + delay 合并成一次写。 */
    private fun persistSessions() {
        val store = sessionStore ?: return
        workScope.launch {
            uiState
                .map { it.sessions to it.activeSessionId }
                .distinctUntilChanged()
                .collectLatest { (sessions, activeId) ->
                    delay(SESSION_SAVE_DEBOUNCE_MS)
                    saveSessions(store, sessions, activeId)
                }
        }
    }

    /**
     * 写盘结果必须变成可观测状态：把 [SessionStore.save] 的返回值丢掉就等于回到空 catch。
     * 先隔 [SESSION_SAVE_RETRY_MS] 重试一次（瞬时失败不该立刻惊动用户），
     * 重试仍失败才置 [ChatUiState.sessionSaveFailed]；下一次写成功立刻清掉它。
     * 手表上不弹窗、不 Toast，这个标记由聊天页渲染成一行说明。
     */
    private suspend fun saveSessions(store: SessionStore, sessions: List<ChatSession>, activeId: String) {
        val firstAttemptOk = withContext(ioDispatcher) { store.save(sessions, activeId).isSuccess }
        if (firstAttemptOk) {
            markSessionSaveFailed(false)
            return
        }
        delay(SESSION_SAVE_RETRY_MS)
        val retryFailed = withContext(ioDispatcher) { store.save(sessions, activeId).isFailure }
        markSessionSaveFailed(retryFailed)
    }

    /** 只在值真的翻转时发新快照：写盘是高频路径，别为每一份相同的状态再推一次。 */
    private fun markSessionSaveFailed(failed: Boolean) {
        _uiState.update { state ->
            if (state.sessionSaveFailed == failed) state else state.copy(sessionSaveFailed = failed)
        }
    }

    override fun onCleared() {
        cancelledEpoch = executionEpoch
        discardTrailingUpdate()
        gateway.onRequireConfirmation = null
        gateway.onReasoningEffortIgnored = null
        gateway.stop()
        executionJob?.cancel()
        replySpeaker?.release()
        replySpeaker = null
        noticeJob?.cancel()
        compactJob?.cancel()
        inboxJob?.cancel()
        pendingContinuation.getAndSet(null)?.let { if (it.isActive) it.resume(ApprovalChoice.DENY) }
    }

    // ======================== 发送与执行 ========================

    /**
     * 触发一轮 Agent 执行。返回 false 表示正在执行中（本次忽略），
     * 调用方据此决定是否播底栏激荡波纹——被忽略的发送不该有动效。
     */
    fun triggerAgent(prompt: String, imageDataUrls: List<String> = emptyList()): Boolean {
        if (_uiState.value.isExecuting) return false

        val existingBlocks = _uiState.value.activeSession.conversationBlocks
        val sessionTitle = _uiState.value.activeSession.title
        val updatedTitle = if (sessionTitle == "新对话" || sessionTitle == "当前对话") {
            prompt.take(12)
        } else {
            sessionTitle
        }

        _uiState.update {
            it.copy(
                isExecuting = true, isThinkingActive = true, isTaskCompleted = false,
                replyPromptId = null, isStreamingBurst = false
            )
        }

        // 合帧窗口来自设置项 stream_emit_interval_ms：每轮开场重读一次，
        // 于是设置页调完不必杀进程，下一轮就按新窗口合帧
        turnDisplay = gateway.displayPreferences()
        throttle.updateInterval(turnDisplay.streamEmitIntervalMs.toLong())
        throttle.updateCharsPerEmitThreshold(turnDisplay.streamEmitChars)
        // 新一轮从空基线起算：首帧立即可见，突发判定不看上一轮的残留文本
        discardTrailingUpdate()
        throttle.reset()


        val previousJob = executionJob
        val myEpoch = ++executionEpoch
        executionJob = workScope.launch {
            previousJob?.cancelAndJoin()
            gateway.send(prompt, existingBlocks, imageDataUrls) { newState ->
                onAgentStateUpdate(newState, updatedTitle, myEpoch)
            }
        }
        return true
    }

    // 取消使 dispatcher 的最终回调过期，不能再等它把思考计时停下来。
    private fun List<ConversationBlock>.freezeStream(): List<ConversationBlock> {
        if (none { (it is ConversationBlock.Thought && it.isStreaming) ||
                (it is ConversationBlock.Text && it.isStreaming) }) return this
        val now = System.currentTimeMillis()
        return map { block ->
            when {
                block is ConversationBlock.Thought && block.isStreaming ->
                    block.copy(isStreaming = false, durationMs = ThoughtDuration.between(block.startedAtMs, now))
                block is ConversationBlock.Text && block.isStreaming -> block.copy(isStreaming = false)
                else -> block
            }
        }
    }

    private fun ChatUiState.freezeActiveStream(): ChatUiState {
        val frozen = blocks.freezeStream()
        return withThought(null, null).copy(
            agentState = agentState.copy(conversationBlocks = frozen, isThinking = false),
            sessions = if (frozen === blocks) sessions else sessions.map {
                if (it.id == activeSessionId) it.copy(conversationBlocks = frozen) else it
            }
        )
    }

    /** 等待、真实摘要、正文共用一张卡。点过的胶囊始终以用户选择为准。 */
    private fun ChatUiState.withThought(
        waitingFor: String?,
        live: ConversationBlock.Thought?
    ): ChatUiState {
        val liveKey = live?.let(CapsuleKeys::of)
        val pending = waitingFor?.let { id ->
            pendingThought ?: ConversationBlock.Thought(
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

    /** 停止：取消引擎执行 + 拒绝挂起审批 + 放开审批闩锁。 */
    fun stopAgent() {
        // 决策锁：塌缩动画期间"放行"已经生效，停止键不允许再把它改写成拒绝
        if (_uiState.value.isApprovalCollapsing) return
        cancelledEpoch = executionEpoch
        gateway.stop()
        // 停止键必须立刻闭麦：正文停了、声音还在念上一段，用户会以为没停下来
        replySpeaker?.stop()
        cancelExecutionJob()
        pendingContinuation.getAndSet(null)?.let { if (it.isActive) it.resume(ApprovalChoice.DENY) }
        _uiState.update {
            it.freezeActiveStream().copy(
                // 挂起项必须跟停止一起清：底栏强制展开、浮层文案与滑块风险都读它，
                // 留着等于"按了停止，审批还在等一个永远不会来的结论"。
                pendingApproval = null,
                // 审批已经作废，塌缩闩锁跟着放开：留着会让之后每次放行/拒绝都在入口被挡掉
                isApprovalCollapsing = false,
                // 闩锁是字段唯一还需要显式放开的写入，形态本身一律派生
                bottomBlockMode = BottomBlockMode.IDLE,
                isExecuting = false,
                isThinkingActive = false,
                // 被停掉的一轮不是"任务完成"：只 cancel 不 join 时，这里不让上一轮的 true 冒充终态
                isTaskCompleted = false
            )
        }
    }

    /**
     * 取消在途执行，并且真的等它退出。
     *
     * 停止与切会话这两处以前只 `cancel()` 不 join（重发路径 [triggerAgent] 反而是 cancelAndJoin）：
     * `cancel()` 只给 job 打标记，`send()` 收尾时的那次回调要等调度器把取消处理完才回来，
     * 于是回调落在取消之后。回调先于 job 结束执行，所以光 join 拦不住它 —— 真正的闸是
     * [onAgentStateUpdate] 里"这一轮已取消"的判断；这里补 cancelAndJoin 是让 `send()` 确实收尾，
     * 停止/切会话之后不会有一个还没退出的旧请求往下走。
     * 不能同步 join：这两个方法都在 UI 线程上被直接调用，阻塞会把界面卡死。
     */
    private fun cancelExecutionJob() {
        discardTrailingUpdate()
        val job = executionJob ?: return
        job.cancel()
        workScope.launch { job.cancelAndJoin() }
    }

    /** 硬件手势分派入口：STOP_TURN 立即触发 stopAgent() 中断在途请求与审批。 */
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
    private fun onAgentStateUpdate(
        newState: AgentExecutionState, updatedTitle: String, epoch: Long, flush: Boolean = false
    ) {
        // 取消之后一律不落地。cancel() 只是给 job 打标记，send() 收尾时的那次回调要等调度器
        // 把取消处理完才回来 —— 它晚于取消到达，join 也拦不住（回调在 job 结束之前执行）。
        // 所以取消的那一刻就让这一轮的 epoch 作废，旧轮回调在入口被丢弃：
        // 停止后的正文、标题、完成标记不再被旧一轮改写。
        if (epoch != executionEpoch || epoch == cancelledEpoch || !_uiState.value.isExecuting) return
        val blocks = if (newState.isFinished) newState.conversationBlocks.freezeStream()
            else newState.conversationBlocks
        val previousBlock = _uiState.value.blocks.lastOrNull()
        val last = blocks.lastOrNull()
        val prompt = (last as? ConversationBlock.Text)?.takeIf { it.isUser }
        val waitingFor = prompt?.id?.takeIf {
            turnDisplay.showThoughtChain && newState.isThinking && !newState.isFinished &&
                !newState.isExecutingTool && newState.errorMessage.isNullOrBlank()
        }
        val live = (last as? ConversationBlock.Thought)?.takeIf { it.isStreaming }
        // 只合并同一段正在增长的文字。换块、光标停止、工具状态和终态都立即可见。
        val sameStream = (live != null && previousBlock is ConversationBlock.Thought &&
            previousBlock.isStreaming && live.id == previousBlock.id) ||
            (last is ConversationBlock.Text && last.isStreaming && previousBlock is ConversationBlock.Text &&
                previousBlock.isStreaming && last.id == previousBlock.id)
        val now = uptimeMs()
        val tail = StreamingTail.of(blocks)
        val emitNow = throttle.accept(
            newText = tail,
            nowMs = now,
            force = flush || newState.isFinished || !sameStream || tail.isEmpty()
        )
        // 一扇合帧窗口只设一次截止时间。网络停顿时也要显示该窗口的最后一包。
        if (emitNow) {
            discardTrailingUpdate()
        } else {
            trailingUpdate = { onAgentStateUpdate(newState, updatedTitle, epoch, flush = true) }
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
            val history = if (sameStream && !newState.isFinished) null else gateway.snapshotHistory()
            _uiState.update { current ->
                if (epoch != executionEpoch || epoch == cancelledEpoch || !current.isExecuting) return@update current
                current.withThought(waitingFor, live).copy(
                    replyPromptId = prompt?.id ?: current.replyPromptId,
                    isThinkingActive = !newState.isFinished && (newState.isExecutingTool ||
                        (newState.isThinking && !(last is ConversationBlock.Text && !last.isUser))),
                    isStreamingBurst = throttle.isBurst,
                    agentState = if (blocks === newState.conversationBlocks) newState
                        else newState.copy(conversationBlocks = blocks),
                    sessions = current.sessions.map { session ->
                        if (session.id == current.activeSessionId) {
                            session.copy(
                                title = updatedTitle,
                                conversationBlocks = blocks,
                                history = history ?: session.history
                            )
                        } else {
                            session
                        }
                    }
                )
            }
        }

        if (newState.isFinished) {
            speakReplyIfEnabled(newState.conversationBlocks)
            _uiState.update {
                it.copy(
                    isExecuting = false,
                    isThinkingActive = false,
                    isTaskCompleted = true
                )
            }
        } else if (!newState.isThinking && !newState.isExecutingTool) {
            // 思考/工具阶段收尾：仍挂着审批说明引擎还在等结论，这一格不能抹
            _uiState.update {
                if (it.isApprovalFocus) it else it.copy(pendingApproval = null)
            }
        }
    }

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
    private suspend fun awaitApprovalDecision(toolName: String, risk: RiskAssessment): Boolean {
        val stale = pendingContinuation.getAndSet(null)
        stale?.let { if (it.isActive) it.resume(ApprovalChoice.DENY) }

        _uiState.update {
            it.copy(
                pendingApproval = PendingApproval(
                    toolName = toolName,
                    risk = risk,
                    command = risk.commandText
                ),
                bottomBlockMode = BottomBlockMode.ACTION_ALLOW,
                // 新一轮审批从完整态开始：上一轮放行留下的塌缩进度必须归零
                isApprovalCollapsing = false
            )
        }
        suspend fun awaitDecision(): ApprovalChoice = suspendCancellableCoroutine { continuation ->
            val previous = pendingContinuation.getAndSet(continuation)
            previous?.let { if (it.isActive) it.resume(ApprovalChoice.DENY) }
            continuation.invokeOnCancellation {
                if (pendingContinuation.compareAndSet(continuation, null)) {
                    _uiState.update {
                        it.copy(
                            isApprovalCollapsing = false,
                            bottomBlockMode = BottomBlockMode.IDLE,
                            pendingApproval = null
                        )
                    }
                }
            }
        }
        val decision: ApprovalChoice? = if (approvalWaitTimeoutMs <= 0L) {
            awaitDecision()
        } else {
            withTimeoutOrNull(approvalWaitTimeoutMs) { awaitDecision() }
        }
        if (decision == null) {
            // 超时 = 拒绝：先把挂起态收干净，再把"没人应答"说出来，界面不许停在审批态
            pendingContinuation.getAndSet(null)
            _uiState.update {
                it.copy(
                    pendingApproval = null,
                    isApprovalCollapsing = false,
                    bottomBlockMode = BottomBlockMode.IDLE
                )
            }
            showNotice(R.string.ui_approval_timeout, isError = true)
            android.util.Log.i("ChatViewModel", "审批等待超时，按拒绝处理：tool=" + toolName)
        }
        if (decision == ApprovalChoice.ALLOW_AND_REMEMBER) {
            ApprovalRememberPolicy.keyOf(risk)?.let { key ->
                gateway.updatePreferences { it.rememberShellCommand(key) }
            }
        }
        return decision != null && decision != ApprovalChoice.DENY
    }

    /** 放行：先播塌缩动画，动画走完才把结论交回 Agent。 */
    fun approvePending() {
        completePendingApproval(ApprovalChoice.ALLOW_ONCE)
    }

    private fun completePendingApproval(choice: ApprovalChoice) {
        val approved = pendingContinuation.get() ?: return
        if (_uiState.value.isApprovalCollapsing) return
        // 钉住这一次点击对应的那一份续体。塌缩动画（[approvalCollapseMs]）走完前，这期间审批可能
        // 已经超时（按拒绝交回）、被停止，或者引擎已经就地发起了下一条审批；收尾时通过 compareAndSet 原子抢占，
        // 绝不重复恢复或误交下一条工具调用。
        _uiState.update { it.copy(isApprovalCollapsing = true) }
        workScope.launch {
            delay(approvalCollapseMs)
            // 已经不是当时那一条了：这次放行随超时/取消一起作废，不交回任何结论、不写任何状态
            if (!pendingContinuation.compareAndSet(approved, null)) return@launch
            _uiState.update {
                it.copy(
                    isApprovalCollapsing = false,
                    bottomBlockMode = BottomBlockMode.IDLE,
                    pendingApproval = null
                )
            }
            if (approved.isActive) {
                approved.resume(choice)
            }
        }
    }

    /**
     * 动画结束且原审批成功交回后，才允许记住归一化命令。
     * 破坏性命令写不进去（[AgentPreferences.rememberShellCommand] 直接拒绝），
     * 因此这条路径不可能把危险命令变成"以后不再问"。
     */
    fun approvePendingAndRemember() {
        completePendingApproval(ApprovalChoice.ALLOW_AND_REMEMBER)
    }

    /** 拒绝 / 返回键退出审批：立刻交回 false，不走塌缩动画。 */
    fun rejectPending() {
        // 决策锁：放行后的 220ms 塌缩窗口内按返回/点拒绝，会把已生效的"放行"改写成"拒绝"
        // （危险命令被真正拒绝，与用户刚才的操作相反）。锁用已有的塌缩状态，不新增字段。
        if (_uiState.value.isApprovalCollapsing) return
        // 与放行同一条顺序：先摘状态与续体再交回结论，否则引擎就地发起的下一次审批会被这里抹掉。
        val answered = pendingContinuation.getAndSet(null)
        _uiState.update { it.copy(bottomBlockMode = BottomBlockMode.IDLE, pendingApproval = null) }
        answered?.let { if (it.isActive) it.resume(ApprovalChoice.DENY) }
    }

    /** 审批滑块进度：0=拒绝，1=放行，由底栏回调驱动点阵着色。 */
    fun onApprovalProgress(progress: Float) {
        _uiState.update { it.copy(approvalProgress = progress) }
    }

    // ======================== 会话 ========================

    private fun abortActiveExecutionForSessionSwitch() {
        val st = _uiState.value
        if (st.isExecuting || st.pendingApproval != null || executionJob?.isActive == true) {
            cancelledEpoch = executionEpoch
            executionEpoch += 1
            gateway.stop()
            replySpeaker?.stop()
            cancelExecutionJob()
            pendingContinuation.getAndSet(null)?.let { if (it.isActive) it.resume(ApprovalChoice.DENY) }
            _uiState.update {
                it.freezeActiveStream().copy(
                    pendingApproval = null,
                    // 同上：审批作废时塌缩闩锁必须一起放开
                    isApprovalCollapsing = false,
                    bottomBlockMode = BottomBlockMode.IDLE,
                    isExecuting = false,
                    isThinkingActive = false
                )
            }
        }
    }

    fun switchToSession(id: String) {
        val current = _uiState.value
        val target = current.sessions.find { it.id == id } ?: return
        abortActiveExecutionForSessionSwitch()
        gateway.loadSession(target.history)
        _uiState.update {
            it.copy(
                activeSessionId = id,
                replyPromptId = null,
                agentState = it.agentState.copy(
                    conversationBlocks = target.conversationBlocks,
                    isFinished = true,
                    isThinking = false
                ),
                isSessionDrawerOpen = false
            )
        }
    }

    fun createNewSession() {
        abortActiveExecutionForSessionSwitch()
        val newSession = ChatSession(
            title = "新对话",
            conversationBlocks = listOf(
                ConversationBlock.Text(
                    id = UUID.randomUUID().toString(),
                    content = DEFAULT_SESSION_PROMPT,
                    isUser = false
                )
            )
        )
        gateway.clearSession()
        _uiState.update {
            it.copy(
                sessions = listOf(newSession) + it.sessions,
                activeSessionId = newSession.id,
                replyPromptId = null,
                agentState = AgentExecutionState(
                    prompt = "新对话就绪",
                    conversationBlocks = newSession.conversationBlocks,
                    isFinished = true
                ),
                isSessionDrawerOpen = false
            )
        }
    }

    fun deleteSession(id: String) {
        if (_uiState.value.activeSessionId == id) {
            abortActiveExecutionForSessionSwitch()
        }
        val remaining = _uiState.value.sessions.filter { it.id != id }
        if (remaining.isEmpty()) {
            createNewSession()
            return
        }
        _uiState.update { it.copy(sessions = remaining) }
        if (_uiState.value.activeSessionId == id) {
            switchToSession(remaining.first().id)
        }
    }

    fun openSessionDrawer() {
        _uiState.update {
            if (it.draft.isOpen || it.isApprovalFocus) it else it.copy(isSessionDrawerOpen = true)
        }
    }

    fun closeSessionDrawer() {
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

    /** 供网页控制台同步调用的上下文压缩入口：复用同一忙碌保护与状态更新逻辑。 */
    suspend fun compactNowForConsole(): Boolean {
        if (_uiState.value.isExecuting || compactJob?.isActive == true) {
            showNotice(R.string.ui_compact_busy, isError = false)
            return false
        }
        return performCompactNow()
    }

    private suspend fun performCompactNow(): Boolean = try {
        val compacted = gateway.compactNow()
        if (compacted) {
            val compactedHistory = gateway.snapshotHistory()
            _uiState.update { current ->
                current.copy(
                    sessions = current.sessions.map { session ->
                        if (session.id == current.activeSessionId) {
                            session.copy(history = compactedHistory)
                        } else {
                            session
                        }
                    }
                )
            }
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

    fun openTextInput() = reduceDraft(TextInputEvent.Open)

    fun cancelTextInput() = reduceDraft(TextInputEvent.Cancel)

    fun changeDraft(text: String) = reduceDraft(TextInputEvent.Change(text))

    fun addDraftImage(dataUrl: String) = reduceDraft(TextInputEvent.AddImage(dataUrl))

    fun removeDraftImage(index: Int) = reduceDraft(TextInputEvent.RemoveImage(index))

    /** 提交草稿：屏幕按钮与输入法 Action 键共用同一条路径。 */
    fun submitDraft() {
        if (_uiState.value.isExecuting) {
            showNotice(R.string.ui_send_busy, isError = false)
            return
        }
        val afterSubmit = _uiState.value.draft.reduce(TextInputEvent.Submit)
        _uiState.update { it.copy(draft = afterSubmit) }
        afterSubmit.lastSent?.let { triggerAgent(it, afterSubmit.lastSentImages) }
    }

    private fun reduceDraft(event: TextInputEvent) {
        _uiState.update {
            val draft = it.draft.reduce(event)
            it.copy(draft = draft, isSessionDrawerOpen = it.isSessionDrawerOpen && !draft.isOpen)
        }
    }

    // ======================== 语音 ========================

    fun onVoiceListeningChanged(listening: Boolean) {
        _uiState.update { it.copy(isRecordingVoice = listening) }
    }

    /**
     * 语音识别的中间结果：只有设置里打开"边说边显示"才写进草稿；
     * 关闭时草稿一动不动，最终结果仍走 [onVoiceResult] 提交。
     */
    fun onVoicePartial(partial: String) {
        val live = gateway.displayPreferences().asrLiveTranscript
        _uiState.update { current ->
            val merged = VoiceDraftGate.merge(current.draft.text, partial, live)
            if (merged == current.draft.text) {
                current
            } else {
                current.copy(draft = current.draft.reduce(TextInputEvent.Change(merged)))
            }
        }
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
    fun consumeExternalPrompt(prompt: ExternalPrompt?): Boolean {
        if (!ExternalPromptGate.shouldConsume(
                prompt = prompt,
                ready = !_uiState.value.isExecuting,
                lastConsumedSeq = consumedExternalSeq
            )
        ) {
            return false
        }
        consumedExternalSeq = prompt!!.seq
        triggerAgent(prompt.text.trim())
        return true
    }

    companion object {
        /** 流式回答期间会话高频变化，合并成一次写盘，避免每条增量都碰磁盘。 */
        private const val SESSION_SAVE_DEBOUNCE_MS = 800L

        /** 写盘失败后的重试间隔：一次瞬时失败不必惊动用户，但也不该拖到下一次变更才重试。 */
        private const val SESSION_SAVE_RETRY_MS = 1200L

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
    }
}

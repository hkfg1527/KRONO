package com.example.myapplication.agent.runtime

import com.example.myapplication.agent.AgentDisplayPreferences
import com.example.myapplication.agent.AgentExecutionState
import com.example.myapplication.agent.AgentGateway
import com.example.myapplication.agent.ApprovalChoice
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.AgentRole
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.ThoughtDuration
import com.example.myapplication.agent.ToolResult
import com.example.myapplication.agent.hasCompleteUnicode
import com.example.myapplication.agent.broker.TaskModelOptIn
import com.example.myapplication.agent.broker.OwnerReviewProgress
import com.example.myapplication.agent.broker.restoreInterruptedReview
import com.example.myapplication.agent.broker.withReviewReport
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.agent.session.SessionStore
import com.example.myapplication.agent.session.SessionSaveIssue
import com.example.myapplication.agent.session.sessionSaveIssue
import com.example.myapplication.agent.session.sessionCatalogGeneration
import com.example.myapplication.agent.session.RecoveryAvailability
import com.example.myapplication.agent.workspace.TaskWorkspaceContext
import com.example.myapplication.agent.workspace.TaskWorkspaceLease
import com.example.myapplication.agent.workspace.OwnerArtifactArchive
import com.example.myapplication.agent.workspace.OwnerTaskArtifact
import com.example.myapplication.agent.workspace.TaskWorkspaceStore
import java.io.IOException
import com.example.myapplication.presentation.ui.settings.shouldKeep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

data class RuntimePendingApproval(
    val taskId: String,
    val toolName: String,
    val risk: RiskAssessment,
    val command: String = risk.commandText,
    val requestId: String = UUID.randomUUID().toString()
)

internal fun approvalContentDisplayable(approval: RuntimePendingApproval): Boolean =
    approval.command.length <= 8_192 && approval.risk.commandText.length <= 8_192 &&
        approval.toolName.length in 1..128 && approval.risk.riskSummary.length <= 4_096 &&
        approval.risk.whatItDoes.length <= 4_096 && approval.risk.worstCase.length <= 4_096 &&
        listOf(approval.command, approval.risk.commandText, approval.toolName,
            approval.risk.riskSummary, approval.risk.whatItDoes, approval.risk.worstCase).all { it.hasCompleteUnicode() }

data class TaskRuntimeState(
    val sessionId: String,
    val agentState: AgentExecutionState,
    val isExecuting: Boolean = false,
    val isThinkingActive: Boolean = false,
    val isTaskCompleted: Boolean = false,
    val pendingApproval: RuntimePendingApproval? = null,
    val isApprovalCollapsing: Boolean = false,
    val approvalTimeoutSeq: Long = 0L,
    val completionSeq: Long = 0L,
    val reasoningIgnoredSeq: Long = 0L,
    val approvalDetailsUnavailable: Boolean = false,
    val terminalOrder: Long = 0L,
    val lastTerminalStatus: TaskStatus? = null,
    val lastTerminalError: String? = null,
)

data class AgentRuntimeSnapshot(
    val sessions: List<ChatSession>,
    val activeSessionId: String,
    val tasks: Map<String, TaskRuntimeState>,
    val sessionSaveFailed: Boolean = false,
    val projectionLimited: Boolean = false,
    val storedImagesLimited: Boolean = false,
    val historyRecoveryActive: Boolean = false,
    val historyReadOnly: Boolean = false,
    val saveIssue: SessionSaveIssue? = null,
) {
    val activeSession: ChatSession
        get() = sessions.firstOrNull { it.id == activeSessionId } ?: sessions.first()

    val activeTask: TaskRuntimeState
        get() = tasks[activeSessionId] ?: TaskRuntimeState(
            sessionId = activeSessionId,
            agentState = AgentExecutionState(
                prompt = "就绪",
                conversationBlocks = activeSession.conversationBlocks,
                completedToolResults = activeSession.toolResults(),
                isFinished = true
            )
        )

    val runningTaskCount: Int
        get() = tasks.values.count { it.isExecuting }

    val waitingApprovalCount: Int
        get() = tasks.values.count { it.pendingApproval != null }

    val hasActiveTasks: Boolean
        get() = runningTaskCount > 0 || waitingApprovalCount > 0
}

const val CONSOLE_NOTIFICATION_CHANNEL_ID = "console"

/** Formats the single shared foreground notification status line without duplicating bars. */
object RuntimeNotificationText {
    fun title(runningCount: Int, waitingCount: Int, showTaskCounts: Boolean = true): String =
        if (showTaskCounts && (runningCount > 0 || waitingCount > 0)) "KRONO 任务执行中" else "网页控制台运行中"

    fun content(
        port: Int, runningCount: Int, waitingCount: Int, showTaskCounts: Boolean = true,
        consoleRequested: Boolean = true
    ): String {
        val portText = if (port > 0) "端口 $port" else "启动失败：端口被占用"
        if (!showTaskCounts || (runningCount <= 0 && waitingCount <= 0)) {
            return if (port > 0) "$portText · 四位码见设置页" else portText
        }
        return buildList {
            if (waitingCount > 0) add("待审批 $waitingCount")
            if (runningCount > 0) add("运行中 $runningCount")
            if (consoleRequested) add(portText)
        }.joinToString(" · ")
    }
}

internal fun ChatSession.toolResults(): List<ToolResult> = history.mapNotNull { msg ->
    if (msg.role != AgentRole.TOOL) return@mapNotNull null
    ToolResult(
        msg.toolCallId ?: return@mapNotNull null,
        msg.name ?: return@mapNotNull null,
        msg.content.orEmpty(),
        msg.toolError
    )
}

internal fun List<ConversationBlock>.freezeStreamingBlocks(restoring: Boolean = false): List<ConversationBlock> {
    if (none {
            (it is ConversationBlock.Thought && it.isStreaming) ||
                (it is ConversationBlock.ToolCall && it.isExecuting) ||
                (it is ConversationBlock.Text && it.isStreaming)
        }
    ) {
        return this
    }
    val now = System.currentTimeMillis()
    return map { block ->
        when {
            block is ConversationBlock.Thought && block.isStreaming -> block.copy(
                isStreaming = false,
                durationMs = if (restoring) block.durationMs else ThoughtDuration.between(block.startedAtMs, now)
            )
            block is ConversationBlock.ToolCall && block.isExecuting -> block.copy(isExecuting = false,
                resultSummary = "工具已中止等待，结果未确认。请先核对。")
            block is ConversationBlock.Text && block.isStreaming ->
                if (restoring) restoreInterruptedReview(block) else block.copy(isStreaming = false)
            else -> block
        }
    }
}

/**
 * Process-scoped multi-task execution engine decoupled from Activity/ViewModel lifecycles.
 *
 * Each session owns an isolated [AgentGateway] slot, execution job, epoch counter, and pending
 * approval continuation. Switching sessions or destroying a ViewModel never cancels active tasks.
 */
class AgentRuntime(
    private val sessionStore: SessionStore?,
    private val gatewayFactory: () -> AgentGateway,
    private val displayPreferences: () -> AgentDisplayPreferences = { AgentDisplayPreferences() },
    private val updatePreferences: ((AgentPreferences) -> Unit) -> Unit = {},
    private val rememberKeyProvider: (RiskAssessment?) -> String? = { null },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val approvalWaitTimeoutMs: Long = DEFAULT_APPROVAL_TIMEOUT_MS,
    private val approvalCollapseMs: Long = DEFAULT_APPROVAL_COLLAPSE_MS,
    private val initialSessionPrompt: String = DEFAULT_WELCOME_PROMPT,
    private val maxConcurrentTasks: () -> Int = { AgentPreferences.MAX_MAX_CONCURRENT_TASKS },
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val onTaskAccepted: () -> Unit = {},
    // Only the constructor adapter for legacy callbacks enables this. Neither process owner
    // accepts approvals without a live task through the standard protocol.
    private val legacySingleGateway: Boolean = false,
    private val taskWorkspaces: TaskWorkspaceStore? = null,
    private val approvalClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : RuntimeController {
    private class Approval(val request: RuntimePendingApproval, val expiresAtMs: Long?) {
        val result = CompletableDeferred<ApprovalChoice>()
        var collapseJob: Job? = null
    }

    private class TaskSlot(val sessionId: String, val gateway: AgentGateway) {
        var approval: Approval? = null
        var review: OwnerReviewProgress? = null
        var ownerPreviewLease: TaskWorkspaceLease? = null
        var compaction: Deferred<Boolean>? = null
        var executionJob: Job? = null
        var executionEpoch: Long = 0L
        var cancelledEpoch: Long = -1L
    }

    // All slot transitions and state writes hold the owner monitor. Disk operations take
    // persistenceLock first and never take it while already holding the owner monitor.
    private val persistenceLock = Any()
    private val slots = mutableMapOf<String, TaskSlot>()
    private var terminalOrder = 0L
    private val _state: MutableStateFlow<AgentRuntimeSnapshot>
    override val state: StateFlow<AgentRuntimeSnapshot>

    private var persistJob: Job? = null
    private var recoveringCatalog = false
    // Set during owner initialization; only the owner monitor mutates these thereafter.
    private val recoveryClean = mutableMapOf<String, ChatSession>()
    private val explicitlyDeleted = mutableSetOf<String>()
    private var selectionEpoch = 0L
    @Volatile private var closed = false

    init {
        val initial = buildInitialSession()
        _state = MutableStateFlow(
            AgentRuntimeSnapshot(
                sessions = listOf(initial),
                activeSessionId = initial.id,
                tasks = emptyMap()
            )
        )
        state = _state.asStateFlow()
        restoreSessions(nowMs())
        persistSessions()
        // Only the elected runtime owner reaps; live jobs also hold cross-process lease locks.
        taskWorkspaces?.let { store ->
            scope.launch(ioDispatcher) { runCatching { store.reapOrphans() } }
        }
    }

    private fun buildInitialSession(id: String = "session_default", title: String = "当前对话"): ChatSession =
        ChatSession(
            id = id,
            title = title,
            createdAt = nowMs(),
            conversationBlocks = listOf(
                ConversationBlock.Text(
                    id = "init_0",
                    content = initialSessionPrompt,
                    isUser = false
                )
            )
        )

    private fun buildNewSession(title: String): ChatSession = ChatSession(
        title = title,
        createdAt = nowMs(),
        conversationBlocks = listOf(
            ConversationBlock.Text(
                id = UUID.randomUUID().toString(),
                content = initialSessionPrompt,
                isUser = false
            )
        )
    )

    private fun slotFor(sessionId: String): TaskSlot =
        slots.getOrPut(sessionId) { TaskSlot(sessionId, gatewayFactory()) }

    private fun isLive(slot: TaskSlot, epoch: Long): Boolean =
        !closed && slots[slot.sessionId] === slot && epoch == slot.executionEpoch &&
            epoch != slot.cancelledEpoch && _state.value.tasks[slot.sessionId]?.isExecuting == true

    private fun restoreSessions(currentTimeMs: Long) {
        val store = sessionStore ?: return
        val snapshot = store.load()
        if (store.lastLoadNeedsRecovery) {
            recoveringCatalog = true
            val head = runCatching { store.recoveryHead() }.getOrNull()
            val recovered = head?.activeSessionId?.let { id ->
                runCatching { store.loadRecovered(id) }.getOrNull()
            }?.let(::interruptRestored)
            // Do not make a blank default session impersonate an original missing shard.
            val selected = recovered ?: buildNewSession("当前对话")
            _state.value = _state.value.copy(sessions = listOf(selected), activeSessionId = selected.id,
                tasks = mapOf(selected.id to defaultTaskState(selected)),
                historyRecoveryActive = true, historyReadOnly = head?.inlineOnly != false,
                sessionSaveFailed = head == null,
                storedImagesLimited = selected.history.any { it.imageCount > it.imageDataUrls.size })
            recoveryClean[selected.id] = selected
            return
        }
        if (snapshot == null) return
        val restored = snapshot.sessions.map(::interruptRestored)
        val active = restored.firstOrNull { it.id == snapshot.activeSessionId }
            ?: restored.firstOrNull()
            ?: return
        val retentionDays = displayPreferences().sessionRetentionDays
        val retained = restored.filter { session ->
            session.id == active.id || shouldKeep(session.createdAt, currentTimeMs, retentionDays)
        }
        val finalSessions = if (retained.size < snapshot.sessions.size) {
            if (store.save(retained, active.id).isSuccess) retained else restored
        } else {
            restored
        }
        _state.update { state ->
            state.copy(
                sessions = finalSessions,
                activeSessionId = active.id,
                storedImagesLimited = snapshot.imagesLimited,
                tasks = mapOf(
                    active.id to TaskRuntimeState(
                        sessionId = active.id,
                        agentState = AgentExecutionState(
                            prompt = "就绪",
                            conversationBlocks = active.conversationBlocks,
                            completedToolResults = active.toolResults(),
                            isFinished = true
                        )
                    )
                )
            )
        }
    }

    private fun interruptRestored(session: ChatSession): ChatSession =
        if (session.taskStatus == TaskStatus.RUNNING || session.taskStatus == TaskStatus.WAITING_APPROVAL) {
            session.copy(taskStatus = TaskStatus.INTERRUPTED,
                conversationBlocks = session.conversationBlocks.freezeStreamingBlocks(restoring = true))
        } else session

    private fun persistSessions() {
        val store = sessionStore ?: return
        persistJob = scope.launch {
            _state
                .map { it.sessions to it.activeSessionId }
                .distinctUntilChanged()
                .collectLatest {
                    delay(SESSION_SAVE_DEBOUNCE_MS)
                    if (!withContext(ioDispatcher) { persistLatest(store, reportFailure = false) }) {
                        delay(SESSION_SAVE_RETRY_MS)
                        withContext(ioDispatcher) { persistLatest(store) }
                    }
                }
        }
    }

    private fun persistLatest(
        store: SessionStore, final: Boolean = false, reportFailure: Boolean = true
    ): Boolean =
        synchronized(persistenceLock) {
            if (closed && !final) return@synchronized true
            // Capture after taking the storage lock, not when scheduling the write.
            val (snapshot, deleted, dirty) = synchronized(this) {
                val current = _state.value
                Triple(current, explicitlyDeleted.toSet(),
                    if (recoveringCatalog) current.sessions.filter { recoveryClean[it.id] !== it } else emptyList())
            }
            if (snapshot.historyReadOnly) return@synchronized true
            // Opening or evicting an unchanged room is read-only. Do not rewrite the
            // original index/backup just because a history preview was opened.
            if (recoveringCatalog && deleted.isEmpty() && dirty.isEmpty()) return@synchronized true
            val result = if (recoveringCatalog) {
                store.saveRecovered(dirty, snapshot.activeSessionId, deleted)
            } else store.save(snapshot.sessions, snapshot.activeSessionId)
            val saved = result.isSuccess
            if (saved || reportFailure) synchronized(this) {
                if (saved) {
                    explicitlyDeleted.removeAll(deleted)
                    if (recoveringCatalog) dirty.forEach { savedSession ->
                        if (_state.value.sessions.any { it.id == savedSession.id }) {
                            recoveryClean[savedSession.id] = savedSession
                        }
                    }
                }
                markSessionSaveFailed(!saved, imagesLimited = if (saved) store.lastSaveImagesLimited else null,
                    issue = sessionSaveIssue(result.exceptionOrNull()))
            }
            saved
        }

    private fun markSessionSaveFailed(failed: Boolean, imagesLimited: Boolean? = null,
        issue: SessionSaveIssue? = null) {
        _state.update { state ->
            val limited = imagesLimited ?: state.storedImagesLimited
            if (state.sessionSaveFailed == failed && state.storedImagesLimited == limited && state.saveIssue == issue) state
            else state.copy(sessionSaveFailed = failed, storedImagesLimited = limited, saveIssue = issue)
        }
    }

    // 不同会话各有一把锁。检查全局名额与发布 RUNNING 必须在同一临界区完成。
    override fun startTask(sessionId: String, prompt: String, imageDataUrls: List<String>): Boolean =
        startTaskInternal(sessionId, prompt, imageDataUrls, null)

    /** Native owner opt-in only: not part of RuntimeController, snapshots, Binder or LAN settings. */
    internal fun startTaskWithModels(
        sessionId: String, prompt: String, optIn: TaskModelOptIn, imageDataUrls: List<String> = emptyList()
    ): Boolean {
        // Only typed, native approvals may carry an opt-in. They cannot start the legacy
        // listener or launch an external process, even if a CLI archive has been installed.
        if (optIn.loopback) return false
        return startTaskInternal(sessionId, prompt, imageDataUrls, optIn)
    }

    private fun startTaskInternal(
        sessionId: String, prompt: String, imageDataUrls: List<String>, optIn: TaskModelOptIn?
    ): Boolean {
        synchronized(this) {
            if (closed || scope.coroutineContext[Job]?.isActive == false) return false
            val current = _state.value
            val session = current.sessions.firstOrNull { it.id == sessionId } ?: return false
            if (current.historyReadOnly || current.isTaskLive(sessionId) || current.runningTaskCount >= maxConcurrentTasks()) return false

            val slot = slotFor(sessionId)
            if (slot.compaction != null) return false
            if (optIn != null && !optIn.tryClaimForStart()) return false
            val previousJob = slot.executionJob
            val epoch = ++slot.executionEpoch
            slot.review = optIn?.reviewProgress
            val updatedTitle = if (session.title == "新对话" || session.title == "当前对话") prompt.take(12)
                else session.title
            val baseTask = current.tasks[sessionId] ?: defaultTaskState(session)
            val execution = scope.launch(start = CoroutineStart.LAZY) {
                var workspace: TaskWorkspaceLease? = null
                var workspaceOpening = false
                try {
                    previousJob?.cancelAndJoin()
                    val confirmation: suspend (String, String, RiskAssessment) -> Boolean =
                        { toolName, _, risk -> awaitApprovalDecision(slot, epoch, toolName, risk) }
                    synchronized(this@AgentRuntime) {
                        if (!isLive(slot, epoch)) return@launch
                        slot.gateway.onRequireConfirmation = confirmation
                        slot.gateway.onReasoningEffortIgnored = {
                            synchronized(this@AgentRuntime) {
                                if (isLive(slot, epoch)) updateTask(sessionId) {
                                    it.copy(reasoningIgnoredSeq = it.reasoningIgnoredSeq + 1L)
                                }
                            }
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    slot.gateway.loadSession(session.history)
                    currentCoroutineContext().ensureActive()
                    suspend fun send() = slot.gateway.send(prompt, session.conversationBlocks, imageDataUrls) {
                        onAgentStateUpdate(slot, epoch, updatedTitle, it)
                    }
                    if (optIn == null) {
                        send()
                    } else {
                        // Assign inside the IO context so cancellation while resuming cannot
                        // drop an already acquired lease. The finally block always owns it.
                        taskWorkspaces?.let { store ->
                            workspaceOpening = true
                            withContext(ioDispatcher) { workspace = store.acquire() }
                            workspaceOpening = false
                        }
                        currentCoroutineContext().ensureActive()
                        val lease = workspace
                        if (lease == null) withContext(optIn) { send() }
                        else withContext(optIn + TaskWorkspaceContext(lease)) { send() }
                    }
                    failUnfinished(slot, epoch, prompt, updatedTitle, "执行已结束，但没有收到最终状态")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    val workspaceFailure = workspaceOpening && e is IOException
                    val message = if (workspaceFailure) WorkspaceUnavailableMessage
                        else e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                    val report = if (workspaceFailure) optIn?.reviewProgress?.workspaceUnavailable() else null
                    failUnfinished(slot, epoch, prompt, updatedTitle, message, report)
                } finally {
                    workspace?.let { lease ->
                        synchronized(this@AgentRuntime) {
                            if (slot.ownerPreviewLease === lease) slot.ownerPreviewLease = null
                        }
                        withContext(NonCancellable + ioDispatcher) {
                            // A deletion failure leaves a marked orphan for the next owner.
                            runCatching { lease.close() }
                        }
                    }
                }
            }
            slot.executionJob = execution
            _state.value = current.withSession(sessionId) {
                it.copy(taskStatus = TaskStatus.RUNNING, title = updatedTitle)
            }.withTask(sessionId, baseTask.copy(
                agentState = AgentExecutionState(prompt, conversationBlocks = session.conversationBlocks, isThinking = true),
                isExecuting = true, isThinkingActive = true, isTaskCompleted = false,
                pendingApproval = null, isApprovalCollapsing = false, approvalDetailsUnavailable = false
            ))
            execution.invokeOnCompletion { cause ->
                synchronized(this@AgentRuntime) {
                    if (slots[sessionId] === slot && slot.executionJob === execution) {
                        if (cause != null && isLive(slot, epoch)) cancelTask(sessionId)
                        if (slot.executionJob === execution) {
                            slot.executionJob = null
                            slot.review = null
                        }
                    }
                }
            }
            execution.start()
        }
        onTaskAccepted()
        return true
    }

    /** Native-owner entry point, never on RuntimeController, Binder, or model tools. */
    internal suspend fun captureOwnerArtifact(sessionId: String, name: String): OwnerTaskArtifact? =
        withContext(ioDispatcher) {
            val lease = synchronized(this@AgentRuntime) {
                if (closed || !_state.value.isTaskLive(sessionId)) null else slots[sessionId]?.ownerPreviewLease
            } ?: return@withContext null
            val captured = OwnerTaskArtifact.capture(lease, name)
            // Revocation/deletion may race a successful verified read.
            synchronized(this@AgentRuntime) {
                if (closed || !_state.value.isTaskLive(sessionId) || slots[sessionId]?.ownerPreviewLease !== lease) {
                    captured.close()
                    null
                } else captured
            }
        }

    @Synchronized
    internal fun canRetainOwnerArtifact(sessionId: String): Boolean =
        !closed && _state.value.activeSessionId == sessionId && _state.value.isTaskLive(sessionId) &&
            slots[sessionId]?.ownerPreviewLease != null

    /** The publish callback and revocation share the runtime monitor. No blocking
     * scan, content write, or fsync runs under that monitor. */
    internal suspend fun retainOwnerArtifact(sessionId: String, name: String, archive: OwnerArtifactArchive):
        OwnerArtifactArchive.Item? = withContext(ioDispatcher) {
        val caller = coroutineContext
        val lease = synchronized(this@AgentRuntime) {
            if (canRetainOwnerArtifact(sessionId)) slots[sessionId]?.ownerPreviewLease else null
        } ?: return@withContext null
        OwnerTaskArtifact.capture(lease, name).use { artifact ->
            artifact.retainIn(archive) { publish ->
                caller.ensureActive()
                synchronized(this@AgentRuntime) {
                    if (!canRetainOwnerArtifact(sessionId) || slots[sessionId]?.ownerPreviewLease !== lease)
                        false
                    else { publish(); true }
                }
            }
        }
    }

    @Synchronized
    private fun failUnfinished(
        slot: TaskSlot, epoch: Long, prompt: String, title: String, message: String,
        reviewReport: ConversationBlock.Text? = null,
    ) {
        if (!isLive(slot, epoch)) return
        val blocks = _state.value.tasks.getValue(slot.sessionId).agentState.conversationBlocks
        onAgentStateUpdate(slot, epoch, title, AgentExecutionState(
            prompt = prompt, conversationBlocks = reviewReport?.let(blocks::withReviewReport) ?: blocks,
            isFinished = true, errorMessage = message
        ))
    }

    @Synchronized
    private fun onAgentStateUpdate(
        slot: TaskSlot,
        epoch: Long,
        updatedTitle: String,
        newState: AgentExecutionState
    ) {
        if (!isLive(slot, epoch)) return
        val id = slot.sessionId
        val current = _state.value
        val task = current.tasks.getValue(id)
        val blocks = if (newState.isFinished) newState.conversationBlocks.freezeStreamingBlocks()
            else newState.conversationBlocks
        val previousLast = task.agentState.conversationBlocks.lastOrNull()
        val last = blocks.lastOrNull()
        val sameStream = (last is ConversationBlock.Thought && last.isStreaming &&
            previousLast is ConversationBlock.Thought && previousLast.isStreaming && last.id == previousLast.id) ||
            (last is ConversationBlock.Text && last.isStreaming &&
                previousLast is ConversationBlock.Text && previousLast.isStreaming && last.id == previousLast.id)
        val history = if (sameStream && !newState.isFinished) null else slot.gateway.snapshotHistory()
        val status = when {
            newState.isFinished && newState.errorMessage.isNullOrBlank() -> TaskStatus.COMPLETED
            newState.isFinished -> TaskStatus.FAILED
            task.pendingApproval != null -> TaskStatus.WAITING_APPROVAL
            else -> TaskStatus.RUNNING
        }
        // Detach before publishing so neither a late answer nor an inline observer can claim it.
        val expired = if (newState.isFinished) slot.approval.also { slot.approval = null } else null
        _state.value = current.withSession(id) { session ->
            session.copy(title = updatedTitle, taskStatus = status, conversationBlocks = blocks,
                history = history ?: session.history)
        }.withTask(id, task.copy(
            agentState = newState.copy(conversationBlocks = blocks),
            isExecuting = !newState.isFinished,
            isThinkingActive = !newState.isFinished && (newState.isExecutingTool ||
                (newState.isThinking && !(last is ConversationBlock.Text && !last.isUser))),
            isTaskCompleted = newState.isFinished || task.isTaskCompleted,
            pendingApproval = if (newState.isFinished) null else task.pendingApproval,
            approvalDetailsUnavailable = !newState.isFinished && task.approvalDetailsUnavailable,
            isApprovalCollapsing = !newState.isFinished && task.isApprovalCollapsing,
            completionSeq = if (newState.isFinished) task.completionSeq + 1L else task.completionSeq,
            terminalOrder = if (newState.isFinished) ++terminalOrder else task.terminalOrder,
            lastTerminalStatus = if (newState.isFinished) status else task.lastTerminalStatus,
            lastTerminalError = if (newState.isFinished) newState.errorMessage?.take(256)?.let {
                if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it
            } else task.lastTerminalError
        ))
        expired?.collapseJob?.cancel()
        expired?.result?.complete(ApprovalChoice.DENY)
    }

    /** Settings task detail is bound to a particular visible execution. */
    @Synchronized
    internal fun stopFromLocalDetails(sessionId: String, terminalOrder: Long): Boolean {
        val snapshot = _state.value
        if (snapshot.activeSessionId != sessionId) return false
        val target = snapshot.tasks[sessionId] ?: return false
        if (!target.isExecuting || target.terminalOrder != terminalOrder) return false
        stopTask(sessionId)
        return true
    }

    @Synchronized
    override fun stopTask(sessionId: String) {
        val slot = slots[sessionId]
        val work = slot?.compaction
        if (slot != null && work != null) {
            // Keep the slot reserved until cancellation actually unwinds.
            slot.gateway.stop()
            work.cancel()
            return
        }
        cancelTask(sessionId)
    }

    @Synchronized
    internal fun hasPendingWork(): Boolean =
        _state.value.hasActiveTasks || slots.values.any { it.compaction != null }

    @Synchronized
    private fun cancelTask(
        sessionId: String, visibleBlocks: List<ConversationBlock>? = null
    ) {
        val current = _state.value
        if (!current.isTaskLive(sessionId)) return
        val task = current.tasks.getValue(sessionId)
        val slot = slots[sessionId]
        val approval = slot?.approval
        val job = slot?.executionJob
        if (slot != null) {
            slot.cancelledEpoch = slot.executionEpoch
            slot.approval = null
            slot.gateway.stop()
        }
        val base = visibleBlocks ?: task.agentState.conversationBlocks
        val frozen = (slot?.review?.let { base.withReviewReport(it.cancelled()) } ?: base)
            .freezeStreamingBlocks()
        _state.value = current.withSession(sessionId) {
            it.copy(taskStatus = TaskStatus.CANCELLED, conversationBlocks = frozen)
        }.withTask(sessionId, task.copy(
            agentState = task.agentState.copy(conversationBlocks = frozen, isThinking = false,
                isExecutingTool = false, isFinished = true),
            isExecuting = false, isThinkingActive = false, isTaskCompleted = false,
            pendingApproval = null, isApprovalCollapsing = false, approvalDetailsUnavailable = false,
            terminalOrder = ++terminalOrder, lastTerminalStatus = TaskStatus.CANCELLED, lastTerminalError = null,
        ))
        job?.cancel()
        approval?.collapseJob?.cancel()
        approval?.result?.complete(ApprovalChoice.DENY)
    }

    internal suspend fun legacyApproval(
        toolName: String, risk: RiskAssessment, published: () -> Unit
    ): Boolean {
        if (!legacySingleGateway) return false
        val (slot, epoch) = synchronized(this) {
            if (closed) return false
            val slot = slotFor(_state.value.activeSessionId)
            slot to slot.executionEpoch
        }
        return awaitApprovalDecision(slot, epoch, toolName, risk, true, published)
    }

    internal fun cancelLegacySession(
        sessionId: String, alwaysStop: Boolean, visibleBlocks: List<ConversationBlock>? = null
    ): Boolean = synchronized(this) {
        check(legacySingleGateway)
        if (_state.value.isTaskLive(sessionId)) {
            cancelTask(sessionId, visibleBlocks = visibleBlocks)
            true
        } else {
            if (alwaysStop) slotFor(sessionId).gateway.stop()
            false
        }
    }

    private fun validApprovalOwner(slot: TaskSlot, epoch: Long, standalone: Boolean): Boolean =
        if (!standalone) isLive(slot, epoch)
        else legacySingleGateway && !closed && slots[slot.sessionId] === slot &&
            slot.sessionId == _state.value.activeSessionId && epoch == slot.executionEpoch &&
            epoch != slot.cancelledEpoch

    private suspend fun awaitApprovalDecision(
        slot: TaskSlot, epoch: Long, toolName: String, risk: RiskAssessment,
        standalone: Boolean = false, published: () -> Unit = {}
    ): Boolean {
        val id = slot.sessionId
        val approval = synchronized(this) {
            if (!validApprovalOwner(slot, epoch, standalone)) return false
            val previous = slot.approval
            if (previous != null && !legacySingleGateway) return false
            val next = Approval(RuntimePendingApproval(taskId = id, toolName = toolName, risk = risk),
                approvalWaitTimeoutMs.takeIf { it > 0L }?.let { approvalClockMs() + it })
            slot.approval = next
            val current = _state.value
            val task = current.tasks[id] ?: defaultTaskState(current.activeSession)
            _state.value = current.withSession(id) { it.copy(taskStatus = TaskStatus.WAITING_APPROVAL) }
                .withTask(id, task.copy(
                    pendingApproval = next.request, isApprovalCollapsing = false,
                    approvalDetailsUnavailable = !approvalContentDisplayable(next.request)
                ))
            previous?.collapseJob?.cancel()
            previous?.result?.complete(ApprovalChoice.DENY)
            next
        }
        published()
        val decision = try {
            if (approvalWaitTimeoutMs <= 0L) approval.result.await()
            else withTimeoutOrNull(approvalWaitTimeoutMs) { approval.result.await() }
        } catch (cancelled: CancellationException) {
            synchronized(this) { clearApproval(slot, approval) }
            throw cancelled
        }
        synchronized(this) {
            val stillCurrent = slot.approval === approval
            val expired = approvalExpired(approval)
            clearApproval(slot, approval, timedOut = decision == null || expired)
            if (!stillCurrent || !validApprovalOwner(slot, epoch, standalone) || expired) return false
            if (decision == ApprovalChoice.ALLOW_AND_REMEMBER) {
                rememberKeyProvider(risk)?.let { key -> updatePreferences { it.rememberShellCommand(key) } }
            }
            return decision != null && decision != ApprovalChoice.DENY
        }
    }

    private fun clearApproval(slot: TaskSlot, approval: Approval, timedOut: Boolean = false) {
        if (slots[slot.sessionId] !== slot || slot.approval !== approval) return
        slot.approval = null
        approval.collapseJob?.cancel()
        val id = slot.sessionId
        val current = _state.value
        val task = current.tasks.getValue(id)
        _state.value = current.withSession(id) { it.copy(taskStatus = TaskStatus.RUNNING) }.withTask(id,
            task.copy(pendingApproval = null, isApprovalCollapsing = false, approvalDetailsUnavailable = false,
                approvalTimeoutSeq = task.approvalTimeoutSeq + if (timedOut) 1L else 0L))
    }

    override fun approveTask(sessionId: String, requestId: String): Boolean =
        answer(sessionId, requestId, ApprovalChoice.ALLOW_ONCE)
    override fun approveTaskAndRemember(sessionId: String, requestId: String): Boolean =
        answer(sessionId, requestId, ApprovalChoice.ALLOW_AND_REMEMBER)
    override fun rejectTask(sessionId: String, requestId: String): Boolean =
        answer(sessionId, requestId, ApprovalChoice.DENY)

    // Legacy in-process callers may ask the owner for the latest request. Client actions
    // via RuntimeController must supply the ID they actually displayed.
    internal fun approveTask(sessionId: String) =
        currentApprovalId(sessionId)?.let { approveTask(sessionId, it) } ?: false
    internal fun approveTaskAndRemember(sessionId: String) =
        currentApprovalId(sessionId)?.let { approveTaskAndRemember(sessionId, it) } ?: false
    internal fun rejectTask(sessionId: String) =
        currentApprovalId(sessionId)?.let { rejectTask(sessionId, it) } ?: false

    private fun currentApprovalId(sessionId: String): String? =
        state.value.tasks[sessionId]?.pendingApproval?.requestId

    private fun approvalExpired(approval: Approval): Boolean =
        approval.expiresAtMs?.let { approvalClockMs() >= it } == true

    @Synchronized
    private fun answer(sessionId: String, requestId: String, choice: ApprovalChoice): Boolean {
        val slot = slots[sessionId] ?: return false
        val approval = slot.approval ?: return false
        if (closed || approval.result.isCompleted || approval.request.requestId != requestId ||
            approvalExpired(approval) ||
            (choice != ApprovalChoice.DENY && !approvalContentDisplayable(approval.request)) ||
            (choice == ApprovalChoice.ALLOW_AND_REMEMBER && !approval.request.risk.rememberable) ||
            (choice != ApprovalChoice.DENY && _state.value.tasks[sessionId]?.isApprovalCollapsing == true)) return false
        if (choice == ApprovalChoice.DENY || approvalCollapseMs <= 0L) {
            approval.collapseJob?.cancel()
            approval.result.complete(choice)
        } else {
            val collapse = scope.launch(start = CoroutineStart.LAZY) {
                delay(approvalCollapseMs)
                synchronized(this@AgentRuntime) {
                    if (slots[sessionId] === slot && slot.approval === approval && !closed && !approvalExpired(approval)) {
                        approval.result.complete(choice)
                    }
                }
            }
            approval.collapseJob = collapse
            updateTask(sessionId) { it.copy(isApprovalCollapsing = true) }
            collapse.start()
        }
        return true
    }

    @Synchronized
    override fun switchSession(sessionId: String): Boolean {
        ++selectionEpoch
        if (closed || _state.value.sessions.none { it.id == sessionId }) return false
        _state.update { it.copy(activeSessionId = sessionId) }
        return true
    }

    override suspend fun historyPage(offset: Int): RuntimeHistoryPage? = withContext(ioDispatcher) {
        if (closed || !RuntimeHistoryPaging.validOffset(offset)) return@withContext null
        if (!recoveringCatalog) {
            val snapshot = _state.value
            return@withContext RuntimeHistoryPaging.fromSessions(snapshot.sessions, offset, snapshot.activeSessionId)
        }
        val store = sessionStore ?: return@withContext null
        val page = runCatching { store.recoveryPage(offset, RuntimeHistoryPaging.PAGE_SIZE) }.getOrNull()
            ?: return@withContext null
        val state = _state.value
        val loaded = state.sessions.associateBy { it.id }
        val deleted = synchronized(this@AgentRuntime) { explicitlyDeleted.toSet() }
        val rows = page.entries.filterNot { it.id in deleted }
        RuntimeHistoryPage(
            sessions = rows.map { row ->
                loaded[row.id]?.let(RuntimeHistoryPaging::summary) ?: ChatSession(
                    id = row.id, title = RuntimeHistoryPaging.boundTitle(row.title.ifBlank { row.id.take(24) }),
                    createdAt = row.createdAt,
                    conversationBlocks = emptyList())
            },
            unavailableSessionIds = rows.asSequence()
                .filter { it.id !in loaded && it.availability in setOf(RecoveryAvailability.TOO_LARGE,
                    RecoveryAvailability.DAMAGED) }.map { it.id }.toSet(),
            offset = offset,
            previousOffset = RuntimeHistoryPaging.previous(offset),
            nextOffset = page.nextOffset?.takeIf(RuntimeHistoryPaging::validOffset),
            limited = true,
            generation = sessionCatalogGeneration(sequence {
                yield(page.generation)
                yield(state.activeSessionId)
                for ((id, session) in loaded) {
                    yield(id)
                    yield(RuntimeHistoryPaging.boundTitle(session.title))
                }
                yieldAll(deleted.asSequence().sorted())
            }),
            recoveryStatus = rows.mapNotNull { row ->
                val flag = when (row.availability) {
                    RecoveryAvailability.AVAILABLE -> null
                    RecoveryAvailability.BACKUP -> HistoryRecoveryStatus.BACKUP
                    RecoveryAvailability.TOO_LARGE -> HistoryRecoveryStatus.TOO_LARGE
                    RecoveryAvailability.DAMAGED -> HistoryRecoveryStatus.DAMAGED
                }
                flag?.let { row.id to it }
            }.toMap(),
        )
    }

    private val recoverySearchSlot = Semaphore(1)

    override suspend fun historySearch(query: String, offset: Int): RuntimeHistoryPage? = withContext(ioDispatcher) {
        val text = query.trim()
        if (closed || text.length !in 1..RuntimeHistoryPaging.MAX_QUERY_CHARS ||
            !RuntimeHistoryPaging.validOffset(offset)) return@withContext null
        val snapshot = _state.value
        if (!recoveringCatalog) return@withContext RuntimeHistoryPaging.search(
            snapshot.sessions, text, offset, snapshot.activeSessionId)
        val store = sessionStore ?: return@withContext null
        val after = try {
            recoverySearchSlot.withPermit {
                runInterruptible { store.recoveryTitleSearch(text, offset, RuntimeHistoryPaging.PAGE_SIZE) }
            }
        } catch (_: IOException) { return@withContext null }
        val deleted = synchronized(this@AgentRuntime) { explicitlyDeleted.toSet() }
        val entries = after.entries.filterNot { it.id in deleted }
        RuntimeHistoryPage(
            sessions = entries.map { ChatSession(id = it.id, title = RuntimeHistoryPaging.boundTitle(it.title),
                createdAt = it.createdAt, conversationBlocks = emptyList()) },
            unavailableSessionIds = entries.filter { it.availability == RecoveryAvailability.TOO_LARGE }.map { it.id }.toSet(),
            offset = offset, previousOffset = RuntimeHistoryPaging.previous(offset), nextOffset = after.nextOffset,
            limited = true, generation = after.generation,
            recoveryStatus = entries.mapNotNull {
                when (it.availability) {
                    RecoveryAvailability.BACKUP -> it.id to HistoryRecoveryStatus.BACKUP
                    RecoveryAvailability.TOO_LARGE -> it.id to HistoryRecoveryStatus.TOO_LARGE
                    else -> null
                }
            }.toMap(),
        )
    }

    override suspend fun openHistorySession(sessionId: String): Boolean =
        beginHistorySelection(sessionId)?.invoke() ?: false

    /** Reserve on the authenticated admission path, before starting slow disk work. */
    @Synchronized
    internal fun beginHistorySelection(
        sessionId: String, authorized: () -> Boolean = { true }
    ): (suspend () -> Boolean)? {
        if (closed || sessionId.length !in 1..RuntimeHistoryPaging.MAX_ID_CHARS) return null
        val epoch = ++selectionEpoch
        return { completeHistorySelection(sessionId, epoch, authorized) }
    }

    private suspend fun completeHistorySelection(
        id: String, epoch: Long, authorized: () -> Boolean
    ): Boolean = withContext(ioDispatcher) {
        val context = currentCoroutineContext()
        synchronized(this@AgentRuntime) {
            if (closed || epoch != selectionEpoch || !authorized()) return@withContext false
            if (_state.value.sessions.any { it.id == id }) {
                _state.update { it.copy(activeSessionId = id) }
                return@withContext true
            }
            if (!recoveringCatalog || id in explicitlyDeleted) return@withContext false
        }
        val store = sessionStore ?: return@withContext false
        val retired = mutableListOf<TaskSlot>()
        val selected = synchronized(persistenceLock) {
            val candidate = runCatching { store.loadRecovered(id) }.getOrNull()?.let(::interruptRestored)
                ?: return@synchronized false
            context.ensureActive()
            // Flush dirty survivors before evicting, but a read-only recovery
            // source can still browse clean rooms without consuming the window.
            persistLatest(store, reportFailure = false)
            context.ensureActive()
            synchronized(this@AgentRuntime) owner@{
                if (closed || epoch != selectionEpoch || id in explicitlyDeleted || !authorized()) return@owner false
                val current = _state.value
                val alreadyLoaded = current.sessions.firstOrNull { it.id == id }
                if (alreadyLoaded != null) {
                    _state.value = current.copy(activeSessionId = id)
                    return@owner true
                }
                // An in-flight execution/compaction or changed (not yet persisted) task
                // cannot be evicted. If storage fails, keep the loaded data and refuse
                // further selections when the bounded memory window is full.
                val evict = current.sessions.asSequence().filter {
                    recoveryClean[it.id] === it && !current.isTaskLive(it.id) &&
                        slots[it.id]?.compaction == null && slots[it.id]?.executionJob == null
                }.map { it.id }.toSet()
                val remaining = current.sessions.filterNot { it.id in evict }
                if (remaining.size >= MAX_RECOVERY_RESIDENT_SESSIONS) return@owner false
                evict.forEach { recoveryClean.remove(it) }
                evict.mapNotNullTo(retired) { slots.remove(it) }
                recoveryClean[candidate.id] = candidate
                _state.value = current.copy(
                    sessions = listOf(candidate) + remaining,
                    activeSessionId = candidate.id,
                    tasks = (current.tasks - evict) + (candidate.id to defaultTaskState(candidate)),
                )
                true
            }
        }
        retired.forEach(::retire)
        selected
    }

    @Synchronized
    override fun createSession(title: String): ChatSession {
        check(!closed) { "Runtime has shut down" }
        check(!_state.value.historyReadOnly || _state.value.sessionSaveFailed) { "Recovered history is read-only" }
        check(!recoveringCatalog || _state.value.sessions.size < MAX_RECOVERY_RESIDENT_SESSIONS) {
            "恢复会话暂存已满，未改动原始历史"
        }
        ++selectionEpoch
        val created = buildNewSession(title)
        _state.update { current ->
            current.copy(
                sessions = listOf(created) + current.sessions,
                tasks = current.tasks + (created.id to defaultTaskState(
                    created, prompt = if (legacySingleGateway) "新对话就绪" else "就绪"
                ))
            )
        }
        return created
    }

    override fun deleteSession(sessionId: String) {
        val removed = synchronized(this) {
            if (closed || _state.value.historyReadOnly || _state.value.sessions.none { it.id == sessionId }) return
            ++selectionEpoch
            if (recoveringCatalog) {
                explicitlyDeleted += sessionId
                recoveryClean.remove(sessionId)
            }
            cancelTask(sessionId)
            val slot = slots.remove(sessionId)
            _state.update { current ->
                val remaining = current.sessions.filterNot { it.id == sessionId }
                if (remaining.isEmpty()) {
                    val replacement = buildNewSession("新对话")
                    current.copy(
                        sessions = listOf(replacement),
                        activeSessionId = replacement.id,
                        tasks = mapOf(replacement.id to defaultTaskState(replacement))
                    )
                } else {
                    current.copy(
                        sessions = remaining,
                        activeSessionId = if (current.activeSessionId == sessionId) remaining.first().id
                            else current.activeSessionId,
                        tasks = current.tasks - sessionId
                    )
                }
            }
            slot
        }
        removed?.let(::retire)
    }

    override suspend fun compactSession(sessionId: String): Boolean =
        awaitCompaction(beginCompaction(sessionId))

    @Synchronized
    internal fun beginCompaction(sessionId: String): Deferred<Boolean>? {
        val current = _state.value
        if (closed || current.historyReadOnly || current.isTaskLive(sessionId)) return null
        val session = current.sessions.firstOrNull { it.id == sessionId } ?: return null
        val slot = slotFor(sessionId)
        if (slot.compaction != null || slots.values.count { it.compaction != null } >= maxConcurrentTasks()) return null
        val previous = slot.executionJob
        val deferred = scope.async(start = CoroutineStart.LAZY) {
            previous?.join()
            currentCoroutineContext().ensureActive()
            slot.gateway.loadSession(session.history)
            if (!slot.gateway.compactNow()) return@async false
            val nextHistory = slot.gateway.snapshotHistory()
            val context = currentCoroutineContext()
            synchronized(this@AgentRuntime) commit@{
                context.ensureActive()
                if (closed || slots[sessionId] !== slot) return@commit false
                _state.update { state -> state.withSession(sessionId) { it.copy(history = nextHistory) } }
                true
            }
        }
        slot.compaction = deferred
        deferred.invokeOnCompletion {
            synchronized(this) { if (slot.compaction === deferred) slot.compaction = null }
        }
        return deferred
    }

    internal suspend fun awaitCompaction(work: Deferred<Boolean>?): Boolean {
        work ?: return false
        return try {
            work.await()
        } catch (cancelled: CancellationException) {
            // A cancelled waiter may stop this specific operation, never a later task.
            synchronized(this) {
                val slot = slots.values.firstOrNull { it.compaction === work }
                if (slot != null && work.isActive) slot.gateway.stop()
                work.cancel()
            }
            currentCoroutineContext().ensureActive()
            false
        }
    }

    suspend fun pruneExpiredSessionsAsync() = pruneExpiredSessionsAsync(nowMs())

    override suspend fun pruneExpiredSessionsAsync(currentTimeMs: Long) {
        val store = sessionStore ?: return
        if (recoveringCatalog || displayPreferences().sessionRetentionDays <= 0) return
        withContext(ioDispatcher) {
            val removed = synchronized(persistenceLock) {
                synchronized(this@AgentRuntime) owner@{
                    val retentionDays = displayPreferences().sessionRetentionDays
                    if (closed || retentionDays <= 0) return@owner emptyList()
                    val current = _state.value
                    val expired = current.sessions.filter { session ->
                        session.id != current.activeSessionId && !current.isTaskLive(session.id) &&
                            slots[session.id]?.compaction == null &&
                            !shouldKeep(session.createdAt, currentTimeMs, retentionDays)
                    }.mapTo(HashSet()) { it.id }
                    if (expired.isEmpty()) return@owner emptyList()
                    val retained = current.sessions.filterNot { it.id in expired }
                    // Serialize the durable deletion with starts and selection changes; only
                    // remove task state and resources after the new index was committed.
                    val saved = store.save(retained, current.activeSessionId)
                    if (saved.isFailure) {
                        markSessionSaveFailed(true, issue = sessionSaveIssue(saved.exceptionOrNull()))
                        return@owner emptyList()
                    }
                    val retired = expired.mapNotNull { slots.remove(it) }
                    _state.value = current.copy(sessions = retained, tasks = current.tasks - expired,
                        sessionSaveFailed = false, storedImagesLimited = store.lastSaveImagesLimited, saveIssue = null)
                    retired
                }
            }
            removed.forEach(::retire)
        }
    }

    private fun retire(slot: TaskSlot) {
        slot.compaction?.let {
            it.cancel()
            slot.gateway.stop()
        }
        slot.executionJob?.cancel()
        slot.approval?.collapseJob?.cancel()
        slot.approval?.result?.complete(ApprovalChoice.DENY)
        slot.gateway.closeSession()
    }

    override fun displayPreferencesSnapshot(): AgentDisplayPreferences = displayPreferences()
    override fun updatePreferencesBlock(update: (AgentPreferences) -> Unit) = updatePreferences(update)

    @Synchronized
    internal fun registeredTools(sessionId: String) =
        if (!closed && _state.value.sessions.any { it.id == sessionId }) slotFor(sessionId).gateway.registeredTools()
        else emptyList()

    override fun registeredTools() = registeredTools(state.value.activeSessionId)

    @Synchronized
    override fun clearLongTermMemory() {
        if (!closed) slotFor(_state.value.activeSessionId).gateway.clearLongTermMemory()
    }

    @Synchronized
    override fun memoryFactCount(): Int =
        if (closed) 0 else slotFor(_state.value.activeSessionId).gateway.memoryFactCount()

    /** Graceful owner shutdown. Call from a worker, not from an Activity teardown. */
    fun shutdown() {
        val retired = synchronized(this) {
            if (closed) return
            closed = true
            persistJob?.cancel()
            slots.keys.toList().forEach { cancelTask(it) }
            slots.values.toList().also { slots.clear() }
        }
        try {
            retired.forEach(::retire)
        } finally {
            sessionStore?.let { persistLatest(it, final = true) }
        }
    }

    private fun AgentRuntimeSnapshot.isTaskLive(sessionId: String): Boolean {
        val task = tasks[sessionId] ?: return false
        return task.isExecuting || task.pendingApproval != null
    }

    private fun defaultTaskState(session: ChatSession, prompt: String = "就绪"): TaskRuntimeState = TaskRuntimeState(
        sessionId = session.id,
        agentState = AgentExecutionState(
            prompt = prompt,
            conversationBlocks = session.conversationBlocks,
            completedToolResults = session.toolResults(),
            isFinished = true
        )
    )

    private fun updateTask(sessionId: String, transform: (TaskRuntimeState) -> TaskRuntimeState) {
        _state.update { current ->
            val session = current.sessions.firstOrNull { it.id == sessionId } ?: return@update current
            val prev = current.tasks[sessionId] ?: defaultTaskState(session)
            current.withTask(sessionId, transform(prev))
        }
    }

    private fun AgentRuntimeSnapshot.withSession(
        sessionId: String,
        transform: (ChatSession) -> ChatSession
    ): AgentRuntimeSnapshot {
        val index = sessions.indexOfFirst { it.id == sessionId }
        if (index < 0) return this
        val previous = sessions[index]
        val next = transform(previous)
        if (next == previous) return this
        return copy(sessions = sessions.toMutableList().also { it[index] = next })
    }

    private fun AgentRuntimeSnapshot.withTask(
        sessionId: String,
        task: TaskRuntimeState
    ): AgentRuntimeSnapshot = copy(tasks = tasks + (sessionId to task))

    companion object {
        private const val WorkspaceUnavailableMessage =
            "无法分配本任务的私有工作区。请检查可用存储空间后重新确认。"
        private const val MAX_RECOVERY_RESIDENT_SESSIONS = 8
        const val DEFAULT_APPROVAL_TIMEOUT_MS = 90_000L
        const val DEFAULT_APPROVAL_COLLAPSE_MS = 150L
        const val DEFAULT_WELCOME_PROMPT = "主人，今天有什么需要解决的技术或生活问题？"
        const val SESSION_SAVE_DEBOUNCE_MS = 800L
        const val SESSION_SAVE_RETRY_MS = 1200L
    }
}

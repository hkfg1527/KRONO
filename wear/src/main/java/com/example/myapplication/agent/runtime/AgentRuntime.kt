package com.example.myapplication.agent.runtime

import android.util.Log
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
import com.example.myapplication.agent.ToolInvocationJournal
import com.example.myapplication.agent.profile.ProfileAdmissionMode
import com.example.myapplication.agent.profile.ProfileSnapshot
import com.example.myapplication.agent.profile.ExecutionProfileContext
import com.example.myapplication.agent.hasCompleteUnicode
import com.example.myapplication.agent.broker.TaskModelOptIn
import com.example.myapplication.agent.broker.OwnerReviewProgress
import com.example.myapplication.agent.broker.restoreInterruptedReview
import com.example.myapplication.agent.broker.withReviewReport
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.agent.session.SessionStore
import com.example.myapplication.agent.session.SessionProjectionMarker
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
private const val CHECKPOINT_LOG_TAG = "AgentRuntime"

/** Formats the single shared foreground notification status line without duplicating bars. */
object RuntimeNotificationText {
    fun title(
        runningCount: Int,
        waitingCount: Int,
        showTaskCounts: Boolean = true,
        consoleRequested: Boolean = true,
    ): String = when {
        showTaskCounts && (runningCount > 0 || waitingCount > 0) -> "KRONO 任务执行中"
        consoleRequested -> "网页控制台运行中"
        else -> "KRONO 后台任务运行中"
    }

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
    private val ownerEpoch: Long = System.nanoTime().coerceAtLeast(0L),
    private val onTaskAccepted: () -> Unit = {},
    // Only the constructor adapter for legacy callbacks enables this. Neither process owner
    // accepts approvals without a live task through the standard protocol.
    private val legacySingleGateway: Boolean = false,
    private val taskWorkspaces: TaskWorkspaceStore? = null,
    private val approvalClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val checkpointStore: TaskCheckpointStore? = null,
    private val unconfirmedToolMessage: String = "工具结果未确认，请先核对，避免重复执行。",
    /**
     * Recovery-only seam for durable tool evidence. The default keeps the
     * reconciler fail-closed; tests and the eventual journal adapter can inject
     * the same pure contract without changing task ownership or replay rules.
     */
    private val recoveryReconciler: (ReceiptCheckpointReconciliationInput) -> ReceiptCheckpointReconciliation =
        ReceiptCheckpointReconciler::reconcile,
    /** Durable tool journal used only for recovery evidence; never authorizes a replay. */
    private val toolInvocationJournal: ToolInvocationJournal? = null,
    /** Captures one immutable profile/resource admission snapshot for each newly accepted run. */
    private val profileSnapshotProvider: (() -> ProfileSnapshot)? = null,
    /** Optional bounded body store for multi-invocation recovery manifests. */
    private val unresolvedInvocationManifestStore: UnresolvedInvocationManifestStore? = null,
) : RuntimeController {
    private class Approval(val request: RuntimePendingApproval, val expiresAtMs: Long?) {
        val result = CompletableDeferred<ApprovalChoice>()
        var collapseJob: Job? = null
    }

    private class TaskSlot(val sessionId: String, val gateway: AgentGateway) {
        var runIdentity: AgentRunIdentity? = null
        /** Immutable policy captured at task admission; never refreshed during the run. */
        var profileSnapshot: ProfileSnapshot? = null
        /** Dispatcher-owned invocations that may still have an external effect in flight. */
        val activeInvocations = linkedMapOf<String, InvocationObservation>()
        var approval: Approval? = null
        var review: OwnerReviewProgress? = null
        var ownerPreviewLease: TaskWorkspaceLease? = null
        var compaction: Deferred<Boolean>? = null
        var executionJob: Job? = null
        // A retry can be stopped while queued. It must not replace the previous
        // send as owner of the shared gateway until that send finishes cleanup.
        var gatewayOwner: Job? = null
        var executionEpoch: Long = 0L
        var cancelledEpoch: Long = -1L
    }

    // All slot transitions and state writes hold the owner monitor. Disk operations take
    // persistenceLock first and never take it while already holding the owner monitor.
    private val persistenceLock = Any()
    // Checkpoint admission can block on session and checkpoint file locks; serialize starts
    // here so capacity cannot be consumed twice while the owner monitor stays available.
    private val taskAdmissionLock = Any()
    private val slots = mutableMapOf<String, TaskSlot>()
    private var terminalOrder = 0L
    private val _state: MutableStateFlow<AgentRuntimeSnapshot>
    override val state: StateFlow<AgentRuntimeSnapshot>

    private var persistJob: Job? = null
    private var recoveringCatalog = false
    // Set during owner initialization; only the owner monitor mutates these thereafter.
    private val recoveryClean = mutableMapOf<String, ChatSession>()
    private val explicitlyDeleted = mutableSetOf<String>()
    /** Markers are published only after the corresponding session snapshot save succeeds. */
    private val pendingProjectionMarkers = mutableMapOf<String, SessionProjectionMarker>()
    private var selectionEpoch = 0L
    @Volatile private var closed = false

    /** Checkpoint failures must remain observable without taking down the live task. */
    private fun persistCheckpoint(
        taskId: String,
        status: TaskCheckpointStatus,
        cursor: Long = 0L,
        requestId: String? = null,
        toolName: String? = null,
        detailCode: String? = null,
        runId: String? = null,
        checkpointOwnerEpoch: Long = ownerEpoch,
        invocationId: String? = null,
        manifestRef: String? = null,
        evidenceCursor: Long? = null,
        receiptCursor: Long? = null,
    ): Boolean {
        val checkpoint = TaskCheckpoint(
            taskId = taskId,
            status = status,
            cursor = cursor,
            requestId = requestId,
            toolName = toolName,
            detailCode = detailCode,
            updatedAtMs = nowMs(),
            runId = runId,
            ownerEpoch = checkpointOwnerEpoch,
            invocationId = invocationId,
            manifestRef = manifestRef,
            evidenceCursor = evidenceCursor,
            receiptCursor = receiptCursor,
        )
        val store = checkpointStore
        val result = store?.let {
            if (runId.isNullOrBlank()) it.save(checkpoint) else it.saveOwned(checkpoint)
        }
            ?: return true
        result.onFailure { failure ->
            Log.w(CHECKPOINT_LOG_TAG, "checkpoint write failed for $taskId/$status", failure)
        }
        return result.isSuccess
    }

    /**
     * Persist the bounded manifest before publishing its hash in a checkpoint. A missing or
     * corrupt body never authorizes replay; the checkpoint remains a conservative recovery
     * marker when this optional store is unavailable or rejects the write.
     */
    private fun persistUnresolvedManifest(manifest: UnresolvedInvocationManifest?): Boolean {
        manifest ?: return true
        val store = unresolvedInvocationManifestStore ?: return false
        val result = runCatching { store.persist(manifest).getOrThrow() }
        result.onFailure { failure ->
            Log.w(CHECKPOINT_LOG_TAG, "unresolved manifest write failed for ${manifest.manifestRef}", failure)
        }
        return result.isSuccess
    }

    /** Read a manifest only as recovery evidence; callers must still reconcile receipts. */
    private fun loadUnresolvedManifest(manifestRef: String?): UnresolvedInvocationManifest? {
        if (manifestRef.isNullOrBlank()) return null
        val store = unresolvedInvocationManifestStore ?: return null
        return runCatching { store.load(manifestRef).getOrThrow() }
            .onFailure { failure ->
                Log.w(CHECKPOINT_LOG_TAG, "unresolved manifest read failed for $manifestRef", failure)
            }
            .getOrNull()
    }

    private fun removeUnresolvedManifest(manifestRef: String?) {
        if (manifestRef.isNullOrBlank()) return
        val store = unresolvedInvocationManifestStore ?: return
        runCatching { store.remove(manifestRef).getOrThrow() }
            .onFailure { failure ->
                Log.w(CHECKPOINT_LOG_TAG, "unresolved manifest cleanup failed for $manifestRef", failure)
            }
    }

    private fun manifestRefsForTask(taskId: String): Set<String> = runCatching {
        checkpointStore?.loadAll().orEmpty()
            .asSequence()
            .filter { it.taskId == taskId }
            .mapNotNull { it.manifestRef }
            .toSet()
    }.onFailure { failure ->
        Log.w(CHECKPOINT_LOG_TAG, "unresolved manifest index read failed for $taskId", failure)
    }.getOrDefault(emptySet())

    /** Capacity admission must be durable before slotFor can create a model gateway. */
    private fun persistStartCheckpoint(taskId: String, cursor: Long, identity: AgentRunIdentity): String? {
        val store = checkpointStore ?: return null
        val rows = try {
            store.loadAll()
        } catch (failure: Exception) {
            Log.w(CHECKPOINT_LOG_TAG, "checkpoint capacity preflight failed for $taskId", failure)
            return "检查点存储不可用，本次任务未启动；请先检查存储空间后重试"
        }
        val admission = {
            sessionStore?.withProjectedTerminalStatuses(rows.mapTo(mutableSetOf()) { it.taskId }) { projected ->
                val reclaimable = rows.filter { row ->
                    val projectedStatus = when (row.status) {
                        TaskCheckpointStatus.COMPLETED -> TaskStatus.COMPLETED
                        TaskCheckpointStatus.FAILED -> TaskStatus.FAILED
                        TaskCheckpointStatus.CANCELLED -> TaskStatus.CANCELLED
                        else -> null
                    }
                    projectedStatus != null && projected[row.taskId] == projectedStatus &&
                        row.detailCode !in setOf("execution_in_progress", "tool_result_unknown", "owner_review")
                }
                store.saveWithSafeEviction(
                    TaskCheckpoint(taskId, TaskCheckpointStatus.RECOVERY_REQUIRED, cursor = cursor,
                        requestId = identity.requestId, detailCode = "execution_in_progress", updatedAtMs = nowMs(),
                        runId = identity.runId, ownerEpoch = identity.ownerEpoch),
                    reclaimable,
                )
            } ?: store.saveWithSafeEviction(
                TaskCheckpoint(taskId, TaskCheckpointStatus.RECOVERY_REQUIRED, cursor = cursor,
                    requestId = identity.requestId, detailCode = "execution_in_progress", updatedAtMs = nowMs(),
                    runId = identity.runId, ownerEpoch = identity.ownerEpoch),
                emptyList(),
            )
        }
        val result = try {
            admission()
        } catch (failure: Exception) {
            Log.w(CHECKPOINT_LOG_TAG, "checkpoint projection verification failed for $taskId", failure)
            store.saveWithSafeEviction(
                TaskCheckpoint(taskId, TaskCheckpointStatus.RECOVERY_REQUIRED, cursor = cursor,
                    requestId = identity.requestId, detailCode = "execution_in_progress", updatedAtMs = nowMs(),
                    runId = identity.runId, ownerEpoch = identity.ownerEpoch),
                emptyList(),
            )
        }
        result.onFailure { failure ->
            Log.w(CHECKPOINT_LOG_TAG, "checkpoint start admission failed for $taskId", failure)
        }
        return result.exceptionOrNull()?.let { failure ->
            if (failure is TaskCheckpointCapacityException)
                "检查点容量已满，未结清的任务证据已保留；请先处理后重试"
            else "检查点保存失败，本次任务未启动；请稍后重试"
        }
    }

    private fun showCheckpointAdmissionFailure(sessionId: String, message: String) {
        _state.update { current ->
            val task = current.tasks[sessionId] ?: defaultTaskState(current.sessions.first { it.id == sessionId })
            current.withTask(sessionId, task.copy(
                agentState = task.agentState.copy(errorMessage = message),
            ))
        }
    }

    private fun showProfileAdmissionFailure(sessionId: String, message: String) {
        _state.update { current ->
            val task = current.tasks[sessionId] ?: defaultTaskState(current.sessions.first { it.id == sessionId })
            current.withTask(sessionId, task.copy(
                agentState = task.agentState.copy(errorMessage = message),
            ))
        }
    }

    /** Test/console observability for the immutable policy chosen at task admission. */
    internal fun profileSnapshotFor(sessionId: String): ProfileSnapshot? = synchronized(this) {
        slots[sessionId]?.profileSnapshot
    }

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
            slot.runIdentity?.ownerEpoch == ownerEpoch &&
            epoch != slot.cancelledEpoch && _state.value.tasks[slot.sessionId]?.isExecuting == true

    private fun restoreSessions(currentTimeMs: Long) {
        val store = sessionStore ?: return
        val checkpoints = loadCheckpoints()
        val snapshot = store.load()
        if (store.lastLoadNeedsRecovery) {
            recoveringCatalog = true
            val head = runCatching { store.recoveryHead() }.getOrNull()
            val recovered = head?.activeSessionId?.let { id ->
                runCatching { store.loadRecovered(id) }.getOrNull()
            }?.let { interruptRestored(it, checkpoints[it.id]) }
            // Do not make a blank default session impersonate an original missing shard.
            val selected = recovered ?: buildNewSession("当前对话")
            _state.value = _state.value.copy(sessions = listOf(selected), activeSessionId = selected.id,
                tasks = restoredTasks(listOf(selected), selected, checkpoints),
                historyRecoveryActive = true, historyReadOnly = head?.inlineOnly != false,
                sessionSaveFailed = head == null,
                storedImagesLimited = selected.history.any { it.imageCount > it.imageDataUrls.size })
            recoveryClean[selected.id] = selected
            return
        }
        if (snapshot == null) return
        val restored = snapshot.sessions.map { interruptRestored(it, checkpoints[it.id]) }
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
        val tasks = restoredTasks(finalSessions, active, checkpoints)
        _state.update { state ->
            state.copy(
                sessions = finalSessions,
                activeSessionId = active.id,
                storedImagesLimited = snapshot.imagesLimited,
                tasks = tasks
            )
        }
    }

    /** Recovery is read-only. An old checkpoint cannot authorize a retry or revive an approval. */
    private fun loadCheckpoints(): Map<String, TaskCheckpoint> = try {
        checkpointStore?.loadAll()?.associateBy { it.taskId }.orEmpty()
    } catch (failure: Exception) {
        Log.w(CHECKPOINT_LOG_TAG, "Checkpoint index unavailable: ${failure.javaClass.simpleName}")
        emptyMap()
    }

    private fun restoredTasks(
        sessions: List<ChatSession>,
        active: ChatSession,
        checkpoints: Map<String, TaskCheckpoint> = loadCheckpoints(),
    ): Map<String, TaskRuntimeState> {
        val tasks = mutableMapOf(active.id to defaultTaskState(active))
        if (checkpointStore == null) return tasks
        for (session in sessions) {
            val row = checkpoints[session.id] ?: continue
            val interruptedBeforeSnapshot = row.status == TaskCheckpointStatus.RECOVERY_REQUIRED &&
                row.detailCode == "execution_in_progress"
            val approvalBeforeSnapshot = row.status == TaskCheckpointStatus.WAITING_APPROVAL
            val terminalBeforeSnapshot = row.status in setOf(
                TaskCheckpointStatus.COMPLETED,
                TaskCheckpointStatus.FAILED,
                TaskCheckpointStatus.CANCELLED,
            ) && session.taskStatus == TaskStatus.INTERRUPTED
            // Checkpoints are indexed by this exact session ID. The request ID is
            // not required to appear in the debounced snapshot because this branch
            // specifically handles a checkpoint that outran that snapshot.
            val unknownToolResult = hasUnknownToolResultEvidence(session, row)
            if (!interruptedBeforeSnapshot && !approvalBeforeSnapshot && !terminalBeforeSnapshot && !unknownToolResult) continue
            val task = tasks[session.id] ?: defaultTaskState(session)
            tasks[session.id] = task.copy(
                agentState = task.agentState.copy(errorMessage = unconfirmedToolMessage),
                lastTerminalStatus = if (interruptedBeforeSnapshot) TaskStatus.INTERRUPTED else session.taskStatus,
                lastTerminalError = unconfirmedToolMessage,
            )
        }
        return tasks
    }

    private fun interruptRestored(session: ChatSession, checkpoint: TaskCheckpoint? = null): ChatSession {
        val terminalMismatch = when (checkpoint?.status) {
            TaskCheckpointStatus.COMPLETED -> session.taskStatus != TaskStatus.COMPLETED
            TaskCheckpointStatus.FAILED -> session.taskStatus != TaskStatus.FAILED
            TaskCheckpointStatus.CANCELLED -> session.taskStatus != TaskStatus.CANCELLED
            else -> false
        }
        // A debounced session snapshot can still show the previous IDLE turn after
        // the durable checkpoint records an unknown tool result. That checkpoint is
        // the only evidence available in this crash window. Surface interruption
        // without inventing the missing message block or replaying any tool.
        val unknownToolResult = hasUnknownToolResultEvidence(session, checkpoint)
        return if (session.taskStatus == TaskStatus.RUNNING || session.taskStatus == TaskStatus.WAITING_APPROVAL ||
            (checkpoint?.status == TaskCheckpointStatus.RECOVERY_REQUIRED &&
                checkpoint.detailCode == "execution_in_progress") ||
            (unknownToolResult && session.taskStatus != TaskStatus.CANCELLED) || terminalMismatch) {
            session.copy(taskStatus = TaskStatus.INTERRUPTED,
                conversationBlocks = session.conversationBlocks.freezeStreamingBlocks(restoring = true))
        } else session
    }

    /**
     * A recovery-required checkpoint is actionable only while the snapshot still
     * represents a non-terminal task. For an approval snapshot, the request ID must
     * match the latest user turn; a newer debounced turn makes the older checkpoint
     * stale. An IDLE snapshot is the crash window where the new turn is absent, so
     * the durable cursor/request pair is the only evidence available and is surfaced.
     */
    private fun hasUnknownToolResultEvidence(session: ChatSession, checkpoint: TaskCheckpoint?): Boolean {
        if (checkpoint?.status != TaskCheckpointStatus.RECOVERY_REQUIRED ||
            checkpoint.detailCode !in setOf("tool_result_unknown", "multiple_tool_results_unknown") ||
            checkpoint.cursor <= 0L ||
            checkpoint.requestId.isNullOrBlank()
        ) return false
        // A CANCELLED session may be the visible write made by Stop just before
        // an in-flight side effect reported UNKNOWN. Keep that warning only when
        // the durable request names the visible user turn; stale cancellation
        // evidence must not rewrite an unrelated terminal snapshot.
        if (session.taskStatus == TaskStatus.COMPLETED) return false
        val userTurnIds = session.conversationBlocks
            .filterIsInstance<ConversationBlock.Text>()
            .filter { it.isUser }
            .map { it.id }
        val latestUserTurn = userTurnIds.lastOrNull()
        if (session.taskStatus == TaskStatus.CANCELLED && latestUserTurn != checkpoint.requestId) return false

        // Multi-invocation recovery keeps a bounded body beside the checkpoint hash. Read it
        // after restart only to verify identity and retain the UNKNOWN warning; the body never
        // authorizes execution or replaces the journal reconciliation below.
        if (checkpoint.detailCode == "multiple_tool_results_unknown" &&
            checkpoint.manifestRef != null && unresolvedInvocationManifestStore != null
        ) {
            val manifest = loadUnresolvedManifest(checkpoint.manifestRef)
            if (manifest == null || manifest.runId != checkpoint.runId ||
                manifest.requestId != checkpoint.requestId || manifest.ownerEpoch != checkpoint.ownerEpoch
            ) return true
        }

        // Route recovery evidence through the durable intent/receipt contract before
        // applying the session projection guards below. Missing identity or journal
        // evidence deliberately remains UNKNOWN and never authorizes a replay.
        val reconciliation = checkpoint.runId?.let { runId ->
            runCatching {
                val journalState = if (!checkpoint.invocationId.isNullOrBlank() && toolInvocationJournal != null) {
                    toolInvocationJournal.findToolInvocation(runId, checkpoint.invocationId).getOrNull()
                } else null
                val journalReceipt = journalState?.receipt
                val projection = sessionStore?.loadProjectionMarker(session.id)?.takeIf { marker ->
                    marker.taskId == checkpoint.taskId && marker.runId == runId &&
                        marker.requestId == checkpoint.requestId && marker.ownerEpoch == checkpoint.ownerEpoch &&
                        (checkpoint.invocationId == null || marker.invocationId == checkpoint.invocationId)
                }
                recoveryReconciler(
                    ReceiptCheckpointReconciliationInput(
                        expectedTaskId = session.id,
                        expectedRunId = runId,
                        expectedRequestId = checkpoint.requestId,
                        expectedOwnerEpoch = checkpoint.ownerEpoch,
                        intent = journalState?.intent,
                        receipt = journalReceipt,
                        dispatchMayHaveStarted = true,
                        receiptCursor = journalReceipt?.receiptCursor ?: projection?.receiptCursor,
                        checkpointReceiptCursor = checkpoint.receiptCursor,
                        checkpointCursor = checkpoint.cursor,
                        checkpointTaskId = checkpoint.taskId,
                        checkpointRunId = checkpoint.runId,
                        checkpointRequestId = checkpoint.requestId,
                        checkpointOwnerEpoch = checkpoint.ownerEpoch,
                        sessionProjectionCommitted = projection != null,
                        projectedTaskId = projection?.taskId,
                        projectedInvocationId = projection?.invocationId,
                    )
                )
            }.getOrNull()
        }
        // An unavailable or unresolved reconciliation must stay visible. Only an
        // explicit NOT_RUN/TERMINAL decision can suppress the recovery warning.
        if (reconciliation != null && reconciliation.decision !in setOf(
                ReceiptCheckpointDecision.UNKNOWN,
                ReceiptCheckpointDecision.NEEDS_RECONCILIATION,
            )) return false
        // FAILED is also the runtime projection for an UNKNOWN tool receipt. Keep
        // that warning only when its durable request ID names the latest user turn;
        // a stale checkpoint must not rewrite an unrelated terminal failure.
        if (session.taskStatus == TaskStatus.FAILED) return latestUserTurn == checkpoint.requestId
        if (session.taskStatus == TaskStatus.IDLE) return true
        // If the request is absent entirely, the checkpoint is the crash-window
        // evidence that outran a debounced session snapshot. If it is present but
        // no longer the latest turn, the checkpoint is stale and must stay hidden.
        return checkpoint.requestId !in userTurnIds || latestUserTurn == checkpoint.requestId
    }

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
            // Capture the snapshot and its matching projection markers together,
            // before starting the durable write.  A terminal callback can arrive
            // while SessionStore.save() is holding its file lock.  Reading the
            // pending marker only after save would then pair a newer run's marker
            // with the older session generation (the status may be the same, so
            // SessionStore cannot detect that identity mismatch by itself).
            val capture = synchronized(this) {
                val current = _state.value
                val dirty = if (recoveringCatalog) {
                    current.sessions.filter { recoveryClean[it.id] !== it }
                } else emptyList()
                val markers = pendingProjectionMarkers
                    .filterKeys { id -> current.sessions.any { it.id == id } }
                    .toMap()
                Pair(Triple(current, explicitlyDeleted.toSet(), dirty), markers)
            }
            val (snapshot, deleted, dirty) = capture.first
            val capturedMarkers = capture.second
            if (snapshot.historyReadOnly) return@synchronized true
            // Opening or evicting an unchanged room is read-only. Do not rewrite the
            // original index/backup just because a history preview was opened.
            if (recoveringCatalog && deleted.isEmpty() && dirty.isEmpty()) return@synchronized true
            val result = if (recoveringCatalog) {
                store.saveRecovered(dirty, snapshot.activeSessionId, deleted)
            } else store.save(snapshot.sessions, snapshot.activeSessionId)
            val saved = result.isSuccess
            if (saved) {
                val committed = capturedMarkers.filter { (_, marker) ->
                    store.saveProjectionMarker(marker).isSuccess
                }.keys
                if (committed.isNotEmpty()) synchronized(this) {
                    committed.forEach { id ->
                        if (pendingProjectionMarkers[id] == capturedMarkers[id]) {
                            pendingProjectionMarkers.remove(id)
                        }
                    }
                }
            }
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

    // Durable preflight runs outside the owner monitor; serialize starts, then revalidate and
    // publish RUNNING under the owner monitor against the latest snapshot.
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
    ): Boolean = synchronized(taskAdmissionLock) start@{
        val preflight = synchronized(this) preflight@{
            if (closed || scope.coroutineContext[Job]?.isActive == false) return@preflight null
            val current = _state.value
            val session = current.sessions.firstOrNull { it.id == sessionId } ?: return@preflight null
            if (current.historyReadOnly || current.isTaskLive(sessionId) ||
                current.runningTaskCount >= maxConcurrentTasks()
            ) return@preflight null

            if (slots[sessionId]?.compaction != null) return@preflight null
            val profileSnapshot = try {
                profileSnapshotProvider?.invoke()
            } catch (failure: Exception) {
                showProfileAdmissionFailure(sessionId, "档位资源检查失败，任务未启动：${failure.message?.take(160) ?: "未知错误"}")
                return@preflight null
            }
            if (profileSnapshot != null) {
                val activeTasks = current.tasks.values.count { it.isExecuting || it.pendingApproval != null }
                when (profileSnapshot.admission.mode) {
                    ProfileAdmissionMode.BLOCKED, ProfileAdmissionMode.PAUSED -> {
                        showProfileAdmissionFailure(
                            sessionId,
                            "当前档位暂不可运行（${profileSnapshot.admission.reason.name}），任务未启动。",
                        )
                        return@preflight null
                    }
                    ProfileAdmissionMode.SERIALIZED -> if (activeTasks > 0) {
                        showProfileAdmissionFailure(
                            sessionId,
                            "当前档位要求串行运行（${profileSnapshot.admission.reason.name}），请等待现有任务结束。",
                        )
                        return@preflight null
                    }
                    ProfileAdmissionMode.READY -> Unit
                }
            }
            if (optIn != null && !optIn.tryClaimForStart()) return@preflight null
            profileSnapshot to (current.tasks[sessionId]?.completionSeq ?: 0L)
        } ?: return@start false

        val profileSnapshot = preflight.first
        val checkpointCursor = preflight.second
        val identity = AgentRunIdentity.create(ownerEpoch)
        val admissionFailure = persistStartCheckpoint(sessionId, checkpointCursor, identity)
        if (admissionFailure != null) {
            optIn?.releaseClaimForStart()
            synchronized(this) {
                if (!closed && _state.value.sessions.any { it.id == sessionId }) {
                    showCheckpointAdmissionFailure(sessionId, admissionFailure)
                }
            }
            return@start false
        }

        var rejectedCheckpointStatus = TaskCheckpointStatus.CANCELLED
        var rejectedCheckpointDetail = "admission_invalidated"
        val accepted = synchronized(this) commit@{
            if (closed || scope.coroutineContext[Job]?.isActive == false) return@commit false
            val current = _state.value
            val session = current.sessions.firstOrNull { it.id == sessionId } ?: return@commit false
            if (current.historyReadOnly || current.isTaskLive(sessionId) ||
                current.runningTaskCount >= maxConcurrentTasks()
            ) return@commit false
            if (slots[sessionId]?.compaction != null) return@commit false
            if (profileSnapshot?.admission?.mode == ProfileAdmissionMode.SERIALIZED &&
                current.tasks.values.any { it.isExecuting || it.pendingApproval != null }
            ) {
                showProfileAdmissionFailure(
                    sessionId,
                    "当前档位要求串行运行（${profileSnapshot.admission.reason.name}），请等待现有任务结束。",
                )
                return@commit false
            }

            val slot = try {
                slotFor(sessionId)
            } catch (failure: Exception) {
                rejectedCheckpointStatus = TaskCheckpointStatus.FAILED
                rejectedCheckpointDetail = "gateway_unavailable"
                _state.update { state ->
                    val task = state.tasks[sessionId] ?: defaultTaskState(session)
                    state.withTask(sessionId, task.copy(agentState = task.agentState.copy(
                        errorMessage = failure.message?.take(256) ?: "模型网关不可用")))
                }
                return@commit false
            }
            // A previous run can still be unwinding after cancellation. Revoke its
            // preview lease before publishing this run as live; the previous coroutine
            // remains responsible for closing the lease in its finally block.
            slot.ownerPreviewLease = null
            slot.runIdentity = identity
            slot.profileSnapshot = profileSnapshot
            val previousJob = slot.gatewayOwner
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
                        slot.gatewayOwner = coroutineContext[Job]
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
                    suspend fun send() {
                        val pinnedProfile = slot.profileSnapshot
                        val sendBlock: suspend () -> Unit = {
                            slot.gateway.send(
                                identity,
                                prompt,
                                session.conversationBlocks,
                                imageDataUrls,
                                onStateUpdate = { update -> onAgentStateUpdate(slot, epoch, updatedTitle, update) },
                                onInvocationObservation = { observation ->
                                    onInvocationObservation(slot, epoch, observation)
                                },
                            )
                        }
                        if (pinnedProfile == null) sendBlock()
                        else withContext(ExecutionProfileContext(pinnedProfile)) { sendBlock() }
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
                            workspace?.let { lease ->
                                synchronized(this@AgentRuntime) {
                                    if (!isLive(slot, epoch)) throw CancellationException("Task is no longer live")
                                    slot.ownerPreviewLease = lease
                                }
                            }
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
                    if (slot.gatewayOwner === execution) slot.gatewayOwner = null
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
            true
        }
        if (!accepted) {
            persistCheckpoint(
                taskId = sessionId,
                status = rejectedCheckpointStatus,
                cursor = checkpointCursor,
                requestId = identity.requestId,
                detailCode = rejectedCheckpointDetail,
                runId = identity.runId,
                checkpointOwnerEpoch = identity.ownerEpoch,
            )
            optIn?.releaseClaimForStart()
            return@start false
        }
        onTaskAccepted()
        true
    }

    /**
     * Updates only owner-local invocation metadata. The dispatcher remains the source
     * of durable identities; Runtime never derives an identity from model ToolCall IDs.
     */
    @Synchronized
    private fun onInvocationObservation(
        slot: TaskSlot,
        epoch: Long,
        observation: InvocationObservation,
    ) {
        if (!isLive(slot, epoch)) return
        val identity = slot.runIdentity ?: return
        if (observation.runId != identity.runId || observation.requestId != identity.requestId ||
            observation.ownerEpoch != identity.ownerEpoch || observation.invocationId.isBlank()
        ) return
        when (observation.phase) {
            InvocationObservation.Phase.REQUESTED ->
                slot.activeInvocations[observation.invocationId] = observation
            InvocationObservation.Phase.RESULT_RECORDED -> {
                if (observation.outcome == HarnessToolOutcome.UNKNOWN) {
                    slot.activeInvocations[observation.invocationId] = observation
                } else {
                    slot.activeInvocations.remove(observation.invocationId)
                }
            }
        }
    }

    /**
     * Converts the owner-local unresolved set into a bounded durable reference. A
     * manifest is only emitted when every row satisfies the narrow metadata contract;
     * failure to construct it keeps the checkpoint UNKNOWN without guessing an ID.
     */
    private fun unresolvedManifest(unresolved: Collection<InvocationObservation>): UnresolvedInvocationManifest? {
        if (unresolved.isEmpty()) return null
        return runCatching {
            UnresolvedInvocationManifest.create(unresolved.map { observation ->
                UnresolvedInvocation(
                    runId = observation.runId,
                    requestId = observation.requestId,
                    ownerEpoch = observation.ownerEpoch,
                    invocationId = observation.invocationId,
                    toolName = observation.toolName,
                    phase = when (observation.phase) {
                        InvocationObservation.Phase.REQUESTED -> InvocationObservationPhase.REQUESTED
                        InvocationObservation.Phase.RESULT_RECORDED ->
                            if (observation.outcome == HarnessToolOutcome.UNKNOWN) {
                                InvocationObservationPhase.UNKNOWN
                            } else InvocationObservationPhase.RESULT
                    },
                    // The observer currently carries no durable journal cursor. Null
                    // is intentional only when the dispatcher did not provide one.
                    // Never substitute completionSeq or HarnessEvent.sequence: the
                    // stored Harness cursor is the only evidence source accepted here.
                    evidenceCursor = observation.harnessStoreCursor,
                    detailCode = if (observation.outcome == HarnessToolOutcome.UNKNOWN) {
                        "tool_result_unknown"
                    } else null,
                )
            })
        }.getOrNull()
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
        val terminal = newState.terminalEvent?.takeIf { newState.isFinished }
        val status = when {
            terminal?.stopReason == HarnessStopReason.CANCELLED -> TaskStatus.CANCELLED
            terminal != null && terminal.stopReason != HarnessStopReason.COMPLETED -> TaskStatus.FAILED
            newState.isFinished && newState.errorMessage.isNullOrBlank() -> TaskStatus.COMPLETED
            newState.isFinished -> TaskStatus.FAILED
            task.pendingApproval != null -> TaskStatus.WAITING_APPROVAL
            else -> TaskStatus.RUNNING
        }
        // Detach before publishing so neither a late answer nor an inline observer can claim it.
        val expired = if (newState.isFinished) slot.approval.also { slot.approval = null } else null
        val next = current.withSession(id) { session ->
            session.copy(title = updatedTitle, taskStatus = status, conversationBlocks = blocks,
                history = history ?: session.history)
        }.withTask(id, task.copy(
            agentState = newState.copy(conversationBlocks = blocks),
            isExecuting = !newState.isFinished,
            isThinkingActive = !newState.isFinished && (newState.isExecutingTool ||
                (newState.isThinking && !(last is ConversationBlock.Text && !last.isUser))),
            isTaskCompleted = status != TaskStatus.CANCELLED && (newState.isFinished || task.isTaskCompleted),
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
        if (newState.isFinished) {
            // A completed model turn can still have declined or failed tool receipts.
            val unresolved = slot.activeInvocations.values.toList()
            val unresolvedInvocationId = unresolved.singleOrNull()?.invocationId
            val unresolvedReceiptCursor = unresolved.singleOrNull()?.receiptCursor
            val unresolvedEvidenceCursor = unresolved.singleOrNull()?.harnessStoreCursor
            val unresolvedDetail = when {
                unresolved.size > 1 -> "multiple_tool_results_unknown"
                unresolved.size == 1 -> "tool_result_unknown"
                else -> null
            }
            val unresolvedManifest = unresolvedManifest(unresolved.takeIf { it.size > 1 }.orEmpty())
            // Publish a hash only when its bounded body was durably committed. A failed body
            // write remains a conservative UNKNOWN checkpoint without a dangling pointer.
            val persistedUnresolvedManifest = unresolvedManifest?.takeIf { persistUnresolvedManifest(it) }
            val checkpointStatus = when {
                unresolved.isNotEmpty() -> TaskCheckpointStatus.RECOVERY_REQUIRED
                terminal?.stopReason == HarnessStopReason.RECOVERY_REQUIRED -> TaskCheckpointStatus.RECOVERY_REQUIRED
                status == TaskStatus.COMPLETED -> TaskCheckpointStatus.COMPLETED
                status == TaskStatus.CANCELLED -> TaskCheckpointStatus.CANCELLED
                else -> TaskCheckpointStatus.FAILED
            }
            persistCheckpoint(
                taskId = id,
                status = checkpointStatus,
                cursor = terminal?.sequence ?: (task.completionSeq + 1L),
                requestId = terminal?.taskId ?: expired?.request?.requestId,
                toolName = expired?.request?.toolName,
                detailCode = unresolvedDetail ?: when (terminal?.stopReason) {
                    HarnessStopReason.BUDGET_EXHAUSTED, HarnessStopReason.DUPLICATE_SPIN,
                    HarnessStopReason.RECOVERY_REQUIRED, HarnessStopReason.CANCELLED -> terminal.detailCode
                    else -> if (status == TaskStatus.COMPLETED) "completed" else "failed"
                },
                runId = slot.runIdentity?.runId,
                checkpointOwnerEpoch = slot.runIdentity?.ownerEpoch ?: ownerEpoch,
                invocationId = unresolvedInvocationId,
                manifestRef = persistedUnresolvedManifest?.manifestRef,
                evidenceCursor = unresolvedEvidenceCursor,
                receiptCursor = unresolvedReceiptCursor,
                // HarnessEvent.sequence is a source-log sequence, not the durable
                // store cursor. The value above is copied only from the observer's
                // explicit PersistentHarnessEventStore cursor.
            )
            slot.runIdentity?.let { identity ->
                pendingProjectionMarkers[id] = SessionProjectionMarker(
                    taskId = id,
                    runId = identity.runId,
                    requestId = identity.requestId,
                    ownerEpoch = identity.ownerEpoch,
                    invocationId = unresolvedInvocationId,
                    receiptCursor = unresolvedReceiptCursor,
                    evidenceCursor = unresolvedEvidenceCursor,
                    taskStatus = status,
                    committedAtMs = nowMs(),
                )
            }
        }
        // A collector observing the terminal state may immediately reopen the checkpoint.
        _state.value = next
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
        // A stop that races an admitted side effect cannot be represented as a
        // normal cancellation: the external effect may already have happened
        // while its terminal receipt is still in flight. Preserve a durable
        // recovery marker before cancelling the job so restart will require
        // reconciliation instead of treating the effect as not run.
        val unresolved = slot?.activeInvocations?.values?.toList().orEmpty()
        val unresolvedInvocationId = unresolved.singleOrNull()?.invocationId
        val unresolvedReceiptCursor = unresolved.singleOrNull()?.receiptCursor
        val unresolvedEvidenceCursor = unresolved.singleOrNull()?.harnessStoreCursor
        val unresolvedDetail = when {
            unresolved.size > 1 -> "multiple_tool_results_unknown"
            unresolved.size == 1 -> "tool_result_unknown"
            else -> null
        }
        val unresolvedManifest = unresolvedManifest(unresolved.takeIf { it.size > 1 }.orEmpty())
        val persistedUnresolvedManifest = unresolvedManifest?.takeIf { persistUnresolvedManifest(it) }
        val inFlightSideEffect = task.agentState.isExecutingTool || unresolved.isNotEmpty()
        if (slot != null) {
            slot.cancelledEpoch = slot.executionEpoch
            slot.approval = null
            slot.gateway.stop()
        }
        val base = visibleBlocks ?: task.agentState.conversationBlocks
        val frozen = (slot?.review?.let { base.withReviewReport(it.cancelled()) } ?: base)
            .freezeStreamingBlocks()
        val stopStatus = if (inFlightSideEffect) TaskStatus.INTERRUPTED else TaskStatus.CANCELLED
        _state.value = current.withSession(sessionId) {
            it.copy(taskStatus = stopStatus, conversationBlocks = frozen)
        }.withTask(sessionId, task.copy(
            agentState = task.agentState.copy(conversationBlocks = frozen, isThinking = false,
                isExecutingTool = false, isFinished = true,
                errorMessage = if (inFlightSideEffect) "tool_result_unknown" else null),
            isExecuting = false, isThinkingActive = false, isTaskCompleted = false,
            pendingApproval = null, isApprovalCollapsing = false, approvalDetailsUnavailable = false,
            terminalOrder = ++terminalOrder, lastTerminalStatus = stopStatus,
            lastTerminalError = if (inFlightSideEffect) "tool_result_unknown" else null,
        ))
        persistCheckpoint(
            taskId = sessionId,
            status = if (inFlightSideEffect) TaskCheckpointStatus.RECOVERY_REQUIRED
            else TaskCheckpointStatus.CANCELLED,
            cursor = if (inFlightSideEffect) task.completionSeq.coerceAtLeast(1L) else task.completionSeq,
            requestId = slot?.runIdentity?.requestId,
            detailCode = unresolvedDetail ?: if (inFlightSideEffect) "tool_result_unknown" else "cancelled",
            runId = slot?.runIdentity?.runId,
            checkpointOwnerEpoch = slot?.runIdentity?.ownerEpoch ?: ownerEpoch,
            invocationId = unresolvedInvocationId,
            manifestRef = persistedUnresolvedManifest?.manifestRef,
            evidenceCursor = unresolvedEvidenceCursor,
            receiptCursor = unresolvedReceiptCursor,
        )
        slot?.runIdentity?.let { identity ->
            pendingProjectionMarkers[sessionId] = SessionProjectionMarker(
                taskId = sessionId,
                runId = identity.runId,
                requestId = identity.requestId,
                ownerEpoch = identity.ownerEpoch,
                invocationId = unresolvedInvocationId,
                receiptCursor = unresolvedReceiptCursor,
                evidenceCursor = unresolvedEvidenceCursor,
                taskStatus = stopStatus,
                committedAtMs = nowMs(),
            )
        }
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
            persistCheckpoint(
                taskId = id,
                status = TaskCheckpointStatus.WAITING_APPROVAL,
                cursor = task.completionSeq,
                requestId = next.request.requestId,
                toolName = next.request.toolName,
                detailCode = "owner_review",
                runId = slot.runIdentity?.runId,
                checkpointOwnerEpoch = slot.runIdentity?.ownerEpoch ?: ownerEpoch,
            )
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
            val checkpoints = loadCheckpoints()
            val candidate = runCatching { store.loadRecovered(id) }.getOrNull()
                ?.let { interruptRestored(it, checkpoints[it.id]) }
                ?: return@synchronized false
            context.ensureActive()
            val restored = restoredTasks(listOf(candidate), candidate, checkpoints)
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
                        slots[it.id]?.compaction == null && slots[it.id]?.executionJob == null &&
                        slots[it.id]?.gatewayOwner == null
                }.map { it.id }.toSet()
                val remaining = current.sessions.filterNot { it.id in evict }
                if (remaining.size >= MAX_RECOVERY_RESIDENT_SESSIONS) return@owner false
                evict.forEach { recoveryClean.remove(it) }
                evict.mapNotNullTo(retired) { slots.remove(it) }
                recoveryClean[candidate.id] = candidate
                _state.value = current.copy(
                    sessions = listOf(candidate) + remaining,
                    activeSessionId = candidate.id,
                    tasks = (current.tasks - evict) + restored,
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
        val removedManifestRefs = mutableSetOf<String>()
        val removed = synchronized(this) {
            if (closed || _state.value.historyReadOnly || _state.value.sessions.none { it.id == sessionId }) return
            ++selectionEpoch
            if (recoveringCatalog) {
                explicitlyDeleted += sessionId
                recoveryClean.remove(sessionId)
            }
            // Capture all historical run rows before cancellation. A retry creates a new
            // checkpoint key and can hide an older manifest from load(sessionId).
            removedManifestRefs += manifestRefsForTask(sessionId)
            cancelTask(sessionId)
            removedManifestRefs += manifestRefsForTask(sessionId)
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
        removedManifestRefs.forEach(::removeUnresolvedManifest)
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
        val previous = slot.gatewayOwner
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
                            slots[session.id]?.compaction == null && slots[session.id]?.gatewayOwner == null &&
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

package com.example.myapplication.agent.runtime

import com.example.myapplication.agent.AgentDisplayPreferences
import com.example.myapplication.agent.AgentExecutionState
import com.example.myapplication.agent.AgentGateway
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.AgentRole
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.ToolDefinition
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.agent.contract.RiskLevel
import com.example.myapplication.agent.session.SessionStore
import com.example.myapplication.presentation.ApprovalRememberPolicy
import com.example.myapplication.presentation.FakeSharedPreferences
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class AgentRuntimeTest {

    @get:Rule
    val temp = TemporaryFolder()

    private class ControlledGateway(
        val id: Int,
        private val prefs: AgentPreferences
    ) : AgentGateway {
        override var onRequireConfirmation: (suspend (String, String, RiskAssessment) -> Boolean)? = null
        override var onReasoningEffortIgnored: (() -> Unit)? = null

        val sentPrompts = mutableListOf<String>()
        val loadedHistories = mutableListOf<List<ChatMessage>>()
        var history: List<ChatMessage> = emptyList()
        var stopCount = 0
        var closeCount = 0
        var compactCount = 0
        var compactHandler: (suspend () -> Boolean)? = null
        var emitCallback: ((AgentExecutionState) -> Unit)? = null
        var sendHandler: (suspend ControlledGateway.(String, List<ConversationBlock>, (AgentExecutionState) -> Unit) -> Unit)? = null

        override suspend fun send(
            prompt: String,
            existingBlocks: List<ConversationBlock>,
            onStateUpdate: (AgentExecutionState) -> Unit
        ) {
            sentPrompts += prompt
            emitCallback = onStateUpdate
            val firstBlocks = existingBlocks + ConversationBlock.Text(
                id = "u-$id-$prompt",
                content = prompt,
                isUser = true
            )
            onStateUpdate(
                AgentExecutionState(
                    prompt = prompt,
                    conversationBlocks = firstBlocks,
                    isThinking = true
                )
            )
            sendHandler?.invoke(this, prompt, firstBlocks, onStateUpdate)
        }

        override fun stop() {
            stopCount += 1
        }

        override fun closeSession() { closeCount += 1 }

        override fun clearSession() {
            history = emptyList()
        }

        override fun loadSession(history: List<ChatMessage>) {
            this.history = history
            loadedHistories += history
        }

        override fun snapshotHistory(): List<ChatMessage> = history

        override suspend fun compactNow(): Boolean {
            compactCount += 1
            compactHandler?.let { return it() }
            history = history.takeLast(1)
            return true
        }

        override fun updatePreferences(update: (AgentPreferences) -> Unit) = update(prefs)
        override fun displayPreferences(): AgentDisplayPreferences = AgentDisplayPreferences(
            sessionRetentionDays = prefs.sessionRetentionDays
        )
        override fun registeredTools(): List<ToolDefinition> = emptyList()
        override fun clearLongTermMemory() = Unit
        override fun memoryFactCount(): Int = 0
    }

    @Test
    fun gracefulOwnerShutdownFlushesLatestHistoryBeforeTheDebounce() = runTest {
        val file = File(temp.root, "shutdown.txt")
        val gateway = ControlledGateway(1, AgentPreferences(FakeSharedPreferences()))
        gateway.sendHandler = { prompt, blocks, emit ->
            history = listOf(ChatMessage(AgentRole.USER, prompt))
            emit(AgentExecutionState(prompt = prompt, conversationBlocks = blocks, isFinished = true))
        }
        val runtime = AgentRuntime(SessionStore(file), { gateway }, scope = backgroundScope)
        val id = runtime.state.value.activeSessionId
        assertTrue(runtime.startTask(id, "未到防抖时间"))
        runCurrent()
        runtime.shutdown()
        assertEquals("未到防抖时间", SessionStore(file).load()!!.sessions.single().history.single().content)
        assertEquals(1, gateway.closeCount)
    }

    @Test
    fun pruningEvictsIdleStateAndClosesOnlyItsGateway() = runTest {
        val day = 86_400_000L
        val file = File(temp.root, "prune.txt")
        val gateways = mutableListOf<ControlledGateway>()
        val prefs = AgentPreferences(FakeSharedPreferences())
        val runtime = AgentRuntime(
            SessionStore(file),
            { ControlledGateway(gateways.size, prefs).also(gateways::add) },
            displayPreferences = { AgentDisplayPreferences(sessionRetentionDays = 7) },
            scope = backgroundScope, ioDispatcher = StandardTestDispatcher(testScheduler), nowMs = { day },
        )
        val active = runtime.state.value.activeSessionId
        runtime.registeredTools(active)
        val expired = runtime.createSession("旧会话").id
        runtime.registeredTools(expired)
        runtime.pruneExpiredSessionsAsync(10 * day)
        assertFalse(runtime.state.value.tasks.containsKey(expired))
        assertFalse(runtime.state.value.sessions.any { it.id == expired })
        assertEquals(listOf(0, 1), gateways.map { it.closeCount })
        assertFalse(runtime.startTask(expired, "expired"))
        assertFalse(runtime.switchSession(expired))
        assertEquals(listOf(active), SessionStore(file).load()!!.sessions.map { it.id })
        runtime.shutdown()
    }

    @Test
    fun failedPruneDoesNotDropTheSessionOrCloseItsResources() = runTest {
        val day = 86_400_000L
        val file = File(temp.root, "failure.txt")
        val store = SessionStore(file)
        val original = ChatSession(id = "keep", title = "current", createdAt = day)
        val old = ChatSession(id = "old", title = "old", createdAt = day)
        store.save(listOf(original, old), original.id).getOrThrow()
        val gateway = ControlledGateway(1, AgentPreferences(FakeSharedPreferences()))
        val runtime = AgentRuntime(store, { gateway },
            displayPreferences = { AgentDisplayPreferences(sessionRetentionDays = 7) },
            scope = backgroundScope, ioDispatcher = StandardTestDispatcher(testScheduler), nowMs = { day })
        runtime.registeredTools(old.id)
        val lock = File(temp.root, file.name + ".lock")
        assertTrue(lock.delete())
        assertTrue(lock.mkdir())
        runtime.pruneExpiredSessionsAsync(10 * day)
        assertTrue(runtime.state.value.sessions.any { it.id == old.id })
        assertTrue(runtime.state.value.sessionSaveFailed)
        assertEquals(0, gateway.closeCount)
        assertTrue(lock.delete())
        runtime.shutdown()
    }

    @Test
    fun aReplyForAnOlderApprovalCannotResolveTheNextRequest() = runTest {
        val gateway = ControlledGateway(1, AgentPreferences(FakeSharedPreferences()))
        var secondAllowed: Boolean? = null
        val risk = RiskAssessment(aiRiskLevel = RiskLevel.MEDIUM, commandText = "query")
        gateway.sendHandler = { prompt, blocks, emit ->
            onRequireConfirmation!!.invoke("query", "query", risk)
            secondAllowed = onRequireConfirmation!!.invoke("query", "query", risk)
            emit(AgentExecutionState(prompt = prompt, conversationBlocks = blocks, isFinished = true))
        }
        val runtime = AgentRuntime(null, { gateway }, scope = backgroundScope, approvalCollapseMs = 0)
        val id = runtime.state.value.activeSessionId
        assertTrue(runtime.startTask(id, "test"))
        runCurrent()
        val first = runtime.state.value.tasks.getValue(id).pendingApproval!!.requestId
        assertTrue(runtime.rejectTask(id, first))
        runCurrent()
        val second = runtime.state.value.tasks.getValue(id).pendingApproval!!.requestId
        assertTrue(first != second)
        assertFalse(runtime.approveTask(id, first))
        assertNull(secondAllowed)
        assertTrue(runtime.rejectTask(id, second))
        runCurrent()
        assertEquals(false, secondAllowed)
        assertEquals(0, runtime.state.value.runningTaskCount)
        runtime.shutdown()
    }

    @Test
    fun stopCancelsCompactionAndDoesNotPublishLateHistory() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val gateway = ControlledGateway(1, AgentPreferences(FakeSharedPreferences()))
        gateway.compactHandler = {
            entered.complete(Unit)
            withContext(NonCancellable) { release.await() }
            gateway.history = listOf(ChatMessage(AgentRole.USER, "late compacted history"))
            true
        }
        val runtime = AgentRuntime(null, { gateway }, scope = backgroundScope)
        val id = runtime.state.value.activeSessionId
        val original = runtime.state.value.sessions.single().history
        val compacted = async { runtime.compactSession(id) }
        entered.await()
        try {
            runtime.stopTask(id)
            assertFalse(runtime.startTask(id, "cannot overlap while unwinding"))
        } finally {
            release.complete(Unit)
        }
        assertFalse(compacted.await())
        assertEquals(original, runtime.state.value.sessions.single().history)
        runtime.shutdown()
    }

    @Test
    fun compactionExcludesNewWorkAndCannotCommitAfterDeletion() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val gateway = ControlledGateway(1, AgentPreferences(FakeSharedPreferences()))
        gateway.compactHandler = {
            entered.complete(Unit)
            release.await()
            true
        }
        val runtime = AgentRuntime(null, { gateway }, scope = backgroundScope)
        val id = runtime.state.value.activeSessionId
        val compacted = async { runtime.compactSession(id) }
        entered.await()
        assertFalse(runtime.startTask(id, "cannot overlap"))
        runtime.deleteSession(id)
        release.complete(Unit)
        assertFalse(compacted.await())
        assertEquals(1, gateway.closeCount)
        assertFalse(runtime.state.value.tasks.containsKey(id))
        runtime.shutdown()
    }

    @Test
    fun compactionWaitsUntilACancelledSendFinishesUnwinding() = runTest {
        val cleaningUp = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val gateway = ControlledGateway(1, AgentPreferences(FakeSharedPreferences()))
        gateway.sendHandler = { _, _, _ ->
            try {
                CompletableDeferred<Unit>().await()
            } finally {
                withContext(NonCancellable) {
                    cleaningUp.complete(Unit)
                    release.await()
                }
            }
        }
        val runtime = AgentRuntime(null, { gateway }, scope = backgroundScope)
        val id = runtime.state.value.activeSessionId
        assertTrue(runtime.startTask(id, "pending"))
        runCurrent()
        runtime.stopTask(id)
        cleaningUp.await()
        val compacted = async { runtime.compactSession(id) }
        runCurrent()
        try {
            assertEquals(0, gateway.compactCount)
            assertFalse(runtime.startTask(id, "not until compaction finishes"))
        } finally {
            release.complete(Unit)
        }
        assertTrue(compacted.await())
        assertEquals(1, gateway.compactCount)
        runtime.shutdown()
    }

    @Test
    fun taskOnlyForegroundStatusDoesNotAdvertiseAConsolePort() {
        assertEquals("待审批 1 · 运行中 1",
            RuntimeNotificationText.content(-1, 1, 1, consoleRequested = false))
    }

    @Test
    fun shutdownRejectsNewWorkAndDoesNotRewriteFinishedHistory() = runTest {
        val gateway = ControlledGateway(1, AgentPreferences(FakeSharedPreferences()))
        gateway.sendHandler = { prompt, blocks, emit ->
            emit(AgentExecutionState(prompt = prompt, conversationBlocks = blocks, isFinished = true))
        }
        val runtime = AgentRuntime(null, { gateway }, scope = backgroundScope)
        val id = runtime.state.value.activeSessionId
        assertTrue(runtime.startTask(id, "done"))
        runCurrent()
        runtime.stopTask(id)
        assertEquals(TaskStatus.COMPLETED, runtime.state.value.activeSession.taskStatus)
        runtime.shutdown()
        assertEquals(TaskStatus.COMPLETED, runtime.state.value.activeSession.taskStatus)
        assertFalse(runtime.startTask(id, "after shutdown"))
    }

    @Test
    fun cancelledGatewayReleasesCapacityAndFreezesTheTurn() = runTest {
        val gateway = ControlledGateway(1, AgentPreferences(FakeSharedPreferences()))
        gateway.sendHandler = { _, _, _ -> throw kotlinx.coroutines.CancellationException("cancelled") }
        val runtime = AgentRuntime(null, { gateway }, scope = backgroundScope, maxConcurrentTasks = { 1 })
        val id = runtime.state.value.activeSessionId
        assertTrue(runtime.startTask(id, "cancel"))
        runCurrent()
        assertEquals(TaskStatus.CANCELLED, runtime.state.value.activeSession.taskStatus)
        assertFalse(runtime.state.value.hasActiveTasks)
        assertTrue(runtime.startTask(id, "retry"))
        runtime.shutdown()
    }

    @Test
    fun taskLimitCountsWaitingApprovalsAndOnlyAffectsNewStarts() = runTest {
        val prefs = AgentPreferences(FakeSharedPreferences())
        var created = 0
        val runtime = AgentRuntime(
            sessionStore = null,
            gatewayFactory = {
                ControlledGateway(++created, prefs).apply {
                    sendHandler = { _, _, _ ->
                        onRequireConfirmation!!.invoke("clock", "query", RiskAssessment(aiRiskLevel = RiskLevel.MEDIUM))
                    }
                }
            },
            scope = backgroundScope,
            maxConcurrentTasks = { prefs.maxConcurrentTasks }
        )
        val first = runtime.state.value.activeSessionId
        val second = runtime.createSession("second").id
        val third = runtime.createSession("third").id
        assertTrue(runtime.startTask(first, "one"))
        runCurrent()
        assertEquals(1, runtime.state.value.waitingApprovalCount)
        val before = runtime.state.value
        assertFalse(runtime.startTask(second, "blocked"))
        assertEquals(before, runtime.state.value)
        assertEquals(1, created)
        prefs.maxConcurrentTasks = 2
        assertTrue(runtime.startTask(second, "two"))
        runCurrent()
        prefs.maxConcurrentTasks = 1
        assertEquals(2, runtime.state.value.waitingApprovalCount)
        assertFalse(runtime.startTask(third, "three"))
        runtime.stopTask(first)
        assertFalse(runtime.startTask(third, "three"))
        runtime.stopTask(second)
        assertTrue(runtime.startTask(third, "three"))
        runtime.shutdown()
    }

    @Test
    fun switchingSessionsAndStoppingOneTaskKeepsSiblingTaskRunningWithIsolatedHistory() = runTest {
        val prefs = AgentPreferences(FakeSharedPreferences()).apply { sessionRetentionDays = 0 }
        val gateways = mutableListOf<ControlledGateway>()
        val gateA = CompletableDeferred<Unit>()
        val gateB = CompletableDeferred<Unit>()

        val runtime = AgentRuntime(
            sessionStore = SessionStore(File(temp.root, "sessions.txt")),
            gatewayFactory = {
                ControlledGateway(gateways.size + 1, prefs).also { gw ->
                    gateways += gw
                    gw.sendHandler = { prompt, blocks, emit ->
                        if (prompt == "task-a") gateA.await() else gateB.await()
                        history = history + ChatMessage(AgentRole.ASSISTANT, "done-$prompt")
                        emit(
                            AgentExecutionState(
                                prompt = prompt,
                                conversationBlocks = blocks + ConversationBlock.Text("a-$prompt", "done-$prompt"),
                                isFinished = true
                            )
                        )
                    }
                }
            },
            displayPreferences = { AgentDisplayPreferences(sessionRetentionDays = prefs.sessionRetentionDays) },
            updatePreferences = { it(prefs) },
            rememberKeyProvider = ApprovalRememberPolicy::keyOf,
            scope = backgroundScope,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            approvalWaitTimeoutMs = 0L,
            approvalCollapseMs = 0L
        )

        val sessionA = runtime.state.value.activeSessionId
        assertTrue(runtime.startTask(sessionA, "task-a"))
        runCurrent()

        val sessionB = runtime.createSession("第二任务").id
        assertTrue(runtime.switchSession(sessionB))
        assertEquals(sessionB, runtime.state.value.activeSessionId)

        // Task A must still be executing after switching to Session B
        assertTrue(runtime.state.value.tasks[sessionA]?.isExecuting == true)
        assertEquals(TaskStatus.RUNNING, runtime.state.value.sessions.first { it.id == sessionA }.taskStatus)

        assertTrue(runtime.startTask(sessionB, "task-b"))
        runCurrent()
        assertEquals(2, runtime.state.value.runningTaskCount)

        // Stopping Task A cancels only A; Task B remains running and finishes cleanly
        runtime.stopTask(sessionA)
        runCurrent()
        assertEquals(TaskStatus.CANCELLED, runtime.state.value.sessions.first { it.id == sessionA }.taskStatus)
        assertFalse(runtime.state.value.tasks[sessionA]?.isExecuting == true)
        assertEquals(1, gateways[0].stopCount)
        assertEquals(0, gateways[1].stopCount)
        assertTrue(runtime.state.value.tasks[sessionB]?.isExecuting == true)

        gateB.complete(Unit)
        runCurrent()
        assertEquals(TaskStatus.COMPLETED, runtime.state.value.sessions.first { it.id == sessionB }.taskStatus)
        assertEquals(listOf(ChatMessage(AgentRole.ASSISTANT, "done-task-b")), runtime.state.value.sessions.first { it.id == sessionB }.history)
        assertEquals(0, runtime.state.value.runningTaskCount)
        gateA.complete(Unit)
    }

    @Test
    fun expiryDeletionAndShutdownInvalidateAnApprovalDuringCollapse() = runTest {
        for (ending in listOf("timeout", "delete", "shutdown", "success")) {
            val prefs = AgentPreferences(FakeSharedPreferences())
            val command = "getprop ro.build.version.release"
            val gateway = ControlledGateway(1, prefs)
            var executions = 0
            gateway.sendHandler = { _, _, _ ->
                val risk = RiskAssessment(aiRiskLevel = RiskLevel.MEDIUM, commandText = command, rememberable = true)
                if (onRequireConfirmation!!.invoke("run_shell", command, risk)) executions++
            }
            val runtime = AgentRuntime(
                sessionStore = null,
                gatewayFactory = { gateway },
                updatePreferences = { it(prefs) },
                rememberKeyProvider = ApprovalRememberPolicy::keyOf,
                scope = backgroundScope,
                approvalWaitTimeoutMs = if (ending == "timeout") 100L else 1_000L,
                approvalCollapseMs = 150L
            )
            val id = runtime.state.value.activeSessionId
            assertTrue(runtime.startTask(id, ending))
            runCurrent()
            assertTrue(runtime.approveTaskAndRemember(id))
            assertFalse(runtime.approveTaskAndRemember(id))
            when (ending) {
                "delete" -> runtime.deleteSession(id)
                "shutdown" -> runtime.shutdown()
            }
            advanceTimeBy(200L)
            runCurrent()
            assertEquals(ending, if (ending == "success") 1 else 0, executions)
            assertEquals(ending, if (ending == "success") listOf(command) else emptyList<String>(),
                prefs.rememberedShellCommandList())
            assertEquals(0, runtime.state.value.waitingApprovalCount)
            runtime.shutdown()
        }
    }

    @Test
    fun deletingACollapsingApprovalCannotExecuteInTheDeletedSession() = runTest {
        val gateway = ControlledGateway(1, AgentPreferences(FakeSharedPreferences()))
        var ran = false
        gateway.sendHandler = { _, _, _ ->
            val risk = RiskAssessment(aiRiskLevel = RiskLevel.MEDIUM, commandText = "getprop")
            ran = onRequireConfirmation!!.invoke("run_shell", "query", risk)
        }
        val runtime = AgentRuntime(null, { gateway }, scope = backgroundScope, approvalCollapseMs = 150L)
        val id = runtime.state.value.activeSessionId
        assertTrue(runtime.startTask(id, "query"))
        runCurrent()
        assertTrue(runtime.approveTask(id))
        runtime.deleteSession(id)
        advanceTimeBy(200L)
        runCurrent()
        assertFalse("已删除的会话不能在动画结束后执行工具", ran)
        assertEquals(1, gateway.stopCount)
        assertFalse(runtime.state.value.tasks.containsKey(id))
    }

    @Test
    fun approvalOwnershipTimeoutAndRememberPolicyStayScopedToTargetTask() = runTest {
        val prefs = AgentPreferences(FakeSharedPreferences()).apply { sessionRetentionDays = 0 }
        val gateways = mutableListOf<ControlledGateway>()
        val decisionA = AtomicBoolean(false)
        val decisionB = AtomicBoolean(true)
        val doneA = AtomicBoolean(false)
        val doneB = AtomicBoolean(false)

        val runtime = AgentRuntime(
            sessionStore = null,
            gatewayFactory = {
                ControlledGateway(gateways.size + 1, prefs).also { gw ->
                    gateways += gw
                    gw.sendHandler = { prompt, blocks, emit ->
                        val risk = if (prompt == "safe-a") {
                            RiskAssessment(aiRiskLevel = RiskLevel.MEDIUM, commandText = "getprop ro.build.version.release", rememberable = true)
                        } else {
                            RiskAssessment(aiRiskLevel = RiskLevel.CRITICAL, commandText = "rm -rf /data", rememberable = true)
                        }
                        val allowed = onRequireConfirmation!!.invoke("run_shell", prompt, risk)
                        if (prompt == "safe-a") {
                            decisionA.set(allowed)
                            doneA.set(true)
                        } else {
                            decisionB.set(allowed)
                            doneB.set(true)
                        }
                        emit(
                            AgentExecutionState(
                                prompt = prompt,
                                conversationBlocks = blocks + ConversationBlock.Text("r-$prompt", "allowed=$allowed"),
                                isFinished = true
                            )
                        )
                    }
                }
            },
            displayPreferences = { AgentDisplayPreferences() },
            updatePreferences = { it(prefs) },
            rememberKeyProvider = ApprovalRememberPolicy::keyOf,
            scope = backgroundScope,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            approvalWaitTimeoutMs = 5_000L,
            approvalCollapseMs = 0L
        )

        val sessionA = runtime.state.value.activeSessionId
        val sessionB = runtime.createSession("危险命令").id
        assertTrue(runtime.startTask(sessionA, "safe-a"))
        assertTrue(runtime.startTask(sessionB, "danger-b"))
        runCurrent()

        assertEquals(2, runtime.state.value.waitingApprovalCount)
        assertNotNull(runtime.state.value.tasks[sessionA]?.pendingApproval)
        assertNotNull(runtime.state.value.tasks[sessionB]?.pendingApproval)

        // Rejecting Task B leaves Task A waiting
        assertTrue(runtime.rejectTask(sessionB))
        runCurrent()
        assertTrue(doneB.get())
        assertFalse(decisionB.get())
        assertFalse(doneA.get())
        assertNotNull(runtime.state.value.tasks[sessionA]?.pendingApproval)

        // Approve-and-remember Task A persists normalized key
        assertTrue(runtime.approveTaskAndRemember(sessionA))
        runCurrent()
        assertTrue(doneA.get())
        assertTrue(decisionA.get())
        assertTrue(prefs.rememberedShellCommandList().contains("getprop ro.build.version.release"))

        // Timeout test: unanswered approval resolves false and increments timeout seq
        val sessionC = runtime.createSession("超时").id
        assertTrue(runtime.startTask(sessionC, "danger-c"))
        runCurrent()
        val beforeTimeoutSeq = runtime.state.value.tasks[sessionC]?.approvalTimeoutSeq ?: 0L
        advanceTimeBy(5_100L)
        runCurrent()
        assertNull(runtime.state.value.tasks[sessionC]?.pendingApproval)
        assertEquals(beforeTimeoutSeq + 1L, runtime.state.value.tasks[sessionC]?.approvalTimeoutSeq)
        assertTrue(prefs.rememberedShellCommandList().none { it.contains("rm -rf") })
    }

    @Test
    fun coldStartMarksDeadTasksInterruptedWhileDeleteLastCreatesReplacement() = runTest {
        val store = SessionStore(File(temp.root, "sessions.txt"))
        val now = 10_000_000_000L
        val deadRunning = ChatSession(
            id = "dead-1",
            title = "中断任务",
            taskStatus = TaskStatus.RUNNING,
            createdAt = now,
            conversationBlocks = listOf(ConversationBlock.Text("t1", "half", isStreaming = true))
        )
        store.save(listOf(deadRunning), "dead-1").getOrThrow()

        val prefs = AgentPreferences(FakeSharedPreferences()).apply { sessionRetentionDays = 7 }
        val runtime = AgentRuntime(
            sessionStore = store,
            gatewayFactory = { ControlledGateway(1, prefs) },
            displayPreferences = { AgentDisplayPreferences(sessionRetentionDays = 7) },
            updatePreferences = { it(prefs) },
            scope = backgroundScope,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            nowMs = { now }
        )

        val restored = runtime.state.value.sessions.single()
        assertEquals(TaskStatus.INTERRUPTED, restored.taskStatus)
        assertFalse((restored.conversationBlocks.single() as ConversationBlock.Text).isStreaming)

        runtime.deleteSession("dead-1")
        advanceTimeBy(3_000L)
        runCurrent()
        val afterDelete = store.load()!!.sessions
        assertEquals(1, afterDelete.size)
        assertFalse(afterDelete.any { it.id == "dead-1" })
    }

    @Test
    fun retentionPruningPreservesRunningBackgroundTaskAndRejectsDoubleStart() = runTest {
        val store = SessionStore(File(temp.root, "sessions.txt"))
        val oldTime = 1_000L
        val now = oldTime + 30L * 24L * 60L * 60L * 1000L
        val oldRunning = ChatSession(id = "old-run", title = "后台旧会话", createdAt = oldTime)
        val oldIdle = ChatSession(id = "old-idle", title = "闲置旧会话", createdAt = oldTime)
        val fresh = ChatSession(id = "fresh", title = "新会话", createdAt = now)
        store.save(listOf(fresh, oldRunning, oldIdle), activeSessionId = "fresh").getOrThrow()

        val prefs = AgentPreferences(FakeSharedPreferences()).apply { sessionRetentionDays = 7 }
        val gate = CompletableDeferred<Unit>()
        val startedCount = AtomicInteger(0)
        val runtime = AgentRuntime(
            sessionStore = store,
            gatewayFactory = {
                ControlledGateway(startedCount.incrementAndGet(), prefs).apply {
                    sendHandler = { _, _, _ -> gate.await() }
                }
            },
            displayPreferences = { AgentDisplayPreferences(sessionRetentionDays = 7) },
            updatePreferences = { it(prefs) },
            scope = backgroundScope,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            nowMs = { now }
        )

        // Ensure runtime keeps all three sessions loaded if not yet pruned? Wait: oldIdle is pruned on init!
        val createdOldRun = runtime.createSession("后台任务")
        assertTrue(runtime.startTask(createdOldRun.id, "long"))
        runCurrent()
        assertFalse("Same session must reject concurrent duplicate start", runtime.startTask(createdOldRun.id, "dup"))

        runtime.switchSession("fresh")
        runtime.pruneExpiredSessionsAsync(currentTimeMs = now + 30L * 24L * 60L * 60L * 1000L)
        runCurrent()
        assertTrue(
            "Running background session must never be pruned by retention policy",
            runtime.state.value.sessions.any { it.id == createdOldRun.id }
        )
        gate.complete(Unit)
    }

    @Test
    fun notificationFormatterReflectsIdleRunningAndApprovalCountsInSingleBar() {
        assertEquals("网页控制台运行中", RuntimeNotificationText.title(runningCount = 0, waitingCount = 0))
        assertEquals("端口 8080 · 四位码见设置页", RuntimeNotificationText.content(port = 8080, runningCount = 0, waitingCount = 0))
        assertEquals("启动失败：端口被占用", RuntimeNotificationText.content(port = -1, runningCount = 0, waitingCount = 0))

        assertEquals("KRONO 任务执行中", RuntimeNotificationText.title(runningCount = 1, waitingCount = 0))
        assertEquals("运行中 1 · 端口 8080", RuntimeNotificationText.content(port = 8080, runningCount = 1, waitingCount = 0))
        assertEquals("待审批 1 · 运行中 2 · 端口 8080", RuntimeNotificationText.content(port = 8080, runningCount = 2, waitingCount = 1))
    }

    @Test
    fun disablingTaskStatusNotificationHidesCountsButKeepsConsoleStatus() {
        assertEquals(
            "网页控制台运行中",
            RuntimeNotificationText.title(runningCount = 3, waitingCount = 2, showTaskCounts = false),
        )
        assertEquals(
            "端口 8080 · 四位码见设置页",
            RuntimeNotificationText.content(
                port = 8080,
                runningCount = 3,
                waitingCount = 2,
                showTaskCounts = false,
            ),
        )
    }
}

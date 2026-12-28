package com.example.myapplication.agent.runtime

import com.example.myapplication.agent.AgentDisplayPreferences
import com.example.myapplication.agent.AgentExecutionState
import com.example.myapplication.agent.AgentGateway
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.AgentRole
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.broker.TaskModelOptIn
import com.example.myapplication.agent.profile.ExecutionProfile
import com.example.myapplication.agent.profile.ProfileAdmission
import com.example.myapplication.agent.profile.ProfileAdmissionMode
import com.example.myapplication.agent.profile.ProfileSnapshot
import com.example.myapplication.agent.ToolDefinition
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.agent.contract.RiskLevel
import com.example.myapplication.agent.session.SessionStore
import com.example.myapplication.agent.session.SessionProjectionMarker
import com.example.myapplication.presentation.ApprovalRememberPolicy
import com.example.myapplication.presentation.FakeSharedPreferences
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.asCoroutineDispatcher

@OptIn(ExperimentalCoroutinesApi::class)
class AgentRuntimeTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun readyAdmissionSnapshot() = ProfileSnapshot(
        profile = ExecutionProfile.BALANCED,
        strategyVersion = "test-v0",
        maxModelAttempts = 8,
        maxToolAttempts = 8,
        maxParallelTools = 2,
        maxCandidateBranches = 0,
        maxSearchDepth = 0,
        frontierMechanismsEnabled = false,
        admission = ProfileAdmission(ProfileAdmissionMode.READY),
    )

    @Test
    fun projectionMarkerIsPairedWithSnapshotCapturedBeforeAConcurrentTerminalUpdate() = runTest {
        val file = File(temp.root, "projection-marker-race.txt")
        val sessionId = "projection-race-session"
        val initial = ChatSession(id = sessionId, title = "old", taskStatus = TaskStatus.COMPLETED)
        val pauseNextSnapshotRename = AtomicBoolean(false)
        val snapshotRenameEntered = CountDownLatch(1)
        val resumeSnapshotRename = CountDownLatch(1)
        val snapshotPersistFinished = CountDownLatch(1)
        val store = SessionStore(file) { target, phase ->
            if (target == file.name &&
                phase == SessionStore.WritePhase.AFTER_RENAME &&
                pauseNextSnapshotRename.compareAndSet(true, false)
            ) {
                snapshotRenameEntered.countDown()
                check(resumeSnapshotRename.await(5, TimeUnit.SECONDS)) {
                    "timed out waiting to finish the captured session snapshot"
                }
            }
        }
        store.save(listOf(initial), sessionId).getOrThrow()

        val gateway = ControlledGateway(9001, AgentPreferences(FakeSharedPreferences()))
        gateway.sendHandler = { prompt, blocks, emit ->
            emit(AgentExecutionState(
                prompt = prompt,
                conversationBlocks = blocks + ConversationBlock.Text(
                    id = "assistant-$prompt", content = "reply:$prompt",
                ),
                isFinished = true,
            ))
        }
        val ioDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val runtime = AgentRuntime(
            sessionStore = store,
            gatewayFactory = { gateway },
            scope = backgroundScope,
            ioDispatcher = ioDispatcher,
        )
        try {
            assertTrue(runtime.startTask(sessionId, "run-a"))
            runCurrent()
            val identityA = gateway.receivedRunIdentities.single()
            val firstTranscript = initial.conversationBlocks
                .filterIsInstance<ConversationBlock.Text>().map { it.content } +
                listOf("run-a", "reply:run-a")
            pauseNextSnapshotRename.set(true)
            advanceTimeBy(AgentRuntime.SESSION_SAVE_DEBOUNCE_MS)
            runCurrent()
            withContext(Dispatchers.IO) {
                assertTrue(
                    "the A snapshot must reach the controlled durable-write boundary",
                    snapshotRenameEntered.await(5, TimeUnit.SECONDS),
                )
            }

            assertTrue(runtime.startTask(sessionId, "run-b"))
            runCurrent()
            val identityB = gateway.receivedRunIdentities.last()
            assertTrue(identityA.runId != identityB.runId)
            resumeSnapshotRename.countDown()
            ioDispatcher.executor.execute { snapshotPersistFinished.countDown() }
            assertTrue(
                "the captured A snapshot write must finish before inspecting its projection marker",
                snapshotPersistFinished.await(5, TimeUnit.SECONDS),
            )

            val persistedBeforeBFlush = store.load()?.sessions?.singleOrNull { it.id == sessionId }
                ?.conversationBlocks?.filterIsInstance<ConversationBlock.Text>()?.map { it.content }
            val markerBeforeBFlush = store.loadProjectionMarker(sessionId)
            assertEquals(firstTranscript, persistedBeforeBFlush)
            assertTrue(
                "the A snapshot cannot be paired with the newer B projection marker",
                markerBeforeBFlush == null || markerBeforeBFlush.runId == identityA.runId,
            )

            suspend fun awaitPersisted(
                contents: List<String>, expectedRunId: String,
            ): Pair<List<String>, SessionProjectionMarker?> =
                withContext(Dispatchers.IO) {
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    var latestContents = emptyList<String>()
                    var latestMarker: SessionProjectionMarker? = null
                    while (System.nanoTime() < deadline) {
                        val snapshot = store.load()
                        latestContents = snapshot?.sessions?.singleOrNull { it.id == sessionId }
                            ?.conversationBlocks?.filterIsInstance<ConversationBlock.Text>()
                            ?.map { it.content }.orEmpty()
                        latestMarker = store.loadProjectionMarker(sessionId)
                        if (latestContents == contents && latestMarker?.runId == expectedRunId) {
                            return@withContext latestContents to latestMarker
                        }
                        Thread.sleep(10)
                    }
                    latestContents to latestMarker
                }

            advanceTimeBy(AgentRuntime.SESSION_SAVE_DEBOUNCE_MS)
            runCurrent()
            val secondTranscript = firstTranscript + listOf("run-b", "reply:run-b")
            val secondProjection = awaitPersisted(
                secondTranscript,
                expectedRunId = identityB.runId,
            )
            assertEquals(secondTranscript, secondProjection.first)
            assertEquals(identityB.runId, secondProjection.second?.runId)
            assertEquals(identityB.requestId, secondProjection.second?.requestId)
            assertEquals(identityB.ownerEpoch, secondProjection.second?.ownerEpoch)
            assertEquals(TaskStatus.COMPLETED, secondProjection.second?.taskStatus)
        } finally {
            resumeSnapshotRename.countDown()
            runtime.shutdown()
            ioDispatcher.close()
        }
    }

    private class ControlledGateway(
        val id: Int,
        private val prefs: AgentPreferences
    ) : AgentGateway {
        override var onRequireConfirmation: (suspend (String, String, RiskAssessment) -> Boolean)? = null
        override var onReasoningEffortIgnored: (() -> Unit)? = null

        val sentPrompts = mutableListOf<String>()
        val receivedRunIdentities = mutableListOf<AgentRunIdentity>()
        val loadedHistories = mutableListOf<List<ChatMessage>>()
        var history: List<ChatMessage> = emptyList()
        var stopCount = 0
        var closeCount = 0
        var compactCount = 0
        var compactHandler: (suspend () -> Boolean)? = null
        var emitCallback: ((AgentExecutionState) -> Unit)? = null
        val emittedCallbacks = mutableListOf<(AgentExecutionState) -> Unit>()
        var sendHandler: (suspend ControlledGateway.(String, List<ConversationBlock>, (AgentExecutionState) -> Unit) -> Unit)? = null

        override suspend fun send(
            prompt: String,
            existingBlocks: List<ConversationBlock>,
            onStateUpdate: (AgentExecutionState) -> Unit
        ) {
            sentPrompts += prompt
            emitCallback = onStateUpdate
            emittedCallbacks += onStateUpdate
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

        override suspend fun send(
            identity: AgentRunIdentity,
            prompt: String,
            existingBlocks: List<ConversationBlock>,
            imageDataUrls: List<String>,
            onStateUpdate: (AgentExecutionState) -> Unit,
        ) {
            receivedRunIdentities += identity
            send(prompt, existingBlocks, imageDataUrls, onStateUpdate)
        }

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
        val marker = SessionStore(file).loadProjectionMarker(id)
        assertNotNull(marker)
        assertEquals(id, marker!!.taskId)
        assertEquals(TaskStatus.COMPLETED, marker.taskStatus)
    }

    @Test
    fun checkpointStoreTracksApprovalAndTerminalStates() = runTest {
        val checkpointFile = File(temp.root, "runtime-checkpoints.txt")
        val checkpoints = TaskCheckpointStore(checkpointFile)
        val gateway = ControlledGateway(1, AgentPreferences(FakeSharedPreferences()))
        gateway.sendHandler = { prompt, blocks, emit ->
            val approved = onRequireConfirmation!!.invoke(
                "run_shell", "echo safe", RiskAssessment(commandText = "echo safe")
            )
            if (approved) emit(AgentExecutionState(prompt = prompt, conversationBlocks = blocks, isFinished = true))
        }
        val runtime = AgentRuntime(
            sessionStore = null,
            gatewayFactory = { gateway },
            scope = backgroundScope,
            approvalCollapseMs = 0L,
            checkpointStore = checkpoints,
        )
        val id = runtime.state.value.activeSessionId
        assertTrue(runtime.startTask(id, "checkpoint"))
        runCurrent()
        val requestId = runtime.state.value.tasks.getValue(id).pendingApproval!!.requestId
        assertEquals(TaskCheckpointStatus.WAITING_APPROVAL, checkpoints.load(id)?.status)
        assertTrue(runtime.approveTask(id, requestId))
        runCurrent()
        assertEquals(TaskCheckpointStatus.COMPLETED, checkpoints.load(id)?.status)
        runtime.shutdown()
    }

    @Test
    fun startTaskPropagatesOneRunIdentityToGatewayAndDurableCheckpoint() = runTest {
        val checkpointFile = File(temp.root, "run-identity-checkpoint.txt")
        val checkpoints = TaskCheckpointStore(checkpointFile)
        val gateway = ControlledGateway(43, AgentPreferences(FakeSharedPreferences()))
        gateway.sendHandler = { prompt, blocks, emit ->
            emit(AgentExecutionState(prompt = prompt, conversationBlocks = blocks, isFinished = true))
        }
        val runtime = AgentRuntime(
            sessionStore = null,
            gatewayFactory = { gateway },
            scope = backgroundScope,
            checkpointStore = checkpoints,
            ownerEpoch = 77L,
        )
        val sessionId = runtime.state.value.activeSessionId

        assertTrue(runtime.startTask(sessionId, "identity-bound run"))
        val admission = checkpoints.load(sessionId)!!
        assertEquals(TaskCheckpointStatus.RECOVERY_REQUIRED, admission.status)
        assertTrue(admission.runId!!.isNotBlank())
        assertTrue(admission.requestId!!.isNotBlank())
        assertEquals(77L, admission.ownerEpoch)

        runCurrent()

        val sent = gateway.receivedRunIdentities.single()
        assertEquals(admission.runId, sent.runId)
        assertEquals(admission.requestId, sent.requestId)
        assertEquals(admission.ownerEpoch, sent.ownerEpoch)
        val terminal = checkpoints.load(sessionId)!!
        assertEquals(sent.runId, terminal.runId)
        assertEquals(sent.ownerEpoch, terminal.ownerEpoch)
        runtime.shutdown()
    }

    @Test
    fun blockedStartCheckpointDoesNotHoldOwnerMonitorAndKeepsAdmissionSerialized() = runTest {
        val sessionFile = File(temp.root, "blocked-start-sessions.txt")
        val blockNextSessionWrite = AtomicBoolean(false)
        val sessionWriteEntered = CountDownLatch(1)
        val releaseSessionWrite = CountDownLatch(1)
        val sessionStore = SessionStore(sessionFile) { fileName, phase ->
            if (fileName == sessionFile.name && phase == SessionStore.WritePhase.BEFORE_WRITE &&
                blockNextSessionWrite.compareAndSet(true, false)
            ) {
                sessionWriteEntered.countDown()
                check(releaseSessionWrite.await(5, TimeUnit.SECONDS)) {
                    "timed out waiting to release blocked session-store write"
                }
            }
        }
        val initial = ChatSession(id = "blocked-start-session", title = "initial")
        sessionStore.save(listOf(initial), initial.id).getOrThrow()

        val checkpointStore = TaskCheckpointStore(File(temp.root, "blocked-start-checkpoints.txt"))
        val startPreflightEntered = CountDownLatch(1)
        val gatewayCreations = AtomicInteger()
        val runtime = AgentRuntime(
            sessionStore = sessionStore,
            gatewayFactory = {
                ControlledGateway(gatewayCreations.incrementAndGet(), AgentPreferences(FakeSharedPreferences()))
            },
            scope = backgroundScope,
            checkpointStore = checkpointStore,
            maxConcurrentTasks = { 1 },
            profileSnapshotProvider = { startPreflightEntered.countDown(); readyAdmissionSnapshot() },
        )
        val firstSessionId = runtime.state.value.activeSessionId
        val secondSession = runtime.createSession("second")
        val executor = Executors.newFixedThreadPool(4)

        try {
            blockNextSessionWrite.set(true)
            val sessionWrite = executor.submit<Boolean> {
                sessionStore.save(runtime.state.value.sessions, secondSession.id).isSuccess
            }
            assertTrue(
                "the session-store writer must hold its file lock",
                sessionWriteEntered.await(5, TimeUnit.SECONDS),
            )

            val firstStart = executor.submit<Boolean> { runtime.startTask(firstSessionId, "first") }
            assertTrue(
                "the first start must reach admission before session-store I/O blocks",
                startPreflightEntered.await(5, TimeUnit.SECONDS),
            )

            val secondAttempted = CountDownLatch(1)
            val secondStart = executor.submit<Boolean> {
                secondAttempted.countDown()
                runtime.startTask(secondSession.id, "second")
            }
            assertTrue(secondAttempted.await(5, TimeUnit.SECONDS))

            val switchFinished = CountDownLatch(1)
            val switched = AtomicBoolean(false)
            executor.submit {
                switched.set(runtime.switchSession(secondSession.id))
                switchFinished.countDown()
            }
            val switchCompletedWhileCheckpointBlocked = switchFinished.await(1, TimeUnit.SECONDS)

            assertFalse("the first admission must still be waiting for the session-store lock", firstStart.isDone)
            releaseSessionWrite.countDown()
            assertTrue(sessionWrite.get(5, TimeUnit.SECONDS))
            assertTrue(firstStart.get(5, TimeUnit.SECONDS))
            assertFalse(secondStart.get(5, TimeUnit.SECONDS))
            assertTrue("session switching must stay responsive during store I/O", switchCompletedWhileCheckpointBlocked)
            assertTrue(switched.get())
            assertEquals("admission must commit against the latest owner snapshot", secondSession.id,
                runtime.state.value.activeSessionId)
            assertEquals("only the accepted start may create a gateway", 1, gatewayCreations.get())
        } finally {
            releaseSessionWrite.countDown()
            executor.shutdownNow()
            runtime.shutdown()
        }
    }

    @Test
    fun deletedSessionDuringBlockedStartClosesItsOwnedAdmissionCheckpoint() = runTest {
        val sessionFile = File(temp.root, "deleted-blocked-start-sessions.txt")
        val blockNextSessionWrite = AtomicBoolean(false)
        val sessionWriteEntered = CountDownLatch(1)
        val releaseSessionWrite = CountDownLatch(1)
        val sessionStore = SessionStore(sessionFile) { fileName, phase ->
            if (fileName == sessionFile.name && phase == SessionStore.WritePhase.BEFORE_WRITE &&
                blockNextSessionWrite.compareAndSet(true, false)
            ) {
                sessionWriteEntered.countDown()
                check(releaseSessionWrite.await(5, TimeUnit.SECONDS)) {
                    "timed out waiting to release blocked session-store write"
                }
            }
        }
        val initial = ChatSession(id = "deleted-blocked-session", title = "initial")
        sessionStore.save(listOf(initial), initial.id).getOrThrow()
        val checkpointStore = TaskCheckpointStore(File(temp.root, "deleted-blocked-checkpoints.txt"))
        val startPreflightEntered = CountDownLatch(1)
        val gatewayCreations = AtomicInteger()
        val runtime = AgentRuntime(
            sessionStore = sessionStore,
            gatewayFactory = {
                ControlledGateway(gatewayCreations.incrementAndGet(), AgentPreferences(FakeSharedPreferences()))
            },
            scope = backgroundScope,
            checkpointStore = checkpointStore,
            profileSnapshotProvider = { startPreflightEntered.countDown(); readyAdmissionSnapshot() },
        )
        val sessionId = runtime.state.value.activeSessionId
        val retainedSession = runtime.createSession("retained")
        val executor = Executors.newFixedThreadPool(3)

        try {
            blockNextSessionWrite.set(true)
            val sessionWrite = executor.submit<Boolean> {
                sessionStore.save(runtime.state.value.sessions, retainedSession.id).isSuccess
            }
            assertTrue(sessionWriteEntered.await(5, TimeUnit.SECONDS))

            val start = executor.submit<Boolean> { runtime.startTask(sessionId, "must be invalidated") }
            assertTrue(startPreflightEntered.await(5, TimeUnit.SECONDS))
            val deletionFinished = CountDownLatch(1)
            executor.submit {
                runtime.deleteSession(sessionId)
                deletionFinished.countDown()
            }
            val deletedWhileAdmissionBlocked = deletionFinished.await(1, TimeUnit.SECONDS)

            releaseSessionWrite.countDown()
            assertTrue(sessionWrite.get(5, TimeUnit.SECONDS))
            assertFalse(start.get(5, TimeUnit.SECONDS))
            assertTrue("deleting a session must not wait on blocked admission I/O", deletedWhileAdmissionBlocked)
            assertFalse(runtime.state.value.sessions.any { it.id == sessionId })
            assertEquals(0, gatewayCreations.get())
            assertEquals(TaskCheckpointStatus.CANCELLED, checkpointStore.load(sessionId)?.status)
        } finally {
            releaseSessionWrite.countDown()
            executor.shutdownNow()
            runtime.shutdown()
        }
    }

    @Test
    fun checkpointStoreTracksFailureAsFailed() = runTest {
        val checkpointFile = File(temp.root, "failed-checkpoints.txt")
        val checkpoints = TaskCheckpointStore(checkpointFile)
        val gateway = ControlledGateway(3, AgentPreferences(FakeSharedPreferences()))
        gateway.sendHandler = { prompt, blocks, emit ->
            emit(AgentExecutionState(
                prompt = prompt,
                conversationBlocks = blocks,
                isFinished = true,
                errorMessage = "upstream failure"
            ))
        }
        val runtime = AgentRuntime(
            sessionStore = null,
            gatewayFactory = { gateway },
            scope = backgroundScope,
            checkpointStore = checkpoints,
        )
        val id = runtime.state.value.activeSessionId
        assertTrue(runtime.startTask(id, "failed checkpoint"))
        runCurrent()
        assertEquals(TaskCheckpointStatus.FAILED, checkpoints.load(id)?.status)
        runtime.shutdown()
    }

    @Test
    fun checkpointStoreTracksCancellation() = runTest {
        val checkpointFile = File(temp.root, "cancel-checkpoints.txt")
        val checkpoints = TaskCheckpointStore(checkpointFile)
        val gateway = ControlledGateway(2, AgentPreferences(FakeSharedPreferences()))
        val hold = CompletableDeferred<Unit>()
        gateway.sendHandler = { _, _, _ -> hold.await() }
        val runtime = AgentRuntime(
            sessionStore = null,
            gatewayFactory = { gateway },
            scope = backgroundScope,
            checkpointStore = checkpoints,
        )
        val id = runtime.state.value.activeSessionId
        assertTrue(runtime.startTask(id, "cancel checkpoint"))
        runCurrent()
        val runningRequestId = checkpoints.load(id)?.requestId
        assertNotNull(runningRequestId)
        runtime.stopTask(id)
        runCurrent()
        assertEquals(TaskCheckpointStatus.CANCELLED, checkpoints.load(id)?.status)
        assertEquals(runningRequestId, checkpoints.load(id)?.requestId)
        runtime.shutdown()
    }

    @Test
    fun lateCallbackFromPreviousRunCannotReplaceCurrentCheckpoint() = runTest {
        val checkpoints = TaskCheckpointStore(File(temp.root, "late-callback-checkpoints.txt"))
        val gateway = ControlledGateway(88, AgentPreferences(FakeSharedPreferences()))
        val firstGate = CompletableDeferred<Unit>()
        var sends = 0
        gateway.sendHandler = { prompt, blocks, emit ->
            if (sends++ == 0) firstGate.await()
            else emit(AgentExecutionState(prompt = prompt, conversationBlocks = blocks, isFinished = true))
        }
        val runtime = AgentRuntime(
            sessionStore = null,
            gatewayFactory = { gateway },
            scope = backgroundScope,
            checkpointStore = checkpoints,
            ownerEpoch = 91L,
        )
        val id = runtime.state.value.activeSessionId

        assertTrue(runtime.startTask(id, "first run"))
        runCurrent()
        val oldCallback = gateway.emittedCallbacks.first()
        runtime.stopTask(id)
        runCurrent()
        val cancelledCheckpoint = checkpoints.load(id)!!
        assertEquals(TaskCheckpointStatus.CANCELLED, cancelledCheckpoint.status)

        assertTrue(runtime.startTask(id, "second run"))
        runCurrent()
        val currentCheckpoint = checkpoints.load(id)!!
        assertEquals(TaskCheckpointStatus.COMPLETED, currentCheckpoint.status)
        assertTrue(currentCheckpoint.runId != cancelledCheckpoint.runId)

        oldCallback(AgentExecutionState(
            prompt = "first run",
            isFinished = true,
            errorMessage = "stale callback",
        ))
        runCurrent()

        assertEquals(currentCheckpoint, checkpoints.load(id))
        assertEquals(TaskStatus.COMPLETED, runtime.state.value.sessions.single { it.id == id }.taskStatus)
        runtime.shutdown()
    }

    @Test
    fun checkpointWriteFailureRejectsTaskBeforeAnySideEffect() = runTest {
        val checkpointPath = File(temp.root, "checkpoint-directory")
        assertTrue(checkpointPath.mkdir())
        val checkpoints = TaskCheckpointStore(checkpointPath)
        val sideEffects = AtomicInteger()
        val gateway = ControlledGateway(4, AgentPreferences(FakeSharedPreferences()))
        gateway.sendHandler = { _, _, _ -> sideEffects.incrementAndGet() }
        val runtime = AgentRuntime(
            sessionStore = null,
            gatewayFactory = { gateway },
            scope = backgroundScope,
            checkpointStore = checkpoints,
        )
        val id = runtime.state.value.activeSessionId

        assertFalse(runtime.startTask(id, "fail closed when recovery marker cannot be saved"))
        runCurrent()
        assertEquals(0, sideEffects.get())
        assertFalse(runtime.state.value.hasActiveTasks)
        runtime.shutdown()
    }

    @Test
    fun failedCheckpointPreflightDoesNotConsumeOwnerModelOptIn() = runTest {
        val checkpointPath = File(temp.root, "owner-checkpoint-directory")
        assertTrue(checkpointPath.mkdir())
        val checkpointStore = TaskCheckpointStore(checkpointPath)
        val gateway = ControlledGateway(5, AgentPreferences(FakeSharedPreferences()))
        val runtime = AgentRuntime(
            sessionStore = null,
            gatewayFactory = { gateway },
            scope = backgroundScope,
            checkpointStore = checkpointStore,
        )
        val permit = TaskModelOptIn(setOf("fixture"))
        val id = runtime.state.value.activeSessionId

        assertFalse(runtime.startTaskWithModels(id, "preflight fails", permit))
        assertTrue(checkpointPath.delete())
        assertTrue(runtime.startTaskWithModels(id, "preflight retry", permit))
        runCurrent()
        runtime.stopTask(id)
        runtime.shutdown()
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
    fun cancellingAQueuedRetryCannotLetNewWorkOvertakeGatewayCleanup() = runTest {
        for (compact in listOf(false, true)) {
            val cleaningUp = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val gateway = ControlledGateway(1, AgentPreferences(FakeSharedPreferences()))
            gateway.sendHandler = { prompt, blocks, emit ->
                if (prompt == "first") {
                    try {
                        kotlinx.coroutines.awaitCancellation()
                    } finally {
                        withContext(NonCancellable) {
                            cleaningUp.complete(Unit)
                            release.await()
                        }
                    }
                } else {
                    emit(AgentExecutionState(prompt = prompt, conversationBlocks = blocks, isFinished = true))
                }
            }
            val runtime = AgentRuntime(null, { gateway }, scope = backgroundScope)
            val id = runtime.state.value.activeSessionId
            assertTrue(runtime.startTask(id, "first"))
            runCurrent()
            runtime.stopTask(id)
            cleaningUp.await()
            try {
                assertTrue(runtime.startTask(id, "queued"))
                // Exercise both cancellation before dispatch and cancellation while waiting.
                if (!compact) runCurrent()
                runtime.stopTask(id)
                runCurrent()
                val compaction = if (compact) async { runtime.compactSession(id) } else null
                if (!compact) assertTrue(runtime.startTask(id, "last"))
                runCurrent()
                assertEquals("first send still owns the gateway", listOf("first"), gateway.sentPrompts)
                assertEquals(1, gateway.loadedHistories.size)
                assertEquals(0, gateway.compactCount)
                release.complete(Unit)
                runCurrent()
                if (compact) {
                    assertTrue(compaction!!.await())
                    assertEquals(1, gateway.compactCount)
                } else {
                    assertEquals(listOf("first", "last"), gateway.sentPrompts)
                    assertEquals(TaskStatus.COMPLETED, runtime.state.value.activeSession.taskStatus)
                }
            } finally {
                release.complete(Unit)
                runtime.shutdown()
            }
        }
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
    fun restartWarnsOnlyForTheMatchingRequestAndNeverReplaysOrRestoresApproval() = runTest {
        val sessions = SessionStore(File(temp.root, "sessions.txt"))
        val file = File(temp.root, "checkpoints.tsv")
        val checkpoints = TaskCheckpointStore(file)
        val user = ConversationBlock.Text("turn-1", "user prompt", isUser = true)
        val first = ChatSession(id = "first", taskStatus = TaskStatus.WAITING_APPROVAL,
            conversationBlocks = listOf(user))
        val moreRecent = first.copy(id = "newer", conversationBlocks = listOf(user, user.copy(id = "turn-2")))
        val confirmed = first.copy(id = "done", taskStatus = TaskStatus.COMPLETED)
        val other = first.copy(id = "other")
        sessions.save(listOf(first, moreRecent, confirmed, other), "newer").getOrThrow()
        for (id in listOf(first.id, moreRecent.id, confirmed.id)) {
            checkpoints.save(id, TaskCheckpointStatus.RECOVERY_REQUIRED, cursor = 7L,
                requestId = user.id, detailCode = "tool_result_unknown").getOrThrow()
        }
        fun restore() = AgentRuntime(sessions, { error("restore must not create a gateway") },
            scope = backgroundScope, checkpointStore = TaskCheckpointStore(file))
        val runtime = restore()
        runCurrent()
        val snapshot = runtime.state.value
        assertFalse(snapshot.hasActiveTasks)
        assertNull(snapshot.activeTask.agentState.errorMessage)
        assertNull(snapshot.tasks[other.id]?.agentState?.errorMessage)
        assertNull(snapshot.tasks[confirmed.id]?.agentState?.errorMessage)
        assertEquals(TaskStatus.COMPLETED, snapshot.sessions.single { it.id == confirmed.id }.taskStatus)
        assertTrue(runtime.openHistorySession(first.id))
        val restored = runtime.state.value
        assertEquals(TaskStatus.INTERRUPTED, restored.activeSession.taskStatus)
        assertTrue(restored.activeTask.agentState.errorMessage.orEmpty().contains("核对"))
        assertNull(restored.activeTask.pendingApproval)
        assertFalse(runtime.approveTask(first.id, user.id))
        assertFalse(restored.hasActiveTasks)
        runtime.shutdown()

        file.writeText("truncated")
        val damaged = restore()
        assertEquals(TaskStatus.INTERRUPTED, damaged.state.value.activeSession.taskStatus)
        assertFalse(damaged.state.value.hasActiveTasks)
        assertNull(damaged.state.value.activeTask.agentState.errorMessage)
        damaged.shutdown()
    }

    @Test
    fun restartWarnsWhenApprovalCheckpointCouldPrecedeSessionSnapshot() = runTest {
        val sessionFile = File(temp.root, "approval-race-sessions.txt")
        val checkpointFile = File(temp.root, "approval-race-checkpoints.txt")
        val sessionStore = SessionStore(sessionFile)
        val session = ChatSession(
            id = "approval-race",
            taskStatus = TaskStatus.WAITING_APPROVAL,
            conversationBlocks = listOf(ConversationBlock.Text("turn-1", "run risky tool", isUser = true)),
        )
        sessionStore.save(listOf(session), session.id).getOrThrow()
        TaskCheckpointStore(checkpointFile).save(
            session.id,
            TaskCheckpointStatus.WAITING_APPROVAL,
            requestId = "approval-request",
            toolName = "run_shell",
            detailCode = "owner_review",
        ).getOrThrow()

        val runtime = AgentRuntime(
            sessionStore,
            { error("recovery must not create a gateway") },
            scope = backgroundScope,
            checkpointStore = TaskCheckpointStore(checkpointFile),
        )
        runCurrent()

        assertEquals(TaskStatus.INTERRUPTED, runtime.state.value.activeSession.taskStatus)
        assertTrue(runtime.state.value.activeTask.agentState.errorMessage.orEmpty().contains("核对"))
        assertNull(runtime.state.value.activeTask.pendingApproval)
        runtime.shutdown()
    }

    @Test
    fun restartWarnsWhenTerminalCheckpointPrecedesSessionSnapshot() = runTest {
        val sessionFile = File(temp.root, "terminal-race-sessions.txt")
        val checkpointFile = File(temp.root, "terminal-race-checkpoints.txt")
        val sessionStore = SessionStore(sessionFile)
        val session = ChatSession(
            id = "terminal-race",
            taskStatus = TaskStatus.IDLE,
            conversationBlocks = listOf(ConversationBlock.Text("turn-1", "old snapshot", isUser = true)),
        )
        sessionStore.save(listOf(session), session.id).getOrThrow()
        TaskCheckpointStore(checkpointFile).save(
            session.id,
            TaskCheckpointStatus.COMPLETED,
            cursor = 1L,
            requestId = "turn-1",
            detailCode = "completed",
        ).getOrThrow()

        val runtime = AgentRuntime(
            sessionStore,
            { error("recovery must not create a gateway") },
            scope = backgroundScope,
            checkpointStore = TaskCheckpointStore(checkpointFile),
        )
        runCurrent()

        assertEquals(TaskStatus.INTERRUPTED, runtime.state.value.activeSession.taskStatus)
        assertTrue(runtime.state.value.activeTask.agentState.errorMessage.orEmpty().contains("核对"))
        runtime.shutdown()
    }

    @Test
    fun unknownToolCheckpointDoesNotOverrideTerminalSnapshotsOrIncompleteEvidence() = runTest {
        val sessionFile = File(temp.root, "unknown-checkpoint-boundaries-sessions.txt")
        val checkpointFile = File(temp.root, "unknown-checkpoint-boundaries-checkpoints.txt")
        val sessionStore = SessionStore(sessionFile)
        val userBlock = ConversationBlock.Text("old-turn", "previous request", isUser = true)
        val terminalSessions = listOf(
            ChatSession(id = "completed-session", taskStatus = TaskStatus.COMPLETED, conversationBlocks = listOf(userBlock)),
            ChatSession(id = "failed-session", taskStatus = TaskStatus.FAILED, conversationBlocks = listOf(userBlock)),
            ChatSession(id = "cancelled-session", taskStatus = TaskStatus.CANCELLED, conversationBlocks = listOf(userBlock)),
        )
        val matchingFailedSession = ChatSession(
            id = "matching-failed-session",
            taskStatus = TaskStatus.FAILED,
            conversationBlocks = listOf(userBlock),
        )
        val incompleteEvidenceSessions = listOf(
            ChatSession(id = "zero-cursor", taskStatus = TaskStatus.IDLE, conversationBlocks = listOf(userBlock)),
            ChatSession(id = "blank-request", taskStatus = TaskStatus.IDLE, conversationBlocks = listOf(userBlock)),
            ChatSession(id = "wrong-detail", taskStatus = TaskStatus.IDLE, conversationBlocks = listOf(userBlock)),
        )
        val allSessions = terminalSessions + matchingFailedSession + incompleteEvidenceSessions
        sessionStore.save(allSessions, terminalSessions.first().id).getOrThrow()
        val checkpoints = TaskCheckpointStore(checkpointFile)
        for (session in terminalSessions) {
            checkpoints.save(
                session.id,
                TaskCheckpointStatus.RECOVERY_REQUIRED,
                cursor = 4L,
                requestId = "new-turn",
                detailCode = "tool_result_unknown",
            ).getOrThrow()
        }
        checkpoints.save(
            matchingFailedSession.id,
            TaskCheckpointStatus.RECOVERY_REQUIRED,
            cursor = 4L,
            requestId = userBlock.id,
            detailCode = "tool_result_unknown",
        ).getOrThrow()
        checkpoints.save(
            "zero-cursor",
            TaskCheckpointStatus.RECOVERY_REQUIRED,
            cursor = 0L,
            requestId = "new-turn",
            detailCode = "tool_result_unknown",
        ).getOrThrow()
        checkpoints.save(
            "blank-request",
            TaskCheckpointStatus.RECOVERY_REQUIRED,
            cursor = 4L,
            // A missing request id is valid storage but incomplete recovery evidence;
            // whitespace is rejected by TaskCheckpointStore's bounded-id contract.
            requestId = null,
            detailCode = "tool_result_unknown",
        ).getOrThrow()
        checkpoints.save(
            "wrong-detail",
            TaskCheckpointStatus.RECOVERY_REQUIRED,
            cursor = 4L,
            requestId = "new-turn",
            detailCode = "tool_failed",
        ).getOrThrow()

        val gatewayCreations = AtomicInteger()
        val runtime = AgentRuntime(
            sessionStore,
            {
                gatewayCreations.incrementAndGet()
                error("restoring checkpoints must not create a gateway")
            },
            scope = backgroundScope,
            checkpointStore = TaskCheckpointStore(checkpointFile),
        )
        runCurrent()

        for (session in allSessions) {
            if (session.id == matchingFailedSession.id) continue
            val restored = runtime.state.value.sessions.single { it.id == session.id }
            assertEquals(session.id, session.taskStatus, restored.taskStatus)
            assertEquals(session.id, session.conversationBlocks, restored.conversationBlocks)
            assertNull(session.id, runtime.state.value.tasks[session.id]?.agentState?.errorMessage)
        }
        val matched = runtime.state.value.sessions.single { it.id == matchingFailedSession.id }
        assertEquals(TaskStatus.INTERRUPTED, matched.taskStatus)
        assertTrue(runtime.state.value.tasks[matched.id]?.agentState?.errorMessage.orEmpty().contains("核对"))
        assertFalse(runtime.state.value.hasActiveTasks)
        assertEquals(0, gatewayCreations.get())
        runtime.shutdown()
    }

    @Test
    fun fullCheckpointIndexReclaimsOnlyDurablyProjectedTerminalEvidence() = runTest {
        val sessionFile = File(temp.root, "projected-terminal-sessions.txt")
        val checkpointFile = File(temp.root, "projected-terminal-checkpoints.txt")
        val sessionStore = SessionStore(sessionFile)
        val checkpoints = TaskCheckpointStore(checkpointFile)
        val now = System.currentTimeMillis()
        val projectedTerminalId = "projected-terminal"
        val approvalId = "pending-approval"
        val newSessionId = "new-task"
        val sessions = buildList {
            add(ChatSession(id = projectedTerminalId, createdAt = now, taskStatus = TaskStatus.COMPLETED))
            add(ChatSession(id = approvalId, createdAt = now, taskStatus = TaskStatus.WAITING_APPROVAL))
            repeat(254) { index ->
                add(ChatSession(id = "unknown-$index", createdAt = now, taskStatus = TaskStatus.INTERRUPTED))
            }
            add(ChatSession(id = newSessionId, createdAt = now))
        }
        sessionStore.save(sessions, newSessionId).getOrThrow()
        checkpoints.save(projectedTerminalId, TaskCheckpointStatus.COMPLETED, cursor = 1L,
            detailCode = "completed").getOrThrow()
        checkpoints.save(approvalId, TaskCheckpointStatus.WAITING_APPROVAL, cursor = 1L,
            requestId = "approval-request", toolName = "calendar", detailCode = "owner_review").getOrThrow()
        repeat(254) { index ->
            checkpoints.save("unknown-$index", TaskCheckpointStatus.RECOVERY_REQUIRED, cursor = 1L,
                requestId = "request-$index", detailCode = "tool_result_unknown").getOrThrow()
        }

        val gatewayCreations = AtomicInteger()
        val gateway = ControlledGateway(42, AgentPreferences(FakeSharedPreferences()))
        gateway.sendHandler = { prompt, blocks, emit ->
            emit(AgentExecutionState(prompt = prompt, conversationBlocks = blocks, isFinished = true))
        }
        val runtime = AgentRuntime(
            sessionStore = sessionStore,
            gatewayFactory = {
                gatewayCreations.incrementAndGet()
                gateway
            },
            scope = backgroundScope,
            checkpointStore = checkpoints,
        )
        runCurrent()

        assertTrue(runtime.startTask(newSessionId, "safe capacity reuse"))
        runCurrent()
        assertEquals(1, gatewayCreations.get())
        assertEquals(256, checkpoints.loadAll().size)
        assertNull(checkpoints.load(projectedTerminalId))
        assertEquals(TaskCheckpointStatus.WAITING_APPROVAL, checkpoints.load(approvalId)?.status)
        assertEquals(TaskCheckpointStatus.RECOVERY_REQUIRED, checkpoints.load("unknown-0")?.status)
        assertEquals(TaskCheckpointStatus.COMPLETED, checkpoints.load(newSessionId)?.status)
        runtime.shutdown()
    }

    @Test
    fun fullCheckpointIndexPreservesUnsettledEvidenceAndDoesNotCreateGateway() = runTest {
        val checkpointFile = File(temp.root, "full-unsettled-checkpoints.txt")
        val checkpoints = TaskCheckpointStore(checkpointFile)
        repeat(256) { index ->
            checkpoints.save(
                "unknown-$index",
                TaskCheckpointStatus.RECOVERY_REQUIRED,
                cursor = 1L,
                requestId = "request-$index",
                detailCode = "tool_result_unknown",
            ).getOrThrow()
        }
        val gatewayCreations = AtomicInteger()
        val runtime = AgentRuntime(
            sessionStore = SessionStore(File(temp.root, "full-unsettled-sessions.txt")),
            gatewayFactory = {
                gatewayCreations.incrementAndGet()
                error("a full unresolved index must block before gateway creation")
            },
            scope = backgroundScope,
            checkpointStore = checkpoints,
        )

        runCurrent()
        val sessionId = runtime.state.value.activeSessionId
        assertFalse(runtime.startTask(sessionId, "must remain blocked"))
        assertEquals(0, gatewayCreations.get())
        assertTrue(runtime.state.value.tasks[sessionId]?.agentState?.errorMessage.orEmpty().contains("容量"))
        assertEquals(256, checkpoints.loadAll().size)
        assertEquals(TaskCheckpointStatus.RECOVERY_REQUIRED, checkpoints.load("unknown-0")?.status)
        assertNull(checkpoints.load(sessionId))
        runtime.shutdown()
    }

    @Test
    fun interruptedTurnBeforeSessionDebounceIsMarkedUnknownAndNeverReplayed() = runTest {
        val sessionFile = File(temp.root, "debounce-crash-sessions.txt")
        val checkpointFile = File(temp.root, "debounce-crash-checkpoints.txt")
        val sessionStore = SessionStore(sessionFile)
        val session = ChatSession(id = "debounce-crash", taskStatus = TaskStatus.IDLE,
            conversationBlocks = listOf(ConversationBlock.Text("welcome", "ready")))
        sessionStore.save(listOf(session), session.id).getOrThrow()
        val checkpoints = TaskCheckpointStore(checkpointFile)
        val sideEffects = AtomicInteger()
        val holdAfterEffect = CompletableDeferred<Unit>()
        val gateway = ControlledGateway(41, AgentPreferences(FakeSharedPreferences()))
        gateway.sendHandler = { _, _, _ ->
            sideEffects.incrementAndGet()
            holdAfterEffect.await()
        }
        val runtime = AgentRuntime(sessionStore, { gateway }, scope = backgroundScope,
            checkpointStore = checkpoints)

        assertTrue(runtime.startTask(session.id, "write before snapshot debounce"))
        runCurrent()

        assertEquals("simulated external side effect completed", 1, sideEffects.get())
        assertEquals("the session snapshot is still the pre-turn version", TaskStatus.IDLE,
            SessionStore(sessionFile).load()!!.sessions.single().taskStatus)
        assertEquals("the user turn has not reached the debounced session snapshot", listOf("welcome"),
            SessionStore(sessionFile).load()!!.sessions.single().conversationBlocks.map { it.id })
        assertEquals("execution_in_progress", checkpoints.load(session.id)?.detailCode)
        assertEquals(TaskCheckpointStatus.RECOVERY_REQUIRED, checkpoints.load(session.id)?.status)

        val reopened = AgentRuntime(sessionStore, { error("startup must not replay a tool") },
            scope = backgroundScope, checkpointStore = TaskCheckpointStore(checkpointFile))
        runCurrent()
        assertFalse(reopened.state.value.hasActiveTasks)
        assertTrue(reopened.state.value.activeTask.agentState.errorMessage.orEmpty().contains("核对"))
        assertEquals("recovery must not repeat the completed side effect", 1, sideEffects.get())
        reopened.shutdown()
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

    @Test
    fun taskOnlyNotificationDoesNotAdvertiseTheWebConsoleWhenCountsAreHidden() {
        assertEquals(
            "KRONO 后台任务运行中",
            RuntimeNotificationText.title(
                runningCount = 1,
                waitingCount = 0,
                showTaskCounts = false,
                consoleRequested = false,
            ),
        )
    }
}

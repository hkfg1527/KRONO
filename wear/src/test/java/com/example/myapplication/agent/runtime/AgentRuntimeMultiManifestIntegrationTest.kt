package com.example.myapplication.agent.runtime

import com.example.myapplication.agent.AgentExecutionState
import com.example.myapplication.agent.AgentGateway
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.ToolCall
import com.example.myapplication.agent.ToolDefinition
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.agent.session.SessionStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class AgentRuntimeMultiManifestIntegrationTest {
    @get:Rule
    val temp = TemporaryFolder()

    private class HangingGateway(private val finishNormally: Boolean = false) : AgentGateway {
        override var onRequireConfirmation: (suspend (String, String, RiskAssessment) -> Boolean)? = null
        override var onReasoningEffortIgnored: (() -> Unit)? = null
        private val hold = CompletableDeferred<Unit>()
        private val calls = listOf(
            ToolCall("model-a", "fs_write", "{}"),
            ToolCall("model-b", "set_alarm", "{}"),
        )

        override suspend fun send(
            prompt: String,
            existingBlocks: List<ConversationBlock>,
            onStateUpdate: (AgentExecutionState) -> Unit,
        ) {
            if (finishNormally) {
                onStateUpdate(
                    AgentExecutionState(
                        prompt = prompt,
                        conversationBlocks = existingBlocks,
                        isFinished = true,
                    ),
                )
                return
            }
            onStateUpdate(
                AgentExecutionState(
                    prompt = prompt,
                    conversationBlocks = existingBlocks,
                    activeToolCalls = calls,
                    isExecutingTool = true,
                    isThinking = true,
                ),
            )
            hold.await()
        }

        override suspend fun send(
            identity: AgentRunIdentity,
            prompt: String,
            existingBlocks: List<ConversationBlock>,
            imageDataUrls: List<String>,
            onStateUpdate: (AgentExecutionState) -> Unit,
            onInvocationObservation: (InvocationObservation) -> Unit,
        ) {
        calls.forEachIndexed { index, call ->
                onInvocationObservation(
                    InvocationObservation(
                        runId = identity.runId,
                        requestId = identity.requestId,
                        ownerEpoch = identity.ownerEpoch,
                        invocationId = "durable-${call.id}",
                        toolName = call.name,
                        phase = InvocationObservation.Phase.REQUESTED,
                    harnessStoreCursor = 21L + index,
                    ),
                )
            }
            send(prompt, existingBlocks, onStateUpdate)
        }

        override fun stop() = Unit
        override fun clearSession() = Unit
        override fun loadSession(history: List<ChatMessage>) = Unit
        override fun snapshotHistory(): List<ChatMessage> = emptyList()
        override fun updatePreferences(update: (AgentPreferences) -> Unit) = Unit
        override fun registeredTools(): List<ToolDefinition> = emptyList()
        override fun clearLongTermMemory() = Unit
        override fun memoryFactCount(): Int = 0
    }

    @Test
    fun multipleUnresolvedToolsPersistManifestReferenceWithoutChoosingOneInvocation() = runTest {
        val store = TaskCheckpointStore(File(temp.root, "multi.tsv"))
        val manifestStore = UnresolvedInvocationManifestStore(File(temp.root, "manifests.tsv"))
        val runtime = AgentRuntime(
            sessionStore = null,
            gatewayFactory = { HangingGateway() },
            scope = backgroundScope,
            checkpointStore = store,
            unresolvedInvocationManifestStore = manifestStore,
            ownerEpoch = 11L,
        )
        val sessionId = runtime.state.value.activeSessionId

        runtime.startTask(sessionId, "two tools")
        runCurrent()
        runtime.stopTask(sessionId)
        runCurrent()

        val checkpoint = store.load(sessionId)!!
        assertEquals(TaskCheckpointStatus.RECOVERY_REQUIRED, checkpoint.status)
        assertEquals("multiple_tool_results_unknown", checkpoint.detailCode)
        assertNotNull(checkpoint.manifestRef)
        assertEquals(null, checkpoint.invocationId)
        // The runtime's run/request IDs are intentionally opaque. Recompute the
        // expected hash after loading them from the durable checkpoint contract.
        val identityManifest = UnresolvedInvocationManifest.create(
            listOf(
                UnresolvedInvocation(checkpoint.runId!!, checkpoint.requestId!!, checkpoint.ownerEpoch,
                    "durable-model-a", "fs_write", InvocationObservationPhase.REQUESTED, 21L),
                UnresolvedInvocation(checkpoint.runId!!, checkpoint.requestId!!, checkpoint.ownerEpoch,
                    "durable-model-b", "set_alarm", InvocationObservationPhase.REQUESTED, 22L),
            ),
        )
        assertEquals(identityManifest.manifestRef, checkpoint.manifestRef)
        val reopenedManifest = UnresolvedInvocationManifestStore(File(temp.root, "manifests.tsv"))
            .load(checkpoint.manifestRef!!).getOrThrow()
        assertNotNull(reopenedManifest)
        assertEquals(identityManifest.manifestRef, reopenedManifest?.manifestRef)
        assertEquals(identityManifest.runId, reopenedManifest?.runId)
        assertEquals(identityManifest.requestId, reopenedManifest?.requestId)
        assertEquals(identityManifest.ownerEpoch, reopenedManifest?.ownerEpoch)
        assertEquals(identityManifest.entries, reopenedManifest?.entries)
        runtime.shutdown()
    }

    @Test
    fun startupTreatsMultipleManifestAsUnknownAndNeverReplays() = runTest {
        val sessions = SessionStore(File(temp.root, "sessions.txt"))
        val checkpoints = TaskCheckpointStore(File(temp.root, "recovery.tsv"))
        val manifests = UnresolvedInvocationManifestStore(File(temp.root, "recovery-manifests.tsv"))
        val session = ChatSession(
            id = "multi-recovery",
            taskStatus = TaskStatus.IDLE,
            conversationBlocks = listOf(ConversationBlock.Text("old", "previous", isUser = true)),
        )
        sessions.save(listOf(session), session.id).getOrThrow()
        val manifest = UnresolvedInvocationManifest.create(
            listOf(
                UnresolvedInvocation("run-recovery", "new-turn", 7L, "inv-a", "fs_write",
                    InvocationObservationPhase.REQUESTED, 31L),
                UnresolvedInvocation("run-recovery", "new-turn", 7L, "inv-b", "set_alarm",
                    InvocationObservationPhase.REQUESTED, 32L),
            ),
        )
        manifests.persist(manifest).getOrThrow()
        checkpoints.save(
            TaskCheckpoint(
                taskId = session.id,
                status = TaskCheckpointStatus.RECOVERY_REQUIRED,
                cursor = 3L,
                requestId = "new-turn",
                detailCode = "multiple_tool_results_unknown",
                updatedAtMs = 1L,
                runId = "run-recovery",
                ownerEpoch = 7L,
                manifestRef = manifest.manifestRef,
            ),
        ).getOrThrow()

        val gatewayCreations = AtomicInteger()
        val runtime = AgentRuntime(
            sessionStore = sessions,
            gatewayFactory = {
                gatewayCreations.incrementAndGet()
                error("recovery must not create gateway")
            },
            scope = backgroundScope,
            checkpointStore = checkpoints,
            unresolvedInvocationManifestStore = manifests,
        )
        assertEquals(TaskStatus.INTERRUPTED, runtime.state.value.activeSession.taskStatus)
        assertEquals(0, gatewayCreations.get())
        runtime.shutdown()
    }

    @Test
    fun deletingOwnerSessionRemovesTheManifestBodyAfterCheckpointWrite() = runTest {
        val checkpoints = TaskCheckpointStore(File(temp.root, "delete.tsv"))
        val manifests = UnresolvedInvocationManifestStore(File(temp.root, "delete-manifests.tsv"))
        val runtime = AgentRuntime(
            sessionStore = null,
            gatewayFactory = { HangingGateway() },
            scope = backgroundScope,
            checkpointStore = checkpoints,
            unresolvedInvocationManifestStore = manifests,
            ownerEpoch = 13L,
        )
        val sessionId = runtime.state.value.activeSessionId
        runtime.startTask(sessionId, "two tools")
        runCurrent()
        runtime.stopTask(sessionId)
        runCurrent()
        val manifestRef = checkpoints.load(sessionId)?.manifestRef
        assertNotNull(manifestRef)
        assertNotNull(manifests.load(manifestRef!!).getOrThrow())

        runtime.deleteSession(sessionId)
        assertEquals(null, manifests.load(manifestRef).getOrThrow())
        runtime.shutdown()
    }

    @Test
    fun deletingAfterRetryRemovesManifestFromOlderRunCheckpoint() = runTest {
        val checkpoints = TaskCheckpointStore(File(temp.root, "retry.tsv"))
        val manifests = UnresolvedInvocationManifestStore(File(temp.root, "retry-manifests.tsv"))
        val runtime = AgentRuntime(
            sessionStore = null,
            gatewayFactory = { HangingGateway() },
            scope = backgroundScope,
            checkpointStore = checkpoints,
            unresolvedInvocationManifestStore = manifests,
            ownerEpoch = 17L,
        )
        val sessionId = runtime.state.value.activeSessionId
        runtime.startTask(sessionId, "first run")
        runCurrent()
        runtime.stopTask(sessionId)
        runCurrent()
        val oldRef = checkpoints.loadAll().first { it.taskId == sessionId }.manifestRef
        assertNotNull(oldRef)

        runtime.startTask(sessionId, "retry run")
        runCurrent()
        runtime.deleteSession(sessionId)
        assertEquals(null, manifests.load(oldRef!!).getOrThrow())
        runtime.shutdown()
    }

    @Test
    fun retryRetainsOlderManifestUntilTheSessionIsDeleted() = runTest {
        val checkpoints = TaskCheckpointStore(File(temp.root, "retry-retain.tsv"))
        val manifests = UnresolvedInvocationManifestStore(File(temp.root, "retry-retain-manifests.tsv"))
        val runtime = AgentRuntime(
            sessionStore = null,
            gatewayFactory = { HangingGateway() },
            scope = backgroundScope,
            checkpointStore = checkpoints,
            unresolvedInvocationManifestStore = manifests,
            ownerEpoch = 18L,
        )
        val sessionId = runtime.state.value.activeSessionId

        runtime.startTask(sessionId, "first run")
        runCurrent()
        runtime.stopTask(sessionId)
        runCurrent()
        val oldRef = checkpoints.loadAll().first { it.taskId == sessionId }.manifestRef
        assertNotNull(oldRef)
        assertNotNull(manifests.load(oldRef!!).getOrThrow())

        // A retry creates a new owner row. The previous body remains available as
        // conservative recovery evidence until the session is explicitly deleted;
        // automatic cross-file GC is intentionally not enabled.
        runtime.startTask(sessionId, "retry run")
        runCurrent()
        assertNotNull(manifests.load(oldRef).getOrThrow())

        runtime.deleteSession(sessionId)
        assertEquals(null, manifests.load(oldRef).getOrThrow())
        runtime.shutdown()
    }

    @Test
    fun manifestWriteFailureDoesNotPublishDanglingCheckpointReference() = runTest {
        val checkpoints = TaskCheckpointStore(File(temp.root, "failed-manifest.tsv"))
        val manifests = UnresolvedInvocationManifestStore(
            File(temp.root, "failed-manifest-body.tsv"), maxManifests = 1,
        )
        manifests.persist(
            UnresolvedInvocationManifest.create(
                listOf(
                    UnresolvedInvocation("occupied-run", "occupied-request", 1L, "occupied-inv",
                        "fs_write", InvocationObservationPhase.REQUESTED, 1L),
                ),
            ),
        ).getOrThrow()
        val runtime = AgentRuntime(
            sessionStore = null,
            gatewayFactory = { HangingGateway() },
            scope = backgroundScope,
            checkpointStore = checkpoints,
            unresolvedInvocationManifestStore = manifests,
            ownerEpoch = 19L,
        )
        val sessionId = runtime.state.value.activeSessionId
        runtime.startTask(sessionId, "capacity failure")
        runCurrent()
        runtime.stopTask(sessionId)
        runCurrent()

        val checkpoint = checkpoints.load(sessionId)!!
        assertEquals(TaskCheckpointStatus.RECOVERY_REQUIRED, checkpoint.status)
        assertEquals("multiple_tool_results_unknown", checkpoint.detailCode)
        assertEquals(null, checkpoint.manifestRef)
        runtime.shutdown()
    }

    @Test
    fun unavailableManifestStoreDoesNotPublishDanglingCheckpointReference() = runTest {
        val checkpoints = TaskCheckpointStore(File(temp.root, "missing-manifest-store.tsv"))
        val runtime = AgentRuntime(
            sessionStore = null,
            gatewayFactory = { HangingGateway() },
            scope = backgroundScope,
            checkpointStore = checkpoints,
            ownerEpoch = 23L,
        )
        val sessionId = runtime.state.value.activeSessionId

        runtime.startTask(sessionId, "manifest store unavailable")
        runCurrent()
        runtime.stopTask(sessionId)
        runCurrent()

        val checkpoint = checkpoints.load(sessionId)!!
        assertEquals(TaskCheckpointStatus.RECOVERY_REQUIRED, checkpoint.status)
        assertEquals("multiple_tool_results_unknown", checkpoint.detailCode)
        assertEquals(null, checkpoint.manifestRef)
        runtime.shutdown()
    }

    @Test
    fun unavailableManifestStoreKeepsNormalTerminalUnknownCheckpointWithoutReference() = runTest {
        val checkpoints = TaskCheckpointStore(File(temp.root, "normal-missing-manifest-store.tsv"))
        val runtime = AgentRuntime(
            sessionStore = null,
            gatewayFactory = { HangingGateway(finishNormally = true) },
            scope = backgroundScope,
            checkpointStore = checkpoints,
            ownerEpoch = 29L,
        )
        val sessionId = runtime.state.value.activeSessionId

        runtime.startTask(sessionId, "normal terminal with unresolved tools")
        runCurrent()

        assertEquals(TaskStatus.COMPLETED, runtime.state.value.activeSession.taskStatus)
        val checkpoint = checkpoints.load(sessionId)!!
        assertEquals(TaskCheckpointStatus.RECOVERY_REQUIRED, checkpoint.status)
        assertEquals("multiple_tool_results_unknown", checkpoint.detailCode)
        assertEquals(null, checkpoint.manifestRef)
        runtime.shutdown()
    }
}

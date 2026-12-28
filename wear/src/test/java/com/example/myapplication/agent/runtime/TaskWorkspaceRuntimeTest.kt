package com.example.myapplication.agent.runtime

import com.example.myapplication.agent.AgentExecutionState
import com.example.myapplication.agent.AgentGateway
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.ToolDefinition
import com.example.myapplication.agent.broker.TaskModelOptIn
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.agent.session.SessionStore
import com.example.myapplication.agent.workspace.TaskWorkspaceContext
import com.example.myapplication.agent.workspace.TaskWorkspaceLease
import com.example.myapplication.agent.workspace.TaskWorkspaceStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

@OptIn(ExperimentalCoroutinesApi::class)
class TaskWorkspaceRuntimeTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun ordinaryTurnDoesNotAllocateAndOptInCannotBeReplayed() = runTest {
        val root = temp.newFolder()
        val leases = mutableListOf<TaskWorkspaceLease?>()
        val owner = AgentRuntime(null, {
            Gateway { prompt, update ->
                val lease = currentCoroutineContext()[TaskWorkspaceContext]?.lease
                leases += lease
                lease?.writeArtifact("proof.txt", "local test".encodeToByteArray())
                update(AgentExecutionState(prompt = prompt, isFinished = true))
            }
        }, scope = backgroundScope, ioDispatcher = StandardTestDispatcher(testScheduler),
            taskWorkspaces = TaskWorkspaceStore(root, freeBytes = { Long.MAX_VALUE }))
        try {
            val id = owner.state.value.activeSessionId
            assertTrue(owner.startTask(id, "normal"))
            runCurrent()
            assertFalse(File(root, "task-workspaces-v1").exists())
            assertNull(leases.single())

            val optIn = approved()
            assertTrue(owner.startTaskWithModels(id, "approved", optIn))
            runCurrent()
            assertEquals(TaskStatus.COMPLETED, owner.state.value.activeSession.taskStatus)
            assertThrows(IllegalStateException::class.java) { leases.last()!!.readArtifact("proof.txt") }
            assertEquals(0, taskFolders(root))
            assertFalse(owner.startTaskWithModels(id, "not approved twice", optIn))
            assertFalse(owner.startTaskWithModels(id, "old listener",
                TaskModelOptIn(setOf("first"), loopback = true)))
            assertEquals(2, leases.size)
        } finally { owner.shutdown() }
    }

    @Test
    fun stopDeleteAndFailureReclaimIndependentLeasesWithThreeTasks() = runTest {
        val root = temp.newFolder()
        val leases = mutableMapOf<String, TaskWorkspaceLease>()
        val owner = AgentRuntime(null, {
            Gateway { prompt, _ ->
                val lease = checkNotNull(currentCoroutineContext()[TaskWorkspaceContext]?.lease)
                leases[prompt] = lease
                lease.writeArtifact("artifact.txt", prompt.encodeToByteArray())
                if (prompt == "failure") error("fixture task failed")
                awaitCancellation()
            }
        }, scope = backgroundScope, ioDispatcher = StandardTestDispatcher(testScheduler),
            maxConcurrentTasks = { 3 }, taskWorkspaces = TaskWorkspaceStore(root, freeBytes = { Long.MAX_VALUE }))
        try {
            val first = owner.state.value.activeSessionId
            val second = owner.createSession("Second").id
            val third = owner.createSession("Third").id
            assertTrue(owner.startTaskWithModels(first, "stop", approved()))
            assertTrue(owner.startTaskWithModels(second, "delete", approved()))
            assertTrue(owner.startTaskWithModels(third, "failure", approved()))
            assertEquals(3, owner.state.value.runningTaskCount)
            runCurrent()
            assertEquals(2, taskFolders(root))
            assertEquals("stop", leases.getValue("stop").readArtifact("artifact.txt").decodeToString())
            assertEquals("delete", leases.getValue("delete").readArtifact("artifact.txt").decodeToString())
            assertEquals(TaskStatus.FAILED, owner.state.value.sessions.first { it.id == third }.taskStatus)
            owner.stopTask(first)
            owner.deleteSession(second)
            runCurrent()
            assertEquals(TaskStatus.CANCELLED, owner.state.value.sessions.first { it.id == first }.taskStatus)
            assertFalse(owner.state.value.sessions.any { it.id == second })
            assertEquals(0, taskFolders(root))
            leases.values.forEach {
                assertThrows(IllegalStateException::class.java) { it.readArtifact("artifact.txt") }
            }
        } finally { owner.shutdown() }
    }

    @Test
    fun liveOptInTaskPublishesOwnerLeaseAndRevokesItOnStopAndCompletion() = runTest {
        val root = temp.newFolder()
        val stopEntered = CompletableDeferred<TaskWorkspaceLease>()
        val completionEntered = CompletableDeferred<TaskWorkspaceLease>()
        val allowCompletion = CompletableDeferred<Unit>()
        val owner = AgentRuntime(null, {
            Gateway { prompt, update ->
                val lease = checkNotNull(currentCoroutineContext()[TaskWorkspaceContext]?.lease)
                lease.writeArtifact("proof.txt", prompt.encodeToByteArray())
                if (prompt == "stop") {
                    stopEntered.complete(lease)
                    awaitCancellation()
                } else {
                    completionEntered.complete(lease)
                    allowCompletion.await()
                    update(AgentExecutionState(prompt = prompt, isFinished = true))
                }
            }
        }, scope = backgroundScope, ioDispatcher = StandardTestDispatcher(testScheduler),
            taskWorkspaces = TaskWorkspaceStore(root, freeBytes = { Long.MAX_VALUE }))
        try {
            val sessionId = owner.state.value.activeSessionId
            assertTrue(owner.startTaskWithModels(sessionId, "stop", approved()))
            runCurrent()
            val stoppedLease = stopEntered.await()
            assertTrue("a live trusted task must expose its lease to the owner", owner.canRetainOwnerArtifact(sessionId))

            owner.stopTask(sessionId)
            runCurrent()
            assertFalse("stopping must revoke owner access before closing the lease", owner.canRetainOwnerArtifact(sessionId))
            assertThrows(IllegalStateException::class.java) { stoppedLease.readArtifact("proof.txt") }

            assertTrue(owner.startTaskWithModels(sessionId, "complete", approved()))
            runCurrent()
            val completedLease = completionEntered.await()
            assertTrue(owner.canRetainOwnerArtifact(sessionId))
            allowCompletion.complete(Unit)
            runCurrent()
            assertEquals(TaskStatus.COMPLETED, owner.state.value.activeSession.taskStatus)
            assertFalse("completion must revoke owner access before closing the lease", owner.canRetainOwnerArtifact(sessionId))
            assertThrows(IllegalStateException::class.java) { completedLease.readArtifact("proof.txt") }
            assertEquals(0, taskFolders(root))
        } finally {
            allowCompletion.complete(Unit)
            owner.shutdown()
        }
    }

    @Test
    fun restartRevokesPreviousOwnerLeaseBeforeNewRunBecomesLive() = runTest {
        val root = temp.newFolder()
        val firstEntered = CompletableDeferred<TaskWorkspaceLease>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<TaskWorkspaceLease>()
        val releaseSecond = CompletableDeferred<Unit>()
        val owner = AgentRuntime(null, {
            Gateway { prompt, update ->
                val lease = checkNotNull(currentCoroutineContext()[TaskWorkspaceContext]?.lease)
                lease.writeArtifact("proof.txt", prompt.encodeToByteArray())
                if (prompt == "first") {
                    firstEntered.complete(lease)
                    withContext(NonCancellable) { releaseFirst.await() }
                } else {
                    secondEntered.complete(lease)
                    releaseSecond.await()
                    update(AgentExecutionState(prompt = prompt, isFinished = true))
                }
            }
        }, scope = backgroundScope, ioDispatcher = StandardTestDispatcher(testScheduler),
            taskWorkspaces = TaskWorkspaceStore(root, freeBytes = { Long.MAX_VALUE }))
        try {
            val sessionId = owner.state.value.activeSessionId
            assertTrue(owner.startTaskWithModels(sessionId, "first", approved()))
            runCurrent()
            val previousLease = firstEntered.await()
            assertTrue(owner.canRetainOwnerArtifact(sessionId))

            owner.stopTask(sessionId)
            runCurrent()
            assertFalse(owner.canRetainOwnerArtifact(sessionId))

            assertTrue(owner.startTaskWithModels(sessionId, "second", approved()))
            assertFalse(
                "a newly live run must not inherit the prior run's workspace lease",
                owner.canRetainOwnerArtifact(sessionId),
            )
            runCurrent()
            releaseFirst.complete(Unit)
            runCurrent()
            val currentLease = secondEntered.await()
            assertNotSame(previousLease, currentLease)
            assertTrue(owner.canRetainOwnerArtifact(sessionId))

            releaseSecond.complete(Unit)
            runCurrent()
            assertEquals(TaskStatus.COMPLETED, owner.state.value.activeSession.taskStatus)
            assertFalse(owner.canRetainOwnerArtifact(sessionId))
            assertEquals(0, taskFolders(root))
        } finally {
            releaseFirst.complete(Unit)
            releaseSecond.complete(Unit)
            owner.shutdown()
        }
    }

    @Test
    fun lowStorageStopsTrustedTaskBeforeAnyTransportAndDoesNotAffectOrdinaryChat() = runTest {
        var sendCount = 0
        val root = temp.newFolder()
        val owner = AgentRuntime(null, {
            Gateway { prompt, update ->
                sendCount++
                update(AgentExecutionState(prompt = prompt, isFinished = true))
            }
        }, scope = backgroundScope, ioDispatcher = StandardTestDispatcher(testScheduler),
            taskWorkspaces = TaskWorkspaceStore(root, freeBytes = { 0 }))
        try {
            val id = owner.state.value.activeSessionId
            assertTrue(owner.startTaskWithModels(id, "approved", approved()))
            runCurrent()
            assertEquals(0, sendCount)
            assertEquals(TaskStatus.FAILED, owner.state.value.activeSession.taskStatus)
            assertTrue(owner.state.value.activeTask.agentState.errorMessage.orEmpty().contains("私有工作区"))
            assertEquals(0, taskFolders(root))
            assertTrue(owner.startTask(id, "normal"))
            runCurrent()
            assertEquals(1, sendCount)
        } finally { owner.shutdown() }
    }

    @Test
    fun oversizedColdSourceWarnsAndCannotBeReplacedByDefaultOnShutdown() = runTest {
        val root = temp.newFolder()
        val source = File(root, "sessions.txt")
        val oldLength = 9L * 1024 * 1024
        RandomAccessFile(source, "rw").use {
            it.writeUTF("preserve this original generation")
            it.setLength(oldLength)
        }
        val store = SessionStore(source)
        val owner = AgentRuntime(store, { error("cold recovery must not resume a model") },
            scope = backgroundScope, ioDispatcher = StandardTestDispatcher(testScheduler))
        try {
            assertTrue(store.lastLoadExceededBudget)
            assertTrue(owner.state.value.sessionSaveFailed)
            owner.createSession("in-memory only")
            runCurrent()
        } finally { owner.shutdown() }
        assertEquals(oldLength, source.length())
        RandomAccessFile(source, "r").use { assertEquals("preserve this original generation", it.readUTF()) }
        assertFalse(File(root, "sessions.txt.bak").exists())
    }

    private fun approved() = TaskModelOptIn(setOf("first"))

    private fun taskFolders(root: File) = File(root, "task-workspaces-v1").listFiles()
        ?.count { it.isDirectory && it.name.startsWith("task-") } ?: 0

    private class Gateway(
        private val body: suspend (String, (AgentExecutionState) -> Unit) -> Unit
    ) : AgentGateway {
        override var onRequireConfirmation: (suspend (String, String, RiskAssessment) -> Boolean)? = null
        override var onReasoningEffortIgnored: (() -> Unit)? = null
        override suspend fun send(prompt: String, existingBlocks: List<ConversationBlock>,
            onStateUpdate: (AgentExecutionState) -> Unit) = body(prompt, onStateUpdate)
        override fun stop() {}
        override fun clearSession() {}
        override fun loadSession(history: List<ChatMessage>) {}
        override fun snapshotHistory(): List<ChatMessage> = emptyList()
        override fun updatePreferences(update: (AgentPreferences) -> Unit) {}
        override fun registeredTools(): List<ToolDefinition> = emptyList()
        override fun clearLongTermMemory() {}
        override fun memoryFactCount(): Int = 0
    }
}

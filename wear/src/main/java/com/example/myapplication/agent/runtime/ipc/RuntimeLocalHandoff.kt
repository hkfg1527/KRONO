package com.example.myapplication.agent.runtime.ipc

import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.runtime.AgentRuntimeSnapshot
import com.example.myapplication.agent.runtime.RuntimeController
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** A writer owns its OS lock before construction, including restoration. */
internal class RuntimeOwnedLocal private constructor(
    private val lock: RuntimeOwnerLock,
    val controller: RuntimeController,
    private val finish: () -> Unit,
) : AutoCloseable {
    override fun close() = lock.finishThenRelease(finish)

    companion object {
        fun open(folder: File, create: () -> RuntimeController,
            finish: (RuntimeController) -> Unit): RuntimeOwnedLocal? {
            val lock = RuntimeOwnerLock.acquire(folder) ?: return null
            try {
                val controller = create()
                return RuntimeOwnedLocal(lock, controller) { finish(controller) }
            } catch (failure: Throwable) {
                try { lock.close() } catch (close: Exception) { failure.addSuppressed(close) }
                throw failure
            }
        }
    }
}

/** STANDARD startup may briefly wait for the previous owner to drain. Retry a
 * small finite series, then wait for another explicit action, never replay it. */
internal class RuntimeLocalHandoff(
    private val scope: CoroutineScope,
    private val open: () -> RuntimeOwnedLocal?,
    private val waits: List<Long> = listOf(0, 150, 350, 750, 1_500, 3_000, 6_000),
) : RuntimeController {
    private val snapshots = MutableStateFlow(UnavailableRuntime.state.value)
    override val state = snapshots.asStateFlow()
    private var opening: Job? = null
    @Volatile private var owner: RuntimeOwnedLocal? = null
    val ownedController: RuntimeController? get() = owner?.controller
    override val acceptsCalls: Boolean get() = ownedController?.acceptsCalls == true
    override val requiresAsyncCommands: Boolean get() = true

    init { requestOpen() }

    @Synchronized private fun requestOpen() {
        if (owner != null || opening?.isActive == true) return
        val attempt = scope.launch(start = CoroutineStart.LAZY) {
            for (wait in waits) {
                delay(wait)
                val candidate = try {
                    open()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                } ?: continue
                try {
                    snapshots.value = candidate.controller.state.value
                    owner = candidate
                    candidate.controller.state.collect { snapshots.value = it }
                } finally {
                    owner = null
                    candidate.close()
                    snapshots.value = UnavailableRuntime.state.value
                }
                return@launch
            }
        }
        opening = attempt
        attempt.start()
    }

    private fun current(): RuntimeController = ownedController ?: UnavailableRuntime.also { requestOpen() }

    override fun startTask(sessionId: String, prompt: String, imageDataUrls: List<String>) =
        current().startTask(sessionId, prompt, imageDataUrls)
    override fun stopTask(sessionId: String) = current().stopTask(sessionId)
    override fun approveTask(sessionId: String, requestId: String) = current().approveTask(sessionId, requestId)
    override fun approveTaskAndRemember(sessionId: String, requestId: String) =
        current().approveTaskAndRemember(sessionId, requestId)
    override fun rejectTask(sessionId: String, requestId: String) = current().rejectTask(sessionId, requestId)
    override fun switchSession(sessionId: String) = current().switchSession(sessionId)
    override suspend fun historyPage(offset: Int) = current().takeIf { it.acceptsCalls }?.historyPage(offset)
    override suspend fun historySearch(query: String, offset: Int) =
        current().takeIf { it.acceptsCalls }?.historySearch(query, offset)
    override suspend fun openHistorySession(sessionId: String) = current().openHistorySession(sessionId)
    override fun createSession(title: String) = current().createSession(title)
    override fun deleteSession(sessionId: String) = current().deleteSession(sessionId)
    override suspend fun compactSession(sessionId: String) = current().compactSession(sessionId)
    override suspend fun pruneExpiredSessionsAsync(currentTimeMs: Long) = current().pruneExpiredSessionsAsync(currentTimeMs)
    override fun displayPreferencesSnapshot() = (ownedController ?: UnavailableRuntime).displayPreferencesSnapshot()
    override fun updatePreferencesBlock(update: (AgentPreferences) -> Unit) = current().updatePreferencesBlock(update)
    override fun registeredTools() = (ownedController ?: UnavailableRuntime).registeredTools()
    override fun clearLongTermMemory() = current().clearLongTermMemory()
    override fun memoryFactCount() = (ownedController ?: UnavailableRuntime).memoryFactCount()
}

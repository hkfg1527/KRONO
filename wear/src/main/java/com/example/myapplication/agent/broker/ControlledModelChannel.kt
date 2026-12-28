package com.example.myapplication.agent.broker

import com.example.myapplication.agent.workspace.TaskWorkspaceLease
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * In-process, compiled worker port. There is no token, port number, process command, or
 * serialization surface. It is not a sandbox and must not be handed to third-party executable code.
 */
internal fun interface ControlledModelWorker {
    suspend fun run(workspace: TaskWorkspaceLease, channel: ControlledModelChannel)
}

internal interface ControlledModelChannel {
    /** Start at 1. Consume an ID even on upstream failure, never replay/cached-return a result. */
    suspend fun request(sequence: Long, json: String): BrokerReply
}

internal class WorkerModelPort(
    private val send: suspend (String) -> BrokerReply
) : ControlledModelChannel {
    private var next = 1L
    private var closed = false
    internal val scope: CoroutineContext = WorkerModelScope(this)

    override suspend fun request(sequence: Long, json: String): BrokerReply {
        val context = currentCoroutineContext()
        context.ensureActive()
        if (context[WorkerModelScope]?.owner !== this) return denied(401, "worker_scope_invalid")
        val admitted = synchronized(this) {
            when {
                closed -> denied(401, "worker_scope_invalid")
                sequence != next || sequence > MAX_SUBMISSIONS -> denied(409, "sequence_not_accepted")
                else -> { next++; null }
            }
        }
        if (admitted != null) return admitted
        val reply = send(json)
        return synchronized(this) {
            if (closed) denied(401, "worker_scope_invalid") else reply
        }
    }

    @Synchronized internal fun close() { closed = true }

    private fun denied(status: Int, code: String) =
        BrokerReply(status, JSONObject().put("error", JSONObject().put("code", code)).toString())

    private companion object { const val MAX_SUBMISSIONS = 128L }
}

private class WorkerModelScope(val owner: WorkerModelPort) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<WorkerModelScope>
}

package com.example.myapplication.agent.runtime.ipc

import com.example.myapplication.agent.runtime.RuntimeAccessRevoked
import com.example.myapplication.agent.runtime.RuntimeReplyTimeout
import com.example.myapplication.agent.runtime.RuntimeResultUnknown
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Wait once for the recorded reply. Never repeat the command to recover an ack. */
internal fun <T> awaitRuntimeCommandReply(reply: CompletableFuture<T>, remainingMs: Long): T =
    try {
        reply.get(remainingMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
    } catch (_: TimeoutException) {
        throw RuntimeReplyTimeout()
    } catch (failure: ExecutionException) {
        val cause = failure.cause
        if (cause is RuntimeAccessRevoked) throw cause
        throw (cause as? RuntimeResultUnknown ?: RuntimeResultUnknown(cause))
    }

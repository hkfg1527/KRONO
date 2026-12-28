package com.example.myapplication.agent.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.launch

internal enum class RuntimeCommandFailure { QUEUED_TOO_LONG, REPLY_TIMEOUT, RESULT_UNKNOWN, ACCESS_REVOKED, NOT_SENT, UNAVAILABLE }
internal class RuntimeAccessRevoked : IllegalStateException("Worker authority revoked")
internal class RuntimeNotSent : IllegalStateException("Worker not ready; nothing was sent")
internal class RuntimeQueueBusy : IllegalStateException("Worker queue is full; action not replayed")
internal class RuntimeReplyTimeout(val requestId: String? = null) :
    IllegalStateException("Worker reply timed out; action not replayed")
internal class RuntimeResultUnknown(cause: Throwable? = null, val requestId: String? = null) :
    IllegalStateException("Worker may have accepted the action; result not confirmed", cause)

/** UI intent order, bounded backlog, and single admission for duplicate presses. */
internal class RuntimeCommandQueue(
    scope: CoroutineScope,
    private val clock: () -> Long,
    private val queueTtlMs: Long = 10_000L,
    capacity: Int = 12,
) {
    private data class Ticket(val supersedes: Set<String>, var obsolete: Boolean = false)
    private val work = Channel<suspend () -> Unit>(capacity)
    private val urgentWork = Channel<suspend () -> Unit>(4)
    private val pending = mutableMapOf<String, Ticket>()
    private val actor = scope.launch { for (op in work) op() }
    private val urgentActor = scope.launch { for (op in urgentWork) op() }

    init {
        listOf(actor, urgentActor).forEach { job ->
            job.invokeOnCompletion {
                work.cancel()
                urgentWork.cancel()
                synchronized(pending) { pending.clear() }
            }
        }
    }

    fun <T> offer(key: String, action: suspend () -> T, reply: (T) -> Unit,
        failed: (RuntimeCommandFailure) -> Unit = {}): Boolean =
        enqueue(key, work, emptySet(), action, reply, failed)

    /** Reserved only for stopping work or declining a specific approval. Never use
     * this lane to permit an action, publish a new message, or reorder normal input. */
    fun <T> offerUrgent(key: String, supersedes: Set<String>, action: suspend () -> T,
        reply: (T) -> Unit, failed: (RuntimeCommandFailure) -> Unit = {}): Boolean =
        enqueue(key, urgentWork, supersedes, action, reply, failed)

    private fun <T> enqueue(key: String, lane: Channel<suspend () -> Unit>,
        supersedes: Set<String>, action: suspend () -> T, reply: (T) -> Unit,
        failed: (RuntimeCommandFailure) -> Unit): Boolean {
        val enqueued = clock()
        val rejected = synchronized(pending) {
            if (!actor.isActive || !urgentActor.isActive) return@synchronized RuntimeCommandFailure.UNAVAILABLE
            if (key in pending) return false
            if (pending.values.any { key in it.supersedes }) return@synchronized RuntimeCommandFailure.QUEUED_TOO_LONG
            val ticket = Ticket(supersedes)
            pending[key] = ticket
            val superseded = supersedes.mapNotNull(pending::get).filterNot { it.obsolete }
            superseded.forEach { it.obsolete = true }
            val sent = lane.trySend {
                try {
                    if (synchronized(pending) { ticket.obsolete }) {
                        // A later, explicit stop or denial superseded this queued
                        // action. Never dispatch it merely because the lane unblocked.
                    } else if (clock() - enqueued >= queueTtlMs) {
                        report(failed, RuntimeCommandFailure.QUEUED_TOO_LONG)
                    } else {
                        val result = supervisorScope {
                            async { if (synchronized(pending) { ticket.obsolete }) null else Result.success(action()) }.await()
                        }
                        currentCoroutineContext().ensureActive()
                        if (result != null && !synchronized(pending) { ticket.obsolete }) reply(result.getOrThrow())
                    }
                } catch (cancelled: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    report(failed, RuntimeCommandFailure.UNAVAILABLE)
                } catch (_: RuntimeQueueBusy) {
                    report(failed, RuntimeCommandFailure.QUEUED_TOO_LONG)
                } catch (_: RuntimeReplyTimeout) {
                    report(failed, RuntimeCommandFailure.REPLY_TIMEOUT)
                } catch (_: RuntimeNotSent) {
                    report(failed, RuntimeCommandFailure.NOT_SENT)
                } catch (_: RuntimeAccessRevoked) {
                    report(failed, RuntimeCommandFailure.ACCESS_REVOKED)
                } catch (_: RuntimeResultUnknown) {
                    report(failed, RuntimeCommandFailure.RESULT_UNKNOWN)
                } catch (_: Exception) {
                    report(failed, RuntimeCommandFailure.UNAVAILABLE)
                } finally {
                    synchronized(pending) { if (pending[key] === ticket) pending.remove(key) }
                }
            }
            if (sent.isSuccess) return true
            superseded.forEach { it.obsolete = false }
            pending.remove(key)
            if (sent.isClosed) RuntimeCommandFailure.UNAVAILABLE else RuntimeCommandFailure.QUEUED_TOO_LONG
        }
        report(failed, rejected)
        return false
    }

    private fun report(failed: (RuntimeCommandFailure) -> Unit, reason: RuntimeCommandFailure) {
        // Failure observers never own the command actor.
        try { failed(reason) } catch (_: Exception) { }
    }

    fun close() {
        work.cancel()
        urgentWork.cancel()
        actor.cancel()
        urgentActor.cancel()
    }
}

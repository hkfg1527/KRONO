package com.example.myapplication.agent

import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull

internal class ToolReceiptSlotsBusy : IllegalStateException("Tool receipt slots exhausted; nothing dispatched")

/** One bounded process pool. The waiting task may stop before a blocked backend
 * unwinds; its permit is held until actual completion, not until UI timeout. */
internal class BoundedToolReceiptRunner(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    capacity: Int = 3,
) {
    private val slots = Semaphore(capacity)

    suspend fun <T : Any> await(timeoutMs: Long, work: suspend () -> T): T? {
        require(timeoutMs > 0L)
        val caller = currentCoroutineContext()
        caller.ensureActive()
        if (!slots.tryAcquire()) throw ToolReceiptSlotsBusy()
        val pending = scope.async(caller.minusKey(Job).minusKey(ContinuationInterceptor)) {
            caller.ensureActive()
            currentCoroutineContext().ensureActive()
            work()
        }
        // Even a coroutine cancelled before entry returns the permit. A backend
        // ignoring cancellation keeps the permit until it actually exits.
        pending.invokeOnCompletion { slots.release() }
        return try {
            withTimeoutOrNull(timeoutMs) { pending.await() }
        } finally { pending.cancel() }
    }

    companion object { val shared = BoundedToolReceiptRunner() }
}

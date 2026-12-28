package com.example.myapplication.agent.runtime.ipc

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import com.example.myapplication.agent.runtime.RuntimeResultUnknown

/** Only admission is serialized. A long result must never block later authenticated commands. */
internal sealed interface RuntimeWorkerReply<out T> {
    data class Immediate<T>(val value: T) : RuntimeWorkerReply<T>
    class Pending<T>(val await: suspend () -> T) : RuntimeWorkerReply<T>
}

internal fun <T> RuntimeWorkerReply<T>.deliverIn(
    scope: CoroutineScope,
    onResult: (T) -> Unit,
    onPendingFinished: () -> Unit,
    onPendingFailure: (RuntimeResultUnknown) -> Unit = {},
) {
    when (this) {
        is RuntimeWorkerReply.Immediate -> onResult(value)
        is RuntimeWorkerReply.Pending -> scope.launch {
            try {
                onResult(await())
            } catch (failure: Throwable) {
                // A pending command may already have crossed the side-effect boundary.
                // Convert the await failure into an explicit UNKNOWN signal so the
                // service can persist a terminal recovery receipt before callback.
                onPendingFailure(RuntimeResultUnknown(failure))
            } finally {
                onPendingFinished()
            }
        }.let { Unit }
    }
}

package com.example.myapplication.agent.runtime.ipc

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Only admission is serialized. A long result must never block later authenticated commands. */
internal sealed interface RuntimeWorkerReply<out T> {
    data class Immediate<T>(val value: T) : RuntimeWorkerReply<T>
    class Pending<T>(val await: suspend () -> T) : RuntimeWorkerReply<T>
}

internal fun <T> RuntimeWorkerReply<T>.deliverIn(
    scope: CoroutineScope,
    onResult: (T) -> Unit,
    onPendingFinished: () -> Unit,
) {
    when (this) {
        is RuntimeWorkerReply.Immediate -> onResult(value)
        is RuntimeWorkerReply.Pending -> scope.launch {
            try { onResult(await()) } finally { onPendingFinished() }
        }.let { Unit }
    }
}

package com.example.myapplication.agent.runtime.ipc

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal enum class RuntimeLinkPhase { OFFLINE, CONNECTING, READY, REVOKED }

/** One connection generation. Closing it wakes waiters without making it ready.
 * The caller still rechecks the same link and lease under the client guard. */
internal class WorkerSnapshotReady {
    private val settled = CountDownLatch(1)
    @Volatile private var phase = RuntimeLinkPhase.CONNECTING
    val hasSnapshot: Boolean get() = phase == RuntimeLinkPhase.READY

    @Synchronized fun acceptSnapshot() {
        if (phase == RuntimeLinkPhase.CONNECTING) {
            phase = RuntimeLinkPhase.READY
            settled.countDown()
        }
    }

    @Synchronized fun close() {
        phase = RuntimeLinkPhase.OFFLINE
        settled.countDown()
    }

    fun awaitSettlement(timeoutMs: Long): Boolean = settled.await(timeoutMs, TimeUnit.MILLISECONDS)
}

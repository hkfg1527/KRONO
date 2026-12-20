package com.example.myapplication.agent.runtime.ipc

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RuntimeWorkerReplyTest {
    @Test fun slowCompactionAndDuplicateReplyDoNotHoldTheStopPath() = runTest {
        val gate = RuntimeIpcGate<RuntimeWorkerReply<Boolean>>(100, { testScheduler.currentTime })
        val lease = gate.connect(100, 2, 2)!!
        val compacted = CompletableDeferred<Boolean>()
        val events = mutableListOf<String>()
        var starts = 0
        val running = gate.request(100, lease, 1) {
            starts++
            RuntimeWorkerReply.Pending { compacted.await() }
        } as IpcReply.Applied
        val repeated = gate.request(100, lease, 1) { error("must not start again") } as IpcReply.Repeated
        running.value.deliverIn(backgroundScope, { events += "compact:$it" }, {})
        repeated.value.deliverIn(backgroundScope, {}, {})
        runCurrent()
        val stop = gate.request(100, lease, 2) {
            events += "stop"
            compacted.complete(false)
            RuntimeWorkerReply.Immediate(true)
        } as IpcReply.Applied
        stop.value.deliverIn(backgroundScope, { events += "stop:$it" }, {})
        assertEquals(listOf("stop", "stop:true"), events)
        runCurrent()
        assertEquals(listOf("stop", "stop:true", "compact:false"), events)
        assertEquals(1, starts)
    }
}

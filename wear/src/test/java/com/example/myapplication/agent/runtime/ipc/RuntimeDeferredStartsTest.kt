package com.example.myapplication.agent.runtime.ipc

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RuntimeDeferredStartsTest {
    @Test fun stopAndDenyUseTheirLaterSequencesWhileSlowInputCannotCommitAfterStop() = runTest {
        val auth = RuntimeIpcGate<RuntimeWorkerReply<Boolean>>(7, { testScheduler.currentTime })
        val lease = checkNotNull(auth.connect(7, 2, 2))
        val starts = RuntimeDeferredStarts(2)
        val input = CompletableDeferred<Unit>()
        val ticket = checkNotNull(starts.reserve("one"))
        val result = async { input.await(); starts.commit(ticket) { error("stopped request cannot run") } }
        val prepared = RuntimeWorkerReply.Pending { result.await() }
        assertEquals(IpcReply.Applied(prepared), auth.request(7, lease, 1) { prepared })
        runCurrent()
        assertFalse(result.isCompleted)
        assertNull(starts.reserve("one"))
        val deny = RuntimeWorkerReply.Immediate(true)
        assertEquals(IpcReply.Applied(deny), auth.request(7, lease, 2) { deny })
        val stop = RuntimeWorkerReply.Immediate(true)
        assertEquals(IpcReply.Applied(stop), auth.request(7, lease, 3) { starts.cancel("one"); stop })
        assertEquals(IpcReply.Repeated(prepared), auth.request(7, lease, 1) { error("no replay") })
        input.complete(Unit)
        assertFalse(result.await())
        starts.release(ticket)
        val fresh = checkNotNull(starts.reserve("one"))
        assertTrue(starts.commit(fresh) { true })
        assertFalse(starts.commit(fresh) { error("single commit") })
    }

    @Test fun cancelledBlockedPreparationStillUsesItsBoundedSlotUntilItUnwinds() {
        val starts = RuntimeDeferredStarts(1)
        val old = checkNotNull(starts.reserve("old"))
        starts.cancel("old")
        assertNull(starts.reserve("other"))
        starts.release(old)
        val fresh = checkNotNull(starts.reserve("other"))
        starts.release(old)
        assertTrue(starts.commit(fresh) { true })
    }
}

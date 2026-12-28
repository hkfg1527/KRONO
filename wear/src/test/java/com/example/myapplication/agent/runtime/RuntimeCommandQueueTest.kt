package com.example.myapplication.agent.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RuntimeCommandQueueTest {
    @Test fun slowBindingDoesNotBlockUiAndTwoTapsProduceOneCommandInOrder() = runTest {
        val events = mutableListOf<String>()
        val gate = CompletableDeferred<Boolean>()
        val queue = RuntimeCommandQueue(backgroundScope, { testScheduler.currentTime }, queueTtlMs = 3_000)
        assertTrue(queue.offer("send:a", { events += "waiting"; gate.await() }, { events += "sent:$it" }))
        runCurrent()
        events += "ui still works"
        assertFalse(queue.offer("send:a", { error("duplicate") }, {}))
        assertTrue(queue.offer("switch:b", { events += "switched"; true }, {}))
        assertEquals(listOf("waiting", "ui still works"), events)
        gate.complete(true)
        runCurrent()
        assertEquals(listOf("waiting", "ui still works", "sent:true", "switched"), events)
        queue.close()
    }

    @Test fun expiredQueuedApprovalIsNotExecutedOrReplayedAfterSlowRemoteAction() = runTest {
        val gate = CompletableDeferred<Boolean>()
        val queue = RuntimeCommandQueue(backgroundScope, { testScheduler.currentTime }, queueTtlMs = 100)
        var reason: RuntimeCommandFailure? = null
        assertTrue(queue.offer("slow", { gate.await() }, {}))
        assertTrue(queue.offer("approval:observed-id", { error("expired action executed") }, {}, { reason = it }))
        runCurrent()
        advanceTimeBy(101)
        gate.complete(false)
        runCurrent()
        assertEquals(RuntimeCommandFailure.QUEUED_TOO_LONG, reason)
        queue.close()
    }

    @Test fun timedOutAcknowledgementDoesNotRetryTheAction() = runTest {
        val queue = RuntimeCommandQueue(backgroundScope, { testScheduler.currentTime })
        var sent = 0
        val failures = mutableListOf<RuntimeCommandFailure>()
        assertTrue(queue.offer("new", { sent++; throw RuntimeReplyTimeout() }, {}, failures::add))
        runCurrent()
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(1, sent)
        assertEquals(listOf(RuntimeCommandFailure.REPLY_TIMEOUT), failures)
        queue.close()
    }

    @Test fun cancelledOneRequestDoesNotStopTheActor() = runTest {
        val queue = RuntimeCommandQueue(backgroundScope, { testScheduler.currentTime })
        var next = 0
        val failures = mutableListOf<RuntimeCommandFailure>()
        assertTrue(queue.offer("cancelled", { throw CancellationException("one request") }, {}, failures::add))
        assertTrue(queue.offer("next", { 42 }, { next = it }))
        runCurrent()
        assertEquals(42, next)
        assertEquals(listOf(RuntimeCommandFailure.UNAVAILABLE), failures)
        queue.close()
    }

    @Test fun capacityAndClosureAreReportedButDuplicateIsSilent() = runTest {
        val queue = RuntimeCommandQueue(backgroundScope, { testScheduler.currentTime }, capacity = 1)
        val failures = mutableListOf<RuntimeCommandFailure>()
        val gate = CompletableDeferred<Unit>()
        assertTrue(queue.offer("active", { gate.await() }, {}))
        runCurrent()
        assertTrue(queue.offer("queued", {}, {}))
        assertFalse(queue.offer("queued", {}, {}, failures::add))
        assertFalse(queue.offer("full", {}, {}, failures::add))
        assertEquals(listOf(RuntimeCommandFailure.QUEUED_TOO_LONG), failures)
        queue.close()
        assertFalse(queue.offer("closed", {}, {}, failures::add))
        assertEquals(listOf(RuntimeCommandFailure.QUEUED_TOO_LONG, RuntimeCommandFailure.UNAVAILABLE), failures)
    }

    @Test fun parentCancellationStopsInFlightAndRejectsFurtherAdmission() = runTest {
        val parent = Job()
        val queue = RuntimeCommandQueue(CoroutineScope(parent + StandardTestDispatcher(testScheduler)),
            { testScheduler.currentTime })
        var entered = false
        var replied = false
        val failures = mutableListOf<RuntimeCommandFailure>()
        assertTrue(queue.offer("active", {
            entered = true
            CompletableDeferred<Unit>().await()
        }, { replied = true }, failures::add))
        runCurrent()
        assertTrue(entered)
        parent.cancel()
        runCurrent()
        assertFalse(replied)
        assertTrue(failures.isEmpty())
        assertFalse(queue.offer("after-cancel", {}, {}, failures::add))
        assertEquals(listOf(RuntimeCommandFailure.UNAVAILABLE), failures)
    }

    @Test fun workerBackpressureReportsBusyWithoutResending() = runTest {
        val queue = RuntimeCommandQueue(backgroundScope, { testScheduler.currentTime })
        var attempts = 0
        val failures = mutableListOf<RuntimeCommandFailure>()
        assertTrue(queue.offer("stop", { attempts++; throw RuntimeQueueBusy() }, {}, failures::add))
        runCurrent()
        assertEquals(1, attempts)
        assertEquals(listOf(RuntimeCommandFailure.QUEUED_TOO_LONG), failures)
        queue.close()
    }

    @Test fun urgentStopAndDenyDoNotWaitBehindRemoteWorkAndFenceQueuedPermit() = runTest {
        val pendingRemote = CompletableDeferred<Unit>()
        val queue = RuntimeCommandQueue(backgroundScope, { testScheduler.currentTime }, capacity = 2)
        val events = mutableListOf<String>()
        assertTrue(queue.offer("remote", { pendingRemote.await(); events += "returned" }, {}))
        runCurrent()
        assertTrue(queue.offer("send:a", { events += "must not send" }, {}))
        assertTrue(queue.offer("approval:id", { events += "must not permit" }, {}))
        assertTrue(queue.offerUrgent("stop:a", setOf("send:a"), { events += "stopped" }, {}))
        assertFalse(queue.offerUrgent("stop:a", setOf("send:a"), { events += "duplicate stop" }, {}))
        assertTrue(queue.offerUrgent("deny:id", setOf("approval:id"), { events += "denied" }, {}))
        runCurrent()
        assertEquals(listOf("stopped", "denied"), events)
        pendingRemote.complete(Unit)
        runCurrent()
        assertEquals(listOf("stopped", "denied", "returned"), events)
        assertTrue(queue.offer("send:a", { events += "new explicit request" }, {}))
        runCurrent()
        assertEquals("new explicit request", events.last())
        queue.close()
    }
}

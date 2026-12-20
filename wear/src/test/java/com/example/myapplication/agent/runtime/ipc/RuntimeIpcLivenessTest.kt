package com.example.myapplication.agent.runtime.ipc

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RuntimeIpcLivenessTest {
    @Test fun acceptedCommandSurvivesLostAcknowledgementButNeverRunsTwice() = runTest {
        val gate = RuntimeIpcGate<CompletableDeferred<String>>(42, { testScheduler.currentTime })
        val lease = gate.connect(42, 2, 2)!!
        var mutations = 0
        val reply = CompletableDeferred<String>()
        assertEquals(IpcReply.Applied(reply), gate.request(42, lease, 1) { mutations++; reply })
        val timedOut = async { withTimeoutOrNull(25) { reply.await() } }
        runCurrent()
        advanceTimeBy(26)
        assertNull(timedOut.await())
        reply.complete("accepted")
        assertEquals(IpcReply.Repeated(reply), gate.request(42, lease, 1) { error("late replay") })
        assertEquals(1, mutations)
    }

    @Test fun detachedPeerCannotCompleteMutationAfterExpiryAndRebindReadsNewOwner() = runTest {
        val gate = RuntimeIpcGate<String>(42, { testScheduler.currentTime }, ttlMs = 50)
        val disconnected = gate.connect(42, 2, 2)!!
        assertEquals(IpcReply.Applied("persisted"), gate.request(42, disconnected, 1) { "persisted" })
        advanceTimeBy(50)
        assertFalse(gate.authorized(42, disconnected))
        assertEquals(IpcReply.Refused, gate.request(42, disconnected, 2) { error("expired approval") })
        val replacement = RuntimeIpcGate<String>(42, { testScheduler.currentTime })
        val current = replacement.connect(42, 2, 2)!!
        assertFalse(replacement.authorized(42, disconnected))
        assertTrue(replacement.authorized(42, current))
        replacement.revoke(current)
        assertEquals(IpcReply.Refused, replacement.request(42, current, 1) { error("revoked approval") })
    }
}

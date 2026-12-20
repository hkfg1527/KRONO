package com.example.myapplication.agent.runtime.ipc

import com.example.myapplication.agent.runtime.RuntimeReplyTimeout
import com.example.myapplication.agent.runtime.RuntimeResultUnknown
import java.util.concurrent.CompletableFuture
import org.junit.Assert.*
import org.junit.Test

class RuntimeWorkerAckTest {
    @Test fun acknowledgementAndLostReplyAreNotTheSameOutcome() {
        assertFalse(awaitRuntimeCommandReply(CompletableFuture.completedFuture(false), 0))
        val awaiting = CompletableFuture<Boolean>()
        assertTrue(runCatching { awaitRuntimeCommandReply(awaiting, 0) }.exceptionOrNull() is RuntimeReplyTimeout)
        val transport = RuntimeResultUnknown()
        awaiting.completeExceptionally(transport)
        assertSame(transport, runCatching { awaitRuntimeCommandReply(awaiting, 0) }.exceptionOrNull())
    }

    @Test fun actualMutationCanOutliveItsConnectionWithoutBeingReplayed() {
        val gate = RuntimeIpcGate<Boolean>(42, { 0L })
        val first = checkNotNull(gate.connect(42, RuntimeIpcGate.VERSION, RuntimeIpcGate.VERSION))
        var mutations = 0
        val pending = CompletableFuture<Boolean>()
        assertEquals(IpcReply.Applied(true), gate.request(42, first, 1) { mutations++; true })
        gate.revoke(first)
        pending.completeExceptionally(RuntimeResultUnknown())
        assertTrue(runCatching { awaitRuntimeCommandReply(pending, 0) }.exceptionOrNull() is RuntimeResultUnknown)
        val second = checkNotNull(gate.connect(42, RuntimeIpcGate.VERSION, RuntimeIpcGate.VERSION))
        assertTrue(gate.authorized(42, second))
        assertFalse(gate.authorized(42, first))
        assertEquals(1, mutations)
    }
}

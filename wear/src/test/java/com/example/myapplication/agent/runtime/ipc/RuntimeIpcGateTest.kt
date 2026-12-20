package com.example.myapplication.agent.runtime.ipc

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class RuntimeIpcGateTest {
    @Test fun negotiationRejectsOtherUidsVersionsExpiredAndRevokedLeases() {
        var now = 123L
        val gate = RuntimeIpcGate<Int>(100, { now }, ttlMs = 100L)
        assertNull(gate.connect(99, 2, 2))
        assertNull(gate.connect(100, 1, 1))
        val a = gate.connect(100, 1, 3)!!
        assertEquals(2, a.version)
        assertEquals(IpcReply.Refused, gate.request(99, a, 1) { 3 })
        assertEquals(IpcReply.Applied(4), gate.request(100, a, 1) { 4 })
        now += 101
        assertEquals(IpcReply.Refused, gate.request(100, a, 2) { 5 })
        val b = gate.connect(100, 2, 2)!!
        assertTrue(a.token != b.token)
        gate.revoke(b)
        assertEquals(IpcReply.Refused, gate.request(100, b, 1) { 6 })
    }

    @Test fun duplicateConcurrentRequestsAndOldSequencesNeverRunTwice() {
        val gate = RuntimeIpcGate<Int>(100, { 0L }, replyLimit = 2)
        val a = gate.connect(100, 2, 2)!!
        val executed = AtomicInteger()
        val workers = List(24) { thread { gate.request(100, a, 1) { executed.incrementAndGet() } } }
        workers.forEach { it.join() }
        assertEquals(1, executed.get())
        assertEquals(IpcReply.Repeated(1), gate.request(100, a, 1) { 42 })
        gate.request(100, a, 2) { 2 }
        gate.request(100, a, 3) { 3 }
        assertEquals(IpcReply.Refused, gate.request(100, a, 1) { 42 })
    }

    @Test fun independentPeersCannotReuseAnotherOwnersHandle() {
        val old = RuntimeIpcGate<Int>(100, { 0L })
        val replacement = RuntimeIpcGate<Int>(100, { 0L })
        val oldLease = old.connect(100, 2, 2)!!
        val a = replacement.connect(100, 2, 2)!!
        val b = replacement.connect(100, 2, 2)!!
        assertEquals(IpcReply.Refused, replacement.request(100, oldLease, 1) { 1 })
        replacement.revoke(a)
        assertEquals(IpcReply.Applied(2), replacement.request(100, b, 1) { 2 })
    }

    @Test fun aFailedSideEffectIsConsumedWithoutBeingReplayed() {
        val gate = RuntimeIpcGate<Int>(100, { 0L })
        val lease = gate.connect(100, 2, 2)!!
        assertEquals(IpcReply.Refused, gate.request(100, lease, 1) { error("failed after commit") })
        assertEquals(IpcReply.Refused, gate.request(100, lease, 1) { 7 })
        assertEquals(IpcReply.Applied(8), gate.request(100, lease, 2) { 8 })
    }

    @Test fun virtualSleepBoundaryRenewalAndRevokeNeverRefreshAnotherPeer() {
        var now = 10_000L
        val ttl = 600_000L
        val gate = RuntimeIpcGate<Int>(7, { now }, ttl, peerLimit = 2)
        val a = checkNotNull(gate.connect(7, 2, 2))
        val b = checkNotNull(gate.connect(7, 2, 2))
        assertNull(gate.connect(7, 2, 2))
        assertNull(leaseRenewalDelay(false, a.expiresAtMs, now))
        assertEquals(480_000L, leaseRenewalDelay(true, a.expiresAtMs, now))
        now = a.expiresAtMs - 1
        assertFalse(clientLeaseExpired(a, now))
        val renewed = checkNotNull(gate.renew(7, a))
        assertTrue(matchingRenewal(a, renewed, now))
        assertFalse(matchingRenewal(b, renewed, now))
        assertFalse(matchingRenewal(a, renewed.copy(generation = "other"), now))
        assertFalse(matchingRenewal(a, renewed.copy(version = 3), now))
        now = b.expiresAtMs
        assertTrue(clientLeaseExpired(b, now))
        assertFalse(gate.authorized(7, b))
        assertNull(gate.renew(7, b))
        now = renewed.expiresAtMs - 1
        assertTrue(gate.authorized(7, renewed))
        assertEquals(IpcReply.Refused, gate.request(7, renewed, 1L) {
            gate.revoke(renewed)
            88 // no successful ack after re-entrant revocation
        })
        assertNull(gate.renew(7, renewed))
        assertEquals(IpcReply.Refused, gate.request(7, renewed, 1L) { error("revoked replay") })
        now += ttl * 3 // waking without an active task never queues a renewal
        assertNull(leaseRenewalDelay(false, renewed.expiresAtMs, now))
        assertNotNull(gate.connect(7, 2, 2))
    }
}

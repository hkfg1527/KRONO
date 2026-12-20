package com.example.myapplication.agent.runtime.ipc

import org.junit.Assert.*
import org.junit.Test

class RuntimeLeaseRenewalTest {
    @Test fun activeLeaseSurvivesBeyondOriginalTtlWithoutResettingDeduplication() {
        var now = 0L
        val gate = RuntimeIpcGate<Int>(42, { now }, ttlMs = 100L)
        val first = gate.connect(42, 2, 2)!!
        assertEquals(100L, first.expiresAtMs)
        assertEquals(IpcReply.Applied(9), gate.request(42, first, 1) { 9 })
        now = 80L
        val renewed = gate.renew(42, first)!!
        assertEquals(first.token, renewed.token)
        assertEquals(first.generation, renewed.generation)
        now = 110L
        assertEquals(IpcReply.Repeated(9), gate.request(42, renewed, 1) { error("must not replay") })
        assertEquals(IpcReply.Applied(10), gate.request(42, renewed, 2) { 10 })
        gate.revoke(renewed)
        assertNull(gate.renew(42, renewed))
        assertEquals(IpcReply.Refused, gate.request(42, renewed, 3) { error("revoked") })
    }

    @Test fun idleDoesNotPollAndExpiredOwnerCannotBeRenewedOrReviveApprovals() {
        var now = 0L
        val old = RuntimeIpcGate<Int>(42, { now }, ttlMs = 600_000L)
        val lease = old.connect(42, 2, 2)!!
        assertNull(leaseRenewalDelay(false, lease.expiresAtMs, now))
        assertEquals(480_000L, leaseRenewalDelay(true, lease.expiresAtMs, now))
        assertNull(old.renew(7, lease))
        now = 600_001L
        assertNull(old.renew(42, lease))
        val replacement = RuntimeIpcGate<Int>(42, { now })
        assertNull(replacement.renew(42, lease))
        assertEquals(IpcReply.Refused, replacement.request(42, lease, 1) { error("old owner") })
    }
}

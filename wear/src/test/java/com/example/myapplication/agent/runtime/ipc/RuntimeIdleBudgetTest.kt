package com.example.myapplication.agent.runtime.ipc

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RuntimeIdleBudgetTest {
    @Test fun virtualIdleDayNeverSchedulesLeaseRenewalButActiveLeaseIsBoundedAndCancellable() = runTest {
        val ttl = 600_000L
        val gate = RuntimeIpcGate<Int>(7, { testScheduler.currentTime }, ttlMs = ttl)
        val idleLease = checkNotNull(gate.connect(7, 2, 2))
        assertNull(leaseRenewalDelay(false, idleLease.expiresAtMs, testScheduler.currentTime))
        advanceTimeBy(24 * 60 * 60_000L)
        assertNull(gate.renew(7, idleLease))
        val activeLease = checkNotNull(gate.connect(7, 2, 2))
        var renewed = 0
        val active = launch {
            val delayMs = checkNotNull(leaseRenewalDelay(true, activeLease.expiresAtMs, testScheduler.currentTime))
            delay(delayMs)
            if (gate.renew(7, activeLease) != null) renewed++
        }
        runCurrent()
        advanceTimeBy(479_999)
        assertEquals(0, renewed)
        active.cancelAndJoin()
        advanceTimeBy(ttl * 2)
        assertEquals(0, renewed)
    }
}

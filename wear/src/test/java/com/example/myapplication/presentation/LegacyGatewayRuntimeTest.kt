package com.example.myapplication.presentation

import com.example.myapplication.agent.contract.RiskAssessment
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LegacyGatewayRuntimeTest {
    @Test fun cancellingLegacySessionSwitchDuringCollapseNeverApprovesTheNextSession() = runTest {
        val gateway = FakeAgentGateway()
        val runtime = LegacyGatewayRuntime(gateway, null, backgroundScope,
            StandardTestDispatcher(testScheduler), approvalTimeoutMs = 90_000L, collapseMs = 100L)
        val old = runtime.state.value.activeSessionId
        assertTrue(runtime.createAndSelect())
        val newSession = runtime.state.value.activeSessionId
        assertNotEquals(old, newSession)
        assertTrue(runtime.switchSession(old))
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            gateway.requestApproval("first", RiskAssessment())
        }
        val firstRequest = runtime.state.value.activeTask.pendingApproval!!.requestId
        assertTrue(runtime.approveTask(old, firstRequest))
        assertTrue(runtime.switchSession(newSession))
        val next = async(start = CoroutineStart.UNDISPATCHED) {
            gateway.requestApproval("next", RiskAssessment())
        }
        val newer = runtime.state.value.activeTask.pendingApproval!!.requestId
        assertNotEquals(firstRequest, newer)
        advanceTimeBy(150L)
        runCurrent()
        assertFalse(first.await())
        assertFalse(next.isCompleted)
        assertEquals(newer, runtime.state.value.activeTask.pendingApproval!!.requestId)
        assertFalse(runtime.approveTask(newSession, firstRequest))
        assertTrue(runtime.rejectTask(newSession, newer))
        assertFalse(next.await())
        runtime.close()
    }
}

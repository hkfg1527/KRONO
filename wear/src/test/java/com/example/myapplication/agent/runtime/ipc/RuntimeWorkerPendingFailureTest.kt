package com.example.myapplication.agent.runtime.ipc

import com.example.myapplication.agent.runtime.RuntimeResultUnknown
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RuntimeWorkerPendingFailureTest {
    @Test
    fun pendingAwaitFailureIsReportedBeforeIdleAndNeverReportsAResult() = runTest {
        val events = mutableListOf<String>()
        RuntimeWorkerReply.Pending<Boolean> {
            error("simulated pending failure")
        }.deliverIn(
            backgroundScope,
            onResult = { events += "result" },
            onPendingFinished = { events += "finished" },
            onPendingFailure = { failure ->
                assertTrue(failure is RuntimeResultUnknown)
                events += "unknown"
            },
        )

        runCurrent()
        assertEquals(listOf("unknown", "finished"), events)
    }
}

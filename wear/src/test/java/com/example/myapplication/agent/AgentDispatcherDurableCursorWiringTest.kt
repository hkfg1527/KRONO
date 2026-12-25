package com.example.myapplication.agent

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A04 red guard for the real evidence cursor seam.
 *
 * The durable Harness recorder returns a store cursor that is distinct from
 * HarnessEvent.sequence.  The Dispatcher must carry that value through the
 * invocation observation; otherwise Runtime cannot persist a trustworthy
 * evidence cursor during UNKNOWN recovery.  This is intentionally source-level
 * until the production seam is designed and wired by the single Runtime owner.
 */
class AgentDispatcherDurableCursorWiringTest {
    private val dispatcher = readProjectFile("src/main/java/com/example/myapplication/agent/AgentDispatcher.kt")
    private val observation = readProjectFile("src/main/java/com/example/myapplication/agent/runtime/InvocationObservation.kt")

    @Test
    fun dispatcherMustCaptureDurableRecorderCursorBeforeEmittingObservation() {
        assertTrue(
            "Dispatcher must retain StoredHarnessEvent.cursor when recording a durable event",
            dispatcher.contains("val storedHarnessEvent = harnessEventRecorder.record(event)") ||
                dispatcher.contains("val stored = harnessEventRecorder.record(event)")
        )
    }

    @Test
    fun invocationObservationMustCarryExplicitEvidenceCursor() {
        assertTrue(
            "InvocationObservation must expose an explicit durable Harness store cursor",
            Regex("val\\s+harnessStoreCursor\\s*:\\s*Long\\?").containsMatchIn(observation)
        )
    }
}

package com.example.myapplication.agent.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConsoleConnectionTrackerTest {

    @Test
    fun fastCompletionCannotLeaveClosedConnectionTracked() {
        val closed = mutableListOf<String>()
        lateinit var tracker: ConsoleConnectionTracker<String>
        tracker = ConsoleConnectionTracker(
            submit = { value ->
                // 模拟 submit 后 worker 立即完成并回调 closed。
                tracker.closed(value)
                true
            },
            close = { closed += it },
        )

        assertTrue(tracker.exec("fast"))
        assertEquals(0, tracker.size())
        assertEquals(emptyList<String>(), closed)
    }

    @Test
    fun rejectedConnectionIsRemovedAndClosed() {
        val closed = mutableListOf<String>()
        val tracker = ConsoleConnectionTracker<String>(
            submit = { false },
            close = { closed += it },
        )

        assertFalse(tracker.exec("rejected"))
        assertEquals(0, tracker.size())
        assertEquals(listOf("rejected"), closed)
    }

    @Test
    fun safeRequestPathDropsQueryParameters() {
        assertEquals("/api/ping", ConsoleServer.safeRequestPath("/api/ping?t=secret"))
        assertEquals("/", ConsoleServer.safeRequestPath(null))
        assertEquals("/", ConsoleServer.safeRequestPath("?t=secret"))
    }
}

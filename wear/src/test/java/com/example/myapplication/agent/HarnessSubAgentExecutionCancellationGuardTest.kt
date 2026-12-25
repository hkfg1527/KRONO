package com.example.myapplication.agent

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A06 red guard for cancellation after a nested-agent tool has crossed the
 * executor boundary.
 *
 * Approval cancellation and model-deadline cancellation already have explicit
 * terminal handling.  The final executePreparedTool call must have the same
 * Harness guarantee: if coroutine cancellation interrupts the actual tool,
 * the child invocation still emits TOOL_RESULT_RECORDED with UNKNOWN before
 * the cancellation propagates to SubAgentRunner.
 */
class HarnessSubAgentExecutionCancellationGuardTest {
    private val source = readProjectFile("src/main/java/com/example/myapplication/agent/AgentDispatcher.kt")

    @Test
    fun childExecutionCancellationMustRecordTerminalHarnessOutcome() {
        val body = slice("private suspend fun executeSubAgentTool(", "private fun rejectedToolResult(")
        val execution = body.indexOf("return try")
        assertTrue("child execution call must exist", execution >= 0)
        val tail = body.substring(execution)
        assertTrue(
            "cancellation after child dispatch must emit a terminal Harness event before rethrowing",
            Regex(
                "catch\\s*\\(\\s*cancelled\\s*:\\s*CancellationException\\s*\\)[\\s\\S]*?" +
                    "recordTerminal\\s*\\(\\s*HarnessToolOutcome\\.(UNKNOWN|NOT_RUN)"
            ).containsMatchIn(tail)
        )
    }

    private fun slice(startAnchor: String, endAnchor: String): String {
        assertTrue("missing start anchor: $startAnchor", source.contains(startAnchor))
        assertTrue("missing end anchor: $endAnchor", source.contains(endAnchor))
        val start = source.indexOf(startAnchor)
        val end = source.indexOf(endAnchor)
        assertTrue("anchor order is invalid", end > start)
        val body = source.substring(start, end)
        assertTrue("slice unexpectedly spans most of the file", body.length < source.length * 9 / 10)
        return body
    }
}

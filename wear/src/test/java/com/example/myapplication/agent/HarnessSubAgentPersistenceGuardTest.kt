package com.example.myapplication.agent

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A06 red guard for the nested-agent Harness path.
 *
 * The parent loop and nested child path must use the same DurableHarnessEventRecorder,
 * while keeping a separate delegation edge for replay and offline evaluation.
 */
class HarnessSubAgentPersistenceGuardTest {
    private val source = readProjectFile("src/main/java/com/example/myapplication/agent/AgentDispatcher.kt")

    @Test
    fun childToolPathMustEmitRequestedAndTerminalEventsToDurableRecorder() {
        val body = slice("private suspend fun executeSubAgentTool(", "private fun rejectedToolResult(")
        assertTrue(
            "child tool execution must use the durable Harness event callback",
            body.contains("recordToolHarness(") &&
                body.contains("HarnessEventKind.TOOL_REQUESTED") &&
                body.contains("HarnessEventKind.TOOL_RESULT_RECORDED")
        )
    }

    @Test
    fun childToolPathMustPreserveFailureAndUnknownOutcomes() {
        val body = slice("private suspend fun executeSubAgentTool(", "private fun rejectedToolResult(")
        assertTrue(
            "child tool path must classify durable failure/unknown outcomes",
            body.contains("HarnessToolOutcome.FAILED") &&
                body.contains("HarnessToolOutcome.UNKNOWN")
        )
    }

    @Test
    fun childToolPathCarriesDelegationEdgeIntoDurableRecorder() {
        val body = slice("private suspend fun executeSubAgentTool(", "private fun rejectedToolResult(")
        assertTrue(
            "child tool path must pass a delegation identity with the parent invocation",
            body.contains("delegationIdentity") && body.contains("harnessRecorder?.record")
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

package com.example.myapplication.agent

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A03 source guard for the nested-agent approval path.
 *
 * The top-level loop already treats a failed durable terminal write as UNKNOWN.
 * The child-agent path must keep the same invariant: an approval permit cannot
 * be reported as DECLINED/NOT_RUN after the journal write failed, and an
 * approved permit must be closed when the shared model-time budget expires.
 */
class AgentDispatcherSubAgentReceiptWiringGuardTest {
    private val source = readProjectFile("src/main/java/com/example/myapplication/agent/AgentDispatcher.kt")

    @Test
    fun childApprovalChecksTerminalWriteAndFallsBackToUnknown() {
        val body = slice("private suspend fun executeSubAgentTool(", "private fun rejectedToolResult(")
        assertTrue(
            "child approval must capture the durable terminal result",
            body.contains("val durableClosed = durablePermit?.let") &&
                body.contains("if (!durableClosed)")
        )
        assertTrue(
            "failed child terminal writes must return a structured UNKNOWN result",
            body.contains("unknownToolResult(") &&
                source.contains("put(\"status\", \"unknown\")") &&
                source.contains("put(\"error_type\", \"tool_result_unknown\")")
        )
    }

    @Test
    fun childApprovalCancellationClosesPermitBeforePropagating() {
        val body = slice("private suspend fun executeSubAgentTool(", "private fun rejectedToolResult(")
        val callback = body.indexOf("onRequireConfirmation?.invoke")
        val cancellation = body.indexOf("catch (cancelled: CancellationException)")
        assertTrue("approval callback must be wrapped for cancellation", callback >= 0 && cancellation > callback)
        assertTrue(
            "cancellation path must close the prepared invocation",
            body.substring(cancellation).contains("completePreparedToolInvocation")
        )
    }

    @Test
    fun childApprovalExpiryClosesPermitBeforeThrowing() {
        val body = slice("private suspend fun executeSubAgentTool(", "private fun rejectedToolResult(")
        val expiry = body.indexOf("catch (expired: ModelCallRejected)")
        assertTrue("child model-time expiry branch must exist", expiry >= 0)
        assertTrue(
            "approved child calls must seal NOT_RUN before model-time rejection",
            body.substring(expiry).contains("completePreparedToolInvocation") &&
                body.substring(expiry).contains("ToolInvocationOutcome.NOT_RUN")
        )
    }

    @Test
    fun unresolvedChildPreparationMustStayUnknown() {
        val body = slice("private suspend fun executeSubAgentTool(", "private fun rejectedToolResult(")
        val unresolved = body.indexOf("ToolInvocationPreparation.Unresolved")
        assertTrue(
            "child path must distinguish an existing intent without receipt from a clean NOT_RUN",
            unresolved >= 0
        )
        val branch = body.substring(unresolved, (unresolved + 420).coerceAtMost(body.length))
        assertTrue(
            "unresolved child preparation must return structured UNKNOWN",
            branch.contains("unknownToolResult") && branch.contains("HarnessToolOutcome.UNKNOWN")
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

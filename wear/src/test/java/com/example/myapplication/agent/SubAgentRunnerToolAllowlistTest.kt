package com.example.myapplication.agent

import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubAgentRunnerToolAllowlistTest {
    private fun definition(name: String) = ToolDefinition(name, "test tool", JSONObject())
    private fun call(id: String, name: String) = ToolCall(id, name, "{}")

    @Test
    fun emptyToolSetCannotExecuteAModelReturnedToolCall() = runTest {
        var requests = 0
        var executeCalls = 0
        val subject = SubAgentRunner(
            requestTurn = { _, tools ->
                assertTrue(tools.isEmpty())
                if (++requests == 1) SubAgentTurn("", toolCalls = listOf(call("hidden-1", "hidden_tool")))
                else SubAgentTurn("should not reach another model turn")
            },
            executeTool = { executeCalls += 1; ToolResult(it.id, it.name, "side effect") },
            availableTools = { emptyList() },
        )

        val report = subject.run(0, "system", "task", null)

        assertEquals(SubAgentReport.STATUS_ERROR, report.status)
        assertEquals("tool_not_exposed", report.errorType)
        assertEquals(0, report.toolCalls)
        assertEquals(1, requests)
        assertEquals(0, executeCalls)
    }

    @Test
    fun oneHiddenToolRejectsTheWholeBatchBeforeAnyToolExecutes() = runTest {
        var requests = 0
        val executeCalls = mutableListOf<String>()
        val subject = SubAgentRunner(
            requestTurn = { _, tools ->
                assertEquals(listOf("allowed_tool"), tools.map { it.name })
                if (++requests == 1) {
                    SubAgentTurn(
                        "",
                        toolCalls = listOf(
                            call("allowed-1", "allowed_tool"),
                            call("hidden-1", "hidden_tool"),
                        ),
                    )
                } else {
                    SubAgentTurn("should not reach another model turn")
                }
            },
            executeTool = { call ->
                executeCalls += call.name
                ToolResult(call.id, call.name, "side effect")
            },
            availableTools = { listOf(definition("allowed_tool")) },
        )

        val report = subject.run(0, "system", "task", null)

        assertEquals(SubAgentReport.STATUS_ERROR, report.status)
        assertEquals("tool_not_exposed", report.errorType)
        assertEquals(0, report.toolCalls)
        assertEquals(1, requests)
        assertTrue("the valid sibling call must not run when the batch includes a hidden name", executeCalls.isEmpty())
    }

    @Test
    fun exposedToolStillExecutesAndReturnsItsReceipt() = runTest {
        var requests = 0
        val executeCalls = mutableListOf<String>()
        val subject = SubAgentRunner(
            requestTurn = { _, tools ->
                assertEquals(listOf("allowed_tool"), tools.map { it.name })
                if (++requests == 1) SubAgentTurn("", toolCalls = listOf(call("allowed-1", "allowed_tool")))
                else SubAgentTurn("done")
            },
            executeTool = { call ->
                executeCalls += call.name
                ToolResult(call.id, call.name, "completed")
            },
            availableTools = { listOf(definition("allowed_tool")) },
        )

        val report = subject.run(0, "system", "task", null)

        assertEquals(SubAgentReport.STATUS_SUCCESS, report.status)
        assertEquals(1, report.toolCalls)
        assertEquals(listOf("allowed_tool"), executeCalls)
        assertEquals(2, requests)
    }

    @Test
    fun exposedPortableWireAliasIsAcceptedForItsRegisteredTool() = runTest {
        var requests = 0
        var executedName: String? = null
        val subject = SubAgentRunner(
            requestTurn = { _, tools ->
                assertEquals(listOf("fs.write"), tools.map { it.name })
                if (++requests == 1) {
                    SubAgentTurn("", toolCalls = listOf(call("portable-1", "fs_write")))
                } else {
                    SubAgentTurn("done")
                }
            },
            executeTool = { call ->
                executedName = call.name
                ToolResult(call.id, call.name, "completed")
            },
            availableTools = { listOf(definition("fs.write")) },
        )

        val report = subject.run(0, "system", "write", null)

        assertEquals(SubAgentReport.STATUS_SUCCESS, report.status)
        assertEquals(1, report.toolCalls)
        assertEquals("fs_write", executedName)
        assertEquals(2, requests)
    }
}

package com.example.myapplication.agent

import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubAgentFolioContextProjectionTest {
    @Test
    fun requestToolSchemasAreSelectedOnlyFromTheAlreadyAvailableSet() = runTest {
        var receivedTools: List<ToolDefinition> = emptyList()
        val allowedTools = listOf(
            ToolDefinition("cedar_search", "Search cedar records", JSONObject()),
            ToolDefinition("calendar_list", "List calendar events", JSONObject()),
            ToolDefinition(SubAgentPolicy.TOOL_NAME, "Delegate a task", JSONObject()),
        )
        val subject = SubAgentRunner(
            requestTurn = { _, tools ->
                receivedTools = tools
                SubAgentTurn(content = "done")
            },
            executeTool = { error("no tool should execute") },
            availableTools = { allowedTools },
        )

        val report = subject.run(0, "system", "cedar", null)

        assertEquals(SubAgentReport.STATUS_SUCCESS, report.status)
        assertEquals(listOf("cedar_search"), receivedTools.map { it.name })
        assertTrue(receivedTools.all { candidate -> allowedTools.any { it === candidate } })
        assertFalse(receivedTools.any { it.name == SubAgentPolicy.TOOL_NAME })
    }

    @Test
    fun oldUnknownReceiptIsMaterializedButUnselectedOldToolOutputIsOmitted() = runTest {
        var responseOrdinal = 0
        var finalRequest: List<ChatMessage> = emptyList()
        val subject = SubAgentRunner(
            requestTurn = { history, _ ->
                responseOrdinal += 1
                if (responseOrdinal == 22) finalRequest = history
                if (responseOrdinal <= 21) {
                    val call = ToolCall(
                        id = "call-$responseOrdinal",
                        name = "probe",
                        arguments = "{\"ordinal\":$responseOrdinal}",
                    )
                    SubAgentTurn(content = "", toolCalls = listOf(call))
                } else {
                    SubAgentTurn(content = "done")
                }
            },
            executeTool = { call ->
                val output = when (call.id) {
                    "call-3" -> "UNKNOWN old-proof"
                    "call-4" -> "NOT_RUN old-proof"
                    "call-5" -> "irrelevant-old-result"
                    else -> "ok-${call.id}"
                }
                ToolResult(call.id, call.name, output)
            },
            availableTools = { listOf(ToolDefinition("probe", "Probe records", JSONObject())) },
        )

        val report = subject.run(0, "system", "process the task", null)

        assertEquals(SubAgentReport.STATUS_SUCCESS, report.status)
        assertEquals(22, responseOrdinal)
        assertTrue("old UNKNOWN evidence must be selected into the model request", finalRequest.any {
            it.role == AgentRole.TOOL && it.content == "UNKNOWN old-proof"
        })
        assertTrue("old NOT_RUN evidence must be selected into the model request", finalRequest.any {
            it.role == AgentRole.TOOL && it.content == "NOT_RUN old-proof"
        })
        assertFalse("unselected old tool output should not be sent", finalRequest.any {
            it.content == "irrelevant-old-result"
        })
        finalRequest.forEachIndexed { index, message ->
            if (message.role == AgentRole.TOOL) {
                val owner = finalRequest.subList(0, index).lastOrNull {
                    it.role == AgentRole.ASSISTANT && it.toolCalls.orEmpty().any { call -> call.id == message.toolCallId }
                }
                assertTrue("every retained tool receipt must keep its assistant call", owner != null)
            }
            if (message.role == AgentRole.ASSISTANT && !message.toolCalls.isNullOrEmpty()) {
                val followingReceipts = finalRequest.drop(index + 1).takeWhile { it.role == AgentRole.TOOL }
                assertTrue("the selected assistant/tool group must remain complete", message.toolCalls.all { call ->
                    followingReceipts.any { receipt -> receipt.toolCallId == call.id }
                })
            }
        }
    }
}

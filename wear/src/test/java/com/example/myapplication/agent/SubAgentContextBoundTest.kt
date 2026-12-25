package com.example.myapplication.agent

import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

class SubAgentContextBoundTest {
    private fun call(id: String) = ToolCall(id = id, name = "probe", arguments = "{}")

    /** Match the JSON shape emitted by ChatMessage.toOpenAiMap without Android org.json stubs. */
    private fun jsonWireSize(messages: List<ChatMessage>): Int =
        jsonValue(messages.map { it.toOpenAiMap() }).toByteArray(StandardCharsets.UTF_8).size

    private fun jsonValue(value: Any?): String = when (value) {
        null -> "null"
        is String -> "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\""
        is Number, is Boolean -> value.toString()
        is Map<*, *> -> value.entries.joinToString(prefix = "{", postfix = "}") {
            jsonValue(it.key.toString()) + ":" + jsonValue(it.value)
        }
        is Iterable<*> -> value.joinToString(prefix = "[", postfix = "]") { jsonValue(it) }
        else -> error("Unsupported wire value: ${value::class.java.name}")
    }

    @Test
    fun boundedViewKeepsTaskAndRecoveryEvidenceWithinLimits() {
        val history = buildList {
            add(ChatMessage(AgentRole.SYSTEM, "system"))
            add(ChatMessage(AgentRole.USER, "original task"))
            repeat(8) { index ->
                val id = "call-$index"
                add(ChatMessage(AgentRole.ASSISTANT, toolCalls = listOf(call(id))))
                add(ChatMessage(AgentRole.TOOL, "ok-$index", toolCallId = id, name = "probe"))
            }
            add(ChatMessage(AgentRole.ASSISTANT, toolCalls = listOf(call("recovery"))))
            add(ChatMessage(AgentRole.TOOL, "UNKNOWN", toolCallId = "recovery", name = "probe"))
        }

        val bounded = ConversationWindow.boundSubAgentHistory(history, maxMessages = 6, maxChars = 512)

        assertTrue(bounded.size <= 6)
        assertTrue(jsonWireSize(bounded) <= 512)
        assertEquals(AgentRole.SYSTEM, bounded.first().role)
        assertEquals("original task", bounded[1].content)
        assertTrue("UNKNOWN recovery evidence must survive tail trimming", bounded.any { it.content == "UNKNOWN" })
        bounded.forEachIndexed { index, message ->
            if (message.role == AgentRole.TOOL) {
                assertTrue("tool receipt cannot be the first message", index > 0)
                assertTrue("tool receipt must follow an assistant call", bounded[index - 1].role == AgentRole.ASSISTANT)
            }
        }
    }

    @Test
    fun oversizedReasoningCannotBypassThePayloadBudget() {
        val history = listOf(
            ChatMessage(AgentRole.SYSTEM, "system"),
            ChatMessage(AgentRole.USER, "original task"),
            ChatMessage(AgentRole.ASSISTANT, content = "short", reasoningContent = "r".repeat(512)),
        )

        val bounded = ConversationWindow.boundSubAgentHistory(
            history,
            maxMessages = 8,
            maxChars = 128,
        )

        assertTrue("reasoning and JSON structure must fit the declared payload budget", jsonWireSize(bounded) <= 128)
        assertEquals("original task", bounded.first { it.role == AgentRole.USER }.content)
    }

    @Test
    fun oversizedHistoricalToolArgumentsCannotBypassThePayloadBudget() {
        val call = ToolCall(
            id = "large-call",
            name = "probe",
            arguments = "{\"value\":\"${"x".repeat(512)}\"}",
        )
        val history = listOf(
            ChatMessage(AgentRole.SYSTEM, "system"),
            ChatMessage(AgentRole.USER, "original task"),
            ChatMessage(AgentRole.ASSISTANT, toolCalls = listOf(call)),
            ChatMessage(AgentRole.TOOL, "done", toolCallId = call.id, name = call.name),
        )

        val bounded = ConversationWindow.boundSubAgentHistory(
            history,
            maxMessages = 8,
            maxChars = 128,
        )

        assertTrue("tool arguments and JSON structure must fit the declared payload budget", jsonWireSize(bounded) <= 128)
        assertFalse("oversized call should not be forwarded verbatim", bounded.any { message ->
            message.toolCalls.orEmpty().any { it.id == call.id && it.arguments == call.arguments }
        })
        assertFalse("dropping a call must also drop its receipt", bounded.any { it.toolCallId == call.id })
    }

    @Test
    fun oversizedRecoveryCallFailsClosedWithoutRewritingCallOrReceipt() {
        val call = ToolCall(
            id = "unknown-call",
            name = "probe",
            arguments = "{\"value\":\"${"x".repeat(512)}\"}",
        )
        val history = listOf(
            ChatMessage(AgentRole.SYSTEM, "system"),
            ChatMessage(AgentRole.USER, "original task"),
            ChatMessage(AgentRole.ASSISTANT, toolCalls = listOf(call)),
            ChatMessage(AgentRole.TOOL, "UNKNOWN", toolCallId = call.id, name = call.name),
        )

        val result = runCatching {
            ConversationWindow.boundSubAgentHistory(history, maxMessages = 8, maxChars = 256)
        }

        assertTrue("recovery evidence that cannot fit must fail closed", result.exceptionOrNull() is IllegalArgumentException)
        assertEquals("original call args must remain intact", call.arguments, history[2].toolCalls!!.single().arguments)
        assertEquals("UNKNOWN receipt must remain in source history", "UNKNOWN", history[3].content)
    }

    @Test
    fun oversizedHistoricalImageUrlCannotBypassThePayloadBudget() {
        val imageUrl = "data:image/png;base64,${"a".repeat(512)}"
        val history = listOf(
            ChatMessage(AgentRole.SYSTEM, "system"),
            ChatMessage(AgentRole.USER, "original task"),
            ChatMessage(AgentRole.USER, "older image", imageDataUrls = listOf(imageUrl)),
        )

        val bounded = ConversationWindow.boundSubAgentHistory(
            history,
            maxMessages = 8,
            maxChars = 128,
        )

        assertTrue("image URLs and JSON structure must fit the declared payload budget", jsonWireSize(bounded) <= 128)
        assertFalse("oversized image attachment must be omitted as a whole", bounded.any { it.imageDataUrls.isNotEmpty() })
    }

    @Test
    fun notRunRecoveryReceiptSurvivesWhenNewerTurnDoesNotFit() {
        val recovery = call("not-run-call")
        val recent = ToolCall("large-recent", "probe", "{\"value\":\"${"x".repeat(512)}\"}")
        val history = listOf(
            ChatMessage(AgentRole.SYSTEM, "system"),
            ChatMessage(AgentRole.USER, "original task"),
            ChatMessage(AgentRole.ASSISTANT, toolCalls = listOf(recovery)),
            ChatMessage(AgentRole.TOOL, "NOT_RUN", toolCallId = recovery.id, name = recovery.name),
            ChatMessage(AgentRole.ASSISTANT, toolCalls = listOf(recent)),
            ChatMessage(AgentRole.TOOL, "ok", toolCallId = recent.id, name = recent.name),
        )

        val bounded = ConversationWindow.boundSubAgentHistory(history, maxMessages = 4, maxChars = 512)

        assertTrue(bounded.any { it.toolCallId == recovery.id && it.content == "NOT_RUN" })
        assertFalse(bounded.any { it.toolCallId == recent.id })
        assertTrue(jsonWireSize(bounded) <= 512)
    }

    @Test
    fun oversizedRequiredSystemOrTaskFailsClosed() {
        val history = listOf(
            ChatMessage(AgentRole.SYSTEM, "s".repeat(512)),
            ChatMessage(AgentRole.USER, "original task"),
        )

        val result = runCatching {
            ConversationWindow.boundSubAgentHistory(history, maxMessages = 8, maxChars = 128)
        }

        assertTrue("required prompt content must not be silently truncated", result.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun runnerCompactsItsMutableHistoryAfterLongToolLoop() = runTest {
        val seenSizes = mutableListOf<Int>()
        var turn = 0
        val subject = SubAgentRunner(
            requestTurn = { history, _ ->
                seenSizes += history.size
                if (turn++ < 40) {
                    val id = "distinct-$turn"
                    SubAgentTurn(content = "", toolCalls = listOf(
                        ToolCall(id, "probe", "{\"turn\":$turn}")
                    ))
                } else {
                    SubAgentTurn(content = "done")
                }
            },
            executeTool = { ToolResult(it.id, it.name, "ok") },
            availableTools = { listOf(ToolDefinition("probe", "probe", JSONObject())) },
            clock = { 1_000L },
            timeoutMs = 5_000L,
        )

        val report = subject.run(0, "system", "task", null)

        assertEquals(SubAgentReport.STATUS_SUCCESS, report.status)
        assertTrue("every request must stay within the nested-agent cap", seenSizes.all {
            it <= ConversationWindow.DEFAULT_SUBAGENT_MAX_MESSAGES
        })
        assertTrue(
            "long loops should send the bounded hot window plus selected old evidence, not the full 64-message cap",
            seenSizes.maxOrNull()!! in 32 until ConversationWindow.DEFAULT_SUBAGENT_MAX_MESSAGES
        )
        assertTrue("the system prompt must remain present", seenSizes.last() >= 2)
    }
}

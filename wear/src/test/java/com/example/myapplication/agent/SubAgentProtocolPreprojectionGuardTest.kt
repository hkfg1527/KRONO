package com.example.myapplication.agent

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Stage 3 guard for the non-OpenAI child request path.
 *
 * SubAgentRunner already hands Dispatcher a request-scoped, bounded projection.
 * The Anthropic/Gemini/Responses branch must mark that input as preprojected;
 * otherwise buildProtocolRequestSpec applies a second tail trim and can remove
 * selected UNKNOWN/NOT_RUN evidence.  This guard intentionally checks the
 * production call site rather than only the pure builder default.
 */
class SubAgentProtocolPreprojectionGuardTest {
    private val source = readProjectFile("src/main/java/com/example/myapplication/agent/AgentDispatcher.kt")

    private fun preferences(): AgentPreferences = AgentPreferences(FakeSharedPreferences()).apply {
        baseUrl = "https://api.example.test/v1"
        apiKey = "test-key"
        modelName = "test-model"
        streamMode = false
        maxContextTurns = 1
    }

    private fun projectedHistory(): List<ChatMessage> = listOf(
        ChatMessage(role = AgentRole.SYSTEM, content = "system"),
        ChatMessage(role = AgentRole.USER, content = "original task"),
        ChatMessage(
            role = AgentRole.ASSISTANT,
            toolCalls = listOf(ToolCall(id = "old-call", name = "get_device_status", arguments = "{}"))
        ),
        ChatMessage(
            role = AgentRole.TOOL,
            toolCallId = "old-call",
            name = "get_device_status",
            content = "{\"status\":\"UNKNOWN\",\"error_type\":\"tool_result_unknown\"}"
        ),
        ChatMessage(role = AgentRole.USER, content = "recent question"),
        ChatMessage(role = AgentRole.ASSISTANT, content = "recent answer"),
        ChatMessage(role = AgentRole.USER, content = "latest question"),
        ChatMessage(role = AgentRole.ASSISTANT, content = "latest answer")
    )

    @Test
    fun childProtocolRequestReusesProjectedHistoryWithoutSecondTrim() {
        val start = source.indexOf("private suspend fun requestSubAgentTurn(")
        assertTrue("requestSubAgentTurn must remain the child protocol entry point", start >= 0)
        val end = source.indexOf("\n    private ", start + 1)
        assertTrue("requestSubAgentTurn body must be bounded", end > start)
        val body = source.substring(start, end)
        val call = body.indexOf("val spec = buildProtocolRequestSpec(")
        assertTrue("non-OpenAI child path must call buildProtocolRequestSpec", call >= 0)
        val callEnd = body.indexOf("\n                )", call)
        assertTrue("protocol spec call must have a closed argument list", callEnd > call)
        val args = body.substring(call, callEnd)
        assertTrue(
            "child protocol requests must set preprojectedContext=true to avoid a second tail trim",
            args.contains("preprojectedContext = true")
        )
    }

    @Test
    fun projectedRecoveryEvidenceSurvivesAnthropicGeminiAndResponsesEncoding() {
        val protocols = listOf(
            ApiProtocol.ANTHROPIC_MESSAGES,
            ApiProtocol.GEMINI_NATIVE,
            ApiProtocol.OPENAI_RESPONSES
        )
        protocols.forEach { protocol ->
            val spec = buildProtocolRequestSpec(
                preferences = preferences(),
                history = projectedHistory(),
                toolDefinitions = emptyList(),
                protocol = protocol,
                preprojectedContext = true
            )
            assertTrue(
                "$protocol payload must retain selected UNKNOWN recovery evidence",
                spec.body.toString().contains("UNKNOWN")
            )
        }
    }
}

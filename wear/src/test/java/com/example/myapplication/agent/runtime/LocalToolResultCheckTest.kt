package com.example.myapplication.agent.runtime

import com.example.myapplication.agent.AgentRole
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.ToolCall
import com.example.myapplication.agent.session.SessionCodec
import org.junit.Assert.assertEquals
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class LocalToolResultCheckTest {
    @Test fun onlyActualToolReceiptsSurviveCodecRoundTripWithoutCrossSessionLeakage() {
        val raw = """{"status":"error","error_type":"tool_result_unknown"}"""
        val unknown = ChatMessage(AgentRole.TOOL, raw, toolCallId = "fixture-1", toolError = true)
        val spoof = unknown.copy(role = AgentRole.ASSISTANT)
        val missingId = unknown.copy(toolCallId = null)
        val calls = ChatMessage(AgentRole.ASSISTANT, toolCalls = listOf(
            ToolCall("fixture-1", "fixture.read", "{}"), ToolCall("fixture-2", "fixture.read", "{}")
        ))
        val success = unknown.copy(toolCallId = "fixture-2", content = """{"status":"success"}""", toolError = false)
        val a = ChatSession(id = "a", title = "a", history = listOf(calls, unknown, spoof, missingId, success))
        val b = ChatSession(id = "b", title = "b", history = listOf(calls, spoof, success))
        val restored = requireNotNull(SessionCodec.decode(SessionCodec.encode(listOf(a, b), b.id)))
        assertEquals("b", restored.activeSessionId)
        assertEquals(1, localToolResultCheck(restored.sessions.single { it.id == "a" }.history))
        assertEquals(0, localToolResultCheck(restored.sessions.single { it.id == "b" }.history))
        assertEquals(0, localToolResultCheck(emptyList()))
    }
}

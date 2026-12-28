package com.example.myapplication.agent.runtime.ipc

import com.example.myapplication.agent.AgentRole
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.ToolCall
import com.example.myapplication.agent.ToolDispatchLedger
import com.example.myapplication.agent.session.SessionCodec
import org.junit.Assert.*
import org.junit.Test

class TaskEffectReplayTest {
    @Test fun serializedHistoryAndNewLeaseDoNotResetInMemoryTurnLedger() {
        val ledger = ToolDispatchLedger()
        val gate = RuntimeIpcGate<Boolean>(7, { 0L })
        val old = checkNotNull(gate.connect(7, 2, 2))
        val first = ToolCall("first", "fixture.write", """{"content":"fixture"}""")
        var effects = 0
        fun apply(call: ToolCall): Boolean {
            if (ledger.claim(call) != null) return false
            effects++
            return true
        }
        assertEquals(IpcReply.Applied(true), gate.request(7, old, 1) { apply(first) })
        val folded = ChatSession(id = "fixture", title = "Compacted",
            history = listOf(ChatMessage(AgentRole.ASSISTANT, "Existing actions summarized")))
        val restored = checkNotNull(SessionCodec.decode(SessionCodec.encode(listOf(folded), folded.id)))
        assertEquals(folded.id, restored.activeSessionId)
        gate.revoke(old)
        val renewed = checkNotNull(gate.connect(7, 2, 2))
        assertEquals(IpcReply.Refused, gate.request(7, old, 2) { error("previous lease") })
        assertEquals(IpcReply.Applied(false), gate.request(7, renewed, 1) { apply(first.copy(id = "new-id")) })
        assertEquals(IpcReply.Repeated(false), gate.request(7, renewed, 1) { error("duplicate sequence") })
        assertEquals(1, effects)
        assertNull(ToolDispatchLedger().claim(first)) // explicit new turn only
    }

    @Test fun repeatedStreamPiecesDoNotMultiplyDuplicateReceipts() {
        val ledger = ToolDispatchLedger()
        val calls = List(40) { ToolCall("same-id", "fixture.write", """{"fixture":1}""") }
        val batch = ledger.normalize(calls)
        assertEquals(1, batch.calls.size)
        assertTrue(batch.conflictingIds.isEmpty())
        assertNull(ledger.claim(batch.calls.single()))
        assertEquals("duplicate_tool_id", ledger.claim(calls.last()))
    }
}

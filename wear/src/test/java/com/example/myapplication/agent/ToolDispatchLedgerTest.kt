package com.example.myapplication.agent

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class ToolDispatchLedgerTest {
    @Test fun repeatedIdsAndPayloadsAreDeniedAcrossRetriesAndFreshUserTurnIsIndependent() {
        val ledger = ToolDispatchLedger()
        val save = ToolCall("provider-a", "fixture.write", """{"a":1,"b":"x"}""")
        val otherId = ToolCall("provider-b", "fixture.write", """{ "b": "x", "a": 1 }""")
        val batch = ledger.normalize(listOf(save, save, save.copy(arguments = "{}")))
        assertEquals(listOf(save), batch.calls)
        assertEquals("conflicting_tool_id", ledger.claim(save, ambiguousId = save.id in batch.conflictingIds))
        assertNull(ledger.claim(save))
        assertEquals("duplicate_tool_id", ledger.claim(save.copy(arguments = "{}")))
        assertEquals("duplicate_tool_operation", ledger.claim(otherId))
        assertNull(ToolDispatchLedger().claim(otherId))
        assertNull(ledger.claim(ToolCall("gemini-1", "fs.read", "{}"), syntheticId = true))
        assertNull(ledger.claim(ToolCall("gemini-1", "fs.read", "{}"), syntheticId = true))
    }

    @Test fun aToolThatLostItsReceiptIsNotInvokedAgainWithNewId() = runBlocking {
        var turn = 0
        var executions = 0
        val first = ToolCall("a", "fixture.write", "{}")
        val runner = SubAgentRunner(
            requestTurn = { history, _ ->
                when (++turn) {
                    1 -> SubAgentTurn("", toolCalls = listOf(first, first))
                    2 -> SubAgentTurn("", toolCalls = listOf(first.copy(id = "b")))
                    else -> {
                        assertTrue(history.any { it.content?.contains("duplicate_tool_operation") == true })
                        SubAgentTurn("verified")
                    }
                }
            },
            executeTool = { executions++; throw java.io.IOException("fixture wrote, ack lost") },
            availableTools = { listOf(ToolDefinition("fixture.write", "fixture", org.json.JSONObject())) },
        )
        runner.run(0, "local fixture", "check", null)
        assertEquals(1, executions)
        assertEquals(3, turn)
    }
}

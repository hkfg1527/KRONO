package com.example.myapplication.agent

import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class DelegationIdentityTest {
    @Test fun repeatedProviderIdCannotDelegateTwiceButNewIdsStillSpendTaskBudget() {
        val ledger = ToolDispatchLedger()
        val budget = TaskBudgetCounter(2, 1, 10)
        val first = ToolCall("provider-1", SubAgentPolicy.TOOL_NAME, """{"task":"inspect fixture"}""")
        fun dispatch(call: ToolCall): Boolean = ledger.claim(call) == null && budget.tryConsume()
        assertTrue(dispatch(first))
        assertFalse(dispatch(first))
        assertFalse(dispatch(first.copy(arguments = "{}")))
        assertEquals(1, budget.used)
        assertTrue(dispatch(first.copy(id = "provider-2")))
        assertFalse(dispatch(first.copy(id = "provider-3")))
        assertEquals(2, budget.used)
    }

    @Test fun providerRecycledSyntheticPositionIsNotAFalseDuplicate() {
        val ledger = ToolDispatchLedger()
        val call = ToolCall("synthetic-0", SubAgentPolicy.TOOL_NAME, "{}")
        assertNull(ledger.claim(call, syntheticId = true))
        assertNull(ledger.claim(call, syntheticId = true))
    }

    @Test fun explicitDenialCannotBeResubmittedByChangingCallIdOrJsonOrder() {
        val ledger = ToolDispatchLedger()
        val denied = ToolCall("request-a", "fixture.write", """{"target":"fixture","value":1}""")
        assertNull(ledger.claim(denied)) // claim occurs before approval, including denial
        assertEquals("duplicate_tool_id", ledger.claim(denied))
        assertEquals("duplicate_tool_operation", ledger.claim(
            denied.copy(id = "request-b", arguments = """{"value":1,"target":"fixture"}""")))
        assertNull(ToolDispatchLedger().claim(denied)) // separate, explicit new user task
    }
}

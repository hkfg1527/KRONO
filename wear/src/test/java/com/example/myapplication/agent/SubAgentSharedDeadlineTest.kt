package com.example.myapplication.agent

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SubAgentSharedDeadlineTest {
    @Test fun elapsedSleepBeyondSharedDeadlinePreventsAnotherModelOrToolDispatch() = runBlocking {
        var now = 0L
        val budget = TaskBudget(TaskBudgetCounter(4), ModelCallBudget(4, 3), 2) { now }
        budget.remainingModelMs()
        var requests = 0
        var executions = 0
        val runner = SubAgentRunner(
            requestTurn = { _, _ ->
                requests++
                now = 2_000L // clock advanced while waiting for model/approval
                SubAgentTurn("", toolCalls = listOf(ToolCall("id", "fixture", "{}")))
            },
            executeTool = { executions++; error("expired tool dispatch") },
            availableTools = { emptyList() },
            clock = { now },
            sharedRemainingMs = budget::remainingModelMs,
        )
        now = 1_750L // a later child does not receive a fresh 2s window
        val report = runner.run(0, "local fixture", "test", null)
        assertEquals(SubAgentReport.ERROR_TIMEOUT, report.errorType)
        assertEquals(1, requests)
        assertEquals(0, executions)
        assertEquals(SubAgentReport.ERROR_TIMEOUT, runner.run(0, "fixture", "late", null).errorType)
        assertEquals(1, requests)
    }
}

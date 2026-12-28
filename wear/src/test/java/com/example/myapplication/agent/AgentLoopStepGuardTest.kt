package com.example.myapplication.agent

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.json.JSONObject

class AgentLoopStepGuardTest {

    @Test
    fun stepBudgetGate_allowsBeforeLimitAndHaltsAtOrAboveMaxSteps() {
        assertEquals(StepBudgetDecision.CONTINUE, StepBudgetGate.check(stepCount = 0, maxSteps = 24))
        assertEquals(
            "maxSteps - 1 仍应允许继续",
            StepBudgetDecision.CONTINUE,
            StepBudgetGate.check(stepCount = 23, maxSteps = 24)
        )
        assertEquals(
            "达到 maxSteps 必须硬熔断",
            StepBudgetDecision.HALT,
            StepBudgetGate.check(stepCount = 24, maxSteps = 24)
        )
        assertEquals(
            "超过 maxSteps 必须硬熔断",
            StepBudgetDecision.HALT,
            StepBudgetGate.check(stepCount = 30, maxSteps = 24)
        )

        // 边界夹取：maxSteps <= 0 夹到 MIN_MAX_STEPS (1)
        assertEquals(StepBudgetGate.MIN_MAX_STEPS, StepBudgetGate.clampMaxSteps(0))
        assertEquals(StepBudgetGate.MIN_MAX_STEPS, StepBudgetGate.clampMaxSteps(-5))
        assertEquals(StepBudgetGate.MAX_MAX_STEPS, StepBudgetGate.clampMaxSteps(999))
        assertEquals(StepBudgetDecision.HALT, StepBudgetGate.check(stepCount = 1, maxSteps = 0))
    }

    @Test
    fun subAgentRunner_clampsDepthAndIdleSpinLimitsCleanly() = runTest {
        assertEquals(SubAgentRunner.MIN_DEPTH, SubAgentRunner.clampMaxDepth(-2))
        assertEquals(SubAgentRunner.MAX_DEPTH_LIMIT, SubAgentRunner.clampMaxDepth(99))
        assertEquals(2, SubAgentRunner.clampMaxDepth(2))

        assertEquals(SubAgentRunner.MIN_IDLE_SPIN_LIMIT, SubAgentRunner.clampIdleSpinLimit(0))
        assertEquals(SubAgentRunner.MAX_IDLE_SPIN_LIMIT, SubAgentRunner.clampIdleSpinLimit(50))
        assertEquals(4, SubAgentRunner.clampIdleSpinLimit(4))

        val clampedRunner = SubAgentRunner(
            requestTurn = { _, _ ->
                SubAgentTurn(
                    content = "",
                    toolCalls = listOf(ToolCall(id = "c1", name = "get_device_status", arguments = "{}"))
                )
            },
            executeTool = { ToolResult(it.id, it.name, "ok") },
            // The runner now fails closed when the model asks for a tool that was not
            // exposed in this round. Expose the fixture tool so this test exercises the
            // idle-spin clamp rather than the allowlist guard.
            availableTools = { listOf(ToolDefinition("get_device_status", "fixture", JSONObject())) },
            idleSpinStopAfter = 1,
            subagentMaxDepth = 99
        )

        assertEquals(SubAgentRunner.MIN_IDLE_SPIN_LIMIT, clampedRunner.effectiveIdleSpinLimit)
        assertEquals(SubAgentRunner.MAX_DEPTH_LIMIT, clampedRunner.effectiveMaxDepth)

        val report = clampedRunner.run(parentDepth = 0, systemPrompt = "sys", task = "loop", focus = null)
        assertEquals(SubAgentReport.ERROR_IDLE_SPIN, report.errorType)
        assertEquals(
            "idleSpinStopAfter=1 夹到 2 后应在连续第 2 次相同调用时收口",
            2,
            report.toolCalls
        )
    }
}

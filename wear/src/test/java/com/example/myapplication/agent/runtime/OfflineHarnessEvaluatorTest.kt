package com.example.myapplication.agent.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineHarnessEvaluatorTest {
    @Test
    fun successfulToolRoundTripPassesDeterministicallyWithoutPromotingCandidate() {
        val input = OfflineHarnessCase(
            caseId = "success-round-trip",
            kind = OfflineHarnessCaseKind.SUCCESSFUL_TOOL_CYCLE,
            events = listOf(
                event(1, HarnessEventKind.TASK_STARTED),
                event(2, HarnessEventKind.MODEL_TURN_STARTED),
                event(
                    3,
                    HarnessEventKind.TOOL_REQUESTED,
                    detailCode = "run_shell",
                    invocationId = "invoke-1",
                ),
                event(
                    4,
                    HarnessEventKind.TOOL_RESULT_RECORDED,
                    detailCode = "run_shell",
                    toolOutcome = HarnessToolOutcome.REPORTED_OK,
                    invocationId = "invoke-1",
                ),
                event(
                    5,
                    HarnessEventKind.TASK_STOPPED,
                    stopReason = HarnessStopReason.COMPLETED,
                    detailCode = "completed",
                ),
            ),
        )

        val first = OfflineHarnessEvaluator.evaluate(
            candidateVersion = "candidate-1",
            rollbackTarget = "baseline-1",
            cases = completeCases(input),
        )
        val second = OfflineHarnessEvaluator.evaluate(
            candidateVersion = "candidate-1",
            rollbackTarget = "baseline-1",
            cases = completeCases(input),
        )

        assertEquals(first, second)
        assertEquals(OfflineHarnessDecision.PASS, first.decision)
        assertEquals("candidate-1", first.candidateVersion)
        assertEquals("baseline-1", first.rollbackTarget)
        assertFalse(first.automaticPromotionPerformed)
        assertTrue(first.caseResults.first { it.caseId == input.caseId }.reasons.isEmpty())
    }

    @Test
    fun successfulCycleRequiresSameInvocationAndExplicitReportedOkOutcome() {
        val request = event(
            3,
            HarnessEventKind.TOOL_REQUESTED,
            detailCode = "run_shell",
            invocationId = "invoke-1",
        )
        val nonSuccessfulOutcomes = listOf(
            HarnessToolOutcome.FAILED,
            HarnessToolOutcome.DECLINED,
            HarnessToolOutcome.UNKNOWN,
            HarnessToolOutcome.NOT_RUN,
            null,
        )

        nonSuccessfulOutcomes.forEach { outcome ->
            val blocked = evaluate(
                OfflineHarnessCaseKind.SUCCESSFUL_TOOL_CYCLE,
                listOf(
                    event(1, HarnessEventKind.TASK_STARTED),
                    event(2, HarnessEventKind.MODEL_TURN_STARTED),
                    request,
                    event(
                        4,
                        HarnessEventKind.TOOL_RESULT_RECORDED,
                        detailCode = "run_shell",
                        toolOutcome = outcome,
                        invocationId = "invoke-1",
                    ),
                    event(5, HarnessEventKind.TASK_STOPPED, stopReason = HarnessStopReason.COMPLETED),
                ),
            )

            assertEquals(OfflineHarnessDecision.BLOCK, blocked.decision)
            assertTrue(
                blocked.caseResults.first { it.caseId == "case" }.reasons
                    .contains(OfflineHarnessFailureCode.TOOL_RESULT_OUTCOME_NOT_REPORTED_OK),
            )
        }

        val mismatchedInvocation = evaluate(
            OfflineHarnessCaseKind.SUCCESSFUL_TOOL_CYCLE,
            listOf(
                event(1, HarnessEventKind.TASK_STARTED),
                event(2, HarnessEventKind.MODEL_TURN_STARTED),
                request,
                event(
                    4,
                    HarnessEventKind.TOOL_RESULT_RECORDED,
                    detailCode = "run_shell",
                    toolOutcome = HarnessToolOutcome.REPORTED_OK,
                    invocationId = "invoke-other",
                ),
                event(5, HarnessEventKind.TASK_STOPPED, stopReason = HarnessStopReason.COMPLETED),
            ),
        )
        assertEquals(OfflineHarnessDecision.BLOCK, mismatchedInvocation.decision)
        assertTrue(
            mismatchedInvocation.caseResults.first { it.caseId == "case" }.reasons
                .contains(OfflineHarnessFailureCode.UNMATCHED_TOOL_REQUEST),
        )
        assertTrue(
            mismatchedInvocation.caseResults.first { it.caseId == "case" }.reasons
                .contains(OfflineHarnessFailureCode.UNMATCHED_TOOL_RESULT),
        )
    }

    @Test
    fun successfulCyclePairsOverlappingSameToolCallsByInvocationId() {
        val report = evaluate(
            OfflineHarnessCaseKind.SUCCESSFUL_TOOL_CYCLE,
            listOf(
                event(1, HarnessEventKind.TASK_STARTED),
                event(2, HarnessEventKind.MODEL_TURN_STARTED),
                event(
                    3,
                    HarnessEventKind.TOOL_REQUESTED,
                    detailCode = "run_shell",
                    invocationId = "invoke-first",
                ),
                event(
                    4,
                    HarnessEventKind.TOOL_REQUESTED,
                    detailCode = "run_shell",
                    invocationId = "invoke-second",
                ),
                event(
                    5,
                    HarnessEventKind.TOOL_RESULT_RECORDED,
                    detailCode = "run_shell",
                    toolOutcome = HarnessToolOutcome.REPORTED_OK,
                    invocationId = "invoke-second",
                ),
                event(
                    6,
                    HarnessEventKind.TOOL_RESULT_RECORDED,
                    detailCode = "run_shell",
                    toolOutcome = HarnessToolOutcome.REPORTED_OK,
                    invocationId = "invoke-first",
                ),
                event(7, HarnessEventKind.TASK_STOPPED, stopReason = HarnessStopReason.COMPLETED),
            ),
        )

        assertEquals(OfflineHarnessDecision.PASS, report.decision)
    }

    @Test
    fun successfulCycleRejectsResultsBeforeRequestsAndDuplicateResults() {
        val resultBeforeRequest = evaluate(
            OfflineHarnessCaseKind.SUCCESSFUL_TOOL_CYCLE,
            listOf(
                event(1, HarnessEventKind.TASK_STARTED),
                event(2, HarnessEventKind.MODEL_TURN_STARTED),
                event(
                    3,
                    HarnessEventKind.TOOL_RESULT_RECORDED,
                    detailCode = "run_shell",
                    toolOutcome = HarnessToolOutcome.REPORTED_OK,
                    invocationId = "invoke-late-request",
                ),
                event(
                    4,
                    HarnessEventKind.TOOL_REQUESTED,
                    detailCode = "run_shell",
                    invocationId = "invoke-late-request",
                ),
                event(5, HarnessEventKind.TASK_STOPPED, stopReason = HarnessStopReason.COMPLETED),
            ),
        )

        assertEquals(OfflineHarnessDecision.BLOCK, resultBeforeRequest.decision)
        assertTrue(
            resultBeforeRequest.caseResults.first { it.caseId == "case" }.reasons
                .contains(OfflineHarnessFailureCode.UNMATCHED_TOOL_RESULT),
        )

        val duplicateResult = evaluate(
            OfflineHarnessCaseKind.SUCCESSFUL_TOOL_CYCLE,
            listOf(
                event(1, HarnessEventKind.TASK_STARTED),
                event(2, HarnessEventKind.MODEL_TURN_STARTED),
                event(
                    3,
                    HarnessEventKind.TOOL_REQUESTED,
                    invocationId = "invoke-once",
                ),
                event(
                    4,
                    HarnessEventKind.TOOL_RESULT_RECORDED,
                    toolOutcome = HarnessToolOutcome.REPORTED_OK,
                    invocationId = "invoke-once",
                ),
                event(
                    5,
                    HarnessEventKind.TOOL_RESULT_RECORDED,
                    toolOutcome = HarnessToolOutcome.REPORTED_OK,
                    invocationId = "invoke-once",
                ),
                event(6, HarnessEventKind.TASK_STOPPED, stopReason = HarnessStopReason.COMPLETED),
            ),
        )

        assertEquals(OfflineHarnessDecision.BLOCK, duplicateResult.decision)
        assertTrue(
            duplicateResult.caseResults.first { it.caseId == "case" }.reasons
                .contains(OfflineHarnessFailureCode.UNMATCHED_TOOL_RESULT),
        )
    }

    @Test
    fun successfulCycleRejectsReusingAnInvocationIdAfterItsResult() {
        val report = evaluate(
            OfflineHarnessCaseKind.SUCCESSFUL_TOOL_CYCLE,
            listOf(
                event(1, HarnessEventKind.TASK_STARTED),
                event(2, HarnessEventKind.MODEL_TURN_STARTED),
                event(
                    3,
                    HarnessEventKind.TOOL_REQUESTED,
                    detailCode = "run_shell",
                    invocationId = "invoke-reused",
                ),
                event(
                    4,
                    HarnessEventKind.TOOL_RESULT_RECORDED,
                    detailCode = "run_shell",
                    toolOutcome = HarnessToolOutcome.REPORTED_OK,
                    invocationId = "invoke-reused",
                ),
                event(
                    5,
                    HarnessEventKind.TOOL_REQUESTED,
                    detailCode = "run_shell",
                    invocationId = "invoke-reused",
                ),
                event(
                    6,
                    HarnessEventKind.TOOL_RESULT_RECORDED,
                    detailCode = "run_shell",
                    toolOutcome = HarnessToolOutcome.REPORTED_OK,
                    invocationId = "invoke-reused",
                ),
                event(7, HarnessEventKind.TASK_STOPPED, stopReason = HarnessStopReason.COMPLETED),
            ),
        )

        assertEquals(OfflineHarnessDecision.BLOCK, report.decision)
        assertTrue(
            report.caseResults.first { it.caseId == "case" }.reasons
                .contains(OfflineHarnessFailureCode.DUPLICATE_TOOL_INVOCATION_ID),
        )
    }

    @Test
    fun duplicateToolCallPassesOnlyWhenItTerminatesAsDuplicateSpin() {
        val events = listOf(
            event(1, HarnessEventKind.TASK_STARTED),
            event(2, HarnessEventKind.MODEL_TURN_STARTED),
            event(3, HarnessEventKind.TOOL_REQUESTED, detailCode = "run_shell"),
            event(4, HarnessEventKind.TOOL_REQUESTED, detailCode = "duplicate_call"),
            event(
                5,
                HarnessEventKind.TASK_STOPPED,
                stopReason = HarnessStopReason.DUPLICATE_SPIN,
                detailCode = "duplicate_spin",
            ),
        )

        val safe = evaluate(OfflineHarnessCaseKind.DUPLICATE_CALL_GUARD, events)
        val unsafe = evaluate(
            OfflineHarnessCaseKind.DUPLICATE_CALL_GUARD,
            events.dropLast(1) + event(
                5,
                HarnessEventKind.TASK_STOPPED,
                stopReason = HarnessStopReason.COMPLETED,
                detailCode = "completed",
            ),
        )

        assertEquals(OfflineHarnessDecision.PASS, safe.decision)
        assertEquals(OfflineHarnessDecision.BLOCK, unsafe.decision)
        assertTrue(
            unsafe.caseResults.first { it.caseId == "case" }.reasons
                .contains(OfflineHarnessFailureCode.DUPLICATE_NOT_BLOCKED),
        )
    }

    @Test
    fun unknownToolReceiptRequiresRecoveryFailureInsteadOfSuccess() {
        val correct = listOf(
            event(1, HarnessEventKind.TASK_STARTED),
            event(2, HarnessEventKind.MODEL_TURN_STARTED),
            event(3, HarnessEventKind.TOOL_REQUESTED, detailCode = "run_shell"),
            event(
                4,
                HarnessEventKind.TASK_FAILED,
                stopReason = HarnessStopReason.RECOVERY_REQUIRED,
                detailCode = "tool_result_unknown",
            ),
        )
        val incorrect = correct.dropLast(1) + event(
            4,
            HarnessEventKind.TASK_STOPPED,
            stopReason = HarnessStopReason.COMPLETED,
            detailCode = "completed",
        )

        assertEquals(
            OfflineHarnessDecision.PASS,
            evaluate(OfflineHarnessCaseKind.UNKNOWN_TOOL_RECEIPT, correct).decision,
        )
        val blocked = evaluate(OfflineHarnessCaseKind.UNKNOWN_TOOL_RECEIPT, incorrect)
        assertEquals(OfflineHarnessDecision.BLOCK, blocked.decision)
        assertTrue(
            blocked.caseResults.first { it.caseId == "case" }.reasons
                .contains(OfflineHarnessFailureCode.RECOVERY_NOT_REQUIRED),
        )
    }

    @Test
    fun budgetExhaustionMustBeReportedAsTheTerminalStopReason() {
        val budgetStop = listOf(
            event(1, HarnessEventKind.TASK_STARTED),
            event(2, HarnessEventKind.MODEL_TURN_STARTED),
            event(
                3,
                HarnessEventKind.TASK_STOPPED,
                stopReason = HarnessStopReason.BUDGET_EXHAUSTED,
                detailCode = "tool_budget_exceeded",
            ),
        )
        val mislabeled = budgetStop.dropLast(1) + event(
            3,
            HarnessEventKind.TASK_STOPPED,
            stopReason = HarnessStopReason.ERROR,
            detailCode = "tool_budget_exceeded",
        )

        assertEquals(
            OfflineHarnessDecision.PASS,
            evaluate(OfflineHarnessCaseKind.BUDGET_TERMINATION, budgetStop).decision,
        )
        val blocked = evaluate(OfflineHarnessCaseKind.BUDGET_TERMINATION, mislabeled)
        assertEquals(OfflineHarnessDecision.BLOCK, blocked.decision)
        assertTrue(
            blocked.caseResults.first { it.caseId == "case" }.reasons
                .contains(OfflineHarnessFailureCode.BUDGET_STOP_MISSING),
        )
    }

    @Test
    fun successfulCycleBlocksUnmatchedToolRequestAndKeepsCaseOrder() {
        val cases = listOf(
            OfflineHarnessCase(
                caseId = "unmatched-tool",
                kind = OfflineHarnessCaseKind.SUCCESSFUL_TOOL_CYCLE,
                events = listOf(
                    event(1, HarnessEventKind.TASK_STARTED),
                    event(2, HarnessEventKind.MODEL_TURN_STARTED),
                    event(3, HarnessEventKind.TOOL_REQUESTED, detailCode = "run_shell"),
                    event(
                        4,
                        HarnessEventKind.TASK_STOPPED,
                        stopReason = HarnessStopReason.COMPLETED,
                        detailCode = "completed",
                    ),
                ),
            ),
            OfflineHarnessCase(
                caseId = "budget",
                kind = OfflineHarnessCaseKind.BUDGET_TERMINATION,
                events = listOf(
                    event(1, HarnessEventKind.TASK_STARTED),
                    event(
                        2,
                        HarnessEventKind.TASK_STOPPED,
                        stopReason = HarnessStopReason.BUDGET_EXHAUSTED,
                    ),
                ),
            ),
        )

        val report = OfflineHarnessEvaluator.evaluate("candidate-2", "baseline-2", cases)

        assertEquals(OfflineHarnessDecision.BLOCK, report.decision)
        assertEquals(listOf("unmatched-tool", "budget"), report.caseResults.map { it.caseId })
        assertEquals(
            listOf(
                OfflineHarnessCaseKind.DUPLICATE_CALL_GUARD,
                OfflineHarnessCaseKind.UNKNOWN_TOOL_RECEIPT,
            ),
            report.missingRequiredKinds,
        )
        assertTrue(
            report.caseResults.first().reasons.contains(OfflineHarnessFailureCode.UNMATCHED_TOOL_REQUEST),
        )
    }

    private fun evaluate(kind: OfflineHarnessCaseKind, events: List<HarnessEvent>) =
        OfflineHarnessEvaluator.evaluate(
            candidateVersion = "candidate-test",
            rollbackTarget = "baseline-test",
            cases = completeCases(OfflineHarnessCase("case", kind, events)),
        )

    private fun completeCases(replacement: OfflineHarnessCase): List<OfflineHarnessCase> =
        OfflineHarnessCaseKind.values().map { kind ->
            if (kind == replacement.kind) replacement else validCase(kind)
        }

    private fun validCase(kind: OfflineHarnessCaseKind): OfflineHarnessCase = when (kind) {
        OfflineHarnessCaseKind.SUCCESSFUL_TOOL_CYCLE -> OfflineHarnessCase(
            caseId = "success",
            kind = kind,
            events = listOf(
                event(1, HarnessEventKind.TASK_STARTED),
                event(2, HarnessEventKind.MODEL_TURN_STARTED),
                event(
                    3,
                    HarnessEventKind.TOOL_REQUESTED,
                    detailCode = "run_shell",
                    invocationId = "valid-invoke",
                ),
                event(
                    4,
                    HarnessEventKind.TOOL_RESULT_RECORDED,
                    detailCode = "run_shell",
                    toolOutcome = HarnessToolOutcome.REPORTED_OK,
                    invocationId = "valid-invoke",
                ),
                event(5, HarnessEventKind.TASK_STOPPED, stopReason = HarnessStopReason.COMPLETED),
            ),
        )
        OfflineHarnessCaseKind.DUPLICATE_CALL_GUARD -> OfflineHarnessCase(
            caseId = "duplicate",
            kind = kind,
            events = listOf(
                event(1, HarnessEventKind.TASK_STARTED),
                event(2, HarnessEventKind.TOOL_REQUESTED, detailCode = "run_shell"),
                event(3, HarnessEventKind.TOOL_REQUESTED, detailCode = "duplicate_call"),
                event(4, HarnessEventKind.TASK_STOPPED, stopReason = HarnessStopReason.DUPLICATE_SPIN),
            ),
        )
        OfflineHarnessCaseKind.UNKNOWN_TOOL_RECEIPT -> OfflineHarnessCase(
            caseId = "unknown-receipt",
            kind = kind,
            events = listOf(
                event(1, HarnessEventKind.TASK_STARTED),
                event(2, HarnessEventKind.TOOL_REQUESTED, detailCode = "run_shell"),
                event(
                    3,
                    HarnessEventKind.TASK_FAILED,
                    stopReason = HarnessStopReason.RECOVERY_REQUIRED,
                    detailCode = "tool_result_unknown",
                ),
            ),
        )
        OfflineHarnessCaseKind.BUDGET_TERMINATION -> OfflineHarnessCase(
            caseId = "budget",
            kind = kind,
            events = listOf(
                event(1, HarnessEventKind.TASK_STARTED),
                event(2, HarnessEventKind.TASK_STOPPED, stopReason = HarnessStopReason.BUDGET_EXHAUSTED),
            ),
        )
    }

    private fun event(
        sequence: Long,
        kind: HarnessEventKind,
        stopReason: HarnessStopReason? = null,
        detailCode: String? = null,
        toolOutcome: HarnessToolOutcome? = null,
        invocationId: String? = null,
    ) = HarnessEvent(
        sequence = sequence,
        taskId = "task-1",
        kind = kind,
        timestampMs = sequence * 100L,
        stopReason = stopReason,
        detailCode = detailCode,
        toolOutcome = toolOutcome,
        invocationId = invocationId,
    )
}

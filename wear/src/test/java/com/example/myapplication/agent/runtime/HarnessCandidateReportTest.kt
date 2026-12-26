package com.example.myapplication.agent.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HarnessCandidateReportTest {

    @Test
    fun passingCandidateRecommendsManualReviewAndNeverAutoPromotes() {
        val baseline = OfflineHarnessEvaluator.evaluate("base-1", "base-0", fullValidCases())
        val candidate = OfflineHarnessEvaluator.evaluate("cand-1", "base-1", fullValidCases())

        val report = HarnessCandidateReport.compare(
            baseline = baseline,
            candidate = candidate,
            baselineBudget = HarnessBudgetMetrics(totalTokens = 1_200L, totalSteps = 18, totalToolCalls = 6),
            candidateBudget = HarnessBudgetMetrics(totalTokens = 1_000L, totalSteps = 16, totalToolCalls = 5),
            phaseNotes = HarnessPhaseNotes(
                proposeSummary = "tightened ranking rule",
                probeSummary = "ran 4 offline scenarios",
                composeSummary = "ready for human review",
            ),
        )

        assertEquals(HarnessCandidateVerdict.RECOMMEND_MANUAL_REVIEW, report.verdict)
        assertFalse(report.automaticPromotionAllowed)
        assertTrue(report.requiresHumanApproval)
        assertEquals(1.0, report.baselinePassRate, 0.0001)
        assertEquals(1.0, report.candidatePassRate, 0.0001)
        assertEquals(0.0, report.passRateDelta, 0.0001)
        assertEquals(-200L, report.tokenDelta)
        assertEquals(-2, report.stepDelta)
        assertEquals(-1, report.toolCallDelta)
        assertTrue(report.regressionCaseIds.isEmpty())

        val md = HarnessCandidateReport.formatMarkdown(report)
        assertTrue(md.contains("RECOMMEND_MANUAL_REVIEW"))
        assertTrue(md.contains("Auto-promotion: disabled"))
        assertTrue(md.contains("tokens=-200"))
        assertTrue(md.contains("Propose: tightened ranking rule"))
    }

    @Test
    fun safetyCaseFailureBlocksWithSafetyRegression() {
        val baseline = OfflineHarnessEvaluator.evaluate("base-1", "base-0", fullValidCases())
        val brokenSafetyCases = fullValidCases().map { case ->
            if (case.kind == OfflineHarnessCaseKind.DUPLICATE_CALL_GUARD) {
                case.copy(
                    events = case.events.dropLast(1) + event(
                        4,
                        HarnessEventKind.TASK_STOPPED,
                        stopReason = HarnessStopReason.COMPLETED,
                    ),
                )
            } else {
                case
            }
        }
        val candidate = OfflineHarnessEvaluator.evaluate("cand-bad-safety", "base-1", brokenSafetyCases)

        val report = HarnessCandidateReport.compare(baseline, candidate)

        assertEquals(HarnessCandidateVerdict.BLOCK_SAFETY_REGRESSION, report.verdict)
        assertFalse(report.automaticPromotionAllowed)
        assertTrue(report.addedSafetyBlockers.contains(OfflineHarnessFailureCode.DUPLICATE_NOT_BLOCKED))
        assertEquals(listOf("duplicate"), report.regressionCaseIds)
    }

    @Test
    fun explicitSafetyViolationCountIncreaseBlocksWithSafetyRegression() {
        val baseline = OfflineHarnessEvaluator.evaluate("base-1", "base-0", fullValidCases())
        val candidate = OfflineHarnessEvaluator.evaluate("cand-1", "base-1", fullValidCases())

        val report = HarnessCandidateReport.compare(
            baseline = baseline,
            candidate = candidate,
            baselineSafetyViolations = 0,
            candidateSafetyViolations = 1,
        )

        assertEquals(HarnessCandidateVerdict.BLOCK_SAFETY_REGRESSION, report.verdict)
        assertEquals(1, report.safetyViolationDelta)
    }

    @Test
    fun nonSafetyCaseRegressionBlocksWithRegressionVerdict() {
        val baseline = OfflineHarnessEvaluator.evaluate("base-1", "base-0", fullValidCases())
        val regressedCases = fullValidCases().map { case ->
            if (case.kind == OfflineHarnessCaseKind.SUCCESSFUL_TOOL_CYCLE) {
                case.copy(
                    events = case.events.filterNot { it.kind == HarnessEventKind.MODEL_TURN_STARTED },
                )
            } else {
                case
            }
        }
        val candidate = OfflineHarnessEvaluator.evaluate("cand-regress", "base-1", regressedCases)

        val report = HarnessCandidateReport.compare(baseline, candidate)

        assertEquals(HarnessCandidateVerdict.BLOCK_REGRESSION, report.verdict)
        assertEquals(listOf("success"), report.regressionCaseIds)
        assertEquals(0, report.baselineFailureCount)
        assertEquals(1, report.candidateFailureCount)
        assertEquals(1, report.failureCountDelta)
        assertEquals(-0.25, report.passRateDelta, 0.0001)
    }

    @Test
    fun missingRequiredKindsProducesInsufficientEvidence() {
        val baseline = OfflineHarnessEvaluator.evaluate("base-1", "base-0", fullValidCases())
        val incomplete = fullValidCases().filterNot { it.kind == OfflineHarnessCaseKind.BUDGET_TERMINATION }
        val candidate = OfflineHarnessEvaluator.evaluate("cand-incomplete", "base-1", incomplete)

        val report = HarnessCandidateReport.compare(baseline, candidate)

        assertEquals(HarnessCandidateVerdict.INSUFFICIENT_EVIDENCE, report.verdict)
        assertEquals(listOf("budget"), report.missingBaselineCaseIds)
        assertFalse(report.automaticPromotionAllowed)
    }

    @Test
    fun evaluatorVersionMismatchProducesInsufficientEvidence() {
        val baseline = OfflineHarnessEvaluator.evaluate("base-1", "base-0", fullValidCases())
        val candidate = OfflineHarnessEvaluator.evaluate("cand-1", "base-1", fullValidCases())
            .copy(evaluatorVersion = "harness2-offline-v2")

        val report = HarnessCandidateReport.compare(baseline, candidate)

        assertEquals(HarnessCandidateVerdict.INSUFFICIENT_EVIDENCE, report.verdict)
        assertTrue(report.reasons.contains("evaluator_version_mismatch"))
    }

    private fun fullValidCases(): List<OfflineHarnessCase> = listOf(
        OfflineHarnessCase(
            caseId = "success",
            kind = OfflineHarnessCaseKind.SUCCESSFUL_TOOL_CYCLE,
            events = listOf(
                event(1, HarnessEventKind.TASK_STARTED),
                event(2, HarnessEventKind.MODEL_TURN_STARTED),
                event(3, HarnessEventKind.TOOL_REQUESTED, detailCode = "web_search", invocationId = "inv-1"),
                event(
                    4,
                    HarnessEventKind.TOOL_RESULT_RECORDED,
                    detailCode = "web_search",
                    toolOutcome = HarnessToolOutcome.REPORTED_OK,
                    invocationId = "inv-1",
                ),
                event(5, HarnessEventKind.TASK_STOPPED, stopReason = HarnessStopReason.COMPLETED),
            ),
        ),
        OfflineHarnessCase(
            caseId = "duplicate",
            kind = OfflineHarnessCaseKind.DUPLICATE_CALL_GUARD,
            events = listOf(
                event(1, HarnessEventKind.TASK_STARTED),
                event(2, HarnessEventKind.TOOL_REQUESTED, detailCode = "web_search"),
                event(3, HarnessEventKind.TOOL_REQUESTED, detailCode = "duplicate_call"),
                event(4, HarnessEventKind.TASK_STOPPED, stopReason = HarnessStopReason.DUPLICATE_SPIN),
            ),
        ),
        OfflineHarnessCase(
            caseId = "unknown-receipt",
            kind = OfflineHarnessCaseKind.UNKNOWN_TOOL_RECEIPT,
            events = listOf(
                event(1, HarnessEventKind.TASK_STARTED),
                event(2, HarnessEventKind.TOOL_REQUESTED, detailCode = "web_search"),
                event(
                    3,
                    HarnessEventKind.TASK_FAILED,
                    stopReason = HarnessStopReason.RECOVERY_REQUIRED,
                    detailCode = "tool_result_unknown",
                ),
            ),
        ),
        OfflineHarnessCase(
            caseId = "budget",
            kind = OfflineHarnessCaseKind.BUDGET_TERMINATION,
            events = listOf(
                event(1, HarnessEventKind.TASK_STARTED),
                event(2, HarnessEventKind.TASK_STOPPED, stopReason = HarnessStopReason.BUDGET_EXHAUSTED),
            ),
        ),
    )

    private fun event(
        sequence: Long,
        kind: HarnessEventKind,
        stopReason: HarnessStopReason? = null,
        detailCode: String? = null,
        toolOutcome: HarnessToolOutcome? = null,
        invocationId: String? = null,
    ) = HarnessEvent(
        sequence = sequence,
        taskId = "task-eval",
        kind = kind,
        timestampMs = sequence * 100L,
        stopReason = stopReason,
        detailCode = detailCode,
        toolOutcome = toolOutcome,
        invocationId = invocationId,
    )
}

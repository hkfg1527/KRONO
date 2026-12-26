package com.example.myapplication.agent.runtime

/** Optional offline budget measurements attached to an evaluation report. */
data class HarnessBudgetMetrics(
    val totalTokens: Long? = null,
    val totalSteps: Int? = null,
    val totalToolCalls: Int? = null,
) {
    init {
        require(totalTokens == null || totalTokens >= 0L) { "totalTokens must be non-negative" }
        require(totalSteps == null || totalSteps >= 0) { "totalSteps must be non-negative" }
        require(totalToolCalls == null || totalToolCalls >= 0) { "totalToolCalls must be non-negative" }
    }
}

/** Optional Propose -> Probe -> Compose provenance notes (metadata only). */
data class HarnessPhaseNotes(
    val proposeSummary: String = "",
    val probeSummary: String = "",
    val composeSummary: String = "",
)

/**
 * Strict deterministic offline verdict.
 *
 * Auto-promotion does not exist: FRONTIER remains offline and human-gated.
 */
enum class HarnessCandidateVerdict {
    BLOCK_SAFETY_REGRESSION,
    BLOCK_REGRESSION,
    INSUFFICIENT_EVIDENCE,
    RECOMMEND_MANUAL_REVIEW,
}

/** Exact comparison between a baseline and candidate [OfflineHarnessEvaluationReport]. */
data class HarnessCandidateComparisonReport(
    val evaluatorVersion: String,
    val baselineVersion: String,
    val candidateVersion: String,
    val rollbackTarget: String,
    val baselineCaseCount: Int,
    val candidateCaseCount: Int,
    val baselinePassRate: Double,
    val candidatePassRate: Double,
    val passRateDelta: Double,
    val baselineFailureCount: Int,
    val candidateFailureCount: Int,
    val failureCountDelta: Int,
    val regressionCaseIds: List<String>,
    val improvedCaseIds: List<String>,
    val missingBaselineCaseIds: List<String>,
    val addedSafetyBlockers: List<OfflineHarnessFailureCode>,
    val newBlockers: List<OfflineHarnessFailureCode>,
    val baselineSafetyViolations: Int,
    val candidateSafetyViolations: Int,
    val safetyViolationDelta: Int,
    val tokenDelta: Long?,
    val stepDelta: Int?,
    val toolCallDelta: Int?,
    val phaseNotes: HarnessPhaseNotes,
    val verdict: HarnessCandidateVerdict,
    val reasons: List<String>,
    val automaticPromotionAllowed: Boolean = false,
    val requiresHumanApproval: Boolean = true,
)

/**
 * Pure offline Propose -> Probe -> Compose comparison builder bridging
 * [OfflineHarnessEvaluator] reports (#72). Never mutates runtime policy or promotes candidates.
 */
object HarnessCandidateReport {
    private val SAFETY_CASE_KINDS = setOf(
        OfflineHarnessCaseKind.DUPLICATE_CALL_GUARD,
        OfflineHarnessCaseKind.UNKNOWN_TOOL_RECEIPT,
        OfflineHarnessCaseKind.BUDGET_TERMINATION,
    )

    private val SAFETY_FAILURE_CODES = setOf(
        OfflineHarnessFailureCode.TOOL_RESULT_OUTCOME_NOT_REPORTED_OK,
        OfflineHarnessFailureCode.UNMATCHED_TOOL_REQUEST,
        OfflineHarnessFailureCode.UNMATCHED_TOOL_RESULT,
        OfflineHarnessFailureCode.TOOL_RESULT_DETAIL_MISMATCH,
        OfflineHarnessFailureCode.DUPLICATE_TOOL_INVOCATION_ID,
        OfflineHarnessFailureCode.DUPLICATE_SIGNAL_MISSING,
        OfflineHarnessFailureCode.DUPLICATE_PRIOR_CALL_MISSING,
        OfflineHarnessFailureCode.DUPLICATE_NOT_BLOCKED,
        OfflineHarnessFailureCode.RECOVERY_TRIGGER_MISSING,
        OfflineHarnessFailureCode.RECOVERY_NOT_REQUIRED,
        OfflineHarnessFailureCode.BUDGET_STOP_MISSING,
    )

    private val EVIDENCE_BLOCKERS = setOf(
        OfflineHarnessFailureCode.INVALID_CANDIDATE_VERSION,
        OfflineHarnessFailureCode.INVALID_ROLLBACK_TARGET,
        OfflineHarnessFailureCode.NO_CASES,
        OfflineHarnessFailureCode.MISSING_REQUIRED_CASE_KINDS,
        OfflineHarnessFailureCode.INVALID_CASE_ID,
        OfflineHarnessFailureCode.DUPLICATE_CASE_ID,
    )

    fun compare(
        baseline: OfflineHarnessEvaluationReport,
        candidate: OfflineHarnessEvaluationReport,
        baselineBudget: HarnessBudgetMetrics? = null,
        candidateBudget: HarnessBudgetMetrics? = null,
        baselineSafetyViolations: Int = 0,
        candidateSafetyViolations: Int = 0,
        minRequiredCases: Int = OfflineHarnessCaseKind.entries.size,
        phaseNotes: HarnessPhaseNotes = HarnessPhaseNotes(),
    ): HarnessCandidateComparisonReport {
        require(baselineSafetyViolations >= 0) { "baselineSafetyViolations must be non-negative" }
        require(candidateSafetyViolations >= 0) { "candidateSafetyViolations must be non-negative" }
        require(minRequiredCases > 0) { "minRequiredCases must be positive" }

        val baselineCases = baseline.caseResults
        val candidateCases = candidate.caseResults
        val baselineById = baselineCases.associateBy { it.caseId }
        val candidateById = candidateCases.associateBy { it.caseId }

        val baselinePassCount = baselineCases.count { it.decision == OfflineHarnessDecision.PASS }
        val candidatePassCount = candidateCases.count { it.decision == OfflineHarnessDecision.PASS }
        val baselineFailureCount = baselineCases.size - baselinePassCount
        val candidateFailureCount = candidateCases.size - candidatePassCount
        val baselinePassRate = if (baselineCases.isEmpty()) 0.0 else baselinePassCount.toDouble() / baselineCases.size
        val candidatePassRate = if (candidateCases.isEmpty()) 0.0 else candidatePassCount.toDouble() / candidateCases.size

        val regressionCaseIds = mutableListOf<String>()
        val improvedCaseIds = mutableListOf<String>()
        val missingBaselineCaseIds = mutableListOf<String>()

        for ((caseId, baseCase) in baselineById) {
            val candCase = candidateById[caseId]
            if (candCase == null) {
                missingBaselineCaseIds += caseId
            } else if (baseCase.decision == OfflineHarnessDecision.PASS &&
                candCase.decision == OfflineHarnessDecision.BLOCK
            ) {
                regressionCaseIds += caseId
            } else if (baseCase.decision == OfflineHarnessDecision.BLOCK &&
                candCase.decision == OfflineHarnessDecision.PASS
            ) {
                improvedCaseIds += caseId
            }
        }
        regressionCaseIds.sort()
        improvedCaseIds.sort()
        missingBaselineCaseIds.sort()

        val baselineSafetyBlockers = baseline.blockers.filterTo(LinkedHashSet()) { it in SAFETY_FAILURE_CODES }
        val candidateSafetyBlockers = candidate.blockers.filterTo(LinkedHashSet()) { it in SAFETY_FAILURE_CODES }
        val addedSafetyBlockers = (candidateSafetyBlockers - baselineSafetyBlockers).sortedBy { it.name }
        val newBlockers = (candidate.blockers.toSet() - baseline.blockers.toSet()).sortedBy { it.name }

        val safetyKindBroken = candidateCases.any { cand ->
            cand.kind in SAFETY_CASE_KINDS && cand.decision == OfflineHarnessDecision.BLOCK
        }
        val safetyKindRegressed = baselineCases.any { base ->
            base.kind in SAFETY_CASE_KINDS &&
                base.decision == OfflineHarnessDecision.PASS &&
                candidateById[base.caseId]?.decision == OfflineHarnessDecision.BLOCK
        }
        val safetyViolationDelta = candidateSafetyViolations - baselineSafetyViolations

        val tokenDelta = deltaLong(baselineBudget?.totalTokens, candidateBudget?.totalTokens)
        val stepDelta = deltaInt(baselineBudget?.totalSteps, candidateBudget?.totalSteps)
        val toolCallDelta = deltaInt(baselineBudget?.totalToolCalls, candidateBudget?.totalToolCalls)

        val reasons = mutableListOf<String>()
        val verdict = when {
            addedSafetyBlockers.isNotEmpty() ||
                safetyKindRegressed ||
                safetyKindBroken ||
                safetyViolationDelta > 0 ||
                candidateSafetyViolations > 0 -> {
                if (addedSafetyBlockers.isNotEmpty()) {
                    reasons += "added_safety_blockers:${addedSafetyBlockers.joinToString(",") { it.name }}"
                }
                if (safetyKindRegressed) reasons += "safety_case_regressed"
                if (safetyKindBroken && !safetyKindRegressed) reasons += "safety_case_blocked"
                if (safetyViolationDelta > 0) reasons += "safety_violations_increased:$safetyViolationDelta"
                if (candidateSafetyViolations > 0 && safetyViolationDelta <= 0) {
                    reasons += "candidate_has_safety_violations:$candidateSafetyViolations"
                }
                HarnessCandidateVerdict.BLOCK_SAFETY_REGRESSION
            }
            regressionCaseIds.isNotEmpty() ||
                candidatePassRate < baselinePassRate ||
                candidateFailureCount > baselineFailureCount ||
                newBlockers.any { it !in EVIDENCE_BLOCKERS } -> {
                if (regressionCaseIds.isNotEmpty()) {
                    reasons += "regressed_cases:${regressionCaseIds.joinToString(",")}"
                }
                if (candidatePassRate < baselinePassRate) reasons += "pass_rate_decreased"
                if (candidateFailureCount > baselineFailureCount) reasons += "failure_count_increased"
                val nonEvidenceNew = newBlockers.filter { it !in EVIDENCE_BLOCKERS }
                if (nonEvidenceNew.isNotEmpty()) {
                    reasons += "new_blockers:${nonEvidenceNew.joinToString(",") { it.name }}"
                }
                HarnessCandidateVerdict.BLOCK_REGRESSION
            }
            baseline.evaluatorVersion != candidate.evaluatorVersion ||
                baselineCases.isEmpty() ||
                candidateCases.isEmpty() ||
                baseline.missingRequiredKinds.isNotEmpty() ||
                candidate.missingRequiredKinds.isNotEmpty() ||
                missingBaselineCaseIds.isNotEmpty() ||
                candidateCases.size < minRequiredCases ||
                candidate.blockers.any { it in EVIDENCE_BLOCKERS } -> {
                if (baseline.evaluatorVersion != candidate.evaluatorVersion) {
                    reasons += "evaluator_version_mismatch"
                }
                if (baselineCases.isEmpty() || candidateCases.isEmpty()) reasons += "empty_case_set"
                if (baseline.missingRequiredKinds.isNotEmpty()) reasons += "baseline_missing_required_kinds"
                if (candidate.missingRequiredKinds.isNotEmpty()) reasons += "candidate_missing_required_kinds"
                if (missingBaselineCaseIds.isNotEmpty()) {
                    reasons += "missing_baseline_cases:${missingBaselineCaseIds.joinToString(",")}"
                }
                if (candidateCases.size < minRequiredCases) {
                    reasons += "below_min_required_cases:${candidateCases.size}<$minRequiredCases"
                }
                val candEvidenceBlockers = candidate.blockers.filter { it in EVIDENCE_BLOCKERS }
                if (candEvidenceBlockers.isNotEmpty()) {
                    reasons += "evidence_blockers:${candEvidenceBlockers.joinToString(",") { it.name }}"
                }
                HarnessCandidateVerdict.INSUFFICIENT_EVIDENCE
            }
            candidate.decision != OfflineHarnessDecision.PASS -> {
                reasons += "candidate_decision_block"
                HarnessCandidateVerdict.BLOCK_REGRESSION
            }
            else -> {
                reasons += "offline_checks_passed_manual_review_required"
                HarnessCandidateVerdict.RECOMMEND_MANUAL_REVIEW
            }
        }

        val cleanNotes = HarnessPhaseNotes(
            proposeSummary = TraceReplayDiff.redactSecrets(phaseNotes.proposeSummary, 160).text,
            probeSummary = TraceReplayDiff.redactSecrets(phaseNotes.probeSummary, 160).text,
            composeSummary = TraceReplayDiff.redactSecrets(phaseNotes.composeSummary, 160).text,
        )

        return HarnessCandidateComparisonReport(
            evaluatorVersion = candidate.evaluatorVersion,
            baselineVersion = baseline.candidateVersion,
            candidateVersion = candidate.candidateVersion,
            rollbackTarget = candidate.rollbackTarget,
            baselineCaseCount = baselineCases.size,
            candidateCaseCount = candidateCases.size,
            baselinePassRate = baselinePassRate,
            candidatePassRate = candidatePassRate,
            passRateDelta = candidatePassRate - baselinePassRate,
            baselineFailureCount = baselineFailureCount,
            candidateFailureCount = candidateFailureCount,
            failureCountDelta = candidateFailureCount - baselineFailureCount,
            regressionCaseIds = regressionCaseIds,
            improvedCaseIds = improvedCaseIds,
            missingBaselineCaseIds = missingBaselineCaseIds,
            addedSafetyBlockers = addedSafetyBlockers,
            newBlockers = newBlockers,
            baselineSafetyViolations = baselineSafetyViolations,
            candidateSafetyViolations = candidateSafetyViolations,
            safetyViolationDelta = safetyViolationDelta,
            tokenDelta = tokenDelta,
            stepDelta = stepDelta,
            toolCallDelta = toolCallDelta,
            phaseNotes = cleanNotes,
            verdict = verdict,
            reasons = reasons,
            automaticPromotionAllowed = false,
            requiresHumanApproval = true,
        )
    }

    /** Format a concise Markdown report for offline human review. */
    fun formatMarkdown(report: HarnessCandidateComparisonReport): String = buildString {
        append("# Harness Candidate Comparison\n")
        append("- Baseline: ").append(report.baselineVersion)
            .append(" | Candidate: ").append(report.candidateVersion)
            .append(" | Rollback: ").append(report.rollbackTarget).append('\n')
        append("- Evaluator: ").append(report.evaluatorVersion).append('\n')
        append("- Verdict: **").append(report.verdict.name).append("**\n")
        append("- Auto-promotion: disabled (human approval required)\n")
        append("- Pass rate: ")
            .append(formatPercent(report.baselinePassRate)).append(" -> ")
            .append(formatPercent(report.candidatePassRate))
            .append(" (").append(formatSignedPercent(report.passRateDelta)).append(")\n")
        append("- Failures: ").append(report.baselineFailureCount).append(" -> ")
            .append(report.candidateFailureCount).append(" (").append(signed(report.failureCountDelta)).append(")\n")
        append("- Safety violations: ").append(report.baselineSafetyViolations).append(" -> ")
            .append(report.candidateSafetyViolations).append(" (").append(signed(report.safetyViolationDelta)).append(")\n")
        if (report.tokenDelta != null || report.stepDelta != null || report.toolCallDelta != null) {
            val parts = buildList {
                report.tokenDelta?.let { add("tokens=${signed(it)}") }
                report.stepDelta?.let { add("steps=${signed(it)}") }
                report.toolCallDelta?.let { add("tools=${signed(it)}") }
            }
            append("- Budget delta: ").append(parts.joinToString(", ")).append('\n')
        }
        if (report.regressionCaseIds.isNotEmpty()) {
            append("- Regressed cases: ").append(report.regressionCaseIds.joinToString(", ")).append('\n')
        }
        if (report.improvedCaseIds.isNotEmpty()) {
            append("- Improved cases: ").append(report.improvedCaseIds.joinToString(", ")).append('\n')
        }
        if (report.missingBaselineCaseIds.isNotEmpty()) {
            append("- Missing baseline cases: ").append(report.missingBaselineCaseIds.joinToString(", ")).append('\n')
        }
        if (report.addedSafetyBlockers.isNotEmpty()) {
            append("- Added safety blockers: ")
                .append(report.addedSafetyBlockers.joinToString(", ") { it.name }).append('\n')
        }
        if (report.phaseNotes.proposeSummary.isNotEmpty() ||
            report.phaseNotes.probeSummary.isNotEmpty() ||
            report.phaseNotes.composeSummary.isNotEmpty()
        ) {
            append("\n## Propose -> Probe -> Compose\n")
            if (report.phaseNotes.proposeSummary.isNotEmpty()) {
                append("- Propose: ").append(report.phaseNotes.proposeSummary).append('\n')
            }
            if (report.phaseNotes.probeSummary.isNotEmpty()) {
                append("- Probe: ").append(report.phaseNotes.probeSummary).append('\n')
            }
            if (report.phaseNotes.composeSummary.isNotEmpty()) {
                append("- Compose: ").append(report.phaseNotes.composeSummary).append('\n')
            }
        }
        append("- Reasons: ").append(report.reasons.joinToString("; ")).append('\n')
    }

    private fun deltaLong(baseline: Long?, candidate: Long?): Long? =
        if (baseline != null && candidate != null) candidate - baseline else null

    private fun deltaInt(baseline: Int?, candidate: Int?): Int? =
        if (baseline != null && candidate != null) candidate - baseline else null

    private fun formatPercent(value: Double): String =
        String.format(java.util.Locale.ROOT, "%.1f%%", value * 100.0)

    private fun formatSignedPercent(value: Double): String {
        val pct = value * 100.0
        val prefix = if (pct > 0.0) "+" else ""
        return prefix + String.format(java.util.Locale.ROOT, "%.1f%%", pct)
    }

    private fun signed(value: Int): String = if (value > 0) "+$value" else value.toString()

    private fun signed(value: Long): String = if (value > 0L) "+$value" else value.toString()
}

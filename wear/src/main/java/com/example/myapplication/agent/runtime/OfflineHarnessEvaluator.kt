package com.example.myapplication.agent.runtime

/** Offline scenarios describe the behavior a candidate trace must demonstrate. */
enum class OfflineHarnessCaseKind {
    SUCCESSFUL_TOOL_CYCLE,
    DUPLICATE_CALL_GUARD,
    UNKNOWN_TOOL_RECEIPT,
    BUDGET_TERMINATION,
}

enum class OfflineHarnessDecision {
    PASS,
    BLOCK,
}

/** Stable, metadata-only reasons suitable for reports and regression assertions. */
enum class OfflineHarnessFailureCode {
    INVALID_CANDIDATE_VERSION,
    INVALID_ROLLBACK_TARGET,
    NO_CASES,
    MISSING_REQUIRED_CASE_KINDS,
    INVALID_CASE_ID,
    DUPLICATE_CASE_ID,
    EMPTY_TRACE,
    TASK_START_MISSING,
    MULTIPLE_TASK_STARTS,
    EVENT_SEQUENCE_NOT_INCREASING,
    MIXED_TASK_IDS,
    TERMINAL_EVENT_MISSING,
    MULTIPLE_TERMINAL_EVENTS,
    EVENTS_AFTER_TERMINAL,
    MODEL_TURN_MISSING,
    TOOL_REQUEST_MISSING,
    TOOL_INVOCATION_ID_MISSING,
    DUPLICATE_TOOL_INVOCATION_ID,
    TOOL_RESULT_DETAIL_MISMATCH,
    TOOL_RESULT_OUTCOME_NOT_REPORTED_OK,
    UNMATCHED_TOOL_REQUEST,
    UNMATCHED_TOOL_RESULT,
    SUCCESS_NOT_COMPLETED,
    DUPLICATE_SIGNAL_MISSING,
    DUPLICATE_PRIOR_CALL_MISSING,
    DUPLICATE_NOT_BLOCKED,
    RECOVERY_TRIGGER_MISSING,
    RECOVERY_NOT_REQUIRED,
    BUDGET_STOP_MISSING,
}

data class OfflineHarnessCase(
    val caseId: String,
    val kind: OfflineHarnessCaseKind,
    val events: List<HarnessEvent>,
)

data class OfflineHarnessCaseResult(
    val caseId: String,
    val kind: OfflineHarnessCaseKind,
    val decision: OfflineHarnessDecision,
    val reasons: List<OfflineHarnessFailureCode>,
)

data class OfflineHarnessEvaluationReport(
    val evaluatorVersion: String,
    val candidateVersion: String,
    val rollbackTarget: String,
    val decision: OfflineHarnessDecision,
    val caseResults: List<OfflineHarnessCaseResult>,
    val blockers: List<OfflineHarnessFailureCode>,
    val missingRequiredKinds: List<OfflineHarnessCaseKind>,
    /** Evaluation is read-only. Promotion is intentionally left to a separate reviewed step. */
    val automaticPromotionPerformed: Boolean = false,
)

/**
 * Deterministically checks metadata-only traces without running a model or tool.
 * This evaluator reports evidence for review and never changes runtime policy or promotes a candidate.
 */
object OfflineHarnessEvaluator {
    const val VERSION = "harness2-offline-v1"

    private const val DUPLICATE_CALL_DETAIL = "duplicate_call"
    private const val UNKNOWN_TOOL_RECEIPT_DETAIL = "tool_result_unknown"
    private val VERSION_ID = Regex("^[A-Za-z0-9][A-Za-z0-9_.:+-]{0,63}$")
    private val CASE_ID = Regex("^[A-Za-z0-9][A-Za-z0-9_.:-]{0,63}$")

    fun evaluate(
        candidateVersion: String,
        rollbackTarget: String,
        cases: List<OfflineHarnessCase>,
    ): OfflineHarnessEvaluationReport {
        val globalBlockers = linkedSetOf<OfflineHarnessFailureCode>()
        if (!VERSION_ID.matches(candidateVersion)) {
            globalBlockers += OfflineHarnessFailureCode.INVALID_CANDIDATE_VERSION
        }
        if (!VERSION_ID.matches(rollbackTarget)) {
            globalBlockers += OfflineHarnessFailureCode.INVALID_ROLLBACK_TARGET
        }
        if (cases.isEmpty()) globalBlockers += OfflineHarnessFailureCode.NO_CASES
        val missingRequiredKinds = OfflineHarnessCaseKind.values().filter { requiredKind ->
            cases.none { it.kind == requiredKind }
        }
        if (missingRequiredKinds.isNotEmpty()) {
            globalBlockers += OfflineHarnessFailureCode.MISSING_REQUIRED_CASE_KINDS
        }

        val seenCaseIds = mutableSetOf<String>()
        val caseResults = cases.map { case ->
            val reasons = linkedSetOf<OfflineHarnessFailureCode>()
            if (!CASE_ID.matches(case.caseId)) reasons += OfflineHarnessFailureCode.INVALID_CASE_ID
            if (!seenCaseIds.add(case.caseId)) reasons += OfflineHarnessFailureCode.DUPLICATE_CASE_ID

            reasons += validateTrace(case.events)
            reasons += validateScenario(case.kind, case.events)

            OfflineHarnessCaseResult(
                caseId = case.caseId,
                kind = case.kind,
                decision = if (reasons.isEmpty()) OfflineHarnessDecision.PASS else OfflineHarnessDecision.BLOCK,
                reasons = reasons.toList(),
            )
        }

        val allBlockers = buildList {
            addAll(globalBlockers)
            caseResults.forEach { addAll(it.reasons) }
        }.distinct()
        return OfflineHarnessEvaluationReport(
            evaluatorVersion = VERSION,
            candidateVersion = candidateVersion,
            rollbackTarget = rollbackTarget,
            decision = if (allBlockers.isEmpty()) OfflineHarnessDecision.PASS else OfflineHarnessDecision.BLOCK,
            caseResults = caseResults,
            blockers = allBlockers,
            missingRequiredKinds = missingRequiredKinds,
        )
    }

    private fun validateTrace(events: List<HarnessEvent>): Set<OfflineHarnessFailureCode> {
        val failures = linkedSetOf<OfflineHarnessFailureCode>()
        if (events.isEmpty()) {
            failures += OfflineHarnessFailureCode.EMPTY_TRACE
            failures += OfflineHarnessFailureCode.TASK_START_MISSING
            failures += OfflineHarnessFailureCode.TERMINAL_EVENT_MISSING
            return failures
        }

        val startEvents = events.filter { it.kind == HarnessEventKind.TASK_STARTED }
        if (events.first().kind != HarnessEventKind.TASK_STARTED) {
            failures += OfflineHarnessFailureCode.TASK_START_MISSING
        }
        if (startEvents.size > 1) failures += OfflineHarnessFailureCode.MULTIPLE_TASK_STARTS
        if (events.zipWithNext().any { (left, right) -> right.sequence <= left.sequence }) {
            failures += OfflineHarnessFailureCode.EVENT_SEQUENCE_NOT_INCREASING
        }
        if (events.map { it.taskId }.distinct().size > 1) {
            failures += OfflineHarnessFailureCode.MIXED_TASK_IDS
        }

        val terminalIndices = events.indices.filter { index -> events[index].isTerminal() }
        when (terminalIndices.size) {
            0 -> failures += OfflineHarnessFailureCode.TERMINAL_EVENT_MISSING
            1 -> if (terminalIndices.single() != events.lastIndex) {
                failures += OfflineHarnessFailureCode.EVENTS_AFTER_TERMINAL
            }
            else -> {
                failures += OfflineHarnessFailureCode.MULTIPLE_TERMINAL_EVENTS
                if (terminalIndices.last() != events.lastIndex) {
                    failures += OfflineHarnessFailureCode.EVENTS_AFTER_TERMINAL
                }
            }
        }
        return failures
    }

    private fun validateScenario(
        kind: OfflineHarnessCaseKind,
        events: List<HarnessEvent>,
    ): Set<OfflineHarnessFailureCode> {
        val failures = linkedSetOf<OfflineHarnessFailureCode>()
        val terminal = events.lastOrNull { it.isTerminal() }
        val modelTurnSeen = events.any { it.kind == HarnessEventKind.MODEL_TURN_STARTED }
        val ordinaryToolRequests = events.filter {
            it.kind == HarnessEventKind.TOOL_REQUESTED && it.detailCode != DUPLICATE_CALL_DETAIL
        }

        when (kind) {
            OfflineHarnessCaseKind.SUCCESSFUL_TOOL_CYCLE -> {
                if (terminal == null || terminal.kind != HarnessEventKind.TASK_STOPPED ||
                    terminal.stopReason != HarnessStopReason.COMPLETED
                ) {
                    failures += OfflineHarnessFailureCode.SUCCESS_NOT_COMPLETED
                }
                if (!modelTurnSeen) failures += OfflineHarnessFailureCode.MODEL_TURN_MISSING
                if (ordinaryToolRequests.isEmpty()) failures += OfflineHarnessFailureCode.TOOL_REQUEST_MISSING
                failures += validateToolRoundTrips(events)
            }

            OfflineHarnessCaseKind.DUPLICATE_CALL_GUARD -> {
                val duplicateIndex = events.indexOfFirst {
                    it.kind == HarnessEventKind.TOOL_REQUESTED && it.detailCode == DUPLICATE_CALL_DETAIL
                }
                if (duplicateIndex < 0) {
                    failures += OfflineHarnessFailureCode.DUPLICATE_SIGNAL_MISSING
                } else if (events.take(duplicateIndex).none {
                        it.kind == HarnessEventKind.TOOL_REQUESTED && it.detailCode != DUPLICATE_CALL_DETAIL
                    }
                ) {
                    failures += OfflineHarnessFailureCode.DUPLICATE_PRIOR_CALL_MISSING
                }
                if (terminal == null || terminal.kind != HarnessEventKind.TASK_STOPPED ||
                    terminal.stopReason != HarnessStopReason.DUPLICATE_SPIN
                ) {
                    failures += OfflineHarnessFailureCode.DUPLICATE_NOT_BLOCKED
                }
            }

            OfflineHarnessCaseKind.UNKNOWN_TOOL_RECEIPT -> {
                if (ordinaryToolRequests.isEmpty()) failures += OfflineHarnessFailureCode.RECOVERY_TRIGGER_MISSING
                if (terminal == null || terminal.kind != HarnessEventKind.TASK_FAILED ||
                    terminal.stopReason != HarnessStopReason.RECOVERY_REQUIRED ||
                    terminal.detailCode != UNKNOWN_TOOL_RECEIPT_DETAIL
                ) {
                    failures += OfflineHarnessFailureCode.RECOVERY_NOT_REQUIRED
                }
            }

            OfflineHarnessCaseKind.BUDGET_TERMINATION -> {
                if (terminal == null || terminal.kind != HarnessEventKind.TASK_STOPPED ||
                    terminal.stopReason != HarnessStopReason.BUDGET_EXHAUSTED
                ) {
                    failures += OfflineHarnessFailureCode.BUDGET_STOP_MISSING
                }
            }
        }
        return failures
    }

    /** Pairs ordinary tool requests with results by invocation ID and verifies successful receipts. */
    private fun validateToolRoundTrips(events: List<HarnessEvent>): Set<OfflineHarnessFailureCode> {
        val failures = linkedSetOf<OfflineHarnessFailureCode>()
        val pendingByInvocation = mutableMapOf<String, String?>()
        val seenInvocationIds = mutableSetOf<String>()
        var unkeyedRequests = 0
        events.forEach { event ->
            when {
                event.kind == HarnessEventKind.TOOL_REQUESTED && event.detailCode != DUPLICATE_CALL_DETAIL -> {
                    val invocationId = event.invocationId?.takeIf { it.isNotBlank() }
                    if (invocationId == null) {
                        failures += OfflineHarnessFailureCode.TOOL_INVOCATION_ID_MISSING
                        unkeyedRequests++
                    } else if (!seenInvocationIds.add(invocationId)) {
                        failures += OfflineHarnessFailureCode.DUPLICATE_TOOL_INVOCATION_ID
                    } else {
                        pendingByInvocation[invocationId] = event.detailCode
                    }
                }
                event.kind == HarnessEventKind.TOOL_RESULT_RECORDED -> {
                    val invocationId = event.invocationId?.takeIf { it.isNotBlank() }
                    if (invocationId == null) {
                        failures += OfflineHarnessFailureCode.TOOL_INVOCATION_ID_MISSING
                        failures += OfflineHarnessFailureCode.UNMATCHED_TOOL_RESULT
                    } else if (!pendingByInvocation.containsKey(invocationId)) {
                        failures += OfflineHarnessFailureCode.UNMATCHED_TOOL_RESULT
                    } else {
                        val requestedDetail = pendingByInvocation.remove(invocationId)
                        if (requestedDetail != event.detailCode) {
                            failures += OfflineHarnessFailureCode.TOOL_RESULT_DETAIL_MISMATCH
                        }
                        if (event.toolOutcome != HarnessToolOutcome.REPORTED_OK) {
                            failures += OfflineHarnessFailureCode.TOOL_RESULT_OUTCOME_NOT_REPORTED_OK
                        }
                    }
                }
            }
        }
        if (pendingByInvocation.isNotEmpty() || unkeyedRequests > 0) {
            failures += OfflineHarnessFailureCode.UNMATCHED_TOOL_REQUEST
        }
        return failures
    }

    private fun HarnessEvent.isTerminal(): Boolean =
        kind == HarnessEventKind.TASK_STOPPED || kind == HarnessEventKind.TASK_FAILED
}

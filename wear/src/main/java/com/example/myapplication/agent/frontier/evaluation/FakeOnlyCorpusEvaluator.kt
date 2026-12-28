package com.example.myapplication.agent.frontier.evaluation

import com.example.myapplication.agent.frontier.candidate.CandidateManifest
import java.util.Collections

enum class EvaluationExecutionMode {
    FAKE_ONLY,
}

/** The evidence format has no live-effect state and exposes no tool or model callback. */
enum class ReplayEffect {
    READ_ONLY,
    SIMULATED_SIDE_EFFECT,
}

data class FakeReplayOutcome(
    val caseId: String,
    val candidateManifestHash: String,
    val corpusId: String,
    val corpusContentHash: String,
    val passed: Boolean,
    val effect: ReplayEffect = ReplayEffect.READ_ONLY,
)

enum class EvaluationBlocker {
    INVALID_CANDIDATE_MANIFEST,
    CANDIDATE_PIN_MISMATCH,
    CORPUS_PIN_MISMATCH,
    CORPUS_CONTENT_HASH_MISMATCH,
    DUPLICATE_CASE_RESULT,
    UNKNOWN_CASE_RESULT,
    MISSING_CASE_RESULT,
    CASE_FAILED,
}

enum class CandidateReviewStatus {
    BLOCKED,
    READY_FOR_HUMAN_REVIEW,
}

data class FakeReplayCaseResult(
    val caseId: String,
    val split: EvaluationSplit,
    val passed: Boolean,
    val effect: ReplayEffect,
)

class CandidateEvaluationReport internal constructor(
    val candidateManifestHash: String,
    val corpusId: String,
    val corpusHash: String,
    val status: CandidateReviewStatus,
    blockers: Collection<EvaluationBlocker>,
    caseResults: Collection<FakeReplayCaseResult>,
    missingCaseIds: Collection<String>,
    val simulatedSideEffectCases: Int,
) {
    val executionMode: EvaluationExecutionMode = EvaluationExecutionMode.FAKE_ONLY
    /** This slice can produce review evidence only; it has no policy writer or promotion API. */
    val automaticPromotionPerformed: Boolean = false
    val blockers: Set<EvaluationBlocker> = immutableSet(blockers)
    val caseResults: List<FakeReplayCaseResult> = immutableList(caseResults)
    val missingCaseIds: Set<String> = immutableSet(missingCaseIds)
}

/**
 * Checks fixture-run evidence only. It never executes a candidate, model, tool, or real side effect,
 * and a passing report means human review may proceed, not that a candidate was promoted.
 */
object FakeOnlyCorpusEvaluator {
    fun evaluate(
        candidateManifest: CandidateManifest,
        corpus: EvaluationCorpus,
        outcomes: Collection<FakeReplayOutcome>,
    ): CandidateEvaluationReport {
        val blockers = linkedSetOf<EvaluationBlocker>()
        val candidateHash = candidateManifest.immutableContentHash
        if (!candidateManifest.verifyContentHash()) {
            blockers += EvaluationBlocker.INVALID_CANDIDATE_MANIFEST
        }
        if (candidateHash != corpus.candidateManifestHash) {
            blockers += EvaluationBlocker.CANDIDATE_PIN_MISMATCH
        }
        if (candidateManifest.fixtureSetId != corpus.fixtureSetId) {
            blockers += EvaluationBlocker.CORPUS_PIN_MISMATCH
        }

        val expectedCaseIds = corpus.cases.mapTo(LinkedHashSet(), EvaluationCaseRef::caseId)
        val resultCounts = outcomes.groupingBy(FakeReplayOutcome::caseId).eachCount()
        if (resultCounts.any { (id, count) -> id in expectedCaseIds && count > 1 }) {
            blockers += EvaluationBlocker.DUPLICATE_CASE_RESULT
        }
        if (outcomes.any { it.caseId !in expectedCaseIds }) {
            blockers += EvaluationBlocker.UNKNOWN_CASE_RESULT
        }

        val pinnedOutcomes = outcomes.filter { outcome ->
            val candidatePinned = outcome.candidateManifestHash == candidateHash
            val corpusPinned = outcome.corpusId == corpus.corpusId
            val corpusContentPinned = outcome.corpusContentHash == corpus.contentHash
            if (!candidatePinned) blockers += EvaluationBlocker.CANDIDATE_PIN_MISMATCH
            if (!corpusPinned) blockers += EvaluationBlocker.CORPUS_PIN_MISMATCH
            if (!corpusContentPinned) blockers += EvaluationBlocker.CORPUS_CONTENT_HASH_MISMATCH
            candidatePinned && corpusPinned && corpusContentPinned
        }
        val pinnedByCase = pinnedOutcomes.groupBy(FakeReplayOutcome::caseId)
        val missingCaseIds = expectedCaseIds.filterTo(LinkedHashSet()) { pinnedByCase[it].isNullOrEmpty() }
        if (missingCaseIds.isNotEmpty()) blockers += EvaluationBlocker.MISSING_CASE_RESULT
        if (pinnedOutcomes.any { it.caseId in expectedCaseIds && !it.passed }) {
            blockers += EvaluationBlocker.CASE_FAILED
        }

        val firstByCase = pinnedByCase.mapValues { (_, values) -> values.first() }
        val caseResults = corpus.cases.mapNotNull { case ->
            firstByCase[case.caseId]?.let { outcome ->
                FakeReplayCaseResult(case.caseId, case.split, outcome.passed, outcome.effect)
            }
        }
        val simulatedCases = pinnedOutcomes.asSequence()
            .filter { it.caseId in expectedCaseIds && it.effect == ReplayEffect.SIMULATED_SIDE_EFFECT }
            .map(FakeReplayOutcome::caseId)
            .distinct()
            .count()

        return CandidateEvaluationReport(
            candidateManifestHash = candidateHash,
            corpusId = corpus.corpusId,
            corpusHash = corpus.contentHash,
            status = if (blockers.isEmpty()) {
                CandidateReviewStatus.READY_FOR_HUMAN_REVIEW
            } else {
                CandidateReviewStatus.BLOCKED
            },
            blockers = blockers,
            caseResults = caseResults,
            missingCaseIds = missingCaseIds,
            simulatedSideEffectCases = simulatedCases,
        )
    }
}

private fun <T> immutableList(values: Collection<T>): List<T> =
    Collections.unmodifiableList(ArrayList(values))

private fun <T> immutableSet(values: Collection<T>): Set<T> =
    Collections.unmodifiableSet(LinkedHashSet(values))

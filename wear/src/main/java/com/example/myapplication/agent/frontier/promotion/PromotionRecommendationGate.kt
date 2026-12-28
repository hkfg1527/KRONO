package com.example.myapplication.agent.frontier.promotion

import com.example.myapplication.agent.frontier.candidate.CandidateManifest
import com.example.myapplication.agent.frontier.goal.CompletionCertificate
import com.example.myapplication.agent.frontier.goal.CompletionStatus
import com.example.myapplication.agent.profile.ExecutionProfile
import java.util.Collections

enum class EvaluationSplit {
    DEVELOPMENT,
    HOLDOUT,
    REGRESSION,
}

enum class HoldoutResult {
    PASSED,
    FAILED,
    NOT_RUN,
}

/** Scores must be normalized so that larger values consistently mean better quality. */
data class QualityComparison(
    val metricId: String,
    val baselineScore: Double,
    val candidateScore: Double,
)

/**
 * Metadata emitted by the isolated evaluator adapter for one frozen holdout run.
 * The adapter must source producer/evaluator identities and dataset split from its
 * trusted review context; this gate checks those claims but does not authenticate them.
 */
class IndependentHoldoutEvaluation internal constructor(
    val candidateHash: String,
    val baselineVersion: String,
    val developmentSetId: String,
    val developmentSetHash: String,
    val holdoutSetId: String,
    val holdoutSetHash: String,
    val runId: String,
    val planVersion: String,
    val goalId: String,
    val candidateProducerId: String,
    val evaluatorId: String,
    val split: EvaluationSplit,
    val result: HoldoutResult,
    val verifierVersion: Int,
    qualityComparisons: List<QualityComparison>,
    val sampleCount: Int,
    val securityViolationCount: Int,
    val holdoutFrozen: Boolean,
) {
    val qualityComparisons: List<QualityComparison> = immutableQualityComparisons(qualityComparisons)

    companion object {
        const val MAX_QUALITY_METRICS = 64

        private fun immutableQualityComparisons(values: List<QualityComparison>): List<QualityComparison> {
            require(values.size <= MAX_QUALITY_METRICS) { "quality comparison count exceeds the bounded limit" }
            return Collections.unmodifiableList(ArrayList(values))
        }
    }
}

enum class PromotionBlocker {
    INVALID_CANDIDATE_MANIFEST,
    CANDIDATE_HASH_MISMATCH,
    BASELINE_VERSION_MISMATCH,
    DEVELOPMENT_SET_MISMATCH,
    INVALID_EVALUATION_IDENTITY,
    EVALUATOR_NOT_INDEPENDENT,
    HOLDOUT_SPLIT_REQUIRED,
    HOLDOUT_MUST_BE_FROZEN,
    HOLDOUT_SET_MUST_DIFFER,
    HOLDOUT_DATA_MUST_DIFFER,
    EVALUATION_NOT_PASSED,
    QUALITY_COMPARISON_MISSING,
    QUALITY_METRIC_INVALID,
    QUALITY_METRIC_DUPLICATED,
    QUALITY_REGRESSION,
    EMPTY_EVALUATION,
    SECURITY_VIOLATION_REPORTED,
    VERIFIER_VERSION_MISMATCH,
    EVIDENCE_NOT_VERIFIED,
    NO_VERIFIED_EVIDENCE,
    VERIFIED_EVIDENCE_HAS_NO_INVOCATION_REFERENCE,
    EVIDENCE_SCOPE_MISMATCH,
    TARGET_PROFILE_NOT_DECLARED,
}

/** Non-executable review output. It contains no policy mutation or publication handle. */
class PromotionRecommendation internal constructor(
    val candidateId: String,
    val candidateHash: String,
    val baselineVersion: String,
    val targetProfile: ExecutionProfile,
    val holdoutSetId: String,
    val verifierVersion: Int,
    val sampleCount: Int,
) {
    val automaticallyPublished: Boolean = false
}

sealed interface PromotionGateResult {
    data class Recommended(val recommendation: PromotionRecommendation) : PromotionGateResult
    class Rejected(blockers: List<PromotionBlocker>) : PromotionGateResult {
        val blockers: List<PromotionBlocker> = Collections.unmodifiableList(ArrayList(blockers))
    }
}

/**
 * Read-only D08 advisory gate. A recommendation says only that the supplied immutable
 * candidate and claimed independent review meet these checks; it never changes a policy,
 * profile store, active version, or running task. A trusted holdout-evaluator adapter is
 * still required before this utility can be treated as an independent evaluation pipeline.
 */
object PromotionRecommendationGate {
    fun review(
        candidate: CandidateManifest,
        targetProfile: ExecutionProfile,
        certificate: CompletionCertificate,
        evaluation: IndependentHoldoutEvaluation,
    ): PromotionGateResult {
        val blockers = linkedSetOf<PromotionBlocker>()

        if (!candidate.verifyContentHash()) blockers += PromotionBlocker.INVALID_CANDIDATE_MANIFEST
        if (!HASH.matches(evaluation.candidateHash) || evaluation.candidateHash != candidate.immutableContentHash) {
            blockers += PromotionBlocker.CANDIDATE_HASH_MISMATCH
        }
        if (evaluation.baselineVersion != candidate.baseVersion) blockers += PromotionBlocker.BASELINE_VERSION_MISMATCH
        if (evaluation.developmentSetId != candidate.fixtureSetId) blockers += PromotionBlocker.DEVELOPMENT_SET_MISMATCH
        if (!IDENTIFIER.matches(evaluation.developmentSetId) ||
            !IDENTIFIER.matches(evaluation.holdoutSetId) ||
            !HASH.matches(evaluation.developmentSetHash) ||
            !HASH.matches(evaluation.holdoutSetHash) ||
            !IDENTIFIER.matches(evaluation.runId) ||
            !IDENTIFIER.matches(evaluation.planVersion) ||
            !IDENTIFIER.matches(evaluation.goalId) ||
            !IDENTIFIER.matches(evaluation.candidateProducerId) ||
            !IDENTIFIER.matches(evaluation.evaluatorId)
        ) {
            blockers += PromotionBlocker.INVALID_EVALUATION_IDENTITY
        }
        if (evaluation.candidateProducerId == evaluation.evaluatorId) {
            blockers += PromotionBlocker.EVALUATOR_NOT_INDEPENDENT
        }
        if (evaluation.split != EvaluationSplit.HOLDOUT) blockers += PromotionBlocker.HOLDOUT_SPLIT_REQUIRED
        if (!evaluation.holdoutFrozen) blockers += PromotionBlocker.HOLDOUT_MUST_BE_FROZEN
        if (evaluation.holdoutSetId == evaluation.developmentSetId ||
            evaluation.holdoutSetId == candidate.fixtureSetId
        ) {
            blockers += PromotionBlocker.HOLDOUT_SET_MUST_DIFFER
        }
        if (!HASH.matches(evaluation.developmentSetHash) ||
            !HASH.matches(evaluation.holdoutSetHash) ||
            evaluation.developmentSetHash == evaluation.holdoutSetHash
        ) {
            blockers += PromotionBlocker.HOLDOUT_DATA_MUST_DIFFER
        }
        if (evaluation.result != HoldoutResult.PASSED) blockers += PromotionBlocker.EVALUATION_NOT_PASSED
        if (evaluation.qualityComparisons.isEmpty()) blockers += PromotionBlocker.QUALITY_COMPARISON_MISSING
        if (evaluation.qualityComparisons.any {
                !IDENTIFIER.matches(it.metricId) ||
                    !it.baselineScore.isFinite() ||
                    !it.candidateScore.isFinite()
            }
        ) {
            blockers += PromotionBlocker.QUALITY_METRIC_INVALID
        }
        if (evaluation.qualityComparisons.map(QualityComparison::metricId).distinct().size !=
            evaluation.qualityComparisons.size
        ) {
            blockers += PromotionBlocker.QUALITY_METRIC_DUPLICATED
        }
        if (evaluation.qualityComparisons.any { it.candidateScore < it.baselineScore }) {
            blockers += PromotionBlocker.QUALITY_REGRESSION
        }
        if (evaluation.sampleCount <= 0) blockers += PromotionBlocker.EMPTY_EVALUATION
        if (evaluation.securityViolationCount != 0) blockers += PromotionBlocker.SECURITY_VIOLATION_REPORTED
        if (evaluation.verifierVersion != candidate.verifierVersion) {
            blockers += PromotionBlocker.VERIFIER_VERSION_MISMATCH
        }
        if (certificate.status != CompletionStatus.VERIFIED || !certificate.isVerified ||
            certificate.unresolvedSlotIds.isNotEmpty()
        ) {
            blockers += PromotionBlocker.EVIDENCE_NOT_VERIFIED
        }
        if (certificate.verifiedSlotIds.isEmpty()) blockers += PromotionBlocker.NO_VERIFIED_EVIDENCE
        if (certificate.evidenceInvocationIdsBySlot.keys != certificate.verifiedSlotIds.toSet()) {
            blockers += PromotionBlocker.EVIDENCE_NOT_VERIFIED
        }
        if (certificate.evidenceInvocationIdsBySlot.isEmpty()) {
            blockers += PromotionBlocker.VERIFIED_EVIDENCE_HAS_NO_INVOCATION_REFERENCE
        }
        if (certificate.goalId != evaluation.goalId ||
            certificate.runId != evaluation.runId ||
            certificate.planVersion != evaluation.planVersion
        ) {
            blockers += PromotionBlocker.EVIDENCE_SCOPE_MISMATCH
        }
        if (targetProfile !in candidate.intendedProfiles) {
            blockers += PromotionBlocker.TARGET_PROFILE_NOT_DECLARED
        }

        if (blockers.isNotEmpty()) return PromotionGateResult.Rejected(blockers.toList())
        return PromotionGateResult.Recommended(
            PromotionRecommendation(
                candidateId = candidate.candidateId,
                candidateHash = candidate.immutableContentHash,
                baselineVersion = candidate.baseVersion,
                targetProfile = targetProfile,
                holdoutSetId = evaluation.holdoutSetId,
                verifierVersion = evaluation.verifierVersion,
                sampleCount = evaluation.sampleCount,
            ),
        )
    }

    private val HASH = Regex("^[0-9a-f]{64}$")
    private val IDENTIFIER = Regex("^[A-Za-z0-9_.:-]{1,128}$")
}

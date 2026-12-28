package com.example.myapplication.agent.frontier.promotion

import com.example.myapplication.agent.frontier.candidate.CandidateHook
import com.example.myapplication.agent.frontier.candidate.CandidateManifest
import com.example.myapplication.agent.frontier.candidate.CandidateModule
import com.example.myapplication.agent.frontier.candidate.CandidateProvenance
import com.example.myapplication.agent.frontier.candidate.CandidateResourceBudget
import com.example.myapplication.agent.frontier.candidate.EngineCompatibility
import com.example.myapplication.agent.frontier.goal.EvidenceSlot
import com.example.myapplication.agent.frontier.goal.EvidenceVerification
import com.example.myapplication.agent.frontier.goal.GoalContract
import com.example.myapplication.agent.frontier.goal.ProgressTracker
import com.example.myapplication.agent.profile.ExecutionProfile
import com.example.myapplication.agent.runtime.HarnessToolOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromotionRecommendationGateTest {
    @Test
    fun matchingHashIndependentFrozenHoldoutAndVerifiedEvidenceOnlyRecommend() {
        val candidate = candidate()

        val result = PromotionRecommendationGate.review(
            candidate = candidate,
            targetProfile = ExecutionProfile.FRONTIER,
            certificate = verifiedCertificate(),
            evaluation = passedHoldout(candidate),
        )

        val recommendation = (result as PromotionGateResult.Recommended).recommendation
        assertEquals(candidate.immutableContentHash, recommendation.candidateHash)
        assertEquals(candidate.baseVersion, recommendation.baselineVersion)
        assertEquals(ExecutionProfile.FRONTIER, recommendation.targetProfile)
        assertEquals("fixture_holdout", recommendation.holdoutSetId)
        assertFalse(recommendation.automaticallyPublished)
    }

    @Test
    fun evaluationHashMismatchIsRejected() {
        val candidate = candidate()

        val mismatch = PromotionRecommendationGate.review(
            candidate,
            ExecutionProfile.FRONTIER,
            verifiedCertificate(),
            passedHoldout(candidate, candidateHash = "0".repeat(64)),
        ).rejected()

        assertTrue(PromotionBlocker.CANDIDATE_HASH_MISMATCH in mismatch.blockers)
    }

    @Test
    fun failedOrUnfrozenOrReusedHoldoutCannotRecommend() {
        val candidate = candidate()
        val failed = passedHoldout(candidate, result = HoldoutResult.FAILED)
        val unfrozen = passedHoldout(candidate, holdoutFrozen = false)
        val reused = passedHoldout(candidate, holdoutSetId = candidate.fixtureSetId)
        val aliasedData = passedHoldout(candidate, holdoutSetHash = "1".repeat(64))
        val wrongBaseline = passedHoldout(candidate, baselineVersion = "policy-other")
        val wrongVerifier = passedHoldout(candidate, verifierVersion = candidate.verifierVersion + 1)
        val wrongSplit = passedHoldout(candidate, split = EvaluationSplit.DEVELOPMENT)

        listOf(failed, unfrozen, reused, aliasedData, wrongBaseline, wrongVerifier, wrongSplit).forEach { evaluation ->
            val decision = PromotionRecommendationGate.review(
                candidate,
                ExecutionProfile.FRONTIER,
                verifiedCertificate(),
                evaluation,
            ).rejected()
            assertTrue(decision.blockers.isNotEmpty())
        }
    }

    @Test
    fun securityViolationsOrMissingSamplesRejectEvenWhenEvaluationSaysPassed() {
        val candidate = candidate()
        val unsafe = passedHoldout(candidate, securityViolationCount = 1)
        val empty = passedHoldout(candidate, sampleCount = 0)

        val unsafeDecision = PromotionRecommendationGate.review(
            candidate,
            ExecutionProfile.FRONTIER,
            verifiedCertificate(),
            unsafe,
        ).rejected()
        val emptyDecision = PromotionRecommendationGate.review(
            candidate,
            ExecutionProfile.FRONTIER,
            verifiedCertificate(),
            empty,
        ).rejected()

        assertTrue(PromotionBlocker.SECURITY_VIOLATION_REPORTED in unsafeDecision.blockers)
        assertTrue(PromotionBlocker.EMPTY_EVALUATION in emptyDecision.blockers)
    }

    @Test
    fun goalMustCarryVerifiedEvidenceAndMatchEvaluationScope() {
        val candidate = candidate()
        val noEvidence = ProgressTracker(
            GoalContract("direct", "run-1", "plan-1", emptyList(), directGoal = true),
        ).certificate()
        val mismatched = verifiedCertificate(runId = "run-other")

        val emptyDecision = PromotionRecommendationGate.review(
            candidate,
            ExecutionProfile.FRONTIER,
            noEvidence,
            passedHoldout(candidate),
        ).rejected()
        val mismatchDecision = PromotionRecommendationGate.review(
            candidate,
            ExecutionProfile.FRONTIER,
            mismatched,
            passedHoldout(candidate),
        ).rejected()

        assertTrue(PromotionBlocker.NO_VERIFIED_EVIDENCE in emptyDecision.blockers)
        assertTrue(PromotionBlocker.EVIDENCE_SCOPE_MISMATCH in mismatchDecision.blockers)
    }

    @Test
    fun producerAndEvaluatorMustBeDifferentAndTargetProfileMustBeDeclared() {
        val candidate = candidate()
        val sameActor = passedHoldout(candidate, evaluatorId = "producer-1")
        val undeclaredTarget = PromotionRecommendationGate.review(
            candidate,
            ExecutionProfile.LITE,
            verifiedCertificate(),
            passedHoldout(candidate),
        ).rejected()
        val sameActorDecision = PromotionRecommendationGate.review(
            candidate,
            ExecutionProfile.FRONTIER,
            verifiedCertificate(),
            sameActor,
        ).rejected()

        assertTrue(PromotionBlocker.EVALUATOR_NOT_INDEPENDENT in sameActorDecision.blockers)
        assertTrue(PromotionBlocker.TARGET_PROFILE_NOT_DECLARED in undeclaredTarget.blockers)
    }

    @Test
    fun combinedCandidateQualityRegressionIsRejectedEvenWhenOtherChecksPass() {
        val candidate = candidate()
        val regressed = passedHoldout(
            candidate,
            qualityComparisons = listOf(
                QualityComparison("task_success", baselineScore = 0.92, candidateScore = 0.88),
            ),
        )

        val result = PromotionRecommendationGate.review(
            candidate,
            ExecutionProfile.FRONTIER,
            verifiedCertificate(),
            regressed,
        ).rejected()

        assertTrue(PromotionBlocker.QUALITY_REGRESSION in result.blockers)
    }

    @Test
    fun emptyInvalidOrDuplicateQualityMetricsCannotRecommend() {
        val candidate = candidate()
        val noMetrics = passedHoldout(candidate, qualityComparisons = emptyList())
        val invalid = passedHoldout(
            candidate,
            qualityComparisons = listOf(QualityComparison("task_success", Double.NaN, 1.0)),
        )
        val duplicated = passedHoldout(
            candidate,
            qualityComparisons = listOf(
                QualityComparison("task_success", 0.9, 0.9),
                QualityComparison("task_success", 0.9, 0.95),
            ),
        )

        assertTrue(
            PromotionBlocker.QUALITY_COMPARISON_MISSING in PromotionRecommendationGate.review(
                candidate,
                ExecutionProfile.FRONTIER,
                verifiedCertificate(),
                noMetrics,
            ).rejected().blockers,
        )
        assertTrue(
            PromotionBlocker.QUALITY_METRIC_INVALID in PromotionRecommendationGate.review(
                candidate,
                ExecutionProfile.FRONTIER,
                verifiedCertificate(),
                invalid,
            ).rejected().blockers,
        )
        assertTrue(
            PromotionBlocker.QUALITY_METRIC_DUPLICATED in PromotionRecommendationGate.review(
                candidate,
                ExecutionProfile.FRONTIER,
                verifiedCertificate(),
                duplicated,
            ).rejected().blockers,
        )
    }

    @Test
    fun evaluatorSummaryAndRejectedBlockersAreImmutableSnapshots() {
        val candidate = candidate()
        val source = mutableListOf(QualityComparison("task_success", 0.9, 0.9))
        val evaluation = passedHoldout(candidate, qualityComparisons = source)
        source += QualityComparison("latency_quality", 0.8, 0.7)
        val rejected = PromotionRecommendationGate.review(
            candidate,
            ExecutionProfile.FRONTIER,
            verifiedCertificate(),
            passedHoldout(candidate, result = HoldoutResult.FAILED),
        ).rejected()

        assertEquals(1, evaluation.qualityComparisons.size)
        assertTrue(runCatching { (evaluation.qualityComparisons as MutableList).clear() }.isFailure)
        assertTrue(runCatching { (rejected.blockers as MutableList).clear() }.isFailure)
    }

    @Test
    fun evaluatorMetricsAreBounded() {
        val candidate = candidate()
        val tooMany = (0..IndependentHoldoutEvaluation.MAX_QUALITY_METRICS).map {
            QualityComparison("metric-$it", 0.5, 0.5)
        }

        assertTrue(runCatching { passedHoldout(candidate, qualityComparisons = tooMany) }.isFailure)
    }

    @Test
    fun candidateSchemaCannotDeclareRoleMergePermissionOrVerifierMutationModules() {
        assertEquals(
            setOf(
                CandidateModule.SYSTEM_INSTRUCTION,
                CandidateModule.CONTEXT_SELECTION,
                CandidateModule.TOOL_RANKING,
                CandidateModule.STOP_POLICY,
                CandidateModule.PLAN_SELECTION,
                CandidateModule.READ_ONLY_SUBAGENT_TOPOLOGY,
            ),
            CandidateModule.entries.toSet(),
        )
        assertFalse(CandidateModule.entries.any { it.name.contains("PERMISSION") || it.name.contains("VERIFIER") })
    }

    private fun candidate() = CandidateManifest.create(
        candidateId = "cand_test_a1",
        baseVersion = "policy-7",
        policySchemaVersion = 1,
        engineCompatibility = EngineCompatibility(minApi = 33, maxApi = 37),
        intendedProfiles = listOf(ExecutionProfile.FRONTIER),
        changedModules = listOf(CandidateModule.CONTEXT_SELECTION),
        allowedHooks = listOf(CandidateHook.BEFORE_CONTEXT_PROJECTION),
        dependencies = emptyList(),
        conflicts = emptyList(),
        declaredResources = CandidateResourceBudget(2, 4, 1, 1, 1),
        fixtureSetId = "fixture_dev",
        verifierVersion = 1,
        provenance = CandidateProvenance.FRONTIER_GENERATED,
        createdAtEpochMillis = 1L,
    )

    private fun passedHoldout(
        candidate: CandidateManifest,
        candidateHash: String = candidate.immutableContentHash,
        baselineVersion: String = candidate.baseVersion,
        developmentSetId: String = candidate.fixtureSetId,
        holdoutSetId: String = "fixture_holdout",
        holdoutSetHash: String = "2".repeat(64),
        evaluatorId: String = "evaluator-1",
        split: EvaluationSplit = EvaluationSplit.HOLDOUT,
        result: HoldoutResult = HoldoutResult.PASSED,
        verifierVersion: Int = candidate.verifierVersion,
        qualityComparisons: List<QualityComparison> = listOf(
            QualityComparison("task_success", baselineScore = 0.90, candidateScore = 0.91),
        ),
        sampleCount: Int = 24,
        securityViolationCount: Int = 0,
        holdoutFrozen: Boolean = true,
    ) = IndependentHoldoutEvaluation(
        candidateHash = candidateHash,
        baselineVersion = baselineVersion,
        developmentSetId = developmentSetId,
        developmentSetHash = "1".repeat(64),
        holdoutSetId = holdoutSetId,
        holdoutSetHash = holdoutSetHash,
        runId = "run-1",
        planVersion = "plan-1",
        goalId = "promotion-goal",
        candidateProducerId = "producer-1",
        evaluatorId = evaluatorId,
        split = split,
        result = result,
        verifierVersion = verifierVersion,
        qualityComparisons = qualityComparisons,
        sampleCount = sampleCount,
        securityViolationCount = securityViolationCount,
        holdoutFrozen = holdoutFrozen,
    )

    private fun verifiedCertificate(runId: String = "run-1") = ProgressTracker(
        GoalContract(
            goalId = "promotion-goal",
            runId = runId,
            planVersion = "plan-1",
            evidenceSlots = listOf(EvidenceSlot("candidate-verified")),
        ),
    ).apply {
        record(
            "candidate-verified",
            runId,
            "plan-1",
            HarnessToolOutcome.REPORTED_OK,
            EvidenceVerification.VERIFIED,
            "holdout-receipt-1",
            1L,
        )
    }.certificate()

    private fun PromotionGateResult.rejected(): PromotionGateResult.Rejected {
        assertTrue(this is PromotionGateResult.Rejected)
        return this as PromotionGateResult.Rejected
    }
}

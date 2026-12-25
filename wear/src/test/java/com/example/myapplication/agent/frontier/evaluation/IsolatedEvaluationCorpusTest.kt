package com.example.myapplication.agent.frontier.evaluation

import com.example.myapplication.agent.frontier.candidate.CandidateHook
import com.example.myapplication.agent.frontier.candidate.CandidateManifest
import com.example.myapplication.agent.frontier.candidate.CandidateModule
import com.example.myapplication.agent.frontier.candidate.CandidateProvenance
import com.example.myapplication.agent.frontier.candidate.CandidateResourceBudget
import com.example.myapplication.agent.frontier.candidate.EngineCompatibility
import com.example.myapplication.agent.profile.ExecutionProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IsolatedEvaluationCorpusTest {
    @Test
    fun rejectsLeakageAcrossTrainDevAndHoldoutPartitions() {
        val manifest = sampleManifest()
        val result = EvaluationCorpus.create(
            manifest,
            "corpus_public_01",
            listOf(
                ref("case_train_01", "group_shared", EvaluationSplit.TRAIN),
                ref("case_dev_01", "group_shared", EvaluationSplit.DEV),
                ref("case_holdout_01", "group_shared", EvaluationSplit.HOLDOUT),
            ),
        )

        assertTrue(result is EvaluationCorpusBuildResult.Invalid)
        assertTrue((result as EvaluationCorpusBuildResult.Invalid).issues.any {
            it is EvaluationCorpusIssue.SplitLeakage &&
                it.leakageGroupId == "group_shared" &&
                it.splits == setOf(EvaluationSplit.TRAIN, EvaluationSplit.DEV, EvaluationSplit.HOLDOUT)
        })
    }

    @Test
    fun acceptsDisjointSplitReferencesAndPinsCandidateFixtureHash() {
        val manifest = sampleManifest()
        val input = mutableListOf(
            ref("case_train_01", "group_train_01", EvaluationSplit.TRAIN),
            ref("case_dev_01", "group_dev_01", EvaluationSplit.DEV),
            ref("case_holdout_01", "group_holdout_01", EvaluationSplit.HOLDOUT),
        )
        val corpus = validCorpus(manifest, input)
        val reorderedCorpus = validCorpus(manifest, input.reversed())
        val pinnedHash = corpus.candidateManifestHash

        input.clear()

        assertEquals(pinnedHash, manifest.immutableContentHash)
        assertEquals(pinnedHash, corpus.candidateManifestHash)
        assertEquals(corpus.contentHash, reorderedCorpus.contentHash)
        assertEquals(3, corpus.cases.size)
        assertEquals("fixture_public_01", corpus.fixtureSetId)
    }

    @Test
    fun missingPartitionOrDuplicateCaseIdRejectsCorpus() {
        val manifest = sampleManifest()
        val missingHoldout = EvaluationCorpus.create(
            manifest,
            "corpus_public_01",
            listOf(
                ref("case_train_01", "group_train_01", EvaluationSplit.TRAIN),
                ref("case_dev_01", "group_dev_01", EvaluationSplit.DEV),
            ),
        )
        assertTrue(missingHoldout is EvaluationCorpusBuildResult.Invalid)
        assertTrue((missingHoldout as EvaluationCorpusBuildResult.Invalid).issues.any {
            it == EvaluationCorpusIssue.EmptySplit(EvaluationSplit.HOLDOUT)
        })

        val duplicateCase = EvaluationCorpus.create(
            manifest,
            "corpus_public_01",
            listOf(
                ref("case_duplicate", "group_train_01", EvaluationSplit.TRAIN),
                ref("case_duplicate", "group_dev_01", EvaluationSplit.DEV),
                ref("case_holdout_01", "group_holdout_01", EvaluationSplit.HOLDOUT),
            ),
        )
        assertTrue(duplicateCase is EvaluationCorpusBuildResult.Invalid)
        assertTrue((duplicateCase as EvaluationCorpusBuildResult.Invalid).issues.any {
            it is EvaluationCorpusIssue.DuplicateCaseId
        })
    }

    @Test
    fun rejectsSensitiveLookingOpaqueIdentifiers() {
        val result = EvaluationCorpus.create(
            sampleManifest(),
            "corpus_public_01",
            listOf(
                ref("case_password_a1", "group_train_01", EvaluationSplit.TRAIN),
                ref("case_dev_01", "group_dev_01", EvaluationSplit.DEV),
                ref("case_holdout_01", "group_holdout_01", EvaluationSplit.HOLDOUT),
            ),
        )

        assertTrue(result is EvaluationCorpusBuildResult.Invalid)
        assertTrue((result as EvaluationCorpusBuildResult.Invalid).issues.any {
            it is EvaluationCorpusIssue.InvalidCaseId
        })
    }

    @Test
    fun failedHoldoutCaseBlocksReviewAndNeverPromotesCandidate() {
        val manifest = sampleManifest()
        val corpus = validCorpus(manifest)

        val report = FakeOnlyCorpusEvaluator.evaluate(
            manifest,
            corpus,
            outcomes(manifest, corpus, holdoutPassed = false),
        )

        assertEquals(CandidateReviewStatus.BLOCKED, report.status)
        assertTrue(EvaluationBlocker.CASE_FAILED in report.blockers)
        assertFalse(report.automaticPromotionPerformed)
    }

    @Test
    fun passingFakeReplayOnlyBecomesEligibleForHumanReview() {
        val manifest = sampleManifest()
        val corpus = validCorpus(manifest)

        val report = FakeOnlyCorpusEvaluator.evaluate(
            manifest,
            corpus,
            outcomes(manifest, corpus),
        )

        assertEquals(CandidateReviewStatus.READY_FOR_HUMAN_REVIEW, report.status)
        assertFalse(report.automaticPromotionPerformed)
        assertEquals(EvaluationExecutionMode.FAKE_ONLY, report.executionMode)
    }

    @Test
    fun replayRecordsCannotDescribeRealSideEffectsAndArePinnedToCandidateAndCorpus() {
        val manifest = sampleManifest()
        val corpus = validCorpus(manifest)
        val fakeSideEffectCase = FakeReplayOutcome(
            caseId = "case_holdout_01",
            candidateManifestHash = manifest.immutableContentHash,
            corpusId = corpus.corpusId,
            corpusContentHash = corpus.contentHash,
            passed = true,
            effect = ReplayEffect.SIMULATED_SIDE_EFFECT,
        )
        val report = FakeOnlyCorpusEvaluator.evaluate(
            manifest,
            corpus,
            listOf(
                FakeReplayOutcome("case_train_01", manifest.immutableContentHash, corpus.corpusId, corpus.contentHash, true),
                FakeReplayOutcome("case_dev_01", manifest.immutableContentHash, corpus.corpusId, corpus.contentHash, true),
                fakeSideEffectCase,
            ),
        )

        assertEquals(EvaluationExecutionMode.FAKE_ONLY, report.executionMode)
        assertEquals(1, report.simulatedSideEffectCases)
        assertFalse(report.automaticPromotionPerformed)

        val staleCandidateOutcome = fakeSideEffectCase.copy(candidateManifestHash = "0".repeat(64))
        val staleReport = FakeOnlyCorpusEvaluator.evaluate(
            manifest,
            corpus,
            listOf(
                FakeReplayOutcome("case_train_01", manifest.immutableContentHash, corpus.corpusId, corpus.contentHash, true),
                FakeReplayOutcome("case_dev_01", manifest.immutableContentHash, corpus.corpusId, corpus.contentHash, true),
                staleCandidateOutcome,
            ),
        )
        assertEquals(CandidateReviewStatus.BLOCKED, staleReport.status)
        assertTrue(EvaluationBlocker.CANDIDATE_PIN_MISMATCH in staleReport.blockers)

        val staleCorpusOutcome = fakeSideEffectCase.copy(corpusContentHash = "f".repeat(64))
        val staleCorpusReport = FakeOnlyCorpusEvaluator.evaluate(
            manifest,
            corpus,
            listOf(
                FakeReplayOutcome("case_train_01", manifest.immutableContentHash, corpus.corpusId, corpus.contentHash, true),
                FakeReplayOutcome("case_dev_01", manifest.immutableContentHash, corpus.corpusId, corpus.contentHash, true),
                staleCorpusOutcome,
            ),
        )
        assertEquals(CandidateReviewStatus.BLOCKED, staleCorpusReport.status)
        assertTrue(EvaluationBlocker.CORPUS_CONTENT_HASH_MISMATCH in staleCorpusReport.blockers)
    }

    @Test
    fun missingDuplicateAndUnknownOutcomesBlockTheWholeCandidate() {
        val manifest = sampleManifest()
        val corpus = validCorpus(manifest)
        val base = FakeReplayOutcome(
            "case_train_01",
            manifest.immutableContentHash,
            corpus.corpusId,
            corpus.contentHash,
            true,
        )

        val report = FakeOnlyCorpusEvaluator.evaluate(
            manifest,
            corpus,
            listOf(
                base,
                base,
                FakeReplayOutcome("case_unknown_01", manifest.immutableContentHash, corpus.corpusId, corpus.contentHash, true),
            ),
        )

        assertEquals(CandidateReviewStatus.BLOCKED, report.status)
        assertTrue(EvaluationBlocker.DUPLICATE_CASE_RESULT in report.blockers)
        assertTrue(EvaluationBlocker.UNKNOWN_CASE_RESULT in report.blockers)
        assertTrue(EvaluationBlocker.MISSING_CASE_RESULT in report.blockers)
        assertFalse(report.automaticPromotionPerformed)
    }

    private fun validCorpus(
        manifest: CandidateManifest,
        cases: List<EvaluationCaseRef> = listOf(
            ref("case_train_01", "group_train_01", EvaluationSplit.TRAIN),
            ref("case_dev_01", "group_dev_01", EvaluationSplit.DEV),
            ref("case_holdout_01", "group_holdout_01", EvaluationSplit.HOLDOUT),
        ),
    ): EvaluationCorpus {
        val result = EvaluationCorpus.create(manifest, "corpus_public_01", cases)
        assertTrue(result is EvaluationCorpusBuildResult.Valid)
        return (result as EvaluationCorpusBuildResult.Valid).corpus
    }

    private fun outcomes(
        manifest: CandidateManifest,
        corpus: EvaluationCorpus,
        holdoutPassed: Boolean = true,
    ) = listOf(
        FakeReplayOutcome("case_train_01", manifest.immutableContentHash, corpus.corpusId, corpus.contentHash, true),
        FakeReplayOutcome("case_dev_01", manifest.immutableContentHash, corpus.corpusId, corpus.contentHash, true),
        FakeReplayOutcome("case_holdout_01", manifest.immutableContentHash, corpus.corpusId, corpus.contentHash, holdoutPassed),
    )

    private fun ref(id: String, group: String, split: EvaluationSplit) =
        EvaluationCaseRef(id, group, split)

    private fun sampleManifest() = CandidateManifest.create(
        candidateId = "cand_eval_a1",
        baseVersion = "policy-7",
        policySchemaVersion = 1,
        engineCompatibility = EngineCompatibility(3, 5),
        intendedProfiles = listOf(ExecutionProfile.FRONTIER),
        changedModules = listOf(CandidateModule.CONTEXT_SELECTION),
        allowedHooks = listOf(CandidateHook.BEFORE_CONTEXT_PROJECTION),
        dependencies = emptyList(),
        conflicts = emptyList(),
        declaredResources = CandidateResourceBudget(20, 12, 1, 2, 1),
        fixtureSetId = "fixture_public_01",
        verifierVersion = 1,
        provenance = CandidateProvenance.HUMAN_AUTHORED,
        createdAtEpochMillis = 1_700_000_000_000L,
    )
}

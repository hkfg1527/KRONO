package com.example.myapplication.agent.frontier.goal

import com.example.myapplication.agent.runtime.HarnessToolOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GoalContractTest {
    @Test
    fun directGoalCanCompleteWithoutModelOrToolEvidence() {
        val tracker = ProgressTracker(
            GoalContract(
                goalId = "direct-1",
                runId = "run-1",
                planVersion = "plan-1",
                evidenceSlots = emptyList(),
                directGoal = true,
            ),
        )

        val certificate = tracker.certificate()

        assertEquals(CompletionStatus.VERIFIED, certificate.status)
        assertTrue(certificate.isVerified)
        assertTrue(certificate.verifiedSlotIds.isEmpty())
        assertTrue(certificate.evidenceInvocationIdsBySlot.isEmpty())
    }

    @Test
    fun requiredEvidenceMustHaveSuccessfulReceiptAndIndependentVerification() {
        val tracker = trackerWithRequiredSlot()

        assertFalse(tracker.certificate().isVerified)
        assertEquals(CompletionStatus.UNKNOWN, tracker.certificate().status)

        tracker.record(
            slotId = "saved",
            runId = "run-1",
            planVersion = "plan-1",
            receipt = HarnessToolOutcome.REPORTED_OK,
            verification = EvidenceVerification.NOT_RUN,
            invocationId = "invocation-1",
            eventSequence = 1L,
        )
        assertFalse(tracker.certificate().isVerified)

        tracker.record(
            slotId = "saved",
            runId = "run-1",
            planVersion = "plan-1",
            receipt = HarnessToolOutcome.REPORTED_OK,
            verification = EvidenceVerification.VERIFIED,
            invocationId = "invocation-2",
            eventSequence = 2L,
        )

        assertEquals(CompletionStatus.VERIFIED, tracker.certificate().status)
        assertEquals(listOf("saved"), tracker.certificate().verifiedSlotIds)
    }

    @Test
    fun unknownNotRunAndApprovalWaitCannotProduceVerifiedCertificate() {
        val unknown = trackerWithRequiredSlot().apply {
            record("saved", "run-1", "plan-1", HarnessToolOutcome.UNKNOWN, EvidenceVerification.VERIFIED, "unknown-1", 1L)
        }
        val notRun = trackerWithRequiredSlot().apply {
            record("saved", "run-1", "plan-1", HarnessToolOutcome.NOT_RUN, EvidenceVerification.VERIFIED, "not-run-1", 1L)
        }
        val approval = trackerWithRequiredSlot().apply {
            record("saved", "run-1", "plan-1", HarnessToolOutcome.NOT_RUN, EvidenceVerification.NEEDS_USER, "approval-1", 1L)
        }

        assertEquals(CompletionStatus.UNKNOWN, unknown.certificate().status)
        assertEquals(CompletionStatus.UNKNOWN, notRun.certificate().status)
        assertEquals(CompletionStatus.NEEDS_USER, approval.certificate().status)
        assertFalse(unknown.certificate().isVerified)
        assertFalse(notRun.certificate().isVerified)
        assertFalse(approval.certificate().isVerified)
    }

    @Test
    fun verifiedEvidenceAndUnknownEvidenceRemainPartial() {
        val tracker = ProgressTracker(
            GoalContract(
                goalId = "two-step",
                runId = "run-1",
                planVersion = "plan-1",
                evidenceSlots = listOf(EvidenceSlot("first"), EvidenceSlot("second")),
            ),
        )
        tracker.record("first", "run-1", "plan-1", HarnessToolOutcome.REPORTED_OK, EvidenceVerification.VERIFIED, "invoke-first", 1L)
        tracker.record("second", "run-1", "plan-1", HarnessToolOutcome.UNKNOWN, EvidenceVerification.UNKNOWN, "invoke-second", 2L)

        val certificate = tracker.certificate()

        assertEquals(CompletionStatus.PARTIAL, certificate.status)
        assertFalse(certificate.isVerified)
        assertEquals(listOf("first"), certificate.verifiedSlotIds)
        assertEquals(listOf("second"), certificate.unresolvedSlotIds)
        assertEquals(mapOf("first" to "invoke-first"), certificate.evidenceInvocationIdsBySlot)
        assertEquals(mapOf("first" to 1L), certificate.evidenceEventSequencesBySlot)
    }

    @Test
    fun runOrPlanScopeMismatchIsRejectedWithoutChangingProgress() {
        val tracker = trackerWithRequiredSlot()

        assertTrue(runCatching {
            tracker.record("saved", "other-run", "plan-1", HarnessToolOutcome.REPORTED_OK, EvidenceVerification.VERIFIED, "invocation-1", 1L)
        }.isFailure)
        assertTrue(runCatching {
            tracker.record("saved", "run-1", "other-plan", HarnessToolOutcome.REPORTED_OK, EvidenceVerification.VERIFIED, "invocation-1", 1L)
        }.isFailure)

        assertEquals(CompletionStatus.UNKNOWN, tracker.certificate().status)
        assertFalse(tracker.certificate().isVerified)
    }

    @Test
    fun successfulReceiptAloneDoesNotTrustModelClaimOrMarkEvidenceVerified() {
        val tracker = trackerWithRequiredSlot()

        tracker.record(
            slotId = "saved",
            runId = "run-1",
            planVersion = "plan-1",
            receipt = HarnessToolOutcome.REPORTED_OK,
            verification = null,
            invocationId = "invocation-1",
            eventSequence = 1L,
        )

        assertEquals(CompletionStatus.UNKNOWN, tracker.certificate().status)
        assertFalse(tracker.certificate().isVerified)
    }

    @Test
    fun laterUnknownReceiptCannotInheritAnEarlierVerifiedObservation() {
        val tracker = trackerWithRequiredSlot()
        tracker.record("saved", "run-1", "plan-1", HarnessToolOutcome.REPORTED_OK, EvidenceVerification.VERIFIED, "invocation-1", 1L)
        assertTrue(tracker.certificate().isVerified)

        tracker.record("saved", "run-1", "plan-1", HarnessToolOutcome.UNKNOWN, EvidenceVerification.VERIFIED, "invocation-2", 2L)

        assertEquals(CompletionStatus.UNKNOWN, tracker.certificate().status)
        assertFalse(tracker.certificate().isVerified)
    }

    @Test
    fun undeclaredSlotsAndAmbiguousContractsAreRejected() {
        val tracker = trackerWithRequiredSlot()

        assertTrue(runCatching {
            tracker.record("invented", "run-1", "plan-1", HarnessToolOutcome.REPORTED_OK, EvidenceVerification.VERIFIED, "invocation-1", 1L)
        }.isFailure)
        assertTrue(runCatching {
            GoalContract("ambiguous", "run-1", "plan-1", listOf(EvidenceSlot("optional", required = false)))
        }.isFailure)
        assertTrue(runCatching {
            GoalContract("duplicate", "run-1", "plan-1", listOf(EvidenceSlot("same"), EvidenceSlot("same")))
        }.isFailure)
        assertTrue(runCatching {
            GoalContract("direct-with-slot", "run-1", "plan-1", listOf(EvidenceSlot("optional", false)), directGoal = true)
        }.isFailure)
    }

    @Test
    fun goalSlotsAndCertificateSnapshotsCannotBeMutatedByCallers() {
        val source = mutableListOf(EvidenceSlot("saved"))
        val contract = GoalContract("immutable", "run-1", "plan-1", source)
        source += EvidenceSlot("late")
        val tracker = ProgressTracker(contract)
        tracker.record("saved", "run-1", "plan-1", HarnessToolOutcome.REPORTED_OK, EvidenceVerification.VERIFIED, "invocation-1", 1L)
        val certificate = tracker.certificate()

        assertEquals(listOf("saved"), contract.evidenceSlots.map { it.slotId })
        assertTrue(runCatching { (contract.evidenceSlots as MutableList).clear() }.isFailure)
        assertTrue(runCatching { (certificate.verifiedSlotIds as MutableList).clear() }.isFailure)
        assertTrue(runCatching { (certificate.evidenceInvocationIdsBySlot as MutableMap).clear() }.isFailure)
        assertTrue(runCatching { (certificate.evidenceEventSequencesBySlot as MutableMap).clear() }.isFailure)
        assertTrue(certificate.isVerified)
    }

    @Test
    fun contractRejectsExcessiveSlotCountAndMissingInvocationIdentity() {
        assertTrue(runCatching {
            GoalContract(
                "too-many",
                "run-1",
                "plan-1",
                (0..GoalContract.MAX_EVIDENCE_SLOTS).map { EvidenceSlot("slot-$it") },
            )
        }.isFailure)
        val tracker = trackerWithRequiredSlot()
        assertTrue(runCatching {
            tracker.record("saved", "run-1", "plan-1", HarnessToolOutcome.REPORTED_OK, EvidenceVerification.VERIFIED, " ", 1L)
        }.isFailure)
        assertFalse(tracker.certificate().isVerified)
    }

    @Test
    fun staleOrDuplicateEventSequenceCannotOverwriteNewerEvidence() {
        val tracker = trackerWithRequiredSlot()
        tracker.record("saved", "run-1", "plan-1", HarnessToolOutcome.REPORTED_OK, EvidenceVerification.VERIFIED, "newer", 12L)

        assertTrue(runCatching {
            tracker.record("saved", "run-1", "plan-1", HarnessToolOutcome.UNKNOWN, EvidenceVerification.UNKNOWN, "older", 11L)
        }.isFailure)
        assertTrue(runCatching {
            tracker.record("saved", "run-1", "plan-1", HarnessToolOutcome.UNKNOWN, EvidenceVerification.UNKNOWN, "duplicate", 12L)
        }.isFailure)

        assertTrue(tracker.certificate().isVerified)
        assertEquals(mapOf("saved" to "newer"), tracker.certificate().evidenceInvocationIdsBySlot)
    }

    private fun trackerWithRequiredSlot() = ProgressTracker(
        GoalContract(
            goalId = "goal-1",
            runId = "run-1",
            planVersion = "plan-1",
            evidenceSlots = listOf(EvidenceSlot("saved")),
        ),
    )
}

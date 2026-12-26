package com.example.myapplication.agent.runtime

import com.example.myapplication.agent.AgentLoopPolicy
import com.example.myapplication.agent.IdleSpinDecision
import com.example.myapplication.agent.StepBudgetGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RunLoopPolicyTest {

    private val allowedDetailCode = Regex("^[a-z0-9_]*$")

    @Test
    fun stopReasonWireValuesMatchContract() {
        assertEquals("completed", RunStopReason.COMPLETED.wire)
        assertEquals("cancelled", RunStopReason.CANCELLED.wire)
        assertEquals("budget_exhausted", RunStopReason.BUDGET_EXHAUSTED.wire)
        assertEquals("deadline_exceeded", RunStopReason.DEADLINE_EXCEEDED.wire)
        assertEquals("repeat_failure", RunStopReason.REPEAT_FAILURE.wire)
        assertEquals("idle_spin", RunStopReason.IDLE_SPIN.wire)
        assertEquals("approval_required", RunStopReason.APPROVAL_REQUIRED.wire)
        assertEquals("verification_failed", RunStopReason.VERIFICATION_FAILED.wire)
    }

    @Test
    fun evaluateBeforeStepContinuesWhenWithinAllLimits() {
        val policy = RunLoopPolicy(RunLoopLimits(maxSteps = 4, deadlineAtMs = 5_000L))

        val decision = policy.evaluateBeforeStep(
            RunLoopSnapshot(
                stepsUsed = 3,
                consecutiveFailures = 2,
                idleSpinRepeats = 4,
                nowMs = 4_999L,
            )
        )

        assertTrue(decision.shouldContinue)
        assertNull(decision.stopReason)
        assertEquals("", decision.detail)
    }

    @Test
    fun evaluateBeforeStepReturnsEveryStopReasonAndSafeDetail() {
        val policy = RunLoopPolicy(
            RunLoopLimits(
                maxSteps = 5,
                deadlineAtMs = 1_000L,
                maxConsecutiveFailures = 3,
                idleSpinLimit = 4,
            )
        )

        val cases = listOf(
            RunLoopSnapshot(0, 0, 0, cancelled = true) to RunStopReason.CANCELLED,
            RunLoopSnapshot(0, 0, 0, approvalRequired = true) to RunStopReason.APPROVAL_REQUIRED,
            RunLoopSnapshot(0, 0, 0, nowMs = 1_000L) to RunStopReason.DEADLINE_EXCEEDED,
            RunLoopSnapshot(0, 0, 0, budgetExhausted = true) to RunStopReason.BUDGET_EXHAUSTED,
            RunLoopSnapshot(5, 0, 0) to RunStopReason.BUDGET_EXHAUSTED,
            RunLoopSnapshot(0, 0, 4) to RunStopReason.IDLE_SPIN,
            RunLoopSnapshot(0, 3, 0) to RunStopReason.REPEAT_FAILURE,
            RunLoopSnapshot(0, 0, 0, verificationFailed = true) to RunStopReason.VERIFICATION_FAILED,
        )

        for ((snapshot, expected) in cases) {
            val decision = policy.evaluateBeforeStep(snapshot)
            assertFalse("expected stop for $expected", decision.shouldContinue)
            assertEquals(expected, decision.stopReason)
            assertTrue("detail must be bounded metadata code: '${decision.detail}'", allowedDetailCode.matches(decision.detail))
        }
    }

    @Test
    fun evaluateBeforeStepEnforcesStrictPrecedence() {
        val policy = RunLoopPolicy(
            RunLoopLimits(
                maxSteps = 2,
                deadlineAtMs = 500L,
                maxConsecutiveFailures = 2,
                idleSpinLimit = 2,
            )
        )

        val cancelledBeatsAll = policy.evaluateBeforeStep(
            RunLoopSnapshot(
                stepsUsed = 2,
                consecutiveFailures = 2,
                idleSpinRepeats = 2,
                cancelled = true,
                budgetExhausted = true,
                approvalRequired = true,
                verificationFailed = true,
                nowMs = 600L,
            )
        )
        assertEquals(RunStopReason.CANCELLED, cancelledBeatsAll.stopReason)

        val approvalBeatsDeadline = policy.evaluateBeforeStep(
            RunLoopSnapshot(
                stepsUsed = 2,
                consecutiveFailures = 2,
                idleSpinRepeats = 2,
                budgetExhausted = true,
                approvalRequired = true,
                verificationFailed = true,
                nowMs = 600L,
            )
        )
        assertEquals(RunStopReason.APPROVAL_REQUIRED, approvalBeatsDeadline.stopReason)

        val deadlineBeatsBudget = policy.evaluateBeforeStep(
            RunLoopSnapshot(
                stepsUsed = 2,
                consecutiveFailures = 2,
                idleSpinRepeats = 2,
                budgetExhausted = true,
                verificationFailed = true,
                nowMs = 500L,
            )
        )
        assertEquals(RunStopReason.DEADLINE_EXCEEDED, deadlineBeatsBudget.stopReason)

        val budgetBeatsIdleSpin = policy.evaluateBeforeStep(
            RunLoopSnapshot(
                stepsUsed = 2,
                consecutiveFailures = 2,
                idleSpinRepeats = 2,
                verificationFailed = true,
                nowMs = 499L,
            )
        )
        assertEquals(RunStopReason.BUDGET_EXHAUSTED, budgetBeatsIdleSpin.stopReason)

        val idleSpinBeatsRepeatFailure = policy.evaluateBeforeStep(
            RunLoopSnapshot(
                stepsUsed = 1,
                consecutiveFailures = 2,
                idleSpinRepeats = 2,
                verificationFailed = true,
                nowMs = 499L,
            )
        )
        assertEquals(RunStopReason.IDLE_SPIN, idleSpinBeatsRepeatFailure.stopReason)

        val repeatFailureBeatsVerification = policy.evaluateBeforeStep(
            RunLoopSnapshot(
                stepsUsed = 1,
                consecutiveFailures = 2,
                idleSpinRepeats = 1,
                verificationFailed = true,
                nowMs = 499L,
            )
        )
        assertEquals(RunStopReason.REPEAT_FAILURE, repeatFailureBeatsVerification.stopReason)

        val verificationLast = policy.evaluateBeforeStep(
            RunLoopSnapshot(
                stepsUsed = 1,
                consecutiveFailures = 1,
                idleSpinRepeats = 1,
                verificationFailed = true,
                nowMs = 499L,
            )
        )
        assertEquals(RunStopReason.VERIFICATION_FAILED, verificationLast.stopReason)
    }

    @Test
    fun deadlineHandlingCoversNullPastExactAndFuture() {
        val noDeadline = RunLoopPolicy(RunLoopLimits(deadlineAtMs = null))
        assertTrue(noDeadline.evaluateBeforeStep(RunLoopSnapshot(0, 0, 0, nowMs = Long.MAX_VALUE)).shouldContinue)

        val bounded = RunLoopPolicy(RunLoopLimits(deadlineAtMs = 2_000L))
        assertTrue(bounded.evaluateBeforeStep(RunLoopSnapshot(0, 0, 0, nowMs = 1_999L)).shouldContinue)
        assertEquals(
            RunStopReason.DEADLINE_EXCEEDED,
            bounded.evaluateBeforeStep(RunLoopSnapshot(0, 0, 0, nowMs = 2_000L)).stopReason,
        )
        assertEquals(
            RunStopReason.DEADLINE_EXCEEDED,
            bounded.evaluateBeforeStep(RunLoopSnapshot(0, 0, 0, nowMs = 2_500L)).stopReason,
        )
    }

    @Test
    fun toolFailureTrackingIncrementsResetsTracksRetriesAndNeverOverflows() {
        val policy = RunLoopPolicy(RunLoopLimits(maxConsecutiveFailures = 3, maxToolRetries = 2))
        assertEquals(0, policy.consecutiveFailures)
        assertFalse(policy.shouldRetryTool())

        policy.recordToolOutcome(failed = true, retryable = true)
        assertEquals(1, policy.consecutiveFailures)
        assertEquals(1, policy.consecutiveRetryableFailures)
        assertTrue(policy.shouldRetryTool())

        policy.recordToolOutcome(failed = true, retryable = true)
        assertEquals(2, policy.consecutiveFailures)
        assertEquals(2, policy.consecutiveRetryableFailures)
        assertTrue(policy.shouldRetryTool())

        policy.recordToolOutcome(failed = true, retryable = true)
        assertEquals(3, policy.consecutiveFailures)
        assertEquals(3, policy.consecutiveRetryableFailures)
        assertFalse(policy.shouldRetryTool())
        assertEquals(
            RunStopReason.REPEAT_FAILURE,
            policy.evaluateBeforeStep(RunLoopSnapshot(0, policy.consecutiveFailures, 0)).stopReason,
        )

        policy.recordToolOutcome(failed = false)
        assertEquals(0, policy.consecutiveFailures)
        assertEquals(0, policy.consecutiveRetryableFailures)
        assertFalse(policy.shouldRetryTool())

        policy.recordToolOutcome(failed = true, retryable = true)
        policy.recordToolOutcome(failed = true, retryable = false)
        assertEquals(2, policy.consecutiveFailures)
        assertEquals(0, policy.consecutiveRetryableFailures)
        assertFalse(policy.shouldRetryTool())

        policy.resetFailures()
        assertEquals(0, policy.consecutiveFailures)
        assertEquals(0, policy.consecutiveRetryableFailures)

        // Ensure Int.MAX_VALUE never wraps negative
        val field = RunLoopPolicy::class.java.getDeclaredField("consecutiveFailures")
        field.isAccessible = true
        field.setInt(policy, Int.MAX_VALUE)
        policy.recordToolOutcome(failed = true, retryable = false)
        assertEquals(Int.MAX_VALUE, policy.consecutiveFailures)
    }

    @Test
    fun recordStepDelegatesToIdleSpinDetectorAndResetsOnSignatureChangeOrNull() {
        val policy = RunLoopPolicy(RunLoopLimits(idleSpinLimit = 5))
        assertEquals(IdleSpinDecision.CONTINUE, policy.recordStep("secret_tool#{\"token\":\"abc\"}"))
        assertEquals(IdleSpinDecision.CONTINUE, policy.recordStep("secret_tool#{\"token\":\"abc\"}"))
        assertEquals(IdleSpinDecision.NUDGE, policy.recordStep("secret_tool#{\"token\":\"abc\"}"))
        assertEquals(3, policy.idleSpinRepeats)
        assertEquals(IdleSpinDecision.NUDGE, policy.recordStep("secret_tool#{\"token\":\"abc\"}"))
        assertEquals(IdleSpinDecision.STOP, policy.recordStep("secret_tool#{\"token\":\"abc\"}"))

        val stopDecision = policy.evaluateBeforeStep(
            RunLoopSnapshot(policy.stepsUsed, policy.consecutiveFailures, policy.idleSpinRepeats)
        )
        assertEquals(RunStopReason.IDLE_SPIN, stopDecision.stopReason)
        assertFalse(stopDecision.detail.contains("secret_tool"))
        assertFalse(stopDecision.detail.contains("abc"))

        assertEquals(IdleSpinDecision.CONTINUE, policy.recordStep("other_tool#{}"))
        assertEquals(1, policy.idleSpinRepeats)

        assertEquals(IdleSpinDecision.CONTINUE, policy.recordStep(null))
        assertEquals(0, policy.idleSpinRepeats)
        assertEquals(7, policy.stepsUsed)

        // Clamped lower bound (1 -> MIN_IDLE_SPIN_STOP = 2): second identical call stops directly.
        val aggressive = RunLoopPolicy(RunLoopLimits(idleSpinLimit = 1))
        assertEquals(AgentLoopPolicy.MIN_IDLE_SPIN_STOP, aggressive.effectiveIdleSpinLimit)
        assertEquals(IdleSpinDecision.CONTINUE, aggressive.recordStep("same#{}"))
        assertEquals(IdleSpinDecision.STOP, aggressive.recordStep("same#{}"))
    }

    @Test
    fun maxStepsAndFailureThresholdsAreClampedSafely() {
        val low = RunLoopPolicy(RunLoopLimits(maxSteps = 0, maxConsecutiveFailures = 0, maxToolRetries = -3))
        assertEquals(StepBudgetGate.MIN_MAX_STEPS, low.effectiveMaxSteps)
        assertEquals(1, low.effectiveMaxConsecutiveFailures)
        assertEquals(0, low.effectiveMaxToolRetries)
        assertTrue(low.evaluateBeforeStep(RunLoopSnapshot(0, 0, 0)).shouldContinue)
        assertEquals(RunStopReason.BUDGET_EXHAUSTED, low.evaluateBeforeStep(RunLoopSnapshot(1, 0, 0)).stopReason)
        assertEquals(RunStopReason.REPEAT_FAILURE, low.evaluateBeforeStep(RunLoopSnapshot(0, 1, 0)).stopReason)

        val high = RunLoopPolicy(RunLoopLimits(maxSteps = 999, idleSpinLimit = 99))
        assertEquals(StepBudgetGate.MAX_MAX_STEPS, high.effectiveMaxSteps)
        assertEquals(AgentLoopPolicy.MAX_IDLE_SPIN_STOP, high.effectiveIdleSpinLimit)
        assertTrue(high.evaluateBeforeStep(RunLoopSnapshot(99, 0, 7)).shouldContinue)
        assertEquals(RunStopReason.BUDGET_EXHAUSTED, high.evaluateBeforeStep(RunLoopSnapshot(100, 0, 0)).stopReason)
        assertEquals(RunStopReason.IDLE_SPIN, high.evaluateBeforeStep(RunLoopSnapshot(0, 0, 8)).stopReason)
    }

    @Test
    fun completeReturnsCompletedOrVerificationFailed() {
        val policy = RunLoopPolicy()
        val ok = policy.complete(verificationOk = true)
        assertFalse(ok.shouldContinue)
        assertEquals(RunStopReason.COMPLETED, ok.stopReason)
        assertEquals("completed", ok.detail)

        val failed = policy.complete(verificationOk = false)
        assertFalse(failed.shouldContinue)
        assertEquals(RunStopReason.VERIFICATION_FAILED, failed.stopReason)
        assertEquals("verification_failed", failed.detail)
    }
}

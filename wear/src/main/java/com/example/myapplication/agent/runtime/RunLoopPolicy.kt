package com.example.myapplication.agent.runtime

import com.example.myapplication.agent.AgentLoopPolicy
import com.example.myapplication.agent.IdleSpinDecision
import com.example.myapplication.agent.IdleSpinDetector
import com.example.myapplication.agent.StepBudgetDecision
import com.example.myapplication.agent.StepBudgetGate

/** Stable wire reasons explaining why an agent loop stopped. */
enum class RunStopReason(val wire: String) {
    COMPLETED("completed"),
    CANCELLED("cancelled"),
    BUDGET_EXHAUSTED("budget_exhausted"),
    DEADLINE_EXCEEDED("deadline_exceeded"),
    REPEAT_FAILURE("repeat_failure"),
    IDLE_SPIN("idle_spin"),
    APPROVAL_REQUIRED("approval_required"),
    VERIFICATION_FAILED("verification_failed"),
}

/** Bounds governing a single agent run loop. */
data class RunLoopLimits(
    val maxSteps: Int = StepBudgetGate.DEFAULT_MAX_STEPS,
    val deadlineAtMs: Long? = null,
    val maxConsecutiveFailures: Int = DEFAULT_MAX_CONSECUTIVE_FAILURES,
    val idleSpinLimit: Int = AgentLoopPolicy.IDLE_SPIN_STOP_AFTER,
    val maxToolRetries: Int = DEFAULT_MAX_TOOL_RETRIES,
) {
    companion object {
        const val DEFAULT_MAX_CONSECUTIVE_FAILURES = 3
        const val DEFAULT_MAX_TOOL_RETRIES = 2
    }
}

/** Outcome of a loop-policy gate check. [detail] is always a bounded metadata-only code. */
data class RunLoopDecision(
    val shouldContinue: Boolean,
    val stopReason: RunStopReason? = null,
    val detail: String = "",
)

/** Point-in-time loop counters and flags evaluated before starting a step. */
data class RunLoopSnapshot(
    val stepsUsed: Int,
    val consecutiveFailures: Int,
    val idleSpinRepeats: Int,
    val cancelled: Boolean = false,
    val budgetExhausted: Boolean = false,
    val approvalRequired: Boolean = false,
    val verificationFailed: Boolean = false,
    val nowMs: Long = 0L,
)

/**
 * Single-owner run loop policy unifying cancellation, approval, wall-clock deadline,
 * step/task budget, idle-spin, consecutive failure, and verification checks into one
 * deterministic stop-reason contract.
 *
 * Step clamping and checks delegate to [StepBudgetGate]; duplicate-call spin detection
 * delegates to [AgentLoopPolicy] and [IdleSpinDetector] so thresholds are never duplicated.
 * Instances are owned by a single loop execution and must not be mutated concurrently from
 * multiple threads without external synchronization.
 */
class RunLoopPolicy(
    val limits: RunLoopLimits = RunLoopLimits(),
    private val idleSpinDetector: IdleSpinDetector = IdleSpinDetector(limits.idleSpinLimit),
) {
    val effectiveMaxSteps: Int = StepBudgetGate.clampMaxSteps(limits.maxSteps)
    val effectiveIdleSpinLimit: Int = limits.idleSpinLimit.coerceIn(
        AgentLoopPolicy.MIN_IDLE_SPIN_STOP,
        AgentLoopPolicy.MAX_IDLE_SPIN_STOP,
    )
    val effectiveMaxConsecutiveFailures: Int = limits.maxConsecutiveFailures.coerceAtLeast(1)
    val effectiveMaxToolRetries: Int = limits.maxToolRetries.coerceAtLeast(0)

    var stepsUsed: Int = 0
        private set

    var consecutiveFailures: Int = 0
        private set

    var consecutiveRetryableFailures: Int = 0
        private set

    var idleSpinRepeats: Int = 0
        private set

    private var lastSignature: String? = null

    /**
     * Evaluate whether the next loop step may proceed.
     *
     * Precedence:
     * CANCELLED -> APPROVAL_REQUIRED -> DEADLINE_EXCEEDED -> BUDGET_EXHAUSTED ->
     * IDLE_SPIN -> REPEAT_FAILURE -> VERIFICATION_FAILED -> continue.
     */
    fun evaluateBeforeStep(snapshot: RunLoopSnapshot): RunLoopDecision {
        val deadline = limits.deadlineAtMs
        return when {
            snapshot.cancelled -> stop(RunStopReason.CANCELLED, "cancelled")
            snapshot.approvalRequired -> stop(RunStopReason.APPROVAL_REQUIRED, "approval_required")
            deadline != null && snapshot.nowMs >= deadline ->
                stop(RunStopReason.DEADLINE_EXCEEDED, "deadline_exceeded")
            snapshot.budgetExhausted -> stop(RunStopReason.BUDGET_EXHAUSTED, "budget_exhausted")
            StepBudgetGate.check(snapshot.stepsUsed.coerceAtLeast(0), limits.maxSteps) ==
                StepBudgetDecision.HALT -> stop(RunStopReason.BUDGET_EXHAUSTED, "step_limit_reached")
            AgentLoopPolicy.idleSpinDecision(
                consecutiveSameCall = snapshot.idleSpinRepeats,
                stopAfter = limits.idleSpinLimit,
            ) == IdleSpinDecision.STOP -> stop(RunStopReason.IDLE_SPIN, "idle_spin")
            snapshot.consecutiveFailures >= effectiveMaxConsecutiveFailures ->
                stop(RunStopReason.REPEAT_FAILURE, "repeat_failure")
            snapshot.verificationFailed ->
                stop(RunStopReason.VERIFICATION_FAILED, "verification_failed")
            else -> RunLoopDecision(shouldContinue = true)
        }
    }

    /** Record the outcome of an executed tool call without risking integer overflow. */
    fun recordToolOutcome(failed: Boolean, retryable: Boolean = false) {
        if (!failed) {
            resetFailures()
            return
        }
        if (consecutiveFailures < Int.MAX_VALUE) {
            consecutiveFailures += 1
        }
        if (retryable) {
            if (consecutiveRetryableFailures < Int.MAX_VALUE) {
                consecutiveRetryableFailures += 1
            }
        } else {
            consecutiveRetryableFailures = 0
        }
    }

    /** Reset consecutive failure and retry counters after recovery or success. */
    fun resetFailures() {
        consecutiveFailures = 0
        consecutiveRetryableFailures = 0
    }

    /** Whether the most recent retryable failure remains within [effectiveMaxToolRetries]. */
    fun shouldRetryTool(): Boolean = consecutiveRetryableFailures in 1..effectiveMaxToolRetries

    /**
     * Advance the recorded step count and delegate duplicate-call tracking to [IdleSpinDetector].
     * A null or empty [signature] resets the consecutive spin streak.
     */
    fun recordStep(signature: String? = null): IdleSpinDecision {
        if (stepsUsed < Int.MAX_VALUE) {
            stepsUsed += 1
        }
        if (signature.isNullOrEmpty()) {
            lastSignature = null
            idleSpinRepeats = 0
            idleSpinDetector.reset()
            return IdleSpinDecision.CONTINUE
        }
        if (signature == lastSignature) {
            if (idleSpinRepeats < Int.MAX_VALUE) {
                idleSpinRepeats += 1
            }
        } else {
            lastSignature = signature
            idleSpinRepeats = 1
        }
        return idleSpinDetector.observe(signature)
    }

    /** Produce the terminal decision when the loop finishes without hitting an earlier guard. */
    fun complete(verificationOk: Boolean = true): RunLoopDecision = if (verificationOk) {
        stop(RunStopReason.COMPLETED, RunStopReason.COMPLETED.wire)
    } else {
        stop(RunStopReason.VERIFICATION_FAILED, RunStopReason.VERIFICATION_FAILED.wire)
    }

    private fun stop(reason: RunStopReason, detail: String): RunLoopDecision = RunLoopDecision(
        shouldContinue = false,
        stopReason = reason,
        detail = detail,
    )
}

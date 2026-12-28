package com.example.myapplication.agent

/** Counts observed app transport attempts, not delivery or billing. */
data class AttemptCount(val initial: Int, val retry: Int) {
    init { require(initial >= 0 && retry >= 0) }
}
data class ModelAttemptReceipt(
    val primary: AttemptCount,
    val subAgent: AttemptCount,
    val riskNarration: AttemptCount,
    val ownerReview: AttemptCount,
    val controlledWorker: AttemptCount,
)

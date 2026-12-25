package com.example.myapplication.agent.frontier.goal

import com.example.myapplication.agent.runtime.HarnessToolOutcome
import java.util.Collections

/**
 * A bounded, run-scoped description of what must be evidenced before a goal can
 * be certified. It stores an opaque goal identifier, not model-authored success text.
 */
class GoalContract internal constructor(
    val goalId: String,
    val runId: String,
    val planVersion: String,
    evidenceSlots: List<EvidenceSlot>,
    val directGoal: Boolean = false,
) {
    val evidenceSlots: List<EvidenceSlot> = immutableSlots(evidenceSlots)

    init {
        require(IDENTIFIER.matches(goalId)) { "goalId must be a bounded identifier" }
        require(IDENTIFIER.matches(runId)) { "runId must be a bounded identifier" }
        require(IDENTIFIER.matches(planVersion)) { "planVersion must be a bounded identifier" }
        require(this.evidenceSlots.map { it.slotId }.distinct().size == this.evidenceSlots.size) {
            "evidence slot identifiers must be unique"
        }
        require(!directGoal || this.evidenceSlots.isEmpty()) {
            "deterministic direct goals cannot declare deferred evidence slots"
        }
        require(directGoal || this.evidenceSlots.any(EvidenceSlot::required)) {
            "a non-direct goal must declare at least one required evidence slot"
        }
    }

    companion object {
        const val MAX_EVIDENCE_SLOTS = 64
        private val IDENTIFIER = Regex("^[A-Za-z0-9_.:-]{1,128}$")

        private fun immutableSlots(values: List<EvidenceSlot>): List<EvidenceSlot> {
            require(values.size <= MAX_EVIDENCE_SLOTS) { "evidence slot count exceeds the bounded contract limit" }
            return Collections.unmodifiableList(ArrayList(values))
        }
    }
}

/** A named proof obligation. The slot itself never represents observed success. */
data class EvidenceSlot(
    val slotId: String,
    val required: Boolean = true,
) {
    init {
        require(IDENTIFIER.matches(slotId)) { "slotId must be a bounded identifier" }
    }

    companion object {
        private val IDENTIFIER = Regex("^[A-Za-z0-9_.:-]{1,128}$")
    }
}

/** Result of a deterministic verifier that examined the referenced tool evidence. */
enum class EvidenceVerification {
    VERIFIED,
    UNKNOWN,
    NOT_RUN,
    NEEDS_USER,
}

enum class EvidenceStatus {
    PENDING,
    VERIFIED,
    UNKNOWN,
    NOT_RUN,
    NEEDS_USER,
    FAILED,
}

enum class CompletionStatus {
    VERIFIED,
    PARTIAL,
    UNKNOWN,
    NEEDS_USER,
    FAILED,
}

/**
 * A read-only completion statement scoped to one goal, run, and plan version.
 * Its constructor is internal so callers obtain certificates from ProgressTracker.
 */
class CompletionCertificate internal constructor(
    val goalId: String,
    val runId: String,
    val planVersion: String,
    val status: CompletionStatus,
    verifiedSlotIds: List<String>,
    unresolvedSlotIds: List<String>,
    evidenceInvocationIdsBySlot: Map<String, String>,
    evidenceEventSequencesBySlot: Map<String, Long>,
) {
    val verifiedSlotIds: List<String> = Collections.unmodifiableList(ArrayList(verifiedSlotIds))
    val unresolvedSlotIds: List<String> = Collections.unmodifiableList(ArrayList(unresolvedSlotIds))
    val evidenceInvocationIdsBySlot: Map<String, String> = Collections.unmodifiableMap(LinkedHashMap(evidenceInvocationIdsBySlot))
    val evidenceEventSequencesBySlot: Map<String, Long> = Collections.unmodifiableMap(LinkedHashMap(evidenceEventSequencesBySlot))
    val isVerified: Boolean get() = status == CompletionStatus.VERIFIED

    init {
        require(this.verifiedSlotIds.size == this.verifiedSlotIds.toSet().size) { "verified slots must be unique" }
        require(this.unresolvedSlotIds.size == this.unresolvedSlotIds.toSet().size) { "unresolved slots must be unique" }
        require(this.verifiedSlotIds.intersect(this.unresolvedSlotIds.toSet()).isEmpty()) {
            "a slot cannot be both verified and unresolved"
        }
        require(this.evidenceInvocationIdsBySlot.keys == this.verifiedSlotIds.toSet()) {
            "every verified slot must reference exactly one tool invocation"
        }
        require(this.evidenceEventSequencesBySlot.keys == this.verifiedSlotIds.toSet()) {
            "every verified slot must reference exactly one tool event sequence"
        }
        require(this.evidenceEventSequencesBySlot.values.all { it > 0L }) {
            "tool event sequences must be positive"
        }
        require(this.evidenceInvocationIdsBySlot.values.all { IDENTIFIER.matches(it) }) {
            "tool invocation references must be bounded opaque identifiers"
        }
    }

    private companion object {
        val IDENTIFIER = Regex("^[A-Za-z0-9_.:-]{1,128}$")
    }
}

/**
 * Tracks typed tool receipts and local verification outcomes for one immutable contract.
 * No model free-text field is accepted as evidence. A successful tool receipt alone is
 * insufficient: a required slot also needs an explicit deterministic verification result.
 */
class ProgressTracker internal constructor(private val contract: GoalContract) {
    private val lock = Any()
    private val statuses = contract.evidenceSlots.associate { it.slotId to EvidenceStatus.PENDING }.toMutableMap()
    private val invocationIds = mutableMapOf<String, String>()
    private val eventSequences = mutableMapOf<String, Long>()

    /**
     * Records a typed receipt and verifier outcome supplied by the trusted runtime adapter.
     * This method does not authenticate its caller or receipt origin; model-facing code must
     * never be given this interface or be allowed to supply these enums directly.
     * A new observation replaces that slot's prior observation, so an unknown latest result
     * cannot inherit an earlier success. Scope mismatches and undeclared slots are rejected.
     */
    internal fun record(
        slotId: String,
        runId: String,
        planVersion: String,
        receipt: HarnessToolOutcome,
        verification: EvidenceVerification?,
        invocationId: String,
        eventSequence: Long,
    ): EvidenceStatus = synchronized(lock) {
        require(runId == contract.runId) { "runId does not match goal contract" }
        require(planVersion == contract.planVersion) { "planVersion does not match goal contract" }
        require(statuses.containsKey(slotId)) { "evidence slot is not declared by the goal contract" }
        require(IDENTIFIER.matches(invocationId)) { "invocationId must be a bounded opaque identifier" }
        require(eventSequence > 0L) { "eventSequence must be positive" }
        require(eventSequence > (eventSequences[slotId] ?: 0L)) {
            "stale or duplicate tool event cannot replace newer slot evidence"
        }
        statusFor(receipt, verification).also {
            statuses[slotId] = it
            invocationIds[slotId] = invocationId
            eventSequences[slotId] = eventSequence
        }
    }

    /** Produces a conservative snapshot; required slots gate VERIFIED. */
    fun certificate(): CompletionCertificate = synchronized(lock) {
        val requiredSlots = contract.evidenceSlots.filter(EvidenceSlot::required)
        val verifiedIds = contract.evidenceSlots
            .filter { statuses[it.slotId] == EvidenceStatus.VERIFIED }
            .map(EvidenceSlot::slotId)
        val unresolvedIds = requiredSlots
            .filter { statuses[it.slotId] != EvidenceStatus.VERIFIED }
            .map(EvidenceSlot::slotId)
        val requiredStatuses = requiredSlots.map { statuses.getValue(it.slotId) }
        val completionStatus = when {
            requiredStatuses.isEmpty() && contract.directGoal -> CompletionStatus.VERIFIED
            requiredStatuses.all { it == EvidenceStatus.VERIFIED } -> CompletionStatus.VERIFIED
            requiredStatuses.any { it == EvidenceStatus.VERIFIED } -> CompletionStatus.PARTIAL
            requiredStatuses.any { it == EvidenceStatus.NEEDS_USER } -> CompletionStatus.NEEDS_USER
            requiredStatuses.any { it == EvidenceStatus.FAILED } -> CompletionStatus.FAILED
            else -> CompletionStatus.UNKNOWN
        }

        CompletionCertificate(
            goalId = contract.goalId,
            runId = contract.runId,
            planVersion = contract.planVersion,
            status = completionStatus,
            verifiedSlotIds = verifiedIds,
            unresolvedSlotIds = unresolvedIds,
            evidenceInvocationIdsBySlot = verifiedIds.associateWith { slotId ->
                requireNotNull(invocationIds[slotId]) { "verified evidence is missing its invocation reference" }
            },
            evidenceEventSequencesBySlot = verifiedIds.associateWith { slotId ->
                requireNotNull(eventSequences[slotId]) { "verified evidence is missing its event sequence" }
            },
        )
    }

    private fun statusFor(
        receipt: HarnessToolOutcome,
        verification: EvidenceVerification?,
    ): EvidenceStatus = when (receipt) {
        HarnessToolOutcome.FAILED,
        HarnessToolOutcome.DECLINED -> EvidenceStatus.FAILED

        HarnessToolOutcome.UNKNOWN -> EvidenceStatus.UNKNOWN

        HarnessToolOutcome.NOT_RUN -> when (verification) {
            EvidenceVerification.NEEDS_USER -> EvidenceStatus.NEEDS_USER
            else -> EvidenceStatus.NOT_RUN
        }

        HarnessToolOutcome.REPORTED_OK -> when (verification) {
            EvidenceVerification.VERIFIED -> EvidenceStatus.VERIFIED
            EvidenceVerification.NEEDS_USER -> EvidenceStatus.NEEDS_USER
            EvidenceVerification.NOT_RUN -> EvidenceStatus.NOT_RUN
            EvidenceVerification.UNKNOWN, null -> EvidenceStatus.UNKNOWN
        }
    }

    companion object {
        private val IDENTIFIER = Regex("^[A-Za-z0-9_.:-]{1,128}$")
    }
}

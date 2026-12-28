package com.example.myapplication.agent.frontier.plan

import java.util.Collections
import java.util.TreeSet



/** Terminal or in-flight evidence copied from one immutable plan snapshot. */
enum class PlanNodeRecoveryState {
    COMPLETED,
    FAILED,
    UNKNOWN,
    RUNNING,
}

/**
 * Evidence used while creating a new plan version. The evidence is deliberately scoped to
 * the source plan and carries a structural fingerprint so a replan cannot silently reuse an
 * old result for a changed node.
 */
data class PlanNodeEvidence(
    val sourcePlanVersion: PlanVersion,
    val nodeId: String,
    val state: PlanNodeRecoveryState,
    val fingerprint: String,
)

sealed interface PlanRecoveryError {
    data object VersionDidNotAdvance : PlanRecoveryError
    data class MissingEvidence(val nodeIds: Set<String>) : PlanRecoveryError
    data class UnknownEvidenceNodes(val nodeIds: Set<String>) : PlanRecoveryError
    data class StaleEvidence(val nodeIds: Set<String>) : PlanRecoveryError
    data class ConflictingEvidence(val nodeIds: Set<String>) : PlanRecoveryError
    data class ChangedNodes(val nodeIds: Set<String>) : PlanRecoveryError
    data class UnsafeCarryover(val error: PlanScheduleError) : PlanRecoveryError
}

sealed interface PlanRecoveryResult {
    /** A new version may continue with only the carried terminal evidence. */
    data class Ready(
        val planVersion: PlanVersion,
        val completedNodeIds: Set<String>,
        val failedNodeIds: Set<String>,
    ) : PlanRecoveryResult

    /** The caller must reconcile these nodes before scheduling any new work. */
    data class NeedsReconciliation(
        val planVersion: PlanVersion,
        val completedNodeIds: Set<String>,
        val failedNodeIds: Set<String>,
        val nodeIds: Set<String>,
    ) : PlanRecoveryResult

    data class Rejected(val error: PlanRecoveryError) : PlanRecoveryResult
}

/**
 * Pure, isolated guard for local DAG recovery. It does not execute tools or touch Runtime.
 * A replan must advance the plan version, carry evidence from the old version, and preserve
 * only nodes whose structural identity is unchanged. UNKNOWN/RUNNING evidence is never
 * converted into a completed result and blocks scheduling until reconciliation.
 */
object PlanRecoveryGuard {
    fun replan(
        previousPlan: VersionedPlan,
        previousProgress: PlanProgress,
        nextPlan: VersionedPlan,
        evidence: Collection<PlanNodeEvidence>,
    ): PlanRecoveryResult {
        if (nextPlan.version.value <= previousPlan.version.value) {
            return PlanRecoveryResult.Rejected(PlanRecoveryError.VersionDidNotAdvance)
        }
        if (previousProgress.planVersion != previousPlan.version) {
            return PlanRecoveryResult.Rejected(PlanRecoveryError.StaleEvidence(previousProgress.completed + previousProgress.failed + previousProgress.running))
        }

        val previousSettled = previousProgress.completed + previousProgress.failed + previousProgress.running
        val evidenceById = evidence.groupBy(PlanNodeEvidence::nodeId)
        val duplicateEvidence = evidenceById.filterValues { it.size != 1 }.keys
        if (duplicateEvidence.isNotEmpty()) {
            return PlanRecoveryResult.Rejected(PlanRecoveryError.ConflictingEvidence(immutableSet(duplicateEvidence)))
        }

        val previousIds = previousPlan.nodes.mapTo(HashSet(), PlanNode::id)
        val unknownEvidence = evidenceById.keys.filterNot(previousIds::contains).toSortedSet()
        if (unknownEvidence.isNotEmpty()) {
            return PlanRecoveryResult.Rejected(PlanRecoveryError.UnknownEvidenceNodes(immutableSet(unknownEvidence)))
        }

        val missing = previousSettled.filterNot(evidenceById::contains).toSortedSet()
        if (missing.isNotEmpty()) {
            return PlanRecoveryResult.Rejected(PlanRecoveryError.MissingEvidence(immutableSet(missing)))
        }

        val stale = evidence.filter { it.sourcePlanVersion != previousPlan.version }.mapTo(TreeSet()) { it.nodeId }
        if (stale.isNotEmpty()) {
            return PlanRecoveryResult.Rejected(PlanRecoveryError.StaleEvidence(immutableSet(stale)))
        }

        val changed = evidence.filter { item ->
            val oldNode = previousPlan.nodeForRecovery(item.nodeId)
            val newNode = nextPlan.nodeForRecovery(item.nodeId)
            newNode != null && (oldNode == null || item.fingerprint != fingerprint(oldNode) || item.fingerprint != fingerprint(newNode))
        }.mapTo(TreeSet()) { it.nodeId }
        if (changed.isNotEmpty()) {
            return PlanRecoveryResult.Rejected(PlanRecoveryError.ChangedNodes(immutableSet(changed)))
        }

        val completed = TreeSet<String>()
        val failed = TreeSet<String>()
        val needsReconciliation = TreeSet<String>()
        evidence.forEach { item ->
            val nodeStillExists = nextPlan.nodeForRecovery(item.nodeId) != null
            if (!nodeStillExists) {
                // A removed node with an unresolved external effect still needs an explicit
                // reconciliation. Dropping it from the new plan must never turn UNKNOWN into
                // an apparently safe replan.
                if (item.state == PlanNodeRecoveryState.UNKNOWN || item.state == PlanNodeRecoveryState.RUNNING) {
                    needsReconciliation += item.nodeId
                }
                return@forEach
            }
            when (item.state) {
                PlanNodeRecoveryState.COMPLETED -> {
                    if (item.nodeId !in previousProgress.completed) {
                        return PlanRecoveryResult.Rejected(PlanRecoveryError.ConflictingEvidence(setOf(item.nodeId)))
                    }
                    completed += item.nodeId
                }
                PlanNodeRecoveryState.FAILED -> {
                    if (item.nodeId !in previousProgress.failed) {
                        return PlanRecoveryResult.Rejected(PlanRecoveryError.ConflictingEvidence(setOf(item.nodeId)))
                    }
                    failed += item.nodeId
                }
                PlanNodeRecoveryState.UNKNOWN,
                PlanNodeRecoveryState.RUNNING,
                -> needsReconciliation += item.nodeId
            }
        }

        val carryover = PlanProgress(nextPlan.version, completed = completed, failed = failed)
        val validation = DeterministicPlanScheduler(maxParallelism = maxOf(1, nextPlan.nodes.size)).next(nextPlan, carryover)
        if (validation is PlanScheduleResult.Rejected) {
            return PlanRecoveryResult.Rejected(PlanRecoveryError.UnsafeCarryover(validation.error))
        }
        return if (needsReconciliation.isEmpty()) {
            PlanRecoveryResult.Ready(nextPlan.version, immutableSet(completed), immutableSet(failed))
        } else {
            PlanRecoveryResult.NeedsReconciliation(
                nextPlan.version,
                immutableSet(completed),
                immutableSet(failed),
                immutableSet(needsReconciliation),
            )
        }
    }

    /** Stable structural identity; it contains no model text or tool arguments. */
    fun fingerprint(plan: VersionedPlan, nodeId: String): String =
        fingerprint(plan.nodeForRecovery(nodeId) ?: error("unknown plan node: $nodeId"))

    private fun fingerprint(node: PlanNode): String = buildString {
        append(node.id)
        append('|')
        append(node.access.name)
        append('|')
        append(node.permissionScope)
        append('|')
        node.dependsOn.toList().sorted().joinTo(this, ",")
    }
}

private fun VersionedPlan.nodeForRecovery(id: String): PlanNode? =
    nodes.firstOrNull { it.id == id }

private fun <T> immutableSet(values: Collection<T>): Set<T> =
    Collections.unmodifiableSet(LinkedHashSet(values))

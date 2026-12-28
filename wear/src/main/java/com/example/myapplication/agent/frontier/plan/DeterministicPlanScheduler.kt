package com.example.myapplication.agent.frontier.plan

import java.util.Collections

class PlanProgress(
    val planVersion: PlanVersion,
    completed: Set<String> = emptySet(),
    failed: Set<String> = emptySet(),
    running: Set<String> = emptySet(),
) {
    val completed: Set<String> = immutableSet(completed)
    val failed: Set<String> = immutableSet(failed)
    val running: Set<String> = immutableSet(running)
}

sealed interface PlanScheduleError {
    data object VersionMismatch : PlanScheduleError
    data class UnknownNodeIds(val nodeIds: Set<String>) : PlanScheduleError
    data class ConflictingNodeState(val nodeIds: Set<String>) : PlanScheduleError
    data class DependencyNotCompleted(val nodeId: String, val dependencyIds: Set<String>) : PlanScheduleError
    data class UnsafeRunningSet(val nodeIds: Set<String>) : PlanScheduleError
    data class RunningExceedsLimit(val count: Int, val limit: Int) : PlanScheduleError
}

sealed interface PlanScheduleResult {
    data class Scheduled(
        val planVersion: PlanVersion,
        val nodeIds: List<String>,
        val blockedNodeIds: Set<String>,
    ) : PlanScheduleResult

    data class Idle(
        val planVersion: PlanVersion,
        val blockedNodeIds: Set<String>,
    ) : PlanScheduleResult

    data class Rejected(val error: PlanScheduleError) : PlanScheduleResult
}

/**
 * Deterministically emits one bounded batch at a time. Only read-only nodes in the same
 * permission scope can share a batch; every side-effecting node runs alone.
 */
class DeterministicPlanScheduler(private val maxParallelism: Int) {
    init {
        require(maxParallelism > 0) { "maxParallelism must be positive" }
    }

    fun next(plan: VersionedPlan, progress: PlanProgress): PlanScheduleResult {
        if (plan.version != progress.planVersion) {
            return PlanScheduleResult.Rejected(PlanScheduleError.VersionMismatch)
        }

        val allStates = listOf(progress.completed, progress.failed, progress.running)
        val knownIds = plan.nodes.mapTo(HashSet(), PlanNode::id)
        val unknownIds = allStates.flatMap { it }.filterNot(knownIds::contains).toSortedSet()
        if (unknownIds.isNotEmpty()) {
            return PlanScheduleResult.Rejected(
                PlanScheduleError.UnknownNodeIds(immutableSet(unknownIds)),
            )
        }

        val duplicateStates = progress.completed.intersect(progress.failed) +
            progress.completed.intersect(progress.running) +
            progress.failed.intersect(progress.running)
        if (duplicateStates.isNotEmpty()) {
            return PlanScheduleResult.Rejected(
                PlanScheduleError.ConflictingNodeState(immutableSet(duplicateStates.sorted())),
            )
        }

        val settledIds = progress.completed + progress.failed + progress.running
        val invalidDependencyState = plan.topologicalOrder.asSequence()
            .filter(settledIds::contains)
            .mapNotNull(plan::node)
            .mapNotNull { node ->
                val incompleteDependencies = node.dependsOn
                    .filterNot(progress.completed::contains)
                    .toSortedSet()
                if (incompleteDependencies.isEmpty()) null else node.id to incompleteDependencies
            }
            .firstOrNull()
        if (invalidDependencyState != null) {
            return PlanScheduleResult.Rejected(
                PlanScheduleError.DependencyNotCompleted(
                    nodeId = invalidDependencyState.first,
                    dependencyIds = immutableSet(invalidDependencyState.second),
                ),
            )
        }
        if (progress.running.size > maxParallelism) {
            return PlanScheduleResult.Rejected(
                PlanScheduleError.RunningExceedsLimit(progress.running.size, maxParallelism),
            )
        }

        val runningNodes = progress.running.mapNotNull(plan::node).sortedBy(PlanNode::id)
        if (!isCompatibleRunningSet(runningNodes)) {
            return PlanScheduleResult.Rejected(
                PlanScheduleError.UnsafeRunningSet(immutableSet(runningNodes.map(PlanNode::id))),
            )
        }

        val blocked = blockedByFailure(plan, progress.failed)
        val alreadySettled = progress.completed + progress.failed + progress.running
        val ready = plan.topologicalOrder.asSequence()
            .filterNot(alreadySettled::contains)
            .filterNot(blocked::contains)
            .mapNotNull(plan::node)
            .filter { node -> node.dependsOn.all(progress.completed::contains) }
            .toList()

        val availableSlots = maxParallelism - runningNodes.size
        val candidates = if (runningNodes.isNotEmpty()) {
            val running = runningNodes.first()
            if (running.access == PlanAccess.SIDE_EFFECTING || availableSlots == 0) {
                emptyList()
            } else {
                ready.filter {
                    it.access == PlanAccess.READ_ONLY &&
                        it.permissionScope == running.permissionScope
                }.take(availableSlots)
            }
        } else {
            val first = ready.firstOrNull()
            when {
                first == null -> emptyList()
                first.access == PlanAccess.SIDE_EFFECTING -> listOf(first)
                else -> ready.asSequence()
                    .filter {
                        it.access == PlanAccess.READ_ONLY &&
                            it.permissionScope == first.permissionScope
                    }
                    .take(maxParallelism)
                    .toList()
            }
        }

        val blockedIds = immutableSet(blocked.sorted())
        return if (candidates.isEmpty()) {
            PlanScheduleResult.Idle(plan.version, blockedIds)
        } else {
            PlanScheduleResult.Scheduled(
                planVersion = plan.version,
                nodeIds = immutableList(candidates.map(PlanNode::id)),
                blockedNodeIds = blockedIds,
            )
        }
    }

    private fun isCompatibleRunningSet(nodes: List<PlanNode>): Boolean {
        if (nodes.size <= 1) return true
        val first = nodes.first()
        return first.access == PlanAccess.READ_ONLY &&
            nodes.all {
                it.access == PlanAccess.READ_ONLY && it.permissionScope == first.permissionScope
            }
    }

    private fun blockedByFailure(plan: VersionedPlan, failed: Set<String>): Set<String> {
        val blocked = LinkedHashSet<String>()
        plan.topologicalOrder.forEach { id ->
            val node = plan.node(id) ?: return@forEach
            if (id !in failed && node.dependsOn.any { it in failed || it in blocked }) {
                blocked += id
            }
        }
        return blocked
    }
}

private fun <T> immutableList(values: Collection<T>): List<T> =
    Collections.unmodifiableList(ArrayList(values))

private fun <T> immutableSet(values: Collection<T>): Set<T> =
    Collections.unmodifiableSet(LinkedHashSet(values))

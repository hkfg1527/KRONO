package com.example.myapplication.agent.frontier.plan

import java.util.Collections

/** A monotonically assigned identity for an immutable plan snapshot. */
data class PlanVersion(val value: Long) {
    init {
        require(value >= 0) { "Plan version must not be negative" }
    }
}

enum class PlanAccess {
    READ_ONLY,
    SIDE_EFFECTING,
}

/** Declarative node input. It intentionally contains no executable code or tool reference. */
data class PlanNodeSpec(
    val id: String,
    val dependsOn: Set<String> = emptySet(),
    val access: PlanAccess = PlanAccess.READ_ONLY,
    val permissionScope: String = "default.read",
)

class PlanNode internal constructor(
    val id: String,
    dependsOn: Set<String>,
    val access: PlanAccess,
    val permissionScope: String,
) {
    val dependsOn: Set<String> = immutableSet(dependsOn)
}

sealed interface PlanIssue {
    data class DuplicateNode(val id: String) : PlanIssue
    data class InvalidNodeId(val index: Int) : PlanIssue
    data class InvalidPermissionScope(val nodeId: String) : PlanIssue
    data class MissingDependency(val nodeId: String, val dependencyId: String) : PlanIssue
    data class Cycle(val remainingNodeIds: Set<String>) : PlanIssue
}

sealed interface PlanBuildResult {
    data class Valid(val plan: VersionedPlan) : PlanBuildResult
    data class Invalid(val issues: List<PlanIssue>) : PlanBuildResult
}

/** Validated plan data and its stable topological order, pinned to [version]. */
class VersionedPlan private constructor(
    val version: PlanVersion,
    nodes: List<PlanNode>,
    topologicalOrder: List<String>,
) {
    val nodes: List<PlanNode> = immutableList(nodes)
    val topologicalOrder: List<String> = immutableList(topologicalOrder)
    private val nodesById: Map<String, PlanNode> =
        Collections.unmodifiableMap(this.nodes.associateBy(PlanNode::id))

    internal fun node(id: String): PlanNode? = nodesById[id]

    companion object {
        /** Builds a plan only when IDs and dependencies form a complete acyclic graph. */
        fun build(version: PlanVersion, specs: List<PlanNodeSpec>): PlanBuildResult {
            val duplicateIssues = specs.groupingBy(PlanNodeSpec::id)
                .eachCount()
                .filterValues { it > 1 }
                .keys
                .sorted()
                .map(PlanIssue::DuplicateNode)
            val malformedIssues = specs.mapIndexedNotNull { index, spec ->
                when {
                    !SAFE_IDENTIFIER.matches(spec.id) -> PlanIssue.InvalidNodeId(index)
                    !SAFE_IDENTIFIER.matches(spec.permissionScope) -> PlanIssue.InvalidPermissionScope(spec.id)
                    else -> null
                }
            }
            if (duplicateIssues.isNotEmpty() || malformedIssues.isNotEmpty()) {
                return PlanBuildResult.Invalid(immutableList(duplicateIssues + malformedIssues))
            }

            val ids = specs.mapTo(HashSet(), PlanNodeSpec::id)
            val missingIssues = specs.flatMap { spec ->
                spec.dependsOn.asSequence()
                    .filterNot(ids::contains)
                    .sorted()
                    .map { dependency -> PlanIssue.MissingDependency(spec.id, dependency) }
                    .toList()
            }.sortedWith(compareBy(PlanIssue.MissingDependency::nodeId, PlanIssue.MissingDependency::dependencyId))
            if (missingIssues.isNotEmpty()) {
                return PlanBuildResult.Invalid(immutableList(missingIssues))
            }

            val indegree = specs.associate { it.id to it.dependsOn.size }.toMutableMap()
            val dependents = specs.associate { it.id to mutableListOf<String>() }
            specs.forEach { spec ->
                spec.dependsOn.forEach { dependency -> dependents.getValue(dependency).add(spec.id) }
            }
            val ready = java.util.PriorityQueue<String>()
            indegree.filterValues { it == 0 }.keys.forEach(ready::add)
            val order = ArrayList<String>(specs.size)
            while (ready.isNotEmpty()) {
                val current = ready.remove()
                order += current
                dependents.getValue(current).sorted().forEach { dependent ->
                    val remaining = indegree.getValue(dependent) - 1
                    indegree[dependent] = remaining
                    if (remaining == 0) ready.add(dependent)
                }
            }
            if (order.size != specs.size) {
                val cycleNodes = specs.asSequence()
                    .map(PlanNodeSpec::id)
                    .filter { indegree.getValue(it) > 0 }
                    .toSortedSet()
                return PlanBuildResult.Invalid(
                    listOf(PlanIssue.Cycle(immutableSet(cycleNodes))),
                )
            }

            val nodes = specs.sortedBy(PlanNodeSpec::id).map { spec ->
                PlanNode(
                    id = spec.id,
                    dependsOn = immutableSet(spec.dependsOn),
                    access = spec.access,
                    permissionScope = spec.permissionScope,
                )
            }
            return PlanBuildResult.Valid(VersionedPlan(version, nodes, order))
        }
    }

}

private val SAFE_IDENTIFIER = Regex("^[A-Za-z0-9_.:-]{1,128}$")

private fun <T> immutableList(values: Collection<T>): List<T> =
    Collections.unmodifiableList(ArrayList(values))

private fun <T> immutableSet(values: Collection<T>): Set<T> =
    Collections.unmodifiableSet(LinkedHashSet(values))

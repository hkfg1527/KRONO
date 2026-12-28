package com.example.myapplication.agent.frontier.plan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlanDagSchedulerTest {
    @Test
    fun rejectsDuplicateMissingAndCyclicNodeGraphs() {
        val duplicate = VersionedPlan.build(
            PlanVersion(1),
            listOf(node("same"), node("same")),
        )
        assertTrue(duplicate is PlanBuildResult.Invalid)
        assertTrue((duplicate as PlanBuildResult.Invalid).issues.any { it is PlanIssue.DuplicateNode })

        val missing = VersionedPlan.build(
            PlanVersion(1),
            listOf(node("child", dependsOn = setOf("absent"))),
        )
        assertTrue(missing is PlanBuildResult.Invalid)
        assertTrue((missing as PlanBuildResult.Invalid).issues.any { it is PlanIssue.MissingDependency })

        val cyclic = VersionedPlan.build(
            PlanVersion(1),
            listOf(node("a", dependsOn = setOf("b")), node("b", dependsOn = setOf("a"))),
        )
        assertTrue(cyclic is PlanBuildResult.Invalid)
        assertTrue((cyclic as PlanBuildResult.Invalid).issues.any { it is PlanIssue.Cycle })
    }

    @Test
    fun rejectsUnboundedOrControlCharacterNodeAndPermissionIdentifiers() {
        val invalidNode = VersionedPlan.build(PlanVersion(1), listOf(node("node with space")))
        val invalidScope = VersionedPlan.build(PlanVersion(1), listOf(node("safe", scope = "scope\nunsafe")))
        val oversized = VersionedPlan.build(PlanVersion(1), listOf(node("x".repeat(129))))

        assertTrue(invalidNode is PlanBuildResult.Invalid)
        assertTrue((invalidNode as PlanBuildResult.Invalid).issues.any { it is PlanIssue.InvalidNodeId })
        assertTrue(invalidScope is PlanBuildResult.Invalid)
        assertTrue((invalidScope as PlanBuildResult.Invalid).issues.any { it is PlanIssue.InvalidPermissionScope })
        assertTrue(oversized is PlanBuildResult.Invalid)
    }

    @Test
    fun topologicalOrderIsStableIndependentOfInputOrder() {
        val result = VersionedPlan.build(
            PlanVersion(4),
            listOf(
                node("z"),
                node("b", dependsOn = setOf("root")),
                node("a", dependsOn = setOf("root")),
                node("root"),
            ),
        )

        assertTrue(result is PlanBuildResult.Valid)
        assertEquals(listOf("root", "a", "b", "z"), (result as PlanBuildResult.Valid).plan.topologicalOrder)
    }

    @Test
    fun schedulesOnlyBoundedSameScopeReadOnlyNodesTogether() {
        val plan = validPlan(
            node("a", scope = "calendar.read"),
            node("b", scope = "calendar.read"),
            node("c", scope = "calendar.read"),
        )
        val scheduler = DeterministicPlanScheduler(maxParallelism = 2)

        val first = scheduler.next(plan, progress(plan))
        assertEquals(listOf("a", "b"), (first as PlanScheduleResult.Scheduled).nodeIds)
        assertEquals(emptyList<String>(), scheduled(scheduler.next(plan, progress(plan, running = setOf("a", "b")))))

        val second = scheduler.next(plan, progress(plan, completed = setOf("a", "b")))
        assertEquals(listOf("c"), (second as PlanScheduleResult.Scheduled).nodeIds)
    }

    @Test
    fun authorizationScopesAreSerialized() {
        val plan = validPlan(
            node("a", scope = "calendar.read"),
            node("b", scope = "contacts.read"),
        )
        val scheduler = DeterministicPlanScheduler(maxParallelism = 4)

        assertEquals(listOf("a"), scheduled(scheduler.next(plan, progress(plan))))
        assertEquals(emptyList<String>(), scheduled(scheduler.next(plan, progress(plan, running = setOf("a")))))
        assertEquals(listOf("b"), scheduled(scheduler.next(plan, progress(plan, completed = setOf("a")))))
    }

    @Test
    fun sideEffectingNodesAreSerializedFromAllOtherWork() {
        val plan = validPlan(
            node("a-write", access = PlanAccess.SIDE_EFFECTING),
            node("b-read"),
        )
        val scheduler = DeterministicPlanScheduler(maxParallelism = 4)

        assertEquals(listOf("a-write"), scheduled(scheduler.next(plan, progress(plan))))
        assertEquals(emptyList<String>(), scheduled(scheduler.next(plan, progress(plan, running = setOf("a-write")))))
    }

    @Test
    fun failureBlocksDependentsButLeavesUnrelatedWorkSchedulable() {
        val plan = validPlan(
            node("failed"),
            node("dependent", dependsOn = setOf("failed")),
            node("independent-a"),
            node("independent-b"),
        )
        val scheduler = DeterministicPlanScheduler(maxParallelism = 2)

        val next = scheduler.next(plan, progress(plan, failed = setOf("failed")))
        assertEquals(listOf("independent-a", "independent-b"), (next as PlanScheduleResult.Scheduled).nodeIds)
        assertEquals(setOf("dependent"), next.blockedNodeIds)
    }

    @Test
    fun rejectsProgressFromAnotherPinnedPlanVersion() {
        val plan = validPlanAt(9, node("task"))
        val staleProgress = PlanProgress(planVersion = PlanVersion(8))

        val result = DeterministicPlanScheduler(maxParallelism = 1).next(plan, staleProgress)

        assertTrue(result is PlanScheduleResult.Rejected)
        assertEquals(PlanScheduleError.VersionMismatch, (result as PlanScheduleResult.Rejected).error)
    }

    @Test
    fun rejectsSettledNodesWhoseDependenciesAreNotCompleted() {
        val plan = validPlan(
            node("parent"),
            node("child", dependsOn = setOf("parent")),
        )
        val scheduler = DeterministicPlanScheduler(maxParallelism = 2)

        val runningChild = scheduler.next(
            plan,
            progress(plan, running = setOf("child")),
        )
        val completedChildAfterFailedParent = scheduler.next(
            plan,
            progress(plan, completed = setOf("child"), failed = setOf("parent")),
        )

        assertEquals(
            PlanScheduleError.DependencyNotCompleted("child", setOf("parent")),
            (runningChild as PlanScheduleResult.Rejected).error,
        )
        assertEquals(
            PlanScheduleError.DependencyNotCompleted("child", setOf("parent")),
            (completedChildAfterFailedParent as PlanScheduleResult.Rejected).error,
        )
    }

    private fun node(
        id: String,
        dependsOn: Set<String> = emptySet(),
        access: PlanAccess = PlanAccess.READ_ONLY,
        scope: String = "default.read",
    ) = PlanNodeSpec(id, dependsOn, access, scope)

    private fun validPlan(vararg nodes: PlanNodeSpec): VersionedPlan = validPlanAt(1, *nodes)

    private fun validPlanAt(version: Long, vararg nodes: PlanNodeSpec): VersionedPlan {
        val result = VersionedPlan.build(PlanVersion(version), nodes.toList())
        assertTrue(result is PlanBuildResult.Valid)
        return (result as PlanBuildResult.Valid).plan
    }

    private fun progress(
        plan: VersionedPlan,
        completed: Set<String> = emptySet(),
        failed: Set<String> = emptySet(),
        running: Set<String> = emptySet(),
    ) = PlanProgress(plan.version, completed, failed, running)

    private fun scheduled(result: PlanScheduleResult): List<String> =
        (result as? PlanScheduleResult.Scheduled)?.nodeIds ?: emptyList()
}

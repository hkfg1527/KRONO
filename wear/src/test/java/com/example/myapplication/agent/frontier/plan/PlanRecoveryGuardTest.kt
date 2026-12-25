package com.example.myapplication.agent.frontier.plan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlanRecoveryGuardTest {
    @Test
    fun carriesOnlyMatchingTerminalEvidenceIntoNewPlanVersion() {
        val previous = validPlanAt(1, node("read"), node("write", access = PlanAccess.SIDE_EFFECTING))
        val progress = PlanProgress(previous.version, completed = setOf("read"), failed = setOf("write"))
        val next = validPlanAt(2, node("read"), node("write", access = PlanAccess.SIDE_EFFECTING), node("follow", dependsOn = setOf("read")))

        val result = PlanRecoveryGuard.replan(
            previous,
            progress,
            next,
            listOf(
                evidence(previous, "read", PlanNodeRecoveryState.COMPLETED),
                evidence(previous, "write", PlanNodeRecoveryState.FAILED),
            ),
        )

        assertEquals(
            PlanRecoveryResult.Ready(next.version, setOf("read"), setOf("write")),
            result,
        )
    }

    @Test
    fun unknownEvidenceStopsRecoveryAndNeverBecomesCompleted() {
        val previous = validPlanAt(1, node("write", access = PlanAccess.SIDE_EFFECTING))
        val next = validPlanAt(2, node("write", access = PlanAccess.SIDE_EFFECTING), node("follow", dependsOn = setOf("write")))

        val result = PlanRecoveryGuard.replan(
            previous,
            PlanProgress(previous.version, running = setOf("write")),
            next,
            listOf(evidence(previous, "write", PlanNodeRecoveryState.UNKNOWN)),
        )

        assertEquals(
            PlanRecoveryResult.NeedsReconciliation(next.version, emptySet(), emptySet(), setOf("write")),
            result,
        )
    }

    @Test
    fun unknownNodeRemovedByReplanStillRequiresReconciliation() {
        val previous = validPlanAt(1, node("write", access = PlanAccess.SIDE_EFFECTING))
        val next = validPlanAt(2, node("replacement"))

        val result = PlanRecoveryGuard.replan(
            previous,
            PlanProgress(previous.version, running = setOf("write")),
            next,
            listOf(evidence(previous, "write", PlanNodeRecoveryState.UNKNOWN)),
        )

        assertEquals(
            PlanRecoveryResult.NeedsReconciliation(next.version, emptySet(), emptySet(), setOf("write")),
            result,
        )
    }

    @Test
    fun changedNodeAndStaleVersionCannotReuseOldResult() {
        val previous = validPlanAt(3, node("write", access = PlanAccess.SIDE_EFFECTING))
        val progress = PlanProgress(previous.version, completed = setOf("write"))
        val changed = validPlanAt(4, node("write", access = PlanAccess.READ_ONLY))
        val changedResult = PlanRecoveryGuard.replan(
            previous,
            progress,
            changed,
            listOf(evidence(previous, "write", PlanNodeRecoveryState.COMPLETED)),
        )
        assertEquals(
            PlanRecoveryResult.Rejected(PlanRecoveryError.ChangedNodes(setOf("write"))),
            changedResult,
        )

        val same = validPlanAt(4, node("write", access = PlanAccess.SIDE_EFFECTING))
        val staleResult = PlanRecoveryGuard.replan(
            previous,
            progress,
            same,
            listOf(
                PlanNodeEvidence(
                    sourcePlanVersion = PlanVersion(2),
                    nodeId = "write",
                    state = PlanNodeRecoveryState.COMPLETED,
                    fingerprint = PlanRecoveryGuard.fingerprint(previous, "write"),
                ),
            ),
        )
        assertTrue(staleResult is PlanRecoveryResult.Rejected)
        assertEquals(
            PlanRecoveryError.StaleEvidence(setOf("write")),
            (staleResult as PlanRecoveryResult.Rejected).error,
        )
    }

    @Test
    fun missingEvidenceAndNonAdvancingVersionFailClosed() {
        val previous = validPlanAt(5, node("read"))
        val progress = PlanProgress(previous.version, completed = setOf("read"))
        val sameVersion = validPlanAt(5, node("read"))
        val sameVersionResult = PlanRecoveryGuard.replan(previous, progress, sameVersion, emptyList())
        assertEquals(PlanRecoveryResult.Rejected(PlanRecoveryError.VersionDidNotAdvance), sameVersionResult)

        val next = validPlanAt(6, node("read"))
        val missing = PlanRecoveryGuard.replan(previous, progress, next, emptyList())
        assertEquals(
            PlanRecoveryResult.Rejected(PlanRecoveryError.MissingEvidence(setOf("read"))),
            missing,
        )
    }

    private fun node(
        id: String,
        dependsOn: Set<String> = emptySet(),
        access: PlanAccess = PlanAccess.READ_ONLY,
        scope: String = "default.read",
    ) = PlanNodeSpec(id, dependsOn, access, scope)

    private fun validPlanAt(version: Long, vararg nodes: PlanNodeSpec): VersionedPlan {
        val result = VersionedPlan.build(PlanVersion(version), nodes.toList())
        assertTrue(result is PlanBuildResult.Valid)
        return (result as PlanBuildResult.Valid).plan
    }

    private fun evidence(
        plan: VersionedPlan,
        nodeId: String,
        state: PlanNodeRecoveryState,
    ) = PlanNodeEvidence(plan.version, nodeId, state, PlanRecoveryGuard.fingerprint(plan, nodeId))
}

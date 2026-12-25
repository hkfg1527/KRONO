package com.example.myapplication.agent.profile

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Regression contract for the RuntimeDependencies unknown-memory floor.
 *
 * A non-positive host sample is normalized to the 32 MiB floor before it reaches
 * [ResourceGovernor], so an unavailable sample serializes work. A real sample
 * below that floor remains a hard block.
 */
class RuntimeUnknownMemoryFallbackTest {
    @Test
    fun unknownMemoryFloorSerializesWithoutChangingTheSelectedProfile() {
        val selected = ExecutionProfile.HIGH
        val policy = ProfilePolicyStore(InMemoryProfileSelectionStore(selected))
        val snapshot = policy.snapshotForRun(
            userLimits = UserRunLimits(modelAttempts = 8, toolAttempts = 8, maxParallelTools = 3),
            resources = DeviceResourceSnapshot(
                availableMemoryBytes = 32L * MIB,
                availableStorageBytes = 64L * MIB,
            ),
        )

        assertEquals(selected, snapshot.profile)
        assertEquals(ProfileAdmissionMode.SERIALIZED, snapshot.admission.mode)
        assertEquals(ProfileAdmissionReason.LOW_MEMORY, snapshot.admission.reason)
        assertEquals(1, snapshot.maxParallelTools)
    }

    @Test
    fun actualMemoryBelowFloorStillBlocks() {
        val policy = ProfilePolicyStore(InMemoryProfileSelectionStore(ExecutionProfile.HIGH))
        val snapshot = policy.snapshotForRun(
            userLimits = UserRunLimits(modelAttempts = 8, toolAttempts = 8, maxParallelTools = 3),
            resources = DeviceResourceSnapshot(
                availableMemoryBytes = 31L * MIB,
                availableStorageBytes = 64L * MIB,
            ),
        )

        assertEquals(ProfileAdmissionMode.BLOCKED, snapshot.admission.mode)
        assertEquals(ProfileAdmissionReason.INSUFFICIENT_MEMORY, snapshot.admission.reason)
        assertEquals(0, snapshot.maxParallelTools)
    }

    private companion object {
        const val MIB = 1024L * 1024L
    }
}

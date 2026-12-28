package com.example.myapplication.agent.profile

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ProfilePolicyStoreTest {
    @Test
    fun sixProfileIdsRoundTripAndManualSelectionPersistsWithoutConfusingHostMode() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("profile-policy-test", 0).also { it.edit().clear().commit() }
        val store = ProfilePolicyStore(SharedPreferencesProfileSelectionStore(prefs))

        assertEquals(ExecutionProfile.BALANCED, store.selectedProfile())
        for (profile in ExecutionProfile.entries) {
            assertTrue(store.selectProfile(profile))
            assertEquals(profile, ProfilePolicyStore(SharedPreferencesProfileSelectionStore(prefs)).selectedProfile())
        }
        assertEquals("FRONTIER", prefs.getString(SharedPreferencesProfileSelectionStore.KEY_PROFILE, null))
        assertFalse("主机部署模式不应成为用户档位", ExecutionProfile.entries.any { it.storageId == "DETACHED" })
    }

    @Test
    fun selectingANewProfileOnlyChangesSnapshotsForFutureRuns() {
        val store = ProfilePolicyStore(InMemoryProfileSelectionStore(ExecutionProfile.BALANCED))
        val resources = DeviceResourceSnapshot(availableMemoryBytes = 512L * MIB, availableStorageBytes = 96L * MIB)
        val oldRun = store.snapshotForRun(UserRunLimits(20, 40, 2), resources)

        store.selectProfile(ExecutionProfile.FRONTIER)
        val newRun = store.snapshotForRun(UserRunLimits(20, 40, 2), resources)

        assertEquals(ExecutionProfile.BALANCED, oldRun.profile)
        assertEquals(ExecutionProfile.FRONTIER, newRun.profile)
        assertNotSame(oldRun, newRun)
        assertEquals("stable-v0", oldRun.strategyVersion)
    }

    @Test
    fun frontierMechanismsAreOffByDefaultAndResourceLimitsNeverRaiseUserBudgets() {
        val store = ProfilePolicyStore(InMemoryProfileSelectionStore(ExecutionProfile.FRONTIER))
        val snapshot = store.snapshotForRun(
            userLimits = UserRunLimits(modelAttempts = 500, toolAttempts = 500, maxParallelTools = 8),
            resources = DeviceResourceSnapshot(availableMemoryBytes = 512L * MIB, availableStorageBytes = 128L * MIB),
        )

        assertSame(ExecutionProfile.FRONTIER, snapshot.profile)
        assertFalse(snapshot.frontierMechanismsEnabled)
        assertEquals(192, snapshot.maxModelAttempts)
        assertEquals(128, snapshot.maxToolAttempts)
        assertEquals(3, snapshot.maxParallelTools)
        assertEquals(2, snapshot.maxCandidateBranches)
        assertEquals(2, snapshot.maxSearchDepth)
    }

    @Test
    fun lowMemorySerializesOrBlocksWithoutSilentlySwitchingTheSelectedProfile() {
        val store = ProfilePolicyStore(InMemoryProfileSelectionStore(ExecutionProfile.FRONTIER))
        val serialize = store.snapshotForRun(
            userLimits = UserRunLimits(80, 80, 3),
            resources = DeviceResourceSnapshot(
                availableMemoryBytes = 80L * MIB,
                availableStorageBytes = 32L * MIB,
            ),
        )
        val block = store.snapshotForRun(
            userLimits = UserRunLimits(80, 80, 3),
            resources = DeviceResourceSnapshot(
                availableMemoryBytes = 24L * MIB,
                availableStorageBytes = 32L * MIB,
            ),
        )

        assertEquals(ExecutionProfile.FRONTIER, serialize.profile)
        assertEquals(1, serialize.maxParallelTools)
        assertEquals(ProfileAdmissionMode.SERIALIZED, serialize.admission.mode)
        assertEquals(ProfileAdmissionReason.LOW_MEMORY, serialize.admission.reason)
        assertEquals(ExecutionProfile.FRONTIER, block.profile)
        assertEquals(ProfileAdmissionMode.BLOCKED, block.admission.mode)
        assertEquals(ProfileAdmissionReason.INSUFFICIENT_MEMORY, block.admission.reason)
    }

    @Test
    fun backgroundFrontierResearchRequiresChargingAndNoForegroundContention() {
        val store = ProfilePolicyStore(InMemoryProfileSelectionStore(ExecutionProfile.FRONTIER))
        val userLimits = UserRunLimits(50, 50, 3)
        val notCharging = store.snapshotForRun(
            userLimits,
            DeviceResourceSnapshot(
                availableMemoryBytes = 256L * MIB,
                availableStorageBytes = 64L * MIB,
                charging = false,
                foregroundTaskActive = false,
            ),
            workKind = ProfileWorkKind.BACKGROUND_RESEARCH,
        )
        val foregroundContended = store.snapshotForRun(
            userLimits,
            DeviceResourceSnapshot(
                availableMemoryBytes = 256L * MIB,
                availableStorageBytes = 64L * MIB,
                charging = true,
                foregroundTaskActive = true,
            ),
            workKind = ProfileWorkKind.BACKGROUND_RESEARCH,
        )

        assertEquals(ProfileAdmissionMode.BLOCKED, notCharging.admission.mode)
        assertEquals(ProfileAdmissionReason.NOT_CHARGING, notCharging.admission.reason)
        assertEquals(ProfileAdmissionMode.PAUSED, foregroundContended.admission.mode)
        assertEquals(ProfileAdmissionReason.FOREGROUND_CONTENTION, foregroundContended.admission.reason)
    }

    @Test
    fun criticalThermalPressurePausesAndLowStorageBlocksWithoutProfileFallback() {
        val store = ProfilePolicyStore(InMemoryProfileSelectionStore(ExecutionProfile.HIGH))
        val userLimits = UserRunLimits(30, 60, 2)
        val thermal = store.snapshotForRun(
            userLimits,
            DeviceResourceSnapshot(
                availableMemoryBytes = 256L * MIB,
                availableStorageBytes = 64L * MIB,
                thermalPressure = ThermalPressure.CRITICAL,
            ),
        )
        val storage = store.snapshotForRun(
            userLimits,
            DeviceResourceSnapshot(
                availableMemoryBytes = 256L * MIB,
                availableStorageBytes = 8L * MIB,
            ),
        )

        assertEquals(ExecutionProfile.HIGH, thermal.profile)
        assertEquals(ProfileAdmissionMode.PAUSED, thermal.admission.mode)
        assertEquals(ProfileAdmissionReason.THERMAL_PROTECTION, thermal.admission.reason)
        assertEquals(0, thermal.maxParallelTools)
        assertEquals(ExecutionProfile.HIGH, storage.profile)
        assertEquals(ProfileAdmissionMode.BLOCKED, storage.admission.mode)
        assertEquals(ProfileAdmissionReason.INSUFFICIENT_STORAGE, storage.admission.reason)
    }

    @Test
    fun unknownFrontierThermalStateUsesSerializedSameProfilePolicy() {
        val snapshot = ProfilePolicyStore(InMemoryProfileSelectionStore(ExecutionProfile.FRONTIER))
            .snapshotForRun(
                UserRunLimits(20, 40, 3),
                DeviceResourceSnapshot(
                    availableMemoryBytes = 512L * MIB,
                    availableStorageBytes = 128L * MIB,
                    thermalPressure = ThermalPressure.UNKNOWN,
                ),
            )

        assertEquals(ExecutionProfile.FRONTIER, snapshot.profile)
        assertEquals(ProfileAdmissionMode.SERIALIZED, snapshot.admission.mode)
        assertEquals(ProfileAdmissionReason.RESOURCE_STATE_UNKNOWN, snapshot.admission.reason)
        assertEquals(1, snapshot.maxParallelTools)
        assertFalse(snapshot.frontierMechanismsEnabled)
    }

    companion object {
        private const val MIB = 1024L * 1024L
    }
}

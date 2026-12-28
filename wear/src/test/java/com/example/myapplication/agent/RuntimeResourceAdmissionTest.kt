package com.example.myapplication.agent

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.profile.ExecutionProfile
import com.example.myapplication.agent.profile.ProfileAdmissionMode
import com.example.myapplication.agent.profile.ProfileAdmissionReason
import com.example.myapplication.agent.profile.ProfileSnapshot
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RuntimeResourceAdmissionTest {
    private class App : ContextWrapper(ApplicationProvider.getApplicationContext<Application>()) {
        override fun getApplicationContext(): Context = this
    }

    @Test
    fun monitorSampleWithLowMemorySerializesThisRunAndPreservesManualProfile() {
        val owner = owner()
        val snapshot = snapshotFromMonitor(owner, monitorSample(memoryBytes = 96L * MIB))

        assertEquals(ExecutionProfile.HIGH, snapshot.profile)
        assertEquals(ProfileAdmissionMode.SERIALIZED, snapshot.admission.mode)
        assertEquals(ProfileAdmissionReason.LOW_MEMORY, snapshot.admission.reason)
        assertEquals(1, snapshot.maxParallelTools)
        assertFalse(snapshot.frontierMechanismsEnabled)
    }

    @Test
    fun monitorSampleBelowMemoryFloorBlocksThisRun() {
        val snapshot = snapshotFromMonitor(owner(), monitorSample(memoryBytes = 16L * MIB))

        assertEquals(ProfileAdmissionMode.BLOCKED, snapshot.admission.mode)
        assertEquals(ProfileAdmissionReason.INSUFFICIENT_MEMORY, snapshot.admission.reason)
        assertEquals(0, snapshot.maxParallelTools)
    }

    @Test
    fun monitorLowMemorySignalBlocksEvenWhenReportedAvailableBytesAreHigh() {
        val snapshot = snapshotFromMonitor(owner(), monitorSample(lowMemory = true))

        assertEquals(ProfileAdmissionMode.BLOCKED, snapshot.admission.mode)
        assertEquals(ProfileAdmissionReason.INSUFFICIENT_MEMORY, snapshot.admission.reason)
        assertEquals(0, snapshot.maxParallelTools)
    }

    @Test
    fun monitorSampleBelowStorageFloorBlocksThisRun() {
        val snapshot = snapshotFromMonitor(owner(), monitorSample(storageBytes = 8L * MIB))

        assertEquals(ProfileAdmissionMode.BLOCKED, snapshot.admission.mode)
        assertEquals(ProfileAdmissionReason.INSUFFICIENT_STORAGE, snapshot.admission.reason)
        assertEquals(0, snapshot.maxParallelTools)
    }

    @Test
    fun unknownMemoryUsesConservativeSerializedAdmission() {
        val sample = monitorSample().getJSONObject("resource_sample").apply {
            put("ram_available_bytes", JSONObject.NULL)
        }
        val snapshot = snapshotFromMonitor(owner(), JSONObject().put("resource_sample", sample))

        assertEquals(ProfileAdmissionMode.SERIALIZED, snapshot.admission.mode)
        assertEquals(ProfileAdmissionReason.LOW_MEMORY, snapshot.admission.reason)
        assertEquals(1, snapshot.maxParallelTools)
    }

    @Test
    fun unknownStorageBlocksInsteadOfAssumingSpaceIsAvailable() {
        val sample = monitorSample().getJSONObject("resource_sample").apply {
            put("storage_free_bytes", JSONObject.NULL)
        }
        val snapshot = snapshotFromMonitor(owner(), JSONObject().put("resource_sample", sample))

        assertEquals(ProfileAdmissionMode.BLOCKED, snapshot.admission.mode)
        assertEquals(ProfileAdmissionReason.INSUFFICIENT_STORAGE, snapshot.admission.reason)
        assertEquals(0, snapshot.maxParallelTools)
    }

    @Test
    fun unknownTemperatureKeepsExperimentalProfileSerialized() {
        val owner = owner(ExecutionProfile.LAB)
        val sample = monitorSample().getJSONObject("resource_sample").apply {
            put("battery_temperature_celsius", JSONObject.NULL)
        }
        val snapshot = owner.profileSnapshotForRun(
            JSONObject().put("resource_sample", sample),
            thermalStatus = null,
        )

        assertEquals(ExecutionProfile.LAB, snapshot.profile)
        assertEquals(ProfileAdmissionMode.SERIALIZED, snapshot.admission.mode)
        assertEquals(ProfileAdmissionReason.RESOURCE_STATE_UNKNOWN, snapshot.admission.reason)
        assertEquals(1, snapshot.maxParallelTools)
    }

    @Test
    fun severePlatformThermalStatusPausesRunEvenWithNormalBatteryReading() {
        val owner = owner(ExecutionProfile.HIGH)
        val snapshot = owner.profileSnapshotForRun(
            monitorSample(),
            thermalStatus = android.os.PowerManager.THERMAL_STATUS_SEVERE,
        )

        assertEquals(ExecutionProfile.HIGH, snapshot.profile)
        assertEquals(ProfileAdmissionMode.PAUSED, snapshot.admission.mode)
        assertEquals(ProfileAdmissionReason.THERMAL_PROTECTION, snapshot.admission.reason)
        assertEquals(0, snapshot.maxParallelTools)
    }

    private fun owner(profile: ExecutionProfile = ExecutionProfile.HIGH): RuntimeDependencies =
        RuntimeDependencies.from(App()).also { owner ->
        owner.profilePolicyStore.selectProfile(profile)
        owner.preferences.parallelToolCalls = true
    }

    /** Uses the runtime adapter seam that accepts the same envelope emitted by WatchTools.monitor. */
    private fun snapshotFromMonitor(owner: RuntimeDependencies, monitorResult: JSONObject): ProfileSnapshot {
        return owner.profileSnapshotForRun(monitorResult)
    }

    private fun monitorSample(
        memoryBytes: Long = 512L * MIB,
        storageBytes: Long = 64L * MIB,
        lowMemory: Boolean = false,
    ): JSONObject = JSONObject().put(
        "resource_sample",
        JSONObject()
            .put("ram_total_bytes", 1024L * MIB)
            .put("ram_available_bytes", memoryBytes)
            .put("low_memory", lowMemory)
            .put("storage_total_bytes", 2L * 1024L * MIB)
            .put("storage_free_bytes", storageBytes)
            .put("is_charging", true)
            .put("battery_temperature_celsius", 30.0),
    )

    private companion object {
        const val MIB = 1024L * 1024L
    }
}

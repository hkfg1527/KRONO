package com.example.myapplication.agent.profile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceGuardPolicyTest {
    @Test
    fun mapAndroidThermalStatusCoversAllPlatformValuesAndUnknowns() {
        assertEquals(ThermalPressure.NORMAL, mapAndroidThermalStatus(0))
        assertEquals(ThermalPressure.NORMAL, mapAndroidThermalStatus(1))
        assertEquals(ThermalPressure.MODERATE, mapAndroidThermalStatus(2))
        assertEquals(ThermalPressure.SEVERE, mapAndroidThermalStatus(3))
        assertEquals(ThermalPressure.CRITICAL, mapAndroidThermalStatus(4))
        assertEquals(ThermalPressure.CRITICAL, mapAndroidThermalStatus(5))
        assertEquals(ThermalPressure.CRITICAL, mapAndroidThermalStatus(6))
        assertEquals(ThermalPressure.UNKNOWN, mapAndroidThermalStatus(null))
        assertEquals(ThermalPressure.UNKNOWN, mapAndroidThermalStatus(99))
        assertEquals(ThermalPressure.UNKNOWN, mapAndroidThermalStatus(-1))
    }

    @Test
    fun evaluateHighPowerGuardAppliesWearStateAndManualConfirmMatrix() {
        val offBodyUnconfirmed = evaluateHighPowerGuard(
            DeviceGuardState(BodyWearState.OFF_BODY, ThermalPressure.NORMAL, 1000L),
            manualOffBodyConfirmed = false,
        )
        assertTrue(offBodyUnconfirmed.allowed)
        assertEquals(HighPowerGuardAction.ALLOW, offBodyUnconfirmed.action)
        assertEquals("off_body_ready", offBodyUnconfirmed.reasonCode)

        val offBodyConfirmed = evaluateHighPowerGuard(
            DeviceGuardState(BodyWearState.OFF_BODY, ThermalPressure.MODERATE, 1000L),
            manualOffBodyConfirmed = true,
        )
        assertTrue(offBodyConfirmed.allowed)
        assertEquals(HighPowerGuardAction.ALLOW, offBodyConfirmed.action)
        assertEquals("off_body_ready", offBodyConfirmed.reasonCode)

        val onBodyUnconfirmed = evaluateHighPowerGuard(
            DeviceGuardState(BodyWearState.ON_BODY, ThermalPressure.NORMAL, 1000L),
            manualOffBodyConfirmed = false,
        )
        assertFalse(onBodyUnconfirmed.allowed)
        assertEquals(HighPowerGuardAction.DENY_ON_BODY, onBodyUnconfirmed.action)
        assertEquals("on_body_remove_watch", onBodyUnconfirmed.reasonCode)

        val onBodyConfirmed = evaluateHighPowerGuard(
            DeviceGuardState(BodyWearState.ON_BODY, ThermalPressure.NORMAL, 1000L),
            manualOffBodyConfirmed = true,
        )
        assertFalse(onBodyConfirmed.allowed)
        assertEquals(HighPowerGuardAction.DENY_ON_BODY, onBodyConfirmed.action)
        assertEquals("on_body_remove_watch", onBodyConfirmed.reasonCode)

        val unknownUnconfirmed = evaluateHighPowerGuard(
            DeviceGuardState(BodyWearState.UNKNOWN, ThermalPressure.NORMAL, 1000L),
            manualOffBodyConfirmed = false,
        )
        assertFalse(unknownUnconfirmed.allowed)
        assertEquals(HighPowerGuardAction.REQUIRE_MANUAL_CONFIRM, unknownUnconfirmed.action)
        assertEquals("offbody_sensor_unavailable", unknownUnconfirmed.reasonCode)

        val unknownConfirmed = evaluateHighPowerGuard(
            DeviceGuardState(BodyWearState.UNKNOWN, ThermalPressure.UNKNOWN, 1000L),
            manualOffBodyConfirmed = true,
        )
        assertTrue(unknownConfirmed.allowed)
        assertEquals(HighPowerGuardAction.ALLOW, unknownConfirmed.action)
        assertEquals("off_body_manual_confirmed", unknownConfirmed.reasonCode)
    }

    @Test
    fun severeAndCriticalThermalPressureUnconditionallyPauseEvenWhenOffBodyAndConfirmed() {
        for (thermal in listOf(ThermalPressure.SEVERE, ThermalPressure.CRITICAL)) {
            for (wear in BodyWearState.entries) {
                for (confirmed in listOf(false, true)) {
                    val decision = evaluateHighPowerGuard(
                        DeviceGuardState(wear, thermal, 2000L),
                        manualOffBodyConfirmed = confirmed,
                    )
                    assertFalse("Expected thermal block for $wear/$thermal/confirmed=$confirmed", decision.allowed)
                    assertEquals(HighPowerGuardAction.PAUSE_THERMAL, decision.action)
                    assertEquals("thermal_protection", decision.reasonCode)
                }
            }
        }
    }

    @Test
    fun mappedThermalStatusDrivesResourceGovernorThermalProtectionGate() {
        val governor = ResourceGovernor()

        for (status in listOf(3, 4, 5, 6)) {
            val admission = governor.admit(
                profile = ExecutionProfile.BALANCED,
                resources = DeviceResourceSnapshot(
                    availableMemoryBytes = 256L * MEBIBYTE,
                    availableStorageBytes = 64L * MEBIBYTE,
                    thermalPressure = mapAndroidThermalStatus(status),
                ),
                workKind = ProfileWorkKind.FOREGROUND_TASK,
            )
            assertEquals(ProfileAdmissionMode.PAUSED, admission.mode)
            assertEquals(ProfileAdmissionReason.THERMAL_PROTECTION, admission.reason)
        }

        for (status in listOf(0, 1, 2)) {
            val admission = governor.admit(
                profile = ExecutionProfile.BALANCED,
                resources = DeviceResourceSnapshot(
                    availableMemoryBytes = 256L * MEBIBYTE,
                    availableStorageBytes = 64L * MEBIBYTE,
                    thermalPressure = mapAndroidThermalStatus(status),
                ),
                workKind = ProfileWorkKind.FOREGROUND_TASK,
            )
            assertEquals(ProfileAdmissionMode.READY, admission.mode)
            assertEquals(ProfileAdmissionReason.NONE, admission.reason)
        }

        for (status in listOf(null, 99)) {
            val labAdmission = governor.admit(
                profile = ExecutionProfile.LAB,
                resources = DeviceResourceSnapshot(
                    availableMemoryBytes = 256L * MEBIBYTE,
                    availableStorageBytes = 64L * MEBIBYTE,
                    thermalPressure = mapAndroidThermalStatus(status),
                ),
                workKind = ProfileWorkKind.FOREGROUND_TASK,
            )
            assertEquals(ProfileAdmissionMode.SERIALIZED, labAdmission.mode)
            assertEquals(ProfileAdmissionReason.RESOURCE_STATE_UNKNOWN, labAdmission.reason)
        }
    }
}

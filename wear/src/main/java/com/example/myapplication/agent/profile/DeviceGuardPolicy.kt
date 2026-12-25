package com.example.myapplication.agent.profile

/** Observed wrist-wear state from the device off-body sensor. */
enum class BodyWearState { ON_BODY, OFF_BODY, UNKNOWN }

/** Immutable snapshot combining wear state and thermal pressure at a given time. */
data class DeviceGuardState(
    val wearState: BodyWearState,
    val thermalPressure: ThermalPressure,
    val timestampMs: Long,
)

/** Admission action returned before allowing high-power watch workloads. */
enum class HighPowerGuardAction {
    ALLOW,
    DENY_ON_BODY,
    REQUIRE_MANUAL_CONFIRM,
    PAUSE_THERMAL,
}

/** Deterministic guard decision with a stable machine-readable reason code. */
data class HighPowerGuardDecision(
    val allowed: Boolean,
    val action: HighPowerGuardAction,
    val reasonCode: String,
)

private const val ANDROID_THERMAL_STATUS_NONE = 0
private const val ANDROID_THERMAL_STATUS_LIGHT = 1
private const val ANDROID_THERMAL_STATUS_MODERATE = 2
private const val ANDROID_THERMAL_STATUS_SEVERE = 3
private const val ANDROID_THERMAL_STATUS_CRITICAL = 4
private const val ANDROID_THERMAL_STATUS_EMERGENCY = 5
private const val ANDROID_THERMAL_STATUS_SHUTDOWN = 6

/**
 * Maps Android `PowerManager.THERMAL_STATUS_*` integer constants without importing
 * framework types so the policy remains pure-JVM testable.
 */
fun mapAndroidThermalStatus(status: Int?): ThermalPressure = when (status) {
    ANDROID_THERMAL_STATUS_NONE,
    ANDROID_THERMAL_STATUS_LIGHT -> ThermalPressure.NORMAL
    ANDROID_THERMAL_STATUS_MODERATE -> ThermalPressure.MODERATE
    ANDROID_THERMAL_STATUS_SEVERE -> ThermalPressure.SEVERE
    ANDROID_THERMAL_STATUS_CRITICAL,
    ANDROID_THERMAL_STATUS_EMERGENCY,
    ANDROID_THERMAL_STATUS_SHUTDOWN -> ThermalPressure.CRITICAL
    else -> ThermalPressure.UNKNOWN
}

/**
 * Evaluates whether a high-power workload may start given current wear and thermal state.
 * Thermal protection (`SEVERE`/`CRITICAL`) unconditionally blocks even when off-body and
 * manually confirmed. Missing sensor data fails closed unless explicitly confirmed.
 */
fun evaluateHighPowerGuard(
    state: DeviceGuardState,
    manualOffBodyConfirmed: Boolean = false,
): HighPowerGuardDecision {
    if (state.thermalPressure == ThermalPressure.SEVERE ||
        state.thermalPressure == ThermalPressure.CRITICAL
    ) {
        return HighPowerGuardDecision(
            allowed = false,
            action = HighPowerGuardAction.PAUSE_THERMAL,
            reasonCode = "thermal_protection",
        )
    }
    return when (state.wearState) {
        BodyWearState.ON_BODY -> HighPowerGuardDecision(
            allowed = false,
            action = HighPowerGuardAction.DENY_ON_BODY,
            reasonCode = "on_body_remove_watch",
        )
        BodyWearState.UNKNOWN -> if (manualOffBodyConfirmed) {
            HighPowerGuardDecision(
                allowed = true,
                action = HighPowerGuardAction.ALLOW,
                reasonCode = "off_body_manual_confirmed",
            )
        } else {
            HighPowerGuardDecision(
                allowed = false,
                action = HighPowerGuardAction.REQUIRE_MANUAL_CONFIRM,
                reasonCode = "offbody_sensor_unavailable",
            )
        }
        BodyWearState.OFF_BODY -> HighPowerGuardDecision(
            allowed = true,
            action = HighPowerGuardAction.ALLOW,
            reasonCode = "off_body_ready",
        )
    }
}

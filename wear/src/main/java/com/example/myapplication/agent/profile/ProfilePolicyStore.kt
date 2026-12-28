package com.example.myapplication.agent.profile

import android.content.SharedPreferences

/** Small persistence boundary for one manually selected profile. */
interface ProfileSelectionStore {
    fun read(): ExecutionProfile
    fun write(profile: ExecutionProfile): Boolean
}

class SharedPreferencesProfileSelectionStore(
    private val preferences: SharedPreferences,
) : ProfileSelectionStore {
    override fun read(): ExecutionProfile = ExecutionProfile.fromStorage(
        preferences.getString(KEY_PROFILE, null),
    )

    override fun write(profile: ExecutionProfile): Boolean =
        preferences.edit().putString(KEY_PROFILE, profile.storageId).commit()

    companion object {
        const val KEY_PROFILE = "execution_profile_v04"
    }
}

/** Test-friendly in-memory repository; production callers should inject a durable store. */
internal class InMemoryProfileSelectionStore(
    initial: ExecutionProfile = ExecutionProfile.BALANCED,
) : ProfileSelectionStore {
    @Volatile private var current = initial
    override fun read(): ExecutionProfile = current
    override fun write(profile: ExecutionProfile): Boolean {
        current = profile
        return true
    }
}

/**
 * Builds immutable per-run policy snapshots. Resource pressure changes only same-profile
 * concurrency/admission; it never changes the selected profile or silently expands user limits.
 */
class ProfilePolicyStore(
    private val selectionStore: ProfileSelectionStore,
    private val resourceGovernor: ResourceGovernor = ResourceGovernor(),
) {
    fun selectedProfile(): ExecutionProfile = selectionStore.read()

    /** A manual choice applies to future snapshots only. Existing snapshots are immutable values. */
    fun selectProfile(profile: ExecutionProfile): Boolean = selectionStore.write(profile)

    fun snapshotForRun(
        userLimits: UserRunLimits,
        resources: DeviceResourceSnapshot,
        workKind: ProfileWorkKind = ProfileWorkKind.FOREGROUND_TASK,
    ): ProfileSnapshot {
        val profile = selectionStore.read()
        val admission = resourceGovernor.admit(profile, resources, workKind)
        val frontier = profile == ExecutionProfile.FRONTIER
        val modelCap = if (frontier) MAX_FRONTIER_MODEL_ATTEMPTS else Int.MAX_VALUE
        val toolCap = if (frontier) MAX_FRONTIER_TOOL_ATTEMPTS else Int.MAX_VALUE
        return ProfileSnapshot(
            profile = profile,
            strategyVersion = if (frontier) FRONTIER_STRATEGY_VERSION else STABLE_STRATEGY_VERSION,
            maxModelAttempts = minOf(userLimits.modelAttempts, modelCap),
            maxToolAttempts = minOf(userLimits.toolAttempts, toolCap),
            maxParallelTools = resourceGovernor.maxParallelTools(userLimits.maxParallelTools, resources, admission),
            maxCandidateBranches = if (frontier) MAX_FRONTIER_CANDIDATES else 0,
            maxSearchDepth = if (frontier) MAX_FRONTIER_SEARCH_DEPTH else 0,
            // No promotion gate exists yet. Keep all experimental mechanisms hard-disabled.
            frontierMechanismsEnabled = false,
            admission = admission,
        )
    }

    companion object {
        private const val STABLE_STRATEGY_VERSION = "stable-v0"
        private const val FRONTIER_STRATEGY_VERSION = "frontier-v0-disabled"
        private const val MAX_FRONTIER_MODEL_ATTEMPTS = 192
        private const val MAX_FRONTIER_TOOL_ATTEMPTS = 128
        private const val MAX_FRONTIER_CANDIDATES = 2
        private const val MAX_FRONTIER_SEARCH_DEPTH = 2
    }
}

/** Fixed fail-closed resource gate. It can reduce work inside a profile but cannot select another. */
class ResourceGovernor {
    fun admit(
        profile: ExecutionProfile,
        resources: DeviceResourceSnapshot,
        workKind: ProfileWorkKind,
    ): ProfileAdmission {
        if (resources.cancelled) return ProfileAdmission(ProfileAdmissionMode.PAUSED, ProfileAdmissionReason.CANCELLED)
        if (resources.availableStorageBytes < MIN_STORAGE_BYTES) {
            return ProfileAdmission(ProfileAdmissionMode.BLOCKED, ProfileAdmissionReason.INSUFFICIENT_STORAGE)
        }
        if (resources.availableMemoryBytes < MIN_MEMORY_BYTES) {
            return ProfileAdmission(ProfileAdmissionMode.BLOCKED, ProfileAdmissionReason.INSUFFICIENT_MEMORY)
        }
        when (resources.thermalPressure) {
            ThermalPressure.CRITICAL, ThermalPressure.SEVERE ->
                return ProfileAdmission(ProfileAdmissionMode.PAUSED, ProfileAdmissionReason.THERMAL_PROTECTION)
            ThermalPressure.UNKNOWN -> {
                if (profile == ExecutionProfile.FRONTIER || profile == ExecutionProfile.LAB) {
                    return ProfileAdmission(ProfileAdmissionMode.SERIALIZED, ProfileAdmissionReason.RESOURCE_STATE_UNKNOWN)
                }
            }
            ThermalPressure.NORMAL, ThermalPressure.MODERATE -> Unit
        }
        if (workKind == ProfileWorkKind.BACKGROUND_RESEARCH &&
            profile in setOf(ExecutionProfile.LAB, ExecutionProfile.FRONTIER)
        ) {
            if (!resources.charging) {
                return ProfileAdmission(ProfileAdmissionMode.BLOCKED, ProfileAdmissionReason.NOT_CHARGING)
            }
            if (resources.foregroundTaskActive) {
                return ProfileAdmission(ProfileAdmissionMode.PAUSED, ProfileAdmissionReason.FOREGROUND_CONTENTION)
            }
        }
        if (resources.availableMemoryBytes < SERIAL_MEMORY_THRESHOLD_BYTES) {
            return ProfileAdmission(ProfileAdmissionMode.SERIALIZED, ProfileAdmissionReason.LOW_MEMORY)
        }
        return ProfileAdmission(ProfileAdmissionMode.READY)
    }

    fun maxParallelTools(userLimit: Int, resources: DeviceResourceSnapshot, admission: ProfileAdmission): Int {
        require(userLimit >= 0)
        return when {
            admission.mode in setOf(ProfileAdmissionMode.PAUSED, ProfileAdmissionMode.BLOCKED) -> 0
            admission.mode == ProfileAdmissionMode.SERIALIZED -> minOf(userLimit, 1)
            resources.availableMemoryBytes < SERIAL_MEMORY_THRESHOLD_BYTES -> minOf(userLimit, 1)
            else -> minOf(userLimit, ProfileSnapshot.MAX_TOOL_CONCURRENCY)
        }
    }

    private companion object {
        // Conservative host-test starting points only; tune after real ARMv7 watch evidence.
        private const val MIN_MEMORY_BYTES = 32L * MEBIBYTE
        private const val SERIAL_MEMORY_THRESHOLD_BYTES = 128L * MEBIBYTE
        private const val MIN_STORAGE_BYTES = 16L * MEBIBYTE
    }
}

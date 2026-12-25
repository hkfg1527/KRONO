package com.example.myapplication.agent.profile

import java.util.Locale

/** Manually selected run profile. Runtime host mode (STANDARD/DETACHED) is unrelated. */
enum class ExecutionProfile(val storageId: String) {
    LITE("LITE"),
    BALANCED("BALANCED"),
    HIGH("HIGH"),
    ULTRA("ULTRA"),
    LAB("LAB"),
    FRONTIER("FRONTIER");

    companion object {
        fun fromStorage(raw: String?): ExecutionProfile =
            entries.firstOrNull { it.storageId == raw?.trim()?.uppercase(Locale.ROOT) } ?: BALANCED
    }
}

enum class ProfileWorkKind { FOREGROUND_TASK, BACKGROUND_RESEARCH }

enum class ProfileAdmissionMode { READY, SERIALIZED, PAUSED, BLOCKED }

enum class ProfileAdmissionReason {
    NONE,
    LOW_MEMORY,
    INSUFFICIENT_MEMORY,
    INSUFFICIENT_STORAGE,
    THERMAL_PROTECTION,
    RESOURCE_STATE_UNKNOWN,
    NOT_CHARGING,
    FOREGROUND_CONTENTION,
    CANCELLED,
}

data class ProfileAdmission(
    val mode: ProfileAdmissionMode,
    val reason: ProfileAdmissionReason = ProfileAdmissionReason.NONE,
) {
    init {
        require((mode == ProfileAdmissionMode.READY) == (reason == ProfileAdmissionReason.NONE)) {
            "ready admission and no-reason state must agree"
        }
    }
}

data class UserRunLimits(
    val modelAttempts: Int,
    val toolAttempts: Int,
    val maxParallelTools: Int,
) {
    init {
        require(modelAttempts >= 0 && toolAttempts >= 0 && maxParallelTools >= 0)
    }
}

enum class ThermalPressure { NORMAL, MODERATE, SEVERE, CRITICAL, UNKNOWN }

data class DeviceResourceSnapshot(
    val availableMemoryBytes: Long,
    val availableStorageBytes: Long,
    val charging: Boolean = false,
    val foregroundTaskActive: Boolean = false,
    val thermalPressure: ThermalPressure = ThermalPressure.NORMAL,
    val cancelled: Boolean = false,
) {
    init {
        require(availableMemoryBytes >= 0L && availableStorageBytes >= 0L)
    }
}

/** Immutable policy pin created once for a run. No live preference lookup belongs in a strategy. */
data class ProfileSnapshot(
    val profile: ExecutionProfile,
    val strategyVersion: String,
    val maxModelAttempts: Int,
    val maxToolAttempts: Int,
    val maxParallelTools: Int,
    val maxCandidateBranches: Int,
    val maxSearchDepth: Int,
    val frontierMechanismsEnabled: Boolean,
    val admission: ProfileAdmission,
) {
    init {
        require(strategyVersion.matches(Regex("^[A-Za-z0-9._-]{1,64}$")))
        require(maxModelAttempts >= 0 && maxToolAttempts >= 0)
        require(maxParallelTools in 0..MAX_TOOL_CONCURRENCY)
        require(maxCandidateBranches in 0..MAX_FRONTIER_CANDIDATES)
        require(maxSearchDepth in 0..MAX_FRONTIER_SEARCH_DEPTH)
        require(profile == ExecutionProfile.FRONTIER || !frontierMechanismsEnabled) {
            "FRONTIER-only mechanisms cannot be enabled for another profile"
        }
    }

    companion object {
        const val MAX_TOOL_CONCURRENCY = 3
        const val MAX_FRONTIER_CANDIDATES = 3
        const val MAX_FRONTIER_SEARCH_DEPTH = 2
    }
}

internal const val MEBIBYTE: Long = 1024L * 1024L

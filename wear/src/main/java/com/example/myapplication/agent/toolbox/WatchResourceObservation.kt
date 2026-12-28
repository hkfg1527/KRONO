package com.example.myapplication.agent.toolbox

import org.json.JSONObject

/**
 * Normalized, observation-only values returned by the watch monitor tool.
 *
 * Nullable values mean that Android did not expose a trustworthy sample. This type is
 * deliberately separate from [com.example.myapplication.agent.profile.DeviceResourceSnapshot]:
 * it does not participate in admission or scheduling and therefore cannot silently change
 * execution policy.
 */
data class WatchResourceObservation(
    val heapMaxBytes: Long?,
    val heapUsedBytes: Long?,
    val processPssBytes: Long?,
    val processPid: Int?,
    val storageTotalBytes: Long?,
    val storageFreeBytes: Long?,
    val ramTotalBytes: Long?,
    val ramAvailableBytes: Long?,
    val batteryLevelPercent: Int?,
    val batteryTemperatureCelsius: Double?,
    val charging: Boolean?,
    val powerSave: Boolean?,
    val lowMemory: Boolean?,
    val cpuLoadPercent: Double?,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("heap_max_bytes", heapMaxBytes ?: JSONObject.NULL)
        put("heap_used_bytes", heapUsedBytes ?: JSONObject.NULL)
        put("process_pss_bytes", processPssBytes ?: JSONObject.NULL)
        put("process_pid", processPid ?: JSONObject.NULL)
        put("storage_total_bytes", storageTotalBytes ?: JSONObject.NULL)
        put("storage_free_bytes", storageFreeBytes ?: JSONObject.NULL)
        put("ram_total_bytes", ramTotalBytes ?: JSONObject.NULL)
        put("ram_available_bytes", ramAvailableBytes ?: JSONObject.NULL)
        put("battery_level_percent", batteryLevelPercent ?: JSONObject.NULL)
        put("battery_temperature_celsius", batteryTemperatureCelsius ?: JSONObject.NULL)
        put("is_charging", charging ?: JSONObject.NULL)
        put("system_power_save", powerSave ?: JSONObject.NULL)
        put("low_memory", lowMemory ?: JSONObject.NULL)
        put("cpu_load_percent", cpuLoadPercent ?: JSONObject.NULL)
    }

    companion object {
        fun fromMonitorJson(json: JSONObject): WatchResourceObservation {
            val heapMax = json.nonNegativeLong("heap_max_bytes")
            val heapUsed = json.nonNegativeLong("heap_used_bytes")?.takeIf { heapMax == null || it <= heapMax }
            val storageTotal = json.nonNegativeLong("storage_total_bytes")
            val ramTotal = json.nonNegativeLong("ram_total_bytes")
            return WatchResourceObservation(
                heapMaxBytes = heapMax,
                heapUsedBytes = heapUsed,
                processPssBytes = json.nonNegativeLong("process_pss_bytes"),
                processPid = json.intInRange("process_pid", 1..Int.MAX_VALUE),
                storageTotalBytes = storageTotal,
                storageFreeBytes = json.nonNegativeLong("storage_free_bytes")
                    ?.takeIf { storageTotal == null || it <= storageTotal },
                ramTotalBytes = ramTotal,
                ramAvailableBytes = json.nonNegativeLong("ram_available_bytes")
                    ?.takeIf { ramTotal == null || it <= ramTotal },
                batteryLevelPercent = json.intInRange("battery_level_percent", 0..100),
                batteryTemperatureCelsius = json.doubleInRange("battery_temperature_celsius", -50.0..100.0),
                charging = json.booleanOrNull("is_charging"),
                powerSave = json.booleanOrNull("system_power_save"),
                lowMemory = json.booleanOrNull("low_memory"),
                cpuLoadPercent = json.doubleInRange("cpu_load_percent", 0.0..100.0),
            )
        }

        private fun JSONObject.valueOrNull(name: String): Any? =
            if (!has(name) || isNull(name)) null else opt(name)

        private fun JSONObject.nonNegativeLong(name: String): Long? =
            (valueOrNull(name) as? Number)
                ?.toString()
                ?.toLongOrNull()
                ?.takeIf { it >= 0L }

        private fun JSONObject.intInRange(name: String, range: IntRange): Int? =
            nonNegativeLong(name)?.takeIf { it in range }?.toInt()

        private fun JSONObject.doubleInRange(name: String, range: ClosedFloatingPointRange<Double>): Double? =
            (valueOrNull(name) as? Number)?.toDouble()?.takeIf { it.isFinite() && it in range }

        private fun JSONObject.booleanOrNull(name: String): Boolean? = valueOrNull(name) as? Boolean
    }
}

internal fun JSONObject.withResourceObservation(): JSONObject = put(
    "resource_sample",
    WatchResourceObservation.fromMonitorJson(this).toJson(),
)

package com.example.myapplication.agent.toolbox

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.json.JSONObject

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WatchResourceObservationTest {
    @Test
    fun workspaceScriptDescriptionStatesItsSecurityBoundary() {
        val description = WatchTools.definitions { true }
            .single { it.name == "workspace_script" }
            .description

        assertTrue(description.contains("与应用共用 UID"))
        assertTrue(description.contains("不构成网络隔离"))
        assertTrue(description.contains("不构成应用私有数据隔离"))
        assertTrue(description.contains("不能保证阻止网络访问或密钥/环境变量继承"))
        assertFalse(description.contains("零 Root/网络/密钥继承"))
    }

    @Test
    fun monitorPublishesNormalizedResourceObservationEnvelope() = runBlocking {
        val result = WatchTools.monitor(ApplicationProvider.getApplicationContext<Application>())

        assertTrue("monitor must expose an observation envelope", result.has("resource_sample"))
        val sample = result.getJSONObject("resource_sample")
        assertEquals(result.getLong("heap_max_bytes"), sample.getLong("heap_max_bytes"))
        assertEquals(result.getLong("storage_free_bytes"), sample.getLong("storage_free_bytes"))
        assertTrue(sample.has("battery_level_percent"))
        assertTrue(sample.has("is_charging"))
    }

    @Test
    fun invalidOrOverflowingSamplesBecomeUnknownInsteadOfInventedValues() {
        val observation = WatchResourceObservation.fromMonitorJson(
            JSONObject()
                .put("heap_max_bytes", -1)
                .put("heap_used_bytes", 99)
                .put("battery_level_percent", Long.MAX_VALUE)
                .put("battery_temperature_celsius", 999)
                .put("is_charging", "unknown")
                .put("cpu_load_percent", Double.MAX_VALUE),
        )

        assertNull(observation.heapMaxBytes)
        assertEquals(99L, observation.heapUsedBytes)
        assertNull(observation.batteryLevelPercent)
        assertNull(observation.batteryTemperatureCelsius)
        assertNull(observation.charging)
        assertNull(observation.cpuLoadPercent)
    }

    @Test
    fun heapUsageAboveReportedMaximumIsRejected() {
        val observation = WatchResourceObservation.fromMonitorJson(
            JSONObject()
                .put("heap_max_bytes", 10)
                .put("heap_used_bytes", 11)
                .put("storage_total_bytes", 10)
                .put("storage_free_bytes", 11)
                .put("ram_total_bytes", 20)
                .put("ram_available_bytes", 21),
        )

        assertEquals(10L, observation.heapMaxBytes)
        assertNull(observation.heapUsedBytes)
        assertNull(observation.storageFreeBytes)
        assertNull(observation.ramAvailableBytes)
    }

    @Test
    fun unavailableMetricsAreExplicitNullsAndDoNotAcquireDefaults() {
        val json = WatchResourceObservation.fromMonitorJson(JSONObject()).toJson()

        assertTrue(json.has("ram_available_bytes"))
        assertTrue(json.isNull("ram_available_bytes"))
        assertTrue(json.has("is_charging"))
        assertTrue(json.isNull("is_charging"))
        assertTrue(json.has("battery_temperature_celsius"))
        assertTrue(json.isNull("battery_temperature_celsius"))
    }
}

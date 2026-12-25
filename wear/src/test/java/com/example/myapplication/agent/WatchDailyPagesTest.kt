package com.example.myapplication.agent

import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WatchDailyPagesTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val prefs = AgentPreferences(FakeSharedPreferences()).apply {
        toolClockEnabled = true
        toolDeviceStatusEnabled = true
    }
    private val registry = AgentToolRegistry(app, prefs)
    private val launches = mutableListOf<Intent>()
    private fun call(name: String, page: String) = ToolCall("id", name, JSONObject().put("page",page).toString())

    @Test fun routesAreBoundedAndNeverClaimChanges() = runBlocking {
        registry.onLaunchIntent = { launches += it; null }
        val pages = mapOf(
            "clock_view" to mapOf("alarms" to "android.intent.action.SHOW_ALARMS", "timers" to "android.intent.action.SHOW_TIMERS"),
            "watch_settings" to mapOf("wifi" to "android.settings.WIFI_SETTINGS", "bluetooth" to "android.settings.BLUETOOTH_SETTINGS",
                "sound" to "android.settings.SOUND_SETTINGS", "display" to "android.settings.DISPLAY_SETTINGS",
                "battery" to "android.settings.BATTERY_SAVER_SETTINGS"))
        for ((name, targets) in pages) {
            val schema = registry.currentModelDefinitions(refreshRemote = false).single { it.name == name }.parametersSchema
            val values = schema.getJSONObject("properties").getJSONObject("page").getJSONArray("enum")
            assertEquals(targets.keys, (0 until values.length()).map { values.getString(it) }.toSet())
            for ((page, action) in targets) {
                val request = call(name, page)
                assertEquals(ToolPermissionRule.ASK, registry.resolveToolApproval(request))
                shadowOf(app.packageManager).addResolveInfoForIntent(Intent(action), ResolveInfo().apply {
                    activityInfo = ActivityInfo().apply { packageName = "fixture.watch" }
                })
                val result = registry.executeTool(request)
                assertFalse(result.output, result.isError)
                val data = JSONObject(result.output)
                assertEquals("requested", data.getString("status"))
                assertFalse(data.getBoolean("verified"))
                assertEquals(action, launches.last().action)
                assertEquals("fixture.watch", launches.last().`package`)
            }
        }
        assertEquals(7, launches.size)
    }

    @Test fun disabledInvalidAndMissingPagesNeverLaunch() = runBlocking {
        registry.onLaunchIntent = { launches += it; null }
        assertTrue(registry.executeTool(call("clock_view", "alarms")).isError)
        assertTrue(registry.executeTool(call("watch_settings", "android.settings.SETTINGS")).isError)
        assertTrue(registry.executeTool(call("clock_view", "wifi")).isError)
        prefs.toolClockEnabled = false
        prefs.toolDeviceStatusEnabled = false
        for ((name, page) in listOf("watch_settings" to "wifi", "clock_view" to "alarms")) {
            assertFalse(registry.currentModelDefinitions(refreshRemote = false).any { it.name == name })
            assertEquals(ToolPermissionRule.DENY, registry.resolveToolApproval(call(name, page)))
            assertTrue(registry.executeTool(call(name, page)).isError)
        }
        assertTrue(launches.isEmpty())
    }
}

package com.example.myapplication.agent

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.toolbox.ReminderRecord
import com.example.myapplication.agent.toolbox.ReminderStatus
import com.example.myapplication.agent.toolbox.ReminderStore
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WristToolboxTest {
    @Test fun dailyReminderWindowNeverFallsBackToAllWhenInvalid() {
        prefs.toolPlanningEnabled = true
        val schema = registry.currentModelDefinitions(refreshRemote = false).single { it.name == "reminder" }
        assertTrue(schema.parametersSchema.getJSONObject("properties").has("window"))
        assertTrue(call("reminder", """{"action":"list","window":"wrong"}""").isError)
        assertTrue(call("reminder", """{"action":"list","window":"today","zone":"bad/zone"}""").isError)
        val tomorrow = ok("reminder", """{"action":"list","window":"tomorrow","zone":"Asia/Shanghai"}""")
        assertEquals("Asia/Shanghai", tomorrow.getString("window_zone"))
        assertEquals("tomorrow", tomorrow.getString("window"))
        assertEquals(86400000L, tomorrow.getLong("end_exclusive_ms") - tomorrow.getLong("start_ms"))
        prefs.toolPlanningEnabled = false
        assertTrue(call("reminder", """{"action":"list","window":"today"}""").isError)
    }

    @Test fun watchPowerSavingIsSeparateFromTheAppPreference() {
        val manager = app.getSystemService(android.os.PowerManager::class.java)!!
        org.robolectric.Shadows.shadowOf(manager).setIsPowerSaveMode(true)
        assertTrue(ok("device", """{"action":"status"}""").getBoolean("system_power_save"))
        org.robolectric.Shadows.shadowOf(manager).setIsPowerSaveMode(false)
        assertFalse(ok("device", """{"action":"status"}""").getBoolean("system_power_save"))
        prefs.toolDeviceStatusEnabled = false
        assertTrue(call("device", """{"action":"status"}""").isError)
    }

    @Test fun reminderSchemaAdvertisesBoundedSnoozeAction() {
        val schema = registry.currentModelDefinitions(refreshRemote = false).single { it.name == "reminder" }
        val properties = schema.parametersSchema.getJSONObject("properties")
        assertTrue(properties.getJSONObject("action").getJSONArray("enum").toString().contains("snooze"))
        assertTrue(properties.has("delay_ms"))
        assertEquals(ReminderStore.MIN_SNOOZE_MS, properties.getJSONObject("delay_ms").getLong("minimum"))
        assertEquals(ReminderStore.MAX_SNOOZE_MS, properties.getJSONObject("delay_ms").getLong("maximum"))
    }

    @Test fun malformedSnoozeDelayCannotRearmAMissedReminder() {
        val storage = app.getSharedPreferences(ReminderStore.PREFS_NAME, Application.MODE_PRIVATE)
        val missed = ReminderRecord("past", "test", 1000L, "UTC", "past", 1,
            ReminderStatus.MISSED, "unscheduled", false, 1000L)
        val original = JSONArray().put(missed.toJson()).toString()
        storage.edit().putString(ReminderStore.KEY_RECORDS, original).commit()
        for (delay in listOf("true", "null", "\"60000\"", "60000.5", "59999", "86400001")) {
            val result = call("reminder", """{"action":"snooze","id":"past","delay_ms":$delay}""")
            assertTrue("Invalid delay $delay must be rejected", result.isError)
            assertEquals("invalid_snooze", JSONObject(result.output).getString("error_type"))
            assertEquals(original, storage.getString(ReminderStore.KEY_RECORDS, null))
        }
        val result = ok("reminder", """{"action":"snooze","id":"past"}""")
        assertEquals(2, result.getInt("revision"))
        assertEquals(ReminderStore.DEFAULT_SNOOZE_MS, result.getLong("due_at_ms") - result.getLong("updated_at_ms"))
    }

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val prefs = AgentPreferences(FakeSharedPreferences())
    private val registry = AgentToolRegistry(app, prefs)
    private fun call(name: String, args: String) = runBlocking {
        registry.executeTool(ToolCall("test", name, args))
    }
    private fun ok(name: String, args: String): JSONObject {
        val result = call(name, args)
        assertFalse(result.output, result.isError)
        return JSONObject(result.output)
    }

    @Test fun deviceGroupsOnlyEnabledActionsAndRespectsOldRules() {
        val names = registry.activeDefinitions().map { it.name }
        assertTrue("device must be advertised", "device" in names)
        assertTrue(names.intersect(setOf("get_device_status","vibrate_device","adjust_matrix_density",
            "set_system_power_mode","query_time_weather")).isEmpty())
        prefs.toolRulesJson = """{"vibrate_device":"deny"}"""
        assertTrue(call("device", """{"action":"vibrate","pattern":"short"}""").isError)
        prefs.toolWeatherEnabled = false
        assertTrue(call("device", """{"action":"time"}""").isError)
        assertTrue(call("query_time_weather", "{}").isError)
        assertTrue(call("device", """{"action":"unknown"}""").isError)
    }

    @Test fun noInventedVitalsOrPhantomPreferences() {
        val status = ok("get_device_status", "{}")
        assertFalse(status.optString("status") == "optimal")
        assertFalse(status.optDouble("cpu_load_percent") == 4.2)
        assertTrue(call("set_system_power_mode", """{"ultraSaving":true}""").isError)
        var changed = false
        registry.onPowerModeChange = { changed = it }
        val result = ok("device", """{"action":"app_power","ultraSaving":true}""")
        assertTrue(changed)
        assertEquals("app", result.getString("scope"))
        assertFalse(result.toString().contains("2.8"))
        assertTrue(call("device", """{"action":"app_power"}""").isError)
    }

    @Test fun checklistSurvivesReopeningAndKeepsPlansSeparate() {
        val id = ok("personal", """{"action":"add","list":"shopping","text":"牛奶"}""").getString("id")
        val reopened = AgentToolRegistry(app, prefs)
        val response = runBlocking { reopened.executeTool(ToolCall("q","personal","""{"action":"list","list":"shopping"}""")) }
        assertEquals("牛奶", JSONObject(response.output).getJSONArray("items").getJSONObject(0).getString("text"))
        assertTrue(call("plan", """{"action":"complete","id":"$id"}""").isError)
        assertTrue(ok("personal", """{"action":"complete","id":"$id"}""").getBoolean("done"))
        assertTrue(call("personal", """{"action":"add","list":"notes","text":" "}""").isError)
        ok("plan", """{"action":"add","text":"Verify build"}""")
        assertEquals(1, ok("plan", """{"action":"list"}""").getJSONArray("items").length())
        ok("personal", """{"action":"remove","id":"$id"}""")
        assertEquals(0, ok("personal", """{"action":"list"}""").getJSONArray("items").length())
    }

    @Test fun expensesUseExactMinorUnitsAndDoNotMixNotes() {
        for (value in listOf("0.10","0.20")) ok("personal",
            """{"action":"add","list":"expenses","text":"早餐","amount":"$value"}""")
        assertEquals("0.30", ok("personal", """{"action":"list","list":"expenses"}""").getString("total"))
        assertTrue(call("personal", """{"action":"add","list":"expenses","text":"x","amount":"0.001"}""").isError)
    }

    @Test fun calendarMathHandlesLeapDaysAndZones() {
        assertEquals("2028-02-29", ok("time_calc", """{"date":"2028-02-28","days":1}""").getString("date"))
        assertEquals("2025-12-31", ok("time_calc", """{"date":"2026-01-01","days":-1}""").getString("date"))
        assertTrue(call("time_calc", """{"date":"2026-02-29"}""").isError)
        assertEquals("2026-01-01T08:00", ok("time_calc",
            """{"instant":"2026-01-01T00:00:00Z","zone":"Asia/Shanghai"}""").getString("local"))
    }

    @Test fun inspectCopyCompareAndAppendWithoutClobbering() {
        val folder = File(app.filesDir, "workspace").apply { mkdirs() }
        File(folder,"a.txt").writeText("abc")
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            ok("fs_inspect", """{"path":"a.txt"}""").getString("sha256"))
        val args = """{"path":"a.txt","target":"b.txt"}"""
        ok("fs_copy", args)
        assertTrue(call("fs_copy", args).isError)
        assertTrue(ok("fs_compare", args).getBoolean("equal"))
        ok("fs_append", """{"path":"b.txt","content":"d"}""")
        assertFalse(ok("fs_compare", args).getBoolean("equal"))
        assertEquals("abcd", File(folder,"b.txt").readText())
        assertTrue(call("fs_inspect", """{"path":"../outside"}""").isError)
        assertTrue(call("fs_copy", """{"path":"a.txt","target":"../escape"}""").isError)
        assertEquals(ToolPermissionRule.ASK, registry.resolveToolApproval("fs_append"))
    }

    @Test fun rootDiagnosticsExposeOnlyFixedCommandsAndNoFallback() {
        val args = """{"check":"memory"}"""
        assertTrue(registry.activeDefinitions().none { it.name == "root_diagnose" })
        assertTrue(call("root_diagnose", args).isError)
        assertTrue(registry.requiresApprovalAlways("root_diagnose"))
        assertEquals("cat /proc/meminfo", registry.shellCommandOf(ToolCall("r","root_diagnose",args)))
        assertNull(registry.shellCommandOf(ToolCall("r","root_diagnose","""{"check":"memory;id"}""")))
    }

    @Test fun memoryToolsSearchUpdateAndForgetRespectMasterSwitch() {
        val memory = com.example.myapplication.agent.contract.AgentMemory(app)
        registry.bindMemory(memory)
        prefs.memoryEnabled = true
        val id = memory.addEntry("likes apples")!!.id
        assertEquals(id, ok("memory_search", """{"query":"APPLES"}""").getJSONArray("items")
            .getJSONObject(0).getString("id"))
        ok("memory_update", """{"id":"$id","text":"likes grapes"}""")
        assertEquals("likes grapes", memory.listEntries().single().content)
        prefs.memoryEnabled = false
        assertTrue(call("memory_forget", """{"id":"$id"}""").isError)
        assertTrue(registry.activeDefinitions().none { it.name == "memory_search" })
        prefs.memoryEnabled = true
        assertEquals(ToolPermissionRule.ASK, registry.resolveToolApproval("memory_forget"))
        ok("memory_forget", """{"id":"$id"}""")
        assertTrue(memory.listEntries().isEmpty())
    }

    @Test fun fetchRejectsNonPublicAndNonTlsBeforeOpeningConnections() {
        prefs.toolWebSearchEnabled = true
        for (url in listOf("https://127.0.0.1/", "https://[::1]/", "https://10.0.0.1/", "http://example.org/", "file:///etc/hosts")) {
            val result = call("web_fetch", JSONObject().put("url", url).toString())
            assertTrue(result.isError)
            assertEquals("unsafe_url", JSONObject(result.output).getString("error_type"))
        }
        assertTrue(registry.activeDefinitions().any { it.name == "web_fetch" })
        prefs.toolWebSearchEnabled = false
        assertFalse(registry.activeDefinitions().any { it.name == "web_fetch" })
    }

    @Test fun clockReadsNextAlarmAndCalendarOpensOnlyWithAHandler() {
        prefs.toolClockEnabled = true
        prefs.toolCalendarEnabled = true
        assertFalse(ok("next_alarm", "{}").getBoolean("scheduled"))
        val alarms = app.getSystemService(android.app.AlarmManager::class.java)!!
        val pending = android.app.PendingIntent.getBroadcast(app, 1, android.content.Intent("test.alarm"),
            android.app.PendingIntent.FLAG_IMMUTABLE)
        val target = System.currentTimeMillis() + 60000
        alarms.setAlarmClock(android.app.AlarmManager.AlarmClockInfo(target, pending), pending)
        assertEquals(target, ok("next_alarm", "{}").getLong("trigger_ms"))
        alarms.cancel(pending)
        val response = call("calendar_view", """{"date":"2028-01-01"}""")
        assertTrue(response.isError)
        assertEquals("calendar_app_unavailable", JSONObject(response.output).getString("error_type"))
        prefs.toolClockEnabled = false
        assertTrue(call("next_alarm", "{}").isError)
    }

    @Test fun newToolChipsHaveNames() {
        for (name in listOf("personal","plan","device","time_calc","monitor","root_diagnose","fs.read",
            "copy_to_clipboard",
            "fs_compare","memory_search","web_fetch","next_alarm","calendar_view","run_shell")) {
            assertNotNull(name, com.example.myapplication.presentation.ui.ToolVisualMeta.resolve(name).displayNameRes)
        }
    }

    @Test fun portableFileNamesShareExistingRulesAndSwitches() {
        ok("fs_write", """{"path":"doc.txt","content":"abc"}""")
        assertTrue(ok("fs_read", """{"path":"doc.txt"}""").toString().contains("abc"))
        prefs.toolRulesJson = """{"fs.write":"deny"}"""
        assertTrue(call("fs_write", """{"path":"doc.txt","content":"bad"}""").isError)
        prefs.toolRulesJson = """{"fs_read":"deny"}"""
        assertTrue(call("fs.read", """{"path":"doc.txt"}""").isError)
        prefs.toolRulesJson = "{}"
        prefs.toolWorkspaceEnabled = false
        assertTrue(call("fs_read", """{"path":"doc.txt"}""").isError)
    }

    @Test fun monitorReportsMeasuredMemoryAndStorage() {
        val result = ok("monitor", "{}")
        assertTrue(result.getLong("storage_total_bytes") > 0)
        assertTrue(result.getLong("heap_max_bytes") > 0)
        assertTrue(result.getLong("heap_used_bytes") in 0..result.getLong("heap_max_bytes"))
    }

    @Test fun monitorReportsCurrentProcessMemory() {
        val result = ok("monitor", "{}")
        assertEquals(android.os.Process.myPid(), result.getInt("process_pid"))
        assertTrue(result.has("process_pss_bytes"))
        assertTrue(result.getLong("process_pss_bytes") >= 0L)
        assertTrue(result.has("battery_level_percent"))
        assertTrue(result.has("battery_temperature_celsius"))
        assertTrue(result.has("is_charging"))
        assertTrue(result.has("system_power_save"))
        val deviceStatus = com.example.myapplication.agent.toolbox.WatchTools.status(app)
        for (key in listOf("battery_level_percent", "battery_temperature_celsius", "is_charging", "system_power_save")) {
            assertEquals("monitor should expose the measured device value for $key", deviceStatus.get(key), result.get(key))
        }
    }

    @Test fun reminderStatusActionReturnsWhitelistReadinessWithoutLeakingTitlesOrRequiringApproval() {
        prefs.toolPlanningEnabled = true
        val dueIso = java.time.Instant.now().plusSeconds(3600).toString()
        val added = ok("reminder", JSONObject()
            .put("action", "add")
            .put("title", "secret-meds-title")
            .put("due_iso", dueIso)
            .toString())
        val reminderId = added.getString("id")

        assertEquals(
            ToolPermissionRule.ALLOW,
            registry.resolveToolApproval(
                com.example.myapplication.agent.ToolCall("c-status", "reminder", JSONObject().put("action", "status").toString())
            )
        )
        assertEquals(
            ToolPermissionRule.ASK,
            registry.resolveToolApproval(
                com.example.myapplication.agent.ToolCall("c-add", "reminder", JSONObject().put("action", "add").toString())
            )
        )

        val raw = call("reminder", JSONObject().put("action", "status").put("id", reminderId).toString())
        assertFalse(raw.isError)
        assertFalse("status must never leak reminder title", raw.output.contains("secret-meds-title"))
        val status = JSONObject(raw.output)
        assertEquals("ok", status.getString("status"))
        assertTrue(status.has("notification_permission_granted"))
        assertTrue(status.has("app_notifications_enabled"))
        assertTrue(status.has("reminder_channel_importance"))
        assertTrue(status.has("notifications_ready"))
        assertTrue(status.has("exact_alarm_allowed"))
        assertEquals(1, status.getInt("scheduled_count"))
        assertTrue(status.getBoolean("reminder_found"))
        val item = status.getJSONObject("reminder")
        assertEquals(reminderId, item.getString("id"))
        assertFalse(item.has("title"))
        assertFalse(item.has("dedupe_key"))
        assertTrue(status.getString("message").isNotBlank())
    }
}

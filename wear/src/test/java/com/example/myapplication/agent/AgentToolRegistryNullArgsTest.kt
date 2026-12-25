package com.example.myapplication.agent

import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.provider.AlarmClock
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.tools.CalendarDraft
import com.example.myapplication.agent.tools.CalendarIntents
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentToolRegistryNullArgsTest {

    @Test fun timeArgumentBoundsAreVisibleToTheModel() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val registry = AgentToolRegistry(app, AgentPreferences(FakeSharedPreferences()))
        val definitions = registry.currentModelDefinitions(refreshRemote = false)
        fun field(tool: String, key: String) = definitions.single { it.name == tool }
            .parametersSchema.getJSONObject("properties").getJSONObject(key)
        fun bounds(field: JSONObject, min: Int, max: Int) {
            assertEquals("integer", field.getString("type"))
            assertEquals(min, field.optInt("minimum", -1))
            assertEquals(max, field.optInt("maximum", -1))
        }
        bounds(field("set_alarm", "hour"), 0, 23)
        bounds(field("set_alarm", "minute"), 0, 59)
        bounds(field("set_alarm", "repeatWeekdays").getJSONObject("items"), 1, 7)
        bounds(field("start_timer", "durationSeconds"), 1, 86400)
        bounds(field("create_calendar_event", "durationMinutes"), 1, 1440)
        bounds(field("create_calendar_event", "reminderMinutes"), 0, 10080)
    }

    @Test fun malformedTimeFieldsNeverLaunchTheClockOrCalendar() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val registry = AgentToolRegistry(app, AgentPreferences(FakeSharedPreferences()))
        val launches = mutableListOf<Intent>()
        registry.onLaunchIntent = { launches += it; null }
        val calendar = CalendarIntents.insertIntent(CalendarDraft("test", 0, 0, false, null, null, null))
        for (intent in listOf(Intent(AlarmClock.ACTION_SET_ALARM), Intent(AlarmClock.ACTION_SET_TIMER), calendar)) {
            shadowOf(app.packageManager).addResolveInfoForIntent(intent, ResolveInfo().apply {
                activityInfo = ActivityInfo().apply { packageName = "test.time" }
            })
        }
        suspend fun reject(name: String, args: String, expected: String) {
            val result = registry.executeTool(ToolCall("invalid-time", name, args))
            assertTrue("Unexpected launch for $args", result.isError)
            assertEquals(expected, JSONObject(result.output).getString("error_type"))
            assertTrue(launches.isEmpty())
        }
        for (bad in listOf("1.9", "4294967297", "\"1\"", "true")) {
            reject("start_timer", """{"durationSeconds":$bad,"duration":"5m"}""", "invalid_duration")
            reject("set_alarm", """{"hour":$bad,"minute":0}""", "invalid_alarm")
            reject("set_alarm", """{"hour":8,"minute":$bad}""", "invalid_alarm")
            reject("set_alarm", """{"hour":8,"minute":0,"repeatWeekdays":[2,$bad]}""", "invalid_alarm")
            for (field in listOf("durationMinutes", "reminderMinutes")) {
                reject("create_calendar_event", """{"title":"test","beginLocal":"2030-02-01 10:00","$field":$bad}""", "invalid_event")
            }
        }
        reject("set_alarm", """{"hour":8,"minute":0,"repeatWeekdays":1}""", "invalid_alarm")
        val valid = registry.executeTool(ToolCall("noon", "set_alarm", """{"hour":12.0,"minute":0}"""))
        assertFalse(valid.output, valid.isError)
        assertEquals(12, launches.single().getIntExtra(AlarmClock.EXTRA_HOUR, -1))
    }

    @Test fun calendarWithoutDateLinksCanStillOpenButMustNotClaimDateNavigation() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val info = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply { packageName = "com.google.android.calendar" }
        }
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CALENDAR)
        shadowOf(app.packageManager).addResolveInfoForIntent(main, info)
        val registry = AgentToolRegistry(app, AgentPreferences(FakeSharedPreferences()))
        val launched = mutableListOf<Intent>()
        registry.onLaunchIntent = { launched += it; null }
        val result = registry.executeTool(ToolCall("calendar", "calendar_view", """{"date":"2028-02-29"}"""))
        assertFalse(result.output, result.isError)
        assertEquals(Intent.ACTION_MAIN, launched.single().action)
        assertEquals("com.google.android.calendar", launched.single().`package`)
        val payload = JSONObject(result.output)
        assertFalse(payload.getBoolean("date_requested"))
        assertFalse(payload.getBoolean("verified"))
        assertEquals("2028-02-29", payload.getString("date"))
        val invalid = registry.executeTool(ToolCall("calendar", "calendar_view", """{"date":"2027-02-29"}"""))
        assertEquals(true, invalid.isError)
        assertEquals(1, launched.size)
    }

    @Test
    fun runShellAndStartTimerIgnoreJsonNullOptionalFields() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val shadow = shadowOf(context.packageManager)
        val info = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply { packageName = "com.google.android.deskclock" }
        }
        shadow.addResolveInfoForIntent(Intent(AlarmClock.ACTION_SET_TIMER), info)

        var recordedTimeoutMs = -1L
        var launchedTimerIntent: Intent? = null
        val prefs = AgentPreferences(FakeSharedPreferences()).apply {
            shellCommandTimeoutMs = 18_000L
            toolClockEnabled = true
        }
        val runner = PrivilegedCommandRunner { command, timeoutMs ->
            recordedTimeoutMs = timeoutMs
            ShellRun(command = command, exitCode = 0, stdout = "ok", stderr = "", backend = "DIRECT")
        }
        val registry = AgentToolRegistry(context, prefs, runner).apply {
            onLaunchIntent = { intent ->
                launchedTimerIntent = intent
                null
            }
        }

        val shellResult = registry.executeTool(
            ToolCall(id = "c1", name = "run_shell", arguments = """{"command":"echo hi","timeout":null}""")
        )
        assertFalse(shellResult.isError)
        assertEquals("JSON null timeout 不得被 optLong 当成 0 夹成 MIN_TIMEOUT_MS，必须回退到设置值", 18_000L, recordedTimeoutMs)

        val timerResult = registry.executeTool(
            ToolCall(id = "c2", name = "start_timer", arguments = """{"duration":"5m","durationSeconds":null}""")
        )
        assertFalse("JSON null durationSeconds 必须回退解析 duration=\"5m\": ${timerResult.output}", timerResult.isError)
        val payload = JSONObject(timerResult.output)
        assertEquals(300, payload.getInt("duration_seconds"))
        assertNotNull(launchedTimerIntent)
        assertEquals(300, launchedTimerIntent!!.getIntExtra(AlarmClock.EXTRA_LENGTH, -1))
    }
}

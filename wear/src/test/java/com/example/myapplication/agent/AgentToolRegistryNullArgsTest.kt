package com.example.myapplication.agent

import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.provider.AlarmClock
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentToolRegistryNullArgsTest {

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

package com.example.myapplication.agent.tools

import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.provider.AlarmClock
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.AgentToolRegistry
import com.example.myapplication.agent.FakeSharedPreferences
import com.example.myapplication.agent.ToolCall
import com.example.myapplication.agent.ToolResult
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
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

/**
 * set_alarm / start_timer 的端到端行为（Robolectric，走真实 executeTool 入口）。
 *
 * 三个必须钉住的点：
 * 1. 设备上没有时钟应用时**不许假成功**（模拟器实测就是空的）；
 * 2. 没有界面通道时回 ui_unavailable，而不是把 intent 丢进虚空；
 * 3. 成功回执里的 verified 恒为 false —— intent 只保证"已提交"，不保证时钟真的建了。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WearClockToolTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    private fun registry(prefs: FakeSharedPreferences = FakeSharedPreferences()) =
        AgentToolRegistry(context, AgentPreferences(prefs))

    private fun exec(registry: AgentToolRegistry, name: String, args: JSONObject): ToolResult =
        runBlocking { registry.executeTool(ToolCall(id = "c1", name = name, arguments = args.toString())) }

    private fun stubClockApp(packageName: String) {
        val shadow = shadowOf(context.packageManager)
        val info = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply { this.packageName = packageName }
        }
        shadow.addResolveInfoForIntent(Intent(AlarmClock.ACTION_SET_ALARM), info)
        shadow.addResolveInfoForIntent(Intent(AlarmClock.ACTION_SET_TIMER), info)
    }

    @Test
    fun bothToolsShowUpInTheDefinitionList() {
        val names = registry().getToolDefinitions().map { it.name }
        assertTrue("闹钟工具必须在清单里", WearClockPolicy.TOOL_SET_ALARM in names)
        assertTrue("倒计时工具必须在清单里", WearClockPolicy.TOOL_START_TIMER in names)
    }

    @Test
    fun switchingTheToggleOffRemovesBothTools() {
        val prefs = FakeSharedPreferences()
        AgentPreferences(prefs).toolClockEnabled = false
        val names = registry(prefs).getToolDefinitions().map { it.name }
        assertFalse("关掉开关后不许再把工具塞给模型", WearClockPolicy.TOOL_SET_ALARM in names)
        assertFalse(WearClockPolicy.TOOL_START_TIMER in names)
    }

    @Test
    fun outOfRangeAlarmFailsBeforeTouchingTheSystem() {
        val result = exec(registry(), WearClockPolicy.TOOL_SET_ALARM, JSONObject().apply {
            put("hour", 25)
            put("minute", 0)
        })
        assertTrue("越界必须算错误", result.isError)
        assertTrue(result.output.contains("invalid_alarm"))
    }

    @Test
    fun noClockAppMeansAnHonestError() {
        val result = exec(registry(), WearClockPolicy.TOOL_SET_ALARM, JSONObject().apply {
            put("hour", 7)
            put("minute", 30)
        })
        assertTrue("Robolectric 默认没有时钟应用", result.isError)
        assertTrue(result.output.contains("alarm_app_unavailable"))
    }

    @Test
    fun noLaunchChannelIsUiUnavailableNotSuccess() {
        stubClockApp("com.test.clock")
        val result = exec(registry(), WearClockPolicy.TOOL_SET_ALARM, JSONObject().apply {
            put("hour", 7)
            put("minute", 30)
        })
        assertTrue(result.isError)
        assertTrue("没有界面通道时不能假装派发成功", result.output.contains("ui_unavailable"))
    }

    @Test
    fun successCarriesPackageAndNeverClaimsVerified() {
        stubClockApp("com.test.clock")
        var launched: Intent? = null
        val registry = registry().apply { onLaunchIntent = { intent -> launched = intent; null } }
        val result = exec(registry, WearClockPolicy.TOOL_SET_ALARM, JSONObject().apply {
            put("hour", 7)
            put("minute", 30)
            put("label", "起床")
            put("repeatWeekdays", JSONArray(listOf(1, 2)))
        })
        assertFalse("成功不该被标成错误: " + result.output, result.isError)
        val json = JSONObject(result.output)
        assertEquals("success", json.optString("status"))
        assertEquals("com.test.clock", json.optString("target_package"))
        assertEquals("intent 只是提交，不许声称已验证", false, json.optBoolean("verified", true))
        assertTrue(json.optString("summary").contains("07:30"))
        assertNotNull("必须真的调用过派发通道", launched)
        assertEquals("com.test.clock", launched!!.`package`)
    }

    @Test
    fun timerFromNaturalLanguageDurationWorksAndGarbageIsRejected() {
        stubClockApp("com.test.clock")
        var launched: Intent? = null
        val registry = registry().apply { onLaunchIntent = { intent -> launched = intent; null } }
        val ok = exec(registry, WearClockPolicy.TOOL_START_TIMER, JSONObject().apply {
            put("duration", "5 分钟")
        })
        assertFalse(ok.output, ok.isError)
        assertEquals(300, launched!!.getIntExtra(AlarmClock.EXTRA_LENGTH, -1))

        val bad = exec(registry, WearClockPolicy.TOOL_START_TIMER, JSONObject().apply {
            put("duration", "abc")
        })
        assertTrue(bad.isError)
        assertTrue(bad.output.contains("invalid_duration"))
    }

    @Test
    fun timerRejectsPartialOrOverflowingDurationsBeforeLaunch() {
        stubClockApp("com.test.clock")
        val launches = mutableListOf<Intent>()
        val registry = registry().apply { onLaunchIntent = { intent -> launches += intent; null } }
        fun timer(duration: String) = exec(registry, WearClockPolicy.TOOL_START_TIMER,
            JSONObject().put("duration", duration))

        for (invalid in listOf("1.5h", "1h30", "1天5分钟", "24h1s", "4611686018427387904m1s")) {
            val result = timer(invalid)
            assertTrue("错误时长 $invalid 不得启动倒计时，实际回执 ${result.output}", result.isError)
            assertEquals("invalid_duration", JSONObject(result.output).getString("error_type"))
            assertTrue("拒绝后不应发出系统请求", launches.isEmpty())
        }

        val valid = timer("23h59m60s")
        assertFalse(valid.output, valid.isError)
        assertEquals(86_400, launches.single().getIntExtra(AlarmClock.EXTRA_LENGTH, -1))
    }

    @Test
    fun launchFailureIsReportedWithItsOriginalText() {
        stubClockApp("com.test.clock")
        val registry = registry().apply { onLaunchIntent = { "SecurityException: denied" } }
        val result = exec(registry, WearClockPolicy.TOOL_SET_ALARM, JSONObject().apply {
            put("hour", 7)
            put("minute", 30)
        })
        assertTrue(result.isError)
        assertTrue("原始异常要带回去，别变成一句执行失败", result.output.contains("SecurityException: denied"))
    }
}
package com.example.myapplication.agent.tools

import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.provider.CalendarContract
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.AgentToolRegistry
import com.example.myapplication.agent.FakeSharedPreferences
import com.example.myapplication.agent.ToolTurnReceipts
import com.example.myapplication.agent.ToolCall
import com.example.myapplication.agent.ToolResult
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

/**
 * create_calendar_event：本机没有可直写的日历库，交付方式只能是"打开日历新建界面并预填"。
 *
 * 关键断言是**回执不许说成功**：用户在日历里点保存之前什么都没落库，
 * 写成 success 会让模型对用户说"已经建好了"。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CalendarEventToolTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    private fun registry(prefs: FakeSharedPreferences = FakeSharedPreferences()) =
        AgentToolRegistry(context, AgentPreferences(prefs))

    private fun exec(registry: AgentToolRegistry, args: JSONObject): ToolResult =
        runBlocking {
            registry.executeTool(
                ToolCall(id = "c1", name = CalendarPolicy.TOOL_CREATE_EVENT, arguments = args.toString()),
            )
        }

    private fun stubCalendarApp(packageName: String) {
        val info = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply { this.packageName = packageName }
        }
        // 测试表同时支持 MIME 和 URI + MIME，独立注册两种入口并检查最终派发内容。
        val shadow = shadowOf(context.packageManager)
        val mime = "vnd.android.cursor.dir/event"
        shadow.addResolveInfoForIntent(Intent(Intent.ACTION_INSERT).setType(mime), info)
        shadow.addResolveInfoForIntent(
            Intent(Intent.ACTION_INSERT).setDataAndType(CalendarContract.Events.CONTENT_URI, mime), info,
        )
    }

    private fun okArgs() = JSONObject().apply {
        put("title", "评审")
        put("beginLocal", "2026-12-12 09:30")
        put("durationMinutes", 45)
        put("location", "线上")
    }

    @Test
    fun toolIsListedAndGoesAwayWhenTheToggleIsOff() {
        val names = registry().getToolDefinitions().map { it.name }
        assertTrue(CalendarPolicy.TOOL_CREATE_EVENT in names)

        val prefs = FakeSharedPreferences()
        AgentPreferences(prefs).toolCalendarEnabled = false
        val off = registry(prefs).getToolDefinitions().map { it.name }
        assertFalse("关掉开关后不许再把日程工具塞给模型", CalendarPolicy.TOOL_CREATE_EVENT in off)
    }

    @Test
    fun invalidDraftFailsBeforeTouchingAnyApp() {
        val bad = okArgs().apply { put("beginLocal", "明天九点") }
        val result = exec(registry(), bad)
        assertTrue(result.isError)
        assertTrue(result.output.contains("invalid_event"))
    }

    @Test
    fun noCalendarAppIsAnHonestError() {
        val result = exec(registry(), okArgs())
        assertTrue(result.isError)
        assertTrue(result.output.contains("calendar_app_unavailable"))
    }

    @Test
    fun requestedRemindersMustBeSetManuallyInTheCalendarApp() {
        stubCalendarApp("com.test.calendar")
        val launches = mutableListOf<Intent>()
        val registry = registry().apply { onLaunchIntent = { intent -> launches += intent; null } }
        for (minutes in listOf(0, 15)) {
            val result = exec(registry, okArgs().put("reminderMinutes", minutes))
            assertFalse(result.output, result.isError)
            val json = JSONObject(result.output)
            assertEquals("needs_user_confirmation", json.getString("status"))
            assertFalse(json.getBoolean("verified"))
            assertFalse(json.getBoolean("reminder_applied"))
            val summary = json.getString("summary")
            assertTrue(summary, "手动" in summary && "提醒" in summary && "确认保存" in summary)
        }
        assertEquals(2, launches.size)
    }

    @Test
    fun successOpensTheUiAndNeverClaimsTheEventExists() {
        stubCalendarApp("com.test.calendar")
        var launched: Intent? = null
        val registry = registry().apply { onLaunchIntent = { intent -> launched = intent; null } }
        val result = exec(registry, okArgs())
        assertFalse(result.output, result.isError)
        val json = JSONObject(result.output)
        assertEquals("needs_user_confirmation", json.optString("status"))
        assertEquals("intent_ui", json.optString("delivery"))
        assertEquals("com.test.calendar", json.optString("target_package"))
        assertEquals(false, json.optBoolean("verified", true))
        assertEquals("评审", json.optString("title"))
        assertTrue(json.optString("summary").contains("确认保存"))
        assertFalse(json.getString("summary").contains("提醒"))

        assertNotNull("必须真的派发过 intent", launched)
        assertEquals(Intent.ACTION_INSERT, launched!!.action)
        assertEquals(CalendarContract.Events.CONTENT_URI, launched!!.data)
        assertEquals("vnd.android.cursor.dir/event", launched!!.type)
        assertEquals("评审", launched!!.getStringExtra(CalendarContract.Events.TITLE))
        assertEquals("线上", launched!!.getStringExtra(CalendarContract.Events.EVENT_LOCATION))
        assertEquals(45L * 60_000L, launched!!.getLongExtra(CalendarContract.EXTRA_EVENT_END_TIME, 0L) - launched!!.getLongExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, 0L))
    }

    @Test
    fun realCalendarToolReceiptAndOpenedIntermediateStayUnconfirmed() {
        stubCalendarApp("com.test.calendar")
        val registry = registry().apply { onLaunchIntent = { null } }
        val actualCalendarResult = exec(registry, okArgs())
        assertFalse(actualCalendarResult.output, actualCalendarResult.isError)

        val receipts = ToolTurnReceipts()
        assertEquals(
            ToolTurnReceipts.Outcome.UNKNOWN,
            receipts.receipt(actualCalendarResult),
        )

        val openedResponse = JSONObject(actualCalendarResult.output)
            .put("status", "opened")
            .toString()
        assertEquals(
            ToolTurnReceipts.Outcome.UNKNOWN,
            receipts.receipt(actualCalendarResult.copy(output = openedResponse)),
        )

        val summary = checkNotNull(receipts.incompleteSummary())
        assertTrue(summary.contains("结果未确认 2"))
        assertFalse(summary.contains("工具报告成功"))
    }
}

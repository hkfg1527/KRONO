package com.example.myapplication.presentation.ui.settings

import android.app.Application
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.toolbox.ReminderNotificationReadiness
import com.example.myapplication.agent.toolbox.ReminderReceiver
import com.example.myapplication.agent.toolbox.ReminderRepeat
import com.example.myapplication.agent.toolbox.ReminderStatus
import com.example.myapplication.agent.toolbox.ReminderStore
import com.example.myapplication.presentation.ui.theme.WearMaterialTheme
import com.example.myapplication.readProjectFile
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w233dp-h233dp-round-mdpi")
class RemindersPageRepeatPauseTest {
    @get:Rule val compose = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<Application>()

    private fun healthyReadiness() = ReminderNotificationReadiness(
        postNotificationsGranted = true,
        appNotificationsEnabled = true,
        channelExists = true,
        channelImportance = "high",
        notificationsReady = true,
        exactAlarmAllowed = true,
    )

    private fun futureDueMs(offsetMs: Long = 2 * 60 * 60 * 1000L): Long =
        System.currentTimeMillis() + offsetMs

    private fun scrollListTo(text: String, substring: Boolean = false) {
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(text, substring = substring))
        compose.waitForIdle()
    }

    private fun waitForStoreAndUiText(
        uiText: String,
        substring: Boolean = false,
        storeCheck: () -> Boolean,
    ) {
        compose.waitUntil(timeoutMillis = 5_000) { storeCheck() }
        compose.waitUntil(timeoutMillis = 5_000) {
            if (compose.onAllNodesWithText(uiText, substring = substring).fetchSemanticsNodes().isNotEmpty()) {
                true
            } else {
                runCatching {
                    compose.onNode(hasScrollAction()).performScrollToNode(hasText(uiText, substring = substring))
                }
                compose.onAllNodesWithText(uiText, substring = substring).fetchSemanticsNodes().isNotEmpty()
            }
        }
    }

    @Test
    fun parseReminderStatusSummaryParsesPausedAndRecurringCountsAndDefaultsLegacyJson() {
        val summaryWithRecurringAndPaused = JSONObject().apply {
            put("status", "ok")
            put("scheduled_count", 4)
            put("fired_count", 1)
            put("missed_count", 0)
            put("missed_no_permission_count", 1)
            put("pending_reconciliation_count", 0)
            put("paused_count", 2)
            put("recurring_count", 3)
        }
        val parsed = parseReminderStatusSummary(summaryWithRecurringAndPaused)
        assertFalse(parsed.unavailable)
        assertEquals(2, parsed.paused)
        assertEquals(3, parsed.recurring)

        val legacySummary = JSONObject().apply {
            put("status", "ok")
            put("scheduled_count", 2)
            put("fired_count", 0)
            put("missed_count", 0)
            put("missed_no_permission_count", 0)
            put("pending_reconciliation_count", 0)
        }
        val legacyParsed = parseReminderStatusSummary(legacySummary)
        assertFalse(legacyParsed.unavailable)
        assertEquals(0, legacyParsed.paused)
        assertEquals(0, legacyParsed.recurring)

        val negativeSummary = JSONObject().apply {
            put("status", "ok")
            put("paused_count", -3)
            put("recurring_count", -1)
        }
        val clamped = parseReminderStatusSummary(negativeSummary)
        assertEquals(0, clamped.paused)
        assertEquals(0, clamped.recurring)

        val errorSummary = parseReminderStatusSummary(
            JSONObject().apply {
                put("status", "error")
                put("error_type", "storage_unavailable")
            },
        )
        assertTrue(errorSummary.unavailable)
        assertEquals(0, errorSummary.paused)
        assertEquals(0, errorSummary.recurring)
    }

    @Test
    fun reminderItemUiMapsRepeatAndPausedFlagsAndMutualActionRules() {
        val listJson = JSONObject().apply {
            put("status", "success")
            put(
                "items",
                JSONArray().apply {
                    put(
                        JSONObject().apply {
                            put("id", "active-daily")
                            put("title", "Daily Active")
                            put("status", ReminderStatus.SCHEDULED.wire)
                            put("due_at_ms", 2_000L)
                            put("due_local", "2026-12-26T09:00:00")
                            put("zone", "UTC")
                            put("repeat", ReminderRepeat.DAILY.wire)
                            put("paused", false)
                        },
                    )
                    put(
                        JSONObject().apply {
                            put("id", "paused-weekdays")
                            put("title", "Weekdays Paused")
                            put("status", ReminderStatus.SCHEDULED.wire)
                            put("due_at_ms", 3_000L)
                            put("due_local", "2026-12-26T10:00:00")
                            put("zone", "UTC")
                            put("repeat", ReminderRepeat.WEEKDAYS.wire)
                            put("paused", true)
                            put("delivery_mode", ReminderStore.MODE_PAUSED)
                        },
                    )
                    put(
                        JSONObject().apply {
                            put("id", "legacy-once")
                            put("title", "Legacy Once")
                            put("status", ReminderStatus.SCHEDULED.wire)
                            put("due_at_ms", 4_000L)
                            put("due_local", "2026-12-26T11:00:00")
                            put("zone", "UTC")
                            put("repeat", "invalid_rule")
                        },
                    )
                    put(
                        JSONObject().apply {
                            put("id", "fired-paused-flag")
                            put("title", "Fired Weird")
                            put("status", ReminderStatus.FIRED.wire)
                            put("due_at_ms", 1_000L)
                            put("due_local", "2026-12-26T08:00:00")
                            put("zone", "UTC")
                            put("repeat", ReminderRepeat.WEEKLY.wire)
                            put("paused", true)
                        },
                    )
                    put(
                        JSONObject().apply {
                            put("id", "cancelled-weekly")
                            put("title", "Cancelled Weekly")
                            put("status", ReminderStatus.CANCELLED.wire)
                            put("due_at_ms", 500L)
                            put("due_local", "2026-12-26T07:00:00")
                            put("zone", "UTC")
                            put("repeat", ReminderRepeat.WEEKLY.wire)
                            put("paused", false)
                        },
                    )
                },
            )
        }

        val state = parseReminderListJson(listJson, healthyReadiness(), emptyList())
        val active = state.scheduled.first { it.id == "active-daily" }
        assertEquals(ReminderRepeat.DAILY, active.repeat)
        assertFalse(active.paused)
        assertTrue(active.canPause)
        assertFalse(active.canResume)
        assertTrue(active.canCancel)
        assertFalse(active.canSnooze)
        assertTrue(active.canEditRepeat)

        val paused = state.scheduled.first { it.id == "paused-weekdays" }
        assertEquals(ReminderRepeat.WEEKDAYS, paused.repeat)
        assertTrue(paused.paused)
        assertFalse(paused.canPause)
        assertTrue(paused.canResume)
        assertTrue(paused.canCancel)
        assertFalse(paused.canSnooze)
        assertTrue(paused.canEditRepeat)

        val legacy = state.scheduled.first { it.id == "legacy-once" }
        assertEquals(ReminderRepeat.ONCE, legacy.repeat)
        assertFalse(legacy.paused)
        assertTrue(legacy.canPause)
        assertFalse(legacy.canResume)

        val fired = state.actionableHistory.first { it.id == "fired-paused-flag" }
        assertEquals(ReminderRepeat.WEEKLY, fired.repeat)
        assertTrue(fired.paused)
        assertFalse(fired.canPause)
        assertFalse(fired.canResume)
        assertFalse(fired.canCancel)
        assertTrue(fired.canSnooze)
        assertFalse(fired.canEditRepeat)

        val cancelled = state.otherHistory.first { it.id == "cancelled-weekly" }
        assertEquals(ReminderRepeat.WEEKLY, cancelled.repeat)
        assertFalse(cancelled.canPause)
        assertFalse(cancelled.canResume)
        assertFalse(cancelled.canCancel)
        assertFalse(cancelled.canSnooze)
        assertFalse(cancelled.canEditRepeat)

        assertEquals(ReminderRepeat.DAILY, nextReminderRepeat(ReminderRepeat.ONCE))
        assertEquals(ReminderRepeat.WEEKDAYS, nextReminderRepeat(ReminderRepeat.DAILY))
        assertEquals(ReminderRepeat.WEEKLY, nextReminderRepeat(ReminderRepeat.WEEKDAYS))
        assertEquals(ReminderRepeat.ONCE, nextReminderRepeat(ReminderRepeat.WEEKLY))

        assertEquals("单次", reminderRepeatLabel(ReminderRepeat.ONCE, isZh = true))
        assertEquals("每天", reminderRepeatLabel(ReminderRepeat.DAILY, isZh = true))
        assertEquals("工作日", reminderRepeatLabel(ReminderRepeat.WEEKDAYS, isZh = true))
        assertEquals("每周", reminderRepeatLabel(ReminderRepeat.WEEKLY, isZh = true))
        assertEquals("Once", reminderRepeatLabel(ReminderRepeat.ONCE, isZh = false))
        assertEquals("Daily", reminderRepeatLabel(ReminderRepeat.DAILY, isZh = false))
        assertEquals("Weekdays", reminderRepeatLabel(ReminderRepeat.WEEKDAYS, isZh = false))
        assertEquals("Weekly", reminderRepeatLabel(ReminderRepeat.WEEKLY, isZh = false))

        val pausedAction = parseReminderActionMessage(
            JSONObject().apply {
                put("status", ReminderStore.MODE_PAUSED)
                put("message", "已暂停提醒")
            },
            fallbackSuccess = "fallback-paused",
        )
        assertTrue(pausedAction.succeeded)
        assertEquals("已暂停提醒", pausedAction.message)

        val pastDueError = parseReminderActionMessage(
            JSONObject().apply {
                put("status", "error")
                put("error_type", "past_due_time")
                put("message", "提醒时间已过，请先修改时间后再恢复")
            },
            fallbackSuccess = "fallback",
        )
        assertFalse(pastDueError.succeeded)
        assertEquals("past_due_time", pastDueError.errorType)
    }

    @Test
    fun clickingPauseCallsRealStorePauseAndShowsPausedStatusWithResume() {
        val store = ReminderReceiver.createReminderStore(app)
        val created = store.add(
            title = "喝水提醒",
            dueAtMs = futureDueMs(),
            zoneId = "UTC",
            repeat = ReminderRepeat.DAILY.wire,
        )
        val id = created.getString("id")

        compose.setContent { WearMaterialTheme { RemindersPage(onBack = {}) } }
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText("待触发 1", substring = true).fetchSemanticsNodes().isNotEmpty()
        }

        scrollListTo("喝水提醒")
        compose.onNodeWithText("每天").performScrollTo().assertExists()
        compose.onNodeWithText("暂停").performScrollTo().performClick()

        waitForStoreAndUiText(uiText = "恢复") {
            store.statusSummary(id).optJSONObject("reminder")?.optBoolean("paused") == true
        }
        compose.onNodeWithText("已暂停").performScrollTo().assertExists()
        compose.onAllNodesWithText("暂停").assertCountEquals(0)
        assertEquals(1, store.statusSummary().getInt("paused_count"))
        assertEquals(1, store.statusSummary().getInt("recurring_count"))
        scrollListTo("重复 1 · 已暂停 1", substring = true)
        compose.onNodeWithText("重复 1 · 已暂停 1", substring = true).assertExists()
    }

    @Test
    fun clickingResumeCallsRealStoreResumeAndReEnablesPause() {
        val store = ReminderReceiver.createReminderStore(app)
        val created = store.add(
            title = "拉伸提醒",
            dueAtMs = futureDueMs(),
            zoneId = "UTC",
            repeat = ReminderRepeat.WEEKDAYS.wire,
        )
        val id = created.getString("id")
        assertEquals(ReminderStore.MODE_PAUSED, store.pause(id).getString("status"))

        compose.setContent { WearMaterialTheme { RemindersPage(onBack = {}) } }
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText("待触发 1", substring = true).fetchSemanticsNodes().isNotEmpty()
        }

        scrollListTo("拉伸提醒")
        compose.onNodeWithText("已暂停").performScrollTo().assertExists()
        compose.onAllNodesWithText("暂停").assertCountEquals(0)
        compose.onNodeWithText("恢复").performScrollTo().performClick()

        waitForStoreAndUiText(uiText = "暂停") {
            store.statusSummary(id).optJSONObject("reminder")?.optBoolean("paused") == false
        }
        compose.onAllNodesWithText("恢复").assertCountEquals(0)
        assertEquals(0, store.statusSummary().getInt("paused_count"))
        assertEquals(1, store.statusSummary().getInt("recurring_count"))
        scrollListTo("重复 1 · 已暂停 0", substring = true)
        compose.onNodeWithText("重复 1 · 已暂停 0", substring = true).assertExists()
    }

    @Test
    fun changingRepeatRulePersistsThroughRealStoreAndSurvivesReload() {
        val store = ReminderReceiver.createReminderStore(app)
        val dueMs = futureDueMs(3 * 60 * 60 * 1000L)
        val created = store.add(
            title = "晨间打卡",
            dueAtMs = dueMs,
            zoneId = "Asia/Shanghai",
            repeat = ReminderRepeat.ONCE.wire,
        )
        val id = created.getString("id")

        compose.setContent { WearMaterialTheme { RemindersPage(onBack = {}) } }
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText("待触发 1", substring = true).fetchSemanticsNodes().isNotEmpty()
        }

        scrollListTo("晨间打卡")
        compose.onNodeWithText("重复：单次").performScrollTo().performClick()
        waitForStoreAndUiText(uiText = "重复：每天") {
            store.statusSummary(id).optJSONObject("reminder")?.optString("repeat") == ReminderRepeat.DAILY.wire
        }
        compose.onNodeWithText("每天").performScrollTo().assertExists()

        compose.onNodeWithText("重复：每天").performScrollTo().performClick()
        waitForStoreAndUiText(uiText = "重复：工作日") {
            store.statusSummary(id).optJSONObject("reminder")?.optString("repeat") == ReminderRepeat.WEEKDAYS.wire
        }
        compose.onNodeWithText("工作日").performScrollTo().assertExists()

        scrollListTo("刷新")
        compose.onNodeWithText("刷新").performScrollTo().performClick()
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText("刷新").fetchSemanticsNodes().isNotEmpty()
        }

        val reloadedItem = ReminderReceiver.createReminderStore(app)
            .list(includeHistory = true)
            .getJSONArray("items")
            .getJSONObject(0)
        assertEquals(id, reloadedItem.getString("id"))
        assertEquals("晨间打卡", reloadedItem.getString("title"))
        assertEquals(dueMs, reloadedItem.getLong("due_at_ms"))
        assertEquals("Asia/Shanghai", reloadedItem.getString("zone"))
        assertEquals(ReminderRepeat.WEEKDAYS.wire, reloadedItem.getString("repeat"))

        scrollListTo("重复 1 · 已暂停 0", substring = true)
        compose.onNodeWithText("重复 1 · 已暂停 0", substring = true).assertExists()
        scrollListTo("晨间打卡")
        compose.onNodeWithText("重复：工作日").performScrollTo().assertExists()
    }

    @Test
    fun remindersPageSourceGuardRejectsCustomDrawingAndRawModifiers() {
        val source = readProjectFile(
            "src/main/java/com/example/myapplication/presentation/ui/settings/RemindersPage.kt",
        )
            .replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
            .replace(Regex("//[^\\n]*"), " ")

        assertFalse("RemindersPage must not use raw .clickable()", source.contains(".clickable("))
        assertFalse("RemindersPage must not use raw .background()", source.contains(".background("))
        assertFalse("RemindersPage must not use raw .border()", source.contains(".border("))
        assertFalse("RemindersPage must not use raw Canvas()", source.contains("Canvas("))
        assertFalse("RemindersPage must not use Wear.Palette.Border", source.contains("Wear.Palette.Border"))
    }
}

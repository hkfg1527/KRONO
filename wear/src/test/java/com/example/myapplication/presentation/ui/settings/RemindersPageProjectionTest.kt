package com.example.myapplication.presentation.ui.settings

import com.example.myapplication.agent.toolbox.ReminderNotificationReadiness
import com.example.myapplication.agent.toolbox.ReminderReconciliation
import com.example.myapplication.agent.toolbox.ReminderStatus
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RemindersPageProjectionTest {

    private fun healthyReadiness() = ReminderNotificationReadiness(
        postNotificationsGranted = true,
        appNotificationsEnabled = true,
        channelExists = true,
        channelImportance = "high",
        notificationsReady = true,
        exactAlarmAllowed = true,
    )

    private fun itemJson(
        id: String,
        title: String,
        status: String,
        dueAtMs: Long,
        updatedAtMs: Long = dueAtMs,
        deliveryMode: String = "exact",
        deliveryGuaranteed: Boolean = true,
        revision: Int = 1,
    ) = JSONObject().apply {
        put("id", id)
        put("title", title)
        put("status", status)
        put("due_at_ms", dueAtMs)
        put("due_local", "2026-12-25T10:00:00")
        put("zone", "UTC")
        put("revision", revision)
        put("delivery_mode", deliveryMode)
        put("delivery_guaranteed", deliveryGuaranteed)
        put("updated_at_ms", updatedAtMs)
    }

    @Test
    fun parseReminderListGroupsStatusesAndGatesActionsCorrectly() {
        val listJson = JSONObject().apply {
            put("status", "success")
            put("count", 5)
            put(
                "items",
                JSONArray().apply {
                    put(itemJson("s2", "Later", "scheduled", dueAtMs = 3_000L, deliveryMode = "inexact", deliveryGuaranteed = false))
                    put(itemJson("s1", "Soon", "scheduled", dueAtMs = 1_000L, deliveryMode = "exact", deliveryGuaranteed = true))
                    put(itemJson("f1", "Fired", "fired", dueAtMs = 500L))
                    put(itemJson("m1", "Missed", "missed", dueAtMs = 900L))
                    put(itemJson("c1", "Cancelled", "cancelled", dueAtMs = 400L, updatedAtMs = 2_000L))
                    put(itemJson("np1", "Denied", "missed_no_permission", dueAtMs = 600L, updatedAtMs = 4_000L))
                },
            )
        }

        val state = parseReminderListJson(listJson, healthyReadiness(), emptyList())

        assertFalse(state.loadError)
        assertFalse(state.hasReadinessWarning)
        assertFalse(state.isEmpty)
        assertEquals(listOf("s1", "s2"), state.scheduled.map { it.id })
        assertTrue(state.scheduled.all { it.canCancel && !it.canSnooze })
        assertEquals(listOf("m1", "f1"), state.actionableHistory.map { it.id })
        assertTrue(state.actionableHistory.all { it.canSnooze && !it.canCancel })
        assertEquals(listOf("np1", "c1"), state.otherHistory.map { it.id })
        assertTrue(state.otherHistory.all { !it.canCancel && !it.canSnooze })
    }

    @Test
    fun parseReminderListExposesReadinessDegradationAndReconciliations() {
        val emptyOk = JSONObject().apply {
            put("status", "success")
            put("count", 0)
            put("items", JSONArray())
        }

        val healthy = parseReminderListJson(emptyOk, healthyReadiness(), emptyList())
        assertTrue(healthy.isEmpty)
        assertTrue(healthy.readinessIssues.isEmpty())
        assertEquals(0, healthy.reconciliationCount)
        assertFalse(healthy.hasReadinessWarning)

        val degraded = ReminderNotificationReadiness(
            postNotificationsGranted = false,
            appNotificationsEnabled = false,
            channelExists = true,
            channelImportance = "none",
            notificationsReady = false,
            exactAlarmAllowed = false,
        )
        val markers = listOf(
            ReminderReconciliation("cancel:r1", "cancel", "r1", 1, 100L),
            ReminderReconciliation("snooze:r2:300000", "snooze", "r2", 2, 200L),
        )
        val degradedState = parseReminderListJson(emptyOk, degraded, markers)
        assertTrue(degradedState.hasReadinessWarning)
        assertEquals(2, degradedState.reconciliationCount)
        assertEquals(
            listOf(
                ReminderReadinessIssue.POST_NOTIFICATIONS_MISSING,
                ReminderReadinessIssue.APP_NOTIFICATIONS_DISABLED,
                ReminderReadinessIssue.CHANNEL_MUTED,
                ReminderReadinessIssue.EXACT_ALARM_DISALLOWED,
            ),
            degradedState.readinessIssues,
        )

        val genericUnavailable = ReminderNotificationReadiness(
            postNotificationsGranted = true,
            appNotificationsEnabled = true,
            channelExists = true,
            channelImportance = "high",
            notificationsReady = false,
            exactAlarmAllowed = true,
        )
        val fallbackState = parseReminderListJson(emptyOk, genericUnavailable, emptyList())
        assertEquals(listOf(ReminderReadinessIssue.NOTIFICATIONS_NOT_READY), fallbackState.readinessIssues)
    }

    @Test
    fun parseReminderListRejectsErrorPayloadAndMissingItemsWithoutFakingEmpty() {
        val errorJson = JSONObject().apply {
            put("status", "error")
            put("error_type", "invalid_zone")
            put("message", "无效时区")
        }
        val errorState = parseReminderListJson(errorJson, healthyReadiness(), emptyList())
        assertTrue(errorState.loadError)
        assertFalse(errorState.isEmpty)
        assertEquals("无效时区", errorState.loadErrorMessage)

        val missingItemsJson = JSONObject().apply {
            put("status", "success")
            put("count", 1)
        }
        val missingState = parseReminderListJson(missingItemsJson, healthyReadiness(), emptyList())
        assertTrue(missingState.loadError)
        assertFalse(missingState.isEmpty)
    }

    @Test
    fun parseReminderListSkipsMalformedEntriesInsteadOfTreatingThemAsCancellable() {
        val listJson = JSONObject().apply {
            put("status", "success")
            put(
                "items",
                JSONArray().apply {
                    put(itemJson("", "No id", "scheduled", dueAtMs = 1_000L))
                    put(itemJson("bad-status", "Unknown", "corrupted", dueAtMs = 2_000L))
                    put(itemJson("ok-1", "Valid", ReminderStatus.SCHEDULED.wire, dueAtMs = 3_000L))
                },
            )
        }

        val state = parseReminderListJson(listJson, healthyReadiness(), emptyList())
        assertFalse(state.loadError)
        assertEquals(listOf("ok-1"), state.scheduled.map { it.id })
        assertTrue(state.actionableHistory.isEmpty())
        assertTrue(state.otherHistory.isEmpty())
    }

    @Test
    fun parseReminderActionMessageHandlesCancelSnoozeErrorsAndReconciliationSafely() {
        val cancelledWithMsg = parseReminderActionMessage(
            JSONObject().apply {
                put("status", "cancelled")
                put("message", "已取消提醒")
            },
            fallbackSuccess = "fallback-cancel",
        )
        assertTrue(cancelledWithMsg.succeeded)
        assertEquals("已取消提醒", cancelledWithMsg.message)
        assertNull(cancelledWithMsg.errorType)

        val snoozedBlankMsg = parseReminderActionMessage(
            JSONObject().apply { put("status", "scheduled") },
            fallbackSuccess = "fallback-snooze",
        )
        assertTrue(snoozedBlankMsg.succeeded)
        assertEquals("fallback-snooze", snoozedBlankMsg.message)

        val stateError = parseReminderActionMessage(
            JSONObject().apply {
                put("status", "error")
                put("error_type", "invalid_state")
                put("message", "只能取消尚未触发的提醒")
            },
            fallbackSuccess = "fallback",
        )
        assertFalse(stateError.succeeded)
        assertFalse(stateError.requiresReconciliation)
        assertEquals("invalid_state", stateError.errorType)
        assertEquals("只能取消尚未触发的提醒", stateError.message)

        val reconciliation = parseReminderActionMessage(
            JSONObject().apply {
                put("status", "error")
                put("error_type", "reconciliation_required")
                put("reconciliation_key", "cancel:secret-op-key")
                put("message", "提醒操作的持久回执未确认，请检查后再处理。")
            },
            fallbackSuccess = "fallback",
        )
        assertFalse(reconciliation.succeeded)
        assertTrue(reconciliation.requiresReconciliation)
        assertEquals("reconciliation_required", reconciliation.errorType)
        assertFalse(reconciliation.message.contains("secret-op-key"))

        val contradictory = parseReminderActionMessage(
            JSONObject().apply {
                put("status", "scheduled")
                put("error_type", "invalid_snooze")
                put("message", "bad delay")
            },
            fallbackSuccess = "fallback",
        )
        assertFalse(contradictory.succeeded)
        assertEquals("invalid_snooze", contradictory.errorType)

        val unknown = parseReminderActionMessage(
            JSONObject().apply { put("status", "pending") },
            fallbackSuccess = "fallback",
        )
        assertFalse(unknown.succeeded)
        assertEquals("pending", unknown.errorType)
    }

    @Test
    fun parseReminderStatusSummaryHandlesCountsAndUnavailableError() {
        val summaryJson = JSONObject().apply {
            put("status", "ok")
            put("scheduled_count", 3)
            put("fired_count", 2)
            put("missed_count", 1)
            put("missed_no_permission_count", 4)
            put("pending_reconciliation_count", 5)
        }
        val counts = parseReminderStatusSummary(summaryJson)
        assertFalse(counts.unavailable)
        assertEquals(3, counts.scheduled)
        assertEquals(2, counts.fired)
        assertEquals(5, counts.totalMissed)
        assertEquals(5, counts.pendingReconciliation)

        val listWithSummary = parseReminderListJson(
            JSONObject().apply {
                put("status", "success")
                put("items", JSONArray())
            },
            healthyReadiness(),
            emptyList(),
            statusSummary = summaryJson,
        )
        assertEquals(counts, listWithSummary.statusCounts)

        val errorSummary = parseReminderStatusSummary(
            JSONObject().apply {
                put("status", "error")
                put("error_type", "storage_unavailable")
            },
        )
        assertTrue(errorSummary.unavailable)
    }

    @Test
    fun reminderReadinessActionsMapAndDeduplicateMissingPermissions() {
        assertEquals(emptyList<ReminderReadinessAction>(), reminderReadinessActions(emptyList()))
        assertEquals(
            listOf(ReminderReadinessAction.OPEN_APP_NOTIFICATIONS),
            reminderReadinessActions(
                listOf(
                    ReminderReadinessIssue.POST_NOTIFICATIONS_MISSING,
                    ReminderReadinessIssue.APP_NOTIFICATIONS_DISABLED,
                    ReminderReadinessIssue.NOTIFICATIONS_NOT_READY,
                ),
            ),
        )
        assertEquals(
            listOf(
                ReminderReadinessAction.OPEN_APP_NOTIFICATIONS,
                ReminderReadinessAction.OPEN_CHANNEL_SETTINGS,
                ReminderReadinessAction.REQUEST_EXACT_ALARM,
            ),
            reminderReadinessActions(
                listOf(
                    ReminderReadinessIssue.POST_NOTIFICATIONS_MISSING,
                    ReminderReadinessIssue.CHANNEL_MUTED,
                    ReminderReadinessIssue.EXACT_ALARM_DISALLOWED,
                ),
            ),
        )
    }
}

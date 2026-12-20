package com.example.myapplication.agent.toolbox

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReminderStoreTest {

    private class RecordingScheduler(
        var outcome: ScheduleOutcome = ScheduleOutcome.EXACT
    ) : ReminderScheduler {
        val scheduled = mutableListOf<ReminderRecord>()
        val cancelled = mutableListOf<String>()

        override fun schedule(record: ReminderRecord): ScheduleOutcome {
            scheduled += record
            return outcome
        }

        override fun cancel(id: String) {
            cancelled += id
        }
    }

    private class RecordingNotifier : ReminderNotifier {
        val notified = mutableListOf<ReminderRecord>()
        override fun notify(record: ReminderRecord): Boolean {
            notified += record
            return true
        }
    }

    @Test
    fun duplicateUpdateCancelAndStaleTriggersRespectRevisionsAndClock() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("test_reminders_1", Application.MODE_PRIVATE).apply {
            edit().clear().commit()
        }
        val baseMs = Instant.parse("2026-12-19T15:55:00Z").toEpochMilli() // 23:55 Asia/Shanghai
        val now = AtomicLong(baseMs)
        val scheduler = RecordingScheduler(ScheduleOutcome.EXACT)
        val notifier = RecordingNotifier()
        val granted = AtomicBoolean(true)
        val store = ReminderStore(prefs, scheduler, notifier, { granted.get() }, { now.get() })

        // Crosses midnight in Asia/Shanghai -> 2026-12-20T00:10:00
        val due1 = Instant.parse("2026-12-19T16:10:00Z").toEpochMilli()
        val first = store.add("喝水", due1, zoneId = "Asia/Shanghai", dedupeKey = "water-night")
        assertFalse(first.getBoolean("duplicate"))
        assertTrue(first.getBoolean("delivery_guaranteed"))
        assertEquals("2026-12-20T00:10:00", first.getString("due_local"))
        val id = first.getString("id")

        // Duplicate submit creates only 1 record and 1 schedule call
        val dup = store.add("喝水", due1, zoneId = "Asia/Shanghai", dedupeKey = "water-night")
        assertTrue(dup.getBoolean("duplicate"))
        assertEquals(id, dup.getString("id"))
        assertEquals(1, scheduler.scheduled.size)

        // Update invalidates revision 1 and schedules revision 2
        val due2 = Instant.parse("2026-12-19T16:30:00Z").toEpochMilli()
        val updated = store.update(id, title = "吃药", dueAtMs = due2)
        assertEquals(2, updated.getInt("revision"))
        assertEquals(listOf(id), scheduler.cancelled)
        assertEquals(2, scheduler.scheduled.size)

        // Stale trigger (revision 1) must NOT notify
        assertFalse(store.onTrigger(id, revision = 1))
        assertTrue(notifier.notified.isEmpty())

        // Cancel invalidates revision 2
        store.cancel(id)
        assertFalse(store.onTrigger(id, revision = 2))
        assertTrue(notifier.notified.isEmpty())
    }

    @Test
    fun rebootReschedulesFutureAndMarksPastDueMissedAndDeniedPermissionNeverGuarantees() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("test_reminders_2", Application.MODE_PRIVATE).apply {
            edit().clear().commit()
        }
        val baseMs = Instant.parse("2026-12-19T10:00:00Z").toEpochMilli()
        val now = AtomicLong(baseMs)
        val scheduler = RecordingScheduler(ScheduleOutcome.INEXACT)
        val notifier = RecordingNotifier()
        val granted = AtomicBoolean(false)
        val store = ReminderStore(prefs, scheduler, notifier, { granted.get() }, { now.get() })

        val denied = store.add("检查电量", baseMs + 60_000L, zoneId = ZoneId.of("UTC").id)
        assertEquals(ReminderStore.MODE_NOTIFICATION_DENIED, denied.getString("delivery_mode"))
        assertFalse(denied.getBoolean("delivery_guaranteed"))
        assertTrue(denied.getString("message").contains("无法保证"))
        now.set(baseMs + 60_000L)
        assertFalse(store.onTrigger(denied.getString("id"), revision = 1))
        assertTrue(notifier.notified.isEmpty())

        // Grant permission and add one future + one soon-overdue reminder
        granted.set(true)
        val soon = store.add("短提醒", baseMs + 120_000L, zoneId = "UTC")
        assertFalse("Inexact alarm must not claim guaranteed exact delivery", soon.getBoolean("delivery_guaranteed"))
        val later = store.add("长提醒", baseMs + 600_000L, zoneId = "UTC")

        // Simulate reboot after 'soon' expired but before 'later'
        now.set(baseMs + 300_000L)
        scheduler.scheduled.clear()
        val rearmed = store.rescheduleAll()
        assertEquals(1, rearmed)
        assertEquals(listOf(later.getString("id")), scheduler.scheduled.map { it.id })
        now.set(later.getLong("due_at_ms"))
        assertTrue(store.onTrigger(later.getString("id"), revision = 1))
        assertEquals(1, notifier.notified.size)
        val all = store.list(includeHistory = true).getJSONArray("items")
        val soonState = (0 until all.length()).map { all.getJSONObject(it) }
            .first { it.getString("id") == soon.getString("id") }
            .getString("status")
        assertEquals("missed", soonState)
    }

    @Test
    fun disabledNotificationsOverrideExactReceiptsWithoutReschedulingOnRead() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("test_reminders_revoked", Context.MODE_PRIVATE)
        val scheduler = RecordingScheduler()
        val granted = AtomicBoolean(true)
        val store = ReminderStore(prefs, scheduler, RecordingNotifier(), granted::get, { 100L })
        val created = store.add("散步", 200L)
        granted.set(false)

        val listed = store.list().getJSONArray("items").getJSONObject(0)
        assertFalse(listed.getBoolean("delivery_guaranteed"))
        assertEquals(ReminderStore.MODE_NOTIFICATION_DENIED, listed.getString("delivery_mode"))
        val duplicate = store.add("散步", 200L)
        assertEquals(created.getString("id"), duplicate.getString("id"))
        assertTrue(duplicate.getBoolean("duplicate"))
        assertFalse(duplicate.getBoolean("delivery_guaranteed"))
        assertEquals(ReminderStore.MODE_NOTIFICATION_DENIED, duplicate.getString("delivery_mode"))
        assertTrue(duplicate.getString("message").contains("通知"))

        granted.set(true)
        assertTrue(store.list().getJSONArray("items").getJSONObject(0).getBoolean("delivery_guaranteed"))
        assertEquals(1, scheduler.scheduled.size)
        assertTrue(scheduler.cancelled.isEmpty())
    }

    @Test
    fun repeatedAddAfterPermissionGrantOrSchedulingFailureRearmsOneOriginalReminder() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("test_reminders_rearm", Context.MODE_PRIVATE)
        val scheduler = RecordingScheduler(ScheduleOutcome.UNSCHEDULED)
        val granted = AtomicBoolean(false)
        fun reopen() = ReminderStore(prefs, scheduler, RecordingNotifier(), granted::get, { 100L })
        val first = reopen().add("散步", 200L)
        assertTrue(scheduler.scheduled.isEmpty())
        assertEquals(0, reopen().rescheduleAll())

        granted.set(true)
        val failed = reopen().add("散步", 200L)
        assertTrue(failed.getBoolean("duplicate"))
        assertEquals(ScheduleOutcome.UNSCHEDULED.wire, failed.getString("delivery_mode"))
        assertFalse(failed.getBoolean("delivery_guaranteed"))
        assertTrue(failed.getString("message").contains("调度失败"))
        assertEquals(1, scheduler.scheduled.size)
        assertEquals(0, reopen().rescheduleAll())

        scheduler.outcome = ScheduleOutcome.INEXACT
        val retried = reopen().add("散步", 200L)
        assertTrue(retried.getBoolean("duplicate"))
        assertEquals(first.getString("id"), retried.getString("id"))
        assertEquals(ScheduleOutcome.INEXACT.wire, retried.getString("delivery_mode"))
        assertTrue(retried.getString("message").contains("非精确"))
        assertFalse(retried.getBoolean("delivery_guaranteed"))
        assertEquals(1, reopen().list().getInt("count"))
        assertEquals(ScheduleOutcome.INEXACT.wire, reopen().add("散步", 200L).getString("delivery_mode"))
        assertEquals(3, scheduler.scheduled.size)
        assertTrue(scheduler.scheduled.all { it.id == first.getString("id") })
    }

    @Test
    fun prematureTriggerCannotConsumeFutureReminderOrRewriteDeliveryHistory() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("test_reminders_early", Context.MODE_PRIVATE)
        val scheduler = RecordingScheduler()
        val notifier = RecordingNotifier()
        val now = AtomicLong(100L)
        val store = ReminderStore(prefs, scheduler, notifier, { true }, now::get)
        val id = store.add("散步", 200L).getString("id")
        assertFalse(store.onTrigger(id, 1))
        assertTrue(notifier.notified.isEmpty())
        assertEquals(1, store.list().getInt("count"))
        now.set(200L)
        assertTrue(store.onTrigger(id, 1))
        assertFalse(store.onTrigger(id, 1))
        assertEquals(1, notifier.notified.size)
        assertEquals("invalid_state", store.cancel(id).getString("error_type"))
        assertTrue(scheduler.cancelled.isEmpty())
        assertEquals("fired", store.list(true).getJSONArray("items").getJSONObject(0).getString("status"))
    }

    @Test
    fun separateStoreInstancesDoNotLoseConcurrentUpdates() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("test_reminders_concurrent", Application.MODE_PRIVATE).apply {
            edit().clear().commit()
        }
        val baseMs = Instant.parse("2026-12-19T10:00:00Z").toEpochMilli()
        val scheduler = RecordingScheduler(ScheduleOutcome.EXACT)
        val notifier = RecordingNotifier()
        val storeA = ReminderStore(prefs, scheduler, notifier, { true }, { baseMs })
        val storeB = ReminderStore(prefs, scheduler, notifier, { true }, { baseMs })

        val total = 24
        val start = CountDownLatch(1)
        val done = CountDownLatch(total)
        val pool = Executors.newFixedThreadPool(8)
        try {
            val writes = (0 until total).map { i ->
                val target = if (i % 2 == 0) storeA else storeB
                pool.submit {
                    start.await(5, TimeUnit.SECONDS)
                    try {
                        val res = target.add("提醒-$i", baseMs + (i + 1) * 60_000L, zoneId = "UTC")
                        assertEquals("scheduled", res.getString("status"))
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue("concurrent adds timed out", done.await(10, TimeUnit.SECONDS))
            writes.forEach { it.get(2, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        val count = storeA.list().getInt("count")
        assertEquals("expected all $total concurrent reminders to persist", total, count)
    }

    @Test
    fun blockedChannelIsReportedAsUnavailable() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val shadowNm = Shadows.shadowOf(nm)

        shadowNm.setNotificationsEnabled(true)
        assertTrue(AndroidReminderNotifier.hasNotificationPermission(app))

        nm.createNotificationChannel(
            NotificationChannel(
                AndroidReminderNotifier.CHANNEL_ID,
                "Reminders",
                NotificationManager.IMPORTANCE_NONE
            )
        )
        assertFalse(
            "disabled reminder channel must fail permission check",
            AndroidReminderNotifier.hasNotificationPermission(app)
        )
    }

    @Test
    fun disabledAppNotificationsAreReportedAsUnavailableEvenWhenChannelIsHigh() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val shadowNm = Shadows.shadowOf(nm)

        nm.createNotificationChannel(
            NotificationChannel(
                AndroidReminderNotifier.CHANNEL_ID,
                "Reminders",
                NotificationManager.IMPORTANCE_HIGH
            )
        )
        shadowNm.setNotificationsEnabled(true)
        assertTrue(AndroidReminderNotifier.hasNotificationPermission(app))

        shadowNm.setNotificationsEnabled(false)
        assertFalse(
            "disabled app-wide notifications must fail permission check",
            AndroidReminderNotifier.hasNotificationPermission(app)
        )
    }

    private class FailingNotifier : ReminderNotifier {
        val notified = mutableListOf<ReminderRecord>()
        override fun notify(record: ReminderRecord): Boolean {
            notified += record
            return false
        }
    }

    private class ThrowingScheduler : ReminderScheduler {
        var scheduleCalls = 0
        override fun schedule(record: ReminderRecord): ScheduleOutcome {
            scheduleCalls++
            throw IllegalStateException("no alarm service")
        }

        override fun cancel(id: String) = Unit
    }

    @Test
    fun identicalRequestsWithoutDedupeKeyCreateOneReminderEvenWithDifferentSpacing() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("test_reminders_nokey", Application.MODE_PRIVATE).apply {
            edit().clear().commit()
        }
        val baseMs = Instant.parse("2026-12-19T10:00:00Z").toEpochMilli()
        val scheduler = RecordingScheduler(ScheduleOutcome.EXACT)
        val store = ReminderStore(prefs, scheduler, RecordingNotifier(), { true }, { baseMs })
        val due = baseMs + 300_000L

        val first = store.add("喝  水", due, zoneId = "UTC")
        assertFalse(first.getBoolean("duplicate"))
        val second = store.add(" 喝 水 ", due, zoneId = "UTC")
        assertTrue(second.getBoolean("duplicate"))
        assertEquals(first.getString("id"), second.getString("id"))
        assertEquals(1, scheduler.scheduled.size)
        assertEquals(1, store.list().getInt("count"))
    }

    @Test
    fun rejectedRequestsLeaveNoRecordAndNoSchedule() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("test_reminders_rejected", Application.MODE_PRIVATE).apply {
            edit().clear().commit()
        }
        val baseMs = Instant.parse("2026-12-19T10:00:00Z").toEpochMilli()
        val scheduler = RecordingScheduler(ScheduleOutcome.EXACT)
        val store = ReminderStore(prefs, scheduler, RecordingNotifier(), { true }, { baseMs })

        assertEquals("invalid_title", store.add("   ", baseMs + 60_000L, zoneId = "UTC").getString("error_type"))
        assertEquals(
            "invalid_title",
            store.add("长".repeat(ReminderStore.MAX_TITLE_LENGTH + 1), baseMs + 60_000L, zoneId = "UTC")
                .getString("error_type")
        )
        assertEquals("invalid_zone", store.add("喝水", baseMs + 60_000L, zoneId = "Not/AZone").getString("error_type"))
        assertEquals("past_due_time", store.add("喝水", baseMs, zoneId = "UTC").getString("error_type"))
        assertEquals("past_due_time", store.add("喝水", baseMs - 1L, zoneId = "UTC").getString("error_type"))

        assertTrue(scheduler.scheduled.isEmpty())
        assertTrue(scheduler.cancelled.isEmpty())
        assertEquals(0, store.list(includeHistory = true).getInt("count"))
    }

    @Test
    fun unknownOrInactiveRemindersAreRejectedWithoutSideEffects() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("test_reminders_inactive", Application.MODE_PRIVATE).apply {
            edit().clear().commit()
        }
        val baseMs = Instant.parse("2026-12-19T10:00:00Z").toEpochMilli()
        val scheduler = RecordingScheduler(ScheduleOutcome.EXACT)
        val store = ReminderStore(prefs, scheduler, RecordingNotifier(), { true }, { baseMs })

        assertEquals("not_found", store.cancel("missing").getString("error_type"))
        assertEquals("not_found", store.update("missing", title = "x").getString("error_type"))
        assertTrue(scheduler.cancelled.isEmpty())
        assertTrue(scheduler.scheduled.isEmpty())

        val id = store.add("喝水", baseMs + 60_000L, zoneId = "UTC").getString("id")
        store.cancel(id)
        assertEquals(listOf(id), scheduler.cancelled)
        assertEquals("invalid_state", store.update(id, title = "改成别的").getString("error_type"))
        assertEquals(1, scheduler.cancelled.size)
        assertEquals(
            "cancelled",
            store.list(includeHistory = true).getJSONArray("items").getJSONObject(0).getString("status")
        )
        assertEquals(0, store.list().getInt("count"))
    }

    @Test
    fun firedReminderNotifiesOnlyOnceAndDeliveryFailuresAreRecordedHonestly() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val baseMs = Instant.parse("2026-12-19T10:00:00Z").toEpochMilli()

        val firedPrefs = app.getSharedPreferences("test_reminders_fired", Application.MODE_PRIVATE).apply {
            edit().clear().commit()
        }
        val notifier = RecordingNotifier()
        val now = AtomicLong(baseMs)
        val store = ReminderStore(firedPrefs, RecordingScheduler(ScheduleOutcome.EXACT), notifier, { true }, now::get)
        val id = store.add("喝水", baseMs + 60_000L, zoneId = "UTC").getString("id")
        now.set(baseMs + 60_000L)
        assertTrue(store.onTrigger(id, revision = 1))
        assertFalse("second trigger of the same revision must not notify again", store.onTrigger(id, revision = 1))
        assertEquals(1, notifier.notified.size)
        assertEquals(0, store.list().getInt("count"))
        assertEquals(
            "fired",
            store.list(includeHistory = true).getJSONArray("items").getJSONObject(0).getString("status")
        )

        val silentPrefs = app.getSharedPreferences("test_reminders_silent", Application.MODE_PRIVATE).apply {
            edit().clear().commit()
        }
        val silent = FailingNotifier()
        now.set(baseMs)
        val silentStore = ReminderStore(silentPrefs, RecordingScheduler(ScheduleOutcome.EXACT), silent, { true }, now::get)
        val silentId = silentStore.add("静音", baseMs + 60_000L, zoneId = "UTC").getString("id")
        now.set(baseMs + 60_000L)
        assertFalse(silentStore.onTrigger(silentId, revision = 1))
        assertEquals(1, silent.notified.size)
        assertFalse(silentStore.list(true).getJSONArray("items").getJSONObject(0).getBoolean("delivery_guaranteed"))
        assertEquals(
            "missed",
            silentStore.list(includeHistory = true).getJSONArray("items").getJSONObject(0).getString("status")
        )

        val brokenPrefs = app.getSharedPreferences("test_reminders_broken", Application.MODE_PRIVATE).apply {
            edit().clear().commit()
        }
        val throwing = ThrowingScheduler()
        val brokenStore = ReminderStore(brokenPrefs, throwing, RecordingNotifier(), { true }, { baseMs })
        val broken = brokenStore.add("调度失败", baseMs + 60_000L, zoneId = "UTC")
        assertEquals(1, throwing.scheduleCalls)
        assertEquals(ScheduleOutcome.UNSCHEDULED.wire, broken.getString("delivery_mode"))
        assertFalse(broken.getBoolean("delivery_guaranteed"))
        assertTrue(broken.getString("message").contains("无法保证"))
    }

    @Test
    fun corruptStoredRecordsAreTreatedAsEmptyInsteadOfCrashing() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("test_reminders_corrupt", Application.MODE_PRIVATE).apply {
            edit().clear().putString(ReminderStore.KEY_RECORDS, "{not json").commit()
        }
        val baseMs = Instant.parse("2026-12-19T10:00:00Z").toEpochMilli()
        val scheduler = RecordingScheduler(ScheduleOutcome.EXACT)
        val store = ReminderStore(prefs, scheduler, RecordingNotifier(), { true }, { baseMs })

        assertEquals(0, store.list(includeHistory = true).getInt("count"))
        val added = store.add("喝水", baseMs + 60_000L, zoneId = "UTC")
        assertFalse(added.getBoolean("duplicate"))
        assertEquals(1, store.list().getInt("count"))
    }
}

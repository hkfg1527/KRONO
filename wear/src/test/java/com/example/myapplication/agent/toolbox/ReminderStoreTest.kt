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
    @Test fun notificationOffersAnImmutableSnoozeActionWithoutExposingTheTitleInTheAction() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        org.robolectric.Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val now = System.currentTimeMillis()
        val record = ReminderRecord("wake", "private title", now, "UTC", "key", 1,
            ReminderStatus.SCHEDULED, "exact", true, now)
        assertTrue(AndroidReminderNotifier(app).notify(record))
        val manager = app.getSystemService(NotificationManager::class.java)!!
        val card = manager.activeNotifications.single { it.id == "wake".hashCode() }.notification
        assertEquals(2, card.actions?.size ?: 0)
        val quickAction = card.actions[0].actionIntent
        assertTrue(quickAction.isImmutable)
        val quickIntent = Shadows.shadowOf(quickAction).savedIntent
        assertEquals(AndroidReminderNotifier.ACTION_SNOOZE, quickIntent.action)
        assertEquals("wake", quickIntent.getStringExtra(AlarmManagerReminderScheduler.EXTRA_ID))
        assertFalse(quickIntent.toUri(0).contains("private title"))

        val customAction = card.actions[1]
        val remoteInputs = customAction.remoteInputs
        assertEquals(1, remoteInputs?.size ?: 0)
        val remoteInput = remoteInputs!!.single()
        assertEquals(AndroidReminderNotifier.EXTRA_SNOOZE_REPLY, remoteInput.resultKey)
        assertTrue(remoteInput.allowFreeFormInput)
        assertEquals(listOf("5", "10", "15", "30", "60"), remoteInput.choices?.map { it.toString() })
        assertFalse("RemoteInput action requires a mutable PendingIntent on API 31+", customAction.actionIntent.isImmutable)
        val customIntent = Shadows.shadowOf(customAction.actionIntent).savedIntent
        assertEquals(AndroidReminderNotifier.ACTION_SNOOZE_CUSTOM, customIntent.action)
        assertEquals("wake", customIntent.getStringExtra(AlarmManagerReminderScheduler.EXTRA_ID))
        assertEquals(app.packageName, customIntent.`package`)
        assertFalse(customIntent.toUri(0).contains("private title"))
    }

    @Test fun snoozeActionsKeepDistinctReminderIdsWhenSeveralRemindersShareRevision() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadowApp = Shadows.shadowOf(app)
        shadowApp.grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val notifier = AndroidReminderNotifier(app)
        val now = System.currentTimeMillis()
        val first = ReminderRecord(
            "snooze-first", "first", now + 60_000L, "UTC", "first-key", 1,
            ReminderStatus.SCHEDULED, "exact", true, now
        )
        val second = ReminderRecord(
            "snooze-second", "second", now + 120_000L, "UTC", "second-key", 1,
            ReminderStatus.SCHEDULED, "exact", true, now
        )

        assertTrue(notifier.notify(first))
        assertTrue(notifier.notify(second))

        val manager = app.getSystemService(NotificationManager::class.java)!!
        val firstNotification = manager.activeNotifications.single { it.id == first.id.hashCode() }.notification
        val secondNotification = manager.activeNotifications.single { it.id == second.id.hashCode() }.notification
        val firstQuickId = Shadows.shadowOf(firstNotification.actions[0].actionIntent)
            .savedIntent.getStringExtra(AlarmManagerReminderScheduler.EXTRA_ID)
        val secondQuickId = Shadows.shadowOf(secondNotification.actions[0].actionIntent)
            .savedIntent.getStringExtra(AlarmManagerReminderScheduler.EXTRA_ID)
        val firstCustomId = Shadows.shadowOf(firstNotification.actions[1].actionIntent)
            .savedIntent.getStringExtra(AlarmManagerReminderScheduler.EXTRA_ID)
        val secondCustomId = Shadows.shadowOf(secondNotification.actions[1].actionIntent)
            .savedIntent.getStringExtra(AlarmManagerReminderScheduler.EXTRA_ID)

        assertEquals(first.id, firstQuickId)
        assertEquals(second.id, secondQuickId)
        assertEquals(first.id, firstCustomId)
        assertEquals(second.id, secondCustomId)
    }

    private class DeliveredReminder {
        val app = ApplicationProvider.getApplicationContext<Application>()
        private val now = AtomicLong(System.currentTimeMillis())
        private val manager = app.getSystemService(NotificationManager::class.java)!!
        private val prefs = app.getSharedPreferences(ReminderStore.PREFS_NAME, Context.MODE_PRIVATE)
        private val store = ReminderStore(
            prefs,
            RecordingScheduler(), AndroidReminderNotifier(app),
            { AndroidReminderNotifier.hasNotificationPermission(app) }, now::get,
            SqliteReminderLedger(app, prefs)
        )
        val id: String

        init {
            Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
            id = deliver("喝水")
        }

        fun deliver(title: String): String {
            val id = store.add(title, now.get() + 1).getString("id")
            now.incrementAndGet()
            assertTrue(store.onTrigger(id, revision = 1))
            return id
        }

        fun deliverAgain() {
            val next = record()
            now.set(next.getLong("due_at_ms"))
            assertTrue(store.onTrigger(id, next.getInt("revision")))
        }

        fun record(): org.json.JSONObject {
            val items = store.list(includeHistory = true).getJSONArray("items")
            return (0 until items.length()).map { items.getJSONObject(it) }.single { it.getString("id") == id }
        }

        fun card(target: String = id) =
            manager.activeNotifications.singleOrNull { it.id == target.hashCode() }?.notification

        fun button() = card()!!.actions.single {
            Shadows.shadowOf(it.actionIntent).savedIntent.action == AndroidReminderNotifier.ACTION_SNOOZE
        }.actionIntent
        fun customButton() = card()!!.actions.single {
            Shadows.shadowOf(it.actionIntent).savedIntent.action == AndroidReminderNotifier.ACTION_SNOOZE_CUSTOM
        }
        fun tap(action: android.app.PendingIntent = button()) {
            ReminderReceiver().onReceive(app, Shadows.shadowOf(action).savedIntent)
        }
    }

    @Test
    fun snoozeButtonDismissesOnlyTheRearmedNotification() {
        val reminder = DeliveredReminder()
        val other = reminder.deliver("散步")
        reminder.tap()
        assertEquals("scheduled", reminder.record().getString("status"))
        assertEquals(2, reminder.record().getInt("revision"))
        assertTrue("Snoozed notification remained visible", reminder.card() == null)
        assertTrue("Another reminder was dismissed", reminder.card(other) != null)
    }

    @Test
    fun replayingAnOldSnoozeButtonCannotPostponeTheNextNotification() {
        val reminder = DeliveredReminder()
        val first = reminder.button()
        reminder.tap(first)
        reminder.deliverAgain()
        val second = reminder.button()

        reminder.tap(first)

        assertEquals("fired", reminder.record().getString("status"))
        assertEquals(2, reminder.record().getInt("revision"))
        assertEquals(second, reminder.button())
        reminder.tap(second)
        assertEquals("scheduled", reminder.record().getString("status"))
        assertEquals(3, reminder.record().getInt("revision"))
    }

    @Test
    fun snoozeButtonCanBeRetriedAfterPermissionIsRestored() {
        val reminder = DeliveredReminder()
        val button = reminder.button()
        val app = Shadows.shadowOf(reminder.app)
        app.denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        reminder.tap(button)

        assertEquals("fired", reminder.record().getString("status"))
        assertEquals(1, reminder.record().getInt("revision"))
        assertEquals(button, reminder.button())
        app.grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        reminder.tap(button)
        assertEquals("scheduled", reminder.record().getString("status"))
        assertEquals(2, reminder.record().getInt("revision"))
        assertTrue(reminder.card() == null)
    }

    @Test
    fun customSnoozeReplyUpdatesReminderAndIgnoresInvalidText() {
        val reminder = DeliveredReminder()
        val action = reminder.customButton()
        val invalid = android.content.Intent(Shadows.shadowOf(action.actionIntent).savedIntent)
        val invalidBundle = android.os.Bundle().apply {
            putCharSequence(AndroidReminderNotifier.EXTRA_SNOOZE_REPLY, "abc")
        }
        android.app.RemoteInput.addResultsToIntent(action.remoteInputs, invalid, invalidBundle)
        ReminderReceiver().onReceive(reminder.app, invalid)
        assertEquals("fired", reminder.record().getString("status"))
        assertEquals(1, reminder.record().getInt("revision"))
        assertTrue(reminder.card() != null)

        val valid = android.content.Intent(Shadows.shadowOf(action.actionIntent).savedIntent)
        val validBundle = android.os.Bundle().apply {
            putCharSequence(AndroidReminderNotifier.EXTRA_SNOOZE_REPLY, "15分钟")
        }
        android.app.RemoteInput.addResultsToIntent(action.remoteInputs, valid, validBundle)
        ReminderReceiver().onReceive(reminder.app, valid)
        assertEquals("scheduled", reminder.record().getString("status"))
        assertEquals(2, reminder.record().getInt("revision"))
        assertTrue(reminder.card() == null)
    }

    @Test
    fun concurrentNotificationSnoozeConsumesOneDeliveryOnly() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("test_notification_snooze_race", Context.MODE_PRIVATE)
            .apply { edit().clear().commit() }
        val now = AtomicLong(100L)
        val scheduler = RecordingScheduler()
        val storeA = ReminderStore(prefs, scheduler, RecordingNotifier(), { true }, now::get)
        val storeB = ReminderStore(prefs, scheduler, RecordingNotifier(), { true }, now::get)
        val id = storeA.add("并发提醒", 200L, zoneId = "UTC").getString("id")
        now.set(200L)
        assertTrue(storeA.onTrigger(id, revision = 1))

        val start = CountDownLatch(1)
        val done = CountDownLatch(2)
        val results = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(2) { index ->
                pool.submit {
                    start.await(5, TimeUnit.SECONDS)
                    try {
                        val store = if (index == 0) storeA else storeB
                        results += store.snoozeFromNotification(id, revision = 1)
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue("concurrent snooze callbacks timed out", done.await(10, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }

        assertEquals(1, results.count { it })
        assertEquals(2, scheduler.scheduled.size)
        val saved = storeA.list(includeHistory = true).getJSONArray("items").getJSONObject(0)
        assertEquals("scheduled", saved.getString("status"))
        assertEquals(2, saved.getInt("revision"))
    }

    @Test fun dayBoundariesFollowLocalMidnightEvenWithDaylightSaving() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("windows", Application.MODE_PRIVATE).apply { edit().clear().commit() }
        val store = ReminderStore(prefs, RecordingScheduler(), RecordingNotifier(), { true },
            { Instant.parse("2026-03-07T22:00:00Z").toEpochMilli() })
        val zone = "America/New_York"
        fun add(time: String) { store.add(time, Instant.parse(time).toEpochMilli(), zone) }
        add("2026-03-08T04:59:59Z")
        add("2026-03-08T05:00:00Z")
        add("2026-03-09T04:00:00Z")
        val result = store.list(window = "tomorrow", zone = zone)
        assertEquals(23 * 3600000L, result.getLong("end_exclusive_ms") - result.getLong("start_ms"))
        assertEquals(1, result.getInt("count"))
        assertEquals("2026-03-08T05:00:00Z", result.getJSONArray("items").getJSONObject(0).getString("title"))
        assertEquals(1, store.list(window = "today", zone = zone).getInt("count"))
        assertEquals(3, store.list(window = "next_7_days", zone = zone).getInt("count"))
    }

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
    fun customDedupeKeySurvivesUpdateAndPreventsRetryDuplicate() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("test_custom_reminder_dedupe_update", Application.MODE_PRIVATE)
            .apply { edit().clear().commit() }
        val now = AtomicLong(10_000L)
        val store = ReminderStore(prefs, RecordingScheduler(), RecordingNotifier(), { true }, now::get)
        val key = "stable-external-reminder"
        val created = store.add("初始标题", 20_000L, zoneId = "UTC", dedupeKey = key)
        val originalId = created.getString("id")

        val updated = store.update(originalId, title = "修改后的标题", dueAtMs = 30_000L)
        assertEquals("scheduled", updated.getString("status"))

        val retried = store.add("重试请求", 40_000L, zoneId = "UTC", dedupeKey = key)

        assertTrue("the stable key should still identify the updated reminder", retried.getBoolean("duplicate"))
        assertEquals(originalId, retried.getString("id"))
        assertEquals(1, store.list().getInt("count"))
    }

    @Test
    fun snoozeRearmsDeliveredReminderWithARevisedSchedule() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("test_reminders_snooze", Application.MODE_PRIVATE).apply {
            edit().clear().commit()
        }
        val now = AtomicLong(10_000L)
        val scheduler = RecordingScheduler()
        val store = ReminderStore(prefs, scheduler, RecordingNotifier(), { true }, now::get)
        val created = store.add("喝水", 20_000L, zoneId = "UTC")
        val id = created.getString("id")

        now.set(20_000L)
        assertTrue(store.onTrigger(id, revision = 1))
        now.set(21_000L)
        val snoozed = store.snooze(id)

        assertEquals("scheduled", snoozed.getString("status"))
        assertEquals(2, snoozed.getInt("revision"))
        assertEquals(321_000L, snoozed.getLong("due_at_ms"))
        assertEquals("fired", snoozed.getString("snoozed_from"))
        assertEquals(2, scheduler.scheduled.size)
    }

    @Test
    fun snoozeReceiptExplainsRevokedNotificationsFailedSchedulingAndInexactDelivery() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        fun checkReceipt(granted: Boolean, outcome: ScheduleOutcome, reason: String) {
            val prefs = app.getSharedPreferences("test_snooze_${outcome.wire}", Context.MODE_PRIVATE)
            val now = AtomicLong(100L)
            val allowed = AtomicBoolean(true)
            val scheduler = RecordingScheduler()
            val store = ReminderStore(prefs, scheduler, RecordingNotifier(), allowed::get, now::get)
            val id = store.add("喝水", 200L, zoneId = "UTC").getString("id")
            now.set(200L)
            assertTrue(store.onTrigger(id, revision = 1))

            allowed.set(granted)
            scheduler.outcome = outcome
            val receipt = store.snooze(id, delayMs = 90_500L)

            assertEquals(90_700L, receipt.getLong("due_at_ms"))
            assertEquals(if (granted) 2 else 1, scheduler.scheduled.size)
            assertEquals(if (granted) outcome.wire else ReminderStore.MODE_NOTIFICATION_DENIED,
                receipt.getString("delivery_mode"))
            assertFalse(receipt.getBoolean("delivery_guaranteed"))
            val message = receipt.getString("message")
            assertTrue("Expected $reason in $message", message.contains(reason))
        }

        checkReceipt(false, ScheduleOutcome.EXACT, "通知")
        checkReceipt(true, ScheduleOutcome.UNSCHEDULED, "调度失败")
        checkReceipt(true, ScheduleOutcome.INEXACT, "非精确")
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

    @Test
    fun notifierReturnsFalseWhenNotificationPermissionIsRevoked() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        Shadows.shadowOf(app).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val record = ReminderRecord("denied-notify", "test", 1_800_000_000_000L, "UTC", "secret", 1,
            ReminderStatus.SCHEDULED, "exact", true, 1_700_000_000_000L)

        assertFalse(AndroidReminderNotifier(app).notify(record))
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

    @Test
    fun customSnoozeRemoteInputParsesBoundedDurationsAndRejectsInvalidInput() {
        assertEquals(60_000L, AndroidReminderNotifier.parseCustomSnoozeDelayMs("1m"))
        assertEquals(10 * 60_000L, AndroidReminderNotifier.parseCustomSnoozeDelayMs("10"))
        assertEquals(15 * 60_000L, AndroidReminderNotifier.parseCustomSnoozeDelayMs(" 15 分钟 "))
        assertEquals(30 * 60_000L, AndroidReminderNotifier.parseCustomSnoozeDelayMs("30 min"))
        assertEquals(1440 * 60_000L, AndroidReminderNotifier.parseCustomSnoozeDelayMs("1440"))
        for (invalid in listOf(null, "", "   ", "0", "-5", "1441", "abc", "10h", "10.5")) {
            assertEquals("must reject $invalid", null, AndroidReminderNotifier.parseCustomSnoozeDelayMs(invalid))
        }

        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("test_reminders_custom_snooze", Application.MODE_PRIVATE).apply {
            edit().clear().commit()
        }
        val scheduler = RecordingScheduler(ScheduleOutcome.EXACT)
        val now = AtomicLong(1_000L)
        val store = ReminderStore(prefs, scheduler, RecordingNotifier(), { true }, now::get)
        val id = store.add("喝水", 2_000L, zoneId = "UTC").getString("id")
        now.set(2_000L)
        assertTrue(store.onTrigger(id, revision = 1))

        assertFalse(store.snoozeFromNotification(id, revision = 1, delayMs = 30_000L))
        assertFalse(store.snoozeFromNotification(id, revision = 1, delayMs = ReminderStore.MAX_SNOOZE_MS + 1L))
        assertEquals(1, scheduler.scheduled.size)

        assertTrue(store.snoozeFromNotification(id, revision = 1, delayMs = 10 * 60_000L))
        val updated = store.list().getJSONArray("items").getJSONObject(0)
        assertEquals(2, updated.getInt("revision"))
        assertEquals(2_000L + 10 * 60_000L, updated.getLong("due_at_ms"))
    }

    @Test
    fun exactAlarmPermissionStateChangedReschedulesExistingInexactReminders() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(false)
        val store = ReminderReceiver.createReminderStore(app)
        val dueAtMs = System.currentTimeMillis() + 30 * 60_000L
        val added = store.add("升级测试提醒", dueAtMs, zoneId = "UTC")
        val id = added.getString("id")
        try {
            assertEquals("inexact", added.getString("delivery_mode"))
            assertFalse(added.getBoolean("delivery_guaranteed"))

            org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
            val intent = android.content.Intent(android.app.AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED).apply {
                `package` = app.packageName
            }
            val receivers = app.packageManager.queryBroadcastReceivers(intent, 0)
            assertTrue(
                "Manifest must register ReminderReceiver for ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED",
                receivers.any { it.activityInfo.name == ReminderReceiver::class.java.name },
            )
            ReminderReceiver().onReceive(app, intent)

            val refreshed = store.list().getJSONArray("items")
                .let { arr -> (0 until arr.length()).map { arr.getJSONObject(it) } }
                .single { it.getString("id") == id }
            assertEquals("exact", refreshed.getString("delivery_mode"))
            assertTrue(refreshed.getBoolean("delivery_guaranteed"))
        } finally {
            store.cancel(id)
            org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        }
    }

    @Test
    fun legacyRecordJsonWithoutRepeatOrPausedDefaultsSafely() {
        val legacyJson = org.json.JSONObject().apply {
            put("id", "legacy-1")
            put("title", "旧提醒")
            put("due_at_ms", 10_000L)
            put("zone", "UTC")
            put("dedupe_key", "legacy-key")
            put("revision", 1)
            put("status", "scheduled")
            put("delivery_mode", "exact")
            put("delivery_guaranteed", true)
            put("updated_at_ms", 100L)
        }
        val parsed = ReminderRecord.fromJson(legacyJson)
        assertEquals(ReminderRepeat.ONCE.wire, parsed.repeat)
        assertFalse(parsed.paused)

        val serialized = parsed.toJson()
        assertEquals("once", serialized.getString("repeat"))
        assertFalse(serialized.getBoolean("paused"))

        val unknownRepeatJson = org.json.JSONObject(legacyJson.toString()).apply {
            put("repeat", "monthly")
            put("paused", true)
        }
        val parsedUnknown = ReminderRecord.fromJson(unknownRepeatJson)
        assertEquals(ReminderRepeat.ONCE.wire, parsedUnknown.repeat)
        assertTrue(parsedUnknown.paused)
    }

    @Test
    fun nextOccurrenceMsHandlesDailyWeekdaysWeeklyAndDstTransitions() {
        // ONCE returns null
        assertEquals(
            null,
            nextOccurrenceMs(Instant.parse("2026-12-25T09:00:00Z").toEpochMilli(), "UTC", ReminderRepeat.ONCE, 0L)
        )

        // DAILY spring-forward DST in America/New_York: 2026-03-07 09:00 EST -> 2026-03-08 09:00 EDT (23h)
        val springBase = Instant.parse("2026-03-07T14:00:00Z").toEpochMilli()
        val springNext = nextOccurrenceMs(springBase, "America/New_York", ReminderRepeat.DAILY, springBase)!!
        assertEquals(Instant.parse("2026-03-08T13:00:00Z").toEpochMilli(), springNext)
        assertEquals(23 * 3_600_000L, springNext - springBase)

        // DAILY fall-back DST in America/New_York: 2026-10-31 09:00 EDT -> 2026-11-01 09:00 EST (25h)
        val fallBase = Instant.parse("2026-10-31T13:00:00Z").toEpochMilli()
        val fallNext = nextOccurrenceMs(fallBase, "America/New_York", ReminderRepeat.DAILY, fallBase)!!
        assertEquals(Instant.parse("2026-11-01T14:00:00Z").toEpochMilli(), fallNext)
        assertEquals(25 * 3_600_000L, fallNext - fallBase)

        // WEEKDAYS skips Saturday and Sunday: Friday 2026-12-25 -> Monday 2026-12-28
        val friday = Instant.parse("2026-12-25T09:00:00Z").toEpochMilli()
        val monday = Instant.parse("2026-12-28T09:00:00Z").toEpochMilli()
        assertEquals(monday, nextOccurrenceMs(friday, "UTC", ReminderRepeat.WEEKDAYS, friday))

        // WEEKDAYS catches up past-due reminder to strictly future weekday
        val pastDueNow = Instant.parse("2026-12-26T15:00:00Z").toEpochMilli() // Saturday
        assertEquals(monday, nextOccurrenceMs(friday, "UTC", ReminderRepeat.WEEKDAYS, pastDueNow))

        // WEEKLY advances by 7 local days and jumps past-due weeks
        val nextFriday = Instant.parse("2027-01-01T09:00:00Z").toEpochMilli()
        val twoFridays = Instant.parse("2027-01-08T09:00:00Z").toEpochMilli()
        assertEquals(nextFriday, nextOccurrenceMs(friday, "UTC", ReminderRepeat.WEEKLY, friday))
        assertEquals(twoFridays, nextOccurrenceMs(friday, "UTC", ReminderRepeat.WEEKLY, nextFriday))
    }

    @Test
    fun dailyRecurringReminderNotifiesOnceAndReschedulesNextRevision() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("test_reminders_recurring", Context.MODE_PRIVATE).apply {
            edit().clear().commit()
        }
        val t0 = Instant.parse("2026-12-25T08:00:00Z").toEpochMilli()
        val due1 = Instant.parse("2026-12-25T09:00:00Z").toEpochMilli()
        val due2 = Instant.parse("2026-12-26T09:00:00Z").toEpochMilli()
        val due3 = Instant.parse("2026-12-27T09:00:00Z").toEpochMilli()
        val now = AtomicLong(t0)
        val scheduler = RecordingScheduler(ScheduleOutcome.EXACT)
        val notifier = RecordingNotifier()
        val store = ReminderStore(prefs, scheduler, notifier, { true }, now::get)

        val added = store.add("吃维生素", due1, zoneId = "UTC", repeat = "daily")
        val id = added.getString("id")
        assertEquals("daily", added.getString("repeat"))
        assertFalse(added.getBoolean("paused"))
        assertEquals(1, scheduler.scheduled.size)

        // Trigger revision 1
        now.set(due1)
        assertTrue(store.onTrigger(id, revision = 1))
        assertEquals(1, notifier.notified.size)
        assertEquals(2, scheduler.scheduled.size)
        assertEquals(2, scheduler.scheduled.last().revision)
        assertEquals(due2, scheduler.scheduled.last().dueAtMs)

        // Duplicate trigger of old revision 1 must return false without notifying or advancing
        assertFalse(store.onTrigger(id, revision = 1))
        assertEquals(1, notifier.notified.size)
        assertEquals(2, scheduler.scheduled.size)

        val listed = store.list().getJSONArray("items").getJSONObject(0)
        assertEquals("scheduled", listed.getString("status"))
        assertEquals(2, listed.getInt("revision"))
        assertEquals(due2, listed.getLong("due_at_ms"))
        assertEquals("daily", listed.getString("repeat"))

        // Trigger revision 2 advances to revision 3
        now.set(due2)
        assertTrue(store.onTrigger(id, revision = 2))
        assertEquals(2, notifier.notified.size)
        val afterSecond = store.list().getJSONArray("items").getJSONObject(0)
        assertEquals(3, afterSecond.getInt("revision"))
        assertEquals(due3, afterSecond.getLong("due_at_ms"))
    }

    @Test
    fun recurringNotificationCanSnoozeItsDeliveredOccurrenceWithoutMovingNextOccurrence() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("test_reminders_recurring_snooze", Context.MODE_PRIVATE).apply {
            edit().clear().commit()
        }
        val due1 = Instant.parse("2026-12-25T09:00:00Z").toEpochMilli()
        val due2 = Instant.parse("2026-12-26T09:00:00Z").toEpochMilli()
        val now = AtomicLong(Instant.parse("2026-12-25T08:00:00Z").toEpochMilli())
        val scheduler = RecordingScheduler(ScheduleOutcome.EXACT)
        val store = ReminderStore(prefs, scheduler, RecordingNotifier(), { true }, now::get)
        val id = store.add("每日服药", due1, zoneId = "UTC", repeat = "daily").getString("id")

        now.set(due1)
        assertTrue(store.onTrigger(id, revision = 1))

        assertTrue("the notification action must still resolve its delivered occurrence",
            store.snoozeFromNotification(id, revision = 1, delayMs = 10 * 60_000L))

        val records = store.list(includeHistory = true).getJSONArray("items")
        val listed = (0 until records.length()).map { records.getJSONObject(it) }
        val nextOccurrence = listed.single { it.getString("id") == id }
        assertEquals("scheduled", nextOccurrence.getString("status"))
        assertEquals(2, nextOccurrence.getInt("revision"))
        assertEquals(due2, nextOccurrence.getLong("due_at_ms"))
        val snoozedOccurrence = listed.single { it.getString("id") == "$id:occurrence:1" }
        assertEquals("scheduled", snoozedOccurrence.getString("status"))
        assertEquals(due1 + 10 * 60_000L, snoozedOccurrence.getLong("due_at_ms"))
    }

    @Test
    fun recurringReminderAdvancesAfterNotificationPermissionIsDenied() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("test_reminders_recurring_denied", Context.MODE_PRIVATE).apply {
            edit().clear().commit()
        }
        val due1 = Instant.parse("2026-12-25T09:00:00Z").toEpochMilli()
        val due2 = Instant.parse("2026-12-26T09:00:00Z").toEpochMilli()
        val now = AtomicLong(Instant.parse("2026-12-25T08:00:00Z").toEpochMilli())
        val scheduler = RecordingScheduler(ScheduleOutcome.EXACT)
        val notifier = RecordingNotifier()
        val granted = AtomicBoolean(true)
        val store = ReminderStore(prefs, scheduler, notifier, granted::get, now::get)
        val id = store.add("每日服药", due1, zoneId = "UTC", repeat = "daily").getString("id")

        granted.set(false)
        now.set(due1)
        assertFalse(store.onTrigger(id, revision = 1))

        val items = store.list(includeHistory = true).getJSONArray("items")
        val records = (0 until items.length()).map { items.getJSONObject(it) }
        val missed = records.single { it.getString("status") == "missed_no_permission" }
        val next = records.single { it.getString("id") == id }
        assertEquals(due1, missed.getLong("due_at_ms"))
        assertEquals("scheduled", next.getString("status"))
        assertEquals(2, next.getInt("revision"))
        assertEquals(due2, next.getLong("due_at_ms"))
        assertEquals(ReminderStore.MODE_NOTIFICATION_DENIED, next.getString("delivery_mode"))
        assertTrue(notifier.notified.isEmpty())

        granted.set(true)
        scheduler.scheduled.clear()
        assertEquals(1, store.rescheduleAll())
        assertEquals(listOf(id), scheduler.scheduled.map { it.id })
        assertEquals(2, scheduler.scheduled.single().revision)
        assertFalse(store.onTrigger(id, revision = 1))
        assertTrue(notifier.notified.isEmpty())
    }

    @Test
    fun recurringReminderAdvancesAfterNotifierRejectsDelivery() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("test_reminders_recurring_silent", Context.MODE_PRIVATE).apply {
            edit().clear().commit()
        }
        val due1 = Instant.parse("2026-12-25T09:00:00Z").toEpochMilli()
        val due2 = Instant.parse("2026-12-26T09:00:00Z").toEpochMilli()
        val now = AtomicLong(Instant.parse("2026-12-25T08:00:00Z").toEpochMilli())
        val scheduler = RecordingScheduler(ScheduleOutcome.EXACT)
        val notifier = FailingNotifier()
        val store = ReminderStore(prefs, scheduler, notifier, { true }, now::get)
        val id = store.add("每日喝水", due1, zoneId = "UTC", repeat = "daily").getString("id")

        now.set(due1)
        assertFalse(store.onTrigger(id, revision = 1))

        val items = store.list(includeHistory = true).getJSONArray("items")
        val records = (0 until items.length()).map { items.getJSONObject(it) }
        val missed = records.single { it.getString("status") == "missed" }
        val next = records.single { it.getString("id") == id }
        assertEquals(due1, missed.getLong("due_at_ms"))
        assertEquals("scheduled", next.getString("status"))
        assertEquals(2, next.getInt("revision"))
        assertEquals(due2, next.getLong("due_at_ms"))
        assertEquals(2, scheduler.scheduled.size)
        assertEquals(2, scheduler.scheduled.last().revision)
        assertEquals(due2, scheduler.scheduled.last().dueAtMs)

        assertFalse(store.onTrigger(id, revision = 1))
        assertEquals(1, notifier.notified.size)
    }

    @Test
    fun pauseCancelsAlarmSkipsRescheduleAndResumeRearmsOrRejectsPastDueOnce() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("test_reminders_pause_resume", Context.MODE_PRIVATE).apply {
            edit().clear().commit()
        }
        val t0 = Instant.parse("2026-12-25T08:00:00Z").toEpochMilli() // Friday
        val dueFri = Instant.parse("2026-12-25T09:00:00Z").toEpochMilli()
        val dueMon = Instant.parse("2026-12-28T09:00:00Z").toEpochMilli()
        val now = AtomicLong(t0)
        val scheduler = RecordingScheduler(ScheduleOutcome.EXACT)
        val notifier = RecordingNotifier()
        val store = ReminderStore(prefs, scheduler, notifier, { true }, now::get)

        val recurringId = store.add("站会", dueFri, zoneId = "UTC", repeat = "weekdays").getString("id")
        val onceId = store.add("取快递", dueFri, zoneId = "UTC", repeat = "once").getString("id")

        // Pause both
        val pausedRecurring = store.pause(recurringId)
        assertEquals("paused", pausedRecurring.getString("status"))
        assertTrue(pausedRecurring.getBoolean("paused"))
        assertEquals("paused", pausedRecurring.getString("delivery_mode"))
        assertFalse(pausedRecurring.getBoolean("delivery_guaranteed"))
        assertEquals(2, pausedRecurring.getInt("revision"))
        assertEquals("invalid_state", store.pause(recurringId).getString("error_type"))
        store.pause(onceId)
        assertEquals(listOf(recurringId, onceId), scheduler.cancelled)

        // Status summary exposes whitelist counters without leaking title or dedupeKey
        val summary = store.statusSummary(recurringId)
        assertEquals(2, summary.getInt("scheduled_count"))
        assertEquals(2, summary.getInt("paused_count"))
        assertEquals(1, summary.getInt("recurring_count"))
        assertEquals(0, summary.getInt("exact_scheduled_count"))
        val summaryText = summary.toString()
        assertFalse(summaryText.contains("站会"))
        assertFalse(summaryText.contains("dedupe"))

        // Past-due stale triggers and reboot reschedules must skip paused reminders
        now.set(Instant.parse("2026-12-26T10:00:00Z").toEpochMilli()) // Saturday
        assertFalse(store.onTrigger(recurringId, revision = 1))
        assertFalse(store.onTrigger(recurringId, revision = 2))
        assertTrue(notifier.notified.isEmpty())
        scheduler.scheduled.clear()
        assertEquals(0, store.rescheduleAll())
        assertTrue(scheduler.scheduled.isEmpty())

        // Resume recurring past-due reminder advances to Monday at revision + 1
        val resumedRecurring = store.resume(recurringId)
        assertEquals("scheduled", resumedRecurring.getString("status"))
        assertFalse(resumedRecurring.getBoolean("paused"))
        assertEquals(3, resumedRecurring.getInt("revision"))
        assertEquals(dueMon, resumedRecurring.getLong("due_at_ms"))
        assertEquals("exact", resumedRecurring.getString("delivery_mode"))
        assertTrue(resumedRecurring.getBoolean("delivery_guaranteed"))
        assertEquals(listOf(recurringId), scheduler.scheduled.map { it.id })
        assertEquals("invalid_state", store.resume(recurringId).getString("error_type"))

        // Resume past-due ONCE reminder fails with past_due_time and stays paused
        val resumedOnce = store.resume(onceId)
        assertEquals("error", resumedOnce.getString("status"))
        assertEquals("past_due_time", resumedOnce.getString("error_type"))
        val onceSummary = store.statusSummary(onceId).getJSONObject("reminder")
        assertTrue(onceSummary.getBoolean("paused"))
    }

    @Test
    fun invalidRepeatIsRejectedWithoutSideEffects() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("test_reminders_invalid_repeat", Context.MODE_PRIVATE).apply {
            edit().clear().commit()
        }
        val baseMs = Instant.parse("2026-12-25T10:00:00Z").toEpochMilli()
        val scheduler = RecordingScheduler(ScheduleOutcome.EXACT)
        val store = ReminderStore(prefs, scheduler, RecordingNotifier(), { true }, { baseMs })

        val badAdd = store.add("喝水", baseMs + 60_000L, zoneId = "UTC", repeat = "monthly")
        assertEquals("error", badAdd.getString("status"))
        assertEquals("invalid_repeat", badAdd.getString("error_type"))
        assertTrue(scheduler.scheduled.isEmpty())
        assertEquals(0, store.list(includeHistory = true).getInt("count"))

        val valid = store.add("喝水", baseMs + 60_000L, zoneId = "UTC", repeat = "daily")
        val id = valid.getString("id")
        val badUpdate = store.update(id, repeat = "yearly")
        assertEquals("error", badUpdate.getString("status"))
        assertEquals("invalid_repeat", badUpdate.getString("error_type"))
        assertEquals(1, scheduler.scheduled.size)
        assertTrue(scheduler.cancelled.isEmpty())
        val current = store.list().getJSONArray("items").getJSONObject(0)
        assertEquals("daily", current.getString("repeat"))
        assertEquals(1, current.getInt("revision"))
    }

    @Test
    fun rescheduleAllAdvancesOverdueRecurringRemindersAndMarksOnceMissed() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("test_reminders_reschedule_recurring", Context.MODE_PRIVATE).apply {
            edit().clear().commit()
        }
        val t0 = Instant.parse("2026-12-25T08:00:00Z").toEpochMilli() // Friday
        val dueFri = Instant.parse("2026-12-25T09:00:00Z").toEpochMilli()
        val now = AtomicLong(t0)
        val scheduler = RecordingScheduler(ScheduleOutcome.EXACT)
        val notifier = RecordingNotifier()
        val store = ReminderStore(prefs, scheduler, notifier, { true }, now::get)

        val dailyId = store.add("每日喝水", dueFri, zoneId = "UTC", repeat = "daily").getString("id")
        val weekdaysId = store.add("工作日站会", dueFri, zoneId = "UTC", repeat = "weekdays").getString("id")
        val onceId = store.add("一次性提醒", dueFri, zoneId = "UTC", repeat = "once").getString("id")

        // Jump past Friday into Saturday afternoon
        now.set(Instant.parse("2026-12-26T15:00:00Z").toEpochMilli())
        scheduler.scheduled.clear()
        val rearmed = store.rescheduleAll()
        assertEquals(2, rearmed)

        val items = store.list(includeHistory = true).getJSONArray("items")
            .let { arr -> (0 until arr.length()).map { arr.getJSONObject(it) } }
            .associateBy { it.getString("id") }

        val daily = items.getValue(dailyId)
        assertEquals("scheduled", daily.getString("status"))
        assertEquals(2, daily.getInt("revision"))
        assertEquals(Instant.parse("2026-12-27T09:00:00Z").toEpochMilli(), daily.getLong("due_at_ms"))
        assertEquals("exact", daily.getString("delivery_mode"))
        val missedDailyOccurrence = items.getValue("$dailyId:occurrence:1")
        assertEquals("missed", missedDailyOccurrence.getString("status"))
        assertEquals(dueFri, missedDailyOccurrence.getLong("due_at_ms"))

        val weekdays = items.getValue(weekdaysId)
        assertEquals("scheduled", weekdays.getString("status"))
        assertEquals(2, weekdays.getInt("revision"))
        assertEquals(Instant.parse("2026-12-28T09:00:00Z").toEpochMilli(), weekdays.getLong("due_at_ms"))
        assertEquals("missed", items.getValue("$weekdaysId:occurrence:1").getString("status"))

        val once = items.getValue(onceId)
        assertEquals("missed", once.getString("status"))
        assertFalse(once.getBoolean("delivery_guaranteed"))
        assertEquals(setOf(dailyId, weekdaysId), scheduler.scheduled.map { it.id }.toSet())
    }

    @Test
    fun onTriggerAvoidsFullTableReconciliationScans() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("test_reminders_no_scan", Context.MODE_PRIVATE).apply {
            edit().clear().commit()
        }
        val base = SharedPreferencesReminderLedger(prefs)
        var listCalls = 0
        val countingLedger = object : ReminderLedger {
            override fun <T> transaction(block: (MutableList<ReminderRecord>) -> T): T = base.transaction(block)
            override fun recordReconciliation(marker: ReminderReconciliation) = base.recordReconciliation(marker)
            override fun reserveReconciliation(marker: ReminderReconciliation) = base.reserveReconciliation(marker)
            override fun updateReconciliation(marker: ReminderReconciliation) = base.updateReconciliation(marker)
            override fun removeReconciliation(operationKey: String) = base.removeReconciliation(operationKey)
            override fun findReconciliation(operationKey: String) = base.listReconciliations().firstOrNull { it.operationKey == operationKey }
            override fun hasReconciliation(operationKey: String) = base.hasReconciliation(operationKey)
            override fun hasReconciliationForReminder(reminderId: String) = base.hasReconciliationForReminder(reminderId)
            override fun hasOtherReconciliationForReminder(reminderId: String, excludedOperationKey: String) =
                base.hasOtherReconciliationForReminder(reminderId, excludedOperationKey)
            override fun listReconciliations(): List<ReminderReconciliation> {
                listCalls++
                return base.listReconciliations()
            }
        }
        val now = AtomicLong(100L)
        val store = ReminderStore(prefs, RecordingScheduler(), RecordingNotifier(), { true }, now::get, countingLedger)
        val id = store.add("测试提醒", 200L, zoneId = "UTC").getString("id")
        now.set(200L)
        assertTrue(store.onTrigger(id, revision = 1))
        assertEquals("onTrigger must use targeted marker lookups instead of listReconciliations()", 0, listCalls)
    }
}

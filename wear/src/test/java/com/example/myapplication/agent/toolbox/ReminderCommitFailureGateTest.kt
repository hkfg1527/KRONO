package com.example.myapplication.agent.toolbox

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

/**
 * The alarm/notification boundary is outside the SQLite commit.  If that commit fails we must
 * return an explicit reconciliation state and refuse a blind second side effect for the same
 * logical request.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReminderCommitFailureGateTest {
    @Test
    fun failedCommitReturnsReconciliationAndSameRequestDoesNotScheduleAgain() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("reminder_commit_failure_gate", Context.MODE_PRIVATE)
            .apply { edit().clear().commit() }
        val scheduler = CountingScheduler()
        val ledger = CommitFailingLedger()
        val store = ReminderStore(
            prefs = prefs,
            scheduler = scheduler,
            notifier = object : ReminderNotifier {
                override fun notify(record: ReminderRecord): Boolean = true
            },
            notificationGranted = { true },
            clock = { 100L },
            ledger = ledger
        )

        val first = store.add("喝水", 200L, zoneId = "UTC")
        assertEquals("error", first.getString("status"))
        assertEquals("reconciliation_required", first.getString("error_type"))
        assertTrue(first.getBoolean("reconciliation_persisted"))
        assertEquals(1, scheduler.scheduleCalls)
        assertEquals(1, ledger.markers.size)
        assertEquals(ledger.markers, store.reconciliationReceipts())

        val retry = store.add("喝水", 200L, zoneId = "UTC")
        assertEquals("reconciliation_required", retry.getString("error_type"))
        assertFalse("a pending reconciliation must not be reported as a successful duplicate", retry.has("duplicate"))
        assertEquals("a retry must not repeat AlarmManager side effects", 1, scheduler.scheduleCalls)
        assertEquals(1, ledger.markers.size)
    }

    @Test
    fun failedReconciliationLookupDoesNotClaimMarkerWasPersisted() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("reminder_reconciliation_lookup_failure", Context.MODE_PRIVATE)
            .apply { edit().clear().commit() }
        val ledger = object : ReminderLedger {
            override fun <T> transaction(block: (MutableList<ReminderRecord>) -> T): T =
                error("transaction must not run when reconciliation lookup fails")

            override fun hasReconciliation(operationKey: String): Boolean =
                throw IllegalStateException("simulated reconciliation read failure")
        }
        val store = ReminderStore(
            prefs = prefs,
            scheduler = CountingScheduler(),
            notifier = object : ReminderNotifier {
                override fun notify(record: ReminderRecord): Boolean = true
            },
            notificationGranted = { true },
            clock = { 100L },
            ledger = ledger
        )

        val result = store.add("喝水", 200L, zoneId = "UTC")

        assertEquals("reconciliation_required", result.getString("error_type"))
        assertTrue("reconciliation_persisted remains an explicit Boolean in the response",
            result.has("reconciliation_persisted"))
        assertFalse("a failed lookup cannot prove the reconciliation marker was persisted",
            result.getBoolean("reconciliation_persisted"))
    }

    @Test
    fun unrelatedReminderMarkerDoesNotClaimCurrentOperationWasPersisted() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("reminder_unrelated_reconciliation_marker", Context.MODE_PRIVATE)
            .apply { edit().clear().commit() }
        val ledger = object : ReminderLedger {
            override fun <T> transaction(block: (MutableList<ReminderRecord>) -> T): T =
                error("transaction must not run while another operation for the reminder is unresolved")

            override fun hasReconciliation(operationKey: String): Boolean = false

            override fun hasReconciliationForReminder(reminderId: String): Boolean =
                reminderId == "existing-reminder"
        }
        val store = ReminderStore(
            prefs = prefs,
            scheduler = CountingScheduler(),
            notifier = object : ReminderNotifier {
                override fun notify(record: ReminderRecord): Boolean = true
            },
            notificationGranted = { true },
            clock = { 100L },
            ledger = ledger
        )

        val result = store.pause("existing-reminder")

        assertEquals("reconciliation_required", result.getString("error_type"))
        assertEquals("pause:existing-reminder", result.getString("reconciliation_key"))
        assertTrue("reconciliation_persisted remains an explicit Boolean in the response",
            result.has("reconciliation_persisted"))
        assertFalse("a marker for another operation cannot confirm this operation key",
            result.getBoolean("reconciliation_persisted"))
    }

    @Test
    fun deliveredNotificationWithFailedCommitIsUnknownAndNotDeliveredTwice() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("reminder_trigger_commit_failure", Context.MODE_PRIVATE)
        val current = ReminderRecord(
            id = "trigger-commit-failure",
            title = "到点提醒",
            dueAtMs = 100L,
            zoneId = "UTC",
            dedupeKey = "trigger-commit-failure",
            revision = 4,
            status = ReminderStatus.SCHEDULED,
            deliveryMode = ScheduleOutcome.EXACT.wire,
            deliveryGuaranteed = true,
            updatedAtMs = 1L
        )
        val ledger = CommitFailingLedger(listOf(current))
        val notifier = CountingNotifier()
        val store = ReminderStore(
            prefs = prefs,
            scheduler = CountingScheduler(),
            notifier = notifier,
            notificationGranted = { true },
            clock = { 100L },
            ledger = ledger
        )

        assertFalse(store.onTrigger(current.id, current.revision))
        assertEquals(1, notifier.notifyCalls)
        assertEquals("trigger", ledger.markers.single().operation)

        assertFalse("the same delivery must remain unknown, not be reported delivered", store.onTrigger(current.id, current.revision))
        assertEquals("a durable reconciliation marker must suppress repeat notification", 1, notifier.notifyCalls)
    }

    @Test
    fun triggerPersistsOutboxBeforeNotificationAndRecoversAfterProcessDeath() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("reminder_trigger_process_death", Context.MODE_PRIVATE)
        val current = ReminderRecord(
            id = "trigger-process-death",
            title = "恢复提醒",
            dueAtMs = 100L,
            zoneId = "UTC",
            dedupeKey = "trigger-process-death",
            revision = 2,
            status = ReminderStatus.SCHEDULED,
            deliveryMode = ScheduleOutcome.EXACT.wire,
            deliveryGuaranteed = true,
            updatedAtMs = 1L
        )
        val ledger = CrashOnceAfterTransactionLedger(listOf(current))
        var outboxVisibleAtNotify = false
        var notifyCalls = 0
        val store = ReminderStore(
            prefs = prefs,
            scheduler = CountingScheduler(),
            notifier = object : ReminderNotifier {
                override fun notify(record: ReminderRecord): Boolean {
                    notifyCalls += 1
                    outboxVisibleAtNotify = ledger.hasReconciliation("trigger:${record.id}:${record.revision}")
                    return true
                }
            },
            notificationGranted = { true },
            clock = { 100L },
            ledger = ledger
        )

        try {
            store.onTrigger(current.id, current.revision)
            throw AssertionError("simulated process death must escape the store")
        } catch (_: SimulatedProcessDeath) {
            // A process death skips catch/finally reconciliation code.
        }

        assertTrue("notification must only run after its outbox marker commits", outboxVisibleAtNotify)
        assertEquals(1, notifyCalls)
        assertEquals("notification_outbox_pending", ledger.listReconciliations().single().detailCode)

        assertTrue("a redelivered alarm must complete the durable pending operation",
            store.onTrigger(current.id, current.revision))
        assertEquals(ReminderStatus.FIRED, ledger.records.single().status)
        assertTrue(ledger.listReconciliations().isEmpty())
    }

    @Test
    fun sqliteReconciliationMarkerSurvivesLedgerReopenAndIsIdempotent() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val databaseName = "reminder_reconcile_${UUID.randomUUID()}.db"
        val prefs = app.getSharedPreferences("reminder_reconcile_${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val first = SqliteReminderLedger(app, prefs, databaseName)
        val marker = ReminderReconciliation(
            operationKey = "trigger:reminder-1:3",
            operation = "trigger",
            reminderId = "reminder-1",
            revision = 3,
            createdAtMs = 123L
        )

        assertTrue(first.recordReconciliation(marker))
        assertTrue(first.recordReconciliation(marker))
        first.close()

        val reopened = SqliteReminderLedger(app, prefs, databaseName)
        try {
            assertTrue(reopened.hasReconciliation(marker.operationKey))
            assertEquals(listOf(marker), reopened.listReconciliations())
        } finally {
            reopened.close()
            app.deleteDatabase(databaseName)
        }
    }

    private class CountingScheduler : ReminderScheduler {
        var scheduleCalls = 0
        override fun schedule(record: ReminderRecord): ScheduleOutcome {
            scheduleCalls += 1
            return ScheduleOutcome.EXACT
        }

        override fun cancel(id: String) = Unit
    }

    private class CountingNotifier : ReminderNotifier {
        var notifyCalls = 0
        override fun notify(record: ReminderRecord): Boolean {
            notifyCalls += 1
            return true
        }
    }

    private class CommitFailingLedger(
        private val initialRecords: List<ReminderRecord> = emptyList()
    ) : ReminderLedger {
        val markers = mutableListOf<ReminderReconciliation>()

        override fun <T> transaction(block: (MutableList<ReminderRecord>) -> T): T {
            block(initialRecords.toMutableList())
            throw IllegalStateException("injected commit failure")
        }

        override fun recordReconciliation(marker: ReminderReconciliation): Boolean {
            if (markers.none { it.operationKey == marker.operationKey }) markers += marker
            return true
        }

        override fun hasReconciliation(operationKey: String): Boolean =
            markers.any { it.operationKey == operationKey }

        override fun listReconciliations(): List<ReminderReconciliation> = markers.toList()

        override fun updateReconciliation(marker: ReminderReconciliation): Boolean {
            val index = markers.indexOfFirst { it.operationKey == marker.operationKey }
            if (index >= 0) markers[index] = marker else markers += marker
            return true
        }
    }

    private class SimulatedProcessDeath : Error()

    private class CrashOnceAfterTransactionLedger(
        initialRecords: List<ReminderRecord>
    ) : ReminderLedger {
        var records = initialRecords.toMutableList()
            private set
        private val markers = mutableListOf<ReminderReconciliation>()
        private var crashNextTransaction = true

        override fun <T> transaction(block: (MutableList<ReminderRecord>) -> T): T {
            val working = records.toMutableList()
            val result = block(working)
            if (crashNextTransaction) {
                crashNextTransaction = false
                throw SimulatedProcessDeath()
            }
            records = working
            return result
        }

        override fun reserveReconciliation(marker: ReminderReconciliation): Boolean {
            if (markers.any { it.operationKey == marker.operationKey }) return false
            markers += marker
            return true
        }

        override fun recordReconciliation(marker: ReminderReconciliation): Boolean {
            if (markers.none { it.operationKey == marker.operationKey }) markers += marker
            return true
        }

        override fun updateReconciliation(marker: ReminderReconciliation): Boolean {
            val index = markers.indexOfFirst { it.operationKey == marker.operationKey }
            if (index >= 0) markers[index] = marker else markers += marker
            return true
        }

        override fun removeReconciliation(operationKey: String): Boolean {
            markers.removeAll { it.operationKey == operationKey }
            return true
        }

        override fun hasReconciliation(operationKey: String): Boolean =
            markers.any { it.operationKey == operationKey }

        override fun hasReconciliationForReminder(reminderId: String): Boolean =
            markers.any { it.reminderId == reminderId }

        override fun listReconciliations(): List<ReminderReconciliation> = markers.toList()
    }

    @Test
    fun throwingNotifierMarksOutcomeUnknownAndBlocksRepeatDelivery() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("reminder_trigger_throwing_notifier", Context.MODE_PRIVATE)
        val current = ReminderRecord(
            id = "trigger-throwing-notifier",
            title = "异常提醒",
            dueAtMs = 100L,
            zoneId = "UTC",
            dedupeKey = "trigger-throwing-notifier",
            revision = 5,
            status = ReminderStatus.SCHEDULED,
            deliveryMode = ScheduleOutcome.EXACT.wire,
            deliveryGuaranteed = true,
            updatedAtMs = 1L
        )
        val ledger = InMemoryReconciliationLedger(listOf(current))
        var notifyCalls = 0
        val store = ReminderStore(
            prefs = prefs,
            scheduler = CountingScheduler(),
            notifier = object : ReminderNotifier {
                override fun notify(record: ReminderRecord): Boolean {
                    notifyCalls += 1
                    throw IllegalStateException("binder dead during notify")
                }
            },
            notificationGranted = { true },
            clock = { 100L },
            ledger = ledger
        )

        assertFalse(store.onTrigger(current.id, current.revision))
        assertEquals(1, notifyCalls)
        assertEquals("notification_outcome_unknown", ledger.listReconciliations().single().detailCode)
        assertFalse(store.onTrigger(current.id, current.revision))
        assertEquals("unknown notification outcome must not replay", 1, notifyCalls)
    }

    @Test
    fun earlyFalseDoesNotEraseConcurrentTerminalReconciliationMarker() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("reminder_trigger_concurrent_marker", Context.MODE_PRIVATE)
        val current = ReminderRecord(
            id = "trigger-concurrent",
            title = "并发提醒",
            dueAtMs = 100L,
            zoneId = "UTC",
            dedupeKey = "trigger-concurrent",
            revision = 1,
            status = ReminderStatus.SCHEDULED,
            deliveryMode = ScheduleOutcome.EXACT.wire,
            deliveryGuaranteed = true,
            updatedAtMs = 1L
        )
        val ledger = ConcurrentTerminalMarkerLedger(listOf(current))
        val store = ReminderStore(
            prefs = prefs,
            scheduler = CountingScheduler(),
            notifier = CountingNotifier(),
            notificationGranted = { true },
            clock = { 100L },
            ledger = ledger
        )

        assertFalse(store.onTrigger(current.id, current.revision))
        assertEquals("ledger_commit_failed", ledger.listReconciliations().single().detailCode)
    }

    private class InMemoryReconciliationLedger(
        initialRecords: List<ReminderRecord>
    ) : ReminderLedger {
        private var records = initialRecords.toMutableList()
        private val markers = mutableListOf<ReminderReconciliation>()

        override fun <T> transaction(block: (MutableList<ReminderRecord>) -> T): T {
            val working = records.toMutableList()
            val result = block(working)
            records = working
            return result
        }

        override fun reserveReconciliation(marker: ReminderReconciliation): Boolean {
            if (markers.any { it.operationKey == marker.operationKey }) return false
            markers += marker
            return true
        }

        override fun updateReconciliation(marker: ReminderReconciliation): Boolean {
            val index = markers.indexOfFirst { it.operationKey == marker.operationKey }
            if (index >= 0) markers[index] = marker else markers += marker
            return true
        }

        override fun removeReconciliation(operationKey: String): Boolean {
            markers.removeAll { it.operationKey == operationKey }
            return true
        }

        override fun hasReconciliation(operationKey: String): Boolean =
            markers.any { it.operationKey == operationKey }

        override fun hasReconciliationForReminder(reminderId: String): Boolean =
            markers.any { it.reminderId == reminderId }

        override fun listReconciliations(): List<ReminderReconciliation> = markers.toList()
    }

    private class ConcurrentTerminalMarkerLedger(
        initialRecords: List<ReminderRecord>
    ) : ReminderLedger {
        private val delegate = InMemoryReconciliationLedger(initialRecords)
        private var flipped = false

        override fun <T> transaction(block: (MutableList<ReminderRecord>) -> T): T {
            if (!flipped) {
                flipped = true
                delegate.listReconciliations().firstOrNull()?.let { existing ->
                    delegate.updateReconciliation(existing.copy(detailCode = "ledger_commit_failed"))
                }
            }
            return delegate.transaction(block)
        }

        override fun reserveReconciliation(marker: ReminderReconciliation) = delegate.reserveReconciliation(marker)
        override fun updateReconciliation(marker: ReminderReconciliation) = delegate.updateReconciliation(marker)
        override fun removeReconciliation(operationKey: String) = delegate.removeReconciliation(operationKey)
        override fun hasReconciliation(operationKey: String) = delegate.hasReconciliation(operationKey)
        override fun hasReconciliationForReminder(reminderId: String) = delegate.hasReconciliationForReminder(reminderId)
        override fun listReconciliations() = delegate.listReconciliations()
    }
}

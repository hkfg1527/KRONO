package com.example.myapplication.agent.toolbox

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.UUID

/** Models the per-process SharedPreferences cache used by the default and :runtime processes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReminderLedgerProcessSafetyTest {
    @Test
    fun firstSqliteTransactionImportsExistingReconciliationPreferences() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val legacyPrefs = app.getSharedPreferences(
            "reminder-reconciliation-migration-${UUID.randomUUID()}",
            Context.MODE_PRIVATE,
        )
        val marker = ReminderReconciliation(
            operationKey = "trigger:legacy-reminder:4",
            operation = "trigger",
            reminderId = "legacy-reminder",
            revision = 4,
            createdAtMs = 7L,
        )
        legacyPrefs.edit().putString(
            ReminderStore.KEY_RECONCILIATIONS,
            org.json.JSONArray().put(
                org.json.JSONObject().apply {
                    put("operation_key", marker.operationKey)
                    put("operation", marker.operation)
                    put("reminder_id", marker.reminderId)
                    put("revision", marker.revision)
                    put("created_at_ms", marker.createdAtMs)
                    put("detail_code", marker.detailCode)
                }
            ).toString()
        ).commit()
        // Keep the Robolectric database path short on Windows; the test sandbox path is already long.
        val dbName = "r.db"
        val ledger = SqliteReminderLedger(app, legacyPrefs, dbName)
        try {
            // Migration is intentionally performed inside the first durable transaction.
            ledger.transaction { }
            assertTrue(ledger.hasReconciliation(marker.operationKey))
            assertEquals(listOf(marker), ledger.listReconciliations())
        } finally {
            ledger.close()
            app.deleteDatabase(dbName)
        }
    }

    @Test
    fun firstSqliteTransactionImportsExistingReminderPreferences() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val backing = SharedBacking()
        val existing = ReminderRecord(
            id = "previous-install-reminder",
            title = "旧版本留下的提醒",
            dueAtMs = 5_000L,
            zoneId = "UTC",
            dedupeKey = "old-key",
            revision = 1,
            status = ReminderStatus.SCHEDULED,
            deliveryMode = ScheduleOutcome.UNSCHEDULED.wire,
            deliveryGuaranteed = false,
            updatedAtMs = 1L
        )
        backing.write(ReminderStore.KEY_RECORDS, org.json.JSONArray().put(existing.toJson()).toString())
        val legacyPrefs = ProcessCachedPreferences(backing)
        val dbName = "reminder-migration-${UUID.randomUUID()}.db"
        val ledger = SqliteReminderLedger(app, legacyPrefs, dbName)
        val store = ReminderStore(legacyPrefs, NoopScheduler(), NoopNotifier(), { true }, { 1L }, ledger)
        try {
            assertEquals(1, store.list(includeHistory = true).getInt("count"))
            assertEquals("previous-install-reminder", store.list().getJSONArray("items")
                .getJSONObject(0).getString("id"))
        } finally {
            ledger.close()
            app.deleteDatabase(dbName)
        }
    }

    @Test
    fun separateProcessPreferenceCachesDoNotLoseConcurrentReminderWrites() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val backing = SharedBacking()
        val processA = ProcessCachedPreferences(backing)
        val processB = ProcessCachedPreferences(backing)
        val scheduler = NoopScheduler()
        val dbName = "reminder-ledger-${UUID.randomUUID()}.db"
        val ledgerA = SqliteReminderLedger(app, processA, dbName)
        val ledgerB = SqliteReminderLedger(app, processB, dbName)
        val storeA = ReminderStore(processA, scheduler, NoopNotifier(), { true }, { 1L }, ledgerA)
        val storeB = ReminderStore(processB, scheduler, NoopNotifier(), { true }, { 1L }, ledgerB)

        try {
            val start = CountDownLatch(1)
            val done = CountDownLatch(2)
            val failures = ConcurrentLinkedQueue<Throwable>()
            val pool = Executors.newFixedThreadPool(2)
            try {
                pool.submit {
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        storeA.add("晨间提醒", 10_000L, zoneId = "UTC")
                    } catch (failure: Throwable) {
                        failures += failure
                    } finally {
                        done.countDown()
                    }
                }
                pool.submit {
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        storeB.add("晚间提醒", 20_000L, zoneId = "UTC")
                    } catch (failure: Throwable) {
                        failures += failure
                    } finally {
                        done.countDown()
                    }
                }
                start.countDown()
                org.junit.Assert.assertTrue("store transactions did not finish", done.await(10, TimeUnit.SECONDS))
                org.junit.Assert.assertTrue("ledger transaction failed: $failures", failures.isEmpty())
            } finally {
                pool.shutdownNow()
            }

            assertEquals("writes from separate process caches must both survive", 2,
                storeA.list(includeHistory = true).getInt("count"))
        } finally {
            ledgerA.close()
            ledgerB.close()
            app.deleteDatabase(dbName)
        }
    }

    @Test
    fun upgradesRealSqliteV1DatabaseToV3WithoutLosingReminders() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val dbName = "rem-v1-${UUID.randomUUID()}.db"
        val dbFile = app.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()
        val existing = ReminderRecord(
            id = "v1-row",
            title = "v1 reminder",
            dueAtMs = 90_000L,
            zoneId = "UTC",
            dedupeKey = "v1-key",
            revision = 1,
            status = ReminderStatus.SCHEDULED,
            deliveryMode = ScheduleOutcome.INEXACT.wire,
            deliveryGuaranteed = false,
            updatedAtMs = 10L,
        )
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
            db.execSQL(
                "CREATE TABLE ${SqliteReminderLedger.TABLE_NAME} (" +
                    "${SqliteReminderLedger.COLUMN_ID} INTEGER PRIMARY KEY CHECK (${SqliteReminderLedger.COLUMN_ID} = 1), " +
                    "${SqliteReminderLedger.COLUMN_RECORDS} TEXT NOT NULL)"
            )
            db.execSQL(
                "INSERT INTO ${SqliteReminderLedger.TABLE_NAME} " +
                    "(${SqliteReminderLedger.COLUMN_ID}, ${SqliteReminderLedger.COLUMN_RECORDS}) VALUES (1, ?)",
                arrayOf(org.json.JSONArray().put(existing.toJson()).toString()),
            )
            db.version = 1
        }
        val prefs = app.getSharedPreferences("rem-v1-prefs-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val ledger = SqliteReminderLedger(app, prefs, dbName)
        try {
            val loaded = ledger.transaction { it.toList() }
            assertEquals(listOf("v1-row"), loaded.map { it.id })
            android.database.sqlite.SQLiteDatabase.openDatabase(
                dbFile.path,
                null,
                android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
            ).use { db ->
                assertEquals(SqliteReminderLedger.DB_VERSION, db.version)
                val tables = mutableSetOf<String>()
                db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use { c ->
                    while (c.moveToNext()) tables += c.getString(0)
                }
                assertTrue(tables.contains(SqliteReminderLedger.RECONCILIATION_TABLE))
                assertTrue(tables.contains(SqliteReminderLedger.META_TABLE))
            }
        } finally {
            ledger.close()
            app.deleteDatabase(dbName)
        }
    }

    @Test
    fun upgradesRealSqliteV2DatabaseToV3WithoutLosingRemindersOrReconciliations() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val dbName = "rem-v2-${UUID.randomUUID()}.db"
        val dbFile = app.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()
        val existing = ReminderRecord(
            id = "v2-row",
            title = "v2 reminder",
            dueAtMs = 95_000L,
            zoneId = "UTC",
            dedupeKey = "v2-key",
            revision = 2,
            status = ReminderStatus.SCHEDULED,
            deliveryMode = ScheduleOutcome.EXACT.wire,
            deliveryGuaranteed = true,
            updatedAtMs = 20L,
        )
        val marker = ReminderReconciliation(
            operationKey = "trigger:v2-row:2",
            operation = "trigger",
            reminderId = "v2-row",
            revision = 2,
            createdAtMs = 21L,
            detailCode = "notification_outcome_unknown",
        )
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
            db.execSQL(
                "CREATE TABLE ${SqliteReminderLedger.TABLE_NAME} (" +
                    "${SqliteReminderLedger.COLUMN_ID} INTEGER PRIMARY KEY CHECK (${SqliteReminderLedger.COLUMN_ID} = 1), " +
                    "${SqliteReminderLedger.COLUMN_RECORDS} TEXT NOT NULL)"
            )
            db.execSQL(
                "CREATE TABLE ${SqliteReminderLedger.RECONCILIATION_TABLE} (" +
                    "${SqliteReminderLedger.COLUMN_OPERATION_KEY} TEXT PRIMARY KEY, " +
                    "${SqliteReminderLedger.COLUMN_OPERATION} TEXT NOT NULL, " +
                    "${SqliteReminderLedger.COLUMN_REMINDER_ID} TEXT, " +
                    "${SqliteReminderLedger.COLUMN_REVISION} INTEGER, " +
                    "${SqliteReminderLedger.COLUMN_CREATED_AT} INTEGER NOT NULL, " +
                    "${SqliteReminderLedger.COLUMN_DETAIL} TEXT NOT NULL)"
            )
            db.execSQL(
                "INSERT INTO ${SqliteReminderLedger.TABLE_NAME} " +
                    "(${SqliteReminderLedger.COLUMN_ID}, ${SqliteReminderLedger.COLUMN_RECORDS}) VALUES (1, ?)",
                arrayOf(org.json.JSONArray().put(existing.toJson()).toString()),
            )
            db.execSQL(
                "INSERT INTO ${SqliteReminderLedger.RECONCILIATION_TABLE} " +
                    "(${SqliteReminderLedger.COLUMN_OPERATION_KEY}, ${SqliteReminderLedger.COLUMN_OPERATION}, " +
                    "${SqliteReminderLedger.COLUMN_REMINDER_ID}, ${SqliteReminderLedger.COLUMN_REVISION}, " +
                    "${SqliteReminderLedger.COLUMN_CREATED_AT}, ${SqliteReminderLedger.COLUMN_DETAIL}) " +
                    "VALUES (?, ?, ?, ?, ?, ?)",
                arrayOf<Any?>(
                    marker.operationKey,
                    marker.operation,
                    marker.reminderId,
                    marker.revision,
                    marker.createdAtMs,
                    marker.detailCode,
                ),
            )
            db.version = 2
        }
        val prefs = app.getSharedPreferences("rem-v2-prefs-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val ledger = SqliteReminderLedger(app, prefs, dbName)
        try {
            val loaded = ledger.transaction { it.toList() }
            assertEquals(listOf("v2-row"), loaded.map { it.id })
            assertEquals(listOf(marker), ledger.listReconciliations())
            android.database.sqlite.SQLiteDatabase.openDatabase(
                dbFile.path,
                null,
                android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
            ).use { db ->
                assertEquals(SqliteReminderLedger.DB_VERSION, db.version)
                val metaValue = db.rawQuery(
                    "SELECT ${SqliteReminderLedger.COLUMN_META_VALUE} FROM ${SqliteReminderLedger.META_TABLE} " +
                        "WHERE ${SqliteReminderLedger.COLUMN_META_KEY} = ?",
                    arrayOf(SqliteReminderLedger.RECONCILIATION_MIGRATION_KEY),
                ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
                assertEquals("1", metaValue)
                val indexes = mutableSetOf<String>()
                db.rawQuery("SELECT name FROM sqlite_master WHERE type='index'", null).use { c ->
                    while (c.moveToNext()) indexes += c.getString(0)
                }
                assertTrue(indexes.contains(SqliteReminderLedger.INDEX_RECONCILIATION_REMINDER_ID))
                assertTrue(indexes.contains(SqliteReminderLedger.INDEX_RECONCILIATION_CREATED_AT))
            }
        } finally {
            ledger.close()
            app.deleteDatabase(dbName)
        }
    }

    @Test
    fun reconciliationIndexesAndBoundedPruningPreserveActiveAndUnknownMarkers() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val dbName = "rem-prune-${UUID.randomUUID()}.db"
        val dbFile = app.getDatabasePath(dbName)
        val prefs = app.getSharedPreferences("rem-prune-prefs-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val ledger = SqliteReminderLedger(app, prefs, dbName)
        try {
            val activePending = ReminderReconciliation("op-pending", "trigger", "r1", 1, 10L, "notification_outbox_pending")
            val activeUnknown = ReminderReconciliation("op-unknown", "trigger", "r1", 2, 11L, "notification_outcome_unknown")
            val activeCommitFailed = ReminderReconciliation("op-failed", "add", "r2", 1, 12L, "ledger_commit_failed")
            val oldResolved = ReminderReconciliation("op-old-resolved", "trigger", "r3", 1, 20L, "resolved")
            val newerCompleted = ReminderReconciliation("op-new-completed", "trigger", "r4", 1, 90L, "completed")
            val newestCancelled = ReminderReconciliation("op-new-cancelled", "cancel", "r5", 1, 95L, "cancelled")

            listOf(activePending, activeUnknown, activeCommitFailed, oldResolved, newerCompleted, newestCancelled)
                .forEach { assertTrue(ledger.recordReconciliation(it)) }

            android.database.sqlite.SQLiteDatabase.openDatabase(
                dbFile.path,
                null,
                android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
            ).use { db ->
                val indexes = mutableSetOf<String>()
                db.rawQuery("SELECT name FROM sqlite_master WHERE type='index'", null).use { c ->
                    while (c.moveToNext()) indexes += c.getString(0)
                }
                assertTrue(indexes.contains(SqliteReminderLedger.INDEX_RECONCILIATION_REMINDER_ID))
                assertTrue(indexes.contains(SqliteReminderLedger.INDEX_RECONCILIATION_CREATED_AT))
            }

            assertEquals(activeUnknown, ledger.findReconciliation("op-unknown"))
            assertEquals(null, ledger.findReconciliation("missing"))
            assertTrue(ledger.hasOtherReconciliationForReminder("r1", "op-pending"))
            assertTrue(!ledger.hasOtherReconciliationForReminder("r2", "op-failed"))

            // Age cutoff = 100 - 50 = 50 deletes oldResolved (20); maxTerminalCount = 1 deletes newerCompleted (90).
            val removed = ledger.pruneReconciliations(maxAgeMs = 50L, maxTerminalCount = 1, nowMs = 100L)
            assertEquals(2, removed)
            assertEquals(
                setOf("op-pending", "op-unknown", "op-failed", "op-new-cancelled"),
                ledger.listReconciliations().map { it.operationKey }.toSet()
            )
        } finally {
            ledger.close()
            app.deleteDatabase(dbName)
        }
    }

    @Test
    fun sharedPreferencesLedgerPrunesOnlyOldOrExcessTerminalMarkers() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("rem-sp-prune-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val ledger = SharedPreferencesReminderLedger(prefs)
        ledger.recordReconciliation(ReminderReconciliation("a", "trigger", "r1", 1, 1L, "notification_outbox_pending"))
        ledger.recordReconciliation(ReminderReconciliation("b", "trigger", "r2", 1, 2L, "ledger_commit_failed"))
        ledger.recordReconciliation(ReminderReconciliation("c", "trigger", "r3", 1, 10L, "resolved"))
        ledger.recordReconciliation(ReminderReconciliation("d", "trigger", "r4", 1, 80L, "superseded"))
        ledger.recordReconciliation(ReminderReconciliation("e", "trigger", "r5", 1, 90L, "completed"))

        val removed = ledger.pruneReconciliations(maxAgeMs = 50L, maxTerminalCount = 1, nowMs = 100L)
        assertEquals(2, removed)
        assertEquals(
            setOf("a", "b", "e"),
            ledger.listReconciliations().map { it.operationKey }.toSet()
        )
    }

    private class NoopScheduler : ReminderScheduler {
        override fun schedule(record: ReminderRecord) = ScheduleOutcome.EXACT
        override fun cancel(id: String) = Unit
    }

    private class NoopNotifier : ReminderNotifier {
        override fun notify(record: ReminderRecord) = true
    }

    private class SharedBacking {
        private val values = mutableMapOf<String, String?>()

        @Synchronized fun read(key: String): String? = values[key]
        @Synchronized fun write(key: String, value: String?) { values[key] = value }
    }

    /** Each instance keeps its own stale view until that same instance commits a write. */
    private class ProcessCachedPreferences(private val backing: SharedBacking) : SharedPreferences {
        private val cache = mutableMapOf<String, String?>().apply {
            backing.read(ReminderStore.KEY_RECORDS)?.let { put(ReminderStore.KEY_RECORDS, it) }
        }

        override fun getAll(): MutableMap<String, *> = cache.toMutableMap()
        override fun getString(key: String, defValue: String?): String? = cache[key] ?: defValue
        override fun getStringSet(key: String, defValues: MutableSet<String>?) = defValues
        override fun getInt(key: String, defValue: Int) = defValue
        override fun getLong(key: String, defValue: Long) = defValue
        override fun getFloat(key: String, defValue: Float) = defValue
        override fun getBoolean(key: String, defValue: Boolean) = defValue
        override fun contains(key: String) = cache.containsKey(key)
        override fun edit(): SharedPreferences.Editor = Editor()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class Editor : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, String?>()
            override fun putString(key: String, value: String?): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = this
            override fun putInt(key: String, value: Int) = this
            override fun putLong(key: String, value: Long) = this
            override fun putFloat(key: String, value: Float) = this
            override fun putBoolean(key: String, value: Boolean) = this
            override fun remove(key: String): SharedPreferences.Editor = apply { pending[key] = null }
            override fun clear(): SharedPreferences.Editor = this
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                pending.forEach { (key, value) ->
                    backing.write(key, value)
                    if (value == null) cache.remove(key) else cache[key] = value
                }
                pending.clear()
            }
        }
    }
}

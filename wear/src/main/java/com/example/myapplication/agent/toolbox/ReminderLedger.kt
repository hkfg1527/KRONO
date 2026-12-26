package com.example.myapplication.agent.toolbox

import android.content.Context
import android.content.ContentValues
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.provider.BaseColumns
import org.json.JSONArray
import java.util.concurrent.ConcurrentHashMap

/** Serializes one reminder read/modify/write operation against durable storage. */
interface ReminderLedger {
    fun <T> transaction(block: (MutableList<ReminderRecord>) -> T): T

    /**
     * Records that an external alarm/notification side effect may have happened while the
     * following ledger commit failed.  This is deliberately separate from [transaction]: a
     * failed commit cannot be made successful by retrying the original mutation, but a fresh
     * small write can usually preserve a recovery marker.  Implementations must fail closed when
     * they cannot persist the marker and callers must expose that fact to the user.
     */
    fun recordReconciliation(marker: ReminderReconciliation): Boolean = false

    /** Atomically writes a new marker only when no process already owns this operation key. */
    fun reserveReconciliation(marker: ReminderReconciliation): Boolean =
        if (hasReconciliation(marker.operationKey)) false else recordReconciliation(marker)

    /** Replaces the outcome for a previously reserved operation marker. */
    fun updateReconciliation(marker: ReminderReconciliation): Boolean = recordReconciliation(marker)

    /** Removes a resolved operation marker. Returning true for an absent row is idempotent. */
    fun removeReconciliation(operationKey: String): Boolean = false

    fun findReconciliation(operationKey: String): ReminderReconciliation? =
        listReconciliations().firstOrNull { it.operationKey == operationKey }

    fun hasReconciliation(operationKey: String): Boolean = false

    fun hasReconciliationForReminder(reminderId: String): Boolean = false

    fun listReconciliations(): List<ReminderReconciliation> = emptyList()
}

data class ReminderReconciliation(
    val operationKey: String,
    val operation: String,
    val reminderId: String?,
    val revision: Int?,
    val createdAtMs: Long,
    val detailCode: String = "ledger_commit_failed"
)

private fun ReminderReconciliation.toJson() = org.json.JSONObject().apply {
    put("operation_key", operationKey)
    put("operation", operation)
    if (reminderId == null) put("reminder_id", org.json.JSONObject.NULL) else put("reminder_id", reminderId)
    if (revision == null) put("revision", org.json.JSONObject.NULL) else put("revision", revision)
    put("created_at_ms", createdAtMs)
    put("detail_code", detailCode)
}

private fun reminderReconciliationFromJson(obj: org.json.JSONObject): ReminderReconciliation = ReminderReconciliation(
    operationKey = obj.getString("operation_key"),
    operation = obj.getString("operation"),
    reminderId = obj.optString("reminder_id").takeIf { it.isNotBlank() && it != "null" },
    revision = if (obj.isNull("revision")) null else obj.optInt("revision"),
    createdAtMs = obj.getLong("created_at_ms"),
    detailCode = obj.optString("detail_code", "ledger_commit_failed")
)

/** Compatibility backend for isolated unit tests and existing direct constructors. */
internal class SharedPreferencesReminderLedger(
    private val prefs: SharedPreferences
) : ReminderLedger {
    override fun <T> transaction(block: (MutableList<ReminderRecord>) -> T): T =
        synchronized(PROCESS_LOCK) {
            val before = load()
            val records = before.toMutableList()
            val result = block(records)
            if (records != before) {
                val encoded = JSONArray().apply { records.forEach { put(it.toJson()) } }.toString()
                check(prefs.edit().putString(ReminderStore.KEY_RECORDS, encoded).commit()) {
                    "无法保存提醒记录"
                }
            }
            result
        }

    override fun recordReconciliation(marker: ReminderReconciliation): Boolean = synchronized(PROCESS_LOCK) {
        val markers = readReconciliations().toMutableList()
        if (markers.none { it.operationKey == marker.operationKey }) markers += marker
        val encoded = JSONArray().apply { markers.forEach { put(it.toJson()) } }.toString()
        prefs.edit().putString(ReminderStore.KEY_RECONCILIATIONS, encoded).commit()
    }

    override fun reserveReconciliation(marker: ReminderReconciliation): Boolean = synchronized(PROCESS_LOCK) {
        val markers = readReconciliations().toMutableList()
        if (markers.any { it.operationKey == marker.operationKey }) return@synchronized false
        markers += marker
        val encoded = JSONArray().apply { markers.forEach { put(it.toJson()) } }.toString()
        prefs.edit().putString(ReminderStore.KEY_RECONCILIATIONS, encoded).commit()
    }

    override fun updateReconciliation(marker: ReminderReconciliation): Boolean = synchronized(PROCESS_LOCK) {
        val markers = readReconciliations().toMutableList()
        val index = markers.indexOfFirst { it.operationKey == marker.operationKey }
        if (index >= 0) markers[index] = marker else markers += marker
        val encoded = JSONArray().apply { markers.forEach { put(it.toJson()) } }.toString()
        prefs.edit().putString(ReminderStore.KEY_RECONCILIATIONS, encoded).commit()
    }

    override fun removeReconciliation(operationKey: String): Boolean = synchronized(PROCESS_LOCK) {
        val markers = readReconciliations().filterNot { it.operationKey == operationKey }
        val encoded = JSONArray().apply { markers.forEach { put(it.toJson()) } }.toString()
        prefs.edit().putString(ReminderStore.KEY_RECONCILIATIONS, encoded).commit()
    }

    override fun hasReconciliation(operationKey: String): Boolean = synchronized(PROCESS_LOCK) {
        readReconciliations().any { it.operationKey == operationKey }
    }

    override fun hasReconciliationForReminder(reminderId: String): Boolean = synchronized(PROCESS_LOCK) {
        readReconciliations().any { it.reminderId == reminderId }
    }

    override fun listReconciliations(): List<ReminderReconciliation> = synchronized(PROCESS_LOCK) {
        readReconciliations()
    }

    private fun load(): List<ReminderRecord> {
        val raw = prefs.getString(ReminderStore.KEY_RECORDS, "[]") ?: "[]"
        val array = runCatching { JSONArray(raw) }.getOrElse { return emptyList() }
        return buildList(array.length()) {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                runCatching { ReminderRecord.fromJson(item) }.getOrNull()?.let(::add)
            }
        }
    }

    private fun readReconciliations(): List<ReminderReconciliation> {
        val raw = prefs.getString(ReminderStore.KEY_RECONCILIATIONS, "[]") ?: "[]"
        val array = runCatching { JSONArray(raw) }.getOrElse { return emptyList() }
        return buildList(array.length()) {
            for (index in 0 until array.length()) {
                array.optJSONObject(index)?.let { runCatching { reminderReconciliationFromJson(it) }.getOrNull() }
                    ?.let(::add)
            }
        }
    }

    private companion object {
        val PROCESS_LOCK = Any()
    }
}

/**
 * Cross-process reminder ledger. SQLite's write transaction is the serialization boundary shared
 * by the default process, `:runtime`, and the AlarmManager receiver. The legacy SharedPreferences
 * value is imported once while holding that same database transaction; after migration SQLite is
 * the only live source of truth.
 */
internal class SqliteReminderLedger(
    context: Context,
    private val legacyPrefs: SharedPreferences,
    databaseName: String = DATABASE_NAME
) : ReminderLedger {
    private val localLock = processLocks.computeIfAbsent(
        context.applicationContext.getDatabasePath(databaseName).absoluteFile.path
    ) { Any() }
    private val helper = object : SQLiteOpenHelper(context.applicationContext, databaseName, null, DB_VERSION) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE $TABLE_NAME (" +
                    "$COLUMN_ID INTEGER PRIMARY KEY CHECK ($COLUMN_ID = 1), " +
                    "$COLUMN_RECORDS TEXT NOT NULL)"
            )
            db.execSQL(
                "CREATE TABLE $RECONCILIATION_TABLE (" +
                    "$COLUMN_OPERATION_KEY TEXT PRIMARY KEY, " +
                    "$COLUMN_OPERATION TEXT NOT NULL, " +
                    "$COLUMN_REMINDER_ID TEXT, " +
                    "$COLUMN_REVISION INTEGER, " +
                    "$COLUMN_CREATED_AT INTEGER NOT NULL, " +
                    "$COLUMN_DETAIL TEXT NOT NULL)"
            )
            db.execSQL(
                "CREATE TABLE $META_TABLE (" +
                    "$COLUMN_META_KEY TEXT PRIMARY KEY, " +
                    "$COLUMN_META_VALUE TEXT NOT NULL)"
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 1) onCreate(db)
            if (oldVersion < 2) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS $RECONCILIATION_TABLE (" +
                        "$COLUMN_OPERATION_KEY TEXT PRIMARY KEY, " +
                        "$COLUMN_OPERATION TEXT NOT NULL, " +
                        "$COLUMN_REMINDER_ID TEXT, " +
                        "$COLUMN_REVISION INTEGER, " +
                        "$COLUMN_CREATED_AT INTEGER NOT NULL, " +
                        "$COLUMN_DETAIL TEXT NOT NULL)"
                )
            }
            if (oldVersion < 3) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS $META_TABLE (" +
                        "$COLUMN_META_KEY TEXT PRIMARY KEY, " +
                        "$COLUMN_META_VALUE TEXT NOT NULL)"
                )
            }
        }
    }

    override fun <T> transaction(block: (MutableList<ReminderRecord>) -> T): T {
        return synchronized(localLock) {
            val db = helper.writableDatabase
            db.beginTransaction()
            try {
                val before = readOrMigrate(db)
                val records = before.toMutableList()
                val result = block(records)
                if (records != before) write(db, records)
                db.setTransactionSuccessful()
                result
            } finally {
                db.endTransaction()
            }
        }
    }

    internal fun close() = synchronized(localLock) { helper.close() }

    // Reconciliation checks may open the database before the first transaction.
    // Serialize those opens and writes across helpers for the same file. The monitor
    // is reentrant because the transaction also checks for pending reconciliation.
    private inline fun tryJournalWrite(write: () -> Boolean): Boolean =
        runCatching { synchronized(localLock, write) }.getOrDefault(false)

    override fun recordReconciliation(marker: ReminderReconciliation): Boolean {
        return tryJournalWrite {
            val db = helper.writableDatabase
            db.beginTransaction()
            try {
                db.execSQL(
                    "INSERT OR IGNORE INTO $RECONCILIATION_TABLE " +
                        "($COLUMN_OPERATION_KEY, $COLUMN_OPERATION, $COLUMN_REMINDER_ID, " +
                        "$COLUMN_REVISION, $COLUMN_CREATED_AT, $COLUMN_DETAIL) VALUES (?, ?, ?, ?, ?, ?)",
                    arrayOf(
                        marker.operationKey,
                        marker.operation,
                        marker.reminderId,
                        marker.revision,
                        marker.createdAtMs,
                        marker.detailCode
                    )
                )
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            true
        }
    }

    override fun reserveReconciliation(marker: ReminderReconciliation): Boolean = tryJournalWrite {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val values = ContentValues().apply {
                put(COLUMN_OPERATION_KEY, marker.operationKey)
                put(COLUMN_OPERATION, marker.operation)
                put(COLUMN_REMINDER_ID, marker.reminderId)
                if (marker.revision == null) putNull(COLUMN_REVISION) else put(COLUMN_REVISION, marker.revision)
                put(COLUMN_CREATED_AT, marker.createdAtMs)
                put(COLUMN_DETAIL, marker.detailCode)
            }
            val inserted = db.insertWithOnConflict(
                RECONCILIATION_TABLE,
                null,
                values,
                SQLiteDatabase.CONFLICT_IGNORE
            ) != -1L
            db.setTransactionSuccessful()
            inserted
        } finally {
            db.endTransaction()
        }
    }

    override fun updateReconciliation(marker: ReminderReconciliation): Boolean = tryJournalWrite {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val values = ContentValues().apply {
                put(COLUMN_OPERATION, marker.operation)
                put(COLUMN_REMINDER_ID, marker.reminderId)
                if (marker.revision == null) putNull(COLUMN_REVISION) else put(COLUMN_REVISION, marker.revision)
                put(COLUMN_CREATED_AT, marker.createdAtMs)
                put(COLUMN_DETAIL, marker.detailCode)
            }
            val updated = db.update(
                RECONCILIATION_TABLE,
                values,
                "$COLUMN_OPERATION_KEY = ?",
                arrayOf(marker.operationKey)
            )
            if (updated == 0) {
                values.put(COLUMN_OPERATION_KEY, marker.operationKey)
                check(db.insertWithOnConflict(RECONCILIATION_TABLE, null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1L)
            }
            db.setTransactionSuccessful()
            true
        } finally {
            db.endTransaction()
        }
    }

    override fun removeReconciliation(operationKey: String): Boolean = tryJournalWrite {
        helper.writableDatabase.delete(
            RECONCILIATION_TABLE,
            "$COLUMN_OPERATION_KEY = ?",
            arrayOf(operationKey)
        )
        true
    }

    override fun hasReconciliation(operationKey: String): Boolean = synchronized(localLock) {
        val db = helper.readableDatabase
        db.query(
            RECONCILIATION_TABLE,
            arrayOf(COLUMN_OPERATION_KEY),
            "$COLUMN_OPERATION_KEY = ?",
            arrayOf(operationKey),
            null, null, null, "1"
        ).use { it.moveToFirst() }
    }

    override fun hasReconciliationForReminder(reminderId: String): Boolean = synchronized(localLock) {
        val db = helper.readableDatabase
        db.query(
            RECONCILIATION_TABLE,
            arrayOf(COLUMN_OPERATION_KEY),
            "$COLUMN_REMINDER_ID = ?",
            arrayOf(reminderId),
            null, null, null, "1"
        ).use { it.moveToFirst() }
    }

    override fun listReconciliations(): List<ReminderReconciliation> = synchronized(localLock) {
        val db = helper.readableDatabase
        db.query(RECONCILIATION_TABLE, null, null, null, null, null, "$COLUMN_CREATED_AT ASC").use { cursor ->
            buildList(cursor.count) {
                val key = cursor.getColumnIndexOrThrow(COLUMN_OPERATION_KEY)
                val op = cursor.getColumnIndexOrThrow(COLUMN_OPERATION)
                val id = cursor.getColumnIndexOrThrow(COLUMN_REMINDER_ID)
                val rev = cursor.getColumnIndexOrThrow(COLUMN_REVISION)
                val created = cursor.getColumnIndexOrThrow(COLUMN_CREATED_AT)
                val detail = cursor.getColumnIndexOrThrow(COLUMN_DETAIL)
                while (cursor.moveToNext()) add(
                    ReminderReconciliation(
                        operationKey = cursor.getString(key),
                        operation = cursor.getString(op),
                        reminderId = cursor.getString(id),
                        revision = if (cursor.isNull(rev)) null else cursor.getInt(rev),
                        createdAtMs = cursor.getLong(created),
                        detailCode = cursor.getString(detail)
                    )
                )
            }
        }
    }

    private fun readOrMigrate(db: SQLiteDatabase): List<ReminderRecord> {
        val records = db.rawQuery("SELECT $COLUMN_RECORDS FROM $TABLE_NAME WHERE $COLUMN_ID = 1", null).use { cursor ->
            if (cursor.moveToFirst()) {
                decode(cursor.getString(0))
            } else {
                val legacyRaw = legacyPrefs.getString(ReminderStore.KEY_RECORDS, "[]") ?: "[]"
                decode(legacyRaw).also { migrated ->
                    db.execSQL(
                        "INSERT INTO $TABLE_NAME ($COLUMN_ID, $COLUMN_RECORDS) VALUES (1, ?)",
                        arrayOf(encode(migrated))
                    )
                }
            }
        }
        migrateLegacyReconciliations(db)
        return records
    }

    /** Imports the old SharedPreferences reconciliation journal exactly once. */
    private fun migrateLegacyReconciliations(db: SQLiteDatabase) {
        val alreadyMigrated = db.rawQuery(
            "SELECT $COLUMN_META_VALUE FROM $META_TABLE WHERE $COLUMN_META_KEY = ?",
            arrayOf(RECONCILIATION_MIGRATION_KEY)
        ).use { it.moveToFirst() }
        if (alreadyMigrated) return

        val raw = legacyPrefs.getString(ReminderStore.KEY_RECONCILIATIONS, "[]") ?: "[]"
        val array = runCatching { JSONArray(raw) }.getOrElse { JSONArray() }
        for (index in 0 until array.length()) {
            val marker = array.optJSONObject(index)
                ?.let { runCatching { reminderReconciliationFromJson(it) }.getOrNull() }
                ?: continue
            db.execSQL(
                "INSERT OR IGNORE INTO $RECONCILIATION_TABLE " +
                    "($COLUMN_OPERATION_KEY, $COLUMN_OPERATION, $COLUMN_REMINDER_ID, " +
                    "$COLUMN_REVISION, $COLUMN_CREATED_AT, $COLUMN_DETAIL) VALUES (?, ?, ?, ?, ?, ?)",
                arrayOf(
                    marker.operationKey,
                    marker.operation,
                    marker.reminderId,
                    marker.revision,
                    marker.createdAtMs,
                    marker.detailCode
                )
            )
        }
        db.execSQL(
            "INSERT OR REPLACE INTO $META_TABLE ($COLUMN_META_KEY, $COLUMN_META_VALUE) VALUES (?, ?)",
            arrayOf(RECONCILIATION_MIGRATION_KEY, "1")
        )
    }

    private fun write(db: SQLiteDatabase, records: List<ReminderRecord>) {
        db.execSQL(
            "UPDATE $TABLE_NAME SET $COLUMN_RECORDS = ? WHERE $COLUMN_ID = 1",
            arrayOf(encode(records))
        )
    }

    private fun decode(raw: String): List<ReminderRecord> {
        val array = JSONArray(raw)
        return buildList(array.length()) {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index)
                    ?: throw IllegalStateException("Reminder ledger contains a non-object record")
                add(ReminderRecord.fromJson(item))
            }
        }
    }

    private fun encode(records: List<ReminderRecord>): String = JSONArray().apply {
        records.forEach { put(it.toJson()) }
    }.toString()

    internal companion object {
        const val DATABASE_NAME = "wrist_reminders.db"
        const val DB_VERSION = 3
        const val TABLE_NAME = "reminder_ledger"
        const val RECONCILIATION_TABLE = "reminder_reconciliation"
        const val COLUMN_ID = BaseColumns._ID
        const val COLUMN_RECORDS = "records_json"
        const val COLUMN_OPERATION_KEY = "operation_key"
        const val COLUMN_OPERATION = "operation"
        const val COLUMN_REMINDER_ID = "reminder_id"
        const val COLUMN_REVISION = "revision"
        const val COLUMN_CREATED_AT = "created_at_ms"
        const val COLUMN_DETAIL = "detail_code"
        const val META_TABLE = "reminder_meta"
        const val COLUMN_META_KEY = "meta_key"
        const val COLUMN_META_VALUE = "meta_value"
        const val RECONCILIATION_MIGRATION_KEY = "legacy_reconciliation_imported"

        private val instances = ConcurrentHashMap<String, SqliteReminderLedger>()
        private val processLocks = ConcurrentHashMap<String, Any>()

        fun forApplication(context: Context, legacyPrefs: SharedPreferences): SqliteReminderLedger {
            val appContext = context.applicationContext
            val key = appContext.getDatabasePath(DATABASE_NAME).absolutePath
            return instances.computeIfAbsent(key) {
                SqliteReminderLedger(appContext, legacyPrefs, DATABASE_NAME)
            }
        }
    }
}

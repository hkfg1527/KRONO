package com.example.myapplication.agent.toolbox

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

enum class ReminderStatus(val wire: String) {
    SCHEDULED("scheduled"),
    FIRED("fired"),
    CANCELLED("cancelled"),
    MISSED("missed"),
    MISSED_NO_PERMISSION("missed_no_permission")
}

enum class ScheduleOutcome(val wire: String) {
    EXACT("exact"),
    INEXACT("inexact"),
    UNSCHEDULED("unscheduled")
}

data class ReminderRecord(
    val id: String,
    val title: String,
    val dueAtMs: Long,
    val zoneId: String,
    val dedupeKey: String,
    val revision: Int,
    val status: ReminderStatus,
    val deliveryMode: String,
    val deliveryGuaranteed: Boolean,
    val updatedAtMs: Long
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("title", title)
        put("due_at_ms", dueAtMs)
        put("due_local", formatDueLocal(dueAtMs, zoneId))
        put("zone", zoneId)
        put("dedupe_key", dedupeKey)
        put("revision", revision)
        put("status", status.wire)
        put("delivery_mode", deliveryMode)
        put("delivery_guaranteed", deliveryGuaranteed)
        put("updated_at_ms", updatedAtMs)
    }

    companion object {
        fun fromJson(obj: JSONObject): ReminderRecord = ReminderRecord(
            id = obj.getString("id"),
            title = obj.getString("title"),
            dueAtMs = obj.getLong("due_at_ms"),
            zoneId = obj.optString("zone", ZoneId.systemDefault().id),
            dedupeKey = obj.optString("dedupe_key", ""),
            revision = obj.optInt("revision", 1),
            status = ReminderStatus.values().firstOrNull { it.wire == obj.optString("status") }
                ?: ReminderStatus.SCHEDULED,
            deliveryMode = obj.optString("delivery_mode", ScheduleOutcome.UNSCHEDULED.wire),
            deliveryGuaranteed = obj.optBoolean("delivery_guaranteed", false),
            updatedAtMs = obj.optLong("updated_at_ms", 0L)
        )

        fun formatDueLocal(dueAtMs: Long, zoneId: String): String {
            val zone = runCatching { ZoneId.of(zoneId) }.getOrDefault(ZoneId.systemDefault())
            return Instant.ofEpochMilli(dueAtMs).atZone(zone)
                .format(DateTimeFormatter.ISO_LOCAL_DATE_TIME)
        }
    }
}

interface ReminderScheduler {
    fun schedule(record: ReminderRecord): ScheduleOutcome
    fun cancel(id: String)
}

interface ReminderNotifier {
    fun notify(record: ReminderRecord): Boolean
}

/**
 * Persistent reminder state machine with deduplication, revision-guarded updates,
 * cancellation safety, permission honesty, and reboot rescheduling.
 */
class ReminderStore(
    private val prefs: SharedPreferences,
    private val scheduler: ReminderScheduler,
    private val notifier: ReminderNotifier,
    private val notificationGranted: () -> Boolean,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val lock: Any get() = sharedLock

    fun add(
        title: String,
        dueAtMs: Long,
        zoneId: String = ZoneId.systemDefault().id,
        dedupeKey: String? = null
    ): JSONObject = synchronized(lock) {
        val cleanTitle = title.trim()
        if (cleanTitle.length !in 1..MAX_TITLE_LENGTH) {
            return error("invalid_title", "提醒内容须为 1 至 $MAX_TITLE_LENGTH 字")
        }
        val zone = runCatching { ZoneId.of(zoneId) }.getOrNull()
            ?: return error("invalid_zone", "无效时区: $zoneId")
        val now = clock()
        if (dueAtMs <= now) {
            return error("past_due_time", "提醒时间必须晚于当前时刻")
        }
        val key = dedupeKey?.trim()?.takeIf { it.isNotEmpty() }
            ?: defaultDedupeKey(cleanTitle, dueAtMs)
        val records = loadLocked().toMutableList()
        fun sameRequest(item: ReminderRecord) =
            item.dueAtMs == dueAtMs && normalizeTitle(item.title) == normalizeTitle(cleanTitle)
        val index = records.indexOfFirst {
            it.status == ReminderStatus.SCHEDULED &&
                (it.dedupeKey == key || sameRequest(it))
        }
        if (index >= 0) {
            val existing = records[index]
            val granted = notificationGranted()
            // Only retry a matching request that never reached AlarmManager.
            val receipt = if (granted && !existing.isArmed() && sameRequest(existing)) {
                applySchedule(existing.copy(updatedAtMs = now), granted).also {
                    records[index] = it
                    saveLocked(records)
                }
            } else existing.withPermission(granted)
            return receipt.toJson().apply {
                put("duplicate", true)
                put("message", "已存在提醒，未重复创建。" + deliveryMessage(receipt))
            }
        }
        if (records.count { it.status == ReminderStatus.SCHEDULED } >= MAX_REMINDERS) {
            return error("reminder_limit", "待触发提醒已满 $MAX_REMINDERS 条，请先清理")
        }
        val base = ReminderRecord(
            id = UUID.randomUUID().toString(),
            title = cleanTitle,
            dueAtMs = dueAtMs,
            zoneId = zone.id,
            dedupeKey = key,
            revision = 1,
            status = ReminderStatus.SCHEDULED,
            deliveryMode = ScheduleOutcome.UNSCHEDULED.wire,
            deliveryGuaranteed = false,
            updatedAtMs = now
        )
        val scheduled = applySchedule(base)
        records += scheduled
        saveLocked(pruneHistory(records))
        return scheduled.toJson().apply {
            put("duplicate", false)
            put("message", deliveryMessage(scheduled))
        }
    }

    fun update(
        id: String,
        title: String? = null,
        dueAtMs: Long? = null,
        zoneId: String? = null
    ): JSONObject = synchronized(lock) {
        val records = loadLocked().toMutableList()
        val index = records.indexOfFirst { it.id == id }
        if (index < 0) return error("not_found", "找不到指定提醒")
        val current = records[index]
        if (current.status != ReminderStatus.SCHEDULED) {
            return error("invalid_state", "只能修改尚未触发的提醒")
        }
        val nextTitle = (title ?: current.title).trim()
        if (nextTitle.length !in 1..MAX_TITLE_LENGTH) {
            return error("invalid_title", "提醒内容须为 1 至 $MAX_TITLE_LENGTH 字")
        }
        val nextZone = runCatching { ZoneId.of(zoneId ?: current.zoneId) }.getOrNull()
            ?: return error("invalid_zone", "无效时区")
        val nextDue = dueAtMs ?: current.dueAtMs
        val now = clock()
        if (nextDue <= now) {
            return error("past_due_time", "提醒时间必须晚于当前时刻")
        }
        scheduler.cancel(current.id)
        val updated = applySchedule(
            current.copy(
                title = nextTitle,
                dueAtMs = nextDue,
                zoneId = nextZone.id,
                dedupeKey = defaultDedupeKey(nextTitle, nextDue),
                revision = current.revision + 1,
                updatedAtMs = now
            )
        )
        records[index] = updated
        saveLocked(records)
        return updated.toJson().apply {
            put("message", deliveryMessage(updated))
        }
    }

    fun cancel(id: String): JSONObject = synchronized(lock) {
        val records = loadLocked().toMutableList()
        val index = records.indexOfFirst { it.id == id }
        if (index < 0) return error("not_found", "找不到指定提醒")
        val current = records[index]
        if (current.status != ReminderStatus.SCHEDULED) {
            return error("invalid_state", "只能取消尚未触发的提醒")
        }
        scheduler.cancel(current.id)
        val next = current.copy(
            status = ReminderStatus.CANCELLED,
            deliveryGuaranteed = false,
            updatedAtMs = clock()
        )
        records[index] = next
        saveLocked(records)
        return next.toJson().apply {
            put("message", "已取消提醒")
        }
    }

    fun list(includeHistory: Boolean = false): JSONObject = synchronized(lock) {
        val all = loadLocked()
            .filter { includeHistory || it.status == ReminderStatus.SCHEDULED }
            .sortedBy { it.dueAtMs }
        val items = JSONArray()
        val granted = notificationGranted()
        all.forEach { items.put(it.withPermission(granted).toJson()) }
        return JSONObject().apply {
            put("status", "success")
            put("count", all.size)
            put("items", items)
        }
    }

    /**
     * Trigger entry for AlarmManager/BroadcastReceiver.
     * Rejects stale revisions, cancelled reminders, and denied notifications.
     */
    fun onTrigger(id: String, revision: Int): Boolean = synchronized(lock) {
        val records = loadLocked().toMutableList()
        val index = records.indexOfFirst { it.id == id }
        if (index < 0) return false
        val current = records[index]
        if (current.status != ReminderStatus.SCHEDULED || current.revision != revision) {
            return false
        }
        val now = clock()
        if (now < current.dueAtMs) return false
        if (!notificationGranted()) {
            records[index] = current.copy(
                status = ReminderStatus.MISSED_NO_PERMISSION,
                deliveryMode = MODE_NOTIFICATION_DENIED,
                deliveryGuaranteed = false,
                updatedAtMs = now
            )
            saveLocked(records)
            return false
        }
        val delivered = runCatching { notifier.notify(current) }.getOrDefault(false)
        records[index] = current.copy(
            status = if (delivered) ReminderStatus.FIRED else ReminderStatus.MISSED,
            deliveryGuaranteed = delivered && current.deliveryGuaranteed,
            updatedAtMs = now
        )
        saveLocked(records)
        return delivered
    }

    fun rescheduleAll(): Int = synchronized(lock) {
        val now = clock()
        val records = loadLocked().toMutableList()
        var rescheduled = 0
        var changed = false
        for (i in records.indices) {
            val item = records[i]
            if (item.status != ReminderStatus.SCHEDULED) continue
            if (item.dueAtMs <= now) {
                records[i] = item.copy(
                    status = ReminderStatus.MISSED,
                    deliveryGuaranteed = false,
                    updatedAtMs = now
                )
                changed = true
                continue
            }
            val next = applySchedule(item.copy(updatedAtMs = now))
            records[i] = next
            if (next.isArmed()) rescheduled += 1
            changed = true
        }
        if (changed) saveLocked(records)
        return rescheduled
    }

    private fun ReminderRecord.isArmed() =
        deliveryMode == ScheduleOutcome.EXACT.wire || deliveryMode == ScheduleOutcome.INEXACT.wire

    private fun ReminderRecord.withPermission(granted: Boolean): ReminderRecord =
        if (granted || status != ReminderStatus.SCHEDULED) this
        else copy(deliveryMode = MODE_NOTIFICATION_DENIED, deliveryGuaranteed = false)

    private fun applySchedule(record: ReminderRecord, granted: Boolean = notificationGranted()): ReminderRecord {
        if (!granted) return record.withPermission(false)
        val outcome = runCatching { scheduler.schedule(record) }.getOrDefault(ScheduleOutcome.UNSCHEDULED)
        return record.copy(
            deliveryMode = outcome.wire,
            deliveryGuaranteed = outcome == ScheduleOutcome.EXACT
        )
    }

    private fun deliveryMessage(record: ReminderRecord): String = when (record.deliveryMode) {
        MODE_NOTIFICATION_DENIED -> "通知权限或提醒渠道不可用，无法保证按时收到通知。开启后请再次提交相同提醒"
        ScheduleOutcome.EXACT.wire -> "已按精确闹钟安排提醒"
        ScheduleOutcome.INEXACT.wire -> "已安排提醒（系统仅允许非精确触发，可能因省电延迟）"
        else -> "已记录提醒，但系统调度失败，无法保证按时到达"
    }

    private fun loadLocked(): List<ReminderRecord> {
        val raw = prefs.getString(KEY_RECORDS, "[]") ?: "[]"
        val arr = runCatching { JSONArray(raw) }.getOrElse { return emptyList() }
        val out = mutableListOf<ReminderRecord>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            runCatching { ReminderRecord.fromJson(item) }.getOrNull()?.let { out += it }
        }
        return out
    }

    private fun saveLocked(records: List<ReminderRecord>) {
        val arr = JSONArray()
        records.forEach { arr.put(it.toJson()) }
        check(prefs.edit().putString(KEY_RECORDS, arr.toString()).commit()) { "无法保存提醒记录" }
    }

    private fun pruneHistory(records: List<ReminderRecord>): List<ReminderRecord> {
        val active = records.filter { it.status == ReminderStatus.SCHEDULED }
        val history = records.filter { it.status != ReminderStatus.SCHEDULED }
            .sortedByDescending { it.updatedAtMs }
            .take(MAX_HISTORY)
        return active + history
    }

    private fun normalizeTitle(raw: String): String =
        raw.trim().lowercase().replace(Regex("\\s+"), " ")

    private fun defaultDedupeKey(title: String, dueAtMs: Long): String =
        normalizeTitle(title) + "@" + dueAtMs

    private fun error(type: String, message: String): JSONObject = JSONObject().apply {
        put("status", "error")
        put("error_type", type)
        put("message", message)
    }

    companion object {
        private val sharedLock = Any()
        const val PREFS_NAME = "wrist_reminders"
        const val KEY_RECORDS = "records_json"
        const val MODE_NOTIFICATION_DENIED = "notification_permission_denied"
        const val MAX_TITLE_LENGTH = 160
        const val MAX_REMINDERS = 64
        const val MAX_HISTORY = 32
    }
}

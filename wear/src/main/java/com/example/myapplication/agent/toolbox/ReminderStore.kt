package com.example.myapplication.agent.toolbox

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.security.MessageDigest
import java.util.UUID

enum class ReminderRepeat(val wire: String) {
    ONCE("once"),
    DAILY("daily"),
    WEEKDAYS("weekdays"),
    WEEKLY("weekly");

    companion object {
        fun fromWire(raw: String?): ReminderRepeat? {
            val normalized = raw?.trim()?.lowercase() ?: return null
            return values().firstOrNull { it.wire == normalized }
        }
    }
}

fun nextOccurrenceMs(
    currentDueAtMs: Long,
    zoneId: String,
    repeat: ReminderRepeat,
    nowMs: Long
): Long? {
    if (repeat == ReminderRepeat.ONCE) return null
    val zone = runCatching { ZoneId.of(zoneId) }.getOrDefault(ZoneId.systemDefault())
    val base = Instant.ofEpochMilli(currentDueAtMs).atZone(zone)
    val nowDate = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    when (repeat) {
        ReminderRepeat.ONCE -> return null
        ReminderRepeat.DAILY -> {
            var step = ChronoUnit.DAYS.between(base.toLocalDate(), nowDate).coerceAtLeast(1L)
            while (true) {
                val candidate = base.plusDays(step).toInstant().toEpochMilli()
                if (candidate > nowMs) return candidate
                step++
            }
        }
        ReminderRepeat.WEEKDAYS -> {
            var step = ChronoUnit.DAYS.between(base.toLocalDate(), nowDate).coerceAtLeast(1L)
            while (true) {
                val candidateZdt = base.plusDays(step)
                val dow = candidateZdt.dayOfWeek
                if (dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY) {
                    val candidate = candidateZdt.toInstant().toEpochMilli()
                    if (candidate > nowMs) return candidate
                }
                step++
            }
        }
        ReminderRepeat.WEEKLY -> {
            var step = ChronoUnit.WEEKS.between(base.toLocalDate(), nowDate).coerceAtLeast(1L)
            while (true) {
                val candidate = base.plusWeeks(step).toInstant().toEpochMilli()
                if (candidate > nowMs) return candidate
                step++
            }
        }
    }
}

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
    val updatedAtMs: Long,
    val repeat: String = ReminderRepeat.ONCE.wire,
    val paused: Boolean = false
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
        put("repeat", repeat)
        put("paused", paused)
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
            updatedAtMs = obj.optLong("updated_at_ms", 0L),
            repeat = if (obj.isNull("repeat")) {
                ReminderRepeat.ONCE.wire
            } else {
                ReminderRepeat.fromWire(obj.optString("repeat"))?.wire ?: ReminderRepeat.ONCE.wire
            },
            paused = obj.optBoolean("paused", false)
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
    prefs: SharedPreferences,
    private val scheduler: ReminderScheduler,
    private val notifier: ReminderNotifier,
    private val notificationGranted: () -> Boolean,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val ledger: ReminderLedger = SharedPreferencesReminderLedger(prefs)
) {
    fun add(
        title: String,
        dueAtMs: Long,
        zoneId: String = ZoneId.systemDefault().id,
        dedupeKey: String? = null,
        repeat: String = ReminderRepeat.ONCE.wire
    ): JSONObject {
        val operationKey = reconciliationKey(
            "add",
            dedupeKey?.trim()?.takeIf { it.isNotEmpty() } ?: defaultDedupeKey(title.trim(), dueAtMs)
        )
        if (hasUnresolvedReconciliation(operationKey)) {
            return reconciliationNoticeForPending(operationKey)
        }
        return try {
            ledger.transaction { records ->
        if (hasUnresolvedReconciliation(operationKey)) return@transaction reconciliationNoticeForPending(operationKey)
        val cleanTitle = title.trim()
        if (cleanTitle.length !in 1..MAX_TITLE_LENGTH) {
            return@transaction error("invalid_title", "提醒内容须为 1 至 $MAX_TITLE_LENGTH 字")
        }
        val zone = runCatching { ZoneId.of(zoneId) }.getOrNull()
            ?: return@transaction error("invalid_zone", "无效时区: $zoneId")
        val parsedRepeat = ReminderRepeat.fromWire(repeat)
            ?: return@transaction error("invalid_repeat", "不支持的重复规则: $repeat")
        val now = clock()
        if (dueAtMs <= now) {
            return@transaction error("past_due_time", "提醒时间必须晚于当前时刻")
        }
        val key = dedupeKey?.trim()?.takeIf { it.isNotEmpty() }
            ?: defaultDedupeKey(cleanTitle, dueAtMs)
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
            val receipt = if (granted && !existing.paused && !existing.isArmed() && sameRequest(existing)) {
                applySchedule(existing.copy(updatedAtMs = now), granted).also {
                    records[index] = it
                }
            } else existing.withPermission(granted)
            return@transaction receipt.toJson().apply {
                put("duplicate", true)
                put("message", "已存在提醒，未重复创建。" + deliveryMessage(receipt))
            }
        }
        if (records.count { it.status == ReminderStatus.SCHEDULED } >= MAX_REMINDERS) {
            return@transaction error("reminder_limit", "待触发提醒已满 $MAX_REMINDERS 条，请先清理")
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
            updatedAtMs = now,
            repeat = parsedRepeat.wire,
            paused = false
        )
        val scheduled = applySchedule(base)
        records += scheduled
        val pruned = pruneHistory(records)
        records.clear()
        records.addAll(pruned)
        scheduled.toJson().apply {
            put("duplicate", false)
            put("message", deliveryMessage(scheduled))
        }
            }
        } catch (_: Exception) {
            reconciliationFailure(
                ReminderReconciliation(operationKey, "add", null, null, clock())
            )
        }
    }

    fun update(
        id: String,
        title: String? = null,
        dueAtMs: Long? = null,
        zoneId: String? = null,
        repeat: String? = null
    ): JSONObject {
        val operationKey = reconciliationKey(
            "update",
            "$id\u0000${title ?: ""}\u0000${dueAtMs ?: ""}\u0000${zoneId ?: ""}\u0000${repeat ?: ""}"
        )
        if (hasUnresolvedReconciliation(operationKey) || hasUnresolvedReconciliationForReminder(id)) {
            return reconciliationNoticeForPending(operationKey)
        }
        return try {
            ledger.transaction { records ->
        if (hasUnresolvedReconciliation(operationKey) || hasUnresolvedReconciliationForReminder(id)) {
            return@transaction reconciliationNoticeForPending(operationKey)
        }
        val index = records.indexOfFirst { it.id == id }
        if (index < 0) return@transaction error("not_found", "找不到指定提醒")
        val current = records[index]
        if (current.status != ReminderStatus.SCHEDULED) {
            return@transaction error("invalid_state", "只能修改尚未触发的提醒")
        }
        val nextTitle = (title ?: current.title).trim()
        if (nextTitle.length !in 1..MAX_TITLE_LENGTH) {
            return@transaction error("invalid_title", "提醒内容须为 1 至 $MAX_TITLE_LENGTH 字")
        }
        val nextZone = runCatching { ZoneId.of(zoneId ?: current.zoneId) }.getOrNull()
            ?: return@transaction error("invalid_zone", "无效时区")
        val nextRepeat = if (repeat != null) {
            ReminderRepeat.fromWire(repeat)?.wire
                ?: return@transaction error("invalid_repeat", "不支持的重复规则: $repeat")
        } else current.repeat
        val nextDue = dueAtMs ?: current.dueAtMs
        val now = clock()
        if (nextDue <= now) {
            return@transaction error("past_due_time", "提醒时间必须晚于当前时刻")
        }
        val updated = if (current.paused) {
            current.copy(
                title = nextTitle,
                dueAtMs = nextDue,
                zoneId = nextZone.id,
                dedupeKey = dedupeKeyAfterChange(current, nextTitle, nextDue),
                revision = current.revision + 1,
                repeat = nextRepeat,
                paused = true,
                deliveryMode = MODE_PAUSED,
                deliveryGuaranteed = false,
                updatedAtMs = now
            )
        } else {
            scheduler.cancel(current.id)
            applySchedule(
                current.copy(
                    title = nextTitle,
                    dueAtMs = nextDue,
                    zoneId = nextZone.id,
                    dedupeKey = dedupeKeyAfterChange(current, nextTitle, nextDue),
                    revision = current.revision + 1,
                    repeat = nextRepeat,
                    updatedAtMs = now
                )
            )
        }
        records[index] = updated
        updated.toJson().apply {
            put("message", deliveryMessage(updated))
        }
            }
        } catch (_: Exception) {
            reconciliationFailure(
                ReminderReconciliation(operationKey, "update", id, null, clock())
            )
        }
    }

    fun pause(id: String): JSONObject {
        val operationKey = "pause:$id"
        if (hasUnresolvedReconciliation(operationKey) || hasUnresolvedReconciliationForReminder(id)) {
            return reconciliationNoticeForPending(operationKey)
        }
        return try {
            ledger.transaction { records ->
        if (hasUnresolvedReconciliation(operationKey) || hasUnresolvedReconciliationForReminder(id)) {
            return@transaction reconciliationNoticeForPending(operationKey)
        }
        val index = records.indexOfFirst { it.id == id }
        if (index < 0) return@transaction error("not_found", "找不到指定提醒")
        val current = records[index]
        if (current.status != ReminderStatus.SCHEDULED) {
            return@transaction error("invalid_state", "只能暂停尚未触发的提醒")
        }
        if (current.paused) {
            return@transaction error("invalid_state", "提醒已处于暂停状态")
        }
        scheduler.cancel(current.id)
        val next = current.copy(
            revision = current.revision + 1,
            paused = true,
            deliveryMode = MODE_PAUSED,
            deliveryGuaranteed = false,
            updatedAtMs = clock()
        )
        records[index] = next
        next.toJson().apply {
            put("status", MODE_PAUSED)
            put("message", "已暂停提醒")
        }
            }
        } catch (_: Exception) {
            reconciliationFailure(
                ReminderReconciliation(operationKey, "pause", id, null, clock())
            )
        }
    }

    fun resume(id: String): JSONObject {
        val operationKey = "resume:$id"
        if (hasUnresolvedReconciliation(operationKey) || hasUnresolvedReconciliationForReminder(id)) {
            return reconciliationNoticeForPending(operationKey)
        }
        return try {
            ledger.transaction { records ->
        if (hasUnresolvedReconciliation(operationKey) || hasUnresolvedReconciliationForReminder(id)) {
            return@transaction reconciliationNoticeForPending(operationKey)
        }
        val index = records.indexOfFirst { it.id == id }
        if (index < 0) return@transaction error("not_found", "找不到指定提醒")
        val current = records[index]
        if (current.status != ReminderStatus.SCHEDULED || !current.paused) {
            return@transaction error("invalid_state", "只能恢复已暂停的待触发提醒")
        }
        val now = clock()
        val repeatMode = ReminderRepeat.fromWire(current.repeat) ?: ReminderRepeat.ONCE
        val nextDue = if (current.dueAtMs <= now) {
            nextOccurrenceMs(current.dueAtMs, current.zoneId, repeatMode, now)
                ?: return@transaction error("past_due_time", "提醒时间已过，请先修改时间后再恢复")
        } else {
            current.dueAtMs
        }
        val nextDedupe = dedupeKeyAfterChange(current, dueAtMs = nextDue)
        val resumed = applySchedule(
            current.copy(
                dueAtMs = nextDue,
                dedupeKey = nextDedupe,
                revision = current.revision + 1,
                paused = false,
                deliveryMode = ScheduleOutcome.UNSCHEDULED.wire,
                deliveryGuaranteed = false,
                updatedAtMs = now
            )
        )
        records[index] = resumed
        resumed.toJson().apply {
            put("message", deliveryMessage(resumed))
        }
            }
        } catch (_: Exception) {
            reconciliationFailure(
                ReminderReconciliation(operationKey, "resume", id, null, clock())
            )
        }
    }

    fun cancel(id: String): JSONObject {
        val operationKey = "cancel:$id"
        if (hasUnresolvedReconciliation(operationKey) || hasUnresolvedReconciliationForReminder(id)) {
            return reconciliationNoticeForPending(operationKey)
        }
        return try {
            ledger.transaction { records ->
        if (hasUnresolvedReconciliation(operationKey) || hasUnresolvedReconciliationForReminder(id)) {
            return@transaction reconciliationNoticeForPending(operationKey)
        }
        val index = records.indexOfFirst { it.id == id }
        if (index < 0) return@transaction error("not_found", "找不到指定提醒")
        val current = records[index]
        if (current.status != ReminderStatus.SCHEDULED) {
            return@transaction error("invalid_state", "只能取消尚未触发的提醒")
        }
        scheduler.cancel(current.id)
        val next = current.copy(
            status = ReminderStatus.CANCELLED,
            paused = false,
            deliveryGuaranteed = false,
            updatedAtMs = clock()
        )
        records[index] = next
        next.toJson().apply {
            put("message", "已取消提醒")
        }
            }
        } catch (_: Exception) {
            reconciliationFailure(
                ReminderReconciliation(operationKey, "cancel", id, null, clock())
            )
        }
    }

    /** A notification button can only consume its own delivery, and must remain retryable on failure. */
    internal fun snoozeFromNotification(
        id: String,
        revision: Int,
        delayMs: Long = DEFAULT_SNOOZE_MS
    ): Boolean {
        if (delayMs !in MIN_SNOOZE_MS..MAX_SNOOZE_MS) return false
        val operationKey = "notification-snooze:$id:$revision"
        if (hasUnresolvedReconciliation(operationKey) || hasUnresolvedReconciliationForReminder(id)) return false
        return try {
            ledger.transaction { records ->
                if (hasUnresolvedReconciliation(operationKey) || hasUnresolvedReconciliationForReminder(id)) {
                    return@transaction false
                }
                val index = records.indexOfFirst {
                    it.revision == revision && it.status == ReminderStatus.FIRED &&
                        (it.id == id || it.id == "$id:occurrence:$revision")
                }
                if (index < 0) return@transaction false
                val next = scheduleSnooze(records[index], delayMs)
                if (!next.isArmed()) return@transaction false
                records[index] = next
                val pruned = pruneHistory(records)
                records.clear()
                records.addAll(pruned)
                true
            }
        } catch (_: Exception) {
            reconciliationFailure(
                ReminderReconciliation(operationKey, "notification_snooze", id, revision, clock())
            )
            false
        }
    }

    /** Returns unresolved post-side-effect commit failures without exposing any notification text. */
    fun reconciliationReceipts(): List<ReminderReconciliation> = ledger.listReconciliations()

    /**
     * Privacy-minimal status summary without reminder titles, notification text, dedupe keys, or
     * raw operation keys.
     */
    fun statusSummary(id: String? = null): JSONObject {
        val targetId = id?.trim()?.takeIf { it.isNotEmpty() }
        val records = runCatching { ledger.transaction { it.toList() } }.getOrElse {
            return error("storage_unavailable", "无法读取提醒账本状态")
        }
        val reconciliations = runCatching { ledger.listReconciliations() }.getOrElse {
            return error("storage_unavailable", "无法读取提醒对账回执")
        }
        val scheduled = records.filter { it.status == ReminderStatus.SCHEDULED }
        return JSONObject().apply {
            put("status", "ok")
            put("scheduled_count", scheduled.size)
            put("fired_count", records.count { it.status == ReminderStatus.FIRED })
            put("missed_count", records.count { it.status == ReminderStatus.MISSED })
            put("missed_no_permission_count", records.count { it.status == ReminderStatus.MISSED_NO_PERMISSION })
            put("cancelled_count", records.count { it.status == ReminderStatus.CANCELLED })
            put("exact_scheduled_count", scheduled.count { it.deliveryMode == ScheduleOutcome.EXACT.wire })
            put("inexact_scheduled_count", scheduled.count { it.deliveryMode == ScheduleOutcome.INEXACT.wire })
            put("unscheduled_count", scheduled.count { it.deliveryMode == ScheduleOutcome.UNSCHEDULED.wire })
            put("denied_scheduled_count", scheduled.count { it.deliveryMode == MODE_NOTIFICATION_DENIED })
            put("paused_count", scheduled.count { it.paused })
            put("recurring_count", scheduled.count { it.repeat != ReminderRepeat.ONCE.wire })
            put("pending_reconciliation_count", reconciliations.size)
            put("reconciliations", org.json.JSONArray().apply {
                reconciliations.forEach { marker ->
                    put(JSONObject().apply {
                        put("operation", marker.operation)
                        put("detail_code", marker.detailCode)
                        if (marker.revision != null) put("revision", marker.revision)
                        put("created_at_ms", marker.createdAtMs)
                        put("reminder_id_present", marker.reminderId != null)
                    })
                }
            })
            if (targetId != null) {
                val match = records.firstOrNull { it.id == targetId }
                if (match == null) {
                    put("reminder_found", false)
                } else {
                    put("reminder_found", true)
                    put("reminder", JSONObject().apply {
                        put("id", match.id)
                        put("status", match.status.wire)
                        put("revision", match.revision)
                        put("delivery_mode", match.deliveryMode)
                        put("delivery_guaranteed", match.deliveryGuaranteed)
                        put("due_at_ms", match.dueAtMs)
                        put("updated_at_ms", match.updatedAtMs)
                        put("repeat", match.repeat)
                        put("paused", match.paused)
                        put("has_unresolved_reconciliation", reconciliations.any { it.reminderId == match.id })
                    })
                }
            }
        }
    }

    fun snooze(id: String, delayMs: Long = DEFAULT_SNOOZE_MS): JSONObject {
        val operationKey = "snooze:$id:$delayMs"
        if (hasUnresolvedReconciliation(operationKey) || hasUnresolvedReconciliationForReminder(id)) {
            return reconciliationNoticeForPending(operationKey)
        }
        return try {
            ledger.transaction { records ->
        if (hasUnresolvedReconciliation(operationKey) || hasUnresolvedReconciliationForReminder(id)) {
            return@transaction reconciliationNoticeForPending(operationKey)
        }
        if (delayMs !in MIN_SNOOZE_MS..MAX_SNOOZE_MS) {
            return@transaction error("invalid_snooze", "稍后时间必须在 $MIN_SNOOZE_MS 至 $MAX_SNOOZE_MS 毫秒之间")
        }
        val index = records.indexOfFirst { it.id == id }
        if (index < 0) return@transaction error("not_found", "找不到指定提醒")
        val current = records[index]
        if (current.status != ReminderStatus.FIRED && current.status != ReminderStatus.MISSED) {
            return@transaction error("invalid_state", "只能稍后处理已送达或错过的提醒")
        }
        val next = scheduleSnooze(current, delayMs)
        records[index] = next
        val pruned = pruneHistory(records)
        records.clear()
        records.addAll(pruned)
        next.toJson().apply {
            put("snoozed_from", current.status.wire)
            put("message", deliveryMessage(next))
        }
            }
        } catch (_: Exception) {
            reconciliationFailure(
                ReminderReconciliation(operationKey, "snooze", id, null, clock())
            )
        }
    }

    private fun scheduleSnooze(current: ReminderRecord, delayMs: Long): ReminderRecord {
        val now = clock()
        val nextDue = now + delayMs
        return applySchedule(
            current.copy(
                dueAtMs = nextDue,
                dedupeKey = dedupeKeyAfterChange(current, dueAtMs = nextDue),
                revision = current.revision + 1,
                status = ReminderStatus.SCHEDULED,
                deliveryMode = ScheduleOutcome.UNSCHEDULED.wire,
                deliveryGuaranteed = false,
                updatedAtMs = now
            )
        )
    }

    fun list(includeHistory: Boolean = false, window: String? = null,
             zone: String = ZoneId.systemDefault().id): JSONObject = ledger.transaction { records ->
        val bounds = if (window == null) null else {
            val tz = runCatching { ZoneId.of(zone) }.getOrNull()
                ?: return@transaction error("invalid_zone", "无效时区")
            val today = Instant.ofEpochMilli(clock()).atZone(tz).toLocalDate()
            val start = when (window) {
                "today", "next_7_days" -> today
                "tomorrow" -> today.plusDays(1)
                else -> return@transaction error("invalid_window", "不支持的提醒查询范围")
            }
            val end = start.plusDays(if (window == "next_7_days") 7L else 1L)
            start.atStartOfDay(tz).toInstant().toEpochMilli() until end.atStartOfDay(tz).toInstant().toEpochMilli()
        }
        val all = records
            .filter { includeHistory || it.status == ReminderStatus.SCHEDULED }
            .filter { bounds == null || it.dueAtMs in bounds }
            .sortedBy { it.dueAtMs }
        val items = JSONArray()
        val granted = notificationGranted()
        all.forEach { items.put(it.withPermission(granted).toJson()) }
        JSONObject().apply {
            put("status", "success")
            if (bounds != null) {
                put("window", window)
                put("window_zone", zone)
                put("start_ms", bounds.first)
                put("end_exclusive_ms", bounds.last + 1)
            }
            put("count", all.size)
            put("items", items)
        }
    }

    /**
     * Trigger entry for AlarmManager/BroadcastReceiver.
     * Rejects stale revisions, cancelled reminders, and denied notifications.
     */
    fun onTrigger(id: String, revision: Int): Boolean {
        val operationKey = "trigger:$id:$revision"
        val existingMarker = runCatching { ledger.findReconciliation(operationKey) }.getOrElse { return false }
        if (existingMarker != null && existingMarker.detailCode != NOTIFICATION_OUTBOX_PENDING) return false
        val resumingPendingOutbox = existingMarker?.detailCode == NOTIFICATION_OUTBOX_PENDING
        val pendingMarker = existingMarker ?: ReminderReconciliation(
            operationKey = operationKey,
            operation = "trigger",
            reminderId = id,
            revision = revision,
            createdAtMs = clock(),
            detailCode = NOTIFICATION_OUTBOX_PENDING
        )
        if (existingMarker == null && !runCatching { ledger.reserveReconciliation(pendingMarker) }.getOrDefault(false)) {
            val racedMarker = runCatching { ledger.findReconciliation(operationKey) }.getOrNull()
            if (racedMarker?.detailCode != NOTIFICATION_OUTBOX_PENDING) return false
        }
        if (runCatching {
                ledger.hasOtherReconciliationForReminder(id, operationKey)
            }.getOrElse { true }) return false

        var ownsPendingMarker = false
        var notificationOutcomeUnknown = false
        return try {
            val delivered = ledger.transaction { records ->
                // A marker left in the pending state means the previous process may have died
                // after notify but before commit. A known commit failure or ambiguous notifier
                // result must not be replayed blindly.
                if (ledger.findReconciliation(operationKey)?.detailCode != NOTIFICATION_OUTBOX_PENDING) {
                    return@transaction false
                }
                if (ledger.hasOtherReconciliationForReminder(id, operationKey)) {
                    return@transaction false
                }
                ownsPendingMarker = true
                val index = records.indexOfFirst { it.id == id }
                if (index < 0) return@transaction false
                val current = records[index]
                if (current.revision != revision) return@transaction false
                if (current.status == ReminderStatus.FIRED) return@transaction resumingPendingOutbox
                if (current.status != ReminderStatus.SCHEDULED) return@transaction false
                if (current.paused) return@transaction false
                val now = clock()
                if (now < current.dueAtMs) return@transaction false
                if (!notificationGranted()) {
                    recordFailedOccurrenceAndAdvance(
                        records,
                        index,
                        current,
                        ReminderStatus.MISSED_NO_PERMISSION,
                        now
                    )
                    return@transaction false
                }
                val notificationAccepted = try {
                    notifier.notify(current)
                } catch (_: Throwable) {
                    notificationOutcomeUnknown = true
                    return@transaction false
                }
                if (!notificationAccepted) {
                    recordFailedOccurrenceAndAdvance(
                        records,
                        index,
                        current,
                        ReminderStatus.MISSED,
                        now
                    )
                    return@transaction false
                }
                val repeatMode = ReminderRepeat.fromWire(current.repeat) ?: ReminderRepeat.ONCE
                val nextDue = if (repeatMode != ReminderRepeat.ONCE && !current.paused) {
                    nextOccurrenceMs(current.dueAtMs, current.zoneId, repeatMode, now)
                } else null
                if (nextDue != null) {
                    records += current.copy(
                        id = "${current.id}:occurrence:${current.revision}",
                        status = ReminderStatus.FIRED,
                        updatedAtMs = now,
                        repeat = ReminderRepeat.ONCE.wire
                    )
                    val nextBase = current.copy(
                        dueAtMs = nextDue,
                        dedupeKey = dedupeKeyAfterChange(current, dueAtMs = nextDue),
                        revision = current.revision + 1,
                        status = ReminderStatus.SCHEDULED,
                        deliveryMode = ScheduleOutcome.UNSCHEDULED.wire,
                        deliveryGuaranteed = false,
                        updatedAtMs = now
                    )
                    records[index] = applySchedule(nextBase)
                    val pruned = pruneHistory(records)
                    records.clear()
                    records.addAll(pruned)
                } else {
                    records[index] = current.copy(
                        status = ReminderStatus.FIRED,
                        deliveryGuaranteed = current.deliveryGuaranteed,
                        updatedAtMs = now
                    )
                }
                true
            }
            if (notificationOutcomeUnknown) {
                ledger.updateReconciliation(pendingMarker.copy(
                    createdAtMs = clock(),
                    detailCode = NOTIFICATION_OUTCOME_UNKNOWN
                ))
            } else if (ownsPendingMarker) {
                // If this cleanup fails, a redelivered alarm observes FIRED and only clears the
                // stale marker; it does not post the notification again.
                ledger.removeReconciliation(operationKey)
            }
            delivered
        } catch (_: Exception) {
            ledger.updateReconciliation(pendingMarker.copy(
                createdAtMs = clock(),
                detailCode = "ledger_commit_failed"
            ))
            false
        }
    }

    private fun recordFailedOccurrenceAndAdvance(
        records: MutableList<ReminderRecord>,
        index: Int,
        current: ReminderRecord,
        failureStatus: ReminderStatus,
        now: Long
    ) {
        val repeatMode = ReminderRepeat.fromWire(current.repeat) ?: ReminderRepeat.ONCE
        val nextDue = if (repeatMode != ReminderRepeat.ONCE && !current.paused) {
            nextOccurrenceMs(current.dueAtMs, current.zoneId, repeatMode, now)
        } else null
        val failureMode = if (failureStatus == ReminderStatus.MISSED_NO_PERMISSION) {
            MODE_NOTIFICATION_DENIED
        } else current.deliveryMode
        if (nextDue == null) {
            records[index] = current.copy(
                status = failureStatus,
                deliveryMode = failureMode,
                deliveryGuaranteed = false,
                updatedAtMs = now
            )
            return
        }

        records += current.copy(
            id = "${current.id}:occurrence:${current.revision}",
            status = failureStatus,
            deliveryMode = failureMode,
            deliveryGuaranteed = false,
            updatedAtMs = now,
            repeat = ReminderRepeat.ONCE.wire
        )
        val next = current.copy(
            dueAtMs = nextDue,
            dedupeKey = dedupeKeyAfterChange(current, dueAtMs = nextDue),
            revision = current.revision + 1,
            status = ReminderStatus.SCHEDULED,
            deliveryMode = ScheduleOutcome.UNSCHEDULED.wire,
            deliveryGuaranteed = false,
            updatedAtMs = now
        )
        records[index] = applySchedule(next)
        val pruned = pruneHistory(records)
        records.clear()
        records.addAll(pruned)
    }

    fun rescheduleAll(): Int {
        val attempted = mutableListOf<ReminderRecord>()
        val now = clock()
        runCatching { ledger.pruneReconciliations(nowMs = now) }
        val unresolvedIds = runCatching { ledger.listReconciliations().mapNotNull { it.reminderId }.toSet() }
            .getOrElse { return 0 }
        return try {
            ledger.transaction { records ->
                var rescheduled = 0
                for (i in records.indices) {
                    val item = records[i]
                    if (item.status != ReminderStatus.SCHEDULED || item.paused || item.id in unresolvedIds) continue
                    if (item.dueAtMs <= now) {
                        val repeatMode = ReminderRepeat.fromWire(item.repeat) ?: ReminderRepeat.ONCE
                        val nextDue = if (repeatMode != ReminderRepeat.ONCE) {
                            nextOccurrenceMs(item.dueAtMs, item.zoneId, repeatMode, now)
                        } else null
                        if (nextDue != null) {
                            records += item.copy(
                                id = "${item.id}:occurrence:${item.revision}",
                                status = ReminderStatus.MISSED,
                                deliveryGuaranteed = false,
                                updatedAtMs = now,
                                repeat = ReminderRepeat.ONCE.wire
                            )
                            val advanced = item.copy(
                                dueAtMs = nextDue,
                                dedupeKey = dedupeKeyAfterChange(item, dueAtMs = nextDue),
                                revision = item.revision + 1,
                                deliveryMode = ScheduleOutcome.UNSCHEDULED.wire,
                                deliveryGuaranteed = false,
                                updatedAtMs = now
                            )
                            val next = applySchedule(advanced)
                            attempted += advanced
                            records[i] = next
                            if (next.isArmed()) rescheduled += 1
                            continue
                        }
                        records[i] = item.copy(
                            status = ReminderStatus.MISSED,
                            deliveryGuaranteed = false,
                            updatedAtMs = now
                        )
                        continue
                    }
                    val next = applySchedule(item.copy(updatedAtMs = now))
                    attempted += item
                    records[i] = next
                    if (next.isArmed()) rescheduled += 1
                }
                val pruned = pruneHistory(records)
                records.clear()
                records.addAll(pruned)
                rescheduled
            }
        } catch (_: Exception) {
            attempted.forEach { item ->
                reconciliationFailure(
                    ReminderReconciliation(
                        operationKey = "reschedule:${item.id}:${item.revision}",
                        operation = "reschedule",
                        reminderId = item.id,
                        revision = item.revision,
                        createdAtMs = clock()
                    )
                )
            }
            0
        }
    }

    private fun ReminderRecord.isArmed() =
        deliveryMode == ScheduleOutcome.EXACT.wire || deliveryMode == ScheduleOutcome.INEXACT.wire

    private fun ReminderRecord.withPermission(granted: Boolean): ReminderRecord =
        if (granted || status != ReminderStatus.SCHEDULED || paused) this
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
        MODE_PAUSED -> "已暂停提醒"
        MODE_NOTIFICATION_DENIED -> "通知权限或提醒渠道不可用，无法保证按时收到通知。开启后请再次提交相同提醒"
        ScheduleOutcome.EXACT.wire -> "已按精确闹钟安排提醒"
        ScheduleOutcome.INEXACT.wire -> "已安排提醒（系统仅允许非精确触发，可能因省电延迟）"
        else -> "已记录提醒，但系统调度失败，无法保证按时到达"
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

    private fun dedupeKeyAfterChange(
        current: ReminderRecord,
        title: String = current.title,
        dueAtMs: Long = current.dueAtMs
    ): String {
        val previousDefault = defaultDedupeKey(current.title, current.dueAtMs)
        return if (current.dedupeKey.isBlank() || current.dedupeKey == previousDefault) {
            defaultDedupeKey(title, dueAtMs)
        } else {
            current.dedupeKey
        }
    }

    private fun error(type: String, message: String): JSONObject = JSONObject().apply {
        put("status", "error")
        put("error_type", type)
        put("message", message)
    }

    private fun hasUnresolvedReconciliation(operationKey: String): Boolean =
        runCatching { ledger.hasReconciliation(operationKey) }.getOrDefault(true)

    private fun hasUnresolvedReconciliationForReminder(reminderId: String): Boolean =
        runCatching { ledger.hasReconciliationForReminder(reminderId) }.getOrDefault(true)

    private fun reconciliationKey(operation: String, identityMaterial: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$operation\u0000$identityMaterial".toByteArray(Charsets.UTF_8))
            .take(16)
            .joinToString("") { "%02x".format(it) }
        return "$operation:$digest"
    }

    private fun reconciliationFailure(marker: ReminderReconciliation): JSONObject =
        reconciliationNotice(marker.operationKey).apply {
            put("reconciliation_persisted", runCatching { ledger.recordReconciliation(marker) }.getOrDefault(false))
        }

    private fun reconciliationNoticeForPending(operationKey: String): JSONObject {
        val operationMarker = runCatching { ledger.hasReconciliation(operationKey) }.getOrDefault(false)
        return reconciliationNotice(operationKey).apply {
            put("reconciliation_persisted", operationMarker)
        }
    }

    private fun reconciliationNotice(operationKey: String): JSONObject =
        error("reconciliation_required", "提醒操作的持久回执未确认，请检查后再处理。").apply {
            put("reconciliation_key", operationKey)
        }

    companion object {
        const val PREFS_NAME = "wrist_reminders"
        const val KEY_RECORDS = "records_json"
        const val KEY_RECONCILIATIONS = "reconciliation_records_json"
        const val MODE_NOTIFICATION_DENIED = "notification_permission_denied"
        const val MODE_PAUSED = "paused"
        const val MAX_TITLE_LENGTH = 160
        const val MAX_REMINDERS = 64
        const val MAX_HISTORY = 32
        const val MIN_SNOOZE_MS = 60_000L
        const val DEFAULT_SNOOZE_MS = 5 * 60_000L
        const val MAX_SNOOZE_MS = 24 * 60 * 60_000L
        private const val NOTIFICATION_OUTBOX_PENDING = "notification_outbox_pending"
        private const val NOTIFICATION_OUTCOME_UNKNOWN = "notification_outcome_unknown"
    }
}

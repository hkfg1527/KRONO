package com.example.myapplication.agent.tools

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle

/** 已校验的日程草稿；毫秒数按调用方给的时区算好。 */
data class CalendarDraft(
    val title: String,
    val beginMs: Long,
    val endMs: Long,
    val allDay: Boolean,
    val location: String?,
    val description: String?,
    val reminderMinutes: Int?,
)

/**
 * 日程草稿的纯策略：时间解析、时长夹取、起止顺序。
 *
 * 这一层零 Android：交给日历应用的毫秒数必须已经算好并校验过。
 * "开始晚于结束"这种错误如果放过去，用户会在日历里看到一条 0 分钟的条目，
 * 而系统不会报任何错 —— 只能靠这里拦住。
 *
 * 为什么只有"交给日历应用"一条路：本机实测框架 `com.android.calendar` 库 0 行、
 * Google 日历手表版用私有 provider，直写 `Events` 无处可挂（见 `.dsh-shots/wear-api-tools.md` §2.3）。
 */
object CalendarPolicy {

    const val TOOL_CREATE_EVENT = "create_calendar_event"

    const val MAX_TITLE_CHARS = 200

    /** 单次日程最长一天：再长就该做成里程碑而不是一条日程。 */
    const val MAX_DURATION_MINUTES = 1440

    /** 提醒最多提前一周。 */
    const val MAX_REMINDER_MINUTES = 10_080

    const val DEFAULT_DURATION_MINUTES = 30

    private const val MILLIS_PER_MINUTE = 60_000L

    /** 只有这一种写法：`yyyy-MM-dd HH:mm`（本地时区）。多一种写法就是多一种歧义。 */
    private val LOCAL_FORMAT: DateTimeFormatter = DateTimeFormatter
        .ofPattern("uuuu-MM-dd HH:mm")
        .withResolverStyle(ResolverStyle.STRICT)

    /** 本地时间串 → 该时区的毫秒；格式不对就 null（不猜）。 */
    fun parseLocal(text: String?, zone: ZoneId): Long? {
        val raw = text?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return try {
            LocalDateTime.parse(raw, LOCAL_FORMAT).atZone(zone).toInstant().toEpochMilli()
        } catch (e: DateTimeParseException) {
            null
        }
    }

    /** 全天日程只取日期部分，从本地零点起算 24 小时。 */
    private fun parseLocalDate(text: String?, zone: ZoneId): LocalDate? {
        val millis = parseLocal(text, zone) ?: return null
        return java.time.Instant.ofEpochMilli(millis).atZone(zone).toLocalDate()
    }

    fun draftFrom(
        title: String?,
        beginLocal: String?,
        durationMinutes: Int?,
        endLocal: String?,
        allDay: Boolean,
        location: String?,
        description: String?,
        reminderMinutes: Int?,
        zone: ZoneId,
    ): PlanResult<CalendarDraft> {
        val cleanTitle = title?.trim().orEmpty()
        if (cleanTitle.isEmpty()) return PlanResult.Fail("invalid_event", "标题不能为空")
        if (beginLocal.isNullOrBlank()) return PlanResult.Fail("invalid_event", "开始时间不能为空")

        if (reminderMinutes != null && (reminderMinutes < 0 || reminderMinutes > MAX_REMINDER_MINUTES)) {
            return PlanResult.Fail("invalid_event", "提醒分钟必须在 0~" + MAX_REMINDER_MINUTES + "，收到 " + reminderMinutes)
        }

        val beginMs: Long
        val endMs: Long
        if (allDay) {
            val date = parseLocalDate(beginLocal, zone)
                ?: return PlanResult.Fail("invalid_event", "全天日程的开始时间要写成 yyyy-MM-dd HH:mm，收到 " + beginLocal)
            beginMs = date.atStartOfDay(zone).toInstant().toEpochMilli()
            // 全天日程按事件所在时区的次日当地零点结束，兼容夏令时 23/25 小时切换日
            endMs = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        } else {
            beginMs = parseLocal(beginLocal, zone)
                ?: return PlanResult.Fail("invalid_event", "开始时间要写成 yyyy-MM-dd HH:mm，收到 " + beginLocal)
            if (!endLocal.isNullOrBlank()) {
                endMs = parseLocal(endLocal, zone)
                    ?: return PlanResult.Fail("invalid_event", "结束时间要写成 yyyy-MM-dd HH:mm，收到 " + endLocal)
                if (endMs <= beginMs) {
                    return PlanResult.Fail("invalid_event", "结束时间必须晚于开始时间")
                }
            } else {
                val minutes = durationMinutes ?: DEFAULT_DURATION_MINUTES
                if (minutes <= 0 || minutes > MAX_DURATION_MINUTES) {
                    return PlanResult.Fail("invalid_event", "时长必须在 1~" + MAX_DURATION_MINUTES + " 分钟，收到 " + minutes)
                }
                endMs = beginMs + minutes * MILLIS_PER_MINUTE
            }
        }

        return PlanResult.Ok(
            CalendarDraft(
                title = truncate(cleanTitle),
                beginMs = beginMs,
                endMs = endMs,
                allDay = allDay,
                location = normalize(location),
                description = normalize(description),
                reminderMinutes = reminderMinutes,
            ),
        )
    }

    private fun truncate(title: String): String =
        if (title.length <= MAX_TITLE_CHARS) title else title.substring(0, MAX_TITLE_CHARS)

    private fun normalize(text: String?): String? {
        val trimmed = text?.trim().orEmpty()
        return if (trimmed.isEmpty()) null else trimmed
    }
}
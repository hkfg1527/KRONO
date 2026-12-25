package com.example.myapplication.agent.tools

import java.util.Calendar

/**
 * 闹钟 / 倒计时的纯策略：参数校验、星期映射、自然语言时长解析。
 *
 * 这一层零 Android：给 Intent 的数字必须已经校验完，任何"猜"都在这里做完，
 * 出错时给模型一个**可重试的错误码**与一句人话，而不是让它对着系统弹窗瞎猜。
 */
sealed class PlanResult<out T> {
    data class Ok<T>(val value: T) : PlanResult<T>()
    data class Fail(val code: String, val message: String) : PlanResult<Nothing>()
}

/** 已校验的闹钟参数。重复日是 ISO 星期（1=周一 … 7=周日），已去重升序。 */
data class AlarmPlan(
    val hour: Int,
    val minute: Int,
    val label: String?,
    val repeatWeekdays: List<Int>,
    val skipUi: Boolean,
    val vibrate: Boolean,
)

/** 已校验的倒计时参数。 */
data class TimerPlan(val seconds: Int, val label: String?, val skipUi: Boolean)

object WearClockPolicy {

    const val TOOL_SET_ALARM = "set_alarm"
    const val TOOL_START_TIMER = "start_timer"

    /** 标签上限：闹铃界面一行只放得下这么多，超了系统自己也会截，不如我们截得可预期。 */
    const val MAX_LABEL_CHARS = 40

    /** 倒计时上限一天：再长就不是"定时器"了，交给日历/闹钟。 */
    const val MAX_TIMER_SECONDS = 86_400

    /**
     * ISO 星期 → [Calendar] 的星期常量。
     *
     * `AlarmClock.EXTRA_DAYS` 收的是 `java.util.Calendar` 的常量，官方原文是
     * "Each day must be declared with an integer from the Calendar class, such as MONDAY"。
     * 而 Calendar 里 `SUNDAY = 1`、`MONDAY = 2`，所以 ISO 的 7（周日）必须绕回 1，不能直传。
     */
    fun isoToCalendarDay(iso: Int): Int = if (iso == 7) Calendar.SUNDAY else iso + 1

    fun planAlarm(
        hour: Int,
        minute: Int,
        label: String?,
        repeatWeekdays: List<Int>,
        skipUi: Boolean,
        vibrate: Boolean,
    ): PlanResult<AlarmPlan> {
        if (hour !in 0..23) return PlanResult.Fail("invalid_alarm", "hour 必须是 0~23，收到 " + hour)
        if (minute !in 0..59) return PlanResult.Fail("invalid_alarm", "minute 必须是 0~59，收到 " + minute)
        repeatWeekdays.firstOrNull { it !in 1..7 }?.let { bad ->
            return PlanResult.Fail("invalid_alarm", "星期必须是 1~7（ISO，1=周一），收到 " + bad)
        }
        return PlanResult.Ok(
            AlarmPlan(
                hour = hour,
                minute = minute,
                label = normalizeLabel(label),
                // 去重 + 升序：顺序与唯一性在这里定死，交给系统时只搬数字
                repeatWeekdays = repeatWeekdays.distinct().sorted(),
                skipUi = skipUi,
                vibrate = vibrate,
            ),
        )
    }

    fun planTimer(seconds: Int, label: String?, skipUi: Boolean): PlanResult<TimerPlan> {
        if (seconds <= 0 || seconds > MAX_TIMER_SECONDS) {
            return PlanResult.Fail(
                "invalid_duration",
                "倒计时秒数必须在 1~" + MAX_TIMER_SECONDS + "，收到 " + seconds,
            )
        }
        return PlanResult.Ok(TimerPlan(seconds = seconds, label = normalizeLabel(label), skipUi = skipUi))
    }

    /**
     * 解析"人话时长"：`90s` / `5m` / `5 分钟` / `1h30m` / `1分30秒` / 纯数字（当秒）。
     *
     * 解析失败一律返回 null —— 本函数**不猜**。工具侧拿到 null 就回 `invalid_duration`，
     * 由模型换个写法重试；猜一个接近值比报错更糟，用户会等到一个时间不对的闹铃。
     */
    fun parseDurationSeconds(text: String?): Int? {
        val raw = text?.trim().orEmpty()
        if (raw.isEmpty()) return null
        if (raw.all { it.isDigit() }) return clampSeconds(raw.toLongOrNull())
        var total = 0L
        var cursor = 0
        while (cursor < raw.length) {
            val start = cursor
            while (cursor < raw.length && raw[cursor].isDigit()) cursor++
            if (cursor == start) return null
            val value = raw.substring(start, cursor).toLongOrNull() ?: return null
            val unitStart = cursor
            while (cursor < raw.length && !raw[cursor].isDigit()) cursor++
            val unit = raw.substring(unitStart, cursor).trim().lowercase()
            val multiplier = unitSeconds(unit) ?: return null
            // 先检查剩余秒数，避免大数乘法溢出后误启短计时器。
            if (value > (MAX_TIMER_SECONDS - total) / multiplier) return null
            total += value * multiplier
        }
        return clampSeconds(total)
    }

    private fun unitSeconds(unit: String): Long? = when (unit) {
        "h", "hr", "hrs", "小时", "个小时", "钟头" -> 3600L
        "m", "min", "mins", "分钟", "分" -> 60L
        "s", "sec", "secs", "秒", "秒钟" -> 1L
        else -> null
    }

    private fun clampSeconds(total: Long?): Int? {
        val value = total ?: return null
        if (value <= 0L || value > MAX_TIMER_SECONDS.toLong()) return null
        return value.toInt()
    }

    /** 标签归一：只有空白当没传，超长截断（不用省略号，闹铃界面自己会截）。 */
    private fun normalizeLabel(label: String?): String? {
        val trimmed = label?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return if (trimmed.length <= MAX_LABEL_CHARS) trimmed else trimmed.substring(0, MAX_LABEL_CHARS)
    }
}
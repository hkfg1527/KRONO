package com.example.myapplication.agent.tools

import android.content.Intent
import android.provider.CalendarContract

/**
 * 把已校验的 [CalendarDraft] 变成日历应用的"新建日程"intent。
 *
 * 为什么不是直写 `Events`：本机实测框架日历库 0 行、Google 日历手表版用私有 provider，
 * 直写需要 `WRITE_CALENDAR` 且要挑一个可写日历 —— 这台表上挑不出来。
 * 因此交付方式是"打开日历的新建界面并预填"，用户在日历里点保存才真正落库。
 * 回执因此必须写 `needs_user_confirmation` / `verified=false`，不许说成"已创建"。
 */
object CalendarIntents {

    fun insertIntent(draft: CalendarDraft): Intent = Intent(Intent.ACTION_INSERT).apply {
        // 单独调用 setType 会清空已设置的事件 URI。
        setDataAndType(CalendarContract.Events.CONTENT_URI, "vnd.android.cursor.dir/event")
        putExtra(CalendarContract.Events.TITLE, draft.title)
        putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, draft.beginMs)
        putExtra(CalendarContract.EXTRA_EVENT_END_TIME, draft.endMs)
        putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, draft.allDay)
        draft.location?.let { putExtra(CalendarContract.Events.EVENT_LOCATION, it) }
        draft.description?.let { putExtra(CalendarContract.Events.DESCRIPTION, it) }
        // 提醒先不塞 intent extra：官方没有对应 extra，写 Reminders 表又回到"要权限"的死路。
        // 需要提醒时由用户在日历应用里自己加（工具回执里会说明这一点）。
    }

    /** 回执里给人看的一句话。 */
    fun summaryOf(draft: CalendarDraft, targetPackage: String): String {
        val whenText = if (draft.allDay) {
            "全天"
        } else {
            minutesText(draft.endMs - draft.beginMs)
        }
        return "已打开日历新建界面：" + draft.title + "（" + whenText + "）· " + targetPackage
    }

    private fun minutesText(spanMs: Long): String {
        val minutes = (spanMs / 60_000L).coerceAtLeast(0L)
        return if (minutes >= 60) {
            val h = minutes / 60
            val m = minutes % 60
            if (m == 0L) h.toString() + " 小时" else h.toString() + " 小时 " + m + " 分"
        } else {
            minutes.toString() + " 分钟"
        }
    }
}
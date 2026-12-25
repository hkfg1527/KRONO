package com.example.myapplication.agent.toolbox

/** Only fixed system actions. No URI, package, flags or extras supplied by the model. */
internal object DailyPages {
    data class Target(val action: String, val label: String)
    val routes = mapOf(
        "clock_view" to mapOf(
            "alarms" to Target("android.intent.action.SHOW_ALARMS", "闹钟列表"),
            "timers" to Target("android.intent.action.SHOW_TIMERS", "计时器列表"),
        ),
        "watch_settings" to mapOf(
            "wifi" to Target("android.settings.WIFI_SETTINGS", "Wi-Fi"),
            "bluetooth" to Target("android.settings.BLUETOOTH_SETTINGS", "蓝牙"),
            "sound" to Target("android.settings.SOUND_SETTINGS", "声音"),
            "display" to Target("android.settings.DISPLAY_SETTINGS", "显示"),
            "battery" to Target("android.settings.BATTERY_SAVER_SETTINGS", "省电"),
        ),
    )
    fun target(tool: String, page: String): Target? = routes[tool]?.get(page)
}

package com.example.myapplication.presentation.ui.settings

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.example.myapplication.R
import com.example.myapplication.agent.RuntimeDependencies
import com.example.myapplication.agent.SettingsChangeBus

/**
 * 顶部时钟的时间制式（设置项 [SettingsKey.CLOCK_FORMAT]）。
 *
 * 为什么是一个枚举而不是布尔：以后再加"跟随系统"或"带秒"时，布尔会立刻变成两个互斥开关。
 * 存的始终是枚举名（[fromStorage] 按名字读回），未知值退回历史行为 24 小时制 ——
 * 升级不该让用户的时钟自己变样。
 */
enum class ClockFormat(@StringRes val labelRes: Int) {
    H24(R.string.settings_clock_24h),
    H12(R.string.settings_clock_12h);

    companion object {
        /** 存储值 -> 制式；null / 未知名字一律退回 [H24]。 */
        fun fromStorage(raw: String?): ClockFormat =
            entries.firstOrNull { it.name == raw } ?: H24
    }
}

/**
 * 纯函数：时间制式 -> `SimpleDateFormat` 的图案。
 *
 * [ClockFormat.H24] 必须与 0.0.0.321 之前硬编码的 `"HH:mm"` 逐字相同 ——
 * 没动过这个设置的用户升级后看到的时钟不能有任何变化。
 * 12 小时制用 `"hh:mm a"`：`a` 的文案（AM/PM 或 上午/下午）由系统 Locale 决定，不在这里写死。
 */
fun clockPattern(format: ClockFormat): String = when (format) {
    ClockFormat.H24 -> "HH:mm"
    ClockFormat.H12 -> "hh:mm a"
}

/**
 * 当前时间制式（供 `presentation/ui/TopClockBar.kt` 使用）。
 *
 * 跟着 [SettingsChangeBus] 的版本号重读：网页控制台或设置页改了制式后，下一个整秒就生效，
 * 不需要杀进程。重读只发生在版本号变化时，每秒的时钟走字不会碰偏好。
 */
@Composable
fun rememberClockFormat(): ClockFormat {
    val context = LocalContext.current
    val revision by SettingsChangeBus.revision.collectAsState()
    return remember(revision) { RuntimeDependencies.from(context).preferences.clockFormat }
}

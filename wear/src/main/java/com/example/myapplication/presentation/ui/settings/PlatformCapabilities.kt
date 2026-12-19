package com.example.myapplication.presentation.ui.settings

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.speech.SpeechRecognizer
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import com.example.myapplication.presentation.ui.theme.dynamicAccentAvailable
import com.example.myapplication.presentation.ui.theme.platformDynamicAccent

/**
 * 宿主设备实际支持的硬件与平台能力快照。
 *
 * 用于在设置页隐藏当前设备不支持的选项（例如 API 30 无动态取色、无马达或无幅值控制、
 * 无麦克风或无系统语音识别服务、无旋转表冠、无预装时钟/日历应用）。
 */
data class PlatformCapabilities(
    val sdkInt: Int,
    val hasVibrator: Boolean,
    val hasAmplitudeControl: Boolean,
    val hasHapticPrimitives: Boolean,
    val hasMicrophone: Boolean,
    val hasSpeechRecognizer: Boolean,
    val hasDynamicColor: Boolean,
    val hasRotaryInput: Boolean,
    val hasSideKeys: Boolean,
    val hasClockApp: Boolean,
    val hasCalendarApp: Boolean,
) {
    /** 当前设备是否支持调整震动强度（支持 primitive 缩放或幅值控制）。 */
    val supportsHapticStrength: Boolean
        get() = hasVibrator && (hasHapticPrimitives || hasAmplitudeControl)

    companion object {
        /** 默认全支持快照：供纯 JVM 规格单测保持确定性行为。 */
        val AllSupported = PlatformCapabilities(
            sdkInt = 35,
            hasVibrator = true,
            hasAmplitudeControl = true,
            hasHapticPrimitives = true,
            hasMicrophone = true,
            hasSpeechRecognizer = true,
            hasDynamicColor = true,
            hasRotaryInput = true,
            hasSideKeys = true,
            hasClockApp = true,
            hasCalendarApp = true,
        )

        /** 探测当前宿主设备真实能力；全部系统调用均做异常保护并降级为保守值。 */
        fun detect(context: Context): PlatformCapabilities {
            val appContext = context.applicationContext ?: context
            val pm = runCatching { appContext.packageManager }.getOrNull()
            val sdk = Build.VERSION.SDK_INT

            val vibrator = runCatching {
                if (sdk >= Build.VERSION_CODES.S) {
                    appContext.getSystemService(VibratorManager::class.java)?.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    appContext.getSystemService(Vibrator::class.java)
                }
            }.getOrNull()
            val hasVibrator = runCatching { vibrator?.hasVibrator() == true }.getOrDefault(false)
            val hasAmplitudeControl = hasVibrator && sdk >= Build.VERSION_CODES.O &&
                runCatching { vibrator?.hasAmplitudeControl() == true }.getOrDefault(false)
            val hasPrimitives = hasVibrator && sdk >= Build.VERSION_CODES.R && runCatching {
                vibrator?.areAllPrimitivesSupported(
                    VibrationEffect.Composition.PRIMITIVE_TICK,
                    VibrationEffect.Composition.PRIMITIVE_CLICK,
                ) == true
            }.getOrDefault(false)

            val hasMic = pm?.let {
                runCatching { it.hasSystemFeature(PackageManager.FEATURE_MICROPHONE) }.getOrDefault(false)
            } ?: false
            val hasSpeech = hasMic && runCatching {
                SpeechRecognizer.isRecognitionAvailable(appContext)
            }.getOrDefault(false)

            val hasDynamicColor = dynamicAccentAvailable(sdk) &&
                platformDynamicAccent(appContext, sdk) != null

            val isWatch = pm?.let {
                runCatching { it.hasSystemFeature(PackageManager.FEATURE_WATCH) }.getOrDefault(false)
            } ?: false
            val hasCrownFeature = pm?.let {
                runCatching { it.hasSystemFeature("oplus.wear.support.crown") }.getOrDefault(false)
            } ?: false
            val hasRotaryDevice = runCatching {
                InputDevice.getDeviceIds().any { id ->
                    val dev = InputDevice.getDevice(id) ?: return@any false
                    dev.supportsSource(InputDevice.SOURCE_ROTARY_ENCODER) ||
                        dev.name.contains("crown", ignoreCase = true) ||
                        dev.name.contains("rotary", ignoreCase = true) ||
                        (dev.supportsSource(InputDevice.SOURCE_MOUSE) &&
                            dev.motionRanges.any { it.axis == MotionEvent.AXIS_VSCROLL })
                }
            }.getOrDefault(false)
            val hasRotaryInput = isWatch || hasCrownFeature || hasRotaryDevice

            // 部分穿戴设备（如 OPPO OWW251）的侧键不通过 KeyCharacterMap.deviceHasKey 暴露，
            // 因此手表设备默认保留侧键映射，仅在明确的非手表无侧键设备上隐藏。
            val hasSideKeys = isWatch || runCatching {
                KeyCharacterMap.deviceHasKey(KeyEvent.KEYCODE_STEM_1) ||
                    KeyCharacterMap.deviceHasKey(KeyEvent.KEYCODE_STEM_2)
            }.getOrDefault(false)

            val hasClockApp = pm?.let {
                runCatching {
                    Intent(AlarmClock.ACTION_SET_ALARM).resolveActivity(it) != null ||
                        Intent(AlarmClock.ACTION_SET_TIMER).resolveActivity(it) != null
                }.getOrDefault(false)
            } ?: false
            val hasCalendarApp = pm?.let {
                runCatching {
                    Intent(Intent.ACTION_INSERT).setData(CalendarContract.Events.CONTENT_URI)
                        .resolveActivity(it) != null
                }.getOrDefault(false)
            } ?: false

            return PlatformCapabilities(
                sdkInt = sdk,
                hasVibrator = hasVibrator,
                hasAmplitudeControl = hasAmplitudeControl,
                hasHapticPrimitives = hasPrimitives,
                hasMicrophone = hasMic,
                hasSpeechRecognizer = hasSpeech,
                hasDynamicColor = hasDynamicColor,
                hasRotaryInput = hasRotaryInput,
                hasSideKeys = hasSideKeys,
                hasClockApp = hasClockApp,
                hasCalendarApp = hasCalendarApp,
            )
        }

        /** 根据宿主实际能力过滤掉不可用设置项，并移除过滤后变成空的分区。 */
        fun filterSections(
            sections: List<SettingSection>,
            caps: PlatformCapabilities,
        ): List<SettingSection> = sections.mapNotNull { section ->
            val kept = section.items.filter { isKeySupported(it.key, caps) }
            if (kept.isEmpty()) null else section.copy(items = kept)
        }

        fun isKeySupported(key: SettingsKey, caps: PlatformCapabilities): Boolean = when (key) {
            SettingsKey.HAPTICS,
            SettingsKey.TOOL_VIBRATE -> caps.hasVibrator
            SettingsKey.HAPTIC_STRENGTH -> caps.supportsHapticStrength
            SettingsKey.ASR,
            SettingsKey.ASR_PROVIDER,
            SettingsKey.ASR_LIVE_TRANSCRIPT,
            SettingsKey.BAIDU_API_KEY,
            SettingsKey.BAIDU_SECRET_KEY -> caps.hasMicrophone
            SettingsKey.ROTARY_GAIN -> caps.hasRotaryInput
            SettingsKey.SIDE_KEY_SHORT,
            SettingsKey.SIDE_KEY_LONG -> caps.hasSideKeys
            SettingsKey.TOOL_CLOCK -> caps.hasClockApp
            SettingsKey.TOOL_CALENDAR -> caps.hasCalendarApp
            else -> true
        }
    }
}

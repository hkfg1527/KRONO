package com.example.myapplication.agent

/**
 * 宿主设备形态描述（纯函数，JVM 单测直接覆盖）。
 *
 * 区分 Wear OS 与非 Wear OS 原生安卓手表、以及圆屏与方/矩形屏，
 * 避免在系统提示词中向模型注入错误的设备形态事实。
 */
internal object HostDeviceDescription {

    fun format(
        isWatch: Boolean,
        hasWearableLibrary: Boolean,
        isRound: Boolean,
        sdkInt: Int,
    ): String {
        val shape = if (isRound) "圆屏" else "方/矩形屏"
        return if (isWatch && hasWearableLibrary) {
            "Wear OS ${shape}穿戴设备（API $sdkInt；具体型号不写死，避免告知模型错误事实）"
        } else {
            "原生 Android ${shape}穿戴设备（非 Wear OS，API $sdkInt；具体型号不写死，避免告知模型错误事实）"
        }
    }
}

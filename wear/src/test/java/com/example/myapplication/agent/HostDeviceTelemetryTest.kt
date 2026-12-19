package com.example.myapplication.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostDeviceTelemetryTest {

    @Test
    fun reportsWearOsWhenBothWatchFeatureAndWearableLibraryExist() {
        val text = HostDeviceDescription.format(
            isWatch = true,
            hasWearableLibrary = true,
            isRound = true,
            sdkInt = 34,
        )
        assertTrue(text.contains("Wear OS 圆屏穿戴设备"))
        assertTrue(text.contains("API 34"))
        assertFalse(text.contains("非 Wear OS"))
    }

    @Test
    fun reportsNonWearAndroidForRectangularOrdinaryWatch() {
        val text = HostDeviceDescription.format(
            isWatch = false,
            hasWearableLibrary = false,
            isRound = false,
            sdkInt = 30,
        )
        assertTrue(text.contains("原生 Android 方/矩形屏穿戴设备"))
        assertTrue(text.contains("非 Wear OS"))
        assertTrue(text.contains("API 30"))
    }

    @Test
    fun reportsNonWearAndroidWhenWatchFeatureExistsWithoutWearableLibrary() {
        val text = HostDeviceDescription.format(
            isWatch = true,
            hasWearableLibrary = false,
            isRound = true,
            sdkInt = 33,
        )
        assertTrue(text.contains("原生 Android 圆屏穿戴设备"))
        assertTrue(text.contains("非 Wear OS"))
        assertEquals(
            "原生 Android 圆屏穿戴设备（非 Wear OS，API 33；具体型号不写死，避免告知模型错误事实）",
            text,
        )
    }
}

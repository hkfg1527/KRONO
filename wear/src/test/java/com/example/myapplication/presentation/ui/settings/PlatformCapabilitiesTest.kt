package com.example.myapplication.presentation.ui.settings

import com.example.myapplication.agent.ReasoningEffort
import com.example.myapplication.agent.ReplyStyle
import com.example.myapplication.agent.TtsQueueMode
import com.example.myapplication.appearance.SettingsStyle
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlatformCapabilitiesTest {

    private fun baseValues(caps: PlatformCapabilities) = SettingsValues(
        baseUrl = "https://api.deepseek.com",
        apiKeySet = true,
        modelName = "deepseek-chat",
        modelOptions = listOf("deepseek-chat"),
        requestTimeoutSeconds = 40,
        requestRetries = 1,
        wifiOnly = false,
        consoleAddress = "192.168.1.2:8080",
        consoleCode = "1234",
        mcpEndpoint = "",
        mcpEnabled = false,
        temperature = 0.7f,
        samplingTopP = 1f,
        maxOutputTokens = 2048,
        reasoningEffort = ReasoningEffort.MEDIUM,
        replyStyle = ReplyStyle.BALANCED,
        defaultThinking = true,
        showThoughtChain = true,
        maxContextTurns = 20,
        stream = true,
        autoCompress = true,
        compressThreshold = 0.8f,
        toolDeviceStatus = true,
        toolVibrate = true,
        toolWeather = true,
        toolWebSearch = true,
        asr = true,
        autoSpeak = true,
        ttsSpeechRate = 1f,
        ttsVolume = 0.8f,
        ttsQueue = TtsQueueMode.INTERRUPT,
        style = SettingsStyle.M3E,
        rotaryGain = 1f,
        haptics = true,
        hapticAmplitude = HapticAmplitude.STANDARD,
        animations = true,
        compact = false,
        memoryEnabled = true,
        systemPrompt = "",
        capabilities = caps,
    )

    @Test
    fun android11WatchWithoutDynamicColorHidesMonetButKeepsHapticsAndRotary() {
        val oww251 = PlatformCapabilities(
            sdkInt = 30,
            hasVibrator = true,
            hasAmplitudeControl = true,
            hasHapticPrimitives = false,
            hasMicrophone = true,
            hasSpeechRecognizer = false,
            hasDynamicColor = false,
            hasRotaryInput = true,
            hasSideKeys = true,
            hasClockApp = true,
            hasCalendarApp = false,
        )
        val sections = buildSettingsSections(baseValues(oww251))
        assertNotNull(sections.itemOf(SettingsKey.HAPTICS))
        assertNotNull(sections.itemOf(SettingsKey.HAPTIC_STRENGTH))
        assertNotNull(sections.itemOf(SettingsKey.ROTARY_GAIN))
        assertNotNull(sections.itemOf(SettingsKey.TOOL_CLOCK))
        assertNull(sections.itemOf(SettingsKey.TOOL_CALENDAR))

        val accent = sections.itemOf(SettingsKey.ACCENT_PRESET)!!.control as SettingControl.Choice
        assertFalse("API 30 无动态色时应隐藏 MONET 选项", accent.options.any { it.value == "MONET" })
        assertTrue("默认 MONO 必须保留", accent.options.any { it.value == "MONO" })

        val asrProvider = sections.itemOf(SettingsKey.ASR_PROVIDER)!!.control as SettingControl.Choice
        assertFalse("无系统语音识别服务时应隐藏 SYSTEM 选项", asrProvider.options.any { it.value == "SYSTEM" })
        assertTrue("百度云识别应保留", asrProvider.options.any { it.value == "BAIDU" })
    }

    @Test
    fun deviceWithoutMotorOrMicHidesDependentSettings() {
        val bare = PlatformCapabilities(
            sdkInt = 30,
            hasVibrator = false,
            hasAmplitudeControl = false,
            hasHapticPrimitives = false,
            hasMicrophone = false,
            hasSpeechRecognizer = false,
            hasDynamicColor = false,
            hasRotaryInput = false,
            hasSideKeys = false,
            hasClockApp = false,
            hasCalendarApp = false,
        )
        val sections = buildSettingsSections(baseValues(bare))
        assertNull(sections.itemOf(SettingsKey.HAPTICS))
        assertNull(sections.itemOf(SettingsKey.HAPTIC_STRENGTH))
        assertNull(sections.itemOf(SettingsKey.TOOL_VIBRATE))
        assertNull(sections.itemOf(SettingsKey.ASR))
        assertNull(sections.itemOf(SettingsKey.ASR_PROVIDER))
        assertNull(sections.itemOf(SettingsKey.BAIDU_API_KEY))
        assertNull(sections.itemOf(SettingsKey.ROTARY_GAIN))
        assertNull(sections.itemOf(SettingsKey.SIDE_KEY_SHORT))
        assertNull(sections.itemOf(SettingsKey.SIDE_KEY_LONG))
    }

    @Test
    fun fixedMotorWithoutAmplitudeOrPrimitivesHidesStrengthOnly() {
        val fixedMotor = PlatformCapabilities.AllSupported.copy(
            hasVibrator = true,
            hasAmplitudeControl = false,
            hasHapticPrimitives = false,
        )
        val sections = buildSettingsSections(baseValues(fixedMotor))
        assertNotNull(sections.itemOf(SettingsKey.HAPTICS))
        assertNull(sections.itemOf(SettingsKey.HAPTIC_STRENGTH))
    }
}

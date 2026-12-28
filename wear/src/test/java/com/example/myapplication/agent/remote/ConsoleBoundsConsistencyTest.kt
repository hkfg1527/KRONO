package com.example.myapplication.agent.remote

import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.FakeSharedPreferences
import com.example.myapplication.agent.ReasoningEffort
import com.example.myapplication.agent.ReplyStyle
import com.example.myapplication.agent.TtsQueueMode
import com.example.myapplication.appearance.SettingsStyle
import com.example.myapplication.presentation.ui.settings.HapticAmplitude
import com.example.myapplication.presentation.ui.settings.SettingControl
import com.example.myapplication.presentation.ui.settings.SettingsKey
import com.example.myapplication.presentation.ui.settings.SettingsValues
import com.example.myapplication.presentation.ui.settings.allItems
import com.example.myapplication.presentation.ui.settings.buildSettingsSections
import com.example.myapplication.presentation.ui.settings.itemOf
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 同一个数值设置，手表页与网页控制台必须给**同一段区间**，存储层必须把区间外的值夹回来。
 *
 * 为什么要这条：两套界面各写各的上下界时，症状是双向的静默损坏 ——
 * 手表设了 1.8 的温度，网页端字段上限 1.5，保存直接被拒；
 * 网页设了 64 的输出上限，手表滑杆区间却是 256..8192，用户一碰表冠就被夹成 256。
 * 断言在"区间相等 + 存储夹取"两处同时守，谁改一边都会当场红。
 */
class ConsoleBoundsConsistencyTest {

    /** 网页字段键 → 手表设置键：这两边描述的是同一个偏好。 */
    private val shared = linkedMapOf(
        "temperature" to SettingsKey.TEMPERATURE,
        "maxOutputTokens" to SettingsKey.MAX_OUTPUT,
        "maxContextTurns" to SettingsKey.CONTEXT_TURNS,
        "requestTimeoutSeconds" to SettingsKey.TIMEOUT,
        "requestRetries" to SettingsKey.REQUEST_RETRIES,
        "retryBackoffMs" to SettingsKey.RETRY_BACKOFF_MS,
        "netDiagTimeoutMs" to SettingsKey.NET_DIAG_TIMEOUT_MS,
        "mcpMaxToolPages" to SettingsKey.MCP_MAX_TOOL_PAGES,
        "streamEmitIntervalMs" to SettingsKey.STREAM_EMIT_INTERVAL_MS,
        "streamEmitChars" to SettingsKey.STREAM_EMIT_CHARS,
        "keepLastTurns" to SettingsKey.KEEP_LAST_TURNS,
        "maxAgentSteps" to SettingsKey.MAX_AGENT_STEPS,
        "modelCallBudget" to SettingsKey.MODEL_CALL_BUDGET,
        "modelRepeatLimit" to SettingsKey.MODEL_REPEAT_LIMIT,
        "modelRunTimeoutSeconds" to SettingsKey.MODEL_RUN_TIMEOUT_SECONDS,
        "maxConcurrentTasks" to SettingsKey.MAX_CONCURRENT_TASKS,
        "idleSpinStopAfter" to SettingsKey.IDLE_SPIN_STOP_AFTER,
        "toolResultMaxChars" to SettingsKey.TOOL_RESULT_MAX_CHARS,
        "subagentMaxDepth" to SettingsKey.SUBAGENT_MAX_DEPTH,
        "subagentIdleSpinLimit" to SettingsKey.SUBAGENT_IDLE_SPIN_LIMIT,
        "historyCompressThreshold" to SettingsKey.COMPRESS_THRESHOLD,
        "hapticStrength" to SettingsKey.HAPTIC_STRENGTH,
    )

    private fun values() = SettingsValues(
        baseUrl = "https://api.deepseek.com",
        apiKeySet = true,
        modelName = "deepseek-chat",
        modelOptions = listOf("deepseek-chat", "deepseek-reasoner"),
        requestTimeoutSeconds = 40,
        requestRetries = 1,
        wifiOnly = false,
        consoleAddress = "192.168.1.23:8080",
        consoleCode = "4821",
        mcpEndpoint = "http://127.0.0.1:8790",
        mcpEnabled = true,
        temperature = 0.7f,
        samplingTopP = 1f,
        maxOutputTokens = 2048,
        reasoningEffort = ReasoningEffort.MEDIUM,
        replyStyle = ReplyStyle.BALANCED,
        defaultThinking = true,
        showThoughtChain = true,
        maxContextTurns = 30,
        stream = true,
        autoCompress = true,
        compressThreshold = 0.8f,
        toolDeviceStatus = true,
        toolVibrate = false,
        toolWeather = true,
        toolWebSearch = true,
        asr = true,
        autoSpeak = false,
        ttsSpeechRate = 1f,
        ttsVolume = 0.8f,
        ttsQueue = TtsQueueMode.INTERRUPT,
        style = SettingsStyle.M3E,
        rotaryGain = 1f,
        haptics = true,
        hapticAmplitude = HapticAmplitude.STANDARD,
        hapticStrength = 0.55f,
        animations = true,
        compact = false,
        memoryEnabled = true,
        systemPrompt = "",
    )

    @Test
    fun webAndWatchMustAgreeOnEverySharedNumericRange() {
        val sections = buildSettingsSections(values())

        for ((field, key) in shared) {
            val console = ConsoleFields.field(field)
            assertEquals("$field 必须有网页字段", true, console != null)
            val watch = sections.itemOf(key)?.control as? SettingControl.Number
            assertEquals("$field 必须有手表数值控件", true, watch != null)

            assertEquals("$field 下界：网页与手表必须一致", watch!!.min.toDouble(), console!!.min!!, 1e-6)
            assertEquals("$field 上界：网页与手表必须一致", watch.max.toDouble(), console.max!!, 1e-6)
        }
    }

    @Test
    fun storageMustClampValuesOutsideTheAgreedRange() {
        val preferences = AgentPreferences(FakeSharedPreferences())

        preferences.temperature = 5f
        assertEquals("温度必须夹到表端上界 2.0", 2f, preferences.temperature, 1e-6f)
        preferences.temperature = -1f
        assertEquals("温度必须夹到表端下界 0", 0f, preferences.temperature, 1e-6f)

        preferences.maxOutputTokens = 16
        assertEquals("输出上限必须夹到表端下界 256", 256, preferences.maxOutputTokens)
        preferences.maxOutputTokens = 999_999
        assertEquals("输出上限必须夹到表端上界 8192", 8192, preferences.maxOutputTokens)
    }
}

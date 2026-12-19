package com.example.myapplication.agent.remote

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import android.speech.SpeechRecognizer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.example.myapplication.agent.AgentDispatcher
import com.example.myapplication.agent.GestureAction
import com.example.myapplication.agent.ModelConfigCodec
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ReasoningEffort
import com.example.myapplication.agent.SandboxLevel
import com.example.myapplication.agent.SettingsChangeBus
import com.example.myapplication.agent.ToolApprovalPolicy
import com.example.myapplication.agent.TtsQueueMode
import com.example.myapplication.agent.ProviderProfile
import com.example.myapplication.agent.ProviderProfileBook
import com.example.myapplication.agent.ReplyStyle
import com.example.myapplication.appearance.SettingsStyle
import com.example.myapplication.agent.providerProfileId
import com.example.myapplication.agent.contract.AgentMemory
import com.example.myapplication.agent.contract.MemoryEntry
import com.example.myapplication.agent.contract.SecurityMode
import com.example.myapplication.agent.net.DiagnosticSummaryFormatter
import com.example.myapplication.agent.net.DiagnosticTimeouts
import com.example.myapplication.agent.net.NetworkDiagnosisStore
import com.example.myapplication.agent.net.NetworkDiagnostics
import com.example.myapplication.agent.privilege.PrivilegeManager
import com.example.myapplication.presentation.ui.settings.AccentPreset
import com.example.myapplication.presentation.ui.settings.AppearanceStore
import com.example.myapplication.presentation.ui.settings.ClockFormat
import com.example.myapplication.presentation.ui.settings.HapticAmplitude
import com.example.myapplication.presentation.ui.settings.TtsInterruptMode
import com.example.myapplication.presentation.ui.settings.WearAppearance
import com.example.myapplication.voice.AsrResult
import com.example.myapplication.voice.AudioRecordWavCapture
import com.example.myapplication.voice.VoiceAsrGateway
import kotlinx.coroutines.runBlocking

/**
 * 令牌持久化：独立 prefs 文件，避免用户点"清空记忆"（AgentPreferences.resetAll）时把控制台令牌一起清掉。
 */
class ConsoleTokenStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun current(): String = prefs.getString(KEY_TOKEN, null).orEmpty()

    /** 首次启动生成并落盘；已存在且格式合法则原样返回。 */
    fun getOrCreate(): String {
        val existing = current()
        if (ConsoleToken.isValidFormat(existing)) return existing
        val fresh = ConsoleToken.generate()
        prefs.edit().putString(KEY_TOKEN, fresh).commit()
        return fresh
    }

    fun rotate(): String {
        val fresh = ConsoleToken.generate()
        prefs.edit().putString(KEY_TOKEN, fresh).commit()
        return fresh
    }

    companion object {
        const val PREFS_NAME = "console_prefs"
        const val KEY_TOKEN = "console_token"
    }
}

/** settings 的全部读写都落到现有 [AgentPreferences] 与外观存储，键名与其真实属性一一对应。 */
class AgentPreferencesSettingsPort(
    private val preferences: AgentPreferences,
    private val appearancePrefs: SharedPreferences? = null,
) : ConsoleSettingsPort {

    override fun snapshot(): Map<String, Any?> = linkedMapOf(
        "baseUrl" to preferences.baseUrl,
        "apiKey" to preferences.apiKey,
        "modelName" to preferences.modelName,
        "temperature" to preferences.temperature,
        "maxOutputTokens" to preferences.maxOutputTokens,
        "customSystemPrompt" to preferences.customSystemPrompt,
        "securityMode" to preferences.securityMode.name,
        "maxContextTurns" to preferences.maxContextTurns,
        "asrProvider" to preferences.asrProvider,
        "baiduApiKey" to preferences.baiduApiKey,
        "baiduSecretKey" to preferences.baiduSecretKey,
        "asrEnabled" to preferences.asrEnabled,
        "toolDeviceStatusEnabled" to preferences.toolDeviceStatusEnabled,
        "toolVibrateEnabled" to preferences.toolVibrateEnabled,
        "toolMatrixDensityEnabled" to preferences.toolMatrixDensityEnabled,
        "toolWebSearchEnabled" to preferences.toolWebSearchEnabled,
        "toolClockEnabled" to preferences.toolClockEnabled,
        "toolCalendarEnabled" to preferences.toolCalendarEnabled,
        "isMcpEnabled" to preferences.isMcpEnabled,
        "mcpEndpoint" to preferences.mcpEndpoint,
        "providerProfiles" to webProviderProfiles(preferences),
        "matrixSpacingDp" to preferences.matrixSpacingDp,
        "streamMode" to preferences.streamMode,
        "animationsEnabled" to preferences.animationsEnabled,
        "subAgentEnabled" to preferences.subAgentEnabled,
        "compactMode" to preferences.compactMode,
        "providerManagedSearchEnabled" to preferences.providerManagedSearchEnabled,
        "autoSpeakReplies" to preferences.autoSpeakReplies,
        "asrLiveTranscript" to preferences.asrLiveTranscript,
        "defaultThinkingEnabled" to preferences.defaultThinkingEnabled,
        "visionEnabled" to preferences.visionEnabled,
        "replyStyle" to preferences.replyStyle,
        "settingsStyle" to preferences.settingsStyle.name,
        "memoryEnabled" to preferences.memoryEnabled,
        "autoCompressContext" to preferences.autoCompressContext,
        "sandboxLevel" to preferences.sandboxLevel.storageKey,
        "toolApprovalPolicy" to preferences.toolApprovalPolicy.storageKey,
        "historyCompressThreshold" to preferences.historyCompressThreshold,
        "requestTimeoutSeconds" to preferences.requestTimeoutSeconds,
        "requestRetries" to preferences.requestRetries,
        "retryBackoffMs" to preferences.retryBackoffMs,
        "wifiOnlyRequests" to preferences.wifiOnlyRequests,
        "hapticsEnabled" to preferences.hapticsEnabled,
        "hasCompletedOnboarding" to preferences.hasCompletedOnboarding,
        "samplingTopP" to preferences.samplingTopP,
        "reasoningEffort" to preferences.reasoningEffort,
        "showThoughtChain" to preferences.showThoughtChain,
        "idleSpinStopAfter" to preferences.idleSpinStopAfter,
        "ttsSpeechRate" to preferences.ttsSpeechRate,
        "ttsVolume" to preferences.ttsVolume,
        "ttsQueueMode" to preferences.ttsQueueMode.name,
        "rotaryGain" to preferences.rotaryScrollGain,
        "hapticAmplitude" to preferences.hapticAmplitude.name,
        "hapticStrength" to preferences.hapticStrength,
        "fontScale" to readFontScale(),
        "accentPreset" to readAccentPreset(),
        "modelConfigsJson" to ModelConfigCodec.forConsole(preferences.modelConfigsJson),
        "contextWindowTokens" to preferences.contextWindowTokens,
        "keepLastTurns" to preferences.keepLastTurns,
        "compactStrategy" to preferences.compactStrategy,
        "summaryModel" to preferences.summaryModel,
        "maxAgentSteps" to preferences.maxAgentSteps,
        "toolRulesJson" to preferences.toolRulesJson,
        "mcpHeadersJson" to preferences.mcpHeadersJson,
        "mcpDisabledToolsJson" to preferences.mcpDisabledToolsJson,
        "customHeaders" to preferences.customHeadersJson,
        "proxyUrl" to preferences.proxyUrl,
        "promptPresetsJson" to preferences.promptPresetsJson,
        "activePromptPresetId" to preferences.activePromptPresetId,
        "subagentMaxDepth" to preferences.subagentMaxDepth,
        "subagentIdleSpinLimit" to preferences.subagentIdleSpinLimit,
        "imageDetail" to preferences.imageDetail,
        "parallelToolCalls" to preferences.parallelToolCalls,
        "autoExpandThought" to preferences.autoExpandThought,
        "foldThought" to preferences.foldThought,
        "followReply" to preferences.followReply,
        "bottomBarAutoHideMs" to preferences.bottomBarAutoHideMs.toInt(),
        "clockFormat" to preferences.clockFormat.name,
        "sessionRetentionDays" to preferences.sessionRetentionDays,
        "ttsInterruptMode" to preferences.ttsInterruptMode.name,
        "streamEmitIntervalMs" to preferences.streamEmitIntervalMs,
        "streamEmitChars" to preferences.streamEmitChars,
        "mcpMaxToolPages" to preferences.mcpMaxToolPages,
        "toolResultMaxChars" to preferences.toolResultMaxChars,
        "shellCommandTimeoutMs" to preferences.shellCommandTimeoutMs.toInt(),
        "approvalAllowThreshold" to preferences.approvalAllowThreshold,
        "netDiagTimeoutMs" to preferences.netDiagTimeoutMs,
        "longPressAction" to preferences.longPressAction.storageKey,
        "doubleTapAction" to preferences.doubleTapAction.storageKey,
        "sideKeyShortAction" to preferences.sideKeyShortAction.storageKey,
        "sideKeyLongAction" to preferences.sideKeyLongAction.storageKey,
    )

    override fun write(key: String, value: Any): ConsoleWriteResult {
        when (key) {
            "baseUrl" -> preferences.baseUrl = value as? String ?: return ConsoleWriteResult.READ_ONLY
            "apiKey" -> preferences.apiKey = value as? String ?: return ConsoleWriteResult.READ_ONLY
            "modelName" -> preferences.modelName = value as? String ?: return ConsoleWriteResult.READ_ONLY
            "temperature" -> preferences.temperature =
                (value as? Number)?.toFloat() ?: return ConsoleWriteResult.READ_ONLY
            "maxOutputTokens" -> preferences.maxOutputTokens = value as? Int ?: return ConsoleWriteResult.READ_ONLY
            "customSystemPrompt" -> preferences.customSystemPrompt = value as? String ?: return ConsoleWriteResult.READ_ONLY
            "securityMode" -> {
                val name = value as? String ?: return ConsoleWriteResult.READ_ONLY
                val mode = SecurityMode.values().firstOrNull { it.name == name } ?: return ConsoleWriteResult.READ_ONLY
                preferences.securityMode = mode
            }
            "maxContextTurns" -> preferences.maxContextTurns = value as? Int ?: return ConsoleWriteResult.READ_ONLY
            "requestTimeoutSeconds" -> preferences.requestTimeoutSeconds =
                value as? Int ?: return ConsoleWriteResult.READ_ONLY
            "requestRetries" -> preferences.requestRetries =
                value as? Int ?: return ConsoleWriteResult.READ_ONLY
            "retryBackoffMs" -> preferences.retryBackoffMs =
                value as? Int ?: return ConsoleWriteResult.READ_ONLY
            "wifiOnlyRequests" -> preferences.wifiOnlyRequests =
                value as? Boolean ?: return ConsoleWriteResult.READ_ONLY
            "hapticsEnabled" -> preferences.hapticsEnabled =
                value as? Boolean ?: return ConsoleWriteResult.READ_ONLY
            "asrProvider" -> preferences.asrProvider = value as? String ?: return ConsoleWriteResult.READ_ONLY
            "baiduApiKey" -> preferences.baiduApiKey = value as? String ?: return ConsoleWriteResult.READ_ONLY
            "baiduSecretKey" -> preferences.baiduSecretKey = value as? String ?: return ConsoleWriteResult.READ_ONLY
            "asrEnabled" -> preferences.asrEnabled = value as? Boolean ?: return ConsoleWriteResult.READ_ONLY
            "toolDeviceStatusEnabled" -> preferences.toolDeviceStatusEnabled = value as? Boolean ?: return ConsoleWriteResult.READ_ONLY
            "toolVibrateEnabled" -> preferences.toolVibrateEnabled = value as? Boolean ?: return ConsoleWriteResult.READ_ONLY
            "toolMatrixDensityEnabled" -> preferences.toolMatrixDensityEnabled = value as? Boolean ?: return ConsoleWriteResult.READ_ONLY
            "toolWebSearchEnabled" -> preferences.toolWebSearchEnabled = value as? Boolean ?: return ConsoleWriteResult.READ_ONLY
            "toolClockEnabled" -> preferences.toolClockEnabled = value as? Boolean ?: return ConsoleWriteResult.READ_ONLY
            "toolCalendarEnabled" -> preferences.toolCalendarEnabled = value as? Boolean ?: return ConsoleWriteResult.READ_ONLY
            "isMcpEnabled" -> preferences.isMcpEnabled = value as? Boolean ?: return ConsoleWriteResult.READ_ONLY
            "mcpEndpoint" -> preferences.mcpEndpoint = value as? String ?: return ConsoleWriteResult.READ_ONLY
            "providerProfiles" -> if (!saveWebProviderProfiles(preferences, value)) {
                // 存储层拒绝（例如第 6 套档案 / 重名）：走 REJECTED 而不是 READ_ONLY，
                // 否则网页会把这次改动当成"后端还没有这个字段"的草稿，然后静默回滚
                return ConsoleWriteResult.REJECTED
            }
            "matrixSpacingDp" -> preferences.matrixSpacingDp =
                (value as? Number)?.toFloat() ?: return ConsoleWriteResult.READ_ONLY
            "streamMode" -> preferences.streamMode = value as? Boolean ?: return ConsoleWriteResult.READ_ONLY
            "animationsEnabled" -> preferences.animationsEnabled =
                value as? Boolean ?: return ConsoleWriteResult.READ_ONLY
            "subAgentEnabled" -> preferences.subAgentEnabled =
                value as? Boolean ?: return ConsoleWriteResult.READ_ONLY
            "compactMode" -> preferences.compactMode =
                value as? Boolean ?: return ConsoleWriteResult.READ_ONLY
            "providerManagedSearchEnabled" -> preferences.providerManagedSearchEnabled =
                value as? Boolean ?: return ConsoleWriteResult.READ_ONLY
            "autoSpeakReplies" -> preferences.autoSpeakReplies =
                value as? Boolean ?: return ConsoleWriteResult.READ_ONLY
            "asrLiveTranscript" -> preferences.asrLiveTranscript =
                value as? Boolean ?: return ConsoleWriteResult.READ_ONLY
            "defaultThinkingEnabled" -> preferences.defaultThinkingEnabled =
                value as? Boolean ?: return ConsoleWriteResult.READ_ONLY
            "visionEnabled" -> preferences.visionEnabled =
                value as? Boolean ?: return ConsoleWriteResult.READ_ONLY
            "replyStyle" -> {
                val stored = value as? String ?: return ConsoleWriteResult.READ_ONLY
                val style = ReplyStyle.values().firstOrNull { it.storageKey == stored }
                    ?: return ConsoleWriteResult.READ_ONLY
                preferences.replyStyle = style.storageKey
            }
            "settingsStyle" -> {
                val stored = value as? String ?: return ConsoleWriteResult.READ_ONLY
                val style = SettingsStyle.values().firstOrNull { it.name == stored }
                    ?: return ConsoleWriteResult.READ_ONLY
                preferences.settingsStyle = style
                // 关键：只写偏好不会让已经打开的设置页重绘 —— 界面读的是
                // WearAppearance.style 这个内存态（Compose State）。不同步它，
                // 控制台改完风格手表上毫无变化，必须退出重进才生效（0.0.0.143 实测）。
                // 注意：ConsoleBridge 跑在非主线程。直接写 Compose 的 MutableState 不会通知观察者，
                // 界面就不会重组（0.0.0.152 实测：POST 成功了、/api/state 也变了，但屏幕上毫无反应）。
                // 必须放进一个 mutable snapshot 里写，Compose 才会收到应用通知并重组。
                androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot {
                    com.example.myapplication.presentation.ui.settings.WearAppearance.style = style
                }
                // 光有状态写入还不够：设置页的宿主并不一定订阅这个 State（0.0.0.152 实测屏幕上毫无变化）。
                // 走项目里已有的广播：ChatApp 收集 revision，bump 一次整棵树就会重新组合。
                com.example.myapplication.agent.SettingsChangeBus.bump()
            }
            "memoryEnabled" -> preferences.memoryEnabled =
                value as? Boolean ?: return ConsoleWriteResult.READ_ONLY
            "autoCompressContext" -> preferences.autoCompressContext =
                value as? Boolean ?: return ConsoleWriteResult.READ_ONLY
            "sandboxLevel" -> {
                val storage = value as? String ?: return ConsoleWriteResult.READ_ONLY
                val level = SandboxLevel.values().firstOrNull { it.storageKey == storage }
                    ?: return ConsoleWriteResult.READ_ONLY
                preferences.sandboxLevel = level
            }
            "toolApprovalPolicy" -> {
                val storage = value as? String ?: return ConsoleWriteResult.READ_ONLY
                val policy = ToolApprovalPolicy.values().firstOrNull { it.storageKey == storage }
                    ?: return ConsoleWriteResult.READ_ONLY
                preferences.toolApprovalPolicy = policy
            }
            "historyCompressThreshold" -> preferences.historyCompressThreshold =
                (value as? Number)?.toFloat() ?: return ConsoleWriteResult.READ_ONLY
            "samplingTopP" -> preferences.samplingTopP =
                (value as? Number)?.toFloat() ?: return ConsoleWriteResult.READ_ONLY
            "reasoningEffort" -> {
                val stored = value as? String ?: return ConsoleWriteResult.READ_ONLY
                val effort = ReasoningEffort.values().firstOrNull { it.name.equals(stored.trim(), ignoreCase = true) }
                    ?: return ConsoleWriteResult.READ_ONLY
                preferences.reasoningEffort = effort.name
            }
            "showThoughtChain" -> preferences.showThoughtChain =
                value as? Boolean ?: return ConsoleWriteResult.READ_ONLY
            "idleSpinStopAfter" -> preferences.idleSpinStopAfter =
                value as? Int ?: return ConsoleWriteResult.READ_ONLY
            "ttsSpeechRate" -> preferences.ttsSpeechRate =
                (value as? Number)?.toFloat() ?: return ConsoleWriteResult.READ_ONLY
            "ttsVolume" -> preferences.ttsVolume =
                (value as? Number)?.toFloat() ?: return ConsoleWriteResult.READ_ONLY
            "ttsQueueMode" -> {
                val stored = value as? String ?: return ConsoleWriteResult.READ_ONLY
                val mode = TtsQueueMode.values().firstOrNull { it.name == stored }
                    ?: return ConsoleWriteResult.READ_ONLY
                preferences.ttsQueueMode = mode
            }
            "rotaryGain" -> preferences.rotaryScrollGain =
                (value as? Number)?.toFloat() ?: return ConsoleWriteResult.READ_ONLY
            "hapticAmplitude" -> {
                val stored = value as? String ?: return ConsoleWriteResult.READ_ONLY
                val amp = HapticAmplitude.values().firstOrNull { it.name == stored }
                    ?: return ConsoleWriteResult.READ_ONLY
                preferences.hapticAmplitude = amp
            }
            "hapticStrength" -> preferences.hapticStrength =
                (value as? Number)?.toFloat() ?: return ConsoleWriteResult.READ_ONLY
            "fontScale" -> {
                val scale = (value as? Number)?.toFloat() ?: return ConsoleWriteResult.READ_ONLY
                val clamped = scale.coerceIn(0.85f, 1.45f)
                appearancePrefs?.edit()?.putFloat(AppearanceStore.KEY_FONT_SCALE, clamped)?.apply()
                Snapshot.withMutableSnapshot {
                    WearAppearance.fontScale = clamped
                }
            }
            "accentPreset" -> {
                val name = (value as? String)?.trim()?.uppercase() ?: return ConsoleWriteResult.READ_ONLY
                when (name) {
                    "MONO" -> {
                        appearancePrefs?.edit()
                            ?.remove(AppearanceStore.KEY_ACCENT)
                            ?.putString(AppearanceStore.KEY_ACCENT_MODE, AppearanceStore.MODE_MONO)
                            ?.apply()
                        Snapshot.withMutableSnapshot {
                            WearAppearance.useMonetAccent = false
                            WearAppearance.accentOverride = null
                        }
                    }
                    "MONET" -> {
                        appearancePrefs?.edit()
                            ?.remove(AppearanceStore.KEY_ACCENT)
                            ?.putString(AppearanceStore.KEY_ACCENT_MODE, AppearanceStore.MODE_MONET)
                            ?.apply()
                        Snapshot.withMutableSnapshot {
                            WearAppearance.accentOverride = null
                            WearAppearance.useMonetAccent = true
                        }
                    }
                    else -> {
                        val preset = AccentPreset.values().firstOrNull { it.name == name }
                            ?: return ConsoleWriteResult.READ_ONLY
                        appearancePrefs?.edit()
                            ?.putInt(AppearanceStore.KEY_ACCENT, preset.color.toArgb())
                            ?.putString(AppearanceStore.KEY_ACCENT_MODE, AppearanceStore.MODE_PRESET)
                            ?.apply()
                        Snapshot.withMutableSnapshot {
                            WearAppearance.useMonetAccent = false
                            WearAppearance.accentOverride = preset.color
                        }
                    }
                }
            }
            "modelConfigsJson" -> preferences.modelConfigsJson =
                coerceJsonString(value) ?: return ConsoleWriteResult.READ_ONLY
            "contextWindowTokens" -> preferences.contextWindowTokens =
                value as? Int ?: return ConsoleWriteResult.READ_ONLY
            "keepLastTurns" -> preferences.keepLastTurns =
                value as? Int ?: return ConsoleWriteResult.READ_ONLY
            "compactStrategy" -> {
                val strategy = (value as? String)?.trim()?.lowercase() ?: return ConsoleWriteResult.READ_ONLY
                if (strategy != "summary" && strategy != "trim") return ConsoleWriteResult.READ_ONLY
                preferences.compactStrategy = strategy
            }
            "summaryModel" -> preferences.summaryModel =
                value as? String ?: return ConsoleWriteResult.READ_ONLY
            "maxAgentSteps" -> preferences.maxAgentSteps =
                value as? Int ?: return ConsoleWriteResult.READ_ONLY
            "toolRulesJson" -> preferences.toolRulesJson =
                coerceJsonString(value) ?: return ConsoleWriteResult.READ_ONLY
            "mcpHeadersJson" -> preferences.mcpHeadersJson =
                coerceJsonString(value) ?: return ConsoleWriteResult.READ_ONLY
            "mcpDisabledToolsJson" -> preferences.mcpDisabledToolsJson =
                coerceJsonString(value) ?: return ConsoleWriteResult.READ_ONLY
            "customHeaders" -> preferences.customHeadersJson =
                coerceJsonString(value) ?: return ConsoleWriteResult.READ_ONLY
            "proxyUrl" -> preferences.proxyUrl =
                value as? String ?: return ConsoleWriteResult.READ_ONLY
            "promptPresetsJson" -> preferences.promptPresetsJson =
                coerceJsonString(value) ?: return ConsoleWriteResult.READ_ONLY
            "activePromptPresetId" -> preferences.activePromptPresetId =
                value as? String ?: return ConsoleWriteResult.READ_ONLY
            "subagentMaxDepth" -> preferences.subagentMaxDepth =
                value as? Int ?: return ConsoleWriteResult.READ_ONLY
            "subagentIdleSpinLimit" -> preferences.subagentIdleSpinLimit =
                value as? Int ?: return ConsoleWriteResult.READ_ONLY
            "imageDetail" -> {
                val detail = (value as? String)?.trim()?.lowercase() ?: return ConsoleWriteResult.READ_ONLY
                if (detail !in listOf("auto", "low", "high")) return ConsoleWriteResult.READ_ONLY
                preferences.imageDetail = detail
            }
            "parallelToolCalls" -> preferences.parallelToolCalls =
                value as? Boolean ?: return ConsoleWriteResult.READ_ONLY
            "autoExpandThought" -> preferences.autoExpandThought =
                value as? Boolean ?: return ConsoleWriteResult.READ_ONLY
            "foldThought" -> preferences.foldThought =
                value as? Boolean ?: return ConsoleWriteResult.READ_ONLY
            "followReply" -> preferences.followReply =
                value as? Boolean ?: return ConsoleWriteResult.READ_ONLY
            "bottomBarAutoHideMs" -> preferences.bottomBarAutoHideMs =
                (value as? Number)?.toLong() ?: return ConsoleWriteResult.READ_ONLY
            "clockFormat" -> {
                val raw = value as? String ?: return ConsoleWriteResult.READ_ONLY
                val fmt = ClockFormat.entries.firstOrNull { it.name == raw }
                    ?: return ConsoleWriteResult.READ_ONLY
                preferences.clockFormat = fmt
            }
            "sessionRetentionDays" -> preferences.sessionRetentionDays =
                (value as? Number)?.toInt() ?: return ConsoleWriteResult.READ_ONLY
            "ttsInterruptMode" -> {
                val raw = value as? String ?: return ConsoleWriteResult.READ_ONLY
                val mode = TtsInterruptMode.entries.firstOrNull { it.name == raw }
                    ?: return ConsoleWriteResult.READ_ONLY
                preferences.ttsInterruptMode = mode
            }
            "streamEmitIntervalMs" -> preferences.streamEmitIntervalMs =
                (value as? Number)?.toInt() ?: return ConsoleWriteResult.READ_ONLY
            "streamEmitChars" -> preferences.streamEmitChars =
                (value as? Number)?.toInt() ?: return ConsoleWriteResult.READ_ONLY
            "mcpMaxToolPages" -> preferences.mcpMaxToolPages =
                (value as? Number)?.toInt() ?: return ConsoleWriteResult.READ_ONLY
            "toolResultMaxChars" -> preferences.toolResultMaxChars =
                (value as? Number)?.toInt() ?: return ConsoleWriteResult.READ_ONLY
            "shellCommandTimeoutMs" -> preferences.shellCommandTimeoutMs =
                (value as? Number)?.toLong() ?: return ConsoleWriteResult.READ_ONLY
            "approvalAllowThreshold" -> preferences.approvalAllowThreshold =
                (value as? Number)?.toFloat() ?: return ConsoleWriteResult.READ_ONLY
            "netDiagTimeoutMs" -> preferences.netDiagTimeoutMs =
                (value as? Number)?.toInt() ?: return ConsoleWriteResult.READ_ONLY
            "longPressAction" -> preferences.longPressAction =
                GestureAction.entries.firstOrNull { it.storageKey == value } ?: return ConsoleWriteResult.READ_ONLY
            "doubleTapAction" -> preferences.doubleTapAction =
                GestureAction.entries.firstOrNull { it.storageKey == value } ?: return ConsoleWriteResult.READ_ONLY
            "sideKeyShortAction" -> preferences.sideKeyShortAction =
                GestureAction.entries.firstOrNull { it.storageKey == value } ?: return ConsoleWriteResult.READ_ONLY
            "sideKeyLongAction" -> preferences.sideKeyLongAction =
                GestureAction.entries.firstOrNull { it.storageKey == value } ?: return ConsoleWriteResult.READ_ONLY
            else -> return ConsoleWriteResult.READ_ONLY
        }
        // 写入成功后通知界面重读：否则运行中的界面要等重启才看到新值
        SettingsChangeBus.bump()
        return ConsoleWriteResult.OK
    }

    private fun readFontScale(): Float =
        appearancePrefs?.takeIf { it.contains(AppearanceStore.KEY_FONT_SCALE) }
            ?.getFloat(AppearanceStore.KEY_FONT_SCALE, WearAppearance.fontScale)
            ?: WearAppearance.fontScale

    private fun readAccentPreset(): String {
        if (appearancePrefs != null) {
            if (appearancePrefs.getString(AppearanceStore.KEY_ACCENT_MODE, null) == AppearanceStore.MODE_MONET) {
                return "MONET"
            }
            if (appearancePrefs.contains(AppearanceStore.KEY_ACCENT)) {
                val argb = appearancePrefs.getInt(AppearanceStore.KEY_ACCENT, Int.MIN_VALUE)
                return if (argb == Int.MIN_VALUE) "MONO" else AccentPreset.of(Color(argb)).name
            }
        }
        return when {
            WearAppearance.useMonetAccent -> "MONET"
            else -> WearAppearance.accentOverride?.let { AccentPreset.of(it).name } ?: "MONO"
        }
    }

    private fun coerceJsonString(value: Any): String? = when (value) {
        is String -> value
        is Map<*, *>, is List<*> -> ConsoleJson.write(value)
        else -> null
    }

    /** 网页端的档案清单：基础字段与 app.js 一致，v2 字段仅在非默认时透出以保持旧契约兼容。 */
    private fun webProviderProfiles(preferences: AgentPreferences): List<Map<String, Any?>> =
        preferences.providerProfiles().profiles.map { profile ->
            linkedMapOf<String, Any?>(
                "name" to profile.name,
                "baseUrl" to profile.baseUrl,
                "model" to profile.modelName,
            ).apply {
                if (profile.apiProtocol != ProviderProfile.DEFAULT_API_PROTOCOL) {
                    put("apiProtocol", profile.apiProtocol)
                }
                if (profile.apiKeys.isNotEmpty()) {
                    put("apiKeys", profile.apiKeys)
                }
                if (profile.customHeadersJson.isNotBlank() &&
                    profile.customHeadersJson != ProviderProfile.DEFAULT_CUSTOM_HEADERS_JSON
                ) {
                    put("customHeadersJson", profile.customHeadersJson)
                }
                if (profile.proxyUrl.isNotEmpty()) {
                    put("proxyUrl", profile.proxyUrl)
                }
            }
        }

    /**
     * 网页提交的是整个档案数组，落点仍是 [AgentPreferences.saveProviderProfiles] 这一个键。
     *
     * 按名称复用既有 id 与 apiKey：网页看不到凭据，整块替换不能把它们抹掉；新条目沿用当前单值
     * apiKey，与「以当前配置新建档案」同义。超过 [ProviderProfileBook.MaxProfiles] 套的尾巴由账本截断。
     */
    private fun saveWebProviderProfiles(preferences: AgentPreferences, value: Any): Boolean {
        val entries = value as? List<*> ?: return false
        val existing = preferences.providerProfiles()
        // 纯逻辑在 ConsoleProviderProfiles：它会检测"这一行有没有真的进账本"，
        // 满 5 套 / 同名导致 id 冲突时返回 null（旧实现只改了返回码，等于没修）
        val book = rebuildProviderBookFromWebRows(
            entries = entries,
            existing = existing,
            newId = { providerProfileId() },
            fallbackApiKey = preferences.apiKey
        ) ?: return false
        val activeId = existing.activeProfileId?.takeIf { id -> book.profiles.any { it.id == id } }
            ?: book.profiles.firstOrNull()?.id
        val nextBook = if (activeId == null) book else book.select(activeId)
        preferences.saveProviderProfiles(nextBook)
        nextBook.active()?.let { active ->
            if (active.baseUrl.isNotBlank()) preferences.baseUrl = active.baseUrl
            if (active.modelName.isNotBlank()) {
                preferences.modelName = active.modelName
                val mappedProto = ModelConfigCodec.parseProtocol(active.apiProtocol)
                val cfgBook = ModelConfigCodec.decode(preferences.modelConfigsJson)
                val existingCfg = cfgBook.findById(active.modelName)
                val nextCfg = (existingCfg ?: com.example.myapplication.agent.ModelConfig(id = active.modelName))
                    .copy(id = active.modelName, protocol = mappedProto)
                preferences.modelConfigsJson = ModelConfigCodec.encode(cfgBook.upsert(nextCfg))
            }
            if (active.apiKeys.isNotEmpty() && preferences.apiKey !in active.apiKeys) {
                preferences.apiKey = active.apiKeys.first()
            }
            preferences.customHeadersJson = active.customHeadersJson
            preferences.proxyUrl = active.proxyUrl
        }
        return true
    }
}

/** 长期记忆 CRUD 端口适配：将 HTTP 层的 /api/memory 读写接到 [AgentMemory]。 */
internal class AgentMemoryConsolePort(
    private val memory: AgentMemory,
    private val preferences: AgentPreferences,
) : ConsoleMemoryPort {
    override fun list(): List<MemoryEntry> = memory.listEntries()

    override fun add(content: String): MemoryEntry? = memory.addEntry(
        rawText = content,
        maxFacts = AgentPreferences.MAX_MEMORY_FACTS,
        maxLength = preferences.memoryMaxFactLength,
    )

    override fun update(id: String, content: String): Boolean = memory.updateEntry(id, content)

    override fun delete(id: String): Boolean = memory.deleteEntry(id)
}

/** 把控制台接线到 App 现有的业务实现：偏好、特权层、ASR 网关、模型发现、assets。 */
internal object ConsoleBridge {

    @Volatile
    var onCompactNow: (suspend () -> Boolean)? = null

    fun buildApi(context: Context, serverPort: () -> Int): ConsoleApi {
        val appContext = context.applicationContext ?: context
        val preferences = AgentPreferences(appContext)
        val appearancePrefs = appContext.getSharedPreferences(AppearanceStore.FileName, Context.MODE_PRIVATE)
        val privilege = PrivilegeManager(appContext)
        val tokens = ConsoleTokenStore(appContext)
        val startedAtMs = SystemClock.elapsedRealtime()
        return ConsoleApi(
            settings = AgentPreferencesSettingsPort(preferences, appearancePrefs),
            capabilities = { capabilitiesOf(appContext, privilege, preferences) },
            actions = { name -> runAction(appContext, preferences, privilege, name) },
            assets = { name -> readAsset(appContext, name) },
            // 鉴权只读：getOrCreate 会在"存量令牌不是 4 位数字"时落盘新码，
            // 挂在鉴权上等于任何未带对访问码的请求都能把已发放的码换掉（主人手里的码当场作废）。
            // 迁移只由主人主动读码的设置页触发（SettingsStore.consoleFacts）。
            token = { tokens.current() },
            serverPort = serverPort,
            uptime = { SystemClock.elapsedRealtime() - startedAtMs },
            throttle = ConsoleAuthThrottle(
                maxFailures = preferences.consoleMaxFailures,
                lockDurationMs = preferences.consoleLockoutMinutes * 60_000L
            ),
            memory = AgentMemoryConsolePort(AgentMemory(appContext), preferences),
        )
    }

    private fun capabilitiesOf(
        context: Context,
        privilege: PrivilegeManager,
        preferences: AgentPreferences,
    ): Map<String, Any?> {
        val status = runCatching { runBlocking { privilege.refresh() } }.getOrNull() ?: privilege.status.value
        return mapOf(
            "root" to status.rootAvailable,
            "shizukuInstalled" to status.shizukuInstalled,
            "shizukuReady" to status.shizukuReady,
            "activeBackend" to status.activeBackend.name,
            "internet" to hasInternet(context),
            "deviceName" to (Build.MODEL ?: ""),
            "cachedRemoteModels" to preferences.cachedRemoteModels,
        )
    }

    private fun hasInternet(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val network = manager?.activeNetwork
        val caps = network?.let { manager.getNetworkCapabilities(it) }
        caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }.getOrDefault(false)

    private fun runAction(
        context: Context,
        preferences: AgentPreferences,
        privilege: PrivilegeManager,
        name: String,
    ): String = when (name) {
        "probe-privilege" -> probePrivilege(privilege)
        "test-asr" -> testAsr(context, preferences)
        "clear-memory" -> clearMemory(context, preferences)
        "refresh-models" -> refreshModels(preferences)
        "export-settings" -> exportSettings(context, preferences)
        // 网页端供应商档案那张卡的「测试连接」按钮打的就是这条：
        // 0.0.0.92 之前它不在 ACTION_NAMES 里，于是恒返回 404，点一次红一次。
        "connection-test" -> connectionTest(preferences)
        "compact-now" -> compactNow(preferences)
        "reset-settings" -> resetSettings(context, preferences)
        "net-diag" -> netDiag(context, preferences)
        else -> ""
    }

    private fun netDiag(context: Context, preferences: AgentPreferences): String = runBlocking {
        val results = NetworkDiagnostics(
            context = context,
            baseUrl = { preferences.baseUrl },
            timeouts = DiagnosticTimeouts.of(preferences.netDiagTimeoutMs),
        ).run()
        val (issues, detail) = DiagnosticSummaryFormatter.summarize(results)
        NetworkDiagnosisStore(context).save(issues, System.currentTimeMillis())
        "网络自检完成：${results.size} 项中 $issues 项异常（$detail）"
    }

    /**
     * 连接体检：拿**当前** Base URL 与 API Key 打一次 `/models`，只报结论、不改缓存。
     *
     * 与 [refreshModels] 的区别就是"不写缓存" —— 用户只是想确认这套配置通不通，
     * 不该顺手把他缓存的模型清单换掉。
     */
    private fun connectionTest(preferences: AgentPreferences): String = runBlocking {
        val baseUrl = preferences.baseUrl
        val (costMs, models) = AgentDispatcher.fetchRemoteModels(
            baseUrl = baseUrl,
            apiKey = preferences.apiKey,
            wifiOnly = preferences.wifiOnlyRequests,
            proxyUrl = com.example.myapplication.agent.activeProxyUrl(preferences),
            customHeadersJson = preferences.customHeadersJson,
        )
        if (costMs < 0) {
            "连接失败：网络不可达，或服务端拒绝了鉴权（请检查 Base URL 与 API Key）"
        } else {
            "连接成功（" + costMs + "ms）：" + baseUrl +
                if (models.isEmpty()) "，但服务端未返回模型列表" else "，可用模型 " + models.size + " 个"
        }
    }

    private fun probePrivilege(privilege: PrivilegeManager): String = runBlocking {
        val status = runCatching { privilege.refresh() }.getOrNull() ?: privilege.status.value
        val output = runCatching { privilege.probe() }.getOrNull()?.trim().orEmpty()
        val backend = status.activeBackend.name
        if (output.isEmpty()) backend + ": 未取得 id 输出（root=" + status.rootAvailable + "）"
        else backend + ": " + output.lineSequence().first()
    }

    private fun testAsr(context: Context, preferences: AgentPreferences): String = runBlocking {
        val gateway = VoiceAsrGateway(capture = AudioRecordWavCapture(context))
        val recognized = runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false)
        when (val result = gateway.transcribe(preferences.asrSettings(), recognized)) {
            is AsrResult.Success -> "识别成功：" + result.text
            is AsrResult.Failure -> "识别失败：" + result.reason
        }
    }

    /** 仅清空长期记忆（结构化条目 + 长笔记），绝不重置用户偏好设置。 */
    internal fun clearMemory(context: Context, @Suppress("UNUSED_PARAMETER") preferences: AgentPreferences): String {
        AgentMemory(context).clearLongTermMemory()
        SettingsChangeBus.bump()
        return "已清空长期记忆（全部设置已保留）"
    }

    internal fun refreshModels(
        preferences: AgentPreferences,
        fetcher: suspend (baseUrl: String, apiKey: String) -> Pair<Long, List<String>> = { url, key ->
            AgentDispatcher.fetchRemoteModels(
                baseUrl = url,
                apiKey = key,
                wifiOnly = preferences.wifiOnlyRequests,
                proxyUrl = com.example.myapplication.agent.activeProxyUrl(preferences),
                customHeadersJson = preferences.customHeadersJson,
            )
        },
    ): String = runBlocking {
        val (costMs, models) = fetcher(preferences.baseUrl, preferences.apiKey)
        when {
            costMs < 0 -> "刷新失败：网络不可达或鉴权失败"
            models.isEmpty() -> "连接成功（" + costMs + "ms），但服务端未返回模型列表"
            else -> {
                preferences.cachedRemoteModels = models.joinToString(",")
                preferences.modelCatalogFromRemote = true
                SettingsChangeBus.bump()
                "已刷新 " + models.size + " 个模型（" + costMs + "ms）：" + models.joinToString(", ")
            }
        }
    }

    internal fun compactNow(preferences: AgentPreferences): String {
        val hook = onCompactNow
        if (hook != null) {
            val compacted = runCatching { runBlocking { hook() } }.getOrNull() ?: false
            return if (compacted) {
                "已压缩当前会话上下文（策略：" + preferences.compactStrategy + "，保留最近 " + preferences.keepLastTurns + " 轮）"
            } else {
                "当前会话历史较短，无需压缩"
            }
        }
        return "已确认上下文压缩配置（策略：" + preferences.compactStrategy + "，保留最近 " + preferences.keepLastTurns + " 轮）"
    }

    internal fun resetSettings(context: Context, preferences: AgentPreferences): String {
        preferences.resetAll()
        context.getSharedPreferences(AppearanceStore.FileName, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .apply()
        Snapshot.withMutableSnapshot {
            WearAppearance.reset()
        }
        SettingsChangeBus.bump()
        return "已恢复默认设置（长期记忆与控制台访问码已保留）"
    }

    internal fun exportSettings(context: Context, preferences: AgentPreferences): String {
        val appearancePrefs = context.getSharedPreferences(AppearanceStore.FileName, Context.MODE_PRIVATE)
        val snapshot = LinkedHashMap(AgentPreferencesSettingsPort(preferences, appearancePrefs).snapshot())
        // 只处理导出副本。编辑端仍需完整的供应商档案来保存修改。
        ConsoleSecrets.KEYS.forEach { snapshot.remove(it) }
        snapshot.remove("mcpHeadersJson")
        snapshot.remove("customHeaders")
        snapshot.remove("proxyUrl")
        for (key in listOf("baseUrl", "mcpEndpoint")) snapshot[key] = exportEndpoint(snapshot[key])
        snapshot["providerProfiles"] = (snapshot["providerProfiles"] as? List<*>).orEmpty().mapNotNull { raw ->
            val profile = raw as? Map<*, *> ?: return@mapNotNull null
            buildMap<String, String> {
                for (key in listOf("name", "model", "apiProtocol")) {
                    (profile[key] as? String)?.let { put(key, it) }
                }
                put("baseUrl", exportEndpoint(profile["baseUrl"]))
            }
        }
        return ConsoleJson.write(snapshot)
    }

    /** 地址可能夹带账号、查询令牌或片段。无法可靠拆分时不输出原文。 */
    private fun exportEndpoint(raw: Any?): String {
        val uri = runCatching { java.net.URI((raw as? String).orEmpty().trim()) }.getOrNull() ?: return ""
        val scheme = uri.scheme?.lowercase() ?: return ""
        if (scheme != "http" && scheme != "https") return ""
        val host = uri.host ?: return ""
        val port = if (uri.port >= 0) ":${uri.port}" else ""
        return "$scheme://$host$port${uri.rawPath.orEmpty()}"
    }

    private fun readAsset(context: Context, name: String): ByteArray? = runCatching {
        context.assets.open("console/" + name).use { it.readBytes() }
    }.getOrNull()
}

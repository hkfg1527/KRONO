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
import com.example.myapplication.agent.AgentRole
import com.example.myapplication.agent.AgentToolRegistry
import com.example.myapplication.agent.ApiProtocol
import com.example.myapplication.agent.AuditLogStore
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.GestureAction
import com.example.myapplication.agent.ModelConfigCodec
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ToolInvocationOutcome
import com.example.myapplication.agent.broker.BrokerProfile
import com.example.myapplication.agent.broker.OWNER_REVIEW_PREFIX
import com.example.myapplication.agent.broker.ProfileModelTransport
import com.example.myapplication.agent.broker.ReviewRoute
import com.example.myapplication.agent.runtime.AgentRunIdentity
import com.example.myapplication.agent.runtime.AgentRuntimeSnapshot
import com.example.myapplication.agent.runtime.RuntimeAccessRevoked
import com.example.myapplication.agent.runtime.RuntimeController
import com.example.myapplication.agent.runtime.RuntimeNotSent
import com.example.myapplication.agent.runtime.RuntimeQueueBusy
import com.example.myapplication.agent.runtime.TaskRuntimeState
import com.example.myapplication.agent.runtime.TaskCheckpoint
import com.example.myapplication.agent.runtime.TaskCheckpointStatus
import com.example.myapplication.agent.runtime.ToolOutcomeAssessment
import com.example.myapplication.agent.runtime.ToolOutcomeStage
import com.example.myapplication.agent.runtime.ToolOutcomeVerifier
import com.example.myapplication.agent.runtime.UnresolvedInvocationManifestStore
import com.example.myapplication.agent.runtime.HarnessEventKind
import com.example.myapplication.agent.runtime.HarnessEventStore
import com.example.myapplication.agent.runtime.HarnessToolOutcome
import com.example.myapplication.agent.runtime.PersistentHarnessEventStore
import com.example.myapplication.agent.runtime.StoredHarnessEvent
import com.example.myapplication.agent.runtime.ipc.DetachedModelReviewRequest
import com.example.myapplication.agent.runtime.ipc.RuntimeLinkPhase
import com.example.myapplication.agent.runtime.ipc.buildDetachedModelReviewOptIn
import com.example.myapplication.agent.runtime.ipc.isValidDetachedModelReviewRequest
import com.example.myapplication.agent.RuntimeDependencies
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.contract.ConversationBlock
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
import com.example.myapplication.agent.toolbox.AndroidReminderNotifier
import com.example.myapplication.agent.toolbox.PocketLists
import com.example.myapplication.agent.toolbox.ReminderReceiver
import com.example.myapplication.agent.toolbox.ReminderRepeat
import com.example.myapplication.agent.toolbox.ReminderStatus
import com.example.myapplication.agent.toolbox.ReminderStore
import com.example.myapplication.agent.toolbox.ScriptArgSpec
import com.example.myapplication.agent.toolbox.ScriptArgType
import com.example.myapplication.agent.toolbox.WorkspaceScriptRegistry
import com.example.myapplication.presentation.ui.settings.AccentPreset
import com.example.myapplication.presentation.ui.settings.AppearanceStore
import com.example.myapplication.presentation.ui.settings.ClockFormat
import com.example.myapplication.presentation.ui.settings.HapticAmplitude
import com.example.myapplication.presentation.ui.settings.OwnerProfile
import com.example.myapplication.presentation.ui.settings.TtsInterruptMode
import com.example.myapplication.presentation.ui.settings.WearAppearance
import com.example.myapplication.presentation.ui.settings.pinnedOwnerReviewChoices
import com.example.myapplication.voice.AsrResult
import com.example.myapplication.voice.AudioRecordWavCapture
import com.example.myapplication.voice.VoiceAsrGateway
import java.io.File
import java.net.URI
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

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
        "toolPowerModeEnabled" to preferences.toolPowerModeEnabled,
        "toolWeatherEnabled" to preferences.toolWeatherEnabled,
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
        "modelCallBudget" to preferences.modelCallBudget,
        "modelRepeatLimit" to preferences.modelRepeatLimit,
        "modelRunTimeoutSeconds" to preferences.modelRunTimeoutSeconds,
        "maxConcurrentTasks" to preferences.maxConcurrentTasks,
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
            "toolPowerModeEnabled" -> preferences.toolPowerModeEnabled = value as? Boolean ?: return ConsoleWriteResult.READ_ONLY
            "toolWeatherEnabled" -> preferences.toolWeatherEnabled = value as? Boolean ?: return ConsoleWriteResult.READ_ONLY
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
            "modelCallBudget" -> preferences.modelCallBudget =
                value as? Int ?: return ConsoleWriteResult.READ_ONLY
            "modelRepeatLimit" -> preferences.modelRepeatLimit =
                value as? Int ?: return ConsoleWriteResult.READ_ONLY
            "modelRunTimeoutSeconds" -> preferences.modelRunTimeoutSeconds =
                value as? Int ?: return ConsoleWriteResult.READ_ONLY
            "maxConcurrentTasks" -> preferences.maxConcurrentTasks =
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

    override fun update(id: String, content: String): Boolean =
        memory.updateEntry(id, content, maxLength = preferences.memoryMaxFactLength)

    override fun delete(id: String): Boolean = memory.deleteEntry(id)
}

/** 提醒管理端口适配：将 /api/reminders* 读写委托给 [ReminderReceiver.createReminderStore]。 */
internal class ReminderStoreConsolePort(
    private val appContext: Context,
) : ConsoleReminderPort {

    override fun list(includeHistory: Boolean): Map<String, Any?> {
        val store = ReminderReceiver.createReminderStore(appContext)
        val raw = runCatching { store.list(includeHistory = includeHistory) }.getOrElse {
            return linkedMapOf("ok" to false, "status" to "error", "error" to "storage_unavailable")
        }
        val status = raw.optString("status", "")
        if (status != "success") return reminderErrorMap(raw)
        val readiness = AndroidReminderNotifier.readiness(appContext)
        val reconciliationCount = runCatching { store.reconciliationReceipts().size }.getOrNull()
        val items = jsonArrayToList(raw.optJSONArray("items")).mapNotNull { entry ->
            (entry as? Map<*, *>)?.let(::normalizeReminderItem)
        }
        return linkedMapOf<String, Any?>(
            "ok" to true,
            "status" to status,
            "count" to raw.optInt("count", items.size),
            "items" to items,
            "readiness" to linkedMapOf<String, Any?>(
                "postNotificationsGranted" to readiness.postNotificationsGranted,
                "appNotificationsEnabled" to readiness.appNotificationsEnabled,
                "channelExists" to readiness.channelExists,
                "channelImportance" to readiness.channelImportance,
                "notificationsReady" to readiness.notificationsReady,
                "exactAlarmAllowed" to readiness.exactAlarmAllowed,
            ),
            "reconciliationCount" to reconciliationCount,
            "reconciliation_count" to reconciliationCount,
            "reconciliationAvailable" to (reconciliationCount != null),
        )
    }

    override fun add(title: String, dueAtMs: Long, zoneId: String, dedupeKey: String?): Map<String, Any?> =
        add(title, dueAtMs, zoneId, dedupeKey, ReminderRepeat.ONCE.wire)

    override fun add(
        title: String,
        dueAtMs: Long,
        zoneId: String,
        dedupeKey: String?,
        repeat: String,
    ): Map<String, Any?> {
        val store = ReminderReceiver.createReminderStore(appContext)
        val raw = runCatching {
            store.add(
                title = title,
                dueAtMs = dueAtMs,
                zoneId = zoneId,
                dedupeKey = dedupeKey,
                repeat = repeat,
            )
        }.getOrElse {
            return linkedMapOf("ok" to false, "status" to "error", "error" to "storage_unavailable")
        }
        return reminderResultMap(raw, setOf(ReminderStatus.SCHEDULED.wire))
    }

    override fun pause(id: String): Map<String, Any?> {
        val store = ReminderReceiver.createReminderStore(appContext)
        val raw = runCatching { store.pause(id = id) }.getOrElse {
            return linkedMapOf("ok" to false, "status" to "error", "error" to "storage_unavailable")
        }
        return reminderResultMap(raw, setOf(ReminderStore.MODE_PAUSED))
    }

    override fun resume(id: String): Map<String, Any?> {
        val store = ReminderReceiver.createReminderStore(appContext)
        val raw = runCatching { store.resume(id = id) }.getOrElse {
            return linkedMapOf("ok" to false, "status" to "error", "error" to "storage_unavailable")
        }
        return reminderResultMap(raw, setOf(ReminderStatus.SCHEDULED.wire))
    }

    override fun cancel(id: String): Map<String, Any?> {
        val store = ReminderReceiver.createReminderStore(appContext)
        val raw = runCatching { store.cancel(id = id) }.getOrElse {
            return linkedMapOf("ok" to false, "status" to "error", "error" to "storage_unavailable")
        }
        return reminderResultMap(raw, setOf(ReminderStatus.CANCELLED.wire))
    }

    override fun snooze(id: String, delayMs: Long): Map<String, Any?> {
        val store = ReminderReceiver.createReminderStore(appContext)
        val raw = runCatching { store.snooze(id = id, delayMs = delayMs) }.getOrElse {
            return linkedMapOf("ok" to false, "status" to "error", "error" to "storage_unavailable")
        }
        return reminderResultMap(raw, setOf(ReminderStatus.SCHEDULED.wire))
    }

    private fun reminderResultMap(raw: JSONObject, successStatuses: Set<String>): Map<String, Any?> {
        val status = raw.optString("status", "")
        if (status == "error" || status !in successStatuses) {
            return reminderErrorMap(raw)
        }
        val item = normalizeReminderItem(jsonObjectToMap(raw))
        return LinkedHashMap<String, Any?>(item).apply {
            put("ok", true)
            put("item", item)
        }
    }

    private fun reminderErrorMap(raw: JSONObject): Map<String, Any?> {
        val errorCode = raw.optString("error_type", "")
            .ifBlank { raw.optString("error", "") }
            .ifBlank { "reminder_rejected" }
        return linkedMapOf<String, Any?>(
            "ok" to false,
            "status" to "error",
            "error" to errorCode,
        ).apply {
            if (raw.has("reconciliation_persisted") && !raw.isNull("reconciliation_persisted")) {
                put("reconciliation_persisted", raw.optBoolean("reconciliation_persisted"))
            }
        }
    }

    private fun normalizeReminderItem(source: Map<*, *>): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        for ((k, v) in source) {
            val key = k?.toString() ?: continue
            if (key in DROPPED_KEYS) continue
            out[key] = v
        }
        if (!out.containsKey("zone_id") && out.containsKey("zone")) {
            out["zone_id"] = out["zone"]
        }
        return out
    }

    private fun jsonObjectToMap(obj: JSONObject?): Map<String, Any?> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, Any?>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            out[key] = jsonValueToAny(obj.opt(key))
        }
        return out
    }

    private fun jsonArrayToList(arr: JSONArray?): List<Any?> {
        if (arr == null) return emptyList()
        val out = ArrayList<Any?>(arr.length())
        for (i in 0 until arr.length()) {
            out += jsonValueToAny(arr.opt(i))
        }
        return out
    }

    private fun jsonValueToAny(value: Any?): Any? = when (value) {
        null, JSONObject.NULL -> null
        is JSONObject -> jsonObjectToMap(value)
        is JSONArray -> jsonArrayToList(value)
        is Boolean, is Int, is Long, is Short, is Byte, is Float, is Double, is String -> value
        else -> value.toString()
    }

    companion object {
        private val DROPPED_KEYS = setOf(
            "dedupe_key", "dedupeKey", "reconciliation_key", "operationKey", "operation_key",
        )
    }
}

/** 多模型交叉评审端口适配：复用 Owner eligibility、路由钉扎与 detached 校验，绝不输出密钥。 */
internal class OwnerReviewConsolePort(
    private val runtime: RuntimeDependencies,
) : ConsoleModelReviewPort {

    override fun status(): Map<String, Any?> {
        val preferences = runtime.preferences
        val state = runtime.nativeRuntimeOwner()?.state?.value
            ?: runtime.detachedWorkerClientOrNull()?.let { client ->
                if (!client.acceptsCalls) {
                    runBlocking {
                        client.refreshSnapshotOnly()
                        val phase = withTimeoutOrNull(900L) {
                            client.linkPhase.first {
                                it == RuntimeLinkPhase.READY || it == RuntimeLinkPhase.REVOKED
                            }
                        }
                        if (phase != RuntimeLinkPhase.READY || !client.acceptsCalls) null
                        else client.state.value
                    }
                } else {
                    client.state.value
                }
            }
            ?: return linkedMapOf<String, Any?>(
                "ok" to true,
                "available" to false,
                "sessionId" to null,
                "sessionTitle" to "",
                "profiles" to emptyList<Map<String, Any?>>(),
                "activeProfileId" to null,
                "callBudget" to preferences.modelCallBudget,
                "requestRetries" to preferences.requestRetries,
                "reports" to emptyList<Map<String, Any?>>(),
            )
        val session = state.activeSession
        val book = preferences.providerProfiles()
        val active = book.active()
        val choices = pinnedOwnerReviewChoices(
            session = session.id,
            title = session.title,
            profiles = book.profiles.mapNotNull(::eligibleProfile),
            activeProfileId = active?.id,
            activeRoute = active?.let { currentReviewRoute(preferences, it) },
            callBudget = preferences.modelCallBudget,
            retries = preferences.requestRetries,
        )
        val reports = session.conversationBlocks
            .filterIsInstance<ConversationBlock.Text>()
            .lastOrNull { it.id.startsWith(OWNER_REVIEW_PREFIX) }
            ?.let { listOf(linkedMapOf<String, Any?>("supplier" to "", "text" to it.content)) }
            .orEmpty()
        return linkedMapOf<String, Any?>(
            "ok" to true,
            "available" to true,
            "sessionId" to choices.session,
            "sessionTitle" to choices.title,
            "profiles" to choices.available.map { profile ->
                linkedMapOf<String, Any?>(
                    "id" to profile.id,
                    "name" to profile.label,
                    "host" to profile.host,
                    "model" to profile.model,
                )
            },
            "activeProfileId" to choices.main?.id,
            "callBudget" to choices.callBudget,
            "requestRetries" to choices.retries,
            "reports" to reports,
        )
    }

    override fun start(
        sessionId: String,
        prompt: String,
        firstProfileId: String,
        secondProfileId: String,
        synthesizerProfileId: String?,
        rounds: Int,
        maxCalls: Int,
        retries: Int,
        chinese: Boolean,
    ): Map<String, Any?> {
        val request = DetachedModelReviewRequest(
            sessionId = sessionId,
            prompt = prompt,
            firstProfileId = firstProfileId,
            secondProfileId = secondProfileId,
            synthesizerProfileId = synthesizerProfileId,
            rounds = rounds,
            maxCalls = maxCalls,
            retries = retries,
            chinese = chinese,
        )
        if (!isValidDetachedModelReviewRequest(request)) {
            return linkedMapOf("ok" to false, "error" to "invalid_request")
        }
        val preferences = runtime.preferences
        val book = preferences.providerProfiles()
        val active = book.active()
        val activeRoute = active?.let { currentReviewRoute(preferences, it) }
        val optIn = buildDetachedModelReviewOptIn(
            book = book,
            activeRoute = activeRoute,
            callBudget = preferences.modelCallBudget,
            requestRetries = preferences.requestRetries,
            request = request,
        ) ?: return linkedMapOf("ok" to false, "error" to "refused")

        val owner = runtime.nativeRuntimeOwner()
        if (owner != null) {
            if (owner.state.value.sessions.none { it.id == sessionId }) {
                return linkedMapOf("ok" to false, "error" to "session_not_found")
            }
            val accepted = runCatching { owner.startTaskWithModels(sessionId, prompt, optIn) }.getOrNull()
                ?: return linkedMapOf("ok" to false, "error" to "runtime_unavailable")
            return if (accepted) {
                linkedMapOf("ok" to true, "accepted" to true, "sessionId" to sessionId)
            } else {
                linkedMapOf("ok" to false, "error" to "busy")
            }
        }

        val client = runtime.detachedWorkerClientOrNull()
            ?: return linkedMapOf("ok" to false, "error" to "review_unavailable")
        if (client.state.value.sessions.none { it.id == sessionId }) {
            return linkedMapOf("ok" to false, "error" to "session_not_found")
        }
        val accepted = try {
            client.startModelReview(
                sessionId = sessionId,
                prompt = prompt,
                firstProfileId = firstProfileId,
                secondProfileId = secondProfileId,
                synthesizerProfileId = synthesizerProfileId,
                rounds = rounds,
                maxCalls = maxCalls,
                retries = retries,
                chinese = chinese,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeNotSent) {
            return linkedMapOf("ok" to false, "error" to "review_unavailable")
        } catch (_: RuntimeAccessRevoked) {
            return linkedMapOf("ok" to false, "error" to "review_unavailable")
        } catch (_: RuntimeQueueBusy) {
            return linkedMapOf("ok" to false, "error" to "busy")
        } catch (_: Exception) {
            return linkedMapOf("ok" to false, "error" to "review_unavailable")
        }
        return if (accepted) {
            linkedMapOf("ok" to true, "accepted" to true, "sessionId" to sessionId)
        } else {
            linkedMapOf("ok" to false, "error" to "busy")
        }
    }

    private fun currentReviewRoute(preferences: AgentPreferences, active: ProviderProfile): ReviewRoute? =
        runCatching {
            val key = preferences.apiKey.trim()
            require(key.isNotEmpty() && key in profileKeys(active))
            val model = preferences.modelName
            val protocol = ModelConfigCodec.decode(preferences.modelConfigsJson).findById(model)?.protocol
                ?: ApiProtocol.OPENAI_CHAT
            ProfileModelTransport.reviewRoute(
                BrokerProfile(
                    active.id,
                    model,
                    preferences.baseUrl,
                    listOf(key),
                    protocol.name.lowercase(Locale.ROOT),
                ),
            )
        }.getOrNull()

    private fun profileKeys(profile: ProviderProfile): List<String> =
        (listOf(profile.apiKey) + profile.apiKeys).map(String::trim).filter(String::isNotBlank).distinct()

    private fun eligibleProfile(profile: ProviderProfile): OwnerProfile? = runCatching {
        val base = URI(profile.baseUrl.trim())
        val host = checkNotNull(base.host)
        val candidate = BrokerProfile(
            profile.id,
            profile.modelName,
            profile.baseUrl,
            profileKeys(profile),
            profile.apiProtocol.trim().lowercase(Locale.ROOT),
        )
        val route = ProfileModelTransport.reviewRoute(candidate)
        OwnerProfile(
            profile.id,
            profile.name.ifBlank { profile.id },
            if (base.port == -1) host else "$host:${base.port}",
            profile.modelName,
            route,
        )
    }.getOrNull()
}

/** 工作区脚本管理端口适配：直接委托给 [WorkspaceScriptRegistry]。 */
internal class WorkspaceScriptsConsolePort(
    appContext: Context,
) : ConsoleScriptsPort {
    private val registry = WorkspaceScriptRegistry(
        File(appContext.filesDir, AgentToolRegistry.WORKSPACE_DIRECTORY),
    )

    override fun list(): Map<String, Any?> {
        val raw = runCatching { registry.list() }.getOrElse {
            return linkedMapOf("ok" to false, "status" to "error", "error_type" to "workspace_unavailable")
        }
        val status = raw.optString("status", "")
        val out = jsonObjectToMap(raw).toMutableMap()
        out["ok"] = status == "success"
        return out
    }

    override fun register(
        id: String,
        relativePath: String,
        description: String,
        argsSchema: List<Map<String, Any?>>,
        timeoutMs: Long,
    ): Map<String, Any?> {
        val specs = ArrayList<ScriptArgSpec>(argsSchema.size)
        for (entry in argsSchema) {
            val name = entry["name"] as? String
                ?: return linkedMapOf("ok" to false, "status" to "error", "error_type" to "invalid_schema")
            val typeName = (entry["type"] as? String)?.trim()?.uppercase(Locale.ROOT)
            val type = ScriptArgType.entries.firstOrNull { it.name == typeName }
                ?: return linkedMapOf("ok" to false, "status" to "error", "error_type" to "invalid_schema")
            val required = (entry["required"] as? Boolean) ?: true
            val maxLength = if (!entry.containsKey("maxLength") || entry["maxLength"] == null) {
                128
            } else {
                exactSchemaInt(entry["maxLength"])
                    ?: return linkedMapOf("ok" to false, "status" to "error", "error_type" to "invalid_schema")
            }
            val minValue = if (!entry.containsKey("minValue") || entry["minValue"] == null) {
                null
            } else {
                exactSchemaLong(entry["minValue"])
                    ?: return linkedMapOf("ok" to false, "status" to "error", "error_type" to "invalid_schema")
            }
            val maxValue = if (!entry.containsKey("maxValue") || entry["maxValue"] == null) {
                null
            } else {
                exactSchemaLong(entry["maxValue"])
                    ?: return linkedMapOf("ok" to false, "status" to "error", "error_type" to "invalid_schema")
            }
            specs += ScriptArgSpec(
                name = name,
                type = type,
                required = required,
                maxLength = maxLength,
                minValue = minValue,
                maxValue = maxValue,
            )
        }
        val raw = runCatching {
            registry.register(
                id = id,
                relativePath = relativePath,
                description = description,
                argsSchema = specs,
                timeoutMs = timeoutMs,
            )
        }.getOrElse {
            return linkedMapOf("ok" to false, "status" to "error", "error_type" to "workspace_unavailable")
        }
        val out = jsonObjectToMap(raw).toMutableMap()
        out["ok"] = raw.optString("status", "") == "success"
        return out
    }

    private fun exactSchemaInt(value: Any?): Int? = exactSchemaLong(value)
        ?.takeIf { it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() }
        ?.toInt()

    private fun exactSchemaLong(value: Any?): Long? {
        val number = value as? Number ?: return null
        return when (number) {
            is Int, is Long, is Short, is Byte -> number.toLong()
            is Double, is Float -> {
                val numericValue = number.toDouble()
                if (!numericValue.isFinite() ||
                    numericValue < -9_007_199_254_740_991.0 ||
                    numericValue > 9_007_199_254_740_991.0 ||
                    numericValue % 1.0 != 0.0
                ) {
                    null
                } else {
                    numericValue.toLong()
                }
            }
            else -> null
        }
    }

    override fun remove(id: String): Map<String, Any?> {
        val raw = runCatching { registry.remove(id) }.getOrElse {
            return linkedMapOf("ok" to false, "status" to "error", "error_type" to "workspace_unavailable")
        }
        val out = jsonObjectToMap(raw).toMutableMap()
        out["ok"] = raw.optString("status", "") == "success"
        return out
    }

    override fun run(id: String, args: Map<String, Any?>): Map<String, Any?> {
        val argsJson = JSONObject()
        for ((k, v) in args) {
            argsJson.put(k, v)
        }
        val result = runCatching { registry.run(id, argsJson) }.getOrElse {
            return linkedMapOf(
                "ok" to false,
                "status" to "error",
                "exit_code" to null,
                "stdout" to "",
                "stderr" to "",
                "truncated" to false,
                "error_type" to "workspace_unavailable",
            )
        }
        return linkedMapOf(
            "ok" to result.ok,
            "status" to result.status,
            "exit_code" to result.exitCode,
            "stdout" to result.stdout,
            "stderr" to result.stderr,
            "truncated" to result.truncated,
            "error_type" to result.errorType,
        )
    }

    private fun jsonObjectToMap(obj: JSONObject?): Map<String, Any?> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, Any?>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            out[key] = jsonValueToAny(obj.opt(key))
        }
        return out
    }

    private fun jsonArrayToList(arr: JSONArray?): List<Any?> {
        if (arr == null) return emptyList()
        val out = ArrayList<Any?>(arr.length())
        for (i in 0 until arr.length()) {
            out += jsonValueToAny(arr.opt(i))
        }
        return out
    }

    private fun jsonValueToAny(value: Any?): Any? = when (value) {
        null, JSONObject.NULL -> null
        is JSONObject -> jsonObjectToMap(value)
        is JSONArray -> jsonArrayToList(value)
        is Boolean, is Int, is Long, is Short, is Byte, is Float, is Double, is String -> value
        else -> value.toString()
    }
}

/** 把控制台接线到 App 现有的业务实现：偏好、特权层、ASR 网关、模型发现、assets。 */
internal object ConsoleBridge {

    internal data class RunEvidenceProjection(
        val runId: String?,
        val harnessState: String,
        val harnessEventCount: Int?,
        val harnessEventsTruncated: Boolean?,
        val latestSafeHarnessEvent: ConsoleSafeHarnessEvent?,
        val checkpointRecoveryState: String,
        val verifierState: String = "NOT_PRESENT",
        val receiptOutcome: String? = null,
        val receiptCursorPresent: Boolean? = null,
    ) {
        val recoveryRequired: Boolean
            get() = checkpointRecoveryState in setOf("EXECUTION_IN_PROGRESS", "RECOVERY_REQUIRED")
    }

    /**
     * Read only the durable run-scoped Harness sidecar and checkpoint. A lookup failure or
     * missing run identity stays explicit, while all verifier state remains NOT_PRESENT
     * because this runtime has no independent verifier source wired into the projection.
     */
    internal fun projectRunEvidence(
        checkpoint: TaskCheckpoint?,
        checkpointUnavailable: Boolean,
        harnessEventStore: HarnessEventStore,
    ): RunEvidenceProjection {
        if (checkpointUnavailable) return RunEvidenceProjection(
            runId = null,
            harnessState = "UNAVAILABLE",
            harnessEventCount = null,
            harnessEventsTruncated = null,
            latestSafeHarnessEvent = null,
            checkpointRecoveryState = "UNAVAILABLE",
            receiptCursorPresent = null,
        )
        val state = checkpoint?.let(::checkpointRecoveryState) ?: "NO_CHECKPOINT"
        val cursorPresent = checkpoint?.receiptCursor != null
        val runId = checkpoint?.runId
        if (runId.isNullOrBlank()) return RunEvidenceProjection(
            runId = null,
            harnessState = "NO_RUN_ID",
            harnessEventCount = null,
            harnessEventsTruncated = null,
            latestSafeHarnessEvent = null,
            checkpointRecoveryState = state,
            receiptCursorPresent = cursorPresent,
        )

        val events = mutableListOf<StoredHarnessEvent>()
        var afterCursor = 0L
        var pagesRead = 0
        var truncated = false
        while (true) {
            if (pagesRead >= MAX_HARNESS_PAGES) {
                truncated = true
                break
            }
            val page = harnessEventStore.readRun(
                runId = runId,
                afterCursor = afterCursor,
                limit = HARNESS_PAGE_SIZE,
            ).getOrElse {
                return RunEvidenceProjection(
                    runId, "UNAVAILABLE", null, null, null, state,
                    receiptCursorPresent = cursorPresent,
                )
            }
            pagesRead += 1
            events += page.events
            if (!page.hasMore) break
            if (page.events.isEmpty() || page.nextCursor <= afterCursor) {
                return RunEvidenceProjection(
                    runId, "UNAVAILABLE", null, null, null, state,
                    receiptCursorPresent = cursorPresent,
                )
            }
            afterCursor = page.nextCursor
            if (events.size >= PersistentHarnessEventStore.MAX_ENTRIES) {
                events.subList(PersistentHarnessEventStore.MAX_ENTRIES, events.size).clear()
                truncated = true
                break
            }
        }

        var expectedSequence = events.firstOrNull()?.event?.sequence ?: 1L
        if (events.isNotEmpty() && events.first().event.kind != HarnessEventKind.TASK_STARTED) {
            truncated = true
        }
        if (events.isNotEmpty()) {
            for (stored in events) {
                if (stored.event.sequence != expectedSequence) {
                    truncated = true
                    break
                }
                expectedSequence += 1L
            }
        }
        val latestEvent = events.lastOrNull()?.event
        val latestReceiptEvent = events.asReversed().firstOrNull { stored ->
            stored.event.kind == HarnessEventKind.TOOL_RESULT_RECORDED
        }?.event
        val safeLatest = latestEvent?.takeUnless { truncated }?.let { event ->
            ConsoleSafeHarnessEvent(
                kind = event.kind.name,
                sequence = event.sequence,
                durable = true,
                terminal = event.kind == HarnessEventKind.TASK_STOPPED || event.kind == HarnessEventKind.TASK_FAILED,
                toolOutcome = event.toolOutcome?.name,
            )
        }
        return RunEvidenceProjection(
            runId = runId,
            harnessState = "AVAILABLE",
            harnessEventCount = events.size,
            harnessEventsTruncated = truncated,
            latestSafeHarnessEvent = safeLatest,
            checkpointRecoveryState = state,
            receiptOutcome = latestReceiptEvent?.toolOutcome?.name,
            receiptCursorPresent = cursorPresent,
        )
    }

    private fun checkpointRecoveryState(checkpoint: TaskCheckpoint): String = when (checkpoint.status) {
        TaskCheckpointStatus.RECOVERY_REQUIRED -> if (checkpoint.detailCode == "execution_in_progress") {
            "EXECUTION_IN_PROGRESS"
        } else "RECOVERY_REQUIRED"
        TaskCheckpointStatus.WAITING_APPROVAL -> "WAITING_APPROVAL"
        TaskCheckpointStatus.COMPLETED -> "COMPLETED"
        TaskCheckpointStatus.FAILED -> "FAILED"
        TaskCheckpointStatus.CANCELLED -> "CANCELLED"
        TaskCheckpointStatus.INTERRUPTED -> "INTERRUPTED"
    }

    /**
     * Build a strictly read-only, redacted runtime evidence snapshot from live state plus local
     * checkpoint/Harness/audit/manifest stores. Never mutates stores and never exposes prompts,
     * tool arguments, raw tool outputs, digests, or credentials.
     */
    internal fun buildEvidenceSnapshot(
        sessions: List<ChatSession>,
        tasks: Map<String, TaskRuntimeState>,
        sourceMode: String,
        checkpointLoader: (String) -> Result<TaskCheckpoint?>,
        harnessEventStore: HarnessEventStore,
        auditLogStore: AuditLogStore,
        manifestStore: UnresolvedInvocationManifestStore,
        sessionId: String? = null,
        auditReportsLoader: (AgentRunIdentity) -> Result<List<AuditLogStore.RunReport>> = { identity ->
            runCatching { auditLogStore.runReports(identity) }
        },
    ): Map<String, Any?> {
        val candidateSessions = if (sessionId != null) {
            val matched = sessions.firstOrNull { it.id == sessionId }
                ?: return linkedMapOf("ok" to false, "error" to "session_not_found")
            listOf(matched)
        } else {
            sessions.sortedWith(
                compareByDescending<ChatSession> { session ->
                    val task = tasks[session.id]
                    when {
                        task?.pendingApproval != null -> 2
                        task?.isExecuting == true -> 1
                        else -> 0
                    }
                }.thenByDescending { it.createdAt }
            )
        }
        val normalizedSourceMode = if (sourceMode == "detached") "detached" else "standard"
        var receiptCursorPresent = false
        var activeRunCount = 0
        var waitingApprovalCount = 0
        var unresolvedUnknownCount = 0
        var scannedSessions = 0
        var scanTruncated = false
        val assessments = ArrayList<ToolOutcomeAssessment>()
        val invocations = ArrayList<Map<String, Any?>>()
        val auditReportsCache = HashMap<AgentRunIdentity, Result<List<AuditLogStore.RunReport>>>()
        val limitations = LinkedHashSet<String>()
        limitations += "cursor_existence_is_not_independent_verification"
        limitations += "no_cross_process_replay_enabled"
        limitations += "no_independent_verifier_wired"
        if (normalizedSourceMode == "detached") {
            limitations += "detached_live_snapshot_only"
        }

        for (session in candidateSessions) {
            val task = tasks[session.id]
            val isLiveSession = task?.pendingApproval != null || task?.isExecuting == true
            if (sessionId == null &&
                (scannedSessions >= MAX_EVIDENCE_SESSION_SCAN ||
                    (invocations.size >= ConsoleApi.MAX_EVIDENCE_INVOCATIONS && !isLiveSession))
            ) {
                scanTruncated = true
                if (task?.pendingApproval != null) waitingApprovalCount += 1
                else if (task?.isExecuting == true) activeRunCount += 1
                continue
            }
            scannedSessions += 1
            val checkpointResult = checkpointLoader(session.id)
            val checkpoint = checkpointResult.getOrNull()
            if (checkpointResult.isFailure) {
                limitations += "checkpoint_store_unavailable"
            }
            val evidence = projectRunEvidence(
                checkpoint = checkpoint,
                checkpointUnavailable = checkpointResult.isFailure,
                harnessEventStore = harnessEventStore,
            )
            if (evidence.receiptCursorPresent == true) {
                receiptCursorPresent = true
            }
            if (!checkpointResult.isFailure && evidence.harnessState == "UNAVAILABLE") {
                limitations += "harness_store_unavailable"
            }
            val approval = task?.pendingApproval
            val effectiveStatus = when {
                approval != null -> TaskStatus.WAITING_APPROVAL.name
                task?.isExecuting == true -> TaskStatus.RUNNING.name
                evidence.recoveryRequired -> "RECOVERY_REQUIRED"
                else -> session.taskStatus.name
            }
            if (effectiveStatus == TaskStatus.RUNNING.name) activeRunCount += 1
            if (effectiveStatus == TaskStatus.WAITING_APPROVAL.name) waitingApprovalCount += 1

            var sessionUnknowns = 0
            var sessionHasToolOutputs = false
            val seenCallIds = HashSet<String>()
            for (result in task?.agentState?.completedToolResults.orEmpty().asReversed()) {
                if (result.toolCallId.isNotBlank() && !seenCallIds.add(result.toolCallId)) continue
                sessionHasToolOutputs = true
                val toolName = safeEvidenceToolName(result.toolName)
                val assessment = ToolOutcomeVerifier.assess(toolName, result.output)
                assessments += assessment
                if (assessment.stage == ToolOutcomeStage.UNKNOWN) sessionUnknowns += 1
                invocations += evidenceInvocationRow(
                    assessment = assessment,
                    status = if (result.isError && assessment.stage == ToolOutcomeStage.FAILED) {
                        "tool_error"
                    } else {
                        assessment.stage.wire
                    },
                )
            }
            for (message in session.history.asReversed()) {
                if (message.role != AgentRole.TOOL) continue
                val callId = message.toolCallId.orEmpty()
                if (callId.isNotBlank() && !seenCallIds.add(callId)) continue
                sessionHasToolOutputs = true
                val toolName = safeEvidenceToolName(message.name.orEmpty())
                val assessment = ToolOutcomeVerifier.assess(toolName, message.content.orEmpty())
                assessments += assessment
                if (assessment.stage == ToolOutcomeStage.UNKNOWN) sessionUnknowns += 1
                invocations += evidenceInvocationRow(
                    assessment = assessment,
                    status = if (message.toolError && assessment.stage == ToolOutcomeStage.FAILED) {
                        "tool_error"
                    } else {
                        assessment.stage.wire
                    },
                )
            }

            val manifestRef = checkpoint?.manifestRef
            if (manifestRef != null) {
                val manifestResult = manifestStore.load(manifestRef)
                val manifest = manifestResult.getOrNull()
                if (manifestResult.isFailure || manifest == null) {
                    limitations += "manifest_store_unavailable"
                    sessionUnknowns += 1
                } else {
                    for (entry in manifest.entries) {
                        val assessment = ToolOutcomeAssessment(
                            toolName = safeEvidenceToolName(entry.toolName),
                            stage = ToolOutcomeStage.UNKNOWN,
                            verified = false,
                            reason = "unresolved_invocation",
                        )
                        assessments += assessment
                        sessionUnknowns += 1
                        invocations += evidenceInvocationRow(assessment, status = "unresolved")
                    }
                }
            }

            val runId = checkpoint?.runId
            val requestId = checkpoint?.requestId
            val ownerEpoch = checkpoint?.ownerEpoch ?: -1L
            if (!runId.isNullOrBlank() && !requestId.isNullOrBlank() && runId != requestId && ownerEpoch >= 0L) {
                val identity = AgentRunIdentity(runId, requestId, ownerEpoch)
                val reportsResult = auditReportsCache.getOrPut(identity) {
                    auditReportsLoader(identity)
                }
                val reports = reportsResult.getOrNull()
                if (reportsResult.isFailure || reports == null) {
                    limitations += "receipt_ledger_unavailable"
                } else {
                    for (report in reports) {
                        val includeReport = !sessionHasToolOutputs || report.outcome == null
                        if (!includeReport) {
                            if (report.outcome == ToolInvocationOutcome.UNKNOWN && sessionUnknowns == 0) {
                                sessionUnknowns += 1
                            }
                            continue
                        }
                        val (assessment, status) = assessAuditReport(report)
                        assessments += assessment
                        if (assessment.stage == ToolOutcomeStage.UNKNOWN) sessionUnknowns += 1
                        invocations += evidenceInvocationRow(assessment, status)
                    }
                }
            }

            if (sessionUnknowns == 0 &&
                (checkpointResult.isFailure || evidence.recoveryRequired || evidence.receiptOutcome == "UNKNOWN")
            ) {
                sessionUnknowns = 1
            }
            unresolvedUnknownCount += sessionUnknowns
        }

        if (scanTruncated) {
            limitations += "evidence_scan_truncated"
        }
        if (invocations.size > ConsoleApi.MAX_EVIDENCE_INVOCATIONS ||
            (scanTruncated && invocations.size >= ConsoleApi.MAX_EVIDENCE_INVOCATIONS)
        ) {
            limitations += "recent_invocations_truncated"
        }
        val summaryJson = ToolOutcomeVerifier.summarize(assessments)
        val outcomeSummary = linkedMapOf<String, Any?>()
        for (stage in ToolOutcomeStage.entries) {
            outcomeSummary[stage.wire] = summaryJson.optInt(stage.wire, 0)
        }
        outcomeSummary["total_count"] = summaryJson.optInt("total_count", assessments.size)
        outcomeSummary["verified_count"] = summaryJson.optInt("verified_count", 0)
        outcomeSummary["unverified_count"] = summaryJson.optInt("unverified_count", 0)

        return linkedMapOf<String, Any?>(
            "ok" to true,
            "session_id" to sessionId,
            "source_mode" to normalizedSourceMode,
            "receipt_cursor_present" to receiptCursorPresent,
            // No independent external verifier is wired into Console today.
            "verified_independently" to false,
            "active_run_count" to activeRunCount,
            "waiting_approval_count" to waitingApprovalCount,
            "unresolved_unknown_count" to unresolvedUnknownCount,
            "outcome_summary" to outcomeSummary,
            "recent_invocations" to invocations.take(ConsoleApi.MAX_EVIDENCE_INVOCATIONS),
            "limitations" to limitations.toList(),
        )
    }

    private fun assessAuditReport(report: AuditLogStore.RunReport): Pair<ToolOutcomeAssessment, String> {
        val toolName = safeEvidenceToolName(report.toolName)
        return when (report.outcome) {
            null -> ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "missing_receipt") to "unresolved"
            ToolInvocationOutcome.UNKNOWN -> ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "tool_result_unknown") to "unknown"
            ToolInvocationOutcome.FAILED -> ToolOutcomeAssessment(toolName, ToolOutcomeStage.FAILED, false, "receipt_failed") to "failed"
            ToolInvocationOutcome.DECLINED -> ToolOutcomeAssessment(toolName, ToolOutcomeStage.FAILED, false, "receipt_declined") to "declined"
            ToolInvocationOutcome.NOT_RUN -> ToolOutcomeAssessment(toolName, ToolOutcomeStage.FAILED, false, "receipt_not_run") to "not_run"
            ToolInvocationOutcome.NEEDS_USER_CONFIRMATION ->
                ToolOutcomeAssessment(toolName, ToolOutcomeStage.REQUESTED, false, "needs_user_confirmation") to "needs_user_confirmation"
            // A durable REPORTED_OK receipt without independent verification must not claim SUCCEEDED/verified.
            ToolInvocationOutcome.REPORTED_OK ->
                ToolOutcomeAssessment(toolName, ToolOutcomeStage.ACCEPTED, false, "receipt_reported_ok_unverified") to "reported_ok"
        }
    }

    private fun evidenceInvocationRow(assessment: ToolOutcomeAssessment, status: String): Map<String, Any?> =
        linkedMapOf<String, Any?>(
            "tool_name" to assessment.toolName,
            "stage" to assessment.stage.wire,
            "verified" to assessment.verified,
            "reason" to assessment.reason,
            "status" to status,
        )

    private fun safeEvidenceToolName(raw: String): String = raw.trim()
        .filter { it.isLetterOrDigit() || it == '_' || it == '-' || it == '.' || it == ':' }
        .take(64)
        .ifEmpty { "unknown_tool" }

    private const val HARNESS_PAGE_SIZE = 128
    private const val MAX_HARNESS_PAGES = PersistentHarnessEventStore.MAX_ENTRIES / HARNESS_PAGE_SIZE
    internal const val MAX_EVIDENCE_SESSION_SCAN = 32

    fun buildApi(context: Context, serverPort: () -> Int): ConsoleApi {
        val appContext = context.applicationContext ?: context
        val runtime = RuntimeDependencies.from(appContext)
        val preferences = runtime.preferences
        val appearancePrefs = appContext.getSharedPreferences(AppearanceStore.FileName, Context.MODE_PRIVATE)
        val privilege = runtime.privilege
        val tokens = ConsoleTokenStore(appContext)
        val startedAtMs = SystemClock.elapsedRealtime()
        val streamScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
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
            memory = AgentMemoryConsolePort(runtime.memory, preferences),
            tasks = object : ConsoleTaskPort {
                override fun list(): List<ConsoleTaskSummary> {
                    // Pair one owner snapshot with each session's durable checkpoint and
                    // matching run-scoped Harness sidecar. Never expose session titles.
                    val snapshot = runtime.runtime.state.value
                    return snapshot.sessions.map { session ->
                        val task: TaskRuntimeState? = snapshot.tasks[session.id]
                        val checkpointResult = runCatching { runtime.taskCheckpoints.load(session.id) }
                        val evidence = projectRunEvidence(
                            checkpoint = checkpointResult.getOrNull(),
                            checkpointUnavailable = checkpointResult.isFailure,
                            harnessEventStore = runtime.harnessEventStore,
                        )
                        val blocks = task?.agentState?.conversationBlocks.orEmpty()
                        val activeToolNames = blocks
                            .asSequence()
                            .filterIsInstance<ConversationBlock.ToolCall>()
                            .filter { it.isExecuting }
                            .map { it.toolName }
                            .distinct()
                            .take(4)
                            .toList()
                        val approval = task?.pendingApproval
                        val status = when {
                            approval != null -> TaskStatus.WAITING_APPROVAL.name
                            task?.isExecuting == true -> TaskStatus.RUNNING.name
                            evidence.recoveryRequired -> "RECOVERY_REQUIRED"
                            else -> session.taskStatus.name
                        }
                        val loopPhase = when {
                            approval != null -> "WAITING_APPROVAL"
                            activeToolNames.isNotEmpty() -> "TOOL_EXECUTING"
                            task?.isThinkingActive == true -> "MODEL_THINKING"
                            task?.isExecuting == true -> "RUNNING"
                            else -> null
                        }
                        ConsoleTaskSummary(
                            id = session.id,
                            status = status,
                            activeToolCount = blocks.count { it is ConversationBlock.ToolCall && it.isExecuting },
                            completedToolCount = task?.agentState?.completedToolResults?.size
                                ?: session.history.count { it.role == AgentRole.TOOL },
                            createdAtMs = session.createdAt,
                            active = session.id == snapshot.activeSessionId,
                            runId = evidence.runId,
                            harnessState = evidence.harnessState,
                            harnessEventCount = evidence.harnessEventCount,
                            harnessEventsTruncated = evidence.harnessEventsTruncated,
                            latestSafeHarnessEvent = evidence.latestSafeHarnessEvent,
                            checkpointRecoveryState = evidence.checkpointRecoveryState,
                            verifierState = evidence.verifierState,
                            receiptOutcome = evidence.receiptOutcome,
                            receiptCursorPresent = evidence.receiptCursorPresent,
                            activeToolNames = activeToolNames,
                            loopPhase = loopPhase,
                            approvalRequestId = approval?.requestId,
                            approvalToolName = approval?.toolName,
                            approvalRememberable = approval?.risk?.rememberable,
                        )
                    }
                }

                override fun subscribe(onChange: () -> Unit): () -> Unit {
                    val job = streamScope.launch {
                        runtime.runtime.state
                            .map(::taskStreamKey)
                            .distinctUntilChanged()
                            .drop(1)
                            .collect { onChange() }
                    }
                    return { job.cancel() }
                }
            },
            taskControl = buildTaskControlPort(runtime.runtime),
            reminders = ReminderStoreConsolePort(appContext),
            review = OwnerReviewConsolePort(runtime),
            scripts = WorkspaceScriptsConsolePort(appContext),
            evidence = object : ConsoleEvidencePort {
                override fun snapshot(sessionId: String?): Map<String, Any?> {
                    val snapshot = runCatching { runtime.runtime.state.value }.getOrElse {
                        return linkedMapOf("ok" to false, "error" to "runtime_unavailable")
                    }
                    val sourceMode = if (runtime.isDetachedModeActive()) "detached" else "standard"
                    return buildEvidenceSnapshot(
                        sessions = snapshot.sessions,
                        tasks = snapshot.tasks,
                        sourceMode = sourceMode,
                        checkpointLoader = { id -> runCatching { runtime.taskCheckpoints.load(id) } },
                        harnessEventStore = runtime.harnessEventStore,
                        auditLogStore = runtime.auditLogStore,
                        manifestStore = runtime.unresolvedInvocationManifestStore,
                        sessionId = sessionId,
                    )
                }
            },
            lists = object : ConsoleListsPort {
                override fun execute(plan: Boolean, args: JSONObject): JSONObject =
                    PocketLists.execute(appContext, plan, args)
            },
        )
    }

    private fun buildTaskControlPort(controller: RuntimeController): ConsoleTaskControlPort =
        object : ConsoleTaskControlPort {
            override fun start(sessionId: String?, prompt: String, requestId: String): ConsoleControlResult =
                runControl {
                    if (!controller.acceptsCalls) {
                        return@runControl ConsoleControlResult(false, error = "runtime_unavailable", status = 503)
                    }
                    val snapshot = controller.state.value
                    val targetId = if (sessionId != null) {
                        if (snapshot.sessions.none { it.id == sessionId }) {
                            return@runControl ConsoleControlResult(
                                false,
                                sessionId = sessionId,
                                error = "session_not_found",
                                status = 404,
                            )
                        }
                        sessionId
                    } else {
                        snapshot.activeSessionId.takeIf { id -> snapshot.sessions.any { it.id == id } }
                            ?: snapshot.sessions.firstOrNull()?.id
                            ?: controller.createSession().id
                    }
                    if (!controller.startTask(targetId, prompt)) {
                        return@runControl ConsoleControlResult(
                            false,
                            sessionId = targetId,
                            error = "task_rejected",
                            status = 409,
                        )
                    }
                    ConsoleControlResult(true, sessionId = targetId, status = 200)
                }

            override fun stop(sessionId: String, requestId: String): ConsoleControlResult =
                runControl {
                    if (!controller.acceptsCalls) {
                        return@runControl ConsoleControlResult(false, sessionId = sessionId, error = "runtime_unavailable", status = 503)
                    }
                    if (controller.state.value.sessions.none { it.id == sessionId }) {
                        return@runControl ConsoleControlResult(
                            false,
                            sessionId = sessionId,
                            error = "session_not_found",
                            status = 404,
                        )
                    }
                    controller.stopTask(sessionId)
                    ConsoleControlResult(true, sessionId = sessionId, status = 200)
                }

            override fun approve(
                sessionId: String,
                approvalRequestId: String,
                decision: ConsoleApprovalDecision,
                requestId: String,
            ): ConsoleControlResult = runControl {
                if (!controller.acceptsCalls) {
                    return@runControl ConsoleControlResult(false, sessionId = sessionId, error = "runtime_unavailable", status = 503)
                }
                val snapshot = controller.state.value
                if (snapshot.sessions.none { it.id == sessionId }) {
                    return@runControl ConsoleControlResult(
                        false,
                        sessionId = sessionId,
                        error = "session_not_found",
                        status = 404,
                    )
                }
                val pending = snapshot.tasks[sessionId]?.pendingApproval
                    ?: return@runControl ConsoleControlResult(
                        false,
                        sessionId = sessionId,
                        error = "approval_not_found",
                        status = 409,
                    )
                if (pending.requestId != approvalRequestId) {
                    return@runControl ConsoleControlResult(
                        false,
                        sessionId = sessionId,
                        error = "approval_mismatch",
                        status = 409,
                    )
                }
                if (decision == ConsoleApprovalDecision.ALLOW_AND_REMEMBER && !pending.risk.rememberable) {
                    return@runControl ConsoleControlResult(
                        false,
                        sessionId = sessionId,
                        error = "approval_not_rememberable",
                        status = 409,
                    )
                }
                val accepted = when (decision) {
                    ConsoleApprovalDecision.ALLOW_ONCE -> controller.approveTask(sessionId, approvalRequestId)
                    ConsoleApprovalDecision.ALLOW_AND_REMEMBER -> controller.approveTaskAndRemember(sessionId, approvalRequestId)
                    ConsoleApprovalDecision.DENY -> controller.rejectTask(sessionId, approvalRequestId)
                }
                if (accepted) {
                    ConsoleControlResult(true, sessionId = sessionId, status = 200)
                } else {
                    ConsoleControlResult(false, sessionId = sessionId, error = "approval_rejected", status = 409)
                }
            }

            private inline fun runControl(block: () -> ConsoleControlResult): ConsoleControlResult = try {
                block()
            } catch (_: Exception) {
                ConsoleControlResult(false, error = "runtime_unavailable", status = 503)
            }
        }

    /** Lightweight key projection over runtime state so SSE notifies without disk scans. */
    private fun taskStreamKey(snapshot: AgentRuntimeSnapshot): List<Any?> = buildList {
        add(snapshot.activeSessionId)
        for (session in snapshot.sessions) {
            val task = snapshot.tasks[session.id]
            val approval = task?.pendingApproval
            val blocks = task?.agentState?.conversationBlocks.orEmpty()
            add(session.id)
            add(session.taskStatus.name)
            add(session.history.count { it.role == AgentRole.TOOL })
            add(task?.isExecuting == true)
            add(task?.isThinkingActive == true)
            add(task?.agentState?.completedToolResults?.size ?: -1)
            add(blocks.count { it is ConversationBlock.ToolCall && it.isExecuting })
            add(
                blocks.asSequence()
                    .filterIsInstance<ConversationBlock.ToolCall>()
                    .filter { it.isExecuting }
                    .map { it.toolName }
                    .distinct()
                    .take(4)
                    .toList(),
            )
            add(approval?.requestId)
            add(approval?.toolName)
            add(approval?.risk?.rememberable)
        }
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
        "compact-now" -> compactNow(preferences, RuntimeDependencies.from(context).runtime)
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
        RuntimeDependencies.from(context).memory.clearLongTermMemory()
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

    internal fun compactNow(preferences: AgentPreferences, runtime: RuntimeController): String {
        val session = runtime.state.value.activeSessionId
        val compacted = runCatching { runBlocking { runtime.compactSession(session) } }.getOrDefault(false)
        return if (compacted) {
            "已压缩当前会话上下文（策略：" + preferences.compactStrategy + "，保留最近 " + preferences.keepLastTurns + " 轮）"
        } else {
            "当前会话正忙、无需压缩或压缩未完成"
        }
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

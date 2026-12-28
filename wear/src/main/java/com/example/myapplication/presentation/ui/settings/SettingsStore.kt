package com.example.myapplication.presentation.ui.settings

import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.example.myapplication.BuildConfig
import com.example.myapplication.R
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ApiProtocol
import com.example.myapplication.agent.GestureAction
import com.example.myapplication.agent.ExtensionKind
import com.example.myapplication.agent.ExtensionState
import com.example.myapplication.agent.extensions.AndroidExtensions
import com.example.myapplication.agent.ModelCapabilityResolver
import com.example.myapplication.agent.ModelConfig
import com.example.myapplication.agent.ModelConfigCodec
import com.example.myapplication.agent.PromptPresetPolicy
import com.example.myapplication.agent.ReasoningEffort
import com.example.myapplication.agent.ReplyStyle
import com.example.myapplication.agent.RuntimeMode
import com.example.myapplication.agent.RootChannel
import com.example.myapplication.agent.SandboxLevel
import com.example.myapplication.agent.SettingsChangeBus
import com.example.myapplication.agent.TtsQueueMode
import com.example.myapplication.agent.profile.ExecutionProfile
import com.example.myapplication.agent.profile.ProfilePolicyStore
import com.example.myapplication.agent.profile.ProfileSnapshot
import com.example.myapplication.agent.RuntimeDependencies
import com.example.myapplication.agent.runtime.runtimeNotificationsAvailable
import com.example.myapplication.agent.contract.MemoryEntry
import com.example.myapplication.agent.net.DiagnosticId
import com.example.myapplication.agent.net.DiagnosticSummaryFormatter
import com.example.myapplication.agent.net.DiagnosticTimeouts
import com.example.myapplication.agent.net.NetworkDiagnosisStore
import com.example.myapplication.agent.net.NetworkDiagnostics
import com.example.myapplication.agent.remote.ConsoleJson
import com.example.myapplication.agent.remote.ConsoleServer
import com.example.myapplication.agent.remote.ConsoleTokenStore
import com.example.myapplication.agent.toolbox.ReminderReceiver
import com.example.myapplication.appearance.SettingsStyle
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlin.math.roundToInt

/**
 * 设置页与偏好仓库之间唯一的写入口，同时负责把仓库读成 [SettingsValues] 快照。
 *
 * 为什么要这一层：
 * 1. 两套外观都只调 [applyToggle] / [applyNumber] / [applyText] / [applyChoice]，写回的键与字段
 *    的映射只写一遍 —— 否则 M3E 和终端各写一遍 `when(key)`，必然有一边漏写或写错字段。
 * 2. 每次写完都 [SettingsChangeBus.bump]：聊天页点阵密度、动效开关、紧凑模式都按这个版本号重读，
 *    没有它，"在设置页关掉动效"要杀进程才生效（网页控制台那条老坑）。
 *
 * 数值项的上下界在这里兜：`maxOutputTokens` 在 [AgentPreferences] 里**没有**夹取，
 * 越界值会原样落盘，所以范围必须由 [SettingsSpec] 的常量在写入前生效。
 */
class SettingsStore(context: Context) {

    private val appContext = context.applicationContext
    private val runtime = RuntimeDependencies.from(appContext)
    private val prefs = runtime.preferences
    private val extensions by lazy { AndroidExtensions.from(appContext) }
    /** Shared durable selector used by both settings surfaces and runtime admission. */
    private val profilePolicy: ProfilePolicyStore
        get() = runtime.profilePolicyStore


    @Volatile
    private var lastFetchStatus: String = ""

    /**
     * 诊断包导出的状态回执（文件名或失败原因）。
     *
     * 与 [lastFetchStatus] 同一套路：它不是偏好，只是"上次这个动作的结果"，
     * 放快照里让两套外壳都能显示，避免 M3E 与终端各自记一份状态。
     */
    @Volatile
    private var lastDiagStatus: String = ""

    @Volatile
    private var lastNetDiagStatus: String = ""

    private data class ActionLabels(
        val network: String = "",
        val reminders: String = "",
        val artifacts: String = "",
    )

    private var labels = ActionLabels()

    @Volatile
    private var capabilitiesCache: PlatformCapabilities? = null
    @Volatile
    private var capabilitiesCacheAt = 0L

    private fun readActionLabels(section: SettingsSectionId? = null, previous: ActionLabels = ActionLabels()): ActionLabels {
        val netDiagStatus = if (section != null && section != SettingsSectionId.DIAGNOSTICS) previous.network
        else lastNetDiagStatus.ifEmpty {
            runCatching {
                NetworkDiagnosisStore(appContext).lastSummary()?.let { summary ->
                    val totalChecks = DiagnosticId.entries.size
                    if (summary.issues == 0) {
                        appContext.getString(R.string.settings_net_diag_ok, totalChecks)
                    } else {
                        appContext.getString(R.string.settings_net_diag_issues, summary.issues, totalChecks)
                    }
                }.orEmpty()
            }.getOrDefault("")
        }
        val remindersStatus = if (section != null && section != SettingsSectionId.REMINDERS) previous.reminders
        else runCatching {
            val summary = ReminderReceiver.createReminderStore(appContext).statusSummary()
            if (summary.optString("status") == "ok") {
                val scheduled = summary.optInt("scheduled_count", 0)
                if (scheduled > 0) scheduled.toString() else ""
            } else {
                ""
            }
        }.getOrDefault("")
        val ownerArtifactsStatus = if (section != null && section != SettingsSectionId.RUNTIME) previous.artifacts
        else runCatching {
            val count = runtime.ownerArtifacts.items().size
            if (count > 0) count.toString() else ""
        }.getOrDefault("")
        return ActionLabels(netDiagStatus, remindersStatus, ownerArtifactsStatus)
    }

    // Read the ledger and artifact directory only on entry/return, never on each slider tick.
    internal suspend fun refreshActionLabels(section: SettingsSectionId? = null) {
        if (section != null && section != SettingsSectionId.DIAGNOSTICS &&
            section != SettingsSectionId.REMINDERS && section != SettingsSectionId.RUNTIME) return
        val previous = labels
        labels = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            readActionLabels(section, previous)
        }
    }

    // Merge into the latest UI state after IO so concurrent user edits survive.
    internal fun withActionLabels(values: SettingsValues): SettingsValues = values.copy(
        netDiagStatus = lastNetDiagStatus.ifEmpty { labels.network },
        remindersStatus = labels.reminders,
        ownerArtifactsStatus = labels.artifacts,
    )

    private data class ModelSectionCache(
        val rawConfigsJson: String,
        val currentModelId: String,
        val rawReasoningEffort: String,
        val modelAliases: Map<String, String>,
        val modelEffortValue: String,
        val supportsToolCall: Boolean,
        val supportsVision: Boolean,
        val supportsThinking: Boolean,
        val effectiveEffort: ReasoningEffort,
        val tempOverride: Float?,
        val topPOverride: Float?,
        val protocol: ApiProtocol,
    )

    private data class ModelOptionsCache(
        val rawRemoteModels: String,
        val fromRemote: Boolean,
        val options: List<String>,
    )

    private data class DisabledMcpCache(
        val rawJson: String,
        val display: String,
    )

    private data class PresetOptionsCache(
        val rawJson: String,
        val options: List<ChoiceOption>,
    )

    private data class VolatileSnapshotCache(
        val busRevision: Long,
        val capturedAtMs: Long,
        val memoryEntryCount: Int,
        val activeProviderProfileId: String,
        val providerProfileOptions: List<ChoiceOption>,
        val pythonState: ExtensionState,
        val cliState: ExtensionState,
        val backgroundNotificationsAvailable: Boolean,
    )

    @Volatile
    private var modelSectionCache: ModelSectionCache? = null

    @Volatile
    private var modelOptionsCache: ModelOptionsCache? = null

    @Volatile
    private var disabledMcpCache: DisabledMcpCache? = null

    @Volatile
    private var presetOptionsCache: PresetOptionsCache? = null

    @Volatile
    private var volatileCache: VolatileSnapshotCache? = null

    @Volatile
    internal var modelConfigDecodeCount: Int = 0
        private set

    @Volatile
    internal var memoryCountReadCount: Int = 0
        private set

    private fun modelSectionFor(
        rawConfigsJson: String,
        currentModelId: String,
        rawReasoningEffort: String,
    ): ModelSectionCache {
        modelSectionCache?.takeIf {
            it.rawConfigsJson == rawConfigsJson &&
                it.currentModelId == currentModelId &&
                it.rawReasoningEffort == rawReasoningEffort
        }?.let { return it }
        modelConfigDecodeCount += 1
        val configs = ModelConfigCodec.decode(rawConfigsJson)
        val modelConfig = configs.findById(currentModelId)
        val resolvedCaps = ModelCapabilityResolver.resolve(currentModelId, modelConfig)
        val effectiveEffort = modelConfig?.reasoningEffortOverride
            ?: ReasoningEffort.fromStored(rawReasoningEffort)
        return ModelSectionCache(
            rawConfigsJson = rawConfigsJson,
            currentModelId = currentModelId,
            rawReasoningEffort = rawReasoningEffort,
            modelAliases = configs.configs.filter { it.displayName.isNotBlank() && it.displayName != it.id }
                .associate { it.id.lowercase() to it.displayName },
            modelEffortValue = modelConfig?.customReasoningEffort.orEmpty(),
            supportsToolCall = resolvedCaps.supportsToolCall,
            supportsVision = resolvedCaps.supportsVision,
            supportsThinking = resolvedCaps.supportsThinking,
            effectiveEffort = effectiveEffort,
            tempOverride = modelConfig?.temperatureOverride?.toFloat(),
            topPOverride = modelConfig?.topPOverride?.toFloat(),
            protocol = modelConfig?.protocol ?: ApiProtocol.OPENAI_CHAT,
        ).also { modelSectionCache = it }
    }

    private fun modelOptionsFor(rawRemoteModels: String, fromRemote: Boolean): List<String> {
        modelOptionsCache?.takeIf {
            it.rawRemoteModels == rawRemoteModels && it.fromRemote == fromRemote
        }?.let { return it.options }
        val options = ModelCatalog.entriesFromCache(rawRemoteModels, fromRemote).map { it.id }
        modelOptionsCache = ModelOptionsCache(rawRemoteModels, fromRemote, options)
        return options
    }

    private fun disabledMcpDisplayFor(rawJson: String): String {
        disabledMcpCache?.takeIf { it.rawJson == rawJson }?.let { return it.display }
        val display = runCatching {
            val raw = rawJson.trim()
            if (raw.isEmpty() || raw == "[]") "" else {
                val wrapped = ConsoleJson.parseObject("{\"items\":$raw}")
                (wrapped?.get("items") as? List<*>)
                    ?.mapNotNull { (it as? String)?.trim()?.takeIf { s -> s.isNotEmpty() } }
                    ?.joinToString(", ")
                    .orEmpty()
            }
        }.getOrDefault("")
        disabledMcpCache = DisabledMcpCache(rawJson, display)
        return display
    }

    private fun presetOptionsFor(rawJson: String): List<ChoiceOption> {
        presetOptionsCache?.takeIf { it.rawJson == rawJson }?.let { return it.options }
        val options = PromptPresetPolicy.listPresets(rawJson).map { (id, name) ->
            ChoiceOption(value = id, label = name)
        }
        presetOptionsCache = PresetOptionsCache(rawJson, options)
        return options
    }

    private fun volatileSection(forceRefresh: Boolean): VolatileSnapshotCache {
        val now = SystemClock.elapsedRealtime()
        val busRevision = SettingsChangeBus.revision.value
        if (!forceRefresh) {
            volatileCache?.takeIf {
                it.busRevision == busRevision && now - it.capturedAtMs < ConsoleFactsTtlMs
            }?.let { return it }
        }
        memoryCountReadCount += 1
        val profileBook = prefs.providerProfiles()
        val memoryCount = runtime.memory.listEntries().size
        return VolatileSnapshotCache(
            busRevision = busRevision,
            capturedAtMs = now,
            memoryEntryCount = memoryCount,
            activeProviderProfileId = profileBook.activeProfileId.orEmpty(),
            providerProfileOptions = profileBook.profiles.map { profile ->
                ChoiceOption(value = profile.id, label = profile.name.ifBlank { profile.id })
            },
            pythonState = extensions.settingsState(ExtensionKind.PYTHON),
            cliState = extensions.settingsState(ExtensionKind.CLI),
            backgroundNotificationsAvailable = runtimeNotificationsAvailable(appContext),
        ).also { volatileCache = it }
    }

    private fun invalidateVolatileAndBump() {
        volatileCache = null
        SettingsChangeBus.bump()
    }

    fun snapshot(): SettingsValues = snapshotWithLabels(readActionLabels(), forceRefresh = true)

    internal fun uiSnapshot(): SettingsValues = snapshotWithLabels(labels, forceRefresh = false)

    /** 仓库 -> 快照。密钥只读"是否已设置"，**不读原文**。 */
    private fun snapshotWithLabels(status: ActionLabels, forceRefresh: Boolean): SettingsValues {
        val facts = consoleFacts()
        val volatile = volatileSection(forceRefresh)
        val currentModelId = prefs.modelName
        val rawReasoningEffort = prefs.reasoningEffort
        val modelSection = modelSectionFor(prefs.modelConfigsJson, currentModelId, rawReasoningEffort)
        val appearanceStore = AppearanceStore.of(appContext)
        val fontScaleTier = FontScaleTier.nearest(appearanceStore.fontScale())
        val accentPreset = when {
            appearanceStore.useMonetAccent() -> MONET_PRESET
            else -> appearanceStore.accent()?.let { AccentPreset.of(it).name } ?: MONO_PRESET
        }
        val capabilities = capabilities()
        val disabledMcpList = disabledMcpDisplayFor(prefs.mcpDisabledToolsJson)
        val presetOptions = presetOptionsFor(prefs.promptPresetsJson)
        return SettingsValues(
            baseUrl = prefs.baseUrl,
            apiKeySet = prefs.apiKey.isNotEmpty(),
            modelName = currentModelId,
            modelAliases = modelSection.modelAliases,
            modelEffortValue = modelSection.modelEffortValue,
            modelOptions = modelOptionsFor(prefs.cachedRemoteModels, prefs.modelCatalogFromRemote),
            requestTimeoutSeconds = prefs.requestTimeoutSeconds,
            requestRetries = prefs.requestRetries,
            wifiOnly = prefs.wifiOnlyRequests,
            consoleAddress = facts.address,
            consoleCode = facts.code,
            mcpEndpoint = prefs.mcpEndpoint,
            mcpEnabled = prefs.isMcpEnabled,
            temperature = prefs.temperature,
            samplingTopP = prefs.samplingTopP,
            maxOutputTokens = prefs.maxOutputTokens,
            reasoningEffort = ReasoningEffort.fromStored(rawReasoningEffort),
            replyStyle = ReplyStyle.fromStored(prefs.replyStyle),
            defaultThinking = prefs.defaultThinkingEnabled,
            showThoughtChain = prefs.showThoughtChain,
            autoExpandThought = prefs.autoExpandThought,
            foldThought = prefs.foldThought,
            followReply = prefs.followReply,
            barHideSeconds = (prefs.bottomBarAutoHideMs / 1000f).roundToInt(),
            visionEnabled = prefs.visionEnabled,
            maxContextTurns = prefs.maxContextTurns,
            stream = prefs.streamMode,
            autoCompress = prefs.autoCompressContext,
            compressThreshold = prefs.historyCompressThreshold,
            securityMode = prefs.securityMode.name,
            approvalPolicy = prefs.toolApprovalPolicy.storageKey,
            toolDeviceStatus = prefs.toolDeviceStatusEnabled,
            toolVibrate = prefs.toolVibrateEnabled,
            toolWeather = prefs.toolWeatherEnabled,
            toolWebSearch = prefs.toolWebSearchEnabled,
            toolPersonal = prefs.toolPersonalEnabled,
            toolPlanning = prefs.toolPlanningEnabled,
            toolWorkspace = prefs.toolWorkspaceEnabled,
            toolMonitor = prefs.toolMonitorEnabled,
            toolClock = prefs.toolClockEnabled,
            toolCalendar = prefs.toolCalendarEnabled,
            asr = prefs.asrEnabled,
            autoSpeak = prefs.autoSpeakReplies,
            ttsSpeechRate = prefs.ttsSpeechRate,
            ttsVolume = prefs.ttsVolume,
            ttsQueue = prefs.ttsQueueMode,
            style = prefs.settingsStyle,
            rotaryGain = prefs.rotaryScrollGain,
            haptics = prefs.hapticsEnabled,
            hapticAmplitude = prefs.hapticAmplitude,
            hapticStrength = prefs.hapticStrength,
            animations = prefs.animationsEnabled,
            compact = prefs.compactMode,
            memoryEnabled = prefs.memoryEnabled,
            systemPrompt = prefs.customSystemPrompt,
            activeProviderProfileId = volatile.activeProviderProfileId,
            providerProfileOptions = volatile.providerProfileOptions,
            fetchModelsStatus = lastFetchStatus,
            modelSupportsToolCall = modelSection.supportsToolCall,
            modelSupportsVision = modelSection.supportsVision,
            modelSupportsThinking = modelSection.supportsThinking,
            modelReasoningEffort = modelSection.effectiveEffort,
            modelTempOverride = modelSection.tempOverride,
            modelTopPOverride = modelSection.topPOverride,
            fontScaleTier = fontScaleTier,
            accentPreset = accentPreset,
            capabilities = capabilities,
            memoryEntryCount = volatile.memoryEntryCount,
            clockFormat = prefs.clockFormat,
            sessionRetentionDays = prefs.sessionRetentionDays,
            ttsInterrupt = prefs.ttsInterruptMode,
            diagExportStatus = lastDiagStatus,
            modelProtocol = modelSection.protocol,
            retryBackoffMs = prefs.retryBackoffMs,
            proxyUrl = prefs.proxyUrl,
            customHeadersSet = prefs.customHeadersJson.trim().let { it.isNotEmpty() && it != "{}" },
            netDiagStatus = lastNetDiagStatus.ifEmpty { status.network },
            remindersStatus = status.reminders,
            ownerArtifactsStatus = status.artifacts,
            netDiagTimeoutMs = prefs.netDiagTimeoutMs,
            mcpMaxToolPages = prefs.mcpMaxToolPages,
            mcpHeadersSet = prefs.mcpHeadersJson.trim().let { it.isNotEmpty() && it != "{}" },
            mcpDisabledToolsDisplay = disabledMcpList,
            providerManagedSearch = prefs.providerManagedSearchEnabled,
            imageDetail = prefs.imageDetail,
            streamEmitIntervalMs = prefs.streamEmitIntervalMs,
            streamEmitChars = prefs.streamEmitChars,
            contextWindowTokens = prefs.contextWindowTokens,
            keepLastTurns = prefs.keepLastTurns,
            compactStrategy = prefs.compactStrategy,
            summaryModel = prefs.summaryModel,
            sandboxLevel = prefs.sandboxLevel,
            toolMatrixDensity = prefs.toolMatrixDensityEnabled,
            toolPowerMode = prefs.toolPowerModeEnabled,
            parallelToolCalls = prefs.parallelToolCalls,
            maxAgentSteps = prefs.maxAgentSteps,
            idleSpinStopAfter = prefs.idleSpinStopAfter,
            toolResultMaxChars = prefs.toolResultMaxChars,
            shellTimeoutSeconds = (prefs.shellCommandTimeoutMs / 1000L).toInt(),
            approvalAllowThreshold = prefs.approvalAllowThreshold,
            subAgentEnabled = prefs.subAgentEnabled,
            subagentMaxDepth = prefs.subagentMaxDepth,
            subagentIdleSpinLimit = prefs.subagentIdleSpinLimit,
            asrProvider = prefs.asrProvider,
            asrLiveTranscript = prefs.asrLiveTranscript,
            baiduApiKeySet = prefs.baiduApiKey.isNotEmpty(),
            baiduSecretKeySet = prefs.baiduSecretKey.isNotEmpty(),
            matrixSpacingDp = prefs.matrixSpacingDp,
            gestureLongPress = prefs.longPressAction,
            gestureDoubleTap = prefs.doubleTapAction,
            sideKeyShort = prefs.sideKeyShortAction,
            sideKeyLong = prefs.sideKeyLongAction,
            activePromptPresetId = prefs.activePromptPresetId,
            promptPresetOptions = presetOptions,
            executionProfile = profilePolicy.selectedProfile(),
            // This is a read-only observation for the settings surfaces. It is not the
            // authority for an in-flight task; AgentRuntime pins its own snapshot at admission.
            executionProfileSnapshot = this.executionProfileSnapshot(),
            runtime = runtimeSettings(volatile),
        )
    }

    /**
     * Capture the same immutable policy view that a newly admitted run would use.
     * Settings rendering may choose not to call this on every frame; it exists as a
     * narrow observation seam and never changes the manually selected profile.
     */
    internal fun executionProfileSnapshot(): ProfileSnapshot =
        // RuntimeDependencies delegates this to the shared ProfilePolicyStore.snapshotForRun.
        runtime.profileSnapshotForRun()

    private fun capabilities(): PlatformCapabilities {
        val now = SystemClock.elapsedRealtime()
        val cached = capabilitiesCache
        if (cached != null && now - capabilitiesCacheAt < CapabilitiesTtlMs) return cached
        return PlatformCapabilities.detect(appContext).also {
            capabilitiesCache = it
            capabilitiesCacheAt = now
        }
    }

    private fun runtimeSettings(cached: VolatileSnapshotCache? = null) = RuntimeSettings(
        runtimeMode = prefs.runtimeMode,
        rootChannel = prefs.rootChannel,
        rootAvailable = runtime.privilege.status.value.rootAvailable,
        pythonState = cached?.pythonState ?: extensions.settingsState(ExtensionKind.PYTHON),
        cliState = cached?.cliState ?: extensions.settingsState(ExtensionKind.CLI),
        pythonExtensionEnabled = prefs.pythonExtensionEnabled,
        cliExtensionEnabled = prefs.cliExtensionEnabled,
        backgroundTasksEnabled = prefs.backgroundTasksEnabled,
        backgroundNotificationsAvailable = cached?.backgroundNotificationsAvailable
            ?: runtimeNotificationsAvailable(appContext),
        maxConcurrentTasks = prefs.maxConcurrentTasks,
        modelCallBudget = prefs.modelCallBudget,
        modelRepeatLimit = prefs.modelRepeatLimit,
        modelRunTimeoutSeconds = prefs.modelRunTimeoutSeconds,
    )

    /** 控制台的两个运行时事实：监听地址与服务端认可的访问码。 */
    private class ConsoleFacts(val address: String, val code: String)

    private var consoleCache: ConsoleFacts? = null
    private var consoleCacheAt = 0L

    /**
     * 读控制台的运行时事实。
     *
     * 端口读 [ConsoleServer.port]（**真正绑上的**那个，8080 被占时是 8081/8082），服务没在跑时留空；
     * 访问码走 [ConsoleTokenStore.getOrCreate]：控制台的服务端是在**第一个请求**里才懒生成码的，
     * 若这里也只读不建，用户会看见一个空白的访问码框，而服务其实早就起来了。
     *
     * **必须缓存**。这个方法挂在 [snapshot] 上，而 [snapshot] 在终端外观里是"每按一次确认键、
     * 每滚一格表冠"都会跑：`NetworkInterface` 全量枚举 + 一次 prefs `commit` 放在那条路径上，
     * 拖动时会连续枚举网卡几十次。缓存 [ConsoleFactsTtlMs] 毫秒，够让"刚启动的服务"在一秒内被看见，
     * 又不至于让滚动路径反复付这笔钱。
     */
    private fun consoleFacts(): ConsoleFacts {
        val now = SystemClock.elapsedRealtime()
        val cached = consoleCache
        if (cached != null && now - consoleCacheAt < ConsoleFactsTtlMs) return cached
        val server = ConsoleServer.peek()
        val port = if (server != null && server.isRunning) server.port else -1
        val host = if (port > 0) localIpv4() else null
        val code = runCatching { ConsoleTokenStore(appContext).getOrCreate() }
            .getOrNull()
            .orEmpty()
        return ConsoleFacts(address = if (host != null) "$host:$port" else "", code = code)
            .also {
                consoleCache = it
                consoleCacheAt = now
            }
    }

    fun applyToggle(key: SettingsKey, on: Boolean) {
        when (key) {
            SettingsKey.BACKGROUND_TASKS -> prefs.backgroundTasksEnabled = on
            SettingsKey.PYTHON_EXTENSION -> {
                if (on && !runtimeSettings().pythonReady) return
                prefs.pythonExtensionEnabled = on
            }
            SettingsKey.CLI_EXTENSION -> {
                if (on && !runtimeSettings().cliReady) return
                prefs.cliExtensionEnabled = on
            }
            SettingsKey.WIFI_ONLY -> prefs.wifiOnlyRequests = on
            SettingsKey.MCP_ENABLED -> prefs.isMcpEnabled = on
            SettingsKey.DEFAULT_THINKING -> prefs.defaultThinkingEnabled = on
            SettingsKey.THOUGHT_CHAIN -> prefs.showThoughtChain = on
            SettingsKey.AUTO_EXPAND_THOUGHT -> prefs.autoExpandThought = on
            SettingsKey.FOLD_THOUGHT -> prefs.foldThought = on
            SettingsKey.FOLLOW_REPLY -> prefs.followReply = on
            SettingsKey.VISION_ENABLED -> prefs.visionEnabled = on
            SettingsKey.STREAM -> prefs.streamMode = on
            SettingsKey.AUTO_COMPRESS -> prefs.autoCompressContext = on
            SettingsKey.TOOL_DEVICE_STATUS -> prefs.toolDeviceStatusEnabled = on
            SettingsKey.TOOL_VIBRATE -> prefs.toolVibrateEnabled = on
            SettingsKey.TOOL_WEATHER -> prefs.toolWeatherEnabled = on
            SettingsKey.TOOL_WEB_SEARCH -> prefs.toolWebSearchEnabled = on
            SettingsKey.TOOL_PERSONAL -> prefs.toolPersonalEnabled = on
            SettingsKey.TOOL_PLANNING -> prefs.toolPlanningEnabled = on
            SettingsKey.TOOL_WORKSPACE -> prefs.toolWorkspaceEnabled = on
            SettingsKey.TOOL_MONITOR -> prefs.toolMonitorEnabled = on
            SettingsKey.TOOL_CLOCK -> prefs.toolClockEnabled = on
            SettingsKey.TOOL_CALENDAR -> prefs.toolCalendarEnabled = on
            SettingsKey.ASR -> prefs.asrEnabled = on
            SettingsKey.AUTO_SPEAK -> prefs.autoSpeakReplies = on
            SettingsKey.HAPTICS -> prefs.hapticsEnabled = on
            SettingsKey.ANIMATIONS -> prefs.animationsEnabled = on
            SettingsKey.COMPACT -> prefs.compactMode = on
            SettingsKey.MEMORY_ENABLED -> prefs.memoryEnabled = on
            SettingsKey.PROVIDER_SEARCH -> prefs.providerManagedSearchEnabled = on
            SettingsKey.TOOL_MATRIX_DENSITY -> prefs.toolMatrixDensityEnabled = on
            SettingsKey.TOOL_POWER_MODE -> prefs.toolPowerModeEnabled = on
            SettingsKey.PARALLEL_TOOL_CALLS -> prefs.parallelToolCalls = on
            SettingsKey.SUBAGENT_ENABLED -> prefs.subAgentEnabled = on
            SettingsKey.ASR_LIVE_TRANSCRIPT -> prefs.asrLiveTranscript = on
            // 其余键不是开关：调用方按控件类型分发，走到这里说明键与控件不一致
            else -> return
        }
        invalidateVolatileAndBump()
        if (key == SettingsKey.BACKGROUND_TASKS) {
            runtime.reconcileTaskHost()
        }
    }

    fun applyNumber(key: SettingsKey, value: Float) {
        when (key) {
            SettingsKey.MAX_CONCURRENT_TASKS -> prefs.maxConcurrentTasks = value.roundToInt()
            SettingsKey.MODEL_CALL_BUDGET -> prefs.modelCallBudget = value.roundToInt()
            SettingsKey.MODEL_REPEAT_LIMIT -> prefs.modelRepeatLimit = value.roundToInt()
            SettingsKey.MODEL_RUN_TIMEOUT_SECONDS -> prefs.modelRunTimeoutSeconds = value.roundToInt()
            SettingsKey.TIMEOUT -> prefs.requestTimeoutSeconds = value.roundToInt()
            SettingsKey.BAR_HIDE_SECONDS -> prefs.bottomBarAutoHideMs = value.roundToInt() * 1000L
            SettingsKey.REQUEST_RETRIES -> prefs.requestRetries = value.roundToInt()
            SettingsKey.TEMPERATURE -> prefs.temperature = value
            SettingsKey.TOP_P -> prefs.samplingTopP = value
            SettingsKey.MAX_OUTPUT -> prefs.maxOutputTokens = value.roundToInt()
            SettingsKey.CONTEXT_TURNS -> prefs.maxContextTurns = value.roundToInt()
            SettingsKey.COMPRESS_THRESHOLD -> prefs.historyCompressThreshold = value
            SettingsKey.TTS_RATE -> prefs.ttsSpeechRate = value
            SettingsKey.TTS_VOLUME -> prefs.ttsVolume = value
            SettingsKey.ROTARY_GAIN -> prefs.rotaryScrollGain = value
            SettingsKey.HAPTIC_STRENGTH -> prefs.hapticStrength = value
            SettingsKey.RETRY_BACKOFF_MS -> prefs.retryBackoffMs = value.roundToInt()
            SettingsKey.NET_DIAG_TIMEOUT_MS -> prefs.netDiagTimeoutMs = value.roundToInt()
            SettingsKey.MCP_MAX_TOOL_PAGES -> prefs.mcpMaxToolPages = value.roundToInt()
            SettingsKey.STREAM_EMIT_INTERVAL_MS -> prefs.streamEmitIntervalMs = value.roundToInt()
            SettingsKey.STREAM_EMIT_CHARS -> prefs.streamEmitChars = value.roundToInt()
            SettingsKey.KEEP_LAST_TURNS -> prefs.keepLastTurns = value.roundToInt()
            SettingsKey.MAX_AGENT_STEPS -> prefs.maxAgentSteps = value.roundToInt()
            SettingsKey.IDLE_SPIN_STOP_AFTER -> prefs.idleSpinStopAfter = value.roundToInt()
            SettingsKey.TOOL_RESULT_MAX_CHARS -> prefs.toolResultMaxChars = value.roundToInt()
            SettingsKey.SHELL_TIMEOUT_SECONDS ->
                prefs.shellCommandTimeoutMs = (value.roundToInt().coerceIn(5, 120) * 1000L)
            SettingsKey.APPROVAL_ALLOW_THRESHOLD -> prefs.approvalAllowThreshold = value
            SettingsKey.SUBAGENT_MAX_DEPTH -> prefs.subagentMaxDepth = value.roundToInt()
            SettingsKey.SUBAGENT_IDLE_SPIN_LIMIT -> prefs.subagentIdleSpinLimit = value.roundToInt()
            SettingsKey.MATRIX_SPACING_DP -> prefs.matrixSpacingDp = value.coerceIn(4f, 32f)
            else -> return
        }
        // 数值表冠调节不改变记忆/供应商档案/扩展状态；仅当没有并发外部 bump 时保留缓存版本号。
        val beforeBus = SettingsChangeBus.revision.value
        val previous = volatileCache
        SettingsChangeBus.bump()
        val afterBus = SettingsChangeBus.revision.value
        if (previous != null && previous.busRevision == beforeBus && afterBus == beforeBus + 1L) {
            volatileCache = previous.copy(busRevision = afterBus)
        }
    }

    /**
     * 文本写入。
     *
     * `API_KEY` 存的是用户这次输入的原文；界面上永远不会把原文读回（见 [SettingsValues.apiKeySet]）。
     */
    fun applyText(key: SettingsKey, text: String) {
        when (key) {
            SettingsKey.BASE_URL -> prefs.baseUrl = text.trim()
            SettingsKey.API_KEY -> prefs.apiKey = text.trim()
            SettingsKey.MODEL_ALIAS, SettingsKey.MODEL_EFFORT_VALUE -> {
                if (validateSettingText(key, text) != null) return
                val id = prefs.modelName.trim()
                val config = ModelConfigCodec.decode(prefs.modelConfigsJson).findById(id) ?: ModelConfig(id)
                val next = if (key == SettingsKey.MODEL_ALIAS) {
                    config.copy(displayName = text.trim().ifEmpty { id })
                } else {
                    config.copy(customReasoningEffort = ModelConfigCodec.customEffort(text))
                }
                saveModelConfig(next)
                return
            }
            SettingsKey.MCP_ENDPOINT -> prefs.mcpEndpoint = text.trim()
            SettingsKey.PROXY_URL -> prefs.proxyUrl = text.trim()
            SettingsKey.CUSTOM_HEADERS -> {
                val json = parseHeadersInput(text) ?: return
                prefs.customHeadersJson = json
            }
            SettingsKey.MCP_HEADERS -> {
                val json = parseHeadersInput(text) ?: return
                prefs.mcpHeadersJson = json
            }
            SettingsKey.MCP_DISABLED_TOOLS -> {
                prefs.mcpDisabledToolsJson = parseDisabledToolsInput(text)
            }
            SettingsKey.SUMMARY_MODEL -> {
                if (validateSettingText(key, text) != null) return
                prefs.summaryModel = text.trim()
            }
            SettingsKey.BAIDU_API_KEY -> prefs.baiduApiKey = text.trim()
            SettingsKey.BAIDU_SECRET_KEY -> prefs.baiduSecretKey = text.trim()
            // 系统提示词保留原样（首尾空白是用户排版的一部分），只拒空白串
            SettingsKey.SYSTEM_PROMPT -> prefs.customSystemPrompt = if (text.isBlank()) "" else text
            else -> return
        }
        invalidateVolatileAndBump()
    }

    fun applyChoice(key: SettingsKey, value: String) {
        when (key) {
            SettingsKey.EXECUTION_PROFILE -> {
                val selected = value.trim().uppercase()
                val profile = ExecutionProfile.entries.firstOrNull { it.storageId == selected } ?: return
                if (!profilePolicy.selectProfile(profile)) return
            }
            SettingsKey.ROOT_CHANNEL -> {
                val channel = RootChannel.entries.firstOrNull { it.name == value } ?: return
                prefs.rootChannel = channel
                if (channel == RootChannel.OFF) {
                    prefs.runtimeMode = RuntimeMode.STANDARD
                    prefs.cliExtensionEnabled = false
                    prefs.pythonExtensionEnabled = false
                }
                runtime.privilege.refreshAsync()
            }
            SettingsKey.RUNTIME_MODE -> {
                val mode = RuntimeMode.entries.firstOrNull { it.name == value } ?: return
                val state = runtimeSettings()
                if (mode == RuntimeMode.DETACHED && !(state.cliReady && state.cliExtensionEnabled)) return
                prefs.runtimeMode = mode
            }
            SettingsKey.PROVIDER_PROFILE -> {
                applyProviderProfile(value)
                return
            }
            SettingsKey.SECURITY_MODE -> prefs.securityMode =
                com.example.myapplication.agent.contract.SecurityMode.entries.firstOrNull { it.name == value } ?: return
            SettingsKey.APPROVAL_POLICY -> prefs.toolApprovalPolicy =
                com.example.myapplication.agent.ToolApprovalPolicy.entries.firstOrNull {
                    it.storageKey == value
                } ?: return
            SettingsKey.MODEL -> prefs.modelName = value
            SettingsKey.MODEL_PROTOCOL -> {
                val id = prefs.modelName.trim()
                if (id.isEmpty()) return
                val existing = ModelConfigCodec.decode(prefs.modelConfigsJson).findById(id) ?: ModelConfig(id)
                saveModelConfig(existing.copy(protocol = ModelConfigCodec.parseProtocol(value)))
                return
            }
            SettingsKey.REASONING_EFFORT -> prefs.reasoningEffort = ReasoningEffort.fromStored(value).name
            SettingsKey.REPLY_STYLE -> prefs.replyStyle = ReplyStyle.fromStored(value).storageKey
            SettingsKey.TTS_QUEUE -> prefs.ttsQueueMode = TtsQueueMode.fromStorage(value)
            SettingsKey.TTS_INTERRUPT -> prefs.ttsInterruptMode = TtsInterruptMode.fromStorage(value)
            // 时间制式存枚举名：网页控制台与终端循环器传进来的都是同一个名字
            SettingsKey.CLOCK_FORMAT -> prefs.clockFormat = ClockFormat.fromStorage(value)
            // 会话保留天数存天数本身（"0"/"7"/"30"/"90"）；不在四档里的值退回"不清理"
            SettingsKey.SESSION_RETENTION_DAYS ->
                prefs.sessionRetentionDays = SessionRetention.fromStorage(value).days
            SettingsKey.IMAGE_DETAIL -> {
                val detail = value.trim().lowercase()
                if (detail !in listOf("auto", "low", "high")) return
                prefs.imageDetail = detail
            }
            SettingsKey.CONTEXT_WINDOW_TOKENS -> {
                val tokens = value.trim().toIntOrNull() ?: return
                prefs.contextWindowTokens = tokens
            }
            SettingsKey.COMPACT_STRATEGY -> {
                val strategy = value.trim().lowercase()
                if (strategy != "summary" && strategy != "trim") return
                prefs.compactStrategy = strategy
            }
            SettingsKey.SANDBOX_LEVEL ->
                prefs.sandboxLevel = SandboxLevel.fromStorage(value)
            SettingsKey.ASR_PROVIDER -> {
                val provider = value.trim().uppercase()
                if (provider != "SYSTEM" && provider != "BAIDU") return
                prefs.asrProvider = provider
            }
            SettingsKey.GESTURE_LONG_PRESS -> prefs.longPressAction = GestureAction.fromStorage(value)
            SettingsKey.GESTURE_DOUBLE_TAP -> prefs.doubleTapAction = GestureAction.fromStorage(value)
            SettingsKey.SIDE_KEY_SHORT -> prefs.sideKeyShortAction = GestureAction.fromStorage(value)
            SettingsKey.SIDE_KEY_LONG -> prefs.sideKeyLongAction = GestureAction.fromStorage(value)
            SettingsKey.ACTIVE_PROMPT_PRESET -> {
                val presetId = value.trim()
                // Empty is an explicit clear. Any non-empty value must refer to the
                // current persisted catalog; otherwise a stale console/UI choice could
                // silently replace a valid active preset.
                if (presetId.isNotEmpty() &&
                    PromptPresetPolicy.listPresets(prefs.promptPresetsJson).none { it.first == presetId }
                ) return
                prefs.activePromptPresetId = presetId
            }
            SettingsKey.STYLE -> {
                val style = SettingsStyle.fromStorage(value)
                // 走外观层而不是直接写仓库：WearAppearance 是运行时镜像，不跟着写就会停在旧风格
                applySettingsStyle(appContext, style)
            }
            SettingsKey.FONT_SCALE -> {
                val tier = FontScaleTier.values()
                    .firstOrNull { it.name.equals(value.trim(), ignoreCase = true) }
                    ?: FontScaleTier.STANDARD
                applyFontScaleTier(appContext, tier)
            }
            SettingsKey.ACCENT_PRESET -> {
                val normalized = value.trim().uppercase()
                if (normalized == MONET_PRESET) {
                    applyMonetAccent(appContext)
                } else if (normalized == MONO_PRESET) {
                    clearAccentOverride(appContext)
                } else {
                    val preset = AccentPreset.values().firstOrNull { it.name == normalized } ?: return
                    applyAccentPreset(appContext, preset)
                }
            }
            else -> return
        }
        invalidateVolatileAndBump()
    }

    /** 选项循环到下一个（终端用确认键循环，M3E 用选项子页直接选）。 */
    fun nextChoice(key: SettingsKey, control: SettingControl.Choice): String {
        val at = control.options.indexOfFirst { it.value == control.current }
        val size = control.options.size
        if (size == 0) return control.current
        return control.options[((at + 1).mod(size))].value
    }

    /** 保存单模型能力与参数覆盖到 `modelConfigsJson`。 */
    fun saveModelConfig(config: ModelConfig) {
        val id = config.id.trim()
        if (id.isEmpty()) return
        val book = ModelConfigCodec.decode(prefs.modelConfigsJson)
        val next = book.upsert(config.copy(id = id))
        prefs.modelConfigsJson = ModelConfigCodec.encode(next)
        invalidateVolatileAndBump()
    }

    /** 按面板快照保存单模型调校结果（保留未在面板展示的高级字段）。 */
    fun saveModelConfig(tuning: SettingControl.ModelTuning) {
        val id = tuning.modelId.trim()
        if (id.isEmpty()) return
        val existing = ModelConfigCodec.decode(prefs.modelConfigsJson).findById(id)
        val merged = (existing ?: ModelConfig(id = id)).copy(
            id = id,
            supportsToolCall = tuning.supportsToolCall,
            supportsVision = tuning.supportsVision,
            supportsThinking = tuning.supportsThinking,
            reasoningEffortOverride = tuning.effort,
            temperatureOverride = tuning.tempOverride?.toDouble(),
            topPOverride = tuning.topPOverride?.toDouble(),
        )
        saveModelConfig(merged)
    }

    /** 保存或重置当前激活模型的单模型温度 / Top-P 覆盖值；传 null 表示跟随全局设置。 */
    fun saveModelNumberOverride(key: SettingsKey, value: Float?, modelId: String = prefs.modelName) {
        val id = modelId.trim()
        if (id.isEmpty()) return
        val existing = ModelConfigCodec.decode(prefs.modelConfigsJson).findById(id) ?: ModelConfig(id = id)
        val merged = when (key) {
            SettingsKey.TEMPERATURE -> existing.copy(temperatureOverride = value?.toDouble())
            SettingsKey.TOP_P -> existing.copy(topPOverride = value?.toDouble())
            else -> return
        }
        saveModelConfig(merged)
    }

    /** 追加自定义模型 ID 并与现有列表合并去重（忽略空白与大小写重复）。 */
    fun addCustomModel(modelId: String): Boolean {
        val trimmed = modelId.trim()
        if (trimmed.isEmpty()) return false
        val existing = ModelCatalog
            .entriesFromCache(prefs.cachedRemoteModels, prefs.modelCatalogFromRemote)
            .map { it.id }
        if (existing.any { it.equals(trimmed, ignoreCase = true) }) return false
        prefs.cachedRemoteModels = (existing + trimmed).joinToString(",")
        invalidateVolatileAndBump()
        return true
    }

    /** 从当前配置的接口拉取远端模型列表并刷新缓存与远端来源标记。 */
    internal suspend fun fetchRemoteModels(
        fetcher: ModelCatalogFetcher? = null,
    ): ModelFetchOutcome {
        val resolvedFetcher = fetcher ?: ModelCatalogFetcher(
            wifiAllowedSource = {
                !prefs.wifiOnlyRequests || com.example.myapplication.agent.net.NetworkGate.hasWifiNetwork(appContext)
            },
            proxyUrlSource = { com.example.myapplication.agent.activeProxyUrl(prefs) },
            customHeadersSource = { com.example.myapplication.agent.mergedCustomHeaders(prefs) },
        )
        val outcome = resolvedFetcher.fetch(prefs.baseUrl, prefs.apiKey)
        when (outcome) {
            is ModelFetchOutcome.Success -> {
                val merged = ModelCatalog.merge(outcome.modelIds, emptyList()).map { it.id }
                if (outcome.modelEntries.isNotEmpty()) {
                    val current = ModelConfigCodec.decode(prefs.modelConfigsJson)
                    val updated = mergeFetchedCapabilities(current, outcome.modelEntries)
                    if (updated != current) prefs.modelConfigsJson = ModelConfigCodec.encode(updated)
                }
                prefs.cachedRemoteModels = merged.joinToString(",")
                prefs.modelCatalogFromRemote = true
                lastFetchStatus = "${merged.size} (${outcome.latencyMs}ms)"
                invalidateVolatileAndBump()
            }
            is ModelFetchOutcome.Failure -> {
                val reasonText = if (outcome.reason == ModelFetchFailure.HTTP) {
                    appContext.getString(
                        ModelCatalog.errorTextRes(outcome.reason),
                        outcome.statusCode?.toString() ?: "?",
                    )
                } else {
                    appContext.getString(ModelCatalog.errorTextRes(outcome.reason))
                }
                lastFetchStatus = if (outcome.statusCode != null && outcome.reason != ModelFetchFailure.HTTP) {
                    "$reasonText (${outcome.statusCode})"
                } else {
                    reasonText
                }
            }
        }
        return outcome
    }

    /**
     * 导出诊断摘要到应用私有目录，返回写入文件的绝对路径；失败返回空串。
     *
     * 只做「拼摘要 + 落盘」，不做任何有权限要求的采集：不读 logcat（要 READ_LOGS）、
     * 不抓外部存储、不上传。最近日志段目前是占位（见 [DiagnosticFacts.recentLogLines]）。
     * 状态回执写进 [lastDiagStatus]，两套外观都从快照里读同一份，不各自记。
     */
    fun exportDiagnostics(now: Long = System.currentTimeMillis()): String {
        val path = writeDiagnosticExport(
            context = appContext,
            report = buildDiagnosticReport(diagnosticFacts()),
            now = now,
        ).orEmpty()
        lastDiagStatus = if (path.isEmpty()) {
            appContext.getString(R.string.settings_diag_export_failed)
        } else {
            path.substringAfterLast('/')
        }
        return path
    }

    /**
     * 现取诊断摘要需要的事实。内存取的是**本进程堆**上限与已用量，不是设备总内存：
     * 上限用 Runtime.maxMemory()，已用用 totalMemory - freeMemory（前者会随 GC 缩水，不能当上限）。
     */
    private fun diagnosticFacts(): DiagnosticFacts {
        val runtime = Runtime.getRuntime()
        val bytesPerMb = 1024L * 1024L
        return DiagnosticFacts(
            versionName = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE,
            deviceModel = listOf(Build.MANUFACTURER, Build.MODEL)
                .filter { it.isNotBlank() }
                .joinToString(" "),
            sdkInt = Build.VERSION.SDK_INT,
            heapMaxMb = runtime.maxMemory() / bytesPerMb,
            heapUsedMb = (runtime.totalMemory() - runtime.freeMemory()) / bytesPerMb,
            modelName = prefs.modelName,
            recentLogLines = DiagnosticLogBuffer.recentLines(DIAG_LOG_TAIL_LIMIT),
        )
    }

    /**
     * 重看新手引导：把"已看过"置回 false 并 bump 版本号，主界面收到后切回引导页。
     *
     * 只改这一个开关：引导页原本只在首启渲染，看完就永久消失，
     * 想再看一次只能清应用数据（会连连接配置一起清掉）。返回是否已置回。
     */
    fun replayOnboarding(): Boolean {
        if (prefs.hasCompletedOnboarding) prefs.hasWatchedIntro = true
        prefs.hasCompletedOnboarding = false
        SettingsChangeBus.bump()
        return !prefs.hasCompletedOnboarding
    }

    /** 一键套用供应商档案（Base URL / API Key / Model / Protocol）。 */
    fun applyProviderProfile(profileId: String): Boolean {
        val profile = prefs.providerProfiles().profiles.firstOrNull { it.id == profileId } ?: return false
        prefs.applyProviderProfile(profileId) ?: return false
        val targetModel = profile.modelName.trim()
        if (targetModel.isNotEmpty()) {
            val mappedProtocol = ModelConfigCodec.parseProtocol(profile.apiProtocol)
            val book = ModelConfigCodec.decode(prefs.modelConfigsJson)
            val existing = book.findById(targetModel)
            if (existing != null || mappedProtocol != ApiProtocol.OPENAI_CHAT) {
                val updated = (existing ?: ModelConfig(id = targetModel)).copy(
                    id = targetModel,
                    protocol = mappedProtocol,
                )
                prefs.modelConfigsJson = ModelConfigCodec.encode(book.upsert(updated))
            }
        }
        invalidateVolatileAndBump()
        return true
    }

    /** 将当前生效的 Base URL / API Key / Model 保存为一条新的供应商档案并激活。 */
    fun createProviderProfileFromCurrent(name: String): Boolean {
        val before = prefs.providerProfiles().profiles.size
        val next = prefs.createProviderProfileFromCurrent(name)
        if (next.profiles.size <= before) return false
        invalidateVolatileAndBump()
        return true
    }

    /** 删除指定 id 的供应商档案。 */
    fun deleteProviderProfile(profileId: String): Boolean {
        val before = prefs.providerProfiles().profiles.size
        val next = prefs.deleteProviderProfile(profileId)
        if (next.profiles.size >= before) return false
        invalidateVolatileAndBump()
        return true
    }

    /** 读取全部结构化长期记忆条目。 */
    fun listMemoryEntries(): List<MemoryEntry> = runtime.memory.listEntries()

    /** 新增一条长期记忆条目。 */
    fun addMemoryEntry(content: String): MemoryEntry? {
        val created = runtime.memory.addEntry(
            rawText = content,
            maxFacts = AgentPreferences.MAX_MEMORY_FACTS,
            maxLength = prefs.memoryMaxFactLength,
        )
        if (created != null) invalidateVolatileAndBump()
        return created
    }

    /** 删除指定 id 的长期记忆条目。 */
    fun deleteMemoryEntry(id: String): Boolean {
        val removed = runtime.memory.deleteEntry(id)
        if (removed) invalidateVolatileAndBump()
        return removed
    }

    /** 一键运行 9 项网络自检并刷新状态摘要（供 M3E 与终端共用）。 */
    suspend fun runNetworkDiagnostics(): String = try {
        val results = NetworkDiagnostics(
            context = appContext,
            baseUrl = { prefs.baseUrl },
            timeouts = DiagnosticTimeouts.of(prefs.netDiagTimeoutMs),
        ).run()
        val (issues, line) = DiagnosticSummaryFormatter.summarize(results)
        NetworkDiagnosisStore(appContext).save(issues, System.currentTimeMillis())
        val label = if (issues == 0) {
            appContext.getString(R.string.settings_net_diag_ok, results.size)
        } else {
            appContext.getString(R.string.settings_net_diag_issues, issues, results.size)
        }
        lastNetDiagStatus = label
        "$label\n$line"
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Throwable) {
        val failed = appContext.getString(R.string.settings_net_diag_failed)
        lastNetDiagStatus = failed
        failed
    }

    /** 仅清空长期记忆内容，保留接口/密钥/模型等全部连接与偏好设置。 */
    fun clearOnlyMemory() {
        runtime.memory.clearLongTermMemory()
        invalidateVolatileAndBump()
    }
}

private const val MONO_PRESET = "MONO"
private const val MONET_PRESET = "MONET"
private const val CapabilitiesTtlMs = 5_000L

/** 控制台事实的缓存时长：够让刚启动的服务一秒内被看见，又不让滚动路径反复枚举网卡。 */
private const val ConsoleFactsTtlMs = 1_000L

/**
 * 本机第一个非回环、站点内 IPv4。
 *
 * 不走 `WifiManager`：`ACCESS_NETWORK_STATE` 本来就在清单里，权限不是理由；理由是这台设备
 * 还可能走热点或 USB 网段，`WifiManager` 只认 WiFi 那一种传输。
 * 取不到时返回 null —— 调用方据此把地址留空，而不是填 `0.0.0.0` 让用户拿去浏览器里试。
 */
internal fun localIpv4(): String? = try {
    NetworkInterface.getNetworkInterfaces()
        ?.asSequence()
        ?.filter { it.isUp && !it.isLoopback }
        ?.flatMap { it.inetAddresses.asSequence() }
        ?.filterIsInstance<Inet4Address>()
        ?.firstOrNull { it.isSiteLocalAddress }
        ?.hostAddress
} catch (_: Throwable) {
    null
}

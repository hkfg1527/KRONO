package com.example.myapplication.presentation.ui.settings

import androidx.annotation.StringRes
import com.example.myapplication.R
import com.example.myapplication.agent.AgentLoopPolicy
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ApiProtocol
import com.example.myapplication.agent.GestureAction
import com.example.myapplication.agent.ReasoningEffort
import com.example.myapplication.agent.ModelConfigCodec
import com.example.myapplication.agent.ReplyStyle
import com.example.myapplication.agent.RootChannel
import com.example.myapplication.agent.RuntimeMode
import com.example.myapplication.agent.SandboxLevel
import com.example.myapplication.agent.ShellPolicy
import com.example.myapplication.agent.StepBudgetGate
import com.example.myapplication.agent.SubAgentPolicy
import com.example.myapplication.agent.TtsQueueMode
import com.example.myapplication.agent.profile.ExecutionProfile
import com.example.myapplication.agent.profile.ProfileAdmissionMode
import com.example.myapplication.agent.profile.ProfileAdmissionReason
import com.example.myapplication.agent.profile.ProfileSnapshot
import com.example.myapplication.agent.net.DiagnosticTimeouts
import com.example.myapplication.agent.net.NetworkDiagnostics
import com.example.myapplication.agent.net.NetworkGate
import com.example.myapplication.agent.remote.ConsoleJson
import com.example.myapplication.agent.remote.ConsoleToken
import com.example.myapplication.appearance.SettingsStyle
import com.example.myapplication.presentation.ui.StreamingThrottle
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 设置行控件形态。
 *
 * 这层存在的唯一理由：**两套外观共用同一份数据**。M3E 把它渲染成官方卡片 + 详情页
 * （`Slider` / 选项列表 / 输入页），终端把它渲染成 `[ ON ]` / 字符条。数据、取值范围、校验、
 * 写回点都在这里，两套外壳只负责画。
 */
sealed interface SettingControl {

    /** 开关。 */
    data class Toggle(val on: Boolean) : SettingControl

    /**
     * 数值项（步进，不是自由滑轨）。
     *
     * 官方 Wear `Slider` 本身就是步进器（0.0.0.282 拆 aar 定案：类里连 `pointerInput` 都没有），
     * 所以这里直接按"一格 = [step]"定义语义，两套外壳都用同一个步进函数 [stepNumber]。
     */
    data class Number(
        val value: Float,
        val min: Float,
        val max: Float,
        val step: Float,
        /** 小数位数；渲染时去掉末尾多余的 0（0.70 → 0.7，1.00 → 1）。 */
        val decimals: Int,
        /** 单位文案（如「秒」）；null = 纯数字。 */
        @StringRes val unitRes: Int? = null,
        /**
         * 真值是 0..1 的比值、但界面上按百分数显示。
         *
         * 压缩阈值与播报音量存的都是比例（0.65 = 65%）：直接拼个 `%` 会显示成「0.65%」，
         * 量纲差 100 倍。换算只在这里做一次，取值为真值时永远不被 `*100` 污染。
         */
        val percent: Boolean = false,
        /** 用于手指连续输入的控件；表冠仍按 [step] 离散调节。 */
        val continuous: Boolean = false,
    ) : SettingControl {

        /** 区间内的档数（两端之间的中间档）：`Slider` 的 `steps` 就是这个数。 */
        val intervals: Int get() = ((max - min) / step).roundToInt()
    }

    /**
     * 文本项。
     *
     * **没有"原文"字段** —— [display] 只放掩码或占位说明，密钥类内容结构上就不可能出现在这里。
     * 编辑时输入页从空值开始（见 `M3ETextPage` / `TerminalTextEditor`），因此"掩码回显被写回"
     * 这类事故没有入口。
     */
    data class Text(val display: String, val secret: Boolean) : SettingControl

    /**
     * 只读信息项（网页控制台的访问方式：地址 + 访问码 + 可复制的完整串）。
     *
     * 它**不落在任何偏好上** —— 三个值全是运行时事实（本机 IP、真正绑上的端口、访问码），
     * 由 `SettingsStore` 现取。之所以不复用 [Text]：`Text` 有编辑页和写回路径，
     * 而这一项只能看和复制；复用就得在两套外壳里各加一条例外。
     *
     * 三个字段都可能为空，且各表达一件确定的事，不是同一种状态的三种写法：
     * - [address] 空 = 服务没在跑（不许编一个端口出来）；
     * - [code] 空 = 读不出访问码（prefs 不可写 —— `getOrCreate` 正常时一定给得出 4 位）；
     * - [copyText] 空 = 上面任一为空，拼不出能用的地址 —— 界面就不给复制动作。
     */
    data class Info(
        val code: String,
        val address: String,
        val copyText: String,
    ) : SettingControl

    /** 选项项（当前值 + 候选）。 */
    data class Choice(val current: String, val options: List<ChoiceOption>) : SettingControl

    /** 单模型能力与采样参数覆盖。 */
    data class ModelTuning(
        val modelId: String,
        val supportsToolCall: Boolean,
        val supportsVision: Boolean,
        val supportsThinking: Boolean,
        val effort: ReasoningEffort,
        val tempOverride: Float?,
        val topPOverride: Float?,
    ) : SettingControl

    /** 触发型动作行（如拉取远端模型列表）。 */
    data class Action(val actionId: String, val statusLabel: String) : SettingControl

    /** 长期记忆条目管理入口。 */
    data class MemoryList(val count: Int) : SettingControl
}

/** 选项：值是真存储值，标签优先用资源，其次用动态文案，都没有直接用值本身。 */
data class ChoiceOption(
    val value: String,
    @StringRes val labelRes: Int? = null,
    val label: String? = null,
)

/**
 * 一行的存储键。名字与 `AgentPreferences` 的字段一一对应，终端要按行显示键名。
 *
 * 顺序即界面顺序（按分区连续），两套外壳都不许重排 —— 同一块表盘上换了外观就换位置，
 * 是最难适应的那种改动。
 */
enum class SettingsKey {
    PROVIDER_PROFILE,
    BASE_URL,
    API_KEY,
    MODEL,
    MODEL_ALIAS,
    MODEL_EFFORT_VALUE,
    MODEL_PROTOCOL,
    FETCH_MODELS,
    MODEL_CONFIG,
    TIMEOUT,
    REQUEST_RETRIES,
    WIFI_ONLY,
    RETRY_BACKOFF_MS,
    PROXY_URL,
    CUSTOM_HEADERS,
    STREAM,
    STREAM_EMIT_INTERVAL_MS,
    STREAM_EMIT_CHARS,

    MODEL_REVIEW_OPEN,
    TEMPERATURE,
    TOP_P,
    MAX_OUTPUT,
    REASONING_EFFORT,
    REPLY_STYLE,
    DEFAULT_THINKING,
    THOUGHT_CHAIN,
    AUTO_EXPAND_THOUGHT,
    FOLD_THOUGHT,
    VISION_ENABLED,
    PROVIDER_SEARCH,
    IMAGE_DETAIL,
    ACTIVE_PROMPT_PRESET,
    SYSTEM_PROMPT,

    CONSOLE,

    SECURITY_MODE,
    APPROVAL_POLICY,
    SANDBOX_LEVEL,
    TOOL_WORKSPACE,
    TOOL_MONITOR,
    TOOL_DEVICE_STATUS,
    TOOL_VIBRATE,
    TOOL_WEATHER,
    TOOL_WEB_SEARCH,
    TOOL_MATRIX_DENSITY,
    TOOL_POWER_MODE,
    PARALLEL_TOOL_CALLS,
    MAX_AGENT_STEPS,
    IDLE_SPIN_STOP_AFTER,
    TOOL_RESULT_MAX_CHARS,
    SHELL_TIMEOUT_SECONDS,
    APPROVAL_ALLOW_THRESHOLD,
    SUBAGENT_ENABLED,
    SUBAGENT_MAX_DEPTH,
    SUBAGENT_IDLE_SPIN_LIMIT,

    REMINDERS_MANAGE,
    TOOL_PERSONAL,
    TOOL_PLANNING,
    TOOL_CLOCK,
    TOOL_CALENDAR,

    MCP_ENABLED,
    MCP_ENDPOINT,
    MCP_MAX_TOOL_PAGES,
    MCP_HEADERS,
    MCP_DISABLED_TOOLS,
    EXTENSIONS_OPEN,
    PYTHON_EXTENSION,
    CLI_EXTENSION,

    MEMORY_ENABLED,
    MEMORY_MANAGE,
    CONTEXT_TURNS,
    FOLLOW_REPLY,
    AUTO_COMPRESS,
    COMPRESS_THRESHOLD,
    CONTEXT_WINDOW_TOKENS,
    KEEP_LAST_TURNS,
    COMPACT_STRATEGY,
    SUMMARY_MODEL,
    SESSION_RETENTION_DAYS,
    LEGACY_HISTORY_MIGRATION,

    /** 手动选择的执行档位；所有新任务在入场时捕获不可变 ProfileSnapshot。 */
    EXECUTION_PROFILE,
    RUNTIME_MODE,
    ROOT_CHANNEL,
    BACKGROUND_TASKS,
    MAX_CONCURRENT_TASKS,
    MODEL_CALL_BUDGET,
    MODEL_REPEAT_LIMIT,
    MODEL_RUN_TIMEOUT_SECONDS,
    PROACTIVE_PROFILE,
    CURRENT_CAPABILITIES,
    LOCAL_TASK_DETAILS,
    OWNER_ARTIFACTS,

    ASR,
    ASR_PROVIDER,
    ASR_LIVE_TRANSCRIPT,
    BAIDU_API_KEY,
    BAIDU_SECRET_KEY,
    AUTO_SPEAK,
    TTS_RATE,
    TTS_VOLUME,
    TTS_QUEUE,
    TTS_INTERRUPT,

    STYLE,
    FONT_SCALE,
    ACCENT_PRESET,
    MATRIX_SPACING_DP,
    ROTARY_GAIN,
    HAPTICS,
    HAPTIC_STRENGTH,
    ANIMATIONS,
    COMPACT,
    BAR_HIDE_SECONDS,
    CLOCK_FORMAT,
    GESTURE_LONG_PRESS,
    GESTURE_DOUBLE_TAP,
    SIDE_KEY_SHORT,
    SIDE_KEY_LONG,

    NET_DIAG,
    NET_DIAG_TIMEOUT_MS,
    DIAG_EXPORT,
    LOCAL_PTY_OPEN,

    ONBOARDING_REPLAY,
    ABOUT,
}

/**
 * 一行。
 *
 * [enabled] 只表达"这一行现在有没有意义"（MCP 关掉时地址行不可编辑），
 * 不表达"这个设置项存不存在" —— 两套外壳都必须把不可用的行画出来，不能藏。
 */
data class SettingItem(
    val key: SettingsKey,
    @StringRes val titleRes: Int,
    @StringRes val summaryRes: Int? = null,
    val control: SettingControl,
    val enabled: Boolean = true,
    /** Optional read-only metadata; renderers must not use it as an in-flight run policy. */
    val profileSnapshotPresentation: ProfileSnapshotPresentation? = null,
)

/** 分区标识：子页路由用它，不用下标（下标会随分区增减而错位）。 */
enum class SettingsSectionId(@StringRes val titleRes: Int) {
    CONNECTION(R.string.settings_section_connection),
    MODELS_AGENT(R.string.settings_section_models_agent),
    CONSOLE(R.string.settings_section_console),
    TOOLS(R.string.settings_section_tools),
    REMINDERS(R.string.settings_section_reminders),
    MCP(R.string.settings_section_mcp),
    CONTEXT(R.string.settings_section_context),
    RUNTIME(R.string.settings_section_runtime),
    VOICE(R.string.settings_section_voice),
    APPEARANCE(R.string.settings_section_appearance),
    DIAGNOSTICS(R.string.settings_section_diagnostics),
    ABOUT(R.string.settings_section_about),
}

/** 一个分区。整页 = 一张分区卡；子页 = 该分区的行。 */
data class SettingSection(
    val id: SettingsSectionId,
    val items: List<SettingItem>,
) {
    @get:StringRes
    val titleRes: Int get() = id.titleRes
}

/**
 * 设置页的全部取值（**快照**，不含任何存储句柄）。
 *
 * 为什么是快照而不是直接读 `AgentPreferences`：两套渲染器都只能看见值，
 * 于是"画出来的东西"和"存进去的东西"不会各自漂移；也让它能脱离 Android 在 JVM 里断言。
 *
 * `apiKey` 只有 [apiKeySet]，**没有原文** —— 见 [SettingControl.Text] 的说明。
 */
data class SettingsValues(
    val baseUrl: String,
    val apiKeySet: Boolean,
    val modelName: String,
    val modelOptions: List<String>,
    val requestTimeoutSeconds: Int,
    val requestRetries: Int,
    val wifiOnly: Boolean,
    /**
     * 控制台监听地址 `ip:port`；空白 = 服务没在跑。
     *
     * 这两项不是偏好，是运行时事实，却也走同一份快照：两套外壳只认 [SettingsValues]，
     * 若让它们各自去问 `ConsoleServer`，M3E 与终端就会在"服务刚起来那一下"显示不同的东西。
     */
    val consoleAddress: String,
    /** 控制台访问码（4 位数字）；空白 = 尚未生成。 */
    val consoleCode: String,
    val mcpEndpoint: String,
    val mcpEnabled: Boolean,
    val temperature: Float,
    val samplingTopP: Float,
    val maxOutputTokens: Int,
    val reasoningEffort: ReasoningEffort,
    val replyStyle: ReplyStyle,
    val defaultThinking: Boolean,
    val showThoughtChain: Boolean,
    val visionEnabled: Boolean = true,
    val maxContextTurns: Int,
    val stream: Boolean,
    val autoCompress: Boolean,
    val compressThreshold: Float,
    val toolDeviceStatus: Boolean,
    val toolVibrate: Boolean,
    val toolWeather: Boolean,
    val toolWebSearch: Boolean,
    val asr: Boolean,
    val autoSpeak: Boolean,
    val ttsSpeechRate: Float,
    val ttsVolume: Float,
    val ttsQueue: TtsQueueMode,
    val style: SettingsStyle,
    val rotaryGain: Float,
    val haptics: Boolean,
    val hapticAmplitude: HapticAmplitude,
    val hapticStrength: Float = hapticAmplitude.scale,
    val animations: Boolean,
    val compact: Boolean,
    val memoryEnabled: Boolean,
    val systemPrompt: String,
    val activeProviderProfileId: String = "",
    val providerProfileOptions: List<ChoiceOption> = emptyList(),
    val securityMode: String = "STANDARD",
    val approvalPolicy: String = "RISKY",
    val fetchModelsStatus: String = "",
    val modelSupportsToolCall: Boolean = true,
    val modelSupportsVision: Boolean = false,
    val modelSupportsThinking: Boolean = false,
    val modelReasoningEffort: ReasoningEffort = ReasoningEffort.MEDIUM,
    val modelAliases: Map<String, String> = emptyMap(),
    val modelEffortValue: String = "",
    val modelTempOverride: Float? = null,
    val modelTopPOverride: Float? = null,
    val fontScaleTier: FontScaleTier = FontScaleTier.STANDARD,
    val accentPreset: String = "MONO",
    val capabilities: PlatformCapabilities = PlatformCapabilities.AllSupported,
    val memoryEntryCount: Int = 0,
    /** 闹钟 / 倒计时工具开关（[SettingsKey.TOOL_CLOCK]）。 */
    val toolPersonal: Boolean = true,
    val toolPlanning: Boolean = true,
    val toolWorkspace: Boolean = true,
    val toolMonitor: Boolean = true,
    val toolClock: Boolean = true,
    /** 日程工具开关（[SettingsKey.TOOL_CALENDAR]）。 */
    val toolCalendar: Boolean = true,
    /** 顶部时钟的时间制式（[SettingsKey.CLOCK_FORMAT]）。 */
    val clockFormat: ClockFormat = ClockFormat.H24,
    /** 会话自动清理的保留天数（[SettingsKey.SESSION_RETENTION_DAYS]），0 = 不清理。 */
    val sessionRetentionDays: Int = SessionRetention.OFF.days,
    /** 播报打断策略（[SettingsKey.TTS_INTERRUPT]）。 */
    val ttsInterrupt: TtsInterruptMode = TtsInterruptMode.QUEUE,
    /** 诊断包导出的状态回执（文件名或失败原因）；空白 = 还没导出过。 */
    val diagExportStatus: String = "",
    val autoExpandThought: Boolean = true,
    val foldThought: Boolean = true,
    val followReply: Boolean = true,
    val barHideSeconds: Int = 3,
    val modelProtocol: ApiProtocol = ApiProtocol.OPENAI_CHAT,
    val retryBackoffMs: Int = AgentPreferences.DEFAULT_RETRY_BACKOFF,
    val proxyUrl: String = "",
    val customHeadersSet: Boolean = false,
    val netDiagStatus: String = "",
    val remindersStatus: String = "",
    val ownerArtifactsStatus: String = "",
    val netDiagTimeoutMs: Int = NetworkDiagnostics.TCP_TIMEOUT_MS,
    val mcpMaxToolPages: Int = 5,
    val mcpHeadersSet: Boolean = false,
    val mcpDisabledToolsDisplay: String = "",
    val providerManagedSearch: Boolean = false,
    val imageDetail: String = AgentPreferences.DEFAULT_IMAGE_DETAIL,
    val streamEmitIntervalMs: Int = AgentPreferences.DEFAULT_STREAM_EMIT_INTERVAL_MS,
    val streamEmitChars: Int = StreamingThrottle.DEFAULT_CHARS_PER_EMIT_THRESHOLD,
    val contextWindowTokens: Int = 32768,
    val keepLastTurns: Int = 6,
    val compactStrategy: String = "summary",
    val summaryModel: String = "",
    val sandboxLevel: SandboxLevel = SandboxLevel.FULL,
    val toolMatrixDensity: Boolean = true,
    val toolPowerMode: Boolean = true,
    val parallelToolCalls: Boolean = AgentPreferences.DEFAULT_PARALLEL_TOOL_CALLS,
    val maxAgentSteps: Int = StepBudgetGate.DEFAULT_MAX_STEPS,
    val idleSpinStopAfter: Int = AgentLoopPolicy.IDLE_SPIN_STOP_AFTER,
    val toolResultMaxChars: Int = AgentPreferences.DEFAULT_TOOL_RESULT_MAX_CHARS,
    val shellTimeoutSeconds: Int = (ShellPolicy.DEFAULT_TIMEOUT_MS / 1000L).toInt(),
    val approvalAllowThreshold: Float = AgentPreferences.DEFAULT_APPROVAL_ALLOW_THRESHOLD,
    val subAgentEnabled: Boolean = AgentPreferences.DEFAULT_SUB_AGENT_ENABLED,
    val subagentMaxDepth: Int = SubAgentPolicy.MAX_DEPTH,
    val subagentIdleSpinLimit: Int = AgentPreferences.DEFAULT_SUBAGENT_IDLE_SPIN_LIMIT,
    val asrProvider: String = "SYSTEM",
    val asrLiveTranscript: Boolean = AgentPreferences.DEFAULT_ASR_LIVE_TRANSCRIPT,
    val baiduApiKeySet: Boolean = false,
    val baiduSecretKeySet: Boolean = false,
    val matrixSpacingDp: Float = 16f,
    val gestureLongPress: GestureAction = GestureAction.NONE,
    val gestureDoubleTap: GestureAction = GestureAction.NONE,
    val sideKeyShort: GestureAction = GestureAction.NONE,
    val sideKeyLong: GestureAction = GestureAction.NONE,
    val activePromptPresetId: String = "",
    val promptPresetOptions: List<ChoiceOption> = emptyList(),
    /** 当前手动档位，供 M3E 与终端共用同一 Choice 行。 */
    val executionProfile: ExecutionProfile = ExecutionProfile.BALANCED,
    /** 仅用于观察本次设置快照对应的资源准入结果；不会被 UI 修改。 */
    val executionProfileSnapshot: ProfileSnapshot? = null,
    val runtime: RuntimeSettings = RuntimeSettings(),
)

/**
 * Read-only display model for the selected profile's current resource admission.
 *
 * This is deliberately separate from [SettingsValues.executionProfile]: the latter is
 * the user's durable choice, while this value is an observation that can change with
 * memory/storage/thermal conditions. A running task keeps its own pinned snapshot and
 * must never be mutated by settings UI.
 */
data class ProfileSnapshotPresentation(
    val profile: ExecutionProfile,
    val strategyVersion: String,
    val admissionMode: ProfileAdmissionMode,
    val admissionReason: ProfileAdmissionReason,
    val maxModelAttempts: Int,
    val maxToolAttempts: Int,
    val maxParallelTools: Int,
    val maxCandidateBranches: Int,
    val maxSearchDepth: Int,
    val frontierMechanismsEnabled: Boolean,
) {
    /** Settings observes a prospective new task; an active run has a separate pinned value. */
    val scope: ProfileSnapshotScope = ProfileSnapshotScope.NEXT_RUN_PREVIEW
}

enum class ProfileSnapshotScope { NEXT_RUN_PREVIEW }

internal fun profileSnapshotPresentation(snapshot: ProfileSnapshot?): ProfileSnapshotPresentation? =
    snapshot?.let {
        ProfileSnapshotPresentation(
            profile = it.profile,
            strategyVersion = it.strategyVersion,
            admissionMode = it.admission.mode,
            admissionReason = it.admission.reason,
            maxModelAttempts = it.maxModelAttempts,
            maxToolAttempts = it.maxToolAttempts,
            maxParallelTools = it.maxParallelTools,
            maxCandidateBranches = it.maxCandidateBranches,
            maxSearchDepth = it.maxSearchDepth,
            frontierMechanismsEnabled = it.frontierMechanismsEnabled,
        )
    }

data class RuntimeSettings(
    val cliState: com.example.myapplication.agent.ExtensionState = com.example.myapplication.agent.ExtensionState.UNAVAILABLE,
    val pythonState: com.example.myapplication.agent.ExtensionState = com.example.myapplication.agent.ExtensionState.UNAVAILABLE,
    val runtimeMode: RuntimeMode = RuntimeMode.STANDARD,
    val rootChannel: RootChannel = RootChannel.OFF,
    val rootAvailable: Boolean = false,
    val pythonExtensionEnabled: Boolean = AgentPreferences.DEFAULT_PYTHON_EXTENSION_ENABLED,
    val cliExtensionEnabled: Boolean = AgentPreferences.DEFAULT_CLI_EXTENSION_ENABLED,
    val backgroundTasksEnabled: Boolean = AgentPreferences.DEFAULT_BACKGROUND_TASKS_ENABLED,
    val maxConcurrentTasks: Int = AgentPreferences.DEFAULT_MAX_CONCURRENT_TASKS,
    val modelCallBudget: Int = AgentPreferences.DEFAULT_MODEL_CALL_BUDGET,
    val modelRepeatLimit: Int = AgentPreferences.DEFAULT_MODEL_REPEAT_LIMIT,
    val modelRunTimeoutSeconds: Int = AgentPreferences.DEFAULT_MODEL_RUN_TIMEOUT_SECONDS,
    val backgroundNotificationsAvailable: Boolean = true,
) {
    val rootReady: Boolean get() = rootAvailable && rootChannel != RootChannel.OFF
    val cliReady: Boolean get() = rootReady && cliState == com.example.myapplication.agent.ExtensionState.VERIFIED
    val pythonReady: Boolean get() = rootReady && pythonState == com.example.myapplication.agent.ExtensionState.VERIFIED
    val effectiveMode: RuntimeMode
        get() = if (cliReady && cliExtensionEnabled) runtimeMode else RuntimeMode.STANDARD
}

/** 数值格式化：固定小数位后去掉末尾的 0 与小数点（0.70 → 0.7，1.00 → 1）。 */
fun formatNumber(value: Float, decimals: Int): String {
    val fixed = String.format(Locale.US, "%.${decimals}f", value)
    return if (decimals == 0) fixed else fixed.trimEnd('0').trimEnd('.')
}

/**
 * 按格步进并夹取，结果一定落在 `min + n * step` 这条栅格上。
 *
 * 两次取整不是冗余：`(value - min) / step` 在 `0.1` 这种步长上是循环小数，
 * 只取整一次会把误差带进下一次步进，连按十几次就会偏出一格。
 */
fun stepNumber(current: Float, steps: Int, min: Float, max: Float, step: Float): Float {
    if (step <= 0f || max <= min) return current.coerceIn(min, max)
    val snapped = (min + ((current - min) / step).roundToInt() * step).coerceIn(min, max)
    val moved = (snapped + steps * step).coerceIn(min, max)
    return (min + ((moved - min) / step).roundToInt() * step).coerceIn(min, max)
}

/** 端点文本的问题分类：只区分能把用户指向不同修法的几种。 */
enum class EndpointProblem { EMPTY, SCHEME, HOST, CLEAR_CONFIRM, INVALID_MODEL_VALUE, INVALID_PROXY, INVALID_HEADERS }

/**
 * 接口地址校验：只接受 `http://` 与 `https://`，且主机名非空。
 *
 * 不吞 `ftp://` / `file://` / 裸域名 —— 裸域名在表上最容易被写成 `api.deepseek.com`，
 * 那种值送进 HTTP 客户端只会抛 `IllegalArgumentException`，不如在输入框里当场拦住。
 */
fun validateEndpoint(raw: String, allowEmpty: Boolean = false): EndpointProblem? {
    val text = raw.trim()
    if (text.isEmpty()) return if (allowEmpty) null else EndpointProblem.EMPTY
    val lower = text.lowercase(Locale.US)
    if (!lower.startsWith("http://") && !lower.startsWith("https://")) return EndpointProblem.SCHEME
    val rest = text.substringAfter("://")
    val host = rest.substringBefore('/').substringBefore('?').substringBefore('#').substringBefore(':')
    return if (host.isBlank()) EndpointProblem.HOST else null
}

/** 端点问题 -> 文案资源；null（没有问题）由调用方处理。 */
@StringRes
fun EndpointProblem.messageRes(): Int = when (this) {
    EndpointProblem.EMPTY -> R.string.settings_text_error_empty
    EndpointProblem.SCHEME -> R.string.settings_text_error_scheme
    EndpointProblem.HOST -> R.string.settings_text_error_host
    EndpointProblem.CLEAR_CONFIRM -> R.string.settings_text_error_clear_confirm
    EndpointProblem.INVALID_MODEL_VALUE -> R.string.settings_text_error_model_value
    EndpointProblem.INVALID_PROXY -> R.string.settings_text_error_proxy
    EndpointProblem.INVALID_HEADERS -> R.string.settings_text_error_headers
}

/**
 * 控制台的完整地址（含访问码）。
 *
 * 地址与访问码缺一个就返回空串：半个地址打开只会得到 401，用户看到的却像"服务坏了",
 * 不如干脆不给可点的动作。
 *
 * 判据是**当前发放格式**（4 位数字），不是鉴权的判据 —— 鉴权的 `ConsoleToken.matches`
 * 是长度无关比较，历史遗留的 32 位十六进制令牌照样能登录。这里只是不想把半个地址拼出去。
 */
fun consoleUrl(address: String, code: String): String =
    if (address.isBlank() || !ConsoleToken.isValidFormat(code)) "" else "http://$address/?t=$code"

/**
 * 文本项写盘前的唯一校验入口 —— 两套外观的编辑器都调它，避免"M3E 拦住了、终端放过去了"。
 *
 * MCP 地址可以留空（等于不接）；密钥行**留空不再直接放行**：密钥输入框永远从空开始，
 * "点保存"与"清空密钥"在界面上是同一个动作，所以空草稿先返回 [EndpointProblem.CLEAR_CONFIRM]，
 * 由编辑器在第二次确认后才写盘（见 M3ETextPage / TerminalTextEditor 的 armed）。
 */
fun parseHeadersInput(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return "{}"
    if (trimmed.startsWith("{")) {
        val parsed = ConsoleJson.parseObject(trimmed) ?: return null
        val out = linkedMapOf<String, String>()
        for ((k, v) in parsed) {
            val key = k.trim()
            val value = v?.toString()?.trim().orEmpty()
            if (key.isEmpty() || value.isEmpty() || key.contains('\r') || key.contains('\n') ||
                value.contains('\r') || value.contains('\n')
            ) {
                return null
            }
            out[key] = value
        }
        return JSONObject(out).toString()
    }
    val lines = trimmed.lines().map { it.trim() }.filter { it.isNotEmpty() }
    if (lines.isEmpty()) return null
    val out = linkedMapOf<String, String>()
    for (line in lines) {
        val sepIdx = when {
            ':' in line -> line.indexOf(':')
            '=' in line -> line.indexOf('=')
            else -> return null
        }
        val key = line.substring(0, sepIdx).trim()
        val value = line.substring(sepIdx + 1).trim()
        if (key.isEmpty() || value.isEmpty()) return null
        out[key] = value
    }
    return JSONObject(out).toString()
}

fun parseDisabledToolsInput(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed == "[]") return "[]"
    if (trimmed.startsWith("[")) {
        val wrapped = ConsoleJson.parseObject("{\"items\":$trimmed}")
        val list = (wrapped?.get("items") as? List<*>)
            ?.mapNotNull { (it as? String)?.trim()?.takeIf { s -> s.isNotEmpty() } }
            ?.distinct()
        if (list != null) return JSONArray(list).toString()
    }
    val items = trimmed.split(',', '，', '\n', ';')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
    return JSONArray(items).toString()
}

fun validateSettingText(key: SettingsKey, raw: String): EndpointProblem? = when (key) {
    SettingsKey.BASE_URL -> validateEndpoint(raw)
    SettingsKey.MCP_ENDPOINT -> validateEndpoint(raw, allowEmpty = true)
    SettingsKey.PROXY_URL -> if (raw.isNotBlank() && NetworkGate.parseProxy(raw) == null) {
        EndpointProblem.INVALID_PROXY
    } else {
        null
    }
    SettingsKey.API_KEY, SettingsKey.BAIDU_API_KEY, SettingsKey.BAIDU_SECRET_KEY ->
        if (raw.isBlank()) EndpointProblem.CLEAR_CONFIRM else null
    SettingsKey.CUSTOM_HEADERS, SettingsKey.MCP_HEADERS -> when {
        raw.isBlank() -> EndpointProblem.CLEAR_CONFIRM
        parseHeadersInput(raw) == null -> EndpointProblem.INVALID_HEADERS
        else -> null
    }
    SettingsKey.MODEL_ALIAS -> if (raw.trim().length > 48 || raw.trim().any { it.isISOControl() }) EndpointProblem.INVALID_MODEL_VALUE else null
    SettingsKey.MODEL_EFFORT_VALUE -> if (raw.isNotBlank() && ModelConfigCodec.customEffort(raw) == null) EndpointProblem.INVALID_MODEL_VALUE else null
    SettingsKey.SUMMARY_MODEL -> if (raw.trim().length > 64 || raw.trim().any { it.isISOControl() }) EndpointProblem.INVALID_MODEL_VALUE else null
    else -> null
}

/**
 * 把快照展开成十二张分区卡 / 十二段终端，两套外壳共用同一顺序。
 */
fun buildSettingsSections(values: SettingsValues, migrationAvailable: Boolean = true): List<SettingSection> =
    PlatformCapabilities.filterSections(listOf(
    SettingSection(
        SettingsSectionId.CONNECTION,
        listOf(
            SettingItem(
                SettingsKey.PROVIDER_PROFILE,
                R.string.settings_row_provider_profile,
                R.string.settings_summary_provider_profile,
                SettingControl.Choice(values.activeProviderProfileId, values.providerProfileOptions),
            ),
            SettingItem(
                SettingsKey.BASE_URL,
                R.string.settings_row_base_url,
                R.string.settings_summary_base_url,
                SettingControl.Text(values.baseUrl, secret = false),
            ),
            SettingItem(
                SettingsKey.API_KEY,
                R.string.settings_row_api_key,
                R.string.settings_summary_api_key,
                SettingControl.Text(
                    display = if (values.apiKeySet) MASKED_SECRET else UNMASKED_EMPTY,
                    secret = true,
                ),
            ),
            SettingItem(
                SettingsKey.MODEL,
                R.string.settings_row_model,
                R.string.settings_summary_model,
                SettingControl.Choice(values.modelName, values.modelOptions.map { id ->
                    ChoiceOption(id, label = values.modelAliases[id.lowercase()]?.let { "$it · $id" })
                }),
            ),
            SettingItem(
                SettingsKey.MODEL_ALIAS,
                R.string.settings_row_model_alias,
                R.string.settings_summary_model_alias,
                SettingControl.Text(values.modelAliases[values.modelName.lowercase()].orEmpty(), secret = false),
            ),
            SettingItem(
                SettingsKey.MODEL_EFFORT_VALUE,
                R.string.settings_row_model_effort_value,
                R.string.settings_summary_model_effort_value,
                SettingControl.Text(values.modelEffortValue, secret = false),
            ),
            SettingItem(
                SettingsKey.MODEL_PROTOCOL,
                R.string.settings_row_model_protocol,
                R.string.settings_summary_model_protocol,
                SettingControl.Choice(
                    protocolStorageKey(values.modelProtocol),
                    listOf(
                        ChoiceOption("OPENAI", R.string.settings_protocol_openai),
                        ChoiceOption("OPENAI_RESPONSES", R.string.settings_protocol_responses),
                        ChoiceOption("ANTHROPIC", R.string.settings_protocol_anthropic),
                        ChoiceOption("GEMINI", R.string.settings_protocol_gemini),
                        ChoiceOption("AZURE", R.string.settings_protocol_azure),
                    ),
                ),
            ),
            SettingItem(
                SettingsKey.FETCH_MODELS,
                R.string.settings_row_fetch_models,
                R.string.settings_summary_fetch_models,
                SettingControl.Action(actionId = ACTION_FETCH_MODELS, statusLabel = values.fetchModelsStatus),
            ),
            SettingItem(
                SettingsKey.MODEL_CONFIG,
                R.string.settings_row_model_config,
                R.string.settings_summary_model_config,
                SettingControl.ModelTuning(
                    modelId = values.modelName,
                    supportsToolCall = values.modelSupportsToolCall,
                    supportsVision = values.modelSupportsVision,
                    supportsThinking = values.modelSupportsThinking,
                    effort = values.modelReasoningEffort,
                    tempOverride = values.modelTempOverride,
                    topPOverride = values.modelTopPOverride,
                ),
            ),
            SettingItem(
                SettingsKey.TIMEOUT,
                R.string.settings_row_timeout,
                R.string.settings_summary_timeout,
                SettingControl.Number(
                    values.requestTimeoutSeconds.toFloat(),
                    TIME_SECONDS_MIN,
                    TIME_SECONDS_MAX,
                    TIMEOUT_STEP_SECONDS,
                    decimals = 0,
                    unitRes = R.string.settings_unit_seconds,
                ),
            ),
            SettingItem(
                SettingsKey.REQUEST_RETRIES,
                R.string.settings_row_request_retries,
                R.string.settings_summary_request_retries,
                SettingControl.Number(
                    values.requestRetries.toFloat(),
                    RETRIES_MIN,
                    RETRIES_MAX,
                    RETRIES_STEP,
                    decimals = 0,
                    unitRes = R.string.settings_unit_times,
                ),
            ),
            SettingItem(
                SettingsKey.WIFI_ONLY,
                R.string.settings_row_wifi_only,
                R.string.settings_summary_wifi_only,
                SettingControl.Toggle(values.wifiOnly),
            ),
            SettingItem(
                SettingsKey.RETRY_BACKOFF_MS,
                R.string.settings_row_retry_backoff,
                R.string.settings_summary_retry_backoff,
                SettingControl.Number(
                    values.retryBackoffMs.toFloat(),
                    0f,
                    AgentPreferences.MaxRetryBackoffMs.toFloat(),
                    RETRY_BACKOFF_STEP_MS,
                    decimals = 0,
                    unitRes = R.string.settings_unit_ms,
                ),
            ),
            SettingItem(
                SettingsKey.PROXY_URL,
                R.string.settings_row_proxy_url,
                R.string.settings_summary_proxy_url,
                SettingControl.Text(values.proxyUrl, secret = false),
            ),
            SettingItem(
                SettingsKey.CUSTOM_HEADERS,
                R.string.settings_row_custom_headers,
                R.string.settings_summary_custom_headers,
                SettingControl.Text(
                    display = if (values.customHeadersSet) MASKED_SECRET else UNMASKED_EMPTY,
                    secret = true,
                ),
            ),
            SettingItem(
                SettingsKey.STREAM,
                R.string.settings_row_stream,
                R.string.settings_summary_stream,
                SettingControl.Toggle(values.stream),
            ),
            SettingItem(
                SettingsKey.STREAM_EMIT_INTERVAL_MS,
                R.string.settings_row_stream_interval,
                R.string.settings_summary_stream_interval,
                SettingControl.Number(
                    values.streamEmitIntervalMs.toFloat(),
                    AgentPreferences.MinStreamEmitIntervalMs.toFloat(),
                    AgentPreferences.MaxStreamEmitIntervalMs.toFloat(),
                    STREAM_INTERVAL_STEP_MS,
                    decimals = 0,
                    unitRes = R.string.settings_unit_ms,
                ),
                enabled = values.stream,
            ),
            SettingItem(
                SettingsKey.STREAM_EMIT_CHARS,
                R.string.settings_row_stream_chars,
                R.string.settings_summary_stream_chars,
                SettingControl.Number(
                    values.streamEmitChars.toFloat(),
                    StreamingThrottle.MIN_STREAM_EMIT_CHARS.toFloat(),
                    StreamingThrottle.MAX_STREAM_EMIT_CHARS.toFloat(),
                    STREAM_CHARS_STEP,
                    decimals = 0,
                    unitRes = R.string.settings_unit_chars,
                ),
                enabled = values.stream,
            ),
        ),
    ),
    SettingSection(
        SettingsSectionId.MODELS_AGENT,
        listOf(
            SettingItem(
                SettingsKey.MODEL_REVIEW_OPEN,
                R.string.settings_owner_model_review,
                R.string.settings_summary_model_review,
                SettingControl.Action(ACTION_MODEL_REVIEW, ""),
            ),
            SettingItem(
                SettingsKey.TEMPERATURE,
                R.string.settings_row_temperature,
                R.string.settings_summary_temperature,
                SettingControl.Number(
                    values.temperature,
                    TEMPERATURE_MIN,
                    TEMPERATURE_MAX,
                    TEMPERATURE_STEP,
                    decimals = 1,
                ),
            ),
            SettingItem(
                SettingsKey.TOP_P,
                R.string.settings_row_top_p,
                R.string.settings_summary_top_p,
                SettingControl.Number(
                    values.samplingTopP,
                    TOP_P_MIN,
                    TOP_P_MAX,
                    TOP_P_STEP,
                    decimals = 2,
                ),
            ),
            SettingItem(
                SettingsKey.MAX_OUTPUT,
                R.string.settings_row_max_output,
                R.string.settings_summary_max_output,
                SettingControl.Number(
                    values.maxOutputTokens.toFloat(),
                    MAX_OUTPUT_MIN,
                    MAX_OUTPUT_MAX,
                    MAX_OUTPUT_STEP,
                    decimals = 0,
                ),
            ),
            SettingItem(
                SettingsKey.REASONING_EFFORT,
                R.string.settings_row_reasoning_effort,
                R.string.settings_summary_reasoning_effort,
                SettingControl.Choice(
                    values.reasoningEffort.name,
                    ReasoningEffort.entries.map {
                        ChoiceOption(it.name, reasoningEffortLabel(it))
                    },
                ),
            ),
            SettingItem(
                SettingsKey.REPLY_STYLE,
                R.string.settings_row_reply_style,
                R.string.settings_summary_reply_style,
                SettingControl.Choice(
                    values.replyStyle.storageKey,
                    ReplyStyle.entries.map { ChoiceOption(it.storageKey, replyStyleLabel(it)) },
                ),
            ),
            SettingItem(
                SettingsKey.DEFAULT_THINKING,
                R.string.settings_row_default_thinking,
                R.string.settings_summary_default_thinking,
                SettingControl.Toggle(values.defaultThinking),
            ),
            SettingItem(
                SettingsKey.THOUGHT_CHAIN,
                R.string.settings_row_thought_chain,
                R.string.settings_summary_thought_chain,
                SettingControl.Toggle(values.showThoughtChain),
            ),
            SettingItem(
                SettingsKey.AUTO_EXPAND_THOUGHT,
                R.string.settings_row_auto_expand_thought,
                R.string.settings_summary_auto_expand_thought,
                SettingControl.Toggle(values.autoExpandThought),
                enabled = values.showThoughtChain,
            ),
            SettingItem(
                SettingsKey.FOLD_THOUGHT,
                R.string.settings_row_fold_thought,
                R.string.settings_summary_fold_thought,
                SettingControl.Toggle(values.foldThought),
                enabled = values.showThoughtChain && values.autoExpandThought,
            ),
            SettingItem(
                SettingsKey.VISION_ENABLED,
                R.string.settings_row_vision_enabled,
                R.string.settings_summary_vision_enabled,
                SettingControl.Toggle(values.visionEnabled),
            ),
            SettingItem(
                SettingsKey.PROVIDER_SEARCH,
                R.string.settings_row_provider_search,
                R.string.settings_summary_provider_search,
                SettingControl.Toggle(values.providerManagedSearch),
            ),
            SettingItem(
                SettingsKey.IMAGE_DETAIL,
                R.string.settings_row_image_detail,
                R.string.settings_summary_image_detail,
                SettingControl.Choice(
                    values.imageDetail,
                    listOf(
                        ChoiceOption("auto", R.string.settings_image_detail_auto),
                        ChoiceOption("low", R.string.settings_image_detail_low),
                        ChoiceOption("high", R.string.settings_image_detail_high),
                    ),
                ),
                enabled = values.visionEnabled,
            ),
            SettingItem(
                SettingsKey.ACTIVE_PROMPT_PRESET,
                R.string.settings_row_prompt_preset,
                R.string.settings_summary_prompt_preset,
                SettingControl.Choice(
                    values.activePromptPresetId,
                    listOf(ChoiceOption("", R.string.settings_prompt_preset_none)) +
                        values.promptPresetOptions,
                ),
            ),
            SettingItem(
                SettingsKey.SYSTEM_PROMPT,
                R.string.settings_row_system_prompt,
                R.string.settings_summary_system_prompt,
                SettingControl.Text(values.systemPrompt, secret = false),
            ),
        ),
    ),
    SettingSection(
        SettingsSectionId.CONSOLE,
        listOf(
            SettingItem(
                SettingsKey.CONSOLE,
                R.string.settings_row_console,
                R.string.settings_summary_console,
                SettingControl.Info(
                    code = values.consoleCode,
                    address = values.consoleAddress,
                    copyText = consoleUrl(values.consoleAddress, values.consoleCode),
                ),
            ),
        ),
    ),
    SettingSection(
        SettingsSectionId.TOOLS,
        listOf(
            SettingItem(
                SettingsKey.SECURITY_MODE,
                R.string.settings_review_level,
                when (values.approvalPolicy) {
                    "ALWAYS" -> R.string.settings_review_always_hint
                    "NEVER" -> R.string.settings_review_never_hint
                    else -> R.string.settings_review_hint
                },
                SettingControl.Choice(values.securityMode, listOf(
                    ChoiceOption("NOVICE", R.string.settings_review_strict),
                    ChoiceOption("STANDARD", R.string.settings_review_standard),
                    ChoiceOption("EXPERT", R.string.settings_review_expert),
                )),
            ),
            SettingItem(
                SettingsKey.APPROVAL_POLICY,
                R.string.settings_review_policy,
                R.string.settings_review_policy_hint,
                SettingControl.Choice(values.approvalPolicy, listOf(
                    ChoiceOption("ALWAYS", R.string.settings_review_always),
                    ChoiceOption("RISKY", R.string.settings_review_risk),
                    ChoiceOption("NEVER", R.string.settings_review_never),
                )),
            ),
            SettingItem(
                SettingsKey.SANDBOX_LEVEL,
                R.string.settings_row_sandbox_level,
                R.string.settings_summary_sandbox_level,
                SettingControl.Choice(
                    values.sandboxLevel.storageKey,
                    listOf(
                        ChoiceOption(SandboxLevel.READ_ONLY.storageKey, R.string.settings_sandbox_readonly),
                        ChoiceOption(SandboxLevel.WORKSPACE.storageKey, R.string.settings_sandbox_workspace),
                        ChoiceOption(SandboxLevel.FULL.storageKey, R.string.settings_sandbox_full),
                    ),
                ),
            ),
            SettingItem(
                SettingsKey.TOOL_WORKSPACE,
                R.string.settings_row_tool_workspace,
                R.string.settings_summary_tool_workspace,
                control = SettingControl.Toggle(values.toolWorkspace),
            ),
            SettingItem(
                SettingsKey.TOOL_MONITOR,
                R.string.settings_row_tool_monitor,
                R.string.settings_summary_tool_monitor,
                control = SettingControl.Toggle(values.toolMonitor),
            ),
            SettingItem(
                SettingsKey.TOOL_DEVICE_STATUS,
                R.string.settings_row_tool_device_status,
                control = SettingControl.Toggle(values.toolDeviceStatus),
            ),
            SettingItem(
                SettingsKey.TOOL_VIBRATE,
                R.string.settings_row_tool_vibrate,
                control = SettingControl.Toggle(values.toolVibrate),
            ),
            SettingItem(
                SettingsKey.TOOL_WEATHER,
                R.string.settings_row_tool_weather,
                control = SettingControl.Toggle(values.toolWeather),
            ),
            SettingItem(
                SettingsKey.TOOL_WEB_SEARCH,
                R.string.settings_row_tool_web_search,
                control = SettingControl.Toggle(values.toolWebSearch),
            ),
            SettingItem(
                SettingsKey.TOOL_MATRIX_DENSITY,
                R.string.settings_row_tool_matrix_density,
                control = SettingControl.Toggle(values.toolMatrixDensity),
            ),
            SettingItem(
                SettingsKey.TOOL_POWER_MODE,
                R.string.settings_row_tool_power_mode,
                control = SettingControl.Toggle(values.toolPowerMode),
            ),
            SettingItem(
                SettingsKey.PARALLEL_TOOL_CALLS,
                R.string.settings_row_parallel_tools,
                R.string.settings_summary_parallel_tools,
                SettingControl.Toggle(values.parallelToolCalls),
            ),
            SettingItem(
                SettingsKey.MAX_AGENT_STEPS,
                R.string.settings_row_max_agent_steps,
                R.string.settings_summary_max_agent_steps,
                SettingControl.Number(
                    values.maxAgentSteps.toFloat(),
                    StepBudgetGate.MIN_MAX_STEPS.toFloat(),
                    StepBudgetGate.MAX_MAX_STEPS.toFloat(),
                    1f,
                    decimals = 0,
                ),
            ),
            SettingItem(
                SettingsKey.IDLE_SPIN_STOP_AFTER,
                R.string.settings_row_idle_spin_stop,
                R.string.settings_summary_idle_spin_stop,
                SettingControl.Number(
                    values.idleSpinStopAfter.toFloat(),
                    AgentLoopPolicy.MIN_IDLE_SPIN_STOP.toFloat(),
                    AgentLoopPolicy.MAX_IDLE_SPIN_STOP.toFloat(),
                    1f,
                    decimals = 0,
                    unitRes = R.string.settings_unit_times,
                ),
            ),
            SettingItem(
                SettingsKey.TOOL_RESULT_MAX_CHARS,
                R.string.settings_row_tool_result_chars,
                R.string.settings_summary_tool_result_chars,
                SettingControl.Number(
                    values.toolResultMaxChars.toFloat(),
                    AgentPreferences.MIN_TOOL_RESULT_CHARS.toFloat(),
                    AgentPreferences.MAX_TOOL_RESULT_CHARS.toFloat(),
                    TOOL_RESULT_STEP_CHARS,
                    decimals = 0,
                    unitRes = R.string.settings_unit_chars,
                ),
            ),
            SettingItem(
                SettingsKey.SHELL_TIMEOUT_SECONDS,
                R.string.settings_row_shell_timeout,
                R.string.settings_summary_shell_timeout,
                SettingControl.Number(
                    values.shellTimeoutSeconds.toFloat(),
                    SHELL_TIMEOUT_MIN_SECONDS,
                    SHELL_TIMEOUT_MAX_SECONDS,
                    TIMEOUT_STEP_SECONDS,
                    decimals = 0,
                    unitRes = R.string.settings_unit_seconds,
                ),
            ),
            SettingItem(
                SettingsKey.APPROVAL_ALLOW_THRESHOLD,
                R.string.settings_row_allow_threshold,
                R.string.settings_summary_allow_threshold,
                SettingControl.Number(
                    values.approvalAllowThreshold,
                    AgentPreferences.MinApprovalAllowThreshold,
                    ALLOW_THRESHOLD_MAX,
                    ALLOW_THRESHOLD_STEP,
                    decimals = 0,
                    unitRes = R.string.settings_unit_percent,
                    percent = true,
                ),
            ),
            SettingItem(
                SettingsKey.SUBAGENT_ENABLED,
                R.string.settings_row_subagent_enabled,
                R.string.settings_summary_subagent_enabled,
                SettingControl.Toggle(values.subAgentEnabled),
            ),
            SettingItem(
                SettingsKey.SUBAGENT_MAX_DEPTH,
                R.string.settings_row_subagent_max_depth,
                R.string.settings_summary_subagent_max_depth,
                SettingControl.Number(
                    values.subagentMaxDepth.toFloat(),
                    0f,
                    SubAgentPolicy.MAX_DEPTH.toFloat(),
                    1f,
                    decimals = 0,
                ),
                enabled = values.subAgentEnabled,
            ),
            SettingItem(
                SettingsKey.SUBAGENT_IDLE_SPIN_LIMIT,
                R.string.settings_row_subagent_spin,
                R.string.settings_summary_subagent_spin,
                SettingControl.Number(
                    values.subagentIdleSpinLimit.toFloat(),
                    AgentLoopPolicy.MIN_IDLE_SPIN_STOP.toFloat(),
                    AgentLoopPolicy.MAX_IDLE_SPIN_STOP.toFloat(),
                    1f,
                    decimals = 0,
                    unitRes = R.string.settings_unit_times,
                ),
                enabled = values.subAgentEnabled,
            ),
        ),
    ),
    SettingSection(
        SettingsSectionId.REMINDERS,
        listOf(
            SettingItem(
                SettingsKey.REMINDERS_MANAGE,
                R.string.settings_row_reminders_manage,
                R.string.settings_summary_reminders_manage,
                control = SettingControl.Action(ACTION_REMINDERS, values.remindersStatus),
            ),
            SettingItem(
                SettingsKey.TOOL_PERSONAL,
                R.string.settings_row_tool_personal,
                R.string.settings_summary_tool_personal,
                control = SettingControl.Toggle(values.toolPersonal),
            ),
            SettingItem(
                SettingsKey.TOOL_PLANNING,
                R.string.settings_row_tool_planning,
                R.string.settings_summary_tool_planning,
                control = SettingControl.Toggle(values.toolPlanning),
            ),
            SettingItem(
                SettingsKey.TOOL_CLOCK,
                R.string.settings_row_tool_clock,
                R.string.settings_summary_tool_clock,
                control = SettingControl.Toggle(values.toolClock),
            ),
            SettingItem(
                SettingsKey.TOOL_CALENDAR,
                R.string.settings_row_tool_calendar,
                R.string.settings_summary_tool_calendar,
                control = SettingControl.Toggle(values.toolCalendar),
            ),
        ),
    ),
    SettingSection(
        SettingsSectionId.MCP,
        listOf(
            SettingItem(
                SettingsKey.MCP_ENABLED,
                R.string.settings_row_mcp_enabled,
                R.string.settings_summary_mcp_enabled,
                SettingControl.Toggle(values.mcpEnabled),
            ),
            SettingItem(
                SettingsKey.MCP_ENDPOINT,
                R.string.settings_row_mcp_endpoint,
                R.string.settings_summary_mcp_endpoint,
                SettingControl.Text(values.mcpEndpoint, secret = false),
                enabled = values.mcpEnabled,
            ),
            SettingItem(
                SettingsKey.MCP_MAX_TOOL_PAGES,
                R.string.settings_row_mcp_max_pages,
                R.string.settings_summary_mcp_max_pages,
                SettingControl.Number(
                    values.mcpMaxToolPages.toFloat(),
                    MCP_PAGES_MIN,
                    MCP_PAGES_MAX,
                    1f,
                    decimals = 0,
                ),
                enabled = values.mcpEnabled,
            ),
            SettingItem(
                SettingsKey.MCP_HEADERS,
                R.string.settings_row_mcp_headers,
                R.string.settings_summary_mcp_headers,
                SettingControl.Text(
                    display = if (values.mcpHeadersSet) MASKED_SECRET else UNMASKED_EMPTY,
                    secret = true,
                ),
                enabled = values.mcpEnabled,
            ),
            SettingItem(
                SettingsKey.MCP_DISABLED_TOOLS,
                R.string.settings_row_mcp_disabled_tools,
                R.string.settings_summary_mcp_disabled_tools,
                SettingControl.Text(values.mcpDisabledToolsDisplay, secret = false),
                enabled = values.mcpEnabled,
            ),
            SettingItem(
                SettingsKey.EXTENSIONS_OPEN,
                R.string.settings_row_extensions_open,
                R.string.settings_summary_extensions_open,
                SettingControl.Action(ACTION_EXTENSIONS, ""),
            ),
            SettingItem(
                SettingsKey.PYTHON_EXTENSION,
                R.string.settings_extension_python,
                summaryRes = if (values.runtime.pythonReady) null else R.string.settings_extension_unavailable,
                control = SettingControl.Toggle(values.runtime.pythonReady && values.runtime.pythonExtensionEnabled),
                enabled = values.runtime.pythonReady,
            ),
            SettingItem(
                SettingsKey.CLI_EXTENSION,
                R.string.settings_extension_cli,
                summaryRes = if (values.runtime.cliReady) null else R.string.settings_extension_unavailable,
                control = SettingControl.Toggle(values.runtime.cliReady && values.runtime.cliExtensionEnabled),
                enabled = values.runtime.cliReady,
            ),
        ),
    ),
    SettingSection(
        SettingsSectionId.CONTEXT,
        listOf(
            SettingItem(
                SettingsKey.MEMORY_ENABLED,
                R.string.settings_row_memory_enabled,
                R.string.settings_summary_memory_enabled,
                SettingControl.Toggle(values.memoryEnabled),
            ),
            SettingItem(
                SettingsKey.MEMORY_MANAGE,
                R.string.settings_row_memory_manage,
                R.string.settings_summary_memory_manage,
                SettingControl.MemoryList(count = values.memoryEntryCount),
            ),
            SettingItem(
                SettingsKey.CONTEXT_TURNS,
                R.string.settings_row_context_turns,
                R.string.settings_summary_context_turns,
                SettingControl.Number(
                    values.maxContextTurns.toFloat(),
                    CONTEXT_TURNS_MIN,
                    CONTEXT_TURNS_MAX,
                    CONTEXT_TURNS_STEP,
                    decimals = 0,
                ),
            ),
            SettingItem(
                SettingsKey.FOLLOW_REPLY,
                R.string.settings_row_follow_reply,
                R.string.settings_summary_follow_reply,
                SettingControl.Toggle(values.followReply),
            ),
            SettingItem(
                SettingsKey.AUTO_COMPRESS,
                R.string.settings_row_auto_compress,
                R.string.settings_summary_auto_compress,
                SettingControl.Toggle(values.autoCompress),
            ),
            SettingItem(
                SettingsKey.COMPRESS_THRESHOLD,
                R.string.settings_row_compress_threshold,
                R.string.settings_summary_compress_threshold,
                SettingControl.Number(
                    values.compressThreshold,
                    COMPRESS_MIN,
                    COMPRESS_MAX,
                    COMPRESS_STEP,
                    decimals = 0,
                    unitRes = R.string.settings_unit_percent,
                    percent = true,
                ),
                enabled = values.autoCompress,
            ),
            SettingItem(
                SettingsKey.CONTEXT_WINDOW_TOKENS,
                R.string.settings_row_context_window,
                R.string.settings_summary_context_window,
                SettingControl.Choice(
                    values.contextWindowTokens.toString(),
                    listOf(
                        ChoiceOption("8192", label = "8K"),
                        ChoiceOption("16384", label = "16K"),
                        ChoiceOption("32768", label = "32K"),
                        ChoiceOption("65536", label = "64K"),
                        ChoiceOption("131072", label = "128K"),
                        ChoiceOption("262144", label = "256K"),
                    ),
                ),
            ),
            SettingItem(
                SettingsKey.KEEP_LAST_TURNS,
                R.string.settings_row_keep_last_turns,
                R.string.settings_summary_keep_last_turns,
                SettingControl.Number(
                    values.keepLastTurns.toFloat(),
                    KEEP_TURNS_MIN,
                    KEEP_TURNS_MAX,
                    1f,
                    decimals = 0,
                ),
            ),
            SettingItem(
                SettingsKey.COMPACT_STRATEGY,
                R.string.settings_row_compact_strategy,
                R.string.settings_summary_compact_strategy,
                SettingControl.Choice(
                    values.compactStrategy,
                    listOf(
                        ChoiceOption("summary", R.string.settings_compact_summary),
                        ChoiceOption("trim", R.string.settings_compact_trim),
                    ),
                ),
                enabled = values.autoCompress,
            ),
            SettingItem(
                SettingsKey.SUMMARY_MODEL,
                R.string.settings_row_summary_model,
                R.string.settings_summary_summary_model,
                SettingControl.Text(values.summaryModel, secret = false),
                enabled = values.autoCompress,
            ),
            SettingItem(
                SettingsKey.SESSION_RETENTION_DAYS,
                R.string.settings_row_session_retention,
                R.string.settings_summary_session_retention,
                SettingControl.Choice(
                    SessionRetention.fromDays(values.sessionRetentionDays).days.toString(),
                    SessionRetention.entries.map { ChoiceOption(it.days.toString(), it.labelRes) },
                ),
            ),
        ) + if (migrationAvailable) listOf(
            SettingItem(
                SettingsKey.LEGACY_HISTORY_MIGRATION,
                R.string.settings_legacy_history_title,
                control = SettingControl.Action(ACTION_LEGACY_HISTORY_MIGRATION, ""),
            ),
        ) else emptyList(),
    ),
    runtimeSection(
        value = values.runtime,
        executionProfile = values.executionProfile,
        executionProfileSnapshot = values.executionProfileSnapshot,
        ownerArtifactsStatus = values.ownerArtifactsStatus,
    ),
    SettingSection(
        SettingsSectionId.VOICE,
        listOf(
            SettingItem(
                SettingsKey.ASR,
                R.string.settings_row_asr,
                R.string.settings_summary_asr,
                SettingControl.Toggle(values.asr),
            ),
            SettingItem(
                SettingsKey.ASR_PROVIDER,
                R.string.settings_row_asr_provider,
                R.string.settings_summary_asr_provider,
                SettingControl.Choice(
                    values.asrProvider,
                    buildList {
                        if (values.capabilities.hasSpeechRecognizer) {
                            add(ChoiceOption("SYSTEM", R.string.settings_asr_system))
                        }
                        add(ChoiceOption("BAIDU", R.string.settings_asr_baidu))
                    },
                ),
                enabled = values.asr,
            ),
            SettingItem(
                SettingsKey.ASR_LIVE_TRANSCRIPT,
                R.string.settings_row_asr_live,
                R.string.settings_summary_asr_live,
                SettingControl.Toggle(values.asrLiveTranscript),
                enabled = values.asr,
            ),
            SettingItem(
                SettingsKey.BAIDU_API_KEY,
                R.string.settings_row_baidu_ak,
                R.string.settings_summary_baidu_ak,
                SettingControl.Text(
                    display = if (values.baiduApiKeySet) MASKED_SECRET else UNMASKED_EMPTY,
                    secret = true,
                ),
                enabled = values.asr && values.asrProvider == "BAIDU",
            ),
            SettingItem(
                SettingsKey.BAIDU_SECRET_KEY,
                R.string.settings_row_baidu_sk,
                R.string.settings_summary_baidu_sk,
                SettingControl.Text(
                    display = if (values.baiduSecretKeySet) MASKED_SECRET else UNMASKED_EMPTY,
                    secret = true,
                ),
                enabled = values.asr && values.asrProvider == "BAIDU",
            ),
            SettingItem(
                SettingsKey.AUTO_SPEAK,
                R.string.settings_row_auto_speak,
                R.string.settings_summary_auto_speak,
                SettingControl.Toggle(values.autoSpeak),
            ),
            SettingItem(
                SettingsKey.TTS_RATE,
                R.string.settings_row_tts_rate,
                R.string.settings_summary_tts_rate,
                SettingControl.Number(
                    values.ttsSpeechRate,
                    TTS_RATE_MIN,
                    TTS_RATE_MAX,
                    TTS_RATE_STEP,
                    decimals = 1,
                    unitRes = R.string.settings_unit_gain,
                ),
                enabled = values.autoSpeak,
            ),
            SettingItem(
                SettingsKey.TTS_VOLUME,
                R.string.settings_row_tts_volume,
                R.string.settings_summary_tts_volume,
                SettingControl.Number(
                    values.ttsVolume,
                    TTS_VOLUME_MIN,
                    TTS_VOLUME_MAX,
                    TTS_VOLUME_STEP,
                    decimals = 0,
                    unitRes = R.string.settings_unit_percent,
                    percent = true,
                ),
                enabled = values.autoSpeak,
            ),
            SettingItem(
                SettingsKey.TTS_QUEUE,
                R.string.settings_row_tts_queue,
                R.string.settings_summary_tts_queue,
                SettingControl.Choice(
                    values.ttsQueue.name,
                    TtsQueueMode.entries.map { ChoiceOption(it.name, it.labelRes) },
                ),
                enabled = values.autoSpeak,
            ),
            SettingItem(
                SettingsKey.TTS_INTERRUPT,
                R.string.settings_row_tts_interrupt,
                R.string.settings_summary_tts_interrupt,
                SettingControl.Choice(
                    values.ttsInterrupt.name,
                    TtsInterruptMode.entries.map { ChoiceOption(it.name, it.labelRes) },
                ),
                enabled = values.autoSpeak,
            ),
        ),
    ),
    SettingSection(
        SettingsSectionId.APPEARANCE,
        listOf(
            SettingItem(
                SettingsKey.STYLE,
                R.string.settings_row_style,
                R.string.settings_summary_style,
                SettingControl.Choice(
                    values.style.name,
                    SettingsStyle.values().map { ChoiceOption(it.name, it.labelRes) },
                ),
            ),
            SettingItem(
                SettingsKey.FONT_SCALE,
                R.string.settings_row_font_scale,
                R.string.settings_summary_font_scale,
                SettingControl.Choice(
                    values.fontScaleTier.name,
                    FontScaleTier.entries.map { ChoiceOption(it.name, it.labelRes) },
                ),
            ),
            SettingItem(
                SettingsKey.ACCENT_PRESET,
                R.string.settings_row_accent_preset,
                R.string.settings_summary_accent_preset,
                SettingControl.Choice(
                    values.accentPreset,
                    buildList {
                        add(ChoiceOption(AccentPreset.MONO.name, AccentPreset.MONO.labelRes))
                        if (values.capabilities.hasDynamicColor) {
                            add(ChoiceOption("MONET", R.string.settings_accent_monet))
                        }
                        AccentPreset.entries.filterNot { it == AccentPreset.MONO }.forEach {
                            add(ChoiceOption(it.name, it.labelRes))
                        }
                    },
                ),
            ),
            SettingItem(
                SettingsKey.MATRIX_SPACING_DP,
                R.string.settings_row_matrix_spacing,
                R.string.settings_summary_matrix_spacing,
                SettingControl.Number(
                    values.matrixSpacingDp,
                    MATRIX_SPACING_MIN_DP,
                    MATRIX_SPACING_MAX_DP,
                    MATRIX_SPACING_STEP_DP,
                    decimals = 0,
                    unitRes = R.string.settings_unit_dp,
                ),
            ),
            SettingItem(
                SettingsKey.ROTARY_GAIN,
                R.string.settings_row_rotary_gain,
                R.string.settings_summary_rotary_gain,
                SettingControl.Number(
                    values.rotaryGain,
                    ROTARY_GAIN_MIN,
                    ROTARY_GAIN_MAX,
                    ROTARY_GAIN_STEP,
                    decimals = 2,
                    unitRes = R.string.settings_unit_gain,
                ),
            ),
            SettingItem(
                SettingsKey.HAPTICS,
                R.string.settings_row_haptics,
                control = SettingControl.Toggle(values.haptics),
            ),
            SettingItem(
                SettingsKey.HAPTIC_STRENGTH,
                R.string.settings_row_haptic_strength,
                control = SettingControl.Number(
                    value = values.hapticStrength,
                    min = AgentPreferences.MIN_HAPTIC_STRENGTH,
                    max = AgentPreferences.MAX_HAPTIC_STRENGTH,
                    step = 0.01f,
                    decimals = 0,
                    unitRes = R.string.settings_unit_percent,
                    percent = true,
                    continuous = true,
                ),
                enabled = values.haptics,
            ),
            SettingItem(
                SettingsKey.ANIMATIONS,
                R.string.settings_row_animations,
                control = SettingControl.Toggle(values.animations),
            ),
            SettingItem(
                SettingsKey.COMPACT,
                R.string.settings_row_compact,
                R.string.settings_summary_compact,
                SettingControl.Toggle(values.compact),
            ),
            SettingItem(
                SettingsKey.BAR_HIDE_SECONDS,
                R.string.settings_row_bar_hide_seconds,
                R.string.settings_summary_bar_hide_seconds,
                SettingControl.Number(
                    values.barHideSeconds.toFloat(), 1f, 8f, 1f,
                    decimals = 0, unitRes = R.string.settings_unit_seconds,
                ),
            ),
            SettingItem(
                SettingsKey.CLOCK_FORMAT,
                R.string.settings_row_clock_format,
                R.string.settings_summary_clock_format,
                SettingControl.Choice(
                    values.clockFormat.name,
                    ClockFormat.entries.map { ChoiceOption(it.name, it.labelRes) },
                ),
            ),
            SettingItem(
                SettingsKey.GESTURE_LONG_PRESS,
                R.string.settings_row_gesture_long_press,
                R.string.settings_summary_hardware_action,
                SettingControl.Choice(values.gestureLongPress.storageKey, gestureActionOptions()),
            ),
            SettingItem(
                SettingsKey.GESTURE_DOUBLE_TAP,
                R.string.settings_row_gesture_double_tap,
                R.string.settings_summary_hardware_action,
                SettingControl.Choice(values.gestureDoubleTap.storageKey, gestureActionOptions()),
            ),
            SettingItem(
                SettingsKey.SIDE_KEY_SHORT,
                R.string.settings_row_side_key_short,
                R.string.settings_summary_hardware_action,
                SettingControl.Choice(values.sideKeyShort.storageKey, gestureActionOptions()),
            ),
            SettingItem(
                SettingsKey.SIDE_KEY_LONG,
                R.string.settings_row_side_key_long,
                R.string.settings_summary_hardware_action,
                SettingControl.Choice(values.sideKeyLong.storageKey, gestureActionOptions()),
            ),
        ),
    ),
    SettingSection(
        SettingsSectionId.DIAGNOSTICS,
        listOf(
            SettingItem(
                SettingsKey.NET_DIAG,
                R.string.settings_row_net_diag,
                R.string.settings_summary_net_diag,
                SettingControl.Action(actionId = ACTION_NET_DIAG, statusLabel = values.netDiagStatus),
            ),
            SettingItem(
                SettingsKey.NET_DIAG_TIMEOUT_MS,
                R.string.settings_row_net_diag_timeout,
                R.string.settings_summary_net_diag_timeout,
                SettingControl.Number(
                    values.netDiagTimeoutMs.toFloat(),
                    DiagnosticTimeouts.MIN_MS.toFloat(),
                    DiagnosticTimeouts.MAX_MS.toFloat(),
                    NET_DIAG_TIMEOUT_STEP_MS,
                    decimals = 0,
                    unitRes = R.string.settings_unit_ms,
                ),
            ),
            SettingItem(
                SettingsKey.DIAG_EXPORT,
                R.string.settings_row_diag_export,
                R.string.settings_summary_diag_export,
                SettingControl.Action(
                    actionId = ACTION_DIAG_EXPORT,
                    statusLabel = values.diagExportStatus,
                ),
            ),
            SettingItem(
                SettingsKey.LOCAL_PTY_OPEN,
                R.string.settings_owner_pty,
                R.string.settings_summary_local_pty,
                SettingControl.Action(ACTION_LOCAL_PTY, ""),
            ),
        ),
    ),
    SettingSection(
        SettingsSectionId.ABOUT,
        listOf(
            // 动作行：引导页只有首启才会自动出现，没有这条入口就再也看不到它
            SettingItem(
                SettingsKey.ONBOARDING_REPLAY,
                R.string.settings_row_replay_onboarding,
                R.string.settings_summary_replay_onboarding,
                SettingControl.Action(ACTION_REPLAY_ONBOARDING, ""),
            ),
            SettingItem(
                SettingsKey.ABOUT,
                R.string.settings_about,
                control = SettingControl.Action(ACTION_ABOUT, com.example.myapplication.BuildConfig.VERSION_NAME),
            ),
        ),
    ),
), values.capabilities)

private fun runtimeSection(
    value: RuntimeSettings,
    executionProfile: ExecutionProfile = ExecutionProfile.BALANCED,
    executionProfileSnapshot: ProfileSnapshot? = null,
    ownerArtifactsStatus: String = "",
) = SettingSection(
    SettingsSectionId.RUNTIME,
    listOf(
        SettingItem(
            SettingsKey.EXECUTION_PROFILE,
            R.string.settings_execution_profile,
            R.string.settings_execution_profile_hint,
            SettingControl.Choice(
                executionProfile.storageId,
                ExecutionProfile.entries.map { profile ->
                    ChoiceOption(profile.storageId, executionProfileLabelRes(profile))
                },
            ),
            // A blocked/paused resource admission does not disable the manual choice;
            // it only affects the next run and is surfaced by the runtime snapshot.
            enabled = true,
            profileSnapshotPresentation = profileSnapshotPresentation(executionProfileSnapshot),
        ),
        SettingItem(
            SettingsKey.RUNTIME_MODE, R.string.settings_runtime_mode, R.string.settings_runtime_mode_hint,
            SettingControl.Choice(value.effectiveMode.name, buildList {
                add(ChoiceOption(RuntimeMode.STANDARD.name, R.string.settings_runtime_standard))
                if (value.cliReady && value.cliExtensionEnabled) {
                    add(ChoiceOption(RuntimeMode.DETACHED.name, R.string.settings_runtime_detached))
                }
            }),
        ),
        SettingItem(
            SettingsKey.ROOT_CHANNEL, R.string.settings_root_channel, R.string.settings_root_channel_hint,
            SettingControl.Choice(value.rootChannel.name, listOf(
                ChoiceOption(RootChannel.OFF.name, R.string.settings_status_off),
                ChoiceOption(RootChannel.STRICT.name, R.string.settings_root_strict),
                ChoiceOption(RootChannel.MAXIMUM.name, R.string.settings_root_maximum),
            )),
        ),
        SettingItem(
            SettingsKey.BACKGROUND_TASKS, R.string.settings_background_tasks,
            summaryRes = if (value.backgroundNotificationsAvailable) R.string.settings_background_tasks_hint
                else R.string.settings_background_denied,
            control = SettingControl.Toggle(value.backgroundTasksEnabled),
        ),
        SettingItem(
            SettingsKey.MAX_CONCURRENT_TASKS, R.string.settings_max_concurrent_tasks, R.string.settings_max_concurrent_tasks_hint,
            SettingControl.Number(
                value.maxConcurrentTasks.toFloat(),
                AgentPreferences.MIN_MAX_CONCURRENT_TASKS.toFloat(),
                AgentPreferences.MAX_MAX_CONCURRENT_TASKS.toFloat(),
                step = 1f, decimals = 0,
            ),
        ),
        SettingItem(
            SettingsKey.MODEL_CALL_BUDGET, R.string.settings_model_call_budget, R.string.settings_model_call_budget_hint,
            SettingControl.Number(
                value.modelCallBudget.toFloat(),
                AgentPreferences.MIN_MODEL_CALL_BUDGET.toFloat(),
                AgentPreferences.MAX_MODEL_CALL_BUDGET.toFloat(),
                step = 1f, decimals = 0,
            ),
        ),
        SettingItem(
            SettingsKey.MODEL_REPEAT_LIMIT, R.string.settings_model_repeat_limit, R.string.settings_model_repeat_limit_hint,
            SettingControl.Number(
                value.modelRepeatLimit.toFloat(),
                AgentPreferences.MIN_MODEL_REPEAT_LIMIT.toFloat(),
                AgentPreferences.MAX_MODEL_REPEAT_LIMIT.toFloat(),
                step = 1f, decimals = 0,
            ),
        ),
        SettingItem(
            SettingsKey.MODEL_RUN_TIMEOUT_SECONDS, R.string.settings_model_run_timeout_seconds, R.string.settings_model_run_timeout_seconds_hint,
            SettingControl.Number(
                value.modelRunTimeoutSeconds.toFloat(),
                AgentPreferences.MIN_MODEL_RUN_TIMEOUT_SECONDS.toFloat(),
                AgentPreferences.MAX_MODEL_RUN_TIMEOUT_SECONDS.toFloat(),
                step = 30f, decimals = 0, unitRes = R.string.settings_unit_seconds,
            ),
        ),
        SettingItem(
            SettingsKey.PROACTIVE_PROFILE, R.string.settings_proactive_profile,
            summaryRes = R.string.settings_proactive_unavailable,
            control = SettingControl.Toggle(false),
            enabled = false,
        ),
        SettingItem(
            SettingsKey.CURRENT_CAPABILITIES, R.string.settings_capabilities_title,
            control = SettingControl.Action(ACTION_CURRENT_CAPABILITIES, ""),
        ),
        SettingItem(
            SettingsKey.LOCAL_TASK_DETAILS, R.string.settings_task_details,
            control = SettingControl.Action(ACTION_LOCAL_TASK_DETAILS, ""),
        ),
        SettingItem(
            SettingsKey.OWNER_ARTIFACTS, R.string.settings_owner_artifacts,
            control = SettingControl.Action(ACTION_OWNER_ARTIFACTS, ownerArtifactsStatus),
        ),
    ),
)

@StringRes
private fun executionProfileLabelRes(profile: ExecutionProfile): Int = when (profile) {
    ExecutionProfile.LITE -> R.string.settings_execution_profile_lite
    ExecutionProfile.BALANCED -> R.string.settings_execution_profile_balanced
    ExecutionProfile.HIGH -> R.string.settings_execution_profile_high
    ExecutionProfile.ULTRA -> R.string.settings_execution_profile_ultra
    ExecutionProfile.LAB -> R.string.settings_execution_profile_lab
    ExecutionProfile.FRONTIER -> R.string.settings_execution_profile_frontier
}

/** 全部行（扁平化）：终端要一个不分区的总表，路由要按 key 找行。 */
fun List<SettingSection>.allItems(): List<SettingItem> = flatMap { it.items }

/** 按 key 找行；找不到返回 null（路由里出现了已删除的键时不该崩）。 */
fun List<SettingSection>.itemOf(key: SettingsKey): SettingItem? =
    firstNotNullOfOrNull { section -> section.items.firstOrNull { it.key == key } }

/** 按 key 找它所属的分区（详情页返回上一层用）。 */
fun List<SettingSection>.sectionOfKey(key: SettingsKey): SettingSection? =
    firstOrNull { section -> section.items.any { it.key == key } }

/** 推理努力档位的文案资源。枚举本体在 agent 包，不带资源（它属于请求体语义）。 */
@StringRes
private fun reasoningEffortLabel(effort: ReasoningEffort): Int = when (effort) {
    ReasoningEffort.NONE -> R.string.settings_reasoning_off
    ReasoningEffort.LOW -> R.string.settings_reasoning_low
    ReasoningEffort.MEDIUM -> R.string.settings_reasoning_medium
    ReasoningEffort.HIGH -> R.string.settings_reasoning_high
}

/** 回答风格档位的文案资源。 */
@StringRes
private fun replyStyleLabel(style: ReplyStyle): Int = when (style) {
    ReplyStyle.CONCISE -> R.string.settings_reply_concise
    ReplyStyle.BALANCED -> R.string.settings_reply_balanced
    ReplyStyle.DETAILED -> R.string.settings_reply_detailed
}

/**
 * 触发型动作行的 id（[SettingControl.Action.actionId]）。
 *
 * 它不是偏好键、不落盘，只是两套外壳分发的凭据：数据层说"这一行是个动作、动作叫什么"，
 * 外壳按名字决定点下去发生什么。写成常量而不是两处各写一遍裸字符串，
 * 是因为漏改一处时症状是"点了没反应"（最容易被当成手势失效查半天）。
 */
const val ACTION_FETCH_MODELS: String = "fetch_models"
const val ACTION_MODEL_REVIEW: String = "model_review"
const val ACTION_EXTENSIONS: String = "extensions_open"
const val ACTION_LOCAL_PTY: String = "local_pty"
const val ACTION_ABOUT = "about"
const val ACTION_LEGACY_HISTORY_MIGRATION = "legacy_history_migration"
const val ACTION_OWNER_ARTIFACTS = "owner_artifacts"
const val ACTION_CURRENT_CAPABILITIES = "current_capabilities"
const val ACTION_LOCAL_TASK_DETAILS = "local_task_details"
const val ACTION_REMINDERS: String = "reminders_manage"

/** 诊断摘要导出（[SettingsKey.DIAG_EXPORT]）。 */
const val ACTION_DIAG_EXPORT: String = "diag_export"

/** 网络自检（[SettingsKey.NET_DIAG]）。 */
const val ACTION_NET_DIAG: String = "net_diag"

private fun gestureActionOptions(): List<ChoiceOption> = listOf(
    ChoiceOption(GestureAction.NONE.storageKey, R.string.settings_gesture_none),
    ChoiceOption(GestureAction.STOP_TURN.storageKey, R.string.settings_gesture_stop),
    ChoiceOption(GestureAction.SWITCH_MODEL.storageKey, R.string.settings_gesture_switch_model),
    ChoiceOption(GestureAction.FORGET_REMEMBERED.storageKey, R.string.settings_gesture_forget_shell),
)

internal fun protocolStorageKey(protocol: ApiProtocol): String = when (protocol) {
    ApiProtocol.OPENAI_CHAT -> "OPENAI"
    ApiProtocol.OPENAI_RESPONSES -> "OPENAI_RESPONSES"
    ApiProtocol.ANTHROPIC_MESSAGES -> "ANTHROPIC"
    ApiProtocol.GEMINI_NATIVE -> "GEMINI"
    ApiProtocol.AZURE_OPENAI -> "AZURE"
}

const val RETRY_BACKOFF_STEP_MS = 500f
const val NET_DIAG_TIMEOUT_STEP_MS = 1000f
const val MCP_PAGES_MIN = 1f
const val MCP_PAGES_MAX = 10f
const val STREAM_INTERVAL_STEP_MS = 8f
const val STREAM_CHARS_STEP = 4f
const val KEEP_TURNS_MIN = 1f
const val KEEP_TURNS_MAX = 50f
const val TOOL_RESULT_STEP_CHARS = 500f
const val SHELL_TIMEOUT_MIN_SECONDS = 5f
const val SHELL_TIMEOUT_MAX_SECONDS = 120f
const val ALLOW_THRESHOLD_MAX = 0.95f
const val ALLOW_THRESHOLD_STEP = 0.05f
const val MATRIX_SPACING_MIN_DP = 4f
const val MATRIX_SPACING_MAX_DP = 32f
const val MATRIX_SPACING_STEP_DP = 2f

/** 重看新手引导（[SettingsKey.ONBOARDING_REPLAY]）：把"已看过"置回 false，主界面随即切回引导页。 */
const val ACTION_REPLAY_ONBOARDING: String = "replay_onboarding"

/**
 * 分区卡副标题里的「N/M active」（工具分区用）。
 *
 * 分母**必须从真实开关行数出来**：0.0.0.323 新增「闹钟与倒计时」时，这里原先手写了四个字段 +
 * 字面量 "4"，于是根页静默显示 "2/4 active" 而分区里其实有 5 个开关 —— 数字看着没坏， * 但已经不对了。改成从 [buildSettingsSections] 的 TOOLS 分区里数，以后加开关不需要人记得改这里。
 */
fun toolsToggleSummary(sections: List<SettingSection>, activeLabel: String = "active"): String {
    val toggles = sections
        .firstOrNull { it.id == SettingsSectionId.TOOLS }
        ?.items
        ?.mapNotNull { it.control as? SettingControl.Toggle }
        .orEmpty()
    return "${toggles.count { it.on }}/${toggles.size} $activeLabel"
}

/** 密钥掩码：固定八个中点，长度不泄露真实位数。 */
const val MASKED_SECRET: String = "••••••••"

/** 未设置时的占位（可见文案由资源给出，这里只做键）。 */
const val UNMASKED_EMPTY: String = ""

const val TIME_SECONDS_MIN = 10f
const val TIME_SECONDS_MAX = 180f
const val TIMEOUT_STEP_SECONDS = 5f

const val RETRIES_MIN = 0f
const val RETRIES_MAX = 3f
const val RETRIES_STEP = 1f

const val TEMPERATURE_MIN = 0f
const val TEMPERATURE_MAX = 2f
const val TEMPERATURE_STEP = 0.1f

const val TOP_P_MIN = 0.05f
const val TOP_P_MAX = 1f
const val TOP_P_STEP = 0.05f

/** 256 起：更小的上限会把正常长度的回答硬截断（AgentPreferences 的原注释）。 */
const val MAX_OUTPUT_MIN = 256f
const val MAX_OUTPUT_MAX = 8192f
const val MAX_OUTPUT_STEP = 256f

const val CONTEXT_TURNS_MIN = 1f
const val CONTEXT_TURNS_MAX = 200f
const val CONTEXT_TURNS_STEP = 1f

const val COMPRESS_MIN = 0.3f
const val COMPRESS_MAX = 0.95f
const val COMPRESS_STEP = 0.05f

const val TTS_RATE_MIN = 0.5f
const val TTS_RATE_MAX = 2f
const val TTS_RATE_STEP = 0.1f

const val TTS_VOLUME_MIN = 0.1f
const val TTS_VOLUME_MAX = 1f
const val TTS_VOLUME_STEP = 0.05f

const val ROTARY_GAIN_MIN = 0.5f
const val ROTARY_GAIN_MAX = 3f
const val ROTARY_GAIN_STEP = 0.25f

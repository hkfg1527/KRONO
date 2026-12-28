package com.example.myapplication.agent

import android.content.Context
import android.content.SharedPreferences
import com.example.myapplication.agent.mcp.McpClient
import com.example.myapplication.agent.net.DiagnosticTimeouts
import com.example.myapplication.agent.remote.ConsoleAuthThrottle
import com.example.myapplication.agent.remote.ConsoleJson
import com.example.myapplication.agent.net.NetworkDiagnostics
import com.example.myapplication.presentation.ui.StreamingThrottle
import com.example.myapplication.presentation.ui.settings.ClockFormat
import com.example.myapplication.presentation.ui.settings.HapticAmplitude
import com.example.myapplication.presentation.ui.settings.SessionRetention
import com.example.myapplication.presentation.ui.settings.TtsInterruptMode
import com.example.myapplication.agent.contract.MemoryFactBook
import com.example.myapplication.agent.contract.SecurityMode
import com.example.myapplication.appearance.SettingsStyle
import com.example.myapplication.voice.AsrLanguage
import com.example.myapplication.voice.AsrProviderId
import com.example.myapplication.voice.AsrSettings

enum class RuntimeMode { STANDARD, DETACHED }

enum class RootChannel { OFF, STRICT, MAXIMUM }

/**
 * Agent 与表盘偏好设置持久化仓库
 */
class AgentPreferences internal constructor(private val prefs: SharedPreferences) {

    /** 生产入口：真机只有这一个存储后端，[prefs] 注入仅为单测提供纯 JVM 接缝。 */
    constructor(context: Context) : this(context.getSharedPreferences(PreferencesName, Context.MODE_PRIVATE))

    var runtimeMode: RuntimeMode
        get() {
            val mode = prefs.getString(KEY_RUNTIME_MODE, RuntimeMode.STANDARD.name)
            return RuntimeMode.entries.firstOrNull { it.name == mode } ?: RuntimeMode.STANDARD
        }
        set(value) = prefs.edit().putString(KEY_RUNTIME_MODE, value.name).apply()

    var rootChannel: RootChannel
        get() {
            val channel = prefs.getString(KEY_ROOT_CHANNEL, RootChannel.OFF.name)
            return RootChannel.entries.firstOrNull { it.name == channel } ?: RootChannel.OFF
        }
        internal set(value) = prefs.edit().putString(KEY_ROOT_CHANNEL, value.name).apply()

    var pythonExtensionEnabled: Boolean
        get() = prefs.getBoolean(KEY_PYTHON_EXTENSION_ENABLED, DEFAULT_PYTHON_EXTENSION_ENABLED)
        set(value) = prefs.edit().putBoolean(KEY_PYTHON_EXTENSION_ENABLED, value).apply()

    var cliExtensionEnabled: Boolean
        get() = prefs.getBoolean(KEY_CLI_EXTENSION_ENABLED, DEFAULT_CLI_EXTENSION_ENABLED)
        set(value) = prefs.edit().putBoolean(KEY_CLI_EXTENSION_ENABLED, value).apply()

    var backgroundTasksEnabled: Boolean
        get() = prefs.getBoolean(KEY_BACKGROUND_TASKS_ENABLED, DEFAULT_BACKGROUND_TASKS_ENABLED)
        set(value) = prefs.edit().putBoolean(KEY_BACKGROUND_TASKS_ENABLED, value).apply()

    var maxConcurrentTasks: Int
        get() = prefs.getInt(KEY_MAX_CONCURRENT_TASKS, DEFAULT_MAX_CONCURRENT_TASKS)
            .coerceIn(MIN_MAX_CONCURRENT_TASKS, MAX_MAX_CONCURRENT_TASKS)
        set(value) = prefs.edit()
            .putInt(KEY_MAX_CONCURRENT_TASKS, value.coerceIn(MIN_MAX_CONCURRENT_TASKS, MAX_MAX_CONCURRENT_TASKS))
            .apply()

    var modelCallBudget: Int
        get() = prefs.getInt(KEY_MODEL_CALL_BUDGET, DEFAULT_MODEL_CALL_BUDGET)
            .coerceIn(MIN_MODEL_CALL_BUDGET, MAX_MODEL_CALL_BUDGET)
        set(value) = prefs.edit()
            .putInt(KEY_MODEL_CALL_BUDGET, value.coerceIn(MIN_MODEL_CALL_BUDGET, MAX_MODEL_CALL_BUDGET))
            .apply()

    var modelRepeatLimit: Int
        get() = prefs.getInt(KEY_MODEL_REPEAT_LIMIT, DEFAULT_MODEL_REPEAT_LIMIT)
            .coerceIn(MIN_MODEL_REPEAT_LIMIT, MAX_MODEL_REPEAT_LIMIT)
        set(value) = prefs.edit()
            .putInt(KEY_MODEL_REPEAT_LIMIT, value.coerceIn(MIN_MODEL_REPEAT_LIMIT, MAX_MODEL_REPEAT_LIMIT))
            .apply()

    var modelRunTimeoutSeconds: Int
        get() = prefs.getInt(KEY_MODEL_RUN_TIMEOUT_SECONDS, DEFAULT_MODEL_RUN_TIMEOUT_SECONDS)
            .coerceIn(MIN_MODEL_RUN_TIMEOUT_SECONDS, MAX_MODEL_RUN_TIMEOUT_SECONDS)
        set(value) = prefs.edit()
            .putInt(KEY_MODEL_RUN_TIMEOUT_SECONDS, value.coerceIn(MIN_MODEL_RUN_TIMEOUT_SECONDS, MAX_MODEL_RUN_TIMEOUT_SECONDS))
            .apply()

    var securityMode: SecurityMode
        get() {
            val stored = prefs.getString("security_mode", SecurityMode.STANDARD.name)
            return SecurityMode.values().firstOrNull { it.name == stored } ?: SecurityMode.STANDARD
        }
        set(value) = prefs.edit().putString("security_mode", value.name).apply()

    /** 唯一的密钥来源：用户在应用设置里填写，绝不参与构建。 */
    var apiKey: String
        get() = prefs.getString("api_key", "") ?: ""
        set(value) = prefs.edit().putString("api_key", value).apply()

    var baseUrl: String
        get() = prefs.getString("base_url", "https://api.deepseek.com") ?: "https://api.deepseek.com"
        set(value) = prefs.edit().putString("base_url", value).apply()

    var modelName: String
        get() = prefs.getString("model_name", "deepseek-chat") ?: "deepseek-chat"
        set(value) = prefs.edit().putString("model_name", value).apply()

    var matrixSpacingDp: Float
        get() = prefs.getFloat("matrix_spacing_dp", 16f)
        set(value) = prefs.edit().putFloat("matrix_spacing_dp", value).apply()

    /** 显示思考过程：关掉后思考胶囊不再出现在时间线上（推理请求本身不变） */
    var showThoughtChain: Boolean
        get() = prefs.getBoolean("show_thought_chain", true)
        set(value) = prefs.edit().putBoolean("show_thought_chain", value).apply()

    var autoExpandThought: Boolean
        get() = prefs.getBoolean("auto_expand_thought", true)
        set(value) = prefs.edit().putBoolean("auto_expand_thought", value).apply()

    var foldThought: Boolean
        get() = prefs.getBoolean("fold_thought", true)
        set(value) = prefs.edit().putBoolean("fold_thought", value).apply()

    var followReply: Boolean
        get() = prefs.getBoolean("follow_reply", true)
        set(value) = prefs.edit().putBoolean("follow_reply", value).apply()

    /** 回答风格：CONCISE / BALANCED / DETAILED，注入系统提示词的表达约束。 */
    var replyStyle: String
        get() = prefs.getString(KEY_REPLY_STYLE, ReplyStyle.DEFAULT_STORAGE)
            ?: ReplyStyle.DEFAULT_STORAGE
        set(value) = prefs.edit().putString(KEY_REPLY_STYLE, value).apply()

    /** 推理努力：LOW / MEDIUM / HIGH，映射到请求体 reasoning_effort；默认中档 */
    var reasoningEffort: String
        get() = prefs.getString("reasoning_effort", ReasoningEffort.DEFAULT_STORAGE)
            ?: ReasoningEffort.DEFAULT_STORAGE
        set(value) = prefs.edit().putString("reasoning_effort", value).apply()

    /** 单次请求的读超时（秒）：默认 40，夹在 10..180。表上网络抖，给得比手机宽。 */
    var requestTimeoutSeconds: Int
        get() = prefs.getInt(KEY_REQUEST_TIMEOUT, DEFAULT_REQUEST_TIMEOUT)
            .coerceIn(MinRequestTimeoutSeconds, MaxRequestTimeoutSeconds)
        set(value) = prefs.edit()
            .putInt(KEY_REQUEST_TIMEOUT, value.coerceIn(MinRequestTimeoutSeconds, MaxRequestTimeoutSeconds))
            .apply()

    /** 网络失败自动重试次数：默认 1 次，0..3。 */
    var requestRetries: Int
        get() = prefs.getInt(KEY_REQUEST_RETRIES, DEFAULT_REQUEST_RETRIES).coerceIn(0, MaxRequestRetries)
        set(value) = prefs.edit().putInt(KEY_REQUEST_RETRIES, value.coerceIn(0, MaxRequestRetries)).apply()

    /** 重试前的退避（毫秒）：默认 800，0..5000。 */
    var retryBackoffMs: Int
        get() = prefs.getInt(KEY_RETRY_BACKOFF, DEFAULT_RETRY_BACKOFF).coerceIn(0, MaxRetryBackoffMs)
        set(value) = prefs.edit().putInt(KEY_RETRY_BACKOFF, value.coerceIn(0, MaxRetryBackoffMs)).apply()

    // ===================== 四个真实可调的数值项 =====================
    // 每一项都有真实消费点（流式节流 / run_shell 上限 / 审批滑杆 / TTS 语速）；
    // 读写两侧都夹取 —— 越界值落在盘上会让消费点永远为真或永远为假，等于把功能关死。

    /** 流式合帧间隔（毫秒）：默认 32，夹在 8..200。 */
    var streamEmitIntervalMs: Int
        get() = prefs.getInt(KEY_STREAM_EMIT_INTERVAL_MS, DEFAULT_STREAM_EMIT_INTERVAL_MS)
            .coerceIn(MinStreamEmitIntervalMs, MaxStreamEmitIntervalMs)
        set(value) = prefs.edit()
            .putInt(
                KEY_STREAM_EMIT_INTERVAL_MS,
                value.coerceIn(MinStreamEmitIntervalMs, MaxStreamEmitIntervalMs)
            )
            .apply()

    /** 攒够几个字才提交一帧（4..40），与合帧间隔一起决定流式手感。 */
    var streamEmitChars: Int
        get() = prefs.getInt(KEY_STREAM_EMIT_CHARS, StreamingThrottle.DEFAULT_CHARS_PER_EMIT_THRESHOLD)
            .coerceIn(StreamingThrottle.MIN_STREAM_EMIT_CHARS, StreamingThrottle.MAX_STREAM_EMIT_CHARS)
        set(value) = prefs.edit()
            .putInt(
                KEY_STREAM_EMIT_CHARS,
                value.coerceIn(StreamingThrottle.MIN_STREAM_EMIT_CHARS, StreamingThrottle.MAX_STREAM_EMIT_CHARS)
            )
            .apply()

    /** 空转收口轮次（2..8）：同一份调用连续重复到第几轮停手。 */
    var idleSpinStopAfter: Int
        get() = prefs.getInt(KEY_IDLE_SPIN_STOP_AFTER, AgentLoopPolicy.IDLE_SPIN_STOP_AFTER)
            .coerceIn(AgentLoopPolicy.MIN_IDLE_SPIN_STOP, AgentLoopPolicy.MAX_IDLE_SPIN_STOP)
        set(value) = prefs.edit()
            .putInt(
                KEY_IDLE_SPIN_STOP_AFTER,
                value.coerceIn(AgentLoopPolicy.MIN_IDLE_SPIN_STOP, AgentLoopPolicy.MAX_IDLE_SPIN_STOP)
            )
            .apply()
    /** 单条记忆长度上限（40..240）：超长记忆会把系统提示词的长度预算吃掉大半。 */
    var memoryMaxFactLength: Int
        get() = prefs.getInt(KEY_MEMORY_MAX_FACT_LENGTH, MemoryFactBook.MAX_FACT_LENGTH)
            .coerceIn(MemoryFactBook.MIN_FACT_LENGTH, MemoryFactBook.MAX_FACT_LENGTH_LIMIT)
        set(value) = prefs.edit()
            .putInt(
                KEY_MEMORY_MAX_FACT_LENGTH,
                value.coerceIn(MemoryFactBook.MIN_FACT_LENGTH, MemoryFactBook.MAX_FACT_LENGTH_LIMIT)
            )
            .apply()

    /** 子代理最大层数：0 = 关闭（工具不出现），1 = 允许一层（默认）。 */
    var subagentMaxDepth: Int
        get() = prefs.getInt(KEY_SUBAGENT_MAX_DEPTH, SubAgentPolicy.MAX_DEPTH)
            .coerceIn(0, SubAgentPolicy.MAX_DEPTH)
        set(value) = prefs.edit()
            .putInt(KEY_SUBAGENT_MAX_DEPTH, value.coerceIn(0, SubAgentPolicy.MAX_DEPTH))
            .apply()

    /** 控制台锁定窗口（分钟，1..60）：连续错误达到上限后封禁该来源多久。 */
    var consoleLockoutMinutes: Long
        get() = prefs.getLong(KEY_CONSOLE_LOCKOUT_MINUTES, DEFAULT_CONSOLE_LOCKOUT_MINUTES)
            .coerceIn(MIN_CONSOLE_LOCKOUT_MINUTES, MAX_CONSOLE_LOCKOUT_MINUTES)
        set(value) = prefs.edit()
            .putLong(
                KEY_CONSOLE_LOCKOUT_MINUTES,
                value.coerceIn(MIN_CONSOLE_LOCKOUT_MINUTES, MAX_CONSOLE_LOCKOUT_MINUTES)
            )
            .apply()

    /** run_shell 的默认执行上限（毫秒）：默认 15000，夹在 [ShellPolicy] 已有的 MIN/MAX 上。 */
    var shellCommandTimeoutMs: Long
        get() = prefs.getLong(KEY_SHELL_COMMAND_TIMEOUT_MS, DEFAULT_SHELL_COMMAND_TIMEOUT_MS)
            .coerceIn(ShellPolicy.MIN_TIMEOUT_MS, ShellPolicy.MAX_TIMEOUT_MS)
        set(value) = prefs.edit()
            .putLong(
                KEY_SHELL_COMMAND_TIMEOUT_MS,
                value.coerceIn(ShellPolicy.MIN_TIMEOUT_MS, ShellPolicy.MAX_TIMEOUT_MS)
            )
            .apply()

    /** 审批滑杆的放行阈值：默认 0.85，夹在 0.5..0.98。 */
    var approvalAllowThreshold: Float
        get() = prefs.getFloat(KEY_APPROVAL_ALLOW_THRESHOLD, DEFAULT_APPROVAL_ALLOW_THRESHOLD)
            .coerceIn(MinApprovalAllowThreshold, MaxApprovalAllowThreshold)
        set(value) = prefs.edit()
            .putFloat(
                KEY_APPROVAL_ALLOW_THRESHOLD,
                value.coerceIn(MinApprovalAllowThreshold, MaxApprovalAllowThreshold)
            )
            .apply()

    /** 播报语速：默认 1.0（引擎原始语速），夹在 0.5..2.0。 */
    var ttsSpeechRate: Float
        get() = prefs.getFloat(KEY_TTS_SPEECH_RATE, DEFAULT_TTS_SPEECH_RATE)
            .coerceIn(MinTtsSpeechRate, MaxTtsSpeechRate)
        set(value) = prefs.edit()
            .putFloat(KEY_TTS_SPEECH_RATE, value.coerceIn(MinTtsSpeechRate, MaxTtsSpeechRate))
            .apply()

    /**
     * 播报音量（0..1）：每次合成前交给 TextToSpeech.setVolume。
     *
     * 手表外放还要再乘系统媒体音量；这里的偏好是给这一条播报再压一层 —— 夜里降到 0.3 不会吵到人。
     */
    var ttsVolume: Float
        get() = prefs.getFloat(KEY_TTS_VOLUME, DEFAULT_TTS_VOLUME)
            .coerceIn(MIN_TTS_VOLUME, MAX_TTS_VOLUME)
        set(value) = prefs.edit()
            .putFloat(KEY_TTS_VOLUME, value.coerceIn(MIN_TTS_VOLUME, MAX_TTS_VOLUME))
            .apply()

    /** 播报队列语义（存枚举名，未知值退回打断）。 */
    var ttsQueueMode: TtsQueueMode
        get() = TtsQueueMode.fromStorage(prefs.getString(KEY_TTS_QUEUE_MODE, null))
        set(value) = prefs.edit().putString(KEY_TTS_QUEUE_MODE, value.name).apply()

    /**
     * 播报打断策略：回答内部逐句送播时，新句是打断正在播的那句还是排队（存枚举名）。
     *
     * 与上一条 [ttsQueueMode] 正交：那条管"整条回答"顶不顶掉上一轮，这条管"句子到达"。
     * 未知值退回 QUEUE —— 不打断是更保守的一侧。
     */
    var ttsInterruptMode: TtsInterruptMode
        get() = TtsInterruptMode.fromStorage(prefs.getString("tts_interrupt_mode", null))
        set(value) = prefs.edit().putString("tts_interrupt_mode", value.name).apply()

    /**
     * 顶部时钟的时间制式（存枚举名，未知值退回 24 小时制）。
     *
     * 默认必须是 24 小时制：0.0.0.321 之前顶部时钟硬编码 `"HH:mm"`，升级不能把所有人的时钟改样。
     */
    var clockFormat: ClockFormat
        get() = ClockFormat.fromStorage(prefs.getString("clock_format", null))
        set(value) = prefs.edit().putString("clock_format", value.name).apply()

    /**
     * 会话自动清理的保留天数：0 = 不清理，可选 7 / 30 / 90。
     *
     * 读写两侧都过 [SessionRetention]：盘上出现 12、-1 这类不在档位里的值时一律读成 0（不清理）。
     * 清理动作**还没有接线**，判定函数在同包的 `shouldKeep`（纯函数，有单测），
     * 这样即使值被写坏也只会导致"不清理"，不会误删。
     */
    var sessionRetentionDays: Int
        get() = SessionRetention.fromDays(prefs.getInt("session_retention_days", SessionRetention.OFF.days)).days
        set(value) = prefs.edit()
            .putInt("session_retention_days", SessionRetention.fromDays(value).days)
            .apply()

    /** 仅 WiFi 下发起请求：默认关。开着时蜂窝网络会直接给出可读回执。 */
    var wifiOnlyRequests: Boolean
        get() = prefs.getBoolean(KEY_WIFI_ONLY, DEFAULT_WIFI_ONLY)
        set(value) = prefs.edit().putBoolean(KEY_WIFI_ONLY, value).apply()

    /** 触觉反馈：默认开。关掉后所有震动（含确认震动）都不再触发。 */
    var hapticsEnabled: Boolean
        get() = prefs.getBoolean(KEY_HAPTICS, DEFAULT_HAPTICS)
        set(value) = prefs.edit().putBoolean(KEY_HAPTICS, value).apply()

    /**
     * 无级触觉强度；旧安装若还没有浮点键，则从三档设置迁移。
     * 每次写入也同步旧枚举键，保证旧控制台和导入数据仍可读取。
     */
    var hapticStrength: Float
        get() {
            val raw = prefs.getFloat(KEY_HAPTIC_STRENGTH, DEFAULT_HAPTIC_STRENGTH)
            val resolved = if (prefs.contains(KEY_HAPTIC_STRENGTH)) raw else hapticAmplitude.scale
            return if (resolved.isFinite()) {
                resolved.coerceIn(MIN_HAPTIC_STRENGTH, MAX_HAPTIC_STRENGTH)
            } else {
                DEFAULT_HAPTIC_STRENGTH
            }
        }
        set(value) {
            val clamped = if (value.isFinite()) {
                value.coerceIn(MIN_HAPTIC_STRENGTH, MAX_HAPTIC_STRENGTH)
            } else {
                DEFAULT_HAPTIC_STRENGTH
            }
            prefs.edit()
                .putFloat(KEY_HAPTIC_STRENGTH, clamped)
                .putString(KEY_HAPTIC_AMPLITUDE, HapticAmplitude.nearest(clamped).name)
                .apply()
        }

    /** 旧三档兼容键（存枚举名，未知值退回标准档）。 */
    var hapticAmplitude: HapticAmplitude
        get() = HapticAmplitude.fromStorage(prefs.getString(KEY_HAPTIC_AMPLITUDE, null))
        set(value) = prefs.edit()
            .putString(KEY_HAPTIC_AMPLITUDE, value.name)
            .putFloat(KEY_HAPTIC_STRENGTH, value.scale)
            .apply()

    /** 底栏从变淡到自动收起的时长（毫秒），夹 1000..8000。 */
    var bottomBarAutoHideMs: Long
        get() = prefs.getLong(KEY_BOTTOM_BAR_AUTO_HIDE_MS, DEFAULT_BOTTOM_BAR_AUTO_HIDE_MS)
            .coerceIn(MIN_BOTTOM_BAR_AUTO_HIDE_MS, MAX_BOTTOM_BAR_AUTO_HIDE_MS)
        set(value) = prefs.edit()
            .putLong(KEY_BOTTOM_BAR_AUTO_HIDE_MS, value.coerceIn(MIN_BOTTOM_BAR_AUTO_HIDE_MS, MAX_BOTTOM_BAR_AUTO_HIDE_MS))
            .apply()

    /**
     * 表冠滚动增益：一格刻度换算成多少像素位移的倍数。
     *
     * 1.0 = 库默认手感；调大转一格走得更远（适合习惯快滚的人），调小更细腻。
     */
    var rotaryScrollGain: Float
        get() = prefs.getFloat(KEY_ROTARY_SCROLL_GAIN, DEFAULT_ROTARY_SCROLL_GAIN)
            .coerceIn(MIN_ROTARY_SCROLL_GAIN, MAX_ROTARY_SCROLL_GAIN)
        set(value) = prefs.edit()
            .putFloat(KEY_ROTARY_SCROLL_GAIN, value.coerceIn(MIN_ROTARY_SCROLL_GAIN, MAX_ROTARY_SCROLL_GAIN))
            .apply()
    /** 设置页外观预设：界面外壳读它，导入导出与控制台也按名字搬运。 */
    var settingsStyle: SettingsStyle
        get() = SettingsStyle.fromStorage(prefs.getString(KEY_SETTINGS_STYLE, DEFAULT_SETTINGS_STYLE))
        set(value) = prefs.edit().putString(KEY_SETTINGS_STYLE, value.name).apply()

    /**
     * 已经真正执行过的工具名：大卡片档用它算「已调用 / 已注册」的圆环比例。
     *
     * 存成一串逗号分隔的名字而不是字符串集合：默认值因此是一个命名常量，
     * 与其它字段的 DEFAULT_* 约定一致，也便于导入导出时逐字段搬运。
     */
    var calledToolNames: Set<String>
        get() {
            val raw = prefs.getString(KEY_CALLED_TOOLS, DEFAULT_CALLED_TOOLS) ?: DEFAULT_CALLED_TOOLS
            return raw.split(",").filter { it.isNotBlank() }.toSet()
        }
        set(value) = prefs.edit().putString(KEY_CALLED_TOOLS, value.joinToString(",")).apply()

    /** 最近一次构建出来的工具清单条数：注册数由注册表自己写，界面不重复数一遍。 */
    var registeredToolCount: Int
        get() = prefs.getInt(KEY_REGISTERED_TOOLS, DEFAULT_REGISTERED_TOOLS)
        set(value) = prefs.edit().putInt(KEY_REGISTERED_TOOLS, value).apply()

    /** 记一次工具调用：同名工具只留一个名字，重复调用不会让圆环虚高。 */
    fun recordToolCall(name: String) {
        if (name.isBlank()) return
        val current = calledToolNames
        if (name in current) return
        calledToolNames = current + name
    }

    var ultraSaving: Boolean
        get() = prefs.getBoolean("ultra_saving", false)
        set(value) = prefs.edit().putBoolean("ultra_saving", value).apply()

    var hasWatchedIntro: Boolean
        get() = prefs.getBoolean("has_watched_intro", hasCompletedOnboarding)
        set(value) = prefs.edit().putBoolean("has_watched_intro", value).apply()

    var hasCompletedOnboarding: Boolean
        get() = prefs.getBoolean("has_completed_onboarding", false)
        set(value) = prefs.edit().putBoolean("has_completed_onboarding", value).apply()

    var temperature: Float
        get() = prefs.getFloat("temperature", 0.7f).coerceIn(MIN_TEMPERATURE, MAX_TEMPERATURE)
        set(value) = prefs.edit()
            .putFloat("temperature", value.coerceIn(MIN_TEMPERATURE, MAX_TEMPERATURE))
            .apply()

    /**
     * 核采样 top_p（0.05..1.0）。0.9 以下会明显收窄候选词，答得更稳但更死板。
     *
     * 默认 1.0 = 不裁剪候选集（与 temperature 正交：温度改形状，top_p 改范围）。
     */
    var samplingTopP: Float
        get() = SamplingPolicy.clampTopP(prefs.getFloat(KEY_SAMPLING_TOP_P, DEFAULT_SAMPLING_TOP_P))
        set(value) = prefs.edit()
            .putFloat(KEY_SAMPLING_TOP_P, SamplingPolicy.clampTopP(value))
            .apply()

    var mcpEndpoint: String
        get() = prefs.getString("mcp_endpoint", "http://127.0.0.1:8000/sse") ?: "http://127.0.0.1:8000/sse"
        set(value) = prefs.edit().putString("mcp_endpoint", value).apply()

    var isMcpEnabled: Boolean
        get() = prefs.getBoolean("is_mcp_enabled", true)
        set(value) = prefs.edit().putBoolean("is_mcp_enabled", value).apply()

    var customSystemPrompt: String
        get() = prefs.getString("custom_system_prompt", "") ?: ""
        set(value) = prefs.edit().putString("custom_system_prompt", value).apply()

    /**
     * 上下文轮数预算。夹在 [MIN_CONTEXT_TURNS]..[MAX_CONTEXT_TURNS]：
     * 控制台把它的下限写在字段表里（min=0），而这里以前不夹取 ——
     * `takeLast(0)` 会**静默丢掉全部历史**，负数/超大值则直接抛 `IllegalArgumentException`，
     * 被上层吞成"网络异常"，用户完全看不出真正原因。
     */
    var maxContextTurns: Int
        get() = prefs.getInt("max_context_turns", DEFAULT_CONTEXT_TURNS)
            .coerceIn(MIN_CONTEXT_TURNS, MAX_CONTEXT_TURNS)
        set(value) = prefs.edit()
            .putInt("max_context_turns", value.coerceIn(MIN_CONTEXT_TURNS, MAX_CONTEXT_TURNS))
            .apply()

    /** 默认 2048：300 会把正常长度的回复硬截断 */
    var maxOutputTokens: Int
        get() = prefs.getInt("max_output_tokens", DEFAULT_MAX_OUTPUT_TOKENS)
            .coerceIn(MIN_MAX_OUTPUT_TOKENS, MAX_MAX_OUTPUT_TOKENS)
        set(value) = prefs.edit()
            .putInt("max_output_tokens", value.coerceIn(MIN_MAX_OUTPUT_TOKENS, MAX_MAX_OUTPUT_TOKENS))
            .apply()

    /** 工具结果回灌给模型前的字符上限（500..50000），默认 8000 ≈ 一张长截图 OCR 的量。 */
    var toolResultMaxChars: Int
        get() = ToolOutputPolicy.clampMaxChars(
            prefs.getInt(KEY_TOOL_RESULT_MAX_CHARS, DEFAULT_TOOL_RESULT_MAX_CHARS)
        )
        set(value) = prefs.edit()
            .putInt(KEY_TOOL_RESULT_MAX_CHARS, ToolOutputPolicy.clampMaxChars(value))
            .apply()

    /** MCP tools/list 分页上限（1..10）：远端游标无限翻页时不能把工具循环拖住。 */
    var mcpMaxToolPages: Int
        get() = prefs.getInt(KEY_MCP_MAX_TOOL_PAGES, McpClient.MAX_TOOL_PAGES)
            .coerceIn(McpClient.MIN_TOOL_PAGES, McpClient.MAX_TOOL_PAGE_LIMIT)
        set(value) = prefs.edit()
            .putInt(
                KEY_MCP_MAX_TOOL_PAGES,
                value.coerceIn(McpClient.MIN_TOOL_PAGES, McpClient.MAX_TOOL_PAGE_LIMIT)
            )
            .apply()

    /** 网络体检探测超时（1000..10000 毫秒），见 DiagnosticTimeouts。 */
    var netDiagTimeoutMs: Int
        get() = prefs.getInt(KEY_NET_DIAG_TIMEOUT_MS, NetworkDiagnostics.TCP_TIMEOUT_MS)
            .coerceIn(DiagnosticTimeouts.MIN_MS, DiagnosticTimeouts.MAX_MS)
        set(value) = prefs.edit()
            .putInt(KEY_NET_DIAG_TIMEOUT_MS, value.coerceIn(DiagnosticTimeouts.MIN_MS, DiagnosticTimeouts.MAX_MS))
            .apply()

    /** 控制台令牌连续错误上限（3..10 次），达到后按 ConsoleAuthThrottle 的锁定窗口封禁该来源。 */
    var consoleMaxFailures: Int
        get() = prefs.getInt(KEY_CONSOLE_MAX_FAILURES, ConsoleAuthThrottle.MAX_FAILURES)
            .coerceIn(MIN_CONSOLE_MAX_FAILURES, MAX_CONSOLE_MAX_FAILURES)
        set(value) = prefs.edit()
            .putInt(KEY_CONSOLE_MAX_FAILURES, value.coerceIn(MIN_CONSOLE_MAX_FAILURES, MAX_CONSOLE_MAX_FAILURES))
            .apply()

    /** 子代理读取超时（15000..180000 毫秒）：远端慢时先丢子代理，不拖住主循环。 */
    var subagentReadTimeoutMs: Long
        get() = prefs.getLong(KEY_SUBAGENT_READ_TIMEOUT_MS, DEFAULT_SUBAGENT_READ_TIMEOUT_MS)
            .coerceIn(MIN_SUBAGENT_READ_TIMEOUT_MS, MAX_SUBAGENT_READ_TIMEOUT_MS)
        set(value) = prefs.edit()
            .putLong(
                KEY_SUBAGENT_READ_TIMEOUT_MS,
                value.coerceIn(MIN_SUBAGENT_READ_TIMEOUT_MS, MAX_SUBAGENT_READ_TIMEOUT_MS)
            )
            .apply()

    var streamMode: Boolean
        get() = prefs.getBoolean("stream_mode", true)
        set(value) = prefs.edit().putBoolean("stream_mode", value).apply()

    var cachedRemoteModels: String
        get() = prefs.getString("cached_remote_models", "deepseek-chat,deepseek-reasoner") ?: "deepseek-chat,deepseek-reasoner"
        set(value) = prefs.edit().putString("cached_remote_models", value).apply()

    /**
     * 缓存里的模型清单是否来自端点实拉。
     *
     * false 时 [cachedRemoteModels] 只可能是内置默认名或旧版本写入的值，
     * 界面据此把内置默认名标成「Built-in default」，不当成用户真实可用的模型。
     */
    var modelCatalogFromRemote: Boolean
        get() = prefs.getBoolean("model_catalog_from_remote", false)
        set(value) = prefs.edit().putBoolean("model_catalog_from_remote", value).apply()

    var toolPersonalEnabled: Boolean
        get() = prefs.getBoolean("tool_personal_enabled", true)
        set(value) = prefs.edit().putBoolean("tool_personal_enabled", value).apply()

    var toolPlanningEnabled: Boolean
        get() = prefs.getBoolean("tool_planning_enabled", true)
        set(value) = prefs.edit().putBoolean("tool_planning_enabled", value).apply()

    var toolWorkspaceEnabled: Boolean
        get() = prefs.getBoolean("tool_workspace_enabled", true)
        set(value) = prefs.edit().putBoolean("tool_workspace_enabled", value).apply()

    var toolMonitorEnabled: Boolean
        get() = prefs.getBoolean("tool_monitor_enabled", true)
        set(value) = prefs.edit().putBoolean("tool_monitor_enabled", value).apply()

    var toolDeviceStatusEnabled: Boolean
        get() = prefs.getBoolean("tool_device_status_enabled", true)
        set(value) = prefs.edit().putBoolean("tool_device_status_enabled", value).apply()

    var toolVibrateEnabled: Boolean
        get() = prefs.getBoolean("tool_vibrate_enabled", true)
        set(value) = prefs.edit().putBoolean("tool_vibrate_enabled", value).apply()

    var toolMatrixDensityEnabled: Boolean
        get() = prefs.getBoolean("tool_matrix_density_enabled", true)
        set(value) = prefs.edit().putBoolean("tool_matrix_density_enabled", value).apply()

    var toolPowerModeEnabled: Boolean
        get() = prefs.getBoolean("tool_power_mode_enabled", true)
        set(value) = prefs.edit().putBoolean("tool_power_mode_enabled", value).apply()

    var toolWeatherEnabled: Boolean
        get() = prefs.getBoolean("tool_weather_enabled", true)
        set(value) = prefs.edit().putBoolean("tool_weather_enabled", value).apply()

    var toolWebSearchEnabled: Boolean
        get() = prefs.getBoolean("tool_web_search_enabled", true)
        set(value) = prefs.edit().putBoolean("tool_web_search_enabled", value).apply()

    /**
     * 闹钟 / 倒计时工具（`set_alarm` / `start_timer`）。
     *
     * 关掉时两个工具都不进清单：它们会把 intent 交给系统时钟应用，属于"会改变设备状态"的一类，
     * 与振动/点阵/电源同口径由用户可控。默认开 —— 这是手表上最常用的一类动作。
     */
    var toolClockEnabled: Boolean
        get() = prefs.getBoolean("tool_clock_enabled", true)
        set(value) = prefs.edit().putBoolean("tool_clock_enabled", value).apply()

    /** 日程工具（`create_calendar_event`）：交付方式是打开日历应用的新建界面，本应用不直写日历库。 */
    var toolCalendarEnabled: Boolean
        get() = prefs.getBoolean("tool_calendar_enabled", true)
        set(value) = prefs.edit().putBoolean("tool_calendar_enabled", value).apply()

    /** Agent 自写工具账本：整块 JSON 落盘，define_tool 写入、每次拼工具清单时读回。 */
    var selfDefinedTools: String
        get() = prefs.getString(KEY_SELF_DEFINED_TOOLS, "") ?: ""
        set(value) = prefs.edit().putString(KEY_SELF_DEFINED_TOOLS, value).apply()

    /** Lux 终端的快捷位：换行分隔的命令清单，用户自己攒的常用命令。 */
    var luxSavedCommands: String
        get() = prefs.getString(KEY_LUX_SAVED_COMMANDS, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LUX_SAVED_COMMANDS, value).apply()

    /** 会话级"记住此命令"清单：整块 JSON 落盘，命中即跳过审批；破坏性命令永不写入。 */
    var rememberedShellCommands: String
        get() = when (rootChannel) {
            RootChannel.OFF -> prefs.getString(KEY_REMEMBERED_SHELL_COMMANDS, "")
            RootChannel.STRICT -> prefs.getString(KEY_REMEMBERED_SHELL_COMMANDS_ROOT_STRICT, "")
            RootChannel.MAXIMUM -> prefs.getString(KEY_REMEMBERED_SHELL_COMMANDS_ROOT_MAXIMUM, "")
        } ?: ""
        set(value) = prefs.edit().putString(rememberedShellCommandsKey(rootChannel), value).apply()

    private fun rememberedShellCommandsKey(channel: RootChannel): String = when (channel) {
        RootChannel.OFF -> KEY_REMEMBERED_SHELL_COMMANDS
        RootChannel.STRICT -> KEY_REMEMBERED_SHELL_COMMANDS_ROOT_STRICT
        RootChannel.MAXIMUM -> KEY_REMEMBERED_SHELL_COMMANDS_ROOT_MAXIMUM
    }

    fun selfDefinedToolList(): List<SelfDefinedTool> = SelfDefinedToolCodec.decode(selfDefinedTools)

    fun saveSelfDefinedTools(tools: List<SelfDefinedTool>) {
        selfDefinedTools = SelfDefinedToolCodec.encode(tools)
    }

    fun rememberedShellCommandList(): List<String> = RememberedCommandCodec.decode(rememberedShellCommands)

    /**
     * 记住一条命令。返回是否真的记住了：破坏性命令、空命令与满额清单都拒绝写入，
     * 于是"记住"永远不可能成为绕过危险命令的入口。
     */
    fun rememberShellCommand(command: String): Boolean {
        val key = ShellPolicy.normalize(command)
        if (key.isEmpty()) return false
        val danger = ShellPolicy.dangerOf(key)
        if (danger == ShellDanger.DESTRUCTIVE) return false
        // Root STRICT only remembers commands classified as read-only.
        if (rootChannel == RootChannel.STRICT && danger != ShellDanger.SAFE) return false
        val current = rememberedShellCommandList()
        if (current.any { ShellPolicy.normalize(it) == key }) return true
        if (current.size >= MaxRememberedShellCommands) return false
        rememberedShellCommands = RememberedCommandCodec.encode(current + key)
        return true
    }

    /** 清空记住清单：设置页的显式"忘掉全部"入口与手势动作共用。 */
    fun forgetRememberedShellCommands() {
        RootChannel.entries.forEach { channel ->
            prefs.edit().putString(rememberedShellCommandsKey(channel), "").apply()
        }
    }

    /**
     * 已记住的命令条数。
     *
     * 存在的理由是"上限不可见"：清单满 [MaxRememberedShellCommands] 条之后
     * [rememberShellCommand] 会静默返回 false，用户以为记住了、其实命令照旧走审批。
     * 设置面把当前条数与上限一起显示，满额时用 Warning 色点明。
     */
    val rememberedShellCommandCount: Int
        get() = rememberedShellCommandList().size

    /** 记住清单是否已满：满额后新的"记住"一律被拒绝。 */
    val rememberedShellCommandsFull: Boolean
        get() = rememberedShellCommandCount >= MaxRememberedShellCommands

    /** 语音转写总开关：关闭时上层直接给出中文提示，不发起任何录音或网络请求 */
    var asrEnabled: Boolean
        get() = prefs.getBoolean(KEY_ASR_ENABLED, DEFAULT_ASR_ENABLED)
        set(value) = prefs.edit().putBoolean(KEY_ASR_ENABLED, value).apply()

    /** 语音服务厂商，持久化为 AsrProviderId.storageKey 字符串 */
    var asrProvider: String
        get() = prefs.getString(KEY_ASR_PROVIDER, DEFAULT_ASR_PROVIDER) ?: DEFAULT_ASR_PROVIDER
        set(value) = prefs.edit().putString(KEY_ASR_PROVIDER, value).apply()

    var baiduApiKey: String
        get() = prefs.getString(KEY_ASR_BAIDU_API_KEY, DEFAULT_ASR_KEY) ?: DEFAULT_ASR_KEY
        set(value) = prefs.edit().putString(KEY_ASR_BAIDU_API_KEY, value).apply()

    var baiduSecretKey: String
        get() = prefs.getString(KEY_ASR_BAIDU_SECRET_KEY, DEFAULT_ASR_KEY) ?: DEFAULT_ASR_KEY
        set(value) = prefs.edit().putString(KEY_ASR_BAIDU_SECRET_KEY, value).apply()

    /** 识别语言，存百度 dev_pid 数值（1537 普通话 / 1737 英语 / 1637 粤语 / 1837 四川话） */
    var asrDevPid: Int
        get() = prefs.getInt(KEY_ASR_DEV_PID, DEFAULT_ASR_DEV_PID)
        set(value) = prefs.edit().putInt(KEY_ASR_DEV_PID, value).apply()

    /** 动画特效总开关：关闭后点阵不再呼吸/冲击波、审批流光与按钮弹性一并降级为直接切换 */
    var animationsEnabled: Boolean
        get() = prefs.getBoolean(KEY_ANIMATIONS_ENABLED, DEFAULT_ANIMATIONS_ENABLED)
        set(value) = prefs.edit().putBoolean(KEY_ANIMATIONS_ENABLED, value).apply()

    /**
     * 子代理模式开关。可留但不等于生效：是否真的放行由 SubAgentPolicy.isEffective 判定
     * （只有专家模式 + 本开关打开才生效），避免"开关能拨但没效果"散落成两处判断。
     */
    var subAgentEnabled: Boolean
        get() = prefs.getBoolean(KEY_SUB_AGENT_ENABLED, DEFAULT_SUB_AGENT_ENABLED)
        set(value) = prefs.edit().putBoolean(KEY_SUB_AGENT_ENABLED, value).apply()

    // ===================== 本轮新增的手表设置项 =====================
    // 键名全部沿用网页控制台的 camelCase 字段名：控制台写同一个键，表端只回显，两侧共用一份真值。

    /** 自动播报回答：把助手回复读出来（与「启用语音识别」独立，识别是入、播报是出）。 */
    var autoSpeakReplies: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SPEAK_REPLIES, DEFAULT_AUTO_SPEAK_REPLIES)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SPEAK_REPLIES, value).apply()

    /** 边说边显示文字：识别中间结果实时上屏；关闭后只在最终结果出现时刷新。 */
    var asrLiveTranscript: Boolean
        get() = prefs.getBoolean(KEY_ASR_LIVE_TRANSCRIPT, DEFAULT_ASR_LIVE_TRANSCRIPT)
        set(value) = prefs.edit().putBoolean(KEY_ASR_LIVE_TRANSCRIPT, value).apply()

    /** 允许模型调用 Provider 托管的联网搜索（关闭时只用内置检索）。 */
    var providerManagedSearchEnabled: Boolean
        get() = prefs.getBoolean(KEY_PROVIDER_MANAGED_SEARCH, DEFAULT_PROVIDER_MANAGED_SEARCH)
        set(value) = prefs.edit().putBoolean(KEY_PROVIDER_MANAGED_SEARCH, value).apply()

    /** 默认启用思考：新会话默认带上推理请求（与只控制显示的 [showThoughtChain] 不同）。 */
    var defaultThinkingEnabled: Boolean
        get() = prefs.getBoolean(KEY_DEFAULT_THINKING, DEFAULT_DEFAULT_THINKING)
        set(value) = prefs.edit().putBoolean(KEY_DEFAULT_THINKING, value).apply()

    /** 长期记忆总开关：关闭后不读不写长期记忆库。 */
    var memoryEnabled: Boolean
        get() = prefs.getBoolean(KEY_MEMORY_ENABLED, DEFAULT_MEMORY_ENABLED)
        set(value) = prefs.edit().putBoolean(KEY_MEMORY_ENABLED, value).apply()

    /** 自动压缩上下文：占用超过阈值后自动压缩历史，关掉则只在用户手动触发时压缩。 */
    var autoCompressContext: Boolean
        get() = prefs.getBoolean(KEY_AUTO_COMPRESS_CONTEXT, DEFAULT_AUTO_COMPRESS_CONTEXT)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_COMPRESS_CONTEXT, value).apply()

    /** 图片识别（多模态 Vision）：允许选图并随请求附带降采样 image_url。 */
    var visionEnabled: Boolean
        get() = prefs.getBoolean(KEY_VISION_ENABLED, DEFAULT_VISION_ENABLED)
        set(value) = prefs.edit().putBoolean(KEY_VISION_ENABLED, value).apply()

    /**
     * 压缩阈值：上下文占用超过"轮数预算 × 该比例"才开始压缩历史。
     *
     * 写入时按 [CompressPolicy.clampThreshold] 夹到 0.3..0.95：网页控制台可以写任意浮点，
     * 越界值落在盘上会让 [CompressPolicy.shouldCompress] 永远为真或永远为假，等于把功能关死。
     */
    var historyCompressThreshold: Float
        get() = prefs.getFloat(KEY_HISTORY_COMPRESS_THRESHOLD, DEFAULT_HISTORY_COMPRESS_THRESHOLD)
        set(value) = prefs.edit()
            .putFloat(KEY_HISTORY_COMPRESS_THRESHOLD, CompressPolicy.clampThreshold(value))
            .apply()

    /** 工具审批策略三档：全部确认 / 只确认风险项 / 从不确认（网页 tools.toolApprovalPolicy 同键）。 */
    var toolApprovalPolicy: ToolApprovalPolicy
        get() = ToolApprovalPolicy.fromStorage(
            prefs.getString(KEY_TOOL_APPROVAL_POLICY, DEFAULT_TOOL_APPROVAL_POLICY.storageKey)
        )
        set(value) = prefs.edit().putString(KEY_TOOL_APPROVAL_POLICY, value.storageKey).apply()

    /** 沙箱等级三档：只读 / 工作区 / 全权限，决定工具调用能触碰的范围（网页 dialog.sandboxLevel 同键）。 */
    var sandboxLevel: SandboxLevel
        get() = SandboxLevel.fromStorage(
            prefs.getString(KEY_SANDBOX_LEVEL, DEFAULT_SANDBOX_LEVEL.storageKey)
        )
        set(value) = prefs.edit().putString(KEY_SANDBOX_LEVEL, value.storageKey).apply()

    /** 长按绑定：手势落点由 [GestureBindingGate] 解析，默认不绑定任何动作。 */
    var longPressAction: GestureAction
        get() = GestureAction.fromStorage(
            prefs.getString(KEY_LONG_PRESS_ACTION, DEFAULT_LONG_PRESS_ACTION.storageKey)
        )
        set(value) = prefs.edit().putString(KEY_LONG_PRESS_ACTION, value.storageKey).apply()

    var doubleTapAction: GestureAction
        get() = GestureAction.fromStorage(
            prefs.getString(KEY_DOUBLE_TAP_ACTION, DEFAULT_DOUBLE_TAP_ACTION.storageKey)
        )
        set(value) = prefs.edit().putString(KEY_DOUBLE_TAP_ACTION, value.storageKey).apply()

    var sideKeyShortAction: GestureAction
        get() = GestureAction.fromStorage(
            prefs.getString(KEY_SIDE_KEY_SHORT_ACTION, DEFAULT_SIDE_KEY_SHORT_ACTION.storageKey)
        )
        set(value) = prefs.edit().putString(KEY_SIDE_KEY_SHORT_ACTION, value.storageKey).apply()

    var sideKeyLongAction: GestureAction
        get() = GestureAction.fromStorage(
            prefs.getString(KEY_SIDE_KEY_LONG_ACTION, DEFAULT_SIDE_KEY_LONG_ACTION.storageKey)
        )
        set(value) = prefs.edit().putString(KEY_SIDE_KEY_LONG_ACTION, value.storageKey).apply()

    /** 四条手势绑定的整体快照：一次读完，避免解析出一半新一半旧的组合。 */
    fun gestureBindings(): GestureBindings = GestureBindings(
        longPress = longPressAction,
        doubleTap = doubleTapAction,
        sideKeyShort = sideKeyShortAction,
        sideKeyLong = sideKeyLongAction
    )

    /** 简洁模式：压掉次要装饰文案与次级说明行。 */
    var compactMode: Boolean
        get() = prefs.getBoolean(KEY_COMPACT_MODE, DEFAULT_COMPACT_MODE)
        set(value) = prefs.edit().putBoolean(KEY_COMPACT_MODE, value).apply()

    // ===================== 专家 / 高级配置项 =====================

    var modelConfigsJson: String
        get() = prefs.getString(KEY_MODEL_CONFIGS_JSON, DEFAULT_MODEL_CONFIGS_JSON) ?: DEFAULT_MODEL_CONFIGS_JSON
        set(value) = prefs.edit().putString(KEY_MODEL_CONFIGS_JSON, value).apply()

    var contextWindowTokens: Int
        get() = prefs.getInt(KEY_CONTEXT_WINDOW_TOKENS, DEFAULT_CONTEXT_WINDOW_TOKENS).coerceAtLeast(1024)
        set(value) = prefs.edit().putInt(KEY_CONTEXT_WINDOW_TOKENS, value.coerceAtLeast(1024)).apply()

    var keepLastTurns: Int
        get() = prefs.getInt(KEY_KEEP_LAST_TURNS, DEFAULT_KEEP_LAST_TURNS).coerceIn(1, MAX_CONTEXT_TURNS)
        set(value) = prefs.edit().putInt(KEY_KEEP_LAST_TURNS, value.coerceIn(1, MAX_CONTEXT_TURNS)).apply()

    var compactStrategy: String
        get() = prefs.getString(KEY_COMPACT_STRATEGY, DEFAULT_COMPACT_STRATEGY) ?: DEFAULT_COMPACT_STRATEGY
        set(value) = prefs.edit().putString(KEY_COMPACT_STRATEGY, value).apply()

    var summaryModel: String
        get() = prefs.getString(KEY_SUMMARY_MODEL, DEFAULT_SUMMARY_MODEL) ?: DEFAULT_SUMMARY_MODEL
        set(value) = prefs.edit().putString(KEY_SUMMARY_MODEL, value).apply()

    var maxAgentSteps: Int
        get() = prefs.getInt(KEY_MAX_AGENT_STEPS, DEFAULT_MAX_AGENT_STEPS)
            .coerceIn(StepBudgetGate.MIN_MAX_STEPS, StepBudgetGate.MAX_MAX_STEPS)
        set(value) = prefs.edit()
            .putInt(KEY_MAX_AGENT_STEPS, value.coerceIn(StepBudgetGate.MIN_MAX_STEPS, StepBudgetGate.MAX_MAX_STEPS))
            .apply()

    var toolRulesJson: String
        get() = prefs.getString(KEY_TOOL_RULES_JSON, DEFAULT_TOOL_RULES_JSON) ?: DEFAULT_TOOL_RULES_JSON
        set(value) = prefs.edit().putString(KEY_TOOL_RULES_JSON, value).apply()

    var mcpHeadersJson: String
        get() = prefs.getString(KEY_MCP_HEADERS_JSON, DEFAULT_MCP_HEADERS_JSON) ?: DEFAULT_MCP_HEADERS_JSON
        set(value) = prefs.edit().putString(KEY_MCP_HEADERS_JSON, value).apply()

    var mcpDisabledToolsJson: String
        get() = prefs.getString(KEY_MCP_DISABLED_TOOLS_JSON, DEFAULT_MCP_DISABLED_TOOLS_JSON) ?: DEFAULT_MCP_DISABLED_TOOLS_JSON
        set(value) = prefs.edit().putString(KEY_MCP_DISABLED_TOOLS_JSON, value).apply()

    var promptPresetsJson: String
        get() = prefs.getString(KEY_PROMPT_PRESETS_JSON, DEFAULT_PROMPT_PRESETS_JSON) ?: DEFAULT_PROMPT_PRESETS_JSON
        set(value) = prefs.edit().putString(KEY_PROMPT_PRESETS_JSON, value).apply()

    var activePromptPresetId: String
        get() = prefs.getString(KEY_ACTIVE_PROMPT_PRESET_ID, DEFAULT_ACTIVE_PROMPT_PRESET_ID) ?: DEFAULT_ACTIVE_PROMPT_PRESET_ID
        set(value) = prefs.edit().putString(KEY_ACTIVE_PROMPT_PRESET_ID, value).apply()

    var subagentIdleSpinLimit: Int
        get() = prefs.getInt(KEY_SUBAGENT_IDLE_SPIN_LIMIT, DEFAULT_SUBAGENT_IDLE_SPIN_LIMIT)
            .coerceIn(AgentLoopPolicy.MIN_IDLE_SPIN_STOP, AgentLoopPolicy.MAX_IDLE_SPIN_STOP)
        set(value) = prefs.edit()
            .putInt(
                KEY_SUBAGENT_IDLE_SPIN_LIMIT,
                value.coerceIn(AgentLoopPolicy.MIN_IDLE_SPIN_STOP, AgentLoopPolicy.MAX_IDLE_SPIN_STOP)
            )
            .apply()

    var imageDetail: String
        get() = prefs.getString(KEY_IMAGE_DETAIL, DEFAULT_IMAGE_DETAIL) ?: DEFAULT_IMAGE_DETAIL
        set(value) = prefs.edit().putString(KEY_IMAGE_DETAIL, value).apply()

    var parallelToolCalls: Boolean
        get() = prefs.getBoolean(KEY_PARALLEL_TOOL_CALLS, DEFAULT_PARALLEL_TOOL_CALLS)
        set(value) = prefs.edit().putBoolean(KEY_PARALLEL_TOOL_CALLS, value).apply()

    var customHeadersJson: String
        get() = prefs.getString(KEY_CUSTOM_HEADERS_JSON, DEFAULT_CUSTOM_HEADERS_JSON) ?: DEFAULT_CUSTOM_HEADERS_JSON
        set(value) = prefs.edit().putString(KEY_CUSTOM_HEADERS_JSON, value).apply()

    var proxyUrl: String
        get() = prefs.getString(KEY_PROXY_URL, DEFAULT_PROXY_URL) ?: DEFAULT_PROXY_URL
        set(value) = prefs.edit().putString(KEY_PROXY_URL, value).apply()

    /** 多供应商 Profile 账本；纯逻辑在 [ProviderProfileBook]，这里只负责整块读写。 */
    fun providerProfiles(): ProviderProfileBook =
        ProviderProfileCodec.decode(prefs.getString(KEY_PROVIDER_PROFILES, null))

    /** 整块落盘：Profile 与 activeProfileId 同存一个键，避免两处状态互相错位。 */
    fun saveProviderProfiles(book: ProviderProfileBook) {
        prefs.edit().putString(KEY_PROVIDER_PROFILES, ProviderProfileCodec.encode(book)).apply()
    }

    /** 以当前单值字段为模板复制出一套 Profile（名称留空时按序号自动命名）。 */
    fun createProviderProfileFromCurrent(name: String = ""): ProviderProfileBook {
        val book = providerProfiles()
        val activeCfg = ModelConfigCodec.decode(modelConfigsJson).findById(modelName)
        val protocolStr = when (activeCfg?.protocol) {
            ApiProtocol.ANTHROPIC_MESSAGES -> "ANTHROPIC"
            ApiProtocol.GEMINI_NATIVE -> "GEMINI"
            ApiProtocol.OPENAI_RESPONSES -> "OPENAI_RESPONSES"
            ApiProtocol.AZURE_OPENAI -> "AZURE_OPENAI"
            else -> ProviderProfile.DEFAULT_API_PROTOCOL
        }
        val next = book.add(
            ProviderProfile(
                id = providerProfileId(),
                name = name.ifBlank { "配置 " + (book.profiles.size + 1) },
                baseUrl = baseUrl,
                apiKey = apiKey,
                modelName = modelName,
                apiProtocol = protocolStr,
                customHeadersJson = customHeadersJson,
                proxyUrl = proxyUrl,
            )
        )
        saveProviderProfiles(next)
        return next
    }

    fun renameProviderProfile(id: String, name: String): ProviderProfileBook {
        val next = providerProfiles().rename(id, name)
        saveProviderProfiles(next)
        return next
    }

    fun deleteProviderProfile(id: String): ProviderProfileBook {
        val next = providerProfiles().remove(id)
        saveProviderProfiles(next)
        return next
    }

    /**
     * 一键套用：把 Profile 的连接、密钥、模型、自定义请求头与代理写回生效字段并记为 active。
     * 返回实际写入的端点，null 表示该 Profile 已不存在。
     */
    fun applyProviderProfile(id: String): ProviderEndpoint? {
        val book = providerProfiles()
        val profile = book.profiles.firstOrNull { it.id == id } ?: return null
        val resolvedKey = profile.apiKey.ifBlank { profile.apiKeys.firstOrNull().orEmpty() }
        val endpoint = ProviderEndpoint(
            baseUrl = profile.baseUrl,
            apiKey = resolvedKey,
            modelName = profile.modelName,
        )
        baseUrl = endpoint.baseUrl
        apiKey = endpoint.apiKey
        modelName = endpoint.modelName
        customHeadersJson = profile.customHeadersJson
        proxyUrl = profile.proxyUrl
        saveProviderProfiles(book.select(id))
        return endpoint
    }

    /** 供语音链路使用的不可变配置快照，隔离 SharedPreferences 依赖 */
    fun asrSettings(): AsrSettings = AsrSettings(
        enabled = asrEnabled,
        providerId = AsrProviderId.fromStorage(asrProvider),
        baiduApiKey = baiduApiKey,
        baiduSecretKey = baiduSecretKey,
        language = AsrLanguage.fromDevPid(asrDevPid)
    )

    fun resetAll() {
        prefs.edit().clear().apply()
    }

    companion object {
        const val KEY_RUNTIME_MODE = "runtime_mode"
        const val KEY_ROOT_CHANNEL = "root_channel"
        const val KEY_PYTHON_EXTENSION_ENABLED = "python_extension_enabled"
        const val DEFAULT_PYTHON_EXTENSION_ENABLED = false
        const val KEY_CLI_EXTENSION_ENABLED = "cli_extension_enabled"
        const val DEFAULT_CLI_EXTENSION_ENABLED = false
        const val KEY_BACKGROUND_TASKS_ENABLED = "background_tasks_enabled"
        const val DEFAULT_BACKGROUND_TASKS_ENABLED = false
        const val KEY_MAX_CONCURRENT_TASKS = "max_concurrent_tasks"
        const val DEFAULT_MAX_CONCURRENT_TASKS = 1
        const val MIN_MAX_CONCURRENT_TASKS = 1
        const val MAX_MAX_CONCURRENT_TASKS = 3
        const val KEY_MODEL_CALL_BUDGET = "model_call_budget"
        const val DEFAULT_MODEL_CALL_BUDGET = 8
        const val MIN_MODEL_CALL_BUDGET = 1
        const val MAX_MODEL_CALL_BUDGET = 32
        const val KEY_MODEL_REPEAT_LIMIT = "model_repeat_limit"
        const val DEFAULT_MODEL_REPEAT_LIMIT = 3
        const val MIN_MODEL_REPEAT_LIMIT = 1
        const val MAX_MODEL_REPEAT_LIMIT = 5
        const val KEY_MODEL_RUN_TIMEOUT_SECONDS = "model_run_timeout_seconds"
        const val DEFAULT_MODEL_RUN_TIMEOUT_SECONDS = 120
        const val MIN_MODEL_RUN_TIMEOUT_SECONDS = 30
        const val MAX_MODEL_RUN_TIMEOUT_SECONDS = 600

        const val DEFAULT_MAX_OUTPUT_TOKENS = 2048
        // 温度与输出上限的区间：手表页、网页控制台、存储三处同源（ConsoleBoundsConsistencyTest 守）。
        const val MIN_TEMPERATURE = 0f
        const val MAX_TEMPERATURE = 2f
        const val MIN_MAX_OUTPUT_TOKENS = 256
        const val MAX_MAX_OUTPUT_TOKENS = 8192
        const val KEY_TOOL_RESULT_MAX_CHARS = "tool_result_max_chars"
        const val KEY_MCP_MAX_TOOL_PAGES = "mcp_max_tool_pages"
        const val KEY_NET_DIAG_TIMEOUT_MS = "net_diag_timeout_ms"
        const val KEY_CONSOLE_MAX_FAILURES = "console_max_failures"
        const val MIN_CONSOLE_MAX_FAILURES = 3
        const val MAX_CONSOLE_MAX_FAILURES = 10
        const val KEY_SUBAGENT_READ_TIMEOUT_MS = "subagent_read_timeout_ms"
        const val DEFAULT_SUBAGENT_READ_TIMEOUT_MS = 60_000L
        const val MIN_SUBAGENT_READ_TIMEOUT_MS = 15_000L
        const val MAX_SUBAGENT_READ_TIMEOUT_MS = 180_000L
        const val DEFAULT_TOOL_RESULT_MAX_CHARS = 8000
        const val MIN_TOOL_RESULT_CHARS = 500
        const val MAX_TOOL_RESULT_CHARS = 50000
        const val KEY_SAMPLING_TOP_P = "sampling_top_p"
        const val DEFAULT_SAMPLING_TOP_P = 1.0f
        const val MIN_SAMPLING_TOP_P = 0.05f
        const val MAX_SAMPLING_TOP_P = 1.0f
        /**
         * 长期记忆条目的硬上限。
         *
         * remember_fact 是唯一的写入方，超限一律拒绝并回 memory_full —— 没有上限的记忆库
         * 会把每一轮请求的系统提示词撑爆。控制台那条「记忆条数上限」滑杆尚未接线，
         * 真正的闸门是这里这个常量。
         */
        const val MAX_MEMORY_FACTS = 50

        const val PreferencesName = "agent_prefs"

        const val KEY_AUTO_SPEAK_REPLIES = "autoSpeakReplies"
        const val KEY_ASR_LIVE_TRANSCRIPT = "asrLiveTranscript"
        const val KEY_PROVIDER_MANAGED_SEARCH = "providerManagedSearchEnabled"
        const val KEY_REPLY_STYLE = "replyStyle"

        /** 工具调用账本与注册数：大卡片档的圆环数据源。 */
        internal const val KEY_CALLED_TOOLS = "called_tool_names"
        internal const val KEY_REGISTERED_TOOLS = "registered_tool_count"
        internal const val KEY_SETTINGS_STYLE = "settings_style"
        /** 默认档只从枚举取，不再手写名字：收敛枚举时少一处会漏改的真源。 */
        internal val DEFAULT_SETTINGS_STYLE = SettingsStyle.Default.name

        /** 网络与触觉四件套：键、默认值、上下限都具名，避免四处散落字面量。 */
        const val KEY_REQUEST_TIMEOUT = "requestTimeoutSeconds"
        const val KEY_REQUEST_RETRIES = "requestRetries"
        const val KEY_RETRY_BACKOFF = "retryBackoffMs"
        const val KEY_WIFI_ONLY = "wifiOnlyRequests"
        const val KEY_HAPTICS = "hapticsEnabled"
        const val KEY_HAPTIC_AMPLITUDE = "haptic_amplitude"
        const val KEY_HAPTIC_STRENGTH = "haptic_strength"
        const val DEFAULT_HAPTIC_STRENGTH = 0.35f
        const val MIN_HAPTIC_STRENGTH = 0.05f
        const val MAX_HAPTIC_STRENGTH = 1f
        const val KEY_BOTTOM_BAR_AUTO_HIDE_MS = "bottom_bar_auto_hide_ms"
        const val DEFAULT_BOTTOM_BAR_AUTO_HIDE_MS = 3000L
        const val MIN_BOTTOM_BAR_AUTO_HIDE_MS = 1000L
        const val MAX_BOTTOM_BAR_AUTO_HIDE_MS = 8000L

        /** 上下文轮数预算的合法区间：控制台字段表的下限是 0，落到表端必须夹住（0 会丢光历史）。 */
        const val DEFAULT_CONTEXT_TURNS = 30
        const val MIN_CONTEXT_TURNS = 1

        /** 上界给到 200 轮：再多也不该由手表进程去承载，压缩策略会在更早的位置触发。 */
        const val MAX_CONTEXT_TURNS = 200
        const val KEY_ROTARY_SCROLL_GAIN = "rotary_scroll_gain"
        const val DEFAULT_ROTARY_SCROLL_GAIN = 1f
        const val MIN_ROTARY_SCROLL_GAIN = 0.5f
        const val MAX_ROTARY_SCROLL_GAIN = 3f
        const val DEFAULT_REQUEST_TIMEOUT = 40
        const val DEFAULT_REQUEST_RETRIES = 1
        const val DEFAULT_RETRY_BACKOFF = 800
        const val DEFAULT_WIFI_ONLY = false
        const val DEFAULT_HAPTICS = true
        const val MinRequestTimeoutSeconds = 10
        const val MaxRequestTimeoutSeconds = 180
        const val MaxRequestRetries = 3
        const val MaxRetryBackoffMs = 5000

        /** 本轮四个数值项的键：与偏好字段同名；不进可移植键白名单，也不进网页控制台字段表。 */
        const val KEY_STREAM_EMIT_INTERVAL_MS = "stream_emit_interval_ms"
        const val KEY_STREAM_EMIT_CHARS = "stream_emit_chars"
        const val KEY_IDLE_SPIN_STOP_AFTER = "idle_spin_stop_after"
        const val KEY_MEMORY_MAX_FACT_LENGTH = "memory_max_fact_length"
        const val MAX_CONSOLE_LOCKOUT_MINUTES = 60L
        const val MIN_CONSOLE_LOCKOUT_MINUTES = 1L
        const val DEFAULT_CONSOLE_LOCKOUT_MINUTES = 1L
        const val KEY_CONSOLE_LOCKOUT_MINUTES = "console_lockout_minutes"
        const val KEY_SUBAGENT_MAX_DEPTH = "subagent_max_depth"
        const val KEY_SHELL_COMMAND_TIMEOUT_MS = "shell_command_timeout_ms"
        const val KEY_APPROVAL_ALLOW_THRESHOLD = "approval_allow_threshold"
        const val KEY_TTS_SPEECH_RATE = "tts_speech_rate"

        const val DEFAULT_STREAM_EMIT_INTERVAL_MS = 32
        const val DEFAULT_SHELL_COMMAND_TIMEOUT_MS = ShellPolicy.DEFAULT_TIMEOUT_MS
        const val DEFAULT_APPROVAL_ALLOW_THRESHOLD = 0.85f
        const val DEFAULT_TTS_SPEECH_RATE = 1.0f
        const val KEY_TTS_VOLUME = "tts_volume"
        const val KEY_TTS_QUEUE_MODE = "tts_queue_mode"
        const val DEFAULT_TTS_VOLUME = 0.8f
        const val MIN_TTS_VOLUME = 0.1f
        const val MAX_TTS_VOLUME = 1f
        const val MinStreamEmitIntervalMs = 8
        const val MaxStreamEmitIntervalMs = 200
        const val MinApprovalAllowThreshold = 0.5f
        const val MaxApprovalAllowThreshold = 0.98f
        const val MinTtsSpeechRate = 0.5f
        const val MaxTtsSpeechRate = 2.0f
        internal const val DEFAULT_CALLED_TOOLS = ""
        internal const val DEFAULT_REGISTERED_TOOLS = 0
        const val KEY_DEFAULT_THINKING = "defaultThinking"
        const val KEY_MEMORY_ENABLED = "memoryEnabled"
        const val KEY_AUTO_COMPRESS_CONTEXT = "autoCompressContext"
        const val KEY_COMPACT_MODE = "compactMode"
        const val KEY_VISION_ENABLED = "visionEnabled"

        const val DEFAULT_AUTO_SPEAK_REPLIES = false
        const val DEFAULT_ASR_LIVE_TRANSCRIPT = true
        const val DEFAULT_PROVIDER_MANAGED_SEARCH = false
        const val DEFAULT_DEFAULT_THINKING = true
        const val DEFAULT_MEMORY_ENABLED = true
        const val DEFAULT_AUTO_COMPRESS_CONTEXT = true
        const val DEFAULT_COMPACT_MODE = false
        const val DEFAULT_VISION_ENABLED = true

        const val KEY_HISTORY_COMPRESS_THRESHOLD = "historyCompressThreshold"
        const val KEY_TOOL_APPROVAL_POLICY = "toolApprovalPolicy"
        const val KEY_SANDBOX_LEVEL = "sandboxLevel"
        const val KEY_LONG_PRESS_ACTION = "longPressAction"
        const val KEY_DOUBLE_TAP_ACTION = "doubleTapAction"
        const val KEY_SIDE_KEY_SHORT_ACTION = "sideKeyShortAction"
        const val KEY_SIDE_KEY_LONG_ACTION = "sideKeyLongAction"

        const val DEFAULT_HISTORY_COMPRESS_THRESHOLD = CompressPolicy.DefaultThreshold
        val DEFAULT_TOOL_APPROVAL_POLICY = ToolApprovalPolicy.RISKY
        val DEFAULT_SANDBOX_LEVEL = SandboxLevel.FULL
        val DEFAULT_LONG_PRESS_ACTION = GestureAction.NONE
        val DEFAULT_DOUBLE_TAP_ACTION = GestureAction.NONE
        val DEFAULT_SIDE_KEY_SHORT_ACTION = GestureAction.NONE
        val DEFAULT_SIDE_KEY_LONG_ACTION = GestureAction.NONE

        const val KEY_ASR_ENABLED = "asr_enabled"
        const val KEY_ASR_PROVIDER = "asr_provider"
        const val KEY_ASR_BAIDU_API_KEY = "asr_baidu_api_key"
        const val KEY_ASR_BAIDU_SECRET_KEY = "asr_baidu_secret_key"
        const val KEY_ASR_DEV_PID = "asr_dev_pid"

        const val DEFAULT_ASR_ENABLED = false
        const val DEFAULT_ASR_PROVIDER = "SYSTEM"
        const val DEFAULT_ASR_DEV_PID = 1537
        const val DEFAULT_ASR_KEY = ""

        /** 控制台字段名与网页端一致，改名前先对 console 侧同步。 */
        const val KEY_SELF_DEFINED_TOOLS = "self_defined_tools"
        const val KEY_LUX_SAVED_COMMANDS = "lux_saved_commands"

        const val KEY_REMEMBERED_SHELL_COMMANDS = "remembered_shell_commands"
        const val KEY_REMEMBERED_SHELL_COMMANDS_ROOT_STRICT = "remembered_shell_commands_root_strict"
        const val KEY_REMEMBERED_SHELL_COMMANDS_ROOT_MAXIMUM = "remembered_shell_commands_root_maximum"

        /** 记住清单上限：手表上不宜无限膨胀，满额后新的"记住"直接不生效。 */
        const val MaxRememberedShellCommands = 20

        const val KEY_ANIMATIONS_ENABLED = "animationsEnabled"
        const val KEY_PROVIDER_PROFILES = "provider_profiles"
        const val KEY_SUB_AGENT_ENABLED = "subAgentEnabled"

        const val DEFAULT_ANIMATIONS_ENABLED = true
        const val DEFAULT_SUB_AGENT_ENABLED = false

        const val KEY_MODEL_CONFIGS_JSON = "modelConfigsJson"
        const val KEY_CONTEXT_WINDOW_TOKENS = "contextWindowTokens"
        const val KEY_KEEP_LAST_TURNS = "keepLastTurns"
        const val KEY_COMPACT_STRATEGY = "compactStrategy"
        const val KEY_SUMMARY_MODEL = "summaryModel"
        const val KEY_MAX_AGENT_STEPS = "maxAgentSteps"
        const val KEY_TOOL_RULES_JSON = "toolRulesJson"
        const val KEY_MCP_HEADERS_JSON = "mcpHeadersJson"
        const val KEY_MCP_DISABLED_TOOLS_JSON = "mcpDisabledToolsJson"
        const val KEY_PROMPT_PRESETS_JSON = "promptPresetsJson"
        const val KEY_ACTIVE_PROMPT_PRESET_ID = "activePromptPresetId"
        const val KEY_SUBAGENT_IDLE_SPIN_LIMIT = "subagentIdleSpinLimit"
        const val KEY_IMAGE_DETAIL = "imageDetail"
        const val KEY_PARALLEL_TOOL_CALLS = "parallelToolCalls"
        const val KEY_CUSTOM_HEADERS_JSON = "customHeaders"
        const val KEY_PROXY_URL = "proxyUrl"

        const val DEFAULT_MODEL_CONFIGS_JSON = "{}"
        const val DEFAULT_CONTEXT_WINDOW_TOKENS = 64000
        const val DEFAULT_KEEP_LAST_TURNS = 6
        const val DEFAULT_COMPACT_STRATEGY = "summary"
        const val DEFAULT_SUMMARY_MODEL = ""
        const val DEFAULT_MAX_AGENT_STEPS = 24
        const val DEFAULT_TOOL_RULES_JSON = "{}"
        const val DEFAULT_MCP_HEADERS_JSON = "{}"
        const val DEFAULT_MCP_DISABLED_TOOLS_JSON = "[]"
        const val DEFAULT_PROMPT_PRESETS_JSON = "[]"
        const val DEFAULT_ACTIVE_PROMPT_PRESET_ID = ""
        const val DEFAULT_SUBAGENT_IDLE_SPIN_LIMIT = 4
        const val DEFAULT_IMAGE_DETAIL = "auto"
        const val DEFAULT_PARALLEL_TOOL_CALLS = true
        const val DEFAULT_CUSTOM_HEADERS_JSON = "{}"
        const val DEFAULT_PROXY_URL = ""
    }
}

/** Profile 的稳定 id：手表端只用于列表选中与增删，不做任何顺序语义。 */
internal fun providerProfileId(): String =
    java.util.UUID.randomUUID().toString().replace("-", "").take(12)

/** 套用 Profile 时写入的三项单值字段。 */
data class ProviderEndpoint(
    val baseUrl: String,
    val apiKey: String,
    val modelName: String
)

/** 一套供应商配置：一键套用只是把这三项写回既有单值偏好，读取路径完全不变。 */
data class ProviderProfile(
    val id: String,
    val name: String,
    val baseUrl: String,
    val apiKey: String,
    val modelName: String,
    val apiProtocol: String = DEFAULT_API_PROTOCOL,
    val apiKeys: List<String> = emptyList(),
    val customHeadersJson: String = DEFAULT_CUSTOM_HEADERS_JSON,
    val proxyUrl: String = ""
) {
    fun endpoint(): ProviderEndpoint = ProviderEndpoint(
        baseUrl = baseUrl,
        apiKey = apiKey,
        modelName = modelName
    )

    companion object {
        const val DEFAULT_API_PROTOCOL = "openai_chat"
        const val DEFAULT_CUSTOM_HEADERS_JSON = "{}"
    }
}

/**
 * 多供应商 Profile 的纯逻辑账本：不碰 SharedPreferences、不碰 Compose，单测直接钉死
 * 「最多 5 套」「删除掉当前选中项后 activeProfileId 回退」「改名不改选中项」这些硬约束。
 *
 * 每次改动都返回新实例，调用方拿返回值再整块落盘，避免就地改列表造成列表与选中项错位。
 */
data class ProviderProfileBook(
    val profiles: List<ProviderProfile> = emptyList(),
    val activeProfileId: String? = null
) {
    fun active(): ProviderProfile? = profiles.firstOrNull { it.id == activeProfileId }

    /** 新增一套：已满 [MaxProfiles] 套或 id 重复时原样返回。 */
    fun add(profile: ProviderProfile): ProviderProfileBook {
        if (profiles.size >= MaxProfiles) return this
        if (profiles.any { it.id == profile.id }) return this
        return copy(profiles = profiles + profile)
    }

    /** 以当前单值字段为模板新增一套，并立即设为 active。 */
    fun addFromCurrent(name: String, endpoint: ProviderEndpoint, id: String): ProviderProfileBook =
        add(
            ProviderProfile(
                id = id,
                name = name,
                baseUrl = endpoint.baseUrl,
                apiKey = endpoint.apiKey,
                modelName = endpoint.modelName
            )
        ).select(id)

    /** 改名：只动名称，选中项不变；目标不存在或名称为空时原样返回。 */
    fun rename(id: String, name: String): ProviderProfileBook {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return this
        if (profiles.none { it.id == id }) return this
        return copy(
            profiles = profiles.map { if (it.id == id) it.copy(name = trimmed) else it }
        )
    }

    /** 删除：删掉的正是选中项时回退到剩余第一套；删空则选中项置 null。 */
    fun remove(id: String): ProviderProfileBook {
        val remaining = profiles.filterNot { it.id == id }
        if (remaining.size == profiles.size) return this
        val nextActive = if (activeProfileId == id) {
            remaining.firstOrNull()?.id
        } else {
            activeProfileId?.takeIf { active -> remaining.any { it.id == active } }
        }
        return copy(profiles = remaining, activeProfileId = nextActive)
    }

    /** 切换选中项：目标不存在时原样返回。 */
    fun select(id: String): ProviderProfileBook {
        if (profiles.none { it.id == id }) return this
        return copy(activeProfileId = id)
    }

    companion object {
        const val MaxProfiles = 5
    }
}

/**
 * Profile 账本的一行文本编解码。
 *
 * 格式：版本标记 + 选中项 id + 每条记录的五个字段，字段间用 UNIT SEPARATOR、记录间用
 * RECORD SEPARATOR（这两个字符在输入框里敲不出来，用普通分隔符会把 baseUrl 拆坏）。
 * 字段值里的分隔符按 "~~"/"~f"/"~r" 转义，于是任何字符都能原样往返。
 */
object ProviderProfileCodec {
    private const val VersionTag = "v1"
    private const val RecordSeparator = '\u001E'
    private const val FieldSeparator = '\u001F'

    fun encode(book: ProviderProfileBook): String {
        val payload = mapOf(
            "version" to 2,
            "activeProfileId" to book.activeProfileId,
            "profiles" to book.profiles.map { profile ->
                mapOf(
                    "id" to profile.id,
                    "name" to profile.name,
                    "baseUrl" to profile.baseUrl,
                    "apiKey" to profile.apiKey,
                    "modelName" to profile.modelName,
                    "apiProtocol" to profile.apiProtocol,
                    "apiKeys" to profile.apiKeys,
                    "customHeadersJson" to profile.customHeadersJson,
                    "proxyUrl" to profile.proxyUrl
                )
            }
        )
        return ConsoleJson.write(payload)
    }

    fun decode(raw: String?): ProviderProfileBook {
        if (raw.isNullOrEmpty()) return ProviderProfileBook()
        if (raw.trimStart().startsWith("{")) {
            val root = ConsoleJson.parseObject(raw) ?: return ProviderProfileBook()
            val rawProfiles = root["profiles"] as? List<*> ?: return ProviderProfileBook()
            val profiles = rawProfiles.mapNotNull { item ->
                val map = item as? Map<*, *> ?: return@mapNotNull null
                val id = (map["id"] as? String).orEmpty()
                if (id.isEmpty()) return@mapNotNull null
                val apiKeys = (map["apiKeys"] as? List<*>)?.mapNotNull { it as? String } ?: emptyList()
                ProviderProfile(
                    id = id,
                    name = (map["name"] as? String).orEmpty(),
                    baseUrl = (map["baseUrl"] as? String).orEmpty(),
                    apiKey = (map["apiKey"] as? String).orEmpty(),
                    modelName = (map["modelName"] as? String).orEmpty(),
                    apiProtocol = (map["apiProtocol"] as? String)?.ifBlank { ProviderProfile.DEFAULT_API_PROTOCOL }
                        ?: ProviderProfile.DEFAULT_API_PROTOCOL,
                    apiKeys = apiKeys,
                    customHeadersJson = (map["customHeadersJson"] as? String)?.ifBlank { ProviderProfile.DEFAULT_CUSTOM_HEADERS_JSON }
                        ?: ProviderProfile.DEFAULT_CUSTOM_HEADERS_JSON,
                    proxyUrl = (map["proxyUrl"] as? String).orEmpty()
                )
            }
            val active = (root["activeProfileId"] as? String)?.ifEmpty { null }
            return ProviderProfileBook(
                profiles = profiles,
                activeProfileId = active?.takeIf { id -> profiles.any { it.id == id } }
            )
        }
        val parts = raw.split(RecordSeparator, limit = 3)
        if (parts.size < 3 || parts[0] != VersionTag) return ProviderProfileBook()
        val active = parts[1].ifEmpty { null }
        val profiles = parts[2]
            .split(RecordSeparator)
            .filter { it.isNotEmpty() }
            .mapNotNull { record ->
                val fields = record.split(FieldSeparator).map { unescape(it) }
                if (fields.size != 5 || fields[0].isEmpty()) return@mapNotNull null
                ProviderProfile(
                    id = fields[0],
                    name = fields[1],
                    baseUrl = fields[2],
                    apiKey = fields[3],
                    modelName = fields[4]
                )
            }
        return ProviderProfileBook(
            profiles = profiles,
            activeProfileId = active?.takeIf { id -> profiles.any { it.id == id } }
        )
    }

    private fun unescape(value: String): String {
        val out = StringBuilder(value.length)
        var index = 0
        while (index < value.length) {
            val ch = value[index]
            if (ch == '~' && index + 1 < value.length) {
                when (value[index + 1]) {
                    '~' -> { out.append('~'); index += 2; continue }
                    'f' -> { out.append(FieldSeparator); index += 2; continue }
                    'r' -> { out.append(RecordSeparator); index += 2; continue }
                }
            }
            out.append(ch)
            index++
        }
        return out.toString()
    }
}



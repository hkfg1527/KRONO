package com.example.myapplication.agent.remote

import com.example.myapplication.agent.AgentLoopPolicy
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.GestureAction
import com.example.myapplication.agent.ReasoningEffort
import com.example.myapplication.agent.ReplyStyle
import com.example.myapplication.agent.ShellPolicy
import com.example.myapplication.appearance.SettingsStyle
import com.example.myapplication.agent.SandboxLevel
import com.example.myapplication.agent.ToolApprovalPolicy
import com.example.myapplication.agent.TtsQueueMode
import com.example.myapplication.agent.contract.SecurityMode
import com.example.myapplication.agent.net.DiagnosticTimeouts
import com.example.myapplication.presentation.ui.StreamingThrottle
import com.example.myapplication.presentation.ui.settings.ClockFormat
import com.example.myapplication.presentation.ui.settings.HapticAmplitude
import com.example.myapplication.presentation.ui.settings.SessionRetention
import com.example.myapplication.presentation.ui.settings.TtsInterruptMode
import com.example.myapplication.voice.AsrProviderId

/** settings 字段的值类型，决定写入口的类型校验分支。 */
enum class ConsoleFieldType { STRING, FLOAT, INT, BOOLEAN, ENUM }

/**
 * @param key 规范键，与 [com.example.myapplication.agent.AgentPreferences] 的真实属性同名
 * @param readOnly 只读字段：POST 里出现时忽略并回传在 ignored 中
 * @param allowed ENUM 字段的合法取值
 * @param structured 列表型字段：STRING 承载时也接受对象数组，原值直接交给 Port 编码，
 *   免得为每一种列表再造一个字段类型
 * @param min 数值下界（含）；null 表示不限
 * @param max 数值上界（含）；null 表示不限
 */
data class ConsoleField(
    val key: String,
    val type: ConsoleFieldType,
    val readOnly: Boolean = false,
    val allowed: List<String> = emptyList(),
    val structured: Boolean = false,
    val min: Double? = null,
    val max: Double? = null,
)

/**
 * 单键写入的结果。
 *
 * - [OK]：落盘了；
 * - [READ_ONLY]：这个键在这里改不了（未知键 / 只读键 / 类型不符）—— 网页据此提示"只保存在本地"；
 * - [REJECTED]：**存储层拒绝**（例如供应商档案超出 5 套上限）—— 网页必须报"保存失败"并保留用户输入，
 *   不能混进 READ_ONLY 那条"后端还没这个字段"的通道，否则用户改动会被静默回滚、还提示"已保存"。
 */
enum class ConsoleWriteResult { OK, READ_ONLY, REJECTED }

/** settings 读写出口：实现方必须落到现有 AgentPreferences，不允许第二份存储。 */
interface ConsoleSettingsPort {
    fun snapshot(): Map<String, Any?>
    fun write(key: String, value: Any): ConsoleWriteResult
}

/** 单字段写入校验的结果。 */
sealed class ConsoleValue {
    data class Valid(val value: Any) : ConsoleValue()
    object BadType : ConsoleValue()
    data class BadValue(val allowed: List<String>) : ConsoleValue()
    data class OutOfRange(val min: Double?, val max: Double?) : ConsoleValue()
}

object ConsoleFields {

    /** 契约别名 → 真实属性键。网页端沿用契约拼写时按此映射写入，读取时双写同一份值。 */
    val ALIASES: Map<String, String> = linkedMapOf(
        "apiBaseUrl" to "baseUrl",
        "maxTokens" to "maxOutputTokens",
        "systemPrompt" to "customSystemPrompt",
        "memoryRounds" to "maxContextTurns",
        "longTermMemoryEnabled" to "memoryEnabled",
        "asrEngine" to "asrProvider",
    )

    val ALL: List<ConsoleField> = listOf(
        ConsoleField("baseUrl", ConsoleFieldType.STRING),
        ConsoleField("apiKey", ConsoleFieldType.STRING),
        ConsoleField("modelName", ConsoleFieldType.STRING),
        ConsoleField(
            "temperature",
            ConsoleFieldType.FLOAT,
            min = AgentPreferences.MIN_TEMPERATURE.toDouble(),
            max = AgentPreferences.MAX_TEMPERATURE.toDouble(),
        ),
        ConsoleField(
            "maxOutputTokens",
            ConsoleFieldType.INT,
            min = AgentPreferences.MIN_MAX_OUTPUT_TOKENS.toDouble(),
            max = AgentPreferences.MAX_MAX_OUTPUT_TOKENS.toDouble(),
        ),
        ConsoleField("customSystemPrompt", ConsoleFieldType.STRING),
        ConsoleField("securityMode", ConsoleFieldType.ENUM, allowed = SecurityMode.values().map { it.name }),
        ConsoleField(
            "maxContextTurns",
            ConsoleFieldType.INT,
            // 与表端 getter/setter 的夹取区间同源：下限 1 而不是 0（0 会丢光历史）
            min = AgentPreferences.MIN_CONTEXT_TURNS.toDouble(),
            max = AgentPreferences.MAX_CONTEXT_TURNS.toDouble()
        ),
        ConsoleField(
            "requestTimeoutSeconds",
            ConsoleFieldType.INT,
            min = AgentPreferences.MinRequestTimeoutSeconds.toDouble(),
            max = AgentPreferences.MaxRequestTimeoutSeconds.toDouble()
        ),
        ConsoleField(
            "requestRetries",
            ConsoleFieldType.INT,
            min = 0.0,
            max = AgentPreferences.MaxRequestRetries.toDouble()
        ),
        ConsoleField(
            "retryBackoffMs",
            ConsoleFieldType.INT,
            min = 0.0,
            max = AgentPreferences.MaxRetryBackoffMs.toDouble()
        ),
        ConsoleField("wifiOnlyRequests", ConsoleFieldType.BOOLEAN),
        ConsoleField("hapticsEnabled", ConsoleFieldType.BOOLEAN),
        ConsoleField("asrProvider", ConsoleFieldType.ENUM, allowed = AsrProviderId.values().map { it.storageKey }),
        ConsoleField("baiduApiKey", ConsoleFieldType.STRING),
        ConsoleField("baiduSecretKey", ConsoleFieldType.STRING),
        ConsoleField("asrEnabled", ConsoleFieldType.BOOLEAN),
        ConsoleField("toolDeviceStatusEnabled", ConsoleFieldType.BOOLEAN),
        ConsoleField("toolVibrateEnabled", ConsoleFieldType.BOOLEAN),
        ConsoleField("toolMatrixDensityEnabled", ConsoleFieldType.BOOLEAN),
        ConsoleField("toolPowerModeEnabled", ConsoleFieldType.BOOLEAN),
        ConsoleField("toolWeatherEnabled", ConsoleFieldType.BOOLEAN),
        ConsoleField("toolWebSearchEnabled", ConsoleFieldType.BOOLEAN),
    ConsoleField("toolClockEnabled", ConsoleFieldType.BOOLEAN),
    ConsoleField("toolCalendarEnabled", ConsoleFieldType.BOOLEAN),
        ConsoleField("isMcpEnabled", ConsoleFieldType.BOOLEAN),
        ConsoleField("mcpEndpoint", ConsoleFieldType.STRING),
        ConsoleField("providerProfiles", ConsoleFieldType.STRING, structured = true),
        ConsoleField("matrixSpacingDp", ConsoleFieldType.FLOAT, min = 0.0, max = 64.0),
        ConsoleField("streamMode", ConsoleFieldType.BOOLEAN),
        ConsoleField("animationsEnabled", ConsoleFieldType.BOOLEAN),
        ConsoleField("subAgentEnabled", ConsoleFieldType.BOOLEAN),
        ConsoleField("compactMode", ConsoleFieldType.BOOLEAN),
        ConsoleField("providerManagedSearchEnabled", ConsoleFieldType.BOOLEAN),
        ConsoleField("autoSpeakReplies", ConsoleFieldType.BOOLEAN),
        ConsoleField("asrLiveTranscript", ConsoleFieldType.BOOLEAN),
        ConsoleField("defaultThinkingEnabled", ConsoleFieldType.BOOLEAN),
        ConsoleField("visionEnabled", ConsoleFieldType.BOOLEAN),
        ConsoleField("replyStyle", ConsoleFieldType.ENUM, allowed = ReplyStyle.values().map { it.storageKey }),
        ConsoleField(
            "settingsStyle",
            ConsoleFieldType.ENUM,
            allowed = SettingsStyle.values().map { it.name }
        ),
        ConsoleField("memoryEnabled", ConsoleFieldType.BOOLEAN),
        ConsoleField("autoCompressContext", ConsoleFieldType.BOOLEAN),
        // 沙箱等级 / 审批策略 / 压缩阈值：手表端早就能改，网页控制台此前没接 HTTP 通路
        ConsoleField("sandboxLevel", ConsoleFieldType.ENUM, allowed = SandboxLevel.values().map { it.storageKey }),
        ConsoleField(
            "toolApprovalPolicy",
            ConsoleFieldType.ENUM,
            allowed = ToolApprovalPolicy.values().map { it.storageKey },
        ),
        ConsoleField("historyCompressThreshold", ConsoleFieldType.FLOAT, min = 0.3, max = 0.95),
        ConsoleField("hasCompletedOnboarding", ConsoleFieldType.BOOLEAN, readOnly = true),
        ConsoleField(
            "samplingTopP",
            ConsoleFieldType.FLOAT,
            min = 0.05,
            max = 1.0,
        ),
        ConsoleField("reasoningEffort", ConsoleFieldType.ENUM, allowed = ReasoningEffort.values().map { it.name }),
        ConsoleField("showThoughtChain", ConsoleFieldType.BOOLEAN),
        ConsoleField(
            "idleSpinStopAfter",
            ConsoleFieldType.INT,
            min = AgentLoopPolicy.MIN_IDLE_SPIN_STOP.toDouble(),
            max = AgentLoopPolicy.MAX_IDLE_SPIN_STOP.toDouble(),
        ),
        ConsoleField("ttsSpeechRate", ConsoleFieldType.FLOAT, min = 0.5, max = 2.0),
        ConsoleField("ttsVolume", ConsoleFieldType.FLOAT, min = 0.0, max = 1.0),
        ConsoleField("ttsQueueMode", ConsoleFieldType.ENUM, allowed = TtsQueueMode.values().map { it.name }),
        ConsoleField("rotaryGain", ConsoleFieldType.FLOAT, min = 0.5, max = 3.0),
        ConsoleField("hapticAmplitude", ConsoleFieldType.ENUM, allowed = HapticAmplitude.values().map { it.name }),
        ConsoleField(
            "hapticStrength",
            ConsoleFieldType.FLOAT,
            min = AgentPreferences.MIN_HAPTIC_STRENGTH.toDouble(),
            max = AgentPreferences.MAX_HAPTIC_STRENGTH.toDouble(),
        ),
        ConsoleField("fontScale", ConsoleFieldType.FLOAT, min = 0.85, max = 1.45),
        ConsoleField(
            "accentPreset",
            ConsoleFieldType.ENUM,
            allowed = listOf("MONO", "MONET", "CYAN", "MINT", "VIOLET", "ROSE", "AMBER"),
        ),
        ConsoleField("modelConfigsJson", ConsoleFieldType.STRING),
        ConsoleField("contextWindowTokens", ConsoleFieldType.INT, min = 4096.0, max = 2000000.0),
        ConsoleField("keepLastTurns", ConsoleFieldType.INT, min = 1.0, max = 50.0),
        ConsoleField("compactStrategy", ConsoleFieldType.ENUM, allowed = listOf("summary", "trim")),
        ConsoleField("summaryModel", ConsoleFieldType.STRING),
        ConsoleField("maxAgentSteps", ConsoleFieldType.INT, min = 1.0, max = 100.0),
        ConsoleField(
            "modelCallBudget", ConsoleFieldType.INT,
            min = AgentPreferences.MIN_MODEL_CALL_BUDGET.toDouble(),
            max = AgentPreferences.MAX_MODEL_CALL_BUDGET.toDouble()
        ),
        ConsoleField(
            "modelRepeatLimit", ConsoleFieldType.INT,
            min = AgentPreferences.MIN_MODEL_REPEAT_LIMIT.toDouble(),
            max = AgentPreferences.MAX_MODEL_REPEAT_LIMIT.toDouble()
        ),
        ConsoleField(
            "modelRunTimeoutSeconds", ConsoleFieldType.INT,
            min = AgentPreferences.MIN_MODEL_RUN_TIMEOUT_SECONDS.toDouble(),
            max = AgentPreferences.MAX_MODEL_RUN_TIMEOUT_SECONDS.toDouble()
        ),
        ConsoleField(
            "maxConcurrentTasks", ConsoleFieldType.INT,
            min = AgentPreferences.MIN_MAX_CONCURRENT_TASKS.toDouble(),
            max = AgentPreferences.MAX_MAX_CONCURRENT_TASKS.toDouble()
        ),
        ConsoleField("toolRulesJson", ConsoleFieldType.STRING),
        ConsoleField("mcpHeadersJson", ConsoleFieldType.STRING),
        ConsoleField("mcpDisabledToolsJson", ConsoleFieldType.STRING),
        ConsoleField("customHeaders", ConsoleFieldType.STRING, structured = true),
        ConsoleField("proxyUrl", ConsoleFieldType.STRING),
        ConsoleField("promptPresetsJson", ConsoleFieldType.STRING),
        ConsoleField("activePromptPresetId", ConsoleFieldType.STRING),
        ConsoleField("subagentMaxDepth", ConsoleFieldType.INT, min = 0.0, max = 1.0),
        ConsoleField("subagentIdleSpinLimit", ConsoleFieldType.INT, min = 2.0, max = 8.0),
        ConsoleField("imageDetail", ConsoleFieldType.ENUM, allowed = listOf("auto", "low", "high")),
        ConsoleField("parallelToolCalls", ConsoleFieldType.BOOLEAN),
        ConsoleField("autoExpandThought", ConsoleFieldType.BOOLEAN),
        ConsoleField("foldThought", ConsoleFieldType.BOOLEAN),
        ConsoleField("followReply", ConsoleFieldType.BOOLEAN),
        ConsoleField(
            "bottomBarAutoHideMs",
            ConsoleFieldType.INT,
            min = AgentPreferences.MIN_BOTTOM_BAR_AUTO_HIDE_MS.toDouble(),
            max = AgentPreferences.MAX_BOTTOM_BAR_AUTO_HIDE_MS.toDouble(),
        ),
        ConsoleField("clockFormat", ConsoleFieldType.ENUM, allowed = ClockFormat.entries.map { it.name }),
        ConsoleField(
            "sessionRetentionDays",
            ConsoleFieldType.INT,
            allowed = SessionRetention.entries.map { it.days.toString() },
            min = 0.0,
            max = 90.0,
        ),
        ConsoleField("ttsInterruptMode", ConsoleFieldType.ENUM, allowed = TtsInterruptMode.entries.map { it.name }),
        ConsoleField(
            "streamEmitIntervalMs",
            ConsoleFieldType.INT,
            min = AgentPreferences.MinStreamEmitIntervalMs.toDouble(),
            max = AgentPreferences.MaxStreamEmitIntervalMs.toDouble(),
        ),
        ConsoleField(
            "streamEmitChars",
            ConsoleFieldType.INT,
            min = StreamingThrottle.MIN_STREAM_EMIT_CHARS.toDouble(),
            max = StreamingThrottle.MAX_STREAM_EMIT_CHARS.toDouble(),
        ),
        ConsoleField("mcpMaxToolPages", ConsoleFieldType.INT, min = 1.0, max = 10.0),
        ConsoleField(
            "toolResultMaxChars",
            ConsoleFieldType.INT,
            min = AgentPreferences.MIN_TOOL_RESULT_CHARS.toDouble(),
            max = AgentPreferences.MAX_TOOL_RESULT_CHARS.toDouble(),
        ),
        ConsoleField(
            "shellCommandTimeoutMs",
            ConsoleFieldType.INT,
            min = ShellPolicy.MIN_TIMEOUT_MS.toDouble(),
            max = ShellPolicy.MAX_TIMEOUT_MS.toDouble(),
        ),
        ConsoleField(
            "approvalAllowThreshold",
            ConsoleFieldType.FLOAT,
            min = AgentPreferences.MinApprovalAllowThreshold.toDouble(),
            max = AgentPreferences.MaxApprovalAllowThreshold.toDouble(),
        ),
        ConsoleField(
            "netDiagTimeoutMs",
            ConsoleFieldType.INT,
            min = DiagnosticTimeouts.MIN_MS.toDouble(),
            max = DiagnosticTimeouts.MAX_MS.toDouble(),
        ),
        ConsoleField("longPressAction", ConsoleFieldType.ENUM, allowed = GestureAction.entries.map { it.storageKey }),
        ConsoleField("doubleTapAction", ConsoleFieldType.ENUM, allowed = GestureAction.entries.map { it.storageKey }),
        ConsoleField("sideKeyShortAction", ConsoleFieldType.ENUM, allowed = GestureAction.entries.map { it.storageKey }),
        ConsoleField("sideKeyLongAction", ConsoleFieldType.ENUM, allowed = GestureAction.entries.map { it.storageKey }),
    )

    private val byKey: Map<String, ConsoleField> = ALL.associateBy { it.key }

    fun canonical(key: String): String? = when {
        byKey.containsKey(key) -> key
        ALIASES.containsKey(key) -> ALIASES[key]
        else -> null
    }

    fun field(key: String): ConsoleField? = canonical(key)?.let { byKey[it] }

    fun coerce(field: ConsoleField, raw: Any?): ConsoleValue = when (field.type) {
        ConsoleFieldType.STRING -> when {
            raw is String -> ConsoleValue.Valid(raw)
            field.key == "providerProfiles" && raw is List<*> ->
                if (raw.all { it is Map<*, *> }) ConsoleValue.Valid(raw) else ConsoleValue.BadType
            field.structured && (raw is Map<*, *> || raw is List<*>) ->
                ConsoleValue.Valid(ConsoleJson.write(raw))
            else -> ConsoleValue.BadType
        }

        ConsoleFieldType.FLOAT -> when (raw) {
            is Double -> float(field, raw)
            is Int -> float(field, raw.toDouble())
            else -> ConsoleValue.BadType
        }

        ConsoleFieldType.INT -> when {
            raw is Int -> int(field, raw.toLong())
            raw is Double && raw == Math.floor(raw) &&
                raw >= Int.MIN_VALUE.toDouble() && raw <= Int.MAX_VALUE.toDouble() -> int(field, raw.toLong())
            else -> ConsoleValue.BadType
        }

        ConsoleFieldType.BOOLEAN ->
            if (raw is Boolean) ConsoleValue.Valid(raw) else ConsoleValue.BadType

        ConsoleFieldType.ENUM -> {
            val text = raw as? String
            if (text == null) {
                ConsoleValue.BadType
            } else {
                val normalized = field.allowed.firstOrNull { it.equals(text.trim(), ignoreCase = true) }
                if (normalized != null) ConsoleValue.Valid(normalized) else ConsoleValue.BadValue(field.allowed)
            }
        }
    }

    /** 非有限值（1e400 之类的 JSON 溢出）一律按类型错误拒绝，不能写进请求体。 */
    private fun float(field: ConsoleField, raw: Double): ConsoleValue {
        if (!raw.isFinite()) return ConsoleValue.BadType
        if (outOfRange(field, raw)) return ConsoleValue.OutOfRange(field.min, field.max)
        return ConsoleValue.Valid(raw.toFloat())
    }

    private fun int(field: ConsoleField, raw: Long): ConsoleValue {
        if (field.allowed.isNotEmpty() && field.allowed.none { it.toLongOrNull() == raw }) {
            return ConsoleValue.BadValue(field.allowed)
        }
        if (outOfRange(field, raw.toDouble())) return ConsoleValue.OutOfRange(field.min, field.max)
        return ConsoleValue.Valid(raw.toInt())
    }

    private fun outOfRange(field: ConsoleField, value: Double): Boolean {
        val min = field.min
        val max = field.max
        return (min != null && value < min) || (max != null && value > max)
    }
}

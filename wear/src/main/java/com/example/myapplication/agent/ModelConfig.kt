package com.example.myapplication.agent

import com.example.myapplication.agent.remote.ConsoleJson

/**
 * Supported LLM API transport/payload protocols.
 */
enum class ApiProtocol {
    OPENAI_CHAT,
    OPENAI_RESPONSES,
    ANTHROPIC_MESSAGES,
    GEMINI_NATIVE,
    AZURE_OPENAI
}

/**
 * Effective model capability flags and limits.
 */
data class ModelCapabilities(
    val supportsToolCall: Boolean = false,
    val supportsVision: Boolean = false,
    val supportsThinking: Boolean = false,
    val thinkingBudgetTokens: Int? = null,
    val contextWindowTokens: Int? = null
)

/**
 * Per-model configuration record with explicit capability and parameter overrides.
 */
data class ModelConfig(
    val id: String,
    val displayName: String = id,
    val protocol: ApiProtocol = ApiProtocol.OPENAI_CHAT,
    val supportsToolCall: Boolean? = null,
    val supportsVision: Boolean? = null,
    val supportsThinking: Boolean? = null,
    val thinkingBudgetTokens: Int? = null,
    val contextWindowTokens: Int? = null,
    val maxOutputTokensOverride: Int? = null,
    val temperatureOverride: Double? = null,
    val topPOverride: Double? = null,
    val reasoningEffortOverride: ReasoningEffort? = null,
    val customReasoningEffort: String? = null
)

/**
 * Immutable collection of [ModelConfig] entries keyed by model id (case-insensitive).
 */
data class ModelConfigBook(
    val configs: List<ModelConfig> = emptyList()
) {
    fun add(config: ModelConfig): ModelConfigBook {
        val id = config.id.trim()
        if (id.isEmpty() || findById(id) != null) return this
        return copy(configs = configs + config.copy(id = id))
    }

    fun upsert(config: ModelConfig): ModelConfigBook {
        val id = config.id.trim()
        if (id.isEmpty()) return this
        val normalized = config.copy(id = id)
        val idx = configs.indexOfFirst { it.id.equals(id, ignoreCase = true) }
        return if (idx >= 0) {
            val updated = configs.toMutableList()
            updated[idx] = normalized
            copy(configs = updated)
        } else {
            copy(configs = configs + normalized)
        }
    }

    fun remove(id: String): ModelConfigBook {
        val key = id.trim()
        if (key.isEmpty()) return this
        val remaining = configs.filterNot { it.id.equals(key, ignoreCase = true) }
        return if (remaining.size == configs.size) this else copy(configs = remaining)
    }

    fun findById(id: String): ModelConfig? {
        val key = id.trim()
        if (key.isEmpty()) return null
        return configs.firstOrNull { it.id.equals(key, ignoreCase = true) }
    }
}

/**
 * Pure-Kotlin codec for persisting [ModelConfigBook] without Android JSON runtime dependencies.
 */
object ModelConfigCodec {
    private const val VERSION = "mc1"
    private const val RECORD_SEP = '\u001E'
    private const val FIELD_SEP = '\u001F'
    private const val FIELD_COUNT = 12
    private val effortToken = Regex("[a-zA-Z0-9][a-zA-Z0-9_. -]{0,47}")

    fun customEffort(raw: String?): String? = raw?.trim()?.takeIf(effortToken::matches)

    /** Older watch builds persist mc1. The web editor needs a JSON object keyed by API ID. */
    fun forConsole(raw: String): String {
        if (!raw.startsWith(VERSION)) return raw
        return ConsoleJson.write(decode(raw).configs.associate { c ->
            c.id to mapOf(
                "displayName" to c.displayName, "protocol" to c.protocol.name,
                "supportsToolCall" to c.supportsToolCall, "supportsVision" to c.supportsVision,
                "supportsThinking" to c.supportsThinking, "thinkingBudgetTokens" to c.thinkingBudgetTokens,
                "contextWindowTokens" to c.contextWindowTokens, "maxOutputTokensOverride" to c.maxOutputTokensOverride,
                "temperatureOverride" to c.temperatureOverride, "topPOverride" to c.topPOverride,
                "reasoningEffortOverride" to c.reasoningEffortOverride?.name,
                "customReasoningEffort" to c.customReasoningEffort
            )
        })
    }

    private fun fromConsole(raw: String): ModelConfigBook {
        val entries = if (raw.startsWith("[")) {
            val list = ConsoleJson.parseObject("{\"items\":$raw}")?.get("items") as? List<*>
            list.orEmpty().mapNotNull {
                val item = it as? Map<*, *> ?: return@mapNotNull null
                val id = (item["modelId"] ?: item["id"]) as? String ?: return@mapNotNull null
                id to item
            }
        } else ConsoleJson.parseObject(raw).orEmpty().toList()
        return ModelConfigBook(entries.mapNotNull { (key, value) ->
            val id = key.trim().ifEmpty { return@mapNotNull null }
            val cfg = value as? Map<*, *> ?: return@mapNotNull null
            fun positive(field: String) = (cfg[field] as? Number)?.toInt()?.takeIf { it > 0 }
            ModelConfig(
                id = id,
                displayName = (cfg["displayName"] as? String)?.ifBlank { id } ?: id,
                protocol = parseProtocol(cfg["protocol"] as? String ?: ""),
                supportsToolCall = cfg["supportsToolCall"] as? Boolean,
                supportsThinking = cfg["supportsThinking"] as? Boolean,
                supportsVision = cfg["supportsVision"] as? Boolean,
                thinkingBudgetTokens = positive("thinkingBudgetTokens"),
                contextWindowTokens = positive("contextWindowTokens"),
                maxOutputTokensOverride = positive("maxOutputTokensOverride"),
                temperatureOverride = (cfg["temperatureOverride"] as? Number)?.toDouble(),
                topPOverride = (cfg["topPOverride"] as? Number)?.toDouble(),
                reasoningEffortOverride = parseEffortOrNull(cfg["reasoningEffortOverride"] as? String ?: ""),
                customReasoningEffort = customEffort(cfg["customReasoningEffort"] as? String)
            )
        })
    }

    fun encode(book: ModelConfigBook): String = buildString {
        append(VERSION)
        book.configs.forEach { config ->
            append(RECORD_SEP)
            val fields = listOf(
                config.id,
                config.displayName,
                config.protocol.name,
                config.supportsToolCall?.toString().orEmpty(),
                config.supportsVision?.toString().orEmpty(),
                config.supportsThinking?.toString().orEmpty(),
                config.thinkingBudgetTokens?.toString().orEmpty(),
                config.contextWindowTokens?.toString().orEmpty(),
                config.maxOutputTokensOverride?.toString().orEmpty(),
                config.temperatureOverride?.toString().orEmpty(),
                config.topPOverride?.toString().orEmpty(),
                config.reasoningEffortOverride?.name.orEmpty(),
                customEffort(config.customReasoningEffort).orEmpty()
            )
            fields.forEachIndexed { index, value ->
                if (index > 0) append(FIELD_SEP)
                append(escape(value))
            }
        }
    }

    fun decode(raw: String?): ModelConfigBook {
        if (raw.isNullOrEmpty()) return ModelConfigBook()
        if (raw.trimStart().firstOrNull() in listOf('{', '[')) return fromConsole(raw.trim())
        val records = raw.split(RECORD_SEP)
        if (records.firstOrNull() != VERSION) return ModelConfigBook()
        val configs = records.drop(1).mapNotNull { record ->
            if (record.isEmpty()) return@mapNotNull null
            val parts = record.split(FIELD_SEP)
            if (parts.size < FIELD_COUNT) return@mapNotNull null
            val id = unescape(parts[0]).trim()
            if (id.isEmpty()) return@mapNotNull null
            val displayName = unescape(parts[1])
            val protocol = parseProtocol(unescape(parts[2]))
            ModelConfig(
                id = id,
                displayName = displayName,
                protocol = protocol,
                supportsToolCall = parseBooleanOrNull(unescape(parts[3])),
                supportsVision = parseBooleanOrNull(unescape(parts[4])),
                supportsThinking = parseBooleanOrNull(unescape(parts[5])),
                thinkingBudgetTokens = unescape(parts[6]).toIntOrNull(),
                contextWindowTokens = unescape(parts[7]).toIntOrNull(),
                maxOutputTokensOverride = unescape(parts[8]).toIntOrNull(),
                temperatureOverride = unescape(parts[9]).toDoubleOrNull(),
                topPOverride = unescape(parts[10]).toDoubleOrNull(),
                reasoningEffortOverride = parseEffortOrNull(unescape(parts[11])),
                customReasoningEffort = customEffort(parts.getOrNull(12))
            )
        }
        return ModelConfigBook(configs)
    }

    internal fun parseProtocol(raw: String): ApiProtocol = when (raw.trim().uppercase()) {
        "OPENAI", "OPENAI_CHAT", "CHAT" -> ApiProtocol.OPENAI_CHAT
        "OPENAI_RESPONSES", "RESPONSES" -> ApiProtocol.OPENAI_RESPONSES
        "ANTHROPIC", "ANTHROPIC_MESSAGES", "CLAUDE" -> ApiProtocol.ANTHROPIC_MESSAGES
        "GEMINI", "GEMINI_NATIVE", "GOOGLE" -> ApiProtocol.GEMINI_NATIVE
        "AZURE", "AZURE_OPENAI" -> ApiProtocol.AZURE_OPENAI
        else -> ApiProtocol.values().firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
            ?: ApiProtocol.OPENAI_CHAT
    }

    private fun parseBooleanOrNull(raw: String): Boolean? = when (raw) {
        "true" -> true
        "false" -> false
        else -> null
    }

    private fun parseEffortOrNull(raw: String): ReasoningEffort? =
        if (raw.isEmpty()) null else ReasoningEffort.values().firstOrNull { it.name == raw }

    private fun escape(value: String): String = buildString(value.length) {
        value.forEach { ch ->
            when (ch) {
                '~' -> append("~~")
                RECORD_SEP -> append("~r")
                FIELD_SEP -> append("~f")
                else -> append(ch)
            }
        }
    }

    private fun unescape(value: String): String = buildString(value.length) {
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '~' && i + 1 < value.length) {
                when (value[i + 1]) {
                    '~' -> {
                        append('~')
                        i += 2
                    }
                    'r' -> {
                        append(RECORD_SEP)
                        i += 2
                    }
                    'f' -> {
                        append(FIELD_SEP)
                        i += 2
                    }
                    else -> {
                        append(ch)
                        i++
                    }
                }
            } else {
                append(ch)
                i++
            }
        }
    }
}

/**
 * Resolves model capabilities by applying explicit [ModelConfig] overrides over heuristic defaults.
 */
object ModelCapabilityResolver {

    fun infer(modelId: String): ModelCapabilities {
        val name = modelId.trim().lowercase()
        if (name.isEmpty()) return ModelCapabilities()
        val supportsThinking = ReasoningEffortPolicy.supports(name)
        val supportsVision = VISION_MARKERS.any { name.contains(it) }
        val supportsToolCall = NON_TOOL_MARKERS.none { name.contains(it) }
        return ModelCapabilities(
            supportsToolCall = supportsToolCall,
            supportsVision = supportsVision,
            supportsThinking = supportsThinking
        )
    }

    fun resolve(modelId: String, config: ModelConfig? = null): ModelCapabilities {
        val base = infer(modelId)
        if (config == null) return base
        return ModelCapabilities(
            supportsToolCall = config.supportsToolCall ?: base.supportsToolCall,
            supportsVision = config.supportsVision ?: base.supportsVision,
            supportsThinking = config.supportsThinking ?: base.supportsThinking,
            thinkingBudgetTokens = config.thinkingBudgetTokens ?: base.thinkingBudgetTokens,
            contextWindowTokens = config.contextWindowTokens ?: base.contextWindowTokens
        )
    }

    private val VISION_MARKERS = listOf(
        "vision",
        "-vl",
        "gpt-4o",
        "gpt-4.1",
        "gpt-5",
        "claude-3",
        "claude-sonnet-4",
        "claude-opus-4",
        "claude-haiku-4",
        "claude-4",
        "gemini-1.5",
        "gemini-2.",
        "gemini-3"
    )

    private val NON_TOOL_MARKERS = listOf(
        "embedding",
        "tts",
        "whisper",
        "dall-e"
    )
}

/**
 * Merged runtime parameters for a single model invocation.
 */
/**
 * 采样参数合法区间。
 *
 * 网页控制台与供应商档案都能写这些覆盖值，而 `JSONObject.put("temperature", Double.NaN)`
 * 会直接抛 `JSONException: Forbidden numeric value: NaN` —— 请求体都构造不出来。
 * 凡是进请求体的数，必须先过这里。
 */
object SamplingBounds {
    const val MinTemperature = 0.0
    const val MaxTemperature = 2.0
    const val MinTopP = 0.0
    const val MaxTopP = 1.0

    /** `max_tokens` 上限：够长回答用，又不至于被手滑写成 9_000_000 让网关直接拒。 */
    const val MaxOutputTokens = 200_000

    fun temperature(value: Double, fallback: Double): Double =
        clampRange(value, fallback, MinTemperature, MaxTemperature)

    fun topP(value: Double, fallback: Double): Double =
        clampRange(value, fallback, MinTopP, MaxTopP)

    /** `null` / `<= 0` 等于没设（省略字段），绝不下发 0。 */
    fun maxOutputTokens(value: Int?): Int? {
        val raw = value ?: return null
        if (raw <= 0) return null
        return raw.coerceAtMost(MaxOutputTokens)
    }

    private fun clampRange(value: Double, fallback: Double, min: Double, max: Double): Double {
        val safeFallback = if (fallback.isFinite()) fallback.coerceIn(min, max) else min
        if (!value.isFinite()) return safeFallback
        return value.coerceIn(min, max)
    }
}

data class EffectiveModelSettings(
    val modelId: String,
    val protocol: ApiProtocol,
    val temperature: Double,
    val topP: Double,
    val maxOutputTokens: Int?,
    val reasoningEffort: ReasoningEffort,
    val capabilities: ModelCapabilities
) {
    companion object {
        fun resolve(
            modelId: String,
            config: ModelConfig?,
            globalTemperature: Double,
            globalTopP: Double,
            globalMaxOutputTokens: Int?,
            globalReasoningEffort: ReasoningEffort
        ): EffectiveModelSettings {
            val capabilities = ModelCapabilityResolver.resolve(modelId, config)
            return EffectiveModelSettings(
                modelId = modelId,
                protocol = config?.protocol ?: ApiProtocol.OPENAI_CHAT,
                temperature = SamplingBounds.temperature(
                    config?.temperatureOverride ?: globalTemperature,
                    fallback = globalTemperature,
                ),
                topP = SamplingBounds.topP(
                    config?.topPOverride ?: globalTopP,
                    fallback = globalTopP,
                ),
                maxOutputTokens = SamplingBounds.maxOutputTokens(
                    config?.maxOutputTokensOverride ?: globalMaxOutputTokens
                ),
                reasoningEffort = config?.reasoningEffortOverride ?: globalReasoningEffort,
                capabilities = capabilities
            )
        }
    }
}

/**
 * Policy deciding whether tool definitions can be attached for a model request.
 */
object ToolCallProtocolPolicy {
    fun shouldAttachTools(supportsToolCall: Boolean, toolDefinitions: Collection<*>): Boolean =
        supportsToolCall && toolDefinitions.isNotEmpty()

    fun <T> filterTools(supportsToolCall: Boolean, toolDefinitions: List<T>): List<T> =
        if (supportsToolCall) toolDefinitions else emptyList()
}

/**
 * Builds protocol-specific thinking/reasoning request payload fields.
 */
object ThinkingPayloadPolicy {
    private const val MIN_ANTHROPIC_BUDGET = 1024

    fun buildPayload(
        protocol: ApiProtocol,
        modelId: String,
        supportsThinking: Boolean,
        effort: ReasoningEffort,
        thinkingBudgetTokens: Int? = null
    ): Map<String, Any> {
        if (!supportsThinking || effort == ReasoningEffort.NONE) return emptyMap()
        val name = modelId.trim().lowercase()
        val budget = (thinkingBudgetTokens ?: defaultBudgetFor(effort)).coerceAtLeast(MIN_ANTHROPIC_BUDGET)

        return when (protocol) {
            ApiProtocol.ANTHROPIC_MESSAGES -> mapOf(
                "thinking" to mapOf(
                    "type" to "enabled",
                    "budget_tokens" to budget
                )
            )
            ApiProtocol.GEMINI_NATIVE -> mapOf(
                "thinkingConfig" to mapOf("thinkingBudget" to budget)
            )
            ApiProtocol.OPENAI_CHAT,
            ApiProtocol.OPENAI_RESPONSES,
            ApiProtocol.AZURE_OPENAI -> when {
                name.contains("deepseek") -> mapOf(
                    "thinking" to mapOf("type" to "enabled")
                )
                name.contains("qwen") || name.contains("qwq") -> buildMap {
                    put("enable_thinking", true)
                    if (thinkingBudgetTokens != null) put("thinking_budget", budget)
                }
                else -> mapOf("reasoning_effort" to effort.apiValue)
            }
        }
    }

    private fun defaultBudgetFor(effort: ReasoningEffort): Int = when (effort) {
        ReasoningEffort.NONE -> 0
        ReasoningEffort.LOW -> 2048
        ReasoningEffort.MEDIUM -> 4096
        ReasoningEffort.HIGH -> 8192
    }
}

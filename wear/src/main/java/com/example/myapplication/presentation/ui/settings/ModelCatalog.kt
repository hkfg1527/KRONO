package com.example.myapplication.presentation.ui.settings

import com.example.myapplication.R
import com.example.myapplication.agent.ModelCapabilities
import com.example.myapplication.agent.ModelCapabilityResolver
import com.example.myapplication.agent.net.ResponseClass
import com.example.myapplication.agent.net.ResponseClassifier
import com.example.myapplication.presentation.ModelCycle
import kotlinx.coroutines.TimeoutCancellationException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** 模型条目来源：远端端点实拉 vs 内置默认名。 */
enum class ModelSource { REMOTE, BUILT_IN }

data class ModelEntry(
    val id: String,
    val source: ModelSource,
    val capabilities: ModelCapabilities? = null
)

/** 拉取失败分类：只区分能把用户指向不同动作的几种。 */
enum class ModelFetchFailure { DNS, TIMEOUT, UNAUTHORIZED, NON_JSON, HTTP, WIFI_ONLY, UNKNOWN }

/**
 * 模型清单的纯逻辑：合并远端与内置默认、来源标记、当前模型命中判定、失败文案映射。
 *
 * 远端优先且保序：同一 id 同时出现在两侧时保留远端那条 —— 端点真的返回了它，
 * 才说明用户手上确实有这个模型。
 */
object ModelCatalog {

    /** 内置默认名：老版本把这两个名字写死成 cachedRemoteModels 的初值，不是端点实拉结果。 */
    val BUILT_IN_MODEL_IDS: List<String> = listOf("deepseek-chat", "deepseek-reasoner")

    fun merge(remote: List<String>, builtIn: List<String> = BUILT_IN_MODEL_IDS): List<ModelEntry> {
        val seen = mutableSetOf<String>()
        val entries = mutableListOf<ModelEntry>()
        val candidates = remote.map { it to ModelSource.REMOTE } + builtIn.map { it to ModelSource.BUILT_IN }
        candidates.forEach { (raw, source) ->
            val id = raw.trim()
            if (id.isNotEmpty() && seen.add(id.lowercase())) entries.add(ModelEntry(id, source))
        }
        return entries
    }

    /**
     * 缓存渲染：标记为远端实拉过就是远端；否则只有"等于内置默认名"的旧默认值算内置，
     * 其余是旧版本写进来的真实远端缓存 —— 把后者说成内置默认同样是撒谎。
     */
    fun entriesFromCache(cached: String?, markedRemote: Boolean): List<ModelEntry> {
        val ids = ModelCycle.parse(cached)
        return when {
            ids.isEmpty() -> merge(emptyList(), BUILT_IN_MODEL_IDS)
            markedRemote -> merge(ids, emptyList())
            sameAsBuiltInDefaults(ids) -> merge(emptyList(), BUILT_IN_MODEL_IDS)
            else -> merge(ids, emptyList())
        }
    }

    fun isCurrentModelMissing(entries: List<ModelEntry>, currentModel: String?): Boolean {
        if (entries.isEmpty()) return false
        val current = currentModel?.trim().orEmpty()
        if (current.isEmpty()) return false
        return entries.none { it.id.equals(current, ignoreCase = true) }
    }

    fun errorTextRes(failure: ModelFetchFailure): Int = when (failure) {
        ModelFetchFailure.DNS -> R.string.settings_model_error_dns
        ModelFetchFailure.TIMEOUT -> R.string.settings_model_error_timeout
        ModelFetchFailure.UNAUTHORIZED -> R.string.settings_model_error_unauthorized
        ModelFetchFailure.NON_JSON -> R.string.settings_model_error_non_json
        ModelFetchFailure.HTTP -> R.string.settings_model_error_http
        ModelFetchFailure.WIFI_ONLY -> R.string.settings_model_error_wifi_only
        ModelFetchFailure.UNKNOWN -> R.string.settings_model_error_unknown
    }

    private fun sameAsBuiltInDefaults(ids: List<String>): Boolean =
        ids.map { it.lowercase() }.toSet() == BUILT_IN_MODEL_IDS.map { it.lowercase() }.toSet()

    fun inferCapabilities(modelId: String): ModelCapabilities =
        ModelCapabilityResolver.infer(modelId)
}

/**
 * Parses `/models` JSON payloads into [ModelEntry] items with capability metadata or heuristics.
 */
object RemoteModelCatalogParser {
    fun parse(body: String): List<ModelEntry> {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return emptyList()
        val array = extractModelArray(trimmed) ?: return emptyList()
        val entries = mutableListOf<ModelEntry>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val rawId = obj.optString("id").ifBlank {
                obj.optString("name").removePrefix("models/")
            }.trim()
            if (rawId.isEmpty()) continue
            entries.add(
                ModelEntry(
                    id = rawId,
                    source = ModelSource.REMOTE,
                    capabilities = parseCapabilities(rawId, obj)
                )
            )
        }
        return entries
    }

    private fun extractModelArray(trimmedJson: String): JSONArray? = try {
        if (trimmedJson.startsWith("[")) {
            JSONArray(trimmedJson)
        } else {
            val root = JSONObject(trimmedJson)
            root.optJSONArray("data") ?: root.optJSONArray("models")
        }
    } catch (_: JSONException) {
        null
    }

    private fun parseCapabilities(modelId: String, obj: JSONObject): ModelCapabilities {
        val inferred = ModelCatalog.inferCapabilities(modelId)
        val caps = obj.optJSONObject("capabilities")
        val supportedParams = obj.optJSONArray("supported_parameters")
        val inputModalities = obj.optJSONObject("architecture")?.optJSONArray("input_modalities")

        val toolCall = optNullableBoolean(caps, "tool_call", "tools", "function_calling")
            ?: optNullableBoolean(obj, "supports_tool_call")
            ?: supportedParams?.let { containsIgnoreCase(it, "tools") }
            ?: inferred.supportsToolCall

        val vision = optNullableBoolean(caps, "vision", "image_input")
            ?: optNullableBoolean(obj, "supports_vision")
            ?: inputModalities?.let { containsIgnoreCase(it, "image") || containsIgnoreCase(it, "vision") }
            ?: inferred.supportsVision

        val thinking = optNullableBoolean(caps, "thinking", "reasoning")
            ?: optNullableBoolean(obj, "supports_thinking")
            ?: supportedParams?.let { containsIgnoreCase(it, "reasoning") || containsIgnoreCase(it, "include_reasoning") }
            ?: inferred.supportsThinking

        val contextWindow = listOf("context_length", "context_window", "max_context_tokens", "inputTokenLimit")
            .firstNotNullOfOrNull { key -> obj.optInt(key, -1).takeIf { it > 0 } }

        val thinkingBudget = listOf("thinking_budget_tokens", "thinking_budget")
            .firstNotNullOfOrNull { key ->
                caps?.optInt(key, -1)?.takeIf { it > 0 } ?: obj.optInt(key, -1).takeIf { it > 0 }
            }

        return ModelCapabilities(
            supportsToolCall = toolCall,
            supportsVision = vision,
            supportsThinking = thinking,
            thinkingBudgetTokens = thinkingBudget,
            contextWindowTokens = contextWindow
        )
    }

    private fun optNullableBoolean(obj: JSONObject?, vararg keys: String): Boolean? {
        if (obj == null) return null
        for (key in keys) {
            if (obj.has(key) && !obj.isNull(key)) {
                return obj.optBoolean(key)
            }
        }
        return null
    }

    private fun containsIgnoreCase(array: JSONArray, target: String): Boolean {
        for (i in 0 until array.length()) {
            if (array.optString(i).equals(target, ignoreCase = true)) return true
        }
        return false
    }
}

/**
 * 响应归类：正文形态复用 agent/net 的 [ResponseClassifier]（劫持页/网关改写页沿用 application/json），
 * 状态码这类硬信号自己判。
 */
object ModelFetchClassifier {

    /** 2xx 且正文是 JSON 才算成功；返回 null 表示成功。 */
    fun classifyResponse(status: Int, contentType: String?, body: String): ModelFetchFailure? {
        if (status in 200..299) {
            return if (ResponseClassifier.classify(status, contentType, body) == ResponseClass.JSON_OK) {
                null
            } else {
                ModelFetchFailure.NON_JSON
            }
        }
        if (status == 401 || status == 403) return ModelFetchFailure.UNAUTHORIZED
        return ModelFetchFailure.HTTP
    }

    fun classifyThrowable(error: Throwable): ModelFetchFailure = when (error) {
        is UnknownHostException -> ModelFetchFailure.DNS
        is SocketTimeoutException -> ModelFetchFailure.TIMEOUT
        is TimeoutCancellationException -> ModelFetchFailure.TIMEOUT
        is InterruptedIOException -> ModelFetchFailure.TIMEOUT
        else -> ModelFetchFailure.UNKNOWN
    }
}

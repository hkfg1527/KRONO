package com.example.myapplication.presentation.ui.settings

import com.example.myapplication.agent.ModelConfig
import com.example.myapplication.agent.ModelConfigBook
import com.example.myapplication.agent.net.NetworkGate
import com.example.myapplication.agent.net.NetworkTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URL

internal data class ModelListResponse(val status: Int, val contentType: String?, val body: String)

internal fun interface ModelListTransport {
    suspend fun get(url: String, apiKey: String, timeoutMs: Int): ModelListResponse
}

/** 正文 -> 模型 id 列表。JSON 解析依赖 android 运行时，单测注入替身，不在这里验证。 */
internal fun interface ModelListParser {
    fun parse(body: String): List<String>
}

internal sealed interface ModelFetchOutcome {
    data class Success(
        val modelIds: List<String>,
        val latencyMs: Long,
        val attempts: Int,
        val modelEntries: List<ModelEntry> = emptyList(),
    ) : ModelFetchOutcome

    data class Failure(
        val reason: ModelFetchFailure,
        val statusCode: Int?,
        val host: String?,
        val attempts: Int,
    ) : ModelFetchOutcome
}

internal object HttpModelListTransport : ModelListTransport {
    override suspend fun get(url: String, apiKey: String, timeoutMs: Int): ModelListResponse =
        fetch(url, apiKey, timeoutMs, proxyUrl = "", customHeaders = emptyMap())

    suspend fun fetch(
        url: String,
        apiKey: String,
        timeoutMs: Int,
        proxyUrl: String,
        customHeaders: Map<String, String>,
    ): ModelListResponse =
        withContext(Dispatchers.IO) {
            val conn = NetworkGate.openConnection(URL(url), proxyUrl)
            try {
                conn.requestMethod = "GET"
                conn.connectTimeout = timeoutMs
                conn.readTimeout = timeoutMs
                if (apiKey.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer ${apiKey.trim()}")
                conn.setRequestProperty("Content-Type", "application/json")
                customHeaders.forEach { (k, v) -> conn.setRequestProperty(k, v) }
                val status = conn.responseCode
                val contentType = conn.contentType
                // 失败响应体也要读：511 登录页 / 劫持页的正文形态是归类依据
                val isSuccess = status in 200..299
                val stream = if (isSuccess) conn.inputStream else conn.errorStream
                val maxBytes = if (isSuccess) {
                    ModelCatalogFetcher.MAX_RESPONSE_BYTES
                } else {
                    ModelCatalogFetcher.MAX_ERROR_BYTES
                }
                val body = stream?.use { readBoundedUtf8(it, maxBytes) }.orEmpty()
                ModelListResponse(status, contentType, body)
            } finally {
                conn.disconnect()
            }
        }
}

internal fun readBoundedUtf8(stream: InputStream, maxBytes: Int): String {
    if (maxBytes <= 0) return ""
    val buffer = ByteArray(minOf(8192, maxBytes))
    val out = ByteArrayOutputStream(minOf(4096, maxBytes))
    var remaining = maxBytes
    while (remaining > 0) {
        val read = stream.read(buffer, 0, minOf(buffer.size, remaining))
        if (read <= 0) break
        out.write(buffer, 0, read)
        remaining -= read
    }
    return String(out.toByteArray(), Charsets.UTF_8)
}

internal object JsonModelListParser : ModelListParser {
    override fun parse(body: String): List<String> =
        RemoteModelCatalogParser.parse(body).take(ModelCatalogFetcher.MAX_MODELS).map { it.id }
}

/**
 * 将远端拉取的模型能力元数据合并到 [book]：仅填充用户尚未显式设置的 null 字段，
 * 绝不覆盖手动填写的能力开关、上下文窗口或思考预算。
 */
internal fun mergeFetchedCapabilities(
    book: ModelConfigBook,
    fetchedEntries: List<ModelEntry>,
): ModelConfigBook {
    // Index once so a large catalog does not copy the entire book per entry.
    val configs = book.configs.toMutableList()
    val indices = mutableMapOf<String, Int>()
    configs.forEachIndexed { index, config -> indices.putIfAbsent(config.id.lowercase(), index) }
    fetchedEntries.take(ModelCatalogFetcher.MAX_MODELS).forEach { entry ->
        val caps = entry.capabilities ?: return@forEach
        val id = entry.id.trim()
        if (id.isEmpty()) return@forEach
        val key = id.lowercase()
        val index = indices[key]
        val existing = index?.let { configs[it] }
        val merged = if (existing == null) {
            ModelConfig(
                id = id,
                supportsToolCall = caps.supportsToolCall,
                supportsVision = caps.supportsVision,
                supportsThinking = caps.supportsThinking,
                thinkingBudgetTokens = caps.thinkingBudgetTokens,
                contextWindowTokens = caps.contextWindowTokens,
            )
        } else {
            existing.copy(
                supportsToolCall = existing.supportsToolCall ?: caps.supportsToolCall,
                supportsVision = existing.supportsVision ?: caps.supportsVision,
                supportsThinking = existing.supportsThinking ?: caps.supportsThinking,
                thinkingBudgetTokens = existing.thinkingBudgetTokens ?: caps.thinkingBudgetTokens,
                contextWindowTokens = existing.contextWindowTokens ?: caps.contextWindowTokens,
            )
        }
        if (index == null) {
            indices[key] = configs.size
            configs.add(merged)
        } else {
            configs[index] = merged
        }
    }
    return ModelConfigBook(configs)
}

/**
 * /v1/models 拉取编排：单次 3 秒超时、失败重试一次（共 [FETCH_MAX_ATTEMPTS] 次），
 * 失败原因与状态码原样透出给界面，界面据此决定显示哪句文案。
 */
internal class ModelCatalogFetcher(
    private val transport: ModelListTransport = HttpModelListTransport,
    private val parseModels: ModelListParser = JsonModelListParser,
    private val timeoutMs: Long = FETCH_TIMEOUT_MS,
    private val maxAttempts: Int = FETCH_MAX_ATTEMPTS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val wifiAllowedSource: () -> Boolean = { true },
    private val proxyUrlSource: () -> String = { "" },
    private val customHeadersSource: () -> Map<String, String> = { emptyMap() },
) {

    suspend fun fetch(baseUrl: String, apiKey: String): ModelFetchOutcome {
        val url = modelsUrl(baseUrl)
        val host = NetworkTarget.hostOf(baseUrl)
        val startedAt = clock()
        if (!wifiAllowedSource()) {
            return ModelFetchOutcome.Failure(ModelFetchFailure.WIFI_ONLY, null, host, 1)
        }
        var reason = ModelFetchFailure.UNKNOWN
        var statusCode: Int? = null

        for (attempt in 1..maxAttempts) {
            try {
                val response = withTimeout(timeoutMs) {
                    if (transport === HttpModelListTransport) {
                        HttpModelListTransport.fetch(
                            url = url,
                            apiKey = apiKey,
                            timeoutMs = timeoutMs.toInt(),
                            proxyUrl = proxyUrlSource(),
                            customHeaders = customHeadersSource(),
                        )
                    } else {
                        transport.get(url, apiKey, timeoutMs.toInt())
                    }
                }
                val failure = ModelFetchClassifier.classifyResponse(response.status, response.contentType, response.body)
                statusCode = response.status
                if (failure == null) {
                    val entries = if (parseModels === JsonModelListParser) {
                        RemoteModelCatalogParser.parse(response.body).take(MAX_MODELS)
                    } else {
                        emptyList()
                    }
                    val ids = if (parseModels === JsonModelListParser) {
                        entries.map { it.id }
                    } else {
                        parseModels.parse(response.body).take(MAX_MODELS)
                    }
                    if (ids.isNotEmpty()) {
                        return ModelFetchOutcome.Success(
                            modelIds = ids,
                            latencyMs = clock() - startedAt,
                            attempts = attempt,
                            modelEntries = entries,
                        )
                    }
                    // 200 但空清单：端点没给可用模型，和解析失败一样算失败，绝不静默当成功
                    reason = ModelFetchFailure.NON_JSON
                } else {
                    reason = failure
                }
            } catch (timeout: TimeoutCancellationException) {
                reason = ModelFetchFailure.TIMEOUT
                statusCode = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                reason = ModelFetchClassifier.classifyThrowable(error)
                statusCode = null
            }
        }

        return ModelFetchOutcome.Failure(reason, statusCode, host, maxAttempts)
    }

    companion object {
        const val FETCH_TIMEOUT_MS = 3000L
        const val FETCH_MAX_ATTEMPTS = 2
        const val MAX_RESPONSE_BYTES = 1024 * 1024
        const val MAX_ERROR_BYTES = 64 * 1024
        const val MAX_MODELS = 500

        internal fun modelsUrl(baseUrl: String): String {
            val trimmed = baseUrl.trim()
            if (trimmed.isEmpty()) return ""
            // Trailing '#' skips auto-appending '/v1' and resolves directly against the custom path
            if (trimmed.endsWith("#")) {
                val exactBase = trimmed.dropLast(1).trimEnd('/')
                if (exactBase.isEmpty()) return ""
                return if (exactBase.endsWith("/models", ignoreCase = true)) exactBase else "$exactBase/models"
            }
            val clean = trimmed.trimEnd('/')
            if (clean.isEmpty()) return ""
            if (clean.endsWith("/models", ignoreCase = true)) return clean
            if (clean.endsWith("/v1", ignoreCase = true)) return "$clean/models"
            return "$clean/v1/models"
        }
    }
}

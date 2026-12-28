package com.example.myapplication.agent

import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.remote.ConsoleJson
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 模型流式增量：正文、思考与工具调用共用同一条结构化出口。
 * 调度引擎只消费这里的事件，不再把 SSE 解析与时间线拼装混在同一个循环里。
 */
sealed class StreamDelta {
    /** 正文增量。 */
    data class Content(val text: String) : StreamDelta()

    /** 思考（reasoning_content / reasoning）增量，与正文分开累积。 */
    data class Reasoning(val text: String) : StreamDelta()

    /** 工具调用分片：name 通常一次到齐，arguments 按字符串分片到达。 */
    data class ToolCall(
        val index: Int,
        val id: String?,
        val nameDelta: String,
        val argumentsDelta: String
    ) : StreamDelta()

    /** Token usage reported by the provider. */
    data class Usage(
        val promptTokens: Int,
        val completionTokens: Int,
        val totalTokens: Int
    ) : StreamDelta()

    /** Stream completion stop/finish reason. */
    data class Finish(val reason: String) : StreamDelta()

    /**
     * Non-text failure/refusal terminal or fragment reported by the provider.
     * When [onlyIfEmpty] is true, the turn fails only if no usable text or tool call arrived.
     */
    data class Error(
        val code: String,
        val message: String,
        val terminal: Boolean = true,
        val onlyIfEmpty: Boolean = false,
        val replaceMessage: Boolean = false,
    ) : StreamDelta()

    /** 供应商的结束标记（data: [DONE]）。 */
    object Done : StreamDelta()
}

/** 单条 delta 里与工具调用相关的原始字段。 */
data class ToolCallFields(
    val index: Int = 0,
    val id: String? = null,
    val name: String? = null,
    val arguments: String? = null
)

/**
 * 单条 delta 的原始字段（已从 JSON 取出）。
 * 解析规则刻意只依赖这份结构：JSON 适配层留在 [ModelStreamParser]，业务分流逻辑可被单测。
 */
data class DeltaFields(
    val reasoningContent: String? = null,
    val reasoning: String? = null,
    val content: String? = null,
    val toolCalls: List<ToolCallFields> = emptyList()
)

/** delta 字段 -> 事件序列：空片段不产生事件，思考与正文互不吞并。 */
object StreamEventMapper {
    fun eventsOf(fields: DeltaFields): List<StreamDelta> {
        val out = mutableListOf<StreamDelta>()
        // 思考：reasoning_content 是 DeepSeek 的正式字段，reasoning 是 OpenAI 兼容网关的别名
        val reasoning = fields.reasoningContent?.takeIf { it.isNotEmpty() }
            ?: fields.reasoning?.takeIf { it.isNotEmpty() }
        if (reasoning != null) out.add(StreamDelta.Reasoning(reasoning))
        fields.content?.takeIf { it.isNotEmpty() }?.let { out.add(StreamDelta.Content(it)) }
        fields.toolCalls.forEach { call ->
            val id = call.id?.takeIf { it.isNotEmpty() }
            val name = call.name.orEmpty()
            val arguments = call.arguments.orEmpty()
            // 只有 index 没有内容的分片不产生事件：时间线上不该出现空胶囊
            if (id == null && name.isEmpty() && arguments.isEmpty()) return@forEach
            out.add(StreamDelta.ToolCall(call.index, id, name, arguments))
        }
        return out
    }
}

/**
 * 增量累加器：思考与正文各存一份，工具调用按 index 分片拼接成完整 [ToolCall]。
 * 时间线（胶囊）由调度引擎按事件类型拼装，这里只保证数据不串线。
 */
class StreamAccumulator {
    private val reasoningBuilder = StringBuilder()
    private val contentBuilder = StringBuilder()
    private val refusalBuilder = StringBuilder()
    private val toolCallParts = mutableMapOf<Int, ToolCallPart>()
    private var reasoningDirty = false
    private var cachedReasoning = ""
    private var contentDirty = false
    private var cachedContent = ""

    /** 已累积的思考文本（脏标记缓存，无新增时 O(1) 返回且不重复分配）。 */
    val reasoning: String
        get() {
            if (reasoningDirty) {
                cachedReasoning = reasoningBuilder.toString()
                reasoningDirty = false
            }
            return cachedReasoning
        }

    /** 已累积的正文文本（脏标记缓存，无新增时 O(1) 返回且不重复分配）。 */
    val content: String
        get() {
            if (contentDirty) {
                cachedContent = contentBuilder.toString()
                contentDirty = false
            }
            return cachedContent
        }
    internal val contentLength: Int get() = contentBuilder.length
    internal val reasoningLength: Int get() = reasoningBuilder.length

    /** Latest token usage reported during the stream. */
    var usage: StreamDelta.Usage? = null
        private set

    /** Latest finish/stop reason reported during the stream. */
    var finishReason: String? = null
        private set

    private var streamError: StreamDelta.Error? = null

    /** Provider error or refusal accumulated from the stream, with assembled refusal text. */
    val error: StreamDelta.Error?
        get() {
            val current = streamError ?: return null
            return if (current.code == "refusal" && refusalBuilder.isNotEmpty()) {
                current.copy(message = refusalBuilder.toString())
            } else {
                current
            }
        }

    /** 应用一批事件（不做 JSON 解析，便于单测）。 */
    fun applyAll(deltas: List<StreamDelta>) = deltas.forEach(::applyDelta)

    internal fun applyDelta(delta: StreamDelta) {
        when (delta) {
            is StreamDelta.Content -> {
                if (delta.text.isNotEmpty()) {
                    contentBuilder.append(delta.text)
                    contentDirty = true
                }
            }
            is StreamDelta.Reasoning -> {
                if (delta.text.isNotEmpty()) {
                    reasoningBuilder.append(delta.text)
                    reasoningDirty = true
                }
            }
            is StreamDelta.ToolCall -> {
                val part = toolCallParts.getOrPut(delta.index) { ToolCallPart() }
                if (!delta.id.isNullOrBlank()) part.id = delta.id
                part.name.append(delta.nameDelta)
                part.arguments.append(delta.argumentsDelta)
            }
            is StreamDelta.Usage -> usage = delta
            is StreamDelta.Finish -> finishReason = delta.reason
            is StreamDelta.Error -> recordError(delta)
            StreamDelta.Done -> Unit
        }
    }

    private fun recordError(delta: StreamDelta.Error) {
        if (delta.code == "refusal") {
            if (delta.replaceMessage) {
                refusalBuilder.setLength(0)
                refusalBuilder.append(delta.message)
            } else if (delta.message.isNotEmpty()) {
                refusalBuilder.append(delta.message)
            }
            val current = streamError
            if (current == null || current.code == "refusal") {
                streamError = delta
            }
            return
        }
        val current = streamError
        if (current == null || (current.onlyIfEmpty && !delta.onlyIfEmpty)) {
            streamError = delta
        }
    }

    /** 解析一行 SSE 并累积，返回该行产生的事件。 */
    fun applyLine(rawLine: String): List<StreamDelta> {
        val deltas = ModelStreamParser.parseLine(rawLine)
        applyAll(deltas)
        return deltas
    }

    /** 拼接完成的工具调用；没有名字的分片视为噪声丢弃，顺序按供应商给的 index。 */
    fun toolCalls(): List<ToolCall> =
        toolCallParts.toSortedMap().values.mapNotNull { part ->
            val name = part.name.toString()
            if (name.isBlank()) {
                null
            } else {
                ToolCall(
                    id = part.id.ifBlank { "call_" + UUID.randomUUID().toString().take(8) },
                    name = name,
                    arguments = part.arguments.toString()
                )
            }
        }

    fun reset() {
        reasoningBuilder.setLength(0)
        contentBuilder.setLength(0)
        refusalBuilder.setLength(0)
        reasoningDirty = false
        cachedReasoning = ""
        contentDirty = false
        cachedContent = ""
        toolCallParts.clear()
        usage = null
        finishReason = null
        streamError = null
    }

    private class ToolCallPart {
        var id: String = ""
        val name = StringBuilder()
        val arguments = StringBuilder()
    }
}

/**
 * 思考耗时：从请求发出到首段正文、工具调用或本轮终止。
 * 起点缺失或时钟回拨一律算 0，绝不出现负数；换算成"秒"由界面层负责。
 */
object ThoughtDuration {
    fun between(startedAtMs: Long, finishedAtMs: Long): Long =
        if (startedAtMs <= 0L || finishedAtMs <= startedAtMs) 0L else finishedAtMs - startedAtMs
}

/**
 * 思考胶囊时间线：SSE 读取循环与"胶囊怎么长"解耦的纯状态机。
 *
 * 每个 reasoning 增量改写同一粒胶囊并返回 true —— 上层据此**每来一块就提交一次状态**，
 * 这就是"思考流式上屏"的粒度保证；起点固定为**请求发出**的时刻（不是第一个增量到达的时刻，
 * 更不是响应到达的时刻）。正文开始后计时冻结，迟到的增量不能重启这粒胶囊。
 */
class ThoughtTimeline(
    private val requestStartedAtMs: Long,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idFactory: () -> String = { UUID.randomUUID().toString() }
) {
    private var blockId: String? = null
    private var startedAtMs = 0L
    private var finishedAt: Long? = null

    /** 已经建起来的胶囊 id；还没收到任何思考增量时为 null。 */
    val id: String? get() = blockId

    /** 已收到的思考增量块数，用于日志核对"到底流了几块"。 */
    var incrementCount: Int = 0
        private set

    /** 距思考起点已经过去多久（进行中给日志与标题用）。 */
    fun elapsedMs(): Long = durationMs(clock())

    /** 首次收尾后耗时固定，正文传输时间不计入思考。 */
    fun durationMs(finishedAtMs: Long): Long = ThoughtDuration.between(startedAtMs, finishedAt ?: finishedAtMs)

    /**
     * 一个思考增量：第一次建块，之后原地改写。返回 true 表示这次需要向 UI 提交状态。
     * 空增量不建块也不提交 —— 时间线上不该出现一粒什么都没想的胶囊。
     */
    fun onReasoning(blocks: MutableList<ConversationBlock>, reasoning: String): Boolean {
        if (finishedAt != null || reasoning.isEmpty()) return false
        incrementCount++
        if (startedAtMs <= 0L) startedAtMs = if (requestStartedAtMs > 0L) requestStartedAtMs else clock()
        val id = blockId
        if (id == null) {
            val newId = idFactory()
            blockId = newId
            blocks.add(
                ConversationBlock.Thought(
                    id = newId,
                    reasoning = reasoning,
                    isStreaming = true,
                    startedAtMs = startedAtMs
                )
            )
            return true
        }
        val idx = blocks.indexOfFirst { it.id == id }
        if (idx == -1) return false
        blocks[idx] = ConversationBlock.Thought(
            id = id,
            reasoning = reasoning,
            isStreaming = true,
            startedAtMs = startedAtMs
        )
        return true
    }

    /** 收尾：胶囊从"思考中"翻成"思考完成 · Ns"。返回 true 表示需要提交一次状态。 */
    fun finish(blocks: MutableList<ConversationBlock>, reasoning: String, finishedAtMs: Long): Boolean {
        if (finishedAt != null) return false
        finishedAt = finishedAtMs
        val id = blockId ?: return false
        val idx = blocks.indexOfFirst { it.id == id }
        if (idx == -1) return false
        blocks[idx] = ConversationBlock.Thought(
            id = id,
            reasoning = reasoning,
            durationMs = durationMs(finishedAtMs),
            isStreaming = false,
            startedAtMs = startedAtMs
        )
        return true
    }
}

/**
 * SSE 行 -> 事件：只认 data: 行，[DONE] 结束，注释/心跳/坏 JSON 一律丢弃。
 * 这是唯一接触 JSON 的薄适配层，字段分流规则仍交给 [StreamEventMapper]。
 */
object ModelStreamParser {

    /** 一行 SSE -> 事件：注释、心跳、非 data 行与坏 JSON 一律返回空列表。 */
    fun parseLine(rawLine: String): List<StreamDelta> {
        val payload = extractDataPayload(rawLine) ?: return emptyList()
        if (payload == DONE_MARKER) return listOf(StreamDelta.Done)
        // 兼容网关的 choices 热路径仍只解析一次。仅接受公开摘要文本，不展示签名等元数据。
        if (payload.contains("\"candidates\"") ||
            payload.contains("\"usageMetadata\"") ||
            payload.contains("\"promptFeedback\"") ||
            payload.contains("\"response.")
        ) {
            val fields = ConsoleJson.parseObject(payload)
            if (fields != null && !fields.containsKey("choices")) {
                if (fields.containsKey("candidates") ||
                    fields.containsKey("usageMetadata") ||
                    fields.containsKey("promptFeedback")
                ) {
                    return geminiEvents(fields)
                }
                val delta = (fields["delta"] as? String)?.takeIf { it.isNotEmpty() }
                val outputIndex = (fields["output_index"] as? Number)?.toInt() ?: 0
                when (fields["type"]) {
                    "response.reasoning_summary_text.delta" -> return listOfNotNull(delta?.let { StreamDelta.Reasoning(it) })
                    "response.output_text.delta" -> return listOfNotNull(delta?.let { StreamDelta.Content(it) })
                    "response.refusal.delta" -> {
                        val refusalDelta = delta ?: (fields["refusal"] as? String)?.takeIf { it.isNotEmpty() }
                        return listOfNotNull(
                            refusalDelta?.let {
                                StreamDelta.Error(
                                    code = "refusal",
                                    message = it,
                                    terminal = false,
                                    onlyIfEmpty = true,
                                )
                            }
                        )
                    }
                    "response.refusal.done" -> {
                        val refusal = (fields["refusal"] as? String)?.takeIf { it.isNotBlank() }
                            ?: "模型拒绝了该请求"
                        return listOf(
                            StreamDelta.Error(
                                code = "refusal",
                                message = refusal,
                                terminal = true,
                                onlyIfEmpty = true,
                                replaceMessage = true,
                            )
                        )
                    }
                    "response.output_item.added", "response.output_item.done" -> {
                        val item = fields["item"] as? Map<*, *>
                        val itemType = item?.get("type")
                        if (fields["type"] == "response.output_item.added" && itemType == "function_call") {
                            val name = (item["name"] as? String).orEmpty()
                            val callId = (item["call_id"] as? String)?.takeIf { it.isNotBlank() }
                                ?: (item["id"] as? String)?.takeIf { it.isNotBlank() }
                            val args = (item["arguments"] as? String).orEmpty()
                            if (name.isNotEmpty() || callId != null || args.isNotEmpty()) {
                                return listOf(
                                    StreamDelta.ToolCall(
                                        index = outputIndex,
                                        id = callId,
                                        nameDelta = name,
                                        argumentsDelta = args
                                    )
                                )
                            }
                        }
                        if (itemType == "refusal") {
                            val refusal = (item["refusal"] as? String)?.takeIf { it.isNotBlank() }
                                ?: (item["text"] as? String)?.takeIf { it.isNotBlank() }
                                ?: "模型拒绝了该请求"
                            return listOf(
                                StreamDelta.Error(
                                    code = "refusal",
                                    message = refusal,
                                    terminal = true,
                                    onlyIfEmpty = true,
                                    replaceMessage = true,
                                )
                            )
                        }
                        if (itemType == "message") {
                            val refusal = extractRefusalFromOutputItem(item)
                            if (refusal != null) {
                                return listOf(
                                    StreamDelta.Error(
                                        code = "refusal",
                                        message = refusal,
                                        terminal = true,
                                        onlyIfEmpty = true,
                                        replaceMessage = true,
                                    )
                                )
                            }
                        }
                        return emptyList()
                    }
                    "response.function_call_arguments.delta" ->
                        return listOfNotNull(delta?.let { StreamDelta.ToolCall(index = outputIndex, id = null, nameDelta = "", argumentsDelta = it) })
                    "response.failed" -> return responseFailedDeltas(fields["response"] as? Map<*, *>)
                    "response.incomplete" -> return responseIncompleteDeltas(fields["response"] as? Map<*, *>)
                    "response.completed" -> {
                        val out = mutableListOf<StreamDelta>()
                        val respObj = fields["response"] as? Map<*, *>
                        val usageMap = respObj?.get("usage") as? Map<*, *>
                        if (usageMap != null) {
                            val input = (usageMap["input_tokens"] as? Number)?.toInt() ?: 0
                            val output = (usageMap["output_tokens"] as? Number)?.toInt() ?: 0
                            val total = (usageMap["total_tokens"] as? Number)?.toInt() ?: (input + output)
                            out += StreamDelta.Usage(input, output, total)
                        }
                        val status = (respObj?.get("status") as? String)?.trim()?.lowercase(java.util.Locale.ROOT)
                        when (status) {
                            "failed" -> {
                                out += responseFailedDeltas(respObj)
                                return out
                            }
                            "incomplete" -> {
                                out += responseIncompleteDeltas(respObj)
                                return out
                            }
                        }
                        val outputItems = respObj?.get("output") as? List<*>
                        outputItems?.forEach { rawItem ->
                            val item = rawItem as? Map<*, *> ?: return@forEach
                            val refusal = when (item["type"]) {
                                "refusal" -> (item["refusal"] as? String)?.takeIf { it.isNotBlank() }
                                    ?: (item["text"] as? String)?.takeIf { it.isNotBlank() }
                                    ?: "模型拒绝了该请求"
                                "message" -> extractRefusalFromOutputItem(item)
                                else -> null
                            }
                            if (refusal != null) {
                                out += StreamDelta.Error(
                                    code = "refusal",
                                    message = refusal,
                                    terminal = true,
                                    onlyIfEmpty = true,
                                    replaceMessage = true,
                                )
                            }
                        }
                        out += StreamDelta.Finish("completed")
                        out += StreamDelta.Done
                        return out
                    }
                }
            }
        }
        val chunk = try {
            JSONObject(payload)
        } catch (_: Exception) {
            return emptyList()
        }
        val eventType = piece(chunk, "type")
        if (eventType in ANTHROPIC_EVENT_TYPES) {
            return parseAnthropicChunk(chunk, eventType)
        }
        chunk.optJSONObject("error")?.let { errObj ->
            return parseErrorObjectDeltas(errObj)
        }
        val out = mutableListOf<StreamDelta>()
        val choice = chunk.optJSONArray("choices")?.optJSONObject(0)
        if (choice != null) {
            // 流式走 delta，非流式回放走 message：两份字段同名，共用同一套分流规则
            val body = choice.optJSONObject("delta") ?: choice.optJSONObject("message")
            if (body != null) {
                out.addAll(StreamEventMapper.eventsOf(fieldsOf(body)))
                val refusal = piece(body, "refusal")
                if (refusal.isNotEmpty()) {
                    out.add(
                        StreamDelta.Error(
                            code = "refusal",
                            message = refusal,
                            terminal = false,
                            onlyIfEmpty = true,
                        )
                    )
                }
            }
            val finishReason = piece(choice, "finish_reason")
            if (finishReason.isNotEmpty()) {
                out.add(StreamDelta.Finish(finishReason))
            }
        }
        chunk.optJSONObject("usage")?.let { usageObj ->
            parseUsage(usageObj)?.let { out.add(it) }
        }
        return out
    }

    /** Gemini 的流式和整包响应都按 parts 分离摘要、回答和工具调用。 */
    internal fun geminiEvents(root: Map<String, Any?>): List<StreamDelta> = buildList {
        val promptFeedback = root["promptFeedback"] as? Map<*, *>
        val blockReason = (promptFeedback?.get("blockReason") as? String)?.trim().orEmpty()
        if (blockReason.isNotEmpty() && !blockReason.equals("BLOCK_REASON_UNSPECIFIED", ignoreCase = true)) {
            add(
                StreamDelta.Error(
                    code = blockReason.uppercase(java.util.Locale.ROOT),
                    message = "模型响应被拦截: $blockReason",
                    terminal = true,
                    onlyIfEmpty = false,
                )
            )
            add(StreamDelta.Finish(blockReason))
        }
        val candidate = (root["candidates"] as? List<*>)?.firstOrNull() as? Map<*, *>
        val content = candidate?.get("content") as? Map<*, *>
        val parts = content?.get("parts") as? List<*>
        parts.orEmpty().forEachIndexed { index, raw ->
            val part = raw as? Map<*, *> ?: return@forEachIndexed
            val text = part["text"] as? String
            if (!text.isNullOrEmpty()) {
                add(if (part["thought"] == true) StreamDelta.Reasoning(text) else StreamDelta.Content(text))
            }
            val call = part["functionCall"] as? Map<*, *> ?: return@forEachIndexed
            val name = (call["name"] as? String)?.takeIf { it.isNotBlank() } ?: return@forEachIndexed
            val args = call["args"] as? Map<*, *>
            add(StreamDelta.ToolCall(index, "gemini_${index}_$name", name, ConsoleJson.write(args ?: emptyMap<String, Any>())))
        }
        val finishReason = (candidate?.get("finishReason") as? String)?.takeIf { it.isNotBlank() }
        if (finishReason != null) {
            add(StreamDelta.Finish(finishReason))
            val normalizedReason = finishReason.uppercase(java.util.Locale.ROOT)
            if (normalizedReason in GEMINI_BLOCK_FINISH_REASONS) {
                add(
                    StreamDelta.Error(
                        code = normalizedReason,
                        message = "模型响应被拦截: $normalizedReason",
                        terminal = true,
                        onlyIfEmpty = true,
                    )
                )
            }
        }
        (root["usageMetadata"] as? Map<*, *>)?.let { usage ->
            val prompt = (usage["promptTokenCount"] as? Number)?.toInt() ?: 0
            val completion = (usage["candidatesTokenCount"] as? Number)?.toInt() ?: 0
            val total = (usage["totalTokenCount"] as? Number)?.toInt() ?: prompt + completion
            add(StreamDelta.Usage(prompt, completion, total))
        }
    }

    /** 非流式响应里的 message 对象 -> 事件。 */
    fun messageEvents(message: JSONObject): List<StreamDelta> = buildList {
        addAll(StreamEventMapper.eventsOf(fieldsOf(message)))
        val refusal = piece(message, "refusal")
        if (refusal.isNotEmpty()) {
            add(
                StreamDelta.Error(
                    code = "refusal",
                    message = refusal,
                    terminal = true,
                    onlyIfEmpty = true,
                    replaceMessage = true,
                )
            )
        }
    }

    /**
     * Parses a single Anthropic Messages SSE `data:` line.
     */
    fun parseAnthropicLine(rawLine: String): List<StreamDelta> {
        val payload = extractDataPayload(rawLine) ?: return emptyList()
        if (payload == DONE_MARKER) return listOf(StreamDelta.Done)
        val chunk = try {
            JSONObject(payload)
        } catch (_: Exception) {
            return emptyList()
        }
        val eventType = piece(chunk, "type")
        if (eventType !in ANTHROPIC_EVENT_TYPES) {
            chunk.optJSONObject("error")?.let { errObj ->
                return parseErrorObjectDeltas(errObj)
            }
        }
        return parseAnthropicChunk(chunk, eventType)
    }

    internal fun parseErrorObjectDeltas(errObj: JSONObject): List<StreamDelta> {
        val code = piece(errObj, "type").ifBlank { piece(errObj, "code") }.ifBlank { "provider_error" }
        val message = piece(errObj, "message").ifBlank { "模型服务返回错误: $code" }
        return listOf(
            StreamDelta.Error(code = code, message = message, terminal = true, onlyIfEmpty = false),
            StreamDelta.Finish(code),
            StreamDelta.Done,
        )
    }

    private fun extractRefusalFromOutputItem(item: Map<*, *>): String? {
        val contentArr = item["content"] as? List<*> ?: return null
        for (rawPart in contentArr) {
            val part = rawPart as? Map<*, *> ?: continue
            if (part["type"] == "refusal") {
                return (part["refusal"] as? String)?.takeIf { it.isNotBlank() }
                    ?: (part["text"] as? String)?.takeIf { it.isNotBlank() }
                    ?: "模型拒绝了该请求"
            }
        }
        return null
    }

    private fun responseFailedDeltas(respObj: Map<*, *>?): List<StreamDelta> {
        val errObj = respObj?.get("error") as? Map<*, *>
        val code = (errObj?.get("code") as? String)?.takeIf { it.isNotBlank() } ?: "response_failed"
        val msg = (errObj?.get("message") as? String)?.takeIf { it.isNotBlank() } ?: "模型响应失败: $code"
        return listOf(
            StreamDelta.Error(code = code, message = msg, terminal = true, onlyIfEmpty = false),
            StreamDelta.Finish("failed"),
            StreamDelta.Done,
        )
    }

    private fun responseIncompleteDeltas(respObj: Map<*, *>?): List<StreamDelta> {
        val details = respObj?.get("incomplete_details") as? Map<*, *>
        val reason = (details?.get("reason") as? String)?.takeIf { it.isNotBlank() } ?: "incomplete"
        return listOf(
            StreamDelta.Error(
                code = "incomplete",
                message = "模型响应未完成: $reason",
                terminal = true,
                onlyIfEmpty = false,
            ),
            StreamDelta.Finish("incomplete"),
            StreamDelta.Done,
        )
    }

    private fun extractDataPayload(rawLine: String): String? {
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith(":")) return null
        if (!line.startsWith(DATA_PREFIX)) return null
        val payload = line.removePrefix(DATA_PREFIX).trim()
        return payload.ifEmpty { null }
    }

    private fun parseAnthropicChunk(chunk: JSONObject, eventType: String): List<StreamDelta> {
        val out = mutableListOf<StreamDelta>()
        when (eventType) {
            "content_block_start" -> {
                val block = chunk.optJSONObject("content_block")
                if (block != null && piece(block, "type") == "tool_use") {
                    val idx = chunk.optInt("index", 0)
                    val id = piece(block, "id").ifEmpty { null }
                    val name = piece(block, "name")
                    if (id != null || name.isNotEmpty()) {
                        out.add(StreamDelta.ToolCall(idx, id, name, ""))
                    }
                }
            }
            "content_block_delta" -> {
                val delta = chunk.optJSONObject("delta") ?: return emptyList()
                val idx = chunk.optInt("index", 0)
                when (piece(delta, "type")) {
                    "thinking_delta" -> {
                        val thinking = piece(delta, "thinking")
                        if (thinking.isNotEmpty()) out.add(StreamDelta.Reasoning(thinking))
                    }
                    "text_delta" -> {
                        val text = piece(delta, "text")
                        if (text.isNotEmpty()) out.add(StreamDelta.Content(text))
                    }
                    "input_json_delta" -> {
                        val partial = piece(delta, "partial_json")
                        if (partial.isNotEmpty()) out.add(StreamDelta.ToolCall(idx, null, "", partial))
                    }
                }
            }
            "message_start" -> {
                val usageObj = chunk.optJSONObject("message")?.optJSONObject("usage")
                if (usageObj != null) {
                    parseUsage(usageObj)?.let { out.add(it) }
                }
            }
            "message_delta" -> {
                val stopReason = chunk.optJSONObject("delta")?.let { piece(it, "stop_reason") }.orEmpty()
                if (stopReason.isNotEmpty()) out.add(StreamDelta.Finish(stopReason))
                chunk.optJSONObject("usage")?.let { usageObj ->
                    parseUsage(usageObj)?.let { out.add(it) }
                }
            }
            "message_stop" -> out.add(StreamDelta.Done)
            "error" -> {
                val errObj = chunk.optJSONObject("error")
                val code = errObj?.let { piece(it, "type").ifBlank { piece(it, "code") } }
                    ?.ifBlank { null }
                    ?: piece(chunk, "code").ifBlank { "provider_error" }
                val message = errObj?.let { piece(it, "message") }
                    ?.ifBlank { null }
                    ?: piece(chunk, "message").ifBlank { "模型服务返回错误: $code" }
                out.add(StreamDelta.Error(code = code, message = message, terminal = true, onlyIfEmpty = false))
                out.add(StreamDelta.Finish(code))
                out.add(StreamDelta.Done)
            }
        }
        return out
    }

    private fun parseUsage(usageObj: JSONObject): StreamDelta.Usage? {
        val hasPrompt = usageObj.has("prompt_tokens") || usageObj.has("input_tokens")
        val hasCompletion = usageObj.has("completion_tokens") || usageObj.has("output_tokens")
        val hasTotal = usageObj.has("total_tokens")
        if (!hasPrompt && !hasCompletion && !hasTotal) return null
        val prompt = if (usageObj.has("prompt_tokens")) {
            usageObj.optInt("prompt_tokens", 0)
        } else {
            usageObj.optInt("input_tokens", 0)
        }
        val completion = if (usageObj.has("completion_tokens")) {
            usageObj.optInt("completion_tokens", 0)
        } else {
            usageObj.optInt("output_tokens", 0)
        }
        val total = if (usageObj.has("total_tokens")) {
            usageObj.optInt("total_tokens", prompt + completion)
        } else {
            prompt + completion
        }
        return StreamDelta.Usage(prompt, completion, total)
    }

    private fun fieldsOf(source: JSONObject): DeltaFields = DeltaFields(
        reasoningContent = piece(source, "reasoning_content").ifEmpty { null },
        reasoning = piece(source, "reasoning").ifEmpty { null },
        content = piece(source, "content").ifEmpty { null },
        toolCalls = toolCallFields(source.optJSONArray("tool_calls"))
    )

    private fun piece(source: JSONObject, key: String): String {
        if (!source.has(key) || source.isNull(key)) return ""
        return source.optString(key, "")
    }

    private fun toolCallFields(array: JSONArray?): List<ToolCallFields> {
        if (array == null || array.length() == 0) return emptyList()
        val out = mutableListOf<ToolCallFields>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val fn = item.optJSONObject("function")
            out.add(
                ToolCallFields(
                    index = item.optInt("index", i),
                    id = piece(item, "id").ifEmpty { null },
                    name = fn?.let { piece(it, "name") },
                    arguments = fn?.let { piece(it, "arguments") }
                )
            )
        }
        return out
    }

    internal val GEMINI_BLOCK_FINISH_REASONS = setOf(
        "SAFETY",
        "BLOCKLIST",
        "PROHIBITED_CONTENT",
        "SPII",
        "RECITATION",
    )

    private const val DATA_PREFIX = "data:"
    private const val DONE_MARKER = "[DONE]"
    private val ANTHROPIC_EVENT_TYPES = setOf(
        "message_start",
        "content_block_start",
        "content_block_delta",
        "content_block_stop",
        "message_delta",
        "message_stop",
        "error"
    )
}

/**
 * Resolves a provider failure/refusal/block terminal into an explicit error message so non-text
 * terminals never masquerade as blank success across main or sub-agent turns.
 */
internal fun terminalModelFailure(accumulator: StreamAccumulator): String? {
    val hasUsableOutput = accumulator.content.isNotBlank() || accumulator.toolCalls().isNotEmpty()
    val error = accumulator.error
    if (error != null && (!error.onlyIfEmpty || !hasUsableOutput)) {
        return when (error.code) {
            "refusal" -> if (error.message.isNotBlank()) "模型拒绝了该请求: ${error.message}" else "模型拒绝了该请求"
            "incomplete" -> error.message.ifBlank { "模型响应未完成" }
            else -> if (error.message.isNotBlank()) error.message else "模型服务返回错误: ${error.code}"
        }
    }
    val finish = accumulator.finishReason?.trim().orEmpty()
    if (finish.isEmpty()) return null
    val normalizedFinish = finish.uppercase(java.util.Locale.ROOT)
    return when {
        normalizedFinish == "FAILED" -> "模型响应失败"
        normalizedFinish == "INCOMPLETE" -> "模型响应未完成"
        !hasUsableOutput && normalizedFinish in ModelStreamParser.GEMINI_BLOCK_FINISH_REASONS ->
            "模型响应被拦截: $normalizedFinish"
        !hasUsableOutput && normalizedFinish == "CONTENT_FILTER" -> "模型响应被内容过滤拦截"
        !hasUsableOutput && normalizedFinish == "REFUSAL" -> "模型拒绝了该请求"
        else -> null
    }
}

/**
 * Stateful splitter extracting inline `<think>...</think>` reasoning spans from streamed content chunks.
 */
class ThinkTagExtractor {
    private var inThink = false
    private val buffer = StringBuilder()

    fun feed(chunk: String): List<StreamDelta> {
        if (chunk.isEmpty()) return emptyList()
        buffer.append(chunk)
        val out = mutableListOf<StreamDelta>()
        while (buffer.isNotEmpty()) {
            val tag = if (inThink) CLOSE_TAG else OPEN_TAG
            val tagIndex = buffer.indexOf(tag)
            if (tagIndex >= 0) {
                emitSpan(buffer.substring(0, tagIndex), out)
                buffer.delete(0, tagIndex + tag.length)
                inThink = !inThink
            } else {
                val keepLen = trailingPrefixLength(buffer, tag)
                val emitEnd = buffer.length - keepLen
                if (emitEnd > 0) {
                    emitSpan(buffer.substring(0, emitEnd), out)
                    buffer.delete(0, emitEnd)
                }
                break
            }
        }
        return out
    }

    fun flush(): List<StreamDelta> {
        if (buffer.isEmpty()) return emptyList()
        val out = mutableListOf<StreamDelta>()
        emitSpan(buffer.toString(), out)
        buffer.setLength(0)
        return out
    }

    private fun emitSpan(text: String, out: MutableList<StreamDelta>) {
        if (text.isEmpty()) return
        out.add(if (inThink) StreamDelta.Reasoning(text) else StreamDelta.Content(text))
    }

    private fun trailingPrefixLength(buf: CharSequence, tag: String): Int {
        val maxCheck = minOf(buf.length, tag.length - 1)
        for (len in maxCheck downTo 1) {
            var match = true
            val start = buf.length - len
            for (i in 0 until len) {
                if (buf[start + i] != tag[i]) {
                    match = false
                    break
                }
            }
            if (match) return len
        }
        return 0
    }

    private companion object {
        const val OPEN_TAG = "<think>"
        const val CLOSE_TAG = "</think>"
    }
}

/**
 * Retry backoff calculation honoring `Retry-After` headers and bounded exponential backoff.
 */
object RetryBackoffPolicy {
    private const val BASE_DELAY_MS = 1_000L
    private const val MAX_DELAY_MS = 30_000L
    private const val MAX_EXPONENT = 10

    fun isRetryableStatus(statusCode: Int): Boolean =
        statusCode == 429 || statusCode == 503 || statusCode == 502 || statusCode == 504

    /**
     * 退避时长。
     *
     * [baseDelayMs] 就是设置项 `retry_backoff_ms`：它是**指数曲线的第一档**，也是服务端没给
     * `Retry-After` 时的唯一基数。设成 0 表示"立刻重试"，不许被内部下限偷偷抬回 1s。
     *
     * `Retry-After` 两种写法都支持：秒数（`120`）与 HTTP-date（`Wed, 21 Oct 2015 07:28:00 GMT`）。
     * 只认秒数的话，"按日期退避"会静默退化成指数退避，用户看到的就是"明明说了别急却还在猛重试"。
     */
    fun delayMs(
        attempt: Int,
        retryAfterHeader: String? = null,
        baseDelayMs: Long = BASE_DELAY_MS,
        maxDelayMs: Long = MAX_DELAY_MS,
        nowMs: Long = System.currentTimeMillis(),
    ): Long {
        val cap = maxDelayMs.coerceAtLeast(0L)
        val header = retryAfterHeader?.trim().orEmpty()
        if (header.isNotEmpty()) {
            val headerSeconds = header.toLongOrNull()
            if (headerSeconds != null && headerSeconds >= 0L) {
                return if (headerSeconds > cap / 1_000L) cap else headerSeconds * 1_000L
            }
            val untilMs = httpDateDelayMs(header, nowMs)
            if (untilMs != null) return untilMs.coerceIn(0L, cap)
        }
        val base = baseDelayMs.coerceAtLeast(0L)
        if (base == 0L) return 0L
        val clampedAttempt = attempt.coerceIn(0, MAX_EXPONENT)
        val shifted = base shl clampedAttempt
        // shl 在基数很大时会溢出成负数：溢出就按上限算，绝不退化成"没有退避"
        if (shifted <= 0L) return cap
        return shifted.coerceAtMost(cap)
    }

    /** HTTP-date → 距 [nowMs] 的毫秒数；解析不了一律 null（交给指数退避）。 */
    private fun httpDateDelayMs(header: String, nowMs: Long): Long? = runCatching {
        val target = java.time.ZonedDateTime.parse(
            header,
            java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME,
        ).toInstant().toEpochMilli()
        (target - nowMs).coerceAtLeast(0L)
    }.getOrNull()
}

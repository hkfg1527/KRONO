package com.example.myapplication.agent

/**
 * 送请求前的对话窗口整形：**补缺失回执、丢孤儿回执、按条数取最近 N 条**。
 *
 * 为什么单独抽出来：这两件事都是纯逻辑（输入 List<ChatMessage> → 输出 List<ChatMessage>），
 * 但它们的错误后果极重 —— 上游要求每条 `tool` 消息都能找到发起它的 `assistant(tool_calls)`，
 * 只要有一条找不到，整单 400（"tool must be a response to a preceding tool_calls"），
 * 用户看到的是整段对话长期卡在"网络通信异常"，而日志里只有一句不相关的错误。
 *
 * 孤儿回执在两种情况下必然出现：
 * 1. 上一次请求被取消，回执只写了一半；
 * 2. 上下文窗口按条数裁剪时正好切在"assistant 发起 → tool 返回"中间。
 *
 * 原来这两件事一处写在 `AgentDispatcher.sanitizeConversationHistory`（只补不删）、
 * 另一处是请求侧裸 `takeLast(turns * 2)`（完全不处理），于是第 2 种情况一直没有兜住。
 */
internal object ConversationWindow {

    /**
     * Bounded view used by nested agents. The main loop has a richer Folio projection, while
     * nested agents must stay safe on small watches even when a tool keeps returning large
     * payloads. These are request-side limits; the parent history remains the source record.
     */
    const val DEFAULT_SUBAGENT_MAX_MESSAGES = 64
    const val DEFAULT_SUBAGENT_MAX_CHARS = 32 * 1024
    private val PROTECTED_RECOVERY_MARKERS = listOf(
        "UNKNOWN", "NOT_RUN", "tool_result_unknown", "recovery_required"
    )

    /**
     * 补齐回执的固定内容。
     *
     * 刻意用常量而不是 `JSONObject().apply { ... }.toString()`：纯 JVM 单测里 `org.json`
     * 是 Android jar 的桩（`isReturnDefaultValues = true`），`JSONObject()` 返回的对象
     * `toString()` 为 null，取它当回执内容会直接 NPE —— 而这恰恰是最需要被测到的一条路径。
     */
    private const val FALLBACK_RECEIPT = "{\"status\":\"cancelled\",\"message\":\"任务中断，回执自愈补齐\"}"

    /** 补上发起方缺失的回执，并丢掉没人认领的孤儿回执。 */
    fun sanitizeForRequest(history: List<ChatMessage>): List<ChatMessage> {
        val sanitized = mutableListOf<ChatMessage>()
        var i = 0
        while (i < history.size) {
            val msg = history[i]
            if (msg.role == AgentRole.TOOL) {
                // 走到这里说明没有任何 assistant 认领它：丢掉，不要送进请求体
                i++
                continue
            }
            sanitized.add(msg)
            if (msg.role == AgentRole.ASSISTANT && !msg.toolCalls.isNullOrEmpty()) {
                val requiredToolCallIds = msg.toolCalls.map { it.id to it.name }.toMutableList()
                var j = i + 1
                while (j < history.size && history[j].role == AgentRole.TOOL) {
                    val toolMsg = history[j]
                    // **只留发起方认领得上的回执**。以前这里无条件 add：id 对不上（含 null）的回执
                    // 会原样留下，带着一个前文没有对应 tool_calls 的 tool_call_id 发出去 ——
                    // 上游整单 400（tool must be a response to a preceding tool_calls）。
                    val claimed = requiredToolCallIds.removeAll { it.first == toolMsg.toolCallId }
                    if (claimed) sanitized.add(toolMsg)
                    j++
                }
                for ((missingId, missingName) in requiredToolCallIds) {
                    sanitized.add(
                        ChatMessage(
                            role = AgentRole.TOOL,
                            content = FALLBACK_RECEIPT,
                            toolCallId = missingId,
                            name = missingName
                        )
                    )
                }
                i = j
            } else {
                i++
            }
        }
        return sanitized
    }

    /**
     * 取最近 [limit] 条，并保证**不以 TOOL 开头**。
     *
     * 按条数裁剪最容易切在"assistant 发起 → tool 返回"中间，切完的第一条就是孤儿回执。
     * 丢掉开头连续的 TOOL 是安全的：如果发起方还在，它一定排在它们前面。
     */
    fun trimRecentTurns(messages: List<ChatMessage>, limit: Int): List<ChatMessage> {
        if (limit <= 0) return emptyList()
        if (messages.size <= limit) return messages.dropWhile { it.role == AgentRole.TOOL }
        val rawStart = messages.size - limit
        var start = rawStart
        while (start < messages.size && messages[start].role == AgentRole.TOOL) start++
        if (start < messages.size) {
            return messages.subList(start, messages.size).toList()
        }
        // 末尾整组工具回执条数 >= limit 时，回退囊括发起那组调用的 ASSISTANT，避免返回空上下文
        var fallback = rawStart - 1
        while (fallback > 0 && messages[fallback].role == AgentRole.TOOL) fallback--
        if (messages[fallback].role != AgentRole.ASSISTANT) return emptyList()
        return messages.subList(fallback, messages.size).toList()
    }

    /**
     * Keep the system prompt and original task, then select complete recent turns. Older
     * turns are dropped as units so assistant/tool pairs cannot be split. A turn containing
     * an UNKNOWN/NOT_RUN recovery receipt is retained even when it is outside the recent tail.
     * [maxChars] is a compatibility name for a UTF-8 JSON byte cap over the child history
     * messages as represented by [ChatMessage.toOpenAiMap]. It does not include the gateway
     * envelope or tool schemas. Ordinary oversized turns are omitted as units. Recovery turns
     * are never rewritten: if their complete call/receipt evidence cannot fit, fail closed.
     * The source history is never mutated.
     */
    fun boundSubAgentHistory(
        history: List<ChatMessage>,
        maxMessages: Int = DEFAULT_SUBAGENT_MAX_MESSAGES,
        maxChars: Int = DEFAULT_SUBAGENT_MAX_CHARS,
    ): List<ChatMessage> {
        if (history.isEmpty()) return emptyList()
        require(maxMessages > 0) { "Child history message limit must be positive" }
        require(maxChars > 0) { "Child history UTF-8 JSON byte budget must be positive" }
        val sanitized = sanitizeForRequest(history)
        if (sanitized.isEmpty()) return emptyList()

        var systemIdx = -1
        var userIdx = -1
        for (idx in sanitized.indices) {
            val role = sanitized[idx].role
            if (systemIdx < 0 && role == AgentRole.SYSTEM) systemIdx = idx
            if (userIdx < 0 && role == AgentRole.USER) userIdx = idx
            if (systemIdx >= 0 && userIdx >= 0) break
        }
        val prefix = buildList {
            if (systemIdx >= 0) add(sanitized[systemIdx])
            if (userIdx >= 0 && userIdx != systemIdx) add(sanitized[userIdx])
        }
        val units = mutableListOf<List<ChatMessage>>()
        var i = 0
        while (i < sanitized.size) {
            if (i == systemIdx || i == userIdx) {
                i++
                continue
            }
            val current = sanitized[i]
            if (current.role == AgentRole.ASSISTANT && !current.toolCalls.isNullOrEmpty()) {
                val unit = mutableListOf(current)
                i++
                while (i < sanitized.size && sanitized[i].role == AgentRole.TOOL) {
                    if (i != systemIdx && i != userIdx) {
                        unit += sanitized[i]
                    }
                    i++
                }
                units += unit
            } else {
                units += listOf(current)
                i++
            }
        }
        require(prefix.size <= maxMessages) {
            "Required child system/task history exceeds the message limit"
        }
        val prefixCount = prefix.size
        val prefixWeight = prefix.sumOf { messageJsonWeight(it) }
        val maxBytes = maxChars.toLong()
        require(jsonArrayBytes(prefixCount, prefixWeight) <= maxBytes) {
            "Required child system/task history exceeds the UTF-8 JSON byte budget"
        }

        // Precompute each unit's JSON byte weight once so trimming runs in O(N) instead of
        // re-serializing the whole candidate window on every iteration.
        val unitWeights = LongArray(units.size) { index ->
            units[index].sumOf { messageJsonWeight(it) }
        }
        val capacity = maxMessages - prefixCount
        val selected = BooleanArray(units.size)
        var selectedCount = 0
        var selectedWeight = 0L
        units.forEachIndexed { index, unit ->
            if (unit.any { message ->
                    message.role == AgentRole.TOOL &&
                        PROTECTED_RECOVERY_MARKERS.any { marker ->
                            message.content?.contains(marker, ignoreCase = true) == true
                        }
                }
            ) {
                selected[index] = true
                selectedCount += unit.size
                selectedWeight += unitWeights[index]
            }
        }
        require(selectedCount <= capacity) {
            "Required UNKNOWN/NOT_RUN recovery history exceeds the message limit"
        }
        require(jsonArrayBytes(prefixCount + selectedCount, prefixWeight + selectedWeight) <= maxBytes) {
            "Required UNKNOWN/NOT_RUN recovery history exceeds the UTF-8 JSON byte budget"
        }

        for (index in units.indices.reversed()) {
            if (selectedCount >= capacity) break
            if (selected[index]) continue
            val nextCount = selectedCount + units[index].size
            if (nextCount > capacity) continue
            val nextWeight = selectedWeight + unitWeights[index]
            if (jsonArrayBytes(prefixCount + nextCount, prefixWeight + nextWeight) <= maxBytes) {
                selected[index] = true
                selectedCount = nextCount
                selectedWeight = nextWeight
            }
        }
        val result = ArrayList<ChatMessage>(prefixCount + selectedCount)
        result.addAll(prefix)
        for (index in units.indices) {
            if (selected[index]) result.addAll(units[index])
        }
        check(result.size <= maxMessages && jsonArrayBytes(result.size, prefixWeight + selectedWeight) <= maxBytes) {
            "Bounded child history violated configured limits"
        }
        return result
    }

    private fun messageJsonWeight(message: ChatMessage): Long = jsonUtf8Bytes(message.toOpenAiMap())

    private fun jsonArrayBytes(elementCount: Int, elementWeightSum: Long): Long =
        if (elementCount == 0) 2L else 2L + elementWeightSum + (elementCount - 1)

    /** Count JSON bytes without org.json, whose Android unit-test implementation is a stub. */
    private fun jsonUtf8Bytes(value: Any?): Long = when (value) {
        null -> 4L // null
        is Boolean -> if (value) 4L else 5L
        is Number -> value.toString().toByteArray(Charsets.UTF_8).size.toLong()
        is String -> jsonStringUtf8Bytes(value)
        is Map<*, *> -> {
            var count = 0
            var sum = 0L
            for ((key, item) in value.entries) {
                sum += jsonStringUtf8Bytes(key.toString()) + 1L + jsonUtf8Bytes(item)
                count++
            }
            if (count == 0) 2L else 2L + sum + (count - 1)
        }
        is Iterable<*> -> {
            var count = 0
            var sum = 0L
            for (item in value) {
                sum += jsonUtf8Bytes(item)
                count++
            }
            if (count == 0) 2L else 2L + sum + (count - 1)
        }
        else -> error("Unsupported child history JSON value: ${value::class.java.name}")
    }

    private fun jsonStringUtf8Bytes(value: String): Long {
        var bytes = 2L // opening and closing quotes
        var index = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            bytes += when (codePoint) {
                '"'.code, '\\'.code, '\b'.code, '\u000C'.code, '\n'.code, '\r'.code, '\t'.code -> 2L
                in 0..0x1f -> 6L // \\u00XX
                in 0xD800..0xDFFF -> 6L // Preserve malformed UTF-16 as a JSON unicode escape.
                in 0..0x7f -> 1L
                in 0..0x7ff -> 2L
                in 0..0xffff -> 3L
                else -> 4L
            }
            index += Character.charCount(codePoint)
        }
        return bytes
    }
}
